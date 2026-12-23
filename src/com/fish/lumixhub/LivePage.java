package com.fish.lumixhub;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.os.Handler;
import android.os.Environment;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.fish.NativeRes;
import com.fish.UiKit;
import com.fish.lumixhub.wifi.CamFile;
import com.fish.lumixhub.wifi.DtlsLiveClient;
import com.fish.lumixhub.wifi.LumixCam;
import com.fish.lumixhub.wifi.LumixFrameAssembler;
import com.fish.lumixhub.wifi.LumixLabClient;

import java.io.File;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 实时取景 + 遥控拍摄 + 触屏对焦 + 监看辅助 + 相机参数面板：
 *   - S9 / Lab 线：stop-stream → recmode ×3 → 19键预热 → UDP 1235 → start-stream → get-lvport
 *                  → 8键预热 → DTLS 1.2 握手 → 32B 分片重组 JPEG；点画面发 /remote/camctrl touch
 *   - Sync / Image App 线：stopstream → recmode → startstream&value=<port> → UDP 明文 JPEG
 *
 * <p>界面：预览区是纯黑画布（M3.SURFACE_CONTAINER_LOWEST），状态用「状态点 + 一句话」表达；
 * 窄屏操作条在画面下方，宽屏（≥720dp）操作条在右侧竖栏，取景画面不被压缩。</p>
 *
 * <p>监看辅助（对齐官方 Lumix Flow 的取景屏）：直方图、斑马、峰值对焦、网格线、画幅框、
 * 中心标记、净画面、捏合放大、触屏对焦框。分析在独立线程里做纯 Java 运算
 * （{@link LiveAnalyze}），最新帧优先，忙就丢帧，绝不阻塞收包线程。</p>
 *
 * <p>相机参数面板只走 Lab 线的 /remote/get-setting · /remote/set-setting；
 * 老机型（cam.cgi）没有这两个接口，面板只显示说明文字，辅助功能照常可用。</p>
 */
public final class LivePage {

    private static LivePage I;

    private static final int PORT_SYNC_BASE = 49152;
    private static final int PORT_LAB_BASE = 1235;
    private static final int PORT_TRIES = 12;

    /** 分析用的降采样宽度：再宽收益很小，CPU 却是线性增长。 */
    /** 分析图宽度：直接按取景原始 640 宽分析，峰值叠加层 1:1 贴回画面，不再因 320 升采样变粗。 */
    private static final int ANALYZE_W = 640;

    private static final int AID_HIST = 0, AID_ZEBRA = 1, AID_PEAK = 2, AID_CENTER = 3, AID_FALSE = 4;

    private final Activity a;
    private final LumixCam cam;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    /** 帧分析线程：只做纯 Java 运算，和收包 / 启动队列完全分开。 */
    private final ExecutorService analyzer = Executors.newSingleThreadExecutor();
    /** 参数面板线程：get-setting / set-setting 都是同步 HTTPS，绝不能占用启动队列。 */
    private final ExecutorService paramExec = Executors.newSingleThreadExecutor();
    /** 帧解码线程：收包线程只投 JPEG，这里按「最新帧优先」解码，忙就丢旧帧。 */
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    /** 待解码的最新一帧 JPEG（收包线程写入，解码线程取走）。 */
    private final AtomicReference<byte[]> pendingJpeg = new AtomicReference<byte[]>();
    private final AtomicBoolean decodeQueued = new AtomicBoolean(false);
    /** 解码耗时累计（毫秒）与解码帧数，每秒在帧信息里折算一次平均值。 */
    private final AtomicLong decodeMsSum = new AtomicLong();
    private final AtomicInteger decodeN = new AtomicInteger();
    /** 管线里被「最新帧优先」顶掉的旧帧数（解码前 / 贴屏前），每秒清一次。 */
    private final AtomicInteger framesDropped = new AtomicInteger();
    /** 待解码帧所属世代：重连 / 关闭后旧帧不再交付。 */
    private volatile int pendingGen;
    // ---- 断流看门狗 / 自动重连 ----
    /** 有画面之后，多久没有新帧算断流。 */
    private static final long STALE_FRAME_MS = 6000;
    /** 开始收包后等第一帧的上限。 */
    private static final long FIRST_FRAME_MS = 12000;
    private static final int AUTO_RETRY_MAX = 5;
    /** 最近一帧解码完成的时间（uptimeMillis），0 表示本轮还没收到过画面。 */
    private volatile long lastFrameAt;
    /** 本轮开始收包的时间（uptimeMillis）：首帧超时从它算起。 */
    private volatile long streamStartedAt;
    /** 连续自动重连次数：成功收到画面或用户手动重连时清零。 */
    private volatile int autoRetry;
    /** UI 线程上是否已排了一次自动重连。 */
    private volatile boolean retryScheduled;
    /** 取景启动/停止的世代号：旧页面的收尾任务不能覆盖新页面的启动。 */
    private static volatile int GEN;
    private volatile int gen;
    private volatile boolean starting;

    private ImageView view;
    private TextView status;
    /** 状态点：和 status 文案一起表达「连接中 / 已连接 / 失败」。 */
    private View statusDot;
    /** 画面没来之前的占位提示。 */
    private TextView stageHint;
    /**
     * 本地端口读数：侧栏的连接卡已移除，界面不再显示端口。
     * 字段保留是因为推流链路的 updatePortKv() 仍在调用（它自带 null 检查），
     * 端口信息在诊断日志里有完整记录。
     */
    private Ui.Kv portKv;

    // ---- 布局容器：旋转时只在这里搬视图，绝不重建取景画面 ----
    /** 页面纵向列：顶栏 + 内容区。 */
    private LinearLayout col;
    /** 顶栏（净画面时要整体隐藏）。 */
    private View barView;
    /** 取景画面容器（纯黑画布）。预览 ImageView 一直留在里面，旋转不黑屏。 */
    private FrameLayout stage;
    /** 预览 + 叠加层的共同父容器：捏合放大的 scale / translation 只加在它身上。 */
    private FrameLayout canvas;
    private LiveOverlayView overlay;
    /** 直方图叠在画面左下角（官方位置），不受捏合缩放影响；可拖动位置、拖右下角缩放。 */
    private HistogramView histogram;
    private float lHistFracX = 0f, lHistFracY = 1f;
    private int lHistW, lHistH;
    /** 画面左上角的小字：帧尺寸 + 当前放大倍数。 */
    private TextView frameInfo;
    /** 净画面刚进入时的自动隐藏提示。 */
    private View cleanHint;
    /** 宽屏横向容器：左画面 + 右操作栏。 */
    private LinearLayout row;
    /** 宽屏右侧滚动栏与其内容列。 */
    private ScrollView sideScroll;
    private LinearLayout side;
    /** 窄屏底部操作条。 */
    private LinearLayout actions;
    /** 状态卡：宽屏在右栏，窄屏在画面下方。 */
    /** 画面顶部的状态胶囊：状态点 + 一句话，不接收触摸（点它会穿透到画面对焦）。 */
    private LinearLayout statusPill;
    /** 宽屏侧栏整列：滚动内容 + 底部固定工具行。 */
    private LinearLayout sideCol;
    /** 侧栏底部固定工具行：重连 / 停止，参数列表滚动时始终够得着。 */
    private LinearLayout sideFoot;
    /** 画面上的圆形快门键。 */
    private FrameLayout shutterKey;
    private TextView paramBtn, reconnectBtn, stopBtn;
    /** 画面上的录像胶囊：状态点 + 文字，开始 / 停止录像。 */
    private LinearLayout recPill;
    private TextView recBtn;
    private View recDot;
    /** 实际贴到预览上的那一帧尺寸（套 LUT 降分辨率时与相机原始帧不同）。 */
    private int shownW, shownH;
    /** 右栏收起状态：进程内记住，下次打开取景沿用。 */
    private static boolean sideCollapsed;
    private FrameLayout panelHideBtn, panelShowBtn;
    /** 右栏收起后浮在画面右下角的按钮组（拍照 + 展开）。 */
    private LinearLayout floatBar;
    /**
     * 竖屏底部控制坞里的快捷参数条：曝光组 5 项的读数常驻在画面下方，横滑看全。
     *
     * <p>竖屏没有侧栏，原来所有参数都藏在「参数」弹窗里 —— 看不到值、也点不到。
     * 这条把最常改的 5 项直接摊在下面，点一下就进拨杆。</p>
     */
    private HorizontalScrollView quickScroll;
    private LinearLayout quickRow;
    /** 快捷条里每一项的读数 TextView，下标是 {@link LiveParam} 的行号，没进快捷条为 null。 */
    private final TextView[] quickVal = new TextView[LiveParam.COUNT];
    /** 最近一帧的 UDP exheader 元数据（hex）：参数面板诊断用，也是解当前值的原始素材。 */
    private volatile String metaHex = "";
    private long metaLoggedAt;
    private long metaProbeAt;
    private long q0LoggedAt;
    /** 每行上一次从元数据认出来并已经刷到界面上的值，避免每帧都重刷。 */
    private final int[] metaShown = new int[LiveParam.COUNT];
    /** 帧率读数：每秒数一次真正贴到预览上的帧。 */
    private volatile int fpsCount;
    private long fpsAt;
    private int fpsShown;
    /** 上一秒窗口里管线丢掉的帧数 / 平均解码耗时，只在 UI 线程读写。 */
    private int dropShown;
    private int decodeMsShown;

    // ---- 监看辅助 ----
    // 这三个开关和两个阈值会被收包线程读到（提交分析任务时抓快照），所以要 volatile
    private volatile boolean aidHistogram, aidZebra, aidPeaking, aidFalse;
    private boolean aidCenter;
    private int grid = LiveOverlayView.GRID_OFF;
    private int guide = 0;
    private volatile int zebraLevel = 235;
    private volatile int peakLevel = 90;
    private volatile boolean analyzing;
    private boolean hasFrame;

    // ---- 捏合放大 ----
    private ScaleGestureDetector scaleDetector;
    private float zoom = 1f, panX, panY;
    private boolean scaling;
    private float downX, downY, lastX, lastY;
    private long downAt, lastTapAt;
    private boolean moved;
    private boolean clean;

    // ---- 参数面板 ----
    private final List<LiveParam.Item> params = new ArrayList<LiveParam.Item>();
    private final List<LinearLayout> paramRows = new ArrayList<LinearLayout>();
    private LinearLayout aidsCard, paramCard, lutCard;
    private Ui.Chip chipHist, chipZebra, chipPeak, chipCenter, chipFalse;
    private LinearLayout gridRow, guideRow, levelRow;
    private volatile boolean paramsLoading;
    // ---- 参数拨盘写回：防抖 + 最小间隔 + err_critical 熔断 ----
    /** 滚轮吸附稳定后等这么久才自动写回，连续拨动只发最后一次。 */
    private static final long PARAM_SETTLE_MS = 420;
    /** 两次 set-setting 的最小间隔：避免连续吸附把相机打成 err_busy / err_critical。 */
    private static final long PARAM_MIN_GAP_MS = 800;
    /** 最近一次 set-setting 开始的时间（uptimeMillis），用于限速。 */
    private volatile long paramWriteAt;
    /** 相机回过 err_critical / err_busy 后置位：本次取景内暂停拨盘自动写回，只保留「确定」显式写入。 */
    private volatile boolean paramAutoBlocked;
    /** 当前打开的参数拨盘弹窗（退出取景时先收起，避免写回落在已关闭的页面上）。 */
    private Dialog paramDialog;
    private ParamDial activeParamDial;
    // ---- 参数诊断：候选类型键只读探测（只在第一次打开「查看诊断信息」时跑）----
    private volatile boolean probed;
    private volatile String probeReport = "";
    /**
     * 官方 {@code ResCameraSetting$Data} 的全部 28 个类型字段 —— 探测只用官方键，不再猜。
     *
     * <p>早期那 27 个「直觉猜测键」里有 20 多个官方根本不存在，探测结果除了制造噪音没有任何意义。
     * 这 28 个键名来自官方 dex 的响应 Bean，JSON 键名与 Java 字段名一致。</p>
     */
    private static final String[] PROBE_KEYS = {
            "aspectratio", "drivemode", "exposure", "focal", "focusmode",
            "frame_aspect_ratio", "frame_color", "frame_mask", "head_phone_volume",
            "iso", "lightmetering", "liveviewsize", "lut_arrilog", "lut_vlog",
            "operatepriority", "photostyle", "quality", "realtimelut",
            "recmode1", "recmode2", "selftimer", "sensitivityDb",
            "shtrspeed", "shtrspeedAngle", "shtrspeedSyncro",
            "videoformat", "videoquality", "whitebalance"
    };

    // ---- 录像（/remote/camcmd video_recstart / video_recstop）----
    private volatile boolean recording;
    private volatile boolean recBusy;
    private long recStartAt;
    private final Runnable recTicker = new Runnable() {
        @Override public void run() {
            if (!recording) return;
            // 计时显示在录像胶囊自己身上：状态胶囊要留给人看连接状态，不能被计时盖掉
            refreshRecBtn();
            ui.postDelayed(this, 1000);
        }
    };

    // ---- LUT 还原：本机 .cube 套在预览帧上 ----
    private final ExecutorService lutExec = Executors.newSingleThreadExecutor();
    private volatile CubeLut lut;
    private volatile String lutName = "";
    private volatile boolean lutOn;
    private volatile boolean lutBusy;
    /** 套 LUT 的像素预算：太慢就自动降分辨率，快了再升回去。 */
    private volatile int lutBudgetPx = 640 * 480;
    private LinearLayout lutRow;

    // ---- LUT 还原：相机侧实时 LUT 开关（get-setting / set-setting）----
    private LinearLayout camLutRow;
    private volatile boolean camLutBusy;
    private String camLutType = "";
    private LiveParam.Item camLutItem;

    private DatagramSocket socket;
    private DtlsLiveClient dtls;
    private volatile boolean streaming;
    private Thread rxThread;
    private volatile Bitmap lastFrame;
    private volatile int frameW = 640, frameH = 432;
    private int port;

    private LivePage(Activity act, LumixCam cam) {
        this.a = act;
        this.cam = cam;
        this.root = new FrameLayout(act);
        this.root.setBackgroundColor(M3.BG);
        this.root.setClickable(true);
        this.root.setFocusable(true);
        for (int i = 0; i < LiveParam.COUNT; i++) params.add(LiveParam.create(i));
        restoreParamCache();
    }

