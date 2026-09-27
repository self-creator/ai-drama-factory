package com.drama.server.service;

import com.drama.plugin.api.StageKey;
import com.drama.server.model.entity.DramaEpisode;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.model.entity.DramaScene;
import com.drama.server.model.entity.MediaAsset;
import com.drama.server.model.entity.StageOverride;
import com.drama.server.model.entity.TaskLog;
import com.drama.server.pipeline.StageOutcome;
import com.drama.server.repo.DramaEpisodeRepository;
import com.drama.server.repo.DramaProjectRepository;
import com.drama.server.repo.DramaSceneRepository;
import com.drama.server.repo.MediaAssetRepository;
import com.drama.server.repo.StageOverrideRepository;
import com.drama.server.repo.TaskLogRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * 人工产物覆盖服务：让用户能对任意一道工序"自己出活儿"。
 *
 * <p>回答的是产品上那个真问题：**只给一个题材就让机器一路跑到底，质量不可控**。
 * 于是流水线的每一道工序都开一个口子——用户可以在任何时刻把自己的文本或素材放进去，
 * 替代机器这一环的产出，然后从下一环继续。机器负责它擅长的规模，人负责它在意的关键帧。
 *
 * <p>实现上刻意**不新造一套"人工流水线"**：人工产物最终仍然以
 * {@link StageOutcome} 的形态进入 {@code PipelineContext}，和插件产出走完全相同的下游路径。
 * 这样"人工插入"不会让下游多出任何分支，也不会成为绕过质检与费用计算的旁路。
 */
@Service
public class StageOverrideService {

