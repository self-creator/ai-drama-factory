package com.drama.plugin.volc.ark;

import com.drama.plugin.api.CharacterDesigner;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.CharacterDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 角色设计（火山方舟）。 */
@Extension
public class VolcArkCharacterDesigner implements CharacterDesigner {

    @Override
    public String providerId() {
        return "volc-ark";
    }

    @Override
    public int order() {
        return 200;
    }

    @Override
    public StageResult design(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.CHARACTER, "volc-ark 正在设计角色");

        String scriptJson = request.upstreamJson("SCRIPT");
        if (scriptJson == null || scriptJson.isBlank()) {
            throw new IllegalStateException("角色设计缺少上游剧本（SCRIPT 阶段产出为空）");
        }

        String system = """
                你是短剧选角与美术指导。严格输出 JSON 数组：
                [{"name":"","role":"PROTAGONIST|SUPPORT|ANTAGONIST","age":28,
                  "appearance":"具体外貌（禁止模糊词）","personality":"","voiceStyle":"",
                  "referenceImagePrompts":["定妆提示词"]}]
                referenceImagePrompts 必须非空（用于保持跨集形象一致）。
                """;
        String user = "请为主要角色（最多 5 个）做设定：\n" + truncate(scriptJson, 10000);

        String raw = VolcArkLlm.chat(ctx, system, user);
        Object parsed = Json.read(VolcArkJson.extractArray(raw));
        if (!(parsed instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalStateException("volc-ark 角色输出不是非空 JSON 数组");
        }

        List<CharacterDto> characters = new ArrayList<>();
        for (Object o : list) {
            Map<String, Object> m = VolcArkJson.objectOf(o);
            List<String> prompts = VolcArkJson.strings(m.get("referenceImagePrompts"));
            if (prompts.isEmpty()) {
                throw new IllegalStateException("角色 " + m.get("name")
                        + " 缺少 referenceImagePrompts：跨集形象会漂移，拒绝落库");
            }
            characters.add(new CharacterDto(
                    VolcArkJson.str(m.get("name"), "未命名角色"),
                    VolcArkJson.str(m.get("role"), "SUPPORT"),
                    VolcArkJson.intOf(m.get("age"), 25),
                    VolcArkJson.str(m.get("appearance"), ""),
                    VolcArkJson.str(m.get("personality"), ""),
                    VolcArkJson.str(m.get("voiceStyle"), ""),
                    prompts));
        }

        return new StageResult("volc-ark",
                "角色设定 " + characters.size() + " 个（volc-ark）",
                Json.write(characters), List.of(), false);
    }

    private String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
