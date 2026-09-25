package com.drama.server.distribution;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.DistributionPlatform;
import com.drama.plugin.api.PluginContext;
import com.drama.server.event.DramaEvents;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.DistributionRecord;
import com.drama.server.model.entity.DramaEpisode;
import com.drama.server.repo.DistributionRecordRepository;
import com.drama.server.repo.DramaEpisodeRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 多平台分发。
 *
 * <p>这个类里有两条从事故里学来的硬约束：
 *
 * <ol>
 *   <li><b>平台列表按 platformId 归并</b>（复盘 §3.3）。原实现把 mock(4) + real(5) 平铺成 9 条，
 *       且 mock 用 {@code wechat-channels}、real 用 {@code wechat_channels}
 *       ⇒ 同一平台算两个，前端下拉出现两个一模一样的"抖音"。
 *       这里按 platformId 归并、带 providers 溯源，界面与实际发布**同源**。</li>
 *   <li><b>可能为 null 的字段永不裸进 stream</b>（复盘 §2.4）。
 *       {@code map(Episode::getFilmUri).findFirst()} 会因 {@code Optional.of} 不容忍 null 而 NPE，
 *       而 NPE 无消息 ⇒ 手动发布 500 ⇒ 状态不推进 ⇒ 定时任务每 15 秒重试一次永不停止。</li>
 * </ol>
 */
@Service
public class DistributionService {

    private static final Logger log = LoggerFactory.getLogger(DistributionService.class);

    private final DramaKernel kernel;
    private final DistributionRecordRepository recordRepo;
    private final DramaEpisodeRepository episodeRepo;
    private final ApplicationEventPublisher events;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public DistributionService(DramaKernel kernel, DistributionRecordRepository recordRepo,
                               DramaEpisodeRepository episodeRepo, ApplicationEventPublisher events) {
        this.kernel = kernel;
        this.recordRepo = recordRepo;
        this.episodeRepo = episodeRepo;
        this.events = events;
    }

