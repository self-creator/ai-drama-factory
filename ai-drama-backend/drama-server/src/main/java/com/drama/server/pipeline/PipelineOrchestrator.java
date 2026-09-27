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
    private final com.drama.server.market.MarketRadarService marketRadar;
    private final com.drama.server.billing.CreditService creditService;
    private final Map<StageKey, StageHandler> handlers = new EnumMap<>(StageKey.class);

    /** 正在跑的项目：防止同一项目被并发启动两次。 */
    private final java.util.Set<String> running = ConcurrentHashMap.newKeySet();

    public PipelineOrchestrator(DramaKernel kernel, CapabilityCatalog catalog,
                                DramaProjectRepository projectRepo,
                                ApplicationEventPublisher events,
                                StageProgressService progress,
                                StageOverrideService overrideService,
                                com.drama.server.market.MarketRadarService marketRadar,
                                com.drama.server.billing.CreditService creditService,
                                List<StageHandler> stageHandlers) {
        this.kernel = kernel;
        this.catalog = catalog;
        this.projectRepo = projectRepo;
        this.events = events;
        this.progress = progress;
        this.overrideService = overrideService;
        this.marketRadar = marketRadar;
        this.creditService = creditService;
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

        // ★ 市场调研前置：启动时取一次快照摘要，只喂给 SCRIPT 阶段（见 RequestFactory）。
        //   取不到就为 null，插件据此知道"本次无市场参考"，绝不编造。
        String marketContext = marketContextOrNull(project.getId());
        if (marketContext != null) {
            log.info("[pipeline] 项目 {} 已载入市场调研上下文（{} 字），将在剧本生成阶段注入",
                    project.getId(), marketContext.length());
        } else {
            log.info("[pipeline] 项目 {} 无可用市场快照，本次不做市场注入", project.getId());
        }

        PipelineContext ctx = new PipelineContext(project.getId(), spec, outcomes, stages, operatorId,
                reuseAssets, marketContext);

        for (StageKey stage : stages) {
            if (!ensureStageReady(stage, project.getId())) {
                return; // 已在 ensureStageReady 里落了 FAILED + 事件
            }

            // ★ 成本边界：**跑之前**预检余额（只读不扣），付不起就停机。
            //   放在这里而不是跑完之后，是因为视频一道要等十几分钟到半小时——
            //   "跑完才发现余额不够"等于把厂商的钱白烧掉。真正的扣费在工序成功后（见下方）。
            if (!withinBudget(ctx, project.getId(), stage)) {
                return; // 已在 withinBudget 里落了 SUSPENDED + 事件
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

            // ★ 交付即计费：工序确实成功了才扣钱（失败/熔断的工序一分不收）。
            //   扣费写 billing_credit_txn + billing_stage_charge + 项目 creditsConsumed 汇总，
            //   收入看板与工作台"累计消耗积分"都靠它，之前这条链路整个是断的。
            settleStage(ctx, project.getId(), stage, outcome.providerId());

            log.info("[pipeline] 阶段[{}]完成: provider={}, {}", stage.displayName(),
                    outcome.providerId(), outcome.summary());
        }

        completeProject(project.getId());
    }

    /**
     * 阶段边界成本预检（只读）。余额不够就停机——**不是** FAILED，
     * 而是 {@link DramaProject.Status#SUSPENDED_INSUFFICIENT_CREDITS}，充值后可从该阶段续跑。
     */
    private boolean withinBudget(PipelineContext ctx, String projectId, StageKey stage) {
        String userId = ctx.operatorId();
        if (userId == null || userId.isBlank()) {
            // 没有触发人就无法记账：宁可跳过计费也不要写一条 ownerId 为空的脏流水
            log.warn("[pipeline] 项目 {} 阶段 {} 缺少触发人，跳过计费", projectId, stage.displayName());
            return true;
        }
        if (creditService.canAfford(userId, stage)) {
            return true;
        }
        long balance = creditService.balanceOf(userId);
        long price = creditService.priceOf(stage);
        String msg = "阶段 [" + stage.displayName() + "] 未启动：积分余额不足（" + balance
                + " < 本道工序 " + price + "），产线已停机：请充值或由管理员发放积分，余额恢复后从失败阶段重试即可续跑";
        log.warn("[pipeline] {}", msg);
        events.publishEvent(new DramaEvents.InsufficientCredits(projectId, userId, stage, balance, price));
        suspendForCredits(projectId, stage, balance, price);
        return false;
    }

    /**
     * 工序成功后结算：真扣费。
     *
     * <p>{@code charge()} 返回 false 只可能是"预检与扣费之间余额被别处花掉了"。
     * 这种情况下**工序成果保留**（活儿已经干完、视频已经花过钱），只记 error 不推翻项目——
     * 把已交付的东西判失败才是真的糟。
     */
    private void settleStage(PipelineContext ctx, String projectId, StageKey stage, String providerId) {
        String userId = ctx.operatorId();
        if (userId == null || userId.isBlank()) {
            return;
        }
        String capability = catalog.requiredCapabilities(stage).stream()
                .findFirst().map(Capability::simpleName).orElse(null);
        try {
            if (!creditService.charge(userId, projectId, stage, providerId, capability)) {
                log.error("[pipeline] 项目 {} 阶段 {} 扣费被拒（余额在预检后被耗尽）；成果保留，"
                        + "请检查并发或手工补账", projectId, stage.displayName());
            }
        } catch (RuntimeException e) {
            // 扣费失败不该让一个已经跑成功的阶段变成失败：账是账，活是活
            log.error("[pipeline] 项目 {} 阶段 {} 扣费异常（成果已保留）: {}",
                    projectId, stage.displayName(), e.getMessage(), e);
        }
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
     * 取市场偏好文本；任何异常都降级为 null（不注入），绝不影响生产。
     *
     * <p>★ 市场调研前置的落点：流水线**启动时**取一次，塞进 {@link PipelineContext#marketContext()}，
     * 由 {@link RequestFactory#build} 在 SCRIPT 阶段写进 {@link StageRequest#MARKET_CONTEXT_KEY}。
     *
     * <p>三条纪律：
     * <ol>
     *   <li><b>只对 SCRIPT 注入</b>：后续阶段（分镜/图像/视频）的提示词由剧本驱动，
     *       再塞市场信息只会挤占预算、甚至污染画面描述。</li>
     *   <li><b>无数据就不放这个键</b>：插件读到 null 才知道"本次确实没有市场参考"，
     *       而不是收到一段空话。</li>
     *   <li><b>取偏好失败绝不阻断生产</b>：市场调研是**增值**环节，数据库里没有快照、
     *       或雷达算挂了，剧本照样要能生成 —— 所以整段用 try/catch 兜住，只记日志。</li>
     * </ol>
     */
    private String marketContextOrNull(String projectId) {
        try {
            Map<String, Object> brief = marketRadar.preferenceBrief();
            if (!Boolean.TRUE.equals(brief.get("available"))) {
                return null;
            }
            Object text = brief.get("text");
            return text == null || String.valueOf(text).isBlank() ? null : String.valueOf(text);
        } catch (RuntimeException e) {
            log.warn("[pipeline] 项目 {} 取市场偏好失败（已忽略，不影响生成）: {}",
                    projectId, e.getMessage());
            return null;
        }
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
            // ★ 终态必须清进度快照 —— 否则 /api/dramas/{id}/progress 会永久返回
            //   hasProgress=true + 上一轮的陈旧 items + 一直涨的 elapsedMs，
            //   而消费方按注释"判有没有在跑请用 hasProgress"就会把已失败的项目当成在跑。
            //   同理也避免 snapshots/lastFlush 按历史项目数无界增长（删项目时另有清理）。
            progress.clear(projectId);
        });
    }

    /** 余额不足停机：**不是** FAILED —— 充值后可从失败阶段续跑。 */
    public void suspendForCredits(String projectId, StageKey stage, long balance, long required) {
        projectRepo.findById(projectId).ifPresent(p -> {
            p.setStatus(DramaProject.Status.SUSPENDED_INSUFFICIENT_CREDITS);
            p.setLastError("阶段 [" + stage.displayName() + "] 未启动：积分余额不足（" + balance
                    + " < 门槛 " + required + "），产线已停机：请充值或由管理员发放积分，余额恢复后从失败阶段重试即可续跑");
            projectRepo.save(p);
            // 同上：停机也不是"在跑"。续跑所需信息来自 status/lastCompletedStage，不依赖进度快照。
            progress.clear(projectId);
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
