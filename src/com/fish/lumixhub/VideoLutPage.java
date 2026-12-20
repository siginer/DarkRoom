package com.fish.lumixhub;

import android.app.Activity;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 视频「套 LUT」页：从本机视频取一帧当预览，每张卡片就是这帧套上该 LUT 的样子，
 * 选中后拖强度看实际浓淡，再一键导出成新文件（原视频永远不动）。
 *
 * <p>与照片侧的 {@link LutPicker} 是同一套外观与交互，区别只在导出：
 * 视频走 {@link VideoLutExport}（硬解 → GL 套 LUT → 硬编），照片是解码成位图后逐像素套。</p>
 *
 * <p>LUT 直接套在原片色彩空间上，<b>不做色彩空间转换</b>：V-Log 素材要选对应的还原 LUT，
 * 普通素材选风格 LUT。</p>
 */
public final class VideoLutPage {

    private static VideoLutPage I;

    private final Activity a;
    private final File video;
    private final Runnable onApplied;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** 页面是否已关闭（关掉后不再参与旋转重排，也不再回 UI）。 */
    private volatile boolean closed = false;

    private final List<Entry> entries = new ArrayList<Entry>();
    private Entry selected;

    /** 预览底图：大图给顶部预览，小图给 LUT 卡片。 */
    private Bitmap frameBig;
    private Bitmap frameSmall;
    private int bw, bh, sw, sh;

    /** 套 LUT 的强度 0~100。 */
    private int strength = 100;
    /** 预览请求序号：拖滑杆时后到的旧结果直接丢弃。 */
    private int previewGen;

    private LinearLayout grid;
    private FrameLayout pvBox;
    private ImageView mainIv;
    /** 预览渲染：同一时间只跑一个线程，拖滑杆时多的请求合并成一次。 */
    private boolean previewBusy;
    private boolean previewPending;
    private Ui.Slider slider;
    private TextView statusTv;
    private Ui.Dot statusDot;
    private TextView exportBtn;
    private TextView cancelBtn;

    private LinearLayout exportBox;
    private TextView exportLabel;
    private TextView exportPct;
    private Ui.Dot exportDot;
    private ProgressBar exportBar;
    private ProgressBar exportSpinner;
    private volatile boolean exporting;
    private volatile String exportStage = "";
    private volatile long exportStartMs;
    private VideoLutExport job;

    private static final class Entry {
        String name;
        File file;
        EditorPage.LutData lut;
        Bitmap preview;
        ImageView iv;
        View card;
        FrameLayout previewBox;
    }

    /** 每秒给阶段名补一个「已 Ns」，导出跑几分钟时才知道是活的。 */
    private final Runnable exportTicker = new Runnable() {
        @Override public void run() {
            if (!exporting) return;
            long s = (SystemClock.uptimeMillis() - exportStartMs) / 1000;
            if (exportLabel != null) exportLabel.setText(exportStage + " · 已 " + s + "s");
            ui.postDelayed(this, 1000);
        }
    };

    private VideoLutPage(Activity act, File f, Runnable cb) {
        this.a = act;
        this.video = f;
        this.onApplied = cb;
        this.root = new FrameLayout(act);
        this.root.setBackgroundColor(M3.BG);
        // 页面根必须自己接住触摸，否则空白处的点击会穿透到下层页面
        this.root.setClickable(true);
        this.root.setFocusable(true);
    }

