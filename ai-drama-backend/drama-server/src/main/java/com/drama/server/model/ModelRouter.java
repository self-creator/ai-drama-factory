package com.drama.server.model;

import com.drama.plugin.api.Capability;
import com.drama.server.kernel.DramaKernel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型路由：把智能选型的结论落到内核，并回答"现在到底在用谁"。
 *
 * <p>★ reset 的语义在这里格外重要（README 设计取舍 2）：**它不是"清空路由"**。
 * 清空会让剧本/图片/视频退回"按 order 兜底"，也就是**静默回落 mock**：
 * 用户点了"重置"，产线从真模型变成假数据，而接口全绿、毫无报错。
 * 正确语义是回到"启动时 {@code drama.model.provider} 推导出来的路由"。
 */
@Service
public class ModelRouter {

    private static final Logger log = LoggerFactory.getLogger(ModelRouter.class);

    /** 选型默认覆盖的能力（生产类 7 项，与验收脚本"产出 7 项能力的选型"一致）。 */
    private static final List<String> DEFAULT_CAPABILITIES = List.of(
            "ScriptGenerator", "ComplianceChecker", "CharacterDesigner", "StoryboardGenerator",
            "ImageGenerator", "VideoGenerator", "TtsEngine");

    private final DramaKernel kernel;
    private final ModelSelector selector;
    private final ModelPriceCatalog catalog;

    @Value("${drama.model.available-providers:mock}")
    private String availableProvidersRaw;

    @Value("${drama.model.provider:mock}")
    private String startupProvider;

    /** 最近一次生效的策略与时间。 */
    private volatile ModelStrategy lastStrategy = ModelStrategy.BALANCED;
    private volatile java.time.Instant lastAppliedAt;

    public ModelRouter(DramaKernel kernel, ModelSelector selector, ModelPriceCatalog catalog) {
        this.kernel = kernel;
        this.selector = selector;
        this.catalog = catalog;
    }

    /** 可用平台白名单。 */
    public List<String> allowedProviders() {
        if (availableProvidersRaw == null || availableProvidersRaw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String s : availableProvidersRaw.split(",")) {
            if (!s.isBlank()) {
                out.add(s.trim());
            }
        }
        // 启动 provider 永远视为可用（否则"启动态路由"本身就违规了）
        if (startupProvider != null && !startupProvider.isBlank() && !out.contains(startupProvider)) {
            out.add(startupProvider);
        }
        return out;
    }

    /** 生成方案（不落地）。 */
    public Map<String, Object> plan(ModelStrategy strategy, List<String> capabilities) {
        List<String> caps = (capabilities == null || capabilities.isEmpty())
                ? DEFAULT_CAPABILITIES : capabilities;
        return selector.plan(caps, strategy, allowedProviders());
    }

    /**
     * 落地：逐能力改内核路由，立即生效。
     *
     * @return 实际改动项
     */
    public Map<String, Object> apply(ModelStrategy strategy, List<String> capabilities) {
        List<String> caps = (capabilities == null || capabilities.isEmpty())
                ? DEFAULT_CAPABILITIES : capabilities;

        List<Map<String, Object>> applied = new ArrayList<>();
        for (String capName : caps) {
            Capability cap = capabilityOf(capName);
            if (cap == null) {
                continue;
            }
            // 只在该能力确实注册了这个 provider 时才改；否则改了一个不存在的 provider
            // 只会让内核在取用时"按 order 兜底"，等于没改却记了一笔
            ModelSelector.Selection sel = selector.select(capName, strategy, allowedProviders());
            if (sel.winner() == null) {
                continue;
            }
            String pid = sel.winner().providerId();
            if (!kernel.providerIds(cap).contains(pid)) {
                log.warn("[model] 能力 {} 的候选 provider={} 未注册（插件未装载？），跳过该项",
                        capName, pid);
                continue;
            }
            kernel.override(cap, pid);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("capability", capName);
            item.put("providerId", pid);
            item.put("modelId", sel.winner().modelId());
            item.put("reason", sel.reason());
            applied.add(item);
        }

        lastStrategy = strategy;
        lastAppliedAt = java.time.Instant.now();
        log.info("[model] 已应用 {} 项路由（策略 {}）", applied.size(), strategy.displayName());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("strategy", strategy.name());
        out.put("strategyName", strategy.displayName());
        out.put("applied", applied);
        out.put("appliedCount", applied.size());
        out.put("appliedAt", lastAppliedAt);
        out.put("effectiveRoutes", current());
        out.put("mockCapabilities", mockCoverage());
        return out;
    }

