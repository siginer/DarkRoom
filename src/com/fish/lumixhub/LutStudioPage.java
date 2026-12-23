package com.fish.lumixhub;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.fish.BeautyPage;
import com.fish.lumixhub.wifi.LumixCam;
import com.fish.lumixhub.wifi.LumixLabClient;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * LUT 风格中心。
 *
 * <p>页面结构与 LUMIX Lab 对齐，但只做龙族这套设备真正用得上的部分：</p>
 * <ul>
 *   <li><b>本机 LUT</b> —— 自己导入 / 从相机拉回的 .cube，可一键套到本地照片，或写入机身槽位。</li>
 *   <li><b>官方 LUT</b> —— 松下社区库：顶部横向分类条，下面按下载量排成卡片墙；
 *       点任意一张进入二级详情页（大样张 + 作者 + 下载 / 套用 / 传输）。</li>
 * </ul>
 *
 * <p>相机 REAL TIME LUT 的 39 个槽位归在本机 Tab 下面 —— 它们本质上是「本机风格的延伸」，
 * 和官方社区不是一类东西。</p>
 *
 * <p>0.5.45 视觉层：全部改用 Ui / UiDialog / M3 组件。卡片预览画布用纯黑
 * （M3.SURFACE_CONTAINER_LOWEST）把照片本身顶出来；分类用 Ui.chip + Ui.chipScroll；
 * 卡片网格列数按 Ui.wide() 与当前方向的可用宽度自适应；详情页按「分组标签 + Ui.card」组织
 * 名称 / 强度 / 套用 / 传输；所有状态统一成「状态点 + 一句话 + Ui.progress」。</p>
 */
public final class LutStudioPage {

    private static LutStudioPage I;
    private static final int REQ_IMPORT_CUBE = 9927;
    private static final int REQ_PICK_PHOTO = 9928;

    /** 详情页叠放后要返回的下载后动作。 */
    private static final int AFTER_NONE = 0;
    private static final int AFTER_USE = 1;
    private static final int AFTER_SEND = 2;

    private final Activity a;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    // ---- 顶栏 / 状态 ----
    private TextView statusTv;
    private ProgressBar progressBar;
    private Ui.Dot statusDot;

    // ---- 详情页状态（官方详情 / 本机详情共用一套） ----
    private Ui.Dot detailDot;
    private TextView detailStatusTv;
    private ProgressBar detailProgress;

    // ---- Tab ----
    private int currentTab = 0;                  // 0=本机, 1=官方
    private Ui.Chip tabLocal, tabOfficial;
    private View pageLocal, pageOfficial;

    // ---- 本机 ----
    private LinearLayout localBox;
    /** 本机页正文列：旋转后按新方向改左右内边距。 */
    private LinearLayout localBody;
    private LinearLayout camBox;
    private final List<LumixLabClient.LutSlot> camSlots = new ArrayList<LumixLabClient.LutSlot>();
    private int pendingUploadSlot = -1;
    /** 导入前选的 LUT 类型 / 色彩空间，选文件期间暂存。 */
    private int pendingImportType = LutMeta.TYPE_LOOK;
    private String pendingImportSpace = LutMeta.SPACE_709;
    /** 本机 LUT 卡片预览用的样片；只解一次，所有 LUT 共用。 */
    private Bitmap lutSample;
    private boolean lutSampleTried;
    private final Map<String, Bitmap> lutPreviewCache = new HashMap<String, Bitmap>();
    /** LUT 解析结果缓存：拖动强度时每帧都要用，不能每次都读盘解析几万行 .cube。 */
    private final Map<String, EditorPage.LutData> lutDataCache = new HashMap<String, EditorPage.LutData>();
    /** 详情页预览渲染专用线程：解析 + 插值都不占主线程。 */
    private final ExecutorService previewPool = Executors.newSingleThreadExecutor();
    private volatile int previewGen = 0;

    // ---- 官方 ----
    private LinearLayout genreHost;
    private HorizontalScrollView genreBar;
    private LinearLayout officialList;
    private TextView officialStatus;
    private Ui.Dot officialDot;
    private String currentGenre = LutGenre.ALL;
    private final List<LutOfficial.Item> officialItems = new ArrayList<LutOfficial.Item>();
    private boolean officialLoading;
    private boolean officialLoaded;

    /**
     * 官方 / 本机 LUT 详情页的根视图（没有则为 null）。
     * 它叠在 {@link #root} 里面而不是 activity 的 content 上 —— 这样关掉 LUT 中心时
     * 详情页会跟着一起消失，不会留下一个孤儿页面在屏幕上。
     */
    private View detailRoot;

    // ==================== 旋转重排 ====================

    /** 主内容容器：详情页叠在它上面，旋转重排时只换它，详情页原地保留（不丢返回栈）。 */
    private View mainView;

    /** 详情页里跟方向有关的两处：正文内边距 + 大图高度。 */
    private View detailBody;
    private View detailPreview;
    private boolean detailIsOfficial;

    /** 页面是否已关闭（关掉后不再参与旋转重排）。 */
    private volatile boolean closed = false;

    /** 状态条文案 / 色调：重建后要复原，不能只剩一句「准备就绪」。 */
    private int statusTone = Ui.TONE_NEUTRAL;
    private String statusText = "准备就绪";
    private int detailTone = Ui.TONE_NEUTRAL;
    private String detailText = "就绪";
    private int officialTone = Ui.TONE_NEUTRAL;
    private String officialText = "点上方分类筛选 · 按社区下载量排行";

    /** 进度条状态：上传 / 下载进行中，重建后要把进度接回去。 */
    private boolean progressActive = false;
    private int progressPct = -1;

    /**
     * 网络图缓存：旋转重排会重建卡片，同一张图不能重复下载
     * （否则每转一次屏就把官方缩略图全部重下一遍）。
     */
    private final Map<String, Bitmap> imgCache = new HashMap<String, Bitmap>();
    private final Set<String> imgInflight = new HashSet<String>();
    private final Map<String, List<ImageView>> imgWaiters = new HashMap<String, List<ImageView>>();

    /** 选完照片要套的 LUT 名（跨 Activity 往返用）。 */
    private String pendingLutName;
    /** 选完照片要套的强度（0~100），默认满强度。 */
    private int pendingIntensity = 100;

    private LutStudioPage(Activity act) {
        this.a = act;
        this.root = new FrameLayout(act);
        this.root.setBackgroundColor(M3.BG);
        // 页面根必须自己接住触摸：详情页是叠在 root 里的子视图，
        // 空白处的点击不能穿透到下层页面（历史上出现过「一次点开四层」）。
        this.root.setClickable(true);
        this.root.setFocusable(true);
    }

    public static void open(Activity act) {
        if (act == null) return;
        Diag.log("lut", "open() 进入");
        try {
            if (I != null && I.a == act && I.root.getParent() != null) {
                Diag.log("lut", "open() 复用已有页面，bringToFront");
                I.root.bringToFront();
                I.refreshAll();
                return;
            }
            LutStudioPage p = new LutStudioPage(act);
            p.build();
            I = p;
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            // 旋转不再重建 Activity（manifest 把 orientation/screenSize 交给应用自己处理），
            // 页面自己按新方向就地重排，否则旧方向排好的网格会被新方向的窗口切掉。
            M3.setRotatable(p.root, new M3.Rotatable() {
                @Override public void onRotated() { p.onRotated(); }
            });
            M3.enter(p.root);
            Diag.log("lut", "open() 已挂载 parent=" + (p.root.getParent() != null));
            p.refreshAll();
            Diag.log("lut", "open() 结束");
        } catch (Throwable t) {
            Diag.log("lut", "open() 抛异常：" + t);
            UiDialog.snack(act, "打开 LUT 中心失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    /**
     * 系统返回键（手势 / 三大金刚）先交给这里，做「分层返回」。
     *
     * @return true 表示这次返回已被消费（关掉的是叠在上面的详情页），false 表示没有弹层。
     *
     * <p>原来系统返回直接走 {@link #closePage()}，而详情页是挂在 activity 的 content 上的
     * 兄弟视图、不归 {@code root} 管 —— 结果返回一次只是把底下的 LUT 中心抽走，
     * 详情页孤零零留在屏幕上（看起来"返回没反应"），再返回一次整个 App 退到桌面，
     * 用户感知就是闪退。</p>
     */
    public static boolean back() {
        final LutStudioPage p = I;
        if (p == null) return false;
        if (p.detailRoot != null && p.detailRoot.getParent() != null) {
            p.closeDetail(p.detailRoot);
            return true;
        }
        return false;
    }

    /** 关掉详情页并清掉引用，避免返回键再关到已移除的视图。 */
    private void closeDetail(View d) {
        if (detailRoot == d) {
            detailRoot = null;
            detailDot = null;
            detailStatusTv = null;
            detailProgress = null;
            detailBody = null;
            detailPreview = null;
            detailIsOfficial = false;
        }
        M3.exitAndRemove(d);
    }

    /** 页面已关闭时 worker 已 shutdown，绝不能再往里面丢任务（会抛 RejectedExecutionException 崩掉）。 */
    private void submit(Runnable r) {
        if (r == null || worker.isShutdown()) return;
        try {
            worker.execute(r);
        } catch (Throwable t) {
            Diag.log("lut", "任务提交失败（页面可能已关闭）：" + t);
        }
    }

    public static void closePage() {
        if (I == null) return;
        I.closed = true;              // 关掉后不再参与旋转重排
        I.detailRoot = null;
        I.detailDot = null;
        I.detailStatusTv = null;
        I.detailProgress = null;
        I.detailBody = null;
        I.detailPreview = null;
        I.worker.shutdownNow();
        I.previewGen = Integer.MAX_VALUE;   // 让排队中的预览渲染全部作废
        try { I.previewPool.shutdownNow(); } catch (Throwable ignored) { }
        M3.clearRotatable(I.root);
        M3.exitAndRemove(I.root);
        I = null;
    }

    public static void onActivityResult(int req, int res, Intent data) {
        if (I == null) return;
        if (req == REQ_IMPORT_CUBE) {
            if (res != Activity.RESULT_OK || data == null) { I.pendingUploadSlot = -1; return; }
            Uri u = data.getData();
            if (u != null) I.handlePickedFile(u);
            return;
        }
        if (req == REQ_PICK_PHOTO) {
            if (res != Activity.RESULT_OK || data == null || data.getData() == null) {
                I.pendingLutName = null;
                I.pendingIntensity = 100;
                return;
            }
            I.handlePickedPhoto(data.getData());
        }
    }

    // ==================== 骨架 ====================

    private void build() {
        LinearLayout col = Ui.vbox(a);

        Ui.AppBar bar = Ui.appBar(a, "LUT 风格中心", new Runnable() {
            @Override public void run() { closePage(); }
        });
        bar.addText("导入 .cube", new View.OnClickListener() {
            @Override public void onClick(View v) {
                pickCubeWithMeta(-1);
            }
        });
        bar.addIcon(M3Icon.REFRESH, new View.OnClickListener() {
            @Override public void onClick(View v) { refreshCameraSlots(); }
        });
        col.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        // 状态条：状态点 + 一句话 + 进度条（状态统一在这里表达，不另起大字说明）
        LinearLayout strip = Ui.vbox(a);
        strip.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2));
        LinearLayout srow = Ui.hbox(a);
        statusDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        srow.addView(statusDot, new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8)));
        statusTv = Ui.body(a, "准备就绪");
        srow.addView(statusTv, lpWeightL(Ui.S2, 1f));
        strip.addView(srow, new LinearLayout.LayoutParams(-1, -2));
        progressBar = Ui.progress(a, true);
        progressBar.setVisibility(View.GONE);
        strip.addView(progressBar, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, Ui.S2, 0, 0));
        col.addView(strip, new LinearLayout.LayoutParams(-1, -2));

