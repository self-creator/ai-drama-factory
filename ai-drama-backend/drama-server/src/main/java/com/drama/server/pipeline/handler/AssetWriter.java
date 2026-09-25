package com.drama.server.pipeline.handler;

import com.drama.plugin.api.dto.MediaAssetDto;
import com.drama.plugin.api.dto.StageResult;
import com.drama.server.model.entity.MediaAsset;
import com.drama.server.repo.MediaAssetRepository;
import org.springframework.stereotype.Component;

import java.util.List;

/** 阶段处理器的公共落库逻辑：把插件回的 {@link MediaAssetDto} 变成资产记录。 */
@Component
public class AssetWriter {

    private final MediaAssetRepository assetRepo;

    public AssetWriter(MediaAssetRepository assetRepo) {
        this.assetRepo = assetRepo;
    }

    /**
     * 落库。**不覆盖旧资产**——重跑时新资产另起一条，旧的置 superseded 由
     * {@link #supersede} 处理，这样"成片资产条数不随重跑累积"才成立。
     *
     * @return 实际落库条数
     */
    public int write(String projectId, Integer episodeNo, Integer sceneNo, String providerId,
                     List<MediaAssetDto> assets) {
        if (assets == null || assets.isEmpty()) {
            return 0;
        }
        int n = 0;
        for (MediaAssetDto dto : assets) {
            if (dto == null || dto.uri() == null) {
                continue;
            }
            MediaAsset a = new MediaAsset();
            a.setProjectId(projectId);
            a.setEpisodeNo(episodeNo == null ? 0 : episodeNo);
            a.setSceneNo(sceneNo == null ? 0 : sceneNo);
            a.setAssetType(dto.assetType());
            a.setUri(dto.uri());
            a.setProviderId(providerId);
            a.setMimeType(dto.mimeType());
            a.setSizeBytes(dto.sizeBytes());
            a.setDurationMs(dto.durationMs());
            a.setMetaJson(dto.metaJson());
            assetRepo.save(a);
            n++;
        }
        return n;
    }

    /**
     * 把同类旧资产标记为已被取代 —— 用于"重跑某阶段后旧成片不再挂账"。
     *
     * <p>只标记不删文件：物理删除由 {@link #purgeSuperseded} 单独做，
     * 因为"先删文件再落库"在失败时会丢数据。
     */
    public int supersede(String projectId, Integer episodeNo, String assetType) {
        List<MediaAsset> old = episodeNo == null
                ? assetRepo.findByProjectIdAndAssetTypeAndSupersededFalseOrderByCreatedAtAsc(projectId, assetType)
                : assetRepo.findByProjectIdAndEpisodeNoAndAssetTypeAndSupersededFalse(projectId, episodeNo, assetType);
        int n = 0;
        for (MediaAsset a : old) {
            a.setSuperseded(true);
            assetRepo.save(a);
            n++;
        }
        return n;
    }

    public StageResult passThrough(String providerId, String summary, String payload) {
        return StageResult.of(providerId, summary, payload);
    }
}
