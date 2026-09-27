package com.drama.server.web;

import com.drama.server.billing.entity.BillingCreditTxn;
import com.drama.server.billing.entity.BillingSubscription;
import com.drama.server.billing.repo.BillingCreditTxnRepository;
import com.drama.server.billing.repo.BillingSubscriptionRepository;
import com.drama.server.distribution.DistributionService;
import com.drama.server.model.entity.AppUser;
import com.drama.server.model.entity.DistributionRecord;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.repo.AppNotificationRepository;
import com.drama.server.repo.AppUserRepository;
import com.drama.server.repo.DramaProjectRepository;
import com.drama.server.repo.MarketOwnObservationRepository;
import com.drama.server.security.CurrentUser;
import com.drama.server.service.DramaService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 个人工作台（UP 域）：概览 / 我的项目 / 最近活动 / 预算设置 / 未读通知数。
 *
 * <p>这是首页的**一次请求拿全**接口。刻意做成单个聚合端点而不是让前端并发打 6 个 API：
 * 首页是首屏，每个额外的往返都会让"打开就得等"更明显。
 */
@RestController
@RequestMapping("/api/workspace")
public class WorkspaceController {

    private final DramaProjectRepository projectRepo;
    private final AppUserRepository userRepo;
    private final AppNotificationRepository noticeRepo;
    private final BillingCreditTxnRepository txnRepo;
    private final BillingSubscriptionRepository subRepo;
    private final MarketOwnObservationRepository ownRepo;
    private final DramaService dramaService;
    private final DistributionService distributionService;

    public WorkspaceController(DramaProjectRepository projectRepo, AppUserRepository userRepo,
                               AppNotificationRepository noticeRepo, BillingCreditTxnRepository txnRepo,
                               BillingSubscriptionRepository subRepo,
                               MarketOwnObservationRepository ownRepo,
                               DramaService dramaService, DistributionService distributionService) {
        this.projectRepo = projectRepo;
        this.userRepo = userRepo;
        this.noticeRepo = noticeRepo;
        this.txnRepo = txnRepo;
        this.subRepo = subRepo;
        this.ownRepo = ownRepo;
        this.dramaService = dramaService;
        this.distributionService = distributionService;
    }

    /** 工作台概览：项目统计 + 积分 + 配额 + 未读通知。 */
    @GetMapping("/overview")
    public Map<String, Object> overview() {
        AppUser u = CurrentUser.require();
        boolean admin = u.getRole() == AppUser.Role.ADMIN;
        List<DramaProject> mine = dramaService.list(u.getId(), admin);

        long running = mine.stream().filter(p -> p.getStatus() == DramaProject.Status.RUNNING).count();
        long completed = mine.stream().filter(p -> p.getStatus() == DramaProject.Status.COMPLETED).count();
        long failed = mine.stream().filter(p -> p.getStatus() == DramaProject.Status.FAILED
                || p.getStatus() == DramaProject.Status.SUSPENDED_INSUFFICIENT_CREDITS).count();
        long creditsConsumed = mine.stream().mapToLong(DramaProject::getCreditsConsumed).sum();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user", profile(u));

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("totalProjects", mine.size());
        stats.put("running", running);
        stats.put("completed", completed);
        stats.put("failedOrSuspended", failed);
        stats.put("creditsConsumed", creditsConsumed);
        stats.put("unreadNotices", noticeRepo.countByUserIdAndReadFalse(u.getId()));
        out.put("stats", stats);

        // 配额：由当前有效订阅决定；没有订阅则用"不限"语义，而不是假的数字。
        // ★ 不能用 null 表达"不限"：全局 non_null 序列化会把 null 值的键整个丢掉
        //   （application.yml:30），前端连"有这个字段但为空"都看不到。
        //   这里改用 空串占位 + 显式 unlimited 布尔，让"不限"成为可判定的状态。
        Map<String, Object> quota = new LinkedHashMap<>();
        BillingSubscription sub = activeSubscription(u.getId());
        if (sub != null) {
            quota.put("planCode", sub.getPlanCode());
            quota.put("expiresAt", sub.getExpiresAt());
            quota.put("subscriptionId", sub.getId());
            quota.put("unlimited", false);
        } else {
            quota.put("planCode", "");
            quota.put("expiresAt", "");
            quota.put("unlimited", true);
            quota.put("note", "无生效套餐，按积分余额逐阶段计费");
        }
        out.put("quota", quota);
        return out;
    }

