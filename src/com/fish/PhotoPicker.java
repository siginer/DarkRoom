package com.fish;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.fish.lumixhub.M3;
import com.fish.lumixhub.M3Icon;
import com.fish.lumixhub.Ui;
import com.fish.lumixhub.UiDialog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * v13「选图」页：缩略图网格（3 列）+ 顶部大预览。
 *
 * 为什么自己写：宿主 APK 里没有 RecyclerView 的运行时依赖（只在编译期 jar 里有），
 * 所以这里用 ScrollView + GridLayout 手排，纯 Java + android.jar 实现。
 *
 * 性能/内存：
 *   · 缩略图长边 240，缓存到 files 目录（/data/user/0/包名/files/picker_thumbs/<hash>.jpg），
 *     二次进入直接读缓存，不再解码原图（原图动辄 10~20MB）；
 *   · 解码全部在后台单线程串行做，逐张 post 到 UI，主线程不卡；
 *   · 大预览长边 600，切换选中项时重算并回收上一张。
 *
 * 列表来源（任务书）：/sdcard/DCIM/LUMIXLab、/sdcard/Pictures/LUMIXLab、/sdcard/DCIM/Camera
 * 里的 jpg，按修改时间倒序，最多 200 张。
 */
public final class PhotoPicker {

    private static final String TAG = "LumixPicker";
    /** 缩略图长边（任务书 240） */
    static final int THUMB_SIDE = 240;
    /** 顶部大预览长边（任务书 ~600） */
    static final int PREVIEW_SIDE = 600;
    /** 最多列出的张数 */
    static final int MAX_PHOTOS = 200;
    /** 网格列数 */
    static final int COLS = 3;
    private static final String THUMB_DIR = "picker_thumbs";

    /** 选中回调 */
    public interface OnPick {
        void onPick(File f);
    }

    private static OnPick extCb;
    private static Activity extAct;
    private static PhotoPicker extPicker;
    /** 当前打开的选图页：硬件返回键要先关它，否则会直接把 Activity 退掉。 */
    private static PhotoPicker I;

    private final Activity a;
    private final float den;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final OnPick cb;
    private final File current;
    /** 确认按钮文案：人像 / HDR 用「用这张美化」，调色入口用「用这张调色」。 */
    private final String confirmLabel;

    private FrameLayout root;
    private LinearLayout body;
    /** 缩略图网格的滚动容器（旋转重排后要接回滚动位置） */
    private ScrollView scView;
    /** 每个格子已解码的缩略图（重建格子后直接贴回，不重新解码） */
    private final Bitmap[] cellBmps = new Bitmap[MAX_PHOTOS];
    /** 照片列表是否已经扫完 */
    private boolean listLoaded;
    /** 旋转重排进行中：防止 onRotated 递归重入 */
    private boolean rotating;
    private FrameLayout previewBox;
    private ImageView bigPreview;
    private TextView infoTxt;
    /** 顶部预览条：当前选中照片文件名 / 大小（三处选片页共用同一组件）。 */
    private PickerKit.PreviewBar previewBar;
    private final View[] cells = new View[MAX_PHOTOS];
    /** 每个格子的勾选标记（单选：仅选中项显示）。 */
    private final TextView[] checkViews = new TextView[MAX_PHOTOS];
    private GridLayout grid;
    private View barView;
    private int cols = COLS;
    private List<File> photos = new ArrayList<>();
    private int selected = -1;
    private volatile boolean closed = false;
    private volatile boolean loadingThumbs = false;
    private Bitmap bigBmp;

    private PhotoPicker(Activity act, File cur, OnPick c, String label) {
        a = act;
        den = act.getResources().getDisplayMetrics().density;
        current = cur;
        cb = c;
        confirmLabel = (label == null || label.trim().isEmpty()) ? "用这张美化" : label;
    }

    // ================= 对外 =================

    public static void open(Activity act, File current, OnPick cb) {
        open(act, current, cb, null);
    }

    /** 带确认按钮文案的入口（调色入口传「用这张调色」）。 */
    public static void open(Activity act, File current, OnPick cb, String confirmLabel) {
        if (act == null) return;
        try {
            NativeRes.init(act);
            PhotoPicker p = new PhotoPicker(act, current, cb, confirmLabel);
            p.build();
            // 登记旋转重排：方向变了由本页自己按新方向重排（选中项 / 回调都不丢）
            M3.setRotatable(p.root, new M3.Rotatable() {
                @Override public void onRotated() { p.rebuild(); }
            });
            p.show();
            I = p;
            extCb = cb;
            extAct = act;
            extPicker = p;
        } catch (Throwable t) {
            Log.d(TAG, "选图页打开失败：" + t);
            UiDialog.snack(act, "选图页打开失败：" + t);
        }
    }

