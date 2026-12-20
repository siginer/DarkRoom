package com.fish.lumixhub.wifi;

/**
 * 连拍 / 包围曝光的事件防抖闸门（纯 Java，无 Android 依赖，单测见 AutoBurstGateTest）。
 *
 * <p>相机在包围曝光（AEB）或连拍时会在很短时间内连续落多张照片。若收到第一个
 * AUTO_TRANSFER_OBJ 就立刻切回放取图，会把相机从拍摄序列里拽出来，后面的帧就卡住
 * 拍不出来。但普通单张拍照不能跟着等很久 —— 所以做成两段：
 * <ul>
 *   <li>第一张到达后只等 {@link #FIRST_QUIET_MS}（1.5s）：确认有没有后续帧；</li>
 *   <li>若在这段时间内又收到新事件 → 判定为连拍/包围曝光，改用 {@link #QUIET_MS}
 *       （6s）静默窗口，直到整组拍完；最长等 {@link #MAX_WAIT_MS}（18s）封顶；</li>
 *   <li>没有后续帧 → 1.5s 后就是单张，立刻去检查传输。</li>
 * </ul>
 */
public final class AutoBurstGate {

    /** 第一张到达后的观察窗口：够短，单张不拖沓；连拍第二张一般几百毫秒内就到。 */
    public static final long FIRST_QUIET_MS = 1500L;
    /** 判定为连拍/包围曝光后，最后一张落完之后再等的静默窗口。 */
    public static final long QUIET_MS = 6000L;
    /** 从第一个事件起最多等多久，超时后即便还有新事件也必须开始传。 */
    public static final long MAX_WAIT_MS = 18000L;

    private final long firstQuietMs;
    private final long quietMs;
    private final long maxWaitMs;
    private boolean pending;
    private boolean burst;
    private long firstAt;
    private long lastAt;

    public AutoBurstGate() {
        this(FIRST_QUIET_MS, QUIET_MS, MAX_WAIT_MS);
    }

    /** 兼容旧测试/调用：第一段与静默窗口都按 quietMs 算。 */
    public AutoBurstGate(long quietMs, long maxWaitMs) {
        this(quietMs, quietMs, maxWaitMs);
    }

    public AutoBurstGate(long firstQuietMs, long quietMs, long maxWaitMs) {
        this.firstQuietMs = Math.max(0L, firstQuietMs);
        this.quietMs = Math.max(this.firstQuietMs, quietMs);
        this.maxWaitMs = Math.max(this.quietMs, maxWaitMs);
    }

    /** 收到一次新照片事件：返回距离下一次检查还应等待多少毫秒。 */
    public synchronized long onEvent(long now) {
        if (!pending) {
            pending = true;
            burst = false;
            firstAt = now;
        } else {
            // 闸门还没放行就又来一张 → 不是单张，按连拍/包围曝光整组处理
            burst = true;
        }
        lastAt = now;
        return dueIn(now);
    }

    /** 当前挂起的事件是不是连拍/包围曝光组。 */
    public synchronized boolean isBurst() { return pending && burst; }

    /** 还有多久到点；没有挂起事件返回 -1。 */
    public synchronized long dueIn(long now) {
        if (!pending) return -1L;
        long quiet = burst ? quietMs : firstQuietMs;
        long due = Math.min(lastAt + quiet, firstAt + maxWaitMs);
        return Math.max(0L, due - now);
    }

    public synchronized boolean pending() { return pending; }

    public synchronized void clear() {
        pending = false;
        burst = false;
    }
}
