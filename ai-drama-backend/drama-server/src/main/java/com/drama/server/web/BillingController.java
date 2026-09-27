package com.drama.server.web;

import com.drama.server.billing.CreditService;
import com.drama.server.billing.entity.BillingCreditTxn;
import com.drama.server.billing.entity.BillingEarningSettlement;
import com.drama.server.billing.entity.BillingPlan;
import com.drama.server.billing.entity.BillingProviderRate;
import com.drama.server.billing.entity.BillingStageCharge;
import com.drama.server.billing.entity.BillingSubscription;
import com.drama.server.billing.entity.BillingTopupOrder;
import com.drama.server.billing.repo.BillingCreditTxnRepository;
import com.drama.server.billing.repo.BillingEarningSettlementRepository;
import com.drama.server.billing.repo.BillingPlanRepository;
import com.drama.server.billing.repo.BillingProviderRateRepository;
import com.drama.server.billing.repo.BillingStageChargeRepository;
import com.drama.server.billing.repo.BillingSubscriptionRepository;
import com.drama.server.billing.repo.BillingTopupOrderRepository;
import com.drama.server.model.entity.AppUser;
import com.drama.server.repo.AppUserRepository;
import com.drama.server.security.AuthFilter;
import com.drama.server.security.CurrentUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 计费（BL 域）：套餐 / 订阅 / 积分流水 / 充值 / 收入 / 收益结算。
 *
 * <p>本域**刻意不进插件体系**（复盘设计决定）：账目是审计对象，不能因为某个插件被卸载
 * 或替换就让账本换一套算法。所有金额走 {@code billing_*} 这 7 张表，
 * 并且每次余额变动都强制落一条流水以保证对账恒等式成立。
 */
@RestController
@RequestMapping("/api")
public class BillingController {

    private final BillingPlanRepository planRepo;
    private final BillingSubscriptionRepository subRepo;
    private final BillingCreditTxnRepository txnRepo;
    private final BillingTopupOrderRepository topupRepo;
    private final BillingStageChargeRepository chargeRepo;
    private final BillingProviderRateRepository rateRepo;
    private final BillingEarningSettlementRepository settleRepo;
    private final CreditService creditService;
    private final AppUserRepository userRepo;

    /**
     * ★ 模拟支付闸门 —— **默认关闭**，这是本域最重要的一道金额安全开关。
     *
     * <p>本项目的"支付通道"是模拟的：充值下单即标记 {@code PAID} 并立刻加积分。
     * 它**绝不能在生产默认档生效** —— 否则任何登录用户都能给自己无限印钱，而且
     * 接口全绿、账本对账恒等式照样成立（因为走的是正规 {@code topUp()} 入口、落了正规流水，
     * 从账面上完全看不出问题）。所以默认 false，此时**显式失败**并说明原因；
     * 只有演示档（{@code application-demo.yml}）才显式打开。
     */
    @Value("${drama.billing.simulated-payment:false}")
    private boolean simulatedPayment;

    /** 单笔充值上限（防"一次充到溢出/一次充成天文数字"）。 */
    @Value("${drama.billing.max-topup-credits:1000000}")
    private long maxTopupCredits;

    public BillingController(BillingPlanRepository planRepo, BillingSubscriptionRepository subRepo,
                             BillingCreditTxnRepository txnRepo, BillingTopupOrderRepository topupRepo,
                             BillingStageChargeRepository chargeRepo,
                             BillingProviderRateRepository rateRepo,
                             BillingEarningSettlementRepository settleRepo,
                             CreditService creditService, AppUserRepository userRepo) {
        this.planRepo = planRepo;
        this.subRepo = subRepo;
        this.txnRepo = txnRepo;
        this.topupRepo = topupRepo;
        this.chargeRepo = chargeRepo;
        this.rateRepo = rateRepo;
        this.settleRepo = settleRepo;
        this.creditService = creditService;
        this.userRepo = userRepo;
    }

    // ------------------------------------------------------------------ 套餐

