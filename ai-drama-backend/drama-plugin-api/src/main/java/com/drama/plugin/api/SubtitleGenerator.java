package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;

/** 字幕生成能力（工序 SUBTITLE）。时间轴以实测配音时长为准。 */
public interface SubtitleGenerator extends ExtensionPoint {

    StageResult subtitle(StageRequest request, PluginContext ctx);

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
