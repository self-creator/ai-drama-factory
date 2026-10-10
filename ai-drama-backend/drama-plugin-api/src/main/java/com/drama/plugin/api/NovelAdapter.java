package com.drama.plugin.api;

import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import org.pf4j.ExtensionPoint;

/**
 * 小说直通（2026-10-09）：一段小说正文 → 事件图谱 + 分镜表（prodline 契约）。
 *
 * <p>这是「ai-drama 创作前台」与「prodline-java 流程引擎」的握手能力：前台用户粘贴一章
 * 或几章小说，本能力做两件事——①编剧拆解（事件图谱，门禁 EventGraph 的输入）；
 * ②分镜拆分（storyboard JSON，门禁 StoryboardGate 的输入）。产出自校验通过后才
 * 给用户确认清单；用户确认后落项目侧文件，交 prodline 引擎跑下游生成。
 *
 * <p>★ 输出 JSON 必须直接对齐 prodline 门禁 schema（不要自造格式再转换）：
 * <pre>
 * events:     {"novel":"书名","events":[{"id":"ev01","chapter":1,"title":"…","summary":"…","chars":["角色"]},…]}
 * storyboard: {"novel":"书名","chars":{"角色名":"外貌/服装锚点描述"}, "scenes":["场景ID"],
 *              "shots":[{"id":1,"shot_id":"xd-01","visual":"画面","visualBasis":"原著依据",
 *                        "characters":["角色"],"lines":["台词"],"frames":72,"events":["ev01"]},…]}
 * </pre>
 */
public interface NovelAdapter extends ExtensionPoint {

    /** 上游键：小说正文（一章或几章，纯文本）。 */
    String NOVEL_TEXT_KEY = "NOVEL_TEXT";

    /** 上游键：作品标题（可空；空则由 LLM 从正文自拟）。 */
    String NOVEL_TITLE_KEY = "NOVEL_TITLE";

    StageResult adapt(StageRequest request, PluginContext ctx);

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
