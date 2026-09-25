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

/** 订阅关系（个人或团队）。 */
@Entity
@Table(name = "billing_subscription", indexes = @Index(name = "idx_sub_owner", columnList = "ownerId,ownerType"))
@Getter
@Setter
public class BillingSubscription {

    public enum OwnerType {
        USER, TEAM
    }

    public enum Status {
        ACTIVE, CANCELLED, EXPIRED
    }

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String ownerId;

    @Column(nullable = false, length = 16)
    private String ownerType = OwnerType.USER.name();

    @Column(nullable = false, length = 32)
    private String planCode;

    @Column(nullable = false, length = 16)
    private String status = Status.ACTIVE.name();

    private Instant startedAt;
    private Instant expiresAt;

    /** 计费看板的"生效订阅数"只数 ACTIVE。 */
    private boolean cancelled = false;

    private Instant cancelledAt;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
