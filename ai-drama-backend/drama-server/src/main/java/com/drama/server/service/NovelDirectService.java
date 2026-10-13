package com.drama.server.service;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.NovelAdapter;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import com.drama.server.event.DramaEvents;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.AppUser;
import com.drama.server.model.entity.NovelDirectProject;
import com.drama.server.repo.NovelDirectRepo;
import com.drama.server.security.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    private final com.drama.server.repo.NovelLibraryRepo novelLibraryRepo;
    private final com.drama.server.repo.NovelDirectArtifactRepo artifactRepo;
    private final ApplicationEventPublisher events;

    /** prodline 引擎模块根目录（Maven 统一管理，胖 jar 在 target/）。 */
    @Value("${drama.prodline.home:D:/project/code/ai-drama/ai-drama-backend/prodline-engine}")
    private String prodlineHome;

    /** 项目侧落盘根目录（资产边界：所有产物落这里，不进仓库）。 */
    @Value("${drama.prodline.projects-root:D:/project/novel/ai-drama-projects}")
    private String projectsRoot;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "novel-direct-worker");
        t.setDaemon(true);
        return t;
    });

    public NovelDirectService(NovelDirectRepo repo, DramaKernel kernel,
                              com.drama.server.repo.NovelLibraryRepo novelLibraryRepo,
                              com.drama.server.repo.NovelDirectArtifactRepo artifactRepo,
                              ApplicationEventPublisher events) {
        this.repo = repo;
        this.kernel = kernel;
        this.novelLibraryRepo = novelLibraryRepo;
        this.artifactRepo = artifactRepo;
        this.events = events;
    }

    /** 创建直通任务并立即返回（适配在后台线程跑，前端轮询 GET /{id}）。 */
    public NovelDirectProject create(String title, String novelText, String reviewMode) {
        if (novelText == null || novelText.isBlank()) {
            throw new IllegalArgumentException("小说正文不能为空");
        }
        if (novelText.length() > 200_000) {
            throw new IllegalArgumentException("单次最多 20 万字（一章或几章即可）");
        }
        NovelDirectProject p = new NovelDirectProject();
        p.setTitle(title == null || title.isBlank() ? deriveTitle(novelText) : title.trim());
        p.setNovelText(novelText);
        p.setOwnerId(CurrentUser.requireId());
        p.setReviewMode("platform".equalsIgnoreCase(reviewMode == null ? "" : reviewMode.trim())
                ? NovelAdapter.REVIEW_MODE_PLATFORM : NovelAdapter.REVIEW_MODE_UNRESTRICTED);
        p = repo.save(p);
        final Long id = p.getId();
        worker.submit(() -> runScreenplay(id));
        return p;
    }

    private static final String TITLE_SYS =
            "你是短剧编辑。根据给出的小说片段起一个不超过12字的标题，只输出标题文字，不要书名号、引号和任何解释。";

    /**
     * 标题为空时自动起名：① 抠小说开头的《…》；② 抠不到调 LLM 快速起标题（本地优先、云端兜底）；
     * ③ 都失败回落「未命名」。同步执行（本地约 10 秒 / 云端 2~5 秒，在 create 60 秒超时内）。
     */
    private String deriveTitle(String novelText) {
        try {
            var m = java.util.regex.Pattern.compile("《(.+?)》").matcher(novelText);
            if (m.find()) return sanitizeTitle(m.group(1));
            String excerpt = novelText.substring(0, Math.min(novelText.length(), 600));
            if (!"cloud".equalsIgnoreCase(llmProvider)) {
                try {
                    return sanitizeTitle(String.valueOf(callLocalLlm(TITLE_SYS, excerpt).get("novel")));
                } catch (java.io.IOException e) {
                    // 本地 llama-server 未启动/不可达 → 云端（WorkBuddy 交接）
                }
            }
            // 2026-10-13：硅基流动用不了，云端兜底默认走 WorkBuddy 交接（不再依赖 silflowKey）
            return sanitizeTitle(String.valueOf(callCloudLlm(TITLE_SYS, excerpt, null).get("novel")));
        } catch (Exception ignore) {
            // 起标题失败不阻塞建任务
        }
        return "未命名";
    }

    /** 标题清洗：去书名号/引号/换行、替换非法文件名字符、限长 24。 */
    private String sanitizeTitle(String s) {
        if (s == null) return "未命名";
        String t = s.replace("《", "").replace("》", "")
                .replaceAll("[\\\\/:*?\"<>|\\r\\n]", "").trim();
        if (t.isBlank()) return "未命名";
        return t.length() > 24 ? t.substring(0, 24) : t;
    }

    /** 后台第一段·编剧：小说正文 → 事件图谱（无分镜），完成后 SCREENPLAY_DONE 等用户确认。 */    void runScreenplay(Long id) {
        NovelDirectProject p = repo.findById(id).orElse(null);
        if (p == null) return;
        p.setStatus(NovelDirectProject.Status.SCREENPLAY_RUNNING);
        repo.save(p);
        try {
            NovelAdapter adapter = (NovelAdapter) kernel.requireActive(Capability.NOVEL_ADAPTER, null);
            StageResult r = adapter.adaptScreenplay(novelRequest(p),
                    new com.drama.server.pipeline.HostPluginContext(
                            "novel-direct", mediaRoot(), com.drama.plugin.api.ProgressReporter.NOOP));
            p.setProviderId(r.providerId());
            p.setSummary(r.summary());
            p.setPayloadJson(r.payloadJson());
            Map<String, Object> payload = Json.readObject(r.payloadJson());
            p.setEventsJson(Json.write(asMap(payload.get("events"))));
            p.setStatus(NovelDirectProject.Status.SCREENPLAY_DONE);
            repo.save(p);
        } catch (Exception e) {
            log.error("[novel-direct] 编剧失败 id={}", id, e);
            markFailed(p, "编剧：" + e.getMessage());
        }
    }

    /** 用户确认编剧（第二道确认门的前置）：触发分镜拆分；DONE 但自校验失败时允许重跑分镜。 */
    public Map<String, Object> screenplayConfirm(Long id) {
        NovelDirectProject p = requireOwned(id);
        if (p.getStatus() != NovelDirectProject.Status.SCREENPLAY_DONE
                && p.getStatus() != NovelDirectProject.Status.DONE) {
            throw new IllegalStateException("编剧未完成或已确认（status=" + p.getStatus() + "）");
        }
        p.setStatus(NovelDirectProject.Status.STORYBOARD_RUNNING);
        p.setCheckOverall(null);
        p.setCheckJson(null);
        p.setErrorMsg(null);
        repo.save(p);
        worker.submit(() -> runStoryboard(id));
        return Map.of("id", id, "status", "STORYBOARD_RUNNING");
    }

    /**
     * 从指定节点重新执行（回退该节点及其全部下游产物）。stage ∈ screenplay|storyboard|assets|produce。
     *
     * <p>对应前端四个「重新执行」按钮：对某节点产出不满意、或门禁拦下时，从该节点重出。
     * 规则：<b>只允许在非运行中的终态回退</b>（运行中先等它跑完，不打断后台线程）；
     * 回退即废弃下游——重跑编剧清掉全部下游，重跑素材覆盖旧角色卡/场景图，重跑出片覆盖旧成片。
     */
    public Map<String, Object> rerun(Long id, String stage) {
        NovelDirectProject p = requireOwned(id);
        if (stage == null || stage.isBlank()) {
            throw new IllegalArgumentException("stage 不能为空（screenplay|storyboard|assets|produce）");
        }
        switch (stage.trim().toLowerCase()) {
            case "screenplay" -> {
                Set<NovelDirectProject.Status> allowed = EnumSet.of(
                        NovelDirectProject.Status.SCREENPLAY_DONE, NovelDirectProject.Status.DONE,
                        NovelDirectProject.Status.CONFIRMED, NovelDirectProject.Status.ASSETS_DONE,
                        NovelDirectProject.Status.PRODUCTION_DONE, NovelDirectProject.Status.PRODUCTION_FAILED,
                        NovelDirectProject.Status.FAILED);
                if (!allowed.contains(p.getStatus())) {
                    throw new IllegalStateException("当前状态（" + p.getStatus() + "）不可重跑编剧，请等当前步骤完成");
                }
                // 废弃编剧及全部下游产物（小说正文/标题保留，重新出事件图谱）
                p.setEventsJson(null);
                p.setStoryboardJson(null);
                p.setCheckJson(null);
                p.setCheckOverall(null);
                p.setAssetJson(null);
                p.setProjectDir(null);
                p.setProfilePath(null);
                p.setRunId(null);
                p.setRunDir(null);
                p.setSummary(null);
                p.setErrorMsg(null);
                repo.save(p);
                worker.submit(() -> runScreenplay(id));
                return Map.of("id", id, "status", "SCREENPLAY_RUNNING");
            }
            case "storyboard" -> {
                // 复用第二道确认门的前置逻辑：SCREENPLAY_DONE（编剧已确认）或 DONE（自校验失败/不满意）均可重跑分镜
                return screenplayConfirm(id);
            }
            case "assets" -> {
                Set<NovelDirectProject.Status> allowed = EnumSet.of(
                        NovelDirectProject.Status.CONFIRMED, NovelDirectProject.Status.ASSETS_DONE,
                        NovelDirectProject.Status.FAILED);
                if (!allowed.contains(p.getStatus())) {
                    throw new IllegalStateException("当前状态（" + p.getStatus() + "）不可重跑素材");
                }
                p.setAssetJson(null);
                p.setErrorMsg(null);
                repo.save(p);
                worker.submit(() -> runAssets(id));
                return Map.of("id", id, "status", "ASSETS_RUNNING");
            }
            case "produce" -> {
                Set<NovelDirectProject.Status> allowed = EnumSet.of(
                        NovelDirectProject.Status.ASSETS_DONE, NovelDirectProject.Status.PRODUCTION_DONE,
                        NovelDirectProject.Status.PRODUCTION_FAILED);
                if (!allowed.contains(p.getStatus())) {
                    throw new IllegalStateException("当前状态（" + p.getStatus() + "）不可重跑出片");
                }
                // 回退到素材已确认态，复用 produce 完整链路（ComfyUI 探活/代填 profile/doctor/run）
                p.setStatus(NovelDirectProject.Status.ASSETS_DONE);
                p.setErrorMsg(null);
                repo.save(p);
                return produce(id);
            }
            default -> throw new IllegalArgumentException("未知节点：" + stage + "（可选 screenplay|storyboard|assets|produce）");
        }
    }

    /** 出片验收失败后：调 accept_loop classify 出两档分类（B 重出 / C 豁免），供前端决策面板勾选。 */
    public Map<String, Object> acceptClassify(Long id) {
        NovelDirectProject p = requireOwned(id);
        String profilePath = p.getProfilePath();
        if (profilePath == null || profilePath.isBlank()) {
            throw new IllegalStateException("尚未生成出片配置，无法分类（可能未到出片环节）");
        }
        Map<String, Object> profile;
        try {
            profile = Json.readObject(Files.readString(Path.of(profilePath), StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("出片配置读取失败：" + e.getMessage());
        }
        Map<String, Object> paths = (Map<String, Object>) profile.get("paths");
        Path accept = Path.of(String.valueOf(paths.get("acceptJson")));
        if (!Files.isRegularFile(accept)) {
            return Map.of("available", false, "note", "未找到验收单（可能未到验收阶段即失败），无法分类");
        }
        String python = String.valueOf(paths.getOrDefault("python", "D:/soft/ComfyUI/venv/Scripts/python.exe"));
        Path acceptLoop = dramaExtScript(paths, "accept_loop.py");
        Path out = accept.getParent().resolve("验收分类.json");
        List<String> cmd = new ArrayList<>(List.of(python, acceptLoop.toString(),
                "classify", "--accept", accept.toString(), "--out", out.toString()));
        try {
            int code = runPython(cmd, 120);
            if (code != 0) throw new IllegalStateException("accept_loop classify 失败（exit=" + code + "）");
            Map<String, Object> cls = Json.readObject(Files.readString(out, StandardCharsets.UTF_8));
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("available", true);
            r.put("classify", cls);
            r.put("classifyFile", out.toString());
            r.put("regenMinPerShot", 38);
            return r;
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("验收分类失败：" + e.getMessage());
        }
    }

    /** 单镜重出：注入 gen.only + 换 seed，run --fromStage gen 只重出失败镜并重走下游验收链。 */
    public Map<String, Object> regenShots(Long id, List<Integer> shots) {
        NovelDirectProject p = requireOwned(id);
        if (p.getStatus() != NovelDirectProject.Status.PRODUCTION_FAILED
                && p.getStatus() != NovelDirectProject.Status.PRODUCTION_DONE) {
            throw new IllegalStateException("当前状态（" + p.getStatus() + "）不可单镜重出，仅出片失败/完成后可重出");
        }
        if (shots == null || shots.isEmpty()) {
            throw new IllegalArgumentException("shots 不能为空（逗号分隔镜号）");
        }
        String profilePath = p.getProfilePath();
        if (profilePath == null || profilePath.isBlank()) {
            throw new IllegalStateException("尚未生成出片配置，无法重出");
        }
        try {
            Path pf = Path.of(profilePath);
            Map<String, Object> profile = Json.readObject(Files.readString(pf, StandardCharsets.UTF_8));
            Map<String, Object> flow = (Map<String, Object>) profile.get("flow");
            Map<String, Object> flowArgs = (Map<String, Object>) flow.get("args");
            Map<String, Object> gen = (Map<String, Object>) flowArgs.get("gen");
            if (gen == null) { gen = new LinkedHashMap<>(); flowArgs.put("gen", gen); }
            gen.put("only", new ArrayList<>(shots));
            gen.put("skipExisting", false);
            gen.put("seedBase", System.currentTimeMillis() % 100000000L);
            // ★ 重出前删除该镜旧产物（2026-10-13 实锤）：ComfyUI 同名文件已存在时会把新片
            //   存成 _00002 序号递增，而下游 accept/assemble/burn 按固定 _00001 后缀找文件
            //   ⇒ 验到旧片、新片白出。删干净让重出产物稳定落 _00001。
            deleteShotProducts(profile, shots);
            Files.writeString(pf, Json.write(profile), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("重出配置注入失败：" + e.getMessage());
        }
        // 后台单镜重出：--fromStage gen 跳过已 PASS 的前置门禁，从 gen 起重跑下游验收链
        String pf = profilePath;
        prodlineWorkers.submit(() -> {
            if (cancelRequested.remove(id)) return;   // 排队期间被取消（cancel 已回退状态）
            int code = -1;
            Process proc = null;
            try {
                proc = startRunProcess("run", "--profile", pf, "--fromStage", "gen");
                runningProcs.put(id, proc);
                if (cancelRequested.remove(id)) {      // 启动瞬间被取消 → 杀掉刚起的进程
                    killTree(proc);
                    runningProcs.remove(id);
                    return;
                }
                code = proc.waitFor();
            } catch (Exception e) {
                log.error("[novel-direct] 单镜重出 run 异常 id={}", id, e);
                code = -1;
            } finally {
                if (proc != null) runningProcs.remove(id);
            }
            if (cancelRequested.remove(id)) return;    // 运行中被取消（kill 已发生，cancel 已回退状态）
            NovelDirectProject q = repo.findById(id).orElse(null);
            if (q != null) {
                q.setStatus(code == 0 ? NovelDirectProject.Status.PRODUCTION_DONE
                        : NovelDirectProject.Status.PRODUCTION_FAILED);
                if (code != 0) q.setErrorMsg("单镜重出失败（exit=" + code + "），可再次重出或豁免");
                repo.save(q);
            }
        });
        p.setStatus(NovelDirectProject.Status.PRODUCTION_RUNNING);
        p.setErrorMsg(null);
        repo.save(p);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id);
        r.put("status", "PRODUCTION_RUNNING");
        r.put("regenShots", shots);
        return r;
    }

    /** 重出前删除指定镜的全部产物（_00001/_00002/_00003 三件套），避免 ComfyUI 序号递增。 */
    private void deleteShotProducts(Map<String, Object> profile, List<Integer> shots) {
        try {
            Map<String, Object> paths = (Map<String, Object>) profile.get("paths");
            String clipsDir = paths == null ? "" : String.valueOf(paths.getOrDefault("clipsDir", ""));
            String clipPrefix = paths == null ? "" : String.valueOf(paths.getOrDefault("clipPrefix", ""));
            if (clipsDir.isBlank() || clipPrefix.isBlank()) return;
            for (int shotNo : shots) {
                String base = clipPrefix + String.format("%02d", shotNo);
                for (int seq = 1; seq <= 3; seq++) {
                    String suffix = String.format("_%05d", seq);
                    for (String ext : new String[]{".mp4", "-audio.mp4", ".png"}) {
                        try {
                            Files.deleteIfExists(Path.of(clipsDir, base + suffix + ext));
                        } catch (Exception ignore) {
                        }
                    }
                }
            }
        } catch (Exception ignore) {
        }
    }

    /**
     * 取消出片（2026-10-11）：标记取消 + kill 当前 run 进程树 + 回退到素材已确认。
     *
     * <p>三种落点都覆盖：
     * <ul>
     *   <li>排队中（还没轮到跑）→ 标记，执行体开头发现后直接跳过；</li>
     *   <li>冷启动中（COMFY_BOOTING 的 ensureComfy 循环）→ 标记，ensureComfy 后不再继续；</li>
     *   <li>生产中（run 已在跑）→ kill 进程树，run 的 waitFor 返回后识别取消、不回写失败态。</li>
     * </ul>
     * 回退到 {@code ASSETS_DONE}（素材已确认），用户可重新点出片。
     */
    public Map<String, Object> cancelProduction(Long id) {
        NovelDirectProject p = requireOwned(id);
        NovelDirectProject.Status st = p.getStatus();
        if (st != NovelDirectProject.Status.PRODUCTION_RUNNING
                && st != NovelDirectProject.Status.COMFY_BOOTING) {
            throw new IllegalStateException("当前状态（" + st + "）不可取消，仅「成片启动中/生产中」可取消");
        }
        cancelRequested.add(id);
        Process proc = runningProcs.get(id);
        if (proc != null) killTree(proc);
        // 立即回退：用户马上看到「已取消，可重新出片」，不等 run 任务体（它可能还排在队列后面）
        p.setStatus(NovelDirectProject.Status.ASSETS_DONE);
        p.setErrorMsg("已取消出片（可重新出片）");
        p.setRunId(null);
        repo.save(p);
        log.info("[novel-direct] 取消出片 id={} 原状态={}", id, st);
        return Map.of("id", id, "cancelled", true, "status", "ASSETS_DONE");
    }

    /** 豁免留痕：调 accept_loop waive 追加 _flips.jsonl（喂门槛校准）。 */
    public Map<String, Object> waiveShot(Long id, String shot, String reason) {
        NovelDirectProject p = requireOwned(id);
        if (shot == null || shot.isBlank()) throw new IllegalArgumentException("shot 不能为空");
        String profilePath = p.getProfilePath();
        if (profilePath == null || profilePath.isBlank()) {
            throw new IllegalStateException("尚未生成出片配置，无法豁免");
        }
        Map<String, Object> profile;
        try {
            profile = Json.readObject(Files.readString(Path.of(profilePath), StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("出片配置读取失败：" + e.getMessage());
        }
        Map<String, Object> paths = (Map<String, Object>) profile.get("paths");
        Path accept = Path.of(String.valueOf(paths.get("acceptJson")));
        Path clsFile = accept.getParent().resolve("验收分类.json");
        if (!Files.isRegularFile(clsFile)) {
            throw new IllegalStateException("分类文件不存在，请先执行验收分类");
        }
        String python = String.valueOf(paths.getOrDefault("python", "D:/soft/ComfyUI/venv/Scripts/python.exe"));
        Path acceptLoop = dramaExtScript(paths, "accept_loop.py");
        Path flips = accept.getParent().resolve("_flips.jsonl");
        List<String> cmd = new ArrayList<>(List.of(python, acceptLoop.toString(),
                "waive", "--class", clsFile.toString(), "--shot", shot, "--verdict", "waive",
                "--reason", reason == null || reason.isBlank() ? "人工豁免" : reason, "--flips", flips.toString()));
        try {
            int code = runPython(cmd, 60);
            if (code != 0) throw new IllegalStateException("accept_loop waive 失败（exit=" + code + "）");
            return Map.of("id", id, "shot", shot, "waived", true, "flips", flips.toString());
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("豁免留痕失败：" + e.getMessage());
        }
    }

    /**
     * 自学习看板（2026-10-11）：门槛指标 + 升级候选 + 「两周 0 误伤」升硬门禁提示。
     *
     * <p>直接读文件算指标（与 accept_dashboard.py / evolve.py 同口径，但不依赖 python 环境）：
     * <ul>
     *   <li>gen 一次通过率 / 人判翻转率 / 门禁误报率 / regen 判真率 ← projectsRoot 下
     *       {@code **分镜验收单.json} + {@code **_flips.jsonl}；</li>
     *   <li>digest 签名 Top + 升[规律]候选 + 草稿待过目 ← {@code knowledge/directing/_inbox}；</li>
     *   <li>hardGate 提示 ← 近 14 天翻转留痕中 reason 含「误报」的 waive 数 = 0 且样本 &gt; 0。</li>
     * </ul>
     *
     * <p>纯读盘、零副作用；任何单个文件读坏都降级跳过，不阻断看板。
     */
    public Map<String, Object> selfLearning() {
        CurrentUser.require();
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Path root = Path.of(projectsRoot).toAbsolutePath().normalize();
            List<Path> acceptSheets = new ArrayList<>();
            List<Path> flipsFiles = new ArrayList<>();
            if (Files.isDirectory(root)) {
                try (java.util.stream.Stream<Path> stream = Files.walk(root)) {
                    for (Path f : stream.filter(Files::isRegularFile).toList()) {
                        String name = f.getFileName().toString();
                        if ("分镜验收单.json".equals(name)) acceptSheets.add(f);
                        else if ("_flips.jsonl".equals(name)) flipsFiles.add(f);
                    }
                }
            }

            // ── 验收单：pass / fail / skip ──
            long nShots = 0, nPass = 0, nFail = 0, nSkip = 0;
            List<Map<String, Object>> sheets = new ArrayList<>();
            for (Path sp : acceptSheets) {
                try {
                    Map<String, Object> d = Json.readObject(Files.readString(sp, StandardCharsets.UTF_8));
                    long pass = 0, fail = 0, skip = 0;
                    for (Object o : (List<?>) d.getOrDefault("shots", List.of())) {
                        if (!(o instanceof Map<?, ?> sm)) continue;
                        String v = acceptVerdictOf(sm);
                        if ("fail".equals(v)) fail++;
                        else if ("skip".equals(v)) skip++;
                        else pass++;
                    }
                    nShots += pass + fail + skip; nPass += pass; nFail += fail; nSkip += skip;
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("project", sp.getParent() != null && sp.getParent().getParent() != null
                            ? sp.getParent().getParent().getFileName().toString() : "?");
                    row.put("shots", pass + fail + skip);
                    row.put("pass", pass);
                    row.put("fail", fail);
                    row.put("skip", skip);
                    sheets.add(row);
                } catch (Exception ignore) {
                    // 单个验收单读坏不阻断整个看板
                }
            }

            // ── 翻转留痕（_flips.jsonl）──
            long nWaive = 0, nFlipPass = 0, nRegen = 0, nFp = 0, recentFlips = 0, recentFp = 0;
            LocalDateTime twoWeeksAgo = LocalDateTime.now().minusDays(14);
            for (Path fp : flipsFiles) {
                try {
                    for (String line : Files.readString(fp, StandardCharsets.UTF_8).split("\\R")) {
                        line = line.trim();
                        if (line.isEmpty()) continue;
                        try {
                            Map<String, Object> rec = Json.readObject(line);
                            String verdict = String.valueOf(rec.getOrDefault("verdict", ""));
                            String reason = String.valueOf(rec.getOrDefault("reason", ""));
                            boolean recent = flipRecent(String.valueOf(rec.get("at")), twoWeeksAgo);
                            if (recent) recentFlips++;
                            if ("waive".equals(verdict)) {
                                nWaive++;
                                if (reason.contains("误报")) {
                                    nFp++;
                                    if (recent) recentFp++;
                                }
                            } else if ("flip_pass".equals(verdict)) nFlipPass++;
                            else if ("regen".equals(verdict)) nRegen++;
                        } catch (Exception ignore) {
                            // 单行损坏跳过
                        }
                    }
                } catch (Exception ignore) {
                    // 单文件读取失败跳过
                }
            }

            double fpRate = nFail > 0 ? (double) nFp / nFail : -1;
            boolean fpAlert = nFail > 0 && fpRate > 0.15;

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("sheets", sheets.size());
            metrics.put("shots", nShots);
            metrics.put("pass", nPass);
            metrics.put("fail", nFail);
            metrics.put("skip", nSkip);
            metrics.put("genFirstPassRate", nShots > 0 ? round2((double) nPass / nShots) : null);
            metrics.put("flipRate", nFail > 0 ? round2((double) (nWaive + nFlipPass) / nFail) : null);
            metrics.put("falsePositiveRate", nFail > 0 ? round2(fpRate) : null);
            metrics.put("regenRate", nFail > 0 ? round2((double) nRegen / nFail) : null);
            metrics.put("fpAlert", fpAlert);
            metrics.put("fpAlertThreshold", 0.15);

            Map<String, Object> flips = new LinkedHashMap<>();
            flips.put("waive", nWaive);
            flips.put("flipPass", nFlipPass);
            flips.put("regen", nRegen);
            flips.put("falsePositive", nFp);
            flips.put("recentFlips", recentFlips);
            flips.put("recentFalsePositive", recentFp);

            // ── 两周 0 误伤 → 升硬门禁提示（对应复盘方案 W2-4 的「WARN 两周观察」）──
            Map<String, Object> hardGate = new LinkedHashMap<>();
            hardGate.put("windowDays", 14);
            hardGate.put("eligible", recentFlips > 0 && recentFp == 0);
            if (recentFlips > 0 && recentFp == 0) {
                hardGate.put("hint", "近 14 天 " + recentFlips + " 次人判翻转、0 次标「误报」——"
                        + "当前 WARN 观察判据可评估升硬门禁（FAIL 拦截）。");
            } else if (recentFp > 0) {
                hardGate.put("hint", "近 14 天有 " + recentFp + " 次标「误报」的翻转，先查误报判据再谈升级。");
            } else {
                hardGate.put("hint", "近 14 天暂无翻转留痕，样本不足，继续观察。");
            }

            // ── 经验库升级候选（knowledge/directing/_inbox）──
            List<Map<String, Object>> digestTop = new ArrayList<>();
            long upgradeCandidates = 0, pendingEntries = 0;
            Path knowledge = Path.of(prodlineHome, "knowledge", "directing");
            Path statsP = knowledge.resolve("_inbox").resolve("stats.json");
            if (Files.isRegularFile(statsP)) {
                try {
                    Map<String, Object> stats = Json.readObject(Files.readString(statsP, StandardCharsets.UTF_8));
                    List<Map.Entry<String, Object>> entries = new ArrayList<>();
                    for (Map.Entry<String, Object> e : stats.entrySet()) {
                        if (!(e.getValue() instanceof Map<?, ?> sm)) continue;
                        long count = countOf(sm);
                        if (count >= 2) upgradeCandidates++;
                        entries.add(new java.util.AbstractMap.SimpleEntry<>(e.getKey(), e.getValue()));
                    }
                    entries.sort((a, b) -> Long.compare(
                            countOf((Map<?, ?>) b.getValue()),
                            countOf((Map<?, ?>) a.getValue())));
                    for (int i = 0; i < Math.min(8, entries.size()); i++) {
                        Map.Entry<String, Object> e = entries.get(i);
                        Map<?, ?> sm = (Map<?, ?>) e.getValue();
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("signature", e.getKey());
                        row.put("count", sm.get("count"));
                        row.put("layers", sm.get("layers"));
                        row.put("sources", sm.get("sources"));
                        row.put("last", sm.get("last"));
                        digestTop.add(row);
                    }
                } catch (Exception ignore) {
                    // stats.json 损坏跳过
                }
            }
            Path inbox = knowledge.resolve("_inbox");
            if (Files.isDirectory(inbox)) {
                try (java.util.stream.Stream<Path> s = Files.list(inbox)) {
                    for (Path md : s.filter(p -> p.getFileName().toString().endsWith(".md")).toList()) {
                        for (String line : Files.readString(md, StandardCharsets.UTF_8).split("\\R")) {
                            if (line.startsWith("- [")) pendingEntries++;
                        }
                    }
                } catch (Exception ignore) {
                    // 草稿区读取失败跳过
                }
            }

            Map<String, Object> evolve = new LinkedHashMap<>();
            evolve.put("digestTop", digestTop);
            evolve.put("upgradeCandidates", upgradeCandidates);
            evolve.put("pendingEntries", pendingEntries);

            out.put("metrics", metrics);
            out.put("flips", flips);
            out.put("hardGate", hardGate);
            out.put("evolve", evolve);
            out.put("sheets", sheets);
            out.put("generatedAt", LocalDateTime.now().toString());
        } catch (Exception e) {
            log.warn("[novel-direct] 自学习看板读取失败：{}", e.getMessage());
            out.put("error", e.getMessage());
        }
        return out;
    }

    /** 镜级总判：任一门 FAIL 即 fail；含 SKIP 即 skip；否则 pass（大小写不敏感）。 */
    private static String acceptVerdictOf(Map<?, ?> shot) {
        Object to = shot.get("text");
        Object lo = shot.get("lipsync");
        String tv = to instanceof Map<?, ?> tm ? String.valueOf(tm.get("verdict")).toUpperCase() : "";
        String lv = lo instanceof Map<?, ?> lm ? String.valueOf(lm.get("verdict")).toUpperCase() : "";
        if (tv.contains("FAIL") || lv.contains("FAIL")) return "fail";
        if (tv.contains("SKIP") || lv.contains("SKIP")) return "skip";
        return "pass";
    }

    /** 从 stats.json 条目里取跨源命中计数（缺省 0）。 */
    private static long countOf(Map<?, ?> m) {
        Object c = m.get("count");
        return c instanceof Number n ? n.longValue() : 0;
    }

    /** 判断翻转记录是否落在最近 14 天内（at 为 ISO-8601 秒级时间）。 */
    private static boolean flipRecent(String at, LocalDateTime twoWeeksAgo) {
        if (at == null || at.isBlank()) return false;
        try {
            String s = at.substring(0, Math.min(19, at.length()));
            return LocalDateTime.parse(s).isAfter(twoWeeksAgo);
        } catch (Exception e) {
            return false;
        }
    }

    private static double round2(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    /** 从 profile paths 反推 drama-ext 脚本路径（gateScript 的 grand → drama-ext/<name>）。 */
    private Path dramaExtScript(Map<String, Object> paths, String name) {
        for (String anchor : new String[]{"gateScript", "qcScript", "upscaleScript"}) {
            Object a = paths.get(anchor);
            if (a == null || String.valueOf(a).isBlank()) continue;
            Path parent = Path.of(String.valueOf(a)).toAbsolutePath().getParent();
            Path grand = parent == null ? null : parent.getParent();
            if (grand == null) continue;
            Path cand = grand.resolve("drama-ext").resolve(name);
            if (Files.isRegularFile(cand)) return cand;
        }
        throw new IllegalStateException(name + " 定位失败（gateScript/qcScript 未指向 prodline-capability/plugins 内）");
    }

    /** 后台第二段·分镜：小说正文 + 已确认编剧 → 分镜表 → prodline check 自校验 → DONE。 */
    void runStoryboard(Long id) {
        NovelDirectProject p = repo.findById(id).orElse(null);
        if (p == null) return;
        try {
            NovelAdapter adapter = (NovelAdapter) kernel.requireActive(Capability.NOVEL_ADAPTER, null);
            Map<String, String> upstream = new LinkedHashMap<>();
            upstream.put(NovelAdapter.NOVEL_TEXT_KEY, p.getNovelText());
            upstream.put(NovelAdapter.NOVEL_TITLE_KEY, p.getTitle());
            upstream.put(NovelAdapter.SCREENPLAY_JSON_KEY, p.getEventsJson());
            String rm = p.getReviewMode() == null || p.getReviewMode().isBlank()
                    ? NovelAdapter.REVIEW_MODE_UNRESTRICTED : p.getReviewMode().trim();
            upstream.put(NovelAdapter.REVIEW_MODE_KEY, rm);
            StageRequest req = new StageRequest("novel-sb-" + id, "NOVEL_DIRECT", null,
                    upstream, List.of(), false);
            StageResult r = adapter.adaptStoryboard(req,
                    new com.drama.server.pipeline.HostPluginContext(
                            "novel-direct", mediaRoot(), com.drama.plugin.api.ProgressReporter.NOOP));
            p.setProviderId(r.providerId());
            p.setSummary(r.summary());
            p.setPayloadJson(r.payloadJson());
            Map<String, Object> payload = Json.readObject(r.payloadJson());
            p.setEventsJson(Json.write(asMap(payload.get("events"))));
            p.setStoryboardJson(Json.write(asMap(payload.get("storyboard"))));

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
            notifyStatus(p, "DONE", "分镜自校验 " + p.getCheckOverall()
                    + "，可前往确认编剧与分镜产物");
        } catch (Exception e) {
            log.error("[novel-direct] 分镜失败 id={}", id, e);
            p = repo.findById(id).orElse(p);
            if (p != null) {
                p.setStatus(NovelDirectProject.Status.SCREENPLAY_DONE);
                p.setErrorMsg("分镜拆分：" + truncate(String.valueOf(e.getMessage()), 900));
                repo.save(p);
            }
        }
    }

    /** 统一构造适配上游请求。审查工作流模式随 upstream 透传（payloadJson 唯一通道铁律）。 */
    private StageRequest novelRequest(NovelDirectProject p) {
        Map<String, String> upstream = new LinkedHashMap<>();
        upstream.put(NovelAdapter.NOVEL_TEXT_KEY, p.getNovelText());
        upstream.put(NovelAdapter.NOVEL_TITLE_KEY, p.getTitle());
        String rm = p.getReviewMode() == null || p.getReviewMode().isBlank()
                ? NovelAdapter.REVIEW_MODE_UNRESTRICTED : p.getReviewMode().trim();
        upstream.put(NovelAdapter.REVIEW_MODE_KEY, rm);
        return new StageRequest("novel-" + p.getId(), "NOVEL_DIRECT", null,
                upstream, List.of(), false);
    }

    private void markFailed(NovelDirectProject p, String msg) {
        NovelDirectProject fresh = repo.findById(p.getId()).orElse(p);
        fresh.setStatus(NovelDirectProject.Status.FAILED);
        fresh.setErrorMsg(truncate(msg, 990));
        repo.save(fresh);
        notifyStatus(fresh, "FAILED", truncate(msg, 500));
    }

    /** 关键节点发站内通知（通知失败不影响主流程）。 */
    private void notifyStatus(NovelDirectProject p, String status, String detail) {
        try {
            events.publishEvent(new DramaEvents.NovelDirectStatus(
                    p.getId(), p.getOwnerId(), status, p.getTitle(), detail));
        } catch (RuntimeException ex) {
            log.warn("[novel-direct] 通知发布失败 id={}: {}", p.getId(), ex.getMessage());
        }
    }

    /** 调 prodline check CLI（creative 预设），输出 JSON 解析后返回。evFile 可空（外部导入无事件图谱）。 */
    private Map<String, Object> runProdlineCheck(Path sbFile, Path evFile) throws Exception {
        Path outLog = Files.createTempFile("novel-direct-check", ".log");
        List<String> cmd = new ArrayList<>(List.of("java", "-Dfile.encoding=UTF-8",
                "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-cp", prodlineHome + "/target/prodline-engine-1.0.0.jar",
                "prodline.Main", "check",
                "--storyboard", sbFile.toString(),
                "--preset", "creative"));
        if (evFile != null) {
            cmd.add("--events");
            cmd.add(evFile.toString());
        }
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
        NovelDirectProject p = requireOwned(id);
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
            if (p.getEventsJson() != null && !p.getEventsJson().isBlank()) {
                Files.writeString(dir.resolve("novel-events.json"), p.getEventsJson(), StandardCharsets.UTF_8);
            } else {
                // 外部导入无事件图谱：doctor 要求 novelEvents 文件存在（fail-closed），
                // 落一个空图占位（适配在上游已完成，run 流程不消费事件内容）。
                Files.writeString(dir.resolve("novel-events.json"), "{\"events\":[]}", StandardCharsets.UTF_8);
            }
            // 字幕中英双语默认（2026-10-13）：落盘前把分镜 lines 翻成英文写 lines_en；
            // 翻译失败只 WARN 不阻断（字幕降级纯中文），不开双语则不翻。
            String sbJson = p.getStoryboardJson();
            if (subtitleBilingual) {
                sbJson = translateStoryboardLines(sbJson);
            }
            Files.writeString(dir.resolve("storyboard.json"), sbJson, StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("适配说明.md"), buildReadme(p), StandardCharsets.UTF_8);

            // 外部导入：把暂存的角色图/关键帧搬进正式项目目录（runAssets 会跳过已存在的、refMap 优先关键帧）
            if ("IMPORT".equals(p.getSource())) {
                Path stage = Path.of(projectsRoot, "_imports", String.valueOf(p.getId()));
                copyTreeIfPresent(stage.resolve("charCards"), dir.resolve("charCards"));
                copyTreeIfPresent(stage.resolve("关键帧"), dir.getParent().getParent().getParent().resolve("关键帧"));
            }

            p.setStatus(NovelDirectProject.Status.CONFIRMED);
            p.setProjectDir(dir.toString());
            repo.save(p);
            // 外部导入：确认后自动出图（角色定妆卡 + 每镜关键帧 + 场景图），不满意再单张替换/重生成（2026-10-13 用户拍板）
            if ("IMPORT".equals(p.getSource())) {
                worker.submit(() -> runAssets(id));
            }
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

    /**
     * 外部导入（2026-10-12）：用户上传现成分镜 JSON + 角色图/镜关键帧图，跳过 LLM 编剧/分镜/出图，
     * 仍走 prodline check 自校验 → 用户确认 → 素材 → 出片全链。
     *
     * <p>与 create() 的差异：不入 LLM 队列（同步 check，秒级），状态直达 DONE（check FAIL 也是 DONE，
     * 与 runStoryboard 口径一致，由 confirm() 的 PASS 门禁拦确认）；上传文件先落暂存区
     * {projects-root}/_imports/{id}/，confirm() 时才搬进正式项目目录（资产边界同规则）。
     *
     * @param storyboardJson 分镜表 JSON（prodline StoryboardGate 契约：chars/scenes/sceneSpec/shots[]）
     * @param charImages     角色图，文件名主名=角色名（如 颜良.png）
     * @param shotImages     镜关键帧图，文件名主名=shot_id（如 zd-01.png）——produce 时作为该镜首参考图
     */
    public Map<String, Object> importProject(String title, String novelText, String storyboardJson,
                                             List<org.springframework.web.multipart.MultipartFile> charImages,
                                             List<org.springframework.web.multipart.MultipartFile> shotImages) {
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("标题不能为空");
        }
        if (storyboardJson == null || storyboardJson.isBlank()) {
            throw new IllegalArgumentException("分镜 JSON 不能为空（可由分镜提示词 md 转换而来）");
        }
        Map<String, Object> sb = Json.readObject(storyboardJson);
        if (sb == null) {
            throw new IllegalArgumentException("分镜 JSON 不可解析");
        }
        Map<String, Object> norm = normalizeImportStoryboard(sb);
        // 事件溯源自动合成（2026-10-12）：run 流程的 gates.eventGraph 是硬门禁——每镜必须声明 events
        // 且引用必须落在图谱内。外部导入没有上游图谱可引，故：
        // ① 全部镜缺 events 声明 → 按"一镜一事件"合成（ev01..evNN，chapter 取镜号章节数）；
        // ② 已有声明 → 按引用补齐图谱条目（引用了但图谱里没有的 id 由首引用镜提供 chapter/chars）。
        String synthEvents = synthesizeEventGraph(norm);

        NovelDirectProject p = new NovelDirectProject();
        p.setTitle(title.trim());
        p.setNovelText(novelText == null || novelText.isBlank()
                ? "【外部导入】分镜与角色图由用户上传，未经过 LLM 编剧。" : novelText);
        p.setOwnerId(CurrentUser.requireId());
        p.setSource("IMPORT");
        p.setProviderId("import");
        p.setStatus(NovelDirectProject.Status.CHECKING);
        @SuppressWarnings("unchecked")
        List<Object> shots = (List<Object>) norm.get("shots");
        @SuppressWarnings("unchecked")
        Map<String, Object> chars = (Map<String, Object>) norm.get("chars");
        p.setSummary("外部导入：" + shots.size() + " 镜 / " + chars.size() + " 角色"
                + "（角色图 " + sizeOf(charImages) + "，关键帧 " + sizeOf(shotImages) + "）");
        p.setStoryboardJson(Json.write(norm));
        if (synthEvents != null) {
            p.setEventsJson(synthEvents);
        }
        p = repo.save(p);

        // 暂存上传图：_imports/{id}/charCards、_imports/{id}/关键帧（confirm() 搬进正式目录）
        List<String> warns = new ArrayList<>();
        try {
            Path stage = Path.of(projectsRoot, "_imports", String.valueOf(p.getId()));
            Path cardDir = stage.resolve("charCards");
            Path kfDir = stage.resolve("关键帧");
            Files.createDirectories(cardDir);
            Files.createDirectories(kfDir);
            if (charImages != null) {
                for (org.springframework.web.multipart.MultipartFile f : charImages) {
                    if (f == null || f.isEmpty()) continue;
                    String base = baseName(f.getOriginalFilename());
                    if (base.isBlank()) { warns.add("角色图文件名缺主名，已跳过：" + f.getOriginalFilename()); continue; }
                    f.transferTo(cardDir.resolve(base + ".png"));
                }
            }
            if (shotImages != null) {
                for (org.springframework.web.multipart.MultipartFile f : shotImages) {
                    if (f == null || f.isEmpty()) continue;
                    String base = baseName(f.getOriginalFilename());
                    if (base.isBlank()) { warns.add("关键帧文件名缺主名，已跳过：" + f.getOriginalFilename()); continue; }
                    f.transferTo(kfDir.resolve(base + ".png"));
                }
            }
            // 自校验：只查分镜契约（无事件图谱，--events 缺省）
            Path tmp = Files.createTempDirectory("nd-import-" + p.getId());
            Path sbFile = tmp.resolve("storyboard.json");
            Files.writeString(sbFile, p.getStoryboardJson(), StandardCharsets.UTF_8);
            Map<String, Object> check = runProdlineCheck(sbFile, null);
            p.setCheckJson(Json.write(check));
            p.setCheckOverall(String.valueOf(check.getOrDefault("overall", "FAIL")));
            p.setStatus(NovelDirectProject.Status.DONE);
            if (!warns.isEmpty()) {
                p.setErrorMsg("导入警告：" + truncate(String.join("；", warns), 900));
            }
            repo.save(p);
            notifyStatus(p, "DONE", "外部导入完成，自校验 " + p.getCheckOverall() + "，请检视后确认");
        } catch (Exception e) {
            log.error("[novel-direct] 导入失败 id={}", p.getId(), e);
            p.setStatus(NovelDirectProject.Status.FAILED);
            p.setErrorMsg("导入：" + truncate(String.valueOf(e.getMessage()), 900));
            repo.save(p);
        }
        return detail(p.getId());
    }

    /** 导入分镜规范化：镜像 SilflowNovelAdapter.normalizeShots 的兜底口径（id/shot_id/frames/visual/lines）。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> normalizeImportStoryboard(Map<String, Object> sb) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("novel", String.valueOf(sb.getOrDefault("novel", "")));
        Map<String, Object> chars = asMap(sb.get("chars"));
        if (chars.isEmpty()) {
            throw new IllegalArgumentException("chars 角色锚点不能为空（角色名 → 40 字内外貌锚点）");
        }
        out.put("chars", chars);
        List<Object> scenes = sb.get("scenes") instanceof List<?> l && !l.isEmpty()
                ? new ArrayList<Object>(l) : List.of("s01");
        out.put("scenes", scenes);
        if (sb.get("sceneSpec") instanceof Map<?, ?> spec) {
            out.put("sceneSpec", spec);
        }
        if (!(sb.get("shots") instanceof List<?> raw) || raw.isEmpty()) {
            throw new IllegalArgumentException("shots 不能为空");
        }
        List<Object> shots = new ArrayList<>();
        int seq = 0;
        for (Object o : raw) {
            if (!(o instanceof Map<?, ?>)) continue;
            Map<String, Object> s = new LinkedHashMap<>((Map<String, Object>) o);
            seq++;
            s.put("id", s.get("id") instanceof Number n ? n.intValue() : seq);
            String shotId = s.get("shot_id") == null || String.valueOf(s.get("shot_id")).isBlank()
                    ? String.format("zd-%02d", seq) : String.valueOf(s.get("shot_id"));
            s.put("shot_id", shotId);
            s.put("scene", String.valueOf(s.getOrDefault("scene", scenes.get(0))));
            String visual = String.valueOf(s.getOrDefault("visual", "")).trim();
            if (visual.isEmpty()) {
                throw new IllegalArgumentException("第 " + seq + " 镜 visual 画面描述不能为空");
            }
            s.put("visual", visual);
            s.put("characters", s.get("characters") instanceof List<?> cl ? cl : List.of());
            s.put("lines", s.get("lines") instanceof List<?> ll ? ll : List.of());
            s.put("events", s.get("events") instanceof List<?> el ? el : List.of());
            int frames;
            if (s.get("frames") instanceof Number n) {
                frames = n.intValue();
            } else if (s.get("durationSec") instanceof Number n) {
                frames = (int) Math.round(n.doubleValue() * 24);
            } else {
                frames = 72;
            }
            // 上限 362：H3 原生节点训练区间 124~362 帧（15.1s，nodes_minimax_h3.py tooltip）。
            // 2026-10-12 前钳 144 导致长台词镜全部被截到 6 秒（用户发现"台词说不完"根因之一）。
            s.put("frames", Math.max(48, Math.min(362, frames)));
            shots.add(s);
        }
        if (shots.isEmpty()) {
            throw new IllegalArgumentException("shots 里没有合法的镜对象");
        }
        out.put("shots", shots);
        return out;
    }

    private static int sizeOf(List<org.springframework.web.multipart.MultipartFile> l) {
        return l == null ? 0 : (int) l.stream().filter(f -> f != null && !f.isEmpty()).count();
    }

    /**
     * 为导入分镜合成事件溯源图谱（gates.eventGraph 硬门禁）。
     * 返回图谱 JSON（写入 eventsJson）；全部镜已有合法声明且无需补图时返回 null（保留"无图谱"现状，
     * 由 check/报错如实暴露）。镜号 IMG-S-01-xx 的章节号取 01。
     */
    @SuppressWarnings("unchecked")
    private String synthesizeEventGraph(Map<String, Object> norm) {
        List<Object> shots = (List<Object>) norm.get("shots");
        // ① 全缺声明 → 一镜一事件
        boolean noneDeclared = shots.stream().allMatch(s -> {
            List<?> el = (List<?>) ((Map<String, Object>) s).get("events");
            return el == null || el.isEmpty();
        });
        if (noneDeclared) {
            for (int i = 0; i < shots.size(); i++) {
                ((Map<String, Object>) shots.get(i)).put("events", List.of(String.format("ev%02d", i + 1)));
            }
        }
        // ② 收集全部引用，按引用补齐图谱条目
        Map<String, Map<String, Object>> evById = new LinkedHashMap<>();
        for (Object o : shots) {
            Map<String, Object> s = (Map<String, Object>) o;
            List<?> els = (List<?>) s.get("events");
            if (els == null || els.isEmpty()) continue;   // 个别镜缺声明：留给 gate 如实报错
            for (Object e : els) {
                String eid = String.valueOf(e);
                evById.computeIfAbsent(eid, k -> {
                    Map<String, Object> ev = new LinkedHashMap<>();
                    ev.put("id", k);
                    ev.put("chapter", chapterOfShotId(String.valueOf(s.get("shot_id"))));
                    ev.put("title", truncate("镜 " + s.get("shot_id"), 60));
                    ev.put("summary", truncate(String.valueOf(s.get("visual")), 120));
                    if (s.get("characters") instanceof List<?> cl && !cl.isEmpty()) ev.put("chars", cl);
                    return ev;
                });
            }
        }
        if (evById.isEmpty()) return null;
        Map<String, Object> graph = new LinkedHashMap<>();
        graph.put("novel", String.valueOf(norm.getOrDefault("novel", "")));
        graph.put("events", new ArrayList<>(evById.values()));
        return Json.write(graph);
    }

    /** IMG-S-01-01 → 1；解析不出回落 1。 */
    private static int chapterOfShotId(String shotId) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:SHOT|IMG-S-)(\\d+)").matcher(shotId == null ? "" : shotId);
        try {
            return m.find() ? Math.max(1, Integer.parseInt(m.group(1))) : 1;
        } catch (NumberFormatException nfe) {
            return 1;
        }
    }

    /** 文件名主名（去扩展名，清洗非法字符）；无法得出主名返回空串。 */
    private static String baseName(String filename) {
        if (filename == null) return "";
        String t = Path.of(filename).getFileName().toString();
        int dot = t.lastIndexOf('.');
        if (dot > 0) t = t.substring(0, dot);
        return sanitize(t);
    }

    /** 目录存在则整目录拷入目标（不递归子目录，导入资产只有一层 png）。目标目录自动创建。 */
    private static void copyTreeIfPresent(Path src, Path dst) throws java.io.IOException {
        if (!Files.isDirectory(src)) return;
        Files.createDirectories(dst);
        try (var s = Files.list(src)) {
            for (Path f : s.toList()) {
                if (Files.isRegularFile(f)) {
                    Files.copy(f, dst.resolve(f.getFileName().toString()),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    /** 导入暂存区图片清单（检视用）：[{name,path,size}]，路径经 /api/novel-direct/file-raw 预览。 */
    private Map<String, Object> importStagingView(NovelDirectProject p) {
        Map<String, Object> out = new LinkedHashMap<>();
        Path stage = Path.of(projectsRoot, "_imports", String.valueOf(p.getId()));
        out.put("charImages", listImages(stage.resolve("charCards")));
        out.put("shotImages", listImages(stage.resolve("关键帧")));
        return out;
    }

    private List<Map<String, Object>> listImages(Path dir) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        try (var s = Files.list(dir)) {
            for (Path f : s.toList()) {
                if (!Files.isRegularFile(f)) continue;
                String n = f.getFileName().toString().toLowerCase();
                if (!n.endsWith(".png") && !n.endsWith(".jpg") && !n.endsWith(".jpeg")) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", f.getFileName().toString());
                m.put("path", f.toString());
                m.put("size", Files.size(f));
                out.add(m);
            }
        } catch (Exception e) {
            log.warn("[novel-direct] 列导入暂存图失败：{}", e.getMessage());
        }
        out.sort((a, b) -> String.valueOf(a.get("name")).compareTo(String.valueOf(b.get("name"))));
        return out;
    }

    /** 详情视图（前端轮询用）。 */
    public Map<String, Object> detail(Long id) {
        NovelDirectProject p = requireOwned(id);
        maybeFreeAfterProduction(p);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", p.getId());
        view.put("title", p.getTitle());
        view.put("status", p.getStatus().name());
        view.put("source", p.getSource());
        view.put("providerId", p.getProviderId());
        view.put("summary", p.getSummary());
        view.put("checkOverall", p.getCheckOverall());
        view.put("errorMsg", p.getErrorMsg());
        view.put("projectDir", p.getProjectDir());
        view.put("createdAt", String.valueOf(p.getCreatedAt()));
        view.put("updatedAt", String.valueOf(p.getUpdatedAt()));
        // 外部导入：暂存区图片清单（检视用，前端经 /file-raw 预览）
        if ("IMPORT".equals(p.getSource())) {
            view.put("importAssets", importStagingView(p));
        }
        // 确认清单：分镜/事件本体 + 自校验报告（前端渲染成清单）
        if (p.getEventsJson() != null) view.put("events", Json.readObject(p.getEventsJson()));
        if (p.getStoryboardJson() != null) view.put("storyboard", Json.readObject(p.getStoryboardJson()));
        if (p.getCheckJson() != null) view.put("check", Json.readObject(p.getCheckJson()));
        if (p.getAssetJson() != null) view.put("assets", Json.readObject(p.getAssetJson()));
        view.put("profilePath", p.getProfilePath());
        view.put("runId", p.getRunId());
        return view;
    }

    /** 任务列表：按最后更新时间倒序，支持分页（page/size）。非 ADMIN 只看自己的任务。 */
    public Map<String, Object> list(int page, int size) {
        if (page < 1) page = 1;
        if (size < 1) size = 20;
        if (size > 100) size = 100;
        // ★ 2026-10-11：原来是 repo.findAll() 拉全表再 subList 内存切片 —— 两个问题：
        //   ① 数据量一大就整表进内存；② 页码越界时 subList(from,to) 抛异常
        //      （total=0 而 page=2 ⇒ from=20 > to=0 ⇒ IllegalArgumentException）。
        //   改成 SQL 层真分页（与 NovelLibraryController 同款），越界自然返回空页。
        // 历史任务按「最后更新时间」倒序：最近有动作（重跑/出素材/出片）的排最前，
        // 而不是永远按创建先后固定排序。
        PageRequest pageable = PageRequest.of(page - 1, size,
                Sort.by(Sort.Direction.DESC, "updatedAt"));
        // ★ 2026-10-11 越权修复：非 ADMIN 只列自己的任务（与 DramaService.list 的 owner 过滤同口径）。
        AppUser u = CurrentUser.require();
        var pg = u.getRole() == AppUser.Role.ADMIN
                ? repo.findAll(pageable)
                : repo.findByOwnerId(u.getId(), pageable);
        long total = pg.getTotalElements();
        List<Map<String, Object>> items = new ArrayList<>();
        for (NovelDirectProject p : pg.getContent()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.getId());
            m.put("title", p.getTitle());
            m.put("status", p.getStatus().name());
            m.put("checkOverall", p.getCheckOverall());
            m.put("summary", p.getSummary());
            m.put("createdAt", String.valueOf(p.getCreatedAt()));
            m.put("updatedAt", String.valueOf(p.getUpdatedAt()));
            items.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", page);
        out.put("size", size);
        out.put("pages", pg.getTotalPages());
        return out;
    }

    /** 视为「进行中」的状态：删除会打断后台线程，默认需 force 才允许。单一来源见 NovelDirectProject.RUNNING。 */
    private static final Set<NovelDirectProject.Status> RUNNING_STATUS = NovelDirectProject.RUNNING;

    /**
     * 删除一条历史任务（2026-10-11 新增）。
     *
     * <p>两点刻意保守：
     * <ol>
     *   <li>进行中的任务默认拒绝（后台线程还在跑，删了会被写回），需 force=true；</li>
     *   <li><b>不动磁盘</b>——{@code projectDir} 下的成片/素材是项目资产，删除不可逆，
     *       只在响应里回给前端提示，由用户自行处置。</li>
     * </ol>
     */
    @Transactional
    public Map<String, Object> delete(Long id, boolean force) {
        NovelDirectProject p = requireOwned(id);
        NovelDirectProject.Status st = p.getStatus();
        if (RUNNING_STATUS.contains(st) && !force) {
            throw new IllegalStateException("任务正在运行（" + st.name()
                    + "），删除会打断后台执行。确需删除请勾选「强制删除」");
        }
        String dir = p.getProjectDir();
        repo.delete(p);
        // 级联清理产出资产记录（磁盘文件不删，只清表）
        artifactRepo.deleteByProjectId(id);
        log.info("[novel-direct] 删除任务 id={} status={} force={} dir={} artifacts 清理", id, st, force, dir);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", id);
        out.put("status", st == null ? "" : st.name());
        // 磁盘目录一律不删（不可逆），回给前端提示用户自行清理
        out.put("projectDir", dir == null ? "" : dir);
        out.put("dirRemoved", false);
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

    /** null 安全转字符串（空串兜底）。 */
    private static String nz(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 插件工作目录（媒体根下开一块，进度/缓存用）。 */
    private String mediaRoot() {
        return projectsRoot + "/_media";
    }

    // ════════════════════════════ 千问直出小说（生成 → 展示 → 一键进编剧分镜） ════════════════════════════

    /** 字幕中英双语（2026-10-13 用户拍板「中英文做成默认」）：confirm 落盘时把分镜 lines 翻译成
     *  英文写 lines_en，字幕阶段 subtitle.build 读到 textEn 自动产出中英双语块。默认开启，可关。 */
    @Value("${drama.subtitle.bilingual:true}")
    private boolean subtitleBilingual;

    /** 大模型提供方：local=本机 llama.cpp（默认），cloud=WorkBuddy 交接（2026-10-13 起，原硅基流动已弃用）。 */
    @Value("${drama.model.llm.provider:local}")
    private String llmProvider;

    /** 本机 llama-server 地址（Qwen3.8-27B GGUF）。未运行时自动拉起。 */
    @Value("${drama.model.llm.local.url:http://127.0.0.1:8081}")
    private String localLlmUrl;

    /** 本机 llama-server 可执行文件与模型（自动拉起用；手动场景仍可用 start_llama_server.bat）。 */
    @Value("${drama.model.llm.local.exe:D:/soft/llama.cpp/llama-server.exe}")
    private String localLlmExe;

    @Value("${drama.model.llm.local.model:D:/soft/ComfyUI/models/LLM/QQZ2026/Qwen3.8-27B-ZeroRefusal-UD-IQ4_XS-MTP-GGUF/Qwen3.8-27B-ZeroRefusal-UD-IQ4_XS-V3-Final-MTP.gguf}")
    private String localLlmModel;

    /** 数据落地根目录（宿主侧），用于推导 workbuddy 交接桥目录（与插件 AgentBridge.root 对齐）。 */
    @Value("${drama.data-dir:./data}")
    private String dataDir;

    /** WorkBuddy Agent 交接桥目录；空则取 <data-dir> 的兄弟 work/agent-bridge（对齐插件默认）。 */
    @Value("${drama.model.workbuddy.bridge-dir:}")
    private String workbuddyBridgeDir;

    /** WorkBuddy 交接用的模型 id（与插件 AgentBridge.DEFAULT_MODEL 一致）。 */
    @Value("${drama.model.workbuddy.model:deepseek-v4.1-flash}")
    private String workbuddyModel;

    /** 文本 LLM 交接超时（秒）。区别于 SPI 能力的 900s：翻译/起标题是 confirm/建任务的同步步骤，
     *  超时须短并快速降级（翻译降级纯中文、标题回落「未命名」），不能卡住入口。 */
    @Value("${drama.model.workbuddy.text-timeout-sec:60}")
    private int workbuddyTextTimeoutSec;

    /**
     * 用 AI 生成小说。
     * mode=full（默认）：直接输出完整短篇小说（1500~3000 字）。
     * mode=outline：输出大纲+人设+章纲，并标注总章数，为后续分章续写服务。
     * provider 为 local/cloud，请求级显式指定时严格按该提供方执行，不再自动回落。
     * reviewMode（页签一「AI 生成小说」专属开关，与编剧页签互不影响）：
     * unrestricted=内容无审查（缺省，不注入任何约束）；platform=番茄平台合规（注入审核红线）。
     * 生成完自动停本地 llama-server 释放显存。
     */
    public Map<String, Object> generateNovel(String theme, String model, String mode, String provider, String reviewMode) {
        String m = (mode == null || mode.isBlank()) ? "full" : mode.trim().toLowerCase();
        boolean platformReview = "platform".equalsIgnoreCase(reviewMode == null ? "" : reviewMode.trim());
        String platformClause = platformReview
                ? "\n平台合规红线（必守，输出要能直接通过平台审核）：不出现涉政敏感、邪教恐怖内容；"
                + "不出现性行为直接描写与低俗色情暗示；暴力写冲突与后果、不渲染血腥细节；"
                + "不出现未成年人犯罪/被侵害过程；不提供自杀自残方法；不教唆赌博吸毒；"
                + "主角行径有是非底线，价值观导向正向。题材本身不受限，红线在于呈现方式。\n"
                : "";
        String system, user;
        if ("outline".equals(m)) {
            system = "你是资深网络小说策划。根据用户给的主题或梗概，输出一份可直接用于分章续写的完整大纲。\n"
                    + "第一行用《xxx》给出书名；正文必须包含：\n"
                    + "1) 一句话梗概；\n"
                    + "2) 主要人物（名字、人设、彼此关系，后续章节必须严格保持一致）；\n"
                    + "3) 分章规划：每章用「第N章 · 章节标题」开头，写明本章钩子、核心冲突、悬念/反转；\n"
                    + "4) 最后另起一行写「【总章数：N】」（N 为阿拉伯数字）。\n"
                    + "只输出大纲本身，不要解释。" + platformClause;
            user = (theme == null || theme.isBlank()) ? "题材自定，写一本有爽感、适合短剧改编的网络小说大纲。" : theme;
        } else {
            system = "你是资深短剧小说作者。根据用户给的主题或梗概，直接输出一篇完整的短篇小说正文，"
                    + "要求：1500~3000 字；强戏剧冲突、有对白、有反转和悬念钩子，人物不超过 4 个且性格鲜明，"
                    + "场景集中适合短剧改编。第一行用《xxx》给出标题，之后直接是正文，不要任何解释性文字。" + platformClause;
            user = (theme == null || theme.isBlank()) ? "题材自定，写一个有爽感的短剧小说。" : theme;
        }

        String prov = (provider != null && !provider.isBlank()) ? provider.trim().toLowerCase()
                : (llmProvider == null ? "local" : llmProvider.trim().toLowerCase());
        String raw;
        String usedProvider;
        if ("cloud".equals(prov)) {
            raw = completeCloudRaw(system, user, model);
            usedProvider = "cloud";
        } else {
            try {
                raw = completeLocalRaw(system, user);
                usedProvider = "local";
            } catch (java.io.IOException e) {
                throw new IllegalStateException("本地千问不可用：" + e.getMessage() + "；如想走云端请选择「云端（WorkBuddy 交接）」", e);
            } finally {
                shutdownLocalLlm();
            }
        }

        Map<String, Object> out = extractTitleAndNovel(raw, null);
        out.put("provider", usedProvider);
        if ("outline".equals(m)) {
            out.put("mode", "serial");
            out.put("plannedChapters", parsePlannedChapters(raw));
        } else {
            out.put("mode", "short");
        }
        return saveToLibrary(out, theme);
    }

    /** 按大纲续写下一章，保证人设/伏笔/角色名连续。reviewMode 吃页签一「AI 生成小说」的开关。 */
    public Map<String, Object> continueChapter(Long libraryId, String model, String provider, String reviewMode) {
        com.drama.server.model.entity.NovelLibraryItem item = novelLibraryRepo.findById(libraryId)
                .orElseThrow(() -> new IllegalArgumentException("小说不存在: " + libraryId));
        String outline = item.getOutline();
        if (outline == null || outline.isBlank()) {
            throw new IllegalStateException("该小说没有大纲，无法续写；请先用「先出大纲」模式生成");
        }

        int next = (item.getChapterCount() == null ? 0 : item.getChapterCount()) + 1;
        List<Map<String, Object>> chapters = readChapters(item);

        StringBuilder user = new StringBuilder();
        user.append("书名：").append(item.getTitle()).append("\n\n");
        user.append("大纲与人设（必须严格遵守）：\n").append(truncate(outline, 3500)).append("\n\n");
        if (!chapters.isEmpty()) {
            Map<String, Object> last = chapters.get(chapters.size() - 1);
            user.append("上一章末尾（承上启下，不要重复）：\n")
                    .append(truncateEnd(String.valueOf(last.get("content")), 2000)).append("\n\n");
        }
        user.append("请创作第 ").append(next).append(" 章。要求：\n")
                .append("1) 严格使用大纲里的人名、关系、设定，不得更换角色名或场景；\n")
                .append("2) 有戏剧冲突、对白、钩子，适合短剧画面化；\n")
                .append("3) 第一行用《第 ").append(next).append(" 章 · xxx》给出本章标题，正文后直接跟「【本章完】」；\n")
                .append("4) 不要解释，不要写小结。");

        String system = "你是资深网络小说作者。严格按大纲和上一章末尾续写，保持人设、角色名、伏笔一致。只输出本章正文。"
                + ("platform".equalsIgnoreCase(reviewMode == null ? "" : reviewMode.trim())
                        ? "\n平台合规红线（必守，本章要能直接通过平台审核）：不出现涉政敏感、邪教恐怖内容；"
                        + "不出现性行为直接描写与低俗色情暗示；暴力写冲突与后果、不渲染血腥细节；"
                        + "不出现未成年人犯罪/被侵害过程；不提供自杀自残方法；不教唆赌博吸毒；"
                        + "剧情张力靠冲突与后果呈现，题材本身不受限，红线在呈现方式。"
                        : "");

        String prov = (provider != null && !provider.isBlank()) ? provider.trim().toLowerCase()
                : (llmProvider == null ? "local" : llmProvider.trim().toLowerCase());
        String raw;
        String usedProvider;
        if ("cloud".equals(prov)) {
            raw = completeCloudRaw(system, user.toString(), model);
            usedProvider = "cloud";
        } else {
            try {
                raw = completeLocalRaw(system, user.toString());
                usedProvider = "local";
            } catch (java.io.IOException e) {
                throw new IllegalStateException("本地千问不可用：" + e.getMessage() + "；如想走云端请选择「云端（WorkBuddy 交接）」", e);
            } finally {
                shutdownLocalLlm();
            }
        }

        Map<String, Object> parsed = extractTitleAndNovel(raw, "第 " + next + " 章");
        String chapterTitle = String.valueOf(parsed.get("title"));
        String chapterText = String.valueOf(parsed.get("novel"));
        if (chapterText.isBlank()) {
            throw new IllegalStateException("模型返回空内容，续写失败");
        }

        Map<String, Object> chapter = new LinkedHashMap<>();
        chapter.put("chapter", next);
        chapter.put("title", chapterTitle);
        chapter.put("content", chapterText);
        chapter.put("words", chapterText.length());
        chapters.add(chapter);
        item.setChaptersJson(Json.write(chapters));
        item.setChapterCount(next);
        item.setContent(buildManuscript(item));
        item.setProvider(usedProvider);
        novelLibraryRepo.save(item);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("libraryId", libraryId);
        out.put("chapter", next);
        out.put("title", chapterTitle);
        out.put("content", chapterText);
        out.put("totalWords", chapterText.length());
        out.put("provider", usedProvider);
        out.put("mode", "serial");
        out.put("chapterCount", next);
        out.put("plannedChapters", item.getPlannedChapters());
        return out;
    }

    private List<Map<String, Object>> readChapters(com.drama.server.model.entity.NovelLibraryItem item) {
        try {
            Object v = Json.read(item.getChaptersJson());
            if (v instanceof List<?> list) {
                List<Map<String, Object>> res = new ArrayList<>();
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> cast = (Map<String, Object>) m;
                        res.add(cast);
                    }
                }
                return res;
            }
        } catch (Exception ignore) { }
        return new ArrayList<>();
    }

    private String buildManuscript(com.drama.server.model.entity.NovelLibraryItem item) {
        StringBuilder sb = new StringBuilder();
        sb.append("《").append(item.getTitle()).append("》\n\n");
        if (item.getOutline() != null) sb.append(item.getOutline()).append("\n\n");
        for (Map<String, Object> ch : readChapters(item)) {
            sb.append("## ").append(ch.get("title")).append("\n\n")
              .append(ch.get("content")).append("\n\n");
        }
        return sb.toString();
    }

    private Integer parsePlannedChapters(String raw) {
        if (raw == null) return null;
        var m = java.util.regex.Pattern.compile("【总章数[：:]\\s*(\\d+)\\s*】").matcher(raw);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (Exception ignore) {}
        }
        var m2 = java.util.regex.Pattern.compile("共\\s*(?:计划?)?\\s*(\\d+)\\s*章").matcher(raw);
        if (m2.find()) {
            try { return Integer.parseInt(m2.group(1)); } catch (Exception ignore) {}
        }
        return null;
    }

    /** AI 生成的小说自动入小说库（失败不阻塞返回）。 */
    private Map<String, Object> saveToLibrary(Map<String, Object> out, String theme) {
        try {
            com.drama.server.model.entity.NovelLibraryItem lib = new com.drama.server.model.entity.NovelLibraryItem();
            lib.setTitle(String.valueOf(out.get("title")));
            lib.setContent(String.valueOf(out.get("novel")));
            lib.setTheme(theme);
            lib.setProvider(String.valueOf(out.get("provider")));
            String mode = String.valueOf(out.getOrDefault("mode", "short"));
            lib.setMode(mode);
            if ("serial".equals(mode)) {
                lib.setOutline(lib.getContent());
                lib.setChaptersJson("[]");
                lib.setChapterCount(0);
                Object planned = out.get("plannedChapters");
                if (planned instanceof Integer) lib.setPlannedChapters((Integer) planned);
                else if (planned instanceof Number) lib.setPlannedChapters(((Number) planned).intValue());
            }
            lib = novelLibraryRepo.save(lib);
            out.put("libraryId", lib.getId());
        } catch (Exception e) {
            System.out.println("[generateNovel] 小说入库失败（不影响返回）：" + e.getMessage());
        }
        return out;
    }

    /** 取字符串末尾最多 max 个字符。 */
    private String truncateEnd(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(s.length() - max);
    }

    /** 本地 llama-server 健康检查（秒级返回，不会阻塞）。 */
    private boolean localLlmAlive() {
        try {
            java.net.http.HttpClient c = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofMillis(800)).build();
            java.net.http.HttpRequest r = java.net.http.HttpRequest.newBuilder(
                    java.net.URI.create(localLlmUrl + "/health")).timeout(java.time.Duration.ofSeconds(2)).GET().build();
            return c.send(r, java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 确保本地 llama-server 在跑：没跑就按空闲显存自动拉起（层数控表：≥10.5G→28 / ≥8.5G→22 /
     * ≥6.5G→16 / ≥4.5G→8 / 更低→纯 CPU，与 start_llama_server.bat 同源），模型 13GB 加载约
     * 20~60 秒，最多等 3 分钟。并发请求只拉起一次（synchronized + 二次检查）。
     */
    private void ensureLocalLlm() {
        if (localLlmAlive()) return;
        synchronized (this) {
            if (localLlmAlive()) return;
            try {
                int freeMb = 0;
                Process q = new ProcessBuilder("nvidia-smi", "--query-gpu=memory.free",
                        "--format=csv,noheader,nounits").start();
                String out = new String(q.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                q.waitFor();
                if (!out.isBlank()) {
                    try { freeMb = Integer.parseInt(out.split("\\D+")[0]); } catch (Exception ignore) { }
                }
                int ngl = freeMb >= 10752 ? 28 : freeMb >= 8704 ? 22 : freeMb >= 6656 ? 16 : freeMb >= 4608 ? 8 : 0;
                String port = String.valueOf(java.net.URI.create(localLlmUrl).getPort());
                Path log = Path.of(System.getProperty("java.io.tmpdir"), "llama-server-auto.log");
                ProcessBuilder pb = new ProcessBuilder(localLlmExe, "-m", localLlmModel,
                        "-ngl", String.valueOf(ngl), "-c", "8192", "-t", "12",
                        "--host", "127.0.0.1", "--port", port, "--no-reasoning-preserve");
                pb.redirectOutput(log.toFile()).redirectErrorStream(true);
                localLlmProc = pb.start();   // 不 waitFor：服务进程独立存活，server 重启不影响它
                for (int i = 0; i < 60; i++) {
                    Thread.sleep(3000);
                    if (localLlmAlive()) {
                        System.out.println("[generateNovel] 本地 llama-server 已自动拉起（ngl=" + ngl + "，空闲显存 " + freeMb + "MiB）");
                        return;
                    }
                }
                throw new IllegalStateException("本地 llama-server 启动超时（180 秒），请看 " + log);
            } catch (IllegalStateException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("本地 llama-server 自动拉起失败：" + e.getMessage(), e);
            }
        }
    }

    /** 本服务拉起过的 llama-server 进程句柄（用于生成完自动释放 GPU 显存）。 */
    private volatile Process localLlmProc = null;

    /** 停掉本服务拉起的 llama-server，释放写作占用的显存（出图/出片前与生成完成后调用）。 */
    private void shutdownLocalLlm() {
        Process proc = localLlmProc;
        localLlmProc = null;
        if (proc == null || !proc.isAlive()) return;
        try {
            proc.destroy();
            if (!proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroyForcibly();
            }
            System.out.println("[gpu] llama-server 已自动停止，写作显存已释放");
        } catch (Exception e) {
            proc.destroyForcibly();
        }
    }

    /** 本地 raw：只返回模型原始文本。 */
    private String completeLocalRaw(String system, String user) throws java.io.IOException {
        ensureLocalLlm();
        // 注意：该模型（Qwen3.8 MTP）原生 thinking 标签是 <think>，不是 <thinking>。
        // 用 <thinking> 空块会让模型第一个 token 直接输出 <|im_end|>（空内容报错）。
        String prompt = "<|im_start|>system\n" + system + "<|im_end|>\n"
                + "<|im_start|>user\n" + user + "<|im_end|>\n"
                + "<|im_start|>assistant\n<think>\n\n</think>\n\n";
        String body = Json.write(Map.of(
                "prompt", prompt,
                "n_predict", -1,
                "temperature", 0.85, "top_p", 0.85, "top_k", 40, "repeat_penalty", 1.08,
                "cache_prompt", true,
                "stop", List.of("<|im_end|>", "<|im_start|>")));
        java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(5)).build();
        java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(
                java.net.URI.create(localLlmUrl + "/completion"))
                .header("Content-Type", "application/json")
                .timeout(java.time.Duration.ofMinutes(90))
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
        java.net.http.HttpResponse<String> resp;
        try {
            resp = client.send(req, java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.lang.InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.IOException("本地推理调用被中断", e);
        }
        if (resp.statusCode() / 100 != 2) {
            throw new java.io.IOException("本地推理 HTTP " + resp.statusCode() + "：" + truncate(resp.body(), 200));
        }
        Map<String, Object> root = Json.readObject(resp.body());
        String novel = String.valueOf(root.get("content"));
        if (novel.isBlank()) throw new java.io.IOException("本地推理返回空内容");
        return novel;
    }

    /**
     * 云端 raw：默认走 WorkBuddy 交接（2026-10-13 用户拍板「硅基流动用不了，默认 workbuddy」），
     * 只返回模型原始文本。model 参数（原硅基流动的模型 id）在 workbuddy 交接下不再采信，
     * 实际模型由 {@code drama.model.workbuddy.model} 决定。
     */
    private String completeCloudRaw(String system, String user, String model) {
        String schema = "payloadJson 是完整的小说正文文本（第一行可含《标题》），之后直接是正文，"
                + "不要任何解释性文字。";
        String novel = workbuddyComplete("NovelWriter", schema, system, user);
        if (novel.isBlank()) throw new IllegalStateException("大模型返回空内容");
        return novel;
    }

    // ════════════════════════════ WorkBuddy Agent 交接（文本 LLM） ════════════════════════════

    private static final String BRIDGE_PROTOCOL = "drama-agent-bridge/1";

    /**
     * 走 WorkBuddy Agent 交接通道完成一次文本产出（翻译 / 小说 / 起标题共用）。
     *
     * <p>WorkBuddy 模型通道是"前端 SDK + publishableKey + 精确 Origin 校验"形态，后端禁止直连
     * （官方把 BFF 代理列为禁用），故复用 agent-bridge 文件契约：写 req.json 到 inbox，等应答方
     * （WorkBuddy 智能体）回写 outbox 的 res.json。协议对齐插件 {@code AgentBridge}
     * （drama-agent-bridge/1）、桥目录共用同一个，保证应答方只认一套契约。
     *
     * <p>超时是显式失败（不是静默回落）：各调用点自行降级留痕，绝不假装产出。
     */
    private String workbuddyComplete(String capability, String responseSchema, String system, String user) {
        Path bridge = workbuddyBridgePath();
        Path inbox = bridge.resolve("inbox");
        Path outbox = bridge.resolve("outbox");
        Path archive = bridge.resolve("archive");
        try {
            Files.createDirectories(inbox);
            Files.createDirectories(outbox);
            Files.createDirectories(archive);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("workbuddy 交接目录不可写: " + bridge + "（" + e.getMessage() + "）", e);
        }

        String callId = "wb-" + capability.toLowerCase().replaceAll("[^a-z0-9]", "") + "-"
                + System.currentTimeMillis() + "-"
                + Integer.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextInt(0x1000, 0x10000));

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("protocol", BRIDGE_PROTOCOL);
        req.put("callId", callId);
        req.put("providerId", "workbuddy");
        req.put("model", workbuddyModel);
        req.put("capability", capability);
        req.put("stage", null);
        req.put("stageDisplay", null);
        req.put("projectId", null);
        req.put("expect", "text");
        req.put("responseSchema", responseSchema);
        req.put("system", system);
        req.put("user", user);
        req.put("input", Map.of());
        req.put("createdAt", java.time.Instant.now().toString());
        req.put("deadlineAt", java.time.Instant.now().plusMillis(workbuddyTextTimeoutSec * 1000L).toString());

        Path reqFile = inbox.resolve(callId + ".req.json");
        Path resFile = outbox.resolve(callId + ".res.json");
        writeAtomicString(reqFile, Json.write(req));
        log.info("[workbuddy] 已提交文本交接 {}（能力 {}）→ {}", callId, capability, reqFile);

        long deadlineNanos = System.nanoTime() + workbuddyTextTimeoutSec * 1_000_000_000L;
        while (System.nanoTime() < deadlineNanos) {
            if (Files.exists(resFile)) {
                return consumeWorkbuddy(reqFile, resFile, archive, callId);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        // 超时：显式失败。请求文件留在 inbox，人回来还能补交，不用重跑前序工序。
        throw new IllegalStateException("等待 WorkBuddy 智能体产出超时（" + workbuddyTextTimeoutSec + "s）"
                + "，未收到 " + resFile.getFileName() + "。请求仍在 " + reqFile);
    }

    /** 读回写、校验 ok、取 payloadJson、归档。 */
    private String consumeWorkbuddy(Path reqFile, Path resFile, Path archive, String callId) {
        String raw;
        try {
            raw = Files.readString(resFile, StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("workbuddy 交接响应读取失败: " + resFile + "（" + e.getMessage() + "）", e);
        }
        Map<String, Object> res;
        try {
            res = Json.readObject(raw);
        } catch (RuntimeException e) {
            throw new IllegalStateException("workbuddy 交接响应不是合法 JSON: " + resFile + " —— " + e.getMessage(), e);
        }
        try {
            Path dest = archive.resolve(callId);
            Files.createDirectories(dest);
            if (Files.exists(reqFile)) {
                Files.move(reqFile, dest.resolve(reqFile.getFileName()),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            if (Files.exists(resFile)) {
                Files.move(resFile, dest.resolve(resFile.getFileName()),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (java.io.IOException e) {
            log.warn("[workbuddy] 归档失败（不影响产出）: {} — {}", callId, e.getMessage());
        }
        boolean ok = Boolean.TRUE.equals(res.get("ok")) || "true".equalsIgnoreCase(String.valueOf(res.get("ok")));
        if (!ok) {
            String err = res.get("error") == null ? "(无 error 字段)" : String.valueOf(res.get("error"));
            throw new IllegalStateException("WorkBuddy 交接被判定失败（" + callId + "）: " + err);
        }
        Object payload = res.get("payloadJson");
        if (payload == null || String.valueOf(payload).isBlank()) {
            throw new IllegalStateException("workbuddy 交接响应缺少 payloadJson（" + callId + "）");
        }
        return String.valueOf(payload);
    }

    /** 桥目录：优先显式配置，否则 <data-dir> 的兄弟 work/agent-bridge（对齐插件 AgentBridge.root）。 */
    private Path workbuddyBridgePath() {
        if (workbuddyBridgeDir != null && !workbuddyBridgeDir.isBlank()) {
            return Path.of(workbuddyBridgeDir).toAbsolutePath();
        }
        return Path.of(dataDir).toAbsolutePath().resolveSibling("work").resolve("agent-bridge").toAbsolutePath();
    }

    /** 先写 .tmp 再原子移动，避免应答方读到半截 JSON。 */
    private static void writeAtomicString(Path target, String content) {
        try {
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("写 workbuddy 交接文件失败: " + target + "（" + e.getMessage() + "）", e);
        }
    }

    private Map<String, Object> callLocalLlm(String system, String user) throws java.io.IOException {
        return extractTitleAndNovel(completeLocalRaw(system, user), null);
    }

    // ════════════════════════════ 字幕中英双语翻译 ════════════════════════════

    private static final int TRANSLATE_BATCH = 30;

    /**
     * 字幕中英双语默认（2026-10-13 用户拍板「中英文做成默认」）：把 storyboard JSON 里每镜
     * lines 翻译成英文，写平行的 lines_en 数组（与 lines 一一对应，空行位置填空串）。
     * 下游 shot_accept.py 产字幕时间轴时把 lines_en 对齐到台词真值写 textEn，
     * SubtitlePlugin.build 读到 textEn 自动产出中英双语块（中文上、英文下）。
     * 翻译失败只 WARN 不阻断：字幕降级纯中文，出片照常（显式降级优于静默——留痕）。
     */
    private String translateStoryboardLines(String storyboardJson) {
        Map<String, Object> sb;
        try {
            sb = Json.readObject(storyboardJson);
        } catch (RuntimeException e) {
            log.warn("[novel-direct] storyboard JSON 不可解析，跳过双语翻译：{}", e.getMessage());
            return storyboardJson;
        }
        if (sb == null || !(sb.get("shots") instanceof List<?> shots)) return storyboardJson;

        // 1) 收集全部非空台词（保持逐句顺序）
        List<String> all = new ArrayList<>();
        for (Object o : shots) {
            if (o instanceof Map<?, ?> sm && sm.get("lines") instanceof List<?> l) {
                for (Object x : l) {
                    String t = String.valueOf(x).trim();
                    if (!t.isEmpty()) all.add(t);
                }
            }
        }
        if (all.isEmpty()) return storyboardJson;

        // 2) 分批翻译（避免单次输出过长被截断）
        Map<String, String> en = new LinkedHashMap<>();
        try {
            for (int i = 0; i < all.size(); i += TRANSLATE_BATCH) {
                List<String> batch = new ArrayList<>(all.subList(i, Math.min(i + TRANSLATE_BATCH, all.size())));
                List<String> out = translateBatch(batch);
                for (int j = 0; j < batch.size(); j++) {
                    if (j < out.size() && out.get(j) != null && !out.get(j).isBlank()) {
                        en.put(batch.get(j), out.get(j).trim());
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[novel-direct] 台词翻译失败，字幕降级纯中文：{}", e.getMessage());
            return storyboardJson;
        }
        if (en.isEmpty()) return storyboardJson;

        // 3) 回填 lines_en（与 lines 平行，空行位置填空串）
        for (Object o : shots) {
            if (!(o instanceof Map<?, ?> sm) || !(sm.get("lines") instanceof List<?> l)) continue;
            List<String> linesEn = new ArrayList<>();
            boolean any = false;
            for (Object x : l) {
                String e = en.get(String.valueOf(x).trim());
                linesEn.add(e == null ? "" : e);
                if (e != null) any = true;
            }
            if (any) ((Map<String, Object>) sm).put("lines_en", linesEn);
        }
        return Json.write(sb);
    }

    /**
     * 批量翻译中文台词 → 英文（默认 WorkBuddy 交接，2026-10-13 用户拍板「硅基流动用不了，默认 workbuddy」）。
     * 返回与输入等长的英文数组。交接超时/失败抛异常，由 {@link #translateStoryboardLines} 捕获降级纯中文。
     */
    private List<String> translateBatch(List<String> lines) {
        String system = "你是短剧对白中译英翻译。把每句中文台词翻成自然口语英文，保留语气与称呼，"
                + "不解释、不加引号、不编号。只输出一个 JSON 字符串数组，顺序与输入一一对应，长度必须相同。";
        String user = Json.write(lines);
        String schema = "payloadJson 必须是一个 JSON 字符串数组，长度与输入台词数组完全一致、顺序一一对应，"
                + "每项是该句台词的英文翻译（不加引号、不编号）。";
        String payload = workbuddyComplete("Translate", schema, system, user);
        Object parsed = extractJsonArray(payload);
        if (!(parsed instanceof List<?> arr)) {
            throw new IllegalStateException("翻译输出不是 JSON 数组：" + truncate(payload, 200));
        }
        List<String> out = new ArrayList<>();
        for (Object x : arr) out.add(String.valueOf(x).trim());
        return out;
    }

    /** 从模型输出里提取第一个 JSON 数组（容忍 ```json 代码块包裹 / 前后缀说明文字）。 */
    private Object extractJsonArray(String text) {
        if (text == null) return null;
        String t = text.trim();
        int i = t.indexOf('[');
        int j = t.lastIndexOf(']');
        if (i < 0 || j <= i) return null;
        try {
            return Json.read(t.substring(i, j + 1));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Map<String, Object> callCloudLlm(String system, String user, String model) {
        return extractTitleAndNovel(completeCloudRaw(system, user, model), null);
    }

    /** 《标题》提取 + 返回体组装。 */
    private Map<String, Object> extractTitleAndNovel(String novel, String fallbackTitle) {
        String t = null;
        var m = java.util.regex.Pattern.compile("《(.+?)》").matcher(novel);
        if (m.find()) t = m.group(1);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("title", t != null ? t : (fallbackTitle != null ? fallbackTitle : "千问小说"));
        out.put("novel", novel);
        return out;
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
        NovelDirectProject p = requireOwned(id);
        if (p.getStatus() != NovelDirectProject.Status.CONFIRMED && p.getStatus() != NovelDirectProject.Status.FAILED) {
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

            // ── ③ 逐角色出定妆卡 + Edit-2511 一致性变体 ─────────────────
            List<Map<String, Object>> cardRows = new ArrayList<>();
            long seed = System.currentTimeMillis() % 100000000L;
            // Edit 变体：模板与参考图目录就绪（模板缺失/解析失败时变体跳过，基准卡不受影响）
            String editTpl = null;
            try {
                editTpl = Files.readString(Path.of(projectsRoot, "_templates",
                        "qwen_image_edit_2511_workflow.json"), StandardCharsets.UTF_8);
            } catch (Exception e) {
                log.warn("[novel-direct] Edit-2511 模板缺失，变体跳过：{}", e.getMessage());
            }
            Path refDir = Path.of(comfyInput, "ND" + id + "_refs");
            Files.createDirectories(refDir);
            // 标准变体集：{文件后缀, 变体描述}——同一张基准脸出不同角度/表情，供 H3 出片与验收
            String[][] variants = {
                    {"侧脸", "45度侧脸半身照，身体与头部转向侧面"},
                    {"情绪", "面带微笑的情绪照，眼神有戏"},
            };
            for (Map.Entry<String, Object> e : chars.entrySet()) {
                String name = e.getKey();
                String anchor = String.valueOf(e.getValue());
                Path out = cards.resolve(name + ".png");
                // 已有角色卡（外部导入/上轮已出）：跳过生成与 Edit 变体，直接登记复用（可断点续跑）
                if (Files.isRegularFile(out) && Files.size(out) > 0) {
                    Files.copy(out, refDir.resolve(name + ".png"),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("type", "char");
                    row.put("name", name);
                    row.put("anchor", anchor);
                    row.put("file", out.toString());
                    row.put("ok", true);
                    row.put("source", "import");
                    cardRows.add(row);
                    log.info("[novel-direct] 角色卡已存在，复用不重生成 id={} {}", id, name);
                    continue;
                }
                String prompt = "电影质感半身定妆照：" + anchor
                        + "。正面站姿，纯色浅灰背景，柔和顶光，细节清晰，写实风格，短剧角色定妆图";
                genImage(tpl, prompt, seed += 7919, "nd_" + id + "_char_" + sanitize(name), out);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("type", "char");
                row.put("name", name);
                row.put("anchor", anchor);
                row.put("file", out.toString());
                row.put("prompt", prompt);
                row.put("ok", Files.size(out) > 0);
                row.put("seed", seed);
                row.put("source", "ai");
                cardRows.add(row);

                // ── Edit 一致性变体：以基准卡为参考图出同脸变体 ──────────
                if (editTpl != null && Boolean.TRUE.equals(row.get("ok"))) {
                    Files.copy(out, refDir.resolve(name + ".png"),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    String refImg = "ND" + id + "_refs/" + name + ".png";
                    for (String[] v : variants) {
                        Path vout = cards.resolve(name + "-" + v[0] + ".png");
                        Map<String, Object> vrow = new LinkedHashMap<>();
                        vrow.put("type", "char");
                        vrow.put("name", name);
                        vrow.put("variant", v[0]);
                        vrow.put("refFile", out.toString());
                        vrow.put("file", vout.toString());
                        vrow.put("source", "ai-edit");
                        try {
                            String vprompt = "同一个人物，" + v[1]
                                    + "，保持面部特征、发型、五官与参考图完全一致，纯色浅灰背景，写实风格";
                            vrow.put("prompt", vprompt);
                            long vseed = seed += 104729;
                            genImage(editTpl, refImg, vprompt, vseed,
                                    "nd_" + id + "_char_" + sanitize(name) + "_" + sanitize(v[0]), vout);
                            vrow.put("ok", Files.size(vout) > 0);
                            vrow.put("seed", vseed);
                        } catch (Exception ve) {
                            vrow.put("ok", false);
                            vrow.put("error", truncate(String.valueOf(ve.getMessage()), 300));
                            log.warn("[novel-direct] Edit 变体失败 id={} {} {}：{}", id, name, v[0], ve.getMessage());
                        }
                        cardRows.add(vrow);
                    }
                }
            }

            // ── ④ 逐场景出场景图（sceneSpec 有细节时用之，空间锚点不漂）──
            Map<String, Object> sceneSpec = asMap(storyboard.get("sceneSpec"));
            List<Map<String, Object>> sceneRows = new ArrayList<>();
            for (Object s : scenes) {
                String scene = String.valueOf(s);
                String detail = scene;
                Object spec = sceneSpec.get(scene);
                if (spec instanceof Map<?, ?> sm) {
                    StringBuilder b = new StringBuilder();
                    String loc = nz(sm.get("location")), tod = nz(sm.get("timeOfDay")),
                            light = nz(sm.get("light")), weather = nz(sm.get("weather"));
                    if (!loc.isEmpty()) b.append(loc); else b.append(scene);
                    if (!tod.isEmpty()) b.append("，").append(tod);
                    if (!light.isEmpty()) b.append("，光源：").append(light);
                    if (!weather.isEmpty()) b.append("，").append(weather);
                    if (sm.get("anchors") instanceof List<?> al && !al.isEmpty()) {
                        b.append("，画面包含环境实物：");
                        for (int i = 0; i < al.size(); i++) {
                            if (i > 0) b.append("、");
                            b.append(al.get(i));
                        }
                    }
                    detail = b.toString();
                }
                String prompt = "电影质感空镜场景图：" + detail + "。无人物，氛围与光线明确，写实风格，短剧场景概念图";
                Path out = sceneLib.resolve("场景_" + sanitize(scene) + ".png");
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("type", "scene");
                row.put("name", scene);
                row.put("file", out.toString());
                row.put("prompt", prompt);
                // 已有场景图（导入/上轮已出）：跳过生成直接复用
                if (Files.isRegularFile(out) && Files.size(out) > 0) {
                    row.put("ok", true);
                    row.put("source", "import");
                    sceneRows.add(row);
                    continue;
                }
                genImage(tpl, prompt, seed += 6271, "nd_" + id + "_scene_" + sanitize(scene), out);
                row.put("ok", Files.size(out) > 0);
                row.put("seed", seed);
                row.put("source", "ai");
                sceneRows.add(row);
            }

            // ── ④b 逐镜出关键帧（关键帧纳入自动范围，2026-10-13 用户拍板）────────────
            //   只导分镜时由系统自动出每镜首帧参考图（root/关键帧/{shot_id}.png）；已有（导入/上轮）跳过复用。
            //   提示词优先 shot.image_prompt（英文），否则用 shot.visual（中文）套统一风格前缀。
            Path kfDir = root.resolve("关键帧");
            Files.createDirectories(kfDir);
            List<Map<String, Object>> kfRows = new ArrayList<>();
            for (Object o : shots) {
                Map<String, Object> shot = (Map<String, Object>) o;
                String shotId = String.valueOf(shot.get("shot_id"));
                Path kf = kfDir.resolve(shotId + ".png");
                Map<String, Object> krow = new LinkedHashMap<>();
                krow.put("type", "keyframe");
                krow.put("name", shotId);
                krow.put("file", kf.toString());
                String kfPrompt = String.valueOf(shot.getOrDefault("image_prompt", "")).trim();
                if (kfPrompt.isEmpty()) {
                    String visual = String.valueOf(shot.getOrDefault("visual", "")).trim();
                    kfPrompt = "电影质感分镜关键帧，赛璐璐动画风（清晰轮廓线、平整色块、硬边阴影），竖屏 9:16：" + visual;
                }
                krow.put("prompt", kfPrompt);
                if (Files.isRegularFile(kf) && Files.size(kf) > 0) {
                    krow.put("ok", true);
                    krow.put("source", "import");
                    kfRows.add(krow);
                    continue;
                }
                genImage(tpl, kfPrompt, seed += 3571, "nd_" + id + "_kf_" + sanitize(shotId), kf);
                krow.put("ok", Files.size(kf) > 0);
                krow.put("seed", seed);
                krow.put("source", "ai");
                kfRows.add(krow);
            }

            // ── ⑤ 参考图拷进 ComfyUI input（gen 阶段 REF_IMAGE 用；refDir 已在③创建）────
            //   2026-10-12：优先用导入的镜关键帧（root/关键帧/{shot_id}.png）作该镜首参考图——
            //   H3NativePlugin 的 refMap(shot_id) 本就是最高优先级，正好承接"先检视图再出视频"的链路。
            String refDirName = "ND" + id + "_refs";
            Map<String, String> refMap = new LinkedHashMap<>();
            for (Object o : shots) {
                Map<String, Object> shot = (Map<String, Object>) o;
                String shotId = String.valueOf(shot.get("shot_id"));
                Path kf = kfDir.resolve(shotId + ".png");
                if (Files.isRegularFile(kf) && Files.size(kf) > 0) {
                    Files.copy(kf, refDir.resolve("kf_" + shotId + ".png"),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    refMap.put(shotId, refDirName + "/kf_" + shotId + ".png");
                    continue;
                }
                List<Object> cs = shot.get("characters") instanceof List<?> l && !l.isEmpty()
                        ? new ArrayList<Object>(l) : List.of(chars.keySet().iterator().next());
                String firstChar = String.valueOf(cs.get(0));
                Path card = cards.resolve(firstChar + ".png");
                if (Files.isRegularFile(card)) {
                    Files.copy(card, refDir.resolve(firstChar + ".png"),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    refMap.put(shotId, refDirName + "/" + firstChar + ".png");
                }
            }

            // ── ⑤b 角色卡全量 + 场景图拷进 refDir（供引擎多参考图 charRefMap/sceneRefMap）──
            //   2026-10-11 补：此前 refMap 只逐镜拷第一角色卡、场景图从不拷 ⇒ 场景/第二角色无参考图可挂。
            Map<String, String> charRefMap = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : chars.entrySet()) {
                String name = e.getKey();
                Path card = cards.resolve(name + ".png");
                if (Files.isRegularFile(card)) {
                    Files.copy(card, refDir.resolve(name + ".png"),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    charRefMap.put(name, refDirName + "/" + name + ".png");
                }
            }
            Map<String, String> sceneRefMap = new LinkedHashMap<>();
            for (Object s : scenes) {
                String scene = String.valueOf(s);
                Path sp = sceneLib.resolve("场景_" + sanitize(scene) + ".png");
                if (Files.isRegularFile(sp)) {
                    Files.copy(sp, refDir.resolve("scene_" + sanitize(scene) + ".png"),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    sceneRefMap.put(scene, refDirName + "/scene_" + sanitize(scene) + ".png");
                }
            }

            // ── ⑥ 验收清单落库 ────────────────────────────────────────
            Map<String, Object> asset = new LinkedHashMap<>();
            asset.put("cards", cardRows);
            asset.put("scenes", sceneRows);
            asset.put("keyframes", kfRows);
            asset.put("refMap", refMap);
            asset.put("charRefMap", charRefMap);
            asset.put("sceneRefMap", sceneRefMap);
            asset.put("overall", cardRows.stream().allMatch(r -> Boolean.TRUE.equals(r.get("ok")))
                    && sceneRows.stream().allMatch(r -> Boolean.TRUE.equals(r.get("ok")))
                    && kfRows.stream().allMatch(r -> Boolean.TRUE.equals(r.get("ok"))) ? "PASS" : "FAIL");
            p.setAssetJson(Json.write(asset));
            p.setStatus(NovelDirectProject.Status.ASSETS_DONE);
            repo.save(p);
            notifyStatus(p, "ASSETS_DONE", "角色定妆图与场景图已出齐，可前往验收清单二次确认");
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
        return produce(id, null);
    }

    /**
     * 出片。trialShots 非空 = 试跑模式：只出这些镜（注入 gen.only），走同一条 doctor→run→验收链，
     * 状态机与全量出片完全一致；正式全量时 doProduce 会重新代填 profile，试跑注入自然失效。
     */
    public Map<String, Object> produce(Long id, List<Integer> trialShots) {
        NovelDirectProject p = requireOwned(id);
        // ASSETS_DONE=首跑；DONE/FAILED=试跑后全量重跑/失败重跑（gen.skipExisting 复用已有镜，不重烧 GPU）
        if (p.getStatus() != NovelDirectProject.Status.ASSETS_DONE
                && p.getStatus() != NovelDirectProject.Status.PRODUCTION_DONE
                && p.getStatus() != NovelDirectProject.Status.PRODUCTION_FAILED) {
            throw new IllegalStateException("当前状态（" + p.getStatus() + "）不可出片，请先完成素材验收");
        }
        final List<Integer> trial = trialShots == null || trialShots.isEmpty() ? null : trialShots;
        // ComfyUI 未跑时不阻塞 HTTP（冷启动 1~3 分钟会超前端 60s 超时）：
        // 转 COMFY_BOOTING 异步拉起，就绪后自动继续 produce 全流程。
        if (!comfyAlive()) {
            p.setStatus(NovelDirectProject.Status.COMFY_BOOTING);
            repo.save(p);
            prodlineWorkers.submit(() -> {
                if (cancelRequested.remove(id)) return;   // 排队期间被取消（cancel 已回退状态）
                try {
                    ensureComfy();
                    if (cancelRequested.remove(id)) return;   // 冷启动期间被取消 → 不再继续出片
                    doProduce(id, trial);
                } catch (Exception e) {
                    log.error("[novel-direct] 出片启动失败 id={}", id, e);
                    if (cancelRequested.remove(id)) return;   // 取消触发的异常，不回写
                    NovelDirectProject q = repo.findById(id).orElse(null);
                    if (q != null) {
                        q.setStatus(NovelDirectProject.Status.ASSETS_DONE);
                        q.setErrorMsg("成片模块启动失败：" + truncate(String.valueOf(e.getMessage()), 900));
                        repo.save(q);
                    }
                }
            });
            return Map.of("id", id, "status", "COMFY_BOOTING");
        }
        return doProduce(id, trial);
    }

    /** ComfyUI 探活（秒级）。 */
    private boolean comfyAlive() {
        try {
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(
                    java.net.URI.create(comfyUrl + "/system_stats")).timeout(java.time.Duration.ofSeconds(3)).GET().build();
            return java.net.http.HttpClient.newHttpClient().send(req, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private Map<String, Object> doProduce(Long id, List<Integer> trialShots) {
        NovelDirectProject p = must(id);
        // 与 produce() 同口径：ASSETS_DONE/COMFY_BOOTING=首跑；DONE/FAILED=试跑后全量重跑/失败重跑
        //（2026-10-12 实跑：试跑把状态推到 DONE 后，这里只认 ASSETS_DONE ⇒ 全量出片被 409 挡死）
        if (p.getStatus() != NovelDirectProject.Status.ASSETS_DONE
                && p.getStatus() != NovelDirectProject.Status.COMFY_BOOTING
                && p.getStatus() != NovelDirectProject.Status.PRODUCTION_DONE
                && p.getStatus() != NovelDirectProject.Status.PRODUCTION_FAILED) {
            throw new IllegalStateException("当前状态（" + p.getStatus() + "）不可出片，请先完成素材验收");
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
            // ★ voice 配音路线（系统级修复，2026-10-13）：对白不再依赖 H3 音画同生自带语音
            // （中文口播不稳、官方已知限制），改走 GPT-SoVITS TTS 精确配音。台词表/镜窗表由
            // storyboard 推导（多角色镜按「角色名。」前缀解析说话人）；音色表 voice_map.json
            // 是项目侧内容包（定角产物），voice 阶段缺即 fail-closed。voice 为 extendAllow
            // 可选扩展——项目 flow.mount 挂 voice_synth/voice_mix 才走 TTS，不挂保持 H3 原生行为。
            paths.put("dialogue", writeDialogue(pd, p.getStoryboardJson(), slug).toString().replace('\\', '/'));
            paths.put("voiceShots", writeVoiceShots(pd, p.getStoryboardJson(), slug).toString().replace('\\', '/'));
            paths.put("voiceMap", pd.resolve("voice_map.json").toString().replace('\\', '/'));
            paths.put("gsvUrl", "http://127.0.0.1:9880");
            paths.put("voicePluginsDir", "D:/project/code/prodline-capability/plugins/audio-voice");
            paths.put("voiceOutDir", pd.resolve("_voice").toString().replace('\\', '/'));
            paths.put("voiceTimeline", delivery.resolve(slug + "_voice_timeline.json").toString().replace('\\', '/'));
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
            // 人工验收门（gates.approval）：run 会在这里停下等用户在文件里勾完项。
            // doctor fail-closed 要求该文件必须存在，否则 confirm 直接 409（2026-10-10 实踩：重建后漏预建）
            Path reviewFile = delivery.resolve("人工验收.md");
            if (Files.notExists(reviewFile)) {
                Files.writeString(reviewFile, """
                        {
                          "state": "PENDING",
                          "reviewer": "",
                          "subjectSha256": "",
                          "subject": "（成片出来后由系统/用户填 expectedFinal 路径）",
                          "reviewedAt": "",
                          "notes": "人工验收单（JSON）。run 跑到 review 门禁时会停下等这份单：①看完成片后把 state 改为 APPROVED；②reviewer 填你的名字；③把 subjectSha256 换成成片的 SHA-256（certutil -hashfile <成片> SHA256）；④checklist 五项逐项确认后改为 true。成片一旦重新生成，旧验收单自动作废。",
                          "checklist": {
                            "剧情与分镜一致": false,
                            "无穿帮伪字": false,
                            "节奏达标": false,
                            "台词与口型对齐": false,
                            "合规通过": false
                          }
                        }
                        """, StandardCharsets.UTF_8);
            }
            paths.put("reviewFile", reviewFile.toString().replace('\\', '/'));
            paths.put("clipPrefix", slug + "_s");
            Map<String, Object> flow = (Map<String, Object>) profile.get("flow");
            Map<String, Object> gen = (Map<String, Object>) flow.get("args");
            Map<String, Object> genArgs = new LinkedHashMap<>();
            genArgs.put("prefix", prefix);
            genArgs.put("seedBase", String.valueOf(System.currentTimeMillis() % 100000000L));
            genArgs.put("refMap", ((Map<String, Object>) asset.get("refMap")));
            genArgs.put("injectLines", true);
            // ★ 多参考图（2026-10-11 补）：场景图锁场景 + 第二角色卡锁多角色同框。
            //   此前只传 refMap（第一角色卡）⇒ 场景/第二角色全靠文字、会飘。
            //   引擎按本轮实际挂几张自动选 1/2/3 参考模板（fail-closed：缺模板即 FAIL）。
            if (asset.get("charRefMap") instanceof Map<?, ?> cm) genArgs.put("charRefMap", cm);
            if (asset.get("sceneRefMap") instanceof Map<?, ?> sm) genArgs.put("sceneRefMap", sm);
            genArgs.put("propTemplatePath", copyTemplate(pd, "h3native_template_2ref.json")
                    .toString().replace('\\', '/'));
            genArgs.put("propTemplatePath3", copyTemplate(pd, "h3native_template_3ref.json")
                    .toString().replace('\\', '/'));
            // 试跑模式（2026-10-12）：only=只出指定镜；skipExisting=true ⇒ 重试跑同镜不重烧 GPU
            //（要换 seed 重出走 regenShots，它显式 skipExisting=false）。
            // 全量/试跑都开断电续传（H3NativePlugin 的设计意图）：出片中断重跑只补缺镜。
            genArgs.put("skipExisting", true);
            genArgs.put("skipMinBytes", 200000L);   // 产物 <200KB 视为坏片不算"已存在"
            if (trialShots != null && !trialShots.isEmpty()) {
                genArgs.put("only", new ArrayList<Integer>(trialShots));
            }
            gen.put("gen", genArgs);
            paths.put("qcJson", delivery.resolve("qc.json").toString().replace('\\', '/'));
            paths.put("mixedAudio", delivery.resolve(slug + "_mixed.m4a").toString().replace('\\', '/'));
            paths.put("assembledRaw", delivery.resolve(slug + "_assembled_raw.mp4").toString().replace('\\', '/'));
            paths.put("assembledSr", delivery.resolve(slug + "_assembled_sr.mp4").toString().replace('\\', '/'));
            paths.put("expectedFinal", delivery.resolve(slug + "_交付版_1080.mp4").toString().replace('\\', '/'));
            paths.put("subtitleSrt", delivery.resolve(slug + "_subtitle.srt").toString().replace('\\', '/'));
            paths.put("expectedFinalSubtitled", delivery.resolve(slug + "_交付版_1080_字幕版.mp4").toString().replace('\\', '/'));
            // run 产物清单：doctor 对这些报 PENDING 不计入不健康（开跑前不存在是预期）
            paths.put("_outputs", List.of("clipsDir", "qcJson", "mixedAudio", "assembledRaw", "assembledSr",
                    "expectedFinal", "voiceTimeline", "subtitleSrt",
                    "expectedFinalSubtitled"));
            // 全量出片是小时级长任务（39 镜 ≈ 16h）：引擎默认 await 超时 14400s 兜不住，
            // 跑到中途被 close() interrupt → 镜 N 抛 InterruptedException → run FAILED（2026-10-13 实踩）。
            // timeoutSec 只是"卡死兜底"（单镜超时另有 H3NativePlugin.RunOpts.timeout 把关），设 24h 留足余量。
            profile.put("timeoutSec", 86400L);

            Path profilePath = pd.resolve("prodline-noveldirect.json");
            Files.writeString(profilePath, Json.write(profile), StandardCharsets.UTF_8);
            p.setProfilePath(profilePath.toString());

            // ── doctor 体检过了才准跑（fail-closed）───────────────────
            int doctor = runCmd(20, "doctor", "--profile", profilePath.toString());
            if (doctor != 0) {
                throw new IllegalStateException("prodline doctor 未过（exit=" + doctor + "），请看服务端日志/验收清单");
            }

            // doctor 期间用户点了取消 → 不启动 run、不覆盖状态（cancel 已回退 ASSETS_DONE）
            if (cancelRequested.remove(id)) {
                return Map.of("id", id, "status", "CANCELLED");
            }

            // ── run 后台启动（分钟~小时级，前端轮询台账）──────────────
            String runTag = "nd-" + id;
            // 试跑模式：--until gen 只跑到出镜为止——下游 g1/assemble 按"全量"对账，
            // 对部分产物必 FAIL（2026-10-12 实跑：3 镜 gen 全 PASS 却被 g1 判整 run FAILED）。
            final boolean isTrial = trialShots != null && !trialShots.isEmpty();
            // ★ run 退出码必须接住回写状态：此前 PRODUCTION_DONE/PRODUCTION_FAILED 从未被赋值，
            //   出片永远停在 PRODUCTION_RUNNING，前端看不到"成片完成/失败"，也就没法从出片节点重出。
            prodlineWorkers.submit(() -> {
                if (cancelRequested.remove(id)) return;   // 排队期间被取消（cancel 已回退状态）
                int code = -1;
                Process proc = null;
                try {
                    proc = isTrial
                            ? startRunProcess("run", "--profile", profilePath.toString(), "--until", "gen")
                            : startRunProcess("run", "--profile", profilePath.toString());
                    runningProcs.put(id, proc);
                    if (cancelRequested.remove(id)) {      // 启动瞬间被取消 → 杀掉刚起的进程
                        killTree(proc);
                        runningProcs.remove(id);
                        return;
                    }
                    code = proc.waitFor();
                } catch (Exception e) {
                    log.error("[novel-direct] 出片 run 异常 id={}", id, e);
                    code = -1;
                } finally {
                    if (proc != null) runningProcs.remove(id);
                }
                if (cancelRequested.remove(id)) return;    // 运行中被取消（kill 已发生，cancel 已回退状态）
                NovelDirectProject q = repo.findById(id).orElse(null);
                if (q != null) {
                    q.setStatus(code == 0
                            ? NovelDirectProject.Status.PRODUCTION_DONE
                            : NovelDirectProject.Status.PRODUCTION_FAILED);
                    // ★ 成功必须清掉上一轮失败的 errorMsg，否则旧失败文案挂在 DONE 状态上误导
                    q.setErrorMsg(code == 0 ? null
                            : "成片生产失败（prodline run exit=" + code + "），可在出片节点重新执行");
                    repo.save(q);
                    notifyStatus(q, q.getStatus().name(),
                            code == 0 ? (isTrial ? "试跑完成（只出了指定镜，可看片定质量；全量出片请再点出片）"
                                                 : "成片已产出，可前往查看或导出")
                                    : "成片生产失败（exit=" + code + "），可在出片节点重新执行");
                }
            });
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

    /** ComfyUI 探活；未跑则先停写作用的 llama-server 腾显存（两者 GPU 互斥），再按内存三件套启动。 */
    private void ensureComfy() throws Exception {
        try {
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(
                    java.net.URI.create(comfyUrl + "/system_stats")).timeout(java.time.Duration.ofSeconds(3)).GET().build();
            java.net.http.HttpClient.newHttpClient().send(req, java.net.http.HttpResponse.BodyHandlers.discarding());
            return;
        } catch (Exception ignore) {
            // 未跑 → 拉起
        }
        shutdownLocalLlm();   // 写作与出图/出片 GPU 互斥：先放写作显存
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
        genImage(tpl, null, prompt, seed, prefix, out);
    }

    /**
     * 通用出图：refImg 非空时走 Edit 工作流（模板需含 $REFIMG 占位，值为 ComfyUI input 相对路径），
     * 否则走文生图。其余流程（POST /prompt → 轮询 → 拷图）两者共用。
     */
    private void genImage(String tpl, String refImg, String prompt, long seed, String prefix, Path out) throws Exception {
        String wf = tpl.replace("$PROMPT", jsonEscape(prompt));
        if (refImg != null) wf = wf.replace("$REFIMG", jsonEscape(refImg));
        wf = wf.replace("$NEG", "")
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
            } else {
                // 不在 history 也不在 queue → 任务被中断/清除（服务重启、队列清理等），立即失败不再空转
                Map<String, Object> q = Json.readObject(client.send(java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create(comfyUrl + "/queue")).GET().build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString()).body());
                boolean inQueue = false;
                for (String key : List.of("queue_running", "queue_pending")) {
                    if (q != null && q.get(key) instanceof List<?> arr) {
                        for (Object o : arr) {
                            if (o instanceof List<?> item && item.size() > 1 && pid.equals(String.valueOf(item.get(1)))) {
                                inQueue = true;
                                break;
                            }
                        }
                    }
                }
                if (!inQueue) throw new IllegalStateException("ComfyUI 任务被中断或清除（prompt_id=" + pid + "），请重试生成");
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

    /** 台词表（voice.synth/synth_rigid 的 lines 输入）：[{who,text,shot}]，按镜序+句序全收。 */
    private Path writeDialogue(Path pd, String storyboardJson, String slug) throws Exception {
        Map<String, Object> sb = Json.readObject(storyboardJson);
        List<Object> out = new ArrayList<>();
        for (Object o : (List<Object>) sb.get("shots")) {
            Map<String, Object> shot = (Map<String, Object>) o;
            Number id = (Number) shot.get("id");
            List<String> chars = strList(shot.get("characters"));
            List<String> lines = strList(shot.get("lines"));
            List<String> linesEn = strList(shot.get("lines_en"));
            for (int li = 0; li < lines.size(); li++) {
                String raw = lines.get(li);
                if (raw == null || raw.isBlank()) continue;
                String who = resolveSpeaker(chars, raw);
                String text = stripSpeakerPrefix(raw, chars);
                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("who", who);
                rec.put("text", text);
                rec.put("shot", id.intValue());
                String textEn = li < linesEn.size() ? linesEn.get(li) : "";
                if (textEn != null && !textEn.isBlank()) rec.put("textEn", textEn.trim());
                out.add(rec);
            }
        }
        Path f = pd.resolve("dialogue-" + slug + ".json");
        Files.writeString(f, Json.write(out), StandardCharsets.UTF_8);
        return f;
    }

    /** 镜窗表（synth_rigid 的 shots 输入）：[{shot_id,start,end}]，按 storyboard.frames/24 累加（24fps H3 原生）。 */
    private Path writeVoiceShots(Path pd, String storyboardJson, String slug) throws Exception {
        Map<String, Object> sb = Json.readObject(storyboardJson);
        List<Object> out = new ArrayList<>();
        double cursor = 0.0;
        for (Object o : (List<Object>) sb.get("shots")) {
            Map<String, Object> shot = (Map<String, Object>) o;
            Number id = (Number) shot.get("id");
            double frames = ((Number) shot.getOrDefault("frames", 72)).doubleValue();
            double dur = frames / 24.0;
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("shot_id", id.intValue());
            rec.put("start", Math.round(cursor * 1000.0) / 1000.0);
            rec.put("end", Math.round((cursor + dur) * 1000.0) / 1000.0);
            out.add(rec);
            cursor += dur;
        }
        Path f = pd.resolve("voice-shots-" + slug + ".json");
        Files.writeString(f, Json.write(out), StandardCharsets.UTF_8);
        return f;
    }

    /** 说话人解析：旁白镜(characters 空)→"旁白"；单角色镜→该角色；多角色镜→按台词「角色名。/,/:」前缀匹配。 */
    private String resolveSpeaker(List<String> chars, String line) {
        if (chars == null || chars.isEmpty()) return "旁白";
        if (chars.size() == 1) return chars.get(0);
        for (String c : chars) {
            if (line.startsWith(c + "。") || line.startsWith(c + "，")
                    || line.startsWith(c + ",") || line.startsWith(c + ":")
                    || line.startsWith(c + "：")) return c;
        }
        return chars.get(0);  // 解析不出则归首个角色（保留原文本，不丢字）
    }

    /** 去掉多角色镜台词开头的「角色名。/,/:」前缀；单角色/旁白镜无前缀，原样返回。 */
    private String stripSpeakerPrefix(String line, List<String> chars) {
        if (chars == null || chars.size() <= 1) return line;
        for (String c : chars) {
            for (String sep : new String[]{"。", "，", ",", ":", "："}) {
                String p = c + sep;
                if (line.startsWith(p)) return line.substring(p.length()).trim();
            }
        }
        return line;
    }

    @SuppressWarnings("unchecked")
    private List<String> strList(Object o) {
        if (!(o instanceof List<?> l)) return List.of();
        List<String> r = new ArrayList<>();
        for (Object x : l) if (x != null) r.add(String.valueOf(x));
        return r;
    }

    /** 同步跑 prodline CLI（doctor 用）；cmd 已含子命令与参数。 */
    private int runCmd(int modeUnused, String... args) throws Exception {
        return startRunProcess(args).waitFor();
    }

    /** 启动 prodline run 子进程并返回句柄（不 waitFor），供取消时 kill 整棵树。 */
    private Process startRunProcess(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("java", "-Dfile.encoding=UTF-8",
                "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-cp", prodlineHome + "/target/prodline-engine-1.0.0.jar",
                "prodline.Main"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Path log = Files.createTempFile("novel-direct-prodline", ".log");
        pb.redirectOutput(log.toFile());
        pb.redirectErrorStream(true);
        return pb.start();
    }

    /** 杀掉出片子进程整棵树（taskkill /T /F，兜底 ProcessHandle）。不动 ComfyUI/千问等服务进程（独立于 run 树）。 */
    private void killTree(Process proc) {
        if (proc == null || !proc.isAlive()) return;
        long pid = proc.pid();
        try {
            Process k = new ProcessBuilder("taskkill", "/F", "/T", "/PID", String.valueOf(pid))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectErrorStream(true)
                    .start();
            k.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("[novel-direct] taskkill 失败，回退 ProcessHandle 杀进程树 pid={}", pid, e);
        }
        if (proc.isAlive()) {
            proc.descendants().forEach(java.lang.ProcessHandle::destroyForcibly);
            proc.destroyForcibly();
        }
    }

    /** 调 Python 脚本（stdout/stderr 合并重定向到临时文件，防无人读管道卡死），返回退出码。 */
    private int runPython(List<String> cmd, long timeoutSec) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Path log = Files.createTempFile("novel-direct-py", ".log");
        pb.redirectOutput(log.toFile());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        if (!proc.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)) {
            proc.destroyForcibly();
            throw new IllegalStateException("Python 子进程超时（" + timeoutSec + "s）：" + String.join(" ", cmd));
        }
        return proc.exitValue();
    }

    /** 素材图片预览（白名单：只允许 projectsRoot 下的文件，防目录穿越）。 */
    public Path previewFile(String path) {
        Path f = Path.of(path).toAbsolutePath().normalize();
        // 双白名单：projectsRoot（项目产物）+ comfyOutput（单镜视频/音频/首帧）
        // 两个都是"项目自产文件"——ComfyUI output/novel_direct_{id}/ 是该项目的单镜产出
        Path projectsRootPath = Path.of(projectsRoot).toAbsolutePath().normalize();
        Path comfyOutputPath = Path.of(comfyOutput).toAbsolutePath().normalize();
        if (!f.startsWith(projectsRootPath) && !f.startsWith(comfyOutputPath)) {
            throw new IllegalArgumentException("越界路径，仅允许项目产物目录或 ComfyUI 输出目录");
        }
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
        NovelDirectProject p = requireOwned(id);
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
            boolean isKeyframe = false;
            for (String key : List.of("cards", "scenes", "keyframes")) {
                List<Object> rows = asset.get(key) instanceof List<?> l ? new ArrayList<Object>(l) : new ArrayList<>();
                for (Object o : rows) {
                    if (o instanceof Map<?, ?> m && target.toString().equals(String.valueOf(m.get("file")))) {
                        ((Map<String, Object>) m).put("source", "user-upload");
                        ((Map<String, Object>) m).put("originName", filename);
                        // 变体卡不属于 H3 参考图（refs 只放基准卡），替换后不刷 refDir
                        if ("cards".equals(key) && m.get("variant") == null) isCharCard = true;
                        if ("keyframes".equals(key)) isKeyframe = true;
                    }
                }
                asset.put(key, rows);
            }
            // 角色卡/关键帧被替换 → 同步刷 ComfyUI 参考图（角色卡=角色名.png，关键帧=kf_{shot_id}.png）
            if (isCharCard || isKeyframe) {
                Path refDir = Path.of(comfyInput, "ND" + id + "_refs");
                if (Files.isDirectory(refDir)) {
                    String refName = isKeyframe ? "kf_" + target.getFileName().toString() : target.getFileName().toString();
                    Files.copy(target, refDir.resolve(refName),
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

    /**
     * 对验收清单里的某张 AI 图不满意时，基于记录的提示词重新生成。
     * 用户可在前端修改 prompt 后调用，prompt 为空则使用 asset 里保存的提示词。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> regenerateAsset(Long id, String targetFile, String prompt) {
        NovelDirectProject p = requireOwned(id);
        if (p.getStatus() != NovelDirectProject.Status.ASSETS_DONE) {
            throw new IllegalStateException("当前状态（" + p.getStatus() + "）不允许重生成素材，仅素材验收阶段可操作");
        }
        Path root = Path.of(projectsRoot).toAbsolutePath().normalize();
        Path target = Path.of(targetFile).toAbsolutePath().normalize();
        if (!target.startsWith(root)) throw new IllegalArgumentException("越界路径，仅允许项目产物目录内的素材");
        if (!Files.isRegularFile(target)) throw new IllegalArgumentException("只允许覆盖验收清单里已有的素材文件");

        try {
            ensureComfy();
            String tpl = Files.readString(Path.of(projectsRoot, "_templates", "qwen_t2i_workflow.json"),
                    StandardCharsets.UTF_8);
            String editTpl = null;
            try {
                editTpl = Files.readString(Path.of(projectsRoot, "_templates",
                        "qwen_image_edit_2511_workflow.json"), StandardCharsets.UTF_8);
            } catch (Exception e) {
                log.warn("[novel-direct] Edit-2511 模板缺失，变体重生成将失败：{}", e.getMessage());
            }

            Map<String, Object> asset = Json.readObject(p.getAssetJson());
            boolean isCharCard = false;
            boolean isKeyframe = false;
            boolean found = false;
            long seed = System.currentTimeMillis() % 100000000L;
            for (String key : List.of("cards", "scenes", "keyframes")) {
                List<Object> rows = asset.get(key) instanceof List<?> l ? new ArrayList<Object>(l) : new ArrayList<>();
                for (Object o : rows) {
                    if (!(o instanceof Map<?, ?>)) continue;
                    Map<String, Object> m = (Map<String, Object>) o;
                    if (!target.toString().equals(String.valueOf(m.get("file")))) continue;
                    found = true;
                    String effectivePrompt = (prompt != null && !prompt.isBlank()) ? prompt.trim()
                            : String.valueOf(m.getOrDefault("prompt", ""));
                    if (effectivePrompt.isBlank()) {
                        throw new IllegalArgumentException("该素材没有记录提示词，且未提供新提示词");
                    }
                    m.put("prompt", effectivePrompt);
                    m.put("seed", seed);
                    m.put("source", m.get("variant") != null ? "ai-edit-regenerated" : "ai-regenerated");
                    m.put("regeneratedAt", LocalDateTime.now().toString());
                    if (m.get("variant") != null) {
                        // 变体行：以基准卡（refFile）为参考走 Edit-2511，保持同脸
                        if (editTpl == null) throw new IllegalStateException("Edit-2511 模板缺失，无法重生成变体");
                        Path refFile = Path.of(String.valueOf(m.get("refFile")));
                        if (!Files.isRegularFile(refFile)) {
                            throw new IllegalStateException("变体的基准卡不存在：" + refFile);
                        }
                        String refImg = "ND" + id + "_refs/" + refFile.getFileName();
                        Files.createDirectories(Path.of(comfyInput, "ND" + id + "_refs"));
                        Files.copy(refFile, Path.of(comfyInput, refImg),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        genImage(editTpl, refImg, effectivePrompt, seed,
                                "nd_" + id + "_char_" + sanitize(String.valueOf(m.get("name")))
                                        + "_" + sanitize(String.valueOf(m.get("variant"))), target);
                    } else {
                        genImage(tpl, effectivePrompt, seed, "nd_" + id + "_" + key.replace("s", "") + "_" + sanitize(String.valueOf(m.get("name"))), target);
                    }
                    m.put("ok", Files.size(target) > 0);
                    if ("cards".equals(key) && m.get("variant") == null) isCharCard = true;
                    if ("keyframes".equals(key)) isKeyframe = true;
                }
                asset.put(key, rows);
            }
            if (!found) throw new IllegalArgumentException("目标素材不在当前任务的验收清单里");

            boolean allOk = true;
            for (String key : List.of("cards", "scenes", "keyframes")) {
                List<Object> rows = asset.get(key) instanceof List<?> l ? new ArrayList<Object>(l) : new ArrayList<>();
                for (Object o : rows) {
                    if (o instanceof Map<?, ?> m && !Boolean.TRUE.equals(m.get("ok"))) allOk = false;
                }
            }
            asset.put("overall", allOk ? "PASS" : "FAIL");
            asset.put("lastRegenerate", LocalDateTime.now() + " " + target.getFileName());
            p.setAssetJson(Json.write(asset));
            repo.save(p);

            // 角色卡/关键帧被重生成 → 同步刷 ComfyUI 参考图（角色卡=角色名.png，关键帧=kf_{shot_id}.png）
            if (isCharCard || isKeyframe) {
                Path refDir = Path.of(comfyInput, "ND" + id + "_refs");
                if (Files.isDirectory(refDir)) {
                    String refName = isKeyframe ? "kf_" + target.getFileName().toString() : target.getFileName().toString();
                    Files.copy(target, refDir.resolve(refName),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            log.info("[novel-direct] 素材重生成 id={} target={}", id, target);
            return detail(id);
        } catch (IllegalStateException | IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("素材重生成失败：" + e.getMessage(), e);
        }
    }


    private final java.util.Set<Long> freedAfterProduction = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** detail 时若出片已完结（无论成败），顺手让 ComfyUI 卸模型还显存（只做一次，失败静默）。 */
    private void maybeFreeAfterProduction(NovelDirectProject p) {
        if (p == null || p.getId() == null) return;
        if ((p.getStatus() == NovelDirectProject.Status.PRODUCTION_DONE
                || p.getStatus() == NovelDirectProject.Status.PRODUCTION_FAILED)
                && freedAfterProduction.add(p.getId())) {
            freeComfyModels();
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

    // ════════════════════════════ 产出资产明细（过程数据透明） ════════════════════════════

    /**
     * 某项目的全部产出资产，按环节分组返回（前端"产出资产明细"面板用）。
     *
     * <p>2026-10-11 改造为落库模式：
     * <ol>
     *   <li>默认从 {@code novel_direct_artifact} 表里查（快、带完整元数据）；</li>
     *   <li>表里没数据（新项目首次打开）→ 自动扫盘一次落库；</li>
     *   <li>"刷新"按钮调 {@link #scanArtifacts} 重新扫盘 + upsert（补新文件、更新 size/mtime）。</li>
     * </ol>
     */
    public Map<String, Object> artifacts(Long id) {
        NovelDirectProject p = requireOwned(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", p.getId());
        out.put("title", p.getTitle());
        out.put("status", p.getStatus().name());
        out.put("projectDir", p.getProjectDir());

        // 表里没数据 → 自动扫盘落库一次（首次打开 / 历史项目补录）
        List<com.drama.server.model.entity.NovelDirectArtifact> records =
                artifactRepo.findByProjectIdOrderByStageAscShotIdAscFileNameAsc(id);
        if (records.isEmpty()) {
            records = scanAndPersistArtifacts(id);
        }

        // 按 stage 分组
        Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
        for (String stage : STAGE_ORDER) {
            groups.put(stage, new ArrayList<>());
        }
        for (com.drama.server.model.entity.NovelDirectArtifact a : records) {
            String stage = a.getStage();
            groups.computeIfAbsent(stage, k -> new ArrayList<>()).add(artifactToView(a));
        }

        // 总数与总大小
        int totalCount = 0;
        long totalSize = 0;
        for (List<Map<String, Object>> items : groups.values()) {
            totalCount += items.size();
            for (Map<String, Object> m : items) {
                if (m.get("size") instanceof Long sz) totalSize += sz;
            }
        }

        // 给每个 group 包上 label
        Map<String, Object> labeled = new LinkedHashMap<>();
        for (String stage : STAGE_ORDER) {
            labeled.put(stage, Map.of("label", STAGE_LABELS.getOrDefault(stage, stage),
                    "items", groups.getOrDefault(stage, List.of())));
        }

        out.put("groups", labeled);
        out.put("totalCount", totalCount);
        out.put("totalSize", totalSize);
        return out;
    }

    /** 扫盘 + upsert 落库（"刷新"按钮 / 首次打开自动触发）。返回落库后的全部记录。 */
    public List<com.drama.server.model.entity.NovelDirectArtifact> scanAndPersistArtifacts(Long id) {
        NovelDirectProject p = requireOwned(id);
        String dir = p.getProjectDir();
        List<com.drama.server.model.entity.NovelDirectArtifact> saved = new ArrayList<>();
        if (dir == null || dir.isBlank()) return saved;

        Path projectDir = Path.of(dir);
        Path projectRoot = projectDir.getParent() != null ? projectDir.getParent().getParent().getParent() : null;

        // projectDir 根目录：按前缀分桶
        Map<String, List<Map<String, Object>>> byPrefix = scanDirByPrefix(projectDir);
        upsertArtifacts(id, "storyboard", byPrefix.get("storyboard"));
        upsertArtifacts(id, "events", byPrefix.get("events"));
        upsertArtifacts(id, "edl", byPrefix.get("edl"));
        upsertArtifacts(id, "config", byPrefix.get("config"));

        // 子目录与外部目录
        upsertArtifacts(id, "chars", scanDir(dir + "/charCards"));
        upsertArtifacts(id, "delivery", scanDir(dir + "/_delivery"));
        upsertArtifacts(id, "accept", scanDir(dir + "/_accept_tmp"));
        upsertArtifacts(id, "qc", scanSingleFile(dir + "/_shotlang_warn.json"));
        upsertArtifacts(id, "shots", scanDir(comfyOutput + "/novel_direct_" + id));
        if (projectRoot != null) {
            upsertArtifacts(id, "scenes", scanDir(projectRoot.resolve("场景库").toString()));
            upsertArtifacts(id, "keyframes", scanDir(projectRoot.resolve("关键帧").toString()));
        }

        return artifactRepo.findByProjectIdOrderByStageAscShotIdAscFileNameAsc(id);
    }

    /** 扫一个目录返回 fileInfo 列表（与 addGroup 同样的过滤逻辑，但不分组）。 */
    private List<Map<String, Object>> scanDir(String pathStr) {
        if (pathStr == null || pathStr.isBlank()) return List.of();
        Path path = Path.of(pathStr);
        List<Map<String, Object>> items = new ArrayList<>();
        if (java.nio.file.Files.isRegularFile(path)) {
            items.add(fileInfo(path, path.getParent()));
        } else if (java.nio.file.Files.isDirectory(path)) {
            try (var stream = java.nio.file.Files.walk(path, 1)) {
                stream.filter(java.nio.file.Files::isRegularFile)
                        .filter(p -> !p.getFileName().toString().contains(".bak"))
                        .filter(p -> !p.toString().endsWith(".tmp"))
                        .filter(p -> !p.getFileName().toString().startsWith("_"))
                        .forEach(p -> items.add(fileInfo(p, path)));
            } catch (Exception ignore) { }
        }
        return items;
    }

    /** 扫单个文件（如 _shotlang_warn.json）。 */
    private List<Map<String, Object>> scanSingleFile(String pathStr) {
        if (pathStr == null || pathStr.isBlank()) return List.of();
        Path path = Path.of(pathStr);
        if (!java.nio.file.Files.isRegularFile(path)) return List.of();
        return List.of(fileInfo(path, path.getParent()));
    }

    /** 把扫盘结果 upsert 到表：同 projectId+filePath → 更新 size/mtime/kind/shotId；新文件 → 插入。 */
    @Transactional
    protected void upsertArtifacts(Long projectId, String stage, List<Map<String, Object>> items) {
        if (items == null) return;
        for (Map<String, Object> m : items) {
            String filePath = String.valueOf(m.get("path"));
            String fileName = String.valueOf(m.get("name"));
            long size = m.get("size") instanceof Long sz ? sz : 0L;
            String kind = String.valueOf(m.get("kind"));
            String shotId = m.get("shot") != null ? String.valueOf(m.get("shot")) : null;
            // 解析 mtime（"yyyy-MM-dd HH:mm:ss" → Instant，按系统时区）
            java.time.Instant producedAt = null;
            String mtimeStr = m.get("mtime") != null ? String.valueOf(m.get("mtime")) : "";
            if (mtimeStr.length() >= 19) {
                try {
                    producedAt = java.time.LocalDateTime.parse(mtimeStr,
                            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                            .atZone(java.time.ZoneId.systemDefault()).toInstant();
                } catch (Exception ignore) { }
            }

            com.drama.server.model.entity.NovelDirectArtifact a =
                    artifactRepo.findByProjectIdAndFilePath(projectId, filePath)
                            .orElseGet(() -> {
                                com.drama.server.model.entity.NovelDirectArtifact n = new com.drama.server.model.entity.NovelDirectArtifact();
                                n.setProjectId(projectId);
                                n.setFilePath(filePath);
                                return n;
                            });
            a.setStage(stage);
            a.setFileName(fileName);
            a.setFileSize(size);
            a.setKind(kind);
            a.setShotId(shotId);
            if (producedAt != null) a.setProducedAt(producedAt);
            artifactRepo.save(a);
        }
    }

    /** entity → 前端 view（与 fileInfo 结构一致，但来自表）。 */
    private static Map<String, Object> artifactToView(com.drama.server.model.entity.NovelDirectArtifact a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", a.getFilePath());
        m.put("name", a.getFileName());
        m.put("size", a.getFileSize() != null ? a.getFileSize() : 0L);
        m.put("mtime", a.getProducedAt() != null
                ? a.getProducedAt().toString().replace("T", " ").substring(0, 19) : "");
        m.put("kind", a.getKind() != null ? a.getKind() : "other");
        if (a.getShotId() != null && !a.getShotId().isBlank()) m.put("shot", a.getShotId());
        m.put("stage", a.getStage());
        m.put("artifactId", a.getId());
        return m;
    }

    /** 环节顺序（前端展示用）。 */
    private static final java.util.List<String> STAGE_ORDER =
            java.util.List.of("storyboard", "events", "chars", "scenes", "shots",
                    "edl", "config", "delivery", "accept", "qc");
    private static final Map<String, String> STAGE_LABELS = Map.of(
            "storyboard", "分镜（含多版本）",
            "events", "事件图谱",
            "chars", "角色定妆图",
            "scenes", "场景图",
            "shots", "单镜视频/音频/首帧",
            "edl", "EDL/剪辑单",
            "config", "流程配置",
            "delivery", "交付产物（成片/字幕/验收单）",
            "accept", "口型验收",
            "qc", "分镜语言门禁"
    );

    /** 把一个目录（或单文件）下所有非 .bak/.tmp 文件加入 groups[name]。
     * 目录不存在 → 空 List（前端显示「暂无」）。 */
    @SuppressWarnings("unchecked")
    private void addGroup(Map<String, Object> groups, String name, String label, String pathStr) {
        if (pathStr == null || pathStr.isBlank()) {
            groups.put(name, Map.of("label", label, "items", List.of()));
            return;
        }
        Path path = Path.of(pathStr);
        List<Map<String, Object>> items = new ArrayList<>();
        if (java.nio.file.Files.isRegularFile(path)) {
            items.add(fileInfo(path, path.getParent()));
        } else if (java.nio.file.Files.isDirectory(path)) {
            try (var stream = java.nio.file.Files.walk(path, 1)) {
                stream.filter(java.nio.file.Files::isRegularFile)
                        .filter(p -> !p.getFileName().toString().contains(".bak"))
                        .filter(p -> !p.toString().endsWith(".tmp"))
                        .filter(p -> !p.getFileName().toString().startsWith("_"))
                        .forEach(p -> items.add(fileInfo(p, path)));
            } catch (Exception ignore) { }
        }
        sortItems(items);
        groups.put(name, Map.of("label", label, "items", items));
    }

    /** 直接把已分好的 items 放进 groups[name]（scanDirByPrefix 产出的）。 */
    private void addGroupItems(Map<String, Object> groups, String name, String label,
                               List<Map<String, Object>> items) {
        List<Map<String, Object>> sorted = items == null ? List.of() : new ArrayList<>(items);
        sortItems((List<Map<String, Object>>) (List<?>) sorted);
        groups.put(name, Map.of("label", label, "items", sorted));
    }

    /**
     * 单次扫描 projectDir 根目录，按**文件名前缀**把文件分到 4 个桶：
     * storyboard* / novel-events* / edl* / 其他（prodline*.json、h3native*.json → config）。
     * 这样同目录只扫一次，避免同一文件在 4 个组里重复出现。
     */
    private Map<String, List<Map<String, Object>>> scanDirByPrefix(Path dir) {
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        out.put("storyboard", new ArrayList<>());
        out.put("events", new ArrayList<>());
        out.put("edl", new ArrayList<>());
        out.put("config", new ArrayList<>());
        if (dir == null || !java.nio.file.Files.isDirectory(dir)) return out;
        try (var stream = java.nio.file.Files.walk(dir, 1)) {
            stream.filter(java.nio.file.Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().contains(".bak"))
                    .filter(p -> !p.toString().endsWith(".tmp"))
                    .filter(p -> !p.getFileName().toString().startsWith("_"))
                    .forEach(p -> {
                        String ln = p.getFileName().toString().toLowerCase();
                        if (ln.startsWith("storyboard")) out.get("storyboard").add(fileInfo(p, dir));
                        else if (ln.startsWith("novel-events")) out.get("events").add(fileInfo(p, dir));
                        else if (ln.startsWith("edl")) out.get("edl").add(fileInfo(p, dir));
                        else out.get("config").add(fileInfo(p, dir));
                    });
        } catch (Exception ignore) { }
        return out;
    }

    /** 统一排序：先按 shot id（sNN），再按文件名。 */
    @SuppressWarnings("unchecked")
    private void sortItems(List<Map<String, Object>> items) {
        items.sort((a, b) -> {
            String sa = shotId(String.valueOf(a.get("name")));
            String sb = shotId(String.valueOf(b.get("name")));
            if (!sa.equals(sb)) return sa.compareTo(sb);
            return String.valueOf(a.get("name")).compareToIgnoreCase(String.valueOf(b.get("name")));
        });
    }

    /** 给一个文件做一条条目：path（绝对，给预览端点用）、name、size、mtime、kind、shot。 */
    private static Map<String, Object> fileInfo(Path file, Object baseForRel) {
        Map<String, Object> m = new LinkedHashMap<>();
        String abs = file.toAbsolutePath().toString().replace('\\', '/');
        m.put("path", abs);
        m.put("name", file.getFileName().toString());
        Path base = (baseForRel instanceof Path p) ? p : file.getParent();
        String rel;
        try { rel = base.relativize(file).toString().replace('\\', '/'); }
        catch (Exception e) { rel = file.getFileName().toString(); }
        m.put("rel", rel);
        try { m.put("size", java.nio.file.Files.size(file)); }
        catch (Exception e) { m.put("size", 0L); }
        try {
            java.nio.file.attribute.FileTime t = java.nio.file.Files.getLastModifiedTime(file);
            m.put("mtime", t.toInstant().toString().replace("T", " ").substring(0, 19));
        } catch (Exception e) { m.put("mtime", ""); }
        m.put("kind", kindOf(file.getFileName().toString()));
        String shot = shotId(file.getFileName().toString());
        if (!shot.isEmpty()) m.put("shot", shot);
        return m;
    }

    /** 按扩展名分类预览方式。 */
    private static String kindOf(String filename) {
        String ln = filename.toLowerCase();
        if (ln.endsWith(".png") || ln.endsWith(".jpg") || ln.endsWith(".jpeg")) return "image";
        if (ln.endsWith(".mp4") || ln.endsWith(".mov") || ln.endsWith(".webm")) return "video";
        if (ln.endsWith(".mp3") || ln.endsWith(".wav") || ln.endsWith(".aac")) return "audio";
        if (ln.endsWith(".json")) return "json";
        if (ln.endsWith(".md")) return "markdown";
        if (ln.endsWith(".srt") || ln.endsWith(".vtt")) return "subtitle";
        if (ln.endsWith(".txt") || ln.endsWith(".log")) return "text";
        return "other";
    }

    /** 从文件名抽 shot id（s01/s02…），用于排序。 */
    private static String shotId(String name) {
        int i = name.toLowerCase().indexOf("_s");
        if (i < 0) return "zzz";
        StringBuilder sb = new StringBuilder();
        int j = i + 2;
        while (j < name.length() && Character.isDigit(name.charAt(j))) {
            sb.append(name.charAt(j));
            j++;
        }
        return sb.length() == 0 ? "zzz" : "s" + sb;
    }

    private NovelDirectProject must(Long id) {
        return repo.findById(id).orElseThrow(() -> new IllegalArgumentException("任务不存在: " + id));
    }

    /**
     * 归属校验：查存在 + 比归属（2026-10-11 越权修复）。
     *
     * <p>与 {@link com.drama.server.service.DramaService#requireOwned} 同型：列表按 owner 过滤、
     * 详情/子资源/写操作也必须走归属校验——"列表过滤了、详情没过滤，等于没过滤"。
     *
     * <p>放行规则：ADMIN 直通；其余必须是任务 owner。历史任务 {@code ownerId} 可能为
     * {@code null}（建列前的存量），按 fail-closed 处理——只有 ADMIN 能访问，普通角色 403。
     *
     * <p>⚠ 只在 HTTP 请求线程调用（依赖 {@code CurrentUser}）；异步 worker 里的
     * {@code repo.findById} 继续用 {@link #must} / 直查，那里没有当前用户。
     */
    public NovelDirectProject requireOwned(Long id) {
        NovelDirectProject p = must(id);
        AppUser u = CurrentUser.require();
        if (u.getRole() == AppUser.Role.ADMIN) {
            return p;
        }
        if (p.getOwnerId() == null || !p.getOwnerId().equals(u.getId())) {
            throw new CurrentUser.ForbiddenException(
                    "任务 " + id + " 不属于当前用户（owner=" + p.getOwnerId() + "）");
        }
        return p;
    }

    private final ExecutorService prodlineWorkers = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "novel-direct-prodline");
        t.setDaemon(true);
        return t;
    });

    /** 正在跑的出片子进程（projectId → Process），供取消时 kill 整棵树。 */
    private final java.util.concurrent.ConcurrentHashMap<Long, Process> runningProcs = new java.util.concurrent.ConcurrentHashMap<>();

    /** 已请求取消的 projectId：排队中的任务执行前跳过、运行中的任务 kill 后回退。 */
    private final java.util.Set<Long> cancelRequested = java.util.concurrent.ConcurrentHashMap.newKeySet();
}
