package com.drama.server.pipeline.handler;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.CharacterDesigner;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.StageResult;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.pipeline.HostPluginContext;
import com.drama.server.pipeline.PipelineContext;
import com.drama.server.pipeline.RequestFactory;
import com.drama.server.pipeline.StageHandler;
import com.drama.server.repo.DramaProjectRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** CHARACTER：角色设定。落 project.charactersJson。 */
@Component
public class CharacterStageHandler implements StageHandler {

    private final DramaKernel kernel;
    private final DramaProjectRepository projectRepo;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public CharacterStageHandler(DramaKernel kernel, DramaProjectRepository projectRepo) {
        this.kernel = kernel;
        this.projectRepo = projectRepo;
    }

    @Override
    public StageKey stage() {
        return StageKey.CHARACTER;
    }

    @Override
    public StageResult execute(PipelineContext ctx) {
        CharacterDesigner designer = (CharacterDesigner) kernel.requireActive(
                Capability.CHARACTER_DESIGNER, StageKey.CHARACTER);
        String providerId = HostPluginContext.providerIdOf(kernel, Capability.CHARACTER_DESIGNER);

        StageResult r = designer.design(RequestFactory.build(ctx, StageKey.CHARACTER),
                new HostPluginContext(providerId, dataDir, null));

        projectRepo.findById(ctx.projectId()).ifPresent(p -> {
            p.setCharactersJson(r.payloadJson());
            projectRepo.save(p);
        });
        return new StageResult(providerId, r.summary(), r.payloadJson(), r.assets(), r.estimated());
    }
}
