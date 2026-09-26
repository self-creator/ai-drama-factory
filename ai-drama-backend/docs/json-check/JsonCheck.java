import com.drama.plugin.api.util.Json;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code Json.write} 对 record / 枚举 / 嵌套结构的序列化回归自测。
 *
 * <p>守的是一个**静默降级**的 bug：{@code Json.writeValue} 早先没有 record 分支，
 * 于是 {@code Json.write(new ScriptDto(...))} 落到 {@code String.valueOf} 兜底，
 * 产出 {@code ScriptDto[title=字段统计, ...]} 这种 Java {@code toString()} 文本。
 *
 * <p>为什么这个 bug 危险：它不是崩溃，而是**悄悄变坏**——
 * 流水线照样跑通（mock 的 {@code parse()} 有兼容分支），计费照样扣，
 * 只有依赖"payload 是合法 JSON"的地方失效：剧本/角色页签空白、人工干预面板无法逐字段编辑。
 * 没有断言盯着，它可以在仓库里躺很久。
 *
 * <p>纯 JDK 运行，不依赖 Maven 产物。用法见 {@code docs/verify-json-serialization.sh}。
 */
public class JsonCheck {

    record Dialogue(String character, String text, String emotion) {}

    record Scene(int sceneNo, String heading, List<String> characters,
                 List<Dialogue> dialogues, String visualPrompt, String mood) {}

    record Episode(int episodeNo, String title, String synopsis, List<Scene> scenes) {}

    /** 形态与 {@code ScriptDto} 一致。刻意用包级私有：三方插件可能这么写。 */
    record Script(String title, String logline, String theme, List<Episode> episodes) {}

    enum Severity { HIGH, LOW }

    record WithEnum(String id, Severity sev, boolean passed, Integer score, Double ratio) {}

    static int pass = 0;
    static int fail = 0;

