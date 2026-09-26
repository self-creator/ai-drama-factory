package com.drama.plugin.agent.bridge;

import com.drama.plugin.api.ImageGenerator;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import org.pf4j.Extension;

import java.util.List;
import java.util.Map;

/**
 * 文生图（WorkBuddy 交接，出首帧）。
 *
 * <p>这是本通道里唯一"产出物是文件而不是 JSON"的能力，所以契约多了一条硬约束：
 * **Agent 必须把图片真的落到 mediaDir 下，再回写相对路径**。
 * 插件会校验文件真实存在并读取真实字节数写进资产——
 * 这是"接口全绿但产物是假的"唯一骗不过去的一关（占位可以撒谎，不存在的文件不行）。
 *
 * <p>一次交接产出**全部**镜头的首帧（而不是一镜一次往返）：1 集 1 场时就是 1 张，
 * 但契约上它是列表——因为"一次交接换一批图"比"一次交接换一张图"少几十次人机往返。
 */
@Extension
public class WorkbuddyImageGenerator implements ImageGenerator, Probeable {

    /**
     * 自检：探交接通道目录（inbox/outbox/archive）是否就绪可写。
     * 外部应答方是否在线**无法**在此确认 —— 见 BridgeProbe 的说明。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return BridgeProbe.check(ctx, "文生图（首帧）");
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
    public StageResult image(StageRequest request, PluginContext ctx) {
        List<Map<String, Object>> shots = BridgeSupport.shotsOf(request);
        if (shots.isEmpty()) {
            throw new IllegalStateException("文生图没有可出的镜头（上游分镜缺失）");
        }

        String sys = """
                你是竖屏短剧的首帧美术。你的产出是**真实图片文件**，不是描述。
                产图完成后，只输出一个 JSON 对象（不要 markdown 围栏）指明文件位置。
                """;
        String user = """
                请为下面这部短剧生成每个镜头的**首帧图**（竖屏 9:16）。

                %s

                待出图镜头（共 %d 个）：
                %s
                落盘要求（必须严格遵守）：
                - 图片写到 mediaDir 下：workbuddy/%s/ep<集号>-scene<场号>-shot<镜号>.png
                - mediaDir 的绝对路径见 input.mediaDir
                - 回复里的 file 用**相对 mediaDir 的路径**（不要绝对路径）
                """.formatted(BridgeSupport.specLine(request), shots.size(), listOf(shots),
                request.projectId());

        String schema = """
                {"assets":[{"assetType":"IMAGE",
                            "file":"workbuddy/<projectId>/ep1-scene1-shot1.png",
                            "mimeType":"image/png",
                            "metaJson":"{\\"episodeNo\\":1,\\"sceneNo\\":1,\\"shotNo\\":1}"}]}
                """;

        Map<String, Object> in = BridgeSupport.inputOf(request);
        in.put("shots", shots);
        in.put("mediaDir", ctx.mediaDir().toString());

        Map<String, Object> res = AgentBridge.handoff(ctx, new AgentBridge.BridgeCall(
                request.projectId(), "ImageGenerator", StageKey.IMAGE, "image-assets",
                schema, sys, user, in));

        // 文件不存在会在这里抛异常——这是刻意的（见类注释）
        List<MediaAssetDto> assets = AgentBridge.assetsOf(ctx, res, "IMAGE");
        if (assets.size() != shots.size()) {
            throw new IllegalStateException("首帧图数量不符：镜头 " + shots.size()
                    + " 个，实际产出 " + assets.size() + " 张（少图会让下游镜头集合不完整）");
        }

        String payload = "{\"count\":" + assets.size() + "}";
        return new StageResult(AgentBridge.PROVIDER_ID,
                AgentBridge.summaryOf(res, "首帧图 " + assets.size() + " 张（WorkBuddy 交接）"),
                payload, assets, false);
    }

    private String listOf(List<Map<String, Object>> shots) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> s : shots) {
            sb.append("- ep").append(s.get("episodeNo"))
                    .append(" scene").append(s.get("sceneNo"))
                    .append(" shot").append(s.get("shotNo"))
                    .append("：").append(s.get("imagePrompt")).append('\n');
        }
        return sb.toString();
    }
}
