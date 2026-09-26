package com.drama.server.config;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.StageKey;
import com.drama.server.analytics.AnalyticsSyncService;
import com.drama.server.billing.CreditService;
import com.drama.server.billing.repo.BillingStageChargeRepository;
import com.drama.server.kernel.CapabilityCatalog;
import com.drama.server.model.entity.DistributionRecord;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.model.entity.MarketOwnObservation;
import com.drama.server.model.entity.TaskLog;
import com.drama.server.repo.DistributionRecordRepository;
import com.drama.server.repo.DramaProjectRepository;
import com.drama.server.repo.MarketOwnObservationRepository;
import com.drama.server.repo.TaskLogRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * demo 档「历史数据补齐」。
 *
 * <p><b>为什么是 {@code @Order(30)}。</b>本组件依赖两件事先做完：
 * {@code OrphanRunRecovery(15)} 把遗留 RUNNING 收敛成 FAILED（否则状态是半截的，
 * 按它推导出的东西也不可信），{@code PluginRegistry(20)} 把 plugins/ 装载完
 * ——指标回传要靠 {@code AnalyticsProvider} 插件，插件没装载就只会得到
 * "未加载任何 provider"。放在默认 order（最后）是不行的：那样它会跑在插件装载之前。
 *
 * <p><b>为什么需要它。</b>本机库里有 30 多个已经跑完的项目，但它们是在
 * 「工序扣费没接线」「指标回传是空壳」「自有观察没人录」这三条链路断着的时候跑的。
 * 代码补好之后，只有**新跑**的项目才会有数据，于是页面依旧大面积空着——
 * 表现和"没打通"一模一样，没法用来验收。这个组件把**存量项目缺的那部分事实**补上。
 *
 * <p><b>补的是事实，不是编的数字。</b>三段补齐各自的依据：
 * <ol>
 *   <li><b>工序计费</b>：依据 {@code task_log} 里**真实记录下来的**每道工序与 provider，
 *       按 {@link CreditService#charge} 同一个入口回溯记账。所以
 *       {@code Σ计费明细 = Σ积分流水} 这个对账恒等式照样成立，一分不差。</li>
 *   <li><b>指标快照 / 逐场流失</b>：直接调 {@link AnalyticsSyncService}，
 *       走的是和定时任务**完全相同**的路径（选 provider → 调用 → 解析 → 落库）。</li>
 *   <li><b>自有发行观察</b>：这一条**没有真实来源**——它本来就是"人工每天看后台记一笔"，
 *       机器无从得知。所以它是唯一编造的一项，因此必须显式烙上
 *       {@code source=DEMO_SEED}，并在页面上打「演示」标签。
 *       不这么做的话，下一步"该按哪类题材下注"就会被编出来的 ROI 带偏。</li>
 * </ol>
 *
 * <p><b>幂等</b>：三段都先查"有没有"，有就跳过。反复重启不会重复扣费、不会重复播种。
 * 可用 {@code drama.demo.backfill=false} 整体关掉。
 *
 * <p>仅 {@code demo} profile 生效。真实档绝不能跑这个——它会凭空改用户余额。
 */
@Component
@Profile("demo")
@Order(30)
public class DemoDataBackfill {

    private static final Logger log = LoggerFactory.getLogger(DemoDataBackfill.class);

    /** 与 {@link MarketOwnObservation#getSource()} 对应：演示播种。 */
    public static final String SOURCE_DEMO_SEED = "DEMO_SEED";

    /** 回溯记账时，未在 task_log 里找到 provider 的兜底标记（不是真实厂商，界面一眼能看出）。 */
    private static final String PROVIDER_UNKNOWN = "(历史未知)";

    private final DramaProjectRepository projectRepo;
    private final TaskLogRepository taskLogRepo;
    private final BillingStageChargeRepository chargeRepo;
    private final CreditService creditService;
    private final CapabilityCatalog catalog;
    private final MarketOwnObservationRepository ownRepo;
    private final DistributionRecordRepository recordRepo;
    private final AnalyticsSyncService analyticsSyncService;

    @Value("${drama.demo.backfill:true}")
    private boolean enabled;

    public DemoDataBackfill(DramaProjectRepository projectRepo,
                            TaskLogRepository taskLogRepo,
                            BillingStageChargeRepository chargeRepo,
                            CreditService creditService,
                            CapabilityCatalog catalog,
                            MarketOwnObservationRepository ownRepo,
                            DistributionRecordRepository recordRepo,
                            AnalyticsSyncService analyticsSyncService) {
        this.projectRepo = projectRepo;
        this.taskLogRepo = taskLogRepo;
        this.chargeRepo = chargeRepo;
        this.creditService = creditService;
        this.catalog = catalog;
        this.ownRepo = ownRepo;
        this.recordRepo = recordRepo;
        this.analyticsSyncService = analyticsSyncService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void backfill() {
        if (!enabled) {
            log.info("[demo-backfill] drama.demo.backfill=false，跳过历史数据补齐");
            return;
        }
        try {
            backfillCharges();
        } catch (RuntimeException e) {
            log.error("[demo-backfill] 工序计费回溯失败（不影响启动）: {}", e.getMessage(), e);
        }
        try {
            seedOwnObservations();
        } catch (RuntimeException e) {
            log.error("[demo-backfill] 自有观察播种失败（不影响启动）: {}", e.getMessage(), e);
        }
        try {
            syncAnalytics();
        } catch (RuntimeException e) {
            log.error("[demo-backfill] 指标回传失败（不影响启动）: {}", e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ 一、工序计费回溯

    /**
     * 给"跑过但没计过费"的项目补记账。
     *
     * <p>只认 {@code task_log} 里真实出现过的工序——不是照着
     * {@code lastCompletedStage} 硬推。两者在正常项目上等价，但 task_log 多一层证据：
     * 它记着**实际是哪个 provider 干的那道活**，补出来的明细才能落回真实的成本口径。
     */
    private void backfillCharges() {
        int doneProjects = 0;
        int doneCharges = 0;
        int denied = 0;
        List<String> deniedProjects = new ArrayList<>();

        for (DramaProject p : projectRepo.findAll()) {
            if (p.getLastCompletedStage() == null || p.getOwnerId() == null) {
                continue;
            }
            if (chargeRepo.countByProjectId(p.getId()) > 0) {
                continue; // 已计过费（新跑的项目或上次已补齐），幂等跳过
            }

            List<StageLog> ran = stagesRan(p.getId());
            if (ran.isEmpty()) {
                continue; // 没有可信的工序记录，宁可不补也不猜
            }

            int n = 0;
            boolean blocked = false;
            for (StageLog s : ran) {
                String capability = catalog.requiredCapabilities(s.stage()).stream()
                        .findFirst().map(Capability::simpleName).orElse(null);
                if (creditService.charge(p.getOwnerId(), p.getId(), s.stage(), s.providerId(), capability)) {
                    n++;
                } else {
                    // 余额不足：后面的工序**当时也没跑**，本就不该计；到此为止
                    blocked = true;
                    denied++;
                    deniedProjects.add(p.getTitle());
                    break;
                }
            }
            doneProjects++;
            doneCharges += n;
            if (blocked) {
                log.warn("[demo-backfill] 项目 {} 回溯扣费在第 {} 道中断（余额不足），已计 {} 道",
                        p.getId(), n + 1, n);
            }
        }

        log.info("[demo-backfill] 工序计费回溯完成：{} 个项目、{} 条明细{}",
                doneProjects, doneCharges,
                denied == 0 ? "" : "；另有 " + denied + " 个项目因余额不足中断（" + deniedProjects + "）");
    }

    /** 从 task_log 还原"这个项目实际跑过哪些工序、各自是谁干的"，按时间序去重（保留最后一次）。 */
    private List<StageLog> stagesRan(String projectId) {
        Map<StageKey, String> latest = new LinkedHashMap<>();
        List<TaskLog> logs = taskLogRepo.findByProjectIdOrderByCreatedAtAsc(projectId);
        for (TaskLog t : logs) {
            if (t.getStage() == null) {
                continue;
            }
            StageKey key;
            try {
                key = StageKey.valueOf(t.getStage());
            } catch (IllegalArgumentException e) {
                continue; // JOB 类的日志（如 collect）不是工序
            }
            String provider = (t.getProviderId() == null || t.getProviderId().isBlank())
                    ? PROVIDER_UNKNOWN : t.getProviderId();
            // 用 LinkedHashMap 的覆盖语义：同一工序重跑时保留最后一次的 provider
            latest.put(key, provider);
        }
        // 按工序的固定顺序输出，保证扣费顺序与真实生产一致
        List<StageLog> out = new ArrayList<>();
        for (StageKey k : StageKey.ordered()) {
            if (latest.containsKey(k)) {
                out.add(new StageLog(k, latest.get(k)));
            }
        }
        return out;
    }

    private record StageLog(StageKey stage, String providerId) {
    }

    // ------------------------------------------------------------------ 二、自有发行观察播种

    /**
     * 给已发布到平台的项目播种观察记录。
     *
     * <p>挂在**真实已发布的分发记录**上（而不是随便挑几个项目），这样"项目 → 发布平台 → 观察"
     * 这条链在链路上是通的；编造的部分只有数字本身。
     *
     * <p>刻意让几个项目的 ROI 有正有负——全是正的话，正反馈推荐永远指向同一类题材，
     * 看不出链路到底有没有在按数据做判断。
     */
    private void seedOwnObservations() {
        if (ownRepo.count() > 0) {
            log.info("[demo-backfill] 已有 {} 条自有观察，跳过播种", ownRepo.count());
            return;
        }
        List<DistributionRecord> published = recordRepo.findByStatusIn(
                List.of(DistributionRecord.Status.PUBLISHED.name()));
        if (published.isEmpty()) {
            log.info("[demo-backfill] 没有已发布的分发记录，无法播种自有观察（这是诚实的结果，不是 bug）");
            return;
        }

        int projects = 0;
        int rows = 0;
        // 同一项目可能有多条发布记录，按项目去重，每个项目只播一组
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (DistributionRecord r : published) {
            if (!seen.add(r.getProjectId())) {
                continue;
            }
            DramaProject p = projectRepo.findById(r.getProjectId()).orElse(null);
            if (p == null) {
                continue;
            }
            // 用项目 id 做确定性种子：同一项目每次播种得到同一组数字，可复现、可比对
            int seed = Math.abs(r.getProjectId().hashCode());
            rows += seedObservationsFor(p, r, seed, projects);
            projects++;
            if (projects >= 4) {
                break; // 4 个项目 × 3 个窗口足够展示链路，不必把演示数据堆满
            }
        }
        log.info("[demo-backfill] 自有发行观察播种完成：{} 个项目、{} 条记录（source={}，"
                + "页面会标「演示」，不可作决策依据）", projects, rows, SOURCE_DEMO_SEED);
    }

    /** 一个项目播 3 个观察窗口（D+1 / D+7 / D+14），累计口径递增。 */
    private int seedObservationsFor(DramaProject p, DistributionRecord record, int seed, int index) {
        LocalDate release = LocalDate.now().minusDays(20L - index * 3L);
        // 投放+制作成本（分）：演示口径，固定值，让 ROI 分母明确
        long costCents = 60_000L + (seed % 5) * 4_000L;
        // 三档目标 ROI：刻意有赚有亏，好让推荐逻辑真的需要"挑题材"而不是全选
        double[] finalRoi = {1.85, 0.72, 1.35, -0.25};
        double target = finalRoi[Math.abs(seed) % finalRoi.length];
        int[] windows = {1, 7, 14};
        // 收益按窗口逐步爬坡到 target：D+1 约 45%、D+7 约 80%、D+14 到 100%
        double[] progress = {0.45, 0.80, 1.00};

        int n = 0;
        for (int i = 0; i < windows.length; i++) {
            MarketOwnObservation o = new MarketOwnObservation();
            o.setProjectId(p.getId());
            o.setObserveDate(release.plusDays(windows[i]));
            o.setReleaseDate(release);
            o.setPlatform(record.getPlatformId());
            o.setGenre(p.getTheme());
            o.setWindowDays(windows[i]);
            long revenue = Math.round(costCents * (1 + target) * progress[i]);
            o.setRevenueCents(Math.max(revenue, 0));
            o.setViews(50_000L * windows[i] + (seed % 10_000L));
            o.setCompletionRate(0.28 + (seed % 40) / 100.0);
            o.setCostCents(costCents);
            // 窗口越短越不可信 —— 如实标注，不因为"是演示"就一律写 HIGH
            o.setConfidence(windows[i] <= 1 ? "LOW" : windows[i] <= 7 ? "MEDIUM" : "HIGH");
            o.setSource(SOURCE_DEMO_SEED);
            o.setNotes("演示播种数据（DEMO_SEED）：来源不是平台回传，而是 demo 档按项目题材/发布平台生成的样例，"
                    + "用于展示「自有 ROI → 题材正反馈」链路。请勿作为投放决策依据。");
            ownRepo.save(o);
            n++;
        }
        return n;
    }

    // ------------------------------------------------------------------ 三、指标回传

    /** 走与定时任务相同的入口回传一次指标（幂等由 AnalyticsSyncService 保证）。 */
    private void syncAnalytics() {
        List<AnalyticsSyncService.SyncReport> reports = analyticsSyncService.syncAll();
        long ok = reports.stream().filter(AnalyticsSyncService.SyncReport::ok).count();
        int snapshots = reports.stream().mapToInt(AnalyticsSyncService.SyncReport::snapshots).sum();
        int dropoffs = reports.stream().mapToInt(AnalyticsSyncService.SyncReport::dropoffs).sum();
        if (reports.isEmpty()) {
            log.info("[demo-backfill] 指标回传：没有待回传的项目");
            return;
        }
        if (ok == 0) {
            log.error("[demo-backfill] 指标回传全部失败，首个原因: {}", reports.get(0).error());
            return;
        }
        log.info("[demo-backfill] 指标回传完成：{}/{} 个项目成功，快照 {} 条、逐场流失 {} 条",
                ok, reports.size(), snapshots, dropoffs);
    }
}