    static void check(String name, boolean ok, String actual) {
        if (ok) {
            pass++;
            System.out.println("  PASS  " + name);
        } else {
            fail++;
            System.out.println("  FAIL  " + name + "  ->  " + actual);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) {
        Script script = new Script("字段统计", "一个关于悬疑的短剧故事。", "悬疑", List.of(
                new Episode(1, "第 1 集", "梗概", List.of(
                        new Scene(1, "深夜的出租屋", List.of("主角", "配角"),
                                List.of(new Dialogue("主角", "事情不能这样下去了。", "坚定"),
                                        new Dialogue("配角", "那你想怎么办？", "迟疑")),
                                "电影感构图，中景，柔和顶光", "紧张"),
                        new Scene(2, "清晨的地铁站", List.of("主角"), List.of(), "远景", "平缓")))));

        String json = Json.write(script);
        String head = json.substring(0, Math.min(60, json.length()));

        // 把真实产出打出来：让人一眼看到"它现在是一行合法 JSON"，而不是只看到一堆 PASS。
        // 刻意顶格输出，方便外部脚本用 `grep -m1 '^{'` 抓取。
        System.out.println("PAYLOAD（record 必须序列化成这一行 JSON）:");
        System.out.println(json);
        System.out.println();

        // ---- 就是这个 bug 本尊 ----
        check("顶层是 JSON 对象", json.startsWith("{") && json.endsWith("}"), head);
        check("不含 Java toString 残留 'Script['", !json.contains("Script["), head);

        // ---- 结构必须完整往返（人工干预面板能逐字段编辑的前提） ----
        Object back = Json.read(json);
        check("能被 Json.read 解析成对象", back instanceof Map<?, ?>,
                back == null ? "null" : back.getClass().getName());

        Map<String, Object> m = asMap(back);
        check("title 往返一致", "字段统计".equals(Json.str(m, "title")), String.valueOf(Json.str(m, "title")));
        check("theme 往返一致", "悬疑".equals(Json.str(m, "theme")), String.valueOf(Json.str(m, "theme")));

        Object epsRaw = Json.get(m, "episodes");
        check("episodes 是数组", epsRaw instanceof List<?>,
                epsRaw == null ? "null" : epsRaw.getClass().getName());
        List<Object> eps = (List<Object>) epsRaw;
        check("episodes 长度=1", eps.size() == 1, String.valueOf(eps.size()));

        Map<String, Object> ep0 = asMap(eps.get(0));
        check("episodes[0].title 一致", "第 1 集".equals(ep0.get("title")), String.valueOf(ep0.get("title")));
        check("episodes[0].episodeNo 是数字 1",
                Long.valueOf(1L).equals(ep0.get("episodeNo")), String.valueOf(ep0.get("episodeNo")));

        List<Object> scenes = (List<Object>) ep0.get("scenes");
        check("episodes[0].scenes 长度=2", scenes.size() == 2, String.valueOf(scenes.size()));

        Map<String, Object> sc0 = asMap(scenes.get(0));
        check("scenes[0].heading 一致",
                "深夜的出租屋".equals(sc0.get("heading")), String.valueOf(sc0.get("heading")));
        check("scenes[0].characters 是 [主角, 配角]",
                List.of("主角", "配角").equals(sc0.get("characters")), String.valueOf(sc0.get("characters")));

        List<Object> dlg = (List<Object>) sc0.get("dialogues");
        check("scenes[0].dialogues 长度=2", dlg.size() == 2, String.valueOf(dlg.size()));
        Map<String, Object> d0 = asMap(dlg.get(0));
        check("嵌套最深一层 dialogues[0].text 可达",
                "事情不能这样下去了。".equals(d0.get("text")), String.valueOf(d0.get("text")));
        check("嵌套最深一层 dialogues[0].emotion 可达",
                "坚定".equals(d0.get("emotion")), String.valueOf(d0.get("emotion")));

        // ---- 空集合不能被写成 null（下游 List.of() 语义不能丢） ----
        Map<String, Object> sc1 = asMap(scenes.get(1));
        check("scenes[1].dialogues 是空数组而非 null",
                sc1.get("dialogues") instanceof List<?> l && l.isEmpty(),
                String.valueOf(sc1.get("dialogues")));

        // ---- 标量类型 ----
        String e = Json.write(new WithEnum("q1", Severity.HIGH, true, 7, 0.25));
        check("枚举输出为名字字符串", e.contains("\"sev\":\"HIGH\""), e);
        check("null 枚举输出为 null 字面量",
                Json.write(new WithEnum("x", null, true, 1, 1.0)).contains("\"sev\":null"),
                Json.write(new WithEnum("x", null, true, 1, 1.0)));
        check("布尔输出裸字面量", e.contains("\"passed\":true"), e);
        check("整数输出裸字面量", e.contains("\"score\":7"), e);
        check("浮点输出裸字面量", e.contains("\"ratio\":0.25"), e);

        // ---- 既有调用点不得回归（real-model / volc-ark 插件大量写 Map） ----
        // 用 LinkedHashMap：Map.of 迭代顺序无保证，断言会假失败
        Map<String, Object> ordered = new LinkedHashMap<>();
        ordered.put("model", "silflow-v1");
        ordered.put("temperature", 0.7);
        String mapJson = Json.write(ordered);
        check("Map 路径未回归",
                "{\"model\":\"silflow-v1\",\"temperature\":0.7}".equals(mapJson), mapJson);

        Map<String, Object> esc0 = new LinkedHashMap<>();
        esc0.put("t", "a\"b\nc\\d");
        String esc = Json.write(esc0);
        check("字符串转义未回归", "{\"t\":\"a\\\"b\\nc\\\\d\"}".equals(esc), esc);

        check("List 路径未回归", "[1,2,3]".equals(Json.write(List.of(1, 2, 3))),
                Json.write(List.of(1, 2, 3)));
        check("对象数组未回归", "[\"a\",\"b\"]".equals(Json.write(new String[] {"a", "b"})),
                Json.write(new String[] {"a", "b"}));

        // ---- record 数组（StoryboardDto 形态：顶层 record 内含 List<record>） ----
        String arr = Json.write(List.of(new Dialogue("甲", "台词一", "平缓"),
                new Dialogue("乙", "台词二", "紧张")));
        check("record 列表序列化为对象数组",
                arr.startsWith("[{") && arr.contains("\"character\":\"甲\"") && arr.endsWith("}]"), arr);

        System.out.println();
        System.out.println("PASS=" + pass + "  FAIL=" + fail);
        if (fail > 0) {
            System.exit(1);
        }
    }
}
