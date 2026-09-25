package com.drama.plugin.mock.media;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.VideoComposer;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import org.pf4j.Extension;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 成片合成（mock）：把一集的镜头"合"成一个占位成片文件。
 *
 * <p>★ mock 合成不做任何真实的音视频处理（不调 ffmpeg），所以它天然绕开了
 * 复盘 §1.1 / §1.2 那三个坑——但**不是**因为它更简单，而是因为它压根没混流。
 * 真实合成器（real-model 的 compose）必须逐条 {@code -i} 混入所有音轨、
 * 谨慎使用 {@code -shortest}、BGM 路径必须 {@code -i}，混音失败必须判定阶段失败。
 *
 * <p>产物体积同样是固定占位大小，便于和真成片（~2.9MB）一眼区分。
 */
@Extension
public class MockVideoComposer implements VideoComposer {

    @Override
    public String providerId() {
        return "mock-media";
    }

    @Override
    public int order() {
        return 900;
    }

    @Override
    public StageResult compose(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.COMPOSE, "正在合成成片（mock）");

        // demo 档开关：true 时用 ffmpeg 合成"真的带音轨"的小 mp4，让 11 道工序能一路跑到 COMPLETED。
        // 默认 false —— 保持 README §1.1 成片复验门的可演示性（mock 无音轨 ⇒ COMPOSE 明确失败）。
        boolean synth = Boolean.parseBoolean(
                ctx.config("drama.demo.synth-media", "DRAMA_DEMO_SYNTH_MEDIA", "false"));
        String ffmpeg = ctx.config("drama.model.ffmpeg-path", "FFMPEG_PATH", "ffmpeg");

        int episodes = request.episodeNos() == null || request.episodeNos().isEmpty()
                ? (request.spec() == null ? 1 : Math.max(1, request.spec().episodeCount()))
                : request.episodeNos().size();

        java.util.List<MediaAssetDto> assets = new java.util.ArrayList<>();
        long totalMs = 0;
        for (int ep = 1; ep <= episodes; ep++) {
            String name = "mock/proj-" + request.projectId() + "/film-ep" + ep + ".mp4";
            Path p;
            long size;
            try {
                if (synth) {
                    // mock：3 场 × 2 镜 × 3s = 18s
                    p = ctx.mediaDir().resolve(name).toAbsolutePath();
                    size = MockFiles.synthMp4(p, ffmpeg, 18, "film-ep" + ep);
                } else {
                    p = MockFiles.writePlaceholder(ctx, name, MockFiles.fakeMp4Body("film-ep" + ep));
                    size = MockFiles.sizeOf(ctx, name);
                }
            } catch (IOException e) {
                throw new IllegalStateException("mock 成片落盘失败: " + e.getMessage(), e);
            }
            long durMs = 18_000L;
            totalMs += durMs;
            // synth 档传 null，让宿主 MediaProbe 实测时长（§1.3：不许用估算顶替实测）
            Long duration = synth ? null : durMs;
            assets.add(new MediaAssetDto("FILM", MockFiles.toUri(p),
                    "video/mp4", size, duration,
                    "{\"mock\":true,\"synth\":" + synth + ",\"episodeNo\":" + ep
                            + ",\"note\":\"demo 档为合成占位（带音轨，约 180KB）；默认档不含音轨，会被成片复验门拒绝\"}"));
        }

        return new StageResult("mock-media",
                "合成成片 " + assets.size() + " 集（mock 占位，"
                        + (synth ? "demo 档已合成音轨" : "未混流") + "）",
                "{\"count\":" + assets.size() + ",\"synth\":" + synth + ",\"totalMs\":" + totalMs + "}",
                assets, false);
    }
}
