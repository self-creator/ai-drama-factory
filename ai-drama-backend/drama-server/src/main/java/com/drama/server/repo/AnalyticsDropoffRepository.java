package com.drama.server.repo;

import com.drama.server.model.entity.AnalyticsDropoff;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface AnalyticsDropoffRepository extends JpaRepository<AnalyticsDropoff, String> {

    List<AnalyticsDropoff> findByProjectIdOrderByEpisodeNoAscSceneNoAsc(String projectId);

    List<AnalyticsDropoff> findByProjectIdAndEpisodeNoOrderBySceneNoAsc(String projectId, int episodeNo);

    /** 清掉某项目的逐场流失 —— 与快照同一次"先删后插"，口径必须一起换。 */
    @Modifying
    @Transactional
    @Query("delete from AnalyticsDropoff d where d.projectId = :projectId")
    int deleteByProjectId(@Param("projectId") String projectId);

    @Query("select distinct d.providerId from AnalyticsDropoff d where d.projectId = :projectId")
    List<String> distinctProviderIdsOfProject(@Param("projectId") String projectId);
}
