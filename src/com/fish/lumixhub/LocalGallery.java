package com.fish.lumixhub;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.fish.BeautyPage;
import com.fish.HdrPage;
import com.fish.PhotoPicker;
import com.fish.lumixhdr.EmbeddedJpeg;
import com.fish.lumixhub.wifi.LumixCam;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 本机相册：只显示已下载到 Pictures/LumixHub 的文件。
 *
 * <p>布局：网格列数按实际可用宽度自适应（手机约 3 列 / 平板竖屏约 6 列 / 横屏约 8 列），
 * 缩略图始终是正方形、间距均匀；列宽跟着容器宽度走，宽度变化时自动重排，
 * 不会贴左留白，也不会在宽屏上把照片拉得过大。</p>
 *
 * <p>交互：点缩略图进入全屏大图详情（左右滑动切图），长按进入多选；
 * 多选时顶部浮出操作条（已选数量 / 全选 / 今天 / 合成所选 / 取消）。</p>
 */
public final class LocalGallery {

    public interface Listener {
        void onOpenCamera();
    }

    private final Activity a;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final LinearLayout root;
    private final TextView countTv;
    private final TextView hintTv;
    private final LinearLayout chipRow;
    private final LinearLayout content;
    private final LinearLayout emptyBox;

    private final List<File> all = new ArrayList<>();
    private final LruCache<String, Bitmap> cache;
    private final ExecutorService pool = Executors.newFixedThreadPool(2);

    private String filter = "all";
    private FrameLayout detail;
    private ImageView detailImage;
    private ImageView detailPrev;
    /** 最近一次切换方向：+1 下一张 / -1 上一张 / 0 打开或原地刷新。 */
    private int detailDir;
    private TextView detailTitle, detailMeta, detailCounter, detailHint;

    // 多选（和相机相册同一套外观：长按进入、点选、顶部操作条）
    private final LinearLayout selectionBar;
    private final TextView selectionTv;
    /** 顶部预览条：当前（最后点选 / 打开）照片文件名 + 大小（与另两处选片页共用）。 */
    private final PhotoPicker.PickerKit.PreviewBar previewBar;
    /** 选择 / 取消入口按钮。 */
    private final TextView selBtn;
    /** 主操作按钮：合成所选 (N)。 */
    private final TextView composeBtn;
    /** 预览条当前展示的文件。 */
    private File focusFile;
    private final java.util.Set<String> selectedPaths = new java.util.LinkedHashSet<>();
    private final Map<String, TextView> checks = new java.util.LinkedHashMap<>();
    private boolean selecting;

    private final List<File> detailFiles = new ArrayList<>();
    private int detailIndex;
    private int detailReq;
    /** 上次铺网格时的容器宽度：宽度变了才重排。 */
    private int lastGridWidth;
    /** 上次铺网格时的列数：方向变了但像素宽度没变时（分屏 / 折叠屏）靠它判断要不要重排。 */
    private int lastCols;
    /** 详情大图底部的动作按钮容器：旋转后按新宽度重排（窄屏两行、宽屏一行）。 */
    private LinearLayout detailActions;

    public LocalGallery(Activity act, Listener l) {
        a = act;
        listener = l;
        cache = new LruCache<String, Bitmap>((int) (Runtime.getRuntime().maxMemory() / 10)) {
            @Override protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
        };

        root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);

