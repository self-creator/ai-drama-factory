package com.drama.server.pipeline.handler;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.SubtitleGenerator;
import com.drama.plugin.api.dto.StageResult;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.MediaAsset;
import com.drama.server.pipeline.HostPluginContext;
import com.drama.server.pipeline.PipelineContext;
import com.drama.server.pipeline.RequestFactory;
import com.drama.server.pipeline.StageHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** SUBTITLE：字幕生成。时间轴依据**实测**配音时长（由 TTS 阶段 ffmpeg 探得落库）。 */
@Component
public class SubtitleStageHandler implements StageHandler {

    private final DramaKernel kernel;
    private final AssetWriter assetWriter;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public SubtitleStageHandler(DramaKernel kernel, AssetWriter assetWriter) {
        this.kernel = kernel;
        this.assetWriter = assetWriter;
    }

    @Override
    public StageKey stage() {
        return StageKey.SUBTITLE;
    }

    @Override
    public StageResult execute(PipelineContext ctx) {
        SubtitleGenerator gen = (SubtitleGenerator) kernel.requireActive(
                Capability.SUBTITLE_GENERATOR, StageKey.SUBTITLE);
        String providerId = HostPluginContext.providerIdOf(kernel, Capability.SUBTITLE_GENERATOR);

        if (ctx.reuseAssets()) {
            assetWriter.supersede(ctx.projectId(), null, MediaAsset.TYPE_SUBTITLE);
        }

        StageResult r = gen.subtitle(RequestFactory.build(ctx, StageKey.SUBTITLE),
                new HostPluginContext(providerId, dataDir, null));
        assetWriter.write(ctx.projectId(), null, null, providerId, r.assets());
        return new StageResult(providerId, r.summary(), r.payloadJson(), r.assets(), r.estimated());
    }
}
