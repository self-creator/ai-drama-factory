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
 * <p>两个刻意的设计（README 里点名的）：
 *
 * <ol>
 *   <li><b>只考虑"真的可用"的平台</b>（白名单 {@code drama.model.available-providers}）。
 *       插件只要放进 plugins/ 就会注册，但没配 key 的平台一调用就 401
 *       ——让算法把它选出来比"没得选"更糟。</li>
 *   <li><b>每一项都带人话理由</b>。用户看到"选了 X"时，必须有能力回答"为什么是它"。</li>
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
        List<ModelPrice> candidates = catalog.selectableFor(capability).stream()
                .filter(p -> allowedProviders == null || allowedProviders.isEmpty()
                        || allowedProviders.contains(p.providerId()))
                .toList();

        if (candidates.isEmpty()) {
            return new Selection(capability, strategy, null,
                    "该能力在允许的平台（" + allowedProviders + "）里没有可直连的候选，保持当前路由不变");
        }

        ModelPrice winner = switch (strategy) {
            case COST_FIRST -> candidates.stream()
                    // 免费置顶 → 单价升序 → 同价比时延（costRankKey 已实现前两档）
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

        return new Selection(capability, strategy, winner, reason(winner, strategy, candidates));
    }

    /**
     * 质量档位（越小越好）。用"体量档 + 是否免费"近似：
     * 免费小模型质量档最低，旗舰模型最高。这是一个**刻意粗糙但诚实**的近似——
     * 我们手上没有真实的盲测分数，编一个精确分数才是骗人。
     */
    private double qualityRankKey(ModelPrice p) {
        if (p.free()) {
            return 100.0;
        }
        String m = p.modelId().toLowerCase();
        if (m.contains("pro") || m.contains("o3") || m.contains("pro") || m.contains("235b")) {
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

    /** 均衡：成本与归一化时延各占一半。 */
    private double balancedKey(ModelPrice p) {
        double cost = p.costRankKey();
        double costPart = cost < 0 ? 0 : Math.min(cost, 10.0) / 10.0;
        double latPart = Math.min(p.latencyKey() == Integer.MAX_VALUE ? 60 : p.latencyKey(), 600) / 600.0;
        return costPart * 0.5 + latPart * 0.5;
    }

    private String reason(ModelPrice w, ModelStrategy strategy, List<ModelPrice> candidates) {
        return switch (strategy) {
            case COST_FIRST -> w.free()
                    ? "免费档，本策略下无条件置顶（不产生任何费用）"
                    : "候选里折算单价最低（≈" + String.format("%.4f", w.estCostYuanPerCall()) + " 元/次）";
            case TIME_FIRST -> "候选里预估时延最低（约 " + w.latencyKey() + " 秒/次）"
                    + (w.free() ? "，且为免费档" : "");
            case QUALITY_FIRST -> "候选里质量档位最高（" + w.modelName() + "）"
                    + (w.free() ? "（免费档，质量优先下不无条件置顶）" : "");
            case BALANCED -> "成本与时延加权后最优（成本 "
                    + (w.free() ? "免费" : String.format("%.4f", w.estCostYuanPerCall()) + " 元/次")
                    + "，时延约 " + w.latencyKey() + " 秒）";
        };
    }

    /**
     * 生成整份方案（不落地，先看再决定）。
     *
     * @param capabilities 要选型的能力简名列表
     */
    public Map<String, Object> plan(List<String> capabilities, ModelStrategy strategy,
                                    List<String> allowedProviders) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (String cap : capabilities) {
            Selection s = select(cap, strategy, allowedProviders);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("capability", cap);
            item.put("capabilityName", displayNameOf(cap));
            if (s.winner() == null) {
                item.put("providerId", null);
                item.put("modelId", null);
                item.put("modelName", null);
                item.put("reason", s.reason());
                item.put("estimatedCostYuan", null);
            } else {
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
                item.put("reason", s.reason());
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

    /** 一次选型的结果。 */
    public record Selection(String capability, ModelStrategy strategy, ModelPrice winner, String reason) {
    }
}
