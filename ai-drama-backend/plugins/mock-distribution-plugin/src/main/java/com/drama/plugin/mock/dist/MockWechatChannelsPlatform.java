package com.drama.plugin.mock.dist;

import org.pf4j.Extension;

/**
 * 微信视频号（mock）。
 *
 * <p>★ platformId 必须是 {@code wechat_channels}（下划线），与 real 插件**逐字符一致**。
 * 历史上这里写成连字符，导致同一平台在列表里出现两条（复盘 §3.3）。
 */
@Extension
public class MockWechatChannelsPlatform extends AbstractMockPlatform {
    @Override
    public String platformId() {
        return "wechat_channels";
    }

    @Override
    public String platformName() {
        return "微信视频号";
    }
}
