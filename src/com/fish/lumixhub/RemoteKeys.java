package com.fish.lumixhub;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.KeyEvent;

/**
 * 后台 / 锁屏遥控（0.5.62）。
 *
 * <p>前台时按键由 {@code MainActivity.onKeyDown} 接；退到后台或锁屏之后 Activity 不再有焦点，
 * 蓝牙遥控器与音量键的按键事件就再也到不了应用。这里补两条通道：</p>
 *
 * <ol>
 *   <li><b>媒体键</b>：注册一个活跃的 {@link MediaSession}。系统会把蓝牙遥控器 / 耳机线控的
 *       媒体键（播放暂停、上一首、下一首…）派发给当前活跃的媒体会话，锁屏下同样有效。</li>
 *   <li><b>音量键</b>：后台时应用收不到按键事件本身，只能看到音量值变了。这里在
 *       「有会话 + 开关打开 + 不在前台」时轮询媒体 / 铃声音量，数值一变就视为一次按下。
 *       <br>★ 代价：后台期间手动调音量也会触发一次快门；音量已经顶到头或压到底时
 *       按了数值不变，识别不到。</li>
 * </ol>
 *
 * <p>只在真的连着相机或闪光灯时才接管，没连上就完全不碰用户的按键。</p>
 */
public final class RemoteKeys {

    private static final String TAG = "remote";
    /** 后台轮询音量的间隔：够快才跟得上连按，又不至于把 CPU 跑满。 */
    private static final long POLL_MS = 150;
    /** 没东西可监听时的空转间隔。 */
    private static final long IDLE_MS = 1000;
    private static final long FIRE_GAP_MS = 800;

    private static volatile Context app;
    private static volatile boolean started;
    private static Thread th;
    /** ★ MediaSession 必须在有 Looper 的线程上创建：统一放到主线程，否则后台线程里 new 会抛
     *  "Can't create handler inside thread ... that has not called Looper.prepare()"（真机 20-16 实测）。 */
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static MediaSession session;
    private static PowerManager.WakeLock wl;
    private static volatile boolean armed;
    private static int lastMusic = -1, lastRing = -1;
    private static long lastFireAt;

    private RemoteKeys() { }

    /** 进程起来时调一次即可：要不要接管它自己判断，掉线自动收摊。 */
    public static void start(Context c) {
        if (c == null || started) return;
        app = c.getApplicationContext();
        started = true;
        th = new Thread(new Runnable() {
            @Override public void run() { loop(); }
        }, "darkroom-remote");
        th.setDaemon(true);
        th.start();
        Diag.log(TAG, "后台遥控监听启动");
    }

    /** 当前是否正在接管后台按键（给界面显示用）。 */
    public static boolean armed() { return armed; }

    private static void loop() {
        while (started) {
            try {
                boolean want = want();
                if (want != armed) {
                    boolean was = armed;
                    armed = want;
                    if (want) arm();
                    else {
                        disarm();
                        if (was) Diag.log(TAG, "交还后台按键");
                    }
                }
                if (want && !inForeground()) {
                    holdCpu();
                    sampleVolume();
                    sleep(POLL_MS);
                } else {
                    lastMusic = lastRing = -1;
                    sleep(IDLE_MS);
                }
            } catch (Throwable t) {
                Diag.log(TAG, "监听异常 " + t);
                sleep(IDLE_MS);
            }
        }
        disarm();
    }

    /** 该不该接管：两个开关都开着，并且相机或闪光灯真的连着。 */
    private static boolean want() {
        try {
            if (!AppSettings.remoteInBackground() || !AppSettings.volumeShot()) return false;
            return RemoteShot.ready();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 息屏 / 锁屏，或进程不在前台（有前台服务时 importance 会退到 FOREGROUND_SERVICE）。 */
    private static boolean inForeground() {
        Context c = app;
        if (c == null) return true;
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) return false;
            ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo();
            ActivityManager.getMyMemoryState(info);
            return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
        } catch (Throwable t) {
            return true;
        }
    }

    private static void sampleVolume() {
        Context c = app;
        if (c == null) return;
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        int music = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        int ring = am.getStreamVolume(AudioManager.STREAM_RING);
        if (lastMusic < 0 || lastRing < 0) {
            lastMusic = music;
            lastRing = ring;
            return;   // 第一帧只记基线，不触发
        }
        if (music == lastMusic && ring == lastRing) return;
        Diag.log(TAG, "音量变化（media " + lastMusic + "→" + music
                + " / ring " + lastRing + "→" + ring + "）→ 视为一次按下");
        lastMusic = music;
        lastRing = ring;
        long now = SystemClock.uptimeMillis();
        if (now - lastFireAt < FIRE_GAP_MS) return;
        lastFireAt = now;
        RemoteShot.fire(c);
    }

    @SuppressWarnings("deprecation")
    private static void arm() {
        final Context c = app;
        if (c == null) return;
        MAIN.post(new Runnable() {
            @Override public void run() {
                try {
                    if (session == null) {
                        session = new MediaSession(c, "DarkRoomRemote");
                        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
                        session.setCallback(new MediaSession.Callback() {
                            @Override public boolean onMediaButtonEvent(Intent intent) {
                                KeyEvent e = intent == null
                                        ? null : intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                                return onMediaKey(e);
                            }
                        });
                    }
                    session.setPlaybackState(new PlaybackState.Builder()
                            .setActions(PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_PLAY
                                    | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                                    | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_STOP)
                            .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                            .build());
                    session.setMetadata(new MediaMetadata.Builder()
                            .putString(MediaMetadata.METADATA_KEY_TITLE, "遥控快门")
                            .putString(MediaMetadata.METADATA_KEY_ARTIST, M3.BRAND)
                            .build());
                    session.setActive(true);
                } catch (Throwable t) {
                    Diag.log(TAG, "媒体会话注册失败 " + t);
                }
            }
        });
        try {
            CameraKeepService.start(c, "遥控快门已就绪 · 后台与锁屏可用");
        } catch (Throwable ignored) { }
        lastMusic = lastRing = -1;
        Diag.log(TAG, "接管后台遥控（媒体键 + 音量变化）");
    }

    private static void disarm() {
        MAIN.post(new Runnable() {
            @Override public void run() {
                try { if (session != null) session.setActive(false); } catch (Throwable ignored) { }
            }
        });
        releaseCpu();
        lastMusic = lastRing = -1;
    }

    /** 媒体键：只认按下那一帧，抬起与长按重复一律吃掉但不重复触发。 */
    private static boolean onMediaKey(KeyEvent e) {
        if (e == null) return false;
        if (e.getAction() != KeyEvent.ACTION_DOWN) return true;
        if (e.getRepeatCount() > 0) return true;
        if (!RemoteShot.isRemoteKey(e.getKeyCode())) return false;
        Context c = app;
        if (c == null) return false;
        long now = SystemClock.uptimeMillis();
        if (now - lastFireAt < FIRE_GAP_MS) return true;
        lastFireAt = now;
        Diag.log(TAG, "媒体键 " + e.getKeyCode() + " → 触发");
        RemoteShot.fire(c);
        return true;
    }

    private static void holdCpu() {
        try {
            Context c = app;
            if (c == null) return;
            if (wl == null) {
                PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DarkRoom:remote-keys");
                wl.setReferenceCounted(false);
            }
            if (!wl.isHeld()) wl.acquire(5000);
        } catch (Throwable ignored) { }
    }

    private static void releaseCpu() {
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Throwable ignored) { }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
