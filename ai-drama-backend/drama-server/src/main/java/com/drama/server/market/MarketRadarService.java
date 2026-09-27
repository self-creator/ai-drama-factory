package com.drama.server.market;

import com.drama.server.model.entity.MarketSnapshot;
import com.drama.server.repo.MarketSnapshotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 市场雷达：把"每天的一张张榜单快照"变成"今天发生了什么变化"。
 *
 * <h3>它只做四件事，全是"对比"，不造数</h3>
 * <ol>
 *   <li><b>新鲜度</b>：最近一次采集是哪天、落后几天、多少条、来自哪些源。</li>
 *   <li><b>新上榜 / 掉榜</b>：与**上一个采集日**比，谁新进来了、谁不见了。</li>
 *   <li><b>排名升降</b>：同一赛道（platform）内，同一部剧的名次变化。</li>
 *   <li><b>题材分布</b>：按主题材聚合，**按剧名去重**——红果有综合榜与分赛道榜，
 *       同一部剧会同时出现在多个榜里，不去重会让"玄幻"的份额凭空翻倍。</li>
 * </ol>
 *
 * <h3>两条诚实约束</h3>
 * <ul>
 *   <li>只有一份快照（首次采集）时，**不输出"新上榜"** ——没有基准就没有变化，
 *       把全部条目报成"新"是编造。改用 {@code notes} 说明。</li>
 *   <li>热度是排名代理值（见 {@code HongguoRankSource}），{@code notes} 里会带上口径声明。</li>
 * </ul>
 */
@Service
public class MarketRadarService {

    private static final Logger log = LoggerFactory.getLogger(MarketRadarService.class);

    /** 数据源中文名 + 是否为"编造数据"。 */
    private static final Map<String, String> SOURCE_LABELS = Map.of(
            "http-json", "授权/自有 JSON 接口",
            "hongguo", "红果短剧榜单（公开）",
            "manual", "人工录入榜单",
            "seed-demo", "演示种子（编造数据）");

    private final MarketSnapshotRepository snapshotRepo;

    public MarketRadarService(MarketSnapshotRepository snapshotRepo) {
        this.snapshotRepo = snapshotRepo;
    }

    /** 完整雷达数据。 */
    public Map<String, Object> radar() {
        List<LocalDate> dates = snapshotRepo.distinctCollectedDatesDesc();
        Map<String, Object> out = new LinkedHashMap<>();

        if (dates.isEmpty()) {
            out.put("hasData", false);
            out.put("empty", "从未采集过市场数据。点「触发采集」立刻拉一次，或等待每日 06:30 的雷达任务。");
            return out;
        }

        LocalDate latest = dates.get(0);
        LocalDate prev = dates.size() > 1 ? dates.get(1) : null;

        List<MarketSnapshot> today = snapshotRepo.findByCollectedDateOrderByRankAsc(latest);
        List<MarketSnapshot> before = prev == null ? List.of()
                : snapshotRepo.findByCollectedDateOrderByRankAsc(prev);

        long daysBehind = ChronoUnit.DAYS.between(latest, LocalDate.now());
        // ★ 基准与最新快照的间隔。>1 说明中间有采集缺口 —— 那时"新上榜/排名变化"实际是
        //   这 N 天的**累计**变化，而不是"昨天→今天"的单日变化。不披露它，界面会把
        //   跨天累计读成单日变化（也是一种编造：数据是真的，口径是错的）。
        long baselineGap = prev == null ? 0L : ChronoUnit.DAYS.between(prev, latest);
        Set<String> sources = new LinkedHashSet<>(snapshotRepo.distinctSourcesOfDate(latest));
        boolean usedSeed = sources.stream().anyMatch(MarketRadarService::isSeed);

        List<String> notes = new ArrayList<>();
        notes.add("热度为**排名代理值**（榜单条数 − 名次 + 1），红果公开页不提供绝对播放量；"
                + "收入字段为空表示「未提供」，不是 0。");
        if (usedSeed) {
            notes.add("★ 当前榜单来自**演示种子数据**，是编造的，不可用于决策；"
                    + "请配置授权数据源或检查红果源。");
        }
        if (prev == null) {
            notes.add("这是第一份市场快照，还没有前一天的对比基准，因此"
                    + "「新上榜」「排名变化」暂不输出（不是没有变化，是无法判断）。");
        } else if (baselineGap > 1) {
            notes.add("本次对比的基准是 " + prev + "，与最新快照（" + latest + "）相隔 "
                    + baselineGap + " 天 —— 中间有采集缺口，下面的「新上榜 / 排名变化」是这 "
                    + baselineGap + " 天的**累计**变化，不是「昨天→今天」的单日变化。");
        }
        if (daysBehind > 1) {
            notes.add("最近一次采集在 " + latest + "，距今 " + daysBehind + " 天，数据已不新鲜。");
        }

        out.put("hasData", true);
        out.put("freshness", freshness(latest, daysBehind, today.size(), sources, usedSeed, prev, baselineGap));
        out.put("sources", sourcesView(sources));
        out.put("platformBreakdown", platformBreakdown(today));
        out.put("topGenres", topGenres(today));
        out.put("newEntries", prev == null ? List.of() : diff(today, before));
        out.put("droppedEntries", prev == null ? List.of() : diff(before, today));
        out.put("risers", prev == null ? List.of() : moves(today, before, true));
        out.put("fallers", prev == null ? List.of() : moves(today, before, false));
        out.put("notes", notes);
        return out;
    }

