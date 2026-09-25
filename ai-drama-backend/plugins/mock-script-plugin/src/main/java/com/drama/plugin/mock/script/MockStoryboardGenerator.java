package com.drama.plugin.mock.script;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.StoryboardGenerator;
import com.drama.plugin.api.dto.DramaSpec;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.dto.StoryboardDto;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.List;

/**
 * 分镜生成（mock）。
 *
 * <p>把每一场拆成 2 个镜头，每个镜头带 imagePrompt（喂文生图）与 motionPrompt（喂图生视频）。
 * 镜头时长固定 3 秒——**这不是"估算"**：mock 出来的视频本来就是 3 秒占位，
 * 所以 {@code estimated=false} 是诚实的。真正需要标注估算的是"字幕按字数推时长"那种。
 */
@Extension
public class MockStoryboardGenerator implements StoryboardGenerator {

    private static final int SHOT_SECONDS = 3;

    @Override
    public String providerId() {
        return "mock-script";
    }

    @Override
    public int order() {
        return 900;
    }

    @Override
    public StageResult storyboard(StageRequest request, PluginContext ctx) {
        DramaSpec spec = request.spec();
        int episodeCount = Math.max(1, spec == null ? 1 : spec.episodeCount());
        int scenesPerEpisode = Math.max(1, spec == null ? 3 : spec.scenesPerEpisode());

        ctx.progress().report(StageKey.STORYBOARD, "正在拆分分镜（mock）");

        List<StoryboardDto.EpisodeStoryboard> episodes = new ArrayList<>();
        int shots = 0;
        for (int ep = 1; ep <= episodeCount; ep++) {
            List<StoryboardDto.Shot> list = new ArrayList<>();
            for (int sc = 1; sc <= scenesPerEpisode; sc++) {
                for (int shot = 1; shot <= 2; shot++) {
                    list.add(new StoryboardDto.Shot(
                            sc, shot,
                            "电影感构图，场景 " + sc + " 镜头 " + shot + "，中景，柔和顶光",
                            shot == 1 ? "缓慢推近，人物轻微转头" : "轻微横摇，背景虚化",
                            SHOT_SECONDS,
                            List.of("第 " + ep + " 集第 " + sc + " 场第 " + shot + " 镜台词"),
                            shot == 1 ? "紧张" : "平缓"));
                    shots++;
                }
            }
            episodes.add(new StoryboardDto.EpisodeStoryboard(ep, list));
        }

        return new StageResult("mock-script",
                "分镜 " + shots + " 个镜头（每镜 " + SHOT_SECONDS + "s，mock）",
                Json.write(new StoryboardDto(episodes)), List.of(), false);
    }
}
