package com.drama.plugin.agent.bridge;

import com.drama.plugin.api.CharacterDesigner;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 角色设定（WorkBuddy 交接）。
 *
 * <p>{@code referenceImagePrompts} 会被 IMAGE 阶段的定妆图复用，所以必须**稳定可复用**——
 * 同一个角色在多集里长得一样，靠的就是固定前缀；每次随机的话角色会在第 2 集换脸。
 * 因此这里把该纪律直接写进提示词，并在校验里要求每个角色至少给 1 条参考提示词。
 */
@Extension
public class WorkbuddyCharacterDesigner implements CharacterDesigner, Probeable {

    /**
     * 自检：探交接通道目录（inbox/outbox/archive）是否就绪可写。
     * 外部应答方是否在线**无法**在此确认 —— 见 BridgeProbe 的说明。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return BridgeProbe.check(ctx, "角色设定");
    }

    @Override
    public String providerId() {
        return AgentBridge.PROVIDER_ID;
    }

    @Override
    public int order() {
        return 10;
    }

    @Override
    public StageResult design(StageRequest request, PluginContext ctx) {
        List<String> roster = BridgeSupport.characterNamesOf(request);
        if (roster.isEmpty()) {
            throw new IllegalStateException("角色设定缺少角色名清单（上游剧本没有可识别的出场角色），"
                    + "拒绝凭空造一批与剧本无关的角色");
        }

        String system = """
                你是竖屏短剧的角色美术指导。只输出一个 JSON 数组，不要 markdown 围栏，不要解释。
                数组每个元素是一个角色的设定：name / role / age / appearance / personality / voiceStyle / referenceImagePrompts。
                """;
        String user = """
                请为下面这部短剧设计角色。

                %s

                剧本里出现的角色（**必须恰好覆盖这些名字，一个不多一个不少**）：
                %s

                要求：
                - role 用 PROTAGONIST / ANTAGONIST / SUPPORT 之一
                - appearance：身高、发型、服装、气质，写成可画的描述
                - voiceStyle：音色与语速，供后续配音参考
                - referenceImagePrompts：至少 1 条、**中文**、可直接喂文生图的定妆照提示词。
                  同一角色跨集复用，所以描述必须稳定、不含随机词
                """.formatted(BridgeSupport.specLine(request), String.join("、", roster));

        String schema = """
                [{"name":"主角","role":"PROTAGONIST","age":28,
                  "appearance":"...","personality":"...","voiceStyle":"...",
                  "referenceImagePrompts":["..."]}]
                """;

        Map<String, Object> res = AgentBridge.handoff(ctx, new AgentBridge.BridgeCall(
                request.projectId(), "CharacterDesigner", StageKey.CHARACTER, "json-array",
                schema, system, user, BridgeSupport.inputOf(request)));

        String payload = AgentBridge.payloadOf(res);
        validate(payload, roster);

        return new StageResult(AgentBridge.PROVIDER_ID,
                AgentBridge.summaryOf(res, "角色设定 " + roster.size() + " 个（WorkBuddy 交接）"),
                payload, List.of(), false);
    }

    private void validate(String payload, List<String> roster) {
        Object parsed;
        try {
            parsed = Json.read(payload);
        } catch (RuntimeException e) {
            throw new IllegalStateException("角色产出不是合法 JSON: " + e.getMessage(), e);
        }
        if (!(parsed instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalStateException("角色产出必须是**非空数组**（下游 IMAGE 依赖它做定妆图前缀）");
        }
        List<String> got = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                throw new IllegalStateException("角色数组里出现非对象元素");
            }
            String name = m.get("name") == null ? "" : String.valueOf(m.get("name")).trim();
            if (name.isEmpty()) {
                throw new IllegalStateException("有角色缺少 name 字段");
            }
            got.add(name);
            Object refs = m.get("referenceImagePrompts");
            if (!(refs instanceof List<?> r) || r.isEmpty()) {
                throw new IllegalStateException("角色「" + name + "」缺少 referenceImagePrompts —— "
                        + "没有定妆前缀，后续出图会在不同镜头里换脸");
            }
        }
        List<String> missing = new ArrayList<>(roster);
        missing.removeAll(got);
        if (!missing.isEmpty()) {
            throw new IllegalStateException("以下剧本角色没有设定：" + String.join("、", missing)
                    + "（角色名单必须与剧本一致，漏角色会让 IMAGE 阶段缺人）");
        }
    }
}
