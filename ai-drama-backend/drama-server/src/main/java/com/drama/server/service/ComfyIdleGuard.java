package com.drama.server.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * ComfyUI 空闲显存守护（2026-10-10，用户指令「任务都停了还占 GPU，优化守护进程」）。
 *
 * <p>背景：ComfyUI 是常驻服务，素材/H3 生成结束后模型权重**不会自动卸载**——
 * 实测一次 5 图素材生成后 9.7GB 显存被空占（任务停了 GPU 还满着，别的项目排不上卡）。
 *
 * <p>守护语义（fail-safe 三查，缺一不卸）：
 * <ol>
 *   <li>/queue：running=0 且 pending=0（无在跑/排队任务）；</li>
 *   <li>连续两个周期都空（防止"刚好在两次任务之间"误卸，下一任务要多等一次模型加载）；</li>
 *   <li>POST /free 只卸模型不杀进程——服务继续待命，下一任务自动重载。</li>
 * </ol>
 * 本守护**绝不**停止/重启 ComfyUI 进程（那是别的项目共用的生产设施）。
 */
@Component
public class ComfyIdleGuard {

    private static final Logger log = LoggerFactory.getLogger(ComfyIdleGuard.class);

    @Value("${drama.comfy.url:http://127.0.0.1:8188}")
    private String comfyUrl;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    /** 上一周期队列是否为空（连续两空才动手）。 */
    private boolean lastIdle = false;

    /** 每 5 分钟一查；首查延迟 5 分钟（避开启动期）。 */
    @Scheduled(fixedDelay = 300_000, initialDelay = 300_000)
    public void freeWhenIdle() {
        try {
            Map<String, Object> q = com.drama.plugin.api.util.Json.readObject(
                    http.send(HttpRequest.newBuilder(URI.create(comfyUrl + "/queue"))
                                    .timeout(Duration.ofSeconds(5)).GET().build(),
                            HttpResponse.BodyHandlers.ofString()).body());
            if (q == null) return;
            int running = sizeOf(q.get("queue_running"));
            int pending = sizeOf(q.get("queue_pending"));
            boolean idle = running == 0 && pending == 0;
            if (!idle) {
                lastIdle = false;
                return;
            }
            if (!lastIdle) {
                lastIdle = true;      // 第一空：只记账，下周期再空才卸
                return;
            }
            http.send(HttpRequest.newBuilder(URI.create(comfyUrl + "/free"))
                            .header("Content-Type", "application/json")
                            .timeout(Duration.ofSeconds(30))
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"unload_models\":true,\"free_memory\":true}")).build(),
                    HttpResponse.BodyHandlers.discarding());
            log.info("[comfy-idle-guard] 队列连续空闲，已卸载模型释放显存");
            lastIdle = false;
        } catch (Exception e) {
            // ComfyUI 没跑/网络抖动：守护静默跳过（它只负责"在跑时的空占"）
            lastIdle = false;
            log.debug("[comfy-idle-guard] 跳过：{}", e.getMessage());
        }
    }

    private static int sizeOf(Object v) {
        return v instanceof java.util.List<?> l ? l.size() : 0;
    }
}
