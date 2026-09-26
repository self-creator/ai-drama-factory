package com.drama.server.pipeline.handler;

import com.drama.plugin.api.BgmProvider;
import com.drama.plugin.api.Capability;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.StageResult;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.MediaAsset;
import com.drama.server.pipeline.HostPluginContext;
import com.drama.server.pipeline.PipelineContext;
import com.drama.server.pipeline.RequestFactory;
import com.drama.server.pipeline.StageHandler;
import com.drama.server.repo.MediaAssetRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * BGM：配乐。
 *
 * <p>有一条容易写反的语义（复盘 §1.3）：**没有曲库时必须返回 null 并把残留 URI 清掉**。
 * 曾经的实现是静默给一个 21 字节的假 mp3，界面上显示"配乐已生成"
 * ——宁可明确"没有"，不要静默"假的"（复盘 §4）。
 */
@Component
public class BgmStageHandler implements StageHandler {

    private static final Logger log = LoggerFactory.getLogger(BgmStageHandler.class);

    private final DramaKernel kernel;
    private final AssetWriter assetWriter;
    private final MediaAssetRepository assetRepo;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public BgmStageHandler(DramaKernel kernel, AssetWriter assetWriter, MediaAssetRepository assetRepo) {
        this.kernel = kernel;
        this.assetWriter = assetWriter;
        this.assetRepo = assetRepo;
    }

    @Override
    public StageKey stage() {
        return StageKey.BGM;
    }

    @Override
    public StageResult execute(PipelineContext ctx) {
        BgmProvider bgm = (BgmProvider) kernel.requireActive(Capability.BGM_PROVIDER, StageKey.BGM);
        String providerId = HostPluginContext.providerIdOf(kernel, Capability.BGM_PROVIDER);

        StageResult r = bgm.bgm(RequestFactory.build(ctx, StageKey.BGM),
                new HostPluginContext(providerId, dataDir, null));

        if (r == null) {
            // 无曲库：**明确"没有"**，并清掉可能残留的 URI
            int cleared = clearResidualBgm(ctx.projectId());
            log.warn("[pipeline] BGM：provider={} 无可用曲库，明确返回 null（清理残留 URI {} 条）",
                    providerId, cleared);
            return StageResult.of(providerId, "无可用曲库（明确返回 null，未产出配乐）", "{}");
        }

        // ★ 写入前先作废旧资产。否则每次 retry 都会**新增**一条 BGM 记录，
        //   资产表里并排躺着多条 AUDIO_BGM，"当前配乐到底是哪一个"就没有唯一答案
        //   （实测重跑一次后资产表里就有两条 bgm-*.mp3）。
        //   这与 SubtitleStageHandler 的做法保持一致。
        assetWriter.supersede(ctx.projectId(), null, MediaAsset.TYPE_AUDIO_BGM);
        assetWriter.write(ctx.projectId(), null, null, providerId, r.assets());
        return new StageResult(providerId, r.summary(), r.payloadJson(), r.assets(), r.estimated());
    }

    /** 清掉残留 BGM URI：宁可明确"没有"，不留一个指向假文件的记录。 */
    private int clearResidualBgm(String projectId) {
        java.util.List<MediaAsset> old = assetRepo
                .findByProjectIdAndAssetTypeAndSupersededFalseOrderByCreatedAtAsc(
                        projectId, MediaAsset.TYPE_AUDIO_BGM);
        int n = 0;
        for (MediaAsset a : old) {
            a.setSuperseded(true);
            a.setUri("");
            assetRepo.save(a);
            n++;
        }
        return n;
    }
}
