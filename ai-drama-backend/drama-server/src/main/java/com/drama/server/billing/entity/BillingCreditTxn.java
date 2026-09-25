package com.drama.server.billing.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * 积分流水（账本）。
 *
 * <p>对账恒等式：**余额 = Σ(入账) − Σ(出账)**。验收脚本每次收尾都会校验这条，
 * 所以任何扣费/充值都必须落一条流水，不允许直接改 {@code AppUser.credits} 而不记账。
 */
@Entity
@Table(name = "billing_credit_txn", indexes = {
        @Index(name = "idx_txn_owner", columnList = "ownerId,createdAt"),
        @Index(name = "idx_txn_project", columnList = "projectId")
})
@Getter
@Setter
public class BillingCreditTxn {

    public enum Direction {
        /** 入账：充值、套餐赠送、管理员发放、退款 */
        IN,
        /** 出账：阶段扣费 */
        OUT
    }

    public enum Reason {
        TOPUP, PLAN_GRANT, ADMIN_GRANT, STAGE_CHARGE, REFUND, ADJUST
    }

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String ownerId;

    @Column(nullable = false, length = 16)
    private String ownerType = "USER";

    @Column(nullable = false, length = 8)
    private String direction;

    @Column(nullable = false, length = 24)
    private String reason;

    /** 变动积分（正数；方向由 direction 决定）。 */
    @Column(nullable = false)
    private long amount;

    /** 变动后余额（快照，便于回溯与对账）。 */
    @Column(nullable = false)
    private long balanceAfter;

    /** 关联项目（阶段扣费时必填）。 */
    @Column(length = 36)
    private String projectId;

    @Column(length = 32)
    private String stage;

    private String memo;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
