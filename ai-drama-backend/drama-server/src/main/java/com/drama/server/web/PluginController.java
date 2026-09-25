package com.drama.server.web;

import com.drama.server.plugin.PluginRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 插件：已加载插件与能力清单 / 热重载。 */
@RestController
@RequestMapping("/api/plugins")
public class PluginController {

    private final PluginRegistry pluginRegistry;

    public PluginController(PluginRegistry pluginRegistry) {
        this.pluginRegistry = pluginRegistry;
    }

    /** 已加载插件与能力清单（含 mock 覆盖度披露）。 */
    @GetMapping
    public Map<String, Object> list() {
        return pluginRegistry.snapshot();
    }

    /**
     * 热重载插件（丢入新 jar 后调用，无需重启）。
     *
     * <p>公开接口是刻意的：插件开发循环里"打包 → 拷 jar → 重载"被调用得极频繁，
     * 每次都要求先登录会把开发体验毁掉。生产环境应加回鉴权。
     */
    @PostMapping("/reload")
    public Map<String, Object> reload() {
        return pluginRegistry.reload();
    }
}
