package com.drama.server.web;

import com.drama.server.analytics.AnalyticsSyncService;
import com.drama.server.model.entity.AnalyticsDropoff;
import com.drama.server.model.entity.AnalyticsSnapshot;
import com.drama.server.model.entity.AppUser;
import com.drama.server.model.entity.DramaEpisode;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.repo.AnalyticsDropoffRepository;
import com.drama.server.repo.AnalyticsSnapshotRepository;
import com.drama.server.repo.DramaEpisodeRepository;
import com.drama.server.security.AuthFilter;
import com.drama.server.security.CurrentUser;
import com.drama.server.service.DramaService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 数据分析（DA 域）：项目概览 / 趋势 / 流失曲线 / 平台对比。
 *
 * <p>这一层刻意**只做聚合与口径说明**，不臆造数据：
 * 没有快照就返回空数组 + {@code hasData=false}，而不是补一条平滑的假曲线。
 * 假数据在演示时很好看，但会让"接上真实指标源"这件正事被无限推迟。
 */
@RestController
@RequestMapping("/api/analytics")
public class AnalyticsController {

    private final AnalyticsSnapshotRepository snapshotRepo;
    private final AnalyticsDropoffRepository dropoffRepo;
    private final DramaEpisodeRepository episodeRepo;
    private final DramaService dramaService;
    private final AnalyticsSyncService syncService;

    public AnalyticsController(AnalyticsSnapshotRepository snapshotRepo,
                               AnalyticsDropoffRepository dropoffRepo,
                               DramaEpisodeRepository episodeRepo,
                               DramaService dramaService,
                               AnalyticsSyncService syncService) {
        this.snapshotRepo = snapshotRepo;
        this.dropoffRepo = dropoffRepo;
        this.episodeRepo = episodeRepo;
        this.dramaService = dramaService;
        this.syncService = syncService;
    }

