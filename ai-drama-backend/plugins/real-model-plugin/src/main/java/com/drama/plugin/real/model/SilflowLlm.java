package com.drama.plugin.real.model;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.util.Json;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 对话补全（chat/completions）封装。
 *
 * <p>被剧本/合规/角色/分镜四处复用：它们的差别只在提示词与解析，不该各写一遍 HTTP。
 */
final class SilflowLlm {

    private static final Logger log = LoggerFactory.getLogger(SilflowLlm.class);

    /** 默认模型；可由 {@code drama.model.silflow.llm} 覆盖。 */
    private static final String DEFAULT_MODEL = "Qwen/Qwen2.5-72B-Instruct";
    private static final Duration TIMEOUT = Duration.ofMinutes(5);

    /** 重试前 backoff：3 秒（给远端限流/抖动一个缓冲）。 */
    private static final long RETRY_BACKOFF_MS = 3_000;

    private SilflowLlm() {
    }

    static String model(PluginContext ctx) {
        return ctx.config("drama.model.silflow.llm", "SILFLOW_LLM", DEFAULT_MODEL);
    }

    /**
     * 发起一次对话补全，返回助手消息文本。
     *
     * @param systemPrompt 系统提示词
     * @param userPrompt   用户提示词
     */
    static String chat(PluginContext ctx, String systemPrompt, String userPrompt) {
        SilflowClient client = new SilflowClient(ctx);
        String body = Json.write(Map.of(
                "model", model(ctx),
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userPrompt)),
                "temperature", 0.7,
                "stream", false));

        String resp = client.postJson("/chat/completions", body, TIMEOUT);
        return extractContent(resp);
    }

    /**
     * 带一次自动重试的完整调用单元（请求 + 抠 JSON + 解析）。
     *
     * <p>2026-10-11 实踩：LLM 长 JSON（分镜）会被 max_tokens 截断，截断在**解析时**才暴露；
     * 重试必须包住整个"chat + extract + parse"，只在 chat 层重试盖不住解析失败。
     * 首次失败（网络抖动/截断/空内容）→ 日志 + 3s backoff → 再试一次；
     * 第二次仍失败则原样抛出（显式失败优于静默降级）。
     */
    static <T> T withRetry(String purpose, Supplier<T> call) {
        try {
            return call.get();
        } catch (RuntimeException first) {
            log.warn("[silflow-llm] {} 首次调用失败（{}），{}ms 后自动重试一次",
                    purpose, first.getMessage(), RETRY_BACKOFF_MS);
            try {
                Thread.sleep(RETRY_BACKOFF_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw first;
            }
            return call.get();
        }
    }

    /** {@link #chat} + {@link #extractJson} + 解析为 JSON 对象，整体重试一次。 */
    static Map<String, Object> chatJsonObject(PluginContext ctx, String systemPrompt, String userPrompt) {
        return withRetry("chatJsonObject", () ->
                Json.readObject(extractJson(chat(ctx, systemPrompt, userPrompt))));
    }

    /** {@link #chat} + {@link #extractJsonArray} + 解析为 JSON 数组，整体重试一次。 */
    static List<Object> chatJsonArray(PluginContext ctx, String systemPrompt, String userPrompt) {
        return withRetry("chatJsonArray", () -> {
            Object parsed = Json.read(extractJsonArray(chat(ctx, systemPrompt, userPrompt)));
            if (!(parsed instanceof List<?> list)) {
                throw new IllegalStateException("silflow LLM 输出不是 JSON 数组");
            }
            @SuppressWarnings("unchecked")
            List<Object> typed = (List<Object>) list;
            return typed;
        });
    }

    @SuppressWarnings("unchecked")
    private static String extractContent(String respJson) {
        Object root = Json.read(respJson);
        if (!(root instanceof Map)) {
            throw new IllegalStateException("silflow LLM 响应不是 JSON 对象：" + truncate(respJson));
        }
        Object choices = ((Map<String, Object>) root).get("choices");
        if (!(choices instanceof List) || ((List<?>) choices).isEmpty()) {
            throw new IllegalStateException("silflow LLM 响应缺少 choices：" + truncate(respJson));
        }
        Object first = ((List<?>) choices).get(0);
        if (!(first instanceof Map)) {
            throw new IllegalStateException("silflow LLM choices[0] 不是对象");
        }
        Object message = ((Map<String, Object>) first).get("message");
        if (!(message instanceof Map)) {
            throw new IllegalStateException("silflow LLM choices[0].message 缺失");
        }
        Object content = ((Map<String, Object>) message).get("content");
        if (content == null) {
            throw new IllegalStateException("silflow LLM 返回空内容");
        }
        return String.valueOf(content);
    }

    /**
     * 从 LLM 输出里抠出 JSON。
     *
     * <p>模型经常把 JSON 包在 ```json 代码块里，或在前后加解释性文字。
     * 直接 {@code Json.read} 会失败，所以这里做一次"抓第一个平衡的 { }"的容错。
     */
    static String extractJson(String text) {
        if (text == null) {
            return "{}";
        }
        String s = text.trim();
        int fence = s.indexOf("```");
        if (fence >= 0) {
            int start = s.indexOf('\n', fence);
            int end = s.indexOf("```", start + 1);
            if (start > 0 && end > start) {
                s = s.substring(start + 1, end).trim();
                // 去掉可能的 json 语言标注残留
                if (s.startsWith("json")) {
                    s = s.substring(4).trim();
                }
            }
        }
        int open = s.indexOf('{');
        if (open < 0) {
            return "{}";
        }
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) {
                esc = false;
                continue;
            }
            if (c == '\\') {
                esc = true;
                continue;
            }
            if (c == '"') {
                inStr = !inStr;
                continue;
            }
            if (inStr) {
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return s.substring(open, i + 1);
                }
            }
        }
        // 不完整时退回原文，让上层报错时能看到真实内容
        return s.substring(open);
    }

    /**
     * 从 LLM 输出里抠出 JSON 数组（角色设定这类顶层为数组的产出用）。
     *
     * <p>与 {@link #extractJson} 同样处理 ```json 代码块与前置说明文字，
     * 但按 {@code [ ]} 找平衡区间。
     */
    static String extractJsonArray(String text) {
        String s = text == null ? "" : text.trim();
        int fence = s.indexOf("```");
        if (fence >= 0) {
            int start = s.indexOf('\n', fence);
            int end = s.indexOf("```", start + 1);
            if (start > 0 && end > start) {
                s = s.substring(start + 1, end).trim();
                if (s.startsWith("json")) {
                    s = s.substring(4).trim();
                }
            }
        }
        int open = s.indexOf('[');
        if (open < 0) {
            return "[]";
        }
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) {
                esc = false;
                continue;
            }
            if (c == '\\') {
                esc = true;
                continue;
            }
            if (c == '"') {
                inStr = !inStr;
                continue;
            }
            if (inStr) {
                continue;
            }
            if (c == '[') {
                depth++;
            } else if (c == ']') {
                depth--;
                if (depth == 0) {
                    return s.substring(open, i + 1);
                }
            }
        }
        return s.substring(open);
    }

    static List<String> strings(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List) {
            for (Object e : (List<?>) o) {
                if (e != null) {
                    out.add(String.valueOf(e));
                }
            }
        }
        return out;
    }

    static Map<String, Object> objectOf(Object o) {
        if (o instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) o;
            return m;
        }
        return new LinkedHashMap<>();
    }

    private static String truncate(String s) {
        if (s == null) {
            return "(空)";
        }
        return s.length() <= 400 ? s : s.substring(0, 400) + "…";
    }
}
