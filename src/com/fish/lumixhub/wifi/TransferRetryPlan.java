package com.fish.lumixhub.wifi;

/**
 * 官方 AUTO_TRANSFER_OBJ 通知后的**有界退避重试**计划。
 *
 * 真机证据：OBJ=01 到达时 /media/transfer/count 仍是 0。照片要过一会儿才进待传队列，
 * 所以只查一次 100ms 必然空手而归，然后 autoTick 就永久等下一次快门。
 *
 * 这里只给"时间"，不碰任何状态：由 WifiPage 在收到 OBJ 事件后按本序列补查，
 * 序列跑完（约 10 秒）就彻底停下，不常驻轮询。
 *
 * 序列（retryIndex 从 0 开始，300ms 起步、1.5 倍退避、单次封顶 2000ms）：
 *   300, 450, 675, 1013, 1519, 2000, 2000, 2000  → 合计 9957ms
 *
 * 刻意不引用 Android 类型，方便在 PC 上用纯 Java 跑断言。
 */
public final class TransferRetryPlan {

    /** 单次事件最多补查的次数（含最后一次封顶等待）。 */
    public static final int MAX_RETRIES = 8;

    /** 首次等待。 */
    private static final double BASE_MS = 300.0;
    /** 退避倍率。 */
    private static final double FACTOR = 1.5;
    /** 单次等待上限。 */
    private static final long CAP_MS = 2000L;

    private TransferRetryPlan() { }

    /**
     * 第 retryIndex 次补查前应等待的毫秒数。
     *
     * @param retryIndex 从 0 开始的补查序号
     * @return 300 / 450 / 675 / 1013 / 1519 / 2000 …；越界参数一律返回 {@link #CAP_MS}
     */
    public static long delayForRetry(int retryIndex) {
        if (retryIndex < 0 || retryIndex >= MAX_RETRIES) return CAP_MS;
        double raw = BASE_MS * Math.pow(FACTOR, retryIndex);
        long ms = Math.round(raw);
        return ms > CAP_MS ? CAP_MS : ms;
    }

    /** 整个序列的累计等待毫秒数，日志/测试用。 */
    public static long totalWaitMs() {
        long sum = 0;
        for (int i = 0; i < MAX_RETRIES; i++) sum += delayForRetry(i);
        return sum;
    }
}
