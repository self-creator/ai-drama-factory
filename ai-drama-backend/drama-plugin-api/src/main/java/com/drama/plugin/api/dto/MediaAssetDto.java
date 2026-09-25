package com.drama.plugin.api.dto;

/**
 * 一次媒体产出。
 *
 * @param assetType  IMAGE / VIDEO / AUDIO_VOICE / AUDIO_BGM / AUDIO_SFX / SUBTITLE / FILM
 * @param uri        形如 {@code file:///abs/path/x.mp4} —— 插件只回 URI，物理落地由宿主统一管理
 * @param mimeType   如 video/mp4、audio/mpeg、application/x-subrip
 * @param sizeBytes  真实字节数。**真实产物优先看体积**（真视频 ~2.9MB、真配音 ~40KB，
 *                   mock 占位是 180B 假 mp4 / 111B 假 mp3）——这是"接口全绿但产物是假的"最快的照妖镜
 * @param durationMs 实测时长（毫秒）。配音/成片必须落库实测值，不允许用字数估算顶替（复盘 §1.3）
 * @param metaJson   附加信息（情绪、镜头号、采样率等）
 */
public record MediaAssetDto(
        String assetType,
        String uri,
        String mimeType,
        long sizeBytes,
        Long durationMs,
        String metaJson
) {
    public MediaAssetDto(String assetType, String uri, String mimeType, long sizeBytes) {
        this(assetType, uri, mimeType, sizeBytes, null, null);
    }
}
