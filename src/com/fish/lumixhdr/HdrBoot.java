package com.fish.lumixhdr;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Environment;
import android.os.FileObserver;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 在 Lab 进程里跑 HDR 合成（native3 = v4 骨架 + 新照片「及时检测」重做）。
 *
 * 入口不变（原厂 smali 注入点还在调）：
 *   LlcApplication.onCreate()                       → start(Context)
 *   LlcApplication.setTransferRawTypeFileSuccessCount(I) → onTransferTick(Context)
 *
 * 2026-11-26 native3 检测重做 —— 老版本「新拍的监测不到」的四个真因：
 *
 *   ① 只靠 90 秒轮询，而且要求「连续两轮扫描结果完全相同」才开始合成。
 *      传完一组 5 张后至少要等 2 个轮询周期（180s）才会命中，再叠上 20s 合成。
 *      实测：23:16:40 落盘 → 23:20:03 才出片 = 203 秒。
 *   ② 40 分钟后轮询线程直接退出，之后无论拍多少张都不会再扫。
 *   ③ 注入钩子 setTransferRawTypeFileSuccessCount 只是「传输进度计数器」，
 *      实测这台机器上 Lab 走自动传输时并不总会调它 → 事件驱动路径不可靠。
 *   ④ 相机只传 JPG 时，Rw2Exif 解析 JPG 的 EXIF 没加 TIFF 基址（见 Rw2Exif），
 *      拿不到拍摄时间 → 不同组被混在一起 → 整组识别不出来，永远不合成。
 *
 * 现在的检测模型：
 *   FileObserver 盯 DCIM/LUMIXLab、Pictures/LUMIXLab 等目录（主路径，秒级）
 *   + 8 秒兜底轮询（永不停止，EXIF 有缓存所以很便宜）
 *   + 传输进度钩子（2.5 秒防抖）
 *   三条路径都收敛到 checkOnce()：只有「文件集合/大小/mtime 1.5 秒没再变」才动手，
 *   不再要求「两轮全等」，所以单组传完 ~2 秒就能合成。
 *
 * 去重不变（新组必须能合成，老组不能重复算）：
 *   ① HdrState 指纹（文件名+大小+时间+序号哈希）
 *   ② 输出文件已存在
 *   两者都只对「同一组」生效；新拍的一组文件名/大小/时间都不同 → 指纹不同 → 一定合成。
 *
 * 2026-11-27 fix2（用户反馈：每次打开都看到旧照片 / 「合成后删除原片」没用）：
 *   ③ 会话基线：首次扫描时已存在的文件路径记成 baselinePaths。
 *      · UI 只显示「至少含 1 个非基线文件」的组 —— 历史组一律不进列表；
 *      · 自动合成也只处理这些新组，老组不会再被自动重算；
 *      · 进程重启 = 新会话，基线重取。
 *   ④ 删除开关改成「真删手机里的源片」：合成成功后按组内精确路径删，
 *      四道闸（目录白名单 / 文件名 / 体积 / MediaStore 优先）在 SafeDelete，
 *      相机机身里的原片不受影响。run-log 的 source_delete 记录每个文件的结果。
 */
public final class HdrBoot {

    private static final String TAG = "LumixHdr";

    /** 输出长边：原尺寸 6000（2400 万像素），与老注入版一致 */
    private static final int OUT_SIDE = 6000;
    private static final int JPEG_QUALITY = 95;

    private static final String[] CANDIDATES = {
            "Pictures/LumixHub",
            "Download/LumixHub",
            "Pictures/LUMIXLab",
            "DCIM/LUMIXLab",
            "LUMIXLab",
            "Download/LUMIXLab",
    };

    /** v77：持久化「已见过的文件」—— 相机传过来的照片 mtime 是拍摄时间，
     *  用 mtime 判断新旧会把几小时前拍的照片当成历史隐藏掉（用户实际遇到的问题）。*/
    private static final String PREF_SEEN = "hdr_seen_files";
    private static final Set<String> seenPaths = new HashSet<>();
    private static volatile boolean seenLoaded = false;

    private static void loadSeen() {
        if (seenLoaded || appCtx == null) return;
        seenLoaded = true;
        try {
            String raw = appCtx.getSharedPreferences(PREF_SEEN, Context.MODE_PRIVATE)
                    .getString("paths", "");
            for (String s : raw.split("\n")) {
                if (s != null && s.length() > 0) seenPaths.add(s);
            }
        } catch (Throwable ignored) { }
    }

    private static void saveSeen() {
        if (appCtx == null) return;
        try {
            StringBuilder sb = new StringBuilder();
            for (String s : seenPaths) sb.append(s).append('\n');
            appCtx.getSharedPreferences(PREF_SEEN, Context.MODE_PRIVATE)
                    .edit().putString("paths", sb.toString()).apply();
        } catch (Throwable ignored) { }
    }

    /** v76：扫描诊断 —— UI 上直接显示「扫了哪些目录、各有多少文件」 */
    public static volatile String lastScanDiag = "";
    public static volatile int lastScanCount = 0;

    /** 启动后首次探测的延迟（毫秒），避开 Lab 启动最忙的那几秒 */
    private static final long START_DELAY = 3000;
    /** 兜底轮询间隔。主路径是 FileObserver 事件，这里只防 inotify 在 FUSE 上不灵 */
    private static final long POLL_INTERVAL = 8000;
    /** 「文件大小/mtime 连续这么久没变」才认为这一批传完了 */
    private static final long STABLE_MS = 1500;
    /** FileObserver / 传输钩子触发的防抖 */
    private static final long EVENT_DEBOUNCE = 1200;
    /** 传输进度钩子的防抖（一次传输会连打很多次计数） */
    private static final long TRANSFER_DEBOUNCE = 2500;

    private static volatile boolean started = false;
    private static volatile Context appCtx;

    private static final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor();
    private static final AtomicBoolean queued = new AtomicBoolean(false);

    // =================================================================
    // 扫描状态
    // =================================================================

    /** 上一轮看到的「路径:大小:mtime」签名，用来判断是否稳定 */
    private static String lastSig;
    private static long lastSigAt;
    /** EXIF 解析缓存：key = 路径，value = {大小, mtime, Rw2Exif} */
    private static final Map<String, Cache> exifCache = new HashMap<>();
    /** 最近一次稳定扫描识别出的组（给 UI 用） */
    private static volatile List<List<Rw2Exif>> uiGroups = new ArrayList<>();
    private static volatile int uiFileCount = 0;
    private static volatile long uiLastScanAt = 0;
    private static volatile long uiWatchSince = 0;
    private static volatile boolean uiMerging = false;
    private static volatile int uiProgress = 0;
    private static volatile String uiStage = "";
    private static volatile String uiMergingGroup = "";
    private static volatile String uiLastResult = "";
    private static volatile long uiLastResultAt = 0;
    /** v0.8：最近一次合成成片的绝对路径 / 文件名（结果卡片的「美化」按钮入口） */
    private static volatile String uiLastOutPath = "";
    private static volatile String uiLastOutName = "";
    private static volatile int watchDirs = 0;

    // ---- v0.5.32：整批合成进度（HUD / 通知共用）----
    /** 当前是否有一批合成在跑 */
    private static volatile boolean batchActive = false;
    private static volatile int batchToken = 0;
    private static volatile int batchTotal = 0;
    private static volatile int batchDone = 0;
    private static volatile String batchTitle = "";
    private static volatile String batchLastResult = "";
    private static volatile long batchFinishedAt = 0;
    /** 组内进度通知节流：细节阶段回调很密，没必要每 1% 都发一条系统通知 */
    private static volatile long batchNotiAt = 0;
    /** 当前前台 Activity（MainActivity 在 onResume 里登记），用于挂常驻进度条 */
    private static volatile java.lang.ref.WeakReference<android.app.Activity> uiAct =
            new java.lang.ref.WeakReference<>(null);

    // ---- fix2：会话基线（「App 打开以来新增」）----
    /**
     * 首次扫描时已经存在的文件路径（canonical）。
     *
     * 为什么用「首次扫描的路径集合」当基线：
     *   用户要的是「打开 App 以来新传进来的照片」，而 App 启动时盘上已有的
     *   历史组（P1090434~438 之类）不该反复出现在实时合成页、更不该被自动重算。
     *   路径集合比 mtime/时间戳更稳（改名、EXIF 时区都不会误判）。
     * 进程重启 = 新会话，基线重新取一次。
     */
    private static final Set<String> baselinePaths = new HashSet<>();
    private static volatile boolean baselineCaptured = false;
    private static volatile long baselineAt = 0;
    private static volatile int baselineCount = 0;
    /** 本次会话新增素材数（不在基线里的文件） */
    private static volatile int uiNewFileCount = 0;
    /** 被隐藏的历史组数（只进日志 / 状态行，不进列表） */
    private static volatile int uiOldGroupCount = 0;

    private static final List<UiListener> listeners = new CopyOnWriteArrayList<>();
    private static final List<FileObserver> observers = new ArrayList<>();
    private static final Set<String> watchedPaths = new HashSet<>();

    /** 由 HdrPage 注册；任何状态变化都会回调（回调线程不定，UI 自己 post 到主线程） */
    public interface UiListener {
        void onHdrUiChanged();
    }

    // =================================================================
    // 注入点 ①：传输有进展
    // =================================================================

    /**
     * 传输有进展时调（由 LlcApplication.setTransferRawTypeFileSuccessCount 注入）。
     *
     * 注意：这台机器上 Lab 自动传输时不保证会调这个 setter，所以它只是三条路径之一，
     * 不是唯一依赖。这里只做短防抖，把这一批传完的时机提前。
     */
    public static void onTransferTick(Context ctx) {
        try {
            if (ctx == null) return;
            appCtx = ctx.getApplicationContext();
            // v67：记下「正在传输」的时间窗（30 秒内有进度就算在传），
            // 让蓝牙开锁 / 后台心跳在这段时间里让路，避免和相机的传输流程抢 BLE 链路。
            transferUntilMs = System.currentTimeMillis() + 30000L;
            log("传输有进展，2.5 秒后检测");
            schedule(TRANSFER_DEBOUNCE);
        } catch (Throwable t) {
            log("onTransferTick 异常: " + t);
        }
    }

