package com.fish;

import android.app.Activity;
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
    private TextView bigNameTxt, infoTxt;
    private final View[] cells = new View[MAX_PHOTOS];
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
            if (Ui.sideMode(a)) return dw >= 1000 ? 5 : 4;
            if (Ui.wide(a)) return 4;
            return COLS;
        } catch (Throwable t) {
            return COLS;
        }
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

        // 顶部大预览（当前选中项，长边 600）
        previewBox = new FrameLayout(a);
        previewBox.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        bigPreview = new ImageView(a);
        bigPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        previewBox.addView(bigPreview, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        bigNameTxt = Ui.text(a, "", 13, M3.ON_SURFACE, false);
        bigNameTxt.setSingleLine(true);
        bigNameTxt.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        bigNameTxt.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1));
        bigNameTxt.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_M));
        bigNameTxt.setVisibility(View.GONE);
        FrameLayout.LayoutParams nlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        nlp.leftMargin = Ui.dp(a, Ui.S3);
        nlp.rightMargin = Ui.dp(a, Ui.S3);
        nlp.bottomMargin = Ui.dp(a, Ui.S3);
        previewBox.addView(bigNameTxt, nlp);

        // 扫描 / 选中状态
        infoTxt = Ui.text(a, "正在扫描照片…", 13, M3.ON_SURFACE_VARIANT, false);
        infoTxt.setSingleLine(true);
        infoTxt.setEllipsize(TextUtils.TruncateAt.END);
        infoTxt.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2));

        // 缩略图网格（ScrollView + GridLayout 手排）
        ScrollView sc = new ScrollView(a);
        sc.setVerticalScrollBarEnabled(false);
        sc.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scView = sc;
        body = Ui.vbox(a);
        sc.addView(body, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        grid = new GridLayout(a);
        grid.setColumnCount(COLS);
        grid.setRowCount(1);
        cols = gridCols();

        if (Ui.sideMode(a)) {
            // 横屏且够宽：左大预览 / 右缩略图网格
            // ★ 不能拿 Ui.wide() 当朝向：主力平板竖屏就有 800dp，wide 在竖屏同样为真
            LinearLayout row = new LinearLayout(a);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.TOP);
            LinearLayout left = Ui.vbox(a);
            left.addView(previewBox, new LinearLayout.LayoutParams(-1, 0, 1f));
            LinearLayout right = Ui.vbox(a);
            right.addView(infoTxt, new LinearLayout.LayoutParams(-1, -2));
            right.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));
            row.addView(left, new LinearLayout.LayoutParams(0, -1, 0.46f));
            row.addView(right, new LinearLayout.LayoutParams(0, -1, 0.54f));
            col.addView(row, new LinearLayout.LayoutParams(-1, 0, 1f));
        } else {
            // 窄屏：上大预览 / 下缩略图网格
            int ph = (int) (Ui.screenHeightPx(a) * 0.30f);
            ph = Math.max(Ui.dp(a, 180), Math.min(Ui.dp(a, 320), ph));
            col.addView(previewBox, new LinearLayout.LayoutParams(-1, ph));
            col.addView(infoTxt, new LinearLayout.LayoutParams(-1, -2));
            col.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));
        }

        // 底部操作条
        LinearLayout bottom = Ui.hbox(a);
        bottom.setBackgroundColor(M3.SURFACE);
        bottom.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3));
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
                final String bigName = bigNameTxt != null ? bigNameTxt.getText().toString() : "";
                final boolean bigNameVis = bigNameTxt != null
                        && bigNameTxt.getVisibility() == View.VISIBLE;
                final String info = infoTxt != null ? infoTxt.getText().toString() : "";

                root.removeAllViews();
                buildContent();

                // 照片已经扫完就按新列数重排网格，否则继续显示扫描态
                if (listLoaded) buildGrid();

                // 选中态 + 文案 + 大预览位图都接回来
                if (bigNameTxt != null) {
                    bigNameTxt.setText(bigName);
                    bigNameTxt.setVisibility(bigNameVis ? View.VISIBLE : View.GONE);
                }
                if (infoTxt != null) infoTxt.setText(info);
                if (selected >= 0 && selected < cells.length && cells[selected] != null) {
                    cells[selected].setBackground(borderDrawable(true));
                }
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
                body.setPadding(Ui.dp(a, Ui.S4), 0, Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3) + b);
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
        int screenW = Ui.screenWidthPx(a);
        int availW = Ui.sideMode(a) ? (int) (screenW * 0.54f) : screenW;
        int cellW = Math.max(Ui.dp(a, 90), (availW - Ui.dp(a, Ui.S4) * 2) / cols);
        int imgH = (int) (cellW * 0.74f);
        int rowCount = (photos.size() + cols - 1) / cols;
        grid.setRowCount(Math.max(1, rowCount));
        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm", Locale.US);
        for (int i = 0; i < photos.size(); i++) {
            final int idx = i;
            final File f = photos.get(i);
            LinearLayout cell = Ui.vbox(a);
            cell.setClickable(true);
            cell.setFocusable(true);
            cell.setPadding(Ui.dp(a, 2), Ui.dp(a, 2), Ui.dp(a, 2), Ui.dp(a, 2));
            cell.setBackground(borderDrawable(false));

            ImageView iv = new ImageView(a);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackgroundColor(M3.SURFACE_CONTAINER);
            // 已经解过码的缩略图直接贴回（旋转重排后不用重新解码）
            if (cellBmps[i] != null && !cellBmps[i].isRecycled()) {
                try { iv.setImageBitmap(cellBmps[i]); } catch (Throwable ignored) { }
            }
            cell.addView(iv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, imgH));

            TextView cap = Ui.text(a, f.getName() + " · " + fmt.format(new Date(f.lastModified())),
                    11, M3.TEXT_3, false);
            cap.setSingleLine(true);
            cap.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            cap.setPadding(Ui.dp(a, 2), Ui.dp(a, 2), Ui.dp(a, 2), 0);
            cell.addView(cap, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            cell.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { select(idx, false); }
            });
            cells[i] = cell;

            GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                    GridLayout.spec(i / cols), GridLayout.spec(i % cols, 1f));
            lp.width = 0;
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            grid.addView(cell, lp);
        }
        if (body != null) {
            body.addView(grid, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private GradientDrawable borderDrawable(boolean sel) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(sel ? M3.PRIMARY_CONTAINER : M3.SURFACE_CONTAINER);
        g.setCornerRadius(Ui.dp(a, Ui.R_M));
        if (sel) g.setStroke(Math.max(2, Ui.dp(a, 1.5f)), M3.PRIMARY);
        else g.setStroke(Math.max(1, Ui.dp(a, 1)), M3.OUTLINE_VARIANT);
        return g;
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
                            if (cell instanceof LinearLayout && ((LinearLayout) cell).getChildCount() > 0) {
                                View v = ((LinearLayout) cell).getChildAt(0);
                                if (v instanceof ImageView) ((ImageView) v).setImageBitmap(bmp);
                            }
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

    private void select(int idx, boolean first) {
        if (idx < 0 || idx >= photos.size()) return;
        int old = selected;
        selected = idx;
        if (old >= 0 && old < cells.length && cells[old] != null) {
            cells[old].setBackground(borderDrawable(false));
        }
        if (selected < cells.length && cells[selected] != null) {
            cells[selected].setBackground(borderDrawable(true));
        }
        final File f = photos.get(idx);
        bigNameTxt.setText(f.getName() + " · " + (f.length() / 1024) + "KB");
        bigNameTxt.setVisibility(View.VISIBLE);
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
}
