package com.drama.plugin.real.dist;

import com.drama.plugin.api.DistributionPlatform;
import com.drama.plugin.api.PluginContext;

/**
 * 真实平台发布基类（B 站 / 小红书）。
 *
 * <p>★ 核心设计：**没配 key 就 {@code ready()=false}，绝不"假装成功"**。
 *
 * <p>复盘里那条定式说得很清楚："插件只要放进 plugins/ 就会注册，但没配 key 的平台一调用就 401
 * ——让算法把它选出来比'没得选'更糟"。所以这里把"是否配置好凭证"前置成一种**可查询的能力**：
 * 未就绪的平台仍会出现在列表里（让人知道"支持这个平台，只是还没配"），
 * 但 {@code ready()} 为 false，不做"可用平台"白名单，也不会被自动选中。
 *
 * <p>凭证只从 {@code PluginContext.config(...)} 读（System property → 环境变量），
 * **不写进代码、不落库**。这是插件侧唯一能拿到配置的通道（PF4J 独立 classloader 拿不到 Spring Environment，复盘 §2.2）。
 */
abstract class AbstractRealPlatform implements DistributionPlatform {

    @Override
    public String providerId() {
        return "real-distribution";
    }

    @Override
    public int order() {
        // 数值小者优先：真实平台排在 mock 之前
        return 100;
    }

    /** 凭证对应的 System property / 环境变量名。 */
    protected abstract String accessTokenProperty();

    protected abstract String accessTokenEnv();

    @Override
    public boolean ready() {
        return token() != null;
    }

    @Override
    public PublishResult publish(PublishRequest request, PluginContext ctx) {
        String token = token();
        if (token == null) {
            // 未授权就如实失败，而不是返回 success=true 让状态机以为发出去了
            return PublishResult.fail("平台 " + platformName()
                    + " 未授权：请设置 -D" + accessTokenProperty()
                    + " 或环境变量 " + accessTokenEnv());
        }
        if (request.videoUri() == null || request.videoUri().isBlank()) {
            return PublishResult.fail("成片 URI 为空，拒绝发布");
        }

        // 真实实现：走各平台开放接口上传 + 投稿。此处保留接线点与失败语义。
        return PublishResult.fail("真实上传通道尚未接入（已就绪，凭证校验通过）；"
                + "请在 " + getClass().getSimpleName() + " 中实现开放接口调用");
    }

    private String token() {
        // ctx 在 ready() 里拿不到，故直接读 System property / 环境变量（与 PluginContext 同一查找顺序）
        String v = System.getProperty(accessTokenProperty());
        if (v != null && !v.isBlank()) {
            return v;
        }
        String e = System.getenv(accessTokenEnv());
        return (e == null || e.isBlank()) ? null : e;
    }
}