    /** 套餐列表（公开：注册页要展示定价）。 */
    @GetMapping("/plans")
    public List<Map<String, Object>> plans(@RequestParam(required = false) Boolean forTeam) {
        List<BillingPlan> plans = forTeam == null
                ? planRepo.findByEnabledTrueOrderByPriceCentsAsc()
                : planRepo.findByEnabledTrueAndForTeam(forTeam);
        List<Map<String, Object>> out = new ArrayList<>();
        for (BillingPlan p : plans) {
            out.add(planView(p));
        }
        return out;
    }

    /**
     * 我的订阅。
     *
     * <p>一个 owner 只维护**一行**订阅（见 {@link #subscribe}）：切换套餐是原地改写，
     * 不再"旧行置 CANCELLED + 插一行新的"。所以这里直接返回**当前订阅**，
     * 最多一条 —— 历史遗留的多行不会再撑长「我的订阅」表格。
     *
     * <p>没有 ACTIVE 时（刚取消过）退回最近一行，让用户还能看到自己刚取消的那条，
     * 而不是一张空表。
     */
    @GetMapping("/subscriptions")
    public List<Map<String, Object>> subscriptions() {
        String userId = CurrentUser.requireId();
        List<Map<String, Object>> out = new ArrayList<>();
        BillingSubscription cur = currentSubscription(userId);
        if (cur != null) {
            out.add(subView(cur));
        }
        return out;
    }

    /**
     * 订阅套餐。**首赠积分按「每用户 × 每套餐只发一次」幂等**，**订阅行按 owner 原地复用**。
     *
     * <p>修复的漏洞之一：原实现对每次调用都无条件 {@code grant(...)}，于是
     * 「订阅免费版 → 再订阅免费版 → …」可以无限刷积分（实测每点一次 +300）。
     * 更糟的是它走的是 {@code ADMIN_GRANT} 流水，账面上看不出这是套餐赠送。
     *
     * <p>收敛的另一个问题：老实现每次切换都"把旧订阅置 CANCELLED + 插一行新的"，
     * 于是 {@code billing_subscription} 随切换次数线性增长（admin 一个人堆了 19 行），
     * 「我的订阅」表格越点越长。现在**原地改写同一行**：
     * actives 为空时取该 owner 最近的一行来复用，一行都没有才新建。
     * 切换痕迹记在 {@code previousPlanCode / switchCount / lastSwitchedAt} 上。
     *
     * <p>现在的规则：
     * <ol>
     *   <li>所选套餐就是当前生效套餐 → 不改订阅行、不赠送，直接返回；</li>
     *   <li>换成别的套餐 → **就地改写**该行（planCode / startedAt / expiresAt），不新增行；</li>
     *   <li>赠送积分只在该套餐**首次**订阅时发放；取消后再订阅、来回切换都不再发。</li>
     * </ol>
     *
     * <p>判重依据是账本里有没有该套餐的 {@code PLAN_GRANT} 流水（见
     * {@link CreditService#findPlanGrant}），**不是订阅表的行或标志位** —— 这正是
     * 订阅行可以安全复用/收敛的前提：积分幂等与订阅行的增减完全解耦。
     * 整段方法在一个事务里，并先对用户行加悲观写锁，避免并发双击两个请求
     * 都读到"没领过"而双双发放。
     */
    @PostMapping("/subscriptions")
    @Transactional
    public Map<String, Object> subscribe(@RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        String userId = CurrentUser.requireId();
        String code = str(body, "planCode");
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("planCode 不能为空");
        }
        BillingPlan plan = planRepo.findByCode(code).orElseThrow(
                () -> new IllegalArgumentException("套餐不存在: " + code));
        if (!plan.isEnabled()) {
            throw new IllegalStateException("该套餐已下架: " + code);
        }

        // 先锁用户行：把同一用户的并发订阅串行化，让下面的「查—判—发」变成原子操作
        userRepo.findByIdForUpdate(userId).orElseThrow(
                () -> new IllegalArgumentException("用户不存在: " + userId));

