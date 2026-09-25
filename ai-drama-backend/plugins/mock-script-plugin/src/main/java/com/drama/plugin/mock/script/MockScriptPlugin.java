package com.drama.plugin.mock.script;

import org.pf4j.Plugin;
import org.pf4j.PluginWrapper;

/**
 * mock-script 插件入口。
 *
 * <p>PF4J 要求一个 {@link Plugin} 子类；所有能力实现通过 {@code @Extension} 注解被容器扫描。
 * 这里刻意不做任何初始化——"零依赖、零配置也能跑"是本插件存在的全部意义。
 */
public class MockScriptPlugin extends Plugin {

    public MockScriptPlugin(PluginWrapper wrapper) {
        super(wrapper);
    }
}
