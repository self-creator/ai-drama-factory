package com.drama.server.web;

import com.drama.server.model.entity.MediaAsset;
import com.drama.server.security.CurrentUser;
import com.drama.server.service.DramaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 导出与下载。
 *
 * <p>踩过一个很典型的坑（复盘 §3.1）：前端 axios 实例 {@code baseURL='/api'}，
 * 而下载函数传入的 URL 自带 {@code /api} 前缀 ⇒ 拼成 {@code /api/api/…}
 * ⇒ {@code NoResourceFoundException: No static resource api/api/…}。
 *
 * <p>服务端这边的配合是：**所有下载路径都注册在 {@code /api} 之下**，
 * 且返回**完整可用的相对路径**（不带重复前缀），前端只需按
 * "URL 已含 /api 就清空 baseURL"处理一次即可覆盖全部下载点。
 */
@RestController
@RequestMapping("/api/dramas")
public class ExportController {

    private static final Logger log = LoggerFactory.getLogger(ExportController.class);

    /**
     * 产物 URI 中可能出现的存储根目录名。迁移/换机器后前缀会变，
     * 但这些根名之后的相对片段始终有效（详见 {@link #relocate}）。
     */
    private static final List<String> STORAGE_ROOTS = List.of("data-demo", "data", "work");

    private final DramaService dramaService;

    public ExportController(DramaService dramaService) {
        this.dramaService = dramaService;
    }

    /**
     * 下载单集成片（mp4）。
     *
     * <p>★ 三种"拿不到片子"的原因必须**分开报**，它们对用户是完全不同的动作：
     * <ol>
     *   <li><b>项目不存在</b>（id 打错 / 已删）→ {@code require(id)} 抛「项目不存在」；</li>
     *   <li><b>集不存在</b>（eid 打错 / 该集已删）→ 抛「该集不存在」；</li>
     *   <li><b>集在、但还没产出成片</b> → 才提示「去跑 COMPOSE 阶段」。</li>
     * </ol>
     * 之前三者共用一句"该集尚未产出成片，请先跑完 COMPOSE 阶段" —— 前两种情况下
     * 这句建议是**主动误导**：用户会去重跑流水线，而真实原因是参数错了。
     */
    @GetMapping("/{id}/export/film/{eid}")
    public ResponseEntity<Resource> film(@PathVariable String id, @PathVariable String eid) {
        CurrentUser.require();
        dramaService.requireOwned(id);
        Map<String, Object> ep = episodeOf(id, eid);
        if (ep == null) {
            throw new IllegalArgumentException("该集不存在: " + eid + "（项目 " + id + "）");
        }
        Object film = ep.get("filmUri");
        String uri = (film == null || String.valueOf(film).isBlank()) ? null : String.valueOf(film);
        if (uri == null) {
            throw new IllegalArgumentException(
                    "该集尚未产出成片（filmUri 为空）。请先跑完 COMPOSE 阶段，或从 COMPOSE 阶段重试");
        }
        return download(uri, "episode-" + eid + ".mp4");
    }

    /**
     * 取一集（含分场）。找不到返回 null。
     *
     * <p>替代原先那段 {@code .filter(...).findFirst().map(e -> (DramaEpisode) null).orElse(null)}：
     * 它赋值给 {@code ep} 后**再没被读过**，恒为 null，纯死代码；代价是每次下载都白跑一遍
     * {@code episodesWithScenes()}（内部按集逐次查场，N+1），紧接着 {@code filmUriOf} 又跑第二遍。
     */
    private Map<String, Object> episodeOf(String projectId, String episodeId) {
        for (Map<String, Object> ep : dramaService.episodesWithScenes(projectId)) {
            if (episodeId.equals(ep.get("id"))) {
                return ep;
            }
        }
        return null;
    }

