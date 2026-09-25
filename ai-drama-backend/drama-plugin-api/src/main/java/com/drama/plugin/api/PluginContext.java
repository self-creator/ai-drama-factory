package com.drama.plugin.api;

import java.nio.file.Path;

/**
 * 宿主交给插件的运行时入口。
 *
 * <p>这是两个 classloader 世界之间**唯一**的官方握手点：插件在 PF4J 独立 classloader 里
 * **拿不到** Spring Environment，所以配置只能从这里拿，或者自己读 System property / 环境变量。
 * 两套通道混用会静默失效（复盘 §2.2），故这里只暴露"插件该用的那套"。
 */
public interface PluginContext {

    /** 插件 id，如 {@code drama.real-model}。 */
    String pluginId();

    /**
     * 读配置。查找顺序：{@code System.getProperty} → {@code System.getenv} → 默认值。
     *
     * @param property 形如 {@code drama.model.ffmpeg-path}（JVM 参数写法同理，用 -D 传）
     * @param envVar   备用环境变量名，如 {@code FFMPEG_PATH}
     */
    String config(String property, String envVar, String defaultValue);

    default String config(String property, String defaultValue) {
        return config(property, null, defaultValue);
    }

    /** 媒体落地根目录（宿主统一管理，插件不要自己挑路径）。 */
    Path mediaDir();

    /** 中间产物目录（ffmpeg 工作区等）。 */
    Path workDir();

    /** 进度上报。 */
    ProgressReporter progress();
}
