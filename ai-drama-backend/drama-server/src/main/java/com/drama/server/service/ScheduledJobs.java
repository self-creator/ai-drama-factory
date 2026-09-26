package com.drama.server.service;

import com.drama.server.analytics.AnalyticsSyncService;
import com.drama.server.distribution.DistributionService;
import com.drama.server.kernel.CapabilityCatalog;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.market.MarketCollectService;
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
    private final MarketCollectService marketCollectService;
    private final AnalyticsSyncService analyticsSyncService;

    public ScheduledJobs(DramaKernel kernel, CapabilityCatalog catalog,
                         DistributionRecordRepository recordRepo,
                         DistributionService distributionService,
                         MarketCollectService marketCollectService,
                         AnalyticsSyncService analyticsSyncService) {
        this.kernel = kernel;
        this.catalog = catalog;
        this.recordRepo = recordRepo;
        this.distributionService = distributionService;
        this.marketCollectService = marketCollectService;
        this.analyticsSyncService = analyticsSyncService;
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

    /**
     * 指标回传：把各平台指标拉回来落快照（由 AnalyticsProvider 提供）。
     *
     * <p>★ 修复记录：原实现只 {@code log.info("provider=… 已触发")} 就结束了 ——
     * 从不调用 {@code fetchMetrics}、也不写库，于是 {@code analytics_snapshot} 恒为 0 行、
     * 数据分析页永远空。与 {@link #marketCollect()} 的旧 bug 是同一形态：
     * 名字叫"同步"，实际只打了个招呼。现在真正调用 {@link AnalyticsSyncService} 并把
     * 结果（项目数/快照数/来源）落日志；失败走 catch，不吞异常。
     */
    @Scheduled(cron = "0 0 */2 * * *")
    public void syncMetrics() {
        if (!kernel.isJobActive(CapabilityCatalog.JobKey.SYNC_METRICS)) {
            log.debug("[job] syncMetrics 未激活（缺少 AnalyticsProvider），跳过");
            return;
        }
        try {
            var reports = analyticsSyncService.syncAll();
            long ok = reports.stream().filter(r -> r.ok()).count();
            int snapshots = reports.stream().mapToInt(r -> r.snapshots()).sum();
            int dropoffs = reports.stream().mapToInt(r -> r.dropoffs()).sum();
            String providers = reports.stream()
                    .map(r -> r.providerId()).filter(java.util.Objects::nonNull)
                    .distinct().reduce((a, b) -> a + "," + b).orElse("无");
            log.info("[job] 指标回传完成：{}/{} 个项目成功，快照 {} 条、逐场流失 {} 条，来源={}",
                    ok, reports.size(), snapshots, dropoffs, providers);
            if (ok == 0 && !reports.isEmpty()) {
                log.error("[job] 指标回传全部失败，首个原因: {}", reports.get(0).error());
            }
        } catch (RuntimeException e) {
            log.error("[job] 指标回传失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 市场看盘采集（每日雷达）：由 MarketDataProvider 提供。
     *
     * <p>可用数据源按 order 优先级：{@code http-json}(100，需配置) → {@code hongguo}(200，红果公开榜)
     * → {@code manual}(500，人工 JSON) → {@code seed-demo}(900，演示种子，默认不兜底)。
     *
     * <p>★ 修复记录：原实现只 {@code log.info("可用数据源 {}")} 就结束了 —— 采集链路因此
     * 永远停在"表里 0 行"。现在真正调用 {@link MarketCollectService} 并把结果（条数/来源）
     * 落日志；失败走 catch，不吞异常。
     */
    @Scheduled(cron = "${drama.market.collect.cron:0 30 6 * * *}")
    public void marketCollect() {
        if (!kernel.isJobActive(CapabilityCatalog.JobKey.MARKET_COLLECT)) {
            log.debug("[job] marketCollect 未激活（缺少 MarketDataProvider），跳过");
            return;
        }
        try {
            MarketCollectService.CollectReport report = marketCollectService.collectToday();
            log.info("[job] 市场看盘采集完成: {}", report.summary());
            if (report.usedSeed()) {
                log.warn("[job] 本次市场数据来自**演示种子**（非真实榜单）；"
                        + "请配置 http-json 授权源或检查红果源是否可用");
            }
        } catch (RuntimeException e) {
            log.error("[job] 市场看盘采集失败: {}", e.getMessage(), e);
        }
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
