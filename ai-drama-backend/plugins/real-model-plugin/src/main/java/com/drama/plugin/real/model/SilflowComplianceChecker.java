package com.drama.plugin.real.model;

import com.drama.plugin.api.ComplianceChecker;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.ComplianceDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 合规审查（真实）：调 LLM 逐项判定，并**如实回传不合格项**。
 *
 * <p>★ 与 mock 的关键差别：mock 永远 passed=true；真实实现**必须能返回 passed=false 并带问题清单**。
 * 一个永远通过的合规检查等于没有检查，而它比"没有检查"更危险——因为它给了虚假的安心。
 */
@Extension
public class SilflowComplianceChecker implements ComplianceChecker, Probeable {

    /**
     * 自检：本 provider 走硅基流动 HTTP，只验证 key 与端点
     * （限免模型单 token 调用，成本≈0），**不产生任何付费生成**。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return SilflowProbe.llm(ctx, "合规检查");
    }

    @Override
    public String providerId() {
        return "silflow";
    }

    @Override
    public int order() {
        return 100;
    }

    @Override
    public StageResult check(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.COMPLIANCE, "silflow 正在做合规审查");

        String scriptJson = request.upstreamJson("SCRIPT");
        if (scriptJson == null || scriptJson.isBlank()) {
            throw new IllegalStateException("合规审查缺少上游剧本（SCRIPT 阶段产出为空）");
        }

        String system = """
                你是短剧内容合规审查员。请严格按 JSON 输出，不要任何解释：
                {"passed":true,"score":95,"summary":"总体结论",
                 "issues":[{"severity":"HIGH|MEDIUM|LOW","category":"分类",
                            "detail":"问题描述","suggestion":"修改建议"}]}
                审查维度：暴力、色情、政治敏感、价值观导向、版权风险、未成年人保护。
                无问题时 issues 为空数组。有 HIGH 问题时 passed 必须为 false。
                """;
        String user = "请审查以下剧本 JSON：\n" + truncate(scriptJson, 12000);

        Map<String, Object> root = SilflowLlm.withRetry("合规审查", () -> {
            String raw = SilflowLlm.chat(ctx, system, user);
            Map<String, Object> r = Json.readObject(SilflowLlm.extractJson(raw));
            if (r == null) {
                throw new IllegalStateException("silflow 合规审查输出不是合法 JSON");
            }
            return r;
        });

        boolean passed = boolOf(root.get("passed"), false);
        int score = intOf(root.get("score"), passed ? 90 : 40);
        List<ComplianceDto.Issue> issues = parseIssues(root.get("issues"));

        // 一致性自检：有 HIGH 问题却声称通过 —— 这种自相矛盾必须暴露，不能放过
        boolean hasHigh = issues.stream().anyMatch(i -> "HIGH".equalsIgnoreCase(i.severity()));
        if (hasHigh && passed) {
            throw new IllegalStateException("silflow 合规输出矛盾：存在 HIGH 级问题却 reported passed=true；"
                    + "拒绝采信（宁可失败也不放过高危内容）");
        }

        ComplianceDto dto = new ComplianceDto(passed, score, issues,
                str(root.get("summary"), passed ? "通过" : "存在待整改问题"));

        return new StageResult("silflow",
                "合规审查" + (passed ? "通过" : "未通过") + "（" + issues.size() + " 项问题）",
                Json.write(dto), List.of(), false);
    }

    @SuppressWarnings("unchecked")
    private List<ComplianceDto.Issue> parseIssues(Object o) {
        List<ComplianceDto.Issue> issues = new ArrayList<>();
        if (!(o instanceof List)) {
            return issues;
        }
        for (Object e : (List<Object>) o) {
            Map<String, Object> m = SilflowLlm.objectOf(e);
            String detail = str(m.get("detail"), "未描述");
            issues.add(new ComplianceDto.Issue(
                    normalizeSeverity(str(m.get("severity"), "LOW")),
                    str(m.get("category"), "未分类"),
                    detail,
                    str(m.get("suggestion"), "请人工复核")));
        }
        return issues;
    }

    private String normalizeSeverity(String s) {
        if (s == null) {
            return "LOW";
        }
        String u = s.trim().toUpperCase();
        return switch (u) {
            case "HIGH", "MEDIUM", "LOW" -> u;
            default -> "LOW";
        };
    }

    private boolean boolOf(Object o, boolean fallback) {
        if (o instanceof Boolean b) {
            return b;
        }
        return o == null ? fallback : Boolean.parseBoolean(String.valueOf(o));
    }

    private int intOf(Object o, int fallback) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? fallback : Integer.parseInt(String.valueOf(o));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private String str(Object o, String fallback) {
        String s = o == null ? null : String.valueOf(o);
        return (s == null || s.isBlank()) ? fallback : s;
    }

    private String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
