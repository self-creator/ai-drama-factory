package com.drama.server.plugin;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProgressReporter;
import com.drama.plugin.api.StageKey;
import com.drama.server.kernel.CapabilityCatalog;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.progress.StageProgressService;
import io.cordis4j.core.Disposable;
import jakarta.annotation.PreDestroy;
import org.pf4j.DefaultPluginManager;
import org.pf4j.Extension;
import org.pf4j.PluginManager;
import org.pf4j.PluginWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PF4J 插件容器。
 *
 * <p>这个类的全部价值集中在一条纪律上：**绝不手写"能力 → provider"映射**。
 * 曾经这里维护过一份 {@code silflowCapabilities} 硬编码清单（8→10 项），必须与插件实际登记的
 * 能力逐项对齐——漏一项不报错，那一项只会悄悄回落 mock：产物变假、接口全绿、日志看不出来
 * （复盘 §2.1，本项目最贵的一类事故）。
 *
 * <p>现在的做法：插件实现哪个 SPI 接口，就登记哪个能力；"谁生效"由 {@link DramaKernel}
 * 从实际注册结果推导；启动时把"仍在用 mock 的能力"打成 **WARN**——这是这类事故唯一有效的防线。
 */
@Component
public class PluginRegistry {

    private static final Logger log = LoggerFactory.getLogger(PluginRegistry.class);

    private final DramaKernel kernel;
    private final CapabilityCatalog catalog;
    private final StageProgressService progressService;

    @Value("${drama.plugins-dir:./plugins}")
    private String pluginsDir;

    /**
     * 是否装载 mock 插件（2026-10-11 新增；默认档 false，demo 档 true）。
     *
     * <p>动机：默认档跑完 11 道工序得到的是 **180 字节无音轨的假成片**、伪造 permalink 的
     * 假发布、Random 造的假指标——它比"跑不出来"更贵，因为看不见的假成功会掩盖真问题
     * （生产库 18 条 drama_project 全部 FAILED 且全部停在 COMPOSE，就是这个机制的代价）。
     * 关掉之后缺 provider 就是**显式失败**，符合「显式失败优于静默降级」。
     */
    @Value("${drama.plugins.allow-mock:false}")
    private boolean allowMock;

    @Value("${drama.model.provider:mock}")
    private String startupProvider;

    @Value("${drama.model.available-providers:mock}")
    private String availableProvidersRaw;

    /** 本档位"真的可用"的平台白名单（与 ModelRouter 同一份配置，语义一致）。 */
    private List<String> availableProviderIds() {
        if (availableProvidersRaw == null || availableProvidersRaw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String s : availableProvidersRaw.split(",")) {
            if (!s.isBlank()) {
                out.add(s.trim());
            }
        }
        if (startupProvider != null && !startupProvider.isBlank()
                && out.stream().noneMatch(p -> p.equalsIgnoreCase(startupProvider))) {
            out.add(startupProvider);
        }
        return out;
    }

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    /** 插件 id → 该插件登记的句柄（卸载时逐个撤销）。 */
    private final Map<String, List<Disposable>> pluginHandles = new ConcurrentHashMap<>();

    /** 本次装载登记的能力（用于打"插件 X 装载完成，登记能力 [...]"日志）。 */
    private final Map<String, List<String>> pluginRegistrations = new ConcurrentHashMap<>();

    private PluginManager pluginManager;

    public PluginRegistry(DramaKernel kernel, CapabilityCatalog catalog, StageProgressService progressService) {
        this.kernel = kernel;
        this.catalog = catalog;
        this.progressService = progressService;
    }

    // ------------------------------------------------------------------ 装载

