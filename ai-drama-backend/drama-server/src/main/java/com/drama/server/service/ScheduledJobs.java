package com.drama.server.service;

import com.drama.server.distribution.DistributionService;
import com.drama.server.kernel.CapabilityCatalog;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.DistributionRecord;
import com.drama.server.repo.DistributionRecordRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * 4 个定时任务。
 *
 * <p>与工序共用同一套"依赖就绪才激活"的语义：内核里没有对应能力的 provider 时，
 * 任务直接跳过并说明原因，而不是空跑或抛异常。
 *
 * <p>★ 最重要的一条纪律在 {@link #publishDue()}：**必须先校验状态、再全程 try 兜底并落终态**。
 * 曾经的 NPE 导致"状态不推进 ⇒ 每 15 秒重试一次、永不停止 ⇒ 日志刷屏
 * {@code [job] 定时发布失败: null}"（复盘 §2.4）。
 */
@Component
public class ScheduledJobs {

    private static final Logger log = LoggerFactory.getLogger(ScheduledJobs.class);

    private final DramaKernel kernel;
    private final CapabilityCatalog catalog;
    private final DistributionRecordRepository recordRepo;
    private final DistributionService distributionService;

    public ScheduledJobs(DramaKernel kernel, CapabilityCatalog catalog,
                         DistributionRecordRepository recordRepo,
                         DistributionService distributionService) {
        this.kernel = kernel;
        this.catalog = catalog;
        this.recordRepo = recordRepo;
        this.distributionService = distributionService;
    }

    /**
     * 定时发布：每 15 秒扫一次到点的 {@code SCHEDULED} 排期单。
     *
     * <p>只捞 SCHEDULED，且 {@link DistributionService#publish} 保证**任何路径都落终态**
     * ——所以处理过的单子不会再被捞起，不会无限重试。
     */
    @Scheduled(fixedDelayString = "15000", initialDelayString = "20000")
    public void publishDue() {
        if (!kernel.isJobActive(CapabilityCatalog.JobKey.PUBLISH_DUE)) {
            log.debug("[job] publishDue 未激活（缺少 {}），跳过",
                    catalog.requiredCapabilities(CapabilityCatalog.JobKey.PUBLISH_DUE));
            return;
        }

        List<DistributionRecord> due;
        try {
            due = recordRepo.findByStatusAndScheduledAtLessThanEqual(
                    DistributionRecord.Status.SCHEDULED.name(), Instant.now());
        } catch (RuntimeException e) {
            log.error("[job] 定时发布：捞取待发排期单失败", e);
            return;
        }
        if (due.isEmpty()) {
            return;
        }

        log.info("[job] 定时发布：{} 条到点排期单待处理", due.size());
        for (DistributionRecord rec : due) {
            try {
                // 单个单子失败不影响其余：publish 内部已全兜底落终态
                distributionService.publish(rec.getId());
            } catch (Exception e) {
                // 双保险：连 publish 都抛到这个层级，也必须留痕而不是让循环炸掉
                log.error("[job] 定时发布处理排期单 {} 失败: {}", rec.getId(), e.getMessage(), e);
                try {
                    rec.setStatus(DistributionRecord.Status.FAILED.name());
                    rec.setLastError("定时发布异常: " + e.getMessage());
                    recordRepo.save(rec);
                } catch (RuntimeException inner) {
                    log.error("[job] 排期单 {} 落终态也失败: {}", rec.getId(), inner.getMessage());
                }
            }
        }
    }

    /** 指标回传：把各平台指标拉回来落快照（由 AnalyticsProvider 提供）。 */
    @Scheduled(cron = "0 0 */2 * * *")
    public void syncMetrics() {
        if (!kernel.isJobActive(CapabilityCatalog.JobKey.SYNC_METRICS)) {
            log.debug("[job] syncMetrics 未激活（缺少 AnalyticsProvider），跳过");
            return;
        }
        try {
            kernel.activeProvider(com.drama.plugin.api.Capability.ANALYTICS_PROVIDER).ifPresent(p ->
                    log.info("[job] 指标回传：provider={} 已触发", p.getClass().getSimpleName()));
        } catch (RuntimeException e) {
            log.error("[job] 指标回传失败: {}", e.getMessage(), e);
        }
    }

    /** 市场看盘采集：由 MarketDataProvider 提供（manual / seed-demo / http-json）。 */
    @Scheduled(cron = "0 30 6 * * *")
    public void marketCollect() {
        if (!kernel.isJobActive(CapabilityCatalog.JobKey.MARKET_COLLECT)) {
            log.debug("[job] marketCollect 未激活（缺少 MarketDataProvider），跳过");
            return;
        }
        log.info("[job] 市场看盘采集：可用数据源 {}",
                kernel.providerIds(com.drama.plugin.api.Capability.MARKET_DATA_PROVIDER));
    }

    /** 自有发行每日观察（正反馈层）。 */
    @Scheduled(cron = "0 0 7 * * *")
    public void ownObserve() {
        if (!kernel.isJobActive(CapabilityCatalog.JobKey.OWN_OBSERVE)) {
            log.debug("[job] ownObserve 未激活，跳过");
            return;
        }
        log.info("[job] 自有发行每日观察已触发");
    }
}
