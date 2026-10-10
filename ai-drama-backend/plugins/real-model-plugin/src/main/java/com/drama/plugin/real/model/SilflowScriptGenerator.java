package com.drama.plugin.real.model;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.ScriptGenerator;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.DramaSpec;
import com.drama.plugin.api.dto.ScriptDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 剧本生成（真实）：调 silflow LLM 产出结构化剧本。
 *
 * <p>★ 关键纪律：**模型输出必须校验后才落库**。LLM 会漏字段、少一集、把 JSON 包在 markdown 里。
 * 这里对"集数是否齐全"做硬校验——不齐就抛异常。
 * 理由：一个少了一集的剧本会让下游资产数与预期不符，
 * 而这种"数量不对"的问题在人肉看产物之前是发现不了的（复盘 §2.1 的同类问题）。
 */
@Extension
public class SilflowScriptGenerator implements ScriptGenerator, Probeable {

    /**
     * 自检：本 provider 走硅基流动 HTTP，只验证 key 与端点
     * （限免模型单 token 调用，成本≈0），**不产生任何付费生成**。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return SilflowProbe.llm(ctx, "剧本生成");
    }

    @Override
    public String providerId() {
        return "silflow";
    }

    @Override
    public int order() {
        // 真实 provider 优先于 mock
        return 100;
    }

    @Override
    public StageResult generate(StageRequest request, PluginContext ctx) {
        DramaSpec spec = request.spec();
        int episodeCount = Math.max(1, spec == null ? 1 : spec.episodeCount());
        int scenesPerEpisode = Math.max(1, spec == null ? 3 : spec.scenesPerEpisode());
        String theme = spec == null || spec.theme() == null ? "都市情感" : spec.theme();
        String title = spec == null || spec.title() == null ? "未命名短剧" : spec.title();

        ctx.progress().report(StageKey.SCRIPT, "silflow 正在生成剧本（" + episodeCount + " 集）");

        String system = """
                你是一名资深竖屏短剧编剧。请严格按照要求输出 JSON，不要输出任何解释性文字。
                JSON 结构：
                {"title":"剧名","logline":"一句话卖点","theme":"题材",
                 "episodes":[{"episodeNo":1,"title":"集标题","synopsis":"本集梗概",
                   "scenes":[{"sceneNo":1,"heading":"场景标题","characters":["角色名"],
                     "visualPrompt":"英文或中文画面描述，用于文生图",
                     "mood":"情绪标签",
                     "dialogues":[{"character":"角色名","text":"台词","emotion":"情绪"}]}]}]}
                """;

        String user = "剧名：" + title + "；题材：" + theme + "；共 " + episodeCount
                + " 集，每集 " + scenesPerEpisode + " 场；每场 2~4 句台词。"
                + "episodeNo 必须从 1 连续到 " + episodeCount + "，每集场景数必须恰好为 "
                + scenesPerEpisode + "。";

        // 市场调研前置：宿主在 SCRIPT 阶段注入当日市场偏好（无快照时为 null，不注入）。
        // 位置刻意放在**主指令之后**——它是佐料不是主料，不能挤掉"集数/场数"这类硬约束。
        String market = request.marketContext();
        if (market != null) {
            user = user + "\n\n" + market
                    + "\n（以上仅用于把握题材倾向，**不要照抄**其中的作品名或情节）";
            ctx.progress().report(StageKey.SCRIPT, "已载入市场参考（" + market.length() + " 字）");
        }

        // user 在 market 分支被追加过，不是 effectively final，lambda 捕获前先冻结一份
        String finalUser = user;
        Map<String, Object> root = SilflowLlm.withRetry("剧本生成", () -> {
            String raw = SilflowLlm.chat(ctx, system, finalUser);
            Map<String, Object> r = Json.readObject(SilflowLlm.extractJson(raw));
            if (r == null) {
                throw new IllegalStateException("silflow 剧本输出不是合法 JSON 对象；原文片段："
                        + snippet(raw));
            }
            return r;
        });

        List<ScriptDto.Episode> episodes = parseEpisodes(root);

        // ★ 集数校验：不齐直接失败，不给下游留"少一集"的坑
        if (episodes.size() != episodeCount) {
            throw new IllegalStateException("silflow 返回的集数为 " + episodes.size()
                    + "，但要求 " + episodeCount + " 集；拒绝落库（否则下游资产数与预期不符）");
        }
        for (ScriptDto.Episode ep : episodes) {
            if (ep.scenes() == null || ep.scenes().size() != scenesPerEpisode) {
                throw new IllegalStateException("第 " + ep.episodeNo() + " 集场景数为 "
                        + (ep.scenes() == null ? 0 : ep.scenes().size()) + "，要求 " + scenesPerEpisode);
            }
        }

        ScriptDto script = new ScriptDto(
                str(root.get("title"), title),
                str(root.get("logline"), null),
                str(root.get("theme"), theme),
                episodes);

        return new StageResult("silflow",
                "剧本 " + episodes.size() + " 集 × " + scenesPerEpisode + " 场（silflow:"
                        + SilflowLlm.model(ctx) + "）",
                Json.write(script), List.of(), false);
    }

    @SuppressWarnings("unchecked")
    private List<ScriptDto.Episode> parseEpisodes(Map<String, Object> root) {
        Object epsObj = root.get("episodes");
        if (!(epsObj instanceof List)) {
            throw new IllegalStateException("silflow 剧本缺少 episodes 数组");
        }
        List<ScriptDto.Episode> episodes = new ArrayList<>();
        int idx = 1;
        for (Object e : (List<Object>) epsObj) {
            Map<String, Object> em = SilflowLlm.objectOf(e);
            int epNo = intOf(em.get("episodeNo"), idx);

            List<ScriptDto.Scene> scenes = new ArrayList<>();
            Object scObj = em.get("scenes");
            if (scObj instanceof List) {
                int si = 1;
                for (Object s : (List<Object>) scObj) {
                    Map<String, Object> sm = SilflowLlm.objectOf(s);

                    List<ScriptDto.Dialogue> dialogues = new ArrayList<>();
                    Object dObj = sm.get("dialogues");
                    if (dObj instanceof List) {
                        for (Object d : (List<Object>) dObj) {
                            Map<String, Object> dm = SilflowLlm.objectOf(d);
                            dialogues.add(new ScriptDto.Dialogue(
                                    str(dm.get("character"), "未知"),
                                    str(dm.get("text"), ""),
                                    str(dm.get("emotion"), "平静")));
                        }
                    }

                    scenes.add(new ScriptDto.Scene(
                            intOf(sm.get("sceneNo"), si++),
                            str(sm.get("heading"), "未命名场景"),
                            SilflowLlm.strings(sm.get("characters")),
                            dialogues,
                            str(sm.get("visualPrompt"), ""),
                            str(sm.get("mood"), "平缓")));
                }
            }
            episodes.add(new ScriptDto.Episode(epNo, str(em.get("title"), "第 " + epNo + " 集"),
                    str(em.get("synopsis"), null), scenes));
            idx++;
        }
        return episodes;
    }

    private String str(Object o, String fallback) {
        String s = o == null ? null : String.valueOf(o);
        return (s == null || s.isBlank()) ? fallback : s;
    }

    private int intOf(Object o, int fallback) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? fallback : Integer.parseInt(String.valueOf(o));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private String snippet(String s) {
        if (s == null) {
            return "(空)";
        }
        return s.length() <= 300 ? s : s.substring(0, 300) + "…";
    }
}
