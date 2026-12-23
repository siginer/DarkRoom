package com.fish.lumixhub;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.fish.PhotoPicker;
import com.fish.lumixhub.wifi.CamFile;
import com.fish.lumixhub.wifi.LumixCam;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.Executors;

/**
 * 相机相册：日期分组 + 网格缩略图 + 大图预览 + 长按多选。
 *
 * 缩略图走相机 :50001 的 DT/DL 或 Lab 的 /media/gallery/thumbnail，单线程串行拉取，LruCache 缓存；不依赖 Lab 的图片库。
 *
 * <p>0.5.45 界面层改造：筛选用 {@link Ui#chip}、格式切换用分段控件、日期分组用
 * {@link Ui#label}、网格列数按屏宽自适应、选择模式给一条明确的操作条、
 * 预览页给「上一张 / 下一张 / 下载 / 更多操作」和加载失败兜底。
 * 缩略图缓存、线程池、相机接口调用全部保持原样。</p>
 */
public final class CamGallery {

    public interface Listener {
        void onDownload(CamFile f, boolean raw);
        void onDownloadSelected(List<CamFile> files);
        /** 「合成所选」：把这批照片交给 HDR 合成（未下载的会先下载）。 */
        void onComposeSelected(List<CamFile> files);
        /** 进入/退出多选：宿主页据此隐藏预览条 / 下载控制卡，把屏幕让给网格。 */
        default void onSelectionModeChanged(boolean selecting) { }
    }

    private final Activity a;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final LinearLayout root;
    private final LinearLayout chipRow;
    private final TextView countTv;
    private final LinearLayout content;
    private final LinearLayout selectionBar;
    private final TextView selectionTv;
    /** 多选操作条按钮：主按钮上带已选数量（与本机相册 / 选片页同一套文案口径）。 */
    private final TextView composeSelBtn;
    private final TextView downloadSelBtn;
    /** 网格滚动容器：顶部工具条不跟着滚，选择操作条常驻可见。 */
    private ScrollView gridScroll;

    private final List<CamFile> all = new ArrayList<>();
    private final Set<String> selected = new HashSet<>();
    /** 上次铺网格时的容器宽度：宽度变了才重排。 */
    private int lastGridWidth;
    /** 上次铺网格时的列数：方向变了但像素宽度没变时靠它判断要不要重排。 */
    private int lastCols;
    private final Map<String, TextView> checks = new LinkedHashMap<>();
    private final LruCache<String, Bitmap> cache;
    // 相机媒体接口一次只处理一个请求，两个线程并发会把两个 worker 都卡死。
    private final ExecutorService pool = Executors.newFixedThreadPool(1);
    // 已下载到本机的文件解码不能排在相机请求后面：相机一慢，本地缩略图也被堵住。
    private final ExecutorService localPool = Executors.newFixedThreadPool(2);
    private final Set<String> loading = Collections.synchronizedSet(new HashSet<String>());

    private LumixCam cam;
    private String filter = "all";
    private int displayLimit = 80;
    private boolean selecting;
    private FrameLayout detail;
    /** close() 之后线程池已终止，任何再提交缩略图任务都会抛 RejectedExecutionException。 */
    private volatile boolean closed;
    /** 缩略图队列暂停：看大图或下载时先让出相机，避免排在几十张缩略图后面。 */
    private volatile boolean thumbPaused;

    /**
     * 缩略图缓存做成静态：相机相册是个反复开关的页面，实例级缓存一关就全丢，
     * 导致每次进来都要从相机重拉二十多张缩略图（真机上就是「点进去要等好久」）。
     */
    private static LruCache<String, Bitmap> sharedThumbCache;

    private static synchronized LruCache<String, Bitmap> thumbCache() {
        if (sharedThumbCache == null) {
            int cacheSize = (int) (Runtime.getRuntime().maxMemory() / 10);
            sharedThumbCache = new LruCache<String, Bitmap>(cacheSize) {
                @Override protected int sizeOf(String key, Bitmap value) {
                    return value.getByteCount();
                }
            };
        }
        return sharedThumbCache;
    }

    public CamGallery(Activity act, Listener l) {
        this.a = act;
        this.listener = l;
        cache = thumbCache();
        root = Ui.vbox(a);
        root.setBackgroundColor(M3.BG);

        // 顶部：计数 + 「选择」入口（和计数排在同一行，不再孤零零挂在右上）
        LinearLayout header = Ui.hbox(a);
        countTv = Ui.caption(a, "0 张");
        Ui.oneLine(countTv);
        header.addView(countTv, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView selBtn = Ui.button(a, "选择", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { enterSelection(); }
        });
        header.addView(selBtn, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        root.addView(header, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // 筛选芯片：横向可滚动，窄屏挤不下时直接滑，不裁切
        HorizontalScrollView chipScroll = new HorizontalScrollView(a);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipScroll.setFillViewport(false);
        chipRow = Ui.hbox(a);
        chipScroll.addView(chipRow, new HorizontalScrollView.LayoutParams(-2, -2));
        root.addView(chipScroll, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));

        // 多选操作条：压成两行紧凑卡片（一行完成 已选/全选/今天/取消，一行 合成/下载），
        // 竖屏选照片时不再占据超过半屏；预览条与下载控制卡由宿主在选照片时隐藏。
        selectionBar = Ui.card(a, M3.SURFACE_CONTAINER_HIGH, Ui.R_M, Ui.S2);
        selectionBar.setOrientation(LinearLayout.VERTICAL);
        selectionBar.setVisibility(View.GONE);

        LinearLayout selHead = Ui.hbox(a);
        selectionTv = Ui.text(a, "已选 0 张", PhotoPicker.PickerKit.SP_BODY, M3.ON_SURFACE, true);
        selHead.addView(selectionTv, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView selectAll = Ui.textAction(a, "全选", new View.OnClickListener() {
            @Override public void onClick(View v) { selectAllVisible(); }
        });
        selectAll.setMinHeight(Ui.dp(a, Ui.TOUCH));
        selHead.addView(selectAll, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        TextView selectToday = Ui.textAction(a, "今天", new View.OnClickListener() {
            @Override public void onClick(View v) { selectTodayOnly(); }
        });
        selectToday.setMinHeight(Ui.dp(a, Ui.TOUCH));
        selHead.addView(selectToday, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        TextView cancel = Ui.textAction(a, "取消", new View.OnClickListener() {
            @Override public void onClick(View v) { exitSelection(); }
        });
        cancel.setMinHeight(Ui.dp(a, Ui.TOUCH));
        cancel.setTextColor(M3.ON_SURFACE_VARIANT);
        selHead.addView(cancel, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        selectionBar.addView(selHead, new LinearLayout.LayoutParams(-1, -2));

        // 「合成所选」放在「下载所选」左边：勾几张直接合成，不用再进 HDR 页重选
        composeSelBtn = Ui.button(a, "合成所选", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) {
                List<CamFile> list = new ArrayList<>();
                for (CamFile f : all) if (selected.contains(f.id)) list.add(f);
                if (list.size() < 2) {
                    UiDialog.snack(a, "至少选 2 张才能合成");
                    return;
                }
                if (listener != null) listener.onComposeSelected(list);
                exitSelection();
            }
        });
        downloadSelBtn = Ui.button(a, "下载所选", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) {
                List<CamFile> list = new ArrayList<>();
                for (CamFile f : all) if (selected.contains(f.id)) list.add(f);
                if (!list.isEmpty() && listener != null) listener.onDownloadSelected(list);
                exitSelection();
            }
        });
        selectionBar.addView(Ui.buttonRow(a, composeSelBtn, downloadSelBtn),
                Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S2, 0, 0));
        root.addView(selectionBar, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // 网格
        gridScroll = new ScrollView(a);
        gridScroll.setFillViewport(false);
        gridScroll.setVerticalScrollBarEnabled(false);
        content = Ui.vbox(a);
        gridScroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        root.addView(gridScroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        // 容器宽度变了（旋转 / 宽窄屏切换）：按新宽度重排网格，多选和滚动位置留住
        content.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                  int ol, int ot, int or, int ob) {
                checkGridWidth();
            }
        });