    private Map<String, Object> freshness(LocalDate latest, long daysBehind, int count,
                                          Set<String> sources, boolean usedSeed,
                                          LocalDate baseline, long baselineGap) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("latestDate", latest);
        // ★ 用了空串哨兵而不是 null：全局 spring.jackson.default-property-inclusion=non_null
        //   会把 null 值整个丢掉，"键在但为空"与"键根本不存在"必须能被区分（README §2.15）。
        m.put("baselineDate", baseline == null ? "" : baseline.toString());
        m.put("baselineGapDays", baselineGap);
        m.put("comparable", baseline != null);
        m.put("daysBehind", daysBehind);
        m.put("isFresh", daysBehind <= 1);
        m.put("itemCount", count);
        m.put("sources", sources);
        m.put("usedSeed", usedSeed);
        return m;
    }

    private List<Map<String, Object>> sourcesView(Set<String> sources) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (String s : sources) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sourceId", s);
            m.put("label", SOURCE_LABELS.getOrDefault(s, s));
            m.put("isSeed", isSeed(s));
            list.add(m);
        }
        return list;
    }

    /** 各赛道条目数，并给出中文名。 */
    private List<Map<String, Object>> platformBreakdown(List<MarketSnapshot> today) {
        Map<String, Integer> count = new TreeMap<>();
        for (MarketSnapshot s : today) {
            count.merge(s.getPlatform() == null ? "unknown" : s.getPlatform(), 1, Integer::sum);
        }
        List<Map<String, Object>> list = new ArrayList<>();
        count.forEach((p, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("platform", p);
            m.put("label", platformLabel(p));
            m.put("count", n);
            list.add(m);
        });
        list.sort((a, b) -> Integer.compare((Integer) b.get("count"), (Integer) a.get("count")));
        return list;
    }

    /**
     * 题材分布（按主题材）。
     *
     * <p>先去重再聚合：同一部剧若同时出现在综合榜与分赛道榜，只算一次（保留最好名次）。
     */
    private List<Map<String, Object>> topGenres(List<MarketSnapshot> today) {
        Map<String, MarketSnapshot> byTitle = dedupeByTitle(today);

        Map<String, int[]> agg = new LinkedHashMap<>();  // genre -> {count, rankSum}
        Map<String, Double> heatSum = new LinkedHashMap<>();
        for (MarketSnapshot s : byTitle.values()) {
            String g = primaryGenre(s.getGenre());
            agg.computeIfAbsent(g, k -> new int[2]);
            agg.get(g)[0]++;
            agg.get(g)[1] += s.getRank();
            heatSum.merge(g, s.getHeat(), Double::sum);
        }

        List<Map<String, Object>> list = new ArrayList<>();
        agg.forEach((g, v) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("genre", g);
            m.put("titles", v[0]);
            m.put("avgRank", round(v[0] == 0 ? 0 : (double) v[1] / v[0]));
            m.put("avgHeat", round(heatSum.getOrDefault(g, 0.0) / Math.max(1, v[0])));
            list.add(m);
        });
        list.sort((a, b) -> Integer.compare((Integer) b.get("titles"), (Integer) a.get("titles")));
        return list;
    }

    /** 差集：返回在 a 但不在 b 的条目（按 platform+title 匹配）。 */
    private List<Map<String, Object>> diff(List<MarketSnapshot> a, List<MarketSnapshot> b) {
        Set<String> bKeys = new LinkedHashSet<>();
        for (MarketSnapshot s : b) {
            bKeys.add(key(s));
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (MarketSnapshot s : a) {
            if (!bKeys.contains(key(s))) {
                list.add(brief(s));
            }
        }
        return list;
    }

    /** 名次变化：只比同一 platform 内的同一部剧（跨赛道名次尺度不同，不可比）。 */
    private List<Map<String, Object>> moves(List<MarketSnapshot> today, List<MarketSnapshot> before, boolean up) {
        Map<String, Integer> beforeRank = new LinkedHashMap<>();
        for (MarketSnapshot s : before) {
            beforeRank.put(key(s), s.getRank());
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (MarketSnapshot s : today) {
            Integer was = beforeRank.get(key(s));
            if (was == null) {
                continue;
            }
            int delta = was - s.getRank();   // 正 = 名次前进
            if (up ? delta > 0 : delta < 0) {
                Map<String, Object> m = brief(s);
                m.put("fromRank", was);
                m.put("toRank", s.getRank());
                m.put("delta", delta);
                list.add(m);
            }
        }
        list.sort((x, y) -> Integer.compare(Math.abs((Integer) y.get("delta")),
                Math.abs((Integer) x.get("delta"))));
        return list;
    }

    private Map<String, MarketSnapshot> dedupeByTitle(List<MarketSnapshot> list) {
        Map<String, MarketSnapshot> out = new LinkedHashMap<>();
        for (MarketSnapshot s : list) {
            out.merge(s.getTitle(), s, (a, b) -> a.getRank() <= b.getRank() ? a : b);
        }
        return out;
    }

    private Map<String, Object> brief(MarketSnapshot s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", s.getTitle());
        m.put("platform", s.getPlatform());
        m.put("platformLabel", platformLabel(s.getPlatform()));
        m.put("rank", s.getRank());
        m.put("genre", s.getGenre());
        m.put("episodeCount", s.getEpisodeCount());
        m.put("releaseDate", s.getReleaseDate());
        return m;
    }

    private String key(MarketSnapshot s) {
        return (s.getPlatform() == null ? "" : s.getPlatform()) + "||" + s.getTitle();
    }

    /** 主题材 = 多级题材的第一段（红果的 genre 形如 "玄幻/异界"）。 */
    static String primaryGenre(String genre) {
        if (genre == null || genre.isBlank()) {
            return "未分类";
        }
        String g = genre.trim();
        int slash = g.indexOf('/');
        return slash > 0 ? g.substring(0, slash) : g;
    }

    /** 赛道中文名。未知的返回原值，不编。 */
    static String platformLabel(String platform) {
        if (platform == null) {
            return "未知";
        }
        return switch (platform) {
            case "hongguo-all" -> "红果热播榜（综合）";
            case "hongguo-human" -> "红果真人剧榜";
            case "hongguo-comic" -> "红果漫剧榜";
            case "hongguo-ai" -> "红果AI剧榜";
            case "douyin" -> "抖音";
            case "kuaishou" -> "快手";
            default -> platform;
        };
    }

    static boolean isSeed(String sourceId) {
        return MarketCollectService.SEED_SOURCE_ID.equals(sourceId);
    }

    private double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /**
     * 市场偏好摘要：给"剧本生成前"用的一段短上下文。
     *
     * <p>刻意做得**短且有界**：只取主题材前 5、赛道分布、数据日期与口径。
     * 太长会挤占剧本提示词预算，而市场信息在生成里只是"佐料"不是"主料"。
     */
    public Map<String, Object> preferenceBrief() {
        List<LocalDate> dates = snapshotRepo.distinctCollectedDatesDesc();
        if (dates.isEmpty()) {
            return Map.of(
                    "available", false,
                    "reason", "尚无市场快照，未向剧本生成注入市场参考");
        }
        LocalDate latest = dates.get(0);
        List<MarketSnapshot> today = snapshotRepo.findByCollectedDateOrderByRankAsc(latest);
        Set<String> sources = new LinkedHashSet<>(snapshotRepo.distinctSourcesOfDate(latest));
        boolean usedSeed = sources.stream().anyMatch(MarketRadarService::isSeed);

        List<Map<String, Object>> genres = topGenres(today);
        int topN = Math.min(5, genres.size());

        // 热门剧名（按赛道去重的 Top 3），给提示词一点"手感"
        List<MarketSnapshot> dedup = new ArrayList<>(dedupeByTitle(today).values());
        dedup.sort(Comparator.comparingInt(MarketSnapshot::getRank));
        List<String> hotTitles = new ArrayList<>();
        for (MarketSnapshot s : dedup) {
            if (hotTitles.size() >= 3) {
                break;
            }
            hotTitles.add(s.getTitle());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", true);
        out.put("dataDate", latest);
        out.put("usedSeed", usedSeed);
        out.put("disclaimer", usedSeed
                ? "★ 以下市场信息来自**演示种子数据**（编造），不可作为创作依据"
                : "市场信息来自公开榜单，热度为排名代理值，仅供参考");
        out.put("topGenres", genres.subList(0, topN));
        out.put("hotTitles", hotTitles);
        out.put("platformBreakdown", platformBreakdown(today));
        out.put("text", renderPreferenceText(latest, genres.subList(0, topN), hotTitles, usedSeed));
        return out;
    }

    /** 把偏好摘要渲染成一段可直接塞进提示词的中文。 */
    private String renderPreferenceText(LocalDate date, List<Map<String, Object>> genres,
                                        List<String> hotTitles, boolean usedSeed) {
        StringBuilder sb = new StringBuilder();
        sb.append("【市场参考 · ").append(date).append("】");
        if (usedSeed) {
            sb.append("（注意：本段为演示数据，非真实榜单）");
        }
        sb.append('\n');
        if (!genres.isEmpty()) {
            sb.append("当前热度靠前的题材：");
            for (int i = 0; i < genres.size(); i++) {
                Map<String, Object> g = genres.get(i);
                if (i > 0) {
                    sb.append("、");
                }
                sb.append(g.get("genre")).append("（").append(g.get("titles")).append(" 部上榜）");
            }
            sb.append('\n');
        }
        if (!hotTitles.isEmpty()) {
            sb.append("榜首作品：").append(String.join("、", hotTitles)).append('\n');
        }
        sb.append("说明：热度为榜单排名代理值，不是播放量；请仅作题材倾向参考，不要照抄上述作品。");
        return sb.toString();
    }

    /** 趋势：某赛道（或全部）在最近 N 天的题材与条目数变化。 */
    public Map<String, Object> trend(String platform, int days) {
        int n = days <= 0 ? 14 : Math.min(days, 90);
        Map<String, Object> out = new LinkedHashMap<>();

        List<LocalDate> dates = snapshotRepo.distinctCollectedDatesDesc();
        if (dates.isEmpty()) {
            out.put("hasData", false);
            out.put("empty", "尚无市场快照，无法生成趋势");
            return out;
        }
        List<LocalDate> window = dates.stream().limit(n).sorted().toList();

        List<Map<String, Object>> points = new ArrayList<>();
        for (LocalDate d : window) {
            List<MarketSnapshot> snaps = (platform == null || platform.isBlank())
                    ? snapshotRepo.findByCollectedDateOrderByRankAsc(d)
                    : snapshotRepo.findByPlatformAndCollectedDateOrderByRankAsc(platform, d);
            List<Map<String, Object>> genres = topGenres(snaps);
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("date", d);
            p.put("count", snaps.size());
            p.put("genres", genres);
            points.add(p);
        }

        out.put("hasData", !points.isEmpty());
        out.put("platform", platform == null || platform.isBlank() ? "all" : platform);
        out.put("days", window.size());
        out.put("points", points);
        out.put("note", "每个点对应当日采集快照的题材构成；只有一天数据时无法看出走向。");
        return out;
    }
}
