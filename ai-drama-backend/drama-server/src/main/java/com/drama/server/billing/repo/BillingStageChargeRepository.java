package com.drama.server.billing.repo;

import com.drama.server.billing.entity.BillingStageCharge;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface BillingStageChargeRepository extends JpaRepository<BillingStageCharge, String> {

    List<BillingStageCharge> findByProjectId(String projectId);

    List<BillingStageCharge> findByUserIdAndCreatedAtGreaterThanEqual(String userId, Instant from);

    List<BillingStageCharge> findByUserIdOrderByCreatedAtDesc(String userId);

    List<BillingStageCharge> findByCreatedAtGreaterThanEqual(Instant from);

    long countByCapability(String capability);

    /** 该项目已计费过多少道工序——demo 回溯补账的幂等判据。 */
    long countByProjectId(String projectId);
}
