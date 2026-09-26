package com.drama.server.analytics;

import com.drama.plugin.api.AnalyticsProvider;
import com.drama.plugin.api.Capability;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProgressReporter;
import com.drama.plugin.api.dto.DramaSpec;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.AnalyticsDropoff;
import com.drama.server.model.entity.AnalyticsSnapshot;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.pipeline.HostPluginContext;
import com.drama.server.repo.AnalyticsDropoffRepository;
import com.drama.server.repo.AnalyticsSnapshotRepository;
import com.drama.server.repo.DramaProjectRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 指标回传执行者 —— 「AnalyticsProvider → analytics_snapshot / analytics_dropoff」之间
 * 那个**曾经完全缺失的环节**。
 *
 * <h3>复盘</h3>
 * 与市场看盘此前的问题**一字不差**：SPI 有、实体有、Repository 有、接口有、前端页面有，
 * 但全项目搜不到任何一处调用 {@code AnalyticsProvider#fetchMetrics}，
 * {@code ScheduledJobs.syncMetrics()} 只打一行 {@code log.info("已触发")}。
 * 于是两张表恒为 0 行，数据分析页永远空 —— 而链路上没有任何一步会报错。
 *
 * <h3>选源语义</h3>
 * 与 {@code MarketCollectService} 保持一致：候选按 {@code order()} 升序依次尝试，
 * **第一个返回非空快照的源即采用**，不混合多源。混源会让同一部剧的播放量被两个来源
 * 各算一遍，加起来的数字既不真也不假，比空表更糟。
 *
 * <h3>幂等</h3>
 * 落库前先清掉该项目的全部快照与逐场流失，再整批插入。所以同一部剧同步一次和十次结果相同，
 * 且**换源之后旧口径会被彻底换掉**，不会留下"半个 mock + 半个真实"的混合体。
 */
@Service
public class AnalyticsSyncService {

    private static final Logger log = LoggerFactory.getLogger(AnalyticsSyncService.class);

    /** 与插件约定一致的 payload 键名。写错任一侧都会**静默丢数据**，故两侧都是常量并配门禁断言。 */
    static final String KEY_SNAPSHOTS = "snapshots";
    static final String KEY_DROPOFFS = "dropoffs";

    private final DramaKernel kernel;
    private final DramaProjectRepository projectRepo;
    private final AnalyticsSnapshotRepository snapshotRepo;
    private final AnalyticsDropoffRepository dropoffRepo;
    private final TransactionTemplate tx;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    /** 全量同步时最多处理多少个项目（按创建时间倒序取最近的），避免真实环境一次性扫全库。 */
    @Value("${drama.analytics.sync.max-projects:200}")
    private int maxProjects;

    public AnalyticsSyncService(DramaKernel kernel,
                                DramaProjectRepository projectRepo,
                                AnalyticsSnapshotRepository snapshotRepo,
                                AnalyticsDropoffRepository dropoffRepo,
                                TransactionTemplate tx) {
        this.kernel = kernel;
        this.projectRepo = projectRepo;
        this.snapshotRepo = snapshotRepo;
        this.dropoffRepo = dropoffRepo;
        this.tx = tx;
    }

    /**
     * 同步全部"已发布"项目（COMPLETED）的指标。
     *
     * <p>只挑 COMPLETED 是有意的：没有任何平台发过的东西不该有播放量。
     * 给未发布项目编一份"播放数据"，是这个项目一直在防的那类谎话。
     */
    public List<SyncReport> syncAll() {
        List<DramaProject> all = new ArrayList<>(projectRepo.findByStatus(DramaProject.Status.COMPLETED));
        all.sort(Comparator.comparing(DramaProject::getCreatedAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        if (all.size() > maxProjects) {
            log.warn("[analytics] 已发布项目 {} 个，超过上限 {}，本次只同步最近的一批",
                    all.size(), maxProjects);
            all = all.subList(0, maxProjects);
        }

        List<SyncReport> reports = new ArrayList<>();
        for (DramaProject p : all) {
            try {
                reports.add(syncProject(p.getId()));
            } catch (RuntimeException e) {
                log.warn("[analytics] 项目 {}（{}）同步失败: {}", p.getId(), p.getTitle(), e.getMessage());
                reports.add(SyncReport.failed(p.getId(), p.getTitle(), e.getMessage()));
            }
        }
        return reports;
    }

    /** 同步单个项目的指标。 */
    public SyncReport syncProject(String projectId) {
        DramaProject p = projectRepo.findById(projectId).orElseThrow(
                () -> new IllegalArgumentException("剧目不存在: " + projectId));

        List<AnalyticsProvider> candidates = orderedCandidates();
        if (candidates.isEmpty()) {
            throw new IllegalStateException("未加载任何 AnalyticsProvider 插件："
                    + "请把 mock-analytics（或真实指标源）插件 jar 放入 ./plugins 后重载");
        }

        StageRequest request = buildRequest(p);
        List<String> tried = new ArrayList<>();
        List<Map<String, Object>> failures = new ArrayList<>();

        AnalyticsProvider chosen = null;
        Map<String, Object> payload = null;
        StageResult result = null;

        for (AnalyticsProvider provider : candidates) {
            tried.add(provider.providerId());
            try {
                StageResult r = provider.fetchMetrics(request, contextOf(provider.providerId()));
                Map<String, Object> parsed = parse(r);
                if (!rows(parsed, KEY_SNAPSHOTS).isEmpty()) {
                    chosen = provider;
                    payload = parsed;
                    result = r;
                    break;
                }
                failures.add(failure(provider.providerId(), "返回 0 条快照"));
            } catch (RuntimeException e) {
                log.warn("[analytics] 指标源 {} 调用失败: {}", provider.providerId(), e.getMessage());
                failures.add(failure(provider.providerId(),
                        e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        }

        if (chosen == null) {
            // 显式失败：不落库、不返回"已触发"，把每个源失败的原因原样带出去
            throw new IllegalStateException("指标回传失败：所有数据源均未取到数据。"
                    + "已尝试 " + tried + "；明细 " + failures);
        }

        SaveStat stat = persist(p.getId(), chosen.providerId(), payload);
        SyncReport report = new SyncReport(p.getId(), p.getTitle(), chosen.providerId(),
                stat.snapshots, stat.dropoffs, stat.removedSnapshots, stat.removedDropoffs,
                result == null ? null : result.summary(), List.copyOf(tried), failures, null);
        log.info("[analytics] {}", report.summary());
        return report;
    }

    // ------------------------------------------------------------------ 内部

    /** 候选源：按 order 升序（真实埋点 100 < mock 800），与市场看盘的约定一致。 */
    private List<AnalyticsProvider> orderedCandidates() {
        List<AnalyticsProvider> all = new ArrayList<>(
                kernel.instances(Capability.ANALYTICS_PROVIDER, AnalyticsProvider.class));
        all.sort(Comparator.comparingInt(AnalyticsProvider::order));
        return all;
    }

    private StageRequest buildRequest(DramaProject p) {
        List<Integer> episodes = new ArrayList<>();
        int count = Math.max(1, p.getEpisodeCount());
        for (int i = 1; i <= count; i++) {
            episodes.add(i);
        }
        DramaSpec spec = new DramaSpec(p.getTitle(), p.getTheme(), p.getStyle(),
                p.getEpisodeCount(), p.getScenesPerEpisode());
        // upstream 留空：指标回传是"从平台往回拉"，不消费任何工序产物。
        // 塞进去只会让插件误以为"上游有东西可读"。
        return new StageRequest(p.getId(), "ANALYTICS_SYNC", spec, Map.of(), episodes, false);
    }

    private PluginContext contextOf(String providerId) {
        return new HostPluginContext(providerId, dataDir, ProgressReporter.NOOP);
    }

    private Map<String, Object> parse(StageResult result) {
        if (result == null || result.payloadJson() == null || result.payloadJson().isBlank()) {
            return Map.of();
        }
        return Json.readObject(result.payloadJson());
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> rows(Map<String, Object> payload, String key) {
        Object v = payload.get(key);
        if (!(v instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    /**
     * 落库：先清该项目旧数据，再整批插入。
     *
     * <p>用 {@link TransactionTemplate} 而不是给本方法加 {@code @Transactional}：
     * provider 调用（可能是网络请求）必须在事务**之外**，否则会长时间占着数据库连接。
     * 同类内部自调用 {@code @Transactional} 方法也不会走代理，等于没加。
     */
    private SaveStat persist(String projectId, String providerId, Map<String, Object> payload) {
        List<AnalyticsSnapshot> snapshots = new ArrayList<>();
        LocalDate today = LocalDate.now();
        for (Map<String, Object> row : rows(payload, KEY_SNAPSHOTS)) {
            AnalyticsSnapshot s = new AnalyticsSnapshot();
            s.setProjectId(projectId);
            s.setProviderId(providerId);
            s.setPlatform(str(row, "platform", "unknown"));
            s.setStatDate(date(row, "statDate", today));
            s.setEpisodeNo(intOf(row, "episodeNo", 1));
            s.setViews(longOf(row, "views"));
            s.setCompletionRate(doubleOf(row, "completionRate"));
            s.setLikes(longOf(row, "likes"));
            s.setComments(longOf(row, "comments"));
            s.setShares(longOf(row, "shares"));
            s.setFollows(longOf(row, "follows"));
            s.setRevenueCents(longOf(row, "revenueCents"));
            snapshots.add(s);
        }

        List<AnalyticsDropoff> dropoffs = new ArrayList<>();
        for (Map<String, Object> row : rows(payload, KEY_DROPOFFS)) {
            AnalyticsDropoff d = new AnalyticsDropoff();
            d.setProjectId(projectId);
            d.setProviderId(providerId);
            d.setEpisodeNo(intOf(row, "episodeNo", 1));
            d.setSceneNo(intOf(row, "sceneNo", 1));
            d.setSceneHeading(str(row, "sceneHeading", null));
            d.setReached(longOf(row, "reached"));
            d.setDropped(longOf(row, "dropped"));
            d.setDropRate(doubleOf(row, "dropRate"));
            Object watch = row.get("avgWatchMs");
            d.setAvgWatchMs(watch instanceof Number n ? n.longValue() : null);
            dropoffs.add(d);
        }

        return tx.execute(status -> {
            int removedSnapshots = snapshotRepo.deleteByProjectId(projectId);
            int removedDropoffs = dropoffRepo.deleteByProjectId(projectId);
            snapshotRepo.saveAll(snapshots);
            dropoffRepo.saveAll(dropoffs);
            return new SaveStat(snapshots.size(), dropoffs.size(), removedSnapshots, removedDropoffs);
        });
    }

    private String str(Map<String, Object> row, String key, String fallback) {
        Object v = row.get(key);
        if (v == null) {
            return fallback;
        }
        String s = String.valueOf(v);
        return s.isBlank() ? fallback : s;
    }

    private LocalDate date(Map<String, Object> row, String key, LocalDate fallback) {
        String s = str(row, key, null);
        if (s == null) {
            return fallback;
        }
        try {
            return LocalDate.parse(s.trim());
        } catch (RuntimeException e) {
            // 日期解析不了就归到今天，而不是丢掉整条 —— 但要在日志里留痕
            log.debug("[analytics] 无法解析 statDate，归入今天: {}", s);
            return fallback;
        }
    }

    private int intOf(Map<String, Object> row, String key, int fallback) {
        Object v = row.get(key);
        return v instanceof Number n ? n.intValue() : fallback;
    }

    private long longOf(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v instanceof Number n ? n.longValue() : 0L;
    }

    private double doubleOf(Map<String, Object> row, String key) {
        Object v = row.get(key);
        return v instanceof Number n ? n.doubleValue() : 0.0;
    }

    private Map<String, Object> failure(String providerId, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("providerId", providerId);
        m.put("reason", reason);
        return m;
    }

    private record SaveStat(int snapshots, int dropoffs, int removedSnapshots, int removedDropoffs) {
    }

    /**
     * 一次同步的结果。**刻意不含"成功/失败"布尔**：取不到数据就抛异常，不发报告，
     * 免得调用方把"已触发"误当成"已回传"（这正是修复前的 bug 形态）。
     */
    public record SyncReport(
            String projectId,
            String title,
            String providerId,
            int snapshots,
            int dropoffs,
            int removedSnapshots,
            int removedDropoffs,
            String providerSummary,
            List<String> triedProviders,
            List<Map<String, Object>> failures,
            String error
    ) {
        static SyncReport failed(String projectId, String title, String error) {
            return new SyncReport(projectId, title, null, 0, 0, 0, 0, null, List.of(), List.of(), error);
        }

        public boolean ok() {
            return error == null;
        }

        public String summary() {
            if (error != null) {
                return "project=" + projectId + " 失败: " + error;
            }
            return "project=" + projectId + " provider=" + providerId
                    + " snapshots=" + snapshots + " dropoffs=" + dropoffs
                    + " removed(" + removedSnapshots + "/" + removedDropoffs + ")";
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("projectId", projectId);
            m.put("title", title);
            m.put("providerId", providerId);
            m.put("snapshots", snapshots);
            m.put("dropoffs", dropoffs);
            m.put("removedSnapshots", removedSnapshots);
            m.put("removedDropoffs", removedDropoffs);
            m.put("providerSummary", providerSummary);
            m.put("ok", ok());
            if (error != null) {
                m.put("error", error);
            }
            return m;
        }
    }
}
