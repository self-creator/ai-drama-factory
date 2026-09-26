package com.drama.plugin.real.model;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.util.Json;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 硅基流动 provider 的连通性自检。
 *
 * <p>★ 核心约束：**自检绝不能花钱**。本平台上最贵的模型是图生视频
 * （{@code Wan2.2-I2V-A14B}，2 元/段），自检里真跑一次就是真金白银；
 * 而"点了测试才发现不通"正是自检存在的意义，不能让它本身成为风险。
 *
 * <p>所以采用**一次极廉价调用**验证 key，而不是依赖：
 * <ul>
 *   <li>只查 {@code /v1/models} —— 那是公开目录，**不带 key 也能拿到**，
 *       于是"key 填错了"这个最常见的故障它根本发现不了（假阳性）。</li>
 *   <li>猜一个余额/账户端点 —— 端点的存在性本身未经确认，探测失败时
 *       分不清"key 无效"还是"端点不存在"。</li>
 * </ul>
 * 实际做法：用**限免文本模型** {@code Qwen/Qwen3-8B} 发一次
 * {@code max_tokens=1} 的对话补全。它证明了三件事——端点可达、key 被接受、
 * 该账号确实能发起推理；成本按限免价折算≈0（即便计费也只消耗个位数 token）。
 *
 * <p>本自检**不**校验"目标模型是否在当前套餐内"：那需要解析模型目录，
 * 多一次几百 KB 的往返，会拖慢交互；而且模型下架是很低频的故障，
 * 真发生时上游会以明确报错暴露，不需要靠自检兜。
 */
final class SilflowProbe {

    /** 鉴权探针用的限免模型：选它是因为便宜且长期在线，不是因为它参与任何生产流程。 */
    private static final String AUTH_PROBE_MODEL = "Qwen/Qwen3-8B";

    private static final Duration TIMEOUT = Duration.ofSeconds(25);

    private SilflowProbe() {
    }

    /** 文本类 provider（共用 {@code SilflowLlm} 的模型配置）。 */
    static ProbeResult llm(PluginContext ctx, String what) {
        return check(ctx, what, SilflowLlm.model(ctx));
    }

    /**
     * @param what    这个能力做什么（写进结论，让人知道探的是哪条路）
     * @param modelId 该 provider 实际使用的模型 id（写进结论供核对，不参与校验）
     */
    static ProbeResult check(PluginContext ctx, String what, String modelId) {
        SilflowClient client = new SilflowClient(ctx);
        if (!client.ready()) {
            return ProbeResult.fail("未配置硅基流动 API Key，" + what + "无法调用",
                    "设置 -Ddrama.model.silflow.api-key=<key> 或环境变量 SILFLOW_API_KEY（勿写进代码）");
        }

        try {
            authProbe(client);
        } catch (RuntimeException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            if (msg.contains("HTTP 401") || msg.contains("HTTP 403")) {
                return ProbeResult.fail("API Key 无效或无权访问（" + what + "）",
                        msg);
            }
            return ProbeResult.fail("硅基流动接口不可达，" + what + "无法调用",
                    msg);
        }

        return ProbeResult.ok("Key 有效，" + what + "可用（模型 " + modelId + "）",
                "鉴权探针：" + AUTH_PROBE_MODEL + " 单 token 调用；成本≈0");
    }

    /** 真发一次最小请求：证明确实能起推理，而不只是"填了个字符串"。 */
    private static void authProbe(SilflowClient client) {
        String body = Json.write(Map.of(
                "model", AUTH_PROBE_MODEL,
                "messages", List.of(Map.of("role", "user", "content", "ping")),
                "max_tokens", 1));
        client.postJson("/chat/completions", body, TIMEOUT);
    }
}
