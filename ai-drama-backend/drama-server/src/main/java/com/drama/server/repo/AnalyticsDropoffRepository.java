package com.drama.server.repo;

import com.drama.server.model.entity.AnalyticsDropoff;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AnalyticsDropoffRepository extends JpaRepository<AnalyticsDropoff, String> {

    List<AnalyticsDropoff> findByProjectIdOrderByEpisodeNoAscSceneNoAsc(String projectId);

    List<AnalyticsDropoff> findByProjectIdAndEpisodeNoOrderBySceneNoAsc(String projectId, int episodeNo);

    void deleteByProjectId(String projectId);
}
