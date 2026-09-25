package com.drama.server.pipeline;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProgressReporter;
import com.drama.server.kernel.DramaKernel;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 宿主侧给插件用的上下文（流水线执行期）。
 *
 * <p>与 {@code PluginRegistry.PluginRuntimeContext} 是同一套语义，区别只在：那个用于装载期，
 * 这个用于**执行期**（需要带 projectId，进度才能落到正确的项目上）。
 */
public final class HostPluginContext implements PluginContext {

    private final String pluginId;
    private final Path mediaDir;
    private final ProgressReporter reporter;

    public HostPluginContext(String pluginId, String mediaRoot, ProgressReporter reporter) {
        this.pluginId = pluginId;
        this.mediaDir = Paths.get(mediaRoot).toAbsolutePath();
        this.reporter = reporter;
    }

    /** 按能力取当前生效 provider 的 id（写进 StageResult 用）。 */
    public static String providerIdOf(DramaKernel kernel, Capability capability) {
        return kernel.activeProviderId(capability).orElse("unknown");
    }

    @Override
    public String pluginId() {
        return pluginId;
    }

    @Override
    public String config(String property, String envVar, String defaultValue) {
        String v = System.getProperty(property);
        if (v != null && !v.isBlank()) {
            return v;
        }
        if (envVar != null) {
            v = System.getenv(envVar);
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return defaultValue;
    }

    @Override
    public Path mediaDir() {
        return mediaDir;
    }

    @Override
    public Path workDir() {
        return mediaDir.resolveSibling("work").toAbsolutePath();
    }

    @Override
    public ProgressReporter progress() {
        return reporter == null ? ProgressReporter.NOOP : reporter;
    }
}
