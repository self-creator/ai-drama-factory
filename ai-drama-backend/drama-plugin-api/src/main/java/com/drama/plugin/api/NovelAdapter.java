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

    /** 上游键：第一段编剧产物 JSON（adaptStoryboard 的输入，adaptScreenplay 的产出）。 */
    String SCREENPLAY_JSON_KEY = "SCREENPLAY_JSON";

    /**
     * 上游键：内容审查工作流模式（2026-10-11）。
     * <ul>
     *   <li>{@code unrestricted}（缺省）——内容无审查：不注入任何平台合规约束，本地模型自由发挥；</li>
     *   <li>{@code platform}——平台合规：生成期注入平台审核红线约束（小说=番茄口径，分镜=红果短剧口径），
     *       含"原文含不宜直接呈现内容时做合规化改写"的指令。</li>
     * </ul>
     * 缺省/未知值一律按 unrestricted 处理——与 2026-10-11 之前的既有行为完全一致。
     */
    String REVIEW_MODE_KEY = "REVIEW_MODE";
    String REVIEW_MODE_UNRESTRICTED = "unrestricted";
    String REVIEW_MODE_PLATFORM = "platform";

    /** 一段式：小说 → 事件图谱 + 分镜表（旧入口，两段式齐跑）。 */
    StageResult adapt(StageRequest request, PluginContext ctx);

    /**
     * 两段式·第一段（编剧）：小说正文 → 事件图谱（不含分镜）。
     * 产出 payload：{"novel":"书名","events":{…EventGraph schema…}}——给用户确认后再进分镜。
     */
    default StageResult adaptScreenplay(StageRequest request, PluginContext ctx) {
        throw new UnsupportedOperationException("provider 不支持独立编剧阶段：" + providerId());
    }

    /**
     * 两段式·第二段（分镜）：小说正文 + 已确认的编剧产物 → 分镜表。
     * 上游必须带 {@link #NOVEL_TEXT_KEY} 与 {@link #SCREENPLAY_JSON_KEY}；
     * 产出 payload 与 {@link #adapt} 相同（novel/events/storyboard）。
     */
    default StageResult adaptStoryboard(StageRequest request, PluginContext ctx) {
        throw new UnsupportedOperationException("provider 不支持独立分镜阶段：" + providerId());
    }

    default String providerId() {
        return getClass().getSimpleName();
    }

    default int order() {
        return 100;
    }
}
