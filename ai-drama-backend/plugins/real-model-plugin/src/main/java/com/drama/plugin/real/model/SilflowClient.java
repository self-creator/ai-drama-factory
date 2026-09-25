package com.drama.plugin.real.model;

import com.drama.plugin.api.PluginContext;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * 硅基流动（silflow）HTTP 客户端。
 *
 * <p>集中处理四件事：凭证读取、鉴权头、超时、错误信息可操作化。
 *
 * <p>★ 关于凭证：只从 {@code PluginContext} / System property / 环境变量读，
 * **绝不打进日志**。历史上把 key 打进日志的后果是——它进了日志文件、进了工单截图，
 * 最后只能整体轮换。
 *
 * <p>★ 关于超时：图生视频是异步长任务（{@code Wan2.2-I2V-A14B} 高峰期排队实测 &gt;34 分钟），
 * 所以超时必须可配，默认 30 分钟。
 */
final class SilflowClient {

    static final String BASE = "https://api.siliconflow.cn/v1";

    private static final String PROP_KEY = "drama.model.silflow.api-key";
    private static final String ENV_KEY = "SILFLOW_API_KEY";
    private static final String PROP_TIMEOUT = "drama.model.silflow.video-timeout-min";
    private static final String ENV_TIMEOUT = "SILFLOW_VIDEO_TIMEOUT_MIN";

    private final String apiKey;
    private final HttpClient http;

    SilflowClient(PluginContext ctx) {
        this.apiKey = ctx.config(PROP_KEY, ENV_KEY, null);
        this.http = HttpClient.newBuilder()
                // 视频是轮询式长任务，连接超时短一点、整体超时由请求级控制
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    boolean ready() {
        return apiKey != null && !apiKey.isBlank();
    }

    /** 视频任务整体超时（分钟）。 */
    int videoTimeoutMinutes(PluginContext ctx) {
        String raw = ctx.config(PROP_TIMEOUT, ENV_TIMEOUT, "30");
        try {
            int v = Integer.parseInt(raw.trim());
            // 历史实测 >34 分钟，所以允许配大；但低于 5 分钟必然误杀
            return Math.max(5, v);
        } catch (NumberFormatException e) {
            return 30;
        }
    }

    String postJson(String path, String jsonBody, Duration timeout) {
        requireKey();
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
        requireKey();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE + path))
                .timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .GET()
                .build();
        return send(req, path);
    }

    /** 下载产物到目标文件。 */
    long download(String url, Path target) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofMinutes(10))
                    .GET()
                    .build();
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() / 100 != 2) {
                throw new IllegalStateException("下载产物失败：HTTP " + resp.statusCode() + "（" + url + "）");
            }
            Files.createDirectories(target.getParent());
            Files.write(target, resp.body());
            return resp.body().length;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("下载产物失败: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage(), e);
        }
    }

    private String send(HttpRequest req, String path) {
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() / 100 != 2) {
                // ★ 把状态码与响应体带上：401 与 429 的处理方式完全不同，必须能区分
                throw new IllegalStateException("silflow 接口 " + path + " 返回 HTTP "
                        + resp.statusCode() + "：" + truncate(resp.body(), 500));
            }
            return resp.body();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("silflow 接口 " + path + " 调用失败: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    private void requireKey() {
        if (!ready()) {
            throw new IllegalStateException("未配置硅基流动 API Key：请设置 -D" + PROP_KEY
                    + " 或环境变量 " + ENV_KEY + "（不要写进代码）");
        }
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return "(空响应)";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
