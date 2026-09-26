package com.drama.plugin.api;

import com.drama.plugin.api.dto.OptimizeRequest;
import com.drama.plugin.api.dto.OptimizeResult;
import org.pf4j.ExtensionPoint;

/**
 * 文本优化能力：把用户手写或机器生成的一段文本，按用户给的方向改得更好。
 *
 * <p><b>为什么单独抽一个能力，而不是复用 ScriptGenerator。</b>
 * ScriptGenerator 的输入是"题材"、输出是"整部剧本"——它做的是**无中生有**。
 * 而人工干预要的是**锦上添花**：用户已经写好了，只想让 AI 帮着把画面感、节奏、口吻改一改。
 * 两者的输入形态和失败语义都不一样：生成失败等于这个项目跑不下去，
 * 优化失败只等于"这个按钮没生效"，绝不能因此毁掉用户已有的稿子。
 *
 * <p>所有实现都必须遵守一条：**优化结果只是候选，是否采纳由用户决定**。
 * 所以这里的返回值不允许直接写库。
 */
public interface TextOptimizer extends ExtensionPoint {

    /** provider 标识（mock-script / silflow / volc-ark …）。 */
    String providerId();

    /** 排序权重，越小越优先。真实 LLM 应显著小于 mock。 */
    default int order() {
        return 0;
    }

    OptimizeResult optimize(OptimizeRequest request, PluginContext ctx);
}
