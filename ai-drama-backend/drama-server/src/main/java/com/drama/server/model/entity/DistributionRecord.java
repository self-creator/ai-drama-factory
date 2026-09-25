package com.drama.server.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 分发记录 / 排期单（MD）。
 *
 * <p>状态机是**必须收敛到终态**的：{@code ScheduledJobs.publishDue} 每 15 秒会把待处理的排期捞起来，
 * 一旦方法抛异常又不落终态，就会被**无限重试**、日志刷屏 `[job] 定时发布失败: null`
 * （复盘 §2.4）。所以这里的状态机只有终态才不会被再捞。
 */
@Entity
@Table(name = "distribution_record", indexes = {
        @Index(name = "idx_dist_project", columnList = "projectId"),
        @Index(name = "idx_dist_status", columnList = "status,scheduledAt")
})
@Getter
@Setter
public class DistributionRecord {

    public enum Status {
        /** 待发布（会被定时任务捞起） */
        SCHEDULED,
        /** 已发布（终态） */
        PUBLISHED,
        /** 发布失败（终态——不允许停在这里被无限重试） */
        FAILED,
        /** 已取消（终态） */
        CANCELLED
    }

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String projectId;

    @Column(length = 36)
    private String episodeId;

    private int episodeNo;

    /** 平台 ID，全局统一（wechat_channels，不是 wechat-channels）。 */
    @Column(nullable = false, length = 32)
    private String platformId;

    /** 实际执行的 provider（mock-distribution / real-distribution）。 */
    @Column(length = 64)
    private String providerId;

    @Column(nullable = false, length = 16)
    private String status = Status.SCHEDULED.name();

    private String title;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String description;

    private String tags;

    private String language;

    /** 平台侧返回的 ID。 */
    @Column(length = 64)
    private String externalId;

    @Column(length = 512)
    private String permalink;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String lastError;

    private int attempts;

    private Instant scheduledAt;
    private Instant publishedAt;
    private Instant createdAt;
    private Instant updatedAt;

    @Column(length = 36)
    private String createdBy;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        Instant now = Instant.now();
        createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }

    public boolean isTerminal() {
        return status != null && !Status.SCHEDULED.name().equals(status);
    }
}