        List<BillingSubscription> actives = subRepo.findByOwnerIdAndOwnerTypeAndStatus(
                userId, BillingSubscription.OwnerType.USER.name(),
                BillingSubscription.Status.ACTIVE.name());

        // ① 已是当前套餐：不churn订阅行、不赠送，直接返回（重复点击是幂等 no-op）
        for (BillingSubscription cur : actives) {
            if (plan.getCode().equals(cur.getPlanCode())) {
                Map<String, Object> same = new LinkedHashMap<>();
                same.put("subscription", subView(cur));
                same.put("creditsGranted", 0L);
                same.put("granted", false);
                same.put("reused", true);
                same.put("alreadyCurrent", true);
                same.put("balanceAfter", creditService.balanceOf(userId));
                same.put("note", "「" + plan.getName() + "」已是当前套餐，未重复订阅、未重复赠送");
                return same;
            }
        }

        // ② 首赠幂等：该套餐此前领过就不再发
        var claimed = creditService.findPlanGrant(userId, plan.getCode(), plan.getName());
        boolean grantAllowed = claimed.isEmpty();

        // ③ ★ 原地复用同一行（不再"取消旧行 + 插新行"，否则行数随切换次数线性增长）。
        //    优先复用 ACTIVE 行；一条 ACTIVE 都没有（刚取消过 / 只剩历史行）时，
        //    取最近创建的那一行来改写；真正一行都没有才新建。
        Instant now = Instant.now();
        // 历史遗留可能留下多条 ACTIVE（老实现每切一次留一行）。按"最新优先"排序，
        // 让**复用的到底是哪一行**变成确定且可预期的（此时另外几条下面会被收敛掉）。
        actives.sort(Comparator.comparing(BillingSubscription::getCreatedAt,
                Comparator.nullsFirst(Comparator.naturalOrder())).reversed());
        BillingSubscription sub = actives.isEmpty()
                ? subRepo.findByOwnerIdAndOwnerTypeOrderByCreatedAtDesc(
                        userId, BillingSubscription.OwnerType.USER.name())
                    .stream().findFirst().orElse(null)
                : actives.get(0);
        boolean created = sub == null;
        int superseded = 0;
        if (created) {
            sub = new BillingSubscription();
            sub.setOwnerId(userId);
            sub.setOwnerType(BillingSubscription.OwnerType.USER.name());
            sub.setSwitchCount(0);
        } else {
            // 多余的 ACTIVE 一并收敛，恢复"一个 owner 只有一个生效套餐"
            String subId = sub.getId();
            for (BillingSubscription extra : actives) {
                if (extra.getId().equals(subId)) {
                    continue;
                }
                extra.setStatus(BillingSubscription.Status.CANCELLED.name());
                extra.setCancelled(true);
                extra.setCancelledAt(now);
                subRepo.save(extra);
                superseded++;
            }
            // 取消后重订**同一个** code 不算"切换"，免得把重复提交记成切换次数
            if (!plan.getCode().equals(sub.getPlanCode())) {
                sub.setPreviousPlanCode(sub.getPlanCode());
                sub.setSwitchCount(intOf(sub.getSwitchCount()) + 1);
                sub.setLastSwitchedAt(now);
            }
        }
        sub.setPlanCode(plan.getCode());
        sub.setStatus(BillingSubscription.Status.ACTIVE.name());
        sub.setCancelled(false);
        sub.setCancelledAt(null);
        sub.setStartedAt(now);
        sub.setExpiresAt(now.plus(cycleDays(plan.getCycle()), java.time.temporal.ChronoUnit.DAYS));
        if (sub.getSwitchCount() == null) {
            sub.setSwitchCount(0);
        }
        subRepo.save(sub);

