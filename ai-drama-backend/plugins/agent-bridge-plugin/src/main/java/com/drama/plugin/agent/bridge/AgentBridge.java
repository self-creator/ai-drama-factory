package com.drama.plugin.agent.bridge;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.util.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * WorkBuddy Agent 交接通道：**一条文件契约**。
 *
 * <p><b>为什么不是直连。</b>WorkBuddy 的模型通道是"应用前端 SDK + publishableKey + 服务端精确 Origin
 * 校验"的形态（{@code /.cloud/llm/chat/completions}），后端服务既没有同源上下文、也不该持有
 * 长期密钥——官方文档把"自建 BFF/服务端代理去调模型服务"明确列为禁止用法。
 * 所以"把整条流水线统一到 WorkBuddy"不可能靠加一个 HTTP client 解决，
 * 项目自己的价格目录也早就这么记了：WorkBuddy 条目 {@code directCallable=false}，"只能 Agent 交接"。
 *
 * <p><b>于是这里就把"交接"做成一等公民。</b>插件不假装自己是模型，它只负责：
 * <ol>
 *   <li>把这一道工序**需要模型做的事**（system 提示 + user 提示 + 上下文）落成
 *       {@code <bridge>/inbox/<callId>.req.json}；</li>
 *   <li>等 {@code <bridge>/outbox/<callId>.res.json} 出现——产出它的是 WorkBuddy 智能体
 *       （人机同席：Agent 在会话里读请求、产出结果、回写）；</li>
 *   <li>拿到结果后按普通插件产出的形状返回，并把这次往返移进 {@code archive/} 留痕。</li>
 * </ol>
 *
 * <p><b>三条刻意的设计：</b>
 * <ul>
 *   <li><b>超时是显式失败，不是静默回落。</b>等不到回写就抛异常，让工序 FAILED 并把请求路径写进错误里。
 *       若这里改成"超时就退回 mock"，产线会在人毫无察觉的情况下从真模型产出变成假数据——
 *       接口全绿、日志安静，正是本项目最贵的那一类事故。</li>
 *   <li><b>请求里带齐 <em>system</em> 与上下文</b>，Agent 侧不需要再去反查数据库就能产出。
 *       交接的成本主要在"人得看懂要什么"，所以请求必须自解释。</li>
 *   <li><b>请求与响应都留档</b>。归档目录就是"这次到底是谁产出的、产出是什么"的审计证据。</li>
 * </ul>
 */
public final class AgentBridge {

    /** 登记的 providerId。与价格目录里的 {@code workbuddy} 严格一致。 */
    public static final String PROVIDER_ID = "workbuddy";

    /** 契约版本。改字段形状时必须改它，Agent 侧才能按版本分支。 */
    public static final String PROTOCOL = "drama-agent-bridge/1";

    private static final String TAG = "[agent-bridge] ";

    /** 无参构造的默认模型：真实目录里最低倍率的旗舰档（x0.03，1M 上下文）。 */
    private static final String DEFAULT_MODEL = "deepseek-v4.1-flash";

    private static final SecureRandom RANDOM = new SecureRandom();

    private AgentBridge() {
    }

    // ------------------------------------------------------------------ 配置

    /** 交接用的 WorkBuddy 模型 id（可从目录里换成 glm-5.3 / kimi-k2.6 / hy3 免费档 …）。 */
    static String model(PluginContext ctx) {
        return ctx.config("drama.model.workbuddy.model", "WORKBUDDY_MODEL", DEFAULT_MODEL);
    }

    /** 等待智能体回写的上限（秒）。默认 15 分钟：够人读完提示、产出结构化 JSON。 */
    static long timeoutMs(PluginContext ctx) {
        return secs(ctx.config("drama.model.workbuddy.timeout-sec", "WORKBUDDY_BRIDGE_TIMEOUT_SEC", "900"));
    }

    /** 轮询间隔（毫秒）。 */
    static long pollMs(PluginContext ctx) {
        long v = millis(ctx.config("drama.model.workbuddy.poll-ms", "WORKBUDDY_BRIDGE_POLL_MS", "700"));
        return Math.max(100L, v);
    }

    /**
     * 交接根目录。
     *
     * <p>默认放在 {@code ctx.workDir()/agent-bridge}。选 workDir 而不是 mediaDir 的理由：
     * mediaDir 随 profile 变（默认档 {@code ./data}、demo 档 {@code ./data-demo}），
     * 而 workDir 是两者的**共同兄弟目录**，所以 Agent 侧脚本的路径不随 profile 漂移。
     */
    static Path root(PluginContext ctx) {
        String custom = ctx.config("drama.model.workbuddy.bridge-dir", "WORKBUDDY_BRIDGE_DIR", null);
        if (custom != null && !custom.isBlank()) {
            return Path.of(custom).toAbsolutePath();
        }
        return ctx.workDir().resolve("agent-bridge").toAbsolutePath();
    }

    // ------------------------------------------------------------------ 契约

