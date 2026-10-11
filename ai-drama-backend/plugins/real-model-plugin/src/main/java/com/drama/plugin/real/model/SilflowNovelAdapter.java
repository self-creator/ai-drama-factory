package com.drama.plugin.real.model;

import com.drama.plugin.api.NovelAdapter;
import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.Json;
import org.pf4j.Extension;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 小说直通（真实）：一段小说正文 → 事件图谱 + 分镜表（prodline 门禁契约）。
 *
 * <p>两次 LLM 调用：①事件拆解（章节内发生什么事、谁在场）；②分镜拆分（角色锚点 +
 * 逐镜画面/台词/时长 + 事件溯源）。输出 JSON 直接对齐 prodline 的
 * EventGraph / StoryboardGate schema——不自造格式再转换（格式漂移 = 门禁全红）。
 *
 * <p>★ 分镜 prompt 的硬约束来自 prodline 门禁实测（2026-10-09）：
 * chars 锚点非空、visual 非空、frames&gt;0、每镜 events 必须引用已拆出的事件 id。
 */
@Extension
public class SilflowNovelAdapter implements NovelAdapter, Probeable {

    @Override
    public ProbeResult probe(PluginContext ctx) {
        return SilflowProbe.llm(ctx, "小说直通");
    }

    @Override
    public String providerId() {
        return "silflow";
    }

    @Override
    public int order() {
        return 100;
    }

    @Override
    public StageResult adapt(StageRequest request, PluginContext ctx) {
        StageResult sp = adaptScreenplay(request, ctx);
        Map<String, Object> spPayload = Json.readObject(sp.payloadJson());
        Map<String, String> upstream = new LinkedHashMap<>(request.upstream());
        upstream.put(SCREENPLAY_JSON_KEY, Json.write(asMap(spPayload.get("events"))));
        StageRequest req2 = new StageRequest(request.projectId() + "-sb", request.stage(), request.spec(),
                upstream, request.episodeNos(), request.reuseAssets());
        return adaptStoryboard(req2, ctx);
    }

    @Override
    public StageResult adaptScreenplay(StageRequest request, PluginContext ctx) {
        String novelText = request.upstream().get(NOVEL_TEXT_KEY);
        if (novelText == null || novelText.isBlank()) {
            throw new IllegalStateException("小说直通缺少正文（upstream[" + NOVEL_TEXT_KEY + "] 为空）");
        }
        String title = request.upstream().getOrDefault(NOVEL_TITLE_KEY, "").trim();
        boolean platformReview = isPlatformReview(request);

        ctx.progress().report(null, "silflow 编剧：事件拆解");

        String evSystem = """
                你是短剧改编编剧。请严格按 JSON 输出，不要任何解释：
                {"novel":"书名","events":[
                  {"id":"ev01","chapter":1,"title":"事件短标题","summary":"谁在何处做了什么、导致什么（50字内）","chars":["在场角色名"],"lines":["该事件的关键对白，逐字照原文，格式「角色名:台词」；该事件无对白则空数组"]}]}
                要求：
                1. id 从 ev01 起连续编号；chapter 填该事件对应的章节序号（正整数）。
                2. 事件只保留有戏剧价值的节点（冲突/转折/悬念/情绪爆点），一章约 3~8 个。
                3. chars 用原文人名，全篇统一（同一人不要两种写法）。
                4. title/summary 必须具体到动作，不许写"发生了很多事"这类空话。
                5. **对白必须逐字提取**：事件里只要有角色说话，lines 就要按先后顺序逐句摘录原文台词
                   （每句带说话人，格式「角色名:台词」，台词文字照原文、不改写、不转述）；连续对话一句不漏。
                   事件无对白才填空数组。台词是后续配音与口型验收的唯一真值，漏了就是哑剧。
                """ + (platformReview ? PLATFORM_REVIEW_SCREENPLAY : "");
        String evUser = (title.isEmpty() ? "" : "书名/章节主题：" + title + "\n")
                + "请从以下小说正文拆解事件：\n" + truncate(novelText, 16000);
        Map<String, Object> evRoot = SilflowLlm.chatJsonObject(ctx, evSystem, evUser);
        if (evRoot == null || !(evRoot.get("events") instanceof List<?> evList) || evList.isEmpty()) {
            throw new IllegalStateException("事件拆解失败：LLM 未产出 events（或为空数组）");
        }
        String novel = strOr(evRoot, "novel", title.isEmpty() ? "未命名" : title);

        Map<String, Object> eventsOut = new LinkedHashMap<>();
        eventsOut.put("novel", novel);
        eventsOut.put("events", evRoot.get("events"));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("novel", novel);
        payload.put("events", eventsOut);
        return StageResult.of(providerId(),
                "编剧完成：" + novel + "，" + evList.size() + " 个事件（silflow）",
                Json.write(payload));
    }

