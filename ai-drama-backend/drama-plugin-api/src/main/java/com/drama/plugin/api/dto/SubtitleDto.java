package com.drama.plugin.api.dto;

import java.util.List;

/**
 * 字幕轨（SUBTITLE 阶段产出）。
 *
 * <p>时间轴**必须**以实测配音时长为准（复盘 §1.3）：只有拿不到实测值时才允许估算，
 * 且必须把 {@code estimatedSentences > 0} 如实回传，让界面显式标注"N 句为估算"。
 */
public record SubtitleDto(
        int episodeNo,
        String srt,
        List<Cue> cues,
        int estimatedSentences
) {
    public record Cue(long startMs, long endMs, String text) {
    }
}
