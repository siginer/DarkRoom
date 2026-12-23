package com.fish.lumixhub;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.fish.lumixhub.lamp.Lamp;
import com.fish.lumixhub.s9.S9Console;
import com.fish.lumixhub.s9.S9Flash;
import com.fish.lumixhub.s9.S9Kit;
import com.fish.lumixhub.s9.S9ServiceUsb;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 部署向导：从 0 把「LUMIX S9 蓝牙直连闪光灯套件」装到相机。
 *
 * <p>入口隐藏在灯光控制页底部（默认收起）。页内是「一步一步」向导：顶部芯片可直接跳到任意节点
 * （①检查 / ②刷入 / ③冷启动 / ④SD 卡 / 还原），底部「上一步 / 下一步」顺序推进，一次只显示当前步骤。</p>
 * <ol>
 *   <li>只读检查机型 / 固件 / Flash State；</li>
 *   <li>刷入 State 8（写前备份七扇区）；</li>
 *   <li>冷启动（拔线 → 保持开机直接拆电池 30 秒 → 装回正常开机）：服务模式与 0x9340 都在 RAM，断电即复原；不要先用电源开关关机（会把 0x9340=1 写回存档），本步不需要点按钮；</li>
 *   <li>写入 S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG 到 SD 卡（连灯为可选项，并入本步），写完后重新开关机生效；</li>
 *   <li>（独立节点）还原原厂 State 0，并可只删除 SD 卡根目录的部署文件（S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG）。</li>
 * </ol>
 */
public final class DeployPage {

    private static DeployPage I;
    private static final String ACTION_USB = "com.fish.lumixhub.s9.USB_PERMISSION";
    private static final int REQ_TREE = 0x59A1;
    private static final int SELECTOR = 0x9340;
    private static final int USB_NONE = 0, USB_NORMAL = 1, USB_SERVICE_BOOT = 2, USB_SERVICE_CONSOLE = 3;
    private static final int TREE_WRITE = 0, TREE_UPDATE = 1, TREE_DELETE = 2;
    private static final int STEP_COUNT = 5;
    private static final String[] STEP_CHIPS = { "① 检查", "② 刷入", "③ 冷启动", "④ SD 卡", "还原" };
    private static final String[] STEP_NAMES = {
            "① 只读检查机型 / 固件 / 当前 State",
            "② 刷入 State 8（写 Flash）",
            "③ 冷启动（直接拆电池 30 秒）",
            "④ 写入 SD 卡 / 退出服务模式",
            "还原原厂 State 0 / 清理 SD 卡"
    };

    private final Activity a;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private volatile boolean busy;
    private volatile boolean usbStale;
    private volatile boolean stageTo1;
    private BroadcastReceiver usbRx;
    private volatile CountDownLatch permLatch;
    private volatile boolean permGranted;

    private S9Console link;
    private S9Flash flash;
    private int curState = -1;
    private String curModel = "";
    private String curFw = "";
    private volatile List<S9Kit.Item> itemsCache;
    private int treeMode = TREE_WRITE;
    private Runnable lampWatch;

    private LinearLayout pageBody;
    private ScrollView pageScroll;
    private LinearLayout stepHost;
    private final StepCard[] stepCards = new StepCard[STEP_COUNT];
    private final Ui.Chip[] stepChips = new Ui.Chip[STEP_COUNT];
    private TextView btnPrevStep, btnNextStep, tvStepPos;
    private int curStep;
    private TextView tvHeadState;
    private TextView tv1Status, tv2Status, tv3Status, tv4Status, tv5Status, tv3Files, tv3Lamp, tvLog;
    private EditText etMac;
    private String lastAutoMac;
    private TextView btnProbe, btnInstall, btnUninstall, btnProbeState;
    private TextView btnExport, btnTree, btnUpdate, btnLamp, btnReadMac;
    private TextView btnExitService, tvServiceStatus;
    private volatile String exitGuide;
    private TextView btnDeleteSd, tvSdDelStatus;
    private ScrollView logScroll;
    private final StringBuilder logBuf = new StringBuilder();

    private interface Job { void run() throws Exception; }

    private static final class StepCard {
        LinearLayout card;
        LinearLayout body;
        TextView status;
        TextView arrow;
        StepCard(LinearLayout c, LinearLayout b, TextView s, TextView ar) {
            card = c; body = b; status = s; arrow = ar;
        }
    }

    private DeployPage(Activity act) {
        a = act;
        root = new FrameLayout(act);
        root.setBackgroundColor(M3.BG);
        root.setClickable(true);
        root.setFocusable(true);
    }

