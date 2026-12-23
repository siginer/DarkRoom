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
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.Locale;

/**
 * 视频转 Live（动态照片）页：在时间轴上拖出 1~10 秒的一段，再拖一个封面帧，
 * 导出成 Android Motion Photo（单个 .jpg，需相册支持）。
 *
 * <p>原视频不动，导出的是新文件。动态片段保留原声（与页面常量 {@link #WITH_AUDIO} 一致）。</p>
 *
 * <p>时间轴 {@link RangeBar} 自己画：一条缩略图条 + 起点/终点手柄 + 选区里的封面标记。
 * 选区外压暗，拖手柄时实时改范围并刷新封面预览。</p>
 */
public final class LivePhotoPage {

    private static LivePhotoPage I;

    /** 主线程投递（探测在后台线程做）。 */
    private static final Handler UI = new Handler(Looper.getMainLooper());
    /** 探测进行中：防止连点把页面开两遍。 */
    private static volatile boolean opening;

    /** 片段长度范围（微秒）：自由长度，1~10 秒。 */
    private static final long MIN_LEN_US = 1000000L;
    private static final long MAX_LEN_US = 10000000L;
    /** 打开页面时的默认长度。 */
    private static final long DEFAULT_LEN_US = 3000000L;
    /** 动态片段是否带原声。 */
    private static final boolean WITH_AUDIO = true;
    /** 时间轴缩略图张数。 */
    private static final int STRIP_FRAMES = 8;

    private final Activity a;
    private final File video;
    private final Runnable onApplied;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean closed = false;

    private long durationUs;
    private long startUs;
    private long endUs;
    private long coverUs;

    /** 时间轴缩略图（等间隔取帧）。 */
    private Bitmap[] strip;

    private FrameLayout pvBox;
    private ImageView previewIv;
    private RangeBar bar;
    private TextView rangeTv;
    private TextView coverTv;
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
    private LivePhotoExport job;
    private int liveFormat = LivePhotoExport.Options.FORMAT_APPLE;
    private Ui.Chip fmtApple, fmtHuawei, fmtAndroid;
    private TextView fmtHintTv;

    /** 预览渲染：同一时间只跑一个线程，连续拖动时合并请求。 */
    private int previewGen;
    private boolean previewBusy;
    private boolean previewPending;
    private long previewUs;

    private final Runnable exportTicker = new Runnable() {
        @Override public void run() {
            if (!exporting) return;
            long s = (SystemClock.uptimeMillis() - exportStartMs) / 1000;
            if (exportLabel != null) exportLabel.setText(exportStage + " · 已 " + s + "s");
            ui.postDelayed(this, 1000);
        }
    };

