package com.drama.plugin.api.dto;

/** 剧集项目创建参数（对应 {@code POST /api/dramas}）。 */
public record DramaSpec(
        String title,
        String theme,
        String style,
        int episodeCount,
        int scenesPerEpisode
) {
    public DramaSpec {
        if (episodeCount <= 0) {
            episodeCount = 1;
        }
        if (scenesPerEpisode <= 0) {
            scenesPerEpisode = 3;
        }
        if (style == null || style.isBlank()) {
            style = "国漫";
        }
    }
}
