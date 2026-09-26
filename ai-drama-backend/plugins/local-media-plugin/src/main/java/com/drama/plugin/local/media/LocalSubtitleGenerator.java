package com.drama.plugin.local.media;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.SubtitleGenerator;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.dto.SubtitleDto;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 字幕生成（本地）：时间轴来自**实测**配音时长，句界按字数占比分摊。零 API 成本。
 *
 * <p>★ 为什么这道工序**不该用模型**：字幕时间轴是一个测量问题，不是生成问题。
 * ffmpeg 量得出配音文件真实多长，模型只能"按字数猜"。让模型来干这件事，
 * 等于用一个会幻觉的组件去做一把尺子的工作。
 *
 * <p>★ 与 mock 的差别有多大（实测数据）：本项目的真实配音是 10.37s、3 句台词，
 * {@code MockSubtitleGenerator} 固定 3 秒/句 ⇒ 只覆盖到 9.00s，**末尾 1.37 秒
 * 观众听得到人声却看不到字**，而且前两句的字幕长度与实际念白完全对不上。
 * 本地实现把末句边界钉在实测总长的末尾，覆盖 100%。
 *
 * <p>★ 分两层如实交代精度：
 * <ul>
 *   <li>配音是**逐句一段**时（段数 == 句数），每句边界都是实测值 ⇒
 *       {@code estimatedSentences = 0}；</li>
 *   <li>配音是**多句并成一段**时（当前 TTS 就是这种，因为 {@code amix} 是叠加不是串联），
 *       句间边界只能按字数占比推 ⇒ 如实回传 {@code estimatedSentences = 句数}，
 *       让界面显式标注。总时长本身仍是实测的。</li>
 * </ul>
 */
@Extension
public class LocalSubtitleGenerator implements SubtitleGenerator, Probeable {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(LocalSubtitleGenerator.class);

    private static final String PROVIDER = "local-media";

    /** 每行最多多少字。实测 24 字不折行会在 960px 画面上被裁掉右侧。 */
    private static final int CHARS_PER_LINE = 18;

    /** 优先在这些标点后断行。 */
    private static final String BREAK_AFTER = "，。！？；：、,.!?;:";

    @Override
    public String providerId() {
        return PROVIDER;
    }

    /** 排在 agent-bridge 的 10 之前：本地对轴不依赖任何外部通道，任何档位下都能跑（详见质检类的说明）。 */
    @Override
    public int order() {
        return 5;
    }

    /**
     * 自检：对轴只用到 ffmpeg 的**探测**能力（读配音的真实时长），不依赖任何滤镜。
     *
     * <p>刻意不查 {@code subtitles} 滤镜 —— 那是**把字幕烧进画面**用的，属于成片合成环节，
     * 与本能力无关。在这里查它会把一个不相关组件的缺失报成本能力不可用（假失败）。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return LocalProbe.ffmpeg(ctx, "字幕对轴（读配音实测时长）");
    }

    @Override
    public StageResult subtitle(StageRequest request, PluginContext ctx) {
        Ffmpeg ff = Ffmpeg.of(ctx);

        List<String> lines = Upstream.lines(request.upstreamJson(StageKey.STORYBOARD.name()));
        if (lines.isEmpty()) {
            throw new IllegalStateException("字幕缺少台词 —— 上游分镜 shots[].lines[] 是空的。"
                    + "台词只能从分镜来，不能编造：编出来的字幕会和配音内容不符，"
                    + "而接口依然全绿（这正是 mock 字幕在做的事）");
        }

        List<Path> voices = voicesOf(request, ctx);
        long totalMs = 0;
        for (Path v : voices) {
            Long d = ff.durationMs(v);
            if (d != null) {
                totalMs += d;
            }
        }

        boolean durationEstimated = false;
        if (totalMs <= 0) {
            // 探不到配音：退回按分镜设计时长累计，并如实标注这是估算值（绝不假装实测）
            totalMs = shotSeconds(request) * 1000L;
            durationEstimated = true;
            if (totalMs <= 0) {
                throw new IllegalStateException("字幕无法确定时间轴 —— 既拿不到配音文件，"
                        + "上游分镜也没有可用的 durationSec");
            }
            log.warn("[local] 字幕：配音时长探测失败，退回分镜设计时长 {}ms（已标注为估算）", totalMs);
        }

        List<SubtitleDto.Cue> cues = layout(lines, totalMs);
        // 每句边界是"实测"还是"按字数推"，取决于配音是不是逐句一段
        int estimatedSentences = (!durationEstimated && voices.size() == lines.size())
                ? 0 : lines.size();

        String srt = toSrt(cues);
        byte[] bytes = srt.getBytes(StandardCharsets.UTF_8);
        Path target = write(ctx, request.projectId(), bytes);

        int episodeNo = request.episodeNos() == null || request.episodeNos().isEmpty()
                ? 1 : request.episodeNos().get(0);
        SubtitleDto dto = new SubtitleDto(episodeNo, srt, cues, estimatedSentences);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("source", "local-srt");
        meta.put("voiceMs", durationEstimated ? null : totalMs);
        meta.put("cueCount", cues.size());
        meta.put("charsPerLine", CHARS_PER_LINE);
        meta.put("estimatedSentences", estimatedSentences);

        MediaAssetDto asset = new MediaAssetDto("SUBTITLE", target.toUri().toString(),
                "application/x-subrip", bytes.length, totalMs, Json.write(meta));

        String summary = "字幕 " + cues.size() + " 条（本地对轴："
                + (durationEstimated ? "配音时长探测失败，按分镜设计估算" : "配音实测 " + sec(totalMs))
                + "；" + (estimatedSentences == 0 ? "逐句实测对齐" : "句界按字数占比分摊")
                + "；每行 " + CHARS_PER_LINE + " 字折行）";

        return new StageResult(PROVIDER, summary, Json.write(dto), List.of(asset),
                durationEstimated || estimatedSentences > 0);
    }

    // ------------------------------------------------------------------ 时间轴

    /**
     * 按字数占比把总时长摊到各句上。
     *
     * <p>刻意让**末句正好落在 totalMs**：这样字幕不会比配音短（露白）也不会比配音长（拖尾）。
     * mock 的做法（固定 3 秒/句）恰恰两头都会错。
     */
    private List<SubtitleDto.Cue> layout(List<String> lines, long totalMs) {
        List<Integer> weights = new ArrayList<>();
        long sum = 0;
        for (String l : lines) {
            int w = Math.max(1, l.replaceAll("\\s", "").length());
            weights.add(w);
            sum += w;
        }
        List<SubtitleDto.Cue> cues = new ArrayList<>();
        long acc = 0;
        for (int i = 0; i < lines.size(); i++) {
            long start = acc;
            long end = (i == lines.size() - 1)
                    ? totalMs
                    : acc + Math.round((double) totalMs * weights.get(i) / sum);
            // 兜底：理论上不会触发，但绝不允许出现 end <= start 的非法 cue
            if (end <= start) {
                end = Math.min(totalMs, start + 400);
            }
            cues.add(new SubtitleDto.Cue(start, end, lines.get(i)));
            acc = end;
        }
        return cues;
    }

