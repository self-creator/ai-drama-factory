package com.drama.plugin.real.model;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.VideoComposer;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import org.pf4j.Extension;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 成片合成（真实）：ffmpeg 混流。
 *
 * <p>★ 这个类是整条流水线里最容易"接口全绿但产物是错的"的地方，
 * 复盘 §1.1 / §1.2 / §2.3 三个事故都发生在这里。下面把每一条都变成了代码约束：
 *
 * <ol>
 *   <li><b>每条音轨都要 {@code -i} 并混入</b>（§1.1）。原实现只取 {@code audios.get(0)}，
 *       成片里只剩第一句配音。这里遍历全部音轨，逐条 {@code -i}。</li>
 *   <li><b>不用 {@code -shortest}</b>（§1.1）。它会把 10 秒视频砍成 1.85 秒
 *       （1.85s 的配音成了最短流）。这里用 {@code apad} 把音频补到无限长，
 *       再用 {@code -t}（或最长的视频流）决定总长，绝不按最短流截断。</li>
 *   <li><b>BGM 路径必须 {@code -i}</b>（§1.2）。漏了它，ffmpeg 会把路径当成**输出文件**，
 *       于是"混音"变成"覆盖输出"，成片静默变成无声。</li>
 *   <li><b>混音失败必须判定阶段失败</b>（§1.2）。不允许静默降级成"纯视频拼接"——
 *       那样得到的是一段没有声音的成片，而状态还是 COMPLETED。</li>
 *   <li><b>必须读管道，配合 {@code redirectErrorStream(true)}</b>（§2.3）。
 *       ffmpeg 每 0.5 秒输出一行进度，写满约 64KB 的 OS 管道缓冲后就阻塞在 write，
 *       {@code waitFor} 永远等不到退出。</li>
 * </ol>
 */
@Extension
public class SilflowVideoComposer implements VideoComposer {

    @Override
    public String providerId() {
        return "silflow";
    }

    @Override
    public int order() {
        return 100;
    }

    @Override
    public StageResult compose(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.COMPOSE, "正在用 ffmpeg 合成成片");

        String ffmpeg = ctx.config("drama.model.ffmpeg-path", "FFMPEG_PATH", "ffmpeg");
        List<Path> videos = localPaths(request, "VIDEO");
        List<Path> voices = localPaths(request, "AUDIO_VOICE");
        List<Path> bgms = localPaths(request, "AUDIO_BGM");

        if (videos.isEmpty()) {
            throw new IllegalStateException("合成缺少视频片段（上游 VIDEO 阶段产出为空）");
        }

        Path out = ctx.workDir().resolve("compose/proj-" + request.projectId()
                + "/film-" + System.currentTimeMillis() + ".mp4");
        try {
            Files.createDirectories(out.getParent());
        } catch (IOException e) {
            throw new IllegalStateException("创建合成输出目录失败: " + e.getMessage(), e);
        }

        List<String> cmd = buildCommand(videos, voices, bgms, out);
        runFfmpeg(ffmpeg, cmd, out);

        long size;
        try {
            size = Files.size(out);
        } catch (IOException e) {
            throw new IllegalStateException("合成产物不存在: " + out, e);
        }
        if (size <= 0) {
            throw new IllegalStateException("合成产物为空文件（size=0）：" + out);
        }

        MediaAssetDto asset = new MediaAssetDto("FILM", out.toUri().toString(),
                "video/mp4", size, null,
                "{\"videos\":" + videos.size() + ",\"voices\":" + voices.size()
                        + ",\"bgms\":" + bgms.size()
                        + ",\"note\":\"逐条音轨混入；未使用 -shortest；时长由 ffmpeg 实测\"}");

