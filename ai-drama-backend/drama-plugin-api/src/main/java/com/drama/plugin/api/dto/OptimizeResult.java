package com.drama.plugin.api.dto;

/**
 * 文本优化结果。
 *
 * @param providerId 实际执行的 provider（真实 LLM 与规则式实现靠它区分——界面必须如实展示，
 *                   否则"本地拼词"会被误当成"大模型润色过了"）
 * @param text       优化后的文本
 * @param notes      改了什么（一句话，直接展示给用户；不允许留空，否则用户无法判断是否值得采纳）
 */
public record OptimizeResult(
        String providerId,
        String text,
        String notes
) {
    public static OptimizeResult of(String providerId, String text, String notes) {
        return new OptimizeResult(providerId, text, notes);
    }
}
