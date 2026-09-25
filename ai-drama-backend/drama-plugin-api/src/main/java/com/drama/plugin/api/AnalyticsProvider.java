package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;

/** 数据回传能力（运营类 DA）。把播放/互动/付费指标回传给宿主做快照。 */
public interface AnalyticsProvider extends ExtensionPoint {

    StageResult fetchMetrics(StageRequest request, PluginContext ctx);

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
