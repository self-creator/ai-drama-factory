package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;

/** 质量门禁能力（工序 QUALITY）。给镜头打分，不合格的要求重生成。 */
public interface QualityInspector extends ExtensionPoint {

    StageResult inspect(StageRequest request, PluginContext ctx);

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
