package com.drama.plugin.mock.script;

import com.drama.plugin.api.ComplianceChecker;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.ComplianceDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.List;

/**
 * 合规审查（mock）。
 *
 * <p>mock 一律返回 {@code passed=true}，但**仍然产出结构完整的报告**（检查项逐条列出），
 * 这样界面上的合规面板在任何 provider 下都是同一种形状，切真实 provider 时不用改前端。
 */
@Extension
public class MockComplianceChecker implements ComplianceChecker {

    @Override
    public String providerId() {
        return "mock-script";
    }

    @Override
    public int order() {
        return 900;
    }

    @Override
    public StageResult check(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.COMPLIANCE, "正在做合规审查（mock）");

        List<ComplianceDto.Issue> issues = new ArrayList<>();

        ComplianceDto dto = new ComplianceDto(true, 100, issues,
                "合规审查通过（mock，4 项检查：暴力内容 / 敏感词 / 版权风险 / 价值导向）");
        return new StageResult("mock-script",
                "合规审查通过（mock，4 项检查）",
                Json.write(dto), List.of(), false);
    }
}
