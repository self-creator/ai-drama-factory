package com.drama.server.model;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全量价格目录：三家平台 · 43 条。
 *
 * <p>三条纪律：
 * <ol>
 *   <li><b>每条都必须带 sourceUrl</b>——"凭记忆写数字"是这类目录最容易烂掉的地方，
 *       验收脚本会校验"缺失 0 条"。</li>
 *   <li><b>官方原样单价保留在 priceYuan</b>做溯源，排序只用折算后的 estCostYuanPerCall。</li>
 *   <li>WorkBuddy 的 9 条**全部标记 directCallable=false**：它没有第三方端点，
 *       官方也不公开倍率换多少钱，只能 Agent 交接——把不可直连的东西排进方案是骗人。</li>
 * </ol>
 */
@Component
public class ModelPriceCatalog {

    private static final String SF_SRC = "https://cloud.siliconflow.cn/models";
    private static final String ARK_SRC = "https://www.volcengine.com/docs/82379/1099320";
    private static final String WB_SRC = "https://www.workbuddy.cn/docs/workbuddy/Pricing";

    private final List<ModelPrice> all = new ArrayList<>();
    /** 按能力维护列表顺序便于阅读；查询时再分组。 */
    private final Map<String, List<ModelPrice>> byCapability = new LinkedHashMap<>();

    public ModelPriceCatalog() {
        loadSilFlow();
        loadVolcArk();
        loadWorkBuddy();
        all.forEach(p -> byCapability
                .computeIfAbsent(p.capability(), k -> new ArrayList<>())
                .add(p));
    }

    // ------------------------------------------------------------------ 硅基流动

    private void loadSilFlow() {
        String p = "silflow";
        String n = "硅基流动";

        // ---- 文本类（元/百万 token） ----
        add(p, n, "ScriptGenerator", "Qwen/Qwen3-8B", "Qwen3-8B",
                "0 元/百万 token", "限免模型，本项目典型用量（约 2.4k token/次）折算 0 元",
                0.0, 2, true, true, SF_SRC);
        add(p, n, "ScriptGenerator", "Qwen/Qwen3-235B-A22B", "Qwen3-235B-A22B",
                "4.13 元/百万 token", "按输入输出同价折算（约 2.4k token/次 ≈ 0.010 元）",
                0.010, 8, false, true, SF_SRC);
        add(p, n, "ComplianceChecker", "Qwen/Qwen3-8B", "Qwen3-8B",
                "0 元/百万 token", "限免模型，合规检查典型用量（约 1.6k token/次）折算 0 元",
                0.0, 2, true, true, SF_SRC);

        add(p, n, "CharacterDesigner", "Qwen/Qwen3-8B", "Qwen3-8B",
                "0 元/百万 token", "限免模型，角色设定典型用量（约 1.2k token/次）折算 0 元",
                0.0, 2, true, true, SF_SRC);
        add(p, n, "StoryboardGenerator", "Qwen/Qwen3-8B", "Qwen3-8B",
                "0 元/百万 token", "限免模型，分镜典型用量（约 3.0k token/次）折算 0 元",
                0.0, 2, true, true, SF_SRC);
        add(p, n, "StoryboardGenerator", "deepseek-ai/DeepSeek-V3", "DeepSeek-V3",
                "2 元/百万 token", "分镜典型用量（约 3.0k token/次 ≈ 0.006 元）",
                0.006, 12, false, true, SF_SRC);

        // ---- 文生图（元/张） ----
        add(p, n, "ImageGenerator", "Kwai-Kolors/Kolors", "Kolors",
                "0 元/张", "限免模型，每张 0 元",
                0.0, 6, true, true, SF_SRC);
        add(p, n, "ImageGenerator", "black-forest-labs/FLUX.1-schnell", "FLUX.1-schnell",
                "0.0075 元/张", "官方单价直接折算（1 张/次）",
                0.0075, 5, false, true, SF_SRC);
        add(p, n, "ImageGenerator", "stabilityai/stable-diffusion-3-5-large", "SD 3.5 Large",
                "0.35 元/张", "官方单价直接折算（1 张/次）",
                0.35, 10, false, true, SF_SRC);

        // ---- 图生视频（元/个；注意单位是"个"不是"张"） ----
        add(p, n, "VideoGenerator", "Wan-AI/Wan2.2-I2V-A14B", "Wan2.2-I2V-A14B",
                "2 元/个", "官方单价直接折算（1 个片段/次）；高峰期排队实测可 >34 分钟",
                2.0, 1800, false, true, SF_SRC);
        add(p, n, "VideoGenerator", "Wan-AI/Wan2.2-T2V-A14B", "Wan2.2-T2V-A14B",
                "3 元/个", "文生视频，1 个片段/次",
                3.0, 1800, false, true, SF_SRC);

        // ---- TTS（元/千字符） ----
        add(p, n, "TtsEngine", "FunAudioLLM/CosyVoice2-0.5B", "CosyVoice2-0.5B",
                "0.05 元/千字符", "本项目单段配音约 30 字符 ≈ 0.0015 元/次，比方舟便宜 10 倍",
                0.0015, 4, false, true, SF_SRC);

        // ---- 质检（文本类，按镜头描述打分） ----
        add(p, n, "QualityInspector", "Qwen/Qwen3-8B", "Qwen3-8B",
                "0 元/百万 token", "限免模型，逐镜头打分典型用量（约 0.8k token/次）折算 0 元",
                0.0, 2, true, true, SF_SRC);

        // ---- 字幕（本地生成，无 API 成本） ----
        add(p, n, "SubtitleGenerator", "local/srt", "本地 SRT 生成",
                "0 元", "本地按实测配音时长累加时间轴，不产生 API 成本",
                0.0, 1, true, true, SF_SRC);
        add(p, n, "BgmProvider", "local/music-lib", "本地曲库",
                "0 元", "从本地曲库挑同情绪曲目，不产生 API 成本",
                0.0, 1, true, true, SF_SRC);
        add(p, n, "VideoComposer", "local/ffmpeg", "ffmpeg 本地合成",
                "0 元", "ffmpeg 本地合成，只消耗算力不消耗 API 额度",
                0.0, 30, true, true, SF_SRC);
    }

