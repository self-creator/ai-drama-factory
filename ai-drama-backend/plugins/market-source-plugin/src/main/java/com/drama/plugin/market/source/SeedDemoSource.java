package com.drama.plugin.market.source;

import com.drama.plugin.api.MarketDataProvider;
import com.drama.plugin.api.PluginContext;
import org.pf4j.Extension;

import java.util.List;
import java.util.Map;

/**
 * 演示种子数据源。
 *
 * <p>它存在的唯一理由是：让整条市场看盘链路（采集 → 落库 → 榜单 → 品类分布 → ROI）
 * 在**没有任何外部依赖**时也能端到端跑通。但它刻意会把自己标记为 {@code seed-demo}——
 * 数据一旦混进真实榜单就再也分不出来了，所以来源必须可辨。
 */
@Extension
public class SeedDemoSource implements MarketDataProvider {

    @Override
    public String sourceId() {
        return "seed-demo";
    }

    @Override
    public int order() {
        // 排在真实数据源之后：有真数据绝不用种子
        return 900;
    }

    @Override
    public List<MarketEntry> fetch(String platform, int limit, PluginContext ctx) {
        String p = (platform == null || platform.isBlank()) ? "douyin" : platform;
        List<MarketEntry> all = List.of(
                entry(1, p, "豪门弃女的逆袭", "都市逆袭", "2026-08-01", 9821.5, 1_280_000.0),
                entry(2, p, "我在古代当团宠", "古装穿越", "2026-07-15", 9102.0, 1_050_000.0),
                entry(3, p, "重生之复仇千金", "重生复仇", "2026-08-12", 8776.4, 960_000.0),
                entry(4, p, "闪婚老公是首富", "都市甜宠", "2026-06-28", 8340.9, 880_000.0),
                entry(5, p, "开局一座荒岛", "脑洞求生", "2026-08-20", 7905.2, 760_000.0),
                entry(6, p, "总裁的隐婚妻", "都市甜宠", "2026-07-03", 7512.7, 700_000.0),
                entry(7, p, "玄门第一锦鲤", "玄学爽文", "2026-08-05", 7188.1, 640_000.0),
                entry(8, p, "末世囤货女王", "末世生存", "2026-06-19", 6801.3, 590_000.0)
        );
        int n = Math.max(1, Math.min(limit <= 0 ? all.size() : limit, all.size()));
        return all.subList(0, n);
    }

    private MarketEntry entry(int rank, String platform, String title, String genre,
                             String releaseDate, double heat, Double revenue) {
        return new MarketEntry(rank, platform, title, genre, releaseDate, heat, revenue,
                Map.of("seed", true, "source", "seed-demo"));
    }
}