    /**
     * 手动触发一次指标回传。
     *
     * <p>存在的理由和 {@code POST /api/market/collect} 一样：定时任务是每 2 小时一轮，
     * 演示与联调不能干等。**取不到数据时抛异常**，不返回"已触发"——
     * 把失败说成成功正是这条链路空转了这么久的根本原因。
     *
     * @param projectId 指定则只同步该剧；不指定则同步全部已发布（COMPLETED）项目
     */
    @PostMapping("/sync")
    public Map<String, Object> sync(@RequestParam(required = false) String projectId) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);

        if (projectId != null && !projectId.isBlank()) {
            AnalyticsSyncService.SyncReport report = syncService.syncProject(projectId);
            Map<String, Object> out = new LinkedHashMap<>(report.toMap());
            out.put("mode", "single");
            out.put("message", "指标回传完成：provider=" + report.providerId()
                    + "，快照 " + report.snapshots() + " 条、逐场流失 " + report.dropoffs() + " 条");
            return out;
        }

        List<AnalyticsSyncService.SyncReport> reports = syncService.syncAll();
        long ok = reports.stream().filter(AnalyticsSyncService.SyncReport::ok).count();
        int snapshots = reports.stream().mapToInt(AnalyticsSyncService.SyncReport::snapshots).sum();
        int dropoffs = reports.stream().mapToInt(AnalyticsSyncService.SyncReport::dropoffs).sum();

        List<Map<String, Object>> items = new ArrayList<>();
        for (AnalyticsSyncService.SyncReport r : reports) {
            items.add(r.toMap());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", "all");
        out.put("projects", reports.size());
        out.put("succeeded", ok);
        out.put("failed", reports.size() - ok);
        out.put("snapshots", snapshots);
        out.put("dropoffs", dropoffs);
        out.put("items", items);
        out.put("message", "指标回传完成：" + ok + "/" + reports.size() + " 个项目成功，"
                + "快照 " + snapshots + " 条、逐场流失 " + dropoffs + " 条");
        return out;
    }

    /** 项目分析概览：累计指标 + 每集汇总。 */
    @GetMapping("/projects/{id}/overview")
    public Map<String, Object> overview(@PathVariable String id) {
        CurrentUser.require();
        DramaProject p = dramaService.requireOwned(id);
        List<AnalyticsSnapshot> snaps = snapshotRepo.findByProjectIdOrderByStatDateAsc(id);

        long views = 0;
        long likes = 0;
        long comments = 0;
        long shares = 0;
        long follows = 0;
        long revenueCents = 0;
        double completionSum = 0;
        int completionN = 0;
        LocalDate from = null;
        LocalDate to = null;
        Set<String> providers = new LinkedHashSet<>();

        for (AnalyticsSnapshot s : snaps) {
            if (s.getProviderId() != null) {
                providers.add(s.getProviderId());
            }
            views += s.getViews();
            likes += s.getLikes();
            comments += s.getComments();
            shares += s.getShares();
            follows += s.getFollows();
            revenueCents += s.getRevenueCents();
            if (s.getCompletionRate() > 0) {
                completionSum += s.getCompletionRate();
                completionN++;
            }
            if (s.getStatDate() != null) {
                if (from == null || s.getStatDate().isBefore(from)) {
                    from = s.getStatDate();
                }
                if (to == null || s.getStatDate().isAfter(to)) {
                    to = s.getStatDate();
                }
            }
        }

        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("views", views);
        totals.put("likes", likes);
        totals.put("comments", comments);
        totals.put("shares", shares);
        totals.put("follows", follows);
        totals.put("revenueCents", revenueCents);
        totals.put("avgCompletionRate", completionN == 0 ? 0.0 : round(completionSum / completionN));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", id);
        out.put("title", p.getTitle());
        out.put("hasData", !snaps.isEmpty());
        out.put("snapshotCount", snaps.size());
        out.put("rangeFrom", from);
        out.put("rangeTo", to);
        out.put("totals", totals);
        out.put("perEpisode", perEpisode(snaps));
        // 数据来源：模拟指标与真实指标必须能在界面上分辨，否则"编的数字"会被当成"量到的数字"。
        out.put("providers", new ArrayList<>(providers));
        out.put("isMock", providers.stream().anyMatch(pid -> pid.contains("mock")));
        if (snaps.isEmpty()) {
            out.put("empty", "尚无指标快照：请确认已加载 AnalyticsProvider 插件（mock-analytics 或真实埋点源），"
                    + "然后调用 POST /api/analytics/sync 回传一次，或等 syncMetrics 定时任务（每 2 小时）");
        }
        return out;
    }

    /** 趋势（按日聚合，可限定天数窗口）。 */
    @GetMapping("/projects/{id}/trend")
    public Map<String, Object> trend(@PathVariable String id,
                                     @RequestParam(defaultValue = "30") int days) {
        CurrentUser.require();
        dramaService.requireOwned(id);

        int window = Math.max(1, Math.min(days, 365));
        LocalDate from = LocalDate.now().minusDays(window - 1L);
        List<AnalyticsSnapshot> snaps =
                snapshotRepo.findByProjectIdAndStatDateGreaterThanEqualOrderByStatDateAsc(id, from);

        // 按日期归并（同一天多平台汇总成一条），用 TreeMap 保证时间序
        Map<LocalDate, long[]> byDate = new TreeMap<>();
        Map<LocalDate, Double> completionByDate = new TreeMap<>();
        for (AnalyticsSnapshot s : snaps) {
            if (s.getStatDate() == null) {
                continue;
            }
            long[] acc = byDate.computeIfAbsent(s.getStatDate(), k -> new long[5]);
            acc[0] += s.getViews();
            acc[1] += s.getLikes();
            acc[2] += s.getComments();
            acc[3] += s.getShares();
            acc[4] += s.getRevenueCents();
            completionByDate.merge(s.getStatDate(), s.getCompletionRate(),
                    (a, b) -> a == 0 ? b : (b == 0 ? a : (a + b) / 2));
        }

        List<Map<String, Object>> points = new ArrayList<>();
        for (Map.Entry<LocalDate, long[]> e : byDate.entrySet()) {
            long[] a = e.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("date", e.getKey());
            m.put("views", a[0]);
            m.put("likes", a[1]);
            m.put("comments", a[2]);
            m.put("shares", a[3]);
            m.put("revenueCents", a[4]);
            m.put("completionRate", round(completionByDate.getOrDefault(e.getKey(), 0.0)));
            points.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", id);
        out.put("windowDays", window);
        out.put("from", from);
        out.put("to", LocalDate.now());
        out.put("hasData", !points.isEmpty());
        out.put("points", points);
        return out;
    }

    /**
     * 流失曲线：按集 × 场给出"到达 / 流失 / 流失率"。
     *
     * <p>这是短剧最核心的诊断图：观众在第几集的第几场跑掉，直接决定下一部怎么改。
     */
    @GetMapping("/projects/{id}/dropoff")
    public Map<String, Object> dropoff(@PathVariable String id,
                                       @RequestParam(required = false) Integer episodeNo) {
        CurrentUser.require();
        dramaService.requireOwned(id);

        List<AnalyticsDropoff> drops = episodeNo == null
                ? dropoffRepo.findByProjectIdOrderByEpisodeNoAscSceneNoAsc(id)
                : dropoffRepo.findByProjectIdAndEpisodeNoOrderBySceneNoAsc(id, episodeNo);

        List<Map<String, Object>> items = new ArrayList<>();
        for (AnalyticsDropoff d : drops) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("episodeNo", d.getEpisodeNo());
            m.put("sceneNo", d.getSceneNo());
            m.put("sceneHeading", d.getSceneHeading());
            m.put("reached", d.getReached());
            m.put("dropped", d.getDropped());
            m.put("dropRate", round(d.getDropRate()));
            m.put("avgWatchMs", d.getAvgWatchMs());
            m.put("platform", d.getPlatform());
            items.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", id);
        out.put("hasData", !items.isEmpty());
        out.put("estimate", true);
        out.put("items", items);
        if (items.isEmpty()) {
            out.put("empty", "暂无流失数据：需接上真实播放埋点或由 AnalyticsProvider 回传逐场到达数；"
                    + "本接口不做字数估算式的伪曲线");
        }
        return out;
    }

    /** 平台对比：把同一项目在各平台的指标并排放，便于看"哪个平台更适合这类题材"。 */
    @GetMapping("/projects/{id}/platforms")
    public Map<String, Object> platforms(@PathVariable String id) {
        CurrentUser.require();
        dramaService.requireOwned(id);
        List<AnalyticsSnapshot> snaps = snapshotRepo.findByProjectIdOrderByStatDateAsc(id);

        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        for (AnalyticsSnapshot s : snaps) {
            String platform = s.getPlatform() == null || s.getPlatform().isBlank()
                    ? "unknown" : s.getPlatform();
            Map<String, Object> row = merged.computeIfAbsent(platform, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("platform", k);
                m.put("views", 0L);
                m.put("likes", 0L);
                m.put("comments", 0L);
                m.put("shares", 0L);
                m.put("follows", 0L);
                m.put("revenueCents", 0L);
                m.put("days", 0);
                return m;
            });
            addTo(row, "views", s.getViews());
            addTo(row, "likes", s.getLikes());
            addTo(row, "comments", s.getComments());
            addTo(row, "shares", s.getShares());
            addTo(row, "follows", s.getFollows());
            addTo(row, "revenueCents", s.getRevenueCents());
            row.put("days", ((Number) row.get("days")).intValue() + 1);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", id);
        out.put("hasData", !merged.isEmpty());
        out.put("platforms", new ArrayList<>(merged.values()));
        return out;
    }

    /**
     * 全局汇总（**管理员看板**）。
     *
     * <p>★ 修复记录：注释写着"管理员看板"，实现里却只有 {@code CurrentUser.require()}——
     * 于是任何登录用户都能拿到全站播放量/收入汇总。**注释与实现不一致**是这条规则的另一副面孔：
     * 它不报错、不影响任何其它门禁，只在被人翻注释时才会暴露。
     * 要么改注释、要么改实现；这里选择改实现（数据本来就是给管理员看板的）。
     */
    @GetMapping("/global")
    public Map<String, Object> global(@RequestParam(defaultValue = "30") int days) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        int window = Math.max(1, Math.min(days, 365));
        LocalDate from = LocalDate.now().minusDays(window - 1L);

        List<AnalyticsSnapshot> snaps = snapshotRepo.findByStatDateGreaterThanEqual(from);
        long views = snaps.stream().mapToLong(AnalyticsSnapshot::getViews).sum();
        long revenue = snaps.stream().mapToLong(AnalyticsSnapshot::getRevenueCents).sum();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("windowDays", window);
        out.put("from", from);
        out.put("snapshotCount", snaps.size());
        out.put("totalViews", views);
        out.put("totalRevenueCents", revenue);
        out.put("hasData", !snaps.isEmpty());
        return out;
    }

    // ------------------------------------------------------------------ 内部

    private List<Map<String, Object>> perEpisode(List<AnalyticsSnapshot> snaps) {
        Map<Integer, Map<String, Object>> byEp = new TreeMap<>();
        for (AnalyticsSnapshot s : snaps) {
            int ep = s.getEpisodeNo();
            Map<String, Object> row = byEp.computeIfAbsent(ep, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("episodeNo", k);
                m.put("views", 0L);
                m.put("likes", 0L);
                m.put("revenueCents", 0L);
                m.put("completionSum", 0.0);
                m.put("n", 0);
                return m;
            });
            addTo(row, "views", s.getViews());
            addTo(row, "likes", s.getLikes());
            addTo(row, "revenueCents", s.getRevenueCents());
            row.put("completionSum", ((Number) row.get("completionSum")).doubleValue() + s.getCompletionRate());
            row.put("n", ((Number) row.get("n")).intValue() + 1);
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : byEp.values()) {
            int n = ((Number) row.get("n")).intValue();
            double sum = ((Number) row.get("completionSum")).doubleValue();
            row.put("avgCompletionRate", n == 0 ? 0.0 : round(sum / n));
            row.remove("completionSum");
            row.remove("n");
            out.add(row);
        }
        return out;
    }

    private void addTo(Map<String, Object> row, String key, long delta) {
        row.put(key, ((Number) row.get(key)).longValue() + delta);
    }

    private double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
