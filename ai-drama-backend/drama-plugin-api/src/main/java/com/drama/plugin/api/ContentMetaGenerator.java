package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import java.util.List;
import java.util.Map;

/** 平台文案生成能力（运营类 MD）：按平台调性产出标题/简介/话题标签。 */
public interface ContentMetaGenerator extends ExtensionPoint {

    /**
     * @param platformId 目标平台（调性不同：抖音要钩子、B 站要信息量、视频号要克制）
     * @return 含 title / description / tags 的键值
     */
    Map<String, Object> generate(String platformId, String scriptSummary,
                                 List<String> keyPoints, PluginContext ctx);

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
