package com.drama.plugin.h3.local;

import com.drama.plugin.api.PluginContext;
import com.drama.plugin.api.util.Json;

import java.io.IOException;
import java.net.URI;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 本机 MiniMax H3 WebUI（{@code 127.0.0.1:7860}）的 HTTP 客户端。
 *
 * <p>契约来自本机现成脚本 {@code D:\soft\MinimaxH3-ONNX\long_video.py}（一手，非文档推测）：
 * <ul>
 *   <li>提交：{@code POST /api/jobs/inference} → {@code {"id":…, "output_dir":…}}</li>
 *   <li>轮询：{@code GET /api/jobs} → 数组，每项 {@code {id,status,progress,message,activity.operation}}</li>
 *   <li>{@code status} 取值 {@code running / completed / failed / cancelled}</li>
 *   <li>产物落在 {@code <output_dir>/h3-<id>.mp4}，退路 {@code <root>/.h3-workbench/outputs/}</li>
 * </ul>
 *
 * <p>★ <b>代理必须显式关闭。</b> 本机脚本用了 {@code ProxyHandler({})}，这里对应
 * {@link NoProxy}。若继承系统代理，对 {@code 127.0.0.1} 的请求会被送去代理从而连不通，
 * 而报错只会是"连接超时"——看起来像"H3 没启动"，实际是代理在中间吃掉了请求。
 *
 * <p>★ <b>本类不做任何写操作，除非显式调用 {@link #submit}。</b>
 * {@link #jobs} 是纯只读，自检与队列检查都只走它。
 */
final class H3Client {

    /** 默认端点：本机 WebUI。 */
    static final String DEFAULT_BASE_URL = "http://127.0.0.1:7860";

    /** 轮询间隔。本机单段实测中位 38 分钟，20 秒一次足够细且不会压垮 WebUI。 */
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(20);

    private final HttpClient http;

    H3Client() {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .proxy(new NoProxy())
                .build();
    }

    static String baseUrl(PluginContext ctx) {
        String raw = ctx.config("drama.model.h3-local.base-url", "H3_BASE_URL", DEFAULT_BASE_URL);
        return raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
    }

    /** WebUI 里的一个任务。字段名对齐 {@code GET /api/jobs}。 */
    record JobInfo(String id, String status, double progress, String operation, String message,
                   String outputDir) {

        /** 是否仍在占用 GPU（含排队）。 */
        boolean active() {
            return "running".equalsIgnoreCase(status) || "queued".equalsIgnoreCase(status)
                    || "pending".equalsIgnoreCase(status);
        }

        boolean completed() {
            return "completed".equalsIgnoreCase(status);
        }

        boolean failed() {
            return "failed".equalsIgnoreCase(status) || "cancelled".equalsIgnoreCase(status);
        }

        boolean terminal() {
            return completed() || failed();
        }

        String describe() {
            String op = operation == null || operation.isBlank() ? "-" : operation;
            return status + " " + (int) Math.round(progress * 100) + "% " + op;
        }
    }

    /**
     * 读队列 —— <b>只读，绝不提交任何任务</b>。
     *
     * <p>自检与"GPU 是否被占用"的判断都只走这一次 GET。这是刻意的：
     * 自检一次生成要 38 分钟，比图生视频的 2 元/段贵得多。
     */
    List<JobInfo> jobs(PluginContext ctx) throws IOException, InterruptedException {
        String body = get(ctx, "/api/jobs", Duration.ofSeconds(10));
        Object parsed = Json.read(body);
        List<JobInfo> out = new ArrayList<>();
        if (!(parsed instanceof List<?> list)) {
            return out;
        }
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> raw)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) raw;
            out.add(new JobInfo(
                    str(m.get("id")),
                    str(m.get("status")),
                    num(m.get("progress")),
                    str(Json.get(m, "activity", "operation")),
                    str(m.get("message")),
                    str(m.get("output_dir"))));
        }
        return out;
    }

    /** 当前有多少任务在占用 GPU（含排队）。 */
    List<JobInfo> activeJobs(PluginContext ctx) throws IOException, InterruptedException {
        return jobs(ctx).stream().filter(JobInfo::active).toList();
    }

    JobInfo find(PluginContext ctx, String jobId) throws IOException, InterruptedException {
        for (JobInfo j : jobs(ctx)) {
            if (jobId.equals(j.id())) {
                return j;
            }
        }
        return null;
    }

    /**
     * 提交一次生成任务。**这是本类唯一的写操作。**
     *
     * @return 新建任务的 id
     */
    String submit(PluginContext ctx, Map<String, Object> payload, Duration timeout)
            throws IOException, InterruptedException {
        String body = post(ctx, "/api/jobs/inference", Json.write(payload), timeout);
        Map<String, Object> m = Json.readObject(body);
        String id = m == null ? null : str(m.get("id"));
        if (id == null || id.isBlank()) {
            throw new IOException("H3 提交未返回 job id；响应片段：" + snippet(body));
        }
        return id;
    }

    /**
     * 轮询到终态。
     *
     * <p>任务从队列里消失**按失败处理**：本机 WebUI 重启过就会这样，
     * 而那意味着这次生成白跑、且不会再产出文件 —— 静默继续等只会拖到超时。
     */
    JobInfo awaitJob(PluginContext ctx, String jobId, int timeoutMin, ProgressSink sink)
            throws IOException, InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMin * 60_000L;
        long start = System.currentTimeMillis();
        int polls = 0;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_INTERVAL.toMillis());
            polls++;
            JobInfo job = find(ctx, jobId);
            if (job == null) {
                throw new IOException("H3 任务 " + jobId + " 从队列里消失了"
                        + "（WebUI 可能被重启）；本次生成不会再有产物");
            }
            long waitedSec = (System.currentTimeMillis() - start) / 1000;
            if (sink != null) {
                sink.update(job, waitedSec);
            }
            if (job.terminal()) {
                return job;
            }
        }
        throw new IOException("H3 任务 " + jobId + " 在 " + timeoutMin + " 分钟内未完成（已轮询 "
                + polls + " 次）。本机单段 15 秒实测中位约 38 分钟、最慢 48.6 分钟，"
                + "可用 -Ddrama.model.h3-local.timeout-min=<更大值> 上调后重试");
    }

    /**
     * 把产物从 H3 的工作区**复制**到宿主媒体目录。
     *
     * <p>复制而不是引用：H3 的工作区会有自己的清理逻辑，而且同一 job id 重跑会覆盖；
     * 交给宿主管理才是可追溯的。
     */
    Path copyOutput(JobInfo job, Path mediaDir, String fileName) throws IOException {
        List<Path> candidates = new ArrayList<>();
        if (job.outputDir() != null && !job.outputDir().isBlank()) {
            candidates.add(Path.of(job.outputDir()).resolve("h3-" + job.id() + ".mp4"));
        }
        // 退路：脚本里写死的默认工作区（output_dir 缺失或与预期不符时）
        String root = System.getProperty("drama.model.h3-local.workdir", "");
        if (!root.isBlank()) {
            candidates.add(Path.of(root).resolve(".h3-workbench")
                    .resolve("outputs").resolve("h3-" + job.id() + ".mp4"));
        }
        candidates.add(Path.of("D:/soft/MinimaxH3-ONNX/.h3-workbench/outputs")
                .resolve("h3-" + job.id() + ".mp4"));

        for (Path src : candidates) {
            if (Files.isRegularFile(src)) {
                Path target = mediaDir.resolve(fileName);
                Files.createDirectories(target.getParent());
                Files.copy(src, target, StandardCopyOption.REPLACE_EXISTING);
                if (Files.size(target) <= 0) {
                    throw new IOException("H3 产物复制后为空文件（size=0）：" + target);
                }
                return target;
            }
        }
        throw new IOException("找不到 H3 产物 h3-" + job.id() + ".mp4。已查找："
                + candidates + "。可用 -Ddrama.model.h3-local.workdir=<H3 安装根目录> 指定");
    }

    /** 轮询回调：让上层把"排队中/已等待 N 秒"报到界面（否则用户以为卡死）。 */
    interface ProgressSink {
        void update(JobInfo job, long waitedSec);
    }

    // ------------------------------------------------------------------ 内部

    private String get(PluginContext ctx, String path, Duration timeout)
            throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl(ctx) + path))
                .timeout(timeout)
                .GET()
                .build();
        return send(req);
    }

    private String post(PluginContext ctx, String path, String json, Duration timeout)
            throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl(ctx) + path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        return send(req);
    }

    private String send(HttpRequest req) throws IOException, InterruptedException {
        HttpResponse<String> resp = http.send(req,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() / 100 != 2) {
            throw new IOException("H3 WebUI 返回 HTTP " + resp.statusCode()
                    + "；响应片段：" + snippet(resp.body()));
        }
        return resp.body();
    }

    /** 不走任何代理（对应本机脚本的 {@code ProxyHandler({})}）。 */
    private static final class NoProxy extends ProxySelector {        @Override
        public List<Proxy> select(URI uri) {
            return List.of(Proxy.NO_PROXY);
        }

        @Override
        public void connectFailed(URI uri, SocketAddress sa, IOException e) {
            // 失败由调用方的超时/异常路径处理，这里不需要额外动作
        }
    }

    static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /**
     * 把异常转成"能让人据此行动"的一行字。
     *
     * <p>★ 必须有这个方法，因为运行期真的会踩到：WebUI 没起时 {@code HttpClient} 抛出的
     * 连接异常 {@code getMessage()} 就是 {@code null}，于是失败信息会渲染成
     * <b>「H3 WebUI 不可达：null」</b> —— 用户看到 "null" 完全无法判断是端口错、还是没启动，
     * 而这种"报了错但等于没说"正是本项目最忌讳的。所以消息为空时退到异常类名。
     */
    static String describe(Throwable e) {
        if (e == null) {
            return "(无异常对象)";
        }
        String m = e.getMessage();
        return (m == null || m.isBlank()) ? e.getClass().getSimpleName() : m;
    }

    static double num(Object o) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        if (o == null) {
            return 0;
        }
        try {
            return Double.parseDouble(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static String snippet(String s) {
        if (s == null) {
            return "(空)";
        }
        String t = s.strip();
        return t.length() <= 300 ? t : t.substring(0, 300) + "…";
    }
}
