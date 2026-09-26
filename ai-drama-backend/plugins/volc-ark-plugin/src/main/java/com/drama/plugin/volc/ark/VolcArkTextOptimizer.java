package com.drama.plugin.volc.ark;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.TextOptimizer;
import com.drama.plugin.api.dto.OptimizeRequest;
import com.drama.plugin.api.dto.OptimizeResult;
import org.pf4j.Extension;

/**
 * 文本优化（真实）：走火山方舟的对话补全做语义级润色。
 *
 * <p>与 silflow 版是同一条链路的不同入口（提示词与清洗逻辑共用一套约定），
 * 差别只在鉴权与 {@code model} 取值——方舟填的是推理接入点 ID。
 *
 * <p>未配置凭证时**直接抛错**，不回落任何本地实现：
 * "点了优化、界面显示成功、其实什么都没做"是这里最不能接受的失败形态。
 */
@Extension
public class VolcArkTextOptimizer implements TextOptimizer {

    @Override
    public String providerId() {
        return "volc-ark";
    }

    @Override
    public int order() {
        return 110;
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

        String out = VolcArkLlm.chat(ctx, SYSTEM, user);
        String cleaned = stripWrapper(out);
        if (cleaned.isBlank()) {
            throw new IllegalStateException("火山方舟文本优化返回空内容");
        }
        return OptimizeResult.of(providerId(), cleaned,
                "由火山方舟语义润色；要求：" + instruction);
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
