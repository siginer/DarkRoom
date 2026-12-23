package com.fish.lumixhub;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.fish.NativeRes;
import com.fish.lumixhub.wifi.AutoTransferLedger;
import com.fish.lumixhub.wifi.CamBle;
import com.fish.lumixhub.wifi.CamFile;
import com.fish.lumixhub.wifi.CameraLine;
import com.fish.lumixhub.wifi.LumixCam;
import com.fish.lumixhub.wifi.TransferRetryPlan;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * WiFi 图传：连相机热点 → 握手（S5 明文 / 新机型加密）→ 列目录 → 下载。
 *
 * 这一版把「兼容 S5 及其他机型」做成运行时判定：先拉 ddd，按 X_CamCapability 决定握手，
 * 不写死机型。取景/自动传输在下一阶段接。
 */
public final class WifiPage {

    private static WifiPage I;

    /** 页面实例序号：真机上出现过「同一时刻两套握手日志交错」的情况，靠它一眼看出是不是两个实例。 */
    private static final java.util.concurrent.atomic.AtomicInteger INST_SEQ =
            new java.util.concurrent.atomic.AtomicInteger();
    private final int inst = INST_SEQ.incrementAndGet();
    /** 握手代次：网络闪断会连开两次自动握手，旧线程结束后不能覆盖新线程的状态。 */
    private volatile int handshakeSeq;

    private final Activity a;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    private EditText ssidEt, passEt;
    private TextView logTv, stateTv, camTv, logTitle;
    private ProgressBar statusSpinner;
    /** 状态点：状态卡与传输卡各一个，只表示状态语义色。 */
    private View statusDot, transferDot;
    /** 诊断日志分组（标签 + 卡片），整体显隐。 */
    private LinearLayout logGroup;
    /** 宽屏（≥720dp）双栏布局。 */
    private boolean wideLayout;
    /** 双栏是否成立：只看朝向（横屏才左右并排），不能看 Ui.wide()——800dp 的平板竖屏 wide 也为真。 */
    private boolean sideLayout;
    private Dialog connDialog;
    private TextView connMsg;
    private ProgressBar connSpin;
    private boolean connDialogArmed;
    /** Wi-Fi / Lab 会话是否还活着；BLE 断开不能直接把它判死 */
    private volatile boolean camAlive;
    private boolean labHint;
    /** false = 仅 BLE 遥控快门，不拉 AP / 不连 Wi-Fi */
    private volatile boolean wifiWanted;
    private boolean logExpanded;
    private TextView autoStateTv;
    private volatile boolean inBatch;
    /** 是否真的正在下载照片：只有真传输才显示「传输中」/拦开取景/进度；连接握手、建基线都不算。 */
    private volatile boolean photoTransfer;
    /** 用户点了实时取景但相机正忙（连接/读取信息）：等空闲后自动打开。 */
    private volatile boolean pendingLiveOpen;
    private volatile long pendingLiveSince;
    private final Runnable pendingLiveOpenTask = new Runnable() {
        @Override public void run() {
            if (!pendingLiveOpen || closed) return;
            if (LivePage.isOpen()) { pendingLiveOpen = false; return; }
            if (busy || inBatch || photoTransfer) {
                if (SystemClock.uptimeMillis() - pendingLiveSince > 90000L) {
                    pendingLiveOpen = false;
                    log("延迟打开实时取景超时（相机一直忙），已取消");
                    return;
                }
                ui.postDelayed(this, 500);
                return;
            }
            pendingLiveOpen = false;
            if (cam == null || !camAlive) { log("延迟打开实时取景取消：相机已断开"); return; }
            if (blockDuringTransfer("开取景")) return;
            log("相机已空闲 → 自动打开实时取景");
            LivePage.open(a, cam);
        }
    };
    /** 用户在全局进度浮层上点了「取消」：本张传完就停止本轮，别再继续怼相机。 */
    private volatile boolean cancelRequested;
    private String transferName = "";
    private int batchIndex, batchTotal;
    private Thread keepAliveThread;
    private ScrollView logScroll;
    private TextView galleryStatusTv;
    private ScrollView pageScroll;
    /** 双栏容器（Ui.panes 的返回值）：宽屏左右并排，窄屏上下堆叠。 */
    private LinearLayout panesBox;
    /** 双栏的左栏 / 右栏。 */
    private LinearLayout panesLeft, panesRight;
    /** 页面骨架的内容列：左右留白随宽窄变化。 */
    private LinearLayout pageBody;

    // 连接方式分段（0 = S9 / 新机型，1 = 老机型）
    private int connTab;
    private LinearLayout segNew, segOld, tabNewBox, tabOldBox, logCard;
    private final TextView[] segMains = new TextView[2];
    private final TextView[] segSubs = new TextView[2];

    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback callback;
    private Network bound;

    private LumixCam cam;
    private CamBle ble;
    private TextView bleStateTv;
    private LinearLayout bleList;
    private LinearLayout manualWifiCard;
    /** 新机型页的「连接时同时开 Wi-Fi」开关；null = 页面还没建好。 */
    private Ui.SwitchRow wifiSwitchRow;
    /** 程序改开关状态时别再回调监听器，否则会自己触发自己。 */
    private boolean syncingSwitch;
    private boolean hotspotConnecting;
    private boolean autoHandshake;
    /**
     * 老机型：Wi-Fi 已连、BLE 不在线时，自动补建一条"只听快门通知"的蓝牙链路。
     *
     * <p>老机型（G100D / S5 这一代）没有 Lab 的 HTTP 待传通道，唯一天然的新照片事件
     * 就是 BLE 快门结果。用户扫二维码直接连 Wi-Fi 时蓝牙从来没建过，快门事件永远不来，
     * 只能等 60 秒一次的图库兜底 —— 这正是"照片不自动传"的主因。</p>
     */
    private boolean autoBleAttach;
    private String autoBleName = "";
    /** 老机型「最近连接」列表；点一行直接重连，不必每次扫二维码。 */
    private LinearLayout recentBox;
    /** 一键重连要认的蓝牙名：扫到同名的相机就自动建链，用它取热点凭据。 */
    private String bleReconnect = "";
    /** 无感连接：本页只自动重连一次，避免反复扫描抢射频。 */
    private boolean autoRememberTried;
    /** 本轮进程里用户点过「断开连接」：别再自动重连，等下次冷启动。 */
    private static boolean autoSuppressedThisRun;
    private Ui.SwitchRow rememberRow, wifiAutoRow;
    private TextView rememberedTv, forgetBtn;
    /** 程序改无感连接开关时别再回调监听器。 */
    private boolean syncingRemember;
    private String lastSsid, lastPass;
    private boolean manualDisconnect;
    private boolean reconnecting;
    /** Wi-Fi 临时网络协商失败后的自动重试计数（上限 2 次）。 */
    private int wifiRetryCount;
    private boolean needRehandshake;
    private boolean permDialogShown;
    /** 蓝牙权限引导弹窗是否已经弹过（避免反复打扰）。 */
    private boolean blePermDialogShown;
    /** 蓝牙权限回执轮询次数。 */
    private int blePermTry;
    /** 本轮申请的蓝牙权限清单。 */
    private String[] blePermNeed;
    /** 权限补齐后要不要自动开扫：点「扫描」发起的申请为 true，进页主动申请为 false。 */
    private boolean blePermAutoScan;
    /** 「附近的设备」权限提示条：缺权限时才出现，给「重新申请 / 去设置」两个出口。 */
    private LinearLayout permWarnBox;
    private TextView permWarnTv;
    private final List<CamFile> files = new ArrayList<>();
    private volatile boolean busy;
    private volatile boolean auto = true;
    private volatile boolean closed;
    private volatile boolean autoPrimed;
    private volatile boolean autoCheckScheduled;
    /** Lab 图库兜底基线是否已建立（连接时把图库最新 N 张记进账本，兜底只取此后新拍的）。 */
    private volatile boolean autoGalleryBaselineReady;
    /** 事件兜底比对时读相机图库最新的张数。 */
    private static final int AUTO_GALLERY_N = 30;
    /**
     * 相册/取景占用相机期间到达的新照片事件。以前这种事件会被直接丢弃，
     * 用户在「相机相册」里看图的同一时刻拍照，那张照片就永远不会自动传（0.5.26 真机复现）。
     * 现在先记下，等相册/取景关闭后补查。
     */
    private volatile boolean autoEventPending;
    /** 传完一批后「尾巴检查」的连续次数：最多补两次，避免退化成常驻轮询；每次新事件清零。 */
    private volatile int tailStreak;
    private int lastNotifyPct = -1;
    /** 自动传输的已处理 / 失败计数账本（规则与单测见 AutoTransferLedger）。 */
    private final AutoTransferLedger transferLedger = new AutoTransferLedger();
    /** 收到相机端「发送到手机」通知（通道②）后置位，由下一次自动检查消费；绝不做周期轮询。 */
    private volatile boolean autoChannel2Pending;
    /** 收到 AUTO_TRANSFER_OBJ 后置位：先查官方 /media/transfer/* 队列并 transfer/notify 确认（相机拍完每帧等这个）。 */
    private volatile boolean autoObjTransferPending;
    /** 相机整体拒绝 / 进不了回放态后的冷却截止（uptimeMillis）：冷却期内不再响应自动传输事件。 */
    private volatile long autoCooldownUntil;
    /** 本轮是否因相机整体拒绝 / 进不了回放态而中止：调度层看到后停止补查。 */
    private volatile boolean autoRoundAborted;
    /** 本轮有照片单独下载失败（非相机整体拒绝）：调度层据此不做「尾巴检查」，避免短时间反复重试同一张。 */
    private volatile boolean autoBatchFailed;
    /** 当前 drain 是否由自动传输调度触发（只有自动链路才在传完后触发自动 HDR / 自动美颜）。 */
    private volatile boolean autoBatchOrigin;
    private static final long AUTO_COOLDOWN_MS = 30000L;
    /** 相机忙/拒绝后的连续中止次数：退避 4s 起步，最多连续自动重试 3 次。 */
    private int autoAbortStreak;
    private static final int AUTO_ABORT_RETRY_MAX = 3;
    /** 自动传输开关行；null = 页面还没建好。 */
    private Ui.SwitchRow autoSwitchRow;
    /** 程序改自动传输开关时别再回调监听器，否则会自己触发自己。 */
    private boolean syncingAutoSwitch;
    /** 「自动 HDR 合成」与「自动美颜」开关行；null = 还没建好。 */
    private Ui.SwitchRow autoHdrRow, autoBeautyRow;

    private WifiPage(Activity act) {
        this.a = act;
        auto = AppSettings.autoTransfer();
        this.root = new FrameLayout(act);
        this.root.setBackgroundColor(M3.BG);
        // 页面根必须自己接住触摸，否则点在空白处会穿透到下层页面
        this.root.setClickable(true);
        this.root.setFocusable(true);
    }

    public static void open(Activity act) {
        if (act == null) return;
        try {
            NativeRes.init(act);
            if (I != null && I.a == act && !I.closed) {
                // 页面只是从窗口移除，会话没有断；重新挂回同一个实例
                ViewGroup host = (ViewGroup) act.findViewById(android.R.id.content);
                if (I.root.getParent() == null) {
                    host.addView(I.root, new FrameLayout.LayoutParams(-1, -1));
                    M3.enter(I.root);
                } else {
                    I.root.bringToFront();
                }
                final WifiPage re = I;
                M3.setRotatable(re.root, new M3.Rotatable() {
                    @Override public void onRotated() { re.onRotated(); }
                });
                I.requestBlePermsOnEnter();
                return;
            }
            final WifiPage p = new WifiPage(act);
            p.build();
            I = p;
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            M3.setRotatable(p.root, new M3.Rotatable() {
                @Override public void onRotated() { p.onRotated(); }
            });
            M3.enter(p.root);
            p.tryAutoFromCurrentWifi();
            p.requestBlePermsOnEnter();
        } catch (Throwable t) {
            UiDialog.snack(act, "打开图传页失败：" + t);
        }
    }