    /**
     * 装载 plugin 目录下的全部插件。
     *
     * <p><b>{@code @Order(20)} 不是装饰</b>：原先这里没有 order，Spring 便按默认的
     * {@code LOWEST_PRECEDENCE} 把它排到最后——而任何"依赖插件"的启动动作
     * （如 {@code DemoDataBackfill} 的指标回传）就会**先于插件装载**执行，
     * 表现为"插件明明在 plugins/ 里，却报未加载任何 provider"。
     * 这类顺序 bug 完全不报错，只是结果为空，最难查。
     *
     * <p>启动顺序因此被钉死为：{@code DataSeeder(10) → OrphanRunRecovery(15)
     * → PluginRegistry(20) → 依赖插件的东西(30+)}。
     */
    @EventListener(ApplicationReadyEvent.class)
    @org.springframework.core.annotation.Order(20)
    public synchronized void loadPlugins() {
        Path dir = Paths.get(pluginsDir).toAbsolutePath().normalize();
        if (!Files.isDirectory(dir)) {
            log.warn("[plugin] 插件目录不存在：{}（工作目录下没有 ./plugins，请在 drama-server/ 下启动）", dir);
            return;
        }

        this.pluginManager = new DefaultPluginManager(dir);
        pluginManager.loadPlugins();

        // ★ 白名单必须在**任何插件登记之前**交给内核：内核用它算 baseline，
        //   而 baseline 是在 register() 里逐次重算的。plugins/ 是全量装载的，
        //   不设白名单，WorkBuddy 档下未被它实现的能力会被静默路由到 silflow（本档没配 key）。
        kernel.markAvailableProviders(availableProviderIds());
        kernel.markStartupProvider(startupProvider);

        int skippedMock = 0;
        for (PluginWrapper wrapper : pluginManager.getPlugins()) {
            if (!allowMock && isMockPlugin(wrapper.getPluginId())) {
                // 不 start ⇒ 不登记任何 Extension ⇒ 该能力本档"没有 provider"，
                // 调用时显式失败，而不是静默拿到假数据
                log.info("[plugin] 跳过 mock 插件 {}（drama.plugins.allow-mock=false，"
                        + "默认档不允许假产出；demo 档会重新打开）", wrapper.getPluginId());
                skippedMock++;
                continue;
            }
            startPlugin(wrapper);
        }
        if (skippedMock > 0) {
            log.warn("[plugin] 本档未装载 {} 个 mock 插件 ⇒ 只有真实 provider 的能力可用；"
                    + "未接真实 provider 的工序会**显式失败**而不是出假件", skippedMock);
        }

        // ★ 必须在**插件全部装载之后**才切模型层：switchModelLayer 是靠
        //   kernel.providerIds(capability) 判断"该 provider 有没有登记这个能力"的，
        //   而登记发生在 startPlugin 里。此前它被放在 startPlugin 循环之前，
        //   注册表还是空的 ⇒ routed 恒为 0，整段路由逻辑实际是 no-op，
        //   那句"N 项能力路由生效"永远不会打印（--drama.model.provider=X 形同虚设）。
        switchModelLayer(startupProvider);

        // 先装载的插件让工序激活；这里再统一收口一次状态
        reportLoadSummary();
    }

    /**
     * `--drama.model.provider=silflow` 的落地动作：把启动 provider 对应插件的 order 调到最前。
     *
     * <p>注意这是 Spring {@code @Value} 读的通道。插件侧读不到 Spring Environment，
     * 它只能用 System property / 环境变量——两套通道混用会静默失效（复盘 §2.2）。
     */
    private void switchModelLayer(String provider) {
        if (provider == null || provider.isBlank()) {
            return;
        }
        if (isRealProvider(provider)) {
            int routed = 0;
            for (Capability c : Capability.values()) {
                if (kernel.providerIds(c).stream().anyMatch(pid -> pid.equalsIgnoreCase(provider))) {
                    kernel.override(c, provider);
                    // 基线也对齐：否则 reset() 会退回 mock 而不是退回启动 provider
                    kernel.alignBaseline(c, provider);
                    routed++;
                }
            }
            if (routed > 0) {
                log.info("[plugin] 模型层已切换真实 provider={}，{} 项能力路由生效", provider, routed);
            } else {
                log.warn("[plugin] 启动 provider={} 未登记任何能力（插件没放进 plugins/？），"
                        + "全部能力仍按各自基线路由", provider);
            }
        }
    }

    /**
     * mock 插件判定：PF4J 插件 id 形如 {@code drama.mock-media} / {@code drama.mock-script}
     * （注意**不是**以 "mock" 开头，是 {@code drama.mock-*}），所以只能按"包含 mock"判。
     */
    private boolean isMockPlugin(String pluginId) {
        return pluginId != null && pluginId.toLowerCase().contains("mock");
    }

    private boolean isRealProvider(String provider) {
        String p = provider.toLowerCase();
        return !p.contains("mock");
    }

