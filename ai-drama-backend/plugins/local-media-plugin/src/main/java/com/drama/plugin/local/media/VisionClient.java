package com.drama.plugin.local.media;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.util.Json;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * 视觉模型客户端：把关键帧丢给多模态模型，回答"画面是否符合分镜描述"。
 *
 * <p>只有**内容质检**需要它 —— 技术质检（黑帧/静音/时长/音轨/分辨率）是纯测量，
 * 本地做既更准也更便宜。用模型去测"文件能不能解码"是杀鸡用牛刀，而且牛刀还测不准。
 *
 * <p>★ 这里走的仍然是 OpenAI 兼容的 {@code /chat/completions}，图片用 data URI 内联。
 * 上传前**先缩到 384px**：一是省 token（原图 1.5MB → base64 后 2MB，光传输就亏），
 * 二是很多网关对单请求体有大小限制，原图内联容易直接超限报错。
 *
 * <p>没有配置 API Key 时 {@link #from} 返回 {@code null}，调用方据此**降级为纯技术质检**，
 * 绝不假装做过内容质检。
 */
final class VisionClient {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(VisionClient.class);

    private static final String BASE = "https://api.siliconflow.cn/v1";
    private static final String DEFAULT_MODEL = "Qwen/Qwen3-VL-32B-Instruct";

    /** 送检前的缩略图长边。384 对"判断画面主体是否跑偏"完全够，且足够省 token。 */
    private static final int THUMB_SIZE = 384;

    private final String apiKey;
    private final String model;
    private final Ffmpeg ff;
    private final Path workDir;

    private VisionClient(String apiKey, String model, Ffmpeg ff, Path workDir) {
        this.apiKey = apiKey;
        this.model = model;
        this.ff = ff;
        this.workDir = workDir;
    }

    /** 没配 Key 返回 {@code null}（调用方降级为纯技术质检，并如实说明）。 */
    static VisionClient from(PluginContext ctx, Ffmpeg ff) {
        String key = ctx.config("drama.model.silflow.api-key", "SILFLOW_API_KEY", null);
        if (key == null || key.isBlank()) {
            return null;
        }
        String model = ctx.config("drama.local.quality.vl-model", "LOCAL_QUALITY_VL_MODEL",
                DEFAULT_MODEL);
        return new VisionClient(key, model, ff, ctx.workDir());
    }

    String model() {
        return model;
    }

    /**
     * 判定一张图是否符合描述。
     *
     * @return 模型的原始回答（调用方解析）。失败时抛异常 —— 让质检阶段显式失败，
     *         而不是静默把"没看法"当成"没问题"。
     */
    String judge(Path image, String prompt) throws IOException {
        Path thumb = thumbnail(image);
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(thumb);
        } finally {
            try {
                Files.deleteIfExists(thumb);
            } catch (IOException ignored) {
                // 缩略图清理失败不影响主流程
            }
        }
        String dataUri = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes);

        List<Object> content = new ArrayList<>();
        content.add(Map.of("type", "image_url", "image_url", Map.of("url", dataUri)));
        content.add(Map.of("type", "text", "text", prompt));

        String body = Json.write(Map.of(
                "model", model,
                "messages", List.of(Map.of("role", "user", "content", content)),
                "max_tokens", 256,
                "temperature", 0.0));

        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE + "/chat/completions"))
                .timeout(Duration.ofMinutes(2))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(
                    StandardCharsets.UTF_8));
            if (resp.statusCode() / 100 != 2) {
                throw new IOException("视觉模型返回 HTTP " + resp.statusCode() + "：" + resp.body());
            }
            return extractContent(resp.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("视觉模型调用被中断", e);
        }
    }

    /** 从 {@code {"choices":[{"message":{"content":"..."}}]}} 取回答文本。 */
    private String extractContent(String body) throws IOException {
        try {
            Map<String, Object> root = Json.readObject(body);
            Object choices = root.get("choices");
            if (choices instanceof List<?> list && !list.isEmpty()
                    && list.get(0) instanceof Map<?, ?> first) {
                Object msg = first.get("message");
                if (msg instanceof Map<?, ?> m && m.get("content") != null) {
                    return String.valueOf(m.get("content"));
                }
            }
            throw new IOException("视觉模型响应缺少 choices[0].message.content：" + preview(body));
        } catch (IllegalArgumentException e) {
            throw new IOException("视觉模型响应不是合法 JSON：" + preview(body), e);
        }
    }

    /** 生成缩略图（jpg，长边 384）。ffmpeg 失败时退回原图。 */
    private Path thumbnail(Path image) throws IOException {
        Path out = workDir.resolve("vl-thumb-" + System.currentTimeMillis() + ".jpg");
        try {
            Files.createDirectories(workDir);
        } catch (IOException e) {
            return image;
        }
        List<String> cmd = new ArrayList<>(ff.base("-loglevel", "error", "-y"));
        cmd.add("-i");
        cmd.add(image.toAbsolutePath().toString());
        cmd.add("-vf");
        cmd.add("scale=" + THUMB_SIZE + ":" + THUMB_SIZE + ":force_original_aspect_ratio=decrease");
        cmd.add("-q:v");
        cmd.add("5");
        cmd.add(out.toAbsolutePath().toString());
        Ffmpeg.Result r = ff.exec(cmd, 60);
        if (!r.ok() || !Files.isRegularFile(out)) {
            log.warn("[local] 缩略图生成失败（exit={}），改用原图送检", r.exitCode());
            return image;
        }
        return out;
    }

    private static String preview(String s) {
        if (s == null) {
            return "null";
        }
        return s.length() <= 200 ? s : s.substring(0, 200) + "...";
    }
}
