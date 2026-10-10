package com.drama.server.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/**
 * 小说直通项目的产出资产记录（2026-10-11）。
 *
 * <p>过程数据落库：每个阶段（screenplay/storyboard/assets/production/accept/qc）产出的文件
 * 都记一条，带完整元数据（stage/filePath/kind/shotId/producedAt/metadata）。
 *
 * <p>设计：
 * <ol>
 *   <li>artifacts 接口默认从表里查（快、可追溯、可统计）；</li>
 *   <li>首次打开或"刷新"按钮触发 scanArtifacts：扫盘 + upsert（同 projectId+filePath 更新 size/mtime，新文件插入）；</li>
 *   <li>删除项目时级联清理本表（{@code deleteByProjectId}）。</li>
 * </ol>
 *
 * <p>与扫盘方案的区别：扫盘是"每次请求遍历文件系统"（性能差、无元数据、无历史）；
 * 落库是"一次记录、多次快查"（带 stage/shotId/producedAt，可做产出趋势/成本核算/资产血缘）。
 */
@Entity
@Table(name = "novel_direct_artifact")
@Getter
@Setter
public class NovelDirectArtifact {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 关联 {@link NovelDirectProject#getId}。 */
    @Column(name = "project_id", nullable = false)
    private Long projectId;

    /** 产出环节：storyboard/events/chars/scenes/shots/edl/config/delivery/accept/qc。 */
    @Column(nullable = false, length = 32)
    private String stage;

    /** 绝对路径（给 /file-raw 预览端点用）。 */
    @Column(name = "file_path", nullable = false, length = 1024)
    private String filePath;

    /** 文件名（显示用）。 */
    @Column(name = "file_name", nullable = false, length = 255)
    private String fileName;

    /** 文件大小（字节）。 */
    @Column(name = "file_size")
    private Long fileSize;

    /** 预览方式：image/video/json/markdown/audio/subtitle/text/other。 */
    @Column(length = 16)
    private String kind;

    /** shot id（s01/s02…，单镜视频/验收用；可空）。 */
    @Column(name = "shot_id", length = 16)
    private String shotId;

    /** 产出时间（= 文件 mtime）。 */
    @Column(name = "produced_at")
    private Instant producedAt;

    /** 可空，JSON 字符串：角色名/提示词/LLM 调用 id 等扩展元数据。 */
    @Column(length = 4000)
    private String metadata;

    @Column(name = "created_at")
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @PrePersist
    void prePersist() {
        Instant now = Instant.now();
        if (createdAt == null) createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    void preUpdate() {
        updatedAt = Instant.now();
    }
}
