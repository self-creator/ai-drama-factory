package com.drama.server.config;

import com.drama.server.billing.entity.BillingCreditTxn;
import com.drama.server.billing.entity.BillingPlan;
import com.drama.server.billing.entity.BillingProviderRate;
import com.drama.server.billing.repo.BillingCreditTxnRepository;
import com.drama.server.billing.repo.BillingPlanRepository;
import com.drama.server.billing.repo.BillingProviderRateRepository;
import com.drama.server.model.entity.AppUser;
import com.drama.server.repo.AppUserRepository;
import com.drama.server.security.PasswordService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 演示数据初始化。
 *
 * <p>**幂等**：已存在就跳过（日志里会写"演示账号已存在，跳过"），
 * 所以反复重启不会把库灌乱、也不会覆盖用户改过的密码。
 */
@Component
@Order(10)
public class DataSeeder {

    private static final Logger log = LoggerFactory.getLogger(DataSeeder.class);

    private final AppUserRepository userRepo;
    private final BillingPlanRepository planRepo;
    private final BillingProviderRateRepository rateRepo;
    private final BillingCreditTxnRepository txnRepo;
    private final PasswordService passwordService;

    public DataSeeder(AppUserRepository userRepo, BillingPlanRepository planRepo,
                      BillingProviderRateRepository rateRepo, BillingCreditTxnRepository txnRepo,
                      PasswordService passwordService) {
        this.userRepo = userRepo;
        this.planRepo = planRepo;
        this.rateRepo = rateRepo;
        this.txnRepo = txnRepo;
        this.passwordService = passwordService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seed() {
        seedUsers();
        seedPlans();
        seedProviderRates();
    }

    private void seedUsers() {
        if (userRepo.existsByUsername("admin")) {
            log.info("[seed] 演示账号已存在，跳过");
            return;
        }
        // 三个演示账号：admin / editor / reviewer（README 里点名的）
        createUser("admin", "管理员", "admin123", AppUser.Role.ADMIN, 22000);
        createUser("editor", "内容编辑", "editor123", AppUser.Role.EDITOR, 5000);
        createUser("reviewer", "内容审核", "reviewer123", AppUser.Role.REVIEWER, 1000);
        log.info("[seed] 演示账号已创建：admin/admin123（管理员）、editor/editor123（编辑）、reviewer/reviewer123（审核员）");
    }

    private void createUser(String username, String displayName, String password,
                            AppUser.Role role, long credits) {
        AppUser u = new AppUser();
        u.setUsername(username);
        u.setDisplayName(displayName);
        u.setPasswordHash(passwordService.hash(password));
        u.setRole(role);
        u.setCredits(credits);
        // 给 admin 开预算告警：不然 VG-08 这条链路在演示里永远走不到
        if (role == AppUser.Role.ADMIN) {
            u.setBudgetAlertThreshold(credits / 2);
        }
        userRepo.save(u);

        // ★ 期初余额必须**入账本**，不能只改实体字段。
        //   否则 reconcile 恒等式（余额 == Σ(IN) − Σ(OUT)）从第一次启动就不成立，
        //   /api/credits 会一直报 balanced=false —— 那是"有人绕过账本改余额"的信号，
        //   本来用来发现问题的门禁，会因为种子数据而天天误报（狼来了）。
        if (credits > 0) {
            BillingCreditTxn txn = new BillingCreditTxn();
            txn.setOwnerId(u.getId());
            txn.setOwnerType("USER");
            txn.setDirection(BillingCreditTxn.Direction.IN.name());
            txn.setReason(BillingCreditTxn.Reason.ADMIN_GRANT.name());
            txn.setAmount(credits);
            txn.setBalanceAfter(credits);
            txn.setMemo("演示账号期初积分");
            txnRepo.save(txn);
        }
    }

    private void seedPlans() {
        if (planRepo.count() > 0) {
            log.info("[seed] 订阅套餐已有 {} 条，跳过", planRepo.count());
            return;
        }
        // 三层收入之①：订阅套餐
        plan("free", "免费版", 0, 300, 3, 1, "3 个剧集项目 / 每月 300 积分 / 单人使用");
        plan("pro", "专业版", 9900, 5000, 30, 3, "30 个剧集项目 / 每月 5000 积分 / 3 个席位 / 优先生成队列");
        plan("studio", "工作室版", 39900, 25000, 200, 10, "不限项目 / 每月 25000 积分 / 10 个席位 / 真实模型优先");
        log.info("[seed] 订阅套餐已创建 3 档");
    }

    private void plan(String code, String name, long priceCents, long credits,
                      int maxProjects, int maxSeats, String features) {
        BillingPlan p = new BillingPlan();
        p.setCode(code);
        p.setName(name);
        p.setPriceCents(priceCents);
        p.setCycle(BillingPlan.Cycle.MONTHLY.name());
        p.setMonthlyCredits(credits);
        p.setMaxProjects(maxProjects);
        p.setMaxSeats(maxSeats);
        p.setFeatures(features);
        planRepo.save(p);
    }

    private void seedProviderRates() {
        if (rateRepo.count() > 0) {
            log.info("[seed] 供应商费率表已有 {} 条，跳过", rateRepo.count());
            return;
        }
        // 三层收入之③：插件生态分成（平台向 provider 结算）
        rate("silflow", 60, 1, 3000, "硅基流动：平台结算 0.6 元/次当量，向用户收 1 积分");
        rate("volc-ark", 80, 1, 3000, "火山方舟：平台结算 0.8 元/次当量，向用户收 1 积分");
        rate("mock-media", 0, 0, 0, "mock 插件不产生成本（演示用）");
        rate("mock-script", 0, 0, 0, "mock 插件不产生成本（演示用）");
        log.info("[seed] 供应商费率表已创建 4 条");
    }

    private void rate(String providerId, long costCents, long credits, int shareBp, String notes) {
        BillingProviderRate r = new BillingProviderRate();
        r.setProviderId(providerId);
        r.setCostCentsPerCall(costCents);
        r.setCreditsPerCall(credits);
        r.setShareRatioBp(shareBp);
        r.setCurrency("CNY");
        r.setNotes(notes);
        rateRepo.save(r);
    }

    /** 供测试与诊断使用。 */
    public List<AppUser> users() {
        return userRepo.findAll();
    }
}
