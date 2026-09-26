package com.drama.server.pipeline;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.DramaSpec;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.server.event.DramaEvents;
import com.drama.server.kernel.CapabilityCatalog;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.progress.StageProgressService;
import com.drama.server.repo.DramaProjectRepository;
import com.drama.server.service.StageOverrideService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 流水线编排器：虚拟线程 + 逐阶段推进。
 *
 * <p>两件必须讲清楚的事：
 *
 * <ol>
 *   <li><b>为什么逐阶段推进、而不是一次跑完。</b>每道工序前都要 {@code ensureStageReady}：
 *       缺依赖就在**阶段边界熔断**。IMAGE 缺 ImageGenerator 时，钱还没花在视频上
 *       ——这条边界顺序本身就是成本控制。</li>
 *   <li><b>为什么必须用虚拟线程。</b>视频生成的等待以十分钟计（高峰期 >34 分钟），
 *       平台线程会被这种"只等待、不计算"的任务耗干。虚拟线程让"阻塞即廉价"，
 *       并发宽度才能提到 README 里的"视频 2 / 配音 8"。</li>
 * </ol>
 */
@Component
public class PipelineOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(PipelineOrchestrator.class);

    private final DramaKernel kernel;
    private final CapabilityCatalog catalog;
    private final DramaProjectRepository projectRepo;
    private final ApplicationEventPublisher events;
    private final StageProgressService progress;
    private final StageOverrideService overrideService;
    private final Map<StageKey, StageHandler> handlers = new EnumMap<>(StageKey.class);

    /** 正在跑的项目：防止同一项目被并发启动两次。 */
    private final java.util.Set<String> running = ConcurrentHashMap.newKeySet();

    public PipelineOrchestrator(DramaKernel kernel, CapabilityCatalog catalog,
                                DramaProjectRepository projectRepo,
                                ApplicationEventPublisher events,
                                StageProgressService progress,
                                StageOverrideService overrideService,
                                List<StageHandler> stageHandlers) {
        this.kernel = kernel;
        this.catalog = catalog;
        this.projectRepo = projectRepo;
        this.events = events;
        this.progress = progress;
        this.overrideService = overrideService;
        stageHandlers.forEach(h -> handlers.put(h.stage(), h));
        log.info("[pipeline] 注册阶段处理器: {}",
                java.util.Arrays.stream(StageKey.values()).filter(handlers::containsKey).toList());
    }

    // ------------------------------------------------------------------ 对外

    /**
     * 全流程生产（异步）。**立即返回**，实际推进在虚拟线程里。
     *
     * @param fromStage 从哪道工序开始（null = 从头）；重试时用
     */
    public void startAsync(DramaProject project, StageKey fromStage, boolean reuseAssets, String operatorId) {
        if (!running.add(project.getId())) {
            // 同一项目只允许一个推进线程：否则两个线程会各自扣费、各自写状态
            log.warn("[pipeline] 项目 {} 已在运行中，忽略重复启动", project.getId());
            return;
        }
        Thread.ofVirtual().name("pipeline-" + project.getId()).start(() -> {
            try {
                StageProgressService.bindProject(project.getId());
                run(project, fromStage, reuseAssets, operatorId);
            } catch (Exception e) {
                // 到这里说明是编排器自身的意外：必须把项目收成 FAILED，
                // 否则会停在 RUNNING —— 而 start() 拒绝 RUNNING、界面只在 FAILED 给重试入口
                // ⇒ 这个项目再也跑不起来，只能手改库（复盘 §2.8）
                log.error("[pipeline] 项目 {} 推进异常终止", project.getId(), e);
                failProject(project.getId(), "流水线异常终止: " + e.getMessage());
            } finally {
                StageProgressService.unbindProject();
                running.remove(project.getId());
            }
        });
    }

    public boolean isRunning(String projectId) {
        return running.contains(projectId);
    }

    // ------------------------------------------------------------------ 主循环

    private void run(DramaProject project, StageKey fromStage, boolean reuseAssets, String operatorId) {
        List<StageKey> stages = fromStage == null ? StageKey.ordered() : fromStage.fromSelf();
        Map<String, StageOutcome> outcomes = new LinkedHashMap<>();

        // 重试时把已完成的阶段产出捞回来复用（省掉重复的真金白银）
        if (fromStage != null && reuseAssets) {
            outcomes.putAll(loadCompletedOutcomes(project));
        }

        // ★ 人工覆盖最后注入，所以优先级最高：用户对某一环给了自己的东西，
        //   这一环的产物就是他的，而不是机器刚生成的。放在这里而不是散落到各处理器里，
        //   是为了保证"人工产物与插件产物走完全相同的下游路径"——下游一行都不用改。
        Map<String, StageOutcome> manual = overrideService.outcomesOf(project.getId());
        if (!manual.isEmpty()) {
            outcomes.putAll(manual);
            overrideService.noteInjection(project.getId(), new ArrayList<>(manual.keySet()));
            log.info("[pipeline] 项目 {} 注入 {} 道工序的人工产物: {}",
                    project.getId(), manual.size(), manual.keySet());
        }

        DramaSpec spec = new DramaSpec(project.getTitle(), project.getTheme(), project.getStyle(),
                project.getEpisodeCount(), project.getScenesPerEpisode());
        PipelineContext ctx = new PipelineContext(project.getId(), spec, outcomes, stages, operatorId, reuseAssets);

        for (StageKey stage : stages) {
            if (!ensureStageReady(stage, project.getId())) {
                return; // 已在 ensureStageReady 里落了 FAILED + 事件
            }

            events.publishEvent(new DramaEvents.StageStarted(project.getId(), stage, operatorId));
            markRunning(project.getId(), stage);

            long t0 = System.currentTimeMillis();
            StageOutcome outcome;
            try {
                outcome = executeStage(ctx, stage);
            } catch (MissingCapabilityException e) {
                // 熔断：阶段边界上的依赖缺失，明确告诉人缺哪个能力
                events.publishEvent(new DramaEvents.StageFailed(project.getId(), stage,
                        e.getMessage(), true, e.missing));
                failProject(project.getId(), e.getMessage());
                return;
            } catch (Exception e) {
                // 业务失败一律**显式失败**，不做静默降级（复盘 §4）
                log.error("[pipeline] 阶段 {} 失败: {}", stage.displayName(), e.getMessage());
                events.publishEvent(new DramaEvents.StageFailed(project.getId(), stage,
                        e.getMessage(), false, List.of()));
                failProject(project.getId(), "阶段[" + stage.displayName() + "]失败: " + e.getMessage());
                return;
            }

            long elapsed = System.currentTimeMillis() - t0;
            outcome = new StageOutcome(stage, outcome.providerId(), outcome.summary(),
                    outcome.payloadJson(), outcome.assetsCreated(), outcome.estimated(), elapsed);
            ctx = ctx.with(stage.name(), outcome);

            markProgress(project.getId(), stage);
            events.publishEvent(new DramaEvents.StageCompleted(project.getId(), stage,
                    outcome.providerId(), outcome.summary(), outcome.assetsCreated(), elapsed));
            log.info("[pipeline] 阶段[{}]完成: provider={}, {}", stage.displayName(),
                    outcome.providerId(), outcome.summary());
        }

        completeProject(project.getId());
    }

    /**
     * ★ 阶段边界熔断检查。
     *
     * <p>检查的是"内核里当前有没有这个能力的 provider"，**不是**任何手写清单。
     * 这就是 cordis4j 在本项目里的落点：能力是 coeffect，provider 在才有这个能力。
     */
    private boolean ensureStageReady(StageKey stage, String projectId) {
        List<Capability> required = catalog.requiredCapabilities(stage);
        List<Capability> missing = kernel.missingOf(required);
        if (missing.isEmpty()) {
            return true;
        }
        List<String> names = missing.stream().map(Capability::simpleName).toList();
        String msg = "阶段 [" + stage.displayName() + "] 未启动：缺少能力 "
                + String.join(", ", names) + "（无任何 provider 已登记，检查插件是否已放入 plugins/ 并热重载）";
        log.error("[pipeline] {}", msg);
        events.publishEvent(new DramaEvents.StageFailed(projectId, stage, msg, true, names));
        failProject(projectId, msg);
        return false;
    }

    private StageOutcome executeStage(PipelineContext ctx, StageKey stage) {
        StageHandler handler = handlers.get(stage);
        if (handler == null) {
            throw new IllegalStateException("没有为阶段 " + stage.displayName() + " 注册处理器");
        }
        StageResult result = handler.execute(ctx);
        return new StageOutcome(stage, result.providerId(), result.summary(), result.payloadJson(),
                result.assets().size(), result.estimated(), 0L);
    }

    /**
     * 组装喂给插件的请求。
     *
     * <p>注意这里只放**上游阶段的原始 JSON**，不放实体：插件不该知道数据库长什么样。
     */
    public StageRequest buildRequest(PipelineContext ctx, StageKey stage) {
        Map<String, String> upstream = new LinkedHashMap<>();
        ctx.outcomes().forEach((k, v) -> upstream.put(k, v.payloadJson()));
        List<Integer> episodes = new ArrayList<>();
        for (int i = 1; i <= ctx.spec().episodeCount(); i++) {
            episodes.add(i);
        }
        return new StageRequest(ctx.projectId(), stage.name(), ctx.spec(), upstream, episodes, ctx.reuseAssets());
    }

    /** 重试时把库里已完成的阶段产出捞回来（当前以最新 task_log 的 INFO 为来源）。 */
    private Map<String, StageOutcome> loadCompletedOutcomes(DramaProject project) {
        Map<String, StageOutcome> out = new LinkedHashMap<>();
        // 剧本/角色/分镜直接取项目持久化字段，避免依赖日志内容
        if (project.getScriptJson() != null) {
            out.put(StageKey.SCRIPT.name(), new StageOutcome(StageKey.SCRIPT, "reused",
                    "复用已有剧本", project.getScriptJson(), 0, false, 0L));
        }
        if (project.getCharactersJson() != null) {
            out.put(StageKey.CHARACTER.name(), new StageOutcome(StageKey.CHARACTER, "reused",
                    "复用已有角色设定", project.getCharactersJson(), 0, false, 0L));
        }
        if (project.getStoryboardJson() != null) {
            out.put(StageKey.STORYBOARD.name(), new StageOutcome(StageKey.STORYBOARD, "reused",
                    "复用已有分镜", project.getStoryboardJson(), 0, false, 0L));
        }
        return out;
    }

    // ------------------------------------------------------------------ 状态回写

    private void markRunning(String projectId, StageKey stage) {
        projectRepo.findById(projectId).ifPresent(p -> {
            p.setStatus(DramaProject.Status.RUNNING);
            p.setCurrentStage(stage.name());
            if (p.getStartedAt() == null) {
                p.setStartedAt(java.time.Instant.now());
            }
            projectRepo.save(p);
        });
    }

    private void markProgress(String projectId, StageKey stage) {
        projectRepo.findById(projectId).ifPresent(p -> {
            p.setLastCompletedStage(stage.name());
            p.setCurrentStage(stage.name());
            projectRepo.save(p);
        });
    }

    private void completeProject(String projectId) {
        projectRepo.findById(projectId).ifPresent(p -> {
            p.setStatus(DramaProject.Status.COMPLETED);
            p.setCurrentStage(null);
            p.setFinishedAt(java.time.Instant.now());
            p.setLastError(null);
            projectRepo.save(p);
            events.publishEvent(new DramaEvents.DramaFinished(projectId,
                    DramaProject.Status.COMPLETED.name(), null));
            progress.clear(projectId);
        });
    }

    private void failProject(String projectId, String error) {
        projectRepo.findById(projectId).ifPresent(p -> {
            p.setStatus(DramaProject.Status.FAILED);
            p.setLastError(error);
            p.setFinishedAt(java.time.Instant.now());
            projectRepo.save(p);
            events.publishEvent(new DramaEvents.DramaFinished(projectId,
                    DramaProject.Status.FAILED.name(), error));
        });
    }

    /** 余额不足停机：**不是** FAILED —— 充值后可从失败阶段续跑。 */
    public void suspendForCredits(String projectId, StageKey stage, long balance, long required) {
        projectRepo.findById(projectId).ifPresent(p -> {
            p.setStatus(DramaProject.Status.SUSPENDED_INSUFFICIENT_CREDITS);
            p.setLastError("阶段 [" + stage.displayName() + "] 未启动：积分余额不足（" + balance
                    + " < 门槛 " + required + "），产线已停机：请充值或由管理员发放积分，余额恢复后从失败阶段重试即可续跑");
            projectRepo.save(p);
        });
    }

    public DramaKernel kernel() {
        return kernel;
    }

    /** 阶段依赖缺失（熔断）专用异常：带缺失能力清单，便于报错信息可操作。 */
    public static class MissingCapabilityException extends RuntimeException {
        private final transient List<String> missing;

        public MissingCapabilityException(String message, List<String> missing) {
            super(message);
            this.missing = List.copyOf(missing);
        }

        public List<String> missingCapabilities() {
            return missing;
        }
    }
}
