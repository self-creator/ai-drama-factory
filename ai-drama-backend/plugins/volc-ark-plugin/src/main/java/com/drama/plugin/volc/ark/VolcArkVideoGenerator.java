package com.drama.plugin.volc.ark;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.VideoGenerator;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 图生视频（火山方舟）：提交异步任务并轮询。
 *
 * <p>与 silflow 一样是长任务：每次轮询都上报进度，超时可配。
 * 方舟的计价口径是"按分辨率 + 时长折算"（README 表格），
 * 所以这里把实际使用的分辨率写进 metaJson，便于事后对账。
 */
@Extension
public class VolcArkVideoGenerator implements VideoGenerator {

    private static final Duration POLL_INTERVAL = Duration.ofSeconds(10);
    private static final String RESOLUTION = "720p";

    @Override
    public String providerId() {
        return "volc-ark";
    }

    @Override
    public int order() {
        return 200;
    }

    @Override
    public StageResult video(StageRequest request, PluginContext ctx) {
        VolcArkClient client = new VolcArkClient(ctx);
        if (!client.ready()) {
            throw new IllegalStateException("火山方舟未就绪（缺 API Key 或 endpointId），无法提交视频任务");
        }

        int timeoutMin = intConfig(ctx, "drama.model.volc-ark.video-timeout-min", 30);
        ctx.progress().report(StageKey.VIDEO, "volc-ark 正在提交视频任务");

        String submitBody = Json.write(Map.of(
                "model", client.endpointId(),
                "content", List.of(Map.of(
                        "type", "text",
                        "text", "缓慢推近，人物轻微动作，电影感运镜")),
                "resolution", RESOLUTION));
        String submitResp = client.postJson("/contents/generations/tasks", submitBody,
                Duration.ofMinutes(2));

        String taskId = str(Json.get(Json.readObject(submitResp), "id"));
        if (taskId == null) {
            throw new IllegalStateException("volc-ark 视频提交未返回任务 id；响应片段：" + snippet(submitResp));
        }

        long start = System.currentTimeMillis();
        long deadline = start + timeoutMin * 60_000L;
        String videoUrl = null;
        String lastStatus = "unknown";

        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(POLL_INTERVAL.toMillis());
            } catch (InterruptedException e) {
                // ★ 恢复中断标志：否则上层超时/取消机制会失效
                Thread.currentThread().interrupt();
                throw new IllegalStateException("volc-ark 视频任务被中断", e);
            }

            long waitedSec = (System.currentTimeMillis() - start) / 1000;
            String statusResp = client.getJson("/contents/generations/tasks/" + taskId,
                    Duration.ofSeconds(30));
            Map<String, Object> st = Json.readObject(statusResp);
            lastStatus = str(Json.get(st, "status"));
            ctx.progress().report(StageKey.VIDEO,
                    "volc-ark 视频任务 " + lastStatus + "（已等待 " + waitedSec + "s）",
                    0, waitedSec * 1000);

            if ("succeeded".equalsIgnoreCase(lastStatus) || "success".equalsIgnoreCase(lastStatus)) {
                videoUrl = str(Json.get(st, "content", "video_url"));
                if (videoUrl == null) {
                    videoUrl = str(Json.get(st, "video_url"));
                }
                if (videoUrl == null) {
                    throw new IllegalStateException("volc-ark 视频成功但未返回 video_url");
                }
                break;
            }
            if ("failed".equalsIgnoreCase(lastStatus)) {
                throw new IllegalStateException("volc-ark 视频任务失败："
                        + str(Json.get(st, "error", "message")));
            }
        }

        if (videoUrl == null) {
            throw new IllegalStateException("volc-ark 视频任务在 " + timeoutMin + " 分钟内未完成"
                    + "（最后状态 " + lastStatus + "）。可用 -Ddrama.model.volc-ark.video-timeout-min=60 "
                    + "上调后从 VIDEO 阶段重试");
        }

        String name = "volc-ark/proj-" + request.projectId() + "/video-"
                + System.currentTimeMillis() + ".mp4";
        Path target = ctx.mediaDir().resolve(name);
        long size = client.download(videoUrl, target);
        if (size <= 0) {
            throw new IllegalStateException("volc-ark 视频产物为空文件（size=0）");
        }

        MediaAssetDto asset = new MediaAssetDto("VIDEO", target.toUri().toString(),
                "video/mp4", size, null,
                "{\"provider\":\"volc-ark\",\"taskId\":\"" + taskId
                        + "\",\"resolution\":\"" + RESOLUTION
                        + "\",\"waitedSec\":" + (System.currentTimeMillis() - start) / 1000 + "}");

        return new StageResult("volc-ark",
                "镜头视频 1 段（" + mb(size) + "，等待 "
                        + (System.currentTimeMillis() - start) / 1000 + "s，volc-ark）",
                "{\"count\":1}", List.of(asset), false);
    }

    private int intConfig(PluginContext ctx, String key, int fallback) {
        String raw = ctx.config(key, null, null);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Math.max(5, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private String mb(long size) {
        return String.format("%.2fMB", size / 1024.0 / 1024.0);
    }

    private String snippet(String s) {
        return s == null ? "(空)" : (s.length() <= 300 ? s : s.substring(0, 300) + "…");
    }
}
