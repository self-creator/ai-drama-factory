package com.drama.server.repo;

import com.drama.server.model.entity.DramaEpisode;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface DramaEpisodeRepository extends JpaRepository<DramaEpisode, String> {

    List<DramaEpisode> findByProjectIdOrderByEpisodeNoAsc(String projectId);

    void deleteByProjectId(String projectId);
}
