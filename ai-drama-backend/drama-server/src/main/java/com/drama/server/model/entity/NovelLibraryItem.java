package com.drama.server.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/**
 * 小说库（2026-10-10）：AI 生成的短剧小说作品持久化，供查看/复用（一键生成编剧）/删除。
 * 与 novel_direct（制作任务）解耦：一篇小说可以被多次拿去做编剧任务。
 */
@Entity
@Table(name = "novel_library")
@Getter
@Setter
public class NovelLibraryItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 200)
    private String title;

    /** 小说正文全文。 */
    @Column(nullable = false, columnDefinition = "text")
    private String content;

    /** 生成时的主旨/梗概（可空，用户粘贴的没有）。 */
    @Column(length = 2000)
    private String theme;

    /** 来源：local（本机千问）/ cloud（云端）/ manual（用户手动保存）。 */
    @Column(length = 20)
    private String provider;

    /** 生成模式：short=完整短篇；serial=先大纲再分章续写。 */
    @Column(length = 20)
    private String mode = "short";

    /** 大纲正文（serial 模式时存放完整大纲+人设+章纲）。 */
    @Column(columnDefinition = "text")
    private String outline;

    /** 已生成章节列表，JSON 数组，每项 {chapter, title, content, words}。 */
    @Column(columnDefinition = "text")
    private String chaptersJson = "[]";

    /** 已生成章节数。 */
    private Integer chapterCount = 0;

    /** 大纲里规划的总章数（模型自报，可编辑/可空）。 */
    private Integer plannedChapters;

    private Instant createdAt;

    @PrePersist
    void prePersist() {
        createdAt = Instant.now();
        if (mode == null) mode = "short";
        if (chaptersJson == null) chaptersJson = "[]";
        if (chapterCount == null) chapterCount = 0;
    }
}
