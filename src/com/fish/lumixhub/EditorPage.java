package com.fish.lumixhub;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import com.fish.BeautyPage;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 专业编辑器（对齐 Pixelshop 编辑工作台）：
 *   1. 基础光影色彩：曝光、对比度、高光、阴影、色温、色调、自然饱和度、饱和度
 *   2. 四通道曲线：RGB 主曲线 + 红/绿/蓝独立控制点曲线
 *   3. 八通道 HSL：红、橙、黄、绿、青、蓝、紫、洋红（色相 / 饱和度 / 明度）
 *   4. 三种局部蒙版：径向、线性渐变、手绘画笔 + 红色遮罩预览开关
 *   5. 几何裁剪变换：自由比例（原比例 / 1:1 / 3:2 / 4:3 / 16:9）、旋转 90°、微调拉直、水平/垂直翻转
 *   6. 调整图层栈：新建图层、切换图层、删除图层，每层独立参数与蒙版
 *   7. LUT 风格库：导入 .cube/.3dl/Hald PNG LUT、持久化 LUT 库与无损预设保存、无损 .lhx 侧车自动读写
 *   8. 实时 RGB 直方图、长按前后对比、完整撤销/重做栈
 *   9. 反挤压（anamorphic de-squeeze）：常见倍率 + 自定义倍率、水平/垂直方向，几何阶段生效
 */
public final class EditorPage {

    private static EditorPage I;
    private static final int REQ_LUT = 9911;
    private static final String PREF_PRESETS = "lumix_editor_presets";

    /** 工作区标签：横竖屏共用同一份，旋转重排时按同一顺序重建。 */
    private static final String[] TAB_NAMES = new String[]{"光影", "曲线", "HSL", "蒙版", "裁剪", "图层", "LUT", "反挤压"};
    /** 画布右侧工具槽宽度（dp）：给悬浮缩放控件留位，画面不再被压住。 */
    private static final int ZOOM_RAIL = 76;
    /** 标签行要全部展开所需的最小栏宽（dp）：不够就走横向滚动。 */
    private static final int TAB_ROW_MIN = 380;
    /** 「裁剪」是模态工具（进去就改几何、与其他调整不同类），标签行里用分隔线隔开。 */
    private static final int CROP_TAB_INDEX = 4;

    /** 曲线四个通道的名字（面板芯片与状态行共用）。 */
    private static final String[] CH_CURVE_NAMES = new String[]{"RGB 主", "红 R", "绿 G", "蓝 B"};
    private static final String[] HSL_NAMES = new String[]{
            "红", "橙", "黄", "绿", "青", "蓝", "紫", "洋红"
    };
    private static final float[] HSL_CENTERS = new float[]{
            0f, 30f, 60f, 120f, 180f, 225f, 275f, 315f
    };

    static final class LayerState {
        String name = "底层";
        boolean enabled = true;
        int exposure, contrast, highlights, shadows, temperature, tint, vibrance, saturation;
        int[][] curves; // 4x256, null = identity
        /** 4 通道曲线控制点（扁平 [x,y,...]；x=输入亮度，y=输出亮度），null = 恒等。
         *  curves 只是由它派生出来的 LUT，真正决定曲线形状的是它 —— 少了它，
         *  重新打开曲线编辑器就会退回默认形状，之前调好的曲线等于丢了。 */
        float[][] curvePts;
        int[][] hsl = new int[8][3]; // [band][hue,sat,lum] -100..100
        int maskMode = 0; // 0=全图, 1=径向, 2=线性, 3=画笔
        int smooth, skin, glow;       // 人像：磨皮 / 亮肤 / 红润
        int hdr, clarity;             // HDR 风格：局部对比 / 清晰度
        int maskEv = 0, maskRadius = 40, maskFeather = 30, maskAngle = 0;
        float maskCx = 0.5f, maskCy = 0.5f;
        byte[] brushMask;  // 共享只读；每次笔画开始后按需复制。
        boolean inverted;
        int opacity = 100, blend, lutStrength = 100;
        int whites, blacks, texture, sharpen, denoise, colorNoise, dehaze;
        int[][] wheels=new int[3][2];
        String lutPath = "";
        String lutName = "";
        transient LutData lutObj;

        LayerState copy() {
            LayerState c = new LayerState();
            c.name = name;
            c.enabled = enabled;
            c.exposure = exposure; c.contrast = contrast;
            c.highlights = highlights; c.shadows = shadows;
            c.temperature = temperature; c.tint = tint;
            c.vibrance = vibrance; c.saturation = saturation;
            if (curves != null) {
                c.curves = new int[4][];
                for (int i = 0; i < 4; i++) if (curves[i] != null) c.curves[i] = curves[i].clone();
            }
            if (curvePts != null) {
                c.curvePts = new float[4][];
                for (int i = 0; i < 4; i++) if (curvePts[i] != null) c.curvePts[i] = curvePts[i].clone();
            }
            for (int i = 0; i < 8; i++) c.hsl[i] = hsl[i].clone();
            c.smooth = smooth; c.skin = skin; c.glow = glow;
            c.hdr = hdr; c.clarity = clarity;
            c.maskMode = maskMode;
            c.maskEv = maskEv; c.maskRadius = maskRadius;
            c.maskFeather = maskFeather; c.maskAngle = maskAngle;
            c.maskCx = maskCx; c.maskCy = maskCy;
            c.brushMask = brushMask;
            c.inverted = inverted; c.opacity = opacity; c.blend = blend; c.lutStrength = lutStrength;
            c.whites = whites; c.blacks = blacks; c.texture = texture;
            c.sharpen = sharpen; c.denoise = denoise; c.colorNoise = colorNoise; c.dehaze = dehaze;
            for(int i=0;i<3;i++)c.wheels[i]=wheels[i].clone();
            c.lutPath = lutPath;
            c.lutName = lutName;
            c.lutObj = lutObj;
            return c;
        }
    }

    static final class DocState {
        List<LayerState> layers = new ArrayList<LayerState>();
        int activeLayer = 0;
        String portrait="";
        String bracketRecipe="";
        float left=0,top=0,right=1,bottom=1;
        int rotate90 = 0; // 0,1,2,3
        int straighten = 0; // -20..20 deg
        boolean flipH, flipV;
        int cropAspect = 0; // 0=原图,1=1:1,2=3:2,3=4:3,4=16:9
        /** 反挤压倍率：1.00 = 关闭（关闭时整条管线是 no-op，像素一个不改）。 */
        float anamorphic = 1.0f;
        /** 反挤压方向：false = 水平（把宽按倍率拉宽），true = 垂直（把高按倍率拉高）。 */
        boolean anamorphicVertical = false;

        DocState copy() {
            DocState d = new DocState();
            for (LayerState l : layers) d.layers.add(l.copy());
            d.activeLayer = activeLayer; d.portrait=portrait; d.bracketRecipe=bracketRecipe;
            d.left=left;d.top=top;d.right=right;d.bottom=bottom;
            d.rotate90 = rotate90;
            d.straighten = straighten;
            d.flipH = flipH;
            d.flipV = flipV;
            d.cropAspect = cropAspect;
            d.anamorphic = anamorphic;
            d.anamorphicVertical = anamorphicVertical;
            return d;
        }
    }

