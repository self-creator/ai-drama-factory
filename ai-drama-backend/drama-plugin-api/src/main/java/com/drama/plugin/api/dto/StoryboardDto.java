package com.drama.plugin.api.dto;

import java.util.List;

/**
 * 分镜（STORYBOARD 阶段产出）。一个 scene 拆成若干 shot，每个 shot 对应一次"文生图 + 图生视频"。
 */
public record StoryboardDto(
        List<EpisodeStoryboard> episodes
) {
    public record EpisodeStoryboard(
            int episodeNo,
            List<Shot> shots
    ) {
    }

    public record Shot(
            int sceneNo,
            int shotNo,
            /** 首帧提示词 —— 直接喂给 ImageGenerator */
            String imagePrompt,
            /** 运镜/动作提示词 —— 直接喂给 VideoGenerator */
            String motionPrompt,
            /** 该镜头时长（秒） */
            int durationSec,
            /** 该镜头要配的台词（TTS 按此切分） */
            List<String> lines,
            String mood
    ) {
    }
}
