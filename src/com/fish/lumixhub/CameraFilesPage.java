package com.fish.lumixhub;

import android.app.Activity;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.fish.NativeRes;
import com.fish.PhotoPicker;
import com.fish.lumixhub.wifi.CamFile;
import com.fish.lumixhub.wifi.LumixCam;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 独立相册页：从 WiFi 图传/首页进入，整页只做「看照片 + 下载」。
 * 连接设置在 WifiPage，这里不自建会话，直接用已经握手好的 LumixCam。
 *
 * <p>0.5.45 界面层改造：顶栏走 {@link Ui#appBar}，次要动作收进 actions；
 * 下载格式 / 手动合成移到内容区的控制卡；系统 AlertDialog / Toast 换成
 * {@link UiDialog}。功能逻辑、线程模型、相机接口调用一律保持原样。</p>
 */
public final class CameraFilesPage {

    private static CameraFilesPage I;

    private final Activity a;
    private final LinearLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());
    /** 关页后置 true：排队中的 UI 回调一律作废，不再往已移除的页面刷新或弹窗。 */
    private volatile boolean closed;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    /** 图库读取独立线程：读取可取消，下载不再排在 40 页全量扫描后面。 */
    private final ExecutorService loader = Executors.newSingleThreadExecutor();

    private LumixCam cam;
    private CamGallery gallery;
    private TextView statusTv;
    /** 顶部预览条：当前下载 / 最近操作的照片文件名 + 大小（与另两处选片页共用）。 */
    private PhotoPicker.PickerKit.PreviewBar previewBar;
    private View previewBarView;
    private LinearLayout ctrlCard;
    private LinearLayout emptyBox;
    private LinearLayout loadingBox;
    private LinearLayout progressBox;
    private TextView progressTv;
    private ProgressBar progressBar;
    private LinearLayout totalBox;
    private TextView totalTv;
    private ProgressBar totalBar;

    private int batchIndex, batchTotal;
    private volatile boolean busy;
    /** 图库读取中（独立于下载 busy）；refreshCancelled 让分页读取尽快停下。 */
    private volatile boolean refreshing;
    private volatile boolean refreshCancelled;
    private boolean permDialogShown;

    // 下载速度 / 双进度（worker 写，UI 线程读）
    private volatile String currentName = "";
    private volatile long speedLastBytes;
    private volatile long speedLastAt;
    private volatile long speedDone;
    private volatile long speedTotal;
    private volatile double speedAvg;
    private volatile int overallFloor;
    /** 当前这张照片内部有几个通道（JPG / RAW），用于把整批进度算得更细 */
    private volatile int channelTotal = 1;
    private volatile int channelDone;
    private long lastProgressUiAt;

    // ---- 字节记账（worker 线程写，UI 线程只读）----
    /** 当前文件已下载字节（同一张的 JPG / RAW 通道累加）。 */
    private volatile long fileDoneBytes;
    /** 当前文件已知总字节（<=0 = 大小未知 → 退回按通道计数）。 */
    private volatile long fileTotalBytes;
    /** 当前文件是否按字节加权（这个文件的每个通道大小都提前知道）。 */
    private volatile boolean fileByteMode;
    /** 当前文件完成度 0..1（同一个文件内单调不减）。 */
    private volatile double fileFraction;
    /** 已经收到过进度回调（false → 进度条转圈）。 */
    private volatile boolean progressKnown;
    /** 整批计划总字节（<=0 = 算不出来 → 整批按文件数精确计）。 */
    private volatile long batchTotalBytes;
    /** 整批已完成的字节（不含当前文件）。 */
    private volatile long batchDoneBytes;
    /** 整批完成百分比（单调不减）。 */
    private volatile int overallPct;
    /** 当前通道之前已下完的通道字节数（同一个文件内）。 */
    private volatile long chanBaseDone;
    /** 当前通道已下载字节 / 已知总字节。 */
    private volatile long chanDone;
    private volatile long chanTotal;
    /** 速度上限：超过 2000 MB/s 的瞬时值不写进平均值（相机直连也就几 MB/s）。 */
    private static final double MAX_SPEED_BPS = 2000.0 * 1048576.0;

    /** 批量下载格式：0=只要 JPG，1=只要 RAW，2=JPG+RAW 都要，3=只要视频（记在设置里，下次沿用）。 */
    private int dlFormat;
    private Ui.Segmented fmtSeg;
    private String lastDownloadedJpg;

    /** 视频只支持手动下载，不参与自动传输（自动传输仍然跳过 .MP4/.MOV）。 */
    private static final int FMT_VIDEO = 3;

    /** 分段控件下标 → 下载格式值。 */
    private static final int[] FMT_BY_INDEX = {0, 2, 1, FMT_VIDEO};
    /** 下载格式值 → 分段控件下标（恰好是 FMT_BY_INDEX 的逆映射，同一个数组）。 */
    private static final int[] FMT_INDEX_BY_VALUE = {0, 2, 1, FMT_VIDEO};

    /** 下载格式对应的图库筛选：视频格式只看视频，RAW 只看 RAW，JPG 只看 JPG。 */
    private static String filterForFormat(int fmt) {
        if (fmt == 1) return "raw";
        if (fmt == 0) return "jpg";
        if (fmt == FMT_VIDEO) return "video";
        return "all";
    }

    private CameraFilesPage(Activity act) {
        this.a = act;
        this.dlFormat = act.getSharedPreferences("lumix_hub_settings", Activity.MODE_PRIVATE)
                .getInt("download_format", 0);
        // 页面根必须是 clickable，否则空白处的触摸会穿透到下层页面
        this.root = Ui.page(act);
        // 旋转：不重建 Activity，页面就地按新方向重排（状态不能丢）
        M3.setRotatable(root, new M3.Rotatable() {
            @Override public void onRotated() { relayout(); }
        });
    }

    public static void open(Activity act) {
        if (act == null) return;
        if (WifiPage.isTransferring()) {
            UiDialog.snack(act, "相机正在连接或传照片，稍后再打开相册");
            return;
        }
        Diag.log("wifi", "手动相册打开：仅此时读取完整图库");
        LumixCam.manualGalleryOpen = true;
        try {
            NativeRes.init(act);
            if (I != null && I.a == act && I.root.getParent() != null) {
                I.root.bringToFront();
                return;
            }
            CameraFilesPage p = new CameraFilesPage(act);
            p.build();
            I = p;
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            p.attach();
        } catch (Throwable t) {
            UiDialog.snack(act, "打开相册失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    public static void closePage() {
        if (I == null) return;
        if (I.gallery != null && I.gallery.hasDetail()) { I.gallery.closeDetail(); return; }
        try { if (I.gallery != null) I.gallery.close(); } catch (Throwable ignored) { }
        final LumixCam oldCam = I.cam;
        I.closed = true;
        // 收尾回调会被 closed 挡掉，这里补一次，别让屏幕一直亮着
        try { I.a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); } catch (Throwable ignored) { }
        I.refreshCancelled = true;
        try { if (I.cam != null) I.cam.cancelList(); } catch (Throwable ignored) { }
        I.worker.shutdownNow();
        try { I.loader.shutdownNow(); } catch (Throwable ignored) { }
        try {
            ViewGroup p = (ViewGroup) I.root.getParent();
            if (p != null) p.removeView(I.root);
        } catch (Throwable ignored) { }
        try { M3.clearRotatable(I.root); } catch (Throwable ignored) { }
        I = null;
        LumixCam.manualGalleryOpen = false;
        if (oldCam != null) {
            new Thread(new Runnable() {
                @Override public void run() {
                    oldCam.leaveGalleryToShooting();
                    WifiPage.onGalleryClosed();
                }
            }, "lumix-gallery-exit").start();
        }
    }

    // ---------------- 界面 ----------------

    private void build() {
        build(true);
    }

    /**
     * 搭页面骨架。animate=false 用于旋转后原地重排：不重播进场动画，
     * 相册视图复用同一个实例（缩略图缓存、选中状态都还在）。
     */
    private void build(boolean animate) {
        // 顶栏：返回 + 标题 + 两个图标动作（卡槽 / 刷新）
        Ui.AppBar bar = Ui.appBar(a, "相机文件", new Runnable() {
            @Override public void run() { closePage(); }
        });
        bar.addIcon(M3Icon.LAYERS, new View.OnClickListener() {
            @Override public void onClick(View v) { pickSlot(); }
        });
        bar.addIcon(M3Icon.REFRESH, new View.OnClickListener() {
            @Override public void onClick(View v) { refresh(); }
        });
        root.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        // 左右留白与「本机相册 / 专业调色」同一套口径：窄屏 16dp、宽屏 24dp
        final int pad = PhotoPicker.PickerKit.padH(a);

        // 顶部预览条：与另两处选片页共用（当前操作 / 最近下载的照片文件名 + 大小）
        previewBar = PhotoPicker.PickerKit.previewBar(a);
        previewBar.set("未选择照片", "");
        previewBarView = previewBar.view;
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(-1, -2);
        pblp.leftMargin = pad;
        pblp.rightMargin = pad;
        pblp.topMargin = Ui.dp(a, Ui.S2);
        root.addView(previewBarView, pblp);

        // 控制卡：下载格式（分段控件）+ 手动合成入口（原来挤在顶栏第二行）
        LinearLayout ctrl = Ui.card(a);
        fmtSeg = new Ui.Segmented(a, new String[]{"JPG", "JPG+RAW", "RAW", "视频"},
                FMT_INDEX_BY_VALUE[Math.max(0, Math.min(FMT_INDEX_BY_VALUE.length - 1, dlFormat))],
                new Ui.OnSeg() {
                    @Override public void onSelected(int index) {
                        if (index < 0 || index >= FMT_BY_INDEX.length) return;
                        setFormat(FMT_BY_INDEX[index]);
                    }
                });
        TextView hdrBtn = Ui.button(a, "手动合成 HDR", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { openHdrManual(null); }
        });
        if (Ui.landscape(a)) {
            // 横屏：一行排开 —— 标题 + 分段控件在左，入口按钮贴右。
            // 竖着排时「手动合成 HDR」会被拉成一条一千多 dp 宽的长条，看着像一块空白横条。
            LinearLayout row = Ui.hbox(a);
            row.addView(Ui.label(a, "下载格式"), new LinearLayout.LayoutParams(-2, -2));
            // 分段控件给固定宽（280dp < 300dp）：Ui.Segmented 内部按权重分配，
            // 不给上限的话会一路撑到整行宽度。
            row.addView(fmtSeg.view, new LinearLayout.LayoutParams(Ui.dp(a, 360), -2));
            // 占位 View 高度必须固定：wrap_content 在横屏 AT_MOST 下会被量成整屏高，
            // 把控制卡和整页撑开（真机横屏实测）。
            row.addView(new View(a), new LinearLayout.LayoutParams(0, 1, 1f));
            row.addView(hdrBtn, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
            ctrl.addView(row, new LinearLayout.LayoutParams(-1, -2));
        } else {
            // 竖屏：上下堆叠
            ctrl.addView(Ui.label(a, "下载格式"), new LinearLayout.LayoutParams(-1, -2));
            ctrl.addView(fmtSeg.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
            ctrl.addView(hdrBtn, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S3, 0, 0));
        }

        ctrlCard = ctrl;
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
        clp.leftMargin = pad;
        clp.rightMargin = pad;
        clp.topMargin = Ui.dp(a, Ui.S3);
        root.addView(ctrl, clp);

        FrameLayout stage = new FrameLayout(a);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, 0, 1f);
        slp.leftMargin = pad;
        slp.rightMargin = pad;
        slp.topMargin = Ui.dp(a, Ui.S3);
        root.addView(stage, slp);

        if (gallery == null) {
            // 旋转重排时复用同一个相册实例：已读到的列表、缩略图缓存都还在
            gallery = new CamGallery(a, new CamGallery.Listener() {
                @Override public void onDownload(CamFile f, boolean raw) { download(f, raw); }
                @Override public void onDownloadSelected(List<CamFile> list) { downloadSelected(list); }
                @Override public void onComposeSelected(List<CamFile> list) { composeSelected(list); }
                @Override public void onSelectionModeChanged(boolean selecting) { applySelectionChrome(selecting); }
            });
        }
        applySelectionChrome(gallery != null && gallery.isSelecting());
        stage.addView(gallery.view(), new FrameLayout.LayoutParams(-1, -1));

        // 加载中占位：读取相机图库的时候给个进度条，不要留白屏
        loadingBox = Ui.vbox(a);
        loadingBox.setGravity(Gravity.CENTER);
        loadingBox.setPadding(Ui.dp(a, Ui.S5), Ui.dp(a, Ui.S5), Ui.dp(a, Ui.S5), Ui.dp(a, Ui.S5));
        loadingBox.setVisibility(View.GONE);
        loadingBox.addView(Ui.progress(a, true), new LinearLayout.LayoutParams(Ui.dp(a, 160), Ui.dp(a, 4)));
        TextView loadTv = Ui.caption(a, "正在读取相机图库…");
        loadTv.setGravity(Gravity.CENTER);
        loadingBox.addView(loadTv, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        stage.addView(loadingBox, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));

        // 空状态：没连接相机
        emptyBox = Ui.empty(a, M3Icon.CAMERA, "还没有连接相机", "先在「相机」页连接，再回来浏览",
                "去连接相机", new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        closePage();
                        WifiPage.open(a);
                    }
                });
        emptyBox.setVisibility(View.GONE);
        stage.addView(emptyBox, new FrameLayout.LayoutParams(-1, -1));

        // 下载进度
        progressBox = Ui.vbox(a);
        progressBox.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3));
        progressBox.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_L));
        progressBox.setVisibility(View.GONE);
        LinearLayout progressHead = Ui.hbox(a);
        progressTv = Ui.text(a, "", 12, M3.ON_SURFACE, false);
        progressTv.setLineSpacing(Ui.dp(a, 2), 1f);
        progressHead.addView(progressTv, new LinearLayout.LayoutParams(0, -2, 1f));
        cancelBatchTv = Ui.textAction(a, "取消", new View.OnClickListener() {
            @Override public void onClick(View v) {
                batchCancelled = true;
                cancelBatchTv.setText("正在停止…");
                cancelBatchTv.setEnabled(false);
                progressTv.setText("正在停止：当前文件完成后结束");
                Diag.log("dl", "用户取消批量下载");
            }
        });
        cancelBatchTv.setTextColor(M3.PRIMARY);
        cancelBatchTv.setVisibility(View.GONE);
        progressHead.addView(cancelBatchTv, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        progressBox.addView(progressHead, new LinearLayout.LayoutParams(-1, -2));

        progressBar = Ui.progress(a, true);
        progressBar.setMax(100);
        progressBox.addView(progressBar, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, Ui.S3, 0, 0));

        // 第二条：整批进度（当前第几张 + 整批百分比）；只下 1 张时隐藏
        totalBox = Ui.vbox(a);
        totalBox.setVisibility(View.GONE);
        totalTv = Ui.text(a, "", 11, M3.ON_SURFACE_VARIANT, false);
        totalBox.addView(totalTv, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        totalBar = Ui.progress(a, false);
        totalBar.setMax(100);
        totalBox.addView(totalBar, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, Ui.S2, 0, 0));
        progressBox.addView(totalBox, new LinearLayout.LayoutParams(-1, -2));
        FrameLayout.LayoutParams pbox = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        pbox.leftMargin = Ui.dp(a, Ui.S3);
        pbox.rightMargin = Ui.dp(a, Ui.S3);
        pbox.bottomMargin = Ui.dp(a, Ui.S3);
        stage.addView(progressBox, pbox);

        // 底部状态行
        View hair = Ui.hairline(a);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(a, 1)));
        hlp.leftMargin = pad;
        hlp.rightMargin = pad;
        hlp.topMargin = Ui.dp(a, Ui.S3);
        root.addView(hair, hlp);

        statusTv = Ui.caption(a, "连接相机后显示文件");
        statusTv.setGravity(Gravity.CENTER_VERTICAL);
        statusTv.setPadding(Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3));
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(-1, -2);
        stlp.leftMargin = pad;
        stlp.rightMargin = pad;
        root.addView(statusTv, stlp);

        if (animate) M3Motion.pageIn(root);
    }

    /**
     * 旋转后按新方向就地重排：骨架重建、数据接回去，正在进行的批量下载不中断。
     *
     * <p>worker 线程不受影响（下载继续跑），这里只重建视图：
     * closed / busy 不动，闭门闸门不动，已读到的列表和进度都接回去。</p>
     */
    private void relayout() {
        if (closed) return;
        try {
            // 相册视图要先从旧容器里摘下来：addView 要求 child 没有 parent
            View gv = null;
            if (gallery != null) {
                gv = gallery.view();
                ViewGroup gp = (ViewGroup) gv.getParent();
                if (gp != null) gp.removeView(gv);
            }
            // 记下当前显示状态，重建后照原样接回去
            final boolean galVis = gv != null && gv.getVisibility() == View.VISIBLE;
            final boolean loadVis = loadingBox != null && loadingBox.getVisibility() == View.VISIBLE;
            final boolean emptyVis = emptyBox != null && emptyBox.getVisibility() == View.VISIBLE;
            final boolean boxVis = progressBox != null && progressBox.getVisibility() == View.VISIBLE;
            final boolean cancelVis = cancelBatchTv != null && cancelBatchTv.getVisibility() == View.VISIBLE;
            final String status = statusTv == null ? "" : statusTv.getText().toString();
            final String pvName = previewBar == null ? "" : previewBar.name();
            final String pvMeta = previewBar == null ? "" : previewBar.meta();

            root.removeAllViews();
            build(false);
            applySelectionChrome(gallery != null && gallery.isSelecting());

            // ---- 数据接回去 ----
            if (previewBar != null && pvName.length() > 0) previewBar.set(pvName, pvMeta);
            if (gallery != null) {
                gallery.setCam(cam);
                gallery.view().setVisibility(galVis ? View.VISIBLE : View.GONE);
                // 网格列数按宽度算：等新布局完成后再重排，否则还是旧方向的列数。
                // ★ 用 relayout() 而不是 setFiles()：setFiles 内部会清空多选集合，
                //   旋转一下就把用户刚勾好的照片全丢了。
                final List<CamFile> list = cachedList;
                if (list != null && !list.isEmpty()) {
                    gallery.view().post(new Runnable() {
                        @Override public void run() {
                            try {
                                if (closed || gallery == null) return;
                                gallery.relayout();
                            } catch (Throwable ignored) { }
                        }
                    });
                }
            }
            if (loadingBox != null) loadingBox.setVisibility(loadVis ? View.VISIBLE : View.GONE);
            if (emptyBox != null) emptyBox.setVisibility(emptyVis ? View.VISIBLE : View.GONE);
            if (statusTv != null && status != null && status.length() > 0) statusTv.setText(status);
            if (progressBox != null) progressBox.setVisibility(boxVis ? View.VISIBLE : View.GONE);
            if (cancelBatchTv != null) {
                cancelBatchTv.setVisibility(cancelVis ? View.VISIBLE : View.GONE);
                if (batchCancelled) {
                    cancelBatchTv.setText("正在停止…");
                    cancelBatchTv.setEnabled(false);
                }
            }
            // 下载中的进度：两条进度条按当前字节记账重画
            if (boxVis) {
                try { progressRender.run(); } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            Diag.log("ui", "相册页旋转重排失败：" + t);
        }
    }

    private void attach() {
        cam = WifiPage.currentCam();
        if (cam == null) {
            gallery.view().setVisibility(View.GONE);
            emptyBox.setVisibility(View.VISIBLE);
            loadingBox.setVisibility(View.GONE);
            statusTv.setText("未连接相机");
            if (previewBar != null) previewBar.set("未选择照片", "相机未连接");
            return;
        }
        gallery.setCam(cam);
        // 打开时按已保存的下载格式选好筛选项：RAW 格式就默认只看 RAW 条目
        gallery.setFilter(filterForFormat(dlFormat));
        gallery.view().setVisibility(View.VISIBLE);
        emptyBox.setVisibility(View.GONE);
        refresh();
    }

    /**
     * 上一次读到的图库列表。相机相册是高频开关的页面，每次进来都要重新走一遍
     * current-sd → count → info 往返（真机实测 2~4 秒），体感就是「点了没反应」。
     * 这里先用上次的列表秒开，再在后台静默刷新替换。
     */
    private static List<CamFile> cachedList;

    /** 选择模式下隐藏预览条 / 下载格式控制卡，把屏幕让给网格和操作条。 */
    private void applySelectionChrome(boolean selecting) {
        try {
            if (previewBarView != null) previewBarView.setVisibility(selecting ? View.GONE : View.VISIBLE);
            if (ctrlCard != null) ctrlCard.setVisibility(selecting ? View.GONE : View.VISIBLE);
        } catch (Throwable ignored) { }
    }

    /** 开始下载前让后台图库读取尽快停下，避免两个请求同时占相机；最多等 8 秒。 */
    private void stopBackgroundRefresh() {
        refreshCancelled = true;
        try { if (cam != null) cam.cancelList(); } catch (Throwable ignored) { }
        long deadline = System.currentTimeMillis() + 8000L;
        while (refreshing && !closed && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(80); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        ui.post(new Runnable() {
            @Override public void run() {
                if (closed) return;
                if (loadingBox != null && loadingBox.getVisibility() == View.VISIBLE) {
                    loadingBox.setVisibility(View.GONE);
                }
                if (gallery != null && gallery.view().getVisibility() != View.VISIBLE
                        && cachedList != null && !cachedList.isEmpty()) {
                    gallery.view().setVisibility(View.VISIBLE);
                }
            }
        });
    }

    /** 全量图库扫完 / 失败后恢复网格缩略图；下载或大图正占用相机时交给它们收尾再恢复。 */
    private void maybeUnpauseThumbs() {
        ui.post(new Runnable() {
            @Override public void run() {
                if (closed || busy || refreshCancelled) return;
                if (gallery != null && !gallery.hasDetail()) gallery.setThumbPaused(false);
            }
        });
    }

    private void refresh() {
        final LumixCam c = WifiPage.currentCam();
        cam = c;
        if (c == null) {
            gallery.view().setVisibility(View.GONE);
            emptyBox.setVisibility(View.VISIBLE);
            loadingBox.setVisibility(View.GONE);
            statusTv.setText("未连接相机");
            if (previewBar != null) previewBar.set("未选择照片", "相机未连接");
            return;
        }
        if (busy || refreshing) return;
        refreshing = true;
        refreshCancelled = false;
        // 不能先铺上次的缓存：一铺就会立刻给旧图排队拉缩略图，
        // 相机媒体接口一次只处理一个请求，refresh 自己的 gallery/info 反而被挤成
        // 403/401。这里先把网格清空，等第一批结果回来再铺。
        try { gallery.setFiles(new java.util.ArrayList<CamFile>()); } catch (Throwable ignored) { }
        gallery.view().setVisibility(View.INVISIBLE);
        emptyBox.setVisibility(View.GONE);
        loadingBox.setVisibility(View.VISIBLE);
        statusTv.setText("正在读取相机…");
        if (previewBar != null) previewBar.set("正在读取相机图库…", "");
        loader.execute(new Runnable() {
            @Override public void run() {
                try {
                    final boolean isLab = c.lab;
                    final int QUICK = 80;
                    List<CamFile> quick = null;
                    boolean needFull = false;
                    try {
                        // 第一步先取最新的一批（Lab 只读 1~2 页），网格尽快出来；
                        // 剩余的在后台继续读：可以取消，下载也不用排在 40 页全量扫描后面。
                        quick = isLab ? c.listAll(QUICK) : c.listAll(2000);
                        if (refreshCancelled || closed) return;
                        needFull = isLab && quick != null && !quick.isEmpty()
                                && (quick.size() >= QUICK || c.lastListPartial());
                        final boolean pauseThumbs = needFull;
                        final List<CamFile> show = quick;
                        cachedList = show;
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (closed || refreshCancelled) return;
                                gallery.setCam(c);
                                // 全量还在后台扫时先暂停缩略图：相机一次只接一个请求，
                                // 避免几十张缩略图把 gallery/info 挤成 403；网格先出文件名/时间。
                                if (pauseThumbs) gallery.setThumbPaused(true);
                                gallery.setFiles(show);
                                gallery.view().setVisibility(View.VISIBLE);
                                gallery.scrollToTop();
                                emptyBox.setVisibility(View.GONE);
                                loadingBox.setVisibility(View.GONE);
                                int n = show == null ? 0 : show.size();
                                statusTv.setText(n + " 张 · " + (c.model == null ? "" : c.model)
                                        + " · 退出相册后自动恢复拍摄");
                                if (previewBar != null) previewBar.set("未选择照片", "共 " + n + " 张");
                                if (!pauseThumbs) maybeUnpauseThumbs();
                            }
                        });
                    } catch (Throwable t) {
                        if (refreshCancelled || closed) return;
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (closed) return;
                                loadingBox.setVisibility(View.GONE);
                                gallery.view().setVisibility(View.VISIBLE);
                                statusTv.setText("读取失败：" + t.getMessage() + "（回相机页检查连接）");
                                if (previewBar != null) previewBar.set("读取失败", "");
                            }
                        });
                        return;
                    }
                    if (!needFull) return;
                    // 第二步：继续读全量（上限 2000），期间不占 busy，用户可以立刻勾选 / 下载
                    List<CamFile> full = null;
                    try {
                        full = c.listAll(2000);
                    } catch (Throwable t) {
                        Diag.log("wifi", "图库全量读取失败（保留前 "
                                + (quick == null ? 0 : quick.size()) + " 张）：" + t.getMessage());
                    }
                    if (refreshCancelled || closed || full == null || full.isEmpty()) {
                        maybeUnpauseThumbs();
                        return;
                    }
                    List<CamFile> merged = full;
                    if (c.lastListPartial() && quick != null && !quick.isEmpty()) {
                        // 半途超时：full 可能只覆盖较早的一段，把先拿到的最新一批并回来
                        merged = new java.util.ArrayList<CamFile>(quick);
                        java.util.Set<String> ids = new java.util.HashSet<String>();
                        for (CamFile f : quick) if (f != null) ids.add(f.id);
                        for (CamFile f : full) if (f != null && ids.add(f.id)) merged.add(f);
                    }
                    if (quick != null && merged.size() <= quick.size()) {
                        maybeUnpauseThumbs();
                        return;
                    }
                    cachedList = merged;
                    final List<CamFile> showFull = merged;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (closed || refreshCancelled) return;
                            gallery.updateFiles(showFull);
                            int n = showFull.size();
                            statusTv.setText(n + " 张 · " + (c.model == null ? "" : c.model)
                                    + " · 退出相册后自动恢复拍摄");
                            if (previewBar != null) previewBar.set("未选择照片", "共 " + n + " 张");
                            if (!busy && !gallery.hasDetail()) gallery.setThumbPaused(false);
                        }
                    });
                } finally {
                    refreshing = false;
                }
            }
        });
    }

    // ---------------- 下载 ----------------

    /** 下载格式（分段控件选中后调用）：记住设置，并让筛选跟着格式走。 */
    private void setFormat(int fmt) {
        if (fmt < 0 || fmt > FMT_VIDEO || fmt == dlFormat) return;
        dlFormat = fmt;
        try {
            a.getSharedPreferences("lumix_hub_settings", Activity.MODE_PRIVATE)
                    .edit().putInt("download_format", fmt).apply();
        } catch (Throwable ignored) { }
        // 相机可能把 JPG / RAW 拆成两条（Lab 线就是这样）：筛选跟着格式走，
        // 免得用户按 RAW 格式却选中一排 JPG 条目，最后一堆「跳过」。
        if (gallery != null) {
            gallery.setFilter(filterForFormat(fmt));
        }
    }

    /** 存储卡槽：机身只有 1~2 个卡槽，具体可用的由相机决定。 */
    private void pickSlot() {
        if (cam == null) { UiDialog.snack(a, "相机未连接"); return; }
        final String[] slots = new String[]{"SSD（单卡槽机身）", "SD1（卡槽 1）", "SD2（卡槽 2）"};
        final String[] codes = new String[]{"SSD", "SD1", "SD2"};
        UiDialog.sheet(a, "选择存储卡槽", slots, null, new UiDialog.OnPick() {
            @Override public void onPicked(int index) {
                if (index < 0 || index >= codes.length) return;
                cam.setSdSlot(codes[index]);
                refresh();
            }
        });
    }

    /** 打开现有的 HDR 手动合成页（可选预选一张照片）。 */
    private void openHdrManual(String focusPath) {
        try {
            com.fish.HdrPage.openManual(a, focusPath);
            Diag.log("dl", "打开手动合成 focus=" + focusPath);
        } catch (Throwable t) {
            UiDialog.snack(a, "打不开手动合成：" + t.getMessage());
        }
    }

    /** 批量下载完成后：JPG 够两张就提示「直接按包围曝光自动合成」（不跳页）。 */
    private void askSynthesis(final java.util.List<String> jpgPaths) {
        if (jpgPaths == null) return;
        // 同一张照片的 JPG+RAW 只算一张（合成侧也会按同名去重）
        java.util.Set<String> bases = new java.util.HashSet<>();
        for (String p : jpgPaths) {
            String n = new File(p).getName();
            int dot = n.lastIndexOf('.');
            bases.add((dot > 0 ? n.substring(0, dot) : n).toLowerCase());
        }
        if (bases.size() < 2) return;
        final java.util.List<String> paths = new java.util.ArrayList<>(jpgPaths);
        ui.post(new Runnable() {
            @Override public void run() {
                if (closed) return;
                UiDialog.confirm(a, "下载完成",
                        "已下载 " + paths.size()
                                + " 个文件（含 JPG / RAW）。要现在按包围曝光自动分组，直接合成 HDR 吗？（不出这个界面）",
                        "直接合成", new Runnable() {
                            @Override public void run() { com.fish.HdrPage.openAndMerge(a, paths); }
                        },
                        "稍后", null);
            }
        });
    }

    private void downloadSelected(List<CamFile> list) {
        if (!hasAllFiles()) { needPerm(); return; }
        if (list == null || list.isEmpty() || busy) return;
        busy = true;
        currentBatch = list;
        if (previewBar != null) {
            CamFile first = list.get(0);
            long total = 0;
            for (CamFile f : list) {
                if (f != null) total += Math.max(0L, f.size);
            }
            if (first != null) {
                String meta = list.size() > 1
                        ? ("已选 " + list.size() + " 张"
                            + (total > 0 ? " · " + PhotoPicker.PickerKit.sizeText(total) : ""))
                        : PhotoPicker.PickerKit.sizeText(first.size);
                previewBar.set(first.name, meta);
            }
        }
        batchTotal = list.size();
        batchIndex = 0;
        overallFloor = 0;
        overallPct = 0;
        batchDoneBytes = 0;
        batchTotalBytes = -1;
        batchCancelled = false;
        ui.post(new Runnable() {
            @Override public void run() {
                cancelBatchTv.setText("取消");
                cancelBatchTv.setEnabled(true);
                cancelBatchTv.setVisibility(View.VISIBLE);
            }
        });
        worker.execute(new Runnable() {
            @Override public void run() {
                final int fmt = dlFormat;   // 0 JPG / 1 RAW / 2 两者
                int ok = 0, fail = 0, skip = 0, jpgDone = 0, videoDone = 0;
                int cancelledAt = 0;
                final java.util.List<String> jpgPaths = new java.util.ArrayList<>();
                final java.util.List<String> allPaths = new java.util.ArrayList<>();
                final java.util.List<String> failures = new java.util.ArrayList<>();
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        progressBox.setVisibility(View.VISIBLE);
                        progressBar.setIndeterminate(true);
                        progressTv.setText("准备下载…");
                    }
                });
                stopBackgroundRefresh();
                Diag.log("dl", "相机文件批量下载开始：选中 " + batchTotal + " 项 · 格式=" + fmt);
                // 整批的字节总量：每个文件的通道大小都提前知道，整批进度才按字节加权
                long batchPlan = 0;
                boolean batchBytesKnown = true;
                for (int i = 0; i < batchTotal; i++) {
                    CamFile pf = currentBatch.get(i);
                    if (pf == null) continue;
                    if (pf.video) {
                        // 视频只有一个原片通道，始终按视频原文件大小计入整批字节
                        if (pf.originalUrl == null) continue;
                        long pvp = plannedSize(pf, false);
                        if (pvp <= 0) { batchBytesKnown = false; break; }
                        batchPlan += pvp;
                        continue;
                    }
                    if (fmt == FMT_VIDEO) continue;   // 视频格式不处理照片
                    boolean pj = pf.originalUrl != null && fmt != 1;
                    boolean pr = pf.rawUrl != null && fmt != 0;
                    if (!pj && !pr) continue;
                    long pjp = pj ? plannedSize(pf, false) : 0;
                    long prp = pr ? plannedSize(pf, true) : 0;
                    // ★ 只检查「被请求的通道」：没选的通道大小天然是 0，
                    //   不能把它当成「大小未知」，否则默认的只下 JPG 永远走不到字节加权。
                    if ((pj && pjp <= 0) || (pr && prp <= 0)) { batchBytesKnown = false; break; }
                    batchPlan += Math.max(0L, pjp) + Math.max(0L, prp);
                }
                batchTotalBytes = batchBytesKnown ? batchPlan : -1;
                batchDoneBytes = 0;
                overallPct = 0;
                for (int i = 0; i < batchTotal; i++) {
                    if (batchCancelled) {
                        cancelledAt = i;
                        Diag.log("dl", "批量下载已取消：处理到 " + i + "/" + batchTotal);
                        break;
                    }
                    batchIndex = i + 1;
                    CamFile f = currentBatch.get(i);
                    if (f == null) { skip++; continue; }
                    boolean isVideo = f.video;
                    // 视频：用户手动勾选就下载原片，不受照片的 JPG/RAW 格式限制；
                    // 自动传输通道仍会在别处跳过视频，这里只是手动相册的下载。
                    boolean wantVideo = isVideo && f.originalUrl != null;
                    boolean wantJpg = !isVideo && f.originalUrl != null && fmt != 1 && fmt != FMT_VIDEO;
                    boolean wantRaw = !isVideo && f.rawUrl != null && fmt != 0 && fmt != FMT_VIDEO;
                    channelTotal = ((wantJpg || wantVideo) ? 1 : 0) + (wantRaw ? 1 : 0);
                    channelDone = 0;
                    // ★ 当前文件的字节记账：两个通道的大小都提前知道才按字节加权，
                    //   否则退回按通道/文件数精确计（都不会回退，也不会提前 100%）。
                    chanBaseDone = 0;
                    chanDone = 0;
                    chanTotal = 0;
                    fileDoneBytes = 0;
                    fileFraction = 0;
                    progressKnown = false;
                    long jpgPlan = (wantJpg || wantVideo) ? plannedSize(f, false) : -1;
                    long rawPlan = wantRaw ? plannedSize(f, true) : -1;
                    fileByteMode = (!(wantJpg || wantVideo) || jpgPlan > 0) && (!wantRaw || rawPlan > 0);
                    fileTotalBytes = fileByteMode
                            ? (jpgPlan > 0 ? jpgPlan : 0) + (rawPlan > 0 ? rawPlan : 0)
                            : -1;
                    // 整批进度的下限：不能比已经走过的还低
                    if (batchTotalBytes > 0) {
                        overallFloor = Math.max(overallFloor,
                                (int) (batchDoneBytes * 100L / batchTotalBytes));
                    } else {
                        overallFloor = Math.max(overallFloor,
                                (int) ((batchIndex - 1) * 100L / Math.max(1, batchTotal)));
                    }
                    if (!wantJpg && !wantRaw && !wantVideo) {
                        skip++;
                        Diag.log("dl", "跳过 " + f.name + "（没有所选格式的通道）");
                        continue;
                    }
                    boolean got = false;
                    String err = null;
                    if (wantVideo) {
                        try {
                            startProgress("[视频] " + f.name);
                            Diag.log("dl", "相机文件 " + batchIndex + "/" + batchTotal
                                    + " → " + f.name + "（视频通道）");
                            File savedVid = cam.download(f, false, LumixCam.defaultDir(), new LumixCam.Progress() {
                                @Override public void on(long done, long total) { updateProgress(done, total); }
                            });
                            got = true;
                            videoDone++;
                            Diag.log("dl", "完成视频 " + f.name
                                    + (savedVid == null ? "" : " " + savedVid.length() + "B"));
                        } catch (Throwable t) {
                            Diag.log("dl", "视频失败 " + f.name + "：" + t.getMessage());
                            final String em = t.getMessage();
                            err = "视频 " + (em == null ? t.toString() : em);
                            ui.post(new Runnable() {
                                @Override public void run() { statusTv.setText("视频下载失败：" + em); }
                            });
                        }
                        chanBaseDone += chanDone;
                        fileDoneBytes = chanBaseDone;
                        channelDone++;
                    }
                    if (wantJpg) {
                        try {
                            startProgress("[JPG] " + f.name);
                            Diag.log("dl", "相机文件 " + batchIndex + "/" + batchTotal
                                    + " → " + f.name + "（JPG 通道）");
                            File savedJpg = cam.download(f, false, LumixCam.defaultDir(), new LumixCam.Progress() {
                                @Override public void on(long done, long total) { updateProgress(done, total); }
                            });
                            got = true;
                            jpgDone++;
                            if (savedJpg == null) savedJpg = new File(LumixCam.defaultDir(), f.name);
                            jpgPaths.add(savedJpg.getAbsolutePath());
                            allPaths.add(savedJpg.getAbsolutePath());
                            Diag.log("dl", "完成 " + f.name);
                        } catch (Throwable t) {
                            Diag.log("dl", "JPG 失败 " + f.name + "：" + t.getMessage());
                            final String em = t.getMessage();
                            err = "JPG " + (em == null ? t.toString() : em);
                            ui.post(new Runnable() {
                                @Override public void run() { statusTv.setText("JPG 下载失败：" + em); }
                            });
                        }
                    }
                    if (wantJpg) {
                        // JPG 通道结束：字节并进「已完成的通道」，切到 RAW 时进度不回退
                        chanBaseDone += chanDone;
                        fileDoneBytes = chanBaseDone;
                        channelDone++;
                    }
                    if (wantRaw) {
                        try {
                            startProgress("[RAW] " + f.name);
                            Diag.log("dl", "相机文件 " + batchIndex + "/" + batchTotal
                                    + " → " + f.name + "（RAW 通道）");
                            File savedRaw = cam.download(f, true, LumixCam.defaultDir(), new LumixCam.Progress() {
                                @Override public void on(long done, long total) { updateProgress(done, total); }
                            });
                            got = true;
                            if (savedRaw != null) allPaths.add(savedRaw.getAbsolutePath());
                            Diag.log("dl", "完成 RAW " + f.name);
                        } catch (Throwable t) {
                            Diag.log("dl", "RAW 失败 " + f.name + "：" + t.getMessage());
                            final String em = t.getMessage();
                            err = (err == null ? "" : err + "；") + "RAW "
                                    + (em == null ? t.toString() : em);
                            ui.post(new Runnable() {
                                @Override public void run() { statusTv.setText("RAW 下载失败：" + em); }
                            });
                        }
                        chanBaseDone += chanDone;
                        fileDoneBytes = chanBaseDone;
                        channelDone++;
                    }
                    // 这个文件实际拿到的字节并进整批账
                    if (batchTotalBytes > 0) batchDoneBytes += fileDoneBytes;
                    if (got) ok++;
                    else {
                        fail++;
                        failures.add(f.name + "：" + (err == null ? "没有可用通道" : err));
                    }
                }
                String msg = "批量完成：成功 " + ok + " 个"
                        + (videoDone > 0 ? "（视频 " + videoDone + " 个）" : "")
                        + (fail > 0 ? " · 失败 " + fail : "")
                        + (skip > 0 ? " · 跳过 " + skip : "")
                        + (cancelledAt > 0 ? " · 已取消（停在第 " + cancelledAt + " 项）" : "");
                Diag.log("dl", msg + "（共 " + batchTotal + " 项，JPG " + jpgDone + " 张，视频 " + videoDone + " 个）");
                finishProgress(msg);
                busy = false;
                if (!failures.isEmpty()) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (closed) return;
                            StringBuilder sb = new StringBuilder();
                            int n = Math.min(20, failures.size());
                            for (int k = 0; k < n; k++) sb.append("· ").append(failures.get(k)).append('\n');
                            if (failures.size() > n) sb.append("…还有 ").append(failures.size() - n).append(" 个");
                            UiDialog.info(a, "有 " + failures.size() + " 个没下载成功", sb.toString());
                        }
                    });
                }
                if (allPaths.isEmpty() && jpgPaths.isEmpty()) {
                    // 这批只有视频：不触发 HDR / 美颜，只提示落盘位置
                    if (videoDone > 0) {
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (closed) return;
                                UiDialog.snack(a, "视频已保存到 Pictures/LumixHub");
                            }
                        });
                    }
                    return;
                }
                boolean autoMerge = false;
                try { autoMerge = new com.fish.lumixhdr.HdrState(a).getAutoMerge(); } catch (Throwable ignored) { }
                if (autoMerge) {
                    // 开着自动合成：这批落盘后直接让 HdrBoot 按「当天」自动合成，不再弹窗问
                    try { com.fish.lumixhdr.HdrBoot.requestScan(a); } catch (Throwable ignored) { }
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (closed) return;
                            UiDialog.snack(a, "已交给后台自动合成（只处理今天拍的组）");
                        }
                    });
                } else {
                    askSynthesis(allPaths);
                }
                // 导入了一批照片 → 直接把这批 JPG 入队，后台批量美颜（开关关着就什么都不做）。
                // 自动合成开着时晚 6 秒再入队，让 HDR 先跑；美颜队列本身遇到合成会让路。
                final java.util.List<String> beautyPaths = new java.util.ArrayList<>(jpgPaths);
                Runnable beautyStart = new Runnable() {
                    @Override public void run() {
                        try { com.fish.lumixhdr.BeautyAuto.enqueuePaths(a, beautyPaths); } catch (Throwable ignored) { }
                    }
                };
                if (autoMerge) ui.postDelayed(beautyStart, 6000); else ui.post(beautyStart);
            }
        });
    }

    /**
     * 「合成所选」：把勾中的照片先下到本地（优先 RAW，失败退回 JPG），
     * 然后直接进 HDR 合成，不再让用户进选片弹窗重选一遍。
     */
    private void composeSelected(final List<CamFile> list) {
        if (!hasAllFiles()) { needPerm(); return; }
        if (list == null || list.size() < 2 || busy) return;
        busy = true;
        batchTotal = list.size();
        if (previewBar != null && list.get(0) != null) {
            previewBar.set(list.get(0).name, "已选 " + list.size() + " 张 · 准备合成");
        }
        batchIndex = 0;
        overallFloor = 0;
        overallPct = 0;
        batchDoneBytes = 0;
        batchTotalBytes = -1;
        batchCancelled = false;
        worker.execute(new Runnable() {
            @Override public void run() {
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        progressBox.setVisibility(View.VISIBLE);
                        progressBar.setIndeterminate(true);
                        progressTv.setText("准备合成…");
                    }
                });
                stopBackgroundRefresh();
                final java.util.List<String> paths = new java.util.ArrayList<>();
                final java.util.List<String> failures = new java.util.ArrayList<>();
                int i = 0;
                for (CamFile f : list) {
                    i++;
                    batchIndex = i;
                    if (f.video) {
                        failures.add(f.name + "：视频不参与 HDR 合成");
                        continue;
                    }
                    boolean raw = f.rawUrl != null; // 合成优先 RAW
                    channelTotal = 1;
                    channelDone = 0;
                    // 单通道文件：按通道精确计即可（大小未知时进度条照样是 0..100）
                    chanBaseDone = 0;
                    chanDone = 0;
                    chanTotal = 0;
                    fileDoneBytes = 0;
                    fileFraction = 0;
                    progressKnown = false;
                    fileByteMode = false;
                    fileTotalBytes = -1;
                    File out = null;
                    String err = null;
                    startProgress(f.name);
                    try {
                        // ★ 先复用本地：已经下过就直接用，不再依赖相机当前是否还能连上。
                        out = LumixCam.localFileFor(f, raw);
                        if (out == null && raw) out = LumixCam.localFileFor(f, false);
                        if (out != null) {
                            updateProgress(1, 1);
                            Diag.log("dl", "合成所选：本地已存在，直接复用 " + out.getAbsolutePath());
                        } else if (cam == null) {
                            err = "相机未连接，且本机没有这张照片";
                        } else {
                            Diag.log("dl", "合成所选：下载 " + f.name + (raw ? "（RAW 优先）" : "（JPG）"));
                            File saved = cam.download(f, raw, LumixCam.defaultDir(), new LumixCam.Progress() {
                                @Override public void on(long done, long total) { updateProgress(done, total); }
                            });
                            out = saved;
                        }
                    } catch (Throwable t) {
                        err = t.getMessage();
                        Diag.log("dl", "合成所选 RAW 失败：" + f.name + " " + err);
                        if (raw && f.originalUrl != null) {
                            try {
                                File saved = cam.download(f, false, LumixCam.defaultDir(), new LumixCam.Progress() {
                                    @Override public void on(long done, long total) { updateProgress(done, total); }
                                });
                                out = saved;
                            } catch (Throwable t2) {
                                err = (err == null ? "" : err + "；") + "JPG " + t2.getMessage();
                                Diag.log("dl", "合成所选 JPG 也失败：" + f.name + " " + t2.getMessage());
                            }
                        }
                    }
                    if (out == null || !out.isFile() || out.length() <= 0) {
                        failures.add(f.name + "：" + (err == null ? "没有落地文件" : err));
                    } else {
                        paths.add(out.getAbsolutePath());
                    }
                }
                final int n = paths.size();
                finishProgress(n >= 2 ? "已准备 " + n + " 张 · 开始合成…"
                        : "只准备到 " + n + " 张");
                busy = false;
                Diag.log("dl", "合成所选：落地 " + n + "/" + list.size() + " 张 → HdrPage.openAndMerge");
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        if (n < 2) {
                            StringBuilder sb = new StringBuilder();
                            sb.append("选中 ").append(list.size()).append(" 张，成功落地 ").append(n).append(" 张。\n");
                            sb.append("常见原因：相机 HTTP 连接已断、RAW 通道不可用、照片还没下载到本机。\n");
                            int k = 0;
                            for (String s : failures) {
                                if (k++ >= 8) { sb.append("…\n"); break; }
                                sb.append("· ").append(s).append('\n');
                            }
                            UiDialog.info(a, "没有足够的可用照片", sb.toString());
                            return;
                        }
                        try { com.fish.HdrPage.openAndMerge(a, paths); }
                        catch (Throwable t) { UiDialog.snack(a, "打不开合成页：" + t); }
                    }
                });
            }
        });
    }

    private List<CamFile> currentBatch;
    private TextView cancelBatchTv;
    /** 批量下载点过取消：当前文件下完就停，不再开下一张 */
    private volatile boolean batchCancelled;

    private void download(final CamFile f, final boolean raw) {
        if (!hasAllFiles()) { needPerm(); return; }
        if (f == null || busy) return;
        busy = true;
        batchTotal = 1;
        batchIndex = 1;
        overallFloor = 0;
        overallPct = 0;
        batchDoneBytes = 0;
        batchTotalBytes = -1;
        channelTotal = 1;
        channelDone = 0;
        chanBaseDone = 0;
        chanDone = 0;
        chanTotal = 0;
        fileDoneBytes = 0;
        fileFraction = 0;
        progressKnown = false;
        long plan = plannedSize(f, raw);
        if (previewBar != null) {
            previewBar.set(f.name, PhotoPicker.PickerKit.sizeText(plan > 0 ? plan : f.size)
                    + (raw ? " · RAW" : (f.video ? " · 视频" : " · JPG")));
        }
        fileByteMode = plan > 0;
        fileTotalBytes = plan > 0 ? plan : -1;
        worker.execute(new Runnable() {
            @Override public void run() {
                startProgress((f.video ? "[视频] " : "") + f.name);
                stopBackgroundRefresh();
                try {
                    File saved = cam.download(f, raw, LumixCam.defaultDir(), new LumixCam.Progress() {
                        @Override public void on(long done, long total) { updateProgress(done, total); }
                    });
                    finishProgress("完成：" + f.name);
                    if (f.video) {
                        // 视频只做手动传输：不触发 HDR 自动扫描，也不进美颜队列
                        ui.post(new Runnable() {
                            @Override public void run() {
                                if (!closed) UiDialog.snack(a, "视频已保存到 Pictures/LumixHub");
                            }
                        });
                    } else {
                        // 单张落盘也让 HdrBoot 检查一次（组凑齐时自动合成 / 手动提示）
                        try { com.fish.lumixhdr.HdrBoot.requestScan(a); } catch (Throwable ignored) { }
                        // 单张也是「导入」，直接入队批量美颜（开关关着就什么都不做）
                        if (!raw) {
                            if (saved == null) saved = new File(LumixCam.defaultDir(), f.name);
                            java.util.List<String> one = new java.util.ArrayList<>();
                            one.add(saved.getAbsolutePath());
                            try { com.fish.lumixhdr.BeautyAuto.enqueuePaths(a, one); } catch (Throwable ignored) { }
                        }
                    }
                } catch (Throwable t) {
                    finishProgress("失败：" + t.getMessage());
                } finally {
                    busy = false;
                }
            }
        });
    }

    private void startProgress(String name) {
        // 下载时暂停网格缩略图：相机媒体接口一次只接一个请求，别再让几十张缩略图抢通道
        if (gallery != null) { try { gallery.setThumbPaused(true); } catch (Throwable ignored) { } }
        ui.post(new Runnable() {
            @Override public void run() {
                try { a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); }
                catch (Throwable ignored) { }
            }
        });
        currentName = name == null ? "" : name;
        speedLastBytes = 0;
        speedLastAt = System.currentTimeMillis();
        speedAvg = 0;
        lastProgressUiAt = 0;
        // 新通道从零开始；同一个文件里已下完的通道字节留在 chanBaseDone 里
        chanDone = 0;
        chanTotal = 0;
        speedDone = fileDoneBytes;
        speedTotal = fileTotalBytes;
        // 整批进度的下限：不能比已经走过的还低
        if (batchTotal > 0 && batchIndex > 0) {
            int floor = batchTotalBytes > 0
                    ? (int) (batchDoneBytes * 100L / batchTotalBytes)
                    : (int) ((batchIndex - 1) * 100L / batchTotal);
            overallFloor = Math.max(overallFloor, floor);
        }
        ui.post(new Runnable() {
            @Override public void run() {
                progressBox.setVisibility(View.VISIBLE);
                if (progressKnown) {
                    // 换通道时不回退：直接显示这个文件已经走到哪
                    progressBar.setIndeterminate(false);
                    progressBar.setProgress(filePct());
                } else {
                    progressBar.setIndeterminate(true);
                    progressBar.setProgress(0);
                }
                progressTv.setText(currentName + "\n准备中…");
                if (batchTotal > 1) {
                    totalBox.setVisibility(View.VISIBLE);
                    int overall = overallPct;
                    if (overall < 0) overall = 0;
                    if (overall > 100) overall = 100;
                    totalTv.setText("整批进度 " + batchIndex + "/" + batchTotal
                            + " · " + overall + "%");
                    totalBar.setProgress(overall);
                } else {
                    totalBox.setVisibility(View.GONE);
                }
            }
        });
    }

    private final Runnable progressRender = new Runnable() {
        @Override public void run() {
            if (closed || progressBox == null) return;
            long done = speedDone;
            long total = speedTotal;
            // 当前文件的完成度（按这个文件的实际字节算，JPG+RAW 也不会提前 100%）
            int pct = progressKnown ? filePct() : -1;
            String size = total > 0
                    ? String.format(Locale.US, "%.1f / %.1f MB",
                        done / 1048576.0, total / 1048576.0)
                    : String.format(Locale.US, "已下载 %.1f MB", done / 1048576.0);
            // speedAvg 内部记的是「字节/秒」，这里才换算成 MB/s
            String speed = speedAvg > 0
                    ? String.format(Locale.US, "%.1f MB/s", speedAvg / 1048576.0)
                    : "测速中…";
            progressBox.setVisibility(View.VISIBLE);
            progressBar.setIndeterminate(pct < 0);
            if (pct >= 0) progressBar.setProgress(pct);
            progressTv.setText(currentName + "\n" + size + " · " + speed);
            if (batchTotal > 1) {
                // 整批百分比由 worker 算好（单调不回退），这里条和字用同一个数
                int overall = overallPct;
                if (overall < 0) overall = 0;
                if (overall > 100) overall = 100;
                totalBox.setVisibility(View.VISIBLE);
                totalTv.setText("整批进度 " + batchIndex + "/" + batchTotal + " · " + overall + "%");
                totalBar.setProgress(overall);
            } else {
                totalBox.setVisibility(View.GONE);
            }
        }
    };

    private void updateProgress(long done, long total) {
        long now = System.currentTimeMillis();
        // 当前文件已收字节（跨通道累加）：速度采样与进度都用它，
        // 这样 JPG→RAW 换通道时 done 归零也不会把速度打回「测速中…」。
        long fileBytes = chanBaseDone + (done > 0 ? done : 0);
        // ---- 速度：内部一律记「字节/秒」，显示时才换算成 MB/s ----
        if (speedLastAt == 0 || fileBytes < speedLastBytes) {
            speedLastBytes = fileBytes;
            speedLastAt = now;
            speedAvg = 0;
        } else {
            long dt = now - speedLastAt;
            if (dt >= 180 && dt > 0) {
                double inst = (fileBytes - speedLastBytes) * 1000.0 / dt;   // 字节/秒
                // 防御：dt 异常、NaN / Infinity、离谱值（> 2000 MB/s）都不写进平均值，
                // 否则一次抖动就会把界面刷成「几百万 MB/s」。
                if (inst >= 0 && !Double.isNaN(inst) && !Double.isInfinite(inst)
                        && inst <= MAX_SPEED_BPS) {
                    speedAvg = speedAvg <= 0 ? inst : speedAvg * 0.65 + inst * 0.35;
                }
                speedLastBytes = fileBytes;
                speedLastAt = now;
            }
        }
        // ---- 字节记账：当前文件（多通道按实际字节）+ 整批 ----
        chanDone = done > 0 ? done : 0;
        if (total > 0) chanTotal = total;
        fileDoneBytes = fileBytes;
        if (fileByteMode && fileTotalBytes > 0) {
            // 通道大小都提前知道：按这个文件的实际字节算，换通道也不回退
            double f = fileDoneBytes / (double) fileTotalBytes;
            fileFraction = Math.max(fileFraction, Math.min(1.0, f));
        } else {
            // 大小算不出来：按通道精确计（已完成通道数 + 当前通道的完成度）
            double cf = chanTotal > 0 ? Math.min(1.0, chanDone / (double) chanTotal) : 0.0;
            double f = (channelDone + cf) / (double) Math.max(1, channelTotal);
            fileFraction = Math.max(fileFraction, Math.min(1.0, f));
        }
        progressKnown = true;
        speedDone = fileDoneBytes;
        speedTotal = fileTotalBytes > 0 ? fileTotalBytes : (channelTotal <= 1 ? chanTotal : -1);
        updateOverall();
        // 相机每 64KB 就回调一次；UI 只按 ~8Hz 刷新，避免进度条自己把主线程拖慢
        if (now - lastProgressUiAt >= 120 || (total > 0 && done >= total)) {
            lastProgressUiAt = now;
            ui.removeCallbacks(progressRender);
            ui.post(progressRender);
        }
    }

    /** 当前文件的完成百分比（0..100）。 */
    private int filePct() {
        int pct = (int) Math.round(fileFraction * 100.0);
        if (pct < 0) pct = 0;
        if (pct > 100) pct = 100;
        return pct;
    }

    /**
     * 整批百分比：优先按字节加权（整批每个文件的通道大小都提前知道才用），
     * 算不出来就按文件数精确计。两种算法都只会往前走，不会回退。
     */
    private void updateOverall() {
        double frac;
        if (batchTotalBytes > 0) {
            frac = (batchDoneBytes + fileDoneBytes) / (double) batchTotalBytes;
        } else {
            frac = (batchIndex - 1 + fileFraction) / (double) Math.max(1, batchTotal);
        }
        int pct = (int) Math.floor(frac * 100.0);
        if (pct < 0) pct = 0;
        if (pct > 100) pct = 100;
        if (pct < overallFloor) pct = overallFloor;
        if (pct > overallPct) overallPct = pct;   // 单调不减
    }

    /**
     * 通道的「计划大小」：Lab 地址里带大小；JPG 还能用相机给的 f.size。
     * 拿不到就返回 -1（这个文件退回按通道计数，不做字节加权）。
     */
    private static long plannedSize(CamFile f, boolean raw) {
        if (f == null) return -1;
        String url = raw ? f.rawUrl : f.originalUrl;
        if (url != null && url.startsWith("labfull:")) {
            int i = url.lastIndexOf(':');
            if (i > 0 && i + 1 < url.length()) {
                try {
                    long v = Long.parseLong(url.substring(i + 1).trim());
                    if (v > 0) return v;
                } catch (Throwable ignored) { }
            }
        }
        if (!raw && f.size > 0) return f.size;
        return -1;
    }

    private void finishProgress(final String msg) {
        if (gallery != null) { try { gallery.setThumbPaused(false); } catch (Throwable ignored) { } }
        ui.removeCallbacks(progressRender);
        ui.post(new Runnable() {
            @Override public void run() {
                if (closed) return;
                cancelBatchTv.setVisibility(View.GONE);
                cancelBatchTv.setEnabled(true);
                progressBar.setIndeterminate(false);
                progressBar.setProgress(100);
                // speedAvg 内部记的是「字节/秒」，这里才换算成 MB/s
                String avg = speedAvg > 0
                        ? String.format(Locale.US, "\n平均 %.1f MB/s", speedAvg / 1048576.0) : "";
                progressTv.setText(msg + avg);
                if (batchTotal > 1) {
                    int doneItems = Math.min(batchTotal, Math.max(1, batchIndex));
                    // 整批百分比与进度条用同一个数。整批正常跑完必须拉满 100%：
                    // 字节加权的分母是「计划字节」，有失败项或实收字节对不上时会停在 94% 这种地方。
                    // 用户取消时保留实际进度，不假装跑完。
                    int donePct = batchCancelled ? overallPct : 100;
                    if (donePct < 0) donePct = 0;
                    if (donePct > 100) donePct = 100;
                    totalBox.setVisibility(View.VISIBLE);
                    totalBar.setProgress(donePct);
                    totalTv.setText("整批进度 " + doneItems + "/" + batchTotal + " · " + donePct + "%");
                }
                ui.postDelayed(new Runnable() {
                    @Override public void run() { progressBox.setVisibility(View.GONE); }
                }, 2600);
                try { a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); }
                catch (Throwable ignored) { }
            }
        });
    }

    // ---------------- 权限 ----------------

    private boolean hasAllFiles() {
        return Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
    }

    private void needPerm() {
        if (permDialogShown) return;
        permDialogShown = true;
        try {
            UiDialog.confirm(a, "需要「所有文件访问」",
                    "保存相机原图要写入 Pictures/LumixHub。未授权会 EPERM，下载无法开始。",
                    "去授权", new Runnable() {
                        @Override public void run() { openAllFiles(); }
                    },
                    "取消", new Runnable() {
                        @Override public void run() { permDialogShown = false; }
                    });
        } catch (Throwable t) { permDialogShown = false; }
    }

    private void openAllFiles() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            i.setData(Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
        } catch (Throwable t) {
            try { a.startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); }
            catch (Throwable t2) { UiDialog.snack(a, "请到系统设置里手动授予"); }
        }
    }
}
