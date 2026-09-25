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

/** 流水线执行日志（含 PROGRESS 级进度）。 */
@Entity
@Table(name = "task_log", indexes = @Index(name = "idx_log_project", columnList = "projectId,createdAt"))
@Getter
@Setter
public class TaskLog {

    public static final String LEVEL_INFO = "INFO";
    public static final String LEVEL_WARN = "WARN";
    public static final String LEVEL_ERROR = "ERROR";
    /** 专用级别：进度上报走它，**不污染**前端对"完成"的判定。 */
    public static final String LEVEL_PROGRESS = "PROGRESS";

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String projectId;

    @Column(length = 32)
    private String stage;

    @Column(nullable = false, length = 16)
    private String level;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String message;

    @Column(length = 64)
    private String providerId;

    private int queuePos = -1;
    private long waitedMs = -1L;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
