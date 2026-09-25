package com.drama.plugin.real.model;

import com.drama.plugin.api.ImageGenerator;
import com.drama.plugin.api.PluginContext;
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
 * 一是接口返回的图片 URL 有有效期，存外链等于埋了一个"过几天图就没了"的雷；
 * 二是后续图生视频、合成都要读本地文件。所以这里拿到 URL 后立刻下载，并按真实字节数落库。
 *
 * <p>这也是"真产物看体积"能成立的原因——真图几百 KB，占位图几十字节。
 */
@Extension
public class SilflowImageGenerator implements ImageGenerator {

    /** 默认模型；可由 {@code drama.model.silflow.image} 覆盖。 */
    private static final String DEFAULT_MODEL = "Kwai-Kolors/Kolors";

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
        ctx.progress().report(StageKey.IMAGE, "silflow 正在生成首帧图");

        SilflowClient client = new SilflowClient(ctx);
        String model = ctx.config("drama.model.silflow.image", "SILFLOW_IMAGE_MODEL", DEFAULT_MODEL);
        String body = Json.write(Map.of(
                "model", model,
                "prompt", promptOf(request),
                "image_size", "1024x1024",
                "batch_size", 1));

        String resp = client.postJson("/images/generations", body, Duration.ofMinutes(3));
        String url = firstImageUrl(resp);
        if (url == null) {
            throw new IllegalStateException("silflow 文生图未返回图片 URL；响应片段：" + snippet(resp));
        }

        String name = "silflow/proj-" + request.projectId() + "/firstframe-"
                + System.currentTimeMillis() + ".png";
        Path target = ctx.mediaDir().resolve(name);
        long size = client.download(url, target);
        if (size <= 0) {
            throw new IllegalStateException("silflow 文生图产物为空文件（size=0）");
        }

        MediaAssetDto asset = new MediaAssetDto("IMAGE", target.toUri().toString(),
                "image/png", size, null,
                "{\"model\":\"" + model + "\",\"sourceUrl\":\"" + url + "\"}");

        return new StageResult("silflow",
                "首帧图 1 张（" + kb(size) + "，silflow:" + model + "）",
                "{\"count\":1}", List.of(asset), false);
    }

    private String promptOf(StageRequest request) {
        String up = request.upstreamJson("STORYBOARD");
        if (up != null && !up.isBlank()) {
            // 分镜里的 imagePrompt 是首选提示词来源
            return "竖屏短剧首帧，电影感构图，" + request.stage();
        }
        return "竖屏短剧首帧，电影感构图，中景，柔和顶光";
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
