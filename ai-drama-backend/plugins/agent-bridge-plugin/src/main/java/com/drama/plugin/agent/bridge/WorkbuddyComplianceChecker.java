package com.drama.plugin.agent.bridge;

import com.drama.plugin.api.ComplianceChecker;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.List;
import java.util.Map;

/**
 * 合规检查（WorkBuddy 交接）。
 *
 * <p>★ 这里有一条不可让渡的纪律（与 {@code ComplianceStageHandler} 的注释同源）：
 * **LLM 调用失败必须抛异常**。把"未完成检查"当成"检查通过"是合规场景最危险的行为。
 * 交接通道的失败语义天然满足它——超时、响应非法、缺 payloadJson 全都直接抛，
 * 不存在"静默判过"的路径。
 */
@Extension
public class WorkbuddyComplianceChecker implements ComplianceChecker, Probeable {

    /**
     * 自检：探交接通道目录（inbox/outbox/archive）是否就绪可写。
     * 外部应答方是否在线**无法**在此确认 —— 见 BridgeProbe 的说明。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return BridgeProbe.check(ctx, "合规检查");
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
    public StageResult check(StageRequest request, PluginContext ctx) {
        String script = BridgeSupport.upstreamJson(request, StageKey.SCRIPT);
        if (script == null || script.isBlank()) {
            throw new IllegalStateException("合规检查缺少上游剧本（SCRIPT 未产出或未注入），拒绝在无内容可查的情况下判通过");
        }

        String system = """
                你是短剧内容的合规审查员。只输出一个 JSON 对象，不要 markdown 围栏，不要解释。
                判定标准：暴力血腥、涉黄低俗、敏感词、版权风险（真实品牌/真实人物）、价值导向。
                """;
        String user = """
                请审查下面这份短剧剧本，逐项给出结论。

                %s

                要求：
                - passed：布尔，有任何 HIGH 级问题就是 false
                - score：0-100 整数
                - issues：数组，元素形如 {"severity":"HIGH|MEDIUM|LOW","category":"...","detail":"...","suggestion":"..."}
                - summary：一句话结论，必须说明一共查了哪几项
                - 干净的内容请如实判 passed=true、issues=[]，不要为了显得尽责而硬造问题
                """.formatted(BridgeSupport.specLine(request));

        String schema = """
                {"passed":true,"score":100,
                 "issues":[{"severity":"LOW","category":"...","detail":"...","suggestion":"..."}],
                 "summary":"..."}
                """;

        Map<String, Object> in = BridgeSupport.inputOf(request);
        in.put("scriptJson", BridgeSupport.parseOrRaw(script));

        Map<String, Object> res = AgentBridge.handoff(ctx, new AgentBridge.BridgeCall(
                request.projectId(), "ComplianceChecker", StageKey.COMPLIANCE, "json-object",
                schema, system, user, in));

        String payload = AgentBridge.payloadOf(res);
        validate(payload);

        Object passed = Json.get(safe(payload), "passed");
        String tail = Boolean.FALSE.equals(passed) || "false".equalsIgnoreCase(String.valueOf(passed))
                ? "（有未通过项，见产出明细）" : "通过";
        return new StageResult(AgentBridge.PROVIDER_ID,
                AgentBridge.summaryOf(res, "合规审查" + tail + "（WorkBuddy 交接）"),
                payload, List.of(), false);
    }

    private void validate(String payload) {
        Map<String, Object> root = safe(payload);
        if (!root.containsKey("passed")) {
            throw new IllegalStateException("合规产出缺少 passed 字段——"
                    + "\"没写结论\"不等于\"检查通过\"，必须显式给出判定");
        }
    }

    private Map<String, Object> safe(String payload) {
        try {
            return Json.readObject(payload);
        } catch (RuntimeException e) {
            throw new IllegalStateException("合规产出不是 JSON 对象: " + e.getMessage(), e);
        }
    }
}
