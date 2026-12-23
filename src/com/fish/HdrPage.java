package com.fish;

import com.fish.lumixhub.Diag;
import com.fish.lumixhub.M3;
import com.fish.lumixhub.M3Icon;
import com.fish.lumixhub.Ui;
import com.fish.lumixhub.UiDialog;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.fish.lumixhdr.EmbeddedJpeg;
import com.fish.lumixhdr.FullResMerger;
import com.fish.lumixhdr.HdrBoot;
import com.fish.lumixhdr.HdrMertens;
import com.fish.lumixhdr.HdrState;
import com.fish.lumixhdr.PyramidFusion;
import com.fish.lumixhdr.Rw2Exif;

/**
 * 「实时合成」独立页 —— HDR 多帧（包围曝光）合成工作台。
 *
 * <p>0.5.45 界面层改造：走 {@link Ui} / {@link UiDialog} / {@link M3} 设计系统，
 * 视觉方向是「纯黑专业工作台」：
 *   · 预览 / 结果画布用纯黑（{@link M3#SURFACE_CONTAINER_LOWEST}），只留 1dp 细描边；
 *   · 每组包围曝光用「状态点 + 一句话 + 语义徽标」表达识别结果 / 选中态 / 可合成性；
 *   · 合成参数（曲线 / 锐化 / 暗部锚定 / 细节回贴）用 {@link Ui.Slider}，
 *     日期口径用 {@link Ui.Segmented}，识别范围用 {@link Ui.Chip}；
 *   · 合成进度给阶段说明 + {@link Ui#progress}，失败给「重试」入口；
 *   · 宽屏（{@link Ui#wide}）左右双栏：左「预览 + 状态」，右「识别范围 + 组列表」；
 *     窄屏保持上下布局。
 *   · 系统浅色对话框（AlertDialog / DatePickerDialog）全部换成自绘暗色弹层。</p>
 *
 * <p>功能逻辑一概不动：字段名、public static 入口（open / openFree / openManual /
 * openAndMerge / isOpen / closePage / onActivityReady）、回调、线程模型、SharedPreferences
 * 键与「已合成」标记、日志标签、HDR 融合算法调用全部保持原样。</p>
 */
public final class HdrPage {

    /** v73：手动选片合成 —— 记住上一次选择，方便用当前强度重算 */
    private java.util.List<com.fish.lumixhdr.Rw2Exif> lastManualSel;


    private static final String TAG = "LumixHdr";

    private static HdrPage I;
    private static boolean wanted;
    /** 从图库编辑页进来时带的当前照片文件名：若属于某组则滚动+高亮 */
    private static String focusName;

    /** 缩略图缓存目录（files 下，别放 sdcard 免得被扫描/被用户删） */
    private static final String THUMB_DIR = "hdr_thumb";

    /** 宽屏双栏时左栏（预览）占的宽度比例 */
    private static final float PANE_LEFT = 0.44f;

    private final Activity a;
    private final float den;

    private FrameLayout root;
    private View barView;
    private LinearLayout bodyBox;
    private LinearLayout pageCol;
    private LinearLayout listBox;
    private ScrollView bodySc;
    /** 底部双进度 HUD 显示时给内容留出空间，避免挡住「手动合成/删除原片」开关 */
    private boolean hudInset;

    private TextView listenTxt;
    private TextView stateTxt;
    private TextView resultTxt;
    private TextView dirTxt, dateTxt, dateModeTxt;
    private TextView doneTv, mergeAllTv;

    /** 当前「文件夹 + 日期」识别出来的组（不再用 HdrBoot 的会话基线列表） */
    private final List<List<Rw2Exif>> viewGroups = new java.util.ArrayList<>();
    private File scanDir;
    private long dayFrom, dayTo;     // [from, to) 毫秒；0 表示不限
    private boolean dateByExif = true;
    private boolean scanning;
    private boolean rescanPending;
    private long lastAutoRescan;
    private String filterSig = "";

    /** 合成中的卡片引用（只更新它们，不重建列表，避免闪） */
    private ProgressBar activeBar;
    private TextView activeStage;
    private String listSig = "";
    /** fix2：代码里回拨 Switch 时不要触发 OnCheckedChangeListener */
    private boolean suppress;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, Bitmap> thumbCache = new HashMap<>();
    /** 预览大图缓存（预览 / 成片用，单独一份避免和 384px 列表缩略图混用） */
    private final Map<String, Bitmap> previewCache = new HashMap<>();
    private int rvId = -1;
    private boolean freeOpen;
    private boolean focusScrolled;
    /** 旋转重排进行中：防止 onRotated 递归重入 */
    private boolean rotating;

    // ---- 展示用状态（不改功能逻辑，只影响界面） ----
    /** 当前选中的组（指纹） */
    private String selKey = "";
    /** 上次合成失败的组（指纹 / 原因 / 组本身），用于给「重试」入口 */
    private String failKey = "";
    private String failMsg = "";
    private List<Rw2Exif> failGroup;
    /** 预览当前显示的是哪一张（换图才重新解码） */
    private String previewSig = "";
    private int trialTicket;
    private boolean trialBusy, trialAgain, motionView, comparing;
    private Bitmap trialImage, trialSource;
    private TextView trialLabel;
    private final Runnable trialRequest = this::computeTrial;
    private int workspaceSection;
    private View[] workspacePanels;
    private LinearLayout progressPanel;