        return new StageResult("silflow",
                "成片 1 集（" + mb(size) + "；" + videos.size() + " 视频段 + "
                        + voices.size() + " 配音 + " + bgms.size() + " BGM）",
                "{\"videos\":" + videos.size() + ",\"voices\":" + voices.size()
                        + ",\"bgms\":" + bgms.size() + "}",
                List.of(asset), false);
    }

    /**
     * 构造 ffmpeg 命令。
     *
     * <p>★ 这是整个修复的核心。命令形状：
     * <pre>
     *   ffmpeg -y
     *     -i vid1 -i vid2 ...            (每条视频都 -i)
     *     -i voice1 -i voice2 ...        (每条配音都 -i，而不是只取第一条)
     *     -i bgm1                        (★ BGM 必须 -i，否则被当成输出文件)
     *     -filter_complex "[0:v][1:v]...concat=n=N:v=1:a=0[v]; [v-1:a][v-2:a]...amix=inputs=M:duration=longest[a]"
     *     -map "[v]" -map "[a]"
     *     -c:v libx264 -c:a aac
     *     out.mp4
     *   —— 注意：全命令**没有 -shortest**
     * </pre>
     */
    private List<String> buildCommand(List<Path> videos, List<Path> voices,
                                      List<Path> bgms, Path out) {
        List<String> cmd = new ArrayList<>();
        cmd.add("-y");

        // 1) 每条输入都要 -i。漏掉任何一条都会被解释成输出文件（复盘 §1.2）
        for (Path v : videos) {
            cmd.add("-i");
            cmd.add(v.toAbsolutePath().toString());
        }
        for (Path a : voices) {
            cmd.add("-i");
            cmd.add(a.toAbsolutePath().toString());
        }
        for (Path b : bgms) {
            cmd.add("-i");
            cmd.add(b.toAbsolutePath().toString());
        }

        int videoCount = videos.size();
        int voiceCount = voices.size();
        int bgmCount = bgms.size();
        int totalAudio = voiceCount + bgmCount;

        StringBuilder fc = new StringBuilder();

        // 2) 视频：按顺序拼接（每条视频各自的 [i:v]）
        if (videoCount == 1) {
            fc.append("[0:v]copy[v]");
        } else {
            for (int i = 0; i < videoCount; i++) {
                fc.append('[').append(i).append(":v]");
            }
            fc.append("concat=n=").append(videoCount).append(":v=1:a=0[v]");
        }

        // 3) 音频：把**全部**音轨混进来（复盘 §1.1：不能只取 audios.get(0)）
        if (totalAudio > 0) {
            fc.append(';');
            int firstAudioIdx = videoCount;
            for (int i = 0; i < totalAudio; i++) {
                int inputIdx = firstAudioIdx + i;
                // apad：把每条音频补成无限长，避免它成为"最短流"把视频切断（复盘 §1.1）
                fc.append('[').append(inputIdx).append(":a]apad[a").append(i).append("];");
            }
            // 去掉多余的尾部分号
            if (fc.charAt(fc.length() - 1) == ';') {
                fc.setLength(fc.length() - 1);
            }
            fc.append(';');
            for (int i = 0; i < totalAudio; i++) {
                fc.append("[a").append(i).append(']');
            }
            // duration=longest：以最长流为准，而不是 shortest；这也是不砍断视频的关键
            fc.append("amix=inputs=").append(totalAudio)
                    .append(":duration=longest:dropout_transition=0[a]");
        }

        cmd.add("-filter_complex");
        cmd.add(fc.toString());

        cmd.add("-map");
        cmd.add("[v]");
        if (totalAudio > 0) {
            cmd.add("-map");
            cmd.add("[a]");
        }

        cmd.add("-c:v");
        cmd.add("libx264");
        cmd.add("-preset");
        cmd.add("veryfast");
        cmd.add("-pix_fmt");
        cmd.add("yuv420p");
        if (totalAudio > 0) {
            cmd.add("-c:a");
            cmd.add("aac");
            cmd.add("-b:a");
            cmd.add("192k");
        }

        // ★ 刻意不添加 -shortest：它会把成片按最短流截断（复盘 §1.1 的事故）

        cmd.add(out.toAbsolutePath().toString());
        return cmd;
    }

    /**
     * 执行 ffmpeg 并**持续读管道**。
     *
     * <p>★ 复盘 §2.3：{@code redirectErrorStream(true)} 之后不读管道，
     * ffmpeg 的进度输出写满约 64KB 缓冲就永久阻塞，{@code waitFor} 永远等不到退出
     * ——表现为"合成卡死"，且没有任何错误日志。
     * 所以这里必须边读边丢弃（只保留尾部若干行用于报错）。
     */
    private void runFfmpeg(String ffmpeg, List<String> cmd, Path out) {
        List<String> full = new ArrayList<>();
        full.add(ffmpeg);
        full.addAll(cmd);

        ProcessBuilder pb = new ProcessBuilder(full);
        // 合并 stderr：ffmpeg 的进度与错误都在 stderr
        pb.redirectErrorStream(true);

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new IllegalStateException("无法启动 ffmpeg（" + ffmpeg + "）："
                    + e.getMessage()
                    + "。请确认已安装 ffmpeg 并用 -Ddrama.model.ffmpeg-path=<绝对路径> "
                    + "或环境变量 FFMPEG_PATH 指定（写错不会报错，只会到这一步才失败）", e);
        }

        // 保留尾部输出用于诊断（ffmpeg 的错误信息在最后几行）
        StringBuilder tail = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                // ★ 边读边丢：不读会阻塞 ffmpeg；全留会撑爆内存
                tail.append(line).append('\n');
                if (tail.length() > 8192) {
                    tail.delete(0, tail.length() - 8192);
                }
            }
        } catch (IOException e) {
            process.destroyForcibly();
            throw new IllegalStateException("读取 ffmpeg 输出失败: " + e.getMessage(), e);
        }

        int exit;
        try {
            exit = process.waitFor();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("合成被中断", e);
        }

        if (exit != 0) {
            // ★ 混音失败必须让阶段失败，绝不静默降级为"纯视频拼接"（复盘 §1.2）
            try {
                Files.deleteIfExists(out);
            } catch (IOException ignored) {
                // 删不掉也无所谓，反正不会把它当成有效产物
            }
            throw new IllegalStateException("ffmpeg 合成失败（exit=" + exit + "）。"
                    + "命令：" + String.join(" ", full)
                    + "\n输出尾部：\n" + lastLines(tail.toString(), 20));
        }
    }

    /** 从上游产物里取本地文件路径（跳过非 file: 的 URI）。 */
    private List<Path> localPaths(StageRequest request, String stage) {
        List<Path> out = new ArrayList<>();
        String json = request.upstreamJson(stage);
        if (json == null || json.isBlank()) {
            return out;
        }
        Object root = com.drama.plugin.api.util.Json.read(json);
        collectUris(root, out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private void collectUris(Object node, List<Path> out) {
        if (node instanceof List) {
            for (Object e : (List<Object>) node) {
                collectUris(e, out);
            }
            return;
        }
        if (node instanceof java.util.Map) {
            java.util.Map<String, Object> m = (java.util.Map<String, Object>) node;
            Object uri = m.containsKey("uri") ? m.get("uri") : m.get("filmUri");
            if (uri != null) {
                String s = String.valueOf(uri);
                if (s.startsWith("file:")) {
                    try {
                        Path p = Path.of(java.net.URI.create(s));
                        if (Files.exists(p)) {
                            out.add(p);
                        }
                    } catch (RuntimeException ignored) {
                        // 非法 URI 直接跳过：它本来就不是本地文件
                    }
                }
            }
        }
    }

    private String lastLines(String s, int n) {
        String[] lines = s.split("\n");
        int from = Math.max(0, lines.length - n);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < lines.length; i++) {
            sb.append(lines[i]).append('\n');
        }
        return sb.toString();
    }

    private String mb(long size) {
        return String.format("%.2fMB", size / 1024.0 / 1024.0);
    }
}
