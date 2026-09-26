package com.drama.plugin.api.dto;

import java.util.List;

/**
 * 一道工序的输入。
 *
 * <p>刻意做成"字典 + 上游产物"的宽松结构：阶段之间共享的是**内容**，不是类型。
 * 强类型会在插件边界上把宿主和插件焊死，而插件的第一性诉求就是可以被替换。
 */
public record StageRequest(
        String projectId,
        String stage,
        DramaSpec spec,
        /** 上游各阶段产出的原始 JSON（键为 StageKey.name()）。 */
        java.util.Map<String, String> upstream,
        /** 本阶段要处理的集号（1 基）；整剧阶段为全部集。 */
        List<Integer> episodeNos,
        /** 重试时是否复用已有资产。 */
        boolean reuseAssets
) {

    /**
     * 宿主注入的**市场调研摘要**的键名（不是某道工序的产物，所以不叫 StageKey）。
     *
     * <p>为什么要做成约定常量：宿主写 {@code upstream.put("MARKET_CONTEXT", …)}
     * 而插件读 {@code upstream.get("MARKET_CONTEXT")}，两边字符串写错一个字母就**静默失效**
     * ——注入的东西插件收不到，而系统不会报任何错。常量是唯一的防呆。
     *
     * <p>语义：一段可直接拼进提示词的中文（题材倾向、榜首作品、数据日期与口径声明）。
     * 插件**可以忽略**它（市场信息是佐料不是主料）；但取到时就该用上。
     * 无快照时宿主**不放这个键**——插件读到 null 即"本次无市场参考"，不要编。
     */
    public static final String MARKET_CONTEXT_KEY = "MARKET_CONTEXT";

    public StageRequest {
        upstream = upstream == null ? java.util.Map.of() : java.util.Map.copyOf(upstream);
        episodeNos = episodeNos == null ? List.of() : List.copyOf(episodeNos);
    }

    public String upstreamJson(String stage) {
        return upstream.get(stage);
    }

    /** 市场调研摘要；无则返回 null（**不要**用空串顶替，那会让插件以为"有但为空"）。 */
    public String marketContext() {
        String v = upstream.get(MARKET_CONTEXT_KEY);
        return (v == null || v.isBlank()) ? null : v;
    }
}
