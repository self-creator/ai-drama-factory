package com.drama.server.event;

import com.drama.plugin.api.StageKey;

import java.util.List;

/**
 * 领域事件。全部走进程内 Spring 事件；跨进程/高并发时替换为 MQ
 * ——**事件语义已全部收敛在这里**，换 MQ 时只改发布点，不动业务代码。
 *
 * <p>监听器（日志落库 / 状态回写 / 计费扣费 / 通知 / 预算告警 / 指标回传）各自独立挂载，
 * 互不影响。
 */
public final class DramaEvents {

    private DramaEvents() {
    }

    /** 某个阶段开始。 */
    public record StageStarted(String projectId, StageKey stage, String operatorId) {
    }

    /** 某个阶段完成。 */
    public record StageCompleted(
            String projectId,
            StageKey stage,
            String providerId,
            String summary,
            int assetsCreated,
            long elapsedMs
    ) {
    }

    /** 某个阶段失败（含熔断）。 */
    public record StageFailed(
            String projectId,
            StageKey stage,
            String errorMessage,
            /** 是否因缺少能力而熔断（与业务失败区分，便于前端给出不同引导）。 */
            boolean capabilityMissing,
            /** 缺失的能力名（熔断时非空）。 */
            List<String> missingCapabilities
    ) {
    }

    /** 媒体产出。 */
    public record MediaProduced(String projectId, String assetId, String assetType,
                                String uri, long sizeBytes) {
    }

    /** 整剧终态（COMPLETED / FAILED / SUSPENDED）。 */
    public record DramaFinished(String projectId, String status, String lastError) {
    }

    /** 分发成功。 */
    public record DistributionSucceeded(String projectId, String platformId,
                                        String externalId, String permalink) {
    }

    /** 分发失败（**必须落终态**，否则会被定时任务无限重试）。 */
    public record DistributionFailed(String projectId, String platformId, String error) {
    }

    /** 单阶段扣费完成。 */
    public record CreditsCharged(String projectId, String userId, StageKey stage,
                                 String providerId, long credits, long balanceAfter) {
    }

    /**
     * 预算告警（VG-08）。
     *
     * <p>余额低于阈值即触发；**同一次余额下滑只告警一次**（由监听器记水位实现），
     * 否则每扣一笔都会刷屏。
     */
    public record BudgetAlert(String userId, long balance, long threshold, String projectId) {
    }

    /** 项目因余额不足在阶段边界停机。 */
    public record InsufficientCredits(String projectId, String userId, StageKey stage,
                                      long balance, long required) {
    }

    /**
     * 小说直通产线（NovelDirect）关键节点：终态或里程碑。
     *
     * <p>NovelDirect 有独立状态机（不走 11 道工序的 StageKey），此前完全不发事件，
     * 导致站内通知对这条产线整段空白。status 用 {@code NovelDirectProject.Status.name()}。
     */
    public record NovelDirectStatus(Long projectId, String userId, String status,
                                    String title, String detail) {
    }
}
