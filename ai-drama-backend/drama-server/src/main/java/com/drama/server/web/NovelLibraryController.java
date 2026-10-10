package com.drama.server.web;

import com.drama.server.model.entity.NovelLibraryItem;
import com.drama.server.repo.NovelLibraryRepo;
import com.drama.server.security.CurrentUser;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 小说库（2026-10-10）：AI 生成的短剧小说作品入库/列表/查看/删除。
 * generate-novel 成功后由 Service 自动入库；本控制器另支持手动保存与复用。
 */
@RestController
@RequestMapping("/api/novel-library")
public class NovelLibraryController {

    private final NovelLibraryRepo repo;
    private final com.drama.server.service.NovelDirectService novelService;

    public NovelLibraryController(NovelLibraryRepo repo, com.drama.server.service.NovelDirectService novelService) {
        this.repo = repo;
        this.novelService = novelService;
    }

    public record SaveBody(String title, String content, String theme, String provider) {
    }

    public record ContinueBody(String model, String provider, String reviewMode) {
    }

    /** 列表（新→旧，分页）：不含正文，带摘要省流量。 */
    @GetMapping
    public Map<String, Object> list(@RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        CurrentUser.require();
        var pg = repo.findAll(PageRequest.of(Math.max(0, page - 1), Math.min(size, 100),
                Sort.by(Sort.Direction.DESC, "createdAt")));
        List<Map<String, Object>> items = pg.getContent().stream().map(b -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", b.getId());
            m.put("title", b.getTitle());
            m.put("theme", b.getTheme());
            m.put("provider", b.getProvider());
            m.put("mode", b.getMode());
            m.put("chapterCount", b.getChapterCount());
            m.put("plannedChapters", b.getPlannedChapters());
            String src = (b.getContent() == null || b.getContent().isBlank())
                    ? (b.getOutline() == null ? "" : b.getOutline())
                    : b.getContent();
            m.put("chars", src.length());
            m.put("preview", src.substring(0, Math.min(120, src.length())));
            m.put("createdAt", b.getCreatedAt() == null ? null : b.getCreatedAt().toString());
            return m;
        }).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", pg.getTotalElements());
        out.put("page", page);
        out.put("items", items);
        return out;
    }

    /** 详情（全文 + 章节结构）。 */
    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable Long id) {
        CurrentUser.require();
        NovelLibraryItem b = repo.findById(id).orElseThrow(() -> new IllegalArgumentException("小说不存在"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", b.getId());
        m.put("title", b.getTitle());
        m.put("content", b.getContent());
        m.put("outline", b.getOutline());
        m.put("chaptersJson", b.getChaptersJson());
        m.put("chapterCount", b.getChapterCount());
        m.put("plannedChapters", b.getPlannedChapters());
        m.put("mode", b.getMode());
        m.put("theme", b.getTheme());
        m.put("provider", b.getProvider());
        m.put("createdAt", b.getCreatedAt() == null ? null : b.getCreatedAt().toString());
        return m;
    }

    /** 按大纲续写下一章。 */
    @PostMapping("/{id}/continue-chapter")
    public Map<String, Object> continueChapter(@PathVariable Long id, @RequestBody(required = false) ContinueBody body) {
        CurrentUser.require();
        String model = body == null ? null : body.model();
        String provider = body == null ? null : body.provider();
        String reviewMode = body == null ? null : body.reviewMode();
        return novelService.continueChapter(id, model, provider, reviewMode);
    }

    /** 手动保存（用户粘贴/改稿后自行入库）。 */
    @PostMapping
    public Map<String, Object> save(@RequestBody SaveBody body) {
        CurrentUser.require();
        if (body == null || body.content() == null || body.content().isBlank()) {
            throw new IllegalArgumentException("小说正文不能为空");
        }
        NovelLibraryItem b = new NovelLibraryItem();
        b.setTitle(body.title() == null || body.title().isBlank() ? "未命名" : body.title().trim());
        b.setContent(body.content());
        b.setTheme(body.theme());
        b.setProvider(body.provider() == null ? "manual" : body.provider());
        b.setMode("short");
        b = repo.save(b);
        return Map.of("id", b.getId(), "title", b.getTitle());
    }

    /** 删除。 */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id) {
        CurrentUser.require();
        if (!repo.existsById(id)) throw new IllegalArgumentException("小说不存在");
        repo.deleteById(id);
        return Map.of("deleted", id);
    }
}
