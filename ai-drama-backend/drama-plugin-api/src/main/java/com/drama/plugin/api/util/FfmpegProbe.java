package com.drama.plugin.api.util;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * ffmpeg 可用性探针，供各插件复用。
 *
 * <p>★ 两个必须守住的实现细节（都是踩过的坑）：
 *
 * <ol>
 *   <li><b>绝不 {@code redirectErrorStream(true)} 之后不读管道。</b>
 *       ffmpeg 会持续往 stderr 吐日志，写满约 64KB 的 OS 管道缓冲后永久阻塞在 write，
 *       {@code waitFor} 永远等不到退出 —— 表现为"没有错误、没有超时、静默卡死"。
 *       这里把两者都重定向到**文件**，管道里没有东西可堵。</li>
 *   <li><b>滤镜要按列取，不能整行 {@code contains}。</b>
 *       {@code ffmpeg -filters} 的一行是 {@code " T.. afade  A->A  ..."}，
 *       第一列是 flags。拿整行判断会让 {@code afade} 被 {@code afadeout} 之类的
 *       近似名误判为"存在"。</li>
 * </ol>
 *
 * <p>为什么值得单独查滤镜：同一条命令里，{@code subtitles}（需 libass 编译支持）
 * 和 {@code apad=whole_dur} 都属于"看着该有、其实未必有"的 —— 本机就是
 * 支持前者、不支持后者。不在自检里暴露，就要等上游跑到那一步才失败。
 */
public final class FfmpegProbe {

    private static final int TIMEOUT_SEC = 20;

    private FfmpegProbe() {
    }

    /**
     * @param what            该能力用 ffmpeg 做什么（写进结论）
     * @param requiredFilters 依赖的滤镜名，逐个校验
     */
    public static ProbeResult check(PluginContext ctx, String what, String... requiredFilters) {
        String exe = ctx.config("drama.model.ffmpeg-path", "FFMPEG_PATH", "ffmpeg");

        List<String> verLines;
        try {
            verLines = run(exe, "-version");
        } catch (RuntimeException e) {
            return ProbeResult.fail("ffmpeg 不可执行：" + exe + "（" + e.getMessage() + "）",
                    "设置 -Ddrama.model.ffmpeg-path 或环境变量 FFMPEG_PATH，或把 ffmpeg 放进 PATH");
        }
        String version = verLines.stream()
                .filter(l -> l.startsWith("ffmpeg version"))
                .findFirst()
                .map(String::trim)
                .orElse("(未取到版本行)");

        if (requiredFilters.length == 0) {
            return ProbeResult.ok("ffmpeg 可用，" + what + "所需依赖齐备", version);
        }

        List<String> filterLines;
        try {
            filterLines = run(exe, "-filters");
        } catch (RuntimeException e) {
            return ProbeResult.fail("读取 ffmpeg 滤镜列表失败：" + e.getMessage(), version);
        }
        Set<String> names = filterNames(filterLines);
        List<String> missing = new ArrayList<>();
        for (String f : requiredFilters) {
            if (!names.contains(f)) {
                missing.add(f);
            }
        }
        if (!missing.isEmpty()) {
            return ProbeResult.fail("ffmpeg 缺少本能力必需的滤镜：" + String.join(", ", missing), version);
        }
        return ProbeResult.ok("ffmpeg 可用，" + what + "所需依赖齐备（含滤镜 "
                + String.join("/", requiredFilters) + "）", version);
    }

    private static List<String> run(String exe, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(exe);
        cmd.addAll(List.of(args));

        Path log = null;
        try {
            log = Files.createTempFile("ffprobe-", ".log");
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(false);
            pb.redirectOutput(log.toFile());
            pb.redirectError(log.toFile());

            Process p = pb.start();
            if (!p.waitFor(TIMEOUT_SEC, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IllegalStateException("ffmpeg 无响应（超过 " + TIMEOUT_SEC + "s）");
            }
            if (p.exitValue() != 0) {
                String tail = Files.readAllLines(log, StandardCharsets.UTF_8).stream()
                        .reduce((a, b) -> b).orElse("");
                throw new IllegalStateException("ffmpeg 退出码 " + p.exitValue() + "：" + tail);
            }
            return Files.readAllLines(log, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("被中断", e);
        } finally {
            if (log != null) {
                try {
                    Files.deleteIfExists(log);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响结论
                }
            }
        }
    }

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
