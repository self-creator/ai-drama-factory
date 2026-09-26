package com.drama.plugin.agent.bridge;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * workbuddy 交接通道的自检。
 *
 * <p>★ 这个通道的自检**只能探到这里**，而这一点必须说清楚。
 *
 * <p>交接的本质是"宿主往 inbox 写一个请求文件，等**外部**的 WorkBuddy 侧写回 outbox"。
 * 外部应答方在不在线、会不会回、回得对不对，都不是宿主能在一次快速自检里确认的 ——
 * 要确认就得真发一次请求并等到超时（默认很长），那是"跑一道工序"，不是"点一下测试"。
 *
 * <p>所以自检探的是**它自己这一侧能确定的部分**：通道目录树是否就绪且可写。
 * 这仍然有价值：{@code bridge-dir} 配错、路径无权限、磁盘只读这几类故障，
 * 都会在这里立刻暴露，而不是等流水线跑到那一环才卡住。
 *
 * <p>结论里**明确写出"外部应答方无法自检"**，不让人误以为绿了就代表端到端通了。
 * 这也是本项目的一贯做法：宁可说清楚探到了什么，也不给一个模糊的"连通正常"。
 */
final class BridgeProbe {

    private BridgeProbe() {
    }

    static ProbeResult check(PluginContext ctx, String what) {
        Path root = AgentBridge.root(ctx);
        try {
            Files.createDirectories(root);
            for (String sub : new String[]{"inbox", "outbox", "archive"}) {
                Path dir = root.resolve(sub);
                Files.createDirectories(dir);
                if (!Files.isWritable(dir)) {
                    return ProbeResult.fail("交接目录不可写：" + dir,
                            "检查 -Ddrama.model.workbuddy.bridge-dir 或环境变量 WORKBUDDY_BRIDGE_DIR");
                }
            }
            // 真写一个探针文件再删掉：只判 isWritable 会漏掉"目录在但写不进去"（磁盘满、只读挂载）
            Path probe = root.resolve("inbox").resolve(".probe-" + System.nanoTime());
            Files.writeString(probe, "probe");
            Files.deleteIfExists(probe);
        } catch (IOException e) {
            return ProbeResult.fail("交接通道目录不可用：" + root + "（" + e.getMessage() + "）",
                    "检查 -Ddrama.model.workbuddy.bridge-dir 或环境变量 WORKBUDDY_BRIDGE_DIR");
        }
        return ProbeResult.ok("交接通道目录就绪（" + what + "）：" + root,
                "本自检只确认宿主这一侧（inbox/outbox/archive 可写）；"
                        + "外部应答方是否在线无法在此确认 —— 那需要真跑一次工序。"
                        + "通道里没有应答方时，本能力会在实际调用时显式超时失败，不会静默返回假数据。");
    }
}