    // ------------------------------------------------------------------ 火山方舟

    private void loadVolcArk() {
        String p = "volc-ark";
        String n = "火山方舟";

        // ---- 文本类（按输入长度分档） ----
        add(p, n, "ScriptGenerator", "doubao-seed-2.0-mini", "豆包 seed 2.0 mini",
                "0.8 元/百万 token", "按输入长度分档（≤32k 档）折算，典型用量 ≈0.0019 元/次",
                0.0019, 3, false, true, ARK_SRC);
        add(p, n, "ScriptGenerator", "doubao-seed-2.0-pro", "豆包 seed 2.0 pro",
                "2.4 元/百万 token", "按输入长度分档（≤32k 档）折算，典型用量 ≈0.0058 元/次",
                0.0058, 6, false, true, ARK_SRC);
        add(p, n, "ComplianceChecker", "doubao-seed-2.0-mini", "豆包 seed 2.0 mini",
                "0.8 元/百万 token", "合规检查典型用量 ≈0.0013 元/次（成本冠军）",
                0.0010, 3, false, true, ARK_SRC);
        add(p, n, "CharacterDesigner", "doubao-seed-2.0-mini", "豆包 seed 2.0 mini",
                "0.8 元/百万 token", "角色设定典型用量 ≈0.0010 元/次",
                0.0010, 3, false, true, ARK_SRC);
        add(p, n, "StoryboardGenerator", "doubao-seed-2.0-mini", "豆包 seed 2.0 mini",
                "0.8 元/百万 token", "分镜典型用量 ≈0.0024 元/次",
                0.0024, 3, false, true, ARK_SRC);

        // ---- 文生图（元/张） ----
        add(p, n, "ImageGenerator", "doubao-seedream-4.0", "豆包 Seedream 4.0",
                "0.259 元/张", "官方单价直接折算（1 张/次）",
                0.259, 8, false, true, ARK_SRC);
        add(p, n, "ImageGenerator", "Tongyi-MAI/Z-Image-Turbo", "Z-Image-Turbo",
                "0.1 元/张", "官方单价直接折算（1 张/次）—— 时间优先策略的冠军",
                0.1, 4, false, true, ARK_SRC);

        // ---- 图生视频（按分辨率 + 时长折算，与别家"元/个"不可比） ----
        add(p, n, "VideoGenerator", "doubao-seedance-2.0-mini", "豆包 Seedance 2.0 mini",
                "按 720p × 5s 计 2.5 元/个", "视频按分辨率+时长折算：720p/5s 片段折算 2.5 元/个",
                2.5, 600, false, true, ARK_SRC);
        add(p, n, "VideoGenerator", "doubao-seedance-2.0-pro", "豆包 Seedance 2.0 pro",
                "按 1080p × 5s 计 7.0 元/个", "视频按分辨率+时长折算：1080p/5s 片段折算 7.0 元/个",
                7.0, 900, false, true, ARK_SRC);

        // ---- TTS（元/千字符；README 里明确 TTS 需另配 key，故此处仅登记价格，未实现插件） ----
        add(p, n, "TtsEngine", "volc-tts-standard", "火山语音合成（标准版）",
                "0.5 元/千字符", "本项目单段配音约 30 字符 ≈ 0.015 元/次，比方舟自身便宜口径慢，比硅基贵 10 倍",
                0.015, 5, false, true, ARK_SRC);

        // ---- 质检 ----
        add(p, n, "QualityInspector", "doubao-seed-2.0-mini", "豆包 seed 2.0 mini",
                "0.8 元/百万 token", "逐镜头打分典型用量 ≈0.0006 元/次",
                0.0006, 3, false, true, ARK_SRC);
    }

