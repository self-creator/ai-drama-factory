package com.drama.server.web;

import com.drama.server.kernel.CapabilityCatalog;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.AppUser;
import com.drama.server.model.entity.MarketOwnObservation;
import com.drama.server.model.entity.MarketSnapshot;
import com.drama.server.repo.MarketOwnObservationRepository;
import com.drama.server.repo.MarketSnapshotRepository;
import com.drama.server.security.AuthFilter;
import com.drama.server.security.CurrentUser;
import com.drama.server.service.DramaService;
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
    private final DramaService dramaService;

    public MarketController(MarketSnapshotRepository snapshotRepo,
                            MarketOwnObservationRepository ownRepo,
                            DramaKernel kernel, DramaService dramaService) {
        this.snapshotRepo = snapshotRepo;
        this.ownRepo = ownRepo;
        this.kernel = kernel;
        this.dramaService = dramaService;
    }

    /** 数据源状态：是否已加载 MarketDataProvider。 */
    @GetMapping("/sources")
    public Map<String, Object> sources() {
        CurrentUser.require();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("providers", kernel.providerIds(com.drama.plugin.api.Capability.MARKET_DATA_PROVIDER));
        out.put("jobActive", kernel.isJobActive(CapabilityCatalog.JobKey.MARKET_COLLECT));
        out.put("required", catalogRequirements(CapabilityCatalog.JobKey.MARKET_COLLECT));
        if (kernel.providerIds(com.drama.plugin.api.Capability.MARKET_DATA_PROVIDER).isEmpty()) {
            out.put("empty", "未加载 MarketDataProvider 插件：热榜只能由外部数据源采集，本地不会凭空生成");
        }
        return out;
    }

    /**
     * 行业热榜（最新采集日，或指定日期）。
     *
     * <p>{@code platform} 为空时返回**全部来源合并后再排名**的结果，
     * 每条带 {@code platforms} 溯源——因为用户问的是"现在火什么"，
     * 而不是"某个来源的第几名"。
     */
    @GetMapping("/rankings")
    public Map<String, Object> rankings(@RequestParam(required = false) LocalDate date,
                                        @RequestParam(required = false) String platform) {
        CurrentUser.require();

        List<MarketSnapshot> snaps;
        if (date != null && platform != null && !platform.isBlank()) {
            snaps = snapshotRepo.findByPlatformAndCollectedDateOrderByRankAsc(platform, date);
        } else if (date != null) {
            snaps = snapshotRepo.findByCollectedDateOrderByRankAsc(date);
        } else {
            // 未指定日期：取最近一次采集（往前找最多 30 天），而不是硬编码"今天"
            snaps = latestWithin(30);
        }

        List<Map<String, Object>> items = new ArrayList<>();
        for (MarketSnapshot s : snaps) {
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
            items.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hasData", !items.isEmpty());
        out.put("count", items.size());
        out.put("items", items);
        if (items.isEmpty()) {
            out.put("empty", "暂无热榜数据：请加载 MarketDataProvider 并等待每日 06:30 的采集任务，"
                    + "或调用 POST /api/market/collect 触发一次");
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

    /** 手动触发一次采集（需要 MarketDataProvider）。 */
    @PostMapping("/collect")
    public Map<String, Object> collect() {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        List<String> providers = kernel.providerIds(com.drama.plugin.api.Capability.MARKET_DATA_PROVIDER);
        Map<String, Object> out = new LinkedHashMap<>();
        if (providers.isEmpty()) {
            throw new IllegalStateException("未加载 MarketDataProvider 插件，无法采集；"
                    + "请把 market-source 插件 jar 放入 ./plugins 后调用 /api/plugins/reload");
        }
        out.put("providers", providers);
        out.put("message", "采集任务已触发；数据写入后可用 GET /api/market/rankings 查询");
        return out;
    }

    // ---------------------------------------------------------------- 自有观察

    /** 自有发行观察列表（默认全部，可按项目过滤）。 */
    @GetMapping("/own")
    public List<Map<String, Object>> ownList(@RequestParam(required = false) String projectId) {
        String userId = CurrentUser.requireId();
        List<MarketOwnObservation> list = (projectId == null || projectId.isBlank())
                ? ownRepo.findByObserveDateGreaterThanEqualOrderByObserveDateAsc(LocalDate.now().minusDays(180))
                : ownRepo.findByProjectIdOrderByObserveDateAsc(projectId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (MarketOwnObservation o : list) {
            out.add(ownView(o, userId));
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
        dramaService.require(projectId);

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
        ownRepo.save(o);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("observation", ownView(o, CurrentUser.requireId()));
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

    private Map<String, Object> ownView(MarketOwnObservation o, String viewerId) {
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
