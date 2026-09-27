package com.drama.server.web;

import com.drama.plugin.api.Capability;
import com.drama.plugin.api.StageKey;
import com.drama.server.kernel.DramaKernel;
import com.drama.server.model.entity.AppUser;
import com.drama.server.model.entity.StageOverride;
import com.drama.server.security.AuthFilter;
import com.drama.server.security.CurrentUser;
import com.drama.server.service.DramaService;
import com.drama.server.service.StageOverrideService;
import com.drama.server.service.TextOptimizeService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 人工干预：让用户在任意一道工序上"自己出活儿"。
 *
 * <p>回答的是"只给题材就跑完全程，质量不可控"这个真问题——
 * 把每道工序都开一个口子，用户可以在任何时刻塞进自己的文本或素材，
 * 然后从下一道继续。机器保规模，人保关键帧。
 *
 * <p>接口刻意按"工序"而不是按"字段"设计：工序是用户脑子里已有的概念
 * （界面上就是那 11 个步骤条），字段是实现的细节。
 */
@RestController
@RequestMapping("/api/dramas")
public class OverrideController {

    private final StageOverrideService overrideService;
    private final TextOptimizeService optimizeService;
    private final DramaService dramaService;
    private final DramaKernel kernel;

    public OverrideController(StageOverrideService overrideService,
                              TextOptimizeService optimizeService,
                              DramaService dramaService,
                              DramaKernel kernel) {
        this.overrideService = overrideService;
        this.optimizeService = optimizeService;
        this.dramaService = dramaService;
        this.kernel = kernel;
    }

    /** 11 道工序各自的人工干预契约：能改什么、什么格式、为什么值得改。 */
    @GetMapping("/{id}/overrides/contracts")
    public Map<String, Object> contracts(@PathVariable String id) {
        CurrentUser.require();
        dramaService.requireOwned(id);
        List<Map<String, Object>> contracts = overrideService.contracts();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", contracts);
        out.put("total", contracts.size());
        return out;
    }

    /** 当前生效的人工覆盖清单。 */
    @GetMapping("/{id}/overrides")
    public Map<String, Object> list(@PathVariable String id) {
        CurrentUser.require();
        dramaService.requireOwned(id);
        List<Map<String, Object>> items = overrideService.listView(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }

    /**
     * 编辑上下文：回显这一环当前生效的产物 + 格式说明。
     *
     * <p>回显优先给人工覆盖——否则用户改完再打开页面会看到 AI 的旧稿，以为自己的修改丢了。
     */
    @GetMapping("/{id}/stages/{stage}/edit-context")
    public Map<String, Object> editContext(@PathVariable String id, @PathVariable String stage) {
        CurrentUser.require();
        Map<String, Object> ctx = overrideService.editContext(id, stage);
        // 如实透出这一环当前由谁提供：用户要能判断"我改的东西会不会真的被下游读走"
        StageKey key = StageKey.parse(stage);
        for (Capability cap : Capability.forStage(key)) {
            kernel.activeProviderId(cap).ifPresent(pid -> {
                ctx.put("activeProvider", pid);
                ctx.put("activeCapability", cap.simpleName());
                ctx.put("mock", DramaKernel.isMock(pid));
            });
        }
        if (!ctx.containsKey("activeProvider")) {
            // 空串而非 null：全局 non_null 序列化会把 null 值的键丢掉（application.yml:30），
            // 那样这一行等于没写，"这一环没有 provider"与"字段不存在"就又混在一起了。
            ctx.put("activeProvider", "");
            ctx.put("mock", false);
        }
        return ctx;
    }

    /** 提交文本覆盖（用户自己写的剧本/分镜/角色…）。 */
    @PutMapping("/{id}/stages/{stage}/override")
    public Map<String, Object> saveText(@PathVariable String id, @PathVariable String stage,
                                        @RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        String payload = body.get("payload") == null ? null : String.valueOf(body.get("payload"));
        String note = body.get("note") == null ? null : String.valueOf(body.get("note"));
        StageOverride o = overrideService.saveText(id, stage, payload, note, CurrentUser.requireId());
        return result("文本覆盖已保存", overrideService.view(o));
    }

    /** 上传媒体覆盖（自己的首帧 / 视频 / 配音 / 配乐 / 字幕 / 成片）。 */
    @PostMapping("/{id}/stages/{stage}/override/upload")
    public Map<String, Object> upload(@PathVariable String id, @PathVariable String stage,
                                      @RequestParam("file") MultipartFile file,
                                      @RequestParam(required = false) Integer episodeNo,
                                      @RequestParam(required = false) Integer sceneNo,
                                      @RequestParam(required = false) String note) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        StageOverride o = overrideService.saveMedia(id, stage, episodeNo, sceneNo, file,
                note, CurrentUser.requireId());
        return result("素材已上传并生效", overrideService.view(o));
    }

    /** 撤销覆盖（不传集/场号则整道工序撤销）。 */
    @DeleteMapping("/{id}/stages/{stage}/override")
    public Map<String, Object> revoke(@PathVariable String id, @PathVariable String stage,
                                      @RequestParam(required = false) Integer episodeNo,
                                      @RequestParam(required = false) Integer sceneNo) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        int n = (episodeNo == null && sceneNo == null)
                ? overrideService.deleteStage(id, stage)
                : overrideService.deleteSlot(id, stage,
                        episodeNo == null ? 0 : episodeNo, sceneNo == null ? 0 : sceneNo);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("removed", n);
        out.put("message", n == 0 ? "没有可撤销的人工产物" : "已撤销 " + n + " 项，该工序回到机器产出");
        return out;
    }

    /**
     * ★ 应用人工产物并续跑：把用户给的产物当作该工序的产出，从下一道工序继续。
     *
     * <p>这是"随时插入工序"的主按钮。它的效果在界面上必须能看见：
     * 改了剧本 → 从合规开始跑，后面的角色/分镜/画面全部跟着新剧本来。
     */
    @PostMapping("/{id}/stages/{stage}/apply")
    public Map<String, Object> apply(@PathVariable String id, @PathVariable String stage) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        // ★ 人工覆盖会改写项目产物并触发续跑（同样消耗 owner 的积分）
        dramaService.requireOwned(id);
        return dramaService.applyManual(id, StageKey.parse(stage), CurrentUser.requireId());
    }

    /**
     * 文本优化：把一段原文交给 TextOptimizer 润色。
     *
     * <p>**只返回候选、不落库**——是否采纳由用户决定。这一点是硬要求：
     * 自动写库会让"AI 悄悄改了我的稿子"成为既成事实。
     */
    @PostMapping("/{id}/stages/{stage}/optimize")
    public Map<String, Object> optimize(@PathVariable String id, @PathVariable String stage,
                                        @RequestBody Map<String, Object> body) {
        AuthFilter.requireRole(AppUser.Role.ADMIN, AppUser.Role.EDITOR);
        String text = body.get("text") == null ? null : String.valueOf(body.get("text"));
        String instruction = body.get("instruction") == null ? null : String.valueOf(body.get("instruction"));
        String field = body.get("field") == null ? null : String.valueOf(body.get("field"));
        return optimizeService.optimize(id, stage, text, instruction, field);
    }

    private Map<String, Object> result(String message, Map<String, Object> data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("message", message);
        out.put("override", data);
        return out;
    }
}
