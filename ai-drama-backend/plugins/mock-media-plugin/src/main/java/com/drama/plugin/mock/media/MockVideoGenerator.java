package com.drama.plugin.mock.media;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.VideoGenerator;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import org.pf4j.Extension;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 图生视频（mock）：每个镜头出一段 3 秒占位片。
 *
 * <p>{@code durationMs} 落 3000：这是 mock 的**真实**时长（占位产物就是 3 秒），不是估算。
 * 需要标注估算的只有"字幕靠字数推时长"那种情形。
 */
@Extension
public class MockVideoGenerator implements VideoGenerator {

    private static final int SHOT_SECONDS = 3;

    @Override
    public String providerId() {
        return "mock-media";
    }

    @Override
    public int order() {
        return 900;
    }

    @Override
    public StageResult video(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.VIDEO, "正在生成镜头视频（mock）");

        List<MediaAssetDto> assets = new ArrayList<>();
        int n = request.episodeNos() == null || request.episodeNos().isEmpty()
                ? (request.spec() == null ? 1 : Math.max(1, request.spec().episodeCount()))
                : request.episodeNos().size();

        for (int ep = 1; ep <= n; ep++) {
            for (int sc = 1; sc <= 3; sc++) {
                for (int shot = 1; shot <= 2; shot++) {
                    String name = "mock/proj-" + request.projectId()
                            + "/ep" + ep + "/video-scene" + sc + "-shot" + shot + ".mp4";
                    try {
                        Path p = MockFiles.writePlaceholder(ctx, name,
                                MockFiles.fakeMp4Body("ep" + ep + "-sc" + sc + "-shot" + shot));
                        assets.add(new MediaAssetDto("VIDEO", MockFiles.toUri(p),
                                "video/mp4", MockFiles.sizeOf(ctx, name),
                                (long) SHOT_SECONDS * 1000,
                                "{\"mock\":true,\"episodeNo\":" + ep + ",\"sceneNo\":" + sc
                                        + ",\"shotNo\":" + shot + "}"));
                    } catch (IOException e) {
                        throw new IllegalStateException(
                                "mock 镜头视频落盘失败: " + name + "（" + e.getMessage() + "）", e);
                    }
                }
            }
        }

        return new StageResult("mock-media",
                "镜头视频 " + assets.size() + " 段（每段 " + SHOT_SECONDS + "s，mock 占位）",
                "{\"count\":" + assets.size() + ",\"shotSeconds\":" + SHOT_SECONDS + "}",
                assets, false);
    }
}