        // Tab：本机 / 官方
        tabLocal = Ui.chip(a, "本机 LUT", true);
        tabOfficial = Ui.chip(a, "官方 LUT", false);
        tabLocal.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchTab(0); }
        });
        tabOfficial.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { switchTab(1); }
        });
        col.addView(Ui.chipScroll(a, tabLocal, tabOfficial),
                Ui.lpMargin(a, -1, -2, Ui.S4, Ui.S1, Ui.S4, Ui.S2));

        // 内容区（两页叠在同一个 FrameLayout 里，切换只改 visibility，保住滚动位置）
        FrameLayout content = new FrameLayout(a);
        pageLocal = buildLocalPage();
        pageOfficial = buildOfficialPage();
        content.addView(pageLocal, new FrameLayout.LayoutParams(-1, -1));
        content.addView(pageOfficial, new FrameLayout.LayoutParams(-1, -1));
        col.addView(content, new LinearLayout.LayoutParams(-1, 0, 1f));

        root.addView(col, new FrameLayout.LayoutParams(-1, -1));
        mainView = col;
        applyTabVisibility();
    }

    private void switchTab(int tab) {
        currentTab = tab;
        applyTabVisibility();
        if (tab == 1 && !officialLoaded && !officialLoading) loadOfficial();
    }

    /** 只切可见性，不触发任何网络请求（旋转重排也走这里）。 */
    private void applyTabVisibility() {
        if (pageLocal != null) pageLocal.setVisibility(currentTab == 0 ? View.VISIBLE : View.GONE);
        if (pageOfficial != null) pageOfficial.setVisibility(currentTab == 1 ? View.VISIBLE : View.GONE);
        if (tabLocal != null) tabLocal.setOn(currentTab == 0);
        if (tabOfficial != null) tabOfficial.setOn(currentTab == 1);
    }

    /** 本机页：自己的 LUT 库 + 相机槽位。 */
    private View buildLocalPage() {
        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(true);
        sc.setVerticalScrollBarEnabled(false);
        LinearLayout body = Ui.vbox(a);
        localBody = body;
        int pad = Ui.dp(a, Ui.wide(a) ? Ui.S6 : Ui.S4);
        body.setPadding(pad, Ui.dp(a, Ui.S1), pad, Ui.dp(a, Ui.S7));

        body.addView(section("我的 LUT 库",
                "卡片小图 = 本机最近一张照片套用后的效果 · 点卡片看详情"));

        localBox = Ui.vbox(a);
        body.addView(localBox, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        body.addView(section("机身 REAL TIME LUT 槽位",
                "S5M2 / GH7 / S1RM2 等支持机型 · 需先连上相机 Wi-Fi"));

        camBox = Ui.vbox(a);
        body.addView(camBox, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        sc.addView(body, new ScrollView.LayoutParams(-1, -2));
        return sc;
    }

    /** 官方页：横向分类条 + 卡片墙。 */
    private View buildOfficialPage() {
        LinearLayout col = Ui.vbox(a);

        genreHost = Ui.vbox(a);
        col.addView(genreHost, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout head = Ui.hbox(a);
        head.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2));
        officialDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        head.addView(officialDot, new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8)));
        officialStatus = Ui.caption(a, "点上方分类筛选 · 按社区下载量排行");
        head.addView(officialStatus, lpWeightL(Ui.S2, 1f));
        col.addView(head, new LinearLayout.LayoutParams(-1, -2));

        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(true);
        sc.setVerticalScrollBarEnabled(false);
        officialList = Ui.vbox(a);
        int pad = Ui.dp(a, Ui.wide(a) ? Ui.S6 : Ui.S4);
        officialList.setPadding(pad, Ui.dp(a, Ui.S1), pad, Ui.dp(a, Ui.S7));
        sc.addView(officialList, new ScrollView.LayoutParams(-1, -2));
        col.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));

        renderGenreBar();
        return col;
    }

    /** 分组标签：11sp 标签 + 一行说明（页面里统一用它做区块头）。 */
    private LinearLayout section(String title, String sub) {
        LinearLayout box = Ui.vbox(a);
        box.addView(Ui.label(a, title));
        if (sub != null && sub.length() > 0) {
            box.addView(Ui.caption(a, sub), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = Ui.dp(a, Ui.S6);
        lp.bottomMargin = Ui.dp(a, Ui.S3);
        box.setLayoutParams(lp);
        return box;
    }

    /** 左边距 + 横向权重（Ui.lpWeight 没有外边距，这里补一个私有版本）。 */
    private LinearLayout.LayoutParams lpWeightL(int leftDp, float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, weight);
        lp.leftMargin = Ui.dp(a, leftDp);
        return lp;
    }

    /** 纯色圆角底（预览画布用；颜色只从 M3 取）。 */
    private GradientDrawable fillRound(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(Ui.dp(a, radiusDp));
        return g;
    }

    // ---------------- 状态 ----------------

    /** 统一状态表达：状态点 + 一句话。 */
    private void setStatus(Ui.Dot dot, TextView tv, int tone, String msg) {
        if (dot != null) dot.setTone(tone);
        if (tv != null) tv.setText(msg);
    }

    private void status(int tone, String msg) {
        statusTone = tone;
        statusText = msg == null ? "" : msg;
        setStatus(statusDot, statusTv, tone, msg);
    }

    private void detailStatus(int tone, String msg) {
        if (detailStatusTv == null) return;
        detailTone = tone;
        detailText = msg == null ? "" : msg;
        setStatus(detailDot, detailStatusTv, tone, msg);
    }

    /** 官方页状态条（单独记一份，旋转重排后复原）。 */
    private void officialStatus(int tone, String msg) {
        officialTone = tone;
        officialText = msg == null ? "" : msg;
        setStatus(officialDot, officialStatus, tone, msg);
    }

    /** 进度条：pct &lt; 0 表示总量未知（不确定态）。 */
    private void showProgress(int pct) {
        progressActive = true;
        progressPct = pct;
        setProgress(progressBar, pct);
        setProgress(detailProgress, pct);
    }

    private void hideProgress() {
        progressActive = false;
        progressPct = -1;
        if (progressBar != null) progressBar.setVisibility(View.GONE);
        if (detailProgress != null) detailProgress.setVisibility(View.GONE);
    }

    private void setProgress(ProgressBar bar, int pct) {
        if (bar == null) return;
        bar.setVisibility(View.VISIBLE);
        if (pct < 0) {
            bar.setIndeterminate(true);
        } else {
            bar.setIndeterminate(false);
            bar.setProgress(Math.max(0, Math.min(100, pct)));
        }
    }

    private void refreshAll() {
        renderLocalGrid();
        refreshCameraSlots();
        if (currentTab == 1 && !officialLoaded) loadOfficial();
    }

    // ==================== 旋转重排 ====================

    /**
     * 屏幕转了：就地按新方向重排。
     *
     * <p>manifest 已把 orientation / screenSize / screenLayout 等全部交给应用自己处理，
     * 系统不再重建 Activity —— 页面必须自己把布局按新方向重排一遍，
     * 否则旧方向排好的网格会被新方向的窗口切掉（用户看到的就是「UI 被切除」）。</p>
     */
    private void onRotated() {
        try {
            if (closed || root == null || root.getParent() == null) return;
            if (root.isInLayout()
                    || (root.getRootView() != null && root.getRootView().isInLayout())) {
                // 布局过程中改视图，requestLayout() 会被吞掉，排出来的新卡片会停在 0×0。
                root.post(new Runnable() {
                    @Override public void run() { rebuild(); }
                });
                return;
            }
            rebuild();
        } catch (Throwable t) {
            Diag.log("lut", "旋转重排失败：" + t);
        }
    }

    /**
     * 按新方向重排。
     *
     * <p>只换主内容，<b>详情页原地保留</b>（叠在 root 上、没有被摘掉），
     * 所以详情页正在显示的 LUT、拖过的强度、正在进行的下载都不会丢，返回栈也不受影响。</p>
     *
     * <p>不发任何网络 / 相机请求：官方缩略图走缓存，机身槽位用已读到的列表重画。</p>
     */
    private void rebuild() {
        try {
            if (closed || root == null || root.getParent() == null) return;

            // ★ 就地重排：不重建主内容。整页重建会把滚动位置、已选分类、
            //   正在看的列表全丢掉；这里只改左右内边距 + 网格列数。

            // 1) 页面内边距跟着当前方向的宽度走
            int pad = Ui.dp(a, Ui.wide(a) ? Ui.S6 : Ui.S4);
            if (localBody != null) {
                localBody.setPadding(pad, Ui.dp(a, Ui.S1), pad, Ui.dp(a, Ui.S7));
            }
            if (officialList != null) {
                officialList.setPadding(pad, Ui.dp(a, Ui.S1), pad, Ui.dp(a, Ui.S7));
            }

            // 2) 网格按新方向的可用宽度重排（列数按新方向的 Configuration 重算）
            renderLocalGrid();
            if (currentTab == 1 || officialLoaded) renderOfficialList();
            if (labApi() == null) renderCamDisconnected(); else renderCamSlots();

            // 3) 状态条 / 进度条接回去（上传机身槽位进行中也不能断）
            restoreStatus();
            restoreProgress();

            // 4) 详情页就地改内边距与大图高度
            relayoutDetail();

            // 详情页要压在主内容上面
            if (detailRoot != null && detailRoot.getParent() == root) {
                try { detailRoot.bringToFront(); } catch (Throwable ignored) { }
            }
            Diag.log("lut", "旋转重排完成：宽屏=" + Ui.wide(a) + " " + Ui.screenWidthPx(a)
                    + "x" + Ui.screenHeightPx(a));
        } catch (Throwable t) {
            Diag.log("lut", "旋转重排失败：" + t);
        }
    }

    /** 复原状态条文案与色调（重建后 statusTv 是新的）。 */
    private void restoreStatus() {
        setStatus(statusDot, statusTv, statusTone, statusText);
        setStatus(officialDot, officialStatus, officialTone, officialText);
        if (detailStatusTv != null) setStatus(detailDot, detailStatusTv, detailTone, detailText);
    }

    /** 复原进度条（上传 / 下载进行中，重建后要把进度接回去）。 */
    private void restoreProgress() {
        if (!progressActive) return;
        setProgress(progressBar, progressPct);
        setProgress(detailProgress, progressPct);
    }

    /** 详情页就地重排：正文内边距 + 大图高度按新方向改（详情页本身不重建，状态全保住）。 */
    private void relayoutDetail() {
        if (detailBody == null || detailPreview == null) return;
        int pad = Ui.dp(a, Ui.wide(a) ? Ui.S6 : Ui.S4);
        try { detailBody.setPadding(pad, Ui.dp(a, Ui.S2), pad, Ui.dp(a, Ui.S7)); }
        catch (Throwable ignored) { }
        int h = Ui.dp(a, detailPreviewHeightDp());
        try {
            ViewGroup.LayoutParams lp = detailPreview.getLayoutParams();
            if (lp != null) { lp.height = h; detailPreview.setLayoutParams(lp); }
        } catch (Throwable ignored) { }
    }

    // ==================== 本机 LUT ====================

    private void renderLocalGrid() {
        if (localBox == null) return;
        localBox.removeAllViews();
        File[] files = lutDir().listFiles();
        if (files == null || files.length == 0) {
            localBox.addView(Ui.empty(a, M3Icon.FOLDER, "本机库还是空的",
                    "右上角「导入 .cube」，或在「官方 LUT」里下载社区风格。",
                    "导入 .cube", new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            pickCubeWithMeta(-1);
                        }
                    }));
            return;
        }
        List<File> list = new ArrayList<File>();
        for (File f : files) {
            String low = f.getName().toLowerCase(Locale.US);
            if (low.endsWith(".cube") || low.endsWith(".3dl") || low.endsWith(".png")) list.add(f);
        }
        Collections.sort(list, new Comparator<File>() {
            @Override public int compare(File x, File y) {
                return x.getName().compareToIgnoreCase(y.getName());
            }
        });
        if (list.isEmpty()) {
            localBox.addView(Ui.empty(a, M3Icon.FOLDER, "本机库还是空的",
                    "右上角「导入 .cube」，或在「官方 LUT」里下载社区风格。",
                    "导入 .cube", new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            pickCubeWithMeta(-1);
                        }
                    }));
            return;
        }
        fillGrid(localBox, list.size(), 190, new CellBuilder() {
            @Override public View build(int index, int cellW) {
                return localCard(list.get(index), cellW);
            }
        });
    }

    /** 自适应列数的卡片墙（宽屏多列、窄屏两列）。 */
    private interface CellBuilder {
        View build(int index, int cellW);
    }

    private void fillGrid(LinearLayout host, int count, int targetDp, CellBuilder builder) {
        int cols = gridColumns(host, targetDp);
        int gap = Ui.dp(a, Ui.S2);
        int cell = cellWidth(host, cols, gap);
        for (int i = 0; i < count; i += cols) {
            LinearLayout row = Ui.hbox(a);
            row.setGravity(Gravity.TOP);
            for (int c = 0; c < cols; c++) {
                int idx = i + c;
                if (idx < count) {
                    row.addView(builder.build(idx, cell), new LinearLayout.LayoutParams(cell, -2));
                } else {
                    row.addView(new View(a), new LinearLayout.LayoutParams(cell, -2));
                }
                if (c < cols - 1) row.addView(new View(a), new LinearLayout.LayoutParams(gap, 1));
            }
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
            rlp.bottomMargin = gap;
            host.addView(row, rlp);
        }
    }

    /** 列数：按目标卡片边长（dp）算，宽屏多列、窄屏少列。 */
    private int gridColumns(View host, int targetDp) {
        int availDp = availableWidthDp();
        int gap = Ui.S2;
        int cols = (availDp + gap) / (targetDp + gap);
        if (cols < 2) cols = 2;
        // ★ 上限放宽到 6：横屏 1333dp 下还卡在 4 列的话，右边空掉近 40% 的宽度
        if (cols > 6) cols = 6;
        return cols;
    }

    /**
     * 网格可用宽度（dp）：按当前方向的窗口宽度减去页面左右内边距算。
     *
     * <p>★ 这里不能读容器实测宽度：旋转回调那一刻容器可能还停在新布局之前，
     * 拿旧宽度算列数就会排错（横竖屏切换后 UI 被切掉）。Configuration 的宽度是新的。</p>
     */
    private int availableWidthDp() {
        int hostPad = Ui.wide(a) ? Ui.S6 : Ui.S4;
        int w = Ui.screenWidthDp(a) - hostPad * 2;
        if (w < 200) w = 200;
        return w;
    }

    private int cellWidth(View host, int cols, int gap) {
        int avail = (int) (availableWidthDp() * density()) - gap * (cols - 1);
        int cell = avail / Math.max(1, cols);
        if (cell < Ui.dp(a, 96)) cell = Ui.dp(a, 96);
        return cell;
    }

    /** 屏幕密度。 */
    private float density() {
        try {
            float d = a.getResources().getDisplayMetrics().density;
            if (d > 0f) return d;
        } catch (Throwable ignored) { }
        return 2f;
    }

    /** 当前窗口高度（dp）。 */
    private int screenHeightDp() {
        try {
            int h = a.getResources().getConfiguration().screenHeightDp;
            if (h > 0) return h;
        } catch (Throwable ignored) { }
        return (int) (Ui.screenHeightPx(a) / density());
    }

    /**
     * 详情页大图高度（dp）：跟着当前方向的可用高度走，不写死 320/220。
     *
     * <p>横屏画面区本身更高，大图也给大一点；竖屏按比例给下面的信息区留够位置。</p>
     */
    private int detailPreviewHeightDp() {
        int h = screenHeightDp();
        int px = Ui.landscape(a) ? (int) (h * 0.52f) : (int) (h * 0.26f);
        if (px < 200) px = 200;
        if (px > 420) px = 420;
        return px;
    }

    /** 大图弹窗里的图高（dp）：跟着当前方向的可用高度走。 */
    private int previewDialogHeightDp() {
        int h = screenHeightDp();
        int px = (int) (h * (Ui.landscape(a) ? 0.45f : 0.38f));
        if (px < 180) px = 180;
        if (px > 420) px = 420;
        return px;
    }

    private View localCard(final File f, int cellW) {
        final String name = stripExt(f.getName());
        LinearLayout card = Ui.clickCard(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S2,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { openLocalDetail(f); }
                });

        // 预览画布：纯黑，把照片本身顶出来
        FrameLayout pv = new FrameLayout(a);
        pv.setBackground(fillRound(M3.SURFACE_CONTAINER_LOWEST, Ui.R_S));
        ImageView iv = new ImageView(a);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        pv.addView(iv, new FrameLayout.LayoutParams(-1, -1));
        TextView ph = Ui.text(a, "预览生成中…", 11, M3.TEXT_3, false);
        ph.setGravity(Gravity.CENTER);
        pv.addView(ph, new FrameLayout.LayoutParams(-1, -1));
        card.addView(pv, new LinearLayout.LayoutParams(-1, (int) (cellW * 0.66f)));
        loadLocalLutPreview(f, iv, ph);

        TextView nm = Ui.oneLine(Ui.text(a, name, 13, M3.ON_SURFACE, true));
        nm.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        card.addView(nm, Ui.lpMargin(a, -1, -2, 0, Ui.S2, Ui.S2, 0));
        TextView metaTv = Ui.oneLine(Ui.caption(a, metaOf(f)));
        metaTv.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(metaTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));

        TextView use = Ui.button(a, "套照片", Ui.BTN_SECONDARY, Ui.TOUCH, new View.OnClickListener() {
            @Override public void onClick(View v) { pickPhotoForLut(name); }
        });
        card.addView(use, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S2, Ui.S2, 0));
        return card;
    }

    private String metaOf(File f) {
        String low = f.getName().toLowerCase(Locale.US);
        String kind = low.endsWith(".cube") ? "cube" : (low.endsWith(".3dl") ? "3dl" : "png");
        String tag = LutMeta.brief(a, f.getName());
        String size = String.format(Locale.US, "%.1f KB", f.length() / 1024.0);
        return (tag.isEmpty() ? "" : tag + " · ") + kind + " · " + size;
    }

    /** 本机 LUT 卡片预览：用最近一张本机照片套这个 LUT，后台生成后回填。 */
    private void loadLocalLutPreview(final File f, final ImageView iv, final TextView placeholder) {
        final String key = f.getAbsolutePath() + ":" + f.lastModified();
        synchronized (lutPreviewCache) {
            Bitmap cached = lutPreviewCache.get(key);
            if (cached != null) {
                iv.setAlpha(1f);
                iv.setImageBitmap(cached);
                if (placeholder != null) placeholder.setVisibility(View.GONE);
                return;
            }
        }
        iv.setAlpha(0.35f);
        iv.setTag(key);
        thumbPool.execute(new Runnable() {
            @Override public void run() {
                Bitmap out = null;
                try {
                    Bitmap sample = lutSample();
                    EditorPage.LutData lut = lutDataOf(f);
                    if (sample != null && lut != null) {
                        int w = sample.getWidth(), h = sample.getHeight();
                        int[] px = new int[w * h];
                        sample.getPixels(px, 0, w, 0, 0, w, h);
                        lut.applyTo(px);
                        out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                        out.setPixels(px, 0, w, 0, 0, w, h);
                    }
                } catch (Throwable ignored) {
                }
                if (out == null) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (placeholder != null && placeholder.getVisibility() == View.VISIBLE) {
                                placeholder.setText("无法生成预览");
                            }
                        }
                    });
                    return;
                }
                synchronized (lutPreviewCache) { lutPreviewCache.put(key, out); }
                final Bitmap done = out;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (key.equals(iv.getTag())) {
                            iv.setAlpha(1f);
                            iv.setImageBitmap(done);
                            if (placeholder != null) placeholder.setVisibility(View.GONE);
                        }
                    }
                });
            }
        });
    }

    /** 点预览看大图；样片与卡片一致，不做二次渲染。 */
    private void showLutPreview(File f, String title) {
        String key = f.getAbsolutePath() + ":" + f.lastModified();
        Bitmap bm;
        synchronized (lutPreviewCache) { bm = lutPreviewCache.get(key); }
        if (bm == null) {
            bm = renderBlended(f, 100);
            if (bm != null) synchronized (lutPreviewCache) { lutPreviewCache.put(key, bm); }
        }
        if (bm == null) {
            toast("预览还在生成，稍等一下");
            return;
        }
        try {
            final android.app.Dialog dlg = new android.app.Dialog(a);
            dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
            LinearLayout box = Ui.vbox(a);
            box.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGH, Ui.R_XL));
            int p = Ui.dp(a, Ui.S4);
            box.setPadding(p, p, p, p);
            box.addView(Ui.text(a, title, 16, M3.ON_SURFACE, true), new LinearLayout.LayoutParams(-1, -2));
            ImageView iv = new ImageView(a);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setBackground(fillRound(M3.SURFACE_CONTAINER_LOWEST, Ui.R_M));
            iv.setImageBitmap(bm);
            box.addView(iv, Ui.lpMargin(a, -1, Ui.dp(a, previewDialogHeightDp()), 0, Ui.S3, 0, 0));
            box.addView(Ui.caption(a, "样片：本机最近一张照片 · 套用 " + title),
                    Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
            TextView close = Ui.button(a, "关闭", Ui.BTN_PRIMARY, new View.OnClickListener() {
                @Override public void onClick(View v) { dlg.dismiss(); }
            });
            box.addView(close, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S4, 0, 0));
            dlg.setContentView(box);
            dlg.setCanceledOnTouchOutside(true);
            dlg.show();
            Window w = dlg.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(0x00000000));
                int screenW = Ui.screenWidthPx(a);
                // 横屏有横向空间：弹窗给宽一点
                int maxW = Ui.dp(a, Ui.landscape(a) ? 760 : 520);
                w.setLayout(Math.min(maxW, (int) (screenW * 0.92f)), WindowManager.LayoutParams.WRAP_CONTENT);
                w.setGravity(Gravity.CENTER);
                android.view.WindowManager.LayoutParams lp = w.getAttributes();
                lp.dimAmount = 0.6f;
                w.setAttributes(lp);
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            }
        } catch (Throwable t) {
            toast("打不开预览");
        }
    }

    // ---------------- 本机 LUT 详情页 ----------------

    /**
     * 本机 LUT 详情页：名称 / 强度 / 套用 / 传输，按「分组标签 + 卡片」组织。
     * 强度滑杆是实时预览回调：拖动即重新渲染上面的样片。
     */
    private void openLocalDetail(final File f) {
        final String name = stripExt(f.getName());
        final int[] strength = new int[]{100};

        final FrameLayout d = new FrameLayout(a);
        d.setBackgroundColor(M3.BG);
        d.setClickable(true);

        LinearLayout col = Ui.vbox(a);
        Ui.AppBar bar = Ui.appBar(a, "LUT 详情", new Runnable() {
            @Override public void run() { closeDetail(d); }
        });
        col.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(true);
        sc.setVerticalScrollBarEnabled(false);
        LinearLayout body = Ui.vbox(a);
        int pad = Ui.dp(a, Ui.wide(a) ? Ui.S6 : Ui.S4);
        body.setPadding(pad, Ui.dp(a, Ui.S2), pad, Ui.dp(a, Ui.S7));

        // 预览画布：纯黑底，照片本身占满
        FrameLayout pv = new FrameLayout(a);
        pv.setBackground(fillRound(M3.SURFACE_CONTAINER_LOWEST, Ui.R_M));
        final ImageView iv = new ImageView(a);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        pv.addView(iv, new FrameLayout.LayoutParams(-1, -1));
        body.addView(pv, new LinearLayout.LayoutParams(-1, Ui.dp(a, detailPreviewHeightDp())));
        detailBody = body;
        detailPreview = pv;
        detailIsOfficial = false;
        renderDetailPreview(f, iv, 100);
        pv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showLutPreview(f, name); }
        });

        // 名称
        LinearLayout nameCard = Ui.card(a);
        nameCard.addView(Ui.h3(a, name), new LinearLayout.LayoutParams(-1, -2));
        nameCard.addView(new Ui.Kv(a, "类型", LutMeta.describe(a, f.getName())).view,
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        nameCard.addView(new Ui.Kv(a, "格式", formatOf(f)).view,
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        nameCard.addView(new Ui.Kv(a, "大小", String.format(Locale.US, "%.1f KB", f.length() / 1024.0)).view,
                Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        body.addView(Ui.group(a, "名称", nameCard), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // 强度
        LinearLayout effCard = Ui.card(a);
        Ui.Slider slider = new Ui.Slider(a, "强度", "%", 0, 100, 5, 100, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                strength[0] = value;
                if (fromUser) schedulePreview(f, iv, value);
            }
        });
        effCard.addView(slider.view, new LinearLayout.LayoutParams(-1, -2));
        effCard.addView(Ui.caption(a, "拖动看这个 LUT 套在自己照片上的实际浓淡；套到照片时按同样强度导出。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        body.addView(Ui.group(a, "效果", effCard), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // 套用
        LinearLayout useCard = Ui.card(a);
        TextView useBtn = Ui.button(a, "套到照片", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { pickPhotoForLut(name, strength[0]); }
        });
        useCard.addView(useBtn, new LinearLayout.LayoutParams(-1, Ui.dp(a, Ui.TOUCH)));
        useCard.addView(Ui.caption(a, "从相册选一张照片，按上面的强度导出成新文件，原图永远不动。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        body.addView(Ui.group(a, "套用", useCard), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // 传输
        LinearLayout sendCard = Ui.card(a);
        TextView sendBtn = Ui.button(a, "写入机身槽位", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { chooseSlotAndSend(f); }
        });
        sendCard.addView(sendBtn, new LinearLayout.LayoutParams(-1, Ui.dp(a, Ui.TOUCH)));
        sendCard.addView(Ui.caption(a, "需要先连上相机 Wi-Fi；写进 REAL TIME LUT 槽位后机身也能直接套用。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        body.addView(Ui.group(a, "传输", sendCard), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // 危险操作放最后
        TextView del = Ui.button(a, "删除本地 LUT", Ui.BTN_DANGER, new View.OnClickListener() {
            @Override public void onClick(View v) { confirmDelete(f); }
        });
        body.addView(del, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S6, 0, 0));

        // 详情页状态行（传输进度在这里也能看到）
        detailDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        detailStatusTv = Ui.caption(a, "就绪");
        detailTone = Ui.TONE_NEUTRAL;      // 详情页状态记录同步复位
        detailText = "就绪";
        detailProgress = Ui.progress(a, true);
        detailProgress.setVisibility(View.GONE);
        LinearLayout drow = Ui.hbox(a);
        drow.addView(detailDot, new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8)));
        drow.addView(detailStatusTv, lpWeightL(Ui.S2, 1f));
        body.addView(drow, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
        body.addView(detailProgress, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, Ui.S1, 0, 0));

        sc.addView(body, new ScrollView.LayoutParams(-1, -2));
        col.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));
        d.addView(col, new FrameLayout.LayoutParams(-1, -1));
        showDetail(d);
    }

    private static String formatOf(File f) {
        String low = f.getName().toLowerCase(Locale.US);
        if (low.endsWith(".cube")) return "cube（3D LUT）";
        if (low.endsWith(".3dl")) return "3dl（3D LUT）";
        return "png（Hald）";
    }

    /** 强度滑杆的实时预览：合并渲染请求，避免拖动时排队。 */
    private int pendingStrength = 100;
    private boolean previewScheduled = false;
    private File previewFile;
    private ImageView previewIv;

    private void schedulePreview(final File f, final ImageView iv, int intensity) {
        pendingStrength = intensity;
        previewFile = f;
        previewIv = iv;
        if (previewScheduled) return;
        previewScheduled = true;
        ui.post(new Runnable() {
            @Override public void run() {
                previewScheduled = false;
                final File pf = previewFile;
                final ImageView piv = previewIv;
                if (pf == null || piv == null) return;
                final int g = ++previewGen;
                final int strength = pendingStrength;
                renderAsync(pf, piv, strength, g);
            }
        });
    }

    /** 后台渲染样片再回主线程贴图：解析 .cube + 像素插值都不占主线程。 */
    private void renderAsync(final File f, final ImageView iv, final int intensity, final int g) {
        try {
            previewPool.execute(new Runnable() {
                @Override public void run() {
                    if (g != previewGen) return;   // 排队期间已经有更新的请求了，直接跳过
                    final Bitmap bm = renderBlended(f, intensity);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (g != previewGen || root == null || root.getParent() == null) {
                                if (bm != null) bm.recycle();
                                return;
                            }
                            if (bm != null) iv.setImageBitmap(bm);
                        }
                    });
                }
            });
        } catch (Throwable ignored) { }
    }

    /** 按强度渲染样片：原图与 LUT 结果按 factor 混合（factor=1 就是原来的全强度）。 */
    private Bitmap renderBlended(File f, int intensity) {
        try {
            Bitmap sample = lutSample();
            EditorPage.LutData lut = lutDataOf(f);
            if (sample == null || lut == null) return null;
            int w = sample.getWidth(), h = sample.getHeight();
            int[] orig = new int[w * h];
            sample.getPixels(orig, 0, w, 0, 0, w, h);
            int[] out = new int[w * h];
            System.arraycopy(orig, 0, out, 0, orig.length);
            lut.applyTo(out);
            if (intensity < 100) blendInto(out, orig, intensity / 100f);
            Bitmap bm = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bm.setPixels(out, 0, w, 0, 0, w, h);
            return bm;
        } catch (Throwable t) {
            return null;
        }
    }

    /** out = orig*(1-f) + out*f（f=0 原图，f=1 纯 LUT）。 */
    private static void blendInto(int[] out, int[] orig, float f) {
        if (f < 0f) f = 0f;
        if (f > 1f) f = 1f;
        int n = Math.min(out.length, orig.length);
        for (int i = 0; i < n; i++) {
            int o = orig[i], l = out[i];
            int r = mix((o >> 16) & 0xff, (l >> 16) & 0xff, f);
            int g = mix((o >> 8) & 0xff, (l >> 8) & 0xff, f);
            int b = mix(o & 0xff, l & 0xff, f);
            out[i] = 0xff000000 | (r << 16) | (g << 8) | b;
        }
    }

    private static int mix(int a, int b, float f) {
        int v = (int) (a * (1f - f) + b * f + 0.5f);
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /** 详情页预览：100% 强度直接用缓存，其余后台重新混合渲染（不在主线程解析 .cube）。 */
    private void renderDetailPreview(File f, ImageView iv, int intensity) {
        if (intensity >= 100) {
            String key = f.getAbsolutePath() + ":" + f.lastModified();
            Bitmap bm;
            synchronized (lutPreviewCache) { bm = lutPreviewCache.get(key); }
            if (bm != null) { iv.setImageBitmap(bm); return; }
        }
        final File ff = f;
        final ImageView fiv = iv;
        renderAsync(ff, fiv, intensity, ++previewGen);
    }

    private void confirmDelete(final File f) {
        UiDialog.confirm(a, "删除本地 LUT", f.getName() + "\n删除后不可恢复。",
                "删除", new Runnable() {
                    @Override public void run() {
                        f.delete();
                        LutMeta.remove(a, f.getName());
                        renderLocalGrid();
                        toast("已删除");
                    }
                }, "取消", null);
    }

    /** 取 LUT 数据：命中缓存就不再读盘解析（33³ .cube 约 3.6 万行）。 */
    private EditorPage.LutData lutDataOf(File f) {
        if (f == null) return null;
        String key = f.getAbsolutePath() + ":" + f.lastModified();
        synchronized (lutDataCache) {
            EditorPage.LutData c = lutDataCache.get(key);
            if (c != null) return c;
        }
        EditorPage.LutData d = EditorPage.LutData.loadFile(f);
        if (d != null) {
            synchronized (lutDataCache) {
                if (lutDataCache.size() > 6) lutDataCache.clear();
                lutDataCache.put(key, d);
            }
        }
        return d;
    }

    /** 优先用最近一张本机 JPG；没有照片时用内置色卡，保证每张 LUT 都有东西可看。 */
    private synchronized Bitmap lutSample() {
        if (lutSampleTried) return lutSample;
        lutSampleTried = true;
        File base = Environment.getExternalStorageDirectory();
        File[] dirs = new File[]{
                new File(base, "Pictures/LumixHub"),
                new File(base, "Pictures/LUMIXLab"),
                new File(base, "DCIM/Camera"),
                new File(base, "Pictures")
        };
        File newest = null;
        for (File dir : dirs) {
            File f = newestJpeg(dir);
            if (f != null && (newest == null || f.lastModified() > newest.lastModified())) newest = f;
        }
        if (newest != null) {
            try { lutSample = BeautyPage.decodeUpright(newest, 260); } catch (Throwable ignored) { }
        }
        if (lutSample == null) lutSample = makeLutSample();
        return lutSample;
    }

    private static File newestJpeg(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] fs = dir.listFiles();
        if (fs == null) return null;
        File best = null;
        for (File f : fs) {
            if (!f.isFile()) continue;
            String n = f.getName().toLowerCase(Locale.US);
            if (!(n.endsWith(".jpg") || n.endsWith(".jpeg"))) continue;
            if (best == null || f.lastModified() > best.lastModified()) best = f;
        }
        return best;
    }

    /** 没有本机照片时的兜底：肤色、天空、绿植、红/黄、黑白灰条，能明显看出 LUT 的偏色。 */
    private static Bitmap makeLutSample() {
        Bitmap bm = Bitmap.createBitmap(260, 170, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        int[] colors = new int[]{
                0xFFF3D4B5, 0xFFD79A73, 0xFF7FA7C9, 0xFF6F8B58,
                0xFFC85A4A, 0xFFE4B84B, 0xFF303030, 0xFFF1F1F1
        };
        int w = bm.getWidth() / colors.length;
        for (int i = 0; i < colors.length; i++) {
            p.setColor(colors[i]);
            c.drawRect(i * w, 0, (i + 1) * w + (i == colors.length - 1 ? bm.getWidth() : 0),
                    110, p);
        }
        // 下面一条从黑到白的灰阶，方便看 LUT 的阴影/高光染色
        for (int i = 0; i < 26; i++) {
            int v = Math.round(i * 255f / 25f);
            p.setColor(Color.rgb(v, v, v));
            c.drawRect(i * bm.getWidth() / 26, 110, (i + 1) * bm.getWidth() / 26, 170, p);
        }
        return bm;
    }

    // ==================== 官方 LUT ====================

    private void renderGenreBar() {
        if (genreHost == null) return;
        View[] chips = new View[LutGenre.NAMES.length];
        for (int i = 0; i < LutGenre.NAMES.length; i++) {
            final String g = LutGenre.NAMES[i];
            Ui.Chip chip = Ui.chip(a, g, g.equals(currentGenre));
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (g.equals(currentGenre)) return;
                    currentGenre = g;
                    renderGenreBar();
                    renderOfficialList();
                }
            });
            chips[i] = chip;
        }
        genreHost.removeAllViews();
        genreBar = Ui.chipScroll(a, chips);
        genreHost.addView(genreBar, Ui.lpMargin(a, -1, -2, Ui.S4, Ui.S2, Ui.S4, Ui.S1));
    }

    private void loadOfficial() {
        if (officialLoading) return;
        officialLoading = true;
        officialStatus(Ui.TONE_WARN, "正在连接松下官方 LUT 服务器…");
        Diag.log("lut", "加载官方 LUT 列表");
        submit(new Runnable() {
            @Override public void run() {
                try {
                    // 一次拉 100 条：分类筛选和排行榜都在本地做，
                    // 这样切分类是瞬时的，也不用担心 genre_code 在不同固件版本里对不上。
                    final List<LutOfficial.Item> items = LutOfficial.fetchList(100, 0);
                    for (LutOfficial.Item it : items) LutGenre.resolve(it);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            officialLoading = false;
                            officialLoaded = true;
                            officialItems.clear();
                            officialItems.addAll(items);
                            officialStatus(Ui.TONE_OK, "共 " + items.size()
                                    + " 个社区 LUT · 按下载量排行 · 点卡片看详情");
                            renderOfficialList();
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            officialLoading = false;
                            officialStatus(Ui.TONE_ERR, "加载失败："
                                    + t.getMessage() + "（相机热点没有外网，请先连家用 Wi-Fi）");
                            Diag.log("lut", "官方列表失败：" + t);
                            officialList.removeAllViews();
                            officialList.addView(retryBox());
                        }
                    });
                }
            }
        });
    }

    private View retryBox() {
        LinearLayout box = Ui.vbox(a);
        box.addView(Ui.empty(a, M3Icon.WARNING, "官方列表没拉下来",
                "相机热点没有外网，请连上家用 Wi-Fi 后重试。",
                "重新加载官方列表", new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        officialLoaded = false;
                        loadOfficial();
                    }
                }));
        return box;
    }

    /** 当前分类下的条目，按下载量降序（排行榜）。 */
    private List<LutOfficial.Item> filteredItems() {
        List<LutOfficial.Item> out = new ArrayList<LutOfficial.Item>();
        for (LutOfficial.Item it : officialItems) {
            if (!LutGenre.ALL.equals(currentGenre) && !currentGenre.equals(it.genre)) continue;
            out.add(it);
        }
        Collections.sort(out, new Comparator<LutOfficial.Item>() {
            @Override public int compare(LutOfficial.Item x, LutOfficial.Item y) {
                if (x.downloads != y.downloads) return y.downloads - x.downloads;
                return x.title.compareToIgnoreCase(y.title);
            }
        });
        return out;
    }

    private void renderOfficialList() {
        if (officialList == null) return;
        officialList.removeAllViews();
        if (!officialLoaded) {
            if (officialLoading) {
                LinearLayout box = Ui.vbox(a);
                box.addView(Ui.progress(a, true));
                box.addView(Ui.caption(a, "正在加载社区 LUT…"),
                        Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
                officialList.addView(box);
            } else {
                officialList.addView(Ui.empty(a, M3Icon.DOWNLOAD, "官方 LUT 还没加载",
                        "连上家用 Wi-Fi 后点上方「官方 LUT」重新拉取。", "重新加载",
                        new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                officialLoaded = false;
                                loadOfficial();
                            }
                        }));
            }
            return;
        }
        final List<LutOfficial.Item> items = filteredItems();
        if (items.isEmpty()) {
            officialList.addView(Ui.empty(a, M3Icon.FILTER, "这个分类下暂时没有 LUT",
                    LutGenre.ALL.equals(currentGenre)
                            ? "服务器没有返回 LUT 条目。"
                            : "换个分类看看，或点上面的「全部」。",
                    null, null));
            return;
        }
        fillGrid(officialList, items.size(), 170, new CellBuilder() {
            @Override public View build(int index, int cellW) {
                return officialCell(items.get(index), index + 1, cellW);
            }
        });
    }

    private View officialCell(final LutOfficial.Item it, int rank, int cellW) {
        LinearLayout card = Ui.clickCard(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S2,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { openDetail(it); }
                });

        FrameLayout pv = new FrameLayout(a);
        pv.setBackground(fillRound(M3.SURFACE_CONTAINER_LOWEST, Ui.R_S));
        ImageView iv = new ImageView(a);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        pv.addView(iv, new FrameLayout.LayoutParams(-1, -1));
        card.addView(pv, new LinearLayout.LayoutParams(-1, (int) (cellW * 0.66f)));
        loadThumb(it, iv);

        // 名次角标：前三名用主色，其余用三级文字
        TextView rk = Ui.text(a, "#" + rank, 11, rank <= 3 ? M3.PRIMARY : M3.TEXT_3, rank <= 3);
        rk.setGravity(Gravity.CENTER);
        rk.setPadding(Ui.dp(a, Ui.S2), Ui.dp(a, 2), Ui.dp(a, Ui.S2), Ui.dp(a, 2));
        rk.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_BTN));
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        rlp.leftMargin = Ui.dp(a, Ui.S2);
        rlp.topMargin = Ui.dp(a, Ui.S2);
        pv.addView(rk, rlp);

        TextView nm = Ui.oneLine(Ui.text(a, it.title.isEmpty() ? it.code : it.title,
                13, M3.ON_SURFACE, true));
        nm.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(nm, Ui.lpMargin(a, -1, -2, 0, Ui.S2, Ui.S2, 0));

        String meta = (it.creator.isEmpty() ? "LUMIX" : it.creator)
                + " · " + String.format(Locale.US, "%,d", it.downloads) + " 次下载";
        card.addView(Ui.oneLine(Ui.caption(a, meta)), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));

        // 归不出类的条目不显示标签 —— 满屏「其他」既没信息量又抢视线
        if (it.genre != null && !it.genre.isEmpty() && !LutGenre.OTHER.equals(it.genre)) {
            card.addView(Ui.badge(a, it.genre, Ui.TONE_NEUTRAL),
                    Ui.lpMargin(a, -2, -2, 0, Ui.S2, 0, 0));
        }
        return card;
    }

    // ---------------- 官方详情页 ----------------

    private void openDetail(final LutOfficial.Item it) {
        final FrameLayout d = new FrameLayout(a);
        d.setBackgroundColor(M3.BG);
        d.setClickable(true);

        LinearLayout col = Ui.vbox(a);
        Ui.AppBar bar = Ui.appBar(a, "LUT 详情", new Runnable() {
            @Override public void run() { closeDetail(d); }
        });
        col.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(true);
        sc.setVerticalScrollBarEnabled(false);
        LinearLayout body = Ui.vbox(a);
        int pad = Ui.dp(a, Ui.wide(a) ? Ui.S6 : Ui.S4);
        body.setPadding(pad, Ui.dp(a, Ui.S2), pad, Ui.dp(a, Ui.S7));

        // 官方样张：这是套了该 LUT 的实拍效果图，比任何文字描述都直接
        FrameLayout pv = new FrameLayout(a);
        pv.setBackground(fillRound(M3.SURFACE_CONTAINER_LOWEST, Ui.R_M));
        ImageView hero = new ImageView(a);
        hero.setScaleType(ImageView.ScaleType.CENTER_CROP);
        pv.addView(hero, new FrameLayout.LayoutParams(-1, -1));
        body.addView(pv, new LinearLayout.LayoutParams(-1, Ui.dp(a, detailPreviewHeightDp())));
        detailBody = body;
        detailPreview = pv;
        detailIsOfficial = true;
        loadHero(it, hero);

        // 名称
        LinearLayout nameCard = Ui.card(a);
        nameCard.addView(Ui.h3(a, it.title.isEmpty() ? it.code : it.title),
                new LinearLayout.LayoutParams(-1, -2));
        nameCard.addView(new Ui.Kv(a, "作者", it.creator.isEmpty() ? "LUMIX" : it.creator).view,
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        nameCard.addView(new Ui.Kv(a, "下载量", String.format(Locale.US, "%,d", it.downloads)).view,
                Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        nameCard.addView(new Ui.Kv(a, "分类", it.genre == null || it.genre.isEmpty() ? "其他" : it.genre).view,
                Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        body.addView(Ui.group(a, "名称", nameCard), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // 套用
        LinearLayout useCard = Ui.card(a);
        final TextView useBtn = Ui.button(a, "下载并套到照片", Ui.BTN_PRIMARY, null);
        useBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                downloadOfficial(it, useBtn, d, AFTER_USE);
            }
        });
        useCard.addView(useBtn, new LinearLayout.LayoutParams(-1, Ui.dp(a, Ui.TOUCH)));
        final TextView dlBtn = Ui.button(a, "只下载到本机库", Ui.BTN_SECONDARY, null);
        dlBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { downloadOfficial(it, dlBtn, null, AFTER_NONE); }
        });
        useCard.addView(dlBtn, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S2, 0, 0));
        useCard.addView(Ui.caption(a, "下载需要外网（相机热点没有外网，请连家用 Wi-Fi）。下载后 .cube 会进本机库。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        body.addView(Ui.group(a, "套用", useCard), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // 传输
        LinearLayout sendCard = Ui.card(a);
        final TextView sendBtn = Ui.button(a, "下载并写入机身槽位", Ui.BTN_SECONDARY, null);
        sendBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (labApi() == null) {
                    toast("请先连接相机 Wi-Fi（图库/传输模式）");
                    return;
                }
                downloadOfficial(it, sendBtn, d, AFTER_SEND);
            }
        });
        sendCard.addView(sendBtn, new LinearLayout.LayoutParams(-1, Ui.dp(a, Ui.TOUCH)));
        sendCard.addView(Ui.caption(a, "下载后选一个 REAL TIME LUT 槽位写进机身，机身也能直接套用这个风格。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        body.addView(Ui.group(a, "传输", sendCard), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // 详情页状态行
        detailDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        detailStatusTv = Ui.caption(a, "就绪");
        detailTone = Ui.TONE_NEUTRAL;      // 详情页状态记录同步复位
        detailText = "就绪";
        detailProgress = Ui.progress(a, true);
        detailProgress.setVisibility(View.GONE);
        LinearLayout drow = Ui.hbox(a);
        drow.addView(detailDot, new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8)));
        drow.addView(detailStatusTv, lpWeightL(Ui.S2, 1f));
        body.addView(drow, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
        body.addView(detailProgress, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, Ui.S1, 0, 0));

        sc.addView(body, new ScrollView.LayoutParams(-1, -2));
        col.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));
        d.addView(col, new FrameLayout.LayoutParams(-1, -1));
        showDetail(d);
    }

    /** 详情页叠进 root：关页面时必须一起走，否则会留下点得动但 worker 已 shutdown 的孤儿页。 */
    private void showDetail(View d) {
        if (detailRoot != null && detailRoot != d && detailRoot.getParent() != null) {
            ((ViewGroup) detailRoot.getParent()).removeView(detailRoot);
        }
        detailRoot = d;
        try {
            root.addView(d, new FrameLayout.LayoutParams(-1, -1));
            d.bringToFront();
            M3.enter(d);
        } catch (Throwable t) {
            detailRoot = null;
            detailDot = null;
            detailStatusTv = null;
            detailProgress = null;
            toast("打不开详情：" + t);
        }
    }

    // ==================== 下载 ====================

    /**
     * @param btn    触发下载的按钮（可为 null）
     * @param detail 下载完要关掉的详情页（可为 null）
     * @param after  下载完成后的动作：0 停在本页 / 1 选照片套用 / 2 写入机身槽位
     */
    private void downloadOfficial(final LutOfficial.Item it, final TextView btn,
                                  final View detail, final int after) {
        if (btn != null) { btn.setEnabled(false); btn.setText("下载中…"); }
        status(Ui.TONE_WARN, "正在下载：" + (it.title.isEmpty() ? it.code : it.title));
        detailStatus(Ui.TONE_WARN, "正在下载：" + (it.title.isEmpty() ? it.code : it.title));
        showProgress(-1);
        Diag.log("lut", "下载官方 LUT " + it.code);
        final String lutName = it.title.isEmpty() ? it.code : it.title;
        submit(new Runnable() {
            @Override public void run() {
                try {
                    final List<String> before = lutFileNames();
                    byte[] zip = LutOfficial.downloadZip(it.code);
                    final int n = LutOfficial.extractCubes(zip, lutDir(), lutName);
                    final File cube = newCubeFile(before);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            hideProgress();
                            if (btn != null) {
                                btn.setEnabled(true);
                                btn.setText(after == AFTER_SEND ? "已下载 · 选槽位" : "已下载");
                            }
                            status(Ui.TONE_OK, "已下载 " + n + " 个 .cube 到本机库");
                            detailStatus(Ui.TONE_OK, "已下载 " + n + " 个 .cube 到本机库");
                            renderLocalGrid();
                            toast("已入本机库：" + n + " 个");
                            if (after == AFTER_USE) {
                                if (detail != null) closeDetail(detail);
                                pickPhotoForLut(lutName);
                            } else if (after == AFTER_SEND) {
                                if (cube != null) {
                                    chooseSlotAndSend(cube);
                                } else {
                                    toast("没找到下载下来的 .cube，请到本机库里手动写入");
                                }
                            }
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            hideProgress();
                            if (btn != null) {
                                btn.setEnabled(true);
                                btn.setText(after == AFTER_SEND ? "下载并写入机身槽位"
                                        : (after == AFTER_USE ? "下载并套到照片" : "只下载到本机库"));
                            }
                            status(Ui.TONE_ERR, "下载失败：" + t.getMessage());
                            detailStatus(Ui.TONE_ERR, "下载失败：" + t.getMessage());
                            toast("下载失败：" + t.getMessage());
                        }
                    });
                }
            }
        });
    }

    /** 当前本机库里已有的文件名（下载前后的差集用来找新落盘的 cube）。 */
    private List<String> lutFileNames() {
        List<String> names = new ArrayList<String>();
        File[] fs = lutDir().listFiles();
        if (fs == null) return names;
        for (File f : fs) names.add(f.getName());
        return names;
    }

    /** 找刚下载下来的 .cube（找不到就退回最近修改的那个）。 */
    private File newCubeFile(List<String> before) {
        File newest = null;
        File[] fs = lutDir().listFiles();
        if (fs == null) return null;
        for (File f : fs) {
            String low = f.getName().toLowerCase(Locale.US);
            if (!low.endsWith(".cube")) continue;
            if (before != null && !before.contains(f.getName())) return f;
            if (newest == null || f.lastModified() > newest.lastModified()) newest = f;
        }
        return newest;
    }

    // ==================== 套到照片 ====================

    private void pickPhotoForLut(String lutName) {
        pickPhotoForLut(lutName, 100);
    }

    private void pickPhotoForLut(String lutName, int intensity) {
        pendingLutName = lutName;
        pendingIntensity = intensity;
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
            a.startActivityForResult(i, REQ_PICK_PHOTO);
        } catch (Throwable t) {
            pendingLutName = null;
            pendingIntensity = 100;
            toast("无法打开图片选择器：" + t);
        }
    }

    private void handlePickedPhoto(Uri uri) {
        final String lutName = pendingLutName;
        final int intensity = pendingIntensity;
        pendingLutName = null;
        pendingIntensity = 100;
        try {
            String name = "lut_src_" + System.currentTimeMillis() + ".jpg";
            File tmp = new File(a.getCacheDir(), name);
            InputStream is = a.getContentResolver().openInputStream(uri);
            FileOutputStream fos = new FileOutputStream(tmp);
            byte[] buf = new byte[16384];
            int n;
            while (is != null && (n = is.read(buf)) > 0) fos.write(buf, 0, n);
            if (is != null) is.close();
            fos.close();
            LutPicker.open(a, tmp, lutName, intensity, null);
        } catch (Throwable t) {
            toast("读取照片失败：" + t);
        }
    }

    // ==================== 相机槽位 ====================

    private LumixLabClient labApi() {
        LumixCam cam = WifiPage.currentCam();
        if (cam != null && cam.lab && cam.labApi() != null) return cam.labApi();
        return null;
    }

    private void refreshCameraSlots() {
        if (camBox == null) return;
        final LumixLabClient api = labApi();
        camBox.removeAllViews();
        if (api == null) {
            status(Ui.TONE_NEUTRAL, "未建立 LUMIX Lab Wi-Fi 会话（先在「相机」页连上相机热点）");
            renderCamDisconnected();
            return;
        }
        status(Ui.TONE_WARN, "正在读取相机 LUT 槽位…");
        detailStatus(Ui.TONE_WARN, "正在读取相机 LUT 槽位…");
        showProgress(-1);
        submit(new Runnable() {
            @Override public void run() {
                try {
                    final List<LumixLabClient.LutSlot> list = api.listLuts();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            hideProgress();
                            camSlots.clear();
                            camSlots.addAll(list);
                            status(Ui.TONE_OK, "已读取相机 LUT 槽位：" + list.size() + " 个");
                            detailStatus(Ui.TONE_OK, "已读取相机 LUT 槽位：" + list.size() + " 个");
                            renderCamSlots();
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            hideProgress();
                            status(Ui.TONE_ERR, "读取槽位失败：" + t.getMessage());
                            detailStatus(Ui.TONE_ERR, "读取槽位失败：" + t.getMessage());
                        }
                    });
                }
            }
        });
    }

    /** 没有相机会话时的空态（旋转重排也走这里，不会重新去连相机）。 */
    private void renderCamDisconnected() {
        if (camBox == null) return;
        camBox.removeAllViews();
        camBox.addView(Ui.empty(a, M3Icon.WIFI, "未连接相机",
                "连接支持 REAL TIME LUT 的机身 Wi-Fi 后，这里会列出全部用户 LUT 槽位。",
                "去连接相机", new View.OnClickListener() {
                    @Override public void onClick(View v) { WifiPage.open(a); }
                }));
    }

    private void renderCamSlots() {
        if (camBox == null) return;
        camBox.removeAllViews();
        if (camSlots.isEmpty()) {
            camBox.addView(Ui.empty(a, M3Icon.LAYERS, "没有读到槽位",
                    "点右上角刷新再试一次。", "刷新槽位", new View.OnClickListener() {
                        @Override public void onClick(View v) { refreshCameraSlots(); }
                    }));
            return;
        }
        for (final LumixLabClient.LutSlot sl : camSlots) {
            camBox.addView(camSlotRow(sl));
        }
    }

    private View camSlotRow(final LumixLabClient.LutSlot sl) {
        boolean builtin = sl.type != 3;
        String title = (builtin ? "[内置 #" + sl.id + "] " : "[位置 " + Math.max(1, sl.id - 1) + "] ")
                + (sl.empty() ? "（空槽位）" : sl.name);
        LinearLayout card = Ui.card(a);

        LinearLayout head = Ui.hbox(a);
        head.addView(Ui.dot(a, sl.empty() ? Ui.TONE_NEUTRAL : Ui.TONE_OK, 8),
                new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8)));
        TextView nm = Ui.oneLine(Ui.text(a, title, 14,
                sl.empty() ? M3.ON_SURFACE_VARIANT : M3.ON_SURFACE, !sl.empty()));
        head.addView(nm, lpWeightL(Ui.S2, 1f));
        card.addView(head, new LinearLayout.LayoutParams(-1, -2));

        if (!sl.photoStyle.isEmpty()) {
            card.addView(Ui.caption(a, "基底风格：" + sl.photoStyle),
                    Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        }

        if (!builtin) {
            LinearLayout acts = Ui.hbox(a);
            TextView write = Ui.button(a, "写入", Ui.BTN_SECONDARY, Ui.TOUCH, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    pickCubeWithMeta(sl.id);
                }
            });
            acts.addView(write, lpWeightL(0, 1f));
            if (!sl.empty()) {
                FrameLayout more = Ui.circleIconButton(a, M3Icon.MORE, M3.ON_SURFACE_VARIANT, Ui.TOUCH,
                        new View.OnClickListener() {
                            @Override public void onClick(View v) { showSlotSheet(sl); }
                        });
                acts.addView(more, Ui.lpMargin(a, Ui.dp(a, Ui.TOUCH), Ui.dp(a, Ui.TOUCH), Ui.S2, 0, 0, 0));
            }
            card.addView(acts, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        }
        return card;
    }

    private void showSlotSheet(final LumixLabClient.LutSlot sl) {
        String[] items = {"拉回到本机库", "重命名", "清空槽位"};
        int[] icons = {M3Icon.DOWNLOAD, M3Icon.EDIT, M3Icon.TRASH};
        UiDialog.sheet(a, "槽位操作", items, icons, new UiDialog.OnPick() {
            @Override public void onPicked(int index) {
                if (index == 0) pullSlotToLocal(sl);
                else if (index == 1) promptRename(sl);
                else confirmDeleteSlot(sl);
            }
        });
    }

    private void chooseSlotAndSend(final File cubeFile) {
        final LumixLabClient api = labApi();
        if (api == null) {
            toast("请先连接相机 Wi-Fi（图库/传输模式）");
            return;
        }
        final List<LumixLabClient.LutSlot> userSlots = new ArrayList<LumixLabClient.LutSlot>();
        for (LumixLabClient.LutSlot s : camSlots) if (s.type == 3) userSlots.add(s);
        if (userSlots.isEmpty()) {
            toast("尚未读取到相机用户槽位，正在刷新…");
            refreshCameraSlots();
            return;
        }
        String[] labels = new String[userSlots.size()];
        for (int i = 0; i < userSlots.size(); i++) {
            LumixLabClient.LutSlot s = userSlots.get(i);
            labels[i] = "位置 " + Math.max(1, s.id - 1) + " · " + (s.empty() ? "空槽位" : s.name);
        }
        UiDialog.sheet(a, "选择要写入的相机槽位", labels, null, new UiDialog.OnPick() {
            @Override public void onPicked(int index) {
                if (index < 0 || index >= userSlots.size()) return;
                sendFileToSlot(cubeFile, userSlots.get(index).id);
            }
        });
    }

    private void sendFileToSlot(final File cubeFile, final int lutId) {
        final LumixLabClient api = labApi();
        if (api == null) return;
        showProgress(0);
        status(Ui.TONE_WARN, "正在上传 " + cubeFile.getName() + " → 槽位 " + lutId + " …");
        detailStatus(Ui.TONE_WARN, "正在上传 " + cubeFile.getName() + " → 槽位 " + lutId + " …");
        submit(new Runnable() {
            @Override public void run() {
                try {
                    byte[] data = readFileBytes(cubeFile);
                    String baseName = cubeFile.getName();
                    int dot = baseName.lastIndexOf('.');
                    if (dot > 0) baseName = baseName.substring(0, dot);
                    if (baseName.length() > 16) baseName = baseName.substring(0, 16);
                    api.uploadLut(baseName, data, lutId, new LumixLabClient.LutProgress() {
                        @Override public void onChunk(final int sent, final int total, final int c, final int tc) {
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    int pct = total > 0 ? (sent * 100 / total) : 0;
                                    showProgress(pct);
                                    status(Ui.TONE_WARN, "上传中 " + pct + "%（分块 " + c + "/" + tc + "）");
                                    detailStatus(Ui.TONE_WARN, "上传中 " + pct + "%（分块 " + c + "/" + tc + "）");
                                }
                            });
                        }
                    });
                    ui.post(new Runnable() {
                        @Override public void run() {
                            hideProgress();
                            status(Ui.TONE_OK, "已写入相机槽位 " + lutId);
                            detailStatus(Ui.TONE_OK, "已写入相机槽位 " + lutId);
                            toast("已写入相机槽位！");
                            refreshCameraSlots();
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            hideProgress();
                            status(Ui.TONE_ERR, "上传失败：" + t.getMessage());
                            detailStatus(Ui.TONE_ERR, "上传失败：" + t.getMessage());
                            toast("上传失败：" + t.getMessage());
                        }
                    });
                }
            }
        });
    }

    private void pullSlotToLocal(final LumixLabClient.LutSlot sl) {
        final LumixLabClient api = labApi();
        if (api == null) return;
        status(Ui.TONE_WARN, "正在从相机下载 " + sl.name + " …");
        detailStatus(Ui.TONE_WARN, "正在从相机下载 " + sl.name + " …");
        submit(new Runnable() {
            @Override public void run() {
                try {
                    byte[] data = api.downloadLutFile(sl.id);
                    String safe = (sl.name == null || sl.name.isEmpty() ? ("cam_slot_" + sl.id) : sl.name)
                            .replaceAll("[^0-9A-Za-z_\\-\\u4e00-\\u9fa5]", "_");
                    File out = new File(lutDir(), safe + ".cube");
                    FileOutputStream fos = new FileOutputStream(out);
                    fos.write(data);
                    fos.close();
                    ui.post(new Runnable() {
                        @Override public void run() {
                            status(Ui.TONE_OK, "已拉回本机库：" + out.getName());
                            detailStatus(Ui.TONE_OK, "已拉回本机库：" + out.getName());
                            renderLocalGrid();
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            status(Ui.TONE_ERR, "拉回失败：" + t.getMessage());
                            detailStatus(Ui.TONE_ERR, "拉回失败：" + t.getMessage());
                        }
                    });
                }
            }
        });
    }

    private void promptRename(final LumixLabClient.LutSlot sl) {
        final LumixLabClient api = labApi();
        if (api == null) return;
        UiDialog.input(a, "重命名相机 LUT（限 ASCII 短名）", "例如 MyFilmLook", sl.name,
                new UiDialog.OnText() {
                    @Override public void onText(String s) {
                        final String nn = s == null ? "" : s.trim();
                        if (nn.isEmpty()) {
                            toast("名称不能为空");
                            return;
                        }
                        submit(new Runnable() {
                            @Override public void run() {
                                try {
                                    api.renameLut(sl.id, nn);
                                    ui.post(new Runnable() {
                                        @Override public void run() { refreshCameraSlots(); }
                                    });
                                } catch (final Throwable t) {
                                    ui.post(new Runnable() {
                                        @Override public void run() {
                                            status(Ui.TONE_ERR, "改名失败：" + t.getMessage());
                                            detailStatus(Ui.TONE_ERR, "改名失败：" + t.getMessage());
                                        }
                                    });
                                }
                            }
                        });
                    }
                });
    }

    private void confirmDeleteSlot(final LumixLabClient.LutSlot sl) {
        UiDialog.confirm(a, "清空机身 LUT 槽位",
                "位置 " + Math.max(1, sl.id - 1) + " 里的「" + sl.name + "」会被清空，机身不再保留这个风格。",
                "清空", new Runnable() {
                    @Override public void run() { deleteCamSlot(sl); }
                }, "取消", null);
    }

    private void deleteCamSlot(final LumixLabClient.LutSlot sl) {
        final LumixLabClient api = labApi();
        if (api == null) return;
        submit(new Runnable() {
            @Override public void run() {
                try {
                    api.deleteLut(sl.id);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            toast("已清空槽位");
                            refreshCameraSlots();
                        }
                    });
                } catch (final Throwable t) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            status(Ui.TONE_ERR, "清空失败：" + t.getMessage());
                            detailStatus(Ui.TONE_ERR, "清空失败：" + t.getMessage());
                        }
                    });
                }
            }
        });
    }

    // ==================== 文件 / 图片 ====================

    /** 导入前先选 LUT 类型 / 色彩空间，再打开文件选择器；取消不改任何状态。 */
    private void pickCubeWithMeta(final int slot) {
        pendingUploadSlot = -1;
        LutMeta.pick(a, new LutMeta.OnPicked() {
            @Override public void onPicked(int type, String space) {
                pendingImportType = type;
                pendingImportSpace = space;
                pendingUploadSlot = slot;
                pickCube();
            }
        });
    }

    private void pickCube() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            a.startActivityForResult(i, REQ_IMPORT_CUBE);
        } catch (Throwable t) {
            toast("无法打开文件选择器：" + t);
        }
    }

    private void handlePickedFile(Uri uri) {
        try {
            String name = uri.getLastPathSegment();
            if (name == null) name = "imported_" + System.currentTimeMillis() + ".cube";
            int s1 = name.lastIndexOf('/'); if (s1 >= 0) name = name.substring(s1 + 1);
            int s2 = name.lastIndexOf(':'); if (s2 >= 0) name = name.substring(s2 + 1);
            if (!name.contains(".")) name = name + ".cube";
            File dest = new File(lutDir(), name);
            InputStream is = a.getContentResolver().openInputStream(uri);
            FileOutputStream fos = new FileOutputStream(dest);
            byte[] buf = new byte[16384];
            int n;
            while (is != null && (n = is.read(buf)) > 0) fos.write(buf, 0, n);
            if (is != null) is.close();
            fos.close();
            LutMeta.put(a, dest.getName(), pendingImportType, pendingImportSpace);
            String tag = LutMeta.shortLabel(new LutMeta.Meta(pendingImportType, pendingImportSpace));
            renderLocalGrid();
            if (pendingUploadSlot >= 0 && dest.getName().toLowerCase(Locale.US).endsWith(".cube")) {
                int slot = pendingUploadSlot;
                pendingUploadSlot = -1;
                sendFileToSlot(dest, slot);
            } else {
                pendingUploadSlot = -1;
                status(Ui.TONE_OK, "已加入本机 LUT 库：" + dest.getName() + "（" + tag + "）");
                toast("已加入本机 LUT 库：" + dest.getName());
            }
        } catch (Throwable t) {
            status(Ui.TONE_ERR, "导入失败：" + t.getMessage());
            toast("导入失败：" + t);
        }
    }

    private void loadThumb(final LutOfficial.Item it, final ImageView iv) {
        final String url = LutOfficial.thumbUrl(it);
        if (url.isEmpty()) {
            Diag.log("lut", "缩略图为空：code=" + it.code + " thumbPath=\"" + it.thumbPath + "\"");
            return;
        }
        if (!registerImageWaiter(url, iv)) return;   // 命中缓存 / 同一张图已经在下载
        thumbPool.execute(new Runnable() {
            @Override public void run() {
                try {
                    final byte[] b = LutOfficial.downloadImage(url);
                    final Bitmap bm = BitmapFactory.decodeByteArray(b, 0, b.length);
                    if (bm != null) {
                        Diag.log("lut", "缩略图 ok " + b.length + "B ← " + url);
                        finishImage(url, bm);
                    } else {
                        Diag.log("lut", "缩略图解不出来 " + b.length + "B ← " + url
                                + " 头部=" + head(b));
                        finishImage(url, null);
                    }
                } catch (Throwable t) {
                    Diag.log("lut", "缩略图失败 ← " + url + " ：" + t);
                    finishImage(url, null);
                }
            }
        });
    }

    /**
     * 登记一张还没下载的网络图。
     *
     * @return true = 需要发起下载；false = 已命中缓存（当场贴好了）或同一张图正在下载。
     */
    private boolean registerImageWaiter(String url, ImageView iv) {
        if (url == null || url.isEmpty() || iv == null) return false;
        synchronized (imgCache) {
            Bitmap c = imgCache.get(url);
            if (c != null) {
                try { iv.setImageBitmap(c); } catch (Throwable ignored) { }
                return false;
            }
        }
        boolean start;
        synchronized (imgWaiters) {
            start = imgInflight.add(url);
            List<ImageView> l = imgWaiters.get(url);
            if (l == null) { l = new ArrayList<ImageView>(); imgWaiters.put(url, l); }
            l.add(iv);
        }
        return start;
    }

    /**
     * 下载完成：进缓存并贴给所有等这张图的 ImageView。
     *
     * <p>旋转重排会重建卡片，同一张图可能同时挂在好几个 ImageView 上（旧的已摘掉、新的刚建好），
     * 所以结果要一次性发给所有等待者，不能只给最后一个。</p>
     */
    private void finishImage(final String url, final Bitmap bm) {
        List<ImageView> waiters;
        synchronized (imgWaiters) {
            imgInflight.remove(url);
            waiters = imgWaiters.remove(url);
        }
        if (bm == null) return;          // 失败：放掉这把锁，下次重画时还能重试
        synchronized (imgCache) {
            if (imgCache.size() > 160) imgCache.clear();   // 别让缓存无限长
            imgCache.put(url, bm);
        }
        if (waiters == null) return;
        ui.post(new Runnable() {
            @Override public void run() {
                for (ImageView v : waiters) {
                    if (v == null) continue;
                    try { v.setImageBitmap(bm); } catch (Throwable ignored) { }
                }
            }
        });
    }

    /** 取响应体前 40 字节的可打印形式，用于判断到底拿回了什么（HTML 错误页 / JSON / 真图片）。 */
    private static String head(byte[] b) {
        if (b == null) return "null";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(b.length, 40); i++) {
            int c = b[i] & 0xff;
            sb.append(c >= 32 && c < 127 ? (char) c : '.');
        }
        return sb.toString();
    }

    private void loadHero(final LutOfficial.Item it, final ImageView iv) {
        final String url = LutOfficial.thumbUrl(it);
        if (url.isEmpty()) return;
        if (!registerImageWaiter(url, iv)) return;   // 命中缓存 / 同一张图已经在下载
        new Thread(new Runnable() {
            @Override public void run() {
                Bitmap bm = null;
                try {
                    final byte[] b = LutOfficial.downloadImage(url);
                    bm = BitmapFactory.decodeByteArray(b, 0, b.length);
                } catch (Throwable ignored) { }
                finishImage(url, bm);
            }
        }, "lut-hero").start();
    }

    private final ExecutorService thumbPool = Executors.newFixedThreadPool(3);

    // ==================== 工具 ====================

    private File lutDir() {
        File d = new File(a.getFilesDir(), "luts");
        if (!d.exists()) d.mkdirs();
        ensureSampleCube(d);
        return d;
    }

    /** 首次进入内置一条标准 17^3 青橙胶片 .cube，方便直接实测写入机身。 */
    private static void ensureSampleCube(File dir) {
        File sample = new File(dir, "TealOrange_17.cube");
        if (sample.exists()) return;
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("TITLE \"darkroom TealOrange\"\nLUT_3D_SIZE 17\n");
            for (int b = 0; b < 17; b++) {
                for (int g = 0; g < 17; g++) {
                    for (int r = 0; r < 17; r++) {
                        float rf = r / 16f, gf = g / 16f, bf = b / 16f;
                        float lum = 0.299f * rf + 0.587f * gf + 0.114f * bf;
                        float nr = clamp01(rf + (lum > 0.5f ? 0.05f : -0.03f));
                        float ng = clamp01(gf * 0.98f + 0.01f);
                        float nb = clamp01(bf + (lum < 0.5f ? 0.06f : -0.04f));
                        sb.append(String.format(Locale.US, "%.5f %.5f %.5f\n", nr, ng, nb));
                    }
                }
            }
            FileOutputStream fos = new FileOutputStream(sample);
            fos.write(sb.toString().getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) { }
    }

    private static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }

    private static String stripExt(String n) {
        if (n == null) return "";
        int i = n.lastIndexOf('.');
        return i > 0 ? n.substring(0, i) : n;
    }

    private static byte[] readFileBytes(File f) throws Exception {
        FileInputStream fis = new FileInputStream(f);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
        fis.close();
        return bos.toByteArray();
    }

    /** 提示统一走页内暗色提示条（UiDialog.snack），不再用系统 Toast。 */
    private void toast(String s) {
        try {
            UiDialog.snack(a, s);
        } catch (Throwable ignored) { }
    }
}
