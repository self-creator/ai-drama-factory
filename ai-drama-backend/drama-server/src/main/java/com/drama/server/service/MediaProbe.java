package com.drama.server.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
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
 * 媒体探针：用 ffmpeg/ffprobe 探真实时长、音轨数、分辨率。
 *
 * <p>存在两个理由，都很具体：
 * <ol>
 *   <li><b>实测时长</b>：字幕时间轴必须按实测配音时长累加，不能按字数估算（复盘 §1.3）。</li>
 *   <li><b>验收手段</b>：接口 200 / 状态 COMPLETED **都可能掩盖"没有声音的成片"**，
 *       只有 {@code ffmpeg -i} 探产物本身才能发现（复盘 §1.1）。</li>
 * </ol>
 *
 * <p>⚠ 实现上刻意避开了复盘 §2.3 那个最贵的坑：**绝不 {@code redirectErrorStream(true)}
 * 之后不读管道**——ffmpeg 每 0.5 秒一行进度，写满 64KB 管道缓冲后会阻塞在 write 上，
 * {@code waitFor} 永远等不到退出，表现为"无错误日志、无超时、阶段静默卡死十几分钟"。
 * 这里用 {@code redirectOutput(文件)} + {@code -nostats -loglevel error}。
 */
@Service
public class MediaProbe {

    private static final Logger log = LoggerFactory.getLogger(MediaProbe.class);

    private static final Pattern DURATION = Pattern.compile("Duration:\\s*(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)");
    private static final Pattern STREAMS = Pattern.compile("Stream #\\d+:\\d+");

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    /** ffmpeg 路径：走 System property（插件侧同源），宿主这里也读同一个键。 */
    private String ffmpegPath() {
        String p = System.getProperty("drama.model.ffmpeg-path");
        if (p == null || p.isBlank()) {
            p = System.getenv("FFMPEG_PATH");
        }
        if (p == null || p.isBlank()) {
            // 兜底：仓库内自带的 .tools/ffmpeg
            Path candidate = Paths.get("..", ".tools", "ffmpeg", "ffmpeg.exe").toAbsolutePath().normalize();
            if (Files.isExecutable(candidate)) {
                return candidate.toString();
            }
            candidate = Paths.get(".tools", "ffmpeg", "ffmpeg.exe").toAbsolutePath().normalize();
            if (Files.isExecutable(candidate)) {
                return candidate.toString();
            }
            return "ffmpeg";
        }
        return p;
    }

    /**
     * 探测媒体时长（毫秒）。
     *
     * @return 探不到返回 {@code null} —— **不返回估算值**：把"探不到"和"值是估算的"混在一起，
     * 正是复盘 §1.3 那类问题的温床。调用方拿 null 时会显式标注"估算"。
     */
    public Long probeDurationMs(String uri) {
        Path file = toLocalPath(uri);
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        List<String> output = runFfmpegProbe(file);
        if (output == null) {
            return null;
        }
        for (String line : output) {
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

    /** 音轨数。用于验证"多音轨都被混入"（§1.1 的验收点）。 */
    public int probeAudioStreamCount(String uri) {
        Path file = toLocalPath(uri);
        if (file == null || !Files.isRegularFile(file)) {
            return 0;
        }
        List<String> output = runFfmpegProbe(file);
        if (output == null) {
            return 0;
        }
        int n = 0;
        for (String line : output) {
            if (line.contains("Audio:")) {
                n++;
            }
        }
        return n;
    }

    /** 文件字节数（"真实产物优先看体积"）。 */
    public long sizeOf(String uri) {
        Path file = toLocalPath(uri);
        if (file == null || !Files.isRegularFile(file)) {
            return 0;
        }
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ 内部

    private Path toLocalPath(String uri) {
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
        return Paths.get(uri);
    }

    /**
     * 跑一次 {@code ffmpeg -i <file>}，把输出收进文件再读回。
     *
     * <p>这就是 §2.3 的修法：**输出重定向到文件**，管道里没有东西可堵。
     */
    private List<String> runFfmpegProbe(Path file) {
        Path logFile = null;
        try {
            Path dir = Paths.get(dataDir, "work").toAbsolutePath();
            Files.createDirectories(dir);
            logFile = Files.createTempFile(dir, "probe-", ".log");

            List<String> cmd = new ArrayList<>();
            cmd.add(ffmpegPath());
            cmd.add("-hide_banner");
            // ⚠ 必须是 -loglevel info：Duration / Stream #.. / Audio: 这些**全是 info 级**，
            //   用 -loglevel error 会一条都不输出 ⇒ 时长恒为 null、音轨数恒为 0，
            //   成片复验会对**每一个真实成片**误判失败（静默的假阴性）。
            //   -nostats 只压掉每 0.5 秒的进度行，和上面这些关键行不是一回事。
            cmd.add("-nostats");
            cmd.add("-loglevel");
            cmd.add("info");
            cmd.add("-i");
            cmd.add(file.toString());
            cmd.add("-f");
            cmd.add("null");
            cmd.add("-");

            ProcessBuilder pb = new ProcessBuilder(cmd);
            // ★ 不合并 stderr 到 stdout 管道（合并了就必须有人读，否则死锁）
            pb.redirectErrorStream(false);
            pb.redirectOutput(logFile.toFile());
            pb.redirectError(logFile.toFile());
            Process p = pb.start();

            // 探测是短任务：10 秒足够，超时就杀掉，不让它拖住虚拟线程
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("[probe] ffmpeg 探测超时: {}", file.getFileName());
                return null;
            }
            return Files.readAllLines(logFile, StandardCharsets.UTF_8);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("[probe] ffmpeg 探测失败（{}）: {}", file.getFileName(), e.getMessage());
            return null;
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
}
