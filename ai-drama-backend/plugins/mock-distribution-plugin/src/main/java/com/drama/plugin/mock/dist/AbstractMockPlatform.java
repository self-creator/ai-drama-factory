package com.drama.plugin.mock.dist;

import com.drama.plugin.api.DistributionPlatform;
import com.drama.plugin.api.PluginContext;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Mock 平台发布基类。
 *
 * <p>两条关键约定：
 *
 * <ol>
 *   <li><b>平台 ID 用下划线形式</b>（{@code wechat_channels} 而非 {@code wechat-channels}）。
 *       复盘 §3.3 的事故就是 mock 与 real 用了两种写法，导致同一平台被算成两个、
 *       前端下拉出现两个一模一样的"微信视频号"。宿主虽会归并，但从源头统一才是正解。</li>
 *   <li><b>约 8% 概率模拟限流失败，并且以"成功的 {@link PublishResult} 里 success=false"表达</b>，
 *       而不是抛异常。因为限流是**可预期的业务失败**，不是程序缺陷——它必须能被记录、
 *       被重试策略处理、并如实落终态。真抛异常会污染日志、让"服务异常"告警失去意义。</li>
 * </ol>
 */
abstract class AbstractMockPlatform implements DistributionPlatform {

    /** 限流失败概率（百分比）。可由 {@code drama.mock.dist.fail-rate} 覆盖，方便回归时调成全 0。 */
    private static final int DEFAULT_FAIL_RATE = 8;

    @Override
    public String providerId() {
        return "mock-distribution";
    }

    @Override
    public int order() {
        // mock 排在真实平台之后，真实平台就绪时优先使用
        return 800;
    }

    @Override
    public boolean ready() {
        // mock 平台永远就绪：有 key 才能发的是真实平台
        return true;
    }

    @Override
    public PublishResult publish(PublishRequest request, PluginContext ctx) {
        if (request.videoUri() == null || request.videoUri().isBlank()) {
            return PublishResult.fail("成片 URI 为空，拒绝发布");
        }

        int failRate = intConfig(ctx, "drama.mock.dist.fail-rate", DEFAULT_FAIL_RATE);
        if (failRate > 0 && ThreadLocalRandom.current().nextInt(100) < failRate) {
            // 刻意不抛异常：限流是业务失败，需要被重试与落终态，而不是当成程序缺陷
            return PublishResult.fail("平台限流（HTTP 429，mock 模拟）· 建议稍后重试");
        }

        String externalId = "mock-" + platformId() + "-" + request.projectId()
                + "-ep" + request.episodeNo() + "-" + (System.currentTimeMillis() % 100000);
        String permalink = "https://mock." + platformId() + ".example/watch/" + externalId;
        return PublishResult.ok(externalId, permalink);
    }

    private int intConfig(PluginContext ctx, String key, int fallback) {
        String raw = ctx.config(key, null, null);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
