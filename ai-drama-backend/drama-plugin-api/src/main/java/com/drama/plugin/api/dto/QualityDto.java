package com.drama.plugin.api.dto;

import java.util.List;

/** 质检结果（QUALITY 阶段产出）。不合格的镜头会被要求重生成。 */
public record QualityDto(
        int inspected,
        int regenerated,
        int stillFailed,
        List<ShotVerdict> verdicts
) {
    public record ShotVerdict(
            int episodeNo,
            int sceneNo,
            int shotNo,
            boolean pass,
            double score,
            String reason
    ) {
    }

    public static QualityDto of(int inspected, int regenerated, int stillFailed) {
        return new QualityDto(inspected, regenerated, stillFailed, List.of());
    }
}
