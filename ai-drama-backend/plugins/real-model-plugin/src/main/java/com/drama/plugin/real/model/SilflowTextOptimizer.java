package com.drama.plugin.real.model;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.TextOptimizer;
import com.drama.plugin.api.dto.OptimizeRequest;
import com.drama.plugin.api.dto.OptimizeResult;
import org.pf4j.Extension;

/**
 * 文本优化（真实）：走 silflow 的对话补全做语义级润色。
 *
 * <p>与 mock 的规则式实现相比，这里能做的是"读懂再改"：知道台词该像人说话、
 * 知道画面描述缺的是景别而不是形容词。代价是慢（数秒到十几秒）且要花钱，
 * 所以它排在 mock 前面、只在配好凭证时才该被选中。
 *
 * <p>解析上刻意保守：LLM 多回一个"优化后："前缀或一对引号，直接存进去就会污染剧本。
 * 这里只剥掉确定无歧义的包装（代码块围栏、成对引号），**不改动正文**——
 * 宁可留一点包装让人自己删，也不做可能吃掉正文的"智能清洗"。
 */
@Extension
public class SilflowTextOptimizer implements TextOptimizer, Probeable {

    /**
     * 自检：本 provider 走硅基流动 HTTP，只验证 key 与端点
     * （限免模型单 token 调用，成本≈0），**不产生任何付费生成**。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return SilflowProbe.llm(ctx, "文本优化");
    }

    @Override
    public String providerId() {
        return "silflow";
    }

    /** 真实 LLM 优先于 mock 的规则式实现。 */
    @Override
    public int order() {
        return 100;
    }

    private static final String SYSTEM = """
            你是中文竖屏短剧的资深文本编辑。你的唯一任务是润色用户给出的文本。

            硬性要求：
            1. 只输出润色后的正文。不要解释、不要加引号、不要 markdown 代码块、不要"优化后："这类前缀。
            2. 保持原意与信息量，不新增人物或改动人物关系。
            3. 若原文是画面描述/首帧提示词，要具体到景别、光线、动作与环境细节。
            4. 若原文是台词，要符合人物口吻、便于朗读，避免书面腔。
            5. 长度与原文相当，除非用户明确要求扩写或压缩。
            """;

    @Override
    public OptimizeResult optimize(OptimizeRequest request, PluginContext ctx) {
        String instruction = request.instruction() == null || request.instruction().isBlank()
                ? "增强画面感与节奏，保持原意" : request.instruction();

        String user = "【所属工序】" + request.stage() + "\n"
                + "【字段】" + (request.field() == null ? "未指定" : request.field()) + "\n"
                + "【项目上下文】" + (request.contextJson() == null ? "无" : request.contextJson()) + "\n"
                + "【用户要求】" + instruction + "\n"
                + "【原文】\n" + request.text();

        String cleaned = SilflowLlm.withRetry("文本优化", () -> {
            String out = stripWrapper(SilflowLlm.chat(ctx, SYSTEM, user));
            if (out.isBlank()) {
                throw new IllegalStateException("silflow 文本优化返回空内容");
            }
            return out;
        });
        return OptimizeResult.of(providerId(), cleaned,
                "由 silflow（" + SilflowLlm.model(ctx) + "）语义润色；要求：" + instruction);
    }

    /** 只剥掉确定无歧义的包装：代码块围栏、整段被一对引号包起来。 */
    static String stripWrapper(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.startsWith("```")) {
            int firstBreak = s.indexOf('\n');
            if (firstBreak > 0) {
                s = s.substring(firstBreak + 1);
            }
            int fence = s.lastIndexOf("```");
            if (fence >= 0) {
                s = s.substring(0, fence);
            }
            s = s.trim();
        }
        if (s.length() > 1
                && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("「") && s.endsWith("」")))) {
            s = s.substring(1, s.length() - 1).trim();
        }
        return s;
    }
}
