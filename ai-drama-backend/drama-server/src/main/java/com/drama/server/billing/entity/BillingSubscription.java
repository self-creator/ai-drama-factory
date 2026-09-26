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

    // ------------------------------------------------------------------ 切换痕迹
    //
    // 一个 owner 只维护**一行**订阅：切换套餐时原地改写 planCode / startedAt / expiresAt，
    // 而不是"旧行置 CANCELLED + 插一行新的"——后者会让行数随切换次数线性增长，
    // 「我的订阅」表格越点越长（曾经 admin 一个人就堆了 19 行）。
    //
    // 代价是失去了"每一档订阅各留一行"的历史。这三列是对它的轻量补偿：
    // 记得住"上一次是什么套餐、切过几次、最后一次什么时候切的"。
    // 真正的审计靠 `billing_credit_txn`（PLAN_GRANT 流水不可删），而不是订阅行。

    /** 被替换掉的上一档套餐 code（从未切换过时为 null）。 */
    @Column(length = 32)
    private String previousPlanCode;

    /** 累计切换次数（原地改写了几次 planCode）。 */
    private Integer switchCount;

    private Instant lastSwitchedAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
