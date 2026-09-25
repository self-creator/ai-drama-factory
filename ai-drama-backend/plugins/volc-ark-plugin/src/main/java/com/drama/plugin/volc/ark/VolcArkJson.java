package com.drama.plugin.volc.ark;

import com.drama.plugin.api.dto.ScriptDto;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 方舟插件的 JSON 解析与容错工具。
 *
 * <p>与 silflow 插件里的同类逻辑刻意**各自独立**：插件之间不共享运行时类。
 * 这不是重复——PF4J 的每个插件是独立 classloader，互相引用会让"换掉一个插件"
 * 变成"必须同时换掉另一个"，正好违背插件的初衷。
 */
final class VolcArkJson {

    private VolcArkJson() {
    }

    /** 从可能被 ```json 包裹的文本里抠出对象。 */
    static String extractObject(String text) {
        return balanced(text, '{', '}');
    }

    /** 从可能被 ```json 包裹的文本里抠出数组。 */
    static String extractArray(String text) {
        return balanced(text, '[', ']');
    }

    private static String balanced(String text, char open, char close) {
        String s = text == null ? "" : text.trim();
        int fence = s.indexOf("```");
        if (fence >= 0) {
            int start = s.indexOf('\n', fence);
            int end = s.indexOf("```", start + 1);
            if (start > 0 && end > start) {
                s = s.substring(start + 1, end).trim();
                if (s.startsWith("json")) {
                    s = s.substring(4).trim();
                }
            }
        }
        int from = s.indexOf(open);
        if (from < 0) {
            return open == '{' ? "{}" : "[]";
        }
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) {
                esc = false;
                continue;
            }
            if (c == '\\') {
                esc = true;
                continue;
            }
            if (c == '"') {
                inStr = !inStr;
                continue;
            }
            if (inStr) {
                continue;
            }
            if (c == open) {
                depth++;
            } else if (c == close) {
                depth--;
                if (depth == 0) {
                    return s.substring(from, i + 1);
                }
            }
        }
        return s.substring(from);
    }

    @SuppressWarnings("unchecked")
    static List<ScriptDto.Episode> parseEpisodes(Map<String, Object> root) {
        Object epsObj = root.get("episodes");
        if (!(epsObj instanceof List)) {
            throw new IllegalStateException("剧本 JSON 缺少 episodes 数组");
        }
        List<ScriptDto.Episode> episodes = new ArrayList<>();
        int idx = 1;
        for (Object e : (List<Object>) epsObj) {
            Map<String, Object> em = objectOf(e);
            int epNo = intOf(em.get("episodeNo"), idx);

            List<ScriptDto.Scene> scenes = new ArrayList<>();
            Object scObj = em.get("scenes");
            if (scObj instanceof List) {
                int si = 1;
                for (Object s : (List<Object>) scObj) {
                    Map<String, Object> sm = objectOf(s);

                    List<ScriptDto.Dialogue> dialogues = new ArrayList<>();
                    Object dObj = sm.get("dialogues");
                    if (dObj instanceof List) {
                        for (Object d : (List<Object>) dObj) {
                            Map<String, Object> dm = objectOf(d);
                            dialogues.add(new ScriptDto.Dialogue(
                                    str(dm.get("character"), "未知"),
                                    str(dm.get("text"), ""),
                                    str(dm.get("emotion"), "平静")));
                        }
                    }

                    scenes.add(new ScriptDto.Scene(
                            intOf(sm.get("sceneNo"), si++),
                            str(sm.get("heading"), "未命名场景"),
                            strings(sm.get("characters")),
                            dialogues,
                            str(sm.get("visualPrompt"), ""),
                            str(sm.get("mood"), "平缓")));
                }
            }
            episodes.add(new ScriptDto.Episode(epNo, str(em.get("title"), "第 " + epNo + " 集"),
                    str(em.get("synopsis"), null), scenes));
            idx++;
        }
        return episodes;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> objectOf(Object o) {
        if (o instanceof Map) {
            return (Map<String, Object>) o;
        }
        return new LinkedHashMap<>();
    }

    static List<String> strings(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List) {
            for (Object e : (List<?>) o) {
                if (e != null) {
                    out.add(String.valueOf(e));
                }
            }
        }
        return out;
    }

    static String str(Object o, String fallback) {
        String s = o == null ? null : String.valueOf(o);
        return (s == null || s.isBlank()) ? fallback : s;
    }

    static int intOf(Object o, int fallback) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? fallback : Integer.parseInt(String.valueOf(o));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static boolean boolOf(Object o, boolean fallback) {
        if (o instanceof Boolean b) {
            return b;
        }
        return o == null ? fallback : Boolean.parseBoolean(String.valueOf(o));
    }
}
