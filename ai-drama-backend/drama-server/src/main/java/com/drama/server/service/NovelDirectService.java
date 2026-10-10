package com.drama.server.service;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.NovelAdapter;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.NovelDirectProject;
import com.drama.server.repo.NovelDirectRepo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 小说直通：LLM 编剧/分镜 → prodline check 自校验 → 用户确认 → 落项目侧文件。
 *
 * <p>进程边界三条铁律（来自引擎侧复盘）：
 * <ol>
 *   <li>LLM 适配是分钟级长任务——后台线程跑，HTTP 只落库返回 id，前端轮询；</li>
 *   <li>调 prodline CLI 用 ProcessBuilder 时 stdout/stderr **各自重定向到文件**
 *       （合并进管道但无人持续读 = 卡死事故，README §578）；</li>
 *   <li>确认落盘只写**项目侧**目录（资产边界规则：项目自产文件不进任何代码仓库）。</li>
 * </ol>
 */
@Service
public class NovelDirectService {

    private static final Logger log = LoggerFactory.getLogger(NovelDirectService.class);

    private final NovelDirectRepo repo;
    private final DramaKernel kernel;

    /** prodline-java 引擎根目录（含 out/ 与 lib/cordis4j-core-0.4.2.jar）。 */
    @Value("${drama.prodline.home:D:/project/code/prodline-java}")
    private String prodlineHome;

