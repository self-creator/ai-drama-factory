package com.drama.server.web;

import com.drama.plugin.api.StageKey;
import com.drama.plugin.api.dto.DramaSpec;
import com.drama.server.model.entity.DramaProject;
import com.drama.server.model.entity.MediaAsset;
import com.drama.server.model.entity.TaskLog;
import com.drama.server.progress.StageProgressService;
import com.drama.server.repo.MediaAssetRepository;
import com.drama.server.repo.TaskLogRepository;
import com.drama.server.security.AuthFilter;
import com.drama.server.security.CurrentUser;
import com.drama.server.service.DramaService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 剧集项目：创建 / 启动 / 重试 / 状态 / 分集分场 / 资产 / 日志 / 进度。 */
@RestController
@RequestMapping("/api/dramas")
public class DramaController {

    private final DramaService dramaService;
    private final MediaAssetRepository assetRepo;
    private final TaskLogRepository logRepo;
    private final StageProgressService progressService;

    public DramaController(DramaService dramaService, MediaAssetRepository assetRepo,
                           TaskLogRepository logRepo, StageProgressService progressService) {
        this.dramaService = dramaService;
        this.assetRepo = assetRepo;
        this.logRepo = logRepo;
        this.progressService = progressService;
    }

    /** 创建剧集项目。 */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        CurrentUser.require();
        DramaSpec spec = new DramaSpec(
                str(body, "title"),
                str(body, "theme"),
                str(body, "style"),
                intOf(body, "episodeCount", 1),
                intOf(body, "scenesPerEpisode", 3));
        DramaProject p = dramaService.create(spec, CurrentUser.requireId());
        return detailView(p.getId());
    }

    /** 列表。 */
    @GetMapping
    public List<Map<String, Object>> list() {
        var user = CurrentUser.require();
        List<Map<String, Object>> out = new ArrayList<>();
        for (DramaProject p : dramaService.list(user.getId(), user.getRole() == com.drama.server.model.entity.AppUser.Role.ADMIN)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.getId());
            m.put("title", p.getTitle());
            m.put("theme", p.getTheme());
            m.put("style", p.getStyle());
            m.put("status", p.getStatus().name());
            m.put("currentStage", p.getCurrentStage());
            m.put("lastCompletedStage", p.getLastCompletedStage());
            m.put("episodeCount", p.getEpisodeCount());
            m.put("creditsConsumed", p.getCreditsConsumed());
            m.put("createdAt", p.getCreatedAt());
            out.add(m);
        }
        return out;
    }

    /** 启动全流程生产（异步）。 */
    @PostMapping("/{id}/start")
    public Map<String, Object> start(@PathVariable String id) {
        // ★ 先校验归属：start 会消耗**项目 owner** 的积分，越权触发 = 花别人的钱
        dramaService.requireOwned(id);
        DramaProject p = dramaService.start(id, CurrentUser.requireId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", p.getId());
        out.put("status", p.getStatus().name());
        out.put("message", "已启动，正在按 11 道工序推进");
        return out;
    }

    /**
     * 从失败阶段重试。
     *
     * <p>{@code fromStage=COMPOSE} / {@code TTS} 是**低成本验收手段**：
     * 复用已有图/视频，只重跑最后一段，花几秒就能验证成片是否正常。
     */
    @PostMapping("/{id}/retry")
    public Map<String, Object> retry(@PathVariable String id,
                                     @RequestParam(required = false) String fromStage) {
        // ★ 同上：retry 也会消耗 owner 的积分，并覆盖其已生成的产物
        dramaService.requireOwned(id);
        StageKey from = StageKey.parse(fromStage);
        DramaProject p = dramaService.retry(id, from, CurrentUser.requireId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("resumedFrom", from.name());
        out.put("status", p.getStatus().name());
        out.put("projectId", p.getId());
        return out;
    }

    /** 项目状态（含完整剧本/角色）。 */
    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable String id) {
        CurrentUser.require();
        return detailView(id);
    }

    private Map<String, Object> detailView(String id) {
        DramaProject p = dramaService.requireOwned(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", p.getId());
        out.put("title", p.getTitle());
        out.put("theme", p.getTheme());
        out.put("style", p.getStyle());
        out.put("status", p.getStatus().name());
        out.put("currentStage", p.getCurrentStage());
        out.put("lastCompletedStage", p.getLastCompletedStage());
        out.put("episodeCount", p.getEpisodeCount());
        out.put("scenesPerEpisode", p.getScenesPerEpisode());
        out.put("scriptJson", p.getScriptJson());
        out.put("charactersJson", p.getCharactersJson());
        out.put("storyboardJson", p.getStoryboardJson());
        out.put("lastError", p.getLastError());
        out.put("creditsConsumed", p.getCreditsConsumed());
        out.put("createdAt", p.getCreatedAt());
        out.put("startedAt", p.getStartedAt());
        out.put("finishedAt", p.getFinishedAt());
        out.put("canRetry", p.isTerminal() && p.getStatus() != DramaProject.Status.COMPLETED);
        return out;
    }

    /** 生产队列（含 11 道工序状态——本地补齐，不依赖后端 stages 字段）。 */
    @GetMapping("/{id}/queue")
    public Map<String, Object> queue(@PathVariable String id) {
        // queue 本身只读，但它内部走的是 require(id)（只查存在、不校验归属），
        // 所以这里必须显式拦一道，否则它会成为越权读项目的旁路。
        dramaService.requireOwned(id);
        return dramaService.queue(id);
    }

    /**
     * 分集。
     *
     * <p>★ 先 {@code require(id)}：不存在的项目要**明确报错**，不是静默返回空数组。
     * 同层的 {@code /queue}、{@code /assets} 一直这么做，而这里曾经漏了 ——
     * 于是「项目不存在」与「项目存在但还没分集」在响应上无法区分，
     * 前端只能显示空白，排查时也看不出是打错了 id。
     */
    @GetMapping("/{id}/episodes")
    public List<Map<String, Object>> episodes(@PathVariable String id) {
        CurrentUser.require();
        dramaService.requireOwned(id);
        return dramaService.episodesWithScenes(id);
    }

    /**
     * 分场（含图/视频/音频 URI）。
     *
     * <p>两种"空"必须分开：**集不存在**要报错（多半是 id 取错或该集已删）；
     * **集存在但还没分场**返回空数组，这是合法状态。
     */
    @GetMapping("/{id}/episodes/{eid}/scenes")
    public List<Map<String, Object>> scenes(@PathVariable String id, @PathVariable String eid) {
        CurrentUser.require();
        dramaService.requireOwned(id);
        for (Map<String, Object> ep : dramaService.episodesWithScenes(id)) {
            if (eid.equals(ep.get("id"))) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> scenes = (List<Map<String, Object>>) ep.get("scenes");
                return scenes == null ? List.of() : scenes;
            }
        }
        throw new IllegalArgumentException("该集不存在: " + eid + "（项目 " + id + "）");
    }

    /**
     * 全部媒体资产。
     *
     * <p>空表时**不是默默返回空数组**，而是带上"X 资产尚未生成（流水线正在执行：Y）"的提示
     * ——曾经的现象是：点 VIDEO 那一步写了 {@code ?tab=assets&type=VIDEO}，刷新后只剩 VIDEO 过滤，
     * 图已生成却显示空表（复盘 §3.2）。
     */
    @GetMapping("/{id}/assets")
    public Map<String, Object> assets(@PathVariable String id,
                                      @RequestParam(required = false) String type) {
        CurrentUser.require();
        List<MediaAsset> assets = dramaService.assets(id, type);
        DramaProject p = dramaService.requireOwned(id);

        List<Map<String, Object>> items = new ArrayList<>();
        for (MediaAsset a : assets) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.getId());
            m.put("assetType", a.getAssetType());
            m.put("uri", a.getUri());
            m.put("providerId", a.getProviderId());
            m.put("mimeType", a.getMimeType());
            m.put("sizeBytes", a.getSizeBytes());
            m.put("durationMs", a.getDurationMs());
            m.put("episodeNo", a.getEpisodeNo());
            m.put("sceneNo", a.getSceneNo());
            items.add(m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        if (items.isEmpty() && type != null && !type.isBlank()) {
            out.put("empty", type + " 资产尚未生成"
                    + (p.getStatus() == DramaProject.Status.RUNNING
                    ? "（流水线正在执行：" + displayStage(p.getCurrentStage()) + "）"
                    : "（当前状态：" + p.getStatus().name() + "）"));
        }
        return out;
    }

    private String displayStage(String stage) {
        return stage == null ? "未知" : StageKey.parse(stage).displayName();
    }

    /** 流水线执行日志。 */
    @GetMapping("/{id}/logs")
    public List<Map<String, Object>> logs(@PathVariable String id,
                                          @RequestParam(required = false) String level) {
        CurrentUser.require();
        dramaService.requireOwned(id);
        List<TaskLog> logs = (level == null || level.isBlank())
                ? logRepo.findByProjectIdOrderByCreatedAtAsc(id)
                : logRepo.findByProjectIdAndLevelOrderByCreatedAtDesc(id, level.toUpperCase());
        List<Map<String, Object>> out = new ArrayList<>();
        for (TaskLog l : logs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", l.getId());
            m.put("stage", l.getStage());
            m.put("level", l.getLevel());
            m.put("message", l.getMessage());
            m.put("providerId", l.getProviderId());
            m.put("createdAt", l.getCreatedAt());
            out.add(m);
        }
        return out;
    }

    /**
     * ★ 实时进度（排队位置 / 已等待）。
     *
     * <p>专用 {@code PROGRESS} 级别，**不污染"完成"判定**：验收脚本靠
     * "INFO 级里没有完成字样"来判终态，进度若混在 INFO 里会让它误判。
     */
    @GetMapping("/{id}/progress")
    public Map<String, Object> progress(@PathVariable String id) {
        CurrentUser.require();
        dramaService.requireOwned(id);
        return progressService.snapshotOf(id);
    }

    /** 删除项目（级联清理）。 */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id,
                                      @RequestParam(defaultValue = "true") boolean purgeFiles) {
        AuthFilter.requireRole(com.drama.server.model.entity.AppUser.Role.ADMIN,
                com.drama.server.model.entity.AppUser.Role.EDITOR);
        // ★ 删除不可逆（连产物一起清），越权删除 = 直接毁掉别人的东西
        dramaService.requireOwned(id);
        return dramaService.delete(id, purgeFiles);
    }

    private String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private int intOf(Map<String, Object> body, String key, int fallback) {
        Object v = body.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return v == null ? fallback : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
