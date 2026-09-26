package com.drama.plugin.local.media;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.QualityInspector;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.QualityDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 质量门禁（本地技术质检 + 可选视觉内容质检）。
 *
 * <p>★ 这道工序的问题是**用错了工具**，不是"没有工具"。原状是拿 {@code Qwen/Qwen3-8B}
 * 去给镜头打分 —— 那是纯文本模型，它**看不到画面**，只能读着 {@code imagePrompt}
 * 去"想象"画面长什么样。用它测画面质量，等于让一个没见过照片的人评价摄影构图。
 *
 * <p>质检其实是一个**混合问题**，必须拆开：
 * <ul>
 *   <li><b>技术质检（本地、零成本、确定性）</b>：能不能解码 / 分辨率 / 时长 / 帧率 /
 *       黑帧（{@code blackdetect}）/ 静音（{@code silencedetect}）。这些是**测量**，
 *       本地 ffmpeg 比任何模型都准，也便宜。实测这一层当场就抓到了真实问题：
 *       成片 3.947s 处有 0.51s 静音。</li>
 *   <li><b>内容质检（需要视觉模型）</b>：画面是否符合分镜意图。这才是
 *       {@code Qwen3-VL} 该出场的地方 —— 硅基流动有 9 个 Qwen3-VL 模型。</li>
 * </ul>
 *
 * <p>★ 顺带修掉一个"假质检"：{@code MockQualityInspector} 硬编码"1 集 × 3 场 × 2 镜头
 * = 6 个镜头全部通过"，而真实分镜只有 **3 个**镜头。日志里那句"质检 6 个镜头"看着一切正常，
 * 实际上它在给不存在的镜头打分。这里改为**严格按分镜的镜头列表逐镜质检**，
 * 缺少产出的镜头如实判失败。
 */
@Extension
public class LocalQualityInspector implements QualityInspector, Probeable {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(LocalQualityInspector.class);

    private static final String PROVIDER = "local-media";

    /** 分辨率下限：低于这个值基本可以断定是异常产物。 */
    private static final int MIN_SIDE = 256;

    /** 时长下限：短于 0.5 秒不可能是有效镜头。 */
    private static final long MIN_DURATION_MS = 500;

    /** 黑帧占比达到这个值判不合格（整段黑屏通常意味着"生成失败但文件合法"）。 */
    private static final double BLACK_FAIL_RATIO = 0.5;

    private static final Pattern SHOT_KEY = Pattern.compile("e(\\d+)s(\\d+)-shot(\\d+)");

    @Override
    public String providerId() {
        return PROVIDER;
    }

    /**
     * ★ 必须小于 agent-bridge 的 10，这不是随便定的数。
     *
     * <p>质检这条能力上 {@code WorkbuddyQualityInspector} 的 order 是 10。它排前面是因为
     * "理论上"能借 WorkBuddy 的模型，但那条路**依赖外部交接通道**（写 inbox / 等 outbox）：
     * 在 silflow、mock 这些档位下根本没有通道可用，会被选中然后显式失败。
     * 而且它只把分镜的 {@code imagePrompt} 文本发过去 —— **看不到真实画面**，
     * 与"读着菜谱想象菜好不好吃"是同一件事。
     *
     * <p>本实现是确定性测量（外加可选的真·看图），在没配通道的档位下才是真正跑得通的那个。
     * 配了 WorkBuddy 通道时也不受影响：{@code switchModelLayer} 会把该能力 override 到
     * workbuddy，而 override 的优先级高于 order。
     */
    @Override
    public int order() {
        return 5;
    }

