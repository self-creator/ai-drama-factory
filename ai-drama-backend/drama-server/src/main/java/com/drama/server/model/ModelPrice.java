package com.drama.server.model;

/**
 * 一条模型价格。
 *
 * <p>核心设计：三家的单位根本不可比（{@code 元/个} vs {@code 元/百万 token} vs {@code 倍率}），
 * 所以这里把每条价格折算成一个标量 {@link #estCostYuanPerCall}（一次调用约多少钱，按本项目典型用量），
 * **只有它参与排序**；官方原样单价保留在 {@link #priceYuan} 做溯源，
 * 且**每条都带 sourceUrl**——不接受"凭记忆写数字"。
 *
 * @param providerId          平台 ID：silflow / volc-ark / workbuddy
 * @param providerName        平台中文名
 * @param capability          能力简名（ScriptGenerator / ImageGenerator …）
 * @param modelId             模型 ID，如 Qwen/Qwen3-8B
 * @param modelName           模型显示名
 * @param priceYuan           官方原样单价（字符串，因为口径各不同："0.5 元/百万 token"）
 * @param priceNotes          计价口径说明
 * @param estCostYuanPerCall  折算后的一次调用成本（元）—— **唯一参与成本排序的量**
 * @param estLatencySec       预估时延（秒）。{@link #latencyKey()} 用它做同价裁决与展示，
 *                            均衡策略用 {@link #latencyScore()}（对数归一化）参与加权
 * @param free                是否免费档。**只表达"不花钱"这个事实**——用于展示与质量档位判定，
 *                            **不参与成本排序**（成本排序一律看 {@code estCostYuanPerCall}）。
 *                            不变量：{@code free=true} 的条目必须把成本记为 {@code 0.0}
 * @param directCallable      **这个 provider 真的能被调到**（不是"有没有 URL"）。
 *                            silflow / volc-ark 走 HTTP 直连；WorkBuddy 无第三方端点，
 *                            走本项目的 Agent 交接通道（providerId 同为 workbuddy）。
 *                            通道没实现的能力不算可调用——把调不动的东西排进方案是骗人。
 * @param sourceUrl           价格出处 URL
 * @param manualOnly          **只可手动指定**，不参与自动选型。用于"能用但按项目纪律不该被自动选中"
 *                            的 provider——典型是本机的 MiniMax H3 预演档：免费(0 元)但单段 42 分钟，
 *                            任何"成本优先/均衡"策略都会选它（那是算法给的诚实答案，不是 bug），
 *                            于是必须由**产品决定**显式排除，而不是靠调公式或改标记去骗过算法。
 *                            <p>它**不是** {@code directCallable=false}：后者语义是"调不动"，
 *                            而 manualOnly 的条目**完全能调到**、也**仍出现在目录与自检里**，
 *                            只是不进自动候选。两者混用会让"调不动"和"不想自动选"无法分辨。
 */