        // 顶部预览条：当前照片文件名 + 大小（与专业调色 / 相机图库同一套组件）
        previewBar = PhotoPicker.PickerKit.previewBar(a);
        root.addView(previewBar.view, Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S2));

        // 头部：数量 + 选择入口
        LinearLayout top = Ui.hbox(a);
        countTv = Ui.caption(a, "0 张");
        top.addView(countTv, new LinearLayout.LayoutParams(0, -2, 1f));
        selBtn = Ui.textAction(a, "选择", new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (selecting) exitSelection(); else enterSelection();
            }
        });
        selBtn.setMinHeight(Ui.dp(a, Ui.TOUCH));
        top.addView(selBtn, new LinearLayout.LayoutParams(-2, -2));
        root.addView(top, Ui.lpMargin(a, -1, -2, 0, 0, 0, 0));

        chipRow = new LinearLayout(a);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(chipRow, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        buildChips();

        hintTv = Ui.caption(a, "Pictures/LumixHub · 长按照片可多选");
        root.addView(hintTv, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // 多选操作条：与选片页操作条同一套 token；主按钮带已选数量
        selectionBar = Ui.card(a, M3.SURFACE_CONTAINER_HIGH, Ui.R_M, Ui.S3);
        selectionBar.setOrientation(LinearLayout.VERTICAL);
        selectionBar.setVisibility(View.GONE);

        LinearLayout selLine = Ui.hbox(a);
        selectionTv = Ui.text(a, "已选 0", PhotoPicker.PickerKit.SP_BODY, M3.ON_SURFACE, true);
        selLine.addView(selectionTv, new LinearLayout.LayoutParams(0, -2, 1f));
        selLine.addView(action("同步调色", v -> EditorPage.syncLook(a,selectedPaths)),Ui.lp(-2,Ui.dp(a,Ui.TOUCH)));
        selLine.addView(action("取消", new View.OnClickListener() {
            @Override public void onClick(View v) { exitSelection(); }
        }), new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        selectionBar.addView(selLine, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout selRow = Ui.hbox(a);
        addEq(selRow, Ui.button(a, "全选", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { selectAllVisible(); }
        }), true);
        addEq(selRow, Ui.button(a, "今天", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { selectTodayOnly(); }
        }), false);
        composeBtn = Ui.button(a, "合成所选", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { composeSelected(); }
        });
        addEq(selRow, composeBtn, false);
        selectionBar.addView(selRow, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        root.addView(selectionBar, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        content = new LinearLayout(a);
        content.setOrientation(LinearLayout.VERTICAL);
        root.addView(content, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        // 容器宽度变了（旋转 / 宽窄屏切换）就按新宽度重排网格
        content.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                  int ol, int ot, int or, int ob) {
                checkGridWidth();
            }
        });

        emptyBox = Ui.empty(a, M3Icon.PHOTO, "还没有下载照片或视频",
                "去「相机文件」勾选照片或视频，点「下载所选」传进来",
                "打开相机文件", new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (listener != null) listener.onOpenCamera();
                    }
                });
        root.addView(emptyBox, new LinearLayout.LayoutParams(-1, -2));
    }

    public View view() { return root; }

    public void reload() {
        all.clear();
        File dir = LumixCam.defaultDir();
        File[] fs = dir == null ? null : dir.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f == null || !f.isFile() || f.length() < 4096) continue;
                String n = f.getName().toLowerCase(Locale.US);
                if (n.endsWith(".part")) continue;
                if (!n.endsWith(".jpg") && !n.endsWith(".jpeg") && !n.endsWith(".rw2")
                        && !ShareUtil.isVideoName(n)) continue;
                all.add(f);
            }
        }
        Collections.sort(all, new Comparator<File>() {
            @Override public int compare(File x, File y) {
                return Long.compare(y.lastModified(), x.lastModified());
            }
        });
        rebuild();
    }

    public void close() {
        closeDetail();
        try { pool.shutdownNow(); } catch (Throwable ignored) { }
    }

    public boolean hasDetail() { return detail != null; }

    public void closeDetail() {
        if (detail != null) {
            try {
                // 详情页是叠在 content 上的独立页面：关掉就要把重排登记注销掉
                M3.clearRotatable(detail);
                ViewGroup p = (ViewGroup) detail.getParent();
                if (p != null) p.removeView(detail);
            } catch (Throwable ignored) { }
            detail = null;
        }
        detailActions = null;
        // 交叉淡变用的下层位图引用要一起放掉，别让它一直挂着一张缓存里的图
        if (detailPrev != null) {
            try { detailPrev.animate().cancel(); detailPrev.setImageDrawable(null); } catch (Throwable ignored) { }
            detailPrev = null;
        }
        if (detailImage != null) {
            try { detailImage.animate().cancel(); } catch (Throwable ignored) { }
            detailImage = null;
        }
    }

    /**
     * 文件被外部增删后同步详情页（reload() 之后调用）。
     * 当前图仍在就留在原处刷新列表；被删掉则安全关闭详情页，避免引用已不存在的文件。
     */
    public void refreshDetail() {
        if (detail == null) return;
        File cur = current();
        if (cur == null || !cur.exists()) { closeDetail(); return; }
        final String curPath = cur.getAbsolutePath();
        detailFiles.clear();
        detailFiles.addAll(filtered());
        detailIndex = 0;
        boolean found = false;
        for (int i = 0; i < detailFiles.size(); i++) {
            if (detailFiles.get(i).getAbsolutePath().equals(curPath)) { detailIndex = i; found = true; break; }
        }
        if (!found) { closeDetail(); return; }
        showDetail();
    }

    // ---------------- 筛选 / 网格 ----------------

    private void buildChips() {
        chipRow.removeAllViews();
        addChip("全部", "all");
        addChip("JPG", "jpg");
        addChip("RAW", "raw");
        addChip("视频", "video");
    }

    private void addChip(String label, final String key) {
        final boolean on = key.equals(filter);
        TextView c = Ui.chip(a, label, on);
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

    /** 重建排队标记：同一趟布局里只排一次，避免反复 post。 */
    private boolean rebuildQueued;

    /**
     * 重建网格。
     *
     * <p>★ 布局过程中绝不能改子视图。网格按容器宽度自适应，宽度变了是在
     * {@code OnLayoutChangeListener} 里重建的，而监听器是在 layout 过程中回调的：
     * 这时 {@code addView} 触发的 {@code requestLayout()} 会被 ViewRootImpl 吞掉；
     * 又因为 content 自身尺寸前后一致，下一趟遍历既不会重新 measure 也不会重新
     * layout，新加的子视图停在 0×0 —— 数量、筛选、提示都正常，唯独网格整片空白。
     * 所以布局过程中只排队，等这一趟走完再真正重建。</p>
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
        List<File> list = filtered();
        long size = 0;
        for (File f : list) size += f.length();
        countTv.setText(list.size() + " 张" + (size > 0 ? " · " + fmtSize(size) : ""));
        emptyBox.setVisibility(list.isEmpty() ? View.VISIBLE : View.GONE);
        ensureFocus(list);
        updatePreviewBar();
        if (list.isEmpty()) return;

        Map<String, List<File>> groups = new LinkedHashMap<>();
        for (File f : list) {
            String k = dateKey(f);
            List<File> g = groups.get(k);
            if (g == null) { g = new ArrayList<>(); groups.put(k, g); }
            g.add(f);
        }

        int avail = availableWidth();
        int cols = columnsFor(avail);
        lastCols = cols;
        int gap = Ui.dp(a, PhotoPicker.PickerKit.GRID_GAP);
        int cell = (avail - gap * (cols - 1)) / cols;
        if (cell < Ui.dp(a, 64)) cell = Ui.dp(a, 64);

        for (Map.Entry<String, List<File>> e : groups.entrySet()) {
            TextView h = Ui.label(a, formatDate(e.getKey()) + " · " + e.getValue().size() + " 张");
            h.setPadding(0, Ui.dp(a, Ui.S4), 0, Ui.dp(a, Ui.S2));
            content.addView(h, new LinearLayout.LayoutParams(-1, -2));

            List<File> g = e.getValue();
            for (int i = 0; i < g.size(); i += cols) {
                LinearLayout row = new LinearLayout(a);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                for (int c = 0; c < cols; c++) {
                    int idx = i + c;
                    if (idx < g.size()) row.addView(cell(g.get(idx), cell), new LinearLayout.LayoutParams(cell, cell));
                    else row.addView(new View(a), new LinearLayout.LayoutParams(cell, cell));
                    if (c < cols - 1) row.addView(new View(a), new LinearLayout.LayoutParams(gap, 1));
                }
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                rlp.bottomMargin = gap;
                content.addView(row, rlp);
            }
        }
    }

    /**
     * 旋转后按新方向重排（Activity 不再重建，页面自己处理）。
     *
     * <p>网格列数由 content 的 OnLayoutChangeListener 按新宽度重排；这里把上一次的
     * 记录作废，保证下一趟布局一定重排一次 —— 方向变了但像素宽度没变时
     * （分屏、折叠屏展开）列数也要跟着变。</p>
     *
     * <p>★ 这里<b>不</b>立刻按当前宽度重建：onRotated 回调那一刻窗口可能还没按新尺寸
     * 重新量过，立刻重建会照旧方向的宽度排一遍，反而闪一下。真正的重排交给布局回调。</p>
     */
    public void onRotated() {
        try {
            // ★ 这里只把上一次的列数记录作废，不立刻重建：
            // onRotated 回调那一刻窗口可能还没按新尺寸量过，这时若按当前宽度重建，
            // 就会拿「旧方向的宽度 + 新方向的列数目标（横屏 150dp / 竖屏 110dp）」排一遍，
            // 排出错位的网格。真正的重排交给 content 的布局回调：那时宽度和方向都已对齐。
            lastCols = -1;
        } catch (Throwable ignored) { }
    }

    /**
     * 旋转后：详情大图底部的动作按钮按新宽度重排。
     *
     * <p>只动按钮容器：当前照片、详情列表、已解码的大图、翻页手势都不受影响。</p>
     */
    private void relayoutDetail() {
        try {
            if (detail == null || detailActions == null) return;
            detailActions.removeAllViews();
            addActionRows(detailActions);
        } catch (Throwable ignored) { }
    }

    /**
     * 容器宽度变了（旋转 / 宽窄屏切换）就按新宽度重排网格。
     *
     * <p>★ 方向变了但像素宽度没变时（分屏、折叠屏展开）列数也要跟着变，
     * 所以这里除了比宽度，还比一次列数。</p>
     */
    private void checkGridWidth() {
        try {
            int w = content.getWidth();
            if (w <= 0) return;
            int want = columnsFor(w);
            // 宽度变了要重排；宽度没变但方向变了（screenWidthDp 跨过宽屏阈值）列数也要重算
            if (w == lastGridWidth && want == lastCols) return;
            lastGridWidth = w;
            lastCols = want;
            rebuild();
        } catch (Throwable ignored) { }
    }

    /**
     * 屏幕密度：方向无关，取一次就够。
     *
     * <p>★ 不能用 {@code DisplayMetrics.widthPixels} 换算 dp：旋转那一刻它可能还停在
     * 旧方向的像素宽度上，网格就会照旧方向排，表现为「切了一半」。</p>
     */
    private float density() {
        try {
            int dpi = a.getResources().getConfiguration().densityDpi;
            if (dpi > 0) return dpi / 160f;
        } catch (Throwable ignored) { }
        try {
            float d = a.getResources().getDisplayMetrics().density;
            if (d > 0f) return d;
        } catch (Throwable ignored) { }
        return 2f;
    }

    /** 网格可用宽度（px）：优先用容器实测宽度，测不到时按屏幕宽减去宿主内边距估算。 */
    private int availableWidth() {
        int w = content.getWidth();
        if (w > 0) return w;
        int screen = Ui.screenWidthPx(a);
        // ★ 这里必须和宿主（Ui.scaffold）用同一套内边距，否则估算的宽度和真实宽度对不上，
        //   列数会算错一档。宿主用的就是 Ui.wide()，这里保持一致（只是兜底估算，
        //   正常情况下容器宽度早就量出来了）。
        int hostPad = Ui.dp(a, Ui.wide(a) ? Ui.S6 : Ui.S4);
        return Math.max(Ui.dp(a, 200), screen - hostPad * 2);
    }

    /**
     * 列数：按「实际可用宽度 ÷ 目标缩略图边长」算，格子宽度再按实际宽度回填，
     * 所以一行正好铺满可用宽度，右侧不留白，也不会横向溢出。
     */
    private int columnsFor(int availPx) {
        // 与专业调色 / 相机图库同一套列数口径：手机 3 列，折叠屏 5 列，平板 / 宽屏 6 列
        return PhotoPicker.PickerKit.colsForAvailPx(a, availPx);
    }

    private View cell(final File f, int size) {
        final FrameLayout box = new FrameLayout(a);
        box.setClipToOutline(true);

        final ImageView iv = new ImageView(a);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        box.addView(iv, new FrameLayout.LayoutParams(-1, -1));

        final TextView ph = Ui.text(a, isRaw(f) ? "RAW" : (isVideo(f) ? "视频" : "···"),
                PhotoPicker.PickerKit.SP_CAPTION, M3.ON_SURFACE_VARIANT, true);
        ph.setGravity(Gravity.CENTER);
        box.addView(ph, new FrameLayout.LayoutParams(-1, -1));

        // 底部：文件名 + 时间（与专业调色 / 相机图库同一套遮罩文字条）
        LinearLayout cap = PhotoPicker.PickerKit.captionBar(a, f.getName(),
                PhotoPicker.PickerKit.timeText(f.lastModified()));
        box.addView(cap, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        String tag = isRaw(f) ? "RAW" : (isVideo(f) ? "视频" : null);
        if (tag != null) {
            TextView raw = Ui.badge(a, tag, Ui.TONE_NEUTRAL);
            FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
            rlp.topMargin = Ui.dp(a, Ui.S2);
            rlp.rightMargin = Ui.dp(a, Ui.S2);
            box.addView(raw, rlp);
        }

        // 勾选标记（左上角圆点，选中高亮描边；与专业调色 / 相机图库一致）
        final String pathKey = f.getAbsolutePath();
        final TextView check = PhotoPicker.PickerKit.addCheck(box);
        checks.put(pathKey, check);
        PhotoPicker.PickerKit.applyTileState(box, selectedPaths.contains(pathKey), selecting, check);

        box.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (selecting) toggleSelection(f, check);
                else openDetail(f);
            }
        });
        box.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                if (!selecting) enterSelection();   // 会 rebuild，旧的 check 已失效
                TextView c = checks.get(pathKey);
                toggleSelection(f, c != null ? c : check);
                return true;
            }
        });
        loadThumb(f, iv, ph);
        return box;
    }

    /** 预览条当前文件：优先保留仍在列表里的 focusFile，其次第一张已选，最后第一张。 */
    private void ensureFocus(List<File> list) {
        if (focusFile != null) {
            String cur = focusFile.getAbsolutePath();
            for (File f : list) {
                if (f.getAbsolutePath().equals(cur)) return;
            }
        }
        if (!selectedPaths.isEmpty()) {
            String first = selectedPaths.iterator().next();
            for (File f : list) {
                if (f.getAbsolutePath().equals(first)) { focusFile = f; return; }
            }
        }
        focusFile = list.isEmpty() ? null : list.get(0);
    }

    /** 刷新顶部预览条：当前照片文件名 + 大小。 */
    private void updatePreviewBar() {
        if (previewBar == null) return;
        if (focusFile != null && focusFile.exists()) {
            previewBar.set(focusFile.getName(), PhotoPicker.PickerKit.sizeText(focusFile.length()));
        } else if (!all.isEmpty()) {
            previewBar.set("未选择照片", "共 " + filtered().size() + " 张");
        } else {
            previewBar.set("未选择照片", "");
        }
    }

    // ---------------- 多选 + 合成所选 ----------------

    private void enterSelection() {
        selecting = true;
        selectedPaths.clear();
        selectionBar.setVisibility(View.VISIBLE);
        hintTv.setVisibility(View.GONE);
        if (selBtn != null) selBtn.setText("取消");
        updateSelectionUi();
        rebuild();
    }

    /** v0.5.32：全选当前文件夹/筛选下的照片。 */
    private void selectAllVisible() {
        if (!selecting) {
            selecting = true;
            selectionBar.setVisibility(View.VISIBLE);
            hintTv.setVisibility(View.GONE);
        }
        selectedPaths.clear();
        for (File f : filtered()) selectedPaths.add(f.getAbsolutePath());
        updateSelectionUi();
        rebuild();
    }

    /** v0.5.32：只选「今天下载/今天修改」的照片（本地相册没有 EXIF 拍摄时间可用）。 */
    private void selectTodayOnly() {
        if (!selecting) {
            selecting = true;
            selectionBar.setVisibility(View.VISIBLE);
            hintTv.setVisibility(View.GONE);
        }
        selectedPaths.clear();
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        long start = c.getTimeInMillis();
        for (File f : filtered()) {
            if (f.lastModified() >= start) selectedPaths.add(f.getAbsolutePath());
        }
        updateSelectionUi();
        rebuild();
        if (selectedPaths.isEmpty()) {
            toast("今天还没有照片");
        }
    }

    private void exitSelection() {
        selecting = false;
        selectedPaths.clear();
        checks.clear();
        selectionBar.setVisibility(View.GONE);
        hintTv.setVisibility(View.VISIBLE);
        if (selBtn != null) selBtn.setText("选择");
        updateSelectionUi();
        rebuild();
    }

    private void toggleSelection(File f, TextView check) {
        String k = f.getAbsolutePath();
        if (!selectedPaths.remove(k)) selectedPaths.add(k);
        focusFile = f;
        paintCheck(check, selectedPaths.contains(k));
        updatePreviewBar();
        updateSelectionUi();
    }

    private void paintCheck(TextView check, boolean on) {
        if (check == null) return;
        View tile = check.getParent() instanceof View ? (View) check.getParent() : null;
        PhotoPicker.PickerKit.applyTileState(tile, on, selecting, check);
    }

    private void updateSelectionUi() {
        int n = selectedPaths.size();
        if (selectionTv != null) selectionTv.setText("已选 " + n);
        if (composeBtn != null) composeBtn.setText(n > 0 ? "合成所选 (" + n + ")" : "合成所选");
    }

    private void composeSelected() {
        java.util.List<String> paths = new java.util.ArrayList<>();
        for (String p : selectedPaths) {
            if (!ShareUtil.isVideoName(p)) paths.add(p);
        }
        if (paths.size() < 2) {
            toast("至少选 2 张照片才能合成（视频不参与）");
            return;
        }
        exitSelection();
        try {
            HdrPage.openAndMerge(a, paths);
        } catch (Throwable t) {
            toast("打不开合成页：" + t);
        }
    }

    /** 顶部操作条上的文字按钮：触摸目标不小于 44dp。 */
    private TextView action(String s, View.OnClickListener l) {
        TextView t = Ui.textAction(a, s, l);
        t.setMinHeight(Ui.dp(a, Ui.TOUCH));
        return t;
    }

    /** 等宽排进一行。 */
    private void addEq(LinearLayout row, View v, boolean first) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f);
        if (!first) lp.leftMargin = Ui.dp(a, Ui.S2);
        row.addView(v, lp);
    }

    /** close() 之后线程池已 shutdown，再 execute 会抛 RejectedExecutionException 直接闪退。 */
    private void runOnPool(Runnable r) {
        try { pool.execute(r); } catch (Throwable ignored) { }
    }

    /**
     * 先探测再执行：明确解不了就弹中文诊断，用户点「仍然继续」才真的执行；
     * 探测不出来（未知）时照旧执行，绝不因此拦住用户。
     */
    private void probeThen(final File f, final Runnable go) {
        runOnPool(new Runnable() {
            @Override public void run() {
                final VideoProbe.Result r = VideoProbe.probe(f);
                ui.post(new Runnable() {
                    @Override public void run() { VideoProbe.promptIfBlocked(a, r, go); }
                });
            }
        });
    }

    private void loadThumb(final File f, final ImageView iv, final TextView ph) {
        final String key = "thumb:" + f.getAbsolutePath() + ":" + f.lastModified();
        Bitmap b = cache.get(key);
        if (b != null) { iv.setImageBitmap(b); ph.setVisibility(View.GONE); return; }
        iv.setTag(key);
        runOnPool(new Runnable() {
            @Override public void run() {
                try {
                    final Bitmap bm = isRaw(f)
                            ? EmbeddedJpeg.extractBitmap(f, 0, 400)
                            : (isVideo(f) ? videoFrame(f, 420) : decode(f, 420));
                    if (bm == null) return;
                    cache.put(key, bm);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (key.equals(iv.getTag())) {
                                iv.setImageBitmap(bm);
                                ph.setVisibility(View.GONE);
                            }
                        }
                    });
                } catch (Throwable ignored) { }
            }
        });
    }

    // ---------------- 全屏大图 + 统一动作枢纽 ----------------

    private void openDetail(File f) {
        closeDetail();
        focusFile = f;
        updatePreviewBar();
        detailFiles.clear();
        detailFiles.addAll(filtered());
        detailIndex = 0;
        for (int i = 0; i < detailFiles.size(); i++) {
            if (detailFiles.get(i).getAbsolutePath().equals(f.getAbsolutePath())) { detailIndex = i; break; }
        }
        if (detailFiles.isEmpty()) return;

        final FrameLayout d = new FrameLayout(a);
        d.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        d.setClickable(true);
        detail = d;

        final FrameLayout imageArea = new FrameLayout(a);
        // 下层放"上一张"，换图时它淡出、新图淡入 —— 纯 setImageBitmap 是硬切，看着很生硬
        detailPrev = new ImageView(a);
        detailPrev.setScaleType(ImageView.ScaleType.FIT_CENTER);
        detailPrev.setAlpha(0f);
        imageArea.addView(detailPrev, new FrameLayout.LayoutParams(-1, -1));
        detailImage = new ImageView(a);
        detailImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        imageArea.addView(detailImage, new FrameLayout.LayoutParams(-1, -1));
        detailHint = Ui.body(a, "加载中…");
        detailHint.setGravity(Gravity.CENTER);
        imageArea.addView(detailHint, new FrameLayout.LayoutParams(-1, -1));
        d.addView(imageArea, new FrameLayout.LayoutParams(-1, -1));

        // 顶部：返回 / 文件名 / 张数
        LinearLayout top = new LinearLayout(a);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(Ui.dp(a, Ui.S2), M3.statusBarInset(a) + Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2));
        GradientDrawable tg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xD9000000, 0x00000000});
        top.setBackground(tg);
        FrameLayout backBox = Ui.iconButton(a, M3Icon.BACK, M3.ON_SURFACE, new View.OnClickListener() {
            @Override public void onClick(View v) { closeDetail(); }
        });
        top.addView(backBox, new LinearLayout.LayoutParams(Ui.dp(a, 48), Ui.dp(a, 48)));
        detailTitle = Ui.text(a, "", 15, M3.ON_SURFACE, true);
        detailTitle.setSingleLine(true);
        detailTitle.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = Ui.dp(a, Ui.S2);
        top.addView(detailTitle, tlp);
        detailCounter = Ui.caption(a, "");
        top.addView(detailCounter);
        d.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // 底部：元信息 + 动作
        LinearLayout bottom = new LinearLayout(a);
        bottom.setOrientation(LinearLayout.VERTICAL);
        // 底部留出足够安全区，避免动作按钮落进手势导航区
        bottom.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S4), Ui.dp(a, 42));
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, 0xE6000000});
        bottom.setBackground(bg);
        detailMeta = Ui.caption(a, "");
        bottom.addView(detailMeta, new LinearLayout.LayoutParams(-1, -2));
        // 动作按钮单独放一个容器：旋转后整体重排，图片 / 标题 / 当前照片都不动
        detailActions = Ui.vbox(a);
        bottom.addView(detailActions, new LinearLayout.LayoutParams(-1, -2));
        addActionRows(detailActions);
        d.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        final GestureDetector gd = new GestureDetector(a, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (e1 == null || e2 == null) return false;
                float dx = e2.getX() - e1.getX(), dy = e2.getY() - e1.getY();
                if (Math.abs(dx) > Ui.dp(a, 48) && Math.abs(dx) > Math.abs(dy)) {
                    step(dx < 0 ? 1 : -1);
                    return true;
                }
                return false;
            }
        });
        imageArea.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) { return gd.onTouchEvent(e); }
        });

        try {
            ((ViewGroup) a.findViewById(android.R.id.content))
                    .addView(d, new FrameLayout.LayoutParams(-1, -1));
        } catch (Throwable t) {
            detail = null;
            return;
        }
        // 详情大图是叠在 content 上的独立页面：单独登记重排，
        // 旋转后底部的动作按钮按新宽度重排（窄屏两行、宽屏一行），
        // 当前照片、详情列表、已解码的大图都不动。
        M3.setRotatable(d, new M3.Rotatable() {
            @Override public void onRotated() { relayoutDetail(); }
        });
        showDetail();
    }

    /** 照片六个动作：调色 / 人像精修 / 套 LUT / HDR 合成 / 分享 / 删除；视频只有播放 / 分享 / 删除。 */
    private void addActionRows(LinearLayout parent) {
        // 用 Configuration 的窗口宽度（dp）：旋转那一刻 DisplayMetrics 可能还停在旧方向
        int widthDp = Ui.screenWidthDp(a);
        boolean twoRows = widthDp < 420;
        int gap = Ui.dp(a, Ui.S2);

        File curFile = current();
        if (curFile != null && isVideo(curFile)) {
            TextView bPlay = detailButton("播放视频", Ui.BTN_PRIMARY, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    final File f = current();
                    if (f == null) return;
                    // ★ 立刻在应用内播放：不再先排队等 VideoProbe 探测、也不再弹系统「打开方式」选择器
                    //   （旧流程两步都要等，用户反馈「反应太慢」）。应用内解不了时播放页会提供「用系统播放器」。
                    VideoPlayerPage.open(a, f);
                }
            });
            TextView bShareV = detailButton("分享", Ui.BTN_GHOST, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    File f = current();
                    if (f == null) return;
                    try { ShareUtil.share(a, f); }
                    catch (Throwable t) { toast("分享失败：" + t.getMessage()); }
                }
            });
            // ★ 剪辑与调色：保留多段拼接 + 七项调色 + 套 LUT，导出成新文件，原视频永远不动。
            //   （原来的「套 LUT」入口并进这里：调色之后本来就要接着套 LUT，分两个入口反而绕。）
            TextView bEditV = detailButton("剪辑调色", Ui.BTN_PRIMARY, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    File f = current();
                    if (f == null) return;
                    try {
                        VideoEditPage.open(a, f, new Runnable() {
                            @Override public void run() { reload(); }
                        });
                    } catch (Throwable t) { toast("打开剪辑与调色失败：" + t); }
                }
            });
            // ★ 视频转 Live：拖一段 1~10 秒 + 选封面帧，导出成 Android 动态照片，原视频不动。
            TextView bLiveV = detailButton("转 Live", Ui.BTN_SECONDARY, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    File f = current();
                    if (f == null) return;
                    try {
                        LivePhotoPage.open(a, f, new Runnable() {
                            @Override public void run() { reload(); }
                        });
                    } catch (Throwable t) { toast("打开视频转 Live 失败：" + t); }
                }
            });
            TextView bDelV = detailButton("删除", Ui.BTN_DANGER, new View.OnClickListener() {
                @Override public void onClick(View v) { confirmDelete(); }
            });
            int hv = Ui.dp(a, Ui.TOUCH);
            if (twoRows) {
                // 窄屏：3 + 2，五个按钮挤一行文字会被吃掉
                parent.addView(narrowRow(new TextView[]{bPlay, bEditV, bLiveV}, gap, hv), rowLp(gap));
                parent.addView(narrowRow(new TextView[]{bShareV, bDelV}, gap, hv), rowLp(gap));
            } else {
                LinearLayout row = new LinearLayout(a);
                row.setOrientation(LinearLayout.HORIZONTAL);
                TextView[] bs = new TextView[]{bPlay, bEditV, bLiveV, bShareV, bDelV};
                for (int i = 0; i < bs.length; i++) {
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, hv, 1f);
                    if (i > 0) lp.leftMargin = gap;
                    row.addView(bs[i], lp);
                }
                parent.addView(row, rowLp(gap));
            }
            return;
        }

        View.OnClickListener edit = new View.OnClickListener() {
            @Override public void onClick(View v) {
                File f = current();
                if (f != null) EditorPage.open(a, f.getAbsolutePath());
            }
        };
        View.OnClickListener beauty = new View.OnClickListener() {
            @Override public void onClick(View v) {
                File f = current();
                if (f == null) return;
                if (isRaw(f)) { toast("RAW 请先用 HDR 或调色导出 JPG"); return; }
                try { BeautyPage.open(a, f.getAbsolutePath()); }
                catch (Throwable t) { toast("打不开人像精修：" + t); }
            }
        };
        View.OnClickListener hdr = new View.OnClickListener() {
            @Override public void onClick(View v) {
                File f = current();
                if (f != null) HdrPage.openManual(a, f.getAbsolutePath());
            }
        };
        View.OnClickListener del = new View.OnClickListener() {
            @Override public void onClick(View v) { confirmDelete(); }
        };
        View.OnClickListener share = new View.OnClickListener() {
            @Override public void onClick(View v) {
                File f = current();
                if (f == null) return;
                try { ShareUtil.share(a, f); }
                catch (Throwable t) { toast("分享失败：" + t.getMessage()); }
            }
        };
        // ★ 套 LUT：直接在相册里选风格并导出，不用先绕进调色页。
        //   选择器里每张卡片显示的就是「这张照片套上该 LUT 之后」的效果，选完一键存新文件。
        View.OnClickListener lut = new View.OnClickListener() {
            @Override public void onClick(View v) {
                File f = current();
                if (f == null) return;
                if (isRaw(f)) { toast("RAW 请先用 HDR 或调色导出 JPG"); return; }
                try { LutPicker.open(a, f, null); }
                catch (Throwable t) { toast("打开 LUT 选择器失败：" + t); }
            }
        };

        TextView bEdit = detailButton("调色", Ui.BTN_PRIMARY, edit);
        TextView bBeauty = detailButton("人像精修", Ui.BTN_SECONDARY, beauty);
        TextView bLut = detailButton("套 LUT", Ui.BTN_SECONDARY, lut);
        TextView bHdr = detailButton("HDR 合成", Ui.BTN_SECONDARY, hdr);
        TextView bShare = detailButton("分享", Ui.BTN_GHOST, share);
        TextView bDel = detailButton("删除", Ui.BTN_DANGER, del);

        int h = Ui.dp(a, Ui.TOUCH);
        if (twoRows) {
            // 窄屏：3 + 3，避免 6 个挤成一条看不清
            parent.addView(narrowRow(new TextView[]{bEdit, bBeauty, bLut}, gap, h), rowLp(gap));
            parent.addView(narrowRow(new TextView[]{bHdr, bShare, bDel}, gap, h), rowLp(gap));
        } else {
            LinearLayout row = new LinearLayout(a);
            row.setOrientation(LinearLayout.HORIZONTAL);
            TextView[] bs = new TextView[]{bEdit, bBeauty, bLut, bHdr, bShare, bDel};
            for (int i = 0; i < bs.length; i++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, h, 1f);
                if (i > 0) lp.leftMargin = gap;
                row.addView(bs[i], lp);
            }
            parent.addView(row, rowLp(gap));
        }
    }

    /** 把任意个按钮等宽排一行。 */
    private LinearLayout narrowRow(TextView[] bs, int gap, int h) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < bs.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, h, 1f);
            if (i > 0) lp.leftMargin = gap;
            row.addView(bs[i], lp);
        }
        return row;
    }

    private LinearLayout.LayoutParams rowLp(int topMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = Ui.dp(a, Ui.S3);
        return lp;
    }

    /** 详情页动作按钮：走统一按钮样式；窄屏时收紧左右内边距，避免文字被挤掉。 */
    private TextView detailButton(String text, int style, View.OnClickListener l) {
        TextView t = Ui.button(a, text, style, l);
        t.setTextSize(13);
        t.setPadding(Ui.dp(a, Ui.S2), 0, Ui.dp(a, Ui.S2), 0);
        return t;
    }

    private File current() {
        if (detailFiles.isEmpty() || detailIndex < 0 || detailIndex >= detailFiles.size()) return null;
        return detailFiles.get(detailIndex);
    }

    private void step(int delta) {
        int ni = detailIndex + delta;
        if (ni < 0 || ni >= detailFiles.size()) return;
        detailIndex = ni;
        detailDir = delta;   // 记住方向，让新图从对侧滑进来
        showDetail();
    }

    /**
     * 换图统一走这里，做「上一层淡出 + 新图淡入」的交叉淡变。
     *
     * <p>原来三处都是直接 {@code setImageBitmap}，画面是硬切的：手指一划，图"啪"一下
     * 就换成另一张，观感很生硬。这里把旧画面挪到下层 ImageView 上淡出，
     * 新图带一点点方向位移淡入，翻页就有了连续感。</p>
     *
     * @param dir +1 下一张（从右侧滑入）/ -1 上一张（从左侧滑入）/ 0 纯淡入
     */
    private void setDetailBitmap(android.graphics.Bitmap bm, final int dir) {
        if (detailImage == null) return;
        try {
            detailImage.animate().cancel();
            if (detailPrev != null) {
                detailPrev.animate().cancel();
                android.graphics.drawable.Drawable cur = detailImage.getDrawable();
                // 只有当前确实有画面、且和新的不是同一张时，才值得留一层淡出
                if (cur instanceof android.graphics.drawable.BitmapDrawable
                        && detailImage.getAlpha() > 0.15f) {
                    android.graphics.Bitmap cb =
                            ((android.graphics.drawable.BitmapDrawable) cur).getBitmap();
                    if (cb != null && !cb.isRecycled() && cb != bm) {
                        detailPrev.setImageBitmap(cb);
                        detailPrev.setAlpha(detailImage.getAlpha());
                        detailPrev.animate().alpha(0f).setDuration(200).start();
                    }
                } else {
                    detailPrev.setAlpha(0f);
                }
            }
        } catch (Throwable ignored) { }

        detailImage.setImageBitmap(bm);
        detailImage.setTranslationX(0f);
        if (bm == null) {
            detailImage.setAlpha(1f);
            return;
        }
        float d = a.getResources().getDisplayMetrics().density;
        if (d <= 0f) d = 2f;
        int shift = dir == 0 ? 0 : (int) (dir * 26 * d);
        detailImage.setAlpha(0.12f);
        detailImage.setTranslationX(shift);
        detailImage.setScaleX(0.992f);
        detailImage.setScaleY(0.992f);
        detailImage.animate().alpha(1f).translationX(0f).scaleX(1f).scaleY(1f)
                .setDuration(210)
                .setInterpolator(new android.view.animation.DecelerateInterpolator())
                .start();
    }

    private void showDetail() {
        File f = current();
        if (f == null) return;
        detailTitle.setText(f.getName());
        detailCounter.setText((detailIndex + 1) + " / " + detailFiles.size());
        String d = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(f.lastModified()));
        detailMeta.setText(d + " · " + fmtSize(f.length()) + " · "
                + (isRaw(f) ? "RAW" : (isVideo(f) ? "视频" : "JPG")));
        // 详情页可能从照片滑到视频（或反过来）：动作按钮跟着当前文件重建
        if (detailActions != null) {
            detailActions.removeAllViews();
            addActionRows(detailActions);
        }
        loadPreview(f);
        detailDir = 0;   // 方向只对本次切换有效，用完复位；下次打开详情就是纯淡入
    }

    private void loadPreview(final File f) {
        final int req = ++detailReq;
        final String fullKey = "full:" + f.getAbsolutePath() + ":" + f.lastModified();
        final String thumbKey = "thumb:" + f.getAbsolutePath() + ":" + f.lastModified();
        if (isVideo(f)) {
            // 视频不做全屏逐帧解码：取一帧当封面，点「播放视频」交给系统播放器
            Bitmap cover = cache.get(fullKey);
            if (cover != null && !cover.isRecycled()) {
                setDetailBitmap(cover, detailDir);
                detailHint.setVisibility(View.GONE);
                detailDir = 0;
                return;
            }
            final Bitmap tv = cache.get(thumbKey);
            if (tv != null && !tv.isRecycled()) {
                setDetailBitmap(tv, detailDir);
                detailHint.setVisibility(View.GONE);
            } else {
                setDetailBitmap(null, 0);
                detailHint.setVisibility(View.VISIBLE);
                detailHint.setText("读取视频封面…");
            }
            runOnPool(new Runnable() {
                @Override public void run() {
                    final Bitmap bm = videoFrame(f, 1600);
                    if (bm != null) cache.put(fullKey, bm);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (detail == null || req != detailReq) {
                                if (bm != null && cache.get(fullKey) != bm) bm.recycle();
                                return;
                            }
                            if (bm != null) {
                                setDetailBitmap(bm, 0);
                                detailHint.setVisibility(View.GONE);
                            } else if (tv == null || tv.isRecycled()) {
                                detailHint.setVisibility(View.VISIBLE);
                                detailHint.setText("视频 · 点「播放视频」观看");
                            }
                        }
                    });
                }
            });
            // 顺手探一下这台设备解不解得动：解不了就把原因直接写在详情页里，别让用户对着黑屏猜。
            // 已经有封面（说明确实能解）就不多嘴；探测不出来也什么都不做。
            runOnPool(new Runnable() {
                @Override public void run() {
                    final VideoProbe.Result pr = VideoProbe.probe(f);
                    if (pr == null || !pr.blocked || pr.message == null || pr.message.length() == 0) return;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (detail == null || req != detailReq) return;
                            Bitmap c = cache.get(fullKey);
                            if (c != null && !c.isRecycled()) return;
                            detailHint.setVisibility(View.VISIBLE);
                            detailHint.setText(pr.message);
                        }
                    });
                }
            });
            detailDir = 0;
            return;
        }
        Bitmap full = cache.get(fullKey);
        if (full != null && !isRaw(f)) {
            setDetailBitmap(full, detailDir);
            detailHint.setVisibility(View.GONE);
            return;
        }
        // 高清未命中：先用 420px 缩略图秒开占位，再异步解码 1800px 高清替换
        final Bitmap thumb = cache.get(thumbKey);
        if (thumb != null && !thumb.isRecycled()) {
            setDetailBitmap(thumb, detailDir);
            detailHint.setVisibility(View.GONE);
        } else {
            setDetailBitmap(null, 0);
            detailHint.setVisibility(View.VISIBLE);
            detailHint.setText(isRaw(f) ? "读取 RAW 内嵌预览…" : "加载中…");
        }
        runOnPool(new Runnable() {
            @Override public void run() {
                final Bitmap bm = isRaw(f)
                        ? safeRawPreview(f)
                        : decode(f, 1800);
                if (bm != null) cache.put(fullKey, bm);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (detail == null || req != detailReq) {
                            // 只回收没进缓存的那份，避免误回收已被缓存引用的位图
                            if (bm != null && cache.get(fullKey) != bm) bm.recycle();
                            return;
                        }
                        if (bm != null) {
                            // 缩略图 → 高清是同一次切换的收尾，纯淡入就好，不要再带方向位移
                            setDetailBitmap(bm, 0);
                            detailHint.setVisibility(View.GONE);
                        } else if (thumb == null || thumb.isRecycled()) {
                            detailHint.setVisibility(View.VISIBLE);
                            detailHint.setText(isRaw(f)
                                    ? "该 RAW 没有可用的内嵌预览\n请用「HDR 合成」或「调色」导出 JPG"
                                    : "无法预览");
                        }
                    }
                });
            }
        });
    }

    private static Bitmap safeRawPreview(File f) {
        try { return EmbeddedJpeg.extractBitmap(f, 0, 1600); }
        catch (Throwable t) { return null; }
    }

    private void confirmDelete() {
        final File f = current();
        if (f == null) return;
        boolean vid = isVideo(f);
        UiDialog.confirm(a, vid ? "删除视频" : "删除照片", f.getName() + " 将从本机相册删除。",
                "删除", new Runnable() {
                    @Override public void run() {
                        if (f.delete()) {
                            closeDetail();
                            reload();
                            MainActivity.refreshHome();
                        } else {
                            toast("删除失败");
                        }
                    }
                },
                "取消", null);
    }

    // ---------------- 工具 ----------------

    private List<File> filtered() {
        List<File> out = new ArrayList<>();
        for (File f : all) {
            boolean v = isVideo(f);
            if ("jpg".equals(filter) && (isRaw(f) || v)) continue;
            if ("raw".equals(filter) && !isRaw(f)) continue;
            if ("video".equals(filter) && !v) continue;
            out.add(f);
        }
        return out;
    }

    private static boolean isRaw(File f) {
        return f.getName().toLowerCase(Locale.US).endsWith(".rw2");
    }

    private static boolean isVideo(File f) {
        return f != null && ShareUtil.isVideoName(f.getName());
    }

    /** 从本机视频里取一帧当缩略图 / 详情封面。 */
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

    private static Bitmap decode(File f, int max) {
        // 走 BeautyPage 的 EXIF 方向解码，竖拍照片不会被转 90°
        try { return BeautyPage.decodeUpright(f, max); } catch (Throwable ignored) { }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        int sample = 1;
        while (o.outWidth / sample > max || o.outHeight / sample > max) sample *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        return BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
    }

    private static String fmtSize(long s) {
        if (s >= 1073741824L) return String.format(Locale.US, "%.1f GB", s / 1073741824.0);
        if (s >= 1048576L) return String.format(Locale.US, "%.1f MB", s / 1048576.0);
        return (s / 1024) + " KB";
    }

    private static String dateKey(File f) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(f.lastModified()));
    }

    private static String formatDate(String key) {
        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
        return today.equals(key) ? "今天 · " + key : key;
    }

    /** 提示统一走页内提示条，不再用系统 Toast。 */
    private void toast(String s) { UiDialog.snack(a, s); }
}
