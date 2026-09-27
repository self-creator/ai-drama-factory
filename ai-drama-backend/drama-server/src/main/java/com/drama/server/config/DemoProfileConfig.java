package com.drama.server.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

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
 * <p><b>本类只做一件与「演示语义」强绑定的事</b>：
 * <ul>
 *   <li>{@code drama.demo.synth-media=true}：让 mock 合成器产出**带音轨**的小成片，
 *       使 11 道工序一路跑到 COMPLETED。默认档完全不受影响（仍是 §1.1 复验门拒绝的无声成片）。</li>
 * </ul>
 *
 * <p>⚠ 曾经它还兼职「兜底定位仓库自带 ffmpeg」。那件事**不该挂在 demo 档上** ——
 * 它是环境适配、不制造假数据，而且默认档同样需要（否则默认档的成片合成会落到 PATH 里的
 * 任意版本 ffmpeg，与字幕/BGM 用的仓库自带版本不一致）。现已抽到与档位无关的
 * {@link FfmpegPathBootstrap}，启动日志里的 {@code [ffmpeg] 解析结果=…} 由它打印。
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

        log.warn("[demo] 演示档已启用 → 合成带音轨的成片={}；插件产物目录={}", synth ? "开" : "关", dataDir);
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
}
