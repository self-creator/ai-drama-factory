package com.drama.server.pipeline.handler;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.ComplianceChecker;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.StageResult;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.pipeline.HostPluginContext;
import com.drama.server.pipeline.PipelineContext;
import com.drama.server.pipeline.RequestFactory;
import com.drama.server.pipeline.StageHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * COMPLIANCE：合规检查。
 *
 * <p>这里有一条不可让渡的纪律：**LLM 调用失败必须抛异常**。
 * 把"未完成检查"当成"检查通过"是合规场景最危险的行为（复盘 §4）。
 */
@Component
public class ComplianceStageHandler implements StageHandler {

    private final DramaKernel kernel;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public ComplianceStageHandler(DramaKernel kernel) {
        this.kernel = kernel;
    }

    @Override
    public StageKey stage() {
        return StageKey.COMPLIANCE;
    }

    @Override
    public StageResult execute(PipelineContext ctx) {
        ComplianceChecker checker = (ComplianceChecker) kernel.requireActive(
                Capability.COMPLIANCE_CHECKER, StageKey.COMPLIANCE);
        String providerId = HostPluginContext.providerIdOf(kernel, Capability.COMPLIANCE_CHECKER);

        // 插件内部调用失败会抛异常，一路冒到编排器 → 阶段失败（可见、可重试）
        StageResult r = checker.check(RequestFactory.build(ctx, StageKey.COMPLIANCE),
                new HostPluginContext(providerId, dataDir, null));
        return new StageResult(providerId, r.summary(), r.payloadJson(), r.assets(), r.estimated());
    }
}
