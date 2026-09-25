package com.drama.server.billing;

import com.drama.plugin.api.StageKey;
import com.drama.server.billing.entity.BillingCreditTxn;
import com.drama.server.billing.entity.BillingStageCharge;
import com.drama.server.billing.repo.BillingCreditTxnRepository;
import com.drama.server.billing.repo.BillingStageChargeRepository;
import com.drama.server.event.DramaEvents;
import com.drama.server.model.entity.AppUser;
import com.drama.server.repo.AppUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * 积分账务。
 *
 * <p>唯一的硬约束：**任何余额变动都必须落一条 {@code billing_credit_txn}**。
 * 验收脚本每次收尾都校验对账恒等式 {@code 余额 = Σ(IN) − Σ(OUT)}，
 * 所以直接改 {@code AppUser.credits} 而不记账会让回归挂掉——这是刻意的设计压力。
 */
@Service
public class CreditService {

    private static final Logger log = LoggerFactory.getLogger(CreditService.class);

    /** 各工序的积分单价（demo 口径：视频最贵）。 */
    private static final java.util.Map<StageKey, Long> STAGE_PRICE = java.util.Map.ofEntries(
            java.util.Map.entry(StageKey.SCRIPT, 1L),
            java.util.Map.entry(StageKey.COMPLIANCE, 1L),
            java.util.Map.entry(StageKey.CHARACTER, 1L),
            java.util.Map.entry(StageKey.STORYBOARD, 1L),
            java.util.Map.entry(StageKey.IMAGE, 4L),
            java.util.Map.entry(StageKey.VIDEO, 20L),
            java.util.Map.entry(StageKey.QUALITY, 1L),
            java.util.Map.entry(StageKey.TTS, 4L),
            java.util.Map.entry(StageKey.BGM, 1L),
            java.util.Map.entry(StageKey.SUBTITLE, 1L),
            java.util.Map.entry(StageKey.COMPOSE, 1L)
    );

    private final AppUserRepository userRepo;
    private final BillingCreditTxnRepository txnRepo;
    private final BillingStageChargeRepository chargeRepo;
    private final ApplicationEventPublisher events;

    public CreditService(AppUserRepository userRepo, BillingCreditTxnRepository txnRepo,
                         BillingStageChargeRepository chargeRepo, ApplicationEventPublisher events) {
        this.userRepo = userRepo;
        this.txnRepo = txnRepo;
        this.chargeRepo = chargeRepo;
        this.events = events;
    }

    public long priceOf(StageKey stage) {
        return STAGE_PRICE.getOrDefault(stage, 1L);
    }

    public long balanceOf(String userId) {
        return userRepo.findById(userId).map(AppUser::getCredits).orElse(0L);
    }

    /** 余额是否够启动该阶段（**门槛**，不要求够跑完全部）。 */
    public boolean canStart(String userId, StageKey stage, long minThreshold) {
        return balanceOf(userId) >= Math.max(minThreshold, 1L);
    }

