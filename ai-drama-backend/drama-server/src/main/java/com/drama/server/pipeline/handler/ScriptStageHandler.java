package com.drama.server.pipeline.handler;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.ScriptGenerator;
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

/** SCRIPT：剧本生成。产出落 project.scriptJson，供后续所有阶段派生。 */
@Component
public class ScriptStageHandler implements StageHandler {

    private final DramaKernel kernel;
    private final DramaProjectRepository projectRepo;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public ScriptStageHandler(DramaKernel kernel, DramaProjectRepository projectRepo) {
        this.kernel = kernel;
        this.projectRepo = projectRepo;
    }

    @Override
    public StageKey stage() {
        return StageKey.SCRIPT;
    }

    @Override
    public StageResult execute(PipelineContext ctx) {
        ScriptGenerator gen = (ScriptGenerator) kernel.requireActive(Capability.SCRIPT_GENERATOR, StageKey.SCRIPT);
        String providerId = HostPluginContext.providerIdOf(kernel, Capability.SCRIPT_GENERATOR);

        StageResult r = gen.generate(RequestFactory.build(ctx, StageKey.SCRIPT),
                new HostPluginContext(providerId, dataDir, null));

        projectRepo.findById(ctx.projectId()).ifPresent(p -> {
            p.setScriptJson(r.payloadJson());
            projectRepo.save(p);
        });
        return new StageResult(providerId, r.summary(), r.payloadJson(), r.assets(), r.estimated());
    }
}
