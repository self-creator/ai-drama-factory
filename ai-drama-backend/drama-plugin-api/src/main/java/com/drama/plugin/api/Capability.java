package com.drama.plugin.api;

import java.util.List;

/**
 * 全部 17 个能力接口的目录（2026-10-11：从 20 个清到 17 个）。
 *
 * <p>这是"能力 → 接口"映射的唯一权威来源：{@code CapabilityCatalog}（宿主）与插件注册都从这里取，
 * 不允许在任何地方手写清单（复盘 §2.1：硬编码注册清单 ⇒ 静默回落 mock，是这类事故里最贵的一类）。
 *
 * <p>{@link #stage()} 标记该能力属于哪一道工序，{@code null} 表示不绑定工序（运营类能力）。
 *
 * <p>★ 2026-10-11 清理：删掉 3 个**零实现且零调用点**的 SPI ——
 * {@code SOUND_FX_PROVIDER} / {@code TRANSLATOR} / {@code CONTENT_META_GENERATOR}。
 * 它们只有枚举声明和空接口，没有任何插件实现、宿主也没有调用点；留着会让人误以为"平台支持"。
 *
 * <p>⚠ 保留 {@link #LIP_SYNC_PROCESSOR}：虽然同样零实现，但宿主有真实调用点
 * （{@code VideoStageHandler} 在 {@code lipsync-enabled=true} 时调用），
 * 且本机已部署 LatentSync ⇒ 它是"待接线"而不是"没人要"，删了要重新加回来。
 */
public enum Capability {

    // ---------- 生产类：绑定 11 道工序 ----------
    SCRIPT_GENERATOR("ScriptGenerator", "剧本生成", StageKey.SCRIPT, ScriptGenerator.class),
    COMPLIANCE_CHECKER("ComplianceChecker", "合规检查", StageKey.COMPLIANCE, ComplianceChecker.class),
    CHARACTER_DESIGNER("CharacterDesigner", "角色设定", StageKey.CHARACTER, CharacterDesigner.class),
    STORYBOARD_GENERATOR("StoryboardGenerator", "分镜脚本", StageKey.STORYBOARD, StoryboardGenerator.class),
    IMAGE_GENERATOR("ImageGenerator", "文生图（首帧）", StageKey.IMAGE, ImageGenerator.class),
    VIDEO_GENERATOR("VideoGenerator", "图生视频", StageKey.VIDEO, VideoGenerator.class),
    QUALITY_INSPECTOR("QualityInspector", "质量门禁", StageKey.QUALITY, QualityInspector.class),
    TTS_ENGINE("TtsEngine", "配音合成", StageKey.TTS, TtsEngine.class),
    BGM_PROVIDER("BgmProvider", "BGM 配乐", StageKey.BGM, BgmProvider.class),
    SUBTITLE_GENERATOR("SubtitleGenerator", "字幕生成", StageKey.SUBTITLE, SubtitleGenerator.class),
    VIDEO_COMPOSER("VideoComposer", "成片合成", StageKey.COMPOSE, VideoComposer.class),

    // ---------- 生产类：不绑定工序（由阶段内按需调用） ----------
    // ★ SOUND_FX_PROVIDER（音效）已于 2026-10-11 删除：零实现零调用点
    LIP_SYNC_PROCESSOR("LipSyncProcessor", "口型同步", null, LipSyncProcessor.class),

    // ---------- 人工干预：按需调用，不绑定工序 ----------
    TEXT_OPTIMIZER("TextOptimizer", "文本优化", null, TextOptimizer.class),
    NOVEL_ADAPTER("NovelAdapter", "小说直通（编剧+分镜）", null, NovelAdapter.class),

    // ---------- 运营类 ----------
    DISTRIBUTION_PLATFORM("DistributionPlatform", "分发平台", null, DistributionPlatform.class),
    ANALYTICS_PROVIDER("AnalyticsProvider", "数据回传", null, AnalyticsProvider.class),
    // ★ TRANSLATOR（多语种翻译）、CONTENT_META_GENERATOR（平台文案）已于 2026-10-11 删除：零实现零调用点

    // ---------- 市场看盘数据源 ----------
    MARKET_DATA_PROVIDER("MarketDataProvider", "市场看盘数据源", null, MarketDataProvider.class);

    private final String simpleName;
    private final String displayName;
    private final StageKey stage;
    private final Class<?> spiType;

    Capability(String simpleName, String displayName, StageKey stage, Class<?> spiType) {
        this.simpleName = simpleName;
        this.displayName = displayName;
        this.stage = stage;
        this.spiType = spiType;
    }

    /** 接口简名，与 {@code CapabilityCatalog} 的登记格式 {@code Name:providerId} 一致。 */
    public String simpleName() {
        return simpleName;
    }

    public String displayName() {
        return displayName;
    }

    /** 绑定的工序；运营类能力返回 {@code null}。 */
    public StageKey stage() {
        return stage;
    }

    public Class<?> spiType() {
        return spiType;
    }

    /** SPI 接口总数（19）。 */
    public static List<Capability> all() {
        return List.of(values());
    }

    /** 与某道工序绑定的能力。 */
    public static List<Capability> forStage(StageKey stage) {
        return java.util.Arrays.stream(values())
                .filter(c -> c.stage == stage)
                .toList();
    }
}
