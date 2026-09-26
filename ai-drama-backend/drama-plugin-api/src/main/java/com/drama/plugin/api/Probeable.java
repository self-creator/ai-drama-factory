package com.drama.plugin.api;

/**
 * 可选实现：provider 自己回答"我现在能不能被调通"。
 *
 * <p>★ 为什么要有这个接口：宿主原先用**反射**找无参 {@code probe()} 方法，
 * 而全仓库没有一个 provider 实现过它 —— 于是"连通性自检"永远走兜底分支，
 * 只回一句"provider 未实现 probe()，仅确认已注册可解析"。
 * 界面上是绿色的，结论却等于零：注册成功 ≠ 调得通。这属于本项目最贵的一类事故
 * （复盘 §2.1：接口全绿、产物是假的），只不过这次"假"的是自检本身。
 *
 * <p>★ 实现纪律（三条，都是硬要求）：
 * <ol>
 *   <li><b>绝不产生付费调用。</b> 视频模型 {@code Wan2.2-I2V-A14B} 是 2 元/段，
 *       自检里跑一次就是真金白银。正确做法是校验**前置条件**（凭证有效、目标模型在线、
 *       依赖的本地二进制可用），而不是真跑一次生成。</li>
 *   <li><b>必须在数秒内返回。</b> 用户是在"配模型"的交互里点它，
 *       不是提交一个后台任务。慢的自检会被当成卡死。</li>
 *   <li><b>失败必须说清原因</b>（key 没配 / key 无效 / 模型已下线 / 缺 ffmpeg），
 *       并给可执行的下一步。{@code ok=false} 时不要吞掉异常信息。</li>
 * </ol>
 *
 * <p>不实现本接口的 provider，宿主会退回"已注册即视为可解析"的弱结论，
 * 并在结果里**明确标注这是弱结论**，不冒充真实自检。
 */
public interface Probeable {

    /**
     * 自检。实现方不应抛异常，失败也用 {@link ProbeResult#fail} 返回。
     *
     * <p>为什么带 {@code ctx}：provider 是无状态的，配置只能从这里读
     * （{@code ctx.config(...)} 会依次查 System property → 环境变量）。
     * 这与其它 SPI 的形状一致（{@code bgm(request, ctx)}），
     * 也避免 provider 自己去碰 {@code System.getProperty} 造成两套通道混用（复盘 §2.2）。
     */
    ProbeResult probe(PluginContext ctx);
}
