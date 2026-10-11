package com.drama.server.repo;

import com.drama.server.model.entity.NovelDirectProject;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/** 小说直通项目仓储。 */
public interface NovelDirectRepo extends JpaRepository<NovelDirectProject, Long> {

    /** 按归属用户分页（非 ADMIN 的 list 过滤用；2026-10-11 越权修复）。 */
    Page<NovelDirectProject> findByOwnerId(String ownerId, Pageable pageable);

    /** 按状态批量取（启动自愈收敛 RUNNING 用；2026-10-11 孤儿恢复修复）。 */
    List<NovelDirectProject> findByStatusIn(List<NovelDirectProject.Status> statuses);
}
