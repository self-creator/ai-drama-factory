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
import java.util.Set;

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

    /**
     * 全部排期单（可按项目或状态过滤）。
     *
     * <p><b>★ 修复记录（水平越权）</b>：原来这里**根本没做归属过滤**——
     * 不传 {@code projectId} 时直接 {@code findAll()}，返回的是**全平台所有人**的排期单；
     * 传了 {@code projectId} 也只是按它查，不校验该剧目属不属于调用者。
     * 而同一个类里的 {@code byProject} 却已经调了 {@code requireOwned(id)} ——
     * **同一个资源两个入口、只收口了一个**，等于没收口。
     *
     * <p>归属口径统一到**剧目 owner**（{@code DistributionRecord} 自身没有 ownerId）：
     * 列表按 {@link DramaService#visibleProjectIds()} 过滤，指定 {@code projectId} 时
     * 用 {@code requireOwned(projectId)} **显式 403**——而不是"静默返回空数组"，
     * 因为空数组会让调用方以为"这个项目没有排期"，而真实原因是"你没权限看"。
     */
    @GetMapping("/distributions")
    public List<Map<String, Object>> list(@RequestParam(required = false) String projectId,
                                          @RequestParam(required = false) String status) {
        CurrentUser.require();
        Set<String> visible = dramaService.visibleProjectIds();   // null = ADMIN 不过滤
        List<DistributionRecord> records;
        if (projectId != null && !projectId.isBlank()) {
            dramaService.requireOwned(projectId);
            records = recordRepo.findByProjectIdOrderByCreatedAtDesc(projectId);
        } else if (status != null && !status.isBlank()) {
            records = recordRepo.findByStatusOrderByScheduledAtAsc(status.toUpperCase());
        } else {
            records = recordRepo.findAll();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (DistributionRecord r : records) {
            if (visible != null && !visible.contains(r.getProjectId())) {
                continue;
            }
            out.add(view(r));
        }
        return out;
    }

    /** 单个排期单。 */
    @GetMapping("/distributions/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        CurrentUser.require();
        return view(requireOwnedRecord(id));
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
        DistributionRecord rec = requireOwnedRecord(id);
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
        DistributionRecord rec = requireOwnedRecord(id);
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
        DistributionRecord rec = requireOwnedRecord(id);
        recordRepo.delete(rec);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", id);
        return out;
    }

    /**
     * 分发总览：按状态计数。
     *
     * <p>**与 {@code list()} 同一口径**——非管理员只统计自己可见剧目的排期单，
     * 并回显 {@code scope}。原来这里用的是全局 {@code countByStatus/count}，
     * 于是出现"列表按 owner 过滤了、计数却是全站"的组合：列表条数与
     * 计数对不上，本身就是一次静默的信息泄漏。
     */
    @GetMapping("/distributions/stats")
    public Map<String, Object> stats() {
        CurrentUser.require();
        Set<String> visible = dramaService.visibleProjectIds();   // null = ADMIN 不过滤
        Map<String, Long> counts = new LinkedHashMap<>();
        for (DistributionRecord.Status s : DistributionRecord.Status.values()) {
            counts.put(s.name(), 0L);
        }
        long total = 0;
        for (DistributionRecord r : recordRepo.findAll()) {
            if (visible != null && !visible.contains(r.getProjectId())) {
                continue;
            }
            counts.merge(r.getStatus(), 1L, Long::sum);
            total++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("byStatus", counts);
        out.put("total", total);
        out.put("scope", visible == null ? "ALL" : "MINE");
        out.put("note", visible == null
                ? "全站统计（管理员）"
                : "只统计当前用户可见剧目的排期单；全站统计需管理员权限");
        return out;
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 取排期单并**校验归属**。
     *
     * <p>{@code DistributionRecord} 自己没有 ownerId，归属只能经 {@code projectId}
     * 反查剧目——所以这里复用 {@link DramaService#requireOwned(String)} 的口径，
     * 与建单时的校验**同源**。ADMIN 直通。
     */
    private DistributionRecord requireOwnedRecord(String id) {
        DistributionRecord rec = require(id);
        dramaService.requireOwned(rec.getProjectId());
        return rec;
    }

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
