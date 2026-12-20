package com.fish.lumixhub;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 视频「剪辑与调色」页。
 *
 * <p>剪辑：在时间轴上保留多段（点空白处新增一段、拖两端手柄改范围、选中后可删除），
 * 导出时按顺序拼接。调色：七项滑杆（曝光 / 对比度 / 高光 / 阴影 / 饱和度 / 色温 / 色调）
 * 先按 {@link VideoGrade} 的数学处理，再套 LUT 并按强度混合；预览与导出走同一套公式。</p>
 *
 * <p>导出走 {@link VideoEditExport}（硬解 → GL 调色 + LUT → 按段裁剪拼接 → 硬编），
 * 输出 H.264 MP4，可选分辨率与是否保留原声。原视频不动。</p>
 *
 * <p>代理剪辑（v86）：原片够大、本机解不了或已有代理时，页面底部出现「代理剪辑」卡。
 * 生成 720p 代理（{@link VideoProxy}）后，预览 / 取帧都走代理；导出按「分辨率」定源：
 * 选「720p」用代理快导，选「原片」「1080p」用原片重渲染；原片本机解不了时只能从代理导出。
 * 生成代理必须先能解码原片 —— 解不了原片的设备（如只认 8-bit 的老平板遇到 4K 10-bit MOV）
 * 卡片里只说明原因，不给生成按钮。原片本身永远不改。</p>
 */
public final class VideoEditPage {

    private static VideoEditPage I;

    /** 主线程投递（探测在后台线程做）。 */
    private static final Handler UI = new Handler(Looper.getMainLooper());
    /** 探测进行中：防止连点把页面开两遍。 */
    private static volatile boolean opening;

    /** 导出分辨率：0 = 原片，否则是长边上限。 */
    private static final int[] SIZE_OPTS = new int[]{0, 1920, 1280};
    private static final String[] SIZE_NAMES = new String[]{"原片", "1080p", "720p"};

    /** 单段最短长度（微秒）。 */
    private static final long MIN_SEG_US = 500000L;
    /** 新增片段的默认长度。 */
    private static final long NEW_SEG_US = 3000000L;
    private static final int STRIP_FRAMES = 8;

    private final Activity a;
    private final File video;
    /**
     * v86：预览 / 取帧 / 代理导出时实际解码的文件 —— 平时就是原片，代理剪辑时是代理文件。
     * outFile() / 日志仍然用原片 {@link #video} 的名字，两者别混。
     */
    private File editFile;
    /** v86：probe 结论 —— 原片在这台设备上明确解不了。 */
    private boolean origBlocked;
    /** v86：原片长边（像素，0 = 不知道）：超过 {@link VideoProxy#LONG_SIDE} 才值得做代理。 */
    private int origLong;
    /** v86：当前是否用代理剪辑。 */
    private boolean usingProxy;
    /** v86：当前已有的代理文件（没有为 null）；每次重画代理卡时重新查。 */
    private File proxyFile;
    private LinearLayout proxyCard;
    private LinearLayout proxyBox;
    private ProgressBar proxyBar;
    private TextView proxyPctTv, proxyStageTv;
    /** v86：导出卡里跟着「分辨率」与代理状态变的一行说明。 */
    private TextView sizeHint;
    /** v86：正在生成代理 / 生成任务（取消用）/ 最近进度。 */
    private volatile boolean proxying;
    private volatile VideoEditExport proxyJob;
    private volatile int proxyPct = -1;
    private volatile String proxyStage = "";
    private final Runnable onApplied;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean closed = false;

    private long durationUs;
    /** 保留的片段 {startUs, endUs}，按起点升序。 */
    private final List<long[]> segments = new ArrayList<long[]>();
    /** 当前选中的片段下标，-1 = 没有。 */
    private int active = -1;
    /** 预览帧位置（落在选中片段内）。 */
    private long previewUs;

    private Bitmap[] strip;
    /** 预览底图（未调色）与它对应的时间；换位置才重新取帧。 */
    private Bitmap frameBase;
    private long frameBaseUs = -1L;

    private final VideoGrade.Params grade = new VideoGrade.Params();
    private EditorPage.LutData lut;
    private String lutName = "";
    private float lutStrength = 1f;
    private int sizeIdx = 0;
    private boolean withAudio = true;

    private final Map<String, EditorPage.LutData> lutCache = new HashMap<String, EditorPage.LutData>();

    private FrameLayout pvBox;
    private ImageView previewIv;
    private SegmentBar bar;
    private TextView segTv;
    private TextView statusTv;
    private Ui.Dot statusDot;
    private TextView exportBtn;
    private TextView cancelBtn;
    private Ui.Slider strengthSlider;
    private LinearLayout lutCard;
    /** 七项调色滑杆：重置时逐个 setValue(0)。 */
    private final List<Ui.Slider> gradeSliders = new ArrayList<Ui.Slider>();
    private final List<Ui.Chip> lutChips = new ArrayList<Ui.Chip>();
    private final List<Ui.Chip> sizeChips = new ArrayList<Ui.Chip>();

    private LinearLayout exportBox;
    private TextView exportLabel;
    private TextView exportPct;
    private Ui.Dot exportDot;
    private ProgressBar exportBar;
    private ProgressBar exportSpinner;
    private volatile boolean exporting;
    private volatile String exportStage = "";
    private volatile long exportStartMs;
    private VideoEditExport job;

    private int previewGen;
    private boolean previewBusy;
    private boolean previewPending;

    private final Runnable exportTicker = new Runnable() {
        @Override public void run() {
            if (!exporting) return;
            long s = (SystemClock.uptimeMillis() - exportStartMs) / 1000;
            if (exportLabel != null) exportLabel.setText(exportStage + " · 已 " + s + "s");
            ui.postDelayed(this, 1000);
        }
    };

    private VideoEditPage(Activity act, File f, File proxy, boolean useProxy,
                          boolean blocked, int longSide, Runnable cb) {
        this.a = act;
        this.video = f;
        this.onApplied = cb;
        this.origBlocked = blocked;
        this.origLong = longSide;
        this.proxyFile = proxy;
        this.usingProxy = useProxy && proxy != null;
        this.editFile = this.usingProxy ? proxy : f;
        this.root = new FrameLayout(act);
        this.root.setBackgroundColor(M3.BG);
        this.root.setClickable(true);
        this.root.setFocusable(true);
    }

