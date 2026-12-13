package com.fish.lumixhub;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import com.fish.lumixhub.lamp.Lamp;
import com.fish.lumixhub.wifi.LumixCam;
import com.fish.lumixhub.wifi.PreLight;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 半按预亮 · 常驻轮询（实验功能，默认关闭，开关在灯光页）。
 *
 * <p>这一路只做三件事：按 {@link #INTERVAL_MS} 轮 {@code POST /remote/get-state}、
 * 把 {@code camera_operating / cammode / sd_access} 喂给 {@link PreLight} 判据、
 * 按判据点亮/熄灭现成的蓝牙灯。</p>
 *
 * <p>★ 0.5.49-flash2 起：**每一轮都留证**。上一版只在点亮/熄灭/被拒时落盘，
 * 结果真机上一分多钟一行都没有，无法判断「到底有没有在轮询」还是「被静默挡掉了」。
 * 现在按 {@link #POLL_LOG_MS} 节流写 {@code POLL} 行（前 {@link #POLL_LOG_FIRST} 轮全写），
 * 判据三个原值有任何变化立刻写 {@code CHG} 行并附带 Data 原文，
 * 拿不到相机会话/令牌/被前后台或传输挡住也各写一行 {@code SKIP}。</p>
 *
 * <p>★ 关于 S9 的「假 play」：{@code LumixCam.java:1119/1128/1253} 早就记过 ——
 * 相机在「远程控制残留」状态下 get-state 一直回 {@code cammode=play}，但机身其实能拍。
 * 上一版硬卡 {@code cammode=rec}，于是永远不触发。现在开局先发一次 {@code recmode} 自纠：
 * 回读变 rec 就照旧用严格判据；recmode 被接受却仍报 play 就判定假 play，
 * 改用「op↑ + sd_access=off」的宽松判据并写进日志（代价：相册键也会触发，已记入交付说明）。</p>
 *
 * <p>★ 为什么不复用 {@code LumixLabClient.postJson}：那里每轮 {@code c.disconnect()}，
 * 等于每轮重握手（实测 p50 约 149ms）。这里自己维护一条 {@link SSLSocket}，
 * HTTP/1.1 keep-alive，读完不 disconnect，断了才重连。
 * 复用/新建的累计次数写在 <code>POLL</code> 行和停止汇总行里；点亮/熄灭行只带本轮是 reuse 还是 new。</p>
 *
 * <p>★ 不动推流链路：不碰 {@code LivePage.startLabDtls()} / {@code startClassicUdp()}、
 * 不碰 {@code DtlsLiveClient}、不碰 LumixLabClient 的任何既有方法。</p>
 */
public final class PreLightRunner {

    private static final String TAG = "prelight";
    /** 与 Lamp 同一个 prefs 文件（灯光页的东西都落在这里）。 */
    private static final String PREF = "lumix_hub_lamp";
    private static final String K_ON = "pre_light_on";
    private static final String K_DELAY = "pre_light_delay_ms";
    private static final String K_HOLD = "pre_light_hold_ms";
    private static final String K_SOURCE = "pre_light_source";
    /** 严格判据开关：true = 只有 cammode=rec 才允许点亮（相册 / 回放彻底屏蔽）。默认 false。 */
    private static final String K_STRICT = "pre_light_strict";
    /** 闪烁间隔：两次闪烁间隔小于这个毫秒数的重复闪烁忽略。 */
    private static final String K_MIN_GAP = "pre_light_min_gap_ms";

    /**
     * 上升沿确认窗口：flash7 起为 0（相册键过滤已移除）。
     * 注意 PreLight 里这个窗口是「检测到上升沿之后还要等多久」，任何 >0 的取值
     * 都会让点亮多等一个轮询周期（~100ms），所以这里必须是 0。
     */
    public static final int CONFIRM_MS = 0;
    /** 灯珠（白光通道）单次 E2 脉冲上限：Lumix Flash 里也钳在 2000ms。 */
    public static final int FLASH_PULSE_MAX_MS = 2000;
    /** 灯珠脉宽（每发一次 E2 亮多久）与亮度上限：20W 主灯连续点亮发热大，只用到 30%。 */
    public static final int FLASH_PULSE_MIN_MS = 100, FLASH_PULSE_STEP_MS = 100;
    /** 续发时上一发结束到下一发之间留的空档（要大于灯的 p+120ms busy 窗口）。 */
    private static final int FLASH_REFIRE_GAP_MS = 150;
    /** 灯珠亮度：默认/软上限 30%，协议上限 100%（E2 的 bright 字段 1–100）。 */
    public static final int FLASH_PCT_MIN = 15, FLASH_PCT_MAX = 100, FLASH_PCT_STEP = 5;
    public static final int FLASH_PCT_SOFT = 30;
    private static final String K_FLASH_PULSE = "pre_light_flash_pulse_ms";
    private static final String K_FLASH_PCT = "pre_light_flash_pct";
    private static final String K_FLASH_ACK = "pre_light_flash_pct_ack";
    private static final String K_POST = "pre_light_post_off_ms";

    /** 快门后保持：0–500ms，默认 100（整按后延后熄灭）。 */
    public static final int POST_MIN_MS = 0, POST_MAX_MS = 500, POST_STEP_MS = 10, POST_DEF_MS = 100;
    private static final String K_FILL_PCT = "pre_light_fill_pct";

    /** 补光灯亮度：沿用 Lamp.fillBright() 的 15–100，默认 20。 */
    public static final int FILL_PCT_MIN = 15, FILL_PCT_MAX = 100, FILL_PCT_STEP = 5, FILL_PCT_DEF = 20;

    /** 延迟亮灯：0 = 立刻；上限 3000ms（再长半按就结束了，没有意义）。 */
    public static final int DELAY_MIN_MS = 0, DELAY_MAX_MS = 3000, DELAY_STEP_MS = 50;
    /** 闪烁间隔：0 = 不限制；默认 300ms —— 距上一次真正点亮不足这个间隔的重复闪烁一律忽略。 */
    public static final int GAP_MIN_MS = 0, GAP_MAX_MS = 2000, GAP_STEP_MS = 50, GAP_DEF_MS = 300;
    /** 自动灭灯：按住不放时的上限。默认 6000ms（实测半按 1–3 秒，6 秒留一倍余量）。 */
    public static final int HOLD_MIN_MS = 1000, HOLD_MAX_MS = 10000, HOLD_STEP_MS = 500;
    /** 光源：0 = 补光灯（唯一可用）。1 = 闪光灯灯珠，协议里没有可用指令，见交付说明/手册。 */
    public static final int SOURCE_FILL = 0, SOURCE_FLASH = 1;
    private static final String PATH = "/remote/get-state";

    /** 轮询间隔。要求就是约 100ms 一轮。 */
    public static final int INTERVAL_MS = 100;
    /** 相机回包慢过这个值就退让到 200ms 一轮 —— 别在推流/写卡时抢带宽。 */
    private static final int SLOW_RTT_MS = 500;
    private static final int CONNECT_TIMEOUT_MS = 1500;
    private static final int READ_TIMEOUT_MS = 1500;
    private static final int TRANSFER_PAUSE_MS = 150;
    private static final int IDLE_MS = 500;

    /** 每轮日志的最小间隔（100ms 一轮时等于每 10 轮写一行）。 */
    private static final int POLL_LOG_MS = 1000;
    /** 前几轮全部落盘，开局那一秒要看得到东西。 */
    private static final int POLL_LOG_FIRST = 3;
    /** 同一跳过原因的最小重写间隔。 */
    private static final int SKIP_LOG_MS = 3000;
    /** 同一失败原因的最小重写间隔。 */
    private static final int ERR_LOG_MS = 2000;

    /** 会话引导：recmode 下发间隔 / 回读等待 / 最多试几次。 */
    private static final int MODE_RETRY_MS = 8000;
    private static final int MODE_WAIT_MS = 1200;
    private static final int MODE_MAX_TRIES = 2;
    /** 固有延迟监测：保留最近几次「读到 op 上升沿 → 实际点亮」的样本，取中位数。 */
    private static final int LAT_N = 5;

    private static Context app;
    private static SharedPreferences sp;
    private static volatile String logPath;

    private static volatile boolean on;
    private static volatile boolean running;
    private static Thread th;

    private static final Object LOCK = new Object();
    private static PreLight logic;
    /** 世代号：每次 start() 自增。快速「关→开」时旧线程可能还没退出，靠它作废旧线程。 */
    private static volatile int gen;

    // ---- 统计（灯光页显示 + 日志判读） ----
    private static volatile int pollN, okN, errN, skipN, reuseN, openN, lastRtt, lastCode;
    private static volatile boolean lastReuse;
    private static volatile String stateText = "未开始";
    private static volatile String lastEvent = "";
    private static volatile String lastOp = "-", lastCm = "-", lastSd = "-";

    /** 本次会话的启动时刻（elapsedRealtime）：模式自纠要等灯光页的 prepareShot 先跑完再动手。 */
    private static volatile long startedAt;

    private static long lastDropAt;
    private static String lastDropReason = "";

    // 日志节流（同一时刻只有一条轮询线程）
    private static long lastPollLogAt, lastSkipLogAt, lastErrLogAt;
    private static String lastSkipWhy = "";
    private static final int[] latSamples = new int[LAT_N];
    private static int latCount, latIdx = 0;
    private static volatile int latMedian;
    private static volatile boolean latEstimated = true;
    /** 最近一次 op 上升沿被读到的时刻。 */
    private static volatile long edgeAt;
    /** 链路状态：0 正常，1 无相机会话，2 不是 Lab 会话，3 无令牌，4 后台，5 传输中。 */
    private static volatile int linkState;
    /** 会话引导状态（flash9 恢复）：上次下发时刻 / 等待回读到点 / 次数 / recmode 是否被接受。 */
    private static volatile long lastModeAt, modePendingAt;
    private static volatile int modeTries;
    private static volatile boolean modeSentOk;
    /** 灯珠源续亮的下一次脉冲时刻（0 = 不续）。 */
    private static volatile long nextPulseAt;
    private static int pulseN;

    private static volatile SSLContext ssl;
    private static SSLSocket sock;
    private static BufferedInputStream in;
    private static OutputStream out;

    private PreLightRunner() { }

    // ================= 灯：复用现成的蓝牙灯控，不新写通道 =================

    /**
     * 点亮用 {@code Lamp.fillOn(pct)}（{@code FE EF FE E1 00 04 01 <bright> 7C 15}，色温通道常亮），
     * 熄灭用 {@code Lamp.off()}（{@code FE EF FE E1 00 04 00 00 01 00}）。都是工程里早跑通的帧。
     */
    private static final PreLight.Light LIGHT = new PreLight.Light() {
        @Override public boolean connected() {
            Lamp l = Lamp.get();
            return l != null && l.ready();
        }

        @Override public boolean busy() {
            Lamp l = Lamp.get();
            return l != null && l.filling;
        }

        /**
         * 补光灯：E1 mode=1（色温通道常亮）。
         * 闪光灯灯珠：白光通道只认「武装 + E2 脉冲」，没有常亮指令 —— 所以点一次 E2，
         * 亮 {@link #pulseMs()} 毫秒，之后由轮询线程续发（见 loop 里的续亮块）。
         */
        @Override public boolean lightOn() {
            Lamp l = Lamp.get();
            if (l == null || !l.ready()) return false;
            if (source() == SOURCE_FLASH) return flashStart(l);
            l.fillOn(fillPct());
            return l.filling;
        }

        @Override public void lightOff() {
            Lamp l = Lamp.get();
            if (l != null && l.ready()) {
                // 灯珠：先停脉冲再熄灯，避免松手后灯还亮到脉宽结束
                if (source() == SOURCE_FLASH) l.flashStop();
                l.off();
            }
        }
    };

    // ================= 开关 =================

    public static void init(Context c) {
        if (c == null) return;
        app = c.getApplicationContext();
        if (sp == null) sp = app.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        if (logPath == null) initLogPath(app);
        if (sp != null) on = sp.getBoolean(K_ON, false);
    }

    public static boolean isOn() { return on; }

    public static boolean isRunning() { return running; }

    public static String logPath() { return logPath == null ? "" : logPath; }

    /** 「读到快门信号 → 实际点亮」的监测中位数（毫秒）；没有样本时给估算值。 */
    public static int latencyMs() {
        if (latCount == 0) return source() == SOURCE_FLASH ? 240 : 60;
        return latMedian;
    }

    /** true = 上面那个数还是估算值（本次会话还没有样本）。 */
    public static boolean latencyEstimated() { return latCount == 0; }

    private static void addLatency(int ms) {
        if (ms < 0 || ms > 5000) return;
        latSamples[latIdx] = ms;
        latIdx = (latIdx + 1) % LAT_N;
        if (latCount < LAT_N) latCount++;
        int[] tmp = new int[latCount];
        System.arraycopy(latSamples, 0, tmp, 0, latCount);
        java.util.Arrays.sort(tmp);
        latMedian = tmp[latCount / 2];
        latEstimated = false;
    }

    /** 补光灯亮度（与灯珠亮度分开存，互不覆盖）。 */
    public static int fillPct() {
        return PreLight.clampNonNegative(getInt(K_FILL_PCT, FILL_PCT_DEF), FILL_PCT_MIN, FILL_PCT_MAX);
    }

    public static void setFillPct(int v) {
        putInt(K_FILL_PCT, PreLight.clampNonNegative(v, FILL_PCT_MIN, FILL_PCT_MAX));
    }

    // ================= 实验功能的设置项 =================

    private static int getInt(String k, int def) {
        try { return sp == null ? def : sp.getInt(k, def); } catch (Throwable t) { return def; }
    }

    private static void putInt(String k, int v) {
        try { if (sp != null) sp.edit().putInt(k, v).apply(); } catch (Throwable ignored) { }
    }

    public static int postOffMs() {
        return PreLight.clampNonNegative(getInt(K_POST, POST_DEF_MS), POST_MIN_MS, POST_MAX_MS);
    }

    public static void setPostOffMs(int v) {
        putInt(K_POST, PreLight.clampNonNegative(v, POST_MIN_MS, POST_MAX_MS));
        synchronized (LOCK) {
            if (logic != null) logic.setPostOffMs(postOffMs());
        }
    }

    public static int delayMs() {
        int v = getInt(K_DELAY, 0);
        return v < DELAY_MIN_MS ? DELAY_MIN_MS : (v > DELAY_MAX_MS ? DELAY_MAX_MS : v);
    }

    public static void setDelayMs(int v) {
        int c = v < DELAY_MIN_MS ? DELAY_MIN_MS : (v > DELAY_MAX_MS ? DELAY_MAX_MS : v);
        putInt(K_DELAY, c);
        applyTiming();
    }

    public static int holdMs() {
        int v = getInt(K_HOLD, PreLight.MAX_HOLD_MS);
        return v < HOLD_MIN_MS ? HOLD_MIN_MS : (v > HOLD_MAX_MS ? HOLD_MAX_MS : v);
    }

    public static void setHoldMs(int v) {
        int c = v < HOLD_MIN_MS ? HOLD_MIN_MS : (v > HOLD_MAX_MS ? HOLD_MAX_MS : v);
        putInt(K_HOLD, c);
        applyTiming();
    }

    /** 光源。0=补光灯（E1 mode=1）；1=闪光灯灯珠（E2 脉冲续亮）。 */
    public static int source() {
        int v = getInt(K_SOURCE, SOURCE_FILL);
        return v == SOURCE_FLASH ? SOURCE_FLASH : SOURCE_FILL;
    }

    public static void setSource(int v) {
        putInt(K_SOURCE, v == SOURCE_FLASH ? SOURCE_FLASH : SOURCE_FILL);
    }

    /**
     * 严格判据：true = 只有 cammode=rec 才允许点亮（相册 / 回放彻底屏蔽）；
     * false（默认）= 宽松：S9 一直报假 play 时也能用，代价是机身相册键也会触发。
     *
     * <p>默认值是 false（0.5.62 一度改成 true，现已改回）。手动拨过开关的人以 prefs 里存的值优先，
     * 默认值只对「从没拨过」的人生效。</p>
     */
    public static boolean strictGate() {
        try { return sp != null && sp.getBoolean(K_STRICT, false); } catch (Throwable t) { return false; }
    }

    public static void setStrictGate(boolean v) {
        try { if (sp != null) sp.edit().putBoolean(K_STRICT, v).apply(); } catch (Throwable ignored) { }
    }

    /** 闪烁间隔毫秒数（0 = 不限制）。 */
    public static int minGapMs() {
        return PreLight.clampNonNegative(getInt(K_MIN_GAP, GAP_DEF_MS), GAP_MIN_MS, GAP_MAX_MS);
    }

    public static void setMinGapMs(int v) {
        putInt(K_MIN_GAP, PreLight.clampNonNegative(v, GAP_MIN_MS, GAP_MAX_MS));
        applyTiming();
    }

    /**
     * 灯珠高亮度安全确认是否已做过。默认 false：第一次把「灯珠亮度」调到 30% 以上要先确认一次，
     * 确认后不再重复弹（key 持久化）。
     */
    public static boolean highPctConfirmed() {
        try { return sp != null && sp.getBoolean(K_FLASH_ACK, false); } catch (Throwable t) { return false; }
    }

    public static void setHighPctConfirmed(boolean v) {
        try { if (sp != null) sp.edit().putBoolean(K_FLASH_ACK, v).apply(); } catch (Throwable ignored) { }
    }

    /** 灯珠脉宽（每发一次 E2 亮多久），100–2000ms，默认 2000（空档最少）。 */
    public static int flashPulseMs() {
        return PreLight.clampNonNegative(getInt(K_FLASH_PULSE, FLASH_PULSE_MAX_MS),
                FLASH_PULSE_MIN_MS, FLASH_PULSE_MAX_MS);
    }

    public static void setFlashPulseMs(int v) {
        putInt(K_FLASH_PULSE, PreLight.clampNonNegative(v, FLASH_PULSE_MIN_MS, FLASH_PULSE_MAX_MS));
    }

    /** 灯珠亮度 15–100%，默认 30（超过 30% 要先做一次安全确认，见 highPctConfirmed）。 */
    public static int flashPct() {
        return PreLight.clampNonNegative(getInt(K_FLASH_PCT, FLASH_PCT_SOFT), FLASH_PCT_MIN, FLASH_PCT_MAX);
    }

    public static void setFlashPct(int v) {
        putInt(K_FLASH_PCT, PreLight.clampNonNegative(v, FLASH_PCT_MIN, FLASH_PCT_MAX));
    }

    /** 单次脉冲时长：不超过自动灭灯，也不超过脉宽设置。 */
    private static int pulseMs() {
        return Math.min(holdMs(), flashPulseMs());
    }

    /** 发一次灯珠脉冲（白光通道武装 + E2）；灯没连返回 false。 */
    /** 续发：只补 E2（不碰 E1，E1 会立刻改写白光通道、把正在进行的脉冲打断）。0.5.60 起不再续发，保留备用。 */
    private static boolean flashOnce(Lamp l) {
        if (l == null || !l.ready()) return false;
        for (int i = 0; i < 2; i++) {
            if (l.flashContinue(pulseMs(), flashPct())) return true;
            sleep(120);
        }
        return false;
    }

    /**
     * 本次「按下」的第一发：先把白光通道武装到位，再发 E2。
     * 连发两次 arm：arm() 的 E1 写丢一次时，armed 仍会被置 true，后面整串 E2 会被灯静默丢掉，
     * 表现就是「有时亮有时不亮」—— 多发一次兜底。
     */
    private static boolean flashStart(Lamp l) {
        if (l == null || !l.ready()) return false;
        l.arm();
        sleep(80);
        l.arm();
        sleep(80);
        for (int i = 0; i < 2; i++) {
            if (l.flashContinue(pulseMs(), flashPct())) return true;
            sleep(120);
        }
        return false;
    }

    /** 设置改了以后同步到正在跑的那份判据上，不用关一次开关。 */
    private static void applyTiming() {
        synchronized (LOCK) {
            if (logic == null) return;
            logic.setDelayMs(delayMs());
            logic.setHoldMs(holdMs());
            logic.setMinGapMs(minGapMs());
        }
    }

    public static String stat() {
        if (!on) return "关闭";
        if (!running) return "已停止";
        if (pollN == 0) return stateText;
        return "poll=" + pollN + " err=" + errN + " · " + lastRtt + "ms · 复用 " + reusePct() + "%";
    }

    /** 灯光页第二行：读到什么、用的哪套判据。轮询没跑起来时是空的。 */
    public static String readState() {
        if (pollN == 0) return "";
        return "op=" + lastOp + " cm=" + lastCm + " sd=" + lastSd;
    }

    public static String lastEvent() { return lastEvent == null ? "" : lastEvent; }

    private static int reusePct() {
        int n = reuseN + openN;
        return n <= 0 ? 0 : (reuseN * 100 / n);
    }

    public static void setEnabled(Context c, boolean v) {
        init(c);
        if (on == v) return;
        on = v;
        if (sp != null) sp.edit().putBoolean(K_ON, v).apply();
        // 后台 / 锁屏还要继续轮询：把常驻前台服务拉起来，免得进程被系统回收（只拉不停，
        // 停服务归相机页自己管，这里不越权）。
        if (v) {
            try { CameraKeepService.start(c, "半按预亮运行中 · 后台与锁屏也在监听半按"); }
            catch (Throwable ignored) { }
        }
        Diag.log(TAG, "半按预亮开关 → " + (v ? "开" : "关") + " log=" + (logPath == null ? "?" : logPath));
        if (v) start(); else stop();
    }

    /**
     * 一句话运行状态，给灯光页那行小字用。默认关闭时就是那句静态说明。
     * flash8：进入灯光页一律关闭（不再自动恢复上次的开启状态），所以这里
     * 也要把「相机没就绪 / 没收到半按」直接说出来，免得用户对着不亮的灯猜。
     */
    public static String brief() {
        if (!on) return "半按快门时点亮灯光";
        if (!running) return "已开启 · 未在运行";
        switch (linkState) {
            case 1: return "相机未连接 · 去相机页连接";
            case 2: return "相机未就绪 · 去相机页重连";
            case 3: return "相机未登录 · 去相机页重连";
            case 4: return "App 不在前台";
            case 5: return "传输中 · 已让开";
            default: break;
        }
        if (pollN == 0) return "启动中…";
        if (edgeAt == 0 && pollN > 200) return "运行中 · 未收到半按信号";
        return "运行中 · 半按即亮";
    }

    // ================= 生命周期 =================

    private static void start() {
        if (running) return;
        int g;
        synchronized (LOCK) {
            g = ++gen;
            logic = new PreLight(LIGHT);
            logic.setDelayMs(delayMs());
            logic.setHoldMs(holdMs());
            logic.setPostOffMs(postOffMs());
            logic.setConfirmMs(CONFIRM_MS);   // CONFIRM_MS = 0：不再等确认窗口
            logic.setMinGapMs(minGapMs());
            nextPulseAt = 0;
            pulseN = 0;
            pollN = okN = errN = skipN = reuseN = openN = 0;
            lastRtt = 0;
            lastCode = 0;
            lastDropReason = "";
            lastDropAt = 0;
            lastEvent = "";
            lastOp = lastCm = lastSd = "-";
            linkState = 0;
            modeTries = 0;
            lastModeAt = 0;
            modePendingAt = 0;
            modeSentOk = false;
            latCount = 0;
            latIdx = 0;
            latMedian = 0;
            latEstimated = true;
            edgeAt = 0;
            lastPollLogAt = lastSkipLogAt = lastErrLogAt = 0;
            lastSkipWhy = "";
            stateText = "启动中";
            startedAt = now();
        }
        final int my = g;
        running = true;
        holdCpu();
        line("===== " + stamp() + " 半按预亮开始 · interval=" + INTERVAL_MS
                + "ms · delay=" + delayMs() + "ms · auto_off=" + holdMs() + "ms · 光源="
                + (source() == SOURCE_FLASH ? "闪光灯灯珠" : "补光灯")
                + " · 脉宽=" + flashPulseMs() + "ms"
                + " · 快门后保持=" + postOffMs() + "ms"
                + " · 严格判据=" + (strictGate() ? "开" : "关")
                + " · 闪烁间隔=" + minGapMs() + "ms"
                + " · 判据 op-up & shooting & sd=off =====");
        th = new Thread(new Runnable() {
            @Override public void run() { loop(my); }
        }, "darkroom-prelight");
        th.setDaemon(true);
        th.start();
        Log.i(TAG, "开始轮询 " + PATH + " @" + INTERVAL_MS + "ms");
    }

    private static void stop() {
        releaseCpu();
        if (!running) {
            closeConn();
            return;
        }
        running = false;
        gen++;   // 作废旧线程的每一次收尾动作
        Thread t = th;
        th = null;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) { }
        }
        synchronized (LOCK) {
            if (logic != null) {
                PreLight.Event e = logic.reset("switch_off", now());
                if (e != null) logEvent(e);
            }
        }
        closeConn();
        nextPulseAt = 0;
        line("===== " + stamp() + " 半按预亮停止 · poll=" + pollN + " ok=" + okN + " err=" + errN
                + " skip=" + skipN + " 复用=" + reuseN + " 新建=" + openN + " =====");
        Log.i(TAG, "停止轮询");
    }

    /** 相机会话没了 / 切走了：熄灭并收摊。 */
    private static void onCameraGone(int my) {
        nextPulseAt = 0;
        synchronized (LOCK) {
            if (my != gen) return;
            if (logic != null) {
                PreLight.Event e = logic.reset("camera_gone", now());
                if (e != null) logEvent(e);
            }
        }
        closeConn();
    }

    // ================= 主循环 =================

    private static void loop(int my) {
        boolean hadCam = false;
        boolean lastOpOn = false;
        int round = 0;
        String lastSig = "";
        line("DIAG 轮询线程启动 · gen=" + my + " · pid=" + android.os.Process.myPid()
                + " · interval=" + INTERVAL_MS + "ms · auto_off=" + holdMs() + "ms · 光源="
                + (source() == SOURCE_FLASH ? "闪光灯灯珠" : "补光灯")
                + " · 保持=" + postOffMs() + "ms · 亮度="
                + (source() == SOURCE_FLASH ? flashPct() : fillPct()) + "%"
                + " · log=" + (logPath == null ? "?" : logPath));

        while (running && my == gen) {
            long t0 = now();
            round++;
            holdCpu();   // 每轮续一次：锁屏后 CPU 不睡，轮询才不停
            try {
                LumixCam cam = WifiPage.currentCam();
                if (cam == null || !cam.lab) {
                    if (hadCam) { hadCam = false; onCameraGone(my); }
                    String why = cam == null
                            ? "无相机会话：WifiPage.currentCam()=null（先到相机页连一次相机 WiFi）"
                            : "当前不是 LUMIX Lab 会话（cam.lab=false），预亮只在 S9 这类新机型上有效";
                    stateText = cam == null ? "没有相机会话" : "不是 LUMIX Lab 会话";
                    linkState = cam == null ? 1 : 2;
                    skipLog(t0, why);
                    sleep(IDLE_MS);
                    continue;
                }
                String tok = cam.labToken();
                if (tok == null || tok.length() == 0) {
                    if (hadCam) { hadCam = false; onCameraGone(my); }
                    stateText = "相机还没登录";
                    linkState = 3;
                    skipLog(t0, "没拿到令牌：cam.labToken() 为空（相机会话还没通过 /auth，去相机页重连）");
                    sleep(IDLE_MS);
                    continue;
                }
                hadCam = true;
                // ★ 0.5.62：不再因为「App 不在前台」就跳过整轮。
                // 后台 / 锁屏时半按预亮必须照常工作（用户明确要求），所以这里只负责让 CPU 别睡
                // （见 holdCpu()），轮询与判据一路照旧。
                if (WifiPage.isTransferring() || cam.transferInProgress) {
                    skipN++;
                    stateText = "传输中 · 已让开";
                    linkState = 5;
                    skipLog(t0, "跳过：正在传大图（isTransferring/transferInProgress），不插 get-state");
                    sleep(TRANSFER_PAUSE_MS);
                    continue;
                }

                linkState = 0;
                String body = post(cam.ip(), PATH, "{}", tok);
                int rtt = (int) (now() - t0);
                lastRtt = rtt;
                pollN++;
                if (body == null) {
                    errN++;
                    stateText = "get-state 无响应";
                    errLog(t0, "get-state 失败 code=" + lastCode + " rtt=" + rtt + "ms conn="
                            + (lastReuse ? "reuse" : "new"));
                    sleep(Math.max(INTERVAL_MS, 200));
                    continue;
                }
                okN++;
                stateText = "轮询中";
                String op = "", cm = "", sd = "";
                String raw = "";
                try {
                    JSONObject root = new JSONObject(body);
                    JSONObject d = root.optJSONObject("Data");
                    if (d != null) {
                        op = field(d, "camera_operating");
                        cm = field(d, "cammode");
                        sd = field(d, "sd_access");
                        raw = d.toString();
                    } else {
                        errN++;
                        errLog(t0, "get-state 回包没有 Data 对象，前 160 字：" + clip(body, 160));
                    }
                } catch (Throwable t) {
                    errN++;
                    errLog(t0, "get-state 解析失败 " + t + "，前 160 字：" + clip(body, 160));
                }

                if (op.length() == 0) {
                    // 没有 camera_operating 就没法判「按下」：本轮不喂判据，
                    // 否则空值会被当成 op=false 而把灯误熄。
                    if (round <= POLL_LOG_FIRST || t0 - lastPollLogAt >= POLL_LOG_MS) {
                        lastPollLogAt = t0;
                        line("POLL #" + round + " code=" + lastCode + " camera_operating 缺失（Data "
                                + (raw.length() == 0 ? "为空" : "有内容但没这个字段") + "），本轮不喂判据");
                    }
                    sleep(Math.max(INTERVAL_MS, 200));
                    continue;
                }

                lastOp = norm(op);
                lastCm = norm(cm);
                lastSd = norm(sd);
                boolean rec = "rec".equalsIgnoreCase(cm);
                boolean opOn = "true".equalsIgnoreCase(op);
                boolean sdOn = "on".equalsIgnoreCase(sd);

                // ---- 会话引导（flash9 恢复）：让相机进入会主动上报 camera_operating 的远程控制态 ----
                // flash7 删相册键过滤时把这段一并删了；日志显示删除后 op=true 再没出现过。
                if (!rec && modeTries < MODE_MAX_TRIES && !opOn
                        && t0 - lastModeAt > MODE_RETRY_MS
                        && t0 - startedAt > 1500 && !LivePage.isOpen()) {
                    boolean pri = false, sent = false;
                    try {
                        if (cam.labApi() != null) {
                            pri = cam.labApi().phonePriority();
                            sent = cam.labApi().camCmd("recmode");
                            sleep(400);
                            cam.labApi().bodyPriority();
                        }
                    } catch (Throwable ignored) { }
                    modeTries++;
                    lastModeAt = t0;
                    modePendingAt = t0;
                    modeSentOk = sent;
                    line("MODE 引导会话（第 " + modeTries + " 次）接管=" + pri + " recmode=" + sent
                            + " 当前 cammode=" + lastCm);
                } else if (modePendingAt != 0 && t0 - modePendingAt > MODE_WAIT_MS) {
                    modePendingAt = 0;
                    line("MODE 引导结果：cammode=" + lastCm + (modeSentOk ? "（recmode 已接受）" : "（recmode 被拒）"));
                }

                if (opOn && !lastOpOn) edgeAt = t0;
                lastOpOn = opOn;

                // ---- 每轮留证 ----
                String sig = lastOp + "|" + lastCm + "|" + lastSd;
                if (!sig.equals(lastSig)) {
                    lastSig = sig;
                    line("CHG op=" + lastOp + " cm=" + lastCm + " sd=" + lastSd
                            + " conn=" + (lastReuse ? "reuse" : "new") + " code=" + lastCode
                            + " json=" + clip(raw, 600));
                }
                if (round <= POLL_LOG_FIRST || t0 - lastPollLogAt >= POLL_LOG_MS) {
                    lastPollLogAt = t0;
                    line(pollLine(round, rtt, opOn, sdOn, rec));
                }

                PreLight.Event e;
                // 严格判据开关：开 = 只有 cammode=rec 才允许点亮（相册 / 回放彻底屏蔽）；
                // 关（默认）= 宽松，S9 一直报假 play 时也能用，代价是相册键也会触发。
                boolean shooting = strictGate() ? rec : true;
                synchronized (LOCK) {
                    if (logic == null || my != gen) return;
                    e = logic.onState(op, cm, sd, shooting, now());
                }
                if (e != null) {
                    if (e.act == PreLight.ON) {
                        if (edgeAt > 0) addLatency((int) (now() - edgeAt));
                        pulseN = 1;   // 首发已经在 lightOn() 里发出去了
                        // ★ 不再续发：进高电平只闪一次，之后不再闪。
                        // 早前每 p+150ms 补一发，脉冲之间留 150ms 空档，看起来就是不停地闪。
                        nextPulseAt = 0;
                    } else if (e.act == PreLight.OFF) {
                        if (source() == SOURCE_FLASH && pulseN > 0) {
                            line("PULSE 本次按下共发 " + pulseN + " 次（p=" + pulseMs() + "ms b=" + flashPct()
                                    + "% · 不续发）");
                        }
                        nextPulseAt = 0;
                    }
                    logEvent(e);
                }

                // 灯珠源不再续发：进高电平只闪一次（nextPulseAt 恒为 0，续发块已移除）。
            } catch (Throwable t) {
                errN++;
                stateText = "异常：" + t;
                errLog(now(), "轮询异常 " + t);
                closeConn();
            }

            long spent = now() - t0;
            long wait = INTERVAL_MS - spent;
            if (lastRtt > SLOW_RTT_MS) wait = Math.max(wait, 200);
            if (wait < 20) wait = 20;
            sleep(wait);
        }
        line("DIAG 轮询线程退出 · gen=" + my + " round=" + round + " poll=" + pollN
                + " ok=" + okN + " err=" + errN + " skip=" + skipN);
    }

    private static String pollLine(int round, int rtt, boolean opOn, boolean sdOn, boolean rec) {
        String st;
        if (!opOn) st = "wait-op";
        else if (!opOn) st = "wait-op";
        else if (sdOn) st = "wait-sd";
        else st = "armed";
        return "POLL #" + round + " rtt=" + rtt + "ms conn=" + (lastReuse ? "reuse" : "new")
                + " code=" + lastCode + " op=" + lastOp + " cm=" + lastCm + " sd=" + lastSd
                + " st=" + st + " 复用=" + reuseN + " 新建=" + openN;
    }

    private static void skipLog(long t, String why) {
        boolean fresh = !why.equals(lastSkipWhy);
        if (!fresh && t - lastSkipLogAt < SKIP_LOG_MS) return;
        lastSkipWhy = why;
        lastSkipLogAt = t;
        line("SKIP " + why);
    }

    private static void errLog(long t, String why) {
        if (t - lastErrLogAt < ERR_LOG_MS) return;
        lastErrLogAt = t;
        line("ERR " + why + " · 累计 err=" + errN);
    }

    /** 相机可能把布尔真值发成 JSON 布尔，也可能是字符串；两种都吃。 */
    private static String field(JSONObject d, String k) {
        Object v = d.opt(k);
        if (v == null || v == JSONObject.NULL) return "";
        return String.valueOf(v);
    }

    private static String norm(String v) {
        return v == null || v.length() == 0 ? "-" : v;
    }

    private static String clip(String s, int n) {
        if (s == null) return "";
        String x = s.replace('\n', ' ').replace('\r', ' ');
        return x.length() <= n ? x : x.substring(0, n) + "…";
    }

    // ================= 落盘 =================

    private static void logEvent(PreLight.Event e) {
        long t = now();
        if (e.dropped()) {
            if (e.reason.equals(lastDropReason) && t - lastDropAt < 1000) return;
            lastDropReason = e.reason;
            lastDropAt = t;
        }
        String s = e.line()
                + " rtt=" + lastRtt + "ms"
                + " conn=" + (lastReuse ? "reuse" : "new")
                + " code=" + lastCode
                + (e.act == PreLight.ON ? " 灯=亮" : e.act == PreLight.OFF ? " 灯=灭" : " 灯=未点");
        lastEvent = s;
        line(s);
    }

    /** 所有日志的唯一出口：prelight.log + diag.log 的 [prelight]。 */
    private static void line(String s) {
        String full = stamp() + " " + s;
        write(full);
        Diag.log(TAG, s);
    }

    private static void write(String line) {
        if (append(logPath, line)) return;
        // 公共 Pictures 写不进去（没给「所有文件访问」）→ 退回应用私有目录，日志不能丢
        String alt = privateLogPath();
        if (alt == null || alt.equals(logPath)) return;
        if (append(alt, line)) logPath = alt;
    }

    private static boolean append(String p, String line) {
        if (p == null) return false;
        FileOutputStream f = null;
        try {
            File file = new File(p);
            if (file.exists() && file.length() > 1024 * 1024) {
                File old = new File(p + ".old");
                if (old.exists()) old.delete();
                file.renameTo(old);
            }
            f = new FileOutputStream(p, true);
            f.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { if (f != null) f.close(); } catch (Throwable ignored) { }
        }
    }

    private static String privateLogPath() {
        try {
            Context c = app;
            File d = c == null ? null : c.getExternalFilesDir(null);
            return d == null ? null : new File(d, "prelight.log").getAbsolutePath();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void initLogPath(Context c) {
        try {
            File dir = new File(android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_PICTURES), "LumixHub");
            if (!dir.exists()) dir.mkdirs();
            logPath = new File(dir, "prelight.log").getAbsolutePath();
        } catch (Throwable t) {
            try {
                File f = c.getExternalFilesDir(null);
                if (f != null) logPath = new File(f, "prelight.log").getAbsolutePath();
            } catch (Throwable ignored) { }
        }
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    private static long now() { return SystemClock.elapsedRealtime(); }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ================= CPU 保活 =================

    private static PowerManager.WakeLock wl;

    /**
     * 轮询期间持一把部分唤醒锁：屏幕关掉 / 锁屏后 CPU 会睡，100ms 一轮的 get-state
     * 就跟着停，半按预亮在锁屏下永远等不到上升沿。这里每轮续一次（带超时，
     * 就算线程意外死掉也不会永久占着锁）。
     */
    private static void holdCpu() {
        try {
            Context c = app;
            if (c == null) return;
            if (wl == null) {
                PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DarkRoom:prelight");
                wl.setReferenceCounted(false);
            }
            if (!wl.isHeld()) wl.acquire(5000);
        } catch (Throwable ignored) { }
    }

    private static void releaseCpu() {
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Throwable ignored) { }
    }

    // ================= HTTP：一条长连接，读完不 disconnect =================

    private static SSLContext ssl() throws Exception {
        SSLContext s = ssl;
        if (s != null) return s;
        synchronized (PreLightRunner.class) {
            if (ssl == null) {
                SSLContext x = SSLContext.getInstance("TLS");
                x.init(null, new TrustManager[]{new X509TrustManager() {
                    @Override public void checkClientTrusted(X509Certificate[] chain, String auth) { }
                    @Override public void checkServerTrusted(X509Certificate[] chain, String auth) { }
                    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                }}, new SecureRandom());
                ssl = x;
            }
            return ssl;
        }
    }

    private static void openConn(String host) throws Exception {
        closeConn();
        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(host, 443), CONNECT_TIMEOUT_MS);
        raw.setTcpNoDelay(true);
        raw.setSoTimeout(READ_TIMEOUT_MS);
        SSLSocket s = (SSLSocket) ssl().getSocketFactory().createSocket(raw, host, 443, true);
        s.setSoTimeout(READ_TIMEOUT_MS);
        s.startHandshake();
        sock = s;
        in = new BufferedInputStream(s.getInputStream(), 4096);
        out = s.getOutputStream();
        openN++;
    }

    private static void closeConn() {
        try { if (in != null) in.close(); } catch (Throwable ignored) { }
        try { if (sock != null) sock.close(); } catch (Throwable ignored) { }
        in = null;
        out = null;
        sock = null;
    }

    /** 一次 POST，连接复用。读完响应既不 disconnect 也不关 socket。 */
    private static String post(String host, String path, String body, String tok) {
        lastCode = 0;
        try {
            if (sock == null || sock.isClosed() || out == null) {
                openConn(host);
                lastReuse = false;
            } else {
                reuseN++;
                lastReuse = true;
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            StringBuilder h = new StringBuilder(224);
            h.append("POST ").append(path).append(" HTTP/1.1\r\n");
            h.append("Host: ").append(host).append("\r\n");
            h.append("Authorization: 'Bearer ").append(tok).append("'\r\n");
            h.append("Content-Type: application/json\r\n");
            h.append("Accept: application/json\r\n");
            h.append("Content-Length: ").append(b.length).append("\r\n");
            h.append("Connection: keep-alive\r\n\r\n");
            out.write(h.toString().getBytes(StandardCharsets.UTF_8));
            out.write(b);
            out.flush();

            String status = readLine();
            int code = parseCode(status);
            lastCode = code;
            if (code <= 0) { closeConn(); return null; }

            long len = -1;
            boolean chunked = false;
            boolean close = false;
            String line;
            while ((line = readLine()) != null && line.length() > 0) {
                int p = line.indexOf(':');
                if (p <= 0) continue;
                String k = line.substring(0, p).trim().toLowerCase(Locale.US);
                String v = line.substring(p + 1).trim();
                if (k.equals("content-length")) {
                    try { len = Long.parseLong(v); } catch (Throwable ignored) { }
                } else if (k.equals("transfer-encoding") && v.toLowerCase(Locale.US).contains("chunked")) {
                    chunked = true;
                } else if (k.equals("connection") && v.toLowerCase(Locale.US).contains("close")) {
                    close = true;
                }
            }
            byte[] resp;
            if (chunked) resp = readChunked();
            else if (len >= 0) resp = readN((int) len);
            else resp = readToEnd();
            if (close) closeConn();
            if (code != 200) return null;
            String s = new String(resp, StandardCharsets.UTF_8);
            return s.length() == 0 ? null : s;
        } catch (Throwable t) {
            closeConn();
            lastCode = -1;
            return null;
        }
    }

    private static int parseCode(String status) {
        if (status == null) return -1;
        try {
            String[] p = status.trim().split(" ");
            if (p.length >= 2) return Integer.parseInt(p[1]);
        } catch (Throwable ignored) { }
        return -1;
    }

    /** 读一行（到 \n，去掉 \r）。EOF 返回 null，空行返回 ""。 */
    private static String readLine() throws Exception {
        InputStream i = in;
        if (i == null) return null;
        ByteArrayOutputStream bo = new ByteArrayOutputStream(96);
        int c = i.read();
        if (c < 0) return null;
        while (c >= 0 && c != '\n') {
            if (c != '\r') bo.write(c);
            c = i.read();
        }
        return new String(bo.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] readN(int n) throws Exception {
        byte[] buf = new byte[n];
        int off = 0;
        InputStream i = in;
        while (off < n) {
            int r = i.read(buf, off, n - off);
            if (r < 0) throw new java.io.EOFException("body 只有 " + off + "/" + n + " 字节");
            off += r;
        }
        return buf;
    }

    private static byte[] readToEnd() throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(512);
        byte[] buf = new byte[1024];
        int r;
        InputStream i = in;
        while ((r = i.read(buf)) > 0) bo.write(buf, 0, r);
        closeConn();
        return bo.toByteArray();
    }

    private static byte[] readChunked() throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(512);
        while (true) {
            String sz = readLine();
            if (sz == null) break;
            int semi = sz.indexOf(';');
            if (semi >= 0) sz = sz.substring(0, semi);
            int n = Integer.parseInt(sz.trim(), 16);
            if (n <= 0) { readLine(); break; }
            bo.write(readN(n));
            readLine();
        }
        return bo.toByteArray();
    }
}
