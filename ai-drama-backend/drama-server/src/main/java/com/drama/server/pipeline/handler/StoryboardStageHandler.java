package com.drama.server.pipeline.handler;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.StoryboardGenerator;
import com.drama.plugin.api.dto.StageResult;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.pipeline.HostPluginContext;
import com.drama.server.pipeline.PipelineContext;
import com.drama.server.pipeline.RequestFactory;
import com.drama.server.pipeline.StageHandler;
import com.drama.server.repo.DramaProjectRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** STORYBOARD：分镜脚本。落 project.storyboardJson。 */
@Component
public class StoryboardStageHandler implements StageHandler {

    private final DramaKernel kernel;
    private final DramaProjectRepository projectRepo;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public StoryboardStageHandler(DramaKernel kernel, DramaProjectRepository projectRepo) {
        this.kernel = kernel;
        this.projectRepo = projectRepo;
    }

    @Override
    public StageKey stage() {
        return StageKey.STORYBOARD;
    }

    @Override
    public StageResult execute(PipelineContext ctx) {
        StoryboardGenerator gen = (StoryboardGenerator) kernel.requireActive(
                Capability.STORYBOARD_GENERATOR, StageKey.STORYBOARD);
        String providerId = HostPluginContext.providerIdOf(kernel, Capability.STORYBOARD_GENERATOR);

        StageResult r = gen.storyboard(RequestFactory.build(ctx, StageKey.STORYBOARD),
                new HostPluginContext(providerId, dataDir, null));

        projectRepo.findById(ctx.projectId()).ifPresent(p -> {
            p.setStoryboardJson(r.payloadJson());
            projectRepo.save(p);
        });
        return new StageResult(providerId, r.summary(), r.payloadJson(), r.assets(), r.estimated());
    }
}