    public static void open(Activity act, LumixCam cam) {
        if (act == null || cam == null) {
            UiDialog.snack(act, "先连接相机");
            return;
        }
        // 相机只是在连接/读信息：排队，空闲后自动打开取景；真正在传照片才提示稍后再试
        if (WifiPage.deferOpenLiveIfBusy()) {
            UiDialog.snack(act, "相机正在准备（连接/读取信息），就绪后自动打开实时取景");
            return;
        }
        if (WifiPage.isTransferring()) {
            UiDialog.snack(act, "正在传照片，暂时不能打开取景；可等本轮传完或点进度条取消");
            return;
        }
        try {
            NativeRes.init(act);
            if (I != null && I.a == act && I.root.getParent() != null) { I.root.bringToFront(); return; }
            LivePage p = new LivePage(act, cam);
            p.build();
            I = p;
            // 取景是「盯着看」的场景：屏幕不能自己熄灭
            try {
                act.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } catch (Throwable ignored) { }
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            M3.setRotatable(p.root, new M3.Rotatable() {
                @Override public void onRotated() { p.onRotated(); }
            });
            p.start();
        } catch (Throwable t) {
            UiDialog.snack(act, "打开取景失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    public static void closePage() {
        final LivePage p = I;
        if (p == null) return;
        I = null;
        p.closeAndRestore();
    }

    /** 退出取景：先快速停掉本地收包并把 stop-stream 发出去，再在独立线程把相机切回拍摄态。
     *  收尾线程带世代号检查，不会反向覆盖用户马上重新打开的取景会话。 */
    private void closeAndRestore() {
        stop(false);
        // 先收起参数拨盘：取消还没发出的自动写回，避免 paramExec 关闭后还有任务排队
        try { if (paramDialog != null) paramDialog.dismiss(); } catch (Throwable ignored) { }
        if (activeParamDial != null) { activeParamDial.onClosed(); activeParamDial = null; }
        final int myGen = GEN;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // ★ 原来这里对老机型整段跳过（只有 lab 才恢复），于是老机型取景一退出
                    //   相机就停在流/回放态，机身屏显「正在受到远程控制」。
                    //   leaveLiveToShooting() 内部已按线路分流：lab 走 /remote，老机型走 cam.cgi recmode。
                    if (cam.lab && cam.labApi() != null) cam.noteStreamStopped();
                    if (myGen == GEN) cam.leaveLiveToShooting();
                } catch (Throwable t) { Diag.log("live", "退出取景恢复拍摄态失败：" + t); }
                // 取景期间到达的快门事件不能丢，退出后补齐。
                try { WifiPage.onLiveClosed(); } catch (Throwable ignored) { }
            }
        }, "lumix-live-restore").start();
        // 退出取景时把录像停掉：没人看着的录制不该一直跑在相机里
        if (recording) {
            recording = false;
            ui.removeCallbacks(recTicker);
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        if (cam.lab && cam.labApi() != null) cam.labApi().videoRecStop();
                    } catch (Throwable ignored) { }
                }
            }, "lumix-rec-stop").start();
        }
        try {
            a.getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Throwable ignored) { }
        try { analyzer.shutdownNow(); } catch (Throwable ignored) { }
        try { paramExec.shutdownNow(); } catch (Throwable ignored) { }
        try { lutExec.shutdownNow(); } catch (Throwable ignored) { }
        try { decoder.shutdownNow(); } catch (Throwable ignored) { }
        M3.clearRotatable(root);
        try {
            ViewGroup p = (ViewGroup) root.getParent();
            if (p != null) p.removeView(root);
        } catch (Throwable ignored) { }
    }

    private void build() {
        col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);

        Ui.AppBar bar = Ui.appBar(a, "实时取景", new Runnable() {
            @Override public void run() { closePage(); }
        });
        barView = bar.view;
        panelHideBtn = Ui.iconButton(a, M3Icon.PANEL_RIGHT, M3.ON_SURFACE, new View.OnClickListener() {
            @Override public void onClick(View v) { setCollapsed(true); }
        });
        panelShowBtn = Ui.iconButton(a, M3Icon.PANEL_RIGHT_OFF, M3.ON_SURFACE, new View.OnClickListener() {
            @Override public void onClick(View v) { setCollapsed(false); }
        });
        bar.actions.addView(panelHideBtn, new LinearLayout.LayoutParams(Ui.dp(a, 44), Ui.dp(a, 44)));
        bar.actions.addView(panelShowBtn, new LinearLayout.LayoutParams(Ui.dp(a, 44), Ui.dp(a, 44)));
        bar.addIcon(M3Icon.FULLSCREEN, new View.OnClickListener() {
            @Override public void onClick(View v) { setClean(!clean); }
        });
        bar.addIcon(M3Icon.DOWNLOAD, new View.OnClickListener() {
            @Override public void onClick(View v) { saveFrame(); }
        });
        bar.addIcon(M3Icon.INFO, new View.OnClickListener() {
            @Override public void onClick(View v) {
                UiDialog.info(a, "实时取景 · 说明",
                        "点击画面可触发对焦；双指捏合放大至 4×，双击复位。\n"
                      + "监看辅助：直方图 / 斑马 / 峰值对焦 / 假色 / 网格线 / 画幅框 / 中心标记。\n"
                      + "拍摄参数：点按一行弹出调节杆，左右滑动选择后确认。\n"
                      + "顶栏右侧可收起面板，使画面占满屏幕；全屏图标进入净画面，点击画面退出。\n"
                      + "「拍照」直接触发快门，拍完继续取景。");
            }
        });
        col.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        // 纯黑画布：预览区不吃掉任何系统装饰
        stage = new FrameLayout(a);
        stage.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);

        canvas = new FrameLayout(a);
        view = new ImageView(a);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        overlay = new LiveOverlayView(a);
        overlay.setGrid(grid);
        overlay.setGuide(guide);
        overlay.setCenterMark(aidCenter);
        canvas.addView(view, new FrameLayout.LayoutParams(-1, -1));
        canvas.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        canvas.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent ev) { return onCanvasTouch(v, ev); }
        });
        canvas.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                int ol, int ot, int or, int ob) {
                if (r - l != or - ol || b - t != ot - ob) applyZoom();
            }
        });
        stage.addView(canvas, new FrameLayout.LayoutParams(-1, -1));

        stageHint = Ui.body(a, "等待相机画面…");
        stageHint.setGravity(Gravity.CENTER);
        stage.addView(stageHint, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));

        frameInfo = Ui.caption(a, "");
        frameInfo.setTextColor(M3.TEXT_3);
        frameInfo.setBackgroundColor(Ui.alpha(M3.BG, 0.55f));
        frameInfo.setPadding(Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S1));
        frameInfo.setVisibility(View.GONE);
        FrameLayout.LayoutParams filp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        filp.leftMargin = Ui.dp(a, Ui.S3);
        filp.topMargin = Ui.dp(a, Ui.S3);
        stage.addView(frameInfo, filp);

        histogram = new HistogramView(a);
        histogram.setVisibility(View.GONE);
        lHistW = Ui.dp(a, 168);
        lHistH = Ui.dp(a, 104);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                lHistW, lHistH, Gravity.TOP | Gravity.START);
        stage.addView(histogram, hlp);
        histogram.setClickable(true);
        histogram.setOnTouchListener(new View.OnTouchListener() {
            float downRawX, downRawY;
            int startX, startY, startW, startH;
            boolean resizing;
            @Override public boolean onTouch(View v, MotionEvent ev) {
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (!(lp instanceof FrameLayout.LayoutParams)) return false;
                FrameLayout.LayoutParams fp = (FrameLayout.LayoutParams) lp;
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = ev.getRawX(); downRawY = ev.getRawY();
                        startX = v.getLeft(); startY = v.getTop();
                        startW = Math.max(1, v.getWidth()); startH = Math.max(1, v.getHeight());
                        float cx = ev.getX(), cy = ev.getY();
                        // 右下角 30dp 内按下 = 改大小，其余区域 = 拖动移动
                        resizing = cx >= startW - Ui.dp(a, 30) && cy >= startH - Ui.dp(a, 30);
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int sw = stage.getWidth(), sh = stage.getHeight();
                        if (resizing) {
                            int dx = Math.round(ev.getRawX() - downRawX);
                            int dy = Math.round(ev.getRawY() - downRawY);
                            int minW = Ui.dp(a, 96), minH = Ui.dp(a, 56);
                            int maxW = Math.min(Ui.dp(a, 360), Math.max(minW, sw - startX));
                            int maxH = Math.min(Ui.dp(a, 220), Math.max(minH, sh - startY));
                            int nw = Math.max(minW, Math.min(maxW, startW + dx));
                            int nh = Math.max(minH, Math.min(maxH, startH + dy));
                            lHistW = nw; lHistH = nh;
                            fp.gravity = Gravity.TOP | Gravity.START;
                            fp.width = nw; fp.height = nh;
                            fp.leftMargin = startX; fp.topMargin = startY;
                            v.setLayoutParams(fp);
                            histFracFrom(startX, startY);
                        } else {
                            int maxX = Math.max(0, sw - v.getWidth());
                            int maxY = Math.max(0, sh - v.getHeight());
                            int nx = startX + Math.round(ev.getRawX() - downRawX);
                            int ny = startY + Math.round(ev.getRawY() - downRawY);
                            nx = Math.max(0, Math.min(maxX, nx));
                            ny = Math.max(0, Math.min(maxY, ny));
                            fp.gravity = Gravity.TOP | Gravity.START;
                            fp.leftMargin = nx; fp.topMargin = ny;
                            v.setLayoutParams(fp);
                            lHistFracX = maxX > 0 ? nx / (float) maxX : 0f;
                            lHistFracY = maxY > 0 ? ny / (float) maxY : 0f;
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        resizing = false;
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(false);
                        return true;
                }
                return false;
            }
            private void histFracFrom(int left, int top) {
                int maxX = Math.max(0, stage.getWidth() - lHistW);
                int maxY = Math.max(0, stage.getHeight() - lHistH);
                lHistFracX = maxX > 0 ? left / (float) maxX : 0f;
                lHistFracY = maxY > 0 ? top / (float) maxY : 0f;
            }
        });
        stage.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                  int ol, int ot, int or, int ob) {
                placeLiveHistogram();
            }
        });

        cleanHint = buildCleanHint();
        stage.addView(cleanHint, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END));

        statusPill = buildStatusPill();
        FrameLayout.LayoutParams splp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        splp.topMargin = Ui.dp(a, Ui.S3);
        stage.addView(statusPill, splp);

        shutterKey = buildShutterKey();
        FrameLayout.LayoutParams sklp = new FrameLayout.LayoutParams(Ui.dp(a, 72), Ui.dp(a, 72),
                Gravity.BOTTOM | Gravity.END);
        sklp.rightMargin = Ui.dp(a, Ui.S4);
        sklp.bottomMargin = Ui.dp(a, Ui.S4);
        stage.addView(shutterKey, sklp);

        // 右栏收起后的「展开」入口：放右上角，与净画面提示同位置（两者互斥，不会叠在一起）。
        // 快门键始终留在画面右下角，收起面板也照样能拍。
        floatBar = Ui.vbox(a);
        floatBar.setVisibility(View.GONE);
        floatBar.addView(Ui.circleIconButton(a, M3Icon.PANEL_RIGHT, M3.ON_SURFACE, 52,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { setCollapsed(false); }
                }), new LinearLayout.LayoutParams(Ui.dp(a, 52), Ui.dp(a, 52)));
        FrameLayout.LayoutParams fblp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        fblp.rightMargin = Ui.dp(a, Ui.S4);
        fblp.topMargin = Ui.dp(a, Ui.S3);
        stage.addView(floatBar, fblp);

        paramBtn = Ui.button(a, "参数", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { showPanelDialog(); }
        });
        // 录像胶囊和状态胶囊同一套语言（半透明底 + 状态点 + 一句话），
        // 不在画面上放实心按钮 —— 画面上的控件只有「半透明胶囊」和「圆形键」两种。
        recPill = Ui.hbox(a);
        recPill.setGravity(Gravity.CENTER_VERTICAL);
        recPill.setBackground(Ui.bg(a, Ui.alpha(M3.BG, 0.62f), 20));
        recPill.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1));
        recPill.setMinimumHeight(Ui.dp(a, Ui.TOUCH));
        recPill.setClickable(true);
        recPill.setFocusable(true);
        recPill.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleRec(); }
        });
        recDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        LinearLayout.LayoutParams rdlp = new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8));
        rdlp.rightMargin = Ui.dp(a, Ui.S2);
        recPill.addView(recDot, rdlp);
        recBtn = Ui.text(a, "录像", 14, M3.ON_SURFACE, false);
        recBtn.setSingleLine(true);
        recBtn.setEllipsize(TextUtils.TruncateAt.END);
        recPill.addView(recBtn, new LinearLayout.LayoutParams(-2, -2));
        // 宽屏时它落在快门键左侧；窄屏快门在底部操作条里，它仍然留在画面右下角
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH),
                Gravity.BOTTOM | Gravity.END);
        rlp.rightMargin = Ui.dp(a, 72 + Ui.S4 + Ui.S2);
        rlp.bottomMargin = Ui.dp(a, Ui.S4 + 14);
        stage.addView(recPill, rlp);
        reconnectBtn = Ui.button(a, "重连", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { restart(); }
        });
        stopBtn = Ui.button(a, "停止", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { stop(false); }
        });

        // 宽屏右栏（始终建好；窄屏时整体摘下，不影响取景画面）
        side = Ui.vbox(a);
        side.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3));

        sideScroll = new ScrollView(a);
        sideScroll.setVerticalScrollBarEnabled(false);
        sideScroll.addView(side, new ScrollView.LayoutParams(-1, -2));

        // 底部工具行固定在滚动区之外：参数很多时「重连 / 停止」也始终够得着
        sideFoot = Ui.hbox(a);
        sideFoot.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3));

        sideCol = Ui.vbox(a);
        sideCol.addView(sideScroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        sideCol.addView(sideFoot, new LinearLayout.LayoutParams(-1, -2));

        row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);

        // 窄屏底部操作条
        actions = Ui.hbox(a);
        actions.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S4));

        aidsCard = buildAidsCard();
        lutCard = buildLutCard();
        paramCard = buildParamCard();
        buildQuickStrip();
        histogram.setTranslucent(true);

        // 按当前方向摆一次；之后旋转只换父容器，不重建取景画面。
        // ★ 不能用 Ui.wide()：这台平板竖屏就有 800dp，wide 在竖屏也为真，
        //   竖屏走侧栏会把画面挤成一条。控制放侧边一律用 Ui.sideMode()。
        applyLayout(Ui.sideMode(a));

        root.addView(col, new FrameLayout.LayoutParams(-1, -1));
    }

    /** 画面顶部的状态胶囊：状态点 + 一句话。不接收触摸，点它会穿透到画面对焦。 */
    private LinearLayout buildStatusPill() {
        LinearLayout pill = Ui.hbox(a);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(Ui.bg(a, Ui.alpha(M3.BG, 0.62f), 20));
        pill.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1));
        pill.setClickable(false);
        pill.setFocusable(false);

        statusDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8));
        dlp.rightMargin = Ui.dp(a, Ui.S2);
        pill.addView(statusDot, dlp);

        status = Ui.body(a, "正在准备相机…");
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setMaxWidth(Ui.dp(a, 240));
        pill.addView(status, new LinearLayout.LayoutParams(-2, -2));
        return pill;
    }

    /**
     * 圆形快门键：外环 + 缝 + 近白内芯，按下内芯缩一下。
     *
     * <p>取景页最核心的操作是快门，所以它直接落在画面上（宽屏右下、窄屏底部中央），
     * 而不是被埋在侧栏的按钮堆里。三层圆全部用 {@code Ui.bg} 画，不手写 GradientDrawable；
     * 颜色只用近白与画布黑，不占品牌红 —— 品牌红留给分组标题竖条与峰值对焦。</p>
     */
    private FrameLayout buildShutterKey() {
        FrameLayout key = new FrameLayout(a);

        View ring = new View(a);
        ring.setBackground(Ui.bg(a, Ui.alpha(M3.ON_SURFACE, 0.92f), 36));
        key.addView(ring, new FrameLayout.LayoutParams(Ui.dp(a, 72), Ui.dp(a, 72), Gravity.CENTER));

        View seam = new View(a);
        seam.setBackground(Ui.bg(a, M3.BG, 34));
        key.addView(seam, new FrameLayout.LayoutParams(Ui.dp(a, 68), Ui.dp(a, 68), Gravity.CENTER));

        final View core = new View(a);
        core.setBackground(Ui.bg(a, M3.PRIMARY, 26));
        key.addView(core, new FrameLayout.LayoutParams(Ui.dp(a, 52), Ui.dp(a, 52), Gravity.CENTER));

        key.setClickable(true);
        key.setFocusable(true);
        key.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { shoot(); }
        });
        key.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        core.animate().scaleX(0.86f).scaleY(0.86f).setDuration(90).start();
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        core.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
                        break;
                    default:
                        break;
                }
                return false;   // 不吃掉事件，OnClickListener 照常触发
            }
        });
        return key;
    }

    // ---------------- 监看辅助面板 ----------------

    private LinearLayout buildAidsCard() {
        LinearLayout card = Ui.card(a);
        card.addView(Ui.label(a, "监看辅助"), new LinearLayout.LayoutParams(-1, -2));

        chipHist = Ui.chip(a, "直方图", aidHistogram);
        chipZebra = Ui.chip(a, "斑马", aidZebra);
        chipPeak = Ui.chip(a, "峰值对焦", aidPeaking);
        chipCenter = Ui.chip(a, "中心标记", aidCenter);
        chipHist.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setAid(AID_HIST, !aidHistogram); }
        });
        chipZebra.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setAid(AID_ZEBRA, !aidZebra); }
        });
        chipPeak.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setAid(AID_PEAK, !aidPeaking); }
        });
        chipCenter.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setAid(AID_CENTER, !aidCenter); }
        });
        chipFalse = Ui.chip(a, "假色", aidFalse);
        chipFalse.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setAid(AID_FALSE, !aidFalse); }
        });
        // 开关排成两列三行：侧栏只有 300–380dp，横排必须滚动才看全
        LinearLayout chipGrid = Ui.vbox(a);
        LinearLayout chipRow1 = Ui.hbox(a);
        chipRow1.addView(chipHist, new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f));
        chipRow1.addView(chipZebra, Ui.lpWeight(a, 0, Ui.dp(a, Ui.TOUCH), 1f, Ui.S2, 0, 0, 0));
        chipGrid.addView(chipRow1, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout chipRow2 = Ui.hbox(a);
        chipRow2.addView(chipPeak, new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f));
        chipRow2.addView(chipCenter, Ui.lpWeight(a, 0, Ui.dp(a, Ui.TOUCH), 1f, Ui.S2, 0, 0, 0));
        chipGrid.addView(chipRow2, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        LinearLayout chipRow3 = Ui.hbox(a);
        chipRow3.addView(chipFalse, new LinearLayout.LayoutParams(-1, Ui.dp(a, Ui.TOUCH)));
        chipGrid.addView(chipRow3, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        card.addView(chipGrid, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        gridRow = Ui.row(a, M3Icon.GRID, "网格线", gridLabel(), new View.OnClickListener() {
            @Override public void onClick(View v) { pickGrid(); }
        });
        card.addView(gridRow, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        guideRow = Ui.row(a, M3Icon.CROP, "画幅框", guideLabel(), new View.OnClickListener() {
            @Override public void onClick(View v) { pickGuide(); }
        });
        card.addView(guideRow, new LinearLayout.LayoutParams(-1, -2));

        levelRow = Ui.row(a, M3Icon.SLIDERS, "监看设置", levelLabel(), new View.OnClickListener() {
            @Override public void onClick(View v) { showLevelDialog(); }
        });
        card.addView(levelRow, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    /**
     * 画面还原：把相机推来的画面还原成正常观感的两条路。
     *
     * <p>单独成卡而不是塞进「监看辅助」—— 那边是直方图 / 斑马 / 网格这类
     * 「怎么看」的辅助，这里是「看到什么」的还原，混在一起既难找也把卡片撑得过长。</p>
     */
    private LinearLayout buildLutCard() {
        LinearLayout card = Ui.card(a);
        card.addView(Ui.label(a, "画面还原"), new LinearLayout.LayoutParams(-1, -2));

        lutRow = Ui.row(a, M3Icon.LAYERS, "本机 LUT", lutLabel(), new View.OnClickListener() {
            @Override public void onClick(View v) { pickLocalLut(); }
        });
        card.addView(lutRow, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        camLutRow = Ui.row(a, M3Icon.SPARKLE, "相机实时 LUT", camLutLabel(), new View.OnClickListener() {
            @Override public void onClick(View v) { toggleCamLut(); }
        });
        card.addView(camLutRow, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    private LinearLayout buildParamCard() {
        LinearLayout card = Ui.card(a);
        LinearLayout head = Ui.hbox(a);
        head.addView(Ui.label(a, "拍摄参数"), new LinearLayout.LayoutParams(0, -2, 1f));
        head.addView(Ui.textAction(a, "刷新", new View.OnClickListener() {
            @Override public void onClick(View v) { loadParams(); }
        }), new LinearLayout.LayoutParams(-2, Ui.dp(a, 44)));
        head.addView(Ui.iconButton(a, M3Icon.MORE, M3.ON_SURFACE, new View.OnClickListener() {
            @Override public void onClick(View v) {
                UiDialog.sheet(a, "拍摄参数", new String[]{"查看诊断信息"},
                        new int[]{M3Icon.INFO}, new UiDialog.OnPick() {
                            @Override public void onPicked(int index) {
                                showParamDiag();
                            }
                        });
            }
        }), new LinearLayout.LayoutParams(Ui.dp(a, 44), Ui.dp(a, 44)));
        card.addView(head, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout host = Ui.vbox(a);
        card.addView(host, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));

        if (cam.lab && cam.labApi() != null) {
            paramRows.clear();
            // 分组区间连续且覆盖 0..11，所以 paramRows 的顺序仍然等于行下标，
            // postParamRow() 里 paramRows.get(it.row) 不用改。
            for (int g = 0; g < PARAM_GROUPS.length; g++) {
                host.addView(Ui.sectionTitle(a, PARAM_GROUP_NAMES[g]),
                        Ui.lpMargin(a, -1, -2, 0, g == 0 ? Ui.S2 : Ui.S4, 0, 0));
                int from = PARAM_GROUPS[g][0], to = PARAM_GROUPS[g][1];
                for (int i = from; i <= to && i < params.size(); i++) {
                    final LiveParam.Item it = params.get(i);
                    LinearLayout r = Ui.row(a, paramIcon(i), it.title, it.rowText(),
                            new View.OnClickListener() {
                                @Override public void onClick(View v) { showParamOptions(it); }
                            });
                    paramRows.add(r);
                    host.addView(r, new LinearLayout.LayoutParams(-1, -2));
                }
            }
        } else {
            host.addView(Ui.caption(a, "这台相机不支持参数面板，监看辅助照常可用。"),
                    Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        }
        return card;
    }

    /**
     * 参数分组：[起始行, 结束行]（含），下标对应 {@code LiveParam.TITLES}。
     * 12 行平铺时一眼看不出哪些是一回事，分组后每组一道安全灯红竖条（Ui.sectionTitle）。
     */
    private static final int[][] PARAM_GROUPS = {{0, 4}, {5, 6}, {7, 10}, {11, 11}};
    private static final String[] PARAM_GROUP_NAMES = {"曝光", "对焦", "拍摄", "画面"};

    /** 每一行配一个能表意的图标，别 12 行全是滑杆。 */
    private static int paramIcon(int row) {
        switch (row) {
            case 4: return M3Icon.SUN;              // 白平衡
            case 5: case 6: return M3Icon.TARGET;   // 对焦模式 / AF 模式
            case 9: return M3Icon.CROP;             // 画幅
            case 11: return M3Icon.FULLSCREEN;      // 取景尺寸
            default: return M3Icon.SLIDERS;
        }
    }

    /** 快捷参数条放哪几行：曝光组（ISO / 快门 / 光圈 / 曝光补偿 / 白平衡）。 */
    private static final int[] QUICK_ROWS = {0, 1, 2, 3, 4};

    private boolean labOk() { return cam.lab && cam.labApi() != null; }

    /**
     * 竖屏底部控制坞的快捷参数条。
     *
     * <p>只放曝光组 5 项：取景时最常改的就是它们。每格是「标签 + 读数」，
     * 整格可点（≥52dp），点进去就是原来那个拨杆。整条横滑，不换行、不撑高。</p>
     */
    private void buildQuickStrip() {
        quickRow = Ui.hbox(a);
        quickRow.setPadding(Ui.dp(a, Ui.S4), 0, Ui.dp(a, Ui.S4), 0);
        for (int i = 0; i < QUICK_ROWS.length; i++) {
            final int row = QUICK_ROWS[i];
            final LiveParam.Item it = params.get(row);
            LinearLayout cell = Ui.vbox(a);
            cell.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGH, Ui.R_M));
            cell.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1));
            cell.setGravity(Gravity.CENTER_VERTICAL);
            cell.setMinimumWidth(Ui.dp(a, 84));
            cell.setClickable(true);
            cell.setFocusable(true);
            cell.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showParamOptions(it); }
            });
            TextView cap = Ui.text(a, LiveParam.TITLES[row], 11, M3.TEXT_3, false);
            cap.setSingleLine(true);
            cell.addView(cap, new LinearLayout.LayoutParams(-2, -2));
            TextView val = Ui.num(a, "…", 14, M3.ON_SURFACE);
            val.setSingleLine(true);
            cell.addView(val, new LinearLayout.LayoutParams(-2, -2));
            quickVal[row] = val;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, Ui.dp(a, 52));
            if (i > 0) lp.leftMargin = Ui.dp(a, Ui.S2);
            quickRow.addView(cell, lp);
        }
        quickScroll = new HorizontalScrollView(a);
        quickScroll.setHorizontalScrollBarEnabled(false);
        quickScroll.setVerticalScrollBarEnabled(false);
        quickScroll.setBackgroundColor(M3.SURFACE);
        quickScroll.setPadding(0, Ui.dp(a, Ui.S2), 0, Ui.dp(a, Ui.S2));
        quickScroll.addView(quickRow, new HorizontalScrollView.LayoutParams(-2, -2));
    }

    /** 把 5 格的读数刷新一遍：参数读回来、写回去之后都要走这里。 */
    private void refreshQuickStrip() {
        for (int i = 0; i < QUICK_ROWS.length; i++) {
            int row = QUICK_ROWS[i];
            TextView t = quickVal[row];
            if (t == null) continue;
            try {
                String s = quickText(params.get(row));
                // 读数长时分级收小字号，但不再截断文字：格子按内容自适应宽度，整条可横滑看全
                int len = s == null ? 0 : s.length();
                float sp = len > 10 ? 10f : (len > 7 ? 11f : (len > 5 ? 12.5f : 14f));
                t.setTextSize(sp);
                t.setText(s);
            } catch (Throwable ignored) { }
        }
    }

    /**
     * 快捷条上的短读数：读不到就如实给「—」，不写「读取中…」把格子占满。
     *
     * <p>Q0 元数据回读到读数时（{@code metaText}）即使 get-setting 还没回来也照常显示 ——
     * 取景时看的是相机的实时状态，不该等能力表。</p>
     */
    private static String quickText(LiveParam.Item it) {
        if (it == null) return "—";
        boolean hasMeta = !it.metaText.isEmpty();
        if (!it.loaded && !hasMeta) return "…";
        if (!it.ok && !hasMeta) return "—";
        String s = it.display();
        if (s == null || s.isEmpty()) return "—";
        // 不再按长度截断：快捷条横滑 + 字号自适应，长读数也要完整可读
        return s;
    }

    /** 横屏侧栏宽度：与人像 / 专业调色 / HDR / 灯光统一走 Ui.rightColumnWidth（30%，夹 320–420dp）。 */
    private int sideWidth() {
        return Ui.rightColumnWidth(a);
    }

    /** 窄屏的「参数」按钮：把监看辅助 + 参数面板一起放进一个可滚动弹窗。 */
    private void showPanelDialog() {
        try {
            LinearLayout box = Ui.vbox(a);
            adopt(box, aidsCard, new LinearLayout.LayoutParams(-1, -2));
            adopt(box, lutCard, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
            adopt(box, paramCard, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
            // 竖屏下面本来就是空的，弹窗可以开高一点；横屏侧栏已经能滚，弹窗别挡画面
            UiDialog.custom(a, "监看与参数",
                    scrollBox(box, Ui.sideMode(a) ? 0.62f : 0.8f), null, null, "关闭", null);
        } catch (Throwable t) {
            Diag.log("live", "打开监看与参数面板失败：" + t);
        }
    }

    private String gridLabel() {
        return LiveOverlayView.GRID_NAMES[Math.max(0, Math.min(grid, LiveOverlayView.GRID_NAMES.length - 1))];
    }

    private String guideLabel() {
        return LiveOverlayView.GUIDE_NAMES[Math.max(0, Math.min(guide, LiveOverlayView.GUIDE_NAMES.length - 1))];
    }

    private String levelLabel() {
        int pct = Math.round(zebraLevel * 100f / 255f);
        String peak = peakLevel <= 60 ? "灵敏" : (peakLevel <= 150 ? "适中" : "只留强边缘");
        return "斑马 " + pct + "% · 峰值 " + peak;
    }

    private boolean aidOn() { return aidHistogram || aidZebra || aidPeaking || aidFalse; }

    private void setAid(int which, boolean on) {
        switch (which) {
            case AID_HIST: aidHistogram = on; break;
            case AID_ZEBRA: aidZebra = on; break;
            case AID_PEAK: aidPeaking = on; break;
            case AID_CENTER:
                aidCenter = on;
                if (overlay != null) overlay.setCenterMark(on);
                break;
            case AID_FALSE: aidFalse = on; break;
            default: break;
        }
        // 关掉斑马 / 峰值时把残留的覆盖层清掉，不然会一直留在画面上
        if (!on && (which == AID_ZEBRA || which == AID_PEAK || which == AID_FALSE) && overlay != null) {
            overlay.setAnalysis(null);
        }
        refreshAids();
    }

    private void refreshAids() {
        try {
            if (chipHist != null) chipHist.setOn(aidHistogram);
            if (chipZebra != null) chipZebra.setOn(aidZebra);
            if (chipPeak != null) chipPeak.setOn(aidPeaking);
            if (chipCenter != null) chipCenter.setOn(aidCenter);
            if (chipFalse != null) chipFalse.setOn(aidFalse);
            setRowSub(gridRow, gridLabel());
            setRowSub(guideRow, guideLabel());
            setRowSub(levelRow, levelLabel());
        } catch (Throwable ignored) { }
        syncVisibility();
    }

    private static void setRowSub(LinearLayout row, String s) {
        TextView t = Ui.rowSub(row);
        if (t != null) t.setText(s);
    }

    private void pickGrid() {
        UiDialog.scrollSheet(a, "网格线", LiveOverlayView.GRID_NAMES, null, new UiDialog.OnPick() {
            @Override public void onPicked(int index) {
                grid = index;
                if (overlay != null) overlay.setGrid(index);
                refreshAids();
            }
        });
    }

    private void pickGuide() {
        UiDialog.scrollSheet(a, "画幅框", LiveOverlayView.GUIDE_NAMES, null, new UiDialog.OnPick() {
            @Override public void onPicked(int index) {
                guide = index;
                if (overlay != null) overlay.setGuide(index);
                refreshAids();
            }
        });
    }

    /** 斑马阈值 / 峰值灵敏度：两个滑杆，改完立即生效。 */
    private void showLevelDialog() {
        LinearLayout box = Ui.vbox(a);
        Ui.Slider zs = new Ui.Slider(a, "斑马起点亮度", "", 0, 255, 1, zebraLevel, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                zebraLevel = value;
                refreshAids();
            }
        });
        box.addView(zs.view, new LinearLayout.LayoutParams(-1, -2));
        Ui.Slider ps = new Ui.Slider(a, "峰值灵敏度", "", 10, 500, 10, peakLevel, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                peakLevel = value;
                refreshAids();
            }
        });
        box.addView(ps.view, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
        TextView tip = Ui.caption(a, "斑马：把过亮的地方打上斜条纹，数值越高越晚出现。\n"
                + "峰值：把清晰的边缘描出来辅助对焦，数值越大只留越强的边缘。");
        tip.setLineSpacing(Ui.dp(a, 2), 1f);
        box.addView(tip, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        UiDialog.custom(a, "监看设置", box, "完成", null, null, null);
    }

    // ---------------- 参数面板 ----------------

    /** 顺序读一遍所有参数行；主键认不出来就换别名再试一次。 */
    // ---------------- LUT 还原 ----------------

    /** 本机 LUT 库目录：与首页「LUT 与机身传输」共用同一个目录。 */
    private File lutDir() {
        File d = new File(a.getFilesDir(), "luts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private String lutLabel() {
        if (lutName.isEmpty()) return "未选择";
        return shortName(lutName) + (lutOn && lut != null ? " · 开" : " · 关");
    }

    /**
     * 行副文案不会自动截断（{@code Ui.row} 的副文案不是 oneLine），
     * .cube 文件名太长会把整行撑高，所以这里先截短。
     */
    private static String shortName(String s) {
        String n = s;
        int dot = n.lastIndexOf('.');
        if (dot > 0) n = n.substring(0, dot);
        return n.length() <= 14 ? n : n.substring(0, 13) + "…";
    }

    private String camLutLabel() {
        if (camLutBusy) return "读取中…";
        if (camLutItem == null) return "点一下读取";
        return camLutItem.rowText();
    }

    private void refreshLutRows() {
        if (lutRow != null) setRowSub(lutRow, lutLabel());
        if (camLutRow != null) setRowSub(camLutRow, camLutLabel());
    }

    /** 本机 LUT：列出 .cube 库，选一个套到预览帧上；选「关闭」则恢复原始画面。 */
    private void pickLocalLut() {
        File[] fs = lutDir().listFiles();
        final List<File> cubes = new ArrayList<File>();
        if (fs != null) {
            for (File f : fs) {
                String low = f.getName().toLowerCase(Locale.US);
                if (f.isFile() && low.endsWith(".cube")) cubes.add(f);
            }
        }
        if (cubes.isEmpty()) {
            UiDialog.info(a, "本机 LUT 还原",
                    "本机 LUT 库是空的。\n先到首页「LUT 与机身传输」导入或下载一个 .cube，再回到这里选择。");
            return;
        }
        java.util.Collections.sort(cubes, new java.util.Comparator<File>() {
            @Override public int compare(File x, File y) {
                return x.getName().compareToIgnoreCase(y.getName());
            }
        });
        String[] items = new String[cubes.size() + 1];
        int[] icons = new int[cubes.size() + 1];
        items[0] = "关闭本机 LUT";
        icons[0] = M3Icon.CLOSE;
        for (int i = 0; i < cubes.size(); i++) {
            String tag = LutMeta.brief(a, cubes.get(i).getName());
            items[i + 1] = cubes.get(i).getName() + (tag.isEmpty() ? "" : " · " + tag);
            icons[i + 1] = M3Icon.LAYERS;
        }
        UiDialog.sheet(a, "本机 LUT 还原", items, icons, new UiDialog.OnPick() {
            @Override public void onPicked(int index) {
                if (index == 0) {
                    lutOn = false;
                    refreshLutRows();
                    toast("已关闭本机 LUT");
                    return;
                }
                loadLocalLut(cubes.get(index - 1));
            }
        });
    }

    /** 后台读 .cube 并解析；解析失败不改动当前状态，只告诉用户原因。 */
    private void loadLocalLut(final File f) {
        setStatus("正在读取 LUT " + f.getName() + " …");
        lutExec.execute(new Runnable() {
            @Override public void run() {
                String err = "";
                CubeLut parsed = null;
                try {
                    parsed = CubeLut.parse(f);
                } catch (Throwable t) {
                    err = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
                }
                final CubeLut p = parsed;
                final String e = err;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (p == null) {
                            setStatus("LUT 读取失败：" + e);
                            toast("这个 .cube 读不出来：" + e);
                            return;
                        }
                        lut = p;
                        lutName = f.getName();
                        lutOn = true;
                        refreshLutRows();
                        setStatus("本机 LUT 已开启：" + lutName);
                    }
                });
            }
        });
    }

    /**
     * 相机侧实时 LUT：先读回相机自己的设置，再决定写什么值。
     *
     * <p>官方 Lab 的 dex 里只有 {@code realtimelut} / {@code RealTimeLUT} 这类名字，
     * 没有可确认的取值格式。所以这里绝不盲写：读得到候选才在候选里换一个值，
     * 读不到就只提示「这台相机没给出实时 LUT 开关」。</p>
     */
    private void toggleCamLut() {
        if (!(cam.lab && cam.labApi() != null)) { toast("这台相机不支持远程切换实时 LUT"); return; }
        if (camLutBusy) return;
        camLutBusy = true;
        refreshLutRows();
        paramExec.execute(new Runnable() {
            @Override public void run() {
                String msg = "";
                boolean changed = false;
                try {
                    LumixLabClient api = cam.labApi();
                    if (api == null) throw new IllegalStateException("相机未连接");
                    if (camLutItem == null || !camLutItem.ok) {
                        for (String t : new String[]{"realtimelut", "lutswitch"}) {
                            LiveParam.Item it = LiveParam.parseType(t, api.getSettingRaw(t));
                            if (it.ok) { camLutItem = it; camLutType = t; break; }
                        }
                    }
                    LiveParam.Item it = camLutItem;
                    if (it == null || !it.ok) {
                        msg = "这台相机没给出实时 LUT 开关";
                    } else if (it.values.isEmpty()) {
                        msg = "相机只回了当前值 " + it.current + "，没有可选值，不能远程切换";
                    } else {
                        String target = pickOther(it);
                        if (target == null) {
                            msg = "相机没有给出可切换的值";
                        } else {
                            boolean ok = api.setSetting(camLutType, target);
                            LiveParam.Item after = LiveParam.parseType(camLutType,
                                    api.getSettingRaw(camLutType));
                            if (after.ok) camLutItem = after;
                            changed = ok;
                            msg = ok ? ("实时 LUT 已设为 " + target)
                                     : ("实时 LUT 没设置成功：" + api.lastError);
                        }
                    }
                } catch (Throwable t) {
                    msg = "实时 LUT 切换失败：" + t;
                } finally {
                    camLutBusy = false;
                }
                final String fMsg = msg;
                final boolean fChanged = changed;
                ui.post(new Runnable() {
                    @Override public void run() {
                        refreshLutRows();
                        setStatus(fMsg);
                        if (!fChanged) toast(fMsg);
                    }
                });
            }
        });
    }

    /** 在候选里挑一个和当前值不同的值；优先挑「开 / 关」语义相反的那个。 */
    private static String pickOther(LiveParam.Item it) {
        String cur = it.current;
        boolean curOn = looksOn(cur);
        for (int i = 0; i < it.values.size(); i++) {
            String v = it.values.get(i);
            if (v.equals(cur)) continue;
            if (looksOn(v) != curOn) return v;
        }
        for (int i = 0; i < it.values.size(); i++) {
            String v = it.values.get(i);
            if (!v.equals(cur)) return v;
        }
        return null;
    }

    private static boolean looksOn(String v) {
        if (v == null) return false;
        String s = v.trim().toLowerCase(Locale.US);
        return s.equals("on") || s.equals("true") || s.equals("1") || s.equals("0x01")
                || s.equals("enable") || s.equals("enabled");
    }

    // ---------------- 录像 ----------------

    /** 录像键：开始 / 停止录像（/remote/camcmd video_recstart / video_recstop）。 */
    private void toggleRec() {
        if (!(cam.lab && cam.labApi() != null)) { toast("这台相机不支持远程录像"); return; }
        if (recBusy) return;
        recBusy = true;
        final boolean start = !recording;
        setStatus(start ? "正在开始录像…" : "正在停止录像…");
        worker.execute(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                String err = "";
                try {
                    LumixLabClient api = cam.labApi();
                    if (api == null) throw new IllegalStateException("相机未连接");
                    if (start && "play".equalsIgnoreCase(api.camMode())) cam.switchToRec();
                    ok = start ? api.videoRecStart() : api.videoRecStop();
                    err = api.lastError;
                } catch (Throwable t) {
                    err = String.valueOf(t);
                } finally {
                    recBusy = false;
                }
                final boolean fOk = ok;
                final String fErr = err;
                ui.post(new Runnable() {
                    @Override public void run() { onRecResult(start, fOk, fErr); }
                });
            }
        });
    }

    private void onRecResult(boolean start, boolean ok, String err) {
        if (ok) {
            recording = start;
            ui.removeCallbacks(recTicker);
            if (start) {
                recStartAt = SystemClock.uptimeMillis();
                ui.postDelayed(recTicker, 1000);
                setStatus("开始录像");
            } else {
                setStatus("已停止录像");
            }
        } else {
            setStatus((start ? "开始录像被拒：" : "停止录像被拒：") + err);
        }
        refreshRecBtn();
    }

    private void refreshRecBtn() {
        if (recBtn == null) return;
        if (recording) {
            long s = (SystemClock.uptimeMillis() - recStartAt) / 1000;
            recBtn.setText(String.format(Locale.US, "停止 %02d:%02d", s / 60, s % 60));
        } else {
            recBtn.setText("录像");
        }
        setRecDotTone(recording ? Ui.TONE_ERR : Ui.TONE_NEUTRAL);
    }

    /** 录像状态点：录制中用语义红（只表示状态），空闲用灰。 */
    private void setRecDotTone(int tone) {
        if (recDot == null) return;
        try {
            android.graphics.drawable.Drawable bg = recDot.getBackground();
            if (bg instanceof android.graphics.drawable.GradientDrawable) {
                ((android.graphics.drawable.GradientDrawable) bg).setColor(Ui.toneColor(tone));
            }
        } catch (Throwable ignored) { }
    }

    private void loadParams() {
        if (!(cam.lab && cam.labApi() != null)) {
            setStatus("老机型没有参数面板（cam.cgi 线）");
            return;
        }
        if (paramsLoading) return;
        paramsLoading = true;
        final int myGen = gen;
        paramExec.execute(new Runnable() {
            @Override public void run() {
                try {
                    for (int i = 0; i < params.size(); i++) {
                        if (myGen != GEN) return;
                        readParam(params.get(i));
                    }
                } catch (Throwable t) {
                    Diag.log("live", "读取参数面板失败：" + t);
                } finally {
                    paramsLoading = false;
                }
            }
        });
    }

    private void readParam(LiveParam.Item it) {
        LumixLabClient api = cam.labApi();
        if (api == null) return;
        LiveParam.parse(it, api.getSettingRaw(LiveParam.keyOf(it)));
        if (!it.ok && LiveParam.rotateKey(it)) {
            LiveParam.parse(it, api.getSettingRaw(LiveParam.keyOf(it)));
        }
        if (it.ok && !it.values.isEmpty()) {
            LiveParam.remember(it);
            saveParamCache();
        } else if (it.values.isEmpty()) {
            // 读失败 / 空候选：用上次成功缓存或内置档位兜底，拨轮照样能转，不弹键盘
            LiveParam.fillFallback(it);
        }
        postParamRow(it);
    }

    private void saveParamCache() {
        try {
            if (a != null) a.getSharedPreferences("live_param_cache", android.content.Context.MODE_PRIVATE)
                    .edit().putString("cache", LiveParam.exportCache()).apply();
        } catch (Throwable ignored) { }
    }

    private void restoreParamCache() {
        try {
            if (a == null) return;
            String s = a.getSharedPreferences("live_param_cache", android.content.Context.MODE_PRIVATE)
                    .getString("cache", "");
            if (s == null || s.isEmpty()) return;
            LiveParam.importCache(s);
            for (int i = 0; i < params.size(); i++) {
                LiveParam.Item it = params.get(i);
                if (it != null && it.values.isEmpty()) LiveParam.applyCache(it);
            }
        } catch (Throwable ignored) { }
    }

    /**
     * 打开诊断信息：第一次会先只读探测一批候选类型键，再把 12 行原文和探测结果一起给出。
     *
     * <p>探测全是 get-setting，只读不改相机；每个键的「支持 / 空列表 / 被拒」和原文都写进
     * 诊断文本，完整原文同时已经由 {@code getSettingRaw} 落进 diag.log。</p>
     */
    private void showParamDiag() {
        if (probed) {
            showTextDialog("拍摄参数 · 诊断", LiveParam.dump(params) + metaSection() + probeReport, true);
            return;
        }
        setStatus("正在探测相机支持的参数类型…");
        paramExec.execute(new Runnable() {
            @Override public void run() {
                String rep;
                try {
                    rep = runProbe();
                } catch (Throwable t) {
                    rep = "\n【类型键探测】失败：" + t + "\n";
                }
                probeReport = rep;
                probed = true;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (I != LivePage.this) return;      // 页面已关闭
                        showTextDialog("拍摄参数 · 诊断",
                                LiveParam.dump(params) + metaSection() + probeReport, true);
                    }
                });
            }
        });
    }

    /** 诊断里的 UDP 元数据段：官方当前值就藏在这段字节里，字段偏移待定，先如实贴原文。 */
    private String metaSection() {
        return "\n【UDP 元数据（exheader 原始字节，hex）】\n"
                + (metaHex.isEmpty() ? "（还没收到带 exheader 的帧）\n" : metaHex + "\n");
    }

    /** 只读探测：逐个 get-setting 候选类型键，记下「支持 / 空列表 / 被拒」和原文。 */
    private String runProbe() {
        StringBuilder sb = new StringBuilder();
        sb.append("\n【类型键探测（只读 get-setting，共 ").append(PROBE_KEYS.length).append(" 个）】\n");
        LumixLabClient api = cam.labApi();
        if (api == null) {
            sb.append("相机未连接\n");
            return sb.toString();
        }
        for (String k : PROBE_KEYS) {
            String raw = api.getSettingRaw(k);
            if (raw == null) {
                sb.append(k).append(" → 请求失败：").append(api.lastError).append('\n');
                continue;
            }
            String one = raw.replace('\n', ' ').replace('\r', ' ').trim();
            String verdict;
            if (one.indexOf("\"ResponseCode\": 200") < 0 && one.indexOf("\"ResponseCode\":200") < 0) {
                verdict = "不支持/被拒";
            } else if (one.indexOf(": []") >= 0 || one.indexOf(":[]") >= 0) {
                verdict = "支持但列表为空";
            } else {
                verdict = "支持";
            }
            sb.append(k).append(" → ").append(verdict).append('\n');
            sb.append("  原文：").append(one.length() > 1200
                    ? one.substring(0, 1200) + "…（共 " + one.length() + " 字符，完整版见 diag.log）"
                    : one).append('\n');
        }
        Diag.log("live", "类型键探测完成：" + PROBE_KEYS.length + " 个");
        return sb.toString();
    }

    private void postParamRow(final LiveParam.Item it) {
        ui.post(new Runnable() {
            @Override public void run() {
                try {
                    if (it.row < 0 || it.row >= paramRows.size()) return;
                    setRowSub(paramRows.get(it.row), it.rowText());
                    refreshQuickStrip();
                } catch (Throwable ignored) { }
            }
        });
    }

    /**
     * 参数行 / 快捷条点开：底部大拨盘（参考 Lumix Flow）。
     *
     * <p>拖动、惯性和两侧箭头只改 UI 读数；吸附稳定后经防抖 + 最小间隔自动写回，
     * 点「确定」时如果最终值还没写回就立刻按原路径写一次。写入路径仍是
     * {@code paramExec} 单线程里的 {@code setSetting → readParam}，并保留 err_critical /
     * err_busy 熔断：相机一旦整体拒绝，本次取景内不再自动写回，只保留用户显式确认。</p>
     *
     * <p>「手动输入」收在拨盘右下角：有候选列表的参数不再弹键盘，只有没有候选
     * （{@link #manualInput}）或用户主动点角落按钮时才弹输入框。</p>
     */
    private void showParamOptions(final LiveParam.Item it) {
        if (it.values.isEmpty()) LiveParam.fillFallback(it);
        final int n = it.values.size();
        if (n == 0) {
            // 不默认弹键盘：没候选就先提示并重读，拨轮永远是主入口
            UiDialog.snack(a, it.title + " 暂时没读到候选档位，请稍后再点一次");
            try { loadParams(); } catch (Throwable ignored) { }
            return;
        }
        if (a == null || a.isFinishing() || a.isDestroyed()) return;
        // 同一时间只留一个参数拨盘：旧的先收起（onDismiss 会取消它的待发写回）
        if (paramDialog != null) {
            try { paramDialog.dismiss(); } catch (Throwable ignored) { }
            paramDialog = null;
        }
        if (activeParamDial != null) {
            activeParamDial.onClosed();
            activeParamDial = null;
        }

        final int cur = it.values.indexOf(it.current);
        final UiDial dial = new UiDial(a, it.labels.toArray(new String[0]), cur < 0 ? 0 : cur);
        if (it.row == 3) dial.setHint("两侧箭头 ±1/3 EV · 松手吸附");
        else if (it.row == 0) dial.setHint("两侧箭头切换 ISO 档位 · 松手吸附");
        else dial.setHint("滑动或箭头切换 · 松手吸附");

        final String initial = cur >= 0 ? it.values.get(cur) : it.current;
        final ParamDial session = new ParamDial(it, initial);
        activeParamDial = session;
        dial.setOnSettled(new UiDial.OnSettled() {
            @Override public void onSettled(int index, String label) {
                session.onSettled(index);
            }
        });

        final Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout box = Ui.vbox(a);
        GradientDrawable g = new GradientDrawable();
        g.setColor(M3.SURFACE_CONTAINER);
        float r = Ui.dp(a, Ui.R_XL);
        g.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        box.setBackground(g);
        box.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S6));

        View handle = new View(a);
        GradientDrawable hg = new GradientDrawable();
        hg.setColor(M3.OUTLINE);
        hg.setCornerRadius(Ui.dp(a, 2));
        handle.setBackground(hg);
        LinearLayout handleWrap = Ui.vbox(a);
        handleWrap.setGravity(Gravity.CENTER_HORIZONTAL);
        handleWrap.addView(handle, new LinearLayout.LayoutParams(Ui.dp(a, 36), Ui.dp(a, 4)));
        box.addView(handleWrap, new LinearLayout.LayoutParams(-1, -2));

        box.addView(Ui.text(a, it.title, 18, M3.ON_SURFACE, true),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        box.addView(dial, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        LinearLayout btns = Ui.hbox(a);
        btns.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        btns.addView(Ui.button(a, "关闭", Ui.BTN_TEXT, new View.OnClickListener() {
            @Override public void onClick(View v) { d.dismiss(); }
        }), Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), 0, 0, Ui.S2, 0));
        btns.addView(Ui.button(a, "确定", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) {
                session.confirm(dial.selected());
                d.dismiss();
            }
        }), new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        box.addView(btns, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        d.setContentView(box);
        d.setCanceledOnTouchOutside(true);
        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface di) {
                session.onClosed();
                if (paramDialog == d) paramDialog = null;
            }
        });
        paramDialog = d;
        try {
            d.show();
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(0x00000000));
                int screenW = a.getResources().getDisplayMetrics().widthPixels;
                int width = Math.min(Ui.dp(a, 560), screenW);
                w.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
                w.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.dimAmount = 0.6f;
                w.setAttributes(lp);
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            }
        } catch (Throwable t) {
            Diag.log("live", "打开参数拨盘失败：" + t);
            session.onClosed();
            if (paramDialog == d) paramDialog = null;
        }
    }

    private void manualInput(final LiveParam.Item it) {
        UiDialog.input(a, it.title + " · 手动输入", "直接填写要发给相机的值",
                it.current, new UiDialog.OnText() {
                    @Override public void onText(String s) {
                        if (s != null && !s.isEmpty()) applyParam(it, s);
                    }
                });
    }

    /** 一次参数写入的结果回调（UI 线程）。 */
    private interface ParamDone {
        void onDone(boolean ok, String err);
    }

    /** 相机整体拒绝（err_critical / err_busy）：不能再继续自动写回，否则会把相机越打越死。 */
    private static boolean isCameraBusy(String err) {
        if (err == null) return false;
        String s = err.toLowerCase(Locale.US);
        return s.contains("err_critical") || s.contains("err_busy");
    }

    /**
     * 两次 set-setting 之间至少留 PARAM_MIN_GAP_MS，只在 paramExec 单线程里调用。
     *
     * @return true 可以继续写；false 线程在等待中被中断（页面退出 / 线程池关闭），本次写入作罢
     */
    private boolean waitParamGap() {
        long wait = PARAM_MIN_GAP_MS - (SystemClock.uptimeMillis() - paramWriteAt);
        if (wait > 0) {
            try { Thread.sleep(wait); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        paramWriteAt = SystemClock.uptimeMillis();
        return true;
    }

    /** 写一个参数；无论成败都重读一次，让读数回到相机的真实值。 */
    private void applyParam(final LiveParam.Item it, final String value) {
        applyParam(it, value, null);
    }

    /**
     * 写一个参数（带完成回调）：沿用原有 set-setting → 重读 → 状态提示路径；
     * 写入前做最小间隔限速，err_critical / err_busy 时熔断拨盘自动写回。
     */
    private void applyParam(final LiveParam.Item it, final String value, final ParamDone done) {
        setStatus("正在设置 " + it.title + " = " + value + " …");
        try {
            paramExec.execute(new Runnable() {
                @Override public void run() {
                    if (!waitParamGap()) return;
                    LumixLabClient api = cam.labApi();
                    boolean ok = api != null && api.setSetting(it.type, value);
                    final String err = api == null ? "相机未连接" : api.lastError;
                    final boolean busy = !ok && isCameraBusy(err);
                    if (!ok) {
                        if (busy) paramAutoBlocked = true;
                        Diag.log("live", "参数写入失败 " + it.title + " = " + value + "：" + err);
                    }
                    // 相机整体拒绝时不再追加一次重读，避免继续加负载；普通失败仍按原逻辑重读
                    if (!busy) {
                        try { readParam(it); } catch (Throwable ignored) { }
                    }
                    final boolean fOk = ok;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (fOk) {
                                setStatus(it.title + " 已设为 " + value);
                            } else {
                                setStatus(it.title + " 设置被拒：" + err);
                                toast(it.title + " 没设置成功");
                            }
                            if (done != null) done.onDone(fOk, err);
                        }
                    });
                }
            });
        } catch (Throwable t) {
            Diag.log("live", "参数写入排队失败：" + t);
        }
    }

    /**
     * 一次拨盘会话：只在 UI 线程使用。
     * 吸附稳定后 PARAM_SETTLE_MS 防抖写回；两次写回至少间隔 PARAM_MIN_GAP_MS；
     * 相机回 err_critical / err_busy 后自动写回熔断；弹窗关闭即取消还没发出的写回。
     */
    private final class ParamDial {
        final LiveParam.Item item;
        String lastGood;
        String queued = "";
        String inFlight = "";
        Runnable pending;
        boolean closed;

        ParamDial(LiveParam.Item it, String initial) {
            item = it;
            lastGood = initial == null ? "" : initial;
        }

        void onSettled(int idx) {
            if (closed || paramAutoBlocked) return;
            int n = item.values.size();
            if (idx < 0 || idx >= n) return;
            final String value = item.values.get(idx);
            if (value == null || value.isEmpty()) return;
            // 先撤掉上一次待发：连续拨动只保留最后一次
            cancelPending();
            if (value.equals(lastGood) || value.equals(inFlight)) return;
            queued = value;
            pending = new Runnable() {
                @Override public void run() {
                    pending = null;
                    if (closed || paramAutoBlocked || I != LivePage.this) {
                        if (value.equals(queued)) queued = "";
                        return;
                    }
                    if (value.equals(lastGood)) {
                        if (value.equals(queued)) queued = "";
                        return;
                    }
                    long gap = PARAM_MIN_GAP_MS - (SystemClock.uptimeMillis() - paramWriteAt);
                    if (gap > 0) {
                        pending = this;
                        ui.postDelayed(this, gap);
                        return;
                    }
                    if (value.equals(queued)) queued = "";
                    inFlight = value;
                    applyParam(item, value, new ParamDone() {
                        @Override public void onDone(boolean ok, String err) {
                            if (value.equals(inFlight)) inFlight = "";
                            if (ok) lastGood = value;
                            if (!closed) refreshQuickStrip();
                        }
                    });
                }
            };
            ui.postDelayed(pending, PARAM_SETTLE_MS);
        }

        void cancelPending() {
            if (pending != null) {
                ui.removeCallbacks(pending);
                pending = null;
            }
            queued = "";
        }

        /** 点「确定」：最终值若还没写回，按原路径立即补一次。 */
        void confirm(int idx) {
            cancelPending();
            if (idx < 0 || idx >= item.values.size()) return;
            final String value = item.values.get(idx);
            if (value == null || value.isEmpty()) return;
            if (value.equals(lastGood) || value.equals(inFlight)) return;
            inFlight = value;
            applyParam(item, value, new ParamDone() {
                @Override public void onDone(boolean ok, String err) {
                    if (value.equals(inFlight)) inFlight = "";
                    if (ok) lastGood = value;
                }
            });
        }

        void onClosed() {
            closed = true;
            cancelPending();
            if (activeParamDial == this) activeParamDial = null;
            refreshQuickStrip();
        }
    }

    // ---------------- 画面与叠加层 ----------------

    /**
     * 把当前这一帧存进系统相册（Pictures/LumixHub）。
     *
     * <p>存的是相机推来的原始帧，不是套了本机 LUT 的预览帧 —— 预览为了保帧率会降分辨率，
     * 存降过分辨率的图没有意义。写盘走 MediaStore（minSdk 29，不需要额外权限）。</p>
     */
    private void saveFrame() {
        final Bitmap bm = lastFrame;
        if (bm == null) { toast("还没有画面"); return; }
        setStatus("正在保存当前帧…");
        lutExec.execute(new Runnable() {
            @Override public void run() {
                String err = "";
                String name = "";
                try {
                    name = "DarkRoom_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss",
                            Locale.US).format(new java.util.Date()) + ".jpg";
                    ContentValues v = new ContentValues();
                    v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                    // 目录必须跟 LumixCam.defaultDir() 一致（Pictures/LumixHub），
                    // 否则应用内相册扫不到存下来的帧
                    v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                            Environment.DIRECTORY_PICTURES + "/LumixHub");
                    v.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
                    android.content.ContentResolver cr = a.getContentResolver();
                    Uri uri = cr.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) throw new IllegalStateException("相册不可写");
                    java.io.OutputStream os = cr.openOutputStream(uri);
                    if (os == null) throw new IllegalStateException("打不开相册条目");
                    try {
                        if (!bm.compress(Bitmap.CompressFormat.JPEG, 92, os)) {
                            throw new IllegalStateException("编码失败");
                        }
                    } finally {
                        try { os.close(); } catch (Throwable ignored) { }
                    }
                    ContentValues clr = new ContentValues();
                    clr.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
                    cr.update(uri, clr, null, null);
                } catch (Throwable t) {
                    err = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
                }
                final String fErr = err, fName = name;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (fErr.isEmpty()) setStatus("已保存到相册：" + fName);
                        else { setStatus("保存当前帧失败：" + fErr); toast("保存失败：" + fErr); }
                    }
                });
            }
        });
    }

    /**
     * 收到一段 exheader 元数据：转成 hex 存起来，变化时落一条日志。
     *
     * <p>官方 Lumix Flow 的当前值（光圈 / 快门 / ISO / 白平衡 / 对焦模式 …）都在这段字节里，
     * 但字段偏移还没定下来。所以这里先如实留档：下一次实机运行把真实字节落进 diag.log，
     * 偏移就能对着官方字段顺序定出来。在那之前绝不凭猜测去解，更不会伪造读数。</p>
     */
    private void onFrameMeta(byte[] packet, int metaLen) {
        if (packet == null || packet.length < 32) return;
        long now = System.currentTimeMillis();
        // exheader 原文留档：偏移猜对猜错，下一次实机日志里一眼就能看出来
        int end = Math.min(packet.length, 32 + Math.max(0, metaLen));
        String hex = end > 32 ? toHex(java.util.Arrays.copyOfRange(packet, 32, end), 512) : "";
        boolean changed = !hex.equals(metaHex);
        metaHex = hex;
        if (changed && now - metaLoggedAt > 2000) {
            metaLoggedAt = now;
            Diag.log("live", "UDP exheader " + metaLen + "B: " + hex);
        }
        tryMeta(packet, metaLen, now);
    }

    /**
     * 试着从元数据里认出当前值；认不上什么都不改。
     *
     * <p>先走 Q0 游标解析（布局逐字节核过，对焦框与图标区按实际长度跳）；
     * 它解出设置块时就是当前值的权威来源，旧的三元组推断路径不再参与，避免两套偏移打架。
     * Q0 解不出来（固件布局不同 / 块被截断）才退回旧路径。</p>
     */
    private void tryMeta(byte[] pkt, int metaLen, long now) {
        if (pkt.length < LumixMeta.HEADER_LEN) return;
        if (tryQ0(pkt, metaLen, now)) return;
        applyMetaRow(2, "Av", LumixMeta.OFF_AV_MAX_1, LumixMeta.OFF_AV_MIN_1, LumixMeta.OFF_AV_CURRENT_1, pkt, now);
        applyMetaRow(1, "Tv", LumixMeta.OFF_TV_MAX_1, LumixMeta.OFF_TV_MIN_1, LumixMeta.OFF_TV_CURRENT_1, pkt, now);
        applyMetaRow(0, "Sv", LumixMeta.OFF_SV_MAX_1, LumixMeta.OFF_SV_MIN_1, LumixMeta.OFF_SV_CURRENT_1, pkt, now);
    }

    /**
     * Q0 元数据 → 参数行。
     *
     * <p>快门 / 光圈 / 曝光补偿只按读数认（数值口径与候选值不同，硬按数值认会认错档）；
     * ISO / 白平衡 / 照片风格 / 画幅 / 测光 / 取景尺寸与候选值同一套编码，先按数值认。</p>
     *
     * @return 是否解出了可信的元数据（true 时旧推断路径不再参与）
     */
    private boolean tryQ0(byte[] pkt, int metaLen, long now) {
        try {
            LumixQ0.Info q = LumixQ0.parse(pkt, metaLen);
            if (q == null || !q.ok) return false;
            q0Row(1, Integer.MIN_VALUE, q.shutterLabel, "Tv", now);
            q0Row(2, Integer.MIN_VALUE, q.apertureLabel, "Av", now);
            if (!q.hasSettings) return true;
            q0Row(0, (int) q.iso, q.isoLabel, "ISO", now);
            q0Row(5, q.focusMode, LumixCodes.focusModeLabelOf(q.focusMode), "FocusMode", now);
            q0Row(3, Integer.MIN_VALUE, q.evLabel, "EV", now);
            q0Row(4, q.wb, q.wbLabel, "WB", now);
            q0Row(8, q.photoStyle, q.photoStyleLabel, "PhotoStyle", now);
            q0Row(9, q.aspect, q.aspectLabel, "Aspect", now);
            q0Row(10, q.metering, q.meteringLabel, "Metering", now);
            q0Row(11, q.liveviewSize, q.lvQualityLabel, "LvSize", now);
            return true;
        } catch (Throwable t) {
            Diag.log("live", "Q0 解析失败：" + t);
            return false;
        }
    }

    /** 一行的 Q0 认值：读数变了或当前值变了才回界面，日志限频。 */
    private void q0Row(int row, int value, String label, String tag, long now) {
        try {
            if (label == null || label.isEmpty() || label.equals("--")) return;
            LiveParam.Item it = params.get(row);
            if (it == null) return;
            String before = it.metaText;
            String curBefore = it.current;
            LiveParam.applyMetaLabel(it, value, label);
            if (label.equals(before) && it.current.equals(curBefore)) return;
            if (now - q0LoggedAt > 2000) {
                q0LoggedAt = now;
                Diag.log("live", "Q0 " + tag + " → " + label
                        + (it.current.isEmpty() ? "（候选里没有对应项）" : "（候选 " + it.current + "）"));
            }
            postParamRow(it);
        } catch (Throwable ignored) { }
    }

    /**
     * 一行的元数据认值。
     *
     * <p>两道闸：① 读到的 max/min/current 必须满足 min ≤ current ≤ max（偏移猜错时几乎不可能恰好成立）；
     * ② current 必须恰好等于某个 get-setting 候选值（{@link LiveParam#applyMeta}）。
     * 两道都过才把读数摆到界面上；不过就保持原样，宁可不给读数也不给错读数。</p>
     */
    private void applyMetaRow(int row, String tag, int offMax, int offMin, int offCur, byte[] pkt, long now) {
        try {
            LiveParam.Item it = params.get(row);
            if (it == null || !it.loaded || it.values.isEmpty()) return;
            int[] t = LumixMeta.triple(pkt, offMax, offMin, offCur);
            if (t == null) return;
            if (!LumixMeta.plausible(t[0], t[1], t[2])) {
                if (now - metaProbeAt > 5000) {
                    metaProbeAt = now;
                    Diag.log("live", "UDP " + tag + " 三元组不自洽 max=" + t[0] + " min=" + t[1] + " cur=" + t[2]);
                }
                return;
            }
            int before = it.metaValue;
            boolean ok = LiveParam.applyMeta(it, t[2]);
            if (!ok) {
                // 元数据说的和候选对不上：之前认出来的读数不能再摆着
                if (it.fromMeta) {
                    it.fromMeta = false;
                    it.metaValue = Integer.MIN_VALUE;
                    it.current = "";
                    it.currentLabel = "";
                    metaShown[row] = Integer.MIN_VALUE;
                    postParamRow(it);
                }
                if (now - metaProbeAt > 5000) {
                    metaProbeAt = now;
                    Diag.log("live", "UDP " + tag + " cur=" + t[2] + " 不在候选里（候选 " + it.values.size() + " 项）");
                }
                return;
            }
            if (it.metaValue != before || metaShown[row] != it.metaValue) {
                metaShown[row] = it.metaValue;
                Diag.log("live", "UDP " + tag + " 认到当前值 " + it.current
                        + "（max=" + t[0] + " min=" + t[1] + "）");
                postParamRow(it);
            }
        } catch (Throwable ignored) { }
    }

    /** 前 max 字节的十六进制串（超出部分截断并注明长度）。 */
    private static String toHex(byte[] d, int max) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(d.length, max);
        for (int i = 0; i < n; i++) {
            if (i > 0 && i % 32 == 0) sb.append('\n');
            else if (i > 0) sb.append(' ');
            int v = d[i] & 0xFF;
            sb.append(Character.forDigit(v >> 4, 16));
            sb.append(Character.forDigit(v & 0xF, 16));
        }
        if (d.length > n) sb.append("\n…（共 ").append(d.length).append(" 字节）");
        return sb.toString();
    }

    /** 帧解码完的统一出口：更新预览 + 叠加层几何 + 交给分析线程。只在解码线程调用。 */
    private void deliver(Bitmap bm) {
        frameW = bm.getWidth();
        frameH = bm.getHeight();
        lastFrame = bm;
        hasFrame = true;
        lastFrameAt = SystemClock.uptimeMillis();
        autoRetry = 0;                       // 画面真的来了，自动重连计数清零
        fpsCount++;
        final CubeLut l = lutOn ? lut : null;
        if (l == null) {
            showFrame(bm, bm.getWidth(), bm.getHeight());
        } else {
            submitLut(bm, l);
        }
        submitAnalysis(bm);
    }

    /**
     * 收包线程入口：把一帧 JPEG 投给解码线程，立刻返回（收包线程绝不做解码）。
     *
     * <p>「最新帧优先」：解码线程还没取走上一帧时，新帧直接顶掉它并记一次丢弃。
     * 世代号 / streaming 用来挡住重连或关闭之后才跑完的旧解码任务。</p>
     */
    private void submitFrame(byte[] jpeg, int myGen) {
        if (jpeg == null || myGen != GEN || !streaming) return;
        pendingGen = myGen;
        if (pendingJpeg.getAndSet(jpeg) != null) framesDropped.incrementAndGet();
        if (decodeQueued.compareAndSet(false, true)) {
            try {
                decoder.execute(decodeTask);
            } catch (Throwable t) {
                decodeQueued.set(false);
                Diag.log("live", "提交解码任务失败：" + t);
            }
        }
    }

    /** 解码线程主循环：取最新一帧 → 解码 → deliver；队列空就退出，下帧再排。 */
    private final Runnable decodeTask = new Runnable() {
        @Override public void run() {
            try {
                while (true) {
                    final byte[] jpeg = pendingJpeg.getAndSet(null);
                    if (jpeg == null) {
                        decodeQueued.set(false);
                        // 收包线程可能刚好在清空之后塞进新帧并看到 decodeQueued=false：
                        // 这里再看一眼，避免那一帧没人解。
                        if (pendingJpeg.get() != null && decodeQueued.compareAndSet(false, true)) continue;
                        return;
                    }
                    final int fg = pendingGen;
                    if (fg != GEN || !streaming) continue;
                    long t0 = SystemClock.uptimeMillis();
                    Bitmap bm = null;
                    try {
                        bm = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
                    } catch (Throwable t) {
                        Diag.log("live", "帧解码失败：" + t);
                    }
                    long dt = SystemClock.uptimeMillis() - t0;
                    if (bm == null) continue;
                    if (fg != GEN || !streaming) continue;   // 解完发现已经重连 / 关闭：丢掉
                    decodeMsSum.addAndGet(dt);
                    decodeN.incrementAndGet();
                    deliver(bm);
                }
            } catch (Throwable t) {
                decodeQueued.set(false);
                if (streaming) Diag.log("live", "解码线程异常：" + t);
            }
        }
    };

    /**
     * 把一帧贴到预览上（叠加层几何、帧信息、显隐一起跟上）。
     *
     * <p>UI 线程只保留「最新待贴帧」：一次最多挂一个贴帧任务，主线程忙的时候旧帧直接
     * 被新帧顶掉，不会排队回放。布局逻辑与原来一致。</p>
     */
    private void showFrame(final Bitmap f, final int sw, final int sh) {
        synchronized (showLock) {
            if (showPending != null && showPending != f) framesDropped.incrementAndGet();
            showPending = f;
            showPendingW = sw;
            showPendingH = sh;
            if (showPosted) return;
            showPosted = true;
        }
        ui.post(showRunnable);
    }

    private final Object showLock = new Object();
    private Bitmap showPending;
    private int showPendingW, showPendingH;
    private boolean showPosted;

    private final Runnable showRunnable = new Runnable() {
        @Override public void run() {
            final Bitmap f;
            final int sw, sh;
            synchronized (showLock) {
                f = showPending;
                sw = showPendingW;
                sh = showPendingH;
                showPending = null;
                showPosted = false;
            }
            if (f == null) return;
            try {
                shownW = sw;
                shownH = sh;
                if (view != null) view.setImageBitmap(f);
                if (overlay != null) overlay.setFrame(frameW, frameH);
                hideStageHint();
                updateFrameInfo();
                syncVisibility();
            } catch (Throwable ignored) { }
        }
    };

    /**
     * 本机 LUT 还原：在独立线程里把这一帧套上 .cube 再贴到预览上。
     *
     * <p>「最新帧优先」：上一帧还没套完就直接丢这一帧，绝不排队。帧太大就按
     * {@link #lutBudgetPx} 等比降分辨率再套（FIT_CENTER 的落点不变），
     * 套完按实际耗时把预算往上调或往下压。</p>
     */
    private void submitLut(final Bitmap bm, final CubeLut l) {
        if (lutBusy) return;
        lutBusy = true;
        final int budget = lutBudgetPx;
        try {
            lutExec.execute(new Runnable() {
                @Override public void run() {
                    Bitmap out = null;
                    int outW = 0, outH = 0;
                    try {
                        long t0 = SystemClock.uptimeMillis();
                        Bitmap src = bm;
                        int w = bm.getWidth(), h = bm.getHeight();
                        long px = (long) w * h;
                        if (px > budget) {
                            float k = (float) Math.sqrt(budget / (double) px);
                            int tw = Math.max(16, Math.round(w * k));
                            int th = Math.max(16, Math.round(h * k));
                            src = Bitmap.createScaledBitmap(bm, tw, th, true);
                            w = tw;
                            h = th;
                        }
                        int[] buf = new int[w * h];
                        src.getPixels(buf, 0, w, 0, 0, w, h);
                        int[] res = l.apply(buf, 1f);
                        out = Bitmap.createBitmap(res, w, h, Bitmap.Config.ARGB_8888);
                        outW = w;
                        outH = h;
                        if (src != bm) src.recycle();
                        tuneLutBudget(SystemClock.uptimeMillis() - t0);
                    } catch (Throwable t) {
                        Diag.log("live", "本机 LUT 还原失败：" + t);
                    } finally {
                        lutBusy = false;
                    }
                    if (out != null) showFrame(out, outW, outH);
                }
            });
        } catch (Throwable t) {
            lutBusy = false;
            Diag.log("live", "提交 LUT 还原失败：" + t);
        }
    }

    /** 按上一帧的实际耗时调整套 LUT 的像素预算：慢了就降分辨率，快了再升回去。 */
    private void tuneLutBudget(long ms) {
        int b = lutBudgetPx;
        if (ms > 90) b = (int) (b * 0.7f);
        else if (ms < 30) b = (int) (b * 1.25f);
        if (b < 160 * 120) b = 160 * 120;
        if (b > 1920 * 1080) b = 1920 * 1080;
        lutBudgetPx = b;
    }

    /**
     * 把帧丢给分析线程。
     *
     * <p>「最新帧优先」：上一帧还没算完就直接丢掉这一帧，绝不排队 —— 取景是 30fps 级的流，
     * 排队只会让叠加层越拖越慢。分析全在 {@link LiveAnalyze} 里做纯 Java 运算，
     * 不碰收包线程。</p>
     */
    private void submitAnalysis(final Bitmap bm) {
        if (!aidOn()) return;
        if (analyzing) return;
        analyzing = true;
        final boolean wantHist = aidHistogram, wantZebra = aidZebra, wantPeak = aidPeaking;
        final boolean wantFalse = aidFalse;
        final int zl = zebraLevel, pl = peakLevel;
        final int aw = ANALYZE_W;
        final int ah = Math.max(1, Math.round(bm.getHeight() * aw / (float) Math.max(1, bm.getWidth())));
        try {
            analyzer.execute(new Runnable() {
                @Override public void run() {
                    int[] hist = null;
                    int[] layer = null;
                    try {
                        Bitmap small = Bitmap.createScaledBitmap(bm, aw, ah, false);
                        int[] px = new int[aw * ah];
                        small.getPixels(px, 0, aw, 0, 0, aw, ah);
                        if (small != bm) small.recycle();
                        if (wantHist) {
                            hist = new int[LiveAnalyze.HIST_LEN];
                            LiveAnalyze.histogram(px, hist);
                        }
                        if (wantZebra || wantPeak || wantFalse) {
                            int[] z = wantZebra
                                    ? LiveAnalyze.zebra(px, aw, ah, zl, zebraColor(), 6) : null;
                            int[] p = wantPeak
                                    ? LiveAnalyze.peaking(px, aw, ah, pl, peakColor()) : null;
                            layer = LiveAnalyze.merge(z, p);
                            // 假色不透明，必须盖在斑马 / 峰值之上：它是「整帧换色」，不是标记
                            if (wantFalse) {
                                layer = LiveAnalyze.merge(layer, LiveAnalyze.falseColor(px, aw, ah));
                            }
                        }
                    } catch (Throwable t) {
                        Diag.log("live", "取景帧分析失败：" + t);
                    } finally {
                        analyzing = false;
                    }
                    final int[] fHist = hist, fLayer = layer;
                    ui.post(new Runnable() {
                        @Override public void run() { applyAnalysis(fHist, fLayer, aw, ah); }
                    });
                }
            });
        } catch (Throwable t) {
            analyzing = false;
            Diag.log("live", "提交帧分析失败：" + t);
        }
    }

    private static int zebraColor() { return Ui.alpha(M3.ON_SURFACE, 0.85f); }

    private static int peakColor() { return M3.SAFELIGHT; }

    private void applyAnalysis(int[] hist, int[] layer, int w, int h) {
        try {
            if (hist != null && histogram != null && aidHistogram) histogram.updateCounts(hist);
            if (overlay == null) return;
            if (layer != null && layer.length == w * h && (aidZebra || aidPeaking || aidFalse)) {
                overlay.setAnalysis(Bitmap.createBitmap(layer, w, h, Bitmap.Config.ARGB_8888));
            } else if (!aidZebra && !aidPeaking && !aidFalse) {
                overlay.setAnalysis(null);
            }
        } catch (Throwable t) {
            Diag.log("live", "应用分析结果失败：" + t);
        }
    }

    private void updateFrameInfo() {
        if (frameInfo == null) return;
        long now = SystemClock.uptimeMillis();
        if (fpsAt == 0) fpsAt = now;
        long span = now - fpsAt;
        if (span >= 1000) {
            fpsShown = Math.round(fpsCount * 1000f / span);
            fpsCount = 0;
            dropShown = framesDropped.getAndSet(0);
            int dn = decodeN.getAndSet(0);
            long dms = decodeMsSum.getAndSet(0);
            decodeMsShown = dn > 0 ? Math.round((float) dms / dn) : 0;
            fpsAt = now;
        }
        String s = frameW + "×" + frameH;
        if (fpsShown > 0) s += " · " + fpsShown + " fps";
        if (dropShown > 0) s += " · 丢 " + dropShown;
        if (decodeMsShown > 0) s += " · 解 " + decodeMsShown + "ms";
        // 套 LUT 时为了保帧率会降分辨率：实际显示尺寸必须如实标出来，
        // 不能让人以为屏幕上看到的就是相机原始分辨率
        if (shownW > 0 && (shownW != frameW || shownH != frameH)) {
            s += " · LUT 预览 " + shownW + "×" + shownH;
        } else if (lutOn && lut != null) {
            s += " · LUT";
        }
        if (zoom > 1.01f) s += " · " + String.format(Locale.US, "%.1f", zoom) + "×";
        frameInfo.setText(s);
    }

    /** 直方图位置：按 lHistFracX/Y 放在画布内（默认左下），改大小/旋转后重新夹紧。 */
    private void placeLiveHistogram() {
        if (histogram == null || stage == null) return;
        ViewGroup.LayoutParams lp = histogram.getLayoutParams();
        if (!(lp instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams fp = (FrameLayout.LayoutParams) lp;
        int sw = stage.getWidth(), sh = stage.getHeight();
        if (sw <= 0 || sh <= 0) return;
        int w = lHistW > 0 ? lHistW : Ui.dp(a, 168);
        int h = lHistH > 0 ? lHistH : Ui.dp(a, 104);
        if (w > sw) w = sw;
        if (h > sh) h = sh;
        lHistW = w; lHistH = h;
        int maxX = Math.max(0, sw - w), maxY = Math.max(0, sh - h);
        fp.gravity = Gravity.TOP | Gravity.START;
        fp.width = w; fp.height = h;
        fp.leftMargin = Math.round(Math.max(0f, Math.min(1f, lHistFracX)) * maxX);
        fp.topMargin = Math.round(Math.max(0f, Math.min(1f, lHistFracY)) * maxY);
        histogram.setLayoutParams(fp);
    }

    // ---------------- 捏合放大 / 触屏对焦 ----------------

    private boolean onCanvasTouch(View v, MotionEvent ev) {
        if (scaleDetector == null) {
            scaleDetector = new ScaleGestureDetector(a, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                    scaling = true;
                    return true;
                }
                @Override public boolean onScale(ScaleGestureDetector d) {
                    zoom = Math.max(1f, Math.min(4f, zoom * d.getScaleFactor()));
                    applyZoom();
                    return true;
                }
                @Override public void onScaleEnd(ScaleGestureDetector d) { scaling = false; }
            });
        }
        scaleDetector.onTouchEvent(ev);

        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = ev.getX();
                downY = lastY = ev.getY();
                downAt = SystemClock.uptimeMillis();
                moved = false;
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                moved = true;                      // 多指不算点击
                return true;
            case MotionEvent.ACTION_MOVE: {
                float x = ev.getX(), y = ev.getY();
                if (Math.hypot(x - downX, y - downY) > Ui.dp(a, 8)) moved = true;
                if (!scaling && zoom > 1f && moved) {
                    // 触摸坐标已被 Android 反变换回本地（未缩放）坐标系，
                    // 所以屏幕位移 = 本地位移 × zoom
                    panX += (x - lastX) * zoom;
                    panY += (y - lastY) * zoom;
                    applyZoom();
                }
                lastX = x;
                lastY = y;
                return true;
            }
            case MotionEvent.ACTION_UP: {
                long now = SystemClock.uptimeMillis();
                if (!moved && !scaling && now - downAt < 400) {
                    if (now - lastTapAt < 300) resetZoom();
                    else onTap(v, ev.getX(), ev.getY());
                    lastTapAt = now;
                }
                scaling = false;
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                scaling = false;
                return true;
            default:
                return true;
        }
    }

    private void onTap(View v, float tx, float ty) {
        if (clean) { setClean(false); return; }
        if (!streaming || !cam.lab || cam.labApi() == null) return;
        final int[] xy = mapTouch(v, tx, ty);
        if (overlay != null) overlay.showAf(xy[0], xy[1]);
        // 松下 camctrl 的 touch 坐标是 0..1000 归一化取景坐标（画面宽、高各自归一化到 1000），
        // 不是取景帧像素。以前直接把帧像素（如 640×432）送过去：相机把 431 当成「全幅 43%」，
        // 于是点最下面只到屏幕一半、x 方向也被压到 64%。这里换算成 0..1000 再发。
        final int nx = norm1000(xy[0], frameW);
        final int ny = norm1000(xy[1], frameH);
        final LumixLabClient api = cam.labApi();
        worker.execute(new Runnable() {
            @Override public void run() {
                // 官方节奏是四帧：按下→60ms→抬起→60ms→按下→60ms→抬起。
                // 只发「按下→抬起」两帧时相机当成一次轻触：对焦框动画照动，焦点并不真的改。
                int ok = 0;
                for (int i = 0; i < 2; i++) {
                    if (api.touchAf(nx, ny, true)) ok++;
                    try { Thread.sleep(60); } catch (Throwable ignored) { }
                    if (api.touchAf(nx, ny, false)) ok++;
                    if (i == 0) {
                        try { Thread.sleep(60); } catch (Throwable ignored) { }
                    }
                }
                if (ok == 0) Diag.log("live", "触屏对焦四帧全部失败 (" + nx + "," + ny + ")");
            }
        });
        setStatus("触屏对焦 (" + nx + ", " + ny + ")");
    }

    /** 帧内坐标（0..frameW-1 / 0..frameH-1）→ 0..1000 归一化坐标（camctrl touch 要的格式）。 */
    private static int norm1000(int v, int total) {
        if (total <= 1) return 0;
        int n = Math.round(v * 1000f / (total - 1));
        return n < 0 ? 0 : (n > 1000 ? 1000 : n);
    }

    private void applyZoom() {
        if (canvas == null) return;
        int w = canvas.getWidth(), h = canvas.getHeight();
        if (w <= 0 || h <= 0) return;
        float mx = (zoom - 1f) * w / 2f, my = (zoom - 1f) * h / 2f;
        panX = Math.max(-mx, Math.min(mx, panX));
        panY = Math.max(-my, Math.min(my, panY));
        canvas.setPivotX(w / 2f);
        canvas.setPivotY(h / 2f);
        canvas.setScaleX(zoom);
        canvas.setScaleY(zoom);
        canvas.setTranslationX(panX);
        canvas.setTranslationY(panY);
        updateFrameInfo();
    }

    private void resetZoom() {
        zoom = 1f;
        panX = 0f;
        panY = 0f;
        applyZoom();
    }

    // ---------------- 净画面 ----------------

    private View buildCleanHint() {
        LinearLayout hint = Ui.hbox(a);
        hint.setBackgroundColor(Ui.alpha(M3.BG, 0.62f));
        hint.setPadding(Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1));
        FrameLayout ib = Ui.iconButton(a, M3Icon.FULLSCREEN_EXIT, M3.ON_SURFACE, null);
        // 不接触摸：点这一块也应该落到下面的画面上，直接退出净画面
        ib.setClickable(false);
        ib.setFocusable(false);
        hint.addView(ib, new LinearLayout.LayoutParams(Ui.dp(a, 32), Ui.dp(a, 32)));
        hint.addView(Ui.caption(a, "点一下画面退出"), new LinearLayout.LayoutParams(-2, -2));
        hint.setVisibility(View.GONE);
        return hint;
    }

    private final Runnable hideCleanHint = new Runnable() {
        @Override public void run() {
            if (cleanHint != null) cleanHint.setVisibility(View.GONE);
        }
    };

    private void setClean(boolean on) {
        clean = on;
        if (overlay != null) overlay.setClean(on);
        if (cleanHint != null) {
            cleanHint.removeCallbacks(hideCleanHint);
            if (on) {
                cleanHint.setVisibility(View.VISIBLE);
                cleanHint.postDelayed(hideCleanHint, 1800);
            } else {
                cleanHint.setVisibility(View.GONE);
            }
        }
        syncVisibility();
        if (on) toast("已进入净画面，点击画面退出");
    }

    /** 收起 / 展开右栏：收起后画面占满，拍照与展开入口浮在画面上。 */
    private void setCollapsed(boolean on) {
        if (!Ui.sideMode(a)) return;          // 竖屏没有侧栏可收
        if (sideCollapsed == on) return;
        sideCollapsed = on;
        syncVisibility();
        toast(on ? "面板已收起" : "面板已展开");
    }

    /** 净画面 / 面板收起 / 辅助开关决定的显隐：只改 visibility，不动布局参数，旋转逻辑不受影响。 */
    private void syncVisibility() {
        int vis = clean ? View.GONE : View.VISIBLE;
        boolean side = Ui.sideMode(a);
        boolean collapsed = side && sideCollapsed;
        if (barView != null) barView.setVisibility(vis);
        if (sideCol != null) {
            sideCol.setVisibility(clean || collapsed ? View.GONE : View.VISIBLE);
        }
        if (actions != null) actions.setVisibility(vis);
        // 快捷参数条只在竖屏出现（横屏侧栏里已经有完整的 12 行）
        if (quickScroll != null) {
            quickScroll.setVisibility(!side && !clean && labOk() ? View.VISIBLE : View.GONE);
        }
        if (frameInfo != null) {
            frameInfo.setVisibility(clean || !hasFrame ? View.GONE : View.VISIBLE);
        }
        if (histogram != null) {
            histogram.setVisibility(clean || !aidHistogram || !hasFrame ? View.GONE : View.VISIBLE);
        }
        // 状态胶囊与快门键常驻画面（净画面除外）；收起面板只影响侧栏与展开入口
        if (statusPill != null) statusPill.setVisibility(clean ? View.GONE : View.VISIBLE);
        if (shutterKey != null) shutterKey.setVisibility(clean ? View.GONE : View.VISIBLE);
        if (recPill != null) recPill.setVisibility(clean ? View.GONE : View.VISIBLE);
        // 收起后的浮动入口只在「宽屏 + 已收起 + 非净画面」时出现；净画面必须一个都不留
        boolean floatOn = collapsed && !clean;
        if (floatBar != null) floatBar.setVisibility(floatOn ? View.VISIBLE : View.GONE);
        // 竖屏本来就没有右栏（面板收在「参数」弹窗里），收起按钮不该出现
        if (panelHideBtn != null) {
            panelHideBtn.setVisibility(!side || sideCollapsed ? View.GONE : View.VISIBLE);
        }
        if (panelShowBtn != null) {
            panelShowBtn.setVisibility(collapsed ? View.VISIBLE : View.GONE);
        }
    }

    // ---------------- 布局 ----------------

    /**
     * 就地按方向重排：只把已有的子视图在容器之间搬来搬去，不重建任何视图。
     *
     * <p>这一页正在实时取景：预览是 ImageView（不是 SurfaceView / TextureView），
     * 收包线程、DTLS 会话都挂在页面对象上，与视图树无关。只要不销毁预览 ImageView，
     * 画面就不会黑屏，也不用重连流、不用重新发任何相机请求。</p>
     */
    private void applyLayout(boolean sideMode) {
        try {
            if (col == null) return;
            if (sideMode) {
                // 横屏：画面在左、控制栏在右。参数卡排最上面 —— 取景时最常改的是曝光参数，
                // 监看辅助与画面还原排在下面；重连 / 停止固定在底部，快门键和状态胶囊落在画面上。
                place(paramCard, side, 0, new LinearLayout.LayoutParams(-1, -2));
                place(aidsCard, side, 1, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
                place(lutCard, side, 2, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
                place(reconnectBtn, sideFoot, 0,
                        Ui.lpWeight(a, 0, Ui.dp(a, Ui.TOUCH), 1f, 0, 0, 0, 0));
                place(stopBtn, sideFoot, 1,
                        Ui.lpWeight(a, 0, Ui.dp(a, Ui.TOUCH), 1f, Ui.S2, 0, 0, 0));

                // 快门键在竖屏被搬进底部控制坞，转回横屏要放回画面右下角
                FrameLayout.LayoutParams sklp = new FrameLayout.LayoutParams(Ui.dp(a, 72), Ui.dp(a, 72),
                        Gravity.BOTTOM | Gravity.END);
                sklp.rightMargin = Ui.dp(a, Ui.S4);
                sklp.bottomMargin = Ui.dp(a, Ui.S4);
                place(shutterKey, stage, stage.getChildCount(), sklp);

                // 录像胶囊贴着快门键左侧
                FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH),
                        Gravity.BOTTOM | Gravity.END);
                rlp.rightMargin = Ui.dp(a, 72 + Ui.S4 + Ui.S2);
                rlp.bottomMargin = Ui.dp(a, Ui.S4 + 14);
                place(recPill, stage, stage.getChildCount(), rlp);

                place(stage, row, 0, new LinearLayout.LayoutParams(0, -1, 1f));
                place(sideCol, row, 1, new LinearLayout.LayoutParams(sideWidth(), -1));
                place(row, col, 1, new LinearLayout.LayoutParams(-1, 0, 1f));
                detach(actions);
                detach(quickScroll);
                detach(paramBtn);
            } else {
                // 竖屏：画面在上，下面是控制坞 —— 快捷参数条（曝光组 5 项读数）+ 快门行。
                // 监看辅助与完整参数面板收进「参数」弹窗。
                place(paramBtn, actions, 0,
                        Ui.lpWeight(a, 0, Ui.dp(a, Ui.TOUCH), 1f, 0, 0, 0, 0));
                place(shutterKey, actions, 1, new LinearLayout.LayoutParams(Ui.dp(a, 72), Ui.dp(a, 72)));
                place(reconnectBtn, actions, 2,
                        Ui.lpWeight(a, 0, Ui.dp(a, Ui.TOUCH), 1f, Ui.S3, 0, 0, 0));
                place(stopBtn, actions, 3,
                        Ui.lpWeight(a, 0, Ui.dp(a, Ui.TOUCH), 1f, Ui.S2, 0, 0, 0));

                // 竖屏快门在下面控制坞里，录像胶囊自己贴画面右下角
                FrameLayout.LayoutParams prlp = new FrameLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH),
                        Gravity.BOTTOM | Gravity.END);
                prlp.rightMargin = Ui.dp(a, Ui.S4);
                prlp.bottomMargin = Ui.dp(a, Ui.S4);
                place(recPill, stage, stage.getChildCount(), prlp);

                place(stage, col, 1, new LinearLayout.LayoutParams(-1, 0, 1f));
                place(quickScroll, col, 2, new LinearLayout.LayoutParams(-1, -2));
                place(actions, col, 3, new LinearLayout.LayoutParams(-1, -2));
                detach(row);
                detach(sideCol);
                detach(aidsCard);
                detach(lutCard);
                detach(paramCard);
            }
            syncVisibility();
            col.requestLayout();
            if (root != null) root.requestLayout();
        } catch (Throwable t) {
            Diag.log("live", "取景页重排失败：" + t);
        }
    }

    /** 把视图搬到指定父容器的指定位置；已经在里面就先摘出来再插回去。 */
    private static void place(View v, ViewGroup parent, int index, ViewGroup.LayoutParams lp) {
        if (v == null || parent == null) return;
        try {
            ViewGroup old = (ViewGroup) v.getParent();
            if (old != null) old.removeView(v);
            if (lp != null) v.setLayoutParams(lp);
            int idx = Math.max(0, Math.min(index, parent.getChildCount()));
            parent.addView(v, idx, lp);
        } catch (Throwable ignored) { }
    }

    /** 从父容器里摘下来（摘不掉就算了）。 */
    private static void detach(View v) {
        if (v == null) return;
        try {
            ViewGroup old = (ViewGroup) v.getParent();
            if (old != null) old.removeView(v);
        } catch (Throwable ignored) { }
    }

    /** 弹窗里装一个已经用过的视图：先从旧父容器摘掉再挂进去。 */
    private static void adopt(ViewGroup parent, View child, ViewGroup.LayoutParams lp) {
        if (child == null || parent == null) return;
        try {
            ViewGroup old = (ViewGroup) child.getParent();
            if (old != null) old.removeView(child);
            parent.addView(child, lp);
        } catch (Throwable ignored) { }
    }

    /** 限高的滚动盒子：装进 UiDialog.custom（窗口高度是 WRAP_CONTENT）时用它兜住高度。 */
    private FrameLayout scrollBox(View inner, float heightFraction) {
        FrameLayout f = new FrameLayout(a);
        ScrollView sv = new ScrollView(a);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(inner, new ScrollView.LayoutParams(-1, -2));
        int h = (int) (a.getResources().getDisplayMetrics().heightPixels * heightFraction);
        f.addView(sv, new FrameLayout.LayoutParams(-1, h));
        return f;
    }

    /** 可复制的长文本弹窗（诊断 / 原始响应）。 */
    private void showTextDialog(String title, String text, boolean copyable) {
        final String body = text == null ? "" : text;
        TextView tv = Ui.text(a, body, 11, M3.ON_SURFACE_VARIANT, false);
        try { tv.setTypeface(Typeface.MONOSPACE); } catch (Throwable ignored) { }
        tv.setTextIsSelectable(true);
        tv.setLineSpacing(Ui.dp(a, 2), 1f);
        UiDialog.custom(a, title, scrollBox(tv, 0.5f),
                copyable ? "复制" : null,
                copyable ? new Runnable() {
                    @Override public void run() { copyText(body); }
                } : null,
                "关闭", null);
    }

    private void copyText(String s) {
        try {
            ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) { toast("系统剪贴板不可用"); return; }
            cm.setPrimaryClip(ClipData.newPlainText(M3.BRAND + " 参数诊断", s));
            toast("已复制到剪贴板");
        } catch (Throwable t) {
            toast("复制失败：" + t);
        }
    }

    /**
     * 屏幕转了：只就地调布局参数。
     *
     * <p>不重建视图、不碰取景流：预览 ImageView 里那一帧一直都在，
     * 旋转后按新方向重新摆一次容器，画面不会被切掉也不会黑屏。</p>
     */
    private void onRotated() {
        try {
            if (I != this) return;                    // 页面已关闭
            if (root == null || root.getParent() == null) return;
            if (root.isInLayout()) {                  // 正在布局中：排队，别让 requestLayout 被吞掉
                root.post(new Runnable() {
                    @Override public void run() { applyLayout(Ui.sideMode(a)); }
                });
                return;
            }
            applyLayout(Ui.sideMode(a));
        } catch (Throwable t) {
            Diag.log("live", "取景页旋转重排失败：" + t);
        }
    }

    private void updatePortKv() {
        if (portKv == null) return;
        // bindWifiUdp 跑在 worker 线程：View 只能回主线程改，否则绘制时序错乱
        final String v = port > 0 ? String.valueOf(port) : "—";
        try {
            ui.post(new Runnable() {
                @Override public void run() {
                    try { if (portKv != null) portKv.set(v); } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable ignored) { }
    }

    private int[] mapTouch(View v, float tx, float ty) {
        int vw = Math.max(1, v.getWidth()), vh = Math.max(1, v.getHeight());
        int fw = Math.max(1, frameW), fh = Math.max(1, frameH);
        float scale = Math.min(vw / (float) fw, vh / (float) fh);
        float dw = fw * scale, dh = fh * scale;
        float ox = (vw - dw) * 0.5f, oy = (vh - dh) * 0.5f;
        int x = Math.max(0, Math.min(fw - 1, Math.round((tx - ox) / Math.max(0.01f, scale))));
        int y = Math.max(0, Math.min(fh - 1, Math.round((ty - oy) / Math.max(0.01f, scale))));
        return new int[]{x, y};
    }

    /** 重连取景：先中止当前启动/收包，再重新走一遍完整启动。 */
    private void restart() {
        Diag.log("live", "用户点「重连取景」");
        autoRetry = 0;
        abortForRestart();
        start();
    }

    /** 中止当前启动/收包（不碰相机网络），供重连和关闭复用。 */
    private void abortForRestart() {
        ++GEN;
        starting = false;
        streaming = false;
        pendingJpeg.set(null);
        ui.removeCallbacks(autoRetryRunnable);
        retryScheduled = false;
        if (dtls != null) { dtls.close(); dtls = null; }
        try { if (rxThread != null) rxThread.interrupt(); } catch (Throwable ignored) { }
        try { if (socket != null) socket.close(); } catch (Throwable ignored) { }
        socket = null;
        rxThread = null;
        port = 0;
        updatePortKv();
    }

    /**
     * 排一次自动重连（断流 / 启动失败 / 接收中断）。同一时间只排一个；
     * 连续失败到 {@link #AUTO_RETRY_MAX} 次就停手，让用户点「重连」。
     */
    private void scheduleAutoReconnect(final String reason) {
        if (I != this) return;
        final int atGen = GEN;
        ui.post(new Runnable() {
            @Override public void run() {
                if (I != LivePage.this || retryScheduled || atGen != GEN) return;
                if (autoRetry >= AUTO_RETRY_MAX) {
                    setStatus("取景中断（" + reason + "），已停止自动重连，点「重连」");
                    return;
                }
                autoRetry++;
                int delaySec = Math.min(8, 1 << (autoRetry - 1));
                retryScheduled = true;
                setStatus("取景中断（" + reason + "），" + delaySec + " 秒后自动重连（"
                        + autoRetry + "/" + AUTO_RETRY_MAX + "）");
                Diag.log("live", "自动重连 " + autoRetry + "/" + AUTO_RETRY_MAX
                        + "，" + delaySec + "s 后重试：" + reason);
                ui.postDelayed(autoRetryRunnable, delaySec * 1000L);
            }
        });
    }

    private final Runnable autoRetryRunnable = new Runnable() {
        @Override public void run() {
            retryScheduled = false;
            if (I != LivePage.this) return;
            if (streaming || starting) return;
            Diag.log("live", "自动重连：开始第 " + autoRetry + " 次重试");
            abortForRestart();
            start();
        }
    };

    private void start() {
        if (starting || streaming) {
            Diag.log("live", "已经在启动/取景中，忽略重复启动");
            return;
        }
        starting = true;
        gen = ++GEN;
        lastFrameAt = 0;
        setStatus("正在启动取景…");
        worker.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (gen != GEN) { Diag.log("live", "启动已过期，放弃"); return; }
                    if (cam.lab && cam.labApi() != null) {
                        startLabDtls();
                    } else {
                        startClassicUdp();
                    }
                } catch (Throwable t) {
                    Diag.log("live", "启动取景异常：" + t);
                    setStatus("启动取景失败：" + t.getMessage());
                } finally {
                    starting = false;
                }
            }
        });
    }

    private DatagramSocket bindWifiUdp(int base, int step) {
        ConnectivityManager cm = (ConnectivityManager) a.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network net = null;
        try {
            if (cm != null) net = cm.getBoundNetworkForProcess();
            if (net == null && cm != null) net = cm.getActiveNetwork();
        } catch (Throwable ignored) { }
        for (int i = 0; i < PORT_TRIES; i++) {
            DatagramSocket s = null;
            try {
                int p = base + i * step;
                s = new DatagramSocket(p);
                s.setSoTimeout(1200);
                s.setReceiveBufferSize(262144);
                if (net != null) {
                    try { net.bindSocket(s); } catch (Throwable ignored) { }
                }
                port = p;
                updatePortKv();
                return s;
            } catch (Throwable ignored) {
                if (s != null) { try { s.close(); } catch (Throwable ig) { } }
            }
        }
        return null;
    }

    private void startLabDtls() {
        final int myGen = gen;
        try {
            final LumixLabClient api = cam.labApi();
            Diag.log("live", "开始取景：清理旧流");
            setStatus("1/4 清理旧流并准备拍摄…");
            api.stopStreamQuiet();
            cam.noteStreamStopped();
            // S9 机身正常拍摄时也可能回 play，不能再用这个文本阻断启动。
            // recmode 按官方节奏发送；真正成败由 start-stream / DTLS / 首帧判断。
            for (int i = 0; i < 3; i++) {
                api.camCmd("recmode");
                if (i < 2) Thread.sleep(1000);
            }
            if (gen != GEN) { Diag.log("live", "启动已过期，放弃"); return; }
            setStatus("2/4 初始化取景参数…");            api.primePipeline();

            DatagramSocket s = bindWifiUdp(PORT_LAB_BASE, 2);
            if (s == null) {
                setStatus("无法绑定本地 UDP 1235+ 端口");
                scheduleAutoReconnect("端口被占用");
                return;
            }
            socket = s;

            setStatus("3/4 请求相机推流（UDP " + port + "）…");
            if (!api.startStream(port)) {
                // 相机被留在远程控制 / 手机优先态时 start-stream 会回 err_critical：
                // 先交还机身再试一次（2026-12-07 S9 实测：快门走过 Wi-Fi 接管路径后就是这样）
                Diag.log("live", "start-stream 被拒（" + api.lastError + "），先交还机身再重试一次");
                try { cam.releaseRemote(); } catch (Throwable ignored) { }
                if (!api.startStream(port)) {
                    setStatus("start-stream 被拒：" + api.lastError);
                    s.close(); socket = null;
                    scheduleAutoReconnect("相机拒绝推流");
                    return;
                }
            }
            int lvPort = api.fetchLvPort();
            setStatus("4/4 相机端口 " + lvPort + "，正在握手 DTLS 1.2…");
            api.primePostLvport();

            final DtlsLiveClient client = new DtlsLiveClient(s, cam.ip(), lvPort, null);
            dtls = client;
            client.handshake();

            streaming = true;
            streamStartedAt = SystemClock.uptimeMillis();
            setStatus("取景中 · DTLS 1.2 (" + cam.ip() + ":" + lvPort + " → :" + port + ") · 点击画面对焦");

            final LumixFrameAssembler assembler = new LumixFrameAssembler(new LumixFrameAssembler.FrameHandler() {
                @Override public void onFrame(byte[] jpeg) {
                    submitFrame(jpeg, myGen);      // 收包线程只投递，解码交给 decoder 线程
                }
            });
            assembler.setMetaHandler(new LumixFrameAssembler.MetaHandler() {
                @Override public void onMeta(byte[] packet, int metaLen) { onFrameMeta(packet, metaLen); }
            });

            rxThread = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        client.receiveLoop(new DtlsLiveClient.PlainHandler() {
                            @Override public void onPlain(byte[] plain, int len) {
                                assembler.feed(plain, len);
                            }
                        });
                    } catch (Throwable t) {
                        if (streaming && myGen == GEN) {
                            Diag.log("live", "DTLS 接收中断：" + t);
                            abortForRestart();
                            scheduleAutoReconnect("接收中断");
                        }
                    }
                }
            }, "lumix-dtls-live");
            rxThread.setDaemon(true);
            rxThread.start();

            startKeepAlive(myGen);

            // 推流链路已经立起来了，这时才去读参数面板，绝不插在启动序列中间
            loadParams();

        } catch (Throwable t) {
            final String msg = "DTLS 取景失败：" + t.getMessage();
            Diag.log("live", msg);
            stop(false, msg);
            scheduleAutoReconnect("画面连接失败");
        }
    }

    private void startClassicUdp() {
        final int myGen = gen;
        try {
            DatagramSocket s = bindWifiUdp(PORT_SYNC_BASE, 1);
            if (s == null) {
                setStatus("没有空闲 UDP 端口");
                scheduleAutoReconnect("端口被占用");
                return;
            }
            socket = s;
            if (!cam.recMode()) {
                setStatus("相机未处于拍摄模式（可能正在显示菜单或回放）");
                s.close(); socket = null;
                scheduleAutoReconnect("相机未进入拍摄模式");
                return;
            }
            LumixCam.Reply r = cam.cgi("startstream", null, String.valueOf(port), null, 10000);
            if (!r.ok()) {
                setStatus("startstream → " + r.result);
                s.close(); socket = null;
                scheduleAutoReconnect("相机拒绝推流");
                return;
            }
            streaming = true;
            streamStartedAt = SystemClock.uptimeMillis();
            setStatus("取景中 · UDP " + port);
            rxThread = new Thread(new Runnable() { @Override public void run() { receiveClassicLoop(myGen); } }, "lumix-live");
            rxThread.setDaemon(true);
            rxThread.start();
            startKeepAlive(myGen);
        } catch (Throwable t) {
            final String msg = "启动失败：" + t;
            Diag.log("live", msg);
            stop(false, msg);
            scheduleAutoReconnect("画面连接失败");
        }
    }

    private void receiveClassicLoop(final int myGen) {
        final DatagramSocket s = socket;
        if (s == null) return;
        byte[] buf = new byte[65536];
        final DatagramPacket p = new DatagramPacket(buf, buf.length);
        final LumixFrameAssembler assembler = new LumixFrameAssembler(new LumixFrameAssembler.FrameHandler() {
            @Override public void onFrame(byte[] jpeg) {
                submitFrame(jpeg, myGen);
            }
        });
        assembler.setMetaHandler(new LumixFrameAssembler.MetaHandler() {
            @Override public void onMeta(byte[] packet, int metaLen) { onFrameMeta(packet, metaLen); }
        });
        while (streaming && myGen == GEN && !s.isClosed()) {
            try {
                p.setLength(buf.length);
                s.receive(p);
                final int plen = p.getLength();
                assembler.feed(buf, plen);       // 原地喂分片，不再整包拷贝
                int start = -1, end = -1;
                for (int i = 0; i + 1 < plen; i++) {
                    if (start < 0 && (buf[i] & 0xFF) == 0xFF && (buf[i + 1] & 0xFF) == 0xD8) start = i;
                    if ((buf[i] & 0xFF) == 0xFF && (buf[i + 1] & 0xFF) == 0xD9) end = i + 2;
                }
                if (start >= 0 && end > start) {
                    // 整帧就在这一个数据报里的老格式：拷出这一帧再投解码线程
                    submitFrame(java.util.Arrays.copyOfRange(buf, start, end), myGen);
                }
            } catch (java.net.SocketTimeoutException te) {
                // 1.2s 没包是正常的；断流由 startKeepAlive 的看门狗统一检测并自动重连
            } catch (Throwable t) {
                if (streaming && myGen == GEN) {
                    Diag.log("live", "老机型取景接收中断：" + t);
                    abortForRestart();
                    scheduleAutoReconnect("接收中断");
                }
                break;
            }
        }
    }

    /**
     * 保活 + 断流看门狗（Lab / 老机型共用）。
     *
     * <p>每 0.5s 看一眼有没有新画面：首帧超过 {@link #FIRST_FRAME_MS} 或中途超过
     * {@link #STALE_FRAME_MS} 没新帧，就中止本轮并按退避自动重连。保活 HTTP 仍按约
     * 1.8s 一次的节奏走，且只在本线程里做 —— 绝不占收包线程。</p>
     */
    private void startKeepAlive(final int myGen) {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                long lastKeep = 0;
                while (streaming && myGen == GEN) {
                    try { Thread.sleep(500); } catch (InterruptedException e) { break; }
                    if (!streaming || myGen != GEN) break;
                    long now = SystemClock.uptimeMillis();
                    if (now - lastKeep >= 1800) {
                        lastKeep = now;
                        try { cam.keepAlive(); } catch (Throwable ignored) { }
                        if (!streaming || myGen != GEN) break;
                        now = SystemClock.uptimeMillis();
                    }
                    long last = lastFrameAt;
                    long limit = last == 0 ? FIRST_FRAME_MS : STALE_FRAME_MS;
                    long idle = now - Math.max(last, streamStartedAt);
                    if (idle > limit) {
                        Diag.log("live", "看门狗：" + idle + "ms 没有新画面（"
                                + (last == 0 ? "首帧未到" : "中途断流") + "），自动重连");
                        abortForRestart();
                        scheduleAutoReconnect(last == 0 ? "迟迟没有画面" : "画面超时");
                        break;
                    }
                }
            }
        }, "lumix-live-keep");
        t.setDaemon(true);
        t.start();
    }

    /** 停止取景：本地收包立即停；相机侧 stop-stream 用独立线程发，绝不占用启动/停止队列。 */
    private void stop(boolean leavePlay) { stop(leavePlay, null); }

    /**
     * @param finalStatus 收尾后显示的状态；null 表示正常的「已停止」。
     *                    失败路径把自己的原因传进来，免得被「已停止」盖掉。
     */
    private void stop(boolean leavePlay, String finalStatus) {
        abortForRestart();
        if (cam.lab && cam.labApi() != null) {
            new Thread(new Runnable() {
                @Override public void run() {
                    try { cam.labApi().stopStreamQuiet(); } catch (Throwable ignored) { }
                }
            }, "lumix-live-stop").start();
        } else {
            try { cam.cgi("stopstream", null, null, null, 6000); } catch (Throwable ignored) { }
            // 老机型也要记一笔：stopstream 后 2.7s 内切模式会被相机 err_busy 拒，
            // 之前只有 Lab 线记这个时间点，老机型全靠运气。
            cam.noteStreamStopped();
            if (leavePlay) {
                try { cam.playMode(); } catch (Throwable ignored) { }
            }
        }
        setStatus(finalStatus != null ? finalStatus : "已停止");
    }

    private void shoot() {
        setStatus("拍照中…");
        worker.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (cam.lab && cam.labApi() != null) {
                        boolean ok = cam.labApi().camCmd("capture");
                        if (ok) {
                            // 官方 Lab 时序：capture 成功 280ms 后发 capture_cancel 释放快门状态
                            try { Thread.sleep(280); } catch (Throwable ignored) { }
                            cam.labApi().camCmd("capture_cancel");
                        } else if (cam.switchToRec()) {
                            ok = cam.labApi().camCmd("capture");
                            if (ok) {
                                try { Thread.sleep(280); } catch (Throwable ignored) { }
                                cam.labApi().camCmd("capture_cancel");
                            }
                        }
                        if (ok) {
                            Diag.log("live", "取景拍照成功，通知自动传输检查");
                            WifiPage.onExternalShot();
                        }
                        setStatus(ok ? "已拍照（继续取景中；若开启实时传输会自动后台回传）" : "拍照被拒：" + cam.labApi().lastError);
                        return;
                    }
                    LumixCam.Reply r = cam.cgi("camcmd", null, "capture", null, 15000);
                    if (!r.ok()) { setStatus("拍照失败：" + r.result); return; }
                    setStatus("已拍，停流并拉取最新照片…");
                    stop(false);
                    Thread.sleep(1500);
                    if (!cam.playMode()) { setStatus("切 playmode 失败"); return; }
                    List<CamFile> list = cam.listAll(5);
                    if (list.isEmpty()) { setStatus("拍到了，但没列出新文件"); return; }
                    CamFile latest = null;
                    for (CamFile f : list) { if (!f.video) { latest = f; break; } }
                    if (latest == null) { setStatus("最新文件是视频，暂不下载"); return; }
                    cam.scanCtx = a.getApplicationContext();
                    java.io.File f = cam.download(latest, false, LumixCam.defaultDir(), null);
                    setStatus("已保存：" + f.getName());
                    toast("已保存到 Pictures/LumixHub/" + f.getName());
                } catch (Throwable t) {
                    setStatus("拍照失败：" + t);
                }
            }
        });
    }

    /** 画面已经到位：撤掉占位提示。 */
    private void hideStageHint() {
        if (stageHint != null && stageHint.getVisibility() == View.VISIBLE) {
            stageHint.setVisibility(View.GONE);
        }
    }

    private void setStatus(final String s) {
        Diag.log("live", s);
        showStatus(s);
    }

    private void showStatus(final String s) {
        final String shown = humanize(s);
        ui.post(new Runnable() {
            @Override public void run() {
                if (status != null) status.setText(shown);
                setDotTone(toneOf(shown));
            }
        });
    }

    /**
     * 把推流链路里的技术文案换成人话。
     *
     * <p>推流协议时序（stop-stream → recmode ×3 → prime → start-stream → get-lvport → DTLS 握手）
     * 沿用 0.5.44 基线；0.5.63 的 P0 链路改造只动了收包 / 解码 / 看门狗与收尾状态，
     * 显示层仍然只在这里翻译：日志照旧记原文，界面只给人话。</p>
     */
    private static String humanize(String s) {
        if (s == null || s.isEmpty()) return "";
        if (s.startsWith("正在准备取景")) return "正在准备相机…";
        if (s.startsWith("正在启动取景")) return "正在准备相机…";
        if (s.startsWith("启动失败")) return "启动失败，请点「重连」";
        if (s.startsWith("1/4")) return "正在准备相机…";
        if (s.startsWith("2/4")) return "正在连接画面…";
        if (s.startsWith("3/4")) return "正在建立画面传输…";
        if (s.startsWith("4/4")) return "正在建立加密传输…";
        if (s.startsWith("取景中 · DTLS")) return "画面已连接 · 点击画面对焦";
        if (s.startsWith("取景中 · UDP")) return "画面已连接";
        if (s.startsWith("start-stream 被拒")) return "相机暂时没响应，请点「重连」";
        if (s.startsWith("DTLS 取景失败")) return "画面连接失败，请点「重连」";
        if (s.startsWith("DTLS 接收中断")) return "画面中断，请点「重连」";
        if (s.startsWith("无法绑定本地 UDP")) return "手机端口被占用，请点「重连」";
        if (s.startsWith("没有空闲 UDP")) return "手机端口被占用，请点「重连」";
        if (s.startsWith("startstream")) return "相机拒绝了连接，请点「重连」";
        if (s.startsWith("接收失败")) return "画面中断，请点「重连」";
        if (s.startsWith("启动取景失败")) return "启动失败，请点「重连」";
        if (s.startsWith("拍照被拒")) return "拍照没成功，请再试一次";
        if (s.startsWith("拍照失败")) return "拍照失败，请再试一次";
        if (s.startsWith("切 playmode 失败")) return "相机未切换到回放模式";
        if (s.startsWith("已拍，停流")) return "已拍照，正在保存…";
        if (s.startsWith("已拍照（继续取景中")) return "已拍照";
        if (s.startsWith("老机型没有参数面板")) return "这台相机不支持参数面板";
        if (s.startsWith("触屏对焦 (")) return "已对焦到该位置";
        if (s.startsWith("正在设置 ") && s.contains(" = ")) {
            return "正在设置" + s.substring("正在设置 ".length(), s.indexOf(" = ")) + "…";
        }
        if (s.contains(" 已设为 ")) return s.substring(0, s.indexOf(" 已设为 ")) + " 已设置";
        if (s.contains(" 设置被拒")) return s.substring(0, s.indexOf(" 设置被拒")) + " 没设置成功";
        if (s.startsWith("正在开始录像")) return "正在开始录像…";
        if (s.startsWith("正在停止录像")) return "正在停止录像…";
        if (s.startsWith("开始录像被拒")) return "相机没接受录像，请再试一次";
        if (s.startsWith("停止录像被拒")) return "相机没停下录像，请再试一次";
        if (s.startsWith("开始录像")) return "已开始录像";
        if (s.startsWith("已停止录像")) return "录像已停止";
        if (s.startsWith("正在读取 LUT")) return "正在读取 LUT…";
        if (s.startsWith("LUT 读取失败")) return "这个 LUT 读不出来";
        if (s.startsWith("本机 LUT 已开启")) return "本机 LUT 已开启";
        if (s.startsWith("实时 LUT 没设置成功")) return "相机没接受实时 LUT 切换";
        if (s.startsWith("实时 LUT 切换失败")) return "实时 LUT 切换失败";
        return s;
    }

    /** 状态点颜色：绿=已连上，黄=进行中，红=失败，灰=已停止。 */
    private static int toneOf(String s) {
        if (s == null) return Ui.TONE_NEUTRAL;
        if (s.contains("失败") || s.contains("异常") || s.contains("被拒")
                || s.contains("中断") || s.contains("错误") || s.contains("没成功")
                || s.contains("没响应") || s.contains("被占用") || s.contains("没切到")) {
            return Ui.TONE_ERR;
        }
        if (s.contains("画面已连接") || s.contains("已拍照") || s.contains("已保存")
                || s.contains("已设置") || s.contains("已对焦")) return Ui.TONE_OK;
        if (s.contains("已停止")) return Ui.TONE_NEUTRAL;
        return Ui.TONE_WARN;
    }

    private void setDotTone(int tone) {
        if (statusDot == null) return;
        try {
            android.graphics.drawable.Drawable bg = statusDot.getBackground();
            if (bg instanceof android.graphics.drawable.GradientDrawable) {
                ((android.graphics.drawable.GradientDrawable) bg).setColor(Ui.toneColor(tone));
            }
        } catch (Throwable ignored) { }
    }

    private void toast(final String s) {
        ui.post(new Runnable() {
            @Override public void run() { UiDialog.snack(a, s); }
        });
    }
}