    /**
     * 平台列表：按 platformId **归并**，同一平台只出一条，并带 providers 溯源。
     *
     * <p>这样做的结果与发布时的选择规则同源：界面显示几个平台，实际就能发到几个平台。
     */
    public List<Map<String, Object>> platforms() {
        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();

        List<DistributionPlatform> all = kernel.instances(Capability.DISTRIBUTION_PLATFORM,
                DistributionPlatform.class);
        for (DistributionPlatform p : all) {
            // 平台 ID 统一：下划线形式。历史数据里的连字符形式在这里归一
            String id = normalizePlatformId(p.platformId());
            Map<String, Object> entry = merged.computeIfAbsent(id, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("platformId", k);
                m.put("platformName", p.platformName());
                m.put("providers", new ArrayList<String>());
                m.put("ready", false);
                return m;
            });
            @SuppressWarnings("unchecked")
            List<String> providers = (List<String>) entry.get("providers");
            String pid = safeProviderId(p);
            if (!providers.contains(pid)) {
                providers.add(pid);
            }
            if (p.ready()) {
                entry.put("ready", true);
            }
        }
        return new ArrayList<>(merged.values());
    }

    /** {@code wechat-channels} → {@code wechat_channels}：同一平台只能有一个 ID。 */
    private String normalizePlatformId(String raw) {
        if (raw == null) {
            return "unknown";
        }
        return raw.trim().toLowerCase().replace('-', '_');
    }

    private String safeProviderId(DistributionPlatform p) {
        try {
            return p.providerId();
        } catch (RuntimeException e) {
            return p.getClass().getSimpleName();
        }
    }

    /**
     * 发布一集。
     *
     * <p>除状态前置校验外**全程 try 兜底并落终态**——这个方法会被定时任务反复捞起，
     * 停在中间态抛异常会被无限重试，比一次失败难发现得多（复盘 §2.4）。
     */
    @Transactional
    public DistributionRecord publish(String recordId) {
        DistributionRecord rec = recordRepo.findById(recordId).orElse(null);
        if (rec == null) {
            log.warn("[distribution] 排期单 {} 不存在", recordId);
            return null;
        }
        if (rec.isTerminal()) {
            log.debug("[distribution] 排期单 {} 已是终态 {}，跳过", recordId, rec.getStatus());
            return rec;
        }

        try {
            rec.setAttempts(rec.getAttempts() + 1);

            String videoUri = resolveVideoUri(rec.getProjectId(), rec.getEpisodeNo());
            if (videoUri == null) {
                // 这个友好分支曾经是**死代码**（因为上游 NPE 先炸了）。现在它真的会执行。
                return finish(rec, DistributionRecord.Status.FAILED, "成片不存在：该集尚未产出成片，无法发布");
            }

            DistributionPlatform platform = findPlatform(rec.getPlatformId(), rec.getProviderId());
            if (platform == null) {
                return finish(rec, DistributionRecord.Status.FAILED,
                        "找不到平台 " + rec.getPlatformId() + " 的可用 provider");
            }
            if (!platform.ready()) {
                return finish(rec, DistributionRecord.Status.FAILED,
                        "平台 " + rec.getPlatformId() + " 未授权（缺凭证），无法发布");
            }

            rec.setProviderId(safeProviderId(platform));

            DistributionPlatform.PublishRequest req = new DistributionPlatform.PublishRequest(
                    rec.getProjectId(), rec.getEpisodeNo(), videoUri, rec.getTitle(),
                    rec.getDescription(),
                    rec.getTags() == null ? List.of()
                            : List.of(rec.getTags().split("\\s*,\\s*")));

            DistributionPlatform.PublishResult result = platform.publish(req, pluginCtx(rec.getProviderId()));
            if (result == null || !result.success()) {
                // 失败必须落终态：否则定时任务会每 15 秒重试一次、永不停止
                String msg = result == null ? "provider 返回 null（异常被吞掉）" : result.message();
                return finish(rec, DistributionRecord.Status.FAILED, msg);
            }

            rec.setStatus(DistributionRecord.Status.PUBLISHED.name());
            rec.setExternalId(result.externalId());
            rec.setPermalink(result.permalink());
            rec.setPublishedAt(Instant.now());
            rec.setLastError(null);
            recordRepo.save(rec);

            events.publishEvent(new DramaEvents.DistributionSucceeded(
                    rec.getProjectId(), rec.getPlatformId(), result.externalId(), result.permalink()));
            log.info("[distribution] 发布成功: {} → {}（provider={}）",
                    rec.getPlatformId(), result.externalId(), rec.getProviderId());
            return rec;
        } catch (Exception e) {
            // ★ 全兜底：任何异常都要落终态，绝不允许"停在 SCHEDULED 被无限重试"
            log.error("[distribution] 排期单 {} 发布异常", recordId, e);
            return finish(rec, DistributionRecord.Status.FAILED,
                    e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "(无消息)" : e.getMessage()));
        }
    }

    /**
     * 取该集成片 URI。
     *
     * <p>★ 刻意写成显式循环而不是 stream：{@code map(getter).findFirst()} 遇 null 元素会抛
     * {@code NullPointerException}（{@code findFirst} 内部走 {@code Optional.of}，不容忍 null）。
     * 这个 NPE 无消息、导致手动发布 500、状态不推进、定时任务无限重试（复盘 §2.4）。
     */
    private String resolveVideoUri(String projectId, int episodeNo) {
        List<DramaEpisode> episodes = episodeRepo.findByProjectIdOrderByEpisodeNoAsc(projectId);
        DramaEpisode hit = episodes.stream()
                .filter(Objects::nonNull)
                .filter(e -> e.getEpisodeNo() == episodeNo)
                .findFirst()
                .orElse(null);
        if (hit == null) {
            // 兜底：找不到对应集时，挑第一个有片子的集
            for (DramaEpisode e : episodes) {
                if (e != null && e.getFilmUri() != null && !e.getFilmUri().isBlank()) {
                    return e.getFilmUri();
                }
            }
            return null;
        }
        String uri = hit.getFilmUri();
        return (uri == null || uri.isBlank()) ? null : uri;
    }

    private DistributionPlatform findPlatform(String platformId, String preferredProvider) {
        String id = normalizePlatformId(platformId);
        List<DistributionPlatform> candidates = kernel.instances(Capability.DISTRIBUTION_PLATFORM,
                DistributionPlatform.class);
        DistributionPlatform fallback = null;
        for (DistributionPlatform p : candidates) {
            if (!id.equals(normalizePlatformId(p.platformId()))) {
                continue;
            }
            if (preferredProvider != null && preferredProvider.equals(safeProviderId(p))) {
                return p;
            }
            if (fallback == null) {
                fallback = p;
            }
        }
        return fallback;
    }

    private DistributionRecord finish(DistributionRecord rec, DistributionRecord.Status status, String error) {
        rec.setStatus(status.name());
        rec.setLastError(error);
        recordRepo.save(rec);
        events.publishEvent(new DramaEvents.DistributionFailed(rec.getProjectId(), rec.getPlatformId(), error));
        log.warn("[distribution] 排期单 {} 落终态 {}: {}", rec.getId(), status, error);
        return rec;
    }

    private PluginContext pluginCtx(String pluginId) {
        return new SimplePluginContext(pluginId, dataDir);
    }

    /** 最小上下文：分发只需要配置读取能力。 */
    private record SimplePluginContext(String pluginId, String dataDir) implements PluginContext {
        @Override
        public String config(String property, String envVar, String defaultValue) {
            String v = System.getProperty(property);
            if (v != null && !v.isBlank()) {
                return v;
            }
            return envVar == null ? defaultValue : System.getenv().getOrDefault(envVar, defaultValue);
        }

        @Override
        public java.nio.file.Path mediaDir() {
            return Paths.get(dataDir, "media").toAbsolutePath();
        }

        @Override
        public java.nio.file.Path workDir() {
            return Paths.get(dataDir, "work").toAbsolutePath();
        }

        @Override
        public com.drama.plugin.api.ProgressReporter progress() {
            return com.drama.plugin.api.ProgressReporter.NOOP;
        }
    }

    public List<DistributionRecord> recordsOf(String projectId) {
        return recordRepo.findByProjectIdOrderByCreatedAtDesc(projectId);
    }
}