    /**
     * 一次交接请求。字段刻意少而自解释——Agent 侧看不懂的请求等于没有交接。
     *
     * @param projectId      剧目 id（Agent 侧产出时可能需要按项目区分产物）
     * @param capability     能力简名（ScriptGenerator / ImageGenerator …），决定 {@code expect} 的解读
     * @param stage          绑定工序，运营类能力为 null
     * @param expect         {@code json-object} / {@code image-assets} / {@code text}
     * @param responseSchema 期望回写的 JSON 形状（人话 + 示例键），Agent 照它产出
     * @param system         系统提示词（每次都要给：模型侧不该猜应用的行为约定）
     * @param user           本次任务的具体要求
     * @param input          结构化上下文（spec / 上游产物），键值均为可 JSON 化的对象
     */
    record BridgeCall(
            String projectId,
            String capability,
            StageKey stage,
            String expect,
            String responseSchema,
            String system,
            String user,
            Map<String, Object> input
    ) {
        BridgeCall {
            input = input == null ? Map.of() : input;
        }
    }

    /**
     * 提交请求并阻塞等待回写。**超时抛异常**（见类注释第 1 条设计）。
     *
     * @return 响应对象（已校验 {@code ok=true}）
     */
    static Map<String, Object> handoff(PluginContext ctx, BridgeCall call) {
        Path bridge = root(ctx);
        Path inbox = bridge.resolve("inbox");
        Path outbox = bridge.resolve("outbox");
        Path archive = bridge.resolve("archive");
        try {
            Files.createDirectories(inbox);
            Files.createDirectories(outbox);
            Files.createDirectories(archive);
        } catch (IOException e) {
            throw new IllegalStateException("交接目录不可写: " + bridge + "（" + e.getMessage() + "）", e);
        }

        String callId = newCallId(call.capability());
        String model = model(ctx);
        long timeoutMs = timeoutMs(ctx);
        long pollMs = pollMs(ctx);
        Instant now = Instant.now();

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("protocol", PROTOCOL);
        req.put("callId", callId);
        req.put("providerId", PROVIDER_ID);
        req.put("model", model);
        req.put("capability", call.capability());
        req.put("stage", call.stage() == null ? null : call.stage().name());
        req.put("stageDisplay", call.stage() == null ? null : call.stage().displayName());
        req.put("projectId", call.projectId());
        req.put("expect", call.expect());
        req.put("responseSchema", call.responseSchema());
        req.put("system", call.system());
        req.put("user", call.user());
        req.put("input", call.input());
        req.put("createdAt", now.toString());
        req.put("deadlineAt", now.plusMillis(timeoutMs).toString());

        Path reqFile = inbox.resolve(callId + ".req.json");
        Path resFile = outbox.resolve(callId + ".res.json");
        writeAtomic(reqFile, Json.write(req));

        System.out.println(TAG + "已提交交接请求 " + callId
                + "（能力 " + call.capability() + "，模型 " + model + "）→ " + reqFile);
        ctx.progress().report(stageOf(call), "等待 WorkBuddy 智能体产出：" + callId, -1, 0L);

        long deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L;
        long waitedMs = 0L;
        long nextNotice = 15_000L;

        while (System.nanoTime() < deadlineNanos) {
            if (Files.exists(resFile)) {
                return consume(ctx, reqFile, resFile, archive, callId, waitedMs);
            }
            sleep(pollMs);
            waitedMs += pollMs;
            if (waitedMs >= nextNotice) {
                nextNotice += 15_000L;
                System.out.println(TAG + "仍在等待 " + callId + "（已 " + (waitedMs / 1000) + "s）");
                ctx.progress().report(stageOf(call),
                        "仍在等待 WorkBuddy 智能体：" + callId, -1, waitedMs);
            }
        }

        // 超时：显式失败。请求文件**故意留在 inbox 里**——人回来还能补交，不用重跑前序工序。
        String msg = "等待 WorkBuddy 智能体产出超时（" + (timeoutMs / 1000) + "s），未收到 "
                + resFile.getFileName() + "。请求仍在 " + reqFile
                + " —— 可让智能体产出后写入 " + resFile + "，或调大 "
                + "-Ddrama.model.workbuddy.timeout-sec=<秒>";
        System.out.println(TAG + msg);
        throw new IllegalStateException(msg);
    }

    // ------------------------------------------------------------------ 响应解读

