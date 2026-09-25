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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 通用 HTTP JSON 数据源。
 *
 * <p>把"取榜单"抽象成一个**可配置的 URL + 字段映射**，于是接入任何第三方 JSON 接口
 * （自有采集服务、授权数据商、内部中台）都不需要改代码、更不需要改 server。
 * 这正是 SPI 化的意义所在。
 *
 * <p>配置（System property → 环境变量）：
 * <ul>
 *   <li>{@code drama.market.http.url} / {@code DRAMA_MARKET_HTTP_URL} —— 必填，可用 {@code {platform}}、{@code {limit}} 占位</li>
 *   <li>{@code drama.market.http.token} / {@code DRAMA_MARKET_HTTP_TOKEN} —— 可选，作为 Bearer 令牌</li>
 * </ul>
 *
 * <p>★ 未配置 URL 时 {@code ready()=false}：不让一个"一定 401 的数据源"被选出来。
 */
@Extension
public class HttpJsonSource implements MarketDataProvider {

    private static final String PROP_URL = "drama.market.http.url";
    private static final String ENV_URL = "DRAMA_MARKET_HTTP_URL";
    private static final String PROP_TOKEN = "drama.market.http.token";
    private static final String ENV_TOKEN = "DRAMA_MARKET_HTTP_TOKEN";

    @Override
    public String sourceId() {
        return "http-json";
    }

    @Override
    public int order() {
        // 真实数据源优先
        return 100;
    }

    @Override
    public boolean ready() {
        return urlTemplate() != null;
    }

    @Override
    public List<MarketEntry> fetch(String platform, int limit, PluginContext ctx) {
        String template = urlTemplate();
        if (template == null) {
            throw new IllegalStateException("未配置 " + PROP_URL + "（或环境变量 " + ENV_URL + "），无法拉取榜单");
        }

        String platformArg = (platform == null || platform.isBlank()) ? "douyin" : platform;
        int cappedLimit = limit <= 0 ? 20 : Math.min(limit, 200);
        String url = template
                .replace("{platform}", platformArg)
                .replace("{limit}", String.valueOf(cappedLimit));

        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();

            HttpRequest.Builder req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/json")
                    .GET();
            String token = token();
            if (token != null) {
                req.header("Authorization", "Bearer " + token);
            }

            HttpResponse<String> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 != 2) {
                throw new IllegalStateException("榜单接口返回 HTTP " + resp.statusCode()
                        + "（url=" + url + "）");
            }
            return parse(resp.body(), platformArg, cappedLimit);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("拉取榜单失败: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage(), e);
        }
    }

    /**
     * 解析响应。兼容两种常见形状：
     * <ul>
     *   <li>{@code {"entries":[...]}} / {@code {"data":[...]}} / {@code {"list":[...]}}</li>
     *   <li>直接是数组 {@code [...]}</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    private List<MarketEntry> parse(String body, String platform, int limit) {
        Object root = Json.read(body);
        List<Object> list;
        if (root instanceof List) {
            list = (List<Object>) root;
        } else if (root instanceof Map) {
            Map<String, Object> map = (Map<String, Object>) root;
            Object v = map.containsKey("entries") ? map.get("entries")
                    : map.containsKey("data") ? map.get("data")
                    : map.get("list");
            if (!(v instanceof List)) {
                return List.of();
            }
            list = (List<Object>) v;
        } else {
            return List.of();
        }

        List<MarketEntry> out = new ArrayList<>();
        int rank = 1;
        for (Object o : list) {
            if (!(o instanceof Map)) {
                continue;
            }
            Map<String, Object> m = (Map<String, Object>) o;
            out.add(new MarketEntry(
                    intOf(first(m, "rank", "position", "index"), rank),
                    strOr(first(m, "platform", "channel"), platform),
                    strOr(first(m, "title", "name", "dramaName"), "未命名"),
                    strOr(first(m, "genre", "category", "tag"), null),
                    strOr(first(m, "releaseDate", "publishDate", "date"), null),
                    dblOf(first(m, "heat", "hot", "score", "index"), 0),
                    first(m, "revenue", "income") == null ? null
                            : dblOf(first(m, "revenue", "income"), 0),
                    Map.of("source", "http-json")));
            rank++;
        }
        return out.size() > limit ? out.subList(0, limit) : out;
    }

    private Object first(Map<String, Object> m, String... keys) {
        for (String k : keys) {
            if (m.containsKey(k) && m.get(k) != null) {
                return m.get(k);
            }
        }
        return null;
    }

    private String urlTemplate() {
        String v = System.getProperty(PROP_URL);
        if (v != null && !v.isBlank()) {
            return v;
        }
        String e = System.getenv(ENV_URL);
        return (e == null || e.isBlank()) ? null : e;
    }

    private String token() {
        String v = System.getProperty(PROP_TOKEN);
        if (v != null && !v.isBlank()) {
            return v;
        }
        String e = System.getenv(ENV_TOKEN);
        return (e == null || e.isBlank()) ? null : e;
    }

    private String strOr(Object o, String fallback) {
        return o == null ? fallback : String.valueOf(o);
    }

    private int intOf(Object o, int fallback) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? fallback : Integer.parseInt(String.valueOf(o));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private double dblOf(Object o, double fallback) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return o == null ? fallback : Double.parseDouble(String.valueOf(o));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
