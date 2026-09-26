package com.drama.plugin.local.media;

import com.drama.plugin.api.BgmProvider;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * BGM 配乐（本地合成）。
 *
 * <p>★ 为什么这里**必须**本地做：硅基流动的模型目录有 98 条，音乐生成类是 **0 条**。
 * 这不是"模型没选全"，而是**能力类别在该平台上不存在** —— 所以"模型最全"对 BGM 完全无效，
 * 模型路线在这里是死的。价格目录里登记的名字其实早就写明了答案：{@code local/music-lib}。
 *
 * <p>★ 但它**不是配乐，也不假装是配乐**：本地用 ffmpeg 的 {@code sine} 叠一个三和弦长音
 * 作为**氛围底音**（按分镜的 mood 选大调 / 小调），没有任何旋律与节奏。
 * 摘要与 metaJson 里逐字写明"本地合成和弦垫，非曲库音乐"，界面据此如实展示。
 * 之所以坚持说清楚，是因为复盘 §1.3 的事故正是"mock 用 21 字节假 mp3 冒充配乐"——
 * 产物是真的（真 mp3、真能播），但**名字必须对得上它是什么**。
 *
 * <p>★ 另有开关 {@code drama.local.bgm.enabled}（默认开）。关掉即**显式返回 null**，
 * 沿用"宁可明确没有，不要静默假的"语义：宿主会据此清掉残留 URI 并显示"无 BGM"。
 */
@Extension
public class LocalBgmProvider implements BgmProvider, Probeable {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(LocalBgmProvider.class);

    private static final String PROVIDER = "local-media";

    /** 底音音量：刻意压低，它是背景垫不是主音轨。 */
    private static final double VOLUME = 0.16;

    /** 淡入淡出时长（秒），避免成片首尾出现"咔"的爆音。 */
    private static final double FADE_SEC = 1.2;

    @Override
    public String providerId() {
        return PROVIDER;
    }

    /** 排在 agent-bridge 的 10 之前：本地合成不依赖任何外部通道，任何档位下都能跑。 */
    @Override
    public int order() {
        return 5;
    }

    /**
     * 自检：BGM 只依赖 ffmpeg 的 {@code sine}（音源）与 {@code amix/Afade}（混音淡入淡出）。
     *
     * <p>被开关关掉时**不报 ok**：那不是"坏了"，但用户点测试就是想知道"这条路现在能不能走"，
     * 回一个绿色的"可用"是骗人。所以如实说不通，并给出怎么恢复。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        if (!enabled(ctx)) {
            return ProbeResult.fail("BGM 已被 drama.local.bgm.enabled=false 显式关闭，本档不会产出配乐",
                    "删掉该配置或设为 true 即可恢复");
        }
        return LocalProbe.ffmpeg(ctx, "BGM 和弦垫合成", "sine", "amix", "afade");
    }

    @Override
    public StageResult bgm(StageRequest request, PluginContext ctx) {
        if (!enabled(ctx)) {
            log.info("[local] BGM 已按 drama.local.bgm.enabled=false 关闭，明确返回 null");
            return null;
        }

        Ffmpeg ff = Ffmpeg.of(ctx);
        long targetMs = targetDurationMs(request, ctx, ff);
        if (targetMs < 1000) {
            // 定不出长度就不产 —— 不猜一个时长然后塞一段对不上的音频进去
            log.warn("[local] BGM 无法确定长度（上游没有可用媒体），明确返回 null");
            return null;
        }

        String mood = firstMood(request);
        double[] freqs = chordFor(mood);
        double sec = targetMs / 1000.0;
        double fade = Math.min(FADE_SEC, sec / 3.0);
        double fadeOutStart = Math.max(0, sec - fade);

        Path out = ctx.mediaDir().resolve("local/proj-" + request.projectId()
                + "/bgm-" + System.currentTimeMillis() + ".mp3");

        List<String> cmd = new ArrayList<>(ff.base("-loglevel", "error", "-y"));
        for (double f : freqs) {
            cmd.add("-f");
            cmd.add("lavfi");
            cmd.add("-i");
            cmd.add("sine=frequency=" + f + ":duration=" + String.format(java.util.Locale.ROOT, "%.3f", sec));
        }
        String filter = "[0:a][1:a][2:a]amix=inputs=3:duration=longest"
                + ",volume=" + VOLUME
                + ",afade=t=in:d=" + fmt(fade)
                + ",afade=t=out:st=" + fmt(fadeOutStart) + ":d=" + fmt(fade)
                + "[a]";
        cmd.add("-filter_complex");
        cmd.add(filter);
        cmd.add("-map");
        cmd.add("[a]");
        cmd.add("-c:a");
        cmd.add("libmp3lame");
        cmd.add("-b:a");
        cmd.add("128k");
        cmd.add("-ar");
        cmd.add("44100");
        cmd.add("-ac");
        cmd.add("1");
        cmd.add(out.toAbsolutePath().toString());

        try {
            Files.createDirectories(out.getParent());
        } catch (IOException e) {
            throw new IllegalStateException("BGM 输出目录创建失败: " + e.getMessage(), e);
        }

        Ffmpeg.Result r = ff.exec(cmd, 120);
        if (!r.ok()) {
            // 合成失败必须**判定阶段失败**，不能静默降级成"没有 BGM"
            throw new IllegalStateException("本地 BGM 合成失败（exit=" + r.exitCode() + "）：" + r.tail(6));
        }

        long size;
        Long actualMs = ff.durationMs(out);
        try {
            size = Files.size(out);
        } catch (IOException e) {
            size = 0;
        }
        if (size <= 0) {
            throw new IllegalStateException("本地 BGM 合成后文件为空: " + out);
        }

        String key = keyName(freqs);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("source", "local-synth");
        meta.put("kind", "chord-pad");
        meta.put("key", key);
        meta.put("mood", mood);
        meta.put("frequencies", List.of(freqs[0], freqs[1], freqs[2]));
        meta.put("note", "本地合成三和弦垫（非曲库音乐，无旋律与节奏）");

        MediaAssetDto asset = new MediaAssetDto("AUDIO_BGM", out.toUri().toString(),
                "audio/mpeg", size, actualMs, Json.write(meta));

        String summary = "BGM 1 段（本地合成三和弦垫 " + key + "，"
                + sec(actualMs) + "，" + kb(size) + "；非曲库音乐，仅作氛围底音）";

        return new StageResult(PROVIDER, summary,
                Json.write(Map.of("count", 1, "kind", "chord-pad", "key", key,
                        "uri", out.toUri().toString())),
                List.of(asset), false);
    }

    // ------------------------------------------------------------------ 内部

    private boolean enabled(PluginContext ctx) {
        String v = ctx.config("drama.local.bgm.enabled", "LOCAL_BGM_ENABLED", "true");
        return !"false".equalsIgnoreCase(v) && !"0".equals(v);
    }

    /**
     * 目标时长：以**视频总长**为准（成片长度由画面决定，COMPOSE 也是按视频时长封顶的）。
     * 没有视频才退回配音总长。
     */
    private long targetDurationMs(StageRequest request, PluginContext ctx, Ffmpeg ff) {
        long video = totalMs(videosOf(request, ctx), ff);
        if (video > 0) {
            return video;
        }
        return totalMs(voicesOf(request, ctx), ff);
    }

