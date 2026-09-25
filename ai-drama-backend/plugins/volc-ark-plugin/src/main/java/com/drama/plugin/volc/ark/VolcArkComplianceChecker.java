package com.drama.plugin.volc.ark;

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
import java.util.Map;

/** 合规审查（火山方舟）。 */
@Extension
public class VolcArkComplianceChecker implements ComplianceChecker {

    @Override
    public String providerId() {
        return "volc-ark";
    }

    @Override
    public int order() {
        return 200;
    }

    @Override
    public StageResult check(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.COMPLIANCE, "volc-ark 正在做合规审查");

        String scriptJson = request.upstreamJson("SCRIPT");
        if (scriptJson == null || scriptJson.isBlank()) {
            throw new IllegalStateException("合规审查缺少上游剧本（SCRIPT 阶段产出为空）");
        }

        String system = """
                你是短剧内容合规审查员。严格输出 JSON：
                {"passed":true,"score":95,"summary":"","issues":[
                  {"severity":"HIGH|MEDIUM|LOW","category":"","detail":"","suggestion":""}]}
                有 HIGH 问题时 passed 必须为 false。
                """;
        String user = "审查以下剧本：\n" + truncate(scriptJson, 12000);

        String raw = VolcArkLlm.chat(ctx, system, user);
        Map<String, Object> root = Json.readObject(VolcArkJson.extractObject(raw));
        if (root == null) {
            throw new IllegalStateException("volc-ark 合规输出不是合法 JSON");
        }

        boolean passed = VolcArkJson.boolOf(root.get("passed"), false);
        int score = VolcArkJson.intOf(root.get("score"), passed ? 90 : 40);
        List<ComplianceDto.Issue> issues = new ArrayList<>();

        Object issuesObj = root.get("issues");
        if (issuesObj instanceof List) {
            for (Object o : (List<?>) issuesObj) {
                Map<String, Object> m = VolcArkJson.objectOf(o);
                issues.add(new ComplianceDto.Issue(
                        VolcArkJson.str(m.get("severity"), "LOW").toUpperCase(),
                        VolcArkJson.str(m.get("category"), "未分类"),
                        VolcArkJson.str(m.get("detail"), "未描述"),
                        VolcArkJson.str(m.get("suggestion"), "请人工复核")));
            }
        }

        // 与 silflow 实现同样的一致性自检：HIGH 问题 + passed=true 是自相矛盾，必须拦
        boolean hasHigh = issues.stream().anyMatch(i -> "HIGH".equalsIgnoreCase(i.severity()));
        if (hasHigh && passed) {
            throw new IllegalStateException("volc-ark 合规输出矛盾：存在 HIGH 级问题却 passed=true");
        }

        ComplianceDto dto = new ComplianceDto(passed, score, issues,
                VolcArkJson.str(root.get("summary"), passed ? "通过" : "存在待整改问题"));

        return new StageResult("volc-ark",
                "合规审查" + (passed ? "通过" : "未通过") + "（" + issues.size() + " 项问题）",
                Json.write(dto), List.of(), false);
    }

    private String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
