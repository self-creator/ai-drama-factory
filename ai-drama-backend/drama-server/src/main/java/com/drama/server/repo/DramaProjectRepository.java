package com.drama.server.repo;

import com.drama.server.model.entity.DramaProject;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface DramaProjectRepository extends JpaRepository<DramaProject, String> {

    List<DramaProject> findByStatus(DramaProject.Status status);

    /** 启动自愈用：进程被杀后遗留的 RUNNING 项目。 */
    List<DramaProject> findByStatusIn(List<DramaProject.Status> statuses);

    Page<DramaProject> findByOwnerIdOrderByCreatedAtDesc(String ownerId, Pageable pageable);

    Page<DramaProject> findAllByOrderByCreatedAtDesc(Pageable pageable);

    List<DramaProject> findByTeamId(String teamId);
}