    private ImageView previewIv;
    private TextView previewEmptyTv;
    private TextView previewTitle;
    private TextView previewSub;
    private TextView previewBadge;
    private TextView mergeSelBtn;
    private Ui.Dot mergeDot;
    private TextView mergeStageTv;
    private ProgressBar mergeBar;
    private TextView retryBtn;
    private Ui.Chip dirChip, dateChip;
    private Ui.Segmented dateSeg;
    /** 识别中的加载条（扫描线程跑的时候露出来） */
    private ProgressBar scanBar;
    /** 「合成后删除原片」的开关：对话框被点外部关掉时靠它把状态拨回去 */
    private Switch deleteSw;
    private Ui.Slider sCurveSlider, usmSlider, anchorSlider, detailSlider;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            try {
                if (root == null || root.getParent() == null) return;
                if (!freeOpen && !cameraPageAlive()) { Diag.log("hdr", "tick 自关：freeOpen=" + freeOpen + " cameraPageAlive=" + cameraPageAlive()); close(); return; }
                refreshUi();
                root.postDelayed(this, 600);
            } catch (Throwable ignored) { }
        }
    };

    private final HdrBoot.UiListener listener = new HdrBoot.UiListener() {
        @Override public void onHdrUiChanged() {
            ui.post(new Runnable() {
                @Override public void run() {
                    refreshUi();
                    // 有文件落盘 / 传输结束：按当前「文件夹+日期」自动重扫一次（2.5 秒防抖）
                    long now = System.currentTimeMillis();
                    if (!scanning && !HdrBoot.uiIsMerging() && !HdrBoot.batchActive()
                            && now - lastAutoRescan > 2500) {
                        lastAutoRescan = now;
                        rescan();
                    }
                }
            });
        }
    };

    private HdrPage(Activity act) {
        a = act;
        den = act.getResources().getDisplayMetrics().density;
        File base = android.os.Environment.getExternalStorageDirectory();
        scanDir = new File(base, "Pictures/LumixHub");
        try { dateByExif = new HdrState(act).getDateByExif(); } catch (Throwable ignored) { dateByExif = true; }
        setToday();
        new Thread(new Runnable() {
            @Override public void run() { pruneThumbCache(); }
        }, "HdrThumbPrune").start();
    }

    private void setToday() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        dayFrom = c.getTimeInMillis();
        dayTo = dayFrom + 24L * 60 * 60 * 1000;
    }

    private int dp(float v) { return (int) (v * den + 0.5f); }

    private int id(String name) {
        try { return a.getResources().getIdentifier(name, "id", a.getPackageName()); }
        catch (Throwable t) { return 0; }
    }

    private boolean cameraPageAlive() {
        if (rvId == -1) {
            rvId = id("camera_function_list");
            if (rvId == 0) rvId = -2;
        }
        if (rvId <= 0) return false;
        try {
            View v = a.findViewById(rvId);
            return v != null && v.isShown();
        } catch (Throwable t) { return false; }
    }

    private ViewGroup host() {
        try {
            View v = a.findViewById(android.R.id.content);
            if (v instanceof ViewGroup) return (ViewGroup) v;
        } catch (Throwable ignored) { }
        return (ViewGroup) a.getWindow().getDecorView();
    }

    // ================= 对外 =================

    public static void open(Activity act) {
        if (act == null) return;
        wanted = true;
        try {
            NativeRes.init(act);
            if (I != null && I.a == act && I.root != null && I.root.getParent() != null) {
                I.raise();
                return;
            }
            HdrPage p = new HdrPage(act);
            p.build();
            I = p;
            // 登记旋转重排：方向变了由本页自己按新方向重排（状态不清空）
            M3.setRotatable(p.root, new M3.Rotatable() {
                @Override public void onRotated() { p.rebuild(); }
            });
            p.raise();
            Diag.log("hdr", "open 成功 parent=" + (p.root != null && p.root.getParent() != null));
        } catch (Throwable t) {
            Diag.log("hdr", "open 失败：" + t);
            Log.e("HdrPage", "open failed", t);
            // 与 BeautyPage 同样的问题：只写日志 = 界面上「点了没反应」
            UiDialog.snack(act, "打不开 HDR 合成：" + t);
        }
    }

    /** 调试入口：相机没连、相机页不存在时也能打开（/sdcard/fish_hdr_ui） */
    public static void openFree(Activity act) {
        if (act == null) return;
        Diag.log("hdr", "openFree 进入");
        open(act);
        if (I != null) I.freeOpen = true;
        Diag.log("hdr", "openFree 结束 I=" + (I != null) + " freeOpen=" + (I != null && I.freeOpen)
                + " parent=" + (I != null && I.root != null && I.root.getParent() != null));
    }

    /**
     * 从图库「编辑」页打开：带一张当前照片。
     * 若这张照片属于某个识别出的包围曝光组，就滚动到该组并高亮描边。
     * （编辑页没有相机页宿主，所以这里必须是 freeOpen，否则 600ms 的 tick 会把自己关掉。）
     */
    public static void open(Activity act, String focusPath) {
        focusName = baseName(focusPath);
        open(act);
        if (I != null) {
            I.freeOpen = true;
            I.focusScrolled = false;
            I.refreshUi();
        }
    }

    /** 从本地相册点「HDR 合成」：打开手动选片，并预选这张照片/所在包围组。 */
    public static void openManual(Activity act, String focusPath) {
        focusName = baseName(focusPath);
        open(act);
        if (I != null) {
            I.freeOpen = true;
            I.openManualPicker();
        }
    }

    private static String baseName(String p) {
        if (p == null) return null;
        int i = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
        String n = i >= 0 ? p.substring(i + 1) : p;
        return n.isEmpty() ? null : n;
    }

    /**
     * 相册「合成所选」：直接调 HDR 合成引擎在后台合成，**不打开 HDR 页面**。
     * 先按包围曝光自动分组（多组各出一张），分不出组时把整批当作一组；
     * 进度用小浮层显示，完成后提示 + 刷新相册。
     */
    public static void openAndMerge(final Activity act, final java.util.List<String> paths) {
        if (act == null || paths == null || paths.size() < 2) return;
        if (HdrBoot.uiIsMerging() || HdrBoot.batchActive()) {
            UiDialog.snack(act, "正在合成，请稍等");
            return;
        }
        try {
            if (HdrBoot.uiActivity() == null) HdrBoot.setUiActivity(act);
        } catch (Throwable ignored) { }
        final Handler h = new Handler(Looper.getMainLooper());

        new Thread(new Runnable() {
            @Override public void run() {
                String result;
                int batchToken = 0;
                int done = 0, fail = 0;
                try {
                    List<File> fs = new java.util.ArrayList<>();
                    for (String s : paths) {
                        if (s == null || s.isEmpty()) continue;
                        File f = new File(s);
                        if (f.isFile()) fs.add(f);
                    }
                    // 按包围曝光分组；同一组出一张，避免把几组不同场景糊在一起
                    List<List<Rw2Exif>> groups = HdrBoot.groupFiles(act, fs);
                    if (groups == null) groups = new java.util.ArrayList<>();
                    java.util.Set<String> used = new java.util.HashSet<>();
                    for (List<Rw2Exif> g : groups) {
                        for (Rw2Exif e : g) if (e != null) used.add(e.path);
                    }
                    java.util.List<File> left = new java.util.ArrayList<>();
                    for (File f : fs) if (!used.contains(f.getAbsolutePath())) left.add(f);

                    List<List<Rw2Exif>> valid = new java.util.ArrayList<>();
                    for (List<Rw2Exif> g : groups) if (g != null && g.size() >= 2) valid.add(g);
                    boolean leftItem = left.size() >= 2;
                    int total = valid.size() + (leftItem ? 1 : 0);
                    if (total == 0) {
                        // 分不出组（EXIF 缺失等）：尊重用户选择，整批当成一组
                        List<Rw2Exif> g = HdrBoot.exifOf(act, fs);
                        if (g.size() < 2) {
                            result = "可识别的照片不足 2 张，没法合成（收到 " + fs.size()
                                    + " 个文件，EXIF 可读 " + g.size() + " 张）";
                        } else {
                            batchToken = HdrBoot.beginBatch(1, "HDR 合成 · 所选照片");
                            if (batchToken == 0) {
                                result = "已有合成在进行，请稍后再试";
                            } else {
                                String r = HdrBoot.mergeNow(act, g);
                                boolean ok = r != null && r.startsWith("完成");
                                if (ok) done++; else fail++;
                                HdrBoot.finishBatchItem(batchToken);
                                result = (ok ? "合成完成：1 组" : "合成失败：" + r);
                            }
                        }
                    } else {
                        batchToken = HdrBoot.beginBatch(total, "HDR 合成 · 所选照片");
                        if (batchToken == 0) {
                            result = "已有合成在进行，请稍后再试";
                        } else {
                            String last = "";
                            for (List<Rw2Exif> g : valid) {
                                String r = HdrBoot.mergeNow(act, g);
                                if (r != null && r.startsWith("完成")) { done++; last = r; }
                                else fail++;
                                HdrBoot.finishBatchItem(batchToken);
                            }
                            if (leftItem) {
                                List<Rw2Exif> g = HdrBoot.exifOf(act, left);
                                if (g.size() >= 2) {
                                    String r = HdrBoot.mergeNow(act, g);
                                    if (r != null && r.startsWith("完成")) { done++; last = r; }
                                    else fail++;
                                } else {
                                    fail++;
                                }
                                HdrBoot.finishBatchItem(batchToken);
                            }
                            result = "合成完成：" + done + " 组成功" + (fail > 0 ? "，" + fail + " 组失败" : "")
                                    + (last.isEmpty() ? "" : (char) 10 + last);
                        }
                    }
                } catch (Throwable t) {
                    result = "合成失败：" + t;
                }
                final String r = result;
                if (batchToken != 0) {
                    HdrBoot.endBatch(batchToken, String.valueOf(r).replace((char) 10, ' '));
                }
                h.post(new Runnable() {
                    @Override public void run() {
                        String oneLine = String.valueOf(r).replace((char) 10, ' ');
                        UiDialog.snack(act, oneLine);
                        try { com.fish.lumixhub.GalleryPage.refreshIfOpen(); } catch (Throwable ignored) { }
                        try { com.fish.lumixhub.MainActivity.refreshHome(); } catch (Throwable ignored) { }
                        if (I != null && isOpen()) I.refreshUi();
                    }
                });
            }
        }, "HdrMergeSelected").start();
    }

    public static void onActivityReady(Activity act) {
        if (wanted) open(act);
    }

    public static boolean isOpen() {
        return I != null && I.root != null && I.root.getParent() != null;
    }

    public static void closePage() {
        if (I != null) I.close();
    }

    // ================= 生命周期 =================

    private void raise() {
        try {
            HdrBoot.addListener(listener);
            ViewGroup h = host();
            if (root.getParent() == null) {
                h.addView(root, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                M3.enter(root);
            } else {
                root.bringToFront();
                M3.enter(root);
            }
            root.setVisibility(View.VISIBLE);
            applyInsets();
            root.post(new Runnable() {
                @Override public void run() { applyInsets(); }
            });
            refreshUi();
            root.removeCallbacks(tick);
            root.postDelayed(tick, 300);
            // 每次重新打开都按当前「文件夹 + 日期」再识别一次（跨天/换了下载目录也能看到新照片）
            root.post(new Runnable() {
                @Override public void run() { rescan(); }
            });
        } catch (Throwable ignored) { }
    }

    private void close() {
        clearTrial(); wanted = false;
        try {
            HdrBoot.removeListener(listener);
        } catch (Throwable ignored) { }
        final FrameLayout r = root;
        if (r == null) { I = null; return; }
        r.removeCallbacks(tick);
        root = null;
        M3.clearRotatable(r);
        // 退场动画 + 兜底摘除由 M3.exitAndRemove 负责（动画被 cancel 时也会把残留页面摘掉）
        M3.exitAndRemove(r);
        if (I != null && I.root == null) I = null;
    }

    /**
     * 让开状态栏 / 导航栏。
     *
     * 顶栏用 {@link Ui#appBar} 自带状态栏安全边距，这里只管内容区的底部：
     * 导航栏高度 + 双进度 HUD 占位（HUD 固定在内容底部，不让开就会挡住最后一行）。
     */
    private void applyInsets() {
        try {
            int b = 0;
            View d = a.getWindow().getDecorView();
            if (android.os.Build.VERSION.SDK_INT >= 30 && d != null) {
                android.view.WindowInsets wi = d.getRootWindowInsets();
                if (wi != null) b = wi.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom;
            }
            if (b <= 0) b = dimen("navigation_bar_height");

            // 关键：android.R.id.content 本身可能已经在导航栏上面。
            // 先看 root 在屏幕上的实际 y，再决定还要补多少 bottom padding —— 否则会算两遍。
            int[] loc = new int[2];
            try { root.getLocationOnScreen(loc); } catch (Throwable ignored) { }
            int rootH = root.getHeight() > 0 ? root.getHeight() : 0;
            int screenH = Ui.screenHeightPx(a);
            int bottomGap = rootH > 0 ? Math.max(0, screenH - (loc[1] + rootH)) : 0;
            int padBottom = Math.max(0, b - bottomGap);
            // 双进度 HUD 固定在内容底部：给页面预留 112dp，避免挡住最后一行内容
            int hudPad = HdrBoot.hudVisible() ? dp(112) : 0;
            // 整页内容（含左预览列与底部主按钮）一起让开导航栏 / HUD；
            // 只给 ScrollView 内 body 加会漏掉预览列和底部按钮，出现贴边截断。
            if (pageCol != null) {
                pageCol.setPadding(0, 0, 0, padBottom + hudPad);
            }
            if (bodyBox != null) {
                int pad = Ui.dp(a, Ui.wide(a) ? Ui.S6 : Ui.S4);
                bodyBox.setPadding(pad, Ui.dp(a, Ui.S2), pad, Ui.dp(a, Ui.S7));
            }
        } catch (Throwable ignored) { }
    }

    private int dimen(String name) {
        try {
            int i = a.getResources().getIdentifier(name, "dimen", "android");
            return i == 0 ? 0 : a.getResources().getDimensionPixelSize(i);
        } catch (Throwable t) { return 0; }
    }

    // ================= 布局 =================

    private void build() {
        root = new FrameLayout(a);
        root.setBackgroundColor(M3.BG);
        root.setClickable(true);
        root.setFocusable(true);
        buildContent();
    }

    /**
     * 只建内容（根视图已存在时复用它）。
     *
     * <p>旋转重排走这里：根视图本身不动（页面在 content 里的层级不变），
     * 只把里面的内容按新方向重建一次。</p>
     */
    private void buildContent() {
        if (root == null) return;
        LinearLayout col = Ui.vbox(a);
        pageCol = col;
        root.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        barView = buildBar();
        col.addView(barView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        clearTrial();
        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(true); sc.setVerticalScrollBarEnabled(false);
        sc.setOverScrollMode(View.OVER_SCROLL_NEVER); bodySc = sc;
        LinearLayout body = Ui.vbox(a); bodyBox = body;
        sc.addView(body, new ScrollView.LayoutParams(-1,-2));
        LinearLayout filters=buildFilterCard(), image=buildPreviewCol(), list=buildListSection();
        LinearLayout browser=Ui.vbox(a);
        browser.addView(filters); browser.addView(list,Ui.lpMargin(a,-1,-2,0,Ui.S2,0,0));
        workspacePanels=new View[]{browser,buildParamCard(),buildSettingsCard()};
        for (View panel:workspacePanels) body.addView(panel,Ui.lp(-1,-2));
        LinearLayout controls=Ui.vbox(a); controls.setBackgroundColor(M3.SURFACE);
        controls.addView(new Ui.Segmented(a,new String[]{"包围组","合成参数","设置"},workspaceSection,
                this::switchPanel).view,Ui.lpMargin(a,-1,-2,Ui.S3,Ui.S1,Ui.S3,Ui.S1));
        controls.addView(sc,Ui.lpWeight(-1,0,1f));
        progressPanel=buildMergeCard();progressPanel.setVisibility(View.GONE);
        controls.addView(progressPanel,Ui.lpMargin(a,-1,-2,Ui.S2,0,Ui.S2,Ui.S1));
        controls.addView(mergeSelBtn,Ui.lpMargin(a,-1,Ui.dp(a,Ui.TOUCH),Ui.S3,Ui.S1,Ui.S3,Ui.S3));
        if (Ui.sideMode(a)) col.addView(Ui.workbench(a,image,controls),Ui.lpWeight(-1,0,1f));
        else {
            col.addView(image,Ui.lpWeight(-1,0,1f));
            col.addView(controls,Ui.lpWeight(-1,0,1.26f));
        }
        switchPanel(workspaceSection);
        noBars(root);
        // 打开就按「文件夹 + 今天」识别一次（实际触发在 raise() 里，统一一处）
    }

    /**
     * 屏幕方向变了：就地按新方向重排，状态不清空。
     *
     * <p>只重建本页根视图里的内容，下层页面不受影响。合成跑在后台线程里，
     * 重排只换视图不会取消它 —— 进度来自 {@link HdrBoot} 的全局状态，
     * 重排后 {@link #refreshUi()} 会把进度条接回来。</p>
     */
    private void rebuild() {
        try {
            if (root == null || root.getParent() == null) return;
            if (rotating) return;
            if (root.isInLayout()) {
                // 布局过程中 addView 的 requestLayout() 会被吞掉，新子视图会停在 0×0
                root.post(new Runnable() {
                    @Override public void run() { rebuild(); }
                });
                return;
            }
            rotating = true;
            try {
                // 记下当前状态：滚动位置 + 四支参数滑杆
                final int scY = bodySc != null ? bodySc.getScrollY() : 0;
                final int scCurve = sCurveSlider != null ? sCurveSlider.value() : -1;
                final int usm = usmSlider != null ? usmSlider.value() : -1;
                final int anchor = anchorSlider != null ? anchorSlider.value() : -1;
                final int detail = detailSlider != null ? detailSlider.value() : -1;

                root.removeAllViews();
                buildContent();

                // 滑杆：buildParamCard 会按 HdrState 重建，这里用内存里的当前值再校一次
                if (sCurveSlider != null && scCurve >= 0) sCurveSlider.setValue(scCurve);
                if (usmSlider != null && usm >= 0) usmSlider.setValue(usm);
                if (anchorSlider != null && anchor >= 0) anchorSlider.setValue(anchor);
                if (detailSlider != null && detail >= 0) detailSlider.setValue(detail);

                // 列表 / 预览签名作废：强制下一帧重建（合成中的进度条也要跟着回来）
                listSig = "";
                previewSig = "";

                applyInsets();
                refreshUi();
                // 根视图高度要等下一帧布局才对，inset 补一次
                root.post(new Runnable() {
                    @Override public void run() { applyInsets(); }
                });

                if (bodySc != null && scY > 0) {
                    bodySc.post(new Runnable() {
                        @Override public void run() {
                            try {
                                if (bodySc != null) bodySc.scrollTo(0, scY);
                            } catch (Throwable ignored) { }
                        }
                    });
                }
                Diag.log("hdr", "旋转重排完成 横屏=" + Ui.landscape(a) + " 双栏=" + Ui.sideMode(a));
            } finally {
                rotating = false;
            }
        } catch (Throwable t) {
            Diag.log("hdr", "旋转重排失败：" + t);
        }
    }

    private View buildBar() {
        Ui.AppBar bar = Ui.appBar(a, "HDR 多帧合成", new Runnable() {
            @Override public void run() { close(); }
        });
        bar.addIcon(M3Icon.INFO, new View.OnClickListener() {
            @Override public void onClick(View v) { showHelp(); }
        });
        bar.addIcon(M3Icon.REFRESH, new View.OnClickListener() {
            @Override public void onClick(View v) {
                HdrBoot.requestScan(a);
                rescan();
            }
        });
        return bar.view;
    }

    /** 识别范围卡片：文件夹 / 日期筛选芯片 + 日期口径 + 已合成计数 + 合成全部 */
    private LinearLayout buildFilterCard() {
        LinearLayout card = Ui.card(a);

        LinearLayout head = Ui.hbox(a);
        Ui.Dot dot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        head.addView(dot, Ui.lpMargin(a, Ui.dp(a, 8), Ui.dp(a, 8), 0, 0, Ui.S2, 0));
        listenTxt = Ui.body(a, "正在按文件夹识别…");
        head.addView(listenTxt, new LinearLayout.LayoutParams(0, -2, 1f));
        card.addView(head);

        // 加载态：识别线程在跑时给一条不确定进度
        scanBar = Ui.progress(a, true);
        scanBar.setVisibility(View.GONE);
        card.addView(scanBar, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, Ui.S2, 0, 0));

        // 文件夹 / 日期：两个筛选芯片（横屏窄屏都能横向滚）
        dirChip = Ui.chip(a, "文件夹", true);
        dirChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickDir(); }
        });
        dateChip = Ui.chip(a, "日期", true);
        dateChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickDate(); }
        });
        dirTxt = dirChip;
        dateTxt = dateChip;
        card.addView(Ui.chipScroll(a, dirChip, dateChip),
                Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S3, 0, 0));

        // 日期口径：分段互斥（拍摄 / 下载）
        LinearLayout modeRow = Ui.hbox(a);
        dateModeTxt = Ui.caption(a, "识别口径");
        modeRow.addView(dateModeTxt, Ui.lpMargin(a, -2, -2, 0, 0, Ui.S3, 0));
        dateSeg = new Ui.Segmented(a, new String[]{"拍摄", "下载"},
                dateByExif ? 0 : 1, new Ui.OnSeg() {
            @Override public void onSelected(int index) {
                boolean byExif = index == 0;
                if (byExif == dateByExif) return;
                dateByExif = byExif;
                try { new HdrState(a).setDateByExif(dateByExif); } catch (Throwable ignored) { }
                updateFilterTexts();
                rescan();
            }
        });
        modeRow.addView(dateSeg.view, new LinearLayout.LayoutParams(0, -2, 1f));
        card.addView(modeRow, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        // 已合成计数 + 合成全部
        LinearLayout row = Ui.hbox(a);
        doneTv = Ui.caption(a, "");
        row.addView(doneTv, new LinearLayout.LayoutParams(0, -2, 1f));
        mergeAllTv = Ui.button(a, "合成全部", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { mergeAllRemaining(); }
        });
        row.addView(mergeAllTv, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        card.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        resultTxt = Ui.caption(a, "");
        card.addView(resultTxt, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        updateFilterTexts();
        return card;
    }

    /** 左栏：纯黑预览画布 + 选中组信息 + 合成状态（阶段 / 进度 / 重试） */
    private void switchPanel(int index) {
        workspaceSection=index;
        for(int i=0;i<workspacePanels.length;i++) workspacePanels[i].setVisibility(i==index?View.VISIBLE:View.GONE);
        bodySc.scrollTo(0,0);
    }
    private void clearTrial() {
        trialTicket++; trialAgain=false; comparing=false;
        ui.removeCallbacks(trialRequest);
        if ((trialImage!=null || trialSource!=null) && previewIv!=null) previewIv.setImageDrawable(null);
        if(trialImage!=null && !trialImage.isRecycled())trialImage.recycle();
        if(trialSource!=null && !trialSource.isRecycled())trialSource.recycle();
        trialImage=null;trialSource=null;
        if(trialLabel!=null) trialLabel.setVisibility(View.GONE);
    }
    private void displayTrial(Bitmap bitmap) {
        if(bitmap!=null && previewIv instanceof com.fish.lumixhub.ZoomImageView)
            ((com.fish.lumixhub.ZoomImageView)previewIv).setImageBitmapKeepZoom(bitmap);
    }
    private void editBracket() {
        List<Rw2Exif> g=selectedGroup();
        if(g==null || g.size()<2){UiDialog.snack(a,"先选择曝光组");return;}
        try {
            com.fish.lumixhdr.HdrRecipe source=new com.fish.lumixhdr.HdrRecipe(g,new HdrState(a));
            close(); com.fish.lumixhub.EditorPage.openBracket(a,source);
        } catch(Exception e){UiDialog.snack(a,e.getMessage());}
    }
    private void selectReference() {
        final List<Rw2Exif> g=selectedGroup();
        if(g==null || g.isEmpty()){UiDialog.snack(a,"先选择包围组");return;}
        HdrState state=new HdrState(a);
        String[] items=new String[g.size()+1]; items[0]="自动 · 最接近 0 EV";
        for(int i=0;i<g.size();i++) items[i+1]=(i==state.reference(g)?"✓  ":"")+g.get(i).name+String.format(java.util.Locale.US,"  %+.1f EV",(double)g.get(i).ev);
        UiDialog.scrollSheet(a,"基准帧",items,null,i -> {state.setReference(g,i-1);scheduleTrial();});
    }
    private void scheduleTrial() {
        trialTicket++; ui.removeCallbacks(trialRequest);
        if(root!=null)ui.postDelayed(trialRequest,250);
    }
    private void computeTrial() {
        if(root==null || HdrBoot.uiIsMerging() || HdrBoot.batchActive())return;
        if(trialBusy){trialAgain=true;return;}
        List<Rw2Exif> group=selectedGroup();
        if(group==null || group.size()<2){if(trialLabel!=null)trialLabel.setVisibility(View.GONE);return;}
        final List<Rw2Exif> g=new java.util.ArrayList<>(group);
        final int request=trialTicket;
        final HdrState state=new HdrState(a);
        final FullResMerger.Options opts=state.options(true,motionView);
        final int ref=state.reference(g);
        final double sc=state.getSCurve(),usm=state.getUnsharp(),anchor=state.getAnchorLow(),detail=state.getDetailStrength();
        trialBusy=true; trialLabel.setText("试算中…");trialLabel.setVisibility(View.VISIBLE);
        new Thread(() -> {
            Bitmap result=null,original=null;String error=null;
            try {
                String[] files=new String[g.size()];for(int i=0;i<files.length;i++) files[i]=g.get(i).path;
                original=EmbeddedJpeg.extractBitmap(new File(files[ref]),g.get(ref).orientation,1024);
                result=FullResMerger.merge(files,g.get(0).orientation,1024,sc,usm,anchor,detail,ref,true,null,null,null,null,opts);
            } catch(Throwable t){error=t.getMessage();}
            final Bitmap image=result,source=original;final String reason=error;
            ui.post(() -> {
                trialBusy=false;
                if(root!=null && request==trialTicket && image!=null) {
                    Bitmap previousImage=trialImage,previousSource=trialSource;
                    trialSource=source;trialImage=image;displayTrial(comparing?source:image);
                    if(previousImage!=null && previousImage!=image && !previousImage.isRecycled())previousImage.recycle();
                    if(previousSource!=null && previousSource!=source && !previousSource.isRecycled())previousSource.recycle();
                    trialLabel.setText((opts.showMotion?"运动标记 · ":"试算 · ")+g.get(ref).name);
                } else {
                    if(image!=null)image.recycle();if(source!=null)source.recycle();
                    if(root!=null && request==trialTicket) {trialLabel.setText("试算失败"); UiDialog.snack(a,"试算失败："+reason);}
                }
                if(trialAgain && root!=null){trialAgain=false;scheduleTrial();}
            });
        },"hdr-trial").start();
    }

    private LinearLayout buildPreviewCol() {
        LinearLayout col = Ui.vbox(a);
        int edge = Ui.dp(a, Ui.wide(a) ? Ui.S6 : Ui.S4);
        col.setPadding(edge, Ui.dp(a, Ui.S2), edge, 0);

        // 画布：纯黑（M3.SURFACE_CONTAINER_LOWEST）+ 1dp 细描边
        LinearLayout canvas = Ui.card(a, M3.SURFACE_CONTAINER_LOWEST, Ui.R_L, Ui.S2, M3.OUTLINE_VARIANT);
        FrameLayout frame = new FrameLayout(a);
        previewIv = new com.fish.lumixhub.ZoomImageView(a);
        frame.addView(previewIv, new FrameLayout.LayoutParams(-1, -1));
        previewEmptyTv = Ui.body(a, "还没有识别到包围曝光组\n可换文件夹 / 日期，或点下方「手动选片」");
        previewEmptyTv.setGravity(Gravity.CENTER);
        previewEmptyTv.setPadding(Ui.dp(a, Ui.S4), 0, Ui.dp(a, Ui.S4), 0);
        frame.addView(previewEmptyTv, new FrameLayout.LayoutParams(-1, -1));
        // 横屏双栏里预览只占左半边，给高一些；竖屏平板整宽堆叠给中等高度；手机竖屏最矮
        canvas.addView(frame,Ui.lpWeight(-1,0,1f));
        col.addView(canvas,Ui.lpWeight(-1,0,1f));
        trialLabel=Ui.num(a,"",12,M3.ON_SURFACE); trialLabel.setBackgroundColor(Ui.alpha(M3.BG,.7f));
        trialLabel.setPadding(dp(8),dp(4),dp(8),dp(4)); trialLabel.setVisibility(View.GONE);
        frame.addView(trialLabel,new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.START));
        TextView compare=actionBtn("按住对比",Ui.BTN_GHOST,null);
        compare.setOnTouchListener((v,e) -> {
            int action=e.getActionMasked();
            if(action==android.view.MotionEvent.ACTION_DOWN && trialSource!=null) {
                comparing=true; displayTrial(trialSource);
            } else if(action==android.view.MotionEvent.ACTION_UP || action==android.view.MotionEvent.ACTION_CANCEL) {
                comparing=false; if(trialImage!=null)displayTrial(trialImage);
            }
            return true;
        });
        col.addView(Ui.chipScroll(a,actionBtn("试算",Ui.BTN_SECONDARY,v -> scheduleTrial()),compare,
                actionBtn("手动选片",Ui.BTN_GHOST,v -> { try { openManualPicker(); } catch (Throwable t) { UiDialog.snack(a,"选图失败："+t); } }),
                actionBtn("继续调色",Ui.BTN_GHOST,v -> editBracket()),
                actionBtn("选基准帧",Ui.BTN_GHOST,v -> selectReference()),
                actionBtn("查看成片",Ui.BTN_GHOST,v -> { clearTrial(); previewSig=""; updatePreview(); }),
                Ui.helpBtn(a,"合成预览","拖动参数后自动试算，不写文件。长按对比查看基准帧。红色标记运动风险，不进入成片。\n\n快速：基准帧回贴。高质量：两端曝光补纹理。极致：从全部曝光按置信度选取细节。RW2 使用内嵌 JPEG，不是传感器 RAW。")));
        LinearLayout info = Ui.hbox(a);
        LinearLayout infoCol = Ui.vbox(a);
        previewTitle = Ui.h3(a, "未选中组");
        infoCol.addView(previewTitle, new LinearLayout.LayoutParams(-1, -2));
        previewSub = Ui.caption(a, "点组卡片查看预览");
        infoCol.addView(previewSub, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        info.addView(infoCol, new LinearLayout.LayoutParams(0, -2, 1f));
        previewBadge = Ui.badge(a, "—", Ui.TONE_NEUTRAL);
        info.addView(previewBadge, new LinearLayout.LayoutParams(-2, -2));
        col.addView(info, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        // 选中组的主动作（整页唯一的主操作；按钮内边距与专业编辑 / 人像美化操作条一致）
        mergeSelBtn = actionBtn("合成选中组", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { mergeGroup(selectedGroup()); }
        });

        return col;
    }

    /** 合成状态卡：状态点 + 一句话 + 进度条 + 重试入口 */
    private LinearLayout buildMergeCard() {
        LinearLayout card = Ui.card(a);

        LinearLayout head = Ui.hbox(a);
        mergeDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        head.addView(mergeDot, Ui.lpMargin(a, Ui.dp(a, 8), Ui.dp(a, 8), 0, 0, Ui.S2, 0));
        stateTxt = Ui.body(a, "空闲");
        head.addView(stateTxt, new LinearLayout.LayoutParams(0, -2, 1f));
        card.addView(head);

        mergeBar = Ui.progress(a, false);
        mergeBar.setMax(100);
        mergeBar.setProgress(0);
        card.addView(mergeBar, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, Ui.S2, 0, 0));

        mergeStageTv = Ui.caption(a, "选一组就能开始合成");
        card.addView(mergeStageTv, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        retryBtn = Ui.button(a, "重试合成", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { retryMerge(); }
        });
        retryBtn.setVisibility(View.GONE);
        card.addView(retryBtn, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S3, 0, 0));
        return card;
    }

    /** 组列表：分组标签 + 卡片容器 */
    private LinearLayout buildListSection() {
        LinearLayout box = Ui.vbox(a);
        box.addView(Ui.sectionTitle(a, "识别到的包围曝光组"));
        listBox = Ui.vbox(a);
        box.addView(listBox, new LinearLayout.LayoutParams(-1, -2));
        return box;
    }

    /** 右栏下半：合成参数 + 设置（分区标题统一走 Ui.sectionTitle，与人像美化 / 组列表一致） */
    private LinearLayout buildParamCol() {
        LinearLayout col = Ui.vbox(a);
        col.addView(Ui.sectionTitle(a, "合成参数"));
        col.addView(buildParamCard(), new LinearLayout.LayoutParams(-1, -2));
        col.addView(Ui.sectionTitle(a, "设置"));
        col.addView(buildSettingsCard(), new LinearLayout.LayoutParams(-1, -2));
        return col;
    }

    /** 操作条按钮：与专业编辑页 / 人像美化页底部操作条同一套内边距（S3 左右）。 */
    private TextView actionBtn(String s, int style, View.OnClickListener l) {
        TextView t = Ui.button(a, s, style, l);
        t.setPadding(Ui.dp(a, Ui.S3), 0, Ui.dp(a, Ui.S3), 0);
        return t;
    }

    /**
     * 合成参数：曲线 / 锐化 / 暗部锚定 / 细节回贴。
     * 范围与默认值都取自 {@link HdrState}（与融合内核里实际使用的参数同一份），
     * 只有用户拖动时才写回 SharedPreferences，不动算法逻辑。
     *
     * 0.5.54：这三个滑块以前是「死参数」—— 页面显示 S 曲线 30% / 锐化 60%，
     * 融合内核（HdrMertens）实际用的是 17% / 80%，拖了也不生效。
     * 现在内核直接读这三个值，默认值也改成内核实际生效的那一组
     * （{@link HdrMertens#DEFAULT_SCURVE} / {@link HdrMertens#DEFAULT_SHARPEN}），
     * 所以默认成片跟以前一模一样，但滑块是真参数了。
     */
    private LinearLayout buildParamCard() {
        final HdrState st = new HdrState(a);
        LinearLayout card = Ui.card(a);

        card.addView(Ui.label(a,"融合质量"));
        card.addView(new Ui.Segmented(a,new String[]{"快速","高质量","极致"},st.getQuality(),i -> {st.setQuality(i);scheduleTrial();}).view,Ui.lpMargin(a,-1,-2,0,Ui.S1,0,Ui.S2));
        card.addView(Ui.label(a,"运动去重影"));
        card.addView(new Ui.Segmented(a,new String[]{"关","弱","标准","强"},st.getGhost(),i -> {st.setGhost(i);scheduleTrial();}).view,Ui.lpMargin(a,-1,-2,0,Ui.S1,0,Ui.S1));
        card.addView(new Ui.SwitchRow(a,"显示运动区域",null,motionView,(b,v) -> {motionView=v;scheduleTrial();}).view);
        card.addView(new Ui.SwitchRow(a,"手持旋转校正","双重匹配检查 · 计算较慢",st.getRotation(),(b,v) -> {st.setRotation(v);scheduleTrial();}).view);
        sCurveSlider = new Ui.Slider(a, "S 曲线", "%", 0, 90, 1, pct(st.getSCurve()),
                new Ui.OnSlider() {
                    @Override public void onChanged(int value, boolean fromUser) {
                        if (!fromUser) return;
                        st.setSCurve(value / 100f);
                        scheduleTrial();
                    }
                });
        usmSlider = new Ui.Slider(a, "锐化 USM", "%", 0, 300, 1, pct(st.getUnsharp()),
                new Ui.OnSlider() {
                    @Override public void onChanged(int value, boolean fromUser) {
                        if (!fromUser) return;
                        st.setUnsharp(value / 100f);
                        scheduleTrial();
                    }
                });
        anchorSlider = new Ui.Slider(a, "暗部锚定", "%", 0, 100, 1, pct(st.getAnchorLow()),
                new Ui.OnSlider() {
                    @Override public void onChanged(int value, boolean fromUser) {
                        if (!fromUser) return;
                        st.setAnchorLow(value / 100f);
                        scheduleTrial();
                    }
                });
        detailSlider = new Ui.Slider(a, "细节回贴", "%", 0, 200, 1, pct(st.getDetailStrength()),
                new Ui.OnSlider() {
                    @Override public void onChanged(int value, boolean fromUser) {
                        if (!fromUser) return;
                        st.setDetailStrength(value / 100f);
                        scheduleTrial();
                    }
                });
        // 参数区随宽度变形：横屏这一栏在左栏（预览下面），可用宽度远大于 480dp，
        // 四根滑杆排两列；竖屏保持单列（本次只改横屏）。
        int availPx = Ui.sideMode(a) ? Ui.rightColumnWidth(a) : 0;
        card.addView(Ui.paramGrid(a, availPx,
                        sCurveSlider.view, usmSlider.view, anchorSlider.view, detailSlider.view),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        card.addView(Ui.caption(a, "试算不写入相册 · RW2 使用内嵌 JPEG"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        TextView reset = actionBtn("恢复默认配方", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) {
                st.setSCurve(HdrMertens.DEFAULT_SCURVE);
                st.setUnsharp(HdrMertens.DEFAULT_SHARPEN);
                st.setAnchorLow(PyramidFusion.DEFAULT_ANCHOR_LOW);
                st.setDetailStrength(FullResMerger.DEFAULT_DETAIL_STRENGTH);
                sCurveSlider.setValue(pct(HdrMertens.DEFAULT_SCURVE));
                usmSlider.setValue(pct(HdrMertens.DEFAULT_SHARPEN));
                anchorSlider.setValue(pct(PyramidFusion.DEFAULT_ANCHOR_LOW));
                detailSlider.setValue(pct(FullResMerger.DEFAULT_DETAIL_STRENGTH));
                scheduleTrial(); UiDialog.snack(a,"已恢复影调与锐化");
            }
        });
        card.addView(reset, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S3, 0, 0));
        return card;
    }

    /** 设置卡：自动合成 / 删除原片 / 手动选片 */
    private LinearLayout buildSettingsCard() {
        final HdrState st = new HdrState(a);
        LinearLayout card = Ui.card(a);

        // 0.5.31：自动合成恢复，但只处理「今天拍的」组；已合成的会写进 run-log，不会重复
        Ui.SwitchRow sw1 = new Ui.SwitchRow(a, "自动合成（只处理当天）",
                "传输完成后后台把今天拍的包围曝光组逐组合成；已合成的记在日志里，不重复",
                st.getAutoMerge(), new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                if (suppress) return;
                st.setAutoMerge(v);
                HdrBoot.setAutoMerge(a, v);
                if (v) HdrBoot.requestScan(a);
                refreshUi();
            }
        });
        card.addView(sw1.view, new LinearLayout.LayoutParams(-1, -2));

        final Ui.SwitchRow[] sw2Box = new Ui.SwitchRow[1];
        Ui.SwitchRow sw2 = new Ui.SwitchRow(a, "合成后删除手机里的原片",
                "合成成功后删除手机里这组源文件；相机机身里的原片不动",
                st.getDeleteOriginals(), new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                if (suppress) return;
                if (!v) {
                    st.setDeleteOriginals(false);
                    refreshUi();
                    return;
                }
                // fix2：打开开关时弹一次确认框，列出将要删除的文件名
                confirmDeleteSwitch(sw2Box[0].sw, st);
            }
        });
        sw2Box[0] = sw2;
        deleteSw = sw2.sw;
        card.addView(sw2.view, new LinearLayout.LayoutParams(-1, -2));

        card.addView(Ui.hairline(a), Ui.lpMargin(a, -1, Math.max(1, dp(1)), 0, Ui.S3, 0, Ui.S3));

        // 手动选片：一个大按钮 + 一个「重算上次」次按钮（不再出现两个「手动选择照片」）
        LinearLayout row = Ui.hbox(a);
        TextView pick = actionBtn("手动选择照片合成", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    openManualPicker();
                } catch (Throwable t) {
                    android.util.Log.e("FishHdrUi", "openManualPicker 失败", t);
                    UiDialog.snack(a, "选图失败：" + t);
                }
            }
        });
        row.addView(pick, new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f));

        TextView redo = actionBtn("重算上次", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    if (lastManualSel == null || lastManualSel.size() < 2) {
                        UiDialog.snack(a, "先手动选一次照片");
                        return;
                    }
                    runManualMerge(new java.util.ArrayList<>(lastManualSel));
                } catch (Throwable t) {
                    UiDialog.snack(a, "重算出错：" + t);
                }
            }
        });
        row.addView(redo, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), Ui.S2, 0, 0, 0));
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    /** 状态里显示的目录名：去掉 /storage/emulated/0/ 前缀，只留 Pictures/LumixHub 这种 */
    private String dirLabel() {
        if (scanDir == null) return "全部目录";
        String p = scanDir.getAbsolutePath();
        try {
            String root = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
            if (p.startsWith(root + "/")) return p.substring(root.length() + 1);
        } catch (Throwable ignored) { }
        return scanDir.getName();
    }

    private void updateFilterTexts() {
        if (dirTxt != null) dirTxt.setText("文件夹：" + dirLabel());
        if (dateTxt != null) {
            if (dayFrom <= 0 && dayTo <= 0) dateTxt.setText("日期：全部");
            else if (isToday()) dateTxt.setText("日期：今天");
            else {
                java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM-dd", java.util.Locale.US);
                dateTxt.setText("日期：" + f.format(new java.util.Date(dayFrom)));
            }
        }
    }

    private boolean isToday() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        return c.getTimeInMillis() == dayFrom;
    }

    /** 这一组是否已经有成片（输出文件存在或 HdrState 记过已合成）。 */
    private boolean isGroupDone(HdrState st, List<Rw2Exif> g) {
        if (g == null || g.isEmpty()) return true;
        try {
            if (st.isDone(HdrState.fingerprint(g))) return true;
        } catch (Throwable ignored) { }
        try {
            File dir = new File(g.get(0).path).getParentFile();
            String out = g.get(0).name.replaceAll("(?i)\\.(RW2|JPG|JPEG)$", "") + "-HDR.jpg";
            File f = dir == null ? null : new File(dir, out);
            return f != null && f.isFile() && f.length() > 1024 && !st.isOutputIgnored(f);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 同上，但自己建 HdrState（卡片里逐组判断用） */
    private boolean isGroupDone(List<Rw2Exif> g) {
        try {
            return isGroupDone(new HdrState(a), g);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 预览和跨页精修必须使用同一份经回读的文件；历史版本回退到首版。 */
    private String beautyTarget(List<Rw2Exif> g) {
        if (g == null || g.isEmpty()) return null;
        HdrState state = new HdrState(a);
        File output = state.outputFor(g);
        if (output != null) return output.getAbsolutePath();
        File dir = new File(g.get(0).path).getParentFile();
        if (dir == null) return null;
        String stem = g.get(0).name.replaceAll("(?i)\\.(RW2|JPG|JPEG)$", "");
        File original = new File(dir, stem + "-HDR.jpg");
        return original.isFile() && original.length() > 1024 && !state.isOutputIgnored(original)
                ? original.getAbsolutePath() : null;
    }

    /** 「合成全部」：只把当前识别结果里还没合成过的组交给批量合成。 */
    private void mergeAllRemaining() {
        if (HdrBoot.uiIsMerging() || HdrBoot.batchActive()) {
            UiDialog.snack(a, "正在合成，请稍等");
            return;
        }
        HdrState st = new HdrState(a);
        int remain = 0, done = 0;
        final java.util.List<String> paths = new java.util.ArrayList<>();
        for (List<Rw2Exif> g : viewGroups) {
            if (g == null || g.size() < 2) continue;
            if (isGroupDone(st, g)) { done++; continue; }
            remain++;
            for (Rw2Exif e : g) if (e != null && e.path != null) paths.add(e.path);
        }
        if (remain == 0) {
            UiDialog.snack(a, done > 0 ? "当前识别到的组都已合成过" : "没有可合成的组");
            return;
        }
        final int n = remain;
        UiDialog.confirm(a, "合成全部",
                "当前识别到 " + (done + remain) + " 组，其中 " + done + " 组已合成。\n"
                        + "要合成剩下的 " + n + " 组吗？已合成的会跳过。",
                "开始合成", new Runnable() {
                    @Override public void run() {
                        try { openAndMerge(a, paths); }
                        catch (Throwable t) { UiDialog.snack(a, "合成失败：" + t); }
                    }
                },
                "取消", null);
    }

    private void pickDir() {
        File root = android.os.Environment.getExternalStorageDirectory();
        final String[] labels = new String[]{
                "全部目录（Pictures / DCIM / Download 下的照片）",
                "Pictures/LumixHub（本 App 下载目录）",
                "DCIM/LumixHub",
                "Download/LumixHub",
                "DCIM/Camera（系统相机）",
                "Pictures（整个图片目录）",
                "选择其他文件夹…"
        };
        final File[] dirs = new File[]{
                null,
                new File(root, "Pictures/LumixHub"),
                new File(root, "DCIM/LumixHub"),
                new File(root, "Download/LumixHub"),
                new File(root, "DCIM/Camera"),
                new File(root, "Pictures"),
                null
        };
        UiDialog.sheet(a, "识别哪个文件夹", labels, null, new UiDialog.OnPick() {
            @Override public void onPicked(int which) {
                if (which == labels.length - 1) {
                    showDirBrowser(scanDir != null && scanDir.isDirectory()
                            ? scanDir : android.os.Environment.getExternalStorageDirectory());
                    return;
                }
                scanDir = dirs[which];
                updateFilterTexts();
                rescan();
            }
        });
    }

    /**
     * v0.5.32：内置目录浏览（选任意文件夹）。
     * 不用 ACTION_OPEN_DOCUMENT_TREE —— 那给的是 SAF Uri，而 HDR 扫描/合成全走 File 路径。
     */
    private void showDirBrowser(final File dir) {
        if (dir == null || !dir.isDirectory()) return;
        final File[] children = dir.listFiles(new java.io.FileFilter() {
            @Override public boolean accept(File f) {
                return f != null && f.isDirectory() && !f.getName().startsWith(".");
            }
        });
        java.util.List<File> subs = new java.util.ArrayList<>();
        if (children != null) {
            java.util.Arrays.sort(children, new java.util.Comparator<File>() {
                @Override public int compare(File x, File y) {
                    return x.getName().compareToIgnoreCase(y.getName());
                }
            });
            for (File f : children) {
                subs.add(f);
                if (subs.size() >= 200) break;
            }
        }
        final java.util.List<String> names = new java.util.ArrayList<>();
        final java.util.List<File> targets = new java.util.ArrayList<>();
        names.add("✓ 选这个文件夹");
        targets.add(null);
        File parent = dir.getParentFile();
        if (parent != null) {
            names.add("上一级");
            targets.add(parent);
        }
        for (File f : subs) {
            names.add(f.getName());
            targets.add(f);
        }

        String shown = dir.getAbsolutePath();
        try {
            String root = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
            if (shown.startsWith(root)) shown = "内部存储" + shown.substring(root.length());
        } catch (Throwable ignored) { }
        UiDialog.sheet(a, "选择文件夹（" + shown + "）", names.toArray(new String[0]), null,
                new UiDialog.OnPick() {
            @Override public void onPicked(int which) {
                File t = targets.get(which);
                if (t == null) {
                    scanDir = dir;
                    updateFilterTexts();
                    UiDialog.snack(a, "识别范围：" + dirLabel());
                    rescan();
                    return;
                }
                showDirBrowser(t);
            }
        });
    }

    private void pickDate() {
        final String[] items = new String[]{"今天", "选择日期…", "全部日期"};
        UiDialog.sheet(a, "识别哪一天", items, null, new UiDialog.OnPick() {
            @Override public void onPicked(int w) {
                if (w == 0) {
                    setToday();
                    updateFilterTexts();
                    rescan();
                } else if (w == 2) {
                    dayFrom = 0; dayTo = 0;
                    updateFilterTexts();
                    rescan();
                } else {
                    showDatePicker();
                }
            }
        });
    }

    /**
     * 自绘的暗色日期选择器（不用系统 DatePickerDialog —— 浅色系统弹窗在纯黑页面里很割裂）。
     * 年 / 月 / 日 三个步进器 + 确定。
     */
    private void showDatePicker() {
        try {
            final Dialog d = new Dialog(a);
            d.requestWindowFeature(Window.FEATURE_NO_TITLE);

            LinearLayout box = Ui.vbox(a);
            box.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGH, Ui.R_XL));
            int p = Ui.dp(a, Ui.S6);
            box.setPadding(p, p, p, Ui.dp(a, Ui.S5));

            box.addView(Ui.text(a, "选择日期", 18, M3.ON_SURFACE, true),
                    new LinearLayout.LayoutParams(-1, -2));

            final java.util.Calendar cal = java.util.Calendar.getInstance();
            if (dayFrom > 0) cal.setTimeInMillis(dayFrom);
            final int[] y = {cal.get(java.util.Calendar.YEAR)};
            final int[] mo = {cal.get(java.util.Calendar.MONTH) + 1};
            final int[] dd = {cal.get(java.util.Calendar.DAY_OF_MONTH)};

            box.addView(stepper("年", y, 2000, 2100, ""), Ui.lpMargin(a, -1, -2, 0, Ui.S5, 0, 0));
            box.addView(stepper("月", mo, 1, 12, " 月"), Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
            box.addView(stepper("日", dd, 1, 31, " 日"), Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

            LinearLayout row = Ui.hbox(a);
            row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            TextView cancel = Ui.button(a, "取消", Ui.BTN_TEXT, new View.OnClickListener() {
                @Override public void onClick(View v) { d.dismiss(); }
            });
            row.addView(cancel, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), 0, 0, Ui.S2, 0));
            TextView ok = Ui.button(a, "确定", Ui.BTN_PRIMARY, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    int day = Math.min(dd[0], daysInMonth(y[0], mo[0]));
                    java.util.Calendar cc = java.util.Calendar.getInstance();
                    cc.set(y[0], mo[0] - 1, day, 0, 0, 0);
                    cc.set(java.util.Calendar.MILLISECOND, 0);
                    dayFrom = cc.getTimeInMillis();
                    dayTo = dayFrom + 24L * 60 * 60 * 1000;
                    d.dismiss();
                    updateFilterTexts();
                    rescan();
                }
            });
            row.addView(ok, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
            box.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S5, 0, 0));

            d.setContentView(box);
            d.setCanceledOnTouchOutside(true);
            showCentered(d);
        } catch (Throwable ignored) { }
    }

    /** 步进器一行：[标签] … [−] [值] [+] */
    private View stepper(String label, final int[] val, final int min, final int max, final String suffix) {
        LinearLayout row = Ui.hbox(a);
        TextView name = Ui.body(a, label);
        row.addView(name, Ui.lpMargin(a, -2, -2, 0, 0, Ui.S3, 0));
        row.addView(new View(a), new LinearLayout.LayoutParams(0, -2, 1f));
        final TextView tv = Ui.num(a, val[0] + suffix, 16, M3.ON_SURFACE);
        FrameLayout minus = Ui.circleIconButton(a, M3Icon.MINUS, M3.ON_SURFACE, 40, new View.OnClickListener() {
            @Override public void onClick(View v) {
                val[0] = Math.max(min, val[0] - 1);
                tv.setText(val[0] + suffix);
            }
        });
        FrameLayout plus = Ui.circleIconButton(a, M3Icon.PLUS, M3.ON_SURFACE, 40, new View.OnClickListener() {
            @Override public void onClick(View v) {
                val[0] = Math.min(max, val[0] + 1);
                tv.setText(val[0] + suffix);
            }
        });
        row.addView(minus, new LinearLayout.LayoutParams(Ui.dp(a, 40), Ui.dp(a, 40)));
        row.addView(tv, Ui.lpMargin(a, -2, -2, Ui.S3, 0, Ui.S3, 0));
        row.addView(plus, new LinearLayout.LayoutParams(Ui.dp(a, 40), Ui.dp(a, 40)));
        return row;
    }

    private static int daysInMonth(int year, int month) {
        try {
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.set(year, month - 1, 1);
            return c.getActualMaximum(java.util.Calendar.DAY_OF_MONTH);
        } catch (Throwable t) {
            return 30;
        }
    }

    /** 按当前「文件夹 + 日期」重新识别包围曝光组 */
    private void rescan() {
        if (scanning) { rescanPending = true; return; }
        scanning = true;
        final File dir = scanDir;
        final long from = dayFrom, to = dayTo;
        if (listenTxt != null) listenTxt.setText("正在按文件夹识别…");
        new Thread(new Runnable() {
            @Override public void run() {
                final List<File> dirs = new java.util.ArrayList<>();
                if (dir != null) dirs.add(dir);
                final List<List<Rw2Exif>> gs = HdrBoot.scanGroupsIn(a, dirs, from, to, dateByExif);
                ui.post(new Runnable() {
                    @Override public void run() {
                        scanning = false;
                        viewGroups.clear();
                        if (gs != null) viewGroups.addAll(gs);
                        filterSig = from + ":" + to + ":" + (dir == null ? "*" : dir.getAbsolutePath())
                                + ":" + viewGroups.size();
                        listSig = "";   // 强制重建列表
                        refreshUi();
                        if (rescanPending) {
                            rescanPending = false;
                            rescan();
                        }
                    }
                });
            }
        }, "HdrFolderScan").start();
    }

    /**
     * fix2：「合成后删除手机里的原片」确认框。
     *
     * 打开开关前必须让用户看到到底会删哪些文件 —— 列出当前「本次新增」各组里的
     * 源文件名（这些就是合成成功后会从手机里删掉的），并写明相机里的不动。
     * 取消 / 点外部 / 返回 → 开关回拨到关，绝不默认打开。
     */
    private void confirmDeleteSwitch(final Switch sw, final HdrState st) {
        try {
            List<List<Rw2Exif>> gs = viewGroups;
            int n = 0;
            StringBuilder names = new StringBuilder();
            if (gs != null) {
                for (List<Rw2Exif> g : gs) {
                    if (g == null) continue;
                    for (Rw2Exif e : g) {
                        if (e == null) continue;
                        n++;
                        if (names.length() < 1500) {
                            if (names.length() > 0) names.append((char) 10);
                            names.append("· ").append(e.name).append("  (")
                                 .append(e.fileSize / 1024).append(" KB)");
                        }
                    }
                }
            }
            StringBuilder msg = new StringBuilder();
            if (n > 0) {
                msg.append("合成成功后，将从手机删除当前识别到的 ").append(n)
                   .append(" 个源文件：").append((char) 10).append(names);
            } else {
                msg.append("当前识别范围内还没有包围曝光组。");
                msg.append((char) 10)
                   .append("打开后，识别到的包围曝光组合成成功时会自动删除手机上的源文件。");
            }
            msg.append((char) 10).append((char) 10)
               .append("只删当前文件夹里这一组的文件；相机机身里的原片不受影响。");
            UiDialog.confirm(a, "删除手机里的原片？", msg.toString(),
                    "确认打开", new Runnable() {
                        @Override public void run() {
                            st.setDeleteOriginals(true);
                            refreshUi();
                        }
                    },
                    "取消", new Runnable() {
                        @Override public void run() {
                            setCheckedQuiet(sw, false);
                            st.setDeleteOriginals(false);
                        }
                    });
        } catch (Throwable t) {
            // 对话框都弹不出来时宁可保持关，也不默认打开真删
            setCheckedQuiet(sw, false);
            st.setDeleteOriginals(false);
        }
    }

    /** 代码里改 Switch 状态，不触发 onCheckedChanged 里的确认流程 */
    private void setCheckedQuiet(Switch sw, boolean v) {
        try {
            suppress = true;
            sw.setChecked(v);
        } catch (Throwable ignored) {
        } finally {
            suppress = false;
        }
    }

    // ================= 刷新 =================

    private void refreshUi() {
        if(progressPanel!=null)progressPanel.setVisibility(HdrBoot.uiIsMerging() || HdrBoot.batchActive() || (failMsg!=null && !failMsg.isEmpty()) ? View.VISIBLE : View.GONE);
        if (root == null) return;
        try {
            boolean merging = HdrBoot.uiIsMerging();
            boolean hud = HdrBoot.hudVisible();
            if (hud != hudInset) {
                hudInset = hud;
                applyInsets();
            }
            int groupCount = viewGroups.size();

            // 识别范围状态：文件夹 + 日期
            StringBuilder lh = new StringBuilder();
            lh.append(dirLabel());
            if (dayFrom > 0) {
                if (isToday()) lh.append(" · 今天");
                else {
                    java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM-dd", java.util.Locale.US);
                    lh.append(" · ").append(f.format(new java.util.Date(dayFrom)));
                }
            } else lh.append(" · 全部日期");
            lh.append(dateByExif ? "（按拍摄）" : "（按下载）");
            if (scanning) lh.append(" · 识别中…");
            else if (groupCount > 0) lh.append(" · 识别到 ").append(groupCount).append(" 组");
            else lh.append(" · 没识别到包围曝光组");
            if (listenTxt != null) listenTxt.setText(lh.toString());
            if (scanBar != null) scanBar.setVisibility(scanning ? View.VISIBLE : View.GONE);

            // 合成中 / 空闲
            if (merging) {
                String st = HdrBoot.uiStage();
                stateTxt.setText("合成中 " + (st.isEmpty() ? "" : "· " + st) + " "
                        + HdrBoot.uiProgress() + "%");
                stateTxt.setTextColor(M3.ON_SURFACE);
            } else if (HdrBoot.batchActive()) {
                int total = Math.max(1, HdrBoot.batchTotal());
                int done = Math.min(total, HdrBoot.batchDone());
                stateTxt.setText("批次 " + Math.min(total, done + 1) + "/" + total + " · 等待下一组");
                stateTxt.setTextColor(M3.ON_SURFACE);
            } else if (failMsg != null && !failMsg.isEmpty()) {
                stateTxt.setText("上次合成失败");
                stateTxt.setTextColor(M3.ERROR);
            } else {
                stateTxt.setText("空闲");
                stateTxt.setTextColor(M3.TEXT_3);
            }

            // 已合成 M/N + 「合成全部」按钮（只补剩下的组）
            int totalGroups = 0, doneGroups = 0;
            try {
                HdrState stDone = new HdrState(a);
                for (List<Rw2Exif> g : viewGroups) {
                    if (g == null || g.size() < 2) continue;
                    totalGroups++;
                    if (isGroupDone(stDone, g)) doneGroups++;
                }
            } catch (Throwable ignored) { }
            if (doneTv != null) {
                doneTv.setText(totalGroups == 0 ? "" :
                        ("已合成 " + doneGroups + "/" + totalGroups + " 组"));
            }
            if (mergeAllTv != null) {
                int remain = Math.max(0, totalGroups - doneGroups);
                mergeAllTv.setText(remain > 0 ? "合成全部（" + remain + "）" : "合成全部");
                mergeAllTv.setEnabled(remain > 0 && !merging && !HdrBoot.batchActive());
                mergeAllTv.setAlpha(mergeAllTv.isEnabled() ? 1f : 0.45f);
            }

            // 「合成后删除原片」：确认框被点外部关掉时开关会停在开，这里拨回真实值
            if (deleteSw != null) {
                try {
                    boolean want = new HdrState(a).getDeleteOriginals();
                    if (deleteSw.isChecked() != want) setCheckedQuiet(deleteSw, want);
                } catch (Throwable ignored) { }
            }

            // 组数 + 最近结果
            String last = HdrBoot.uiLastResult();
            if (last.isEmpty()) {
                HdrState st = new HdrState(a);
                last = st.getLastResult();
            }
            StringBuilder sb = new StringBuilder();
            if (groupCount > 0) {
                int files = 0;
                for (List<Rw2Exif> g : viewGroups) files += g == null ? 0 : g.size();
                sb.append("共 ").append(groupCount).append(" 组 · ").append(files).append(" 张素材");
            } else {
                sb.append("换个文件夹或日期试试，或点「手动选片」");
            }
            if (!last.isEmpty()) {
                sb.append((char) 10).append(last);
            }
            if (resultTxt != null) resultTxt.setText(sb.toString());

            // 列表：组 / 选中 / 「合成中的组」变化才重建
            StringBuilder sig = new StringBuilder();
            for (List<Rw2Exif> g : viewGroups) sig.append(HdrState.fingerprint(g)).append(',');
            sig.append("|").append(merging ? HdrBoot.uiMergingGroup() : "");
            sig.append("|sel=").append(selKey);
            sig.append("|fail=").append(failKey);
            String s = sig.toString();
            if (!s.equals(listSig)) {
                listSig = s;
                rebuildList(viewGroups);
            }
            // 合成进度：只更新引用，不重建
            if (merging && activeBar != null) {
                activeBar.setProgress(HdrBoot.uiProgress());
                if (activeStage != null) activeStage.setText("阶段：" + stageText());
            }
            updateMergeCard();
            updatePreview();
        } catch (Throwable ignored) { }
    }

    /** 强制下一帧重建列表（合成完成 / 失败后状态变了，签名不变也要刷新） */
    private void invalidateList() {
        listSig = "";
    }

    private String stageText() {
        String s = HdrBoot.uiStage();
        return (s == null || s.isEmpty()) ? "准备" : s;
    }

    /** 合成状态卡：状态点 + 一句话 + 进度 + 重试入口 */
    private void updateMergeCard() {
        if (mergeDot == null) return;
        try {
            boolean merging = HdrBoot.uiIsMerging();
            if (merging) {
                mergeDot.setTone(Ui.TONE_WARN);
                mergeBar.setVisibility(View.VISIBLE);
                mergeBar.setIndeterminate(false);
                mergeBar.setProgress(Math.max(0, Math.min(100, HdrBoot.uiProgress())));
                StringBuilder sb = new StringBuilder();
                sb.append("本组 ").append(HdrBoot.uiProgress()).append("%");
                if (HdrBoot.batchActive()) {
                    int total = Math.max(1, HdrBoot.batchTotal());
                    int done = Math.max(0, Math.min(total, HdrBoot.batchDone()));
                    sb.append(" · 批次 ").append(done).append("/").append(total).append(" 组");
                }
                mergeStageTv.setText(sb.toString());
                retryBtn.setVisibility(View.GONE);
            } else if (failMsg != null && !failMsg.isEmpty()) {
                mergeDot.setTone(Ui.TONE_ERR);
                mergeBar.setVisibility(View.GONE);
                mergeStageTv.setText(failMsg);
                retryBtn.setVisibility(View.VISIBLE);
            } else {
                mergeDot.setTone(Ui.TONE_NEUTRAL);
                mergeBar.setVisibility(View.GONE);
                String last = HdrBoot.uiLastResult();
                if (last.isEmpty()) {
                    try { last = new HdrState(a).getLastResult(); } catch (Throwable ignored) { }
                }
                mergeStageTv.setText(last.isEmpty() ? "选一组就能开始合成" : last);
                retryBtn.setVisibility(View.GONE);
            }
        } catch (Throwable ignored) { }
    }

    /** 预览区：选中组的信息 + 画布内容 */
    private void updatePreview() {
        if (previewTitle == null) return;
        try {
            List<Rw2Exif> g = selectedGroup();
            if (g == null || g.isEmpty()) {
                previewEmptyTv.setVisibility(View.VISIBLE);
                previewIv.setVisibility(View.GONE);
                previewTitle.setText("未选中组");
                previewSub.setText("点组卡片查看预览，或点「手动选片」");
                previewBadge.setVisibility(View.GONE);
                if (mergeSelBtn != null) {
                    mergeSelBtn.setEnabled(false);
                    mergeSelBtn.setAlpha(0.45f);
                    mergeSelBtn.setText("合成选中组");
                }
                clearTrial(); previewSig = "";
                return;
            }
            previewEmptyTv.setVisibility(View.GONE);
            previewIv.setVisibility(View.VISIBLE);
            String key = HdrState.fingerprint(g);
            previewTitle.setText("第 " + (indexOfGroup(key) + 1) + " 组 · " + g.size() + " 张");
            previewSub.setText(g.get(0).dateTime + " · " + g.get(0).name);
            boolean done = isGroupDone(g);
            boolean failed = key.equals(failKey) && failMsg != null && !failMsg.isEmpty();
            previewBadge.setVisibility(View.VISIBLE);
            if (failed) paintBadge(previewBadge, "失败", Ui.TONE_ERR);
            else if (done) paintBadge(previewBadge, "已合成", Ui.TONE_OK);
            else if (g.size() < 2) paintBadge(previewBadge, "不足 2 张", Ui.TONE_NEUTRAL);
            else paintBadge(previewBadge, "可合成", Ui.TONE_NEUTRAL);
            if (mergeSelBtn != null) {
                mergeSelBtn.setEnabled(g.size() >= 2 && !HdrBoot.uiIsMerging() && !HdrBoot.batchActive());
                mergeSelBtn.setAlpha(mergeSelBtn.isEnabled() ? 1f : 0.45f);
                mergeSelBtn.setText(done ? "重算选中组" : "合成选中组");
            }
            // 画布：有成片显示成片，否则显示 0EV 那一帧
            String outPath = beautyTarget(g);
            String sig = key + "|" + (outPath == null ? "-" : outPath);
            if (!sig.equals(previewSig)) {
                clearTrial(); previewSig = sig;
                previewIv.setImageDrawable(null);
                loadPreview(previewIv, g, key, outPath);
            }
        } catch (Throwable ignored) { }
    }

    /** 徽标换色（Ui.badge 的颜色在建的时候定死了，这里动态刷） */
    private void paintBadge(TextView tv, String s, int tone) {
        if (tv == null) return;
        int col = Ui.toneColor(tone);
        tv.setText(s);
        tv.setTextColor(col);
        GradientDrawable g = new GradientDrawable();
        g.setColor(Ui.alpha(col, 0.16f));
        g.setCornerRadius(Ui.dp(a, Ui.R_BTN));
        tv.setBackground(g);
    }

    private List<Rw2Exif> selectedGroup() {
        try {
            if (viewGroups == null || viewGroups.isEmpty()) return null;
            if (selKey != null && !selKey.isEmpty()) {
                for (List<Rw2Exif> g : viewGroups) {
                    if (g != null && !g.isEmpty() && HdrState.fingerprint(g).equals(selKey)) return g;
                }
            }
            for (List<Rw2Exif> g : viewGroups) {
                if (g != null && !g.isEmpty()) return g;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private int indexOfGroup(String key) {
        try {
            for (int i = 0; i < viewGroups.size(); i++) {
                List<Rw2Exif> g = viewGroups.get(i);
                if (g != null && !g.isEmpty() && HdrState.fingerprint(g).equals(key)) return i;
            }
        } catch (Throwable ignored) { }
        return 0;
    }

    /** 选中的组不见了（重新识别后）就落到第一组 */
    private void syncSelection() {
        try {
            if (viewGroups == null || viewGroups.isEmpty()) { selKey = ""; return; }
            for (List<Rw2Exif> g : viewGroups) {
                if (g != null && !g.isEmpty() && HdrState.fingerprint(g).equals(selKey)) return;
            }
            for (List<Rw2Exif> g : viewGroups) {
                if (g != null && !g.isEmpty()) { selKey = HdrState.fingerprint(g); return; }
            }
            selKey = "";
        } catch (Throwable ignored) { }
    }

    /** 点组卡片：选中它（预览跟着换） */
    private void selectGroup(String key) {
        if (key == null) return;
        if (key.equals(selKey)) { updatePreview(); return; }
        selKey = key;
        invalidateList();
        refreshUi();
    }

    private void rebuildList(List<List<Rw2Exif>> gs) {
        activeBar = null;
        activeStage = null;
        if (listBox == null) return;
        try {
            // 从图库编辑页进来：选中并滚动到当前照片所在的那组（只滚一次）
            int focusIdx = -1;
            if (!focusScrolled && focusName != null && gs != null) {
                for (int i = 0; i < gs.size(); i++) {
                    List<Rw2Exif> g = gs.get(i);
                    if (g == null || g.isEmpty()) continue;
                    if (groupHasFocus(g)) {
                        focusIdx = i;
                        focusScrolled = true;
                        selKey = HdrState.fingerprint(g);
                        break;
                    }
                }
            }
            syncSelection();
            listBox.removeAllViews();
            if (gs == null || gs.isEmpty()) {
                LinearLayout empty = Ui.empty(a, M3Icon.PHOTO, "本次还没有新的包围曝光组",
                        "把新拍的包围曝光传进来就会出现在这里", "换个识别范围", new View.OnClickListener() {
                    @Override public void onClick(View v) { pickDir(); }
                });
                // 右栏下部还要给固定主操作留位置：空态收紧上下留白，保证入口完整可见
                empty.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S4));
                listBox.addView(empty, new LinearLayout.LayoutParams(-1, -2));
                return;
            }
            for (int i = 0; i < gs.size(); i++) {
                View v = card(i + 1, gs.get(i));
                listBox.addView(v, new LinearLayout.LayoutParams(-1, -2));
                if (i == focusIdx) {
                    final View fv = v;
                    fv.post(new Runnable() {
                        @Override public void run() {
                            try {
                                if (bodySc != null) {
                                    bodySc.smoothScrollTo(0, Math.max(0, scrollOffsetTo(fv) - Ui.dp(a, Ui.S3)));
                                }
                            } catch (Throwable ignored) { }
                        }
                    });
                }
            }
        } catch (Throwable ignored) { }
    }

    /** 视图在滚动内容里的偏移（逐级累加 top） */
    private int scrollOffsetTo(View v) {
        int y = 0;
        try {
            View cur = v;
            int guard = 0;
            while (cur != null && cur != bodySc && guard++ < 32) {
                y += cur.getTop();
                ViewGroup p = (ViewGroup) cur.getParent();
                cur = p;
            }
        } catch (Throwable ignored) { }
        return y;
    }

    /** 一张组卡片：缩略图 + 状态点 + 一句话 + 语义徽标 + 动作 */
    private View card(int index, final List<Rw2Exif> g) {
        final String key = HdrState.fingerprint(g);
        boolean mergingThis = HdrBoot.uiIsMerging() && key.equals(mergingKeyOf(g));
        boolean selected = key.equals(selKey);
        boolean done = isGroupDone(g);
        boolean failed = key.equals(failKey) && failMsg != null && !failMsg.isEmpty();
        int shots = g == null ? 0 : g.size();

        int tone = Ui.TONE_NEUTRAL;
        String badge = "可合成";
        String sentence;
        if (mergingThis) {
            tone = Ui.TONE_WARN;
            badge = "合成中";
            sentence = "正在合成 · " + stageText();
        } else if (failed) {
            tone = Ui.TONE_ERR;
            badge = "失败";
            sentence = failMsg;
        } else if (done) {
            tone = Ui.TONE_OK;
            badge = "已合成";
            sentence = "成片已存在，可以重算或直接美化";
        } else if (shots < 2) {
            tone = Ui.TONE_NEUTRAL;
            badge = "不足 2 张";
            sentence = "只有 " + shots + " 张，凑不成包围曝光";
        } else {
            sentence = shots + " 张包围曝光已识别，可直接合成";
        }

        LinearLayout c = Ui.clickCard(a, M3.SURFACE_CONTAINER, Ui.R_L, Ui.S4,
                selected ? M3.PRIMARY : M3.OUTLINE_VARIANT, new View.OnClickListener() {
            @Override public void onClick(View v) { selectGroup(key); }
        });

        // 缩略图：该组 0EV 那张的内嵌 JPEG
        int thumb = Ui.dp(a, 72);
        FrameLayout thumbBox = new FrameLayout(a);
        thumbBox.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_LOWEST, Ui.R_S));
        ImageView iv = new ImageView(a);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbBox.addView(iv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        c.addView(thumbBox, new LinearLayout.LayoutParams(thumb, thumb));
        loadThumb(iv, g, key);

        // 右侧信息列
        LinearLayout info = Ui.vbox(a);
        c.addView(info, Ui.lpWeight(a, 0, -2, 1f, Ui.S3, 0, 0, 0));

        LinearLayout head = Ui.hbox(a);
        Ui.Dot dot = Ui.dot(a, tone, 8);
        head.addView(dot, Ui.lpMargin(a, Ui.dp(a, 8), Ui.dp(a, 8), 0, 0, Ui.S2, 0));
        TextView title = Ui.h3(a, "第 " + index + " 组 · " + shots + " 张");
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView badgeTv = Ui.badge(a, badge, tone);
        head.addView(badgeTv, new LinearLayout.LayoutParams(-2, -2));
        info.addView(head);

        StringBuilder ev = new StringBuilder();
        if (g != null) {
            for (Rw2Exif e : g) if (e != null) ev.append(String.format("%+.0f ", e.ev));
        }
        String evTxt = ev.toString().trim();
        TextView sub = Ui.caption(a, (evTxt.isEmpty() ? "" : "EV " + evTxt + " · ")
                + (g == null || g.isEmpty() ? "" : g.get(0).dateTime));
        Ui.oneLine(sub);
        info.addView(sub, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        TextView sentenceTv = Ui.caption(a, sentence);
        sentenceTv.setTextColor(tone == Ui.TONE_ERR ? M3.ERROR
                : (tone == Ui.TONE_OK ? M3.OK : M3.ON_SURFACE_VARIANT));
        info.addView(sentenceTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));

        if (mergingThis) {
            // 合成中：进度条 + 阶段
            ProgressBar bar = Ui.progress(a, false);
            bar.setMax(100);
            bar.setProgress(Math.max(0, Math.min(100, HdrBoot.uiProgress())));
            info.addView(bar, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, Ui.S3, 0, 0));
            TextView stage = Ui.caption(a, "阶段：" + stageText());
            info.addView(stage, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
            activeBar = bar;
            activeStage = stage;
        } else {
            LinearLayout btnRow = Ui.hbox(a);
            btnRow.addView(new View(a), new LinearLayout.LayoutParams(0, -2, 1f));

            final String beauty = beautyTarget(g);
            if (beauty != null) {
                TextView beautyBtn = Ui.button(a, "美化", Ui.BTN_GHOST, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        try { BeautyPage.open(a, beauty); } catch (Throwable ignored) { }
                    }
                });
                btnRow.addView(beautyBtn, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
                btnRow.addView(actionBtn("调色",Ui.BTN_GHOST,v -> {close();com.fish.lumixhub.EditorPage.open(a,beauty);}),Ui.lp(-2,Ui.dp(a,Ui.TOUCH)));
            }

            TextView go = Ui.button(a, failed ? "重试" : (done ? "重算" : "合成"),
                    Ui.BTN_SECONDARY, new View.OnClickListener() {
                @Override public void onClick(View v) { mergeGroup(g); }
            });
            btnRow.addView(go, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), Ui.S2, 0, 0, 0));
            info.addView(btnRow, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        }
        return c;
    }

    /** 合成一组：线程模型 / 批次令牌 / 融合调用与原来完全一致 */
    private void mergeGroup(final List<Rw2Exif> g) {
        if (g == null || g.isEmpty()) return;
        if (HdrBoot.uiIsMerging() || HdrBoot.batchActive()) {
            UiDialog.snack(a, "正在合成，请稍等");
            return;
        }
        failKey = "";
        failMsg = "";
        failGroup = null;
        invalidateList();
        refreshUi();
        new Thread(new Runnable() {
            @Override public void run() {
                int tok = HdrBoot.beginBatch(1, "HDR 合成 · 单组");
                final String r;
                if (tok == 0) {
                    r = "已有合成在进行，请稍后再试";
                } else {
                    r = HdrBoot.mergeNow(a, g);
                    HdrBoot.finishBatchItem(tok);
                    HdrBoot.endBatch(tok, r == null ? "合成结束"
                            : r.replace((char) 10, ' '));
                }
                final String one = r == null ? "合成结束" : r.replace((char) 10, ' ');
                ui.post(new Runnable() {
                    @Override public void run() {
                        boolean ok = r != null && (r.startsWith("完成") || r.startsWith("跳过"));
                        if (!ok) {
                            failKey = HdrState.fingerprint(g);
                            failMsg = one;
                            failGroup = g;
                        }
                        UiDialog.snack(a, one);
                        // 成片可能已落盘：相册与首页同步刷新
                        try { com.fish.lumixhub.GalleryPage.refreshIfOpen(); } catch (Throwable ignored) { }
                        try { com.fish.lumixhub.MainActivity.refreshHome(); } catch (Throwable ignored) { }
                        invalidateList();
                        refreshUi();
                    }
                });
            }
        }, "HdrMergeUi").start();
    }

    /** 状态卡上的「重试合成」：重跑刚才失败的那一组 */
    private void retryMerge() {
        List<Rw2Exif> g = failGroup;
        if (g == null || g.isEmpty()) {
            List<Rw2Exif> cur = selectedGroup();
            if (cur == null) { UiDialog.snack(a, "没有可重试的组"); return; }
            g = cur;
        }
        mergeGroup(g);
    }

    // ================= 手动选片 =================

    /** v74：图库网格选片（缩略图 + 点选），替代原来的一行行文件名 */
    private void openManualPicker() {
        // v75：列文件 + 解缩略图都很重，放后台线程，避免主线程卡死/被系统判 ANR 而闪退
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final java.util.List<com.fish.lumixhdr.Rw2Exif> all =
                            com.fish.lumixhdr.HdrBoot.listPhotos(a);
                    ui.post(new Runnable() {
                        @Override public void run() { showPickerDialog(all); }
                    });
                } catch (final Throwable t) {
                    android.util.Log.e("FishHdrUi", "listPhotos 失败", t);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            UiDialog.snack(a, "列照片失败：" + t);
                        }
                    });
                }
            }
        }, "HdrPickList").start();
    }

    private void showPickerDialog(final java.util.List<com.fish.lumixhdr.Rw2Exif> all) {
        try {
            if (all == null || all.size() < 2) {
                UiDialog.info(a, "扫描结果", "可合成照片只有 " + (all == null ? 0 : all.size()) + " 张\n\n"
                        + com.fish.lumixhdr.HdrBoot.lastScanDiag
                        + "\n\n如果这里没有你刚传的照片，说明 App 扫的目录和照片实际位置不一致。");
                return;
            }
            final boolean[] sel = new boolean[all.size()];
            final int cell = Ui.dp(a, 104);
            final int gap = Ui.dp(a, 6);

            LinearLayout box = Ui.vbox(a);
            box.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGH, Ui.R_XL));
            int p = Ui.dp(a, Ui.S4);
            box.setPadding(p, p, p, p);

            box.addView(Ui.text(a, "选择要合成的照片", 18, M3.ON_SURFACE, true),
                    new LinearLayout.LayoutParams(-1, -2));
            box.addView(Ui.caption(a, "点选要合成的照片（2~5 张）。自动搜不到的旧照片也能在这里选。"),
                    Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

            ScrollView sv = new ScrollView(a);
            sv.setVerticalScrollBarEnabled(false);
            GridLayout grid = new GridLayout(a);
            grid.setColumnCount(3);
            grid.setPadding(gap, gap, gap, gap);

            final ImageView[] cells = new ImageView[all.size()];
            final java.util.List<com.fish.lumixhdr.Rw2Exif> srcList = all;
            android.graphics.BitmapFactory.Options op = new android.graphics.BitmapFactory.Options();
            op.inJustDecodeBounds = true;
            for (int i = 0; i < all.size(); i++) {
                final int idx = i;
                com.fish.lumixhdr.Rw2Exif e = all.get(i);
                FrameLayout cellBox = new FrameLayout(a);
                GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
                glp.width = cell; glp.height = cell;
                glp.setMargins(gap / 2, gap / 2, gap / 2, gap / 2);
                cellBox.setLayoutParams(glp);

                ImageView iv = new ImageView(a);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_LOWEST, Ui.R_S));
                // v78：缩略图改后台解码（原来在 UI 线程逐张 decodeFile，80 张直接卡死）
                cellBox.addView(iv, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                cells[i] = iv;

                final TextView num = Ui.text(a, String.valueOf(i + 1), 10, M3.ON_SURFACE, true);
                num.setPadding(Ui.dp(a, 6), Ui.dp(a, 2), Ui.dp(a, 6), Ui.dp(a, 2));
                num.setBackgroundColor(0x99000000);
                FrameLayout.LayoutParams nlp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        android.view.Gravity.BOTTOM | android.view.Gravity.START);
                cellBox.addView(num, nlp);

                applyCellBorder(iv, false);
                cellBox.setClickable(true);
                cellBox.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        sel[idx] = !sel[idx];
                        applyCellBorder(cells[idx], sel[idx]);
                    }
                });
                grid.addView(cellBox);
            }
            sv.addView(grid);
            int rows = (all.size() + 2) / 3;
            int listH = Math.min(Ui.dp(a, 420), rows * (cell + gap) + gap);
            box.addView(sv, new LinearLayout.LayoutParams(-1, listH));

            // v79：去掉「HDR 强度」滑块 —— 融合内核换成 HdrMertens 后不再需要档位调节

            // 后台逐张解码缩略图，解好一张贴一张
            final int[] order = new int[all.size()];
            for (int i = 0; i < order.length; i++) order[i] = i;
            new Thread(new Runnable() {
                @Override public void run() {
                    for (int i = 0; i < order.length; i++) {
                        final int idx = order[i];
                        android.graphics.Bitmap bm = null;
                        try {
                            android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options();
                            o2.inJustDecodeBounds = true;
                            android.graphics.BitmapFactory.decodeFile(srcList.get(idx).path, o2);
                            int s = 1;
                            while (o2.outWidth / (s * 2) >= cell) s *= 2;
                            o2.inJustDecodeBounds = false;
                            o2.inSampleSize = s;
                            bm = android.graphics.BitmapFactory.decodeFile(srcList.get(idx).path, o2);
                        } catch (Throwable ignored) { }
                        if (bm == null) continue;
                        final android.graphics.Bitmap fb = bm;
                        ui.post(new Runnable() {
                            @Override public void run() {
                                try { cells[idx].setImageBitmap(fb); } catch (Throwable ignored) { }
                            }
                        });
                    }
                }
            }, "HdrThumbs").start();

            // 从图库进来：预选当前照片；若它属于包围曝光组，整组预选
            if (focusName != null) {
                for (int i = 0; i < all.size(); i++) {
                    if (all.get(i).name != null && all.get(i).name.equalsIgnoreCase(focusName)) {
                        sel[i] = true;
                    }
                }
                java.util.List<java.util.List<com.fish.lumixhdr.Rw2Exif>> gs =
                        com.fish.lumixhdr.HdrBoot.uiGroups();
                if (gs != null) {
                    for (java.util.List<com.fish.lumixhdr.Rw2Exif> g : gs) {
                        if (!groupHasFocus(g)) continue;
                        for (com.fish.lumixhdr.Rw2Exif e : g) {
                            if (e == null) continue;
                            for (int i = 0; i < all.size(); i++) {
                                if (e.name != null && e.name.equalsIgnoreCase(all.get(i).name)) sel[i] = true;
                            }
                        }
                    }
                }
                for (int i = 0; i < sel.length; i++) if (sel[i]) applyCellBorder(cells[i], true);
            }

            final Dialog d = new Dialog(a);
            d.requestWindowFeature(Window.FEATURE_NO_TITLE);
            d.setContentView(box);
            d.setCanceledOnTouchOutside(true);

            LinearLayout row = Ui.hbox(a);
            row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            TextView cancel = Ui.button(a, "取消", Ui.BTN_TEXT, new View.OnClickListener() {
                @Override public void onClick(View v) { d.dismiss(); }
            });
            row.addView(cancel, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), 0, 0, Ui.S2, 0));
            TextView go = Ui.button(a, "开始合成", Ui.BTN_PRIMARY, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try {
                        java.util.List<com.fish.lumixhdr.Rw2Exif> pick = new java.util.ArrayList<>();
                        for (int i = 0; i < sel.length; i++) if (sel[i]) pick.add(all.get(i));
                        if (pick.size() < 2) {
                            UiDialog.snack(a, "至少选 2 张");
                            return;
                        }
                        lastManualSel = new java.util.ArrayList<>(pick);
                        d.dismiss();
                        runManualMerge(pick);
                    } catch (Throwable t) {
                        UiDialog.snack(a, "合成失败：" + t);
                    }
                }
            });
            row.addView(go, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
            box.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));

            d.show();
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(0x00000000));
                int screenW = Ui.screenWidthPx(a);
                w.setLayout(Math.min(Ui.dp(a, 560), (int) (screenW * 0.94f)),
                        WindowManager.LayoutParams.WRAP_CONTENT);
                w.setGravity(Gravity.CENTER);
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.dimAmount = 0.6f;
                w.setAttributes(lp);
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            }
        } catch (Throwable t) {
            android.util.Log.e("FishHdrUi", "showPickerDialog 失败", t);
            UiDialog.snack(a, "打开选片失败：" + t);
        }
    }

    /** 选中态：近白粗边 */
    private void applyCellBorder(ImageView iv, boolean on) {
        try {
            android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
            g.setColor(0x00000000);
            g.setCornerRadius(Ui.dp(a, 4));
            g.setStroke(on ? Ui.dp(a, 3) : Ui.dp(a, 1),
                    on ? M3.PRIMARY : M3.OUTLINE_VARIANT);
            iv.setForeground(g);
        } catch (Throwable ignored) { }
    }

    private void runManualMerge(final java.util.List<com.fish.lumixhdr.Rw2Exif> sel) {
        if (HdrBoot.uiIsMerging() || HdrBoot.batchActive()) {
            UiDialog.snack(a, "正在合成，请稍等");
            return;
        }
        UiDialog.snack(a, "开始合成 " + sel.size() + " 张…");
        new Thread(new Runnable() {
            @Override public void run() {
                String rr;
                int tok = HdrBoot.beginBatch(1, "HDR 合成 · 手动选片");
                if (tok == 0) {
                    rr = "已有合成在进行，请稍后再试";
                } else {
                    try {
                        rr = HdrBoot.mergeNow(a, sel);
                    } catch (Throwable t) {
                        rr = "合成失败：" + t;
                    }
                    HdrBoot.finishBatchItem(tok);
                    HdrBoot.endBatch(tok, rr == null ? "合成结束" : rr.replace((char) 10, ' '));
                }
                final String r = rr;
                ui.post(new Runnable() {
                    @Override public void run() {
                        UiDialog.snack(a, r.replace((char) 10, ' '));
                        // 手动合成成片落盘后，同样刷新相册与首页
                        try { com.fish.lumixhub.GalleryPage.refreshIfOpen(); } catch (Throwable ignored) { }
                        try { com.fish.lumixhub.MainActivity.refreshHome(); } catch (Throwable ignored) { }
                        invalidateList();
                        refreshUi();
                    }
                });
            }
        }, "HdrManualMerge").start();
    }

    private String mergingKeyOf(List<Rw2Exif> g) {
        String nm = HdrBoot.uiMergingGroup();
        if (nm == null || nm.isEmpty()) return "";
        String base = g.get(0).name.replaceAll("(?i)\\.(RW2|JPG|JPEG)$", "");
        return base.equals(nm) ? HdrState.fingerprint(g) : "";
    }

    /** 当前照片（从图库编辑页进来时）是否属于这一组 */
    private boolean groupHasFocus(List<Rw2Exif> g) {
        if (g == null || focusName == null) return false;
        String fn = baseToken(focusName);
        if (fn.isEmpty()) return false;
        for (Rw2Exif e : g) {
            if (e != null && e.name != null && baseToken(e.name).equals(fn)) return true;
        }
        return false;
    }

    /** 文件名里的相机序号前缀：P1090621-HDR-2.jpg / P1090621.RW2 → p1090621 */
    private static String baseToken(String name) {
        if (name == null) return "";
        String n = name.toLowerCase();
        int i = 0;
        while (i < n.length()) {
            char ch = n.charAt(i);
            if (ch == '-' || ch == '_' || ch == '.' || ch == ' ') break;
            i++;
        }
        return n.substring(0, i);
    }

    // ================= 缩略图 / 预览 =================

    private File thumbFile(String key) {
        File dir = new File(a.getFilesDir(), THUMB_DIR);
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, key + ".jpg");
    }

    /** v0.5.32：缩略图缓存最多留 300 张，按 mtime 淘汰最旧的，避免 files/hdr_thumb 无限涨。 */
    private void pruneThumbCache() {
        try {
            File dir = new File(a.getFilesDir(), THUMB_DIR);
            File[] fs = dir.listFiles();
            if (fs == null || fs.length <= 300) return;
            java.util.Arrays.sort(fs, new java.util.Comparator<File>() {
                @Override public int compare(File x, File y) {
                    return Long.compare(x.lastModified(), y.lastModified());
                }
            });
            for (int i = 0; i < fs.length - 300; i++) {
                try { fs[i].delete(); } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
    }

    /** 设置页调用：清空 hdr_thumb，返回删除的文件数。 */
    public static int clearThumbCache(Context ctx) {
        File dir = new File(ctx.getFilesDir(), THUMB_DIR);
        File[] fs = dir.listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) {
            if (f.isFile() && f.delete()) n++;
        }
        return n;
    }

    /** 设置页调用：hdr_thumb 当前占用字节数。 */
    public static long thumbCacheBytes(Context ctx) {
        File dir = new File(ctx.getFilesDir(), THUMB_DIR);
        File[] fs = dir.listFiles();
        if (fs == null) return 0;
        long n = 0;
        for (File f : fs) if (f.isFile()) n += f.length();
        return n;
    }

    private void loadThumb(final ImageView iv, final List<Rw2Exif> g, final String key) {
        Bitmap cached = thumbCache.get(key);
        if (cached != null && !cached.isRecycled()) {
            iv.setImageBitmap(cached);
            return;
        }
        File f = thumbFile(key);
        if (f.exists()) {
            try {
                Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
                if (b != null) { thumbCache.put(key, b); iv.setImageBitmap(b); return; }
            } catch (Throwable ignored) { }
        }
        new Thread(new Runnable() {
            @Override public void run() {
                Bitmap t = null;
                try {
                    Rw2Exif ref = refFrame(g,new HdrState(a));
                    if (ref == null) return;
                    t = EmbeddedJpeg.extractBitmap(new File(ref.path), ref.orientation, 384);
                    if (t != null) {
                        try {
                            File out = thumbFile(key);
                            // 缩略图也用缓冲：外部存储走 FUSE，小块写很贵
                            java.io.BufferedOutputStream fo = new java.io.BufferedOutputStream(
                                    new FileOutputStream(out), 64 * 1024);
                            try {
                                t.compress(Bitmap.CompressFormat.JPEG, 88, fo);
                                fo.flush();
                            } finally {
                                try { fo.close(); } catch (Throwable ignored) { }
                            }
                        } catch (Throwable ignored) { }
                    }
                } catch (Throwable ignored) { }
                final Bitmap tt = t;
                if (tt == null) return;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (root == null) return;
                        thumbCache.put(key, tt);
                        iv.setImageBitmap(tt);
                    }
                });
            }
        }, "HdrThumb").start();
    }

    /**
     * 预览大图：有成片显示成片，否则显示这一组的 0EV 那一帧。
     * 后台解码 + 采样，避免全分辨率 JPEG 把内存打爆。
     */
    private void loadPreview(final ImageView iv, final List<Rw2Exif> g, final String key,
                             final String outPath) {
        final String ck = key + "@" + (outPath == null ? "-" : outPath);
        final String expected = previewSig;
        try {
            Bitmap cached;
            synchronized (previewCache) {
                cached = previewCache.get(ck);
            }
            if (cached != null && !cached.isRecycled()) {
                iv.setImageBitmap(cached);
                return;
            }
        } catch (Throwable ignored) { }
        new Thread(new Runnable() {
            @Override public void run() {
                Bitmap bmp = null;
                try {
                    if (outPath != null) {
                        File f = new File(outPath);
                        if (f.isFile()) {
                            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                            o.inJustDecodeBounds = true;
                            android.graphics.BitmapFactory.decodeFile(outPath, o);
                            int s = 1;
                            int longSide = Math.max(o.outWidth, o.outHeight);
                            while (longSide / (s * 2) >= 1024) s *= 2;
                            o.inJustDecodeBounds = false;
                            o.inSampleSize = s;
                            bmp = android.graphics.BitmapFactory.decodeFile(outPath, o);
                        }
                    }
                    if (bmp == null) {
                        Rw2Exif ref = refFrame(g,new HdrState(a));
                        if (ref != null) {
                            bmp = EmbeddedJpeg.extractBitmap(new File(ref.path), ref.orientation, 1024);
                        }
                    }
                } catch (Throwable ignored) { }
                final Bitmap fb = bmp;
                if (fb == null) return;
                try {
                    synchronized (previewCache) { previewCache.put(ck, fb); }
                } catch (Throwable ignored) { }
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (root == null || trialImage != null || iv != previewIv || !android.text.TextUtils.equals(expected, previewSig)) return;
                        try { iv.setImageBitmap(fb); } catch (Throwable ignored) { }
                    }
                });
            }
        }, "HdrPreview").start();
    }

    /** 这一组的参考帧（EV 最接近 0 的那张） */
    private static Rw2Exif refFrame(List<Rw2Exif> g, HdrState state) {
        if (g == null || g.isEmpty()) return null;
        int index=state.reference(g);
        return index>=0 && index<g.size()?g.get(index):g.get(0);
    }

    // ================= 小工具 =================

    /** 小数参数 → 百分比整数（滑杆用） */
    private static int pct(double v) {
        try {
            int n = (int) Math.round(v * 100f);
            return Math.max(0, Math.min(1000, n));
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 居中显示的自绘暗色弹窗 */
    private void showCentered(final Dialog d) {
        try {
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
        } catch (Throwable ignored) { }
    }

    /** 右上角「?」：本页所有解释性文字都收在这里 */
    private void showHelp() {
        try {
            UiDialog.info(a, "HDR 合成 · 说明",
                    "按顶部选定的「文件夹 + 日期」识别包围曝光（AEB 3/5 张）组，默认是今天；"
                            + "点文件夹 / 日期两个筛选芯片可以改，改完自动重扫。\n"
                            + "「自动合成」开着时，传输完成后台会逐组把今天拍的组自动合成；"
                            + "EXIF 日期不是今天的组不会动，避免把前两天的照片一起算掉。"
                            + "每组合成成功会写一条 hdr_merged_auto 到 run-log（带 group_key），"
                            + "下次扫描按这个标记跳过，不会重复合成。\n"
                            + "点组卡片上的「合成」可手动重算；相册里勾选多张点「合成所选」会直接后台合成，不打开本页。\n"
                            + "RAW（RW2）也能合成：取的是 RAW 里内嵌的全尺寸 JPEG，和相机直出同一张图。\n"
                            + "合成完成后，卡片上会出现「美化」，进入独立的「人像美化」页做磨皮 / 瘦脸等。"
                            + "本页只做包围曝光识别 + HDR 合成，不做美颜、不做塑形。");
        } catch (Throwable ignored) { }
    }

    private void noBars(View v) {
        try {
            v.setVerticalScrollBarEnabled(false);
            v.setHorizontalScrollBarEnabled(false);
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) noBars(g.getChildAt(i));
            }
        } catch (Throwable ignored) { }
    }
}