    /** 项目侧落盘根目录（资产边界：所有产物落这里，不进仓库）。 */
    @Value("${drama.prodline.projects-root:D:/project/novel/ai-drama-projects}")
    private String projectsRoot;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "novel-direct-worker");
        t.setDaemon(true);
        return t;
    });

    public NovelDirectService(NovelDirectRepo repo, DramaKernel kernel) {
        this.repo = repo;
        this.kernel = kernel;
    }

    /** 创建直通任务并立即返回（适配在后台线程跑，前端轮询 GET /{id}）。 */
    public NovelDirectProject create(String title, String novelText) {
        if (novelText == null || novelText.isBlank()) {
            throw new IllegalArgumentException("小说正文不能为空");
        }
        if (novelText.length() > 200_000) {
            throw new IllegalArgumentException("单次最多 20 万字（一章或几章即可）");
        }
        NovelDirectProject p = new NovelDirectProject();
        p.setTitle(title == null || title.isBlank() ? "未命名" : title.trim());
        p.setNovelText(novelText);
        p = repo.save(p);
        final Long id = p.getId();
        worker.submit(() -> runAdapt(id));
        return p;
    }

    /** 后台适配：LLM 两步生成 → 写临时分镜/事件文件 → prodline check 自校验 → 落库。 */
    void runAdapt(Long id) {
        NovelDirectProject p = repo.findById(id).orElse(null);
        if (p == null) return;
        p.setStatus(NovelDirectProject.Status.RUNNING);
        repo.save(p);
        try {
            NovelAdapter adapter = (NovelAdapter) kernel.requireActive(Capability.NOVEL_ADAPTER, null);
            Map<String, String> upstream = new LinkedHashMap<>();
            upstream.put(NovelAdapter.NOVEL_TEXT_KEY, p.getNovelText());
            upstream.put(NovelAdapter.NOVEL_TITLE_KEY, p.getTitle());
            StageRequest req = new StageRequest("novel-" + id, "NOVEL_DIRECT", null,
                    upstream, List.of(), false);
            StageResult r = adapter.adapt(req,
                    new com.drama.server.pipeline.HostPluginContext(
                            "novel-direct", mediaRoot(), com.drama.plugin.api.ProgressReporter.NOOP));
            p.setProviderId(r.providerId());
            p.setSummary(r.summary());
            p.setPayloadJson(r.payloadJson());

            Map<String, Object> payload = Json.readObject(r.payloadJson());
            Map<String, Object> events = asMap(payload.get("events"));
            Map<String, Object> storyboard = asMap(payload.get("storyboard"));
            p.setEventsJson(Json.write(events));
            p.setStoryboardJson(Json.write(storyboard));

            // 自校验：把两份 JSON 写进临时目录，调 prodline check CLI
            p.setStatus(NovelDirectProject.Status.CHECKING);
            repo.save(p);
            Path tmp = Files.createTempDirectory("novel-direct-" + id);
            Path evFile = tmp.resolve("novel-events.json");
            Path sbFile = tmp.resolve("storyboard.json");
            Files.writeString(evFile, p.getEventsJson(), StandardCharsets.UTF_8);
            Files.writeString(sbFile, p.getStoryboardJson(), StandardCharsets.UTF_8);

            Map<String, Object> check = runProdlineCheck(sbFile, evFile);
            p.setCheckJson(Json.write(check));
            p.setCheckOverall(String.valueOf(check.getOrDefault("overall", "FAIL")));
            p.setStatus(NovelDirectProject.Status.DONE);
            repo.save(p);
        } catch (Exception e) {
            log.error("[novel-direct] 适配失败 id={}", id, e);
            p = repo.findById(id).orElse(p);
            if (p != null) {
                p.setStatus(NovelDirectProject.Status.FAILED);
                p.setErrorMsg(truncate(String.valueOf(e.getMessage()), 990));
                repo.save(p);
            }
        }
    }

    /** 调 prodline check CLI（creative 预设），输出 JSON 解析后返回。 */
    private Map<String, Object> runProdlineCheck(Path sbFile, Path evFile) throws Exception {
        Path outLog = Files.createTempFile("novel-direct-check", ".log");
        List<String> cmd = List.of("java", "-Dfile.encoding=UTF-8",
                "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-cp", prodlineHome + "/out;" + prodlineHome + "/lib/cordis4j-core-0.4.2.jar",
                "prodline.Main", "check",
                "--storyboard", sbFile.toString(),
                "--events", evFile.toString(),
                "--preset", "creative");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(false);
        pb.redirectOutput(outLog.toFile());
        pb.redirectError(outLog.resolveSibling(outLog.getFileName() + ".err").toFile());
        Process proc = pb.start();
        int code = proc.waitFor();
        // 字节级解码（UTF-8）：Files.readString 遇到半字节会抛 MalformedInputException，
        // String(bytes,UTF_8) 只做替换不抛——子进程编码漂移不该炸掉整个适配。
        String stdout = new String(Files.readAllBytes(outLog), StandardCharsets.UTF_8);
        Map<String, Object> report = Json.readObject(stdout.trim());
        if (report == null) {
            throw new IllegalStateException("prodline check 输出不可解析（exit=" + code + "）：" + truncate(stdout, 300));
        }
        return report;
    }

    /**
     * 用户确认：落项目侧文件（novel-events.json / storyboard.json / 适配说明）。
     * 目录规则：{projects-root}/{yyyyMMdd-HHmmss}-{标题}/（资产边界：项目自产文件不进仓库）。
     */
    public Map<String, Object> confirm(Long id) {
        NovelDirectProject p = repo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("任务不存在: " + id));
        if (p.getStatus() != NovelDirectProject.Status.DONE) {
            throw new IllegalStateException("任务未完成自校验（status=" + p.getStatus() + "），不能确认");
        }
        if (!"PASS".equals(p.getCheckOverall())) {
            throw new IllegalStateException("自校验未通过（" + p.getCheckOverall() + "），确认会被引擎门禁拦下；请先看检查清单");
        }
        try {
            String slug = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            String safeTitle = p.getTitle().replaceAll("[\\\\/:*?\"<>|]", "_");
            Path dir = Path.of(projectsRoot, slug + "-" + safeTitle, "产线", "_project_data", "novel-direct");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("novel-events.json"), p.getEventsJson(), StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("storyboard.json"), p.getStoryboardJson(), StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("适配说明.md"), buildReadme(p), StandardCharsets.UTF_8);

            p.setStatus(NovelDirectProject.Status.CONFIRMED);
            p.setProjectDir(dir.toString());
            repo.save(p);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("projectDir", dir.toString());
            out.put("eventsFile", dir.resolve("novel-events.json").toString());
            out.put("storyboardFile", dir.resolve("storyboard.json").toString());
            out.put("nextSteps", List.of(
                    "① 素材环节：按 storyboard.chars 生成角色定妆图（charCardDir）、scenes 生成场景图（sceneLibDir）",
                    "② prodline template --flow novel-adapt --out <项目侧profile>.json 生成项目配置，"
                            + "把 novelEvents/storyboard/charCardDir/sceneLibDir 等填上",
                    "③ prodline doctor --profile <profile> 体检 → prodline run --profile <profile> 跑下游全链"));
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("确认落盘失败：" + e.getMessage(), e);
        }
    }

    /** 详情视图（前端轮询用）。 */
    public Map<String, Object> detail(Long id) {
        NovelDirectProject p = repo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("任务不存在: " + id));
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", p.getId());
        view.put("title", p.getTitle());
        view.put("status", p.getStatus().name());
        view.put("providerId", p.getProviderId());
        view.put("summary", p.getSummary());
        view.put("checkOverall", p.getCheckOverall());
        view.put("errorMsg", p.getErrorMsg());
        view.put("projectDir", p.getProjectDir());
        view.put("createdAt", String.valueOf(p.getCreatedAt()));
        // 确认清单：分镜/事件本体 + 自校验报告（前端渲染成清单）
        if (p.getEventsJson() != null) view.put("events", Json.readObject(p.getEventsJson()));
        if (p.getStoryboardJson() != null) view.put("storyboard", Json.readObject(p.getStoryboardJson()));
        if (p.getCheckJson() != null) view.put("check", Json.readObject(p.getCheckJson()));
        if (p.getAssetJson() != null) view.put("assets", Json.readObject(p.getAssetJson()));
        view.put("profilePath", p.getProfilePath());
        view.put("runId", p.getRunId());
        return view;
    }

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (NovelDirectProject p : repo.findAll()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.getId());
            m.put("title", p.getTitle());
            m.put("status", p.getStatus().name());
            m.put("checkOverall", p.getCheckOverall());
            m.put("summary", p.getSummary());
            m.put("createdAt", String.valueOf(p.getCreatedAt()));
            out.add(m);
        }
        return out;
    }

    private String buildReadme(NovelDirectProject p) {
        return "# 小说直通适配说明\n\n"
                + "- 标题：" + p.getTitle() + "\n"
                + "- 提供方：" + p.getProviderId() + "\n"
                + "- 摘要：" + p.getSummary() + "\n"
                + "- 自校验：" + p.getCheckOverall() + "（prodline check，creative 预设）\n"
                + "- 确认时间：" + LocalDateTime.now() + "\n\n"
                + "本目录文件由用户在前台确认后落盘（资产边界：项目侧产物，不进任何代码仓库）。\n"
                + "novel-events.json → prodline @paths.novelEvents；storyboard.json → @paths.storyboard。\n";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object v) {
        if (v instanceof Map) return (Map<String, Object>) v;
        throw new IllegalStateException("适配产出缺少 events/storyboard 对象");
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 插件工作目录（媒体根下开一块，进度/缓存用）。 */
    private String mediaRoot() {
        return projectsRoot + "/_media";
    }

    // ════════════════════════════ 二道门：素材生成 → 验收 → 代填出片 ════════════════════════════

    @Value("${drama.comfy.url:http://127.0.0.1:8188}")
    private String comfyUrl;

    @Value("${drama.comfy.output:D:/soft/ComfyUI/output}")
    private String comfyOutput;

    @Value("${drama.comfy.input:D:/soft/ComfyUI/input}")
    private String comfyInput;

    @Value("${drama.comfy.home:D:/soft/ComfyUI}")
    private String comfyHome;

    /** 分镜确认（一道门）后的素材生成：初始化项目目录 + 逐角色/逐场景出图 + 自校验清单。 */
    public Map<String, Object> generateAssets(Long id) {
        NovelDirectProject p = must(id);
        if (p.getStatus() != NovelDirectProject.Status.CONFIRMED) {
            throw new IllegalStateException("请先完成分镜确认（status=" + p.getStatus() + "）");
        }
        worker.submit(() -> runAssets(id));
        return Map.of("id", id, "status", "ASSETS_RUNNING");
    }

    /** 后台：出角色卡 + 场景图 + 拷参考图进 ComfyUI input + 自校验。 */
    @SuppressWarnings("unchecked")
    void runAssets(Long id) {
        NovelDirectProject p = repo.findById(id).orElse(null);
        if (p == null) return;
        p.setStatus(NovelDirectProject.Status.ASSETS_RUNNING);
        repo.save(p);
        try {
            Map<String, Object> storyboard = Json.readObject(p.getStoryboardJson());
            Map<String, Object> chars = asMap(storyboard.get("chars"));
            List<Object> scenes = storyboard.get("scenes") instanceof List<?> l ? new ArrayList<Object>(l) : new ArrayList<>();
            List<Object> shots = (List<Object>) storyboard.get("shots");

            // ── ① 项目目录初始化（用户启动盘）─────────────────────────
            Path root = Path.of(p.getProjectDir()).getParent().getParent().getParent(); // …/{title}
            Path pd = root.resolve("产线").resolve("_project_data").resolve("novel-direct");
            Path cards = pd.resolve("charCards");
            Path sceneLib = root.resolve("场景库");
            Files.createDirectories(cards);
            Files.createDirectories(sceneLib);
            Files.createDirectories(pd.resolve("_delivery"));
            Files.createDirectories(pd.resolve("_accept_tmp"));

            // ── ② ComfyUI 探活 ────────────────────────────────────────
            ensureComfy();
            String tpl = Files.readString(Path.of(projectsRoot, "_templates", "qwen_t2i_workflow.json"),
                    StandardCharsets.UTF_8);

            // ── ③ 逐角色出定妆卡 ──────────────────────────────────────
            List<Map<String, Object>> cardRows = new ArrayList<>();
            long seed = System.currentTimeMillis() % 100000000L;
            for (Map.Entry<String, Object> e : chars.entrySet()) {
                String name = e.getKey();
                String anchor = String.valueOf(e.getValue());
                String prompt = "电影质感半身定妆照：" + anchor
                        + "。正面站姿，纯色浅灰背景，柔和顶光，细节清晰，写实风格，短剧角色定妆图";
                Path out = cards.resolve(name + ".png");
                genImage(tpl, prompt, seed += 7919, "nd_" + id + "_char_" + sanitize(name), out);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("type", "char");
                row.put("name", name);
                row.put("anchor", anchor);
                row.put("file", out.toString());
                row.put("ok", Files.size(out) > 0);
                row.put("seed", seed);
                cardRows.add(row);
            }

            // ── ④ 逐场景出场景图 ──────────────────────────────────────
            List<Map<String, Object>> sceneRows = new ArrayList<>();
            for (Object s : scenes) {
                String scene = String.valueOf(s);
                String prompt = "电影质感空镜场景图：" + scene + "。无人物，氛围与光线明确，写实风格，短剧场景概念图";
                Path out = sceneLib.resolve("场景_" + sanitize(scene) + ".png");
                genImage(tpl, prompt, seed += 6271, "nd_" + id + "_scene_" + sanitize(scene), out);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("type", "scene");
                row.put("name", scene);
                row.put("file", out.toString());
                row.put("ok", Files.size(out) > 0);
                row.put("seed", seed);
                sceneRows.add(row);
            }

            // ── ⑤ 参考图拷进 ComfyUI input（gen 阶段 REF_IMAGE 用）────
            String refDirName = "ND" + id + "_refs";
            Path refDir = Path.of(comfyInput, refDirName);
            Files.createDirectories(refDir);
            Map<String, String> refMap = new LinkedHashMap<>();
            for (Object o : shots) {
                Map<String, Object> shot = (Map<String, Object>) o;
                List<Object> cs = shot.get("characters") instanceof List<?> l && !l.isEmpty()
                        ? new ArrayList<Object>(l) : List.of(chars.keySet().iterator().next());
                String firstChar = String.valueOf(cs.get(0));
                Path card = cards.resolve(firstChar + ".png");
                if (Files.isRegularFile(card)) {
                    Files.copy(card, refDir.resolve(firstChar + ".png"),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    refMap.put(String.valueOf(shot.get("shot_id")), refDirName + "/" + firstChar + ".png");
                }
            }

            // ── ⑥ 验收清单落库 ────────────────────────────────────────
            Map<String, Object> asset = new LinkedHashMap<>();
            asset.put("cards", cardRows);
            asset.put("scenes", sceneRows);
            asset.put("refMap", refMap);
            asset.put("overall", cardRows.stream().allMatch(r -> Boolean.TRUE.equals(r.get("ok")))
                    && sceneRows.stream().allMatch(r -> Boolean.TRUE.equals(r.get("ok"))) ? "PASS" : "FAIL");
            p.setAssetJson(Json.write(asset));
            p.setStatus(NovelDirectProject.Status.ASSETS_DONE);
            repo.save(p);
            freeComfyModels();   // 素材批完成即卸模型还卡（下一任务会自动重载）
        } catch (Exception e) {
            log.error("[novel-direct] 素材生成失败 id={}", id, e);
            p = repo.findById(id).orElse(p);
            if (p != null) {
                p.setStatus(NovelDirectProject.Status.FAILED);
                p.setErrorMsg("素材生成：" + truncate(String.valueOf(e.getMessage()), 900));
                repo.save(p);
            }
        }
    }

    /**
     * 用户素材确认（二道门）后代填 profile + 起 prodline run。
     * 全部路径自动推导，不需要用户填任何东西——这是"代填直接出片"的核心承诺。
     */
    public Map<String, Object> produce(Long id) {
        NovelDirectProject p = must(id);
        if (p.getStatus() != NovelDirectProject.Status.ASSETS_DONE) {
            throw new IllegalStateException("请先完成素材验收（status=" + p.getStatus() + "）");
        }
        try {
            Map<String, Object> asset = Json.readObject(p.getAssetJson());
            if (!"PASS".equals(asset.get("overall"))) {
                throw new IllegalStateException("素材自校验未过（" + asset.get("overall") + "），请先重出缺图");
            }
            ensureComfy();

            Path root = Path.of(p.getProjectDir()).getParent().getParent().getParent();
            Path pd = root.resolve("产线").resolve("_project_data").resolve("novel-direct");
            Path delivery = pd.resolve("_delivery");
            String slug = sanitize(root.getFileName().toString());

            // ── 代填 profile：全部路径自动推导 ────────────────────────
            String tpl = Files.readString(Path.of(prodlineHome, "profiles", "templates",
                    "novel-adapt.v1.profile.json"), StandardCharsets.UTF_8);
            Map<String, Object> profile = Json.readObject(tpl.replace("<必填:", "<待填:").replace("<按本机改:", "<待填:"));
            Map<String, Object> paths = (Map<String, Object>) profile.get("paths");
            // 本机固定项直接代填（模板 <按本机改> 占位 → 引擎实测路径）
            paths.put("python", "D:/soft/ComfyUI/venv/Scripts/python.exe");
            paths.put("ffmpeg", "D:/soft/ffmpeg/ffmpeg.exe");
            String comfyOutName = "novel_direct_" + id;
            String prefix = comfyOutName + "/" + slug + "_s";
            paths.put("projectRoot", root.toString().replace('\\', '/'));
            paths.put("novelEvents", pd.resolve("novel-events.json").toString().replace('\\', '/'));
            paths.put("storyboard", pd.resolve("storyboard.json").toString().replace('\\', '/'));
            paths.put("charCardDir", pd.resolve("charCards").toString().replace('\\', '/'));
            paths.put("sceneLibDir", root.resolve("场景库").toString().replace('\\', '/'));
            paths.put("charRefsDir", comfyInput + "/ND" + id + "_refs");
            paths.put("h3Template", copyTemplate(pd, "h3native_template.json").toString().replace('\\', '/'));
            paths.put("edl", writeEdl(pd, p.getStoryboardJson(), slug).toString().replace('\\', '/'));
            paths.put("mixAudioScript", copyTemplate(pd, "_mix_audio_from_edl.py"));
            paths.put("qcScript", copyTemplate(pd, "_qc_frames.py"));
            paths.put("comfyOutputDir", comfyOutput.replace('\\', '/'));
            paths.put("clipsDir", comfyOutput + "/" + comfyOutName);
            paths.put("upscaleProvider", "comfy");
            // 超分阶段 UPSCALE_BIN 引用（flows/novel-adapt.v1.json），provider=comfy 时一般不用，但缺键会在占位符解析期直接炸
            paths.put("ncnnBin", "D:/soft/Real-ESRGAN/realesrgan-ncnn-vulkan.exe");
            paths.put("upscalePluginsDir", "D:/project/code/prodline-capability/plugins/upscale");
            paths.put("gateScript", "D:/project/code/prodline-capability/plugins/qc-gate/gate_lipsync.py");
            paths.put("gatePython", "D:/soft/LatentSync/.venv/Scripts/python.exe");
            paths.put("expectResolution", "1080x1920");
            paths.put("clipSuffix", "_00001.mp4");
            paths.put("audioSuffix", "_00001-audio.mp4");
            // flow 缺口键（novel-adapt.v1 引用但模板未带，缺一个就解析期炸）：
            Path audioOut = delivery.resolve("交付_音频");
            Path finalOut = delivery.resolve("交付_成片");
            Files.createDirectories(audioOut);
            Files.createDirectories(finalOut);
            paths.put("audioOutDir", audioOut.toString().replace('\\', '/'));
            paths.put("finalOutDir", finalOut.toString().replace('\\', '/'));
            paths.put("archiveAudioName", slug + "_混音.m4a");
            paths.put("archiveVideoName", slug + "_交付成片_字幕版.mp4");
            paths.put("ncnnModel", "D:/soft/Real-ESRGAN/models/realesr-animevideov3-x3.param");
            // 人工验收门（gates.approval）：run 会在这里停下等用户在文件里勾完项
            paths.put("reviewFile", delivery.resolve("人工验收.md").toString().replace('\\', '/'));
            paths.put("clipPrefix", slug + "_s");
            Map<String, Object> flow = (Map<String, Object>) profile.get("flow");
            Map<String, Object> gen = (Map<String, Object>) flow.get("args");
            Map<String, Object> genArgs = new LinkedHashMap<>();
            genArgs.put("prefix", prefix);
            genArgs.put("seedBase", String.valueOf(System.currentTimeMillis() % 100000000L));
            genArgs.put("refMap", ((Map<String, Object>) asset.get("refMap")));
            genArgs.put("injectLines", true);
            gen.put("gen", genArgs);
            paths.put("qcJson", delivery.resolve("qc.json").toString().replace('\\', '/'));
            paths.put("mixedAudio", delivery.resolve(slug + "_mixed.m4a").toString().replace('\\', '/'));
            paths.put("assembledRaw", delivery.resolve(slug + "_assembled_raw.mp4").toString().replace('\\', '/'));
            paths.put("assembledSr", delivery.resolve(slug + "_assembled_sr.mp4").toString().replace('\\', '/'));
            paths.put("expectedFinal", delivery.resolve(slug + "_交付版_1080.mp4").toString().replace('\\', '/'));
            paths.put("acceptWork", pd.resolve("_accept_tmp").toString().replace('\\', '/'));
            paths.put("acceptJson", delivery.resolve("分镜验收单.json").toString().replace('\\', '/'));
            paths.put("acceptMd", delivery.resolve("分镜验收单.md").toString().replace('\\', '/'));
            paths.put("subtitleTimeline", delivery.resolve(slug + "_subtitle_timeline.json").toString().replace('\\', '/'));
            paths.put("subtitleSrt", delivery.resolve(slug + "_subtitle.srt").toString().replace('\\', '/'));
            paths.put("expectedFinalSubtitled", delivery.resolve(slug + "_交付版_1080_字幕版.mp4").toString().replace('\\', '/'));
            // run 产物清单：doctor 对这些报 PENDING 不计入不健康（开跑前不存在是预期）
            paths.put("_outputs", List.of("clipsDir", "qcJson", "mixedAudio", "assembledRaw", "assembledSr",
                    "expectedFinal", "acceptJson", "acceptMd", "subtitleTimeline", "subtitleSrt",
                    "expectedFinalSubtitled"));

            Path profilePath = pd.resolve("prodline-noveldirect.json");
            Files.writeString(profilePath, Json.write(profile), StandardCharsets.UTF_8);
            p.setProfilePath(profilePath.toString());

            // ── doctor 体检过了才准跑（fail-closed）───────────────────
            int doctor = runCmd(20, "doctor", "--profile", profilePath.toString());
            if (doctor != 0) {
                throw new IllegalStateException("prodline doctor 未过（exit=" + doctor + "），请看服务端日志/验收清单");
            }

            // ── run 后台启动（分钟~小时级，前端轮询台账）──────────────
            String runTag = "nd-" + id;
            prodlineWorkers.submit(() -> runCmd(0, "run", "--profile", profilePath.toString()));
            p.setStatus(NovelDirectProject.Status.PRODUCTION_RUNNING);
            p.setRunId(runTag);
            p.setRunDir(prodlineHome + "/runs");
            repo.save(p);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("profile", profilePath.toString());
            out.put("status", "PRODUCTION_RUNNING");
            out.put("watch", prodlineHome + "/runs");
            return out;
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("出片启动失败：" + e.getMessage(), e);
        }
    }

    /** ComfyUI 探活；未跑则按内存三件套启动（绝不杀已有实例）。 */
    private void ensureComfy() throws Exception {
        try {
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(
                    java.net.URI.create(comfyUrl + "/system_stats")).timeout(java.time.Duration.ofSeconds(3)).GET().build();
            java.net.http.HttpClient.newHttpClient().send(req, java.net.http.HttpResponse.BodyHandlers.discarding());
            return;
        } catch (Exception ignore) {
            // 未跑 → 拉起
        }
        log.info("[novel-direct] ComfyUI 未运行，按三件套拉起（--disable-mmap --disable-fast-disk --high-ram）");
        Path log = Path.of(comfyHome, "_comfyui_noveldirect.log");
        ProcessBuilder pb = new ProcessBuilder(Path.of(comfyHome, "venv", "Scripts", "python.exe").toString(),
                "-u", "main.py", "--port", "8188", "--disable-mmap", "--disable-fast-disk", "--high-ram");
        pb.directory(Path.of(comfyHome).toFile());
        pb.redirectOutput(log.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("KMP_DUPLICATE_LIB_OK", "TRUE");
        pb.start();
        for (int i = 0; i < 60; i++) {
            Thread.sleep(3000);
            try {
                java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create(comfyUrl + "/system_stats")).timeout(java.time.Duration.ofSeconds(3)).GET().build();
                java.net.http.HttpClient.newHttpClient().send(req, java.net.http.HttpResponse.BodyHandlers.discarding());
                return;
            } catch (Exception ignore) { /* 继续等 */ }
        }
        throw new IllegalStateException("ComfyUI 拉起超时（180s），请查 " + log);
    }

    /** Qwen-Image t2i：提交工作流 → 轮询 → 从 ComfyUI output 拷出到目标路径。 */
    private void genImage(String tpl, String prompt, long seed, String prefix, Path out) throws Exception {
        String wf = tpl.replace("$PROMPT", jsonEscape(prompt))
                .replace("$NEG", "")
                .replace("$SEED", String.valueOf(seed))
                .replace("$PREFIX", prefix);
        java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
        String body = Json.write(Map.of("prompt", Json.readObject(wf)));
        java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(
                java.net.URI.create(comfyUrl + "/prompt"))
                .header("Content-Type", "application/json")
                .timeout(java.time.Duration.ofSeconds(30))
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        String resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString()).body();
        Map<String, Object> queued = Json.readObject(resp);
        String pid = String.valueOf(queued.get("prompt_id"));
        if (pid == null || "null".equals(pid)) throw new IllegalStateException("ComfyUI 入队失败：" + truncate(resp, 200));
        for (int i = 0; i < 120; i++) {   // 20 张图级任务，单张 10 分钟上限
            Thread.sleep(5000);
            Map<String, Object> h = Json.readObject(client.send(java.net.http.HttpRequest.newBuilder(
                    java.net.URI.create(comfyUrl + "/history/" + pid)).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString()).body());
            if (h != null && h.get(pid) instanceof Map<?, ?> entry) {
                Map<String, Object> outs = (Map<String, Object>) ((Map<?, ?>) entry).get("outputs");
                if (outs != null && !outs.isEmpty()) {
                    for (Object o : outs.values()) {
                        Map<String, Object> od = (Map<String, Object>) o;
                        if (od.get("images") instanceof List<?> imgs && !imgs.isEmpty()) {
                            Map<String, Object> im = (Map<String, Object>) imgs.get(0);
                            String sub = im.get("subfolder") == null ? "" : String.valueOf(im.get("subfolder"));
                            Path src = sub.isBlank() ? Path.of(comfyOutput, String.valueOf(im.get("filename")))
                                    : Path.of(comfyOutput, sub, String.valueOf(im.get("filename")));
                            Files.createDirectories(out.getParent());
                            Files.copy(src, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                            return;
                        }
                    }
                    throw new IllegalStateException("ComfyUI 完成但无图片输出（节点报错请看 ComfyUI 日志）");
                }
                Object status = ((Map<?, ?>) entry).get("status");
                if (status instanceof Map<?, ?> st && "error".equals(String.valueOf(((Map<?, ?>) st).get("status_str")))) {
                    throw new IllegalStateException("ComfyUI 执行出错（prompt_id=" + pid + "）");
                }
            }
        }
        throw new IllegalStateException("ComfyUI 生成超时（10 分钟，prompt_id=" + pid + "）");
    }

    private Path copyTemplate(Path pd, String name) throws Exception {
        Path src = Path.of(projectsRoot, "_templates", name);
        if (!Files.isRegularFile(src)) throw new IllegalStateException("模板缺失：" + src);
        Path dst = pd.resolve(name);
        Files.copy(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        return dst;
    }

    /** edl 从分镜 shots 直接推导：clips:[{shot:1},…]（按镜序全收）。 */
    private Path writeEdl(Path pd, String storyboardJson, String slug) throws Exception {
        Map<String, Object> sb = Json.readObject(storyboardJson);
        List<Object> clips = new ArrayList<>();
        int i = 0;
        for (Object o : (List<Object>) sb.get("shots")) {
            Map<String, Object> shot = (Map<String, Object>) o;
            clips.add(Map.of("shot", ((Number) shot.getOrDefault("id", ++i)).intValue()));
        }
        Path f = pd.resolve("edl-" + slug + ".json");
        Files.writeString(f, Json.write(Map.of("clips", clips)), StandardCharsets.UTF_8);
        return f;
    }

    /** 同步跑 prodline CLI（doctor 用）；cmd 已含子命令与参数。 */
    private int runCmd(int modeUnused, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("java", "-Dfile.encoding=UTF-8",
                "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-cp", prodlineHome + "/out;" + prodlineHome + "/lib/cordis4j-core-0.4.2.jar",
                "prodline.Main"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Path log = Files.createTempFile("novel-direct-prodline", ".log");
        pb.redirectOutput(log.toFile());
        pb.redirectErrorStream(true);
        return pb.start().waitFor();
    }

    /** 素材图片预览（白名单：只允许 projectsRoot 下的文件，防目录穿越）。 */
    public Path previewFile(String path) {
        Path root = Path.of(projectsRoot).toAbsolutePath().normalize();
        Path f = Path.of(path).toAbsolutePath().normalize();
        if (!f.startsWith(root)) throw new IllegalArgumentException("越界路径，仅允许项目产物目录");
        if (!Files.isRegularFile(f)) throw new IllegalArgumentException("文件不存在");
        return f;
    }

    /**
     * 二道门素材替换上传：用户对验收清单里的某张图不满意时，直接传自己的图覆盖。
     *
     * <p>安全约束与 previewFile 同源（projectsRoot 白名单 + 只允许覆盖已存在的素材文件 +
     * 只收 png/jpg）。若覆盖的是角色卡，同步刷新 ComfyUI 参考图目录，保证后续
     * produce 出片用到的 refMap 指向的是替换后的图。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> uploadAsset(Long id, String targetFile, byte[] bytes, String filename) {
        NovelDirectProject p = must(id);
        if (p.getStatus() != NovelDirectProject.Status.ASSETS_DONE) {
            throw new IllegalStateException("当前状态（" + p.getStatus() + "）不允许替换素材，仅素材验收阶段可替换");
        }
        if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("上传内容为空");
        Path root = Path.of(projectsRoot).toAbsolutePath().normalize();
        Path target = Path.of(targetFile).toAbsolutePath().normalize();
        if (!target.startsWith(root)) throw new IllegalArgumentException("越界路径，仅允许覆盖项目产物目录内的素材");
        if (!Files.isRegularFile(target)) throw new IllegalArgumentException("只允许覆盖验收清单里已有的素材文件");
        String lower = target.getFileName().toString().toLowerCase();
        if (!lower.endsWith(".png") && !lower.endsWith(".jpg") && !lower.endsWith(".jpeg")) {
            throw new IllegalArgumentException("只支持 png/jpg 图片");
        }
        try {
            // 保留原图一份（同名 .bak-时间戳），替换可回退
            Path backup = target.resolveSibling(target.getFileName() + ".bak-"
                    + LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
            Files.copy(target, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            Files.write(target, bytes);

            Map<String, Object> asset = Json.readObject(p.getAssetJson());
            boolean isCharCard = false;
            for (String key : List.of("cards", "scenes")) {
                List<Object> rows = asset.get(key) instanceof List<?> l ? new ArrayList<Object>(l) : new ArrayList<>();
                for (Object o : rows) {
                    if (o instanceof Map<?, ?> m && target.toString().equals(String.valueOf(m.get("file")))) {
                        ((Map<String, Object>) m).put("source", "user-upload");
                        ((Map<String, Object>) m).put("originName", filename);
                        if ("cards".equals(key)) isCharCard = true;
                    }
                }
                asset.put(key, rows);
            }
            // 角色卡被替换 → 同步刷 ComfyUI 参考图（refMap 里的文件名 = 角色名.png）
            if (isCharCard) {
                Path refDir = Path.of(comfyInput, "ND" + id + "_refs");
                if (Files.isDirectory(refDir)) {
                    Files.copy(target, refDir.resolve(target.getFileName()),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            asset.put("lastUpload", LocalDateTime.now() + " " + filename);
            p.setAssetJson(Json.write(asset));
            repo.save(p);
            log.info("[novel-direct] 素材替换 id={} target={} size={}", id, target, bytes.length);
            return detail(id);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("写文件失败：" + e.getMessage(), e);
        }
    }


    private static String jsonEscape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** 主动让 ComfyUI 卸载模型还显存（只卸模型不杀进程；失败静默——守护进程会兜底）。 */
    void freeComfyModels() {
        try {
            java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                            java.net.URI.create(comfyUrl + "/free"))
                    .header("Content-Type", "application/json")
                    .timeout(java.time.Duration.ofSeconds(30))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                            "{\"unload_models\":true,\"free_memory\":true}")).build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding());
            log.info("[novel-direct] 已通知 ComfyUI 卸载模型释放显存");
        } catch (Exception e) {
            log.debug("[novel-direct] 释放显存跳过：{}", e.getMessage());
        }
    }

    private static String sanitize(String s) {
        return s.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
    }

    private NovelDirectProject must(Long id) {
        return repo.findById(id).orElseThrow(() -> new IllegalArgumentException("任务不存在: " + id));
    }

    private final ExecutorService prodlineWorkers = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "novel-direct-prodline");
        t.setDaemon(true);
        return t;
    });
}
