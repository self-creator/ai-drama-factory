package com.drama.server.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 选型器回归测试 —— 零成本：不调用任何模型、不连数据库、不需要后端进程。
 *
 * <p><b>为什么这个小模块必须有单测，而不是只靠 HTTP 门禁。</b>
 * 它出错的形态是"数值悄悄失去分辨力"和"两个字段互相矛盾"这两类：
 *
 * <ul>
 *   <li>{@code balancedKey} 里 {@code Math.min(latency, 600) / 600.0} → 10 分钟、42 分钟、
 *       8 小时得分完全相同，均衡策略对时间量级**彻底无感**；</li>
 *   <li>{@code costRankKey} 里 {@code if (free) return -1.0} → "免费"同时意味着
 *       "成本最低"和"无条件置顶"，于是 <b>"成本未知"靠一个布尔换到了"成本最低"的位置</b>，
 *       与它自己下面那条"成本未知要沉底"直接打架。</li>
 * </ul>
 *
 * <p>这两类都不会报错、不会让页面变红、不会让任何接口返回非 200——
 * 它们只会让方案看起来合理，而挑选依据是错的。所以只能靠断言钉住。
 */
class ModelSelectorTest {

    private final ModelPriceCatalog catalog = new ModelPriceCatalog();
    private final ModelSelector selector = new ModelSelector(catalog);

    /** 造一条测试价格（capability 用 VideoGenerator，方便直接走 select）。 */
    private static ModelPrice price(String providerId, Double cost, Integer latency, boolean free) {
        return new ModelPrice(providerId, providerId, "VideoGenerator",
                "test-model", "test-model",
                cost == null ? "未标价" : cost + " 元", "单测构造", cost, latency, free, true,
                "https://example.test/price");
    }

    // ------------------------------------------------------------------ 1. 时延项不得饱和

    @Test
    @DisplayName("时延评分严格单调 —— 且 600 秒以上不再塌成同一个分数")
    void latencyScoreIsStrictlyMonotonic() {
        int[] secs = {1, 10, 60, 300, 600, 900, 1800, 2549, 3600, 28800};
        double prev = -1;
        for (int s : secs) {
            double score = price("p", 1.0, s, false).latencyScore();
            assertTrue(score > prev,
                    s + " 秒的时延分必须严格大于上一档，实际 " + score + " vs " + prev);
            prev = score;
        }

        // 旧公式 Math.min(sec,600)/600 在这三档上全是 1.0 —— 饱和就是被修掉的这个
        double at600 = price("p", 1.0, 600, false).latencyScore();
        double at42min = price("p", 1.0, 2549, false).latencyScore();
        double at8h = price("p", 1.0, 28800, false).latencyScore();
        assertNotEquals(at600, at42min, "10 分钟与 42 分钟必须能分辨");
        assertNotEquals(at42min, at8h, "42 分钟与 8 小时必须能分辨");

        // 参考点：1 小时记 1.0（刻度，不是上限）
        assertEquals(1.0, price("p", 1.0, ModelPrice.LATENCY_REF_SEC, false).latencyScore(), 1e-9);
        assertTrue(at8h > 1.0, "超过 1 小时要继续增长，不能被截断");

        // 没写时延 → 按"极慢"处理，不能因为没填就显得快
        assertEquals(ModelPrice.LATENCY_UNKNOWN, price("p", 1.0, null, false).latencyScore());
    }

