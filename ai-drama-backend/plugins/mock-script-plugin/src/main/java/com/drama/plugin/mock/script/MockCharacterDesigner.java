package com.drama.plugin.mock.script;

import com.drama.plugin.api.CharacterDesigner;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.CharacterDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.List;

/**
 * 角色设计（mock）。
 *
 * <p>{@code referenceImagePrompts} 会被 IMAGE 阶段当作"角色定妆图"的提示词前缀，
 * 所以这里的产出必须**稳定可复用**——同一个角色在多集里长得一样，
 * 靠的就是固定前缀；每次随机的话角色会在第 2 集换脸。
 */
@Extension
public class MockCharacterDesigner implements CharacterDesigner {

    @Override
    public String providerId() {
        return "mock-script";
    }

    @Override
    public int order() {
        return 900;
    }

    @Override
    public StageResult design(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.CHARACTER, "正在设计角色（mock）");

        List<CharacterDto> characters = List.of(
                new CharacterDto("主角", "PROTAGONIST", 28,
                        "身高 178，黑色短发，深色风衣，眼神坚定",
                        "外冷内热，认死理，不轻易低头",
                        "低沉、平稳、略带沙哑",
                        List.of("28 岁东亚男性，黑色短发，深色风衣，电影感人像，正面半身，中性灰背景")),
                new CharacterDto("配角", "SUPPORT", 25,
                        "身高 165，及肩发，米色针织衫",
                        "随和、话多、容易共情",
                        "清亮、语速偏快",
                        List.of("25 岁东亚女性，及肩发，米色针织衫，电影感人像，正面半身，中性灰背景"))
        );

        return new StageResult("mock-script",
                "角色设定 " + characters.size() + " 个（mock）",
                Json.write(characters), List.of(), false);
    }
}
