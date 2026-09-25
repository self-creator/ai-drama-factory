package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;

/**
 * 成片合成能力（工序 COMPOSE）。整条流水线最贵的一道——前面所有图/视频/配音的钱都花在它之前。
 *
 * <p>落地时踩过三个坑，实现者必须避开（复盘 §1.1 / §1.2）：
 * <ol>
 *   <li>**不能**只取第一条音轨：每条音轨都要 {@code -i} 并混入，且用 {@code apad} 补无限长音频；</li>
 *   <li>{@code -shortest} 会以最短流为准，把 10s 视频砍成 1.85s——多音轨场景慎用；</li>
 *   <li>BGM 路径**漏了 `-i`** 会被 ffmpeg 当成输出文件；有音轨时混音失败必须**判定阶段失败**，
 *       而不是静默降级成"纯视频拼接"。</li>
 * </ol>
 */
public interface VideoComposer extends ExtensionPoint {

    StageResult compose(StageRequest request, PluginContext ctx);

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
