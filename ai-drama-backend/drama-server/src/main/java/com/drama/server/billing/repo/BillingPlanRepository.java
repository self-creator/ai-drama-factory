package com.drama.server.billing.repo;

import com.drama.server.billing.entity.BillingPlan;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface BillingPlanRepository extends JpaRepository<BillingPlan, String> {

    Optional<BillingPlan> findByCode(String code);

    List<BillingPlan> findByEnabledTrueOrderByPriceCentsAsc();

    List<BillingPlan> findByEnabledTrueAndForTeam(boolean forTeam);
}
