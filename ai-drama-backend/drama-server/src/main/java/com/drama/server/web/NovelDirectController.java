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

    /** 二道门：素材确认后代填全部配置直接出片（doctor 过了才起 run）。 */
    @PostMapping("/{id}/produce")
    public Map<String, Object> produce(@PathVariable Long id) {
        CurrentUser.require();
        return service.produce(id);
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
}
