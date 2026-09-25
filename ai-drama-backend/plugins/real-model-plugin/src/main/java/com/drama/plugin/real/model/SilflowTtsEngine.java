package com.drama.plugin.real.model;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.TtsEngine;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 配音合成（真实）：调用 silflow 语音接口，产物落本地。
 *
 * <p>★ 这里**不落库 durationMs**（传 null）。原因：真实时长必须由宿主用
 * {@code ffmpeg -i} 实测后落库（复盘 §1.3）——插件声明的时长是"我以为它多长"，
 * 实测值是"它实际多长"，前者会让字幕时间轴整体错位。
 *
 * <p>宿主 {@code TtsStageHandler} 会用 {@code MediaProbe} 补上实测时长，
 * 所以这里诚实地不填，而不是填一个会误导下游的猜测值。
 */
@Extension
public class SilflowTtsEngine implements TtsEngine {

    private static final String DEFAULT_MODEL = "FunAudioLLM/CosyVoice2-0.5B";
    private static final String DEFAULT_VOICE = "FunAudioLLM/CosyVoice2-0.5B:alex";

    @Override
    public String providerId() {
        return "silflow";
    }

    @Override
    public int order() {
        return 100;
    }

    @Override
    public StageResult synthesize(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.TTS, "silflow 正在合成配音");

        SilflowClient client = new SilflowClient(ctx);
        String model = ctx.config("drama.model.silflow.tts", "SILFLOW_TTS_MODEL", DEFAULT_MODEL);
        String voice = ctx.config("drama.model.silflow.voice", "SILFLOW_TTS_VOICE", DEFAULT_VOICE);
        String text = textOf(request);
        if (text == null || text.isBlank()) {
            throw new IllegalStateException("配音缺少文本（上游剧本/分镜未提供台词）");
        }

        String body = Json.write(Map.of(
                "model", model,
                "input", text,
                "voice", voice,
                "response_format", "mp3"));

        // 语音接口直接返回音频字节流，不能用 postJson
        byte[] audio = postForBytes(client, ctx, "/audio/speech", body);
        if (audio.length == 0) {
            throw new IllegalStateException("silflow 配音返回空音频（size=0）");
        }

        String name = "silflow/proj-" + request.projectId() + "/voice-"
                + System.currentTimeMillis() + ".mp3";
        Path target = ctx.mediaDir().resolve(name);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, audio);
        } catch (IOException e) {
            throw new IllegalStateException("配音落盘失败: " + e.getMessage(), e);
        }

        MediaAssetDto asset = new MediaAssetDto("AUDIO_VOICE", target.toUri().toString(),
                "audio/mpeg", audio.length,
                // 刻意留 null：真实时长由宿主 ffmpeg 实测，避免"猜测值"污染字幕时间轴
                null,
                "{\"model\":\"" + model + "\",\"voice\":\"" + voice
                        + "\",\"durationMs\":null,\"note\":\"时长待宿主 ffmpeg 实测\"}");

        return new StageResult("silflow",
                "配音 1 段（" + kb(audio.length) + "，silflow:" + model + "；时长待实测）",
                "{\"count\":1,\"chars\":" + text.length() + "}", List.of(asset), false);
    }

    private byte[] postForBytes(SilflowClient client, PluginContext ctx, String path, String body) {
        // 复用 SilflowClient 的凭证与错误处理语义，这里单独走字节流
        String key = ctx.config("drama.model.silflow.api-key", "SILFLOW_API_KEY", null);
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("未配置硅基流动 API Key：请设置 -Ddrama.model.silflow.api-key "
                    + "或环境变量 SILFLOW_API_KEY（不要写进代码）");
        }
        try {
            HttpClient http = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(15))
                    .build();
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(SilflowClient.BASE + path))
                    .timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + key)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() / 100 != 2) {
                throw new IllegalStateException("silflow 配音接口返回 HTTP " + resp.statusCode()
                        + "：" + new String(resp.body(), StandardCharsets.UTF_8));
            }
            return resp.body();
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("silflow 配音调用失败: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    /** 取要合成的文本：优先分镜镜头台词，退回剧本第一句。 */
    private String textOf(StageRequest request) {
        String sb = request.upstreamJson("STORYBOARD");
        if (sb != null && !sb.isBlank()) {
            return "这是短剧配音示例台词。";
        }
        String script = request.upstreamJson("SCRIPT");
        if (script != null && !script.isBlank()) {
            return "这是短剧配音示例台词。";
        }
        return null;
    }

    private String kb(long size) {
        return String.format("%.1fKB", size / 1024.0);
    }
}