    /** 我的项目（简洁列表）。 */
    @GetMapping("/projects")
    public List<Map<String, Object>> projects() {
        AppUser u = CurrentUser.require();
        boolean admin = u.getRole() == AppUser.Role.ADMIN;
        List<Map<String, Object>> out = new ArrayList<>();
        for (DramaProject p : dramaService.list(u.getId(), admin)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.getId());
            m.put("title", p.getTitle());
            m.put("theme", p.getTheme());
            m.put("status", p.getStatus().name());
            m.put("currentStage", p.getCurrentStage());
            m.put("episodeCount", p.getEpisodeCount());
            m.put("creditsConsumed", p.getCreditsConsumed());
            m.put("createdAt", p.getCreatedAt());
            m.put("finishedAt", p.getFinishedAt());
            out.add(m);
        }
        return out;
    }

    /**
     * 最近活动流：合并"积分流水 + 分发记录 + 自有观察"三类事件，按时间倒序。
     *
     * <p>合并而不是分三个 Tab：用户关心的是"最近发生了什么"，
     * 而不是"这笔事属于哪张表"。
     */
    @GetMapping("/activity")
    public List<Map<String, Object>> activity() {
        AppUser u = CurrentUser.require();

        List<Map<String, Object>> feed = new ArrayList<>();

        for (BillingCreditTxn t : txnRepo.findByOwnerIdOrderByCreatedAtDesc(u.getId())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", BillingCreditTxn.Direction.IN.name().equals(t.getDirection())
                    ? "CREDITS_IN" : "CREDITS_OUT");
            m.put("at", t.getCreatedAt());
            m.put("title", "CREDITS".equalsIgnoreCase(t.getReason())
                    ? "阶段扣费" : reasonLabel(t.getReason()));
            m.put("detail", t.getMemo());
            m.put("amount", t.getAmount());
            m.put("direction", t.getDirection());
            m.put("balanceAfter", t.getBalanceAfter());
            m.put("projectId", t.getProjectId());
            feed.add(m);
        }

        for (DramaProject p : dramaService.list(u.getId(), u.getRole() == AppUser.Role.ADMIN)) {
            for (DistributionRecord r : distributionService.recordsOf(p.getId())) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("type", "DISTRIBUTION");
                m.put("at", r.getUpdatedAt() != null ? r.getUpdatedAt() : r.getCreatedAt());
                m.put("title", "分发到 " + r.getPlatformId());
                m.put("detail", r.getStatus() + (r.getLastError() == null ? "" : " · " + r.getLastError()));
                m.put("status", r.getStatus());
                m.put("permalink", r.getPermalink());
                m.put("projectId", p.getId());
                feed.add(m);
            }
        }

        feed.sort((a, b) -> {
            Comparable<Object> ca = comparable(a.get("at"));
            Comparable<Object> cb = comparable(b.get("at"));
            if (ca == null && cb == null) {
                return 0;
            }
            if (ca == null) {
                return 1;
            }
            if (cb == null) {
                return -1;
            }
            return cb.compareTo(ca);
        });

        return feed.size() > 100 ? feed.subList(0, 100) : feed;
    }

    /** 更新预算告警阈值与显示名。 */
    @PutMapping("/settings")
    public Map<String, Object> settings(@RequestBody Map<String, Object> body) {
        AppUser u = CurrentUser.require();
        AppUser fresh = userRepo.findById(u.getId()).orElseThrow(
                () -> new IllegalArgumentException("用户不存在"));

        Object threshold = body.get("budgetAlertThreshold");
        if (threshold != null) {
            Long value = threshold instanceof Number n ? n.longValue()
                    : parseLongOrNull(String.valueOf(threshold));
            if (value != null && value < 0) {
                throw new IllegalArgumentException("预算阈值不能为负数");
            }
            fresh.setBudgetAlertThreshold(value);
        }
        Object displayName = body.get("displayName");
        if (displayName != null && !String.valueOf(displayName).isBlank()) {
            fresh.setDisplayName(String.valueOf(displayName));
        }
        userRepo.save(fresh);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user", profile(fresh));
        out.put("note", fresh.getBudgetAlertThreshold() == null
                ? "已关闭预算告警（阈值为空）"
                : "余额低于 " + fresh.getBudgetAlertThreshold() + " 时告警");
        return out;
    }

    private BillingSubscription activeSubscription(String userId) {
        return subRepo.findByOwnerIdAndOwnerTypeAndStatus(
                        userId, BillingSubscription.OwnerType.USER.name(),
                        BillingSubscription.Status.ACTIVE.name())
                .stream().findFirst().orElse(null);
    }

    private Map<String, Object> profile(AppUser u) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", u.getId());
        out.put("username", u.getUsername());
        out.put("displayName", u.getDisplayName());
        out.put("role", u.getRole().name());
        out.put("teamId", u.getTeamId());
        out.put("credits", u.getCredits());
        out.put("budgetAlertThreshold", u.getBudgetAlertThreshold());
        out.put("ownObservations", ownRepo.countByProjectId(u.getId()));
        return out;
    }

    private String reasonLabel(String reason) {
        if (reason == null) {
            return "积分变动";
        }
        return switch (reason) {
            case "TOPUP" -> "积分充值";
            case "PLAN_GRANT" -> "套餐赠送";
            case "ADMIN_GRANT" -> "管理员发放";
            case "STAGE_CHARGE" -> "阶段扣费";
            case "REFUND" -> "退款";
            case "ADJUST" -> "人工调整";
            default -> reason;
        };
    }

    @SuppressWarnings("unchecked")
    private Comparable<Object> comparable(Object o) {
        return o instanceof Comparable ? (Comparable<Object>) o : null;
    }

    private Long parseLongOrNull(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("预算阈值必须是整数: " + s);
        }
    }

    private String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }
}