        // ④ 只有首次订阅该套餐才发积分，且必须落 PLAN_GRANT 流水（不能直接改余额）
        //    ★ 赠送积分同样是"凭空发钱"（等价于免费拿钱），必须与充值共用**同一个**模拟支付闸门：
        //      闸门关闭时订阅照常建立，但**不发放**赠送积分，并在响应里明确说明 —— 不许静默照发。
        boolean grantAllowedNow = grantAllowed && simulatedPayment;
        long balanceAfter;
        long granted = 0L;
        if (grantAllowedNow) {
            balanceAfter = creditService.planGrant(
                    userId, plan.getMonthlyCredits(), plan.getCode(), plan.getName());
            granted = plan.getMonthlyCredits();
        } else {
            balanceAfter = creditService.balanceOf(userId);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subscription", subView(sub));
        out.put("creditsGranted", granted);
        out.put("granted", grantAllowedNow);
        out.put("balanceAfter", balanceAfter);
        out.put("firstGrant", grantAllowedNow);
        if (grantAllowedNow) {
            out.put("note", "首月赠送 " + plan.getMonthlyCredits() + " 积分已到账");
        } else if (grantAllowed) {
            // 本应发放、但闸门关着 —— 必须说清楚，别让它看起来像"此前已经领过"
            out.put("grantBlocked", true);
            out.put("grantNote", "本环境未接入真实支付渠道：订阅已建立，但**未发放**首月赠送积分"
                    + "（演示环境用 --drama.billing.simulated-payment=true 显式开启模拟支付）");
        } else {
            out.put("grantNote", "该套餐的赠送积分此前已领取过，本次不再重复发放");
            claimed.ifPresent(t -> {
                out.put("grantedAt", t.getCreatedAt());
                out.put("grantedAmount", t.getAmount());
            });
        }
        // 订阅行是原地复用的：行数恒定，不会随切换次数增长
        out.put("reusedRow", !created);
        out.put("subscriptionCreated", created);
        if (!created) {
            out.put("replaced", 1);
            out.put("replaceNote", "已就地改写当前订阅行（不新增行，一个 owner 只留一条订阅记录）");
        }
        if (superseded > 0) {
            out.put("superseded", superseded);
            out.put("supersededNote", "顺带收敛了 " + superseded + " 条历史遗留的重复生效订阅");
        }
        out.put("switchCount", intOf(sub.getSwitchCount()));
        if (sub.getPreviousPlanCode() != null) {
            out.put("previousPlanCode", sub.getPreviousPlanCode());
            out.put("lastSwitchedAt", sub.getLastSwitchedAt());
        }
        return out;
    }

    /**
     * 各套餐的首赠领取状态。
     *
     * <p>前端用它把「已领过赠送积分」的套餐标出来，避免用户以为切回来还能再拿一次。
     */
    @GetMapping("/subscriptions/plan-grants")
    public Map<String, Object> planGrants() {
        String userId = CurrentUser.requireId();
        List<Map<String, Object>> items = new ArrayList<>();
        List<String> claimedCodes = new ArrayList<>();
        for (BillingPlan p : planRepo.findAll()) {
            var grant = creditService.findPlanGrant(userId, p.getCode(), p.getName());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("planCode", p.getCode());
            m.put("planName", p.getName());
            m.put("monthlyCredits", p.getMonthlyCredits());
            m.put("claimed", grant.isPresent());
            grant.ifPresent(t -> {
                m.put("claimedAt", t.getCreatedAt());
                m.put("grantedAmount", t.getAmount());
            });
            if (grant.isPresent()) {
                claimedCodes.add(p.getCode());
            }
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("claimedPlanCodes", claimedCodes);
        out.put("rule", "每个套餐的赠送积分每用户只发放一次，取消或切换后重新订阅不再重复发放");
        return out;
    }

    /** 取消订阅。 */
    @PostMapping("/subscriptions/{id}/cancel")
    public Map<String, Object> cancelSubscription(@PathVariable String id) {
        CurrentUser.require();
        BillingSubscription sub = subRepo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("订阅不存在: " + id));
        AppUser u = CurrentUser.require();
        if (u.getRole() != AppUser.Role.ADMIN && !u.getId().equals(sub.getOwnerId())) {
            throw new CurrentUser.ForbiddenException("该订阅不属于当前用户");
        }
        sub.setStatus(BillingSubscription.Status.CANCELLED.name());
        sub.setCancelled(true);
        sub.setCancelledAt(Instant.now());
        subRepo.save(sub);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subscription", subView(sub));
        return out;
    }

