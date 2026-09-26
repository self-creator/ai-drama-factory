package com.drama.plugin.local.media;

import com.drama.plugin.api.util.Json;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 上游产物的只读视图：从 {@code StageRequest.upstream} 的 payloadJson 里取"我真正需要的东西"。
 *
 * <p>存在的理由很具体：{@code payloadJson} 是跨阶段**唯一**的通道，而它的形状是嵌套的
 * （{@code {"count":1,"assets":[{"uri":"file:///…"}]}}）。上一轮 silflow 的视频合成就因为
 * "只认顶层 uri、不递归"而误报"上游 VIDEO 产出为空"，而视频其实就躺在磁盘上。
 * 所以这里一律**递归**收集，并且在 payload 拿不到时提供**扫盘兜底**。
 */
final class Upstream {

    private Upstream() {
    }

    // ------------------------------------------------------------------ 分镜

    /** 一个镜头的最小事实集（字段名与 {@code StoryboardDto.Shot} 的契约一致）。 */
    record Shot(int episodeNo, int sceneNo, int shotNo, int durationSec,
                String imagePrompt, String mood, List<String> lines) {
    }

    /**
     * 摊平 {@code episodes[].shots[]}，并给每个镜头补上 episodeNo。
     *
     * <p>分镜若不是合法 JSON 或没有 episodes，返回空列表 —— **由调用方显式失败**，
     * 不要在这里编造镜头（编造的镜头数正是 mock 质检"报 6 个镜头而实际 3 个"的根因）。
     */
    static List<Shot> shots(String storyboardJson) {
        List<Shot> out = new ArrayList<>();
        if (storyboardJson == null || storyboardJson.isBlank()) {
            return out;
        }
        Map<String, Object> root;
        try {
            root = Json.readObject(storyboardJson);
        } catch (RuntimeException e) {
            return out;
        }
        if (!(root.get("episodes") instanceof List<?> episodes)) {
            return out;
        }
        for (Object e : episodes) {
            if (!(e instanceof Map<?, ?> ep)) {
                continue;
            }
            int episodeNo = intOf(ep.get("episodeNo"), 1);
            if (!(ep.get("shots") instanceof List<?> shots)) {
                continue;
            }
            for (Object s : shots) {
                if (!(s instanceof Map<?, ?> shot)) {
                    continue;
                }
                out.add(new Shot(
                        episodeNo,
                        intOf(shot.get("sceneNo"), 1),
                        intOf(shot.get("shotNo"), 1),
                        intOf(shot.get("durationSec"), 0),
                        shot.get("imagePrompt") == null ? null : String.valueOf(shot.get("imagePrompt")),
                        shot.get("mood") == null ? null : String.valueOf(shot.get("mood")),
                        strings(shot.get("lines"))));
            }
        }
        return out;
    }

