package com.drama.plugin.mock.script;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ScriptGenerator;
import com.drama.plugin.api.dto.DramaSpec;
import com.drama.plugin.api.dto.ScriptDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 剧本生成（mock）。
 *
 * <p>产出的剧本**结构完整、可直接被下游消费**：分集 → 分场 → 台词/画面提示词/情绪。
 * 这是刻意的——mock 的价值在于"零成本验证整条流水线的接线是否正确"，
 * 如果它吐一个残缺结构，下游就得各写一套兜底，那 mock 反而成了事故来源。
 *
 * <p>{@code providerId} 固定为 {@code mock-script}：前端与日志都靠它判真伪，
 * 也让 {@code /api/models/coverage} 能准确报出"哪些能力还在用 mock"（复盘 §2.1）。
 */
@Extension
public class MockScriptGenerator implements ScriptGenerator {

    @Override
    public String providerId() {
        return "mock-script";
    }

    @Override
    public int order() {
        // 数值小者优先；mock 排在真实 provider 之后，只有真实 provider 缺席时才会被选中
        return 900;
    }

    @Override
    public StageResult generate(StageRequest request, PluginContext ctx) {
        DramaSpec spec = request.spec();
        int episodeCount = Math.max(1, spec == null ? 1 : spec.episodeCount());
        int scenesPerEpisode = Math.max(1, spec == null ? 3 : spec.scenesPerEpisode());
        String theme = spec == null || spec.theme() == null ? "都市情感" : spec.theme();
        String title = spec == null || spec.title() == null ? "未命名短剧" : spec.title();

        ctx.progress().report(com.drama.plugin.api.StageKey.SCRIPT, "正在生成剧本骨架（mock）");

        // 市场调研前置：演示档也把注入"用掉"。否则这条链路在 mock 下完全看不出效果，
        // 而回归门禁默认跑的就是 mock 档 —— 那就等于没人验证过注入是否真的到达插件。
        String market = request.marketContext();
        if (market != null) {
            ctx.progress().report(com.drama.plugin.api.StageKey.SCRIPT,
                    "已载入市场参考（" + market.length() + " 字）");
        }

        List<ScriptDto.Episode> episodes = new ArrayList<>();
        for (int ep = 1; ep <= episodeCount; ep++) {
            episodes.add(new ScriptDto.Episode(ep, "第 " + ep + " 集",
                    "【" + theme + "】第 " + ep + " 集梗概：主角面临一次关键抉择。",
                    scenes(ep, scenesPerEpisode, theme)));
        }

        ScriptDto script = new ScriptDto(title,
                "一个关于" + theme + "的短剧故事。", theme, episodes);

        return new StageResult("mock-script",
                "剧本 " + episodeCount + " 集 × " + scenesPerEpisode + " 场（mock）"
                        + (market != null ? " · 已载入市场参考" : " · 无市场参考"),
                Json.write(script), List.of(), false);
    }

    /** 与 {@link ScriptGenerator#parse(String)} 对应：让宿主能反序列化为强类型。 */
    @Override
    public ScriptDto parse(String payloadJson) {
        Map<String, Object> map = Json.readObject(payloadJson);
        if (map == null) {
            return null;
        }
        return new ScriptDto(
                Json.str(map, "title"),
                Json.str(map, "logline"),
                Json.str(map, "theme"),
                null);
    }

    private List<ScriptDto.Scene> scenes(int ep, int count, String theme) {
        List<ScriptDto.Scene> scenes = new ArrayList<>();
        for (int sc = 1; sc <= count; sc++) {
            String heading = heading(ep, sc, theme);
            List<ScriptDto.Dialogue> dialogues = List.of(
                    new ScriptDto.Dialogue("主角", "第 " + ep + " 集第 " + sc + " 场：事情不能这样下去了。", "坚定"),
                    new ScriptDto.Dialogue("配角", "那你想怎么办？", "迟疑"));

            scenes.add(new ScriptDto.Scene(
                    sc,
                    heading,
                    List.of("主角", "配角"),
                    dialogues,
                    "电影感构图，" + heading + "，" + theme + "氛围，中景，柔和顶光",
                    mood(sc)));
        }
        return scenes;
    }

    private String heading(int ep, int sc, String theme) {
        String[] spots = {"深夜的出租屋", "清晨的地铁站", "午后的咖啡馆", "雨中的天桥",
                "空荡的办公室", "拥挤的菜市场", "老旧的天台"};
        return "第 " + ep + " 集 · 第 " + sc + " 场 · " + spots[(ep * 7 + sc) % spots.length];
    }

    private String mood(int sc) {
        String[] moods = {"紧张", "平缓", "温馨", "激烈", "忧郁", "希望"};
        return moods[sc % moods.length];
    }
}
