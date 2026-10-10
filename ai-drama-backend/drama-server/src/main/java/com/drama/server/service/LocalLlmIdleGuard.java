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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 千问（本地 llama-server）空闲显存守护（2026-10-11，复盘方案 W0-2）。
 *
 * <p>背景：{@code NovelDirectService} 的设计意图是"写完即停"（出图/出片前 + 生成完成后
 * 三处调用 {@code shutdownLocalLlm()}），但有两个洞会让千问**残留占显存**：
 * <ol>
 *   <li>写作<strong>中途失败/用户放弃</strong>时 shutdown 不会被调用；</li>
 *   <li>{@code ensureLocalLlm()} 首行"已在跑就直接复用且不记录句柄"——外部常驻实例会架空
 *       shutdown（{@code localLlmProc} 恒 null，destroy 空转）。</li>
 * </ol>
 * 实测残留 = 6.9GB 显存空占（RTX 3060 12G 的 57%），别的项目排不上卡。
 *
 * <p>守护语义（fail-safe，与 {@link ComfyIdleGuard} 同构但<strong>必须杀进程</strong>——
 * llama-server 没有"卸模型不杀进程"的 API，这是它与 ComfyUI 的本质差异）：
 * <ol>
 *   <li>GET /slots：所有 slot {@code is_processing==false}（没在推理）；</li>
 *   <li>连续两个周期都空（防"刚好在两次请求之间"误杀，杀一次要重载 20~60s）；</li>
 *   <li>按端口反查 PID，且<strong>校验进程名必须是 llama-server</strong> 才 taskkill
 *       （8081 被别的程序占用时绝不误杀）。</li>
 * </ol>
 * 下次写作时 {@code ensureLocalLlm()} 会自动按空闲显存重新拉起，设计意图闭环。
 */
@Component
public class LocalLlmIdleGuard {

    private static final Logger log = LoggerFactory.getLogger(LocalLlmIdleGuard.class);

    /** 与 NovelDirectService 同一配置键，守护与服务永远看同一个地址。 */
    @Value("${drama.model.llm.local.url:http://127.0.0.1:8081}")
    private String localLlmUrl;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();

    /** 上一周期是否空闲（连续两空才动手）。 */
    private boolean lastIdle = false;

    /** 每 5 分钟一查；首查延迟 5 分钟（避开启动期）。 */
    @Scheduled(fixedDelay = 300_000, initialDelay = 300_000)
    public void stopWhenIdle() {
        try {
            if (!allSlotsIdle()) {
                lastIdle = false;
                return;
            }
            if (!lastIdle) {
                lastIdle = true;      // 第一空：只记账，下周期再空才停
                return;
            }
            String pid = pidOnPort(portOf(localLlmUrl));
            if (pid == null) {
                lastIdle = false;     // 端口都没监听，无需动作
                return;
            }
            if (!isLlamaServer(pid)) {
                log.warn("[llm-idle-guard] 端口 {} 的进程 PID={} 不是 llama-server，拒绝 kill（防误杀）",
                        portOf(localLlmUrl), pid);
                lastIdle = false;
                return;
            }
            Process kill = new ProcessBuilder("taskkill", "/F", "/PID", pid).start();
            kill.waitFor();
            log.info("[llm-idle-guard] llama-server 连续两周期空闲，已停止 PID={} 释放显存（下次写作自动重拉）", pid);
            lastIdle = false;
        } catch (Exception e) {
            // llama-server 没跑/网络抖动/系统命令不可用：静默跳过（它只负责"在跑时的空占"）
            lastIdle = false;
            log.debug("[llm-idle-guard] 跳过：{}", e.getMessage());
        }
    }

    /** 所有 slot 都不在推理才算空闲；服务不可达返回 false（不碰不在跑的服务）。 */
    @SuppressWarnings("unchecked")
    private boolean allSlotsIdle() {
        try {
            String body = http.send(HttpRequest.newBuilder(
                                    URI.create(localLlmUrl + "/slots"))
                            .timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).body();
            Object parsed = com.drama.plugin.api.util.Json.read(body);
            if (!(parsed instanceof List<?> slots)) {
                return false;
            }
            for (Object s : slots) {
                if (s instanceof Map<?, ?> m) {
                    Object processing = m.get("is_processing");
                    if (Boolean.TRUE.equals(processing)) {
                        return false;
                    }
                }
            }
            return true;   // slots 全 false（空列表也算空闲——没在推理）
        } catch (Exception e) {
            return false;
        }
    }

    /** 从服务地址取端口。 */
    private static int portOf(String url) {
        int port = URI.create(url).getPort();
        return port > 0 ? port : 8081;
    }

    /** netstat 反查监听该端口的 PID；找不到返回 null。 */
    private static String pidOnPort(int port) throws Exception {
        Process p = new ProcessBuilder("cmd", "/c", "netstat -ano | findstr /C:\":" + port + " \" | findstr LISTENING")
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        for (String line : out.split("\\R")) {
            if (line.contains("LISTENING")) {
                String[] parts = line.trim().split("\\s+");
                String candidate = parts[parts.length - 1];
                if (candidate.matches("\\d+")) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /** 校验 PID 对应的进程名含 llama-server（防误杀占用同端口的别的程序）。 */
    private static boolean isLlamaServer(String pid) throws Exception {
        Process p = new ProcessBuilder("cmd", "/c", "tasklist /FI \"PID eq " + pid + "\"")
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor();
        return out.toLowerCase().contains("llama-server");
    }
}
