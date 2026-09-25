package com.drama.server.model.entity;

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

/** 矩阵账号（MD）：同一平台下的多个分发账号。 */
@Entity
@Table(name = "distribution_account", indexes = @Index(name = "idx_acct_owner", columnList = "ownerId,platformId"))
@Getter
@Setter
public class DistributionAccount {

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String ownerId;

    @Column(nullable = false, length = 32)
    private String platformId;

    @Column(nullable = false, length = 64)
    private String accountName;

    @Column(length = 64)
    private String externalAccountId;

    /** 授权状态：是否已配好凭证。未就绪的账号不参与真实分发。 */
    private boolean authorized = false;

    private String avatarUrl;

    private long followers;

    private boolean enabled = true;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
