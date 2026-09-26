package com.drama.plugin.real.model;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.util.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * STORYBOARD 阶段 payloadJson 的只读视图。
 *
 * <p>★ 为什么需要它：分镜的 payloadJson **本来就是完整的 {@link com.drama.plugin.api.dto.StoryboardDto}**
 * （{@code {"episodes":[{"episodeNo":1,"shots":[{"imagePrompt":…,"motionPrompt":…,"lines":[…]}]}]}}），
 * 而 {@code StoryboardDto.Shot} 的注释写得明明白白：
 * {@code imagePrompt} 直接喂给 ImageGenerator、{@code motionPrompt} 直接喂给 VideoGenerator、
 * {@code lines} 是 TTS 的切分依据。
 *
 * <p>但本插件族最初把这三处都写成了**常量**（"竖屏短剧首帧，电影感构图"／"缓慢推近，人物轻微动作"／
 * "这是短剧配音示例台词。"），于是"真实模型档"产出的是**千篇一律**的东西：
 * 接口全绿、钱照花、每个镜头长得一模一样，而且没人会从接口上看出来。
 * 这不是"实现不完整"，是**产物是错的**——所以必须读上游。
 *
 * <p>刻意不做成强类型 DTO 反序列化：SPI 层不引 Jackson，手写的 {@link Json} 只认 Map/List。
 */
final class StoryboardView {

    private StoryboardView() {
    }

    /** 一个镜头里下游真正要用的字段。 */
    record ShotRef(int episodeNo, int sceneNo, int shotNo,
                   String imagePrompt, String motionPrompt, int durationSec) {

        String label() {
            return "第 " + episodeNo + " 集 " + sceneNo + " 场 镜头 " + shotNo;
        }
    }

    /**
     * 本次要真做的镜头 + 分镜里总共有多少个。
     *
     * <p>★ 为什么要把「做了几个」和「一共几个」一起带出来：图生视频是**按段计费**的
     * （{@code Wan-AI/Wan2.2-I2V-A14B} 2 元/段），做实验时必须能只做前 N 个镜头。
     * 但**少做不能说成做完** —— 摘要里必须写明"仅前 N 个镜头，共 M 个"，
     * 否则「接口全绿 + 状态 COMPLETED」会让人以为整集都出片了，而实际成片缺镜头。
     */
    record ShotPlan(List<ShotRef> used, int total) {

        boolean truncated() {
            return used.size() < total;
        }

        /** 被截断时给出可读说明；没截断返回空串，方便直接拼进 summary。 */
        String note() {
            return truncated()
                    ? "（仅前 " + used.size() + " 个镜头，共 " + total
                    + " 个：受 drama.model.silflow.max-shots 限制）"
                    : "";
        }
    }

    /**
     * 从上游分镜取本次要做的镜头。
     *
     * <p>分镜为空时**显式失败**，不造占位镜头：{@code imagePrompt}/{@code motionPrompt}/{@code lines}
     * 只能从分镜来，凭空编一个就等于伪造上游内容（而"伪造"正是本插件族最初那版的老毛病）。
     */
    static ShotPlan plan(StageRequest request, PluginContext ctx) {
        List<ShotRef> all = shots(request.upstreamJson(StageKey.STORYBOARD.name()));
        if (all.isEmpty()) {
            throw new IllegalStateException("上游 STORYBOARD 没有可用镜头——"
                    + "首帧提示词/运镜提示词/台词都只能从分镜来，不能凭空编。"
                    + "请先跑通 STORYBOARD 阶段（或检查分镜产出的 episodes[].shots[]）");
        }
        int max = maxShots(ctx);
        List<ShotRef> used = (max > 0 && all.size() > max) ? List.copyOf(all.subList(0, max)) : all;
        return new ShotPlan(used, all.size());
    }

    /** {@code drama.model.silflow.max-shots}：0 或不设 = 不限制（默认）；>0 = 只做前 N 个镜头。 */
    static int maxShots(PluginContext ctx) {
        String raw = ctx.config("drama.model.silflow.max-shots", "SILFLOW_MAX_SHOTS", "0");
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 摊平所有集的所有镜头，保持分镜给出的顺序。 */
    static List<ShotRef> shots(String storyboardJson) {
        List<ShotRef> out = new ArrayList<>();
        for (Object shotNode : shotNodes(storyboardJson)) {
            if (!(shotNode instanceof Map<?, ?> sm)) {
                continue;
            }
            Object epNo = sm.get("episodeNo");
            out.add(new ShotRef(
                    toInt(epNo, 1),
                    toInt(sm.get("sceneNo"), 1),
                    toInt(sm.get("shotNo"), out.size() + 1),
                    text(sm.get("imagePrompt")),
                    text(sm.get("motionPrompt")),
                    toInt(sm.get("durationSec"), 4)));
        }
        return out;
    }

    /** 全部台词（按镜头顺序），供 TTS 逐条切分。 */
    static List<String> lines(String storyboardJson) {
        List<String> out = new ArrayList<>();
        for (Object shotNode : shotNodes(storyboardJson)) {
            if (!(shotNode instanceof Map<?, ?> sm)) {
                continue;
            }
            if (sm.get("lines") instanceof List<?> ls) {
                for (Object l : ls) {
                    String s = text(l);
                    if (s != null && !s.isBlank()) {
                        out.add(s);
                    }
                }
            }
        }
        return out;
    }

    /**
     * 把 {@code episodes[].shots[]} 摊平成一维，并**把 episodeNo 注入每个镜头节点**，
     * 这样调用方不用再回指父节点。
     */
    private static List<Object> shotNodes(String storyboardJson) {
        List<Object> out = new ArrayList<>();
        if (storyboardJson == null || storyboardJson.isBlank()) {
            return out;
        }
        Map<String, Object> root = Json.readObject(storyboardJson);
        if (!(root.get("episodes") instanceof List<?> eps)) {
            return out;
        }
        int epFallback = 1;
        for (Object e : eps) {
            if (!(e instanceof Map<?, ?> em)) {
                epFallback++;
                continue;
            }
            int epNo = toInt(em.get("episodeNo"), epFallback);
            epFallback++;
            if (!(em.get("shots") instanceof List<?> shots)) {
                continue;
            }
            for (Object s : shots) {
                if (s instanceof Map<?, ?> sm) {
                    // 复制一份并补上 episodeNo，避免调用方再去追父节点
                    java.util.Map<String, Object> copy = new java.util.LinkedHashMap<>();
                    for (Map.Entry<?, ?> en : sm.entrySet()) {
                        copy.put(String.valueOf(en.getKey()), en.getValue());
                    }
                    copy.put("episodeNo", epNo);
                    out.add(copy);
                }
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
