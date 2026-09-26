package com.drama.plugin.api;

/**
 * 连通性自检的结论。
 *
 * <p>刻意区分 {@code ok} 与 {@code message}：前者是"能不能用"的布尔判断，
 * 后者要写清**依据**。只回一句"连通正常"的自检等于没做——
 * 用户下一步要据此决定"要不要把产线切到这条路上"，他需要知道探测的是什么、
 * 命中了什么、没命中的是什么。
 *
 * @param ok      是否可用
 * @param message 人类可读的结论（中文，界面直接展示）
 * @param detail  佐证细节，可为 null（如实际命中的模型 id、ffmpeg 版本号）
 */
public record ProbeResult(boolean ok, String message, String detail) {

    public static ProbeResult ok(String message) {
        return new ProbeResult(true, message, null);
    }

    public static ProbeResult ok(String message, String detail) {
        return new ProbeResult(true, message, detail);
    }

    public static ProbeResult fail(String message) {
        return new ProbeResult(false, message, null);
    }

    public static ProbeResult fail(String message, String detail) {
        return new ProbeResult(false, message, detail);
    }
}
