package com.drama.server.pipeline;

import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.StageRequest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 由 {@link PipelineContext} 组装喂给插件的 {@link StageRequest}。
 *
 * <p>抽成静态工厂是为了让每个 StageHandler 都能独立构造请求，不必反向依赖编排器
 * （处理器依赖编排器会形成环）。
 */
public final class RequestFactory {

    private RequestFactory() {
    }

    public static StageRequest build(PipelineContext ctx, StageKey stage) {
        Map<String, String> upstream = new LinkedHashMap<>();
        ctx.outcomes().forEach((k, v) -> {
            if (v.payloadJson() != null) {
                upstream.put(k, v.payloadJson());
            }
        });
        List<Integer> episodes = new ArrayList<>();
        for (int i = 1; i <= ctx.spec().episodeCount(); i++) {
            episodes.add(i);
        }
        return new StageRequest(ctx.projectId(), stage.name(), ctx.spec(), upstream, episodes, ctx.reuseAssets());
    }
}