    public static void open(Activity act, File video, Runnable onApplied) {
        if (act == null || video == null || !video.exists()) {
            if (act != null) UiDialog.snack(act, "视频不存在");
            return;
        }
        if (I != null) closePage();
        VideoLutPage p = new VideoLutPage(act, video, onApplied);
        I = p;
        try {
            p.build();
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            M3.setRotatable(p.root, new M3.Rotatable() {
                @Override public void onRotated() { p.scheduleRender(); }
            });
            M3.enter(p.root);
            p.loadAll();
        } catch (Throwable t) {
            I = null;
            UiDialog.snack(act, "打开视频调色失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    public static void closePage() {
        if (I == null) return;
        I.closed = true;
        try { if (I.job != null) I.job.cancel(); } catch (Throwable ignored) { }
        M3.clearRotatable(I.root);
        M3.exitAndRemove(I.root);
        I = null;
    }

    // ==================== 旋转重排 ====================

    /** 屏幕转了：就地按新宽度重排网格（旋转不会重建 Activity）。 */
    private void scheduleRender() {
        try {
            if (closed || root == null || root.getParent() == null) return;
            if (grid == null || entries.isEmpty()) return;
            if (pvBox != null) pvBox.getLayoutParams().height = previewHeight();
            if (root.isInLayout() || grid.isInLayout()) {
                grid.post(new Runnable() {
                    @Override public void run() { scheduleRender(); }
                });
                return;
            }
            renderGrid();
        } catch (Throwable t) {
            Diag.log("vlut", "旋转重排失败：" + t);
        }
    }

    // ==================== UI ====================

    private void build() {
        LinearLayout col = Ui.vbox(a);

        Ui.AppBar bar = Ui.appBar(a, "视频套 LUT", new Runnable() {
            @Override public void run() { closePage(); }
        });
        col.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout head = Ui.vbox(a);
        head.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2));
        LinearLayout hrow = Ui.hbox(a);
        statusDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        hrow.addView(statusDot, new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8)));
        statusTv = Ui.body(a, "正在准备预览…");
        hrow.addView(statusTv, new LinearLayout.LayoutParams(0, -2, 1f));
        head.addView(hrow, new LinearLayout.LayoutParams(-1, -2));
        head.addView(Ui.caption(a, "LUT 直接套在原片色彩空间上，不做色彩空间转换：V-Log 素材请选对应的还原 LUT。"
                        + "原视频不动，导出成新文件。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        col.addView(head, new LinearLayout.LayoutParams(-1, -2));

        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(true);
        sc.setVerticalScrollBarEnabled(false);
        LinearLayout body = Ui.vbox(a);
        body.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S6));

        // ---- 顶部预览：这帧套上当前 LUT、按当前强度混合后的样子 ----
        LinearLayout pvCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        pvBox = new FrameLayout(a);
        pvBox.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        mainIv = new ImageView(a);
        mainIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        pvBox.addView(mainIv, new FrameLayout.LayoutParams(-1, -1));
        pvCard.addView(pvBox, new LinearLayout.LayoutParams(-1, previewHeight()));
        body.addView(pvCard, new LinearLayout.LayoutParams(-1, -2));

        // ---- 强度 ----
        LinearLayout stCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        slider = new Ui.Slider(a, "强度", "%", 0, 100, 5, 100, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                strength = value;
                requestMainPreview();
            }
        });
        stCard.addView(slider.view, new LinearLayout.LayoutParams(-1, -2));
        stCard.addView(Ui.caption(a, "预览与导出都按这个强度混合（100% = 完全套 LUT）。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        body.addView(stCard, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // ---- LUT 卡片网格 ----
        grid = Ui.vbox(a);
        grid.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                  int ol, int ot, int or, int ob) {
                if (r - l == or - ol) return;   // 宽度没变就不重画
                scheduleRender();
            }
        });
        body.addView(grid, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        // 横屏不再把正文拉满整屏：超宽屏按 contentMaxWidth 限宽居中
        Ui.addScrollBody(a, sc, body);
        col.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));

        // ---- 导出进度卡 ----
        exportBox = Ui.vbox(a);
        exportBox.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER, Ui.R_M));
        exportBox.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3));
        exportBox.setVisibility(View.GONE);

        LinearLayout exportRow = Ui.hbox(a);
        exportDot = Ui.dot(a, Ui.TONE_WARN, 8);
        exportRow.addView(exportDot, new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8)));
        exportLabel = Ui.text(a, "正在导出…", 13, M3.ON_SURFACE, false);
        exportLabel.setSingleLine(true);
        exportLabel.setEllipsize(TextUtils.TruncateAt.END);
        exportRow.addView(exportLabel, Ui.lpWeight(a, 0, -2, 1f, Ui.S2, 0, 0, 0));
        exportPct = Ui.num(a, "0%", 13, M3.PRIMARY);
        exportRow.addView(exportPct, new LinearLayout.LayoutParams(-2, -2));
        exportBox.addView(exportRow, new LinearLayout.LayoutParams(-1, -2));

        exportBar = Ui.progress(a, false);
        exportBar.setMax(100);
        exportBar.setProgress(0);
        exportBox.addView(exportBar, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, Ui.S3, 0, 0));

        exportSpinner = Ui.progress(a, true);
        exportSpinner.setVisibility(View.GONE);
        exportBox.addView(exportSpinner, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, Ui.S1, 0, 0));

        col.addView(exportBox, Ui.lpMargin(a, -1, -2, Ui.S4, Ui.S2, Ui.S4, 0));

        // ---- 底部：导出 / 取消 ----
        LinearLayout bottom = Ui.hbox(a);
        bottom.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S4));
        exportBtn = Ui.button(a, "导出视频", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { startExport(); }
        });
        exportBtn.setEnabled(false);
        exportBtn.setAlpha(0.45f);
        bottom.addView(exportBtn, new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f));
        cancelBtn = Ui.button(a, "取消导出", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { cancelExport(); }
        });
        cancelBtn.setVisibility(View.GONE);
        bottom.addView(cancelBtn, Ui.lpWeight(a, 0, Ui.dp(a, Ui.TOUCH), 0.45f, Ui.S2, 0, 0, 0));
        col.addView(bottom, new LinearLayout.LayoutParams(-1, -2));

        root.addView(col, new FrameLayout.LayoutParams(-1, -1));
    }

    // ==================== 数据 ====================

    private void loadAll() {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // ① 取一帧当预览底图（默认 1 秒处，和相册封面一致）
                    Bitmap raw = null;
                    MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                    try {
                        mmr.setDataSource(video.getAbsolutePath());
                        long durMs = 0L;
                        try {
                            String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                            if (d != null) durMs = Long.parseLong(d.trim());
                        } catch (Throwable ignored) { }
                        long atUs = (durMs > 2000L ? 1000L : Math.max(0L, durMs / 2L)) * 1000L;
                        try {
                            raw = mmr.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                        } catch (Throwable ignored) { }
                        if (raw == null) {
                            try { raw = mmr.getFrameAtTime(-1L); } catch (Throwable ignored) { }
                        }
                    } catch (Throwable t) {
                        Diag.log("vlut", "取预览帧失败：" + t);
                    } finally {
                        try { mmr.release(); } catch (Throwable ignored) { }
                    }
                    if (raw == null) {
                        postStatus(Ui.TONE_ERR, "这个视频取不出画面（设备可能解不了这个编码）");
                        return;
                    }
                    frameBig = fit(raw, 1080);
                    frameSmall = fit(raw, 320);
                    if (frameBig != raw && frameSmall != raw) raw.recycle();
                    bw = frameBig.getWidth();
                    bh = frameBig.getHeight();
                    sw = frameSmall.getWidth();
                    sh = frameSmall.getHeight();

                    // ② 列 LUT：第一项永远是「原片」，方便对照
                    final List<Entry> list = new ArrayList<Entry>();
                    Entry none = new Entry();
                    none.name = "原片（不套 LUT）";
                    list.add(none);

                    File[] files = lutDir().listFiles();
                    if (files != null) {
                        Arrays.sort(files, new Comparator<File>() {
                            @Override public int compare(File x, File y) {
                                return x.getName().compareToIgnoreCase(y.getName());
                            }
                        });
                        for (File f : files) {
                            String low = f.getName().toLowerCase(Locale.US);
                            if (!(low.endsWith(".cube") || low.endsWith(".3dl") || low.endsWith(".png"))) continue;
                            Entry e = new Entry();
                            e.name = stripExt(f.getName());
                            e.file = f;
                            list.add(e);
                        }
                    }

                    // ③ 逐个生成卡片预览（串行，别几十个线程抢 CPU）
                    for (Entry e : list) {
                        if (Thread.currentThread().isInterrupted()) return;
                        if (e.file != null) {
                            e.lut = EditorPage.LutData.loadFile(e.file);
                            if (e.lut == null) continue;   // 解析不了的直接不展示
                        }
                        e.preview = renderPreview(frameSmall, sw, sh, e.lut, 100);
                    }
                    entries.clear();
                    entries.addAll(list);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (closed) return;
                            renderGrid();
                        }
                    });
                } catch (final Throwable t) {
                    Diag.log("vlut", "准备预览失败：" + t);
                    postStatus(Ui.TONE_ERR, "准备预览失败：" + t.getMessage());
                }
            }
        }, "vlut-load").start();
    }

    private void postStatus(final int tone, final String msg) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (closed) return;
                setStatus(tone, msg);
            }
        });
    }

    private File lutDir() {
        File d = new File(a.getFilesDir(), "luts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String stripExt(String n) {
        int i = n.lastIndexOf('.');
        return i > 0 ? n.substring(0, i) : n;
    }

    /** 长边缩到 max 以内（本来就不大就原样返回）。 */
    private static Bitmap fit(Bitmap src, int max) {
        int w = src.getWidth(), h = src.getHeight();
        int side = Math.max(w, h);
        if (side <= max) return src;
        float s = (float) max / side;
        return Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * s)),
                Math.max(1, Math.round(h * s)), true);
    }

    /** 在底图上套 LUT（按强度混合），返回新位图；底图本身不改。 */
    private static Bitmap renderPreview(Bitmap base, int w, int h,
                                        EditorPage.LutData lut, int strengthPct) {
        if (base == null || w <= 0 || h <= 0) return null;
        int[] px = new int[w * h];
        base.getPixels(px, 0, w, 0, 0, w, h);
        if (lut != null) {
            if (strengthPct >= 100) {
                lut.applyRows(px, w, 0, h);
            } else {
                int[] orig = new int[px.length];
                System.arraycopy(px, 0, orig, 0, px.length);
                lut.applyRows(px, w, 0, h);
                float f = Math.max(0f, Math.min(1f, strengthPct / 100f));
                for (int i = 0; i < px.length; i++) {
                    int o = orig[i], l = px[i];
                    px[i] = 0xff000000
                            | (mix((o >> 16) & 0xff, (l >> 16) & 0xff, f) << 16)
                            | (mix((o >> 8) & 0xff, (l >> 8) & 0xff, f) << 8)
                            | mix(o & 0xff, l & 0xff, f);
                }
            }
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        return out;
    }

    private static int mix(int a, int b, float f) {
        int v = (int) (a * (1f - f) + b * f + 0.5f);
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    // ==================== 网格 ====================

    private void renderGrid() {
        grid.removeAllViews();
        int n = entries.size();
        if (n <= 0) {
            grid.addView(Ui.empty(a, M3Icon.LAYERS, "本机还没有 LUT",
                    "在「LUT 与机身传输」里导入 .cube，或从官方库下载一个。", null, null));
            setStatus(Ui.TONE_NEUTRAL, "没有可套用的 LUT");
            return;
        }
        int cols = gridColumns();
        int gap = Ui.dp(a, Ui.S2);
        int cell = cellWidth(cols, gap);
        int i = 0;
        while (i < n) {
            LinearLayout row = Ui.hbox(a);
            row.setGravity(Gravity.TOP);
            for (int c = 0; c < cols; c++) {
                int idx = i + c;
                if (idx < n) {
                    row.addView(buildCard(entries.get(idx), cell),
                            new LinearLayout.LayoutParams(cell, -2));
                } else {
                    row.addView(new View(a), new LinearLayout.LayoutParams(cell, -2));
                }
                if (c < cols - 1) row.addView(new View(a), new LinearLayout.LayoutParams(gap, 1));
            }
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
            rlp.bottomMargin = gap;
            grid.addView(row, rlp);
            i += cols;
        }
        setStatus(Ui.TONE_NEUTRAL, "共 " + (entries.size() - 1) + " 个 LUT · 点卡片选中，拖强度看浓淡");

        // 选中项：旋转重排后把之前选的那个接回来，否则默认选第一个真实 LUT
        Entry pick = null;
        if (selected != null) {
            for (Entry x : entries) {
                if (x.name != null && x.name.equals(selected.name)) { pick = x; break; }
            }
        }
        if (pick == null && entries.size() > 1) pick = entries.get(1);
        if (pick != null) select(pick);
    }

    /** 列数按「实际可用宽度 ÷ 目标卡片边长」算，横屏卡片大一点、竖屏小一点。 */
    private int gridColumns() {
        float density = a.getResources().getDisplayMetrics().density;
        if (density <= 0f) density = 2f;
        int availDp = (int) (availableWidth() / density);
        int target = Ui.landscape(a) ? 170 : 140;
        int gap = Ui.S2;
        int cols = (availDp + gap) / (target + gap);
        if (cols < 2) cols = 2;
        if (cols > 8) cols = 8;
        return cols;
    }

    private int availableWidth() {
        if (grid != null && grid.getWidth() > 0) {
            return grid.getWidth() - grid.getPaddingLeft() - grid.getPaddingRight();
        }
        return Math.max(Ui.dp(a, 200), Ui.dp(a, Math.max(0, Ui.screenWidthDp(a) - Ui.S4 * 2)));
    }

    private int cellWidth(int cols, int gap) {
        int avail = availableWidth() - gap * (cols - 1);
        int cell = avail / Math.max(1, cols);
        if (cell < Ui.dp(a, 96)) cell = Ui.dp(a, 96);
        return cell;
    }

    private View buildCard(final Entry e, int cellW) {
        LinearLayout card = Ui.clickCard(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S2,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { select(e); }
                });

        FrameLayout pv = new FrameLayout(a);
        pv.setBackground(previewBg(false));
        e.previewBox = pv;
        e.iv = new ImageView(a);
        e.iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        pv.addView(e.iv, new FrameLayout.LayoutParams(-1, -1));
        if (e.preview != null) e.iv.setImageBitmap(e.preview);
        card.addView(pv, new LinearLayout.LayoutParams(-1, (int) (cellW * 0.62f)));

        TextView name = Ui.text(a, e.name, 12, M3.ON_SURFACE_VARIANT, false);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setLineSpacing(Ui.dp(a, 2), 1f);
        name.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(name, Ui.lpMargin(a, -1, Ui.dp(a, 32), 0, Ui.S2, Ui.S2, 0));

        e.card = card;
        return card;
    }

    private android.graphics.drawable.GradientDrawable previewBg(boolean on) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(M3.SURFACE_CONTAINER_LOWEST);
        g.setCornerRadius(Ui.dp(a, Ui.R_S));
        if (on) g.setStroke(Math.max(2, Ui.dp(a, 2)), M3.PRIMARY);
        return g;
    }

    private void select(Entry e) {
        selected = e;
        for (Entry x : entries) {
            if (x.previewBox == null) continue;
            x.previewBox.setBackground(previewBg(x == e));
        }
        boolean canExport = e.lut != null && !exporting;
        exportBtn.setEnabled(canExport);
        exportBtn.setAlpha(canExport ? 1f : 0.45f);
        setStatus(canExport ? Ui.TONE_OK : Ui.TONE_NEUTRAL,
                e.lut == null ? "当前：原片（选一个 LUT 才能导出）"
                        : "已选中：" + e.name + " · 强度 " + strength + "%");
        requestMainPreview();
    }

    /**
     * 预览区高度：固定高度 + FIT_CENTER。
     *
     * <p>不能用 adjustViewBounds 自适应：ImageView 在高度被 maxHeight 夹住之后，
     * 会按宽高比把高度重新算回去，竖屏视频会把整页顶到只剩预览。</p>
     */
    private int previewHeight() {
        return Ui.dp(a, Ui.landscape(a) ? 220 : 300);
    }

    /**
     * 顶部预览：按当前选中项与强度在后台重渲染。
     *
     * <p>同一时间只跑一个渲染线程：拖滑杆会连续触发，多的请求合并成一次；
     * 结果回来时如果已经有更新的请求（序号对不上）就直接丢弃。</p>
     */
    private void requestMainPreview() {
        final Bitmap base = frameBig;
        if (base == null) return;
        final int gen;
        synchronized (this) {
            if (previewBusy) {
                previewPending = true;
                previewGen++;
                return;
            }
            previewBusy = true;
            gen = ++previewGen;
        }
        final Entry e = selected;
        final int st = strength;
        new Thread(new Runnable() {
            @Override public void run() {
                Bitmap out = null;
                try {
                    out = renderPreview(base, bw, bh, e == null ? null : e.lut, st);
                } catch (Throwable ignored) { }
                final Bitmap res = out;
                ui.post(new Runnable() {
                    @Override public void run() {
                        boolean again;
                        synchronized (VideoLutPage.this) {
                            previewBusy = false;
                            again = previewPending;
                            previewPending = false;
                        }
                        if (!closed && res != null && gen == previewGen && mainIv != null) {
                            mainIv.setImageBitmap(res);
                        } else if (res != null) {
                            res.recycle();
                        }
                        if (again) requestMainPreview();
                    }
                });
            }
        }, "vlut-preview").start();
    }

    private void setStatus(int tone, String msg) {
        if (statusDot != null) statusDot.setTone(tone);
        if (statusTv != null) statusTv.setText(msg == null ? "" : msg);
    }

    // ==================== 导出 ====================

    private void startExport() {
        if (exporting) return;
        final Entry e = selected;
        if (e == null || e.lut == null) {
            toast("先选一个 LUT");
            return;
        }
        final File dst = outFile(e);
        exporting = true;
        job = new VideoLutExport();
        exportStartMs = SystemClock.uptimeMillis();
        ui.postDelayed(exportTicker, 1000);
        exportBtn.setEnabled(false);
        exportBtn.setAlpha(0.45f);
        exportBtn.setText("正在导出…");
        cancelBtn.setEnabled(true);
        cancelBtn.setVisibility(View.VISIBLE);
        setExportProgress("准备中…", -1, true);
        setStatus(Ui.TONE_WARN, "正在导出：" + e.name + " · 强度 " + strength + "%");
        Diag.log("vlut", "导出开始：" + video.getName() + " · LUT=" + e.name
                + " · 强度=" + strength + "% → " + dst.getName());

        new Thread(new Runnable() {
            @Override public void run() {
                final long t0 = SystemClock.uptimeMillis();
                try {
                    job.run(video, e.lut, strength / 100f, dst, new VideoLutExport.Stage() {
                        @Override public void onStage(String stage, int pct) {
                            setExportProgress(stage, pct, pct < 0);
                        }
                    });
                    try {
                        MediaScannerConnection.scanFile(a,
                                new String[]{dst.getAbsolutePath()}, null, null);
                    } catch (Throwable ignored) { }
                    final long cost = SystemClock.uptimeMillis() - t0;
                    Diag.log("vlut", "导出成功：" + dst.getName() + " 耗时 " + cost + "ms 体积="
                            + dst.length() + "B");
                    ui.post(new Runnable() {
                        @Override public void run() {
                            exporting = false;
                            if (closed) return;
                            setExportProgress("已保存", 100, false);
                            setStatus(Ui.TONE_OK, "已保存：" + dst.getName());
                            toast("已保存 " + dst.getName());
                            try { GalleryPage.refreshIfOpen(); } catch (Throwable ignored) { }
                            try { MainActivity.refreshHome(); } catch (Throwable ignored) { }
                            if (onApplied != null) onApplied.run();
                            closePage();
                        }
                    });
                } catch (final Throwable t) {
                    Diag.log("vlut", "导出失败（" + (SystemClock.uptimeMillis() - t0) + "ms）：" + t);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            exporting = false;
                            if (closed) return;
                            exportBox.setVisibility(View.GONE);
                            exportBtn.setText("导出视频");
                            cancelBtn.setVisibility(View.GONE);
                            boolean can = selected != null && selected.lut != null;
                            exportBtn.setEnabled(can);
                            exportBtn.setAlpha(can ? 1f : 0.45f);
                            setStatus(Ui.TONE_ERR, "导出失败：" + t.getMessage());
                            toast("导出失败：" + t.getMessage());
                        }
                    });
                }
            }
        }, "vlut-export").start();
    }

    private void cancelExport() {
        if (!exporting || job == null) return;
        job.cancel();
        setStatus(Ui.TONE_WARN, "正在取消…");
        cancelBtn.setEnabled(false);
    }

    /** 输出到 Pictures/LumixHub，名字 = 原名_LUT名.mp4；重名补一个时间戳。 */
    private File outFile(Entry e) {
        File dir = new File(Environment.getExternalStorageDirectory(), "Pictures/LumixHub");
        if (!dir.exists()) dir.mkdirs();
        String base = stripExt(video.getName());
        String tag = e.name.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
        if (tag.length() > 18) tag = tag.substring(0, 18);
        String name = base + "_" + tag + ".mp4";
        File dst = new File(dir, name);
        if (dst.exists()) {
            name = base + "_" + tag + "_"
                    + new SimpleDateFormat("HHmmss", Locale.US).format(new Date()) + ".mp4";
            dst = new File(dir, name);
        }
        return dst;
    }

    /**
     * 更新导出进度。
     *
     * @param stage   阶段名
     * @param pct     0~100；&lt;0 表示算不出百分比，改用转圈条
     * @param spinner true 用不确定态
     */
    private void setExportProgress(final String stage, final int pct, final boolean spinner) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (exportBox == null || closed) return;
                exportStage = stage == null ? "" : stage;
                exportBox.setVisibility(View.VISIBLE);
                exportLabel.setText(exportStage);
                if (spinner || pct < 0) {
                    exportPct.setText("");
                    exportBar.setVisibility(View.GONE);
                    exportSpinner.setVisibility(View.VISIBLE);
                    if (exportDot != null) exportDot.setTone(Ui.TONE_WARN);
                } else {
                    exportPct.setText(pct + "%");
                    exportSpinner.setVisibility(View.GONE);
                    exportBar.setVisibility(View.VISIBLE);
                    exportBar.setProgress(Math.max(0, Math.min(100, pct)));
                    if (exportDot != null) {
                        exportDot.setTone(pct >= 100 ? Ui.TONE_OK : Ui.TONE_WARN);
                    }
                }
            }
        });
    }

    private void toast(String s) {
        try {
            UiDialog.snack(a, s);
        } catch (Throwable ignored) { }
    }
}
