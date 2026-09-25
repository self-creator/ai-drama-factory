package com.drama.server.billing.repo;

import com.drama.server.billing.entity.BillingEarningSettlement;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface BillingEarningSettlementRepository extends JpaRepository<BillingEarningSettlement, String> {

    List<BillingEarningSettlement> findByProviderIdOrderByPeriodDesc(String providerId);

    Optional<BillingEarningSettlement> findByProviderIdAndPeriod(String providerId, String period);

    List<BillingEarningSettlement> findByPeriod(String period);

    List<BillingEarningSettlement> findByStatus(String status);
}
