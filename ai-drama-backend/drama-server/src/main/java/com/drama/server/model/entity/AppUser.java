package com.drama.server.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/** 用户。密码用 PBKDF2 存储（JDK 自带，无第三方依赖）。 */
@Entity
@Table(name = "app_user")
@Getter
@Setter
public class AppUser {

    /** 四角色 RBAC。 */
    public enum Role {
        /** 管理员：全部权限，含平台收入看板与供应商费率表 */
        ADMIN,
        /** 编辑：建剧、跑产线、分发 */
        EDITOR,
        /** 审核员：看与审，不能删除资产 */
        REVIEWER,
        /** 只读 */
        VIEWER
    }

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, unique = true, length = 64)
    private String username;

    @Column(nullable = false)
    private String displayName;

    /** 格式：{@code pbkdf2$迭代次数$salt(base64)$hash(base64)} */
    @Column(nullable = false, length = 256)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Role role = Role.EDITOR;

    /** 所属团队。 */
    @Column(length = 36)
    private String teamId;

    /** 算力积分余额。欠费在阶段边界停机，不是跑完再算账。 */
    private long credits = 0;

    /** 算力预算告警阈值（VG-08）：余额低于它触发站内通知。 */
    private Long budgetAlertThreshold;

    private boolean enabled = true;

    /** 通知已读游标。 */
    private Instant lastReadNoticeAt;

    private Instant createdAt;
    private Instant updatedAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        Instant now = Instant.now();
        createdAt = now;
        updatedAt = now;
    }

    @jakarta.persistence.PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
