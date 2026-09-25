package com.drama.plugin.mock.dist;

import org.pf4j.Extension;

/** TikTok（mock）。 */
@Extension
public class MockTiktokPlatform extends AbstractMockPlatform {
    @Override
    public String platformId() {
        return "tiktok";
    }

    @Override
    public String platformName() {
        return "TikTok";
    }
}
