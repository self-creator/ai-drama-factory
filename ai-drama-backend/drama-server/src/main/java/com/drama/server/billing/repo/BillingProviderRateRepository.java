package com.drama.server.billing.repo;

import com.drama.server.billing.entity.BillingProviderRate;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface BillingProviderRateRepository extends JpaRepository<BillingProviderRate, String> {

    List<BillingProviderRate> findByProviderId(String providerId);

    Optional<BillingProviderRate> findByProviderIdAndCapability(String providerId, String capability);

    List<BillingProviderRate> findByCapability(String capability);
}