    @Test
    @DisplayName("均衡分能看见时延差异（旧实现里同成本的 30 分钟与 42 分钟并列）")
    void balancedKeySeesLatencyDifference() {
        double fast = selector.balancedKey(price("p", 2.0, 1800, false));
        double slow = selector.balancedKey(price("p", 2.0, 2549, false));
        assertTrue(slow > fast,
                "同成本下更慢的必须分更差；实际 fast=" + fast + " slow=" + slow
                        + "（若相等，说明时延项又饱和了）");

        // 成本相同、时延不同 → 差距必须真实存在，而不是被抹平
        double freeFast = selector.balancedKey(price("p", 0.0, 600, true));
        double freeSlow = selector.balancedKey(price("p", 0.0, 2549, true));
        assertTrue(freeSlow > freeFast,
                "免费档之间也要能按时延区分：freeFast=" + freeFast + " freeSlow=" + freeSlow);

        // 时延未知 → 不该显得比任何已知时延的条目更优
        double unknown = selector.balancedKey(price("p", 0.0, null, true));
        assertTrue(unknown > freeSlow, "时延未知必须比'已知的 42 分钟'还差（不能因为没写就占便宜）");
    }

    // ------------------------------------------------------------------ 2. 免费不得是特权

    @Test
    @DisplayName("costRankKey：免费不再无条件置顶，成本未知一律沉底")
    void freeDoesNotBuyUnconditionalPriority() {
        // 免费但成本未知（积分倍率口径不折算）→ 必须沉底，而不是拿 -1 置顶
        assertEquals(ModelPrice.COST_UNKNOWN, price("workbuddy", null, 60, true).costRankKey(),
                "free=true 但成本未知的条目必须沉底 —— 旧实现的 -1.0 是'成本未知'冒充'成本最低'");

        // 免费且成本确为 0 → 就是 0.0，靠"成本确为 0"取胜
        assertEquals(0.0, price("silflow", 0.0, 2, true).costRankKey());

        // 排序：确为 0 元 < 收费 < 未知
        double zero = price("a", 0.0, 2, true).costRankKey();
        double paid = price("b", 0.0015, 4, false).costRankKey();
        double unknown = price("c", null, 5, false).costRankKey();
        assertTrue(zero < paid, "确为 0 元应排在收费前面");
        assertTrue(paid < unknown, "收费应排在成本未知前面");
        assertEquals(ModelPrice.COST_UNKNOWN, unknown);
    }

    // ------------------------------------------------------------------ 3. 目录不变量

    @Test
    @DisplayName("目录不变量：标了 free 的条目，成本必须记成 0.0；每条都要有价格出处")
    void catalogInvariants() {
        assertFalse(catalog.all().isEmpty());
        for (ModelPrice p : catalog.all()) {
            if (p.free()) {
                assertEquals(0.0, p.estCostYuanPerCall(),
                        p.providerId() + "/" + p.modelId()
                                + " 标了 free 却没把成本记成 0.0（实际 " + p.estCostYuanPerCall()
                                + "）—— 免费档口径必须唯一，否则成本排序会自相矛盾");
            }
            assertNotNull(p.sourceUrl(), p.providerId() + "/" + p.modelId() + " 缺 sourceUrl");
            assertFalse(p.sourceUrl().isBlank());
            assertNotNull(p.capability());
            assertNotNull(p.providerId());
            // 成本为负没有意义（旧实现在 costRankKey 里用 -1 当哨兵，容易顺手写出负数）
            if (p.estCostYuanPerCall() != null) {
                assertTrue(p.estCostYuanPerCall() >= 0, "折算成本不应为负");
            }
        }
    }

    // ------------------------------------------------------------------ 4. 时延闸门

    @Test
    @DisplayName("闸门把超限候选挡在自动候选之外，并如实报出来（不是静默丢弃，也不是找个次优顶上）")
    void latencyGateExcludesAndReports() {
        // 硅基流动的两条视频都是 1800 秒；闸门开在 600 秒 → 全部超限
        ModelSelector.Selection gated = selector.select("VideoGenerator", ModelStrategy.BALANCED,
                List.of("silflow"), 600);
        assertNull(gated.winner(), "候选全被闸门挡下时应无胜者，而不是硬塞一个进来");
        assertFalse(gated.excludedByLatency().isEmpty(), "被挡下的条目必须如实列出");
        assertTrue(gated.reason().contains("闸门"), "理由里要说明是闸门挡的：" + gated.reason());
        assertTrue(gated.candidates().isEmpty(), "被挡下的不该出现在候选明细里");

        // 关掉闸门 → 恢复正常
        ModelSelector.Selection open = selector.select("VideoGenerator", ModelStrategy.BALANCED,
                List.of("silflow"), 0);
        assertNotNull(open.winner(), "不设闸门时应正常选出候选");
        assertTrue(open.excludedByLatency().isEmpty());
    }

