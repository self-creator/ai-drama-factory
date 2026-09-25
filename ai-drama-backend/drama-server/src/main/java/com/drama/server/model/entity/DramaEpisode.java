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

/** 分集。 */
@Entity
@Table(name = "drama_episode", indexes = @Index(name = "idx_ep_project", columnList = "projectId"))
@Getter
@Setter
public class DramaEpisode {

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String projectId;

    /** 1 基集号。 */
    private int episodeNo;

    private String title;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String synopsis;

    /**
     * 本集成片 URI。**可能为 null**（该集还没出片）——
     * 下游任何 stream 都必须先 filter(Objects::nonNull)，否则会踩复盘 §2.4 的 NPE。
     */
    @Column(length = 512)
    private String filmUri;

    /** 成片实测时长（毫秒）。 */
    private Long filmDurationMs;

    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
        createdAt = Instant.now();
    }
}
