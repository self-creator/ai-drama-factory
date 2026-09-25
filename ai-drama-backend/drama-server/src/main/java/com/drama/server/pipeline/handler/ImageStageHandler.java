package com.drama.server.pipeline.handler;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.ImageGenerator;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.StageResult;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.MediaAsset;
import com.drama.server.pipeline.HostPluginContext;
import com.drama.server.pipeline.PipelineContext;
import com.drama.server.pipeline.RequestFactory;
import com.drama.server.pipeline.StageHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** IMAGE：文生图（首帧）。 */
@Component
public class ImageStageHandler implements StageHandler {

    private final DramaKernel kernel;
    private final AssetWriter assetWriter;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public ImageStageHandler(DramaKernel kernel, AssetWriter assetWriter) {
        this.kernel = kernel;
        this.assetWriter = assetWriter;
    }

    @Override
    public StageKey stage() {
        return StageKey.IMAGE;
    }

    @Override
    public StageResult execute(PipelineContext ctx) {
        ImageGenerator gen = (ImageGenerator) kernel.requireActive(Capability.IMAGE_GENERATOR, StageKey.IMAGE);
        String providerId = HostPluginContext.providerIdOf(kernel, Capability.IMAGE_GENERATOR);

        // 重跑时旧首帧置为已取代，避免同一镜头挂两份
        if (ctx.reuseAssets()) {
            assetWriter.supersede(ctx.projectId(), null, MediaAsset.TYPE_IMAGE);
        }

        StageResult r = gen.image(RequestFactory.build(ctx, StageKey.IMAGE),
                new HostPluginContext(providerId, dataDir, null));
        int n = assetWriter.write(ctx.projectId(), null, null, providerId, r.assets());
        return new StageResult(providerId, r.summary(), r.payloadJson(), r.assets(), r.estimated());
    }
}
