package com.drama.server.service;

import com.drama.server.model.entity.NovelDirectProject;
import com.drama.server.repo.NovelDirectRepo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 小说直通任务的启动自愈（2026-10-11）：把遗留的 RUNNING 状态收敛为 FAILED。
 *
 * <p>为什么必须做：{@code NovelDirectService} 用后台单线程 {@code worker} 跑编剧/分镜/
 * 素材/出片，进程被强杀时（kill/taskkill/重启）worker 线程直接终止，{@code try-catch}
 * 根本来不及执行 ⇒ 项目停在 RUNNING。而这些状态的入口（{@code generateAssets}、
 * {@code rerun}）都拒绝 RUNNING，只接受终态 ⇒ <b>项目永久卡死，只能手改库</b>。
 *
 * <p>这是 {@link OrphanRunRecovery}（旧 {@code DramaProject} 域）的对称补丁——
 * 之前只修了剧目域，小说直通域原样敞着（R5：门禁覆盖面 = 你想到的域，不是系统里的域）。
 * 收敛为 {@code FAILED} 后：素材可经 {@code rerun("assets")} / {@code generateAssets}
 * 重出，分镜/编剧同理；已落盘的资产/产物会复用，不会白丢。
 *
 * <p>{@code @Order(15)}：与 {@link OrphanRunRecovery} 同阶段（都在 DataSeeder(10) 之后、
 * PluginRegistry(20) 之前），处理的是不同实体、互不干扰。
 */
@Component
public class NovelDirectRecovery {

    private static final Logger log = LoggerFactory.getLogger(NovelDirectRecovery.class);

    private final NovelDirectRepo repo;

    public NovelDirectRecovery(NovelDirectRepo repo) {
        this.repo = repo;
    }

    @EventListener(ApplicationReadyEvent.class)
    @org.springframework.core.annotation.Order(15)
    public void recover() {
        List<NovelDirectProject> orphans = repo.findByStatusIn(new ArrayList<>(NovelDirectProject.RUNNING));
        if (orphans.isEmpty()) {
            log.info("[novel-direct-recovery] 无遗留 RUNNING 任务");
            return;
        }
        for (NovelDirectProject p : orphans) {
            NovelDirectProject.Status old = p.getStatus();
            String msg = "启动自愈：上次运行进程被终止，任务停留在 " + old.name()
                    + " 已收敛为 FAILED。可从该阶段重试，已生成资产会复用。";
            p.setStatus(NovelDirectProject.Status.FAILED);
            p.setErrorMsg(msg);
            repo.save(p);
            log.warn("[novel-direct-recovery] 任务 {} 由 {} 收敛为 FAILED", p.getId(), old.name());
        }
        log.warn("[novel-direct-recovery] 共收敛 {} 个遗留 RUNNING 任务，现均可在界面上重试", orphans.size());
    }
}
