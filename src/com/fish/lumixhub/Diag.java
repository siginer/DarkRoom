package com.fish.lumixhub;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Environment;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 持久化诊断日志：所有相机连接 / 取景 / 自动传输的日志同时写到
 *   /sdcard/Pictures/LumixHub/diag.log
 * 方便用户把日志发给开发者，或 adb pull 出来定位问题。
 * 超过 2MB 自动滚成 diag.log.old。
 *
 * <p>★ 0.5.26 起改为<b>异步批量刷盘</b>。原来的实现每写一行就是一次
 * {@code new FileWriter} + write + close，而且整段包在同一个 {@code synchronized} 里 ——
 * 后台的相机轮询线程和 UI 线程会互相排队等对方的磁盘操作。
 * 用户感知就是「软件莫名其妙卡一下、划不动」，隔几秒来一次。
 * 现在：调用方只往队列里丢一行（几乎零成本），后台线程每 ~120ms 合并成一次写入。</p>
 *
 * <p>代价是崩溃前最后 ~120ms 的日志可能还在队列里；每行同时会走 {@code Log.i}，
 * 真需要时还能从 logcat 里捞回来。</p>
 */
public final class Diag {

    private static final int MAX_QUEUE = 4000;
    private static final long FLUSH_DELAY_MS = 120L;

    private static volatile String path;
    private static volatile boolean started;
    /** 诊断日志总开关：默认关闭（设置页可开）；关闭时完全不写文件、不占队列、不刷 logcat。 */
    private static volatile boolean enabled;

    private static final LinkedBlockingQueue<String> QUEUE = new LinkedBlockingQueue<String>(MAX_QUEUE);
    private static volatile Thread flusher;
    private static final Object LOCK = new Object();

    private Diag() { }

    public static synchronized void init(Context c) {
        if (started || c == null) return;
        started = true;
        boolean on = false;
        try { on = AppSettings.diagLog(); } catch (Throwable ignored) { }
        enabled = on;
        if (!enabled) return;      // 默认关闭：不建目录/文件，不写任何日志
        setupPath(c);
        log("app", "===== 启动 " + M3.BRAND + " " + version(c) + " · Android " + android.os.Build.VERSION.RELEASE
                + " · log=" + path + " =====");
    }

    /** 设置页切换诊断日志：立即生效。 */
    public static synchronized void setEnabled(Context c, boolean on) {
        boolean was = enabled;
        enabled = on;
        if (!on) return;
        if (c != null && path == null) setupPath(c);
        if (!was) log("app", "===== 诊断日志已开启 =====");
    }

    public static boolean isEnabled() { return enabled; }

    private static void setupPath(Context c) {
        try {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES), "LumixHub");
            if (!dir.exists()) dir.mkdirs();
            path = new File(dir, "diag.log").getAbsolutePath();
        } catch (Throwable t) {
            try {
                File f = c.getExternalFilesDir(null);
                if (f != null) path = new File(f, "diag.log").getAbsolutePath();
            } catch (Throwable ignored) { }
        }
    }

    private static String version(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionName + "(" + pi.versionCode + ")";
        } catch (Throwable t) { return "?"; }
    }

    public static String path() { return path == null ? "" : path; }

    public static void log(String tag, String msg) {
        if (msg == null || !enabled) return;   // 诊断日志默认关闭
        android.util.Log.i("darkroom", tag + ": " + msg);
        if (path == null) return;
        String line;
        try {
            String ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
            line = ts + " [" + tag + "] " + msg + "\n";
        } catch (Throwable t) {
            return;
        }
        // 队列满（极端疯狂刷日志）就丢掉最旧的，绝不阻塞调用线程 —— 它可能是 UI 线程。
        if (!QUEUE.offer(line)) {
            QUEUE.poll();
            QUEUE.offer(line);
        }
        ensureFlusher();
    }

    /** 马上把队列里剩下的写盘（退出前用；正常情况下不用调）。 */
    public static void flush() {
        final Thread f = flusher;
        if (f == null) return;
        try { f.interrupt(); } catch (Throwable ignored) { }
    }

    private static void ensureFlusher() {
        if (flusher != null) return;
        synchronized (LOCK) {
            if (flusher != null) return;
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    final ArrayList<String> batch = new ArrayList<String>(256);
                    while (true) {
                        try {
                            String first = QUEUE.poll(FLUSH_DELAY_MS, TimeUnit.MILLISECONDS);
                            if (first == null) continue;
                            batch.clear();
                            batch.add(first);
                            QUEUE.drainTo(batch, 1023);
                            write(batch);
                        } catch (InterruptedException ie) {
                            // flush() 请求：把剩下的写完再退出
                            batch.clear();
                            QUEUE.drainTo(batch, 1024);
                            if (!batch.isEmpty()) write(batch);
                            return;
                        } catch (Throwable ignored) {
                            batch.clear();
                        }
                    }
                }
            }, "lumix-diag");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            t.start();
            flusher = t;
        }
    }

    private static void write(List<String> batch) {
        if (batch.isEmpty()) return;
        final String p = path;
        if (p == null) return;
        FileWriter w = null;
        try {
            File f = new File(p);
            if (f.exists() && f.length() > 2L * 1024 * 1024) {
                File old = new File(p + ".old");
                if (old.exists()) old.delete();
                f.renameTo(old);
            }
            StringBuilder sb = new StringBuilder(batch.size() * 96);
            for (int i = 0; i < batch.size(); i++) sb.append(batch.get(i));
            w = new FileWriter(p, true);
            w.write(sb.toString());
        } catch (Throwable ignored) {
        } finally {
            try { if (w != null) w.close(); } catch (Throwable ignored) { }
        }
    }
}