public record ModelPrice(
        String providerId,
        String providerName,
        String capability,
        String modelId,
        String modelName,
        String priceYuan,
        String priceNotes,
        Double estCostYuanPerCall,
        Integer estLatencySec,
        boolean free,
        boolean directCallable,
        String sourceUrl,
        boolean manualOnly
) {

    /**
     * 兼容构造：不传 {@code manualOnly} 时默认**参与**自动选型（保持既有行为）。
     *
     * <p>保留它是为了不让"新增一个维度"变成"改一遍所有登记点"——
     * 目录里有几十条，绝大多数本就该参与自动选型。
     */
    public ModelPrice(String providerId, String providerName, String capability, String modelId,
                      String modelName, String priceYuan, String priceNotes,
                      Double estCostYuanPerCall, Integer estLatencySec, boolean free,
                      boolean directCallable, String sourceUrl) {
        this(providerId, providerName, capability, modelId, modelName, priceYuan, priceNotes,
                estCostYuanPerCall, estLatencySec, free, directCallable, sourceUrl, false);
    }

    /** 成本未知的排序键 —— 沉底（1e9 元/次，任何真实单价都够不着）。 */
    public static final double COST_UNKNOWN = 1e9;

    /**
     * 时延评分的参考点（秒）：**恰好 1 小时记 1.0**。
     *
     * <p>它是"刻度"，**不是上限** —— 更慢的继续增长（8 小时 ≈ 1.25）。见 {@link #latencyScore()}。
     */
    public static final int LATENCY_REF_SEC = 3600;

    /** 时延未填写时按"极慢"处理（评分口径，约 1e6 倍参考点）——不能因为"没写"就显得快。 */
    public static final double LATENCY_UNKNOWN = 1e6;

    /**
     * 成本排序键（越小越省）。
     *
     * <pre>
     * 已知折算成本 → 直接按它升序（免费档就是 0.0，靠"成本确为 0"取胜）
     * 成本未知     → COST_UNKNOWN 沉底
     * </pre>
     *
     * <p>★ 这里**不再为 {@code free} 单独开一档特权**（旧实现是 {@code if (free) return -1.0}）。
     * 那样写有两个后果，第二个是真缺陷：
     *
     * <ol>
     *   <li>语义上，"免费"被同时当成"不花钱"和"应该被自动选中"。后者根本不该由成本字段决定——
     *       "能不能进自动产线"是**资格问题**（可不可直连、时延是否可接受），
     *       见 {@link #selectable()} 与选型器的时延闸门。</li>
     *   <li>它与本方法自己的第三档**直接矛盾**：一条 {@code free=true} 但
     *       {@code estCostYuanPerCall == null} 的条目（积分倍率口径，官方不公开倍率换多少钱）
     *       会拿到 -1.0 置顶，而下面明明写着"成本未知要沉底"。
     *       等于**"成本未知"靠一个布尔就换到了"成本最低"的位置**。</li>
     * </ol>
     *
     * <p>改后的不变量：**免费档必须把 {@code estCostYuanPerCall} 记成 0.0**
     * （0 倍率换算是确定的 0 元，不是猜的）；成本确实未知就如实沉底。
     * 这条不变量由 {@code ModelSelectorTest} 与 {@code docs/verify-model-selector.sh} 守住。
     */
    public double costRankKey() {
        if (estCostYuanPerCall == null) {
            return COST_UNKNOWN;
        }
        return Math.max(0.0, estCostYuanPerCall);
    }

    /**
     * 时延评分（0 起，越大越慢；约 1.0 = 1 小时）。
     *
     * <p>★ **刻意不设饱和上限。** 旧实现是 {@code Math.min(sec, 600) / 600.0}：
     * 600 秒小于所有视频类条目的时延，于是 **10 分钟、42 分钟、8 小时拿到的分数完全相同
     * （都是 1.0）** —— 均衡策略对"免费但极慢"的候选彻底无感，时间量级被抹平。
     *
     * <p>改用对数压缩 {@code log1p(sec) / log1p(LATENCY_REF_SEC)}：**严格单调、没有上界**。
     * 取对数是为了让 1 秒 ~ 1 小时这一段（占绝大多数调用）仍有分辨力，
     * 同时不至于让"几小时"一项就把成本项压成无关紧要。
     */
    public double latencyScore() {
        if (estLatencySec == null) {
            return LATENCY_UNKNOWN;
        }
        return Math.log1p(Math.max(0, estLatencySec)) / Math.log1p(LATENCY_REF_SEC);
    }

    /** 原始时延（秒）：用于 TIME_FIRST 排序、时延闸门与展示；没写时延的垫底。 */
    public int latencyKey() {
        return estLatencySec == null ? Integer.MAX_VALUE : estLatencySec;
    }

    /**
     * "可以参与选型"= 可直连 + 价格口径有出处。
     *
     * <p>注意它**不回答**"能不能被自动选中"——那是 {@link #selectable()} 再叠加时延闸门之后的问题，
     * 由选型器决定。把两件事混在一个地方，就会出现"免费就自动置顶"那种假象。
     */
    public boolean selectable() {
        return directCallable && sourceUrl != null && !sourceUrl.isBlank();
    }

    /**
     * "可以进**自动**候选"= {@link #selectable()} 且不是 {@link #manualOnly()}。
     *
     * <p>★ 为什么要在 {@code selectable()} 之外再分一层：这是两个不同的问题。
     * <ul>
     *   <li>{@code selectable()} —— <b>能力问题</b>："这东西调得动吗、价格有出处吗"。
     *       答案为否的条目（如火山方舟没实现的 TTS）根本不该进候选。</li>
     *   <li>{@code autoSelectable()} —— <b>意志问题</b>："我们允不允许它被自动选中"。
     *       答案为否的条目**调得动、也该出现在目录里**（用户可能就想手选它），
     *       只是不参与"替用户做决定"的那一步。</li>
     * </ul>
     *
     * <p>本机 H3 正是后者的第一个实例：{@code free=true}、{@code estCostYuanPerCall=0.0}、
     * 时延 2549 秒。按 {@code BALANCED} 实算它**确实会胜出**（成本项 0 + 时延项 0.479，
     * 小于硅基流动的 0.558）——那是算法在既有维度上给出的诚实答案，
     * 而"要不要让整条视频产线默认跑每段 42 分钟"是**产品决定**，不该靠篡改公式来表达。
     */
    public boolean autoSelectable() {
        return selectable() && !manualOnly;
    }
}
