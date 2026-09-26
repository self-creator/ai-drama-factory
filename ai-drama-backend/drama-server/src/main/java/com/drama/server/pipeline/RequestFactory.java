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
 *
 * <p><b>这是唯一的请求组装点</b>：11 个 StageHandler 全部经由这里。
 * 想给插件塞任何"非工序产物"的上下文（如市场调研摘要），都必须改这里——
 * 改编排器里的同名方法是**无效**的（历史上就踩过这个坑，见 README §2.12）。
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

        // 市场调研前置：只在剧本生成阶段注入。市场信息是"拍什么"的依据，
        // 对后续渲染/合成无意义（且会让提示词无谓变长）。无快照则不放键，
        // 插件读到 null 即"本次无市场参考"，不允许编造。
        if (stage == StageKey.SCRIPT && ctx.marketContext() != null
                && !ctx.marketContext().isBlank()) {
            upstream.put(StageRequest.MARKET_CONTEXT_KEY, ctx.marketContext());
        }

        return new StageRequest(ctx.projectId(), stage.name(), ctx.spec(), upstream, episodes, ctx.reuseAssets());
    }
}