    private static Map<String, Object> consume(PluginContext ctx, Path reqFile, Path resFile,
                                               Path archive, String callId, long waitedMs) {
        String raw;
        try {
            raw = Files.readString(resFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("交接响应读取失败: " + resFile + "（" + e.getMessage() + "）", e);
        }

        Map<String, Object> res;
        try {
            res = Json.readObject(raw);
        } catch (RuntimeException e) {
            throw new IllegalStateException("交接响应不是合法 JSON: " + resFile
                    + " —— " + e.getMessage() + "（Agent 侧请用 Json 兼容的严格 JSON，不要包 markdown 围栏）", e);
        }

        boolean ok = Boolean.TRUE.equals(res.get("ok"))
                || "true".equalsIgnoreCase(String.valueOf(res.get("ok")));
        archive(archive, reqFile, resFile, callId);

        if (!ok) {
            String err = res.get("error") == null ? "(响应里没有 error 字段)" : String.valueOf(res.get("error"));
            throw new IllegalStateException("WorkBuddy 交接被判定失败（" + callId + "）: " + err);
        }

        Object payload = res.get("payloadJson");
        if (payload == null || String.valueOf(payload).isBlank()) {
            throw new IllegalStateException("交接响应缺少 payloadJson（" + callId + "）："
                    + "文本类能力必须回写结构化产出，不能只回一句摘要");
        }
        try {
            Json.read(String.valueOf(payload));
        } catch (RuntimeException e) {
            throw new IllegalStateException("交接产出的 payloadJson 不是合法 JSON（" + callId + "）: "
                    + e.getMessage(), e);
        }

        System.out.println(TAG + "已收到 " + callId + " 的产出（等待 " + (waitedMs / 1000) + "s）");
        return res;
    }

    /** 交接产出的结构化 payload。 */
    static String payloadOf(Map<String, Object> res) {
        return String.valueOf(res.get("payloadJson"));
    }

    /** 交接产出的人话摘要。 */
    static String summaryOf(Map<String, Object> res, String fallback) {
        Object s = res.get("summary");
        return s == null || String.valueOf(s).isBlank() ? fallback : String.valueOf(s);
    }

    /** 是否含估算值（透传给前端做显式标注）。 */
    static boolean estimatedOf(Map<String, Object> res) {
        Object v = res.get("estimated");
        return Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v));
    }

    /**
     * 把响应里的 {@code assets} 折算成 SPI 的媒体资产。
     *
     * <p>响应里的 {@code file} 允许是绝对路径或相对 mediaDir 的路径；**文件必须真实存在**——
     * 这是"接口全绿但产物是假的"唯一的硬防线，占位文件可以声明大小，但不存在的文件骗不过去。
     */
    static List<MediaAssetDto> assetsOf(PluginContext ctx, Map<String, Object> res, String defaultType) {
        Object raw = res.get("assets");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<MediaAssetDto> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                continue;
            }
            String file = str(m.get("file"));
            if (file == null || file.isBlank()) {
                continue;
            }
            Path p = Path.of(file);
            if (!p.isAbsolute()) {
                p = ctx.mediaDir().resolve(file);
            }
            p = p.toAbsolutePath().normalize();
            if (!Files.isRegularFile(p)) {
                throw new IllegalStateException("交接声明的产物文件不存在: " + p
                        + "（Agent 侧必须先把文件真正落到 mediaDir 下，再回写相对路径）");
            }
            String type = orDefault(str(m.get("assetType")), defaultType);
            String mime = orDefault(str(m.get("mimeType")), mimeOf(type));
            long size = sizeOf(p);
            out.add(new MediaAssetDto(type, p.toUri().toString(), mime, size, null,
                    str(m.get("metaJson"))));
        }
        return out;
    }

    // ------------------------------------------------------------------ 小工具

    private static StageKey stageOf(BridgeCall call) {
        return call.stage() == null ? StageKey.SCRIPT : call.stage();
    }

    private static String newCallId(String capability) {
        StringBuilder sb = new StringBuilder("wb-");
        sb.append(capability.toLowerCase().replaceAll("[^a-z0-9]", ""));
        sb.append('-').append(System.currentTimeMillis());
        sb.append('-');
        for (int i = 0; i < 4; i++) {
            sb.append(Character.forDigit(RANDOM.nextInt(16), 16));
        }
        return sb.toString();
    }

    /** 先写 .tmp 再原子移动：避免 Agent 侧读到半截 JSON。 */
    private static void writeAtomic(Path target, String content) {
        try {
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("写交接文件失败: " + target + "（" + e.getMessage() + "）", e);
        }
    }

    private static void archive(Path archive, Path reqFile, Path resFile, String callId) {
        try {
            Path dest = archive.resolve(callId);
            Files.createDirectories(dest);
            moveIfExists(reqFile, dest.resolve(reqFile.getFileName()));
            moveIfExists(resFile, dest.resolve(resFile.getFileName()));
        } catch (IOException e) {
            // 归档失败不该让整道工序失败：产出已经在手上，留痕是附加价值
            System.out.println(TAG + "归档失败（不影响产出）: " + callId + " — " + e.getMessage());
        }
    }

    private static void moveIfExists(Path from, Path to) throws IOException {
        if (Files.exists(from)) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 WorkBuddy 智能体时被中断", e);
        }
    }

    private static long sizeOf(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return 0L;
        }
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static String orDefault(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v;
    }

    private static String mimeOf(String assetType) {
        return switch (assetType == null ? "" : assetType) {
            case "IMAGE" -> "image/png";
            case "VIDEO", "FILM" -> "video/mp4";
            case "AUDIO_VOICE", "AUDIO_BGM", "AUDIO_SFX" -> "audio/mpeg";
            case "SUBTITLE" -> "application/x-subrip";
            default -> "application/octet-stream";
        };
    }

    private static long secs(String raw) {
        try {
            return Math.max(1L, Long.parseLong(raw.trim())) * 1000L;
        } catch (NumberFormatException e) {
            return 900_000L;
        }
    }

    private static long millis(String raw) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 700L;
        }
    }
}
