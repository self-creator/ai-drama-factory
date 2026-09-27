package com.drama.server.web;

import com.drama.server.model.ModelPriceCatalog;
import com.drama.server.model.ModelRouter;
import com.drama.server.model.ModelSelector;
import com.drama.server.model.ModelStrategy;
import com.drama.server.model.entity.AppUser;
import com.drama.server.security.AuthFilter;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型层：策略 / 价格目录 / 选型方案 / 当前路由 / 覆盖度 / 落地 / 重置 / 连通性自检。
 *
 * <p>其中 {@code /coverage} 是"为什么还有 mock 数据"的**唯一权威答案**：
 * 它不只列出"哪些还在用 mock"，还说清每一项**为什么**还在用、**能不能靠路由解决**。
 */
@RestController
@RequestMapping("/api/models")
public class ModelController {

    private final ModelRouter router;
    private final ModelSelector selector;
    private final ModelPriceCatalog catalog;

    public ModelController(ModelRouter router, ModelSelector selector, ModelPriceCatalog catalog) {
        this.router = router;
        this.selector = selector;
        this.catalog = catalog;
    }

    /** 策略清单。 */
    @GetMapping("/strategies")
    public List<Map<String, Object>> strategies() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ModelStrategy s : ModelStrategy.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", s.name());
            m.put("displayName", s.displayName());
            m.put("rule", s.rule());
            out.add(m);
        }
        return out;
    }

    /** 全量价格目录（按能力分组，含 cheapest / fastest）。 */
    @GetMapping("/catalog")
    public Map<String, Object> catalog() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", catalog.all().size());
        out.put("providers", catalog.providers());
        out.put("freeCount", catalog.all().stream().filter(p -> p.free()).count());
        out.put("directCallableCount", catalog.all().stream().filter(p -> p.directCallable()).count());
        // 验收脚本会校验"每条都带出处，缺失 0 条"
        out.put("missingSourceCount", catalog.all().stream()
                .filter(p -> p.sourceUrl() == null || p.sourceUrl().isBlank()).count());
        out.put("grouped", catalog.grouped());
        return out;
    }

    /**
     * 生成方案（**不落地**，先看再决定）。
     *
     * @param maxLatencySec 时延闸门（秒/次）。{@code >0} 时只看"在 N 秒内能选什么"，
     *                      超限候选如实列进每项的 {@code excludedByLatency}。{@code 0} = 用配置默认。
     */
    @GetMapping("/plan")
    public Map<String, Object> plan(@RequestParam(defaultValue = "BALANCED") String strategy,
                                    @RequestParam(required = false) List<String> capability,
                                    @RequestParam(defaultValue = "0") int maxLatencySec) {
        return router.plan(ModelStrategy.parse(strategy), capability, maxLatencySec);
    }

    /** 当前生效的选型与路由。 */
    @GetMapping("/current")
    public Map<String, Object> current() {
        return router.current();
    }

    /** ★ 仍在用 mock 的能力清单 —— "为什么还有 mock 数据"的唯一权威答案。 */
    @GetMapping("/coverage")
    public Map<String, Object> coverage() {
        return router.coverage();
    }

    /**
     * 落地选型（逐能力改内核路由，立即生效）。
     *
     * <p>返回里除了 {@code applied}，还有 {@code skipped}（选中了但本进程没注册该 provider
     * ⇒ **未改动**）与 {@code noCandidate}（没选出候选）。这两类以前是静默的，
     * 直接后果就是"方案上写着 A、实际跑的还是 B"。
     */
    @PostMapping("/apply")
    public Map<String, Object> apply(@RequestParam(defaultValue = "BALANCED") String strategy,
                                     @RequestParam(required = false) List<String> capability,
                                     @RequestParam(defaultValue = "0") int maxLatencySec) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        return router.apply(ModelStrategy.parse(strategy), capability, maxLatencySec);
    }

    /**
     * 取消选型：路由退回**启动态**。
     *
     * <p>刻意不是"清空路由"：清空会让剧本/图片/视频退回按 order 兜底，也就是静默回落 mock
     * ——用户点"重置"，产线从真模型变成假数据，而接口全绿、毫无报错。
     */
    @PostMapping("/reset")
    public Map<String, Object> reset() {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        return router.reset();
    }

    /** ★ 单能力连通性自检：真打一次最小请求。 */
    @PostMapping("/probe")
    public Map<String, Object> probe(@RequestParam String providerId,
                                     @RequestParam String capability) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        return router.probe(providerId, capability);
    }

    /**
     * ★ 手动指定单个能力走哪个 provider（不看策略，不动其它能力）。
     *
     * <p>与 {@code /apply} 的分工：apply 是"按偏好给我挑一套"，本接口是"我知道要哪个，就改这一个"。
     * 调试与验收时后者才是要用的——不想因为改一项把其余能力一起换掉。
     */
    @PostMapping("/override")
    public Map<String, Object> override(@RequestParam String capability,
                                        @RequestParam String providerId) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        return router.manualOverride(capability, providerId);
    }

    /** 撤销单个能力的手动覆盖，退回启动态基线（不是清空全部，见 {@code /reset}）。 */
    @DeleteMapping("/override")
    public Map<String, Object> revokeOverride(@RequestParam String capability) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        return router.revokeOverride(capability);
    }

    /**
     * 供调试：单能力选型详情。
     *
     * <p>★ 除结论外还返回 {@code candidates} —— 每个候选的 costRankKey / latencyScore /
     * balancedKey / qualityRankKey 与是否胜出。这样"为什么是它"可以被外部核对，
     * 不用靠信任一句结论（结论错了没有任何东西能发现）。
     */
    @GetMapping("/select")
    public Map<String, Object> select(@RequestParam String capability,
                                      @RequestParam(defaultValue = "BALANCED") String strategy,
                                      @RequestParam(defaultValue = "0") int maxLatencySec) {
        ModelSelector.Selection s = selector.select(capability, ModelStrategy.parse(strategy),
                router.allowedProviders(), maxLatencySec);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("capability", capability);
        out.put("strategy", strategy);
        out.put("maxLatencySec", maxLatencySec > 0 ? maxLatencySec : null);
        // 闸门是否开启必须显式给出：上面那个键在"未设闸门"时会被全局 non_null 序列化丢掉
        // （application.yml:30），"键缺失"与"字段不支持"就分不开了。
        out.put("latencyGateOn", maxLatencySec > 0);
        out.put("winner", s.winner());
        out.put("reason", s.reason());
        out.put("candidates", s.candidates());
        out.put("excludedByLatency", s.excludedByLatency());
        out.put("manualOnly", s.manualOnly());
        return out;
    }
}
