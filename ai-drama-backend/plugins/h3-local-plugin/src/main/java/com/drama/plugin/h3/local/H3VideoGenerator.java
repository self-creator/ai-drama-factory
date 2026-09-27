package com.drama.plugin.h3.local;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.VideoGenerator;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 图生视频（本机 MiniMax H3，**预演档**）。
 *
 * <p>★★ <b>定位：付费前的预演/抽检，不是正式出片。</b>
 * 实测（2026-09-26 的 23 条产物）：
 * <ul>
 *   <li>单段 15 秒中位 <b>37.6 分钟</b>（区间 2050–2920 秒），一集 3 分钟约 7.7 小时；</li>
 *   <li>输出 640×360，且一条 15 秒**内部由 17 个独立片段拼成**（{@code temporal.mode=segmented}），
 *       本机 README 自陈 <i>"can jump at internal boundaries"</i>、
 *       首尾参考只作用于最外侧段 —— 连续表演会在接缝处跳变；</li>
 *   <li>官方 2K 靠 API 侧超分模块，**不在开源权重里**。</li>
 * </ul>
 * ⇒ 它的价值是"花 0 元、约 38 分钟，先看一眼运镜/节奏/构图对不对"，
 * 而不是"替代硅基流动出正式镜头"。所以它在价格目录里被标成 <b>只可手动指定</b>。
 *
 * <p>★★ <b>本插件绝不实际触发生成，除非管线真的走到 VIDEO 工序且被显式指定。</b>
 * 实现上体现为三条：
 * <ol>
 *   <li>{@link #probe} 只做 {@code GET /api/jobs}（只读），<b>不提交任何任务</b>；</li>
 *   <li>{@link #video} 在提交前先查队列，<b>GPU 被别的任务占用时显式失败</b>，
 *       而不是排进队列干等几十分钟（H3 是单实例、显存独占）；</li>
 *   <li>默认只做**前 1 个镜头**（{@code max-shots=1}），避免误触一次就是七八个小时。</li>
 * </ol>
 *
 * <p>★ 关于首帧条件：H3 支持 {@code conditioning_mode=first} + {@code start_image_path}，
 * 但本机 README 提到上传/引用路径需**位于其 workspace 内**，而我们从未实测过跨目录路径。
 * 因此默认走**纯文本**（{@code use-first-frame=false}），需要时再开；
 * 开了之后摘要与元数据都会写明用的是哪种模式，不用猜。
 */
@Extension
public class H3VideoGenerator implements VideoGenerator, Probeable {

    private static final String PROVIDER_ID = "h3-local";

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    /**
     * order 刻意设得很大：baseline 选择时"order 最小者胜"，
     * 本插件不该在任何情况下抢到默认路由（它连自动选型都不参与）。
     */
    @Override
    public int order() {
        return 900;
    }

    /**
     * 自检：**只读**探 WebUI 可达性 + 报告队列忙闲。
     *
     * <p>绝不提交生成任务 —— 一次自检 38 分钟，比一次付费图生视频（2 元）贵得多。
     * 队列里有任务时**自检仍算通过**（服务是好的），但会在 detail 里说明"此刻提交会排队"，
     * 因为"能不能调通"和"排队要多久"是两个问题，混在一起会让人误判服务挂了。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        String base = H3Client.baseUrl(ctx);
        try {
            List<H3Client.JobInfo> jobs = new H3Client().jobs(ctx);
            List<H3Client.JobInfo> active = jobs.stream().filter(H3Client.JobInfo::active).toList();
            if (active.isEmpty()) {
                return ProbeResult.ok("H3 WebUI 可达且 GPU 空闲（" + base + "）",
                        "队列中 " + jobs.size() + " 条记录，无进行中任务");
            }
            return ProbeResult.ok("H3 WebUI 可达，但此刻 GPU 被占用（" + active.size() + " 个任务在跑）",
                    "进行中：" + active.get(0).describe()
                            + "；此时提交会排队（本插件默认直接失败而非排队，见 require-idle-gpu）");
        } catch (IOException e) {
            return ProbeResult.fail("H3 WebUI 不可达（" + base + "）：" + H3Client.describe(e),
                    "启动方式：在 D:\\soft\\MinimaxH3-ONNX 下运行其 WebUI（默认 127.0.0.1:7860）。"
                            + "若端口不同，用 -Ddrama.model.h3-local.base-url=<地址> 指定");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProbeResult.fail("自检被中断");
        }
    }

    @Override
    public StageResult video(StageRequest request, PluginContext ctx) {
        H3Client client = new H3Client();

        H3ShotView.Plan plan = H3ShotView.plan(request, ctx);
        int maxShotsBefore = H3ShotView.maxShots(ctx);
        int timeoutMin = intCfg(ctx, "timeout-min", "H3_TIMEOUT_MIN", 60);
        boolean useFirstFrame = boolCfg(ctx, "use-first-frame", "H3_USE_FIRST_FRAME", false);
        boolean requireIdleGpu = boolCfg(ctx, "require-idle-gpu", "H3_REQUIRE_IDLE_GPU", true);

        // ★ 提交前先确认 GPU 空闲。H3 单实例、显存独占，硬提交只会排队干等几十分钟，
        //   而排队期间的"没反应"无法与"卡死"区分 —— 这正是本项目最忌讳的静默。
        if (requireIdleGpu) {
            requireGpuIdle(client, ctx);
        }

        List<MediaAssetDto> assets = new ArrayList<>();
        List<Map<String, Object>> refs = new ArrayList<>();

        for (H3ShotView.Shot shot : plan.used()) {
            String prompt = promptOf(shot);
            String imagePath = useFirstFrame ? firstFramePath(request, shot) : null;

            ctx.progress().report(StageKey.VIDEO,
                    "本机 H3 正在生成 " + shot.label()
                            + "（360p 预演档，实测单段约 38 分钟；" 
                            + (imagePath != null ? "首帧条件" : "纯文本") + "）");

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("prompt", prompt);
            payload.put("steps", intCfg(ctx, "steps", "H3_STEPS", 1));
            payload.put("seed", intCfg(ctx, "seed", "H3_SEED", 2));
            payload.put("width", intCfg(ctx, "width", "H3_WIDTH", 640));
            payload.put("height", intCfg(ctx, "height", "H3_HEIGHT", 360));
            payload.put("duration_seconds", durCfg(ctx));
            if (imagePath != null) {
                payload.put("conditioning_mode", "first");
                payload.put("start_image_path", imagePath);
            }

            long started = System.currentTimeMillis();
            String jobId;
            try {
                jobId = client.submit(ctx, payload, java.time.Duration.ofMinutes(2));
            } catch (IOException e) {
                throw new IllegalStateException("本机 H3 提交失败（" + shot.label() + "）：" + H3Client.describe(e), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("本机 H3 提交被中断（" + shot.label() + "）", e);
            }

            H3Client.JobInfo done;
            try {
                done = client.awaitJob(ctx, jobId, timeoutMin, (job, waitedSec) ->
                        ctx.progress().report(StageKey.VIDEO,
                                shot.label() + " " + job.describe() + "（已等待 " + waitedSec + "s）",
                                0, waitedSec * 1000));
            } catch (IOException e) {
                throw new IllegalStateException("本机 H3 任务未成功（" + shot.label()
                        + ", job=" + jobId + "）：" + H3Client.describe(e), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("本机 H3 轮询被中断（" + shot.label() + "）", e);
            }

            if (!done.completed()) {
                throw new IllegalStateException("本机 H3 任务失败（" + shot.label() + ", job=" + jobId
                        + "）：" + done.status() + " " + nullSafe(done.message())
                        + "。本机已知失败模式含 ONNX Runtime 内存峰值崩溃（脚本侧的做法是冷却后重试），"
                        + "确认显存释放后可重试本阶段");
            }

            long waitedSec = (System.currentTimeMillis() - started) / 1000;
            String name = "h3-local/proj-" + request.projectId()
                    + "/video-e" + shot.episodeNo() + "s" + shot.sceneNo()
                    + "-shot" + shot.shotNo() + "-" + jobId + ".mp4";
            Path target;
            try {
                target = client.copyOutput(done, ctx.mediaDir(), name);
            } catch (IOException e) {
                throw new IllegalStateException("本机 H3 产物落盘失败（" + shot.label() + "）：" + H3Client.describe(e), e);
            }

            long size;
            try {
                size = Files.size(target);
            } catch (IOException e) {
                throw new IllegalStateException("读取本机 H3 产物大小失败：" + target, e);
            }

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("jobId", jobId);
            meta.put("provider", PROVIDER_ID);
            meta.put("profile", "360p-17f");
            meta.put("width", intCfg(ctx, "width", "H3_WIDTH", 640));
            meta.put("height", intCfg(ctx, "height", "H3_HEIGHT", 360));
            meta.put("steps", intCfg(ctx, "steps", "H3_STEPS", 1));
            meta.put("durationSeconds", durCfg(ctx));
            meta.put("conditioning", imagePath != null ? "first-frame" : "text-only");
            meta.put("usedFirstFrame", imagePath != null);
            meta.put("episodeNo", shot.episodeNo());
            meta.put("sceneNo", shot.sceneNo());
            meta.put("shotNo", shot.shotNo());
            meta.put("waitedSec", waitedSec);
            // ★ 让"这是预演档"在任何下游/审计场景里都一眼可见，不靠人记得
            meta.put("usage", "PREVIEW_ONLY");
            meta.put("usageNote", "本机 H3 360p 预演档：内部为分段拼接、接缝可能跳变，"
                    + "不可作为正式发布画质；正式出片请用付费 provider");

            assets.add(new MediaAssetDto("VIDEO", target.toUri().toString(), "video/mp4", size, null,
                    Json.write(meta)));
            refs.add(meta);
        }

        long totalBytes = assets.stream().mapToLong(MediaAssetDto::sizeBytes).sum();
        String summary = "预演片段 " + assets.size() + " 段（" + mb(totalBytes)
                + "，h3-local: 640x360 带原生音频，仅作预演，非发布画质）" + plan.note();

        return new StageResult(PROVIDER_ID, summary,
                Json.write(Map.of("count", assets.size(), "assets", refs,
                        "maxShotsConfig", maxShotsBefore, "previewOnly", true)),
                assets, false);
    }

    /**
     * GPU 占用检查：有任务在跑就**显式失败**。
     *
     * <p>为什么不做成"自动排队等待"：本地单段 38 分钟起步，若前面还压着别的项目的任务，
     * 等待时长完全不可预期；而"提交成功但几十分钟没有产出"在界面上与"卡死"无法区分。
     * 项目纪律是**显式失败优于静默等待**，所以默认直接失败并说清下一步。
     * 确有需要可用 {@code -Ddrama.model.h3-local.require-idle-gpu=false} 关闭该检查。
     */
    private void requireGpuIdle(H3Client client, PluginContext ctx) {
        List<H3Client.JobInfo> busy;
        try {
            busy = client.activeJobs(ctx);
        } catch (IOException e) {
            throw new IllegalStateException("提交前无法确认本机 H3 状态（"
                    + H3Client.baseUrl(ctx) + "）：" + H3Client.describe(e)
                    + "。若 WebUI 未启动，请先在 D:\\soft\\MinimaxH3-ONNX 下启动它；"
                    + "若确实希望跳过该检查，用 -Ddrama.model.h3-local.require-idle-gpu=false", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("提交前的 H3 状态检查被中断", e);
        }
        if (!busy.isEmpty()) {
            throw new IllegalStateException("本机 H3 此刻有 " + busy.size()
                    + " 个任务在用 GPU（" + busy.get(0).describe() + "）。"
                    + "H3 是单实例、显存独占，提交只会排队干等几十分钟 —— "
                    + "按项目纪律这里显式失败，而不是让你对着「无响应」猜。"
                    + "等它跑完再重试；或确实要排队，用 -Ddrama.model.h3-local.require-idle-gpu=false");
        }
    }

    /** 提示词：运镜优先，缺了就用画面描述。两者都没有才失败——不许凭空编。 */
    private String promptOf(H3ShotView.Shot shot) {
        String motion = shot.motionPrompt();
        String image = shot.imagePrompt();
        if (motion != null && !motion.isBlank()) {
            return image != null && !image.isBlank() ? image.strip() + "，" + motion.strip() : motion.strip();
        }
        if (image != null && !image.isBlank()) {
            return image.strip();
        }
        throw new IllegalStateException(shot.label()
                + " 既没有 motionPrompt 也没有 imagePrompt——H3 的提示词只能来自分镜，不能凭空编");
    }

    /**
     * 取该镜头的首帧图**本地绝对路径**（H3 与宿主同机，可直接引用文件系统路径）。
     *
     * <p>取不到就返回 {@code null} 并退纯文本 —— 不失败，因为纯文本是合法的降级路径；
     * 但调用方会把 {@code conditioning} 与 {@code usedFirstFrame} 写进元数据，降级不会被藏起来。
     */
    private String firstFramePath(StageRequest request, H3ShotView.Shot shot) {
        String json = request.upstreamJson(StageKey.IMAGE.name());
        if (json == null || json.isBlank()) {
            return null;
        }
        Map<String, Object> root = Json.readObject(json);
        if (root == null || !(root.get("assets") instanceof List<?> list)) {
            return null;
        }
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> raw)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) raw;
            if (intOf(m.get("shotNo"), -1) != shot.shotNo()) {
                continue;
            }
            String uri = H3Client.str(m.get("uri"));
            if (uri == null || !uri.startsWith("file:")) {
                continue;
            }
            try {
                Path p = Path.of(URI.create(uri));
                if (Files.isRegularFile(p)) {
                    return p.toAbsolutePath().toString();
                }
            } catch (RuntimeException ignored) {
                // 路径非法就继续找下一个；退纯文本比在这里炸掉更合适
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 配置

    private int intCfg(PluginContext ctx, String key, String env, int def) {
        String raw = ctx.config("drama.model.h3-local." + key, env, String.valueOf(def));
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private double durCfg(PluginContext ctx) {
        String raw = ctx.config("drama.model.h3-local.duration-sec", "H3_DURATION_SEC", "15");
        try {
            double v = Double.parseDouble(raw.trim());
            // H3 单次上限 15 秒（超出部分靠链式续帧，那是后续 LONG_DIRECT 模式的事）
            return Math.max(1.0, Math.min(15.0, v));
        } catch (NumberFormatException e) {
            return 15.0;
        }
    }

    private boolean boolCfg(PluginContext ctx, String key, String env, boolean def) {
        String raw = ctx.config("drama.model.h3-local." + key, env, String.valueOf(def));
        return "true".equalsIgnoreCase(raw.trim()) || "1".equals(raw.trim());
    }

    private int intOf(Object o, int fallback) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        if (o == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private String nullSafe(String s) {
        return s == null || s.isBlank() ? "(无错误信息)" : s;
    }

    private String mb(long size) {
        return String.format("%.2fMB", size / 1024.0 / 1024.0);
    }
}
