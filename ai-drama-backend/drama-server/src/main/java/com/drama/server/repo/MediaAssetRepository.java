package com.drama.server.repo;

import com.drama.server.model.entity.MediaAsset;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface MediaAssetRepository extends JpaRepository<MediaAsset, String> {

    /** 默认查询必须排除已被取代的资产——否则重跑会让列表越滚越长。 */
    List<MediaAsset> findByProjectIdAndSupersededFalseOrderByCreatedAtAsc(String projectId);

    /** 含已取代的全量（人工覆盖撤销时要按 uri 反查并清理）。 */
    List<MediaAsset> findByProjectIdOrderByCreatedAtAsc(String projectId);

    List<MediaAsset> findByProjectIdAndAssetTypeAndSupersededFalseOrderByCreatedAtAsc(String projectId,
                                                                                     String assetType);

    List<MediaAsset> findByProjectIdAndEpisodeNoAndAssetTypeAndSupersededFalse(
            String projectId, int episodeNo, String assetType);

    List<MediaAsset> findByProjectIdAndProviderIdAndSupersededFalse(String projectId, String providerId);

    long countByProjectIdAndSupersededFalse(String projectId);

    List<MediaAsset> findByEpisodeIdAndAssetTypeAndSupersededFalse(String episodeId, String assetType);

    void deleteByProjectId(String projectId);

    void deleteByEpisodeId(String episodeId);
}