    // ------------------------------------------------------------------ 5. 四策略与候选明细

    @Test
    @DisplayName("四种策略都能给结论，且候选评分明细可外部核对（有且只有一个胜出者）")
    void strategiesDifferAndCandidatesAreObservable() {
        List<String> allowed = List.of("silflow", "volc-ark");
        for (ModelStrategy st : ModelStrategy.values()) {
            ModelSelector.Selection s = selector.select("VideoGenerator", st, allowed);
            assertNotNull(s.winner(), st + " 应能选出候选");
            assertEquals(st, s.strategy());
            assertEquals(1, s.candidates().stream().filter(ModelSelector.Scored::won).count(),
                    st + " 必须有且只有一个胜出者");
            assertTrue(s.candidates().size() >= 2, st + " 的候选明细应含全部候选");

            for (ModelSelector.Scored c : s.candidates()) {
                assertTrue(c.latencyScore() >= 0, "时延分不应为负");
                assertTrue(c.balancedKey() >= 0, "均衡分不应为负");
                assertTrue(c.qualityRankKey() >= 0, "质量档不应为负");
                if (c.free()) {
                    assertEquals(0.0, c.costRankKey(), "免费档的成本键应是 0.0");
                }
            }
        }
    }

    @Test
    @DisplayName("时间优先策略选出的时延，不高于成本优先选出的时延")
    void timeFirstIsActuallyFaster() {
        List<String> allowed = List.of("silflow", "volc-ark");
        ModelPrice byTime = selector.select("VideoGenerator", ModelStrategy.TIME_FIRST, allowed).winner();
        ModelPrice byCost = selector.select("VideoGenerator", ModelStrategy.COST_FIRST, allowed).winner();
        assertNotNull(byTime);
        assertNotNull(byCost);
        assertTrue(byTime.latencyKey() <= byCost.latencyKey(),
                "时间优先(" + byTime.latencyKey() + "s) 不该慢于成本优先(" + byCost.latencyKey() + "s)");
        assertTrue(byCost.costRankKey() <= byTime.costRankKey(),
                "成本优先不该比时间优先更贵");
    }

    // ------------------------------------------------------------------ 6. ★ 只可手动指定（manualOnly）

    /**
     * {@code h3-local}（本机 MiniMax H3 预演档）的 providerId 在单测里也要钉住。
     *
     * <p>★ 这里守的是一个**只会在运行期发作、编译期完全静默**的坑：
     * {@code DramaKernel.isLocal} 的判据是 {@code providerId.toLowerCase().startsWith("local")}，
     * 命中即被视为"本地免密能力"而**不受白名单约束**地提升为基线路由。
     * 所以它一旦被写成 {@code local-h3}，VIDEO 工序的默认 provider 就会变成它
     * —— 一次误跑就是几十分钟的本机任务，而所有接口都是 200。
     */
    @Test
    @DisplayName("★ h3-local 的 providerId 不得以 local 开头（否则会被内核误判为免密基线）")
    void h3ProviderIdMustNotLookLikeLocalCapability() {
        String id = "h3-local";
        assertFalse(id.toLowerCase().startsWith("local"),
                "providerId 一旦以 local 开头，DramaKernel.isLocal 会把它提升为不受白名单约束的基线路由");
        assertTrue(catalog.forCapability("VideoGenerator").stream()
                        .anyMatch(p -> p.providerId().equals(id)),
                "价格目录里必须有 h3-local 的 VideoGenerator 条目");
    }

