package com.drama.server.web;

import com.drama.server.security.CurrentUser;
import com.drama.server.service.NovelDirectService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.nio.file.Path;

/**
 * 小说直通（2026-10-09）：粘贴小说章节 → LLM 编剧/分镜 → prodline 自校验 →
 * 用户确认清单 → 确认后落项目侧文件交引擎。
 *
 * <p>适配是分钟级任务：POST 只落库排期返回 id，前端轮询 GET /{id} 直到
 * status=DONE（给确认清单）或 FAILED（给原因）。
 */
@RestController
@RequestMapping("/api/novel-direct")
public class NovelDirectController {

    private final NovelDirectService service;

    public NovelDirectController(NovelDirectService service) {
        this.service = service;
    }

    public record CreateBody(String title, String novelText, String reviewMode) {
    }

    /**
     * 外部导入（2026-10-12）：上传现成分镜 JSON + 角色图/镜关键帧图，跳过 LLM，
     * 走 prodline check → 检视确认 → 素材（已有图复用）→ 出片全链。
     * storyboard=契约 JSON 文本；charImages 文件名主名=角色名；shotImages 文件名主名=shot_id。
     */
    @PostMapping(value = "/import", consumes = "multipart/form-data")
    public Map<String, Object> importProject(
            @RequestParam("title") String title,
            @RequestParam(value = "novelText", required = false) String novelText,
            @RequestParam("storyboard") String storyboard,
            @RequestParam(value = "charImages", required = false) List<org.springframework.web.multipart.MultipartFile> charImages,
            @RequestParam(value = "shotImages", required = false) List<org.springframework.web.multipart.MultipartFile> shotImages) throws java.io.IOException {
        CurrentUser.require();
        return service.importProject(title, novelText, storyboard, charImages, shotImages);
    }

    /** AI 直出小说：theme 可空（模型自定题材），model 可空（默认千问），mode=full/outline，同步返回 {title, novel, mode}。 */
    public record GenNovelBody(String theme, String model, String mode, String provider, String reviewMode) {
    }

    @PostMapping("/generate-novel")
    public Map<String, Object> generateNovel(@RequestBody GenNovelBody body) {
        CurrentUser.require();
        String theme = body == null ? null : body.theme();
        String model = body == null ? null : body.model();
        String mode = body == null ? null : body.mode();
        String provider = body == null ? null : body.provider();
        String reviewMode = body == null ? null : body.reviewMode();
        return service.generateNovel(theme, model, mode, provider, reviewMode);
    }

    /** 用户确认编剧（触发第二段分镜拆分）。 */
    @PostMapping("/{id}/screenplay-confirm")
    public Map<String, Object> screenplayConfirm(@PathVariable Long id) {
        CurrentUser.require();
        return service.screenplayConfirm(id);
    }

    /** 从指定节点重新执行（回退该节点及下游）。stage ∈ screenplay|storyboard|assets|produce。 */
    @PostMapping("/{id}/rerun")
    public Map<String, Object> rerun(@PathVariable Long id, @RequestParam String stage) {
        CurrentUser.require();
        return service.rerun(id, stage);
    }

    /** 出片验收失败后：调 accept_loop 出两档分类（B 重出 / C 豁免），供前端决策面板勾选。 */
    @PostMapping("/{id}/accept-classify")
    public Map<String, Object> acceptClassify(@PathVariable Long id) {
        CurrentUser.require();
        return service.acceptClassify(id);
    }

    public record RegenShotsBody(List<Integer> shots) {
    }

    /** 单镜重出：只重出勾选的失败镜（gen.only 补丁 + 换 seed），重走下游验收链。 */
    @PostMapping("/{id}/regen-shots")
    public Map<String, Object> regenShots(@PathVariable Long id, @RequestBody RegenShotsBody body) {
        CurrentUser.require();
        return service.regenShots(id, body == null ? null : body.shots());
    }

    public record WaiveBody(String shot, String reason) {
    }

    /** 豁免留痕：人判豁免写进 _flips.jsonl（喂门槛校准）。 */
    @PostMapping("/{id}/waive-shot")
    public Map<String, Object> waiveShot(@PathVariable Long id, @RequestBody WaiveBody body) {
        CurrentUser.require();
        return service.waiveShot(id, body == null ? null : body.shot(), body == null ? null : body.reason());
    }

    /** 自学习看板：门槛指标（一次通过率/翻转率/误报率）+ 升级候选 + 两周0误伤升硬门禁提示。 */
    @GetMapping("/self-learning")
    public Map<String, Object> selfLearning() {
        CurrentUser.require();
        return service.selfLearning();
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody CreateBody body) {
        CurrentUser.require();
        var p = service.create(body.title(), body.novelText(), body.reviewMode());
        return Map.of("id", p.getId(), "title", p.getTitle(), "status", p.getStatus().name());
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        CurrentUser.require();
        return service.list(page, size);
    }

