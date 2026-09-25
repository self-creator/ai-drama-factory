package com.drama.plugin.volc.ark;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 方舟对话补全封装（OpenAI 兼容形状）。
 *
 * <p>与 silflow 的差异只在 base URL、鉴权与 {@code model} 取值（方舟填 endpointId）。
 */
final class VolcArkLlm {

    private static final Duration TIMEOUT = Duration.ofMinutes(5);

    private VolcArkLlm() {
    }

    static String chat(PluginContext ctx, String systemPrompt, String userPrompt) {
        VolcArkClient client = new VolcArkClient(ctx);
        if (!client.ready()) {
            throw new IllegalStateException("火山方舟未就绪：请同时配置 API Key 与 endpointId"
                    + "（endpointId 是推理接入点 ID，不是模型名）");
        }
        String body = Json.write(Map.of(
                "model", client.endpointId(),
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userPrompt)),
                "temperature", 0.7,
                "stream", false));

        String resp = client.postJson("/chat/completions", body, TIMEOUT);
        return extractContent(resp);
    }

    @SuppressWarnings("unchecked")
    private static String extractContent(String respJson) {
        Object root = Json.read(respJson);
        if (!(root instanceof Map)) {
            throw new IllegalStateException("方舟 LLM 响应不是 JSON 对象");
        }
        Object choices = ((Map<String, Object>) root).get("choices");
        if (!(choices instanceof List) || ((List<?>) choices).isEmpty()) {
            throw new IllegalStateException("方舟 LLM 响应缺少 choices");
        }
        Object first = ((List<?>) choices).get(0);
        if (!(first instanceof Map)) {
            throw new IllegalStateException("方舟 LLM choices[0] 不是对象");
        }
        Object message = ((Map<String, Object>) first).get("message");
        if (!(message instanceof Map)) {
            throw new IllegalStateException("方舟 LLM choices[0].message 缺失");
        }
        Object content = ((Map<String, Object>) message).get("content");
        if (content == null) {
            throw new IllegalStateException("方舟 LLM 返回空内容");
        }
        return String.valueOf(content);
    }

    static StageResult notReady(String capability) {
        throw new IllegalStateException("火山方舟未配置凭证，无法执行 " + capability
                + "；请在 -Ddrama.model.volc-ark.api-key 与 -Ddrama.model.volc-ark.endpoint-id 中配置后重试");
    }
}
