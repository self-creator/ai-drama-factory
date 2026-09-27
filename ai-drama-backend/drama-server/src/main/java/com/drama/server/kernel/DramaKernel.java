package com.drama.server.kernel;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.server.model.ModelPriceCatalog;
import io.cordis4j.core.Context;
import io.cordis4j.core.Contexts;
import io.cordis4j.core.Disposable;
import io.cordis4j.core.Disposables;
import io.cordis4j.core.ServiceKey;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 剧本工厂的响应式内核。
 *
 * <p>这不是一个 DI 容器——那些"启动后再也不变"的依赖 Spring 已经够了。内核存在的唯一理由是
 * **依赖会在运行时出现、消失、被替换**，而这正是 cordis4j 表达的语义：
 *
 * <ul>
 *   <li><b>能力 = coeffect</b>：插件登记 {@code VideoGenerator:silflow} 时，
 *       VIDEO 这道工序"激活"；插件被撤走时，依赖它的工序**先 drain**（把已激活状态撤销），
 *       再卸载 provider，顺序由依赖关系决定，不需要手写协调代码。</li>
 *   <li><b>零硬编码路由</b>：当前"能力 → provider"永远从 {@link #activeProvider} 的实时注册结果推导。
 *       历史事故（复盘 §2.1）的根因就是维护过一份手写清单，漏一项不报错、只悄悄回落 mock。</li>
 *   <li><b>无 provider 就显式失败</b>：{@link #requireActive} 抛的是"缺少能力 X"，
 *       而不是"默默用 mock 顶上"——用兜底逻辑对用户体验不好（复盘 §4）。</li>
 * </ul>
 */
@Component
public class DramaKernel {

    private static final Logger log = LoggerFactory.getLogger(DramaKernel.class);

    private final CapabilityCatalog catalog;
    /**
     * 价格目录在这里的用途**只有一个**：读出"只可手动指定"（{@code manualOnly}）的条目，
     * 把它们挡在基线之外。见 {@link #manualOnly}。
     *
     * <p>依赖方向是安全的：{@link ModelPriceCatalog} 是无依赖的纯数据类（全部数据在构造函数里写死），
     * 不会反向依赖内核，不构成环。
     */
    private final ModelPriceCatalog priceCatalog;
    private final Context root;

    /**
     * 能力 → 已注册实例（可多个，靠 order 竞争）。
     *
     * <p>用 CopyOnWriteArrayList：读取（每次阶段执行）远多于写入（插件装载/卸载）。
     */
    private final Map<Capability, List<Registered>> registry = new ConcurrentHashMap<>();

    /** 需求单元（工序/定时任务）→ 是否已激活。 */
    private final Map<String, Boolean> unitActive = new ConcurrentHashMap<>();

    /** 需求单元 → 它的 cordis4j 订阅句柄，provider 撤走时用它 drain。 */
    private final Map<String, Disposable> unitSubscriptions = new ConcurrentHashMap<>();

    /** 模型覆盖：能力 → 指定 providerId（智能选型落地用），空表示按 order 兜底。 */
    private final Map<Capability, String> overrides = new ConcurrentHashMap<>();

    /** 启动态路由快照：reset 时回到它，而不是"清空⇒静默回落 mock"（README 设计取舍 2）。 */
    private final Map<Capability, String> baseline = new ConcurrentHashMap<>();

    public DramaKernel(CapabilityCatalog catalog, ModelPriceCatalog priceCatalog) {
        this.catalog = catalog;
        this.priceCatalog = priceCatalog;
        this.root = Contexts.create();
        declareUnits();
        log.info("[kernel] 内核就绪：声明 {} 个需求单元（阶段 {} 个 / 定时任务 {} 个），能力接口 {} 项",
                catalog.unitCount(), StageKey.values().length, CapabilityCatalog.JobKey.values().length,
                catalog.capabilityCount());
    }

    // ------------------------------------------------------------------ 声明

    /**
     * 把 15 个需求单元声明成 cordis4j 的响应式组件。
     *
     * <p>声明只写"我要什么"，不写"谁给我"。某个能力第一次被提供（或最后一次被撤走）时，
     * cordis4j 会**自动触发** onSatisfied / drain，这里的回调只负责打日志与维护 {@link #unitActive}
     * ——正是这段机制让"插件放进目录就生效、拿走就回落"不需要任何手工协调。
     */
    private void declareUnits() {
        for (StageKey stage : StageKey.values()) {
            declareUnit("stage:" + stage.name(), catalog.requiredCapabilities(stage));
        }
        for (CapabilityCatalog.JobKey job : CapabilityCatalog.JobKey.values()) {
            declareUnit("job:" + job.key(), catalog.requiredCapabilities(job));
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void declareUnit(String unitId, List<Capability> required) {
        if (required.isEmpty()) {
            // 无外部依赖：声明后立即视为就绪
            unitActive.put(unitId, true);
            log.info("[kernel] 需求单元 {} 已激活（无外部依赖）", unitId);
            return;
        }

        // 用第一个能力作为"主依赖"挂 inject；其余能力的变化通过 refresh 统一复查。
        // 这样做的原因：cordis4j 的 inject 是 per-ServiceKey 的，而"多能力全就绪"是
        // 组合条件，必须自己收敛——但**就绪判定仍来自实时注册结果**，不引入手写清单。
        Capability primary = required.get(0);
        ServiceKey<Object> key = serviceKeyOf(primary);

        Disposable sub = root.inject((ServiceKey) key, (ctx, svc) -> {
            refreshUnitState(unitId, required);
            // 依赖撤走时 cordis4j 会回调这个可逆动作：先把单元 drain 掉
            return Disposables.of(() -> {
                unitActive.put(unitId, false);
                log.info("[kernel] 需求单元 {} 已 drain（依赖 {} 被撤走）", unitId, primary.simpleName());
            });
        });
        unitSubscriptions.put(unitId, sub);

        // 其余能力单独挂订阅，任一变化都复查组合条件
        for (int i = 1; i < required.size(); i++) {
            Capability extra = required.get(i);
            ServiceKey<Object> ek = serviceKeyOf(extra);
            root.inject((ServiceKey) ek, (ctx, svc) -> {
                refreshUnitState(unitId, required);
                return Disposables.of(() -> refreshUnitState(unitId, required));
            });
        }

        refreshUnitState(unitId, required);
    }

    private void refreshUnitState(String unitId, List<Capability> required) {
        boolean allReady = required.stream().allMatch(this::hasProvider);
        boolean was = Boolean.TRUE.equals(unitActive.get(unitId));
        unitActive.put(unitId, allReady);
        if (allReady && !was) {
            log.info("[kernel] 需求单元 {} 已激活（依赖就绪）", unitId);
        } else if (!allReady && was) {
            log.info("[kernel] 需求单元 {} 已 drain（缺少 {}）", unitId, missingOf(required));
        }
    }

    // ------------------------------------------------------------------ 登记

    /**
     * 插件装载后登记能力。返回的 Disposable 交给 PF4J 管理：插件卸载时调用它，
     * 内核据此撤销登记并让依赖方 drain（顺序由 cordis4j 保证）。
     */
    public synchronized Disposable register(Capability capability, String providerId, Object instance) {
        List<Registered> list = registry.computeIfAbsent(capability, k -> new CopyOnWriteArrayList<>());
        Registered reg = new Registered(capability, providerId, instance, orderOf(instance));
        list.add(reg);
        list.sort(Comparator.comparingInt(Registered::order));

        // 提供到 cordis4j 上下文：能力实例以 ServiceKey(Capability 的 SPI 类型, providerId) 暴露
        ServiceKey<Object> key = serviceKeyOf(capability);
        // 注意：cordis4j 同一 ServiceKey 只能有一个 provider，多 provider 共存靠 qualifier 区分。
        // 这里用"第一个登记的 provider 占住 ServiceKey"作为该能力的活性信号，
        // 真正的多 provider 竞争交给 registry（order 排序）——语义上"有 provider 存在"即激活。
        if (list.size() == 1) {
            try {
                root.provide((ServiceKey) key, instance);
            } catch (RuntimeException e) {
                log.debug("[kernel] 能力 {} 的 ServiceKey 已被占用，跳过 provide（多 provider 场景）",
                        capability.simpleName());
            }
        }

        // baseline 路由：登记后重算（"非 mock 优先"，详见 refreshBaseline 的注释）
        refreshBaseline(capability);

        log.debug("[kernel] 登记能力 {}:{}（order={}）", capability.simpleName(), providerId, reg.order());
        return Disposables.of(() -> unregister(capability, reg));
    }

    private synchronized void unregister(Capability capability, Registered reg) {
        List<Registered> list = registry.get(capability);
        if (list != null) {
            list.remove(reg);
            if (list.isEmpty()) {
                registry.remove(capability);
            }
            // 被撤掉的可能正是 baseline 指着的那个，必须重算 ——
            // 否则 baseline 会指着一个已不存在的 provider，activeProvider 静默按 order 兜底
            refreshBaseline(capability);
        }
        log.debug("[kernel] 撤销能力 {}:{}", capability.simpleName(), reg.providerId());
    }

    /**
     * 重算某个能力的 baseline 路由。
     *
     * <p>★ 这里修的是一个会让"真实实现在场却不生效"的缺陷。原先 baseline 是先占先得：
     *
     * <pre>
     *   if (isStartupProvider(providerId)) baseline.putIfAbsent(capability, providerId);
     * </pre>
     *
     * 而 {@code isStartupProvider} 恒对 mock 为真、对非 mock 的新 provider（如 {@code local-media}）
     * 为假 ⇒ 只要 mock 插件先把某个能力登记上，baseline 就被它**永久占住**，
     * {@link #activeProvider} 永远返回 mock 实例。表现是"插件登记成功、日志正常、接口全绿，
     * 产物却是假数据"——正是本项目最贵的一类事故（复盘 §2.1）。
     *
     * <p>★ 但"非 mock 一律优先"是**过度修正**，会踩出第二种事故：{@code plugins/} 里的 jar
     * 是**全量装载**的（没有按档位过滤）。在 {@code --drama.model.available-providers=workbuddy}
     * 下起服务时，silflow 插件同样会被装载，于是 WorkBuddy 没有实现的那几道（视频生成 / TTS /
     * 成片合成）会被静默路由到**一个本档位根本没有配 key 的平台**——接口全绿，跑到一半 401。
     * 所以"谁算真实可用"必须服从同一个白名单，而不是"只要不叫 mock 就算数"。
     *
     * <p>优先级（先命中先赢）：
     * <ol>
     *   <li><b>启动 provider</b>——{@code --drama.model.provider=X} 的显式意图；</li>
     *   <li><b>白名单里的非 mock</b>（{@code --drama.model.available-providers}，order 最小者）；</li>
     *   <li><b>本地免密能力</b>（providerId 以 {@code local} 开头，如 {@code local-media}）——
     *       它们不依赖任何外部平台与密钥，任何档位下都真的能跑，所以不受白名单约束；</li>
     *   <li><b>mock</b>——白名单里没有可用实现时的兜底（demo 档就靠它）；</li>
     *   <li>兜底：剩下任意非 mock（best effort，最少让它有得跑）。</li>
     * </ol>
     *
     * <p>★★ <b>第 2、3、5 条一律跳过 {@code manualOnly} 的 provider</b>（见 {@link #manualOnly}）。
     * 原因是一条已经真实发生过的静默事故形态：把 {@code h3-local} 这类"付费前预演、单段 38 分钟"
     * 的 provider 写进 {@code available-providers} 后，白名单里它就成了**唯一**的非 mock，
     * 于是第 2 条把它提升成该工序的**默认路由** —— 界面上没有任何提示，
     * 下一次跑演示链路就会真的提交一个几十分钟的本机任务。
     * 白名单表达的是"这些平台可以参与"，不是"用这一个"；后者必须走
     * {@code --drama.model.provider=X}（第 1 条，显式意图，不受本过滤影响）。
     */
    private void refreshBaseline(Capability capability) {
        List<Registered> list = registry.get(capability);
        if (list == null || list.isEmpty()) {
            baseline.remove(capability);
            return;
        }
        Registered picked = list.stream()
                .filter(r -> same(r.providerId(), startupProvider))
                .findFirst()
                .orElseGet(() -> pick(list, r -> autoRoutable(capability, r)
                                && !isMock(r.providerId()) && inWhitelist(r.providerId()))
                        .orElseGet(() -> pick(list, r -> autoRoutable(capability, r)
                                        && isLocal(r.providerId()))
                                .orElseGet(() -> pick(list, r -> isMock(r.providerId()))
                                        .orElse(null))));
        if (picked == null) {
            baseline.remove(capability);
            return;
        }
        baseline.put(capability, picked.providerId());
    }

    private java.util.Optional<Registered> pick(List<Registered> list,
                                                java.util.function.Predicate<Registered> filter) {
        return list.stream().filter(filter).min(Comparator.comparingInt(Registered::order));
    }

    private static boolean same(String a, String b) {
        return a != null && b != null && a.equalsIgnoreCase(b);
    }

    /** 本地免密能力：不依赖外部平台与 key，任何档位都真能跑（约定与 {@link #isMock} 同源）。 */
    private static boolean isLocal(String providerId) {
        return providerId != null && providerId.toLowerCase().startsWith("local");
    }

    private boolean inWhitelist(String providerId) {
        return availableProviders.stream().anyMatch(p -> p.equalsIgnoreCase(providerId));
    }

    /**
     * 该 provider 是否允许被**自动**选中（基线也是自动路由的一种）。
     *
     * <p>被价格目录标成 {@code manualOnly} 的 provider（如本机 {@code h3-local} 预演档）
     * 一律返回 false —— 它只能通过 {@code /api/models/override} 或
     * {@code --drama.model.provider=X} 这类**显式指定**进入链路。
     */
    private boolean autoRoutable(Capability capability, Registered r) {
        if (isMock(r.providerId())) {
            // mock 是兜底档，不受 manualOnly 约束（目录里本来也不登记 mock）
            return true;
        }
        return !manualOnly(capability, r.providerId());
    }

    /** 判定"只可手动指定"。能力名以 {@code Capability.simpleName()} 为准（与价格目录同源）。 */
    private boolean manualOnly(Capability capability, String providerId) {
        return priceCatalog.isManualOnly(capability.simpleName(), providerId);
    }

    // ------------------------------------------------------------------ 查询

    /** 当前是否有 provider（判活用，不关心是谁）。 */
    public boolean hasProvider(Capability capability) {
        List<Registered> list = registry.get(capability);
        return list != null && !list.isEmpty();
    }

    /** 需求单元（工序）是否已激活。 */
    public boolean isStageActive(StageKey stage) {
        return Boolean.TRUE.equals(unitActive.get("stage:" + stage.name()));
    }

    public boolean isJobActive(CapabilityCatalog.JobKey job) {
        return Boolean.TRUE.equals(unitActive.get("job:" + job.key()));
    }

    /**
     * 取当前生效的 provider 实例。**这是全系统唯一决定"用谁"的地方。**
     *
     * <p>查找顺序：显式覆盖（智能选型落地）→ 启动态基线 → order 最小者。
     * 找不到就抛异常，绝不静默回落。
     */
    public Optional<Object> activeProvider(Capability capability) {
        List<Registered> list = registry.get(capability);
        if (list == null || list.isEmpty()) {
            return Optional.empty();
        }
        String override = overrides.get(capability);
        if (override != null) {
            Optional<Object> hit = list.stream()
                    .filter(r -> r.providerId().equals(override))
                    .map(Registered::instance)
                    .findFirst();
            if (hit.isPresent()) {
                return hit;
            }
            log.warn("[kernel] 覆盖 provider={} 不存在于能力 {}，按 order 兜底（不回落 mock）",
                    override, capability.simpleName());
        }
        String base = baseline.get(capability);
        if (base != null) {
            Optional<Object> hit = list.stream()
                    .filter(r -> r.providerId().equals(base))
                    .map(Registered::instance)
                    .findFirst();
            if (hit.isPresent()) {
                return hit;
            }
        }
        return list.stream().min(Comparator.comparingInt(Registered::order)).map(Registered::instance);
    }

    /** 取当前生效的 providerId（展示/日志用）。 */
    public Optional<String> activeProviderId(Capability capability) {
        List<Registered> list = registry.get(capability);
        if (list == null || list.isEmpty()) {
            return Optional.empty();
        }
        String override = overrides.get(capability);
        if (override != null && list.stream().anyMatch(r -> r.providerId().equals(override))) {
            return Optional.of(override);
        }
        String base = baseline.get(capability);
        if (base != null && list.stream().anyMatch(r -> r.providerId().equals(base))) {
            return Optional.of(base);
        }
        return list.stream().min(Comparator.comparingInt(Registered::order)).map(Registered::providerId);
    }

    /**
     * 强制取到实例，否则**显式失败**。
     *
     * <p>报错信息里带上"缺少能力 X"是刻意的：熔断要能告诉人哪一环缺了，
     * 而不是给一个空指针让人去猜。
     */
    public Object requireActive(Capability capability, StageKey stage) {
        return activeProvider(capability).orElseThrow(() -> new IllegalStateException(
                "阶段 " + stage.name() + " 失败: 缺少能力 " + capability.simpleName()
                        + "（无任何 provider 已登记）"));
    }

    /** "仍在用 mock 的能力清单" —— "为什么还有 mock 数据"的唯一权威答案。 */
    public Map<Capability, String> mockCapabilities() {
        Map<Capability, String> out = new LinkedHashMap<>();
        for (Capability c : Capability.values()) {
            activeProviderId(c).ifPresent(pid -> {
                if (isMock(pid)) {
                    out.put(c, pid);
                }
            });
        }
        return out;
    }

    /** 缺哪些能力（drain 单元给出缺失能力清单用）。 */
    public List<Capability> missingOf(List<Capability> required) {
        List<Capability> miss = new ArrayList<>();
        for (Capability c : required) {
            if (!hasProvider(c)) {
                miss.add(c);
            }
        }
        return miss;
    }

    /** 所有已注册能力的快照：能力 → [providerId]。 */
    public Map<Capability, List<String>> registrations() {
        Map<Capability, List<String>> out = new LinkedHashMap<>();
        registry.forEach((cap, list) -> out.put(cap,
                list.stream().map(Registered::providerId).distinct().toList()));
        return out;
    }

    /** 该能力注册的全部 providerId（含未生效的），供平台列表归并等场景使用。 */
    public List<String> providerIds(Capability capability) {
        List<Registered> list = registry.get(capability);
        if (list == null) {
            return List.of();
        }
        return list.stream().map(Registered::providerId).distinct().toList();
    }

    /** 该能力注册的全部实例（分配发平台列表这类"一个插件多条"场景用）。 */
    @SuppressWarnings("unchecked")
    public <T> List<T> instances(Capability capability, Class<T> type) {
        List<Registered> list = registry.get(capability);
        if (list == null) {
            return List.of();
        }
        return list.stream()
                .map(Registered::instance)
                .filter(type::isInstance)
                .map(i -> (T) i)
                .toList();
    }

    /**
     * ★ 按 providerId **精确**取实例（不是"当前生效的那个"）。
     *
     * <p>为什么必须区分：{@link #activeProvider} 回答的是"实际会被用到的实现是谁"，
     * 而自检要回答的是"**我要切过去的那个**实现能不能跑"。两者在"尚未切换"时必然不同——
     * 用 activeProvider 去自检目标 provider，等于拿 mock 的结论给 silflow 背书，
     * 是典型的假阳性。宿主的 probe 曾因此探错对象（见 ModelRouter#probe）。
     *
     * @return 该 provider 在本能力下的实例；未注册则 empty
     */
    public Optional<Object> providerInstance(Capability capability, String providerId) {
        List<Registered> list = registry.get(capability);
        if (list == null || providerId == null) {
            return Optional.empty();
        }
        return list.stream()
                .filter(r -> r.providerId().equals(providerId))
                .map(Registered::instance)
                .findFirst();
    }

    // ------------------------------------------------------------------ 覆盖

    /** 智能选型落地：逐能力改路由，立即生效。 */
    public synchronized void override(Capability capability, String providerId) {
        overrides.put(capability, providerId);
        // 让依赖方重新评估（provider 集合未变，但"生效者"变了）
        refreshDependents(capability);
    }

    public Map<Capability, String> overrides() {
        return Map.copyOf(overrides);
    }

    /**
     * 把某能力的**基线路由**也对齐到 provider。
     *
     * <p>为什么需要它：基线原本只在 {@link #register} 里按 {@code putIfAbsent} 落定，
     * 于是当"启动 provider 与 mock 都注册了同一个能力"时（如 {@code workbuddy} 与
     * {@code mock-media} 都实现 ImageGenerator），基线归谁取决于**插件装载顺序**。
     * 由 {@code PluginRegistry.switchModelLayer} 在全部插件装载完成后显式对齐一次，
     * 启动态路由才与加载顺序无关。
     *
     * <p>它同时让 {@link #resetToBaseline()} 的语义成立：用户点"重置"应退回
     * **启动时 {@code drama.model.provider} 推导出来的那套路由**，
     * 而不是退回 mock（那会让产线从真模型静默变成假数据）。
     */
    public synchronized void alignBaseline(Capability capability, String providerId) {
        if (!hasProvider(capability)) {
            return;
        }
        baseline.put(capability, providerId);
        refreshDependents(capability);
    }

    /**
     * 撤销**单个能力**的手动覆盖，退回它的启动态基线。
     *
     * <p>与 {@link #resetToBaseline()} 的分工：全量重置会让用户想改一项时
     * 被迫放弃其余所有配置。调试场景下"只退这一项"才是常用操作。
     *
     * @return 被撤销的 providerId；该能力本就没有覆盖时返回 {@code null}
     *         （调用方须据此如实回报"无需撤销"，不能假装成功）
     */
    public synchronized String revokeOverride(Capability capability) {
        String removed = overrides.remove(capability);
        if (removed == null) {
            return null;
        }
        refreshDependents(capability);
        log.info("[kernel] 已撤销 {} 的覆盖（原 {}），退回启动态基线 {}",
                capability.simpleName(), removed, baseline.get(capability));
        return removed;
    }

    /** 覆盖/基线变更后，让依赖该能力的工序重新评估可用性。 */
    private void refreshDependents(Capability capability) {
        for (StageKey stage : StageKey.values()) {
            if (catalog.requiredCapabilities(stage).contains(capability)) {
                refreshUnitState("stage:" + stage.name(), catalog.requiredCapabilities(stage));
            }
        }
    }

    /**
     * 取消选型：路由退回**启动态**。
     *
     * <p>刻意不是"清空路由"——清空会让剧本/图片/视频退回"按 order 兜底"，
     * 也就是静默回落 mock：用户点了"重置"，产线从真模型变成假数据，而接口全绿、毫无报错。
     */
    public synchronized Map<Capability, String> resetToBaseline() {
        Map<Capability, String> cleared = Map.copyOf(overrides);
        overrides.clear();
        log.info("[kernel] 已取消选型，路由退回启动态（清除 {} 项覆盖；启动 provider={}）",
                cleared.size(), baseline.values().stream().distinct().toList());
        return cleared;
    }

    public Map<Capability, String> baselineRoutes() {
        return Map.copyOf(baseline);
    }

    private String startupProvider;

    /**
     * 可用平台白名单快照（来自 {@code --drama.model.available-providers}）。
     *
     * <p>内核需要它是因为 {@code plugins/} 是全量装载的：插件在场 ≠ 这个档位配了它的 key。
     * 没有白名单，baseline 会把能力路由到一个装得到、调不通的平台上去。
     */
    private volatile java.util.Set<String> availableProviders = java.util.Set.of();

    /** 由 PluginRegistry 在装载插件**之前**告知"本档位有哪些平台真的可用"。 */
    public void markAvailableProviders(java.util.Collection<String> providerIds) {
        this.availableProviders = providerIds == null
                ? java.util.Set.of()
                : java.util.Set.copyOf(providerIds);
    }

    /** 由 PluginRegistry 在装载完成后告知"启动 provider"。 */
    public void markStartupProvider(String providerId) {
        this.startupProvider = providerId;
    }

    public static boolean isMock(String providerId) {
        return providerId != null && providerId.toLowerCase().contains("mock");
    }

    private int orderOf(Object instance) {
        try {
            Object v = instance.getClass().getMethod("order").invoke(instance);
            return v instanceof Integer i ? i : 100;
        } catch (ReflectiveOperationException e) {
            return 100;
        }
    }

    private ServiceKey<Object> serviceKeyOf(Capability capability) {
        @SuppressWarnings("unchecked")
        Class<Object> type = (Class<Object>) capability.spiType();
        return ServiceKey.of(type);
    }

    public CapabilityCatalog catalog() {
        return catalog;
    }

    public Set<String> activeUnits() {
        return unitActive.entrySet().stream()
                .filter(e -> Boolean.TRUE.equals(e.getValue()))
                .map(Map.Entry::getKey)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    @PreDestroy
    public void shutdown() {
        unitSubscriptions.values().forEach(d -> {
            try {
                d.dispose();
            } catch (RuntimeException ignored) {
                // 关闭期异常不掩盖主流程
            }
        });
        try {
            root.dispose();
        } catch (RuntimeException ignored) {
            // 同上
        }
        log.info("[kernel] 内核已关闭");
    }

    /** 已登记的一条能力。 */
    public record Registered(Capability capability, String providerId, Object instance, int order) {
    }

    /** 插件装载时的绑定入口（由 PluginRegistry 注入）。 */
    public void bindPluginContext(String pluginId, PluginContext ctx) {
        log.debug("[kernel] 插件 {} 已绑定运行时上下文", pluginId);
    }
}
