package com.drama.plugin.volc.ark;

import com.drama.plugin.api.PluginContext;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 火山方舟（volc-ark）HTTP 客户端。
 *
 * <p>与 silflow 的差别不只是 URL：方舟用**两个 ID**——{@code endpointId}（推理接入点）
 * 而不是模型名。这是最容易搞混的地方：填模型名会返回 404/400，
 * 而错误信息通常不会告诉你"你填错了哪个字段"。
 *
 * <p>★ 配置（System property → 环境变量）：
 * <ul>
 *   <li>{@code drama.model.volc-ark.api-key} / {@code VOLC_ARK_API_KEY}</li>
 *   <li>{@code drama.model.volc-ark.endpoint-id} / {@code VOLC_ARK_ENDPOINT_ID}</li>
 * </ul>
 *
 * <p>README 明确记录：**TTS 需另配 key，故未实现**。所以本插件不实现 {@code TtsEngine}——
 * 与其实现一个"不配 key 就 401"的能力去污染选型，不如干脆不登记（这与
 * "让算法把它选出来比没得选更糟"是同一个判断）。
 */
final class VolcArkClient {

    static final String BASE = "https://ark.cn-beijing.volces.com/api/v3";

    private static final String PROP_KEY = "drama.model.volc-ark.api-key";
    private static final String ENV_KEY = "VOLC_ARK_API_KEY";
    private static final String PROP_ENDPOINT = "drama.model.volc-ark.endpoint-id";
    private static final String ENV_ENDPOINT = "VOLC_ARK_ENDPOINT_ID";

    private final String apiKey;
    private final String endpointId;
    private final HttpClient http;

    VolcArkClient(PluginContext ctx) {
        this.apiKey = ctx.config(PROP_KEY, ENV_KEY, null);
        this.endpointId = ctx.config(PROP_ENDPOINT, ENV_ENDPOINT, null);
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    boolean ready() {
        return apiKey != null && !apiKey.isBlank()
                && endpointId != null && !endpointId.isBlank();
    }

    String endpointId() {
        return endpointId;
    }

    String postJson(String path, String jsonBody, Duration timeout) {
        requireReady();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE + path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                .build();
        return send(req, path);
    }

    String getJson(String path, Duration timeout) {
        requireReady();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE + path))
                .timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .GET()
                .build();
        return send(req, path);
    }

    long download(String url, java.nio.file.Path target) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofMinutes(10))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() / 100 != 2) {
                throw new IllegalStateException("下载方舟产物失败：HTTP " + resp.statusCode());
            }
            java.nio.file.Files.createDirectories(target.getParent());
            java.nio.file.Files.write(target, resp.body());
            return resp.body().length;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("下载方舟产物失败: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    private String send(HttpRequest req, String path) {
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() / 100 != 2) {
                throw new IllegalStateException("方舟接口 " + path + " 返回 HTTP " + resp.statusCode()
                        + "：" + truncate(resp.body(), 500));
            }
            return resp.body();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("方舟接口 " + path + " 调用失败: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    private void requireReady() {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("未配置火山方舟 API Key：请设置 -D" + PROP_KEY
                    + " 或环境变量 " + ENV_KEY);
        }
        if (endpointId == null || endpointId.isBlank()) {
            throw new IllegalStateException("未配置火山方舟推理接入点：请设置 -D" + PROP_ENDPOINT
                    + " 或环境变量 " + ENV_ENDPOINT
                    + "。注意这里要填 endpointId（接入点 ID），不是模型名");
        }
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return "(空响应)";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
