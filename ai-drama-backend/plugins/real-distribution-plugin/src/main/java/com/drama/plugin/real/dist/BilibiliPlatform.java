package com.drama.plugin.real.dist;

import org.pf4j.Extension;

/** B 站（真实，需 access token）。 */
@Extension
public class BilibiliPlatform extends AbstractRealPlatform {
    @Override
    public String platformId() {
        return "bilibili";
    }

    @Override
    public String platformName() {
        return "哔哩哔哩";
    }

    @Override
    protected String accessTokenProperty() {
        return "drama.dist.bilibili.access-token";
    }

    @Override
    protected String accessTokenEnv() {
        return "BILIBILI_ACCESS_TOKEN";
    }
}