    /** 按镜头顺序取全部台词（TTS 与字幕都以它为切分依据）。 */
    static List<String> lines(String storyboardJson) {
        List<String> out = new ArrayList<>();
        for (Shot s : shots(storyboardJson)) {
            for (String l : s.lines()) {
                if (l != null && !l.isBlank()) {
                    out.add(l.trim());
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ 资产

    /**
     * 递归收集 payloadJson 里所有 {@code uri} 值（跳过空的与非 file:/http 的）。
     *
     * <p>递归是必须的：payload 形如 {@code {"count":N,"assets":[{"uri":"file:///…"}]}}，
     * 只认顶层字段会拿不到任何东西。
     */
    static List<String> uris(String payloadJson) {
        List<String> out = new ArrayList<>();
        if (payloadJson == null || payloadJson.isBlank()) {
            return out;
        }
        Object root;
        try {
            root = Json.read(payloadJson);
        } catch (RuntimeException e) {
            return out;
        }
        collectUris(root, out);
        return out;
    }

    private static void collectUris(Object node, List<String> out) {
        if (node instanceof Map<?, ?> m) {
            Object uri = m.get("uri");
            if (uri instanceof String s && !s.isBlank()) {
                out.add(s);
            }
            for (Object v : m.values()) {
                collectUris(v, out);
            }
        } else if (node instanceof List<?> list) {
            for (Object v : list) {
                collectUris(v, out);
            }
        }
    }

    /** 取 payloadJson 里的本地文件路径（跳过非 file: 的 URI，如公网 URL）。 */
    static List<Path> localPaths(String payloadJson) {
        List<Path> out = new ArrayList<>();
        for (String uri : uris(payloadJson)) {
            Path p = toLocalPath(uri);
            if (p != null && Files.isRegularFile(p)) {
                out.add(p);
            }
        }
        return out;
    }

    static Path toLocalPath(String uri) {
        if (uri == null || uri.isBlank()) {
            return null;
        }
        if (uri.startsWith("file:")) {
            try {
                return Paths.get(URI.create(uri));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        if (uri.contains("://")) {
            // 公网 URL（https 等）不是本地文件
            return null;
        }
        return Paths.get(uri);
    }

    // ------------------------------------------------------------------ 扫盘兜底

    /**
     * 扫盘兜底：在媒体根目录下找 {@code proj-<projectId>} 目录里的匹配文件。
     *
     * <p>为什么必须有这条路（而不是"兜底"）：宿主在 retry 时只恢复
     * SCRIPT / CHARACTER / STORYBOARD 三个阶段，VIDEO / TTS 的 payloadJson 会丢。
     * 但产物文件还在磁盘上 —— 只认 payload 就会让"复用已有资产重跑"永远失败。
     *
     * @param accept 文件名过滤器（小写）
     */
    static List<Path> scan(Path mediaDir, String projectId, java.util.function.Predicate<String> accept) {
        Map<String, Path> newest = new LinkedHashMap<>();
        if (mediaDir == null || !Files.isDirectory(mediaDir)) {
            return List.of();
        }
        String marker = "proj-" + projectId;
        try (Stream<Path> stream = Files.walk(mediaDir, 4)) {
            List<Path> dirs = stream
                    .filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().contains(marker))
                    .toList();
            for (Path dir : dirs) {
                try (Stream<Path> files = Files.list(dir)) {
                    files.filter(Files::isRegularFile)
                            .filter(p -> accept.test(p.getFileName().toString().toLowerCase()))
                            .forEach(p -> keepNewest(newest, p));
                }
            }
        } catch (IOException e) {
            // 扫盘失败不是致命错误：调用方会按"没找到"处理并如实报错。
            // 但已经扫到的要返回 —— 半途失败不该把已有结果丢掉。
            return new ArrayList<>(newest.values());
        }
        return new ArrayList<>(newest.values());
    }

    /**
     * ★ 同一逻辑产物的多份文件只保留**最新**的那份。
     *
     * <p>没有这一步，retry 之后的扫盘会把新旧产物**一起**拾回来。实测就撞上了：
     * 成片摘要是"1 集（1 视频段 + <b>2 配音</b> + 1 BGM）"—— 两段配音时长不同
     * （10.37s 与 10.58s），混进同一条音轨就是两个人同时说话。
     *
     * <p>产物文件名的规则是 {@code 前缀-<时间戳>.扩展名}，所以去掉末尾的长数字后缀
     * 即得逻辑组名（{@code voice-1790390089236.mp3} → {@code voice}）。
     * 分组键里保留了 {@code e1s1-shot1} 这类镜头标识，因此多镜头仍然各自取到自己的最新产物。
     */
    private static void keepNewest(Map<String, Path> newest, Path p) {
        String group = groupKey(p.getFileName().toString());
        Path cur = newest.get(group);
        if (cur == null) {
            newest.put(group, p);
            return;
        }
        try {
            if (Files.getLastModifiedTime(p).compareTo(Files.getLastModifiedTime(cur)) > 0) {
                newest.put(group, p);
            }
        } catch (IOException e) {
            newest.put(group, p);
        }
    }

    /** 去掉末尾的时间戳后缀，得到逻辑组名。 */
    static String groupKey(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String base = dot > 0 ? fileName.substring(0, dot) : fileName;
        return base.replaceAll("-\\d{6,}$", "");
    }

    // ------------------------------------------------------------------ 小工具

    private static int intOf(Object v, int fallback) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? fallback : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static List<String> strings(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> list) {
            for (Object o : list) {
                if (o != null) {
                    out.add(String.valueOf(o));
                }
            }
        } else if (v instanceof String s && !s.isBlank()) {
            out.add(s);
        }
        return out;
    }
}
