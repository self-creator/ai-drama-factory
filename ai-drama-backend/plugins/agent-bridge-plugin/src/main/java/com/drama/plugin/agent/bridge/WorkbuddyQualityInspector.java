package com.drama.plugin.agent.bridge;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.QualityInspector;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.List;
import java.util.Map;

/**
 * 质量门禁（WorkBuddy 交接）。
 *
 * <p>与 mock 唯一的语义差别：mock 是"一律判过"，这里是**真的逐镜头给分**。
 * 但两者都遵守同一条纪律：**不做随机重生成**。质检结果必须是确定的，
 * 否则回归测试里"镜头数/资产数"会随机波动，"是否跑到终态"这类断言就失去意义。
 *
 * <p>判定仍以"打分 + 理由"的形式落库（{@code QualityDto}），前端面板在任何 provider 下都是同一形状。
 */
@Extension
public class WorkbuddyQualityInspector implements QualityInspector, Probeable {

    /** 低于这个分即判定不合格。 */
    private static final double PASS_LINE = 0.6;

    /**
     * 自检：探交接通道目录（inbox/outbox/archive）是否就绪可写。
     * 外部应答方是否在线**无法**在此确认 —— 见 BridgeProbe 的说明。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return BridgeProbe.check(ctx, "质量门禁");
    }

    @Override
    public String providerId() {
        return AgentBridge.PROVIDER_ID;
    }

    @Override
    public int order() {
        return 10;
    }

    @Override
    public StageResult inspect(StageRequest request, PluginContext ctx) {
        List<Map<String, Object>> shots = BridgeSupport.shotsOf(request);
        if (shots.isEmpty()) {
            throw new IllegalStateException("质检没有可检的镜头清单（上游分镜缺失）");
        }

        StringBuilder list = new StringBuilder();
        for (Map<String, Object> s : shots) {
            list.append("- 第 ").append(s.get("episodeNo")).append(" 集 · 第 ")
                    .append(s.get("sceneNo")).append(" 场 · 第 ")
                    .append(s.get("shotNo")).append(" 镜：")
                    .append(s.get("imagePrompt")).append('\n');
        }

        String sys = """
                你是短剧成片的质量门禁。只输出一个 JSON 对象，不要 markdown 围栏，不要解释。
                你评的是"这个镜头能不能用"，不是"文案好不好"。
                """;
        String user = """
                请逐镜头打分。

                %s

                待检镜头（共 %d 个）：
                %s
                要求：
                - inspected = %d
                - 每个镜头给一条 verdict：{"episodeNo":..,"sceneNo":..,"shotNo":..,
                  "pass":true|false,"score":0.0~1.0,"reason":"一句话理由"}
                - score 反映画面可用性（构图/主体清晰/氛围吻合），0.6 及以上算 pass
                - regenerated / stillFailed：本次不触发重生成，都填 0
                - **不要为了显得严格而故意判不合格**：能让下游继续跑的镜头就判过
                """.formatted(BridgeSupport.specLine(request), shots.size(), list, shots.size());

        String schema = """
                {"inspected":%d,"regenerated":0,"stillFailed":0,
                 "verdicts":[{"episodeNo":1,"sceneNo":1,"shotNo":1,"pass":true,
                   "score":0.9,"reason":"构图完整，主体清晰"}]}
                """.formatted(shots.size());

        Map<String, Object> in = BridgeSupport.inputOf(request);
        in.put("shots", shots);

        Map<String, Object> res = AgentBridge.handoff(ctx, new AgentBridge.BridgeCall(
                request.projectId(), "QualityInspector", StageKey.QUALITY, "json-object",
                schema, sys, user, in));

        String payload = AgentBridge.payloadOf(res);
        Tally tally = tally(payload, shots);

        return new StageResult(AgentBridge.PROVIDER_ID,
                AgentBridge.summaryOf(res, "质检 " + tally.inspected + " 个镜头，"
                        + tally.passed + " 过 / " + tally.failed + " 不合格（WorkBuddy 交接）"),
                payload, List.of(), false);
    }

    private Tally tally(String payload, List<Map<String, Object>> shots) {
        Map<String, Object> root;
        try {
            root = Json.readObject(payload);
        } catch (RuntimeException e) {
            throw new IllegalStateException("质检产出不是 JSON 对象: " + e.getMessage(), e);
        }
        Object v = root.get("verdicts");
        if (!(v instanceof List<?> verdicts) || verdicts.isEmpty()) {
            throw new IllegalStateException("质检产出缺少 verdicts —— 「没给出结论」不等于「检查通过」");
        }
        if (verdicts.size() != shots.size()) {
            throw new IllegalStateException("质检覆盖不全：待检 " + shots.size()
                    + " 个镜头，只有 " + verdicts.size() + " 条结论");
        }
        int passed = 0;
        int failed = 0;
        for (Object o : verdicts) {
            if (!(o instanceof Map<?, ?> m)) {
                throw new IllegalStateException("verdicts 里出现非对象元素");
            }
            Object pass = m.get("pass");
            boolean ok = Boolean.TRUE.equals(pass) || "true".equalsIgnoreCase(String.valueOf(pass));
            double score = 0.0;
            if (m.get("score") instanceof Number n) {
                score = n.doubleValue();
            }
            if (!ok || score < PASS_LINE) {
                failed++;
            } else {
                passed++;
            }
        }
        return new Tally(verdicts.size(), passed, failed);
    }

    private record Tally(int inspected, int passed, int failed) {
    }
}