    @Test
    @DisplayName("★ manualOnly：免费且最便宜，也不许被四种策略中的任何一种自动选中")
    void manualOnlyIsNeverAutoSelected() {
        // 白名单里**故意带上它**，而且它折算成本 0 元、比硅基流动(6 元)便宜得多 ——
        // 也就是说：如果 manualOnly 没生效，COST_FIRST 一定会选它。
        List<String> allowed = List.of("silflow", "volc-ark", "h3-local");

        for (ModelStrategy st : ModelStrategy.values()) {
            ModelSelector.Selection s = selector.select("VideoGenerator", st, allowed);
            assertNotNull(s.winner(), st + " 应能选出候选（硅基流动在场）");
            assertNotEquals("h3-local", s.winner().providerId(),
                    st + " 竟自动选中 h3-local —— manualOnly 没生效；它成本 0 元、时延 2256 秒，"
                            + "任何按价格或均衡排序的策略都会把它排在前面");
            assertTrue(s.candidates().stream().noneMatch(c -> "h3-local".equals(c.providerId())),
                    st + " 的候选明细里不该出现 manualOnly 的条目");
        }

        // 但要**如实列出来**，不能静默消失（否则"为什么没考虑它"就变成谜）
        ModelSelector.Selection s = selector.select("VideoGenerator", ModelStrategy.BALANCED, allowed);
        assertEquals(List.of("h3-local"), s.manualOnly().stream().map(ModelPrice::providerId).toList(),
                "manualOnly 的条目必须在结果里单独列出");
        assertTrue(s.manualOnly().stream().allMatch(ModelPrice::manualOnly));
        // 与"被时延闸门挡下"分开列：原因不同（一个是意志，一个是资格），混在一起会误导
        assertTrue(s.excludedByLatency().isEmpty(), "没有开闸门时不该有人因时延被挡下");
    }

    @Test
    @DisplayName("★ 该能力只有 manualOnly 条目时：如实说'只可手动指定'，而不是硬塞一个进来")
    void onlyManualOnlyCandidatesExplainsItself() {
        ModelSelector.Selection s = selector.select("VideoGenerator", ModelStrategy.BALANCED,
                List.of("mock", "h3-local"));
        assertNull(s.winner(), "没有自动候选时必须无胜者，不能从目录外硬塞");
        assertTrue(s.reason().contains("只可手动指定"),
                "理由要说清是'只可手动指定'，而不是含糊的'没有可用候选'：" + s.reason());
        assertFalse(s.manualOnly().isEmpty(), "同时要把这些条目列出来");
    }

    @Test
    @DisplayName("selectable（调得动吗）与 autoSelectable（允许自动选吗）必须分开")
    void selectableAndAutoSelectableAreDifferentQuestions() {
        List<ModelPrice> selectable = catalog.selectableFor("VideoGenerator");
        List<ModelPrice> auto = catalog.autoSelectableFor("VideoGenerator");

        assertTrue(selectable.stream().anyMatch(p -> "h3-local".equals(p.providerId())),
                "h3-local 是可调用的（directCallable + 有出处），所以 selectableFor 必须看得见它");
        assertTrue(auto.stream().noneMatch(p -> "h3-local".equals(p.providerId())),
                "但它不许进自动候选");
        assertTrue(auto.size() < selectable.size(), "两个集合必须真的不同，否则这个区分是摆设");

        // isManualOnly 不看 selectable()：一个 provider 不会因为"价格出处缺失"就获得自动路由资格
        assertTrue(catalog.isManualOnly("VideoGenerator", "h3-local"));
        assertFalse(catalog.isManualOnly("VideoGenerator", "silflow"));
        assertFalse(catalog.isManualOnly("VideoGenerator", "不存在的 provider"));
    }
}
