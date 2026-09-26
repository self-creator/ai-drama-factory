package com.drama.server.model;

/**
 * 四种选型策略。
 *
 * <p>刻意做成四种而不是一个"综合分"：把成本和时间揉成一个数，用户没法理解为什么
 * "成本优先"给出一个很贵的方案。四种策略各自的取舍是**可解释的**，
 * 每一项都会带上人话理由。
 */
public enum ModelStrategy {

    COST_FIRST("成本优先", "先比折算单价；同成本比时延（免费档即 0 元，靠成本确为 0 取胜，不额外置顶）"),
    TIME_FIRST("时间优先", "先比预估时延；同等时延看成本"),
    QUALITY_FIRST("质量优先", "先比质量档位；同等档位看成本"),
    BALANCED("均衡", "成本与时延各占一半权重；成本以 10 元/次为满分，时延用不饱和的对数评分");

    private final String displayName;
    private final String rule;

    ModelStrategy(String displayName, String rule) {
        this.displayName = displayName;
        this.rule = rule;
    }

    public String displayName() {
        return displayName;
    }

    public String rule() {
        return rule;
    }

    public static ModelStrategy parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return BALANCED;
        }
        String v = raw.trim().toUpperCase();
        for (ModelStrategy s : values()) {
            if (s.name().equals(v)) {
                return s;
            }
        }
        return BALANCED;
    }
}
