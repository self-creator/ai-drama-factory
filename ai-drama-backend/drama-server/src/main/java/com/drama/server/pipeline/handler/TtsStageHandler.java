package com.drama.server.pipeline.handler;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.TtsEngine;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageResult;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.MediaAsset;
import com.drama.server.pipeline.HostPluginContext;
import com.drama.server.pipeline.PipelineContext;
import com.drama.server.pipeline.RequestFactory;
import com.drama.server.pipeline.StageHandler;
import com.drama.server.service.MediaProbe;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * TTS：配音合成。
 *
 * <p>关键动作是 **ffmpeg -i 实测每条配音的时长并落库**（复盘 §1.3）：
 * 字幕阶段靠这个实测值累加时间轴，而不是按字数估算——两层猜测叠加正是"字幕和语音对不上"的根因。
 */
@Component
public class TtsStageHandler implements StageHandler {

    private final DramaKernel kernel;
    private final AssetWriter assetWriter;
    private final MediaProbe mediaProbe;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public TtsStageHandler(DramaKernel kernel, AssetWriter assetWriter, MediaProbe mediaProbe) {
        this.kernel = kernel;
        this.assetWriter = assetWriter;
        this.mediaProbe = mediaProbe;
    }

    @Override
    public StageKey stage() {
        return StageKey.TTS;
    }

    @Override
    public StageResult execute(PipelineContext ctx) {
        TtsEngine tts = (TtsEngine) kernel.requireActive(Capability.TTS_ENGINE, StageKey.TTS);
        String providerId = HostPluginContext.providerIdOf(kernel, Capability.TTS_ENGINE);

        if (ctx.reuseAssets()) {
            assetWriter.supersede(ctx.projectId(), null, MediaAsset.TYPE_AUDIO_VOICE);
        }

        StageResult r = tts.synthesize(RequestFactory.build(ctx, StageKey.TTS),
                new HostPluginContext(providerId, dataDir, null));

        // 实测时长回填：把探到的 durationMs 写进资产记录（插件没给就自己探）
        java.util.List<MediaAssetDto> enriched = new java.util.ArrayList<>();
        for (MediaAssetDto dto : r.assets()) {
            Long duration = dto.durationMs();
            if (duration == null || duration <= 0) {
                duration = mediaProbe.probeDurationMs(dto.uri());
            }
            enriched.add(new MediaAssetDto(dto.assetType(), dto.uri(), dto.mimeType(),
                    dto.sizeBytes(), duration, dto.metaJson()));
        }

        assetWriter.write(ctx.projectId(), null, null, providerId, enriched);

        boolean estimated = enriched.stream().anyMatch(a -> a.durationMs() == null);
        String summary = r.summary() + (estimated ? "（部分时长缺失实测值，已按估算标注）" : "（时长均为实测值）");
        return new StageResult(providerId, summary, r.payloadJson(), enriched, estimated);
    }
}
