package com.drama.server.service;

import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.DramaSpec;
import com.drama.server.billing.CreditService;
import com.drama.server.event.DramaEvents;
import com.drama.server.model.entity.DramaEpisode;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.model.entity.DramaScene;
import com.drama.server.model.entity.MediaAsset;
import com.drama.server.pipeline.PipelineOrchestrator;
import com.drama.server.repo.DramaEpisodeRepository;
import com.drama.server.repo.DramaProjectRepository;
import com.drama.server.repo.DramaSceneRepository;
import com.drama.server.repo.MediaAssetRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 剧集项目服务：创建、启动、重试、查询。
 *
 * <p>启动与重试的差别只有"从哪道工序开始"：{@code start} 从头，
 * {@code retry(fromStage)} 从指定工序起跑并**复用已生成资产**——这是省钱的关键，
 * 因为重跑 COMPOSE/TTS 几乎是零成本的验收手段。
 */
@Service
public class DramaService {

    private static final Logger log = LoggerFactory.getLogger(DramaService.class);

    private final DramaProjectRepository projectRepo;
    private final DramaEpisodeRepository episodeRepo;
    private final DramaSceneRepository sceneRepo;
    private final MediaAssetRepository assetRepo;
    private final PipelineOrchestrator orchestrator;
    private final CreditService creditService;
    private final ApplicationEventPublisher events;

    @Value("${drama.billing.min-credits-to-start:1}")
    private long minCreditsToStart;

    public DramaService(DramaProjectRepository projectRepo, DramaEpisodeRepository episodeRepo,
                        DramaSceneRepository sceneRepo, MediaAssetRepository assetRepo,
                        PipelineOrchestrator orchestrator, CreditService creditService,
                        ApplicationEventPublisher events) {
        this.projectRepo = projectRepo;
        this.episodeRepo = episodeRepo;
        this.sceneRepo = sceneRepo;
        this.assetRepo = assetRepo;
        this.orchestrator = orchestrator;
        this.creditService = creditService;
        this.events = events;
    }

    // ------------------------------------------------------------------ 创建

    @Transactional
    public DramaProject create(DramaSpec spec, String ownerId) {
        DramaProject p = new DramaProject();
        p.setTitle(spec.title() == null || spec.title().isBlank() ? "未命名短剧" : spec.title());
        p.setTheme(spec.theme());
        p.setStyle(spec.style());
        p.setEpisodeCount(spec.episodeCount());
        p.setScenesPerEpisode(spec.scenesPerEpisode());
        p.setOwnerId(ownerId);
        p.setStatus(DramaProject.Status.CREATED);
        projectRepo.save(p);

        // 预建分集与分场骨架：这样进度条一上来就有"N 集 M 场"，而不是跑起来才长出来
        for (int ep = 1; ep <= spec.episodeCount(); ep++) {
            DramaEpisode e = new DramaEpisode();
            e.setProjectId(p.getId());
            e.setEpisodeNo(ep);
            e.setTitle("第 " + ep + " 集");
            episodeRepo.save(e);

            for (int sc = 1; sc <= spec.scenesPerEpisode(); sc++) {
                DramaScene s = new DramaScene();
                s.setProjectId(p.getId());
                s.setEpisodeId(e.getId());
                s.setEpisodeNo(ep);
                s.setSceneNo(sc);
                s.setHeading("第 " + ep + " 集 · 第 " + sc + " 场");
                sceneRepo.save(s);
            }
        }

        log.info("[drama] 创建项目 {}（{}，{} 集 × {} 场）",
                p.getId(), p.getTitle(), spec.episodeCount(), spec.scenesPerEpisode());
        return p;
    }

    // ------------------------------------------------------------------ 启动

