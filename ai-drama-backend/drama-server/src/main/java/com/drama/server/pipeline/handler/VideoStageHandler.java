package com.drama.server.pipeline.handler;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.LipSyncProcessor;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.VideoGenerator;
import com.drama.plugin.api.dto.StageResult;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.MediaAsset;
import com.drama.server.pipeline.HostPluginContext;
import com.drama.server.pipeline.PipelineContext;
import com.drama.server.pipeline.RequestFactory;
import com.drama.server.pipeline.StageHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.core.env.Environment;

/**
 * VIDEO：图生视频。
 *
 * <p>这里是 README 里最大的一个坑所在：{@code --drama.pipeline.lipsync-enabled} **必须能关掉**，
 * 否则 mock 口型处理会**覆盖真实视频**——花真金白银生成的视频被一个假插件换掉，
 * 而且全链路不报错。所以开关默认 false，且只在显式打开时才调用 LipSyncProcessor。
 */
@Component
public class VideoStageHandler implements StageHandler {

    private static final Logger log = LoggerFactory.getLogger(VideoStageHandler.class);

    private final DramaKernel kernel;
    private final AssetWriter assetWriter;
    private final Environment env;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public VideoStageHandler(DramaKernel kernel, AssetWriter assetWriter, Environment env) {
        this.kernel = kernel;
        this.assetWriter = assetWriter;
        this.env = env;
    }

    @Override
    public StageKey stage() {
        return StageKey.VIDEO;
    }

    @Override
    public StageResult execute(PipelineContext ctx) {
        VideoGenerator gen = (VideoGenerator) kernel.requireActive(Capability.VIDEO_GENERATOR, StageKey.VIDEO);
        String providerId = HostPluginContext.providerIdOf(kernel, Capability.VIDEO_GENERATOR);

        if (ctx.reuseAssets()) {
            assetWriter.supersede(ctx.projectId(), null, MediaAsset.TYPE_VIDEO);
        }

        StageResult r = gen.video(RequestFactory.build(ctx, StageKey.VIDEO),
                new HostPluginContext(providerId, dataDir, null));
        assetWriter.write(ctx.projectId(), null, null, providerId, r.assets());

        boolean lipsyncEnabled = Boolean.parseBoolean(
                env.getProperty("drama.pipeline.lipsync-enabled", "false"));
        if (lipsyncEnabled && kernel.hasProvider(Capability.LIP_SYNC_PROCESSOR)) {
            // 只有在明确打开、且有 provider 时才做口型；缺能力也不熔断（它是可选增强）
            try {
                LipSyncProcessor ls = (LipSyncProcessor) kernel.activeProvider(Capability.LIP_SYNC_PROCESSOR)
                        .orElseThrow();
                StageResult lsr = ls.lipSync(RequestFactory.build(ctx, StageKey.VIDEO),
                        new HostPluginContext(providerId, dataDir, null));
                assetWriter.write(ctx.projectId(), null, null, providerId, lsr.assets());
                log.info("[pipeline] 口型同步: {}", lsr.summary());
            } catch (RuntimeException e) {
                // 与"混音失败必须判失败"不同：口型是**可选增强**，失败不毁成片。
                // 但绝不能静默：日志必须是 WARN，且在 summary 里如实体现。
                log.warn("[pipeline] 口型同步失败（不影响成片）: {}", e.getMessage());
            }
        } else if (lipsyncEnabled) {
            log.warn("[pipeline] lipsync-enabled=true 但无 LipSyncProcessor provider，跳过口型同步");
        }

        return new StageResult(providerId, r.summary(), r.payloadJson(), r.assets(), r.estimated());
    }
}