    private void startPlugin(PluginWrapper wrapper) {
        String pluginId = wrapper.getPluginId();
        try {
            pluginManager.startPlugin(pluginId);
        } catch (RuntimeException e) {
            // 单个插件起不来不该拖垮宿主：记录并继续，缺的能力会由 coverage 明确披露
            log.error("[plugin] 插件 {} 启动失败：{}", pluginId, e.getMessage());
            return;
        }

        List<Disposable> handles = new ArrayList<>();
        List<String> registered = new ArrayList<>();
        PluginContext ctx = new PluginRuntimeContext(pluginId, Paths.get(dataDir), progressService);

        for (Capability capability : Capability.values()) {
            List<?> extensions;
            try {
                extensions = pluginManager.getExtensions(capability.spiType(), pluginId);
            } catch (RuntimeException e) {
                continue;
            }
            for (Object ext : extensions) {
                if (!isExtension(ext)) {
                    continue;
                }
                String providerId = providerIdOf(ext, capability);
                Disposable h = kernel.register(capability, providerId, ext);
                handles.add(h);
                registered.add(capability.simpleName() + ":" + providerId);
            }
        }

        if (registered.isEmpty()) {
            log.warn("[plugin] 插件 {} 未登记任何能力（检查 @Extension 注解与 plugin.properties）", pluginId);
        } else {
            pluginHandles.put(pluginId, handles);
            pluginRegistrations.put(pluginId, registered);
            log.info("[kernel] 插件 {} 装载完成，登记能力 [{}]", pluginId, String.join(", ", registered));
        }
    }

    /** 必须带 @Extension 才算插件能力——PF4J 的契约，防止插件把普通内部类暴露成能力。 */
    private boolean isExtension(Object ext) {
        Class<?> c = ext.getClass();
        while (c != null) {
            if (c.isAnnotationPresent(Extension.class)) {
                return true;
            }
            c = c.getSuperclass();
        }
        return false;
    }

    private String providerIdOf(Object ext, Capability capability) {
        try {
            Object v = ext.getClass().getMethod("providerId").invoke(ext);
            if (v instanceof String s && !s.isBlank()) {
                return s;
            }
        } catch (ReflectiveOperationException ignored) {
            // 用类名兜底
        }
        return ext.getClass().getSimpleName();
    }

    private void reportLoadSummary() {
        if (pluginManager == null) {
            return;
        }
        int pluginCount = pluginHandles.size();
        int capabilityCount = kernel.registrations().values().stream().mapToInt(List::size).sum();
        int activeUnits = kernel.activeUnits().size();
        log.info("[plugin] 已加载 {} 个插件，内核登记能力 {} 项，需求单元 ACTIVE {} 个",
                pluginCount, capabilityCount, activeUnits);

        warnMockCoverage();
    }

    /**
     * ★ 把"仍在用 mock 的能力"打成 WARN。
     *
     * <p>这条日志是"硬编码路由清单漏项"这类事故**唯一**有效的防线：
     * 那种事故的产物是"假数据 + 全绿接口 + 干净日志"，只有主动披露才能被发现。
     */
    private void warnMockCoverage() {
        Map<Capability, String> mock = kernel.mockCapabilities();
        if (mock.isEmpty()) {
            log.info("[plugin] 覆盖度自检：全部 {} 项能力均已由非 mock provider 提供", catalog.capabilityCount());
            return;
        }
        for (Map.Entry<Capability, String> e : mock.entrySet()) {
            log.warn("[plugin] 覆盖度告警：能力 {}（{}）仍由 {} 提供 —— 该环节产物是模拟数据",
                    e.getKey().simpleName(), e.getKey().displayName(), e.getValue());
        }
    }

    // ------------------------------------------------------------------ 热重载

    /**
     * 热重载（丢入新 jar 后调用，无需重启）。
     *
     * <p>顺序很关键：先撤销全部旧登记（依赖方 drain），再重新扫描——否则新旧 provider
     * 会同时存在，order 相同的情况下"生效者"变得不确定。
     */
    public synchronized Map<String, Object> reload() {
        Map<String, Object> before = snapshot();

        pluginHandles.values().forEach(list -> list.forEach(d -> {
            try {
                d.dispose();
            } catch (RuntimeException ignored) {
                // 撤销失败不阻断重载
            }
        }));
        pluginHandles.clear();
        pluginRegistrations.clear();

        if (pluginManager == null) {
            Path dir = Paths.get(pluginsDir).toAbsolutePath().normalize();
            pluginManager = new DefaultPluginManager(dir);
        }
        pluginManager.loadPlugins();
        for (PluginWrapper wrapper : pluginManager.getPlugins()) {
            startPlugin(wrapper);
        }
        reportLoadSummary();

        Map<String, Object> after = snapshot();
        log.info("[plugin] 热重载完成：{} → {} 个插件", before.get("plugins"), after.get("plugins"));
        return after;
    }