    /** 删除历史任务。force=true 才允许删「进行中」的任务（默认拒绝，避免打断后台线程）。 */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id,
                                      @RequestParam(defaultValue = "false") boolean force) {
        CurrentUser.require();
        return service.delete(id, force);
    }

    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable Long id) {
        CurrentUser.require();
        return service.detail(id);
    }

    /** 该项目的全部产出资产，按环节分组（过程数据透明）。 */
    @GetMapping("/{id}/artifacts")
    public Map<String, Object> artifacts(@PathVariable Long id) {
        CurrentUser.require();
        return service.artifacts(id);
    }

    /** 重新扫盘 + upsert 落库（"刷新"按钮触发；首次打开会自动调一次）。 */
    @PostMapping("/{id}/artifacts/scan")
    public Map<String, Object> scanArtifacts(@PathVariable Long id) {
        CurrentUser.require();
        var records = service.scanAndPersistArtifacts(id);
        // 扫完后返回最新视图（与 GET /artifacts 同结构）
        return service.artifacts(id);
    }

    @PostMapping("/{id}/confirm")
    public Map<String, Object> confirm(@PathVariable Long id) {
        CurrentUser.require();
        return service.confirm(id);
    }

    /** 二道门：分镜确认后，自动出角色卡/场景图并生成素材验收清单。 */
    @PostMapping("/{id}/generate-assets")
    public Map<String, Object> generateAssets(@PathVariable Long id) {
        CurrentUser.require();
        return service.generateAssets(id);
    }

    /** 二道门：素材确认后代填全部配置直接出片（doctor 过了才起 run）。shots 非空 = 试跑模式只出指定镜。 */
    @PostMapping("/{id}/produce")
    public Map<String, Object> produce(@PathVariable Long id,
                                       @RequestParam(value = "shots", required = false) String shots) {
        CurrentUser.require();
        List<Integer> trial = null;
        if (shots != null && !shots.isBlank()) {
            trial = new java.util.ArrayList<>();
            for (String s : shots.split(",")) {
                trial.add(Integer.valueOf(s.trim()));
            }
        }
        return service.produce(id, trial);
    }

    /** 取消出片：kill 当前 run 进程树，回退到素材已确认（可重新出片）。 */
    @PostMapping("/{id}/cancel-production")
    public Map<String, Object> cancelProduction(@PathVariable Long id) {
        CurrentUser.require();
        return service.cancelProduction(id);
    }

    /** 二道门：素材不满意可直接上传替换（target=验收清单里的 file 路径）。 */
    @PostMapping(value = "/{id}/upload", consumes = "multipart/form-data")
    public Map<String, Object> upload(@PathVariable Long id,
                                      @org.springframework.web.bind.annotation.RequestParam("file") org.springframework.web.multipart.MultipartFile file,
                                      @org.springframework.web.bind.annotation.RequestParam("target") String target) throws java.io.IOException {
        CurrentUser.require();
        return service.uploadAsset(id, target, file.getBytes(), file.getOriginalFilename());
    }

    public record RegenerateBody(String target, String prompt) {
    }

    /** 二道门：对某张素材按提示词重新生成（target=验收清单里的 file 路径，prompt 为空则使用记录的提示词）。 */
    @PostMapping("/{id}/regenerate-asset")
    public Map<String, Object> regenerateAsset(@PathVariable Long id, @RequestBody RegenerateBody body) {
        CurrentUser.require();
        if (body == null || body.target() == null || body.target().isBlank()) {
            throw new IllegalArgumentException("target 素材路径不能为空");
        }
        return service.regenerateAsset(id, body.target(), body.prompt());
    }

    /** 素材图片预览（projectsRoot 白名单内；<img> 标签带不了 Bearer，不走 require，白名单在 service 层）。 */
    @GetMapping(value = "/file", produces = "image/png")
    public byte[] file(@RequestParam String path) {
        try {
            return java.nio.file.Files.readAllBytes(service.previewFile(path));
        } catch (Exception e) {
            throw new IllegalArgumentException("读取失败：" + e.getMessage());
        }
    }

    /**
     * 文件预览（无固定 produces，按扩展名设 Content-Type）。
     * 与 {@link #file} 同一白名单（projectsRoot），但 produces 不锁死 image/png，让视频/JSON/MD/TXT 能预览。
     * 浏览器原生 inline：视频可内嵌播放、JSON/MD/文本直接渲染。
     */
    @GetMapping("/file-raw")
    public org.springframework.http.ResponseEntity<byte[]> fileRaw(@RequestParam String path) {
        try {
            Path p = service.previewFile(path);
            byte[] body = java.nio.file.Files.readAllBytes(p);
            String ct = contentTypeFor(p.getFileName().toString());
            // 文件名可能含中文（如「禁忌之夏_s12_00001-audio.mp4」），直接拼进 header 会
            // 让 Tomcat 抛 IllegalArgumentException（header 仅允许 0~255 字节）。用
            // ContentDisposition 自动走 RFC 5987（filename*=UTF-8''…），header 保持 ASCII。
            String cd = org.springframework.http.ContentDisposition.inline()
                    .filename(p.getFileName().toString(), java.nio.charset.StandardCharsets.UTF_8)
                    .build()
                    .toString();
            return org.springframework.http.ResponseEntity.ok()
                    .header("Content-Type", ct)
                    .header("Content-Disposition", cd)
                    .body(body);
        } catch (Exception e) {
            throw new IllegalArgumentException("读取失败：" + e.getMessage());
        }
    }

    /** 按扩展名给 Content-Type；未知类型 default octet-stream。 */
    private static String contentTypeFor(String name) {
        String ln = name.toLowerCase();
        if (ln.endsWith(".png")) return "image/png";
        if (ln.endsWith(".jpg") || ln.endsWith(".jpeg")) return "image/jpeg";
        if (ln.endsWith(".mp4")) return "video/mp4";
        if (ln.endsWith(".webm")) return "video/webm";
        if (ln.endsWith(".mov")) return "video/quicktime";
        if (ln.endsWith(".mp3")) return "audio/mpeg";
        if (ln.endsWith(".wav")) return "audio/wav";
        if (ln.endsWith(".aac")) return "audio/aac";
        if (ln.endsWith(".srt") || ln.endsWith(".txt") || ln.endsWith(".log")) return "text/plain; charset=utf-8";
        if (ln.endsWith(".vtt")) return "text/vtt; charset=utf-8";
        if (ln.endsWith(".md")) return "text/markdown; charset=utf-8";
        if (ln.endsWith(".json")) return "application/json; charset=utf-8";
        return "application/octet-stream";
    }
}
