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

/** 充值订单（三层收入之二：积分充值）。 */
@Entity
@Table(name = "billing_topup_order", indexes = @Index(name = "idx_topup_user", columnList = "userId,createdAt"))
@Getter
@Setter
public class BillingTopupOrder {

    public enum Status {
        CREATED, PAID, FAILED, REFUNDED
    }

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String userId;

    /** 支付金额（分）。 */
    private long amountCents;

    /** 到账积分。 */
    private long credits;

    @Column(nullable = false, length = 16)
    private String status = Status.CREATED.name();

    /** 第三方支付流水号。 */
    @Column(length = 64)
    private String externalTxnId;

    @Column(length = 32)
    private String channel;

    private Instant paidAt;
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
