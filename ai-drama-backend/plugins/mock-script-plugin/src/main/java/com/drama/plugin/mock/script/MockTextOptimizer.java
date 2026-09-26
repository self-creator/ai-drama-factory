package com.drama.plugin.mock.script;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.TextOptimizer;
import com.drama.plugin.api.dto.OptimizeRequest;
import com.drama.plugin.api.dto.OptimizeResult;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.List;

/**
 * 文本优化（mock）：本地规则式改写，零成本、零依赖、离线可用。
 *
 * <p>三条自我约束，都是为了不让这个"占位实现"变成坑：
 *
 * <ol>
 *   <li><b>必须真的改动文本。</b>原样回显是最糟的实现——用户点一次"优化"发现没变化，
 *       会以为功能坏了，而日志里一切正常。所有分支跑完若仍与原文相同，会补一句镜头语言兜底。</li>
 *   <li><b>notes 里必须写清"这是本地规则改写，不是大模型润色"。</b>让人把拼词当成 LLM，
 *       比没有这个功能更糟——他会据此决定整部片子的调性。</li>
 *   <li><b>不做需要理解语义的事。</b>规则式实现只会做"删冗词、书面语转口语、补镜头与光线"，
 *       这些改错了也不伤原意。真正需要理解的改写交给 silflow / volc-ark 的 LLM 实现。</li>
 * </ol>
 */
@Extension
public class MockTextOptimizer implements TextOptimizer {

    @Override
    public String providerId() {
        return "mock-script";
    }

    /** 排在真实 LLM 之后：只有没有真实 provider 时才轮到它。 */
    @Override
    public int order() {
        return 900;
    }

    private static final String[] FILLERS = {
            "非常", "真的", "其实", "然后", "就是", "那个", "的话", "一下子", "好像", "似乎", "基本上", "比较"
    };

    private static final String[] SHOTS = {
            "中景，浅景深", "近景，手持微晃", "全景，低角度仰拍", "特写，镜头缓推", "过肩镜头，带前景遮挡"
    };

    /** 书面语 → 口语。刻意只收确定安全的词，宁可少改也不改错。 */
    private static final String[][] SPOKEN_PAIRS = {
            {"因此", "所以"}, {"然而", "可是"}, {"于是", "然后"}, {"此时", "这时候"},
            {"十分", "特别"}, {"亦", "也"}, {"未曾", "没"}, {"何不", "不如"}
    };

    @Override
    public OptimizeResult optimize(OptimizeRequest request, PluginContext ctx) {
        String src = request.text().trim();
        String ins = request.instruction() == null ? "" : request.instruction().trim();
        List<String> applied = new ArrayList<>();
        String out;

        if (hits(ins, "短", "紧凑", "精炼", "精简", "快")) {
            out = tighten(src);
            applied.add("删去冗词与语气词");
        } else if (hits(ins, "口语", "自然", "接地气", "对白", "台词")) {
            out = spoken(src);
            applied.add("书面语改口语");
        } else if (hits(ins, "悬疑", "紧张", "压抑", "惊悚")) {
            out = appendMood(src, "阴影里，有什么东西始终没有动");
            applied.add("强化悬疑氛围");
        } else if (hits(ins, "温情", "暖", "治愈", "柔和")) {
            out = appendMood(src, "光线软下来，尘埃在光柱里缓缓浮着");
            applied.add("加入温情色调");
        } else {
            out = visualize(src);
            applied.add("补镜头景别与光线");
        }

        if (out.equals(src)) {
            // 兜底：任何分支没改动就补镜头语言，保证"点了优化一定看得出变化"
            out = src + "（" + pick(src) + "）";
            applied.add("原句信息已较完整，仅补镜头语言");
        }

        String notes = "本地规则改写：" + String.join("、", applied)
                + "。注意：这是 mock 的离线规则实现，不是大模型润色——要真正的语义改写请切换 silflow / volc-ark 的文本优化 provider。";
        return OptimizeResult.of(providerId(), out, notes);
    }

    // ------------------------------------------------------------------ 策略

    /** 画面感：补景别、光线与环境细节。对"画面描述""首帧提示词"这类字段最有用。 */
    private static String visualize(String s) {
        StringBuilder sb = new StringBuilder(s);
        boolean hasShot = hits(s, "景", "特写", "全景", "镜头", "俯", "仰");
        boolean hasLight = hits(s, "光", "亮", "昏", "暗", "夕", "晨", "霓虹", "灯");
        if (!hasShot) {
            sb.append("，").append(pick(s));
        }
        if (!hasLight) {
            sb.append("，").append(lightFor(s));
        }
        String detail = detailFor(s);
        if (detail != null && !s.contains(detail)) {
            sb.append("，").append(detail);
        }
        return sb.toString();
    }

    /** 紧凑：去掉语气词、叠标点、连续空白。 */
    private static String tighten(String s) {
        String out = s;
        for (String f : FILLERS) {
            out = out.replace(f, "");
        }
        out = out.replaceAll("[，,]{2,}", "，")
                .replaceAll("[。！？!?]{2,}", "。")
                .replaceAll("\\s{2,}", " ")
                .replaceAll("，。", "。")
                .trim();
        if (out.startsWith("，") || out.startsWith("。")) {
            out = out.substring(1).trim();
        }
        return out;
    }

    /** 口语化：替掉几个确定安全的书面语词。 */
    private static String spoken(String s) {
        String out = s;
        for (String[] pair : SPOKEN_PAIRS) {
            out = out.replace(pair[0], pair[1]);
        }
        return out;
    }

    private static String appendMood(String s, String extra) {
        String base = s.endsWith("。") || s.endsWith("！") || s.endsWith("？")
                ? s.substring(0, s.length() - 1) : s;
        return base + "。" + extra + "。";
    }

    private static String pick(String s) {
        return SHOTS[Math.floorMod(s.hashCode(), SHOTS.length)];
    }

    private static String lightFor(String s) {
        if (s.contains("夜")) {
            return "冷调月光与远处霓虹交织";
        }
        if (s.contains("雨")) {
            return "湿冷反光，明暗对比强烈";
        }
        if (s.contains("屋") || s.contains("房") || s.contains("室") || s.contains("家")) {
            return "暖黄台灯落在墙面，边缘发暗";
        }
        if (s.contains("街") || s.contains("路")) {
            return "路灯光斑明灭，暗部保留细节";
        }
        if (s.contains("海") || s.contains("湖") || s.contains("河")) {
            return "天光被水面拆成细碎高光";
        }
        return "自然侧光，留出明确阴影方向";
    }

    private static String detailFor(String s) {
        if (s.contains("雨")) {
            return "地面湿滑，倒影被脚步踩碎";
        }
        if (s.contains("夜")) {
            return "远处霓虹在雾气里晕开一圈";
        }
        if (s.contains("街") || s.contains("路")) {
            return "街角便利店的灯牌忽明忽暗";
        }
        if (s.contains("屋") || s.contains("房") || s.contains("室") || s.contains("家")) {
            return "桌上一只凉透的杯子，水渍还没干";
        }
        if (s.contains("海") || s.contains("湖") || s.contains("河")) {
            return "水面碎光随波晃动";
        }
        return null;
    }

    private static boolean hits(String s, String... keys) {
        for (String k : keys) {
            if (s.contains(k)) {
                return true;
            }
        }
        return false;
    }
}