    private static final Logger log = LoggerFactory.getLogger(StageOverrideService.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 单个上传文件上限：与 application.yml 的 multipart 配置保持一致，超了给中文报错而不是 500。 */
    private static final long MAX_UPLOAD_BYTES = 200L * 1024 * 1024;

    private final StageOverrideRepository overrideRepo;
    private final MediaAssetRepository assetRepo;
    private final DramaSceneRepository sceneRepo;
    private final DramaEpisodeRepository episodeRepo;
    private final DramaProjectRepository projectRepo;
    private final TaskLogRepository logRepo;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public StageOverrideService(StageOverrideRepository overrideRepo, MediaAssetRepository assetRepo,
                                DramaSceneRepository sceneRepo, DramaEpisodeRepository episodeRepo,
                                DramaProjectRepository projectRepo, TaskLogRepository logRepo) {
        this.overrideRepo = overrideRepo;
        this.assetRepo = assetRepo;
        this.sceneRepo = sceneRepo;
        this.episodeRepo = episodeRepo;
        this.projectRepo = projectRepo;
        this.logRepo = logRepo;
    }

    // ------------------------------------------------------------------ 契约元数据

    /**
     * 一道工序的人工干预契约。
     *
     * @param kind        TEXT（提交 JSON 文本）或 MEDIA（上传文件）
     * @param assetType   媒体类落在 media_asset 里的类型
     * @param sceneField  媒体类要回写的 drama_scene 字段（可空）
     * @param extensions  允许的扩展名
     * @param fields      结构化字段说明（前端直接渲染成提示）
     * @param template    建议的 JSON 骨架
     * @param rationale   为什么这道工序值得干预（一句话，写在界面上给用户判断依据）
     */
    public record StageContract(String stage, String stageName, String kind, String assetType,
                               String sceneField, List<String> extensions,
                               List<String> fields, String template, String rationale) {
    }

    private static final Map<String, StageContract> CONTRACTS = buildContracts();

    private static Map<String, StageContract> buildContracts() {
        Map<String, StageContract> m = new LinkedHashMap<>();

        m.put("SCRIPT", new StageContract("SCRIPT", "剧本生成", StageOverride.KIND_TEXT, null, null, List.of(),
                List.of("title 剧名", "logline 一句话梗概", "theme 题材",
                        "episodes[].synopsis 每集梗概",
                        "episodes[].scenes[].heading 场景标题",
                        "episodes[].scenes[].dialogues[].text 台词",
                        "episodes[].scenes[].visualPrompt 画面描述（喂给分镜与文生图）",
                        "episodes[].scenes[].mood 情绪标签（喂给 BGM）"),
                "{\n  \"title\": \"\",\n  \"logline\": \"\",\n  \"theme\": \"\",\n  \"episodes\": [\n    {\n      \"episodeNo\": 1,\n      \"title\": \"第 1 集\",\n      \"synopsis\": \"\",\n      \"scenes\": [\n        {\n          \"sceneNo\": 1,\n          \"heading\": \"\",\n          \"characters\": [\"主角\"],\n          \"dialogues\": [{ \"character\": \"主角\", \"text\": \"\", \"emotion\": \"\" }],\n          \"visualPrompt\": \"\",\n          \"mood\": \"\"\n        }\n      ]\n    }\n  ]\n}",
                "剧本是全流水线的源头——台词、画面描述、情绪标签都在这里定，改这里等于改整部片子的走向。"));

        m.put("COMPLIANCE", new StageContract("COMPLIANCE", "合规检查", StageOverride.KIND_TEXT, null, null, List.of(),
                List.of("passed 是否通过", "score 分数", "issues[].severity 严重度 HIGH/MEDIUM/LOW",
                        "issues[].detail 问题描述", "issues[].suggestion 修改建议", "summary 结论"),
                "{\n  \"passed\": true,\n  \"score\": 95,\n  \"issues\": [],\n  \"summary\": \"人工复核通过\"\n}",
                "想让某个题材过审而 AI 判了不通过时，可以人工裁定——但请留备注说明依据。"));

        m.put("CHARACTER", new StageContract("CHARACTER", "角色设定", StageOverride.KIND_TEXT, null, null, List.of(),
                List.of("数组，每项：name 角色名", "role 定位（主角/配角）", "age 年龄",
                        "appearance 外形（喂给文生图）", "personality 性格",
                        "voiceStyle 声线（喂给配音）", "referenceImagePrompts 参考图提示词"),
                "[\n  {\n    \"name\": \"\",\n    \"role\": \"主角\",\n    \"age\": 25,\n    \"appearance\": \"\",\n    \"personality\": \"\",\n    \"voiceStyle\": \"\",\n    \"referenceImagePrompts\": [\"\"]\n  }\n]",
                "角色外形与声线直接决定画面和配音的一致性，主角形象不满意时改这里最省事。"));

        m.put("STORYBOARD", new StageContract("STORYBOARD", "分镜脚本", StageOverride.KIND_TEXT, null, null, List.of(),
                List.of("episodes[].episodeNo 集号", "episodes[].shots[].sceneNo 场号",
                        "episodes[].shots[].shotNo 镜号",
                        "episodes[].shots[].imagePrompt 首帧提示词（喂给文生图）★",
                        "episodes[].shots[].motionPrompt 运镜提示词（喂给图生视频）",
                        "episodes[].shots[].durationSec 时长秒",
                        "episodes[].shots[].lines 本镜台词", "episodes[].shots[].mood 情绪"),
                "{\n  \"episodes\": [\n    {\n      \"episodeNo\": 1,\n      \"shots\": [\n        {\n          \"sceneNo\": 1,\n          \"shotNo\": 1,\n          \"imagePrompt\": \"\",\n          \"motionPrompt\": \"\",\n          \"durationSec\": 3,\n          \"lines\": [\"\"],\n          \"mood\": \"\"\n        }\n      ]\n    }\n  ]\n}",
                "首帧提示词是画面质量的真正开关。机器写得太泛时，在这里把它写具体，比反复重跑便宜得多。"));

        m.put("IMAGE", new StageContract("IMAGE", "文生图（首帧）", StageOverride.KIND_MEDIA,
                MediaAsset.TYPE_IMAGE, "imageUri", List.of("png", "jpg", "jpeg", "webp"),
                List.of("建议 1280x720 或以上，横屏", "同一角色的图请保持外形一致",
                        "上传即替换该镜头的首帧；不选集/场则替换整剧所有首帧"),
                null,
                "关键镜头用自己画的/修过的图，成片质感立刻不一样——这是性价比最高的人工介入点。"));

        m.put("VIDEO", new StageContract("VIDEO", "图生视频", StageOverride.KIND_MEDIA,
                MediaAsset.TYPE_VIDEO, "videoUri", List.of("mp4", "mov", "webm", "m4v"),
                List.of("建议 mp4/H.264，横屏，单段 3~10 秒",
                        "上传的片段会作为该镜头视频参与成片合成"),
                null,
                "某些镜头自己拍的/剪的素材比生成的自然，直接换掉。"));

        m.put("TTS", new StageContract("TTS", "配音合成", StageOverride.KIND_MEDIA,
                MediaAsset.TYPE_AUDIO_VOICE, "voiceUri", List.of("mp3", "wav", "m4a", "aac", "ogg"),
                List.of("建议 mp3 / 单声道或立体声",
                        "时长以实测为准，字幕时间轴会跟着重算"),
                null,
                "主角配音换真人，情绪张力立刻不同；字幕时间轴会自动按新配音重算。"));

        m.put("BGM", new StageContract("BGM", "BGM 配乐", StageOverride.KIND_MEDIA,
                MediaAsset.TYPE_AUDIO_BGM, "bgmUri", List.of("mp3", "wav", "m4a", "aac", "ogg"),
                List.of("建议上传已取得授权的音乐", "混音以配音时长为基准"),
                null,
                "曲库不合适时换成自己的配乐。注意版权。"));

        m.put("SUBTITLE", new StageContract("SUBTITLE", "字幕生成", StageOverride.KIND_MEDIA,
                MediaAsset.TYPE_SUBTITLE, null, List.of("srt", "vtt", "ass", "txt"),
                List.of("推荐 srt 格式：序号 / 时间轴 / 文本", "时间轴需与配音时长匹配"),
                null,
                "机器断句生硬时，手工润一版字幕。"));
        m.put("QUALITY", new StageContract("QUALITY", "质量门禁", StageOverride.KIND_TEXT, null, null, List.of(),
                List.of("inspected 检查数", "regenerated 重生成数", "stillFailed 仍不合格数",
                        "verdicts[].pass 单镜是否通过", "verdicts[].reason 判定理由"),
                "{\n  \"inspected\": 0,\n  \"regenerated\": 0,\n  \"stillFailed\": 0,\n  \"verdicts\": []\n}",
                "机器质检被判不合格但你认为可用时，可以人工放行——留备注说明是你确认过的。"));

        m.put("COMPOSE", new StageContract("COMPOSE", "成片合成", StageOverride.KIND_MEDIA,
                MediaAsset.TYPE_FILM, null, List.of("mp4", "mov", "webm"),
                List.of("整片成品，请确保含音轨",
                        "上传后本集成片直接采用它，不再走合成器"),
                null,
                "自己用剪辑软件拼好的成片可以整片替换，流水线其余环节照旧留档。"));

        return Map.copyOf(m);
    }

    public StageContract contractOf(String stageRaw) {
        StageKey key = StageKey.parse(stageRaw);
        return CONTRACTS.get(key.name());
    }

    /** 全部工序的干预契约（前端据此渲染面板）。 */
    public List<Map<String, Object>> contracts() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (StageKey s : StageKey.ordered()) {
            StageContract c = CONTRACTS.get(s.name());
            if (c == null) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("stage", c.stage());
            m.put("stageName", c.stageName());
            m.put("order", s.order());
            m.put("kind", c.kind());
            m.put("assetType", c.assetType());
            m.put("extensions", c.extensions());
            m.put("fields", c.fields());
            m.put("template", c.template());
            m.put("rationale", c.rationale());
            out.add(m);
        }
        return out;
    }