    /** 单个媒体资产下载。 */
    @GetMapping("/{id}/assets/{aid}/download")
    public ResponseEntity<Resource> assetDownload(@PathVariable String id, @PathVariable String aid) {
        CurrentUser.require();
        dramaService.requireOwned(id);
        MediaAsset asset = dramaService.assets(id, null).stream()
                .filter(a -> aid.equals(a.getId()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("资产不存在: " + aid));
        String name = fileName(asset.getUri());
        if (name == null) {
            name = asset.getAssetType().toLowerCase() + "-" + aid;
        }
        return download(asset.getUri(), name);
    }

    /**
     * 整剧 ZIP 导出。
     *
     * <p>入口和文件都放在 {@code /api} 下且**不带重复前缀**——前端只要按
     * "以 /api/ 开头就清空 baseURL"处理一次，五个下载调用点全部覆盖（复盘 §3.1 的修法）。
     */
    @GetMapping("/{id}/export/package")
    public ResponseEntity<Resource> packageZip(@PathVariable String id) {
        CurrentUser.require();
        var project = dramaService.requireOwned(id);
        List<MediaAsset> assets = dramaService.assets(id, null);

        Path tmp = null;
        try {
            Path dir = Paths.get(System.getProperty("java.io.tmpdir"), "drama-export");
            Files.createDirectories(dir);
            tmp = Files.createTempFile(dir, "drama-", ".zip");

            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(tmp), StandardCharsets.UTF_8)) {
                // 清单先写进去：没有清单的 zip 打开来全是一堆 uuid 文件名，等于没导出
                zos.putNextEntry(new ZipEntry("manifest.txt"));
                StringBuilder sb = new StringBuilder();
                sb.append("项目: ").append(project.getTitle()).append('\n');
                sb.append("状态: ").append(project.getStatus()).append('\n');
                sb.append("集数: ").append(project.getEpisodeCount()).append('\n');
                sb.append("资产数: ").append(assets.size()).append('\n');
                sb.append("---\n");
                for (MediaAsset a : assets) {
                    sb.append(a.getAssetType()).append('\t')
                            .append(a.getEpisodeNo()).append('-').append(a.getSceneNo()).append('\t')
                            .append(a.getProviderId()).append('\t')
                            .append(a.getSizeBytes()).append("B\t")
                            .append(fileName(a.getUri())).append('\n');
                }
                zos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();

                String script = project.getScriptJson();
                if (script != null) {
                    zos.putNextEntry(new ZipEntry("script.json"));
                    zos.write(script.getBytes(StandardCharsets.UTF_8));
                    zos.closeEntry();
                }

                int added = 0;
                for (MediaAsset a : assets) {
                    Path file = toPath(a.getUri());
                    if (file == null || !Files.isRegularFile(file)) {
                        continue;
                    }
                    String name = a.getAssetType() + "/" + fileName(a.getUri());
                    zos.putNextEntry(new ZipEntry(name));
                    Files.copy(file, zos);
                    zos.closeEntry();
                    added++;
                }
                log.info("[export] 项目 {} 打包完成：{} 条资产记录 / {} 个文件入包", id, assets.size(), added);
            }

            Resource resource = new FileSystemResource(tmp);
            String zipName = "drama-" + safeName(project.getTitle()) + ".zip";
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            ContentDisposition.attachment()
                                    .filename(zipName, StandardCharsets.UTF_8)
                                    .build().toString())
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(resource);
        } catch (IOException e) {
            throw new IllegalStateException("打包失败: " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------ 内部

    private ResponseEntity<Resource> download(String uri, String filename) {
        Path file = toPath(uri);
        if (file == null || !Files.isRegularFile(file)) {
            throw new IllegalArgumentException(
                    "文件不存在或已被清理: " + uri + "（若曾重跑该阶段，旧产物已被新产物取代并删除）");
        }
        Resource resource = new FileSystemResource(file);
        MediaType type = guessType(filename);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(filename, StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(type)
                .body(resource);
    }

    private Path toPath(String uri) {
        if (uri == null || uri.isBlank()) {
            return null;
        }
        Path direct = parse(uri);
        if (direct != null && Files.isRegularFile(direct)) {
            return direct;
        }
        Path relocated = relocate(uri);
        if (relocated != null) {
            log.warn("[export] 产物 URI 的绝对路径已失效，按相对片段重新定位成功：{} → {}", uri, relocated);
            return relocated;
        }
        // 原样返回：交给 download() 统一报"文件不存在"，文案里带着原始 uri 便于排查
        return direct;
    }

    private Path parse(String uri) {
        try {
            return uri.startsWith("file:") ? Paths.get(URI.create(uri)) : Paths.get(uri);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 产物 URI 的**路径自愈**。
     *
     * <p>落库的 uri 是**绝对**路径（{@code file:///D:/…/drama-server/./data-demo/…}），
     * 在产物生成那一刻由 {@code Path.toAbsolutePath()} 定格。项目目录一旦被移动——
     * 换机器、改盘符、把仓库从 {@code code/} 挪进 {@code code/ai-drama/}——这些历史 uri
     * 会**全部指空**：接口不报错、列表照常显示，只有点下载才 400「文件不存在」，
     * 看着像下载功能坏了，其实是路径过期。本机实测 302 条资产里有 167 条是这种情况。
     *
     * <p>所以下载时留一条退路：把 uri 里 {@code data-demo/…}、{@code work/…} 之后的部分
     * 当作**相对**片段，拼到当前工作目录重试。产物目录本就是相对 {@code drama-server/}
     * 定位的，这一段在迁移前后不变，是真正稳定的部分。
     *
     * <p>只认 {@link #STORAGE_ROOTS} 里那几个固定根名，绝不拿用户输入去拼任意路径——
     * 避免把「路径自愈」做成「路径穿越」。
     */
    private Path relocate(String uri) {
        String normalized = uri.replace('\\', '/');
        for (String root : STORAGE_ROOTS) {
            int i = normalized.lastIndexOf("/" + root + "/");
            if (i < 0) {
                continue;
            }
            try {
                Path candidate = Paths.get(normalized.substring(i + 1));
                if (Files.isRegularFile(candidate)) {
                    return candidate.toAbsolutePath().normalize();
                }
            } catch (RuntimeException ignored) {
                // 片段含非法字符（如 Windows 保留名），继续试下一个根
            }
        }
        return null;
    }

    private String fileName(String uri) {
        if (uri == null) {
            return null;
        }
        int i = uri.lastIndexOf('/');
        return i < 0 ? uri : uri.substring(i + 1);
    }

    private String safeName(String title) {
        return title == null ? "export" : title.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    private MediaType guessType(String filename) {
        String f = filename == null ? "" : filename.toLowerCase();
        if (f.endsWith(".mp4")) {
            return MediaType.parseMediaType("video/mp4");
        }
        if (f.endsWith(".mp3")) {
            return MediaType.parseMediaType("audio/mpeg");
        }
        if (f.endsWith(".png")) {
            return MediaType.IMAGE_PNG;
        }
        if (f.endsWith(".jpg") || f.endsWith(".jpeg")) {
            return MediaType.IMAGE_JPEG;
        }
        if (f.endsWith(".srt")) {
            return MediaType.parseMediaType("application/x-subrip");
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }
}