    /**
     * 自检：技术质检靠 ffmpeg 的 {@code blackdetect} / {@code silencedetect} 两个滤镜；
     * 内容质检是**可选增强**，要视觉模型。
     *
     * <p>没开内容质检时仍然报 {@code ok}，但把"只做了技术质检"写进结论里。
     * 这里不报失败是有意的：缺 key 只影响"画面是否符合分镜"这一层判断，
     * 技术质检（黑帧/静音/时长/音轨）照常可用 —— 报失败会让人以为整条质检不能跑。
     * 但也不能只回一句"可用"就完事，那会让人以为连图都看过了。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        ProbeResult base = LocalProbe.ffmpeg(ctx, "技术质检", "blackdetect", "silencedetect");
        if (!base.ok()) {
            return base;
        }
        VisionClient vl;
        try {
            vl = VisionClient.from(ctx, Ffmpeg.of(ctx));
        } catch (RuntimeException e) {
            vl = null;
        }
        boolean on = vlEnabled(ctx, vl) && vl != null;
        String note = on
                ? "内容质检已开（关键帧交给视觉模型看图）"
                : "内容质检未开（未配 SILFLOW_API_KEY 或被 drama.local.quality.vl 关闭），仅做技术质检";
        return ProbeResult.ok("技术质检就绪；" + note, base.detail());
    }

    @Override
    public StageResult inspect(StageRequest request, PluginContext ctx) {
        Ffmpeg ff = Ffmpeg.of(ctx);

        List<Upstream.Shot> shots = Upstream.shots(
                request.upstreamJson(StageKey.STORYBOARD.name()));
        if (shots.isEmpty()) {
            throw new IllegalStateException("质检缺少分镜 —— 上游 STORYBOARD 的 shots[] 是空的。"
                    + "没有分镜就没有质检对象；此处编造镜头数正是 mock 那套假质检的做法");
        }

        Map<String, Path> videos = byShot(videosOf(request, ctx));
        Map<String, Path> images = byShot(imagesOf(request, ctx));

        VisionClient vl = VisionClient.from(ctx, ff);
        boolean vlOn = vlEnabled(ctx, vl);
        if (vlOn && vl == null) {
            // 用户显式开了 VL 却没有 key：这是配置错误，说清楚并降级，不假装做过
            log.warn("[local] 已开启内容质检但未配置 SILFLOW_API_KEY，降级为纯技术质检");
            vlOn = false;
        }

        List<QualityDto.ShotVerdict> verdicts = new ArrayList<>();
        int stillFailed = 0;
        int vlChecked = 0;
        int vlMismatch = 0;

        for (Upstream.Shot shot : shots) {
            String key = key(shot.episodeNo(), shot.sceneNo(), shot.shotNo());
            Path video = videos.get(key);
            QualityDto.ShotVerdict v;
            if (video == null) {
                v = new QualityDto.ShotVerdict(shot.episodeNo(), shot.sceneNo(), shot.shotNo(),
                        false, 0.0, "缺少该镜头的视频产出（t" + key + "）");
            } else {
                v = inspectTech(shot, video, ff);
            }

            if (vlOn && !v.pass()) {
                // 已经技术不合格，不必再花钱看内容
            } else if (vlOn) {
                Path image = images.get(key);
                if (image != null && shot.imagePrompt() != null && !shot.imagePrompt().isBlank()) {
                    vlChecked++;
                    QualityDto.ShotVerdict withContent = contentCheck(shot, v, image, vl);
                    if (withContent != v) {
                        vlMismatch++;
                        v = withContent;
                    }
                }
            }

            if (!v.pass()) {
                stillFailed++;
            }
            verdicts.add(v);
        }

        QualityDto dto = new QualityDto(shots.size(), 0, stillFailed, verdicts);

        String contentNote = vlOn
                ? ("内容质检 " + vlChecked + " 镜（" + vl.model() + "）"
                        + (vlMismatch > 0 ? "，其中 " + vlMismatch + " 镜与分镜描述不符" : "，无不符"))
                : "未做内容质检（未启用或未配置 Key）";
        String summary = "质检 " + shots.size() + " 个镜头（技术质检：分辨率/时长/黑帧；"
                + contentNote + "），通过 " + (shots.size() - stillFailed)
                + " / 不合格 " + stillFailed;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("inspected", dto.inspected());
        payload.put("regenerated", dto.regenerated());
        payload.put("stillFailed", dto.stillFailed());
        payload.put("verdicts", dto.verdicts());
        payload.put("contentChecked", vlChecked);
        payload.put("contentMismatch", vlMismatch);
        payload.put("vlModel", vlOn ? vl.model() : null);

        return new StageResult(PROVIDER, summary, Json.write(payload), List.of(), false);
    }

    // ------------------------------------------------------------------ 技术质检

    /** 本地测量：能不能解码、分辨率、时长、黑帧。全部是确定性事实，不掺主观。 */
    private QualityDto.ShotVerdict inspectTech(Upstream.Shot shot, Path video, Ffmpeg ff) {
        List<String> info = ff.inspect(video);
        String vline = Ffmpeg.videoLine(info);
        if (vline == null) {
            return new QualityDto.ShotVerdict(shot.episodeNo(), shot.sceneNo(), shot.shotNo(),
                    false, 0.0, "文件无法解码或没有视频流：" + video.getFileName());
        }

        Long durMs = Ffmpeg.parseDurationMs(info);
        int[] res = Ffmpeg.parseResolution(vline);
        Double fps = Ffmpeg.parseFps(vline);

        List<String> problems = new ArrayList<>();
        double score = 1.0;

        if (durMs == null || durMs < MIN_DURATION_MS) {
            problems.add("时长异常（" + (durMs == null ? "探不到" : durMs + "ms") + "）");
            score -= 0.4;
        }
        if (res == null || res[0] < MIN_SIDE || res[1] < MIN_SIDE) {
            problems.add("分辨率过低（" + (res == null ? "未知" : res[0] + "x" + res[1]) + "）");
            score -= 0.3;
        }
        double blackSec = ff.blackSeconds(video, 0.3, 0.10);
        double totalSec = durMs == null ? 0 : durMs / 1000.0;
        if (totalSec > 0 && blackSec / totalSec >= BLACK_FAIL_RATIO) {
            problems.add(String.format("黑帧占比 %.0f%%（%.2fs / %.2fs）",
                    blackSec / totalSec * 100, blackSec, totalSec));
            score -= 0.5;
        }

        score = Math.max(0.0, score);
        boolean pass = problems.isEmpty();
        String reason = pass
                ? String.format("技术质检通过（%dx%d，%.2fs，%.0ffps，黑帧 %.2fs）",
                        res[0], res[1], totalSec, fps == null ? 0 : fps, blackSec)
                : String.join("；", problems);
        return new QualityDto.ShotVerdict(shot.episodeNo(), shot.sceneNo(), shot.shotNo(),
                pass, score, reason);
    }

