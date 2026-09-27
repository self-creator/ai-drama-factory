package com.drama.plugin.h3.local;

import org.pf4j.Plugin;
import org.pf4j.PluginWrapper;

/**
 * h3-local 插件入口：把**本机自部署的 MiniMax H3** 接成一个"预演档"视频 provider。
 *
 * <p><b>为什么只注册 VideoGenerator 一个能力。</b>
 * H3 一次调用其实同时产出对白、音效、环境音，看上去覆盖了
 * {@code TtsEngine} / {@code BgmProvider} / {@code SoundFxProvider} / {@code LipSyncProcessor}
 * 四项 —— 但本插件**一个都不注册**。理由是本项目的选型模型是
 * "一工序一能力、一次调用一个 provider"：
 * 若按能力逐个注册，同一段视频会被**触发 5 次生成**（5 × 38 分钟）。
 * 音频覆盖应当由"工序由上游满足"的**显式声明**表达
 * （见 {@code docs/MiniMaxH3接入可行性报告.md} §5.4），
 * 而不是靠多注册几个空壳 provider 来制造"覆盖度很好看"的假象。
 *
 * <p><b>providerId 必须是 {@code h3-local}，绝不能写成 {@code local-h3}。</b>
 * 宿主 {@code DramaKernel.refreshBaseline} 把"providerId 以 {@code local} 开头"
 * 判定为**本地免密能力**并优先提升为基线路由。一旦命中该前缀，
 * H3 会成为 VIDEO 工序的默认 provider —— 整条产线在无人察觉的情况下每段等 38 分钟。
 * 这个前缀差别由门禁 {@code docs/verify-h3-local.sh} 断言守住。
 *
 * <p><b>定位来自实测，不是推测。</b> 23 条产物的元数据表明：单段 15 秒中位 37.6 分钟、
 * 输出 640×360、且一条 15 秒内部由 17 个独立片段拼接（会跳变）。
 * 因此它承担的是"付费前花 0 元看一眼运镜与节奏"，不是"替代正式出片"。
 */
public class H3LocalPlugin extends Plugin {

    public H3LocalPlugin(PluginWrapper wrapper) {
        super(wrapper);
    }
}
