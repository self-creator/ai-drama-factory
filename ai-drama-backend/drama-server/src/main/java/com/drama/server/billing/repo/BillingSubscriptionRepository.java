package com.drama.server.billing.repo;

import com.drama.server.billing.entity.BillingSubscription;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface BillingSubscriptionRepository extends JpaRepository<BillingSubscription, String> {

    List<BillingSubscription> findByOwnerIdAndOwnerType(String ownerId, String ownerType);

    /**
     * 该 owner 的订阅行，最近的排前面。
     *
     * <p>用于"原地复用同一行"：没有 ACTIVE 行（刚取消 / 历史遗留只有 CANCELLED）时，
     * 拿最近那一行改写，而不是再插一行新的。
     */
    List<BillingSubscription> findByOwnerIdAndOwnerTypeOrderByCreatedAtDesc(String ownerId, String ownerType);

    List<BillingSubscription> findByOwnerIdAndOwnerTypeAndStatus(String ownerId, String ownerType, String status);

    /** 看板"生效订阅数"：只数 ACTIVE。 */
    List<BillingSubscription> findByStatus(String status);

    long countByStatus(String status);

    long countByPlanCodeAndStatus(String planCode, String status);

    List<BillingSubscription> findByOwnerTypeAndStatus(String ownerType, String status);
}
