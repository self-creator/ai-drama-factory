package com.drama.plugin.mock.media;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.SubtitleGenerator;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.dto.SubtitleDto;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.List;

/**
 * 字幕生成（mock）。
 *
 * <p>时间轴按固定 3 秒/句排布，并如实回传。这里 {@code estimated=false} 是**准确**的：
 * mock 的配音产物确实是 1 秒、mock 视频确实是 3 秒，所以 3 秒一句与产物是自洽的。
 *
 * <p>★ 真正会出问题的是真实 provider 在拿不到实测时长时"按字数估算"——
 * 那种情况必须把 {@code estimatedSentences > 0} 如实回传，让界面显式标注
 * "N 句为估算"。复盘 §1.3 的事故就是估算值被当成了实测值。
 */
@Extension
public class MockSubtitleGenerator implements SubtitleGenerator {

    private static final long CUE_MS = 3000L;

    @Override
    public String providerId() {
        return "mock-media";
    }

    @Override
    public int order() {
        return 900;
    }

    @Override
    public StageResult subtitle(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.SUBTITLE, "正在生成字幕（mock）");

        int episodeNo = request.episodeNos() == null || request.episodeNos().isEmpty()
                ? 1 : request.episodeNos().get(0);

        List<SubtitleDto.Cue> cues = new ArrayList<>();
        StringBuilder srt = new StringBuilder();
        int idx = 1;
        for (int sc = 1; sc <= 3; sc++) {
            long start = (long) (sc - 1) * 2 * CUE_MS;
            long end = start + CUE_MS;
            String text = "第 " + sc + " 场：事情不能这样下去了。";
            cues.add(new SubtitleDto.Cue(start, end, text));
            srt.append(idx++).append('\n')
                    .append(fmt(start)).append(" --> ").append(fmt(end)).append('\n')
                    .append(text).append("\n\n");
        }

        SubtitleDto dto = new SubtitleDto(episodeNo, srt.toString(), cues, 0);
        return new StageResult("mock-media",
                "字幕 " + cues.size() + " 条（mock，无估算句）",
                Json.write(dto), List.of(), false);
    }

    private String fmt(long ms) {
        long h = ms / 3_600_000;
        long m = (ms % 3_600_000) / 60_000;
        long s = (ms % 60_000) / 1000;
        long msec = ms % 1000;
        return String.format("%02d:%02d:%02d,%03d", h, m, s, msec);
    }
}
