package com.drama.plugin.real.model;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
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
 *
 * <p>★ 台词来自**上游分镜**的 {@code shots[].lines[]}（{@code StoryboardDto.Shot}
 * 的注释规定 TTS 按此切分）。这一版之前它是常量"这是短剧配音示例台词。"——
 * 台词错了，配音、字幕时间轴、成片就全错了，而接口一直 200。
 *
 * <p>★ 刻意**只合成 1 段**（把本次镜头的全部台词合并），而不是每镜头一段：
 * 现有 {@code SilflowVideoComposer} 用 {@code amix} 混音，而 {@code amix} 是
 * **叠加**不是串联 —— 每镜头一段会让多段配音**同时开播**、互相盖住。
 * 段数这个约定与 mock 的 {@code MockTtsEngine}（同样 1 段）保持一致，
 * 想改成一镜一段必须连合成器的音频拼接一起改（见该类 §1.1 的说明）。
 */
@Extension
public class SilflowTtsEngine implements TtsEngine, Probeable {

    private static final String DEFAULT_MODEL = "FunAudioLLM/CosyVoice2-0.5B";
    private static final String DEFAULT_VOICE = "FunAudioLLM/CosyVoice2-0.5B:alex";

    /**
     * 自检：本 provider 走硅基流动 HTTP，只验证 key 与端点
     * （限免模型单 token 调用，成本≈0），**不产生任何付费生成**。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return SilflowProbe.check(ctx, "配音合成",
                ctx.config("drama.model.silflow.tts", "SILFLOW_TTS_MODEL", "FunAudioLLM/CosyVoice2-0.5B"));
    }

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
        SilflowClient client = new SilflowClient(ctx);
        String model = ctx.config("drama.model.silflow.tts", "SILFLOW_TTS_MODEL", DEFAULT_MODEL);
        String voice = ctx.config("drama.model.silflow.voice", "SILFLOW_TTS_VOICE", DEFAULT_VOICE);

        StoryboardView.ShotPlan plan = StoryboardView.plan(request, ctx);
        List<String> lines = StoryboardView.lines(request.upstreamJson(StageKey.STORYBOARD.name()));
        String text = join(lines);
        if (text == null || text.isBlank()) {
            throw new IllegalStateException("配音缺少文本——上游分镜的 shots[].lines[] 是空的。"
                    + "台词只能从分镜来，不能编一句占位台词（那会让字幕时间轴与画面整体错位）");
        }

        ctx.progress().report(StageKey.TTS, "silflow 正在合成配音（" + lines.size() + " 句）");

        String body = Json.write(Maps.of(
                "model", model,
                "input", text,
                "voice", voice,
                "response_format", "mp3"));

        // 语音接口直接返回音频字节流，不能用 postJson
        byte[] audio = postForBytes(ctx, "/audio/speech", body);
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
                Json.write(Maps.of(
                        "model", model,
                        "voice", voice,
                        "chars", text.length(),
                        "lines", lines.size(),
                        "coveredShots", plan.used().size(),
                        "durationMs", null,
                        "note", "时长待宿主 ffmpeg 实测")));

        String summary = "配音 1 段（" + kb(audio.length) + "，" + lines.size() + " 句台词，silflow:"
                + model + "；时长待实测" + plan.note() + "）";

        return new StageResult("silflow", summary,
                Json.write(Maps.of("count", 1, "chars", text.length(), "lines", lines.size(),
                        "assets", List.of(Maps.of("uri", target.toUri().toString())))),
                List.of(asset), false);
    }

    /** 台词合并成一段：用句号收尾并连成一句，让 TTS 的语气连贯。 */
    private String join(List<String> lines) {
        if (lines.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(l);
        }
        return sb.toString();
    }

    private byte[] postForBytes(PluginContext ctx, String path, String body) {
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

    private String kb(long size) {
        return String.format("%.1fKB", size / 1024.0);
    }
}
