package com.drama.server.billing.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * 订阅套餐（三层收入之一）。
 *
 * <p>计费域**刻意不进插件体系**：它是平台自身的商业模式，不该能被"摘掉一个插件"就给摘没了。
 */
@Entity
@Table(name = "billing_plan")
@Getter
@Setter
public class BillingPlan {

    public enum Cycle {
        MONTHLY, QUARTERLY, YEARLY
    }

    @Id
    @Column(length = 36)
    private String id;

    /** 套餐代码，如 free / pro / studio。 */
    @Column(nullable = false, unique = true, length = 32)
    private String code;

    @Column(nullable = false)
    private String name;

    /** 价格（分）。 */
    private long priceCents;

    @Column(length = 16)
    private String cycle = Cycle.MONTHLY.name();

    /** 每月赠送积分。 */
    private long monthlyCredits;

    private int maxProjects;
    private int maxSeats;

    @Column(columnDefinition = "text")
    private String features;

    private boolean enabled = true;

    /** 是否面向团队售卖。 */
    private boolean forTeam = false;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
