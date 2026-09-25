package com.drama.plugin.mock.media;

import com.drama.plugin.api.ImageGenerator;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import org.pf4j.Extension;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 文生图（mock）：为每个镜头出一张首帧占位图。
 *
 * <p>产物是 {@code IMAGE} 类型资产，URI 形如 {@code file:///.../mock/…-shot1.png}。
 * 体积同样是固定的占位大小——真图通常几百 KB，占位图只有几十字节。
 */
@Extension
public class MockImageGenerator implements ImageGenerator {

    @Override
    public String providerId() {
        return "mock-media";
    }

    @Override
    public int order() {
        return 900;
    }

    @Override
    public StageResult image(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.IMAGE, "正在生成首帧图（mock）");

        List<MediaAssetDto> assets = new ArrayList<>();
        for (Integer ep : episodesOf(request)) {
            int scenes = sceneCountOf(ep);
            for (int sc = 1; sc <= scenes; sc++) {
                for (int shot = 1; shot <= 2; shot++) {
                    String name = "mock/proj-" + request.projectId()
                            + "/ep" + ep + "/scene" + sc + "-shot" + shot + ".png";
                    try {
                        Path p = MockFiles.writePlaceholder(ctx, name,
                                "MOCK-PNG ep" + ep + " sc" + sc + " shot" + shot);
                        assets.add(new MediaAssetDto("IMAGE", MockFiles.toUri(p),
                                "image/png", MockFiles.sizeOf(ctx, name), null,
                                "{\"mock\":true,\"episodeNo\":" + ep + ",\"sceneNo\":" + sc
                                        + ",\"shotNo\":" + shot + "}"));
                    } catch (IOException e) {
                        // 落盘失败必须抛：静默跳过会让下游拿到不完整的镜头集合
                        throw new IllegalStateException(
                                "mock 首帧图落盘失败: " + name + "（" + e.getMessage() + "）", e);
                    }
                }
            }
        }

        return new StageResult("mock-media",
                "首帧图 " + assets.size() + " 张（mock 占位）",
                "{\"count\":" + assets.size() + "}", assets, false);
    }

    private List<Integer> episodesOf(StageRequest request) {
        if (request.episodeNos() != null && !request.episodeNos().isEmpty()) {
            return request.episodeNos();
        }
        int n = request.spec() == null ? 1 : Math.max(1, request.spec().episodeCount());
        List<Integer> out = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            out.add(i);
        }
        return out;
    }

    private int sceneCountOf(int ep) {
        // mock 口径：每集 3 场 2 镜。真实实现会从 storyboard 上游取。
        return 3;
    }
}