    /** 启动全流程（异步）。 */
    public DramaProject start(String projectId, String operatorId) {
        DramaProject p = projectRepo.findById(projectId).orElseThrow(
                () -> new IllegalArgumentException("项目不存在: " + projectId));

        // RUNNING 一律挡住：否则两个推进线程会各自扣费、各自写状态
        if (p.getStatus() == DramaProject.Status.RUNNING || orchestrator.isRunning(projectId)) {
            throw new IllegalStateException("项目正在生产中，请等待完成或失败后再操作");
        }
        if (p.getStatus() == DramaProject.Status.COMPLETED) {
            throw new IllegalStateException("项目已完成；如需重跑请用 retry?fromStage=<阶段>");
        }

        // 欠费在**阶段边界**停机，不是跑完再算账
        long balance = creditService.balanceOf(operatorId);
        if (balance < minCreditsToStart) {
            String msg = "积分余额不足（" + balance + " < 门槛 " + minCreditsToStart
                    + "），产线已停机：请充值或由管理员发放积分，余额恢复后从失败阶段重试即可续跑";
            p.setStatus(DramaProject.Status.SUSPENDED_INSUFFICIENT_CREDITS);
            p.setLastError(msg);
            projectRepo.save(p);
            events.publishEvent(new DramaEvents.InsufficientCredits(
                    projectId, operatorId, StageKey.SCRIPT, balance, minCreditsToStart));
            throw new IllegalStateException(msg);
        }

        p.setStatus(DramaProject.Status.RUNNING);
        p.setLastError(null);
        p.setStartedAt(java.time.Instant.now());
        p.setFinishedAt(null);
        projectRepo.save(p);

        orchestrator.startAsync(p, null, false, operatorId);
        return p;
    }

    /**
     * 从失败阶段重试。
     *
     * @param fromStage 从哪道工序开始；已生成资产会复用
     */
    public DramaProject retry(String projectId, StageKey fromStage, String operatorId) {
        DramaProject p = projectRepo.findById(projectId).orElseThrow(
                () -> new IllegalArgumentException("项目不存在: " + projectId));

        if (orchestrator.isRunning(projectId)) {
            throw new IllegalStateException("项目正在生产中，无法重试");
        }

        StageKey from = fromStage == null ? StageKey.SCRIPT : fromStage;

        long balance = creditService.balanceOf(operatorId);
        if (balance < minCreditsToStart) {
            String msg = "积分余额不足（" + balance + " < 门槛 " + minCreditsToStart + "），无法重试";
            events.publishEvent(new DramaEvents.InsufficientCredits(
                    projectId, operatorId, from, balance, minCreditsToStart));
            throw new IllegalStateException(msg);
        }

        p.setStatus(DramaProject.Status.RUNNING);
        p.setLastError(null);
        p.setFinishedAt(null);
        projectRepo.save(p);

        log.info("[drama] 项目 {} 从阶段 {} 重试（复用已有资产）", projectId, from.displayName());
        orchestrator.startAsync(p, from, true, operatorId);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("resumedFrom", from.name());
        return p;
    }

    // ------------------------------------------------------------------ 查询

    public DramaProject require(String projectId) {
        return projectRepo.findById(projectId).orElseThrow(
                () -> new IllegalArgumentException("项目不存在: " + projectId));
    }