    private LivePhotoPage(Activity act, File f, Runnable cb) {
        this.a = act;
        this.video = f;
        this.onApplied = cb;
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
                UI.post(new Runnable() {
                    @Override public void run() {
                        opening = false;
                        VideoProbe.promptIfBlocked(a, r, new Runnable() {
                            @Override public void run() { openNow(a, f, cb); }
                        });
                    }
                });
            }
        }, "live-probe").start();
    }

    private static void openNow(Activity act, File video, Runnable onApplied) {
        LivePhotoPage p = new LivePhotoPage(act, video, onApplied);
        I = p;
        try {
            p.build();
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            M3.enter(p.root);
            p.load();
        } catch (Throwable t) {
            I = null;
            UiDialog.snack(act, "打开视频转 Live 失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    public static void closePage() {
        if (I == null) return;
        I.closed = true;
        try { if (I.job != null) I.job.cancel(); } catch (Throwable ignored) { }
        M3.exitAndRemove(I.root);
        I = null;
    }

    // ==================== UI ====================

    private void build() {
        LinearLayout col = Ui.vbox(a);

        Ui.AppBar bar2 = Ui.appBar(a, "视频转 Live", new Runnable() {
            @Override public void run() { closePage(); }
        });
        col.addView(bar2.view, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout head = Ui.vbox(a);
        head.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2));
        LinearLayout hrow = Ui.hbox(a);
        statusDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        hrow.addView(statusDot, new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8)));
        statusTv = Ui.body(a, "正在读取视频…");
        hrow.addView(statusTv, new LinearLayout.LayoutParams(0, -2, 1f));
        head.addView(hrow, new LinearLayout.LayoutParams(-1, -2));
        head.addView(Ui.caption(a, "按目标相册选择格式；不支持的相册只显示封面，传输时请发送原文件。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        col.addView(head, new LinearLayout.LayoutParams(-1, -2));

        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(true);
        sc.setVerticalScrollBarEnabled(false);
        LinearLayout body = Ui.vbox(a);
        body.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S6));

        // ---- 封面预览 ----
        LinearLayout pvCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        pvBox = new FrameLayout(a);
        pvBox.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        previewIv = new ImageView(a);
        previewIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        pvBox.addView(previewIv, new FrameLayout.LayoutParams(-1, -1));
        pvCard.addView(pvBox, new LinearLayout.LayoutParams(-1, previewHeight()));
        body.addView(pvCard, new LinearLayout.LayoutParams(-1, -2));

        // ---- 时间轴 ----
        LinearLayout tlCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        bar = new RangeBar(a);
        tlCard.addView(bar, new LinearLayout.LayoutParams(-1, Ui.dp(a, 84)));
        rangeTv = Ui.text(a, "", 13, M3.ON_SURFACE, false);
        tlCard.addView(rangeTv, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        coverTv = Ui.caption(a, "");
        tlCard.addView(coverTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        tlCard.addView(Ui.caption(a, "拖两端圆点改范围（1~10 秒），拖选区里的竖线换封面帧。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        body.addView(tlCard, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // ---- 相册格式 ----
        LinearLayout fmtCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        fmtCard.addView(Ui.caption(a, "保存为哪种实况"), new LinearLayout.LayoutParams(-1, -2));
        fmtApple = Ui.chip(a, "苹果实况（iPhone）", liveFormat == LivePhotoExport.Options.FORMAT_APPLE);
        fmtHuawei = Ui.chip(a, "华为 / 荣耀", liveFormat == LivePhotoExport.Options.FORMAT_HUAWEI);
        fmtAndroid = Ui.chip(a, "安卓通用", liveFormat == LivePhotoExport.Options.FORMAT_ANDROID);
        fmtApple.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setLiveFormat(LivePhotoExport.Options.FORMAT_APPLE); }
        });
        fmtHuawei.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setLiveFormat(LivePhotoExport.Options.FORMAT_HUAWEI); }
        });
        fmtAndroid.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setLiveFormat(LivePhotoExport.Options.FORMAT_ANDROID); }
        });
        fmtCard.addView(Ui.chipScroll(a, fmtApple, fmtHuawei, fmtAndroid),
                Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S2, 0, 0));
        fmtHintTv = Ui.caption(a, "");
        fmtCard.addView(fmtHintTv, new LinearLayout.LayoutParams(-1, -2));
        setLiveFormat(liveFormat);
        body.addView(fmtCard, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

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

        // ---- 底部：生成 / 取消 ----
        LinearLayout bottom = Ui.hbox(a);
        bottom.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S4));
        exportBtn = Ui.button(a, "生成动态照片", Ui.BTN_PRIMARY, new View.OnClickListener() {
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

    private void setLiveFormat(int format) {
        if (exporting) return;
        if (format != LivePhotoExport.Options.FORMAT_APPLE && format != LivePhotoExport.Options.FORMAT_HUAWEI
                && format != LivePhotoExport.Options.FORMAT_ANDROID)
            format = LivePhotoExport.Options.FORMAT_APPLE;
        liveFormat = format;
        if (fmtApple != null) fmtApple.setOn(liveFormat == LivePhotoExport.Options.FORMAT_APPLE);
        if (fmtHuawei != null) fmtHuawei.setOn(liveFormat == LivePhotoExport.Options.FORMAT_HUAWEI);
        if (fmtAndroid != null) fmtAndroid.setOn(liveFormat == LivePhotoExport.Options.FORMAT_ANDROID);
        if (fmtHintTv != null) {
            fmtHintTv.setText(liveFormat == LivePhotoExport.Options.FORMAT_APPLE
                    ? "苹果实况：保存 JPG + MOV + pvt.zip；解压后两份一起存入 iPhone 照片。"
                    : liveFormat == LivePhotoExport.Options.FORMAT_HUAWEI
                    ? "华为 / 荣耀图库：保存为 LIVE.jpg 原生动态照片。"
                    : "Google 相册等：保存为 MP.jpg 通用动态照片。");
        }
    }

    /** 预览区固定高度 + FIT_CENTER：竖屏视频不会把整页顶下去。 */
    private int previewHeight() {
        return Ui.dp(a, Ui.landscape(a) ? 220 : 300);
    }

    // ==================== 数据 ====================

    private void load() {
        new Thread(new Runnable() {
            @Override public void run() {
                long dur = 0L;
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(video.getAbsolutePath());
                    try {
                        String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                        if (d != null) dur = Long.parseLong(d.trim()) * 1000L;
                    } catch (Throwable ignored) { }
                } catch (Throwable t) {
                    Diag.log("live", "读视频元数据失败：" + t);
                }
                if (dur <= 0L) {
                    try { mmr.release(); } catch (Throwable ignored) { }
                    postStatus(Ui.TONE_ERR, "这个视频读不出时长");
                    return;
                }
                durationUs = dur;

                // 初始范围：取视频中段，默认 3 秒（不足 1 秒的视频就给全长）
                long len = Math.min(DEFAULT_LEN_US, Math.min(MAX_LEN_US, dur));
                if (len < Math.min(MIN_LEN_US, dur)) len = Math.min(MIN_LEN_US, dur);
                long s = Math.max(0L, dur / 2L - len / 2L);
                startUs = s;
                endUs = Math.min(dur, s + len);
                coverUs = (startUs + endUs) / 2L;

                // 时间轴缩略图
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

                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        strip = frames;
                        bar.invalidate();
                        updateLabels();
                        exportBtn.setEnabled(true);
                        exportBtn.setAlpha(1f);
                        setStatus(Ui.TONE_OK, "已选 " + secs(endUs - startUs) + " 秒 · 可以生成了");
                        requestPreview(coverUs);
                    }
                });
            }
        }, "live-load").start();
    }

    private void postStatus(final int tone, final String msg) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (closed) return;
                setStatus(tone, msg);
            }
        });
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

    private void updateLabels() {
        if (rangeTv != null) {
            rangeTv.setText("起点 " + fmt(startUs) + " · 终点 " + fmt(endUs)
                    + " · 时长 " + secs(endUs - startUs) + " 秒");
        }
        if (coverTv != null) coverTv.setText("封面帧 " + fmt(coverUs));
    }

    private static String secs(long us) {
        return String.format(Locale.US, "%.1f", us / 1000000f);
    }

    private static String fmt(long us) {
        long ms = Math.max(0L, us / 1000L);
        return String.format(Locale.US, "%02d:%02d.%d",
                ms / 60000L, (ms / 1000L) % 60L, (ms % 1000L) / 100L);
    }

    private void setStatus(int tone, String msg) {
        if (statusDot != null) statusDot.setTone(tone);
        if (statusTv != null) statusTv.setText(msg == null ? "" : msg);
    }

    // ==================== 封面预览 ====================

    /** 封面预览：同一时间只跑一个渲染线程，结果过期就丢弃。 */
    private void requestPreview(long us) {
        previewUs = us;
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
        final long at = us;
        new Thread(new Runnable() {
            @Override public void run() {
                Bitmap raw = grabFrame(video, at);
                final Bitmap out = raw == null ? null : fit(raw, 1080);
                if (raw != null && out != raw) raw.recycle();
                ui.post(new Runnable() {
                    @Override public void run() {
                        boolean again;
                        synchronized (LivePhotoPage.this) {
                            previewBusy = false;
                            again = previewPending;
                            previewPending = false;
                        }
                        if (!closed && out != null && gen == previewGen && previewIv != null) {
                            previewIv.setImageBitmap(out);
                        } else if (out != null) {
                            out.recycle();
                        }
                        if (again) requestPreview(previewUs);
                    }
                });
            }
        }, "live-preview").start();
    }

    // ==================== 导出 ====================

    private void startExport() {
        if (exporting) return;
        if (durationUs <= 0L || endUs <= startUs) {
            toast("先选一段范围");
            return;
        }
        final LivePhotoExport.Options opt = new LivePhotoExport.Options();
        opt.startUs = startUs;
        opt.endUs = endUs;
        opt.coverUs = coverUs;
        opt.withAudio = WITH_AUDIO;
        opt.format = liveFormat;
        opt.maxLongSide = 1920;
        final int exportFormat = liveFormat;
        final String kindName = exportFormat == LivePhotoExport.Options.FORMAT_APPLE
                ? "Apple 实况" : "动态照片";

        exporting = true;
        job = new LivePhotoExport();
        exportStartMs = SystemClock.uptimeMillis();
        ui.postDelayed(exportTicker, 1000);
        exportBtn.setEnabled(false);
        exportBtn.setAlpha(0.45f);
        exportBtn.setText("正在生成…");
        cancelBtn.setEnabled(true);
        cancelBtn.setVisibility(View.VISIBLE);
        setExportProgress("准备中…", -1, true);
        setStatus(Ui.TONE_WARN, "正在生成" + kindName + "…");
        Diag.log("live", "生成开始：" + video.getName() + " 片段=" + startUs + "~" + endUs
                + " 封面=" + coverUs + " 带声=" + WITH_AUDIO + " 格式=" + liveFormat);

        new Thread(new Runnable() {
            @Override public void run() {
                final long t0 = SystemClock.uptimeMillis();
                try {
                    final File out = job.run(a, video, opt, new LivePhotoExport.Stage() {
                        @Override public void onStage(String stage, int pct) {
                            setExportProgress(stage, pct, pct < 0);
                        }
                    });
                    try {
                        MediaScannerConnection.scanFile(a,
                                new String[]{out.getAbsolutePath()}, null, null);
                    } catch (Throwable ignored) { }
                    Diag.log("live", "生成成功：" + out.getName() + " 耗时 "
                            + (SystemClock.uptimeMillis() - t0) + "ms 体积=" + out.length() + "B");
                    ui.post(new Runnable() {
                        @Override public void run() {
                            exporting = false;
                            if (closed) return;
                            setExportProgress("已保存", 100, false);
                            if (exportFormat == LivePhotoExport.Options.FORMAT_APPLE) {
                                String zip = out.getName().replaceAll("\\.JPG$", ".pvt.zip");
                                setStatus(Ui.TONE_OK, "已保存 Apple 实况：" + out.getName() + " + MOV + " + zip);
                                toast("已保存 Apple 实况：" + out.getName() + " + MOV");
                            } else {
                                setStatus(Ui.TONE_OK, "已保存：" + out.getName());
                                toast("已保存 " + out.getName());
                            }
                            try { GalleryPage.refreshIfOpen(); } catch (Throwable ignored) { }
                            try { MainActivity.refreshHome(); } catch (Throwable ignored) { }
                            if (onApplied != null) onApplied.run();
                            closePage();
                        }
                    });
                } catch (final Throwable t) {
                    Diag.log("live", "生成失败（" + (SystemClock.uptimeMillis() - t0) + "ms）：" + t);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            exporting = false;
                            if (closed) return;
                            exportBox.setVisibility(View.GONE);
                            exportBtn.setText("生成动态照片");
                            cancelBtn.setVisibility(View.GONE);
                            exportBtn.setEnabled(true);
                            exportBtn.setAlpha(1f);
                            setStatus(Ui.TONE_ERR, "生成失败：" + t.getMessage());
                            toast("生成失败：" + t.getMessage());
                        }
                    });
                }
            }
        }, "live-export").start();
    }

    private void cancelExport() {
        if (!exporting || job == null) return;
        job.cancel();
        setStatus(Ui.TONE_WARN, "正在取消…");
        cancelBtn.setEnabled(false);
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

    // ==================== 时间轴 ====================

    /** 时间轴拖动回调（由 {@link RangeBar} 在拖动中 / 结束松手时回调）。 */
    private void onBarMoved(boolean settled) {
        updateLabels();
        requestPreview(coverUs);
        if (settled && !exporting) {
            setStatus(Ui.TONE_OK, "已选 " + secs(endUs - startUs) + " 秒 · 可以生成了");
        }
    }

    /**
     * 时间轴：缩略图条 + 起点/终点手柄 + 选区里的封面标记。
     *
     * <p>手势：靠近起点/终点手柄按下 = 拖那一端；其它位置按下 = 拖封面标记。
     * 起点/终点都要保证片段长度落在 [1 秒, 10 秒] 内。</p>
     */
    private final class RangeBar extends View {

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final Rect src = new Rect();
        private final Path path = new Path();
        private float trackLeft, trackRight, trackTop, trackBottom;
        /** 0 = 没在拖；1 = 起点；2 = 终点；3 = 封面。 */
        private int dragMode;

        RangeBar(Activity act) {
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

        @Override protected void onDraw(Canvas c) {
            float r = Ui.dp(a, 8);
            rect.set(trackLeft, trackTop, trackRight, trackBottom);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(M3.SURFACE_CONTAINER_LOWEST);
            c.drawRoundRect(rect, r, r, paint);

            // 缩略图：按格子宽高比做居中裁切，不会拉伸变形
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

            // 选区外压暗
            float xs = xOf(startUs);
            float xe = xOf(endUs);
            paint.setColor(0x99000000);
            c.drawRect(trackLeft, trackTop, xs, trackBottom, paint);
            c.drawRect(xe, trackTop, trackRight, trackBottom, paint);

            // 选区描边
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Ui.dp(a, 2));
            paint.setColor(M3.PRIMARY);
            rect.set(xs, trackTop, xe, trackBottom);
            c.drawRoundRect(rect, Ui.dp(a, 6), Ui.dp(a, 6), paint);

            // 封面标记：一条竖线 + 顶部菱形
            float xc = xOf(coverUs);
            paint.setColor(0xFFFFFFFF);
            paint.setStrokeWidth(Ui.dp(a, 2));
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

            // 两端手柄
            float hr = Ui.dp(a, 9);
            float mid = (trackTop + trackBottom) / 2f;
            paint.setColor(M3.PRIMARY);
            c.drawCircle(xs, mid, hr, paint);
            c.drawCircle(xe, mid, hr, paint);
            paint.setColor(0xFFFFFFFF);
            c.drawCircle(xs, mid, hr * 0.35f, paint);
            c.drawCircle(xe, mid, hr * 0.35f, paint);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (durationUs <= 0L) return false;
            float x = e.getX();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    float xs = xOf(startUs);
                    float xe = xOf(endUs);
                    float xc = xOf(coverUs);
                    float tol = Ui.dp(a, 24);
                    float dStart = Math.abs(x - xs);
                    float dEnd = Math.abs(x - xe);
                    float dCover = Math.abs(x - xc);
                    if (dStart <= tol && dStart <= dEnd) dragMode = 1;
                    else if (dEnd <= tol) dragMode = 2;
                    else if (dCover <= tol || (x > xs && x < xe)) dragMode = 3;
                    else return false;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (dragMode == 0) return false;
                    applyDrag(usOf(x));
                    invalidate();
                    onBarMoved(false);
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (dragMode == 0) return false;
                    dragMode = 0;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(false);
                    }
                    invalidate();
                    onBarMoved(true);
                    return true;
                }
                default:
                    break;
            }
            return super.onTouchEvent(e);
        }

        /** 按当前拖动的手柄改 start / end / cover，并保证片段长度在 1~10 秒之间。 */
        private void applyDrag(long us) {
            if (dragMode == 1) {
                long maxS = endUs - Math.min(MIN_LEN_US, durationUs);
                long minS = Math.max(0L, endUs - MAX_LEN_US);
                long s = us;
                if (s > maxS) s = maxS;
                if (s < minS) s = minS;
                startUs = s;
            } else if (dragMode == 2) {
                long minE = startUs + Math.min(MIN_LEN_US, durationUs);
                long maxE = Math.min(durationUs, startUs + MAX_LEN_US);
                long e = us;
                if (e < minE) e = minE;
                if (e > maxE) e = maxE;
                endUs = e;
            } else if (dragMode == 3) {
                long c = us;
                if (c < startUs) c = startUs;
                if (c > endUs) c = endUs;
                coverUs = c;
            }
            if (coverUs < startUs) coverUs = startUs;
            if (coverUs > endUs) coverUs = endUs;
        }
    }
}
