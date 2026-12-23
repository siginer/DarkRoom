package com.fish.lumixhdr;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.util.Log;

import com.fish.BeautyEngine;
import com.fish.BeautyPage;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 人像美化「自动跑」（v13：改成读「当前预设 / 用户当前值」）。
 *
 * 触发：HdrBoot 的现有 FileObserver / 扫描循环每轮调一次 tick()。
 * 语义（用户 3 条需求里的第 3 条）：
 *   · 开关「自动美化新照片」默认开；关掉 → 完全不动作。
 *   · 新照片落地（mtime > 水位）→ 先判**有没有人脸**：
 *       无脸 → 跳过，run-log 记 event=beauty_auto_skip reason=no_face（带 cost_ms）；
 *       有脸 → 只处理主角脸（FaceFind 已按「面积最大 + 更靠画面中心」选主脸，路人忽略），
 *              用**当前参数**（用户在美化页选中的预设 / 手动调过的当前滑杆值，皮肤+塑形全套）
 *              另存「原名-美化.jpg」，不覆盖原图，run-log 记 event=beauty_auto + cost_ms。
 *   · 串行：单线程 + busy 标志，一次只处理一张；每轮最多 3 张，其余下一轮继续。
 *   · 避让 HDR 合成：HdrBoot.uiIsMerging() 为真时不动手（已知并发会保存失败），
 *     HdrBoot.checkOnce() 反过来也看 isBusy()，两边互斥。
 * 去重：SharedPreferences 记 watermark（已处理的最大 mtime）+ done 键。
 */
public final class BeautyAuto {

    /** 与「人像美化」页共用同一份 SharedPreferences（页写当前参数、这边读） */
    public static final String PREF = "beauty_auto";
    public static final String KEY_AUTO = "auto_on";
    public static final String KEY_VALS = "cur_vals";
    public static final String KEY_FLASH = "cur_flash";
    public static final String KEY_TONE = "cur_tone";
    public static final String KEY_MAKEUP = "cur_makeup";
    public static final String KEY_PRESET = "cur_preset";
    /** 自动美颜的男女程度：[男, 女]，-1 跟随当前（100%）、0 关、1..100 按比例 */
    public static final String KEY_GENDER_PCT = "auto_gender_pct";
    private static final String KEY_WATERMARK = "mtime";
    private static final String KEY_DONE = "done";
    /** v50：美化成功后删除手机里的原片（相机机身里还有） */
    public static final String KEY_DELETE_ORIG = "delete_orig";
    /** v64：页面里的「自动保存」—— 不用点完成，加载完就直接输出 -美化.jpg */
    public static final String KEY_AUTOSAVE = "page_autosave";
    /** v50：待处理队列（JSON: path|len|mtime），持久化以便重启后继续 */
    private static final String KEY_QUEUE = "queue";
    /** v50：静默删除失败的原片（App 只有读权限，需用户在一次系统弹框里确认） */
    private static final String KEY_PENDING_DEL = "pending_del";

    // ---------------- 队列 / 进度（给 UI 和通知用） ----------------
    private static final java.util.LinkedHashMap<String, File> PENDING =
            new java.util.LinkedHashMap<String, File>();
    private static volatile int qTotal = 0, qDone = 0;
    private static volatile String qCur = "";
    private static volatile boolean workerRunning = false;

    /** 每轮最多处理张数（避免一次占住线程太久） */
    private static final int MAX_PER_TICK = 3;

    private static final Object LOCK = new Object();
    private static volatile boolean busy;
    private static long lastTick;
    /** 正在对某一张图做美颜写盘（不是 worker 线程在跑就算） */
    private static volatile boolean inProcess;
    /** HDR 合成批次持有：持有时队列不得开始处理下一张 */
    private static volatile boolean mergeHold;

    private BeautyAuto() { }

    /** 自动美化是否正在处理（HdrBoot 用它让路，避免与合成并发） */
    public static boolean isBusy() {
        // v66：改成看真实的队列状态。之前从 v50 改成 worker 线程后 busy 就再没被置位，
        // HDR 以为"一直空闲"，于是两边同时干重活（记忆体/CPU 抢），还会同时往同一目录写文件。
        return busy || workerRunning || !PENDING.isEmpty();
    }

    /** 真正在 process() 里写盘的那一张；仅 worker 在扫描/排队不算 */
    public static boolean isProcessing() {
        return inProcess;
    }

