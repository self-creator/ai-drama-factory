package com.drama.server.event.listener;

import com.drama.server.event.DramaEvents;
import com.drama.server.model.entity.AppNotification;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.repo.AppNotificationRepository;
import com.drama.server.repo.DramaProjectRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 状态回写 / 通知 / 预算告警监听器。
 *
 * <p>合在一起是因为它们都只依赖事件里已有的字段，且都只写"通知与汇总"这类非关键路径数据
 * ——即使写失败也不该影响生产。所以每个方法都 try 兜底。
 */
@Component
public class NotificationListener {

    private static final Logger log = LoggerFactory.getLogger(NotificationListener.class);

    private final AppNotificationRepository noticeRepo;
    private final DramaProjectRepository projectRepo;

    /**
     * 预算告警水位：**同一次余额下滑只告警一次**。
     *
     * <p>不加这个的话，每扣一笔都会刷一条"余额不足"——扣 20 次视频就是 20 条通知。
     * 只在"重新充上去了又掉下来"时才再次告警。
     */
    private final java.util.Map<String, Boolean> alertFired = new ConcurrentHashMap<>();

    public NotificationListener(AppNotificationRepository noticeRepo, DramaProjectRepository projectRepo) {
        this.noticeRepo = noticeRepo;
        this.projectRepo = projectRepo;
    }

    @EventListener
    public void onCreditsCharged(DramaEvents.CreditsCharged e) {
        try {
            // creditsConsumed 是计费域只读汇总
            projectRepo.findById(e.projectId()).ifPresent(p -> {
                p.setCreditsConsumed(p.getCreditsConsumed() + e.credits());
                projectRepo.save(p);
            });
        } catch (RuntimeException ex) {
            log.warn("[listener] 回写 creditsConsumed 失败: {}", ex.getMessage());
        }
    }

    @EventListener
    public void onBudgetAlert(DramaEvents.BudgetAlert e) {
        try {
            String key = e.userId();
            boolean already = Boolean.TRUE.equals(alertFired.putIfAbsent(key, Boolean.TRUE));
            if (already) {
                return;
            }
            AppNotification n = new AppNotification();
            n.setUserId(e.userId());
            n.setLevel(AppNotification.Level.WARN.name());
            n.setTitle("算力预算告警");
            n.setBody("当前积分余额 " + e.balance() + "，已低于告警阈值 " + e.threshold()
                    + "。余额耗尽后产线会在阶段边界停机，请及时充值或联系管理员发放积分。");
            n.setRefId(e.projectId());
            noticeRepo.save(n);
            log.warn("[listener] 预算告警已发出：用户 {} 余额 {} < 阈值 {}",
                    e.userId(), e.balance(), e.threshold());
        } catch (RuntimeException ex) {
            log.warn("[listener] 预算告警落库失败: {}", ex.getMessage());
        }
    }

    /** 充值/发放后清掉告警水位：下次再掉下来应当重新告警。 */
    @EventListener
    public void onDramaFinished(DramaEvents.DramaFinished e) {
        try {
            if (DramaProject.Status.COMPLETED.name().equals(e.status())) {
                AppNotification n = new AppNotification();
                n.setUserId(ownerOf(e.projectId()));
                n.setLevel(AppNotification.Level.INFO.name());
                n.setTitle("整剧生产完成");
                n.setBody("项目已完成全部 11 道工序，可前往导出成片或多平台分发。");
                n.setRefId(e.projectId());
                noticeRepo.save(n);
            } else {
                AppNotification n = new AppNotification();
                n.setUserId(ownerOf(e.projectId()));
                n.setLevel(AppNotification.Level.ERROR.name());
                n.setTitle("生产已停止");
                n.setBody("项目停止于 " + e.status() + "：" + e.lastError());
                n.setRefId(e.projectId());
                noticeRepo.save(n);
            }
        } catch (RuntimeException ex) {
            log.warn("[listener] 终态通知落库失败: {}", ex.getMessage());
        }
    }

    @EventListener
    public void onInsufficientCredits(DramaEvents.InsufficientCredits e) {
        try {
            AppNotification n = new AppNotification();
            n.setUserId(e.userId());
            n.setLevel(AppNotification.Level.WARN.name());
            n.setTitle("产线因余额不足停机");
            n.setBody("阶段[" + e.stage().displayName() + "]未启动：余额 " + e.balance()
                    + " 低于门槛 " + e.required() + "。充值后可从失败阶段重试续跑。");
            n.setRefId(e.projectId());
            noticeRepo.save(n);
        } catch (RuntimeException ex) {
            log.warn("[listener] 欠费通知落库失败: {}", ex.getMessage());
        }
    }

    /** 小说直通产线（NovelDirect）关键节点：终态/里程碑通知。 */
    @EventListener
    public void onNovelDirectStatus(DramaEvents.NovelDirectStatus e) {
        try {
            if (e.userId() == null || e.status() == null) {
                return;
            }
            AppNotification n = new AppNotification();
            n.setUserId(e.userId());
            n.setLevel(levelOf(e.status()));
            n.setTitle(titleOf(e.status()) + "：" + (e.title() == null ? "" : e.title()));
            n.setBody(e.detail() == null ? "" : e.detail());
            n.setRefId(e.projectId() == null ? null : String.valueOf(e.projectId()));
            noticeRepo.save(n);
        } catch (RuntimeException ex) {
            log.warn("[listener] 直通产线通知落库失败: {}", ex.getMessage());
        }
    }

    private String levelOf(String status) {
        return switch (status) {
            case "PRODUCTION_FAILED", "FAILED" -> AppNotification.Level.ERROR.name();
            default -> AppNotification.Level.INFO.name();
        };
    }

    private String titleOf(String status) {
        return switch (status) {
            case "DONE" -> "分镜完成";
            case "ASSETS_DONE" -> "素材完成";
            case "PRODUCTION_DONE" -> "成片完成";
            case "PRODUCTION_FAILED" -> "成片失败";
            case "FAILED" -> "生产失败";
            default -> "状态更新";
        };
    }

    /** 充值后复位告警水位。 */
    public void resetAlertWatermark(String userId) {
        alertFired.remove(userId);
    }

    private String ownerOf(String projectId) {
        return projectRepo.findById(projectId).map(DramaProject::getOwnerId).orElse(null);
    }
}
