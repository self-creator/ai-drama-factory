package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;

/** 图生视频能力（工序 VIDEO）。 */
public interface VideoGenerator extends ExtensionPoint {

    StageResult video(StageRequest request, PluginContext ctx);

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