    /**
     * HDR 合成开始前拿独占许可。
     * 返回 false 表示美颜正在处理某张图（或已经有别的 HDR 批次持有），调用方稍后重试。
     * 拿到后，drain() 即使被 enqueue 唤醒也不会再开始下一张，直到 releaseMergeHold()。
     */
    public static boolean acquireMergeHold() {
        synchronized (LOCK) {
            if (inProcess || mergeHold) return false;
            mergeHold = true;
            return true;
        }
    }

    public static void releaseMergeHold() {
        synchronized (LOCK) { mergeHold = false; }
    }

    /** 自动美颜男女程度：[男, 女]；默认 [-1,-1] 跟随当前（不改旧用户的行为） */
    public static int[] getGenderPct(Context ctx) {
        int[] out = {-1, -1};
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            copy(sp.getString(KEY_GENDER_PCT, null), out);
        } catch (Throwable ignored) { }
        for (int i = 0; i < 2; i++) if (out[i] < -1 || out[i] > 100) out[i] = -1;
        return out;
    }

    public static void setGenderPct(Context ctx, int male, int female) {
        if (ctx == null) return;
        int m = male < -1 ? -1 : Math.min(100, male);
        int f = female < -1 ? -1 : Math.min(100, female);
        try {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().putString(KEY_GENDER_PCT, "[" + m + "," + f + "]").apply();
        } catch (Throwable ignored) { }
    }

    public static boolean getAutoSave(Context ctx) {
        try {
            return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .getBoolean(KEY_AUTOSAVE, false);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setAutoSave(Context ctx, boolean v) {
        try {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_AUTOSAVE, v).apply();
        } catch (Throwable ignored) { }
    }

    public static boolean getDeleteOriginal(Context ctx) {
        try {
            return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .getBoolean(KEY_DELETE_ORIG, false);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setDeleteOriginal(Context ctx, boolean v) {
        try {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_DELETE_ORIG, v).apply();
        } catch (Throwable ignored) { }
    }

    /** 把一张删除失败的原片记进待删清单（等页面打开时用系统弹框统一确认） */
    public static void addPendingDelete(Context ctx, String path) {
        if (ctx == null || path == null || path.isEmpty()) return;
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            JSONArray a = new JSONArray(sp.getString(KEY_PENDING_DEL, "[]"));
            for (int i = 0; i < a.length(); i++) {
                if (path.equals(a.optString(i, ""))) return;
            }
            a.put(path);
            sp.edit().putString(KEY_PENDING_DEL, a.toString()).apply();
            Log.d("LumixBeautyAuto", "记入待删清单：" + path + "（共 " + a.length() + "）");
        } catch (Throwable ignored) { }
    }

    /** 取走待删清单（返回仍存在的文件；清单清空） */
    public static java.util.List<String> takePendingDeletes(Context ctx) {
        java.util.ArrayList<String> out = new java.util.ArrayList<String>();
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            JSONArray a = new JSONArray(sp.getString(KEY_PENDING_DEL, "[]"));
            for (int i = 0; i < a.length(); i++) {
                String p2 = a.optString(i, "");
                if (p2 != null && !p2.isEmpty() && new File(p2).isFile()
                        && !p2.toLowerCase().endsWith("-美化.jpg")) {
                    out.add(p2);
                }
            }
            sp.edit().putString(KEY_PENDING_DEL, "[]").apply();
        } catch (Throwable ignored) { }
        return out;
    }

    /** v0.5.32：HDR 成片也进自动美颜（默认开，可在人像页关掉） */
    public static final String KEY_HDR_BEAUTY = "hdr_beauty";

    public static boolean getHdrBeauty(Context ctx) {
        try {
            return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .getBoolean(KEY_HDR_BEAUTY, false);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setHdrBeauty(Context ctx, boolean v) {
        try {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_HDR_BEAUTY, v).apply();
        } catch (Throwable ignored) { }
    }

    /** 队列进度：0..1；total<=0 表示空闲 */
    public static long watermark(Context c) {
        try {
            return c.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .getLong(KEY_WATERMARK, System.currentTimeMillis());
        } catch (Throwable t) { return System.currentTimeMillis(); }
    }

    public static int qTotal() { return qTotal; }
    public static int qDone() { return qDone; }
    public static String qCurrent() { return qCur; }
    public static boolean isWorking() { return workerRunning || !PENDING.isEmpty(); }

    public static boolean isEnabled(Context ctx) {
        try {
            return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .getBoolean(KEY_AUTO, false);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 自动传输页的「自动美颜」开关也用这一份设置（与美颜页的批量自动美颜同步）。 */
    public static void setEnabled(Context ctx, boolean v) {
        if (ctx == null) return;
        try {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_AUTO, v).apply();
        } catch (Throwable ignored) { }
    }

    /** 读取「当前参数」：美化页写入的当前预设/当前滑杆值；没有就用出厂默认 */
    public static void loadCurrent(Context ctx, int[] vals, int[] flash, int[] tone, int[] presetOut) {
        loadCurrent(ctx, vals, flash, tone, null, presetOut);
    }

    /** 5 组版本：vals=皮肤+塑形 11 项、flash=闪光 5、tone=肤色 6、makeup=化妆 9 */
    public static void loadCurrent(Context ctx, int[] vals, int[] flash, int[] tone,
                                   int[] makeup, int[] presetOut) {
        int[] dv = BeautyEngine.defaultParams();
        for (int i = 0; i < vals.length; i++) vals[i] = i < dv.length ? dv[i] : 0;
        int[] df = BeautyEngine.defaultFlash();
        for (int i = 0; i < flash.length; i++) flash[i] = i < df.length ? df[i] : 0;
        int[] dt = SkinTone.preset(0);
        for (int i = 0; i < tone.length; i++) tone[i] = i < dt.length ? dt[i] : 0;
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            copy(sp.getString(KEY_VALS, null), vals);
            copy(sp.getString(KEY_FLASH, null), flash);
            copy(sp.getString(KEY_TONE, null), tone);
            if (makeup != null) {
                for (int i = 0; i < makeup.length; i++) {
                    makeup[i] = i < Makeup.COUNT ? Makeup.DEFAULTS[i] : 0;
                }
                copy(sp.getString(KEY_MAKEUP, null), makeup);
            }
            if (presetOut != null && presetOut.length > 0) {
                presetOut[0] = sp.getInt(KEY_PRESET, -1);
            }
        } catch (Throwable ignored) { }
    }

    private static void copy(String s, int[] dst) {
        if (s == null || s.length() == 0 || dst == null) return;
        try {
            JSONArray a = new JSONArray(s);
            for (int i = 0; i < dst.length && i < a.length(); i++) dst[i] = a.optInt(i);
        } catch (Throwable ignored) { }
    }

    /** 每轮扫描调用（HdrBoot.checkOnce）：只负责「发现 → 入队 → 起队列线程」 */
    public static void tick(Context ctx) {
        if (ctx == null) return;
        if (!isEnabled(ctx)) return;
        if (HdrBoot.uiIsMerging() || HdrBoot.batchActive() || mergeHold) return;        // 正在 HDR 合成：让路（并发保存会失败）
        long now = System.currentTimeMillis();
        if (now - lastTick < 4000) return;
        lastTick = now;
        startWorker(ctx.getApplicationContext(), true, false);
    }

    /**
     * 「一次导进来一批（比如 10 张）」后调用：立刻扫描 + 整批排队后台处理。
     * 和 tick 的区别：不等 10 秒静默窗口，也不受 4 秒节流限制。
     */
    public static void runBatch(Context ctx) {
        if (ctx == null) return;
        try {
            if (!isEnabled(ctx)) return;
            lastTick = System.currentTimeMillis();
            startWorker(ctx.getApplicationContext(), true, true);
            Log.d("LumixBeautyAuto", "批量美颜触发（导入完成）");
        } catch (Throwable t) {
            Log.d("LumixBeautyAuto", "runBatch 失败：" + t);
        }
    }

    /**
     * 把「刚下载完的一批文件」直接入队，不依赖扫描水位。
     * 解决首次开启自动美颜时，水位刚建好、这一批被当历史照片跳过的问题。
     */
    public static void enqueuePaths(Context ctx, java.util.List<String> paths) {
        if (ctx == null || paths == null || paths.isEmpty()) return;
        try {
            if (!isEnabled(ctx)) return;
            SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            String doneStr = sp.getString(KEY_DONE, "");
            int added = 0;
            synchronized (LOCK) {
                for (String p : paths) {
                    if (p == null || p.isEmpty()) continue;
                    File f = new File(p);
                    if (!f.isFile() || f.length() < 65536) continue;
                    String n = f.getName().toLowerCase();
                    if (!n.endsWith(".jpg") && !n.endsWith(".jpeg")) continue;
                    if (n.contains("-美化") || n.contains("-hdr")) continue;
                    String key = f.getName() + ":" + f.length();
                    if (doneStr.contains("|" + key + "|")) continue;
                    if (PENDING.containsKey(key)) continue;
                    PENDING.put(key, f);
                    added++;
                }
                qTotal = qDone + PENDING.size();
            }
            if (added > 0) {
                persistQueue(ctx);
                lastTick = System.currentTimeMillis();
                startWorker(ctx.getApplicationContext(), false, true);
            }
            Log.d("LumixBeautyAuto", "批量导入直接入队 " + added + " 张");
        } catch (Throwable t) {
            Log.d("LumixBeautyAuto", "enqueuePaths 失败：" + t);
        }
    }

    /**
     * v0.5.32：HDR 合成成片单独入队。
     * 普通扫描会跳过名字里带 -HDR 的文件（防止把合成素材当普通照片），
     * 但 HDR 成片本身就是要接着美颜的那一张，所以这里绕开该过滤。
     */
    public static void enqueueHdrOutput(Context ctx, String path) {
        if (ctx == null || path == null || path.isEmpty()) return;
        try {
            if (!isEnabled(ctx) || !getHdrBeauty(ctx)) return;
            File f = new File(path);
            if (!f.isFile() || f.length() < 65536) return;
            String n = f.getName().toLowerCase();
            if (!n.endsWith(".jpg") && !n.endsWith(".jpeg")) return;
            if (n.contains("-美化")) return;
            SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            String doneStr = sp.getString(KEY_DONE, "");
            String key = f.getName() + ":" + f.length();
            synchronized (LOCK) {
                if (doneStr.contains("|" + key + "|")) return;
                if (PENDING.containsKey(key)) return;
                PENDING.put(key, f);
                qTotal = qDone + PENDING.size();
            }
            persistQueue(ctx);
            lastTick = System.currentTimeMillis();
            startWorker(ctx.getApplicationContext(), false, true);
            Log.d("LumixBeautyAuto", "HDR 成片入队美颜：" + f.getName());
        } catch (Throwable t) {
            Log.d("LumixBeautyAuto", "enqueueHdrOutput 失败：" + t);
        }
    }

    /**
     * v0.5.32：立刻处理「今天已经存在」的照片（不等水位）。
     * 只收相机原片、跳过包围曝光单帧和已有产出，给美颜页的「立即批量美颜」用。
     */
    public static int scanToday(Context ctx) {
        // 这是用户手动点的「立即批量美颜」，不该被「自动美颜」总开关拦住。
        if (ctx == null) return 0;
        long start = todayStart();
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String doneStr = sp.getString(KEY_DONE, "");
        java.util.List<File> add = new java.util.ArrayList<File>();
        String root = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
        String[] dirs = {root + "/Pictures/LumixHub", root + "/DCIM/LumixHub", root + "/Download/LumixHub",
                root + "/Pictures/LUMIXLab", root + "/DCIM/LUMIXLab", root + "/Download/LUMIXLab"};
        for (String d : dirs) {
            File[] fs = null;
            try { fs = new File(d).listFiles(); } catch (Throwable ignored) { }
            if (fs == null) continue;
            for (File f : fs) {
                if (f == null || !f.isFile() || f.length() < 65536) continue;
                String n = f.getName().toLowerCase();
                if (!n.endsWith(".jpg") && !n.endsWith(".jpeg")) continue;
                if (n.contains("-美化")) continue;
                boolean hdrOut = f.getName().matches("(?i)^P\\d{7}-HDR\\.JPE?G$");
                if (!f.getName().matches("(?i)^P\\d{7}(-HDR)?\\.JPE?G$")) continue;
                if (f.lastModified() < start) continue;
                if (!hdrOut && HdrBoot.isBracketFrame(f)) continue;
                String key = f.getName() + ":" + f.length();
                if (doneStr.contains("|" + key + "|")) continue;
                synchronized (LOCK) {
                    if (PENDING.containsKey(key)) continue;
                }
                add.add(f);
            }
        }
        if (add.isEmpty()) return 0;
        java.util.Collections.sort(add, new java.util.Comparator<File>() {
            @Override public int compare(File x, File y) {
                return Long.compare(x.lastModified(), y.lastModified());
            }
        });
        synchronized (LOCK) {
            for (File f : add) PENDING.put(f.getName() + ":" + f.length(), f);
            qTotal = qDone + PENDING.size();
        }
        persistQueue(ctx);
        lastTick = System.currentTimeMillis();
        startWorker(ctx.getApplicationContext(), false, true);
        Log.d("LumixBeautyAuto", "立即处理今天的照片：入队 " + add.size() + " 张");
        return add.size();
    }

    private static long todayStart() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    /**
     * v50：单线程队列。同一时刻只有一个 worker，一张处理完再下一张，
     * 中途新到照片只是入队，**绝不打断正在处理的那张**。
     * 队列持久化在 prefs，进程被杀/重启后继续。
     */
    private static void startWorker(final Context app, final boolean rescan, final boolean force) {
        synchronized (LOCK) {
            if (workerRunning) return;
            workerRunning = true;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                boolean progressed = false;
                try {
                    loadQueue(app);
                    if (rescan) scanAndEnqueue(app, force);
                    progressed = drain(app);
                } catch (Throwable t) {
                    Log.d("LumixBeautyAuto", "队列线程异常：" + t);
                } finally {
                    synchronized (LOCK) { workerRunning = false; }
                    if (progressed) hideProgress(app);
                    qCur = "";
                }
            }
        }, "BeautyAutoQueue").start();
    }

    /** 逐张处理直到队列空；返回是否处理过任何一张 */
    private static boolean drain(Context app) {
        SharedPreferences sp = app.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        boolean any = false;
        while (true) {
            String key = null;
            File f = null;
            boolean paused;
            synchronized (LOCK) {
                if (PENDING.isEmpty()) return any;
                // mergeHold 是 HDR beginBatch 拿到的独占许可；这里必须在移除队列项之前判断，
                // 否则会出现「HDR 已开始写盘，美颜刚好把下一张取走」的竞态。
                paused = mergeHold || HdrBoot.uiIsMerging() || HdrBoot.batchActive();
                if (!paused) {
                    java.util.Iterator<String> it = PENDING.keySet().iterator();
                    key = it.next();
                    f = PENDING.remove(key);
                    if (f != null) inProcess = true;
                }
            }
            if (paused) {
                int left;
                synchronized (LOCK) { left = PENDING.size(); }
                persistQueue(app);
                Log.d("LumixBeautyAuto", "HDR 合成批次进行中，队列暂停（剩余 " + left + "）");
                return any;
            }
            if (f == null) continue;
            if (!f.isFile()) {
                synchronized (LOCK) { inProcess = false; }
                qDone++;
                persistQueue(app);
                continue;
            }
            any = true;
            qCur = f.getName();
            int shownTotal;
            synchronized (LOCK) { shownTotal = Math.max(qDone + PENDING.size() + 1, 1); }
            try {
                showProgress(app, qDone, shownTotal, qCur);
                process(app, sp, f);
            } catch (Throwable t) {
                Log.d("LumixBeautyAuto", "队列处理异常：" + f.getName() + " " + t);
            } finally {
                synchronized (LOCK) { inProcess = false; }
            }
            qDone++;
            persistQueue(app);
        }
    }

    /** 扫描三个传输目录，把新文件加入队列（不处理）。force=true：刚导完一批，立即入队。 */
    private static void scanAndEnqueue(Context ctx, boolean force) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        long watermark = sp.getLong(KEY_WATERMARK, -1L);
        java.util.List<File> cand = new java.util.ArrayList<File>();
        long newestT = 0;
        String root = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
        String[] dirs = {root + "/Pictures/LumixHub", root + "/DCIM/LumixHub", root + "/Download/LumixHub",
                root + "/Pictures/LUMIXLab", root + "/DCIM/LUMIXLab", root + "/Download/LUMIXLab"};
        for (String d : dirs) {
            File dir = new File(d);
            File[] fs = null;
            try { fs = dir.listFiles(); } catch (Throwable ignored) { }
            if (fs == null) continue;
            for (File f : fs) {
                if (f == null || !f.isFile() || f.length() < 65536) continue;
                String n = f.getName().toLowerCase();
                if (!n.endsWith(".jpg") && !n.endsWith(".jpeg")) continue;
                if (n.contains("-美化") || n.contains("-hdr")) continue;   // 自己产出的不重复处理
                // v70：后台也只处理「相机原片」（松下命名 P1090532.jpg），
                // 避免把用户自己放的图/成品反复美化。
                String orig = f.getName();
                if (!orig.matches("(?i)^P\\d{7}(-HDR)?\\.(JPE?G|RW2)$")) continue;
                // v71：包围曝光的单帧不单独美颜 —— 交给 HDR 合成，合成结果再美颜
                if (HdrBoot.isBracketFrame(f)) continue;
                long t = f.lastModified();
                if (t > newestT) newestT = t;
                if (System.currentTimeMillis() - t < (force ? 0 : 10000)) continue;   // 等这批照片落地稳定
                cand.add(f);
            }
        }
        if (watermark < 0) {
            // 首次启用时如果目录里没有照片，不能用 0 当水位，否则之后所有历史照片
            // 都会被当成"新照片"逐张美化。没有照片时就以当前时间为水位。
            long init = newestT > 0 ? newestT : System.currentTimeMillis();
            sp.edit().putLong(KEY_WATERMARK, init).apply();
            Log.d("LumixBeautyAuto", "初始化水位=" + init + "（历史照片不自动处理）");
            return;
        }
        String doneStr = sp.getString(KEY_DONE, "");
        java.util.List<File> add = new java.util.ArrayList<File>();
        for (File f : cand) {
            if (f.lastModified() <= watermark) continue;
            String key = f.getName() + ":" + f.length();
            if (doneStr.contains("|" + key + "|")) continue;
            synchronized (LOCK) {
                if (PENDING.containsKey(key)) continue;
            }
            add.add(f);
        }
        if (add.isEmpty()) return;
        java.util.Collections.sort(add, new java.util.Comparator<File>() {
            @Override public int compare(File x, File y) {
                return Long.compare(x.lastModified(), y.lastModified());
            }
        });
        synchronized (LOCK) {
            for (File f : add) {
                PENDING.put(f.getName() + ":" + f.length(), f);
            }
            qTotal = qDone + PENDING.size();
            if (qDone > qTotal) qDone = 0;
        }
        persistQueue(ctx);
        Log.d("LumixBeautyAuto", "入队 " + add.size() + " 张（队列 " + PENDING.size() + "）");
    }

    // ---------------- 队列持久化 ----------------

    private static void persistQueue(Context ctx) {
        try {
            JSONArray a = new JSONArray();
            synchronized (LOCK) {
                for (File f : PENDING.values()) {
                    if (f != null && f.isFile()) a.put(f.getAbsolutePath());
                }
            }
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                    .edit().putString(KEY_QUEUE, a.toString()).apply();
        } catch (Throwable ignored) { }
    }

    private static void loadQueue(Context ctx) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            String s = sp.getString(KEY_QUEUE, null);
            if (s == null || s.length() < 3) return;
            JSONArray a = new JSONArray(s);
            synchronized (LOCK) {
                for (int i = 0; i < a.length(); i++) {
                    String path = a.optString(i, "");
                    if (path == null || path.isEmpty()) continue;
                    File f = new File(path);
                    if (!f.isFile()) continue;
                    long wm = sp.getLong(KEY_WATERMARK, -1L);
                    if (wm > 0 && f.lastModified() <= wm) continue;
                    PENDING.put(f.getName() + ":" + f.length(), f);
                }
                qTotal = Math.max(qTotal, qDone + PENDING.size());
            }
        } catch (Throwable ignored) { }
    }

    // ---------------- 进度通知 ----------------

    private static final int NOTI_ID = 0x5EEBD1;
    private static final String CH_ID = "beauty_auto_progress";

    private static void showProgress(Context app, int done, int total, String cur) {
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager)
                    app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            android.app.Notification.Builder b;
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                android.app.NotificationChannel ch = new android.app.NotificationChannel(
                        CH_ID, "人像美化", android.app.NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
                b = new android.app.Notification.Builder(app, CH_ID);
            } else {
                b = new android.app.Notification.Builder(app);
            }
            b.setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle("正在人像美化 " + (done + 1) + "/" + Math.max(total, done + 1))
                    .setContentText(cur == null ? "" : cur)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setProgress(Math.max(1, total), done, false);
            nm.notify(NOTI_ID, b.build());
        } catch (Throwable ignored) { }
    }

    private static void hideProgress(Context app) {
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager)
                    app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTI_ID);
        } catch (Throwable ignored) { }
        qTotal = 0;
        qDone = 0;
    }

    private static void process(Context ctx, SharedPreferences sp, File src) {
        final long t0 = System.currentTimeMillis();
        String key = src.getName() + ":" + src.length();
        long mtime = src.lastModified();
        // v80：后台批量美颜也遵守「自动保存」开关：用户明确关掉时不产出文件。
        // 从未设置过（contains=false）时按「批量处理默认要出图」处理，避免开了批量美颜却什么都不发生。
        if (sp.contains(KEY_AUTOSAVE) && !sp.getBoolean(KEY_AUTOSAVE, true)) {
            Log.d("LumixBeautyAuto", "跳过（自动保存关闭）：" + src.getName());
            markDone(sp, key, mtime);
            return;
        }
        String base = src.getName().replaceAll("(?i)\\.(jpe?g|png)$", "");
        File out = new File(src.getParentFile(), base + "-美化.jpg");
        if (out.exists() && out.length() > 1024) {       // 已产出过
            markDone(sp, key, mtime);
            return;
        }
        // v49：长度必须跟着定义走。之前写死 11/5，而面板已经扩到 18 项（含收腰/窄肩/
        // 瘦手臂/收胯/瘦腿）和 7 项闪光（含暗角/色温）—— 自动美化会丢掉整个身体塑形，
        // 且 flash[5]/[6] 越界让闪光一开就异常。
        int[] vals = new int[BeautyEngine.defaultParams().length];
        int[] flash = new int[BeautyEngine.defaultFlash().length];
        int[] tone = new int[SkinTone.COUNT];
        int[] makeup = new int[Makeup.COUNT];
        int[] preset = new int[]{-1};
        loadCurrent(ctx, vals, flash, tone, makeup, preset);

        Bitmap prev = null;
        long faceMs;
        try {
            long tf = System.currentTimeMillis();
            prev = BeautyPage.decodeUpright(src, 720);
            FaceFind.Found ff = null;
            if (prev != null) ff = FaceFind.find(prev, ctx);
            faceMs = System.currentTimeMillis() - tf;
            if (prev == null) {
                Log.d("LumixBeautyAuto", "跳过（解码失败）：" + src.getName());
                logEvent(ctx, "beauty_auto_skip", src, null, null, "decode_fail",
                        System.currentTimeMillis() - t0, faceMs, vals, preset[0], makeup);
                markDone(sp, key, mtime);
                return;
            }
            if (ff == null || ff.geom == null) {
                String why = ff == null ? "检测不可用" : (ff.log == null ? "未检测到人脸" : ff.log);
                Log.d("LumixBeautyAuto", "跳过（no_face）：" + src.getName() + " · " + why);
                logEvent(ctx, "beauty_auto_skip", src, null, ff, "no_face",
                        System.currentTimeMillis() - t0, faceMs, vals, preset[0], makeup);
                markDone(sp, key, mtime);
                return;
            }
            Log.d("LumixBeautyAuto", "自动美化： " + src.getName() + " · " + ff.log
                    + " · 用当前参数 preset=" + preset[0]);
            int[] adj = new int[com.fish.Adjust.COUNT], lights = new int[Relight.COUNT];
            copy(sp.getString("adj_vals", null), adj);
            copy(sp.getString("relight_vals", null), lights);
            BeautyEngine.Extras ex = new BeautyEngine.Extras(adj, lights, null,
                    com.fish.PortraitStudio.batch(sp.getString("studio_light", "")));
            ex.genderPct = getGenderPct(ctx);
            BeautyEngine.Result r = BeautyEngine.applyFull(ctx, src, vals, flash, tone, makeup, "-美化", ex);
            long cost = System.currentTimeMillis() - t0;
            Log.d("LumixBeautyAuto", "完成：" + r.message + " cost=" + cost + "ms"
                    + " beauty=" + r.costMs + "ms faces=" + r.faces
                    + " trusted=" + r.trusted + (r.gate == null || r.gate.isEmpty() ? "" : " gate=" + r.gate));
            logEvent(ctx, "beauty_auto", src, r.outPath, ff, r.trusted ? "ok" : ("gate:" + r.gate),
                    cost, faceMs, vals, preset[0], makeup);
            if (r.outPath == null || r.outPath.length() == 0 || r.bytes <= 0) {
                if (r.message != null && r.message.contains("没有效果")) {
                    // 参数全零 / 男女程度都关：不产生无效果副本，也不删原片；记为已处理避免反复重试
                    Log.d("LumixBeautyAuto", "跳过（无效果）：" + src.getName());
                    logEvent(ctx, "beauty_auto_skip", src, null, ff, "no_effect",
                            cost, faceMs, vals, preset[0], makeup);
                    markDone(sp, key, mtime);
                    return;
                }
                Log.d("LumixBeautyAuto", "保存失败，允许重试：" + r.message);
                return;
            } else if (r.completeEffects && getDeleteOriginal(ctx) && !src.getName().toLowerCase().contains("-hdr")) {
                // v0.5.32：HDR 成片不参与「美化后删原片」—— 删了就只剩美颜版，
                // 用户想回看合成原片时找不回来。普通照片仍按开关删除。
                // v50：美化成功且开关打开 → 删手机里的原片（相机机身里还有那张，不受影响）
                File outF = new File(r.outPath);
                if (outF.isFile() && outF.length() == r.bytes && r.bytes > 1024) {
                    Rw2Exif e = new Rw2Exif();
                    e.path = src.getAbsolutePath();
                    e.name = src.getName();
                    e.fileSize = src.length();
                    SafeDelete.SourceResult sr = SafeDelete.deleteSourceFile(ctx, e);
                    if (!"deleted".equals(sr.state)) {
                        // 只有读权限时删不掉：记账，等打开美化页用系统弹框确认
                        addPendingDelete(ctx, src.getAbsolutePath());
                    }
                    Log.d("LumixBeautyAuto", "删除原片 " + src.getName() + " → " + sr.state
                            + (sr.reason == null || sr.reason.isEmpty() ? "" : " (" + sr.reason + ")")
                            + " via " + sr.method);
                    try {
                        JSONObject o = new JSONObject();
                        o.put("src", src.getAbsolutePath());
                        o.put("out", r.outPath);
                        o.put("state", sr.state);
                        o.put("reason", sr.reason == null ? "" : sr.reason);
                        o.put("method", sr.method == null ? "" : sr.method);
                        o.put("dir", sr.dir == null ? "" : sr.dir);
                        o.put("bytes", src.length());
                        RunLog.appendEvent(ctx, "beauty_delete_src", o);
                    } catch (Throwable ignored) { }
                }
            }
            markDone(sp, key, mtime);
        } catch (Throwable t) {
            Log.d("LumixBeautyAuto", "自动美化失败：" + src.getName() + " " + t);
            logEvent(ctx, "beauty_auto_skip", src, null, null, "error:" + t,
                    System.currentTimeMillis() - t0, 0, vals, preset[0], makeup);
        } finally {
            if (prev != null && !prev.isRecycled()) {
                try { prev.recycle(); } catch (Throwable ignored) { }
            }
        }
    }

    private static void markDone(SharedPreferences sp, String key, long mtime) {
        String done = sp.getString(KEY_DONE, "");
        StringBuilder sb = new StringBuilder(done);
        sb.append('|').append(key).append('|');
        String s = sb.toString();
        if (s.length() > 4000) s = s.substring(s.length() - 4000);
        sp.edit().putString(KEY_DONE, s)
                .putLong(KEY_WATERMARK, Math.max(mtime, sp.getLong(KEY_WATERMARK, 0)))
                .apply();
    }

    private static void logEvent(Context ctx, String event, File src, String outPath,
                                 FaceFind.Found ff, String reason, long costMs, long faceMs,
                                 int[] vals, int preset, int[] makeup) {
        try {
            JSONObject o = new JSONObject();
            o.put("src", src.getAbsolutePath());
            o.put("src_name", src.getName());
            o.put("out", outPath == null ? "" : outPath);
            o.put("reason", reason == null ? "" : reason);
            o.put("cost_ms", costMs);
            o.put("face_ms", faceMs);
            o.put("faces", ff == null ? 0 : ff.faces);
            o.put("face_log", ff == null ? "" : (ff.log == null ? "" : ff.log));
            o.put("params_source", preset >= 0 ? ("preset:" + preset) : "custom_current");
            if (ctx != null) { int[] gp = getGenderPct(ctx); if (gp[0] >= 0 || gp[1] >= 0) o.put("gender_pct", gp[0] + "," + gp[1]); }
            JSONObject mk = new JSONObject();
            if (makeup != null) {
                for (int i = 0; i < makeup.length && i < Makeup.COUNT; i++) {
                    mk.put(Makeup.NAMES[i], makeup[i]);
                }
            }
            o.put("makeup", mk);
            JSONObject v = new JSONObject();
            String[] names = {"磨皮", "磨皮半径", "美白", "肤色均匀", "祛斑", "亮眼",
                    "瘦脸", "下颌线", "下巴", "大眼", "立体感"};
            for (int i = 0; i < vals.length && i < names.length; i++) v.put(names[i], vals[i]);
            o.put("params", v);
            RunLog.appendEvent(ctx, event, o);
        } catch (Throwable ignored) { }
    }
}