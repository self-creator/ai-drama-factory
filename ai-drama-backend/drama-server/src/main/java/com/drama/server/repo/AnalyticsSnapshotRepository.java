package com.drama.server.repo;

import com.drama.server.model.entity.AnalyticsSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;

public interface AnalyticsSnapshotRepository extends JpaRepository<AnalyticsSnapshot, String> {

    List<AnalyticsSnapshot> findByProjectIdOrderByStatDateAsc(String projectId);

    List<AnalyticsSnapshot> findByProjectIdAndStatDateGreaterThanEqualOrderByStatDateAsc(String projectId,
                                                                                        LocalDate from);

    List<AnalyticsSnapshot> findByStatDateGreaterThanEqual(LocalDate from);

    List<AnalyticsSnapshot> findByPlatformAndStatDateGreaterThanEqual(String platform, LocalDate from);

    long countByStatDateGreaterThanEqual(LocalDate from);

    /**
     * 清掉某项目的全部快照 —— 指标回传"先删后插"用。
     *
     * <p>按 {@code projectId} 整体清、而不是按 (projectId, providerId)：一个项目的指标体系
     * 同一时刻只该有**一个来源**在说话。若允许 mock 与真实源各留一份，overview 会把两边
     * 的数字相加，得出一个既不真也不假的数 —— 那比空表更糟。
     */
    @Modifying
    @Transactional
    @Query("delete from AnalyticsSnapshot s where s.projectId = :projectId")
    int deleteByProjectId(@Param("projectId") String projectId);

    /** 已落库快照的 distinct 来源，用于界面上标出"这些数字是谁给的"。 */
    @Query("select distinct s.providerId from AnalyticsSnapshot s where s.projectId = :projectId")
    List<String> distinctProviderIdsOfProject(@Param("projectId") String projectId);
}
