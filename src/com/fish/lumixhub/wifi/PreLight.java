package com.fish.lumixhub.wifi;

/**
 * 半按预亮 · 判据状态机。
 *
 * <p>★ 纯 Java，无 android 依赖：{@code tests/PreLightTest} 直接 javac + java 就能跑，
 * 判据改动不需要上平板。真正碰蓝牙、发 HTTPS 的是 {@code com.fish.lumixhub.PreLightRunner}。</p>
 *
 * <p>数据来源是相机新协议 {@code POST /remote/get-state} 的 Data 层。S9 的响应里本来就带
 * {@code camera_operating} / {@code cammode} / {@code sd_access}（原厂反编译 bean 里 34 个字段），
 * 之前 {@link LumixLabClient} 只解析了 cammode、其余全丢 —— 缺的是解析，不是协议。</p>
 *
 * <p>点亮必须三个条件同时成立（2026-12-07 真机实测，试验工程 lumix-flash-bridge-test 的结论）：
 * <ul>
 *   <li>只按机身相册键也会把 camera_operating 拉高 9.86 秒 —— 单看 op 必然误亮；</li>
 *   <li>进相册时 cammode 会从 rec 变 play，所以 {@code cm=rec} 能挡掉相册键；</li>
 *   <li>已经拍下去时 sd_access 会变 on，这时候再点亮没有意义。</li>
 * </ul>
 *
 * <p>熄灭四条：op 回落、cammode 不是 rec、sd_access 变 on、到 {@link #MAX_HOLD_MS} 上限。
 * 后三条熄灭之后，本「按下段」内不再点亮（blocked），直到 op 回落才解锁 ——
 * 否则 op 卡在 true 时灯会每 6 秒闪一次。</p>
 *
 * <p>为什么还要一道「上升沿」门（armed）：{@code camera_operating} 是电平不是事件，
 * 一次半按会被 100ms 轮询采到很多帧。只有真的看到 false→true 那一次才算「按下了」；
 * 同一段里如果因为灯没连上而没能点亮，段内还允许补亮（灯晚连上 200ms 也还来得及），
 * 但段内被熄灭过就不再亮。</p>
 */
public final class PreLight {

    /** 没有动作。 */
    public static final int NONE = 0;
    /** 点亮。 */
    public static final int ON = 1;
    /** 熄灭。 */
    public static final int OFF = 2;

    /**
     * 最长保持 6000ms。取值依据（全部来自 2026-12-07 那轮 WiFi 日志）：
     * <ul>
     *   <li>每次完整按下（半按+全按+松手），op 只维持 2.10 / 2.37 / 2.50 秒；</li>
     *   <li>三次 1 秒半按会被相机合并成 6.11 秒一段；</li>
     *   <li>单次真实半按不超过 3 秒。</li>
     * </ul>
     * 取 6 秒：盖住 1–3 秒的半按并留约一倍余量，同时保证 op 卡住时灯最多亮 6 秒。
     */
    public static final int MAX_HOLD_MS = 6000;

    /**
     * 灯的实际动作。Runner 用现成的 {@code lamp.Lamp} 实现（复用蓝色牙龈通道，不新写灯控），
     * 测试用假灯。
     */
    public interface Light {
        /** 灯连上了没有（Lamp.ready()）。 */
        boolean connected();
        /** 手动常亮/补光是不是已经开着 —— 开着就不能抢，抢了熄灯时会把用户的常亮关掉。 */
        boolean busy();
        /** 点亮；真的点亮了才返回 true。 */
        boolean lightOn();
        /** 熄灭。 */
        void lightOff();
    }

    /** 一次判据结论。act=NONE 表示「想亮但被拒绝」，只用于落盘判读。 */
    public static final class Event {
        public final int act;
        public final String reason;
        public final long heldMs;
        public final String op;
        public final String cm;
        public final String sd;

        Event(int act, String reason, long heldMs, String op, String cm, String sd) {
            this.act = act;
            this.reason = reason;
            this.heldMs = heldMs;
            this.op = op;
            this.cm = cm;
            this.sd = sd;
        }

        public boolean dropped() { return act == NONE; }

        /** 一行事件文本。时间戳由 Runner 落盘时加（口径与 diag.log 一致）。 */
        public String line() {
            StringBuilder sb = new StringBuilder(96);
            sb.append(act == ON ? "ON  " : act == OFF ? "OFF " : "DROP");
            sb.append(" reason=").append(reason);
            sb.append(" held=").append(heldMs).append("ms");
            sb.append(" op=").append(op).append(" cm=").append(cm).append(" sd=").append(sd);
            return sb.toString();
        }
    }

    private final Light light;

    private boolean lit;
    private long litAt;
    /** 本按下段内已经熄过一次，等 op 回落才允许再亮。 */
    private boolean blocked;
    /** 见过一次 op 上升沿，本段允许点亮。 */
    private boolean armed;
    private boolean prevOp;

