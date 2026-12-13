package com.fish.lumixhub;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.fish.lumixhub.wifi.CamBle;
import com.fish.lumixhub.wifi.LumixCam;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 快门遥控：一个大快门盘 + 连接状态 + 悬浮快门球。
 *
 * <p>触发路径与灯光页完全一致（Wi-Fi 遥控 → 蓝牙遥控），不新增协议、不改时序。
 * 从「专业创作」直接进，不用先绕进灯光页。</p>
 */
public final class ShutterPage {

    private static ShutterPage I;

    /** 两次快门之间的最小间隔（ms），防止连点把相机打进保护态。 */
    private static final long MIN_GAP_MS = 700L;

    private final Activity a;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    private TextView state;
    private Ui.Dot camDot;
    private TextView camValue;
    private Ui.Dot bleDot;
    private TextView bleValue;

    private long lastFire;
    private volatile boolean closed;
    /** 快门盘下方的状态文案：跨旋转重排保留，旋转后不会退回初始提示。 */
    private String stateText = "点快门盘拍摄";

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (closed) return;
            refresh();
            ui.postDelayed(this, 2000);
        }
    };

    private ShutterPage(Activity act) {
        a = act;
        root = new FrameLayout(act);
        root.setBackgroundColor(M3.BG);
        root.setClickable(true);
        root.setFocusable(true);
    }

    public static void open(Activity act) {
        if (act == null) return;
        try {
            if (I != null && I.a == act && I.root.getParent() != null) {
                I.root.bringToFront();
                I.refresh();
                return;
            }
            // 旧实例已经脱离视图树：先把它的轮询和旋转登记收掉，否则会留下一个永久轮询的僵尸页
            if (I != null) closePage();
            final ShutterPage p = new ShutterPage(act);
            p.build();
            I = p;
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            M3.setRotatable(p.root, new M3.Rotatable() {
                @Override public void onRotated() { p.rebuild(); }
            });
            p.refresh();
            p.ui.postDelayed(p.poll, 2000);
        } catch (Throwable t) {
            UiDialog.snack(act, "打开快门遥控失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    public static void closePage() {
        ShutterPage p = I;
        if (p == null) return;
        I = null;
        p.closed = true;
        p.ui.removeCallbacks(p.poll);
        try { p.pool.shutdownNow(); } catch (Throwable ignored) { }
        M3.clearRotatable(p.root);
        try {
            ViewGroup parent = (ViewGroup) p.root.getParent();
            if (parent != null) parent.removeView(p.root);
        } catch (Throwable ignored) { }
    }

    /** 屏幕转了：就地按新方向重排，状态不清空。 */
    private void rebuild() {
        try {
            root.removeAllViews();
            build();
            refresh();
        } catch (Throwable t) {
            Diag.log("shutter", "旋转重排失败：" + t);
        }
    }

    private void build() {
        Ui.Scaffold sc = Ui.scaffold(a, "快门遥控", new Runnable() {
            @Override public void run() { closePage(); }
        });
        sc.bar.addIcon(M3Icon.CAMERA, new View.OnClickListener() {
            @Override public void onClick(View v) { WifiPage.open(a); }
        });

        // ---- 连接状态 ----
        LinearLayout card = Ui.card(a);
        LinearLayout r1 = Ui.hbox(a);
        camDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        r1.addView(camDot, Ui.lpMargin(a, Ui.dp(a, 8), Ui.dp(a, 8), 0, 0, Ui.S3, 0));
        r1.addView(Ui.text(a, "相机 Wi-Fi", 14, M3.ON_SURFACE, false), new LinearLayout.LayoutParams(0, -2, 1f));
        camValue = Ui.oneLine(Ui.text(a, "未连接", 13, M3.ON_SURFACE_VARIANT, false));
        camValue.setGravity(Gravity.END);
        r1.addView(camValue, new LinearLayout.LayoutParams(-2, -2));
        card.addView(r1, new LinearLayout.LayoutParams(-1, Ui.dp(a, 46)));

        card.addView(Ui.hairline(a));

        LinearLayout r2 = Ui.hbox(a);
        bleDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        r2.addView(bleDot, Ui.lpMargin(a, Ui.dp(a, 8), Ui.dp(a, 8), 0, 0, Ui.S3, 0));
        r2.addView(Ui.text(a, "蓝牙遥控", 14, M3.ON_SURFACE, false), new LinearLayout.LayoutParams(0, -2, 1f));
        bleValue = Ui.oneLine(Ui.text(a, "未连接", 13, M3.ON_SURFACE_VARIANT, false));
        bleValue.setGravity(Gravity.END);
        r2.addView(bleValue, new LinearLayout.LayoutParams(-2, -2));
        card.addView(r2, new LinearLayout.LayoutParams(-1, Ui.dp(a, 46)));
        sc.add(card, Ui.S4);

        // 上弹性空白：把快门盘顶到可视区中间（ScrollView 已 fillViewport，权重只在内容不足时生效）
        sc.body.addView(new View(a), new LinearLayout.LayoutParams(-1, 0, 1f));

        // ---- 快门盘 ----
        LinearLayout box = Ui.vbox(a);
        box.setGravity(Gravity.CENTER);
        int size = Ui.dp(a, Ui.wide(a) ? 216 : 176);
        box.addView(new Disc(a), new LinearLayout.LayoutParams(size, size));
        state = Ui.text(a, stateText, 13, M3.ON_SURFACE_VARIANT, false);
        state.setGravity(Gravity.CENTER);
        box.addView(state, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
        sc.add(box, Ui.S5);

        // 下弹性空白
        sc.body.addView(new View(a), new LinearLayout.LayoutParams(-1, 0, 1f));

        // ---- 动作 ----
        TextView flo = Ui.button(a, "悬浮快门球", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) {
                FloatingShot.toggle(a);
                ((TextView) v).setText(FloatingShot.isShown() ? "悬浮快门球：开" : "悬浮快门球");
            }
        });
        TextView live = Ui.button(a, "实时取景", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) {
                LumixCam c = WifiPage.currentCam();
                if (c == null) { UiDialog.snack(a, "先连接相机"); return; }
                LivePage.open(a, c);
            }
        });
        sc.add(Ui.buttonRow(a, flo, live), Ui.S5);
        sc.add(Ui.caption(a, "悬浮快门球需要「显示在其他应用上层」权限；拍摄走与灯光页相同的遥控链路。"), Ui.S3);

        root.addView(sc.root, new FrameLayout.LayoutParams(-1, -1));
    }

    private void refresh() {
        if (closed || camValue == null) return;
        LumixCam cam = null;
        try { cam = WifiPage.currentCam(); } catch (Throwable ignored) { }
        if (cam != null && cam.lab) {
            String model = cam.model == null ? "" : cam.model.trim();
            if (model.isEmpty()) model = "已连接";
            camDot.setTone(Ui.TONE_OK);
            camValue.setText(model + " · 遥控就绪");
        } else {
            camDot.setTone(Ui.TONE_NEUTRAL);
            camValue.setText("未连接");
        }
        try {
            CamBle ble = CamBle.get();
            if (ble != null && ble.ready()) {
                String n = ble.deviceName();
                bleDot.setTone(Ui.TONE_OK);
                bleValue.setText((n == null || n.isEmpty() ? "已连接" : n) + " · 就绪");
            } else {
                bleDot.setTone(Ui.TONE_NEUTRAL);
                bleValue.setText("未连接");
            }
        } catch (Throwable t) {
            bleDot.setTone(Ui.TONE_NEUTRAL);
            bleValue.setText("未连接");
        }
    }

    private void setState(final String s) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (closed) return;
                stateText = s;
                if (state == null) return;
                state.setText(s);
            }
        });
    }

    /** 触发一次快门：优先蓝牙（不动相机模式），蓝牙没就绪才退回 Wi-Fi 遥控。 */
    private void shoot() {
        long now = android.os.SystemClock.uptimeMillis();
        if (lastFire != 0 && now - lastFire < MIN_GAP_MS) {
            UiDialog.snack(a, "按键太密，稍等一下");
            return;
        }
        lastFire = now;

        final LumixCam http;
        try { http = WifiPage.currentCam(); } catch (Throwable t) { return; }

        // ★ BLE 优先：04 按下 → 05 释放，不碰相机模式、不接管 operatepriority。
        //   Wi-Fi 那条路必须先接管相机，机身会屏显「正在受到远程控制」，而且相机在回放态时
        //   recmode 切不回去，之后图库 / 取景全部退化成 err_critical（S9 实测）。
        final CamBle bleFirst;
        try { bleFirst = CamBle.get(); } catch (Throwable t) { return; }
        if (bleFirst != null && bleFirst.ready()) {
            if (WifiPage.isTransferring()) {
                setState("传输中 · 已挡下这次快门");
                UiDialog.snack(a, "正在收照片，先取消下载再拍");
                return;
            }
            boolean needSession = (http != null && http.lab) || bleFirst.labModel();
            Diag.log("shutter", "蓝牙快门 needSession=" + needSession + "（不动相机模式）");
            try { bleFirst.shoot(needSession); } catch (Throwable t) { Diag.log("shutter", "蓝牙快门异常：" + t); }
            setState("蓝牙快门已发出");
            return;
        }

        if (http != null && http.lab) {
            if (WifiPage.isTransferring()) {
                setState("传输中 · 已挡下这次快门");
                UiDialog.snack(a, "正在收照片，先取消下载再拍");
                return;
            }
            setState("Wi-Fi 遥控快门…");
            try {
                pool.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            boolean ok = http.shutterNow();
                            Diag.log("shutter", "WiFi 快门返回 " + ok);
                            setState(ok ? "快门已发出" : "快门未成功");
                        } catch (Throwable t) {
                            Diag.log("shutter", "WiFi 快门异常：" + t);
                            setState("快门异常");
                        }
                    }
                });
            } catch (Throwable ignored) { }
            return;
        }

        // 蓝牙没就绪、也没有 Lab 会话：到这里说明相机根本没连上
        setState("相机未连接");
        UiDialog.snack(a, "先在「相机连接」里连上相机");
    }

    /** 大快门盘：近白实心 + 细描边 + 中心安全灯红点（品牌时刻）。 */
    private final class Disc extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);

        Disc(android.content.Context c) {
            super(c);
            ring.setStyle(Paint.Style.STROKE);
            fill.setStyle(Paint.Style.FILL);
            setClickable(true);
            setFocusable(true);
            setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { shoot(); }
            });
            M3Motion.pressFeedback(this);
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth();
            float h = getHeight();
            float cx = w / 2f;
            float cy = h / 2f;
            float r = Math.min(w, h) / 2f;
            if (r <= 0) return;
            float sw = Math.max(2f, r * 0.06f);
            ring.setColor(M3.OUTLINE);
            ring.setStrokeWidth(sw);
            cv.drawCircle(cx, cy, r - sw / 2f, ring);
            float ir = r - sw * 2.2f;
            fill.setColor(M3.PRIMARY);
            cv.drawCircle(cx, cy, ir, fill);
            fill.setColor(M3.SAFELIGHT);
            cv.drawCircle(cx, cy, ir * 0.15f, fill);
        }
    }
}
