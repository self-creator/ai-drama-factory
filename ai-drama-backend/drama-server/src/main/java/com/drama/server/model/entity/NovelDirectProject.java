package com.drama.server.model.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.Set;

/**
 * 小说直通项目（2026-10-09）：用户粘贴小说章节 → LLM 编剧/分镜 → prodline 自校验 →
 * 用户确认 → 落项目侧文件交流程引擎。
 *
 * <p>状态机：PENDING（排队）→ RUNNING（LLM 适配中）→ CHECKING（prodline 自校验中）
 * → DONE（待用户确认）/ FAILED。确认后 CONFIRMED。
 */
@Entity
@Table(name = "novel_direct")
@Getter
@Setter
public class NovelDirectProject {

    public enum Status {
        PENDING,
        /** 第一段：AI 编剧（小说 → 事件图谱/剧情梗概）进行中 */
        SCREENPLAY_RUNNING,
        /** 第一段完成：编剧产物待用户确认 */
        SCREENPLAY_DONE,
        /** 第二段：分镜拆分（用户确认编剧后）进行中 */
        STORYBOARD_RUNNING,
        CHECKING, DONE, FAILED, CONFIRMED,
        /** 素材生成中（角色卡/场景图，ComfyUI） */
        ASSETS_RUNNING,
        /** 素材出完待用户二次确认（验收清单已就绪） */
        ASSETS_DONE,
        /** 素材确认后分镜成片生产中（prodline run） */
        PRODUCTION_RUNNING,
        /** 成片模块（ComfyUI）冷启动中：就绪后自动继续出片（冷启动 1~3 分钟，勿重复点击） */
        COMFY_BOOTING,
        /** 成片生产完成 */
        PRODUCTION_DONE,
        /** 成片生产失败 */
        PRODUCTION_FAILED
    }

    /**
     * 视为「进行中」的状态：后台线程还在跑，进程被强杀时会卡死在这些状态。
     * 启动自愈（{@code NovelDirectRecovery}）据此收敛为 FAILED；删除保护也复用同一集合。
     * 与 {@link com.drama.server.service.NovelDirectService} 里对运行中任务的处理口径一致。
     */
    public static final Set<Status> RUNNING = Set.of(
            Status.PENDING, Status.SCREENPLAY_RUNNING, Status.STORYBOARD_RUNNING,
            Status.CHECKING, Status.ASSETS_RUNNING, Status.COMFY_BOOTING,
            Status.PRODUCTION_RUNNING);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 200)
    private String title;

    /** 用户粘贴的小说正文（一章或几章）。 */
    @Column(nullable = false, columnDefinition = "text")
    private String novelText;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Status status = Status.PENDING;

    /**
     * 内容审查工作流模式（2026-10-11，两个页签各自独立、互不混淆）：
     * unrestricted=内容无审查（缺省，本地模型自由发挥）；platform=平台合规
     * （番茄/红果审核红线，生成期注入约束 + 敏感内容合规化改写）。
     * 缺省/未知值按 unrestricted —— 与历史行为一致。
     */
    @Column(nullable = false, length = 20)
    private String reviewMode = "unrestricted";

    /** 实际执行的能力提供方（silflow / mock …）。 */
    @Column(length = 40)
    private String providerId;

    /**
     * 项目来源（2026-10-12）：NOVEL=小说直通（LLM 编剧/分镜）；
     * IMPORT=外部导入（用户上传分镜 JSON + 角色图/关键帧图，跳过 LLM，
     * 仍走 prodline check → 确认 → 素材 → 出片全链）。
     * 数据库列可空（加列时旧数据无默认值），代码层 null 一律按 NOVEL 处理。
     */
    @Column(length = 20)
    private String source = "NOVEL";

    /**
     * 任务归属用户（2026-10-11 越权修复）。
     *
     * <p>可空（历史任务在建列时无归属）：{@code null} 表示"无主"，按 fail-closed
     * 处理——只有 ADMIN 能访问（ADMIN 直通），普通角色一律 403。新任务在
     * {@code create()} 写入当前用户 id。与 {@link com.drama.server.service.DramaService#requireOwned}
     * 的 {@code ownerId} 语义对齐（见那里对"列表过滤了、详情没过滤=没过滤"的教训）。
     */
    @Column(length = 36)
    private String ownerId;

    /** 适配摘要（人话）。 */
    @Column(length = 500)
    private String summary;

    /** 适配原始产出 JSON（novel/events/storyboard 三键）。 */
    @Column(columnDefinition = "text")
    private String payloadJson;

    /** 事件图谱 JSON（prodline EventGraph 契约）。 */
    @Column(columnDefinition = "text")
    private String eventsJson;

    /** 分镜表 JSON（prodline StoryboardGate 契约）。 */
    @Column(columnDefinition = "text")
    private String storyboardJson;

    /** prodline check 自校验报告 JSON。 */
    @Column(columnDefinition = "text")
    private String checkJson;

    /** 自校验总判：PASS / FAIL。 */
    @Column(length = 10)
    private String checkOverall;

    /** 确认后落盘的项目侧目录。 */
    @Column(length = 400)
    private String projectDir;

    /** 素材验收清单 JSON（逐角色/逐场景：路径+生成参数+校验结果）。 */
    @Column(columnDefinition = "text")
    private String assetJson;

    /** 代填好的 prodline profile 路径。 */
    @Column(length = 400)
    private String profilePath;

    /** 成片 run 的 runId/runDir。 */
    @Column(length = 100)
    private String runId;

    @Column(length = 400)
    private String runDir;

    /** 失败原因（人话）。 */
    @Column(length = 1000)
    private String errorMsg;

    private Instant createdAt;
    private Instant updatedAt;

    @PrePersist
    void prePersist() {
        createdAt = Instant.now();
        updatedAt = createdAt;
    }

    @PreUpdate
    void preUpdate() {
        updatedAt = Instant.now();
    }
}
