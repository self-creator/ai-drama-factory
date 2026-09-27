package com.drama.server.progress;

import com.drama.plugin.api.StageKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 阶段进度服务：内存快照 + 节流落库。
 *
 * <p>存在的理由（复盘 §3.4，用户明确要求）：硅基流动的视频模型高峰期排队可达 **>34 分钟**，
 * 而轮询代码从不打日志 ⇒ 日志安静十几分钟，用户以为卡死了。
 *
 * <p>两个刻意的设计：
 * <ol>
 *   <li>进度落库用**专用 {@code PROGRESS} 级别**，与 INFO 的"阶段完成"在级别上就分开，
 *       不会污染前端对"完成"的判定（验收脚本靠"INFO 里没有完成字样"来判终态）。</li>
 *   <li>15 秒节流落库：ffmpeg/轮询每秒都在报，不节流会把 task_log 灌爆。</li>
 * </ol>
 * <p>前端拿到两帧上报之间会用**本地秒针续走**，否则数字停住看着像卡死。
 */
@Service
public class StageProgressService {

    private static final Logger log = LoggerFactory.getLogger(StageProgressService.class);

    /** 专用级别：独立于 INFO，不参与"完成"判定。 */
    private static final Logger progressLog = LoggerFactory.getLogger("com.drama.server.progress.StageProgress");

    private static final long THROTTLE_MS = 15_000L;

    /** 内存快照：projectId → 每个阶段最新一条进度。 */
    private final Map<String, Map<StageKey, Entry>> snapshots = new ConcurrentHashMap<>();

    /** 节流表：projectId + stage → 上次落库时间。 */
    private final Map<String, Long> lastFlush = new ConcurrentHashMap<>();

    /** 落库回调（由流水线/日志服务注入，避免 progress 包反向依赖持久层）。 */
    private volatile FlushSink flushSink = (projectId, stage, message, queuePos, waitedMs) -> {
    };

    public void setFlushSink(FlushSink sink) {
        this.flushSink = sink == null ? (p, s, m, q, w) -> {
        } : sink;
    }

    public void report(String pluginId, StageKey stage, String message, int queuePos, long waitedMs) {
        // 专用 PROGRESS 级别：既可见、又不污染完成判定
        progressLog.info("[progress] {} {}（队列位置 {}，已等待 {} 秒）",
                pluginId, message, queuePos < 0 ? "-" : queuePos,
                waitedMs < 0 ? "-" : waitedMs / 1000);

        if (stage == null) {
            return;
        }
        Entry e = new Entry(pluginId, stage, message, queuePos, waitedMs, Instant.now().toEpochMilli());
        snapshots.computeIfAbsent(projectIdOf(), k -> new ConcurrentHashMap<>()).put(stage, e);
    }

    /**
     * 带 projectId 的上报（插件上下文里没有 projectId，流水线执行时会设置当前项目）。
     * 这里用 ThreadLocal 是因为插件运行在流水线的虚拟线程上，链路天然对齐。
     */
    private static final ThreadLocal<String> CURRENT_PROJECT = new ThreadLocal<>();

    public static void bindProject(String projectId) {
        CURRENT_PROJECT.set(projectId);
    }

    public static void unbindProject() {
        CURRENT_PROJECT.remove();
    }

    private String projectIdOf() {
        String p = CURRENT_PROJECT.get();
        return p == null ? "unknown" : p;
    }

    /** 节流落库：超过 15 秒才真正写一次 task_log。 */
    public void flush(String projectId, StageKey stage, String message, int queuePos, long waitedMs) {
        String key = projectId + "#" + stage.name();
        long now = System.currentTimeMillis();
        Long prev = lastFlush.get(key);
        if (prev != null && now - prev < THROTTLE_MS) {
            return;
        }
        lastFlush.put(key, now);
        flushSink.append(projectId, stage, message, queuePos, waitedMs);
    }

    /**
     * {@code GET /api/dramas/{id}/progress} 的返回体。
     *
     * <p>★ **形状恒定**：没有在跑的进度时，同样返回
     * {@code items:[] / currentStage:"" / currentStageName:"" / elapsedMs:0 / hasProgress:false}。
     *
     * <p>两个坑叠在一起，只修一个是不够的：
     * <ol>
     *   <li>原先无快照时直接 {@code return out}（即 {@code {}}）—— 同一个接口两种字段集合，
     *       前端从"跑着"切到"跑完"就会读到 {@code undefined}，而接口一直是 200。</li>
     *   <li>改写成 {@code put("currentStage", null)} 后**键仍然不出现**：本工程全局配了
     *       {@code spring.jackson.default-property-inclusion: non_null}（application.yml:30），
     *       Jackson 会把 Map 里值为 null 的条目整个丢掉 ⇒ "写 null" 与 "不写" 在响应上等价。
     *       故这里必须用**空串**做哨兵，而不是 null。</li>
     * </ol>
     * 判"有没有在跑"请用 {@code hasProgress}，不要去猜字符串。
     */
    public Map<String, Object> snapshotOf(String projectId) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<StageKey, Entry> m = snapshots.get(projectId);
        if (m == null || m.isEmpty()) {
            out.put("items", List.of());
            out.put("currentStage", "");
            out.put("currentStageName", "");
            out.put("elapsedMs", 0L);
            out.put("hasProgress", false);
            return out;
        }
        List<Map<String, Object>> items = new ArrayList<>();
        StageKey latestStage = null;
        long latestAt = 0;
        for (Map.Entry<StageKey, Entry> e : m.entrySet()) {
            Entry v = e.getValue();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("stage", e.getKey().name());
            item.put("stageName", e.getKey().displayName());
            item.put("pluginId", v.pluginId());
            item.put("message", v.message());
            item.put("queuePos", v.queuePos());
            item.put("waitedMs", v.waitedMs());
            item.put("at", v.at());
            items.add(item);
            if (v.at() > latestAt) {
                latestAt = v.at();
                latestStage = e.getKey();
            }
        }
        out.put("items", items);
        out.put("currentStage", latestStage == null ? "" : latestStage.name());
        out.put("currentStageName", latestStage == null ? "" : latestStage.displayName());
        out.put("elapsedMs", latestAt == 0 ? 0L : System.currentTimeMillis() - latestAt);
        out.put("hasProgress", true);
        return out;
    }

    public void clear(String projectId) {
        snapshots.remove(projectId);
        lastFlush.keySet().removeIf(k -> k.startsWith(projectId + "#"));
    }

    /** 落库出口。 */
    public interface FlushSink {
        void append(String projectId, StageKey stage, String message, int queuePos, long waitedMs);
    }

    private record Entry(String pluginId, StageKey stage, String message,
                         int queuePos, long waitedMs, long at) {
    }
}
