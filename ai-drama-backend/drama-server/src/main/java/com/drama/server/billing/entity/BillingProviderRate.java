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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 供应商费率表（平台收入看板用，ADMIN only）。 */
@Entity
@Table(name = "billing_provider_rate", indexes = @Index(name = "idx_rate_provider", columnList = "providerId,capability"))
@Getter
@Setter
public class BillingProviderRate {

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 64)
    private String providerId;

    /** 能力简名；NULL 表示该 provider 的通用费率。 */
    @Column(length = 64)
    private String capability;

    /** 平台向供应商的结算单价（分/次）。 */
    private long costCentsPerCall;

    /** 平台向用户收取的单价（积分/次）。 */
    private long creditsPerCall;

    /** 分成比例（万分比）。 */
    private int shareRatioBp;

    @Column(length = 64)
    private String currency;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String notes;

    private Instant effectiveFrom;
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
