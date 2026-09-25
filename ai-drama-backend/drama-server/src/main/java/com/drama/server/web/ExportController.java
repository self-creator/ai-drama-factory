package com.drama.server.web;

import com.drama.server.model.entity.DramaEpisode;
import com.drama.server.model.entity.MediaAsset;
import com.drama.server.security.CurrentUser;
import com.drama.server.service.DramaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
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

    private final DramaService dramaService;

    public ExportController(DramaService dramaService) {
        this.dramaService = dramaService;
    }

    /** 下载单集成片（mp4）。 */
    @GetMapping("/{id}/export/film/{eid}")
    public ResponseEntity<Resource> film(@PathVariable String id, @PathVariable String eid) {
        CurrentUser.require();
        DramaEpisode ep = dramaService.episodesWithScenes(id).stream()
                .filter(e -> eid.equals(e.get("id")))
                .findFirst()
                .map(e -> (DramaEpisode) null) // 仅为类型清晰；实际走下面的直接查询
                .orElse(null);

        String uri = filmUriOf(id, eid);
        if (uri == null) {
            // 明确 404 + 可操作说明，而不是空文件
            throw new IllegalArgumentException(
                    "该集尚未产出成片（filmUri 为空）。请先跑完 COMPOSE 阶段，或从 COMPOSE 阶段重试");
        }
        return download(uri, "episode-" + eid + ".mp4");
    }

    private String filmUriOf(String projectId, String episodeId) {
        for (var ep : dramaService.episodesWithScenes(projectId)) {
            if (episodeId.equals(ep.get("id"))) {
                Object film = ep.get("filmUri");
                return film == null ? null : String.valueOf(film);
            }
        }
        return null;
    }

    /** 单个媒体资产下载。 */
    @GetMapping("/{id}/assets/{aid}/download")
    public ResponseEntity<Resource> assetDownload(@PathVariable String id, @PathVariable String aid) {
        CurrentUser.require();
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
        var project = dramaService.require(id);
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
                            "attachment; filename=\"" + zipName + "\"")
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
                        "attachment; filename=\"" + filename + "\"")
                .contentType(type)
                .body(resource);
    }

    private Path toPath(String uri) {
        if (uri == null || uri.isBlank()) {
            return null;
        }
        try {
            if (uri.startsWith("file:")) {
                return Paths.get(URI.create(uri));
            }
            return Paths.get(uri);
        } catch (RuntimeException e) {
            return null;
        }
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