    /** 检测到半按后等多久再点灯（0 = 立刻）。用来滤掉极短的误触。 */
    private int delayMs;
    /** 一直按住时最多亮多久。默认 {@link #MAX_HOLD_MS}，可由设置项覆盖。 */
    private int holdMs = MAX_HOLD_MS;
    /** 已排定的点灯时刻（0 = 没排）。延迟期间 op 回落就作废。 */
    private long pendingAt;
    /** 快门后保持：任何一次熄灭都先等这么久再真正灭（0 = 立刻）。 */
    private int postOffMs;
    private long pendingOffAt;
    private String pendingReason;
    /**
     * 上升沿确认窗口（毫秒）。0 = 上升沿当轮就亮。
     *
     * <p>为什么要它：相册键与半按都让 {@code camera_operating} 拉高，而 {@code cammode} 从 rec 变 play
     * 要晚一点才到。100–200ms 一轮的轮询很可能先读到 op=true、下一轮才看到 cm=play ——
     * 那一轮就会误判「在拍摄态」。要求 op 保持 {@link #confirmMs} 毫秒以上、且期间 shooting 一直成立，
     * 相册键那种 cm 马上翻走的情况就被挡掉了。默认 0（单测用），Runner 会设成 120。</p>
     */
    private int confirmMs;
    /** 本次上升沿的时刻。 */
    private long armedAt;
    /** 两次闪烁的最小间隔（毫秒）：距上一次真正点亮不足这么久就忽略这次，不点亮。 */
    private int minGapMs;
    /** 上一次真正点亮的时刻（0 = 还没亮过）。 */
    private long lastOnAt;

    private String lastOp = "-";
    private String lastCm = "-";
    private String lastSd = "-";

    private int onCount;
    private int offCount;
    private int dropCount;

    public PreLight(Light light) {
        this.light = light;
    }

    public boolean lit() { return lit; }

    public long litAt() { return litAt; }

    public int onCount() { return onCount; }

    public int offCount() { return offCount; }

    public int dropCount() { return dropCount; }

    /** 延迟亮灯毫秒数，钳到 0..3000。 */
    public void setDelayMs(int v) { delayMs = Math.max(0, Math.min(3000, v)); }

    /** 自动灭灯毫秒数（按住不放的上限），钳到 1000..10000。 */
    public void setHoldMs(int v) { holdMs = Math.max(1000, Math.min(10000, v)); }

    public int delayMs() { return delayMs; }

    /** 快门后保持毫秒数，钳到 0..500。 */
    public void setPostOffMs(int v) { postOffMs = Math.max(0, Math.min(500, v)); }

    public int postOffMs() { return postOffMs; }

    /** 上升沿确认窗口，钳到 0..1000。 */
    public void setConfirmMs(int v) { confirmMs = Math.max(0, Math.min(1000, v)); }

    /** 闪烁间隔毫秒数，钳到 0..2000（0 = 不限制）。 */
    public void setMinGapMs(int v) { minGapMs = Math.max(0, Math.min(2000, v)); }

    public int minGapMs() { return minGapMs; }

    public int confirmMs() { return confirmMs; }

    public int holdMs() { return holdMs; }

    public String stat() {
        return (lit ? "亮" : "灭") + " on=" + onCount + " off=" + offCount + " drop=" + dropCount;
    }

    /**
     * 每轮 get-state 调一次。参数是热字段的原始值（取不到时传空或 "-"）。
     * 只在真正点亮 / 熄灭 / 被拒时返回事件，其余轮次返回 null（不产生日志行）。
     */
    public Event onState(String op, String cm, String sd, long nowMs) {
        return onState(op, cm, sd, "rec".equalsIgnoreCase(norm(cm)), nowMs);
    }