    // ------------------------------------------------------------------ 积分

    /** 我的积分账户：余额 + 对账。 */
    @GetMapping("/credits")
    public Map<String, Object> credits() {
        String userId = CurrentUser.requireId();
        CreditService.LedgerCheck check = creditService.reconcile(userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("balance", check.balance());
        out.put("totalIn", check.totalIn());
        out.put("totalOut", check.totalOut());
        out.put("expected", check.expected());
        out.put("balanced", check.balanced());
        if (!check.balanced()) {
            out.put("warning", "对账不平：余额与流水累计不一致，说明有人绕过账本改了余额");
        }
        return out;
    }

    /** 积分流水（分页）。 */
    @GetMapping("/credits/transactions")
    public Map<String, Object> transactions(@RequestParam(defaultValue = "50") int limit,
                                            @RequestParam(required = false) String direction) {
        String userId = CurrentUser.requireId();
        int size = Math.max(1, Math.min(limit, 500));
        List<BillingCreditTxn> txns = (direction == null || direction.isBlank())
                ? txnRepo.findByOwnerIdOrderByCreatedAtDesc(userId, PageRequest.of(0, size))
                : txnRepo.findByOwnerIdAndDirection(userId, direction.toUpperCase());

        List<Map<String, Object>> items = new ArrayList<>();
        for (BillingCreditTxn t : txns) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.getId());
            m.put("direction", t.getDirection());
            m.put("reason", t.getReason());
            m.put("amount", t.getAmount());
            m.put("balanceAfter", t.getBalanceAfter());
            m.put("projectId", t.getProjectId());
            m.put("stage", t.getStage());
            m.put("memo", t.getMemo());
            m.put("createdAt", t.getCreatedAt());
            items.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }

