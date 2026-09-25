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

/** 插件生态分成结算（三层收入之三）。 */
@Entity
@Table(name = "billing_earning_settlement", indexes = @Index(name = "idx_earn_provider", columnList = "providerId,createdAt"))
@Getter
@Setter
public class BillingEarningSettlement {

    public enum Status {
        PENDING, SETTLED, REJECTED
    }

    @Id
    @Column(length = 36)
    private String id;

    /** 提供方（插件 providerId）。 */
    @Column(nullable = false, length = 64)
    private String providerId;

    /** 账期，如 2026-09。 */
    @Column(nullable = false, length = 16)
    private String period;

    /** 该账期总消耗（积分）。 */
    private long consumedCredits;

    /** 分成比例（万分比，如 3000 = 30%）。 */
    private int shareRatioBp;

    /** 应结金额（分）。 */
    private long payableCents;

    @Column(nullable = false, length = 16)
    private String status = Status.PENDING.name();

    private Instant settledAt;
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