    @Override
    public StageResult adaptStoryboard(StageRequest request, PluginContext ctx) {
        String novelText = request.upstream().get(NOVEL_TEXT_KEY);
        if (novelText == null || novelText.isBlank()) {
            throw new IllegalStateException("分镜拆分缺少正文（upstream[" + NOVEL_TEXT_KEY + "] 为空）");
        }
        String spJson = request.upstream().get(SCREENPLAY_JSON_KEY);
        if (spJson == null || spJson.isBlank()) {
            throw new IllegalStateException("分镜拆分缺少编剧产物（upstream[" + SCREENPLAY_JSON_KEY + "] 为空）");
        }
        Map<String, Object> evRoot = Json.readObject(spJson);
        if (evRoot == null || !(evRoot.get("events") instanceof List<?> evList) || evList.isEmpty()) {
            throw new IllegalStateException("编剧产物无 events，无法分镜");
        }
        String title = request.upstream().getOrDefault(NOVEL_TITLE_KEY, "").trim();
        boolean platformReview = isPlatformReview(request);

        ctx.progress().report(null, "silflow 分镜拆分");

        String sbSystem = """
                你是短剧分镜师。请严格按 JSON 输出，不要任何解释：
                {"chars":{"角色名":"不可变锚定段：年龄段+脸型+发型发色+体型+标志服装（40字内，供角色定妆图，一次定死全剧复用；禁止表情/姿势等状态词）"},
                 "scenes":["场景ID如 s01（自拟短ID，禁止照抄本示例的 ID 或示例里的任何专名）"],
                 "sceneSpec":{"s01":{"location":"按本剧剧情自拟的精确地点","timeOfDay":"具体时段（黄昏后/凌晨）","light":"光源方向与色温（西侧低角度橙光）","anchors":["3件可见环境实物","来自本剧剧情","不得虚构示例外实物"],"weather":"天气"}},
                 "shots":[
                  {"id":1,"shot_id":"zd-01","scene":"s01",
                   "visual":"画面描述：景别/机位角度/光线 + 指名角色的可拍动作（含物理后果）+ 改变后的终态 + 运镜段，110字内",
                   "cam":{"move":"dolly in|pan left|crane up|static 等，一种","speed":"slow|steady|fast","framing":"移动中保持谁/什么在画面可读处"},
                   "blocking":{"who":["苏青:床沿坐,朝画左","林婉:跪地毯,朝画右"],"landmark":"床-地毯（主导接触线=轴线）"},
                   "beats":["0-1s:…","1-3s:…"],
                   "visualBasis":"原著依据（原文短语或'合理扩写'）","characters":["出场角色名"],
                   "lines":["该镜台词，逐字照原文或忠实改编"],"frames":72,"events":["ev01"]}]}
                硬约束（门禁逐条验收，违一条即废）：
                1. chars 锚点必须非空且覆盖全部出场角色；同一角色描述全篇一致。
                2. 每个 shot：visual 非空；frames=时长秒数×24（2~6秒，即 48~144）；events 必须引用事件 id。
                3. **events 字段绝不允许空数组**：空镜/环境/过场镜头也要绑定时间上最近的事件 id，确保每镜都能溯源。
                4. 台词镜：lines 非空时，台词逐字照事件 lines 引用（后续配音与口型验收都以此为真值，
                   不许省略、不许改写成旁白/转述）；有对白的事件尽量落成台词镜，但台词镜数量不设下限——
                   无对白的剧情桥段允许全程动作镜，不因「没台词」判废。
                5. 无台词反应镜：lines 用空数组，visual 写明动作与动作声（如憋笑、惊呼）。
                6. shot_id 格式 zd-两位序号，与 id 一一对应；全篇 12~40 镜，节奏紧凑。
                   镜头构成：台词镜（对白，static 短镜）/ 运镜镜（无台词，长镜配复杂运镜）/ 常规动作镜
                   （叙事，static 或 slow）——运镜镜全片至少 2 个（见第 12b 条），台词镜与动作镜按剧情需要。
                7. 开场 3 镜内必须立住钩子；每镜都有明确的戏剧职责。
                运镜硬约束（cam 字段与 visual 里的运镜段必须一致，违一条即废）：
                8. **一镜一主运镜**：cam.move 只填一种运动（static 也算一种）；禁止同时填两个方向矛盾的运动
                   （如 dolly in 与 dolly out、pan left 与 pan right 出现在同一镜）。
                8b. **visual 运镜段与 cam 必须同向**：cam.move=static 时 visual 禁止出现推/拉/摇/移/推进/
                   转向等运动动词——视点切换时直接描述新画面主体（如"林婉的脸占满画面"），
                   禁止以"镜头"作主语开头；cam.move=dolly in 时 visual 必须同写推进。矛盾 = gen 期模型随机二选一。
                8c. **visual 首句禁转场词**：visual 是"观众看到的画面"而非剪辑台指令，首句必须直接落在
                   画面主体（人物/道具/环境）上；禁止"镜头切至/镜头推向/镜头拉远/镜头摇/镜头移"这类
                   转场词作主语或开头；视点切换与运镜用"画面……"这类中性表述收在句末，不得每镜都以"镜头切至"开头。
                9. 速度匹配时长：frames≤72（≤3秒）只允许 static/slow 简单运动；复杂运动（crane/orbit/whip pan/dolly）
                   只给 frames≥120 的长镜；**长镜（≥120帧）必须配复杂运镜，禁止长镜也 static**——长短镜与
                   动静镜一一对应，全片运镜才有起伏；情绪静场（对峙/对白）优先 static + 演员表演，不要为动而动。
                10. cam.framing 必须写明运动中保持可读的主体（如"推近中始终锁定林婉的眼睛"），
                    镜头是为剧情服务的：谁说话就切给谁，谁承受情绪就切给谁反应；内心旁白镜人物闭嘴。
                11. 对话正反打：同一场景连续对话镜，visual 必须交替给出双方朝向（A 左脸对右/B 右脸对左），
                    保持轴线一致；不得连续两镜用同角度同景别拍同一人（跳切感）。
                12. 景别节奏：钩子镜必须是大特写或大全景之一；全篇禁止连续 3 镜同景别；每 5 镜内至少一次景别变化。
                12b. 时长按戏剧节奏在 2~6 秒间分布，**全篇必须有长短分布**：短镜（2~3秒/48~72帧）打节奏、
                    长镜（5~6秒/120~144帧）承载复杂运镜；**全片至少 2 个 ≥5秒（120帧）的长镜**，
                    放在情绪爆点/高潮/对峙，且这 2 镜必须用复杂运镜（见第 9 条）；
                    禁止所有镜取同一个时长——静场短、爆点长，让节奏有呼吸。
                人物形象层硬约束（违一条即废）：
                13. chars 锚定段只写不可变身份（年龄/脸型/发型发色/体型/标志服装），禁止写状态（表情/姿势/位置）
                    与负面词——"没有胡子的"这类 no-X 会把胡子画进画面；要删某物就删掉引入它的那句话。
                14. **指名禁代词**：visual 里角色一律指名道姓，禁止"他/她"作主语（模型会认错人、换脸）。
                动作层硬约束（违一条即废）：
                15. 情绪词→可拍动作：禁止"她很紧张"这类不可拍的情绪形容，写成可见的身体动作
                    （吸气、攥紧杯子、移开视线）；每个动作有身体部位与作用对象。
                16. 三拍结构：每镜 visual 按「铺垫→动作→改变后的终态」组织——一镜必须让画面状态发生
                    一次可见改变，没有改变的镜头就是白拍。
                17. 物理后果：写因带果——一个因带 1~2 个可见果（"门被摔上→墙上照片震歪、烛焰压弯"）；
                    **台词镜（lines 非空）cam.move 必须 static 锁机位**（说话时多动作必漂脸，口型门会拦），
                    台词镜 frames 用短镜（≤72 帧）——说话镜是短促的。
                场景层硬约束（违一条即废）：
                18. sceneSpec 覆盖 scenes 全部场景 ID，字段齐全；**同一物理空间全篇只用一个场景 ID**
                    （sceneSpec 一般 2~4 个，一镜一个新 ID 是错的）；同场景的 location/light/anchors
                    全篇不换（空间不漂移）；shot.scene 必须引用 sceneSpec 里存在的场景 ID。
                    location/anchors 一律按本剧剧情自拟，禁止照抄本示例措辞。
                19. visual 引用场景锚点实物时用 sceneSpec.anchors 里的原词（如"幌子"不写成"旗子"）。
                人物相对位置层硬约束（违一条即废）：
                20. 每镜给 blocking：who 列出全部出场角色的「位置,朝画左/朝画右」，landmark 写主导接触线
                    （对峙二人/人与目标物/移动路径——即轴线）；正反打沿 landmark 两侧交替，不得同侧连拍。
                21. 出入画连续：某镜角色"出画右"，下一镜必须仍从右侧入画（否则读作反向）；转向必须先给转身镜。
                22. **每场景首镜必须定场**：大全景或空镜，visual 交代谁站哪、道具在哪、光从哪来（1 秒认片场）。
                """ + (platformReview ? PLATFORM_REVIEW_STORYBOARD : "");
        String sbUser = (title.isEmpty() ? "" : "作品：" + title + "\n")
                + "事件图谱（已确认，events 必须从这里引用）：\n" + Json.write(evRoot) + "\n\n小说正文：\n" + truncate(novelText, 12000);
        Map<String, Object> sbRoot = SilflowLlm.chatJsonObject(ctx, sbSystem, sbUser);
        if (sbRoot == null || !(sbRoot.get("shots") instanceof List<?> shotList) || shotList.isEmpty()) {
            throw new IllegalStateException("分镜拆分失败：LLM 未产出 shots（或为空数组）");
        }

        // ── 兜底归一（缺省字段补齐，避免门禁因缺键误杀）────────────
        List<String> evIds = new ArrayList<>();
        for (Object o : evList) {
            if (o instanceof Map<?, ?> m && m.get("id") != null) evIds.add(String.valueOf(m.get("id")));
        }
        normalizeShots(shotList, evIds);
        int fixedScenes = normalizeScenes(shotList, sbRoot);
        String novel = strOr(evRoot, "novel", title.isEmpty() ? "未命名" : title);

        Map<String, Object> eventsOut = new LinkedHashMap<>();
        eventsOut.put("novel", novel);
        eventsOut.put("events", evRoot.get("events"));

        Map<String, Object> storyboardOut = new LinkedHashMap<>();
        storyboardOut.put("novel", novel);
        storyboardOut.put("chars", orEmptyMap(sbRoot.get("chars")));
        storyboardOut.put("scenes", sbRoot.get("scenes") instanceof List<?> s ? s : List.of());
        if (sbRoot.get("sceneSpec") instanceof Map<?, ?> ss && !ss.isEmpty()) {
            storyboardOut.put("sceneSpec", ss); // 场景层：对象表（下游场景图 prompt 消费；缺省不写键=旧格式）
        }
        storyboardOut.put("shots", shotList);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("novel", novel);
        payload.put("events", eventsOut);
        payload.put("storyboard", storyboardOut);
        return StageResult.of(providerId(),
                "分镜完成：" + evList.size() + " 事件 / " + shotList.size() + " 镜（silflow）"
                        + (fixedScenes > 0 ? "；已修正 " + fixedScenes + " 镜 scene 引用" : ""),
                Json.write(payload));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object v) {
        return v instanceof Map ? (Map<String, Object>) v : new LinkedHashMap<>();
    }

