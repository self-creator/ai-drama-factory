package com.drama.plugin.mock.analytics;

import com.drama.plugin.api.AnalyticsProvider;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Mock 指标回传源 —— 让「数据分析」在**没有任何真实平台埋点**时也能端到端跑通。
 *
 * <h3>三条设计约束</h3>
 *
 * <ol>
 *   <li><b>确定性</b>：随机数种子由 {@code projectId} 派生。同一部剧反复同步，
 *       产出的数字**完全一致**。这条不是洁癖 —— 门禁要能断言"同步两次结果相同"，
 *       不可复现的随机数据会让任何断言都变成薛定谔的。</li>
 *   <li><b>可辨认</b>：{@link #providerId()} 返回 {@code mock-analytics}，宿主会把它
 *       逐行写进 {@code analytics_snapshot.provider_id}。模拟数据一旦混进真实指标就再也
 *       分不出来（市场看盘的 {@code seed-demo} 已经踩过这个坑），所以来源必须落库可查。</li>
 *   <li><b>形状可信</b>：数字不追求好看，追求"像真的" —— 发布后 1~2 天冲高再衰减、
 *       集数越靠后完播越低、付费随播放线性走。平滑的等比增长是最容易被当成假数据的样子。</li>
 * </ol>
 *
 * <h3>payloadJson 契约</h3>
 * <pre>
 * {
 *   "snapshots": [ {platform, statDate, episodeNo, views, completionRate,
 *                   likes, comments, shares, follows, revenueCents} ],
 *   "dropoffs":  [ {episodeNo, sceneNo, sceneHeading, reached, dropped,
 *                   dropRate, avgWatchMs} ],
 *   "windowDays": 14, "from": "...", "to": "...", "platforms": ["douyin", ...]
 * }
 * </pre>
 * 宿主的 {@code AnalyticsSyncService} 按这个契约落库；两边字段名写错会静默丢数据，
 * 所以常量集中放在这里，宿主侧同样以字面量对齐并有门禁断言覆盖。
 */
@Extension
public class MockAnalyticsProvider implements AnalyticsProvider {

    /** 快照数组的键名（宿主按同名字面量解析）。 */
    public static final String KEY_SNAPSHOTS = "snapshots";
    /** 逐场流失数组的键名。 */
    public static final String KEY_DROPOFFS = "dropoffs";

    private static final String[] FALLBACK_PLATFORMS = {"douyin", "kuaishou", "wechat_channels"};

    @Override
    public String providerId() {
        return "mock-analytics";
    }

    @Override
    public int order() {
        // 真实埋点源（约定 100）优先；mock 只在没有真源时兜底
        return 800;
    }

    @Override
    public StageResult fetchMetrics(StageRequest request, PluginContext ctx) {
        String projectId = request.projectId();
        LocalDate to = LocalDate.now();
        int days = clamp(intConfig(ctx, "drama.mock.analytics.days", 14), 1, 180);
        LocalDate from = to.minusDays(days - 1L);

        List<String> platforms = splitPlatforms(
                ctx.config("drama.mock.analytics.platforms", null, String.join(",", FALLBACK_PLATFORMS)));

        // 集号：宿主按项目真实集数下发；空则退化成 1 集，绝不擅自扩集
        List<Integer> episodes = (request.episodeNos() == null || request.episodeNos().isEmpty())
                ? List.of(1) : List.copyOf(request.episodeNos());
        int scenesPerEpisode = request.spec() == null ? 3 : request.spec().scenesPerEpisode();

        // ★ 确定性：种子只由 projectId 决定 ⇒ 同一部剧每次同步产出完全相同的数字
        Random rnd = new Random(0x5DEECE66DL ^ (projectId == null ? 0 : projectId.hashCode()));

        // 每部剧一个"体质"：有的爆、有的平，但同一部剧永远同一个体质
        long baseViewsPerDay = 3_000L + rnd.nextInt(27_000);

        List<Map<String, Object>> snapshots = new ArrayList<>();
        Map<Integer, Long> episodeTotalViews = new LinkedHashMap<>();

        for (int ep : episodes) {
            // 集数衰减：第 1 集最旺，之后按每集约 28% 递减
            double episodeFactor = 1.0 / (1.0 + 0.28 * (ep - 1));
            episodeTotalViews.put(ep, 0L);

            for (String platform : platforms) {
                double platformFactor = platformFactor(platform);
                for (int d = 0; d < days; d++) {
                    LocalDate date = from.plusDays(d);
                    // 发布后第 1~2 天爆发，其后约 5 天"半衰"
                    double dayCurve = Math.exp(-Math.max(0, d - 1) / 5.0);
                    double jitter = 0.85 + rnd.nextDouble() * 0.30;

                    long views = Math.max(1, Math.round(
                            baseViewsPerDay * episodeFactor * platformFactor * dayCurve * jitter));

                    // 完播率：短剧真实区间偏窄，且越靠后的集越留不住人
                    double completion = clampDouble(
                            (0.22 + rnd.nextDouble() * 0.24) * (1.0 - 0.045 * (ep - 1)), 0.06, 0.78);

                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("platform", platform);
                    row.put("statDate", date.toString());
                    row.put("episodeNo", ep);
                    row.put("views", views);
                    row.put("completionRate", round4(completion));
                    row.put("likes", Math.round(views * (0.030 + rnd.nextDouble() * 0.030)));
                    row.put("comments", Math.round(views * (0.004 + rnd.nextDouble() * 0.008)));
                    row.put("shares", Math.round(views * (0.006 + rnd.nextDouble() * 0.014)));
                    row.put("follows", Math.round(views * (0.003 + rnd.nextDouble() * 0.007)));
                    // 付费：约 0.5~1.5 分/播放（短剧 IAP 的真实量级）
                    row.put("revenueCents", Math.round(views * (0.5 + rnd.nextDouble() * 1.0)));
                    snapshots.add(row);

                    episodeTotalViews.merge(ep, views, Long::sum);
                }
            }
        }

        List<Map<String, Object>> dropoffs = buildDropoffs(episodes, scenesPerEpisode,
                episodeTotalViews, rnd);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(KEY_SNAPSHOTS, snapshots);
        payload.put(KEY_DROPOFFS, dropoffs);
        payload.put("platforms", platforms);
        payload.put("windowDays", days);
        payload.put("from", from.toString());
        payload.put("to", to.toString());

        String summary = "模拟指标：" + days + " 天 × " + platforms.size() + " 平台 × "
                + episodes.size() + " 集 = " + snapshots.size() + " 条快照，逐场流失 "
                + dropoffs.size() + " 条";

        // estimated=true 是刻意的：这些数字是**模拟**，不是量出来的，
        // 下游/界面据此可以有据可依地打"估算"标。
        return new StageResult(providerId(), summary, Json.write(payload), List.of(), true);
    }

    /**
     * 逐场流失：把该集总播放当作第 1 场的"到达"，逐场扣掉跳出数。
     *
     * <p>结局那场给一个更高的跳出率 —— 短剧的钱主要花在"让人看到最后"，
     * 一条平缓的流失曲线反而是最不真实的形状。
     */
    private List<Map<String, Object>> buildDropoffs(List<Integer> episodes, int scenesPerEpisode,
                                                    Map<Integer, Long> episodeTotalViews, Random rnd) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int ep : episodes) {
            long reached = episodeTotalViews.getOrDefault(ep, 0L);
            for (int s = 1; s <= scenesPerEpisode; s++) {
                boolean last = s == scenesPerEpisode;
                double dropRate = clampDouble(0.08 + rnd.nextDouble() * 0.18, 0.01, 0.75);
                if (last) {
                    dropRate = clampDouble(dropRate * 1.6, 0.01, 0.75);
                }
                long dropped = Math.round(reached * dropRate);

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("episodeNo", ep);
                row.put("sceneNo", s);
                row.put("sceneHeading", "第 " + ep + " 集 · 第 " + s + " 场");
                row.put("reached", reached);
                row.put("dropped", dropped);
                row.put("dropRate", round4(dropRate));
                row.put("avgWatchMs", 2_500 + rnd.nextInt(4_000));
                out.add(row);

                reached = Math.max(0, reached - dropped);
            }
        }
        return out;
    }

    /** 平台体量：抖音最大，快手次之，视频号最小。未登记的平台给一个中庸值。 */
    private double platformFactor(String platform) {
        if (platform == null) {
            return 0.5;
        }
        return switch (platform.toLowerCase()) {
            case "douyin" -> 1.0;
            case "kuaishou" -> 0.62;
            case "wechat_channels" -> 0.41;
            case "tiktok" -> 0.33;
            default -> 0.5;
        };
    }

    private List<String> splitPlatforms(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return List.of(FALLBACK_PLATFORMS);
        }
        for (String s : raw.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out.isEmpty() ? List.of(FALLBACK_PLATFORMS) : out;
    }

    private int intConfig(PluginContext ctx, String key, int fallback) {
        String raw = ctx == null ? null : ctx.config(key, null, null);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private double clampDouble(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
