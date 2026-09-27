package com.drama.server.model;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.ProbeResult;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.pipeline.HostPluginContext;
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

    /**
     * 媒体根目录。自检时要用它构造 {@link HostPluginContext} ——
     * provider 读配置只走 ctx 这一条通道，不给它 ctx 就等于自检时看不见配置
     * （ffmpeg 路径、API key 全都读不到，自检会假失败）。
     */
    @Value("${drama.data-dir:./data}")
    private String dataDir;

    /** 最近一次生效的策略与时间。 */
    private volatile ModelStrategy lastStrategy = ModelStrategy.BALANCED;
    private volatile java.time.Instant lastAppliedAt;

    /**
     * 时延闸门默认值（秒/次），来自 {@code drama.model.auto-max-latency-sec}。
     * {@code <=0} = 不设闸门。
     *
     * <p>★ **刻意默认不开。** 现有一号最慢的条目是硅基流动图生视频（1800 秒 = 30 分钟），
     * 它是正式产线的正常成员，一刀切的默认闸门会把它也挡掉 —— 那不是修缺陷，是制造新缺陷。
     * 需要"只在 N 秒内选"时，用接口上的 {@code maxLatencySec} 参数（可先 plan 看结果），
     * 或把这条配置打开。
     */
    @Value("${drama.model.auto-max-latency-sec:0}")
    private int autoMaxLatencySec;

    /** 生效的时延闸门：显式传参优先，其次配置默认。 */
    private int gate(int requested) {
        return requested > 0 ? requested : autoMaxLatencySec;
    }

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
        return plan(strategy, capabilities, 0);
    }

    /** 生成方案（不落地；{@code maxLatencySec>0} 时只看"在 N 秒内选"会得到什么）。 */
    public Map<String, Object> plan(ModelStrategy strategy, List<String> capabilities, int maxLatencySec) {
        List<String> caps = (capabilities == null || capabilities.isEmpty())
                ? DEFAULT_CAPABILITIES : capabilities;
        return selector.plan(caps, strategy, allowedProviders(), gate(maxLatencySec));
    }

    /**
     * 落地：逐能力改内核路由，立即生效。
     *
     * @return 实际改动项 + **没改动的原因**（跳过的项不再只留一条 warning）
     */
    public Map<String, Object> apply(ModelStrategy strategy, List<String> capabilities) {
        return apply(strategy, capabilities, 0);
    }

    public Map<String, Object> apply(ModelStrategy strategy, List<String> capabilities, int maxLatencySec) {
        List<String> caps = (capabilities == null || capabilities.isEmpty())
                ? DEFAULT_CAPABILITIES : capabilities;
        int g = gate(maxLatencySec);

        List<Map<String, Object>> applied = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        List<Map<String, Object>> noCandidate = new ArrayList<>();

        for (String capName : caps) {
            Capability cap = capabilityOf(capName);
            if (cap == null) {
                continue;
            }
            // 只在该能力确实注册了这个 provider 时才改；否则改了一个不存在的 provider
            // 只会让内核在取用时"按 order 兜底"，等于没改却记了一笔
            ModelSelector.Selection sel = selector.select(capName, strategy, allowedProviders(), g);
            if (sel.winner() == null) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("capability", capName);
                m.put("capabilityName", cap.displayName());
                m.put("reason", sel.reason());
                noCandidate.add(m);
                continue;
            }
            String pid = sel.winner().providerId();
            if (!kernel.providerIds(cap).contains(pid)) {
                // ★ 不能只打一条日志就算完。这是"方案上写了 A、实际什么都没发生"的现场：
                // 以前的写法把它降级成一行 warning，于是用户看到的 applied 列表里没有它、
                // 也没有任何地方说它为什么不在——能力静默停在原 provider。
                log.warn("[model] 能力 {} 的候选 provider={} 未注册（插件未装载？），跳过该项",
                        capName, pid);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("capability", capName);
                m.put("capabilityName", cap.displayName());
                m.put("plannedProviderId", pid);
                m.put("modelName", sel.winner().modelName());
                m.put("registeredProviders", kernel.providerIds(cap));
                m.put("reason", "选中的 provider 未在本进程注册（插件未装载？），"
                        + "该项**未改动**路由，能力仍走原 provider");
                skipped.add(m);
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
        log.info("[model] 已应用 {} 项路由（策略 {}），跳过 {} 项，无候选 {} 项",
                applied.size(), strategy.displayName(), skipped.size(), noCandidate.size());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("strategy", strategy.name());
        out.put("strategyName", strategy.displayName());
        out.put("applied", applied);
        out.put("appliedCount", applied.size());
        out.put("skipped", skipped);
        out.put("skippedCount", skipped.size());
        out.put("noCandidate", noCandidate);
        out.put("noCandidateCount", noCandidate.size());
        out.put("latencyGateSec", g > 0 ? g : null);
        // 同上：值缺失时需要显式布尔来区分"未设闸门"与"字段不存在"。
        out.put("latencyGateOn", g > 0);
        out.put("note", "applied = 真的改了路由的项；skipped = 选出来了但本进程没注册该 provider"
                + "（**未改动**，见每项 reason）；noCandidate = 没选出候选（如被时延闸门全挡下）");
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

    /**
     * ★ 手动指定**某个能力**走哪个 provider（不看策略，不改其它能力）。
     *
     * <p>与 {@link #apply} 的分工：apply 回答"按成本/延迟的偏好，你能给我挑一套吗"，
     * 本方法回答"我知道我要哪个，就改这一个"。调试与验收时后者才是要用的——
     * 你想单独验证某条链路，不想因为一次 apply 把另外 6 个能力一起换掉。
     *
     * <p>两条硬要求：
     * <ol>
     *   <li><b>未注册的 provider 直接拒绝</b>，不写进覆盖表。写进去只会让内核在取用时
     *       "按 order 兜底"——用户以为切到了 A，实际跑到 B，而接口全绿。</li>
     *   <li><b>切到 mock 要显式警告</b>。用户手动切 mock 往往是手滑选错，
     *       而这会把整条产线的真实产物换成模拟数据。警告放在 message 里，不吞。</li>
     * </ol>
     */
    public Map<String, Object> manualOverride(String capabilityName, String providerId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("capability", capabilityName);
        out.put("providerId", providerId);

        Capability cap = capabilityOf(capabilityName);
        if (cap == null) {
            out.put("ok", false);
            out.put("message", "未知能力: " + capabilityName + "（可用：19 个能力简名，见 /api/models/current）");
            return out;
        }
        if (providerId == null || providerId.isBlank()) {
            out.put("ok", false);
            out.put("message", "providerId 不能为空");
            return out;
        }
        List<String> providers = kernel.providerIds(cap);
        if (!providers.contains(providerId)) {
            out.put("ok", false);
            out.put("message", "能力「" + cap.displayName() + "」未注册 provider " + providerId
                    + "（已注册：" + providers + "）。未注册的实现切过去也不会生效。");
            out.put("registeredProviders", providers);
            return out;
        }

        kernel.override(cap, providerId);
        boolean mock = DramaKernel.isMock(providerId);
        out.put("ok", true);
        out.put("mock", mock);
        out.put("capabilityName", cap.displayName());
        out.put("message", "已把「" + cap.displayName() + "」切到 " + providerId
                + (mock ? " —— 注意：mock 产出的是模拟数据，不是真实模型结果" : ""));
        out.put("effectiveRoutes", current());
        out.put("mockCapabilities", mockCoverage());
        log.info("[model] 手动覆盖：{} → {}（mock={}）", capabilityName, providerId, mock);
        return out;
    }

    /**
     * 撤销**单个能力**的手动覆盖，退回它的启动态基线。
     *
     * <p>刻意与 {@link #reset} 区分：reset 是"全部不要了"，本方法是"只把这一项退回去"。
     * 只做全量重置会让用户想改一项时被迫放弃其余所有手动配置。
     *
     * <p>没有覆盖时如实返回 {@code ok=false} 并说明"无需撤销"——
     * 假装成功会让用户以为自己"已经退回去了"，而实际路由没动。
     */
    public Map<String, Object> revokeOverride(String capabilityName) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("capability", capabilityName);

        Capability cap = capabilityOf(capabilityName);
        if (cap == null) {
            out.put("ok", false);
            out.put("message", "未知能力: " + capabilityName);
            return out;
        }
        String removed = kernel.revokeOverride(cap);
        if (removed == null) {
            out.put("ok", false);
            out.put("message", "「" + cap.displayName() + "」当前没有手动覆盖，无需撤销"
                    + "（当前生效者本就来自启动态基线）");
            out.put("effectiveRoutes", current());
            return out;
        }
        out.put("ok", true);
        out.put("removed", removed);
        out.put("active", kernel.activeProviderId(cap).orElse(null));
        out.put("message", "已撤销「" + cap.displayName() + "」的手动覆盖（原为 " + removed + "），退回启动态基线");
        out.put("effectiveRoutes", current());
        out.put("mockCapabilities", mockCoverage());
        log.info("[model] 撤销覆盖：{}（原 {}）", capabilityName, removed);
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

    /**
     * ★ 单能力连通性自检：**探你指定的那个 provider**。
     *
     * <p>这里修的是两个叠在一起的缺陷，它们共同把自检变成了橡皮图章：
     *
     * <ol>
     *   <li><b>探错对象。</b> 原实现校验了入参 {@code providerId} 是否已注册，
     *       却用 {@code kernel.activeProvider(cap)} 取实例 —— 那是**当前生效者**。
     *       于是在"还没切过去"这个正常场景下（用户正是要先自检、再决定切不切），
     *       它探的是 mock，却把结论记在 silflow 头上：点一下"测试"界面全绿，
     *       真实情况一无所知。现改为按 providerId 精确取实例。</li>
     *   <li><b>从不真探。</b> 原实现反射找无参 {@code probe()}，
     *       而全仓库没有一个 provider 实现过它 ⇒ 永远走兜底分支，只回一句
     *       "仅确认已注册可解析"。现改为走 {@link Probeable} 契约。</li>
     * </ol>
     *
     * <p>返回里带 {@code evidence}，如实标明证据强度：{@code provider-probe}（真自检过）／
     * {@code registration-only}（弱结论，只确认注册可解析）／{@code mock}（定义上恒可用）／
     * {@code none}（压根没探成）。弱结论不冒充强结论，这是本项目的一贯纪律。
     */
    public Map<String, Object> probe(String providerId, String capabilityName) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("providerId", providerId);
        out.put("capability", capabilityName);

        Capability cap = capabilityOf(capabilityName);
        if (cap == null) {
            out.put("ok", false);
            out.put("message", "未知能力: " + capabilityName);
            out.put("evidence", "none");
            return out;
        }
        List<String> providers = kernel.providerIds(cap);
        if (!providers.contains(providerId)) {
            out.put("ok", false);
            out.put("message", "能力 " + capabilityName + " 未注册 provider " + providerId
                    + "（已注册：" + providers + "）");
            out.put("evidence", "none");
            return out;
        }

        // mock 不必探：它的"可用"是定义，不是事实
        if (DramaKernel.isMock(providerId)) {
            out.put("ok", true);
            out.put("mock", true);
            out.put("evidence", "mock");
            out.put("message", "mock provider 恒可用（产出的仍是模拟数据，不代表真实链路已通）");
            return out;
        }

        Object instance = kernel.providerInstance(cap, providerId).orElse(null);
        if (instance == null) {
            out.put("ok", false);
            out.put("evidence", "none");
            out.put("message", "provider " + providerId + " 未注册到能力 " + capabilityName);
            return out;
        }

        ProbeResult pr = invokeProbe(instance, providerId);
        boolean strong = instance instanceof Probeable;
        out.put("ok", pr.ok());
        out.put("mock", false);
        out.put("message", pr.message());
        if (pr.detail() != null) {
            out.put("detail", pr.detail());
        }
        out.put("evidence", strong ? "provider-probe" : "registration-only");
        out.put("probedProviderId", providerId);
        if (!strong) {
            out.put("weak", true);
        }
        return out;
    }

    /** 走 {@link Probeable} 契约；未实现者退回反射，并**如实标注为弱结论**。 */
    private ProbeResult invokeProbe(Object instance, String providerId) {
        if (instance instanceof Probeable p) {
            try {
                ProbeResult r = p.probe(new HostPluginContext(providerId, dataDir, null));
                return r == null ? ProbeResult.fail("probe() 返回 null，视为未通过") : r;
            } catch (Exception e) {
                return ProbeResult.fail("probe() 抛异常: " + e.getClass().getSimpleName()
                        + ": " + e.getMessage());
            }
        }
        try {
            Object r = instance.getClass().getMethod("probe").invoke(instance);
            return ProbeResult.ok("provider 未实现 Probeable，反射 probe() 返回：" + r);
        } catch (NoSuchMethodException e) {
            return ProbeResult.ok("provider 未实现 Probeable.probe()，仅确认已注册可解析");
        } catch (ReflectiveOperationException e) {
            return ProbeResult.fail("反射 probe() 调用失败: "
                    + (e.getCause() == null ? e.getMessage() : e.getCause().getMessage()));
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
