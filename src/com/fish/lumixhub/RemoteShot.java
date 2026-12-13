package com.fish.lumixhub;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.KeyEvent;

import com.fish.lumixhub.lamp.Lamp;
import com.fish.lumixhub.wifi.CamBle;
import com.fish.lumixhub.wifi.LumixCam;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 与界面无关的「闪光 + 快门」触发器（0.5.62）。
 *
 * <p>原来只有灯光页开着时，{@code MainActivity.onKeyDown} 才会把音量键 / 回车 / 媒体键
 * 转成一次拍摄；页面一关 {@code triggerShotStatic()} 直接空转，别的界面和后台自然全都按不动。
 * 这里补一条不依赖页面的通道。</p>
 *
 * <p>★ 灯光页开着时一律还走 {@link LampPage#triggerShotStatic()} —— 那条路径带 TTL 自动测光、
 * 预设与页面反馈，不另起一套。</p>
 *
 * <p>快门顺序与灯光页保持一致：BLE 优先（不碰相机模式、不接管 operatepriority），
 * 其次才是 Wi-Fi Lab 会话；传输中一律挡下。</p>
 */
public final class RemoteShot {

    private static final String TAG = "remote";
    /** 两次触发之间的最小间隔，和灯光页的 MIN_GAP_MS 对齐。 */
    private static final long MIN_GAP_MS = 800;

    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();

    private static volatile Context app;
    private static volatile long lastFire;
    private static PowerManager.WakeLock wl;

    private RemoteShot() { }

    /** 遥控器 / 音量键 / 媒体键这一类按键。 */
    public static boolean isRemoteKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_MEDIA_STOP:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_RECORD:
                return true;
            default:
                return false;
        }
    }

    /**
     * 相机或闪光灯至少有一个真的连着。
     *
     * <p>没有就什么都不做：按键该给系统给系统（用户只是在调音量），不要平白吃掉。</p>
     */
    public static boolean ready() {
        try {
            Lamp l = Lamp.get();
            if (l != null && l.ready()) return true;
        } catch (Throwable ignored) { }
        try {
            CamBle b = CamBle.get();
            if (b != null && b.ready()) return true;
        } catch (Throwable ignored) { }
        try {
            LumixCam cam = WifiPage.currentCam();
            if (cam != null && cam.lab) return true;
        } catch (Throwable ignored) { }
        return false;
    }

    /** 触发一次「闪光 + 快门」。返回这次到底有没有真的动手。 */
    public static boolean fire(Context c) {
        if (c != null) app = c.getApplicationContext();
        if (LampPage.isOpen()) {
            LampPage.triggerShotStatic();
            return true;
        }
        long now = SystemClock.uptimeMillis();
        if (lastFire != 0 && now - lastFire < MIN_GAP_MS) {
            Diag.log(TAG, "按键太密，等 " + (MIN_GAP_MS - (now - lastFire)) + "ms");
            return false;
        }
        if (!ready()) {
            Diag.log(TAG, "相机和闪光灯都没连上，忽略这次遥控");
            return false;
        }
        if (WifiPage.isTransferring()) {
            Diag.log(TAG, "正在收照片，挡下这次快门");
            return false;
        }
        lastFire = now;
        holdCpu(4000);

        final Lamp l = Lamp.get();
        final boolean lampOk = l != null && l.ready();
        final int lead = lampOk ? l.lead() : 0;
        final int pulse = lampOk ? Math.max(100, l.pulse()) : 0;
        final int bright = lampOk ? l.bright() : 0;
        Diag.log(TAG, "遥控触发 · 灯=" + (lampOk ? "闪光 " + pulse + "ms " + bright + "%" : "未连")
                + " · 节点=" + lead + "ms");

        // 旧版「持续补光」模式：按快门只拍照不闪光，保留这个行为
        final boolean photoOnly = lampOk && l.fillMode() == 2;

        Runnable flashTask = new Runnable() {
            @Override public void run() {
                Lamp x = Lamp.get();
                if (x == null || !x.ready()) return;
                x.flash(pulse, bright);
            }
        };
        Runnable shotTask = new Runnable() {
            @Override public void run() { shoot(); }
        };

        if (lead >= 0) {
            if (lampOk && !photoOnly) UI.postDelayed(flashTask, 0);
            UI.postDelayed(shotTask, lead);
        } else {
            UI.postDelayed(shotTask, 0);
            if (lampOk && !photoOnly) UI.postDelayed(flashTask, -lead);
        }

        // 常亮辅助：拍完把低亮常亮接回来（和灯光页一致）
        if (lampOk && l.fillMode() == 1) {
            UI.postDelayed(new Runnable() {
                @Override public void run() {
                    Lamp x = Lamp.get();
                    if (x != null && x.ready()) x.fillOn(20);
                }
            }, Math.max(0, lead) + pulse + 260L);
        }
        return true;
    }

    /** 快门：BLE 优先，其次 Wi-Fi Lab 会话；顺序与灯光页 shootCamera() 一致。 */
    private static void shoot() {
        final LumixCam http = WifiPage.currentCam();
        final CamBle bleFirst = CamBle.get();
        if (bleFirst != null && bleFirst.ready()) {
            boolean needSession = (http != null && http.lab) || bleFirst.labModel();
            Diag.log(TAG, "快门 → BLE（needSession=" + needSession + "，不动相机模式）");
            bleFirst.shoot(needSession);
            return;
        }
        if (http != null && http.lab) {
            Diag.log(TAG, "快门 → Wi-Fi 遥控（接管→capture→交还）");
            POOL.execute(new Runnable() {
                @Override public void run() {
                    try {
                        boolean ok = http.shutterNow();
                        Diag.log(TAG, "WiFi 快门返回 " + ok);
                    } catch (Throwable t) {
                        Diag.log(TAG, "WiFi 快门异常：" + t);
                    }
                }
            });
            return;
        }
        Diag.log(TAG, "快门失败：相机既没有 Wi-Fi 会话，蓝牙也没就绪");
    }

    /** 触发到闪光结束这一小段别让 CPU 睡（后台 / 锁屏下尤其要紧）。 */
    private static void holdCpu(long ms) {
        try {
            Context c = app;
            if (c == null) return;
            if (wl == null) {
                PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DarkRoom:remote-shot");
                wl.setReferenceCounted(false);
            }
            if (!wl.isHeld()) wl.acquire(ms);
        } catch (Throwable ignored) { }
    }
}
