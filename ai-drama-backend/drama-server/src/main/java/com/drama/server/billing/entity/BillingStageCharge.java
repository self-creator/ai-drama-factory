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

/** 阶段计费明细：把"哪个阶段花了多少积分"记清楚，供使用统计账单展开。 */
@Entity
@Table(name = "billing_stage_charge", indexes = {
        @Index(name = "idx_charge_project", columnList = "projectId"),
        @Index(name = "idx_charge_user", columnList = "userId,createdAt")
})
@Getter
@Setter
public class BillingStageCharge {

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String userId;

    @Column(nullable = false, length = 36)
    private String projectId;

    @Column(nullable = false, length = 32)
    private String stage;

    @Column(length = 64)
    private String providerId;

    @Column(length = 64)
    private String capability;

    /** 调用次数。 */
    private int calls;

    /** 扣除积分。 */
    private long credits;

    /** 对应供应商成本（分）—— 人工录入口径，唯一进 ROI。 */
    private Long costCents;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
