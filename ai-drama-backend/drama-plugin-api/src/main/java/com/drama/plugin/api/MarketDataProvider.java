package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import java.util.List;

/**
 * 市场看盘数据源（MK）。SPI 化的目的很明确：接第三方榜单数据时零改 server 代码。
 *
 * <p>已实现三个数据源：{@code manual}（人工录入）/ {@code seed-demo}（演示种子）/
 * {@code http-json}（通用 HTTP JSON 拉取）。
 */
public interface MarketDataProvider extends ExtensionPoint {

    /** 数据源 ID：manual / seed-demo / http-json。 */
    String sourceId();

    /**
     * 拉取某平台的畅销榜。
     *
     * @param platform 平台 ID（douyin / kuaishou …）
     * @param limit    条数上限
     */
    List<MarketEntry> fetch(String platform, int limit, PluginContext ctx);

    default boolean ready() {
        return true;
    }

    default String providerId() {
        return sourceId();
    }

    default int order() {
        return 100;
    }

    /**
     * 一条榜单记录。
     *
     * @param rank        名次
     * @param title       剧名
     * @param genre       题材（分析维度之一）
     * @param releaseDate 发行日期（用来算"获利窗口"）
     * @param heat        热度值
     * @param revenue     估算收益（元）
     * @param raw        原始字段，便于溯源
     */
    record MarketEntry(
            int rank,
            String platform,
            String title,
            String genre,
            String releaseDate,
            double heat,
            Double revenue,
            java.util.Map<String, Object> raw
    ) {
    }
}
