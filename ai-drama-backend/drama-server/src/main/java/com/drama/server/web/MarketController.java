package com.drama.server.web;

import com.drama.server.kernel.CapabilityCatalog;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.market.MarketCollectService;
import com.drama.server.market.MarketRadarService;
import com.drama.server.model.entity.AppUser;
import com.drama.server.model.entity.MarketOwnObservation;
import com.drama.server.model.entity.MarketSnapshot;
import com.drama.server.repo.MarketOwnObservationRepository;
import com.drama.server.repo.MarketSnapshotRepository;
import com.drama.server.security.AuthFilter;
import com.drama.server.security.CurrentUser;
import com.drama.server.service.NovelDirectService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 市场看盘（MK 域）：热榜 / 品类分布 / 自有发行观察与 ROI。
 *
 * <p>两套数据刻意分开：
 * <ul>
 *   <li>{@code MarketSnapshot} = 从外部平台采来的行业热榜（他人数据），
 *       按时点留档，可回溯"当时榜单长什么样"；</li>
 *   <li>{@code MarketOwnObservation} = 自家作品的逐日表现与成本，用来算 ROI
 *       ——这是唯一需要"钱"的一侧，所以 {@code roi()} 在成本缺失时**返回 null 而不是 0**：
 *       0 会被误读成"刚好回本"，null 才诚实地表示"算不出"。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/market")
public class MarketController {

    private final MarketSnapshotRepository snapshotRepo;
    private final MarketOwnObservationRepository ownRepo;
    private final DramaKernel kernel;
    private final NovelDirectService novelDirectService;
    private final MarketCollectService collectService;
    private final MarketRadarService radarService;

    public MarketController(MarketSnapshotRepository snapshotRepo,
                            MarketOwnObservationRepository ownRepo,
                            DramaKernel kernel, NovelDirectService novelDirectService,
                            MarketCollectService collectService,
                            MarketRadarService radarService) {
        this.snapshotRepo = snapshotRepo;
        this.ownRepo = ownRepo;
        this.kernel = kernel;
        this.novelDirectService = novelDirectService;
        this.collectService = collectService;
        this.radarService = radarService;
    }

    /** 数据源状态：是否已加载 MarketDataProvider，以及最近采集情况。 */
    @GetMapping("/sources")
    public Map<String, Object> sources() {
        CurrentUser.require();
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> providers = kernel.providerIds(com.drama.plugin.api.Capability.MARKET_DATA_PROVIDER);
        out.put("providers", providers);
        out.put("jobActive", kernel.isJobActive(CapabilityCatalog.JobKey.MARKET_COLLECT));
        out.put("required", catalogRequirements(CapabilityCatalog.JobKey.MARKET_COLLECT));

        // 采集健康度：让"为什么没数据"在页面上直接可见，而不是只看一眼空白表格
        List<LocalDate> dates = snapshotRepo.distinctCollectedDatesDesc();
        if (dates.isEmpty()) {
            out.put("neverCollected", true);
            out.put("hint", "数据源已就绪但从未采集过：点「触发采集」即可拉取当日榜单");
        } else {
            LocalDate latest = dates.get(0);
            out.put("latestCollectedDate", latest);
            out.put("daysBehind", java.time.temporal.ChronoUnit.DAYS.between(latest, LocalDate.now()));
            out.put("latestItemCount", snapshotRepo.countByCollectedDate(latest));
            out.put("latestSources", snapshotRepo.distinctSourcesOfDate(latest));
        }
        if (providers.isEmpty()) {
            out.put("empty", "未加载 MarketDataProvider 插件：热榜只能由外部数据源采集，本地不会凭空生成");
        }
        return out;
    }

