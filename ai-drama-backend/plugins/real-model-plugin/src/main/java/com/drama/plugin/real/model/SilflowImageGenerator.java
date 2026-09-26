package com.drama.plugin.real.model;

import com.drama.plugin.api.ImageGenerator;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 文生图（真实）：调用 silflow 图像生成接口。
 *
 * <p>★ 产物**必须下载到本地**（{@code mediaDir}）而不是只存一个外链 URL：
 * 一是接口返回的图片 URL 有有效期（实测 {@code X-Amz-Expires=3600}，1 小时），
 * 存外链等于埋了一个"过几天图就没了"的雷；二是后续合成要读本地文件。
 *
 * <p>★ 但**公网 URL 必须同时透传给下游**：图生视频的 {@code image} 参数要的是
 * "能被服务端取到的图片"。实测把自己的 s3 URL 原样回传即可用（同一轮流水线内
 * IMAGE→VIDEO 间隔是秒级，1 小时有效期绰绰有余）。所以 payload 里三个字段各司其职：
 * <ul>
 *   <li>{@code assets[].uri} —— 本地 {@code file:} 路径，供合成/下载</li>
 *   <li>{@code assets[].imageUrl} —— 公网 URL，**专供下游 VIDEO 的 image 参数**</li>
 *   <li>{@code assets[].shotNo}/{@code episodeNo}/{@code sceneNo} —— 让 VIDEO 能按镜头对上号</li>
 * </ul>
 *
 * <p>★ 提示词来自**上游分镜**的 {@code shots[].imagePrompt}（{@code StoryboardDto.Shot}
 * 的注释就是这么规定的）。这一版之前它是个常量 —— 每个镜头都长得一样，而接口全绿。
 */
@Extension
public class SilflowImageGenerator implements ImageGenerator, Probeable {

    /** 默认模型；可由 {@code drama.model.silflow.image} 覆盖。 */
    private static final String DEFAULT_MODEL = "Kwai-Kolors/Kolors";

    /**
     * 自检：本 provider 走硅基流动 HTTP，只验证 key 与端点
     * （限免模型单 token 调用，成本≈0），**不产生任何付费生成**。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return SilflowProbe.check(ctx, "文生图（首帧）",
                ctx.config("drama.model.silflow.image", "SILFLOW_IMAGE_MODEL", "Kwai-Kolors/Kolors"));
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
    public StageResult image(StageRequest request, PluginContext ctx) {
        SilflowClient client = new SilflowClient(ctx);
        String model = ctx.config("drama.model.silflow.image", "SILFLOW_IMAGE_MODEL", DEFAULT_MODEL);

        StoryboardView.ShotPlan plan = StoryboardView.plan(request, ctx);
        List<MediaAssetDto> assets = new ArrayList<>();
        List<Map<String, Object>> refs = new ArrayList<>();

        for (StoryboardView.ShotRef shot : plan.used()) {
            ctx.progress().report(StageKey.IMAGE, "silflow 正在生成首帧图 " + shot.label());

            String prompt = promptOf(shot);
            String body = Json.write(Maps.of(
                    "model", model,
                    "prompt", prompt,
                    "image_size", "1024x1024",
                    "batch_size", 1));

            String resp = client.postJson("/images/generations", body, Duration.ofMinutes(3));
            String url = firstImageUrl(resp);
            if (url == null) {
                throw new IllegalStateException("silflow 文生图未返回图片 URL；响应片段：" + snippet(resp));
            }

            String name = "silflow/proj-" + request.projectId()
                    + "/firstframe-e" + shot.episodeNo() + "s" + shot.sceneNo()
                    + "-shot" + shot.shotNo() + "-" + System.currentTimeMillis() + ".png";
            Path target = ctx.mediaDir().resolve(name);
            long size = client.download(url, target);
            if (size <= 0) {
                throw new IllegalStateException("silflow 文生图产物为空文件（size=0）");
            }

            assets.add(new MediaAssetDto("IMAGE", target.toUri().toString(), "image/png", size, null,
                    Json.write(Maps.of(
                            "model", model,
                            "episodeNo", shot.episodeNo(),
                            "sceneNo", shot.sceneNo(),
                            "shotNo", shot.shotNo(),
                            "sourceUrl", url))));
            refs.add(Maps.of(
                    "episodeNo", shot.episodeNo(),
                    "sceneNo", shot.sceneNo(),
                    "shotNo", shot.shotNo(),
                    "uri", target.toUri().toString(),
                    "imageUrl", url));
        }

        long total = assets.stream().mapToLong(MediaAssetDto::sizeBytes).sum();
        String summary = "首帧图 " + assets.size() + " 张（" + kb(total) + "，silflow:" + model
                + plan.note() + "）";

        return new StageResult("silflow", summary,
                Json.write(Maps.of("count", assets.size(), "assets", refs)),
                assets, false);
    }

    private String promptOf(StoryboardView.ShotRef shot) {
        String p = shot.imagePrompt();
        if (p == null || p.isBlank()) {
            // 分镜没给这一镜的首帧提示词：不编，直接失败（编一个等于伪造上游内容）
            throw new IllegalStateException(shot.label() + " 缺少 imagePrompt——"
                    + "首帧提示词只能来自分镜，不能凭空编");
        }
        return p;
    }

    @SuppressWarnings("unchecked")
    private String firstImageUrl(String respJson) {
        Object root = Json.read(respJson);
        if (!(root instanceof Map)) {
            return null;
        }
        Object images = ((Map<String, Object>) root).get("images");
        if (images instanceof List && !((List<?>) images).isEmpty()) {
            Object first = ((List<?>) images).get(0);
            if (first instanceof Map) {
                Object url = ((Map<String, Object>) first).get("url");
                return url == null ? null : String.valueOf(url);
            }
        }
        // 兼容 OpenAI 风格 data[].url
        Object data = ((Map<String, Object>) root).get("data");
        if (data instanceof List && !((List<?>) data).isEmpty()) {
            Object first = ((List<?>) data).get(0);
            if (first instanceof Map) {
                Object url = ((Map<String, Object>) first).get("url");
                return url == null ? null : String.valueOf(url);
            }
        }
        return null;
    }

    private String kb(long size) {
        return String.format("%.1fKB", size / 1024.0);
    }

    private String snippet(String s) {
        return s == null ? "(空)" : (s.length() <= 300 ? s : s.substring(0, 300) + "…");
    }
}
