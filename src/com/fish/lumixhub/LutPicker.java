package com.fish.lumixhub;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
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

import com.fish.BeautyPage;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 图库「套用 LUT」选择器。
 *
 * <p>核心体验：<b>每张卡片上就是这张照片套上该 LUT 之后的样子</b>，不是抽象的色块 ——
 * 这样选风格时不用来回试。选中后按全分辨率渲染并导出新文件，原图永远不动。</p>
 *
 * <p>预览用 300px 小图，全分辨率导出（4096px）只在点「应用并保存」时做一次。</p>
 *
 * <p>0.5.45 视觉层：卡片预览画布用纯黑（M3.SURFACE_CONTAINER_LOWEST）把照片本身顶出来；
 * 网格列数按「实际可用宽度 ÷ 目标卡片边长」自适应（方向看 Ui.landscape()，不按宽屏阈值）；
 * 状态统一成「状态点 + 一句话 + Ui.progress」；
 * 提示换 UiDialog.snack；空态用 Ui.empty。</p>
 */
public final class LutPicker {

    private static LutPicker I;

    private final Activity a;
    private final File photo;
    private final Runnable onApplied;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** 页面是否已关闭（关掉后不再参与旋转重排）。 */
    private volatile boolean closed = false;

    /** 套 LUT 的强度（0~100），由 LUT 中心传进来；100 = 原来的满强度。 */
    private int intensity = 100;

    /** 状态条文案 / 色调：重画网格后要把导出中的状态接回去。 */
    private int statusTone = Ui.TONE_NEUTRAL;
    private String statusText = "";

    /** 套 LUT 前的预览小图。 */
    private Bitmap thumb;
    private int tw, th;

    private final List<Entry> entries = new ArrayList<Entry>();
    private Entry selected;
    private String preferLut;
    private LinearLayout grid;
    private TextView statusTv;
    private Ui.Dot statusDot;
    private TextView applyBtn;

    // ---- 导出进度（原来只有一行静态文字，跑一分多钟看不出是死是活）----
    private LinearLayout exportBox;
    private TextView exportLabel;
    private TextView exportPct;
    private Ui.Dot exportDot;
    private ProgressBar exportBar;
    private ProgressBar exportSpinner;
    private volatile boolean exporting;
    private volatile String exportStage = "";
    private volatile long exportStartMs;

    /** 每秒给阶段名后面补一个"已 Ns"，编码这种一跑十几秒的步骤才不会看着像卡死。 */
    private final Runnable exportTicker = new Runnable() {
        @Override public void run() {
            if (!exporting) return;
            long s = (android.os.SystemClock.uptimeMillis() - exportStartMs) / 1000;
            if (exportLabel != null) exportLabel.setText(exportStage + " · 已 " + s + "s");
            ui.postDelayed(this, 1000);
        }
    };

    private static final class Entry {
        String name;
        File file;
        EditorPage.LutData lut;
        Bitmap preview;
        ImageView iv;
        View card;
        FrameLayout previewBox;
    }

    private LutPicker(Activity act, File f, Runnable cb) {
        this.a = act;
        this.photo = f;
        this.onApplied = cb;
        this.root = new FrameLayout(act);
        this.root.setBackgroundColor(M3.BG);
        // 页面根必须自己接住触摸，否则空白处的点击会穿透到下层页面
        this.root.setClickable(true);
        this.root.setFocusable(true);
    }

    public static void open(Activity act, File photo, Runnable onApplied) {
        open(act, photo, null, onApplied);
    }

    /**
     * @param preferLutName 打开后默认选中的 LUT 名（不带扩展名）。从 LUT 中心点「套到照片」时传，
     *                      图库里直接点「套 LUT」时传 null（会自动选第一个）。
     */
    public static void open(Activity act, File photo, String preferLutName, Runnable onApplied) {
        open(act, photo, preferLutName, 100, onApplied);
    }

