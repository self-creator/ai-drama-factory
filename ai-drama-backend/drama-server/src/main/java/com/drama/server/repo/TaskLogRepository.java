package com.drama.server.repo;

import com.drama.server.model.entity.TaskLog;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface TaskLogRepository extends JpaRepository<TaskLog, String> {

    List<TaskLog> findByProjectIdOrderByCreatedAtAsc(String projectId);

    List<TaskLog> findByProjectIdOrderByCreatedAtDesc(String projectId, Pageable pageable);

    /** 进度端点只取 PROGRESS 级，不掺"完成"日志。 */
    List<TaskLog> findByProjectIdAndLevelOrderByCreatedAtDesc(String projectId, String level);

    long countByProjectIdAndLevel(String projectId, String level);

    void deleteByProjectId(String projectId);
}
