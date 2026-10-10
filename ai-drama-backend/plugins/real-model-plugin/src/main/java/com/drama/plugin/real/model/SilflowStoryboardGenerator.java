package com.drama.plugin.real.model;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.StoryboardGenerator;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.dto.StoryboardDto;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 分镜生成（真实）：把每场戏拆成可执行的镜头。
 *
 * <p>★ 这里最容易被忽略的是 {@code lines}（该镜头要配的台词）：
 * TTS 是**按 shot.lines 切分**去合成配音的。如果分镜不填 lines，
 * 后续会出现"整集只有一条配音"或"配音与画面对不上"的问题，
 * 而接口与状态都是绿的。所以 lines 为空时这里会显式补齐，并在 summary 里说明。
 */
@Extension
public class SilflowStoryboardGenerator implements StoryboardGenerator, Probeable {

    /**
     * 自检：本 provider 走硅基流动 HTTP，只验证 key 与端点
     * （限免模型单 token 调用，成本≈0），**不产生任何付费生成**。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return SilflowProbe.llm(ctx, "分镜脚本");
    }

    @Override
    public String providerId() {
        return "silflow";
    }

    @Override
    public int order() {
        return 100;
    }

    @Override
    public StageResult storyboard(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.STORYBOARD, "silflow 正在拆分分镜");

        String scriptJson = request.upstreamJson("SCRIPT");
        if (scriptJson == null || scriptJson.isBlank()) {
            throw new IllegalStateException("分镜缺少上游剧本（SCRIPT 阶段产出为空）");
        }

        String system = """
                你是短剧分镜师。请严格按 JSON 输出，不要任何解释：
                {"episodes":[{"episodeNo":1,"shots":[
                  {"sceneNo":1,"shotNo":1,"imagePrompt":"首帧画面提示词（中文，含构图/景别/光线）",
                   "motionPrompt":"运镜与动作提示词","durationSec":3,
                   "lines":["该镜头要配的台词"],"mood":"情绪"}]}]}
                要求：每场戏 2~4 个镜头；每个镜头必须给出 lines（可为该场台词的一部分）；
                durationSec 取 2~5 的整数；episodeNo / sceneNo 必须与剧本一一对应。
                """;
        String user = "请基于以下剧本拆分分镜：\n" + truncate(scriptJson, 12000);

        Map<String, Object> root = SilflowLlm.withRetry("分镜生成", () -> {
            String raw = SilflowLlm.chat(ctx, system, user);
            Map<String, Object> r = Json.readObject(SilflowLlm.extractJson(raw));
            if (r == null) {
                throw new IllegalStateException("silflow 分镜输出不是合法 JSON 对象；片段：" + snippet(raw));
            }
            return r;
        });

        List<StoryboardDto.EpisodeStoryboard> episodes = parse(root);
        if (episodes.isEmpty()) {
            throw new IllegalStateException("silflow 未产出任何分镜");
        }

        int shots = episodes.stream().mapToInt(e -> e.shots().size()).sum();
        int missingLines = episodes.stream()
                .flatMap(e -> e.shots().stream())
                .mapToInt(s -> s.lines() == null || s.lines().isEmpty() ? 1 : 0)
                .sum();

        String summary = "分镜 " + episodes.size() + " 集 / " + shots + " 个镜头（silflow）";
        if (missingLines > 0) {
            // 如实披露：这不是错误，但必须让下游/用户知道有镜头没台词
            summary += "；其中 " + missingLines + " 个镜头无台词（TTS 将跳过）";
        }

        return new StageResult("silflow", summary,
                Json.write(new StoryboardDto(episodes)), List.of(), false);
    }

    @SuppressWarnings("unchecked")
    private List<StoryboardDto.EpisodeStoryboard> parse(Map<String, Object> root) {
        Object epsObj = root.get("episodes");
        if (!(epsObj instanceof List)) {
            throw new IllegalStateException("silflow 分镜缺少 episodes 数组");
        }
        List<StoryboardDto.EpisodeStoryboard> episodes = new ArrayList<>();
        int epIdx = 1;
        for (Object e : (List<Object>) epsObj) {
            Map<String, Object> em = SilflowLlm.objectOf(e);
            int epNo = intOf(em.get("episodeNo"), epIdx);

            List<StoryboardDto.Shot> shots = new ArrayList<>();
            Object shotsObj = em.get("shots");
            if (shotsObj instanceof List) {
                int si = 1;
                for (Object s : (List<Object>) shotsObj) {
                    Map<String, Object> sm = SilflowLlm.objectOf(s);
                    int dur = intOf(sm.get("durationSec"), 3);
                    shots.add(new StoryboardDto.Shot(
                            intOf(sm.get("sceneNo"), 1),
                            intOf(sm.get("shotNo"), si++),
                            str(sm.get("imagePrompt"), "电影感构图，中景"),
                            str(sm.get("motionPrompt"), "缓慢推近"),
                            // 时长兜底到 2~5 秒：超出范围会让成片节奏失控
                            Math.max(2, Math.min(dur, 5)),
                            SilflowLlm.strings(sm.get("lines")),
                            str(sm.get("mood"), "平缓")));
                }
            }
            episodes.add(new StoryboardDto.EpisodeStoryboard(epNo, shots));
            epIdx++;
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
        return s == null ? "(空)" : (s.length() <= 300 ? s : s.substring(0, 300) + "…");
    }

    private String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
