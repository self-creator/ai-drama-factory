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

/** 分场。一个分场承载台词、首帧、视频、配音等资产的关联。 */
@Entity
@Table(name = "drama_scene", indexes = {
        @Index(name = "idx_scene_ep", columnList = "episodeId"),
        @Index(name = "idx_scene_project", columnList = "projectId")
})
@Getter
@Setter
public class DramaScene {

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String projectId;

    @Column(nullable = false, length = 36)
    private String episodeId;

    private int episodeNo;
    private int sceneNo;

    private String heading;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String charactersJson;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String dialoguesJson;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String visualPrompt;

    /** 情绪标签（喂给 BGM）。 */
    private String mood;

    @Column(length = 512)
    private String imageUri;

    @Column(length = 512)
    private String videoUri;

    @Column(length = 512)
    private String voiceUri;

    @Column(length = 512)
    private String bgmUri;

    /**
     * 配音**实测**时长（毫秒）。由 ffmpeg -i 探出后落库，字幕时间轴按它累加。
     * 不允许用字数估算顶替——两层猜测叠加正是字幕对不上的根因（复盘 §1.3）。
     */
    private Long voiceDurationMs;

    /** 该场配音时长是否为估算值（缺失实测时的显式标注）。 */
    private boolean voiceDurationEstimated;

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