        buildChips();
    }

    public View view() { return root; }

    public void setCam(LumixCam c) { cam = c; }

    public void setFiles(List<CamFile> files) {
        all.clear();
        if (files != null) all.addAll(files);
        displayLimit = 80;
        selected.clear();
        checks.clear();
        exitSelection();
        rebuild();
    }

    /**
     * 后台补全图库：保留当前选中项与滚动位置，不打断用户正在做的多选 / 浏览。
     * 与 {@link #setFiles} 的区别是「同一批照片追加更多」，不是换了一批。
     */
    public void updateFiles(List<CamFile> files) {
        if (closed) return;
        int scrollY = gridScroll != null ? gridScroll.getScrollY() : 0;
        all.clear();
        if (files != null) all.addAll(files);
        java.util.Set<String> ids = new HashSet<String>();
        for (CamFile f : all) if (f != null) ids.add(f.id);
        selected.retainAll(ids);
        displayLimit = Math.max(displayLimit, 80);
        checks.clear();
        pendingScrollY = scrollY;
        rebuild();
        updateSelectionUi();
        if (selecting && selected.isEmpty()) exitSelection();
    }

    public boolean isSelecting() { return selecting; }

    private void notifySelectionMode(boolean on) {
        if (listener == null) return;
        try { listener.onSelectionModeChanged(on); } catch (Throwable ignored) { }
    }

    public void close() {
        closed = true;
        closeDetail();
        try { pool.shutdownNow(); } catch (Throwable ignored) { }
        try { localPool.shutdownNow(); } catch (Throwable ignored) { }
    }

    public boolean hasDetail() { return detail != null; }

    public void closeDetail() {
        if (detail != null) {
            // 关掉就要把重排登记注销掉，否则视图留在表里会被回调到
            try { M3.clearRotatable(detail); } catch (Throwable ignored) { }
            try {
                ViewGroup p = (ViewGroup) detail.getParent();
                if (p != null) p.removeView(detail);
            } catch (Throwable ignored) { }
            detail = null;
        }
        detailBottom = null;
        detailRow = null;
        if (thumbPaused) setThumbPaused(false);
    }

    /** 暂停/恢复网格缩略图加载；恢复时重排一次接上还没加载的格子。 */
    public void setThumbPaused(final boolean paused) {
        if (thumbPaused == paused) return;
        thumbPaused = paused;
        if (!paused && !closed) {
            ui.post(new Runnable() {
                @Override public void run() {
                    if (!closed && !thumbPaused) rebuild();
                }
            });
        }
    }

    /**
     * 容器宽度变了（旋转 / 宽窄屏切换）就按新宽度重排网格。
     *
     * <p>★ 这里比的是「实际布局宽度」：横竖屏切换后页面重新测量，宽度变了才重排，
     * 否则列数还停在旧方向的宽度上，格子就会被切掉一半。</p>
     */
    private void checkGridWidth() {
        try {
            int w = content.getWidth();
            if (w <= 0) return;
            int want = colsFor(w);
            // 宽度变了要重排；宽度没变但方向变了（screenWidthDp 跨过宽屏阈值）列数也要重算
            if (w == lastGridWidth && want == lastCols) return;
            lastGridWidth = w;
            lastCols = want;
            // 重建会改内容高度：先把当前滚动位置记下来，重建完再放回去
            pendingScrollY = gridScroll != null ? gridScroll.getScrollY() : 0;
            rebuild();
        } catch (Throwable ignored) { }
    }

    /** 待恢复的滚动位置：内容高度变了，要在下一趟布局之后再定位回去。 */
    private int pendingScrollY = -1;

    private void restorePendingScroll() {
        if (pendingScrollY < 0 || gridScroll == null) return;
        final int y = pendingScrollY;
        pendingScrollY = -1;
        try {
            gridScroll.post(new Runnable() {
                @Override public void run() {
                    try { if (gridScroll != null) gridScroll.scrollTo(0, y); }
                    catch (Throwable ignored) { }
                }
            });
        } catch (Throwable ignored) { }
    }

    /**
     * 旋转 / 宽窄屏切换后就地重排网格。
     *
     * <p>★ 和 {@link #setFiles} 的区别：{@code setFiles} 是「换了一批文件」，会把多选清掉；
     * 这里只是「宽度变了，列数要重算」，所以多选集合、滚动位置都要留着，
     * 缩略图也走已有的内存缓存，不重新去相机拉。</p>
     *
     * <p>只重排视图：不碰相机连接、不重新读图库、不动用户正在进行的操作。</p>
     */
    public void relayout() {
        if (closed) return;
        try {
            // 多选集合记下来：selected / selecting 是实例字段，重建格子本身不会丢，
            // 这里显式接回去，语义上「旋转不打断用户正在做的多选」更清楚。
            final Set<String> keepSel = new HashSet<String>(selected);
            final boolean keepMode = selecting;

            // ★ 方向变了：列数目标（宽屏 140dp / 窄屏 100dp）跟着变，
            // 这里把上一次的列数记录作废，下一趟布局就会按新宽度重排一次。
            // 不在这里直接重建：旋转那一刻容器可能还是旧方向的尺寸，
            // 那样会排出「旧宽度 + 新方向目标」的错位网格。
            // 真正的重排由 content 的布局回调完成（旋转后必然会有一次重新测量）。
            lastCols = -1;

            // 多选接回去（重建格子时是按 selected / selecting 画勾的）
            selected.clear();
            selected.addAll(keepSel);
            selecting = keepMode;
            selectionBar.setVisibility(keepMode ? View.VISIBLE : View.GONE);
            notifySelectionMode(keepMode);
            updateSelectionUi();
        } catch (Throwable t) {
            Diag.log("ui", "相机相册重排失败：" + t);
        }
    }

    /** 刷新完图库回到顶部（原来由外层 ScrollView 负责，现在滚动容器在组件内部）。 */
    public void scrollToTop() {
        try {
            if (gridScroll == null) return;
            gridScroll.scrollTo(0, 0);
            gridScroll.post(new Runnable() {
                @Override public void run() {
                    try { if (gridScroll != null) gridScroll.scrollTo(0, 0); } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable ignored) { }
    }

    // ---------------- 顶部筛选 ----------------

    /** 供相册页在切换「下载格式」时同步筛选，避免选中项根本没有对应通道。 */
    public void setFilter(String key) {
        if (key == null || key.isEmpty()) key = "all";
        filter = key;
        buildChips();
        rebuild();
    }

    private void buildChips() {
        chipRow.removeAllViews();
        addChip("全部", "all");
        addChip("JPG", "jpg");
        addChip("RAW", "raw");
        addChip("视频", "video");
        addChip("未下载", "undownloaded");
    }

    private void addChip(String label, final String key) {
        final boolean on = key.equals(filter);
        TextView c = Ui.chip(a, label, on);
        // ★ 触摸目标不小于 44dp：Ui.chip 默认只有 40dp，筛选芯片是这一页的主要入口，
        //   不能比旁边的按钮更难点。
        c.setMinHeight(Ui.dp(a, Ui.TOUCH));
        c.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                filter = key;
                buildChips();
                rebuild();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = Ui.dp(a, Ui.S2);
        chipRow.addView(c, lp);
    }

    // ---------------- 网格 ----------------

    /** 重建排队标记：同一趟布局里只排一次，避免反复 post。 */
    private boolean rebuildQueued;

    /**
     * 重建网格。
     *
     * <p>★ 布局过程中绝不能改子视图：addView 触发的 requestLayout() 会被 ViewRootImpl 吞掉，
     * 新加的子视图停在 0×0（网格整片空白）。所以布局过程中只排队，等这一趟走完再重建。</p>
     */
    private void rebuild() {
        if (content.isInLayout()) {
            if (rebuildQueued) return;
            rebuildQueued = true;
            content.post(new Runnable() {
                @Override public void run() {
                    rebuildQueued = false;
                    rebuild();
                }
            });
            return;
        }
        rebuildInner();
    }

    private void rebuildInner() {
        content.removeAllViews();
        checks.clear();
        List<CamFile> list = filtered();
        String sz = totalSize(list);
        countTv.setText(list.size() + " 张"
                + (all.size() != list.size() ? " / 共 " + all.size() : "")
                + (sz.isEmpty() ? "" : " · " + sz));

        final boolean hasMore = list.size() > displayLimit;
        List<CamFile> visible = hasMore ? list.subList(0, displayLimit) : list;
        Map<String, List<CamFile>> groups = new LinkedHashMap<>();
        for (CamFile f : visible) {
            String k = dateKey(f);
            List<CamFile> g = groups.get(k);
            if (g == null) { g = new ArrayList<>(); groups.put(k, g); }
            g.add(f);
        }
        if (groups.isEmpty()) {
            // 相机里一张都没有 vs. 筛选没命中：两种空态说清楚，不要都写「没有照片」
            if (all.isEmpty()) {
                content.addView(Ui.empty(a, M3Icon.PHOTO, "相机里还没有照片",
                        "读取完成后会显示在这里", null, null),
                        new LinearLayout.LayoutParams(-1, -2));
            } else {
                content.addView(Ui.empty(a, M3Icon.FILTER, "没有符合条件的照片",
                        "换个筛选条件试试", null, null),
                        new LinearLayout.LayoutParams(-1, -2));
            }
            restorePendingScroll();
            return;
        }

        int avail = availWidth();
        int cols = colsFor(avail);
        lastGridWidth = avail;
        lastCols = cols;
        int gap = Ui.dp(a, PhotoPicker.PickerKit.GRID_GAP);
        int size = (avail - gap * (cols - 1)) / cols;
        if (size < Ui.dp(a, 64)) size = Ui.dp(a, 64);

        for (Map.Entry<String, List<CamFile>> e : groups.entrySet()) {
            // 日期分组：分组标签 + 计数
            LinearLayout h = Ui.hbox(a);
            h.addView(Ui.label(a, formatDate(e.getKey())), new LinearLayout.LayoutParams(-2, -2));
            h.addView(Ui.caption(a, e.getValue().size() + " 张"),
                    Ui.lpMargin(a, -2, -2, Ui.S2, 0, 0, 0));
            content.addView(h, Ui.lpMargin(a, -1, -2, 0, Ui.S5, 0, Ui.S2));

            List<CamFile> g = e.getValue();
            for (int i = 0; i < g.size(); i += cols) {
                LinearLayout row = Ui.hbox(a);
                row.setGravity(Gravity.TOP);
                for (int c = 0; c < cols; c++) {
                    int idx = i + c;
                    if (idx < g.size()) {
                        View cell = cell(g.get(idx), size);
                        row.addView(cell, new LinearLayout.LayoutParams(size, size));
                    } else {
                        View spacer = new View(a);
                        row.addView(spacer, new LinearLayout.LayoutParams(size, size));
                    }
                    if (c < cols - 1) {
                        View gapView = new View(a);
                        row.addView(gapView, new LinearLayout.LayoutParams(gap, 1));
                    }
                }
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                rlp.bottomMargin = gap;
                content.addView(row, rlp);
            }
        }
        if (hasMore) {
            TextView more = Ui.button(a, "继续加载后 80 张（剩余 " + (list.size() - displayLimit) + " 张）",
                    Ui.BTN_GHOST, new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            displayLimit += 80;
                            rebuild();
                        }
                    });
            content.addView(more, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S5, 0, Ui.S5));
        }
        // 内容高度变了：把重建前的滚动位置放回去
        restorePendingScroll();
    }

    /** 网格可用宽度：优先用真实布局宽度，拿不到时按屏宽减页面边距估算。 */
    private int availWidth() {
        try {
            // 网格容器的实测宽度：和 checkGridWidth() 同一个口径，
            // 不然两个宽度各记各的，会来回触发重建
            int w = content.getWidth();
            if (w > 0) return w;
        } catch (Throwable ignored) { }
        try {
            int w = root.getWidth() - root.getPaddingLeft() - root.getPaddingRight();
            if (w > 0) return w;
        } catch (Throwable ignored) { }
        int screen = Ui.screenWidthPx(a);
        // 宿主（CameraFilesPage）左右留白与 PickerKit.padH 同口径，兜底估算保持一致
        int fallback = screen - PhotoPicker.PickerKit.padH(a) * 2;
        return fallback > 0 ? fallback : Ui.dp(a, 320);
    }

    /**
     * 列数：与本机相册 / 专业调色选片页同一套口径（{@link PhotoPicker.PickerKit#colsForAvailPx}）：
     * 手机 3 列，折叠屏 5 列，平板 / 宽屏 6 列；格子宽度按实际可用宽度回填，一行正好铺满。
     */
    private int colsFor(int availPx) {
        return PhotoPicker.PickerKit.colsForAvailPx(a, availPx);
    }

    private View cell(final CamFile f, int size) {
        final FrameLayout box = new FrameLayout(a);
        box.setClipToOutline(true);

        final ImageView iv = new ImageView(a);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        box.addView(iv, new FrameLayout.LayoutParams(-1, -1));

        // 占位：图标 + 文案（加载中 / 视频 / 无缩略图）
        LinearLayout phBox = Ui.vbox(a);
        phBox.setGravity(Gravity.CENTER);
        M3Icon phIcon = new M3Icon(a, f.video ? M3Icon.PLAY : M3Icon.PHOTO);
        phIcon.setColor(M3.TEXT_3);
        phBox.addView(phIcon, new LinearLayout.LayoutParams(Ui.dp(a, 22), Ui.dp(a, 22)));
        final TextView phText = Ui.caption(a, f.video ? "视频" : "加载中…");
        phText.setGravity(Gravity.CENTER);
        phBox.addView(phText, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        box.addView(phBox, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));

        // 底部：文件名 + 时间/大小遮罩条（与本机相册 / 专业调色选片页同一套组件）
        LinearLayout cap = PhotoPicker.PickerKit.captionBar(a, f.name, captionMeta(f));
        box.addView(cap, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        // 右上角角标：已下载 / RAW / 视频（避开左上角勾选标记）
        LinearLayout topEnd = Ui.hbox(a);
        topEnd.setGravity(Gravity.CENTER_VERTICAL);
        if (downloaded(f)) {
            TextView done = Ui.text(a, "✓", 9, M3.BG, true);
            done.setGravity(Gravity.CENTER);
            GradientDrawable dg = new GradientDrawable();
            dg.setShape(GradientDrawable.OVAL);
            dg.setColor(M3.OK);
            done.setBackground(dg);
            topEnd.addView(done, new LinearLayout.LayoutParams(Ui.dp(a, 18), Ui.dp(a, 18)));
        }
        String tag = f.rawUrl != null ? "RAW" : (f.video ? "视频" : null);
        if (tag != null) {
            TextView b = Ui.badge(a, tag, Ui.TONE_NEUTRAL);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-2, -2);
            if (topEnd.getChildCount() > 0) blp.leftMargin = Ui.dp(a, Ui.S1);
            topEnd.addView(b, blp);
        }
        if (topEnd.getChildCount() > 0) {
            FrameLayout.LayoutParams telp = new FrameLayout.LayoutParams(-2, -2,
                    Gravity.TOP | Gravity.END);
            telp.topMargin = Ui.dp(a, Ui.S2);
            telp.rightMargin = Ui.dp(a, Ui.S2);
            box.addView(topEnd, telp);
        }

        // 勾选标记：左上角圆形徽标；多选时未选为空心圈、选中为高亮描边 + ✓
        final TextView check = PhotoPicker.PickerKit.addCheck(box);
        checks.put(f.id, check);
        PhotoPicker.PickerKit.applyTileState(box, selected.contains(f.id), selecting, check);

        box.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (selecting) toggle(f, check);
                else openDetail(f);
            }
        });
        box.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                if (!selecting) {
                    selecting = true;
                    selectionBar.setVisibility(View.VISIBLE);
                    notifySelectionMode(true);
                    refreshChecks();
                }
                toggle(f, check);
                return true;
            }
        });

        loadThumb(f, iv, phBox, phText);
        return box;
    }

    /** 重画勾选标记与卡片选中态（圆角高亮描边 + 左上角勾选标记，共用 PickerKit）。 */
    private void updateCheck(TextView v, boolean on) {
        if (v == null) return;
        View tile = v.getParent() instanceof View ? (View) v.getParent() : null;
        PhotoPicker.PickerKit.applyTileState(tile, on, selecting, v);
    }

    /** 按当前选中集合刷新所有已铺格子的勾选态。 */
    private void refreshChecks() {
        for (java.util.Map.Entry<String, TextView> e : checks.entrySet()) {
            updateCheck(e.getValue(), selected.contains(e.getKey()));
        }
    }

    /** 多选操作条文案：已选数量 + 主按钮上的已选张数。 */
    private void updateSelectionUi() {
        int n = selected.size();
        if (selectionTv != null) selectionTv.setText("已选 " + n + " 项");
        if (composeSelBtn != null) composeSelBtn.setText(n > 0 ? "合成所选 (" + n + ")" : "合成所选");
        if (downloadSelBtn != null) downloadSelBtn.setText(n > 0 ? "下载所选 (" + n + ")" : "下载所选");
    }

    private void toggle(CamFile f, TextView check) {
        if (selected.contains(f.id)) selected.remove(f.id);
        else selected.add(f.id);
        updateCheck(check, selected.contains(f.id));
        updateSelectionUi();
        if (selected.isEmpty()) exitSelection();
    }

    private void enterSelection() {
        selecting = true;
        selectionBar.setVisibility(View.VISIBLE);
        notifySelectionMode(true);
        updateSelectionUi();
        refreshChecks();
    }

    /** 全选「当前筛选」下的条目（照片和视频都可手动下载）。 */
    private void selectAllVisible() {
        if (!selecting) enterSelection();
        selected.clear();
        for (CamFile f : filtered()) selected.add(f.id);
        updateSelectionUi();
        refreshChecks();
        if (selected.isEmpty()) {
            UiDialog.snack(a, "当前筛选下没有照片");
            exitSelection();
        }
    }

    /** v0.5.32：只选相机日期是今天的照片（UPnP date 解析失败的不选）。 */
    private void selectTodayOnly() {
        if (!selecting) enterSelection();
        selected.clear();
        int n = 0;
        for (CamFile f : filtered()) {
            if (isToday(f)) { selected.add(f.id); n++; }
        }
        updateSelectionUi();
        refreshChecks();
        if (n == 0) {
            UiDialog.snack(a, "相机里没有今天拍的照片");
        }
    }

    /** 相机 UPnP 的日期串格式不统一，抓前三个数字（年/月/日）来比。 */
    private boolean isToday(CamFile f) {
        if (f == null || f.date == null) return false;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(\\d{4})\\D?(\\d{1,2})\\D?(\\d{1,2})").matcher(f.date);
        if (!m.find()) return false;
        java.util.Calendar now = java.util.Calendar.getInstance();
        try {
            return Integer.parseInt(m.group(1)) == now.get(java.util.Calendar.YEAR)
                    && Integer.parseInt(m.group(2)) == now.get(java.util.Calendar.MONTH) + 1
                    && Integer.parseInt(m.group(3)) == now.get(java.util.Calendar.DAY_OF_MONTH);
        } catch (Throwable t) {
            return false;
        }
    }

    private void exitSelection() {
        selecting = false;
        selected.clear();
        selectionBar.setVisibility(View.GONE);
        notifySelectionMode(false);
        updateSelectionUi();
        refreshChecks();
    }

    // ---------------- 大图 ----------------

    private final List<CamFile> detailFiles = new ArrayList<>();
    private int detailIndex;
    private int detailReq;
    private FrameLayout detailImageArea;
    private ImageView detailImage;
    private TextView detailTitle, detailMeta, detailCounter, detailHint, detailJpg;
    /** 详情页底栏容器：旋转后按新方向重排（元信息是否并入按钮行 / 下载键宽度）。 */
    private LinearLayout detailBottom;
    private LinearLayout detailRow;
    /** 状态区（加载中 / 失败 / RAW 提示） */
    private LinearLayout detailStatus;
    private M3Icon detailIconInfo, detailIconWarn;
    /** 失败兜底：重试 + 直接下载原图 */
    private LinearLayout detailRetry;
    /** 点提示条时要跑的动作（RAW 按需下载，不再自动下整张） */
    private Runnable detailHintAction;
    private final LruCache<String, Bitmap> previewCache =
            new LruCache<String, Bitmap>((int) (Runtime.getRuntime().maxMemory() / 8)) {
                @Override protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
            };

    private void openDetail(CamFile f) {
        closeDetail();
        detailFiles.clear();
        detailFiles.addAll(filtered());
        detailIndex = 0;
        for (int i = 0; i < detailFiles.size(); i++) {
            if (detailFiles.get(i).id.equals(f.id)) { detailIndex = i; break; }
        }
        if (detailFiles.isEmpty()) return;
        // 看大图前暂停网格缩略图：预览请求不用排在几十张缩略图后面等相机
        thumbPaused = true;

        final FrameLayout d = new FrameLayout(a);
        d.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        d.setClickable(true);

        detailImageArea = new FrameLayout(a);
        detailImage = new ImageView(a);
        detailImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        detailImageArea.addView(detailImage, new FrameLayout.LayoutParams(-1, -1));

        // 状态区：加载中 / 失败 / RAW 缩略图提示
        detailStatus = Ui.vbox(a);
        detailStatus.setGravity(Gravity.CENTER);
        detailStatus.setPadding(Ui.dp(a, Ui.S5), Ui.dp(a, Ui.S5), Ui.dp(a, Ui.S5), Ui.dp(a, Ui.S5));
        detailIconInfo = new M3Icon(a, M3Icon.INFO);
        detailIconInfo.setColor(M3.TEXT_3);
        detailStatus.addView(detailIconInfo, new LinearLayout.LayoutParams(Ui.dp(a, 30), Ui.dp(a, 30)));
        detailIconWarn = new M3Icon(a, M3Icon.WARNING);
        detailIconWarn.setColor(M3.ERROR);
        detailIconWarn.setVisibility(View.GONE);
        detailStatus.addView(detailIconWarn, Ui.lpMargin(a, -2, Ui.dp(a, 30), 0, 0, 0, 0));
        detailHint = Ui.body(a, "加载预览…");
        detailHint.setGravity(Gravity.CENTER);
        detailHint.setLineSpacing(Ui.dp(a, 3), 1f);
        detailStatus.addView(detailHint, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        detailRetry = Ui.hbox(a);
        detailRetry.setVisibility(View.GONE);
        TextView retryBtn = Ui.button(a, "重试", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { retryDetail(); }
        });
        detailRetry.addView(retryBtn, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        TextView dlBtn = Ui.button(a, "下载原图", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { downloadCurrentDetail(); }
        });
        detailRetry.addView(dlBtn, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), Ui.S2, 0, 0, 0));
        detailStatus.addView(detailRetry, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
        detailStatus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Runnable r = detailHintAction;
                if (r != null) r.run();
            }
        });
        detailImageArea.addView(detailStatus, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));

        FrameLayout left = circleIcon(M3Icon.CHEVRON, 180f, M3.ON_SURFACE, new View.OnClickListener() {
            @Override public void onClick(View v) { stepDetail(-1); }
        });
        FrameLayout.LayoutParams llp = new FrameLayout.LayoutParams(Ui.dp(a, 48), Ui.dp(a, 48),
                Gravity.START | Gravity.CENTER_VERTICAL);
        llp.leftMargin = Ui.dp(a, Ui.S2);
        detailImageArea.addView(left, llp);

        FrameLayout right = circleIcon(M3Icon.CHEVRON, 0f, M3.ON_SURFACE, new View.OnClickListener() {
            @Override public void onClick(View v) { stepDetail(1); }
        });
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(Ui.dp(a, 48), Ui.dp(a, 48),
                Gravity.END | Gravity.CENTER_VERTICAL);
        rlp.rightMargin = Ui.dp(a, Ui.S2);
        detailImageArea.addView(right, rlp);
        d.addView(detailImageArea, new FrameLayout.LayoutParams(-1, -1));

        // 顶栏：返回 + 文件名 + 序号
        LinearLayout top = Ui.hbox(a);
        top.setPadding(Ui.dp(a, Ui.S2), M3.statusBarInset(a) + Ui.dp(a, Ui.S2),
                Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S2));
        GradientDrawable tg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Ui.alpha(M3.BG, 0.85f), Ui.alpha(M3.BG, 0f)});
        top.setBackground(tg);
        FrameLayout back = circleIcon(M3Icon.BACK, 0f, M3.ON_SURFACE, new View.OnClickListener() {
            @Override public void onClick(View v) { closeDetail(); }
        });
        top.addView(back, new LinearLayout.LayoutParams(Ui.dp(a, 44), Ui.dp(a, 44)));
        detailTitle = Ui.h3(a, "");
        Ui.oneLine(detailTitle);
        // ★ 文件名中间省略：末尾是扩展名（.JPG / .RW2），从尾巴截会把扩展名吃掉，
        //   窄宽度下就看不出这是照片还是 RAW 了。
        detailTitle.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams ttlp = new LinearLayout.LayoutParams(0, -2, 1f);
        ttlp.leftMargin = Ui.dp(a, Ui.S2);
        top.addView(detailTitle, ttlp);
        detailCounter = Ui.caption(a, "");
        top.addView(detailCounter, new LinearLayout.LayoutParams(-2, -2));
        d.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // 底栏：上一张 / 下载 / 下一张 / 更多操作
        LinearLayout bottom = detailBottom = Ui.vbox(a);
        bottom.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S4));
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Ui.alpha(M3.BG, 0f), Ui.alpha(M3.BG, 0.92f)});
        bottom.setBackground(bg);
        detailMeta = Ui.caption(a, "");
        bottom.addView(detailMeta, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout row = detailRow = Ui.hbox(a);
        row.setPadding(0, Ui.dp(a, Ui.S3), 0, 0);
        FrameLayout prev = circleIcon(M3Icon.CHEVRON, 180f, M3.ON_SURFACE, new View.OnClickListener() {
            @Override public void onClick(View v) { stepDetail(-1); }
        });
        row.addView(prev, new LinearLayout.LayoutParams(Ui.dp(a, 48), Ui.dp(a, 48)));
        detailJpg = Ui.button(a, "下载 JPG", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) {
                CamFile cf = currentDetail();
                if (cf == null) return;
                if (cf.video) {
                    File lv = LumixCam.localFileFor(cf, false);
                    if (lv != null) {
                        // 已经下到本机：交给系统播放器，视频只在手动传输里处理
                        VideoPlayerPage.open(a, lv);
                        return;
                    }
                    if (listener != null) listener.onDownload(cf, false);
                    closeDetail();
                    return;
                }
                if (LumixCam.localFileFor(cf, false) != null) {
                    // 已经下载过：按钮改成直接重载本地图，不再重复下载。
                    loadPreview(cf);
                    return;
                }
                if (listener != null) listener.onDownload(cf, false);
                closeDetail();
            }
        });
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f);
        dlp.leftMargin = Ui.dp(a, Ui.S2);
        dlp.rightMargin = Ui.dp(a, Ui.S2);
        row.addView(detailJpg, dlp);
        FrameLayout next = circleIcon(M3Icon.CHEVRON, 0f, M3.ON_SURFACE, new View.OnClickListener() {
            @Override public void onClick(View v) { stepDetail(1); }
        });
        row.addView(next, new LinearLayout.LayoutParams(Ui.dp(a, 48), Ui.dp(a, 48)));
        FrameLayout more = circleIcon(M3Icon.MORE, 0f, M3.ON_SURFACE, new View.OnClickListener() {
            @Override public void onClick(View v) { openDetailMore(); }
        });
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(Ui.dp(a, 48), Ui.dp(a, 48));
        mlp.leftMargin = Ui.dp(a, Ui.S2);
        row.addView(more, mlp);
        bottom.addView(row, new LinearLayout.LayoutParams(-1, -2));
        d.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        final GestureDetector gd = new GestureDetector(a, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (e1 == null || e2 == null) return false;
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                if (Math.abs(dx) > Ui.dp(a, 48) && Math.abs(dx) > Math.abs(dy)) {
                    stepDetail(dx < 0 ? 1 : -1);
                    return true;
                }
                return false;
            }
        });
        detailImageArea.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) { return gd.onTouchEvent(e); }
        });

        detail = d;
        try {
            ((ViewGroup) a.findViewById(android.R.id.content))
                    .addView(d, new FrameLayout.LayoutParams(-1, -1));
        } catch (Throwable t) {
            // 没挂上去就不算打开：留着 detail 会让返回键第一次按了没反应
            detail = null;
            try { detailHint.setText("预览打开失败：" + t.getMessage()); } catch (Throwable ignored) { }
            return;
        }
        // 详情大图是叠在 content 上的独立页面：单独登记重排，
        // 旋转后底栏按新方向排（竖屏两行 / 横屏一行），当前照片和预览都不动。
        M3.setRotatable(d, new M3.Rotatable() {
            @Override public void onRotated() { relayoutDetail(); }
        });
        relayoutDetail();
        showDetailAt(detailIndex);
    }

    /**
     * 旋转后按新方向就地重排详情页底栏。
     *
     * <p>只动底栏的排布：当前照片、预览图、翻页位置、已选的下载通道都不受影响。</p>
     *
     * <p>竖屏（平板竖屏也是竖屏）底栏两行：元信息一行、按钮一行；横屏把元信息并到
     * 按钮行左边，底栏矮一行，照片露出来更多，「下载 JPG」也不会被拉成一条上千 dp 的长条。</p>
     */
    private void relayoutDetail() {
        try {
            if (detail == null || detailBottom == null || detailRow == null) return;
            boolean land = Ui.landscape(a);
            if (land) {
                if (detailMeta != null && detailMeta.getParent() == detailBottom) {
                    detailBottom.removeView(detailMeta);
                    detailRow.addView(detailMeta, 0, new LinearLayout.LayoutParams(0, -2, 1f));
                }
                if (detailJpg != null) detailJpg.setLayoutParams(detailJpgLp(-2));
            } else {
                if (detailMeta != null && detailMeta.getParent() == detailRow) {
                    detailRow.removeView(detailMeta);
                    detailBottom.addView(detailMeta, 0, new LinearLayout.LayoutParams(-1, -2));
                }
                if (detailJpg != null) detailJpg.setLayoutParams(detailJpgLp(0));
            }
        } catch (Throwable t) {
            Diag.log("ui", "相机相册详情重排失败：" + t);
        }
    }

    /** 「下载 JPG」按钮的布局参数：横屏按内容宽（不拉伸），竖屏占满剩余宽度。 */
    private LinearLayout.LayoutParams detailJpgLp(int width) {
        LinearLayout.LayoutParams lp;
        if (width == 0) {
            lp = new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f);
        } else {
            lp = new LinearLayout.LayoutParams(width, Ui.dp(a, Ui.TOUCH));
        }
        lp.leftMargin = Ui.dp(a, Ui.S2);
        lp.rightMargin = Ui.dp(a, Ui.S2);
        return lp;
    }

    /** 圆形图标按钮（预览页左右切换 / 返回 / 更多）。 */
    private FrameLayout circleIcon(int type, float rotation, int color, View.OnClickListener l) {
        FrameLayout box = new FrameLayout(a);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(Ui.alpha(M3.BG, 0.55f));
        box.setBackground(g);
        box.setClickable(true);
        box.setFocusable(true);
        if (l != null) box.setOnClickListener(l);
        M3Icon ic = new M3Icon(a, type);
        ic.setColor(color);
        ic.setRotation(rotation);
        box.addView(ic, new FrameLayout.LayoutParams(Ui.dp(a, 24), Ui.dp(a, 24), Gravity.CENTER));
        return box;
    }

    private CamFile currentDetail() {
        if (detailFiles.isEmpty() || detailIndex < 0 || detailIndex >= detailFiles.size()) return null;
        return detailFiles.get(detailIndex);
    }

    private void stepDetail(int delta) {
        if (detailFiles.isEmpty()) return;
        int ni = detailIndex + delta;
        if (ni < 0 || ni >= detailFiles.size()) return;
        detailIndex = ni;
        if (detailImageArea != null) {
            detailImageArea.animate().alpha(0.15f).setDuration(70).withEndAction(new Runnable() {
                @Override public void run() {
                    showDetailAt(detailIndex);
                    if (detailImageArea != null) {
                        detailImageArea.animate().alpha(1f).setDuration(130).start();
                    }
                }
            }).start();
        } else {
            showDetailAt(detailIndex);
        }
    }

    private void showDetailAt(int index) {
        final CamFile f = currentDetail();
        if (f == null) return;
        if (detailTitle != null) detailTitle.setText(f.name);
        if (detailCounter != null) detailCounter.setText((index + 1) + " / " + detailFiles.size());
        if (detailMeta != null) {
            detailMeta.setText((f.date == null ? "" : f.date) + "   " + f.sizeText()
                    + (f.rawUrl != null ? "   RAW" : "") + (f.video ? "   视频" : ""));
        }
        if (detailJpg != null) {
            if (f.video) {
                detailJpg.setText(LumixCam.localFileFor(f, false) != null ? "播放视频" : "下载视频");
            } else {
                detailJpg.setText(LumixCam.localFileFor(f, false) != null ? "已下载 · 本地预览" : "下载 JPG");
            }
        }
        detailHintAction = null;
        loadPreview(f);
    }

    /** 更多操作：下载 RAW / 提取完整预览 / 重新加载。 */
    private void openDetailMore() {
        final CamFile f = currentDetail();
        if (f == null) return;
        java.util.ArrayList<String> names = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> kinds = new java.util.ArrayList<>();
        if (f.video) {
            names.add(LumixCam.localFileFor(f, false) != null ? "播放视频" : "下载视频");
            kinds.add(3);
        }
        if (f.rawUrl != null) { names.add("下载 RAW 文件"); kinds.add(0); }
        if (f.rawUrl != null && !f.video) { names.add("提取完整预览"); kinds.add(1); }
        names.add("重新加载预览"); kinds.add(2);
        if (names.isEmpty()) return;
        UiDialog.sheet(a, "更多操作", names.toArray(new String[0]), null, new UiDialog.OnPick() {
            @Override public void onPicked(int index) {
                if (index < 0 || index >= kinds.size()) return;
                int kind = kinds.get(index);
                if (kind == 3) {
                    if (f.video) {
                        File lv = LumixCam.localFileFor(f, false);
                        if (lv != null) { VideoPlayerPage.open(a, lv); return; }
                        if (listener != null) listener.onDownload(f, false);
                        closeDetail();
                    }
                } else if (kind == 0) {
                    if (listener != null) listener.onDownload(f, true);
                    closeDetail();
                } else if (kind == 1) {
                    requestRawPreview(f, detailReq);
                } else {
                    retryDetail();
                }
            }
        });
    }

    /** 失败兜底：重新拉一次预览。 */
    private void retryDetail() {
        CamFile f = currentDetail();
        if (f == null) return;
        detailHintAction = null;
        loadPreview(f);
    }

    /** 失败兜底：直接下载原图，不依赖预览接口。 */
    private void downloadCurrentDetail() {
        CamFile f = currentDetail();
        if (f == null || listener == null) return;
        boolean raw = !f.video && f.rawUrl != null && f.originalUrl == null;
        listener.onDownload(f, raw);
        closeDetail();
    }

    /** 状态区：普通提示（加载中 / RAW 缩略图）。 */
    private void setDetailHint(String msg, boolean warn) {
        if (detailHint != null) { detailHint.setText(msg); detailHint.setVisibility(View.VISIBLE); }
        if (detailStatus != null) detailStatus.setVisibility(View.VISIBLE);
        if (detailIconInfo != null) detailIconInfo.setVisibility(warn ? View.GONE : View.VISIBLE);
        if (detailIconWarn != null) detailIconWarn.setVisibility(warn ? View.VISIBLE : View.GONE);
        if (detailRetry != null) detailRetry.setVisibility(warn ? View.VISIBLE : View.GONE);
    }

    /** 状态区：预览加载失败 → 给出重试与下载原图两个明确出口。 */
    private void setDetailError(String msg) {
        setDetailHint(msg, true);
        detailHintAction = new Runnable() {
            @Override public void run() { retryDetail(); }
        };
    }

    private void loadPreview(final CamFile f) {
        final int req = ++detailReq;
        // 先看本机有没有已经下载好的 JPG/RW2。以前详情页无条件走相机预览，
        // 相机一忙或缩略图接口返回非图片，已经下载到本机的照片也会一直转圈，
        // 用户看到的就是“进了相册反而不能直接预览”。
        if (loadLocalPreview(f, req)) return;
        final String url = f.previewUrl != null ? f.previewUrl
                : (f.thumbUrl != null ? f.thumbUrl : f.originalUrl);
        Diag.log("preview", "开始 " + f.name + " url=" + url);
        if (url == null || cam == null) {
            setDetailError("没有可预览的图");
            return;
        }
        Bitmap cached = previewCache.get(url);
        if (cached != null) {
            if (detailImage != null) detailImage.setImageBitmap(cached);
            if (detailHint != null) detailHint.setVisibility(View.GONE);
            if (detailStatus != null) detailStatus.setVisibility(View.GONE);
            return;
        }
        if (detailImage != null) detailImage.setImageBitmap(null);
        setDetailHint("加载预览…", false);
        // close() 之后线程池已 shutdown：execute 会抛 RejectedExecutionException，不能让它直冲 UI 线程
        try { pool.execute(new Runnable() {
            @Override public void run() {
                try {
                    final byte[] data = cam.fetchBytes(url, 20000);
                    final Bitmap bm = decode(data, 1800, f.orientation);
                    if (bm == null) throw new Exception("decode null");
                    previewCache.put(url, bm);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (detail == null || req != detailReq) return;
                            if (detailImage != null) detailImage.setImageBitmap(bm);
                            if (detailHint != null) detailHint.setVisibility(View.GONE);
                            if (detailStatus != null) detailStatus.setVisibility(View.GONE);
                        }
                    });
                } catch (Throwable t) {
                    Diag.log("preview", "失败 " + f.name + "：" + t.getMessage());
                    // RAW 的预览地址经常给不出可解码的 JPEG。
                    // v0.5.32：不再自动下载整张 RAW（20~30MB），先拿网格里已有的相机缩略图顶上，
                    // 用户真要看大图时再点提示条按需提取。
                    if (f.rawUrl != null && !f.video) {
                        Bitmap thumb = f.thumbUrl == null ? null : cache.get(f.thumbUrl);
                        // 网格缩略图可能还没解出来；这里补拉一次，避免 RAW 详情一片空白。
                        if (thumb == null && f.thumbUrl != null) {
                            try {
                                thumb = decode(cam.fetchBytes(f.thumbUrl, 12000), 1000, f.orientation);
                            } catch (Throwable ignored) { }
                        }
                        final Bitmap thumbBm = thumb;
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (detail == null || req != detailReq) return;
                                if (thumbBm != null && detailImage != null) {
                                    detailImage.setImageBitmap(thumbBm);
                                }
                                setDetailHint("RAW · 当前是相机缩略图\n点这里提取完整预览（会下载这张 RAW）", false);
                                detailHintAction = new Runnable() {
                                    @Override public void run() { requestRawPreview(f, req); }
                                };
                            }
                        });
                        return;
                    }
                    if (f.video) {
                        // 视频在相机侧只给预览帧（多数固件拿不到）：直接引导手动下载原片
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (detail == null || req != detailReq) return;
                                if (detailImage != null) detailImage.setImageBitmap(null);
                                setDetailHint("视频·\n点下方「下载视频」传到本机后即可播放", false);
                            }
                        });
                        return;
                    }
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (detail == null || req != detailReq) return;
                            // 预览接口拿回来的字节解不出图（decode null）：界面层给重试 + 下载原图两个出口
                            setDetailError("预览加载失败：" + t.getMessage());
                        }
                    });
                }
            }
        }); } catch (Throwable ignored) { }
    }

    /** 本机已有文件时，详情页直接读本地，不再等相机预览接口。 */
    private boolean loadLocalPreview(final CamFile f, final int req) {
        File local = LumixCam.localFileFor(f, false);
        if (local == null) local = LumixCam.localFileFor(f, true);
        if (local == null) return false;
        final String key = "file:" + local.getAbsolutePath() + ":" + local.lastModified();
        Bitmap cached = previewCache.get(key);
        if (cached != null) {
            if (detailImage != null) detailImage.setImageBitmap(cached);
            if (detailHint != null) detailHint.setVisibility(View.GONE);
            if (detailStatus != null) detailStatus.setVisibility(View.GONE);
            return true;
        }
        if (detailImage != null) detailImage.setImageBitmap(null);
        setDetailHint("加载本地预览…", false);
        try {
            localPool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        final Bitmap bm = decodeLocal(f, 1800);
                        if (bm == null) throw new Exception("decode null");
                        previewCache.put(key, bm);
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (detail == null || req != detailReq) return;
                                if (detailImage != null) detailImage.setImageBitmap(bm);
                                if (detailHint != null) detailHint.setVisibility(View.GONE);
                                if (detailStatus != null) detailStatus.setVisibility(View.GONE);
                            }
                        });
                    } catch (final Throwable t) {
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (detail == null || req != detailReq) return;
                                if (f.video) {
                                    if (detailStatus != null) detailStatus.setVisibility(View.VISIBLE);
                                    setDetailHint("已下载到本机\n点「播放视频」直接观看", false);
                                } else {
                                    setDetailError("本地预览读取失败：" + t.getMessage());
                                }
                            }
                        });
                    }
                }
            });
        } catch (Throwable t) {
            setDetailError("本地预览读取失败：" + t.getMessage());
        }
        return true;
    }

    private Bitmap decodeLocal(CamFile f, int max) {
        if (f != null && f.video) {
            File vid = LumixCam.localFileFor(f, false);
            return vid == null ? null : videoFrame(vid, max);
        }
        File jpg = LumixCam.localFileFor(f, false);
        if (jpg != null) {
            Bitmap bm = decodeFile(jpg, max, f == null ? 0 : f.orientation);
            if (bm != null) return bm;
        }
        File raw = LumixCam.localFileFor(f, true);
        if (raw != null) {
            int ori = 1;
            try {
                com.fish.lumixhdr.Rw2Exif ex = com.fish.lumixhdr.Rw2Exif.read(raw);
                if (ex != null) ori = ex.orientation;
            } catch (Throwable ignored) { }
            return com.fish.lumixhdr.EmbeddedJpeg.extractBitmap(raw, ori, max);
        }
        return null;
    }

    /** 从本机视频里取一帧当缩略图 / 详情占位（视频播放交给系统播放器）。 */
    private static Bitmap videoFrame(File file, int max) {
        android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
        try {
            mmr.setDataSource(file.getAbsolutePath());
            Bitmap bm = null;
            try { bm = mmr.getFrameAtTime(1_000_000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC); }
            catch (Throwable ignored) { }
            if (bm == null) {
                try { bm = mmr.getFrameAtTime(-1L); } catch (Throwable ignored) { }
            }
            if (bm == null) return null;
            int w = bm.getWidth(), h = bm.getHeight();
            int side = Math.max(w, h);
            if (max > 0 && side > max * 2) {
                float s = (float) max / side;
                Bitmap out = Bitmap.createScaledBitmap(bm, Math.max(1, Math.round(w * s)),
                        Math.max(1, Math.round(h * s)), true);
                if (out != bm) bm.recycle();
                return out;
            }
            return bm;
        } catch (Throwable t) {
            return null;
        } finally {
            try { mmr.release(); } catch (Throwable ignored) { }
        }
    }

    private static Bitmap decodeFile(File file, int max, int fallbackOri) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int sample = 1;
            while (o.outWidth / sample > max || o.outHeight / sample > max) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            Bitmap bm = BitmapFactory.decodeFile(file.getAbsolutePath(), o2);
            int ori = exifOrientation(file);
            if (ori <= 0) ori = fallbackOri;
            return applyOrientation(bm, ori);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 用户点提示条后才下载 RAW、抽内嵌 JPEG；有缓存就直接用。 */
    private void requestRawPreview(final CamFile f, final int req) {
        detailHintAction = null;
        setDetailHint("正在提取完整预览…\n（下载这张 RAW，只保留最近 3 张缓存）", false);
        try { pool.execute(new Runnable() {
            @Override public void run() {
                final Bitmap bm = rawPreviewFromCam(f);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (detail == null || req != detailReq) return;
                        if (bm != null) {
                            if (detailImage != null) detailImage.setImageBitmap(bm);
                            if (detailHint != null) detailHint.setVisibility(View.GONE);
                            if (detailStatus != null) detailStatus.setVisibility(View.GONE);
                        } else {
                            setDetailError("提取失败：RAW 可能没下载完整\n点这里重试");
                            detailHintAction = new Runnable() {
                                @Override public void run() { requestRawPreview(f, req); }
                            };
                        }
                    }
                });
            }
        }); } catch (Throwable ignored) { }
    }

    /** 相机端 RAW 取不到预览时：把 RAW 下到缓存目录，抽它内嵌的 JPEG。 */
    private Bitmap rawPreviewFromCam(CamFile f) {
        try {
            File dir = new File(a.getCacheDir(), "rawprev");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File dest = new File(dir, f.name);
            if (!dest.isFile() || dest.length() < 4096) {
                // 缓存别无限涨：RAW 单张 20~30MB，只留最近 3 个（保留当前这次要下的）
                File[] olds = dir.listFiles();
                if (olds != null && olds.length > 3) {
                    java.util.Arrays.sort(olds, new java.util.Comparator<File>() {
                        @Override public int compare(File x, File y) {
                            return Long.compare(x.lastModified(), y.lastModified());
                        }
                    });
                    for (int i = 0; i < olds.length - 3; i++) {
                        if (olds[i].getName().equals(f.name)) continue;
                        try { olds[i].delete(); } catch (Throwable ignored) { }
                    }
                }
                ui.post(new Runnable() {
                    @Override public void run() {
                        setDetailHint("正在提取完整预览…", false);
                    }
                });
                File saved = cam.download(f, true, dir, null);
                if (saved != null && saved.isFile()) dest = saved;
            }
            int ori = 1;
            try {
                com.fish.lumixhdr.Rw2Exif ex = com.fish.lumixhdr.Rw2Exif.read(dest);
                if (ex != null) ori = ex.orientation;
            } catch (Throwable ignored) { }
            return com.fish.lumixhdr.EmbeddedJpeg.extractBitmap(dest, ori, 1600);
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------- 缩略图 ----------------

    /** 已下载的照片优先读本地缩略图，相机没连也能看见。 */
    private boolean loadLocalThumb(final CamFile f, final ImageView iv, final View phBox) {
        if (thumbPaused) return true;
        File local = LumixCam.localFileFor(f, false);
        if (local == null) local = LumixCam.localFileFor(f, true);
        if (local == null) return false;
        final String key = "file:" + local.getAbsolutePath() + ":" + local.lastModified();
        Bitmap b = cache.get(key);
        if (b != null) {
            iv.setImageBitmap(b);
            phBox.setVisibility(View.GONE);
            return true;
        }
        iv.setTag(key);
        if (!loading.add(key)) return true;
        try {
            localPool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        if (thumbPaused || closed) return;
                        final Bitmap bm = decodeLocal(f, 420);
                        if (bm != null) {
                            cache.put(key, bm);
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (!closed && key.equals(iv.getTag())) {
                                        iv.setImageBitmap(bm);
                                        phBox.setVisibility(View.GONE);
                                    }
                                }
                            });
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        loading.remove(key);
                    }
                }
            });
        } catch (Throwable t) {
            loading.remove(key);
        }
        return true;
    }

    private void loadThumb(final CamFile f, final ImageView iv, final View phBox, final TextView phText) {
        if (closed || thumbPaused) return;
        if (loadLocalThumb(f, iv, phBox)) return;
        String url = f.thumbUrl != null ? f.thumbUrl : f.previewUrl;
        if (url == null || cam == null) { phText.setText(f.video ? "视频" : "无缩略图"); return; }
        Bitmap b = cache.get(url);
        if (b != null) {
            iv.setImageBitmap(b);
            phBox.setVisibility(View.GONE);
            return;
        }
        iv.setTag(url);
        if (!loading.add(url)) return;
        final String u = url;
        Diag.log("thumb", "开始 " + f.name + " " + u);
        try {
            pool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        if (thumbPaused || closed) return;
                        byte[] data = cam.fetchBytes(u, 12000);
                        final Bitmap bm = decode(data, 420, f.orientation);
                        if (bm == null) {
                            Diag.log("thumb", "decode null " + f.name + " url=" + u
                                    + " bytes=" + (data == null ? 0 : data.length));
                        }
                        if (bm != null) {
                            cache.put(u, bm);
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (!closed && u.equals(iv.getTag())) {
                                        iv.setImageBitmap(bm);
                                        phBox.setVisibility(View.GONE);
                                    }
                                }
                            });
                        } else {
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (!closed && u.equals(iv.getTag())) {
                                        phText.setText(f.video ? "视频" : "无缩略图");
                                    }
                                }
                            });
                        }
                    } catch (Throwable t) {
                        Diag.log("thumb", "失败 " + f.name + "：" + t.getMessage());
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (!closed && u.equals(iv.getTag())) {
                                    phText.setText(f.video ? "视频" : "无缩略图");
                                }
                            }
                        });
                    } finally {
                        loading.remove(u);
                    }
                }
            });
        } catch (Throwable t) {
            // 页面已关闭、线程池已终止：放弃这张缩略图即可。
            // 之前这里没兜住，RejectedExecutionException 会冒到 UI 线程直接闪退（真机复现）。
            loading.remove(u);
        }
    }

    private static Bitmap decode(byte[] data, int max, int fallbackOri) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        int sample = 1;
        while (o.outWidth / sample > max || o.outHeight / sample > max) sample *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        Bitmap bm = BitmapFactory.decodeByteArray(data, 0, data.length, o2);
        int ori = exifOrientation(data);
        if (ori <= 0) ori = fallbackOri;
        return applyOrientation(bm, ori);
    }

    /** 读 JPEG 字节 / 文件里的 EXIF 方向；没有或读不到返回 0。 */
    private static int exifOrientation(byte[] data) {
        if (data == null || data.length < 4) return 0;
        try {
            android.media.ExifInterface ex = new android.media.ExifInterface(
                    new java.io.ByteArrayInputStream(data));
            int o = ex.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 0);
            return o > 0 ? o : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int exifOrientation(File file) {
        if (file == null) return 0;
        try {
            android.media.ExifInterface ex = new android.media.ExifInterface(file.getAbsolutePath());
            int o = ex.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 0);
            return o > 0 ? o : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 按 EXIF 方向（1..8）转正位图；相机缩图不带 EXIF 时由调用方传图库方向兜底。 */
    private static Bitmap applyOrientation(Bitmap bm, int ori) {
        if (bm == null || ori <= 1 || ori > 8) return bm;
        try {
            android.graphics.Matrix m = new android.graphics.Matrix();
            switch (ori) {
                case 2: m.setScale(-1, 1); break;
                case 3: m.setRotate(180); break;
                case 4: m.setRotate(180); m.postScale(-1, 1); break;
                case 5: m.setRotate(90); m.postScale(-1, 1); break;
                case 6: m.setRotate(90); break;
                case 7: m.setRotate(-90); m.postScale(-1, 1); break;
                case 8: m.setRotate(-90); break;
                default: return bm;
            }
            Bitmap out = Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
            if (out != bm) bm.recycle();
            return out;
        } catch (Throwable t) {
            return bm;
        }
    }

    // ---------------- 工具 ----------------

    private List<CamFile> filtered() {
        List<CamFile> out = new ArrayList<>();
        for (CamFile f : all) {
            if ("jpg".equals(filter) && (f.video || f.rawUrl != null)) continue;
            if ("raw".equals(filter) && f.rawUrl == null) continue;
            if ("video".equals(filter) && !f.video) continue;
            if ("undownloaded".equals(filter) && downloaded(f)) continue;
            out.add(f);
        }
        return out;
    }

    private boolean downloaded(CamFile f) {
        try {
            File d = LumixCam.defaultDir();
            if (new File(d, f.name).exists()) return true;
            if (f.rawUrl != null) {
                String rn = f.name;
                int dot = rn.lastIndexOf('.');
                if (dot > 0) rn = rn.substring(0, dot) + ".RW2";
                if (new File(d, rn).exists()) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private String totalSize(List<CamFile> list) {
        long s = 0;
        for (CamFile f : list) if (f.size > 0) s += f.size;
        if (s >= 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f GB", s / 1073741824.0);
        if (s <= 0) return "";
        if (s >= 1024L * 1024) return String.format(Locale.US, "%.0f MB", s / 1048576.0);
        return (s / 1024) + " KB";
    }

    /** 缩略图遮罩条第二行：拍摄时间（MM-dd HH:mm）+ 文件大小；缺哪项就不拼哪项。 */
    private String captionMeta(CamFile f) {
        if (f == null) return "";
        String time = cameraTimeText(f);
        String size = "";
        try {
            if (f.size > 0) size = PhotoPicker.PickerKit.sizeText(f.size);
        } catch (Throwable ignored) { }
        if (time.length() > 0 && size.length() > 0) return time + " · " + size;
        if (time.length() > 0) return time;
        return size;
    }

    /** 相机 UPnP 日期串 → 「MM-dd HH:mm」（没有时分就只给 MM-dd）；解析失败返回空串。 */
    private String cameraTimeText(CamFile f) {
        if (f == null || f.date == null) return "";
        try {
            Matcher m = Pattern.compile("(\\d{4})\\D?(\\d{1,2})\\D?(\\d{1,2})(?:\\D?(\\d{1,2})\\D?(\\d{1,2}))?")
                    .matcher(f.date.trim());
            if (!m.find()) return "";
            int mo = Integer.parseInt(m.group(2));
            int d = Integer.parseInt(m.group(3));
            if (mo < 1 || mo > 12 || d < 1 || d > 31) return "";
            if (m.group(4) != null && m.group(5) != null) {
                int h = Integer.parseInt(m.group(4));
                int mi = Integer.parseInt(m.group(5));
                if (h >= 0 && h <= 23 && mi >= 0 && mi <= 59) {
                    return String.format(Locale.US, "%02d-%02d %02d:%02d", mo, d, h, mi);
                }
            }
            return String.format(Locale.US, "%02d-%02d", mo, d);
        } catch (Throwable t) {
            return "";
        }
    }

    private String dateKey(CamFile f) {
        String d = f.date == null ? "" : f.date.trim();
        if (d.length() >= 10 && d.charAt(4) == '-' && d.charAt(7) == '-') return d.substring(0, 10);
        if (d.length() >= 8 && Character.isDigit(d.charAt(0)) && Character.isDigit(d.charAt(7))) {
            return d.substring(0, 4) + "-" + d.substring(4, 6) + "-" + d.substring(6, 8);
        }
        return "相机照片";
    }

    private String formatDate(String key) {
        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
        if (today.equals(key)) return "今天 · " + key;
        return key;
    }
}
