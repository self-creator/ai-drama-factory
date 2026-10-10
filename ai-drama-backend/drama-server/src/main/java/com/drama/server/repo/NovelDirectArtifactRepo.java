package com.drama.server.repo;

import com.drama.server.model.entity.NovelDirectArtifact;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/** 产出资产记录仓储（2026-10-11）。 */
public interface NovelDirectArtifactRepo extends JpaRepository<NovelDirectArtifact, Long> {

    /** 按项目查全部产出，按环节→shot→文件名排序。 */
    List<NovelDirectArtifact> findByProjectIdOrderByStageAscShotIdAscFileNameAsc(Long projectId);

    /** 找同项目同路径的记录（upsert 判重用）。 */
    Optional<NovelDirectArtifact> findByProjectIdAndFilePath(Long projectId, String filePath);

    /** 删除某项目的全部产出记录（删项目时级联清理）。 */
    @Transactional
    void deleteByProjectId(Long projectId);
}
