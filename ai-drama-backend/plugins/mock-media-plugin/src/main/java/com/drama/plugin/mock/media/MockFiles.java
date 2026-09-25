package com.drama.plugin.mock.media;

import com.drama.plugin.api.PluginContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * mock 产物落盘工具。
 *
 * <p>★ 这里有一个必须理解的设计：mock **真的要写文件**，而且体积是固定的
 * （假 mp4 = 180 字节、假 mp3 = 111 字节，与 README 记录一致）。
 *
 * <p>为什么不让它返回一个"空 URI"了事？因为流水线下游（合成、探时长、分发）
 * 都按"文件确实存在"编程。如果 mock 不落盘，整条链路在 mock 下跑通、
 * 一换真实 provider 就大面积失败，mock 就失去了它的全部价值。
 *
 * <p>反过来，**固定且明显偏小**的体积是刻意的：它是"接口全绿但产物是假的"最快的照妖镜——
 * 真视频约 2.9MB、真配音约 40KB，任何人扫一眼 {@code /api/dramas/{id}/assets} 的 sizeBytes
 * 就能立刻判断当前跑的是不是 mock。
 */
final class MockFiles {

    private MockFiles() {
    }

    /** 写入占位文件并返回 file:// URI。 */
    static Path writePlaceholder(PluginContext ctx, String relativeName, String content) throws IOException {
        Path target = ctx.mediaDir().resolve(relativeName);
        Files.createDirectories(target.getParent());
        Files.write(target, content.getBytes(StandardCharsets.UTF_8));
        return target.toAbsolutePath();
    }

    static String toUri(Path path) {
        return path.toUri().toString();
    }

    /** 假 mp4：180 字节。内容带明确标识，肉眼可辨。 */
    static String fakeMp4Body(String tag) {
        return "MOCK-MP4 " + tag + " "
                + "0".repeat(Math.max(0, 160 - tag.length()));
    }

    /** 假 mp3：111 字节。 */
    static String fakeMp3Body(String tag) {
        return "MOCK-MP3 " + tag + " "
                + "0".repeat(Math.max(0, 91 - tag.length()));
    }

    static long sizeOf(PluginContext ctx, String relativeName) {
        try {
            Path p = ctx.mediaDir().resolve(relativeName);
            return Files.exists(p) ? Files.size(p) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    /**
     * demo 档专用：用 ffmpeg 合成一个**真的带音轨**的小 mp4（320x240 纯色 + 正弦音轨）。
     *
     * <p>为什么需要它：mock 的默认成片是 180 字节的假 mp4、不含音轨，因此
     * {@code ComposeStageHandler} 的成片复验门会**按设计**判定 COMPOSE 失败
     * （README §1.1 / 第 370 行）。那对"验证复验门有效"是对的，但会挡住
     * "把 11 道工序完整跑通做演示"这一诉求。
     *
     * <p>所以这里给一个**显式开关**（{@code drama.demo.synth-media=true}）：
     * 只有 demo 档才产出带音轨的真实小文件，默认档行为一字不改。
     * 复验门本身**不做任何特判**——它照旧用 ffmpeg 探产物本身，只是这次探到的确实有音轨。
     *
     * <p>产物约 180KB（实测 2s ≈ 19.8KB），与真成片 ~2.9MB 仍一眼可辨；meta 里带
     * {@code synth:true} 标识。★ 输出重定向到文件而非管道，规避复盘 §2.3 的管道写满死锁。
     */
    static long synthMp4(Path target, String ffmpeg, int seconds, String tag) throws IOException {
        Files.createDirectories(target.getParent());
        Path log = Files.createTempFile(target.getParent(), "mock-synth-", ".log");
        try {
            List<String> cmd = List.of(
                    ffmpeg, "-y", "-hide_banner", "-nostats", "-loglevel", "error",
                    "-f", "lavfi", "-i", "color=c=0x101828:s=320x240:r=12:d=" + seconds,
                    "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100:duration=" + seconds,
                    "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-b:a", "64k", "-shortest",
                    "-metadata", "comment=drama-demo-synth:" + tag,
                    target.toString());
            ProcessBuilder pb = new ProcessBuilder(cmd);
            // 合并 stderr→stdout 后**必须**有地方消化它；这里落到文件，管道里没有东西可堵（§2.3）
            pb.redirectErrorStream(true);
            pb.redirectOutput(log.toFile());
            Process p = pb.start();
            if (!p.waitFor(60, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("mock 合成超时（60s）");
            }
            if (p.exitValue() != 0) {
                throw new IOException("mock 合成失败 exit=" + p.exitValue() + "：" + tailOf(log));
            }
            return Files.size(target);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("mock 合成被中断", e);
        } finally {
            Files.deleteIfExists(log);
        }
    }

    private static String tailOf(Path log) {
        try {
            List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
            int from = Math.max(0, lines.size() - 4);
            return String.join(" | ", lines.subList(from, lines.size()));
        } catch (IOException e) {
            return "(日志不可读)";
        }
    }
}
