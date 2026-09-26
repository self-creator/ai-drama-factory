package com.drama.server.service;

import com.drama.server.event.DramaEvents;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.repo.DramaProjectRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 启动自愈：把遗留的 {@code RUNNING} 收敛为 {@code FAILED}（复盘 §2.8）。
 *
 * <p>为什么必须做：进程被杀后项目停在 RUNNING，而 {@code start()} 拒绝 RUNNING、
 * 界面只在 FAILED 才给重试入口 ⇒ **这个项目再也跑不起来**，只能手改库。
 * 这不是"脏数据"，是**永久卡死**。
 *
 * <p>{@code @Order(15)}：排在 {@code DataSeeder(10)} 之后、{@code PluginRegistry(20)} 之前。
 * 先把项目状态收敛成终态，后面任何"按状态推导"的启动动作（如 demo 数据补齐）看到的
 * 才是一致的快照，而不是一堆半截的 RUNNING。
 */
@Component
public class OrphanRunRecovery {

    private static final Logger log = LoggerFactory.getLogger(OrphanRunRecovery.class);

    private final DramaProjectRepository projectRepo;
    private final ApplicationEventPublisher events;

    public OrphanRunRecovery(DramaProjectRepository projectRepo, ApplicationEventPublisher events) {
        this.projectRepo = projectRepo;
        this.events = events;
    }

    @EventListener(ApplicationReadyEvent.class)
    @org.springframework.core.annotation.Order(15)
    public void recover() {
        List<DramaProject> orphans = projectRepo.findByStatusIn(List.of(DramaProject.Status.RUNNING));
        if (orphans.isEmpty()) {
            log.info("[recovery] 无遗留 RUNNING 项目");
            return;
        }
        for (DramaProject p : orphans) {
            String stage = p.getCurrentStage() == null ? "未知" : p.getCurrentStage();
            String msg = "启动自愈：上次运行进程被终止，项目停留在 RUNNING（阶段 " + stage
                    + "）已收敛为 FAILED。可从该阶段重试，已生成资产会复用。";
            p.setStatus(DramaProject.Status.FAILED);
            p.setLastError(msg);
            projectRepo.save(p);
            events.publishEvent(new DramaEvents.DramaFinished(p.getId(),
                    DramaProject.Status.FAILED.name(), msg));
            log.warn("[recovery] 项目 {} 由 RUNNING 收敛为 FAILED（阶段 {}）", p.getId(), stage);
        }
        log.warn("[recovery] 共收敛 {} 个遗留 RUNNING 项目，现均可在界面上重试", orphans.size());
    }
}
