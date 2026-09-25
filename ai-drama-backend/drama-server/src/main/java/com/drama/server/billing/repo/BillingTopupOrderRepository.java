package com.drama.server.billing.repo;

import com.drama.server.billing.entity.BillingTopupOrder;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface BillingTopupOrderRepository extends JpaRepository<BillingTopupOrder, String> {

    List<BillingTopupOrder> findByUserIdOrderByCreatedAtDesc(String userId);

    List<BillingTopupOrder> findByStatus(String status);

    List<BillingTopupOrder> findByStatusAndCreatedAtGreaterThanEqual(String status, Instant from);

    long countByStatus(String status);
}