    // ================= 布局 =================

    /** 设计 dp → 实际 px（统一走新设计系统的 dp 刻度）。 */
    private int dp(float designDp) {
        return Ui.dp(a, designDp);
    }

    /**
     * 网格列数：按朝向与可用宽度给。
     *
     * <p>★ 双栏只在 {@link Ui#sideMode} 成立时用，列数也按同一个口径给：横屏双栏里网格只占
     * 右半边，列数给多；竖屏（哪怕是 800dp 的平板竖屏）网格占满整宽，按整宽给列数。
     * 拿 {@code Ui.wide()} 当朝向用会让竖屏也走双栏，网格被挤成一条。</p>
     */
    private int gridCols() {
        try {
            // 用 Configuration.screenWidthDp：DisplayMetrics 的像素宽度在
            // onConfigurationChanged 那一刻可能还停在旧方向，列数就会算错
            int dw = Ui.screenWidthDp(a);
            int padDp = Ui.wide(a) ? PickerKit.PAD_H_WIDE : PickerKit.PAD_H_NARROW;
            // 横屏双栏时网格只占右栏，按右栏实际可用宽度给列数；
            // 手机 3 列，折叠屏 / 平板宽屏 5-6 列（与本地相册同一套口径）
            // 横屏右栏本身没有左右内边距，网格直接吃满右栏宽度
            int avail = Ui.sideMode(a) ? rightColDp() : dw - padDp * 2;
            return PickerKit.colsForWidthDp(Math.max(0, avail));
        } catch (Throwable t) {
            return COLS;
        }
    }

    /** 横屏双栏时右栏（缩略图网格）宽度：统一走 Ui.rightColumnWidth（30%，夹 320–420dp）。 */
    private int rightColPx() {
        return Ui.rightColumnWidth(a);
    }