    // ------------------------------------------------------------------ 快照

    /** `/api/plugins` 的返回体：已加载插件与能力清单。 */
    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();

        List<Map<String, Object>> plugins = new ArrayList<>();
        pluginRegistrations.forEach((id, caps) -> {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("pluginId", id);
            p.put("capabilities", caps);
            p.put("version", versionOf(id));
            plugins.add(p);
        });
        out.put("plugins", plugins);
        out.put("pluginCount", plugins.size());

        // 能力 → 全部 provider（含未生效），带 active 标注
        Map<String, Object> capabilities = new LinkedHashMap<>();
        for (Capability c : Capability.values()) {
            List<String> providers = kernel.providerIds(c);
            if (providers.isEmpty()) {
                continue;
            }
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("providers", providers);
            info.put("active", kernel.activeProviderId(c).orElse(null));
            info.put("mock", kernel.activeProviderId(c).map(DramaKernel::isMock).orElse(false));
            capabilities.put(c.simpleName(), info);
        }
        out.put("capabilities", capabilities);
        out.put("capabilityCount", capabilities.size());

        Map<String, Object> units = new LinkedHashMap<>();
        for (StageKey s : StageKey.values()) {
            units.put(s.name(), kernel.isStageActive(s) ? "ACTIVE" : "DRAINED");
        }
        out.put("stages", units);
        out.put("activeUnits", kernel.activeUnits().size());

        // "为啥还有 mock 数据"的答案
        Map<String, String> mock = new LinkedHashMap<>();
        kernel.mockCapabilities().forEach((c, pid) -> mock.put(c.simpleName(), pid));
        out.put("mockCapabilities", mock);

        out.put("startupProvider", startupProvider);
        return out;
    }

    private String versionOf(String pluginId) {
        if (pluginManager == null) {
            return null;
        }
        PluginWrapper w = pluginManager.getPlugin(pluginId);
        return w == null ? null : w.getDescriptor().getVersion();
    }

    /** 按能力分组，返回 providerId → 是否 mock。 */
    public Map<Capability, List<String>> registrations() {
        return kernel.registrations();
    }

    public List<String> providerIdsOf(Capability capability) {
        return kernel.providerIds(capability);
    }

    public String startupProvider() {
        return startupProvider;
    }

    @PreDestroy
    public synchronized void stopPlugins() {
        if (pluginManager == null) {
            return;
        }
        for (PluginWrapper w : pluginManager.getPlugins()) {
            try {
                pluginManager.stopPlugin(w.getPluginId());
            } catch (RuntimeException ignored) {
                // 关闭期异常不掩盖主流程
            }
        }
        log.info("[plugin] 插件已全部停止");
    }

    /**
     * 交给插件的运行时上下文实现。
     *
     * <p>配置读取顺序刻意固定为 System property → 环境变量 → 默认值：
     * 插件在 PF4J 独立 classloader 里拿不到 Spring Environment，只能走这两条路，
     * 而 Spring Boot 的 {@code --key=value} **不会**变成 System property（复盘 §2.2）。
     */
    private record PluginRuntimeContext(
            String pluginId,
            Path baseDir,
            StageProgressService progressService
    ) implements PluginContext {

        @Override
        public String config(String property, String envVar, String defaultValue) {
            String v = System.getProperty(property);
            if (v != null && !v.isBlank()) {
                return v;
            }
            if (envVar != null) {
                v = System.getenv(envVar);
                if (v != null && !v.isBlank()) {
                    return v;
                }
            }
            return defaultValue;
        }

        @Override
        public Path mediaDir() {
            return baseDir.resolve("media").toAbsolutePath();
        }

        @Override
        public Path workDir() {
            return baseDir.resolve("work").toAbsolutePath();
        }

        @Override
        public ProgressReporter progress() {
            return (stage, message, queuePos, waitedMs) ->
                    progressService.report(pluginId, stage, message, queuePos, waitedMs);
        }
    }
}
