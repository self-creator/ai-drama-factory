package com.drama.plugin.real.dist;

import org.pf4j.Extension;

/** 小红书（真实，需 access token）。 */
@Extension
public class XiaohongshuPlatform extends AbstractRealPlatform {
    @Override
    public String platformId() {
        return "xiaohongshu";
    }

    @Override
    public String platformName() {
        return "小红书";
    }

    @Override
    protected String accessTokenProperty() {
        return "drama.dist.xiaohongshu.access-token";
    }

    @Override
    protected String accessTokenEnv() {
        return "XIAOHONGSHU_ACCESS_TOKEN";
    }
}
