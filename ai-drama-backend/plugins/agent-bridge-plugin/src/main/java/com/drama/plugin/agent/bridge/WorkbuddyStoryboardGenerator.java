package com.drama.plugin.agent.bridge;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.StoryboardGenerator;
import com.drama.plugin.api.dto.DramaSpec;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.List;
import java.util.Map;

/**
 * 分镜脚本（WorkBuddy 交接）。
 *
 * <p>分镜是"文字变成画面"的转换点：每个 shot 的 {@code imagePrompt} 直接喂文生图、
 * {@code motionPrompt} 直接喂图生视频。所以校验的重点不是字段齐不齐，
 * 而是**每个 shot 都必须有可用的提示词**——空提示词会让 IMAGE/VIDEO 阶段拿到一句空话。
 */
@Extension
public class WorkbuddyStoryboardGenerator implements StoryboardGenerator, Probeable {

    /**
     * 自检：探交接通道目录（inbox/outbox/archive）是否就绪可写。
     * 外部应答方是否在线**无法**在此确认 —— 见 BridgeProbe 的说明。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return BridgeProbe.check(ctx, "分镜脚本");
    }

    @Override
    public String providerId() {
        return AgentBridge.PROVIDER_ID;
    }

    @Override
    public int order() {
        return 10;
    }

    @Override
    public StageResult storyboard(StageRequest request, PluginContext ctx) {
        DramaSpec spec = request.spec();
        int epCount = Math.max(1, spec == null ? 1 : spec.episodeCount());
        int scenesPerEpisode = Math.max(1, spec == null ? 1 : spec.scenesPerEpisode());
        int minShots = epCount * scenesPerEpisode;

        String sys = """
                你是竖屏短剧的分镜师。只输出一个 JSON 对象，不要 markdown 围栏，不要解释。
                """;
        String user = """
                请为下面这部短剧拆解分镜。

                %s

                硬性要求：
                - episodes 数组长度必须**恰好是 %d**，每集 shots 至少要有对应场数的镜头
                  （本片共 %d 场，镜头总数不得少于 %d）
                - sceneNo 必须落在 1..%d，shotNo 在该场里从 1 连续编号
                - imagePrompt：**中文**，直接可喂文生图。写清景别（近景/中景/全景）、主体动作、
                  光线与氛围。不要写"如图所示"这类空话
                - motionPrompt：**中文**，描述镜头运动与主体动作，如"缓慢推近，人物转头看向窗外"
                - durationSec：整数秒，竖屏短剧建议 2-5
                - lines：该镜头要配的台词数组（没有台词给空数组，不要编）
                - mood：一个词
                """.formatted(BridgeSupport.specLine(request), epCount, minShots, minShots, scenesPerEpisode);

        String schema = """
                {"episodes":[{"episodeNo":1,"shots":[
                  {"sceneNo":1,"shotNo":1,"imagePrompt":"...","motionPrompt":"...",
                   "durationSec":3,"lines":["台词"],"mood":"紧张"}]}]}
                """;

        Map<String, Object> res = AgentBridge.handoff(ctx, new AgentBridge.BridgeCall(
                request.projectId(), "StoryboardGenerator", StageKey.STORYBOARD, "json-object",
                schema, sys, user, BridgeSupport.inputOf(request)));

        String payload = AgentBridge.payloadOf(res);
        int shots = validate(payload, epCount, scenesPerEpisode, minShots);

        return new StageResult(AgentBridge.PROVIDER_ID,
                AgentBridge.summaryOf(res, "分镜 " + shots + " 个镜头（WorkBuddy 交接）"),
                payload, List.of(), false);
    }

    private int validate(String payload, int epCount, int scenesPerEpisode, int minShots) {
        Map<String, Object> root;
        try {
            root = Json.readObject(payload);
        } catch (RuntimeException e) {
            throw new IllegalStateException("分镜产出不是 JSON 对象: " + e.getMessage(), e);
        }
        if (!(root.get("episodes") instanceof List<?> eps) || eps.isEmpty()) {
            throw new IllegalStateException("分镜产出缺少非空的 episodes 数组");
        }
        if (eps.size() != epCount) {
            throw new IllegalStateException("分镜集数不齐：期望 " + epCount + " 集，实得 " + eps.size() + " 集");
        }
        int shots = 0;
        for (Object e : eps) {
            // 拆成两个 if：`!(x instanceof T t) || cond` 里 t 在分支体内不是确定赋值，
            // 写在同一个条件里编译不过（且可读性更差）。
            if (!(e instanceof Map<?, ?> em)) {
                throw new IllegalStateException("episodes 里出现非对象元素");
            }
            if (!(em.get("shots") instanceof List<?> list)) {
                throw new IllegalStateException("分镜第 " + em.get("episodeNo") + " 集缺少 shots 数组");
            }
            for (Object s : list) {
                if (!(s instanceof Map<?, ?> sm)) {
                    throw new IllegalStateException("shots 里出现非对象元素");
                }
                String image = sm.get("imagePrompt") == null ? "" : String.valueOf(sm.get("imagePrompt")).trim();
                String motion = sm.get("motionPrompt") == null ? "" : String.valueOf(sm.get("motionPrompt")).trim();
                if (image.isEmpty()) {
                    throw new IllegalStateException("有镜头缺少 imagePrompt —— 空提示词会让 IMAGE 阶段拿到一句空话");
                }
                if (motion.isEmpty()) {
                    throw new IllegalStateException("有镜头缺少 motionPrompt —— 空提示词会让 VIDEO 阶段拿到一句空话");
                }
                shots++;
            }
        }
        if (shots < minShots) {
            throw new IllegalStateException("镜头数不足：本片 " + minShots + " 场，至少要有 " + minShots
                    + " 个镜头，实得 " + shots + " 个");
        }
        return shots;
    }
}
