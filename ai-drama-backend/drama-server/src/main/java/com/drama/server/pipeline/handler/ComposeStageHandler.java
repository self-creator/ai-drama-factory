package com.drama.server.pipeline.handler;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.VideoComposer;
import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageResult;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.DramaEpisode;
import com.drama.server.model.entity.MediaAsset;
import com.drama.server.pipeline.HostPluginContext;
import com.drama.server.pipeline.PipelineContext;
import com.drama.server.pipeline.RequestFactory;
import com.drama.server.pipeline.StageHandler;
import com.drama.server.repo.DramaEpisodeRepository;
import com.drama.server.repo.MediaAssetRepository;
import com.drama.server.service.MediaProbe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * COMPOSE：成片合成。**整条流水线最贵的一道**——前面图/视频/配音的钱都已经花完。
 *
 * <p>因此这里有两条额外的动作：
 * <ol>
 *   <li>合成后**复验产物**：用 ffmpeg 探时长与音轨数，把成片时长落进 episode。
 *       接口 200 / 状态 COMPLETED 都会放过"没有声音的成片"（复盘 §1.1）。</li>
 *   <li>旧成片**取代 + 物理清理**：成片资产条数不随重跑累积。</li>
 * </ol>
 */
@Component
public class ComposeStageHandler implements StageHandler {

    private static final Logger log = LoggerFactory.getLogger(ComposeStageHandler.class);

    private final DramaKernel kernel;
    private final AssetWriter assetWriter;
    private final MediaProbe mediaProbe;
    private final MediaAssetRepository assetRepo;
    private final DramaEpisodeRepository episodeRepo;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public ComposeStageHandler(DramaKernel kernel, AssetWriter assetWriter, MediaProbe mediaProbe,
                               MediaAssetRepository assetRepo, DramaEpisodeRepository episodeRepo) {
        this.kernel = kernel;
        this.assetWriter = assetWriter;
        this.mediaProbe = mediaProbe;
        this.assetRepo = assetRepo;
        this.episodeRepo = episodeRepo;
    }

    @Override
    public StageKey stage() {
        return StageKey.COMPOSE;
    }

    @Override
    public StageResult execute(PipelineContext ctx) {
        VideoComposer composer = (VideoComposer) kernel.requireActive(
                Capability.VIDEO_COMPOSER, StageKey.COMPOSE);
        String providerId = HostPluginContext.providerIdOf(kernel, Capability.VIDEO_COMPOSER);

        // 重跑前：旧成片置为已取代（先标记、后落新，失败不丢数据）
        java.util.List<MediaAsset> oldFilms = assetRepo
                .findByProjectIdAndAssetTypeAndSupersededFalseOrderByCreatedAtAsc(
                        ctx.projectId(), MediaAsset.TYPE_FILM);
        assetWriter.supersede(ctx.projectId(), null, MediaAsset.TYPE_FILM);

        StageResult r = composer.compose(RequestFactory.build(ctx, StageKey.COMPOSE),
                new HostPluginContext(providerId, dataDir, null));

        // ---- 产物复验（§1.1 的验收教训：必须探产物本身）----
        java.util.List<MediaAssetDto> verified = new java.util.ArrayList<>();
        for (MediaAssetDto dto : r.assets()) {
            Long duration = dto.durationMs() != null && dto.durationMs() > 0
                    ? dto.durationMs() : mediaProbe.probeDurationMs(dto.uri());
            long size = dto.sizeBytes() > 0 ? dto.sizeBytes() : mediaProbe.sizeOf(dto.uri());
            int audioTracks = mediaProbe.probeAudioStreamCount(dto.uri());
            if (audioTracks <= 0) {
                // 有音轨却没混进去 = "没有声音的成片"。这正是 §1.2 那类静默降级，
                // 所以这里**判定阶段失败**，而不是让它 COMPLETED。
                log.error("[pipeline] 成片复验失败：{} 不含任何音轨（配音/BGM 未混入）", dto.uri());
                throw new IllegalStateException(
                        "成片合成失败：产物不含音轨（配音/BGM 未混入）—— 拒绝产出一个没有声音的成片");
            }
            log.info("[pipeline] 成片复验：{} 时长 {} ms / 体积 {} B / 音轨 {} 条",
                    fileName(dto.uri()), duration, size, audioTracks);
            verified.add(new MediaAssetDto(dto.assetType(), dto.uri(), dto.mimeType(),
                    size, duration, dto.metaJson()));
        }

        assetWriter.write(ctx.projectId(), null, null, providerId, verified);
        syncEpisodeFilmUri(ctx.projectId(), verified);
        purgeSupersededFiles(oldFilms);

        return new StageResult(providerId, r.summary(), r.payloadJson(), verified, r.estimated());
    }

    /** 把成片 URI 回写到分集 —— 分发阶段的 resolveVideoUri 靠它，且必须容忍 null（§2.4）。 */
    private void syncEpisodeFilmUri(String projectId, java.util.List<MediaAssetDto> films) {
        if (films.isEmpty()) {
            return;
        }
        String uri = films.get(0).uri();
        Long duration = films.get(0).durationMs();
        java.util.List<DramaEpisode> episodes = episodeRepo.findByProjectIdOrderByEpisodeNoAsc(projectId);
        for (DramaEpisode ep : episodes) {
            ep.setFilmUri(uri);
            ep.setFilmDurationMs(duration);
            episodeRepo.save(ep);
        }
    }

    /** 物理删除被取代的旧成片文件（磁盘不留残骸）。 */
    private void purgeSupersededFiles(java.util.List<MediaAsset> oldFilms) {
        for (MediaAsset a : oldFilms) {
            try {
                if (a.getUri() != null && a.getUri().startsWith("file:")) {
                    java.nio.file.Path p = java.nio.file.Paths.get(java.net.URI.create(a.getUri()));
                    boolean deleted = java.nio.file.Files.deleteIfExists(p);
                    log.info("[pipeline] 旧成片文件清理：{}（{}）", p.getFileName(), deleted ? "已删除" : "本就不存在");
                }
            } catch (Exception e) {
                log.warn("[pipeline] 旧成片文件清理失败（不影响本次成片）: {}", e.getMessage());
            }
        }
    }

    private String fileName(String uri) {
        int i = uri == null ? -1 : uri.lastIndexOf('/');
        return i < 0 ? String.valueOf(uri) : uri.substring(i + 1);
    }
}
