package com.drama.plugin.h3.local;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.util.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 从上游 STORYBOARD 产物里取"本机 H3 这次要做哪些镜头"。
 *
 * <p>结构与 {@code real-model-plugin} 的 {@code StoryboardView} 一致
 * （{@code episodes[].shots[]}），但**刻意独立实现**：PF4J 的插件之间不共享 classloader，
 * 跨插件引用包私有类要么编不过、要么在运行期炸。重复十几行解析逻辑，
 * 比共享一个内部类所带来的耦合风险便宜得多。
 *
 * <p>★ 为什么要带 {@link Plan#total()}：本地单段实测中位 38 分钟，
 * 默认只做**前 1 个镜头**（{@code drama.model.h3-local.max-shots}）。
 * 少做**不能说成做完** —— 摘要里必须写明"仅前 N 个镜头，共 M 个"，
 * 否则"接口全绿 + COMPLETED"会让人以为整集都出片了。
 */
final class H3ShotView {

    private H3ShotView() {
    }

    /** 一个镜头里本插件真正要用的字段。 */
    record Shot(int episodeNo, int sceneNo, int shotNo,
                String imagePrompt, String motionPrompt, int durationSec) {

        String label() {
            return "第 " + episodeNo + " 集 " + sceneNo + " 场 镜头 " + shotNo;
        }
    }

    /** 本次要做的镜头 + 分镜里总共有多少个。 */
    record Plan(List<Shot> used, int total) {

        boolean truncated() {
            return used.size() < total;
        }

        /** 被截断时给出可读说明；没截断返回空串，方便直接拼进 summary。 */
        String note() {
            return truncated()
                    ? "（仅前 " + used.size() + " 个镜头，共 " + total
                    + " 个：受 drama.model.h3-local.max-shots 限制）"
                    : "";
        }
    }

    /**
     * 分镜为空时**显式失败**，不造占位镜头：提示词只能从分镜来，
     * 凭空编一个就等于伪造上游内容。
     */
    static Plan plan(StageRequest request, PluginContext ctx) {
        List<Shot> all = shots(request.upstreamJson(StageKey.STORYBOARD.name()));
        if (all.isEmpty()) {
            throw new IllegalStateException("上游 STORYBOARD 没有可用镜头——"
                    + "H3 的提示词只能从分镜来，不能凭空编。"
                    + "请先跑通 STORYBOARD 阶段（或检查分镜产出的 episodes[].shots[]）");
        }
        int max = maxShots(ctx);
        List<Shot> used = (max > 0 && all.size() > max) ? List.copyOf(all.subList(0, max)) : all;
        return new Plan(used, all.size());
    }

    /** {@code drama.model.h3-local.max-shots}：默认 **1**（预演档只抽 1 个镜头）；0 = 不限制。 */
    static int maxShots(PluginContext ctx) {
        String raw = ctx.config("drama.model.h3-local.max-shots", "H3_MAX_SHOTS", "1");
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    /** 摊平所有集的所有镜头，保持分镜给出的顺序。 */
    static List<Shot> shots(String storyboardJson) {
        List<Shot> out = new ArrayList<>();
        for (Object node : shotNodes(storyboardJson)) {
            if (!(node instanceof Map<?, ?> sm)) {
                continue;
            }
            out.add(new Shot(
                    toInt(sm.get("episodeNo"), 1),
                    toInt(sm.get("sceneNo"), 1),
                    toInt(sm.get("shotNo"), out.size() + 1),
                    text(sm.get("imagePrompt")),
                    text(sm.get("motionPrompt")),
                    toInt(sm.get("durationSec"), 4)));
        }
        return out;
    }

    /** 把 {@code episodes[].shots[]} 摊平成一维，并把 episodeNo 注入每个镜头节点。 */
    private static List<Object> shotNodes(String storyboardJson) {
        List<Object> out = new ArrayList<>();
        if (storyboardJson == null || storyboardJson.isBlank()) {
            return out;
        }
        Map<String, Object> root = Json.readObject(storyboardJson);
        if (root == null || !(root.get("episodes") instanceof List<?> eps)) {
            return out;
        }
        for (Object e : eps) {
            if (!(e instanceof Map<?, ?> em)) {
                continue;
            }
            if (!(em.get("shots") instanceof List<?> shots)) {
                continue;
            }
            for (Object s : shots) {
                if (!(s instanceof Map<?, ?> sm)) {
                    continue;
                }
                Map<String, Object> copy = new java.util.LinkedHashMap<>();
                sm.forEach((k, v) -> copy.put(String.valueOf(k), v));
                copy.putIfAbsent("episodeNo", em.get("episodeNo"));
                out.add(copy);
            }
        }
        return out;
    }

    private static int toInt(Object o, int fallback) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        if (o == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String text(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
