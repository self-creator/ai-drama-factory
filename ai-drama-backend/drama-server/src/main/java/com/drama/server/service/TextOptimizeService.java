package com.drama.server.service;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.TextOptimizer;
import com.drama.plugin.api.dto.OptimizeRequest;
import com.drama.plugin.api.dto.OptimizeResult;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.pipeline.HostPluginContext;
import com.drama.server.repo.DramaProjectRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 文本优化服务：把"帮我润一润这段"接到插件能力上。
 *
 * <p>三条纪律：
 * <ol>
 *   <li><b>只返回候选，绝不写库。</b>优化是可逆的辅助，采纳与否由用户点"保存"决定。
 *       自动写库会让"AI 改了我的稿子还没告诉我"变成既成事实。</li>
 *   <li><b>没有 provider 就如实说没有</b>，不回落到任何"假装优化"的本地实现。</li>
 *   <li><b>必须回传 providerId</b>，让界面能标出"这是大模型润色的"还是"这是本地规则改写的"。</li>
 * </ol>
 */
@Service
public class TextOptimizeService {

    private static final Logger log = LoggerFactory.getLogger(TextOptimizeService.class);

    private final DramaKernel kernel;
    private final DramaProjectRepository projectRepo;

    @Value("${drama.data-dir:./data}")
    private String dataDir;

    public TextOptimizeService(DramaKernel kernel, DramaProjectRepository projectRepo) {
        this.kernel = kernel;
        this.projectRepo = projectRepo;
    }

    public Map<String, Object> optimize(String projectId, String stageRaw, String text,
                                        String instruction, String field) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("待优化文本不能为空");
        }
        StageKey stage = StageKey.parse(stageRaw);
        DramaProject p = projectRepo.findById(projectId).orElse(null);

        TextOptimizer optimizer = (TextOptimizer) kernel.activeProvider(Capability.TEXT_OPTIMIZER)
                .orElseThrow(() -> new IllegalStateException(
                        "缺少能力 TextOptimizer：当前没有任何文本优化 provider（检查插件是否已放入 plugins/ 并热重载）"));

        String providerId = kernel.activeProviderId(Capability.TEXT_OPTIMIZER).orElse("unknown");
        String contextJson = p == null ? null : contextOf(p);

        OptimizeRequest req = new OptimizeRequest(projectId, stage.name(), field,
                text, instruction, contextJson);
        OptimizeResult r = optimizer.optimize(req, new HostPluginContext(providerId, dataDir, null));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("providerId", r.providerId() == null ? providerId : r.providerId());
        out.put("text", r.text());
        out.put("notes", r.notes());
        out.put("originalText", text);
        // 界面靠这个标记如实区分"大模型润色"与"本地规则改写"
        out.put("mock", DramaKernel.isMock(r.providerId() == null ? providerId : r.providerId()));
        log.info("[optimize] 项目 {} 工序 {} provider={} 原文 {} 字 → 结果 {} 字",
                projectId, stage.displayName(), out.get("providerId"), text.length(),
                r.text() == null ? 0 : r.text().length());
        return out;
    }

    /** 给优化器一点上下文（题材/风格/规模），让改写方向不至于跑偏。 */
    private String contextOf(DramaProject p) {
        return "{\"title\":\"" + esc(p.getTitle()) + "\",\"theme\":\"" + esc(p.getTheme())
                + "\",\"style\":\"" + esc(p.getStyle()) + "\",\"episodeCount\":" + p.getEpisodeCount()
                + ",\"scenesPerEpisode\":" + p.getScenesPerEpisode() + "}";
    }

    private String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