    /**
     * 行业热榜（最新采集日，或指定日期），支持按赛道 / 题材筛选。
     *
     * <p><b>★ 修复记录（筛选框点了没反应）</b>：两个筛选参数原来都是"死的"——
     * <ul>
     *   <li>{@code platform}：只有在 {@code date != null} 时才走按平台查的分支，
     *       而前端从不传 {@code date}，于是永远落进"最近一次采集"分支把全量返回，
     *       选哪个赛道都一个结果；</li>
     *   <li>{@code genre}：后端**根本没声明这个参数**，Spring 对多余的 query 参数
     *       是静默丢弃，不报错、不提示。</li>
     * </ul>
     * 两者的共同特征是"不报错、只是没效果"，所以修复的同时把
     * <b>"筛选到底有没有生效"变成可验证的返回值</b>：{@code applied} 回显实际生效的
     * 条件与采集日、{@code totalBeforeFilter} 给出筛选前条数。只看数字变没变就知道真假。
     *
     * <p><b>筛选一律在"该采集日的全量榜单"上做</b>（先取全量、再内存过滤），
     * 而不是把条件塞进 {@code findXxx}：条件一旦渗进查询，就没法同时算出可选项全集，
     * 下拉框会在选中之后自我塌缩成只剩一个值（这正是修 bug 前 {@code platformOptions}
     * 的表现——它从筛选结果现算）。
     *
     * <p>{@code platform} 为空时返回该采集日全部赛道的结果，每条带自己的 {@code rank}
     * ——注意此时 {@code rank} 是**各赛道内部的原始名次**，跨赛道会出现并列，
     * 不要当成全局第几名读。
     */
    @GetMapping("/rankings")
    public Map<String, Object> rankings(@RequestParam(required = false) LocalDate date,
                                        @RequestParam(required = false) String platform,
                                        @RequestParam(required = false) String genre) {
        CurrentUser.require();

        // 先拿该采集日的全量，再过滤 —— 全量同时用来算"可选项全集"
        List<MarketSnapshot> all = loadDaySnapshots(date);
        String p = blankToNull(platform);
        String g = blankToNull(genre);

        List<MarketSnapshot> filtered = new ArrayList<>();
        for (MarketSnapshot s : all) {
            if (p != null && !p.equals(s.getPlatform())) {
                continue;
            }
            if (g != null && !g.equals(s.getGenre())) {
                continue;
            }
            filtered.add(s);
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (MarketSnapshot s : filtered) {
            items.add(snapshotView(s));
        }

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("date", date != null ? date : effectiveDate(all));
        applied.put("platform", p);
        applied.put("genre", g);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hasData", !items.isEmpty());
        out.put("count", items.size());
        out.put("totalBeforeFilter", all.size());
        out.put("applied", applied);
        // 可选项全集：来自未筛选的当日全量，不随筛选变化（否则下拉会塌缩成一个值）
        out.put("availablePlatforms", distinctSorted(all, MarketSnapshot::getPlatform));
        out.put("availableGenres", distinctSorted(all, MarketSnapshot::getGenre));
        out.put("items", items);
        if (items.isEmpty()) {
            out.put("empty", all.isEmpty()
                    ? "暂无热榜数据：请加载 MarketDataProvider 并等待每日 06:30 的采集任务，"
                    + "或调用 POST /api/market/collect 触发一次"
                    : "该采集日没有符合当前筛选的条目（全量 " + all.size() + " 条），换个赛道或题材试试");
        }
        return out;
    }

    /** 品类分布：按 genre 汇总热度与剧目数。 */
    @GetMapping("/genres")
    public Map<String, Object> genres(@RequestParam(required = false) LocalDate date) {
        CurrentUser.require();
        List<MarketSnapshot> snaps = date == null ? latestWithin(30)
                : snapshotRepo.findByCollectedDateOrderByRankAsc(date);

        Map<String, Map<String, Object>> byGenre = new TreeMap<>();
        for (MarketSnapshot s : snaps) {
            String genre = s.getGenre() == null || s.getGenre().isBlank() ? "未分类" : s.getGenre();
            Map<String, Object> row = byGenre.computeIfAbsent(genre, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("genre", k);
                m.put("titles", 0);
                m.put("totalHeat", 0.0);
                m.put("avgRank", 0.0);
                m.put("revenueCents", 0L);
                return m;
            });
            row.put("titles", ((Number) row.get("titles")).intValue() + 1);
            row.put("totalHeat", ((Number) row.get("totalHeat")).doubleValue() + s.getHeat());
            row.put("avgRank", ((Number) row.get("avgRank")).doubleValue() + s.getRank());
            if (s.getRevenueCents() != null) {
                row.put("revenueCents", ((Number) row.get("revenueCents")).longValue() + s.getRevenueCents());
            }
        }

        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> row : byGenre.values()) {
            int n = ((Number) row.get("titles")).intValue();
            row.put("avgRank", n == 0 ? 0.0 : round(((Number) row.get("avgRank")).doubleValue() / n));
            row.put("avgHeat", n == 0 ? 0.0 : round(((Number) row.get("totalHeat")).doubleValue() / n));
            list.add(row);
        }
        list.sort((a, b) -> Double.compare(
                ((Number) b.get("totalHeat")).doubleValue(),
                ((Number) a.get("totalHeat")).doubleValue()));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hasData", !list.isEmpty());
        out.put("genres", list);
        return out;
    }

    /**
     * 手动触发一次采集。
     *
     * <p>★ 修复记录：原实现只返回 {@code {"message":"采集任务已触发"}}，**从未调用
     * MarketDataProvider.fetch()、也没写过一行库**——所以这个接口永远"成功"而表里永远为空。
     * 现在它真的执行采集并把条数/来源/失败明细带回来。
     *
     * <p>取不到任何数据时**抛异常**而不是返回"已触发"：把失败说成成功，
     * 正是这个 bug 藏了这么久的原因。
     */
    @PostMapping("/collect")
    public Map<String, Object> collect(@RequestParam(required = false) String platform,
                                       @RequestParam(required = false) Integer limit) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        MarketCollectService.CollectReport report =
                collectService.collect(LocalDate.now(), platform, limit == null ? 0 : limit);
        return report.toMap();
    }

    /**
     * 市场雷达：今天与上一个采集日比，谁新上榜、谁掉榜、谁在升、题材怎么变。
     *
     * <p>这是「仪表盘」的数据源。没有数据时返回 {@code hasData=false} + 明确说明，
     * 不会用 0 或空数组冒充"没有变化"。
     */
    @GetMapping("/radar")
    public Map<String, Object> radar() {
        CurrentUser.require();
        return radarService.radar();
    }

    /** 趋势：最近 N 个采集日的条目数与题材构成。 */
    @GetMapping("/trend")
    public Map<String, Object> trend(@RequestParam(required = false) String platform,
                                     @RequestParam(required = false, defaultValue = "14") int days) {
        CurrentUser.require();
        return radarService.trend(platform, days);
    }

    /**
     * 市场偏好摘要：剧本生成前"该拍什么"的参考。
     *
     * <p>返回的 {@code text} 就是注入剧本提示词的那一段；同时给出结构化字段供页面渲染。
     * 无快照时 {@code available=false}，调用方据此**跳过注入**而不是硬塞一段空话。
     */
    @GetMapping("/preference")
    public Map<String, Object> preference() {
        CurrentUser.require();
        return radarService.preferenceBrief();
    }

    // ---------------------------------------------------------------- 自有观察

    /** 自有发行观察列表（默认全部，可按项目过滤）。 */
    @GetMapping("/own")
    public List<Map<String, Object>> ownList(@RequestParam(required = false) String projectId) {
        CurrentUser.require();
        List<MarketOwnObservation> list = (projectId == null || projectId.isBlank())
                ? ownRepo.findByObserveDateGreaterThanEqualOrderByObserveDateAsc(LocalDate.now().minusDays(180))
                : ownRepo.findByProjectIdOrderByObserveDateAsc(projectId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (MarketOwnObservation o : list) {
            out.add(ownView(o));
        }
        return out;
    }

    /** 记录一天的观察。 */
    @PostMapping("/own")
    public Map<String, Object> ownRecord(@RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);

        String projectId = str(body, "projectId");
        if (projectId == null || projectId.isBlank()) {
            throw new IllegalArgumentException("projectId 不能为空");
        }
        // 2026-10-11：自有发行观察改挂 novel-direct 任务（用户已弃老 PF4J 剧集体系）。
        // projectId 存 novel-direct 的 Long id 字符串形式，校验走 novel-direct 归属。
        long ndId;
        try {
            ndId = Long.parseLong(projectId);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("projectId 必须是 novel-direct 任务 id：" + projectId);
        }
        novelDirectService.requireOwned(ndId);

        MarketOwnObservation o = new MarketOwnObservation();
        o.setProjectId(projectId);
        o.setEpisodeId(str(body, "episodeId"));
        o.setObserveDate(dateOf(body.get("observeDate")));
        o.setPlatform(str(body, "platform"));
        o.setReleaseDate(dateOf(body.get("releaseDate")));
        o.setGenre(str(body, "genre"));
        o.setViews(longOf(body, "views", 0));
        o.setCompletionRate(doubleOf(body, "completionRate", 0));
        o.setRevenueCents(longOf(body, "revenueCents", 0));
        if (body.containsKey("costCents") && body.get("costCents") != null) {
            o.setCostCents(longOf(body, "costCents", 0));
        }
        o.setWindowDays(intOf(body, "windowDays", 1));
        o.setConfidence(str(body, "confidence") != null ? str(body, "confidence") : "MEDIUM");
        o.setNotes(str(body, "notes"));
        // 人工录入一律记 MANUAL：与 demo 档播种的 DEMO_SEED 分得清，
        // 否则"编的 ROI"会混进真实画像，下一步该按哪类题材下注就说不清了。
        o.setSource("MANUAL");
        ownRepo.save(o);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("observation", ownView(o));
        if (o.getCostCents() == null) {
            out.put("note", "未填成本（costCents），ROI 将显示为 null 而不是 0——0 会被误读成刚好回本");
        }
        return out;
    }

    /** 自有 ROI 汇总：把有成本的数据聚合出整体回本情况。 */
    @GetMapping("/own/roi")
    public Map<String, Object> ownRoi(@RequestParam(required = false) String projectId) {
        CurrentUser.require();
        List<MarketOwnObservation> list = (projectId == null || projectId.isBlank())
                ? ownRepo.findByObserveDateGreaterThanEqualOrderByObserveDateAsc(LocalDate.now().minusDays(180))
                : ownRepo.findByProjectIdOrderByObserveDateAsc(projectId);

        long revenue = 0;
        long cost = 0;
        int withCost = 0;
        int withoutCost = 0;
        for (MarketOwnObservation o : list) {
            revenue += o.getRevenueCents();
            if (o.getCostCents() == null) {
                withoutCost++;
            } else {
                cost += o.getCostCents();
                withCost++;
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("samples", list.size());
        out.put("withCost", withCost);
        out.put("withoutCost", withoutCost);
        out.put("totalRevenueCents", revenue);
        out.put("totalCostCents", withCost == 0 ? null : cost);
        // 没有一条带成本时，整体 ROI 也算不出：返回 null + 说明，而不是编一个 0
        out.put("roi", withCost == 0 ? null : round((double) (revenue - cost) / cost));
        out.put("hasData", !list.isEmpty());
        // 样本里只要有演示数据就标出来：ROI 是要拿去做下注决策的，
        // 混着演示值算出来的 ROI 不标，就等于把"编的"当"量到的"用。
        long demoCount = list.stream().filter(MarketOwnObservation::isDemo).count();
        out.put("demoSamples", demoCount);
        out.put("isMock", demoCount > 0);
        if (demoCount > 0) {
            out.put("note", "其中 " + demoCount + " 条为演示播种数据（非平台回传），ROI 仅用于展示链路，不可作决策依据");
        }
        if (withCost == 0) {
            out.put("empty", "没有任何观察记录了成本，无法计算 ROI；请在提交观察时填写 costCents");
        }
        return out;
    }

    /** 删除一条观察。 */
    @DeleteMapping("/own/{id}")
    public Map<String, Object> ownDelete(@PathVariable String id) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        MarketOwnObservation o = ownRepo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("观察记录不存在: " + id));
        ownRepo.delete(o);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", id);
        return out;
    }

    // ------------------------------------------------------------------ 内部

    /** 取某采集日的全量榜单；{@code date} 为空则取最近一次有数据的采集日。 */
    private List<MarketSnapshot> loadDaySnapshots(LocalDate date) {
        return date != null ? snapshotRepo.findByCollectedDateOrderByRankAsc(date) : latestWithin(30);
    }

    /** 这批快照实际落在哪个采集日 —— 回显给前端，免得用户以为筛的是"今天"。 */
    private LocalDate effectiveDate(List<MarketSnapshot> snaps) {
        return snaps.isEmpty() ? null : snaps.get(0).getCollectedDate();
    }

    /** 去重 + 排序 + 剔空，用于生成筛选下拉的可选项全集。 */
    private List<String> distinctSorted(List<MarketSnapshot> snaps,
                                        java.util.function.Function<MarketSnapshot, String> getter) {
        return snaps.stream()
                .map(getter)
                .filter(v -> v != null && !v.isBlank())
                .distinct()
                .sorted()
                .toList();
    }

    /** 空白字符串一律当"未筛选"，避免 {@code ?genre=} 这种空参数被当成一个真实取值。 */
    private String blankToNull(String v) {
        return (v == null || v.isBlank()) ? null : v;
    }

    /** 单条快照的对外视图。 */
    private Map<String, Object> snapshotView(MarketSnapshot s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("platform", s.getPlatform());
        m.put("sourceId", s.getSourceId());
        m.put("collectedDate", s.getCollectedDate());
        m.put("rank", s.getRank());
        m.put("title", s.getTitle());
        m.put("genre", s.getGenre());
        m.put("releaseDate", s.getReleaseDate());
        m.put("heat", s.getHeat());
        m.put("revenueCents", s.getRevenueCents());
        m.put("episodeCount", s.getEpisodeCount());
        return m;
    }

    /** 从今天往回找最近一次有数据的采集日，避免"今天没采到就是空列表"。 */
    private List<MarketSnapshot> latestWithin(int lookbackDays) {
        LocalDate cursor = LocalDate.now();
        for (int i = 0; i < lookbackDays; i++) {
            List<MarketSnapshot> snaps = snapshotRepo.findByCollectedDateOrderByRankAsc(cursor);
            if (!snaps.isEmpty()) {
                return snaps;
            }
            cursor = cursor.minusDays(1);
        }
        return List.of();
    }

    /**
     * 自有观察的对外形状。
     *
     * <p>★ 修复记录：原来签名是 {@code ownView(MarketOwnObservation o, String viewerId)}，
     * 而 {@code viewerId} **在整个方法体里一次都没被读过** —— 典型死参数：
     * 编译过、静态门禁绿、调用方却以为"这里按观察者做了什么区分"。
     * 实际语义是：{@code MarketOwnObservation} 是**平台级**数据（实体没有 ownerId，
     * 归属挂在 {@code projectId} 上，靠 {@code source=MANUAL/DEMO_SEED} 区分来源），
     * 所以没有"谁的观察"这回事，参数直接删掉。
     */
    private Map<String, Object> ownView(MarketOwnObservation o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.getId());
        m.put("projectId", o.getProjectId());
        m.put("episodeId", o.getEpisodeId());
        m.put("observeDate", o.getObserveDate());
        m.put("platform", o.getPlatform());
        m.put("releaseDate", o.getReleaseDate());
        m.put("genre", o.getGenre());
        m.put("views", o.getViews());
        m.put("completionRate", o.getCompletionRate());
        m.put("revenueCents", o.getRevenueCents());
        m.put("costCents", o.getCostCents());
        m.put("windowDays", o.getWindowDays());
        m.put("confidence", o.getConfidence());
        m.put("notes", o.getNotes());
        // 让界面能分辨"编的数"和"量到的数"
        m.put("source", o.getSource());
        m.put("isDemo", o.isDemo());
        m.put("roi", o.roi() == null ? null : round(o.roi()));
        return m;
    }

    private List<String> catalogRequirements(CapabilityCatalog.JobKey key) {
        List<String> out = new ArrayList<>();
        for (com.drama.plugin.api.Capability c : kernel.catalog().requiredCapabilities(key)) {
            out.add(c.simpleName());
        }
        return out;
    }

    private LocalDate dateOf(Object v) {
        if (v == null || String.valueOf(v).isBlank()) {
            return LocalDate.now();
        }
        try {
            return LocalDate.parse(String.valueOf(v));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("日期格式需为 yyyy-MM-dd: " + v);
        }
    }

    private String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private long longOf(Map<String, Object> body, String key, long fallback) {
        Object v = body.get(key);
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return v == null ? fallback : Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private double doubleOf(Map<String, Object> body, String key, double fallback) {
        Object v = body.get(key);
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return v == null ? fallback : Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private int intOf(Map<String, Object> body, String key, int fallback) {
        Object v = body.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? fallback : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
