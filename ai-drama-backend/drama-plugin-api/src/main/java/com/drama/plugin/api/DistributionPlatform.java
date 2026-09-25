package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;

/**
 * 分发平台能力（运营类 MD）。一个插件可登记多条（每平台一条，providerId 相同、platformId 不同）。
 *
 * <p>平台 ID 必须全局统一（如 `wechat_channels`）：mock 用 `wechat-channels`、real 用
 * `wechat_channels` 会让同一平台算两个，前端下拉出现两个一模一样的"抖音/视频号"（复盘 §3.3）。
 */
public interface DistributionPlatform extends ExtensionPoint {

    /** 平台唯一 ID，如 douyin / kuaishou / wechat_channels / tiktok / bilibili / xiaohongshu。 */
    String platformId();

    String platformName();

    /**
     * 发布一集。约 8% 概率模拟限流失败，**必须显式抛异常**（让调用方重试并落终态），
     * 不允许"失败返回 null 让上层当成功"。
     */
    PublishResult publish(PublishRequest request, PluginContext ctx);

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }

    /**
     * 是否已就绪（配好授权）。未就绪的平台仍会被登记，但 `/api/models/coverage`
     * 与平台列表会如实标注，不参与"可用平台"白名单。
     */
    default boolean ready() {
        return true;
    }

    record PublishRequest(
            String projectId,
            int episodeNo,
            String videoUri,
            String title,
            String description,
            java.util.List<String> tags
    ) {
    }

    record PublishResult(
            boolean success,
            String externalId,
            String message,
            String permalink
    ) {
        public static PublishResult ok(String externalId, String permalink) {
            return new PublishResult(true, externalId, "发布成功", permalink);
        }

        public static PublishResult fail(String message) {
            return new PublishResult(false, null, message, null);
        }
    }

    /** 运营类能力借用同一返回形状，便于统一落库。 */
    default StageResult asStageResult(PublishResult r) {
        return StageResult.of(providerId(),
                r.success() ? "发布成功: " + r.externalId() : "发布失败: " + r.message(),
                "{}");
    }
}
