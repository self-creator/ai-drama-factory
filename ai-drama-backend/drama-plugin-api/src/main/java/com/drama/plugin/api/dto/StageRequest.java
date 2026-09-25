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
    public StageRequest {
        upstream = upstream == null ? java.util.Map.of() : java.util.Map.copyOf(upstream);
        episodeNos = episodeNos == null ? List.of() : List.copyOf(episodeNos);
    }

    public String upstreamJson(String stage) {
        return upstream.get(stage);
    }
}