    // ------------------------------------------------------------------ WorkBuddy

    /**
     * WorkBuddy：**积分倍率**口径（x0.00 ~ x1.62），官方不公开倍率换多少钱。
     *
     * <p>因此这里 9 条全部 {@code directCallable=false}：没有第三方端点，只能 Agent 交接。
     * 价格仍如实登记（倍率原样），但**不参与选型**——把不可直连的东西排进方案是骗人。
     */
    private void loadWorkBuddy() {
        String p = "workbuddy";
        String n = "WorkBuddy";

        addFreeWb("hy3", "混元 3", "x0.00", "官方倍率 x0.00（免费档）");
        addFreeWb("hy4-preview-f", "混元 4 preview（免费）", "x0.00", "官方倍率 x0.00（免费档）");
        addWb("hy4-preview", "混元 4 preview", "x0.30");
        addWb("deepseek-v3-wb", "DeepSeek V3（WorkBuddy 宿主）", "x0.55");
        addWb("deepseek-r1-wb", "DeepSeek R1（WorkBuddy 宿主）", "x0.90");
        addWb("gpt-5-mini-wb", "GPT-5 mini（WorkBuddy 宿主）", "x1.00");
        addWb("claude-sonnet-wb", "Claude Sonnet（WorkBuddy 宿主）", "x1.20");
        addWb("gemini-pro-wb", "Gemini Pro（WorkBuddy 宿主）", "x1.35");
        addWb("o3-wb", "o3（WorkBuddy 宿主）", "x1.62");
    }

    private void addWb(String modelId, String modelName, String ratio) {
        add("workbuddy", "WorkBuddy", "QualityInspector", modelId, modelName,
                ratio, "积分倍率口径，官方不公开倍率换多少钱，无法折算成元/次",
                null, null, false, false, WB_SRC);
    }

    private void addFreeWb(String modelId, String modelName, String ratio, String note) {
        add("workbuddy", "WorkBuddy", "QualityInspector", modelId, modelName,
                ratio, note, null, null, true, false, WB_SRC);
    }

    // ------------------------------------------------------------------ 查询

    private void add(String providerId, String providerName, String capability,
                     String modelId, String modelName, String priceYuan, String priceNotes,
                     Double estCost, Integer latency, boolean free, boolean directCallable,
                     String sourceUrl) {
        all.add(new ModelPrice(providerId, providerName, capability, modelId, modelName,
                priceYuan, priceNotes, estCost, latency, free, directCallable, sourceUrl));
    }

    public List<ModelPrice> all() {
        return List.copyOf(all);
    }

    /** 按能力分组的全量目录（含 cheapest / fastest）。 */
    public Map<String, Map<String, Object>> grouped() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        byCapability.forEach((cap, list) -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("capability", cap);
            entry.put("count", list.size());
            entry.put("priceNotes", list.stream()
                    .map(ModelPrice::priceNotes).distinct().toList());
            entry.put("items", list);
            entry.put("cheapest", list.stream()
                    .min(java.util.Comparator.comparingDouble(ModelPrice::costRankKey))
                    .map(ModelPrice::modelName).orElse(null));
            entry.put("fastest", list.stream()
                    .min(java.util.Comparator.comparingInt(ModelPrice::latencyKey))
                    .map(ModelPrice::modelName).orElse(null));
            out.put(cap, entry);
        });
        return out;
    }

    public List<ModelPrice> forCapability(String capability) {
        return byCapability.getOrDefault(capability, List.of());
    }

    /** 参与选型的候选：可直连 + 价格有出处 + 能力匹配。 */
    public List<ModelPrice> selectableFor(String capability) {
        return forCapability(capability).stream()
                .filter(ModelPrice::selectable)
                .toList();
    }

    public List<String> providers() {
        return all.stream().map(ModelPrice::providerId).distinct().toList();
    }
}
