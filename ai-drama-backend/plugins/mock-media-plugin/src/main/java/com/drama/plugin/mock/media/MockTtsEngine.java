package com.drama.plugin.mock.media;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.TtsEngine;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import org.pf4j.Extension;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 配音合成（mock）：出一段固定时长占位音频。
 *
 * <p>★ 这里的 {@code durationMs} 是 mock 的**声明时长**（1000ms），
 * 而宿主 {@code TtsStageHandler} 会用 ffmpeg 实测真实时长并落库——
 * 如果实测与声明不符（比如产物损坏），说明这一环真出了问题，会在日志里暴露。
 */
@Extension
public class MockTtsEngine implements TtsEngine {

    private static final long VOICE_MS = 1000L;

    @Override
    public String providerId() {
        return "mock-media";
    }

    @Override
    public int order() {
        return 900;
    }

    @Override
    public StageResult synthesize(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.TTS, "正在合成配音（mock）");

        String name = "mock/proj-" + request.projectId() + "/voice-bgm-placeholder.mp3";
        Path p;
        try {
            p = MockFiles.writePlaceholder(ctx, name, MockFiles.fakeMp3Body("voice"));
        } catch (IOException e) {
            throw new IllegalStateException("mock 配音落盘失败: " + e.getMessage(), e);
        }

        MediaAssetDto asset = new MediaAssetDto("AUDIO_VOICE", MockFiles.toUri(p),
                "audio/mpeg", MockFiles.sizeOf(ctx, name), VOICE_MS,
                "{\"mock\":true,\"note\":\"占位配音，宿主会用 ffmpeg 实测时长覆盖 durationMs\"}");

        return new StageResult("mock-media",
                "配音 1 段（mock 占位；实测时长由宿主 ffmpeg 覆盖）",
                "{\"count\":1}", java.util.List.of(asset), false);
    }
}