    /** 逐镜补齐门禁硬字段：id/shot_id/frames 缺省兜底，visual/visualBasis 空值补空串；
     * events 为空时自动绑定上下文里最近的事件 id，避免空镜/过场镜头被门禁拦下。 */
    private static void normalizeShots(List<?> shotList, List<String> evIds) {
        int i = 0;
        String lastEvent = evIds.isEmpty() ? "" : evIds.get(0);
        for (Object o : shotList) {
            i++;
            if (!(o instanceof Map)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> shot = (Map<String, Object>) o;
            shot.putIfAbsent("id", i);
            shot.putIfAbsent("shot_id", String.format("zd-%02d", i));
            Object frames = shot.get("frames");
            if (!(frames instanceof Number n) || n.longValue() <= 0) shot.put("frames", 72);
            shot.putIfAbsent("visual", "");
            shot.putIfAbsent("visualBasis", "");
            shot.putIfAbsent("lines", new ArrayList<>());
            Object ev = shot.get("events");
            List<String> events = new ArrayList<>();
            if (ev instanceof List<?> el) {
                for (Object e : el) if (e != null && !String.valueOf(e).isBlank()) events.add(String.valueOf(e));
            }
            if (events.isEmpty()) {
                // 从 shot 台词里尝试匹配事件 id；否则沿用最近一个有效事件
                String match = null;
                Object lines = shot.get("lines");
                if (lines instanceof List<?> ls && !ls.isEmpty()) {
                    String text = String.valueOf(ls.get(0));
                    for (String eid : evIds) {
                        if (text.contains(eid)) { match = eid; break; }
                    }
                }
                if (match != null) {
                    events.add(match);
                } else if (!lastEvent.isBlank()) {
                    events.add(lastEvent);
                }
            } else {
                lastEvent = events.get(events.size() - 1);
            }
            shot.put("events", events);
        }
    }

    /** scene 引用归一化：LLM 偶发把 shot.scene 写成 sceneSpec[].location 的自然语言
     * （而非 sceneSpec 的 key），导致下游 sceneRefMap 按 shot.scene 查不到场景参考图。
     * 这里按 location→key 反查归一化；反查不到则归并到第一个 scene id（显式修正优于放任断裂）。
     * 返回被修正的镜头数，供 summary 披露。 */
    @SuppressWarnings("unchecked")
    private static int normalizeScenes(List<?> shotList, Map<String, Object> sbRoot) {
        Object ssObj = sbRoot.get("sceneSpec");
        if (!(ssObj instanceof Map<?, ?> ss) || ss.isEmpty()) return 0;
        Map<String, String> locToId = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ss.entrySet()) {
            if (e.getValue() instanceof Map<?, ?> spec && spec.get("location") != null) {
                locToId.put(String.valueOf(spec.get("location")), String.valueOf(e.getKey()));
            }
        }
        int fixed = 0;
        for (Object o : shotList) {
            if (!(o instanceof Map<?, ?> shot)) continue;
            Object sc = shot.get("scene");
            if (sc == null) continue;
            String scStr = String.valueOf(sc);
            if (ss.containsKey(scStr)) continue; // 已是合法 key
            String mapped = locToId.get(scStr);
            String target = mapped != null ? mapped : String.valueOf(ss.keySet().iterator().next());
            ((Map<String, Object>) shot).put("scene", target);
            fixed++;
        }
        return fixed;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> orEmptyMap(Object v) {
        return v instanceof Map ? (Map<String, Object>) v : new LinkedHashMap<>();
    }

    private static String strOr(Map<String, Object> m, String k, String d) {
        Object v = m.get(k);
        return v == null || String.valueOf(v).isBlank() ? d : String.valueOf(v);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "\n…（后文截断）";
    }

    // ── 内容审查工作流模式（2026-10-11）─────────────────────────────
    // unrestricted（缺省）= 不注入任何约束，与历史行为一致；
    // platform = 生成期注入平台审核红线。缺省/未知值一律按 unrestricted。
    private static boolean isPlatformReview(StageRequest request) {
        String mode = request.upstream().getOrDefault(REVIEW_MODE_KEY, REVIEW_MODE_UNRESTRICTED);
        return REVIEW_MODE_PLATFORM.equalsIgnoreCase(mode == null ? "" : mode.trim());
    }

    /** 番茄平台口径（小说/编剧文本）：通用审核红线，不复刻平台条款原文。 */
    private static final String PLATFORM_REVIEW_SCREENPLAY = """

                ── 平台合规模式（番茄口径，必守）──
                9. 输出内容必须可直接通过平台审核：不出现涉政敏感、危害国家安全、邪教、恐怖主义内容；
                   不出现性行为与性器官的直接描写、不做低俗色情暗示；暴力写冲突与后果，不渲染血腥细节；
                   不出现未成年人犯罪/被侵害的具体过程；不提供自杀自残的方法性描写；不教唆赌博、吸毒。
                10. 若原文含上述不宜直接呈现的段落：做合规化改写——保留剧情推进与情绪张力，用留白、
                   淡化、后果侧写替代直接描写；禁止为过审删除关键剧情节点。
                11. 主角行径要有是非底线（恶有恶报的因果感），价值观导向不反人类不反社会。
                """;

    /** 红果短剧口径（分镜/台词）：在文本红线之上加画面层红线。 */
    private static final String PLATFORM_REVIEW_STORYBOARD = """

                ── 平台合规模式（红果短剧口径，必守）──
                8. visual/lines 必须可直接通过短剧平台审核：画面不出现血腥细节、性行为、未成年人被侵害、
                   自残过程、邪教恐怖元素；亲密关系用氛围与留白表达，不拍直接过程；
                   台词不出现辱骂性脏话、不出现违法方法性描述。
                9. 若原文/事件含不宜直接呈现内容：镜头语言合规化——用反应镜、后果镜、声音暗示替代
                   直接呈现；visualBasis 照实标注"合规化改写"。禁止为过审砍掉关键剧情节点。
                """;
}