    public static void open(Activity act) {
        if (act == null) return;
        try {
            Lamp.init(act);
            if (I != null && I.a == act && I.root.getParent() != null) { I.root.bringToFront(); return; }
            DeployPage p = new DeployPage(act);
            p.build();
            I = p;
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            M3.enter(p.root);
            p.refreshItems();
            p.refreshLampUi();
        } catch (Throwable t) {
            UiDialog.snack(act, "打开部署向导失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    public static void closePage() {
        if (I == null) return;
        DeployPage p = I;
        if (p.busy) { UiDialog.snack(p.a, "正在执行相机/USB 操作，请等完成后再关闭"); return; }
        try { p.shutdown(); } catch (Throwable ignored) { }
        M3.exitAndRemove(p.root);
        I = null;
    }

    /** MainActivity.onActivityResult 转发（SAF 选目录）。 */
    public static boolean onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_TREE) return false;
        final DeployPage p = I;
        if (p == null) return true;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            UiDialog.snack(p.a, "未选择目录，已取消");
            return true;
        }
        final Uri uri = data.getData();
        try {
            p.a.getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Throwable ignored) { }
        p.onTreePicked(uri);
        return true;
    }

    private void shutdown() {
        try {
            if (lampWatch != null) { Lamp.unwatch(lampWatch); lampWatch = null; }
        } catch (Throwable ignored) { }
        try { if (usbRx != null) a.unregisterReceiver(usbRx); } catch (Throwable ignored) { }
        usbRx = null;
        try {
            exec.execute(new Runnable() {
                @Override public void run() { closeSession(); }
            });
        } catch (Throwable ignored) { }
        try { exec.shutdown(); } catch (Throwable ignored) { }
    }

    /** USB 被拔掉/拔插：旧的控制台连接已失效，必须重做第①步，不能拿旧会话继续刷写。 */
    private void onUsbDetached() {
        if (link == null && flash == null) return;
        usbStale = true;
        if (busy) {
            log("USB 在执行中断开：当前操作会失败，需重新做第①步");
            return;
        }
        try {
            exec.execute(new Runnable() {
                @Override public void run() {
                    if (busy) return;
                    dropSessionSilently();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            setText(tv1Status, "USB 已断开：可直接点第②/还原/退出自动重连，或点第①步重新检查");
                            setText(tv2Status, "会话已断开：点「刷入 State 8」会自动重连");
                            setText(tv5Status, "会话已断开：点「还原回原厂 State 0」会自动重连");
                            updateButtons();
                            setHeadState();
                        }
                    });
                }
            });
        } catch (Throwable ignored) { }
    }

    private void onUsbAttached() {
        updateButtons();
        setHeadState();
        if (usbStale && !busy && link == null) {
            UsbManager um = (UsbManager) a.getSystemService(Context.USB_SERVICE);
            if (um != null && S9Console.find(um, S9Console.PID_CDC) != null) {
                setText(tv1Status, "USB 已重新接入：可直接点第②/第③步或还原自动重连，或点第①步重新检查");
            }
        }
    }

    private void dropSessionSilently() {
        flash = null;
        if (link != null) { try { link.close(); } catch (Throwable ignored) { } link = null; }
        curState = -1;
    }

    /** 自动重连 04DA:FFFE 并完成只读检查（拔插过线或会话失效后，第②步/还原/退出可直接继续）。 */
    private void ensureSession() throws Exception {
        dropSessionSilently();
        usbStale = false;
        UsbManager um = (UsbManager) a.getSystemService(Context.USB_SERVICE);
        if (um == null) throw new IOException("系统没有 USB 服务");
        UsbDevice cdc = S9Console.find(um, S9Console.PID_CDC);
        if (cdc == null) {
            UsbDevice svc = S9Console.find(um, S9Console.PID_SERVICE);
            if (svc != null) {
                throw new IOException("相机当前处于 04DA:2370 服务模式：请先执行第①步「连接并只读检查」开启串口并拔插一次 USB 线");
            }
            throw new IOException("未检测到 04DA:FFFE 串口设备：请检查 OTG 线并重新执行第①步");
        }
        requestPermissionBlocking(um, cdc);
        S9Console c = S9Console.open(um, cdc);
        S9Flash f = null;
        try {
            f = new S9Flash(a, c, new S9Flash.Log() {
                @Override public void line(String s) { log(s); }
            });
            String[] v = f.identifyAndCheck();
            log("自动重连：" + v[0] + " / FW " + v[1]);
            f.prepare();
            int st = f.probeState();
            link = c;
            flash = f;
            curState = st;
            curModel = v[0];
            curFw = v[1];
            usbStale = false;
            log("自动重连完成：Flash State " + st + "（" + stateMeaning(st) + "）");
            setText(tv1Status, "已连接 ✓ " + v[0] + " / FW " + v[1] + " · Flash State " + st
                    + "（" + stateMeaning(st) + "）");
            setText(tv2Status, "当前 Flash：State " + st + "（" + stateMeaning(st) + "）"
                    + (st < 8 && st >= 0 ? " · 可点「刷入 State 8」" : ""));
            setText(tv5Status, "当前 Flash：State " + st + "（" + stateMeaning(st) + "）"
                    + (st > 0 ? " · 可点「还原回原厂 State 0」" : " · 已是原厂 State 0"));
            ui.post(new Runnable() { @Override public void run() { updateButtons(); setHeadState(); } });
        } catch (Throwable t) {
            if (f != null) { try { f.cleanup(); } catch (Throwable ignored) { } }
            try { c.close(); } catch (Throwable ignored) { }
            throw t;
        }
    }

    private void closeSession() {
        if (flash != null) {
            try { flash.cleanup(); } catch (Throwable ignored) { }
            flash = null;
        }
        if (link != null) {
            try { link.close(); } catch (Throwable ignored) { }
            link = null;
        }
        curState = -1;
    }

    /** 默认收起的醒目入口卡片（仅放在灯光控制页底部）：点击展开简介与「进入部署向导」按钮。 */
    public static View entry(final Activity act) {
        final LinearLayout card = Ui.card(act, M3.ERROR_CONTAINER, Ui.R_L, Ui.S4, M3.ERROR);
        final LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView title = Ui.text(act, "⚠ 部署向导（高级 · 会改写相机 Flash）", 14, M3.ON_ERROR_CONTAINER, true);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        final TextView arrow = Ui.text(act, "展开 ▾", 12, M3.ON_ERROR_CONTAINER, false);
        head.addView(arrow);
        head.setClickable(true);
        head.setFocusable(true);
        head.setPadding(0, Ui.dp(act, Ui.S2), 0, Ui.dp(act, Ui.S2));
        card.addView(head, new LinearLayout.LayoutParams(-1, -2));
        final LinearLayout more = Ui.vbox(act);
        more.setVisibility(View.GONE);
        more.setPadding(0, Ui.dp(act, Ui.S3), 0, 0);
        TextView intro = Ui.text(act,
                "从 0 部署 LUMIX S9 蓝牙直连闪光灯套件：①只读检查机型 / 固件 / 当前 State → ②刷入 State 8 → ③冷启动（拔线 → 直接拆电池 30 秒 → 装回正常开机）→ ④写入 SD 卡（S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG，含可选连灯）；底部另有独立的「还原原厂 State 0」。普通使用无需进入。",
                13, M3.ON_ERROR_CONTAINER, false);
        intro.setLineSpacing(Ui.dp(act, 2), 1f);
        more.addView(intro, new LinearLayout.LayoutParams(-1, -2));
        TextView go = Ui.button(act, "进入部署向导", Ui.BTN_DANGER, new View.OnClickListener() {
            @Override public void onClick(View v) {
                try { android.util.Log.i("S9Deploy", "entry: click 进入部署向导"); } catch (Throwable ignored) { }
                showRiskDialog(act);
            }
        });
        more.addView(go, Ui.lpMargin(act, -1, Ui.dp(act, Ui.TOUCH), 0, Ui.S3, 0, 0));
        card.addView(more, new LinearLayout.LayoutParams(-1, -2));
        // 展开/收起只挂在标题行（head）上，不再给整张卡挂监听：
        // 之前 card 也挂 toggle，点「进入部署向导」或简介文字会被卡片吞掉，表现为按钮点不动、卡片反而收起。
        View.OnClickListener toggle = new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = more.getVisibility() != View.VISIBLE;
                more.setVisibility(show ? View.VISIBLE : View.GONE);
                more.requestLayout();
                card.requestLayout();
                arrow.setText(show ? "收起 ▴" : "展开 ▾");
                try { android.util.Log.i("S9Deploy", "entry toggle -> " + (show ? "展开" : "收起")); } catch (Throwable ignored) { }
            }
        };
        head.setOnClickListener(toggle);
        return card;
    }

    /** 进入向导前的高风险操作确认弹窗；取消则留在当前页。 */
    private static void showRiskDialog(final Activity act) {
        UiDialog.confirm(act, "高风险操作提示",
                "本向导会改写相机 Flash（State 8 持久化底座）与 SD 卡根目录文件，仅支持 LUMIX DC-S9 固件 0210。\n\n"
                        + "写 Flash 前会自动备份七条白名单扇区到手机，并逐步读回校验；写入期间切勿拔线、断电或关机。\n"
                        + "仅写入 SD 卡文件可跳过第②步（刷入）与底部「还原」操作，不会改写相机 Flash。",
                "我已知晓，进入", new Runnable() {
                    @Override public void run() { DeployPage.open(act); }
                },
                "取消", null);
    }

    // ================= 界面 =================

    private void build() {
        Ui.Scaffold sc = Ui.scaffold(a, "部署向导", new Runnable() {
            @Override public void run() { closePage(); }
        });
        pageBody = sc.body;
        pageScroll = sc.scroll;

        tvHeadState = Ui.text(a, "相机：未连接", 13, M3.ON_SURFACE_VARIANT, false);
        pageBody.addView(tvHeadState, Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S2));
        pageBody.addView(Ui.caption(a, "高风险操作：会改写相机 Flash（仅支持 DC-S9 FW 0210）；写入前自动备份，期间勿拔线/断电。"),
                Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S3));

        // 一步一步：顶部芯片可直接跳到任意节点；下方只显示当前步骤，「上一步 / 下一步」顺序推进
        View[] chips = new View[STEP_COUNT];
        for (int i = 0; i < STEP_COUNT; i++) {
            final int idx = i;
            stepChips[i] = Ui.chip(a, STEP_CHIPS[i], false);
            stepChips[i].setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showStep(idx); }
            });
            chips[i] = stepChips[i];
        }
        pageBody.addView(Ui.chipScroll(a, chips));
        tvStepPos = Ui.text(a, "", 13, M3.ON_SURFACE, true);
        pageBody.addView(tvStepPos, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, Ui.S2));
        stepHost = Ui.vbox(a);
        pageBody.addView(stepHost, new LinearLayout.LayoutParams(-1, -2));

        buildStep1();
        buildStep2();
        buildStep3();
        buildStep4();
        buildRestore();

        btnPrevStep = Ui.button(a, "‹ 上一步", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { showStep(curStep - 1); }
        });
        btnNextStep = Ui.button(a, "下一步 ›", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { showStep(curStep + 1); }
        });
        pageBody.addView(Ui.buttonRow(a, btnPrevStep, btnNextStep), Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        showStep(0);

        pageBody.addView(Ui.sectionTitle(a, "执行日志"));
        logScroll = new ScrollView(a);
        logScroll.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_LOW, Ui.R_M));
        logScroll.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S3));
        tvLog = Ui.text(a, "（尚无日志）", 11, M3.SECONDARY, false);
        tvLog.setTypeface(Typeface.MONOSPACE);
        tvLog.setTextIsSelectable(true);
        logScroll.addView(tvLog);
        pageBody.addView(logScroll, new LinearLayout.LayoutParams(-1, Ui.dp(a, 180)));
        pageBody.addView(new View(a), Ui.lpMargin(a, -1, 0, 0, 0, 0, Ui.S4));

        root.addView(sc.root, new FrameLayout.LayoutParams(-1, -1));

        usbRx = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent in) {
                String act = in == null ? null : in.getAction();
                if (ACTION_USB.equals(act)) {
                    permGranted = in.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                    CountDownLatch l = permLatch;
                    if (l != null) l.countDown();
                    return;
                }
                UsbDevice dev = in.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(act)) {
                    if (dev != null && dev.getVendorId() == S9Console.VID) {
                        int pid = dev.getProductId();
                        String tag = pid == S9Console.PID_CDC ? "04DA:FFFE 服务模式控制台"
                                : pid == S9Console.PID_SERVICE ? "04DA:2370 服务模式"
                                : pid == S9Console.PID_NORMAL ? "04DA:2372 正常模式 · USB 大容量存储"
                                : String.format(Locale.US, "04DA:%04X 正常模式/其他", pid);
                        log("相机 USB 接入（" + tag + "）");
                        onUsbAttached();
                    }
                } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(act)) {
                    if (dev != null && dev.getVendorId() == S9Console.VID) {
                        int pid = dev.getProductId();
                        if (pid == S9Console.PID_CDC) {
                            log("相机串口 USB 断开（04DA:FFFE）");
                            onUsbDetached();
                        } else {
                            log(String.format(Locale.US, "相机 USB 断开（04DA:%04X）", pid));
                            updateButtons();
                            setHeadState();
                        }
                    }
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_USB);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) a.registerReceiver(usbRx, f, Context.RECEIVER_NOT_EXPORTED);
        else a.registerReceiver(usbRx, f);

        try {
            lampWatch = new Runnable() {
                @Override public void run() { ui.post(new Runnable() { @Override public void run() { refreshLampUi(); } }); }
            };
            Lamp.watch(lampWatch);
        } catch (Throwable ignored) { }

        updateButtons();
    }

    private StepCard addStep(int idx, String title, String statusText) {
        final LinearLayout card = Ui.card(a);
        LinearLayout header = Ui.vbox(a);
        LinearLayout head = new LinearLayout(a);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView t = Ui.text(a, title, 15, M3.ON_SURFACE, true);
        head.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        header.addView(head, new LinearLayout.LayoutParams(-1, -2));
        final TextView st = Ui.text(a, statusText, 12, M3.ON_SURFACE_VARIANT, false);
        st.setLineSpacing(Ui.dp(a, 2), 1f);
        header.addView(st, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        card.addView(header, new LinearLayout.LayoutParams(-1, -2));
        final LinearLayout body = Ui.vbox(a);
        body.setPadding(0, Ui.dp(a, Ui.S3), 0, 0);
        card.addView(body, new LinearLayout.LayoutParams(-1, -2));
        card.setVisibility(View.GONE);
        stepHost.addView(card, Ui.lpMargin(a, -1, -2, 0, 0, 0, 0));
        StepCard sc = new StepCard(card, body, st, null);
        if (idx >= 0 && idx < STEP_COUNT) stepCards[idx] = sc;
        return sc;
    }

    /** 只显示某一步：更新芯片选中态、进度标题、上一步/下一步可用态，并滚回顶部。 */
    private void showStep(int idx) {
        if (idx < 0 || idx >= STEP_COUNT) return;
        try { android.util.Log.i("S9Deploy", "showStep " + idx + " (" + STEP_CHIPS[idx] + ")"); } catch (Throwable ignored) { }
        curStep = idx;
        for (int i = 0; i < STEP_COUNT; i++) {
            StepCard sc = stepCards[i];
            if (sc != null && sc.card != null) sc.card.setVisibility(i == idx ? View.VISIBLE : View.GONE);
            if (stepChips[i] != null) stepChips[i].setOn(i == idx);
        }
        if (tvStepPos != null) tvStepPos.setText("第 " + (idx + 1) + " / " + STEP_COUNT + " 步 · " + STEP_NAMES[idx]);
        setEnabled(btnPrevStep, idx > 0);
        setEnabled(btnNextStep, idx < STEP_COUNT - 1);
        if (stepHost != null) stepHost.requestLayout();
        if (pageBody != null) pageBody.requestLayout();
        if (pageScroll != null) pageScroll.scrollTo(0, 0);
    }

    private void buildStep1() {
        StepCard s = addStep(0, "① 只读检查机型 / 固件 / 当前 State", "未连接相机（连好后显示机型 / 固件 / State）");
        tv1Status = s.status;
        TextView tip = Ui.body(a, "1) 相机关机，按住 回放键 + AF-ON + 下方向键，拨电源 ON 保持 2~3 秒进服务模式。\n"
                + "2) 用 OTG 线把相机接到手机。\n"
                + "3) 点「连接并只读检查」，按提示拔插一次 USB 线。\n"
                + "4) 这一步只读，不写 Flash。");
        s.body.addView(tip, new LinearLayout.LayoutParams(-1, -2));
        btnProbe = Ui.button(a, "连接并只读检查", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { doConnect(); }
        });
        s.body.addView(btnProbe, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S3, 0, 0));
        btnProbeState = Ui.button(a, "只读重新探测当前 State", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { doProbeStateOnly(); }
        });
        s.body.addView(btnProbeState, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S2, 0, 0));
        s.body.addView(Ui.caption(a, "提示：若提示「未检测到相机」，请确认以三键服务模式开机且 OTG 线已连接；"
                + "停在等待 04DA:FFFE 时拔插一次 USB 线再点。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
    }

    private void buildStep2() {
        StepCard s = addStep(1, "② 刷入 State 8（写 Flash）", "需先完成第①步");
        tv2Status = s.status;
        TextView tip = Ui.body(a, "• 写入前自动备份七条白名单扇区到手机。\n"
                + "• 中间态会自动断点续刷；已是 State 8 则安全退出。\n"
                + "• 每步写入后回读校验，失败立即停止。\n"
                + "• 全程约 1–4 分钟，切勿拔线 / 断电 / 关机；开始前输入 YES。");
        s.body.addView(tip, new LinearLayout.LayoutParams(-1, -2));
        btnInstall = Ui.button(a, "刷入 State 8", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { confirmInstall(); }
        });
        s.body.addView(btnInstall, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S3, 0, 0));
    }

    private void buildRestore() {
        StepCard s = addStep(4, "还原原厂 State 0（独立操作 · 写 Flash）", "独立操作；需先完成第①步");
        tv5Status = s.status;
        TextView tip = Ui.body(a, "• 还原回原厂 State 0；中间态会自动续卸，已是 State 0 则安全退出。\n"
                + "• 每步写入后回读校验，失败立即停止。\n"
                + "• 全程约 1–4 分钟：期间切勿拔线、断电或关机；开始前需输入确认词 UNINSTALL。\n"
                + "• 还原完成后如需重新刷入，请从第②步重新开始。");
        s.body.addView(tip, new LinearLayout.LayoutParams(-1, -2));
        btnUninstall = Ui.button(a, "还原回原厂 State 0", Ui.BTN_DANGER, new View.OnClickListener() {
            @Override public void onClick(View v) { confirmUninstall(); }
        });
        s.body.addView(btnUninstall, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S3, 0, 0));

        s.body.addView(Ui.sectionTitle(a, "清理 SD 卡部署文件（不写相机）"));
        s.body.addView(Ui.body(a, "建议先完成上面的「还原回原厂 State 0」。相机正常开机、USB 大容量存储连手机后点下面按钮并选 SD 卡根目录：只删除 S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG 三个现役部署文件，以及旧版自启包遗留的 S9PRMR.DAT（有才删）；按文件名精确匹配，不会删除照片或其它文件。"));
        btnDeleteSd = Ui.button(a, "删除 SD 卡里的部署文件", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { confirmDeleteSd(); }
        });
        s.body.addView(btnDeleteSd, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S3, 0, 0));
        tvSdDelStatus = Ui.caption(a, "尚未删除 SD 卡部署文件");
        tvSdDelStatus.setLineSpacing(Ui.dp(a, 2), 1f);
        s.body.addView(tvSdDelStatus, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
    }

    private void buildStep4() {
        StepCard s = addStep(3, "④ 写入 SD 卡（S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG，含连灯）", "需先正常开机；连灯可选");
        tv4Status = s.status;
        TextView guide = Ui.body(a, "写入方式（推荐：相机 USB 大容量存储模式）\n"
                + "1) 先按第③步完成冷启动，让相机正常开机（不进服务模式）。\n"
                + "2) 相机菜单把 USB 模式设为「USB 大容量存储」，再用数据线连手机。\n"
                + "3) 首次写入点「选择 SD 卡目录并写入」；卡上已有旧文件要替换时点「更新 SD 卡文件（删旧换新）」，再在文件选择器里选卡根目录。\n"
                + "4) 写入后逐文件回读校验。\n"
                + "5) 先在系统里「安全弹出」再拔线，然后关机再开机一次。\n"
                + "\n"
                + "看不到 U 盘时先看下方「服务模式检测」：显示 04DA:2370 / 04DA:FFFE 说明相机还在服务模式，点「退出服务模式」再按提示断电重启；显示 04DA:2372 才是正常模式。\n"
                + "选不到 U 盘时改用「导出到手机存储」，再把三个文件复制到卡根。\n"
                + "连灯可选：回灯光页连一次可自动填 MAC，也可手填或留空。");
        s.body.addView(guide, new LinearLayout.LayoutParams(-1, -2));

        s.body.addView(Ui.sectionTitle(a, "服务模式检测 / 退出（卡在服务模式时用）"));
        tvServiceStatus = Ui.text(a, "服务模式检测：…", 12, M3.ON_SURFACE_VARIANT, false);
        tvServiceStatus.setLineSpacing(Ui.dp(a, 2), 1f);
        s.body.addView(tvServiceStatus, new LinearLayout.LayoutParams(-1, -2));
        btnExitService = Ui.button(a, "退出服务模式（清除 0x9340）", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { doExitServiceMode(); }
        });
        s.body.addView(btnExitService, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S2, 0, 0));
        s.body.addView(Ui.caption(a, "卡在服务模式（枚举为 04DA:2370 / 04DA:FFFE，手机看不到 U 盘）时用：App 自动检测当前 USB 模式，清除 RAM 选择子 0x9340=0 并回读确认，随后按提示拔线 → 直接拆电池 30 秒 → 装回正常开机。已是正常模式 04DA:2372 无需操作。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        s.body.addView(Ui.caption(a, "灯 MAC（可选，用于生成 S9FLASH.CFG）"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        etMac = new EditText(a);
        etMac.setHint("AA:BB:CC:DD:EE:FF（可留空：不生成 CFG）");
        etMac.setSingleLine(true);
        etMac.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        etMac.setTypeface(Typeface.MONOSPACE);
        etMac.setTextColor(M3.ON_SURFACE);
        etMac.setHintTextColor(M3.TEXT_3);
        etMac.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14);
        etMac.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_M));
        etMac.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2));
        String lm = S9Kit.lampMac(a);
        lastAutoMac = lm;
        if (lm != null) etMac.setText(lm);
        etMac.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) { refreshItems(); }
        });
        s.body.addView(etMac, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        btnReadMac = Ui.button(a, "重新读取灯光模块的灯 MAC", Ui.BTN_TEXT, new View.OnClickListener() {
            @Override public void onClick(View v) {
                String m = S9Kit.lampMac(a);
                if (m == null) { UiDialog.snack(a, "灯光模块中尚无灯 MAC：请先连接一次灯，或手动填写"); return; }
                etMac.setText(m);
                refreshItems();
                UiDialog.snack(a, "已填入灯 MAC：" + m);
            }
        });
        s.body.addView(btnReadMac, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), 0, Ui.S1, 0, 0));
        tv3Lamp = Ui.caption(a, "灯状态：读取中…");
        s.body.addView(tv3Lamp, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        btnLamp = Ui.button(a, "返回灯光控制页连接灯（可选）", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) {
                closePage();
                if (!LampPage.isOpen()) {
                    try { Lamp.init(a); LampPage.open(a); } catch (Throwable t) { UiDialog.snack(a, "打开灯光控制失败：" + t); }
                }
            }
        });
        s.body.addView(btnLamp, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S2, 0, 0));

        tv3Files = Ui.text(a, "正在计算文件校验…", 12, M3.ON_SURFACE_VARIANT, false);
        tv3Files.setTypeface(Typeface.MONOSPACE);
        tv3Files.setLineSpacing(Ui.dp(a, 2), 1f);
        s.body.addView(tv3Files, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        btnTree = Ui.button(a, "选择 SD 卡目录并写入", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { openTreePicker(TREE_WRITE); }
        });
        s.body.addView(btnTree, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S3, 0, 0));
        btnUpdate = Ui.button(a, "更新 SD 卡文件（删旧换新）", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { openTreePicker(TREE_UPDATE); }
        });
        s.body.addView(btnUpdate, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S2, 0, 0));
        s.body.addView(Ui.caption(a, "卡根已有旧版 S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG 时用「更新」：先删掉旧文件再写新版，逐文件回读校验；不改其他文件。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        btnExport = Ui.button(a, "导出到手机存储（手动拷卡用）", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { doExport(); }
        });
        s.body.addView(btnExport, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S2, 0, 0));
        s.body.addView(Ui.caption(a, "S9FLASH.CFG 只有一行 MAC；相机开机时读一次卡根。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
    }

    private void buildStep3() {
        StepCard s = addStep(2, "③ 冷启动（拔线 → 直接拆电池 30 秒 → 装回正常开机）", "刷入/还原完成后必做；本步不需要在 App 里点按钮");
        tv3Status = s.status;
        TextView tip = Ui.body(a, "刷入或还原完成后，按以下顺序操作：\n"
                + "1) 拔掉 USB / OTG 线，相机保持开机；\n"
                + "2) 不要先用电源开关关机（会把配置写回存档，冷启动后仍连成控制台）；\n"
                + "3) 保持开机直接拆电池，静置 30 秒；\n"
                + "4) 装回电池正常开机：只拨电源开关，不要按服务模式三键；\n"
                + "5) 开机后机背应显示 S9 闪光灯面板。\n"
                + "\n"
                + "拆电池断电即复原服务模式与 0x9340，本步不用在 App 里点按钮。\n"
                + "提示：仅执行第④步写入 SD 卡（未刷写 Flash）时，如相机未进入过服务模式可跳过本步。");
        s.body.addView(tip, new LinearLayout.LayoutParams(-1, -2));
    }

    // ================= 日志 / 状态 =================

    private void log(final String s) {
        try { android.util.Log.i("S9Deploy", String.valueOf(s)); } catch (Throwable ignored) { }
        ui.post(new Runnable() {
            @Override public void run() {
                if (logBuf.length() > 12000) logBuf.delete(0, logBuf.length() - 8000);
                logBuf.append(s).append('\n');
                if (tvLog != null) tvLog.setText(logBuf.toString());
                if (logScroll != null) {
                    logScroll.post(new Runnable() {
                        @Override public void run() { logScroll.fullScroll(View.FOCUS_DOWN); }
                    });
                }
            }
        });
    }

    private void snackLater(final String msg) {
        ui.post(new Runnable() { @Override public void run() { try { UiDialog.snack(a, msg); } catch (Throwable ignored) { } } });
    }

    private void setText(final TextView tv, final String s) {
        ui.post(new Runnable() { @Override public void run() { if (tv != null) tv.setText(s); } });
    }

    private void setHeadState() {
        ui.post(new Runnable() {
            @Override public void run() {
                if (tvHeadState == null) return;
                if (flash == null || curState < 0) {
                    UsbManager umHead = (UsbManager) a.getSystemService(Context.USB_SERVICE);
                    int m = usbMode(umHead);
                    if (m == USB_NORMAL) {
                        int pid = usbNormalPid(umHead);
                        tvHeadState.setText(pid == S9Console.PID_NORMAL
                                ? "相机：正常模式（04DA:2372 · USB 大容量存储）✓ 不在服务模式"
                                : String.format(Locale.US, "相机：正常模式（04DA:%04X）✓ 不在服务模式", pid));
                        tvHeadState.setTextColor(M3.OK);
                    } else if (m == USB_SERVICE_CONSOLE) {
                        tvHeadState.setText("相机：服务模式（04DA:FFFE 控制台）· 到第①步连接，或在第④步退出服务模式");
                        tvHeadState.setTextColor(M3.WARN);
                    } else if (m == USB_SERVICE_BOOT) {
                        tvHeadState.setText("相机：服务模式（04DA:2370）· 到第①步连接，或在第④步退出服务模式");
                        tvHeadState.setTextColor(M3.WARN);
                    } else {
                        tvHeadState.setText("相机：未连接（到第①步连接并只读检查）");
                        tvHeadState.setTextColor(M3.ON_SURFACE_VARIANT);
                    }
                } else {
                    tvHeadState.setText("相机：" + curModel + " / FW " + curFw + " · Flash State "
                            + curState + "（" + stateMeaning(curState) + "）");
                    tvHeadState.setTextColor(curState == 8 ? M3.OK : M3.WARN);
                }
            }
        });
    }

    private static String stateMeaning(int st) {
        if (st == 0) return "原厂未安装";
        if (st >= 8) return "已安装持久化底座";
        return "安装中间态，可续刷/续卸";
    }

    private static String fnvText(long[] fnv) {
        if (fnv == null) return "";
        StringBuilder sb = new StringBuilder();
        for (long v : fnv) {
            if (sb.length() > 0) sb.append(" / ");
            sb.append(String.format(Locale.US, "%08X", v & 0xFFFFFFFFL));
        }
        return sb.toString();
    }

    private void updateButtons() {
        ui.post(new Runnable() {
            @Override public void run() {
                boolean connected = flash != null && link != null;
                UsbManager umNow = (UsbManager) a.getSystemService(Context.USB_SERVICE);
                boolean usbPresent = umNow != null
                        && (S9Console.find(umNow, S9Console.PID_CDC) != null
                        || S9Console.find(umNow, S9Console.PID_SERVICE) != null);
                // 只要相机 USB 在线就允许点（会话失效时操作内部会自动重连），不再要求先有活动会话
                boolean canAct = !busy && (connected || usbPresent);
                setEnabled(btnProbe, !busy);
                setEnabled(btnInstall, canAct && curState != 8);
                setEnabled(btnUninstall, canAct && curState != 0);
                setEnabled(btnProbeState, canAct);
                setEnabled(btnExport, !busy);
                setEnabled(btnTree, !busy);
                setEnabled(btnUpdate, !busy);
                setEnabled(btnLamp, !busy);
                setEnabled(btnReadMac, !busy);
                setEnabled(btnExitService, !busy);
                setEnabled(btnDeleteSd, !busy);
                refreshServiceUiOnUi();
            }
        });
    }

    private static void setEnabled(TextView b, boolean en) {
        if (b == null) return;
        b.setEnabled(en);
        b.setAlpha(en ? 1f : 0.4f);
    }

    /** 只读 UsbManager 设备列表判断当前相机 USB 模式（不打开设备、不写任何东西）。 */
    private static int usbMode(UsbManager um) {
        if (um == null) return USB_NONE;
        if (S9Console.find(um, S9Console.PID_CDC) != null) return USB_SERVICE_CONSOLE;
        if (S9Console.find(um, S9Console.PID_SERVICE) != null) return USB_SERVICE_BOOT;
        if (usbNormalPid(um) != 0) return USB_NORMAL;
        return USB_NONE;
    }

    /** 非服务模式的松下（VID 04DA）USB 设备 PID：正常开机可能是 04DA:2372（大容量存储）或 04DA:2381（HID）等，无则 0。 */
    private static int usbNormalPid(UsbManager um) {
        if (um == null) return 0;
        try {
            for (UsbDevice d : um.getDeviceList().values()) {
                if (d == null || d.getVendorId() != S9Console.VID) continue;
                int pid = d.getProductId();
                if (pid != S9Console.PID_CDC && pid != S9Console.PID_SERVICE) return pid;
            }
        } catch (Throwable ignored) { }
        return 0;
    }

    /** 刷新第④步「服务模式检测」状态行：只根据 USB 枚举判断是否在服务模式，不写任何东西。 */
    private void refreshServiceUiOnUi() {
        if (tvServiceStatus == null) return;
        int mode = usbMode((UsbManager) a.getSystemService(Context.USB_SERVICE));
        String base;
        int color;
        if (mode == USB_NORMAL) {
            int pid = usbNormalPid((UsbManager) a.getSystemService(Context.USB_SERVICE));
            String tag = pid == S9Console.PID_NORMAL
                    ? "正常模式（04DA:2372 · USB 大容量存储）"
                    : String.format(Locale.US, "非服务模式（04DA:%04X）", pid);
            boolean exited = exitGuide != null;
            exitGuide = null;
            base = "服务模式检测：" + tag + (exited ? " ✓ 已退出服务模式" : " ✓ 未处于服务模式");
            color = M3.OK;
            if (exited) log("检测到" + tag + "：已退出服务模式 ✓");
        } else if (mode == USB_SERVICE_CONSOLE) {
            base = "服务模式检测：检测到服务模式（04DA:FFFE 控制台）→ 可点下方「退出服务模式」";
            color = M3.WARN;
        } else if (mode == USB_SERVICE_BOOT) {
            base = "服务模式检测：检测到服务模式（04DA:2370 · 串口未开）→ 可点下方「退出服务模式」";
            color = M3.WARN;
        } else {
            base = "服务模式检测：未检测到相机（OTG 接好后自动显示；正常模式应为 04DA:2372）";
            color = M3.ON_SURFACE_VARIANT;
        }
        if (exitGuide != null) {
            tvServiceStatus.setText(base + "\n" + exitGuide);
            tvServiceStatus.setTextColor(M3.WARN);
        } else {
            tvServiceStatus.setText(base);
            tvServiceStatus.setTextColor(color);
        }
    }

    private void refreshLampUi() {
        try {
            Lamp l = Lamp.get();
            String mac = l == null ? null : S9Kit.normalizeMac(l.mac());
            String status;
            if (l == null) status = "灯光模块未初始化";
            else status = l.statusText();
            final String txt = "灯状态：" + status + " · 已保存 MAC：" + (mac == null ? "无" : mac)
                    + (AppSettings.flashEnabled() ? "" : "（设置 › 模块 ›「闪光灯控制」当前关闭）");
            if (tv3Lamp != null) setText(tv3Lamp, txt);
            if (etMac != null) {
                final String fm = mac;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (fm == null || etMac.getText() == null) return;
                        String cur = etMac.getText().toString().trim();
                        if (cur.equalsIgnoreCase(fm)) return;
                        // 仅当输入框为空或仍为上次自动填入的值时覆盖，保留用户手动修改
                        if (cur.isEmpty() || (lastAutoMac != null && cur.equalsIgnoreCase(lastAutoMac))) {
                            etMac.setText(fm);
                            lastAutoMac = fm;
                            refreshItems();
                        }
                    }
                });
            }
        } catch (Throwable ignored) { }
    }

    // ================= 后台任务 =================

    private void runJob(final String name, final Job job) {
        if (busy) { UiDialog.snack(a, "上一个操作还在执行，请稍等…"); return; }
        busy = true;
        updateButtons();
        try { a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); } catch (Throwable ignored) { }
        log("== " + name + " ==");
        exec.execute(new Runnable() {
            @Override public void run() {
                try {
                    job.run();
                } catch (Throwable t) {
                    String msg = t.getMessage();
                    if (msg == null || msg.length() == 0) msg = t.getClass().getSimpleName();
                    log("✗ " + name + " 失败：" + msg);
                    snackLater("✗ " + name + " 失败：" + msg);
                } finally {
                    busy = false;
                    try { a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); } catch (Throwable ignored) { }
                    updateButtons();
                    setHeadState();
                }
            }
        });
    }

    // ================= ① 连接与只读检查 =================

    private void requestPermissionBlocking(final UsbManager um, final UsbDevice d) throws IOException {
        if (um.hasPermission(d)) return;
        final CountDownLatch latch = new CountDownLatch(1);
        permGranted = false;
        permLatch = latch;
        log("申请 USB 权限（系统弹窗请点「允许」）…");
        snackLater("请在系统弹窗中允许访问 USB 设备");
        a.runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    Intent intent = new Intent(ACTION_USB).setPackage(a.getPackageName());
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                    if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
                    PendingIntent pi = PendingIntent.getBroadcast(a, 2001, intent, flags);
                    um.requestPermission(d, pi);
                } catch (Throwable t) {
                    log("requestPermission 调用失败：" + t);
                    CountDownLatch l = permLatch;
                    if (l != null) l.countDown();
                }
            }
        });
        long deadline = System.currentTimeMillis() + 45000;
        try {
            while (System.currentTimeMillis() < deadline) {
                // 点了「允许」后权限立即生效：即使广播被系统吞掉也能继续
                if (um.hasPermission(d)) { permLatch = null; permGranted = true; return; }
                if (latch.getCount() == 0) break;
                if (latch.await(150, TimeUnit.MILLISECONDS)) break;
            }
        } catch (InterruptedException e) {
            permLatch = null;
            throw new IOException("已取消");
        }
        permLatch = null;
        if (permGranted || um.hasPermission(d)) return;
        throw new IOException("USB 权限未授予：请在系统弹窗中点「允许」；若没有出现弹窗，请拔插 OTG 线后重试（或到系统设置里给本应用授 USB 权限）");
    }

    private void doConnect() {
        runJob("连接相机并只读检查", new Job() {
            @Override public void run() throws Exception {
                closeSession();
                setText(tv1Status, "正在查找相机 USB 设备…");
                UsbManager um = (UsbManager) a.getSystemService(Context.USB_SERVICE);
                if (um == null) throw new IOException("系统没有 USB 服务");
                UsbDevice cdc = S9Console.find(um, S9Console.PID_CDC);
                if (cdc == null) {
                    UsbDevice svc = S9Console.find(um, S9Console.PID_SERVICE);
                    if (svc == null) {
                        setText(tv1Status, "未检测到相机：请确认三键进服务模式开机 + OTG 线接手机");
                        throw new IOException("未检测到相机（04DA:2370 / 04DA:FFFE 都不在）");
                    }
                    log("检测到服务模式 04DA:2370，申请 USB 权限…");
                    setText(tv1Status, "检测到服务模式 04DA:2370，申请 USB 权限…");
                    requestPermissionBlocking(um, svc);
                    log("只读探测服务模式（机型/固件/配置库）…");
                    setText(tv1Status, "读取服务模式机型 / 固件 / 配置库…");
                    S9ServiceUsb su = S9ServiceUsb.open(um, svc);
                    try {
                        S9ServiceUsb.Probe p = su.probe();
                        log("服务模式应答：型号 " + p.modelId + "，固件块 " + (p.fwAscii == null ? "" : p.fwAscii.trim()));
                        su.enableConsole(p);
                        log("已写入 RAM 0x9340=1（开启串口控制台）并回读校验");
                    } finally {
                        try { su.close(); } catch (Throwable ignored) { }
                    }
                    log("已写入 0x9340=1：请拔插一次 OTG/USB 线，等待 04DA:FFFE 枚举（最多 60 秒）…");
                    snackLater("已开启串口：请拔插一次 USB 线，向导会自动继续");
                    long deadline = System.currentTimeMillis() + 60000;
                    int lastSec = -1;
                    while (System.currentTimeMillis() < deadline) {
                        if (Thread.currentThread().isInterrupted()) throw new IOException("已取消");
                        cdc = S9Console.find(um, S9Console.PID_CDC);
                        if (cdc != null) break;
                        int left = (int) ((deadline - System.currentTimeMillis()) / 1000);
                        if (left != lastSec) {
                            lastSec = left;
                            setText(tv1Status, "已开启串口：请拔插一次 USB 线（等待 04DA:FFFE，剩余 " + Math.max(0, left) + " 秒）…");
                        }
                        Thread.sleep(250);
                    }
                    if (cdc == null) {
                        setText(tv1Status, "等待 04DA:FFFE 超时：请拔插 USB 线后再点按「连接并只读检查」");
                        throw new IOException("等待 04DA:FFFE 超时（请拔插一次 USB 线后重试）");
                    }
                    log("已检测到 04DA:FFFE 串口控制台");
                }
                requestPermissionBlocking(um, cdc);
                log("打开 04DA:FFFE 命令控制台（115200 8N1）…");
                setText(tv1Status, "打开串口控制台（04DA:FFFE）…");
                S9Console c = S9Console.open(um, cdc);
                S9Flash f = null;
                stageTo1 = true;
                try {
                    f = new S9Flash(a, c, new S9Flash.Log() {
                        @Override public void line(String s) {
                            log(s);
                            if (stageTo1) {
                                String t = s == null ? "" : s.trim();
                                if (t.length() > 0) setText(tv1Status, t);
                            }
                        }
                    });
                    setText(tv1Status, "读取相机机型 / 固件…");
                    String[] v = f.identifyAndCheck();
                    log("相机自报：" + v[0] + " / FW " + v[1]);
                    setText(tv1Status, "已连接 " + v[0] + " / FW " + v[1] + "，准备只读检查…");
                    f.prepare();
                    int st = f.probeState();
                    link = c;
                    flash = f;
                    curState = st;
                    curModel = v[0];
                    curFw = v[1];
                    usbStale = false;
                    String stTxt = st >= 0 ? ("State " + st + "（" + stateMeaning(st) + "），整块 FNV " + fnvText(f.lastFnv))
                            : ("未知/非标态，整块 FNV " + fnvText(f.lastFnv));
                    log("只读检查完成：Flash " + stTxt);
                    setText(tv1Status, "已连接 ✓ " + v[0] + " / FW " + v[1] + " · Flash " + stTxt);
                    setText(tv2Status, "当前 Flash：State " + st + "（" + stateMeaning(st) + "）"
                            + (st < 8 && st >= 0 ? " · 可点「刷入 State 8」" : ""));
                    setText(tv5Status, "当前 Flash：State " + st + "（" + stateMeaning(st) + "）"
                            + (st > 0 ? " · 可点「还原回原厂 State 0」" : " · 已是原厂 State 0"));
                    ui.post(new Runnable() { @Override public void run() { updateButtons(); setHeadState(); } });
                } catch (Throwable t) {
                    if (f != null) { try { f.cleanup(); } catch (Throwable ignored) { } }
                    try { c.close(); } catch (Throwable ignored) { }
                    throw t;
                } finally {
                    stageTo1 = false;
                }
            }
        });
    }

    // ================= ② State 8 刷写 / 卸载 =================

    private void confirmInstall() {
        if (busy) return;
        if (flash != null && curState >= 8) { UiDialog.snack(a, "当前已是 State 8，无需重复刷写"); return; }
        UsbManager um0 = (UsbManager) a.getSystemService(Context.USB_SERVICE);
        boolean usbHere = um0 != null && (S9Console.find(um0, S9Console.PID_CDC) != null
                || S9Console.find(um0, S9Console.PID_SERVICE) != null);
        if (flash == null && !usbHere) { UiDialog.snack(a, "未检测到相机：请检查 OTG 线与服务模式开机"); return; }
        String range = curState >= 0 ? ("State " + curState + " → 8") : "自动识别当前 State → 8";
        UiDialog.input(a, "确认刷入 State 8",
                "将改写相机 Flash 的七条白名单扇区（" + range + "）。请输入大写 YES 继续，其他内容取消", "",
                new UiDialog.OnText() {
                    @Override public void onText(String s) {
                        if (!"YES".equals(s)) { UiDialog.snack(a, "未输入 YES，已取消（零写入）"); return; }
                        runFlashChain(true);
                    }
                });
    }

    private void confirmUninstall() {
        if (busy) return;
        if (flash != null && curState == 0) { UiDialog.snack(a, "当前已是原厂 State 0，无需还原"); return; }
        UsbManager um0 = (UsbManager) a.getSystemService(Context.USB_SERVICE);
        boolean usbHere = um0 != null && (S9Console.find(um0, S9Console.PID_CDC) != null
                || S9Console.find(um0, S9Console.PID_SERVICE) != null);
        if (flash == null && !usbHere) { UiDialog.snack(a, "未检测到相机：请检查 OTG 线与服务模式开机"); return; }
        String from = curState > 0 ? ("State " + curState) : "当前实测 State";
        UiDialog.input(a, "确认还原原厂 State 0",
                "将把 Flash 从 " + from + " 还原回原厂 State 0。请输入大写 UNINSTALL 继续，其他内容取消", "",
                new UiDialog.OnText() {
                    @Override public void onText(String s) {
                        if (!"UNINSTALL".equals(s)) { UiDialog.snack(a, "未输入 UNINSTALL，已取消（零写入）"); return; }
                        runFlashChain(false);
                    }
                });
    }

    private void runFlashChain(final boolean install) {
        runJob(install ? "刷入 State 8" : "卸载回 State 0", new Job() {
            @Override public void run() throws Exception {
                final TextView stv = install ? tv2Status : tv5Status;
                if (flash == null || link == null || usbStale) {
                    setText(stv, "会话未连接或已失效，正在自动重连并只读检查…");
                    log("会话未连接或已失效：自动重连 04DA:FFFE 并只读检查（不写 Flash）…");
                    ensureSession();
                }
                final S9Flash f = flash;
                if (f == null || link == null) throw new IOException("未能建立相机会话：请重新执行第①步「连接并只读检查」");
                try {
                final int start = curState;
                setText(stv, "正在只读备份七条白名单扇区…");
                log("只读备份七条白名单扇区（不写 Flash）…");
                byte[][] imgs = f.backupSectors();
                String bak = S9Kit.saveBackup(a, f.sectorAddresses(), imgs);
                log("备份目录：" + S9Kit.backupDir(a).getAbsolutePath());
                log(bak);
                int expected = install ? 8 : 0;
                if (start == expected) {
                    curState = start;
                    String res = f.runChain(install, start, null);
                    log(res);
                    setText(stv, res + "（未写入任何字节）");
                    return;
                }
                setText(stv, (install ? "正在刷入 State 8" : "正在还原回原厂 State 0") + "（起始 State " + start + "）…");
                String res = f.runChain(install, start, new S9Flash.Progress() {
                    @Override public void onStep(String name, int before, int after, int phase) {
                        if (phase == 0) setText(stv, "正在执行 " + name + "（State " + before + " → " + after + "）…");
                        else setText(stv, name + " 完成（State " + after + "）· 继续下一步…");
                    }
                });
                curState = expected;
                log(res);
                setHeadState();
                setText(tv1Status, "已连接 ✓ " + curModel + " / FW " + curFw + " · Flash State " + curState
                        + "（" + stateMeaning(curState) + "）");
                setText(stv, (install ? "刷入完成：Flash 现为 State 8（已安装持久化底座）" : "还原完成：Flash 现为原厂 State 0")
                        + "。下一步：按第③步拔线 → 直接拆电池 30 秒 → 装回正常开机（不要按三键），之后再做第④步写入 SD 卡。");
                log("完成：当前 State " + curState + "。请按第③步拔线 → 直接拆电池 30 秒 → 装回正常开机，然后第④步写入 SD 卡。");
                } catch (Exception e) {
                    // 刷写/还原失败后会话状态不可信：关闭会话，要求重新做第①步
                    usbStale = true;
                    dropSessionSilently();
                    ui.post(new Runnable() { @Override public void run() { updateButtons(); setHeadState(); } });
                    String msg = e.getMessage();
                    throw new IOException((msg == null || msg.length() == 0 ? e.toString() : msg)
                            + "（会话已关闭，请重新执行第①步后重试）");
                }
            }
        });
    }

    private void doProbeStateOnly() {
        runJob("只读探测状态", new Job() {
            @Override public void run() throws Exception {
                if (flash == null || link == null || usbStale) {
                    setText(tv1Status, "会话未连接或已失效，正在自动重连并只读检查…");
                    ensureSession();
                    return;
                }
                final S9Flash f = flash;
                if (f == null) throw new IOException("会话已断开，请重新做第①步连接");
                int st = f.probeState();
                curState = st;
                log("只读重新探测：State " + st + "（" + stateMeaning(st) + "），整块 FNV " + fnvText(f.lastFnv));
                setText(tv2Status, "当前 Flash：State " + st + "（" + stateMeaning(st) + "）"
                        + (st < 8 && st >= 0 ? " · 可点「刷入 State 8」" : ""));
                setText(tv5Status, "当前 Flash：State " + st + "（" + stateMeaning(st) + "）"
                        + (st > 0 ? " · 可点「还原回原厂 State 0」" : " · 已是原厂 State 0"));
                setText(tv1Status, "已连接 ✓ " + curModel + " / FW " + curFw + " · Flash State " + st
                        + "（" + stateMeaning(st) + "）");
            }
        });
    }

    // ================= ④ 退出服务模式（清除 0x9340） =================

    private void doExitServiceMode() {
        runJob("退出服务模式", new Job() {
            @Override public void run() throws Exception {
                UsbManager um = (UsbManager) a.getSystemService(Context.USB_SERVICE);
                if (um == null) throw new IOException("系统没有 USB 服务");
                UsbDevice cdc = S9Console.find(um, S9Console.PID_CDC);
                UsbDevice svc = S9Console.find(um, S9Console.PID_SERVICE);
                if (cdc == null && svc == null) {
                    if (S9Console.find(um, S9Console.PID_NORMAL) != null) {
                        log("检测到正常模式 04DA:2372：不在服务模式，无需退出");
                        snackLater("相机已是正常模式 04DA:2372，无需退出服务模式");
                        return;
                    }
                    log("未检测到相机（04DA:2370 / 04DA:FFFE 都不在）");
                    snackLater("未检测到相机：请确认 OTG 线与相机连接；正常模式应为 04DA:2372");
                    return;
                }
                if (flash != null || link != null) {
                    log("退出服务模式要先重开 USB 接口：已关闭向导当前会话；之后需要刷写请重新做第①步");
                    dropSessionSilently();
                    usbStale = true;
                    setText(tv1Status, "退出服务模式：已关闭当前会话；需要刷写时请重新做第①步「连接并只读检查」");
                }
                int before, after;
                if (cdc != null) {
                    log("检测到服务模式 04DA:FFFE 控制台：申请 USB 权限并读取 0x9340…");
                    requestPermissionBlocking(um, cdc);
                    S9Console c = S9Console.open(um, cdc);
                    try {
                        try { c.command("version", 4000); }
                        catch (IOException ve) { log("version 预热失败（继续尝试读取）：" + msgOf(ve)); }
                        try {
                            before = c.readOw(SELECTOR);
                        } catch (IOException e1) {
                            log("read_ow 首次失败，尝试恢复控制台：" + msgOf(e1));
                            c.recover();
                            before = c.readOw(SELECTOR);
                        }
                        log(String.format(Locale.US, "0x9340 当前 = 0x%04X", before));
                        if (before != 0 && before != 1) {
                            throw new IOException(String.format(Locale.US, "0x9340 读数异常：0x%04X，未写入", before));
                        }
                        if (before == 1) {
                            c.writeOw(0, SELECTOR);
                            Thread.sleep(300);
                            after = c.readOw(SELECTOR);
                            log(String.format(Locale.US, "已写入 0x9340=0000，回读 = 0x%04X", after));
                            if (after != 0) {
                                throw new IOException(String.format(Locale.US, "0x9340 未清零：回读 0x%04X", after));
                            }
                        } else {
                            after = 0;
                            log("0x9340 已是 0000，无需写入");
                        }
                    } finally {
                        try { c.close(); } catch (Throwable ignored) { }
                    }
                } else {
                    log("检测到服务模式 04DA:2370（串口未开）：申请 USB 权限并读取配置库 0x9340…");
                    requestPermissionBlocking(um, svc);
                    S9ServiceUsb su = S9ServiceUsb.open(um, svc);
                    try {
                        S9ServiceUsb.Probe p = su.probe();
                        log("04DA:2370 应答：型号 " + p.modelId + String.format(Locale.US,
                                "，0x9340 live=0x%04X saved=0x%04X/0x%04X", p.wLive, p.w10, p.w11));
                        if (!"DSCD641".equals(p.modelId == null ? "" : p.modelId.trim())) {
                            throw new IOException("机型不符（" + p.modelId + "，期望 DSCD641），已中止");
                        }
                        if (p.w10 != 0 || p.w11 != 0) {
                            throw new IOException(String.format(Locale.US,
                                    "存档里的 0x9340 非原厂值（0x%04X / 0x%04X），已中止写入；请勿用电源开关关机", p.w10, p.w11));
                        }
                        before = p.wLive;
                        if (before == 0) {
                            after = 0;
                            log("RAM 选择子 0x9340 已是 0000，无需写入");
                        } else if (before == 1) {
                            su.disableConsole(p);
                            after = 0;
                            log("已写入 RAM 选择子 0x9340=0000（ACK 全零 + live 回读一致 + 存档 bank 0x10/0x11 未变）");
                        } else {
                            throw new IOException(String.format(Locale.US, "0x9340 live 读数异常：0x%04X，未写入", before));
                        }
                    } finally {
                        try { su.close(); } catch (Throwable ignored) { }
                    }
                }
                String head = before == 1
                        ? String.format(Locale.US, "✓ 已清除 0x9340（0x0001 → 0x%04X，已回读确认）。", after)
                        : "✓ 0x9340 已是 0000（无需再清）。";
                String tail = "请按顺序：① 拔掉 OTG 线，相机保持开机；② 不要先用电源开关关机，直接拆电池静置 30 秒；"
                        + "③ 装回电池只拨电源开关正常开机（不要按三键）。重新接 OTG 后这里显示 04DA:2372 即退出成功。";
                exitGuide = head + "\n" + tail;
                log(head + tail);
                snackLater(before == 1 ? "已清除 0x9340；请拔线后保持开机直接拆电池 30 秒，再正常开机"
                        : "0x9340 已是 0000；请拔线后保持开机直接拆电池 30 秒，再正常开机");
                updateButtons();
            }
        });
    }

    private static String msgOf(Throwable t) {
        if (t == null) return "";
        String m = t.getMessage();
        return m == null || m.length() == 0 ? t.toString() : m;
    }
    // ================= ③ 文件导出 / 写卡 =================

    private String currentMacInput() {
        return etMac == null || etMac.getText() == null ? "" : etMac.getText().toString().trim();
    }

    private void refreshItems() {
        final String mac = currentMacInput();
        final Context ctx = a.getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final List<S9Kit.Item> items = S9Kit.buildItems(ctx, mac);
                    itemsCache = items;
                    StringBuilder sb = new StringBuilder();
                    boolean cfg = false;
                    for (S9Kit.Item it : items) {
                        sb.append(it.name).append("  ").append(it.size()).append(" B  sha256=")
                                .append(it.sha256.substring(0, 12)).append("…");
                        if (S9Kit.NAME_CFG.equals(it.name)) {
                            cfg = true;
                            sb.append("  [MAC=").append(S9Kit.normalizeMac(mac)).append("]");
                        }
                        sb.append('\n');
                    }
                    if (!cfg) {
                        sb.append("S9FLASH.CFG：未生成 —— 灯 MAC 为空或格式不对（可留空不生成，或填 AA:BB:CC:DD:EE:FF）\n");
                    }
                    sb.append("S9FLASH.CFG 固定格式 MAC=XX:XX:XX:XX:XX:XX（含换行 22 字节，上限 63 字节）");
                    final String text = sb.toString();
                    ui.post(new Runnable() { @Override public void run() { if (tv3Files != null) tv3Files.setText(text); } });
                } catch (final Throwable t) {
                    ui.post(new Runnable() { @Override public void run() {
                        if (tv3Files != null) tv3Files.setText("读取打包文件失败：" + t.getMessage());
                    } });
                }
            }
        }).start();
    }

    private void confirmDeleteSd() {
        if (busy) { UiDialog.snack(a, "上一个操作还在执行，请稍等…"); return; }
        UiDialog.confirm(a, "删除 SD 卡部署文件",
                "只删除所选目录（请选 SD 卡根目录）里的部署文件：S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG，以及旧版自启包遗留的 S9PRMR.DAT（有才删）；照片和其他文件一律不动。",
                "选择目录并删除", new Runnable() {
                    @Override public void run() { openTreePicker(TREE_DELETE); }
                },
                "取消", null);
    }

    private void openTreePicker(int mode) {
        if (busy) { UiDialog.snack(a, "上一个操作还在执行，请稍等…"); return; }
        treeMode = mode;
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            a.startActivityForResult(i, REQ_TREE);
        } catch (Throwable t) {
            UiDialog.snack(a, "无法打开目录选择器：" + t);
        }
    }

    /** SAF 选目录返回：按当前模式走写入 / 更新 / 删除部署文件。 */
    private void onTreePicked(final Uri uri) {
        if (treeMode == TREE_DELETE) deleteTree(uri);
        else writeTree(uri);
    }

    private void deleteTree(final Uri uri) {
        runJob("删除 SD 卡部署文件", new Job() {
            @Override public void run() throws Exception {
                String res = S9Kit.deleteFromTree(a, uri, S9Kit.SD_DELETE_NAMES);
                log("删除所选目录部署文件：\n" + res);
                int deleted = 0, missing = 0, failed = 0;
                if (res != null) {
                    for (String line : res.split("\n")) {
                        if (line.startsWith("已删除 ")) deleted++;
                        else if (line.startsWith("未发现 ")) missing++;
                        else if (line.startsWith("删除失败 ")) failed++;
                    }
                }
                String msg = "已删除部署文件 " + deleted + " 个"
                        + (missing > 0 ? "，未发现 " + missing + " 个" : "")
                        + (failed > 0 ? "，失败 " + failed + " 个（见日志）" : "")
                        + "；未触碰照片和其它文件。请先在系统里「安全移除 / 弹出」再拔线。";
                setText(tvSdDelStatus, msg);
                if (failed > 0) throw new IOException("有 " + failed + " 个部署文件删除失败（见日志），可到文件管理里手动删除");
                snackLater("已删除 SD 卡部署文件 " + deleted + " 个" + (missing > 0 ? "（另 " + missing + " 个未发现）" : ""));
            }
        });
    }

    private void writeTree(final Uri uri) {
        final boolean update = (treeMode == TREE_UPDATE);
        runJob(update ? "更新 SD 卡目录（删旧换新）" : "写入 SD 卡目录", new Job() {
            @Override public void run() throws Exception {
                List<S9Kit.Item> items = S9Kit.buildItems(a, currentMacInput());
                itemsCache = items;
                String res = update ? S9Kit.updateTree(a, uri, items) : S9Kit.writeToTree(a, uri, items);
                log((update ? "更新所选目录成功：\n" : "写入所选目录成功：\n") + res);
                int deleted = 0;
                if (update && res != null) {
                    for (String line : res.split("\n")) {
                        if (line.startsWith("已删除旧")) deleted++;
                    }
                }
                boolean fsyncOk = res != null && !res.contains("fsync 未生效");
                String head = update
                        ? ("已更新所选目录（先删除旧文件 " + deleted + " 个，再写入并回读校验 " + items.size() + " 个文件")
                        : ("已写入所选目录并逐文件回读校验 " + items.size() + " 个文件");
                setText(tv4Status, (fsyncOk ? head + " ✓" : head + "，但 fsync 未生效，数据可能未落盘 ⚠")
                        + "。请先在系统通知栏/文件管理里「安全移除 / 弹出」该存储，再拔线取下 SD 卡。");
            }
        });
    }

    private void doExport() {
        runJob("导出到手机存储", new Job() {
            @Override public void run() throws Exception {
                List<S9Kit.Item> items = S9Kit.buildItems(a, currentMacInput());
                itemsCache = items;
                File dir = S9Kit.exportDir();
                String res;
                File used = dir;
                try {
                    res = S9Kit.exportToDir(items, dir);
                } catch (Throwable t) {
                    File alt = new File(a.getExternalFilesDir(null), "S9Deploy");
                    log("公共目录写入失败：" + t.getMessage() + "，改写到 App 专属目录…");
                    res = S9Kit.exportToDir(items, alt);
                    used = alt;
                }
                log("导出结果：\n" + res);
                setText(tv4Status, "已导出 " + items.size() + " 个文件到 " + used.getAbsolutePath()
                        + "（已回读 SHA-256 校验）。把它们拷到 SD 卡根目录即可。");
            }
        });
    }
}
