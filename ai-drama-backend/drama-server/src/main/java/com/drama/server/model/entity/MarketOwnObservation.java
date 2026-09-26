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

/**
 * 自有发行每日观察（MK 的**正反馈层**）。
 *
 * <p>看盘拉的是别人的榜单；这一层看的是自己的剧——每天记一次，积累出"自我资产画像"：
 * 哪种题材/发行节奏在自己手上真的赚钱。
 */
@Entity
@Table(name = "market_own_observation", indexes = @Index(name = "idx_own_project", columnList = "projectId,observeDate"))
@Getter
@Setter
public class MarketOwnObservation {

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String projectId;

    @Column(length = 36)
    private String episodeId;

    @Column(nullable = false)
    private LocalDate observeDate;

    @Column(length = 32)
    private String platform;

    /** 发行日 —— ROI 的起点。 */
    private LocalDate releaseDate;

    private String genre;

    private long views;

    private double completionRate;

    /** 累计收益（分）。 */
    private long revenueCents;

    /** 累计投放成本（分）—— 人工录入口径。缺失时 ROI 返回 null 而不是 0。 */
    private Long costCents;

    /** 观察窗口天数（口径参数，随记录一起存，便于回溯"当时按几天窗口算的"）。 */
    private int windowDays;

    /** 置信度：样本不足时如实标注 LOW，**不编造**结论。 */
    @Column(length = 16)
    private String confidence;

    /**
     * 数据来源：{@code MANUAL}（人手工录入的真实观察）或 {@code DEMO_SEED}（demo 档播种的模拟数据）。
     *
     * <p>必须有这个字段：自有观察是**唯一进 ROI 的口径**，"编的 ROI" 一旦和"量到的 ROI"
     * 混在一张表里，就再也分不出下一步该按哪个题材下注——那正是这张表存在的意义所在。
     * 界面上按它打「演示」标签。
     */
    @Column(length = 16)
    private String source;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String notes;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }

    /** ROI 只在不缺成本口径时才算；缺了返回 null（不返回 0）。 */
    public Double roi() {
        if (costCents == null || costCents == 0L) {
            return null;
        }
        return (revenueCents - costCents) / (double) costCents;
    }

    /** 是否为播种的演示数据（见 {@link #source}）。 */
    public boolean isDemo() {
        return "DEMO_SEED".equals(source);
    }
}
