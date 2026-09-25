package com.drama.plugin.api.dto;

import java.util.List;

/**
 * 剧本（SCRIPT 阶段产出）。这是全流水线最上游的结构化内容，下游所有阶段都从这里派生。
 */
public record ScriptDto(
        String title,
        String logline,
        String theme,
        List<Episode> episodes
) {
    public record Episode(
            int episodeNo,
            String title,
            String synopsis,
            List<Scene> scenes
    ) {
    }

    public record Scene(
            int sceneNo,
            /** 场景标题，如"深夜的出租屋" */
            String heading,
            /** 出场角色名 */
            List<String> characters,
            /** 台词列表 */
            List<Dialogue> dialogues,
            /** 画面描述（喂给分镜/文生图） */
            String visualPrompt,
            /** 情绪标签（喂给 BGM） */
            String mood
    ) {
    }

    public record Dialogue(
            String character,
            String text,
            /** 该句情绪，如"震惊""低声" */
            String emotion
    ) {
    }
}
