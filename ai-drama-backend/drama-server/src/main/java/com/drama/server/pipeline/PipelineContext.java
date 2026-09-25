package com.drama.server.pipeline;

import com.drama.plugin.api.dto.DramaSpec;

/**
 * 阶段内部流转用的上下文（比 SPI 的 {@link com.drama.plugin.api.dto.StageRequest} 多一点宿主概念）。
 *
 * <p>刻意做成不可变 record + 追加式：阶段之间只传**内容**，不传实体。
 * 这样重试时"从哪个阶段复用哪些资产"就是纯数据问题，不需要回滚半张表。
 */
public record PipelineContext(
        String projectId,
        DramaSpec spec,
        /** 上游各阶段产出（消费过的阶段名 → StageOutcome）。 */
        java.util.Map<String, StageOutcome> outcomes,
        /** 本次要跑的工序；重试时为 fromStage 及其后续。 */
        java.util.List<com.drama.plugin.api.StageKey> runStages,
        /** 触发人（扣费记账要写谁）。 */
        String operatorId,
        /** 重试时是否复用已有资产。 */
        boolean reuseAssets
) {
    public PipelineContext {
        outcomes = new java.util.concurrent.ConcurrentHashMap<>(outcomes);
        runStages = java.util.List.copyOf(runStages);
    }

    public PipelineContext with(String stage, StageOutcome outcome) {
        outcomes.put(stage, outcome);
        return new PipelineContext(projectId, spec, outcomes, runStages, operatorId, reuseAssets);
    }
}
