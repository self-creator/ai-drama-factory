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

/** 逐场流失点（DA）：定位"观众在哪一场跳出"。 */
@Entity
@Table(name = "analytics_dropoff", indexes = @Index(name = "idx_drop_project", columnList = "projectId,episodeNo"))
@Getter
@Setter
public class AnalyticsDropoff {

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String projectId;

    private int episodeNo;
    private int sceneNo;

    private String sceneHeading;

    /** 到达该场的观众数。 */
    private long reached;

    /** 从该场跳出的观众数。 */
    private long dropped;

    /** 流失率（0~1）。 */
    private double dropRate;

    /** 该场的平均观看时长（毫秒）。 */
    private Long avgWatchMs;

    @Column(length = 32)
    private String platform;

    /** 数据来源 provider（与 {@link AnalyticsSnapshot#getProviderId()} 同义，模拟数据必须可辨认）。 */
    @Column(length = 64)
    private String providerId;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
