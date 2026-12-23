package com.fish.lumixhdr;

import android.content.Context;
import android.os.Build;
import android.os.Debug;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 结构化运行日志（JSONL）。
 *
 * 注入版专用改动：日志固定落到宿主 Lab 的外部私有目录 ——
 *   /sdcard/Android/data/com.panasonic.jp.lumixlab/files/run-log.jsonl
 * 注入的代码跑在 Lab 进程里（uid 相同），所以写 Lab 自己的外部目录不需要任何权限，
 * adb pull 也方便。若该目录建不出来，退回 ctx.getExternalFilesDir(null)（正常就是同一个）。
 *
 * 一行 = 一次合成，字段固定，可以直接拉到 PC 上 diff 两轮参数。
 * 包含：组文件列表 / 张数 / 输出路径+字节数 / Uri+_ID / 各阶段耗时 / 峰值内存。
 */
public final class RunLog {

    /** 注入版版本号：v0.9 = 人像美化独立页（四组滑杆/肤色预设/模拟闪光/自定义预设）+ YuNet 检测 + 自动美化 */
    public static final String APP_VERSION = "0.5.66";
    public static final int APP_VERSION_CODE = 66;
    public static final String APP_TAG = "LumixHDR";
    public static final String FILE_NAME = "run-log.jsonl";
    /** 宿主（被注入的）应用包名 */
    public static final String LAB_PKG = "com.panasonic.jp.lumixlab";

    private static final Object FILE_LOCK = new Object();
    private static final SimpleDateFormat ISO =
            new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US);
    private static final SimpleDateFormat ID_FMT =
            new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);

    private final Context ctx;
    private final JSONObject rec = new JSONObject();
    private final JSONObject stages = new JSONObject();
    private final long startedAt = System.currentTimeMillis();
    private long lastMark = startedAt;

    private volatile boolean sampling = true;
    private volatile long peakJavaUsed = 0L;
    private volatile int peakPssKb = 0;

    private RunLog(Context c) {
        this.ctx = c.getApplicationContext();
    }

    // ---------------------------------------------------------------
    // 对外
    // ---------------------------------------------------------------

    /** 开一条记录（一条 = 一次合成 / 一次演练） */
    public static RunLog start(Context c, String event) {
        RunLog r = new RunLog(c);
        p(r.rec, "event", event);
        p(r.rec, "ts", now());
        p(r.rec, "run_id", ID_FMT.format(new Date()));
        p(r.rec, "app", APP_TAG);
        p(r.rec, "version", APP_VERSION);
        p(r.rec, "version_code", APP_VERSION_CODE);
        p(r.rec, "host_pkg", LAB_PKG);
        p(r.rec, "device", Build.MANUFACTURER + " " + Build.MODEL);
        p(r.rec, "sdk", Build.VERSION.SDK_INT);
        p(r.rec, "log_path", pathFor(c));
        r.startSampler();
        return r;
    }

    public void put(String k, Object v) {
        p(rec, k, v);
    }

    /** 记一段耗时（距上一次 mark 的毫秒数），返回该段毫秒数 */
    public long mark(String name) {
        long n = System.currentTimeMillis();
        long d = n - lastMark;
        lastMark = n;
        p(stages, name, d);
        return d;
    }

    public long sinceStart() {
        return System.currentTimeMillis() - startedAt;
    }

    /** 结束并落盘一行。result: ok / error / skip */
    public void finish(String result, String error) {
        sampling = false;
        p(rec, "stages_ms", stages);
        JSONObject m = new JSONObject();
        Runtime rt = Runtime.getRuntime();
        p(m, "java_used_peak", peakJavaUsed);
        p(m, "java_used_end", rt.totalMemory() - rt.freeMemory());
        p(m, "java_max", rt.maxMemory());
        p(m, "pss_peak_kb", peakPssKb);
        p(rec, "memory", m);
        p(rec, "result", result);
        if (error != null) p(rec, "error", error);
        p(rec, "elapsed_ms", sinceStart());
        p(rec, "ts_end", now());
        appendLine(ctx, rec);
    }

    /** 写一行不挂在具体合成上的事件（扫描、删除演练） */
    public static void appendEvent(Context c, String event, JSONObject fields) {
        JSONObject o = new JSONObject();
        p(o, "event", event);
        p(o, "ts", now());
        p(o, "run_id", ID_FMT.format(new Date()));
        p(o, "app", APP_TAG);
        p(o, "version", APP_VERSION);
        p(o, "host_pkg", LAB_PKG);
        p(o, "device", Build.MANUFACTURER + " " + Build.MODEL);
        p(o, "sdk", Build.VERSION.SDK_INT);
        if (fields != null) {
            java.util.Iterator<String> it = fields.keys();
            while (it.hasNext()) {
                String k = it.next();
                p(o, k, fields.opt(k));
            }
        }
        appendLine(c, o);
    }

    /**
     * 日志文件位置：优先写死宿主包名对应的外部私有目录（需求指定的路径），
     * 写不了再退回 Context.getExternalFilesDir()。
     */
    public static File fileFor(Context c) {
        try {
            File base = new File(android.os.Environment.getExternalStorageDirectory(),
                    "Android/data/" + LAB_PKG + "/files");
            if (base.isDirectory() || base.mkdirs()) {
                return new File(base, FILE_NAME);
            }
        } catch (Throwable ignored) {
        }
        try {
            File dir = c.getExternalFilesDir(null);
            if (dir != null) {
                if (!dir.exists()) dir.mkdirs();
                return new File(dir, FILE_NAME);
            }
        } catch (Throwable ignored) {
        }
        return new File(c.getFilesDir(), FILE_NAME);
    }

    public static String pathFor(Context c) {
        return fileFor(c).getAbsolutePath();
    }

    // ---------------------------------------------------------------
    // 内部
    // ---------------------------------------------------------------

    private static void appendLine(Context c, JSONObject o) {
        synchronized (FILE_LOCK) {
            OutputStreamWriter w = null;
            try {
                File f = fileFor(c);
                FileOutputStream fos = new FileOutputStream(f, true);
                w = new OutputStreamWriter(fos, "UTF-8");
                w.write(o.toString());
                w.write("\n");
                w.flush();
            } catch (Throwable ignored) {
                // 日志写不进去不能影响合成
            } finally {
                if (w != null) try { w.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /**
     * 峰值内存采样线程。
     * Debug.getMemoryInfo 给整机 PSS（位图内存在 native 堆，只看 Java heap 会漏），
     * Runtime 给 Java 堆使用量，两个都记。
     */
    private void startSampler() {
        final Debug.MemoryInfo mi = new Debug.MemoryInfo();
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (sampling) {
                    sampleNow(mi);
                    try { Thread.sleep(120); } catch (InterruptedException e) { return; }
                }
                sampleNow(mi);
            }
        });
        t.setDaemon(true);
        t.setName("runlog-mem");
        t.start();
    }

    private void sampleNow(Debug.MemoryInfo mi) {
        try {
            Runtime rt = Runtime.getRuntime();
            long used = rt.totalMemory() - rt.freeMemory();
            if (used > peakJavaUsed) peakJavaUsed = used;
            Debug.getMemoryInfo(mi);
            int pss = mi.getTotalPss();
            if (pss > peakPssKb) peakPssKb = pss;
        } catch (Throwable ignored) {
        }
    }

    static void p(JSONObject o, String k, Object v) {
        try { o.put(k, v); } catch (Throwable ignored) { }
    }

    private static String now() {
        ISO.setTimeZone(TimeZone.getDefault());
        return ISO.format(new Date());
    }
}