    /**
     * 带「是否处于拍摄态」的版本。
     *
     * <p>为什么不直接判 cm=="rec"：S9 在「远程控制残留」状态下会一直回假 play
     * （{@code LumixCam.java:1119/1128/1253} 都有实测记录），此时机身其实能拍，
     * 硬卡 cm=rec 会让整个功能永远不触发。Runner 在确认「recmode 被接受、
     * 但回读仍是 play」之后会把它判成拍摄态（宽松判据），并写进日志。</p>
     *
     * @param shooting true = 允许按第一/第三判据点亮（严格模式传 cm=rec，宽松模式传 true）
     */
    public Event onState(String op, String cm, String sd, boolean shooting, long nowMs) {
        String o = norm(op);
        String c = norm(cm);
        String s = norm(sd);
        lastOp = o;
        lastCm = c;
        lastSd = s;

        boolean opOn = "true".equalsIgnoreCase(o);
        boolean rec = shooting;
        boolean sdOn = "on".equalsIgnoreCase(s);

        // 快门后保持到点：真正熄灭（原因沿用当初触发熄灭的那一个，held 含保持时间）
        if (pendingOffAt != 0 && nowMs >= pendingOffAt) {
            String r = pendingReason;
            pendingOffAt = 0;
            pendingReason = null;
            return off(r == null || r.length() == 0 ? "post_hold" : r, nowMs);
        }

        if (!opOn) {
            // 相机闲下来了：解除本段的封锁，并确保灯是灭的
            armed = false;
            blocked = false;
            prevOp = false;
            pendingAt = 0;      // 延迟期内松手：这次就不亮了
            if (!lit) return null;
            if (pendingOffAt != 0) return null;   // 已在保持期里
            return requestOff("op=false", nowMs);
        }

        boolean rising = !prevOp;
        prevOp = true;
        if (rising) {
            armed = true;
            armedAt = nowMs;
            // 保持期内又出现新按下：算同一次点亮继续，不叠加、不重发脉冲
            if (pendingOffAt != 0) { pendingOffAt = 0; pendingReason = null; }
        }

        if (lit) {
            // ★ 挂起熄灭（postOffMs>0）时 requestOff 返回 null，但「本段不再点亮」的决定
            // 必须在申请熄灭的这一刻就落地 —— 否则到点熄灭后 op 仍为 true，
            // 下一轮又会重新点亮，变成每 holdMs 闪一次。所以 blocked 提前置位，
            // 与 flash9 那个「立即熄灭」的语义保持一致。
            if (!rec) {
                blocked = true;
                return requestOff("cammode=" + c, nowMs);
            }
            if (sdOn) {
                blocked = true;
                return requestOff("sd=on", nowMs);
            }
            if (nowMs - litAt >= holdMs) {
                blocked = true;
                return requestOff("max_hold=" + holdMs + "ms", nowMs);
            }
            return null;
        }

        if (blocked || !armed) { pendingAt = 0; return null; }
        if (!rec) { pendingAt = 0; return null; }   // 相册 / 回放里不点亮
        if (sdOn) { pendingAt = 0; return null; }   // 正在写卡：这张已经按下去了
        // 上升沿确认：op 必须已经稳定 confirmMs，期间 shooting 一直成立才放行。
        if (confirmMs > 0 && nowMs - armedAt < confirmMs) { pendingAt = 0; return null; }

        // 延迟亮灯：第一次满足条件时只排一个时刻，真正到点才点灯。
        // 期间 op 回落 / 判据失效都会把 pendingAt 清掉（见上面几处）。
        if (delayMs > 0) {
            if (pendingAt == 0) { pendingAt = nowMs + delayMs; return null; }
            if (nowMs < pendingAt) return null;
            pendingAt = 0;
        }
        return on(nowMs);
    }

    /**
     * 外部收摊：关开关、相机断开、轮询线程退出时调。
     * 亮着就熄灭并返回那次 OFF 事件（要落盘），否则返回 null。
     */
    public Event reset(String reason, long nowMs) {
        armed = false;
        blocked = false;
        prevOp = false;
        pendingAt = 0;
        pendingOffAt = 0;      // 收摊时挂起的保持也作废，别让旧时刻拖到下一段
        pendingReason = null;
        return lit ? off(reason, nowMs) : null;
    }

    private Event on(long now) {
        // 闪烁间隔：距上一次真正点亮不足 minGapMs 的重复触发一律忽略（防连闪 / 防误触）。
        // 只拦「点亮」，不影响熄灭，也不改 armed / blocked —— 间隔够了以后同一段里还能补亮。
        if (minGapMs > 0 && lastOnAt != 0 && now - lastOnAt < minGapMs) {
            dropCount++;
            return new Event(NONE, "gap<" + minGapMs + "ms", 0, lastOp, lastCm, lastSd);
        }
        if (!light.connected()) {
            dropCount++;
            return new Event(NONE, "lamp_not_connected", 0, lastOp, lastCm, lastSd);
        }
        if (light.busy()) {
            dropCount++;
            return new Event(NONE, "lamp_busy", 0, lastOp, lastCm, lastSd);
        }
        if (!light.lightOn()) {
            dropCount++;
            return new Event(NONE, "light_rejected", 0, lastOp, lastCm, lastSd);
        }
        lit = true;
        litAt = now;
        lastOnAt = now;
        onCount++;
        return new Event(ON, "op-up", 0, lastOp, lastCm, lastSd);
    }

    /**
     * 申请熄灭：postOffMs>0 时先挂起，到点才真正 off。
     * 已在挂起中不重复挂起（同一次保持只算一次）。
     */
    private Event requestOff(String reason, long now) {
        if (postOffMs <= 0) return off(reason, now);
        if (pendingOffAt == 0) {
            pendingOffAt = now + postOffMs;
            pendingReason = reason;
        }
        return null;
    }

    private Event off(String reason, long now) {
        long held = now - litAt;
        lit = false;
        pendingOffAt = 0;
        pendingReason = null;
        light.lightOff();
        offCount++;
        return new Event(OFF, reason, held, lastOp, lastCm, lastSd);
    }

    /**
     * 把灯珠时序参数钳到给定区间；小于下限（含负数）一律落到下限。
     * 触发信号是轮询读出来的，灯只能在读到之后动作 —— 负的「提前量」物理上做不到，
     * 所以这套参数的界面与校验都不提供负数。
     */
    public static int clampNonNegative(int v, int min, int max) {
        if (v < min) return min;
        return v > max ? max : v;
    }

    private static String norm(String v) {
        return v == null || v.length() == 0 ? "-" : v;
    }
}
