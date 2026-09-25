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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 市场看盘快照（MK）：各平台畅销榜的一条记录。 */
@Entity
@Table(name = "market_snapshot", indexes = {
        @Index(name = "idx_mkt_platform", columnList = "platform,collectedDate"),
        @Index(name = "idx_mkt_genre", columnList = "genre")
})
@Getter
@Setter
public class MarketSnapshot {

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 32)
    private String platform;

    /** 数据源：manual / seed-demo / http-json。 */
    @Column(length = 32)
    private String sourceId;

    @Column(nullable = false)
    private LocalDate collectedDate;

    private int rank;

    @Column(nullable = false)
    private String title;

    /** 题材 —— 分析维度之一。 */
    private String genre;

    /** 发行日期 —— 用来算"获利窗口"。 */
    private LocalDate releaseDate;

    private double heat;

    /** 估算收益（分）。 */
    private Long revenueCents;

    /** 集数。 */
    private Integer episodeCount;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String rawJson;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
