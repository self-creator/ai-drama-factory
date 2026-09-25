package com.drama.server.repo;

import com.drama.server.model.entity.DistributionRecord;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface DistributionRecordRepository extends JpaRepository<DistributionRecord, String> {

    List<DistributionRecord> findByProjectIdOrderByCreatedAtDesc(String projectId);

    List<DistributionRecord> findByStatusOrderByScheduledAtAsc(String status);

    /** 定时任务捞"到点该发"的单：只捞 SCHEDULED，且到点了。 */
    List<DistributionRecord> findByStatusAndScheduledAtLessThanEqual(String status, Instant now);

    List<DistributionRecord> findByStatusIn(List<String> statuses);

    long countByStatus(String status);

    void deleteByProjectId(String projectId);
}
