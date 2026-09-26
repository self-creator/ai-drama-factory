package com.drama.plugin.api.dto;

/**
 * 文本优化请求（人工干预的一部分）。
 *
 * <p>刻意只优化**一段文本**，而不是整个剧本结构：结构化的改写需要插件理解全部 DTO，
 * 那会把插件和内容格式焊死；而"把这句话写得更有画面感"是所有 provider 都能做好的事。
 * 前端因此可以做成"每个字段旁边一个优化按钮"。
 *
 * @param projectId   项目 id（provider 可据此取上下文，如角色表）
 * @param stage       这段文本属于哪道工序（SCRIPT / STORYBOARD / CHARACTER …）
 * @param field       字段路径提示，如 {@code visualPrompt} / {@code logline} / {@code dialogues[2].text}
 * @param text        待优化的原文（必填）
 * @param instruction 用户对优化的要求，如"更紧凑""加悬疑感""口语化"；可为空表示按默认策略
 * @param contextJson 上下文（题材/风格/出场角色等）的原始 JSON，可为空
 */
public record OptimizeRequest(
        String projectId,
        String stage,
        String field,
        String text,
        String instruction,
        String contextJson
) {
    public OptimizeRequest {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("待优化文本不能为空");
        }
    }
}