    private List<Path> videosOf(StageRequest request, PluginContext ctx) {
        List<Path> fromPayload = Upstream.localPaths(request.upstreamJson(StageKey.VIDEO.name()));
        List<Path> onlyVideo = onlyVideos(fromPayload);
        if (!onlyVideo.isEmpty()) {
            return onlyVideo;
        }
        return Upstream.scan(ctx.mediaDir(), request.projectId(),
                n -> n.endsWith(".mp4") && n.startsWith("video-"));
    }

    private List<Path> voicesOf(StageRequest request, PluginContext ctx) {
        List<Path> fromPayload = Upstream.localPaths(request.upstreamJson(StageKey.TTS.name()));
        List<Path> onlyVoice = onlyVoices(fromPayload);
        if (!onlyVoice.isEmpty()) {
            return onlyVoice;
        }
        return Upstream.scan(ctx.mediaDir(), request.projectId(),
                n -> n.endsWith(".mp3") && n.startsWith("voice-"));
    }

    /** payload 里可能混进图片等，按扩展名筛一遍。 */
    private List<Path> onlyVideos(List<Path> paths) {
        List<Path> out = new ArrayList<>();
        for (Path p : paths) {
            if (p.getFileName().toString().toLowerCase().endsWith(".mp4")) {
                out.add(p);
            }
        }
        return out;
    }

    private List<Path> onlyVoices(List<Path> paths) {
        List<Path> out = new ArrayList<>();
        for (Path p : paths) {
            String n = p.getFileName().toString().toLowerCase();
            if ((n.endsWith(".mp3") || n.endsWith(".wav")) && !n.contains("bgm")) {
                out.add(p);
            }
        }
        return out;
    }

    private long totalMs(List<Path> files, Ffmpeg ff) {
        long sum = 0;
        for (Path p : files) {
            Long d = ff.durationMs(p);
            if (d != null) {
                sum += d;
            }
        }
        return sum;
    }

    private String firstMood(StageRequest request) {
        List<Upstream.Shot> shots = Upstream.shots(request.upstreamJson(StageKey.STORYBOARD.name()));
        return shots.isEmpty() ? null : shots.get(0).mood();
    }

    /**
     * mood → 三和弦频点。只有"小调/大调/中性"三档 —— 刻意不加更多花活：
     * 输出本来就是没有旋律的长音垫，调性变化已是它所能承载的全部情绪信息。
     */
    private double[] chordFor(String mood) {
        String m = mood == null ? "" : mood;
        if (containsAny(m, "焦虑", "紧张", "悬疑", "压抑", "悲", "恐惧", "愤怒")) {
            return new double[]{220.00, 261.63, 329.63};   // A 小调 A3-C4-E4
        }
        if (containsAny(m, "坚定", "激昂", "热血", "爽", "振奋", "期待")) {
            return new double[]{261.63, 329.63, 392.00};   // C 大调 C4-E4-G4
        }
        return new double[]{174.61, 220.00, 261.63};        // F 大调 F3-A3-C4（温和中性）
    }

    private boolean containsAny(String s, String... keys) {
        for (String k : keys) {
            if (s.contains(k)) {
                return true;
            }
        }
        return false;
    }

    private String keyName(double[] f) {
        if (Math.abs(f[0] - 220.00) < 0.01) {
            return "A 小调";
        }
        if (Math.abs(f[0] - 261.63) < 0.01) {
            return "C 大调";
        }
        return "F 大调";
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.3f", v);
    }

    private static String sec(Long ms) {
        return ms == null ? "时长待探测" : String.format("%.2fs", ms / 1000.0);
    }

    private static String kb(long size) {
        return String.format("%.1fKB", size / 1024.0);
    }
}
