package com.drama.plugin.api.dto;

import java.util.List;

/** 角色设定（CHARACTER 阶段产出）。 */
public record CharacterDto(
        String name,
        String role,
        int age,
        String appearance,
        String personality,
        String voiceStyle,
        List<String> referenceImagePrompts
) {
    public static List<CharacterDto> empty() {
        return List.of();
    }
}