    /**
     * App 冷启动调用：开了「记住这台设备」且存过设备时，开屏结束后自动打开连接页并重连。
     * 真正的连接动作由连接页的 tryAutoFromCurrentWifi → tryAutoRemembered 完成。
     */
    public static void autoConnectOnLaunch(final Activity act) {
        if (act == null) return;
        try {
            autoSuppressedThisRun = false;
            if (!AppSettings.rememberDevice()) return;
            final DeviceMemory.Device dev = DeviceMemory.get(act);
            if (dev == null || dev.ssid == null || dev.ssid.isEmpty()) return;
            final ViewGroup host = (ViewGroup) act.findViewById(android.R.id.content);
            if (host == null) return;
            // 开屏 1.9 秒 + 淡出：等它收了再上连接页，免得页面盖住开屏
            host.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (act.isFinishing()) return;
                        if (Build.VERSION.SDK_INT >= 17 && act.isDestroyed()) return;
                        if (WifiPage.I != null && WifiPage.I.camAlive) return;
                        if (WifiPage.isOpen()) return;
                        WifiPage.open(act);
                    } catch (Throwable t) {
                        Diag.log("wifi", "无感连接自动打开失败：" + t);
                    }
                }
            }, 2300L);
        } catch (Throwable t) {
            Diag.log("wifi", "无感连接调度失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    /** 供独立相册页复用已经握手好的相机会话。 */
    public static LumixCam currentCam() { return I == null ? null : I.cam; }

    /**
     * 后台是否正在取照片。
     *
     * <p>传输期间绝不能再往相机发快门/切模式命令：相机的 HTTP 服务是单线程的，
     * 插进来一条 capture 会被回 err_busy，反复几次就升级成 err_critical，
     * 只能关相机电源才恢复（12-02 13:12 就是这么锁死的）。</p>
     */
    public static boolean isTransferring() {
        final WifiPage p = I;
        return p != null && (p.inBatch || p.photoTransfer);
    }

    /** 只退出界面，不断会话：worker / 网络绑定 / cam 都保留，后台继续保活。 */
    public static void closePage() {
        if (I == null) return;
        I.dismissConn();
        M3.clearRotatable(I.root);
        try {
            ViewGroup p = (ViewGroup) I.root.getParent();
            if (p != null) p.removeView(I.root);
        } catch (Throwable ignored) { }
    }

    /** 用户明确点「断开」才真正结束会话。 */
    public static void disconnectSession() {
        final WifiPage p = I;
        if (p == null) return;
        I = null;
        p.closed = true;
        p.manualDisconnect = true;
        autoSuppressedThisRun = true;
        p.dismissConn();
        final LumixCam old = p.cam;
        final boolean wasAlive = p.camAlive;
        p.cam = null;
        p.camAlive = false;
        p.auto = false;
        final Runnable releaseBle = new Runnable() {
            @Override public void run() {
                try {
                    CamBle b = CamBle.get();
                    if (b != null) b.disconnect();
                    Diag.log("wifi", "交还相机：HTTP 恢复完成后断开 BLE");
                } catch (Throwable t) {
                    Diag.log("wifi", "断开 BLE 失败：" + t);
                }
            }
        };
        // 先通过仍有效的 HTTP 会话恢复拍摄态，再断 BLE/Wi-Fi；顺序反了会失去恢复通道。
        if (old != null && wasAlive) {
            new Thread(new Runnable() {
                @Override public void run() {
                    try { old.noteStreamStopped(); old.leaveLiveToShooting(); } catch (Throwable ignored) { }
                    releaseBle.run();
                    p.ui.post(new Runnable() { @Override public void run() { p.unbind(); } });
                }
            }, "lumix-disconnect-release").start();
        } else {
            releaseBle.run();
            p.unbind();
        }        CameraKeepService.stop(p.a);
        try {
            p.a.getSharedPreferences("lumix_hub_settings", Activity.MODE_PRIVATE)
                    .edit().remove("lab_token").apply();
        } catch (Throwable ignored) { }
        p.worker.shutdownNow();
        M3.clearRotatable(p.root);
        try {
            ViewGroup vp = (ViewGroup) p.root.getParent();
            if (vp != null) vp.removeView(p.root);
        } catch (Throwable ignored) { }
    }

    // ---------------- 界面 ----------------

    private void build() {
        // 页面骨架：顶栏（返回 + 标题 + 动作）+ 可滚动内容列
        Ui.Scaffold sc = Ui.scaffold(a, "相机连接", new Runnable() {
            @Override public void run() { closePage(); }
        });
        sc.bar.addText("日志", new View.OnClickListener() {
            @Override public void onClick(View v) { toggleLog(); }
        });
        sc.bar.addIcon(M3Icon.INFO, new View.OnClickListener() {
            @Override public void onClick(View v) { showHelp(); }
        });
        pageScroll = sc.scroll;
        pageBody = sc.body;
        wideLayout = Ui.wide(a);
        // 诊断日志默认关闭：关闭时整个日志分组不显示、也不往页内追加；到「设置 → 诊断」开启后才出现
        logExpanded = wideLayout && AppSettings.diagLog();

        wifiWanted = AppSettings.wifiOnConnect();

        // ① 状态总览：横跨整宽的「状态点 + 一句话」，唯一的「断开」入口
        sc.add(group("状态", buildStatusCard(), true));

        // ② 连接相机（左栏）：机型分段 + 公共的蓝牙扫描
        LinearLayout leftCol = Ui.vbox(a);
        leftCol.addView(group("连接相机", buildConnCard(), false));
        leftCol.addView(group("无感连接", buildSeamlessCard(), false));

        // ③ 拍摄与传输 + ④ 诊断日志（右栏）：宽屏左右并排，窄屏自动上下堆叠
        LinearLayout rightCol = Ui.vbox(a);
        rightCol.addView(group("拍摄与传输", buildShootCard(), false));
        logGroup = group("诊断日志", buildLogCard(), false);
        rightCol.addView(logGroup);
        applyLogVisibility();

        panesLeft = leftCol;
        panesRight = rightCol;
        // ★ 不用 Ui.panes：它内部按 Ui.wide() 决定并排，而主力平板竖屏就有 800dp，
        //   竖屏会变成左右两栏把内容切一半。这里自己建容器，按朝向摆。
        panesBox = Ui.vbox(a);
        panesBox.addView(leftCol, new LinearLayout.LayoutParams(-1, -2));
        panesBox.addView(rightCol, new LinearLayout.LayoutParams(-1, -2));
        applyPanes(Ui.sideMode(a));
        sc.add(panesBox);

        selectTab(0);
        renderRecentCams();
        renderRemembered();

        root.addView(sc.root, new FrameLayout.LayoutParams(-1, -1));

        // 传输进度卡已改成全局浮层（TransferHud），挂在 Activity content 上，
        // 这样退到工作台 / 相册 / LUT 时依然看得到进度。
        // 原先进度条只长在本页 root 里，一离开这一页就整块消失 ——「看不到进度条」就是这么来的。

        cm = (ConnectivityManager) a.getSystemService(Context.CONNECTIVITY_SERVICE);
        log(M3.BRAND + " 0.5.65 · 拍摄与手动传输 · 页面实例 #" + inst);
        log("目标 " + LumixCam.DEFAULT_IP + " · 相机握手");
        if (!hasAllFiles()) log("[注意] 未授予「所有文件访问」，下载可能写不进 Pictures/LumixHub");

        // 进页时 EditText 可能抢焦点，ScrollView 会自己滚到输入框；强制回到顶部
        passEt.clearFocus();
        ssidEt.clearFocus();
        stateTv.setFocusableInTouchMode(true);
        stateTv.requestFocus();
        sc.scroll.post(new Runnable() { @Override public void run() { sc.scroll.scrollTo(0, 0); } });
        sc.scroll.postDelayed(new Runnable() { @Override public void run() { sc.scroll.scrollTo(0, 0); } }, 600);


        // 自动传输只由 BLE 快门事件触发；不要周期轮询 /media/transfer/count，
        // 实测该接口本身会把相机从 rec 切到 play，5 秒一次会把拍摄模式踢掉。
    }

    /**
     * 屏幕转了：按新方向就地重排，状态一律不动。
     *
     * <p>这里只调布局参数，不重建视图树：已扫到的相机列表、当前连接状态、
     * 正在进行的连接 / 扫描、日志缓冲、日志区展开开关都还在原视图里，
     * 一旦重建就全丢了。</p>
     */
    private void onRotated() {
        try {
            if (closed) return;
            if (root == null || root.getParent() == null) return;
            if (root.isInLayout()) {        // 正在布局中：排队，别让 requestLayout 被吞掉
                root.post(new Runnable() {
                    @Override public void run() { relayoutForRotation(); }
                });
                return;
            }
            relayoutForRotation();
        } catch (Throwable t) {
            Diag.log("wifi", "旋转重排失败：" + t);
        }
    }

    /** 双栏容器按朝向摆：横屏左栏吃剩余宽度 + 右栏固定宽度（Ui.rightColumnWidth），竖屏上下堆叠。 */
    private void applyPanes(boolean side) {
        sideLayout = side;
        if (panesBox == null) return;
        panesBox.setOrientation(side ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        panesBox.setGravity(Gravity.TOP);
        if (panesLeft != null) {
            panesLeft.setLayoutParams(side
                    ? new LinearLayout.LayoutParams(0, -2, 1f)
                    : new LinearLayout.LayoutParams(-1, -2));
        }
        if (panesRight != null) {
            if (side) {
                // 右栏宽度与人像 / 专业调色 / HDR / 取景 / 灯光统一（30%，夹 320–420dp）
                panesRight.setLayoutParams(Ui.lpMargin(a, Ui.rightColumnWidth(a), -2, Ui.S4, 0, 0, 0));
            } else {
                panesRight.setLayoutParams(Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
            }
        }
    }

    /** 按新方向重排：双栏 / 单栏、内容留白、日志区高度。 */
    private void relayoutForRotation() {
        try {
            if (root == null || root.getParent() == null) return;
            final boolean wide = Ui.wide(a);
            wideLayout = wide;

            // 双栏容器：横屏左右并排，竖屏上下堆叠
            applyPanes(Ui.sideMode(a));

            // 内容列左右留白：宽屏 S6，窄屏 S4
            if (pageBody != null) {
                int pad = Ui.dp(a, wide ? Ui.S6 : Ui.S4);
                pageBody.setPadding(pad, Ui.dp(a, Ui.S2), pad, Ui.dp(a, Ui.S7));
            }

            // 日志区高度：宽屏 320dp，窄屏 200dp
            if (logScroll != null) {
                ViewGroup.LayoutParams lp = logScroll.getLayoutParams();
                if (lp != null && lp.height > 0) {
                    lp.height = Ui.dp(a, wide ? 320 : 200);
                    logScroll.setLayoutParams(lp);
                }
            }

            // 展开 / 收起状态照旧
            applyLogVisibility();
            root.requestLayout();
        } catch (Throwable t) {
            Diag.log("wifi", "旋转重排失败：" + t);
        }
    }

    /** 分组：分组标签 + 内容（首个分组不额外留白）。 */
    private LinearLayout group(String title, View content, boolean first) {
        LinearLayout box = Ui.vbox(a);
        TextView t = Ui.label(a, title);
        LinearLayout.LayoutParams tlp = Ui.lp(-1, -2);
        tlp.topMargin = Ui.dp(a, first ? 0 : Ui.S6);
        tlp.bottomMargin = Ui.dp(a, Ui.S3);
        box.addView(t, tlp);
        box.addView(content, Ui.lp(-1, -2));
        return box;
    }

    /** ① 状态卡：状态点 + 一句话，下面是相机型号与蓝牙状态，末尾是唯一的「断开」入口。 */
    private LinearLayout buildStatusCard() {
        LinearLayout card = Ui.card(a);

        LinearLayout row = Ui.hbox(a);
        FrameLayout ic = Ui.iconCircle(a, M3.SURFACE_CONTAINER_HIGHEST, M3.ON_SURFACE, M3Icon.CAMERA, 44);
        row.addView(ic, Ui.lpMargin(a, Ui.dp(a, 44), Ui.dp(a, 44), 0, 0, Ui.S4, 0));

        LinearLayout col = Ui.vbox(a);

        LinearLayout line = Ui.hbox(a);
        statusDot = Ui.dot(a, Ui.TONE_NEUTRAL, 10);
        line.addView(statusDot, Ui.lpMargin(a, Ui.dp(a, 10), Ui.dp(a, 10), 0, 0, Ui.S2, 0));
        statusSpinner = new ProgressBar(a, null, android.R.attr.progressBarStyleSmall);
        statusSpinner.setIndeterminate(true);
        statusSpinner.setVisibility(View.GONE);
        try {
            statusSpinner.setIndeterminateTintList(ColorStateList.valueOf(M3.PRIMARY));
        } catch (Throwable ignored) { }
        line.addView(statusSpinner, Ui.lpMargin(a, Ui.dp(a, 16), Ui.dp(a, 16), 0, 0, Ui.S2, 0));
        stateTv = Ui.h3(a, "未连接相机");
        stateTv.setMaxLines(2);
        stateTv.setEllipsize(TextUtils.TruncateAt.END);
        line.addView(stateTv, Ui.lp(0, -2, 1));
        col.addView(line, Ui.lp(-1, -2));

        camTv = Ui.text(a, auto ? "连接后拍完自动下载新照片（也可进相机相册手动下）" : "连接后手动下载照片", 13, M3.ON_SURFACE_VARIANT, false);
        camTv.setMaxLines(2);
        camTv.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(camTv, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        bleStateTv = Ui.caption(a, "蓝牙未连接 · 点扫描查找相机");
        bleStateTv.setMaxLines(2);
        bleStateTv.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(bleStateTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));

        row.addView(col, Ui.lp(0, -2, 1));
        card.addView(row, Ui.lp(-1, -2));

        card.addView(Ui.hairline(a), Ui.lpMargin(a, -1, Math.max(1, Ui.dp(a, 1)), 0, Ui.S3, 0, Ui.S3));

        TextView dis = Ui.button(a, "断开连接", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) {
                manualDisconnect = true;
                unbind();
                disconnectSession();
                log("已断开（会话与进程网络已解绑）");
            }
        });
        LinearLayout disRow = Ui.hbox(a);
        disRow.setGravity(Gravity.END);
        disRow.addView(dis, Ui.lp(-2, Ui.dp(a, Ui.TOUCH)));
        card.addView(disRow, Ui.lp(-1, -2));
        return card;
    }

    /** ② 连接相机卡：新 / 老机型分段 + 公共的蓝牙扫描区。 */
    private LinearLayout buildConnCard() {
        LinearLayout card = Ui.card(a);

        // 机型分段：新机型 / 老机型
        LinearLayout seg = Ui.hbox(a);
        seg.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_LOW, Ui.R_M));
        seg.setPadding(Ui.dp(a, 3), Ui.dp(a, 3), Ui.dp(a, 3), Ui.dp(a, 3));
        segNew = segItem("新机型", "蓝牙直连", 0);
        segOld = segItem("老机型", "扫码 / 手动 Wi-Fi", 1);
        seg.addView(segNew, Ui.lp(0, -2, 1));
        LinearLayout.LayoutParams segOldLp = Ui.lp(0, -2, 1);
        segOldLp.leftMargin = Ui.dp(a, Ui.S1);
        seg.addView(segOld, segOldLp);
        card.addView(seg, Ui.lp(-1, -2));

        // 公共区：扫描附近相机（新老机型都要用；老机型只是扫到后还要补一步热点连接）
        TextView scanTip = Ui.body(a,
                "打开相机蓝牙，点「扫描附近相机」并选中你的机型。"
              + "新机型扫到即自动建连；老机型扫到后再连相机热点。");
        scanTip.setLineSpacing(Ui.dp(a, 3), 1.15f);
        card.addView(scanTip, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));

        // 权限说明：进本页就会申请蓝牙权限，别让用户以为应用压根不扫蓝牙。
        TextView permTip = Ui.caption(a, "进入本页会申请蓝牙权限；被拒绝后可在下方重新申请。");
        card.addView(permTip, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // 全屏唯一的主操作
        TextView scanBtn = Ui.button(a, "扫描附近相机", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { scanBle(); }
        });
        card.addView(scanBtn, Ui.lpMargin(a, -1, Ui.dp(a, 48), 0, Ui.S4, 0, 0));

        // 权限没拿到时的引导条：给「重新申请」和「去设置」两个出口，别只在日志里写一行。
        permWarnBox = Ui.vbox(a);
        permWarnBox.setVisibility(View.GONE);
        permWarnTv = Ui.caption(a, "未获得蓝牙权限，扫描不到相机。");
        permWarnBox.addView(permWarnTv, Ui.lp(-1, -2));
        LinearLayout permBtns = Ui.hbox(a);
        TextView permAgain = Ui.button(a, "重新申请", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { ensureBlePerms(); }
        });
        TextView permSet = Ui.button(a, "去设置", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { openAppSettings(); }
        });
        permBtns.addView(permAgain, Ui.lp(0, Ui.dp(a, Ui.TOUCH), 1));
        LinearLayout.LayoutParams permSetLp = Ui.lp(0, Ui.dp(a, Ui.TOUCH), 1);
        permSetLp.leftMargin = Ui.dp(a, Ui.S2);
        permBtns.addView(permSet, permSetLp);
        permWarnBox.addView(permBtns, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        card.addView(permWarnBox, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        // 扫到的设备行
        bleList = Ui.vbox(a);
        card.addView(bleList, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        card.addView(Ui.hairline(a), Ui.lpMargin(a, -1, Math.max(1, Ui.dp(a, 1)), 0, Ui.S4, 0, 0));

        // Tab 0：S9 / 新机型（扫描在上方公共区，这里只剩 Wi-Fi 开关）
        tabNewBox = Ui.vbox(a);
        TextView nTip = Ui.caption(a, "首次配对需在相机上确认；之后扫到即自动建连。"
              + "开着 Wi-Fi 时相机会拉起热点，手机会弹系统连接框，点「连接」即可。");
        nTip.setLineSpacing(Ui.dp(a, 2), 1.15f);
        tabNewBox.addView(nTip, Ui.lp(-1, -2));
        wifiSwitchRow = new Ui.SwitchRow(a, "连接时同时开 Wi-Fi",
                "关掉后只走蓝牙遥控快门：不拉相机热点、不传图、不取景",
                AppSettings.wifiOnConnect(), new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        if (syncingSwitch) return;
                        AppSettings.setWifiOnConnect(v);
                        onWifiSwitch(v);
                    }
                });
        tabNewBox.addView(wifiSwitchRow.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        card.addView(tabNewBox, Ui.lp(-1, -2));

        // Tab 1：老机型（扫码 / 手动 Wi-Fi）
        tabOldBox = Ui.vbox(a);
        manualWifiCard = tabOldBox;

        // 最近连接：连过一次的相机记在这里，点一下直接重连，省掉每次扫二维码。
        recentBox = Ui.vbox(a);
        recentBox.setVisibility(View.GONE);
        tabOldBox.addView(recentBox, Ui.lp(-1, -2));

        TextView oTip = Ui.caption(a, "连过一次会被记住，下次点「最近连接」直连。");
        oTip.setLineSpacing(Ui.dp(a, 2), 1.15f);
        tabOldBox.addView(oTip, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        TextView qrBtn = Ui.button(a, "扫相机 Wi-Fi 二维码", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { QrScanPage.open(a); }
        });
        tabOldBox.addView(qrBtn, Ui.lp(-1, Ui.dp(a, 48)));

        tabOldBox.addView(label("SSID"));
        ssidEt = input("相机屏幕上的 SSID", false);
        tabOldBox.addView(ssidEt);
        tabOldBox.addView(label("密码"));
        passEt = input("相机屏幕上的密码", true);
        tabOldBox.addView(passEt);

        TextView connBtn = Ui.button(a, "连接热点", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { connect(); }
        });
        tabOldBox.addView(connBtn, Ui.lpMargin(a, -1, Ui.dp(a, 48), 0, Ui.S4, 0, 0));
        card.addView(tabOldBox, Ui.lp(-1, -2));
        return card;
    }

    // ---------------- 无感连接 ----------------

    /** 无感连接：没有连在相机热点上时，用记住的设备自动重连（页面打开后最多试一次）。 */
    private void tryAutoRemembered() {
        if (closed || camAlive || busy || hotspotConnecting || manualDisconnect) return;
        if (!wifiWanted || autoRememberTried || autoSuppressedThisRun) return;
        if (!AppSettings.rememberDevice()) return;
        DeviceMemory.Device dev = DeviceMemory.get(a);
        if (dev == null || dev.ssid == null || dev.ssid.isEmpty()) return;
        autoRememberTried = true;
        log("无感连接：已记住设备 " + dev.ssid + "，自动重连…");
        state("无感连接：正在自动连接 " + dev.ssid + " …");
        reconnectSaved(dev.ssid, dev.pass, dev.ble, false);
    }

    /** 无感连接：握手成功后记住这台相机（「记住这台设备」打开时才写）。 */
    private void rememberConnectedDevice(final LumixCam c) {
        try {
            if (c == null || !AppSettings.rememberDevice()) return;
            String ssid = lastSsid == null ? "" : lastSsid.trim();
            if (ssid.isEmpty()) return;
            String pass = lastPass == null ? "" : lastPass;
            String bleName = ble != null && ble.camName != null ? ble.camName : "";
            if (!DeviceMemory.save(a, ssid, pass, bleName, c.model, c.lab)) return;
            if (AppSettings.wifiAutoJoin()) {
                int st = DeviceMemory.applySuggestion(a, true);
                log("无感连接：已记住 " + ssid + " · 系统 Wi-Fi 自动连接 → " + DeviceMemory.statusMessage(st));
            } else {
                log("无感连接：已记住 " + ssid + "（下次打开 App 自动连接）");
            }
            ui.post(new Runnable() { @Override public void run() { renderRemembered(); } });
        } catch (Throwable t) {
            log("无感连接：记住设备失败：" + t.getMessage());
        }
    }

    /** 无感连接卡：记住设备 + 系统 Wi-Fi 自动连接 + 已记住的设备。 */
    private LinearLayout buildSeamlessCard() {
        LinearLayout card = Ui.card(a);
        if (!AppSettings.rememberDevice() && AppSettings.wifiAutoJoin()) {
            AppSettings.setWifiAutoJoin(false);
            try { DeviceMemory.applySuggestion(a, false); } catch (Throwable ignored) { }
        }
        rememberRow = new Ui.SwitchRow(a, "记住这台设备",
                "记住这台相机，下次打开自动重连",
                AppSettings.rememberDevice(), new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) { onRememberToggle(v); }
                });
        card.addView(rememberRow.view, Ui.lp(-1, -2));
        card.addView(Ui.hairline(a), Ui.lpMargin(a, -1, Math.max(1, Ui.dp(a, 1)), 0, Ui.S2, 0, Ui.S2));
        wifiAutoRow = new Ui.SwitchRow(a, "Wi-Fi 自动连接",
                "热点出现时自动连上；关闭后仍由系统弹框确认",
                AppSettings.wifiAutoJoin(), new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) { if (!syncingRemember) onWifiAutoToggle(v); }
                });
        card.addView(wifiAutoRow.view, Ui.lp(-1, -2));
        rememberedTv = Ui.caption(a, "");
        rememberedTv.setLineSpacing(Ui.dp(a, 2), 1.15f);
        card.addView(rememberedTv, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        forgetBtn = Ui.button(a, "忘记这台设备", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { forgetRememberedDevice(); }
        });
        LinearLayout fr = Ui.hbox(a);
        fr.setGravity(Gravity.END);
        fr.addView(forgetBtn, Ui.lp(-2, Ui.dp(a, Ui.TOUCH)));
        card.addView(fr, Ui.lp(-1, -2));
        return card;
    }

    private void onRememberToggle(boolean on) {
        if (syncingRemember) return;
        AppSettings.setRememberDevice(on);
        log("无感连接：记住设备 → " + (on ? "开" : "关"));
        if (!on) {
            DeviceMemory.clear(a);
            AppSettings.setWifiAutoJoin(false);
            syncRememberSwitch(wifiAutoRow, false);
            tip("已关闭无感连接，并清除了记住的设备");
            renderRemembered();
            return;
        }
        if (camAlive && cam != null) {
            rememberConnectedDevice(cam);
            tip("已记住当前相机");
        } else if (DeviceMemory.get(a) == null) {
            tip("已开启：下次连上相机会自动记住");
        }
        renderRemembered();
    }

    private void onWifiAutoToggle(boolean on) {
        if (syncingRemember) return;
        log("无感连接：Wi-Fi 自动连接 → " + (on ? "开" : "关"));
        if (!on) {
            AppSettings.setWifiAutoJoin(false);
            try { DeviceMemory.applySuggestion(a, false); } catch (Throwable ignored) { }
            tip("已关闭系统 Wi-Fi 自动连接");
            renderRemembered();
            return;
        }
        if (!AppSettings.rememberDevice()) {
            syncRememberSwitch(wifiAutoRow, false);
            tip("请先开启「记住这台设备」");
            return;
        }
        AppSettings.setWifiAutoJoin(true);
        if (DeviceMemory.get(a) == null) {
            tip("连接一次相机后会自动加入系统 Wi-Fi 自动连接");
            renderRemembered();
            return;
        }
        if (!ensureNearbyWifiPerm()) return;
        applyWifiSuggestionNow();
    }

    /** 把记住的相机热点加入系统 Wi-Fi 自动连接，并把结果告诉用户。 */
    private void applyWifiSuggestionNow() {
        int st = DeviceMemory.applySuggestion(a, true);
        log("无感连接：系统 Wi-Fi 自动连接 → " + DeviceMemory.statusMessage(st));
        tip(DeviceMemory.statusMessage(st));
        renderRemembered();
    }

    /** Android 13+ 加 Wi-Fi 建议需要「附近的设备」权限；没授就先申请，授权后回调 2003 继续。 */
    private boolean ensureNearbyWifiPerm() {
        if (Build.VERSION.SDK_INT < 33) return true;
        try {
            if (a.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES)
                    == PackageManager.PERMISSION_GRANTED) return true;
            a.requestPermissions(new String[]{Manifest.permission.NEARBY_WIFI_DEVICES}, 2003);
            log("无感连接：申请「附近的设备」权限，用于加入系统 Wi-Fi 自动连接");
        } catch (Throwable t) {
            log("无感连接：申请附近设备权限失败：" + t);
        }
        return false;
    }

    private void syncRememberSwitch(Ui.SwitchRow row, boolean on) {
        if (row == null || row.sw == null) return;
        if (row.sw.isChecked() == on) return;
        syncingRemember = true;
        try { row.sw.setChecked(on); } catch (Throwable ignored) { }
        finally { syncingRemember = false; }
    }

    private void tip(String s) {
        try { UiDialog.snack(a, s); } catch (Throwable ignored) { }
    }

    private void renderRemembered() {
        ui.post(new Runnable() {
            @Override public void run() {
                if (closed || rememberedTv == null) return;
                try {
                    DeviceMemory.Device d = DeviceMemory.get(a);
                    if (forgetBtn != null) forgetBtn.setVisibility(d == null ? View.GONE : View.VISIBLE);
                    if (!AppSettings.rememberDevice()) {
                        rememberedTv.setText("未开启：开启并连上相机后，下次打开 App 会自动连接。");
                        return;
                    }
                    if (d == null || d.ssid == null || d.ssid.isEmpty()) {
                        rememberedTv.setText("暂无已记住的设备：连接相机后会自动记住。");
                        return;
                    }
                    String when = d.ts > 0
                            ? " · " + new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date(d.ts))
                            : "";
                    String wifi = "";
                    if (AppSettings.wifiAutoJoin()) {
                        wifi = DeviceMemory.suggestionActive(a)
                                ? " · 系统 Wi-Fi 自动连接已生效"
                                : " · 系统 Wi-Fi 自动连接未生效（点开关重试）";
                    }
                    rememberedTv.setText("已记住：" + d.ssid + when + wifi);
                } catch (Throwable ignored) { }
            }
        });
    }

    private void forgetRememberedDevice() {
        DeviceMemory.clear(a);
        AppSettings.setWifiAutoJoin(false);
        syncRememberSwitch(wifiAutoRow, false);
        log("无感连接：已忘记设备");
        tip("已忘记这台设备");
        renderRemembered();
    }

    /** ③ 拍摄与传输卡：状态点 + 一句话，下面是相册 / 取景入口。 */
    private LinearLayout buildShootCard() {
        LinearLayout card = Ui.card(a);

        LinearLayout line = Ui.hbox(a);
        transferDot = Ui.dot(a, Ui.TONE_NEUTRAL, 10);
        line.addView(transferDot, Ui.lpMargin(a, Ui.dp(a, 10), Ui.dp(a, 10), 0, 0, Ui.S2, 0));
        autoStateTv = Ui.body(a, auto ? "自动传输已开启 · 连接相机后生效" : "手动模式：照片不会自动下载");
        autoStateTv.setMaxLines(2);
        autoStateTv.setEllipsize(TextUtils.TruncateAt.END);
        line.addView(autoStateTv, Ui.lp(0, -2, 1));
        card.addView(line, Ui.lp(-1, -2));

        autoSwitchRow = new Ui.SwitchRow(a, "自动传输新照片",
                "相机拍完自动下载（JPG / HEIF）；RAW 请手动选",
                AppSettings.autoTransfer(), new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        if (syncingAutoSwitch) return;
                        onAutoSwitch(v);
                    }
                });
        card.addView(autoSwitchRow.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        TextView autoTip = Ui.caption(a,
                "机身按快门 / 取景拍照自动回传；连拍等整组拍完再传。"
                + "没收到通知可点「同步新照片」补传。");
        autoTip.setLineSpacing(Ui.dp(a, 2), 1.15f);
        card.addView(autoTip, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        boolean hdrAuto = false, beautyAuto = false;
        try { hdrAuto = com.fish.lumixhdr.HdrBoot.isAutoMerge(a); } catch (Throwable ignored) { }
        try { beautyAuto = com.fish.lumixhdr.BeautyAuto.isEnabled(a); } catch (Throwable ignored) { }
        autoHdrRow = new Ui.SwitchRow(a, "自动 HDR 合成（包围曝光）",
                "包围曝光整组传到手机后自动合成 -HDR.jpg（与 HDR 页「自动合成」同步）",
                hdrAuto, new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        try { com.fish.lumixhdr.HdrBoot.setAutoMerge(a, v); } catch (Throwable ignored) { }
                        log("自动处理：自动 HDR 合成 → " + (v ? "开" : "关"));
                        if (v) {
                            try { com.fish.lumixhdr.HdrBoot.onTransferTick(a.getApplicationContext()); } catch (Throwable ignored) { }
                        }
                    }
                });
        card.addView(autoHdrRow.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        autoBeautyRow = new Ui.SwitchRow(a, "自动美颜（人像）",
                "传回的人像自动美颜并另存「-美化.jpg」，无脸跳过",
                beautyAuto, new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        try { com.fish.lumixhdr.BeautyAuto.setEnabled(a, v); } catch (Throwable ignored) { }
                        log("自动处理：自动美颜 → " + (v ? "开" : "关"));
                    }
                });
        card.addView(autoBeautyRow.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        galleryStatusTv = Ui.caption(a, "未连接相机");
        card.addView(galleryStatusTv, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        LinearLayout album = Ui.row(a, M3Icon.PHOTO, "相机相册", "浏览并勾选照片手动下载",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (cam == null) { log("先在「连接相机」完成握手，再打开相册"); return; }
                // 相册会读 gallery/count + gallery/info，传输中打过去相机回 err_busy，别自找。
                if (blockDuringTransfer("开相册")) return;
                CameraFilesPage.open(a);
            }
        });
        card.addView(album, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));

        LinearLayout syncNow = Ui.row(a, M3Icon.REFRESH, "同步新照片",
                "比对相机相册，补传遗漏的新照片（会短暂进入回放）",
                new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (cam == null || !camAlive) { log("先在「连接相机」完成握手，再同步新照片"); return; }
                if (blockDuringTransfer("同步新照片")) return;
                syncFromGallery();
            }
        });
        card.addView(syncNow, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        LinearLayout live = Ui.row(a, M3Icon.CAMERA, "实时取景", "打开相机的实时画面",
                new View.OnClickListener() {
            @Override public void onClick(View v) { setCameraMode(2); }
        });
        card.addView(live, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        return card;
    }

    /** ④ 诊断日志卡：等宽字体 + 次级文字，默认收起（宽屏默认展开）。 */
    private LinearLayout buildLogCard() {
        LinearLayout card = Ui.card(a);

        LinearLayout head = Ui.hbox(a);
        logTitle = Ui.h3(a, "诊断日志");
        logTitle.setClickable(true);
        logTitle.setFocusable(true);
        logTitle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleLog(); }
        });
        head.addView(logTitle, Ui.lp(0, -2, 1));
        TextView copyLogBtn = Ui.button(a, "复制日志", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { copyLog(); }
        });
        head.addView(copyLogBtn, Ui.lp(-2, Ui.dp(a, Ui.TOUCH)));
        card.addView(head, Ui.lp(-1, -2));

        logTv = new TextView(a);
        logTv.setTextColor(M3.ON_SURFACE_VARIANT);
        logTv.setTextSize(11f);
        logTv.setTypeface(Typeface.MONOSPACE);
        logTv.setLineSpacing(0, 1.25f);
        logTv.setTextIsSelectable(true);
        logTv.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2));
        logTv.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_LOWEST, Ui.R_M));
        logScroll = new ScrollView(a);
        logScroll.setVerticalScrollBarEnabled(false);
        logScroll.addView(logTv, new ScrollView.LayoutParams(-1, -2));
        card.addView(logScroll, Ui.lpMargin(a, -1, Ui.dp(a, wideLayout ? 320 : 200), 0, Ui.S3, 0, 0));

        logCard = card;
        return card;
    }

    /** 顶栏「?」：连接说明（走暗色 UiDialog，不再弹系统浅色对话框）。 */
    private void showHelp() {
        UiDialog.info(a, "相机连接 · 说明",
                "1. 新机型：打开相机蓝牙，点「扫描附近相机」并选择相机，自动建连。\n"
              + "2. 老机型：点「扫相机 Wi-Fi 二维码」，或手动填写相机屏幕上显示的 SSID / 密码后连接热点。\n"
              + "3. 连上后可在「拍摄与传输」里打开相机相册、进入实时取景。\n\n"
              + "相机同时只允许一个控制端；换手机前先在相机上退出旧连接。");
    }

    private LinearLayout segItem(String main, String sub, final int idx) {
        LinearLayout box = Ui.vbox(a);
        box.setGravity(Gravity.CENTER);
        box.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2));
        box.setClickable(true);
        box.setFocusable(true);
        box.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { selectTab(idx); }
        });
        TextView m = Ui.text(a, main, 14, M3.ON_SURFACE_VARIANT, true);
        m.setGravity(Gravity.CENTER);
        m.setSingleLine(true);
        box.addView(m, Ui.lp(-1, -2));
        TextView s = Ui.text(a, sub, 11, M3.TEXT_3, false);
        s.setGravity(Gravity.CENTER);
        s.setSingleLine(true);
        box.addView(s, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        segMains[idx] = m;
        segSubs[idx] = s;
        return box;
    }

    /** 切换「S9 / 新机型」与「老机型」两段；同一时间只显示一组操作。 */
    private void selectTab(int idx) {
        connTab = idx;
        boolean isNew = idx == 0;
        if (segNew != null) segNew.setBackground(isNew ? M3.rounded(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_S) : null);
        if (segOld != null) segOld.setBackground(isNew ? null : M3.rounded(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_S));
        if (segMains[0] != null) {
            segMains[0].setTextColor(isNew ? M3.ON_SURFACE : M3.ON_SURFACE_VARIANT);
            segMains[0].setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        }
        if (segSubs[0] != null) segSubs[0].setTextColor(isNew ? M3.ON_SURFACE_VARIANT : M3.TEXT_3);
        if (segMains[1] != null) {
            segMains[1].setTextColor(isNew ? M3.ON_SURFACE_VARIANT : M3.ON_SURFACE);
            segMains[1].setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        }
        if (segSubs[1] != null) segSubs[1].setTextColor(isNew ? M3.TEXT_3 : M3.ON_SURFACE_VARIANT);
        if (tabNewBox != null) tabNewBox.setVisibility(isNew ? View.VISIBLE : View.GONE);
        if (tabOldBox != null) tabOldBox.setVisibility(isNew ? View.GONE : View.VISIBLE);
    }

    private TextView label(String s) {
        TextView t = Ui.label(a, s);
        t.setPadding(0, Ui.dp(a, Ui.S4), 0, Ui.dp(a, Ui.S2));
        return t;
    }

    private EditText input(String hint, boolean password) {
        EditText e = new EditText(a);
        e.setHint(hint);
        e.setHintTextColor(M3.TEXT_3);
        e.setTextColor(M3.ON_SURFACE);
        e.setTextSize(15);
        e.setSingleLine(true);
        e.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | (password ? android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD : 0));
        e.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_M));
        e.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3));
        e.setMinHeight(Ui.dp(a, Ui.TOUCH));
        return e;
    }

    // ---------------- 扫码回填 ----------------

    /** QrScanPage 识别成功后回调：填字段并直接连热点。 */
    public static void acceptQr(String ssid, String pass, String raw) {
        if (I == null) return;
        final String s = ssid == null ? "" : ssid;
        final String p = pass == null ? "" : pass;
        I.selectTab(1);
        I.ssidEt.setText(s);
        I.passEt.setText(p);
        if (I.pageScroll != null) {
            I.pageScroll.post(new Runnable() {
                @Override public void run() { I.pageScroll.scrollTo(0, 0); }
            });
        }
        I.log("扫码原文：" + raw);
        I.log("已填入 SSID " + s + (p.isEmpty() ? "（开放网络）" : "，密码已填"));
        I.autoHandshake = true;
        I.connectHotspot(s, p);
    }

    // ---------------- 热点 ----------------

    private void connect() {
        connectHotspot(ssidEt.getText().toString().trim(), passEt.getText().toString());
    }

    private void connectHotspot(String ssidIn, String passIn) { connectHotspot(ssidIn, passIn, false); }

    private void connectHotspot(String ssidIn, String passIn, boolean isRetry) {
        final String ssid = ssidIn == null ? "" : ssidIn;
        final String pass = passIn == null ? "" : passIn;
        lastSsid = ssid;
        lastPass = pass;
        if (!isRetry) { manualDisconnect = false; wifiRetryCount = 0; }
        if (ssid.isEmpty()) { log("SSID 不能为空"); return; }
        if (pass.length() > 0 && pass.length() < 8) {
            log("密码少于 8 位；若相机热点无密码/特殊加密，请到系统 WLAN 手动连接。");
            return;
        }

        unbind();
        try {
            WifiNetworkSpecifier.Builder sb = new WifiNetworkSpecifier.Builder().setSsid(ssid);
            if (!pass.isEmpty()) sb.setWpa2Passphrase(pass);
            WifiNetworkSpecifier spec = sb.build();
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(spec).build();

            hotspotConnecting = true;
            armConn();
            connState("正在连接相机 Wi-Fi：" + ssid + " …");
            state("正在连接 " + ssid + " …（系统弹框请点允许）");
            log("requestNetwork " + ssid);

            callback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(final Network network) {
                    bound = network;
                    final boolean ok = cm.bindProcessToNetwork(network);
                    final android.net.LinkProperties lp = cm.getLinkProperties(network);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            hotspotConnecting = false;
                            wifiRetryCount = 0;
                            connState("Wi-Fi 已连接，准备握手…");
                            state("已连接 " + ssid + " · 进程已绑定相机网络");
                            log("onAvailable bind=" + ok);
                            if (lp != null) {
                                log("本机地址 " + lp.getLinkAddresses() + " 路由 " + lp.getRoutes());
                            }
                            labHint = resolveLabHint(ssid);
                            log("热点已连上，自动握手（不依赖 BLE）… lab=" + labHint);
                            autoHandshake = false;
                            needRehandshake = false;
                            if (cam == null || !camAlive) {
                                ui.postDelayed(new Runnable() {
                                    @Override public void run() { connectCamera(); }
                                }, 1200);
                            }
                        }
                    });
                }
                @Override public void onUnavailable() {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            hotspotConnecting = false;
                            autoHandshake = false;
                            // 相机 AP 起得慢 + 系统临时网络协商失败很常见，静默重试两次，
                            // 否则用户看到"连接失败"就只能自己再点一遍扫描（0.5.26 实测）。
                            if (!manualDisconnect && !closed && !reconnecting
                                    && lastSsid != null && !lastSsid.isEmpty()
                                    && wifiRetryCount < 2) {
                                wifiRetryCount++;
                                final int n = wifiRetryCount;
                                connState("连接未成功，正在自动重试 " + n + "/2 …");
                                state("正在重连 " + lastSsid + "（" + n + "/2）… 系统弹框请点允许");
                                log("onUnavailable：3 秒后自动重试 " + n + "/2");
                                ui.postDelayed(new Runnable() {
                                    @Override public void run() {
                                        if (!closed && !manualDisconnect) {
                                            connectHotspot(lastSsid, lastPass, true);
                                        }
                                    }
                                }, 3000);
                                return;
                            }
                            connState("连接失败：相机未响应或密码不对");
                            state("连接失败：相机未响应或密码不对 · 可再点一次扫描");
                            log("onUnavailable：重试已用完，检查 SSID/密码，或到系统 WLAN 手动连接");
                        }
                    });
                }
                @Override public void onLost(final Network network) {
                    if (bound != null && bound.equals(network)) bound = null;
                    needRehandshake = true;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            camAlive = false;
                            state("相机 Wi-Fi 已断开（相机端可能延迟显示）");
                            log("onLost " + network);
                            if (manualDisconnect || reconnecting || lastSsid == null || lastSsid.isEmpty()) return;
                            reconnecting = true;
                            log("检测到掉线，2s 后自动重连 " + lastSsid + "…");
                            ui.postDelayed(new Runnable() {
                                @Override public void run() {
                                    reconnecting = false;
                                    if (!closed && !manualDisconnect) connectHotspot(lastSsid, lastPass);
                                }
                            }, 2000);
                        }
                    });
                }
            };
            cm.requestNetwork(req, callback, 30000);
        } catch (Throwable t) {
            connState("连接异常");
            state("连接异常");
            log("连接异常：" + t);
        }
    }

    private void unbind() {
        try { if (cm != null) cm.bindProcessToNetwork(null); } catch (Throwable ignored) { }
        try { if (cm != null && callback != null) cm.unregisterNetworkCallback(callback); }
        catch (Throwable ignored) { }
        callback = null;
        bound = null;
    }

    // ---------------- 蓝牙配对 ----------------

    /**
     * 扫描相机真正需要的运行时权限。
     *
     * <p>Android 12+（SDK 31+）走「附近的设备」：BLUETOOTH_SCAN + BLUETOOTH_CONNECT。
     * manifest 里 BLUETOOTH_SCAN 带了 neverForLocation（本应用只按名字认相机，不从蓝牙
     * 推算位置），所以这两个权限授了就能拿到扫描结果，不再依赖定位权限。
     * SDK 29/30 没有「附近的设备」，BLE 扫描仍要求 ACCESS_FINE_LOCATION。</p>
     */
    private String[] neededBlePerms() {
        if (Build.VERSION.SDK_INT >= 31) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    /** 蓝牙权限是否已经齐（只查不问）。 */
    private boolean blePermsGranted() {
        try {
            String[] need = neededBlePerms();
            for (int i = 0; i < need.length; i++) {
                if (a.checkSelfPermission(need[i]) != PackageManager.PERMISSION_GRANTED) return false;
            }
            return true;
        } catch (Throwable t) {
            log("检查蓝牙权限失败：" + t);
            return false;
        }
    }

    /**
     * 确保蓝牙扫描权限；缺就发起申请，并盯着回执。
     *
     * <p>返回 true 表示现在就能扫。点「扫描附近相机」走这里。</p>
     */
    private boolean ensureBlePerms() {
        if (blePermsGranted()) {
            showBlePermWarn(false, null);
            return true;
        }
        // 用户明确点了扫描：授权后自动接着扫，不用再点一次。
        requestBlePerms(neededBlePerms(), true);
        return false;
    }

    /** 发起蓝牙权限申请，并开始盯回执。autoScan=true 表示授权后自动开扫。 */
    private void requestBlePerms(String[] need, boolean autoScan) {
        boolean nearby = Build.VERSION.SDK_INT >= 31;
        try {
            a.requestPermissions(need, nearby ? 2001 : 2002);
        } catch (Throwable t) {
            log("蓝牙权限申请失败：" + t);
        }
        log(nearby ? "请允许「附近的设备」权限后再扫描"
                   : "请允许定位权限（旧系统扫描 BLE 需要）");
        blePermDialogShown = false;
        watchBlePerm(need, autoScan);
    }

    /**
     * 进入「相机连接」页就主动申请蓝牙权限。
     *
     * <p>以前只在用户点「扫描附近相机」时才申请，新装的用户根本看不到权限弹窗，
     * 只看到「没有发现相机」。这里一进页就申请，拿到权限再由用户决定要不要扫
     * （这里不自动开扫：开扫会抢走灯那边正占着的射频）。</p>
     */
    private void requestBlePermsOnEnter() {
        if (closed) return;
        ui.removeCallbacks(blePermEnterTick);
        ui.postDelayed(blePermEnterTick, 300);
    }

    private final Runnable blePermEnterTick = new Runnable() {
        @Override public void run() {
            if (closed) return;
            if (blePermsGranted()) return;               // 已经有权限：等用户点扫描
            requestBlePerms(neededBlePerms(), false);   // 缺就申请；拿到后不自动开扫
        }
    };

    /**
     * 盯着权限回执。
     *
     * <p>MainActivity.onRequestPermissionsResult 只把结果转给 QrScanPage / LampPage，
     * 这里拿不到回执，所以自己轮询 checkSelfPermission 兜住：权限一到位就继续下一步，
     * 等太久还没有就按被拒绝处理，给出去系统设置的引导。</p>
     */
    private void watchBlePerm(String[] need, boolean autoScan) {
        blePermNeed = need;
        blePermAutoScan = autoScan;
        blePermTry = 0;
        ui.removeCallbacks(blePermTick);
        ui.postDelayed(blePermTick, 500);
    }

    private final Runnable blePermTick = new Runnable() {
        @Override public void run() {
            if (closed) return;
            if (blePermsGranted()) {
                onBlePermGranted();
                return;
            }
            // 用户已经拒过一次（系统会给 rationale）：马上给可重试的引导，别干等。
            if (blePermRationale()) {
                onBlePermDenied();
                return;
            }
            blePermTry++;
            if (blePermTry < 40) {      // 最多等 20 秒：用户可能正在慢慢点系统弹窗
                ui.postDelayed(this, 500);
                return;
            }
            onBlePermDenied();
        }
    };

    /** 权限拿到了：按来源继续下一步。 */
    private void onBlePermGranted() {
        boolean auto = blePermAutoScan;
        blePermAutoScan = false;
        showBlePermWarn(false, null);
        log("蓝牙扫描权限已就绪");
        if (!auto) {
            // 进页主动申请的：只提示，不抢射频（灯那边可能正连着）。
            try {
                UiDialog.snack(a, "已获得蓝牙权限，点「扫描附近相机」开始扫描");
            } catch (Throwable ignored) { }
            return;
        }
        try {
            scanBle();
        } catch (Throwable t) {
            log("授权后自动扫描失败：" + t);
        }
    }

    /**
     * 系统还会不会再给「说明」。
     *
     * <p>true = 用户只是拒了一次，还能再申请；false = 请求还没答复，或者已被「不再询问」。</p>
     */
    private boolean blePermRationale() {
        try {
            String[] need = blePermNeed != null ? blePermNeed : neededBlePerms();
            for (int i = 0; i < need.length; i++) {
                if (a.shouldShowRequestPermissionRationale(need[i])) return true;
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 权限没拿到：明确告诉用户去哪儿开，别只写一行日志。 */
    private void onBlePermDenied() {
        // 已经申请过、且系统不再给「说明」= 用户选择了拒绝 / 不再询问
        boolean permanent = !blePermRationale();
        boolean nearby = Build.VERSION.SDK_INT >= 31;
        String msg = nearby
                ? "扫描相机需要「附近的设备」权限。"
                  + (permanent
                     ? "系统已不再弹出申请框，请到「系统设置 → 应用 → " + M3.BRAND + " → 权限」里手动开启「附近的设备」，也可以点「重新申请」再试一次。"
                     : "请在弹出的权限对话框里选择「允许」，否则扫描不到任何相机。")
                : "旧系统扫描蓝牙需要定位权限。"
                  + (permanent
                     ? "系统已不再弹出申请框，请到「系统设置 → 应用 → " + M3.BRAND + " → 权限」里手动开启定位权限，也可以点「重新申请」再试一次。"
                     : "请在弹出的权限对话框里选择「允许」，否则扫描不到任何相机。");
        log("未获得蓝牙扫描权限，扫描不到相机"
            + (permanent ? "（已被永久拒绝，需去系统设置手动开启）" : ""));
        showBlePermWarn(true, msg);
        needBlePermDialog(msg);
    }

    /** 权限被拒时的弹窗引导：给「去设置」一个明确出口。 */
    private void needBlePermDialog(String msg) {
        if (blePermDialogShown) return;
        blePermDialogShown = true;
        try {
            UiDialog.confirm(a, "扫描相机需要蓝牙权限", msg,
                    "去设置", new Runnable() {
                        @Override public void run() {
                            blePermDialogShown = false;
                            // 用户去系统设置期间别再弹提示框；回来后点「扫描」会重新检查权限。
                            ui.removeCallbacks(blePermTick);
                            openAppSettings();
                        }
                    },
                    "知道了", new Runnable() {
                        @Override public void run() {
                            blePermDialogShown = false;
                        }
                    });
        } catch (Throwable t) {
            log("弹蓝牙权限引导失败：" + t);
            blePermDialogShown = false;
        }
    }

    /** 权限提示条：缺权限时才出现。 */
    private void showBlePermWarn(boolean show, String msg) {
        if (permWarnBox == null) return;
        try {
            permWarnBox.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show && msg != null && permWarnTv != null) permWarnTv.setText(msg);
        } catch (Throwable ignored) { }
    }

    /** 打开系统应用详情页，用户在那里手动开「附近的设备」。 */
    private void openAppSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
        } catch (Throwable t) {
            log("打不开系统设置：" + t);
            try { UiDialog.snack(a, "打不开系统设置"); } catch (Throwable ignored) { }
        }
    }

    /**
     * MainActivity 转发权限结果（当前只转 QrScanPage / LampPage）。
     *
     * <p>接上这个钩子后回执不用等轮询；没接也不影响，watchBlePerm 会兜底。</p>
     */
    public static void onPermissionResult(int requestCode, String[] permissions, int[] grantResults) {
        final WifiPage p = I;
        if (p == null) return;
        if (requestCode == 2003) {
            final boolean granted = p.a.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES)
                    == PackageManager.PERMISSION_GRANTED;
            p.ui.post(new Runnable() {
                @Override public void run() {
                    if (p.closed) return;
                    if (granted) p.applyWifiSuggestionNow();
                    else { p.tip("未获得「附近的设备」权限，无法加入系统 Wi-Fi 自动连接"); p.renderRemembered(); }
                }
            });
            return;
        }
        if (requestCode != 2001 && requestCode != 2002) return;
        p.ui.removeCallbacks(p.blePermTick);
        if (p.blePermsGranted()) p.onBlePermGranted();
        else p.onBlePermDenied();
    }

    private void scanBle() {
        if (!ensureBlePerms()) return;
        try {
            CamBle.init(a.getApplicationContext());
            ble = CamBle.get();
            if (ble == null) { log("蓝牙初始化失败"); return; }
            ble.setShotListener(new CamBle.ShotListener() {
                @Override public void onShot() {
                    if (!auto) return;
                    log("收到相机快门结果（BLE），准备自动传输…");
                    tailStreak = 0;
                    scheduleAutoCheck(2000, 6);
                }
            });
            ble.setListener(new CamBle.Listener() {
                @Override public void onLog(String s) { log("BLE " + s); }
                @Override public void onState(final String s) {
                    ui.post(new Runnable() { @Override public void run() { if (bleStateTv != null) bleStateTv.setText(s); } });
                    if (s != null && s.contains("断开")) {
                        if (camAlive) {
                            state("相机仍连接 · 蓝牙已断开（Wi-Fi / Lab 会话在线）");
                            return;
                        }
                    }
                    connState(s);
                }
                @Override public void onDevices(final List<CamBle.Dev> list) {
                    ui.post(new Runnable() { @Override public void run() { showBleDevices(list); } });
                }
                @Override public void onWifi(final String ssid, final String pass) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            ssidEt.setText(ssid);
                            passEt.setText(pass);
                            if (camAlive) {
                                // 老机型补建蓝牙时 Wi-Fi 已经在线，这条只是相机回报自己的热点，
                                // 再走一遍 connectHotspot 会把已经连好的链路踢掉。
                                log("BLE 读到相机热点 " + ssid + "，但 Wi-Fi 已在线，忽略");
                                return;
                            }
                            if (!wifiWanted) {
                                log("仅 BLE 遥控：忽略热点 " + ssid + "，不连 Wi-Fi");
                                return;
                            }
                            armConn();
                            connState("已读取热点，正在连接 Wi-Fi…");
                            log("已从相机读到热点：" + ssid);
                            if (!hotspotConnecting) connectHotspot(ssid, pass);
                        }
                    });
                }
                @Override public void onReady(CamBle cam) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (bleStateTv != null) bleStateTv.setText("已登记：" + cam.model + " / fw " + cam.firmware);
                            if (camAlive && WifiPage.this.cam != null) rememberConnectedDevice(WifiPage.this.cam);
                            if (camAlive && auto && WifiPage.this.cam != null) {
                                // Wi-Fi 会话已经在线（Lab / 老机型都算）：补发官方 AUTO_TRANSFER START_CMD=01。
                                // 少了这一步，相机的「拍摄后自动待传」根本不会启动（S9 上表现为待传队列永远是空的）。
                                cam.startAutoTransfer();
                                String line = WifiPage.this.cam.lineName();
                                if (!WifiPage.this.cam.lab) rememberOldCamera(WifiPage.this.cam.model);
                                log("自动传输：BLE 就绪（" + cam.model + " · " + line + "），补发 AUTO_TRANSFER START_CMD");
                                autoStatus("自动传输已就绪 · 机身按快门后自动传回 · " + now());
                                return;
                            }
                            if (!wifiWanted) {
                                connState("已连接 · BLE 遥控（未开 Wi-Fi）");
                                CameraKeepService.start(a, "蓝牙遥控在线 · " + cam.model);
                                state("蓝牙遥控已就绪 · 实时传输需开启 Wi-Fi");
                                if (autoStateTv != null) autoStateTv.setText("仅 BLE 遥控 · 不传图");
                                log("仅 BLE 遥控已就绪，不连 Wi-Fi");
                                return;
                            }
                            connState("蓝牙登记完成，正在等待相机热点…");
                            log("蓝牙登记完成，等待相机开热点…");
                        }
                    });
                }
            });
            state("正在扫描附近的相机…");
            log("开始扫描相机蓝牙…");
            ble.scan();
        } catch (Throwable t) {
            log("蓝牙扫描异常：" + t);
        }
    }

    private void showBleDevices(List<CamBle.Dev> list) {
        if (bleList == null) return;
        bleList.removeAllViews();
        if (list == null || list.isEmpty()) {
            // 空列表不留白：给一个空状态，告诉用户下一步怎么做。
            // 权限没拿到时优先说权限：否则用户只看到「没有发现相机」，会一直以为蓝牙坏了。
            String sub;
            if (!blePermsGranted()) {
                sub = Build.VERSION.SDK_INT >= 31
                        ? "未获得「附近的设备」权限，扫描不到任何设备；请点上方「重新申请」或去系统设置开启。"
                        : "未获得定位权限，扫描不到任何设备；请点上方「重新申请」或去系统设置开启。";
            } else {
                sub = "请确认相机蓝牙已打开，再点一次「扫描附近相机」";
            }
            bleList.addView(Ui.empty(a, M3Icon.BLUETOOTH, "没有发现相机", sub, null, null));
            return;
        }
        // ★ 一键重连：只认记录里那台相机，扫到就连，不弹设备列表。
        if (bleReconnect != null && !bleReconnect.isEmpty()) {
            for (CamBle.Dev d : list) {
                if (d.name != null && d.name.trim().equalsIgnoreCase(bleReconnect.trim())) {
                    String targetName = d.name.trim();
                    bleReconnect = "";
                    log("一键重连：扫到 " + targetName + "，走蓝牙取 Wi-Fi 凭据");
                    if (ble != null) {
                        ble.openAp = true;      // 这次是真要连热点，让相机把 AP 拉起来
                        ble.connectChosen(targetName);
                    }
                    return;
                }
            }
        }
        // ★ 老机型补建蓝牙：扫到和当前热点同名的相机就自己连，不劳用户再点一次。
        if (autoBleAttach) {
            CamBle.Dev pick = pickAutoBle(list);

            if (pick != null) {
                autoBleAttach = false;
                log("老机型：扫到相机蓝牙 " + pick.name + "（" + pick.rssi + "dBm），自动连接（只要快门通知）");
                if (ble != null) {
                    ble.openAp = false;          // Wi-Fi 已经连好，别让蓝牙再拉一次热点
                    ble.connectChosen(pick.name);
                }
                return;
            }
        }
        int n = 0;
        for (final CamBle.Dev d : list) {
            if (n++ >= 8) break;
            String name = d.name == null || d.name.length() == 0 ? "(无名相机)" : d.name;
            LinearLayout row = Ui.row(a, M3Icon.BLUETOOTH, name, d.rssi + "dBm · 点按连接",
                    new View.OnClickListener() {
                @Override public void onClick(View v) {
                    armConn();
                    if (ble != null) ble.openAp = wifiWanted;
                    connState("正在连接蓝牙：" + d.name);
                    log("连接相机蓝牙：" + d.name + (wifiWanted ? "（含 Wi-Fi）" : "（仅 BLE 遥控）"));
                    ble.connectChosen(d.name);
                }
            });
            bleList.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        }
    }

    /**
     * 从扫描结果里认出当前这台相机：优先同名（相机 BLE 名 = 热点 SSID，例如 G100D-BC6FA7），
     * 其次按机型前缀（G100D-xxxx 认 G100D）。
     */
    private CamBle.Dev pickAutoBle(List<CamBle.Dev> list) {
        if (list == null || list.isEmpty()) return null;
        String want = autoBleName == null ? "" : autoBleName.trim().toUpperCase(Locale.US);
        if (want.isEmpty()) return null;
        for (CamBle.Dev d : list) {
            if (d.name != null && want.equals(d.name.trim().toUpperCase(Locale.US))) return d;
        }
        String head = want.contains("-") ? want.substring(0, want.indexOf('-')) : want;
        if (head.length() < 3) return null;
        for (CamBle.Dev d : list) {
            if (d.name != null && d.name.trim().toUpperCase(Locale.US).startsWith(head + "-")) return d;
        }
        return null;
    }

    // ---------------- 最近连接（记住连过的老机型） ----------------

    private static final String PREFS = "lumix_hub_settings";
    private static final String PREF_RECENT = "recent_old_cameras";
    private static final int RECENT_MAX = 6;

    private org.json.JSONArray recentArray() {
        String s = a.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).getString(PREF_RECENT, "");
        if (s == null || s.isEmpty()) return new org.json.JSONArray();
        try {
            return new org.json.JSONArray(s);
        } catch (Throwable t) {
            return new org.json.JSONArray();
        }
    }

    /**
     * 老机型连上后记账：SSID / 密码 / 蓝牙名 / 机型，按 SSID 去重、最新的排最前。
     *
     * <p>密码只用于「蓝牙也找不到」时兜底直连；正常重连仍走 BLE 现取凭据，
     * 因为松下热点重启后密码可能会变（Pixelshop 的 Sync 报告里也点了这一条）。</p>
     */
    private void rememberOldCamera(final String model) {
        final String ssid = lastSsid == null ? "" : lastSsid.trim();
        if (ssid.isEmpty()) return;
        final String pass = lastPass == null ? "" : lastPass;
        final String bleName = ble != null && ble.camName != null ? ble.camName : "";
        try {
            org.json.JSONArray old = recentArray();
            org.json.JSONArray out = new org.json.JSONArray();
            org.json.JSONObject me = new org.json.JSONObject();
            me.put("ssid", ssid);
            me.put("pass", pass);
            me.put("ble", bleName);
            me.put("model", model == null ? "" : model);
            me.put("ts", System.currentTimeMillis());
            out.put(me);
            for (int i = 0; i < old.length() && out.length() < RECENT_MAX; i++) {
                org.json.JSONObject o = old.optJSONObject(i);
                if (o == null) continue;
                if (ssid.equals(o.optString("ssid"))) continue;
                out.put(o);
            }
            a.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).edit()
                    .putString(PREF_RECENT, out.toString()).apply();
            log("已记住这台相机：" + ssid + (bleName.isEmpty() ? "" : " / BLE " + bleName)
                    + "（下次点「最近连接」直接重连）");
            renderRecentCams();
        } catch (Throwable t) {
            log("记录最近相机失败：" + t.getMessage());
        }
    }

    private void forgetCamera(final String ssid) {
        try {
            org.json.JSONArray old = recentArray();
            org.json.JSONArray out = new org.json.JSONArray();
            for (int i = 0; i < old.length(); i++) {
                org.json.JSONObject o = old.optJSONObject(i);
                if (o == null || ssid.equals(o.optString("ssid"))) continue;
                out.put(o);
            }
            a.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).edit()
                    .putString(PREF_RECENT, out.toString()).apply();
            log("已从最近连接里移除：" + ssid);
            renderRecentCams();
        } catch (Throwable ignored) { }
    }

    private void renderRecentCams() {
        ui.post(new Runnable() {
            @Override public void run() {
                if (recentBox == null || closed) return;
                recentBox.removeAllViews();
                org.json.JSONArray arr = recentArray();
                if (arr.length() == 0) {
                    recentBox.setVisibility(View.GONE);
                    return;
                }
                recentBox.setVisibility(View.VISIBLE);
                recentBox.addView(Ui.label(a, "最近连接"), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, Ui.S2));
                java.text.SimpleDateFormat fmt =
                        new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.CHINA);
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    final String ssid = o.optString("ssid");
                    final String pass = o.optString("pass");
                    final String bleName = o.optString("ble");
                    String model = o.optString("model");
                    String when = o.optLong("ts", 0L) <= 0 ? "" : fmt.format(new java.util.Date(o.optLong("ts", 0L)));
                    String sub = (model == null || model.isEmpty() ? "老机型" : model)
                            + (when.isEmpty() ? "" : " · " + when);
                    LinearLayout row = Ui.row(a, M3Icon.CAMERA, ssid, sub, new View.OnClickListener() {
                        @Override public void onClick(View v) { reconnectSaved(ssid, pass, bleName); }
                    });
                    row.setOnLongClickListener(new View.OnLongClickListener() {
                        @Override public boolean onLongClick(View v) {
                            forgetCamera(ssid);
                            return true;
                        }
                    });
                    recentBox.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
                }
                recentBox.addView(Ui.caption(a, "点按重连 · 长按删除该记录"),
                        Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
            }
        });
    }

    /**
     * 一键重连：优先用记住的 BLE 名建链，让相机自己把当前热点凭据交出来；
     * 蓝牙 12 秒没连上，再用上次保存的 SSID / 密码直连（密码可能已随热点重启失效）。
     */
    private void reconnectSaved(final String ssid, final String pass, final String bleName) {
        reconnectSaved(ssid, pass, bleName, true);
    }

    /** fromRecentList=false：无感连接自动重连，按 SSID 判断新/老机型，别把 Lab 机型硬切到老机型段。 */
    private void reconnectSaved(final String ssid, final String pass, final String bleName,
            final boolean fromRecentList) {
        if (camAlive) { log("相机已经在连接状态（" + ssid + "），无需重连"); return; }
        if (busy || hotspotConnecting) { log("正在连接或传输中，稍后再点重连"); return; }
        ssidEt.setText(ssid);
        passEt.setText(pass);
        selectTab(fromRecentList || !isLabSsid(ssid) ? 1 : 0);
        if (pageScroll != null) {
            pageScroll.post(new Runnable() {
                @Override public void run() { pageScroll.scrollTo(0, 0); }
            });
        }
        armConn();
        state("正在重连 " + ssid + "…");
        log("一键重连：" + ssid + (bleName == null || bleName.isEmpty()
                ? "（没有蓝牙记录，直接连热点）" : "（先走蓝牙取凭据）"));
        if (bleName == null || bleName.isEmpty()) {
            connectHotspot(ssid, pass);
            return;
        }
        bleReconnect = bleName;
        wifiWanted = true;
        scanBle();
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (closed || camAlive || hotspotConnecting) return;
                if (bleReconnect == null || bleReconnect.isEmpty()) return;   // 已经交给蓝牙了
                if (ble != null && ble.ready()) return;                       // 蓝牙已登记，正等热点
                bleReconnect = "";
                log("一键重连：蓝牙 12 秒没连上，改用上次保存的热点凭据直连");
                connectHotspot(ssid, pass);
            }
        }, 12000);
    }

    // ---------------- 相机 ----------------

    /** 用户可能已在系统 WLAN 里连好相机热点，但 BLE 断了；这里直接接管并握手。 */
    private void tryAutoFromCurrentWifi() {
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (closed || camAlive || busy || !wifiWanted) return;
                String ssid = "";
                boolean wifi = false;
                try {
                    android.net.wifi.WifiManager wm =
                            (android.net.wifi.WifiManager) a.getApplicationContext()
                                    .getSystemService(Context.WIFI_SERVICE);
                    if (wm != null && wm.getConnectionInfo() != null) {
                        ssid = wm.getConnectionInfo().getSSID();
                    }
                } catch (Throwable ignored) { }
                try {
                    android.net.Network n = cm.getActiveNetwork();
                    android.net.NetworkCapabilities cap = n == null ? null : cm.getNetworkCapabilities(n);
                    if (cap != null && cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        wifi = true;
                        cm.bindProcessToNetwork(n);
                    }
                } catch (Throwable ignored) { }
                if (ssid == null) ssid = "";
                ssid = ssid.replace("\"", "").trim();
                // 只认相机热点；家用 Wi-Fi 不触发自动握手。
                // S9 的 AP 是 BLE 登记后用 ACTION_MODE=01 拉起来的，SSID 固定 S9-xxxxxx。
                if (!isCameraSsid(ssid) || !wifi) {
                    tryAutoRemembered();
                    return;
                }
                labHint = resolveLabHint(ssid);
                log("检测到相机 Wi-Fi（ssid=" + ssid + ", lab=" + labHint + "），自动握手…");
                state("相机 Wi-Fi 已连接，正在自动握手…");
                if (!ssid.equals(lastSsid)) { lastSsid = ssid; lastPass = ""; }
                if (!ssid.isEmpty()) ssidEt.setText(ssid);
                connectCamera();
            }
        }, 1200);
    }

    /**
     * 决定这次连接走哪条线。
     *
     * <p>以 SSID 机型表为主，但用户在「连接方式」里明确选了「老机型」时以用户选择为准 ——
     * 老机型那条路（cam.cgi + DLNA）和新机型那条路（/auth + /remote）在相机侧是完全不同的
     * 两套会话，混用就会把相机锁在「正在受到远程控制」。真选错了也不怕：cam.cgi 回 404
     * 时 ensureAccess 会自动回落到 Lab /auth。</p>
     */
    private boolean resolveLabHint(String ssid) {
        boolean bySsid = isLabSsid(ssid);
        if (connTab == 1 && bySsid) {
            log("SSID「" + ssid + "」属于 Lab 机型，但「连接方式」选的是老机型 → 强制走 cam.cgi");
            return false;
        }
        if (connTab == 0 && !bySsid) {
            log("SSID「" + ssid + "」不是 Lab 机型，按老机型线处理（cam.cgi + DLNA）");
        }
        return bySsid;
    }

    private static boolean isHomeSsid(String ssid) {
        return ssid == null || ssid.isEmpty() || ssid.toLowerCase(java.util.Locale.US).contains("701");
    }

    private static boolean isLabSsid(String ssid) {
        return CameraLine.isLab(ssid);
    }

    private static boolean isCameraSsid(String ssid) {
        return CameraLine.isPanasonicSsid(ssid);
    }

    /** 0=仅 BLE，1=图库/实时传输，2=实时取景。 */
    /**
     * 传输进行中禁止切模式 / 开相册。
     *
     * ★ 真机铁证（S9，12-02 13:12:15）：后台正在批量下载 20 张照片时点开「实时取景」，
     *   取景页立刻发 /remote/stop-stream + camcmd recmode，两个请求同时压在正在传图的相机上，
     *   相机回 403 err_critical 并切成 rec 拍摄态 —— 之后 /media/image 一律只回 58 字节
     *   {"ResponseCode":400,"Messages":"err_critical"}，同一份 APK、同一个会话里前 23 张全成功、
     *   第 24 张起全失败。相机自己恢复不了，必须断电重启。
     *   所以入口必须堵死：宁可让用户等十几秒，也不能把相机打死。
     */
    private boolean blockDuringTransfer(String action) {
        if (!inBatch && !busy && !photoTransfer) return false;
        if (!inBatch && !photoTransfer) {
            // 不是传照片，只是连接 / 握手 / 读信息占着相机：别误报「正在传照片」
            log("已拦下「" + action + "」：相机正忙（连接/读取信息），当前并没有在传照片");
            final String m = "相机正在连接或读取信息，请稍候再" + action + "。";
            try { UiDialog.snack(a, m); } catch (Throwable ignored) { }
            autoStatus("相机忙（连接/读取信息）· 暂不能" + action);
            return true;
        }
        log("已拦下「" + action + "」：后台正在传输照片，此时切模式会把相机锁进 err_critical");
        // ★ 只说"传完再开"会让人以为卡死了（大图一张要十几秒，一批可能几分钟）。
        //   必须告诉用户还有一条路：进度条上那个「取消」。
        final String msg = "正在传照片，现在" + action + "会打断相机；"
                + "点屏幕下方进度条上的「取消」可提前结束。";
        try {
            UiDialog.snack(a, msg);
        } catch (Throwable ignored) { }
        autoStatus("传输中 · 暂时不能" + action + "（点进度条「取消」可提前结束）");
        return true;
    }

    /**
     * 供 LivePage 调用：相机正忙但不是在传照片（连接/握手/读信息）时，把打开取景排队，空闲后自动打开。
     * @return true = 已排队（调用方别再弹失败）；false = 没排队（空闲或真正在传照片，按原逻辑处理）
     */
    public static boolean deferOpenLiveIfBusy() {
        final WifiPage p = I;
        if (p == null || p.closed) return false;
        if (!(p.busy || p.inBatch || p.photoTransfer)) return false;
        if (p.inBatch || p.photoTransfer) return false;
        p.ui.post(new Runnable() {
            @Override public void run() {
                if (p.closed) return;
                p.pendingLiveOpen = true;
                p.pendingLiveSince = SystemClock.uptimeMillis();
                p.log("实时取景请求已排队：相机正忙（连接/读取信息），空闲后自动打开");
                p.ui.removeCallbacks(p.pendingLiveOpenTask);
                p.ui.postDelayed(p.pendingLiveOpenTask, 400);
            }
        });
        return true;
    }

    /** 把 Wi-Fi 开关和持久化设置对齐到 on；程序触发的翻转不再回调监听器。 */
    private void syncWifiSwitch(boolean on) {
        AppSettings.setWifiOnConnect(on);
        if (wifiSwitchRow == null || wifiSwitchRow.sw == null) return;
        if (wifiSwitchRow.sw.isChecked() == on) return;
        syncingSwitch = true;
        try { wifiSwitchRow.sw.setChecked(on); } catch (Throwable ignored) { }
        finally { syncingSwitch = false; }
    }

    /** Wi-Fi 开关：开 = 让相机拉起热点并连上去；关 = 走「仅 BLE 遥控」那条路。 */
    private void onWifiSwitch(boolean on) {
        if (!on) { setCameraMode(0); return; }
        wifiWanted = true;
        auto = AppSettings.autoTransfer();
        syncAutoSwitch(auto);
        if (ble == null || !ble.ready()) {
            state("已开启：下次连接相机时同时开 Wi-Fi");
            log("Wi-Fi 开关：开（蓝牙未就绪，下次连接生效）");
            return;
        }
        ble.openAp = true;
        ble.requestAp();
        state("已请求相机开启 Wi-Fi…");
        log("Wi-Fi 开关：开，已请求相机开 AP");
    }

    private void setCameraMode(int mode) {
        syncWifiSwitch(mode != 0);
        if (mode == 0) {
            wifiWanted = false;
            auto = false;
            autoEventPending = false;
            autoChannel2Pending = false;
            syncAutoSwitch(false);
            if (ble != null) ble.openAp = false;
            final LumixCam old = cam;
            final boolean wasAlive = camAlive;
            cam = null;
            camAlive = false;
            state("正在把相机切回拍摄态，再断开 Wi-Fi…");
            if (old != null && wasAlive) {
                // 先把相机从图库/回放态切回来，再解绑网络；否则相机会一直停在"远程控制/回放"画面
                run(new Runnable() {
                    @Override public void run() {
                        try { old.noteStreamStopped(); old.leaveLiveToShooting(); } catch (Throwable ignored) { }
                        ui.post(new Runnable() {
                            @Override public void run() {
                                unbind();
                                state("仅 BLE 遥控 · 不连 Wi-Fi");
                                autoStatus("仅 BLE 遥控 · 不传图");
                                log("切换模式：仅 BLE 遥控（已先请求切回拍摄态）");
                            }
                        });
                    }
                });
            } else {
                unbind();
                state("仅 BLE 遥控 · 不连 Wi-Fi");
                autoStatus("仅 BLE 遥控 · 不传图");
                log("切换模式：仅 BLE 遥控");
            }
            return;
        }
        wifiWanted = true;
        auto = AppSettings.autoTransfer();
        syncAutoSwitch(auto);
        if (ble == null || !ble.ready()) {
            state("先扫描并连接相机蓝牙");
            return;
        }
        // 已经绑定相机 Wi-Fi 时绝不能再发 ACTION_MODE：相机会重启 AP，Wi-Fi 立刻掉线
        boolean wifiUp = camAlive && cam != null && bound != null;
        if (!wifiUp) {
            ble.openAp = true;
            ble.requestAp();
            state(mode == 1 ? "切换到拍摄模式…" : "切换到实时取景…");
            log("切换模式：" + (mode == 1 ? "拍摄模式" : "实时取景") + "，请求开 AP");
        } else {
            state(mode == 1 ? "已连 Wi-Fi · 拍摄模式" : "已连 Wi-Fi，启动取景…");
            log("切换模式：Wi-Fi 已在线，不重复开 AP");
            // 返回拍摄页只恢复等待，不主动读取待传队列。
        }
        if (mode == 2 && cam != null && camAlive) {
            // 相机只是在连接/读信息：排队，空闲后自动打开取景，别误报「正在传照片」
            if (busy && !inBatch && !photoTransfer) {
                pendingLiveOpen = true;
                pendingLiveSince = SystemClock.uptimeMillis();
                log("实时取景将延迟打开：相机正忙（连接/读取信息），空闲后自动打开");
                ui.removeCallbacks(pendingLiveOpenTask);
                ui.postDelayed(pendingLiveOpenTask, 400);
                try { UiDialog.snack(a, "相机正在准备，就绪后自动打开实时取景"); } catch (Throwable ignored) { }
                return;
            }
            // ★ 取景页会发 stop-stream + recmode，绝不能和后台传输并发。
            if (blockDuringTransfer("开取景")) return;
            LivePage.open(a, cam);
        }
    }

    private void connectCamera() {
        if (busy) { log("上一个操作还没结束（" + inst + "# 握手/传输进行中）"); return; }
        final String seed = Settings.Secure.getString(a.getContentResolver(), Settings.Secure.ANDROID_ID);
        // HTTP /auth 必须和 BLE 登记用同一个身份，否则相机会回 err_critical
        String cidTmp = CamBle.clientUuidString();
        if (cidTmp == null || cidTmp.isEmpty()) cidTmp = LumixCam.stableClientId(seed == null ? Build.MODEL : seed);
        final String cid = cidTmp;
        busy = true;
        final int mySeq = ++handshakeSeq;
        armConn();
        connState("Wi-Fi 已连接，正在握手…（相机若弹确认请点允许）");
        state("正在握手…（相机若弹确认请点允许）");
        log("开始握手 #" + mySeq + "（页面实例 " + inst + "）· labHint=" + labHint);
        run(new Runnable() {
            @Override public void run() {
                try {
                    if (cam == null) {
                        cam = new LumixCam(LumixCam.DEFAULT_IP, cid, logSink());
                        cam.labHint = labHint;
                        try {
                            cam.preToken = a.getSharedPreferences("lumix_hub_settings", Activity.MODE_PRIVATE)
                                    .getString("lab_token", "");
                        } catch (Throwable ignored) { }
                    }
                    cam.scanCtx = a.getApplicationContext();
                    boolean ok = cam.ensureAccess(90000);
                    if (mySeq != handshakeSeq) {
                        // 网络闪断会让上层再排一次自动握手；旧线程的结果一律丢弃，
                        // 否则旧线程会把 camAlive/状态栏改回旧值（真机上表现为状态乱跳）。
                        log("握手 #" + mySeq + " 结果已过期（当前 #" + handshakeSeq + "），丢弃");
                        return;
                    }
                    final String info = ok
                            ? (cam.model + " / " + cam.modelNumber + " / fw " + cam.firmware
                                + (cam.encrypted ? " · 加密握手" : " · 明文握手")
                                + " · " + cam.lineName())
                            : "握手失败";
                    ui.post(new Runnable() {
                        @Override public void run() {
                            camTv.setText(info);
                            camAlive = ok;
                            if (ok) rememberConnectedDevice(WifiPage.this.cam);
                            if (ok) CameraKeepService.start(a, "Wi-Fi 会话在线 · " + cam.model);
                            if (ok && cam.lab && cam.labToken() != null && !cam.labToken().isEmpty()) {
                                try {
                                    a.getSharedPreferences("lumix_hub_settings", Activity.MODE_PRIVATE)
                                            .edit().putString("lab_token", cam.labToken()).apply();
                                } catch (Throwable ignored) { }
                            }
                            connState(ok ? "已连接 · " + cam.model
                                    : "连接失败：" + (cam.lastError == null || cam.lastError.isEmpty()
                                        ? "请查看诊断日志" : cam.lastError));
                            state(ok ? "相机已连接" : "相机连接失败");
                        }
                    });
                    if (ok) {
                        // busy 在复合操作期间抑制保活；认证完成后再启动。
                        startKeepAlive();
                        if (cam.lab) {
                            cam.ensureBodyPriority();
                            files.clear();
                            if (auto) {
                                // 基线必须最先做：官方待传队列 + 图库最新 N 张都记为已见，只自动传连接之后新拍的。
                                // 图库基线会短暂进回放态，所以必须放在「切回拍摄态」之前。
                                prepareAutoBaseline(cam);
                            }
                            // ★ 连接后相机可能停在回放态（cammode=play）：此时 BLE 遥控 / 机身快门都不出片，
                            //   自动待传队列也永远不会来。先确认拍摄态，不在 rec 就发 recmode 交还机身。
                            String mode0 = cam.labCamMode();
                            if (!"rec".equalsIgnoreCase(mode0)) {
                                if (mode0 == null || mode0.trim().isEmpty() || "?".equals(mode0.trim())) {
                                    log("Lab 连接后 cammode 读不到（" + mode0 + "），跳过自动切拍摄态");
                                } else {
                                    log("Lab 连接后 cammode=" + mode0 + "（不在拍摄态）→ 发 recmode 交还机身");
                                    boolean recBack = cam.switchToRec();
                                    log("Lab 连接后交还拍摄态：" + (recBack ? "ok" : "失败")
                                            + " · cammode=" + cam.labCamMode());
                                }
                            }
                            if (auto) {
                                final int seenCount = transferLedger.seenCount();
                                ui.post(new Runnable() { @Override public void run() {
                                    showFiles();
                                    state("相机已连接 · 拍摄模式");
                                    autoStatus("自动传输已开启 · 等待新照片 · " + now());
                                    galleryStatusTv.setText("自动传输已开启；手动打开相册下载完退出会自动交还拍摄态");
                                } });
                                log("Lab 连接完成：默认拍摄，自动传输已开启，seen=" + seenCount);
                                startAutoBridge();
                                CameraKeepService.start(a, "相机会话在线 · 自动传输");
                            } else {
                                ui.post(new Runnable() { @Override public void run() {
                                    showFiles();
                                    state("相机已连接 · 拍摄模式");
                                    autoStatus("手动模式：拍完进「相机相册」勾选下载，不会自动传");
                                    galleryStatusTv.setText("只有手动打开相册才读图库；下载完退出相册会自动交还拍摄态");
                                } });
                                log("Lab 连接完成：默认拍摄，自动传输已关闭，seen=" + transferLedger.seenCount());
                                CameraKeepService.start(a, "相机会话在线 · 手动传输");
                            }
                        } else {
                            // ★★★ 老机型专线（LUMIX Sync / Image App）：
                            //   这条路和新机型完全分开——不碰 /remote/*、不碰 operatepriority、
                            //   不做 Lab 的 ensureBodyPriority。它成熟的用法就是「机身照常拍，
                            //   拍完 App 把新图从相机里拉走」。所以连接后唯一要做的是
                            //   确认相机停在拍摄态（rec），然后等快门事件。
                            onOldLineConnected(cam);
                        }
                    }
                } catch (Throwable t) {
                    log("连接相机异常：" + t);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            connState("连接失败，请查看诊断日志");
                            state("相机连接失败");
                        }
                    });
                } finally {
                    // 只有当前代次的握手才有权释放 busy，避免过期线程把新握手的闩锁提前打开。
                    if (mySeq == handshakeSeq) busy = false;
                }
            }
        });
    }

    /**
     * 老机型连接完成后的专用收尾（与 Lab 线完全分离）。
     *
     * <p>老机型（LUMIX Sync / Image App）成熟可靠的用法只有一条：<b>机身照常拍，
     * App 在快门事件后把新图从相机里拉走</b>。它不需要 Lab 那套
     * operatepriority / start-stream / AUTO_TRANSFER 会话，也不该在连接阶段反复切模式。</p>
     *
     * <p>所以这里只做三件事：① 落一条分线日志；② 确认相机停在拍摄态 rec
     * （停在回放态时机身屏显「正在受到远程控制」、取景与快门全废）；
     * ③ 把 autoPrimed 复位成 false —— 老机型的第一批必须重新建基线，
     * 否则会把卡里已有的几十张全部当成「新照片」重下一遍。</p>
     */
    private void onOldLineConnected(final LumixCam c) {
        try {
            String mode = c.stateMode();
            log("老机型连接完成 · " + c.lineName() + " · 连接后 cammode="
                    + (mode.isEmpty() ? "(读不到)" : mode));
            if (!"rec".equalsIgnoreCase(mode)) {
                log("老机型连接后不在拍摄态（cammode=" + mode + "）→ 发 recmode 交还机身");
                boolean rec = c.ensureShootingMode();
                log("老机型交还拍摄态：" + (rec ? "ok · cammode=" + c.stateMode() : "失败"));
            }
        } catch (Throwable t) {
            log("老机型连接收尾异常：" + t.getMessage());
        }
        // 记一笔：下次从「最近连接」点一下就能回来，不用再扫二维码。
        rememberOldCamera(c.model);
        files.clear();
        if (auto) {
            ui.post(new Runnable() {
                @Override public void run() {
                    showFiles();
                    state("相机已连接 · " + c.model + "（老机型 · 自动传输）");
                    autoStatus("正在建立图库基线…");
                    galleryStatusTv.setText("老机型线：相机保持拍摄态；取到新照片时临时进入回放，结束后自动交还");
                    // BLE 不在线就自动补建（只听快门通知），否则机身快门事件永远到不了
                    ensureAutoBleAttached();
                }
            });
            // 基线必须现在建：第一次快门事件里再建会把刚拍的那张一起记成旧照片
            primeOldLineBaseline(c);
            startAutoBridge();
            ui.post(new Runnable() {
                @Override public void run() {
                    if (auto) autoStatus("自动传输已开启 · 等待新照片 · " + now());
                }
            });
            CameraKeepService.start(a, "相机会话在线 · 自动传输");
        } else {
            ui.post(new Runnable() {
                @Override public void run() {
                    showFiles();
                    state("相机已连接 · " + c.model + "（老机型 · 手动传输）");
                    autoStatus("手动模式：拍完进「相机相册」勾选下载，不会自动传");
                    galleryStatusTv.setText("老机型线：相机保持拍摄态；下载时临时进入回放，结束后自动交还");
                }
            });
            CameraKeepService.start(a, "相机会话在线 · 手动传输");
        }
    }

    /**
     * 老机型基线：连接完成、相机还闲着的时候先列一次图库，把已有照片全部记为「已见过」。
     *
     * <p>为什么不能在第一次快门事件里建基线：老机型判断新照片靠的是<b>图库比对</b>，
     * 而检查是在快门之后 2 秒才跑的 —— 那时新照片已经在列表里了，会被一起写进基线，
     * 结果就是「连上之后拍的第一张永远传不回来」。真机上的表现非常像「实时传输不工作」。</p>
     *
     * <p>代价是连接时会切一次回放态再切回来（约几秒），但此时用户还没开始拍，
     * 比丢第一张划算得多。</p>
     */
    private void primeOldLineBaseline(LumixCam c) {
        int seenCount = transferLedger.seenCount();
        if (autoPrimed && transferLedger.hasSeen()) {
            // 掉线重连不要重建基线：掉线期间拍的照片会因为「已在列表里」被并进基线而永久漏传。
            log("老机型：沿用已有基线（seen=" + seenCount + "），不重建");
            return;
        }
        try {
            List<CamFile> list = c.listAll(20);
            transferLedger.prime(list);
            autoPrimed = true;
            log("老机型基线：" + list.size() + " 张（之后新拍的才会自动传）");
            Diag.log("auto", "老机型基线建立完成：" + list.size() + " 条");
        } catch (Throwable t) {
            // 建不起来不致命：第一次快门事件会重建基线（那张照片就丢了，但后续正常）。
            log("老机型基线建立失败：" + t.getMessage() + "（第一次快门事件时会重建）");
            autoPrimed = false;
        } finally {
            try { c.returnToRec(); } catch (Throwable ignored) { }
        }
    }

    /**
     * 自动传输基线（worker 线程调用，调用方已占住 busy）：
     * Lab 线把当下官方待传队列里已有的项全部记为已见，只自动传连接之后新拍的；
     * 老机型走图库基线 primeOldLineBaseline。
     */
    private void prepareAutoBaseline(final LumixCam c) {
        if (c == null) return;
        if (c.lab) {
            if (!autoPrimed) {
                try {
                    List<CamFile> pending = c.listAutoTransfers(50);
                    int n = pending == null ? 0 : pending.size();
                    transferLedger.prime(pending);
                    autoPrimed = true;
                    log("Lab 自动传输基线：官方待传队列 " + n + " 项记为已见（只自动传之后新拍的）");
                    Diag.log("auto", "Lab 自动传输基线完成：" + n + " 条");
                } catch (Throwable t) {
                    log("Lab 自动传输基线读取失败：" + t.getMessage());
                }
            }
            // 图库基线不在这里做：S9 刚连上时图库接口可能连回 err_critical 并卡住十几秒，
            // 把连接流程和取景/相册入口一起堵死（真机 21:20 实测连接后 45s 都在 busy）。
            // 连接只建「官方待传队列」基线（一次轻量请求）；图库基线交给 startAutoBridge 里
            // 的异步补建 scheduleGalleryBaselineRetry，失败也不影响连接完成。
        } else if (!autoPrimed) {
            primeOldLineBaseline(c);
        }
    }

    /**
     * Lab 图库基线（事件兜底比对用）：把当下图库最新 N 张记为已见。
     * 仅由后台补建调用（worker 线程，外层已占 busy），失败由 scheduleGalleryBaselineRetry 重试。
     */
    private void prepareGalleryBaseline(final LumixCam c) {
        if (c == null || !c.lab || !auto || autoGalleryBaselineReady) return;
        boolean listed = false;
        try {
            // 真机实测（S9）：AUTO_TRANSFER_OBJ 通知确实会来，但 /auto-transfer/get-content-info 恒返回 0 张。
            // 真正可靠的新照片发现方式是「图库最新 N 张比对」，所以要把已有的照片记进基线。
            List<CamFile> latest = c.listLatest(AUTO_GALLERY_N);
            listed = true;
            transferLedger.prime(latest);
            autoGalleryBaselineReady = true;
            log("Lab 自动传输基线：图库最新 " + (latest == null ? 0 : latest.size())
                    + " 张记为已见（兜底比对只取此后新拍的）");
            Diag.log("auto", "Lab 图库基线完成：" + (latest == null ? 0 : latest.size()) + " 条");
        } catch (Throwable t) {
            log("Lab 图库基线读取失败：" + t.getMessage());
        } finally {
            if (listed) { try { c.returnToRec(); } catch (Throwable ignored) { } }
        }
    }

    /**
     * 告诉相机「自动传输已开启」：BLE 通道 CH_RCMD 写 01（官方 AUTO_TRANSFER START_CMD）。
     * 必须在 Wi-Fi 会话在线之后发；BLE 还没就绪就等 onReady 回调里补发。UI 线程执行。
     */
    private void startAutoBridge() {
        ui.post(new Runnable() {
            @Override public void run() {
                if (!auto || !camAlive || cam == null) return;
                try {
                    CamBle b = ble;
                    if (b != null && b.ready()) {
                        b.startAutoTransfer();
                        log("自动传输：已向相机发送 AUTO_TRANSFER START_CMD=01（" + cam.lineName() + "）");
                    } else {
                        log("自动传输：BLE 未就绪，等蓝牙登记完成后再发 START_CMD");
                    }
                } catch (Throwable t) {
                    log("自动传输：发送 START_CMD 异常 " + t.getMessage());
                }
                // 连接瞬间相机可能正忙（刚重连 / 刚切模式），图库基线可能没建成；过几秒等相机空闲后补建，
                // 否则事件兜底因缺少基线不会工作（真机 20-16 实测：重连后 playmode 被拒 → 基线跳过）。
                if (cam != null && cam.lab && !autoGalleryBaselineReady) {
                    scheduleGalleryBaselineRetry(3000, 6);
                }
            }
        });
    }

    /** 图库基线补建（UI 线程调度，最多 attemptsLeft 次）：相机忙就等一会，建成即停。 */
    private void scheduleGalleryBaselineRetry(final long delayMs, final int attemptsLeft) {
        if (attemptsLeft <= 0 || !auto || closed || cam == null || !cam.lab || !camAlive
                || autoGalleryBaselineReady) return;
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (!auto || closed || cam == null || !cam.lab || !camAlive || autoGalleryBaselineReady) return;
                // 用户要开取景 / 正在相册里：别抢相机，先让路，过会再补建基线
                if (pendingLiveOpen || LivePage.isOpen() || CameraFilesPage.isOpen()) {
                    scheduleGalleryBaselineRetry(3000, attemptsLeft);
                    return;
                }
                if (busy) {
                    scheduleGalleryBaselineRetry(2000, attemptsLeft);
                    return;
                }
                busy = true;
                WifiPage.this.run(new Runnable() {
                    @Override public void run() {
                        try {
                            final LumixCam c = cam;
                            if (c != null && auto) prepareGalleryBaseline(c);
                        } catch (Throwable t) {
                            log("Lab 图库基线补建异常：" + t.getMessage());
                        } finally {
                            busy = false;
                        }
                        if (autoGalleryBaselineReady) {
                            log("Lab 图库基线补建成功（兜底比对已就绪）");
                            if (auto) autoStatus("自动传输已开启 · 等待新照片 · " + now());
                        } else if (auto && !closed) {
                            scheduleGalleryBaselineRetry(4000, attemptsLeft - 1);
                        }
                    }
                });
            }
        }, Math.max(0, delayMs));
    }

    /**
     * 老机型 Wi-Fi 已连、BLE 不在线时，自动补建一条只听快门通知的 BLE 链路。
     * 扫到与当前热点同名的相机后由 showBleDevices 里的 autoBleAttach 分支自动连接；
     * BLE 登记完成（onReady）会补发 AUTO_TRANSFER START_CMD。只在自动传输开启时调用（UI 线程）。
     */
    private void ensureAutoBleAttached() {
        if (!auto || closed || cam == null || cam.lab || !camAlive) return;
        CamBle b = ble;
        if (b != null && b.ready()) return;
        String name = lastSsid == null ? "" : lastSsid.trim();
        if (name.isEmpty()) {
            log("自动传输：不知道相机热点名，跳过自动补建 BLE（可用「同步新照片」兜底）");
            return;
        }
        if (!blePermsGranted()) {
            log("自动传输：缺少蓝牙权限，无法自动补建 BLE（可用「同步新照片」兜底）");
            return;
        }
        autoBleName = name;
        autoBleAttach = true;
        log("自动传输：Wi-Fi 已连、BLE 未连 → 自动扫描补建蓝牙（目标 " + name + "）");
        scanBle();
    }

    /** 把自动传输开关和持久化设置对齐到 on；程序触发的翻转不再回调监听器。 */
    private void syncAutoSwitch(boolean on) {
        if (autoSwitchRow == null || autoSwitchRow.sw == null) return;
        if (autoSwitchRow.sw.isChecked() == on) return;
        syncingAutoSwitch = true;
        try { autoSwitchRow.sw.setChecked(on); } catch (Throwable ignored) { }
        finally { syncingAutoSwitch = false; }
    }

    /** 用户拨动「自动传输新照片」开关。 */
    private void onAutoSwitch(boolean on) {
        AppSettings.setAutoTransfer(on);
        auto = on;
        log("自动传输：用户" + (on ? "开启" : "关闭"));
        if (!on) {
            autoEventPending = false;
            autoChannel2Pending = false;
            autoObjTransferPending = false;
            tailStreak = 0;
            try {
                CamBle b = ble;
                if (b != null && b.ready()) b.stopAutoTransfer();
            } catch (Throwable ignored) { }
            autoStatus("手动模式：照片不会自动下载");
            if (camTv != null && !camAlive) camTv.setText("连接后手动下载照片");
            if (camAlive) CameraKeepService.start(a, "相机会话在线 · 手动传输");
            return;
        }
        if (!camAlive || cam == null) {
            autoStatus("自动传输已开启 · 连接相机后生效");
            if (camTv != null) camTv.setText("连接后拍完自动下载新照片（也可进相机相册手动下）");
            return;
        }
        autoStatus("自动传输已开启 · 准备基线…");
        scheduleAutoEnable(0);
    }

    /**
     * 开启自动传输后的收尾（UI 线程调度）：等相机空闲 → 建基线 → 发 AUTO_TRANSFER START_CMD=01。
     * 基线必须在任何新照片事件之前建好，所以这里不直接排 autoTick 检查。
     */
    private void scheduleAutoEnable(final long delayMs) {
        if (!auto || closed || cam == null || !camAlive) return;
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (!auto || closed || cam == null || !camAlive) return;
                if (busy) {
                    scheduleAutoEnable(1500);
                    return;
                }
                busy = true;
                WifiPage.this.run(new Runnable() {
                    @Override public void run() {
                        try {
                            final LumixCam c = cam;
                            if (c != null) prepareAutoBaseline(c);
                        } catch (Throwable t) {
                            log("自动传输基线准备异常：" + t.getMessage());
                        } finally {
                            busy = false;
                        }
                        if (auto && camAlive) {
                            startAutoBridge();
                            autoStatus("自动传输已开启 · 等待新照片 · " + now());
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (!auto) return;
                                    ensureAutoBleAttached();
                                    CameraKeepService.start(a, "相机会话在线 · 自动传输");
                                }
                            });
                        }
                    }
                });
            }
        }, Math.max(0, delayMs));
    }

        private void refreshList() {
        if (cam == null) { log("先点「连接相机」"); return; }
        if (busy) { log("上一个操作还没结束"); return; }
        busy = true;
        run(new Runnable() {
            @Override public void run() {
                try {
                    List<CamFile> list = cam.listAll(2000);
                    files.clear();
                    files.addAll(list);
                    ui.post(new Runnable() { @Override public void run() { showFiles(); } });
                } catch (Throwable t) {
                    log("刷新失败：" + t);
                } finally {
                    // ★ 老机型 listAll 会为 Browse 把相机切进回放态；失败时同样必须交还，
                    //   否则相机停在回放/远程控制（0.5.26 真机实证）。
                    try { if (cam != null) cam.returnToRec(); } catch (Throwable ignored) { }
                    busy = false;
                }
            }
        });
    }

    private void downloadLatest() {
        if (!hasAllFiles()) { needPerm(); return; }
        if (files.isEmpty()) { log("列表是空的，先刷新"); return; }
        if (busy) { log("上一个操作还没结束"); return; }
        busy = true;
        run(new Runnable() {
            @Override public void run() {
                int n = 0;
                inBatch = true;
                try {
                    for (CamFile f : files) {
                        if (n >= 10) break;
                        if (f.video || f.isRawOnly()) continue;
                        batchTotal = 10;
                        batchIndex = n + 1;
                        try {
                            cam.download(f, false, LumixCam.defaultDir(), progress());
                            n++;
                        } catch (Throwable t) {
                            log("下载失败 " + f.name + "：" + t.getMessage());
                        }
                    }
                    batchIndex = batchTotal;
                    finishTransfer("批量完成：成功 " + n + " 张 → " + LumixCam.defaultDir());
                    log("批量下载结束：成功 " + n + " 张 → " + LumixCam.defaultDir());
                } finally { inBatch = false; busy = false; }
            }
        });
    }

    private void download(final CamFile f, final boolean raw) {
        if (!hasAllFiles()) { needPerm(); return; }
        if (busy) { log("上一个操作还没结束"); return; }
        busy = true;
        run(new Runnable() {
            @Override public void run() {
                if (!inBatch) { batchTotal = 0; batchIndex = 0; }
                startTransfer(f.name);
                try {
                    cam.download(f, raw, LumixCam.defaultDir(), progress());
                    finishTransfer("完成：" + f.name);
                } catch (Throwable t) {
                    finishTransfer("失败：" + f.name);
                    log("下载失败 " + f.name + "：" + t.getMessage());
                } finally { busy = false; }
            }
        });
    }

    /**
     * 执行待传下载。
     * @param notifyCamera 仅通道②（相机端手动发图 /media/transfer/info）为 true，
     *                     下载后调用 /media/transfer/notify；
     *                     通道①（拍摄后自动传输 /auto-transfer/get-content-info）官方明确不调 transfer/notify。
     * @return false 表示本轮被迫中止（相机没进回放态 / 相机整体拒绝服务）。
     *         调用方拿到 false 必须停止继续查询队列，不能再怼相机。
     */
    private boolean drainPendingTransfers(List<CamFile> pending, boolean notifyCamera) {
        if (!hasAllFiles()) {
            autoStatus("未授权「所有文件访问」，自动传输暂停");
            return false;
        }
        // ★ busy 是不可重入的一把锁，而 5 个调用点（autoTick / transferWatchTick /
        //   syncFromGallery / 通道②回调 / 图库监控）在外层都已经 busy=true 了。
        //   旧代码在这里无条件 busy=true / busy=false，drain 一返回就把父级的锁提前放开：
        //   于是从第 2 轮开始 blockDuringTransfer 失效，用户点一下「开相册」就能把相机
        //   从传输里拽走 —— 这正是 13:12 那次 err_critical 的成因之一。
        //   改成「谁加的锁谁放」。
        final boolean selfLocked = !busy;
        if (selfLocked) busy = true;
        // 新一轮开始，清掉上一轮残留的取消标记
        cancelRequested = false;
        autoRoundAborted = false;
        // ★ 取原图必须先让相机进回放态：rec 态下 /media/image 一律回
        //   HTTP 200 + 58 字节 err_critical，且相机内部要空转约 5 秒才放弃，
        //   表现就是"照片在相机屏上排队、手机这边就是传不下来"。
        //   这里只在真有照片要传时切一次，finally 里立刻交还 rec。
        String modeBefore = null;
        boolean playOk = true;
        final List<String> donePaths = new ArrayList<String>();
        try {
            // ★ 只对 Lab 线（S9 等）做模式干预。老机型走自己那套 gallery/image 通道，
            //   从来不切模式也传得好好的，绝不能在它们的路径上多事。
            if (cam != null && cam.lab) {
                modeBefore = cam.labCamMode();
                playOk = cam.ensurePlayMode();
                log("自动传输：取图前确认回放态 ok=" + playOk + "（原 cammode=" + modeBefore + "）");
            }
        } catch (Throwable t) {
            log("切回放态异常：" + t.getMessage());
            playOk = false;
        }
        try {
            int n = 0;
            boolean cameraRejected = false;
            if (!playOk) {
                // ★ 相机切不回回放态时，取原图 100% 会被拒（58 字节 err_critical）。
                //   这时候最糟的做法是把队列里每张都怼 3 遍 —— 12-02 13:12~13:18 就是这么
                //   把相机越打越死的（20 项 × 3 次连轰 6 分钟）。直接放弃这一轮，
                //   等下一次快门事件或用户手动同步再试。
                autoRoundAborted = true;
                log("本轮暂缓传输：相机还没进入回放态，稍后自动重试");
                autoStatus("相机还没准备好 · 稍后自动重试");
                finishTransfer("暂缓：相机未进入回放态");
            } else {
            inBatch = true;
            batchTotal = pending.size();
            for (int i = 0; i < pending.size(); i++) {
                CamFile f = pending.get(i);
                batchIndex = i + 1;
                if (cancelRequested) {
                    log("用户已取消 → 本轮剩余 " + (pending.size() - i) + " 张留到下次");
                    autoStatus("已取消 · 剩余 " + (pending.size() - i) + " 张留到下次");
                    break;
                }
                // 反复失败的照片（多为文件损坏 / 相机侧单张错误）不能无限重试：
                // 累计 3 次就放弃并记入账本；相机整体拒绝不计入这里。
                if (transferLedger.giveUpIfHopeless(f.id)) {
                    log("跳过反复失败的照片：" + f.name + "（已失败 " + AutoTransferLedger.MAX_ITEM_FAILS + " 次，放弃）");
                    continue;
                }
                startTransfer("自动传输 " + f.name);
                boolean ok = false;
                boolean rejectedThis = false;
                try {
                    log("Lab 队列传输：" + f.name + (notifyCamera ? "（相机发图）" : "（自动待传）"));
                    cam.download(f, false, LumixCam.defaultDir(), progress());
                    ok = true;
                    n++;
                    donePaths.add(new File(LumixCam.defaultDir(), f.name).getAbsolutePath());
                } catch (Throwable t) {
                    String msg = t.getMessage() == null ? "" : t.getMessage();
                    log("Lab 队列传输失败 " + f.name + "：" + msg);
                    // ★ err_critical / err_busy 是相机侧的「整体拒绝」，不是这一张照片的毛病。
                    //   12-02 13:12~13:18 的教训：20 项队列逐张 ×3 重试 = 连轰 60 次，
                    //   相机从 err_busy 被钉死在 err_critical，直到断电重启才恢复。
                    //   一旦看到这两个码就立刻停掉整轮，一张都别再试。
                    if (msg.contains("err_critical") || msg.contains("err_busy")) {
                        rejectedThis = true;
                        autoRoundAborted = true;
                        if (!cameraRejected) {
                            cameraRejected = true;
                            // 整体拒绝后先尝试把操作权交还机身（清掉「远程控制残留」），
                            // 下一轮退避重试通常能自己恢复，不必让用户重启相机。
                            try {
                                boolean rel = cam.releaseRemote();
                                log("相机拒绝服务 → 已尝试交还机身优先=" + rel + "（稍后自动重试）");
                            } catch (Throwable ignored) { }
                        }
                    }
                }
                // ★ 关键：只有成功才进 seen。旧代码无论成败都 add，导致失败的照片被永久
                //   当成"已处理"——用户看到的症状就是"这张照片再也传不下来了"（P1090746）。
                if (ok) {
                    transferLedger.recordSuccess(f.id);
                } else if (rejectedThis) {
                    // ★★ 相机整体拒绝时绝不能给这张照片记失败次数。
                    //    否则相机被锁死期间来 3 次快门事件，这张照片就被判「反复失败」拉进 seen，
                    //    之后即便把相机重启救活，它也永远传不下来了 —— 照片凭空消失。
                    //    这不是这张照片的问题，账不能记在它头上。
                    log("相机整体拒绝，不计入 " + f.name + " 的失败次数（稍后仍会重试）");
                } else {
                    int fails = transferLedger.recordFailure(f.id);
                    autoBatchFailed = true;
                    log("保留待重试：" + f.name + "（第 " + fails + " 次失败）");
                }
                // 相机整体拒绝时不要把这一张回执成 ng（不是它的问题，留在相机队列里下次再来）
                if (notifyCamera && !rejectedThis) cam.notifyTransferDone(f, ok);
                if (cameraRejected) {
                    log("相机已进入整体拒绝（err_critical/err_busy）→ 中止本轮，剩余 "
                            + (pending.size() - batchIndex) + " 张留到下次");
                    autoStatus("相机忙 · 剩 " + (pending.size() - batchIndex)
                            + " 张稍后自动重试");
                    break;
                }
            }
            batchIndex = batchTotal;
            // 中止和正常完成要分开说，否则「中止」也显示"完成 0/N 张"会让人以为流程跑完了
            if (cameraRejected) {
                finishTransfer("本轮暂停：相机忙，已传 " + n + " 张");
            } else {
                finishTransfer("自动传输完成：" + n + " / " + pending.size() + " 张");
            }
            inBatch = false;
            if (!cameraRejected) {
                autoStatus("后台传输中 · 完成 " + n + " 张，正在交还拍摄态 · " + now());
            }
            // 传完由 finally 负责交还 rec；没有新照片时相机从不离开 rec。
            }
            // 把「这一轮到底算跑完还是被打断」告诉调用方，别让它傻乎乎地再来一轮。
            return playOk && !cameraRejected;
        } finally {
            inBatch = false;
            // ★ 只要真发过 playmode 就必须交还 rec —— 否则相机会一直停在回放态，
            //   机身快门按下去没反应。注意这里不能再用 modeBefore 判断：
            //   相机在「远程控制残留」下会报假的 cammode=play，此时 modeBefore 是 "play"
            //   但相机实际被我们切成了 play，按老条件就漏了交还。
            if (playOk && cam != null && cam.lab) {
                try {
                    boolean back = cam.returnToRec();
                    log("自动传输结束：交还拍摄态 rec=" + back);
                } catch (Throwable t) {
                    log("交还拍摄态异常：" + t.getMessage());
                }
            }
            // 本批全部/部分落盘后：通知 HDR 自动合成检测与自动美颜队列（只在自动传输链路里做）
            if (autoBatchOrigin && !donePaths.isEmpty()) {
                try { notifyAutoPostProcess(donePaths); } catch (Throwable ignored) { }
            }
            photoTransfer = false;
            if (selfLocked) busy = false;
            // ★ 文件已经落盘，但界面不会自己知道 —— 必须主动刷新，否则用户看到的就是
            //   「相机说在传、手机里什么都没有」（0.5.26 真机现场就是这么误判的）。
            try { GalleryPage.refreshIfOpen(); } catch (Throwable ignored) { }
            try { MainActivity.refreshHome(); } catch (Throwable ignored) { }
        }
    }

    /** 手动相册退出后：恢复拍摄态；自动传输开启时把相册占用期间记录的新照片事件补做掉。 */
    public static void onGalleryClosed() {
        final WifiPage p = I;
        if (p == null) return;
        p.ui.post(new Runnable() {
            @Override public void run() { p.afterGalleryClosed(true); }
        });
    }

    /**
     * 相册退出收尾（UI 线程）：先在 UI 线程占住 busy 再去 worker 恢复拍摄态，
     * 避免和用户紧接着点「同步新照片」/自动传输检查并发操作相机（实测会互抢模式切换）。
     */
    private void afterGalleryClosed(final boolean first) {
        if (closed) return;
        if (busy) {
            ui.postDelayed(new Runnable() {
                @Override public void run() { afterGalleryClosed(false); }
            }, 1500);
            return;
        }
        if (first) {
            log("手动相册已退出：恢复拍摄态");
            autoStatus("正在恢复拍摄态…");
        }
        busy = true;
        WifiPage.this.run(new Runnable() {
            @Override public void run() {
                boolean rec = true;
                try {
                    if (cam != null) rec = cam.ensureShootingMode();
                } catch (Throwable t) {
                    log("相册退出恢复拍摄态异常：" + t.getMessage());
                } finally {
                    busy = false;
                }
                final boolean recOk = rec;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        if (auto) {
                            autoStatus(recOk ? "自动传输已恢复 · 等待新照片 · " + now()
                                    : "相机仍在回放模式 · 自动传输暂缓（请在机身上切回拍照）");
                            ui.postDelayed(new Runnable() {
                                @Override public void run() { flushPendingAutoEvent(); }
                            }, 1200);
                        } else {
                            autoStatus(recOk ? "手动模式：相机已回到拍摄态，拍完再进相册下载"
                                    : "相机仍处于回放模式 · 请在机身上切回拍摄模式");
                        }
                    }
                });
            }
        });
    }

        /**
     * 相册/取景关闭后补做被记录下来的快门事件。
     * UI 线程调用，内部延迟一小会儿让相册退出流程先把相机模式恢复完。
     */
    private void flushPendingAutoEvent() {
        if (!auto || closed || !autoEventPending) return;
        // 已有一次检查在排队：它会读到同一个待传队列，本次事件天然被覆盖。
        if (autoCheckScheduled) return;
        autoEventPending = false;
        tailStreak = 0;
        log("退出相册/取景，补查之前记录的新照片事件");
        scheduleAutoCheck(3000, TransferRetryPlan.MAX_RETRIES);
    }

    /** LivePage 关闭回调：取景退出后同样补做被记录的快门事件。 */
    public static void onLiveClosed() {
        final WifiPage p = I;
        if (p == null) return;
        p.ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (p.closed || !p.auto) return;
                p.flushPendingAutoEvent();
            }
        }, 4000);
    }

    /**
     * 自动传输落盘后的二次处理：通知 HDR 自动合成检测（整组包围曝光 → -HDR.jpg），
     * 并把普通相机原片 JPG 入队自动美颜（包围曝光单帧跳过，交给 HDR 成片再美颜）。
     * 两个处理器都各自尊重自己的开关（HDR 页「自动合成」/ 美颜页「批量自动美颜」）。
     */
    private void notifyAutoPostProcess(List<String> paths) {
        if (paths == null || paths.isEmpty()) return;
        try { com.fish.lumixhdr.HdrBoot.onTransferTick(a.getApplicationContext()); }
        catch (Throwable t) { log("通知 HDR 自动合成失败：" + t); }
        try {
            List<String> beauty = new ArrayList<String>();
            for (int i = 0; i < paths.size(); i++) {
                String p = paths.get(i);
                if (p == null) continue;
                File f = new File(p);
                if (!f.isFile()) continue;
                String n = f.getName();
                String low = n.toLowerCase(Locale.US);
                if (!low.endsWith(".jpg") && !low.endsWith(".jpeg")) continue;
                if (n.contains("-HDR") || n.contains("-美化")) continue;
                if (com.fish.lumixhdr.HdrBoot.isBracketFrame(f)) continue;   // 包围曝光帧交给 HDR
                beauty.add(p);
            }
            if (!beauty.isEmpty()) {
                com.fish.lumixhdr.BeautyAuto.enqueuePaths(a.getApplicationContext(), beauty);
            }
            log("自动传输：已通知自动处理（HDR 检测 " + paths.size() + " 张，美颜入队 " + beauty.size() + " 张）");
        } catch (Throwable t) {
            log("通知自动美颜失败：" + t);
        }
    }

    /** 供取景页/外部拍照触发：App 内 HTTP 拍照不会产生 BLE 快门通知，需要主动通知自动传输。 */
    public static void onExternalShot() {
        final WifiPage p = I;
        if (p == null) return;
        p.ui.post(new Runnable() {
            @Override public void run() {
                if (!p.auto) return;
                p.log("收到新照片待传事件，准备自动传输检查");
                p.tailStreak = 0;
                p.scheduleAutoCheck(2500, 6);
            }
        });
    }

    /**
     * 官方 IMAGE_TRANSFER_NOTIFICATION=2（通道②：用户在相机回放界面手动点“发送到手机”）。
     * 只做标记并交给统一调度，不再在回调里直接开 worker（原来 busy 时事件会被静默丢掉）。
     */
    public static void onCameraImageTransfer() {
        final WifiPage p = I;
        if (p == null) return;
        p.ui.post(new Runnable() {
            @Override public void run() {
                if (p.closed || !p.auto || p.cam == null) return;
                p.log("收到相机端手动发图通知（通道②），准备读取待传队列");
                p.autoChannel2Pending = true;
                p.tailStreak = 0;
                // 通道②的队列在通知到达时通常已就绪：最多补 2 次（防 busy / 页面占用），不长期轮询
                p.scheduleAutoCheck(800, 2);
            }
        });
    }

    /**
     * 官方 AUTO_TRANSFER_OBJ 路径（通道①：拍摄后自动传输）：
     * 官方 Lab 在收到通知后 100ms 调 POST /auto-transfer/get-content-info。
     * 若首次返回空（照片尚未落入待传缓冲），按 TransferRetryPlan 做有界退避补查；跑完即停。
     */
    public static void onAutoTransferObject() {
        final WifiPage p = I;
        if (p == null) return;
        p.ui.post(new Runnable() {
            @Override public void run() {
                if (!p.auto) return;
                p.tailStreak = 0;
                p.autoObjTransferPending = true;
                p.log("官方对象通知：先查官方待传队列（transfer/info）并确认，没取到再走图库兜底");
                // 基线已就绪时一次就能走完「通道①为空 → 图库兜底」，不再空等退避；否则保留多次退避给基线留时间
                int rr = (p.cam != null && p.cam.lab && p.autoGalleryBaselineReady)
                        ? 1 : TransferRetryPlan.MAX_RETRIES;
                p.scheduleAutoCheck(150, rr);
            }
        });
    }

    /** 统一调度自动传输检查：busy 时自动重试，不再静默丢弃。 */
    private void scheduleAutoCheck(final long delayMs, final int retries) {
        scheduleAutoCheck(delayMs, retries, false);
    }

    /**
     * @param quiet true = 后台兜底探测（队列为空时不刷状态、不写日志、不反复重试）
     */
    private void scheduleAutoCheck(final long delayMs, final int retries, final boolean quiet) {
        if (!auto || closed) return;
        synchronized (this) {
            if (autoCheckScheduled) return;
            autoCheckScheduled = true;
        }
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                autoCheckScheduled = false;
                if (!auto || closed) return;
                if (cam == null) {
                    autoChannel2Pending = false;
                    if (!quiet) autoStatus("后台传输：等待 Wi-Fi 连接");
                    return;
                }
                if (!hasAllFiles()) {
                    autoChannel2Pending = false;
                    if (!quiet) autoStatus("未授权「所有文件访问」，自动传输暂停");
                    return;
                }
                // 冷却期：相机刚整体拒绝过 / 没能进回放态，别继续怼（几十次连续请求会把 err_busy 打成 err_critical）
                long nowMs = SystemClock.uptimeMillis();
                if (nowMs < autoCooldownUntil) {
                    autoChannel2Pending = false;
                    if (!quiet) log("自动传输：相机冷却中，忽略本次事件（还剩 "
                            + ((autoCooldownUntil - nowMs) / 1000) + "s）");
                    return;
                }
                // 手动相册和实时取景各自独占相机；退出后自动继续待传队列。
                if (CameraFilesPage.isOpen() || LivePage.isOpen()) {
                    // ★ 不能丢事件：用户常常一边翻相机相册一边按快门。
                    //   记下来，等页面关闭后补查（见 flushPendingAutoEvent / onGalleryClosed / onLiveClosed）。
                    autoEventPending = true;
                    if (!quiet) {
                        autoStatus(CameraFilesPage.isOpen() ? "手动相册占用中 · 已记录本次新照片，退出后补传"
                                : "实时取景中 · 已记录本次新照片，退出后补传");
                        log("相册/取景占用相机，已记录本次事件，退出后补查");
                    }
                    return;
                }
                // ★ 在 UI 线程占锁：和 download()/connectCamera() 等处的 busy 判断在同一线程，
                //   避免 worker 里判断完空闲、UI 同时启动手动操作时用锁撞车（之前 err_critical 的成因之一）。
                if (busy) {
                    if (retries > 0) scheduleAutoCheck(2000, retries - 1, quiet);
                    else {
                        autoChannel2Pending = false;
                        if (!quiet) autoStatus("后台传输：相机忙，等待下一次事件");
                    }
                    return;
                }
                busy = true;
                if (!quiet) autoEventPending = false;   // 本次事件检查会覆盖相册期间记录的事件
                WifiPage.this.run(new Runnable() {
                    @Override public void run() {
                        try {
                            autoRoundAborted = false;
                            autoBatchOrigin = true;
                            boolean handled;
                            try { handled = autoTick(quiet, retries); } finally { autoBatchOrigin = false; }
                            boolean batchFailed = autoBatchFailed;
                            autoBatchFailed = false;
                            if (autoRoundAborted) {
                                // 相机整体拒绝 / 进不了回放态：本轮立刻停，按 4s / 8s / 12s（上限 30s）
                                // 退避后自动重试；连续 3 次仍没恢复就等下一次事件或手动同步。
                                tailStreak = 0;
                                autoChannel2Pending = false;
                                autoAbortStreak++;
                                long waitMs = Math.min(AUTO_COOLDOWN_MS, 4000L * autoAbortStreak);
                                autoCooldownUntil = SystemClock.uptimeMillis() + waitMs;
                                log("自动传输：本轮中止，退避 " + (waitMs / 1000) + "s（连续第 "
                                        + autoAbortStreak + " 次）");
                                if (!quiet && autoAbortStreak <= AUTO_ABORT_RETRY_MAX) {
                                    autoStatus("相机忙 · " + (waitMs / 1000) + " 秒后自动重试 · " + now());
                                    scheduleAutoCheck(waitMs + 100, 0, false);
                                } else {
                                    autoStatus("相机忙 · 稍后手动同步或重拍再试 · " + now());
                                    if (autoAbortStreak > AUTO_ABORT_RETRY_MAX) {
                                        log("自动传输：连续中止已到上限，等待下一次事件或手动同步");
                                    }
                                }
                                return;
                            }
                            autoAbortStreak = 0;
                            if (handled) {
                                // ★ 一批传完后相机往往还要过一两秒才把下一张放进待传队列，补一次「尾巴检查」，
                                //   最多连补两次，避免变成常驻轮询。仅 Lab 线需要（老机型一次 listAll 就是全量），
                                //   且有照片单独下载失败时不做尾巴检查，避免短时间反复重试同一张。
                                boolean lab = cam != null && cam.lab;
                                if (lab && !batchFailed && tailStreak < 2) {
                                    tailStreak++;
                                    if (!quiet) log("本批已传完，2.5s 后再查一次待传队列（补捞刚入队的下一张，第 "
                                            + tailStreak + " 次）");
                                    scheduleAutoCheck(2500, 1, quiet);
                                } else if (batchFailed) {
                                    tailStreak = 0;
                                    if (!quiet) log("本轮有照片下载失败，保留待下次事件重试（不做尾巴补查）");
                                } else {
                                    tailStreak = 0;
                                }
                                return;
                            }
                            if (retries > 0) {
                                long next = TransferRetryPlan.delayForRetry(
                                        TransferRetryPlan.MAX_RETRIES - retries);
                                if (!quiet) {
                                    log("待传队列暂为空，按退避重试 " + next + "ms（剩余 " + retries + " 次）");
                                    autoStatus("后台传输：队列暂为空 · " + next + "ms 后重查");
                                }
                                scheduleAutoCheck(next, retries - 1, quiet);
                            } else {
                                tailStreak = 0;
                                autoChannel2Pending = false;
                                if (!quiet) {
                                    log("本次事件重试结束，等待下一次新照片");
                                    autoStatus("本次事件重试结束，等待下一次新照片 · " + now());
                                }
                            }
                        } catch (Throwable t) {
                            log("自动传输调度异常：" + t);
                        } finally {
                            busy = false;
                        }
                    }
                });
            }
        }, Math.max(0, delayMs));
    }

    /**
     * 事件驱动的图库兜底（仅 Lab 线，且连接时图库基线已成功建立）。
     *
     * <p>官方 /auto-transfer/get-content-info 在 S9 上恒空；收到 AUTO_TRANSFER_OBJ / 快门结果等真实事件、
     * 且通道①与通道②都没拿到照片时，比对一次相机图库最新 {@link #AUTO_GALLERY_N} 张：
     * 只取账本没见过、且本地 Pictures/LumixHub 里还没有的 JPG / HEIF。本方法会短暂进入回放态，
     * 没有可下载照片时在 finally 里交还拍摄态；有照片时交给 drainPendingTransfers（它负责取完交还 rec）。</p>
     */
    private boolean autoGalleryCatchUp() {
        if (cam == null || !cam.lab || !camAlive || !autoGalleryBaselineReady) return false;
        boolean listed = false;
        boolean handedToDrain = false;
        try {
            log("自动传输：官方待传队列为空 → 比对相机图库最新 " + AUTO_GALLERY_N + " 张（一次性兜底）");
            // 不强制 playmode：图库接口自己会把相机带进回放态；下载前 drainPendingTransfers 会再确认回放态
            List<CamFile> latest = cam.listLatest(AUTO_GALLERY_N);
            listed = true;
            File dir = LumixCam.defaultDir();
            List<CamFile> fresh = new ArrayList<CamFile>();
            for (CamFile f : transferLedger.fresh(latest)) {
                // 自动传输只传 JPG / HEIF：RAW、视频记已见跳过，需要时进相机相册手动选
                if (f.video || f.isRawOnly()) {
                    transferLedger.recordSuccess(f.id);
                    continue;
                }
                File dest = new File(dir, f.name);
                if (dest.exists() && dest.length() > 0) {
                    transferLedger.recordSuccess(f.id);   // 本地已有：记已见，不重下
                    continue;
                }
                fresh.add(f);
            }
            if (fresh.isEmpty()) {
                log("自动传输兜底：图库最新 " + (latest == null ? 0 : latest.size()) + " 张里没有本地缺失的新照片");
                return false;
            }
            log("自动传输兜底：图库发现 " + fresh.size() + " 张本地缺失的新照片");
            handedToDrain = true;
            drainPendingTransfers(fresh, false);
            return true;
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
            log("自动传输图库兜底失败：" + msg);
            if (msg.contains("err_critical") || msg.contains("err_busy")) autoRoundAborted = true;
            return false;
        } finally {
            if (listed && !handedToDrain) {
                try { cam.returnToRec(); } catch (Throwable ignored) { }
            }
        }
    }

    /**
     * 取图前直接看相机的 camera_operating 状态，区分「普通单张」与「连拍/包围曝光整组」。
     *
     * <p>普通单张：通知到达时相机通常已拍完/空闲（false）→ 最多确认 220ms 就返回，不再等固定秒数；
     * 连拍/包围曝光：相机还在处理后续帧时 camera_operating 持续为 true → 等它整组拍完（变 false
     * 并连续确认两次）再统一取图，避免拍第一张就切回放把后面的曝光帧卡住。最多等 8s 兜底。</p>
     */
    private void waitCameraIdleBeforeDrain() {
        if (cam == null || !cam.lab) return;
        boolean op;
        try { op = cam.cameraOperating(); } catch (Throwable t) { op = false; }
        if (!op) {
            // 再确认一次（防正好卡在两帧间隙）：仍是空闲就立刻走普通单张路径
            try { Thread.sleep(220); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            try { op = cam.cameraOperating(); } catch (Throwable t) { op = false; }
            if (!op) {
                log("自动传输：相机已空闲（普通单张）→ 立即检查传输");
                return;
            }
        }
        long start = SystemClock.uptimeMillis();
        log("自动传输：相机仍在拍摄处理（连拍/包围曝光进行中）→ 等整组拍完再传");
        autoStatus("自动传输已开启 · 等相机拍完整组 · " + now());
        while (!closed && cam != null && cam.lab) {
            if (SystemClock.uptimeMillis() - start > 8000L) {
                log("等待相机拍完整组超时（8s）→ 不再等，继续检查");
                return;
            }
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            boolean still;
            try { still = cam.cameraOperating(); } catch (Throwable t) { still = false; }
            if (!still) {
                try { Thread.sleep(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                try { still = cam.cameraOperating(); } catch (Throwable t) { still = false; }
                if (!still) {
                    log("自动传输：相机已拍完整组（等待 " + (SystemClock.uptimeMillis() - start) + "ms）→ 开始分组检查");
                    return;
                }
            }
        }
    }

    /**
     * 一次自动传输检查（worker 线程；busy 已由 scheduleAutoCheck 在 UI 线程占住，本方法不碰锁）。
     *
     * <p>Lab 线只查官方通道：通道①「拍摄后自动待传」/auto-transfer/get-content-info；
     * 收到相机端发图通知时才查通道② /media/transfer/*（绝不周期轮询，它会切相机模式）。
     * 真正取图时由 drainPendingTransfers 统一切回放并在 finally 交还拍摄态。
     * 老机型线走图库比对（BLE 快门事件触发）。</p>
     *
     * @param quiet 后台兜底探测：队列为空 / 正常时不刷界面状态
     * @return true 表示本次事件已处理完（发现并处理了照片 / 老机型基线等）；
     *         false 只用于 Lab 线待传队列还空着，调用方据此做有界退避补查。
     */
    private boolean autoTick(boolean quiet, int retriesRemaining) {
        if (!hasAllFiles()) {
            if (!quiet) autoStatus("未授权「所有文件访问」，自动传输暂停");
            return true;
        }
        autoBatchFailed = false;
        if (!quiet) {
            log("自动传输：开始检查相机新照片");
            Diag.log("auto", "开始检查");
            autoStatus("后台传输：检查待传队列…");
        }
        if (cam.lab) {
            // ★ 不再等 camera_operating：实测包围曝光时相机会在每帧后保持 true 等 App 取走/确认，
            //   等它变 false 只会白等 8s 再切回放，反而把「拍一张卡住」拖得更久。改为直接走官方取图确认。
            boolean drained = false;
            try {
                // 通道①：拍摄后自动待传队列（查询本身不切模式；真正取图由 drain 统一切 play，取完交还 rec）
                for (int round = 0; round < 10; round++) {
                    if (autoRoundAborted) break;
                    List<CamFile> pending = cam.listAutoTransfers(50);
                    List<CamFile> fresh = transferLedger.fresh(pending);
                    if (!quiet || !fresh.isEmpty()) {
                        log("自动待传队列（第 " + (round + 1) + " 轮）：" + (pending == null ? 0 : pending.size())
                                + " 项，待下载 " + fresh.size() + " 项");
                    }
                    if (fresh.isEmpty()) {
                        if (!drained && !quiet) autoStatus("自动传输已开启 · 等待新照片 · " + now());
                        break;
                    }
                    boolean keepGoing = drainPendingTransfers(fresh, false);
                    drained = true;
                    if (!keepGoing) {
                        log("本轮中止 → 停止继续查询待传队列，进入冷却（不再请求相机）");
                        break;
                    }
                    if (autoBatchFailed) {
                        // 失败的照片不会进 seen；如果继续下一轮 listAutoTransfers，它会原样再出现被反复重试
                        log("本轮有照片下载失败 → 停止继续查询待传队列（保留待下次事件重试）");
                        break;
                    }
                }
                // 官方队列：AUTO_TRANSFER_OBJ（拍摄后自动传）与 IMAGE_TRANSFER_NOTIFICATION（相机端手动发图）
                // 都走 /media/transfer/count + info 取当前待传帧；只由事件触发一次，绝不周期轮询。
                // 下载后必须 /media/transfer/notify 确认——包围曝光时相机在每帧后等这个回执才拍下一帧。
                if ((autoChannel2Pending || autoObjTransferPending) && !autoRoundAborted) {
                    boolean fromObj = autoObjTransferPending && !autoChannel2Pending;
                    autoChannel2Pending = false;
                    autoObjTransferPending = false;
                    List<CamFile> q = null;
                    try {
                        q = cam.listPendingTransfers(50);
                    } catch (Throwable t) {
                        log("transfer 队列读取失败：" + t.getMessage());
                    }
                    List<CamFile> fresh = transferLedger.fresh(q);
                    log((fromObj ? "自动传输入队（transfer/info）" : "相机手动发图队列")
                            + "：" + (q == null ? 0 : q.size()) + " 项，待下载 " + fresh.size() + " 项");
                    if (!fresh.isEmpty()) {
                        boolean keepGoing = drainPendingTransfers(fresh, true);
                        drained = true;
                        if (!keepGoing) log("transfer 队列本轮中止 → 进入冷却");
                    }
                }
                if (!drained && !quiet && !autoRoundAborted && retriesRemaining <= 1) {
                    // 官方通道①在 S9 上恒空（真机实测）：事件后最后一两轮（约 7 秒）改用图库最新 N 张比对兜底
                    if (autoGalleryCatchUp()) drained = true;
                }
            } catch (Throwable t) {
                String msg = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
                log("后台待传队列失败：" + msg);
                autoStatus("后台传输失败：" + msg);
                if (msg.contains("err_critical") || msg.contains("err_busy")) autoRoundAborted = true;
            } finally {
                // 官方待传队列不进入图库；不得用 recmode 打断 AUTO_TRANSFER 会话。
                if (auto && (!quiet || drained)) CameraKeepService.start(a, "拍摄中 · 等待新照片自动传输");
            }
            return drained;
        }
        autoChannel2Pending = false;
        try {
            List<CamFile> list = cam.listAll(20);
            log("自动传输：相机列表返回 " + list.size() + " 条");
            autoStatus("实时传输：列表 " + list.size() + " 条，正在比对…");
            if (!autoPrimed) {
                transferLedger.prime(list);
                autoPrimed = true;
                log("自动传输基线：" + list.size() + " 个文件；之后新拍的会自动下载");
                autoStatus("实时传输：基线 " + list.size() + " 张 · 等新照片");
                Diag.log("auto", "基线建立完成：" + list.size() + " 条");
                return true;
            }
            List<CamFile> fresh = transferLedger.fresh(list);
            int n = 0;
            if (!fresh.isEmpty()) {
                inBatch = true;
                batchTotal = fresh.size();
                for (int i = 0; i < fresh.size(); i++) {
                    final CamFile f = fresh.get(i);
                    batchIndex = i + 1;
                    if (cancelRequested) {
                        log("用户已取消 → 本轮剩余 " + (fresh.size() - i) + " 张留到下次");
                        autoStatus("已取消 · 剩余 " + (fresh.size() - i) + " 张留到下次");
                        break;
                    }
                    if (transferLedger.giveUpIfHopeless(f.id)) {
                        log("跳过反复失败的照片：" + f.name + "（已失败 " + AutoTransferLedger.MAX_ITEM_FAILS + " 次，放弃）");
                        continue;
                    }
                    startTransfer("自动传输 " + f.name);
                    try {
                        log("自动传输：" + f.name);
                        cam.download(f, false, LumixCam.defaultDir(), progress());
                        transferLedger.recordSuccess(f.id);
                        n++;
                    } catch (Throwable t) {
                        String em = t.getMessage() == null ? "" : t.getMessage();
                        log("自动传输失败 " + f.name + "：" + em + "（保留，下次事件重试）");
                        if (em.contains("playmode") || em.contains("err_critical") || em.contains("err_busy")) {
                            log("自动传输：相机没进回放态 / 整体拒绝 → 中止本轮");
                            autoRoundAborted = true;
                            break;
                        }
                        transferLedger.recordFailure(f.id);
                        autoBatchFailed = true;
                    }
                }
                batchIndex = batchTotal;
                finishTransfer("自动传输完成：" + n + " / " + fresh.size() + " 张");
                inBatch = false;
            }
            if (n > 0) {
                log("自动传输完成：" + n + " 张");
                autoStatus("后台传输中 · 完成 " + n + " 张，保持当前拍摄态 · " + now());
            } else {
                autoStatus("实时传输：没有新照片 · " + now());
            }
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
            log("自动传输检查失败：" + msg);
            autoStatus("失败：" + msg + " · 稍后重试");
            if (msg.contains("err_critical") || msg.contains("err_busy")) autoRoundAborted = true;
        } finally {
            // ★★★ 交还拍摄态必须放在 finally（老机型 listAll 一抛异常也不能把相机留在回放/远程控制）。
            boolean back = false;
            try {
                if (cam != null) back = cam.returnToRec();
            } catch (Throwable ignored) { }
            log("自动传输后交还拍摄态：" + (back ? "ok" : "失败") + "（" + (cam == null ? "-" : cam.lineName()) + "）");
            if (cam != null && !cam.lab) {
                autoStatus(back ? "实时传输就绪 · 相机已回到拍摄态 · " + now()
                        : "相机仍在回放态 · 请在机身按快门半下切回拍摄 · " + now());
            }
        }
        return true;
    }

    private void showFiles() {
        if (galleryStatusTv != null) {
            galleryStatusTv.setText(cam == null ? "未连接相机"
                    : (cam.model + " · " + files.size() + " 个文件"));
        }
        log("相机文件：" + files.size() + " 个（相册里查看）");
    }

    private void downloadSelected(final java.util.List<CamFile> list) {
        if (!hasAllFiles()) { needPerm(); return; }
        if (list == null || list.isEmpty()) return;
        if (busy) { log("上一个操作还没结束"); return; }
        busy = true;
        run(new Runnable() {
            @Override public void run() {
                int ok = 0, fail = 0, skip = 0;
                inBatch = true;
                batchTotal = list.size();
                Diag.log("dl", "批量下载开始：选中 " + list.size() + " 项");
                try {
                    for (int i = 0; i < list.size(); i++) {
                        CamFile f = list.get(i);
                        batchIndex = i + 1;
                        // ★ 这里**绝不能**沿用自动传输的过滤条件。
                        //   自动传输只关心相机刚拍的 JPG，跳过视频和 RAW 是对的；
                        //   但这里是用户自己勾选的文件 —— 勾了 .RW2 就必须下 .RW2。
                        //   原来那行 `if (f.video || f.isRawOnly()) continue;` 让
                        //   "批量下载只下了一张（那唯一的 JPG）、RAW 永远下不来"。
                        // 视频：手动勾选可以下载原片（只走手动相册；自动传输仍然跳过视频）。
                        if (f.video && f.originalUrl == null) {
                            skip++;
                            Diag.log("dl", "跳过视频 " + f.name + "（没有原片地址）");
                            continue;
                        }
                        // 纯 RAW 条目（S9 待传队列会把 P1090728 拆成 JPG + RW2 两条）：
                        // originalUrl 是 null，只有 rawUrl，必须按 RAW 通道取。
                        final boolean asRaw = !f.video && f.rawUrl != null && f.originalUrl == null;
                        startTransfer((f.video ? "[视频] " : (asRaw ? "[RAW] " : "")) + f.name);
                        Diag.log("dl", "批量 " + batchIndex + "/" + list.size()
                                + " → " + f.name + (f.video ? "（视频通道）" : (asRaw ? "（RAW 通道）" : "（JPG 通道）"))
                                + " size=" + f.size);
                        try {
                            cam.download(f, asRaw, LumixCam.defaultDir(), progress());
                            ok++;
                            Diag.log("dl", "完成 " + f.name);
                        } catch (Throwable t) {
                            fail++;
                            Diag.log("dl", "失败 " + f.name + "：" + t.getMessage());
                            log("下载失败 " + f.name + "：" + t.getMessage());
                        }
                    }
                    batchIndex = batchTotal;
                    String msg = "批量完成：成功 " + ok + " 个"
                            + (fail > 0 ? " · 失败 " + fail : "")
                            + (skip > 0 ? " · 跳过 " + skip : "");
                    finishTransfer(msg);
                    Diag.log("dl", msg + "（共 " + list.size() + " 项）");
                    log(msg);
                } finally {
                    inBatch = false;
                    busy = false;
                }
            }
        });
    }

    private LumixCam.Log logSink() {
        return new LumixCam.Log() {
            @Override public void line(String s) { log(s); }
        };
    }

    private void startTransfer(String name) {
        photoTransfer = true;
        transferName = name == null ? "" : name;
        lastNotifyPct = -1;
        CameraKeepService.progress(a, "正在准备 " + transferName, 0);
        ui.post(new Runnable() {
            @Override public void run() {
                try { a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); }
                catch (Throwable ignored) { }
            }
        });
        // ★ 进度条挂在 Activity 的 content 上（TransferHud），不是本页 root 里。
        //   否则用户一离开「相机连接」页就再也看不到进度，只看到相机说"正在传输"。
        final String t = (batchTotal > 0 ? "[" + batchIndex + "/" + batchTotal + "] " : "")
                + transferName + " · 准备中";
        ui.post(new Runnable() {
            @Override public void run() {
                TransferHud.show(a, t, inBatch || batchTotal > 1, new Runnable() {
                    @Override public void run() {
                        cancelRequested = true;
                        log("用户点了取消：本张传完就停止本轮");
                        autoStatus("正在取消 · 本张传完就停");
                    }
                });
            }
        });
    }

    private void updateTransfer(final long done, final long total) {
        final int pct = total > 0 ? (int) Math.min(100, done * 100 / total) : -1;
        final String text = (batchTotal > 0 ? "[" + batchIndex + "/" + batchTotal + "] " : "")
                + transferName
                + String.format(Locale.US, "  %.1f/%.1f MB",
                    done / 1048576.0, total > 0 ? total / 1048576.0 : 0);
        if (pct >= 0 && (lastNotifyPct < 0 || pct >= lastNotifyPct + 5 || pct == 100)) {
            lastNotifyPct = pct;
            CameraKeepService.progress(a, text, pct);
        }
        ui.post(new Runnable() {
            @Override public void run() { TransferHud.update(text, pct); }
        });
    }

    private void finishTransfer(final String msg) {
        boolean more = batchTotal > 0 && batchIndex < batchTotal && !cancelRequested;
        if (more) {
            ui.post(new Runnable() {
                @Override public void run() {
                    TransferHud.update("完成一张，继续下一张…", 100);
                }
            });
        } else {
            ui.post(new Runnable() {
                @Override public void run() { TransferHud.finish(msg); }
            });
        }
        CameraKeepService.progress(a, msg, 100);
        if (!more) {
            photoTransfer = false;
            ui.post(new Runnable() {
                @Override public void run() {
                    try { a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); }
                    catch (Throwable ignored) { }
                }
            });
        }
    }

    private void autoStatus(final String s) {
        ui.post(new Runnable() { @Override public void run() {
            if (autoStateTv != null) autoStateTv.setText(s);
            if (transferDot != null) {
                try { transferDot.setBackground(dotBg(toneOfTransfer(s))); }
                catch (Throwable ignored) { }
            }
        } });
    }

    /** 状态点：语义色只表示状态，不做装饰。 */
    private GradientDrawable dotBg(int tone) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(Ui.toneColor(tone));
        return g;
    }

    /** 连接状态点的语义色。 */
    private static int toneOfState(String s) {
        if (s == null) return Ui.TONE_NEUTRAL;
        if (s.contains("失败") || s.contains("错误") || s.contains("异常") || s.contains("中断"))
            return Ui.TONE_ERR;
        if (s.contains("已连接") || s.contains("就绪")) return Ui.TONE_OK;
        if (s.contains("正在") || s.contains("连接中") || s.contains("握手")
                || s.contains("扫描") || s.contains("等待") || s.contains("重试")
                || s.contains("不稳定")) return Ui.TONE_WARN;
        return Ui.TONE_NEUTRAL;
    }

    /** 传输状态点的语义色。 */
    private static int toneOfTransfer(String s) {
        if (s == null) return Ui.TONE_NEUTRAL;
        if (s.contains("失败") || s.contains("中止") || s.contains("未授权") || s.contains("拒绝"))
            return Ui.TONE_ERR;
        if (s.contains("自动传输已开启") || s.contains("自动传输已就绪")
                || s.contains("自动传输已恢复")) return Ui.TONE_OK;
        if (s.contains("传输中") || s.contains("正在") || s.contains("检查")
                || s.contains("比对") || s.contains("等待")) return Ui.TONE_WARN;
        if (s.contains("就绪") || s.contains("完成") || s.contains("最新")) return Ui.TONE_OK;
        return Ui.TONE_NEUTRAL;
    }

    private void startKeepAlive() {
        if (keepAliveThread != null) return;
        keepAliveThread = new Thread(new Runnable() {
            @Override public void run() {
                int fails = 0;
                int bleTick = 0;
                while (!closed) {
                    try { Thread.sleep(2500); } catch (InterruptedException e) { break; }
                    // BLE 心跳续活：相机约 20 秒收不到 BLE 交互就会主动断链路
                    // （日志里表现为 status=34 / LMP 超时）。ping() 早就写好了却一直没人调，
                    // 结果只要在相册里待久一点，BLE 必断、自动传输通知也跟着断。
                    try {
                        CamBle b = ble;
                        if (b != null && b.ready() && ++bleTick >= 2) {
                            bleTick = 0;
                            b.ping();
                        }
                    } catch (Throwable ignored) { }
                    if (cam != null && !LivePage.isOpen() && !busy && !inBatch) {
                        boolean ok = false;
                        try { ok = cam.keepAlive(); } catch (Throwable ignored) { }
                        if (ok) {
                            fails = 0;
                            camAlive = true;
                            // 自动传输开启时：Lab 线每隔 ~30s 安静兜底查一次官方待传队列
                            if (auto) transferWatchTick();
                        } else {
                            fails++;
                            if (fails >= 3) {
                                camAlive = false;
                                state("相机连接中断：请重新连接（不会自动反复认证）");
                            }
                        }
                    }
                }
            }
        }, "lumix-keepalive");
        keepAliveThread.setDaemon(true);
        keepAliveThread.start();
    }

    /**
     * 手动兜底同步：直接比对相机相册与本地文件，把本地缺失的照片拉下来。
     *
     * <p>走 /media/gallery/* + /media/image，会把相机短暂切到回放态，结束后再交还拍摄态。
     * 用途：自动待传通道被相机锁住、或蓝牙通知丢了时的最后一招 —— 不依赖任何通知和
     * cammode 判断，只看"本地有没有这个文件"。</p>
     */
    private void syncFromGallery() {
        if (cam == null || !camAlive) { log("手动同步：相机未连接"); autoStatus("相机未连接 · 无法同步"); return; }
        if (busy) { log("手动同步：正在传输，稍后再试"); return; }
        if (!hasAllFiles()) { autoStatus("未授权「所有文件访问」，无法保存照片"); return; }
        busy = true;
        autoStatus("正在比对相机相册…（会短暂进入回放态）");
        run(new Runnable() {
            @Override public void run() {
                try {
                    log("手动同步：开始比对相机相册");
                    List<CamFile> list = cam.listLatest(300);
                    File dir = LumixCam.defaultDir();
                    List<CamFile> fresh = new ArrayList<CamFile>();
                    for (CamFile f : list) {
                        if (f.video || f.isRawOnly()) continue;
                        // 本地已有同名文件就不再重复下载，所以 App 重启丢了 seen 也不会重下一遍。
                        File dest = new File(dir, f.name);
                        if (dest.exists() && dest.length() > 0) continue;
                        fresh.add(f);
                    }
                    log("手动同步：相机 " + list.size() + " 张，本地缺失 " + fresh.size() + " 张");
                    if (fresh.isEmpty()) {
                        autoStatus("已是最新 · 相机里没有本地缺失的照片");
                    } else {
                        drainPendingTransfers(fresh, false);
                    }
                } catch (Throwable t) {
                    log("手动同步失败：" + t.getMessage());
                    autoStatus("手动同步失败：" + t.getMessage());
                } finally {
                    try { cam.returnToRec(); } catch (Throwable ignored) { }
                    busy = false;
                }
            }
        });
    }

    /**
     * 后台兜底（只对 Lab 线）：约每 30 秒安静地查一次官方待传队列（/auto-transfer/get-content-info）。
     * 这个查询不切相机模式，只用来兜住「BLE 通知丢了 / 没连 BLE」漏掉的新照片。
     *
     * <p>刻意不做两件事：① 不轮询 /media/transfer/count（实测它本身会把相机从 rec 切到 play，
     * 几秒一次就把拍摄模式踢掉）；② 不周期做图库比对（要把相机切进回放态，会打断机身拍摄）。
     * 漏网的照片由「同步新照片」按钮手动兜底，或下一次 BLE 事件触发。</p>
     */
    private void transferWatchTick() {
        if (!auto || closed || cam == null || !cam.lab || !camAlive) return;
        if (CameraFilesPage.isOpen() || LivePage.isOpen()) return;   // 页面自己在读，别抢
        if (autoCheckScheduled || busy || inBatch) return;
        if (SystemClock.uptimeMillis() < autoCooldownUntil) return;
        final int tick = ++fallbackTick;
        if (tick % 12 != 0) return;             // 每 12 次心跳（约 30 秒）安静查一次
        scheduleAutoCheck(0, 0, true);
    }

    /** 后台兜底计数：每 12 次心跳（约 30 秒）查一次官方待传队列。 */
    private int fallbackTick;

    private LumixCam.Progress progress() {
        return new LumixCam.Progress() {
            private long lastLog, lastUi;
            @Override public void on(long done, long total) {
                long now = System.currentTimeMillis();
                if (now - lastUi > 150) {
                    lastUi = now;
                    updateTransfer(done, total);
                }
                if (now - lastLog > 1000) {
                    lastLog = now;
                    String s = total > 0
                            ? String.format(Locale.US, "  %d%%  %.1f/%.1f MB", done * 100 / total,
                                done / 1048576.0, total / 1048576.0)
                            : String.format(Locale.US, "  %.1f MB", done / 1048576.0);
                    log(s);
                }
            }
        };
    }

    // ---------------- 日志 ----------------

    private void run(Runnable r) {
        try { worker.execute(r); } catch (Throwable t) { log("任务提交失败：" + t); busy = false; }
    }

    private void toggleLog() {
        logExpanded = !logExpanded;
        applyLogVisibility();
        if (logExpanded && pageScroll != null && logCard != null) {
            pageScroll.post(new Runnable() {
                @Override public void run() {
                    try { pageScroll.smoothScrollTo(0, Math.max(0, offsetInScroll(logCard))); }
                    catch (Throwable ignored) { }
                }
            });
        }
    }

    /** 诊断日志整组的显隐：标签与卡片一起收放，不留悬空的分组标题。 */
    private void applyLogVisibility() {
        if (!AppSettings.diagLog()) {
            if (logGroup != null) logGroup.setVisibility(View.GONE);
            return;
        }
        if (logCard != null) logCard.setVisibility(View.VISIBLE);
        if (logScroll != null) logScroll.setVisibility(View.VISIBLE);
        if (logGroup != null) logGroup.setVisibility(logExpanded ? View.VISIBLE : View.GONE);
        if (logTitle != null) logTitle.setText(logExpanded ? "诊断日志 · 收起" : "诊断日志");
    }

    /** 子视图在滚动内容里的纵向偏移（日志卡嵌在右栏里，getTop 不再是页面偏移）。 */
    private int offsetInScroll(View v) {
        int y = 0;
        try {
            View cur = v;
            while (cur != null && cur != pageScroll) {
                y += cur.getTop();
                ViewParent p = cur.getParent();
                cur = (p instanceof View) ? (View) p : null;
            }
            // 内容列自带顶部内边距，getTop 序列里没有它
            View body = pageScroll != null && pageScroll.getChildCount() > 0
                    ? pageScroll.getChildAt(0) : null;
            if (body != null) y += body.getPaddingTop();
        } catch (Throwable ignored) { }
        return y;
    }

    private void log(final String s) {
        android.util.Log.d("darkroomWifi", s);
        if (!AppSettings.diagLog()) return;     // 诊断日志默认关闭：不写文件、不占页内日志
        Diag.log("wifi", s);
        ui.post(new Runnable() {
            @Override public void run() {
                if (logTv == null) return;
                if (!logExpanded && (s.contains("失败") || s.contains("异常")
                        || s.contains("错误") || s.contains("EPERM"))) {
                    logExpanded = true;
                    applyLogVisibility();
                }
                logTv.append("[" + now() + "] " + s + "\n");
                if (logScroll != null) logScroll.post(new Runnable() {
                    @Override public void run() { logScroll.fullScroll(View.FOCUS_DOWN); }
                });
            }
        });
    }

    private static String readable(String s) {
        if (s == null) return "";
        if (s.equals("连接中")) return "正在连接蓝牙…";
        if (s.equals("已连接")) return "蓝牙已连接，正在登记相机…";
        if (s.equals("搜索中")) return "正在扫描附近的相机…";
        if (s.equals("已断开")) return "蓝牙已断开";
        if (isCamRefused(s)) return "相机拒绝了连接（远程控制残留）· 详见诊断日志";
        return s;
    }

    /** 相机拒绝鉴权（Lab /auth 回 err_critical）：状态栏与弹窗都要认得它。 */
    private static boolean isCamRefused(String s) {
        if (s == null) return false;
        return s.contains("err_critical") || (s.contains("/auth") && s.contains("被拒"));
    }

    /**
     * 弹窗文案：把协议原文换成用户能照着做的话。
     *
     * <p>★ 原来这里直接把 {@code Lab /auth 被拒：code=400 message=err_critical {"Header":...}}
     * 甩给用户看，没人知道该干什么。相机拒绝鉴权只有一种现实原因：机身还停在远程控制态
     * （上一次连接没干净退出），必须在机身上退出或重启相机。</p>
     */
    private static String dialogText(String s) {
        String r = readable(s);
        if (!isCamRefused(s)) return r;
        return "相机拒绝了连接请求。\n"
             + "通常是相机还停在「远程控制」状态（上次连接没有干净退出）。\n"
             + "请在相机上退出远程控制（切到拍摄/回放再切回），回到本页重试，不用关机。\n"
             + "（原始错误已写进「诊断日志」）";
    }

    private void state(String raw) {
        final String s = readable(raw);
        ui.post(new Runnable() {
            @Override public void run() {
                if (stateTv != null) stateTv.setText(s);
                if (statusDot != null) {
                    try { statusDot.setBackground(dotBg(toneOfState(s))); }
                    catch (Throwable ignored) { }
                }
                if (statusSpinner != null) {
                    boolean busy = s.contains("正在") || s.contains("连接中") || s.contains("握手")
                            || s.contains("扫描") || s.contains("等待") || s.contains("重试")
                            || s.contains("不稳定");
                    statusSpinner.setVisibility(busy ? View.VISIBLE : View.GONE);
                }
            }
        });
    }

    private void armConn() { connDialogArmed = true; }

    /** 可见的连接状态弹窗：正在连接 / 已连接 / 失败。 */
    private void connState(String raw) {
        final String s = readable(raw);

        state(s);
        if (!connDialogArmed) return;
        ui.post(new Runnable() {
            @Override public void run() {
                try {
                    if (connDialog == null) {
                        // 自绘暗色进度弹窗：系统 AlertDialog 在黑底页面里会弹出浅色框。
                        final Dialog d = new Dialog(a);
                        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

                        LinearLayout box = Ui.vbox(a);
                        box.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGH, Ui.R_XL));
                        int pad = Ui.dp(a, Ui.S6);
                        box.setPadding(pad, pad, pad, Ui.dp(a, Ui.S4));

                        box.addView(Ui.text(a, "连接相机", 17, M3.ON_SURFACE, true), Ui.lp(-1, -2));

                        LinearLayout line = Ui.hbox(a);
                        connSpin = new ProgressBar(a, null, android.R.attr.progressBarStyleSmall);
                        connSpin.setIndeterminate(true);
                        try {
                            connSpin.setIndeterminateTintList(ColorStateList.valueOf(M3.PRIMARY));
                        } catch (Throwable ignored) { }
                        line.addView(connSpin, Ui.lpMargin(a, Ui.dp(a, 18), Ui.dp(a, 18), 0, Ui.S1, Ui.S3, 0));
                        connMsg = Ui.text(a, dialogText(s), 14, M3.ON_SURFACE_VARIANT, false);
                        connMsg.setMaxLines(6);
                        connMsg.setEllipsize(TextUtils.TruncateAt.END);
                        line.addView(connMsg, Ui.lp(0, -2, 1));
                        box.addView(line, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));

                        TextView close = Ui.button(a, "关闭", Ui.BTN_TEXT, new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                try { d.dismiss(); } catch (Throwable ignored) { }
                            }
                        });
                        LinearLayout closeRow = Ui.hbox(a);
                        closeRow.setGravity(Gravity.END);
                        closeRow.addView(close, Ui.lp(-2, Ui.dp(a, Ui.TOUCH)));
                        box.addView(closeRow, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

                        d.setContentView(box);
                        d.setCanceledOnTouchOutside(true);
                        d.setOnDismissListener(new DialogInterface.OnDismissListener() {
                            @Override public void onDismiss(DialogInterface di) {
                                connDialog = null;
                                connDialogArmed = false;
                            }
                        });
                        connDialog = d;
                        d.show();
                        Window w = d.getWindow();
                        if (w != null) {
                            w.setBackgroundDrawable(new ColorDrawable(0x00000000));
                            int screenW = Ui.screenWidthPx(a);
                            int maxW = Ui.dp(a, 420);
                            w.setLayout(Math.min(maxW, (int) (screenW * 0.92f)),
                                    WindowManager.LayoutParams.WRAP_CONTENT);
                            w.setGravity(Gravity.CENTER);
                            WindowManager.LayoutParams lp = w.getAttributes();
                            lp.dimAmount = 0.6f;
                            w.setAttributes(lp);
                            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                        }
                    }
                    if (connMsg != null) connMsg.setText(dialogText(s));
                    boolean finalOk = s.startsWith("已连接 · ");
                    boolean done = finalOk || s.contains("失败")
                            || s.contains("超时") || s.contains("错误") || s.contains("拒绝");
                    if (connSpin != null) connSpin.setVisibility(done ? View.GONE : View.VISIBLE);
                    if (finalOk) {
                        ui.postDelayed(new Runnable() {
                            @Override public void run() { dismissConn(); }
                        }, 1200);
                    }
                } catch (Throwable ignored) { }
            }
        });
    }

    private void dismissConn() {
        try {
            if (connDialog != null) {
                connDialog.dismiss();
                connDialog = null;
            }
            connDialogArmed = false;
        } catch (Throwable ignored) { }
    }

    private void copyLog() {
        try {
            ClipboardManager cb = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
            cb.setPrimaryClip(ClipData.newPlainText("lumix-wifi-log", logTv.getText().toString()));
            UiDialog.snack(a, "日志已复制");
        } catch (Throwable t) {
            UiDialog.snack(a, "复制失败：" + t);
        }
    }

    private void needPerm() {
        log("未授予「所有文件访问」：写 Pictures/LumixHub 会 EPERM，下载无法开始");
        if (permDialogShown) return;
        permDialogShown = true;
        try {
            UiDialog.confirm(a, "需要「所有文件访问」",
                    "相机的 JPG / RW2 要写到 Pictures/LumixHub。"
                    + "没有这个权限，系统会拒绝创建 .part 文件，下载和自动传输都会失败。",
                    "去授权", new Runnable() {
                        @Override public void run() { openAllFiles(); }
                    },
                    "取消", new Runnable() {
                        @Override public void run() { permDialogShown = false; }
                    });
        } catch (Throwable t) {
            log("弹授权提示失败：" + t);
            permDialogShown = false;
        }
    }

    private void openAllFiles() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            i.setData(Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
        } catch (Throwable t) {
            try { a.startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); }
            catch (Throwable t2) { log("请到系统设置里手动授予所有文件访问"); }
        }
    }

    private boolean hasAllFiles() {
        return Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
    }

    private static String now() {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    }
}

