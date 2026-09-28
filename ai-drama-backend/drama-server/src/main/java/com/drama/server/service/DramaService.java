package com.drama.server.service;

import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.DramaSpec;
import com.drama.server.billing.CreditService;
import com.drama.server.event.DramaEvents;
import com.drama.server.model.entity.AppUser;
import com.drama.server.model.entity.DramaEpisode;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.model.entity.DramaScene;
import com.drama.server.model.entity.MediaAsset;
import com.drama.server.pipeline.PipelineOrchestrator;
import com.drama.server.progress.StageProgressService;
import com.drama.server.repo.DramaEpisodeRepository;
import com.drama.server.repo.DramaProjectRepository;
import com.drama.server.repo.DramaSceneRepository;
import com.drama.server.repo.MediaAssetRepository;
import com.drama.server.security.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
    private final StageOverrideService overrideService;
    private final StageProgressService progressService;

    @Value("${drama.billing.min-credits-to-start:1}")
    private long minCreditsToStart;

    public DramaService(DramaProjectRepository projectRepo, DramaEpisodeRepository episodeRepo,
                        DramaSceneRepository sceneRepo, MediaAssetRepository assetRepo,
                        PipelineOrchestrator orchestrator, CreditService creditService,
                        ApplicationEventPublisher events, StageOverrideService overrideService,
                        StageProgressService progressService) {
        this.projectRepo = projectRepo;
        this.episodeRepo = episodeRepo;
        this.sceneRepo = sceneRepo;
        this.assetRepo = assetRepo;
        this.orchestrator = orchestrator;
        this.creditService = creditService;
        this.events = events;
        this.overrideService = overrideService;
        this.progressService = progressService;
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
            // 停机 = 不在跑：清掉上一轮留下的进度快照，否则 /progress 会一直报 hasProgress=true。
            progressService.clear(projectId);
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

    // ------------------------------------------------------------------ 人工干预：应用并续跑

    /**
     * ★ 应用人工产物并续跑 —— "随时把用户的稿子插进工序"的入口。
     *
     * <p>语义是：这一环用户已经出活儿了，**不再跑它**，直接从**下一道工序**接着往下走。
     * 于是人工产物成了下游的输入：改了剧本，后面合规/角色/分镜/出图全部跟着变；
     * 换了一张首帧，图生视频用的就是那张图。
     *
     * <p>两个刻意的边界：
     * <ul>
     *   <li><b>跑最后一道（成片合成）时没有"下一道"</b>，此时人工产物就是成品，
     *       项目直接收成 COMPLETED —— 而不是假装重跑一遍再覆盖它。</li>
     *   <li><b>COMPLETED 的项目也允许应用</b>：片子已经跑完了才发现某个镜头不满意，
     *       是完全正常的诉求，没理由逼用户先删项目。</li>
     * </ul>
     */
    public Map<String, Object> applyManual(String projectId, StageKey stage, String operatorId) {
        DramaProject p = projectRepo.findById(projectId).orElseThrow(
                () -> new IllegalArgumentException("项目不存在: " + projectId));

        if (orchestrator.isRunning(projectId)) {
            throw new IllegalStateException("项目正在生产中，请等这一轮跑完再应用人工产物");
        }
        if (!overrideService.hasOverride(projectId, stage)) {
            throw new IllegalStateException("工序 [" + stage.displayName()
                    + "] 还没有人工产物——请先提交文本或上传素材，再点应用");
        }

        List<StageKey> after = stage.afterSelf();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", projectId);
        out.put("appliedStage", stage.name());
        out.put("appliedStageName", stage.displayName());

        if (after.isEmpty()) {
            // 最后一道：人工成片即成品
            p.setStatus(DramaProject.Status.COMPLETED);
            p.setCurrentStage(null);
            p.setLastCompletedStage(stage.name());
            p.setLastError(null);
            if (p.getStartedAt() == null) {
                p.setStartedAt(java.time.Instant.now());
            }
            p.setFinishedAt(java.time.Instant.now());
            projectRepo.save(p);
            events.publishEvent(new DramaEvents.DramaFinished(projectId,
                    DramaProject.Status.COMPLETED.name(), null));
            // 人工成片收尾同样是终态：清快照，别让 /progress 一直报"在跑"。
            progressService.clear(projectId);
            // 空串而非 null：全局 non_null 序列化会把值为 null 的键丢掉（application.yml:30），
            // 写 null 与不写在上层完全等价，但"键恒定存在"是前端的隐式依赖。
            out.put("resumedFrom", "");
            out.put("status", p.getStatus().name());
            out.put("message", "已是最后一道工序，人工成片直接作为成品，项目标记为 COMPLETED");
            log.info("[drama] 项目 {} 应用人工成片，直接收为 COMPLETED", projectId);
            return out;
        }

        StageKey next = after.get(0);
        retry(projectId, next, operatorId);
        out.put("resumedFrom", next.name());
        out.put("resumedFromName", next.displayName());
        out.put("status", DramaProject.Status.RUNNING.name());
        out.put("message", "已把人工产物作为 [" + stage.displayName() + "] 的产出，从 ["
                + next.displayName() + "] 继续生产");
        log.info("[drama] 项目 {} 应用 {} 的人工产物，从 {} 续跑",
                projectId, stage.displayName(), next.displayName());
        return out;
    }

    // ------------------------------------------------------------------ 查询

    public DramaProject require(String projectId) {
        return projectRepo.findById(projectId).orElseThrow(
                () -> new IllegalArgumentException("项目不存在: " + projectId));
    }

    /**
     * 取项目并**校验归属** —— 所有"由用户请求触发"的项目访问都必须走这里。
     *
     * <p>★ 为什么必须存在这个方法（曾经的真实缺陷）：
     * {@link #list(String, boolean)} 早就按 owner 过滤了（非 admin 只看到自己的项目），
     * 但详情 / 子资源 / 写操作走的是上面那个 {@link #require(String)} —— 它**只查存在**。
     * 两者口径不一致的后果：任何登录用户只要拿到（或猜到）项目 id，就能：
     * <ul>
     *   <li>读别人项目的全部内容（剧本、分镜、日志、产物）</li>
     *   <li><b>触发别人的流水线 —— 直接消耗别人的积分</b></li>
     *   <li>删除别人的项目（连同已生成的产物）</li>
     * </ul>
     * 列表过滤了、详情没过滤，等于没过滤。
     *
     * <p>放行规则：ADMIN 可访问任何项目（管理需要）；其余用户必须是项目 owner。
     * 项目实体上的 {@code teamId} 目前**从未被写入**（预留字段），所以不参与判定 ——
     * 将来启用团队共享时，这里就是加"同团队成员可访问"的唯一位置。
     *
     * <p>⚠ 只在 **HTTP 请求线程**里调用（依赖 {@code CurrentUser} 线程上下文）。
     * 流水线等异步路径请继续用 {@link #require(String)}，那里没有当前用户。
     */
    public DramaProject requireOwned(String projectId) {
        DramaProject p = require(projectId);
        AppUser u = CurrentUser.require();
        if (u.getRole() == AppUser.Role.ADMIN) {
            return p;
        }
        if (!Objects.equals(p.getOwnerId(), u.getId())) {
            throw new CurrentUser.ForbiddenException(
                    "项目 " + projectId + " 不属于当前用户（owner=" + p.getOwnerId() + "）");
        }
        return p;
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
        overrideService.deleteAllOf(projectId);
        projectRepo.delete(p);
        // 项目没了，进度快照也必须清：否则 snapshots/lastFlush 会按历史项目数
        // 无界增长（内存泄漏），而且对一个已不存在的 id 仍会报 hasProgress=true。
        progressService.clear(projectId);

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

    /**
     * 当前用户可见的剧目 id 集合；**ADMIN 返回 {@code null}，语义是"不过滤"**
     * （调用方必须写 {@code visible == null ? 不过滤 : visible.contains(...)}，
     * 别把 null 当成"空集合"——那会让管理员看到 0 条）。
     *
     * <p>给"归属挂在剧目上、自身却没有 ownerId 字段"的资源用（如分发排期单
     * {@code DistributionRecord} 只有 {@code projectId}/{@code createdBy}）。
     * 这类资源的列表**必须**经过这一层，否则就是
     * 「列表过滤了、详情没过滤」的反面：**详情过滤了、列表没过滤**，同样等于没过滤。
     */
    public Set<String> visibleProjectIds() {
        AppUser u = CurrentUser.require();
        if (u.getRole() == AppUser.Role.ADMIN) {
            return null;
        }
        Set<String> ids = new HashSet<>();
        for (DramaProject p : list(u.getId(), false)) {
            ids.add(p.getId());
        }
        return ids;
    }
}