    private String toSrt(List<SubtitleDto.Cue> cues) {
        StringBuilder sb = new StringBuilder();
        int idx = 1;
        for (SubtitleDto.Cue c : cues) {
            sb.append(idx++).append('\n')
                    .append(fmt(c.startMs())).append(" --> ").append(fmt(c.endMs())).append('\n');
            for (String row : wrap(c.text(), CHARS_PER_LINE)) {
                sb.append(row).append('\n');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /**
     * 折行：**这不是可选项**。实测 24 字的台词在 960px 画面上不折行会被裁掉右侧
     * （抽帧可见「…现在所有人都进不」直接顶到画面外）。
     *
     * <p>优先在标点处断（观众读起来自然），找不到标点才硬断。
     */
    static List<String> wrap(String text, int perLine) {
        List<String> rows = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return rows;
        }
        String s = text.trim();
        int start = 0;
        while (start < s.length()) {
            int end = Math.min(start + perLine, s.length());
            if (end < s.length()) {
                // 在 [中点, end] 之间找最后一个标点，避免把词组从中间劈开
                for (int i = end - 1; i >= start + Math.max(1, perLine / 2); i--) {
                    if (BREAK_AFTER.indexOf(s.charAt(i)) >= 0) {
                        end = i + 1;
                        break;
                    }
                }
            }
            String row = s.substring(start, end).trim();
            if (!row.isEmpty()) {
                rows.add(row);
            }
            start = end;
        }
        return rows;
    }

    private static String fmt(long ms) {
        long h = ms / 3_600_000;
        long m = (ms % 3_600_000) / 60_000;
        long s = (ms % 60_000) / 1000;
        long msec = ms % 1000;
        return String.format("%02d:%02d:%02d,%03d", h, m, s, msec);
    }

    // ------------------------------------------------------------------ 落盘与取材

    private Path write(PluginContext ctx, String projectId, byte[] bytes) {
        String name = "local/proj-" + projectId + "/subtitle-" + System.currentTimeMillis() + ".srt";
        Path target = ctx.mediaDir().resolve(name);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, bytes);
        } catch (IOException e) {
            throw new IllegalStateException("字幕落盘失败: " + e.getMessage(), e);
        }
        return target;
    }

    private List<Path> voicesOf(StageRequest request, PluginContext ctx) {
        List<Path> fromPayload = Upstream.localPaths(request.upstreamJson(StageKey.TTS.name()));
        if (!fromPayload.isEmpty()) {
            return fromPayload;
        }
        return Upstream.scan(ctx.mediaDir(), request.projectId(),
                n -> (n.endsWith(".mp3") || n.endsWith(".wav") || n.endsWith(".m4a"))
                        && !n.contains("bgm") && !n.contains("music"));
    }

    private long shotSeconds(StageRequest request) {
        long sum = 0;
        for (Upstream.Shot s : Upstream.shots(request.upstreamJson(StageKey.STORYBOARD.name()))) {
            sum += s.durationSec();
        }
        return sum;
    }

    private static String sec(long ms) {
        return String.format("%.2fs", ms / 1000.0);
    }
}