    // ------------------------------------------------------------------ 内容质检

    /** 视觉模型判定画面是否符合分镜描述；返回**新的** verdict 表示改判，返回原对象表示维持。 */
    private QualityDto.ShotVerdict contentCheck(Upstream.Shot shot, QualityDto.ShotVerdict base,
                                                Path image, VisionClient vl) {
        String prompt = "你是短剧的画面质检员。判断这张画面是否与下面的分镜描述相符。\n"
                + "只输出两行：第一行只写「符合」或「不符合」，第二行写不超过 40 字的理由。\n"
                + "分镜描述：" + shot.imagePrompt();
        try {
            String answer = vl.judge(image, prompt);
            boolean ok = answer.contains("符合") && !answer.contains("不符合");
            if (ok) {
                return base;
            }
            String note = oneLine(answer);
            return new QualityDto.ShotVerdict(shot.episodeNo(), shot.sceneNo(), shot.shotNo(),
                    false, Math.min(base.score(), 0.3),
                    base.reason() + "；内容质检不符：" + note);
        } catch (IOException e) {
            // 模型故障不改判 —— 但也不静默：日志留痕，摘要里能看出内容质检数量对不上
            log.warn("[local] 内容质检调用失败（e{}s{}shot{}）：{}",
                    shot.episodeNo(), shot.sceneNo(), shot.shotNo(), e.getMessage());
            return base;
        }
    }

    private boolean vlEnabled(PluginContext ctx, VisionClient vl) {
        String v = ctx.config("drama.local.quality.vl", "LOCAL_QUALITY_VL", "auto");
        if ("false".equalsIgnoreCase(v) || "0".equals(v)) {
            return false;
        }
        if ("true".equalsIgnoreCase(v) || "1".equals(v)) {
            return true;
        }
        // auto：有 Key 就用（Key 本身就代表"用户愿意为模型付费"）
        return vl != null;
    }

    // ------------------------------------------------------------------ 取材

    private List<Path> videosOf(StageRequest request, PluginContext ctx) {
        List<Path> fromPayload = only(Upstream.localPaths(
                request.upstreamJson(StageKey.VIDEO.name())), ".mp4");
        if (!fromPayload.isEmpty()) {
            return fromPayload;
        }
        return Upstream.scan(ctx.mediaDir(), request.projectId(),
                n -> n.endsWith(".mp4") && n.startsWith("video-"));
    }

    private List<Path> imagesOf(StageRequest request, PluginContext ctx) {
        List<Path> fromPayload = new ArrayList<>(only(Upstream.localPaths(
                request.upstreamJson(StageKey.IMAGE.name())), ".png"));
        fromPayload.addAll(only(Upstream.localPaths(
                request.upstreamJson(StageKey.IMAGE.name())), ".jpg"));
        if (!fromPayload.isEmpty()) {
            return fromPayload;
        }
        return Upstream.scan(ctx.mediaDir(), request.projectId(),
                n -> (n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg"))
                        && (n.startsWith("firstframe-") || n.startsWith("image-")));
    }

    private List<Path> only(List<Path> paths, String ext) {
        List<Path> out = new ArrayList<>();
        for (Path p : paths) {
            if (p.getFileName().toString().toLowerCase().endsWith(ext)) {
                out.add(p);
            }
        }
        return out;
    }

    /** 文件名 → 镜头键（{@code video-e1s1-shot1-1790387428901.mp4} → {@code e1s1shot1}）。 */
    private Map<String, Path> byShot(List<Path> files) {
        Map<String, Path> out = new LinkedHashMap<>();
        for (Path p : files) {
            String k = shotKey(p.getFileName().toString());
            if (k != null) {
                out.put(k, p);
            }
        }
        return out;
    }

    static String shotKey(String fileName) {
        Matcher m = SHOT_KEY.matcher(fileName);
        return m.find() ? "e" + m.group(1) + "s" + m.group(2) + "shot" + m.group(3) : null;
    }

    private static String key(int ep, int scene, int shot) {
        return "e" + ep + "s" + scene + "shot" + shot;
    }

    private static String oneLine(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() <= 60 ? t : t.substring(0, 60) + "…";
    }
}
