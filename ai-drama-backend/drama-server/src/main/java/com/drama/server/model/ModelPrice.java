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
 * @param estCostYuanPerCall  折算后的一次调用成本（元）—— **唯一参与排序的量**
 * @param estLatencySec       预估时延（秒），同价时比它
 * @param free                是否免费档
 * @param directCallable      **这个 provider 真的能被调到**（不是"有没有 URL"）。
 *                            silflow / volc-ark 走 HTTP 直连；WorkBuddy 无第三方端点，
 *                            走本项目的 Agent 交接通道（providerId 同为 workbuddy）。
 *                            通道没实现的能力不算可调用——把调不动的东西排进方案是骗人。
 * @param sourceUrl           价格出处 URL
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
        String sourceUrl
) {

    /**
     * 成本排序键。
     *
     * <pre>
     * 免费       → -1      （无条件置顶：免费意味着这次生产不产生任何费用，无所谓"再省一点"）
     * 已知单价   → 单价升序
     * 成本未知   → 1e9     （沉底：无法证明它比别家便宜，就不该挤掉一个算得清账的选项）
     * </pre>
     *
     * <p>这个规则的每一档都有理由，不是随手排的：把"免费"排在很便宜的收费档后面，
     * 用户点"成本优先"却得到一个要花钱的方案，是算法在骗人。
     */
    public double costRankKey() {
        if (free) {
            return -1.0;
        }
        if (estCostYuanPerCall == null) {
            return 1e9;
        }
        return estCostYuanPerCall;
    }

    /** 同价时比时延；没写时延的垫底。 */
    public int latencyKey() {
        return estLatencySec == null ? Integer.MAX_VALUE : estLatencySec;
    }

    /** "可参与选型"= 可直连 + 价格口径有出处。 */
    public boolean selectable() {
        return directCallable && sourceUrl != null && !sourceUrl.isBlank();
    }
}