    /**
     * 带强度的入口：LUT 中心详情页里拖过「强度」滑杆后从这里进来，
     * 预览与导出都按同一个强度走（强度 100 与原来完全一致）。
     */
    public static void open(Activity act, File photo, String preferLutName, int intensity,
                            Runnable onApplied) {
        if (act == null || photo == null || !photo.exists()) {
            if (act != null) UiDialog.snack(act, "照片不存在");
            return;
        }
        if (I != null) closePage();
        LutPicker p = new LutPicker(act, photo, onApplied);
        p.preferLut = preferLutName;
        p.intensity = Math.max(0, Math.min(100, intensity));
        I = p;
        try {
            p.build();
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            // 旋转不再重建 Activity（manifest 把 orientation/screenSize 交给应用自己处理），
            // 网格自己按新方向重排，否则旧方向排好的卡片会被新方向的窗口切掉。
            M3.setRotatable(p.root, new M3.Rotatable() {
                @Override public void onRotated() { p.onRotated(); }
            });
            M3.enter(p.root);
            p.loadAll();
        } catch (Throwable t) {
            I = null;
            UiDialog.snack(act, "打开 LUT 选择器失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    public static void closePage() {
        if (I == null) return;
        I.closed = true;              // 关掉后不再参与旋转重排
        M3.clearRotatable(I.root);
        M3.exitAndRemove(I.root);
        I = null;
    }

    // ==================== 旋转重排 ====================

    /**
     * 屏幕转了：就地按新方向重排。
     *
     * <p>manifest 已把 orientation / screenSize 等交给应用自己处理，系统不再重建 Activity，
     * 页面必须自己按新方向重排网格，否则旧方向排好的卡片会被新方向的窗口切掉。</p>
     */
    private void onRotated() {
        try {
            if (closed || root == null || root.getParent() == null) return;
            if (root.isInLayout()
                    || (root.getRootView() != null && root.getRootView().isInLayout())) {
                // 布局过程中 addView，requestLayout() 会被吞掉，新卡片会停在 0×0。
                root.post(new Runnable() {
                    @Override public void run() { scheduleRender(); }
                });
                return;
            }
            scheduleRender();
        } catch (Throwable t) {
            Diag.log("lut", "LUT 选择器旋转重排失败：" + t);
        }
    }

    /**
     * 网格重画（旋转 / 宽度变了）。
     *
     * <p>布局过程中绝不能改子视图：addView 触发的 requestLayout 会被 ViewRootImpl 吞掉，
     * 新卡片会停在 0×0（网格整片空白）。所以布局过程中先排队，等这一趟走完再画。</p>
     */
    private void scheduleRender() {
        try {
            if (closed || root == null || root.getParent() == null) return;
            if (grid == null) return;
            if (grid.isInLayout() || root.isInLayout()) {
                grid.post(new Runnable() {
                    @Override public void run() { scheduleRender(); }
                });
                return;
            }
            rebuild();
        } catch (Throwable t) {
            Diag.log("lut", "LUT 选择器重画失败：" + t);
        }
    }

    /**
     * 按新方向重画网格。
     *
     * <p>只重画网格：照片、已选中的 LUT、强度、正在进行的导出进度和 onApplied 回调
     * 都留在原视图上，一个都不用动；也不发起任何网络 / 相机请求。</p>
     */
    private void rebuild() {
        try {
            if (closed || root == null || root.getParent() == null) return;
            if (grid == null || entries.isEmpty()) return;   // 还没加载完，等 loadAll 自己渲染
            final int keepTone = statusTone;
            final String keepMsg = statusText;
            renderGrid();
            // 导出进行中时，重画网格不该把「正在按全分辨率渲染并保存…」顶掉
            if (exporting) setStatus(keepTone, keepMsg);
            Diag.log("lut", "LUT 选择器旋转重排完成：宽屏=" + Ui.wide(a)
                    + " " + Ui.screenWidthPx(a) + "x" + Ui.screenHeightPx(a));
        } catch (Throwable t) {
            Diag.log("lut", "LUT 选择器旋转重排失败：" + t);
        }
    }

    // ---------------- UI ----------------

    private void build() {
        LinearLayout col = Ui.vbox(a);

        Ui.AppBar bar = Ui.appBar(a, "套用 LUT", new Runnable() {
            @Override public void run() { closePage(); }
        });
        bar.addText("导入 LUT", new View.OnClickListener() {
            @Override public void onClick(View v) {
                toast("在「LUT 风格与机身传输」里导入 .cube，这里会自动出现");
            }
        });
        col.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        // 状态条：状态点 + 一句话
        LinearLayout head = Ui.vbox(a);
        head.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2));
        LinearLayout hrow = Ui.hbox(a);
        statusDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        hrow.addView(statusDot, new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8)));
        statusTv = Ui.body(a, "正在准备预览…");
        hrow.addView(statusTv, new LinearLayout.LayoutParams(0, -2, 1f));
        head.addView(hrow, new LinearLayout.LayoutParams(-1, -2));
        head.addView(Ui.caption(a, "卡片上就是这张照片套用后的实际效果 · 点一下选中，原图不受影响"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        col.addView(head, new LinearLayout.LayoutParams(-1, -2));

        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(true);
        sc.setVerticalScrollBarEnabled(false);
        grid = Ui.vbox(a);
        grid.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S6));
        // ★ 网格宽度变了（旋转 / 宽窄屏切换）就按新宽度重画卡片。
        //   旋转回调那一刻窗口可能还没按新尺寸量过，只靠 onRotated 重画会照旧宽度排一遍；
        //   这里再挂一道布局回调，等宽度真的变了再重画一次。
        //   重画只重排视图：LUT 预览位图缓存在 Entry 上，不会重新渲染一遍。
        grid.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                  int ol, int ot, int or, int ob) {
                if (r - l == or - ol) return;   // 宽度没变（只是高度变了），不重画
                scheduleRender();
            }
        });
        sc.addView(grid, new ScrollView.LayoutParams(-1, -2));
        col.addView(sc, new LinearLayout.LayoutParams(-1, 0, 1f));

        // ---- 导出进度卡：贴在「应用并保存」上面 ----
        // 之前全分辨率导出只有一个按钮文字变化，一张 4096px 的图要跑十几秒到一分多钟，
        // 用户完全不知道是在算还是卡死了。这里给出阶段名 + 百分比 + 进度条。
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

        // 一个转圈的小条，用于"不知道总量"的阶段（视频/解码等），避免进度条停在 0 看着像卡住
        exportSpinner = Ui.progress(a, true);
        exportSpinner.setVisibility(View.GONE);
        exportBox.addView(exportSpinner, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, Ui.S1, 0, 0));

        col.addView(exportBox, Ui.lpMargin(a, -1, -2, Ui.S4, Ui.S2, Ui.S4, 0));

        LinearLayout bottom = Ui.vbox(a);
        bottom.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S4));
        applyBtn = Ui.button(a, "应用并保存", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { applyAndSave(); }
        });
        applyBtn.setEnabled(false);
        applyBtn.setAlpha(0.45f);
        bottom.addView(applyBtn, new LinearLayout.LayoutParams(-1, Ui.dp(a, Ui.TOUCH)));
        col.addView(bottom, new LinearLayout.LayoutParams(-1, -2));

        root.addView(col, new FrameLayout.LayoutParams(-1, -1));
    }

    // ---------------- 数据 ----------------

    private void loadAll() {
        new Thread(new Runnable() {
            @Override public void run() {
                Bitmap small = null;
                try {
                    small = BeautyPage.decodeUpright(photo, 300);
                } catch (Throwable ignored) { }
                if (small == null) {
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inSampleSize = 4;
                    small = BitmapFactory.decodeFile(photo.getAbsolutePath(), o);
                }
                if (small == null) {
                    ui.post(new Runnable() {
                        @Override public void run() { setStatus(Ui.TONE_ERR, "这张照片解不出来（RAW 请先导出 JPG）"); }
                    });
                    return;
                }
                thumb = small;
                tw = small.getWidth();
                th = small.getHeight();

                final List<Entry> list = new ArrayList<Entry>();

                // 第一项永远是「原图」，方便对照
                Entry none = new Entry();
                none.name = "原图（无 LUT）";
                list.add(none);

                File dir = lutDir();
                File[] files = dir.listFiles();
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

                // 逐个生成预览（串行，避免几十个线程同时抢 CPU）
                for (Entry e : list) {
                    if (Thread.currentThread().isInterrupted()) return;
                    if (e.file != null) {
                        EditorPage.LutData lut = EditorPage.LutData.loadFile(e.file);
                        e.lut = lut;
                        if (lut == null) continue;   // 解析不了的直接不展示
                    }
                    e.preview = renderPreview(e.lut);
                }
                entries.clear();
                entries.addAll(list);
                ui.post(new Runnable() {
                    @Override public void run() { renderGrid(); }
                });
            }
        }, "lut-picker").start();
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

    /** 在缩略图上套 LUT，返回预览位图。不会改动 thumb 本身。 */
    private Bitmap renderPreview(EditorPage.LutData lut) {
        if (thumb == null) return null;
        int[] px = new int[tw * th];
        thumb.getPixels(px, 0, tw, 0, 0, tw, th);
        if (lut == null) return copyOf(px);
        int[] orig = new int[tw * th];
        System.arraycopy(px, 0, orig, 0, px.length);
        lut.applyTo(px);
        if (intensity < 100) blendInto(px, orig, intensity / 100f);
        return copyOf(px);
    }

    private Bitmap copyOf(int[] px) {
        Bitmap out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, tw, 0, 0, tw, th);
        return out;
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

    private void renderGrid() {
        grid.removeAllViews();
        int n = entries.size();
        if (n <= 0) {
            grid.addView(Ui.empty(a, M3Icon.LAYERS, "本机还没有 LUT",
                    "在「LUT 风格与机身传输」里导入 .cube，或从官方库下载一个。",
                    null, null));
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
                    row.addView(buildCard(entries.get(idx), cell), new LinearLayout.LayoutParams(cell, -2));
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
        setStatus(Ui.TONE_NEUTRAL, "共 " + (entries.size() - 1) + " 个 LUT · 点卡片选中"
                + (intensity < 100 ? " · 强度 " + intensity + "%" : ""));

        // 选中项：先把用户已经选中的那个接回来（旋转重排不能把选择重置），
        // 否则用 LUT 中心指定的那一个，再否则选第一个真实 LUT，方便直接看效果。
        Entry pick = null;
        if (selected != null) pick = findByName(selected.name);
        if (pick == null && preferLut != null && !preferLut.isEmpty()) {
            for (Entry x : entries) {
                if (x.file != null && x.name.equalsIgnoreCase(preferLut)) { pick = x; break; }
            }
            if (pick == null) {
                for (Entry x : entries) {
                    if (x.file == null) continue;
                    // 下载解压出来的文件名可能带前缀/后缀，做一次双向包含兜底
                    if (x.name.contains(preferLut) || preferLut.contains(x.name)) { pick = x; break; }
                }
            }
        }
        if (pick == null && entries.size() > 1) pick = entries.get(1);
        if (pick != null) select(pick);
    }

    /**
     * 列数：按「实际可用宽度 ÷ 目标卡片边长」算，卡片宽度再按实际宽度回填，
     * 所以一行正好铺满可用宽度，右侧不留白。
     *
     * <p>★ 方向不用 {@code Ui.wide()} 判：主力平板竖屏就有 800dp，{@code wide()} 在竖屏
     * 同样返回 true，竖屏会照宽屏的目标排，卡片偏大。方向看 {@link Ui#landscape}：
     * 横屏卡片大一点（选风格要看得清），竖屏小一点多排几张。</p>
     *
     * <p>上限从 4 放宽到 8：横屏 1333dp 宽时原来只排 4 列，卡片被拉到 300dp 以上，
     * 一屏放不下几张，横向空间全浪费在空白里。</p>
     */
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

    /**
     * 网格可用宽度（px）：优先用容器实测宽度（扣掉容器自己的内边距），
     * 测不到时按当前方向的 Configuration 宽度估算。
     *
     * <p>★ 不能读 DisplayMetrics.widthPixels：旋转回调那一刻它可能还停在旧方向的
     * 像素宽度上，照旧宽度算列数就会排错（横竖屏切换后 UI 被切掉）。</p>
     */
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

        // 预览画布：纯黑，把照片本身顶出来
        FrameLayout pv = new FrameLayout(a);
        pv.setBackground(previewBg(false));
        e.previewBox = pv;
        e.iv = new ImageView(a);
        e.iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        pv.addView(e.iv, new FrameLayout.LayoutParams(-1, -1));
        if (e.preview != null) {
            e.iv.setImageBitmap(e.preview);
        } else {
            // 「原图」项不套 LUT：直接显示 thumb
            e.iv.setImageBitmap(thumb);
        }
        card.addView(pv, new LinearLayout.LayoutParams(-1, (int) (cellW * 0.72f)));

        // ★ 名字给两行：单行 + 省略号会把 LUT 名后半截吃掉（竖屏卡片窄，最容易中招）。
        //   名字区固定两行高，同一行的卡片高度一致，不会参差不齐。
        TextView name = Ui.text(a, e.name, 12, M3.ON_SURFACE_VARIANT, false);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setLineSpacing(Ui.dp(a, 2), 1f);
        name.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(name, Ui.lpMargin(a, -1, Ui.dp(a, 32), 0, Ui.S2, Ui.S2, 0));

        e.card = card;
        return card;
    }

    /** 预览画布底色：选中时描一圈主色。 */
    private android.graphics.drawable.GradientDrawable previewBg(boolean on) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(M3.SURFACE_CONTAINER_LOWEST);
        g.setCornerRadius(Ui.dp(a, Ui.R_S));
        if (on) g.setStroke(Math.max(2, Ui.dp(a, 2)), M3.PRIMARY);
        return g;
    }

    /** 按名字找回一个条目（重画网格后要把用户之前选中的那个接回来）。 */
    private Entry findByName(String n) {
        if (n == null) return null;
        for (Entry x : entries) {
            if (x.name != null && x.name.equals(n)) return x;
        }
        return null;
    }

    private void select(Entry e) {
        selected = e;
        for (Entry x : entries) {
            if (x.card == null) continue;
            boolean on = (x == e);
            if (x.previewBox != null) x.previewBox.setBackground(previewBg(on));
        }
        boolean canApply = e.lut != null;
        applyBtn.setEnabled(canApply);
        applyBtn.setAlpha(canApply ? 1f : 0.45f);
        setStatus(canApply ? Ui.TONE_OK : Ui.TONE_NEUTRAL,
                e.file == null ? "当前：原图（不做处理）" : "已选中：" + e.name
                        + (intensity < 100 ? " · 强度 " + intensity + "%" : ""));
    }

    private void setStatus(int tone, String msg) {
        statusTone = tone;
        statusText = msg == null ? "" : msg;
        if (statusDot != null) statusDot.setTone(tone);
        if (statusTv != null) statusTv.setText(msg);
    }

    // ---------------- 导出 ----------------

    private void applyAndSave() {
        final Entry e = selected;
        if (e == null || e.lut == null) return;
        applyBtn.setEnabled(false);
        applyBtn.setText("正在导出…");
        setStatus(Ui.TONE_WARN, "正在按全分辨率渲染并保存…");
        setExportProgress("准备中…", 0, true);
        exporting = true;
        exportStartMs = android.os.SystemClock.uptimeMillis();
        ui.postDelayed(exportTicker, 1000);
        final long t0 = android.os.SystemClock.uptimeMillis();
        Diag.log("lut", "导出开始：" + photo.getName() + " · LUT=" + e.name + " · 强度=" + intensity + "%");

        new Thread(new Runnable() {
            @Override public void run() {
                long last = t0;
                try {
                    // ① 解码（这一步通常是整条链路里最慢的：24MP JPEG 全解 + 缩放）
                    setExportProgress("解码原图…", 3, true);
                    Bitmap full = BeautyPage.decodeUpright(photo, 4096);
                    if (full == null) throw new Exception("原图解码失败");
                    int w = full.getWidth(), h = full.getHeight();
                    long t1 = android.os.SystemClock.uptimeMillis();
                    Diag.log("lut", "导出阶段 decode " + (t1 - last) + "ms → " + w + "x" + h
                            + "（" + (w * (long) h / 1000000) + " MP）");
                    last = t1;

                    // ② 取像素（拿到就立刻释放 Bitmap，避免和输出图同时占两份大内存）
                    setExportProgress("读取像素…", 20, false);
                    int[] px = new int[w * h];
                    full.getPixels(px, 0, w, 0, 0, w, h);
                    full.recycle();
                    full = null;
                    long t2 = android.os.SystemClock.uptimeMillis();
                    Diag.log("lut", "导出阶段 getPixels " + (t2 - last) + "ms");
                    last = t2;

                    // ③ 套 LUT：按行切片，边算边报进度（原来一口气跑完，界面像死了）
                    final int rowsPerChunk = Math.max(1, h / 60);
                    if (intensity >= 100) {
                        for (int y0 = 0; y0 < h; y0 += rowsPerChunk) {
                            int y1 = Math.min(h, y0 + rowsPerChunk);
                            e.lut.applyRows(px, w, y0, y1);
                            int pct = 20 + (int) (50L * y1 / h);
                            setExportProgress("套用 LUT " + (y1 * 100 / h) + "%", pct, false);
                        }
                    } else {
                        // 强度 < 100：先在临时块里套 LUT，再与原图按强度混合回原数组。
                        // 临时块只有几十行高，不会像「整图留两份」那样把内存顶爆。
                        final float f = intensity / 100f;
                        int[] chunk = new int[rowsPerChunk * w];
                        for (int y0 = 0; y0 < h; y0 += rowsPerChunk) {
                            int y1 = Math.min(h, y0 + rowsPerChunk);
                            int rows = y1 - y0;
                            System.arraycopy(px, y0 * w, chunk, 0, rows * w);
                            e.lut.applyRows(chunk, w, 0, rows);
                            int base = y0 * w;
                            for (int i = 0; i < rows * w; i++) {
                                int o = px[base + i], l = chunk[i];
                                int r = mix((o >> 16) & 0xff, (l >> 16) & 0xff, f);
                                int g = mix((o >> 8) & 0xff, (l >> 8) & 0xff, f);
                                int b = mix(o & 0xff, l & 0xff, f);
                                px[base + i] = 0xff000000 | (r << 16) | (g << 8) | b;
                            }
                            int pct = 20 + (int) (50L * y1 / h);
                            setExportProgress("套用 LUT " + (y1 * 100 / h) + "%", pct, false);
                        }
                    }
                    long t3 = android.os.SystemClock.uptimeMillis();
                    Diag.log("lut", "导出阶段 套LUT " + (t3 - last) + "ms");
                    last = t3;

                    // ④ 写回位图
                    setExportProgress("生成图像…", 72, false);
                    Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    out.setPixels(px, 0, w, 0, 0, w, h);
                    px = null;
                    long t4 = android.os.SystemClock.uptimeMillis();
                    Diag.log("lut", "导出阶段 createBitmap+setPixels " + (t4 - last) + "ms");
                    last = t4;

                    File dir = new File(android.os.Environment.getExternalStorageDirectory(),
                            "Pictures/LumixHub");
                    if (!dir.exists()) dir.mkdirs();
                    String base = stripExt(photo.getName());
                    String lutTag = e.name.replaceAll("[\\\\/:*?\"<>|\\s]", "_");
                    if (lutTag.length() > 18) lutTag = lutTag.substring(0, 18);
                    String name = base + "_" + lutTag + ".jpg";
                    File dst = new File(dir, name);
                    if (dst.exists()) {
                        name = base + "_" + lutTag + "_"
                                + new SimpleDateFormat("HHmmss", Locale.US).format(new Date()) + ".jpg";
                        dst = new File(dir, name);
                    }

                    // ⑤ 编码 + 落盘
                    // ★ 必须套 BufferedOutputStream（实测差别巨大）。
                    //   Bitmap.compress 是一路往流里小块小块吐字节的，直接写 FileOutputStream
                    //   等于每个小块都走一次 write()。Android 10+ 外部存储走 /dev/fuse +
                    //   MediaProvider，一次小块写要几十微秒到上百微秒 —— 4096×2731 的图
                    //   实测「编码」阶段要 31 秒，其中绝大部分是在等 FUSE，CPU 基本闲着。
                    //   加 512KB 缓冲后同样的图 2 秒出头。HDR 的 OutputStore 早就是这么写的，
                    //   所以那边一直很快，这里是漏了。
                    setExportProgress("编码 JPEG…", 82, true);
                    FileOutputStream rawOut = new FileOutputStream(dst);
                    java.io.BufferedOutputStream fos = new java.io.BufferedOutputStream(rawOut, 512 * 1024);
                    boolean encoded;
                    try {
                        encoded = out.compress(Bitmap.CompressFormat.JPEG, 95, fos);
                        fos.flush();
                    } finally {
                        try { fos.close(); } catch (Throwable ignored) { }
                    }
                    if (!encoded) throw new Exception("JPEG 编码失败");
                    out.recycle();
                    out = null;
                    long t5 = android.os.SystemClock.uptimeMillis();
                    Diag.log("lut", "导出阶段 JPEG编码+写盘 " + (t5 - last) + "ms  总耗时 "
                            + (t5 - t0) + "ms  体积=" + dst.length() + "B");

                    android.media.MediaScannerConnection.scanFile(a,
                            new String[]{dst.getAbsolutePath()}, null, null);

                    final File fd = dst;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            exporting = false;
                            setExportProgress("已保存", 100, false);
                            applyBtn.setText("应用并保存");
                            applyBtn.setEnabled(true);
                            setStatus(Ui.TONE_OK, "已保存：" + fd.getName());
                            toast("已保存 " + fd.getName());
                            try { GalleryPage.refreshIfOpen(); } catch (Throwable ignored) { }
                            if (onApplied != null) onApplied.run();
                            closePage();
                        }
                    });
                } catch (final Throwable t) {
                    Diag.log("lut", "导出失败（" + (android.os.SystemClock.uptimeMillis() - t0)
                            + "ms）：" + t);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            exporting = false;
                            exportBox.setVisibility(View.GONE);
                            applyBtn.setText("应用并保存");
                            applyBtn.setEnabled(true);
                            setStatus(Ui.TONE_ERR, "导出失败：" + t.getMessage());
                            toast("导出失败：" + t.getMessage());
                        }
                    });
                }
            }
        }, "lut-apply").start();
    }

    /**
     * 更新导出进度。
     *
     * @param stage    阶段名（显示在进度条上方）
     * @param pct      0~100；&lt;0 表示"总量未知"，改为显示不确定态的转圈条
     * @param spinner  true 用不确定态（解码/编码这类拿不到百分比的阶段）
     */
    private void setExportProgress(final String stage, final int pct, final boolean spinner) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (exportBox == null) return;
                exportStage = stage == null ? "" : stage;
                exportBox.setVisibility(View.VISIBLE);
                exportLabel.setText(stage);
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

    /** 提示统一走页内暗色提示条（UiDialog.snack），不再用系统 Toast。 */
    private void toast(String s) {
        try {
            UiDialog.snack(a, s);
        } catch (Throwable ignored) { }
    }
}
