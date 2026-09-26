package com.drama.plugin.local.media;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 本地能力的连通性自检。
 *
 * <p>本地能力不依赖网络、不依赖 API key，它的失败模式几乎只有一种：**ffmpeg 不可用**。
 * 所以自检查三件事——可执行文件在不在、跑不跑得起来、**要用的滤镜有没有**。
 * 三件事都是毫秒级、零成本的，与 {@link com.drama.plugin.api.Probeable} 的纪律一致。
 *
 * <p>★ 滤镜检查不是多余的：同一条 ffmpeg 命令里，{@code subtitles}（需 libass 编译支持）
 * 和 {@code apad=whole_dur} 都属于"看着该有、其实未必有"的滤镜 ——
 * 本机就是**支持前者、不支持后者**。不在自检里查出来，就要等上游跑到那一步才失败，
 * 那时已经烧掉了几分钟和几毛钱。
 */
final class LocalProbe {

    private LocalProbe() {
    }

    /**
     * 探测 ffmpeg 可用性与指定滤镜。
     *
     * @param what            这个能力靠 ffmpeg 做什么（写进结论，让用户知道探的是什么）
     * @param requiredFilters 该能力依赖的滤镜名，逐个校验存在性
     */
    static ProbeResult ffmpeg(PluginContext ctx, String what, String... requiredFilters) {
        Ffmpeg ff;
        try {
            ff = Ffmpeg.of(ctx);
        } catch (Exception e) {
            return ProbeResult.fail("无法定位 ffmpeg: " + e.getMessage(),
                    "检查 -Ddrama.model.ffmpeg-path 或环境变量 FFMPEG_PATH");
        }

        String exe = ff.exe();
        try {
            Path p = Paths.get(exe);
            if (!Files.isRegularFile(p)) {
                return ProbeResult.fail("ffmpeg 可执行文件不存在: " + exe,
                        "检查 -Ddrama.model.ffmpeg-path 或环境变量 FFMPEG_PATH");
            }
        } catch (RuntimeException e) {
            return ProbeResult.fail("ffmpeg 路径非法: " + exe);
        }

        Ffmpeg.Result ver = ff.exec(ff.base("-version"), 20);
        if (!ver.ok()) {
            return ProbeResult.fail("ffmpeg 无法执行（exit=" + ver.exitCode() + "）", ver.tail(3));
        }
        String version = ver.output().stream()
                .filter(l -> l.startsWith("ffmpeg version"))
                .findFirst()
                .map(String::trim)
                .orElse("(未取到版本行)");

        if (requiredFilters.length == 0) {
            return ProbeResult.ok("ffmpeg 可用，" + what + "所需依赖齐备", version);
        }

        Ffmpeg.Result filters = ff.exec(ff.base("-filters"), 20);
        if (!filters.ok()) {
            return ProbeResult.fail("读取 ffmpeg 滤镜列表失败（exit=" + filters.exitCode() + "）", version);
        }
        Set<String> names = filterNames(filters.output());
        List<String> missing = new ArrayList<>();
        for (String f : requiredFilters) {
            if (!names.contains(f)) {
                missing.add(f);
            }
        }
        if (!missing.isEmpty()) {
            return ProbeResult.fail("ffmpeg 缺少本能力必需的滤镜: " + String.join(", ", missing),
                    version + "（已加载滤镜 " + names.size() + " 个）");
        }
        return ProbeResult.ok("ffmpeg 可用，" + what + "所需依赖齐备（含滤镜 "
                + String.join("/", requiredFilters) + "）", version);
    }

    /**
     * 解析 {@code ffmpeg -filters} 的输出，取滤镜名集合。
     *
     * <p>输出形如 {@code " T.. afade  A->A  Fade in/out input audio."}：
     * 第一列是 flags、第二列才是名字，所以必须按列取，不能拿整行做 contains
     * ——否则 {@code afade} 会被 {@code afadeout} 之类的近似名误判为存在。
     */
    private static Set<String> filterNames(List<String> lines) {
        Set<String> out = new HashSet<>();
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("Filters:") || t.startsWith("---")) {
                continue;
            }
            String[] parts = t.split("\\s+");
            if (parts.length >= 2) {
                out.add(parts[1]);
            }
        }
        return out;
    }
}