    /** 我的阶段消费明细（按能力/工序聚合）——用来回答"钱花在哪一步了"。 */
    @GetMapping("/credits/usage")
    public Map<String, Object> usage(@RequestParam(defaultValue = "30") int days) {
        String userId = CurrentUser.requireId();
        Instant from = Instant.now().minus(days, java.time.temporal.ChronoUnit.DAYS);
        List<BillingStageCharge> charges = chargeRepo.findByUserIdAndCreatedAtGreaterThanEqual(userId, from);

        Map<String, Long> byStage = new TreeMap<>();
        Map<String, Long> byProvider = new TreeMap<>();
        long total = 0;
        for (BillingStageCharge c : charges) {
            byStage.merge(c.getStage() == null ? "UNKNOWN" : c.getStage(), c.getCredits(), Long::sum);
            byProvider.merge(c.getProviderId() == null ? "UNKNOWN" : c.getProviderId(), c.getCredits(), Long::sum);
            total += c.getCredits();
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("windowDays", days);
        out.put("charges", charges.size());
        out.put("creditsTotal", total);
        out.put("byStage", byStage);
        out.put("byProvider", byProvider);
        out.put("hasData", !charges.isEmpty());
        return out;
    }

    /**
     * 充值下单并到账。
     *
     * <p>★ 闸门：本项目的支付通道是**模拟**的（下单即标记 PAID、立即加积分），所以整条链路
     * 只在显式开启 {@code drama.billing.simulated-payment=true} 的环境（演示档）可用。
     * 默认档下**显式失败** —— 否则任何登录用户都能给自己印钱，而且因为走的是正规
     * {@code topUp()} 入口、落了正规流水，**账本对账仍然平**，从账面上完全看不出来。
     */
    @PostMapping("/credits/topup")
    public Map<String, Object> topup(@RequestBody Map<String, Object> body) {
        String userId = CurrentUser.requireId();
        requireSimulatedPayment("充值到账");

        long credits = longOf(body, "credits", 0);
        if (credits <= 0) {
            throw new IllegalArgumentException("充值积分数必须为正数");
        }
        if (credits > maxTopupCredits) {
            throw new IllegalArgumentException("单笔充值不得超过 " + maxTopupCredits
                    + " 积分（收到 " + credits + "）；上限由 drama.billing.max-topup-credits 配置");
        }

        BillingTopupOrder order = new BillingTopupOrder();
        order.setUserId(userId);
        order.setCredits(credits);
        // ★ 记账金额一律由服务端按积分单价推导，**不接受客户端指定**：
        //   否则可以"充 10000 积分、只记 1 分钱"，收入看板随即失真。
        order.setAmountCents(Math.multiplyExact(credits, 100L));
        order.setChannel(str(body, "channel") != null ? str(body, "channel") : "mock");
        order.setStatus(BillingTopupOrder.Status.PAID.name());
        order.setPaidAt(Instant.now());
        order.setExternalTxnId("MOCK-" + System.currentTimeMillis());
        topupRepo.save(order);

        long balanceAfter = creditService.topUp(userId, credits, "充值订单 " + order.getId());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order", orderView(order));
        out.put("balanceAfter", balanceAfter);
        return out;
    }

    /**
     * 模拟支付闸门：没显式开启就**明确拒绝**，绝不"看起来成功了其实在印钱"。
     *
     * <p>为什么要在服务端拦而不是靠前端不显示按钮：前端可以绕过，而且演示环境的
     * 按钮天然存在。判据必须是服务端配置。
     */
    private void requireSimulatedPayment(String action) {
        if (!simulatedPayment) {
            throw new IllegalStateException(
                    "本环境未接入真实支付渠道，已拒绝「" + action + "」"
                    + "（演示环境请用 --drama.billing.simulated-payment=true 显式开启模拟通道）");
        }
    }

    /** 我的充值订单。 */
    @GetMapping("/credits/orders")
    public List<Map<String, Object>> orders() {
        String userId = CurrentUser.requireId();
        List<Map<String, Object>> out = new ArrayList<>();
        for (BillingTopupOrder o : topupRepo.findByUserIdOrderByCreatedAtDesc(userId)) {
            out.add(orderView(o));
        }
        return out;
    }

    // ------------------------------------------------------------------ 收入

    /** 平台收入看板（管理员）：按日聚合消费收入。 */
    @GetMapping("/revenue")
    public Map<String, Object> revenue(@RequestParam(defaultValue = "30") int days) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        int window = Math.max(1, Math.min(days, 365));
        Instant from = Instant.now().minus(window, java.time.temporal.ChronoUnit.DAYS);

        List<BillingStageCharge> charges = chargeRepo.findByCreatedAtGreaterThanEqual(from);

        Map<LocalDate, long[]> byDate = new TreeMap<>();
        Map<String, Long> byStage = new TreeMap<>();
        Map<String, Long> byProvider = new TreeMap<>();
        long totalCredits = 0;

        for (BillingStageCharge c : charges) {
            LocalDate d = c.getCreatedAt() == null ? LocalDate.now()
                    : c.getCreatedAt().atZone(ZoneId.systemDefault()).toLocalDate();
            long[] acc = byDate.computeIfAbsent(d, k -> new long[2]);
            acc[0] += c.getCredits();
            acc[1] += c.getCostCents() == null ? 0 : c.getCostCents();
            byStage.merge(c.getStage() == null ? "UNKNOWN" : c.getStage(), c.getCredits(), Long::sum);
            byProvider.merge(c.getProviderId() == null ? "UNKNOWN" : c.getProviderId(), c.getCredits(), Long::sum);
            totalCredits += c.getCredits();
        }

        List<Map<String, Object>> daily = new ArrayList<>();
        for (Map.Entry<LocalDate, long[]> e : byDate.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("date", e.getKey());
            m.put("credits", e.getValue()[0]);
            m.put("costCents", e.getValue()[1]);
            daily.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("windowDays", window);
        out.put("totalCredits", totalCredits);
        // 积分 → 金额：demo 口径 1 积分 = 10 分（0.1 元）
        out.put("creditsToCents", 10);
        out.put("revenueCents", totalCredits * 10);
        out.put("chargeCount", charges.size());
        out.put("daily", daily);
        out.put("byStage", byStage);
        out.put("byProvider", byProvider);
        out.put("hasData", !charges.isEmpty());
        return out;
    }

    /** 供应商费率表（管理员）：每能力每家的成本/积分/分成。 */
    @GetMapping("/revenue/rates")
    public Map<String, Object> rates(@RequestParam(required = false) String providerId) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        List<BillingProviderRate> list = (providerId == null || providerId.isBlank())
                ? rateRepo.findAll()
                : rateRepo.findByProviderId(providerId);

        List<Map<String, Object>> items = new ArrayList<>();
        for (BillingProviderRate r : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.getId());
            m.put("providerId", r.getProviderId());
            m.put("capability", r.getCapability());
            m.put("costCentsPerCall", r.getCostCentsPerCall());
            m.put("creditsPerCall", r.getCreditsPerCall());
            m.put("shareRatioBp", r.getShareRatioBp());
            m.put("currency", r.getCurrency());
            m.put("notes", r.getNotes());
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }

