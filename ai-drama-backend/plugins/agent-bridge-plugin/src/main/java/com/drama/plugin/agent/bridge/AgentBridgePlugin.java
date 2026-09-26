package com.drama.plugin.agent.bridge;

import org.pf4j.Plugin;
import org.pf4j.PluginWrapper;

/**
 * WorkBuddy Agent 交接通道插件入口。
 *
 * <p>它登记的 providerId 是 {@code workbuddy}，但**不直连任何 WorkBuddy HTTP 端点**——
 * 因为 WorkBuddy 的模型通道是"应用前端 + publishableKey + 精确 Origin 校验"的形态，
 * 后端服务没有同源上下文，调不动（详见 {@link AgentBridge} 的类注释）。
 * 所以这里换一条路：把"要模型做的事"落成一个**文件契约**，由 WorkBuddy 智能体产出后回写，
 * 宿主再把它当成普通插件产出继续往下走。
 */
public class AgentBridgePlugin extends Plugin {

    public AgentBridgePlugin(PluginWrapper wrapper) {
        super(wrapper);
    }
}