    // ------------------------------------------------------------------ 读

    public List<Map<String, Object>> listView(String projectId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (StageOverride o : overrideRepo.findByProjectIdOrderByStageAscEpisodeNoAscSceneNoAsc(projectId)) {
            out.add(view(o));
        }
        return out;
    }

    public Map<String, Object> view(StageOverride o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.getId());
        m.put("stage", o.getStage());
        m.put("stageName", StageKey.parse(o.getStage()).displayName());
        m.put("kind", o.getKind());
        m.put("episodeNo", o.getEpisodeNo());
        m.put("sceneNo", o.getSceneNo());
        m.put("slotLabel", o.slotLabel());
        m.put("uri", o.getUri());
        m.put("mimeType", o.getMimeType());
        m.put("sizeBytes", o.getSizeBytes());
        m.put("durationMs", o.getDurationMs());
        m.put("note", o.getNote());
        m.put("createdBy", o.getCreatedBy());
        m.put("createdAt", o.getCreatedAt());
        m.put("updatedAt", o.getUpdatedAt());
        // 文本覆盖不把全文塞进列表里（可能很长），由 edit-context 单独取
        m.put("payloadBytes", o.getPayloadJson() == null ? 0 : o.getPayloadJson().length());
        return m;
    }

    /**
     * 编辑上下文：既能回显"现在这一环的产物是什么"，也告诉前端"能改什么、什么格式"。
     *
     * <p>回显优先给**人工覆盖**（因为那才是当前生效的东西），没有覆盖时才回落到 AI 产出。
     * 这一点必须做对，否则用户改过之后重新打开页面会看到 AI 的旧稿，以为自己的修改丢了。
     */
    public Map<String, Object> editContext(String projectId, String stageRaw) {
        StageKey stage = StageKey.parse(stageRaw);
        StageContract c = CONTRACTS.get(stage.name());
        DramaProject p = projectRepo.findById(projectId).orElseThrow(
                () -> new IllegalArgumentException("项目不存在: " + projectId));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stage", stage.name());
        out.put("stageName", stage.displayName());
        out.put("order", stage.order());
        // ★ 这里原来写的是 `c == null ? null : c.kind()` 这类三元式。
        //   但本工程全局配了 non_null 序列化（application.yml:30），**只要值是 null，
        //   不管怎么来的，Jackson 都会把这个键整个丢掉** ⇒ 三元式的 null 分支与不写等价，
        //   前端拿到的仍是"键不存在"。要表达"有这个字段但没内容"必须用哨兵串。
        out.put("kind", nz(c == null ? null : c.kind()));
        out.put("extensions", c == null ? List.of() : c.extensions());
        out.put("fields", c == null ? List.of() : c.fields());
        out.put("template", nz(c == null ? null : c.template()));
        out.put("rationale", nz(c == null ? null : c.rationale()));

        List<StageOverride> ovs = overrideRepo.findByProjectIdAndStageOrderByEpisodeNoAscSceneNoAsc(
                projectId, stage.name());
        out.put("overrides", ovs.stream().map(this::view).toList());
        out.put("overridden", !ovs.isEmpty());
        out.put("currentSource", ovs.isEmpty() ? "AI" : "MANUAL");

        if (c != null && StageOverride.KIND_TEXT.equals(c.kind())) {
            Optional<StageOverride> whole = ovs.stream()
                    .filter(o -> o.getEpisodeNo() == StageOverride.WHOLE_PROJECT)
                    .findFirst();
            String payload = whole.map(StageOverride::getPayloadJson)
                    .orElseGet(() -> autoPayloadOf(p, stage));
            // ★ 同样要 nz()：COMPLIANCE/QUALITY 的 autoPayloadOf 恒为 null，
            //   没跑过 SCRIPT/CHARACTER/STORYBOARD 的项目也是 null。
            //   不兜的话 TEXT 分支会把键丢掉，而这个分支的注释承诺"两个分支都可判定"。
            out.put("currentPayload", nz(payload));
            // 旧数据（或行为异常的第三方 provider）可能产出非 JSON 文本。
            // 透出这个标记，前端才知道该"把原文交给用户直接改"还是"预填标准模板"。
            out.put("currentPayloadValid", isStructuredJson(payload));
            out.put("canEditText", true);
            out.put("canUpload", false);
        } else {
            // 媒体类契约没有"当前文本产物"：用空串而不是 null（全局 non_null 会把 null 键丢掉），
            // 并显式给出 currentPayloadValid=false，让"能不能预填文本"在两个分支里都可判定。
            out.put("currentPayload", "");
            out.put("currentPayloadValid", false);
            out.put("canEditText", false);
            out.put("canUpload", true);
            if (c != null && c.assetType() != null) {
                out.put("assets", assetsView(projectId, c.assetType()));
            } else {
                out.put("assets", List.of());
            }
        }
        return out;
    }

    /**
     * null → 空串。
     *
     * <p>存在的理由只有一个：本工程全局 {@code spring.jackson.default-property-inclusion: non_null}
     * （application.yml:30）—— **Map 里值为 null 的条目会被 Jackson 整个丢掉**。
     * 于是在响应体里"写 null"与"不写这个键"完全等价，而"键恒定存在"是前端的隐式依赖。
     * 想让某个键**永远出现**，它的值就必须非 null，一律走这里。
     */
    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** AI 产出的原文（未覆盖时的回显来源）。只有三个工序把产出落到了项目字段上。 */
    private String autoPayloadOf(DramaProject p, StageKey stage) {
        return switch (stage) {
            case SCRIPT -> p.getScriptJson();
            case CHARACTER -> p.getCharactersJson();
            case STORYBOARD -> p.getStoryboardJson();
            // COMPLIANCE / QUALITY 的产出不落项目字段，只在流水线内流转，故无可回显原文
            default -> null;
        };
    }

    private List<Map<String, Object>> assetsView(String projectId, String assetType) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MediaAsset a : assetRepo.findByProjectIdAndAssetTypeAndSupersededFalseOrderByCreatedAtAsc(
                projectId, assetType)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.getId());
            m.put("assetType", a.getAssetType());
            m.put("uri", a.getUri());
            m.put("providerId", a.getProviderId());
            m.put("mimeType", a.getMimeType());
            m.put("sizeBytes", a.getSizeBytes());
            m.put("durationMs", a.getDurationMs());
            m.put("episodeNo", a.getEpisodeNo());
            m.put("sceneNo", a.getSceneNo());
            m.put("manual", StageOverride.PROVIDER_MANUAL.equals(a.getProviderId()));
            out.add(m);
        }
        return out;
    }

    // ------------------------------------------------------------------ 写：文本

    /**
     * 提交文本覆盖（如用户自己写的剧本）。
     *
     * <p>**必须校验 JSON**：这份东西会被直接喂给下游插件，
     * 存进去一段坏 JSON 的后果是"流水线跑到一半才炸"，而且报错点离用户的操作十万八千里。
     * 在这里拦住，用户能立刻看懂。
     */
    @Transactional
    public StageOverride saveText(String projectId, String stageRaw, String payloadJson,
                                  String note, String operatorId) {
        StageKey stage = StageKey.parse(stageRaw);
        StageContract c = CONTRACTS.get(stage.name());
        if (c == null || !StageOverride.KIND_TEXT.equals(c.kind())) {
            throw new IllegalArgumentException("工序 [" + stage.displayName() + "] 不接受文本覆盖，请改上传文件");
        }
        requireProject(projectId);
        if (payloadJson == null || payloadJson.isBlank()) {
            throw new IllegalArgumentException("内容不能为空");
        }
        validateJson(payloadJson, stage);

        StageOverride o = overrideRepo
                .findByProjectIdAndStageAndEpisodeNoAndSceneNo(projectId, stage.name(),
                        StageOverride.WHOLE_PROJECT, StageOverride.WHOLE_PROJECT)
                .orElseGet(StageOverride::new);
        boolean fresh = o.getId() == null;
        o.setProjectId(projectId);
        o.setStage(stage.name());
        o.setKind(StageOverride.KIND_TEXT);
        o.setEpisodeNo(StageOverride.WHOLE_PROJECT);
        o.setSceneNo(StageOverride.WHOLE_PROJECT);
        o.setPayloadJson(payloadJson);
        o.setNote(note);
        o.setCreatedBy(operatorId);
        overrideRepo.save(o);

        if (fresh) {
            log(projectId, stage, "人工覆盖已生效：" + stage.displayName() + "（文本，"
                    + payloadJson.length() + " 字符）" + noteSuffix(note));
        } else {
            log(projectId, stage, "人工覆盖已更新：" + stage.displayName() + "（文本，"
                    + payloadJson.length() + " 字符）" + noteSuffix(note));
        }
        log.info("[override] 项目 {} 的 {} 文本覆盖已保存（{} 字符）",
                projectId, stage.displayName(), payloadJson.length());
        return o;
    }

    private void validateJson(String payloadJson, StageKey stage) {
        try {
            JsonNode node = MAPPER.readTree(payloadJson);
            if (node == null || node.isNull()) {
                throw new IllegalArgumentException("内容不是有效 JSON");
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("工序 [" + stage.displayName()
                    + "] 的内容不是合法 JSON：" + e.getMessage());
        }
    }

    /**
     * 这段内容是不是"可结构化编辑的 JSON"（对象或数组）。
     *
     * <p>刻意不把裸标量（如 {@code "abc"} 或 {@code 12}）算作有效：那种东西拆不出字段，
     * 在人工干预面板里和一段纯文本没有区别。
     */
    private static boolean isStructuredJson(String payload) {
        if (payload == null || payload.isBlank()) {
            return false;
        }
        try {
            JsonNode node = MAPPER.readTree(payload);
            return node != null && (node.isObject() || node.isArray());
        } catch (IOException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ 写：媒体

    /**
     * 上传媒体覆盖（用户自己的图/视频/配音/配乐/字幕/成片）。
     *
     * <p>做了三件超出"存个文件"的事，每一件都是为了**让用户立刻看得见**：
     * <ol>
     *   <li>落 {@code media_asset} 一条（providerId=manual）⇒ 资产列表、下载、导出都认它；</li>
     *   <li>回写 {@code drama_scene} 对应字段 ⇒ 分集分场页当场显示用户上传的素材；</li>
     *   <li>写覆盖行 ⇒ 流水线重跑时人工产物成为该工序的产出。</li>
     * </ol>
     */
    @Transactional
    public StageOverride saveMedia(String projectId, String stageRaw, Integer episodeNo, Integer sceneNo,
                                   MultipartFile file, String note, String operatorId) {
        StageKey stage = StageKey.parse(stageRaw);
        StageContract c = CONTRACTS.get(stage.name());
        if (c == null || !StageOverride.KIND_MEDIA.equals(c.kind())) {
            throw new IllegalArgumentException("工序 [" + stage.displayName() + "] 不接受文件上传，请改提交文本");
        }
        requireProject(projectId);
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传文件为空");
        }
        if (file.getSize() > MAX_UPLOAD_BYTES) {
            throw new IllegalArgumentException("文件过大（" + (file.getSize() / 1048576)
                    + "MB），单文件上限 " + (MAX_UPLOAD_BYTES / 1048576) + "MB");
        }
        String ext = extensionOf(file.getOriginalFilename());
        if (c.extensions().isEmpty() || !c.extensions().contains(ext)) {
            throw new IllegalArgumentException("工序 [" + stage.displayName() + "] 只接受 "
                    + String.join(" / ", c.extensions()) + " 格式，收到的是 ." + ext);
        }

        int ep = episodeNo == null ? StageOverride.WHOLE_PROJECT : Math.max(0, episodeNo);
        int sc = sceneNo == null ? StageOverride.WHOLE_PROJECT : Math.max(0, sceneNo);

        Path saved = store(projectId, stage, ep, sc, ext, file);
        String uri = saved.toUri().toString();

        StageOverride o = overrideRepo
                .findByProjectIdAndStageAndEpisodeNoAndSceneNo(projectId, stage.name(), ep, sc)
                .orElseGet(StageOverride::new);
        boolean fresh = o.getId() == null;
        // 同一槽位重复上传：旧文件就地清掉，避免 data/manual 下越堆越多
        if (!fresh && o.getUri() != null && !o.getUri().equals(uri)) {
            deleteQuietly(o.getUri());
        }

        o.setProjectId(projectId);
        o.setStage(stage.name());
        o.setKind(StageOverride.KIND_MEDIA);
        o.setEpisodeNo(ep);
        o.setSceneNo(sc);
        o.setUri(uri);
        o.setMimeType(mimeOf(ext));
        o.setSizeBytes(file.getSize());
        o.setDurationMs(probeDurationMs(saved.toUri().toString(), c.assetType()));
        o.setNote(note);
        o.setCreatedBy(operatorId);
        o.setPayloadJson(mediaItemJson(ep, sc, uri, mimeOf(ext), file.getSize(), o.getDurationMs()));
        overrideRepo.save(o);

        // ① 落资产表：让资产列表 / 下载 / 导出都能看到这份人工产物
        MediaAsset asset = new MediaAsset();
        asset.setProjectId(projectId);
        asset.setEpisodeNo(ep);
        asset.setSceneNo(sc);
        asset.setAssetType(c.assetType());
        asset.setUri(uri);
        asset.setProviderId(StageOverride.PROVIDER_MANUAL);
        asset.setMimeType(mimeOf(ext));
        asset.setSizeBytes(file.getSize());
        asset.setDurationMs(o.getDurationMs());
        asset.setMetaJson("{\"manual\":true,\"originalName\":\""
                + (file.getOriginalFilename() == null ? "" : file.getOriginalFilename().replace("\"", "'"))
                + "\"}");
        assetRepo.save(asset);

        // ② 回写场景：用户上传完切到"分集分场"就能看到自己的素材在那一格
        applyToScene(projectId, stage, ep, sc, uri, o.getDurationMs(), c.sceneField());

        log(projectId, stage, (fresh ? "人工覆盖已生效：" : "人工覆盖已更新：") + stage.displayName()
                + "（" + o.slotLabel() + "，" + (file.getSize() / 1024) + "KB"
                + (o.getDurationMs() != null ? "，" + (o.getDurationMs() / 1000.0) + "s" : "")
                + "）" + noteSuffix(note));
        log.info("[override] 项目 {} 的 {} 媒体覆盖已保存：{}（{} 字节）",
                projectId, stage.displayName(), saved.getFileName(), file.getSize());
        return o;
    }

    private Path store(String projectId, StageKey stage, int ep, int sc, String ext, MultipartFile file) {
        try {
            Path dir = Paths.get(dataDir).toAbsolutePath().normalize()
                    .resolve("manual").resolve("proj-" + projectId).resolve(stage.name());
            Files.createDirectories(dir);
            String name = "ep" + ep + "-sc" + sc + "-" + java.util.UUID.randomUUID()
                    .toString().substring(0, 8) + "." + ext;
            Path target = dir.resolve(name);
            try (var in = file.getInputStream()) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return target.toAbsolutePath();
        } catch (IOException e) {
            throw new IllegalStateException("人工素材写入失败：" + e.getMessage(), e);
        }
    }

    /** 探时长：能探到就落实测值，探不到留 null（**不估算**，避免和字幕时间轴的纪律自相矛盾）。 */
    private Long probeDurationMs(String uri, String assetType) {
        if (assetType == null || MediaAsset.TYPE_IMAGE.equals(assetType)
                || MediaAsset.TYPE_SUBTITLE.equals(assetType)) {
            return null;
        }
        return mediaProbe == null ? null : mediaProbe.probeDurationMs(uri);
    }

    private void applyToScene(String projectId, StageKey stage, int ep, int sc, String uri,
                              Long durationMs, String sceneField) {
        if (sceneField == null) {
            return;
        }
        List<DramaScene> targets = new ArrayList<>();
        for (DramaScene s : sceneRepo.findByProjectIdOrderByEpisodeNoAscSceneNoAsc(projectId)) {
            if (ep > 0 && s.getEpisodeNo() != ep) {
                continue;
            }
            if (sc > 0 && s.getSceneNo() != sc) {
                continue;
            }
            targets.add(s);
        }
        for (DramaScene s : targets) {
            switch (sceneField) {
                case "imageUri" -> s.setImageUri(uri);
                case "videoUri" -> s.setVideoUri(uri);
                case "voiceUri" -> {
                    s.setVoiceUri(uri);
                    if (durationMs != null) {
                        // 人工配音的时长同样是实测值：字幕时间轴必须按它重算
                        s.setVoiceDurationMs(durationMs);
                        s.setVoiceDurationEstimated(false);
                    }
                }
                case "bgmUri" -> s.setBgmUri(uri);
                default -> log.warn("[override] 未识别的场景字段 {}（工序 {}）", sceneField, stage.name());
            }
            sceneRepo.save(s);
        }
        if (targets.isEmpty() && (ep > 0 || sc > 0)) {
            log.warn("[override] 未找到匹配的场景（项目 {}，第 {} 集第 {} 场），仅落覆盖与资产",
                    projectId, ep, sc);
        }
    }

    private String mediaItemJson(int ep, int sc, String uri, String mime, long size, Long durationMs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("episodeNo", ep);
        m.put("sceneNo", sc);
        m.put("shotNo", 1);
        m.put("uri", uri);
        m.put("mimeType", mime);
        m.put("sizeBytes", size);
        m.put("durationMs", durationMs);
        m.put("manual", true);
        try {
            return MAPPER.writeValueAsString(m);
        } catch (Exception e) {
            throw new IllegalStateException("人工素材元数据序列化失败", e);
        }
    }

    // ------------------------------------------------------------------ 删

    /** 撤销某道工序的全部人工覆盖（回到 AI 产出）。 */
    @Transactional
    public int deleteStage(String projectId, String stageRaw) {
        StageKey stage = StageKey.parse(stageRaw);
        List<StageOverride> ovs = overrideRepo.findByProjectIdAndStageOrderByEpisodeNoAscSceneNoAsc(
                projectId, stage.name());
        if (ovs.isEmpty()) {
            return 0;
        }
        purge(projectId, ovs);
        overrideRepo.deleteByProjectIdAndStage(projectId, stage.name());
        log(projectId, stage, "人工覆盖已撤销：" + stage.displayName() + "（" + ovs.size()
                + " 项），该工序回到机器产出");
        return ovs.size();
    }

    /** 撤销单个槽位（只撤某集某场的那一份）。 */
    @Transactional
    public int deleteSlot(String projectId, String stageRaw, int episodeNo, int sceneNo) {
        StageKey stage = StageKey.parse(stageRaw);
        Optional<StageOverride> hit = overrideRepo.findByProjectIdAndStageAndEpisodeNoAndSceneNo(
                projectId, stage.name(), episodeNo, sceneNo);
        if (hit.isEmpty()) {
            return 0;
        }
        StageOverride o = hit.get();
        purge(projectId, List.of(o));
        overrideRepo.delete(o);
        log(projectId, stage, "人工覆盖已撤销：" + stage.displayName() + " " + o.slotLabel());
        return 1;
    }

    /** 删除项目的全部人工覆盖（项目被删时调用，连同文件一起清）。 */
    @Transactional
    public int deleteAllOf(String projectId) {
        List<StageOverride> ovs = overrideRepo.findByProjectIdOrderByStageAscEpisodeNoAscSceneNoAsc(projectId);
        if (ovs.isEmpty()) {
            return 0;
        }
        purge(projectId, ovs);
        overrideRepo.deleteByProjectId(projectId);
        return ovs.size();
    }

    /** 物理清理：连资产记录与文件一起删，避免"界面上撤了、磁盘上还留着"。 */
    private void purge(String projectId, List<StageOverride> ovs) {
        for (StageOverride o : ovs) {
            if (o.getUri() == null) {
                continue;
            }
            for (MediaAsset a : assetRepo.findByProjectIdOrderByCreatedAtAsc(projectId)) {
                if (o.getUri().equals(a.getUri())
                        && StageOverride.PROVIDER_MANUAL.equals(a.getProviderId())) {
                    assetRepo.delete(a);
                }
            }
            deleteQuietly(o.getUri());
        }
    }

    private void deleteQuietly(String uri) {
        try {
            Path p = Paths.get(URI.create(uri));
            if (Files.deleteIfExists(p)) {
                log.debug("[override] 已删除人工素材 {}", p);
            }
        } catch (Exception e) {
            log.warn("[override] 删除人工素材失败（不影响撤销）: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 给编排器

    /**
     * ★ 把人工覆盖翻译成「工序产出」，交给流水线当上游用。
     *
     * <p>这是整个机制的落点：覆盖在这里变成 {@link StageOutcome}，
     * 之后下游插件读到的就是用户给的东西，而插件与处理器**一行都不用改**。
     *
     * <p>同一道工序有多条 MEDIA 覆盖时（比如只换了第 2 场的首帧），
     * 会合并成一份 {@code {"count":N,"manual":true,"items":[...]}} 的 payload，
     * 与插件的产出结构保持一致。
     */
    public Map<String, StageOutcome> outcomesOf(String projectId) {
        Map<String, StageOutcome> out = new LinkedHashMap<>();
        Map<String, List<StageOverride>> byStage = new TreeMap<>();
        for (StageOverride o : overrideRepo.findByProjectIdOrderByStageAscEpisodeNoAscSceneNoAsc(projectId)) {
            byStage.computeIfAbsent(o.getStage(), k -> new ArrayList<>()).add(o);
        }
        for (Map.Entry<String, List<StageOverride>> e : byStage.entrySet()) {
            StageKey key = StageKey.parse(e.getKey());
            List<StageOverride> items = e.getValue();
            String payload;
            if (StageOverride.KIND_TEXT.equals(items.get(0).getKind())) {
                payload = items.get(0).getPayloadJson();
            } else {
                payload = mergeMediaPayload(items);
            }
            String summary = items.size() == 1
                    ? "人工产物：" + items.get(0).slotLabel()
                    : "人工产物：" + items.size() + " 项（" + key.displayName() + "）";
            out.put(key.name(), new StageOutcome(key, StageOverride.PROVIDER_MANUAL, summary,
                    payload, 0, false, 0L));
        }
        return out;
    }

    private String mergeMediaPayload(List<StageOverride> items) {
        StringBuilder sb = new StringBuilder("{\"count\":").append(items.size())
                .append(",\"manual\":true,\"items\":[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(items.get(i).getPayloadJson() == null ? "{}" : items.get(i).getPayloadJson());
        }
        return sb.append("]}").toString();
    }

    /** 某道工序是否有生效的人工覆盖。 */
    public boolean hasOverride(String projectId, StageKey stage) {
        return !overrideRepo.findByProjectIdAndStageOrderByEpisodeNoAscSceneNoAsc(
                projectId, stage.name()).isEmpty();
    }

    /**
     * 记录"这一轮生产用了人工产物"。
     *
     * <p>刻意写进 task_log 而不是只打应用日志：用户在详情页的「执行日志」里要能看见
     * "这一轮为什么和我上次跑的不一样"。不写的话，人工产物会变成一种**看不见的影响因素**，
     * 后面谁看这个项目都会困惑。
     */
    public void noteInjection(String projectId, List<String> stages) {
        if (stages == null || stages.isEmpty()) {
            return;
        }
        List<String> names = new ArrayList<>();
        for (String s : stages) {
            names.add(StageKey.parse(s).displayName());
        }
        TaskLog l = new TaskLog();
        l.setProjectId(projectId);
        l.setLevel(TaskLog.LEVEL_INFO);
        l.setProviderId(StageOverride.PROVIDER_MANUAL);
        l.setMessage("本轮生产采用 " + names.size() + " 道工序的人工产物：" + String.join("、", names)
                + "（这些工序不会重新生成，其余工序正常推进）");
        logRepo.save(l);
    }

    // ------------------------------------------------------------------ 工具

    private void requireProject(String projectId) {
        if (!projectRepo.existsById(projectId)) {
            throw new IllegalArgumentException("项目不存在: " + projectId);
        }
    }

    private void log(String projectId, StageKey stage, String message) {
        TaskLog l = new TaskLog();
        l.setProjectId(projectId);
        l.setStage(stage.name());
        l.setLevel(TaskLog.LEVEL_INFO);
        l.setProviderId(StageOverride.PROVIDER_MANUAL);
        l.setMessage(message);
        logRepo.save(l);
    }

    private String noteSuffix(String note) {
        return note == null || note.isBlank() ? "" : "；备注：" + note;
    }

    private static String extensionOf(String name) {
        if (name == null || !name.contains(".")) {
            return "";
        }
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private static final Set<String> IMAGE_EXT = Set.of("png", "jpg", "jpeg", "webp");
    private static final Set<String> VIDEO_EXT = Set.of("mp4", "mov", "webm", "m4v");

    private static String mimeOf(String ext) {
        if (IMAGE_EXT.contains(ext)) {
            return "image/" + ("jpg".equals(ext) ? "jpeg" : ext);
        }
        if (VIDEO_EXT.contains(ext)) {
            return "video/" + ext;
        }
        return switch (ext) {
            case "mp3" -> "audio/mpeg";
            case "wav" -> "audio/wav";
            case "m4a" -> "audio/mp4";
            case "aac" -> "audio/aac";
            case "ogg" -> "audio/ogg";
            case "srt" -> "application/x-subrip";
            case "vtt" -> "text/vtt";
            case "ass" -> "text/x-ssa";
            case "txt" -> "text/plain";
            default -> "application/octet-stream";
        };
    }

    // ------------------------------------------------------------------ 可选依赖

    private MediaProbe mediaProbe;

    /** 探针是可选依赖（构造注入会形成 service↔service 的互相引用，这里用 setter 打破）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMediaProbe(MediaProbe mediaProbe) {
        this.mediaProbe = mediaProbe;
    }
}
