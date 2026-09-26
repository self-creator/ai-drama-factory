package com.drama.plugin.market.source;

import com.drama.plugin.api.MarketDataProvider;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 红果短剧榜单数据源（hongguoduanju.com，抖音集团旗下）。
 *
 * <h3>为什么能抓</h3>
 * 红果 web 端是 <b>SSR</b>：榜单数据以 {@code window._ROUTER_DATA = {...}} 的形式内嵌在首页 HTML 里
 * （为了 SEO）。其 {@code robots.txt} 是 {@code User-agent: * → Allow: /}，
 * 只 Disallow 了 {@code /series/}、{@code /player/*}{@code /*}、{@code /query/} 与若干带查询参数的分类页，
 * <b>首页与榜单页不在禁止之列</b>。所以这里只抓首页，不碰剧集详情与播放页。
 *
 * <h3>★ 拿得到什么、拿不到什么（必须如实）</h3>
 * 首页有 4 个赛道，每赛道 9 条：
 * <ul>
 *   <li>{@code 热播短剧}（综合） → platform {@code hongguo-all}</li>
 *   <li>{@code 热播真人剧} → {@code hongguo-human}</li>
 *   <li>{@code 热播漫剧} → {@code hongguo-comic}</li>
 *   <li>{@code 热播AI剧} → {@code hongguo-ai}　←　与本系统产出直接对标</li>
 * </ul>
 * 每条可拿到：排名 {@code rank}、剧名 {@code series_title}、题材 {@code category_list[]}、
 * 上线时间 {@code create_time}、集数 {@code episode_cnt}、付费类型 {@code pay_type}。
 *
 * <p><b>拿不到绝对热度值</b>：字段 {@code hot_score_data} 是空对象 {@code {}}。
 * 因此 {@code heat} 只能由排名反推（见 {@link #heatOf}），并会在 {@code raw} 里
 * 明确标注 {@code heatBasis=rank-proxy}。**绝不把它当成播放量**。
 * 收入同理，恒为 {@code null}（不是 0）。
 *
 * <h3>失效与降级</h3>
 * 红果改版会导致解析不到数据 —— 此时 {@link #fetch} 返回空列表（而非抛错），
 * 采集器会自动往下兜底到 manual / http-json。可用 {@code drama.market.hongguo.enabled=false} 关停本源。
 */
@Extension
public class HongguoRankSource implements MarketDataProvider {

    private static final String PROP_ENABLED = "drama.market.hongguo.enabled";
    private static final String ENV_ENABLED = "DRAMA_MARKET_HONGGUO_ENABLED";
    private static final String PROP_URL = "drama.market.hongguo.url";
    private static final String ENV_URL = "DRAMA_MARKET_HONGGUO_URL";
    private static final String PROP_TIMEOUT = "drama.market.hongguo.timeout-sec";
    private static final String ENV_TIMEOUT = "DRAMA_MARKET_HONGGUO_TIMEOUT_SEC";
    private static final String PROP_UA = "drama.market.hongguo.user-agent";

    private static final String DEFAULT_URL = "https://hongguoduanju.com/";
    private static final String DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    /** SSR 数据的 JS 变量名。 */
    private static final String ROUTER_DATA_KEY = "_ROUTER_DATA";

    /** 赛道：tab_type → 落库用的 platform 值。 */
    private static final Map<String, String> SECTIONS = new LinkedHashMap<>();

    static {
        SECTIONS.put("all", "hongguo-all");
        SECTIONS.put("human", "hongguo-human");
        SECTIONS.put("comic", "hongguo-comic");
        SECTIONS.put("ai", "hongguo-ai");
    }

    @Override
    public String sourceId() {
        return "hongguo";
    }

    @Override
    public int order() {
        // 真实公开源。排在"显式配置的授权源"(http-json=100) 之后、"人工"(500) 之前。
        return 200;
    }

    @Override
    public boolean ready() {
        return enabled();
    }

    @Override
    public List<MarketEntry> fetch(String platform, int limit, PluginContext ctx) {
        if (!enabled()) {
            throw new IllegalStateException("红果数据源已关闭（" + PROP_ENABLED + "=false）");
        }
        int cap = limit <= 0 ? 200 : Math.min(limit, 500);
        String url = config(PROP_URL, ENV_URL, DEFAULT_URL);
        int timeoutSec = parseInt(config(PROP_TIMEOUT, ENV_TIMEOUT, "25"), 25);

        String html;
        try {
            html = httpGet(url, timeoutSec);
        } catch (RuntimeException e) {
            throw new IllegalStateException("拉取红果首页失败: " + e.getMessage(), e);
        }

        String jsonText = extractRouterData(html);
        if (jsonText == null) {
            // 页面结构变了 —— 返回空而不是抛错，让采集器往下兜底
            return List.of();
        }

        List<MarketEntry> all;
        try {
            all = parse(jsonText);
        } catch (RuntimeException e) {
            throw new IllegalStateException("解析红果 _ROUTER_DATA 失败: " + e.getMessage(), e);
        }
        if (all.isEmpty()) {
            return List.of();
        }

        // platform 过滤：null/blank/hongguo → 全部赛道
        String want = platform == null ? "" : platform.trim().toLowerCase();
        List<MarketEntry> out = new ArrayList<>();
        for (MarketEntry e : all) {
            if (want.isEmpty() || "hongguo".equals(want) || want.equals(e.platform())) {
                out.add(e);
            }
        }
        return out.size() > cap ? out.subList(0, cap) : out;
    }

    // ------------------------------------------------------------------ 解析

    @SuppressWarnings("unchecked")
    private List<MarketEntry> parse(String jsonText) {
        Object rootObj = Json.read(jsonText);
        if (!(rootObj instanceof Map)) {
            return List.of();
        }
        Map<String, Object> root = (Map<String, Object>) rootObj;
        Object loader = root.get("loaderData");
        if (!(loader instanceof Map)) {
            return List.of();
        }
        Object pageObj = ((Map<String, Object>) loader).get("page");
        if (!(pageObj instanceof Map)) {
            return List.of();
        }
        Object sectionsObj = ((Map<String, Object>) pageObj).get("homeSections");
        if (!(sectionsObj instanceof List)) {
            return List.of();
        }

        List<MarketEntry> out = new ArrayList<>();
        for (Object so : (List<Object>) sectionsObj) {
            if (!(so instanceof Map)) {
                continue;
            }
            Map<String, Object> sec = (Map<String, Object>) so;
            String tabType = str(sec.get("tab_type"));
            String tabName = str(sec.get("tab_name"));
            String platformId = SECTIONS.get(tabType == null ? "" : tabType.toLowerCase());
            if (platformId == null) {
                // 未知赛道：不猜，跳过
                continue;
            }
            Object vl = sec.get("video_list");
            if (!(vl instanceof List)) {
                continue;
            }
            List<Object> items = (List<Object>) vl;
            int size = items.size();
            for (int i = 0; i < size; i++) {
                if (!(items.get(i) instanceof Map)) {
                    continue;
                }
                Map<String, Object> v = (Map<String, Object>) items.get(i);
                String title = str(v.get("series_title"));
                if (title == null || title.isBlank()) {
                    continue;
                }
                int rank = intOf(v.get("rank"), i + 1);

                // raw 里带上溯源与"热度是代理值"的声明 —— 数据一旦离开源头就再也分不清了
                Map<String, Object> raw = new LinkedHashMap<>();
                raw.put("source", "hongguo");
                raw.put("tabName", tabName);
                raw.put("tabType", tabType);
                raw.put("seriesId", str(v.get("series_id")));
                raw.put("payType", v.get("pay_type"));
                raw.put("episodeCount", intOf(v.get("episode_cnt"), 0));
                raw.put("heatBasis", "rank-proxy");
                raw.put("heatNote", "红果公开页不提供绝对热度值（hot_score_data 为空），"
                        + "此处 heat 为榜单内排名代理：榜单条数 - 排名 + 1");

                out.add(new MarketEntry(
                        rank,
                        platformId,
                        title,
                        joinCategories(v.get("category_list")),
                        releaseDateOf(v.get("create_time")),
                        heatOf(size, rank),
                        null,
                        raw));
            }
        }
        return out;
    }

    /**
     * 排名代理热度：榜单内越高越热，取值 {@code size - rank + 1}。
     *
     * <p>四个赛道每条都是 9 条，所以不同赛道之间可比；同一赛道内严格单调。
     * <b>它不是播放量</b>，只是"在这张榜里排第几"的单调映射。
     */
    static double heatOf(int size, int rank) {
        if (size <= 0) {
            return 0;
        }
        int r = rank <= 0 ? size : Math.min(rank, size);
        return size - r + 1;
    }

    private String joinCategories(Object listObj) {
        if (!(listObj instanceof List)) {
            return null;
        }
        List<String> names = new ArrayList<>();
        for (Object o : (List<?>) listObj) {
            if (o instanceof Map<?, ?> m) {
                Object n = m.get("name");
                if (n != null && !String.valueOf(n).isBlank()) {
                    names.add(String.valueOf(n));
                }
            } else if (o != null && !String.valueOf(o).isBlank()) {
                names.add(String.valueOf(o));
            }
        }
        return names.isEmpty() ? null : String.join("/", names);
    }

    /** {@code create_time} 是秒级时间戳（字符串或数字），转成东八区日期。 */
    private String releaseDateOf(Object v) {
        if (v == null) {
            return null;
        }
        try {
            long sec = Long.parseLong(String.valueOf(v).trim());
            if (sec <= 0) {
                return null;
            }
            return Instant.ofEpochSecond(sec)
                    .atZone(ZoneId.of("Asia/Shanghai"))
                    .toLocalDate()
                    .toString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 抓取

    /**
     * 从 HTML 里抠出 {@code _ROUTER_DATA = {...}} 的 JSON 文本。
     *
     * <p>必须做**括号配对扫描**而不是正则：JSON 内部有大量嵌套对象，
     * 贪婪正则会把后面的 {@code <script>} 一起吞掉。
     */
    static String extractRouterData(String html) {
        if (html == null) {
            return null;
        }
        int key = html.indexOf(ROUTER_DATA_KEY);
        if (key < 0) {
            return null;
        }
        int start = html.indexOf('{', key);
        if (start < 0) {
            return null;
        }
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = start; i < html.length(); i++) {
            char c = html.charAt(i);
            if (inStr) {
                if (esc) {
                    esc = false;
                } else if (c == '\\') {
                    esc = true;
                } else if (c == '"') {
                    inStr = false;
                }
            } else if (c == '"') {
                inStr = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return html.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private String httpGet(String url, int timeoutSec) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.min(timeoutSec, 15)))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSec))
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .header("User-Agent", config(PROP_UA, null, DEFAULT_UA))
                .GET()
                .build();
        try {
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                throw new IllegalStateException("HTTP " + resp.statusCode());
            }
            return resp.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("请求被中断", e);
        } catch (Exception e) {
            throw new IllegalStateException(e.getClass().getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 配置读取：System property → 环境变量 → 默认值。
     *
     * <p>插件在 PF4J 独立 classloader 里拿不到 Spring Environment，只能走这条通道（复盘 §2.2）。
     * 写错名字**不会报错，只会静默失效**，所以常量集中声明。
     */
    private String config(String property, String envVar, String def) {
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
        return def;
    }

    private boolean enabled() {
        return !"false".equalsIgnoreCase(config(PROP_ENABLED, ENV_ENABLED, "true").trim());
    }

    private int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private int intOf(Object o, int fallback) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? fallback : Integer.parseInt(String.valueOf(o).trim());
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /** 供门禁脚本对照的赛道清单。 */
    public static Map<String, String> sections() {
        return new LinkedHashMap<>(SECTIONS);
    }

    /** 供门禁脚本直接调用解析逻辑，不必真的发网络请求。 */
    public static List<Map<String, Object>> parseForTest(String jsonText) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MarketEntry e : new HongguoRankSource().parse(jsonText)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rank", e.rank());
            m.put("platform", e.platform());
            m.put("title", e.title());
            m.put("genre", e.genre());
            m.put("releaseDate", e.releaseDate());
            m.put("heat", e.heat());
            m.put("revenue", e.revenue());
            m.put("raw", e.raw());
            out.add(m);
        }
        return out;
    }

    /** 今天（东八区）—— 便于门禁脚本比对日期解析。 */
    static LocalDate shanghaiToday() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai"));
    }
}
