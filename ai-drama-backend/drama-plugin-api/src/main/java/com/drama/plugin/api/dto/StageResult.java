package com.drama.plugin.api.dto;

import java.util.List;

/**
 * 一道工序的产出。
 *
 * @param providerId    实际执行的能力提供方（mock-media / silflow / volc-ark …）——前端与日志都靠它判真伪
 * @param summary       人话摘要，直接进 task_log（如"片段 2 个（并发宽度 2）"）
 * @param payloadJson   结构化产出，落库并传给下游
 * @param assets        本次新产出的媒体资产
 * @param estimated     本阶段是否有"估算值"（如字幕时长靠字数估算）——必须在界面上显式标注
 */
public record StageResult(
        String providerId,
        String summary,
        String payloadJson,
        List<MediaAssetDto> assets,
        boolean estimated
) {
    public StageResult {
        assets = assets == null ? List.of() : List.copyOf(assets);
    }

    public static StageResult of(String providerId, String summary, String payloadJson) {
        return new StageResult(providerId, summary, payloadJson, List.of(), false);
    }
}
