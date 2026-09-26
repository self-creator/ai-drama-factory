package com.drama.plugin.agent.bridge;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.TextOptimizer;
import com.drama.plugin.api.dto.OptimizeRequest;
import com.drama.plugin.api.dto.OptimizeResult;
import com.drama.plugin.api.util.Json;

import java.util.LinkedHashMap;
import java.util.Map;

import org.pf4j.Extension;

/**
 * 文本优化（WorkBuddy 交接）。
 *
 * <p>注意这是**唯一不绑定工序**的交接能力（人工干预面板按需调用），所以它没有 {@code StageKey}，
 * 请求里的 stage 字段如实填用户当前所在的工序名，供 Agent 判断上下文。
 *
 * <p>守住 SPI 那条纪律：**优化结果只是候选，不写库**。这里把 Agent 的产出原样装进
 * {@link OptimizeResult} 返回，是否采纳完全由用户在面板上决定。
 */
@Extension
public class WorkbuddyTextOptimizer implements TextOptimizer, Probeable {

    /**
     * 自检：探交接通道目录（inbox/outbox/archive）是否就绪可写。
     * 外部应答方是否在线**无法**在此确认 —— 见 BridgeProbe 的说明。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return BridgeProbe.check(ctx, "文本优化");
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
    public OptimizeResult optimize(OptimizeRequest request, PluginContext ctx) {
        String instruction = request.instruction() == null || request.instruction().isBlank()
                ? "保持原意，增强画面感与节奏" : request.instruction();

        String sys = """
                你是竖屏短剧的文字润色师。只输出一个 JSON 对象，不要 markdown 围栏，不要解释。
                你只改这一段文字，不新增情节、不改变事实。
                """;
        String user = """
                请润色下面这段文本。

                所属工序：%s
                字段：%s
                用户要求：%s

                原文：
                %s

                要求：
                - text：润色后的文本（**只回这一段**，不要加引号、不要加前后缀）
                - notes：一句话说明改了什么。不允许留空——用户要靠它判断值不值得采纳
                - 如果原文已经足够好，可以只做极轻微调整，但 notes 仍要写清依据
                """.formatted(request.stage(), request.field(), instruction, request.text());

        String schema = """
                {"text":"润色后的文本","notes":"一句话说明改了什么"}
                """;

        Map<String, Object> in = new LinkedHashMap<>();
        in.put("stage", request.stage());
        in.put("field", request.field());
        in.put("instruction", instruction);
        in.put("originalText", request.text());
        in.put("context", BridgeSupport.parseOrRaw(request.contextJson()));

        Map<String, Object> res = AgentBridge.handoff(ctx, new AgentBridge.BridgeCall(
                request.projectId(), "TextOptimizer", null, "json-object",
                schema, sys, user, in));

        Map<String, Object> root;
        try {
            root = Json.readObject(AgentBridge.payloadOf(res));
        } catch (RuntimeException e) {
            throw new IllegalStateException("文本优化产出不是 JSON 对象: " + e.getMessage(), e);
        }
        String text = Json.str(root, "text");
        String notes = Json.str(root, "notes");
        if (text == null || text.isBlank()) {
            throw new IllegalStateException("文本优化没有回写 text —— 空优化结果比失败更糟："
                    + "用户会以为自己的稿子被清空了");
        }
        if (notes == null || notes.isBlank()) {
            throw new IllegalStateException("文本优化没有回写 notes —— 用户无法判断是否值得采纳");
        }
        return OptimizeResult.of(AgentBridge.PROVIDER_ID, text, notes);
    }
}
