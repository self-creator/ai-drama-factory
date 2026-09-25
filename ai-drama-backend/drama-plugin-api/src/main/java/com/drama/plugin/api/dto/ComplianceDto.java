package com.drama.plugin.api.dto;

import java.util.List;

/** 合规检查结果（COMPLIANCE 阶段产出）。 */
public record ComplianceDto(
        boolean passed,
        int score,
        List<Issue> issues,
        String summary
) {
    public record Issue(
            /** HIGH / MEDIUM / LOW */
            String severity,
            String category,
            String detail,
            String suggestion
    ) {
    }
}
