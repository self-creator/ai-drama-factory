package com.drama.plugin.real.model;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.VideoGenerator;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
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
 *
 * <p>★ 这一版修掉了三个"接口全绿但产物是错的"的必现缺陷（全部实测确认，见注释内标注）：
 *
 * <ol>
 *   <li><b>图片输入是假的</b>。原 {@code pickImageUri} 返回硬编码字符串
 *       {@code "upstream-image"} —— 它不是 URL。实测提交直接失败：
 *       {@code HTTP 500 / {"code":60011,"message":"Request failed: Unknown error."}}。
 *       现在从上游 IMAGE 产物取真实图片：优先公网 URL，退路是本地文件转 base64。</li>
 *   <li><b>轮询方法错了</b>。原实现用 {@code GET /video/status?requestId=…}，
 *       实测 {@code HTTP 404 Not Found}（响应体只有 9 字节 "Not Found"，是**路径级** 404，
 *       不是"任务不存在"——后者是 {@code 404 {"code":20063}}）。正确是
 *       {@code POST /video/status} + body {@code {"requestId":…}}，实测 200。
 *       方法错意味着即使提交成功也**永远查不到状态**，必然超时报"未完成"。</li>
 *   <li><b>运镜提示词是常量</b>。原来无论分镜写什么，都发同一句
 *       "缓慢推近，人物轻微动作，电影感运镜" ⇒ 每个镜头长得一样。
 *       现在读分镜 {@code shots[].motionPrompt}（{@code StoryboardDto.Shot} 的注释就是这么规定的）。</li>
 * </ol>
 *
 * <p>★ 计费：{@code Wan-AI/Wan2.2-I2V-A14B} 按段计费（2 元/段，实测 5.06s / 960x960 / 1.39MB）。
 * 所以"做几个镜头"直接等于"花多少钱"——{@code drama.model.silflow.max-shots} 可限制只做前 N 个，
 * 而**被截断时摘要里必须写明"仅前 N 个镜头，共 M 个"**，绝不能让人以为整集都出片了。
 *
 * <p>★ 实测还发现：{@code image_size} 参数**不被采纳**（请求 1280x720，实际产出 960x960），
 * 所以这里不再假装它能控制分辨率。
 */
@Extension
public class SilflowVideoGenerator implements VideoGenerator, Probeable {

    private static final String DEFAULT_MODEL = "Wan-AI/Wan2.2-I2V-A14B";
    /** 轮询间隔：太密会被限流，太疏会让"排队进度"看起来卡顿。 */
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(10);

    /**
     * 自检：本 provider 走硅基流动 HTTP，只验证 key 与端点
     * （限免模型单 token 调用，成本≈0），**不产生任何付费生成**。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return SilflowProbe.check(ctx, "图生视频",
                ctx.config("drama.model.silflow.video", "SILFLOW_VIDEO_MODEL", "Wan-AI/Wan2.2-I2V-A14B"));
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
    public StageResult video(StageRequest request, PluginContext ctx) {
        SilflowClient client = new SilflowClient(ctx);
        String model = ctx.config("drama.model.silflow.video", "SILFLOW_VIDEO_MODEL", DEFAULT_MODEL);
        int timeoutMin = client.videoTimeoutMinutes(ctx);

        StoryboardView.ShotPlan plan = StoryboardView.plan(request, ctx);
        List<MediaAssetDto> assets = new ArrayList<>();
        List<Map<String, Object>> refs = new ArrayList<>();

        for (StoryboardView.ShotRef shot : plan.used()) {
            // 每段真金白银：先把输入备齐再提交，避免"图取不到还白提交一次"
            String imageRef = imageRef(request, shot);

            ctx.progress().report(StageKey.VIDEO,
                    "silflow 正在提交 " + shot.label() + " 的视频任务（" + model + "）");

            String submitBody = Json.write(Maps.of(
                    "model", model,
                    "image", imageRef,
                    "prompt", motionPromptOf(shot)));

            String submitResp = client.postJson("/video/submit", submitBody, Duration.ofMinutes(2));
            String requestId = str(Json.get(Json.readObject(submitResp), "requestId"));
            if (requestId == null) {
                throw new IllegalStateException("silflow 视频提交未返回 requestId；响应片段：" + snippet(submitResp));
            }

            VideoOutcome out = awaitVideo(client, ctx, shot, requestId, timeoutMin);

            String name = "silflow/proj-" + request.projectId()
                    + "/video-e" + shot.episodeNo() + "s" + shot.sceneNo()
                    + "-shot" + shot.shotNo() + "-" + System.currentTimeMillis() + ".mp4";
            Path target = ctx.mediaDir().resolve(name);
            long size = client.download(out.url(), target);
            if (size <= 0) {
                throw new IllegalStateException("silflow 视频产物为空文件（size=0）");
            }

            assets.add(new MediaAssetDto("VIDEO", target.toUri().toString(), "video/mp4", size, null,
                    Json.write(Maps.of(
                            "model", model,
                            "episodeNo", shot.episodeNo(),
                            "sceneNo", shot.sceneNo(),
                            "shotNo", shot.shotNo(),
                            "requestId", requestId,
                            "sourceUrl", out.url(),
                            "waitedSec", out.waitedSec()))));
            refs.add(Maps.of(
                    "episodeNo", shot.episodeNo(),
                    "sceneNo", shot.sceneNo(),
                    "shotNo", shot.shotNo(),
                    "uri", target.toUri().toString(),
                    "waitedSec", out.waitedSec()));
        }

        long total = assets.stream().mapToLong(MediaAssetDto::sizeBytes).sum();
        String summary = "镜头视频 " + assets.size() + " 段（" + mb(total) + "，silflow:" + model
                + plan.note() + "）";

        return new StageResult("silflow", summary,
                Json.write(Maps.of("count", assets.size(), "assets", refs)),
                assets, false);
    }

    /** 提交后轮询到终结状态。 */
    private VideoOutcome awaitVideo(SilflowClient client, PluginContext ctx,
                                    StoryboardView.ShotRef shot, String requestId, int timeoutMin) {
        long deadline = System.currentTimeMillis() + timeoutMin * 60_000L;
        long start = System.currentTimeMillis();
        int pollCount = 0;

        while (System.currentTimeMillis() < deadline) {
            sleep(POLL_INTERVAL, ctx);
            pollCount++;
            long waitedSec = (System.currentTimeMillis() - start) / 1000;

            // ★ 必须是 POST + body：GET query 形式实测 404（路径级），永远查不到状态
            String statusResp = client.postJson("/video/status",
                    Json.write(Maps.of("requestId", requestId)), Duration.ofSeconds(30));
            Map<String, Object> st = Json.readObject(statusResp);
            String status = str(Json.get(st, "status"));

            ctx.progress().report(StageKey.VIDEO,
                    shot.label() + " " + status + "（已等待 " + waitedSec + "s）",
                    0, waitedSec * 1000);

            if ("Succeed".equalsIgnoreCase(status) || "SUCCESS".equalsIgnoreCase(status)) {
                String videoUrl = extractVideoUrl(st);
                if (videoUrl == null) {
                    throw new IllegalStateException("silflow 视频任务成功但未返回视频地址；响应：" + snippet(statusResp));
                }
                return new VideoOutcome(videoUrl, waitedSec);
            }
            if ("Failed".equalsIgnoreCase(status) || "FAILED".equalsIgnoreCase(status)) {
                throw new IllegalStateException("silflow 视频任务失败：" + str(Json.get(st, "reason")));
            }
        }

        throw new IllegalStateException("silflow 视频任务在 " + timeoutMin + " 分钟内未完成"
                + "（已轮询 " + pollCount + " 次）。高峰期排队可能超过该时长，"
                + "可用 -Ddrama.model.silflow.video-timeout-min=<更大值> 上调后从 VIDEO 阶段重试");
    }