    // ------------------------------------------------------------------ 收益结算

    /** 供应商收益结算：按 period（yyyy-MM）汇总并生成/更新结算单。 */
    @PostMapping("/earnings/settle")
    public Map<String, Object> settle(@RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        String providerId = str(body, "providerId");
        String period = str(body, "period");
        if (providerId == null || providerId.isBlank()) {
            throw new IllegalArgumentException("providerId 不能为空");
        }
        String p = (period == null || period.isBlank())
                ? YearMonth.now().toString() : normalizePeriod(period);

        YearMonth ym = YearMonth.parse(p);
        Instant from = ym.atDay(1).atStartOfDay(ZoneId.systemDefault()).toInstant();
        Instant to = ym.plusMonths(1).atDay(1).atStartOfDay(ZoneId.systemDefault()).toInstant();

        List<BillingStageCharge> charges = chargeRepo.findByCreatedAtGreaterThanEqual(from).stream()
                .filter(c -> providerId.equals(c.getProviderId()))
                .filter(c -> c.getCreatedAt() != null && c.getCreatedAt().isBefore(to))
                .toList();

        long consumedCredits = charges.stream().mapToLong(BillingStageCharge::getCredits).sum();
        long costCents = charges.stream().mapToLong(c -> c.getCostCents() == null ? 0 : c.getCostCents()).sum();

        int shareBp = rateRepo.findByProviderId(providerId).stream()
                .findFirst().map(BillingProviderRate::getShareRatioBp).orElse(0);
        long payableCents = costCents * shareBp / 10000;

        BillingEarningSettlement s = settleRepo.findByProviderIdAndPeriod(providerId, p)
                .orElseGet(BillingEarningSettlement::new);
        s.setProviderId(providerId);
        s.setPeriod(p);
        s.setConsumedCredits(consumedCredits);
        s.setShareRatioBp(shareBp);
        s.setPayableCents(payableCents);
        s.setStatus(BillingEarningSettlement.Status.SETTLED.name());
        s.setSettledAt(Instant.now());
        settleRepo.save(s);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("settlement", settleView(s));
        out.put("chargeCount", charges.size());
        if (shareBp == 0) {
            out.put("note", "该供应商未配置分成比例（shareRatioBp=0），应付款为 0");
        }
        return out;
    }

    /** 结算单列表（管理员）。 */
    @GetMapping("/earnings")
    public Map<String, Object> earnings(@RequestParam(required = false) String providerId,
                                        @RequestParam(required = false) String period) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        List<BillingEarningSettlement> list;
        if (providerId != null && !providerId.isBlank()) {
            list = settleRepo.findByProviderIdOrderByPeriodDesc(providerId);
        } else if (period != null && !period.isBlank()) {
            list = settleRepo.findByPeriod(period);
        } else {
            list = settleRepo.findAll();
        }