    public static void open(Activity act, File video, Runnable onApplied) {
        if (act == null || video == null || !video.exists()) {
            if (act != null) UiDialog.snack(act, "视频不存在");
            return;
        }
        if (I != null) closePage();
        if (opening) return;
        opening = true;
        final Activity a = act;
        final File f = video;
        final Runnable cb = onApplied;
        // 打开前先探测这台设备解不解得动：探测要读文件、可能试解一帧，放后台线程。
        // 可解码 / 探测不出来（未知）时照旧打开，行为完全不变；明确解不了才弹中文诊断。
        new Thread(new Runnable() {
            @Override public void run() {
                final VideoProbe.Result r = VideoProbe.probe(f);
                final boolean blocked = (r != null && r.blocked);
                final int longSide = VideoProxy.longSide(f, r);
                final File px = VideoProxy.existing(a, f);
                UI.post(new Runnable() {
                    @Override public void run() {
                        opening = false;
                        if (blocked && px != null) {
                            // v86：原片本机解不了，但之前已经生成过代理 —— 直接用代理打开（代理剪辑）
                            openNow(a, f, px, true, true, longSide, cb);
                            return;
                        }
                        VideoProbe.promptIfBlocked(a, r, new Runnable() {
                            @Override public void run() {
                                // v86：已有代理且原片能解时也用代理（卡片里可一键改回原片）
                                openNow(a, f, px, px != null, blocked, longSide, cb);
                            }
                        });
                    }
                });
            }
        }, "vedit-probe").start();
    }

    private static void openNow(Activity act, File video, File proxy, boolean useProxy,
                                boolean blocked, int longSide, Runnable onApplied) {
        VideoEditPage p = new VideoEditPage(act, video, proxy, useProxy, blocked, longSide, onApplied);
        I = p;
        try {
            p.build();
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            M3.enter(p.root);
            p.load();
        } catch (Throwable t) {
            I = null;
            UiDialog.snack(act, "打开剪辑与调色失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    public static void closePage() {
        if (I == null) return;
        I.closed = true;
        try { if (I.job != null) I.job.cancel(); } catch (Throwable ignored) { }
        try { if (I.proxyJob != null) I.proxyJob.cancel(); } catch (Throwable ignored) { }
        M3.exitAndRemove(I.root);
        I = null;
    }

    // ==================== UI ====================

    private void build() {
        LinearLayout col = Ui.vbox(a);

        Ui.AppBar top = Ui.appBar(a, "剪辑与调色", new Runnable() {
            @Override public void run() { closePage(); }
        });
        col.addView(top.view, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout head = Ui.vbox(a);
        head.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2));
        LinearLayout hrow = Ui.hbox(a);
        statusDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        hrow.addView(statusDot, new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8)));
        statusTv = Ui.body(a, "正在读取视频…");
        hrow.addView(statusTv, new LinearLayout.LayoutParams(0, -2, 1f));
        head.addView(hrow, new LinearLayout.LayoutParams(-1, -2));
        head.addView(Ui.caption(a, "保留多段按顺序拼接 · 先调色再套 LUT · 原视频不动，导出成新文件"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        col.addView(head, new LinearLayout.LayoutParams(-1, -2));

        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(true);
        sc.setVerticalScrollBarEnabled(false);
        LinearLayout body = Ui.vbox(a);
        body.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S6));

        // ---- 预览 ----
        LinearLayout pvCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        pvBox = new FrameLayout(a);
        pvBox.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        previewIv = new ImageView(a);
        previewIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        pvBox.addView(previewIv, new FrameLayout.LayoutParams(-1, -1));
        pvCard.addView(pvBox, new LinearLayout.LayoutParams(-1, previewHeight()));
        body.addView(pvCard, new LinearLayout.LayoutParams(-1, -2));