    private record VideoOutcome(String url, long waitedSec) {
    }

    /**
     * 取这一镜头的图生视频输入。
     *
     * <p>首选**公网 URL**（实测服务端能直接取用，同一轮流水线内 URL 必未过期）；
     * 退路把本地首帧图转 {@code base64} data URI —— 这样即使上游换了实现、
     * 只要它还按约定给出 {@code file:} uri，图生视频就仍然能跑。
     *
     * <p>两条都拿不到时**显式失败**：{@code image} 是必填输入，
     * 用假值提交只会得到 {@code 60011 Unknown error} 这种查不下去的报错。
     */
    private String imageRef(StageRequest request, StoryboardView.ShotRef shot) {
        String json = request.upstreamJson(StageKey.IMAGE.name());
        if (json == null || json.isBlank()) {
            throw new IllegalStateException("图生视频缺少上游 IMAGE 产出——"
                    + "插件的 image 参数只能是首帧图，不能凭空造一个");
        }
        Map<String, Object> root = Json.readObject(json);
        if (!(root.get("assets") instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalStateException("上游 IMAGE 产出里没有 assets[]，取不到首帧图；响应片段：" + snippet(json));
        }

        Map<String, Object> picked = null;
        for (Object o : list) {
            if (o instanceof Map<?, ?> m && intOf(m.get("shotNo"), -1) == shot.shotNo()) {
                picked = cast(m);
                break;
            }
        }
        if (picked == null && list.get(0) instanceof Map<?, ?> m) {
            // 上游没标 shotNo（老实现只有 count）时退回第一张，并在下面按 uri 兜底
            picked = cast(m);
        }
        if (picked == null) {
            throw new IllegalStateException("上游 IMAGE 产出里的 assets[] 元素不是对象，取不到首帧图");
        }

        String url = str(picked.get("imageUrl"));
        if (url != null && !url.isBlank()) {
            return url;
        }
        String uri = str(picked.get("uri"));
        if (uri != null && uri.startsWith("file:")) {
            return asBase64(uri, shot);
        }
        throw new IllegalStateException("上游 IMAGE 产物里既没有 imageUrl 也没有可读的本地 uri，"
                + "无法作为图生视频的输入（" + shot.label() + "）");
    }

    private String asBase64(String fileUri, StoryboardView.ShotRef shot) {
        try {
            Path p = Path.of(URI.create(fileUri));
            if (!Files.exists(p)) {
                throw new IllegalStateException("本地首帧图不存在: " + p);
            }
            String lower = fileUri.toLowerCase();
            String mime = (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) ? "image/jpeg" : "image/png";
            return "data:" + mime + ";base64,"
                    + Base64.getEncoder().encodeToString(Files.readAllBytes(p));
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("图生视频：读取本地首帧图失败（" + shot.label()
                    + "，" + fileUri + "）: " + e.getMessage(), e);
        }
    }

    private String motionPromptOf(StoryboardView.ShotRef shot) {
        String p = shot.motionPrompt();
        if (p == null || p.isBlank()) {
            throw new IllegalStateException(shot.label() + " 缺少 motionPrompt——"
                    + "运镜提示词只能来自分镜，不能凭空编");
        }
        return p;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> cast(Map<?, ?> m) {
        return (Map<String, Object>) m;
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

    private int intOf(Object o, int fallback) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        if (o == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private String mb(long size) {
        return String.format("%.2fMB", size / 1024.0 / 1024.0);
    }

    private String snippet(String s) {
        return s == null ? "(空)" : (s.length() <= 300 ? s : s.substring(0, 300) + "…");
    }
}