    /**
     * 阶段扣费。余额不足返回 {@code false} 且**不扣**（由调用方在阶段边界停机）。
     */
    @Transactional
    public boolean charge(String userId, String projectId, StageKey stage, String providerId, String capability) {
        long price = priceOf(stage);
        AppUser user = userRepo.findById(userId).orElse(null);
        if (user == null) {
            log.warn("[billing] 扣费失败：用户 {} 不存在", userId);
            return false;
        }
        if (user.getCredits() < price) {
            log.warn("[billing] 余额不足：{} < {}（用户 {}，阶段 {}）",
                    user.getCredits(), price, userId, stage.displayName());
            return false;
        }

        long after = user.getCredits() - price;
        user.setCredits(after);
        userRepo.save(user);

        BillingCreditTxn txn = new BillingCreditTxn();
        txn.setOwnerId(userId);
        txn.setOwnerType("USER");
        txn.setDirection(BillingCreditTxn.Direction.OUT.name());
        txn.setReason(BillingCreditTxn.Reason.STAGE_CHARGE.name());
        txn.setAmount(price);
        txn.setBalanceAfter(after);
        txn.setProjectId(projectId);
        txn.setStage(stage.name());
        txn.setMemo("阶段[" + stage.displayName() + "] provider=" + providerId);
        txnRepo.save(txn);

        BillingStageCharge charge = new BillingStageCharge();
        charge.setUserId(userId);
        charge.setProjectId(projectId);
        charge.setStage(stage.name());
        charge.setProviderId(providerId);
        charge.setCapability(capability);
        charge.setCalls(1);
        charge.setCredits(price);
        chargeRepo.save(charge);

        // 项目上的 creditsConsumed 是**计费域只读汇总**，与人工录入的 costCents 是两个口径
        events.publishEvent(new DramaEvents.CreditsCharged(
                projectId, userId, stage, providerId, price, after));
        log.info("[billing] 扣费 {} 积分（{}，余额 {}）", price, user.getUsername(), after);

        checkBudget(user, projectId);
        return true;
    }

    /** 充值。 */
    @Transactional
    public long topUp(String userId, long credits, String memo) {
        AppUser user = userRepo.findById(userId).orElseThrow(
                () -> new IllegalArgumentException("用户不存在: " + userId));
        long after = user.getCredits() + credits;
        user.setCredits(after);
        userRepo.save(user);

        BillingCreditTxn txn = new BillingCreditTxn();
        txn.setOwnerId(userId);
        txn.setOwnerType("USER");
        txn.setDirection(BillingCreditTxn.Direction.IN.name());
        txn.setReason(BillingCreditTxn.Reason.TOPUP.name());
        txn.setAmount(credits);
        txn.setBalanceAfter(after);
        txn.setMemo(memo == null ? "积分充值" : memo);
        txnRepo.save(txn);

        log.info("[billing] 充值 {} 积分（{}，余额 {}）", credits, user.getUsername(), after);
        return after;
    }

    /** 管理员发放。 */
    @Transactional
    public long grant(String userId, long credits, String memo) {
        AppUser user = userRepo.findById(userId).orElseThrow(
                () -> new IllegalArgumentException("用户不存在: " + userId));
        long after = user.getCredits() + credits;
        user.setCredits(after);
        userRepo.save(user);

        BillingCreditTxn txn = new BillingCreditTxn();
        txn.setOwnerId(userId);
        txn.setOwnerType("USER");
        txn.setDirection(BillingCreditTxn.Direction.IN.name());
        txn.setReason(BillingCreditTxn.Reason.ADMIN_GRANT.name());
        txn.setAmount(credits);
        txn.setBalanceAfter(after);
        txn.setMemo(memo == null ? "管理员发放" : memo);
        txnRepo.save(txn);
        return after;
    }

    // ------------------------------------------------------------------ 套餐首赠

    /** 首赠流水 memo 里的套餐标记前缀（形如 {@code plan:free 套餐[免费版]首赠}）。 */
    public static final String PLAN_MARKER = "plan:";

    /** 修复前的老代码写下的备注（reason 误用 ADMIN_GRANT），判重时要一并认出来。 */
    private static String legacyMemo(String planName) {
        return "套餐[" + planName + "]赠送";
    }

