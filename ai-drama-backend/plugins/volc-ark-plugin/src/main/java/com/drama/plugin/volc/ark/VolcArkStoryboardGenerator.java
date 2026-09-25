package com.drama.plugin.volc.ark;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.StoryboardGenerator;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.dto.StoryboardDto;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 分镜生成（火山方舟）。 */
@Extension
public class VolcArkStoryboardGenerator implements StoryboardGenerator {

    @Override
    public String providerId() {
        return "volc-ark";
    }

    @Override
    public int order() {
        return 200;
    }

    @Override
    public StageResult storyboard(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.STORYBOARD, "volc-ark 正在拆分分镜");

        String scriptJson = request.upstreamJson("SCRIPT");
        if (scriptJson == null || scriptJson.isBlank()) {
            throw new IllegalStateException("分镜缺少上游剧本（SCRIPT 阶段产出为空）");
        }

        String system = """
                你是短剧分镜师。严格输出 JSON：
                {"episodes":[{"episodeNo":1,"shots":[{"sceneNo":1,"shotNo":1,
                  "imagePrompt":"首帧提示词","motionPrompt":"运镜提示词","durationSec":3,
                  "lines":["该镜头台词"],"mood":""}]}]}
                每场戏 2~4 镜；durationSec 取 2~5 的整数；每个镜头必须给出 lines。
                """;
        String user = "请基于以下剧本拆分分镜：\n" + truncate(scriptJson, 12000);

        String raw = VolcArkLlm.chat(ctx, system, user);
        Map<String, Object> root = Json.readObject(VolcArkJson.extractObject(raw));
        if (root == null) {
            throw new IllegalStateException("volc-ark 分镜输出不是合法 JSON");
        }

        List<StoryboardDto.EpisodeStoryboard> episodes = parse(root);
        if (episodes.isEmpty()) {
            throw new IllegalStateException("volc-ark 未产出任何分镜");
        }

        int shots = episodes.stream().mapToInt(e -> e.shots().size()).sum();
        int missingLines = episodes.stream()
                .flatMap(e -> e.shots().stream())
                .mapToInt(s -> s.lines() == null || s.lines().isEmpty() ? 1 : 0)
                .sum();

        String summary = "分镜 " + episodes.size() + " 集 / " + shots + " 个镜头（volc-ark）";
        if (missingLines > 0) {
            summary += "；其中 " + missingLines + " 个镜头无台词（TTS 将跳过）";
        }

        return new StageResult("volc-ark", summary,
                Json.write(new StoryboardDto(episodes)), List.of(), false);
    }

    @SuppressWarnings("unchecked")
    private List<StoryboardDto.EpisodeStoryboard> parse(Map<String, Object> root) {
        Object epsObj = root.get("episodes");
        if (!(epsObj instanceof List)) {
            throw new IllegalStateException("volc-ark 分镜缺少 episodes 数组");
        }
        List<StoryboardDto.EpisodeStoryboard> episodes = new ArrayList<>();
        int epIdx = 1;
        for (Object e : (List<Object>) epsObj) {
            Map<String, Object> em = VolcArkJson.objectOf(e);
            int epNo = VolcArkJson.intOf(em.get("episodeNo"), epIdx);

            List<StoryboardDto.Shot> shots = new ArrayList<>();
            Object shotsObj = em.get("shots");
            if (shotsObj instanceof List) {
                int si = 1;
                for (Object s : (List<Object>) shotsObj) {
                    Map<String, Object> sm = VolcArkJson.objectOf(s);
                    int dur = VolcArkJson.intOf(sm.get("durationSec"), 3);
                    shots.add(new StoryboardDto.Shot(
                            VolcArkJson.intOf(sm.get("sceneNo"), 1),
                            VolcArkJson.intOf(sm.get("shotNo"), si++),
                            VolcArkJson.str(sm.get("imagePrompt"), "电影感构图，中景"),
                            VolcArkJson.str(sm.get("motionPrompt"), "缓慢推近"),
                            Math.max(2, Math.min(dur, 5)),
                            VolcArkJson.strings(sm.get("lines")),
                            VolcArkJson.str(sm.get("mood"), "平缓")));
                }
            }
            episodes.add(new StoryboardDto.EpisodeStoryboard(epNo, shots));
            epIdx++;
        }
        return episodes;
    }

    private String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
