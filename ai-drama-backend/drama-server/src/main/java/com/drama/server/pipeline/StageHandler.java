package com.drama.server.pipeline;

import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.StageResult;

/**
 * 一道工序的处理器。
 *
 * <p>分工是刻意的：**处理器负责"调用哪个能力 + 落库 + 事件"，插件负责"怎么生成"**。
 * 处理器里不含任何厂商细节，所以替换真实厂商时零改这里。
 */
public interface StageHandler {

    StageKey stage();

    StageResult execute(PipelineContext ctx);
}
