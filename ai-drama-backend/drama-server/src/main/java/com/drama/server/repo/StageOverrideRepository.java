package com.drama.server.repo;

import com.drama.server.model.entity.StageOverride;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface StageOverrideRepository extends JpaRepository<StageOverride, String> {

    List<StageOverride> findByProjectIdOrderByStageAscEpisodeNoAscSceneNoAsc(String projectId);

    List<StageOverride> findByProjectIdAndStageOrderByEpisodeNoAscSceneNoAsc(String projectId, String stage);

    Optional<StageOverride> findByProjectIdAndStageAndEpisodeNoAndSceneNo(
            String projectId, String stage, int episodeNo, int sceneNo);

    long countByProjectId(String projectId);

    void deleteByProjectId(String projectId);

    void deleteByProjectIdAndStage(String projectId, String stage);
}
