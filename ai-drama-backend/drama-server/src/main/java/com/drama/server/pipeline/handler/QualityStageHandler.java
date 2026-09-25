package com.drama.server.pipeline.handler;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.QualityInspector;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.StageResult;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.pipeline.HostPluginContext;
import com.drama.server.pipeline.PipelineContext;
import com.drama.server.pipeline.RequestFactory;
import com.drama.server.pipeline.StageHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** QUALITY：质量门禁。给镜头打分，不合格的要求重生成。 */
@Component
public class QualityStageHandler implements StageHandler {

    private final DramaKernel kernel;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public QualityStageHandler(DramaKernel kernel) {
        this.kernel = kernel;
    }

    @Override
    public StageKey stage() {
        return StageKey.QUALITY;
    }

    @Override
    public StageResult execute(PipelineContext ctx) {
        QualityInspector inspector = (QualityInspector) kernel.requireActive(
                Capability.QUALITY_INSPECTOR, StageKey.QUALITY);
        String providerId = HostPluginContext.providerIdOf(kernel, Capability.QUALITY_INSPECTOR);

        StageResult r = inspector.inspect(RequestFactory.build(ctx, StageKey.QUALITY),
                new HostPluginContext(providerId, dataDir, null));
        // 质检不产出资产
        return new StageResult(providerId, r.summary(), r.payloadJson(), r.assets(), r.estimated());
    }
}
