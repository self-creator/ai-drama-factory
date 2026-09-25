package com.drama.server.event.listener;

import com.drama.server.event.DramaEvents;
import com.drama.server.model.entity.TaskLog;
import com.drama.server.progress.StageProgressService;
import com.drama.server.repo.TaskLogRepository;
import jakarta.annotation.PostConstruct;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 日志落库监听器。
 *
 * <p>独立挂载是刻意的：换 Kafka/RocketMQ 或加实时推送时，动的是发布点或本类，
 * 业务代码一行不改。
 *
 * <p>也负责接住 {@link StageProgressService} 的落库出口——进度用专用 PROGRESS 级别，
 * 与 INFO 的"完成"在级别上就分开。
 */
@Component
public class LogListener {

    private final TaskLogRepository logRepo;
    private final StageProgressService progressService;

    public LogListener(TaskLogRepository logRepo, StageProgressService progressService) {
        this.logRepo = logRepo;
        this.progressService = progressService;
    }

    @PostConstruct
    void wireProgressSink() {
        // 进度服务不反向依赖持久层：出口由这里注入
        progressService.setFlushSink((projectId, stage, message, queuePos, waitedMs) -> {
            TaskLog log = new TaskLog();
            log.setProjectId(projectId);
            log.setStage(stage == null ? null : stage.name());
            log.setLevel(TaskLog.LEVEL_PROGRESS);
            log.setMessage(message);
            log.setQueuePos(queuePos);
            log.setWaitedMs(waitedMs);
            logRepo.save(log);
        });
    }

    @EventListener
    public void onStageStarted(DramaEvents.StageStarted e) {
        append(e.projectId(), e.stage().name(), TaskLog.LEVEL_INFO,
                "阶段[" + e.stage().displayName() + "]开始", null);
    }

    @EventListener
    public void onStageCompleted(DramaEvents.StageCompleted e) {
        append(e.projectId(), e.stage().name(), TaskLog.LEVEL_INFO,
                "阶段[" + e.stage().displayName() + "]完成: provider=" + e.providerId()
                        + ", " + e.summary(), e.providerId());
    }

    @EventListener
    public void onStageFailed(DramaEvents.StageFailed e) {
        // 熔断与业务失败都是 ERROR：这类问题必须是"可见、可重试"的，
        // 静默降级（INFO）正是 §1.2 长期没人发现的原因
        append(e.projectId(), e.stage() == null ? null : e.stage().name(), TaskLog.LEVEL_ERROR,
                e.errorMessage(), null);
    }

    @EventListener
    public void onMediaProduced(DramaEvents.MediaProduced e) {
        append(e.projectId(), null, TaskLog.LEVEL_INFO,
                "媒体产出: " + e.assetType() + " " + e.uri() + "（" + e.sizeBytes() + " 字节）", null);
    }

    @EventListener
    public void onDramaFinished(DramaEvents.DramaFinished e) {
        String msg = e.lastError() == null
                ? "整剧生产完成（" + e.status() + "）"
                : "整剧停止（" + e.status() + "）: " + e.lastError();
        append(e.projectId(), null, TaskLog.LEVEL_INFO, msg, null);
    }

    @EventListener
    public void onDistributionSucceeded(DramaEvents.DistributionSucceeded e) {
        append(e.projectId(), null, TaskLog.LEVEL_INFO,
                "分发成功: " + e.platformId() + " → " + e.externalId(), null);
    }

    @EventListener
    public void onDistributionFailed(DramaEvents.DistributionFailed e) {
        append(e.projectId(), null, TaskLog.LEVEL_ERROR,
                "分发失败: " + e.platformId() + " — " + e.error(), null);
    }

    private void append(String projectId, String stage, String level, String message, String providerId) {
        if (projectId == null) {
            return;
        }
        TaskLog log = new TaskLog();
        log.setProjectId(projectId);
        log.setStage(stage);
        log.setLevel(level);
        log.setMessage(message);
        log.setProviderId(providerId);
        logRepo.save(log);
    }
}
