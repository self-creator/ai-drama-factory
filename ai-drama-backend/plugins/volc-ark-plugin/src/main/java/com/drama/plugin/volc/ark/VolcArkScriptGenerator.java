package com.drama.plugin.volc.ark;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ScriptGenerator;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.DramaSpec;
import com.drama.plugin.api.dto.ScriptDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.List;
import java.util.Map;

/**
 * 剧本生成（火山方舟）。
 *
 * <p>与 silflow 实现同构：**同样做集数/场数硬校验**。
 * 校验逻辑不该因为换了平台就放松——LLM 漏一集的问题跟平台无关。
 */
@Extension
public class VolcArkScriptGenerator implements ScriptGenerator {

    @Override
    public String providerId() {
        return "volc-ark";
    }

    @Override
    public int order() {
        return 200;
    }

    @Override
    public StageResult generate(StageRequest request, PluginContext ctx) {
        DramaSpec spec = request.spec();
        int episodeCount = Math.max(1, spec == null ? 1 : spec.episodeCount());
        int scenesPerEpisode = Math.max(1, spec == null ? 3 : spec.scenesPerEpisode());
        String theme = spec == null || spec.theme() == null ? "都市情感" : spec.theme();
        String title = spec == null || spec.title() == null ? "未命名短剧" : spec.title();

        ctx.progress().report(StageKey.SCRIPT, "volc-ark 正在生成剧本（" + episodeCount + " 集）");

        String system = """
                你是资深竖屏短剧编剧。严格输出 JSON，不要解释：
                {"title":"","logline":"","theme":"","episodes":[{"episodeNo":1,"title":"",
                  "synopsis":"","scenes":[{"sceneNo":1,"heading":"","characters":[],
                    "visualPrompt":"","mood":"","dialogues":[{"character":"","text":"","emotion":""}]}]}]}
                """;
        String user = "剧名：" + title + "；题材：" + theme + "；共 " + episodeCount
                + " 集，每集恰好 " + scenesPerEpisode + " 场。episodeNo 从 1 连续递增。";

        // 市场调研前置：宿主注入的当日市场偏好（无快照时为 null）
        String market = request.marketContext();
        if (market != null) {
            user = user + "\n\n" + market + "\n（以上仅作题材倾向参考，不要照抄作品名或情节）";
        }

        String raw = VolcArkLlm.chat(ctx, system, user);
        Map<String, Object> root = Json.readObject(VolcArkJson.extractObject(raw));
        if (root == null) {
            throw new IllegalStateException("volc-ark 剧本输出不是合法 JSON");
        }

        List<ScriptDto.Episode> episodes = VolcArkJson.parseEpisodes(root);
        if (episodes.size() != episodeCount) {
            throw new IllegalStateException("volc-ark 返回集数 " + episodes.size()
                    + "，要求 " + episodeCount + "；拒绝落库");
        }

        ScriptDto script = new ScriptDto(
                VolcArkJson.str(root.get("title"), title),
                VolcArkJson.str(root.get("logline"), null),
                VolcArkJson.str(root.get("theme"), theme),
                episodes);

        return new StageResult("volc-ark",
                "剧本 " + episodes.size() + " 集 × " + scenesPerEpisode + " 场（volc-ark）",
                Json.write(script), List.of(), false);
    }
}
