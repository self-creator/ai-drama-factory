package com.drama.plugin.agent.bridge;

import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.DramaSpec;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.util.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 交接请求的公共组装。
 *
 * <p>存在的唯一理由：**请求必须自解释**。Agent 侧拿到一个 req.json 就该能直接产出，
 * 不需要再去反查数据库、翻上游文件、猜这个项目是几集几场。
 * 所以上下文的组装规则（spec 怎么摊平、上游 JSON 怎么内联）只写一遍，七个扩展共用。
 */
final class BridgeSupport {

    private BridgeSupport() {
    }

    /** 结构化上下文：spec + 上游各工序的原始 JSON（已解析成对象，便于 Agent 直接读）。 */
    static Map<String, Object> inputOf(StageRequest request) {
        Map<String, Object> in = new LinkedHashMap<>();
        DramaSpec spec = request.spec();
        if (spec != null) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("title", spec.title());
            s.put("theme", spec.theme());
            s.put("style", spec.style());
            s.put("episodeCount", spec.episodeCount());
            s.put("scenesPerEpisode", spec.scenesPerEpisode());
            in.put("spec", s);
        }
        Map<String, Object> upstream = new LinkedHashMap<>();
        request.upstream().forEach((k, v) -> upstream.put(k, parseOrRaw(v)));
        in.put("upstream", upstream);
        return in;
    }

    /** 一行说清"这部片子是什么"，每道工序的提示词都以它开头。 */
    static String specLine(StageRequest request) {
        DramaSpec spec = request.spec();
        if (spec == null) {
            return "剧名：未命名短剧；题材：都市情感；风格：国漫；共 1 集，每集 3 场";
        }
        return "剧名：" + spec.title()
                + "；题材：" + spec.theme()
                + "；风格：" + spec.style()
                + "；共 " + spec.episodeCount() + " 集，每集 " + spec.scenesPerEpisode() + " 场";
    }

    /** 上游某道工序的原始 JSON（未产出则返回 null）。 */
    static String upstreamJson(StageRequest request, StageKey stage) {
        return request.upstreamJson(stage.name());
    }

    /** 上游 JSON 解析成对象；解析不了就原样返回字符串（不因此失败，让 Agent 自己判断）。 */
    static Object parseOrRaw(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return Json.read(json);
        } catch (RuntimeException e) {
            return json;
        }
    }

    /**
     * 从剧本产出里抽出全部角色名（保留首次出现顺序）。
     *
     * <p>CHARACTER 阶段必须知道"到底有哪几个角色"——否则 Agent 只能自己猜，
     * 漏一个角色就会让后面 IMAGE 阶段的定妆图缺人。宁可这里多写十行，
     * 也不要让一个本该确定的名单变成模型的自由发挥。
     */
    static List<String> characterNamesOf(StageRequest request) {
        List<String> names = new ArrayList<>();
        Object parsed = parseOrRaw(upstreamJson(request, StageKey.SCRIPT));
        if (parsed instanceof Map<?, ?> root && root.get("episodes") instanceof List<?> eps) {
            for (Object e : eps) {
                if (!(e instanceof Map<?, ?> em) || !(em.get("scenes") instanceof List<?> scenes)) {
                    continue;
                }
                for (Object s : scenes) {
                    if (!(s instanceof Map<?, ?> sm)) {
                        continue;
                    }
                    if (sm.get("characters") instanceof List<?> cs) {
                        for (Object c : cs) {
                            addName(names, c);
                        }
                    }
                    if (sm.get("dialogues") instanceof List<?> ds) {
                        for (Object d : ds) {
                            if (d instanceof Map<?, ?> dm) {
                                addName(names, dm.get("character"));
                            }
                        }
                    }
                }
            }
        }
        return names;
    }

    private static void addName(List<String> names, Object v) {
        if (v == null) {
            return;
        }
        String n = String.valueOf(v).trim();
        if (!n.isEmpty() && !names.contains(n)) {
            names.add(n);
        }
    }

    static int intOf(Object v, int fallback) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? fallback : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * 从分镜产出里摊平出镜头清单。
     *
     * <p>IMAGE 需要它来知道"这一轮要出几张图、每张对应哪个镜头"。
     * 分镜缺失时退回 spec 口径（每场 1 镜），**不抛异常**——IMAGE 拿不到分镜时
     * 仍然可以按场出图，硬失败反而让整条线跑不动。
     */
    static List<Map<String, Object>> shotsOf(StageRequest request) {
        List<Map<String, Object>> out = new ArrayList<>();
        String raw = upstreamJson(request, StageKey.STORYBOARD);
        Object parsed = parseOrRaw(raw);
        if (parsed instanceof Map<?, ?> m && m.get("episodes") instanceof List<?> eps) {
            for (Object e : eps) {
                if (!(e instanceof Map<?, ?> em) || !(em.get("shots") instanceof List<?> shots)) {
                    continue;
                }
                int ep = intOf(em.get("episodeNo"), 1);
                for (Object s : shots) {
                    if (!(s instanceof Map<?, ?> sm)) {
                        continue;
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("episodeNo", ep);
                    item.put("sceneNo", intOf(sm.get("sceneNo"), 1));
                    item.put("shotNo", intOf(sm.get("shotNo"), 1));
                    item.put("imagePrompt", sm.get("imagePrompt"));
                    item.put("durationSec", intOf(sm.get("durationSec"), 3));
                    out.add(item);
                }
            }
        }
        if (!out.isEmpty()) {
            return out;
        }
        DramaSpec spec = request.spec();
        int eps = Math.max(1, spec == null ? 1 : spec.episodeCount());
        int scenes = Math.max(1, spec == null ? 1 : spec.scenesPerEpisode());
        for (int ep = 1; ep <= eps; ep++) {
            for (int sc = 1; sc <= scenes; sc++) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("episodeNo", ep);
                item.put("sceneNo", sc);
                item.put("shotNo", 1);
                item.put("imagePrompt", "电影感构图，第 " + ep + " 集第 " + sc + " 场首帧");
                item.put("durationSec", 3);
                out.add(item);
            }
        }
        return out;
    }
}
