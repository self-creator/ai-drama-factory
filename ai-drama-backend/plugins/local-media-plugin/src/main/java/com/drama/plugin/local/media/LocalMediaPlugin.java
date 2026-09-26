package com.drama.plugin.local.media;

import org.pf4j.Plugin;
import org.pf4j.PluginWrapper;

/**
 * local-media 插件入口：**不需要任何模型**的三道本地能力。
 *
 * <p>这三道工序的共同点是"答案由计算得出，而不是由模型生成"，所以不该走模型：
 * <ul>
 *   <li><b>字幕</b>（{@link LocalSubtitleGenerator}）：时间轴 = 实测配音时长 × 各句字数占比。
 *       模型只会按字数"猜"，而 ffmpeg 量的是真值。</li>
 *   <li><b>BGM</b>（{@link LocalBgmProvider}）：ffmpeg 合成和弦垫。硅基流动 98 个模型里
 *       音乐类为 0，模型路线对这道工序根本不存在。</li>
 *   <li><b>质量门禁</b>（{@link LocalQualityInspector}）：技术质检（黑帧/静音/时长/音轨/分辨率）
 *       是纯测量，本地比模型可靠；只有"画面是否符合分镜意图"才需要视觉模型。</li>
 * </ul>
 *
 * <p>providerId 刻意叫 {@code local-media} 而非 {@code mock-*}：它产出的是**真产物**
 * （真 SRT、真 mp3），内核据此不再把它算作 mock 覆盖（{@code DramaKernel.isMock} 按名字含
 * "mock" 判定），覆盖度接口也就不会再把这三项列为"模拟数据"。
 */
public class LocalMediaPlugin extends Plugin {

    public LocalMediaPlugin(PluginWrapper wrapper) {
        super(wrapper);
    }
}
