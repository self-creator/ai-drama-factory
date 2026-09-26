package com.drama.server.market;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.MarketDataProvider;
import com.drama.plugin.api.PluginContext;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.MarketSnapshot;
import com.drama.server.repo.MarketSnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 市场看盘采集执行者 —— 「数据源 → 数据表」之间那个**曾经缺失的环节**。
 *
 * <p>背景（复盘）：市场看盘此前只有 SPI、三个 provider、实体、Repository、接口与前端页面，
 * 但**没有任何一处代码调用过 {@link MarketDataProvider#fetch}**：
 * {@code MarketController.collect()} 返回一句"已触发"，{@code ScheduledJobs.marketCollect()}
 * 只打一行日志。于是整条链路永远停在"表里 0 行"。这个类就是补上的那一环。
 *
 * <h3>选源语义：优先级 + 兜底，且兜底必须显式</h3>
 * <ol>
 *   <li>候选 = 所有已登记的 {@code MarketDataProvider}，先滤 {@code ready()}；
 *       未配置的源（如 {@code http-json} 无 URL）不该被选中。</li>
 *   <li>按 {@code order()} 升序依次尝试，**第一个成功返回非空列表的源即采用**，
 *       不再混合多源 —— 混源会让"同一条剧"在两个榜单里出现两次，排名也无从解释。</li>
 *   <li>★ {@code seed-demo} 是演示种子，其数据是编造的。它**默认不参与自动兜底**：
 *       真实源全挂时宁可显式失败，也不把"豪门弃女的逆袭"当成今天的真实榜单。
 *       只有 {@code drama.market.collect.allow-seed-fallback=true}（演示档）才允许，
 *       且结果里 {@code usedSeed=true} 会被前端标黄。</li>
 * </ol>
 *
 * <h3>幂等</h3>
 * 同一 (sourceId, collectedDate) 视为**该源该日的榜单快照**：重采先删后插。
 * 这样"今天 9 点采的"和"今天 18 点采的"不会叠成两份，掉榜的剧也会真的消失
 * ——雷达要看的正是"谁上来了、谁掉下去了"。
 */
@Service
public class MarketCollectService {

    private static final Logger log = LoggerFactory.getLogger(MarketCollectService.class);

    /** 演示种子源的 id：唯一被特殊对待的源，因为它会编数据。 */
    static final String SEED_SOURCE_ID = "seed-demo";

    private final DramaKernel kernel;
    private final MarketSnapshotRepository snapshotRepo;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    /** 真实源全失败时是否允许退回演示种子。默认 false —— 显式失败优于静默降级。 */
    @Value("${drama.market.collect.allow-seed-fallback:false}")
    private boolean allowSeedFallback;

    /** 默认条数上限（0 或负 = 交给数据源自己决定）。 */
    @Value("${drama.market.collect.limit:100}")
    private int defaultLimit;

    public MarketCollectService(DramaKernel kernel, MarketSnapshotRepository snapshotRepo) {
        this.kernel = kernel;
        this.snapshotRepo = snapshotRepo;
    }

    /** 采集今天的榜单。 */
    public CollectReport collectToday() {
        return collect(LocalDate.now(), null, defaultLimit);
    }

    /**
     * 采一次。
     *
     * @param date     采集日（落库的 collectedDate）
     * @param platform 平台过滤；null = 交给数据源决定（红果源会返回全部赛道）
     * @param limit    条数上限，<=0 用默认值
     */
    public CollectReport collect(LocalDate date, String platform, int limit) {
        LocalDate day = date == null ? LocalDate.now() : date;
        int cap = limit <= 0 ? defaultLimit : limit;

        List<MarketDataProvider> candidates = orderedCandidates();
        if (candidates.isEmpty()) {
            throw new IllegalStateException(
                    "未加载任何 MarketDataProvider 插件：请把 market-source 插件 jar 放入 ./plugins 后重载");
        }

        List<String> tried = new ArrayList<>();
        List<Map<String, Object>> failures = new ArrayList<>();
        List<MarketDataProvider> seeds = new ArrayList<>();

        MarketDataProvider chosen = null;
        List<MarketDataProvider.MarketEntry> entries = List.of();
        String emptyReason = null;

        for (MarketDataProvider p : candidates) {
            if (SEED_SOURCE_ID.equals(p.sourceId())) {
                seeds.add(p);
                continue;
            }
            if (!p.ready()) {
                failures.add(failure(p.sourceId(), "未就绪（ready()=false），跳过"));
                continue;
            }
            tried.add(p.sourceId());
            try {
                List<MarketDataProvider.MarketEntry> got = p.fetch(platform, cap, pluginCtx(p, day));
                if (got != null && !got.isEmpty()) {
                    chosen = p;
                    entries = got;
                    break;
                }
                emptyReason = "源 " + p.sourceId() + " 返回 0 条";
                failures.add(failure(p.sourceId(), "返回 0 条"));
            } catch (RuntimeException e) {
                log.warn("[market] 数据源 {} 采集失败: {}", p.sourceId(), e.getMessage());
                failures.add(failure(p.sourceId(), e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        }

        boolean usedSeed = false;
        if (chosen == null && allowSeedFallback) {
            for (MarketDataProvider s : seeds) {
                if (!s.ready()) {
                    continue;
                }
                try {
                    List<MarketDataProvider.MarketEntry> got = s.fetch(platform, cap, pluginCtx(s, day));
                    if (got != null && !got.isEmpty()) {
                        chosen = s;
                        entries = got;
                        usedSeed = true;
                        tried.add(s.sourceId());
                        break;
                    }
                } catch (RuntimeException e) {
                    failures.add(failure(s.sourceId(), e.getClass().getSimpleName() + ": " + e.getMessage()));
                }
            }
        } else if (chosen == null && !seeds.isEmpty()) {
            failures.add(failure(SEED_SOURCE_ID,
                    "真实源全失败；演示种子被显式禁用（drama.market.collect.allow-seed-fallback=false）"));
        }

        if (chosen == null) {
            // 显式失败：不写库、不返回"已触发"，把每个源失败的原因原样带出去
            throw new IllegalStateException("市场采集失败：所有真实数据源均未取到数据。"
                    + (emptyReason == null ? "" : emptyReason + "。")
                    + "已尝试 " + tried + "；明细 " + failures);
        }

        SaveStat stat = persist(chosen.sourceId(), day, entries);
        CollectReport report = new CollectReport(day, chosen.sourceId(), entries.size(),
                stat.inserted, stat.updated, stat.removed, List.copyOf(tried), failures,
                usedSeed, null);
        log.info("[market] 采集完成 {}", report.summary());
        return report;
    }

    /**
     * 候选源：滤掉未就绪的，按 order 升序。
     *
     * <p>order 语义沿用 SPI 约定：真实接口 100 < 红果 200 < 人工 500 < 种子 900。
     */
    private List<MarketDataProvider> orderedCandidates() {
        List<MarketDataProvider> all = kernel.instances(Capability.MARKET_DATA_PROVIDER, MarketDataProvider.class);
        List<MarketDataProvider> out = new ArrayList<>(all);
        out.sort(Comparator.comparingInt(MarketDataProvider::order));
        return out;
    }

    /**
     * 落库：先把该源该日的旧快照删掉，再全量插入。
     *
     * <p>不用"逐条 upsert 保留旧行"是有意的：掉榜的剧必须消失，否则"今日榜单"会出现幽灵条目。
     * 跨日期仍留历史，雷达的趋势分析依赖它。
     */
    private SaveStat persist(String sourceId, LocalDate day, List<MarketDataProvider.MarketEntry> entries) {
        int removed = snapshotRepo.deleteBySourceAndDate(sourceId, day);

        List<MarketSnapshot> rows = new ArrayList<>();
        int rankFallback = 1;
        for (MarketDataProvider.MarketEntry e : entries) {
            MarketSnapshot s = new MarketSnapshot();
            s.setPlatform(blankTo(e.platform(), "unknown"));
            s.setSourceId(sourceId);
            s.setCollectedDate(day);
            s.setRank(e.rank() <= 0 ? rankFallback : e.rank());
            s.setTitle(blankTo(e.title(), "未命名"));
            s.setGenre(e.genre());
            s.setReleaseDate(parseDate(e.releaseDate()));
            s.setHeat(e.heat());
            s.setRevenueCents(e.revenue() == null ? null : Math.round(e.revenue() * 100));
            s.setEpisodeCount(intFromRaw(e));
            s.setRawJson(toJson(e.raw()));
            rows.add(s);
            rankFallback++;
        }
        snapshotRepo.saveAll(rows);

        // 已删掉旧行，所以本次插入的全是"新写入"；updated 恒为 0 是这套快照语义的直接结果，
        // 保留该字段是为了调用方不必区分"首次采集"与"重采"。
        log.debug("[market] 源 {} 日期 {}：删除旧快照 {} 行，写入 {} 行", sourceId, day, removed, rows.size());
        return new SaveStat(rows.size(), 0, removed);
    }

    /** 集数不在 SPI 的 MarketEntry 里（各平台字段名不一），从 raw 里捞。 */
    private Integer intFromRaw(MarketDataProvider.MarketEntry e) {
        Object v = e.raw() == null ? null : e.raw().get("episodeCount");
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v != null) {
            try {
                return Integer.parseInt(String.valueOf(v));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private LocalDate parseDate(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(s.trim());
        } catch (RuntimeException e) {
            log.debug("[market] 无法解析发行日期，留空: {}", s);
            return null;
        }
    }

    private String toJson(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            return com.drama.plugin.api.util.Json.write(raw);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Map<String, Object> failure(String sourceId, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sourceId", sourceId);
        m.put("reason", reason);
        return m;
    }

    private String blankTo(String v, String fallback) {
        return (v == null || v.isBlank()) ? fallback : v;
    }

    private PluginContext pluginCtx(MarketDataProvider p, LocalDate day) {
        String pid = p.providerId();
        Path media = Paths.get(dataDir).toAbsolutePath();
        return new MarketPluginContext(pid, media, day);
    }

    /** 采集期上下文。插件只该从这里拿路径/配置（拿不到 Spring Environment）。 */
    private record MarketPluginContext(String pluginId, Path mediaDir, LocalDate day)
            implements PluginContext {

        @Override
        public String pluginId() {
            return pluginId;
        }

        @Override
        public String config(String property, String envVar, String defaultValue) {
            String v = System.getProperty(property);
            if (v != null && !v.isBlank()) {
                return v;
            }
            if (envVar != null) {
                v = System.getenv(envVar);
                if (v != null && !v.isBlank()) {
                    return v;
                }
            }
            return defaultValue;
        }

        @Override
        public Path mediaDir() {
            return mediaDir;
        }

        @Override
        public Path workDir() {
            return mediaDir.resolveSibling("work").toAbsolutePath();
        }

        @Override
        public com.drama.plugin.api.ProgressReporter progress() {
            return com.drama.plugin.api.ProgressReporter.NOOP;
        }
    }

    private record SaveStat(int inserted, int updated, int removed) {
    }

    /**
     * 一次采集的结果。**刻意不含"成功/失败"布尔**：取不到数据就抛异常，不发报告，
     * 免得调用方把"已触发"误当成"已采集"（这正是修复前的 bug 形态）。
     */
    public record CollectReport(
            LocalDate collectedDate,
            String sourceId,
            int fetched,
            int inserted,
            int updated,
            int removed,
            List<String> triedSources,
            List<Map<String, Object>> failures,
            boolean usedSeed,
            String message
    ) {
        public String summary() {
            return "date=" + collectedDate + " source=" + sourceId
                    + " fetched=" + fetched + " inserted=" + inserted + " removed=" + removed
                    + (usedSeed ? " [演示种子数据]" : "");
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("collectedDate", collectedDate);
            m.put("sourceId", sourceId);
            m.put("fetched", fetched);
            m.put("inserted", inserted);
            m.put("updated", updated);
            m.put("removed", removed);
            m.put("triedSources", triedSources);
            m.put("failures", failures);
            m.put("usedSeed", usedSeed);
            m.put("message", "采集完成：来自 " + sourceId + " 共 " + fetched + " 条"
                    + (usedSeed ? "（演示种子数据，非真实榜单）" : ""));
            return m;
        }
    }
}
