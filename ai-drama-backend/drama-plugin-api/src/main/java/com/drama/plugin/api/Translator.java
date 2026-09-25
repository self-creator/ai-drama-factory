package com.drama.plugin.api;

import org.pf4j.ExtensionPoint;
import java.util.List;

/** 多语种翻译能力（运营类 MD）。用于"一键多语种（文案 + 整轨 SRT）"。 */
public interface Translator extends ExtensionPoint {

    /** 翻译一批文本，返回与 {@code texts} 等长的列表。 */
    List<String> translate(List<String> texts, String targetLang, PluginContext ctx);

    /** 支持的语种代码，如 zh-CN / en-US / ja-JP。 */
    List<String> supportedLanguages();

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
