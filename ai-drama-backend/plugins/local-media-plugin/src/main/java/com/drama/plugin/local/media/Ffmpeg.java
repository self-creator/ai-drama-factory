package com.drama.plugin.local.media;

import com.drama.plugin.api.PluginContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ffmpeg 的薄封装：探测 + 执行。
 *
 * <p>★ 刻意复刻 {@code MediaProbe} 的防坑做法，因为它踩的是同一个坑（复盘 §2.3）：
 * <b>绝不 {@code redirectErrorStream(true)} 之后不读管道</b>。ffmpeg 每 0.5 秒吐一行进度，
 * 64KB 管道缓冲写满后它会阻塞在 write 上，{@code waitFor} 永远等不到退出 ——
 * 表现为"没有错误日志、没有超时、阶段静默卡死十几分钟"。
 * 这里的解法是把 stdout/stderr 都重定向到**文件**，管道里没有东西可堵。
 *
 * <p>另一处必须守住的：探测要 {@code -loglevel info}。{@code Duration} / {@code Stream #}
 * 这些关键行**全是 info 级**，用 {@code -loglevel error} 会一条都不输出 ⇒
 * 时长恒为 null、音轨数恒为 0，于是"对每一个真实产物都误判失败"（静默的假阴性）。
 * {@code -nostats} 只压掉每 0.5 秒的进度行，与上面这些关键行不是一回事。
 */
final class Ffmpeg {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Ffmpeg.class);

    private static final Pattern DURATION =
            Pattern.compile("Duration:\\s*(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)");
    private static final Pattern RESOLUTION = Pattern.compile(",\\s*(\\d{2,5})x(\\d{2,5})");
    private static final Pattern FPS = Pattern.compile("([\\d.]+)\\s*fps");
    private static final Pattern BLACK_DUR = Pattern.compile("black_duration:([\\d.]+)");
    private static final Pattern SILENCE_START = Pattern.compile("silence_start:\\s*([\\d.]+)");
    private static final Pattern SILENCE_END =
            Pattern.compile("silence_end:\\s*([\\d.]+)\\s*\\|\\s*silence_duration:\\s*([\\d.]+)");

    private final String exe;
    private final Path workDir;

    private Ffmpeg(String exe, Path workDir) {
        this.exe = exe;
        this.workDir = workDir;
    }

    static Ffmpeg of(PluginContext ctx) {
        return new Ffmpeg(resolveExe(ctx), ctx.workDir());
    }

    String exe() {
        return exe;
    }

    /** 命令前缀：{@code -nostdin} 防止 ffmpeg 抢标准输入（批量调用时会互相干扰）。 */
    List<String> base(String... head) {
        List<String> cmd = new ArrayList<>();
        cmd.add(exe);
        cmd.add("-nostdin");
        cmd.add("-hide_banner");
        cmd.add("-nostats");
        cmd.addAll(List.of(head));
        return cmd;
    }

    // ------------------------------------------------------------------ 执行

    /** 一次 ffmpeg 调用的结果。日志尾部留给失败时排查用。 */
    record Result(int exitCode, List<String> output) {
        boolean ok() {
            return exitCode == 0;
        }

        String tail(int lines) {
            int from = Math.max(0, output.size() - lines);
            return String.join(" | ", output.subList(from, output.size()));
        }
    }

    /** 跑一次真实转码/合成。超时则强杀，退出码记 -1（**不静默当成功**）。 */
    Result exec(List<String> cmd, int timeoutSec) {
        return run(cmd, timeoutSec, true);
    }

    /**
     * 探测媒体。用 {@code ffmpeg -i <file>}（不带输出文件）——它打印完 Duration/Stream 后
     * 会以"没有指定输出文件"退出，**退出码非 0 是预期的**，所以只读日志不看退出码。
     */
    List<String> inspect(Path media) {
        if (media == null || !Files.isRegularFile(media)) {
            return List.of();
        }
        return run(base("-loglevel", "info", "-i", media.toAbsolutePath().toString()), 30, false).output();
    }

    private Result run(List<String> cmd, int timeoutSec, boolean keepLog) {
        Path logFile = null;
        try {
            Files.createDirectories(workDir);
            logFile = Files.createTempFile(workDir, "ff-", ".log");

            ProcessBuilder pb = new ProcessBuilder(cmd);
            // ★ 不合并到管道（合并了就必须有人持续读，否则死锁）；两者都落文件
            pb.redirectErrorStream(false);
            pb.redirectOutput(logFile.toFile());
            pb.redirectError(logFile.toFile());

            Process p = pb.start();
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("[local] ffmpeg 超时（{}s）: {}", timeoutSec, String.join(" ", cmd));
                return new Result(-1, List.of("timeout after " + timeoutSec + "s"));
            }
            List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            if (keepLog && p.exitValue() != 0) {
                // 失败的日志留在 workDir，人可以去翻完整原因
                Path kept = workDir.resolve("ff-fail-" + System.currentTimeMillis() + ".log");
                Files.copy(logFile, kept);
                log.warn("[local] ffmpeg 退出码 {}，完整日志: {}", p.exitValue(), kept);
            }
            return new Result(p.exitValue(), lines);
        } catch (IOException e) {
            log.warn("[local] ffmpeg 启动失败（{}）: {}", exe, e.getMessage());
            return new Result(-2, List.of("io error: " + e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(-3, List.of("interrupted"));
        } finally {
            if (logFile != null) {
                try {
                    Files.deleteIfExists(logFile);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响主流程
                }
            }
        }
    }

    // ------------------------------------------------------------------ 解析

    /** 实测时长（毫秒）。探不到返回 {@code null} —— **不返回估算值**（复盘 §1.3）。 */
    Long durationMs(Path media) {
        return parseDurationMs(inspect(media));
    }

    static Long parseDurationMs(List<String> lines) {
        for (String line : lines) {
            Matcher m = DURATION.matcher(line);
            if (m.find()) {
                long h = Long.parseLong(m.group(1));
                long min = Long.parseLong(m.group(2));
                double sec = Double.parseDouble(m.group(3));
                return h * 3_600_000L + min * 60_000L + Math.round(sec * 1000);
            }
        }
        return null;
    }

    /** 视频流的特征串（含编码/分辨率/fps），没有视频流返回 {@code null}。 */
    static String videoLine(List<String> lines) {
        for (String line : lines) {
            if (line.contains("Stream #") && line.contains("Video:")) {
                return line;
            }
        }
        return null;
    }

    static int countAudioStreams(List<String> lines) {
        int n = 0;
        for (String line : lines) {
            if (line.contains("Stream #") && line.contains("Audio:")) {
                n++;
            }
        }
        return n;
    }

    static int[] parseResolution(String videoLine) {
        if (videoLine == null) {
            return null;
        }
        Matcher m = RESOLUTION.matcher(videoLine);
        if (m.find()) {
            return new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))};
        }
        return null;
    }

    static Double parseFps(String videoLine) {
        if (videoLine == null) {
            return null;
        }
        Matcher m = FPS.matcher(videoLine);
        return m.find() ? Double.parseDouble(m.group(1)) : null;
    }

    // ------------------------------------------------------------------ 滤镜类检测

    /**
     * 黑帧检测：返回总黑帧秒数。
     *
     * <p>整帧纯黑通常意味着"生成失败但文件是合法的"——接口全绿、能播放，只有画面是黑的。
     * 这是本地技术质检能抓到、而"拿分镜文字打分"永远抓不到的一类事故。
     */
    double blackSeconds(Path video, double minDurSec, double pixTh) {
        String filter = "blackdetect=d=" + minDurSec + ":pix_th=" + pixTh;
        List<String> out = run(base("-loglevel", "info", "-i", video.toAbsolutePath().toString(),
                "-vf", filter, "-an", "-f", "null", "-"), 120, false).output();
        double total = 0;
        for (String line : out) {
            Matcher m = BLACK_DUR.matcher(line);
            if (m.find()) {
                total += Double.parseDouble(m.group(1));
            }
        }
        return total;
    }

    /** 静音检测：返回 {@code [startSec, durationSec]} 列表（阈值默认 -40dB / 0.5s）。 */
    List<double[]> silenceRanges(Path media, double noiseDb, double minDurSec) {
        String filter = "silencedetect=n=" + noiseDb + "dB:d=" + minDurSec;
        List<String> out = run(base("-loglevel", "info", "-i", media.toAbsolutePath().toString(),
                "-af", filter, "-vn", "-f", "null", "-"), 120, false).output();
        List<double[]> ranges = new ArrayList<>();
        double pendingStart = -1;
        for (String line : out) {
            Matcher mEnd = SILENCE_END.matcher(line);
            if (mEnd.find()) {
                double end = Double.parseDouble(mEnd.group(1));
                double dur = Double.parseDouble(mEnd.group(2));
                double start = pendingStart >= 0 ? pendingStart : end - dur;
                ranges.add(new double[]{start, dur});
                pendingStart = -1;
                continue;
            }
            Matcher mStart = SILENCE_START.matcher(line);
            if (mStart.find()) {
                pendingStart = Double.parseDouble(mStart.group(1));
            }
        }
        // 只有 silence_start 没有 end 的情况：静音一直持续到结尾
        if (pendingStart >= 0) {
            Long total = parseDurationMs(out);
            if (total != null) {
                ranges.add(new double[]{pendingStart, total / 1000.0 - pendingStart});
            }
        }
        return ranges;
    }

    // ------------------------------------------------------------------ 路径

    /** ffmpeg 可执行文件：系统属性 → 环境变量 → 仓库内自带的 .tools/ffmpeg。 */
    private static String resolveExe(PluginContext ctx) {
        String p = ctx.config("drama.model.ffmpeg-path", "FFMPEG_PATH", null);
        if (p != null && !p.isBlank()) {
            return p;
        }
        List<String> candidates = List.of(
                Paths.get("..", ".tools", "ffmpeg", "ffmpeg.exe").toString(),
                Paths.get(".tools", "ffmpeg", "ffmpeg.exe").toString(),
                Paths.get("..", ".tools", "ffmpeg", "ffmpeg").toString(),
                Paths.get(".tools", "ffmpeg", "ffmpeg").toString());
        for (String rel : candidates) {
            Path c = Paths.get(rel).toAbsolutePath().normalize();
            if (Files.isExecutable(c)) {
                return c.toString();
            }
        }
        // 交给 PATH（Linux/macOS 常见）
        return "ffmpeg";
    }
}
