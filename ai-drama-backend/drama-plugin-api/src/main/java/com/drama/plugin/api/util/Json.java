package com.drama.plugin.api.util;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 JSON 读写工具。
 *
 * <p>为什么不用 Jackson：插件是独立 classloader，任何第三方依赖都可能与宿主版本打架
 * （shading 也会把 jar 撑大）。SPI 层只做"结构化的几个字段"，手写足够且零风险。
 *
 * <p>只支持：对象 / 数组 / 字符串 / 数字 / 枚举 / record / true / false / null。不支持转义外的扩展语法。
 */
public final class Json {

    private Json() {
    }

    // ---------------------------------------------------------------- encode

    public static String write(Object value) {
        StringBuilder sb = new StringBuilder();
        writeValue(value, sb);
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void writeValue(Object v, StringBuilder sb) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String s) {
            writeString(s, sb);
        } else if (v instanceof Number || v instanceof Boolean) {
            sb.append(v);
        } else if (v instanceof Enum<?> e) {
            // 枚举按名字输出（如 ComplianceDto.Severity.HIGH → "HIGH"），而不是 "HIGH(严重)"
            writeString(e.name(), sb);
        } else if (v instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeString(String.valueOf(e.getKey()), sb);
                sb.append(':');
                writeValue(e.getValue(), sb);
            }
            sb.append('}');
        } else if (v instanceof java.nio.file.Path p) {
            // Path 是 Iterable<Path>，落进 Iterable 分支会逐段递归直到爆栈——必须在其前面拦截
            writeString(p.toString(), sb);
        } else if (v instanceof Iterable<?> it) {
            sb.append('[');
            boolean first = true;
            for (Object o : it) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeValue(o, sb);
            }
            sb.append(']');
        } else if (v instanceof Object[] arr) {
            writeValue(List.of(arr), sb);
        } else if (v.getClass().isRecord()) {
            writeRecord(v, sb);
        } else {
            writeString(String.valueOf(v), sb);
        }
    }

    /**
     * record → {@code {"组件名":值,...}}。
     *
     * <p>SPI 层的 DTO（{@code ScriptDto}、{@code StoryboardDto} 等）全是 record，
     * 而 {@code record} 既不是 {@code Map} 也不是 {@code Iterable}，**也没有无参构造器**——
     * 早期版本漏了这个分支，导致插件产出的 payload 退化成 {@code ScriptDto[title=...]} 这种
     * Java {@code toString()} 文本，既不是合法 JSON，也让人工干预面板无法结构化编辑。
     *
     * <p>这里用反射读 record 的规范组件（Java 16+ 的 {@code getRecordComponents()}），
     * 从而在不引入 Jackson、不破坏"独立 classloader 零依赖"这一前提的情况下拿到正确 JSON。
     */
    private static void writeRecord(Object v, StringBuilder sb) {
        sb.append('{');
        RecordComponent[] comps = v.getClass().getRecordComponents();
        for (int i = 0; i < comps.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            writeString(comps[i].getName(), sb);
            sb.append(':');
            Object memberValue;
            try {
                Method accessor = comps[i].getAccessor();
                // SPI 层的 DTO 都是 public，但三方插件可能把 record 定义成包级私有；
                // 这里兜一层可访问性，避免"插件自己能编译、宿主序列化时才炸"。
                if (!accessor.canAccess(v)) {
                    accessor.setAccessible(true);
                }
                memberValue = accessor.invoke(v);
            } catch (IllegalAccessException | InvocationTargetException e) {
                throw new IllegalStateException("序列化 record 组件失败: "
                        + v.getClass().getName() + "." + comps[i].getName(), e);
            }
            writeValue(memberValue, sb);
        }
        sb.append('}');
    }

    private static void writeString(String s, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    // ---------------------------------------------------------------- decode

    /** 解析成一个 {@code Map<String,Object>}；不是对象则抛 {@link IllegalArgumentException}。 */
    public static Map<String, Object> readObject(String json) {
        Object v = read(json);
        if (v instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) m;
            return cast;
        }
        throw new IllegalArgumentException("不是 JSON 对象: " + preview(json));
    }

    public static Object read(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        Parser p = new Parser(json);
        p.skipWs();
        Object v = p.value();
        p.skipWs();
        return v;
    }

    /** 宽容取值：路径不存在或类型不符都返回 {@code fallback}。 */
    @SuppressWarnings("unchecked")
    public static Object get(Map<String, Object> map, String... path) {
        Object cur = map;
        for (String key : path) {
            if (!(cur instanceof Map<?, ?> m)) {
                return null;
            }
            cur = ((Map<String, Object>) m).get(key);
        }
        return cur;
    }

    public static String str(Map<String, Object> map, String... path) {
        Object v = get(map, path);
        return v == null ? null : String.valueOf(v);
    }

    public static int intVal(Map<String, Object> map, int fallback, String... path) {
        Object v = get(map, path);
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? fallback : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String preview(String s) {
        if (s == null) {
            return "null";
        }
        return s.length() <= 60 ? s : s.substring(0, 60) + "...";
    }

    private static final class Parser {
        private final String s;
        private int i;

        Parser(String s) {
            this.s = s;
        }

        void skipWs() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }

        Object value() {
            skipWs();
            if (i >= s.length()) {
                return null;
            }
            char c = s.charAt(i);
            return switch (c) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<>();
            i++; // {
            skipWs();
            if (i < s.length() && s.charAt(i) == '}') {
                i++;
                return m;
            }
            while (i < s.length()) {
                skipWs();
                String key = string();
                skipWs();
                expect(':');
                Object v = value();
                m.put(key, v);
                skipWs();
                if (i < s.length() && s.charAt(i) == ',') {
                    i++;
                } else {
                    expect('}');
                    break;
                }
            }
            return m;
        }

        List<Object> array() {
            List<Object> list = new ArrayList<>();
            i++; // [
            skipWs();
            if (i < s.length() && s.charAt(i) == ']') {
                i++;
                return list;
            }
            while (i < s.length()) {
                list.add(value());
                skipWs();
                if (i < s.length() && s.charAt(i) == ',') {
                    i++;
                } else {
                    expect(']');
                    break;
                }
            }
            return list;
        }

        String string() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') {
                    break;
                }
                if (c == '\\' && i < s.length()) {
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'u' -> {
                            sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                        }
                        default -> sb.append(e);
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        Object number() {
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
                i++;
            }
            String num = s.substring(start, i);
            if (num.isEmpty()) {
                throw new IllegalArgumentException("JSON 解析失败，位置 " + i);
            }
            if (num.indexOf('.') < 0 && num.indexOf('e') < 0 && num.indexOf('E') < 0) {
                return Long.parseLong(num);
            }
            return Double.parseDouble(num);
        }

        Object literal(String lit, Object val) {
            if (s.startsWith(lit, i)) {
                i += lit.length();
                return val;
            }
            throw new IllegalArgumentException("JSON 解析失败，位置 " + i);
        }

        void expect(char c) {
            skipWs();
            if (i >= s.length() || s.charAt(i) != c) {
                throw new IllegalArgumentException("JSON 期望 '" + c + "'，位置 " + i);
            }
            i++;
        }
    }
}