        // ---- 剪辑：时间轴 ----
        LinearLayout cutCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        cutCard.addView(Ui.text(a, "剪辑", 14, M3.ON_SURFACE, true),
                Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S2));
        bar = new SegmentBar(a);
        cutCard.addView(bar, new LinearLayout.LayoutParams(-1, Ui.dp(a, 84)));
        segTv = Ui.text(a, "", 13, M3.ON_SURFACE, false);
        cutCard.addView(segTv, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        LinearLayout cutRow = Ui.hbox(a);
        TextView delSeg = Ui.button(a, "删除这一段", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { deleteActive(); }
        });
        cutRow.addView(delSeg, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        cutRow.addView(Ui.caption(a, "点空白处新增一段 · 拖两端改范围 · 点片段里换预览位置"),
                Ui.lpWeight(a, 0, -2, 1f, Ui.S3, 0, 0, 0));
        cutCard.addView(cutRow, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        body.addView(cutCard, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // ---- 调色：七项滑杆 ----
        LinearLayout gradeCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        LinearLayout gradeHead = Ui.hbox(a);
        gradeHead.addView(Ui.text(a, "调色", 14, M3.ON_SURFACE, true),
                new LinearLayout.LayoutParams(0, -2, 1f));
        gradeHead.addView(Ui.textAction(a, "重置", new View.OnClickListener() {
            @Override public void onClick(View v) { resetGrade(); }
        }), new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        gradeCard.addView(gradeHead, new LinearLayout.LayoutParams(-1, -2));
        addSlider(gradeCard, "曝光", "exposure");
        addSlider(gradeCard, "对比度", "contrast");
        addSlider(gradeCard, "高光", "highlights");
        addSlider(gradeCard, "阴影", "shadows");
        addSlider(gradeCard, "饱和度", "saturation");
        addSlider(gradeCard, "色温", "temperature");
        addSlider(gradeCard, "色调", "tint");
        body.addView(gradeCard, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // ---- LUT ----
        lutCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        lutCard.addView(Ui.text(a, "LUT 风格", 14, M3.ON_SURFACE, true),
                Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S2));
        lutCard.addView(Ui.caption(a, "在调色之后套用；没有 LUT 时只做调色。"),
                Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S2));
        strengthSlider = new Ui.Slider(a, "LUT 强度", "%", 0, 100, 5, 100, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                lutStrength = value / 100f;
                requestPreview();
            }
        });
        lutCard.addView(strengthSlider.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        body.addView(lutCard, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // ---- 导出选项 ----
        LinearLayout outCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        outCard.addView(Ui.text(a, "导出", 14, M3.ON_SURFACE, true),
                Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S2));
        outCard.addView(Ui.caption(a, "分辨率"), Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S1));
        for (int i = 0; i < SIZE_NAMES.length; i++) {
            final int idx = i;
            Ui.Chip c = Ui.chip(a, SIZE_NAMES[i], i == sizeIdx);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    sizeIdx = idx;
                    for (int k = 0; k < sizeChips.size(); k++) sizeChips.get(k).setOn(k == sizeIdx);
                    updateSizeHint();
                }
            });
            sizeChips.add(c);
        }
        outCard.addView(Ui.chipScroll(a, sizeChips.toArray(new View[0])),
                Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        // v86：这一行会跟着「分辨率」选择与是否代理剪辑改（导出到底用代理还是原片）
        sizeHint = Ui.caption(a, "");
        outCard.addView(sizeHint, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        Ui.SwitchRow audioRow = new Ui.SwitchRow(a, "保留原声", "关掉就是静音视频",
                withAudio, new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean on) { withAudio = on; }
        });
        outCard.addView(audioRow.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        body.addView(outCard, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // ---- 代理剪辑（v86）：原片够大 / 本机解不了 / 已有代理时才出现 ----
        addProxyCard(body);
        updateSizeHint();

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

    /** 加一个调色滑杆：范围 -100..100，步长 5，改动只改参数并刷新预览。 */
    private void addSlider(LinearLayout card, String label, final String key) {
        Ui.Slider s = new Ui.Slider(a, label, "", -100, 100, 5, 0, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                if ("exposure".equals(key)) grade.exposure = value;
                else if ("contrast".equals(key)) grade.contrast = value;
                else if ("highlights".equals(key)) grade.highlights = value;
                else if ("shadows".equals(key)) grade.shadows = value;
                else if ("saturation".equals(key)) grade.saturation = value;
                else if ("temperature".equals(key)) grade.temperature = value;
                else if ("tint".equals(key)) grade.tint = value;
                requestPreview();
            }
        });
        s.setSigned(true);
        gradeSliders.add(s);
        card.addView(s.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
    }

    /** 调色归零：参数与七个滑杆一起复位。 */
    private void resetGrade() {
        grade.reset();
        for (int i = 0; i < gradeSliders.size(); i++) {
            gradeSliders.get(i).setValue(0);
        }
        requestPreview();
    }

    private int previewHeight() {
        return Ui.dp(a, Ui.landscape(a) ? 220 : 300);
    }

    // ==================== 代理剪辑（v86） ====================

    /** 需要时加一张「代理剪辑」卡：原片比代理上限大、本机解不了原片、或已经有代理才会出现。 */
    private void addProxyCard(LinearLayout body) {
        File px = VideoProxy.existing(a, video);
        if (!(origBlocked || px != null || origLong > VideoProxy.LONG_SIDE)) return;
        proxyCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        proxyCard.addView(Ui.text(a, "代理剪辑", 14, M3.ON_SURFACE, true),
                Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S2));
        proxyCard.addView(Ui.caption(a,
                "生成 720p 精简副本（H.264 + AAC）专门用来剪辑：预览 / 拖动更快，原片不会改动。"),
                Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S2));
        proxyBox = Ui.vbox(a);
        proxyCard.addView(proxyBox, new LinearLayout.LayoutParams(-1, -2));
        body.addView(proxyCard, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        paintProxyCard();
    }

    /** 按当前状态（没有代理 / 生成中 / 已有代理 / 原片解不了）重画代理卡内容。 */
    private void paintProxyCard() {
        if (proxyBox == null) return;
        proxyBox.removeAllViews();
        proxyBar = null;
        proxyPctTv = null;
        proxyStageTv = null;
        if (proxying) {
            LinearLayout row = Ui.hbox(a);
            proxyStageTv = Ui.body(a, proxyStage.length() > 0 ? proxyStage : "正在生成代理…");
            proxyStageTv.setSingleLine(true);
            proxyStageTv.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(proxyStageTv, new LinearLayout.LayoutParams(0, -2, 1f));
            proxyPctTv = Ui.num(a, proxyPct < 0 ? "" : proxyPct + "%", 13, M3.PRIMARY);
            row.addView(proxyPctTv, new LinearLayout.LayoutParams(-2, -2));
            proxyBox.addView(row, new LinearLayout.LayoutParams(-1, -2));
            proxyBar = Ui.progress(a, false);
            proxyBar.setMax(100);
            proxyBar.setProgress(Math.max(0, Math.min(100, proxyPct)));
            proxyBox.addView(proxyBar, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, Ui.S2, 0, 0));
            proxyBox.addView(Ui.button(a, "取消生成", Ui.BTN_GHOST, new View.OnClickListener() {
                @Override public void onClick(View v) { cancelProxyGen(); }
            }), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
            return;
        }
        proxyFile = VideoProxy.existing(a, video);
        if (proxyFile != null) {
            final String desc = VideoProxy.describe(proxyFile);
            proxyBox.addView(Ui.body(a, usingProxy
                    ? "正在用代理剪辑：" + desc
                    : "已有代理：" + desc + "（当前用原片剪辑）"),
                    new LinearLayout.LayoutParams(-1, -2));
            LinearLayout btns = Ui.hbox(a);
            if (usingProxy) {
                if (!origBlocked) {
                    btns.addView(Ui.button(a, "改用原片剪辑", Ui.BTN_GHOST, new View.OnClickListener() {
                        @Override public void onClick(View v) { setEditSource(false); }
                    }), new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f));
                }
            } else {
                btns.addView(Ui.button(a, "用代理剪辑", Ui.BTN_GHOST, new View.OnClickListener() {
                    @Override public void onClick(View v) { setEditSource(true); }
                }), new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f));
            }
            TextView del = Ui.button(a, "删除代理", Ui.BTN_GHOST, new View.OnClickListener() {
                @Override public void onClick(View v) { confirmDeleteProxy(); }
            });
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f);
            dlp.leftMargin = Ui.dp(a, Ui.S2);
            btns.addView(del, dlp);
            proxyBox.addView(btns, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
            return;
        }
        if (origBlocked) {
            proxyBox.addView(Ui.body(a,
                    "这台设备解不了原片，没法在本机生成代理（生成代理必须先能解码原片）。"
                            + "可以在能解码的手机或电脑上转成 1080p H.264 MP4，再传进来剪辑。"),
                    new LinearLayout.LayoutParams(-1, -2));
            return;
        }
        proxyBox.addView(Ui.body(a, "还没有代理"
                + (origLong > 0 ? "（原片长边 " + origLong + " 像素）" : "")
                + "：生成后剪辑走 720p 副本；导出选「720p」用代理快导，选「原片」「1080p」时用原片重渲染。"),
                new LinearLayout.LayoutParams(-1, -2));
        proxyBox.addView(Ui.button(a, "生成 720p 代理", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { startProxyGen(); }
        }), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
    }

    /** 切换剪辑素材：true = 代理，false = 原片。只换解码来源，不重置片段。 */
    private void setEditSource(boolean proxy) {
        File px = VideoProxy.existing(a, video);
        if (proxy && px == null) return;
        editFile = proxy ? px : video;
        usingProxy = proxy && px != null;
        frameBase = null;
        frameBaseUs = -1L;
        requestPreview();
        paintProxyCard();
        updateSizeHint();
        setStatus(Ui.TONE_OK, usingProxy
                ? "已改用代理剪辑：" + VideoProxy.describe(px)
                : "已改用原片剪辑");
    }

    /** 删除代理前先确认（原片解不了时，删了就没法再剪这条）。 */
    private void confirmDeleteProxy() {
        final String msg = origBlocked
                ? "原片在这台设备上解不了，删掉代理后就没法剪辑这条视频了。确定删除？"
                : "删掉这条视频的 720p 代理？原片不受影响，以后可以重新生成。";
        UiDialog.confirm(a, "删除代理", msg, "删除", new Runnable() {
            @Override public void run() {
                VideoProxy.remove(a, video);
                if (usingProxy) {
                    editFile = video;
                    usingProxy = false;
                    frameBase = null;
                    frameBaseUs = -1L;
                    requestPreview();
                }
                paintProxyCard();
                updateSizeHint();
                setStatus(Ui.TONE_OK, "代理已删除");
            }
        }, "取消", null);
    }

    /** 导出卡里那行说明：到底用代理还是原片导出。 */
    private void updateSizeHint() {
        if (sizeHint == null) return;
        if (usingProxy && origBlocked) {
            sizeHint.setText("本机无法解码原片：导出分辨率最高为代理分辨率，选择「原片」或「1080p」结果相同");
        } else if (usingProxy) {
            sizeHint.setText("代理剪辑中：「720p」直接用代理快导；「原片」「1080p」用原片重新渲染（慢，画质最好）");
        } else {
            sizeHint.setText("「原片」保持原分辨率；选 1080p / 720p 会缩小导出");
        }
    }

    /** 生成 720p 代理（后台跑 VideoEditExport；完成后自动切到代理剪辑）。 */
    private void startProxyGen() {
        if (proxying) return;
        if (exporting) {
            toast("正在导出，等导出完再生成代理");
            return;
        }
        if (origBlocked) return;
        if (VideoProxy.existing(a, video) != null) {
            paintProxyCard();
            return;
        }
        proxying = true;
        proxyPct = -1;
        proxyStage = "正在准备…";
        final VideoEditExport job = new VideoEditExport();
        proxyJob = job;
        paintProxyCard();
        setStatus(Ui.TONE_WARN, "正在生成 720p 代理（原片不动）…");
        new Thread(new Runnable() {
            @Override public void run() {
                final long t0 = SystemClock.uptimeMillis();
                try {
                    final File out = VideoProxy.generate(a, video, job, new VideoEditExport.Stage() {
                        @Override public void onStage(String st, int pct) {
                            proxyStage = st == null ? "" : st;
                            proxyPct = pct;
                            ui.post(new Runnable() {
                                @Override public void run() { updateProxyProgress(); }
                            });
                        }
                    });
                    Diag.log("vproxy", "代理生成成功：" + out.getName() + " " + out.length()
                            + "B 用时 " + (SystemClock.uptimeMillis() - t0) + "ms");
                    ui.post(new Runnable() {
                        @Override public void run() {
                            proxying = false;
                            proxyJob = null;
                            if (closed) return;
                            editFile = out;
                            usingProxy = true;
                            frameBase = null;
                            frameBaseUs = -1L;
                            requestPreview();
                            paintProxyCard();
                            updateSizeHint();
                            setStatus(Ui.TONE_OK, "已生成代理：" + VideoProxy.describe(out) + " · 现在用代理剪辑");
                            toast("代理已生成，已切到代理剪辑");
                        }
                    });
                } catch (final Throwable t) {
                    final String m = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
                    Diag.log("vproxy", "代理生成中止（" + (SystemClock.uptimeMillis() - t0) + "ms）：" + m);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            proxying = false;
                            proxyJob = null;
                            if (closed) return;
                            paintProxyCard();
                            updateSizeHint();
                            if (m.contains("取消")) {
                                setStatus(Ui.TONE_WARN, "已取消生成代理");
                            } else {
                                setStatus(Ui.TONE_ERR, "生成代理失败：" + m);
                                toast("生成代理失败：" + m);
                            }
                        }
                    });
                }
            }
        }, "vedit-proxy").start();
    }

    private void cancelProxyGen() {
        if (!proxying || proxyJob == null) return;
        proxyJob.cancel();
        setStatus(Ui.TONE_WARN, "正在取消生成代理…");
    }

    /** 生成中：只刷进度条 / 百分比 / 阶段文案，不重建卡片。 */
    private void updateProxyProgress() {
        if (closed || !proxying) return;
        if (proxyStageTv != null) {
            proxyStageTv.setText(proxyStage.length() > 0 ? proxyStage : "正在生成代理…");
        }
        if (proxyPctTv != null) proxyPctTv.setText(proxyPct < 0 ? "" : proxyPct + "%");
        if (proxyBar != null && proxyPct >= 0) {
            proxyBar.setProgress(Math.max(0, Math.min(100, proxyPct)));
        }
    }

    // ==================== 数据 ====================

    private void load() {
        new Thread(new Runnable() {
            @Override public void run() {
                long dur = 0L;
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(editFile.getAbsolutePath());
                    try {
                        String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                        if (d != null) dur = Long.parseLong(d.trim()) * 1000L;
                    } catch (Throwable ignored) { }
                } catch (Throwable t) {
                    Diag.log("vedit", "读视频元数据失败：" + t);
                }
                if (dur <= 0L) {
                    try { mmr.release(); } catch (Throwable ignored) { }
                    postStatus(Ui.TONE_ERR, "这个视频读不出时长");
                    return;
                }
                durationUs = dur;

                // 默认保留整段（超过 10 分钟仍然整段保留，交给导出处理）
                segments.clear();
                segments.add(new long[]{0L, dur});
                active = 0;
                previewUs = dur / 2L;

                final Bitmap[] frames = new Bitmap[STRIP_FRAMES];
                for (int i = 0; i < STRIP_FRAMES; i++) {
                    long at = (long) ((i + 0.5) / STRIP_FRAMES * dur);
                    Bitmap b = null;
                    try {
                        b = mmr.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    } catch (Throwable ignored) { }
                    if (b != null) frames[i] = fit(b, 200);
                }
                try { mmr.release(); } catch (Throwable ignored) { }

                final List<String> lutNames = new ArrayList<String>();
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
                        lutNames.add(stripExt(f.getName()));
                    }
                }

                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        strip = frames;
                        buildLutChips(lutNames);
                        bar.invalidate();
                        updateSegText();
                        exportBtn.setEnabled(true);
                        exportBtn.setAlpha(1f);
                        setStatus(Ui.TONE_OK, "已保留 " + segments.size() + " 段 · "
                                + (usingProxy ? "代理剪辑 · " : "") + "可以导出");
                        requestPreview();
                    }
                });
            }
        }, "vedit-load").start();
    }

    /** LUT 芯片：第一个是「不套 LUT」，点一下在后台解析并刷新预览。 */
    private void buildLutChips(List<String> names) {
        lutChips.clear();
        Ui.Chip none = Ui.chip(a, "不套 LUT", true);
        none.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { selectLut(""); }
        });
        lutChips.add(none);
        for (final String n : names) {
            Ui.Chip c = Ui.chip(a, n, false);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { selectLut(n); }
            });
            lutChips.add(c);
        }
        if (lutCard != null) {
            lutCard.addView(Ui.chipScroll(a, lutChips.toArray(new View[0])),
                    Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        }
    }

    private void selectLut(final String name) {
        for (int i = 0; i < lutChips.size(); i++) {
            boolean on = (i == 0 ? name.isEmpty() : lutChips.get(i).getText().toString().equals(name));
            lutChips.get(i).setOn(on);
        }
        lutName = name;
        if (name.isEmpty()) {
            lut = null;
            requestPreview();
            return;
        }
        EditorPage.LutData cached = lutCache.get(name);
        if (cached != null) {
            lut = cached;
            requestPreview();
            return;
        }
        setStatus(Ui.TONE_WARN, "正在读取 LUT：" + name);
        new Thread(new Runnable() {
            @Override public void run() {
                EditorPage.LutData parsed = null;
                try {
                    File f = new File(lutDir(), name + guessExt(name));
                    parsed = EditorPage.LutData.loadFile(f);
                } catch (Throwable ignored) { }
                final EditorPage.LutData p = parsed;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        if (p == null) {
                            setStatus(Ui.TONE_ERR, "这个 LUT 读不出来：" + name);
                            return;
                        }
                        lutCache.put(name, p);
                        if (name.equals(lutName)) {
                            lut = p;
                            setStatus(Ui.TONE_OK, "已套用 LUT：" + name);
                            requestPreview();
                        }
                    }
                });
            }
        }, "vedit-lut").start();
    }

    /** LUT 库里可能是 .cube / .3dl / .png，按名字找实际文件。 */
    private String guessExt(String name) {
        File[] fs = lutDir().listFiles();
        if (fs != null) {
            for (File f : fs) {
                String n = f.getName();
                int dot = n.lastIndexOf('.');
                if (dot > 0 && n.substring(0, dot).equalsIgnoreCase(name)) return n.substring(dot);
            }
        }
        return ".cube";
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

    private void postStatus(final int tone, final String msg) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (closed) return;
                setStatus(tone, msg);
            }
        });
    }

    private void setStatus(int tone, String msg) {
        if (statusDot != null) statusDot.setTone(tone);
        if (statusTv != null) statusTv.setText(msg == null ? "" : msg);
    }

    private static Bitmap fit(Bitmap src, int max) {
        int w = src.getWidth(), h = src.getHeight();
        int side = Math.max(w, h);
        if (side <= max) return src;
        float s = (float) max / side;
        return Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * s)),
                Math.max(1, Math.round(h * s)), true);
    }

    private static Bitmap grabFrame(File f, long us) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            Bitmap bm = null;
            try {
                bm = mmr.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            } catch (Throwable ignored) { }
            if (bm == null) {
                try { bm = mmr.getFrameAtTime(-1L); } catch (Throwable ignored) { }
            }
            return bm;
        } catch (Throwable t) {
            return null;
        } finally {
            try { mmr.release(); } catch (Throwable ignored) { }
        }
    }

    // ==================== 片段 ====================

    private long totalKeptUs() {
        long sum = 0L;
        for (long[] s : segments) sum += Math.max(0L, s[1] - s[0]);
        return sum;
    }

    private void updateSegText() {
        if (segTv == null) return;
        StringBuilder sb = new StringBuilder();
        if (active >= 0 && active < segments.size()) {
            long[] s = segments.get(active);
            sb.append("第 ").append(active + 1).append("/").append(segments.size()).append(" 段  ")
                    .append(fmt(s[0])).append(" – ").append(fmt(s[1]))
                    .append("（").append(secs(s[1] - s[0])).append(" 秒）");
        } else {
            sb.append("没有选中片段");
        }
        sb.append("  ·  合计 ").append(secs(totalKeptUs())).append(" 秒");
        segTv.setText(sb.toString());
    }

    private void deleteActive() {
        if (active < 0 || active >= segments.size()) return;
        if (segments.size() <= 1) {
            toast("至少要保留一段");
            return;
        }
        segments.remove(active);
        if (active >= segments.size()) active = segments.size() - 1;
        long[] s = segments.get(active);
        previewUs = (s[0] + s[1]) / 2L;
        bar.invalidate();
        updateSegText();
        requestPreview();
    }

    // ==================== 预览 ====================

    /** 预览：位置变了才重新取帧，否则只在缓存底图上重跑调色 + LUT。 */
    private void requestPreview() {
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
        final long at = previewUs;
        new Thread(new Runnable() {
            @Override public void run() {
                Bitmap out = null;
                try {
                    if (frameBase == null || frameBaseUs != at) {
                        Bitmap raw = grabFrame(editFile, at);
                        if (raw != null) {
                            Bitmap scaled = fit(raw, 1080);
                            if (scaled != raw) raw.recycle();
                            frameBase = scaled;
                            frameBaseUs = at;
                        }
                    }
                    if (frameBase != null) out = renderPreview(frameBase);
                } catch (Throwable ignored) { }
                final Bitmap res = out;
                ui.post(new Runnable() {
                    @Override public void run() {
                        boolean again;
                        synchronized (VideoEditPage.this) {
                            previewBusy = false;
                            again = previewPending;
                            previewPending = false;
                        }
                        if (!closed && res != null && gen == previewGen && previewIv != null) {
                            previewIv.setImageBitmap(res);
                        } else if (res != null) {
                            res.recycle();
                        }
                        if (again) requestPreview();
                    }
                });
            }
        }, "vedit-preview").start();
    }

    /** 先调色、再套 LUT 并按强度混合（与导出着色器同一套顺序）。 */
    private Bitmap renderPreview(Bitmap base) {
        int w = base.getWidth(), h = base.getHeight();
        int[] px = new int[w * h];
        base.getPixels(px, 0, w, 0, 0, w, h);
        if (!grade.isNeutral()) VideoGrade.apply(px, w, grade);
        if (lut != null && lutStrength > 0f) {
            if (lutStrength >= 1f) {
                lut.applyRows(px, w, 0, h);
            } else {
                int[] orig = new int[px.length];
                System.arraycopy(px, 0, orig, 0, px.length);
                lut.applyRows(px, w, 0, h);
                float f = lutStrength;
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

    // ==================== 导出 ====================

    private void startExport() {
        if (exporting) return;
        if (proxying) {
            toast("正在生成代理，稍等一下");
            return;
        }
        if (segments.isEmpty()) {
            toast("至少要保留一段");
            return;
        }
        final VideoEditExport.Options opt = new VideoEditExport.Options();
        for (long[] s : segments) {
            if (s[1] - s[0] < MIN_SEG_US) {
                toast("有一段太短了（至少 0.5 秒）");
                return;
            }
            opt.segments.add(new VideoEditExport.Segment(s[0], s[1]));
        }
        opt.grade = grade.copy();
        opt.lut = lut;
        opt.lutStrength = lutStrength;
        opt.maxLongSide = SIZE_OPTS[sizeIdx];
        opt.withAudio = withAudio;

        // v86：代理剪辑时按选项定导出源：
        //   · 原片本机解不了 → 只能从代理出（最高就是代理分辨率）
        //   · 选「720p」→ 直接用代理快导（代理本身就是 720p）
        //   · 其余（「原片」「1080p」）→ 用原片重渲染，画质最好
        final boolean fromProxy = usingProxy && (origBlocked || sizeIdx == 2);
        final File exportSrc = fromProxy ? editFile : video;

        final File dst = outFile();
        exporting = true;
        job = new VideoEditExport();
        exportStartMs = SystemClock.uptimeMillis();
        ui.postDelayed(exportTicker, 1000);
        exportBtn.setEnabled(false);
        exportBtn.setAlpha(0.45f);
        exportBtn.setText("正在导出…");
        cancelBtn.setEnabled(true);
        cancelBtn.setVisibility(View.VISIBLE);
        setExportProgress("准备中…", -1, true);
        setStatus(Ui.TONE_WARN, "正在导出 " + segments.size() + " 段…");
        Diag.log("vedit", "导出开始：" + video.getName() + " 段数=" + segments.size()
                + " LUT=" + (lut == null ? "无" : lutName) + " 强度=" + lutStrength
                + " 长边=" + opt.maxLongSide + " 原声=" + withAudio
                + " 源=" + (fromProxy ? "代理" : "原片"));

        new Thread(new Runnable() {
            @Override public void run() {
                final long t0 = SystemClock.uptimeMillis();
                try {
                    job.run(exportSrc, opt, dst, new VideoEditExport.Stage() {
                        @Override public void onStage(String stage, int pct) {
                            setExportProgress(stage, pct, pct < 0);
                        }
                    });
                    try {
                        MediaScannerConnection.scanFile(a,
                                new String[]{dst.getAbsolutePath()}, null, null);
                    } catch (Throwable ignored) { }
                    Diag.log("vedit", "导出成功：" + dst.getName() + " 耗时 "
                            + (SystemClock.uptimeMillis() - t0) + "ms 体积=" + dst.length() + "B");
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
                    Diag.log("vedit", "导出失败（" + (SystemClock.uptimeMillis() - t0) + "ms）：" + t);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            exporting = false;
                            if (closed) return;
                            exportBox.setVisibility(View.GONE);
                            exportBtn.setText("导出视频");
                            cancelBtn.setVisibility(View.GONE);
                            exportBtn.setEnabled(true);
                            exportBtn.setAlpha(1f);
                            setStatus(Ui.TONE_ERR, "导出失败：" + t.getMessage());
                            toast("导出失败：" + t.getMessage());
                        }
                    });
                }
            }
        }, "vedit-export").start();
    }

    private void cancelExport() {
        if (!exporting || job == null) return;
        job.cancel();
        setStatus(Ui.TONE_WARN, "正在取消…");
        cancelBtn.setEnabled(false);
    }

    /** 输出到 Pictures/LumixHub，名字 = 原名_编辑.mp4；重名补一个时间戳。 */
    private File outFile() {
        File dir = new File(Environment.getExternalStorageDirectory(), "Pictures/LumixHub");
        if (!dir.exists()) dir.mkdirs();
        String base = stripExt(video.getName());
        File dst = new File(dir, base + "_编辑.mp4");
        if (dst.exists()) {
            String stamp = new SimpleDateFormat("HHmmss", Locale.US).format(new Date());
            dst = new File(dir, base + "_编辑_" + stamp + ".mp4");
        }
        return dst;
    }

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

    private static String secs(long us) {
        return String.format(Locale.US, "%.1f", us / 1000000f);
    }

    private static String fmt(long us) {
        long ms = Math.max(0L, us / 1000L);
        return String.format(Locale.US, "%02d:%02d.%d",
                ms / 60000L, (ms / 1000L) % 60L, (ms % 1000L) / 100L);
    }

    // ==================== 时间轴 ====================

    private void onBarMoved(boolean settled) {
        updateSegText();
        requestPreview();
        if (settled && !exporting) {
            setStatus(Ui.TONE_OK, "已保留 " + segments.size() + " 段 · 合计 "
                    + secs(totalKeptUs()) + " 秒");
        }
    }

    /**
     * 多段时间轴：缩略图条 + 每段一个选区（两端手柄），选区外压暗。
     *
     * <p>手势：靠近某个手柄按下 = 拖那一端（同时选中这一段）；
     * 在选区内按下 = 选中并移动预览位置；在空白处按下 = 新增一段。</p>
     */
    private final class SegmentBar extends View {

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final Rect src = new Rect();
        private final Path path = new Path();
        private float trackLeft, trackRight, trackTop, trackBottom;
        /** 0 = 没在拖；1 = 起点；2 = 终点；3 = 预览位置。 */
        private int dragMode;
        private int dragSeg = -1;

        SegmentBar(Activity act) {
            super(act);
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            float pad = Ui.dp(a, 16);
            trackLeft = pad;
            trackRight = Math.max(trackLeft + 1f, w - pad);
            float hh = Ui.dp(a, 56);
            trackTop = (h - hh) / 2f + Ui.dp(a, 6);
            trackBottom = trackTop + hh;
        }

        private float xOf(long us) {
            if (durationUs <= 0L) return trackLeft;
            float t = (float) us / durationUs;
            if (t < 0f) t = 0f;
            if (t > 1f) t = 1f;
            return trackLeft + (trackRight - trackLeft) * t;
        }

        private long usOf(float x) {
            if (trackRight <= trackLeft || durationUs <= 0L) return 0L;
            float t = (x - trackLeft) / (trackRight - trackLeft);
            if (t < 0f) t = 0f;
            if (t > 1f) t = 1f;
            return (long) (t * durationUs);
        }

        private int segmentAt(long us) {
            for (int i = 0; i < segments.size(); i++) {
                long[] s = segments.get(i);
                if (us >= s[0] && us <= s[1]) return i;
            }
            return -1;
        }

        @Override protected void onDraw(Canvas c) {
            float r = Ui.dp(a, 8);
            rect.set(trackLeft, trackTop, trackRight, trackBottom);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(M3.SURFACE_CONTAINER_LOWEST);
            c.drawRoundRect(rect, r, r, paint);

            if (strip != null && strip.length > 0) {
                int n = strip.length;
                float cellW = (trackRight - trackLeft) / n;
                float cellH = trackBottom - trackTop;
                for (int i = 0; i < n; i++) {
                    Bitmap b = strip[i];
                    if (b == null || b.isRecycled()) continue;
                    float ba = (float) b.getWidth() / b.getHeight();
                    float ca = cellW / cellH;
                    if (ba > ca) {
                        int sw = Math.max(1, Math.round(b.getHeight() * ca));
                        int sx = (b.getWidth() - sw) / 2;
                        src.set(sx, 0, sx + sw, b.getHeight());
                    } else {
                        int sh = Math.max(1, Math.round(b.getWidth() / ca));
                        int sy = (b.getHeight() - sh) / 2;
                        src.set(0, sy, b.getWidth(), sy + sh);
                    }
                    rect.set(trackLeft + i * cellW, trackTop, trackLeft + (i + 1) * cellW, trackBottom);
                    c.drawBitmap(b, src, rect, paint);
                }
            }

            // 选区外整体压暗，再把保留的片段提亮
            paint.setColor(0x99000000);
            c.drawRect(trackLeft, trackTop, trackRight, trackBottom, paint);
            float mid = (trackTop + trackBottom) / 2f;
            for (int i = 0; i < segments.size(); i++) {
                long[] s = segments.get(i);
                float xs = xOf(s[0]);
                float xe = xOf(s[1]);
                boolean on = (i == active);
                // 保留片段：把缩略图重新画一遍（压暗层之上）
                if (strip != null && strip.length > 0 && xe > xs) {
                    int n = strip.length;
                    float cellW = (trackRight - trackLeft) / n;
                    float cellH = trackBottom - trackTop;
                    int i0 = Math.max(0, (int) ((xs - trackLeft) / cellW));
                    int i1 = Math.min(n - 1, (int) ((xe - trackLeft) / cellW));
                    for (int k = i0; k <= i1; k++) {
                        Bitmap b = strip[k];
                        if (b == null || b.isRecycled()) continue;
                        float left = trackLeft + k * cellW;
                        float right = left + cellW;
                        float cl = Math.max(left, xs);
                        float cr = Math.min(right, xe);
                        if (cr <= cl) continue;
                        // 只画落在选区内的那一截
                        float ba = (float) b.getWidth() / b.getHeight();
                        float ca = cellW / cellH;
                        int sx0 = 0, sx1 = b.getWidth(), sy0 = 0, sy1 = b.getHeight();
                        if (ba > ca) {
                            int sw = Math.max(1, Math.round(b.getHeight() * ca));
                            int sx = (b.getWidth() - sw) / 2;
                            sx0 = sx;
                            sx1 = sx + sw;
                        } else {
                            int sh = Math.max(1, Math.round(b.getWidth() / ca));
                            int sy = (b.getHeight() - sh) / 2;
                            sy0 = sy;
                            sy1 = sy + sh;
                        }
                        float f0 = (cl - left) / cellW;
                        float f1 = (cr - left) / cellW;
                        src.set(Math.round(sx0 + (sx1 - sx0) * f0), sy0,
                                Math.round(sx0 + (sx1 - sx0) * f1), sy1);
                        rect.set(cl, trackTop, cr, trackBottom);
                        c.drawBitmap(b, src, rect, paint);
                    }
                }

                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Ui.dp(a, on ? 3 : 2));
                paint.setColor(on ? M3.PRIMARY : 0xFFFFFFFF);
                rect.set(xs, trackTop, xe, trackBottom);
                c.drawRoundRect(rect, Ui.dp(a, 6), Ui.dp(a, 6), paint);
                paint.setStyle(Paint.Style.FILL);

                float hr = Ui.dp(a, on ? 10 : 8);
                paint.setColor(on ? M3.PRIMARY : 0xFFFFFFFF);
                c.drawCircle(xs, mid, hr, paint);
                c.drawCircle(xe, mid, hr, paint);
                if (on) {
                    paint.setColor(0xFFFFFFFF);
                    c.drawCircle(xs, mid, hr * 0.35f, paint);
                    c.drawCircle(xe, mid, hr * 0.35f, paint);
                }
            }

            // 预览位置（选中片段内的一条竖线 + 顶部菱形）
            if (active >= 0 && active < segments.size()) {
                float xc = xOf(previewUs);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Ui.dp(a, 2));
                paint.setColor(0xFFFFFFFF);
                c.drawLine(xc, trackTop, xc, trackBottom, paint);
                float d = Ui.dp(a, 6);
                float cy = trackTop - d - Ui.dp(a, 2);
                path.reset();
                path.moveTo(xc, cy - d);
                path.lineTo(xc + d, cy);
                path.lineTo(xc, cy + d);
                path.lineTo(xc - d, cy);
                path.close();
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(M3.PRIMARY);
                c.drawPath(path, paint);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (durationUs <= 0L) return false;
            float x = e.getX();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    float tol = Ui.dp(a, 22);
                    int hit = -1;
                    int mode = 0;
                    float best = Float.MAX_VALUE;
                    for (int i = 0; i < segments.size(); i++) {
                        long[] s = segments.get(i);
                        float ds = Math.abs(x - xOf(s[0]));
                        float de = Math.abs(x - xOf(s[1]));
                        if (ds <= tol && ds < best) { best = ds; hit = i; mode = 1; }
                        if (de <= tol && de < best) { best = de; hit = i; mode = 2; }
                    }
                    long us = usOf(x);
                    if (hit >= 0) {
                        dragSeg = hit;
                        dragMode = mode;
                        active = hit;
                    } else {
                        int inside = segmentAt(us);
                        if (inside >= 0) {
                            dragSeg = inside;
                            dragMode = 3;
                            active = inside;
                            previewUs = us;
                        } else {
                            if (!addSegmentAt(us)) return true;
                            dragMode = 0;
                            dragSeg = active;   // 抬手时仍然算一次有效拖动
                        }
                    }
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    invalidate();
                    onBarMoved(false);
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    long us = usOf(x);
                    if (dragMode == 1 || dragMode == 2) {
                        dragHandle(dragSeg, dragMode, us);
                    } else if (dragMode == 3 && active >= 0 && active < segments.size()) {
                        long[] s = segments.get(active);
                        long p = us;
                        if (p < s[0]) p = s[0];
                        if (p > s[1]) p = s[1];
                        previewUs = p;
                    }
                    invalidate();
                    onBarMoved(false);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (dragMode == 0 && dragSeg < 0) return false;
                    dragMode = 0;
                    dragSeg = -1;
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    invalidate();
                    onBarMoved(true);
                    return true;
                }
                default:
                    break;
            }
            return super.onTouchEvent(e);
        }

        /** 拖某一端：不能越过相邻片段，也不能短于 MIN_SEG_US。 */
        private void dragHandle(int i, int mode, long us) {
            if (i < 0 || i >= segments.size()) return;
            long[] s = segments.get(i);
            long prevEnd = i > 0 ? segments.get(i - 1)[1] : 0L;
            long nextStart = i < segments.size() - 1 ? segments.get(i + 1)[0] : durationUs;
            if (mode == 1) {
                long maxS = s[1] - MIN_SEG_US;
                long v = us;
                if (v < prevEnd) v = prevEnd;
                if (v > maxS) v = maxS;
                if (v < 0L) v = 0L;
                s[0] = v;
            } else if (mode == 2) {
                long minE = s[0] + MIN_SEG_US;
                long v = us;
                if (v < minE) v = minE;
                if (v > nextStart) v = nextStart;
                if (v > durationUs) v = durationUs;
                s[1] = v;
            }
            if (previewUs < s[0]) previewUs = s[0];
            if (previewUs > s[1]) previewUs = s[1];
        }

        /** 在空白处新增一段（默认 3 秒，放不下就按空隙长度来）。 */
        private boolean addSegmentAt(long us) {
            long gapStart = 0L;
            long gapEnd = durationUs;
            int insertAt = segments.size();
            for (int i = 0; i < segments.size(); i++) {
                long[] s = segments.get(i);
                if (s[1] <= us) {
                    gapStart = Math.max(gapStart, s[1]);
                } else {
                    gapEnd = Math.min(gapEnd, s[0]);
                    insertAt = Math.min(insertAt, i);
                    break;
                }
            }
            long room = gapEnd - gapStart;
            if (room < MIN_SEG_US) {
                toast("当前位置没有可插入新片段的空间");
                return false;
            }
            long len = Math.min(NEW_SEG_US, room);
            long start = us - len / 2L;
            if (start < gapStart) start = gapStart;
            if (start + len > gapEnd) start = gapEnd - len;
            segments.add(insertAt, new long[]{start, start + len});
            active = insertAt;
            previewUs = start + len / 2L;
            return true;
        }
    }
}
