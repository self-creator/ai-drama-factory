package com.drama.plugin.mock.dist;

import org.pf4j.Extension;

/** 抖音（mock）。 */
@Extension
public class MockDouyinPlatform extends AbstractMockPlatform {
    @Override
    public String platformId() {
        return "douyin";
    }

    @Override
    public String platformName() {
        return "抖音";
    }
}