    private final Activity a;
    private String path;
    private com.fish.lumixhdr.HdrRecipe bracket;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final FrameLayout root;
    private Bitmap src;
    private Bitmap lastRendered;
    private ZoomImageView preview;
    private HistogramView histogram;
    /** 横屏：直方图卡贴右栏顶部（可收起），不再压画面；竖屏仍浮在画布左上角。 */
    private LinearLayout histDock;
    private TextView histToggle;
    private boolean histCollapsed;
    /** 缩放百分比读数。 */
    private TextView zoomPct;
    /** 直方图拖动位置（占可移动空间的比例）；<0 = 还没拖过，用默认左上角。 */
    private float histFracX = -1f, histFracY = -1f;
    private int histW, histH;
    private TextView status;
    private LinearLayout dynamicPanel;
    private Ui.Chip[] tabViews;
    private int currentTab = 0; // 0光影 1曲线 2HSL 3蒙版 4裁剪 5图层 6LUT 7反挤压
    /** 导入 LUT 前选的类型 / 色彩空间，选文件期间暂存。 */
    private int pendingLutType = LutMeta.TYPE_LOOK;
    private String pendingLutSpace = LutMeta.SPACE_709;
    private int activeHslBand = 0;
    /** 蒙版红遮罩默认打开：选了径向 / 线性 / 画笔就要能直接看到作用范围。 */
    private boolean showMaskOverlay = true;
    /** 径向蒙版：当前手势是否在拖手柄改范围（否则是移动中心）。 */
    private boolean maskResizing = false;
    /** 按下时只记落点、不立刻改蒙版：第二根手指随时可能落下（双指缩放），来了就整段作废。 */
    private boolean maskPending = false;
    /** 本次手势是否真的改过蒙版（没改就不必补全分辨率渲染）。 */
    private boolean maskDirty = false;
    private float maskDownX = 0.5f, maskDownY = 0.5f;
    /** 径向手柄改大小：记下按下时「手指到中心的距离」与当时的半径，拖动按比例放大，避免一按就跳。 */
    private float maskResizeStartDist = 0f;
    private int maskResizeStartRadius = 40;
    /**
     * 改大小期间固定用的画面尺寸。
     *
     * <p>★ maskW()/maskH() 取的是 lastRendered 的尺寸：按下时可能还是全分辨率帧，拖动中就换成了
     * 420px 的实时帧。距离按像素算，尺寸一变比例就跟着变 —— 实测把手柄往外拖，半径反而从 55 掉到 22
     * （55 × 1.575 × 420/1600 ≈ 22）。整段手势必须用同一套尺寸。</p>
     */
    private int maskResizeStartW = 0, maskResizeStartH = 0;
    /** 画笔笔径圈画在上次落笔处。 */
    private float brushHintX = 0.5f, brushHintY = 0.5f;
    /** 径向手柄固定在环的右上 45°（画面坐标，y 向下）。 */
    private static final float MASK_HANDLE_DEG = -45f;
    // 叠加层的画笔与缓冲区：拖动时每帧都画，不能每帧 new（用户反馈过蒙版页很卡）
    private final Paint maskLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint maskShadow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint maskFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] maskVals = new float[9];
    private final float[] maskPt = new float[2];
    private final float[] maskQ = new float[4];
    private final float[] maskN = new float[4];
    private boolean maskPaintsReady = false;
    private boolean showOriginal = false;
    private int gen;
    /** 预览渲染的单任务闸门：忙时只记 pending，跑完补跑最后一帧。 */
    private boolean renderBusy = false;
    private boolean renderPending = false;
    /** pending 的那一帧要不要全分辨率：拖曲线时的快速预览可以被后来的全分辨率顶掉。 */
    private boolean renderPendingFull = false;
    /** 实时预览底图（降采样 + 已套几何）的缓存：拖动曲线时每帧都要重画，别每帧重新缩放。 */
    private Bitmap liveGeo;
    private Bitmap liveGeoSrc;
    private int liveGeoKey = Integer.MIN_VALUE;
    /** 实时预览底图的最长边（px）：够看清变化，又不至于每帧重算到卡。 */
    private static final int LIVE_MAX = 800;
    /** 蒙版页拖动时的实时预览最长边：蒙版操作优先跟手，分辨率再降一档。 */
    private static final int MASK_LIVE_MAX = 420;
    /** 曲线面板：当前通道 / 视图引用 / 状态行。 */
    private int activeCurveChannel = 0;
    private CurveView curveView;
    private TextView curveState;
    /** 一次拖动只记一步撤销：第一个变化时归档，松手时清零。 */
    private boolean curveUndoPushed = false;
    /** 反挤压面板：滑杆 / 读数 / 上限提示（面板重建时刷新引用）。 */
    private SeekBar anaSeek;
    /** 反挤压倍率芯片（拖动滑杆时用它同步选中态）。 */
    private Ui.Chip[] anaChips;
    private TextView anaRead;
    private TextView anaNote;
    /** 反挤压滑杆：一次拖动只记一步撤销（第一个变化时归档，松手时清零）。 */
    private boolean anaUndoPushed = false;

    // ---------------- 界面层引用（本次重构新增） ----------------
    private FrameLayout stage;
    private LinearLayout bottomBar;
    /** 工作区纵向列（顶栏 + 精修行 + 画布 / 右栏）。 */
    private LinearLayout workCol;
    /** 横屏双栏用的横向行。 */
    private LinearLayout workRow;
    /** 右栏（标签 + 参数 + 动作条）：横竖屏都住这里，重排时整体搬。 */
    private LinearLayout sideCol;
    /** 标签芯片：标签行容器换排布时复用它们（芯片本身不重建）。 */
    private View[] tabChipViews;
    /** 标签行容器。 */
    private View tabRow;
    /** 参数滚动区。 */
    private ScrollView paramScroll;
    private LinearLayout stateOverlay;
    private TextView stateTitle;
    private TextView stateMsg;
    private TextView stateRetry;
    private ProgressBar stateProgress;

    /** 旋转就地重排回调：屏幕方向变了由 MainActivity 统一派发。 */
    private final M3.Rotatable rotatable = new M3.Rotatable() {
        @Override public void onRotated() { relayoutForRotation(); }
    };

    private boolean eraseBrush, clipping, exportBusy, selecting;
    private int sampleMode;  // 1 白平衡 / 2 色相 / 3 颜色选区
    private int sampledColor;
    private boolean detailOpen;
    private int maskOp;
    private boolean badSidecar;
    private DocState doc = new DocState();
    private final List<DocState> undoStack = new ArrayList<DocState>();
    private final List<DocState> redoStack = new ArrayList<DocState>();

    private EditorPage(Activity act, String p) {
        a = act;
        path = p;
        root = new FrameLayout(act);
        root.setBackgroundColor(M3.BG);
        // 系统栏（手势区）变化时重新量一次底部安全区
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets insets) {
                applySafeInsets();
                return insets;
            }
        });
        LayerState base = new LayerState();
        base.name = "主调整层";
        doc.layers.add(base);
    }

    public static void open(Activity act,String path) {openInternal(act,path,null);}

    private static void openInternal(Activity act, String path,com.fish.lumixhdr.HdrRecipe recipe) {
        if (act == null || path == null) return;
        try {
            if (I != null && I.a == act) closePage();
            EditorPage p = new EditorPage(act, path);
            p.bracket=recipe;
            if(recipe!=null)try { p.doc.bracketRecipe=recipe.json(); } catch(Exception failure) { throw new IllegalArgumentException("无法记录 HDR 配方",failure); }
            p.loadSidecarIfPresent();
            p.build();
            I = p;
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            M3.enter(p.root);
            p.load();
        } catch (Throwable t) {
            android.util.Log.e("EditorPage", "open failed", t);
            UiDialog.snack(act, "打开编辑器失败：" + t);
        }
    }

    public static void openBracket(Activity act,com.fish.lumixhdr.HdrRecipe recipe) {
        openInternal(act,recipe.reference.getAbsolutePath(),recipe);
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }
    public static void closePage() { if (I != null) { I.saveSidecarQuiet(); I.close(); } }

    public static void onActivityResult(int req, int res, Intent data) {
        if (I == null || req != REQ_LUT || res != Activity.RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        I.importLutUri(uri);
    }

    private LayerState cur() {
        if (doc.layers.isEmpty()) doc.layers.add(new LayerState());
        doc.activeLayer = Math.max(0, Math.min(doc.layers.size() - 1, doc.activeLayer));
        return doc.layers.get(doc.activeLayer);
    }

    private void pushUndo() {
        undoStack.add(doc.copy());
        if (undoStack.size() > 25) undoStack.remove(0);
        redoStack.clear();
    }

    private void undo() {
        Diag.log("editor", "撤销：栈=" + undoStack.size());
        if (undoStack.isEmpty()) { toast("没有可撤销步骤"); return; }
        redoStack.add(doc.copy());
        doc = undoStack.remove(undoStack.size() - 1);
        rebuildTabPanel();
        render();
    }

    private void redo() {
        if (redoStack.isEmpty()) { toast("没有可重做步骤"); return; }
        undoStack.add(doc.copy());
        doc = redoStack.remove(redoStack.size() - 1);
        rebuildTabPanel();
        render();
    }

    private void build() {
        root.setClickable(true);
        root.setFocusable(true);
        root.addView(buildWorkbench(), new FrameLayout.LayoutParams(-1, -1));
        refreshTabs();
        rebuildTabPanel();
        // 旋转不重建 Activity：登记就地重排回调
        M3.setRotatable(root, rotatable);
        root.post(new Runnable() {
            @Override public void run() { applySafeInsets(); }
        });
    }

    /**
     * 搭建工作台骨架（旋转时按新方向就地重排，不重建）：
     *   横屏宽屏 → 双栏：左画布（自适应高度）/ 右 标签 + 参数（可滚动）+ 动作条；
     *   竖屏或窄屏 → 单栏：画布在上 / 标签 + 参数在下 / 动作条在最底。
     *
     * <p>★ 视图只建一次：旋转时由 {@link #applyWorkbenchLayout()} 搬位置 + 改 LayoutParams，
     * 预览（正在编辑的画布）和直方图都不重建，缩放状态与直方图数据都保住。</p>
     */
    private LinearLayout buildWorkbench() {
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(M3.BG);
        col.setClickable(true);
        workCol = col;

        // ---------------- 顶栏：返回 + 标题 + 按住对比原图 ----------------
        Ui.AppBar bar = Ui.appBar(a, bracket==null?"专业编辑":"HDR · 专业编辑", new Runnable() {
            @Override public void run() { saveSidecarQuiet(); close(); }
        });
        TextView cmp = Ui.textAction(a, "对比", null);
        cmp.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent ev) {
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    showOriginal = true;
                    if (src != null) preview.setImageBitmapKeepZoom(src);
                    return true;
                } else if (ev.getActionMasked() == MotionEvent.ACTION_UP
                        || ev.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                    showOriginal = false;
                    if (lastRendered != null) preview.setImageBitmapKeepZoom(lastRendered);
                    return true;
                }
                return false;
            }
        });
        bar.actions.addView(cmp, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        col.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        col.addView(chipRow(actionChip("人像精修",false,this::openBeautyModule),
                actionChip("HDR 合成",false,this::openHdrModule),actionChip("复制调色",false,this::copyLook),
                actionChip("粘贴调色",false,this::pasteLook),actionChip("版本",false,this::versions),
                actionChip("移除人像",false,() -> {if(!doc.portrait.isEmpty()) { pushUndo();doc.portrait="";render(); }})));

        // ---------------- 预览画布：纯黑，占据尽可能大的区域 ----------------
        stage = new FrameLayout(a);
        stage.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        stage.setClickable(true);
        preview = new ZoomImageView(a);
        preview.setTapListener(new ZoomImageView.TapListener() {
            @Override public void onDown(float nx, float ny) { maskDown(nx, ny); }
            @Override public void onTap(float nx, float ny) {
                if (sampleMode != 0) pickPixel(nx, ny); else maskTap(nx, ny);
            }
            @Override public void onDrag(float nx, float ny) { maskDrag(nx, ny); }
            @Override public void onRelease() { maskRelease(); }
        });
        // 蒙版中心点 / 环 / 手柄画在图片之上（视图坐标，跟手，不等下一帧渲染）
        preview.setOverlay(new ZoomImageView.Overlay() {
            @Override public void draw(Canvas c, Matrix m, int iw, int ih) {
                drawMaskHandles(c, m, iw, ih);
            }
        });
        // 画面右侧留出工具槽：悬浮缩放控件（＋ / － / 适应）不再压住照片内容
        FrameLayout previewHolder = new FrameLayout(a);
        previewHolder.setPadding(0, 0, Ui.dp(a, ZOOM_RAIL), 0);
        previewHolder.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        stage.addView(previewHolder, new FrameLayout.LayoutParams(-1, -1));

        // 缩放控制
        LinearLayout zoomBox = Ui.vbox(a);
        zoomBox.setPadding(Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S1));
        zoomBox.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_M));
        zoomBox.addView(zoomBtn("＋", new Runnable() { public void run() { preview.zoomBy(1.35f); Diag.log("editor", "缩放按钮 ＋ → zoom=" + preview.zoom()); } }));
        zoomBox.addView(zoomBtn("－", new Runnable() { public void run() { preview.zoomBy(1f / 1.35f); Diag.log("editor", "缩放按钮 － → zoom=" + preview.zoom()); } }));
        zoomBox.addView(zoomBtn("适应", new Runnable() { public void run() { preview.resetZoom(); Diag.log("editor", "缩放按钮 适应 → zoom=" + preview.zoom()); } }));
        // 缩放百分比读数：按钮只是「点了没反应」的三个字，有了读数才知道现在放大到多少
        zoomPct = Ui.num(a, "100%", 11, M3.ON_SURFACE_VARIANT);
        zoomPct.setGravity(Gravity.CENTER);
        zoomBox.addView(zoomPct, new LinearLayout.LayoutParams(-1, Ui.dp(a, 20)));
        preview.setZoomListener(new ZoomImageView.ZoomListener() {
            @Override public void onZoom(float z) {
                if (zoomPct != null) zoomPct.setText(Math.round(z * 100f) + "%");
            }
        });
        FrameLayout.LayoutParams zlp = new FrameLayout.LayoutParams(Ui.dp(a, 56), -2,
                Gravity.CENTER_VERTICAL | Gravity.END);
        zlp.rightMargin = Ui.dp(a, Ui.S3);
        stage.addView(zoomBox, zlp);

        // 直方图（自绘控件）：默认放左上角，避开右侧缩放栏；手指按住可直接拖到任意位置
        histogram = new HistogramView(a);
        histogram.setClickable(true);
        histW = Ui.dp(a, 124);
        histH = Ui.dp(a, 58);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(histW, histH,
                Gravity.TOP | Gravity.START);
        hlp.leftMargin = Ui.dp(a, Ui.S3);
        hlp.topMargin = Ui.dp(a, Ui.S3);
        stage.addView(histogram, hlp);
        histogram.setOnTouchListener(new View.OnTouchListener() {
            float downRawX, downRawY;
            int startX, startY, startW, startH;
            boolean resizing;
            boolean moved;
            @Override public boolean onTouch(View v, MotionEvent ev) {
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (!(lp instanceof FrameLayout.LayoutParams)) return false;
                FrameLayout.LayoutParams fp = (FrameLayout.LayoutParams) lp;
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = ev.getRawX(); downRawY = ev.getRawY();
                        startX = v.getLeft(); startY = v.getTop();
                        startW = Math.max(1, v.getWidth()); startH = Math.max(1, v.getHeight());
                        resizing = ev.getX() >= startW - Ui.dp(a, 26) && ev.getY() >= startH - Ui.dp(a, 26);
                        moved = false;
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int sw = stage.getWidth(), sh = stage.getHeight();
                        if (Math.abs(ev.getRawX() - downRawX) > Ui.dp(a, 6)
                                || Math.abs(ev.getRawY() - downRawY) > Ui.dp(a, 6)) {
                            moved = true;
                        }
                        if (resizing) {
                            int dx = Math.round(ev.getRawX() - downRawX);
                            int dy = Math.round(ev.getRawY() - downRawY);
                            int minW = Ui.dp(a, 80), minH = Ui.dp(a, 46);
                            int maxW = Math.min(Ui.dp(a, 360), Math.max(minW, sw - startX));
                            int maxH = Math.min(Ui.dp(a, 220), Math.max(minH, sh - startY));
                            int nw = Math.max(minW, Math.min(maxW, startW + dx));
                            int nh = Math.max(minH, Math.min(maxH, startH + dy));
                            histW = nw; histH = nh;
                            fp.gravity = Gravity.TOP | Gravity.START;
                            fp.width = nw; fp.height = nh;
                            fp.leftMargin = startX; fp.topMargin = startY;
                            v.setLayoutParams(fp);
                            int maxX = Math.max(0, sw - nw), maxY = Math.max(0, sh - nh);
                            histFracX = maxX > 0 ? startX / (float) maxX : 0f;
                            histFracY = maxY > 0 ? startY / (float) maxY : 0f;
                        } else {
                            int hw = v.getWidth(), hh = v.getHeight();
                            int maxX = Math.max(0, sw - hw), maxY = Math.max(0, sh - hh);
                            int nx = startX + Math.round(ev.getRawX() - downRawX);
                            int ny = startY + Math.round(ev.getRawY() - downRawY);
                            nx = Math.max(0, Math.min(maxX, nx));
                            ny = Math.max(0, Math.min(maxY, ny));
                            fp.gravity = Gravity.TOP | Gravity.START;
                            fp.leftMargin = nx; fp.topMargin = ny;
                            v.setLayoutParams(fp);
                            histFracX = maxX > 0 ? nx / (float) maxX : 0f;
                            histFracY = maxY > 0 ? ny / (float) maxY : 0f;
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        resizing = false;
                        // 没拖动就是一下轻点：竖屏浮在画布上时用它收起 / 展开
                        // （横屏贴在右栏顶部时由卡片上的「收起 / 展开」按钮负责）
                        if (ev.getActionMasked() == MotionEvent.ACTION_UP && !moved) {
                            histCollapsed = !histCollapsed;
                            applyHistCollapsed();
                        }
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(false);
                        return true;
                }
                return false;
            }
        });

        // 横屏：直方图卡（标签 + 收起 / 展开），由 applyWorkbenchLayout 贴到右栏顶部
        histDock = Ui.vbox(a);
        histDock.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_M));
        histDock.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2));
        LinearLayout histHead = Ui.hbox(a);
        histHead.addView(Ui.label(a, "直方图"), new LinearLayout.LayoutParams(0, -2, 1f));
        histToggle = Ui.textAction(a, "收起", new View.OnClickListener() {
            @Override public void onClick(View v) {
                histCollapsed = !histCollapsed;
                applyHistCollapsed();
            }
        });
        histHead.addView(histToggle, new LinearLayout.LayoutParams(-2, Ui.dp(a, 32)));
        histDock.addView(histHead, new LinearLayout.LayoutParams(-1, -2));

        // 状态条：图层 / 参数摘要
        status = Ui.text(a, "", 12, M3.ON_SURFACE_VARIANT, false);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        // 360dp 宽屏上 300dp 会伸到右侧缩放按钮（56dp）底下，压到 220dp；
        // 横屏有的是宽度，别把「图层 1/1 · 曝光+0 对比+0…」截成省略号。
        status.setMaxWidth(Ui.dp(a, Ui.sideMode(a) ? 480 : 220));
        status.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1));
        status.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_M));
        status.setVisibility(View.GONE);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.BOTTOM | Gravity.START);
        slp.leftMargin = Ui.dp(a, Ui.S3);
        slp.bottomMargin = Ui.dp(a, Ui.S3);
        stage.addView(status, slp);

        // 画布尺寸变了（旋转）：状态条按新宽度重算，照片重新按新画布尺寸适配。
        // ★ 只在尺寸真的变了时才重置缩放，普通布局变化不碰用户的缩放状态。
        stage.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                  int ol, int ot, int or, int ob) {
                boolean sizeChanged = (r - l) != (or - ol) || (b - t) != (ob - ot);
                updateStatusMaxWidth();
                placeHistogram();
                if (sizeChanged && preview != null) {
                    try { preview.resetZoom(); } catch (Throwable ignored) { }
                }
            }
        });

        // 载入 / 失败遮罩：给加载态与失败态明确的出口
        buildStateOverlay();
        stage.addView(stateOverlay, new FrameLayout.LayoutParams(-1, -1));

        // ---------------- 工作区切换条 ----------------
        String[] tabNames = TAB_NAMES;
        tabViews = new Ui.Chip[tabNames.length];
        tabChipViews = new View[tabNames.length];
        for (int i = 0; i < tabNames.length; i++) {
            final int idx = i;
            Ui.Chip tab = Ui.chip(a, tabNames[i], i == currentTab);
            // 8 个标签（含「反挤压」）：字号与内边距一起收紧，右栏 400dp 也能整行放下
            tab.setTextSize(12f);
            tab.setPadding(Ui.dp(a, 3), 0, Ui.dp(a, 3), 0);
            tabViews[i] = tab;
            tabChipViews[i] = tab;
            tab.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    boolean wasMaskTab = currentTab == 3;
                    sampleMode = 0;
                    currentTab = idx;
                    refreshTabs();
                    rebuildTabPanel();
                    // ★ 只有进出「蒙版」页且该图层用了局部蒙版时才重画预览：进入要显示红遮罩，
                    //   离开要撤掉；其他标签互切不重算，避免切页变慢。先补实时帧（快），
                    //   再排队全分辨率帧（精确）。
                    if (src != null && wasMaskTab != (idx == 3) && cur().maskMode > 0) {
                        renderLive();
                        render();
                    }
                }
            });
        }
        // 标签行容器由 applyWorkbenchLayout() 统一摆（芯片只建一次，换排布时复用）

        // ---------------- 参数区 ----------------
        ScrollView vs = new ScrollView(a);
        vs.setBackgroundColor(M3.BG);
        vs.setClipToPadding(false);
        vs.setVerticalScrollBarEnabled(false);
        dynamicPanel = Ui.vbox(a);
        vs.addView(dynamicPanel, new ScrollView.LayoutParams(-1, -2));
        paramScroll = vs;

        // ---------------- 底部操作条：撤销 / 重做 / 重置 / 导出 ----------------
        bottomBar = Ui.hbox(a);
        bottomBar.setBackgroundColor(M3.SURFACE);
        bottomBar.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S3));
        bottomBar.addView(barButton("撤销", Ui.BTN_GHOST, new Runnable() { public void run() { undo(); } }));
        bottomBar.addView(barButton("重做", Ui.BTN_GHOST, new Runnable() { public void run() { redo(); } }));
        View bottomSp = new View(a);
        bottomBar.addView(bottomSp, new LinearLayout.LayoutParams(0, 1, 1f));
        bottomBar.addView(barButton("重置", Ui.BTN_TEXT, new Runnable() { public void run() { confirmReset(); } }));
        TextView exportBtn = barButton("导出 JPEG", Ui.BTN_PRIMARY, new Runnable() { public void run() { save(); } });
        exportBtn.setMinWidth(Ui.dp(a, 112));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH));
        elp.leftMargin = Ui.dp(a, Ui.S2);
        bottomBar.addView(exportBtn, elp);

        // 横屏双栏用的横向行；右栏（标签 + 参数 + 动作条）横竖屏都住在这里，重排时整体搬
        workRow = new LinearLayout(a);
        workRow.setOrientation(LinearLayout.HORIZONTAL);
        workRow.setGravity(Gravity.TOP);
        sideCol = Ui.vbox(a);

        applyWorkbenchLayout();

        return col;
    }

    /**
     * 按当前方向摆工作区：横屏双栏（左画布 / 右标签+参数+动作条），竖屏单栏（画布在上）。
     *
     * <p>★ 只搬子视图 + 改 LayoutParams，不重建任何视图：预览（正在编辑的画布）、
     * 直方图、标签芯片、参数面板全部原地复用，缩放状态与直方图数据都不会丢。</p>
     */
    private void applyWorkbenchLayout() {
        if (workCol == null) return;
        final boolean side = Ui.sideMode(a);

        // 标签行：横屏且右栏够宽 → 标签等宽全展开；否则横向滚动，不被右边缘切掉
        if (tabChipViews != null) {
            for (View c : tabChipViews) detach(c);
        }
        detach(tabRow);
        View row;
        int rightW = rightColumnWidth();
        View[] rowViews = tabRowViews();
        if (side && rightW >= Ui.dp(a, TAB_ROW_MIN) && tabRowFitsWide(rightW)) {
            row = wideTabRow(rowViews);
        } else {
            row = Ui.chipScroll(a, rowViews);
            row.setBackgroundColor(M3.BG);
            row.setPadding(Ui.dp(a, Ui.S3), 0, Ui.dp(a, Ui.S3), 0);
        }
        tabRow = row;

        // 直方图：横屏贴右栏顶部（可收起，不再压画面），竖屏浮回画布左上角
        if (histogram != null) {
            detach(histogram);
            if (side) {
                if (histDock != null) {
                    histDock.addView(histogram, new LinearLayout.LayoutParams(-1,
                            histH > 0 ? histH : Ui.dp(a, 58)));
                }
            } else {
                FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                        histW > 0 ? histW : Ui.dp(a, 124),
                        histH > 0 ? histH : Ui.dp(a, 58),
                        Gravity.TOP | Gravity.START);
                stage.addView(histogram, hlp);
                placeHistogram();
            }
            applyHistCollapsed();
        }

        // 右栏内容：直方图卡（仅横屏）+ 标签 + 参数 + 动作条（两种排布一样，只是参数区高度不同）
        detach(tabRow);
        detach(paramScroll);
        detach(bottomBar);
        sideCol.removeAllViews();
        if (side && histDock != null) {
            sideCol.addView(histDock, new LinearLayout.LayoutParams(-1, -2));
        }
        sideCol.addView(tabRow, new LinearLayout.LayoutParams(-1, -2));
        sideCol.addView(paramScroll, side
                ? new LinearLayout.LayoutParams(-1, 0, 1f)
                : new LinearLayout.LayoutParams(-1, paramsHeightPx()));
        sideCol.addView(bottomBar, new LinearLayout.LayoutParams(-1, -2));

        // 画布与右栏：横屏并排、竖屏上下
        detach(stage);
        detach(sideCol);
        detach(workRow);
        workRow.removeAllViews();
        if (side) {
            float rf = rightFraction();
            workRow.addView(stage, new LinearLayout.LayoutParams(0, -1, 1f - rf));
            workRow.addView(sideCol, new LinearLayout.LayoutParams(0, -1, rf));
            workCol.addView(workRow, new LinearLayout.LayoutParams(-1, 0, 1f));
        } else {
            workCol.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1f));
            workCol.addView(sideCol, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    /**
     * 竖屏时参数区的高度（px）：占屏高约 36%，夹在 180–340dp；
     * 同时给画布（stage）留出至少 190dp —— 矮屏上参数区太高会把缩放栏挤出可见区。
     */
    private int paramsHeightPx() {
        int hPx = Ui.screenHeightPx(a);
        int px = (int) (hPx * 0.36f);
        int out = Math.max(Ui.dp(a, 180), Math.min(Ui.dp(a, 340), px));
        int reserve = Ui.dp(a, 56 + 48 + 56 + 190);   // 顶栏 + 精修入口 + 底栏 + 画布下限
        int cap = Math.max(Ui.dp(a, 140), hPx - reserve);
        return Math.min(out, cap);
    }

    /** 把视图从旧父容器摘下来（重排只是搬视图，不重建）。 */
    private static void detach(View v) {
        try {
            if (v == null) return;
            ViewGroup p = (ViewGroup) v.getParent();
            if (p != null) p.removeView(v);
        } catch (Throwable ignored) { }
    }

    // ---------------- 方向 / 分栏尺寸 ----------------

    /**
     * 横屏右栏宽度（px）：统一走 {@link Ui#rightColumnWidth}（窗口宽的 30%，夹 320–420dp）。
     *
     * <p>★ 人像 / 专业调色 / HDR / 取景 / 灯光 / 连接页共用同一个右栏宽度：相邻两个修图页
     * 的画布大小必须一致，否则来回切换时画面会跳一下。</p>
     */
    private int rightColumnWidth() {
        return Ui.rightColumnWidth(a);
    }

    /** 右栏占整行宽的比例（作为 LinearLayout 权重）。 */
    private float rightFraction() {
        return Ui.rightFraction(a);
    }

    /**
     * 标签行视图：在「裁剪」这类模态工具前插一道分隔线，和调整类标签分成两组。
     *
     * <p>标签下标一个都不动（refreshTabs / rebuildTabPanel 仍按下标走），只是视觉上分组。</p>
     */
    private View[] tabRowViews() {
        if (tabChipViews == null) return new View[0];
        View[] out = new View[tabChipViews.length + 1];
        int k = 0;
        for (int i = 0; i < tabChipViews.length; i++) {
            if (i == CROP_TAB_INDEX) out[k++] = Ui.vline(a, 24);
            out[k++] = tabChipViews[i];
        }
        return out;
    }

    /** 当前窗口高度（dp）：弹窗尺寸按它算，别写死。 */
    private int screenHeightDp() {
        try {
            int h = a.getResources().getConfiguration().screenHeightDp;
            if (h > 0) return h;
        } catch (Throwable ignored) { }
        float d = a.getResources().getDisplayMetrics().density;
        if (d <= 0f) d = 2f;
        return (int) (Ui.screenHeightPx(a) / d);
    }

    /**
     * 宽屏标签行：等宽铺满，所有标签全部可见（不会出现「裁切被切一半」）。
     */
    private View wideTabRow(View[] chips) {
        LinearLayout row = Ui.hbox(a);
        row.setBackgroundColor(M3.BG);
        row.setPadding(Ui.dp(a, Ui.S2), 0, Ui.dp(a, Ui.S2), 0);
        for (int i = 0; i < chips.length; i++) {
            View c = chips[i];
            if (c == null) continue;
            if (!(c instanceof Ui.Chip)) {
                // 分隔线：固定宽度，不参与等宽分配
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        Math.max(1, Ui.dp(a, 1)), Ui.dp(a, 24));
                dlp.leftMargin = Ui.dp(a, 3);
                dlp.rightMargin = Ui.dp(a, 3);
                row.addView(c, dlp);
                continue;
            }
            c.setPadding(Ui.dp(a, 3), 0, Ui.dp(a, 3), 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f);
            if (i > 0) lp.leftMargin = Ui.dp(a, 3);
            row.addView(c, lp);
        }
        return row;
    }

    /**
     * 宽屏标签行摊得开吗：等宽铺满时，每个标签都要放得下自己的字。
     *
     * <p>★ 加到第 8 个标签（三字标签「反挤压」）之后，右栏 320–480dp 摊 8 个等宽标签
     * 必然会把字切掉半个 —— 摊不开就别摊，回到横向滚动行：宁可滑一下，也不切字。</p>
     */
    private boolean tabRowFitsWide(int availablePx) {
        try {
            int maxText = 0;
            for (int i = 0; i < TAB_NAMES.length; i++) {
                TextView t = Ui.text(a, TAB_NAMES[i], 12, M3.ON_SURFACE, true);
                t.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
                int w = t.getMeasuredWidth();
                if (w > maxText) maxText = w;
            }
            int rowPad = Ui.dp(a, Ui.S2) * 2;
            int gap = Ui.dp(a, 3);
            int sep = Math.max(1, Ui.dp(a, 1)) + gap * 2;
            int gaps = gap * (TAB_NAMES.length - 1);
            int per = (availablePx - rowPad - sep - gaps) / TAB_NAMES.length;
            return per >= maxText + gap * 2 + Ui.dp(a, 1);
        } catch (Throwable ignored) {
            return true;
        }
    }

    // ---------------- 底部安全区 ----------------

    /**
     * 底部动作条让开系统手势区：手势导航时窗口不会为导航栏缩高，
     * 不自己留白，最后一排按钮就会被手势条压住。
     */
    private void applySafeInsets() {
        try {
            if (bottomBar == null) return;
            int inset = 0;
            View decor = a.getWindow() != null ? a.getWindow().getDecorView() : null;
            android.view.WindowInsets wi = decor != null ? decor.getRootWindowInsets() : null;
            if (wi != null) {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    inset = wi.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom;
                } else {
                    inset = wi.getSystemWindowInsetBottom();
                }
            }
            if (inset > 0 && windowShrunkForNavBar()) inset = 0;
            bottomBar.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3),
                    Ui.dp(a, Ui.S3) + inset);
        } catch (Throwable ignored) { }
    }

    /** 系统是否已经为导航栏把窗口缩矮了（缩过了就不用再留手势区空白）。 */
    private boolean windowShrunkForNavBar() {
        try {
            android.util.DisplayMetrics dm = a.getResources().getDisplayMetrics();
            View decor = a.getWindow() != null ? a.getWindow().getDecorView() : null;
            if (decor == null || decor.getHeight() <= 0) return false;
            int gap = dm.heightPixels - decor.getHeight();
            return gap > rawStatusBarHeight() + Ui.dp(a, 8);
        } catch (Throwable t) { return false; }
    }

    /** 原始状态栏高度（px）：用于判断窗口是不是被系统裁过。 */
    private int rawStatusBarHeight() {
        try {
            int id = a.getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) return a.getResources().getDimensionPixelSize(id);
        } catch (Throwable ignored) { }
        return Ui.dp(a, 24);
    }

    // ---------------- 旋转就地重排 ----------------

    /**
     * 屏幕方向变了：不重建 Activity，页面就地按新方向重排。
     * 顺序：落盘侧车 → 用同一个 path 重建骨架 → 侧车状态读回 → 补回运行期状态 → 重绘。
     * 照片、参数、图层与当前标签页都不会丢。
     */
    private void relayoutForRotation() {
        try {
            if (root.getParent() == null) return; // 页面已经关掉了

            // 1) 落盘：侧车照旧写（持久化约定不能省）。但不必再读回来 ——
            //    刚写出去的就是内存里这一份，读回 + 逐字段比对纯属白折腾。
            saveSidecarQuiet();

            // 2) 就地重排：只搬子视图 + 改 LayoutParams。预览（正在编辑的画布）、
            //    直方图、标签、参数面板都不重建，所以缩放状态、直方图数据、当前标签
            //    全部原地保住，也不用把整张图重渲染一遍（参数一个都没变）。
            applyWorkbenchLayout();

            // 3) 状态没动过：文档、当前标签、色带、蒙版显示都还是原来那份
            refreshTabs();
            if (src != null) hideStateOverlay();
            updateStatusText();

            root.post(new Runnable() {
                @Override public void run() { applySafeInsets(); }
            });
            Diag.log("editor", "旋转就地重排：" + (Ui.sideMode(a) ? "横屏双栏" : "竖屏单栏")
                    + " · 照片与调整已保留");
        } catch (Throwable t) {
            Diag.log("editor", "旋转重排失败：" + t);
        }
    }

    /** 直方图收起 / 展开（横屏贴在右栏顶部时用；竖屏浮在画布上时同样可收起）。 */
    private void applyHistCollapsed() {
        try {
            if (histToggle != null) histToggle.setText(histCollapsed ? "展开" : "收起");
            if (histogram != null) {
                histogram.setVisibility(histCollapsed ? View.GONE : View.VISIBLE);
            }
        } catch (Throwable ignored) { }
    }

    /**
     * 状态条的最大宽度：跟着画布宽度走。
     *
     * <p>固定 220dp 在 800dp 宽的平板上会把「图层 1/1 · 曝光+0 对比+0…」截断，
     * 宽屏则可以让它占满右侧工具槽以外的空间。</p>
     */
    private void updateStatusMaxWidth() {
        try {
            if (status == null || stage == null) return;
            int w = stage.getWidth();
            if (w <= 0) return;
            int max = w - Ui.dp(a, ZOOM_RAIL) - Ui.dp(a, Ui.S3) * 2;
            if (max < Ui.dp(a, 120)) max = Ui.dp(a, 120);
            status.setMaxWidth(max);
        } catch (Throwable ignored) { }
    }

    /** 状态条文案：图层 / 参数摘要（渲染完成与旋转重排共用）。 */
    /** 直方图位置：没拖过时放左上角（避开右侧缩放栏），拖过按比例位置并夹在画布内。 */
    private void placeHistogram() {
        if (histogram == null || stage == null) return;
        ViewGroup.LayoutParams lp = histogram.getLayoutParams();
        if (!(lp instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) lp;
        int sw = stage.getWidth(), sh = stage.getHeight();
        if (sw <= 0 || sh <= 0) return;
        int hw = histW > 0 ? histW : (histogram.getWidth() > 0 ? histogram.getWidth() : Ui.dp(a, 124));
        int hh = histH > 0 ? histH : (histogram.getHeight() > 0 ? histogram.getHeight() : Ui.dp(a, 58));
        if (hw > sw) hw = sw;
        if (hh > sh) hh = sh;
        histW = hw; histH = hh;
        int maxX = Math.max(0, sw - hw), maxY = Math.max(0, sh - hh);
        p.gravity = Gravity.TOP | Gravity.START;
        p.width = hw; p.height = hh;
        if (histFracX < 0f || histFracY < 0f) {
            p.leftMargin = Math.min(maxX, Ui.dp(a, Ui.S3));
            p.topMargin = Math.min(maxY, Ui.dp(a, Ui.S3));
        } else {
            p.leftMargin = Math.round(histFracX * maxX);
            p.topMargin = Math.round(histFracY * maxY);
        }
        histogram.setLayoutParams(p);
    }

    private void updateStatusText() {
        try {
            if (status == null) return;
            LayerState L = cur();
            status.setTextColor(M3.ON_SURFACE_VARIANT);
            status.setText(String.format(Locale.US,
                    "图层 %d/%d · %s · 曝光%+d 对比%+d · %s",
                    doc.activeLayer + 1, doc.layers.size(), L.name,
                    L.exposure, L.contrast,
                    L.lutName.isEmpty() ? "无 LUT" : L.lutName));
        } catch (Throwable ignored) { }
    }

    /** 选中态：主容器色 + 粗字；未选中：描边 + 次文字。 */
    private void refreshTabs() {
        if (tabViews == null) return;
        for (int i = 0; i < tabViews.length; i++) {
            Ui.Chip t = tabViews[i];
            if (t == null) continue;
            t.setOn(i == currentTab);
        }
    }

    /** 小号动作胶囊（精修入口）。 */
    private TextView pill(String s, final Runnable r) {
        TextView t = Ui.button(a, s, Ui.BTN_SECONDARY, Ui.TOUCH, new View.OnClickListener() {
            @Override public void onClick(View v) { if (r != null) r.run(); }
        });
        t.setPadding(Ui.dp(a, Ui.S3), 0, Ui.dp(a, Ui.S3), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH));
        lp.leftMargin = Ui.dp(a, Ui.S2);
        t.setLayoutParams(lp);
        return t;
    }

    private boolean openingBeauty;
    private void openBeautyModule() {
        if (src==null || openingBeauty || exportBusy) return;
        final DocState snap = doc.copy(); final Bitmap source=src;
        openingBeauty=true; status.setText("准备精修画布…");
        new Thread(() -> {
            try {
                Bitmap previewImage=renderDocument(source,snap,false);
                ui.post(() -> {
                    openingBeauty=false;
                    if (I!=this || root.getParent()==null) { previewImage.recycle(); return; }
                    updateStatusText();
                    try {
                        BeautyPage.openProject(a,new File(path),previewImage,snap.portrait,recipe -> {
                            if(I!=this)return;
                            pushUndo();doc.portrait=recipe; saveSidecarQuiet();render();
                        });
                    } catch(Exception failure) {toast("无法打开人像："+failure.getMessage());}
                });
            } catch(Throwable t) { ui.post(() -> {openingBeauty=false;toast("无法准备画布");}); }
        },"editor-to-portrait").start();
    }

    private static final String CLIP="studio_look";
    private void copyLook() {
        DocState look=new DocState();
        for (LayerState l:doc.layers) if(l.maskMode==0 && l.enabled) {
            LayerState clean=l.copy();clean.brushMask=null;clean.inverted=false;look.layers.add(clean);
        }
        if(look.layers.isEmpty()){toast("没有启用的全局调色图层");return;}
        try {
            a.getSharedPreferences(CLIP,0).edit().putString("recipe",serializeDoc(look).toString()).apply();
            toast("已复制全局调色，不含裁切、蒙版和人像");
        } catch(Exception e){toast("复制失败");}
    }
    private static DocState clipboard(Activity activity) throws Exception {
        String s=activity.getSharedPreferences(CLIP,0).getString("recipe","");
        if(s.isEmpty()) throw new IllegalArgumentException("先在专业编辑中复制调色");
        DocState look=parseDoc(new JSONObject(s));
        for(LayerState l:look.layers) if(!l.lutPath.isEmpty()) {
            l.lutObj=LutData.loadFile(new File(l.lutPath));
            if(l.lutObj==null) throw new IllegalStateException("LUT 已移除："+l.lutName);
        }
        return look;
    }
    private void pasteLook() {
        try {DocState look=clipboard(a);pushUndo();doc.layers.addAll(look.layers);doc.activeLayer=doc.layers.size()-1;
            rebuildTabPanel();render();toast("已附加调色图层，可撤销");}
        catch(Exception ex){toast(ex.getMessage());}
    }
    static void syncLook(Activity a, java.util.Collection<String> paths) {
        final ArrayList<File> selected=new ArrayList<>();
        for(String path:paths)if(!ShareUtil.isVideoName(path) && new File(path).isFile()) selected.add(new File(path));
        if(selected.isEmpty()){UiDialog.snack(a,"请先选择照片");return;}
        UiDialog.confirm(a,"同步调色到 "+selected.size()+" 张照片？","仅写编辑参数，不修改原图。已有编辑记录的照片和视频会跳过。打开照片的专业编辑查看效果。","同步",() -> {
            new Thread(() -> {
                try {
                    DocState look=clipboard(a); int saved=0,failed=0;
                    for(File image:selected) {
                        File file=new File(image.getAbsolutePath()+".lhx.json");
                        synchronized(EditorPage.class) {
                            if(file.exists() || new File(file+".bak").exists() || new File(file+".new").exists())continue;
                            try {persistDoc(file,look);saved++;}catch(Exception e){failed++;}
                        }
                    }
                    final String report="已同步 "+saved+" · 跳过 "+(selected.size()-saved-failed)+" · 失败 "+failed;
                    a.runOnUiThread(() -> UiDialog.snack(a,report));
                }catch(Exception e){a.runOnUiThread(() -> UiDialog.snack(a,e.getMessage()));}
            },"studio-sync").start();
        },"取消",null);
    }
    private void versions() {
        stampBracketRecipe();
        final SharedPreferences prefs=a.getSharedPreferences("studio_versions",0);
        final String prefix=bracket==null ? path+":"+new File(path).lastModified()+":" : "hdr:"+bracket.key+":";
        List<String> keys=new ArrayList<>();
        for(String k:prefs.getAll().keySet()) if(k.startsWith(prefix)) keys.add(k);
        java.util.Collections.sort(keys,java.util.Collections.reverseOrder());
        String[] names=new String[keys.size()+1]; names[0]="保存当前快照";
        for(int i=1;i<names.length;i++)names[i]=keys.get(i-1).substring(prefix.length());
        UiDialog.scrollSheet(a,"版本 · 最近 5 份",names,null,index -> {
            try {
                if(index==0){String stamp=new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS",Locale.US).format(new Date());
                    SharedPreferences.Editor edit=prefs.edit().putString(prefix+stamp,serializeDoc(doc).toString());
                    for(int i=4;i<keys.size();i++)edit.remove(keys.get(i)); edit.apply(); toast("快照已保存");
                }else {
                    DocState restored=parseDoc(new JSONObject(prefs.getString(keys.get(index-1),"")));
                    for(LayerState l:restored.layers)if (!l.lutPath.isEmpty())l.lutObj=LutData.loadFile(new File(l.lutPath));
                    if(bracket!=null && restored.bracketRecipe.isEmpty())stampBracketRecipe();
                    pushUndo();doc=restored;stampBracketRecipe();rebuildTabPanel();render();
                }
            }catch(Exception e){toast("快照不可用："+e.getMessage());}
        });
    }

    /** 静默保存侧车后，打开完整的 HDR 多帧合成模块。 */
    private void openHdrModule() {
        saveSidecarQuiet();
        try { com.fish.HdrPage.openManual(a, path); }
        catch (Throwable t) { toast("打不开 HDR 合成：" + t); }
    }

    /** 底部操作条按钮：统一走 Ui 按钮样式。 */
    private TextView barButton(String text, int style, final Runnable r) {
        TextView t = Ui.button(a, text, style, Ui.TOUCH, new View.OnClickListener() {
            @Override public void onClick(View v) { if (r != null) r.run(); }
        });
        t.setPadding(Ui.dp(a, Ui.S3), 0, Ui.dp(a, Ui.S3), 0);
        return t;
    }

    private View hslSwatch(int idx, boolean selected, final Runnable r) {
        LinearLayout col = Ui.vbox(a);
        col.setGravity(Gravity.CENTER);
        col.setPadding(Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S2));
        View dot = new View(a);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(Color.HSVToColor(new float[]{HSL_CENTERS[idx], 0.78f, 0.95f}));
        if (selected) g.setStroke(Ui.dp(a, 3), M3.ON_SURFACE);
        dot.setBackground(g);
        col.addView(dot, new LinearLayout.LayoutParams(Ui.dp(a, 30), Ui.dp(a, 30)));
        TextView label = Ui.text(a, HSL_NAMES[idx], 12,
                selected ? M3.ON_SURFACE : M3.TEXT_3, selected);
        label.setGravity(Gravity.CENTER);
        col.addView(label);
        col.setClickable(true);
        col.setFocusable(true);
        col.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (r != null) r.run(); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = Ui.dp(a, Ui.S2);
        col.setLayoutParams(lp);
        return col;
    }

    /** 动作 / 状态芯片：on=true 走选中容器色。 */
    private Ui.Chip actionChip(String s, boolean on, final Runnable r) {
        Ui.Chip c = Ui.chip(a, s, on);
        c.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (r != null) r.run(); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH));
        lp.rightMargin = Ui.dp(a, Ui.S2);
        c.setLayoutParams(lp);
        return c;
    }

    /** 一排里芯片较多时用的紧凑版：12sp + 6dp 内边距，右栏整行放得下 */
    private Ui.Chip compactActionChip(String s, final Runnable r) {
        Ui.Chip c = Ui.chip(a, s, false);
        c.setTextSize(12f);
        c.setPadding(Ui.dp(a, 6), 0, Ui.dp(a, 6), 0);
        c.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (r != null) r.run(); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH));
        lp.rightMargin = Ui.dp(a, 4);
        c.setLayoutParams(lp);
        return c;
    }

    private void rebuildTabPanel() {
        if (dynamicPanel == null) return;
        dynamicPanel.removeAllViews();
        // 面板重建：曲线视图与状态行换新的，旧引用不能留着（否则状态行会读到上一份）
        curveView = null;
        curveState = null;
        curveUndoPushed = false;
        anaUndoPushed = false;
        final LayerState L = cur();
        // ★ 手势归属跟着「当前标签 + 蒙版类型」走：蒙版页且用了局部蒙版时，单指永远归蒙版
        //   （不抢去平移）、双击放大关掉。切标签 / 切蒙版类型 / 撤销重做都会走到这里，不会漏同步。
        boolean maskOwns = currentTab == 3 && L.maskMode > 0;
        if (preview != null) {
            preview.setPanEnabled(!maskOwns);
            preview.setDoubleTapEnabled(!maskOwns);
            preview.invalidate();
        }

        if (currentTab == 0) {
            dynamicPanel.addView(chipRow(actionChip("白平衡吸管", sampleMode == 1, () -> startSample(1)),
                    actionChip("剪切警告", clipping, () -> {clipping = !clipping; rebuildTabPanel(); render();}),
                    actionChip(detailOpen ? "返回光影" : "纹理与降噪", detailOpen, () -> {detailOpen = !detailOpen; rebuildTabPanel();})));
            if (detailOpen) {
                addSlider(dynamicPanel, "纹理", -100, 100, L.texture, v -> L.texture=v);
                addSlider(dynamicPanel, "清晰度", -100, 100, L.clarity, v -> L.clarity=v);
                addSlider(dynamicPanel, "去朦胧", -100, 100, L.dehaze, v -> L.dehaze=v);
                addSlider(dynamicPanel, "锐化", 0, 100, L.sharpen, v -> L.sharpen=v);
                addSlider(dynamicPanel, "明度降噪", 0, 100, L.denoise, v -> L.denoise=v);
                addSlider(dynamicPanel, "色彩降噪", 0, 100, L.colorNoise, v -> L.colorNoise=v);
                return;
            }
            addSlider(dynamicPanel, "曝光", -300, 300, L.exposure, new ValSet() { public void set(int v) { L.exposure = v; } });
            addSlider(dynamicPanel, "对比度", -100, 100, L.contrast, new ValSet() { public void set(int v) { L.contrast = v; } });
            addSlider(dynamicPanel, "高光", -100, 100, L.highlights, new ValSet() { public void set(int v) { L.highlights = v; } });
            addSlider(dynamicPanel, "阴影", -100, 100, L.shadows, new ValSet() { public void set(int v) { L.shadows = v; } });
            addSlider(dynamicPanel, "白色色阶", -100, 100, L.whites, v -> L.whites=v);
            addSlider(dynamicPanel, "黑色色阶", -100, 100, L.blacks, v -> L.blacks=v);
            addSlider(dynamicPanel, "色温", -100, 100, L.temperature, new ValSet() { public void set(int v) { L.temperature = v; } });
            addSlider(dynamicPanel, "色调", -100, 100, L.tint, new ValSet() { public void set(int v) { L.tint = v; } });
            addSlider(dynamicPanel, "自然饱和度", -100, 100, L.vibrance, new ValSet() { public void set(int v) { L.vibrance = v; } });
            addSlider(dynamicPanel, "饱和度", -100, 100, L.saturation, new ValSet() { public void set(int v) { L.saturation = v; } });
        } else if (currentTab == 2) {
            HorizontalScrollView bandSc = new HorizontalScrollView(a);
            bandSc.setHorizontalScrollBarEnabled(false);
            bandSc.setClipToPadding(false);
            LinearLayout row = Ui.hbox(a);
            row.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2));
            for (int i = 0; i < 8; i++) {
                final int bi = i;
                row.addView(hslSwatch(bi, bi == activeHslBand, new Runnable() {
                    @Override public void run() { activeHslBand = bi; rebuildTabPanel(); }
                }));
            }
            bandSc.addView(row);
            dynamicPanel.addView(bandSc, new LinearLayout.LayoutParams(-1, -2));
            dynamicPanel.addView(chipRow(actionChip("从照片取色", sampleMode == 2, () -> startSample(2)),actionChip("三向色轮",false,this::editWheels)));
            final int b = activeHslBand;
            addSlider(dynamicPanel, HSL_NAMES[b] + " · 色相", -100, 100, L.hsl[b][0], new ValSet() { public void set(int v) { L.hsl[b][0] = v; } });
            addSlider(dynamicPanel, HSL_NAMES[b] + " · 饱和度", -100, 100, L.hsl[b][1], new ValSet() { public void set(int v) { L.hsl[b][1] = v; } });
            addSlider(dynamicPanel, HSL_NAMES[b] + " · 明度", -100, 100, L.hsl[b][2], new ValSet() { public void set(int v) { L.hsl[b][2] = v; } });
        } else if (currentTab == 3) {
            final String[] modes = new String[]{"全图", "径向蒙版", "线性渐变", "画笔涂抹"};
            Ui.Chip[] modeChips = new Ui.Chip[modes.length];
            for (int m = 0; m < modes.length; m++) {
                final int mm = m;
                modeChips[m] = actionChip(modes[m], L.maskMode == mm, new Runnable() {
                    @Override public void run() {
                        pushUndo();
                        L.maskMode = mm;
                        if (mm == 3 && L.brushMask == null) L.brushMask = StudioMask.blank();
                        L.inverted = false;
                        if (mm > 0) showMaskOverlay = true;   // 切换蒙版类型时直接显示范围
                        rebuildTabPanel();
                        render();
                    }
                });
            }
            dynamicPanel.addView(chipRow(modeChips));
            dynamicPanel.addView(chipRow(compactActionChip("AI 人物", () -> buildSelection(0)),
                    compactActionChip("AI 背景", () -> buildSelection(1)),
                    compactActionChip("天空 · 色域", () -> buildSelection(2)),
                    compactActionChip("亮度范围", () -> buildSelection(3)),
                    compactActionChip("颜色范围", () -> buildSelection(4))));
            if (L.maskMode > 0) dynamicPanel.addView(new Ui.Segmented(a, new String[]{"替换", "叠加", "减去", "交集"},
                    maskOp, idx -> maskOp = idx).view, Ui.lpMargin(a, -1, -2, Ui.S3, 0, Ui.S3, Ui.S1));

            Ui.Chip[] maskChips = new Ui.Chip[4];
            if (L.maskMode > 0) maskChips[2] = actionChip("反选", L.inverted, () -> {
                pushUndo(); L.inverted = !L.inverted; rebuildTabPanel(); render();
            });
            if (L.maskMode == 3) maskChips[3] = actionChip(eraseBrush ? "橡皮擦" : "画笔 +", eraseBrush, () -> {
                eraseBrush = !eraseBrush; rebuildTabPanel();
            });
            maskChips[0] = actionChip("显示红遮罩", showMaskOverlay, new Runnable() {
                @Override public void run() { showMaskOverlay = !showMaskOverlay; rebuildTabPanel(); render(); }
            });
            if (L.maskMode == 3) {
                maskChips[1] = actionChip("清空画笔", false, new Runnable() {
                    @Override public void run() {
                        pushUndo();
                        L.brushMask = StudioMask.blank(); L.inverted = false; rebuildTabPanel();
                        render();
                    }
                });
            }
            dynamicPanel.addView(chipRow(maskChips));

            String maskTip;
            if (L.maskMode == 1) maskTip = "拖画面移动 · 右上白点改大小";
            else if (L.maskMode == 2) maskTip = "拖画面移动分界线";
            else if (L.maskMode == 3) maskTip = "在画面上涂抹 · 白圈是笔径";
            else maskTip = "先选一种蒙版类型";
            LinearLayout tipRow = Ui.hbox(a);
            tipRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
            TextView tip = Ui.caption(a, maskTip);
            tipRow.addView(tip, new LinearLayout.LayoutParams(0, -2, 1f));
            tipRow.addView(Ui.helpBtn(a, "蒙版怎么用",
                    "径向蒙版：单指拖画面移动范围；拖圆环右上角的白点改大小；羽化用下方滑块。\n\n"
                  + "线性渐变：单指拖画面移动分界线；角度与羽化用下方滑块；分界线实时显示。\n\n"
                  + "画笔涂抹：直接在画面上涂抹建立蒙版；白色圈是当前笔径。\n\n"
                  + "蒙版模式下单指永远归蒙版，双击放大已禁用；双指仍可缩放画面。"));
            dynamicPanel.addView(tipRow, Ui.lpMargin(a, -1, -2, Ui.dp(a, Ui.S4), 0, Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2)));

            addSlider(dynamicPanel, "蒙版附加曝光", -100, 100, L.maskEv, new ValSet() { public void set(int v) { L.maskEv = v; } });
            addSlider(dynamicPanel, "范围 / 笔径", L.maskMode == 3 ? 1 : 10, 100, L.maskRadius, new ValSet() { public void set(int v) { L.maskRadius = v; } });
            addSlider(dynamicPanel, "羽化过渡", 5, 100, L.maskFeather, new ValSet() { public void set(int v) { L.maskFeather = v; } });
            if (L.maskMode == 2) {
                addSlider(dynamicPanel, "渐变角度", -180, 180, L.maskAngle, new ValSet() { public void set(int v) { L.maskAngle = v; } });
            }
        } else if (currentTab == 4) {
            Ui.Chip[] geoChips = new Ui.Chip[3];
            geoChips[0] = actionChip("旋转 90°", false, new Runnable() {
                @Override public void run() { pushUndo(); doc.rotate90 = (doc.rotate90 + 1) % 4; render(); }
            });
            geoChips[1] = actionChip("水平翻转", doc.flipH, new Runnable() {
                @Override public void run() { pushUndo(); doc.flipH = !doc.flipH; rebuildTabPanel(); render(); }
            });
            geoChips[2] = actionChip("垂直翻转", doc.flipV, new Runnable() {
                @Override public void run() { pushUndo(); doc.flipV = !doc.flipV; rebuildTabPanel(); render(); }
            });
            dynamicPanel.addView(chipRow(geoChips));

            final String[] aspects = new String[]{"原比例", "1:1", "3:2", "4:3", "16:9", "4:5", "9:16", "2.39:1", "自由"};
            Ui.Chip[] aspectChips = new Ui.Chip[aspects.length];
            for (int i = 0; i < aspects.length; i++) {
                final int ai = i;
                aspectChips[i] = actionChip(aspects[i], doc.cropAspect == ai, new Runnable() {
                    @Override public void run() { if(ai==8){freeCrop();return;} pushUndo(); doc.cropAspect = ai; rebuildTabPanel(); render(); }
                });
            }
            dynamicPanel.addView(chipRow(aspectChips));
            addSlider(dynamicPanel, "拉直微调 (°)", -20, 20, doc.straighten, new ValSet() { public void set(int v) { doc.straighten = v; } });
        } else if (currentTab == 5) {
            Ui.Chip[] layerChips = new Ui.Chip[2];
            layerChips[0] = actionChip("+ 新建调整图层", false, new Runnable() {
                @Override public void run() {
                    pushUndo();
                    LayerState nl = new LayerState();
                    nl.name = "图层 " + (doc.layers.size() + 1);
                    doc.layers.add(nl);
                    doc.activeLayer = doc.layers.size() - 1;
                    rebuildTabPanel();
                    render();
                }
            });
            if (doc.layers.size() > 1) {
                layerChips[1] = actionChip("删除当前层", false, new Runnable() {
                    @Override public void run() {
                        pushUndo();
                        doc.layers.remove(doc.activeLayer);
                        doc.activeLayer = Math.max(0, doc.layers.size() - 1);
                        rebuildTabPanel();
                        render();
                    }
                });
            }
            dynamicPanel.addView(chipRow(layerChips));
            dynamicPanel.addView(chipRow(actionChip("复制", false, () -> {
                pushUndo(); LayerState twin = L.copy(); twin.name = L.name + " · 副本";
                doc.layers.add(++doc.activeLayer, twin); rebuildTabPanel(); render();
            }), actionChip("上移", false, () -> moveLayer(-1)), actionChip("下移", false, () -> moveLayer(1)),
                    actionChip("命名", false, () -> UiDialog.input(a, "图层名称", "名称", L.name, name -> {
                        if (name != null && !name.trim().isEmpty()) {pushUndo(); L.name=name.trim(); rebuildTabPanel();}
                    }))));
            addSlider(dynamicPanel, "不透明度", 0, 100, L.opacity, v -> L.opacity=v);
            dynamicPanel.addView(new Ui.Segmented(a, new String[]{"正常", "正片叠底", "滤色", "叠加"}, L.blend,
                    idx -> { pushUndo(); L.blend=idx; render(); }).view, Ui.lpMargin(a,-1,-2,Ui.S3,0,Ui.S3,Ui.S2));

            for (int i = 0; i < doc.layers.size(); i++) {
                final int li = i;
                final LayerState ls = doc.layers.get(i);
                final boolean active = li == doc.activeLayer;
                LinearLayout lr = Ui.hbox(a);
                lr.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S1));
                lr.setMinimumHeight(Ui.dp(a, 52));   // 列表行 ≥ 52dp
                lr.setBackground(Ui.bg(a, active ? M3.PRIMARY_CONTAINER : M3.SURFACE_CONTAINER, Ui.R_M));
                View marker = new View(a);
                GradientDrawable mg = new GradientDrawable();
                mg.setShape(GradientDrawable.OVAL);
                mg.setColor(active ? M3.PRIMARY : M3.OUTLINE);
                marker.setBackground(mg);
                lr.addView(marker, new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8)));
                String name = ls.name
                        + (ls.maskMode > 0 ? " [局部]" : "")
                        + (!ls.lutName.isEmpty() ? " [LUT:" + ls.lutName + "]" : "");
                TextView tv = Ui.text(a, name, 14,
                        active ? M3.ON_SURFACE : M3.ON_SURFACE_VARIANT, active);
                tv.setSingleLine(true);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                tv.setPadding(Ui.dp(a, Ui.S3), 0, Ui.dp(a, Ui.S2), 0);
                tv.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        doc.activeLayer = li;
                        rebuildTabPanel();
                    }
                });
                lr.addView(tv, new LinearLayout.LayoutParams(0, -2, 1f));
                lr.addView(actionChip(ls.enabled ? "显示" : "隐藏", ls.enabled, new Runnable() {
                    @Override public void run() {
                        pushUndo(); ls.enabled = !ls.enabled;
                        rebuildTabPanel();
                        render();
                    }
                }));
                dynamicPanel.addView(lr, new LinearLayout.LayoutParams(-1, -2));
            }
        } else if (currentTab == 6) {
            Ui.Chip[] lutChips = new Ui.Chip[3];
            lutChips[0] = actionChip("导入 LUT (.cube/.3dl/PNG)", false, new Runnable() { public void run() { pickLut(); } });
            if (!L.lutName.isEmpty()) {
                lutChips[1] = actionChip("清除当前 LUT", false, new Runnable() {
                    @Override public void run() {
                        pushUndo();
                        L.lutObj = null; L.lutName = ""; L.lutPath = "";
                        rebuildTabPanel(); render();
                    }
                });
            }
            lutChips[2] = actionChip("保存为预设", false, new Runnable() { public void run() { promptSavePreset(); } });
            dynamicPanel.addView(chipRow(lutChips));
            if (L.lutObj != null) addSlider(dynamicPanel, "LUT 强度", 0, 100, L.lutStrength, v -> L.lutStrength=v);

            // 内置 LUMIX / 胶片风格预设
            Ui.Chip[] lookChips = new Ui.Chip[5];
            lookChips[0] = actionChip("LUMIX 自然", false, new Runnable() { public void run() { applyBuiltinLook(1); } });
            lookChips[1] = actionChip("经典正片", false, new Runnable() { public void run() { applyBuiltinLook(2); } });
            lookChips[2] = actionChip("青橙电影", false, new Runnable() { public void run() { applyBuiltinLook(3); } });
            lookChips[3] = actionChip("L.Monochrome D", false, new Runnable() { public void run() { applyBuiltinLook(4); } });
            lookChips[4] = actionChip("日系清透", false, new Runnable() { public void run() { applyBuiltinLook(5); } });
            dynamicPanel.addView(chipRow(lookChips));

            // LUT 库目录
            File lutDir = lutStoreDir();
            File[] luts = lutDir.listFiles();
            if (luts != null && luts.length > 0) {
                TextView lt = Ui.caption(a, "已导入 LUT 库（点击套用，长按删除）");
                lt.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), 0);
                dynamicPanel.addView(lt, new LinearLayout.LayoutParams(-1, -2));
                View[] lutViews = new View[luts.length];
                for (int i = 0; i < luts.length; i++) {
                    final File lf = luts[i];
                    Ui.Chip b = actionChip(lf.getName(), false, new Runnable() {
                        @Override public void run() { applyLutFile(lf); }
                    });
                    b.setOnLongClickListener(new View.OnLongClickListener() {
                        @Override public boolean onLongClick(View v) {
                            lf.delete();
                            LutMeta.remove(a, lf.getName());
                            toast("已删除 LUT：" + lf.getName());
                            rebuildTabPanel();
                            return true;
                        }
                    });
                    lutViews[i] = b;
                }
                dynamicPanel.addView(chipRow(lutViews));
            }

            // 用户自定义预设列表
            List<String> presetNames = listUserPresets();
            if (!presetNames.isEmpty()) {
                TextView pt = Ui.caption(a, "我的无损预设（点击套用，长按删除）");
                pt.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S4), 0);
                dynamicPanel.addView(pt, new LinearLayout.LayoutParams(-1, -2));
                View[] presetViews = new View[presetNames.size()];
                for (int i = 0; i < presetNames.size(); i++) {
                    final String pn = presetNames.get(i);
                    Ui.Chip b = actionChip(pn, false, new Runnable() {
                        @Override public void run() { loadUserPreset(pn); }
                    });
                    b.setOnLongClickListener(new View.OnLongClickListener() {
                        @Override public boolean onLongClick(View v) {
                            deleteUserPreset(pn);
                            rebuildTabPanel();
                            return true;
                        }
                    });
                    presetViews[i] = b;
                }
                dynamicPanel.addView(chipRow(presetViews));
            }
        } else if (currentTab == 1) {
            // ★ 曲线编辑器就放在面板里（不再弹模态框）：
            //   原来弹窗时画面被遮罩盖住、还压住大半屏，用户根本没法一边拖曲线一边看画面，
            //   「实时预览」无从谈起。放进右栏（横屏）/下方（竖屏）后，画面始终可见。
            TextView tip = Ui.caption(a, "拖动控制点即时预览：空白处点击加点，双击中间点删除，两端点只可上下移动。");
            tip.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2));
            dynamicPanel.addView(tip, new LinearLayout.LayoutParams(-1, -2));

            final CurveView cv = new CurveView(a, new CurveView.OnCurve() {
                @Override public void onCurve(int[][] luts) { onCurveChanged(luts, false); }
            });
            cv.setOnSettled(new CurveView.OnCurveSettled() {
                @Override public void onCurveSettled(int[][] luts) { onCurveChanged(luts, true); }
            });
            // 恢复上次的曲线形状（撤销 / 重做 / 重新打开都要能看到原来的控制点）
            if (L.curvePts != null) cv.setPoints(L.curvePts);
            cv.setChannel(activeCurveChannel);
            curveView = cv;

            final Ui.Chip[] chChips = new Ui.Chip[4];
            View[] chViews = new View[4];
            for (int i = 0; i < 4; i++) {
                final int ci = i;
                final Ui.Chip c = Ui.chip(a, CH_CURVE_NAMES[i], i == activeCurveChannel);
                c.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        activeCurveChannel = ci;
                        cv.setChannel(ci);
                        for (int k = 0; k < chChips.length; k++) {
                            if (chChips[k] != null) chChips[k].setOn(k == ci);
                        }
                        updateCurveState();
                    }
                });
                chChips[i] = c;
                chViews[i] = c;
            }
            dynamicPanel.addView(chipRow(chViews), new LinearLayout.LayoutParams(-1, -2));

            int curveH = Ui.landscape(a) ? Ui.dp(a, 260) : Ui.dp(a, 200);
            dynamicPanel.addView(cv, Ui.lpMargin(a, -1, curveH, Ui.S4, Ui.S1, Ui.S4, Ui.S3));

            LinearLayout curveActs = Ui.hbox(a);
            curveActs.addView(Ui.button(a, "重置本通道", Ui.BTN_GHOST, new View.OnClickListener() {
                @Override public void onClick(View v) { cv.resetCurrentChannel(); }
            }), Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), Ui.S4, 0, Ui.S2, 0));
            curveActs.addView(Ui.button(a, "全部重置", Ui.BTN_TEXT, new View.OnClickListener() {
                @Override public void onClick(View v) { cv.reset(); }
            }), Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), Ui.S4, 0, Ui.S4, 0));
            View curveSp = new View(a);
            curveActs.addView(curveSp, new LinearLayout.LayoutParams(0, 1, 1f));
            dynamicPanel.addView(curveActs, new LinearLayout.LayoutParams(-1, -2));

            curveState = Ui.num(a, "", 13, M3.ON_SURFACE_VARIANT);
            curveState.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S2));
            dynamicPanel.addView(curveState, new LinearLayout.LayoutParams(-1, -2));
            updateCurveState();
        } else if (currentTab == 7) {
            // ---------------- 反挤压（anamorphic de-squeeze） ----------------
            // 倍率芯片：关闭 + 常见倍率。选中项跟着当前倍率走。
            anaChips = new Ui.Chip[Anamorphic.presetCount() + 1];
            anaChips[0] = actionChip("关闭", Anamorphic.isOff(doc.anamorphic), new Runnable() {
                @Override public void run() { setAnamorphic(Anamorphic.MIN_FACTOR); }
            });
            for (int i = 0; i < Anamorphic.presetCount(); i++) {
                final float pf = Anamorphic.presetAt(i);
                anaChips[i + 1] = actionChip(Anamorphic.presetLabel(i),
                        Anamorphic.sameFactor(doc.anamorphic, pf), new Runnable() {
                    @Override public void run() { setAnamorphic(pf); }
                });
            }
            dynamicPanel.addView(chipRow(anaChips));

            // 方向：水平（把宽拉宽）/ 垂直（把高拉高）
            Ui.Segmented dir = new Ui.Segmented(a, new String[]{"水平", "垂直"},
                    doc.anamorphicVertical ? 1 : 0, new Ui.OnSeg() {
                @Override public void onSelected(int index) {
                    pushUndo();
                    doc.anamorphicVertical = (index == 1);
                    render();
                }
            });
            dynamicPanel.addView(dir.view, Ui.lpMargin(a, -1, -2, Ui.S4, Ui.S2, Ui.S4, Ui.S2));

            // 自定义倍率：0.01 步进，读数用 Ui.num()，拖动走实时预览
            dynamicPanel.addView(anamorphicSlider(), Ui.lpMargin(a, -1, -2, Ui.S4, Ui.S3, Ui.S4, 0));

            TextView tip = Ui.caption(a, "水平把画面宽度按倍率拉宽，垂直把高度按倍率拉高；点倍率读数可输入精确值。");
            tip.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.S2);
            dynamicPanel.addView(tip, new LinearLayout.LayoutParams(-1, -2));

            // 长边 / 像素上限提示：真超限时才出现（不静默丢精度）
            anaNote = Ui.caption(a, "已按上限等比缩放（长边 ≤ " + Anamorphic.MAX_LONG_EDGE
                    + "px · 总像素 ≤ " + Anamorphic.MAX_PIXELS + "）");
            anaNote.setTextColor(M3.WARN);
            anaNote.setVisibility(View.GONE);
            anaNote.setPadding(Ui.dp(a, Ui.S4), 0, Ui.dp(a, Ui.S4), Ui.S2);
            dynamicPanel.addView(anaNote, new LinearLayout.LayoutParams(-1, -2));
            updateAnamorphicNote();
        }
    }

    private TextView zoomBtn(String s, final Runnable r) {
        TextView t = Ui.text(a, s, 14, M3.ON_SURFACE, false);
        t.setGravity(Gravity.CENTER);
        t.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_S));
        t.setClickable(true);
        t.setFocusable(true);
        t.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (r != null) r.run(); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, Ui.dp(a, Ui.TOUCH));
        t.setLayoutParams(lp);
        return t;
    }

    private interface ValSet { void set(int v); }

    /** 横向滚动的芯片行：窄屏不挤，宽屏也能横向浏览。 */
    private View chipRow(View... chips) {
        HorizontalScrollView hs = new HorizontalScrollView(a);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setClipToPadding(false);
        LinearLayout row = Ui.hbox(a);
        row.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2));
        for (int i = 0; i < chips.length; i++) {
            if (chips[i] != null) row.addView(chips[i]);
        }
        hs.addView(row);
        return hs;
    }

    /** 载入 / 失败遮罩：给加载态与失败态明确的出口。 */
    private void buildStateOverlay() {
        stateOverlay = Ui.vbox(a);
        stateOverlay.setGravity(Gravity.CENTER);
        stateOverlay.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        stateOverlay.setPadding(Ui.dp(a, Ui.S6), Ui.dp(a, Ui.S6), Ui.dp(a, Ui.S6), Ui.dp(a, Ui.S6));
        stateOverlay.setClickable(true);
        stateProgress = Ui.progress(a, true);
        stateOverlay.addView(stateProgress, Ui.lpMargin(a, -1, Ui.dp(a, 4), 0, 0, 0, Ui.S4));
        stateTitle = Ui.text(a, "载入中…", 16, M3.ON_SURFACE, false);
        stateTitle.setGravity(Gravity.CENTER);
        stateOverlay.addView(stateTitle, new LinearLayout.LayoutParams(-1, -2));
        stateMsg = Ui.body(a, "");
        stateMsg.setGravity(Gravity.CENTER);
        stateMsg.setVisibility(View.GONE);
        stateOverlay.addView(stateMsg, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        stateRetry = Ui.button(a, "重试", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { load(); }
        });
        stateRetry.setVisibility(View.GONE);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH));
        rlp.topMargin = Ui.dp(a, Ui.S5);
        stateOverlay.addView(stateRetry, rlp);
    }

    private void showLoadingState() {
        if (stateOverlay == null) return;
        stateOverlay.setVisibility(View.VISIBLE);
        stateProgress.setVisibility(View.VISIBLE);
        stateTitle.setTextColor(M3.ON_SURFACE);
        stateTitle.setText("载入中…");
        stateMsg.setVisibility(View.GONE);
        stateRetry.setVisibility(View.GONE);
        if (status != null) status.setVisibility(View.GONE);
    }

    private void showErrorState(String msg) {
        if (stateOverlay == null) return;
        stateOverlay.setVisibility(View.VISIBLE);
        stateProgress.setVisibility(View.GONE);
        stateTitle.setTextColor(M3.ERROR);
        stateTitle.setText("载入失败");
        stateMsg.setText(msg == null ? "" : msg);
        stateMsg.setVisibility(View.VISIBLE);
        stateRetry.setVisibility(View.VISIBLE);
        if (status != null) {
            status.setTextColor(M3.ERROR);
            status.setText("载入失败");
            status.setVisibility(View.VISIBLE);
        }
    }

    private void hideStateOverlay() {
        if (stateOverlay == null) return;
        stateOverlay.setVisibility(View.GONE);
        stateTitle.setTextColor(M3.ON_SURFACE);
        if (status != null) {
            status.setTextColor(M3.ON_SURFACE_VARIANT);
            status.setVisibility(View.VISIBLE);
        }
    }

    /** 重置全部调整：危险操作先确认。 */
    private void confirmReset() {
        UiDialog.confirm(a, "重置全部调整", "将清空当前所有图层与参数，可用「撤销」恢复。",
                "重置", new Runnable() {
                    @Override public void run() {
                        pushUndo();
                        doc = new DocState();
                        LayerState b = new LayerState();
                        b.name = "主调整层";
                        doc.layers.add(b);
                        rebuildTabPanel();
                        render();
                    }
                }, "取消", null);
    }

    /** 参数滑杆：统一走 Ui.Slider（范围 / 步长 / 撤销归档 / 实时预览都保持原样）。 */
    private void addSlider(LinearLayout p, String name, int lo, int hi, int value, final ValSet setter) {
        final boolean[] pushed = new boolean[]{false};
        Ui.Slider slider = new Ui.Slider(a, name, "", lo, hi, 1, value, new Ui.OnSlider() {
            @Override public void onChanged(int v, boolean fromUser) {
                if (fromUser && !pushed[0]) {
                    pushUndo();
                    pushed[0] = true;
                }
                setter.set(v);
                renderLive();
            }
        });
        slider.onSettled(() -> {pushed[0] = false; render();});
        if (lo < 0) slider.setSigned(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.leftMargin = Ui.dp(a, Ui.S4);
        lp.rightMargin = Ui.dp(a, Ui.S4);
        lp.topMargin = Ui.dp(a, Ui.S1);
        p.addView(slider.view, lp);
    }

    // ---------------- 反挤压（anamorphic de-squeeze） ----------------

    /** 预设芯片 / 精确输入：设定倍率并重建面板（滑杆与读数跟着走）。 */
    private void setAnamorphic(float f) {
        float v = Anamorphic.clampFactor(f);
        if (Math.abs(v - doc.anamorphic) < 0.0001f) return;
        pushUndo();
        doc.anamorphic = v;
        rebuildTabPanel();
        render();
    }

    /**
     * 反挤压倍率变化：拖动中走实时预览（降采样底图），松手补一帧全分辨率。
     *
     * @param f       目标倍率
     * @param settled true = 手指抬起（本次拖动结束）
     */
    private void onAnamorphicFactor(float f, boolean settled) {
        float v = Anamorphic.clampFactor(f);
        boolean changed = Math.abs(v - doc.anamorphic) >= 0.0001f;
        if (changed) {
            if (!anaUndoPushed) {
                pushUndo();
                anaUndoPushed = true;
            }
            doc.anamorphic = v;
            if (anaRead != null) anaRead.setText(Anamorphic.format(v) + "×");
            syncAnamorphicChips();
            updateAnamorphicNote();
        }
        if (settled) {
            anaUndoPushed = false;
            render();
        } else {
            renderLive();
        }
    }

    /**
     * 反挤压倍率滑杆：0.01 步进，数值读数用 Ui.num()。
     *
     * <p>拖动中走实时预览（降采样底图 + 同一条管线），松手再补一帧全分辨率 ——
     * 和曲线拖动同一套做法，不在拖动中反复全分辨率重算。</p>
     */
    private View anamorphicSlider() {
        LinearLayout box = Ui.vbox(a);

        LinearLayout top = Ui.hbox(a);
        TextView lab = Ui.text(a, "倍率", 14, M3.ON_SURFACE, false);
        top.addView(lab, new LinearLayout.LayoutParams(0, -2, 1f));
        anaRead = Ui.num(a, Anamorphic.format(doc.anamorphic) + "×", 15, M3.ON_SURFACE);
        // 读数可点（输入精确倍率）：可点区域要够 44dp，别只让那一行小字能点
        anaRead.setMinHeight(Ui.dp(a, Ui.TOUCH));
        anaRead.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        anaRead.setPadding(Ui.dp(a, Ui.S2), 0, 0, 0);
        anaRead.setClickable(true);
        anaRead.setFocusable(true);
        anaRead.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { promptAnamorphicValue(); }
        });
        top.addView(anaRead, new LinearLayout.LayoutParams(-2, -2));
        box.addView(top, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout row = Ui.hbox(a);
        row.addView(anamorphicStep("−", -1),
                new LinearLayout.LayoutParams(Ui.dp(a, Ui.TOUCH), Ui.dp(a, Ui.TOUCH)));
        anaSeek = new SeekBar(a);
        anaSeek.setMax(Anamorphic.stepCount() - 1);
        anaSeek.setProgress(Anamorphic.stepIndex(doc.anamorphic));
        try {
            anaSeek.setProgressTintList(ColorStateList.valueOf(M3.PRIMARY));
            anaSeek.setProgressBackgroundTintList(ColorStateList.valueOf(M3.SURFACE_VARIANT));
            anaSeek.setThumbTintList(ColorStateList.valueOf(M3.PRIMARY));
        } catch (Throwable ignored) { }
        anaSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                onAnamorphicFactor(Anamorphic.factorFromIndex(p), false);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) {
                onAnamorphicFactor(Anamorphic.factorFromIndex(s.getProgress()), true);
            }
        });
        row.addView(anaSeek, new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f));
        row.addView(anamorphicStep("+", 1),
                new LinearLayout.LayoutParams(Ui.dp(a, Ui.TOUCH), Ui.dp(a, Ui.TOUCH)));
        box.addView(row, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S1, 0, 0));
        return box;
    }

    /** 滑杆拖动时同步倍率芯片的选中态（面板不重建，芯片自己刷一下）。 */
    private void syncAnamorphicChips() {
        if (anaChips == null) return;
        for (int i = 0; i < anaChips.length; i++) {
            if (anaChips[i] == null) continue;
            if (i == 0) anaChips[i].setOn(Anamorphic.isOff(doc.anamorphic));
            else anaChips[i].setOn(Anamorphic.sameFactor(doc.anamorphic, Anamorphic.presetAt(i - 1)));
        }
    }

    /** 滑杆的 −/+ 步进按钮（0.01 一档）。 */
    private TextView anamorphicStep(String glyph, final int dir) {
        return Ui.button(a, glyph, Ui.BTN_TEXT, new View.OnClickListener() {
            @Override public void onClick(View v) {
                float f = Anamorphic.factorFromIndex(Anamorphic.stepIndex(doc.anamorphic) + dir);
                if (anaSeek != null) anaSeek.setProgress(Anamorphic.stepIndex(f));
                onAnamorphicFactor(f, true);
            }
        });
    }

    /** 精确输入倍率（走工程统一的输入弹窗）。 */
    private void promptAnamorphicValue() {
        UiDialog.input(a, "反挤压倍率", "1.00 – 4.00", Anamorphic.format(doc.anamorphic),
                new UiDialog.OnText() {
            @Override public void onText(String s) {
                float v;
                try {
                    v = Float.parseFloat(s == null ? "" : s.trim());
                } catch (Throwable t) {
                    toast("请输入 1.00 – 4.00 之间的倍率");
                    return;
                }
                if (Float.isNaN(v) || v < Anamorphic.MIN_FACTOR || v > Anamorphic.MAX_FACTOR) {
                    toast("请输入 1.00 – 4.00 之间的倍率");
                    return;
                }
                setAnamorphic(v);
            }
        });
    }

    /**
     * 长边 / 像素上限提示：反挤压后超限时按上限等比缩放，这里说明一句（不静默丢精度）。
     *
     * <p>按「导出口径」估算：导出按最长边 4096 解码，预览里的小图要按同比例放大到
     * 导出口径再判断，否则这句提示永远看不见。</p>
     */
    private void updateAnamorphicNote() {
        if (anaNote == null) return;
        int[] es = exportSourceSize();
        boolean over = es != null && Anamorphic.exceedsLimit(es[0], es[1],
                doc.anamorphic, doc.anamorphicVertical);
        anaNote.setVisibility(over ? View.VISIBLE : View.GONE);
    }

    /** 导出用的源图尺寸估算（导出按最长边 4096 解码）。 */
    private int[] exportSourceSize() {
        if (src == null) return null;
        int w = src.getWidth(), h = src.getHeight();
        int m = Math.max(w, h);
        if (m <= 0) return null;
        float sc = Math.max(1f, 4096f / m);
        return new int[]{Math.round(w * sc), Math.round(h * sc)};
    }

    /** 蒙版手势是否归蒙版：只有在「蒙版」标签页、且当前图层用了局部蒙版时。 */
    private boolean maskOwnsGesture() {
        LayerState L = cur();
        return sampleMode == 0 && currentTab == 3 && L != null && L.maskMode > 0 && src != null;
    }

    /**
     * 蒙版手势按下。
     *
     * <p>★ 单指在蒙版页永远归蒙版：径向只有按在<b>画面上的白点手柄</b>上才改大小，其余位置
     * 一律是移动位置 —— 原来落在 0.72–1.45 倍半径环带就改半径，手一抖半径就变。</p>
     *
     * <p>按下时只记落点、不立刻改蒙版：第二根手指随时可能落下（双指缩放），来了就整段作废，
     * 蒙版一个像素都不会被改。</p>
     */
    private void maskDown(float nx, float ny) {
        maskResizing = false;
        maskPending = false;
        maskDirty = false;
        if (!maskOwnsGesture()) return;
        LayerState L = cur();
        Diag.log("editor", "蒙版按下 mode=" + L.maskMode + " nx=" + nx + " ny=" + ny);
        pushUndo();
        float x = clamp01(nx), y = clamp01(ny);
        maskDownX = x; maskDownY = y;
        maskPending = true;
        if (L.maskMode == 1 && hitMaskHandle(x, y)) {
            int w = maskW(), h = maskH();
            maskResizing = true;
            maskResizeStartW = w;
            maskResizeStartH = h;
            maskResizeStartDist = Math.max(1f,
                    (float) Math.hypot((x - L.maskCx) * w, (y - L.maskCy) * h));
            maskResizeStartRadius = L.maskRadius;
        } else if (L.maskMode == 3) {
            brushHintX = x; brushHintY = y;
        }
        if (preview != null) preview.invalidate();
    }

    /** 蒙版手势拖动：连续更新用降采样快速预览，松手后再补全分辨率。 */
    private void maskDrag(float nx, float ny) {
        if (!maskOwnsGesture()) return;
        LayerState L = cur();
        float x = clamp01(nx), y = clamp01(ny);
        if (L.maskMode == 1) {
            if (maskResizing) {
                // 整段手势用按下那一刻的尺寸，比例才稳定（见 maskResizeStartW 注释）
                int w = maskResizeStartW > 0 ? maskResizeStartW : maskW();
                int h = maskResizeStartH > 0 ? maskResizeStartH : maskH();
                float d = (float) Math.hypot((x - L.maskCx) * w, (y - L.maskCy) * h);
                if (maskResizeStartDist > 0.5f) {
                    int r = Math.round(maskResizeStartRadius * d / maskResizeStartDist);
                    L.maskRadius = Math.max(10, Math.min(100, r));
                }
            } else {
                L.maskCx = x; L.maskCy = y;
            }
        } else if (L.maskMode == 2) {
            L.maskCx = x; L.maskCy = y;
        } else if (L.maskMode == 3) {
            paintStroke(L, x, y);
            brushHintX = x; brushHintY = y;
        }
        maskPending = false;
        maskDirty = true;
        renderLive();
        if (preview != null) preview.invalidate();
    }

    /** 抬手落点：径向 / 线性把中心定到落点，画笔补最后一点（全分辨率渲染在 maskRelease 里做）。 */
    private void maskTap(float nx, float ny) {
        if (!maskOwnsGesture()) return;
        LayerState L = cur();
        float x = clamp01(nx), y = clamp01(ny);
        if (L.maskMode == 1) {
            if (maskResizing) return;
            L.maskCx = x; L.maskCy = y;
        } else if (L.maskMode == 2) {
            L.maskCx = x; L.maskCy = y;
        } else if (L.maskMode == 3) {
            paintStroke(L, x, y);
            brushHintX = x; brushHintY = y;
        }
        maskPending = false;
        maskDirty = true;
        if (preview != null) preview.invalidate();
    }

    /** 手势结束：拖过手柄就把滑块同步到新范围，并补一帧全分辨率结果。 */
    private void maskRelease() {
        maskPending = false;
        if (!maskOwnsGesture()) { maskResizing = false; maskDirty = false; return; }
        LayerState L = cur();
        boolean resized = maskResizing;
        maskResizing = false;
        boolean dirty = maskDirty;
        maskDirty = false;
        Diag.log("editor", "蒙版抬手 mode=" + L.maskMode + " resized=" + resized
                + " radius=" + L.maskRadius + " c=" + L.maskCx + "," + L.maskCy);
        if (resized) rebuildTabPanel();
        // 只是按下就抬手（第二根手指落下 / 双指缩放前的第一根手指）：什么都没改，不必重渲染
        if (dirty || resized) render();
    }

    private int maskW() {
        if (lastRendered != null && lastRendered.getWidth() > 0) return lastRendered.getWidth();
        return src != null ? src.getWidth() : 1;
    }

    private int maskH() {
        if (lastRendered != null && lastRendered.getHeight() > 0) return lastRendered.getHeight();
        return src != null ? src.getHeight() : 1;
    }

    /** 径向蒙版的像素半径：必须与 applyLayer 用同一口径。 */
    private static float maskRadiusPx(LayerState L, int w, int h) {
        return Math.max(0.06f, L.maskRadius / 100f) * Math.min(w, h) * 0.75f;
    }

    /** 径向手柄在环上的位置（图片像素）：与 drawMaskHandles 画出来的位置必须一致。 */
    private float[] maskHandlePx(LayerState L, int w, int h) {
        float rad = maskRadiusPx(L, w, h);
        double ang = Math.toRadians(MASK_HANDLE_DEG);
        return new float[]{
                L.maskCx * w + (float) Math.cos(ang) * rad,
                L.maskCy * h + (float) Math.sin(ang) * rad
        };
    }

    /** 手指是否按在径向手柄上：22dp 容差按屏幕像素算，再折回图片像素。 */
    private boolean hitMaskHandle(float x, float y) {
        LayerState L = cur();
        if (L.maskMode != 1) return false;
        int w = maskW(), h = maskH();
        if (w <= 0 || h <= 0) return false;
        float[] hp = maskHandlePx(L, w, h);
        float sc = preview == null ? 1f : preview.imageScale();
        float tol = Ui.dp(a, 22) / Math.max(0.01f, sc);
        return Math.hypot(x * w - hp[0], y * h - hp[1]) <= tol;
    }

    /**
     * 蒙版手柄叠加层：中心十字 + 环 + 手柄（径向）、分界线 + 手柄（线性）、笔径圈（画笔）。
     *
     * <p>画在视图坐标里、跟着手指走，不等下一帧渲染。红遮罩本身仍由 applyLayer 画在位图上，
     * 这里只补「可拖的东西」，不改任何蒙版计算口径。</p>
     */
    private void drawMaskHandles(Canvas c, Matrix m, int iw, int ih) {
        if (currentTab != 3 || src == null) return;
        LayerState L = cur();
        if (L == null || L.maskMode == 0) return;
        m.getValues(maskVals);
        float scale = Math.abs(maskVals[Matrix.MSCALE_X]);
        if (scale < 0.0001f) return;

        if (!maskPaintsReady) {
            maskLine.setStyle(Paint.Style.STROKE);
            maskLine.setStrokeWidth(Ui.dp(a, 2f));
            maskLine.setColor(0xE6FFFFFF);
            maskShadow.setStyle(Paint.Style.STROKE);
            maskShadow.setStrokeWidth(Ui.dp(a, 4.5f));
            maskShadow.setColor(0x8C000000);
            maskFill.setStyle(Paint.Style.FILL);
            maskFill.setColor(0xFFFFFFFF);
            maskPaintsReady = true;
        }
        final Paint line = maskLine, shadow = maskShadow, fill = maskFill;
        float hr = Ui.dp(a, 10);

        float[] p = maskPt;
        if (L.maskMode == 1) {
            float rv = maskRadiusPx(L, iw, ih) * scale;
            p[0] = L.maskCx * iw; p[1] = L.maskCy * ih;
            m.mapPoints(p);
            float cx = p[0], cy = p[1];
            c.drawCircle(cx, cy, rv, shadow);
            c.drawCircle(cx, cy, rv, line);
            float k = Ui.dp(a, 8);
            c.drawLine(cx - k, cy, cx + k, cy, shadow);
            c.drawLine(cx, cy - k, cx, cy + k, shadow);
            c.drawLine(cx - k, cy, cx + k, cy, line);
            c.drawLine(cx, cy - k, cx, cy + k, line);
            double ang = Math.toRadians(MASK_HANDLE_DEG);
            float hx = cx + rv * (float) Math.cos(ang), hy = cy + rv * (float) Math.sin(ang);
            c.drawCircle(hx, hy, hr, shadow);
            c.drawCircle(hx, hy, hr, fill);
            c.drawCircle(hx, hy, hr, line);
        } else if (L.maskMode == 2) {
            double ang = Math.toRadians(L.maskAngle);
            float cosA = (float) Math.cos(ang), sinA = (float) Math.sin(ang);
            // 分界线：过 (cx,cy)、方向 (-sinA, cosA)；两端各延伸 2 个归一化单位，保证画满整屏
            float[] q = maskQ;
            q[0] = (L.maskCx - sinA * 2f) * iw; q[1] = (L.maskCy + cosA * 2f) * ih;
            q[2] = (L.maskCx + sinA * 2f) * iw; q[3] = (L.maskCy - cosA * 2f) * ih;
            m.mapPoints(q);
            c.drawLine(q[0], q[1], q[2], q[3], shadow);
            c.drawLine(q[0], q[1], q[2], q[3], line);
            // 垂直于分界线的短杠：提示「顺着这个方向拖」
            float[] n = maskN;
            n[0] = (L.maskCx - cosA * 0.04f) * iw; n[1] = (L.maskCy - sinA * 0.04f) * ih;
            n[2] = (L.maskCx + cosA * 0.04f) * iw; n[3] = (L.maskCy + sinA * 0.04f) * ih;
            m.mapPoints(n);
            c.drawLine(n[0], n[1], n[2], n[3], shadow);
            c.drawLine(n[0], n[1], n[2], n[3], line);
            p[0] = L.maskCx * iw; p[1] = L.maskCy * ih;
            m.mapPoints(p);
            c.drawCircle(p[0], p[1], hr, shadow);
            c.drawCircle(p[0], p[1], hr, fill);
            c.drawCircle(p[0], p[1], hr, line);
        } else if (L.maskMode == 3) {
            float rn = Math.max(0.0025f, L.maskRadius / 400f);
            p[0] = brushHintX * iw; p[1] = brushHintY * ih;
            m.mapPoints(p);
            float rx = rn * Math.min(iw, ih) * scale, ry = rx;
            android.graphics.RectF o = new android.graphics.RectF(
                    p[0] - rx, p[1] - ry, p[0] + rx, p[1] + ry);
            c.drawOval(o, shadow);
            c.drawOval(o, line);
        }
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private void startSample(int mode) {
        sampleMode = sampleMode == mode ? 0 : mode;
        if (sampleMode != 0) toast(mode == 1 ? "点选画面中的中性灰或白色" : "点按照片选择颜色");
        rebuildTabPanel(); render();
    }

    private void pickPixel(float nx, float ny) {
        if (lastRendered == null || lastRendered.isRecycled() || renderBusy) return;
        int mode = sampleMode;
        int color = lastRendered.getPixel(Math.round(clamp01(nx)*(lastRendered.getWidth()-1)),
                Math.round(clamp01(ny)*(lastRendered.getHeight()-1)));
        sampleMode = 0;
        if (mode == 1) {
            float r = Color.red(color)/255f, g = Color.green(color)/255f, b = Color.blue(color)/255f;
            pushUndo(); LayerState l=cur();
            l.temperature=Math.max(-100, Math.min(100, l.temperature + Math.round((b-r)*100/.24f)));
            l.tint=Math.max(-100, Math.min(100, l.tint + Math.round(((r+b)*.5f-g)*100/.12f)));
        } else if (mode == 2) {
            float[] hsv=new float[3]; Color.colorToHSV(color,hsv);
            float best=361f;
            for(int j=0;j<HSL_CENTERS.length;j++) {
                float diff=Math.abs(hsv[0]-HSL_CENTERS[j]); diff=Math.min(diff,360-diff);
                if (diff<best) { activeHslBand=j; best=diff; }
            }
        } else if (mode == 3) { sampledColor=color; selectionRange(4); }
        rebuildTabPanel(); render();
    }

    private void editWheels() {
        final LayerState target=cur();int[][] copy=target.copy().wheels;
        LinearLayout row=Ui.hbox(a);String[] names={"阴影","中间调","高光"};
        for(int i=0;i<3;i++){final int id=i;LinearLayout one=Ui.vbox(a);one.addView(Ui.label(a,names[i]));
            one.addView(new GradeWheel(a,copy[i][0],copy[i][1],(x,y)->{copy[id][0]=x;copy[id][1]=y;}),Ui.lp(-1,Ui.dp(a,96)));
            row.addView(one,Ui.lpWeight(0,-2,1f));}
        UiDialog.custom(a,"三向色轮",row,"应用",() -> {pushUndo();target.wheels=copy;render();},"取消",null);
    }
    private void moveLayer(int dir) {
        int next=doc.activeLayer+dir;
        if (next<0 || next>=doc.layers.size()) { toast("已到图层边界"); return; }
        pushUndo(); java.util.Collections.swap(doc.layers,doc.activeLayer,next); doc.activeLayer=next;
        rebuildTabPanel(); render();
    }

    private void buildSelection(int kind) {
        if (src == null || selecting) return;
        if (kind == 4) { startSample(3); return; }
        if (kind == 3) { selectionRange(kind); return; }
        runSelection(kind,0,100);
    }

    private void selectionRange(int kind) {
        LinearLayout box = Ui.vbox(a);
        Ui.Slider lo = new Ui.Slider(a,"最低亮度","%",0,100,1,55,null);
        Ui.Slider hi = new Ui.Slider(a,kind==3?"最高亮度":"颜色容差","%",1,100,1,kind==3?100:25,null);
        if (kind==3) box.addView(lo.view);
        box.addView(hi.view);
        UiDialog.custom(a, kind==3?"亮度范围":"颜色范围", box,"创建", () -> {
            if (kind==3 && hi.value()<lo.value()) {toast("最高亮度不能小于最低亮度"); return;}
            runSelection(kind,lo.value(),hi.value());
        },"取消",null);
    }

    private void runSelection(final int kind, final int low, final int high) {
        if (src == null || selecting) return;
        final LayerState target=cur(); final DocState snap=doc.copy();
        final int op=target.maskMode==0?0:maskOp, picked=sampledColor;
        final int epoch=gen;
        selecting=true; toast("正在计算选区…");
        new Thread(() -> {
            Bitmap base=null;
            try {
                base=applyGeometry(src,snap);
                int w=base.getWidth(), h=base.getHeight(), side=StudioMask.SIDE;
                float[] person=kind<=1?com.fish.lumixhdr.BodySeg.mask(a,base,w,h):null;
                if (kind<=1 && person==null) throw new IllegalStateException("人物模型暂不可用");
                byte[] made=StudioMask.blank(), prior=op==0?null:StudioMask.blank();
                LayerState original=snap.layers.get(snap.activeLayer);
                int[] row=new int[w]; int max=0;
                for(int y=0;y<side;y++) {
                    float ny=y/(float)(side-1); int sy=Math.round(ny*(h-1));
                    if (kind>=2) base.getPixels(row,0,w,0,sy,w,1);
                    for(int x=0;x<side;x++) {
                        float nx=x/(float)(side-1); int sx=Math.round(nx*(w-1));
                        float value;
                        if (kind<=1) {
                            value=clamp01(person[sy*w+sx]);
                            if (kind==1) value=1-value;
                        } else {
                            int px=row[sx]; float r=Color.red(px),g=Color.green(px),b=Color.blue(px);
                            float yv=(.299f*r+.587f*g+.114f*b)/255f;
                            if(kind==2) value=smoothstep(2,42,b-r)*smoothstep(-6,16,b-g)*smoothstep(.2f,.55f,yv)*(1-smoothstep(.35f,.86f,ny));
                            else if(kind==3) value=smoothstep(low*.01f-.04f,low*.01f,yv)*(1-smoothstep(high*.01f,high*.01f+.04f,yv));
                            else {
                                float dr=r-Color.red(picked),dg=g-Color.green(picked),db=b-Color.blue(picked);
                                float dist=(float)Math.sqrt(dr*dr+dg*dg+db*db)/441.68f;
                                value=1-smoothstep(high*.005f,high*.01f,dist);
                            }
                        }
                        int index=y*side+x;
                        int v=Math.round(clamp01(value)*255); made[index]=(byte)v; max=Math.max(max,v);
                        if (prior!=null) prior[index]=(byte)Math.round(255*maskAt(original,nx,ny,w,h));
                    }
                }
                if(max<16) throw new IllegalStateException("没有匹配区域，请调整范围");
                if(prior!=null) StudioMask.combine(prior,made,op);
                final byte[] mask=prior!=null?prior:made;
                ui.post(() -> {
                    selecting=false;
                    if (I!=this || target!=cur() || gen!=epoch || currentTab!=3) { if(I==this) toast("编辑已变化，请重新选择"); return; }
                    pushUndo(); target.brushMask=mask; target.maskMode=3; target.inverted=false; eraseBrush=false;
                    showMaskOverlay=true; rebuildTabPanel(); render();
                });
            } catch (Throwable ex) {
                ui.post(() -> {selecting=false; if (I==this) toast("选区未创建："+ex.getMessage());});
            } finally { if(base!=null && base!=src) base.recycle(); }
        },"studio-select").start();
    }

    private static float maskAt(LayerState l,float x,float y,int w,int h) {
        float m=1, feather=Math.max(.03f,l.maskFeather*.01f);
        if (l.maskMode==1) {
            float d=(float)Math.hypot((x-l.maskCx)*w,(y-l.maskCy)*h)/maskRadiusPx(l,w,h);
            m=1-smoothstep(1-feather,1+.4f*feather,d);
        } else if (l.maskMode==2) {
            double a=Math.toRadians(l.maskAngle);
            m=1-smoothstep(-feather*.5f,feather*.5f,(float)((x-l.maskCx)*Math.cos(a)+(y-l.maskCy)*Math.sin(a)));
        } else if(l.maskMode==3) m=StudioMask.sample(l.brushMask,x,y);
        return l.inverted && l.maskMode!=0 ? 1-m : m;
    }

    private static void markClipping(Bitmap bmp) {
        int w=bmp.getWidth(),h=bmp.getHeight(); int[] px=new int[w];
        for (int y=0;y<h;y++) {
            bmp.getPixels(px,0,w,0,y,w,1);
            for(int x=0;x<w;x++) {
                int v=px[x]; int high=Math.max(Color.red(v),Math.max(Color.green(v),Color.blue(v)));
                if(high>=254) px[x]=M3.ERROR;
                else if(high<=2) px[x]=M3.CHANNEL_BLUE;
            }
            bmp.setPixels(px,0,w,0,y,w,1);
        }
    }

    private void paintStroke(LayerState l, float x, float y) {
        if (l.brushMask == null) l.brushMask = StudioMask.blank();
        else if (maskPending || !maskDirty) l.brushMask = l.brushMask.clone();
        float aspect = maskW() / (float) Math.max(1, maskH());
        StudioMask.stroke(l.brushMask, maskPending ? maskDownX : brushHintX,
                maskPending ? maskDownY : brushHintY, x, y, Math.max(.0025f, l.maskRadius / 400f),
                aspect, l.maskFeather / 100f, eraseBrush != l.inverted);
    }

    /**
     * 曲线变化回调（拖动过程中每一帧都会来一次）。
     *
     * @param luts    四通道 LUT（0..255）
     * @param settled true = 手指抬起（本次拖动结束）→ 再补一帧全分辨率的精确结果
     */
    private void onCurveChanged(int[][] luts, boolean settled) {
        LayerState L = cur();
        // 一次拖动只记一步撤销：第一个变化时归档，松手时清零
        if (!curveUndoPushed) {
            pushUndo();
            curveUndoPushed = true;
        }
        L.curves = luts;
        // 控制点形状一并存进图层状态：撤销 / 重做 / 侧车落盘 / 重新打开都要能还原
        if (curveView != null) L.curvePts = curveView.pointsAll();
        updateCurveState();
        if (settled) {
            curveUndoPushed = false;
            render();
        } else {
            // 拖动中：降采样底图 + 同一条管线，每帧都能看到画面跟着变
            renderLive();
        }
    }

    /** 曲线状态行：当前通道 · 控制点数 · 还是不是恒等。 */
    private void updateCurveState() {
        if (curveState == null) return;
        try {
            LayerState L = cur();
            int n = 0;
            if (curveView != null) {
                float[] pp = curveView.points(activeCurveChannel);
                n = (pp == null) ? 0 : pp.length / 2;
            }
            boolean id = curvesIdentity(L.curves);
            curveState.setTextColor(id ? M3.ON_SURFACE_VARIANT : M3.OK);
            curveState.setText(String.format(Locale.US, "%s · %d 个控制点 · %s",
                    CH_CURVE_NAMES[Math.max(0, Math.min(3, activeCurveChannel))], n,
                    id ? "恒等（画面不变）" : "已调整"));
        } catch (Throwable ignored) { }
    }

    /** 由控制点派生 4×256 LUT（控制点为 null 的通道按恒等处理）。 */
    static int[][] deriveCurves(float[][] pts) {
        if (pts == null) return null;
        int[][] out = new int[4][];
        for (int i = 0; i < 4; i++) {
            out[i] = (pts[i] == null) ? CurveLut.identityLut() : CurveLut.build(pts[i]);
        }
        return out;
    }

    /** 四通道曲线是否都还是恒等（没改过画面）。 */
    private static boolean curvesIdentity(int[][] curves) {
        if (curves == null) return true;
        for (int i = 0; i < curves.length; i++) {
            if (!CurveLut.isIdentity(curves[i])) return false;
        }
        return true;
    }

    private void applyBuiltinLook(int id) {
        pushUndo();
        LayerState L = cur();
        if (id == 1) { L.exposure = 4; L.contrast = 6; L.vibrance = 12; L.saturation = 4; }
        else if (id == 2) { L.contrast = 18; L.highlights = -14; L.shadows = -8; L.vibrance = 16; }
        else if (id == 3) {
            L.contrast = 14; L.temperature = -8;
            L.hsl[1][1] = 18; L.hsl[4][0] = -14; L.hsl[5][0] = -18; L.hsl[5][1] = 20;
        } else if (id == 4) { L.saturation = -100; L.contrast = 22; L.shadows = -10; L.highlights = 8; }
        else if (id == 5) { L.exposure = 12; L.contrast = -10; L.shadows = 22; L.temperature = -6; L.vibrance = 10; }
        rebuildTabPanel();
        render();
    }

    private void load() {
        showLoadingState();
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    File srcFile = new File(path);
                    boolean raw=path.toLowerCase(Locale.US).endsWith(".rw2");
                    com.fish.lumixhdr.Rw2Exif meta=raw?com.fish.lumixhdr.Rw2Exif.read(srcFile):null;
                    Bitmap b = raw ? com.fish.lumixhdr.EmbeddedJpeg.extractBitmap(srcFile,meta==null?1:meta.orientation,1600)
                            : BeautyPage.decodeUpright(srcFile,1600);
                    if(bracket!=null) {if(b!=null)b.recycle(); b=bracket.render(true);}
                    if (b == null) throw new Exception("解码失败");
                    src = b;
                    for (LayerState ls : doc.layers) {
                        if (ls.lutObj == null && ls.lutPath != null && !ls.lutPath.isEmpty()) {
                            File lf = new File(ls.lutPath);
                            if (lf.exists()) ls.lutObj = LutData.loadFile(lf);
                        }
                    }
                    ui.post(new Runnable() {
                        @Override public void run() { render(); }
                    });
                } catch (Throwable t) {
                    final String err = String.valueOf(t);
                    ui.post(new Runnable() {
                        @Override public void run() { showErrorState(err); }
                    });
                }
            }
        }, "editor-load").start();
    }

    private void render() { requestRender(false); }

    /**
     * 曲线拖动时的快速预览：走降采样底图，松手后再补一帧全分辨率。
     */
    private void renderLive() { requestRender(true); }

    /**
     * 预览渲染（单任务排队 + 只补最后一帧）。
     *
     * @param live true = 快速预览（降采样底图，同一条管线，只是分辨率低）；
     *              false = 全预览分辨率
     */
    private void requestRender(boolean live) {
        if (src == null) return;
        // ★ 单任务排队 + 只补最后一帧（对齐 BeautyPage 的 previewBusy/previewPending）。
        //   旧实现是每次滑块变化就 new Thread() 全量重算 1600px：拖动时一秒能触发几十次，
        //   几十个线程同时抢 CPU，每个都算完再被 gen 丢弃 —— 表现就是「拖了没反应、
        //   松手后半天才跳一下」，跟人像精修的跟手感差一个量级。
        //   现在同一时刻只有一个渲染线程在跑，中途的变化只记一个 pending，
        //   跑完立刻用「最新参数」补一帧，绝不会积压。
        if (renderBusy) {
            renderPending = true;
            // 全分辨率的请求优先：快速预览不能把它顶掉
            if (!live) renderPendingFull = true;
            return;
        }
        renderBusy = true;
        final int g = ++gen;
        final DocState snap = doc.copy();
        if (maskDirty && cur().brushMask != null) snap.layers.get(doc.activeLayer).brushMask = cur().brushMask.clone();
        // ★ 红遮罩只在「蒙版」标签页显示：切到其他标签后即使图层仍带蒙版，也不再画红覆盖
        final boolean maskVis = showMaskOverlay && currentTab == 3 && sampleMode == 0;
        final boolean markClips = clipping && !maskVis && sampleMode == 0;
        final boolean fast = live;
        // 蒙版页拖动（定位 / 改大小 / 涂抹）对帧率最敏感：实时帧再降一档分辨率，优先跟手
        final int liveMax = (currentTab == 3) ? MASK_LIVE_MAX : LIVE_MAX;
        new Thread(new Runnable() {
            @Override public void run() {
                Bitmap out = null;
                try {
                    if (fast) {
                        Bitmap base = liveBase(snap, liveMax);
                        out = (base == null) ? null : renderPixels(base, snap, maskVis);
                    } else {
                        out = renderDocument(src, snap, maskVis);
                        if (!maskVis && !snap.portrait.isEmpty()) {
                            Bitmap retouched=com.fish.BeautyEngine.renderPortrait(a,new File(path),out,snap.portrait);
                            if(retouched!=out)out.recycle();out=retouched;
                        }
                    }
                } catch (Throwable t) {
                    if(out!=null)out.recycle(); out=null;
                    Diag.log("editor", "预览渲染失败：" + t);
                }
                // 直方图只在精确帧（松手后的全分辨率）更新：拖动中的实时帧每帧重算一遍会抢 CPU
                if (histogram != null && out != null && !fast) histogram.updateFrom(out);
                if (markClips && out != null) markClipping(out);
                final Bitmap fo = out;
                ui.post(new Runnable() {
                    @Override public void run() {
                        renderBusy = false;
                        // 页面已被关掉：结果直接丢弃，别再去碰已经不存在的 View
                        if (root.getParent() == null) {
                            if (fo != null) fo.recycle();
                            return;
                        }
                        if (g != gen) {
                            if (fo != null) fo.recycle();
                        } else if (fo == null) {
                            // 渲染抛异常（内存不足等）：遮罩必须撤掉。它是 clickable 的，
                            // 留着会把整块 stage 盖住，用户再也点不动、也涂不了蒙版，状态条也一直藏着。
                            hideStateOverlay();
                            if (status != null) {
                                status.setTextColor(M3.ERROR);
                                status.setText("预览渲染失败 · 调整参数后将自动重试");
                            }
                        } else {
                            lastRendered = fo;
                            hideStateOverlay();
                            if (!showOriginal) preview.setImageBitmapKeepZoom(fo);
                            updateStatusText();
                        }
                        if (renderPending) {
                            renderPending = false;
                            boolean full = renderPendingFull;
                            renderPendingFull = false;
                            requestRender(!full);
                        }
                    }
                });
            }
        }, "editor-render").start();
    }

    /**
     * 实时预览用的底图：降采样 + 已套几何（带缓存）。
     *
     * <p>曲线拖动时每一帧都要重画。拿全分辨率（1600px）整条管线每帧跑一遍太重，
     * 表现就是「拖着不动」；这里用降采样底图跑<b>同一条管线</b>（数学完全一致，
     * 只是分辨率低），松手后再补一帧全分辨率的精确结果。</p>
     */
    private Bitmap liveBase(DocState d, int liveMax) {
        if (src == null) return null;
        // ★ 缓存键必须把反挤压与降采样上限算进去：不加的话改倍率/切标签时预览不会刷新。
        int key = d.rotate90 * 1000003 + d.straighten * 10007
                + (d.flipH ? 3 : 0) + (d.flipV ? 5 : 0) + d.cropAspect * 17
                + java.util.Arrays.hashCode(new float[]{d.left,d.top,d.right,d.bottom})
                + Math.round(d.anamorphic * 100f) * 1009
                + (d.anamorphicVertical ? 7 : 0) + liveMax * 31;
        if (liveGeo != null && liveGeoKey == key && liveGeoSrc == src && !liveGeo.isRecycled()) {
            return liveGeo;
        }
        Bitmap small = src;
        int mw = src.getWidth(), mh = src.getHeight();
        int m = Math.max(mw, mh);
        if (m > liveMax) {
            float sc = liveMax / (float) m;
            small = Bitmap.createScaledBitmap(src,
                    Math.max(1, Math.round(mw * sc)), Math.max(1, Math.round(mh * sc)), true);
        }
        Bitmap geo = applyGeometry(small, d);
        // ★ small 可能就是 src 本身（小图不降采样）：只有自己 new 出来的才回收，
        //   否则会把原图 recycle 掉（反挤压一定会让 geo != small）。
        if (geo != small && small != src) small.recycle();
        // ★ 缓存里那张可能就是 src 本身（小图 + 几何全空时 applyGeometry 原样返回）：
        //   这时候绝不能回收，否则下一次改几何就把原图毁掉。
        if (liveGeo != null && liveGeo != src) {
            try { liveGeo.recycle(); } catch (Throwable ignored) { }
        }
        liveGeo = geo;
        liveGeoSrc = src;
        liveGeoKey = key;
        return liveGeo;
    }

    /** 已经套好几何的位图 → 跑完整调整管线（图层 / 曲线 / LUT / 蒙版）。 */
    private static Bitmap renderPixels(Bitmap geo, DocState d, boolean showMaskOverlay) {
        int w = geo.getWidth(), h = geo.getHeight();
        int[] px = new int[w * h];
        geo.getPixels(px, 0, w, 0, 0, w, h);

        processBand(px, w, h, h, 0, d, showMaskOverlay);
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        return out;
    }

    private static Bitmap renderDocument(Bitmap baseBmp, DocState d, boolean showMaskOverlay) {
        Bitmap geo = applyGeometry(baseBmp, d);
        Bitmap out = renderPixels(geo, d, showMaskOverlay);
        if (geo != baseBmp) geo.recycle();
        return out;
    }

    private void freeCrop(){
        if(src==null)return;
        DocState base=doc.copy(); base.cropAspect=0;
        Bitmap image=applyGeometry(src,base);
        CropBoard board=new CropBoard(a,image,doc.left,doc.top,doc.right,doc.bottom);
        UiDialog.custom(a,"自由裁剪",board,"应用",() -> {
            pushUndo();doc.left=board.rect.left;doc.top=board.rect.top;
            doc.right=board.rect.right;doc.bottom=board.rect.bottom;doc.cropAspect=8;
            rebuildTabPanel();render();
        },"取消",null);
    }

    private static Bitmap applyGeometry(Bitmap src, DocState d) {
        // ★ 反挤压排在几何链最前：它还原的是「镜头压扁的那一维」，属于拍摄帧自身的属性，
        //   旋转 / 翻转 / 拉直 / 裁剪都在还原后的画面上继续做。
        Bitmap base = applyDeSqueeze(src, d);
        int baseWidth=base.getWidth(),baseHeight=base.getHeight();
        Matrix m = new Matrix();
        int deg = d.rotate90 * 90 + d.straighten;
        if (deg != 0) m.postRotate(deg);
        if (d.flipH || d.flipV) m.postScale(d.flipH ? -1f : 1f, d.flipV ? -1f : 1f);
        Bitmap rot = (deg != 0 || d.flipH || d.flipV)
                ? Bitmap.createBitmap(base, 0, 0, base.getWidth(), base.getHeight(), m, true)
                : base;
        // rot 已经独立于 base：base 是自己 new 出来的就回收（src 是调用方的图，永不动）
        if (rot != base && base != src) {
            try { base.recycle(); } catch (Throwable ignored) { }
        }
        if (d.straighten!=0) {
            double angle=Math.toRadians(Math.abs(d.straighten));
            int ow=(d.rotate90&1)==0?baseWidth:baseHeight, oh=(d.rotate90&1)==0?baseHeight:baseWidth;
            double scale=1/(Math.cos(angle)+Math.max(ow/(double)oh,oh/(double)ow)*Math.sin(angle));
            int iw=Math.max(1,(int)(ow*scale)-2),ih=Math.max(1,(int)(oh*scale)-2);
            Bitmap safe=Bitmap.createBitmap(rot,(rot.getWidth()-iw)/2,(rot.getHeight()-ih)/2,iw,ih);
            if(safe!=rot && rot!=src)rot.recycle();rot=safe;
        }
        if (d.cropAspect == 0) return rot;
        if(d.cropAspect==8) {
            int l=Math.min(rot.getWidth()-1,Math.round(d.left*rot.getWidth())),t=Math.min(rot.getHeight()-1,Math.round(d.top*rot.getHeight()));
            int width=Math.max(1,Math.round(d.right*rot.getWidth())-l),height=Math.max(1,Math.round(d.bottom*rot.getHeight())-t);
            Bitmap cut=Bitmap.createBitmap(rot,l,t,width,height);
            if(rot!=src && cut!=rot)rot.recycle();return cut;
        }
        float target = d.cropAspect == 1 ? 1f : d.cropAspect == 2 ? 1.5f
                : d.cropAspect == 3 ? (4f / 3f) : (16f / 9f);
        int rw = rot.getWidth(), rh = rot.getHeight();
        if (rh > rw && d.cropAspect!=5 && d.cropAspect!=6) target = 1f / target;
        if (d.cropAspect==5)target=.8f;else if(d.cropAspect==6)target=9f/16f;else if(d.cropAspect==7)target=2.39f;
        float cur = rw / (float) rh;
        int cw = rw, ch = rh;
        if (cur > target) cw = Math.max(1, Math.round(rh * target));
        else ch = Math.max(1, Math.round(rw / target));
        int x0 = (rw - cw) / 2, y0 = (rh - ch) / 2;
        Bitmap cropped = Bitmap.createBitmap(rot, x0, y0, cw, ch);
        if (rot != src && rot != cropped) {
            try { rot.recycle(); } catch (Throwable ignored) { }
        }
        return cropped;
    }

    /**
     * 反挤压：把镜头压扁的那一维按倍率拉回来（水平拉宽 / 垂直拉高）。
     *
     * <p>非破坏性：只新建一张缩放后的位图，原图一个像素都不动。长边 / 像素超限时
     * 等比缩到上限（不静默丢精度，也就不会直接 OOM）。倍率 1.00（关闭）时原样返回，
     * 像素完全不变。</p>
     */
    private static Bitmap applyDeSqueeze(Bitmap src, DocState d) {
        if (src == null) return null;
        if (Anamorphic.isOff(d.anamorphic)) return src;   // 关闭 = 完全 no-op
        int w = src.getWidth(), h = src.getHeight();
        int[] t = Anamorphic.targetSize(w, h, d.anamorphic, d.anamorphicVertical);
        if (t[0] == w && t[1] == h) return src;
        return Bitmap.createScaledBitmap(src, t[0], t[1], true);
    }

    private static int blurRadius(LayerState l) {
        return l.smooth > 0 || l.skin != 0 || l.glow > 0 || l.hdr > 0 || l.clarity != 0 || l.dehaze != 0 ? 6 : 0;
    }

    private static boolean needsFine(LayerState l) {
        return l.texture != 0 || l.sharpen != 0 || l.denoise != 0 || l.colorNoise != 0;
    }

    private static void processBand(int[] px, int w, int rows, int h, int top, DocState d, boolean overlay) {
        for (int li = 0; li < d.layers.size(); li++) {
            LayerState l = d.layers.get(li);
            if (!l.enabled) continue;
            int radius = blurRadius(l);
            int[] soft = radius > 0 ? boxBlur(px, w, rows, radius) : null;
            int[] fine = needsFine(l) ? boxBlur(px, w, rows, 1) : null;
            applyLayer(px, w, rows, h, top, l, overlay && li == d.activeLayer, soft, fine);
        }
    }

    private static float blend(float src, float dst, int mode) {
        if (mode == 1) return src * dst;
        if (mode == 2) return 1 - (1-src)*(1-dst);
        if (mode == 3) return src < .5f ? 2*src*dst : 1 - 2*(1-src)*(1-dst);
        return dst;
    }

    private static void applyLayer(int[] px, int w, int rows, int h, int top, LayerState L,
                                   boolean drawOverlay, int[] blur, int[] fine) {
        float ev = (float) Math.pow(2.0, L.exposure / 100.0);
        float c = 1f + L.contrast / 100f;
        float hi = L.highlights / 100f;
        float sh = L.shadows / 100f;
        float tw = L.temperature / 100f;
        float tn = L.tint / 100f;
        float vib = L.vibrance / 100f;
        float sat = 1f + L.saturation / 100f;
        float maskEvF = (float) Math.pow(2.0, L.maskEv / 100.0);

        boolean hasHsl = false;
        for (int i = 0; i < 8; i++) {
            if (L.hsl[i][0] != 0 || L.hsl[i][1] != 0 || L.hsl[i][2] != 0) { hasHsl = true; break; }
        }
        int[] cM = L.curves != null ? L.curves[0] : null;
        int[] cR = L.curves != null ? L.curves[1] : null;
        int[] cG = L.curves != null ? L.curves[2] : null;
        int[] cB = L.curves != null ? L.curves[3] : null;

        float rad = Math.max(0.06f, L.maskRadius / 100f) * Math.min(w, h) * 0.75f;
        float feather = Math.max(0.03f, L.maskFeather / 100f);
        double ang = Math.toRadians(L.maskAngle);
        float cosA = (float) Math.cos(ang), sinA = (float) Math.sin(ang);
        float[] hsv = new float[3];
        // 红遮罩预览：逐像素记下蒙版值，用来描出 50% 边界线（圆环 / 渐变分界 / 涂抹边缘）
        float[] prevRowMask = drawOverlay ? new float[w] : null;

        final float[] mapped = new float[3];
        final boolean wheel=GradeZones.active(L.wheels);
        for (int row = 0; row < rows; row++) {
            int y = top + row;
            float ny = y / (float) Math.max(1, h - 1);
            float prevXMask = 0f;
            for (int x = 0; x < w; x++) {
                int idx = row * w + x;
                int argb = px[idx];
                float r0 = ((argb >> 16) & 0xff) / 255f;
                float g0 = ((argb >> 8) & 0xff) / 255f;
                float b0 = (argb & 0xff) / 255f;

                float mask = 1f;
                if (L.maskMode == 1) {
                    float dx = (x - L.maskCx * w) / rad;
                    float dy = (y - L.maskCy * h) / rad;
                    float d = (float) Math.sqrt(dx * dx + dy * dy);
                    mask = 1f - smoothstep(1f - feather, 1f + feather * 0.4f, d);
                } else if (L.maskMode == 2) {
                    float nx = x / (float) Math.max(1, w - 1);
                    float proj = (nx - L.maskCx) * cosA + (ny - L.maskCy) * sinA;
                    mask = 1f - smoothstep(-feather * 0.5f, feather * 0.5f, proj);
                } else if (L.maskMode == 3) {
                    mask = StudioMask.sample(L.brushMask, x / (float) Math.max(1, w - 1), ny);
                }
                if (L.maskMode != 0 && L.inverted) mask = 1f - mask;
                if (mask <= 0.001f && !drawOverlay) continue;

                float br = 0f, bg = 0f, bb = 0f, bl = 0f;
                if (blur != null) {
                    int bp = blur[idx];
                    br = ((bp >> 16) & 0xff) / 255f;
                    bg = ((bp >> 8) & 0xff) / 255f;
                    bb = (bp & 0xff) / 255f;
                }

                float r = r0 * ev, gg = g0 * ev, b = b0 * ev;
                if (blur != null) {
                    float skin = skinWeight(r0, g0, b0);
                    if (L.smooth > 0 && skin > 0f) {
                        float wgt = (L.smooth / 100f) * skin * 0.85f;
                        r = r * (1f - wgt) + br * ev * wgt;
                        gg = gg * (1f - wgt) + bg * ev * wgt;
                        b = b * (1f - wgt) + bb * ev * wgt;
                    }
                    if (L.skin != 0 && skin > 0f) {
                        float amt = (L.skin / 100f) * skin * 0.45f;
                        r += amt * 0.09f; gg += amt * 0.05f; b += amt * 0.02f;
                    }
                    if (L.glow > 0 && skin > 0f) {
                        float gAmt = (L.glow / 100f) * skin * 0.10f;
                        r += gAmt; gg += gAmt * 0.25f;
                    }
                }
                if (L.maskMode > 0 && L.maskEv != 0) {
                    r *= maskEvF; gg *= maskEvF; b *= maskEvF;
                }
                float lum = 0.299f * r + 0.587f * gg + 0.114f * b;
                if (blur != null && (L.hdr > 0 || L.clarity != 0)) {
                    bl = 0.299f * br + 0.587f * bg + 0.114f * bb;
                    float detail = lum - bl * ev;
                    if (L.hdr > 0) {
                        float amt = (L.hdr / 100f) * 1.35f;
                        r += detail * amt; gg += detail * amt; b += detail * amt;
                    }
                    if (L.clarity != 0) {
                        float amt = (L.clarity / 100f) * 0.8f;
                        r += detail * amt; gg += detail * amt; b += detail * amt;
                    }
                }
                if (fine != null) {
                    int q = fine[idx];
                    float dr = r0 - ((q >> 16)&255)/255f, dg = g0 - ((q >> 8)&255)/255f, db = b0 - (q&255)/255f;
                    float residual = .299f*dr+.587f*dg+.114f*db;
                    float edge = smoothstep(.012f, .11f, Math.abs(residual));
                    float detail = (L.texture*.012f*(1-edge) + L.sharpen*.014f*edge - L.denoise*.01f*(1-edge)) * residual;
                    float chroma = L.colorNoise*.01f*(1-edge);
                    r += (detail - (dr-residual)*chroma)*ev;
                    gg += (detail - (dg-residual)*chroma)*ev;
                    b += (detail - (db-residual)*chroma)*ev;
                }
                if (L.dehaze != 0) {
                    float haze = Math.min(br, Math.min(bg, bb));
                    float k = L.dehaze * .006f * clamp01(haze);
                    r = (r-k)/(1-k); gg = (gg-k)/(1-k); b = (b-k)/(1-k);
                }
                if (L.whites != 0 || L.blacks != 0) {
                    float zone = clamp01(lum);
                    float delta = .0025f * (L.whites * zone * zone + L.blacks * (1-zone)*(1-zone));
                    r += delta; gg += delta; b += delta;
                }
                if (sh != 0f) {
                    float sw = (1f - lum) * (1f - lum);
                    float gain = 1f + sh * 0.65f * sw;
                    r *= gain; gg *= gain; b *= gain;
                }
                if (hi != 0f) {
                    float hw = lum * lum;
                    float delta = hi * 0.45f * hw;
                    r += delta; gg += delta; b += delta;
                }
                r = (r - 0.5f) * c + 0.5f;
                gg = (gg - 0.5f) * c + 0.5f;
                b = (b - 0.5f) * c + 0.5f;

                r += tw * 0.12f; b -= tw * 0.12f;
                gg += tn * 0.08f; r -= tn * 0.04f; b -= tn * 0.04f;

                lum = 0.299f * r + 0.587f * gg + 0.114f * b;
                float maxCh = Math.max(r, Math.max(gg, b));
                float minCh = Math.min(r, Math.min(gg, b));
                float curSat = maxCh - minCh;
                float effSat = sat + vib * (1f - Math.min(1f, curSat * 1.5f));
                r = lum + (r - lum) * effSat;
                gg = lum + (gg - lum) * effSat;
                b = lum + (b - lum) * effSat;

                if (hasHsl) {
                    Color.RGBToHSV(clamp255(r), clamp255(gg), clamp255(b), hsv);
                    float hue = hsv[0], s = hsv[1], v = hsv[2];
                    float dH = 0f, dS = 0f, dV = 0f;
                    for (int bi = 0; bi < 8; bi++) {
                        float diff = Math.abs(hue - HSL_CENTERS[bi]);
                        if (diff > 180f) diff = 360f - diff;
                        float wgt = Math.max(0f, 1f - diff / 42f);
                        if (wgt > 0f) {
                            dH += wgt * (L.hsl[bi][0] * 0.30f);
                            dS += wgt * (L.hsl[bi][1] / 100f);
                            dV += wgt * (L.hsl[bi][2] / 140f);
                        }
                    }
                    hsv[0] = (hue + dH + 360f) % 360f;
                    hsv[1] = Math.max(0f, Math.min(1f, s * (1f + dS)));
                    hsv[2] = Math.max(0f, Math.min(1f, v + dV * s));
                    int rgb = Color.HSVToColor(hsv);
                    r = ((rgb >> 16) & 0xff) / 255f;
                    gg = ((rgb >> 8) & 0xff) / 255f;
                    b = (rgb & 0xff) / 255f;
                }

                if (cM != null) {
                    r = cM[clamp255(r)] / 255f;
                    gg = cM[clamp255(gg)] / 255f;
                    b = cM[clamp255(b)] / 255f;
                }
                if (cR != null) r = cR[clamp255(r)] / 255f;
                if (cG != null) gg = cG[clamp255(gg)] / 255f;
                if (cB != null) b = cB[clamp255(b)] / 255f;

                if(wheel){mapped[0]=r;mapped[1]=gg;mapped[2]=b;GradeZones.wheels(mapped,L.wheels);r=mapped[0];gg=mapped[1];b=mapped[2];}
                if (L.lutObj != null && L.lutStrength > 0) {
                    L.lutObj.mapInto(r, gg, b, mapped);
                    float t = L.lutStrength * .01f;
                    r += (mapped[0]-r)*t; gg += (mapped[1]-gg)*t; b += (mapped[2]-b)*t;
                }
                float amount = mask * L.opacity * .01f;
                r = r0 + (blend(r0,r,L.blend)-r0) * amount;
                gg = g0 + (blend(g0,gg,L.blend)-g0) * amount;
                b = b0 + (blend(b0,b,L.blend)-b0) * amount;

                if (drawOverlay && L.maskMode > 0) {
                    boolean edge = false;
                    if (x > 0 && ((mask > 0.5f) != (prevXMask > 0.5f))) edge = true;
                    if (y > 0 && ((mask > 0.5f) != (prevRowMask[x] > 0.5f))) edge = true;
                    prevRowMask[x] = mask;
                    prevXMask = mask;
                    if (edge) {
                        // 边界亮线：径向是圆环、线性是分界线、画笔是涂抹边缘
                        r = 1f; gg = 0.92f; b = 0.92f;
                    } else if (mask > 0.02f) {
                        // 轻一点的红遮罩，能看清范围也不把画面盖死
                        float a = mask * 0.26f;
                        r = r * (1f - a) + 1f * a;
                        gg = gg * (1f - a) + 0.15f * a;
                        b = b * (1f - a) + 0.15f * a;
                    }
                }
                px[idx] = 0xFF000000 | (clamp255(r) << 16) | (clamp255(gg) << 8) | clamp255(b);
            }
        }
    }

    private static float skinWeight(float r, float g, float b) {
        if (r < 0.22f || r > 0.98f) return 0f;
        if (r < g * 1.03f || g < b * 0.82f) return 0f;
        float warm = Math.min(1f, (r - b) * 3.2f);
        float bright = Math.min(1f, (r + g + b) / 1.8f);
        return Math.max(0f, Math.min(1f, warm * 0.75f + bright * 0.25f));
    }

    /** 单次可分离盒式模糊，用于磨皮/局部对比。 */
    private static int[] boxBlur(int[] src, int w, int h, int radius) {
        int[] tmp = new int[src.length];
        int[] out = new int[src.length];
        int div = radius * 2 + 1;
        for (int y = 0; y < h; y++) {
            int rs = 0, gs = 0, bs = 0;
            int row = y * w;
            for (int x = -radius; x <= radius; x++) {
                int c = src[row + Math.max(0, Math.min(w - 1, x))];
                rs += (c >> 16) & 0xff; gs += (c >> 8) & 0xff; bs += c & 0xff;
            }
            for (int x = 0; x < w; x++) {
                tmp[row + x] = 0xFF000000 | ((rs / div) << 16) | ((gs / div) << 8) | (bs / div);
                int add = src[row + Math.min(w - 1, x + radius + 1)];
                int sub = src[row + Math.max(0, x - radius)];
                rs += ((add >> 16) & 0xff) - ((sub >> 16) & 0xff);
                gs += ((add >> 8) & 0xff) - ((sub >> 8) & 0xff);
                bs += (add & 0xff) - (sub & 0xff);
            }
        }
        for (int x = 0; x < w; x++) {
            int rs = 0, gs = 0, bs = 0;
            for (int y = -radius; y <= radius; y++) {
                int c = tmp[Math.max(0, Math.min(h - 1, y)) * w + x];
                rs += (c >> 16) & 0xff; gs += (c >> 8) & 0xff; bs += c & 0xff;
            }
            for (int y = 0; y < h; y++) {
                out[y * w + x] = 0xFF000000 | ((rs / div) << 16) | ((gs / div) << 8) | (bs / div);
                int add = tmp[Math.min(h - 1, y + radius + 1) * w + x];
                int sub = tmp[Math.max(0, y - radius) * w + x];
                rs += ((add >> 16) & 0xff) - ((sub >> 16) & 0xff);
                gs += ((add >> 8) & 0xff) - ((sub >> 8) & 0xff);
                bs += (add & 0xff) - (sub & 0xff);
            }
        }
        return out;
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = Math.max(0f, Math.min(1f, (x - e0) / Math.max(1e-5f, e1 - e0)));
        return t * t * (3f - 2f * t);
    }

    private static int clamp255(float v) {
        int n = Math.round(v * 255f);
        return n < 0 ? 0 : (n > 255 ? 255 : n);
    }

    // ---------------- LUT 库 & 无损预设 ----------------

    private File lutStoreDir() {
        File d = new File(a.getFilesDir(), "luts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private void pickLut() {
        LutMeta.pick(a, new LutMeta.OnPicked() {
            @Override public void onPicked(int type, String space) {
                pendingLutType = type;
                pendingLutSpace = space;
                pickLutFile();
            }
        });
    }

    private void pickLutFile() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            a.startActivityForResult(i, REQ_LUT);
        } catch (Throwable t) { toast("打开文件选择器失败：" + t); }
    }

    private void importLutUri(Uri uri) {
        try {
            String rawName = uri.getLastPathSegment();
            if (rawName == null) rawName = "lut_" + System.currentTimeMillis() + ".cube";
            int slash = rawName.lastIndexOf('/');
            if (slash >= 0) rawName = rawName.substring(slash + 1);
            int colon = rawName.lastIndexOf(':');
            if (colon >= 0) rawName = rawName.substring(colon + 1);
            File dest = new File(lutStoreDir(), rawName);
            InputStream is = a.getContentResolver().openInputStream(uri);
            FileOutputStream fos = new FileOutputStream(dest);
            byte[] buf = new byte[16384];
            int n;
            while (is != null && (n = is.read(buf)) > 0) fos.write(buf, 0, n);
            if (is != null) is.close();
            fos.close();
            LutData ld = LutData.loadFile(dest);
            if (ld == null) {
                dest.delete();
                toast("无法解析 LUT（支持 3D/1D .cube、.3dl 或 Hald PNG）");
                return;
            }
            LutMeta.put(a, dest.getName(), pendingLutType, pendingLutSpace);
            pushUndo();
            LayerState L = cur();
            L.lutObj = ld;
            L.lutName = dest.getName();
            L.lutPath = dest.getAbsolutePath();
            rebuildTabPanel();
            render();
            String tag = LutMeta.shortLabel(new LutMeta.Meta(pendingLutType, pendingLutSpace));
            toast("已导入并套用 LUT：" + dest.getName() + "（" + tag + "）");
        } catch (Throwable t) { toast("LUT 读取失败：" + t); }
    }

    private void applyLutFile(File f) {
        try {
            LutData ld = LutData.loadFile(f);
            if (ld == null) { toast("LUT 解析失败"); return; }
            pushUndo();
            LayerState L = cur();
            L.lutObj = ld;
            L.lutName = f.getName();
            L.lutPath = f.getAbsolutePath();
            rebuildTabPanel();
            render();
        } catch (Throwable t) { toast("套用失败：" + t); }
    }

    private void promptSavePreset() {
        UiDialog.input(a, "保存无损预设", "输入预设名称，例如：复古胶片", "", new UiDialog.OnText() {
            @Override public void onText(String s) {
                String name = s == null ? "" : s.trim();
                if (name.isEmpty()) { toast("预设名称不能为空"); return; }
                try {
                    SharedPreferences sp = a.getSharedPreferences(PREF_PRESETS, Context.MODE_PRIVATE);
                    sp.edit().putString("p_" + name, serializeDoc(doc).toString()).apply();
                    toast("预设已保存：" + name);
                    rebuildTabPanel();
                } catch (Throwable t) { toast("保存预设失败：" + t); }
            }
        });
    }

    private List<String> listUserPresets() {
        List<String> out = new ArrayList<String>();
        SharedPreferences sp = a.getSharedPreferences(PREF_PRESETS, Context.MODE_PRIVATE);
        for (String k : sp.getAll().keySet()) {
            if (k.startsWith("p_")) out.add(k.substring(2));
        }
        return out;
    }

    private void loadUserPreset(String name) {
        try {
            SharedPreferences sp = a.getSharedPreferences(PREF_PRESETS, Context.MODE_PRIVATE);
            String raw = sp.getString("p_" + name, null);
            if (raw == null) return;
            pushUndo();
            doc = parseDoc(new JSONObject(raw));
            for (LayerState ls : doc.layers) {
                if (ls.lutPath != null && !ls.lutPath.isEmpty()) {
                    File lf = new File(ls.lutPath);
                    if (lf.exists()) ls.lutObj = LutData.loadFile(lf);
                }
            }
            rebuildTabPanel();
            render();
            toast("已套用预设：" + name);
        } catch (Throwable t) { toast("加载预设失败：" + t); }
    }

    private void deleteUserPreset(String name) {
        SharedPreferences sp = a.getSharedPreferences(PREF_PRESETS, Context.MODE_PRIVATE);
        sp.edit().remove("p_" + name).apply();
        toast("已删除预设：" + name);
    }

    private File sidecarFile() {
        if (bracket == null) return new File(path + ".lhx.json");
        File dir = bracket.reference.getParentFile();
        return new File(dir != null ? dir : new File(path).getParentFile(), ".darkroom-hdr-"+bracket.key+".lhx.json");
    }

    private void stampBracketRecipe() {
        if (bracket == null) return;
        try { doc.bracketRecipe=bracket.json(); }
        catch(Exception e) { badSidecar=true; toast("HDR 工程配方无法保存"); }
    }

    private boolean saveSidecarQuiet() {
        if (badSidecar) return false;
        stampBracketRecipe();
        if (badSidecar) return false;
        try {
            persistDoc(sidecarFile(), doc);
            return true;
        } catch (Exception ex) { toast("参数未保存，检查存储权限与空间"); return false; }
    }

    static synchronized void persistDoc(File file, DocState state) throws Exception {
        byte[] data = serializeDoc(state).toString().getBytes(StandardCharsets.UTF_8);
        if (data.length > 32 * 1024 * 1024) throw new java.io.IOException("编辑参数过大");
        android.util.AtomicFile store = new android.util.AtomicFile(file);
        FileOutputStream out = store.startWrite();
        try { out.write(data); out.getFD().sync(); store.finishWrite(out); }
        catch (Exception e) { store.failWrite(out); throw e; }
    }

    private void loadSidecarIfPresent() {
        if (bracket != null) {
            try {doc.bracketRecipe=bracket.json();}catch(Exception e){badSidecar=true;return;}
        }
        android.util.AtomicFile store = new android.util.AtomicFile(sidecarFile());
        try (FileInputStream in = store.openRead()) {
            long length = in.getChannel().size();
            if (length <= 0 || length > 32L * 1024 * 1024) throw new java.io.IOException();
            byte[] buf = new byte[(int)length];
            new java.io.DataInputStream(in).readFully(buf);
            DocState loaded=parseDoc(new JSONObject(new String(buf, StandardCharsets.UTF_8)));
            if(bracket!=null) {
                if(loaded.bracketRecipe.isEmpty()) loaded.bracketRecipe=bracket.json();
                com.fish.lumixhdr.HdrRecipe saved=com.fish.lumixhdr.HdrRecipe.fromJson(loaded.bracketRecipe);
                if(!saved.key.equals(bracket.key))throw new java.io.IOException("HDR 工程不匹配");
                bracket=saved;path=saved.reference.getAbsolutePath();
            } else if(!loaded.bracketRecipe.isEmpty()) {
                // 普通入口不会悄悄播放历史 HDR；仍由用户从「继续调色」恢复同一工程。
                loaded.bracketRecipe="";
            }
            doc = loaded;
        } catch (java.io.FileNotFoundException missing) {
            badSidecar = sidecarFile().exists();
        } catch (Exception ex) { badSidecar = true; }
        if (badSidecar) ui.post(() -> toast("原编辑记录无法读取，已保护旧记录不被覆盖"));
    }

    private static JSONObject serializeDoc(DocState d) throws Exception {
        JSONObject o = new JSONObject();
        o.put("rotate90", d.rotate90);
        o.put("straighten", d.straighten);
        o.put("flipH", d.flipH);
        o.put("flipV", d.flipV);
        o.put("cropAspect", d.cropAspect);
        o.put("anamorphic", (double) d.anamorphic);
        o.put("anamorphicVertical", d.anamorphicVertical);
        o.put("activeLayer", d.activeLayer);
        o.put("studio_version",2);o.put("portrait",d.portrait);
        if(d.bracketRecipe!=null && !d.bracketRecipe.isEmpty()) o.put("bracketRecipe",d.bracketRecipe);
        o.put("bounds",new JSONArray().put((double)d.left).put((double)d.top).put((double)d.right).put((double)d.bottom));
        JSONArray arr = new JSONArray();
        for (LayerState l : d.layers) {
            JSONObject lo = new JSONObject();
            lo.put("name", l.name);
            lo.put("enabled", l.enabled);
            lo.put("exposure", l.exposure);
            lo.put("contrast", l.contrast);
            lo.put("highlights", l.highlights);
            lo.put("shadows", l.shadows);
            lo.put("temperature", l.temperature);
            lo.put("tint", l.tint);
            lo.put("vibrance", l.vibrance);
            lo.put("saturation", l.saturation);
            lo.put("smooth", l.smooth);
            lo.put("skin", l.skin);
            lo.put("glow", l.glow);
            lo.put("hdr", l.hdr);
            lo.put("clarity", l.clarity);
            lo.put("maskMode", l.maskMode);
            if (l.brushMask != null) lo.put("brush1024", StudioMask.pack(l.brushMask));
            lo.put("invert", l.inverted); lo.put("opacity", l.opacity); lo.put("blend", l.blend);
            lo.put("lutStrength", l.lutStrength);
            lo.put("whites", l.whites); lo.put("blacks", l.blacks); lo.put("texture", l.texture);
            lo.put("sharpen", l.sharpen); lo.put("denoise", l.denoise); lo.put("colorNoise", l.colorNoise);
            lo.put("dehaze", l.dehaze);
            JSONArray wheels=new JSONArray();for(int[] xy:l.wheels)wheels.put(new JSONArray().put(xy[0]).put(xy[1]));lo.put("wheels",wheels);
            lo.put("maskEv", l.maskEv);
            lo.put("maskRadius", l.maskRadius);
            lo.put("maskFeather", l.maskFeather);
            lo.put("maskAngle", l.maskAngle);
            lo.put("maskCx", l.maskCx);
            lo.put("maskCy", l.maskCy);
            lo.put("lutPath", l.lutPath);
            lo.put("lutName", l.lutName);
            // 曲线控制点：以前根本没落盘，关掉再打开 / 换设备就没了
            JSONArray cp = new JSONArray();
            for (int i = 0; i < 4; i++) {
                JSONArray ch = new JSONArray();
                if (l.curvePts != null && l.curvePts[i] != null) {
                    for (float v : l.curvePts[i]) ch.put(v);
                }
                cp.put(ch);
            }
            lo.put("curvePts", cp);
            JSONArray hslArr = new JSONArray();
            for (int i = 0; i < 8; i++) {
                JSONArray band = new JSONArray();
                band.put(l.hsl[i][0]).put(l.hsl[i][1]).put(l.hsl[i][2]);
                hslArr.put(band);
            }
            lo.put("hsl", hslArr);
            arr.put(lo);
        }
        o.put("layers", arr);
        return o;
    }

    private static DocState parseDoc(JSONObject o) {
        DocState d = new DocState();
        d.rotate90 = o.optInt("rotate90", 0);
        d.straighten = o.optInt("straighten", 0);
        d.flipH = o.optBoolean("flipH", false);
        d.flipV = o.optBoolean("flipV", false);
        d.cropAspect = o.optInt("cropAspect", 0);
        // 旧侧车没有这两个字段 → 读回默认关闭（倍率 1.00、水平）
        d.anamorphic = Anamorphic.clampFactor((float) o.optDouble("anamorphic", 1.0));
        d.anamorphicVertical = o.optBoolean("anamorphicVertical", false);
        d.activeLayer = o.optInt("activeLayer", 0);
        d.portrait=o.optString("portrait","");
        d.bracketRecipe=o.optString("bracketRecipe","");
        JSONArray box=o.optJSONArray("bounds");
        if(box!=null && box.length()==4) {
            d.left=clamp01((float)box.optDouble(0,0)); d.top=clamp01((float)box.optDouble(1,0));
            d.right=clamp01((float)box.optDouble(2,1)); d.bottom=clamp01((float)box.optDouble(3,1));
            if(d.left>=d.right || d.top>=d.bottom) throw new IllegalArgumentException("裁切区域无效");
        }
        JSONArray arr = o.optJSONArray("layers");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject lo = arr.optJSONObject(i);
                if (lo == null) continue;
                LayerState l = new LayerState();
                l.name = lo.optString("name", "图层");
                l.enabled = lo.optBoolean("enabled", true);
                l.exposure = lo.optInt("exposure", 0);
                l.contrast = lo.optInt("contrast", 0);
                l.highlights = lo.optInt("highlights", 0);
                l.shadows = lo.optInt("shadows", 0);
                l.temperature = lo.optInt("temperature", 0);
                l.tint = lo.optInt("tint", 0);
                l.vibrance = lo.optInt("vibrance", 0);
                l.saturation = lo.optInt("saturation", 0);
                l.smooth = lo.optInt("smooth", 0);
                l.skin = lo.optInt("skin", 0);
                l.glow = lo.optInt("glow", 0);
                l.hdr = lo.optInt("hdr", 0);
                l.clarity = lo.optInt("clarity", 0);
                l.maskMode = lo.optInt("maskMode", 0);
                try { l.brushMask = StudioMask.unpack(lo.optString("brush1024", "")); }
                catch (java.io.IOException ex) { throw new IllegalArgumentException("蒙版损坏", ex); }
                l.inverted = lo.optBoolean("invert", false);
                l.opacity = Math.max(0, Math.min(100, lo.optInt("opacity", 100)));
                l.blend = Math.max(0, Math.min(3, lo.optInt("blend", 0)));
                l.lutStrength = Math.max(0, Math.min(100, lo.optInt("lutStrength", 100)));
                l.whites = lo.optInt("whites"); l.blacks = lo.optInt("blacks"); l.texture = lo.optInt("texture");
                l.sharpen = lo.optInt("sharpen"); l.denoise = lo.optInt("denoise");
                l.colorNoise = lo.optInt("colorNoise"); l.dehaze = lo.optInt("dehaze");
                JSONArray wheels=lo.optJSONArray("wheels");if(wheels!=null)for(int z=0;z<3;z++){JSONArray xy=wheels.optJSONArray(z);if(xy!=null){l.wheels[z][0]=xy.optInt(0);l.wheels[z][1]=xy.optInt(1);}}
                l.maskEv = lo.optInt("maskEv", 0);
                l.maskRadius = lo.optInt("maskRadius", 40);
                l.maskFeather = lo.optInt("maskFeather", 30);
                l.maskAngle = lo.optInt("maskAngle", 0);
                l.maskCx = (float) lo.optDouble("maskCx", 0.5);
                l.maskCy = (float) lo.optDouble("maskCy", 0.5);
                l.lutPath = lo.optString("lutPath", "");
                l.lutName = lo.optString("lutName", "");
                JSONArray cpArr = lo.optJSONArray("curvePts");
                if (cpArr != null) {
                    l.curvePts = new float[4][];
                    for (int ci = 0; ci < Math.min(4, cpArr.length()); ci++) {
                        JSONArray ch = cpArr.optJSONArray(ci);
                        if (ch == null || ch.length() < 4) continue;
                        float[] pp = new float[ch.length()];
                        for (int k = 0; k < ch.length(); k++) pp[k] = (float) ch.optDouble(k, 0.0);
                        l.curvePts[ci] = CurveLut.normalize(pp);
                    }
                    l.curves = deriveCurves(l.curvePts);
                }
                JSONArray hslArr = lo.optJSONArray("hsl");
                if (hslArr != null) {
                    for (int bi = 0; bi < Math.min(8, hslArr.length()); bi++) {
                        JSONArray band = hslArr.optJSONArray(bi);
                        if (band != null && band.length() >= 3) {
                            l.hsl[bi][0] = band.optInt(0);
                            l.hsl[bi][1] = band.optInt(1);
                            l.hsl[bi][2] = band.optInt(2);
                        }
                    }
                }
                d.layers.add(l);
            }
        }
        if (d.layers.isEmpty()) d.layers.add(new LayerState());
        return d;
    }

    private void save() {
        if (src == null || exportBusy) return;
        LinearLayout form = Ui.vbox(a);
        boolean rw2 = path.toLowerCase(Locale.US).endsWith(".rw2");
        form.addView(Ui.caption(a, rw2 ? "RW2 · 使用内嵌 JPEG，不是 RAW 显影" : "JPEG  ·  长边上限，不放大小图"));
        android.widget.EditText custom = new android.widget.EditText(a);
        custom.setHint("长边像素  256 – 16384"); custom.setTextColor(M3.ON_SURFACE);
        custom.setHintTextColor(M3.ON_SURFACE_VARIANT); custom.setSingleLine(true);
        custom.setInputType(android.text.InputType.TYPE_CLASS_NUMBER); custom.setVisibility(View.GONE);
        Ui.Segmented size = new Ui.Segmented(a,new String[]{"原尺寸","4096","2048","自定"},0,
                idx -> custom.setVisibility(idx==3 ? View.VISIBLE : View.GONE));
        form.addView(size.view, Ui.lpMargin(a,-1,-2,0,Ui.S2,0,Ui.S1)); form.addView(custom);
        Ui.Slider quality = new Ui.Slider(a,"JPEG 品质","%",60,100,1,95,null); form.addView(quality.view);
        Ui.SwitchRow exif = new Ui.SwitchRow(a,"保留拍摄参数","日期、机身、镜头和曝光，不含位置",false,null);
        if (!rw2) form.addView(exif.view);
        if (!Anamorphic.isOff(doc.anamorphic)) form.addView(Ui.caption(a,"反挤压开启时受内存安全尺寸限制"));
        ScrollView scroll = new ScrollView(a); scroll.addView(form);
        UiDialog.custom(a,"导出照片",scroll,"导出",() -> {
            int limit = new int[]{0,4096,2048,0}[size.selected()];
            if(size.selected()==3) {
                try { limit=Integer.parseInt(custom.getText().toString().trim()); } catch(NumberFormatException e) { limit=-1; }
                if(limit<256 || limit>16384) { toast("请输入 256 到 16384 的整数"); return; }
            }
            export(limit,quality.value(),!rw2 && exif.sw.isChecked());
        },"取消",null);
    }

    /** 覆盖带等于各层滤波半径之和。蒙版坐标始终相对于整张照片。 */
    private static Bitmap renderStrips(Bitmap geo, DocState snap) {
        int w=geo.getWidth(), h=geo.getHeight(), pad=0;
        for (LayerState l : snap.layers) if (l.enabled) pad+=Math.max(blurRadius(l), needsFine(l)?1:0);
        int rows=Math.max(16, Math.min(256, 1024*1024 / Math.max(1,w)));
        Bitmap out=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        try {
            for(int y=0;y<h;y+=rows) {
                int height=Math.min(rows,h-y), start=Math.max(0,y-pad), end=Math.min(h,y+height+pad);
                int[] block=new int[(end-start)*w];
                geo.getPixels(block,0,w,0,start,w,end-start);
                processBand(block,w,end-start,h,start,snap,false);
                out.setPixels(block,(y-start)*w,w,0,y,w,height);
            }
            return out;
        } catch (RuntimeException | Error failure) { out.recycle(); throw failure; }
    }

    private void export(final int limit, final int quality, final boolean exif) {
        if (exportBusy || src==null) return;
        exportBusy=true;
        final DocState snap=doc.copy();
        final boolean stored=saveSidecarQuiet();
        status.setTextColor(M3.WARN);
        status.setText("渲染中 · " + (limit==0?"原尺寸":limit+"px") + " · JPEG " + quality);
        new Thread(() -> {
            Bitmap full=null,geo=null,out=null;
            try {
                File file=new File(path);
                boolean raw=path.toLowerCase(Locale.US).endsWith(".rw2");
                if (bracket!=null) { full=bracket.render(false); }
                else if (raw) {
                    com.fish.lumixhdr.Rw2Exif meta=com.fish.lumixhdr.Rw2Exif.read(file);
                    full=com.fish.lumixhdr.EmbeddedJpeg.extractBitmap(file,meta==null ? 1:meta.orientation,0);
                } else {
                    BitmapFactory.Options info=new BitmapFactory.Options(); info.inJustDecodeBounds=true;
                    BitmapFactory.decodeFile(path,info);
                    full=BeautyPage.decodeUpright(file,0);
                    if (full!=null && (long)full.getWidth()*full.getHeight()!=(long)info.outWidth*info.outHeight)
                        throw new IllegalStateException("原图无法完整解码，未使用低清预览代替");
                }
                if(full==null) throw new IllegalStateException("无法读取原图");
                for (LayerState l : snap.layers) if(l.enabled && l.lutStrength>0 && l.lutObj==null && !l.lutPath.isEmpty())
                    throw new IllegalStateException("找不到 LUT：" + l.lutName);
                boolean limited=Anamorphic.exceedsLimit(full.getWidth(),full.getHeight(),snap.anamorphic,snap.anamorphicVertical);
                geo=applyGeometry(full,snap);
                if (geo!=full) full.recycle(); full=null;
                if (limit>0 && Math.max(geo.getWidth(),geo.getHeight())>limit) {
                    double factor=limit/(double)Math.max(geo.getWidth(),geo.getHeight());
                    Bitmap scaled=Bitmap.createScaledBitmap(geo,Math.max(1,(int)Math.round(geo.getWidth()*factor)),
                            Math.max(1,(int)Math.round(geo.getHeight()*factor)),true);
                    if (geo!=scaled) geo.recycle(); geo=scaled;
                }
                out=renderStrips(geo,snap); geo.recycle(); geo=null;
                if(!snap.portrait.isEmpty()) {
                    Bitmap retouched=com.fish.BeautyEngine.renderPortrait(a,file,out,snap.portrait);
                    if(out!=retouched)out.recycle();out=retouched;
                }
                File dir=new File(android.os.Environment.getExternalStorageDirectory(),"Pictures/LumixHub");
                if (!dir.isDirectory() && !dir.mkdirs()) throw new java.io.IOException("无法创建相册目录");
                String name="EDIT_"+new SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date())+".jpg";
                com.fish.lumixhdr.OutputStore.Written saved=com.fish.lumixhdr.OutputStore.writeJpeg(
                        a,out,dir.getAbsolutePath(),name,"edit:"+file.getName(),quality,exif?file:null);
                final String message=saved.name+" · "+out.getWidth()+" × "+out.getHeight()
                        +(limited?" · 反挤压已限尺寸":"")+(stored?"":" · 参数未保存");
                ui.post(() -> {
                    exportBusy=false; GalleryPage.refreshIfOpen(); MainActivity.refreshHome();
                    if(I==this){status.setTextColor(M3.OK); status.setText(message); toast("已导出 "+message);}
                });
            } catch (Throwable failure) {
                final String msg=failure instanceof OutOfMemoryError?"内存不足，请减小导出尺寸或关闭其他任务":failure.getMessage();
                ui.post(() -> { exportBusy=false; if (I==this) {status.setTextColor(M3.ERROR); status.setText("导出失败"); toast("导出失败："+msg);} });
            } finally {
                if (out!=null) out.recycle();
                if (geo!=null && !geo.isRecycled()) geo.recycle();
                if (full!=null && !full.isRecycled()) full.recycle();
            }
        },"studio-export").start();
    }

    private void close() {
        try {
            M3.clearRotatable(root);
            if (root.getParent() != null) ((ViewGroup) root.getParent()).removeView(root);
        } catch (Throwable ignored) { }
        I = null;
    }

    /** 提示统一走页内暗色提示条（替代系统 Toast）。 */
    private void toast(String s) { UiDialog.snack(a, s); }

    // ---------------- LUT 解析（3D/1D .cube + .3dl + Hald PNG） ----------------

    static final class LutData {
        int size;
        boolean is1D;
        float[] data;

        static LutData loadFile(File f) {
            try {
                String low = f.getName().toLowerCase(Locale.US);
                if (low.endsWith(".png") || low.endsWith(".jpg")) {
                    return parseHaldImage(f);
                }
                InputStream is = new FileInputStream(f);
                try { return parseTextLut(is); }
                finally { is.close(); }
            } catch (Throwable t) {
                return null;
            }
        }

        static LutData parseHaldImage(File f) {
            Bitmap bm = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (bm == null) return null;
            int w = bm.getWidth(), h = bm.getHeight();
            // 支持正方形 Hald（如 512x512 -> level 8 -> 64^3）或条形 3D LUT（如 1024x32 -> 32^3）
            if (w == h * h && h >= 16 && h <= 64) {
                int n = h;
                LutData l = new LutData();
                l.size = n;
                l.data = new float[n * n * n * 3];
                int[] px = new int[w * h];
                bm.getPixels(px, 0, w, 0, 0, w, h);
                bm.recycle();
                for (int bi = 0; bi < n; bi++) {
                    for (int gi = 0; gi < n; gi++) {
                        for (int ri = 0; ri < n; ri++) {
                            int c = px[gi * w + (bi * n + ri)];
                            int dst = ((bi * n + gi) * n + ri) * 3;
                            l.data[dst] = ((c >> 16) & 0xff) / 255f;
                            l.data[dst + 1] = ((c >> 8) & 0xff) / 255f;
                            l.data[dst + 2] = (c & 0xff) / 255f;
                        }
                    }
                }
                return l;
            }
            if (w == h) {
                int level = (int) Math.round(Math.pow(w, 1.0 / 3.0));
                if (level >= 4 && level * level * level == w) {
                    int n = level * level;
                    LutData l = new LutData();
                    l.size = n;
                    l.data = new float[n * n * n * 3];
                    int[] px = new int[w * h];
                    bm.getPixels(px, 0, w, 0, 0, w, h);
                    bm.recycle();
                    for (int i = 0; i < px.length && i < n * n * n; i++) {
                        int c = px[i];
                        l.data[i * 3] = ((c >> 16) & 0xff) / 255f;
                        l.data[i * 3 + 1] = ((c >> 8) & 0xff) / 255f;
                        l.data[i * 3 + 2] = (c & 0xff) / 255f;
                    }
                    return l;
                }
            }
            bm.recycle();
            return null;
        }

        static LutData parseTextLut(InputStream is) throws Exception {
            BufferedReader br = new BufferedReader(new InputStreamReader(is));
            String line;
            int n3 = 0, n1 = 0;
            float maxVal = 1f;
            List<float[]> vals = new ArrayList<float[]>();
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String up = line.toUpperCase(Locale.US);
                if (up.startsWith("LUT_3D_SIZE")) {
                    n3 = Integer.parseInt(line.split("\\s+")[1]);
                    continue;
                }
                if (up.startsWith("LUT_1D_SIZE")) {
                    n1 = Integer.parseInt(line.split("\\s+")[1]);
                    continue;
                }
                if (up.startsWith("DOMAIN_") || up.startsWith("TITLE") || up.startsWith("LUT_")) continue;
                String[] p = line.split("\\s+");
                if (p.length == 3) {
                    try {
                        float a = Float.parseFloat(p[0]);
                        float b = Float.parseFloat(p[1]);
                        float c = Float.parseFloat(p[2]);
                        if (a > maxVal) maxVal = a;
                        if (b > maxVal) maxVal = b;
                        if (c > maxVal) maxVal = c;
                        vals.add(new float[]{a, b, c});
                    } catch (Throwable ignored) { }
                }
            }
            // ★ 量化范围判定必须先于除法规一化。
            //   原来是 `maxVal > 2f ? (maxVal > 1024f ? 4095f : 1023f) : 1f`，
            //   于是 0~255 的整数 cube（大量第三方 LUT 都是这个格式）被判成 10bit，
            //   整体除以 1023 —— 亮度只剩 1/4，暗部全压成死黑，色阶断层惨不忍睹。
            //   这里按"最大可能位深"逐档匹配：1.0 / 8bit / 10bit / 12bit / 16bit。
            float norm = 1f;
            if (maxVal > 1.5f) {
                if (maxVal <= 255.5f) norm = 255f;
                else if (maxVal <= 1023.5f) norm = 1023f;
                else if (maxVal <= 4095.5f) norm = 4095f;
                else norm = 65535f;
            }
            Diag.log("lut", "cube 解析：3D=" + n3 + " 1D=" + n1 + " 条目=" + vals.size()
                    + " maxVal=" + maxVal + " → norm=" + norm);
            if (n1 >= 2 && vals.size() >= n1) {
                LutData l = new LutData();
                l.size = n1;
                l.is1D = true;
                l.data = new float[n1 * 3];
                for (int i = 0; i < n1; i++) {
                    l.data[i * 3] = vals.get(i)[0] / norm;
                    l.data[i * 3 + 1] = vals.get(i)[1] / norm;
                    l.data[i * 3 + 2] = vals.get(i)[2] / norm;
                }
                return l;
            }
            if (n3 == 0 && vals.size() >= 8) {
                int guess = (int) Math.round(Math.cbrt(vals.size()));
                if (guess * guess * guess == vals.size()) n3 = guess;
            }
            if (n3 >= 2 && vals.size() >= n3 * n3 * n3) {
                LutData l = new LutData();
                l.size = n3;
                l.data = new float[n3 * n3 * n3 * 3];
                int total = n3 * n3 * n3;
                for (int i = 0; i < total; i++) {
                    l.data[i * 3] = vals.get(i)[0] / norm;
                    l.data[i * 3 + 1] = vals.get(i)[1] / norm;
                    l.data[i * 3 + 2] = vals.get(i)[2] / norm;
                }
                return l;
            }
            return null;
        }

        float[] map(float r, float g, float b) {
            float[] rgb = new float[3];
            mapInto(r,g,b,rgb);
            return rgb;
        }

        void mapInto(float r, float g, float b, float[] rgb) {
            r = Math.max(0f, Math.min(1f, r));
            g = Math.max(0f, Math.min(1f, g));
            b = Math.max(0f, Math.min(1f, b));
            if (is1D) {
                int ri = Math.min(size - 1, Math.round(r * (size - 1)));
                int gi = Math.min(size - 1, Math.round(g * (size - 1)));
                int bi = Math.min(size - 1, Math.round(b * (size - 1)));
                rgb[0]=data[ri*3]; rgb[1]=data[gi*3+1]; rgb[2]=data[bi*3+2]; return;
            }
            final int n = size;
            float rf = r * (n - 1), gf = g * (n - 1), bf = b * (n - 1);
            int r0 = Math.min(n - 1, (int) rf);
            int g0 = Math.min(n - 1, (int) gf);
            int b0 = Math.min(n - 1, (int) bf);
            int r1 = Math.min(n - 1, r0 + 1);
            int g1 = Math.min(n - 1, g0 + 1);
            int b1 = Math.min(n - 1, b0 + 1);
            float dr = rf - r0, dg = gf - g0, db = bf - b0;
            for (int ch=0; ch<3; ch++) rgb[ch]=tri(ch,r0,g0,b0,r1,g1,b1,dr,dg,db);
        }

        /**
         * 真·三线性插值：先沿 R、再沿 G、最后沿 B，用满 8 个角点。
         *
         * <p>★ 这里原来是个"假三线性"：只在 (r0,g0,b0) 和 (r1,g1,b1) 两个<b>对角</b>角点
         * 之间插值，权重取三个轴向偏移的平均 {@code (dr+dg+db)/3}。颜色只要稍微偏离格点，
         * 权重就会跟着平均线乱跳，输出值不再单调 —— 用户看到的就是
         * <b>色阶断层 / 死黑死白 / 大片色带</b>。三线性插值的误差至少是连续且单调的。</p>
         */
        private float tri(int ch, int r0, int g0, int b0, int r1, int g1, int b1,
                          float dr, float dg, float db) {
            final int n = size;
            final int sg = n * 3, sb = n * n * 3;
            int i000 = b0 * sb + g0 * sg + r0 * 3 + ch;
            int i100 = b0 * sb + g0 * sg + r1 * 3 + ch;
            int i010 = b0 * sb + g1 * sg + r0 * 3 + ch;
            int i110 = b0 * sb + g1 * sg + r1 * 3 + ch;
            int i001 = b1 * sb + g0 * sg + r0 * 3 + ch;
            int i101 = b1 * sb + g0 * sg + r1 * 3 + ch;
            int i011 = b1 * sb + g1 * sg + r0 * 3 + ch;
            int i111 = b1 * sb + g1 * sg + r1 * 3 + ch;
            float v000 = data[i000], v100 = data[i100], v010 = data[i010], v110 = data[i110];
            float v001 = data[i001], v101 = data[i101], v011 = data[i011], v111 = data[i111];
            float v00 = v000 + (v100 - v000) * dr;
            float v10 = v010 + (v110 - v010) * dr;
            float v01 = v001 + (v101 - v001) * dr;
            float v11 = v011 + (v111 - v011) * dr;
            float v0 = v00 + (v10 - v00) * dg;
            float v1 = v01 + (v11 - v01) * dg;
            return v0 + (v1 - v0) * db;
        }

        /**
         * 4×4 有序抖动表（Bayer，单位是 1/255 的一小部分）。
         *
         * <p>三线性插值修好之后，只要 LUT 把影调压得比较狠（胶片感、低对比），
         * 8bit 输出在平滑渐变上仍然会出现色带 —— 这是量化固有的，不是插值的问题。
         * 在量化前抖 ±0.5 个色阶，能把台阶打散成看不出来的细微噪点，
         * 这是所有图像软件处理 8bit 色带的标准做法。</p>
         */
        private static final float[] BAYER4 = {
                -0.500f, 0.000f, -0.375f, 0.125f,
                 0.250f, -0.250f, 0.375f, -0.125f,
                -0.313f, 0.188f, -0.438f, 0.063f,
                 0.438f, -0.063f, 0.313f, -0.188f
        };

        /**
         * 整图批量套 LUT，零分配。
         *
         * <p>{@link #map} 每调一次就 {@code new float[3]}：缩略图（4 万像素）无所谓，
         * 但全分辨率导出 1600 万像素时会创建上千万个小数组，GC 直接拖死。
         * 这里把插值内联进循环，只写回像素数组本身。</p>
         */
        void applyTo(int[] px) {
            if (px == null || px.length == 0) return;
            // 不知道宽度时按"一整行"处理：抖动只用横向相位，效果一样
            applyRows(px, px.length, 0, 1);
        }

        /**
         * 按行分段套用（真三线性 + 有序抖动），供全分辨率导出边算边报进度。
         *
         * <p>导出时一张图要跑上千万次插值，中间不给反馈的话界面看起来就是"点完就死了"；
         * 调用方按行切片反复调这里，每片之间回一次进度。</p>
         *
         * @param px 像素数组
         * @param w  图像宽度（用于计算抖动相位；&lt;=0 时退化为单行）
         * @param y0 起始行（含）
         * @param y1 结束行（不含）
         */
        void applyRows(int[] px, int w, int y0, int y1) {
            if (px == null || data == null || size <= 0) return;
            if (w <= 0 || px.length < w) return;
            final int n = size;
            final float inv = 1f / 255f;
            final int h = px.length / w;
            if (y0 < 0) y0 = 0;
            if (y1 > h) y1 = h;
            if (y0 >= y1) return;
            final int sg = n * 3, sb = n * n * 3;
            final float dithScale = 1f / 255f;
            for (int y = y0; y < y1; y++) {
                final int base = y * w;
                final int by = (y & 3) << 2;
                for (int x = 0; x < w; x++) {
                    final int i = base + x;
                    final int c = px[i];
                    float r = ((c >> 16) & 0xff) * inv;
                    float g = ((c >> 8) & 0xff) * inv;
                    float b = (c & 0xff) * inv;
                    float nr, ng, nb;
                    if (is1D) {
                        int ri = Math.min(n - 1, Math.round(r * (n - 1)));
                        int gi = Math.min(n - 1, Math.round(g * (n - 1)));
                        int bi = Math.min(n - 1, Math.round(b * (n - 1)));
                        nr = data[ri * 3];
                        ng = data[gi * 3 + 1];
                        nb = data[bi * 3 + 2];
                    } else {
                        float rf = r * (n - 1), gf = g * (n - 1), bf = b * (n - 1);
                        int r0 = (int) rf, g0 = (int) gf, b0 = (int) bf;
                        int r1 = Math.min(n - 1, r0 + 1);
                        int g1 = Math.min(n - 1, g0 + 1);
                        int b1 = Math.min(n - 1, b0 + 1);
                        float dr = rf - r0, dg = gf - g0, db = bf - b0;
                        int ib0g0 = b0 * sb + g0 * sg, ib0g1 = b0 * sb + g1 * sg;
                        int ib1g0 = b1 * sb + g0 * sg, ib1g1 = b1 * sb + g1 * sg;
                        int i000 = ib0g0 + r0 * 3, i100 = ib0g0 + r1 * 3;
                        int i010 = ib0g1 + r0 * 3, i110 = ib0g1 + r1 * 3;
                        int i001 = ib1g0 + r0 * 3, i101 = ib1g0 + r1 * 3;
                        int i011 = ib1g1 + r0 * 3, i111 = ib1g1 + r1 * 3;
                        // R
                        float a0 = data[i000] + (data[i100] - data[i000]) * dr;
                        float a1 = data[i010] + (data[i110] - data[i010]) * dr;
                        float a2 = data[i001] + (data[i101] - data[i001]) * dr;
                        float a3 = data[i011] + (data[i111] - data[i011]) * dr;
                        // G
                        float q0 = a0 + (a1 - a0) * dg;
                        float q1 = a2 + (a3 - a2) * dg;
                        // B
                        nr = q0 + (q1 - q0) * db;

                        float b0v = data[i000 + 1] + (data[i100 + 1] - data[i000 + 1]) * dr;
                        float b1v = data[i010 + 1] + (data[i110 + 1] - data[i010 + 1]) * dr;
                        float b2v = data[i001 + 1] + (data[i101 + 1] - data[i001 + 1]) * dr;
                        float b3v = data[i011 + 1] + (data[i111 + 1] - data[i011 + 1]) * dr;
                        float s0 = b0v + (b1v - b0v) * dg;
                        float s1 = b2v + (b3v - b2v) * dg;
                        ng = s0 + (s1 - s0) * db;

                        float c0v = data[i000 + 2] + (data[i100 + 2] - data[i000 + 2]) * dr;
                        float c1v = data[i010 + 2] + (data[i110 + 2] - data[i010 + 2]) * dr;
                        float c2v = data[i001 + 2] + (data[i101 + 2] - data[i001 + 2]) * dr;
                        float c3v = data[i011 + 2] + (data[i111 + 2] - data[i011 + 2]) * dr;
                        float u0 = c0v + (c1v - c0v) * dg;
                        float u1 = c2v + (c3v - c2v) * dg;
                        nb = u0 + (u1 - u0) * db;
                    }
                    // 量化前抖动 ±0.5 色阶，把 8bit 色带打散成看不出来的细噪
                    float dh = BAYER4[by + (x & 3)] * dithScale;
                    int rr = clamp255(nr + dh), gg = clamp255(ng + dh), bb = clamp255(nb + dh);
                    px[i] = (c & 0xFF000000) | (rr << 16) | (gg << 8) | bb;
                }
            }
        }

        private static int clamp255(float v) {
            if (v <= 0f) return 0;
            if (v >= 1f) return 255;
            return (int) (v * 255f + 0.5f);
        }
    }
}
