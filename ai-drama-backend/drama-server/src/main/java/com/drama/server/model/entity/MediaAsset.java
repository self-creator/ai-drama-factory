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

/** 媒体资产。 */
@Entity
@Table(name = "media_asset", indexes = {
        @Index(name = "idx_asset_project", columnList = "projectId"),
        @Index(name = "idx_asset_type", columnList = "projectId,assetType")
})
@Getter
@Setter
public class MediaAsset {

    public static final String TYPE_IMAGE = "IMAGE";
    public static final String TYPE_VIDEO = "VIDEO";
    public static final String TYPE_AUDIO_VOICE = "AUDIO_VOICE";
    public static final String TYPE_AUDIO_BGM = "AUDIO_BGM";
    public static final String TYPE_AUDIO_SFX = "AUDIO_SFX";
    public static final String TYPE_SUBTITLE = "SUBTITLE";
    public static final String TYPE_FILM = "FILM";

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String projectId;

    @Column(length = 36)
    private String episodeId;

    private int episodeNo;
    private int sceneNo;

    @Column(nullable = false, length = 24)
    private String assetType;

    @Column(nullable = false, length = 512)
    private String uri;

    /** 产出该资产的能力提供方（mock-media / silflow / volc-ark …）。判真伪靠它。 */
    @Column(length = 64)
    private String providerId;

    private String mimeType;

    /** 真实字节数 —— 真视频 ~2.9MB / 真配音 ~40KB；mock 占位 180B / 111B。 */
    private long sizeBytes;

    /** 实测时长。 */
    private Long durationMs;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String metaJson;

    /** 被重跑取代后置为 true 并物理删文件——成片资产条数不随重跑累积。 */
    private boolean superseded;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
