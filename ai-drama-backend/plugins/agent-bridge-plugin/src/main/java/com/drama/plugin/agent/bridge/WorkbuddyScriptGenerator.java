package com.drama.plugin.agent.bridge;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.ScriptGenerator;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.DramaSpec;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.List;
import java.util.Map;

/**
 * 剧本生成（WorkBuddy 交接）。
 *
 * <p>沿用 silflow 那条纪律：**模型输出必须校验后才落库**。LLM 会漏字段、少一集、
 * 把 JSON 包在 markdown 围栏里。这里对"集数/场数是否齐全"做硬校验——不齐就抛异常。
 * 理由：一个少了一集的剧本会让下游资产数与预期不符，而这种"数量不对"的问题
 * 在人肉看产物之前是发现不了的。
 */
@Extension
public class WorkbuddyScriptGenerator implements ScriptGenerator, Probeable {

    /**
     * 自检：探交接通道目录（inbox/outbox/archive）是否就绪可写。
     * 外部应答方是否在线**无法**在此确认 —— 见 BridgeProbe 的说明。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return BridgeProbe.check(ctx, "剧本生成");
    }

    @Override
    public String providerId() {
        return AgentBridge.PROVIDER_ID;
    }

    @Override
    public int order() {
        // 数值小者优先：交接通道应压过 silflow（100）与 mock（900）
        return 10;
    }

    @Override
    public StageResult generate(StageRequest request, PluginContext ctx) {
        DramaSpec spec = request.spec();
        int epCount = Math.max(1, spec == null ? 1 : spec.episodeCount());
        int scenesPerEpisode = Math.max(1, spec == null ? 1 : spec.scenesPerEpisode());

        String system = """
                你是一名资深竖屏短剧编剧。风格：强钩子、快节奏、每场都有戏。
                只输出一个 JSON 对象，不要 markdown 代码围栏，不要任何解释性文字。
                """;
        String user = """
                请为下面这部竖屏短剧生成结构化剧本。

                %s

                硬性要求：
                - episodes 数组长度必须**恰好是 %d**
                - 每集的 scenes 数组长度必须**恰好是 %d**
                - 每个 scene 至少 1 条 dialogue，每条 dialogue 都要有 character / text / emotion
                - visualPrompt 用中文，包含景别与光线（它会直接喂给文生图）
                - mood 用一个词，如 紧张 / 平缓 / 温馨 / 激烈 / 忧郁 / 希望
                - sceneNo / episodeNo 从 1 开始连续编号
                """.formatted(BridgeSupport.specLine(request), epCount, scenesPerEpisode);

        // 市场调研前置：宿主注入的当日市场偏好（无快照时为 null）。
        // 放在 hard requirements 之后：本通道的任务书是以文本交接的，硬约束必须更靠前。
        String market = request.marketContext();
        if (market != null) {
            user = user + "\n\n" + market + "\n（以上仅作题材倾向参考，不要照抄作品名或情节）";
        }

        String schema = """
                {"title":"剧名","logline":"一句话卖点","theme":"题材",
                 "episodes":[{"episodeNo":1,"title":"集标题","synopsis":"本集梗概",
                   "scenes":[{"sceneNo":1,"heading":"场景标题",
                     "characters":["角色名"],"mood":"情绪",
                     "visualPrompt":"画面描述（中文）",
                     "dialogues":[{"character":"角色名","text":"台词","emotion":"情绪"}]}]}]}
                """;

        Map<String, Object> res = AgentBridge.handoff(ctx, new AgentBridge.BridgeCall(
                request.projectId(), "ScriptGenerator", StageKey.SCRIPT, "json-object",
                schema, system, user, BridgeSupport.inputOf(request)));

        String payload = AgentBridge.payloadOf(res);
        validate(payload, epCount, scenesPerEpisode);

        return new StageResult(AgentBridge.PROVIDER_ID,
                AgentBridge.summaryOf(res, "剧本 " + epCount + " 集 × " + scenesPerEpisode + " 场（WorkBuddy 交接）"),
                payload, List.of(), false);
    }

    /** 数量对不上就是坏片，宁可显式失败也不要一个"看起来跑通了"的残缺剧本。 */
    private void validate(String payload, int epCount, int scenesPerEpisode) {
        Map<String, Object> root;
        try {
            root = Json.readObject(payload);
        } catch (RuntimeException e) {
            throw new IllegalStateException("剧本产出不是 JSON 对象: " + e.getMessage(), e);
        }
        Object epsRaw = root.get("episodes");
        if (!(epsRaw instanceof List<?> episodes)) {
            throw new IllegalStateException("剧本产出缺少 episodes 数组");
        }
        if (episodes.size() != epCount) {
            throw new IllegalStateException("剧本集数不齐：期望 " + epCount + " 集，实得 "
                    + episodes.size() + " 集（下游资产数会与预期不符，必须重出）");
        }
        for (Object e : episodes) {
            if (!(e instanceof Map<?, ?> em)) {
                throw new IllegalStateException("episodes 里有非对象元素");
            }
            Object scRaw = em.get("scenes");
            int got = scRaw instanceof List<?> l ? l.size() : 0;
            if (got != scenesPerEpisode) {
                throw new IllegalStateException("第 " + em.get("episodeNo") + " 集场数不齐：期望 "
                        + scenesPerEpisode + " 场，实得 " + got + " 场");
            }
        }
    }
}
