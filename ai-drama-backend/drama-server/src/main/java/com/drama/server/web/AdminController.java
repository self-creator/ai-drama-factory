package com.drama.server.web;

import com.drama.server.billing.CreditService;
import com.drama.server.billing.entity.BillingPlan;
import com.drama.server.billing.entity.BillingProviderRate;
import com.drama.server.billing.repo.BillingPlanRepository;
import com.drama.server.billing.repo.BillingProviderRateRepository;
import com.drama.server.billing.repo.BillingStageChargeRepository;
import com.drama.server.billing.repo.BillingSubscriptionRepository;
import com.drama.server.billing.repo.BillingTopupOrderRepository;
import com.drama.server.config.FfmpegPathBootstrap;
import com.drama.server.kernel.CapabilityCatalog;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.AppTeam;
import com.drama.server.model.entity.AppUser;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.plugin.PluginRegistry;
import com.drama.server.repo.AppTeamRepository;
import com.drama.server.repo.AppUserRepository;
import com.drama.server.repo.DistributionRecordRepository;
import com.drama.server.repo.DramaProjectRepository;
import com.drama.server.security.AuthFilter;
import com.drama.server.security.CurrentUser;
import com.drama.server.security.PasswordService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 管理后台（ADMIN）：系统总览 / 用户 / 团队 / 套餐 CRUD / 费率 CRUD / 内核与插件健康。
 *
 * <p>整个类**每一个方法都先做角色校验**，包括只读的 health：
 * 系统总览会暴露内核路由与 mock 覆盖度，这些信息对排障有用，
 * 但也明确了"哪些环节还是假的"——不该给外部看到。
 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final AppUserRepository userRepo;
    private final AppTeamRepository teamRepo;
    private final DramaProjectRepository projectRepo;
    private final DistributionRecordRepository recordRepo;
    private final BillingPlanRepository planRepo;
    private final BillingProviderRateRepository rateRepo;
    private final BillingStageChargeRepository chargeRepo;
    private final BillingSubscriptionRepository subRepo;
    private final BillingTopupOrderRepository topupRepo;
    private final CreditService creditService;
    private final DramaKernel kernel;
    private final CapabilityCatalog catalog;
    private final PluginRegistry pluginRegistry;
    private final PasswordService passwordService;

    public AdminController(AppUserRepository userRepo, AppTeamRepository teamRepo,
                           DramaProjectRepository projectRepo, DistributionRecordRepository recordRepo,
                           BillingPlanRepository planRepo, BillingProviderRateRepository rateRepo,
                           BillingStageChargeRepository chargeRepo,
                           BillingSubscriptionRepository subRepo, BillingTopupOrderRepository topupRepo,
                           CreditService creditService, DramaKernel kernel, CapabilityCatalog catalog,
                           PluginRegistry pluginRegistry, PasswordService passwordService) {
        this.userRepo = userRepo;
        this.teamRepo = teamRepo;
        this.projectRepo = projectRepo;
        this.recordRepo = recordRepo;
        this.planRepo = planRepo;
        this.rateRepo = rateRepo;
        this.chargeRepo = chargeRepo;
        this.subRepo = subRepo;
        this.topupRepo = topupRepo;
        this.creditService = creditService;
        this.kernel = kernel;
        this.catalog = catalog;
        this.pluginRegistry = pluginRegistry;
        this.passwordService = passwordService;
    }

    // ------------------------------------------------------------------ 总览

    /** 系统总览：用户/项目/分发的关键计数。 */
    @GetMapping("/overview")
    public Map<String, Object> overview() {
        AuthFilter.requireRole(AppUser.Role.ADMIN);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("users", Map.of(
                "total", userRepo.count(),
                "enabled", userRepo.findAll().stream().filter(AppUser::isEnabled).count()));
        out.put("teams", teamRepo.count());

        List<DramaProject> projects = projectRepo.findAll();
        Map<String, Long> byStatus = new TreeMap<>();
        for (DramaProject p : projects) {
            byStatus.merge(p.getStatus().name(), 1L, Long::sum);
        }
        Map<String, Object> proj = new LinkedHashMap<>();
        proj.put("total", projects.size());
        proj.put("byStatus", byStatus);
        proj.put("creditsConsumed", projects.stream().mapToLong(DramaProject::getCreditsConsumed).sum());
        out.put("projects", proj);

        Map<String, Object> dist = new LinkedHashMap<>();
        dist.put("total", recordRepo.count());
        for (var s : com.drama.server.model.entity.DistributionRecord.Status.values()) {
            dist.put(s.name(), recordRepo.countByStatus(s.name()));
        }
        out.put("distributions", dist);

        Map<String, Object> billing = new LinkedHashMap<>();
        billing.put("plans", planRepo.count());
        billing.put("activeSubscriptions", subRepo.countByStatus(
                com.drama.server.billing.entity.BillingSubscription.Status.ACTIVE.name()));
        billing.put("topupOrders", topupRepo.count());
        billing.put("stageCharges", chargeRepo.count());
        out.put("billing", billing);
        return out;
    }

    /** 内核与插件健康：能力路由 / mock 覆盖 / 需求单元。 */
    @GetMapping("/health")
    public Map<String, Object> health() {
        AuthFilter.requireRole(AppUser.Role.ADMIN);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("registry", Map.of(
                "units", catalog.unitCount(),
                "requiredCapabilities", catalog.capabilityCount(),
                "activeUnits", kernel.activeUnits().size()));
        out.put("registered", kernel.registrations().entrySet().stream().collect(
                LinkedHashMap::new,
                (m, e) -> m.put(e.getKey().simpleName(), e.getValue()),
                LinkedHashMap::putAll));
        out.put("mockCapabilities", kernel.mockCapabilities().entrySet().stream().collect(
                LinkedHashMap::new,
                (m, e) -> m.put(e.getKey().simpleName(), e.getValue()),
                LinkedHashMap::putAll));
        out.put("overrides", kernel.overrides().entrySet().stream().collect(
                LinkedHashMap::new,
                (m, e) -> m.put(e.getKey().simpleName(), e.getValue()),
                LinkedHashMap::putAll));
        out.put("plugins", pluginRegistry.snapshot());
        // 运行时环境（档位 + ffmpeg 解析结果）—— 把"demo 档/默认档用的不是同一个东西"
        // 这类隐式差异变成接口可读的事实，而不是只能翻启动日志。见 FfmpegPathBootstrap。
        out.put("runtime", FfmpegPathBootstrap.snapshot());
        return out;
    }

    // ------------------------------------------------------------------ 用户

    /** 用户列表（可按角色/关键字过滤）。 */
    @GetMapping("/users")
    public List<Map<String, Object>> users(@RequestParam(required = false) String role,
                                           @RequestParam(required = false) String q) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        String keyword = q == null ? null : q.trim().toLowerCase();

        List<Map<String, Object>> out = new ArrayList<>();
        for (AppUser u : userRepo.findAll()) {
            if (role != null && !role.isBlank() && !role.equalsIgnoreCase(u.getRole().name())) {
                continue;
            }
            if (keyword != null && !keyword.isEmpty()
                    && !String.valueOf(u.getUsername()).toLowerCase().contains(keyword)
                    && !String.valueOf(u.getDisplayName()).toLowerCase().contains(keyword)) {
                continue;
            }
            out.add(userView(u));
        }
        return out;
    }

    /** 新建用户（可指定角色与初始积分）。 */
    @PostMapping("/users")
    public Map<String, Object> createUser(@RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        String username = str(body, "username");
        String password = str(body, "password");
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("username 不能为空");
        }
        if (password == null || password.length() < 6) {
            throw new IllegalArgumentException("密码至少 6 位");
        }
        if (userRepo.existsByUsername(username)) {
            throw new IllegalArgumentException("用户名已存在: " + username);
        }

        AppUser u = new AppUser();
        u.setUsername(username);
        u.setDisplayName(str(body, "displayName") != null ? str(body, "displayName") : username);
        u.setPasswordHash(passwordService.hash(password));
        u.setRole(parseRole(str(body, "role")));
        u.setTeamId(str(body, "teamId"));
        long credits = longOf(body, "credits", 0);
        u.setCredits(0);
        userRepo.save(u);

        // 初始积分走 grant：必须留下 ADMIN_GRANT 流水，否则对账恒等式立刻不平
        if (credits > 0) {
            creditService.grant(u.getId(), credits, "管理员创建账号初始积分");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user", userView(userRepo.findById(u.getId()).orElse(u)));
        return out;
    }

    /** 修改用户：角色 / 启停 / 团队 / 显示名。 */
    @PutMapping("/users/{id}")
    public Map<String, Object> updateUser(@PathVariable String id, @RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        AppUser admin = CurrentUser.require();
        AppUser u = userRepo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("用户不存在: " + id));

        if (body.containsKey("role")) {
            AppUser.Role newRole = parseRole(str(body, "role"));
            // 不给自己降级：避免管理后台把自己锁死、以后无人能改配置
            if (u.getId().equals(admin.getId()) && newRole != AppUser.Role.ADMIN) {
                throw new IllegalStateException("不能修改自己的角色，否则可能失去管理员权限");
            }
            u.setRole(newRole);
        }
        if (body.containsKey("enabled")) {
            boolean enabled = Boolean.parseBoolean(String.valueOf(body.get("enabled")));
            if (u.getId().equals(admin.getId()) && !enabled) {
                throw new IllegalStateException("不能禁用自己");
            }
            u.setEnabled(enabled);
        }
        if (body.containsKey("teamId")) {
            u.setTeamId(str(body, "teamId"));
        }
        if (body.containsKey("displayName") && str(body, "displayName") != null) {
            u.setDisplayName(str(body, "displayName"));
        }
        userRepo.save(u);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user", userView(u));
        return out;
    }

    /** 重置密码。 */
    @PostMapping("/users/{id}/password")
    public Map<String, Object> resetPassword(@PathVariable String id, @RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        AppUser u = userRepo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("用户不存在: " + id));
        String password = str(body, "password");
        if (password == null || password.length() < 6) {
            throw new IllegalArgumentException("新密码至少 6 位");
        }
        u.setPasswordHash(passwordService.hash(password));
        userRepo.save(u);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("userId", id);
        out.put("reset", true);
        return out;
    }

    /** 给用户发放积分（强制走账本）。 */
    @PostMapping("/users/{id}/credits")
    public Map<String, Object> grantCredits(@PathVariable String id, @RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        long amount = longOf(body, "credits", 0);
        if (amount == 0) {
            throw new IllegalArgumentException("发放积分数不能为 0");
        }
        if (amount < 0) {
            throw new IllegalArgumentException("扣减请用负数走 ADMIN 调整语义；本接口仅支持发放");
        }
        long balanceAfter = creditService.grant(id, amount, str(body, "memo"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("userId", id);
        out.put("granted", amount);
        out.put("balanceAfter", balanceAfter);
        return out;
    }

    /** 删除用户。 */
    @DeleteMapping("/users/{id}")
    public Map<String, Object> deleteUser(@PathVariable String id) {
        AppUser admin = CurrentUser.require();
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        if (admin.getId().equals(id)) {
            throw new IllegalStateException("不能删除自己");
        }
        AppUser u = userRepo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("用户不存在: " + id));
        if (userRepo.count() <= 1) {
            throw new IllegalStateException("至少保留一个用户");
        }
        userRepo.delete(u);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", id);
        return out;
    }

    // ------------------------------------------------------------------ 套餐

    /**
     * 套餐列表（管理员视角，含**已下架**的）。
     *
     * <p>公开的 {@code GET /api/plans} 只返回 enabled 的，那是给注册页定价用的；
     * 管理后台必须能看到下架套餐，否则"我下架的那个套餐去哪了"无解，也无法再上架。
     */
    @GetMapping("/plans")
    public List<Map<String, Object>> plans() {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        List<Map<String, Object>> out = new ArrayList<>();
        for (BillingPlan p : planRepo.findAll()) {
            out.add(planView(p));
        }
        return out;
    }

    /** 新建/更新套餐（code 相同则更新）。 */
    @PostMapping("/plans")
    public Map<String, Object> upsertPlan(@RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        String code = str(body, "code");
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("code 不能为空");
        }
        BillingPlan p = planRepo.findByCode(code).orElseGet(BillingPlan::new);
        p.setCode(code);
        p.setName(str(body, "name") != null ? str(body, "name") : code);
        p.setPriceCents(longOf(body, "priceCents", p.getPriceCents()));
        p.setCycle(str(body, "cycle") != null ? str(body, "cycle") : p.getCycle());
        p.setMonthlyCredits(longOf(body, "monthlyCredits", p.getMonthlyCredits()));
        p.setMaxProjects(intOf(body, "maxProjects", p.getMaxProjects()));
        p.setMaxSeats(intOf(body, "maxSeats", p.getMaxSeats()));
        p.setFeatures(str(body, "features"));
        if (body.containsKey("forTeam")) {
            p.setForTeam(Boolean.parseBoolean(String.valueOf(body.get("forTeam"))));
        }
        if (body.containsKey("enabled")) {
            p.setEnabled(Boolean.parseBoolean(String.valueOf(body.get("enabled"))));
        }
        planRepo.save(p);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("plan", planView(p));
        return out;
    }

    /** 删除套餐。 */
    @DeleteMapping("/plans/{id}")
    public Map<String, Object> deletePlan(@PathVariable String id) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        BillingPlan p = planRepo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("套餐不存在: " + id));
        // 有生效订阅引用时只下架不删除：删掉会让"我买的是哪个套餐"变得无法追溯
        long active = subRepo.countByPlanCodeAndStatus(p.getCode(),
                com.drama.server.billing.entity.BillingSubscription.Status.ACTIVE.name());
        if (active > 0) {
            p.setEnabled(false);
            planRepo.save(p);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("plan", planView(p));
            out.put("softDeleted", true);
            out.put("note", "该套餐仍有 " + active + " 个生效订阅，已改为下架而不是删除");
            return out;
        }
        planRepo.delete(p);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", id);
        return out;
    }

    // ------------------------------------------------------------------ 费率

    /** 新建/更新供应商费率（providerId+capability 唯一）。 */
    @PostMapping("/rates")
    public Map<String, Object> upsertRate(@RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        String providerId = str(body, "providerId");
        String capability = str(body, "capability");
        if (providerId == null || providerId.isBlank() || capability == null || capability.isBlank()) {
            throw new IllegalArgumentException("providerId 与 capability 都不能为空");
        }
        BillingProviderRate r = rateRepo.findByProviderIdAndCapability(providerId, capability)
                .orElseGet(BillingProviderRate::new);
        r.setProviderId(providerId);
        r.setCapability(capability);
        r.setCostCentsPerCall(longOf(body, "costCentsPerCall", r.getCostCentsPerCall()));
        r.setCreditsPerCall(longOf(body, "creditsPerCall", r.getCreditsPerCall()));
        r.setShareRatioBp(intOf(body, "shareRatioBp", r.getShareRatioBp()));
        r.setCurrency(str(body, "currency") != null ? str(body, "currency") : "CNY");
        r.setNotes(str(body, "notes"));
        if (r.getEffectiveFrom() == null) {
            r.setEffectiveFrom(java.time.Instant.now());
        }
        rateRepo.save(r);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rate", rateView(r));
        return out;
    }

    /** 费率表（管理员）。 */
    @GetMapping("/rates")
    public List<Map<String, Object>> rates() {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        List<Map<String, Object>> out = new ArrayList<>();
        for (BillingProviderRate r : rateRepo.findAll()) {
            out.add(rateView(r));
        }
        return out;
    }

    /** 删除费率。 */
    @DeleteMapping("/rates/{id}")
    public Map<String, Object> deleteRate(@PathVariable String id) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        BillingProviderRate r = rateRepo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("费率不存在: " + id));
        rateRepo.delete(r);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", id);
        return out;
    }

    // ------------------------------------------------------------------ 团队

    /** 团队列表（管理员视图，含成员数与状态）。 */
    @GetMapping("/teams")
    public List<Map<String, Object>> teams() {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        List<Map<String, Object>> out = new ArrayList<>();
        for (AppTeam t : teamRepo.findAll()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.getId());
            m.put("name", t.getName());
            m.put("description", t.getDescription());
            m.put("ownerId", t.getOwnerId());
            m.put("inviteCode", t.getInviteCode());
            m.put("credits", t.getCredits());
            m.put("enabled", t.isEnabled());
            m.put("memberCount", userRepo.findByTeamId(t.getId()).size());
            m.put("createdAt", t.getCreatedAt());
            out.add(m);
        }
        return out;
    }

    /** 启停团队。 */
    @PostMapping("/teams/{id}/toggle")
    public Map<String, Object> toggleTeam(@PathVariable String id) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        AppTeam t = teamRepo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("团队不存在: " + id));
        t.setEnabled(!t.isEnabled());
        teamRepo.save(t);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("teamId", id);
        out.put("enabled", t.isEnabled());
        return out;
    }

    // ------------------------------------------------------------------ 内部

    private AppUser.Role parseRole(String raw) {
        if (raw == null || raw.isBlank()) {
            return AppUser.Role.EDITOR;
        }
        try {
            return AppUser.Role.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("无效角色: " + raw
                    + "（可选 ADMIN / EDITOR / REVIEWER / VIEWER）");
        }
    }

    private Map<String, Object> userView(AppUser u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.getId());
        m.put("username", u.getUsername());
        m.put("displayName", u.getDisplayName());
        m.put("role", u.getRole().name());
        m.put("teamId", u.getTeamId());
        m.put("credits", u.getCredits());
        m.put("budgetAlertThreshold", u.getBudgetAlertThreshold());
        m.put("enabled", u.isEnabled());
        m.put("createdAt", u.getCreatedAt());
        return m;
    }

    private Map<String, Object> planView(BillingPlan p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.getId());
        m.put("code", p.getCode());
        m.put("name", p.getName());
        m.put("priceCents", p.getPriceCents());
        m.put("cycle", p.getCycle());
        m.put("monthlyCredits", p.getMonthlyCredits());
        m.put("maxProjects", p.getMaxProjects());
        m.put("maxSeats", p.getMaxSeats());
        m.put("features", p.getFeatures());
        m.put("forTeam", p.isForTeam());
        m.put("enabled", p.isEnabled());
        return m;
    }

    private Map<String, Object> rateView(BillingProviderRate r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("providerId", r.getProviderId());
        m.put("capability", r.getCapability());
        m.put("costCentsPerCall", r.getCostCentsPerCall());
        m.put("creditsPerCall", r.getCreditsPerCall());
        m.put("shareRatioBp", r.getShareRatioBp());
        m.put("currency", r.getCurrency());
        m.put("notes", r.getNotes());
        m.put("effectiveFrom", r.getEffectiveFrom());
        return m;
    }

    private String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private long longOf(Map<String, Object> body, String key, long fallback) {
        Object v = body.get(key);
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return v == null ? fallback : Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private int intOf(Map<String, Object> body, String key, int fallback) {
        Object v = body.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? fallback : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
