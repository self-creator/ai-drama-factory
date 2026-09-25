package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;

/**
 * BGM 配乐能力（工序 BGM）。
 *
 * <p>没有曲库时**必须返回 null 并让宿主清掉残留 URI**——宁可明确"没有"，不要静默"假的"（复盘 §1.3）。
 */
public interface BgmProvider extends ExtensionPoint {

    /** 返回 {@code null} 表示没有可用曲库（明确没有 ≠ 静默返回假文件）。 */
    StageResult bgm(StageRequest request, PluginContext ctx);

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
