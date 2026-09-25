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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 站内通知（UP-05）。预算告警也走这里。 */
@Entity
@Table(name = "app_notification", indexes = @Index(name = "idx_notice_user", columnList = "userId,createdAt"))
@Getter
@Setter
public class AppNotification {

    public enum Level {
        INFO, WARN, ERROR
    }

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String userId;

    @Column(nullable = false, length = 16)
    private String level = Level.INFO.name();

    @Column(nullable = false)
    private String title;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String body;

    /** 关联实体（如项目 id），便于跳转。 */
    @Column(length = 36)
    private String refId;

    private boolean read = false;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
