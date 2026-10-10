package com.drama.plugin.real.model;

import com.drama.plugin.api.CharacterDesigner;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.CharacterDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 角色设计（真实）：从剧本里抽出出场角色并给出定妆提示词。
 *
 * <p>★ {@code referenceImagePrompts} 会被 IMAGE 阶段复用来保证**跨集形象一致**。
 * 因此这里要求模型给出**详细且具体**的外貌描述——"好看的女生"这种提示词
 * 会导致第 1 集和第 3 集的主角长得完全不一样。
 */
@Extension
public class SilflowCharacterDesigner implements CharacterDesigner, Probeable {

    /**
     * 自检：本 provider 走硅基流动 HTTP，只验证 key 与端点
     * （限免模型单 token 调用，成本≈0），**不产生任何付费生成**。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return SilflowProbe.llm(ctx, "角色设定");
    }

    @Override
    public String providerId() {
        return "silflow";
    }

    @Override
    public int order() {
        return 100;
    }

    @Override
    public StageResult design(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.CHARACTER, "silflow 正在设计角色");

        String scriptJson = request.upstreamJson("SCRIPT");
        if (scriptJson == null || scriptJson.isBlank()) {
            throw new IllegalStateException("角色设计缺少上游剧本（SCRIPT 阶段产出为空）");
        }

        String system = """
                你是短剧选角与美术指导。请严格按 JSON 数组输出，不要任何解释：
                [{"name":"角色名","role":"PROTAGONIST|SUPPORT|ANTAGONIST","age":28,
                  "appearance":"详细外貌：身高、发型发色、服装、气质（越具体越好）",
                  "personality":"性格","voiceStyle":"音色特征",
                  "referenceImagePrompts":["用于保持跨集一致的中文定妆提示词"]}]
                外貌描述必须具体到可复现（禁止"好看""帅气"这类模糊词）。
                """;
        String user = "请为以下剧本的主要角色（最多 5 个）做设定：\n" + truncate(scriptJson, 10000);

        @SuppressWarnings("unchecked")
        List<Object> parsed = SilflowLlm.withRetry("角色设定", () -> {
            String raw = SilflowLlm.chat(ctx, system, user);
            Object p = Json.read(SilflowLlm.extractJsonArray(raw));
            if (!(p instanceof List)) {
                throw new IllegalStateException("silflow 角色输出不是 JSON 数组；原文片段：" + snippet(raw));
            }
            return (List<Object>) p;
        });

        List<CharacterDto> characters = new ArrayList<>();
        for (Object o : (List<?>) parsed) {
            Map<String, Object> m = SilflowLlm.objectOf(o);
            List<String> prompts = SilflowLlm.strings(m.get("referenceImagePrompts"));
            if (prompts.isEmpty()) {
                // 没有定妆提示词 ⇒ 跨集形象必然漂移，这是必须拦住的
                throw new IllegalStateException("角色 " + m.get("name")
                        + " 缺少 referenceImagePrompts：无法保证跨集形象一致，拒绝落库");
            }
            characters.add(new CharacterDto(
                    str(m.get("name"), "未命名角色"),
                    str(m.get("role"), "SUPPORT"),
                    intOf(m.get("age"), 25),
                    str(m.get("appearance"), ""),
                    str(m.get("personality"), ""),
                    str(m.get("voiceStyle"), ""),
                    prompts));
        }

        if (characters.isEmpty()) {
            throw new IllegalStateException("silflow 未产出任何角色设定");
        }

        return new StageResult("silflow",
                "角色设定 " + characters.size() + " 个（silflow）",
                Json.write(characters), List.of(), false);
    }

    private String str(Object o, String fallback) {
        String s = o == null ? null : String.valueOf(o);
        return (s == null || s.isBlank()) ? fallback : s;
    }

    private int intOf(Object o, int fallback) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? fallback : Integer.parseInt(String.valueOf(o));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private String snippet(String s) {
        return s == null ? "(空)" : (s.length() <= 300 ? s : s.substring(0, 300) + "…");
    }

    private String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
