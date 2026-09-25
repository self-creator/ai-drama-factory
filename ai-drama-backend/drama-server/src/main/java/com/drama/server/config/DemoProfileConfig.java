package com.drama.server.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * demo 档启动配置：把插件侧需要的开关**桥接成 System property**。
 *
 * <p>为什么必须桥接：插件跑在 PF4J 独立 classloader 里，**读不到 Spring Environment**，
 * 只能读 {@code System.getProperty} / 环境变量（见 {@code PluginContext#config} 与复盘 §2.2）。
 * 也就是说，写在 {@code application-demo.yml} 里的 {@code drama.demo.*} 插件根本看不见。
 *
 * <p>⚠ 曾试过用 {@code EnvironmentPostProcessor} 做同样的事，**它不生效**：
 * {@code META-INF/spring/org.springframework.boot.env.EnvironmentPostProcessor.imports}
 * 会被 spring-boot-maven-plugin 留在了 fat-jar 的**根目录**（而不是 {@code BOOT-INF/classes/META-INF/}），
 * 宿主 classloader 扫不到 ⇒ 静默不加载，没有任何报错。改成一个普通 Bean 就绕开了这个坑：
 * 它在应用 classpath 上必定被装配，且生命周期远早于 COMPOSE 阶段的插件调用。
 *
 * <p>做两件事（都只在 demo 档、且只在用户没显式指定时才动手）：
 * <ol>
 *   <li>{@code drama.demo.synth-media=true}：让 mock 合成器产出**带音轨**的小成片，
 *       使 11 道工序一路跑到 COMPLETED。默认档完全不受影响（仍是 §1.1 复验门拒绝的无声成片）。</li>
 *   <li>{@code drama.model.ffmpeg-path}：兜底定位仓库自带的 {@code .tools/ffmpeg/ffmpeg.exe}。
 *       yml 里这个键是空串，插件 {@code ctx.config(...)} 拿不到就退回裸命令 {@code ffmpeg}，
 *       PATH 里没有就静默失败——这里补一次绝对路径。</li>
 * </ol>
 */
@Component
@Profile("demo")
public class DemoProfileConfig {

    private static final Logger log = LoggerFactory.getLogger(DemoProfileConfig.class);

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    @PostConstruct
    void bridgePluginFlags() {
        boolean synth = setIfAbsent("drama.demo.synth-media", "DRAMA_DEMO_SYNTH_MEDIA", "true");
        String ffmpeg = ensureFfmpegPath();

        log.warn("[demo] 演示档已启用 → 合成带音轨的成片={}；插件产物目录={}；ffmpeg={}",
                synth ? "开" : "关", dataDir, ffmpeg == null ? "(未指定，依赖 PATH)" : ffmpeg);
        if (!synth) {
            log.warn("[demo] 合成音轨开关未打开 ⇒ COMPOSE 会被成片复验门拒绝（与默认档一致）");
        }
    }

    /** System property / 环境变量已有值就不覆盖，返回"最终是否为真"。 */
    private boolean setIfAbsent(String property, String envVar, String value) {
        if (System.getProperty(property) == null && System.getenv(envVar) == null) {
            System.setProperty(property, value);
        }
        String effective = System.getProperty(property);
        if (effective == null) {
            effective = System.getenv(envVar);
        }
        return "true".equalsIgnoreCase(String.valueOf(effective));
    }

    /** 兜底定位仓库自带的 ffmpeg；已有配置则原样返回。 */
    private String ensureFfmpegPath() {
        String existing = System.getProperty("drama.model.ffmpeg-path");
        if (existing != null && !existing.isBlank()) {
            return existing;
        }
        if (System.getenv("FFMPEG_PATH") != null) {
            return System.getenv("FFMPEG_PATH");
        }
        for (Path candidate : new Path[]{
                Paths.get("..", ".tools", "ffmpeg", "ffmpeg.exe"),
                Paths.get(".tools", "ffmpeg", "ffmpeg.exe")}) {
            Path abs = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(abs)) {
                System.setProperty("drama.model.ffmpeg-path", abs.toString());
                return abs.toString();
            }
        }
        return null;
    }
}
