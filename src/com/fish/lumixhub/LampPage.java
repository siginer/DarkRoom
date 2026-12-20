package com.fish.lumixhub;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.fish.NativeRes;
import com.fish.lumixhub.lamp.Lamp;
import com.fish.lumixhub.wifi.CamBle;
import com.fish.lumixhub.wifi.LumixCam;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 灯光控制：把 LumixFlash 1.19 的拍摄页搬进 darkroom。
 *
 * <p>连接不另起一套：相机继续用 HUB 的 CamBle / LumixCam（S9 走 Wi-Fi），
 * 闪光灯继续用 HUB 的 Lamp（Insta360 CE80/CE81/CE82）。这里只负责
 * 「大快门盘 + TTL 自动 + 三档预设 + 闪光/快门时序 + 常亮辅助对焦」。</p>
 *
 * <p>0.5.45 界面层改造：走 {@link Ui} / {@link UiDialog} / {@link M3} 设计系统。
 * 分栏按「控制放侧边」（{@link Ui#sideMode}：真横屏且够宽）判断：横屏左栏是拍摄主区
 * （大圆盘 + 预设 + 参数 + 时序条）、右栏是连接与自检；竖屏（含 800dp 的平板竖屏）
 * 保持单列，顺序不变。拍摄算法、时序、节流与线程模型一律不动。</p>
 */
public final class LampPage {

    private static LampPage I;

    /** 参考 LumixFlash：04→05 估算 300ms，曝光前再留 200ms 余量。 */
    private static final int RELEASE_MS = 300;
    private static final int MARGIN_MS = 200;
    private static final int MIN_GAP_MS = 800;

    private static final String[][] BUILTIN = {
            {"快闪", "100", "100", "-100",
                    "半按快门时按下遥控按钮：灯亮 100 ms，闪光节点提前 100 ms，适用于缩短闪光延迟的瞬间抓拍。"},
            {"正常拍摄", "100", "800", "0",
                    "灯与快门同步触发：灯亮 800 ms，覆盖对焦至曝光全过程。"},
            {"极暗模式", "100", "1800", "-300",
                    "适用于暗光场景：灯亮 1.8 秒，闪光节点提前 300 ms，为对焦与曝光预留充足时间。"}
    };

    /** 宽屏双栏时，左栏（拍摄主区）占的宽度比例。 */
    private static final float PANE_LEFT = 0.58f;

    private final Activity a;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService shotPool = Executors.newSingleThreadExecutor();
    private final Runnable refresh = new Runnable() {
        @Override public void run() { refreshUi(); }
    };
    private final Runnable camTick = new Runnable() {
        @Override public void run() {
            refreshCameraCard();
            refreshPreLightCard();
            ui.postDelayed(this, 1000);
        }
    };

    // ---- 连接区 ----
    private TextView camStateTv, camInfoTv;
    private TextView lampStateTv, lampInfoTv;
    private View camDot, lampDot;
    private TextView connectBtn, disconnectBtn;
    /** 设备区：现在挂在闪光灯连接卡片里（不是独立卡片），扫描 / 有设备时才显示 */
    private LinearLayout deviceCard, deviceBox;
    /** 这一页点过「扫描」：之后即使一个设备都没有也把设备区留着并写清结果，不再静默消失 */
    private boolean scanTried;
    private TextView scanBtn, scanHintTv;
    /** 上一次渲染的设备清单指纹；没变就不重建，免得扫描中把用户正要点的行换掉 */
    private String devSig = "";

    // ---- 实验：半按预亮 ----
    private Ui.SwitchRow preLightRow;
    private LinearLayout preLightSettings;
    /** 展开区里按时源显隐的两块：补光灯（自动灭灯 + 补光灯亮度）/ 灯珠（自动脉宽 + 灯珠亮度）。 */
    private LinearLayout preLightFillBox, preLightFlashBox;
    private TextView preLightLatencyTv;

    // ---- 拍摄主区 ----
    private Ui.Segmented modeSeg;
    private TextView presetHint, shotState;
    private LinearLayout presetRow;
    private final TextView[] presetChips = new TextView[BUILTIN.length];
    private final boolean[] presetChipOn = new boolean[BUILTIN.length];
    private final List<TextView> customChips = new ArrayList<TextView>();
    private final List<String[]> customData = new ArrayList<String[]>();
    private final List<Boolean> customChipOn = new ArrayList<Boolean>();
    private int selectedPreset = -1;
    private String selectedCustom = null;

    private Ui.Slider pBright, pPulse, pLead;
    private TimelineView timeline;
    private TextView timingText;
    private ShutterView shutter;
    /** 页面滚动容器。 */
    private ScrollView pageScroll;
    /** 页面正文列：旋转后按新方向改左右内边距。 */
    private LinearLayout pageBody;
    /** 三块内容：连接状态 / 拍摄主区 / 自检与设备（旋转时整体搬，不重建）。 */
    private LinearLayout statusCol, shootCol, checkCol;
    /** 双栏时的右栏容器（连接 + 自检）。 */
    private LinearLayout rightCol;
    /** 承载三块内容的容器：单列时竖排，双栏时横排。 */
    private LinearLayout paneHost;

    private TextView fillChip;
    private boolean fillChipOn = false;
    private String fillChipLabel = "";

    private SensorManager sensorMgr;
    private Sensor lightSensor;
    private volatile float lux = -1f;

    private long lastFire;
    private String lastResult = "";

    private final SensorEventListener lightListener = new SensorEventListener() {
        @Override public void onSensorChanged(SensorEvent e) {
            if (e == null || e.values == null || e.values.length == 0) return;
            lux = e.values[0];
            Lamp l = Lamp.get();
            if (l != null && l.ttlAuto()) {
                refreshParamDisplay();
                paintPresets();
            } else {
                updateTiming();
            }
        }
        @Override public void onAccuracyChanged(Sensor s, int accuracy) { }
    };

    private LampPage(Activity act) {
        a = act;
        root = new FrameLayout(act);
        root.setBackgroundColor(M3.BG);
        // 页面根自己接住触摸，避免点在空白处穿透到下层页面
        root.setClickable(true);
        root.setFocusable(true);
    }

    public static void open(Activity act) {
        if (act == null) return;
        Diag.log("lamp", "open() 进入");
        try {
            NativeRes.init(act);
            Lamp.init(act);
            if (I != null && I.a == act && I.root.getParent() != null) {
                Diag.log("lamp", "open() 复用已有页面");
                I.root.bringToFront();
                return;
            }
            // 进灯光页一律关闭：默认关，且要亮必须重新开启并点「确定」
            PreLightRunner.init(act);
            PreLightRunner.setEnabled(act, false);
            final LampPage p = new LampPage(act);
            p.build();
            p.connectRememberedLamp();
            I = p;
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            M3.setRotatable(p.root, new M3.Rotatable() {
                @Override public void onRotated() { p.onRotated(); }
            });
            M3.enter(p.root);
            Lamp.watch(p.refresh);
            p.startSensor();
            p.refreshUi();
            p.prepareCameraForShot();
            p.ui.post(p.camTick);
            Diag.log("lamp", "open() 结束");
        } catch (Throwable t) {
            Diag.log("lamp", "open() 抛异常：" + t);
            snack(act, "打开灯光控制失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    public static void closePage() {
        if (I == null) return;
        I.stopSensor();
        I.ui.removeCallbacks(I.camTick);
        Lamp.unwatch(I.refresh);
        try { FloatingShot.hide(); } catch (Throwable ignored) { }
        try { I.shotPool.shutdownNow(); } catch (Throwable ignored) { }
        M3.clearRotatable(I.root);
        M3.exitAndRemove(I.root);
        I = null;
    }

    public static void onPermissionResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != 4001 || I == null) return;
        boolean ok = grantResults.length > 0;
        for (int r : grantResults) if (r != PackageManager.PERMISSION_GRANTED) ok = false;
        if (ok) I.scanNow();
        else I.lampInfoTv.setText("需要蓝牙权限才能搜索闪光灯");
    }

    public static void triggerShotStatic() {
        if (I != null) I.fireShot();
    }

    // ==================== 页面 ====================

    private void build() {
        LinearLayout col = Ui.vbox(a);

        Ui.AppBar bar = Ui.appBar(a, "灯光控制", new Runnable() {
            @Override public void run() { closePage(); }
        });
        bar.addIcon(M3Icon.INFO, new View.OnClickListener() {
            @Override public void onClick(View v) { showHelp(); }
        });
        col.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        ScrollView sc = new ScrollView(a);
        pageScroll = sc;
        sc.setFillViewport(true);
        sc.setVerticalScrollBarEnabled(false);
        sc.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        LinearLayout body = Ui.vbox(a);
        pageBody = body;
        int pad = Ui.dp(a, Ui.sideMode(a) ? Ui.S6 : Ui.S4);
        body.setPadding(pad, Ui.dp(a, Ui.S2), pad, Ui.dp(a, Ui.S7));
        sc.addView(body, new ScrollView.LayoutParams(-1, -2));
        col.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));

        // 定位说明已收进顶栏「?」（showHelp）：常驻副标题删掉，页面更清爽

        // 三块内容：连接状态 / 拍摄主区 / 自检与设备
        statusCol = buildStatusCol();
        shootCol = buildShootCol();
        checkCol = buildCheckCol();
        rightCol = Ui.vbox(a);
        paneHost = Ui.vbox(a);
        body.addView(paneHost, new LinearLayout.LayoutParams(-1, -2));
        applyPaneLayout();

        // 旧版本可能存了任意值（如 663ms）；归到最近档位，界面和实际一致
        Lamp l = Lamp.get();
        if (l != null) {
            l.setBright(pBright.value());
            l.setPulse(pPulse.value());
            l.setLead(pLead.value());
        }

        root.addView(col, new FrameLayout.LayoutParams(-1, -1));

        detectPreset();
        paintPresets();
        refreshParamDisplay();
    }

    /**
     * 按当前方向摆三块内容。
     *
     * <p>★ 只有横屏（{@link Ui#sideMode}：真横屏且够宽）才分左右双栏：左拍摄主区、
     * 右连接与自检。竖屏（含 800dp 的平板竖屏）保持单列，顺序不变 ——
     * 竖屏也走双栏会把 800dp 的宽度切掉一半，大圆盘和参数互相挤。</p>
     *
     * <p>只搬子视图 + 改 LayoutParams，三块内容本身不重建。</p>
     */
    private void applyPaneLayout() {
        if (paneHost == null) return;
        detach(shootCol);
        detach(statusCol);
        detach(checkCol);
        detach(rightCol);
        paneHost.removeAllViews();
        if (Ui.sideMode(a)) {
            paneHost.setOrientation(LinearLayout.HORIZONTAL);
            paneHost.setGravity(Gravity.TOP);
            rightCol.addView(statusCol, new LinearLayout.LayoutParams(-1, -2));
            rightCol.addView(checkCol, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
            paneHost.addView(shootCol, new LinearLayout.LayoutParams(0, -2, 1f));
            // 右栏宽度与人像 / 专业调色 / HDR / 取景统一（30%，夹 320–420dp）
            paneHost.addView(rightCol, Ui.lpMargin(a, Ui.rightColumnWidth(a), -2, Ui.S4, 0, 0, 0));
        } else {
            paneHost.setOrientation(LinearLayout.VERTICAL);
            paneHost.setGravity(Gravity.CENTER_HORIZONTAL);
            paneHost.addView(statusCol, new LinearLayout.LayoutParams(-1, -2));
            paneHost.addView(shootCol, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
            paneHost.addView(checkCol, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
        }
    }

    /** 把视图从旧父容器摘下来（重排只是搬视图，不重建）。 */
    private static void detach(View v) {
        try {
            if (v == null) return;
            ViewGroup p = (ViewGroup) v.getParent();
            if (p != null) p.removeView(v);
        } catch (Throwable ignored) { }
    }

    /**
     * 有记忆地址就尝试直连（和 HUB 原来的灯控页一致）。
     *
     * <p>只在首次打开时做一次：旋转重排会重建视图，绝不能借机再发一次连接，
     * 那会打断用户正在进行的扫描 / 连接。</p>
     */
    private void connectRememberedLamp() {
        try {
            Lamp l = Lamp.get();
            if (l == null || l.mac().length() == 0) return;
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    Lamp x = Lamp.get();
                    if (x != null && !x.ready()) x.connect();
                }
            }, 500);
        } catch (Throwable t) {
            Diag.log("lamp", "直连记忆中的闪光灯失败：" + t);
        }
    }

    /**
     * 屏幕转了：按新方向重排界面。
     *
     * <p>就地重排，不碰会话：正在进行的扫描 / 连接 / 闪光联动都由
     * Lamp / CamBle / LumixCam 持有，与视图树无关，重排不会打断它们，
     * 也不会重新发起任何网络 / 蓝牙请求。</p>
     */
    private void onRotated() {
        try {
            if (I != this) return;                    // 页面已关闭
            if (root == null || root.getParent() == null) return;
            if (root.isInLayout()) {                  // 正在布局中：排队，别让 requestLayout 被吞掉
                root.post(new Runnable() {
                    @Override public void run() { relayoutForRotation(); }
                });
                return;
            }
            relayoutForRotation();
        } catch (Throwable t) {
            Diag.log("lamp", "旋转重排失败：" + t);
        }
    }

    /**
     * 旋转后就地重排：只改左右内边距、搬三块内容、改快门盘直径。
     *
     * <p>★ 不重建视图：预设选择、常亮辅助、参数读数、时序条、滚动位置
     * 全部原地保留（整页重建要把这些一样一样还原回去，还容易漏）。</p>
     */
    private void relayoutForRotation() {
        try {
            if (I != this) return;
            if (root == null || root.getParent() == null) return;

            int pad = Ui.dp(a, Ui.sideMode(a) ? Ui.S6 : Ui.S4);
            if (pageBody != null) {
                pageBody.setPadding(pad, Ui.dp(a, Ui.S2), pad, Ui.dp(a, Ui.S7));
            }
            applyPaneLayout();
            updateShutterSize();
            // 连接状态、扫描列表、灯的状态按当前会话重新画一遍
            refreshUi();
        } catch (Throwable t) {
            Diag.log("lamp", "旋转重排失败：" + t);
        }
    }

    /** 快门盘直径按新的可用宽度重算（只改 LayoutParams，圆盘本身不重建）。 */
    private void updateShutterSize() {
        try {
            if (shutter == null) return;
            int size = Ui.dp(a, shutterSizeDp());
            ViewGroup.LayoutParams lp = shutter.getLayoutParams();
            if (lp == null) return;
            if (lp.width == size && lp.height == size) return;
            lp.width = size;
            lp.height = size;
            shutter.setLayoutParams(lp);
        } catch (Throwable ignored) { }
    }

    /** 左/右分栏的第一栏：拍摄主区（大圆盘 + 预设 + 参数 + 时序条）。 */
    private LinearLayout buildShootCol() {
        LinearLayout col = Ui.vbox(a);
        col.addView(buildPresetCard(), new LinearLayout.LayoutParams(-1, -2));
        col.addView(buildShutterCard(), Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
        col.addView(buildParamCard(), Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
        col.addView(buildTimelineCard(), Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
        return col;
    }

    /** 右栏：连接状态 + 自检 + 附近的灯。 */
    private LinearLayout buildStatusCol() {
        LinearLayout col = Ui.vbox(a);

        // ---- 相机 ----
        LinearLayout camCard = Ui.clickCard(a, new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (cameraReady()) {
                    snack("相机已连接");
                    return;
                }
                closePage();
                WifiPage.open(a);
            }
        });
        LinearLayout camHead = Ui.hbox(a);
        camDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        camHead.addView(camDot, Ui.lpMargin(a, Ui.dp(a, 8), Ui.dp(a, 8), 0, 0, Ui.S2, 0));
        camHead.addView(Ui.h3(a, "相机"), new LinearLayout.LayoutParams(0, -2, 1f));
        camCard.addView(camHead);
        camStateTv = Ui.body(a, "未连接");
        camCard.addView(camStateTv, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        camInfoTv = Ui.caption(a, "点此去相机页连接");
        camCard.addView(camInfoTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        col.addView(camCard, new LinearLayout.LayoutParams(-1, -2));

        // ---- 闪光灯 ----
        LinearLayout lampCard = Ui.clickCard(a, new View.OnClickListener() {
            @Override public void onClick(View v) {
                Lamp x = Lamp.get();
                if (x != null && x.ready()) snack("闪光灯已连接");
                else ensurePermAndScan();
            }
        });
        LinearLayout lampHead = Ui.hbox(a);
        lampDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        lampHead.addView(lampDot, Ui.lpMargin(a, Ui.dp(a, 8), Ui.dp(a, 8), 0, 0, Ui.S2, 0));
        lampHead.addView(Ui.h3(a, "闪光灯"), new LinearLayout.LayoutParams(0, -2, 1f));
        lampCard.addView(lampHead);
        lampStateTv = Ui.body(a, "未连接");
        lampCard.addView(lampStateTv, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        lampInfoTv = Ui.caption(a, "扫描或连接闪光灯");
        lampCard.addView(lampInfoTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));

        LinearLayout lampBtns = Ui.hbox(a);
        scanBtn = Ui.button(a, "扫描", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) {
                Lamp x = Lamp.get();
                if (x != null && x.scanning()) x.stopScanPublic();
                else ensurePermAndScan();
            }
        });
        connectBtn = Ui.button(a, "连接", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) {
                Lamp x = Lamp.get();
                if (x != null) x.connect();
            }
        });
        disconnectBtn = Ui.button(a, "断开", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) {
                Lamp x = Lamp.get();
                if (x != null) x.disconnect();
            }
        });
        lampBtns.addView(scanBtn, new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f);
        clp.leftMargin = Ui.dp(a, Ui.S2);
        lampBtns.addView(connectBtn, clp);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f);
        dlp.leftMargin = Ui.dp(a, Ui.S2);
        lampBtns.addView(disconnectBtn, dlp);
        lampCard.addView(lampBtns, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        // ---- 附近的灯 / 全部蓝牙设备：必须和连接按钮在同一个卡片里 ----
        // 早前这块放在最下面的「自检」栏，竖屏要滚很久才看得到：
        // 用户点完「扫描」只看到按钮变成「停止扫描」，以为一个设备都没扫到。
        deviceCard = Ui.vbox(a);
        deviceCard.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { /* 吞掉点击：别让外层卡片把「点列表区域」当成重新扫描 */ }
        });
        LinearLayout scanHead = Ui.hbox(a);
        scanHead.addView(Ui.caption(a, "附近的灯 · 全部蓝牙设备（点按连接）"),
                new LinearLayout.LayoutParams(0, -2, 1f));
        deviceCard.addView(scanHead, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        scanHintTv = Ui.caption(a, "正在搜索附近的灯…");
        deviceCard.addView(scanHintTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        deviceBox = Ui.vbox(a);
        deviceCard.addView(deviceBox, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        deviceCard.setVisibility(View.GONE);
        lampCard.addView(deviceCard, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        col.addView(lampCard, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        // ---- 实验：半按预亮 ----
        col.addView(buildPreLightCard(), Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        return col;
    }

    /**
     * 实验：半按预亮。
     *
     * <p>★ 这是唯一标为「实验」的东西，默认关。开关状态存在 {@code lumix_hub_lamp}
     * （这一页其它灯相关设置也在同一个 prefs 文件里），所以旋转重建、退出再进来都跟着走。</p>
     *
     * <p>打开后由 {@link PreLightRunner} 起一路独立的常驻轮询（{@code POST /remote/get-state}，
     * 约 100ms 一轮、连接复用），判据和 6 秒上限在 {@link com.fish.lumixhub.wifi.PreLight} 里；
     * 这一页只负责开关和把状态显示出来，不参与判据。</p>
     */

    private LinearLayout buildPreLightCard() {
        PreLightRunner.init(a);
        LinearLayout card = Ui.card(a);

        LinearLayout head = cardHeader("实验");
        head.addView(Ui.badge(a, "未验证", Ui.TONE_WARN),
                Ui.lpMargin(a, -2, -2, 0, 0, Ui.S2, 0));
        final TextView fold = Ui.textAction(a, "设置", new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = preLightSettings != null
                        && preLightSettings.getVisibility() != View.VISIBLE;
                if (preLightSettings != null) {
                    preLightSettings.setVisibility(show ? View.VISIBLE : View.GONE);
                }
                if (v instanceof TextView) ((TextView) v).setText(show ? "收起" : "设置");
            }
        });
        fold.setMinHeight(Ui.dp(a, Ui.TOUCH));
        head.addView(fold, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        card.addView(head);

        preLightRow = new Ui.SwitchRow(a, "半按预亮", PreLightRunner.brief(), PreLightRunner.isOn(),
                new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, final boolean checked) {
                if (!checked) {
                    PreLightRunner.setEnabled(a, false);
                    return;
                }
                // 开启前必须点「确定」：安全说明 + 防误触；取消则把开关退回关闭
                UiDialog.confirm(a, "开启半按预亮？",
                        "打开后，半按快门、按机身 AF ON 键、拨盘切换拍摄模式都会触发点亮。"
                                + "请勿对着人或动物的眼睛，也不要贴脸使用。",
                        "确定开启", new Runnable() {
                    @Override public void run() {
                        PreLightRunner.setEnabled(a, true);
                    }
                }, "取消", new Runnable() {
                    @Override public void run() {
                        if (preLightRow != null) preLightRow.setChecked(false);
                    }
                });
            }
        });
        card.addView(preLightRow.view, new LinearLayout.LayoutParams(-1, -2));

        // ---- 展开区：光源 → 该光源的两行设置 → 快门后保持 → 延迟亮灯 ----
        // flash10：设置项跟着光源走。补光灯只有「自动灭灯 + 补光灯亮度」，灯珠只有
        // 「自动脉宽 + 灯珠亮度」，不再有笼统的「时长 / 亮度」标题把四根滑杆堆在一起。
        preLightSettings = Ui.vbox(a);

        preLightSettings.addView(Ui.caption(a, "光源"), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        final boolean flashOn = PreLightRunner.source() == PreLightRunner.SOURCE_FLASH;
        Ui.Segmented srcSeg = new Ui.Segmented(a, new String[]{"补光灯", "闪光灯灯珠"},
                flashOn ? 1 : 0, new Ui.OnSeg() {
            @Override public void onSelected(int index) {
                boolean flash = index == 1;
                PreLightRunner.setSource(flash
                        ? PreLightRunner.SOURCE_FLASH : PreLightRunner.SOURCE_FILL);
                refreshPreLightCard();
            }
        });
        preLightSettings.addView(srcSeg.view, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S1, 0, 0));

        // ---- 补光灯（E1 色温通道常亮）：自动灭灯 + 补光灯亮度 ----
        preLightFillBox = Ui.vbox(a);
        Ui.Slider hold = new Ui.Slider(a, "自动灭灯", "ms",
                PreLightRunner.HOLD_MIN_MS, PreLightRunner.HOLD_MAX_MS, PreLightRunner.HOLD_STEP_MS,
                PreLightRunner.holdMs(), new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                PreLightRunner.setHoldMs(value);
            }
        });
        preLightFillBox.addView(hold.view, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        Ui.Slider fillBright = new Ui.Slider(a, "补光灯亮度", "%",
                PreLightRunner.FILL_PCT_MIN, PreLightRunner.FILL_PCT_MAX, PreLightRunner.FILL_PCT_STEP,
                PreLightRunner.fillPct(), new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                PreLightRunner.setFillPct(value);
            }
        });
        preLightFillBox.addView(fillBright.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        preLightSettings.addView(preLightFillBox, new LinearLayout.LayoutParams(-1, -2));

        // ---- 闪光灯灯珠（E2 脉冲，白光通道没有常亮指令）：自动脉宽 + 灯珠亮度 ----
        preLightFlashBox = Ui.vbox(a);
        Ui.Slider fp = new Ui.Slider(a, "自动脉宽", "ms",
                PreLightRunner.FLASH_PULSE_MIN_MS, PreLightRunner.FLASH_PULSE_MAX_MS,
                PreLightRunner.FLASH_PULSE_STEP_MS, PreLightRunner.flashPulseMs(),
                new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                PreLightRunner.setFlashPulseMs(value);
            }
        });
        preLightFlashBox.addView(fp.view, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        final Ui.Slider[] fbRef = new Ui.Slider[1];
        Ui.Slider fb = new Ui.Slider(a, "灯珠亮度", "%",
                PreLightRunner.FLASH_PCT_MIN, PreLightRunner.FLASH_PCT_MAX,
                PreLightRunner.FLASH_PCT_STEP, PreLightRunner.flashPct(),
                new Ui.OnSlider() {
            @Override public void onChanged(final int value, boolean fromUser) {
                if (value > PreLightRunner.FLASH_PCT_SOFT && !PreLightRunner.highPctConfirmed()) {
                    if (fbRef[0] != null) fbRef[0].setValue(PreLightRunner.FLASH_PCT_SOFT);
                    UiDialog.confirm(a, "高亮度安全提醒",
                            "灯珠是中间那颗 20W 主灯。超过 " + PreLightRunner.FLASH_PCT_SOFT + "% 后：\n"
                          + "· 灯头会明显发热，连续点亮可能烫手；\n"
                          + "· 亮度越高越刺眼，近距离直射可能造成眩目。\n"
                          + "不要对着人或动物的眼睛。确认一次后不再重复提醒。",
                            "我已了解，调高", new Runnable() {
                        @Override public void run() {
                            PreLightRunner.setHighPctConfirmed(true);
                            PreLightRunner.setFlashPct(value);
                            if (fbRef[0] != null) fbRef[0].setValue(value);
                        }
                    }, "取消", null);
                    return;
                }
                PreLightRunner.setFlashPct(value);
            }
        });
        fbRef[0] = fb;
        preLightFlashBox.addView(fb.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        preLightSettings.addView(preLightFlashBox, new LinearLayout.LayoutParams(-1, -2));

        // ---- 快门后保持：两种光源都生效，0 = 不保持（读到松手/写卡就立刻灭）----
        Ui.Slider post = new Ui.Slider(a, "快门后保持", "ms",
                PreLightRunner.POST_MIN_MS, PreLightRunner.POST_MAX_MS, PreLightRunner.POST_STEP_MS,
                PreLightRunner.postOffMs(), new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                PreLightRunner.setPostOffMs(value);
            }
        });
        preLightSettings.addView(post.view, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        preLightSettings.addView(Ui.caption(a, "全按或松手后延时熄灭 · 两种光源均生效"),
                Ui.lpMargin(a, -1, -2, 0, 2, 0, 0));

        // 延迟亮灯 + 固有延迟（监测值，不是设置值）
        preLightSettings.addView(Ui.caption(a, "延迟亮灯"), Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
        Ui.Slider delay = new Ui.Slider(a, "延迟亮灯", "ms",
                PreLightRunner.DELAY_MIN_MS, PreLightRunner.DELAY_MAX_MS, PreLightRunner.DELAY_STEP_MS,
                PreLightRunner.delayMs(), new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                PreLightRunner.setDelayMs(value);
            }
        });
        preLightSettings.addView(delay.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        preLightLatencyTv = Ui.caption(a, "");
        preLightSettings.addView(preLightLatencyTv, Ui.lpMargin(a, -1, -2, 0, 2, 0, 0));

        // ---- 闪烁间隔：两次闪烁间隔小于这个值就忽略（防连闪 / 防误触）----
        Ui.Slider gap = new Ui.Slider(a, "闪烁间隔", "ms",
                PreLightRunner.GAP_MIN_MS, PreLightRunner.GAP_MAX_MS, PreLightRunner.GAP_STEP_MS,
                PreLightRunner.minGapMs(), new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                PreLightRunner.setMinGapMs(value);
            }
        });
        preLightSettings.addView(gap.view, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        preLightSettings.addView(Ui.caption(a, "间隔内重复触发会被忽略 · 0 = 不限制"),
                Ui.lpMargin(a, -1, -2, 0, 2, 0, 0));

        // ---- 严格判据开关（默认关）----
        Ui.SwitchRow strictRow = new Ui.SwitchRow(a, "严格判据",
                "仅在拍摄 / 录制态触发（默认关）",
                PreLightRunner.strictGate(), new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean checked) {
                PreLightRunner.setStrictGate(checked);
            }
        });
        preLightSettings.addView(strictRow.view, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        card.addView(preLightSettings, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        preLightSettings.setVisibility(View.GONE);

        refreshPreLightCard();
        return card;
    }

    /** 刷设置区：按当前光源只显示那两行，外加「固有延迟」那一行（设 0 也显示监测值）。 */
    private void refreshPreLightCard() {
        if (preLightRow != null) preLightRow.setSub(PreLightRunner.brief());
        boolean flash = PreLightRunner.source() == PreLightRunner.SOURCE_FLASH;
        if (preLightFillBox != null) preLightFillBox.setVisibility(flash ? View.GONE : View.VISIBLE);
        if (preLightFlashBox != null) preLightFlashBox.setVisibility(flash ? View.VISIBLE : View.GONE);
        if (preLightLatencyTv == null) return;
        int ms = PreLightRunner.latencyMs();
        preLightLatencyTv.setText("固有延迟（监测）约 " + ms + " ms"
                + (PreLightRunner.latencyEstimated() ? "（估算）" : "") + " · 非可调设置项");
    }
    private LinearLayout buildCheckCol() {
        LinearLayout col = Ui.vbox(a);

        // ---- 自检 ----
        LinearLayout card = Ui.card(a);
        card.addView(cardHeader("自检"));
        TextView tf = Ui.button(a, "测闪光", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { testFlash(); }
        });
        TextView ts = Ui.button(a, "测快门", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { testShutter(); }
        });
        TextView walk = Ui.button(a, "走一遍", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { fireShot(); }
        });
        card.addView(Ui.buttonRow(a, tf, ts, walk), Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        card.addView(Ui.caption(a, "测闪光只闪灯 · 测快门只按快门 · 走一遍两者都触发"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // 初值必须按真实状态取：这一页旋转时会整页重建，硬编码「关」会和浮窗实际状态对不上
        TextView flo = Ui.button(a, FloatingShot.isShown() ? "悬浮快门：开" : "悬浮快门：关",
                Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) {
                FloatingShot.toggle(a);
                ((TextView) v).setText(FloatingShot.isShown() ? "悬浮快门：开" : "悬浮快门：关");
            }
        });
        card.addView(flo, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S2, 0, 0));
        col.addView(card, new LinearLayout.LayoutParams(-1, -2));

        // 部署向导入口（高级，默认收起）：只隐藏在灯光控制页内，首页/设置不显示
        col.addView(DeployPage.entry(a), Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));

        // 「附近的灯」已并入上面的闪光灯连接卡片（见 buildStatusCol），这里不再重复放一份
        return col;
    }

    private LinearLayout buildPresetCard() {
        LinearLayout card = Ui.card(a);

        LinearLayout head = Ui.hbox(a);
        head.addView(Ui.h3(a, "拍摄预设"), new LinearLayout.LayoutParams(0, -2, 1f));
        TextView save = Ui.textAction(a, "存为预设", new View.OnClickListener() {
            @Override public void onClick(View v) { promptSavePreset(); }
        });
        save.setMinHeight(Ui.dp(a, Ui.TOUCH));
        head.addView(save, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        TextView reset = Ui.textAction(a, "重置", new View.OnClickListener() {
            @Override public void onClick(View v) { resetParams(); }
        });
        reset.setMinHeight(Ui.dp(a, Ui.TOUCH));
        head.addView(reset, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        card.addView(head);

        // 手动 / 自动测光：互斥分段
        modeSeg = new Ui.Segmented(a, new String[]{"手动", "自动测光"}, 0, new Ui.OnSeg() {
            @Override public void onSelected(int index) { onModeSelected(index); }
        });
        card.addView(modeSeg.view, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        HorizontalScrollView hs = new HorizontalScrollView(a);
        hs.setHorizontalScrollBarEnabled(false);
        presetRow = Ui.hbox(a);
        presetRow.setPadding(0, Ui.dp(a, Ui.S3), 0, 0);
        hs.addView(presetRow);
        card.addView(hs, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        rebuildPresetRow();

        presetHint = Ui.caption(a, "");
        presetHint.setLineSpacing(Ui.dp(a, 2), 1f);
        card.addView(presetHint, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        return card;
    }

    /** 自动测光 + 三档内置 + 自定义预设，全部横向排。 */
    private void rebuildPresetRow() {
        if (presetRow == null) return;
        presetRow.removeAllViews();
        for (int i = 0; i < presetChips.length; i++) { presetChips[i] = null; presetChipOn[i] = false; }
        customChips.clear();
        customData.clear();
        customChipOn.clear();

        for (int i = 0; i < BUILTIN.length; i++) {
            final int idx = i;
            TextView c = Ui.chip(a, BUILTIN[i][0], false);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { applyPreset(idx); }
            });
            presetChips[i] = c;
            presetRow.addView(c, chipLp(i == 0 ? 0 : Ui.dp(a, Ui.S2)));
        }
        Lamp l = Lamp.get();
        if (l != null) {
            for (final String[] p : l.presets()) {
                TextView c = Ui.chip(a, p[0], false);
                c.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { applyCustomPreset(p); }
                });
                c.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override public boolean onLongClick(View v) {
                        Lamp x = Lamp.get();
                        if (x != null) x.removePreset(p[0]);
                        rebuildPresetRow();
                        paintPresets();
                        snack("已删除预设「" + p[0] + "」");
                        return true;
                    }
                });
                customChips.add(c);
                customData.add(p);
                customChipOn.add(Boolean.FALSE);
                presetRow.addView(c, chipLp(Ui.dp(a, Ui.S2)));
            }
        }
        paintPresetChips();
    }

    /**
     * 预设 chip 选中态刷新。
     * {@link Ui#chip} 没有 setSelected 接口，选中态只能靠换一个新的 chip 体现，
     * 所以这里只替换状态变了的那一个，不整行重建（环境光每秒都会回调）。
     */
    private void paintPresetChips() {
        Lamp l = Lamp.get();
        boolean ttl = l != null && l.ttlAuto();
        for (int i = 0; i < presetChips.length; i++) {
            if (presetChips[i] == null) continue;
            boolean on = !ttl && selectedPreset == i;
            if (presetChipOn[i] == on) continue;
            presetChipOn[i] = on;
            final int idx = i;
            TextView nc = Ui.chip(a, BUILTIN[i][0], on);
            nc.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { applyPreset(idx); }
            });
            int pos = presetRow.indexOfChild(presetChips[i]);
            presetRow.removeView(presetChips[i]);
            presetRow.addView(nc, pos, chipLp(pos == 0 ? 0 : Ui.dp(a, Ui.S2)));
            presetChips[i] = nc;
        }
        for (int k = 0; k < customChips.size(); k++) {
            TextView old = customChips.get(k);
            if (old == null) continue;
            String[] p = customData.get(k);
            boolean on = !ttl && selectedCustom != null && selectedCustom.equals(p[0]);
            if (customChipOn.get(k) == on) continue;
            customChipOn.set(k, on);
            TextView nc = Ui.chip(a, p[0], on);
            nc.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { applyCustomPreset(p); }
            });
            nc.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    Lamp x = Lamp.get();
                    if (x != null) x.removePreset(p[0]);
                    rebuildPresetRow();
                    paintPresets();
                    snack("已删除预设「" + p[0] + "」");
                    return true;
                }
            });
            int pos = presetRow.indexOfChild(old);
            presetRow.removeView(old);
            presetRow.addView(nc, pos, chipLp(Ui.dp(a, Ui.S2)));
            customChips.set(k, nc);
        }
    }

    private LinearLayout buildShutterCard() {
        LinearLayout card = Ui.card(a);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        shutter = new ShutterView(a);
        int size = Ui.dp(a, shutterSizeDp());
        card.addView(shutter, new LinearLayout.LayoutParams(size, size));
        shotState = Ui.body(a, "按快门 · 音量键 · 悬浮球");
        shotState.setGravity(Gravity.CENTER);
        card.addView(shotState, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
        return card;
    }

    private LinearLayout buildParamCard() {
        LinearLayout card = Ui.card(a);
        card.addView(cardHeader("闪光与时序"));

        Lamp l = Lamp.get();
        int b = align(l == null ? 100 : l.bright(), 15, 100, 5);
        int p = align(l == null ? 600 : l.pulse(), 100, 2000, 20);
        int ld = align(l == null ? 0 : l.lead(), -300, 300, 10);

        pBright = new Ui.Slider(a, "亮度", "%", 15, 100, 5, b, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                Lamp x = Lamp.get();
                if (x != null) x.setBright(value);
                manualTweak();
            }
        });
        card.addView(pBright.view, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        pPulse = new Ui.Slider(a, "亮灯时长", "ms", 100, 2000, 20, p, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                Lamp x = Lamp.get();
                if (x != null) x.setPulse(value);
                manualTweak();
            }
        });
        card.addView(pPulse.view, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        pLead = new Ui.Slider(a, "闪光节点", "ms", -300, 300, 10, ld, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                Lamp x = Lamp.get();
                if (x != null) x.setLead(value);
                manualTweak();
            }
        });
        pLead.setSigned(true);   // 节点有正负语义：正=灯先亮，读数必须带 +
        card.addView(pLead.view, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        fillChip = Ui.chip(a, "常亮辅助对焦（暗光用）", false);
        fillChip.setMinHeight(Ui.dp(a, Ui.TOUCH));
        fillChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleFillAssist(); }
        });
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(-2, -2);
        flp.topMargin = Ui.dp(a, Ui.S4);
        card.addView(fillChip, flp);

        TextView note = Ui.caption(a, "节点为正：灯先亮、快门后按；为负：快门先响、灯后亮。"
                + "脉宽会自动抬到能盖住曝光点。");
        note.setLineSpacing(Ui.dp(a, 2), 1f);
        card.addView(note, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        return card;
    }

    private LinearLayout buildTimelineCard() {
        LinearLayout card = Ui.card(a);
        card.addView(cardHeader("时序"));
        timeline = new TimelineView(a);
        card.addView(timeline, Ui.lpMargin(a, -1, Ui.dp(a, 42), 0, Ui.S3, 0, 0));
        timingText = Ui.body(a, "");
        timingText.setLineSpacing(Ui.dp(a, 2), 1f);
        card.addView(timingText, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        return card;
    }

    // ==================== 动作 ====================

    private void fireShot() {
        long now = SystemClock.uptimeMillis();
        if (lastFire != 0 && now - lastFire < MIN_GAP_MS) {
            long left = MIN_GAP_MS - (now - lastFire);
            snack("操作过于频繁，请稍候 " + left + "ms");
            return;
        }
        lastFire = now;

        Lamp l = Lamp.get();
        boolean lampOk = l != null && l.ready();
        boolean camOk = cameraReady();
        if (!lampOk && !camOk) {
            lastResult = "相机和闪光灯都没连上";
            setShotState(lastResult);
            snack("请先在首页连接相机或闪光灯");
            return;
        }

        boolean auto = l != null && l.ttlAuto() && lux >= 0f;
        int[] ap = auto ? autoParams() : null;
        int lead = auto ? ap[2] : (l == null ? 0 : l.lead());
        int pulse = auto ? ap[1] : (l == null ? 600 : l.pulse());
        int bright = auto ? ap[0] : (l == null ? 100 : l.bright());
        if (!auto) pulse = effectivePulse(pulse, lead);

        // 旧版「持续补光」模式：按快门只拍照不闪光，保留这个行为
        if (lampOk && l.fillMode() == 2) {
            lastResult = "持续补光 · 只拍照";
            setShotState(lastResult);
            if (camOk) shootCamera();
            return;
        }

        lastResult = (auto ? "TTL " : "单拍")
                + (lampOk ? " · 闪光 " + pulse + "ms " + bright + "%" : " · 灯未连")
                + (camOk ? (lead >= 0 ? " · 闪光早 " + lead + "ms" : " · 闪光晚 " + (-lead) + "ms")
                        : " · 相机未连");
        setShotState(lastResult);
        holdCpu(3200);

        final Lamp lamp = l;
        final int fPulse = pulse;
        final int fBright = bright;
        final boolean fAuto = auto;
        final int fLead = lead;
        final boolean fLampOk = lampOk;
        final boolean fCamOk = camOk;

        Runnable flashTask = new Runnable() {
            @Override public void run() {
                Lamp x = Lamp.get();
                if (x == null) return;
                if (fAuto) x.flash(fPulse, fBright);
                else x.flash(fPulse);
            }
        };
        Runnable shotTask = new Runnable() {
            @Override public void run() { shootCamera(); }
        };

        if (fLead >= 0) {
            if (fLampOk) ui.postDelayed(flashTask, 0);
            if (fCamOk) ui.postDelayed(shotTask, fLead);
        } else {
            if (fCamOk) ui.postDelayed(shotTask, 0);
            if (fLampOk) ui.postDelayed(flashTask, -fLead);
        }

        // 常亮辅助：拍完把低亮常亮接回来
        if (fLampOk && lamp != null && lamp.fillMode() == 1) {
            ui.postDelayed(new Runnable() {
                @Override public void run() {
                    Lamp x = Lamp.get();
                    if (x != null && x.ready()) x.fillOn(20);
                }
            }, Math.max(0, fLead) + fPulse + 260L);
        }
        if (fLampOk && lamp != null && lamp.filling) {
            // flash() 会先 arm；这里不额外插 140ms，保持和 LumixFlash 一样只等灯自己的 70ms 武装
        }
    }

    private void testFlash() {
        Lamp l = Lamp.get();
        if (l == null || !l.ready()) { snack("先连接闪光灯"); return; }
        l.arm();
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                Lamp x = Lamp.get();
                if (x != null) x.flash(Math.max(400, x.pulse()));
            }
        }, 350);
        setShotState("自检：测试闪光");
    }

    private void testShutter() {
        if (!cameraReady()) { snack("请先在首页连接相机"); return; }
        shootCamera();
        setShotState("自检：测试快门");
    }

    private void shootCamera() {
        final LumixCam http = WifiPage.currentCam();
        // ★ 快门优先走 BLE（04 按下 → 05 释放）：不碰相机模式、不接管 operatepriority。
        //   走 Wi-Fi 的 labShoot() 必须先 phonePriority() 接管相机，机身会一直屏显
        //   「正在受到远程控制」；而且相机在回放态时 recmode 切不回去，之后图库 / 取景
        //   会全部退化成 err_critical（2026-12-07 S9 实测）。LumixFlash 1.19 的实拍验证
        //   配置就是纯 BLE 快门。
        final CamBle bleFirst = CamBle.get();
        if (bleFirst != null && bleFirst.ready()) {
            if (WifiPage.isTransferring()) {
                snack("正在收照片，先点进度条「取消」再拍");
                setShotState("传输中 · 已挡下这次快门");
                return;
            }
            boolean needSession = (http != null && http.lab) || bleFirst.labModel();
            Diag.log("lamp", "快门 → BLE（needSession=" + needSession + "，不动相机模式）");
            bleFirst.shoot(needSession);
            return;
        }
        if (http != null && http.lab) {
            if (WifiPage.isTransferring()) {
                snack("正在收照片，先点进度条「取消」再拍");
                setShotState("传输中 · 已挡下这次快门");
                return;
            }
            Diag.log("lamp", "快门 → HUB Wi-Fi 遥控（接管→capture→交还）");
            shotPool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        boolean ok = http.shutterNow();
                        Diag.log("lamp", "WiFi 快门返回 " + ok);
                    } catch (Throwable t) {
                        Diag.log("lamp", "WiFi 快门异常：" + t);
                    }
                }
            });
            return;
        }
        final CamBle ble = CamBle.get();
        if (ble != null && ble.ready()) {
            boolean needSession = (http != null && http.lab) || ble.labModel();
            Diag.log("lamp", "快门 → HUB BLE（needSession=" + needSession + "）");
            ble.shoot(needSession);
            return;
        }
        Diag.log("lamp", "快门失败：相机既没有 Wi-Fi 会话，蓝牙也没就绪");
        snack("相机未连接：点上方「相机」卡片去连接");
    }

    private void prepareCameraForShot() {
        final LumixCam cam = WifiPage.currentCam();
        if (cam == null || !cam.lab) return;
        // BLE 快门不碰相机状态：预准备（capture_cancel / menu_exit / autoreviewunlock）反而
        // 可能把相机从回放态里搅乱，之后图库读取会退化成 err_critical。
        try {
            CamBle b = CamBle.get();
            if (b != null && b.ready()) return;
        } catch (Throwable ignored) { }
        shotPool.execute(new Runnable() {
            @Override public void run() {
                try { cam.prepareShot(); } catch (Throwable t) { Diag.log("lamp", "预准备异常：" + t); }
            }
        });
    }

    private void toggleFillAssist() {
        Lamp l = Lamp.get();
        if (l == null) return;
        boolean on = l.fillMode() != 1;
        if (on) {
            l.setFillMode(1);
            l.setFillBright(20);
            if (l.ready()) l.fillOn(20);
            setShotState("常亮辅助对焦：开");
        } else {
            l.setFillMode(0);
            if (l.filling) l.arm();
            setShotState("常亮辅助对焦：关");
        }
        paintFillChip();
    }

    private void applyPreset(int idx) {
        if (idx < 0 || idx >= BUILTIN.length) return;
        Lamp l = Lamp.get();
        if (l == null) return;
        String[] p = BUILTIN[idx];
        l.setTtlAuto(false);
        l.setBright(Integer.parseInt(p[1]));
        l.setPulse(Integer.parseInt(p[2]));
        l.setLead(Integer.parseInt(p[3]));
        selectedPreset = idx;
        selectedCustom = null;
        refreshParamDisplay();
        paintPresets();
        setShotState("已套用预设：" + p[0]);
    }

    private void applyCustomPreset(String[] p) {
        if (p == null || p.length < 4) return;
        Lamp l = Lamp.get();
        if (l == null) return;
        try {
            l.setTtlAuto(false);
            l.setBright(Integer.parseInt(p[1]));
            l.setPulse(Integer.parseInt(p[2]));
            l.setLead(Integer.parseInt(p[3]));
            selectedPreset = -1;
            selectedCustom = p[0];
            refreshParamDisplay();
            paintPresets();
            setShotState("已套用预设：" + p[0]);
        } catch (Throwable t) {
            snack("预设数据损坏，请删除后重新保存");
        }
    }

    private void promptSavePreset() {
        final Lamp l = Lamp.get();
        if (l == null) return;
        UiDialog.input(a, "存为预设", "例如：夜景人像（保存当前亮度 / 亮灯时长 / 闪光节点）", "",
                new UiDialog.OnText() {
                    @Override public void onText(String s) {
                        String n = s == null ? "" : s.trim();
                        if (n.length() == 0) {
                            snack("名字不能为空");
                            return;
                        }
                        l.savePreset(n, pBright.value(), pPulse.value(), pLead.value());
                        rebuildPresetRow();
                        paintPresets();
                        snack("已保存预设「" + n + "」");
                    }
                });
    }

    /** 分段控件回调：0 = 手动，1 = 自动测光。 */
    private void onModeSelected(int index) {
        Lamp l = Lamp.get();
        if (l == null) return;
        if (index == 1) {
            if (!l.ttlAuto()) toggleTtl();
        } else {
            if (l.ttlAuto()) toggleTtl();
        }
    }

    private void toggleTtl() {
        Lamp l = Lamp.get();
        if (l == null) return;
        if (!l.ttlAuto()) {
            if (lightSensor == null) {
                snack("这台设备没有环境光传感器，自动测光不可用");
                paintPresets();
                return;
            }
            l.setTtlAuto(true);
            selectedPreset = -1;
            selectedCustom = null;
        } else {
            l.setTtlAuto(false);
        }
        refreshParamDisplay();
        paintPresets();
    }

    private void manualTweak() {
        Lamp l = Lamp.get();
        if (l != null && l.ttlAuto()) l.setTtlAuto(false);
        selectedPreset = -1;
        selectedCustom = null;
        paintPresets();
        updateTiming();
    }

    private void resetParams() {
        Lamp l = Lamp.get();
        if (l == null) return;
        l.setTtlAuto(false);
        l.setBright(100);
        l.setPulse(600);
        l.setLead(0);
        selectedPreset = -1;
        selectedCustom = null;
        refreshParamDisplay();
        paintPresets();
        setShotState("已恢复默认：100% / 600ms / 节点 0");
    }

    private void ensurePermAndScan() {
        if (Build.VERSION.SDK_INT >= 31) {
            if (a.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED
                    || a.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                a.requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_SCAN,
                        Manifest.permission.BLUETOOTH_CONNECT}, 4001);
                return;
            }
        } else if (a.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, 4001);
            return;
        }
        scanNow();
    }

    private void scanNow() {
        Lamp l = Lamp.get();
        if (l == null) return;
        scanTried = true;
        deviceCard.setVisibility(View.VISIBLE);
        devSig = "";
        deviceBox.removeAllViews();
        l.scan();   // 提示行与清单都由 refreshDeviceList 渲染
    }

    // ==================== 刷新 ====================

    public void refreshUi() {
        Lamp l = Lamp.get();
        refreshPreLightCard();
        if (l == null) return;
        lampStateTv.setText(l.statusText());
        paintDot(lampDot, l.ready());
        paintStatus(lampStateTv, l.ready());

        if (l.ready()) {
            String b = l.battery >= 0 ? ("电量 " + l.battery + "%" + (l.charging ? " · 充电中" : "")) : "电量 —";
            lampInfoTv.setText(b + " · " + l.mac());
        } else {
            lampInfoTv.setText(l.lastError == null || l.lastError.isEmpty()
                    ? "扫描或连接闪光灯" : l.lastError);
        }
        // 每个状态只留一个明确动作：空闲 [扫描][连接] / 扫描中 [停止扫描] / 连接中 [取消连接] / 已连接 [断开]
        boolean scanning = l.scanning();
        boolean connecting = l.busyLink();
        boolean ready = l.ready();
        if (scanBtn != null) {
            scanBtn.setText(scanning ? "停止扫描" : "扫描");
            scanBtn.setVisibility(ready || connecting ? View.GONE : View.VISIBLE);
        }
        connectBtn.setVisibility(!scanning && !connecting && !ready && !l.mac().isEmpty() ? View.VISIBLE : View.GONE);
        disconnectBtn.setText(ready ? "断开" : "取消连接");
        disconnectBtn.setVisibility(ready || connecting ? View.VISIBLE : View.GONE);
        paintFillChip();
        refreshCameraCard();
        if (l.ttlAuto()) refreshParamDisplay();
        else updateTiming();
        paintPresets();
        refreshDeviceList(l);
    }

    private void refreshCameraCard() {
        if (camStateTv == null) return;
        LumixCam http = WifiPage.currentCam();
        CamBle ble = CamBle.get();
        boolean on = http != null || (ble != null && ble.ready());
        CamBle cb = ble;
        camStateTv.setText(on ? "已连接" : "未连接");
        paintDot(camDot, on);
        paintStatus(camStateTv, on);
        if (http != null) {
            String model = http.model == null || http.model.isEmpty() ? "LUMIX" : http.model;
            camInfoTv.setText(model + " · Wi-Fi 遥控");
        } else if (cb != null && cb.ready()) {
            String name = cb.deviceName();
            camInfoTv.setText("蓝牙已连接" + (name.isEmpty() ? "" : " · " + name));
        } else {
            camInfoTv.setText("点此去相机页连接");
        }
    }

    private void refreshDeviceList(Lamp l) {
        List<Lamp.Dev> ds = l.found();
        List<Lamp.Dev> os = l.others();
        boolean scanning = l.scanning();
        int raw = l.seenCount();

        if (!scanning && ds.isEmpty() && os.isEmpty() && !scanTried) {
            deviceCard.setVisibility(View.GONE);
            devSig = "";
            return;
        }
        deviceCard.setVisibility(View.VISIBLE);

        if (scanHintTv != null) {
            String hint;
            if (scanning) {
                hint = raw > 0 ? "正在扫描…已发现 " + raw + " 个蓝牙设备" : "正在搜索附近的灯…";
            } else if (!ds.isEmpty()) {
                hint = "识别到 " + ds.size() + " 盏灯，点按连接";
            } else if (raw > 0) {
                hint = "未识别到灯，附近共有 " + raw + " 个蓝牙设备，可在下方手动选择";
            } else {
                hint = "扫描结束：附近未发现蓝牙设备（请确认灯已开机并已授予蓝牙权限）";
            }
            scanHintTv.setText(hint);
        }

        // 清单没变就不重建：扫描中每次回调都重建，会把用户正要点的行换掉
        StringBuilder sb = new StringBuilder(scanning ? "S" : "I");
        for (Lamp.Dev d : ds) sb.append('|').append(d.addr).append(':').append(d.name);
        for (Lamp.Dev d : os) sb.append('|').append(d.addr).append(':').append(d.name);
        String sig = sb.toString();
        if (sig.equals(devSig)) return;
        devSig = sig;

        deviceBox.removeAllViews();
        for (final Lamp.Dev d : ds) {
            deviceBox.addView(deviceRow(d), new LinearLayout.LayoutParams(-1, -2));
        }
        if (!os.isEmpty()) {
            TextView t = Ui.caption(a, ds.isEmpty()
                    ? "附近的蓝牙设备（点按也能连）"
                    : "其他蓝牙设备（点按也能连）");
            deviceBox.addView(t, Ui.lpMargin(a, -1, -2, 0, ds.isEmpty() ? 0 : Ui.S3, 0, Ui.S1));
            for (final Lamp.Dev d : os) {
                deviceBox.addView(deviceRow(d), new LinearLayout.LayoutParams(-1, -2));
            }
        }
    }

    /** 附近的一台设备：名字 + 地址/信号 + 连接按钮；整行点按也能连（认不出是灯的也在这里选）。 */
    private LinearLayout deviceRow(final Lamp.Dev d) {
        LinearLayout row = Ui.hbox(a);
        row.setMinimumHeight(Ui.dp(a, 56));
        row.setPadding(0, Ui.dp(a, Ui.S2), 0, Ui.dp(a, Ui.S2));
        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Lamp x = Lamp.get();
                if (x != null) x.connectTo(d.addr, d.name);
            }
        });
        row.addView(Ui.iconCircle(a, M3.SURFACE_CONTAINER_HIGHEST, M3.ON_SURFACE_VARIANT,
                        M3Icon.BLUETOOTH, 36),
                Ui.lpMargin(a, Ui.dp(a, 36), Ui.dp(a, 36), 0, 0, Ui.S3, 0));
        LinearLayout col = Ui.vbox(a);
        TextView n = Ui.oneLine(Ui.text(a,
                d.name == null || d.name.isEmpty() ? "(无名)" : d.name, 15, M3.ON_SURFACE, false));
        col.addView(n, new LinearLayout.LayoutParams(-1, -2));
        col.addView(Ui.caption(a, d.addr + "  " + d.rssi + "dBm"),
                Ui.lpMargin(a, -1, -2, 0, 2, 0, 0));
        row.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView go = Ui.button(a, "连接", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) {
                Lamp x = Lamp.get();
                if (x != null) x.connectTo(d.addr, d.name);
            }
        });
        row.addView(go, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        return row;
    }

    private void refreshParamDisplay() {
        Lamp l = Lamp.get();
        if (l == null || pBright == null) return;
        boolean auto = l.ttlAuto() && lux >= 0f;
        if (auto) {
            int[] p = autoParams();
            pBright.setValue(p[0]);
            pPulse.setValue(p[1]);
            pLead.setValue(p[2]);
        } else {
            pBright.setValue(align(l.bright(), 15, 100, 5));
            pPulse.setValue(align(l.pulse(), 100, 2000, 20));
            pLead.setValue(align(l.lead(), -300, 300, 10));
        }
        // 自动测光时参数由环境光推算，滑杆置灰（要改先切回「手动」）
        boolean ttlOn = l.ttlAuto();
        pBright.setMuted(ttlOn);
        pPulse.setMuted(ttlOn);
        pLead.setMuted(ttlOn);
        updateTiming();
    }

    private void updateTiming() {
        Lamp l = Lamp.get();
        if (l == null || timeline == null || timingText == null) return;
        boolean auto = l.ttlAuto() && lux >= 0f;
        int node, pulse, bright;
        if (auto) {
            int[] p = autoParams();
            bright = p[0];
            pulse = p[1];
            node = p[2];
        } else {
            bright = l.bright();
            pulse = effectivePulse(l.pulse(), l.lead());
            node = l.lead();
        }
        int expose = Math.max(0, node) + RELEASE_MS;
        int flashAt = Math.max(0, -node);
        timeline.set(flashAt, pulse, expose);
        String s = (auto ? "TTL 自动 · " : "")
                + (node >= 0 ? "闪光早于快门 " + node + "ms" : "闪光晚于快门 " + (-node) + "ms")
                + " · 曝光在 " + expose + "ms · 亮灯 " + pulse + "ms";
        if (!auto && pulse != l.pulse()) s += "（脉宽已自动抬长）";
        timingText.setText(s);
    }

    private void paintPresets() {
        Lamp l = Lamp.get();
        if (l == null || modeSeg == null) return;
        boolean ttl = l.ttlAuto();
        modeSeg.select(ttl ? 1 : 0);
        paintPresetChips();
        if (presetHint != null) {
            if (ttl) presetHint.setText(ttlText());
            else if (selectedPreset >= 0) presetHint.setText(BUILTIN[selectedPreset][4]);
            else if (selectedCustom != null) presetHint.setText("自定义预设：" + selectedCustom);
            else presetHint.setText("当前为手动参数（未套用预设）");
        }
        paintFillChip();
    }

    private void paintFillChip() {
        if (fillChip == null) return;
        Lamp l = Lamp.get();
        boolean on = l != null && l.fillMode() == 1;
        String label = on ? "常亮辅助对焦：开" : "常亮辅助对焦（暗光用）";
        if (fillChipOn == on && label.equals(fillChipLabel)) return;
        ViewGroup p = (ViewGroup) fillChip.getParent();
        if (p == null) return;
        TextView nc = Ui.chip(a, label, on);
        nc.setMinHeight(Ui.dp(a, Ui.TOUCH));
        nc.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleFillAssist(); }
        });
        int pos = p.indexOfChild(fillChip);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) fillChip.getLayoutParams();
        p.removeView(fillChip);
        p.addView(nc, pos, lp);
        fillChip = nc;
        fillChipOn = on;
        fillChipLabel = label;
    }

    /** 状态点：已连接用 OK 绿，未连接用三级文字灰。 */
    private void paintDot(View dotView, boolean on) {
        if (dotView == null) return;
        try {
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(on ? M3.OK : M3.TEXT_3);
            dotView.setBackground(g);
        } catch (Throwable ignored) { }
    }

    /** 状态文字：已连接用主文字色，未连接用次文字色。 */
    private void paintStatus(TextView t, boolean on) {
        if (t == null) return;
        t.setTextColor(on ? M3.ON_SURFACE : M3.ON_SURFACE_VARIANT);
    }

    private LinearLayout cardHeader(String title) {
        LinearLayout h = Ui.hbox(a);
        h.addView(Ui.h3(a, title), new LinearLayout.LayoutParams(0, -2, 1f));
        return h;
    }

    private LinearLayout.LayoutParams chipLp(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.leftMargin = leftMargin;
        return lp;
    }

    private void setShotState(String s) {
        if (shotState != null) shotState.setText(s);
    }

    private boolean cameraReady() {
        CamBle ble = CamBle.get();
        return WifiPage.currentCam() != null || (ble != null && ble.ready());
    }

    /** 取最近档位（和旧 ParamRow 的 align 一致：步长不能整除时归到最近的一档）。 */
    private int align(int v, int min, int max, int step) {
        int st = Math.max(1, step);
        int k = Math.round((v - min) / (float) st);
        int r = min + k * st;
        return Math.max(min, Math.min(max, r));
    }

    /** 快门盘直径（dp）：按当前排布下这一栏的可用宽度自适应。 */
    private int shutterSizeDp() {
        int sw = screenWidthDp();
        boolean side = Ui.sideMode(a);
        int pad = side ? Ui.S6 : Ui.S4;
        int avail = sw - pad * 2;
        int rightDp = 0;
        if (side) {
            float d = a.getResources().getDisplayMetrics().density;
            if (d <= 0f) d = 2f;
            rightDp = Math.round(Ui.rightColumnWidth(a) / d);
        }
        int col = side ? avail - Ui.S4 - rightDp : avail;
        int inner = col - Ui.S4 * 2;   // 卡片内边距
        int max = side ? 300 : 260;
        return Math.max(160, Math.min(max, inner));
    }

    private int screenWidthDp() {
        // 旋转后以 Configuration.screenWidthDp 为准（Ui.screenWidthDp 内部已做兜底）
        try {
            return Ui.screenWidthDp(a);
        } catch (Throwable t) {
            return 360;
        }
    }

    private int effectivePulse(int pulse, int node) {
        int want = (node >= 0 ? node + RELEASE_MS + MARGIN_MS : RELEASE_MS + MARGIN_MS);
        return Math.min(2000, Math.max(pulse, want));
    }

    private int[] autoParams() {
        double t = Math.log10(Math.max(0f, lux) + 1.0) / 3.6;
        t = Math.max(0, Math.min(1, t));
        int b = (int) (Math.round((100 - 85 * t) / 5.0) * 5);
        int p = (int) (Math.round((1800 - 1500 * t) / 20.0) * 20);
        int n = (int) (Math.round((-200 + 200 * t) / 10.0) * 10);
        b = Math.max(15, Math.min(100, b));
        p = Math.max(100, Math.min(2000, p));
        n = Math.max(-300, Math.min(300, n));
        return new int[]{b, p, n};
    }

    private String ttlText() {
        if (lightSensor == null) return "这台设备没有环境光传感器，自动测光不可用";
        if (lux < 0f) return "正在读取环境光…（每次触发前重算）";
        int[] p = autoParams();
        return "环境光 " + Math.round(lux) + " lx → 亮度 " + p[0] + "% · 脉宽 " + p[1]
                + "ms · 节点 " + p[2] + "ms（每次触发前重算）";
    }

    private void detectPreset() {
        Lamp l = Lamp.get();
        selectedPreset = -1;
        selectedCustom = null;
        if (l == null) return;
        for (int i = 0; i < BUILTIN.length; i++) {
            if (Integer.parseInt(BUILTIN[i][1]) == l.bright()
                    && Integer.parseInt(BUILTIN[i][2]) == l.pulse()
                    && Integer.parseInt(BUILTIN[i][3]) == l.lead()) {
                selectedPreset = i;
                return;
            }
        }
        // 当前参数正好等于某个自定义预设时也要认出来（0.5.44 只反推三档内置）
        try {
            List<String[]> ps = l.presets();
            for (int i = 0; i < ps.size(); i++) {
                String[] p = ps.get(i);
                if (p == null || p.length < 4) continue;
                if (Integer.parseInt(p[1]) == l.bright()
                        && Integer.parseInt(p[2]) == l.pulse()
                        && Integer.parseInt(p[3]) == l.lead()) {
                    selectedCustom = p[0];
                    return;
                }
            }
        } catch (Throwable ignored) { }
    }

    private void holdCpu(long ms) {
        try {
            PowerManager pm = (PowerManager) a.getSystemService(Activity.POWER_SERVICE);
            if (pm == null) return;
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "darkroom:shot");
            wl.setReferenceCounted(false);
            wl.acquire(ms);
        } catch (Throwable ignored) { }
    }

    private void startSensor() {
        try {
            sensorMgr = (SensorManager) a.getSystemService(Context.SENSOR_SERVICE);
            if (sensorMgr == null) return;
            lightSensor = sensorMgr.getDefaultSensor(Sensor.TYPE_LIGHT);
            if (lightSensor != null) {
                sensorMgr.registerListener(lightListener, lightSensor, SensorManager.SENSOR_DELAY_NORMAL);
            }
        } catch (Throwable t) {
            Diag.log("lamp", "环境光传感器不可用：" + t);
        }
    }

    private void stopSensor() {
        try {
            if (sensorMgr != null) sensorMgr.unregisterListener(lightListener);
        } catch (Throwable ignored) { }
    }

    /** 页内提示条（替代系统 Toast）。 */
    private void snack(String s) {
        try { UiDialog.snack(a, s); } catch (Throwable ignored) { }
    }

    private static void snack(Activity act, String s) {
        try { UiDialog.snack(act, s); } catch (Throwable ignored) { }
    }

    private void showHelp() {
        UiDialog.help(a, "灯光控制 · 说明",
                "本页为面向 S9 设计的引闪控制，并非传统氙气闪光灯。请勿对着人眼或动物眼睛使用，也不要贴近面部。\n\n"
              + "相机与闪光灯沿用应用已有的连接方式。\n\n"
              + "快门圆盘：执行单拍（闪光 + 快门）。\n"
              + "自动测光：根据平板环境光传感器估算亮度 / 脉宽 / 闪光节点，每次触发前重新计算。\n"
              + "常亮辅助对焦：暗光下先以低亮度常亮辅助相机对焦，触发时切回闪光，拍摄完成后恢复。\n"
              + "严格判据：开启后只在拍摄 / 录制态触发，回放与相册模式不响应；关闭（默认）时相册按键也会触发。\n"
              + "最小间隔：与上一次点亮的间隔小于该值时忽略触发，0 = 不限制。\n\n"
              + "相机未连接时，圆盘仅触发闪光灯；闪光灯未连接时仅触发相机快门。");
    }

    // ==================== 控件 ====================

    /** 大圆快门盘，照着 LumixFlash 的 Shutter 画（配色走新色板）。 */
    private final class ShutterView extends View {
        final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint inner = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        RadialGradient shader;
        float shaderR = -1;
        boolean down;
        final Runnable release = new Runnable() {
            @Override public void run() { down = false; invalidate(); }
        };

        ShutterView(Context c) {
            super(c);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(dp(1));
            ring.setColor(M3.ON_SURFACE);
            inner.setStyle(Paint.Style.FILL);
            txt.setColor(M3.ON_PRIMARY);
            txt.setTextAlign(Paint.Align.CENTER);
            txt.setTextSize(dp(13));
            txt.setLetterSpacing(0.10f);
            txt.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            setClickable(true);
            setContentDescription("快门");
        }

        int dp(float v) { return Ui.dp(a, v); }

        @Override protected void onDraw(Canvas cv) {
            int w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            float R = Math.min(w, h) / 2f - dp(3);

            ring.setAlpha(48);
            cv.drawCircle(cx, cy, R, ring);

            float ri = R - dp(26) - (down ? dp(2) : 0);
            if (shader == null || Math.abs(ri - shaderR) > 1) {
                shaderR = ri;
                shader = new RadialGradient(cx, cy - ri * 0.45f, ri * 1.75f,
                        new int[]{M3.PRIMARY, 0xFFD9DCE2, M3.SECONDARY},
                        new float[]{0f, 0.62f, 1f}, Shader.TileMode.CLAMP);
            }
            inner.setShader(shader);
            inner.setAlpha(down ? 235 : 255);
            cv.drawCircle(cx, cy, ri, inner);
            inner.setShader(null);

            ring.setAlpha(120);
            for (int i = 0; i < 4; i++) {
                double ang = Math.toRadians(i * 90);
                float x1 = (float) (cx + Math.sin(ang) * (R + dp(1)));
                float y1 = (float) (cy - Math.cos(ang) * (R + dp(1)));
                float x2 = (float) (cx + Math.sin(ang) * (R + dp(7)));
                float y2 = (float) (cy - Math.cos(ang) * (R + dp(7)));
                cv.drawLine(x1, y1, x2, y2, ring);
            }

            txt.setAlpha(150);
            cv.drawText("SHUTTER", cx, cy + dp(5), txt);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    down = true; invalidate(); return true;
                case MotionEvent.ACTION_UP:
                    down = false; invalidate();
                    if (e.getX() > 0 && e.getY() > 0 && e.getX() < getWidth() && e.getY() < getHeight()) {
                        performClick();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    down = false; invalidate(); return true;
                default:
                    return super.onTouchEvent(e);
            }
        }

        @Override public boolean performClick() {
            try { performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); } catch (Throwable ignored) { }
            fireShot();
            return true;
        }
    }

    /** 暖色长条 = 灯亮区间，红点 = 快门曝光。红点在条内就是对的。 */
    private final class TimelineView extends View {
        final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint mark = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF r = new RectF();
        int pulse = 600, expose = 380, start = 0;

        TimelineView(Context c) {
            super(c);
            track.setStyle(Paint.Style.FILL);
            track.setColor(M3.SURFACE_CONTAINER_HIGHEST);
            bar.setStyle(Paint.Style.FILL);
            bar.setColor(M3.WARM);
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeWidth(dp(1));
            edge.setColor(M3.OUTLINE);
            mark.setStyle(Paint.Style.FILL);
            mark.setColor(M3.ERROR);
        }

        int dp(float v) { return Ui.dp(a, v); }

        void set(int startAt, int pulseMs, int exposeMs) {
            start = Math.max(0, startAt);
            pulse = Math.max(1, pulseMs);
            expose = Math.max(0, exposeMs);
            invalidate();
        }

        @Override protected void onDraw(Canvas cv) {
            int w = getWidth();
            if (w <= 0) return;
            float top = dp(8);
            float h = dp(13);
            float total = Math.max(expose, start + pulse) * 1.12f;
            if (total <= 0) total = 1;
            r.set(0, top, w, top + h);
            cv.drawRoundRect(r, h / 2, h / 2, track);

            float x0 = w * (start / total);
            float x1 = w * ((start + pulse) / total);
            r.set(x0, top, Math.max(x0 + dp(2), x1), top + h);
            cv.drawRoundRect(r, h / 2, h / 2, bar);
            cv.drawRoundRect(r, h / 2, h / 2, edge);

            float xm = w * (expose / total);
            cv.drawCircle(xm, top + h / 2, dp(4.5f), mark);
        }
    }
}
