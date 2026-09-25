package com.drama.server.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 剧集项目。流水线的聚合根。 */
@Entity
@Table(name = "drama_project")
@Getter
@Setter
public class DramaProject {

    public enum Status {
        /** 已创建未开始 */
        CREATED,
        /** 生产进行中 */
        RUNNING,
        /** 全部 11 道工序完成 */
        COMPLETED,
        /** 失败（含启动自愈收敛的遗留 RUNNING） */
        FAILED,
        /** 因余额不足在阶段边界停机 */
        SUSPENDED_INSUFFICIENT_CREDITS
    }

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false)
    private String title;

    private String theme;
    private String style;

    private int episodeCount;
    private int scenesPerEpisode;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private Status status = Status.CREATED;

    /** 当前工序；未开始为 null。 */
    @Column(length = 32)
    private String currentStage;

    /** 最后完成的工序。 */
    @Column(length = 32)
    private String lastCompletedStage;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String scriptJson;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String charactersJson;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String storyboardJson;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String lastError;

    /** 已消耗算力积分（计费域只读汇总，与人工录入的 costCents 是两个口径、不能混用）。 */
    private long creditsConsumed;

    /** 人工录入的真实成本（分）。唯一进 ROI 的口径；缺失时为 null，ROI 返回 null 而不是 0。 */
    private Long costCents;

    /** 归属用户（RBAC 过滤用）。 */
    @Column(length = 36)
    private String ownerId;

    @Column(length = 36)
    private String teamId;

    private Instant createdAt;
    private Instant updatedAt;
    private Instant startedAt;
    private Instant finishedAt;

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

    /** 终态判定：只有这四个之一才允许"再跑起来"，其余一律挡住。 */
    public boolean isTerminal() {
        return status == Status.COMPLETED || status == Status.FAILED
                || status == Status.SUSPENDED_INSUFFICIENT_CREDITS;
    }
}
