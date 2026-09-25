package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;

/** 音效能力（不绑定工序，由 IMAGE/VIDEO/COMPOSE 阶段按需调用）。 */
public interface SoundFxProvider extends ExtensionPoint {

    StageResult soundFx(StageRequest request, PluginContext ctx);

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
