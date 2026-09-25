package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;

/** 配音合成能力（工序 TTS）。 */
public interface TtsEngine extends ExtensionPoint {

    StageResult synthesize(StageRequest request, PluginContext ctx);

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
