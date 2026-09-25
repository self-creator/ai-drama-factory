package com.drama.server.pipeline;

import com.drama.plugin.api.StageKey;

/**
 * 一个阶段跑完的结果（宿主视角）。
 *
 * @param stage      工序
 * @param providerId 实际执行的 provider（日志与前端都靠它判真伪）
 * @param summary    人话摘要，直接进 task_log
 * @param payloadJson 结构化产出（落库 + 喂下游）
 * @param assetsCreated 本次落库的资产数
 * @param estimated  是否有估算值（字幕时长这类）——必须在界面注明
 * @param elapsedMs  耗时
 */
public record StageOutcome(
        StageKey stage,
        String providerId,
        String summary,
        String payloadJson,
        int assetsCreated,
        boolean estimated,
        long elapsedMs
) {
}
