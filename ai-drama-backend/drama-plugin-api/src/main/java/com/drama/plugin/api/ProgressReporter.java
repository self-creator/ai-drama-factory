package com.drama.plugin.api;

/**
 * 进度上报入口。插件通过它把"排队中/正在生成"这类长耗时中间态暴露给用户。
 *
 * <p>存在的原因很具体（复盘 §3.4）：硅基流动的视频模型高峰期排队可 >34 分钟，
 * 而轮询代码从不打日志 ⇒ 日志安静十几分钟，用户以为卡死了。
 *
 * <p>宿主把上报落成专用 {@code PROGRESS} 级别日志，**不污染**前端对"完成"的判定。
 */
public interface ProgressReporter {

    /**
     * 上报一条进度。
     *
     * @param stage    当前工序
     * @param message  人话描述，如"排队中（队列位置 3）"
     * @param queuePos 队列位置，无则 -1
     * @param waitedMs 已等待毫秒，无则 -1
     */
    void report(StageKey stage, String message, int queuePos, long waitedMs);

    /** 便捷方法：只报一条消息。 */
    default void report(StageKey stage, String message) {
        report(stage, message, -1, -1L);
    }

    /** 不做任何事的上报器：插件单测/离线跑时用。 */
    ProgressReporter NOOP = (stage, message, queuePos, waitedMs) -> {
    };
}