    private int rightColDp() {
        float d = a.getResources().getDisplayMetrics().density;
        if (d <= 0f) d = 2f;
        return Math.round(rightColPx() / d);
    }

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
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setClickable(true);
        root.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 顶栏：返回 + 标题
        Ui.AppBar bar = Ui.appBar(a, "选择照片", new Runnable() {
            @Override public void run() { close(); }
        });
        barView = bar.view;
        col.addView(barView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 顶部预览条：当前选中照片文件名 / 大小（三处选片页共用）
        final int padH = PickerKit.padH(a);
        final int padDp = Ui.wide(a) ? PickerKit.PAD_H_WIDE : PickerKit.PAD_H_NARROW;
        previewBar = PickerKit.previewBar(a);
        col.addView(previewBar.view, Ui.lpMargin(a, -1, -2, padDp, 0, padDp, Ui.S2));

        // 顶部大预览（当前选中项，长边 600）
        previewBox = new FrameLayout(a);
        previewBox.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_LOWEST, Ui.R_L));
        previewBox.setClipToOutline(true);
        bigPreview = new ImageView(a);
        bigPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        previewBox.addView(bigPreview, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 扫描 / 选中状态
        infoTxt = Ui.text(a, "正在扫描照片…", PickerKit.SP_BODY, M3.ON_SURFACE_VARIANT, false);
        infoTxt.setSingleLine(true);
        infoTxt.setEllipsize(TextUtils.TruncateAt.END);
        infoTxt.setPadding(padH, Ui.dp(a, Ui.S2), padH, Ui.dp(a, Ui.S2));

        // 缩略图网格（ScrollView + GridLayout 手排）
        ScrollView sc = new ScrollView(a);
        sc.setVerticalScrollBarEnabled(false);
        sc.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scView = sc;
        body = Ui.vbox(a);
        sc.addView(body, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        grid = new GridLayout(a);
        cols = gridCols();
        grid.setColumnCount(cols);
        grid.setRowCount(1);

        if (Ui.sideMode(a)) {
            // 横屏且够宽：左大预览 / 右缩略图网格
            // ★ 不能拿 Ui.wide() 当朝向：主力平板竖屏就有 800dp，wide 在竖屏同样为真
            LinearLayout row = new LinearLayout(a);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.TOP);
            LinearLayout left = Ui.vbox(a);
            left.setPadding(padH, 0, 0, 0);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, 0, 1f);
            plp.rightMargin = Ui.dp(a, Ui.S3);
            left.addView(previewBox, plp);
            LinearLayout right = Ui.vbox(a);
            right.addView(infoTxt, new LinearLayout.LayoutParams(-1, -2));
            right.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));
            row.addView(left, new LinearLayout.LayoutParams(0, -1, 1f));
            row.addView(right, new LinearLayout.LayoutParams(rightColPx(), -1));
            col.addView(row, new LinearLayout.LayoutParams(-1, 0, 1f));
        } else {
            // 窄屏：上大预览 / 下缩略图网格
            int ph = (int) (Ui.screenHeightPx(a) * 0.30f);
            ph = Math.max(Ui.dp(a, 180), Math.min(Ui.dp(a, 320), ph));
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, ph);
            plp.leftMargin = padH;
            plp.rightMargin = padH;
            col.addView(previewBox, plp);
            col.addView(infoTxt, new LinearLayout.LayoutParams(-1, -2));
            col.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));
        }

        // 底部操作条
        LinearLayout bottom = Ui.hbox(a);
        bottom.setBackgroundColor(M3.SURFACE);
        bottom.setPadding(padH, Ui.dp(a, Ui.S2), padH, Ui.dp(a, Ui.S3));
        TextView sys = Ui.button(a, "系统相册", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { pickSystem(); }
        });
        bottom.addView(sys, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        TextView use = Ui.button(a, confirmLabel, Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { useSelected(); }
        });
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f);
        ulp.leftMargin = Ui.dp(a, Ui.S3);
        bottom.addView(use, ulp);
        col.addView(bottom, new LinearLayout.LayoutParams(-1, -2));

        // 加载态
        showLoading();

        noBars(root);
    }

    /**
     * 屏幕方向变了：就地按新方向重排，状态不清空。
     *
     * <p>只重建本页根视图里的内容，下层页面不受影响。选中的照片（selected）、
     * 回调（cb）、已滚动的位置都接回来；缩略图直接贴回，不重新解码。</p>
     */
    private void rebuild() {
        try {
            if (closed) return;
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
                final int scY = scView != null ? scView.getScrollY() : 0;
                final String info = infoTxt != null ? infoTxt.getText().toString() : "";

                root.removeAllViews();
                buildContent();

                // 照片已经扫完就按新列数重排网格，否则继续显示扫描态
                if (listLoaded) buildGrid();

                // 选中态 + 文案 + 预览条 + 大预览位图都接回来
                if (infoTxt != null) infoTxt.setText(info);
                updatePreviewBar();
                if (bigBmp != null && !bigBmp.isRecycled() && bigPreview != null) {
                    bigPreview.setImageBitmap(bigBmp);
                }
                applyInsets();
                // 根视图高度要等下一帧布局才对，inset 补一次
                root.post(new Runnable() {
                    @Override public void run() { applyInsets(); }
                });

                if (scView != null && scY > 0) {
                    scView.post(new Runnable() {
                        @Override public void run() {
                            try {
                                if (scView != null) scView.scrollTo(0, scY);
                            } catch (Throwable ignored) { }
                        }
                    });
                }
                Log.d(TAG, "旋转重排完成 横屏=" + Ui.landscape(a) + " 双栏=" + Ui.sideMode(a) + " cols=" + cols);
            } finally {
                rotating = false;
            }
        } catch (Throwable t) {
            Log.d(TAG, "旋转重排失败：" + t);
        }
    }

    /** 加载态：扫描目录中。 */
    private void showLoading() {
        if (body == null) return;
        body.removeAllViews();
        LinearLayout box = Ui.vbox(a);
        box.setPadding(0, Ui.dp(a, Ui.S4), 0, Ui.dp(a, Ui.S4));
        box.addView(Ui.progress(a, true), Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, 0, 0, 0));
        body.addView(box, new LinearLayout.LayoutParams(-1, -2));
    }

    private void show() {
        ViewGroup host = null;
        try {
            View v = a.findViewById(android.R.id.content);
            if (v instanceof ViewGroup) host = (ViewGroup) v;
        } catch (Throwable ignored) { }
        if (host == null) host = (ViewGroup) a.getWindow().getDecorView();
        host.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        applyInsets();
        root.post(new Runnable() {
            @Override public void run() { applyInsets(); }
        });
        root.setAlpha(0f);
        root.animate().alpha(1f).setDuration(150).start();
        loadList();
    }

    private void applyInsets() {
        try {
            int b = 0;
            View d = a.getWindow().getDecorView();
            if (android.os.Build.VERSION.SDK_INT >= 30 && d != null) {
                android.view.WindowInsets wi = d.getRootWindowInsets();
                if (wi != null) {
                    b = wi.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom;
                }
            }
            if (b <= 0) b = dimen("navigation_bar_height");
            if (body != null) {
                int padH = PickerKit.padH(a);
                body.setPadding(padH, 0, padH, Ui.dp(a, Ui.S3) + b);
            }
            if (barView != null) {
                int t = M3.statusBarInset(a);
                barView.setPadding(barView.getPaddingLeft(), t, barView.getPaddingRight(), 0);
                barView.setMinimumHeight(t + Ui.dp(a, 56));
            }
        } catch (Throwable ignored) { }
    }

    private int dimen(String name) {
        try {
            int i = a.getResources().getIdentifier(name, "dimen", "android");
            return i == 0 ? 0 : a.getResources().getDimensionPixelSize(i);
        } catch (Throwable t) { return 0; }
    }

    // ================= 列表 =================

    /** 扫描 3 个来源目录里的 jpg，按时间倒序，最多 MAX_PHOTOS 张 */
    static List<File> scanPhotos(int max) {
        String root = Environment.getExternalStorageDirectory().getAbsolutePath();
        String[] dirs = {root + "/DCIM/LUMIXLab", root + "/Pictures/LUMIXLab", root + "/Pictures/LumixHub",
                root + "/DCIM/LumixHub", root + "/Download/LumixHub", root + "/DCIM/Camera"};
        ArrayList<File> out = new ArrayList<File>();
        HashSet<String> seen = new HashSet<String>();
        for (String d : dirs) {
            File dir = new File(d);
            File[] fs = null;
            try { fs = dir.listFiles(); } catch (Throwable ignored) { }
            if (fs == null) continue;
            for (File f : fs) {
                if (f == null || !f.isFile()) continue;
                String n = f.getName();
                if (n.startsWith(".")) continue;
                String lo = n.toLowerCase(Locale.US);
                if (!lo.endsWith(".jpg") && !lo.endsWith(".jpeg")) continue;
                if (f.length() < 8192) continue;
                if (!seen.add(f.getAbsolutePath())) continue;
                out.add(f);
            }
        }
        Collections.sort(out, new Comparator<File>() {
            @Override public int compare(File x, File y) {
                return Long.compare(y.lastModified(), x.lastModified());
            }
        });
        if (out.size() > max) return new ArrayList<File>(out.subList(0, max));
        return out;
    }

    private void loadList() {
        new Thread(new Runnable() {
            @Override public void run() {
                final List<File> list = scanPhotos(MAX_PHOTOS);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        photos = list;
                        listLoaded = true;
                        buildGrid();
                        infoTxt.setText("共 " + list.size() + " 张");
                        if (list.isEmpty()) {
                            return;
                        }
                        int idx = 0;
                        if (current != null) {
                            for (int i = 0; i < list.size(); i++) {
                                if (list.get(i).getAbsolutePath().equals(current.getAbsolutePath())) {
                                    idx = i;
                                    break;
                                }
                            }
                        }
                        select(idx, true);
                        loadThumbs();
                    }
                });
            }
        }, "PickerScan").start();
    }

    private void buildGrid() {
        if (body != null) body.removeAllViews();
        if (photos.isEmpty()) {
            updatePreviewBar();
            // 空态：给出明确出口（去系统相册挑一张）
            if (body != null) {
                body.addView(Ui.empty(a, M3Icon.PHOTO, "没找到照片",
                        "从 DCIM / Pictures 等目录读取 JPG；也可以直接用系统相册选一张。",
                        "系统相册", new View.OnClickListener() {
                            @Override public void onClick(View v) { pickSystem(); }
                        }), new LinearLayout.LayoutParams(-1, -2));
            }
            return;
        }
        grid.setColumnCount(cols);
        int gap = Ui.dp(a, PickerKit.GRID_GAP);
        int padH = PickerKit.padH(a);
        int screenW = Ui.screenWidthPx(a);
        int availW = Ui.sideMode(a) ? rightColPx() : screenW - padH * 2;
        // 正方形卡片：格子高度 = 格子宽度（列宽按可用宽度与间距反推）
        int cellW = Math.max(Ui.dp(a, 72), (availW - gap * (cols - 1)) / cols);
        int rowCount = (photos.size() + cols - 1) / cols;
        grid.setRowCount(Math.max(1, rowCount));
        for (int i = 0; i < photos.size(); i++) {
            final int idx = i;
            final File f = photos.get(i);
            FrameLayout cell = new FrameLayout(a);
            cell.setClickable(true);
            cell.setFocusable(true);
            cell.setClipToOutline(true);

            ImageView iv = new ImageView(a);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackgroundColor(M3.SURFACE_CONTAINER);
            // 已经解过码的缩略图直接贴回（旋转重排后不用重新解码）
            if (cellBmps[i] != null && !cellBmps[i].isRecycled()) {
                try { iv.setImageBitmap(cellBmps[i]); } catch (Throwable ignored) { }
            }
            cell.addView(iv, new FrameLayout.LayoutParams(-1, -1));

            // 底部文件名 + 时间（统一遮罩文字条）
            LinearLayout cap = PickerKit.captionBar(a, f.getName(),
                    PickerKit.timeText(f.lastModified()));
            cell.addView(cap, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

            // 左上角勾选标记（单选：只有选中项显示 + 高亮描边）
            TextView check = PickerKit.addCheck(cell);
            checkViews[i] = check;
            PickerKit.applyTileState(cell, selected == i, false, check);

            cell.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { select(idx, false); }
            });
            cells[i] = cell;

            GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                    GridLayout.spec(i / cols), GridLayout.spec(i % cols, 1f));
            lp.width = 0;
            lp.height = cellW;
            lp.rightMargin = (i % cols == cols - 1) ? 0 : gap;
            lp.bottomMargin = gap;
            grid.addView(cell, lp);
        }
        if (body != null) {
            body.addView(grid, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        updatePreviewBar();
    }

    /** 后台串行解码缩略图（缓存到 files 目录），逐张 post 到 UI */
    private void loadThumbs() {
        if (loadingThumbs) return;
        loadingThumbs = true;
        final Object[] arr = photos.toArray();
        new Thread(new Runnable() {
            @Override public void run() {
                File cacheDir = thumbDir(a);
                for (int i = 0; i < arr.length; i++) {
                    if (closed) return;
                    final File f = (File) arr[i];
                    final Bitmap bmp = thumbOf(a, f, cacheDir);
                    if (bmp == null) continue;
                    final int idx = i;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (closed) return;
                            if (idx < cellBmps.length) cellBmps[idx] = bmp;
                            View cell = idx < cells.length ? cells[idx] : null;
                            // 格子是 FrameLayout（子 0 是缩略图 ImageView）：按 ViewGroup 取第 0 个子视图。
                            // 之前写成 instanceof LinearLayout 永远不成立，缩略图解码了也贴不进格子 → 全是黑底。
                            View v = (cell instanceof ViewGroup) ? ((ViewGroup) cell).getChildAt(0) : null;
                            if (v instanceof ImageView) ((ImageView) v).setImageBitmap(bmp);
                        }
                    });
                }
            }
        }, "PickerThumbs").start();
    }

    static File thumbDir(Activity act) {
        File d = new File(act.getFilesDir(), THUMB_DIR);
        if (!d.isDirectory() && !d.mkdirs()) {
            return act.getCacheDir();
        }
        return d;
    }

    /** 缩略图：优先读 files 缓存（长边 240），没有就解码原图→缩放→写缓存 */
    static Bitmap thumbOf(Activity act, File f, File cacheDir) {
        try {
            File cache = new File(cacheDir, cacheName(f));
            if (cache.isFile() && cache.length() > 512) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                Bitmap b = BitmapFactory.decodeFile(cache.getAbsolutePath(), o);
                if (b != null) return b;
            }
            Bitmap b = BeautyPage.decodeUpright(f, THUMB_SIDE);
            if (b == null) return null;
            try {
                java.io.BufferedOutputStream fos = new java.io.BufferedOutputStream(
                        new FileOutputStream(cache), 64 * 1024);
                try {
                    b.compress(Bitmap.CompressFormat.JPEG, 85, fos);
                    fos.flush();
                } finally {
                    try { fos.close(); } catch (Throwable ignored) { }
                }
            } catch (Throwable ignored) { }
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    static String cacheName(File f) {
        String raw = f.getAbsolutePath() + "|" + f.lastModified() + "|" + f.length();
        long h = 1125899906842597L;   // 简单 64 位散列（不引 md5 生态）
        for (int i = 0; i < raw.length(); i++) h = 31 * h + raw.charAt(i);
        return "t" + Long.toHexString(h) + ".jpg";
    }

    // ================= 选中 / 大预览 =================

    /** 套用某个格子的选中态（高亮描边 + 勾选标记）。 */
    private void applyCellState(int idx, boolean sel) {
        if (idx < 0 || idx >= cells.length || cells[idx] == null) return;
        PickerKit.applyTileState(cells[idx], sel, false, checkViews[idx]);
    }

    /** 刷新顶部预览条：当前选中照片文件名 / 大小。 */
    private void updatePreviewBar() {
        if (previewBar == null) return;
        if (selected >= 0 && selected < photos.size()) {
            File f = photos.get(selected);
            previewBar.set(f.getName(), PickerKit.sizeText(f.length()));
        } else {
            previewBar.set("未选择照片", "");
        }
    }

    private void select(int idx, boolean first) {
        if (idx < 0 || idx >= photos.size()) return;
        int old = selected;
        selected = idx;
        applyCellState(old, false);
        applyCellState(selected, true);
        final File f = photos.get(idx);
        updatePreviewBar();
        if (infoTxt != null && !first) {
            infoTxt.setText("已选第 " + (idx + 1) + " / " + photos.size() + " 张：" + f.getName());
        }
        new Thread(new Runnable() {
            @Override public void run() {
                final Bitmap b = BeautyPage.decodeUpright(f, PREVIEW_SIDE);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        if (b != null && bigPreview != null) {
                            bigPreview.setImageBitmap(b);
                            if (bigBmp != null && bigBmp != b && !bigBmp.isRecycled()) {
                                try { bigBmp.recycle(); } catch (Throwable ignored) { }
                            }
                            bigBmp = b;
                        }
                    }
                });
            }
        }, "PickerPreview").start();
    }

    private void useSelected() {
        if (selected < 0 || selected >= photos.size()) {
            UiDialog.snack(a, "先点一张照片");
            return;
        }
        final File f = photos.get(selected);
        close();
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (cb != null) cb.onPick(f);
                } catch (Throwable ignored) { }
            }
        }, 160);
    }

    private void pickSystem() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            a.startActivityForResult(Intent.createChooser(i, "选择照片"), 7101);
        } catch (Throwable t) {
            UiDialog.snack(a, "打不开系统相册：" + t);
        }
    }

    /** MainActivity 转发系统相册结果。 */
    public static void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != 7101 || extAct == null || extCb == null) return;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
        try {
            Uri u = data.getData();
            File out = new File(extAct.getCacheDir(), "picked_" + System.currentTimeMillis() + ".jpg");
            InputStream in = extAct.getContentResolver().openInputStream(u);
            if (in == null) throw new Exception("openInputStream null");
            FileOutputStream fos = new FileOutputStream(out);
            byte[] b = new byte[64 * 1024];
            int n;
            while ((n = in.read(b)) > 0) fos.write(b, 0, n);
            fos.close();
            in.close();
            OnPick cb = extCb;
            if (extPicker != null) extPicker.close();
            cb.onPick(out);
        } catch (Throwable t) {
            UiDialog.snack(extAct, "读取照片失败：" + t);
        } finally {
            extCb = null;
            extAct = null;
            extPicker = null;
        }
    }

    /** 选图页是否开着。 */
    public static boolean isOpen() {
        try {
            return I != null && I.root != null && I.root.getParent() != null && !I.closed;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 关掉选图页（给硬件返回键用）。 */
    public static void closePage() {
        PhotoPicker p = I;
        I = null;
        if (p == null) return;
        try { p.close(); } catch (Throwable ignored) { }
    }

    private void close() {
        closed = true;
        if (I == this) I = null;
        try {
            final FrameLayout r = root;
            if (r == null) return;
            M3.clearRotatable(r);
            r.animate().alpha(0f).setDuration(140).start();
            r.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        ViewGroup p = (ViewGroup) r.getParent();
                        if (p != null) p.removeView(r);
                    } catch (Throwable ignored) { }
                    if (bigBmp != null && !bigBmp.isRecycled()) {
                        try { bigBmp.recycle(); } catch (Throwable ignored) { }
                    }
                }
            }, 170);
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

    /**
     * 选片页统一视觉（本机相册 / 专业调色 / 相机图库共用同一套 token 与组件）。
     *
     * <p>尺寸 / 圆角 / 字号 / 配色全部引用 {@link Ui} 与 {@link M3} 的刻度，不另起一套：
     * 顶部预览条（当前照片文件名 + 大小）、正方形圆角缩略图卡片（底部文件名 + 时间）、
     * 选中态高亮描边 + 左上角勾选标记、自适应网格列数。</p>
     */
    public static final class PickerKit {
        private PickerKit() { }

        // ---- 共用 token（全部来自 Ui / M3） ----
        /** 手机左右边距 16dp。 */
        public static final int PAD_H_NARROW = Ui.S4;
        /** 平板 / 折叠屏宽屏左右边距 24dp。 */
        public static final int PAD_H_WIDE = Ui.S6;
        /** 网格间距 8dp。 */
        public static final int GRID_GAP = Ui.S2;
        /** 缩略图卡片圆角 12dp。 */
        public static final int TILE_RADIUS = Ui.R_M;
        /** 预览条 / 操作条圆角 12dp。 */
        public static final int BAR_RADIUS = Ui.R_M;
        /** 勾选标记直径 22dp。 */
        public static final int CHECK_SIZE = 22;
        /** 顶部预览条高度 48dp。 */
        public static final int PREVIEW_BAR_H = 48;
        /** 页面标题字号（与 Ui.appBar 一致）。 */
        public static final float SP_TITLE = 20f;
        /** 预览条主文案 / 页面说明字号。 */
        public static final float SP_BODY = 13f;
        /** 预览条大小 / 辅助文字字号。 */
        public static final float SP_META = 12f;
        /** 缩略图文件名字号。 */
        public static final float SP_CAPTION = 11f;
        /** 缩略图时间字号。 */
        public static final float SP_TIME = 10f;

        /** 页面左右留白（px）：窄屏 16dp、宽屏 24dp，与 Ui.scaffold 同口径。 */
        public static int padH(Context c) {
            return Ui.dp(c, Ui.wide(c) ? PAD_H_WIDE : PAD_H_NARROW);
        }

        /** 按可用宽度（dp）给网格列数：手机 3 列，折叠屏 5 列，平板 / 宽屏 6 列。 */
        public static int colsForWidthDp(int widthDp) {
            if (widthDp >= 720) return 6;
            if (widthDp >= 520) return 5;
            return 3;
        }

        /** 按容器可用像素宽度算列数（密度取自 Configuration.densityDpi，旋转时不滞后）。 */
        public static int colsForAvailPx(Context c, int availPx) {
            try {
                float d = c.getResources().getConfiguration().densityDpi / 160f;
                if (d <= 0f) d = c.getResources().getDisplayMetrics().density;
                if (d <= 0f) d = 2f;
                return colsForWidthDp((int) (availPx / d + 0.5f));
            } catch (Throwable t) {
                return 3;
            }
        }

        /** 文件大小文案：统一 KB / MB / GB；未知大小返回「—」。 */
        public static String sizeText(long bytes) {
            if (bytes <= 0) return "—";
            if (bytes >= 1073741824L) return String.format(Locale.US, "%.1f GB", bytes / 1073741824.0);
            if (bytes >= 1048576L) return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
            return Math.max(1L, bytes / 1024L) + " KB";
        }

        /** 缩略图时间文案：MM-dd HH:mm。 */
        public static String timeText(long lastModified) {
            return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(lastModified));
        }

        /** 圆角卡片底：未选中细描边，选中高亮描边（M3.PRIMARY）。 */
        public static GradientDrawable tileBg(Context c, boolean selected) {
            GradientDrawable g = new GradientDrawable();
            g.setColor(selected ? M3.PRIMARY_CONTAINER : M3.SURFACE_CONTAINER_HIGH);
            g.setCornerRadius(Ui.dp(c, TILE_RADIUS));
            if (selected) g.setStroke(Math.max(2, Ui.dp(c, 1.5f)), M3.PRIMARY);
            else g.setStroke(Math.max(1, Ui.dp(c, 1)), M3.OUTLINE_VARIANT);
            return g;
        }

        /** 勾选标记：左上角圆形徽标（选中近白实心 + ✓，未选中半透明底 + 细描边）。 */
        public static TextView newCheck(Context c) {
            TextView v = Ui.text(c, "", 10, M3.ON_SURFACE, true);
            v.setGravity(Gravity.CENTER);
            v.setClickable(false);
            v.setFocusable(false);
            paintCheck(v, false);
            v.setVisibility(View.GONE);
            return v;
        }

        /** 重画勾选标记（只改标记本身，不碰卡片底）。 */
        public static void paintCheck(TextView v, boolean on) {
            if (v == null) return;
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            if (on) {
                g.setColor(M3.PRIMARY);
                g.setStroke(Math.max(1, Ui.dp(v.getContext(), 1)), M3.PRIMARY);
                v.setText("✓");
                v.setTextColor(M3.ON_PRIMARY);
            } else {
                g.setColor(Ui.alpha(M3.SURFACE_CONTAINER_HIGHEST, 0.82f));
                g.setStroke(Math.max(1, Ui.dp(v.getContext(), 1)), M3.OUTLINE);
                v.setText("");
                v.setTextColor(M3.ON_SURFACE);
            }
            v.setBackground(g);
        }

        /**
         * 套用缩略图选中态：圆角高亮描边 + 勾选标记显隐。
         *
         * @param showCheck 多选模式下所有卡片都显示空心圈；单选模式只显示选中项
         */
        public static void applyTileState(View tile, boolean selected, boolean showCheck, TextView check) {
            if (tile != null) {
                tile.setBackground(tileBg(tile.getContext(), selected));
                tile.setClipToOutline(true);
            }
            if (check != null) {
                check.setVisibility((showCheck || selected) ? View.VISIBLE : View.GONE);
                paintCheck(check, selected);
            }
        }

        /** 把统一勾选标记加到卡片左上角，返回该标记。 */
        public static TextView addCheck(FrameLayout tile) {
            Context c = tile.getContext();
            TextView check = newCheck(c);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    Ui.dp(c, CHECK_SIZE), Ui.dp(c, CHECK_SIZE), Gravity.TOP | Gravity.START);
            int m = Ui.dp(c, Ui.S2);
            lp.topMargin = m;
            lp.leftMargin = m;
            tile.addView(check, lp);
            return check;
        }

        /** 缩略图底部遮罩文字条：文件名 + 时间（两行，统一字号 / 配色 / 渐变底）。 */
        public static LinearLayout captionBar(Context c, String name, String time) {
            LinearLayout box = Ui.vbox(c);
            GradientDrawable shade = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0x00000000, Ui.alpha(M3.BG, 0.82f)});
            box.setBackground(shade);
            int h = Ui.dp(c, Ui.S2);
            int v = Ui.dp(c, Ui.S1);
            box.setPadding(h, v, h, v);
            TextView n = Ui.text(c, name == null ? "" : name, SP_CAPTION, M3.ON_SURFACE, true);
            n.setSingleLine(true);
            n.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            box.addView(n, new LinearLayout.LayoutParams(-1, -2));
            TextView t = Ui.text(c, time == null ? "" : time, SP_TIME, M3.ON_SURFACE_VARIANT, false);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(t, new LinearLayout.LayoutParams(-1, -2));
            return box;
        }

        /** 顶部预览条：当前选中照片文件名 + 大小。 */
        public static final class PreviewBar {
            public final LinearLayout view;
            public final TextView name;
            public final TextView meta;
            PreviewBar(LinearLayout v, TextView n, TextView m) {
                view = v;
                name = n;
                meta = m;
            }
            public void set(String n, String m) {
                name.setText(n == null ? "" : n);
                meta.setText(m == null ? "" : m);
            }
            public String name() { return name.getText().toString(); }
            public String meta() { return meta.getText().toString(); }
        }

        /** 构建统一顶部预览条（高度 48dp、圆角 12dp、深灰底 + 细描边）。 */
        public static PreviewBar previewBar(Context c) {
            LinearLayout bar = Ui.hbox(c);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(M3.SURFACE_CONTAINER);
            bg.setCornerRadius(Ui.dp(c, BAR_RADIUS));
            bg.setStroke(Math.max(1, Ui.dp(c, 1)), M3.OUTLINE_VARIANT);
            bar.setBackground(bg);
            bar.setMinimumHeight(Ui.dp(c, PREVIEW_BAR_H));
            int h = Ui.dp(c, Ui.S3);
            int v = Ui.dp(c, Ui.S2);
            bar.setPadding(h, v, h, v);
            TextView n = Ui.text(c, "未选择照片", SP_BODY, M3.ON_SURFACE, true);
            n.setSingleLine(true);
            n.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            bar.addView(n, new LinearLayout.LayoutParams(0, -2, 1f));
            TextView m = Ui.text(c, "", SP_META, M3.ON_SURFACE_VARIANT, false);
            m.setSingleLine(true);
            m.setGravity(Gravity.END);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-2, -2);
            mlp.leftMargin = Ui.dp(c, Ui.S2);
            bar.addView(m, mlp);
            return new PreviewBar(bar, n, m);
        }
    }
}
