package com.drama.server.repo;

import com.drama.server.model.entity.DramaScene;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface DramaSceneRepository extends JpaRepository<DramaScene, String> {

    List<DramaScene> findByEpisodeIdOrderBySceneNoAsc(String episodeId);

    List<DramaScene> findByProjectIdOrderByEpisodeNoAscSceneNoAsc(String projectId);

    void deleteByProjectId(String projectId);

    void deleteByEpisodeId(String episodeId);
}