    /** 生产队列：**按 11 道工序本地补齐**，而不是指望后端给出 stages 字段。 */
    public Map<String, Object> queue(String projectId) {
        DramaProject p = require(projectId);
        List<Map<String, Object>> stages = new ArrayList<>();
        String lastDone = p.getLastCompletedStage();
        int lastDoneIdx = lastDone == null ? -1 : StageKey.parse(lastDone).order();
        String current = p.getCurrentStage();

        for (StageKey s : StageKey.ordered()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("stage", s.name());
            item.put("stageName", s.displayName());
            item.put("order", s.order());
            if (current != null && current.equals(s.name())) {
                item.put("state", p.getStatus() == DramaProject.Status.RUNNING ? "RUNNING" : "PENDING");
            } else if (s.order() <= lastDoneIdx) {
                item.put("state", "DONE");
            } else {
                item.put("state", "PENDING");
            }
            stages.add(item);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", p.getId());
        out.put("status", p.getStatus().name());
        out.put("lastError", p.getLastError());
        out.put("costCredits", p.getCreditsConsumed());
        out.put("episodes", episodeRepo.findByProjectIdOrderByEpisodeNoAsc(projectId).size());
        out.put("stages", stages);
        return out;
    }

    /** 分集 + 分场（含图/视频/音频 URI）。 */
    public List<Map<String, Object>> episodesWithScenes(String projectId) {
        List<DramaEpisode> episodes = episodeRepo.findByProjectIdOrderByEpisodeNoAsc(projectId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (DramaEpisode e : episodes) {
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("id", e.getId());
            em.put("episodeNo", e.getEpisodeNo());
            em.put("title", e.getTitle());
            em.put("synopsis", e.getSynopsis());
            em.put("filmUri", e.getFilmUri());
            em.put("filmDurationMs", e.getFilmDurationMs());

            List<Map<String, Object>> scenes = new ArrayList<>();
            for (DramaScene s : sceneRepo.findByEpisodeIdOrderBySceneNoAsc(e.getId())) {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("id", s.getId());
                sm.put("sceneNo", s.getSceneNo());
                sm.put("heading", s.getHeading());
                sm.put("imageUri", s.getImageUri());
                sm.put("videoUri", s.getVideoUri());
                sm.put("voiceUri", s.getVoiceUri());
                sm.put("bgmUri", s.getBgmUri());
                sm.put("voiceDurationMs", s.getVoiceDurationMs());
                sm.put("voiceDurationEstimated", s.isVoiceDurationEstimated());
                sm.put("mood", s.getMood());
                scenes.add(sm);
            }
            em.put("scenes", scenes);
            out.add(em);
        }
        return out;
    }

    /** 全部媒体资产（默认排除已被重跑取代的）。 */
    public List<MediaAsset> assets(String projectId, String type) {
        if (type == null || type.isBlank()) {
            return assetRepo.findByProjectIdAndSupersededFalseOrderByCreatedAtAsc(projectId);
        }
        return assetRepo.findByProjectIdAndAssetTypeAndSupersededFalseOrderByCreatedAtAsc(projectId, type);
    }

    /**
     * 删除项目：**级联清理**（分集、分场、资产、日志）+ 物理删文件。
     * 只留库里的孤儿文件是最典型的"删了但没删干净"。
     */
    @Transactional
    public Map<String, Object> delete(String projectId, boolean purgeFiles) {
        DramaProject p = require(projectId);
        List<MediaAsset> assets = assetRepo.findByProjectIdAndSupersededFalseOrderByCreatedAtAsc(projectId);

        int purged = 0;
        if (purgeFiles) {
            for (MediaAsset a : assets) {
                if (a.getUri() == null || !a.getUri().startsWith("file:")) {
                    continue;
                }
                try {
                    java.nio.file.Path path = java.nio.file.Paths.get(java.net.URI.create(a.getUri()));
                    if (java.nio.file.Files.deleteIfExists(path)) {
                        purged++;
                    }
                } catch (Exception e) {
                    log.warn("[drama] 删除资产文件失败（继续删记录）: {}", e.getMessage());
                }
            }
        }

        assetRepo.deleteByProjectId(projectId);
        sceneRepo.deleteByProjectId(projectId);
        episodeRepo.deleteByProjectId(projectId);
        projectRepo.delete(p);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", projectId);
        out.put("assetsRemoved", assets.size());
        out.put("filesPurged", purged);
        out.put("episodesRemoved", 1);
        log.info("[drama] 项目 {} 已删除（清理 {} 条资产 / {} 个文件）", projectId, assets.size(), purged);
        return out;
    }

    public List<DramaProject> list(String ownerId, boolean admin) {
        List<DramaProject> all = projectRepo.findAll();
        if (admin) {
            return all;
        }
        return all.stream()
                .filter(Objects::nonNull)
                .filter(p -> Objects.equals(p.getOwnerId(), ownerId))
                .toList();
    }
}
