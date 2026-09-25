package com.drama.plugin.mock.media;

import com.drama.plugin.api.BgmProvider;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import org.pf4j.Extension;

/**
 * BGM 配乐（mock）。
 *
 * <p>★ 这个实现返回 {@code null}，而且**这是刻意的、正确的行为**。
 *
 * <p>复盘 §1.3 的事故是："mock 的配乐是 21 字节的假 mp3"。根因是当时 mock 插件
 * 为了"让流程看起来完整"返回了一个假音频，结果成片里混进了一段噪音——
 * 接口全绿、日志无错，只有人耳能发现。
 *
 * <p>mock 环境下没有曲库，就是没有。诚实地回 null，让宿主清掉残留 URI、
 * 让界面显示"无 BGM"，远好过静默塞一个假文件。
 */
@Extension
public class MockBgmProvider implements BgmProvider {

    @Override
    public String providerId() {
        return "mock-media";
    }

    @Override
    public int order() {
        return 900;
    }

    @Override
    public StageResult bgm(StageRequest request, PluginContext ctx) {
        // null == "本 provider 没有可用曲库"，宿主据此清理上一轮残留的 BGM 资产引用
        return null;
    }
}