    // =================================================================
    // 注入点 ②：启动
    // =================================================================

    public static void start(final Context ctx) {
        if (started) return;
        started = true;
        try {
            if (ctx == null) { log("start: ctx 为空"); return; }
            appCtx = ctx.getApplicationContext();
            uiWatchSince = System.currentTimeMillis();
            applySafeDefaultsOnce(appCtx);
            // 0.5.31：自动合成恢复，但只处理「EXIF 拍摄日期 = 今天」的组；
            // 是否开启由用户在 HDR 页的「自动合成」开关决定（默认开）。
            log("已启动（fix2）：会话基线 + FileObserver + " + (POLL_INTERVAL / 1000)
                    + " 秒兜底轮询，不自动停止；run-log=" + RunLog.pathFor(appCtx));

            // ① 兜底轮询线程：永不退出
            Thread poll = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        Thread.sleep(START_DELAY);
                    } catch (Throwable ignored) { }
                    while (true) {
                        try {
                            checkOnce(false);
                        } catch (Throwable t) {
                            log("本轮失败: " + t);
                        }
                        try {
                            Thread.sleep(POLL_INTERVAL);
                        } catch (Throwable ignored) { break; }
                    }
                    log("轮询结束");
                }
            }, "LumixHdr");
            poll.setDaemon(true);
            poll.start();

            // ② FileObserver：有文件落盘就马上排一次检测
            startObservers();

            // ③ 首次检测（3 秒后）来一轮，把 App 关闭期间漏掉的组补上
            schedule(START_DELAY);
        } catch (Throwable t) {
            log("启动失败: " + t);
        }
    }

    // =================================================================
    // FileObserver
    // =================================================================

    /** native3 首次运行：把调试期遗留的「删除原片 / 强制重算」归位成默认关 */
    private static void applySafeDefaultsOnce(Context ctx) {
        try {
            HdrState st = new HdrState(ctx);
            if (!st.getSafeDefaultsApplied()) {
                st.setDeleteOriginals(false);
                st.setForceRedo(false);
                st.setSafeDefaultsApplied(true);
                log("首次运行 native3：删除原片/强制重算开关已归位为默认关（dry-run）");
            }
            // fix2：删除开关的语义从「dry-run 计划」变成「真删手机源片」，
            // 语义变了必须重新授权 —— 新版本第一次跑先归位成默认关。
            if (!st.getSafeDefaultsV2Applied()) {
                st.setDeleteOriginals(false);
                st.setSafeDefaultsV2Applied(true);
                log("首次运行 fix2：『合成后删除手机里的原片』归位为默认关"
                        + "（新语义=合成成功后真删手机源片，相机机身里的不动）");
            }
            applyLookT2Once(st);
        } catch (Throwable t) {
            log("安全默认值归位失败: " + t);
        }
    }

    /**
     * T2 配方一次性归位（lab/report_look.md §2.3）。
     * 改的是「可调项」的持久化值；局部 TMO 常数在 HdrLook，恒开、不可调。
     */
    private static void applyLookT2Once(HdrState st) {
        try {
            if (st.getLookT2Applied()) return;
            st.setSCurve(PyramidFusion.DEFAULT_SCURVE);              // 0.30
            st.setUnsharp(PyramidFusion.DEFAULT_UNSHARP);            // 0.60
            st.setAnchorLow(PyramidFusion.DEFAULT_ANCHOR_LOW);       // 0.25
            st.setDetailStrength(FullResMerger.DEFAULT_DETAIL_STRENGTH); // 0.85
            st.setLookT2Applied(true);
            log("首次运行 T2：s_curve=0.30 unsharp=0.60 anchor_low=0.25 detail=0.85 已写入"
                    + "（局部 TMO lift=1.90 range=0.35 mean=114.2 knee=0.90 恒开）");
        } catch (Throwable t) {
            log("T2 配方写入失败: " + t);
        }
    }

    private static void startObservers() {
        try {
            new Thread(new Runnable() {
                @Override public void run() {
                    // 目录可能还没创建（相机第一次传之前 DCIM/LUMIXLab 不存在），
                    // 所以周期性重试注册，直到全部盯上
                    while (true) {
                        try {
                            registerObservers();
                            if (watchDirs >= CANDIDATES.length) break;
                        } catch (Throwable t) {
                            log("注册监听失败: " + t);
                        }
                        try {
                            Thread.sleep(30000);
                        } catch (Throwable ignored) { break; }
                    }
                }
            }, "LumixHdrWatch").start();
        } catch (Throwable t) {
            log("启动监听失败: " + t);
        }
    }

    private static synchronized void registerObservers() {
        File root = Environment.getExternalStorageDirectory();
        if (root == null) return;
        int n = 0;
        for (String c : CANDIDATES) {
            File d = new File(root, c);
            if (!d.isDirectory()) continue;
            n++;
            String path = d.getAbsolutePath();
            if (watchedPaths.contains(path)) continue;
            try {
                final FileObserver fo = new FileObserver(d, FileObserver.CREATE
                        | FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO
                        | FileObserver.MODIFY | FileObserver.DELETE) {
                    @Override public void onEvent(int event, String p) {
                        try {
                            // 过滤噪音：MediaStore.insert 会在同目录写 .pending-xxx 临时文件，
                            // 我们自己的合成输出也会落盘 —— 这些都不该触发新的检测，
                            // 否则一次合成会被自己的输出再触发上百次扫描（日志刷屏、白耗电）。
                            if (p != null) {
                                String up = p.toUpperCase();
                                if (up.contains(".PENDING-") || up.contains("-HDR")) return;
                                if (!up.endsWith(".RW2") && !up.endsWith(".JPG")
                                        && !up.endsWith(".JPEG")) return;
                            }
                            schedule(EVENT_DEBOUNCE);
                        } catch (Throwable ignored) { }
                    }
                };
                fo.startWatching();
                observers.add(fo);
                watchedPaths.add(path);
                log("正在监听目录: " + path);
            } catch (Throwable t) {
                log("监听目录失败 " + path + ": " + t);
            }
        }
        watchDirs = n;
    }

    /** 排一次检测（合并重复请求） */
    private static void schedule(long delayMs) {
        try {
            if (!queued.compareAndSet(false, true)) return;
            log("素材有变化，1.2 秒后检测");
            timer.schedule(new Runnable() {
                @Override public void run() {
                    queued.set(false);
                    try { checkOnce(true); } catch (Throwable t) { log("检测失败: " + t); }
                }
            }, Math.max(0, delayMs), TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            queued.set(false);
            log("排期失败: " + t);
        }
    }

    // =================================================================
    // 扫一轮（三条路径共用）
    // =================================================================

    private static long lastVerboseLogAt = 0;
    private static long mergeStartedAt = 0;
    private static String lastGroupsSig = "";
    /** 合成失败过的组：30 分钟内不重试，避免每 8 秒重跑一次 20 秒的失败合成 */
    private static final Map<String, Long> failAt = new HashMap<>();
    private static final long FAIL_RETRY_MS = 30 * 60 * 1000L;

    /**
     * 检测一次。
     *
     * @param fromEvent true = FileObserver / 传输钩子 / 手动刷新触发；
     *                  false = 兜底轮询触发
     *
     * 稳定性判定改了：不再要求「两轮扫描结果完全相同」，
     * 只要「路径:大小:mtime 签名」连续 STABLE_MS 没变就开工。
     * 这样照片传完 1.5~2 秒就能合成，而且不会拿正在写一半的文件去算。
     */
    private static synchronized void checkOnce(boolean fromEvent) {
        Context ctx = appCtx;
        if (ctx == null) return;
        if (uiMerging) return;
        // 已有批次（手动/自动）：不要在中途插一轮扫描，等它结束。批次组间 uiMerging 会短暂为 false。
        if (batchActive) return;
        // v0.5.33：先识别 HDR，再决定要不要跑美颜。
        // 不能在这里先 BeautyAuto.tick：它会立刻起 worker，紧接着 isBusy()=true 直接 return，
        // 自动合成会被永远挤到下一轮（甚至一直轮不到）。美颜只在本次没有 HDR 待合成组时启动。

        // fix2 验收/调试 Hook：/sdcard/fish_hdr_import 存在时模拟「相机传输」，
        // 让被删文件和真实传输一样是 MediaStore 里 owner=Lab 的文件。
        // 正常使用没有这个目录，等于什么都不做。
        try { TransferSim.maybeImport(ctx); } catch (Throwable t) { log("测试导入失败: " + t); }

        List<File> files = scan();
        // fix2：会话基线 = 首次扫描时已存在的文件（进程内只取一次）
        if (!baselineCaptured) captureBaseline(files);
        loadSeen();
        String sig = signature(files);
        long now = System.currentTimeMillis();

        boolean changed = (lastSig == null || !sig.equals(lastSig));
        if (changed) {
            lastSig = sig;
            lastSigAt = now;
            lastVerbosELog(files.size());
            if (fromEvent) {
                // 事件驱动的第一轮：给传输留 2 秒收尾
                schedule(Math.max(EVENT_DEBOUNCE, STABLE_MS));
            }
            return;   // 还在变，下一轮稳定了再处理
        }
        long stableMs = now - lastSigAt;
        if (stableMs < STABLE_MS) {
            schedule(STABLE_MS - stableMs + 100);
            return;
        }

        // ---- 稳定了：识别组（fix2：只留「至少含 1 个非基线文件」的新组）----
        uiFileCount = files.size();
        uiNewFileCount = countNewFiles(files);
        uiLastScanAt = now;
        List<List<Rw2Exif>> allGroups = group(files);
        List<List<Rw2Exif>> groups = new ArrayList<>();
        for (List<Rw2Exif> g : allGroups) {
            if (isNewGroup(g)) groups.add(g);
        }
        uiGroups = groups;
        uiOldGroupCount = allGroups.size() - groups.size();
        StringBuilder gsig = new StringBuilder();
        for (List<Rw2Exif> g : groups) gsig.append(HdrState.fingerprint(g)).append(',');
        gsig.append('#').append(files.size()).append('/').append(uiNewFileCount)
                .append('/').append(uiOldGroupCount);
        String gs = gsig.toString();
        if (!gs.equals(lastGroupsSig) || now - lastVerboseLogAt > 600000) {
            lastGroupsSig = gs;
            lastVerboseLogAt = now;
            log("扫描到 " + files.size() + " 个素材（已稳定）：本次新增素材 " + uiNewFileCount
                    + " 个；识别出 " + allGroups.size() + " 组包围曝光，其中本次新增 "
                    + groups.size() + " 组，历史 " + uiOldGroupCount + " 组已隐藏（不显示、不自动合成）");
        }
        notifyUi();

        if (!isAutoMerge(ctx)) {
            if (!groups.isEmpty()) log("自动合成已关闭，只识别不合成（共 " + groups.size() + " 组）");
            // 自动合成关闭时，美颜队列照常跑（它是独立开关）。
            try { BeautyAuto.tick(ctx); } catch (Throwable ignored) { }
            lastSigAt = System.currentTimeMillis();
            return;
        }

        // 只自动合成「拍摄日期 = 今天」的组：盘上留着的前两天照片不会被一起算掉。
        // EXIF 日期读不到才退回文件落盘时间。手动合成（相册「合成所选」）不受这个限制。
        List<List<Rw2Exif>> todayGroups = new ArrayList<>();
        for (List<Rw2Exif> g : allGroups) {
            if (isTodayGroup(g)) todayGroups.add(g);
        }

        HdrState st = new HdrState(ctx);
        // v0.5.32：先把「这一轮真正要算的组」挑出来，才能给常驻进度条一个准确的分母。
        // 分母里不含：序号不连续、已合成、输出已存在、30 分钟内失败过的组。
        List<List<Rw2Exif>> todo = new ArrayList<>();
        for (List<Rw2Exif> g : todayGroups) {
            if (g == null || g.isEmpty()) continue;
            if (!continuous(g)) {
                log("序号不连续的组（" + g.size() + " 张），跳过");
                continue;
            }
            String key = HdrState.fingerprint(g);
            File dir = new File(g.get(0).path).getParentFile();
            String outName = g.get(0).name.replaceAll("(?i)\\.(RW2|JPG|JPEG)$", "") + "-HDR.jpg";
            File guess = dir == null ? null : new File(dir, outName);
            boolean exist = guess != null && guess.exists() && guess.length() > 1024
                    && !st.isOutputIgnored(guess);
            if (st.isDone(key) || exist) {
                // 同一组已经算过：这是去重，不动新组
                continue;
            }
            Long fa = failAt.get(key);
            if (fa != null && System.currentTimeMillis() - fa < FAIL_RETRY_MS) {
                continue;   // 刚失败过，先别反复重跑
            }
            todo.add(g);
        }
        if (todo.isEmpty()) {
            // 没有要合成的组：这时才让美颜队列工作，避免它先起 worker 把自动合成挤掉。
            try { BeautyAuto.tick(ctx); } catch (Throwable ignored) { }
            lastSigAt = System.currentTimeMillis();
            return;
        }

        // 合成会写文件，美颜也会写文件：beginBatch() 内部会先拿「美颜不在处理中」的独占许可。
        // 拿不到就等它当前这张处理完，避免两边同时写同一目录。

        int batch = 0;
        int done = 0, fail = 0;
        try {
            batch = beginBatch(todo.size(), "HDR 自动合成 · 今天");
            if (batch == 0) {
                log("自动合成未启动：已有批次或美颜长时间占用");
                return;
            }
            for (List<Rw2Exif> g : todo) {
                String key = HdrState.fingerprint(g);
                try {
                    log("当天组命中（" + g.size() + " 张 · " + g.get(0).dateTime + "）→ 自动合成");
                    String rr = doMerge(ctx, st, g, false);
                    boolean ok = rr != null && rr.startsWith("完成");
                    if (!ok) {
                        fail++;
                        failAt.put(key, System.currentTimeMillis());
                    } else {
                        done++;
                        failAt.remove(key);
                    }
                } catch (Throwable t) {
                    fail++;
                    failAt.put(key, System.currentTimeMillis());
                    log("组处理失败: " + t);
                }
                finishBatchItem(batch);
                // 一组跑完再看下一组，避免同时算多组把内存顶爆
            }
        } finally {
            // endBatch() 会释放美颜独占许可；只有真正开始过批次才需要收尾。
            if (batch != 0) {
                String msg = "自动合成结束：成功 " + done + " 组" + (fail > 0 ? "，失败 " + fail + " 组" : "");
                endBatch(batch, msg);
            }
            lastSigAt = System.currentTimeMillis();
        }
    }

    private static void lastVerbosELog(int n) {
        long now = System.currentTimeMillis();
        if (now - lastVerboseLogAt > 2000) {
            lastVerboseLogAt = now;
            log("素材有变化（" + n + " 个），等 1.5 秒稳定后再处理");
        }
    }

    private static final java.text.SimpleDateFormat EXIF_FMT =
            new java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss");

    /** 两个 EXIF 时间串相差是否在 sec 秒内（解析失败返回 false，宁可不合也不乱合） */
    private static boolean withinSeconds(String a, String b, int sec) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        try {
            long ta = EXIF_FMT.parse(a).getTime();
            long tb = EXIF_FMT.parse(b).getTime();
            return Math.abs(ta - tb) <= sec * 1000L;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 组内序号是否连续 */
    private static boolean continuous(List<Rw2Exif> g) {
        for (int i = 1; i < g.size(); i++) {
            if (g.get(i).sequence != g.get(i - 1).sequence + 1) return false;
        }
        return true;
    }

    /**
     * 这一组是不是「今天拍的」。
     * 以 EXIF DateTimeOriginal 为准（松下文件传到手机后这个字段还在），
     * 读不到才退回第一张文件的落盘时间。
     */
    private static boolean isTodayGroup(List<Rw2Exif> g) {
        if (g == null || g.isEmpty() || g.get(0) == null) return false;
        long t = 0;
        try {
            if (g.get(0).dateTime != null && !g.get(0).dateTime.isEmpty()) {
                t = EXIF_FMT.parse(g.get(0).dateTime).getTime();
            }
        } catch (Throwable ignored) { }
        if (t <= 0) {
            try { t = new File(g.get(0).path).lastModified(); } catch (Throwable ignored) { }
        }
        if (t <= 0) return false;
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        long start = c.getTimeInMillis();
        long end = start + 24L * 60 * 60 * 1000;
        return t >= start && t < end;
    }

    // =================================================================
    // 扫描 / 分组
    // =================================================================

    private static final Object scanLock = new Object();

    private static List<File> scan() {
        List<File> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root == null) return out;
            for (String c : CANDIDATES) {
                File d = new File(root, c);
                if (d.isDirectory()) collect(d, out, seen, 0);
            }
        } catch (Throwable t) {
            log("扫描异常: " + t);
        }
        // v76：记录每个目录扫到多少可解析文件，用于排查「照片到底放哪了」
        try {
            lastScanCount = out.size();
            StringBuilder sb = new StringBuilder("共 " + out.size() + " 个文件");
            for (String c : CANDIDATES) {
                File d = new File(Environment.getExternalStorageDirectory(), c);
                int n = 0;
                if (d.isDirectory()) {
                    for (File f : out) {
                        String pp = f.getAbsolutePath();
                        if (pp.startsWith(d.getAbsolutePath() + "/")) n++;
                    }
                }
                if (n > 0) sb.append("\n  ").append(c).append(": ").append(n);
            }
            lastScanDiag = sb.toString();
        } catch (Throwable ignored) { }
        return out;
    }

    private static void collect(File dir, List<File> out, Set<String> seen, int depth) {
        if (depth > 4) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) { collect(f, out, seen, depth + 1); continue; }
            String raw = f.getName();
            String n = raw.toUpperCase();
            if (!n.endsWith(".RW2") && !n.endsWith(".JPG") && !n.endsWith(".JPEG")) continue;
            // v66：排除本 App 自己产出的派生文件 —— 之前这里把 "-美化.jpg" / "-HDR.jpg"
            // 也当成「相机传进来的新照片」，导致自动美化一开始工作，同一目录就多出
            // 一个 JPG，把 HDR 的分组/签名搅乱 → 新拍的一组认不出来。
            if (raw.startsWith(".")) continue;
            String lower = raw.toLowerCase();
            if (lower.contains("-美化") || lower.contains("-hdr")
                    || lower.contains("_thumb") || lower.contains(".trashed")) continue;
            String key;
            try { key = f.getCanonicalPath(); } catch (Throwable t) { key = f.getAbsolutePath(); }
            if (seen.add(key)) out.add(f);
        }
    }

    /** 去掉扩展名的文件名（P1090530.JPG -> P1090530） */
    private static String baseName(String n) {
        if (n == null) return "";
        int i = n.lastIndexOf('.');
        return (i > 0 ? n.substring(0, i) : n).toLowerCase();
    }

    /** 路径 + 大小 + mtime 的签名，用来判断「这一批传完了没有」 */
    private static String signature(List<File> files) {
        StringBuilder sb = new StringBuilder();
        for (File f : files) {
            sb.append(f.getAbsolutePath()).append(':').append(f.length())
              .append(':').append(f.lastModified()).append(';');
        }
        return sb.toString();
    }

    // =================================================================
    // fix2：会话基线（App 打开以来新增）
    // =================================================================

    /** 文件路径键：canonical 优先（同一文件可能被写成 /sdcard/... 或 /storage/emulated/0/...） */
    private static String pathKey(String path) {
        if (path == null) return "";
        try { return new File(path).getCanonicalPath(); } catch (Throwable t) { return path; }
    }

    /** 首次扫描时把当时已存在的文件路径记成基线（进程内只记一次） */
    private static void captureBaseline(List<File> files) {
        int n = 0;
        synchronized (baselinePaths) {
            baselinePaths.clear();
            if (files != null) {
                final long recentCut = System.currentTimeMillis() - 20 * 60 * 1000L;
                for (File f : files) {
                    if (f == null) continue;
                    // v68：只把「20 分钟以前的旧照片」当历史。
                    // 之前把所有已存在文件都记进基线，导致用户本地放进去的
                    // 拍摄素材（启动前就在）永远不算新组 —— 表现为「根本搜不到」。
                    try { if (f.lastModified() > recentCut) continue; } catch (Throwable ignored) { }
                    String k = pathKey(f.getAbsolutePath());
                    if (!k.isEmpty()) baselinePaths.add(k);
                }
            }
            n = baselinePaths.size();
        }
        baselineCount = n;
        baselineAt = System.currentTimeMillis();
        baselineCaptured = true;
        log("会话基线：首次扫描时已存在 " + n + " 个文件 —— 这些历史照片不显示、不自动合成；"
                + "之后新传进来的文件才会出现在「实时合成」里");
    }

    /** 这个路径是不是「App 打开前就有」的基线文件 */
    private static boolean isBaseline(String path) {
        String k = pathKey(path);
        synchronized (baselinePaths) {
            return baselinePaths.contains(k);
        }
    }

    /**
     * 一组里只要有 1 个文件不在基线里，就算「本次新增组」。
     * 反过来：全部成员都是基线文件 → 历史组，UI 不显示、自动合成也不跑。
     */
    private static boolean isNewGroup(List<Rw2Exif> g) {
        if (g == null || g.isEmpty()) return false;
        loadSeen();
        for (Rw2Exif e : g) {
            if (e == null) continue;
            // v77：只要有一个文件「以前没见过」就是新组 —— 与 mtime 无关。
            if (!seenPaths.contains(pathKey(e.path))) return true;
        }
        return false;
    }

    /** 本次新增素材数（不在基线里的文件数） */
    private static int countNewFiles(List<File> files) {
        if (files == null) return 0;
        int n = 0;
        for (File f : files) {
            if (f == null) continue;
            if (!isBaseline(f.getAbsolutePath())) n++;
        }
        return n;
    }

    /** 缓存条目 */
    private static final class Cache {
        long size;
        long mtime;
        Rw2Exif e;
    }

    /**
     * 读 EXIF（带缓存）。
     *
     * 之前每轮把 ~50 个文件的头部 1MB 全读一遍（50MB IO / 8 秒），
     * 现在只在文件大小或 mtime 变了才重新解析。
     */
    private static Rw2Exif exif(File f) {
        synchronized (scanLock) {
            long size, mtime;
            try { size = f.length(); mtime = f.lastModified(); }
            catch (Throwable t) { return Rw2Exif.read(f); }
            String key = f.getAbsolutePath();
            Cache c = exifCache.get(key);
            if (c != null && c.size == size && c.mtime == mtime && c.e != null) return c.e;
            Rw2Exif e = Rw2Exif.read(f);
            e.path = key;
            e.name = f.getName();
            Cache nc = new Cache();
            nc.size = size; nc.mtime = mtime; nc.e = e;
            exifCache.put(key, nc);
            // 缓存别无限涨：先清掉不存在的，再按最早写入淘汰到 400 条以内
            if (exifCache.size() > 400) {
                List<String> kill = new ArrayList<>();
                for (Map.Entry<String, Cache> en : exifCache.entrySet()) {
                    if (!new File(en.getKey()).exists()) kill.add(en.getKey());
                }
                for (String k : kill) exifCache.remove(k);
                if (exifCache.size() > 400) {
                    java.util.Iterator<String> it = exifCache.keySet().iterator();
                    while (it.hasNext() && exifCache.size() > 400) {
                        it.next();
                        it.remove();
                    }
                }
            }
            return e;
        }
    }

    private static List<List<Rw2Exif>> group(List<File> files) {
        List<Rw2Exif> items = new ArrayList<>();
        for (File f : files) {
            try {
                Rw2Exif e = exif(f);
                if (e == null) continue;
                items.add(e);
            } catch (Throwable ignored) { }
        }

        // 同一张照片可能同时传了 RW2 + JPG（同一个序号）：先按「时间+序号」去重，
        // 优先保留 RAW（画质更好）。不去重的话 seq1,seq1,seq2,seq2 会打断「序号+1」的连续性，
        // 整组识别不出来。
        Collections.sort(items, new Comparator<Rw2Exif>() {
            @Override public int compare(Rw2Exif a, Rw2Exif b) {
                int c = a.dateTime.compareTo(b.dateTime);
                if (c != 0) return c;
                c = Integer.compare(a.sequence, b.sequence);
                if (c != 0) return c;
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        List<Rw2Exif> uniq = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            Rw2Exif e = items.get(i);
            boolean drop = false;
            if (i + 1 < items.size()) {
                Rw2Exif nx = items.get(i + 1);
                // v74：只把「同一个文件名换了后缀」（P1090530.JPG + P1090530.RW2）当重复。
                // 包围曝光的三个帧经常 EXIF 时间戳完全相同（实测 P1090530/31/32 都是 13:49:52、
                // 且没有 ExposureBias），以前按时间+序号去重会把三帧错杀成一张。
                String ea = baseName(e.name), na = baseName(nx.name);
                if (ea.equals(na) && !e.name.equalsIgnoreCase(nx.name)) {
                    // v78：同一张照片的 JPG + RW2 只留一份（优先 RAW）。
                    // 排序是 dateTime → sequence → name，".jpg" 排在 ".rw2" 前面，
                    // 所以这里 e 通常是 JPG、nx 是 RW2。旧代码只在「e 是 RAW」时丢，
                    // 于是 JPG 也被留住 → 序号变成 1,1,2,2,3,3 → 连号断裂 → 整组识别不出来
                    // （用户 5 张 AEB + RAW/JPG 双份的真实场景）。
                    boolean eRaw = e.name.toLowerCase().endsWith(".rw2");
                    if (!eRaw) drop = true;              // 丢 JPG，留 RAW
                    else drop = true;                    // 顺序反过来（已见过同名）也只留一份
                }
            }
            if (!drop) uniq.add(e);
        }

        List<List<Rw2Exif>> groups = new ArrayList<>();
        List<Rw2Exif> cur = new ArrayList<>();
        for (Rw2Exif e : uniq) {
            // v69：只有「明确标了非 AEB」才跳过。经相机传输后的 JPG 常常读不到 MakerNote
            //      （burstMode = -1），老逻辑会因此把所有文件都扔掉 → 列表永远空、刷新也没用。
            if (e.burstMode != -1 && !e.isAeb()) { cur = new ArrayList<>(); continue; }
            if (cur.isEmpty()) { cur.add(e); continue; }
            Rw2Exif prev = cur.get(cur.size() - 1);
            boolean seqOk = prev.sequence + 1 == e.sequence
                    // v69：JPG 包围曝光常没有序号（都读成 0），此时退化为按时间判同组
                    || (prev.sequence == 0 && e.sequence == 0);
            // 同一组的判定：
            //   · 序号必须 +1
            //   · 拍摄时间允许相差几秒 —— 相机只传 JPG 时，AEB 每一帧的
            //     DateTimeOriginal 会各自差 1~2 秒（如 22:33:04 / 22:33:06 / 22:33:06），
            //     老代码用 equals 会把一组拆成 1 张 + 2 张，全被「≥3 张」过滤掉，
            //     表现就是「JPG 新照片永远检测不到」。RW2 那组的时间戳恰好相同，掩盖了这个问题。
            //   · 有「开机后毫秒数」时再用它做二次确认：AEB 连拍两帧间隔通常 < 2 秒，
            //     这样不会把 6 秒内先后拍的两次不同包围曝光拼成一组。
            boolean sameExact = prev.dateTime.equals(e.dateTime);
            boolean within6 = withinSeconds(prev.dateTime, e.dateTime, 6);
            // 「开机后毫秒数」只用来给「时间不完全相等」的情况做确认：
            // 实测 RW2 同一组 5 张的第二帧在相机内部会被归到同一秒，但 0x0029 的
            // 计数会小幅回跳（P1090437=11604 → P1090438=11519），
            // 所以只要时间戳完全相同就必须合并，不能因为 mono 就切开（那会把 5 张切成 4 张）。
            boolean mono = true;
            if (prev.powerOnMs > 0 && e.powerOnMs > 0) {
                long dtMs = e.powerOnMs - prev.powerOnMs;
                mono = dtMs >= -1500 && dtMs <= 5000;
            }
            boolean sameAeb = sameExact || (within6 && mono);
            if (seqOk && sameAeb) cur.add(e);
            else { groups.add(cur); cur = new ArrayList<>(); cur.add(e); }
        }
        if (!cur.isEmpty()) groups.add(cur);

        List<List<Rw2Exif>> ok = new ArrayList<>();
        for (List<Rw2Exif> g : groups) if (g.size() >= 3) ok.add(g);
        return ok;
    }

    // =================================================================
    // 合成一组（自动 + 手动共用）
    // =================================================================

    /** 全局合成锁：自动合成和「合成所选」同时触发时串行，避免同一组写两遍 */
    private static final Object MERGE_LOCK = new Object();

    private static String doMerge(Context ctx, HdrState st, List<Rw2Exif> g, boolean manual) {
        synchronized (MERGE_LOCK) {
            return doMergeLocked(ctx, st, g, manual);
        }
    }

    private static String doMergeLocked(Context ctx, HdrState st, List<Rw2Exif> g, boolean manual) {
        if (g == null || g.isEmpty()) return "组为空";
        // v79：融合内核换成 HdrMertens（Mertens + 后处理），不再有「HDR 强度」档位参数

        String key = HdrState.fingerprint(g);
        File dir = new File(g.get(0).path).getParentFile();
        String outName = g.get(0).name.replaceAll("(?i)\\.(RW2|JPG|JPEG)$", "") + "-HDR.jpg";
        File guess = new File(dir, outName);
        boolean exist = guess.exists() && guess.length() > 1024 && !st.isOutputIgnored(guess);

        final double sCurve = st.getSCurve();
        final double unsharp = st.getUnsharp();
        final double anchorLow = st.getAnchorLow();
        final double detailStrength = st.getDetailStrength();
        final boolean force = manual || st.getForceRedo();
        final boolean dryRun = SafeDelete.isDryRun(ctx);
        // v0.8：职责分离 —— 合成页只做「包围曝光识别 + HDR 合成」。
        // 美颜 / 塑形搬到独立的「人像美化」页（BeautyPage），这里永远用全关参数，
        // 既不会被旧版本残留的开关设置污染，也不做任何脸部处理。
        final Portrait.Params portrait = new Portrait.Params();

        RunLog rg = RunLog.start(ctx, manual ? "merge_manual" : "merge");
        JSONObject params = new JSONObject();
        RunLog.p(params, "s_curve", sCurve);
        RunLog.p(params, "unsharp", unsharp);
        RunLog.p(params, "anchor_low", anchorLow);
        RunLog.p(params, "detail_strength", detailStrength);
        RunLog.p(params, "look", "T2-local-tmo");
        // 运动鬼影抑制的参数（跟内核默认值同源，日志里要能看出当次用了什么阈值）
        HdrGhost.Options ghost = new HdrGhost.Options();
        RunLog.p(params, "ghost_enabled", st.getGhost()>0);
        RunLog.p(params, "ghost_level", st.getGhost());
        RunLog.p(params, "quality", st.getQuality());
        RunLog.p(params, "rotation", st.getRotation());
        RunLog.p(params, "ghost_t0", ghost.t0);
        RunLog.p(params, "ghost_t1", ghost.t1);
        RunLog.p(params, "ghost_floor", ghost.floor);
        RunLog.p(params, "ghost_min_var", ghost.minVar);
        RunLog.p(params, "ghost_min_var_ratio", ghost.minVarRatio);
        RunLog.p(params, "ghost_radius", ghost.radius);
        RunLog.p(params, "shadow_lift", HdrLook.SHADOW_LIFT);
        RunLog.p(params, "shadow_range", HdrLook.SHADOW_RANGE);
        RunLog.p(params, "target_mean", HdrLook.TARGET_MEAN);
        RunLog.p(params, "knee", HdrLook.KNEE);
        RunLog.p(params, "out_side", OUT_SIDE);
        RunLog.p(params, "jpeg_quality", JPEG_QUALITY);
        RunLog.p(params, "manual", manual);
        RunLog.p(params, "force_redo", force);
        RunLog.p(params, "dry_run", dryRun);
        RunLog.p(params, "delete_switch", st.getDeleteOriginals());
        RunLog.p(params, "source_mode", st.getSourceMode());
        RunLog.p(params, "trigger", manual ? "ui_button" : "auto");
        // 人像优化参数全量入 run-log（任务书要求「RunLog 记录所有参数」）
        JSONObject pj = new JSONObject();
        RunLog.p(pj, "flash_on", portrait.flashOn);
        RunLog.p(pj, "flash_fill", portrait.flashFill);
        RunLog.p(pj, "flash_darken", portrait.flashDarken);
        RunLog.p(pj, "flash_radius", portrait.flashRadius);
        RunLog.p(pj, "beauty_on", portrait.beautyOn);
        RunLog.p(pj, "beauty_preset", portrait.preset);
        RunLog.p(pj, "beauty_preset_name", portrait.presetName());
        RunLog.p(pj, "beauty_total", portrait.total);
        JSONObject bj = new JSONObject();
        for (int i = 0; i < Portrait.PARAM_COUNT; i++) {
            RunLog.p(bj, Portrait.PARAM_NAMES[i] + "_" + i, portrait.v[i]);
        }
        RunLog.p(pj, "beauty_params", bj);
        RunLog.p(pj, "slim_on", portrait.slimOn);
        RunLog.p(pj, "slim_preset", portrait.slimPreset);
        RunLog.p(pj, "slim_preset_name", portrait.slimPresetName());
        RunLog.p(pj, "slim_semantics", "geometric warp; work-res displacement field, full-res band reverse sampling src(x-dx,y-dy)");
        RunLog.p(pj, "flash_semantics", "face=+EV frames boosted, bg=-EV frames boosted, weights only");
        RunLog.p(pj, "beauty_semantics", "skin-mask limited; smooth/whiten/even/eye/spot/contour");
        RunLog.p(params, "portrait", pj);
        rg.put("params", params);

        JSONObject grp = new JSONObject();
        RunLog.p(grp, "key", key);
        RunLog.p(grp, "count", g.size());
        RunLog.p(grp, "folder", dir == null ? "" : dir.getAbsolutePath());
        RunLog.p(grp, "date_time", g.get(0).dateTime);
        RunLog.p(grp, "orientation", g.get(0).orientation);
        JSONArray fa = new JSONArray();
        long totalBytes = 0;
        for (Rw2Exif e : g) {
            JSONObject f = new JSONObject();
            RunLog.p(f, "name", e.name);
            RunLog.p(f, "bytes", e.fileSize);
            RunLog.p(f, "ev", (double) e.ev);
            RunLog.p(f, "seq", e.sequence);
            RunLog.p(f, "burst_mode", e.burstMode);
            fa.put(f);
            totalBytes += e.fileSize;
        }
        RunLog.p(grp, "files", fa);
        RunLog.p(grp, "total_bytes", totalBytes);
        RunLog.p(grp, "fingerprint", HdrState.fingerprint(g));
        rg.put("group", grp);
        rg.put("baseline_output_existed", exist);

        // ① 指纹（手动 / force 时忽略）
        if (!force && st.isDone(key)) {
            log("跳过（已处理）");
            rg.put("skip_reason", "already_merged");
            rg.finish("skip", null);
            return "跳过（已处理）";
        }
        // ② 输出已存在（手动 / force 时忽略，改为出新文件，不覆盖旧的基准）
        if (!force && exist) {
            st.markDone(key);
            log("跳过（输出已存在）: " + outName);
            rg.put("skip_reason", "output_exists");
            rg.finish("skip", null);
            return "跳过（输出已存在）: " + outName;
        }

        log("开始合成 " + g.size() + " 张 → " + outName
                + "  look=T2(lift=" + HdrLook.SHADOW_LIFT + " range=" + HdrLook.SHADOW_RANGE
                + " mean=" + HdrLook.TARGET_MEAN + " knee=" + HdrLook.KNEE + ")"
                + "  S=" + sCurve + " USM=" + unsharp
                + " anchor_low=" + anchorLow + " detail=" + detailStrength
                + "  portrait=[" + portrait.summary() + "]"
                + "  dryRun=" + dryRun);
        long t0 = System.currentTimeMillis();
        mergeStartedAt = t0;
        uiMerging = true;
        uiProgress = 2;
        uiStage = "解码";
        uiMergingGroup = g.get(0).name.replaceAll("(?i)\\.(RW2|JPG|JPEG)$", "");
        notifyUi();

        String[] paths = new String[g.size()];
        for (int i = 0; i < g.size(); i++) paths[i] = g.get(i).path;

        int refIndex = st.reference(g);
        FullResMerger.Options options=st.options(false,false);
        FullResMerger.Stats stats = new FullResMerger.Stats();
        Bitmap res = null;
        final int n = g.size();
        // 每帧 EV：给模拟闪光分类亮帧/暗帧用（缺失/全 0 时人像侧自动退回亮度排名）
        final double[] evs = new double[n];
        for (int i = 0; i < n; i++) evs[i] = g.get(i).ev;
        try {
            res = FullResMerger.merge(paths, g.get(0).orientation, OUT_SIDE,
                    sCurve, unsharp, anchorLow, detailStrength, refIndex, true,
                    portrait, evs,
                    new FullResMerger.Progress() {
                        @Override public void onStep(String msg) {
                            try { stageFromMessage(msg, n); } catch (Throwable ignored) { }
                        }
                    }, stats, options);
            rg.mark("merge_call_ms");
            if (res == null) {
                log("合成返回 null");
                uiMerging = false; uiStage = ""; uiProgress = 0;
                notifyUi();
                rg.finish("error", "merge returned null");
                return "合成失败：解码为空";
            }
        } catch (Throwable t) {
            if (res != null) { try { res.recycle(); } catch (Throwable ignored) { } }
            uiMerging = false; uiStage = ""; uiProgress = 0;
            notifyUi();
            log("合成异常: " + t);
            rg.finish("error", String.valueOf(t));
            return "失败：" + t;
        }

        JSONObject fsj = new JSONObject();
        RunLog.p(fsj, "decode", stats.decodeMs);
        RunLog.p(fsj, "fuse", stats.fuseMs);
        RunLog.p(fsj, "upscale", stats.upscaleMs);
        RunLog.p(fsj, "detail", stats.detailMs);
        RunLog.p(fsj, "align", stats.alignMs);
        RunLog.p(fsj, "apply_s_curve", stats.sCurve);
        RunLog.p(fsj, "apply_unsharp", stats.unsharp);
        RunLog.p(fsj, "apply_anchor_low", stats.anchorLow);
        RunLog.p(fsj, "apply_detail_strength", stats.detailStrength);
        RunLog.p(fsj, "look", "T2-local-tmo");
        RunLog.p(fsj, "shadow_lift", HdrLook.SHADOW_LIFT);
        RunLog.p(fsj, "shadow_range", HdrLook.SHADOW_RANGE);
        RunLog.p(fsj, "target_mean", HdrLook.TARGET_MEAN);
        RunLog.p(fsj, "knee", HdrLook.KNEE);
        RunLog.p(fsj, "portrait", stats.portraitMs);
        RunLog.p(fsj, "slim", stats.slimMs);
        rg.put("fusion_stages_ms", fsj);

        // ---- 人像优化结果（v0.6）----
        // 没检测到人脸时不报错、不改图，日志明确写「未检测到人脸，已跳过人像优化」。
        JSONObject pt = new JSONObject();
        RunLog.p(pt, "enabled", portrait.anyOn());
        RunLog.p(pt, "faces", stats.faces);
        RunLog.p(pt, "flash_applied", stats.flashApplied);
        RunLog.p(pt, "beauty_applied", stats.beautyApplied);
        RunLog.p(pt, "slim_applied", stats.slimApplied);
        RunLog.p(pt, "slim_ms", stats.slimMs);
        RunLog.p(pt, "slim_detail", stats.slimLog == null ? "" : stats.slimLog);
        RunLog.p(pt, "analyze_ms", stats.portraitMs);
        RunLog.p(pt, "detail", stats.portraitLog);
        if (portrait.anyOn() && stats.faces == 0) {
            RunLog.p(pt, "skip_reason", "no_face");
        }
        rg.put("portrait", pt);
        if (stats.portraitLog != null && stats.portraitLog.length() > 0) {
            log("人像：" + stats.portraitLog);
        }
        if (portrait.slimOn) {
            log("瘦脸：" + (stats.slimApplied ? "已应用 " : "未应用 ")
                    + Portrait.Params.fromState(st).slimPresetName()
                    + " " + stats.slimMs + "ms  " + (stats.slimLog == null ? "" : stats.slimLog));
        }

        JSONObject align = new JSONObject();
        RunLog.p(align, "enabled", stats.aligned);
        RunLog.p(align, "ref_index", stats.refIndex);
        RunLog.p(align, "ref_name", g.get(Math.min(stats.refIndex, g.size() - 1)).name);
        RunLog.p(align, "work_w", stats.workW);
        RunLog.p(align, "work_h", stats.workH);
        RunLog.p(align, "work_side", Math.max(stats.workW,stats.workH));
        RunLog.p(align, "align_ms", stats.alignMs);
        RunLog.p(align, "detail_base", "files[ref_index] (aligned reference frame)");
        rg.put("align", align);

        JSONArray shiftsArr = new JSONArray();
        if (stats.shifts != null) {
            for (int i = 0; i < g.size() && i < stats.shifts.length; i++) {
                JSONObject s = new JSONObject();
                RunLog.p(s, "name", g.get(i).name);
                RunLog.p(s, "ev", (double) g.get(i).ev);
                RunLog.p(s, "dy", stats.shifts[i][0]);
                RunLog.p(s, "dx", stats.shifts[i][1]);
                if (stats.shiftsOrig != null && i < stats.shiftsOrig.length) {
                    RunLog.p(s, "dy_orig", stats.shiftsOrig[i][0]);
                    RunLog.p(s, "dx_orig", stats.shiftsOrig[i][1]);
                }
                shiftsArr.put(s);
            }
        }
        rg.put("shifts", shiftsArr);
        if (stats.aligned) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < shiftsArr.length(); i++) {
                JSONObject s = shiftsArr.optJSONObject(i);
                if (s == null) continue;
                sb.append('[').append(s.optInt("dy_orig")).append(',').append(s.optInt("dx_orig")).append(']');
            }
            log("对齐完成 ref=" + stats.refIndex + "(" + align.optString("ref_name") + ")"
                    + " " + stats.alignMs + "ms  位移(原尺寸 dy,dx)=" + sb);
        }

        // ③ 写盘：MediaStore.insert() + 立刻登记 Uri/_ID
        uiStage = "编码";
        uiProgress = 96;
        notifyUi();
        OutputStore.Written w;
        try {
            w = OutputStore.writeJpeg(ctx, res, dir.getAbsolutePath(), outName, key, JPEG_QUALITY);
            if (!w.verified || w.bytes <= 0) throw new java.io.IOException("合成结果未通过校验，已保留原片");
            res.recycle();
            res = null;
            rg.mark("encode_ms");
        } catch (Throwable t) {
            if (res != null) { try { res.recycle(); } catch (Throwable ignored) { } }
            uiMerging = false; uiStage = ""; uiProgress = 0;
            notifyUi();
            log("写文件失败: " + t);
            rg.finish("error", "write: " + t);
            return "写文件失败：" + t;
        }

        JSONObject out = new JSONObject();
        RunLog.p(out, "name", w.name);
        RunLog.p(out, "path", w.absPath);
        RunLog.p(out, "uri", w.uri == null ? "" : w.uri.toString());
        RunLog.p(out, "id", w.id);
        RunLog.p(out, "bytes", w.bytes);
        RunLog.p(out, "media_store", w.mediaStore);
        RunLog.p(out, "registered", w.registered);
        RunLog.p(out, "relative_path", w.relativePath);
        RunLog.p(out, "width", stats.outW);
        RunLog.p(out, "height", stats.outH);
        rg.put("output", out);

        // ④ fix2：合成成功后，开关打开才真正删除「这一组传到手机里的源片」。
        //    相机机身里的原片不受影响；只按组内精确路径删，绝不扫目录。
        File committed = new File(w.absPath);
        JSONObject del = deleteSourceAfterSuccess(ctx, g, st.getDeleteOriginals() && committed.isFile() && committed.length()==w.bytes);
        rg.put("source_delete", del);

        st.rememberOutput(key, new File(w.absPath));
        st.markDone(key);
        // HDR 与人像联动仅在用户主动启用后运行。
        try { BeautyAuto.enqueueHdrOutput(ctx, w.absPath); } catch (Throwable t) { log("HDR 成片入队美颜失败: " + t); }
        // 「已合成」标记单独记一条事件，方便在 run-log 里核对哪些组已经处理过
        try {
            org.json.JSONObject ev = new org.json.JSONObject();
            RunLog.p(ev, "group_key", key);
            RunLog.p(ev, "out", w.absPath);
            RunLog.p(ev, "name", w.name);
            RunLog.p(ev, "count", g.size());
            RunLog.p(ev, "date_time", g.get(0).dateTime);
            org.json.JSONArray ns = new org.json.JSONArray();
            for (Rw2Exif e : g) ns.put(e.name);
            RunLog.p(ev, "files", ns);
            RunLog.p(ev, "mode", manual ? "manual" : "auto");
            RunLog.appendEvent(ctx, manual ? "hdr_merged_manual" : "hdr_merged_auto", ev);
        } catch (Throwable ignored) { }
        long cost = System.currentTimeMillis() - t0;
        String summary = "完成 " + stats.outW + "x" + stats.outH + " · " + (cost / 1000) + "s"
                + (char) 10 + w.name;
        log(summary.replace((char) 10, ' ')
                + " uri=" + (w.uri == null ? "null" : w.uri.toString())
                + " registered=" + w.registered + " bytes=" + w.bytes
                + " 用时 " + cost + "ms");

        uiMerging = false;
        uiStage = "";
        uiProgress = 100;
        uiMergingGroup = "";
        uiLastResult = "合成完成 " + stats.outW + "x" + stats.outH + " · " + (cost / 1000) + "s · " + w.name;
        uiLastResultAt = System.currentTimeMillis();
        uiLastOutPath = w.absPath == null ? "" : w.absPath;
        uiLastOutName = w.name == null ? "" : w.name;
        st.setLastResult(uiLastResult);
        st.setLastResultAt(uiLastResultAt);
        st.setLastOut(uiLastOutPath, uiLastOutName);
        notifyUi();
        rg.finish("ok", null);
        return summary;
    }

    /** 把 FullResMerger 的阶段文字换算成进度 + 中文阶段名（UI 用） */
    private static void stageFromMessage(String msg, int n) {
        if (msg == null) return;
        String m = msg.trim();
        if (m.startsWith("载入")) {
            int idx = Math.max(1, Math.min(n, parseIdx(m, n)));
            uiStage = "解码 " + idx + "/" + n;
            uiProgress = 3 + Math.min(22, 22 * idx / Math.max(1, n));
        } else if (m.startsWith("人像")) {
            // 找人脸 + 建遮罩（工作分辨率），在融合之前
            uiStage = "人像优化";
            uiProgress = Math.max(uiProgress, 26);
        } else if (m.startsWith("对齐")) {
            int idx = Math.max(1, Math.min(n, parseIdx(m, n)));
            uiStage = "对齐 " + idx + "/" + n;
            uiProgress = 26 + Math.min(20, 20 * idx / Math.max(1, n));
        } else if (m.startsWith("融合") || m.startsWith("权重") || m.startsWith("最低频")) {
            uiStage = "融合";
            uiProgress = Math.max(uiProgress, 30);
        } else if (m.startsWith("上采样")) {
            uiStage = "上采样";
            uiProgress = 48;
        } else if (m.startsWith("回贴")) {
            uiStage = "回贴";
            uiProgress = 55;
        } else if (m.startsWith("细节")) {
            int p = parsePct(m);
            uiStage = "回贴 " + p + "%";
            uiProgress = 55 + Math.min(40, p * 40 / 100);
        } else if (m.startsWith("模拟闪光")) {
            uiStage = "模拟闪光";
            uiProgress = Math.max(uiProgress, 32);
        } else if (m.startsWith("美颜")) {
            uiStage = "美颜";
            uiProgress = Math.max(uiProgress, 94);
        }
        notifyUi();
        // 后台通知也吃到组内进度：最多 1.2 秒刷一次，避免细节阶段把通知栏刷爆。
        try {
            if (batchActive) {
                long now = System.currentTimeMillis();
                if (now - batchNotiAt > 1200) {
                    batchNotiAt = now;
                    MergeNotify.update(appCtx, true, batchDone, batchTotal,
                            uiStage + (uiProgress > 0 ? " " + uiProgress + "%" : ""),
                            batchOverallPct());
                }
            }
        } catch (Throwable ignored) { }
    }

    private static int parseIdx(String m, int n) {
        try {
            int i = m.indexOf(' ');
            if (i < 0) return 1;
            String s = m.substring(i + 1);
            int slash = s.indexOf('/');
            if (slash > 0) s = s.substring(0, slash);
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return 1;
        }
    }

    private static int parsePct(String m) {
        try {
            int i = m.indexOf(' ');
            if (i < 0) return 0;
            String s = m.substring(i + 1).trim();
            int pct = s.indexOf('%');
            if (pct > 0) s = s.substring(0, pct);
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int pickReference(List<Rw2Exif> g) {
        int best = 0;
        double bd = Double.MAX_VALUE;
        for (int i = 0; i < g.size(); i++) {
            double d = Math.abs((double) g.get(i).ev);
            if (d < bd - 1e-6) { bd = d; best = i; }
        }
        return best;
    }

    // =================================================================
    // fix2：合成成功后删除手机里的源片（相机机身里的原片不动）
    // =================================================================

    /**
     * 只在「合成成功 && 开关打开」时执行。
     *
     * 删除对象 = 这一组自己的那几个源文件（组内 Rw2Exif.path 精确路径），
     * 绝不扫描目录批量删；白名单目录 / 文件名 / 体积校验都在
     * SafeDelete.deleteSourceGroup() 里，这里只负责编排 + 写 run-log。
     *
     * 返回的 JSON 塞进 merge 记录的 source_delete 字段（每个文件的路径、体积、
     * 结果、删除通道、uri、失败原因），另外单独追加一条 event=source_delete 的
     * JSONL，方便 adb pull 之后直接 grep 验收。
     */
    private static JSONObject deleteSourceAfterSuccess(Context ctx, List<Rw2Exif> g, boolean switchOn) {
        JSONObject o = new JSONObject();
        RunLog.p(o, "switch_on", switchOn);
        RunLog.p(o, "policy",
                "after_success_only;group_files_only;dir_whitelist;name_size_verify;mediastore_then_file");
        if (!switchOn) {
            RunLog.p(o, "executed", false);
            RunLog.p(o, "skip_reason", "switch_off");
            return o;
        }
        List<SafeDelete.SourceResult> rs;
        try {
            rs = SafeDelete.deleteSourceGroup(ctx, g);
        } catch (Throwable t) {
            RunLog.p(o, "executed", false);
            RunLog.p(o, "error", String.valueOf(t));
            log("删除手机源片异常: " + t);
            return o;
        }
        JSONArray files = new JSONArray();
        int ok = 0, skipped = 0, failed = 0;
        long freed = 0;
        StringBuilder sb = new StringBuilder();
        for (SafeDelete.SourceResult r : rs) {
            JSONObject f = new JSONObject();
            RunLog.p(f, "name", r.name);
            RunLog.p(f, "path", r.path);
            RunLog.p(f, "bytes", r.bytes);
            RunLog.p(f, "dir", r.dir);
            RunLog.p(f, "state", r.state);
            RunLog.p(f, "method", r.method);
            RunLog.p(f, "uri", r.uri);
            RunLog.p(f, "deleted_rows", r.deletedRows);
            RunLog.p(f, "reason", r.reason);
            files.put(f);
            if ("deleted".equals(r.state)) { ok++; freed += r.bytes; }
            else if ("skipped".equals(r.state)) skipped++;
            else failed++;
            if (sb.length() > 0) sb.append(',');
            sb.append(r.name).append('=').append(r.state);
        }
        RunLog.p(o, "executed", true);
        RunLog.p(o, "deleted", ok);
        RunLog.p(o, "skipped", skipped);
        RunLog.p(o, "failed", failed);
        RunLog.p(o, "freed_bytes", freed);
        RunLog.p(o, "files", files);
        log("删除手机源片：成功 " + ok + " / 跳过 " + skipped + " / 失败 " + failed
                + "（释放 " + (freed / 1024) + " KB）" + (sb.length() == 0 ? "" : "  " + sb));
        try { RunLog.appendEvent(ctx, "source_delete", o); } catch (Throwable ignored) { }
        return o;
    }

    // =================================================================
    // 给 UI 用的公开接口
    // =================================================================

    /** 手动扫描：只返回「本次新增」的组（和 UI 语义保持一致，历史组不返回） */
    /**
     * v73：手动选片用 —— 把所有能解析的照片都列出来（不分组、不过滤基线）。
     * 自动检测认不出来的旧照片，靠这个入口也能手动选来合成。
     */
    public static List<Rw2Exif> listPhotos(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        List<Rw2Exif> out = new ArrayList<>();
        try {
            for (File f : scan()) {
                try {
                    Rw2Exif e = exif(f);
                    if (e != null) out.add(e);
                } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            log("listPhotos 异常: " + t);
        }
        Collections.sort(out, new Comparator<Rw2Exif>() {
            @Override public int compare(Rw2Exif a, Rw2Exif b) {
                long ma = new File(a.path).lastModified();
                long mb = new File(b.path).lastModified();
                return Long.compare(mb, ma);
            }
        });
        if (out.size() > 40) return new ArrayList<>(out.subList(0, 40));
        return out;
    }

    public static List<List<Rw2Exif>> scanGroups(Context ctx) {
        List<List<Rw2Exif>> out = new ArrayList<>();
        try {
            List<List<Rw2Exif>> all = group(scan());
            for (List<Rw2Exif> g : all) {
                if (isNewGroup(g)) out.add(g);
            }
        } catch (Throwable t) {
            log("scanGroups 失败: " + t);
        }
        return out;
    }

    /**
     * 指定目录 + 时间窗识别包围曝光组（HdrPage 的「文件夹 / 日期」入口）。
     * 和 scanGroups 的区别：不套「本次会话新增」基线 —— 用户主动选某天/某个文件夹时，
     * 历史照片也必须能被识别出来。
     *
     * @param dirs   要扫描的目录；null/空 = 默认候选目录
     * @param fromMs 起始时间（毫秒，含）；<=0 不限
     * @param toMs   结束时间（毫秒，不含）；<=0 不限
     */
    public static List<List<Rw2Exif>> scanGroupsIn(Context ctx, List<File> dirs, long fromMs, long toMs) {
        return scanGroupsIn(ctx, dirs, fromMs, toMs, false);
    }

    /**
     * v0.5.32：按「拍摄时间（EXIF）」筛选版本，和自动合成的当天口径保持一致。
     * byExif=false 时仍按文件 mtime（旧行为）；true 时先全量分组，再按组内第一张的
     * DateTimeOriginal 过滤，读不到才退回 mtime。
     */
    public static List<List<Rw2Exif>> scanGroupsIn(Context ctx, List<File> dirs,
                                                   long fromMs, long toMs, boolean byExif) {
        List<List<Rw2Exif>> out = new ArrayList<>();
        try {
            if (ctx != null) appCtx = ctx.getApplicationContext();
            List<File> files = new ArrayList<>();
            if (dirs == null || dirs.isEmpty()) {
                files = scan();
            } else {
                Set<String> seen = new HashSet<>();
                for (File d : dirs) {
                    if (d != null && d.isDirectory()) collect(d, files, seen, 0);
                }
            }
            if (!byExif && (fromMs > 0 || toMs > 0)) {
                List<File> keep = new ArrayList<>();
                for (File f : files) {
                    long t;
                    try { t = f.lastModified(); } catch (Throwable th) { continue; }
                    if (fromMs > 0 && t < fromMs) continue;
                    if (toMs > 0 && t >= toMs) continue;
                    keep.add(f);
                }
                files = keep;
            }
            List<List<Rw2Exif>> groups = group(files);
            if (byExif && (fromMs > 0 || toMs > 0)) {
                for (List<Rw2Exif> g : groups) {
                    long t = groupTime(g);
                    if (t <= 0) continue;
                    if (fromMs > 0 && t < fromMs) continue;
                    if (toMs > 0 && t >= toMs) continue;
                    out.add(g);
                }
            } else {
                out = groups;
            }
        } catch (Throwable t) {
            log("scanGroupsIn 失败: " + t);
        }
        return out;
    }

    /** 组内第一张的拍摄时间；EXIF 读不到退回文件 mtime。 */
    public static long groupTime(List<Rw2Exif> g) {
        if (g == null || g.isEmpty() || g.get(0) == null) return 0;
        long t = 0;
        try {
            if (g.get(0).dateTime != null && !g.get(0).dateTime.isEmpty()) {
                t = EXIF_FMT.parse(g.get(0).dateTime).getTime();
            }
        } catch (Throwable ignored) { }
        if (t <= 0) {
            try { t = new File(g.get(0).path).lastModified(); } catch (Throwable ignored) { }
        }
        return t;
    }

    /** 对一批本地文件做包围曝光分组（「合成所选」/下载后按组合成用）。 */
    public static List<List<Rw2Exif>> groupFiles(Context ctx, List<File> files) {
        List<List<Rw2Exif>> out = new ArrayList<>();
        if (files == null || files.isEmpty()) return out;
        if (ctx != null) appCtx = ctx.getApplicationContext();
        try {
            out = group(files);
        } catch (Throwable t) {
            log("groupFiles 失败: " + t);
        }
        return out;
    }

    /** 把一批本地文件读成 Rw2Exif 列表（「合成所选」用）。同名 JPG/RW2 只留一份，优先 RAW。 */
    public static List<Rw2Exif> exifOf(Context ctx, List<File> files) {
        List<Rw2Exif> out = new ArrayList<>();
        if (files == null) return out;
        if (ctx != null) appCtx = ctx.getApplicationContext();
        java.util.LinkedHashMap<String, Rw2Exif> uniq = new java.util.LinkedHashMap<>();
        for (File f : files) {
            try {
                if (f == null || !f.isFile()) continue;
                Rw2Exif e = exif(f);
                if (e == null) continue;
                String key = baseName(f.getName());
                Rw2Exif old = uniq.get(key);
                if (old == null) {
                    uniq.put(key, e);
                } else {
                    // 同一张照片同时选了 JPG 和 RW2：留 RAW，避免把同一帧当两帧合成
                    boolean eRaw = e.name.toLowerCase().endsWith(".rw2");
                    boolean oRaw = old.name.toLowerCase().endsWith(".rw2");
                    if (eRaw && !oRaw) uniq.put(key, e);
                }
            } catch (Throwable ignored) { }
        }
        out.addAll(uniq.values());
        Collections.sort(out, new Comparator<Rw2Exif>() {
            @Override public int compare(Rw2Exif x, Rw2Exif y) {
                int c = Integer.compare(x.sequence, y.sequence);
                if (c != 0) return c;
                int d = x.dateTime.compareTo(y.dateTime);
                if (d != 0) return d;
                return x.name.compareToIgnoreCase(y.name);
            }
        });
        return out;
    }

    public static String describe(List<Rw2Exif> g) {
        StringBuilder ev = new StringBuilder();
        for (Rw2Exif e : g) ev.append(String.format("%+.0f ", e.ev));
        return g.size() + " 张 · EV " + ev.toString().trim() + " · " + g.get(0).dateTime;
    }

    public static String mergeNow(Context ctx, List<Rw2Exif> g) {
        try {
            if (g == null || g.isEmpty()) return "组为空";
            return doMerge(ctx, new HdrState(ctx), g, true);
        } catch (Throwable t) {
            return "失败：" + t;
        }
    }

    public static String tuningSummary(Context ctx) {
        HdrState st = new HdrState(ctx);
        return "S=" + st.getSCurve() + " USM=" + st.getUnsharp()
                + " outSide=" + OUT_SIDE
                + " dryRun=" + SafeDelete.isDryRun(ctx)
                + " 登记表=" + SafeDelete.ownedEntries(ctx).size() + " 条";
    }

    // ---------------- UI 状态 ----------------

    public static void addListener(UiListener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public static void removeListener(UiListener l) {
        if (l != null) listeners.remove(l);
    }

    private static void notifyUi() {
        for (UiListener l : listeners) {
            try { l.onHdrUiChanged(); } catch (Throwable ignored) { }
        }
    }

    /** 手动刷新（HdrPage「刷新」按钮） */
    public static void requestScan(Context ctx) {
        try {
            if (ctx != null) appCtx = ctx.getApplicationContext();
            if (appCtx == null) return;
            lastSig = null;          // 强制当成有变化，1.2 秒后重新走一遍稳定流程
            schedule(200);
        } catch (Throwable t) {
            log("requestScan 失败: " + t);
        }
    }

    public static List<List<Rw2Exif>> uiGroups() { return uiGroups; }
    public static int uiFileCount() { return uiFileCount; }
    /** 本次会话新增素材数（不在基线里的文件） */
    public static int uiNewFileCount() { return uiNewFileCount; }
    /** 被隐藏的历史组数（不进列表，只做状态/日志） */
    public static int uiOldGroupCount() { return uiOldGroupCount; }
    /** 会话基线（首次扫描时已存在的文件数） */
    public static int uiBaselineCount() { return baselineCount; }
    /** 会话基线建立时刻（进程内首次扫描） */
    public static long uiBaselineAt() { return baselineAt; }
    public static long uiLastScanAt() { return uiLastScanAt; }
    public static long uiWatchSince() { return uiWatchSince; }
    public static boolean uiIsMerging() { return uiMerging; }

    /** v72：给 UI 用的 HDR 强度设置（0 忠实 ←→ 100 暴力） */
    public static void setHdrStrength(int pct) { HdrLook.setStrength(pct); }

    /** v71：是不是包围曝光的其中一帧（这类原片交给 HDR 合成，美颜不要单独处理） */
    public static boolean isBracketFrame(File f) {
        try {
            Rw2Exif e = exif(f);
            return e != null && e.burstMode == Rw2Exif.BURST_AEB;
        } catch (Throwable t) {
            return false;
        }
    }

    /** v67：传输进行中（30 秒内有过传输进度） */
    private static volatile long transferUntilMs;
    public static boolean transferActive() {
        return System.currentTimeMillis() < transferUntilMs;
    }
    public static int uiProgress() { return uiProgress; }
    public static String uiStage() { return uiStage == null ? "" : uiStage; }
    public static String uiMergingGroup() { return uiMergingGroup == null ? "" : uiMergingGroup; }
    public static String uiLastResult() { return uiLastResult == null ? "" : uiLastResult; }
    public static long uiLastResultAt() { return uiLastResultAt; }
    public static String uiLastOutPath() { return uiLastOutPath == null ? "" : uiLastOutPath; }
    public static String uiLastOutName() { return uiLastOutName == null ? "" : uiLastOutName; }
    public static int uiWatchDirs() { return watchDirs; }
    public static void uiClearLastResult() { uiLastResult = ""; uiLastResultAt = 0; notifyUi(); }

    public static boolean isAutoMerge(Context ctx) {
        try { return new HdrState(ctx).getAutoMerge(); } catch (Throwable t) { return false; }
    }

    // =================================================================
    // v0.5.32：整批合成进度（自动合成 / 合成所选 / 合成全部共用）
    // =================================================================

    /** MainActivity.onResume 登记当前 Activity，合集中途切回前台也能立刻看到进度条。 */
    public static void setUiActivity(android.app.Activity a) {
        uiAct = new java.lang.ref.WeakReference<>(a);
        if (a != null && batchActive) {
            try { MergeHud.attach(a); } catch (Throwable ignored) { }
        }
    }

    public static android.app.Activity uiActivity() {
        java.lang.ref.WeakReference<android.app.Activity> r = uiAct;
        return r == null ? null : r.get();
    }

    /**
     * 开始一批合成。返回 token；后续 finishBatchItem/endBatch 必须带同一个 token，
     * 防止「后开始的批次」被「先开始的批次」的收尾误关。
     */
    public static int beginBatch(int total, String title) {
        // 已有批次在跑：不要覆盖它的 token/计数（调用方应提示“正在合成”）。
        synchronized (HdrBoot.class) {
            if (batchActive) return 0;
        }
        // 等美颜把「当前这一张」写完；最多等 2 分钟，避免异常卡死时永远开不了合成。
        long deadline = System.currentTimeMillis() + 120000L;
        while (!BeautyAuto.acquireMergeHold()) {
            if (System.currentTimeMillis() >= deadline) return 0;
            try {
                Thread.sleep(120L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return 0;
            }
        }
        int t;
        synchronized (HdrBoot.class) {
            if (batchActive) {
                BeautyAuto.releaseMergeHold();
                return 0;
            }
            batchToken++;
            t = batchToken;
            batchTotal = Math.max(1, total);
            batchDone = 0;
            batchTitle = title == null ? "HDR 合成" : title;
            batchLastResult = "";
            batchFinishedAt = 0;
            batchActive = true;
        }
        try { MergeHud.attach(uiActivity()); } catch (Throwable ignored) { }
        batchNotiAt = 0;
        try { MergeNotify.update(appCtx, true, 0, batchTotal, "准备合成…", 0); } catch (Throwable ignored) { }
        notifyUi();
        return t;
    }

    /** 一组结束（成功/失败都算），刷新总进度。 */
    public static void finishBatchItem(int token) {
        int done, total;
        synchronized (HdrBoot.class) {
            if (!batchActive || token != batchToken) return;
            batchDone = Math.min(batchTotal, batchDone + 1);
            done = batchDone;
            total = batchTotal;
        }
        try {
            MergeNotify.update(appCtx, true, done, total, "已完成 " + done + "/" + total + " 组",
                    batchOverallPct());
        } catch (Throwable ignored) { }
        notifyUi();
    }

    /** 整批结束：HUD 显示结果 2.6 秒，通知改成可自动消失的完成态。 */
    public static void endBatch(int token, String result) {
        int done, total;
        synchronized (HdrBoot.class) {
            if (!batchActive || token != batchToken) return;
            batchActive = false;
            batchDone = Math.min(batchTotal, batchDone);
            done = batchDone;
            total = batchTotal;
            batchLastResult = result == null ? "合成结束" : result;
            batchFinishedAt = System.currentTimeMillis();
        }
        // 先放行美颜，再更新完成通知；HDR 文件已经写完，不会再抢写盘。
        try { BeautyAuto.releaseMergeHold(); } catch (Throwable ignored) { }
        try { MergeNotify.update(appCtx, false, done, total, batchLastResult); } catch (Throwable ignored) { }
        // 批次结束后立刻给美颜队列一个启动机会：HDR 成片/下载照片的自动美颜
        // 在批次期间被暂停，不主动 tick 的话要等下一轮 8 秒扫描。
        try { BeautyAuto.tick(appCtx); } catch (Throwable ignored) { }
        notifyUi();
    }

    public static boolean batchActive() { return batchActive; }
    /** HUD 是否还占着底部空间（批次进行中，或刚结束的 2.8 秒结果展示期）。 */
    public static boolean hudVisible() {
        if (batchActive || uiMerging) return true;
        long t = batchFinishedAt;
        return t > 0 && System.currentTimeMillis() - t < 2800;
    }
    public static int batchTotal() { return batchTotal; }
    public static int batchDone() { return batchDone; }
    public static String batchTitle() { return batchTitle == null ? "HDR 合成" : batchTitle; }
    public static String batchLastResult() { return batchLastResult == null ? "" : batchLastResult; }
    public static long batchFinishedAt() { return batchFinishedAt; }

    /** 总进度 = 已完成组数 + 当前组内进度，再除以总组数。 */
    public static int batchOverallPct() {
        int total = Math.max(1, batchTotal);
        int done = Math.max(0, Math.min(batchDone, total));
        int cur = uiMerging ? Math.max(0, Math.min(100, uiProgress)) : 0;
        long pct = (done * 100L + cur) / total;
        return (int) Math.max(0, Math.min(100, pct));
    }

    public static void setAutoMerge(Context ctx, boolean v) {
        try { new HdrState(ctx).setAutoMerge(v); } catch (Throwable ignored) { }
        notifyUi();
    }

    private static void log(String msg) {
        try {
            android.util.Log.i(TAG, msg);
        } catch (Throwable ignored) { }
    }
}