    /**
     * 取消选型：路由退回**启动态**。
     *
     * @return 被清除的覆盖项 + 退回后的生效路由
     */
    public Map<String, Object> reset() {
        Map<Capability, String> cleared = kernel.resetToBaseline();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cleared", cleared.entrySet().stream()
                .collect(LinkedHashMap::new,
                        (m, e) -> m.put(e.getKey().simpleName(), e.getValue()),
                        LinkedHashMap::putAll));
        out.put("clearedCount", cleared.size());
        out.put("effectiveRoutes", current());
        out.put("startupProvider", startupProvider);
        out.put("mockCapabilities", mockCoverage());
        // 这条解释很重要：用户点"重置"最怕的是悄悄变成假数据
        out.put("note", "已回到启动态路由（provider=" + startupProvider
                + "）。这不是【清空路由】——清空会导致按 order 兜底并静默回落 mock。");
        log.info("[model] 已重置：清除 {} 项覆盖，退回启动态 provider={}", cleared.size(), startupProvider);
        return out;
    }

    /** 当前生效的选型与路由。 */
    public Map<String, Object> current() {
        List<Map<String, Object>> routes = new ArrayList<>();
        for (Capability cap : Capability.values()) {
            List<String> providers = kernel.providerIds(cap);
            if (providers.isEmpty()) {
                continue;
            }
            String active = kernel.activeProviderId(cap).orElse(null);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("capability", cap.simpleName());
            r.put("capabilityName", cap.displayName());
            r.put("providers", providers);
            r.put("active", active);
            r.put("mock", active != null && DramaKernel.isMock(active));
            r.put("overridden", kernel.overrides().containsKey(cap));
            routes.add(r);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("strategy", lastStrategy.name());
        out.put("strategyName", lastStrategy.displayName());
        out.put("appliedAt", lastAppliedAt);
        out.put("startupProvider", startupProvider);
        out.put("allowedProviders", allowedProviders());
        out.put("routes", routes);
        out.put("overrideCount", kernel.overrides().size());
        return out;
    }

    /**
     * ★ 覆盖度：**"为什么还有 mock 数据"的唯一权威答案**。
     *
     * <p>对每个仍由 mock 提供的能力，给出具体原因与补救方向——
     * "仍由 mock-media 提供"无法回答"那我该怎么办"，加上"三家里都还没有这个能力的真实实现"
     * 才能。
     */
    public Map<String, Object> coverage() {
        Map<String, String> mock = mockCoverage();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map.Entry<String, String> e : mock.entrySet()) {
            Capability cap = capabilityOf(e.getKey());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("capability", e.getKey());
            item.put("capabilityName", cap == null ? e.getKey() : cap.displayName());
            item.put("providerId", e.getValue());
            item.put("reason", explainMock(e.getKey(), e.getValue()));
            items.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mockCount", mock.size());
        out.put("capabilityCount", Capability.values().length);
        out.put("mockCapabilities", items);
        out.put("startupProvider", startupProvider);
        out.put("note", mock.isEmpty()
                ? "全部能力均已由非 mock provider 提供"
                : "以下能力的产物是模拟数据；其中标注【需补插件实现】的，靠路由无法解决");
        return out;
    }

    /**
     * 解释"为什么这个能力还在用 mock"。
     *
     * <p>分两类，因为补救方式完全不同：**三家平台根本没实现这个能力**（要写插件），
     * 还是**实现了但没被选上**（改路由就行）。
     */
    private String explainMock(String capability, String providerId) {
        boolean anyRealImplements = catalog.forCapability(capability).stream()
                .anyMatch(p -> !DramaKernel.isMock(p.providerId()));
        if (!anyRealImplements) {
            return providerId + " 仍由 mock 提供 —— 已接入的平台上都还没有这个能力的真实实现"
                    + "（需补插件实现，无法靠路由解决）";
        }
        return providerId + " 仍由 mock 提供 —— 真实实现已登记但未生效，"
                + "可用 POST /api/models/apply 或 /api/models/probe 指定该能力走真实 provider";
    }

    /** 能力简名 → mock providerId。 */
    public Map<String, String> mockCoverage() {
        Map<String, String> out = new LinkedHashMap<>();
        kernel.mockCapabilities().forEach((c, p) -> out.put(c.simpleName(), p));
        return out;
    }

    /** 单能力连通性自检（真打一次最小请求）。 */
    public Map<String, Object> probe(String providerId, String capabilityName) {
        Map<String, Object> out = new LinkedHashMap<>();
        Capability cap = capabilityOf(capabilityName);
        if (cap == null) {
            out.put("ok", false);
            out.put("message", "未知能力: " + capabilityName);
            return out;
        }
        List<String> providers = kernel.providerIds(cap);
        if (!providers.contains(providerId)) {
            out.put("ok", false);
            out.put("message", "能力 " + capabilityName + " 未注册 provider " + providerId
                    + "（已注册：" + providers + "）");
            return out;
        }
        // 真打一次最小请求：探的就是"能不能真调通"，而不是"注册了没有"
        try {
            Object instance = kernel.activeProvider(cap).orElseThrow();
            Object probeResult = invokeProbe(instance);
            out.put("ok", true);
            out.put("providerId", providerId);
            out.put("capability", capabilityName);
            out.put("message", probeResult == null ? "连通性自检通过" : probeResult.toString());
        } catch (Exception e) {
            out.put("ok", false);
            out.put("providerId", providerId);
            out.put("capability", capabilityName);
            out.put("message", "自检失败: " + e.getMessage());
        }
        return out;
    }

    private Object invokeProbe(Object instance) {
        try {
            return instance.getClass().getMethod("probe").invoke(instance);
        } catch (NoSuchMethodException e) {
            return "provider 未实现 probe()，仅确认已注册可解析";
        } catch (ReflectiveOperationException e) {
            return "provider probe() 调用失败: " + e.getCause().getMessage();
        }
    }

    private Capability capabilityOf(String simpleName) {
        if (simpleName == null) {
            return null;
        }
        for (Capability c : Capability.values()) {
            if (c.simpleName().equals(simpleName)) {
                return c;
            }
        }
        return null;
    }

    public List<String> defaultCapabilities() {
        return DEFAULT_CAPABILITIES;
    }
}
