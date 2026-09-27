package com.drama.server.model;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全量价格目录：三家平台 + 一组本地能力 · 37 条。
 *
 * <p>四条纪律：
 * <ol>
 *   <li><b>每条都必须带 sourceUrl</b>——"凭记忆写数字"是这类目录最容易烂掉的地方，
 *       验收脚本会校验"缺失 0 条"。</li>
 *   <li><b>官方原样单价保留在 priceYuan</b>做溯源，排序只用折算后的 estCostYuanPerCall。
 *       WorkBuddy 是**积分倍率**口径、官方不公开倍率换多少钱，所以它的 estCostYuanPerCall
 *       除 **x0.00 免费档记为 0.0**（0 倍率换算是确定的 0 元）外一律留空
 *       （不折算，也不许折算）——折算一个猜出来的数字比不折算更糟。</li>
 *   <li><b>{@code directCallable} 的含义是"这个 provider 真的能被调到"，不是"有没有 URL"。</b>
 *       silflow / volc-ark 走 HTTP 直连；WorkBuddy 没有第三方端点，走的是本项目的
 *       **Agent 交接通道**（{@code drama.agent-bridge} 插件，providerId 同为 {@code workbuddy}）——
 *       通道实现了哪个能力，哪个能力才算可调用。把不可调用的东西排进方案是骗人。</li>
 *   <li><b>不调模型的活儿不记在模型平台名下。</b>字幕 / BGM / 技术质检的答案由**计算**得出，
 *       实现是 {@code local-media} 插件（无需任何 key），所以它们单列在
 *       {@link #loadLocalMedia()} 一节，providerId 就是 {@code local-media}——
 *       而不是挂在某个模型平台里、让人去那儿找一个不存在的"本地能力"。</li>
 * </ol>
 */
@Component
public class ModelPriceCatalog {

    private static final String SF_SRC = "https://cloud.siliconflow.cn/models";
    private static final String ARK_SRC = "https://www.volcengine.com/docs/82379/1099320";
    private static final String WB_SRC = "https://www.workbuddy.cn/docs/workbuddy/Pricing";
    /** 本地能力的"出处"不是价格页而是干活的那个工具；口径是纯算力、无 API 计费。 */
    private static final String LOCAL_SRC = "https://ffmpeg.org/ffmpeg-filters.html";
    /**
     * 本机 MiniMax H3（自部署）的出处：官方模型页 + 本仓可行性报告。
     *
     * <p>它的"0 元"不是从价格页抄的，而是**自部署事实**（无 API 计费）；
     * 真实代价是**墙钟时间**，所以 priceNotes 里必须写明，不能只写个 0 就完事。
     */
    private static final String H3_SRC = "https://www.minimax.io/blog/minimax-h3";

    private final List<ModelPrice> all = new ArrayList<>();
    /** 按能力维护列表顺序便于阅读；查询时再分组。 */
    private final Map<String, List<ModelPrice>> byCapability = new LinkedHashMap<>();

    public ModelPriceCatalog() {
        loadSilFlow();
        loadVolcArk();
        loadWorkBuddy();
        loadLocalMedia();
        loadH3Local();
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

        // ---- 质检（★ silflow 没有质检实现，这里只登记价格，directCallable=false） ----
        // 这一行原来是 directCallable=true，等于承诺"硅基流动能跑质检"。但 real-model-plugin 里
        // 根本没有 QualityInspector 的实现，选它必然失败——这正是"质量门禁一直没被优化"被掩盖的地方：
        // 目录上看着有得选，实际那条路是断的。有价格的照样登记（成本对比要算得清），
        // 但必须标成不可调用，选型时会被 selectableFor 过滤掉。
        add(p, n, "QualityInspector", "Qwen/Qwen3-8B", "Qwen3-8B",
                "0 元/百万 token", "限免文本模型，只能按镜头文字描述打分（看不见画面）；"
                        + "silflow 插件未实现质检能力 ⇒ 不可调用。真正可用的是 local-media（本地技术质检）"
                        + "与 workbuddy（交接通道）；要「看图」，用 local-media 配 Qwen3-VL",
                0.0, 2, true, false, SF_SRC);

        // ---- 合成（走本地 ffmpeg，无 API 成本） ----
        add(p, n, "VideoComposer", "local/ffmpeg", "ffmpeg 本地合成",
                "0 元", "ffmpeg 本地合成，只消耗算力不消耗 API 额度",
                0.0, 30, true, true, SF_SRC);
    }

    // ------------------------------------------------------------------ 本地能力

    /**
     * 本地能力（providerId = {@code local-media}，实现在 {@code plugins/local-media-plugin}）。
     *
     * <p>★ 这三条原先**挂在 silflow 名下**，modelId 却写着 {@code local/srt} / {@code local/music-lib}
     * —— 等于宣称"硅基流动提供本地 SRT 生成"，而硅基流动 98 个模型里音乐类**是 0 个**。
     * 这条错误的归类比 WorkBuddy 那 9 条更隐蔽：它不会让目录看起来缺东西，只会让
     * "按平台挑模型"的人去硅基流动找一个根本不存在的本地能力。
     *
     * <p>拆出来的理由和"字幕/BGM/质检不该用模型"是同一个：
     * <ul>
     *   <li>字幕 —— 时间轴是**测量**（ffmpeg 量实测配音时长），不是生成；</li>
     *   <li>BGM —— 模型目录里这一类**不存在**，只能本地合成或本地曲库；</li>
     *   <li>质检 —— 技术质检（黑帧/静音/时长/音轨/分辨率）是纯测量，本地比模型准；
     *       只有内容质检才需要视觉模型，那部分**另配**（silflow 的 Qwen3-VL）。</li>
     * </ul>
     *
     * <p>{@code directCallable} 记 true：插件真的实现了这三道，且不需要任何 key。
     */
    private void loadLocalMedia() {
        String p = "local-media";
        String n = "本地能力（不调用模型）";

        add(p, n, "SubtitleGenerator", "local/srt", "本地 SRT 生成",
                "0 元", "本地按 ffmpeg 实测的配音时长 × 各句字数占比分摊时间轴，按标点折行；不产生 API 成本",
                0.0, 1, true, true, LOCAL_SRC);
        add(p, n, "BgmProvider", "local/music-lib", "本地音频合成",
                "0 元", "ffmpeg 按情绪合成三和弦垫（sine + amix + 淡入淡出）；不产生 API 成本",
                0.0, 2, true, true, LOCAL_SRC);
        add(p, n, "QualityInspector", "local/ffmpeg-probe", "本地技术质检（ffmpeg 探测）",
                "0 元", "黑帧 / 静音 / 时长 / 音轨 / 分辨率逐镜实测；内容质检另配视觉模型（如 Qwen3-VL）",
                0.0, 5, true, true, LOCAL_SRC);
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

        // ---- TTS / 质检：★ 只登记价格，不可调用 ----
        // 这两行原先都是 directCallable=true，等于宣称"火山方舟能跑 TTS 和质检"。
        // 但 volc-ark-plugin 里实现的只有 6 个能力（剧本/合规/角色/分镜/文生图/图生视频），
        // **没有 TtsEngine、没有 QualityInspector**。后果不是"报错"，而是更坏的一种：
        // 选型器按价格把火山选出来 → /apply 发现内核里没注册这个 provider → 记一条 warning 跳过
        // → 能力静默停在 mock，而方案上白纸黑字写着"火山质检，0.0006 元/次"。
        // 有价格照样登记（成本对比要算得清），但必须标成不可调用，让 selectableFor 过滤掉。
        add(p, n, "TtsEngine", "volc-tts-standard", "火山语音合成（标准版）",
                "0.5 元/千字符", "本项目单段配音约 30 字符 ≈ 0.015 元/次（比硅基流动 CosyVoice2 贵 10 倍）；"
                        + "volc-ark 插件未实现 TTS ⇒ 不可调用。真正可用的是 silflow 与 workbuddy",
                0.015, 5, false, false, ARK_SRC);

        add(p, n, "QualityInspector", "doubao-seed-2.0-mini", "豆包 seed 2.0 mini",
                "0.8 元/百万 token", "逐镜头打分典型用量 ≈0.0006 元/次（成本冠军）；"
                        + "volc-ark 插件未实现质检 ⇒ 不可调用。可用的是 local-media（本地技术质检）"
                        + "与 workbuddy（交接通道）",
                0.0006, 3, false, false, ARK_SRC);
    }

    // ------------------------------------------------------------------ WorkBuddy

    /**
     * WorkBuddy：**积分倍率**口径（x0.00 ~ x1.62），官方不公开倍率换多少钱。
     *
     * <p>模型 id 全部取自本机 WorkBuddy 客户端导出的**真实模型目录**（52 个），
     * 只挑每道工序的代表档登记，避免把目录撑成一份拉不到底的清单。
     *
     * <p>★ 这一节曾经长这样：9 条全是 {@code deepseek-v3-wb} / {@code gpt-5-mini-wb} /
     * {@code claude-sonnet-wb} / {@code o3-wb} / {@code gemini-pro-wb} 这类**真实目录里根本
     * 不存在的 id**，而且 9 条**全被塞进 {@code QualityInspector} 一个能力桶**。
     * 后果是"按能力分组"的目录里出现一个 11 条的巨大质检分组（其中 9 条其实是通用文本模型），
     * 而剧本/角色/分镜这些真正会用它们的工序在目录里一条 WorkBuddy 都看不到。
     *
     * <p>交接通道建立后 {@code directCallable} 记为 true——它现在真的能产出了
     * （见 {@link #loadWorkBuddy} 上方类注释第 3 条对 directCallable 的定义）。
     */
    private void loadWorkBuddy() {
        String p = "workbuddy";
        String n = "WorkBuddy";

        // ---- 文本类：免费档 / 默认档 / 高质档 ----
        addWb(p, n, "ScriptGenerator", "hy3", "混元 3（免费档）", "x0.00", true);
        addWb(p, n, "ScriptGenerator", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "x0.03", false);
        addWb(p, n, "ScriptGenerator", "glm-5.3", "GLM-5.3", "x0.79", false);
        addWb(p, n, "ComplianceChecker", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "x0.03", false);
        addWb(p, n, "CharacterDesigner", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "x0.03", false);
        addWb(p, n, "StoryboardGenerator", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "x0.03", false);
        addWb(p, n, "QualityInspector", "deepseek-v4.1-flash", "DeepSeek V4.1 Flash", "x0.03", false);

        // ---- 图像类：真实目录里仅有的两个图像模型（官方都没标倍率） ----
        add(p, n, "ImageGenerator", "hunyuan-image-alpha", "混元图像 Alpha（文生图）",
                "未标倍率", "官方目录未标倍率；经 Agent 交接通道产出首帧图",
                null, 120, false, true, WB_SRC);
        add(p, n, "ImageGenerator", "hunyuan-image-alpha-edit", "混元图像 Alpha Edit（图生图）",
                "未标倍率", "官方目录未标倍率；用于首帧的二次编辑",
                null, 90, false, true, WB_SRC);
    }

    /**
     * WorkBuddy 条目：**积分倍率**口径，官方不公开"倍率换多少钱"。
     *
     * <p>所以 {@code estCostYuanPerCall} 只在**倍率为 x0.00 时**记为 {@code 0.0}——
     * 0 倍率乘任何单价都是 0，这是确定的，不是折算出来的；
     * 其余倍率一律留 {@code null}（不折算），在成本排序里如实沉底。
     *
     * <p>★ 这里曾经把 {@code free=true} 直接当成"成本为 0"，而 {@code ModelPrice.costRankKey()}
     * 又给 {@code free} 发无条件置顶特权——两者叠加，等于让"成本未知"的条目靠一个布尔
     * 换到"成本最低"的位置。现在成本排序**只看 {@code estCostYuanPerCall}**，口径唯一。
     */
    private void addWb(String providerId, String providerName, String capability,
                       String modelId, String modelName, String ratio, boolean free) {
        add(providerId, providerName, capability, modelId, modelName, ratio,
                "积分倍率口径（官方不公开倍率换多少钱，故不折算成元/次）；"
                        + "经 Agent 交接通道产出，非第三方直连",
                free ? 0.0 : null, 60, free, true, WB_SRC);
    }

    // ------------------------------------------------------------------ 本机 H3（预演档）

    /**
     * 本机 MiniMax H3（自部署 ONNX，providerId = {@code h3-local}）。
     *
     * <p><b>只登记一条：VideoGenerator。</b> H3 一次调用其实同时产出对白/音效/环境音，
     * 看似覆盖了 TtsEngine / BgmProvider / SoundFxProvider / LipSyncProcessor 四项 ——
     * 但那四项**在插件里一个都没注册**，所以这里也一条都不登记。
     * 理由：本项目的选型是"一工序一能力、一次调用一个 provider"，
     * 若按能力逐个登记，同一段视频会被**触发 5 次生成**（5 × 38 分钟）。
     * 音频由"上游满足"的显式声明表达，不靠多登记几条价格来假装覆盖。
     *
     * <p><b>★ {@code manualOnly = true}，这是本条目的全部要害。</b>
     * 它 {@code free=true}、{@code estCostYuanPerCall=0.0}，按 {@code BALANCED} 实算**确实会胜出**
     * （成本项 0 + 时延项 0.479，小于硅基流动的 0.558）。这不是算法坏了，是它给的诚实答案；
     * 但"要不要让整条视频产线默认跑每段 38 分钟"是**产品决定**，
     * 所以显式排除在自动候选之外，而不是改公式或改标记去骗过算法。
     *
     * <p><b>★ providerId 必须是 {@code h3-local}，绝不能写成 {@code local-h3}。</b>
     * {@code DramaKernel.refreshBaseline} 把"providerId 以 local 开头"判定为**本地免密能力**
     * 并优先提升为基线路由 —— 一旦命中该前缀，H3 会变成 VIDEO 工序的默认 provider，
     * 整条产线在无人察觉的情况下每段等 38 分钟。这个前缀差别由门禁断言守住。
     */
    private void loadH3Local() {
        String p = "h3-local";
        String n = "本机 MiniMax H3";
        add(p, n, "VideoGenerator", "minimax-h3-ref2va-onnx", "MiniMax H3（本机预演档 360p）",
                "0 元/段",
                "自部署 ONNX 权重，无 API 计费 ⇒ 折算 0 元；真实代价是**墙钟时间**："
                        + "实测 18 条 15 秒档中位 37.6 分钟（2256 秒），区间 2050–2920 秒。"
                        + "输出 640×360、内部由 17 段拼接而成（本机 README 自陈接缝会跳变、"
                        + "且首尾参考只作用于最外侧段），故定位为**付费前预演/抽检**，不作正式出片。"
                        + "只可手动指定，不参与自动选型。",
                0.0, 2256, true, true, H3_SRC, true);
    }

    // ------------------------------------------------------------------ 查询

    private void add(String providerId, String providerName, String capability,
                     String modelId, String modelName, String priceYuan, String priceNotes,
                     Double estCost, Integer latency, boolean free, boolean directCallable,
                     String sourceUrl) {
        add(providerId, providerName, capability, modelId, modelName, priceYuan, priceNotes,
                estCost, latency, free, directCallable, sourceUrl, false);
    }

    /** 同 {@link #add}，但可标记 {@code manualOnly}（不参与自动选型，只可手动指定）。 */
    private void add(String providerId, String providerName, String capability,
                     String modelId, String modelName, String priceYuan, String priceNotes,
                     Double estCost, Integer latency, boolean free, boolean directCallable,
                     String sourceUrl, boolean manualOnly) {
        all.add(new ModelPrice(providerId, providerName, capability, modelId, modelName,
                priceYuan, priceNotes, estCost, latency, free, directCallable, sourceUrl, manualOnly));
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

    /** 可调用的候选：可直连 + 价格有出处 + 能力匹配（**含**只可手动指定的条目）。 */
    public List<ModelPrice> selectableFor(String capability) {
        return forCapability(capability).stream()
                .filter(ModelPrice::selectable)
                .toList();
    }

    /**
     * 可进**自动**候选的条目 = {@link #selectableFor} 去掉 {@code manualOnly}。
     *
     * <p>选型器用它；{@link #selectableFor} 仍保留给"这个能力到底有几个能用的实现"这类查询，
     * 因为手动指定与自检都应当看得见 manualOnly 的条目。
     */
    public List<ModelPrice> autoSelectableFor(String capability) {
        return forCapability(capability).stream()
                .filter(ModelPrice::autoSelectable)
                .toList();
    }

    /** 该能力下**只可手动指定**的条目（选型器要如实列出它们，而不是静默丢弃）。 */
    public List<ModelPrice> manualOnlyFor(String capability) {
        return forCapability(capability).stream()
                .filter(p -> p.selectable() && p.manualOnly())
                .toList();
    }

    /**
     * 该 provider 在该能力下是不是"只可手动指定"。
     *
     * <p>★ 与 {@link #manualOnlyFor} 的差别是**故意**的：这里**不看 {@code selectable()}**。
     * 两者回答的不是同一个问题 ——
     * {@code manualOnlyFor} 问的是"哪些条目可以列进方案里当手动选项"（那么它得先真的可调用）；
     * 这里问的是"这个 provider 允不允许被自动路由/基线选中"，
     * 而"价格出处缺失"和"不许自动路由"是两个独立事实，不能因为前者就放开后者。
     *
     * <p>内核 {@code DramaKernel.refreshBaseline} 用这个方法把 manualOnly 的 provider
     * 挡在基线之外（否则把它写进 {@code available-providers} 就会静默变成默认路由）。
     */
    public boolean isManualOnly(String capability, String providerId) {
        return forCapability(capability).stream()
                .anyMatch(p -> p.manualOnly() && p.providerId().equalsIgnoreCase(providerId));
    }

    public List<String> providers() {
        return all.stream().map(ModelPrice::providerId).distinct().toList();
    }
}
