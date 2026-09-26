package com.drama.server.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * 人工产物覆盖：用户对某道工序"自己出活儿"。
 *
 * <p>存在这张表而不是往 {@code drama_project} 上再加字段，原因有三个：
 *
 * <ol>
 *   <li><b>工序不止三道。</b>项目上只有 scriptJson / charactersJson / storyboardJson 三个字段，
 *       而可干预的工序有十道（图像、配音、配乐、字幕、成片都要能替换）。</li>
 *   <li><b>媒体覆盖是"一槽一条"。</b>用户可能只想换第 2 集第 3 场的首帧，
 *       这种覆盖必须能按 {@code (episodeNo, sceneNo)} 定位，塞进项目字段无处安放。</li>
 *   <li><b>要能撤销、要能追溯。</b>"谁在什么时候把 AI 的产出换成了自己的"是审计信息，
 *       应该独立成行，而不是覆盖掉原字段后人间蒸发。</li>
 * </ol>
 *
 * <p>覆盖的语义很简单：**只要这一槽有覆盖，它就是该工序的产物**，
 * 流水线重跑时下游消费的是它，而不是插件刚生成的东西。
 */
@Entity
@Table(name = "drama_stage_override",
        indexes = {
                @Index(name = "idx_override_project", columnList = "projectId"),
                @Index(name = "idx_override_slot", columnList = "projectId,stage")
        },
        uniqueConstraints = @UniqueConstraint(name = "uk_override_slot",
                columnNames = {"projectId", "stage", "episodeNo", "sceneNo"}))
@Getter
@Setter
public class StageOverride {

    /** 文本类覆盖：payloadJson 里是这道工序该有的结构化产出。 */
    public static final String KIND_TEXT = "TEXT";
    /** 媒体类覆盖：uri 指向用户上传的文件。 */
    public static final String KIND_MEDIA = "MEDIA";

    /** 整剧级槽位（文本类覆盖一律落这里）。 */
    public static final int WHOLE_PROJECT = 0;

    /** 人工产物的 provider 标识——判"这份东西是不是人给的"就靠它。 */
    public static final String PROVIDER_MANUAL = "manual";

    @Id
    @Column(length = 36)
    private String id;

    @Column(nullable = false, length = 36)
    private String projectId;

    @Column(nullable = false, length = 32)
    private String stage;

    @Column(nullable = false, length = 16)
    private String kind;

    /** 0 = 整剧；&gt;0 = 指定集。 */
    private int episodeNo;

    /** 0 = 整集/整剧；&gt;0 = 指定场。 */
    private int sceneNo;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String payloadJson;

    @Column(length = 512)
    private String uri;

    @Column(length = 128)
    private String mimeType;

    private long sizeBytes;

    private Long durationMs;

    /** 用户备注（为什么替换），进日志与界面。 */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(columnDefinition = "text")
    private String note;

    @Column(length = 36)
    private String createdBy;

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

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }

    public boolean isMedia() {
        return KIND_MEDIA.equals(kind);
    }

    /** 槽位描述，用于日志与界面（如"第 2 集 · 第 3 场"）。 */
    public String slotLabel() {
        if (episodeNo <= 0 && sceneNo <= 0) {
            return "整剧";
        }
        if (sceneNo <= 0) {
            return "第 " + episodeNo + " 集";
        }
        return "第 " + episodeNo + " 集 · 第 " + sceneNo + " 场";
    }
}
