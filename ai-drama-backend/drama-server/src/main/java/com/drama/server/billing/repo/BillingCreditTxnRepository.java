package com.drama.server.billing.repo;

import com.drama.server.billing.entity.BillingCreditTxn;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

/**
 * 积分账本。
 *
 * <p>对账恒等式靠这里的流水算：**余额 = Σ(IN) − Σ(OUT)**。验收脚本每次收尾都校验它。
 */
public interface BillingCreditTxnRepository extends JpaRepository<BillingCreditTxn, String> {

    List<BillingCreditTxn> findByOwnerIdOrderByCreatedAtDesc(String ownerId);

    List<BillingCreditTxn> findByOwnerIdOrderByCreatedAtDesc(String ownerId, Pageable pageable);

    List<BillingCreditTxn> findByOwnerIdAndCreatedAtGreaterThanEqual(String ownerId, Instant from);

    List<BillingCreditTxn> findByProjectId(String projectId);

    List<BillingCreditTxn> findByOwnerIdAndDirection(String ownerId, String direction);

    List<BillingCreditTxn> findByCreatedAtGreaterThanEqual(Instant from);

    List<BillingCreditTxn> findByDirectionAndReason(String direction, String reason);

    /**
     * 按 owner + 原因查流水。
     *
     * <p>套餐首赠的幂等判据就建在这上面：查 {@code reason=PLAN_GRANT} 的入账，
     * 看该用户是否已经为某个套餐领过赠送积分。
     */
    List<BillingCreditTxn> findByOwnerIdAndReason(String ownerId, String reason);
}
