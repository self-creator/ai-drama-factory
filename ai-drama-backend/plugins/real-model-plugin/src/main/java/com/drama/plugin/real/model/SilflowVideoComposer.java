package com.drama.plugin.real.model;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.ProbeResult;
import com.drama.plugin.api.Probeable;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.VideoComposer;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageRequest;
import com.drama.plugin.api.dto.StageResult;
import com.drama.plugin.api.util.FfmpegProbe;
import org.pf4j.Extension;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 成片合成（真实）：ffmpeg 混流。
 *
 * <p>★ 这个类是整条流水线里最容易"接口全绿但产物是错的"的地方，
 * 复盘 §1.1 / §1.2 / §2.3 三个事故都发生在这里。下面把每一条都变成了代码约束：
 *
 * <ol>
 *   <li><b>每条音轨都要 {@code -i} 并混入</b>（§1.1）。原实现只取 {@code audios.get(0)}，
 *       成片里只剩第一句配音。这里遍历全部音轨，逐条 {@code -i}。</li>
 *   <li><b>不用 {@code -shortest}，改用 {@code -t} 封顶</b>（§1.1）。{@code -shortest}
 *       会按最短流截断（10s 视频被 1.85s 配音砍成 1.85s）；而且在
 *       {@code filter_complex} + 无限 {@code apad} 的组合下它**根本不生效**。
 *       所以这里用 {@code apad} 把音频补到无限长（确保音频永远不是最短流），
 *       再用输出端的 {@code -t <视频总时长>} 硬封顶。
 *       ★ 这两件事**必须成对出现**：只 {@code apad} 不 {@code -t}，滤镜图就永无终止，
 *       ffmpeg 会一直编码到 397 小时、文件涨到 133MB 后 OOM 崩溃
 *       （实测 {@code exit=-1073741819}）。详见 {@link #buildCommand}。</li>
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
public class SilflowVideoComposer implements VideoComposer, Probeable {

    /** 从 {@code ffmpeg -i} 的 stderr 里抠出 {@code Duration: HH:MM:SS.ss}。 */
    private static final Pattern DURATION =
            Pattern.compile("Duration:\\s*(\\d+):(\\d+):(\\d+(?:\\.\\d+)?)");

    @Override
    public String providerId() {
        return "silflow";
    }

    /**
     * 自检：成片合成**不调任何模型**，它只依赖本地 ffmpeg。
     *
     * <p>所以这里探的不是 API，而是 ffmpeg 与它那几个混音/拼接滤镜。
     * 查滤镜是有必要的：同一条命令里的滤镜支持情况差异很大
     * （如 {@code apad=whole_dur} 这个写法在本机 ffmpeg 上就不可用），
     * 不在自检里暴露，就要等混流跑到一半才失败 —— 那时前面的图/视频/TTS 已经花过钱了。
     */
    @Override
    public ProbeResult probe(PluginContext ctx) {
        return FfmpegProbe.check(ctx, "成片混流（音轨叠加 + 拼接）", "amix", "apad", "concat");
    }

    @Override
    public int order() {
        return 100;
    }

    @Override
    public StageResult compose(StageRequest request, PluginContext ctx) {
        ctx.progress().report(StageKey.COMPOSE, "正在用 ffmpeg 合成成片");

        String ffmpeg = ctx.config("drama.model.ffmpeg-path", "FFMPEG_PATH", "ffmpeg");
        List<Path> videos = mediaOf(request, ctx, "VIDEO", "VIDEO");
        List<Path> voices = mediaOf(request, ctx, "AUDIO_VOICE", "AUDIO_VOICE");
        List<Path> bgms = mediaOf(request, ctx, "AUDIO_BGM", "AUDIO_BGM");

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

        // ★ 只要要混音频，就必须先探测视频总时长给输出**封顶**。
        //   音频侧用了 apad（补成无限长静音）来防止音频成为"最短流"把画面切短，
        //   代价是整个滤镜图不再有限 —— 没有 -t 封顶就会一路编码到 400 小时并 OOM
        //   （实测 exit=-1073741819，产出 133MB 垃圾文件）。详见 buildCommand 注释。
        //   没有音频时不涉及无限流，也就不必为此探测（探测失败不该拖垮这种场景）。
        double videoSec = (voices.isEmpty() && bgms.isEmpty())
                ? 0
                : probeTotalSec(ffmpeg, videos);

        List<String> cmd = buildCommand(videos, voices, bgms, out, videoSec);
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
     *     -t &lt;视频总时长&gt;                (★ 必须有！见下)
     *     out.mp4
     *   —— 注意：全命令**没有 -shortest**
     * </pre>
     *
     * <p><b>为什么必须加 {@code -t}（踩过的坑，别再删）</b>：音频侧给每条音轨套了
     * {@code apad}，它的作用是"把音频补成无限长"，这样音频永远不会成为最短流把画面
     * 切短。但 {@code apad} 一旦不加参数就是**真的无限**，于是 {@code -filter_complex}
     * 的输出（{@code amix duration=longest}）也变成无限 —— ffmpeg 会一直编码下去：
     * 实测 {@code frame=} 永远停在 81，而 {@code time=} 一路涨到 397 小时，文件涨到
     * 133MB 后以 {@code Cannot allocate memory} / {@code exit=-1073741819} 崩溃。
     *
     * <p>当时试过用 {@code -shortest} 收口，**无效** —— ffmpeg 的 {@code -shortest}
     * 在 {@code filter_complex} 多输出场景下不会因为"视频流先结束"而终止无限滤镜链
     * （实测照样跑到 117 分钟）。所以这里改用**输出端硬封顶**：{@code -t <视频总时长>}。
     * 语义正好是我们要的：
     * <ul>
     *   <li>配音比画面短 → {@code apad} 补静音补到画面长度，画面一帧不少；</li>
     *   <li>配音比画面长 → {@code -t} 把它裁到画面长度（画面主导，成片时长可控）。</li>
     * </ul>
     * 两条路都收敛到"成片时长 = 视频总时长"，且不会 OOM。
     *
     * <p>注意 {@code apad=whole_dur=} 这条更优雅的写法在本机 ffmpeg 上**不可用**
     * （报 {@code Option 'whole_dur' not found}，版本较老），所以只能走 {@code -t}。
     *
     * @param videoSec 视频总时长（秒）；{@code <=0} 表示没有音频需要封顶，
     *                 此时不添加 {@code -t}
     */
    private List<String> buildCommand(List<Path> videos, List<Path> voices,
                                      List<Path> bgms, Path out, double videoSec) {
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

        // ★ 刻意不添加 -shortest：它会把成片按最短流截断（复盘 §1.1 的事故）；
        //   而且在 filter_complex + apad 无限流下它**根本不生效**（实测跑 117 分钟仍不收口）。
        //   收口交给下面的 -t。

        // ★ 输出端硬封顶：成片时长 = 视频总时长。
        //   没有它，上面 apad 制造的无限音频流会让 ffmpeg 一路编码到 397 小时、
        //   文件涨到 133MB 后 OOM 崩溃（exit=-1073741819）。
        if (totalAudio > 0 && videoSec > 0) {
            cmd.add("-t");
            cmd.add(String.format(Locale.ROOT, "%.3f", videoSec));
        }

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

    /**
     * 探测视频总时长（秒）。多个镜头视频时求和。
     *
     * <p>本机没有 ffprobe（{@code .tools/ffmpeg/} 下只有 ffmpeg 一个可执行文件），
     * 所以直接解析 {@code ffmpeg -i <file>} 打在 stderr 上的
     * {@code Duration: HH:MM:SS.ss}。不带输出文件时 ffmpeg 必定以非 0 退出，
     * 但 Duration 在那之前就打印了 —— 所以这里**不看退出码**，只看能否解析到时长。
     *
     * @return 总时长（秒）
     * @throws IllegalStateException 任一视频探测不到时长。
     *         这里选择显式失败而不是"不加 -t 硬跑"：没有封顶的合成会 OOM 崩溃，
     *         而猜一个错误的 -t 会产出一段被截断的成片 —— 产物存在但是错的，
     *         比直接失败更糟。
     */
    private double probeTotalSec(String ffmpeg, List<Path> videos) {
        double total = 0;
        for (Path v : videos) {
            double d = probeDurationSec(ffmpeg, v);
            if (d <= 0) {
                throw new IllegalStateException("无法探测视频时长（" + v + "），"
                        + "拒绝执行无法收敛的合成。请确认 -Ddrama.model.ffmpeg-path "
                        + "指向的 ffmpeg 能正常读取该文件");
            }
            total += d;
        }
        return total;
    }

    /** 解析单个媒体文件的 Duration（秒）；失败返回 -1。 */
    private double probeDurationSec(String ffmpeg, Path media) {
        ProcessBuilder pb = new ProcessBuilder(ffmpeg, "-nostdin", "-hide_banner",
                "-i", media.toAbsolutePath().toString());
        // 合并 stderr：Duration 信息是打在 stderr 上的
        pb.redirectErrorStream(true);
        try {
            Process p = pb.start();
            StringBuilder sb = new StringBuilder();
            // ★ 先读完管道再 waitFor：不读会阻塞子进程（同样的管道死锁坑，见 runFfmpeg）
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                    if (DURATION.matcher(sb).find()) {
                        break; // Duration 在媒体信息最前面几行，拿到就够
                    }
                }
            }
            p.waitFor();
            Matcher m = DURATION.matcher(sb);
            if (m.find()) {
                return Integer.parseInt(m.group(1)) * 3600
                        + Integer.parseInt(m.group(2)) * 60
                        + Double.parseDouble(m.group(3));
            }
        } catch (IOException e) {
            throw new IllegalStateException("调用 ffmpeg 探测时长失败（" + media + "）："
                    + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("探测视频时长被中断", e);
        }
        return -1;
    }

    /** 从上游产物里取本地文件路径（跳过非 file: 的 URI）。 */
    /**
     * 取某个阶段要混进成片的媒体文件。
     *
     * <p>★ 两条路，先精确后兜底：
     *
     * <ol>
     *   <li><b>按上游 payload 里的 {@code uri}</b>（首选）。</li>
     *   <li><b>按本项目目录扫盘</b>。这条路是必需的，不是"以防万一"：
     *       宿主在 retry 时只恢复 SCRIPT / CHARACTER / STORYBOARD 三个阶段
     *       （见 {@code PipelineOrchestrator.loadCompletedOutcomes}），
     *       {@code VIDEO}/{@code TTS} 的 payloadJson **会丢** ——
     *       而 README 一直宣称"COMPOSE/TTS 是低成本验收手段"，
     *       真实档若只认 payload，这句话就是假的（实测报"合成缺少视频片段"）。</li>
     * </ol>
     *
     * <p>顺带说明 mock 档为什么一直没事：{@code MockVideoComposer} 是**自己拼路径**的
     * （{@code mock/proj-<id>/film-ep<N>.mp4}），压根不读上游 payload。
     */
    private List<Path> mediaOf(StageRequest request, PluginContext ctx, String stage, String assetType) {
        List<Path> fromPayload = localPaths(request, stage);
        if (!fromPayload.isEmpty()) {
            return fromPayload;
        }
        return scanProjectMedia(ctx, request.projectId(), assetType);
    }

    /** 扫 {@code mediaDir} 里属于本项目、符合该资产命名约定的文件。 */
    private List<Path> scanProjectMedia(PluginContext ctx, String projectId, String assetType) {
        Path root = ctx.mediaDir();
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        // ★ 必须按"逻辑产物"分组、每组只取最新：retry 之后新旧文件会同时留在盘上，
        //   全拾回来就会出现"1 视频段 + **2 配音** + 1 BGM"——两段配音时长不同（10.37s / 10.58s），
        //   混进同一条音轨就是两个人同时说话。实测撞上过。
        Map<String, Path> newest = new LinkedHashMap<>();
        try (java.util.stream.Stream<Path> walk = Files.walk(root, 4)) {
            walk.filter(Files::isRegularFile)
                    // 用路径含 projectId 来界定"本项目"，避免把别的项目产物混进来
                    .filter(p -> p.toString().replace('\\', '/').contains(projectId))
                    .filter(p -> matchesAsset(p, assetType))
                    .forEach(p -> keepNewest(newest, p));
        } catch (IOException e) {
            throw new IllegalStateException("扫描媒体目录失败（" + root + "）: " + e.getMessage(), e);
        }
        return new ArrayList<>(newest.values());
    }

    /**
     * 同一逻辑产物的多份文件只保留最新的一份。
     *
     * <p>分组键 = 去掉末尾时间戳后缀的基名：{@code voice-1790390089236.mp3} → {@code voice}，
     * 而 {@code video-e1s1-shot1-1790387428901.mp4} → {@code video-e1s1-shot1}。
     * 镜头标识被保留，所以多镜头仍然各自取到自己的最新产物，不会互相覆盖。
     */
    private static void keepNewest(Map<String, Path> newest, Path p) {
        String name = p.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String group = (dot > 0 ? name.substring(0, dot) : name).replaceAll("-\\d{6,}$", "");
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

    /**
     * 命名约定匹配。
     *
     * <p>★ AUDIO_VOICE 那行看着别扭，但它是必须的：mock 的**BGM 占位文件**名字叫
     * {@code voice-bgm-placeholder.mp3} —— 前缀也是 {@code voice-}。
     * 只按前缀分桶会把 BGM 当成配音混进去，于是成片里会多出一条占位音轨。
     * 所以用"不含 bgm"把它摘出去。
     *
     * <p>{@code film-*} 必须排除：那是成片自己，混进去会变成"拿成片当素材"。
     */
    private boolean matchesAsset(Path p, String assetType) {
        String name = p.getFileName().toString().toLowerCase();
        return switch (assetType) {
            case "VIDEO" -> name.startsWith("video-") && name.endsWith(".mp4");
            case "AUDIO_VOICE" -> name.startsWith("voice-") && name.endsWith(".mp3")
                    && !name.contains("bgm");
            case "AUDIO_BGM" -> name.contains("bgm")
                    && (name.endsWith(".mp3") || name.endsWith(".m4a") || name.endsWith(".wav"));
            default -> false;
        };
    }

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
            // ★ 必须继续往下递归。
            // 实测的 payload 形态是 {"count":1,"assets":[{"uri":"file:///…"}]} ——
            // 只认顶层 uri 的话整个嵌套结构都取不到，于是真实档的 COMPOSE 必然报
            // "合成缺少视频片段（上游 VIDEO 阶段产出为空）"，而视频其实好好地躺在磁盘上。
            for (Object v : m.values()) {
                collectUris(v, out);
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
