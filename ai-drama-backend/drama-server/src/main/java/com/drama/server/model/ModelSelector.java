package com.drama.server.model;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 智能选型。
 *
 * <p>三个刻意的设计（README 里点名的）：
 *
 * <ol>
 *   <li><b>只考虑"真的可用"的平台</b>（白名单 {@code drama.model.available-providers}）。
 *       插件只要放进 plugins/ 就会注册，但没配 key 的平台一调用就 401
 *       ——让算法把它选出来比"没得选"更糟。</li>
 *   <li><b>每一项都带人话理由</b>。用户看到"选了 X"时，必须有能力回答"为什么是它"。
 *       同理，{@link Selection#candidates()} 把每个候选的评分都交出去，供外部核对。</li>
 *   <li><b>资格问题与偏好问题分开</b>（本轮补上的）。"谁进候选集合"由可直连、价格有出处、
 *       时延闸门决定；"进了集合后怎么排序"才由四种策略决定。
 *       两者混在一起，就会出现"某个条目因为免费，把 40 分钟的时延也一起买了下来"。</li>
 * </ol>
 */
@Component
public class ModelSelector {

    private final ModelPriceCatalog catalog;

    public ModelSelector(ModelPriceCatalog catalog) {
        this.catalog = catalog;
    }

    /**
     * 为一个能力挑模型。
     *
     * @param allowedProviders 白名单（来自 {@code drama.model.available-providers}）
     */
    public Selection select(String capability, ModelStrategy strategy, List<String> allowedProviders) {
        return select(capability, strategy, allowedProviders, 0);
    }

    /**
     * 为一个能力挑模型（带时延闸门）。
     *
     * <p>★ 闸门回答的是**资格**问题，不是偏好问题：
     * "成本优先 / 均衡"是**在可选集合里怎么排序**，闸门决定的是**谁进这个集合**。
     * 两件事必须分开——混在一起的后果就是"某个条目因为免费，连时延也能一起买下来"，
     * 于是"成本优先"给出的方案实际要跑 40 分钟，而界面全绿。
     *
     * @param maxLatencySec 时延闸门（秒）。{@code >0} 时，预估时延超过它的条目**不进自动候选**
     *                      （它们仍登记在目录里、仍可手动指定与自检，且会被如实列进
     *                      {@code excludedByLatency}，不是静默消失）。
     *                      {@code <=0} = 不设闸门（保持历史行为，零回归）。
     */
    public Selection select(String capability, ModelStrategy strategy, List<String> allowedProviders,
                            int maxLatencySec) {
        // ★ 用 autoSelectableFor 而非 selectableFor：manualOnly 的条目（如本机 H3 预演档）
        //   调得动、也在目录里，但不该由算法替用户决定"要不要让整条产线跑它"。
        //   它们是**意志问题**，不是**能力问题**，所以在这里被排除、并单独如实列出。
        List<ModelPrice> selectable = catalog.autoSelectableFor(capability).stream()
                .filter(p -> allowedProviders == null || allowedProviders.isEmpty()
                        || allowedProviders.contains(p.providerId()))
                .toList();

        // 只可手动指定的条目：如实列出来，别让"自动选型为什么没考虑它"变成谜。
        List<ModelPrice> manualOnly = catalog.manualOnlyFor(capability).stream()
                .filter(p -> allowedProviders == null || allowedProviders.isEmpty()
                        || allowedProviders.contains(p.providerId()))
                .toList();

        List<ModelPrice> candidates = selectable.stream()
                .filter(p -> !overLatencyGate(p, maxLatencySec))
                .toList();
        List<ModelPrice> excluded = selectable.stream()
                .filter(p -> overLatencyGate(p, maxLatencySec))
                .toList();

        if (candidates.isEmpty()) {
            String why;
            if (selectable.isEmpty() && !manualOnly.isEmpty()) {
                why = "该能力只有**只可手动指定**的条目（"
                        + manualOnly.stream().map(ModelPrice::modelName).toList()
                        + "）：它们不参与自动选型，需要时请在剧目详情页显式指定";
            } else if (selectable.isEmpty()) {
                why = "该能力在允许的平台（" + allowedProviders + "）里没有可直连的候选，保持当前路由不变";
            } else {
                why = "该能力的候选全部超过时延闸门（" + maxLatencySec + " 秒／次）："
                        + excluded.stream()
                                .map(p -> p.modelName() + "（" + p.latencyKey() + " 秒）")
                                .toList()
                        + "，保持当前路由不变。放宽闸门，或在「模型配置」里手动指定该 provider";
            }
            return new Selection(capability, strategy, null, why, List.of(), excluded, manualOnly);
        }

        ModelPrice winner = switch (strategy) {
            case COST_FIRST -> candidates.stream()
                    // 折算成本升序 → 同成本比时延（costRankKey 已含"未知沉底"）
                    .min(Comparator.comparingDouble(ModelPrice::costRankKey)
                            .thenComparingInt(ModelPrice::latencyKey))
                    .orElseThrow();
            case TIME_FIRST -> candidates.stream()
                    .min(Comparator.comparingInt(ModelPrice::latencyKey)
                            .thenComparingDouble(ModelPrice::costRankKey))
                    .orElseThrow();
            case QUALITY_FIRST -> candidates.stream()
                    // 质量档位：以"是否免费模型"和模型体量近似——贵的通常更强，
                    // 但**免费档在质量优先下不无条件置顶**（那样就是偷懒等于成本优先）
                    .min(Comparator.comparingDouble(this::qualityRankKey)
                            .thenComparingDouble(ModelPrice::costRankKey))
                    .orElseThrow();
            case BALANCED -> candidates.stream()
                    .min(Comparator.comparingDouble(this::balancedKey))
                    .orElseThrow();
        };

        List<Scored> scored = candidates.stream()
                .map(p -> new Scored(p.providerId(), p.modelId(), p.modelName(),
                        p.estCostYuanPerCall(), p.free(), p.estLatencySec(),
                        p.costRankKey(), p.latencyScore(), balancedKey(p), qualityRankKey(p),
                        p == winner))
                .toList();

        return new Selection(capability, strategy, winner,
                reason(winner, strategy, candidates), scored, excluded, manualOnly);
    }

    /** 时延闸门：没开闸门（{@code <=0}）一律放行；开了就要求时延已知且不超标。 */
    private boolean overLatencyGate(ModelPrice p, int maxLatencySec) {
        return maxLatencySec > 0 && p.latencyKey() > maxLatencySec;
    }

    /**
     * 质量档位（越小越好）。用"体量档 + 是否免费"近似：
     * 免费小模型质量档最低，旗舰模型最高。这是一个**刻意粗糙但诚实**的近似——
     * 我们手上没有真实的盲测分数，编一个精确分数才是骗人。
     *
     * <p>包内可见（而非 private）是为了让 {@code ModelSelectorTest} 直接验证公式：
     * 这两类缺陷（时延项饱和、免费特权）都不会让接口报错，只能靠断言钉住。
     */
    double qualityRankKey(ModelPrice p) {
        if (p.free()) {
            return 100.0;
        }
        String m = p.modelId().toLowerCase();
        if (m.contains("pro") || m.contains("o3") || m.contains("235b")) {
            return 0.0;
        }
        if (m.contains("v3") || m.contains("sonnet") || m.contains("gemini")) {
            return 1.0;
        }
        if (m.contains("mini") || m.contains("8b") || m.contains("schnell")) {
            return 2.0;
        }
        return 1.5;
    }

    /**
     * 均衡：成本与时延各占一半。
     *
     * <p>成本项以 {@value #BALANCE_COST_REF_YUAN} 元/次为满分参考
     * （本项目单集里最贵的图生视频一次 2~7 元，这个量级足够覆盖）。
     *
     * <p>★ 时延项改用 {@link ModelPrice#latencyScore()}，**不再饱和**。
     * 旧实现是 {@code Math.min(latencyKey, 600) / 600.0}：600 秒以上的条目一律拿 1.0，
     * 于是 10 分钟 / 42 分钟 / 8 小时在均衡策略眼里**完全等价**。
     * 换成对数评分后，这三个值分别约 0.78 / 0.96 / 1.25，机制终于"看得见量级"。
     *
     * <p>外侧的 {@code min(..., BALANCE_LATENCY_CAP)} 只为收住
     * {@link ModelPrice#LATENCY_UNKNOWN}（1e6）这种哨兵值，对任何真实取值都不构成截断。
     *
     * <p>包内可见（而非 private）同 {@link #qualityRankKey(ModelPrice)}：饱和那个缺陷
     * 正是"数值悄悄失去分辨力"，只能靠单测断言。
     */
    double balancedKey(ModelPrice p) {
        double costPart = Math.min(p.costRankKey(), BALANCE_COST_REF_YUAN) / BALANCE_COST_REF_YUAN;
        double latPart = Math.min(p.latencyScore(), BALANCE_LATENCY_CAP);
        return costPart * 0.5 + latPart * 0.5;
    }

    /** 均衡策略里"成本拉满"的参考值（元/次）。 */
    private static final double BALANCE_COST_REF_YUAN = 10.0;

    /** 均衡策略里时延分的截断值，仅用于收住"时延未知"的哨兵值；真实取值远低于它。 */
    private static final double BALANCE_LATENCY_CAP = 10.0;

    private String reason(ModelPrice w, ModelStrategy strategy, List<ModelPrice> candidates) {
        return switch (strategy) {
            case COST_FIRST -> w.free()
                    ? "免费档，折算成本 0 元（本策略只看成本；预估时延约 " + w.latencyKey()
                      + " 秒/次，请一并确认可接受）"
                    : "候选里折算单价最低（≈" + String.format("%.4f", w.estCostYuanPerCall()) + " 元/次）";
            case TIME_FIRST -> "候选里预估时延最低（约 " + w.latencyKey() + " 秒/次）"
                    + (w.free() ? "，且为免费档" : "");
            case QUALITY_FIRST -> "候选里质量档位最高（" + w.modelName() + "）"
                    + (w.free() ? "（免费档，质量优先下不无条件置顶）" : "");
            case BALANCED -> "成本与时延加权后最优（成本 "
                    + (w.free() ? "免费" : String.format("%.4f", w.estCostYuanPerCall()) + " 元/次")
                    + "，时延约 " + w.latencyKey() + " 秒；成本项满分参考 "
                    + (int) BALANCE_COST_REF_YUAN + " 元，时延项为对数评分 "
                    + String.format("%.3f", w.latencyScore()) + "）";
        };
    }

    /**
     * 生成整份方案（不落地，先看再决定）。
     *
     * @param capabilities 要选型的能力简名列表
     */
    public Map<String, Object> plan(List<String> capabilities, ModelStrategy strategy,
                                    List<String> allowedProviders) {
        return plan(capabilities, strategy, allowedProviders, 0);
    }

    /** 生成整份方案（带时延闸门；闸门语义见 {@link #select(String, ModelStrategy, List, int)}）。 */
    public Map<String, Object> plan(List<String> capabilities, ModelStrategy strategy,
                                    List<String> allowedProviders, int maxLatencySec) {
        List<Map<String, Object>> items = new ArrayList<>();
        int excludedTotal = 0;
        int manualOnlyTotal = 0;
        for (String cap : capabilities) {
            Selection s = select(cap, strategy, allowedProviders, maxLatencySec);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("capability", cap);
            item.put("capabilityName", displayNameOf(cap));
            item.put("candidates", s.candidates());
            item.put("excludedByLatency", s.excludedByLatency().stream()
                    .map(p -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("providerId", p.providerId());
                        m.put("modelId", p.modelId());
                        m.put("modelName", p.modelName());
                        m.put("estimatedLatencySec", p.latencyKey());
                        m.put("reason", "预估时延 " + p.latencyKey() + " 秒超过闸门 " + maxLatencySec
                                + " 秒，未进自动候选（仍可手动指定）");
                        return m;
                    })
                    .toList());
            excludedTotal += s.excludedByLatency().size();
            item.put("manualOnly", s.manualOnly().stream()
                    .map(p -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("providerId", p.providerId());
                        m.put("modelId", p.modelId());
                        m.put("modelName", p.modelName());
                        m.put("estimatedCostYuan", p.estCostYuanPerCall());
                        m.put("estimatedLatencySec", p.latencyKey());
                        m.put("reason", "标记为只可手动指定，不参与自动选型"
                                + "（调得动、也在目录里；需要时在剧目详情页显式指定）");
                        return m;
                    })
                    .toList());
            manualOnlyTotal += s.manualOnly().size();
            // 无候选时**不写** providerId/modelId/... 这几个键。
            // 曾经写的是 put("providerId", null) —— 在本工程全局 non_null 序列化下，
            // 值为 null 的 Map 条目会被 Jackson 丢掉（application.yml:30），
            // 于是"写了 null"和"没写"在响应里完全一样：那几行是**看起来在表达意图、
            // 实际什么都没发生的死代码**。前端对这两个分支都用 `|| '—'` 兜底，无需占位。
            item.put("reason", s.reason());
            if (s.winner() != null) {
                item.put("providerId", s.winner().providerId());
                item.put("providerName", s.winner().providerName());
                item.put("modelId", s.winner().modelId());
                item.put("modelName", s.winner().modelName());
                item.put("priceYuan", s.winner().priceYuan());
                item.put("priceNotes", s.winner().priceNotes());
                item.put("sourceUrl", s.winner().sourceUrl());
                item.put("estimatedCostYuan", s.winner().estCostYuanPerCall());
                item.put("estimatedLatencySec", s.winner().estLatencySec());
                item.put("free", s.winner().free());
            }
            items.add(item);
        }

        double total = items.stream()
                .map(i -> (Double) i.get("estimatedCostYuan"))
                .filter(java.util.Objects::nonNull)
                .mapToDouble(Double::doubleValue)
                .sum();

        // 单集成本估算 + 占比最大的那一项（README 里"视频占比 100%"这类结论）
        String dominant = null;
        double dominantCost = 0;
        for (Map<String, Object> i : items) {
            Double c = (Double) i.get("estimatedCostYuan");
            if (c != null && c > dominantCost) {
                dominantCost = c;
                dominant = (String) i.get("capabilityName");
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("strategy", strategy.name());
        out.put("strategyName", strategy.displayName());
        out.put("strategyRule", strategy.rule());
        out.put("allowedProviders", allowedProviders);
        out.put("items", items);
        out.put("itemCount", items.size());
        out.put("estimatedCostPerEpisodeYuan", Math.round(total * 10000) / 10000.0);
        out.put("dominantCapability", dominant);
        out.put("dominantShare", total > 0 ? Math.round(dominantCost / total * 100) + "%" : "0%");
        out.put("latencyGateSec", maxLatencySec > 0 ? maxLatencySec : null);
        out.put("latencyGateOn", maxLatencySec > 0);
        out.put("excludedByLatencyCount", excludedTotal);
        out.put("manualOnlyCount", manualOnlyTotal);
        out.put("manualOnlyNote", "标记为「只可手动指定」的条目：调得动、也在目录里，"
                + "但不参与自动选型。与「超过时延闸门」是两回事 —— "
                + "后者放宽闸门就能自动选，前者调多大都没用，只能手动指定。");
        out.put("latencyGateNote", maxLatencySec > 0
                ? "已开时延闸门 " + maxLatencySec + " 秒/次：超限条目未进自动候选，但仍在目录里、仍可手动指定"
                : "未设时延闸门（保持默认）。可加 maxLatencySec=… 先看'只在 N 秒内选'会得到什么方案");
        out.put("applied", false);
        return out;
    }

    private String displayNameOf(String capability) {
        for (com.drama.plugin.api.Capability c : com.drama.plugin.api.Capability.values()) {
            if (c.simpleName().equals(capability)) {
                return c.displayName();
            }
        }
        return capability;
    }

    /**
     * 一次选型的结果。
     *
     * @param candidates        进了自动候选的每个条目的**评分明细**（含未胜出者）。
     *                          让"为什么是它"可以被外部核对，而不是只能听一句结论。
     * @param excludedByLatency 被时延闸门挡在自动候选之外的条目（**不是静默丢弃**：
     *                          它们仍在目录里、仍可手动指定，这里如实列出）
     * @param manualOnly        被 {@code manualOnly} 标记挡在自动候选之外的条目。
     *                          与 {@code excludedByLatency} 分开列，因为**原因不同**：
     *                          前者是"太慢、超过你设的闸门"（可调闸门放行），
     *                          后者是"按项目纪律就不许自动选"（只能手动指定）。
     *                          两类混在一个列表里，会让人以为"调大闸门就能自动选"，
     *                          而事实是调多大都没用 —— 这正是要如实区分的原因。
     */
    public record Selection(String capability, ModelStrategy strategy, ModelPrice winner, String reason,
                            List<Scored> candidates, List<ModelPrice> excludedByLatency,
                            List<ModelPrice> manualOnly) {
    }

    /**
     * 候选的评分明细（越小越优）。
     *
     * @param costRankKey    成本键：已知成本取原值，未知取 {@link ModelPrice#COST_UNKNOWN}
     * @param latencyScore   时延分：对数归一化，约 1.0 = 1 小时，**不饱和**
     * @param balancedKey    均衡分：成本项与时延项各占一半
     * @param qualityRankKey 质量档位：以"是否免费 + 模型体量"近似
     * @param won            本策略下是否胜出
     */
    public record Scored(String providerId, String modelId, String modelName,
                         Double estCostYuanPerCall, boolean free, Integer estLatencySec,
                         double costRankKey, double latencyScore, double balancedKey,
                         double qualityRankKey, boolean won) {
    }
}
