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
import java.time.LocalDate;
import java.util.UUID;

/** 指标快照（DA）：某剧某平台某日期的播放/互动/付费。 */
@Entity
@Table(name = "analytics_snapshot", indexes = {
        @Index(name = "idx_snap_project", columnList = "projectId,statDate"),
        @Index(name = "idx_snap_platform", columnList = "platform,statDate")
})
@Getter
@Setter
public class AnalyticsSnapshot {

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String projectId;

    @Column(length = 36)
    private String episodeId;

    private int episodeNo;

    @Column(nullable = false, length = 32)
    private String platform;

    @Column(nullable = false)
    private LocalDate statDate;

    /** 播放量。 */
    private long views;

    /** 完播率（0~1）。 */
    private double completionRate;

    private long likes;
    private long comments;
    private long shares;
    private long follows;

    /** 付费（分）。 */
    private long revenueCents;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
