package com.drama.plugin.real.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 可空值的 Map 构造。
 *
 * <p>存在的唯一理由：{@code Map.of(k, v)} **遇到 null 值直接 NPE**，而插件返回的 payload 里
 * 有些字段天然可能为空（例如分镜没给某个镜头的 {@code mood}）。
 * 用 "先拼 Map 再序列化" 的写法，比手写 JSON 字符串安全得多 ——
 * 手写 {@code "{\"prompt\":\"" + prompt + "\"}"} 一旦 prompt 里含引号或换行就会产出**非法 JSON**，
 * 而非法 JSON 的后果是下游 {@code Json.readObject} 解析失败，报错点离真正的肇事处十万八千里。
 */
final class Maps {

    private Maps() {
    }

    /** 交替传入 key/value；value 可为 null。 */
    static Map<String, Object> of(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
