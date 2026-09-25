package com.drama.plugin.volc.ark;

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
import java.util.List;
import java.util.Map;

/** 文生图（火山方舟）：产物下载到本地并按真实字节数落库。 */
@Extension
public class VolcArkImageGenerator implements ImageGenerator {

    @Override
    public String providerId() {
        return "volc-ark";
    }

    @Override
    public int order() {
        return 200;
    }

    @Override
    public StageResult image(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.IMAGE, "volc-ark 正在生成首帧图");

        VolcArkClient client = new VolcArkClient(ctx);
        String body = Json.write(Map.of(
                "model", client.endpointId(),
                "prompt", "竖屏短剧首帧，电影感构图，中景，柔和顶光",
                "response_format", "url",
                "size", "1024x1024",
                "n", 1,
                "watermark", false));

        String resp = client.postJson("/images/generations", body, Duration.ofMinutes(3));
        String url = firstUrl(resp);
        if (url == null) {
            throw new IllegalStateException("volc-ark 文生图未返回图片 URL；响应片段：" + snippet(resp));
        }

        String name = "volc-ark/proj-" + request.projectId() + "/firstframe-"
                + System.currentTimeMillis() + ".png";
        Path target = ctx.mediaDir().resolve(name);
        long size = client.download(url, target);
        if (size <= 0) {
            throw new IllegalStateException("volc-ark 文生图产物为空文件（size=0）");
        }

        MediaAssetDto asset = new MediaAssetDto("IMAGE", target.toUri().toString(),
                "image/png", size, null,
                "{\"provider\":\"volc-ark\",\"sourceUrl\":\"" + url + "\"}");

        return new StageResult("volc-ark",
                "首帧图 1 张（" + kb(size) + "，volc-ark）",
                "{\"count\":1}", List.of(asset), false);
    }

    @SuppressWarnings("unchecked")
    private String firstUrl(String respJson) {
        Object root = Json.read(respJson);
        if (!(root instanceof Map)) {
            return null;
        }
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
