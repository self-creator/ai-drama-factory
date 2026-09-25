package com.drama.plugin.api;

import java.util.List;

/**
 * 11 道工序。顺序即流水线推进顺序，{@link #order()} 是唯一权威序号。
 *
 * <p>前端步骤条、进度展示、重试的 {@code fromStage} 参数都以此为准。
 */
public enum StageKey {

    SCRIPT("剧本生成"),
    COMPLIANCE("合规检查"),
    CHARACTER("角色设定"),
    STORYBOARD("分镜脚本"),
    IMAGE("文生图（首帧）"),
    VIDEO("图生视频"),
    QUALITY("质量门禁"),
    TTS("配音合成"),
    BGM("BGM 配乐"),
    SUBTITLE("字幕生成"),
    COMPOSE("成片合成");

    private final String displayName;

    StageKey(String displayName) {
        this.displayName = displayName;
    }

    public String displayName() {
        return displayName;
    }

    /** 0 基序号。 */
    public int order() {
        return ordinal();
    }

    public static List<StageKey> ordered() {
        return List.of(values());
    }

    /** 含自身在内的后续工序（重试时用来决定要重跑哪些阶段）。 */
    public List<StageKey> fromSelf() {
        return ordered().subList(ordinal(), values().length);
    }

    /** 序列化容错：不认得的名字返回 {@code SCRIPT}，避免前端传错直接 500。 */
    public static StageKey parse(String raw) {
        if (raw == null) {
            return SCRIPT;
        }
        String v = raw.trim().toUpperCase();
        for (StageKey s : values()) {
            if (s.name().equals(v)) {
                return s;
            }
        }
        // 兼容中文显示名
        for (StageKey s : values()) {
            if (s.displayName.equals(raw.trim())) {
                return s;
            }
        }
        return SCRIPT;
    }

    /** 该工序之后（不含自身）的工序。 */
    public List<StageKey> afterSelf() {
        return ordered().subList(ordinal() + 1, values().length);
    }
}
