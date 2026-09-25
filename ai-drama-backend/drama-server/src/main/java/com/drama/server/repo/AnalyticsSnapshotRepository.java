package com.drama.server.repo;

import com.drama.server.model.entity.AnalyticsSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;

public interface AnalyticsSnapshotRepository extends JpaRepository<AnalyticsSnapshot, String> {

    List<AnalyticsSnapshot> findByProjectIdOrderByStatDateAsc(String projectId);

    List<AnalyticsSnapshot> findByProjectIdAndStatDateGreaterThanEqualOrderByStatDateAsc(String projectId,
                                                                                        LocalDate from);

    List<AnalyticsSnapshot> findByStatDateGreaterThanEqual(LocalDate from);

    List<AnalyticsSnapshot> findByPlatformAndStatDateGreaterThanEqual(String platform, LocalDate from);

    long countByStatDateGreaterThanEqual(LocalDate from);
}
