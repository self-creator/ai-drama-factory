package com.drama.server.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * ffmpeg 可执行文件的**唯一解析点** —— 与档位（profile）无关。
 *
 * <h2>为什么必须统一（曾经的形态）</h2>
 * 项目里曾有 <b>4 套各写各的</b> ffmpeg 解析逻辑：
 * <ol>
 *   <li>宿主 {@code MediaProbe}：property → env → 仓库自带 → 裸 {@code ffmpeg}（有兜底）</li>
 *   <li>{@code DemoProfileConfig}：把仓库自带路径桥接成 System property（<b>只在 demo 档</b>）</li>
 *   <li>{@code local-media/Ffmpeg}：property → env → 仓库自带 → 裸 {@code ffmpeg}（有兜底）</li>
 *   <li>{@code real-model/SilflowVideoComposer} 与 {@code mock-media/MockVideoComposer}：
 *       property → env → 裸 {@code ffmpeg}（<b>无仓库兜底</b>）</li>
 * </ol>
 * 后果是**同一个进程里可能用两个不同的 ffmpeg**：demo 档下第 2 条把 property 设好，
 * 4 套逻辑全读同一个值，看起来一致；<b>默认档（生产形态）下第 2 条不跑</b>，于是
 * 字幕/BGM/技术质检落在「仓库自带的老 ffmpeg」，而成片合成（第 4 条，无兜底）落在
 * 「PATH 里的任意版本」—— 两者版本不同，行为就可能不同（例如 {@code apad=whole_dur=}
 * 这类滤镜在旧版不支持），而**启动日志里一个字都不提**。
 *
 * <h2>现在</h2>
 * 本类在启动时解析一次并写入 {@code drama.model.ffmpeg-path} System property，
 * 于是全部插件（PF4J 独立 classloader，读不到 Spring Environment，只能读 System property /
 * 环境变量）与宿主 {@code MediaProbe} 都拿到**同一个绝对路径**。解析结果同时经
 * {@link #snapshot()} 透出到 {@code /api/admin/health}，让「到底在用哪个 ffmpeg」
 * 成为可核验的信号，而不是只能等某个阶段失败才知道。
 *
 * <p>解析顺序：显式配置（System property）→ 环境变量 {@code FFMPEG_PATH} →
 * 仓库自带 {@code .tools/ffmpeg}。都拿不到时**保留裸 {@code ffmpeg}**，交给 PATH
 * （Linux/macOS 的常见部署方式），此时不写 property，插件侧行为一致。
 *
 * <p>⚠ 本类**不制造任何假数据**，只是补一个环境适配的兜底值 —— 所以它不属于 demo 档。
 * 真正属于 demo 档的是「合成带音轨的占位成片」，那件事留在 {@link DemoProfileConfig}。
 */
@Component
public class FfmpegPathBootstrap {

    /** 插件侧 {@code ctx.config(...)} 读的就是这个键（System property 优先）。 */
    public static final String PROP = "drama.model.ffmpeg-path";
    private static final String ENV = "FFMPEG_PATH";

    private static final Logger log = LoggerFactory.getLogger(FfmpegPathBootstrap.class);

    private static volatile Map<String, Object> SNAPSHOT = Map.of();

    private final Environment environment;

    public FfmpegPathBootstrap(Environment environment) {
        this.environment = environment;
    }

    @PostConstruct
    void resolve() {
        SNAPSHOT = resolveAndPublish();
    }

    /** 解析结果快照，供 {@code /api/admin/health} 透出。 */
    public static Map<String, Object> snapshot() {
        return SNAPSHOT;
    }

    private Map<String, Object> resolveAndPublish() {
        String path;
        String source;

        String explicit = System.getProperty(PROP);
        String fromEnv = System.getenv(ENV);
        if (explicit != null && !explicit.isBlank()) {
            path = explicit;
            source = "显式配置 -D" + PROP;
        } else if (fromEnv != null && !fromEnv.isBlank()) {
            path = fromEnv;
            source = "环境变量 " + ENV;
        } else {
            Path found = firstRepoFfmpeg();
            if (found != null) {
                path = found.toString();
                source = "仓库自带 .tools/ffmpeg";
                // ★ 关键一步：写进 System property，插件（独立 classloader）才能读到同一个值
                System.setProperty(PROP, path);
            } else {
                path = "ffmpeg";
                source = "PATH（未找到仓库自带副本，也未显式指定）";
            }
        }

        String version = probeVersion(path);
        boolean ok = version != null;

        Map<String, Object> m = new LinkedHashMap<>();
        // ★ 让「当前跑在哪个档」也成为可核验信号：demo 档与默认档的行为差异必须一眼可见
        String[] profiles = environment.getActiveProfiles();
        m.put("profiles", profiles.length == 0 ? List.of("default") : Arrays.asList(profiles));
        m.put("path", path);
        m.put("source", source);
        m.put("available", ok);
        m.put("version", ok ? version : "（执行失败）");
        m.put("sharedBy", List.of("VideoComposer(成片合成)", "SubtitleGenerator(字幕)",
                "BgmProvider(BGM)", "QualityInspector(技术质检)", "MediaProbe(宿主实测时长)"));
        m.put("note", ok
                ? "宿主与全部插件共用此二进制，解析结果与档位无关"
                : "★ ffmpeg 不可用：成片合成/字幕/BGM/技术质检都会失败（按设计显式失败，不静默降级）");

        if (ok) {
            log.info("[ffmpeg] 解析结果={}（来源：{}；版本：{}）—— 宿主与全部插件共用此路径（与档位无关）",
                    path, source, version);
        } else {
            log.error("[ffmpeg] ★ 解析到 {}（来源：{}）但**执行失败**：成片合成/字幕/BGM/技术质检将无法工作。"
                            + "请用 -D{}=<绝对路径> 或环境变量 {} 指定可用的 ffmpeg。",
                    path, source, PROP, ENV);
        }
        return m;
    }

    private Path firstRepoFfmpeg() {
        List<String> candidates = new ArrayList<>();
        for (String exe : new String[]{"ffmpeg.exe", "ffmpeg"}) {
            candidates.add(Paths.get("..", ".tools", "ffmpeg", exe).toString());
            candidates.add(Paths.get(".tools", "ffmpeg", exe).toString());
        }
        for (String rel : candidates) {
            Path c = Paths.get(rel).toAbsolutePath().normalize();
            if (Files.isRegularFile(c)) {
                return c;
            }
        }
        return null;
    }

    /** 跑一次 {@code ffmpeg -version}，返回首行；失败返回 null（不抛）。 */
    private String probeVersion(String path) {
        try {
            ProcessBuilder pb = new ProcessBuilder(path, "-version");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String firstLine = null;
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                firstLine = r.readLine();
            }
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            return p.exitValue() == 0 && firstLine != null && !firstLine.isBlank()
                    ? firstLine.trim() : null;
        } catch (Exception e) {
            return null;
        }
    }
}
