package com.drama.plugin.mock.dist;

import org.pf4j.Extension;

/** 快手（mock）。 */
@Extension
public class MockKuaishouPlatform extends AbstractMockPlatform {
    @Override
    public String platformId() {
        return "kuaishou";
    }

    @Override
    public String platformName() {
        return "快手";
    }
}
