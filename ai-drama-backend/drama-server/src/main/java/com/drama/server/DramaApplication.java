package com.drama.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 宿主入口。
 *
 * <p>启动顺序上是刻意的：Spring 先建好 JPA/Web，再由 {@code DramaKernel} 声明 15 个需求单元
 * （11 道工序 + 4 个定时任务），最后 {@code PluginRegistry} 扫 {@code ./plugins/*.jar} 装载插件。
 * 能力登记进内核后，被依赖的工序才 "激活"——这就是 cordis4j 的响应式 coeffect：
 * **依赖未就绪的工序不会带着假数据往下跑，而是在阶段边界熔断**。
 */
@SpringBootApplication
@EnableScheduling
public class DramaApplication {

    public static void main(String[] args) {
        SpringApplication.run(DramaApplication.class, args);
    }
}