    /**
     * 查「该用户是否已经为这个套餐领过首赠积分」，顺带把那条流水带回去。
     *
     * <p>这是订阅赠送的**幂等判据**。之所以查账本而不是在订阅表上挂标志位：
     * 订阅行在切换套餐时会被 CANCELLED 替换，而流水是不可删的审计记录——
     * 拿它做判据既准又经得起复查。
     *
     * <p>两类流水都认：
     * <ul>
     *   <li>新：{@code reason=PLAN_GRANT} 且 memo 含 {@code plan:<code>}；</li>
     *   <li>旧（本修复之前产生的）：{@code reason=ADMIN_GRANT} 且 memo 恰好是 {@code 套餐[<name>]赠送}。</li>
     * </ul>
     */
    public Optional<BillingCreditTxn> findPlanGrant(String userId, String planCode, String planName) {
        // 新格式：按 reason 精确捞（量小）
        for (BillingCreditTxn t : txnRepo.findByOwnerIdAndReason(
                userId, BillingCreditTxn.Reason.PLAN_GRANT.name())) {
            if (t.getMemo() != null && t.getMemo().contains(PLAN_MARKER + planCode)) {
                return Optional.of(t);
            }
        }
        // 兼容历史行：只扫入账，避免全表扫
        String legacy = planName == null ? null : legacyMemo(planName);
        if (legacy != null) {
            for (BillingCreditTxn t : txnRepo.findByOwnerIdAndDirection(
                    userId, BillingCreditTxn.Direction.IN.name())) {
                if (legacy.equals(t.getMemo())) {
                    return Optional.of(t);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * 发放套餐首赠积分，写 {@code PLAN_GRANT} 流水。
     *
     * <p><b>调用前必须先用 {@link #findPlanGrant} 判重</b>——本方法本身不判重，
     * 因为它不知道调用方是否已经确认过"这个套餐还没送过"。
     * 判重放在 {@code BillingController#subscribe} 的事务里、持用户行锁的前提下做，
     * 才能挡住并发双击。
     */
    @Transactional
    public long planGrant(String userId, long credits, String planCode, String planName) {
        AppUser user = userRepo.findById(userId).orElseThrow(
                () -> new IllegalArgumentException("用户不存在: " + userId));
        long after = user.getCredits() + credits;
        user.setCredits(after);
        userRepo.save(user);

        BillingCreditTxn txn = new BillingCreditTxn();
        txn.setOwnerId(userId);
        txn.setOwnerType("USER");
        txn.setDirection(BillingCreditTxn.Direction.IN.name());
        txn.setReason(BillingCreditTxn.Reason.PLAN_GRANT.name());
        txn.setAmount(credits);
        txn.setBalanceAfter(after);
        txn.setMemo(PLAN_MARKER + planCode + " 套餐[" + planName + "]首赠");
        txnRepo.save(txn);

        log.info("[billing] 套餐首赠 {} 积分（{}，套餐 {}，余额 {}）",
                credits, user.getUsername(), planCode, after);
        return after;
    }

    /**
     * 对账恒等式校验：余额 == Σ(IN) − Σ(OUT)。
     *
     * <p>由验收脚本调用；日常也可在收尾时自检。不相等说明有人绕过账本改了余额。
     */
    public LedgerCheck reconcile(String userId) {
        AppUser user = userRepo.findById(userId).orElseThrow(
                () -> new IllegalArgumentException("用户不存在: " + userId));
        List<BillingCreditTxn> txns = txnRepo.findByOwnerIdOrderByCreatedAtDesc(userId);
        long in = txns.stream()
                .filter(t -> BillingCreditTxn.Direction.IN.name().equals(t.getDirection()))
                .mapToLong(BillingCreditTxn::getAmount).sum();
        long out = txns.stream()
                .filter(t -> BillingCreditTxn.Direction.OUT.name().equals(t.getDirection()))
                .mapToLong(BillingCreditTxn::getAmount).sum();
        long expected = in - out;
        return new LedgerCheck(userId, user.getCredits(), in, out, expected,
                user.getCredits() == expected);
    }

    /** 预算告警（VG-08）：余额低于阈值就发事件，由监听器去重后落通知。 */
    private void checkBudget(AppUser user, String projectId) {
        Long threshold = user.getBudgetAlertThreshold();
        if (threshold != null && user.getCredits() < threshold) {
            events.publishEvent(new DramaEvents.BudgetAlert(
                    user.getId(), user.getCredits(), threshold, projectId));
        }
    }

    /** 对账结果。 */
    public record LedgerCheck(String userId, long balance, long totalIn, long totalOut,
                              long expected, boolean balanced) {
    }
}
