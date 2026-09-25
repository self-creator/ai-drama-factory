package com.drama.plugin.market.source;

import com.drama.plugin.api.MarketDataProvider;
import com.drama.plugin.api.PluginContext;
import org.pf4j.Extension;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 人工录入数据源。
 *
 * <p>从一份人工维护的 JSON 文件读取（默认 {@code <mediaDir>/../market/manual.json}）。
 * 为什么要保留"人工"这条路：第三方榜单大多有反爬与授权限制，
 * 在拿到正式数据合作之前，运营手工整理一份榜单是最现实的做法——
 * 与其让系统空转，不如让它能消费人工数据。
 */
@Extension
public class ManualSource implements MarketDataProvider {

    @Override
    public String sourceId() {
        return "manual";
    }

    @Override
    public int order() {
        // 人工数据可信度较高，排在种子之前、真实接口之后
        return 500;
    }

    @Override
    public boolean ready() {
        return manualFile(null) != null;
    }

    @Override
    public List<MarketEntry> fetch(String platform, int limit, PluginContext ctx) {
        Path file = manualFile(ctx);
        if (file == null || !Files.exists(file)) {
            // 明确"没有数据"：返回空列表而不是造数据
            return List.of();
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            return parse(json, platform, limit);
        } catch (Exception e) {
            throw new IllegalStateException("读取人工榜单失败: " + file + "（" + e.getMessage() + "）", e);
        }
    }

    private Path manualFile(PluginContext ctx) {
        String configured = System.getProperty("drama.market.manual-file");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("DRAMA_MARKET_MANUAL_FILE");
        }
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        if (ctx == null) {
            return null;
        }
        return ctx.mediaDir().resolve("../market/manual.json").normalize();
    }

    /**
     * 解析人工 JSON。格式：{@code {"entries":[{"rank":1,"title":"…","genre":"…",
     * "releaseDate":"2026-08-01","heat":123,"revenue":456}]}}
     */
    @SuppressWarnings("unchecked")
    private List<MarketEntry> parse(String json, String platform, int limit) {
        Object root = com.drama.plugin.api.util.Json.read(json);
        if (!(root instanceof Map)) {
            throw new IllegalStateException("人工榜单 JSON 顶层必须是对象");
        }
        Object entriesObj = ((Map<String, Object>) root).get("entries");
        if (!(entriesObj instanceof List)) {
            return List.of();
        }

        String p = (platform == null || platform.isBlank()) ? "manual" : platform;
        List<MarketEntry> out = new ArrayList<>();
        for (Object o : (List<Object>) entriesObj) {
            if (!(o instanceof Map)) {
                continue;
            }
            Map<String, Object> m = (Map<String, Object>) o;
            out.add(new MarketEntry(
                    intOf(m.get("rank"), out.size() + 1),
                    str(m.get("platform")) == null ? p : str(m.get("platform")),
                    str(m.get("title")),
                    str(m.get("genre")),
                    str(m.get("releaseDate")),
                    dblOf(m.get("heat"), 0),
                    m.get("revenue") == null ? null : dblOf(m.get("revenue"), 0),
                    Map.of("source", "manual")));
        }
        int n = limit <= 0 ? out.size() : Math.min(limit, out.size());
        return out.subList(0, n);
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private int intOf(Object o, int fallback) {
        return o instanceof Number n ? n.intValue() : fallback;
    }

    private double dblOf(Object o, double fallback) {
        return o instanceof Number n ? n.doubleValue() : fallback;
    }
}
