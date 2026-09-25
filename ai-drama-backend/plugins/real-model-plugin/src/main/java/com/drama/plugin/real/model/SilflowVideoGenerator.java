package com.drama.plugin.real.model;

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
 * 图生视频（真实）：提交异步任务并轮询直到出结果。
 *
 * <p>★ 三个必须理解的现实约束：
 *
 * <ol>
 *   <li><b>这是长任务</b>。{@code Wan2.2-I2V-A14B} 高峰期排队实测可 &gt;34 分钟，
 *       所以超时必须可配（{@code drama.model.silflow.video-timeout-min}，默认 30）。
 *       超时太短会把"正在排队"误判成"失败"，而它其实马上就好了。</li>
 *   <li><b>必须上报排队进度</b>。用户看到"卡住 20 分钟没动静"会以为系统挂了，
 *       所以每次轮询都通过 {@code ProgressReporter} 上报，界面能显示"排队中，已等待 N 秒"。</li>
 *   <li><b>产物必须落本地</b>，理由同文生图。</li>
 * </ol>
 */
@Extension
public class SilflowVideoGenerator implements VideoGenerator {

    private static final String DEFAULT_MODEL = "Wan-AI/Wan2.2-I2V-A14B";
    /** 轮询间隔：太密会被限流，太疏会让"排队进度"看起来卡顿。 */
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(10);

    @Override
    public String providerId() {
        return "silflow";
    }

    @Override
    public int order() {
        return 100;
    }

    @Override
    public StageResult video(StageRequest request, PluginContext ctx) {
        SilflowClient client = new SilflowClient(ctx);
        String model = ctx.config("drama.model.silflow.video", "SILFLOW_VIDEO_MODEL", DEFAULT_MODEL);
        int timeoutMin = client.videoTimeoutMinutes(ctx);

        String imageUri = pickImageUri(request);
        if (imageUri == null) {
            throw new IllegalStateException("图生视频缺少输入图（上游 IMAGE 阶段产出为空）");
        }

        ctx.progress().report(StageKey.VIDEO, "silflow 正在提交视频任务（" + model + "）");

        String submitBody = Json.write(Map.of(
                "model", model,
                "image", imageUri,
                "prompt", motionPrompt(request),
                "image_size", "1280x720"));
        String submitResp = client.postJson("/video/submit", submitBody, Duration.ofMinutes(2));

        String requestId = str(Json.get(Json.readObject(submitResp), "requestId"));
        if (requestId == null) {
            throw new IllegalStateException("silflow 视频提交未返回 requestId；响应片段：" + snippet(submitResp));
        }

        long deadline = System.currentTimeMillis() + timeoutMin * 60_000L;
        long start = System.currentTimeMillis();
        String videoUrl = null;
        int pollCount = 0;

        while (System.currentTimeMillis() < deadline) {
            sleep(POLL_INTERVAL, ctx);
            pollCount++;
            long waitedSec = (System.currentTimeMillis() - start) / 1000;

            String statusResp = client.getJson("/video/status?requestId=" + requestId,
                    Duration.ofSeconds(30));
            Map<String, Object> st = Json.readObject(statusResp);
            String status = str(Json.get(st, "status"));

            // 每次轮询都上报：让界面能显示"排队中，已等待 N 秒"而不是一直转圈（复盘 §3.4）
            ctx.progress().report(StageKey.VIDEO,
                    "silflow 视频任务 " + status + "（已等待 " + waitedSec + "s）",
                    0, waitedSec * 1000);

            if ("Succeed".equalsIgnoreCase(status) || "SUCCESS".equalsIgnoreCase(status)) {
                videoUrl = extractVideoUrl(st);
                if (videoUrl == null) {
                    throw new IllegalStateException("silflow 视频任务成功但未返回视频地址；响应：" + snippet(statusResp));
                }
                break;
            }
            if ("Failed".equalsIgnoreCase(status) || "FAILED".equalsIgnoreCase(status)) {
                throw new IllegalStateException("silflow 视频任务失败：" + str(Json.get(st, "reason")));
            }
        }

        if (videoUrl == null) {
            throw new IllegalStateException("silflow 视频任务在 " + timeoutMin + " 分钟内未完成"
                    + "（已轮询 " + pollCount + " 次）。高峰期排队可能超过该时长，"
                    + "可用 -Ddrama.model.silflow.video-timeout-min=<更大值> 上调后从 VIDEO 阶段重试");
        }

        String name = "silflow/proj-" + request.projectId() + "/video-"
                + System.currentTimeMillis() + ".mp4";
        Path target = ctx.mediaDir().resolve(name);
        long size = client.download(videoUrl, target);
        if (size <= 0) {
            throw new IllegalStateException("silflow 视频产物为空文件（size=0）");
        }

        MediaAssetDto asset = new MediaAssetDto("VIDEO", target.toUri().toString(),
                "video/mp4", size, null,
                "{\"model\":\"" + model + "\",\"requestId\":\"" + requestId
                        + "\",\"sourceUrl\":\"" + videoUrl + "\",\"waitedSec\":"
                        + (System.currentTimeMillis() - start) / 1000 + "}");

        return new StageResult("silflow",
                "镜头视频 1 段（" + mb(size) + "，等待 "
                        + (System.currentTimeMillis() - start) / 1000 + "s，silflow:" + model + "）",
                "{\"count\":1}", List.of(asset), false);
    }

    private String pickImageUri(StageRequest request) {
        return request.upstreamJson("IMAGE") == null ? null : "upstream-image";
    }

    private String motionPrompt(StageRequest request) {
        return "缓慢推近，人物轻微动作，电影感运镜";
    }

    @SuppressWarnings("unchecked")
    private String extractVideoUrl(Map<String, Object> status) {
        Object videos = status.get("results");
        if (videos instanceof Map) {
            Object v = ((Map<String, Object>) videos).get("videos");
            if (v instanceof List && !((List<?>) v).isEmpty()) {
                Object first = ((List<?>) v).get(0);
                if (first instanceof Map) {
                    Object url = ((Map<String, Object>) first).get("url");
                    return url == null ? null : String.valueOf(url);
                }
            }
        }
        Object direct = status.get("videoUrl");
        return direct == null ? null : String.valueOf(direct);
    }

    private void sleep(Duration d, PluginContext ctx) {
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            // ★ 恢复中断标志：不恢复会让上层的取消/超时机制失效
            Thread.currentThread().interrupt();
            throw new IllegalStateException("视频任务被中断（客户端可能已断开）", e);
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
