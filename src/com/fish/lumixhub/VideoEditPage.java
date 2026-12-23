package com.fish.lumixhub;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 视频「剪辑与调色」页 —— 剪映移动版式（竖屏优先，横屏同样可用）。
 *
 * <p>纵向结构：顶栏（返回 / 撤销 / 重做 / 帮助 / 导出）→ 一行状态 → 预览监视器（弹性高度）→
 * 预览控制行（播放 / 前帧 / 后帧 / 时间 / 缩放）→ 固定居中播放头的多轨时间线（主轨 + 轨道1/2/3… 每条可放多个片段 +
 * 每段音频独占一行，空轨有可点添加入口）→ 选中对象上下文操作条 → 底部工具标签（剪辑 / 轨道 / 音频 /
 * 转场 / 动画 / 画面 / 调节 / 导出）与面板。</p>
 *
 * <p>预览 CPU 合成与导出引擎共用 {@link VideoEditModel} / {@link VideoMotion} / {@link VideoAudioClip}
 * 的数学：主轨动画、叠加层动画、主轨边界转场（叠化 / 闪黑 / 闪白）、变宽还原、遮罩、调色与 LUT 都在
 * 同一套坐标里算。独立音频轨不参与实时预览出声，只交给导出引擎做真实混音。</p>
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
    /** 独立音频片段最短长度（微秒）。 */
    private static final long MIN_AUDIO_US = 100000L;
    private static final int STRIP_FRAMES = 8;

    /** 系统文件选择叠加片段（MainActivity.onActivityResult 转发）。 */
    private static final int REQ_OVERLAY = 0x7E01;
    /** 系统文件选择独立音频（与 REQ_OVERLAY / 其他页面请求码不冲突）。 */
    private static final int REQ_AUDIO = 0x7E02;

    // 底部面板
    private static final int PANE_CLIP = 0, PANE_PIP = 1, PANE_AUDIO = 2, PANE_TRANS = 3,
            PANE_ANIM = 4, PANE_PICTURE = 5, PANE_GRADE = 6, PANE_EXPORT = 7;
    private static final String[] PANE_NAMES = {"剪辑", "轨道", "音频", "转场", "动画", "画面", "调节", "导出"};

    private static final String HELP_TEXT =
            "【顶栏】返回、撤销、重做、导出。点「导出」切到输出设置，确认后点「开始导出」。\n\n"
            + "【预览】播放 / 前帧 / 后帧；开了轨道片段、遮罩、变宽、转场、动画或音频片段时走逐帧合成预览并混音播放（主轨原声与独立音频片段），"
            + "否则用实时播放器带主轨原声。预览右下角是当前 / 总时长。\n\n"
            + "【时间线】播放头固定在视口中点：轻点标尺或空白处播放头立即跳过去并居中；点选片段只选中、不移动播放头，拖片段 / 标尺 / 空白连续移动（空隙为黑场）；双指捏合缩放（1×–64×），双击标尺复位；轨道多时在空白处上下滑动。\n"
            + "· 主轨：底层 V1，片段自由摆放、不自动补位，允许空隙（黑场）；同一素材可多次使用（「复制片段」放到后面第一个空位，不推动其他片段）。点选高亮后拖片段中间改起点（不压前后片段、不推动其他轨道），拖两端手柄裁剪（至少 0.5 秒，需先选中再拖避免误裁；拖手柄时预览与时间读数实时跟随切点，松手或取消后回到播放头）。相邻片段首尾相接时，交界顶部显示转场小方块（「+」或 叠 / 黑 / 白），点它进入转场面板；有空隙的边界不能加转场。\n"
            + "· 轨道（叠加轨）：主轨上方从下到上依次是轨道1、轨道2、轨道3…，序号越大画面越靠上；每条轨道可放多个不重叠片段（自由摆放、不自动拉伸），选择器首项即「当前素材」，同素材可重复添加；按住片段上下拖可换轨（拖到最上方空轨新建，目标轨该时段被占用则保持原轨原位）；选中后拖两端改入出点。轨道片段原声静音不混音。\n"
            + "· 音频：每段独占一行，自由摆放 / 裁切；预览与导出都与主轨原声混音（按各段音量与淡入淡出）。空轨提示行可直接点按添加。\n"
            + "· 分割 / 删除：选中任意片段后，「分割」在播放头处把它切成两段（主轨每段至少 0.5 秒、轨道片段至少 0.2 秒、音频片段至少 0.1 秒），「删除当前段」删除选中的主轨 / 轨道 / 音频片段，「设为入点 / 设为出点」把选中片段的起止改到播放头。\n"
            + "· 吸附对齐：拖动或裁切主轨 / 轨道 / 音频片段时，起点或末尾靠近 0、播放头或其他片段起止点（约 10dp 内）会自动吸附并显示「对齐」线，拖两端手柄裁剪时同样吸附；手势被取消（如被双指缩放打断）会恢复手势前的位置与裁剪范围，且不算一次编辑。跨轨拖动时目标轨空闲才落下（琥珀色高亮与浮层），被占用则显示红色与「已占用」角标，松手保持原位。\n\n"
            + "【转场】主轨相邻片段边界：无 / 叠化 / 闪黑 / 闪白，时长 0.2–2.0 秒（受相邻两段长度限制，说明里显示实际生效时长）。"
            + "叠化在边界两侧各取一半窗口混合两段画面；闪黑 / 闪白只作用于主轨 V1 层，轨道片段不受影响。\n\n"
            + "【动画】入场 / 出场：淡入淡出、放大进入 / 缩小退出、左右上下滑入 / 滑出，0.2–3.0 秒；"
            + "作用于选中的主轨片段或选中的轨道片段。\n\n"
            + "【画面】变宽还原默认关闭；容器像素宽高比只给可点击的建议芯片，不会自动套用。"
            + "遮罩（线性渐变 / 椭圆 / 矩形）真实作用于该层 alpha，羽化 0 = 硬边；主轨与选中的轨道片段各自可设。\n\n"
            + "【调节】七项调色 → 风格 LUT；技术 LUT（V-Log / HLG）先还原再基础调色再套风格 LUT。RGB 曲线 / 三向色轮 / HSL 在各自弹层里应用。\n\n"
            + "【导出】分辨率 / H.264 或 H.265 / 帧率上限 / 码率 / 保留原声；代理剪辑可选 720p 代理。"
            + "导出写入 Pictures/LumixHub，原片不改动。";

    private final Activity a;
    private final File video;
    /** 预览 / 取帧 / 代理导出时实际解码的文件（平时原片，代理剪辑时是代理）。 */
    private File editFile;
    private boolean origBlocked;
    private int origLong;
    private boolean usingProxy;
    private File proxyFile;
    private LinearLayout proxyCard, proxyBox;
    private ProgressBar proxyBar;
    private TextView proxyPctTv, proxyStageTv, sizeHint;
    private volatile boolean proxying;
    private volatile VideoEditExport proxyJob;
    private volatile int proxyPct = -1;
    private volatile String proxyStage = "";
    private final Runnable onApplied;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean closed = false;

    private long durationUs;
    /** 主轨自由时间线：片段按绝对时间线起点自由摆放，允许空隙（黑场），不自动补位。 */
    private final VideoMainTimeline timeline = new VideoMainTimeline();
    /** 绝对时间线播放头（微秒，0..timeline.totalUs()）。 */
    private long playheadUs = 0L;
    /** 裁剪手势期间预览临时跟随的切点时间（-1 = 正常跟随播放头）；不改播放头 / 吸附目标，松手或取消即清掉。 */
    private long previewOverrideUs = -1L;
    /** 当前播放头所在主轨片段下标（空隙时为 -1）。 */
    private int active = -1;

    private Bitmap[] strip;
    private Bitmap frameBase;
    private long frameBaseUs = -1L;
    /** 主轨预览底图对应的取帧质量（长边像素）。 */
    private int frameBaseQ;

    private final VideoGrade.Params grade = new VideoGrade.Params();
    private EditorPage.LutData lut;
    private String lutName = "";
    private float lutStrength = 1f;
    private int sizeIdx = 0;
    private boolean withAudio = true;
    private boolean hevc, loaded, scrubbing, coarseFrame, originalSound;
    private long frameUs = 33333L;
    private int mbps, frameLimit;
    private StudioPlayer player;
    private TextView playButton, estimateView, technicalButton;
    private MediaScopes scopes;
    private boolean warnClips;
    private EditorPage.LutData technical;
    private String technicalName = "";
    private List<String> looks = new ArrayList<>();
    private final List<String> past = new ArrayList<String>(), future = new ArrayList<String>();
    private boolean restoring;
    private final Runnable draftWriter = () -> persistDraft();
    private final Map<String, EditorPage.LutData> lutCache = new HashMap<String, EditorPage.LutData>();

    // ---- 新剪映式布局容器与顶栏 / 面板控件 ----
    private LinearLayout pageCol, timelineDock, ctxRow, ovListBox, audioListBox, ctlRow, tabWrap, topBarRow;
    private FrameLayout panelBox;
    private ScrollView tlScroll;
    private HorizontalScrollView ctxScroll;
    private final View[] paneViews = new View[8];
    private final List<Ui.Chip> tabChips = new ArrayList<Ui.Chip>();
    private int pane = PANE_CLIP;
    private TextView titleTv, exportTopBtn, statusTv;
    private Ui.Dot statusDot;
    private FrameLayout pvBox;
    private ImageView previewIv;
    private TextView segTv, segDetailTv, monitorTime;
    private VideoEditUiTimeline bar;
    /** 拖动吸附对齐线时间（-1 = 无）；跨轨拖动时宿主算好的浮层落点供时间线绘制。 */
    private long snapGuideUs = -1L;
    private int overlayDragPreviewIdx = -1;
    private long overlayDragPreviewStartUs = -1L;
    private int overlayDragHintTrack = -1;
    private boolean overlayDragHintOk = false, overlayDragHintAligned = false;
    /** 手势开始时的撤销 / 重做栈备份：仅对已触发 onGestureStart() 的当前手势有效。 */
    private List<String> undoPastBak, undoFutureBak;
    private boolean undoBackupValid = false;
    /** 手势按下时的播放头时间：手势期间播放头与吸附目标保持固定，取消时恢复，仅在有效提交后按新总长夹紧。 */
    private long gesturePlayheadUs = 0L;
    private final List<Long> snapTargets = new ArrayList<Long>();
    private final VideoEditModel.Snap snapScratch = new VideoEditModel.Snap();
    private TextView exportBtn, cancelBtn;
    private Ui.Slider strengthSlider;
    private LinearLayout lutCard;
    private final List<Ui.Slider> gradeSliders = new ArrayList<Ui.Slider>();
    private final List<Ui.Chip> lutChips = new ArrayList<Ui.Chip>();
    private final List<Ui.Chip> sizeChips = new ArrayList<Ui.Chip>();

    // ---- 多轨 / 遮罩 / 变宽 / 转场 / 动画 / 音频（v87+） ----
    private float anamorphic = 1f;
    private final VideoEditModel.Mask v1Mask = new VideoEditModel.Mask();
    /** 轨道片段（主轨上方；按 track 分轨，同轨可放多个不重叠片段；列表顺序仅作稳定顺序，渲染按 track 从低到高）。 */
    private final List<VideoEditModel.Overlay> overlays = new ArrayList<VideoEditModel.Overlay>();
    /** 主轨片段边界转场：下标 i = clips[i] 与 clips[i+1] 之间，长度 = max(0, clips.size()-1)；有空隙的边界不生效。 */
    private final List<VideoMotion.Transition> transitions = new ArrayList<VideoMotion.Transition>();
    /** 独立音频轨片段（每个独占一行，自由摆放不自动拉伸）。 */
    private final List<VideoAudioClip> audioClips = new ArrayList<VideoAudioClip>();
    /** 当前选中对象：SEL_NONE / SEL_MAIN / SEL_OVERLAY / SEL_AUDIO / SEL_TRANSITION。 */
    private int selKind = VideoEditUiTimeline.SEL_NONE, selIndex = -1;
    /** 选中的轨道片段 / 音频 / 转场边界下标（-1 = 没有）。 */
    private int overlaySel = -1, audioSel = -1, transSel = -1;
    /** 遮罩 / 变宽还原的编辑对象：0 = 主轨 V1，1 = 选中的轨道片段。 */
    private int maskTarget = 0, anamTarget = 0;
    /** 容器像素宽高比探测结果（0 = 没探到）。 */
    private float detectedPasp;
    /** 主轨编码尺寸与旋转（预览画布 / 导出变宽 / 叠加矩阵用）。 */
    private int codedW, codedH, mainRotation;
    /** 轨道片段缩略图（按文件路径缓存）与预览图层帧缓存（path@us@q）。 */
    private final Map<String, Bitmap> overlayThumbs = new HashMap<String, Bitmap>();
    private final Map<String, Bitmap> layerFrames = new HashMap<String, Bitmap>();
    /** 预览主轨调色像素缓存（同一帧 + 同一调色参数不重复算）。 */
    private int[] gradedPx;
    private Bitmap gradedBase;
    private String gradedSig = "";
    /** 把模型值写回控件时置真：抑制控件回调再次改模型 / 记撤销。 */
    private boolean syncing;
    /** 逐帧合成回放（复杂工程，含多轨 / 遮罩 / 变宽 / 转场 / 动画 / 音频）。 */
    private boolean framePlay;
    private long framePlayStartMs, framePlayAtUs;
    private int shownFrames;
    /** 复杂回放的预览音频（主轨原声 + 独立音频片段混音）；逐帧时钟当前时间供音频就绪时同步起点。 */
    private VideoPreviewAudio previewAudio;
    private volatile long previewAudioNowUs;
    /** 预览取帧复用的 MediaMetadataRetriever（逐帧播放/拖动时不再每帧 setDataSource）。 */
    private MediaMetadataRetriever previewMmr;
    private String previewMmrPath;
    /** 轨道片段 / 转场邻居帧按路径复用解码器（预览线程串行使用）。 */
    private final Map<String, MediaMetadataRetriever> previewMmrCache = new HashMap<String, MediaMetadataRetriever>();

    // 轨道面板
    private TextView overlayInfoTv, ovVisBtn, xfHintTv;
    private Ui.Slider xfPosX, xfPosY, xfScale, xfRot, xfOpacity;
    private Ui.SwitchRow xfVisible;
    private final List<Ui.Slider> transformSliders = new ArrayList<Ui.Slider>();
    // 音频面板
    private Ui.SwitchRow audioRow, audioRowAudio;
    private TextView audioHintTv;
    private Ui.Slider audVolSlider, audFadeInSlider, audFadeOutSlider;
    // 遮罩 / 变宽面板
    private LinearLayout maskParamBox, maskLinearBox, maskEllipseBox, maskRectBox;
    private final List<Ui.Chip> maskTargetChips = new ArrayList<Ui.Chip>();
    private final List<Ui.Chip> maskTypeChips = new ArrayList<Ui.Chip>();
    private final List<Ui.Slider> maskSliders = new ArrayList<Ui.Slider>();
    private Ui.SwitchRow maskInvert;
    private TextView maskHintTv;
    private final List<Ui.Chip> anamTargetChips = new ArrayList<Ui.Chip>();
    private final List<Ui.Chip> anamPresetChips = new ArrayList<Ui.Chip>();
    private Ui.Slider anamSlider;
    private TextView anamNowTv, anamInfoTv;
    private Ui.Chip anamSuggestChip;
    // 转场面板
    private TextView transTargetTv, transHintTv;
    private final List<Ui.Chip> transTypeChips = new ArrayList<Ui.Chip>();
    private Ui.Slider transDurSlider;
    // 动画面板
    private TextView animTargetTv, animHintTv;
    private final List<Ui.Chip> animInChips = new ArrayList<Ui.Chip>();
    private final List<Ui.Chip> animOutChips = new ArrayList<Ui.Chip>();
    private Ui.Slider animInDurSlider, animOutDurSlider;

    // 导出进度
    private LinearLayout exportBox;
    private TextView exportLabel, exportPct;
    private Ui.Dot exportDot;
    private ProgressBar exportBar, exportSpinner;
    private volatile boolean exporting;
    private volatile String exportStage = "";
    private volatile long exportStartMs;
    private VideoEditExport job;

    private int previewGen;
    private boolean previewBusy, previewPending;
    private int playTicket;
    private boolean resumePlay;
    private EditorPage.LutData playTable;
    private boolean sliderRecorded;

    private final Runnable exportTicker = new Runnable() {
        @Override public void run() {
            if (!exporting) return;
            long s = (SystemClock.uptimeMillis() - exportStartMs) / 1000;
            if (exportLabel != null) exportLabel.setText(exportStage + " · 已 " + s + "s");
            if (exportTopBtn != null) exportTopBtn.setText(exporting ? "导出中" : "导出");
            ui.postDelayed(this, 1000);
        }
    };

    private final Runnable frameTick = new Runnable() {
        @Override public void run() {
            if (!framePlay || closed) return;
            if (player != null) { framePlay = false; return; }
            long total = totalKeptUs();
            long t = framePlayAtUs + (SystemClock.uptimeMillis() - framePlayStartMs) * 1000L;
            if (t >= total) {
                framePlay = false;
                stopPreviewAudio();
                if (playButton != null) playButton.setText("播放");
                setPlayhead(total);
                updateSegText();
                if (bar != null) { bar.follow(); bar.invalidate(); }
                setStatus(Ui.TONE_OK, "预览结束 · " + shownFrames + " 帧 / " + (SystemClock.uptimeMillis() - framePlayStartMs) + " ms");
                requestPreview();
                return;
            }
            if (t > total) t = total;
            previewAudioNowUs = t;
            setPlayhead(t);
            if (selKind == VideoEditUiTimeline.SEL_MAIN && active >= 0) selIndex = active;
            if (bar != null) { bar.follow(); bar.invalidate(); }
            updateSegText();
            requestPlaybackPreview();
            ui.postDelayed(this, 24L);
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
                            openNow(a, f, px, true, true, longSide, cb);
                            return;
                        }
                        VideoProbe.promptIfBlocked(a, r, new Runnable() {
                            @Override public void run() {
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
        I.persistDraft(); I.closed = true;
        I.ui.removeCallbacks(I.draftWriter);
        I.stopPlayback(false); if (!I.previewBusy) new Thread(I::releasePreviewMmr, "preview-close").start(); M3.clearRotatable(I.root);
        try { if (I.job != null) I.job.cancel(); } catch (Throwable ignored) { }
        try { if (I.proxyJob != null) I.proxyJob.cancel(); } catch (Throwable ignored) { }
        M3.exitAndRemove(I.root);
        I = null;
    }

    public static void onHostPause() {
        if (I != null) { I.stopPlayback(true); I.persistDraft(); }
    }

    private int dp(float v) { return Ui.dp(a, v); }

    // ==================== UI ====================

    private void build() {
        pageCol = Ui.vbox(a);
        pageCol.setBackgroundColor(M3.BG);

        // ---- 顶栏：返回 / 标题 / 撤销 / 重做 / ? / 导出 ----
        LinearLayout top = Ui.hbox(a);
        final int inset = M3.statusBarInset(a);
        top.setPadding(dp(2), inset, dp(8), 0);
        top.setMinimumHeight(inset + dp(48));
        top.setBackgroundColor(M3.BG);
        topBarRow = top;
        FrameLayout back = Ui.iconButton(a, M3Icon.BACK, M3.ON_SURFACE, new View.OnClickListener() {
            @Override public void onClick(View v) { closePage(); }
        });
        top.addView(back, new LinearLayout.LayoutParams(dp(44), dp(44)));
        titleTv = Ui.text(a, "视频剪辑", 16, M3.ON_SURFACE, true);
        Ui.oneLine(titleTv);
        top.addView(titleTv, Ui.lpWeight(a, 0, -2, 1f, 4, 0, 4, 0));
        top.addView(topTextBtn("撤销", () -> history(false)));
        top.addView(topTextBtn("重做", () -> history(true)));
        top.addView(Ui.helpBtn(a, "剪辑工作台", HELP_TEXT));
        exportTopBtn = Ui.button(a, "导出", Ui.BTN_PRIMARY, 36, new View.OnClickListener() {
            @Override public void onClick(View v) { openExportPane(); }
        });
        exportTopBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f);
        exportTopBtn.setPadding(dp(12), 0, dp(12), 0);
        LinearLayout.LayoutParams etlp = new LinearLayout.LayoutParams(-2, dp(40));
        etlp.leftMargin = dp(2);
        top.addView(exportTopBtn, etlp);
        pageCol.addView(top, new LinearLayout.LayoutParams(-1, -2));

        // ---- 一行简短状态 ----
        LinearLayout head = Ui.hbox(a);
        head.setPadding(dp(12), 0, dp(12), dp(2));
        statusDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        head.addView(statusDot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        statusTv = Ui.caption(a, "正在读取视频…");
        Ui.oneLine(statusTv);
        head.addView(statusTv, Ui.lpWeight(a, 0, -2, 1f, 6, 0, 0, 0));
        pageCol.addView(head, new LinearLayout.LayoutParams(-1, -2));

        // ---- 预览监视器（弹性高度） ----
        pvBox = new FrameLayout(a);
        pvBox.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        previewIv = new ImageView(a);
        previewIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        pvBox.addView(previewIv, new FrameLayout.LayoutParams(-1, -1));
        monitorTime = Ui.num(a, "00:00 / 00:00", 12, M3.ON_SURFACE);
        monitorTime.setBackgroundColor(Ui.alpha(M3.SURFACE_CONTAINER_LOWEST, 0.72f));
        monitorTime.setPadding(dp(8), dp(3), dp(8), dp(3));
        FrameLayout.LayoutParams mtlp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
        mtlp.rightMargin = dp(10);
        mtlp.bottomMargin = dp(8);
        pvBox.addView(monitorTime, mtlp);
        pageCol.addView(pvBox, Ui.lpWeight(-1, 0, 1f));

        // ---- 预览控制行：播放 / 前帧 / 后帧 / 时间 / 缩放 ----
        LinearLayout ctl = Ui.hbox(a);
        ctl.setPadding(dp(8), dp(2), dp(8), dp(2));
        playButton = smallBtn("播放", Ui.BTN_SECONDARY, this::togglePlay, 58);
        ctl.addView(playButton);
        ctl.addView(smallBtn("前帧", Ui.BTN_GHOST, () -> step(-1), 46));
        ctl.addView(smallBtn("后帧", Ui.BTN_GHOST, () -> step(1), 46));
        segTv = Ui.num(a, "00:00 / 00:00", 12, M3.ON_SURFACE);
        segTv.setSingleLine(true);
        segTv.setGravity(Gravity.CENTER);
        ctl.addView(segTv, Ui.lpWeight(a, 0, -2, 1f, 6, 0, 6, 0));
        ctl.addView(smallBtn("−", Ui.BTN_GHOST, () -> { if (bar != null) bar.zoom(0.5f); }, 42));
        ctl.addView(smallBtn("＋", Ui.BTN_GHOST, () -> { if (bar != null) bar.zoom(2f); }, 42));
        ctlRow = ctl;
        pageCol.addView(ctl, new LinearLayout.LayoutParams(-1, dp(44)));

        // ---- 时间线（多轨、固定居中播放头） ----
        timelineDock = Ui.vbox(a);
        timelineDock.setBackgroundColor(M3.SURFACE);
        timelineDock.addView(Ui.hairline(a), new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));
        tlScroll = new ScrollView(a);
        tlScroll.setVerticalScrollBarEnabled(false);
        tlScroll.setFillViewport(false);
        bar = new VideoEditUiTimeline(a, timelineHost);
        tlScroll.addView(bar, new ScrollView.LayoutParams(-1, -2));
        timelineDock.addView(tlScroll, Ui.lpWeight(-1, 0, 1f));
        pageCol.addView(timelineDock, new LinearLayout.LayoutParams(-1, dp(170)));

        // ---- 选中对象上下文操作条 ----
        ctxScroll = new HorizontalScrollView(a);
        ctxScroll.setHorizontalScrollBarEnabled(false);
        ctxScroll.setBackgroundColor(M3.SURFACE);
        ctxRow = Ui.hbox(a);
        ctxRow.setPadding(dp(8), dp(2), dp(8), dp(1));
        ctxScroll.addView(ctxRow, new HorizontalScrollView.LayoutParams(-2, -2));
        pageCol.addView(ctxScroll, new LinearLayout.LayoutParams(-1, dp(46)));

        // ---- 底部主工具栏标签 ----
        tabWrap = Ui.vbox(a);
        tabWrap.setBackgroundColor(M3.SURFACE);
        tabWrap.addView(Ui.hairline(a), new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));
        HorizontalScrollView tabScroll = new HorizontalScrollView(a);
        tabScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout tabRow = Ui.hbox(a);
        tabRow.setPadding(dp(8), dp(2), dp(8), dp(2));
        for (int i = 0; i < PANE_NAMES.length; i++) {
            final int idx = i;
            Ui.Chip chip = Ui.chip(a, PANE_NAMES[i], i == 0);
            chip.setMinHeight(dp(38));
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { switchPane(idx); }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, dp(38));
            clp.rightMargin = dp(6);
            tabRow.addView(chip, clp);
            tabChips.add(chip);
        }
        tabScroll.addView(tabRow, new HorizontalScrollView.LayoutParams(-2, -2));
        tabWrap.addView(tabScroll, Ui.lpWeight(-1, 0, 1f));
        pageCol.addView(tabWrap, new LinearLayout.LayoutParams(-1, -2));

        // ---- 底部面板（8 个分区，仅一个可见） ----
        panelBox = new FrameLayout(a);
        panelBox.setBackgroundColor(M3.SURFACE);
        paneViews[PANE_CLIP] = paneScroll(buildPaneClip());
        paneViews[PANE_PIP] = paneScroll(buildPanePip());
        paneViews[PANE_AUDIO] = paneScroll(buildPaneAudio());
        paneViews[PANE_TRANS] = paneScroll(buildPaneTrans());
        paneViews[PANE_ANIM] = paneScroll(buildPaneAnim());
        paneViews[PANE_PICTURE] = paneScroll(buildPanePicture());
        paneViews[PANE_GRADE] = paneScroll(buildPaneGrade());
        paneViews[PANE_EXPORT] = paneScroll(buildPaneExport());
        for (int i = 0; i < paneViews.length; i++) {
            paneViews[i].setVisibility(i == 0 ? View.VISIBLE : View.GONE);
            panelBox.addView(paneViews[i], new FrameLayout.LayoutParams(-1, -1));
        }
        pageCol.addView(panelBox, new LinearLayout.LayoutParams(-1, dp(190)));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int nav = 0, navL = 0, navR = 0;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets ni = insets.getInsets(android.view.WindowInsets.Type.navigationBars());
                nav = ni.bottom; navL = ni.left; navR = ni.right;
            } else {
                nav = insets.getStableInsetBottom();
            }
            if (pageCol != null) pageCol.setPadding(Math.max(0, navL), 0, Math.max(0, navR), Math.max(0, nav));
            return insets;
        });
        layoutWorkspace();
        switchPane(PANE_CLIP);
        rebuildContextBar();
        M3.setRotatable(root, this::layoutWorkspace);
        root.addView(pageCol, new FrameLayout.LayoutParams(-1, -1));
    }

    private ScrollView paneScroll(LinearLayout body) {
        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(false);
        sc.setVerticalScrollBarEnabled(false);
        sc.addView(body, new ScrollView.LayoutParams(-1, -2));
        return sc;
    }

    private LinearLayout paneBody() {
        LinearLayout b = Ui.vbox(a);
        b.setPadding(dp(12), dp(8), dp(12), dp(12));
        return b;
    }

    private float screenHeightDp() {
        return Ui.screenHeightPx(a) / Math.max(1f, a.getResources().getDisplayMetrics().density);
    }

    private int panelHeightPx() {
        boolean land = Ui.landscape(a);
        float h = screenHeightDp();
        int hd = land ? Math.round(Math.max(84f, Math.min(112f, h * 0.13f)))
                : Math.round(Math.max(150f, Math.min(224f, h * 0.23f)));
        return dp(hd);
    }

    private int timelineMaxPx() {
        boolean land = Ui.landscape(a);
        float h = screenHeightDp();
        int hd = land ? Math.round(Math.max(112f, Math.min(172f, h * 0.20f)))
                : Math.round(Math.max(146f, Math.min(320f, h * 0.30f)));
        return dp(hd);
    }

    /** 竖屏 / 横屏都可用：横屏压缩控制条 / 上下文条 / 标签 / 面板高度，预览区用 weight 吃掉剩余高度。 */
    private void layoutWorkspace() {
        if (pageCol == null) return;
        boolean land = Ui.landscape(a);
        if (topBarRow != null) {
            int inset = M3.statusBarInset(a);
            topBarRow.setPadding(dp(2), inset, dp(8), 0);
            topBarRow.setMinimumHeight(inset + dp(48));
        }
        ViewGroup.LayoutParams plp = panelBox.getLayoutParams();
        if (plp != null) {
            plp.height = panelHeightPx();
            panelBox.setLayoutParams(plp);
        }
        if (ctlRow != null) {
            ViewGroup.LayoutParams lp = ctlRow.getLayoutParams();
            if (lp != null) { lp.height = dp(land ? 40 : 44); ctlRow.setLayoutParams(lp); }
        }
        if (ctxScroll != null) {
            ViewGroup.LayoutParams lp = ctxScroll.getLayoutParams();
            if (lp != null) { lp.height = dp(land ? 42 : 46); ctxScroll.setLayoutParams(lp); }
        }
        if (tabWrap != null) {
            ViewGroup.LayoutParams lp = tabWrap.getLayoutParams();
            if (lp != null) { lp.height = dp(land ? 38 : 42); tabWrap.setLayoutParams(lp); }
        }
        relayoutTimeline();
        try { root.requestApplyInsets(); } catch (Throwable ignored) { }
    }

    /** 时间线高度按轨道行数动态计算；超过上限时外层 ScrollView 纵向滚动。 */
    private void relayoutTimeline() {
        if (timelineDock == null || bar == null) return;
        bar.refreshGeometry();
        int contentH = Math.max(dp(120), bar.contentHeight());
        ViewGroup.LayoutParams vlp = bar.getLayoutParams();
        if (vlp != null) {
            vlp.height = contentH;
            bar.setLayoutParams(vlp);
        }
        int dockH = Math.min(contentH, timelineMaxPx()) + Math.max(1, dp(1));
        ViewGroup.LayoutParams dlp = timelineDock.getLayoutParams();
        if (dlp != null) {
            dlp.height = dockH;
            timelineDock.setLayoutParams(dlp);
        }
        bar.invalidate();
    }

    private void switchPane(int idx) {
        if (idx < 0 || idx >= paneViews.length) return;
        pane = idx;
        for (int j = 0; j < paneViews.length; j++) {
            if (paneViews[j] != null) paneViews[j].setVisibility(j == idx ? View.VISIBLE : View.GONE);
        }
        for (int i = 0; i < tabChips.size(); i++) tabChips.get(i).setOn(i == idx);
        if (paneViews[idx] instanceof ScrollView) ((ScrollView) paneViews[idx]).scrollTo(0, 0);
        if (idx == PANE_PIP) { rebuildOverlayList(); syncLayerUi(); }
        else if (idx == PANE_AUDIO) { rebuildAudioList(); syncAudioUi(); }
        else if (idx == PANE_TRANS) syncTransUi();
        else if (idx == PANE_ANIM) syncAnimUi();
        else if (idx == PANE_PICTURE) syncLayerUi();
        else if (idx == PANE_EXPORT) { refreshEstimate(); updateSizeHint(); paintProxyCard(); }
        else if (idx == PANE_CLIP) updateSegText();
    }

    private void openExportPane() {
        if (closed) return;
        switchPane(PANE_EXPORT);
        if (!exporting) setStatus(Ui.TONE_NEUTRAL, "确认输出选项后点「开始导出」");
    }

    private TextView topTextBtn(String s, final Runnable r) {
        TextView t = Ui.text(a, s, 12.5f, M3.ON_SURFACE, false);
        t.setGravity(Gravity.CENTER);
        t.setMinWidth(dp(40));
        t.setMinHeight(dp(44));
        t.setPadding(dp(6), 0, dp(6), 0);
        t.setClickable(true);
        t.setFocusable(true);
        t.setBackground(Ui.bg(a, 0x00000000, Ui.R_BTN));
        t.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (r != null) r.run(); }
        });
        return t;
    }

    private TextView smallBtn(String text, int style, final Runnable r, int widthDp) {
        TextView t = Ui.button(a, text, style, 40, new View.OnClickListener() {
            @Override public void onClick(View v) { if (r != null) r.run(); }
        });
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
        t.setPadding(dp(4), 0, dp(4), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(widthDp), dp(40));
        lp.rightMargin = dp(5);
        t.setLayoutParams(lp);
        return t;
    }

    private TextView ctxBtn(String text, int style, final Runnable r) {
        TextView t = Ui.button(a, text, style, 40, new View.OnClickListener() {
            @Override public void onClick(View v) { if (r != null) r.run(); }
        });
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
        t.setPadding(dp(12), 0, dp(12), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(40));
        lp.rightMargin = dp(6);
        t.setLayoutParams(lp);
        return t;
    }

    /** 面板里的等宽工具按钮（高度 38dp）。 */
    private TextView panelBtn(String text, int style, final Runnable r) {
        TextView t = Ui.button(a, text, style, new View.OnClickListener() {
            @Override public void onClick(View v) { if (r != null) r.run(); }
        });
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f);
        t.setPadding(dp(2), 0, dp(2), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        lp.rightMargin = dp(4);
        t.setLayoutParams(lp);
        return t;
    }

    private Ui.Chip control(String title, Runnable run) {
        Ui.Chip c = Ui.chip(a, title, false);
        c.setOnClickListener(v -> run.run());
        return c;
    }

    // ==================== 底部面板 ====================

    private LinearLayout buildPaneClip() {
        LinearLayout b = paneBody();
        LinearLayout r1 = Ui.hbox(a);
        r1.addView(panelBtn("分割", Ui.BTN_SECONDARY, this::split));
        r1.addView(panelBtn("删除当前段", Ui.BTN_GHOST, this::deleteActive));
        r1.addView(panelBtn("复制片段", Ui.BTN_GHOST, this::duplicateActiveMainClip));
        r1.addView(panelBtn("添加片段", Ui.BTN_GHOST, this::addSegmentFromGap));
        b.addView(r1);
        LinearLayout r2 = Ui.hbox(a);
        r2.addView(panelBtn("设为入点", Ui.BTN_GHOST, () -> trimAt(1)));
        r2.addView(panelBtn("设为出点", Ui.BTN_GHOST, () -> trimAt(2)));
        r2.addView(panelBtn("+ 轨道片段", Ui.BTN_GHOST, this::pickOverlay));
        r2.addView(panelBtn("+ 音频", Ui.BTN_GHOST, this::pickAudio));
        b.addView(r2, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        segDetailTv = Ui.caption(a, "");
        b.addView(segDetailTv, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        b.addView(Ui.caption(a, "轻点标尺或空白定位播放头；点选片段只选中，再拖两端手柄裁剪（预览跟随切点）；分割 / 删除当前段 / 设为入点出点作用于选中片段；点交界顶部小方块设转场；双指缩放、双击标尺复位。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        return b;
    }

    private LinearLayout buildPanePip() {
        LinearLayout b = paneBody();
        LinearLayout r1 = Ui.hbox(a);
        r1.addView(panelBtn("+ 添加轨道片段", Ui.BTN_SECONDARY, this::pickOverlay));
        r1.addView(panelBtn("上一层", Ui.BTN_GHOST, () -> moveOverlayLayer(1)));
        r1.addView(panelBtn("下一层", Ui.BTN_GHOST, () -> moveOverlayLayer(-1)));
        b.addView(r1);
        overlayInfoTv = Ui.caption(a, "");
        b.addView(overlayInfoTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        ovListBox = Ui.vbox(a);
        b.addView(ovListBox, new LinearLayout.LayoutParams(-1, -2));
        xfHintTv = Ui.caption(a, "");
        b.addView(xfHintTv, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        xfPosX = xfSlider(b, "位置 X %", -100, 100, 1, 0, v -> {
            VideoEditModel.Overlay o = selectedOverlay();
            if (o != null) o.posX = v / 100f;
        });
        xfPosY = xfSlider(b, "位置 Y %", -100, 100, 1, 0, v -> {
            VideoEditModel.Overlay o = selectedOverlay();
            if (o != null) o.posY = v / 100f;
        });
        xfScale = xfSlider(b, "缩放 %", 10, 400, 1, 100, v -> {
            VideoEditModel.Overlay o = selectedOverlay();
            if (o != null) o.scale = v / 100f;
        });
        xfRot = xfSlider(b, "旋转 °", -180, 180, 1, 0, v -> {
            VideoEditModel.Overlay o = selectedOverlay();
            if (o != null) o.rotationDeg = v;
        });
        xfRot.setSigned(true);
        xfOpacity = xfSlider(b, "不透明度 %", 0, 100, 1, 100, v -> {
            VideoEditModel.Overlay o = selectedOverlay();
            if (o != null) o.opacity = v / 100f;
        });
        xfVisible = new Ui.SwitchRow(a, "显示该层", "关闭后预览与导出都不画这一层", true,
                new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton btn, boolean on) {
                if (syncing) return;
                VideoEditModel.Overlay o = selectedOverlay();
                if (o == null) return;
                remember();
                o.visible = on;
                syncAllUi();
                requestPreview();
            }
        });
        b.addView(xfVisible.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        LinearLayout r2 = Ui.hbox(a);
        r2.addView(panelBtn("重置变换", Ui.BTN_GHOST, this::resetOverlayTransform));
        r2.addView(panelBtn("重置遮罩", Ui.BTN_GHOST, this::resetOverlayMask));
        b.addView(r2, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        b.addView(Ui.caption(a, "轨道：主轨上方从下到上是轨道1、轨道2…，序号越大画面越靠上；同一条轨道可放多个不重叠片段；按住片段上下拖可换轨（拖到顶部空轨新建，目标被占用则保持原轨）。轨道片段原声静音不混音。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        return b;
    }

    private LinearLayout buildPaneAudio() {
        LinearLayout b = paneBody();
        LinearLayout r1 = Ui.hbox(a);
        r1.addView(panelBtn("+ 添加音频", Ui.BTN_SECONDARY, this::pickAudio));
        r1.addView(panelBtn("删除选中音频", Ui.BTN_GHOST, this::removeSelectedAudio));
        b.addView(r1);
        audioHintTv = Ui.caption(a, "");
        b.addView(audioHintTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        audioListBox = Ui.vbox(a);
        b.addView(audioListBox, new LinearLayout.LayoutParams(-1, -2));
        audVolSlider = new Ui.Slider(a, "音量 %", "", 0, 200, 5, 100, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                if (syncing) return;
                VideoAudioClip c = selectedAudio();
                if (c == null) return;
                rememberSlider();
                c.volume = Math.max(0f, Math.min(2f, value / 100f));
                requestPreview();
            }
        });
        audVolSlider.onSettled(() -> sliderRecorded = false);
        b.addView(audVolSlider.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        audFadeInSlider = new Ui.Slider(a, "淡入 ms", "", 0, 3000, 100, 0, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                if (syncing) return;
                VideoAudioClip c = selectedAudio();
                if (c == null) return;
                rememberSlider();
                c.fadeInUs = Math.max(0L, value * 1000L);
                requestPreview();
            }
        });
        audFadeInSlider.onSettled(() -> sliderRecorded = false);
        b.addView(audFadeInSlider.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        audFadeOutSlider = new Ui.Slider(a, "淡出 ms", "", 0, 3000, 100, 0, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                if (syncing) return;
                VideoAudioClip c = selectedAudio();
                if (c == null) return;
                rememberSlider();
                c.fadeOutUs = Math.max(0L, value * 1000L);
                requestPreview();
            }
        });
        audFadeOutSlider.onSettled(() -> sliderRecorded = false);
        b.addView(audFadeOutSlider.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        audioRowAudio = new Ui.SwitchRow(a, "保留原声", "关闭后只混独立音频轨；没有音频片段则静音", withAudio,
                new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton btn, boolean on) {
                if (syncing) return;
                withAudio = on;
                syncAudioSwitches();
                refreshEstimate();
                if (player != null) requestPreview();
                requestPreview();
            }
        });
        b.addView(audioRowAudio.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        b.addView(Ui.caption(a, "独立音频轨会与主轨原声混音，预览与导出听到同一套混音。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        return b;
    }

    private LinearLayout buildPaneTrans() {
        LinearLayout b = paneBody();
        transTargetTv = Ui.text(a, "", 13, M3.ON_SURFACE, true);
        b.addView(transTargetTv);
        b.addView(Ui.caption(a, "类型"), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, Ui.S1));
        transTypeChips.clear();
        for (int i = 0; i < VideoMotion.TRANSITION_NAMES.length; i++) {
            final int type = i;
            Ui.Chip c = Ui.chip(a, VideoMotion.TRANSITION_NAMES[i], false);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { setTransitionType(type); }
            });
            transTypeChips.add(c);
        }
        b.addView(Ui.chipScroll(a, transTypeChips.toArray(new View[0])), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        transDurSlider = new Ui.Slider(a, "时长 ms", "", 200, 2000, 100, 400, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                if (syncing) return;
                VideoMotion.Transition tr = transitionForEdit();
                if (tr == null) return;
                rememberSlider();
                tr.set(tr.type, value * 1000L);
                syncTransHintOnly();
                requestPreview();
            }
        });
        transDurSlider.onSettled(() -> sliderRecorded = false);
        b.addView(transDurSlider.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        transHintTv = Ui.caption(a, "");
        b.addView(transHintTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        LinearLayout row = Ui.hbox(a);
        row.addView(panelBtn("清除此转场", Ui.BTN_GHOST, this::clearTransition));
        b.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        b.addView(Ui.caption(a, "只有两段首尾相接才生效；转场不改变时间线总长。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        return b;
    }

    private LinearLayout buildPaneAnim() {
        LinearLayout b = paneBody();
        animTargetTv = Ui.text(a, "", 13, M3.ON_SURFACE, true);
        b.addView(animTargetTv);
        b.addView(Ui.label(a, "入场动画"), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, Ui.S1));
        animInChips.clear();
        for (int i = 0; i < VideoMotion.IN_NAMES.length; i++) {
            final int type = i;
            Ui.Chip c = Ui.chip(a, VideoMotion.IN_NAMES[i], false);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { setAnimInType(type); }
            });
            animInChips.add(c);
        }
        b.addView(Ui.chipScroll(a, animInChips.toArray(new View[0])), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        animInDurSlider = new Ui.Slider(a, "入场时长 ms", "", 200, 3000, 100, 300, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                if (syncing) return;
                VideoMotion.Anim an = animForEdit();
                if (an == null) return;
                rememberSlider();
                an.inUs = value * 1000L;
                an.normalize();
                syncAnimHintOnly();
                requestPreview();
            }
        });
        animInDurSlider.onSettled(() -> sliderRecorded = false);
        b.addView(animInDurSlider.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        b.addView(Ui.label(a, "出场动画"), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, Ui.S1));
        animOutChips.clear();
        for (int i = 0; i < VideoMotion.OUT_NAMES.length; i++) {
            final int type = i;
            Ui.Chip c = Ui.chip(a, VideoMotion.OUT_NAMES[i], false);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { setAnimOutType(type); }
            });
            animOutChips.add(c);
        }
        b.addView(Ui.chipScroll(a, animOutChips.toArray(new View[0])), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        animOutDurSlider = new Ui.Slider(a, "出场时长 ms", "", 200, 3000, 100, 300, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                if (syncing) return;
                VideoMotion.Anim an = animForEdit();
                if (an == null) return;
                rememberSlider();
                an.outUs = value * 1000L;
                an.normalize();
                syncAnimHintOnly();
                requestPreview();
            }
        });
        animOutDurSlider.onSettled(() -> sliderRecorded = false);
        b.addView(animOutDurSlider.view, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        animHintTv = Ui.caption(a, "");
        b.addView(animHintTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        LinearLayout row = Ui.hbox(a);
        row.addView(panelBtn("清除动画", Ui.BTN_GHOST, this::clearAnim));
        b.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        b.addView(Ui.caption(a, "动画时长不超过片段时长；主轨动画随片段分割 / 移动 / 删除一起迁移。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        return b;
    }

    private interface MaskSetter { void set(VideoEditModel.Mask m, int v); }

    private Ui.Slider maskSlider(LinearLayout parent, String label, int min, int max, int step, int def,
                                 final MaskSetter setter) {
        Ui.Slider sl = new Ui.Slider(a, label, "", min, max, step, def, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                if (syncing) return;
                VideoEditModel.Mask m = currentMask();
                if (m == null) return;
                rememberSlider();
                setter.set(m, value);
                syncMaskHintOnly();
                requestPreview();
            }
        });
        sl.onSettled(() -> sliderRecorded = false);
        maskSliders.add(sl);
        parent.addView(sl.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        return sl;
    }

    private LinearLayout buildPanePicture() {
        LinearLayout b = paneBody();

        // ---- 变宽还原（默认关闭；容器像素宽高比只给可点击建议） ----
        b.addView(Ui.text(a, "变宽还原", 13, M3.ON_SURFACE, true));
        anamTargetChips.clear();
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            Ui.Chip c = Ui.chip(a, i == 0 ? "主轨 V1" : "轨道", i == 0);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (idx == 1 && selectedOverlay() == null) { toast("先在时间线点选一个轨道片段"); return; }
                    anamTarget = idx;
                    syncLayerUi();
                }
            });
            anamTargetChips.add(c);
        }
        b.addView(Ui.chipScroll(a, anamTargetChips.toArray(new View[0])), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        anamPresetChips.clear();
        final float[] presets = {1.00f, 1.33f, 1.50f, 1.80f, 2.00f};
        final String[] labels = {"关 1.0×", "1.33×", "1.50×", "1.80×", "2.00×"};
        for (int i = 0; i < presets.length; i++) {
            final float f = presets[i];
            Ui.Chip c = Ui.chip(a, labels[i], i == 0);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    remember();
                    setAnamorphicTarget(f);
                    syncLayerUi();
                    requestPreview();
                }
            });
            anamPresetChips.add(c);
        }
        b.addView(Ui.chipScroll(a, anamPresetChips.toArray(new View[0])), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        anamSuggestChip = Ui.chip(a, "", false);
        anamSuggestChip.setVisibility(View.GONE);
        anamSuggestChip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (detectedPasp < 1.02f) return;
                float suggested = VideoEditModel.suggestedAnamorphic(detectedPasp);
                if (VideoEditModel.anamorphicOff(suggested)) return;
                remember();
                anamTarget = 0;                 // 容器像素宽高比属于主轨素材
                anamorphic = suggested;
                syncLayerUi();
                requestPreview();
                setStatus(Ui.TONE_OK, "已按容器像素宽高比启用主轨变宽还原：" + VideoEditModel.anamorphicText(suggested)
                        + "（仍可随时改回「关」或手动调倍率）");
            }
        });
        LinearLayout suggestRow = Ui.hbox(a);
        suggestRow.addView(anamSuggestChip);
        b.addView(suggestRow, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        anamSlider = new Ui.Slider(a, "自定义 ×100", "", 100, 300, 1, 100, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                if (syncing) return;
                rememberSlider();
                setAnamorphicTarget(VideoEditModel.clampAnamorphic(value / 100f));
                syncAnamChipsOnly();
                syncAnamInfo();
                requestPreview();
            }
        });
        anamSlider.onSettled(() -> sliderRecorded = false);
        b.addView(anamSlider.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        anamNowTv = Ui.num(a, "", 13, M3.ON_SURFACE);
        b.addView(anamNowTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        anamInfoTv = Ui.caption(a, "");
        b.addView(anamInfoTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));

        // ---- 遮罩 ----
        b.addView(Ui.text(a, "遮罩", 13, M3.ON_SURFACE, true), Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, Ui.S1));
        maskTargetChips.clear();
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            Ui.Chip c = Ui.chip(a, i == 0 ? "主轨 V1" : "轨道", i == 0);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (idx == 1 && selectedOverlay() == null) { toast("先在时间线点选一个轨道片段"); return; }
                    maskTarget = idx;
                    syncLayerUi();
                }
            });
            maskTargetChips.add(c);
        }
        b.addView(Ui.chipScroll(a, maskTargetChips.toArray(new View[0])), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        maskTypeChips.clear();
        final String[] typeNames = {"无", "线性渐变", "椭圆", "矩形"};
        for (int i = 0; i < typeNames.length; i++) {
            final int type = i;
            Ui.Chip c = Ui.chip(a, typeNames[i], i == 0);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    VideoEditModel.Mask m = currentMask();
                    if (m == null || m.type == type) return;
                    remember();
                    m.setType(type);
                    syncLayerUi();
                    requestPreview();
                }
            });
            maskTypeChips.add(c);
        }
        b.addView(Ui.chipScroll(a, maskTypeChips.toArray(new View[0])), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        maskParamBox = Ui.vbox(a);
        maskLinearBox = Ui.vbox(a);
        maskSlider(maskLinearBox, "角度 °", -180, 180, 5, 0, (m, v) -> m.angleDeg = v);
        maskSlider(maskLinearBox, "位置 %", -100, 100, 1, 0, (m, v) -> m.pos = v / 100f);
        maskParamBox.addView(maskLinearBox, new LinearLayout.LayoutParams(-1, -2));
        maskEllipseBox = Ui.vbox(a);
        maskSlider(maskEllipseBox, "中心 X %", -100, 100, 1, 0, (m, v) -> m.cx = v / 100f);
        maskSlider(maskEllipseBox, "中心 Y %", -100, 100, 1, 0, (m, v) -> m.cy = v / 100f);
        maskSlider(maskEllipseBox, "半径 X %", 5, 150, 1, 50, (m, v) -> m.rx = v / 100f);
        maskSlider(maskEllipseBox, "半径 Y %", 5, 150, 1, 50, (m, v) -> m.ry = v / 100f);
        maskParamBox.addView(maskEllipseBox, new LinearLayout.LayoutParams(-1, -2));
        maskRectBox = Ui.vbox(a);
        maskSlider(maskRectBox, "中心 X %", -100, 100, 1, 0, (m, v) -> m.cx = v / 100f);
        maskSlider(maskRectBox, "中心 Y %", -100, 100, 1, 0, (m, v) -> m.cy = v / 100f);
        maskSlider(maskRectBox, "半宽 %", 5, 150, 1, 50, (m, v) -> m.hw = v / 100f);
        maskSlider(maskRectBox, "半高 %", 5, 150, 1, 50, (m, v) -> m.hh = v / 100f);
        maskParamBox.addView(maskRectBox, new LinearLayout.LayoutParams(-1, -2));
        maskSlider(maskParamBox, "羽化 %", 0, 100, 1, 20, (m, v) -> m.feather = v / 100f);
        maskInvert = new Ui.SwitchRow(a, "反转", "遮罩内外对调", false,
                new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton btn, boolean on) {
                if (syncing) return;
                VideoEditModel.Mask m = currentMask();
                if (m == null) return;
                remember();
                m.invert = on;
                requestPreview();
            }
        });
        maskParamBox.addView(maskInvert.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        b.addView(maskParamBox, new LinearLayout.LayoutParams(-1, -2));
        maskHintTv = Ui.caption(a, "");
        b.addView(maskHintTv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        b.addView(Ui.caption(a, "遮罩真实作用于该层 alpha；被遮住区域透出下层（主轨透出黑底）；羽化 0 = 硬边。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        return b;
    }

    /** 加一个调色滑杆：范围 -100..100，步长 5，改动只改参数并刷新预览。 */
    private void addSlider(LinearLayout card, String label, final String key) {
        Ui.Slider s = new Ui.Slider(a, label, "", -100, 100, 5, 0, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                rememberSlider();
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
        s.onSettled(() -> sliderRecorded = false);
        s.setSigned(true);
        gradeSliders.add(s);
        card.addView(s.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
    }

    private void resetGrade() {
        remember();
        grade.reset();
        for (int i = 0; i < gradeSliders.size(); i++) gradeSliders.get(i).setValue(0);
        requestPreview();
    }

    private LinearLayout buildPaneGrade() {
        LinearLayout b = paneBody();
        LinearLayout gradeHead = Ui.hbox(a);
        gradeHead.addView(Ui.text(a, "调色", 13, M3.ON_SURFACE, true),
                new LinearLayout.LayoutParams(0, -2, 1f));
        gradeHead.addView(Ui.textAction(a, "重置", new View.OnClickListener() {
            @Override public void onClick(View v) { resetGrade(); }
        }), new LinearLayout.LayoutParams(-2, dp(36)));
        b.addView(gradeHead);
        technicalButton = Ui.button(a, "输入 · 标准 / 选择还原 LUT", Ui.BTN_SECONDARY, 38, new View.OnClickListener() {
            @Override public void onClick(View v) { chooseTechnical(); }
        });
        b.addView(technicalButton, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        addSlider(b, "曝光", "exposure");
        addSlider(b, "对比度", "contrast");
        addSlider(b, "高光", "highlights");
        addSlider(b, "阴影", "shadows");
        addSlider(b, "饱和度", "saturation");
        addSlider(b, "色温", "temperature");
        addSlider(b, "色调", "tint");
        scopes = new MediaScopes(a);
        scopes.setVisibility(View.GONE);
        b.addView(Ui.chipScroll(a, control("亮度波形", () -> showScope(false)), control("矢量示波", () -> showScope(true)),
                control("剪切提示", () -> { warnClips = !warnClips; requestPreview(); })),
                Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        b.addView(scopes, Ui.lp(-1, dp(110)));
        b.addView(Ui.chipScroll(a, control("RGB 曲线", this::editCurves), control("三向色轮", this::editWheels),
                control("分色 HSL", this::editHsl)), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        lutCard = Ui.vbox(a);
        lutCard.addView(Ui.text(a, "LUT 风格", 13, M3.ON_SURFACE, true),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, Ui.S1));
        lutCard.addView(Ui.caption(a, "在调色之后套用；不选 = 只做调色。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        strengthSlider = new Ui.Slider(a, "LUT 强度", "%", 0, 100, 5, 100, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                rememberSlider();
                lutStrength = value / 100f;
                requestPreview();
            }
        });
        strengthSlider.onSettled(() -> sliderRecorded = false);
        lutCard.addView(strengthSlider.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        b.addView(lutCard, new LinearLayout.LayoutParams(-1, -2));
        return b;
    }

    private LinearLayout buildPaneExport() {
        LinearLayout b = paneBody();
        b.addView(Ui.text(a, "输出", 13, M3.ON_SURFACE, true));
        b.addView(Ui.caption(a, "分辨率"), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, Ui.S1));
        sizeChips.clear();
        for (int i = 0; i < SIZE_NAMES.length; i++) {
            final int idx = i;
            Ui.Chip c = Ui.chip(a, SIZE_NAMES[i], i == sizeIdx);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    sizeIdx = idx;
                    for (int k = 0; k < sizeChips.size(); k++) sizeChips.get(k).setOn(k == sizeIdx);
                    updateSizeHint();
                    refreshEstimate();
                }
            });
            sizeChips.add(c);
        }
        b.addView(Ui.chipScroll(a, sizeChips.toArray(new View[0])), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        sizeHint = Ui.caption(a, "");
        b.addView(sizeHint, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        audioRow = new Ui.SwitchRow(a, "保留原声", "关掉后只混独立音频轨（没有音频片段则静音）", withAudio,
                new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton btn, boolean on) {
                if (syncing) return;
                withAudio = on;
                syncAudioSwitches();
                refreshEstimate();
                if (player != null) requestPreview();
                requestPreview();
            }
        });
        b.addView(audioRow.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        b.addView(Ui.label(a, "编码 · 8 bit"), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, Ui.S1));
        b.addView(new Ui.Segmented(a, new String[]{"H.264", "H.265"}, 0, i -> hevc = i == 1).view);
        b.addView(Ui.label(a, "帧率上限"), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, Ui.S1));
        b.addView(new Ui.Segmented(a, new String[]{"原速", "24", "25", "30", "60"}, 0,
                i -> frameLimit = new int[]{0, 24, 25, 30, 60}[i]).view);
        Ui.Slider rate = new Ui.Slider(a, "码率", "M", 0, 160, 1, 0, (v, user) -> { mbps = v; refreshEstimate(); });
        b.addView(rate.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        estimateView = Ui.caption(a, "0 = 自动码率");
        b.addView(estimateView, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        exportBtn = Ui.button(a, "开始导出", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { startExport(); }
        });
        exportBtn.setEnabled(false);
        exportBtn.setAlpha(0.45f);
        b.addView(exportBtn, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        exportBox = Ui.vbox(a);
        exportBox.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER, Ui.R_M));
        exportBox.setPadding(dp(12), dp(8), dp(12), dp(8));
        exportBox.setVisibility(View.GONE);
        LinearLayout exportRow = Ui.hbox(a);
        exportDot = Ui.dot(a, Ui.TONE_WARN, 8);
        exportRow.addView(exportDot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        exportLabel = Ui.text(a, "正在导出…", 13, M3.ON_SURFACE, false);
        exportLabel.setSingleLine(true);
        exportLabel.setEllipsize(TextUtils.TruncateAt.END);
        exportRow.addView(exportLabel, Ui.lpWeight(a, 0, -2, 1f, 8, 0, 0, 0));
        exportPct = Ui.num(a, "0%", 13, M3.PRIMARY);
        exportRow.addView(exportPct, new LinearLayout.LayoutParams(-2, -2));
        exportBox.addView(exportRow, new LinearLayout.LayoutParams(-1, -2));
        exportBar = Ui.progress(a, false);
        exportBar.setMax(100);
        exportBar.setProgress(0);
        exportBox.addView(exportBar, Ui.lpMargin(a, -1, dp(4), 0, Ui.S2, 0, 0));
        exportSpinner = Ui.progress(a, true);
        exportSpinner.setVisibility(View.GONE);
        exportBox.addView(exportSpinner, Ui.lpMargin(a, -1, dp(4), 0, Ui.S1, 0, 0));
        cancelBtn = Ui.button(a, "取消导出", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { cancelExport(); }
        });
        cancelBtn.setVisibility(View.GONE);
        exportBox.addView(cancelBtn, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        b.addView(exportBox, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        addProxyCard(b);
        updateSizeHint();
        return b;
    }

    private Ui.Slider xfSlider(LinearLayout parent, String label, int min, int max, int step, int def,
                               final java.util.function.IntConsumer apply) {
        Ui.Slider sl = new Ui.Slider(a, label, "", min, max, step, def, new Ui.OnSlider() {
            @Override public void onChanged(int value, boolean fromUser) {
                if (syncing) return;
                VideoEditModel.Overlay ov = selectedOverlay();
                if (ov == null) return;
                rememberSlider();
                apply.accept(value);
                requestPreview();
            }
        });
        sl.onSettled(() -> sliderRecorded = false);
        transformSliders.add(sl);
        parent.addView(sl.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        return sl;
    }

    // ==================== 选择 / 同步 ====================

    private VideoEditModel.Overlay selectedOverlay() {
        return overlaySel >= 0 && overlaySel < overlays.size() ? overlays.get(overlaySel) : null;
    }

    private static String trackName(int track) {
        return "轨道" + (VideoEditModel.overlayTrackId(track) + 1);
    }

    private VideoAudioClip selectedAudio() {
        return audioSel >= 0 && audioSel < audioClips.size() ? audioClips.get(audioSel) : null;
    }

    private VideoMotion.Transition transAt(int i) {
        return i >= 0 && i < transitions.size() ? transitions.get(i) : null;
    }

    /** 转场列表与主轨片段边界对齐：长度 = max(0, clips.size()-1)，缺失补 NONE。 */
    private void ensureTransitions() {
        int need = Math.max(0, timeline.clips.size() - 1);
        while (transitions.size() < need) transitions.add(new VideoMotion.Transition());
        while (transitions.size() > need) transitions.remove(transitions.size() - 1);
    }

    /** 预览 / 合成用：不含空隙的相接边界返回边界时间，有空隙返回 -1。 */
    private static long boundaryUsOf(List<VideoMainClip> clips, int i) {
        if (clips == null || i < 0 || i + 1 >= clips.size()) return -1L;
        long end = clips.get(i).endUs();
        long next = clips.get(i + 1).startUs;
        if (Math.abs(next - end) <= VideoMainTimeline.TOUCH_TOL_US) return Math.max(end, next);
        return -1L;
    }

    /** 预览用时间：把播放头夹在 [0, total-1]（time==total 时显示最后一帧而不是黑场）。 */
    private long playheadViewUs() {
        long total = timeline.totalUs();
        return total > 0L ? Math.max(0L, Math.min(playheadUs, total - 1L)) : 0L;
    }

    private int clipAtPlayhead() {
        return timeline.indexAt(playheadViewUs());
    }

    private long totalKeptUs() {
        return timeline.totalUs();
    }

    private long clampPlayhead(long t) {
        long total = timeline.totalUs();
        if (t < 0L) t = 0L;
        if (t > total) t = total;
        return t;
    }

    private void setPlayhead(long t) {
        playheadUs = clampPlayhead(t);
        active = clipAtPlayhead();
    }

    /** 当前编辑的转场边界下标：选中边界 > 选中主轨片段的右（或左）边界 > 播放头所在片段。 */
    private int currentBoundary() {
        int n = timeline.clips.size();
        if (n < 2) return -1;
        if (selKind == VideoEditUiTimeline.SEL_TRANSITION && selIndex >= 0 && selIndex < n - 1) return selIndex;
        if (selKind == VideoEditUiTimeline.SEL_MAIN && selIndex >= 0 && selIndex < n) {
            return selIndex < n - 1 ? selIndex : n - 2;
        }
        if (transSel >= 0 && transSel < n - 1) return transSel;
        int at = clipAtPlayhead();
        if (at >= 0) return Math.min(at, n - 2);
        return 0;
    }

    private VideoMotion.Transition transitionForEdit() {
        int b = currentBoundary();
        if (b < 0) return null;
        ensureTransitions();
        return b < transitions.size() ? transitions.get(b) : null;
    }

    /** 动画编辑对象：选中的轨道片段（ov.anim）> 选中的主轨片段（clip.anim）> 播放头所在主轨片段。 */
    private VideoMotion.Anim animForEdit() {
        if (selKind == VideoEditUiTimeline.SEL_OVERLAY) {
            VideoEditModel.Overlay ov = selectedOverlay();
            if (ov != null) {
                if (ov.anim == null) ov.anim = new VideoMotion.Anim();
                return ov.anim;
            }
        }
        int idx = -1;
        if (selKind == VideoEditUiTimeline.SEL_MAIN && selIndex >= 0 && selIndex < timeline.clips.size()) idx = selIndex;
        else idx = clipAtPlayhead();
        if (idx >= 0 && idx < timeline.clips.size()) {
            VideoMainClip c = timeline.clips.get(idx);
            if (c.anim == null) c.anim = new VideoMotion.Anim();
            return c.anim;
        }
        return null;
    }

    private void selectKind(int kind, int idx) {
        if (kind == VideoEditUiTimeline.SEL_MAIN) {
            if (idx < 0 || idx >= timeline.clips.size()) return;
            selKind = VideoEditUiTimeline.SEL_MAIN;
            selIndex = idx;
            active = idx;
            maskTarget = 0;
            anamTarget = 0;
        } else if (kind == VideoEditUiTimeline.SEL_OVERLAY) {
            if (idx < 0 || idx >= overlays.size()) return;
            selKind = VideoEditUiTimeline.SEL_OVERLAY;
            selIndex = idx;
            maskTarget = 1;
            anamTarget = 1;
        } else if (kind == VideoEditUiTimeline.SEL_AUDIO) {
            if (idx < 0 || idx >= audioClips.size()) return;
            selKind = VideoEditUiTimeline.SEL_AUDIO;
            selIndex = idx;
        } else if (kind == VideoEditUiTimeline.SEL_TRANSITION) {
            if (idx < 0 || idx + 1 >= timeline.clips.size()) return;
            selKind = VideoEditUiTimeline.SEL_TRANSITION;
            selIndex = idx;
            transSel = idx;
            maskTarget = 0;
            anamTarget = 0;
        } else {
            selKind = VideoEditUiTimeline.SEL_NONE;
            selIndex = -1;
        }
        overlaySel = selKind == VideoEditUiTimeline.SEL_OVERLAY ? selIndex : -1;
        audioSel = selKind == VideoEditUiTimeline.SEL_AUDIO ? selIndex : -1;
        syncAllUi();
    }

    private void syncAllUi() {
        if (pageCol == null) return;
        int n = timeline.clips.size();
        if (selKind == VideoEditUiTimeline.SEL_MAIN && (selIndex < 0 || selIndex >= n)) {
            selKind = VideoEditUiTimeline.SEL_NONE;
            selIndex = -1;
        }
        if (selKind == VideoEditUiTimeline.SEL_OVERLAY && (selIndex < 0 || selIndex >= overlays.size())) {
            selKind = VideoEditUiTimeline.SEL_NONE;
            selIndex = -1;
        }
        if (selKind == VideoEditUiTimeline.SEL_AUDIO && (selIndex < 0 || selIndex >= audioClips.size())) {
            selKind = VideoEditUiTimeline.SEL_NONE;
            selIndex = -1;
        }
        if (selKind == VideoEditUiTimeline.SEL_TRANSITION && (selIndex < 0 || selIndex >= Math.max(0, n - 1))) {
            selKind = VideoEditUiTimeline.SEL_NONE;
            selIndex = -1;
        }
        overlaySel = selKind == VideoEditUiTimeline.SEL_OVERLAY ? selIndex : -1;
        audioSel = selKind == VideoEditUiTimeline.SEL_AUDIO ? selIndex : -1;
        if (maskTarget == 1 && selectedOverlay() == null) maskTarget = 0;
        if (anamTarget == 1 && selectedOverlay() == null) anamTarget = 0;
        ensureTransitions();
        syncLayerUi();
        syncTransUi();
        syncAnimUi();
        rebuildOverlayList();
        rebuildAudioList();
        syncAudioUi();
        rebuildContextBar();
        relayoutTimeline();
    }

    private void rebuildContextBar() {
        if (ctxRow == null) return;
        ctxRow.removeAllViews();
        switch (selKind) {
            case VideoEditUiTimeline.SEL_MAIN:
                ctxRow.addView(ctxBtn("分割", Ui.BTN_SECONDARY, this::split));
                ctxRow.addView(ctxBtn("删除", Ui.BTN_GHOST, this::deleteActive));
                ctxRow.addView(ctxBtn("转场", Ui.BTN_GHOST, this::openTransForSelection));
                ctxRow.addView(ctxBtn("动画", Ui.BTN_GHOST, () -> { syncAnimUi(); switchPane(PANE_ANIM); }));
                ctxRow.addView(ctxBtn("复制片段", Ui.BTN_GHOST, this::duplicateActiveMainClip));
                ctxRow.addView(ctxBtn("添加片段", Ui.BTN_GHOST, this::addSegmentFromGap));
                break;
            case VideoEditUiTimeline.SEL_OVERLAY: {
                ctxRow.addView(ctxBtn("分割", Ui.BTN_SECONDARY, this::split));
                ctxRow.addView(ctxBtn("变换", Ui.BTN_GHOST, () -> switchPane(PANE_PIP)));
                ctxRow.addView(ctxBtn("遮罩", Ui.BTN_GHOST, () -> openPictureTarget(1)));
                ctxRow.addView(ctxBtn("变宽", Ui.BTN_GHOST, () -> openPictureTarget(1)));
                ctxRow.addView(ctxBtn("动画", Ui.BTN_GHOST, () -> { syncAnimUi(); switchPane(PANE_ANIM); }));
                ctxRow.addView(ctxBtn("上一层", Ui.BTN_GHOST, () -> moveOverlayLayer(1)));
                ctxRow.addView(ctxBtn("下一层", Ui.BTN_GHOST, () -> moveOverlayLayer(-1)));
                VideoEditModel.Overlay ov = selectedOverlay();
                ctxRow.addView(ctxBtn(ov != null && !ov.visible ? "显示" : "隐藏", Ui.BTN_GHOST, this::toggleOverlayVisible));
                ctxRow.addView(ctxBtn("删除", Ui.BTN_DANGER, this::removeSelectedOverlay));
                break;
            }
            case VideoEditUiTimeline.SEL_AUDIO:
                ctxRow.addView(ctxBtn("分割", Ui.BTN_SECONDARY, this::split));
                ctxRow.addView(ctxBtn("音量", Ui.BTN_GHOST, this::openAudioPane));
                ctxRow.addView(ctxBtn("淡入", Ui.BTN_GHOST, this::openAudioPane));
                ctxRow.addView(ctxBtn("淡出", Ui.BTN_GHOST, this::openAudioPane));
                ctxRow.addView(ctxBtn("删除", Ui.BTN_DANGER, this::removeSelectedAudio));
                break;
            case VideoEditUiTimeline.SEL_TRANSITION:
                ctxRow.addView(ctxBtn("转场设置", Ui.BTN_SECONDARY, () -> { syncTransUi(); switchPane(PANE_TRANS); }));
                for (int t = 0; t < VideoMotion.TRANSITION_NAMES.length; t++) {
                    final int type = t;
                    ctxRow.addView(ctxBtn(VideoMotion.TRANSITION_NAMES[t], Ui.BTN_GHOST, () -> setTransitionType(type)));
                }
                ctxRow.addView(ctxBtn("清除", Ui.BTN_GHOST, this::clearTransition));
                break;
            default:
                ctxRow.addView(ctxBtn("分割", Ui.BTN_SECONDARY, this::split));
                ctxRow.addView(ctxBtn("添加片段", Ui.BTN_GHOST, this::addSegmentFromGap));
                ctxRow.addView(ctxBtn("+ 轨道片段", Ui.BTN_GHOST, this::pickOverlay));
                ctxRow.addView(ctxBtn("+ 音频", Ui.BTN_GHOST, this::pickAudio));
                break;
        }
    }

    private void openTransForSelection() {
        if (timeline.clips.size() < 2) {
            toast("主轨只有一段：先「分割」切出相邻片段才能加转场");
            switchPane(PANE_TRANS);
            return;
        }
        if (selKind == VideoEditUiTimeline.SEL_MAIN && selIndex >= 0 && selIndex < timeline.clips.size()) {
            transSel = selIndex < timeline.clips.size() - 1 ? selIndex : timeline.clips.size() - 2;
        }
        switchPane(PANE_TRANS);
    }

    private void openPictureTarget(int target) {
        if (target == 1 && selectedOverlay() == null) { toast("先在时间线轨道上选中一个片段"); return; }
        maskTarget = target;
        anamTarget = target;
        switchPane(PANE_PICTURE);
    }

    private void openAudioPane() {
        switchPane(PANE_AUDIO);
    }

    // ---------- 转场 ----------

    private void setTransitionType(int type) {
        int b = currentBoundary();
        if (b < 0) { toast("主轨只有一段：先「分割」切出相邻片段才能加转场"); return; }
        if (timeline.boundaryUs(b) < 0) { toast("两段之间有空隙，相接后才能加转场"); return; }
        ensureTransitions();
        VideoMotion.Transition tr = transitions.get(b);
        if (tr.type == type) return;
        remember();
        tr.set(type, tr.durUs <= 0L ? VideoMotion.DEFAULT_TRANSITION_US : tr.durUs);
        syncTransUi();
        rebuildContextBar();
        requestPreview();
    }

    private void clearTransition() {
        int b = currentBoundary();
        if (b < 0) return;
        ensureTransitions();
        if (b >= transitions.size()) return;
        VideoMotion.Transition tr = transitions.get(b);
        if (tr.type == VideoMotion.TR_NONE && tr.durUs == VideoMotion.DEFAULT_TRANSITION_US) return;
        remember();
        tr.reset();
        syncTransUi();
        rebuildContextBar();
        requestPreview();
    }

    private void syncTransUi() {
        if (transTargetTv == null) return;
        ensureTransitions();
        int n = timeline.clips.size();
        int b = currentBoundary();
        syncing = true;
        try {
            if (b < 0) {
                transTargetTv.setText("主轨只有 " + n + " 段");
                for (int i = 0; i < transTypeChips.size(); i++) {
                    transTypeChips.get(i).setOn(i == VideoMotion.TR_NONE);
                    transTypeChips.get(i).setEnabled(false);
                }
                transDurSlider.setValue(Math.round(VideoMotion.DEFAULT_TRANSITION_US / 1000L));
                transDurSlider.setMuted(true);
                if (transHintTv != null) transHintTv.setText("主轨至少需要两段才能加转场：先用「分割」在播放头切一段。");
                return;
            }
            boolean gap = timeline.boundaryUs(b) < 0L;
            transTargetTv.setText("片段" + (b + 1) + " → 片段" + (b + 2) + (gap ? "（有空隙）" : ""));
            VideoMotion.Transition tr = transitions.get(b);
            for (int i = 0; i < transTypeChips.size(); i++) {
                transTypeChips.get(i).setOn(i == tr.type);
                transTypeChips.get(i).setEnabled(!gap);
            }
            transDurSlider.setValue((int) Math.round(tr.durUs / 1000.0));
            transDurSlider.setMuted(gap);
            if (gap) {
                if (transHintTv != null) transHintTv.setText("两段之间有空隙，相接后才能加转场（拖左段右端或右段左端到相接）。");
            } else {
                syncTransHintOnly();
            }
        } finally {
            syncing = false;
        }
        if (bar != null) bar.invalidate();
    }

    private void syncTransHintOnly() {
        if (transHintTv == null) return;
        ensureTransitions();
        int b = currentBoundary();
        if (b < 0 || b >= transitions.size() || b + 1 >= timeline.clips.size()) return;
        VideoMotion.Transition tr = transitions.get(b);
        long lenA = timeline.clips.get(b).durUs;
        long lenB = timeline.clips.get(b + 1).durUs;
        long eff = VideoMotion.transitionDurUs(tr, lenA, lenB);
        if (!tr.isOn()) {
            transHintTv.setText("当前无转场。可选叠化 / 闪黑 / 闪白，时长 0.2–2.0 秒。");
        } else if (eff <= 0L) {
            transHintTv.setText("相邻片段太短（" + secs(lenA) + "s / " + secs(lenB) + "s），转场不生效（需至少 0.1 秒）。");
        } else {
            transHintTv.setText("实际生效 " + secs(eff) + "s（相邻段 " + secs(lenA) + "s / " + secs(lenB)
                    + "s，上限 2.0s，不改变时间线总长）。");
        }
    }

    // ---------- 动画 ----------

    private void setAnimInType(int type) {
        VideoMotion.Anim an = animForEdit();
        if (an == null) { toast("先在时间线选中主轨片段或轨道片段"); return; }
        if (an.inType == type) return;
        remember();
        an.inType = type;
        if (type != VideoMotion.AN_NONE && an.inUs <= 0L) an.inUs = VideoMotion.DEFAULT_ANIM_US;
        an.normalize();
        syncAnimUi();
        if (bar != null) bar.invalidate();
        requestPreview();
    }

    private void setAnimOutType(int type) {
        VideoMotion.Anim an = animForEdit();
        if (an == null) { toast("先在时间线选中主轨片段或轨道片段"); return; }
        if (an.outType == type) return;
        remember();
        an.outType = type;
        if (type != VideoMotion.AN_NONE && an.outUs <= 0L) an.outUs = VideoMotion.DEFAULT_ANIM_US;
        an.normalize();
        syncAnimUi();
        if (bar != null) bar.invalidate();
        requestPreview();
    }

    private void clearAnim() {
        VideoMotion.Anim an = animForEdit();
        if (an == null) { toast("先在时间线选中主轨片段或轨道片段"); return; }
        if (!an.isOn()) return;
        remember();
        an.reset();
        syncAnimUi();
        if (bar != null) bar.invalidate();
        requestPreview();
    }

    private int animClipIndexForHint() {
        if (selKind == VideoEditUiTimeline.SEL_MAIN && selIndex >= 0 && selIndex < timeline.clips.size()) return selIndex;
        return clipAtPlayhead();
    }

    private void syncAnimUi() {
        if (animTargetTv == null) return;
        VideoEditModel.Overlay ov = selKind == VideoEditUiTimeline.SEL_OVERLAY ? selectedOverlay() : null;
        VideoMotion.Anim an = animForEdit();
        syncing = true;
        try {
            if (an == null) {
                animTargetTv.setText("未选中可加动画的对象");
                for (int i = 0; i < animInChips.size(); i++) { animInChips.get(i).setOn(false); animInChips.get(i).setEnabled(false); }
                for (int i = 0; i < animOutChips.size(); i++) { animOutChips.get(i).setOn(false); animOutChips.get(i).setEnabled(false); }
                animInDurSlider.setMuted(true);
                animOutDurSlider.setMuted(true);
            } else {
                if (ov != null) {
                    animTargetTv.setText("对象：" + trackName(ov.track) + " · " + ov.name);
                } else {
                    int idx = animClipIndexForHint();
                    animTargetTv.setText(idx >= 0
                            ? "对象：主轨片段" + (idx + 1) + "（" + secs(timeline.clips.get(idx).durUs) + "s）"
                            : "对象：把播放头移到主轨片段上或点选片段");
                }
                for (int i = 0; i < animInChips.size(); i++) { animInChips.get(i).setOn(i == an.inType); animInChips.get(i).setEnabled(true); }
                for (int i = 0; i < animOutChips.size(); i++) { animOutChips.get(i).setOn(i == an.outType); animOutChips.get(i).setEnabled(true); }
                animInDurSlider.setValue((int) Math.round(an.inUs / 1000.0));
                animOutDurSlider.setValue((int) Math.round(an.outUs / 1000.0));
                animInDurSlider.setMuted(an.inType == VideoMotion.AN_NONE);
                animOutDurSlider.setMuted(an.outType == VideoMotion.AN_NONE);
            }
        } finally {
            syncing = false;
        }
        syncAnimHintOnly();
        if (bar != null) bar.invalidate();
    }

    private void syncAnimHintOnly() {
        if (animHintTv == null) return;
        VideoMotion.Anim an = animForEdit();
        if (an == null) { animHintTv.setText("先在时间线选中主轨片段或轨道片段。"); return; }
        long clipDur;
        VideoEditModel.Overlay ov = selKind == VideoEditUiTimeline.SEL_OVERLAY ? selectedOverlay() : null;
        if (ov != null) {
            clipDur = ov.durUs;
        } else {
            int idx = animClipIndexForHint();
            clipDur = idx >= 0 ? timeline.clips.get(idx).durUs : 0L;
        }
        long inEff = VideoMotion.inDurUs(an, clipDur);
        long outEff = VideoMotion.outDurUs(an, clipDur);
        if (!an.isOn()) {
            animHintTv.setText("当前无动画。入场 / 出场可同时开启：alpha 相乘、缩放相乘、位移相加，时长不超过片段。");
        } else {
            animHintTv.setText("入场 " + (inEff > 0L ? secs(inEff) + "s" : "关") + " · 出场 "
                    + (outEff > 0L ? secs(outEff) + "s" : "关") + " · 片段长 " + secs(clipDur) + "s。");
        }
    }

    // ---------- 画面：遮罩 / 变宽 ----------

    private VideoEditModel.Mask currentMask() {
        if (maskTarget == 1) {
            VideoEditModel.Overlay o = selectedOverlay();
            if (o != null) return o.mask;
        }
        return v1Mask;
    }

    private float currentAnamorphic() {
        if (anamTarget == 1) {
            VideoEditModel.Overlay o = selectedOverlay();
            if (o != null) return o.anamorphic;
        }
        return anamorphic;
    }

    private void setAnamorphicTarget(float f) {
        float c = VideoEditModel.clampAnamorphic(f);
        if (anamTarget == 1 && selectedOverlay() != null) selectedOverlay().anamorphic = c;
        else anamorphic = c;
    }

    private static String maskTypeName(int type) {
        if (type == VideoEditModel.Mask.LINEAR) return "线性渐变";
        if (type == VideoEditModel.Mask.ELLIPSE) return "椭圆";
        if (type == VideoEditModel.Mask.RECT) return "矩形";
        return "无";
    }

    private void syncMaskHintOnly() {
        if (maskHintTv == null) return;
        VideoEditModel.Mask m = currentMask();
        VideoEditModel.Overlay ov = selectedOverlay();
        maskHintTv.setText("遮罩对象：" + (maskTarget == 1 && ov != null ? trackName(ov.track) + " · " + ov.name : "主轨 V1")
                + (m.type == VideoEditModel.Mask.NONE ? " · 当前无遮罩" : " · " + maskTypeName(m.type)));
    }

    private void syncAnamChipsOnly() {
        if (anamPresetChips.isEmpty()) return;
        float f = currentAnamorphic();
        float[] presets = {1.00f, 1.33f, 1.50f, 1.80f, 2.00f};
        for (int i = 0; i < anamPresetChips.size() && i < presets.length; i++) {
            anamPresetChips.get(i).setOn(Math.abs(f - presets[i]) <= 0.005f);
        }
    }

    private void syncAnamInfo() {
        if (anamNowTv == null) return;
        float f = currentAnamorphic();
        anamNowTv.setText("当前：" + VideoEditModel.anamorphicText(f));
        if (anamInfoTv == null) return;
        StringBuilder sb = new StringBuilder();
        if (anamTarget == 0) {
            int[] d = VideoEditModel.displaySize(Math.max(1, codedW), Math.max(1, codedH), mainRotation);
            sb.append("画布 ").append(codedW).append("×").append(codedH)
                    .append(d[0] != codedW ? "（显示 " + d[0] + "×" + d[1] + "，已交换宽高轴）" : "");
            if (VideoEditModel.anamorphicOff(f)) {
                sb.append(" · 关闭：画面铺满画布，与原导出一致");
            } else {
                sb.append(" · 按 ").append(VideoEditModel.anamorphicText(f)).append(" 还原：横向铺满，纵向按 1/")
                        .append(String.format(Locale.US, "%.2f", f)).append(" 适配，上下留黑边（不拉伸）");
            }
            if (detectedPasp >= 1.01f) {
                sb.append(" · 容器像素宽高比探测 ").append(String.format(Locale.US, "%.2f", detectedPasp))
                        .append("（仅建议，默认关闭）");
            }
        } else {
            VideoEditModel.Overlay ov = selectedOverlay();
            if (ov == null) {
                sb.append("未选中轨道片段");
            } else {
                int[] od = VideoEditModel.displaySize(Math.max(1, ov.srcW), Math.max(1, ov.srcH), ov.rotation);
                sb.append(trackName(ov.track)).append(" · ").append(ov.name).append(" · 源 ").append(od[0]).append("×").append(od[1])
                        .append(" · 按自然比例适配主轨画布后再套用变换与遮罩");
            }
        }
        anamInfoTv.setText(sb.toString());
    }

    /** 把模型状态写回画面 / 轨道片段面板控件（变换、遮罩、变宽、列表提示）。 */
    private void syncLayerUi() {
        if (xfHintTv == null || xfPosX == null) return;
        if (overlaySel >= overlays.size()) overlaySel = overlays.size() - 1;
        VideoEditModel.Overlay ov = selectedOverlay();
        if (maskTarget == 1 && ov == null) maskTarget = 0;
        if (anamTarget == 1 && ov == null) anamTarget = 0;
        syncing = true;
        try {
            boolean has = ov != null;
            for (int i = 0; i < transformSliders.size(); i++) transformSliders.get(i).setMuted(!has);
            if (has) {
                xfPosX.setValue(Math.round(ov.posX * 100f));
                xfPosY.setValue(Math.round(ov.posY * 100f));
                xfScale.setValue(Math.round(ov.scale * 100f));
                xfRot.setValue(Math.round(ov.rotationDeg));
                xfOpacity.setValue(Math.round(ov.opacity * 100f));
                xfVisible.setChecked(ov.visible);
                xfHintTv.setText("正在编辑：" + trackName(ov.track) + " · " + ov.name
                        + "（第 " + (overlaySel + 1) + "/" + overlays.size() + " 段）"
                        + (ov.visible ? "" : " · 已隐藏"));
            } else {
                xfHintTv.setText("未选中轨道片段：在时间线轨道行点选片段，或点「+ 添加轨道片段」。");
            }
            VideoEditModel.Mask m = currentMask();
            for (int i = 0; i < maskTargetChips.size(); i++) maskTargetChips.get(i).setOn(i == maskTarget);
            for (int i = 0; i < maskTypeChips.size(); i++) maskTypeChips.get(i).setOn(i == m.type);
            if (maskSliders.size() >= 11) {
                int k = 0;
                maskSliders.get(k++).setValue(Math.round(m.angleDeg));
                maskSliders.get(k++).setValue(Math.round(m.pos * 100f));
                maskSliders.get(k++).setValue(Math.round(m.cx * 100f));
                maskSliders.get(k++).setValue(Math.round(m.cy * 100f));
                maskSliders.get(k++).setValue(Math.round(m.rx * 100f));
                maskSliders.get(k++).setValue(Math.round(m.ry * 100f));
                maskSliders.get(k++).setValue(Math.round(m.cx * 100f));
                maskSliders.get(k++).setValue(Math.round(m.cy * 100f));
                maskSliders.get(k++).setValue(Math.round(m.hw * 100f));
                maskSliders.get(k++).setValue(Math.round(m.hh * 100f));
                maskSliders.get(k++).setValue(Math.round(m.feather * 100f));
            }
            maskInvert.setChecked(m.invert);
            boolean none = m.type == VideoEditModel.Mask.NONE;
            maskLinearBox.setVisibility(m.type == VideoEditModel.Mask.LINEAR ? View.VISIBLE : View.GONE);
            maskEllipseBox.setVisibility(m.type == VideoEditModel.Mask.ELLIPSE ? View.VISIBLE : View.GONE);
            maskRectBox.setVisibility(m.type == VideoEditModel.Mask.RECT ? View.VISIBLE : View.GONE);
            maskParamBox.setVisibility(none ? View.GONE : View.VISIBLE);
            for (int i = 0; i < anamTargetChips.size(); i++) anamTargetChips.get(i).setOn(i == anamTarget);
            syncAnamChipsOnly();
            anamSlider.setValue(Math.round(currentAnamorphic() * 100f));
            if (anamSuggestChip != null) {
                float suggested = VideoEditModel.suggestedAnamorphic(detectedPasp);
                boolean canSuggest = detectedPasp >= 1.02f && !VideoEditModel.anamorphicOff(suggested)
                        && Math.abs(anamorphic - suggested) > 0.005f;
                anamSuggestChip.setVisibility(canSuggest ? View.VISIBLE : View.GONE);
                if (canSuggest) {
                    anamSuggestChip.setText("主轨：检测到 " + VideoEditModel.anamorphicText(suggested)
                            + " 变形镜头 · 点击启用变宽还原");
                }
            }
            if (overlayInfoTv != null) {
                if (overlays.isEmpty()) {
                    overlayInfoTv.setText("还没有轨道片段：点「+ 添加轨道片段」从当前素材 / 本机视频 / 系统文件添加；主轨上方依次是轨道1、轨道2…，同一轨道可放多个不重叠片段。");
                } else {
                    StringBuilder sb = new StringBuilder("轨道片段 " + overlays.size() + " 段 · "
                            + VideoEditModel.overlayTrackCount(overlays) + " 条轨道");
                    if (ov != null) {
                        sb.append(" · 选中：").append(trackName(ov.track)).append(" · ").append(ov.name)
                                .append(" · ").append(secs(ov.startUs)).append("s 起 / 长 ").append(secs(ov.durUs)).append("s")
                                .append(ov.visible ? "" : " · 已隐藏");
                    }
                    sb.append(" · 原声静音不混音");
                    overlayInfoTv.setText(sb.toString());
                }
            }
            if (ovVisBtn != null) ovVisBtn.setText(has && !ov.visible ? "显示选中" : "隐藏选中");
        } finally {
            syncing = false;
        }
        syncMaskHintOnly();
        syncAnamInfo();
        if (bar != null) bar.invalidate();
    }

    // ---------- 轨道片段 / 音频列表与控件同步 ----------

    private void syncAudioSwitches() {
        boolean prev = syncing;
        syncing = true;
        try {
            if (audioRow != null) audioRow.setChecked(withAudio);
            if (audioRowAudio != null) audioRowAudio.setChecked(withAudio);
        } finally {
            syncing = prev;
        }
    }

    private void syncAudioUi() {
        if (audioHintTv == null) return;
        if (audioSel >= audioClips.size()) audioSel = audioClips.size() - 1;
        VideoAudioClip c = selectedAudio();
        syncing = true;
        try {
            audVolSlider.setMuted(c == null);
            audFadeInSlider.setMuted(c == null);
            audFadeOutSlider.setMuted(c == null);
            if (c != null) {
                audVolSlider.setValue(Math.round(c.volume * 100f));
                audFadeInSlider.setValue((int) Math.round(c.fadeInUs / 1000.0));
                audFadeOutSlider.setValue((int) Math.round(c.fadeOutUs / 1000.0));
            }
        } finally {
            syncing = false;
        }
        syncAudioSwitches();
        StringBuilder sb = new StringBuilder();
        if (audioClips.isEmpty()) {
            sb.append("还没有音频片段：点「+ 添加音频」从本机视频（提取音轨）或系统文件选择。");
        } else {
            sb.append("音频 ").append(audioClips.size()).append(" 段");
            if (c != null) {
                sb.append(" · 选中：").append(c.name).append(" · ").append(secs(c.startUs)).append("s 起 / 长 ")
                        .append(secs(c.durUs)).append("s · 音量 ").append(Math.round(c.volume * 100f)).append("%");
            }
        }
        if (!originalSound) sb.append(" · 主轨无原声音轨");
        audioHintTv.setText(sb.toString());
        if (bar != null) bar.invalidate();
    }

    private TextView listBtn(String s, final Runnable r) {
        TextView t = Ui.text(a, s, 11f, M3.ON_SURFACE_VARIANT, false);
        t.setGravity(Gravity.CENTER);
        t.setMinWidth(dp(36));
        t.setMinHeight(dp(40));
        t.setPadding(dp(4), 0, dp(4), 0);
        t.setClickable(true);
        t.setFocusable(true);
        t.setBackground(Ui.bg(a, 0x00000000, Ui.R_BTN));
        t.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (r != null) r.run(); }
        });
        return t;
    }

    private void rebuildOverlayList() {
        if (ovListBox == null) return;
        ovListBox.removeAllViews();
        if (overlays.isEmpty()) {
            ovListBox.addView(Ui.caption(a, "还没有轨道片段：点「+ 添加轨道片段」可从当前素材或本机视频 / 系统文件选择；主轨上方是轨道1、轨道2…，每轨可放多个不重叠片段，序号越大画面越靠上。"),
                    Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, Ui.S2));
            return;
        }
        List<Integer> order = new ArrayList<Integer>();
        for (int i = 0; i < overlays.size(); i++) order.add(i);
        Collections.sort(order, new Comparator<Integer>() {
            @Override public int compare(Integer ia, Integer ib) {
                VideoEditModel.Overlay a = overlays.get(ia), b = overlays.get(ib);
                int ta = a == null ? 0 : VideoEditModel.overlayTrackId(a.track);
                int tb = b == null ? 0 : VideoEditModel.overlayTrackId(b.track);
                if (ta != tb) return tb - ta;               // 上方轨道（序号大）排前面
                long sa = a == null ? 0L : a.startUs, sb = b == null ? 0L : b.startUs;
                if (sa != sb) return sa < sb ? -1 : 1;      // 同轨按时间先后
                return ia - ib;
            }
        });
        for (int pos = 0; pos < order.size(); pos++) {
            final int idx = order.get(pos);
            VideoEditModel.Overlay ov = overlays.get(idx);
            if (ov == null) continue;
            final boolean on = selKind == VideoEditUiTimeline.SEL_OVERLAY && selIndex == idx;
            LinearLayout row = Ui.hbox(a);
            row.setBackground(Ui.bg(a, on ? M3.SURFACE_CONTAINER_HIGH : 0x00000000, Ui.R_BTN));
            row.setMinimumHeight(dp(42));
            TextView name = Ui.text(a, trackName(ov.track) + " · " + (ov.name == null ? "" : ov.name)
                            + " · " + secs(ov.startUs) + "s起/长" + secs(ov.durUs) + "s" + (ov.visible ? "" : " · 隐藏"),
                    11.5f, on ? M3.ON_SURFACE : M3.ON_SURFACE_VARIANT, on);
            Ui.oneLine(name);
            name.setPadding(dp(6), 0, dp(6), 0);
            name.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { selectKind(VideoEditUiTimeline.SEL_OVERLAY, idx); }
            });
            row.addView(name, new LinearLayout.LayoutParams(0, dp(40), 1f));
            row.addView(listBtn("上一层", () -> moveOverlay(idx, 1)));
            row.addView(listBtn("下一层", () -> moveOverlay(idx, -1)));
            row.addView(listBtn(ov.visible ? "隐藏" : "显示", () -> toggleOverlayVisibleAt(idx)));
            row.addView(listBtn("删", () -> removeOverlayAt(idx)));
            ovListBox.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        }
    }

    private void rebuildAudioList() {
        if (audioListBox == null) return;
        audioListBox.removeAllViews();
        if (audioClips.isEmpty()) {
            audioListBox.addView(Ui.caption(a, "还没有音频片段：点「+ 添加音频」从 Pictures/LumixHub 视频（提取音轨）或系统文件选择音频 / 视频。"),
                    Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, Ui.S2));
            return;
        }
        for (int i = 0; i < audioClips.size(); i++) {
            final int idx = i;
            VideoAudioClip c = audioClips.get(i);
            final boolean on = selKind == VideoEditUiTimeline.SEL_AUDIO && selIndex == i;
            LinearLayout row = Ui.hbox(a);
            row.setBackground(Ui.bg(a, on ? M3.SURFACE_CONTAINER_HIGH : 0x00000000, Ui.R_BTN));
            row.setMinimumHeight(dp(42));
            TextView name = Ui.text(a, "音频" + (i + 1) + " · " + c.name + " · " + secs(c.startUs) + "s起/长"
                            + secs(c.durUs) + "s · 音量" + Math.round(c.volume * 100f) + "%",
                    11.5f, on ? M3.ON_SURFACE : M3.ON_SURFACE_VARIANT, on);
            Ui.oneLine(name);
            name.setPadding(dp(6), 0, dp(6), 0);
            name.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { selectKind(VideoEditUiTimeline.SEL_AUDIO, idx); }
            });
            row.addView(name, new LinearLayout.LayoutParams(0, dp(40), 1f));
            row.addView(listBtn("删", () -> removeAudioAt(idx)));
            audioListBox.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        }
    }

    // ==================== 轨道片段操作 ====================

    private void resetOverlayTransform() {
        VideoEditModel.Overlay ov = selectedOverlay();
        if (ov == null) { toast("先在时间线轨道上选中一个片段"); return; }
        remember();
        ov.posX = 0f;
        ov.posY = 0f;
        ov.scale = 1f;
        ov.rotationDeg = 0f;
        ov.opacity = 1f;
        syncLayerUi();
        requestPreview();
    }

    private void resetOverlayMask() {
        VideoEditModel.Overlay ov = selectedOverlay();
        if (ov == null) { toast("先在时间线轨道上选中一个片段"); return; }
        remember();
        ov.mask.reset();
        maskTarget = 1;
        syncLayerUi();
        requestPreview();
    }

    /** 把指定轨道片段上移 / 下移一条轨道（dir > 0 向上、画面更靠上）；目标轨该时段被占用则不动。 */
    private void moveOverlay(int idx, int dir) {
        if (idx < 0 || idx >= overlays.size()) return;
        VideoEditModel.Overlay ov = overlays.get(idx);
        if (ov == null) return;
        int cur = VideoEditModel.overlayTrackId(ov.track);
        int target = cur + dir;
        if (target < 0) { toast("已经在最下层轨道（轨道1）"); return; }
        if (target >= VideoEditModel.MAX_OVERLAY_TRACKS) {
            toast("轨道已达上限（最多 " + VideoEditModel.MAX_OVERLAY_TRACKS + " 条）");
            return;
        }
        if (!VideoEditModel.overlayTrackFree(overlays, idx, target, ov.startUs, ov.durUs)) {
            toast(trackName(target) + "该位置已有片段，无法移入");
            return;
        }
        remember();
        ov.track = target;   // 仅换轨，起点不变（目标轨该位置已验证空闲）
        selectKind(VideoEditUiTimeline.SEL_OVERLAY, idx);
        requestPreview();
        setStatus(Ui.TONE_OK, dir > 0 ? "已移到" + trackName(target) + "（更靠上，盖住下层）"
                : "已移到" + trackName(target) + "（更靠下，被上层盖住）");
    }

    private void moveOverlayLayer(int dir) {
        if (selectedOverlay() == null) { toast("先在时间线轨道上选中一个片段"); return; }
        moveOverlay(overlaySel, dir);
    }

    private void toggleOverlayVisibleAt(int idx) {
        if (idx < 0 || idx >= overlays.size()) return;
        remember();
        VideoEditModel.Overlay ov = overlays.get(idx);
        ov.visible = !ov.visible;
        syncAllUi();
        requestPreview();
    }

    private void toggleOverlayVisible() {
        if (selectedOverlay() == null) { toast("先在时间线轨道上选中一个片段"); return; }
        toggleOverlayVisibleAt(overlaySel);
    }

    private void removeOverlayAt(int idx) {
        if (idx < 0 || idx >= overlays.size()) return;
        remember();
        stopPlayback(false);
        overlays.remove(idx);
        clearLayerFrames();
        if (selKind == VideoEditUiTimeline.SEL_OVERLAY) {
            if (overlays.isEmpty()) { selKind = VideoEditUiTimeline.SEL_NONE; selIndex = -1; }
            else selIndex = Math.min(idx, overlays.size() - 1);
        }
        syncAllUi();
        requestPreview();
        updateSegText();
        if (bar != null) bar.invalidate();
        setStatus(Ui.TONE_OK, overlays.isEmpty() ? "已删除轨道片段（只剩主轨）" : "已删除轨道片段，还剩 " + overlays.size() + " 段");
    }

    private void removeSelectedOverlay() {
        if (selectedOverlay() == null) { toast("先在时间线轨道上选中一个片段"); return; }
        removeOverlayAt(overlaySel);
    }

    private List<File> libraryVideos() {
        final List<File> vids = new ArrayList<File>();
        File dir = com.fish.lumixhub.wifi.LumixCam.defaultDir();
        File[] fs = dir == null ? null : dir.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f == null || !f.isFile() || f.length() < 4096L) continue;
                if (ShareUtil.isVideoName(f.getName())) vids.add(f);
            }
        }
        Collections.sort(vids, new Comparator<File>() {
            @Override public int compare(File x, File y) { return Long.compare(y.lastModified(), x.lastModified()); }
        });
        if (vids.size() > 30) vids.subList(30, vids.size()).clear();
        return vids;
    }

    /** 当前主轨的原始素材文件（用于同一素材添加到轨道 / 独立音频轨；不拿代理或草稿工作副本）。 */
    private File currentMainSourceFile() {
        if (video != null && video.isFile()) return video;
        if (editFile != null && editFile.isFile()) return editFile;
        return null;
    }

    private void pickOverlay() {
        stopPlayback(false);
        if (!loaded) { toast("视频还没加载完"); return; }
        final File cur = currentMainSourceFile();
        final List<File> vids = libraryVideos();
        if (cur != null) {
            for (int i = vids.size() - 1; i >= 0; i--) {
                if (vids.get(i) != null && vids.get(i).getAbsolutePath().equals(cur.getAbsolutePath())) vids.remove(i);
            }
        }
        final boolean hasCur = cur != null;
        final int extra = hasCur ? 1 : 0;
        final int nVid = vids.size();
        final String[] items = new String[nVid + extra + 1];
        int p = 0;
        if (hasCur) items[p++] = "当前素材 · " + cur.getName() + "（添加到轨道 · 可重复使用）";
        for (int i = 0; i < nVid; i++) items[p++] = "视频 · " + vids.get(i).getName();
        items[p] = "从系统文件选择视频…";
        UiDialog.scrollSheet(a, "轨道 · 选择视频（同一素材可添加到多条轨道）", items, null, new UiDialog.OnPick() {
            @Override public void onPicked(int index) {
                if (hasCur && index == 0) { addOverlayFile(cur); return; }
                int vi = index - extra;
                if (vi >= 0 && vi < nVid) { addOverlayFile(vids.get(vi)); return; }
                pickOverlayFromSystem();
            }
        });
    }

    private void pickOverlayFromSystem() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("video/*");
            a.startActivityForResult(Intent.createChooser(i, "选择轨道片段视频"), REQ_OVERLAY);
        } catch (Throwable t) {
            toast("打不开系统文件选择器：" + t.getMessage());
        }
    }

    /** 后台探测时长 / 尺寸 / 旋转，然后在当前播放头处加入一个轨道片段（自动找空闲轨道，不自动拉伸填满）。 */
    private void addOverlayFile(final File f) {
        if (f == null || !f.isFile()) { toast("轨道片段文件不存在"); return; }
        if (!loaded) { toast("视频还没加载完"); return; }
        new Thread(new Runnable() {
            @Override public void run() {
                int w = 0, h = 0, rot = 0;
                long dur = 0L;
                android.media.MediaExtractor ex = new android.media.MediaExtractor();
                try {
                    ex.setDataSource(f.getAbsolutePath());
                    for (int i = 0; i < ex.getTrackCount(); i++) {
                        android.media.MediaFormat mf = ex.getTrackFormat(i);
                        String mime = mf.getString(android.media.MediaFormat.KEY_MIME);
                        if (mime == null || !mime.startsWith("video/")) continue;
                        try { w = mf.getInteger(android.media.MediaFormat.KEY_WIDTH); } catch (Throwable ignored) { }
                        try { h = mf.getInteger(android.media.MediaFormat.KEY_HEIGHT); } catch (Throwable ignored) { }
                        try {
                            if (mf.containsKey(android.media.MediaFormat.KEY_ROTATION))
                                rot = mf.getInteger(android.media.MediaFormat.KEY_ROTATION);
                        } catch (Throwable ignored) { }
                        try {
                            if (mf.containsKey(android.media.MediaFormat.KEY_DURATION))
                                dur = mf.getLong(android.media.MediaFormat.KEY_DURATION);
                        } catch (Throwable ignored) { }
                        break;
                    }
                } catch (Throwable ignored) {
                } finally { try { ex.release(); } catch (Throwable ignored) { } }
                if (w <= 0 || h <= 0 || dur <= 0L || rot == 0) {
                    MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                    try {
                        mmr.setDataSource(f.getAbsolutePath());
                        if (w <= 0 || h <= 0) {
                            try { w = Integer.parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)); } catch (Throwable ignored) { }
                            try { h = Integer.parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)); } catch (Throwable ignored) { }
                        }
                        if (rot == 0) {
                            try { rot = Integer.parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)); } catch (Throwable ignored) { }
                        }
                        if (dur <= 0L) {
                            try { dur = Long.parseLong(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)) * 1000L; } catch (Throwable ignored) { }
                        }
                    } catch (Throwable ignored) {
                    } finally { try { mmr.release(); } catch (Throwable ignored) { } }
                }
                final int fw = w, fh = h, fro = rot;
                final long fdur = dur;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        if (fw <= 0 || fh <= 0 || fdur <= 0L) { toast("读不出这个视频的尺寸或时长，换一段试试"); return; }
                        if (fdur < VideoEditModel.MIN_OVERLAY_US) { toast("这段视频太短了（至少 0.2 秒）"); return; }
                        VideoEditModel.Overlay ov = VideoEditModel.createOverlay(f.getAbsolutePath(), f.getName(),
                                fw, fh, fro, fdur, totalKeptUs(), playheadUs);
                        int track = VideoEditModel.overlayFreeTrackFor(overlays, ov.startUs, ov.durUs);
                        if (track < 0) {
                            toast("轨道已满（最多 " + VideoEditModel.MAX_OVERLAY_TRACKS + " 条），请先在已有轨道留出空位");
                            return;
                        }
                        remember();
                        stopPlayback(false);
                        ov.track = track;
                        overlays.add(ov);
                        ensureOverlayThumb(f.getAbsolutePath(), ov.srcInUs);
                        selectKind(VideoEditUiTimeline.SEL_OVERLAY, overlays.size() - 1);
                        updateSegText();
                        switchPane(PANE_PIP);
                        requestPreview();
                        setStatus(Ui.TONE_OK, "已添加轨道片段：" + f.getName() + " · 放在 " + trackName(track)
                                + " · 可拖动改起点 / 上下拖换轨 / 裁两端");
                    }
                });
            }
        }, "vedit-ov-probe").start();
    }

    /** MainActivity.onActivityResult 转发：叠加片段（REQ_OVERLAY）与独立音频（REQ_AUDIO）的系统文件选择。 */
    public static void onActivityResult(int requestCode, int resultCode, Intent data) {
        final VideoEditPage page = I;
        if (page == null || page.closed) return;
        if (requestCode == REQ_OVERLAY) {
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
            final Uri uri = data.getData();
            final Activity act = page.a;
            page.toast("正在导入轨道片段…");
            new Thread(new Runnable() {
                @Override public void run() {
                    InputStream in = null;
                    FileOutputStream fos = null;
                    try {
                        in = act.getContentResolver().openInputStream(uri);
                        if (in == null) throw new Exception("读不到文件");
                        final File dst = new File(act.getCacheDir(), "overlay_" + System.currentTimeMillis() + ".mp4");
                        fos = new FileOutputStream(dst);
                        byte[] buf = new byte[256 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                        fos.close(); fos = null;
                        in.close(); in = null;
                        page.ui.post(new Runnable() {
                            @Override public void run() { if (!page.closed) page.addOverlayFile(dst); }
                        });
                    } catch (final Throwable t) {
                        try { if (fos != null) fos.close(); } catch (Throwable ignored) { }
                        try { if (in != null) in.close(); } catch (Throwable ignored) { }
                        page.ui.post(new Runnable() {
                            @Override public void run() {
                                if (!page.closed) page.toast("导入轨道片段失败：" + (t.getMessage() == null ? String.valueOf(t) : t.getMessage()));
                            }
                        });
                    }
                }
            }, "vedit-ov-import").start();
            return;
        }
        if (requestCode == REQ_AUDIO) {
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
            final Uri uri = data.getData();
            final Activity act = page.a;
            page.toast("正在导入音频…");
            new Thread(new Runnable() {
                @Override public void run() {
                    InputStream in = null;
                    FileOutputStream fos = null;
                    try {
                        String mime = null;
                        try { mime = act.getContentResolver().getType(uri); } catch (Throwable ignored) { }
                        if (mime == null || (!mime.startsWith("audio/") && !mime.startsWith("video/"))) {
                            try { mime = data.getType(); } catch (Throwable ignored) { }
                        }
                        boolean video = mime != null && mime.startsWith("video/");
                        String ext = video ? ".mp4" : ".m4a";
                        String display = "导入音频";
                        try {
                            android.database.Cursor cur = act.getContentResolver().query(uri,
                                    new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null);
                            if (cur != null) {
                                try {
                                    if (cur.moveToFirst()) {
                                        String dn = cur.getString(0);
                                        if (dn != null && dn.length() > 0) display = dn;
                                    }
                                } finally { cur.close(); }
                            }
                        } catch (Throwable ignored) { }
                        in = act.getContentResolver().openInputStream(uri);
                        if (in == null) throw new Exception("读不到文件");
                        final File dst = new File(act.getCacheDir(), "audio_" + System.currentTimeMillis() + ext);
                        fos = new FileOutputStream(dst);
                        byte[] buf = new byte[256 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                        fos.close(); fos = null;
                        in.close(); in = null;
                        final String fname = display;
                        page.ui.post(new Runnable() {
                            @Override public void run() { if (!page.closed) page.addAudioFile(dst, fname); }
                        });
                    } catch (final Throwable t) {
                        try { if (fos != null) fos.close(); } catch (Throwable ignored) { }
                        try { if (in != null) in.close(); } catch (Throwable ignored) { }
                        page.ui.post(new Runnable() {
                            @Override public void run() {
                                if (!page.closed) page.toast("导入音频失败：" + (t.getMessage() == null ? String.valueOf(t) : t.getMessage()));
                            }
                        });
                    }
                }
            }, "vedit-au-import").start();
        }
    }

    // ==================== 音频轨操作 ====================

    private void pickAudio() {
        stopPlayback(false);
        if (!loaded) { toast("视频还没加载完"); return; }
        final File cur = currentMainSourceFile();
        final List<File> vids = libraryVideos();
        if (cur != null) {
            for (int i = vids.size() - 1; i >= 0; i--) {
                if (vids.get(i) != null && vids.get(i).getAbsolutePath().equals(cur.getAbsolutePath())) vids.remove(i);
            }
        }
        final boolean hasCur = cur != null;
        final int extra = hasCur ? 1 : 0;
        final int nVid = vids.size();
        final String[] items = new String[nVid + extra + 1];
        int p = 0;
        if (hasCur) items[p++] = "当前素材 · " + cur.getName() + "（提取原声到独立音频轨）";
        for (int i = 0; i < nVid; i++) items[p++] = "视频 · " + vids.get(i).getName() + "（提取音轨）";
        items[p] = "从系统文件选择音频 / 视频…";
        UiDialog.scrollSheet(a, "添加音频 · 同一素材可提取原声 / 系统文件", items, null, new UiDialog.OnPick() {
            @Override public void onPicked(int index) {
                if (hasCur && index == 0) { addAudioFile(cur, cur.getName()); return; }
                int vi = index - extra;
                if (vi >= 0 && vi < nVid) { File f = vids.get(vi); addAudioFile(f, f.getName()); return; }
                pickAudioFromSystem();
            }
        });
    }

    private void pickAudioFromSystem() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/*"});
            a.startActivityForResult(Intent.createChooser(i, "选择音频或视频"), REQ_AUDIO);
        } catch (Throwable t) {
            toast("打不开系统文件选择器：" + t.getMessage());
        }
    }

    /** 探测音频时长：优先真实音轨；纯视频容器没有音轨时返回 0（拒绝添加）。 */
    private static long probeAudioDuration(File f) {
        long dur = 0L;
        boolean hasAudioTrack = false, hasVideoTrack = false;
        long videoDur = 0L;
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                android.media.MediaFormat mf = ex.getTrackFormat(i);
                String mime = mf.getString(android.media.MediaFormat.KEY_MIME);
                if (mime == null) continue;
                long d = 0L;
                try {
                    if (mf.containsKey(android.media.MediaFormat.KEY_DURATION)) d = mf.getLong(android.media.MediaFormat.KEY_DURATION);
                } catch (Throwable ignored) { }
                if (mime.startsWith("audio/")) {
                    hasAudioTrack = true;
                    if (d > dur) dur = d;
                } else if (mime.startsWith("video/")) {
                    hasVideoTrack = true;
                    if (d > videoDur) videoDur = d;
                }
            }
        } catch (Throwable ignored) {
        } finally { try { ex.release(); } catch (Throwable ignored) { } }
        if (hasVideoTrack && !hasAudioTrack) return 0L;   // 这段视频没有音轨
        if (dur <= 0L) dur = videoDur;
        if (dur <= 0L) {
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(f.getAbsolutePath());
                String has = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO);
                if (hasVideoTrack && has != null && !"yes".equalsIgnoreCase(has.trim())) return 0L;
                String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) dur = Long.parseLong(d.trim()) * 1000L;
            } catch (Throwable ignored) {
            } finally { try { mmr.release(); } catch (Throwable ignored) { } }
        }
        return Math.max(0L, dur);
    }

    /** 后台探测时长后在当前播放头处加入独立音频片段；播放头在末尾 / 空隙导致剩余不足时拒绝。 */
    private void addAudioFile(final File f, final String displayName) {
        if (f == null || !f.isFile()) { toast("音频文件不存在"); return; }
        if (!loaded) { toast("视频还没加载完"); return; }
        new Thread(new Runnable() {
            @Override public void run() {
                final long dur = probeAudioDuration(f);
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        if (dur <= 0L) { toast("读不出这个音频的时长（或该视频没有音轨），已取消添加"); return; }
                        if (dur < MIN_AUDIO_US) { toast("音频太短了（至少 0.1 秒）"); return; }
                        long total = totalKeptUs();
                        if (total <= 0L) { toast("时间线里没有主轨片段，无法添加音频"); return; }
                        VideoAudioClip c = VideoAudioClip.create(f.getAbsolutePath(),
                                displayName == null || displayName.isEmpty() ? f.getName() : displayName,
                                dur, playheadUs, total);
                        if (c.durUs <= 0L) { toast("请先把播放头移到时间线内"); return; }
                        if (c.durUs < MIN_AUDIO_US) { toast("请先把播放头移到时间线内（播放头太靠近末尾，剩余不足 0.1 秒）"); return; }
                        remember();
                        stopPlayback(false);
                        audioClips.add(c);
                        selectKind(VideoEditUiTimeline.SEL_AUDIO, audioClips.size() - 1);
                        switchPane(PANE_AUDIO);
                        requestPreview();
                        setStatus(Ui.TONE_OK, "已添加音频：" + c.name + " · " + secs(c.startUs) + "s 起，长 "
                                + secs(c.durUs) + "s（可拖动改起点 / 裁两端）");
                    }
                });
            }
        }, "vedit-au-probe").start();
    }

    private void removeAudioAt(int idx) {
        if (idx < 0 || idx >= audioClips.size()) return;
        remember();
        stopPlayback(false);
        audioClips.remove(idx);
        if (selKind == VideoEditUiTimeline.SEL_AUDIO) {
            if (audioClips.isEmpty()) { selKind = VideoEditUiTimeline.SEL_NONE; selIndex = -1; }
            else selIndex = Math.min(idx, audioClips.size() - 1);
        }
        syncAllUi();
        requestPreview();
        updateSegText();
        setStatus(Ui.TONE_OK, audioClips.isEmpty() ? "已删除音频片段" : "已删除音频片段，还剩 " + audioClips.size() + " 段");
    }

    private void removeSelectedAudio() {
        if (selectedAudio() == null) { toast("先在时间线音频轨选中一个片段"); return; }
        removeAudioAt(audioSel);
    }

    private void applyAudioMove(int idx, long wantStart) {
        if (idx < 0 || idx >= audioClips.size()) return;
        VideoAudioClip c = audioClips.get(idx);
        long total = totalKeptUs();
        long max = Math.max(0L, total - c.durUs);
        c.startUs = Math.max(0L, Math.min(wantStart, max));
    }

    private void applyAudioTrimLeft(int idx, long wantStart) {
        if (idx < 0 || idx >= audioClips.size()) return;
        VideoAudioClip c = audioClips.get(idx);
        long delta = wantStart - c.startUs;
        long minDelta = Math.max(-c.startUs, -c.srcInUs);
        long maxDelta = c.durUs - MIN_AUDIO_US;
        if (maxDelta < minDelta) maxDelta = minDelta;
        if (delta < minDelta) delta = minDelta;
        if (delta > maxDelta) delta = maxDelta;
        c.startUs += delta;
        c.srcInUs += delta;
        c.durUs -= delta;
    }

    private void applyAudioTrimRight(int idx, long wantEnd) {
        if (idx < 0 || idx >= audioClips.size()) return;
        VideoAudioClip c = audioClips.get(idx);
        long maxDur = c.srcDurUs > 0L ? c.srcDurUs - c.srcInUs : c.durUs;
        long remTotal = totalKeptUs() - c.startUs;
        if (remTotal > 0L) maxDur = Math.min(maxDur, remTotal);
        if (maxDur < MIN_AUDIO_US) maxDur = MIN_AUDIO_US;
        long dur = wantEnd - c.startUs;
        if (dur < MIN_AUDIO_US) dur = MIN_AUDIO_US;
        if (dur > maxDur) dur = maxDur;
        c.durUs = Math.max(MIN_AUDIO_US, dur);
    }

    // ==================== 主轨 / 播放 ====================

    /** 主轨是否有空隙（延迟起点 / 段间空隙）：有则不能退回 StudioPlayer 顺序连续播放器。 */
    private boolean timelineHasGap() {
        if (timeline.clips.isEmpty()) return false;
        long prevEnd = 0L;
        for (int i = 0; i < timeline.clips.size(); i++) {
            VideoMainClip c = timeline.clips.get(i);
            long tol = i == 0 ? 0L : VideoMainTimeline.TOUCH_TOL_US;
            if (c.startUs > prevEnd + tol) return true;
            if (c.startUs < prevEnd - tol) return true;   // 意外重叠也交给逐帧合成，避免顺序播放器错位
            if (c.endUs() > prevEnd) prevEnd = c.endUs();
        }
        return false;
    }

    private boolean anyTransitionOn() {
        for (int i = 0; i < transitions.size(); i++) {
            VideoMotion.Transition t = transitions.get(i);
            if (t != null && t.isOn()) return true;
        }
        return false;
    }

    private boolean anyClipAnimOn() {
        for (int i = 0; i < timeline.clips.size(); i++) {
            VideoMotion.Anim an = timeline.clips.get(i).anim;
            if (an != null && an.isOn()) return true;
        }
        return false;
    }

    /**
     * 复杂模式：轨道片段（轨道1/2/3…）/ 遮罩 / 变宽 / 独立音频 / 转场 / 动画，或主轨存在空隙（不是从 0 首尾相接铺满）。
     * 任一成立时暂停实时播放器、播放走逐帧 CPU 合成 + 预览音频混音；主轨空隙显示纯黑底 + 活跃轨道片段。
     */
    private boolean isComplex() {
        return !overlays.isEmpty() || v1Mask.isOn() || !VideoEditModel.anamorphicOff(anamorphic)
                || !audioClips.isEmpty() || anyTransitionOn() || anyClipAnimOn() || timelineHasGap();
    }

    private void stopPreviewAudio() {
        VideoPreviewAudio pa = previewAudio;
        previewAudio = null;
        if (pa != null) pa.stop();
    }

    private void stopPlayback(boolean refresh) {
        playTicket++;
        ui.removeCallbacks(frameTick);
        stopPreviewAudio();
        if (framePlay) {
            framePlay = false;
            if (playButton != null) playButton.setText("播放");
        }
        if (player == null) {
            if (refresh && !closed) requestPreview();
            return;
        }
        StudioPlayer prev = player;
        player = null;
        prev.close();
        pvBox.removeView(prev);
        previewIv.setVisibility(View.VISIBLE);
        if (playButton != null) playButton.setText("播放");
        if (refresh && !closed) requestPreview();
    }

    private void togglePlay() {
        if (player != null || framePlay) { stopPlayback(true); return; }
        if (!loaded || timeline.clips.isEmpty() || exporting || proxying) return;
        if ((!technicalName.isEmpty() && technical == null) || (!lutName.isEmpty() && lut == null)) { toast("LUT 尚未就绪"); return; }
        if (isComplex()) {
            // 含多轨 / 遮罩 / 变宽 / 转场 / 动画 / 音频 / 主轨空隙：逐帧合成画面 + 预览音频（主轨原声/独立音频混音）
            long total = totalKeptUs();
            long at = playheadUs;
            if (at >= total - frameUs) at = 0L;
            framePlayAtUs = at;
            framePlayStartMs = SystemClock.uptimeMillis();
            previewAudioNowUs = at;
            framePlay = true;
            shownFrames = 0;
            startPreviewAudio(total, at);
            playButton.setText("暂停");
            setStatus(Ui.TONE_WARN, "多轨预览");
            ui.removeCallbacks(frameTick);
            if (previewAudio == null) ui.post(frameTick);
            return;
        }
        // 普通主轨（从 0 首尾相接、无复杂功能）：StudioPlayer 实时播放带主轨原声
        final List<long[]> segs = new ArrayList<long[]>();
        for (int i = 0; i < timeline.clips.size(); i++) {
            VideoMainClip c = timeline.clips.get(i);
            segs.add(new long[]{c.srcInUs, c.srcInUs + c.durUs});
        }
        int start = clipAtPlayhead();
        if (start < 0 || start >= timeline.clips.size()) start = 0;
        long atSrc = timeline.clips.get(start).sourceAt(playheadViewUs());
        if (atSrc >= segs.get(start)[1] - frameUs || !resumePlay) {
            start = 0;
            atSrc = segs.get(0)[0];
        }
        resumePlay = true;
        final boolean composite = grade.advanced() || technical != null || (lut != null && lut.is1D);
        final EditorPage.LutData pre = technical, post = lut;
        final VideoGrade.Params params = grade.copy();
        final float amount = lutStrength;
        final int first = start;
        final long t = atSrc;
        int epoch = ++playTicket;
        Runnable begin = () -> {
            if (closed || player != null || epoch != playTicket || exporting || proxying || first >= timeline.clips.size()) return;
            player = new StudioPlayer(a, editFile, segs, first, t, withAudio, composite ? new VideoGrade.Params() : params,
                    composite ? playTable : post, composite ? 1 : amount, new StudioPlayer.Callback() {
                public void position(int seg, long time) {
                    if (closed || player == null) return;
                    if (seg >= 0 && seg < timeline.clips.size()) {
                        VideoMainClip c = timeline.clips.get(seg);
                        active = seg;
                        playheadUs = clampPlayhead(c.startUs + Math.max(0L, time - c.srcInUs));
                        if (selKind == VideoEditUiTimeline.SEL_MAIN) selIndex = seg;
                    }
                    if (bar != null) { bar.follow(); bar.invalidate(); }
                    updateSegText();
                }
                public void stopped(String reason) {
                    resumePlay = false; stopPlayback(true);
                    if (!reason.isEmpty()) toast(reason);
                }
            });
            previewIv.setVisibility(View.INVISIBLE);
            pvBox.addView(player, new FrameLayout.LayoutParams(-1, -1));
            playButton.setText("暂停");
        };
        if (!composite) begin.run();
        else new Thread(() -> {
            try {
                EditorPage.LutData table = StudioLook.bake(65, pre, params, post, amount);
                ui.post(() -> { if (epoch == playTicket && !closed) { playTable = table; begin.run(); } });
            } catch (Throwable ex) { ui.post(() -> toast("无法准备调色回放")); }
        }, "video-lut-preview").start();
    }

    /** 开启复杂工程的预览音频：主轨各段按时间线绝对起点 + 独立音频片段按音量/淡入淡出混音。 */
    private void startPreviewAudio(long totalUs, long atUs) {
        stopPreviewAudio();
        List<long[]> segs = new ArrayList<long[]>();
        for (int i = 0; i < timeline.clips.size(); i++) {
            VideoMainClip c = timeline.clips.get(i);
            long s0 = c.srcInUs, s1 = c.srcInUs + c.durUs;
            segs.add(new long[]{s0, s1, c.startUs});
        }
        final VideoPreviewAudio pa = new VideoPreviewAudio(video, withAudio && originalSound, segs, totalUs, audioClips);
        if (pa.empty()) return;
        previewAudio = pa;
        pa.start(new VideoPreviewAudio.Position() {
            private boolean started;
            @Override public long timelineUs() { return atUs; }
            @Override public void ready() {
                ui.post(() -> {
                    if (started || closed || !framePlay || previewAudio != pa) return;
                    started = true;
                    framePlayStartMs = SystemClock.uptimeMillis();
                    ui.post(frameTick);
                });
            }
        });
    }

    private void step(int dir) {
        if (!loaded || timeline.clips.isEmpty()) return;
        stopPlayback(false);
        setPlayhead(playheadUs + dir * frameUs);
        resumePlay = true;
        if (bar != null) { bar.follow(); bar.invalidate(); }
        onBarMoved(true);
    }

    /** 拖动 / 点击时间线：把播放头移到绝对时间线时间（空隙也允许，预览为黑场）。 */
    private void scrubTo(long timelineUs, boolean settled) {
        if (timeline.clips.isEmpty()) return;
        previewOverrideUs = -1L;
        setPlayhead(timelineUs);
        resumePlay = true;
        if (bar != null) bar.invalidate();
        onBarMoved(settled);
    }

    /** 轨道片段拖动松手后收尾：结束拖动状态（恢复高质量预览）、刷新时间/时长/列表/时间线。 */
    private void finishOverlayDrag() {
        previewOverrideUs = -1L;
        scrubbing = false;
        active = clipAtPlayhead();
        updateSegText();
        syncLayerUi();
        rebuildOverlayList();
        if (bar != null) bar.invalidate();
        requestPreview();
    }

    private void onBarMoved(boolean settled) {
        if (settled) previewOverrideUs = -1L;
        scrubbing = !settled;
        active = clipAtPlayhead();
        updateSegText();
        requestPreview();
        if (settled && !exporting) setStatusSummary();
    }

    /** 顶部状态恢复为普通编辑摘要（结束拖动提示 / 取消跨轨预览时使用）。 */
    private void setStatusSummary() {
        if (exporting) return;
        setStatus(Ui.TONE_OK, "主轨 " + timeline.clips.size() + " 段 · 合计 " + secs(totalKeptUs()) + " 秒"
                + (active < 0 ? " · 当前在空隙（黑场）" : "")
                + (overlays.isEmpty() ? "" : " · 轨道片段 " + overlays.size() + " 段")
                + (audioClips.isEmpty() ? "" : " · 音频 " + audioClips.size() + " 段")
                + (VideoEditModel.anamorphicOff(anamorphic) ? "" : " · 变宽 " + VideoEditModel.anamorphicText(anamorphic)));
    }

    private void afterLiveEdit() {
        scrubbing = true;
        // 手势期间不改播放头：否则主轨末段缩短时播放头被夹到新总长，既会让视图目标漂移，
        // 又会被 collectSnapTargets 当成移动中的吸附目标导致手柄粘住。提交时再按新总长夹紧（见 settled 分支）。
        active = clipAtPlayhead();
        updateSegText();
        // 总长 / 段数在拖动中可能变化：顶部摘要同步刷新，与底部详情保持一致（松手或取消后同样走 onBarMoved）
        setStatusSummary();
        if (bar != null) bar.invalidate();
        requestPreview();
    }

    private int mainIdxForEdit() {
        if (selKind == VideoEditUiTimeline.SEL_MAIN && selIndex >= 0 && selIndex < timeline.clips.size()) return selIndex;
        return clipAtPlayhead();
    }

    private void split() {
        if (!loaded || timeline.clips.isEmpty()) return;
        // 选中轨道片段 / 音频片段时，「分割」作用在选中的那个片段上（与剪映一致：分割当前选中片段）
        if (selKind == VideoEditUiTimeline.SEL_OVERLAY) {
            splitSelectedOverlay();
            return;
        }
        if (selKind == VideoEditUiTimeline.SEL_AUDIO) {
            splitSelectedAudio();
            return;
        }
        if (playheadUs >= totalKeptUs()) { toast("把播放头移到主轨片段内再分割"); return; }
        int idx = timeline.indexAt(clampPlayhead(playheadUs));
        if (idx < 0) { toast("播放头在空隙上：把播放头移到主轨片段内再分割"); return; }
        VideoMainClip c = timeline.clips.get(idx);
        long left = playheadUs - c.startUs;
        long right = c.endUs() - playheadUs;
        if (left < VideoMainTimeline.MIN_CLIP_US || right < VideoMainTimeline.MIN_CLIP_US) { toast("分割后每段至少 0.5 秒"); return; }
        stopPlayback(false);
        remember();
        int ni = timeline.split(idx, playheadUs);
        if (ni < 0) { toast("分割后每段至少 0.5 秒"); return; }
        // 新边界（左段 → 右段）默认无转场；原右边界顺延到 idx+1
        ensureTransitions();
        transitions.add(Math.min(idx, transitions.size()), new VideoMotion.Transition());
        ensureTransitions();
        selectKind(VideoEditUiTimeline.SEL_MAIN, ni);
        updateSegText();
        requestPreview();
        setStatus(Ui.TONE_OK, "已在 " + secs(playheadUs) + "s 分割为两段（其他片段 / 轨道原位不动）");
    }

    /** 在播放头处分割选中的轨道片段：同轨插入右半，其他轨道 / 主轨原位不动。 */
    private void splitSelectedOverlay() {
        int idx = overlaySel;
        if (idx < 0 || idx >= overlays.size()) { toast("先在时间线轨道上选中一个片段"); return; }
        VideoEditModel.Overlay ov = overlays.get(idx);
        if (ov == null) return;
        long t = playheadUs;
        long min = VideoEditModel.MIN_OVERLAY_US;
        if (t <= ov.startUs || t >= ov.endUs()) { toast("把播放头移到选中的轨道片段内再分割"); return; }
        if (t - ov.startUs < min || ov.endUs() - t < min) { toast("分割后每段至少 0.2 秒"); return; }
        stopPlayback(false);
        remember();
        int ni = VideoEditModel.splitOverlay(overlays, idx, t, min);
        if (ni < 0) { toast("分割后每段至少 0.2 秒"); return; }
        clearLayerFrames();
        selectKind(VideoEditUiTimeline.SEL_OVERLAY, ni);
        updateSegText();
        requestPreview();
        setStatus(Ui.TONE_OK, "已在 " + secs(t) + "s 分割轨道片段（同轨两段，其他片段原位不动）");
    }

    /** 在播放头处分割选中的音频片段：左半保留淡入、右半保留淡出；其他片段原位不动。 */
    private void splitSelectedAudio() {
        int idx = audioSel;
        if (idx < 0 || idx >= audioClips.size()) { toast("先在时间线音频轨选中一个片段"); return; }
        VideoAudioClip c = audioClips.get(idx);
        if (c == null) return;
        long t = playheadUs;
        if (t <= c.startUs || t >= c.endUs()) { toast("把播放头移到选中的音频片段内再分割"); return; }
        if (t - c.startUs < MIN_AUDIO_US || c.endUs() - t < MIN_AUDIO_US) { toast("分割后每段至少 0.1 秒"); return; }
        stopPlayback(false);
        remember();
        VideoAudioClip right = c.splitAt(t, MIN_AUDIO_US);
        if (right == null) { toast("分割后每段至少 0.1 秒"); return; }
        audioClips.add(idx + 1, right);
        final int newIdx = idx + 1;
        selectKind(VideoEditUiTimeline.SEL_AUDIO, newIdx);
        updateSegText();
        requestPreview();
        // 每个音频片段占一行（音频1/音频2…）；音频2 行可能超出时间线视口，滚动让它进入可见区
        ui.post(new Runnable() {
            @Override public void run() {
                if (bar == null || tlScroll == null) return;
                int rt = bar.audioRowTop(newIdx);
                if (rt >= 0) tlScroll.smoothScrollTo(0, Math.max(0, rt - dp(24)));
            }
        });
        setStatus(Ui.TONE_OK, "已在 " + secs(t) + "s 分割音频片段（左右两段，其他片段原位不动）");
    }

    private void trimAt(int which) {
        if (!loaded || timeline.clips.isEmpty()) return;
        stopPlayback(false);
        // 选中轨道片段 / 音频片段时，设为入点 / 出点作用于选中的片段（主轨行为不变）
        if (selKind == VideoEditUiTimeline.SEL_OVERLAY) {
            int idx = overlaySel;
            if (idx < 0 || idx >= overlays.size()) { toast("先在时间线轨道上选中一个片段"); return; }
            VideoEditModel.Overlay ov = overlays.get(idx);
            if (ov == null) return;
            int tr = VideoEditModel.overlayTrackId(ov.track);
            long[] bounds = VideoEditModel.overlayTrackBounds(overlays, idx, tr, ov.startUs);
            remember();
            if (which == 1) VideoEditModel.applyOverlayTrimLeft(ov, Math.max(playheadUs, bounds[0]));
            else VideoEditModel.applyOverlayTrimRight(ov, Math.min(playheadUs, bounds[1]), totalKeptUs());
            previewOverrideUs = -1L;
            clearSnapPreview();
            onBarMoved(true);
            syncAllUi();
            return;
        }
        if (selKind == VideoEditUiTimeline.SEL_AUDIO) {
            int idx = audioSel;
            if (idx < 0 || idx >= audioClips.size()) { toast("先在时间线音频轨选中一个片段"); return; }
            remember();
            if (which == 1) applyAudioTrimLeft(idx, playheadUs);
            else applyAudioTrimRight(idx, playheadUs);
            previewOverrideUs = -1L;
            clearSnapPreview();
            onBarMoved(true);
            syncAllUi();
            return;
        }
        int idx = mainIdxForEdit();
        if (idx < 0) { toast("先在时间线选中主轨片段（或把播放头移到片段内）"); return; }
        remember();
        if (which == 1) timeline.trimLeft(idx, playheadUs);
        else timeline.trimRight(idx, playheadUs);
        onBarMoved(true);
    }

    private void trimSegHandle(int idx, int which, long origEdgeUs, long wantUs, boolean settled) {
        if (idx < 0 || idx >= timeline.clips.size()) return;
        VideoMainClip c = timeline.clips.get(idx);
        if (c == null) return;
        long edge;
        long guide = -1L;
        if (wantUs == origEdgeUs) {
            // 无水平位移（纯竖拖 / 拖回原位）：直接还原按下时的裁剪范围，不重新吸附也不重新夹紧
            if (which == 1) {
                long oldEnd = c.endUs();
                long d = origEdgeUs - c.startUs;
                c.startUs = origEdgeUs;
                c.srcInUs = Math.max(0L, c.srcInUs + d);
                c.durUs = Math.max(0L, oldEnd - origEdgeUs);
            } else {
                c.durUs = Math.max(0L, origEdgeUs - c.startUs);
            }
            edge = which == 1 ? c.startUs : c.endUs();
        } else {
            // 有水平位移才吸附（纯竖拖 / 拖回原位不吸附）
            collectSnapTargets(-1, idx, -1);
            VideoEditModel.snapPoint(wantUs, snapThresholdUs(), snapTargets, snapScratch);
            long want = snapScratch.startUs;
            guide = snapScratch.guideUs;
            edge = which == 1 ? timeline.trimLeft(idx, want) : timeline.trimRight(idx, want);
            if (guide >= 0L && edge != want) guide = -1L;   // 被前后片段 / 源素材 / 最短时长夹住，没落到位就不显示对齐线
        }
        if (settled) {
            if (playheadUs > totalKeptUs()) playheadUs = totalKeptUs();
            if (playheadUs < 0L) playheadUs = 0L;
            previewOverrideUs = -1L;
            clearSnapPreview();
            onBarMoved(true);
        } else {
            // 裁剪中预览跟随切点：左端显示新入点画面，右端显示末帧（edge - 1µs）；播放头与吸附目标保持不动
            previewOverrideUs = which == 1 ? edge : Math.max(c.startUs, edge - 1L);
            snapGuideUs = guide;
            overlayDragPreviewIdx = -1;
            afterLiveEdit();
        }
    }

    // ==================== 拖动吸附对齐 ====================

    /** 吸附阈值：约 10dp 对应时长（随时间线缩放变化）。 */
    private long snapThresholdUs() {
        if (bar != null) {
            long th = bar.snapThresholdUs();
            if (th > 0L) return th;
        }
        return 90000L;
    }

    /** 收集吸附对齐点：0 / 播放头 / 主轨、轨道片段、音频片段的起止点（跳过正在拖动的自身）。 */
    private void collectSnapTargets(int skipOverlay, int skipMain, int skipAudio) {
        snapTargets.clear();
        snapTargets.add(Long.valueOf(0L));
        snapTargets.add(Long.valueOf(playheadUs));
        for (int i = 0; i < timeline.clips.size(); i++) {
            if (i == skipMain) continue;
            VideoMainClip c = timeline.clips.get(i);
            if (c == null) continue;
            snapTargets.add(Long.valueOf(c.startUs));
            snapTargets.add(Long.valueOf(c.endUs()));
        }
        for (int i = 0; i < overlays.size(); i++) {
            if (i == skipOverlay) continue;
            VideoEditModel.Overlay o = overlays.get(i);
            if (o == null) continue;
            snapTargets.add(Long.valueOf(o.startUs));
            snapTargets.add(Long.valueOf(o.endUs()));
        }
        for (int i = 0; i < audioClips.size(); i++) {
            if (i == skipAudio) continue;
            VideoAudioClip c = audioClips.get(i);
            if (c == null) continue;
            snapTargets.add(Long.valueOf(c.startUs));
            snapTargets.add(Long.valueOf(c.endUs()));
        }
    }

    /** 计算轨道片段跨轨落点 + 吸附；guideOut[0] 写入对齐线时间（未吸附 -1）。 */
    private long overlayDropCandidate(int idx, long wantStart, int toTrack, long origStartUs, long durUs,
                                      long total, long[] guideOut) {
        long base = VideoEditModel.overlayCrossTrackStart(origStartUs, wantStart, durUs, total);
        long guide = -1L;
        long cand = base;
        if (wantStart != origStartUs) {
            collectSnapTargets(idx, -1, -1);
            VideoEditModel.snapStartOrEnd(wantStart, durUs, snapThresholdUs(), snapTargets, snapScratch);
            long sn = snapScratch.startUs;
            long max = total > 0L ? Math.max(0L, total - durUs) : Long.MAX_VALUE / 4L;
            if (snapScratch.guideUs >= 0L && sn >= 0L && sn <= max
                    && VideoEditModel.overlayTrackFree(overlays, idx, toTrack, sn, durUs)) {
                cand = sn;
                guide = snapScratch.guideUs;
            }
        }
        guideOut[0] = guide;
        return cand;
    }

    /** 手势被取消：恢复撤销 / 重做栈到手势开始前的状态（取消的拖动不算一次编辑）。 */
    private void restoreUndoOnCancel() {
        if (undoBackupValid && undoPastBak != null && undoFutureBak != null) {
            past.clear();
            past.addAll(undoPastBak);
            future.clear();
            future.addAll(undoFutureBak);
        }
        playheadUs = Math.max(0L, gesturePlayheadUs);   // 取消：播放头恢复按下时位置（模型随后恢复，视口不跳）
        undoBackupValid = false;
        undoPastBak = null;
        undoFutureBak = null;
    }

    /**
     * 手势正常结束（松手提交）：若相对拖动前没有实际变化（例如跨轨被占用拒绝 / 原位松手），
     * 恢复原撤销 / 重做栈（不留空操作、不吞掉可重做历史）；确为有效编辑则保留 remember() 推入的新快照。
     */
    private void finishUndoGesture() {
        if (!undoBackupValid) {
            undoPastBak = null;
            undoFutureBak = null;
            return;
        }
        boolean unchanged = !past.isEmpty() && snapshot().equals(past.get(past.size() - 1));
        if (unchanged && undoPastBak != null && undoFutureBak != null) {
            past.clear();
            past.addAll(undoPastBak);
            future.clear();
            future.addAll(undoFutureBak);
        }
        undoBackupValid = false;
        undoPastBak = null;
        undoFutureBak = null;
    }

    private void clearSnapPreview() {
        snapGuideUs = -1L;
        overlayDragPreviewIdx = -1;
        overlayDragPreviewStartUs = -1L;
        overlayDragHintTrack = -1;
        overlayDragHintOk = false;
        overlayDragHintAligned = false;
    }

    private void moveMainClip(int idx, long wantStart, boolean settled) {
        if (idx < 0 || idx >= timeline.clips.size()) return;
        VideoMainClip c = timeline.clips.get(idx);
        long cur = c.startUs;
        long want = wantStart, guide = -1L;
        if (wantStart != cur) {
            collectSnapTargets(-1, idx, -1);
            VideoEditModel.snapStartOrEnd(wantStart, c.durUs, snapThresholdUs(), snapTargets, snapScratch);
            want = snapScratch.startUs;
            guide = snapScratch.guideUs;
        }
        timeline.move(idx, want);
        if (guide >= 0L && c.startUs != want) guide = -1L;
        if (settled) {
            if (playheadUs > totalKeptUs()) playheadUs = totalKeptUs();
            if (playheadUs < 0L) playheadUs = 0L;
            clearSnapPreview();
            onBarMoved(true);
        } else {
            snapGuideUs = guide;
            overlayDragPreviewIdx = -1;
            afterLiveEdit();
        }
    }

    private void deleteActive() {
        if (!loaded || timeline.clips.isEmpty()) return;
        // 选中轨道片段 / 音频片段时，「删除当前段」删的是选中的那一段，不误删主轨
        if (selKind == VideoEditUiTimeline.SEL_OVERLAY && overlaySel >= 0 && overlaySel < overlays.size()) {
            removeOverlayAt(overlaySel);
            return;
        }
        if (selKind == VideoEditUiTimeline.SEL_AUDIO && audioSel >= 0 && audioSel < audioClips.size()) {
            removeAudioAt(audioSel);
            return;
        }
        int idx = mainIdxForEdit();
        if (idx < 0) { toast("先选中主轨片段（或把播放头移到片段内）"); return; }
        if (timeline.clips.size() <= 1) { toast("至少要保留一段"); return; }
        stopPlayback(false);
        remember();
        ensureTransitions();
        timeline.remove(idx);
        if (idx < transitions.size()) transitions.remove(idx);
        else if (idx > 0 && idx - 1 < transitions.size()) transitions.remove(idx - 1);
        ensureTransitions();
        playheadUs = clampPlayhead(playheadUs);
        active = clipAtPlayhead();
        int nextSel = Math.min(idx, timeline.clips.size() - 1);
        selectKind(VideoEditUiTimeline.SEL_MAIN, nextSel);
        requestPreview();
        setStatus(Ui.TONE_OK, "已删除主轨片段（留空隙，其他片段 / 轨道原位不动）");
    }

    /** 当前播放头处能放下 wantLen 的空位：返回 {起点, 实际可用长度}；最近空隙放不下返回 null。 */
    private long[] findSlotAtPlayhead(long wantLen) {
        long want = Math.max(0L, playheadUs);
        long prevEnd = 0L;
        for (int i = 0; i < timeline.clips.size(); i++) {
            VideoMainClip c = timeline.clips.get(i);
            if (c.startUs < want) {
                if (c.endUs() > prevEnd) prevEnd = c.endUs();
            } else break;
        }
        long cand = Math.max(want, prevEnd);
        long nextStart = Long.MAX_VALUE / 4L;
        for (int i = 0; i < timeline.clips.size(); i++) {
            long s = timeline.clips.get(i).startUs;
            if (s >= cand && s < nextStart) nextStart = s;
        }
        if (nextStart >= Long.MAX_VALUE / 8L) return new long[]{cand, wantLen};
        long avail = nextStart - cand;
        if (avail < VideoMainTimeline.MIN_CLIP_US) return null;
        return new long[]{cand, Math.min(wantLen, avail)};
    }

    /** 从素材未保留区间补一段：放到当前播放头处的空位（或按可用空隙夹取 / 接在末尾），不推动任何已有片段。 */
    private void addSegmentFromGap() {
        if (!loaded || timeline.clips.isEmpty() || durationUs <= 0L) return;
        List<long[]> used = new ArrayList<long[]>();
        for (int i = 0; i < timeline.clips.size(); i++) {
            VideoMainClip c = timeline.clips.get(i);
            long s = Math.max(0L, Math.min(durationUs, c.srcInUs));
            long e = Math.max(0L, Math.min(durationUs, c.srcInUs + c.durUs));
            if (e > s) used.add(new long[]{s, e});
        }
        Collections.sort(used, new Comparator<long[]>() {
            @Override public int compare(long[] x, long[] y) { return Long.compare(x[0], y[0]); }
        });
        long bestStart = 0L, bestLen = 0L, cur = 0L;
        for (int i = 0; i < used.size(); i++) {
            long[] u = used.get(i);
            if (u[0] > cur) {
                long len = u[0] - cur;
                if (len > bestLen) { bestLen = len; bestStart = cur; }
            }
            if (u[1] > cur) cur = u[1];
        }
        if (durationUs > cur) {
            long len = durationUs - cur;
            if (len > bestLen) { bestLen = len; bestStart = cur; }
        }
        if (bestLen < VideoMainTimeline.MIN_CLIP_US) {
            toast("素材已经全部保留，没有可补的片段（可用「分割」在播放头切段）");
            return;
        }
        long len = Math.min(NEW_SEG_US, bestLen);
        long[] slot = findSlotAtPlayhead(len);
        long start;
        if (slot == null) {
            long lastEnd = 0L;
            for (int i = 0; i < timeline.clips.size(); i++) {
                long e = timeline.clips.get(i).endUs();
                if (e > lastEnd) lastEnd = e;
            }
            start = Math.max(lastEnd, 0L);
        } else {
            start = slot[0];
            len = Math.max(VideoMainTimeline.MIN_CLIP_US, Math.min(len, slot[1]));
        }
        long s0 = bestStart + Math.max(0L, (bestLen - len) / 2L);
        stopPlayback(false);
        remember();
        VideoMainClip nc = new VideoMainClip(s0, len, start);
        nc.srcDurUs = durationUs;
        timeline.clips.add(nc);
        timeline.sortByStart();
        int k = timeline.clips.indexOf(nc);
        ensureTransitions();
        transitions.add(Math.min(Math.max(0, k), transitions.size()), new VideoMotion.Transition());
        ensureTransitions();
        selectKind(VideoEditUiTimeline.SEL_MAIN, k);
        requestPreview();
        setStatus(Ui.TONE_OK, "已添加片段：源 " + fmt(s0) + " 起 " + secs(len) + "s · 放在时间线 " + secs(start)
                + "s（不推动其他片段 / 轨道）");
    }

    /**
     * 复制选中的主轨片段：同一素材可在主轨重复出现（不推动其他片段，不自动补位）。
     * 副本放在原片段之后第一个放得下的空位（原片段末尾 / 后续片段末尾之后）；拷贝动画，转场边界同步对齐。
     */
    private void duplicateActiveMainClip() {
        if (selKind != VideoEditUiTimeline.SEL_MAIN || selIndex < 0 || selIndex >= timeline.clips.size()) {
            toast("先在时间线主轨选中要复制的片段");
            return;
        }
        VideoMainClip o = timeline.clips.get(selIndex);
        if (o == null || o.durUs < VideoMainTimeline.MIN_CLIP_US) { toast("选中的片段太短，无法复制"); return; }
        remember();
        stopPlayback(false);
        long len = o.durUs;
        long st = o.endUs();
        int guard = 0;
        boolean moved = true;
        while (moved && guard++ < 128) {
            moved = false;
            for (int i = 0; i < timeline.clips.size(); i++) {
                VideoMainClip c = timeline.clips.get(i);
                if (st < c.endUs() && c.startUs < st + len) {
                    st = c.endUs();
                    moved = true;
                }
            }
        }
        VideoMainClip nc = new VideoMainClip(o.srcInUs, o.durUs, st);
        nc.srcDurUs = o.srcDurUs;
        nc.anim = o.anim == null ? new VideoMotion.Anim() : o.anim.copy();
        timeline.clips.add(nc);
        timeline.sortByStart();
        int k = timeline.clips.indexOf(nc);
        ensureTransitions();
        transitions.add(Math.min(Math.max(0, k), transitions.size()), new VideoMotion.Transition());
        ensureTransitions();
        selectKind(VideoEditUiTimeline.SEL_MAIN, k);
        // 播放头跳到副本起点，并立即刷新时长 / 分段 / 预览（否则顶部与底部的总时长会停留在复制前）
        setPlayhead(st);
        updateSegText();
        if (bar != null) { bar.follow(); bar.invalidate(); }
        requestPreview();
        setStatus(Ui.TONE_OK, "已复制片段：同一素材可在主轨出现多次，副本放在 " + secs(st) + "s 起，不推动其他片段 / 轨道");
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
                frameUs = readFrameInterval(editFile);
                originalSound = VideoEditExport.hasAudio(video);
                durationUs = dur;

                // 主轨编码尺寸 / 旋转与容器像素宽高比（变宽只作建议，默认关闭）
                int vw = 0, vh = 0, vro = 0;
                android.media.MediaExtractor vex = new android.media.MediaExtractor();
                try {
                    vex.setDataSource(editFile.getAbsolutePath());
                    for (int i = 0; i < vex.getTrackCount(); i++) {
                        android.media.MediaFormat mf = vex.getTrackFormat(i);
                        String mime = mf.getString(android.media.MediaFormat.KEY_MIME);
                        if (mime == null || !mime.startsWith("video/")) continue;
                        try { vw = mf.getInteger(android.media.MediaFormat.KEY_WIDTH); } catch (Throwable ignored) { }
                        try { vh = mf.getInteger(android.media.MediaFormat.KEY_HEIGHT); } catch (Throwable ignored) { }
                        try {
                            if (mf.containsKey(android.media.MediaFormat.KEY_ROTATION))
                                vro = mf.getInteger(android.media.MediaFormat.KEY_ROTATION);
                        } catch (Throwable ignored) { }
                        break;
                    }
                } catch (Throwable ignored) {
                } finally { try { vex.release(); } catch (Throwable ignored) { } }
                if (vro == 0) {
                    try {
                        String rr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                        if (rr != null) vro = Integer.parseInt(rr.trim());
                    } catch (Throwable ignored) { }
                }
                if (vw <= 0 || vh <= 0) {
                    try { vw = Integer.parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)); } catch (Throwable ignored) { }
                    try { vh = Integer.parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)); } catch (Throwable ignored) { }
                }
                final int fCodedW = vw, fCodedH = vh, fRot = vro;
                final float fPasp = VideoEditModel.scanPasp(editFile);

                final Bitmap[] frames = new Bitmap[STRIP_FRAMES];
                for (int i = 0; i < STRIP_FRAMES; i++) {
                    long at = (long) ((i + 0.5) / STRIP_FRAMES * dur);
                    Bitmap b = null;
                    try {
                        b = mmr.getScaledFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 320);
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
                        looks = lutNames;
                        buildLutChips(lutNames);
                        codedW = fCodedW;
                        codedH = fCodedH;
                        mainRotation = fRot;
                        detectedPasp = fPasp;
                        // 首次打开严格保持既有默认：变宽关闭（pasp 只给可点击建议）、自动化关、无叠加 / 音频 / 转场 / 动画
                        timeline.clips.clear();
                        VideoMainClip whole = new VideoMainClip(0L, durationUs, 0L);
                        whole.srcDurUs = durationUs;
                        timeline.clips.add(whole);
                        transitions.clear();
                        playheadUs = durationUs / 2L;
                        active = 0;
                        selKind = VideoEditUiTimeline.SEL_MAIN;
                        selIndex = 0;
                        overlaySel = -1; audioSel = -1; transSel = -1;
                        anamorphic = 1f;
                        v1Mask.reset();
                        overlays.clear();
                        audioClips.clear();
                        maskTarget = 0;
                        anamTarget = 0;
                        if (titleTv != null) {
                            titleTv.setText("剪辑 · " + video.getName());
                        }
                        loaded = true;
                        restoreDraft();
                        syncAllUi();
                        if (bar != null) bar.invalidate();
                        updateSegText();
                        exportBtn.setEnabled(true);
                        exportBtn.setAlpha(1f);
                        String extra = fPasp >= 1.02f
                                ? " · 检测到像素宽高比 " + String.format(Locale.US, "%.2f", fPasp) + "（变宽还原默认关，可在「画面」里点击启用）"
                                : "";
                        setStatus(Ui.TONE_OK, "主轨 " + timeline.clips.size() + " 段 · "
                                + (usingProxy ? "代理剪辑 · " : "") + "可以导出" + extra);
                        requestPreview();
                    }
                });
            }
        }, "vedit-load").start();
    }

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
        if (!name.equals(lutName)) remember();
        lutName = name;
        lut = null;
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

    private static long readFrameInterval(File f) {
        android.media.MediaExtractor probe = new android.media.MediaExtractor();
        try {
            probe.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < probe.getTrackCount(); i++) {
                android.media.MediaFormat fmt = probe.getTrackFormat(i);
                if (!String.valueOf(fmt.getString("mime")).startsWith("video/")) continue;
                Number rate = null;
                try { rate = fmt.getFloat("frame-rate"); } catch (Exception first) {
                    try { rate = fmt.getInteger("frame-rate"); } catch (Exception ignored) { }
                }
                if (rate != null && rate.doubleValue() >= 1 && rate.doubleValue() <= 240)
                    return Math.round(1000000.0 / rate.doubleValue());
            }
        } catch (Exception ignored) { } finally { probe.release(); }
        return 33333;
    }

    private static Bitmap fit(Bitmap src, int max) {
        int w = src.getWidth(), h = src.getHeight();
        int side = Math.max(w, h);
        if (side <= max) return src;
        float s = (float) max / side;
        return Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * s)),
                Math.max(1, Math.round(h * s)), true);
    }

    /** 预览精确取帧：复用 MediaMetadataRetriever（避免每帧 setDataSource），失败回退一次性取帧。 */
    private Bitmap grabPreviewFrame(File f, long us, int maxSide) {
        if (f == null) return null;
        String path = f.getAbsolutePath();
        try {
            if (previewMmr == null || !path.equals(previewMmrPath)) {
                releasePreviewMmr();
                MediaMetadataRetriever m = new MediaMetadataRetriever();
                m.setDataSource(path);
                previewMmr = m;
                previewMmrPath = path;
            }
            int side = Math.max(64, maxSide);
            Bitmap bm = null;
            try {
                bm = previewMmr.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, side, side);
            } catch (Throwable ignored) { }
            if (bm == null) {
                try { bm = previewMmr.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST); } catch (Throwable ignored) { }
                if (bm != null && Math.max(bm.getWidth(), bm.getHeight()) > maxSide) bm = fit(bm, maxSide);
            }
            return bm;
        } catch (Throwable t) {
            releasePreviewMmr();
            return grabFrame(f, us, maxSide);
        }
    }

    private void releasePreviewMmr() {
        if (previewMmr != null) {
            try { previewMmr.release(); } catch (Throwable ignored) { }
        }
        previewMmr = null;
        previewMmrPath = null;
        for (MediaMetadataRetriever m : previewMmrCache.values()) {
            try { if (m != null) m.release(); } catch (Throwable ignored) { }
        }
        previewMmrCache.clear();
    }

    /** 按路径复用解码器的取帧（轨道片段 / 转场邻居帧），失败时回退一次性取帧。 */
    private Bitmap grabCachedFrame(String path, long us, int maxSide) {
        if (path == null || path.isEmpty()) return null;
        try {
            MediaMetadataRetriever m = previewMmrCache.get(path);
            if (m == null) {
                if (previewMmrCache.size() >= 4) {
                    for (MediaMetadataRetriever old : previewMmrCache.values()) {
                        try { if (old != null) old.release(); } catch (Throwable ignored) { }
                    }
                    previewMmrCache.clear();
                }
                m = new MediaMetadataRetriever();
                m.setDataSource(path);
                previewMmrCache.put(path, m);
            }
            int side = Math.max(64, maxSide);
            Bitmap bm = null;
            try {
                bm = m.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, side, side);
            } catch (Throwable ignored) { }
            if (bm == null) {
                try { bm = m.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST); } catch (Throwable ignored) { }
                if (bm != null && Math.max(bm.getWidth(), bm.getHeight()) > maxSide) bm = fit(bm, maxSide);
            }
            return bm;
        } catch (Throwable t) {
            MediaMetadataRetriever old = previewMmrCache.remove(path);
            try { if (old != null) old.release(); } catch (Throwable ignored) { }
            return grabFrame(new File(path), us, maxSide);
        }
    }

    /** 精确取帧（OPTION_CLOSEST），按长边 maxSide 缩放以控内存 / 提速。 */
    private static Bitmap grabFrame(File f, long us, int maxSide) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            int side = Math.max(64, maxSide);
            Bitmap bm = null;
            try {
                bm = mmr.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, side, side);
            } catch (Throwable ignored) { }
            if (bm == null) {
                try { bm = mmr.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST); } catch (Throwable ignored) { }
                if (bm != null && Math.max(bm.getWidth(), bm.getHeight()) > maxSide) bm = fit(bm, maxSide);
            }
            return bm;
        } catch (Throwable t) {
            return null;
        } finally {
            try { mmr.release(); } catch (Throwable ignored) { }
        }
    }

    /** 预览画布像素尺寸（显示方向，长边 ≤ maxSide；与导出画布同宽高比）。 */
    private static int[] previewCanvasSize(int codedW0, int codedH0, int rotation, int maxSide) {
        int[] d = VideoEditModel.displaySize(Math.max(1, codedW0), Math.max(1, codedH0), rotation);
        int dw = d[0], dh = d[1];
        int longSide = Math.max(dw, dh);
        float sc = longSide > maxSide ? (float) maxSide / longSide : 1f;
        return new int[]{Math.max(2, Math.round(dw * sc)), Math.max(2, Math.round(dh * sc))};
    }

    /** 双线性采样（u、v 为 0..1 归一化坐标），返回 0xRRGGBB。 */
    private static int samplePx(int[] px, int w, int h, float u, float v) {
        if (u < 0f) u = 0f; else if (u > 1f) u = 1f;
        if (v < 0f) v = 0f; else if (v > 1f) v = 1f;
        float fx = u * w - 0.5f, fy = v * h - 0.5f;
        int x0 = (int) Math.floor(fx), y0 = (int) Math.floor(fy);
        float tx = fx - x0, ty = fy - y0;
        int x1 = x0 + 1, y1 = y0 + 1;
        if (x0 < 0) { x0 = 0; x1 = w > 1 ? 1 : 0; tx = 0f; } else if (x0 >= w) { x0 = w - 1; x1 = x0; tx = 0f; }
        if (x1 >= w) x1 = w - 1;
        if (y0 < 0) { y0 = 0; y1 = h > 1 ? 1 : 0; ty = 0f; } else if (y0 >= h) { y0 = h - 1; y1 = y0; ty = 0f; }
        if (y1 >= h) y1 = h - 1;
        int p00 = px[y0 * w + x0], p10 = px[y0 * w + x1], p01 = px[y1 * w + x0], p11 = px[y1 * w + x1];
        float w00 = (1f - tx) * (1f - ty), w10 = tx * (1f - ty), w01 = (1f - tx) * ty, w11 = tx * ty;
        int r = Math.round(((p00 >> 16) & 255) * w00 + ((p10 >> 16) & 255) * w10 + ((p01 >> 16) & 255) * w01 + ((p11 >> 16) & 255) * w11);
        int g = Math.round(((p00 >> 8) & 255) * w00 + ((p10 >> 8) & 255) * w10 + ((p01 >> 8) & 255) * w01 + ((p11 >> 8) & 255) * w11);
        int b = Math.round((p00 & 255) * w00 + (p10 & 255) * w10 + (p01 & 255) * w01 + (p11 & 255) * w11);
        return (clamp255(r) << 16) | (clamp255(g) << 8) | clamp255(b);
    }

    private static int clamp255(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }

    private static int scaleRgb(int c, float a) {
        int r = clamp255(Math.round(((c >> 16) & 255) * a));
        int g = clamp255(Math.round(((c >> 8) & 255) * a));
        int b = clamp255(Math.round((c & 255) * a));
        return (r << 16) | (g << 8) | b;
    }

    private static int blendRgb(int dst, int src, float a) {
        float inv = 1f - a;
        int r = clamp255(Math.round(((src >> 16) & 255) * a + ((dst >> 16) & 255) * inv));
        int g = clamp255(Math.round(((src >> 8) & 255) * a + ((dst >> 8) & 255) * inv));
        int b = clamp255(Math.round((src & 255) * a + (dst & 255) * inv));
        return (r << 16) | (g << 8) | b;
    }

    private void updateSegText() {
        final long keptAt = previewOverrideUs >= 0L ? previewOverrideUs : playheadUs;
        final String compact = fmtShort(keptAt) + " / " + fmtShort(totalKeptUs());
        if (segTv != null) segTv.setText(compact);
        if (monitorTime != null) monitorTime.setText(compact);
        if (segDetailTv != null) {
            StringBuilder sb = new StringBuilder();
            int idx = clipAtPlayhead();
            if (idx >= 0 && idx < timeline.clips.size()) {
                VideoMainClip c = timeline.clips.get(idx);
                sb.append("播放头：第 ").append(idx + 1).append("/").append(timeline.clips.size()).append(" 段  ")
                        .append(fmt(c.srcInUs)).append(" – ").append(fmt(c.srcInUs + c.durUs))
                        .append("（").append(secs(c.durUs)).append(" 秒）");
            } else {
                sb.append("播放头在空隙（黑场）");
            }
            sb.append("  ·  合计 ").append(secs(totalKeptUs())).append(" 秒");
            if (!overlays.isEmpty()) sb.append("  ·  轨道片段 ").append(overlays.size()).append(" 段");
            if (!audioClips.isEmpty()) sb.append("  ·  音频 ").append(audioClips.size()).append(" 段");
            segDetailTv.setText(sb.toString());
        }
        refreshEstimate();
    }

    private static String fmtShort(long us) {
        long s = Math.max(0L, us / 1000000L);
        return String.format(Locale.US, "%02d:%02d", s / 60L, s % 60L);
    }

    private static String secs(long us) {
        return String.format(Locale.US, "%.1f", us / 1000000f);
    }

    private static String fmt(long us) {
        long ms = Math.max(0L, us / 1000L);
        return String.format(Locale.US, "%02d:%02d.%03d",
                ms / 60000L, (ms / 1000L) % 60L, ms % 1000L);
    }

    private void clipMarks(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            b.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) {
                int px = row[x];
                if (Math.max((px >> 16) & 255, Math.max((px >> 8) & 255, px & 255)) >= 254 && ((x + y) & 7) < 3) row[x] = M3.ERROR;
            }
            b.setPixels(row, 0, w, 0, y, w, 1);
        }
    }

    private void refreshEstimate() {
        if (estimateView == null) return;
        long total = totalKeptUs();
        estimateView.setText(mbps <= 0 ? "自动码率 · 保留原片不覆盖"
                : String.format(Locale.US, "预计 %.1f MB · 不含封装开销", (mbps + (withAudio && originalSound ? .16 : 0)) * total / 8000000.0));
    }

    private void chooseTechnical() {
        String[] items = new String[looks.size() + 1];
        items[0] = "标准 · 不做还原";
        for (int i = 0; i < looks.size(); i++) items[i + 1] = looks.get(i);
        UiDialog.scrollSheet(a, "输入还原 · 选 V-Log / HLG → Rec.709 表", items, null, i -> {
            remember();
            loadTechnical(i == 0 ? "" : items[i]);
        });
    }

    private void loadTechnical(String name) {
        technicalName = name;
        technical = null;
        if (technicalButton != null) {
            technicalButton.setText(name.isEmpty() ? "输入 · 标准 / 选择还原 LUT" : "还原 · " + name);
        }
        if (name.isEmpty()) { requestPreview(); return; }
        new Thread(() -> {
            EditorPage.LutData model = EditorPage.LutData.loadFile(new File(lutDir(), name + guessExt(name)));
            ui.post(() -> {
                if (closed || !name.equals(technicalName)) return;
                technical = model;
                if (model == null) toast("还原 LUT 不可用，请重新选择"); else requestPreview();
            });
        }, "video-technical").start();
    }

    private void remember() {
        if (restoring || !loaded) return;
        String s = snapshot();
        if (s.isEmpty() || (!past.isEmpty() && s.equals(past.get(past.size() - 1)))) return;
        past.add(s);
        if (past.size() > 40) past.remove(0);
        future.clear();
    }

    private void rememberSlider() { if (!sliderRecorded) { remember(); sliderRecorded = true; } }

    private void editCurves() {
        stopPlayback(false);
        LinearLayout form = Ui.vbox(a);
        CurveView view = new CurveView(a, null);
        if (grade.points != null) view.setPoints(grade.points);
        form.addView(new Ui.Segmented(a, new String[]{"RGB", "R", "G", "B"}, 0, view::setChannel).view);
        form.addView(view, Ui.lp(-1, dp(Math.min(184, (int) (screenHeightDp() * .38f)))));
        form.addView(Ui.chipScroll(a, control("还原本通道", view::resetCurrentChannel)));
        UiDialog.custom(a, "RGB 曲线", form, "应用", () -> {
            remember(); grade.points = view.pointsAll(); grade.curves = view.buildAll(); requestPreview();
        }, "取消", null);
    }

    private void editWheels() {
        stopPlayback(false);
        final int[][] values = grade.copy().wheels;
        LinearLayout form = Ui.vbox(a), row = Ui.hbox(a);
        String[] names = {"阴影", "中间调", "高光"};
        for (int i = 0; i < 3; i++) {
            final int id = i;
            LinearLayout group = Ui.vbox(a);
            group.addView(Ui.label(a, names[i]));
            group.addView(new GradeWheel(a, values[i][0], values[i][1], (x, y) -> { values[id][0] = x; values[id][1] = y; }),
                    Ui.lp(-1, dp(92)));
            row.addView(group, Ui.lpWeight(0, -2, 1f));
        }
        form.addView(row);
        UiDialog.custom(a, "三向色轮", form, "应用", () -> { remember(); grade.wheels = values; requestPreview(); }, "取消", null);
    }

    private void editHsl() {
        stopPlayback(false);
        String[] names = {"红", "橙", "黄", "绿", "青", "蓝", "紫", "洋红"};
        UiDialog.scrollSheet(a, "分色 HSL", names, null, index -> {
            LinearLayout box = Ui.vbox(a);
            String[] label = {"色相", "饱和", "明度"};
            Ui.Slider[] s = new Ui.Slider[3];
            for (int k = 0; k < 3; k++) {
                s[k] = new Ui.Slider(a, label[k], "", -100, 100, 1, grade.hsl[index][k], null);
                s[k].setSigned(true);
                box.addView(s[k].view);
            }
            UiDialog.custom(a, names[index], box, "应用", () -> {
                remember();
                for (int k = 0; k < 3; k++) grade.hsl[index][k] = s[k].value();
                requestPreview();
            }, "取消", null);
        });
    }

    private static org.json.JSONArray matrix(int[][] values) {
        org.json.JSONArray m = new org.json.JSONArray();
        for (int[] row : values) {
            org.json.JSONArray r = new org.json.JSONArray();
            for (int v : row) r.put(v);
            m.put(r);
        }
        return m;
    }

    private void restoreAdvanced(org.json.JSONObject o) {
        loadMatrix(o.optJSONArray("hsl"), grade.hsl = new int[8][3]);
        loadMatrix(o.optJSONArray("wheels"), grade.wheels = new int[3][2]);
        grade.curves = null;
        grade.points = null;
        org.json.JSONArray p = o.optJSONArray("points");
        if (p != null && p.length() == 4) {
            grade.points = new float[4][];
            grade.curves = new int[4][];
            for (int i = 0; i < 4; i++) {
                org.json.JSONArray row = p.optJSONArray(i);
                float[] points = new float[row == null ? 0 : Math.min(24, row.length())];
                for (int j = 0; j < points.length; j++) points[j] = (float) row.optDouble(j);
                grade.points[i] = CurveLut.normalize(points);
                grade.curves[i] = CurveLut.build(grade.points[i]);
            }
        }
    }

    private static void loadMatrix(org.json.JSONArray raw, int[][] out) {
        if (raw != null) {
            for (int i = 0; i < out.length; i++) {
                org.json.JSONArray row = raw.optJSONArray(i);
                if (row != null) {
                    for (int j = 0; j < out[i].length; j++) {
                        out[i][j] = Math.max(-100, Math.min(100, row.optInt(j)));
                    }
                }
            }
        }
    }

    private void showScope(boolean vector) {
        stopPlayback(false);
        scopes.setVisibility(View.VISIBLE);
        scopes.setVectors(vector);
        requestPreview();
    }

    // ==================== 预览 ====================

    private void requestPreview() {
        requestPreview(false);
    }

    /** 逐帧回放专用请求：忙时不作废在途帧（最多滞后一帧），保证逐帧回放连续。 */
    private void requestPlaybackPreview() {
        requestPreview(true);
    }

    private void requestPreview(boolean fromPlayback) {
        if (closed || !loaded) return;
        if (!fromPlayback) {
            ui.removeCallbacks(draftWriter);
            ui.postDelayed(draftWriter, 500);
        }
        final boolean complex = isComplex();
        if (player != null) {
            if (!complex && !grade.advanced() && technical == null && (lut == null || !lut.is1D)) {
                player.update(grade, lut, lutStrength, withAudio);
                return;
            }
            stopPlayback(false);
        }
        final int gen;
        synchronized (this) {
            if (previewBusy) {
                previewPending = true;
                if (!fromPlayback) previewGen++;
                return;
            }
            previewBusy = true;
            gen = ++previewGen;
        }
        long viewNow = previewOverrideUs >= 0L ? previewOverrideUs : playheadViewUs();
        long totalNow = timeline.totalUs();
        if (totalNow > 0L) viewNow = Math.max(0L, Math.min(viewNow, totalNow - 1L)); else viewNow = 0L;
        final long tNow = viewNow;
        final List<VideoMainClip> clipsNow = new ArrayList<VideoMainClip>();
        for (int i = 0; i < timeline.clips.size(); i++) clipsNow.add(timeline.clips.get(i).copy());
        final List<VideoMotion.Transition> trsNow = new ArrayList<VideoMotion.Transition>();
        for (int i = 0; i + 1 < clipsNow.size(); i++) {
            VideoMotion.Transition tr = transAt(i);
            trsNow.add(tr == null ? new VideoMotion.Transition() : tr.copy());
        }
        final int curIdxNow = indexAtTime(clipsNow, tNow);
        final long curSrcNow = curIdxNow >= 0 ? clipsNow.get(curIdxNow).sourceAt(tNow) : -1L;
        final int q = framePlay ? 320 : ((scrubbing || fromPlayback) ? 400 : 820);
        final File source = editFile;
        final String mainPath = source.getAbsolutePath();
        final VideoGrade.Params gradeNow = grade.copy();
        final EditorPage.LutData in = technical, chosen = lut;
        final float amount = lutStrength;
        final float anamNow = anamorphic;
        final VideoEditModel.Mask maskNow = v1Mask.copy();
        final int cwNow = codedW, chNow = codedH, rotNow = mainRotation;
        final List<VideoEditModel.Overlay> ovsNow = new ArrayList<VideoEditModel.Overlay>();
        for (int k = 0; k < overlays.size(); k++) ovsNow.add(overlays.get(k).copy());
        VideoEditModel.sortOverlaysForRender(ovsNow);
        new Thread(new Runnable() {
            @Override public void run() {
                Bitmap out = null;
                EditorPage.LutData baked = null;
                try {
                    if (gradeNow.advanced() || in != null || (chosen != null && chosen.is1D))
                        baked = StudioLook.bake(65, in, gradeNow, chosen, amount);
                    final VideoGrade.Params gCpu = baked != null ? new VideoGrade.Params() : gradeNow;
                    final EditorPage.LutData lCpu = baked != null ? baked : chosen;
                    final float mCpu = baked != null ? 1f : amount;
                    Bitmap current = null;
                    if (curIdxNow >= 0) {
                        if (frameBase == null || frameBaseUs != curSrcNow || frameBaseQ != q) {
                            Bitmap raw = grabPreviewFrame(source, curSrcNow, q);
                            if (raw != null && source.equals(editFile)) {
                                frameBase = raw;
                                frameBaseUs = curSrcNow;
                                frameBaseQ = q;
                                coarseFrame = false;
                            }
                        }
                        if (frameBase != null && frameBaseUs == curSrcNow && frameBaseQ == q) current = frameBase;
                        else current = grabPreviewFrame(source, curSrcNow, q);
                    }
                    if (!complex) {
                        if (current != null) out = renderPreview(current, gCpu, lCpu, mCpu);
                    } else {
                        int cw = 0, ch = 0;
                        if (cwNow > 0 && chNow > 0) {
                            int[] cs = previewCanvasSize(cwNow, chNow, rotNow, q);
                            cw = cs[0];
                            ch = cs[1];
                        }
                        out = compositePreview(current, curIdxNow, tNow, clipsNow, trsNow, gCpu, lCpu, mCpu,
                                anamNow, maskNow, ovsNow, cw, ch, q, mainPath);
                    }
                } catch (Throwable ignored) { }
                if (closed) releasePreviewMmr();
                final EditorPage.LutData ready = baked;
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
                            if (scopes != null && scopes.getVisibility() == View.VISIBLE) scopes.sample(res);
                            if (warnClips && player == null) clipMarks(res);
                            previewIv.setImageBitmap(res);
                            if (framePlay && fromPlayback) shownFrames++;
                            if (player != null && ready != null) player.update(new VideoGrade.Params(), ready, 1, withAudio);
                        } else if (res != null) {
                            res.recycle();
                        }
                        if (again) { if (framePlay) requestPlaybackPreview(); else requestPreview(); }
                    }
                });
            }
        }, "vedit-preview").start();
    }

    private static int indexAtTime(List<VideoMainClip> clips, long tUs) {
        if (clips == null) return -1;
        for (int i = 0; i < clips.size(); i++) {
            if (clips.get(i).activeAt(tUs)) return i;
        }
        return -1;
    }

    /** 对整图像素做调色 + LUT 混合（CPU 路径，顺序与导出着色器一致）。 */
    private static int[] gradePixels(Bitmap base, VideoGrade.Params grade, EditorPage.LutData lut, float lutStrength) {
        int w = base.getWidth(), h = base.getHeight();
        int[] px = new int[w * h];
        base.getPixels(px, 0, w, 0, 0, w, h);
        if (grade != null && !grade.isNeutral()) VideoGrade.apply(px, w, grade);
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
        return px;
    }

    /** 先调色、再套 LUT 并按强度混合（普通预览路径，与导出着色器同一套顺序）。 */
    private Bitmap renderPreview(Bitmap base, VideoGrade.Params grade, EditorPage.LutData lut, float lutStrength) {
        int w = base.getWidth(), h = base.getHeight();
        int[] px = gradePixels(base, grade, lut, lutStrength);
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        return out;
    }

    private static int mix(int a, int b, float f) {
        int v = (int) (a * (1f - f) + b * f + 0.5f);
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /** 主轨调色像素缓存（同一帧 + 同一调色参数不重复算）。 */
    private int[] gradedPixelsCached(Bitmap main, VideoGrade.Params g, EditorPage.LutData lutData, float mix) {
        final String sig = System.identityHashCode(main) + ":" + main.getWidth() + "x" + main.getHeight()
                + ":" + g.exposure + "," + g.contrast + "," + g.highlights + "," + g.shadows + ","
                + g.saturation + "," + g.temperature + "," + g.tint + ":" + (g.advanced() ? 1 : 0)
                + ":" + (lutData == null ? 0 : System.identityHashCode(lutData)) + ":" + mix;
        if (gradedPx != null && gradedBase == main && sig.equals(gradedSig)) return gradedPx;
        int[] px = gradePixels(main, g, lutData, mix);
        gradedPx = px;
        gradedBase = main;
        gradedSig = sig;
        return px;
    }

    /** 转场邻居帧：按源时间取帧（缓存含路径 + 时间 + 质量），调色后返回像素。 */
    private int[] gradedNeighborPx(String path, long srcUs, int q, VideoGrade.Params g,
                                   EditorPage.LutData lutData, float mix, int[] dims) {
        Bitmap b = frameFor(path, srcUs, q);
        if (b == null || b.isRecycled()) return null;
        dims[0] = b.getWidth();
        dims[1] = b.getHeight();
        return gradedPixelsCached(b, g, lutData, mix);
    }

    /** 帧缓存（key = 路径@源时间@质量）：主轨当前 / 邻居帧与轨道片段图层共用，避免冲突。 */
    private Bitmap frameFor(String path, long srcUs, int q) {
        if (path == null || path.isEmpty() || srcUs < 0L) return null;
        String key = path + "@" + srcUs + "@" + q;
        synchronized (layerFrames) {
            Bitmap b = layerFrames.get(key);
            if (b != null && !b.isRecycled()) return b;
        }
        Bitmap g = grabCachedFrame(path, srcUs, q);
        if (g != null) {
            synchronized (layerFrames) {
                if (layerFrames.size() > 10) layerFrames.clear();
                layerFrames.put(key, g);
            }
        }
        return g;
    }

    private void clearLayerFrames() {
        synchronized (layerFrames) { layerFrames.clear(); }
        gradedPx = null;
        gradedBase = null;
        gradedSig = "";
    }

    /**
     * 把一帧主轨画面（含动画 / 变宽 / 遮罩 / 调色）合成到独立 V1 层缓冲 layer[]：
     * 每像素 ARGB = 覆盖 alpha（0..255）+ 未预乘 RGB。闪黑 / 闪白不在这里做：它在 V1 叠黑底后对整幅 V1 画布混合（与导出 drawSolid 全画布覆盖一致，含黑边 / 遮罩外 / 动画留白区域）。
     * 动画：内容范围 = mainDisplayExtents(anam) 各自乘 fx.scale，中心平移 (fx.dx, fx.dy)（D 空间半画布，y 向上）；
     * 遮罩 / 采样用逆变换后的内容局部坐标（mx,my），覆盖 alpha 再乘 fx.alpha。
     */
    private static void composeV1(int[] layer, int cw, int ch, int[] mainPx, int mw, int mh, float anam,
                                  VideoEditModel.Mask mask, VideoMotion.Fx fx) {
        java.util.Arrays.fill(layer, 0);
        final float[] ext = VideoEditModel.mainDisplayExtents(anam);
        final float s = fx == null ? 1f : Math.max(1e-3f, fx.scale);
        final float fdx = fx == null ? 0f : fx.dx;
        final float fdy = fx == null ? 0f : fx.dy;
        float fa = fx == null ? 1f : fx.alpha;
        if (Float.isNaN(fa) || fa < 0f) fa = 0f;
        if (fa > 1f) fa = 1f;
        final float hx = Math.max(1e-4f, ext[0] * s);
        final float hy = Math.max(1e-4f, ext[1] * s);
        final boolean hasMask = mask != null && mask.isOn();
        for (int y = 0; y < ch; y++) {
            float dy = 1f - (y + 0.5f) * 2f / ch - fdy;
            float my = dy / hy;
            if (my < -1f || my > 1f) continue;
            int row = y * cw;
            for (int x = 0; x < cw; x++) {
                float dx = (x + 0.5f) * 2f / cw - 1f - fdx;
                float mx = dx / hx;
                if (mx < -1f || mx > 1f) continue;
                float a = fa * (hasMask ? mask.alpha(mx, my) : 1f);
                if (a <= 0.0005f) continue;
                int c = samplePx(mainPx, mw, mh, (mx + 1f) * 0.5f, (1f - my) * 0.5f);
                int ai = (int) (Math.min(1f, a) * 255f + 0.5f);
                layer[row + x] = (ai << 24) | (c & 0xFFFFFF);
            }
        }
    }

    /** V1 层（含 alpha）叠到黑底写入 dst。 */
    private static void writeV1OnBlack(int[] dst, int[] layer) {
        for (int i = 0; i < dst.length; i++) {
            int p = layer[i];
            int ai = p >>> 24;
            if (ai == 0) { dst[i] = 0xFF000000; continue; }
            int c = p & 0xFFFFFF;
            if (ai >= 255) dst[i] = 0xFF000000 | c;
            else dst[i] = 0xFF000000 | scaleRgb(c, ai / 255f);
        }
    }

    /** 叠化：A*(1-mix) + B*mix（两层各自带 alpha，按覆盖后叠黑底再混合）。 */
    private static void mixV1(int[] dst, int[] la, int[] lb, float mix) {
        float m = Math.max(0f, Math.min(1f, mix));
        float im = 1f - m;
        for (int i = 0; i < dst.length; i++) {
            int pa = la[i], pb = lb[i];
            float aa = (pa >>> 24) / 255f, ab = (pb >>> 24) / 255f;
            int r = clamp255(Math.round(((pa >> 16) & 255) * aa * im + ((pb >> 16) & 255) * ab * m));
            int g = clamp255(Math.round(((pa >> 8) & 255) * aa * im + ((pb >> 8) & 255) * ab * m));
            int b = clamp255(Math.round((pa & 255) * aa * im + (pb & 255) * ab * m));
            dst[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
    }

    /**
     * CPU 多轨合成预览（与导出引擎同一套数学）：
     * 黑底 → 主轨 V1（当前帧 / 转场两帧 / 空隙纯黑；含片段动画、变宽、遮罩、调色、闪黑闪白）→
     * 轨道片段按列表顺序（低轨道→高轨道，同轨按起点）自下而上叠加（动画只影响该片段）→ 输出。
     *
     * @param curIdx 当前时间线时间所在主轨片段（空隙时 -1）；main 为对应主轨帧（空隙时可为 null）
     */
    private Bitmap compositePreview(Bitmap main, int curIdx, long timelineUs, List<VideoMainClip> clips,
                                    List<VideoMotion.Transition> trs, VideoGrade.Params g, EditorPage.LutData lutData,
                                    float mix, float anam, VideoEditModel.Mask v1Mask, List<VideoEditModel.Overlay> ovs,
                                    int cw, int ch, int q, String mainPath) {
        if (cw <= 0 || ch <= 0) {
            if (main != null) { cw = Math.max(2, main.getWidth()); ch = Math.max(2, main.getHeight()); }
            else { cw = Math.max(2, q); ch = Math.max(2, q); }
        }
        final int[] dst = new int[cw * ch];
        java.util.Arrays.fill(dst, 0xFF000000);
        final VideoMotion.Fx fx = new VideoMotion.Fx();
        final int n = clips.size();
        final int[] curPx = main != null ? gradedPixelsCached(main, g, lutData, mix) : null;
        final int mw = main != null ? main.getWidth() : 0, mh = main != null ? main.getHeight() : 0;

        // ---- 主轨边界转场窗口（只有首尾相接的边界才生效） ----
        int trB = -1;
        float trP = -1f;
        int trType = VideoMotion.TR_NONE;
        for (int i = 0; i + 1 < n && i < trs.size(); i++) {
            long boundary = boundaryUsOf(clips, i);
            if (boundary < 0L) continue;
            VideoMainClip ca = clips.get(i), cb = clips.get(i + 1);
            VideoMotion.Transition tr = trs.get(i);
            long d = VideoMotion.transitionDurUs(tr, ca.durUs, cb.durUs);
            if (d <= 0L) continue;
            float p = VideoMotion.transitionProgress(timelineUs, boundary, d);
            if (p >= 0f) { trB = i; trP = p; trType = tr.type; break; }
        }

        if (trB >= 0 && trType == VideoMotion.TR_DISSOLVE) {
            VideoMainClip ca = clips.get(trB), cb = clips.get(trB + 1);
            long boundary = boundaryUsOf(clips, trB);
            int[] layerA = new int[cw * ch];
            int[] layerB = new int[cw * ch];
            boolean okA = false, okB = false;
            if (timelineUs < boundary) {
                // A = 当前帧（A 段内），B = B 段首帧（局部时间 0）
                if (curPx != null && curIdx == trB) {
                    long localA = Math.max(0L, Math.min(ca.durUs, timelineUs - ca.startUs));
                    VideoMotion.clipFx(ca.anim, localA, ca.durUs, fx);
                    composeV1(layerA, cw, ch, curPx, mw, mh, anam, v1Mask, fx);
                    okA = true;
                } else {
                    int[] dims = new int[2];
                    long srcA = ca.sourceAt(Math.max(ca.startUs, Math.min(ca.endUs() - 1L, timelineUs)));
                    int[] px = gradedNeighborPx(mainPath, srcA, q, g, lutData, mix, dims);
                    if (px != null) {
                        long localA = Math.max(0L, Math.min(ca.durUs, timelineUs - ca.startUs));
                        VideoMotion.clipFx(ca.anim, localA, ca.durUs, fx);
                        composeV1(layerA, cw, ch, px, dims[0], dims[1], anam, v1Mask, fx);
                        okA = true;
                    }
                }
                int[] dimsB = new int[2];
                int[] pxB = gradedNeighborPx(mainPath, cb.sourceAt(cb.startUs), q, g, lutData, mix, dimsB);
                if (pxB != null) {
                    VideoMotion.clipFx(cb.anim, 0L, cb.durUs, fx);
                    composeV1(layerB, cw, ch, pxB, dimsB[0], dimsB[1], anam, v1Mask, fx);
                    okB = true;
                }
            } else {
                // A = A 段末帧（局部时间 = 段长），B = 当前帧（B 段内）
                int[] dimsA = new int[2];
                long srcA = ca.sourceAt(Math.max(ca.startUs, ca.endUs() - 1L));
                int[] pxA = gradedNeighborPx(mainPath, srcA, q, g, lutData, mix, dimsA);
                if (pxA != null) {
                    VideoMotion.clipFx(ca.anim, ca.durUs, ca.durUs, fx);
                    composeV1(layerA, cw, ch, pxA, dimsA[0], dimsA[1], anam, v1Mask, fx);
                    okA = true;
                }
                if (curPx != null && curIdx == trB + 1) {
                    long localB = Math.max(0L, Math.min(cb.durUs, timelineUs - cb.startUs));
                    VideoMotion.clipFx(cb.anim, localB, cb.durUs, fx);
                    composeV1(layerB, cw, ch, curPx, mw, mh, anam, v1Mask, fx);
                    okB = true;
                } else {
                    int[] dimsB = new int[2];
                    long srcB = cb.sourceAt(Math.max(cb.startUs, Math.min(cb.endUs() - 1L, timelineUs)));
                    int[] pxB = gradedNeighborPx(mainPath, srcB, q, g, lutData, mix, dimsB);
                    if (pxB != null) {
                        long localB = Math.max(0L, Math.min(cb.durUs, timelineUs - cb.startUs));
                        VideoMotion.clipFx(cb.anim, localB, cb.durUs, fx);
                        composeV1(layerB, cw, ch, pxB, dimsB[0], dimsB[1], anam, v1Mask, fx);
                        okB = true;
                    }
                }
            }
            if (okA && okB) mixV1(dst, layerA, layerB, VideoMotion.dissolveMix(trP));
            else if (okA) writeV1OnBlack(dst, layerA);
            else if (okB) writeV1OnBlack(dst, layerB);
        } else if (curPx != null && curIdx >= 0 && curIdx < n) {
            VideoMainClip cc = clips.get(curIdx);
            long local = Math.max(0L, Math.min(cc.durUs, timelineUs - cc.startUs));
            VideoMotion.clipFx(cc.anim, local, cc.durUs, fx);
            float flash = 0f;
            int flashColor = 0;
            if (trB >= 0 && (trType == VideoMotion.TR_BLACK || trType == VideoMotion.TR_WHITE)) {
                flash = VideoMotion.flashAmount(trP);
                flashColor = trType == VideoMotion.TR_WHITE ? 0xFFFFFF : 0x000000;
            }
            int[] layer = new int[cw * ch];
            composeV1(layer, cw, ch, curPx, mw, mh, anam, v1Mask, fx);
            writeV1OnBlack(dst, layer);
            // 闪黑 / 闪白：V1 层叠黑底后对整幅画布按 flash 混合（与导出 comp.drawSolid 全画布纯色叠层一致，上层轨道片段不受影响）
            if (flash > 0.0005f) {
                for (int pi = 0; pi < dst.length; pi++) {
                    dst[pi] = 0xFF000000 | blendRgb(dst[pi] & 0xFFFFFF, flashColor, flash);
                }
            }
        }
        // curPx == null 且不在转场窗口：主轨空隙 → V1 保持纯黑底

        // ---- 轨道片段层（轨道1/2/3…，按绝对时间线时间；动画只作用于该片段） ----
        final float caD = (float) cw / Math.max(1, ch);
        for (int i = 0; i < ovs.size(); i++) {
            VideoEditModel.Overlay ov = ovs.get(i);
            if (ov == null || !ov.visible || ov.opacity <= 0f) continue;
            if (!VideoEditModel.overlayActive(ov, timelineUs)) continue;
            long localUs = Math.max(0L, Math.min(ov.durUs, timelineUs - ov.startUs));
            VideoMotion.clipFx(ov.anim, localUs, ov.durUs, fx);
            float effOpacity = Math.max(0f, Math.min(1f, ov.opacity * fx.alpha));
            if (effOpacity <= 0.0005f) continue;
            Bitmap frameBmp = frameFor(ov.path, VideoEditModel.overlaySourceUs(ov, timelineUs), q);
            if (frameBmp == null || frameBmp.isRecycled()) continue;
            final int fw = frameBmp.getWidth(), fh = frameBmp.getHeight();
            int[] fpx = new int[fw * fh];
            frameBmp.getPixels(fpx, 0, fw, 0, 0, fw, fh);
            VideoEditModel.Overlay ovT = ov.copy();
            ovT.scale = ov.scale * fx.scale;
            ovT.posX = ov.posX + fx.dx;
            ovT.posY = ov.posY + fx.dy;
            VideoEditModel.Mat2 m = VideoEditModel.overlayDisplay(ovT, caD);
            float[] inv = new float[4];
            if (!m.invert(inv)) continue;
            final boolean ovMask = ov.mask != null && ov.mask.isOn();
            for (int y = 0; y < ch; y++) {
                float dy = 1f - (y + 0.5f) * 2f / ch - m.ty;
                int row = y * cw;
                for (int x = 0; x < cw; x++) {
                    float dx = (x + 0.5f) * 2f / cw - 1f - m.tx;
                    float lx = inv[0] * dx + inv[1] * dy;
                    if (lx < -1f || lx > 1f) continue;
                    float ly = inv[2] * dx + inv[3] * dy;
                    if (ly < -1f || ly > 1f) continue;
                    float a = effOpacity * (ovMask ? ov.mask.alpha(lx, ly) : 1f);
                    if (a <= 0.0005f) continue;
                    int c = samplePx(fpx, fw, fh, (lx + 1f) * 0.5f, (1f - ly) * 0.5f);
                    dst[row + x] = 0xFF000000 | blendRgb(dst[row + x] & 0xFFFFFF, c, a);
                }
            }
        }
        Bitmap out = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888);
        out.setPixels(dst, 0, cw, 0, 0, cw, ch);
        return out;
    }

    // ==================== 草稿 / 撤销 / JSON ====================

    private static float clampF(float v, float lo, float hi) {
        if (Float.isNaN(v)) return lo;
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static org.json.JSONObject animJson(VideoMotion.Anim a) {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            if (a == null) a = new VideoMotion.Anim();
            o.put("inT", a.inType).put("inUs", a.inUs).put("outT", a.outType).put("outUs", a.outUs);
        } catch (Exception ignored) { }
        return o;
    }

    private static VideoMotion.Anim animFromJson(org.json.JSONObject o) {
        VideoMotion.Anim a = new VideoMotion.Anim();
        if (o == null) return a;
        a.inType = o.optInt("inT", 0);
        a.inUs = o.optLong("inUs", VideoMotion.DEFAULT_ANIM_US);
        a.outType = o.optInt("outT", 0);
        a.outUs = o.optLong("outUs", VideoMotion.DEFAULT_ANIM_US);
        a.normalize();
        return a;
    }

    private static org.json.JSONObject transJson(VideoMotion.Transition t) {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            if (t == null) t = new VideoMotion.Transition();
            o.put("t", t.type).put("dur", t.durUs);
        } catch (Exception ignored) { }
        return o;
    }

    private static VideoMotion.Transition transFromJson(org.json.JSONObject o) {
        if (o == null) return new VideoMotion.Transition();
        VideoMotion.Transition t = new VideoMotion.Transition();
        t.set(o.optInt("t", 0), o.optLong("dur", VideoMotion.DEFAULT_TRANSITION_US));
        return t;
    }

    private static org.json.JSONObject audioJson(VideoAudioClip c) {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            o.put("path", c.path).put("name", c.name).put("start", c.startUs).put("srcIn", c.srcInUs)
                    .put("dur", c.durUs).put("srcDur", c.srcDurUs).put("vol", (double) c.volume)
                    .put("fadeIn", c.fadeInUs).put("fadeOut", c.fadeOutUs);
        } catch (Exception ignored) { }
        return o;
    }

    private static VideoAudioClip audioFromJson(org.json.JSONObject o) {
        if (o == null) return null;
        VideoAudioClip c = new VideoAudioClip();
        c.path = o.optString("path", "");
        c.name = o.optString("name", "");
        if (c.path.isEmpty()) return null;
        if (c.name.isEmpty()) {
            int sl = Math.max(c.path.lastIndexOf('/'), c.path.lastIndexOf('\\'));
            c.name = sl >= 0 ? c.path.substring(sl + 1) : c.path;
        }
        c.startUs = Math.max(0L, o.optLong("start", 0L));
        c.srcInUs = Math.max(0L, o.optLong("srcIn", 0L));
        c.durUs = Math.max(0L, o.optLong("dur", 0L));
        c.srcDurUs = Math.max(0L, o.optLong("srcDur", 0L));
        c.volume = clampF((float) o.optDouble("vol", 1.0), 0f, 2f);
        c.fadeInUs = Math.max(0L, Math.min(3000000L, o.optLong("fadeIn", 0L)));
        c.fadeOutUs = Math.max(0L, Math.min(3000000L, o.optLong("fadeOut", 0L)));
        if (c.durUs < MIN_AUDIO_US) return null;
        return c;
    }

    private static org.json.JSONObject maskJson(VideoEditModel.Mask m) {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("t", m.type).put("ang", (double) m.angleDeg).put("pos", (double) m.pos)
                    .put("cx", (double) m.cx).put("cy", (double) m.cy).put("rx", (double) m.rx).put("ry", (double) m.ry)
                    .put("hw", (double) m.hw).put("hh", (double) m.hh).put("f", (double) m.feather).put("inv", m.invert);
            return o;
        } catch (Exception e) { return new org.json.JSONObject(); }
    }

    private static void maskFromJson(org.json.JSONObject o, VideoEditModel.Mask m) {
        m.reset();
        if (o == null) return;
        m.type = Math.max(0, Math.min(3, o.optInt("t", 0)));
        m.angleDeg = clampF((float) o.optDouble("ang", 0.0), -180f, 180f);
        m.pos = clampF((float) o.optDouble("pos", 0.0), -1f, 1f);
        m.cx = clampF((float) o.optDouble("cx", 0.0), -1f, 1f);
        m.cy = clampF((float) o.optDouble("cy", 0.0), -1f, 1f);
        m.rx = clampF((float) o.optDouble("rx", 0.5), 0.02f, 2f);
        m.ry = clampF((float) o.optDouble("ry", 0.5), 0.02f, 2f);
        m.hw = clampF((float) o.optDouble("hw", 0.5), 0.02f, 2f);
        m.hh = clampF((float) o.optDouble("hh", 0.5), 0.02f, 2f);
        m.feather = clampF((float) o.optDouble("f", 0.2), 0f, 1f);
        m.invert = o.optBoolean("inv", false);
    }

    private static org.json.JSONObject overlayJson(VideoEditModel.Overlay ov) {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("path", ov.path).put("name", ov.name).put("start", ov.startUs).put("srcIn", ov.srcInUs)
                    .put("dur", ov.durUs).put("srcDur", ov.srcDurUs).put("w", ov.srcW).put("h", ov.srcH).put("rot", ov.rotation)
                    .put("ana", (double) ov.anamorphic).put("x", (double) ov.posX).put("y", (double) ov.posY)
                    .put("s", (double) ov.scale).put("r", (double) ov.rotationDeg).put("op", (double) ov.opacity)
                    .put("track", VideoEditModel.overlayTrackId(ov.track))
                    .put("vis", ov.visible).put("mask", maskJson(ov.mask)).put("anim", animJson(ov.anim));
            return o;
        } catch (Exception e) { return new org.json.JSONObject(); }
    }

    private static VideoEditModel.Overlay overlayFromJson(org.json.JSONObject o) {
        if (o == null) return null;
        VideoEditModel.Overlay ov = new VideoEditModel.Overlay();
        ov.path = o.optString("path", "");
        ov.name = o.optString("name", "");
        if (ov.path.isEmpty()) return null;
        if (ov.name.isEmpty()) {
            int sl = Math.max(ov.path.lastIndexOf('/'), ov.path.lastIndexOf('\\'));
            ov.name = sl >= 0 ? ov.path.substring(sl + 1) : ov.path;
        }
        ov.track = o.has("track") ? VideoEditModel.overlayTrackId(o.optInt("track", 0)) : -1;
        ov.startUs = Math.max(0L, o.optLong("start", 0L));
        ov.srcInUs = Math.max(0L, o.optLong("srcIn", 0L));
        ov.durUs = Math.max(0L, o.optLong("dur", 0L));
        ov.srcDurUs = Math.max(0L, o.optLong("srcDur", 0L));
        ov.srcW = Math.max(1, o.optInt("w", 1));
        ov.srcH = Math.max(1, o.optInt("h", 1));
        ov.rotation = VideoEditModel.normDeg(o.optInt("rot", 0));
        ov.anamorphic = VideoEditModel.clampAnamorphic((float) o.optDouble("ana", 1.0));
        ov.posX = clampF((float) o.optDouble("x", 0.0), -1f, 1f);
        ov.posY = clampF((float) o.optDouble("y", 0.0), -1f, 1f);
        ov.scale = clampF((float) o.optDouble("s", 1.0), 0.05f, 10f);
        ov.rotationDeg = clampF((float) o.optDouble("r", 0.0), -360f, 360f);
        ov.opacity = clampF((float) o.optDouble("op", 1.0), 0f, 1f);
        ov.visible = o.optBoolean("vis", true);
        maskFromJson(o.optJSONObject("mask"), ov.mask);
        ov.anim = animFromJson(o.optJSONObject("anim"));
        if (ov.durUs <= 0L) return null;
        return ov;
    }

    /** 异步取轨道片段缩略图（时间线轨道行片段块平铺显示）。 */
    private void ensureOverlayThumb(final String path, final long atUs) {
        if (path == null || path.isEmpty() || overlayThumbs.containsKey(path)) return;
        overlayThumbs.put(path, null);
        new Thread(new Runnable() {
            @Override public void run() {
                Bitmap b = null;
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(path);
                    try { b = mmr.getScaledFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 160); } catch (Throwable ignored) { }
                    if (b == null) { try { b = mmr.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC); } catch (Throwable ignored) { } }
                    if (b != null && Math.max(b.getWidth(), b.getHeight()) > 128) b = fit(b, 128);
                } catch (Throwable ignored) {
                } finally { try { mmr.release(); } catch (Throwable ignored) { } }
                final Bitmap out = b;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (closed) return;
                        if (out != null) {
                            overlayThumbs.put(path, out);
                            if (bar != null) bar.invalidate();
                        } else {
                            overlayThumbs.remove(path);
                        }
                    }
                });
            }
        }, "vedit-ov-thumb").start();
    }

    private String snapshot() {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            // cuts = 旧格式（源入出点）；mainClips = 新格式（绝对起点 + 片段动画）
            org.json.JSONArray cuts = new org.json.JSONArray();
            org.json.JSONArray mainClips = new org.json.JSONArray();
            for (int i = 0; i < timeline.clips.size(); i++) {
                VideoMainClip c = timeline.clips.get(i);
                cuts.put(new org.json.JSONArray().put(c.srcInUs).put(c.srcInUs + c.durUs));
                org.json.JSONObject mc = new org.json.JSONObject();
                mc.put("start", c.startUs).put("srcIn", c.srcInUs).put("dur", c.durUs).put("srcDur", c.srcDurUs);
                mc.put("anim", animJson(c.anim));
                mainClips.put(mc);
            }
            o.put("cuts", cuts).put("mainClips", mainClips);
            o.put("at", playheadUs).put("active", active);
            o.put("lut", lutName).put("mix", Math.round(lutStrength * 100)).put("input", technicalName);
            org.json.JSONArray values = new org.json.JSONArray();
            for (int actual : new int[]{grade.exposure, grade.contrast, grade.highlights, grade.shadows, grade.saturation, grade.temperature, grade.tint})
                values.put(actual);
            o.put("grade", values).put("wheels", matrix(grade.wheels)).put("hsl", matrix(grade.hsl));
            if (grade.points != null) {
                org.json.JSONArray cp = new org.json.JSONArray();
                for (float[] pts : grade.points) {
                    org.json.JSONArray row = new org.json.JSONArray();
                    for (float pt : pts) row.put((double) pt);
                    cp.put(row);
                }
                o.put("points", cp);
            }
            o.put("ana", (double) anamorphic).put("maskV1", maskJson(v1Mask)).put("ovSel", overlaySel);
            org.json.JSONArray ova = new org.json.JSONArray();
            for (int i = 0; i < overlays.size(); i++) ova.put(overlayJson(overlays.get(i)));
            o.put("overlays", ova);
            org.json.JSONArray tra = new org.json.JSONArray();
            for (int i = 0; i < transitions.size(); i++) tra.put(transJson(transitions.get(i)));
            o.put("trans", tra);
            org.json.JSONArray aa = new org.json.JSONArray();
            for (int i = 0; i < audioClips.size(); i++) aa.put(audioJson(audioClips.get(i)));
            o.put("audios", aa);
            o.put("selKind", selKind).put("selIdx", selIndex).put("transSel", transSel).put("audioSel", audioSel);
            o.put("wa", withAudio);
            return o.toString();
        } catch (Exception e) { return ""; }
    }

    private String draftKey() { return video.getAbsolutePath() + ":" + video.length() + ":" + video.lastModified(); }

    private void persistDraft() {
        if (!loaded || timeline.clips.isEmpty() || closed) return;
        String state = snapshot();
        if (!state.isEmpty()) a.getSharedPreferences("movie_edits", 0).edit().putString(draftKey(), state).apply();
    }

    private void restoreDraft() {
        String s = a.getSharedPreferences("movie_edits", 0).getString(draftKey(), "");
        if (!s.isEmpty()) restore(s);
    }

    private void history(boolean redo) {
        List<String> from = redo ? future : past, to = redo ? past : future;
        if (from.isEmpty()) { toast(redo ? "没有可重做的步骤" : "没有可撤销的步骤"); return; }
        to.add(snapshot());
        restore(from.remove(from.size() - 1));
    }

    private void restore(String state) {
        restoring = true;
        try {
            stopPlayback(false);
            org.json.JSONObject o = new org.json.JSONObject(state);
            org.json.JSONArray params = o.getJSONArray("grade");
            if (params.length() != 7) return;
            List<VideoMainClip> fresh = new ArrayList<VideoMainClip>();
            boolean newFormat = o.has("mainClips");
            if (newFormat) {
                org.json.JSONArray mc = o.optJSONArray("mainClips");
                if (mc == null || mc.length() == 0) return;
                for (int k = 0; k < mc.length(); k++) {
                    org.json.JSONObject cj = mc.optJSONObject(k);
                    if (cj == null) continue;
                    long start = Math.max(0L, cj.optLong("start", 0L));
                    long srcIn = Math.max(0L, cj.optLong("srcIn", 0L));
                    long dur = cj.optLong("dur", 0L);
                    if (dur < VideoMainTimeline.MIN_CLIP_US) return;
                    long srcDur = Math.max(0L, cj.optLong("srcDur", durationUs));
                    if (srcDur <= 0L) srcDur = durationUs;
                    VideoMainClip c = new VideoMainClip(srcIn, dur, start);
                    c.srcDurUs = srcDur;
                    c.anim = animFromJson(cj.optJSONObject("anim"));
                    fresh.add(c);
                }
            } else {
                // 旧草稿：只有 cuts（源入出点）→ 按旧行为从 0 首尾相接换算成自由片段
                org.json.JSONArray parts = o.optJSONArray("cuts");
                if (parts == null || parts.length() == 0) return;
                long t = 0L;
                for (int k = 0; k < parts.length(); k++) {
                    org.json.JSONArray row = parts.optJSONArray(k);
                    if (row == null || row.length() < 2) return;
                    long s = row.optLong(0), e = Math.min(durationUs, row.optLong(1));
                    if (e <= s) return;
                    VideoMainClip c = new VideoMainClip(s, e - s, t);
                    c.srcDurUs = durationUs;
                    fresh.add(c);
                    t += e - s;
                }
            }
            if (fresh.isEmpty()) return;
            Collections.sort(fresh, new Comparator<VideoMainClip>() {
                @Override public int compare(VideoMainClip x, VideoMainClip y) { return Long.compare(x.startUs, y.startUs); }
            });
            long prevEnd = 0L;
            for (int k = 0; k < fresh.size(); k++) {
                VideoMainClip c = fresh.get(k);
                if (c.startUs < prevEnd - VideoMainTimeline.TOUCH_TOL_US) return;
                if (c.endUs() > prevEnd) prevEnd = c.endUs();
            }
            timeline.clips.clear();
            timeline.clips.addAll(fresh);
            if (!newFormat) {
                org.json.JSONArray oldAnims = o.optJSONArray("anims");
                if (oldAnims != null) {
                    for (int k = 0; k < timeline.clips.size() && k < oldAnims.length(); k++) {
                        timeline.clips.get(k).anim = animFromJson(oldAnims.optJSONObject(k));
                    }
                }
            }
            transitions.clear();
            org.json.JSONArray tra = o.optJSONArray("trans");
            int need = Math.max(0, timeline.clips.size() - 1);
            for (int k = 0; k < need; k++) {
                transitions.add(tra != null && k < tra.length()
                        ? transFromJson(tra.optJSONObject(k)) : new VideoMotion.Transition());
            }
            if (newFormat) {
                playheadUs = clampPlayhead(o.optLong("at", 0L));
            } else {
                int oa = Math.max(0, Math.min(timeline.clips.size() - 1, o.optInt("active", 0)));
                VideoMainClip oc = timeline.clips.get(oa);
                long srcAt = o.optLong("at", oc.srcInUs);
                long local = Math.max(0L, Math.min(Math.max(0L, oc.durUs - 1L), srcAt - oc.srcInUs));
                playheadUs = clampPlayhead(oc.startUs + local);
            }
            active = clipAtPlayhead();
            // 调色 / LUT
            for (int j = 0; j < 7; j++) gradeSliders.get(j).setValue(params.optInt(j));
            grade.exposure = gradeSliders.get(0).value();
            grade.contrast = gradeSliders.get(1).value();
            grade.highlights = gradeSliders.get(2).value();
            grade.shadows = gradeSliders.get(3).value();
            grade.saturation = gradeSliders.get(4).value();
            grade.temperature = gradeSliders.get(5).value();
            grade.tint = gradeSliders.get(6).value();
            restoreAdvanced(o);
            strengthSlider.setValue(o.optInt("mix", 100));
            lutStrength = o.optInt("mix", 100) / 100f;
            String style = o.optString("lut", ""), input = o.optString("input", "");
            selectLut(looks.contains(style) ? style : "");
            loadTechnical(looks.contains(input) ? input : "");
            if (!style.equals(lutName) || !input.equals(technicalName)) toast("草稿中的 LUT 已移除，请重新选择");
            if (o.has("wa")) withAudio = o.optBoolean("wa", true);
            // 多轨 / 遮罩 / 变宽（旧草稿缺键 → 默认关 / 无 / 无叠加）
            if (o.has("ana")) anamorphic = VideoEditModel.clampAnamorphic((float) o.optDouble("ana", 1.0));
            maskFromJson(o.optJSONObject("maskV1"), v1Mask);
            long total = totalKeptUs();
            overlays.clear();
            overlaySel = -1;
            org.json.JSONArray ova = o.optJSONArray("overlays");
            if (ova != null) {
                for (int k = 0; k < ova.length(); k++) {
                    VideoEditModel.Overlay dov = overlayFromJson(ova.optJSONObject(k));
                    if (dov != null && new File(dov.path).isFile()) {
                        // 旧草稿没有 track 键：按原叠放下标迁移到 轨道1、轨道2…（每层一轨，叠放顺序不变）
                        int tr = dov.track < 0 ? VideoEditModel.overlayTrackId(k) : VideoEditModel.overlayTrackId(dov.track);
                        dov.track = tr;
                        // 不按当前主轨总长平移已保存位置：主轨缩短后重开 / 撤销不应让轨道片段意外移位或互相重叠
                        if (dov.startUs < 0L) dov.startUs = 0L;
                        overlays.add(dov);
                        ensureOverlayThumb(dov.path, dov.srcInUs);
                    }
                }
                VideoEditModel.resolveOverlayTrackOverlaps(overlays);
            }
            audioClips.clear();
            audioSel = -1;
            int skippedAudio = 0;
            org.json.JSONArray aa = o.optJSONArray("audios");
            if (aa != null) {
                for (int k = 0; k < aa.length() && k < 8; k++) {
                    VideoAudioClip ac = audioFromJson(aa.optJSONObject(k));
                    if (ac == null || ac.path.isEmpty() || !new File(ac.path).isFile()) { skippedAudio++; continue; }
                    if (total > 0L && ac.durUs > total) ac.durUs = total;
                    ac.startUs = Math.max(0L, Math.min(ac.startUs, Math.max(0L, total - ac.durUs)));
                    if (ac.durUs < MIN_AUDIO_US) { skippedAudio++; continue; }
                    audioClips.add(ac);
                }
            }
            // 选择状态
            int rk = o.optInt("selKind", VideoEditUiTimeline.SEL_MAIN);
            int ri = o.optInt("selIdx", active);
            transSel = o.optInt("transSel", -1);
            selKind = VideoEditUiTimeline.SEL_MAIN;
            selIndex = active >= 0 ? active : 0;
            maskTarget = 0;
            anamTarget = 0;
            if (rk == VideoEditUiTimeline.SEL_OVERLAY && !overlays.isEmpty()) {
                selKind = VideoEditUiTimeline.SEL_OVERLAY;
                selIndex = Math.max(0, Math.min(overlays.size() - 1, ri));
                maskTarget = 1;
                anamTarget = 1;
            } else if (rk == VideoEditUiTimeline.SEL_AUDIO && !audioClips.isEmpty()) {
                selKind = VideoEditUiTimeline.SEL_AUDIO;
                selIndex = Math.max(0, Math.min(audioClips.size() - 1, ri));
            } else if (rk == VideoEditUiTimeline.SEL_TRANSITION && timeline.clips.size() >= 2) {
                selKind = VideoEditUiTimeline.SEL_TRANSITION;
                selIndex = Math.max(0, Math.min(timeline.clips.size() - 2, ri));
                transSel = selIndex;
            } else if (rk == VideoEditUiTimeline.SEL_NONE) {
                selKind = VideoEditUiTimeline.SEL_NONE;
                selIndex = -1;
            }
            overlaySel = selKind == VideoEditUiTimeline.SEL_OVERLAY ? selIndex : -1;
            audioSel = selKind == VideoEditUiTimeline.SEL_AUDIO ? selIndex : -1;
            clearLayerFrames();
            frameBase = null;
            frameBaseUs = -1L;
            syncAudioSwitches();
            syncAllUi();
            if (ova != null && overlays.size() < ova.length()) toast("部分轨道片段文件已丢失，已跳过");
            if (skippedAudio > 0) toast("部分音频片段文件已丢失，已跳过");
            if (bar != null) { bar.follow(); bar.invalidate(); }
            onBarMoved(true);
        } catch (Exception bad) {
            toast("无法恢复视频草稿");
        } finally {
            restoring = false;
        }
    }

    // ==================== 代理剪辑 ====================

    private void addProxyCard(LinearLayout body) {
        File px = VideoProxy.existing(a, video);
        if (!(origBlocked || px != null || origLong > VideoProxy.LONG_SIDE)) return;
        proxyCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        proxyCard.addView(Ui.text(a, "代理剪辑", 14, M3.ON_SURFACE, true),
                Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S2));
        proxyCard.addView(Ui.caption(a, "生成 720p 精简副本（H.264 + AAC）专门用来剪辑：预览 / 拖动更快，原片不会改动。"),
                Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S2));
        proxyBox = Ui.vbox(a);
        proxyCard.addView(proxyBox, new LinearLayout.LayoutParams(-1, -2));
        body.addView(proxyCard, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        paintProxyCard();
    }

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
            proxyBox.addView(proxyBar, Ui.lpMargin(a, -1, dp(4), 0, Ui.S2, 0, 0));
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
                    }), new LinearLayout.LayoutParams(0, dp(Ui.TOUCH), 1f));
                }
            } else {
                btns.addView(Ui.button(a, "用代理剪辑", Ui.BTN_GHOST, new View.OnClickListener() {
                    @Override public void onClick(View v) { setEditSource(true); }
                }), new LinearLayout.LayoutParams(0, dp(Ui.TOUCH), 1f));
            }
            TextView del = Ui.button(a, "删除代理", Ui.BTN_GHOST, new View.OnClickListener() {
                @Override public void onClick(View v) { confirmDeleteProxy(); }
            });
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(0, dp(Ui.TOUCH), 1f);
            dlp.leftMargin = dp(Ui.S2);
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

    private void setEditSource(boolean proxy) {
        stopPlayback(false);
        File px = VideoProxy.existing(a, video);
        if (proxy && px == null) return;
        editFile = proxy ? px : video;
        usingProxy = proxy && px != null;
        frameBase = null;
        frameBaseUs = -1L;
        clearLayerFrames();
        requestPreview();
        paintProxyCard();
        updateSizeHint();
        setStatus(Ui.TONE_OK, usingProxy
                ? "已改用代理剪辑：" + VideoProxy.describe(px)
                : "已改用原片剪辑");
    }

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
                    clearLayerFrames();
                    requestPreview();
                }
                paintProxyCard();
                updateSizeHint();
                setStatus(Ui.TONE_OK, "代理已删除");
            }
        }, "取消", null);
    }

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

    private void startProxyGen() {
        stopPlayback(false);
        if (proxying) return;
        if (exporting) { toast("正在导出，等导出完再生成代理"); return; }
        if (origBlocked) return;
        if (VideoProxy.existing(a, video) != null) { paintProxyCard(); return; }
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
                            clearLayerFrames();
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

    private void updateProxyProgress() {
        if (closed || !proxying) return;
        if (proxyStageTv != null) proxyStageTv.setText(proxyStage.length() > 0 ? proxyStage : "正在生成代理…");
        if (proxyPctTv != null) proxyPctTv.setText(proxyPct < 0 ? "" : proxyPct + "%");
        if (proxyBar != null && proxyPct >= 0) proxyBar.setProgress(Math.max(0, Math.min(100, proxyPct)));
    }

    // ==================== 导出 ====================

    private void startExport() {
        if (exporting) return;
        if (proxying) { toast("正在生成代理，稍等一下"); return; }
        if (timeline.clips.isEmpty()) { toast("至少要保留一段"); return; }
        stopPlayback(false);
        if (!loaded || closed) return;
        if ((!lutName.isEmpty() && lut == null) || (!technicalName.isEmpty() && technical == null)) {
            toast("LUT 尚未就绪，请等待或取消选择");
            return;
        }
        ensureTransitions();
        final VideoEditExport.Options opt = new VideoEditExport.Options();
        opt.requireAudio = originalSound;
        opt.hevc = hevc;
        opt.bitrateMbps = mbps;
        opt.frameLimit = frameLimit;
        opt.sdrOutput = technical != null;
        final EditorPage.LutData input = technical;
        // 主轨片段：按时间线顺序带绝对起点（有空隙的段也照样传，空隙由引擎生成黑底帧）
        for (int i = 0; i < timeline.clips.size(); i++) {
            VideoMainClip c = timeline.clips.get(i);
            if (c.durUs < VideoMainTimeline.MIN_CLIP_US) { toast("有一段太短了（至少 0.5 秒）"); return; }
            opt.segments.add(new VideoEditExport.Segment(c.srcInUs, c.srcInUs + c.durUs, c.startUs));
            VideoMotion.Anim an = c.anim == null ? new VideoMotion.Anim() : c.anim.copy();
            an.normalize();
            opt.segmentAnims.add(an);
        }
        opt.grade = grade.copy();
        opt.lut = lut;
        opt.lutStrength = lutStrength;
        opt.maxLongSide = SIZE_OPTS[sizeIdx];
        opt.withAudio = withAudio;
        // 多轨 / 遮罩 / 变宽：与预览使用同一套模型参数
        opt.anamorphic = anamorphic;
        opt.mask = v1Mask.copy();
        List<VideoEditModel.Overlay> expOvs = new ArrayList<VideoEditModel.Overlay>();
        for (VideoEditModel.Overlay ov : overlays) {
            if (ov == null || !ov.visible) continue;
            if (ov.path == null || !new File(ov.path).isFile()) {
                toast("轨道片段文件已丢失：" + ov.name + "，请先删除该片段或重新添加");
                return;
            }
            expOvs.add(ov.copy());
        }
        VideoEditModel.sortOverlaysForRender(expOvs);
        opt.overlays.addAll(expOvs);
        // 转场：按边界 0..segments.size()-2 对齐（无转场用 NONE；有空隙的边界引擎忽略）
        for (int i = 0; i + 1 < timeline.clips.size(); i++) {
            VideoMotion.Transition tr = transAt(i);
            opt.transitions.add(tr == null ? new VideoMotion.Transition() : tr.copy());
        }
        // 独立音频轨：逐项检查文件存在，绝对 startUs 不变
        for (int i = 0; i < audioClips.size(); i++) {
            VideoAudioClip ac = audioClips.get(i);
            if (ac == null) continue;
            if (ac.path == null || ac.path.isEmpty() || !new File(ac.path).isFile()) {
                toast("音频片段文件已丢失：" + (ac.name == null || ac.name.isEmpty() ? "音频" : ac.name)
                        + "，请先删除该片段或重新添加");
                return;
            }
            opt.audioClips.add(ac.copy());
        }

        final boolean fromProxy = usingProxy && (origBlocked || sizeIdx == 2);
        final File exportSrc = fromProxy ? editFile : video;
        final File dst = outFile();
        final File partial = new File(dst.getParentFile(), ".studio-" + java.util.UUID.randomUUID().toString() + ".part.mp4");
        exporting = true;
        job = new VideoEditExport();
        exportStartMs = SystemClock.uptimeMillis();
        ui.postDelayed(exportTicker, 1000);
        exportBtn.setEnabled(false);
        exportBtn.setAlpha(0.45f);
        exportBtn.setText("正在导出…");
        if (exportTopBtn != null) {
            exportTopBtn.setEnabled(false);
            exportTopBtn.setAlpha(0.55f);
            exportTopBtn.setText("导出中");
        }
        cancelBtn.setEnabled(true);
        cancelBtn.setVisibility(View.VISIBLE);
        switchPane(PANE_EXPORT);
        setExportProgress("准备中…", -1, true);
        setStatus(Ui.TONE_WARN, "正在导出 " + timeline.clips.size() + " 段"
                + (opt.overlays.isEmpty() ? "" : " · 轨道片段 " + opt.overlays.size() + " 段")
                + (opt.audioClips.isEmpty() ? "" : " · 音频 " + opt.audioClips.size() + " 段")
                + (opt.transitions.isEmpty() ? "" : " · 转场对齐 " + opt.transitions.size() + " 个边界") + "…");
        Diag.log("vedit", "导出开始：" + video.getName() + " 主轨段数=" + timeline.clips.size()
                + " 总长=" + totalKeptUs() + " 空隙=" + timelineHasGap()
                + " 转场=" + opt.transitions.size() + " 动画=" + anyClipAnimOn()
                + " 音频片段=" + opt.audioClips.size()
                + " LUT=" + (lut == null ? "无" : lutName) + " 强度=" + lutStrength
                + " 长边=" + opt.maxLongSide + " 原声=" + withAudio
                + " 变宽=" + anamorphic + " 主轨遮罩=" + maskTypeName(v1Mask.type)
                + " 轨道片段=" + opt.overlays.size()
                + " 源=" + (fromProxy ? "代理" : "原片"));
        new Thread(new Runnable() {
            @Override public void run() {
                final long t0 = SystemClock.uptimeMillis();
                try {
                    if (opt.grade.advanced() || input != null || (opt.lut != null && opt.lut.is1D)) {
                        opt.lut = StudioLook.bake(65, input, opt.grade, opt.lut, opt.lutStrength);
                        opt.grade = new VideoGrade.Params();
                        opt.lutStrength = 1;
                    }
                    job.run(exportSrc, opt, partial, new VideoEditExport.Stage() {
                        @Override public void onStage(String stage, int pct) {
                            setExportProgress(stage, pct, pct < 0);
                            if (pct >= 0) setStatus(Ui.TONE_WARN, "正在导出 " + pct + "% · " + (stage == null ? "" : stage));
                        }
                    });
                    if (closed || dst.exists() || !partial.renameTo(dst)) {
                        partial.delete();
                        throw new java.io.IOException("未能发布成片，文件未覆盖");
                    }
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
                    try { if (partial.exists()) partial.delete(); } catch (Throwable ignored) { }
                    Diag.log("vedit", "导出失败（" + (SystemClock.uptimeMillis() - t0) + "ms）：" + t);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            exporting = false;
                            if (closed) return;
                            exportBox.setVisibility(View.GONE);
                            exportBtn.setText("开始导出");
                            cancelBtn.setVisibility(View.GONE);
                            exportBtn.setEnabled(true);
                            exportBtn.setAlpha(1f);
                            if (exportTopBtn != null) {
                                exportTopBtn.setText("导出");
                                exportTopBtn.setEnabled(true);
                                exportTopBtn.setAlpha(1f);
                            }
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
        for (int i = 0; dst.exists() && i < 100; i++) {
            String stamp = new SimpleDateFormat("HHmmssSSS", Locale.US).format(new Date());
            dst = new File(dir, base + "_编辑_" + stamp + "_" + i + ".mp4");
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
                    if (exportDot != null) exportDot.setTone(pct >= 100 ? Ui.TONE_OK : Ui.TONE_WARN);
                }
            }
        });
    }

    private void toast(String s) {
        try {
            UiDialog.snack(a, s);
        } catch (Throwable ignored) { }
    }

    // ==================== 时间线宿主 ====================

    private final VideoEditUiTimeline.Host timelineHost = new VideoEditUiTimeline.Host() {
        @Override public VideoMainTimeline timeline() { return timeline; }
        @Override public long totalUs() { return timeline.totalUs(); }
        @Override public long playheadUs() { return playheadUs; }
        @Override public int selKind() { return selKind; }
        @Override public int selIndex() { return selIndex; }
        @Override public List<VideoEditModel.Overlay> overlays() { return overlays; }
        @Override public List<VideoAudioClip> audios() { return audioClips; }
        @Override public VideoMotion.Transition transitionAt(int i) { return transAt(i); }
        @Override public int stripCount() { return strip == null ? 0 : strip.length; }
        @Override public Bitmap stripFrame(int k) { return strip == null || k < 0 || k >= strip.length ? null : strip[k]; }
        @Override public long durationUs() { return VideoEditPage.this.durationUs; }
        @Override public Bitmap overlayThumb(String path) { return overlayThumbs.get(path); }
        @Override public long snapGuideUs() { return snapGuideUs; }
        @Override public long overlayDragPreviewUs(int idx, long fallbackUs) {
            if (idx >= 0 && idx == overlayDragPreviewIdx && overlayDragPreviewStartUs >= 0L) return overlayDragPreviewStartUs;
            return fallbackUs;
        }

        @Override public void onScrub(long t, boolean settled) {
            clearSnapPreview();
            scrubTo(t, settled);
        }

        @Override public void onSelectMain(int idx) {
            if (selKind == VideoEditUiTimeline.SEL_MAIN && selIndex == idx) { active = idx; return; }
            selectKind(VideoEditUiTimeline.SEL_MAIN, idx);
        }

        @Override public void onSelectOverlay(int idx) {
            if (selKind == VideoEditUiTimeline.SEL_OVERLAY && selIndex == idx) return;
            selectKind(VideoEditUiTimeline.SEL_OVERLAY, idx);
        }

        @Override public void onSelectAudio(int idx) {
            if (selKind == VideoEditUiTimeline.SEL_AUDIO && selIndex == idx) return;
            selectKind(VideoEditUiTimeline.SEL_AUDIO, idx);
        }

        @Override public void onSelectTransition(int idx) {
            selectKind(VideoEditUiTimeline.SEL_TRANSITION, idx);
            switchPane(PANE_TRANS);
        }

        @Override public void onGestureStart() {
            clearSnapPreview();
            previewOverrideUs = -1L;
            gesturePlayheadUs = playheadUs;
            undoPastBak = new ArrayList<String>(past);
            undoFutureBak = new ArrayList<String>(future);
            undoBackupValid = true;
            remember();
        }

        @Override public void onMainMove(int idx, long wantStart, boolean settled) {
            moveMainClip(idx, wantStart, settled);
            if (settled) finishUndoGesture();
        }

        @Override public void onMainTrim(int segIdx, int which, long origEdgeUs, long wantUs, boolean settled) {
            trimSegHandle(segIdx, which, origEdgeUs, wantUs, settled);
            if (settled) finishUndoGesture();
        }

        @Override public void onOverlayMove(int idx, long wantStart, int wantTrack, long origStartUs, int origTrack, boolean settled) {
            if (idx < 0 || idx >= overlays.size()) return;
            VideoEditModel.Overlay ov = overlays.get(idx);
            if (ov == null) return;
            long total = totalKeptUs();
            int from = VideoEditModel.overlayTrackId(origTrack);
            int to = VideoEditModel.overlayTrackId(wantTrack);
            if (!settled) {
                if (to != from) {
                    // 跨轨拖动中：不提交模型，只更新目标轨浮层落点与吸附对齐线
                    long[] g = new long[]{-1L};
                    long cand = overlayDropCandidate(idx, wantStart, to, origStartUs, ov.durUs, total, g);
                    overlayDragPreviewIdx = idx;
                    overlayDragPreviewStartUs = cand;
                    snapGuideUs = g[0];
                    // 顶部状态与浮层保持一致：仅在目标轨 / 可落 / 对齐状态变化时刷新
                    boolean free = VideoEditModel.overlayTrackFree(overlays, idx, to, cand, ov.durUs);
                    boolean aligned = free && g[0] >= 0L;
                    if (to != overlayDragHintTrack || free != overlayDragHintOk || aligned != overlayDragHintAligned) {
                        overlayDragHintTrack = to;
                        overlayDragHintOk = free;
                        overlayDragHintAligned = aligned;
                        if (free) setStatus(Ui.TONE_OK, "松手移到 " + trackName(to) + (aligned ? " · 已对齐" : ""));
                        else setStatus(Ui.TONE_WARN, trackName(to) + "该位置已被占用，松手保持原位");
                    }
                    if (bar != null) bar.invalidate();
                    return;
                }
                // 同轨水平拖动：实时吸附并夹在该轨前后邻居之间；原位不动时直接保留原起点
                ov.track = from;
                long guide = -1L;
                if (wantStart == origStartUs) {
                    ov.startUs = Math.max(0L, origStartUs);
                } else {
                    collectSnapTargets(idx, -1, -1);
                    VideoEditModel.snapStartOrEnd(wantStart, ov.durUs, snapThresholdUs(), snapTargets, snapScratch);
                    long w = snapScratch.startUs;
                    long cl = VideoEditModel.clampOverlayStartOnTrack(overlays, idx, from, w, ov.durUs, total, origStartUs);
                    ov.startUs = cl;
                    if (snapScratch.guideUs >= 0L && cl == w) guide = snapScratch.guideUs;
                }
                snapGuideUs = guide;
                overlayDragPreviewIdx = -1;
                if (overlayDragHintTrack >= 0) {
                    // 跨轨后不松手拖回原轨：清掉跨轨实时提示，恢复普通状态摘要
                    overlayDragHintTrack = -1;
                    overlayDragHintOk = false;
                    overlayDragHintAligned = false;
                    setStatusSummary();
                }
                afterLiveEdit();
                return;
            }
            if (to != from) {
                // 跨轨：目标轨该时间段空闲才落下；被占用则保持原轨原位并提示
                // 纯竖拖保持原起点；有横向位移才夹进总长并参与吸附（落点即检查点）
                long[] g = new long[]{-1L};
                long cand = overlayDropCandidate(idx, wantStart, to, origStartUs, ov.durUs, total, g);
                clearSnapPreview();
                if (VideoEditModel.overlayTrackFree(overlays, idx, to, cand, ov.durUs)) {
                    ov.track = to;
                    ov.startUs = cand;
                    finishUndoGesture();
                    syncAllUi();
                    finishOverlayDrag();
                    setStatus(Ui.TONE_OK, "已移到 " + trackName(to) + " · " + ov.name + "（" + secs(cand) + "s 起）"
                            + (g[0] >= 0L ? " · 已对齐" : ""));
                    return;
                }
                ov.track = from;
                ov.startUs = Math.max(0L, origStartUs);   // 目标轨被占用：直接复原原轨原位，不按总长夹紧
                finishUndoGesture();
                finishOverlayDrag();
                toast(trackName(to) + "该位置已有片段，已保持原位");
                setStatus(Ui.TONE_WARN, "未移动：" + trackName(to) + "该位置已被占用");
                return;
            }
            // 同轨松手（或取消还原）：want 未变（取消 / 原位松手）直接复原原起点；否则吸附并夹在原轨空档内
            ov.track = from;
            if (wantStart == origStartUs) {
                ov.startUs = Math.max(0L, origStartUs);
            } else {
                collectSnapTargets(idx, -1, -1);
                VideoEditModel.snapStartOrEnd(wantStart, ov.durUs, snapThresholdUs(), snapTargets, snapScratch);
                long w = snapScratch.startUs;
                ov.startUs = VideoEditModel.clampOverlayStartOnTrack(overlays, idx, from, w, ov.durUs, total, origStartUs);
            }
            finishUndoGesture();
            clearSnapPreview();
            onBarMoved(true);
            syncLayerUi();
            rebuildOverlayList();
        }

        @Override public void onOverlayTrimLeft(int idx, long origStartUs, long wantStart, boolean settled) {
            if (idx < 0 || idx >= overlays.size()) return;
            VideoEditModel.Overlay ov = overlays.get(idx);
            if (ov == null) return;
            long guide = -1L;
            if (wantStart == origStartUs) {
                // 无水平位移：直接还原按下时的裁剪范围，不重新吸附也不重新夹紧
                long oldEnd = ov.endUs();
                long d = origStartUs - ov.startUs;
                ov.startUs = origStartUs;
                ov.srcInUs = Math.max(0L, ov.srcInUs + d);
                ov.durUs = Math.max(0L, oldEnd - origStartUs);
            } else {
                int tr = VideoEditModel.overlayTrackId(ov.track);
                long[] bounds = VideoEditModel.overlayTrackBounds(overlays, idx, tr, ov.startUs);
                collectSnapTargets(idx, -1, -1);
                VideoEditModel.snapPoint(wantStart, snapThresholdUs(), snapTargets, snapScratch);
                long want = snapScratch.startUs;
                guide = snapScratch.guideUs;
                VideoEditModel.applyOverlayTrimLeft(ov, Math.max(want, bounds[0]));
                if (guide >= 0L && ov.startUs != want) guide = -1L;
            }
            if (settled) {
                finishUndoGesture();
                previewOverrideUs = -1L;
                clearSnapPreview();
                onBarMoved(true);
                syncLayerUi();
                rebuildOverlayList();
            } else {
                previewOverrideUs = ov.startUs;
                snapGuideUs = guide;
                overlayDragPreviewIdx = -1;
                afterLiveEdit();
            }
        }

        @Override public void onOverlayTrimRight(int idx, long origEndUs, long wantEnd, boolean settled) {
            if (idx < 0 || idx >= overlays.size()) return;
            VideoEditModel.Overlay ov = overlays.get(idx);
            if (ov == null) return;
            long guide = -1L;
            if (wantEnd == origEndUs) {
                // 无水平位移：直接还原按下时的时长，不重新夹紧（主轨缩短后不会被误截短）
                ov.durUs = Math.max(0L, origEndUs - ov.startUs);
            } else {
                int tr = VideoEditModel.overlayTrackId(ov.track);
                long[] bounds = VideoEditModel.overlayTrackBounds(overlays, idx, tr, ov.startUs);
                collectSnapTargets(idx, -1, -1);
                VideoEditModel.snapPoint(wantEnd, snapThresholdUs(), snapTargets, snapScratch);
                long want = snapScratch.startUs;
                guide = snapScratch.guideUs;
                // 源时长未知时允许在同一手势内缩回原时长（否则上限会被当前更短的时长卡住）
                if (ov.srcDurUs <= 0L && origEndUs - ov.startUs > ov.durUs) ov.durUs = origEndUs - ov.startUs;
                VideoEditModel.applyOverlayTrimRight(ov, Math.min(want, bounds[1]), totalKeptUs());
                if (guide >= 0L && ov.endUs() != want) guide = -1L;
            }
            if (settled) {
                finishUndoGesture();
                previewOverrideUs = -1L;
                clearSnapPreview();
                onBarMoved(true);
                syncLayerUi();
                rebuildOverlayList();
            } else {
                previewOverrideUs = Math.max(ov.startUs, ov.endUs() - 1L);
                snapGuideUs = guide;
                overlayDragPreviewIdx = -1;
                afterLiveEdit();
            }
        }

        @Override public void onAudioMove(int idx, long wantStart, boolean settled) {
            if (idx < 0 || idx >= audioClips.size()) return;
            VideoAudioClip c = audioClips.get(idx);
            long cur = c.startUs;
            long want = wantStart, guide = -1L;
            if (wantStart != cur) {
                collectSnapTargets(-1, -1, idx);
                VideoEditModel.snapStartOrEnd(wantStart, c.durUs, snapThresholdUs(), snapTargets, snapScratch);
                want = snapScratch.startUs;
                guide = snapScratch.guideUs;
            }
            applyAudioMove(idx, want);
            if (guide >= 0L && c.startUs != want) guide = -1L;
            if (settled) {
                finishUndoGesture();
                clearSnapPreview();
                onBarMoved(true);
            } else {
                snapGuideUs = guide;
                overlayDragPreviewIdx = -1;
                afterLiveEdit();
            }
        }

        @Override public void onAudioTrimLeft(int idx, long origStartUs, long wantStart, boolean settled) {
            if (idx < 0 || idx >= audioClips.size()) return;
            VideoAudioClip c = audioClips.get(idx);
            if (c == null) return;
            long guide = -1L;
            if (wantStart == origStartUs) {
                // 无水平位移：直接还原按下时的裁剪范围，不重新吸附也不重新夹紧
                long oldEnd = c.endUs();
                long d = origStartUs - c.startUs;
                c.startUs = origStartUs;
                c.srcInUs = Math.max(0L, c.srcInUs + d);
                c.durUs = Math.max(0L, oldEnd - origStartUs);
            } else {
                collectSnapTargets(-1, -1, idx);
                VideoEditModel.snapPoint(wantStart, snapThresholdUs(), snapTargets, snapScratch);
                long want = snapScratch.startUs;
                guide = snapScratch.guideUs;
                applyAudioTrimLeft(idx, want);
                if (guide >= 0L && c.startUs != want) guide = -1L;
            }
            if (settled) {
                finishUndoGesture();
                previewOverrideUs = -1L;
                clearSnapPreview();
                onBarMoved(true);
            } else {
                previewOverrideUs = c.startUs;
                snapGuideUs = guide;
                overlayDragPreviewIdx = -1;
                afterLiveEdit();
            }
        }

        @Override public void onAudioTrimRight(int idx, long origEndUs, long wantEnd, boolean settled) {
            if (idx < 0 || idx >= audioClips.size()) return;
            VideoAudioClip c = audioClips.get(idx);
            if (c == null) return;
            long guide = -1L;
            if (wantEnd == origEndUs) {
                // 无水平位移：直接还原按下时的时长，不重新夹紧（主轨缩短后不会被误截短）
                c.durUs = Math.max(0L, origEndUs - c.startUs);
            } else {
                collectSnapTargets(-1, -1, idx);
                VideoEditModel.snapPoint(wantEnd, snapThresholdUs(), snapTargets, snapScratch);
                long want = snapScratch.startUs;
                guide = snapScratch.guideUs;
                // 源时长未知时允许在同一手势内缩回原时长
                if (c.srcDurUs <= 0L && origEndUs - c.startUs > c.durUs) c.durUs = origEndUs - c.startUs;
                applyAudioTrimRight(idx, want);
                if (guide >= 0L && c.endUs() != want) guide = -1L;
            }
            if (settled) {
                finishUndoGesture();
                previewOverrideUs = -1L;
                clearSnapPreview();
                onBarMoved(true);
            } else {
                previewOverrideUs = Math.max(c.startUs, c.endUs() - 1L);
                snapGuideUs = guide;
                overlayDragPreviewIdx = -1;
                afterLiveEdit();
            }
        }

        @Override public void onMainRestore(int idx, long origStartUs) {
            restoreUndoOnCancel();
            if (idx < 0 || idx >= timeline.clips.size()) { clearSnapPreview(); if (bar != null) bar.invalidate(); return; }
            timeline.clips.get(idx).startUs = Math.max(0L, origStartUs);
            clearSnapPreview();
            if (bar != null) bar.invalidate();
            onBarMoved(true);
        }

        @Override public void onOverlayRestore(int idx, long origStartUs, int origTrack) {
            restoreUndoOnCancel();
            if (idx < 0 || idx >= overlays.size()) { clearSnapPreview(); if (bar != null) bar.invalidate(); return; }
            VideoEditModel.Overlay ov = overlays.get(idx);
            if (ov == null) { clearSnapPreview(); if (bar != null) bar.invalidate(); return; }
            ov.track = VideoEditModel.overlayTrackId(origTrack);
            ov.startUs = Math.max(0L, origStartUs);
            clearSnapPreview();
            if (bar != null) bar.invalidate();
            onBarMoved(true);
            syncLayerUi();
            rebuildOverlayList();
        }

        @Override public void onAudioRestore(int idx, long origStartUs) {
            restoreUndoOnCancel();
            if (idx >= 0 && idx < audioClips.size()) audioClips.get(idx).startUs = Math.max(0L, origStartUs);
            clearSnapPreview();
            if (bar != null) bar.invalidate();
            onBarMoved(true);
        }

        @Override public void onMainTrimRestore(int idx, long origStartUs, long origSrcInUs, long origDurUs) {
            restoreUndoOnCancel();
            if (idx >= 0 && idx < timeline.clips.size()) {
                VideoMainClip c = timeline.clips.get(idx);
                if (c != null) {
                    c.startUs = Math.max(0L, origStartUs);
                    c.srcInUs = Math.max(0L, origSrcInUs);
                    c.durUs = Math.max(0L, origDurUs);
                }
            }
            clearSnapPreview();
            if (bar != null) bar.invalidate();
            onBarMoved(true);
        }

        @Override public void onOverlayTrimRestore(int idx, long origStartUs, long origSrcInUs, long origDurUs) {
            restoreUndoOnCancel();
            if (idx >= 0 && idx < overlays.size()) {
                VideoEditModel.Overlay ov = overlays.get(idx);
                if (ov != null) {
                    ov.startUs = Math.max(0L, origStartUs);
                    ov.srcInUs = Math.max(0L, origSrcInUs);
                    ov.durUs = Math.max(0L, origDurUs);
                }
            }
            clearSnapPreview();
            if (bar != null) bar.invalidate();
            onBarMoved(true);
            syncLayerUi();
            rebuildOverlayList();
        }

        @Override public void onAudioTrimRestore(int idx, long origStartUs, long origSrcInUs, long origDurUs) {
            restoreUndoOnCancel();
            if (idx >= 0 && idx < audioClips.size()) {
                VideoAudioClip c = audioClips.get(idx);
                if (c != null) {
                    c.startUs = Math.max(0L, origStartUs);
                    c.srcInUs = Math.max(0L, origSrcInUs);
                    c.durUs = Math.max(0L, origDurUs);
                }
            }
            clearSnapPreview();
            if (bar != null) bar.invalidate();
            onBarMoved(true);
        }

        @Override public void onAddOverlay() { pickOverlay(); }
        @Override public void onAddAudio() { pickAudio(); }
    };
}