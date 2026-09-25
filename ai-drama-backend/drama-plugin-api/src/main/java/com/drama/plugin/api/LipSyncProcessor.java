package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;

/**
 * 口型同步能力（不绑定工序，在 VIDEO 内按需调用）。
 *
 * <p>注意：真实模式下必须关闭（{@code --drama.pipeline.lipsync-enabled=false}），
 * 否则 mock 口型会**覆盖真实视频**（README 已把这条写进一键脚本的硬约束里）。
 */
public interface LipSyncProcessor extends ExtensionPoint {

    StageResult lipSync(StageRequest request, PluginContext ctx);

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