        List<Map<String, Object>> items = new ArrayList<>();
        long totalPayable = 0;
        for (BillingEarningSettlement s : list) {
            items.add(settleView(s));
            totalPayable += s.getPayableCents();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        out.put("totalPayableCents", totalPayable);
        return out;
    }

    // ------------------------------------------------------------------ 内部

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

    /**
     * 该 owner 的"当前订阅行"。
     *
     * <p>ACTIVE 优先；没有 ACTIVE 就退回最近创建的一行（可能是刚被取消的那条，
     * 也可能只是历史遗留）。一个 owner 只该有一行，但历史数据里可能有多行，
     * 这里统一按"只认最新/生效的那条"来读，避免把陈年 CANCELLED 行当当前订阅。
     */
    private BillingSubscription currentSubscription(String userId) {
        List<BillingSubscription> actives = subRepo.findByOwnerIdAndOwnerTypeAndStatus(
                userId, BillingSubscription.OwnerType.USER.name(),
                BillingSubscription.Status.ACTIVE.name());
        if (!actives.isEmpty()) {
            return actives.get(0);
        }
        return subRepo.findByOwnerIdAndOwnerTypeOrderByCreatedAtDesc(
                        userId, BillingSubscription.OwnerType.USER.name())
                .stream().findFirst().orElse(null);
    }

    /** 老数据里 {@code switch_count} 可能是 NULL（列是后加的），统一当 0 读。 */
    private static int intOf(Integer v) {
        return v == null ? 0 : v;
    }

    private Map<String, Object> subView(BillingSubscription s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("ownerId", s.getOwnerId());
        m.put("ownerType", s.getOwnerType());
        m.put("planCode", s.getPlanCode());
        m.put("status", s.getStatus());
        m.put("startedAt", s.getStartedAt());
        m.put("expiresAt", s.getExpiresAt());
        m.put("cancelled", s.isCancelled());
        // 切换痕迹：订阅行是原地复用的，这三项是对"不再保留历史行"的补偿
        m.put("previousPlanCode", s.getPreviousPlanCode());
        m.put("switchCount", intOf(s.getSwitchCount()));
        m.put("lastSwitchedAt", s.getLastSwitchedAt());
        if (s.getExpiresAt() != null && s.getExpiresAt().isBefore(Instant.now())
                && BillingSubscription.Status.ACTIVE.name().equals(s.getStatus())) {
            m.put("expired", true);
            m.put("note", "已过期但状态仍为 ACTIVE，建议由定时任务改为 EXPIRED");
        }
        return m;
    }

    private Map<String, Object> orderView(BillingTopupOrder o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.getId());
        m.put("credits", o.getCredits());
        m.put("amountCents", o.getAmountCents());
        m.put("status", o.getStatus());
        m.put("channel", o.getChannel());
        m.put("externalTxnId", o.getExternalTxnId());
        m.put("paidAt", o.getPaidAt());
        m.put("createdAt", o.getCreatedAt());
        return m;
    }

    private Map<String, Object> settleView(BillingEarningSettlement s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("providerId", s.getProviderId());
        m.put("period", s.getPeriod());
        m.put("consumedCredits", s.getConsumedCredits());
        m.put("shareRatioBp", s.getShareRatioBp());
        m.put("payableCents", s.getPayableCents());
        m.put("status", s.getStatus());
        m.put("settledAt", s.getSettledAt());
        return m;
    }

    private long cycleDays(String cycle) {
        if (cycle == null) {
            return 30;
        }
        return switch (cycle) {
            case "MONTHLY" -> 30;
            case "QUARTERLY" -> 90;
            case "YEARLY" -> 365;
            default -> 30;
        };
    }

    private String normalizePeriod(String period) {
        try {
            return YearMonth.parse(period).toString();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("period 格式需为 yyyy-MM，例如 2026-01");
        }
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
}
