package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import com.drama.plugin.api.dto.ScriptDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;

/**
 * 剧本生成能力（工序 SCRIPT）。
 *
 * <p>所有生产类能力都遵循同一形状：吃一个 {@link StageRequest}，吐一个 {@link StageResult}。
 * 失败一律**抛异常**——"用兜底逻辑对用户体验不好"是全链路的产品原则（复盘 §4）。
 */
public interface ScriptGenerator extends ExtensionPoint {

    StageResult generate(StageRequest request, PluginContext ctx);

    /** 子能力名，用于路由与覆盖度披露（mock 口径写 "mock-script"）。 */
    default String providerId() {
        return getClass().getSimpleName();
    }

    /** 优先级：数值小者优先。多 provider 抢同一能力时用它兜底排序。 */
    default int order() {
        return 100;
    }

    /** 便于插件做结构化解析，默认留空由宿主统一反序列化。 */
    default ScriptDto parse(String payloadJson) {
        return null;
    }
}
