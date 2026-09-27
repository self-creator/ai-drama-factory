package com.drama.server.web;

import com.drama.server.distribution.DistributionService;
import com.drama.server.model.entity.AppUser;
import com.drama.server.model.entity.DistributionRecord;
import com.drama.server.model.entity.DramaEpisode;
import com.drama.server.repo.DistributionRecordRepository;
import com.drama.server.repo.DramaEpisodeRepository;
import com.drama.server.security.AuthFilter;
import com.drama.server.security.CurrentUser;
import com.drama.server.service.DramaService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多平台分发（MD 域）：平台清单 / 排期 / 立即发布 / 撤回 / 记录查询。
 *
 * <p>发布路径上有两条纪律：
 * <ul>
 *   <li>平台清单走 {@link DistributionService#platforms()}——**按 platformId 归并**，
 *       所以下拉里不会出现两个一样的"抖音"（复盘 §3.3）。</li>
 *   <li>"立即发布"就是"排期时间设为当前"，复用同一条 {@code publish} 路径，
 *       保证手动发布与定时发布**行为完全一致**（复盘 §2.4 的事故正来自两条路径不一致）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api")
public class DistributionController {

    private final DistributionService distributionService;
    private final DistributionRecordRepository recordRepo;
    private final DramaEpisodeRepository episodeRepo;
    private final DramaService dramaService;

    public DistributionController(DistributionService distributionService,
                                  DistributionRecordRepository recordRepo,
                                  DramaEpisodeRepository episodeRepo,
                                  DramaService dramaService) {
        this.distributionService = distributionService;
        this.recordRepo = recordRepo;
        this.episodeRepo = episodeRepo;
        this.dramaService = dramaService;
    }

    /** 可用平台（归并后，含 providers 溯源与 ready 标记）。 */
    @GetMapping("/distributions/platforms")
    public Map<String, Object> platforms() {
        CurrentUser.require();
        List<Map<String, Object>> list = distributionService.platforms();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("platforms", list);
        out.put("total", list.size());
        out.put("ready", list.stream().filter(p -> Boolean.TRUE.equals(p.get("ready"))).count());
        out.put("note", "同一平台已按 platformId 归并；providers 列出所有实现该平台的插件");
        return out;
    }

    /** 全部排期单（可按项目或状态过滤）。 */
    @GetMapping("/distributions")
    public List<Map<String, Object>> list(@RequestParam(required = false) String projectId,
                                          @RequestParam(required = false) String status) {
        CurrentUser.require();
        List<DistributionRecord> records;
        if (projectId != null && !projectId.isBlank()) {
            records = recordRepo.findByProjectIdOrderByCreatedAtDesc(projectId);
        } else if (status != null && !status.isBlank()) {
            records = recordRepo.findByStatusOrderByScheduledAtAsc(status.toUpperCase());
        } else {
            records = recordRepo.findAll();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (DistributionRecord r : records) {
            out.add(view(r));
        }
        return out;
    }

    /** 单个排期单。 */
    @GetMapping("/distributions/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        CurrentUser.require();
        return view(require(id));
    }

    /** 项目下的分发记录。 */
    @GetMapping("/dramas/{id}/distributions")
    public List<Map<String, Object>> byProject(@PathVariable String id) {
        CurrentUser.require();
        dramaService.requireOwned(id);
        List<Map<String, Object>> out = new ArrayList<>();
        for (DistributionRecord r : distributionService.recordsOf(id)) {
            out.add(view(r));
        }
        return out;
    }

    /**
     * 建排期单（可立即发布）。
     *
     * <p>同一集 + 同一平台若已有非终态单子，直接拒绝：否则定时任务每 15 秒会捞到两条，
     * 同一条片子被发两遍。
     */
    @PostMapping("/distributions")
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        AppUser u = CurrentUser.require();

        String projectId = str(body, "projectId");
        if (projectId == null || projectId.isBlank()) {
            throw new IllegalArgumentException("projectId 不能为空");
        }
        dramaService.requireOwned(projectId);

        String platformId = str(body, "platformId");
        if (platformId == null || platformId.isBlank()) {
            throw new IllegalArgumentException("platformId 不能为空");
        }

        int episodeNo = intOf(body, "episodeNo", 1);
        boolean publishNow = boolOf(body, "publishNow", false);

        // 幂等：同集同平台已有活的排期单就挡住
        for (DistributionRecord existing : recordRepo.findByProjectIdOrderByCreatedAtDesc(projectId)) {
            if (existing.getEpisodeNo() == episodeNo
                    && normalize(platformId).equals(normalize(existing.getPlatformId()))
                    && !existing.isTerminal()) {
                throw new IllegalStateException("该集在此平台已有未完成的排期单（"
                        + existing.getStatus() + "），请等待其结果或先取消");
            }
        }

        DramaEpisode ep = episodeRepo.findByProjectIdOrderByEpisodeNoAsc(projectId).stream()
                .filter(e -> e != null && e.getEpisodeNo() == episodeNo)
                .findFirst().orElse(null);

        DistributionRecord rec = new DistributionRecord();
        rec.setProjectId(projectId);
        rec.setEpisodeId(ep == null ? null : ep.getId());
        rec.setEpisodeNo(episodeNo);
        rec.setPlatformId(normalize(platformId));
        rec.setProviderId(str(body, "providerId"));
        rec.setTitle(str(body, "title") != null ? str(body, "title")
                : (ep != null && ep.getTitle() != null ? ep.getTitle() : "第 " + episodeNo + " 集"));
        rec.setDescription(str(body, "description"));
        rec.setTags(str(body, "tags"));
        rec.setLanguage(str(body, "language") != null ? str(body, "language") : "zh-CN");
        rec.setCreatedBy(u.getId());
        rec.setAttempts(0);
        rec.setScheduledAt(publishNow ? Instant.now() : parseInstant(body.get("scheduledAt")));
        rec.setStatus(publishNow
                ? DistributionRecord.Status.SCHEDULED.name()
                : DistributionRecord.Status.SCHEDULED.name());
        recordRepo.save(rec);

        Map<String, Object> out = new LinkedHashMap<>();
        if (publishNow) {
            // 立即发布：走与定时任务同一条 publish 路径，行为一致
            DistributionRecord after = distributionService.publish(rec.getId());
            out.put("record", view(after));
            out.put("message", after != null && DistributionRecord.Status.PUBLISHED.name().equals(after.getStatus())
                    ? "发布成功" : "发布未成功，详情见记录");
        } else {
            out.put("record", view(rec));
            out.put("message", "已排期，将由定时任务在到点后发布");
        }
        return out;
    }

    /** 手动发布（对 SCHEDULED 立即执行）。 */
    @PostMapping("/distributions/{id}/publish")
    public Map<String, Object> publish(@PathVariable String id) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        DistributionRecord rec = require(id);
        if (rec.isTerminal()) {
            throw new IllegalStateException("该排期单已处于终态 " + rec.getStatus()
                    + "；如需重发请新建排期单");
        }
        DistributionRecord after = distributionService.publish(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("record", view(after));
        return out;
    }

    /** 取消排期（终态，不再被定时任务捞起）。 */
    @PostMapping("/distributions/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable String id) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        DistributionRecord rec = require(id);
        if (rec.isTerminal()) {
            throw new IllegalStateException("已是终态 " + rec.getStatus() + "，无法取消");
        }
        rec.setStatus(DistributionRecord.Status.CANCELLED.name());
        rec.setUpdatedAt(Instant.now());
        recordRepo.save(rec);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("record", view(rec));
        out.put("message", "已取消");
        return out;
    }

    /** 删除排期单记录。 */
    @DeleteMapping("/distributions/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        AuthFilter.requireRole(AppUser.Role.ADMIN);
        DistributionRecord rec = require(id);
        recordRepo.delete(rec);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", id);
        return out;
    }

    /** 分发总览：按状态计数。 */
    @GetMapping("/distributions/stats")
    public Map<String, Object> stats() {
        CurrentUser.require();
        Map<String, Object> counts = new LinkedHashMap<>();
        for (DistributionRecord.Status s : DistributionRecord.Status.values()) {
            counts.put(s.name(), recordRepo.countByStatus(s.name()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("byStatus", counts);
        out.put("total", recordRepo.count());
        return out;
    }

    // ------------------------------------------------------------------ 内部

    private DistributionRecord require(String id) {
        return recordRepo.findById(id).orElseThrow(
                () -> new IllegalArgumentException("排期单不存在: " + id));
    }

    private Map<String, Object> view(DistributionRecord r) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (r == null) {
            return m;
        }
        m.put("id", r.getId());
        m.put("projectId", r.getProjectId());
        m.put("episodeId", r.getEpisodeId());
        m.put("episodeNo", r.getEpisodeNo());
        m.put("platformId", r.getPlatformId());
        m.put("providerId", r.getProviderId());
        m.put("status", r.getStatus());
        m.put("title", r.getTitle());
        m.put("description", r.getDescription());
        m.put("tags", r.getTags());
        m.put("language", r.getLanguage());
        m.put("externalId", r.getExternalId());
        m.put("permalink", r.getPermalink());
        m.put("lastError", r.getLastError());
        m.put("attempts", r.getAttempts());
        m.put("scheduledAt", r.getScheduledAt());
        m.put("publishedAt", r.getPublishedAt());
        m.put("createdAt", r.getCreatedAt());
        m.put("updatedAt", r.getUpdatedAt());
        return m;
    }

    private String normalize(String raw) {
        return raw == null ? "unknown" : raw.trim().toLowerCase().replace('-', '_');
    }

    private Instant parseInstant(Object v) {
        if (v == null || String.valueOf(v).isBlank()) {
            return Instant.now();
        }
        try {
            return Instant.parse(String.valueOf(v));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("scheduledAt 需要 ISO-8601 时刻，例如 2026-01-01T12:00:00Z");
        }
    }

    private String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private int intOf(Map<String, Object> body, String key, int fallback) {
        Object v = body.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? fallback : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private boolean boolOf(Map<String, Object> body, String key, boolean fallback) {
        Object v = body.get(key);
        if (v instanceof Boolean b) {
            return b;
        }
        return v == null ? fallback : Boolean.parseBoolean(String.valueOf(v));
    }
}
