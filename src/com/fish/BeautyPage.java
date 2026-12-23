package com.fish;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;

import com.fish.lumixhub.Diag;
import com.fish.lumixhub.M3;
import com.fish.lumixhub.M3Icon;
import com.fish.lumixhub.Ui;
import com.fish.lumixhub.UiDialog;
import com.fish.lumixhdr.BeautyAuto;
import com.fish.lumixhdr.FaceFind;
import com.fish.lumixhdr.HdrBoot;
import com.fish.lumixhdr.HdrState;
import com.fish.lumixhdr.Makeup;
import com.fish.lumixhdr.OutputStore;
import com.fish.lumixhdr.Portrait;
import com.fish.lumixhdr.Relight;
import com.fish.lumixhdr.RunLog;
import com.fish.lumixhdr.SlimFit;
import com.fish.lumixhdr.SpotInpaint;
import com.fish.lumixhdr.SkinTone;
import com.fish.lumixhub.ModelStore;

/**
 * 「人像美化」独立页（v0.8）。
 *
 * 职责分离：实时合成页只做「包围曝光识别 + HDR 合成」；美颜 / 塑形搬家到这里。
 * 入口两个：① 相机功能网格新增的原生格子；② 合成完成后结果卡片上的「美化」按钮。
 *
 * 分区（每区一行标题 + 干净控件，每行「名称 + 当前值 + 滑杆」）：
 *   皮肤：磨皮 / 美白 / 肤色均匀 / 祛斑 / 亮眼（0~100）
 *   塑形：瘦脸 / 下颌线 / 下巴 / 大眼（0~100，步进 5）
 *   底部：预设（自然 / 精致 / 小脸，一键填塑形三项）、重置、完成
 *
 * 实时预览：进页面加载最近一张成片（长边 720），拖滑杆 300ms 防抖重算；
 * 完成：按全分辨率应用（工作分辨率定位/建遮罩 → 全分辨率区域重采样）并另存
 *       「原名-美化.jpg」，绝不覆盖原图。
 *
 * 人脸只用 android.media.FaceDetector（不引 MediaPipe/TFLite/ONNX，不加 native 库）。
 */
public final class BeautyPage {

    private static final String TAG = "LumixBeauty";

    // ---- 参数下标（顺序 = UI 顺序）----
    // v23：参数顺序 / 名称 / 数量 完全对齐「美颜算法模拟器」HTML（皮肤 6 + 塑形 10）
    // ---- 皮肤 0~5 ----
    static final int P_SMOOTH = 0;      // 磨皮强度（双尺度保边）
    static final int P_SOFT = 1;        // 柔焦质感（淡化硬纹）—— 原「磨皮半径」槽
    static final int P_SPOT = 2;        // 祛斑祛痘
    static final int P_WHITEN = 3;      // 美白提亮（含脖子手臂）
    static final int P_EVEN = 4;        // 肤色均匀 & 去泛红
    static final int P_EYES = 5;        // 亮眼提神
    // ---- 塑形 6~15 ----
    static final int P_CHEEK = 6;       // 瘦脸
    static final int P_JAW = 7;         // 下颌线
    static final int P_CHIN = 8;        // 下巴长短
    static final int P_EYEBIG = 9;      // 大眼
    static final int P_NOSETHIN = 10;   // 瘦鼻翼（478: 129/358/4）
    static final int P_SMILE = 11;      // 微笑唇（478: 61/291）
    static final int P_CONTOUR = 12;    // 立体修容
    static final int P_SLIM_WAIST = 13;     // 收腰（人物分割）
    static final int P_SLIM_SHOULDER = 14;  // 窄肩
    static final int P_SLIM_ARM = 15;       // 瘦手臂
    static final int P_SLIM_HIP = 16;       // 收胯（内部传 -v/100）
    static final int P_SLIM_LEG = 17;       // 瘦腿
    static final int P_COUNT = 18;

    /** 兼容旧名 */
    static final int P_SMOOTH_R = P_SOFT;

    static final String[] P_NAMES = {
            "磨皮强度", "柔焦质感", "祛斑祛痘", "美白提亮", "肤色均匀&去泛红", "亮眼提神",
            "瘦脸", "下颌线", "下巴长短", "大眼", "瘦鼻翼", "微笑唇", "立体修容",
            "收腰", "窄肩", "瘦手臂", "收胯", "瘦腿"};
    /** 分区：0~5 皮肤，6~10 塑形 */
    static final int SKIN_COUNT = 6;

    /** v13.1：分组 Tab（一次只显示一个分组的滑杆） */
    /** v37：肤色 5 根滑杆 → SkinTone 参数下标（跳过「高光」，与 HTML 一致） */
    static final int[] TONE_SLIDER_MAP = {
            com.fish.lumixhdr.SkinTone.P_TEMP, com.fish.lumixhdr.SkinTone.P_TINT,
            com.fish.lumixhdr.SkinTone.P_BRIGHT, com.fish.lumixhdr.SkinTone.P_SAT,
            com.fish.lumixhdr.SkinTone.P_SHADOW};

    static final String[] TAB_NAMES = {"皮肤", "塑形", "肤色", "光影重构", "化妆", "调整"};
    static final String[] TAB_HINTS = {
            "",
            "",
            "",
            "拖方框里的光点定光位 · 强度参数与基础补光默认收起",
            "",
            "曝光 / 对比度 / 高光 / 阴影 / 饱和度 / 色温 · 对预览和「保存」出来的成片同时生效",
    };

    static final String[] PRESET_NAMES = {"自然", "精致", "奶油", "立体"};
    /** 预设条最前面的「无效果」芯片：一键把全部参数归零/恢复中性，预览回到原图。 */
    static final String NO_EFFECT_NAME = "无效果";
    /** selectedPreset 特殊值：当前处于「无效果」。负数在 BeautyAuto 里按自定义参数处理，兼容现有持久化格式。 */
    static final int NO_EFFECT_PRESET = -2;
    /**
     * v13：预设必须**同时携带皮肤组 + 塑形组全部参数**（11 项，顺序 = P_* 下标）：
     *   磨皮 / 磨皮半径 / 美白 / 肤色均匀 / 祛斑 / 亮眼 / 瘦脸 / 下颌线 / 下巴 / 大眼 / 立体感
     * 点一个预设 → 11 根滑杆全部跟着变（皮肤 6 项 + 塑形 5 项）；下巴沿用原预设的固定小幅 10。
     */
    static final int[][] PRESETS = {
            // 皮肤6: 磨皮 柔焦 祛斑 美白 均匀 亮眼 | 塑形10: 瘦脸 下颌线 下巴 大眼 瘦鼻翼 微笑唇 立体 收腰 窄肩 瘦手臂
            // | 化妆11: 口红H S G 眼影H S 腮红H S R 眉 口红R 眼影R
            // | 闪光7: fill darken fexp bgatten feather vignette temp
            /* 自然 */ {20, 15, 15, 20, 20, 15,  30, 20, 10, 15, 8, 6, 12, 0, 0, 0,  1, 10, 6, 20, 6, 350, 8, 50, 8, 60, 70,  0, 0, 0, 0, 0, 0, 0},
            /* 精致 */ {40, 22, 35, 35, 40, 35,  55, 40, 10, 35, 18, 15, 25, 0, 0, 0,  2, 18, 10, 15, 12, 350, 14, 50, 12, 62, 72,  0, 0, 0, 0, 0, 0, 0},
            /* 奶油 */ {55, 32, 40, 45, 55, 25,  35, 25, 10, 20, 10, 8, 10, 0, 0, 0,  0, 14, 8, 25, 8, 5, 12, 55, 6, 58, 68,  0, 0, 0, 0, 0, 0, 0},
            /* 立体 */ {25, 18, 20, 15, 25, 45,  45, 55, 10, 40, 22, 10, 35, 0, 0, 0,  5, 16, 7, 30, 10, 355, 12, 45, 14, 60, 72,  0, 0, 0, 0, 0, 0, 0},
    };
    /** 预设里皮肤/塑形 11 项的列数 */
    static final int PRESET_P_SKIN_SHAPE = 16;
    /** 预设里化妆 9 项的起始列 */
    static final int PRESET_P_MAKEUP = 16;
    /** 预设里闪光 7 项的起始列 */
    static final int PRESET_P_FLASH = 27;

    /**
     * v85：灯位预设（只改光位 X/Y，不动强度）。数值是 Relight.P_LX / P_LY：
     * -100 = 画面最左 / 最上，+100 = 画面最右 / 最下。
     */
    static final String[] LIGHT_POS_NAMES = {"正面", "左上", "右上", "左侧", "右侧", "顶光", "底光"};
    static final int[][] LIGHT_POS = {
            {0, 0}, {-70, -70}, {70, -70}, {-100, 0}, {100, 0}, {0, -100}, {0, 100}};
    /** v85：光位动了但 4 项强度全是 0（画面看不出任何变化）时，自动把主光强度抬到这个值 */
    static final int LIGHT_AUTO_KEY = 50;

    /** 预览长边（任务书：缩略到长边 720） */
    private static final int PREVIEW_SIDE = 1440;
    /** 全分辨率应用时的工作长边（定位脸 / 建皮肤遮罩） */
    private static final int WORK_SIDE = 1600;
    /** 预览磨皮半径倍率（1600 基准 → 720 预览） */
    private static final int PREVIEW_RAD_MUL = 45;

    private static BeautyPage I;
    private static boolean wanted;

    private final Activity a;
    private final float den;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private FrameLayout root;
    private View barView;
    private LinearLayout body;
    /** 参数区的滚动容器（旋转重排后要接回滚动位置） */
    private ScrollView paramSc;
    /** 当前分组的滑杆容器（切 Tab 只换这里） */
    private LinearLayout groupBox;
    private FrameLayout previewBox;
    private TextView nameTxt, statusTxt;
    private ImageView preview;
    /** 预览画布上的状态层（空态 / 加载态 / 失败态） */
    private FrameLayout previewState;
    /** 预览拖动/回中 */
    private float panX, panY, previewBoxW, previewBoxH;
    /** v29：预览双指缩放（1=适应，最大 6x） */
    private float zoomScale = 1f;
    /** 适应 / 填充：false = 适应（整张看得全），true = 填充（撑满画布，竖构图不再只占一半宽） */
    private boolean fillMode;
    private FaceOverlay faceOverlay;
    private TextView pickFaceBtn;
    private TextView fitPill;
    /** 可拖动前后分屏：分隔线左侧是原图，右侧是效果 */
    private boolean splitOn;
    private boolean splitDragging;
    private float splitFrac = 0.5f;
    private FrameLayout splitClip;
    private ImageView splitOrig;
    private View splitLine;
    private TextView splitPill;
    /** 预览直方图：与编辑器同一套观感（调肤色 / 闪光时缺一个客观参考） */
    private com.fish.lumixhub.HistogramView previewHistogram;
    /** 分组 Tab（Ui.Chip；窄屏横向滚动） */
    private Ui.Chip[] tabPills;
    private int curGroup = 0;
    /** v13.3 化妆参数（Makeup.P_*，第 5 组） */
    private final int[] makeupParams = Makeup.defaults();
    private Ui.Slider[] makeupBars = new Ui.Slider[Makeup.COUNT];
    private final java.util.ArrayList<Makeup.Plan> prevMakeupPlans = new java.util.ArrayList<>();
    /** prevMakeupPlans 每项对应的脸序号（geomsOf(facePrev) 下标；无关键点被跳过的脸不占一项） */
    private final java.util.ArrayList<Integer> prevMakeupOwners = new java.util.ArrayList<>();
    /** 预设条：动态重建（内置 4 → 自定义（按 order）→ + ） */
    private LinearLayout presetRow;
    private int selectedUser = -1;
    private Ui.Slider[] bars = new Ui.Slider[P_COUNT];
    private Ui.Chip[] presetPills = new Ui.Chip[PRESET_NAMES.length];
    /** 预设条最前面的「无效果」芯片（无人脸时也可点，不进 presetPills，不能被置灰） */
    private Ui.Chip noEffectPill;
    private TextView doneBtn, resetBtn;
    /** 前后对比按钮（宽屏放侧栏、窄屏放底部操作条） */
    private TextView compareBtn;
    /** 对比锁存：当前正在看原图 */
    private boolean comparing;
    /** 操作条容器（补导航栏安全边距） */
    private LinearLayout actionBarHost;
    /** v13：自动美化开关（默认开）；当前参数持久化给 BeautyAuto 读 */
    private boolean autoEnabled = false;
    /** v82：自动化状态条（紧凑一行，替代原来那张占地方的大卡） */
    private View batchBar;
    /** 批量美颜：状态点 + 一句短状态 + 进度 */
    private Ui.Dot batchDot;
    private TextView batchState;
    private ProgressBar batchProgress;
    /** 二级菜单里的长状态说明（大卡删掉后挪到这里） */
    private TextView batchDetail;
    /** 批量美颜设置卡（默认收起） */
    private LinearLayout batchSettings;
    private FrameLayout batchOverlay;
    private ScrollView batchScroll;
    private Ui.SwitchRow swAuto, swDel, swSave, swHdr;
    private boolean delOriginalOn;
    private boolean hdrBeautyOn;
    /** 从图库指定某张照片进来时钉住，不再被自动监测切走 */
    private boolean pinnedPhoto;

    /** 闪光参数（0~100，色温 -1/0/1） */
    private final int[] flashParams = new int[com.fish.lumixhdr.FlashLook.COUNT];
    // v25：长度必须跟 FlashLook.COUNT 走（参数扩到 7 项后硬编码 4 会越界崩溃）
    private Ui.Slider[] flashBars = new Ui.Slider[com.fish.lumixhdr.FlashLook.COUNT];
    /** 预览分辨率低频背景亮度图（模拟闪光「背景亮处少补」用，加载时算一次） */
    private com.fish.lumixhdr.FlashLook.Bg prevBg;
    private Ui.Chip[] tempPills = new Ui.Chip[3];
    private Ui.Chip[] flashPresetPills = new Ui.Chip[com.fish.lumixhdr.FlashLook.PRESET_NAMES.length];
    /** 当前高亮的闪光场景预设下标（0 = 关闭；-1 = 已手动改过滑杆） */
    private int flashPresetSel = -1;
    /** 肤色参数（SkinTone.P_*）与 3 个连续滑杆 + 5 个预设 */
    private final int[] toneParams = new int[com.fish.lumixhdr.SkinTone.COUNT];
    private Ui.Slider[] toneBars = new Ui.Slider[5];
    private int tonePreset = 0;

    private final int[] values = new int[P_COUNT];
    private int selectedPreset = -1;
    private boolean syncing;

    /** v80：「调整」分组（曝光/对比度/高光/阴影/饱和度/色温），0 = 不动 */
    private final int[] adjParams = Adjust.defaults();
    private Ui.Slider[] adjBars = new Ui.Slider[Adjust.COUNT];

    /** v83：「光影」参数（Relight.P_*，6 项），默认全 0 = 未启用（出图与改动前逐字节一致） */
    private final int[] relightParams = Relight.defaults();
    private Ui.Slider[] relightBars = new Ui.Slider[Relight.COUNT];
    /** 光影强度参数区是否已展开：竖屏只留一个入口按钮，不占大块空间 */
    private boolean relightOpen = false;
    /** v85：光位触控板（方形，拖光点 = 灯移到哪边）；当前分组没建时为 null */
    private LightPad lightPad;
    /** v85：灯位预设芯片（只改光位 X/Y） */
    private Ui.Chip[] lightPosPills;
    /** v85：光位读数（方向 + 主光强度），程序设值时刷新 */
    private TextView lightReadout;
    /** v85：「基础补光」（原闪光模拟）是否已展开：默认收起，竖屏只留入口 */
    private boolean flashOpen = false;

    /** v84：AI 祛痘（SpotInpaint / MI-GAN）—— 独立开关，默认关；不持久化，每次进页面都从关开始 */
    private boolean spotAiOn = false;
    /** AI 祛痘强度 0..100（开关打开但强度 0 = 不处理） */
    private int spotStrength = 0;
    /** AI 祛痘参数区是否已展开：竖屏只留一个入口按钮，不占大块空间 */
    private boolean spotOpen = false;
    private Ui.SwitchRow spotSwitch;
    private Ui.Slider spotBar;
    private TextView spotStatus, spotDlBtn;
    private ProgressBar spotProgress;
    /** 模型下载中 / 请求取消（下载线程读，所以要 volatile） */
    private volatile boolean spotDownloading = false;
    private volatile boolean spotCancel = false;
    /** 最近一次状态文案（卡片重建时接着显示） */
    private String spotState = "";
    /** 最近一次下载是否失败（失败文案要保留到用户重试） */
    private boolean spotFailed = false;

    private File srcFile;
    /** v19.1：预览分辨率的人物几何（身体塑形预览用） */
    private com.fish.lumixhdr.BodySlim.Geo prevBodyGeo;
    /** v36：预览分辨率的人物分割结果（MLS 门控用） */
    private float[] prevSeg;
    // v59：色板当前选中索引（可变，供黄圈实时重画）
    private final int[] lipSel = new int[]{-1};
    private final int[] eyeSel = new int[]{-1};
    private final int[] blushSel = new int[]{-1};
    private final int[] toneSelArr = new int[]{0};
    /** v64：自动保存（不用点完成） */
    private boolean autoSaveOn;
    private boolean autoSaving;
    private String autoSavedFor;
    private int autoTickN;
    /** v38：预览分辨率的真实骨骼几何（RTMPose-s） */
    private com.fish.lumixhdr.BodyPose.Result prevBodyPose;
    /** v22：预览分辨率深度图缓存（深度闪光预览用） */
    private float[] prevDepth;
    /** v83：预览分辨率的法线用深度（光影预览用，与 prevDepth 一次推理同时拿到） */
    private float[] prevDepthN;
    /** 预览分辨率（长边 720、已按 EXIF 摆正） */
    private int prevW, prevH;
    private byte[] prevR, prevG, prevB;
    private FaceFind.Found facePrev;
    private Portrait.Plan prevPlan;
    private Bitmap shownBmp;
    /** 长边 720 的原图预览（「按住看原图」用，一直保留） */
    private Bitmap prevOrigBmp;
    /** 几何合理性闸门：false = 人脸框不可信 → 跳过瘦脸（只写日志，不硬套） */
    private boolean faceTrusted = true;
    private String faceGate = "";
    private boolean peeking;
    /** 旋转重排进行中：防止 onRotated 递归重入 */
    private boolean rotating;

    private volatile boolean loading = true;
    /** 上一次加载是否失败（旋转重排后要把「打不开」的状态层接回来） */
    private volatile boolean loadFailed = false;
    private volatile boolean saving = false;
    private int photoGeneration;
    private PortraitStudio studio=new PortraitStudio();
    private int brushMode, brushSize=12;
    private boolean pickingPerson, strokeCancelled, studioTools;
    private volatile java.util.List<SlimFit.Geom> pickCandidates = java.util.Collections.emptyList();
    private volatile java.util.List<SlimFit.Field> overlayFields = java.util.Collections.emptyList();
    private volatile boolean pickLoading = false;
    private int pickGen = 0;
    private FrameLayout studioWin;
    private ImageView studioIv;
    private StudioCursor stCursor;
    private PortraitStudio studioBackup;
    private final java.util.ArrayList<int[]> stUndo = new java.util.ArrayList<>();
    private int stBrushMode = 0; // 0=液化 1=修复 2=保护 3=提亮 4=压暗
    private int stStrength = 35;
    private float stScale = 1f, stPanX = 0f, stPanY = 0f, stLastX = -1f, stLastY = -1f;
    private boolean stMulti = false;
    private float stPrevDist = 0f, stPrevMidX = 0f, stPrevMidY = 0f;
    private int stStrokePoints = 0, stStrokeWarp = 0;
    private TextView stTip;
    private float lastBrushX=-1,lastBrushY=-1;
    private int strokeStart;
    private Ui.Slider textureSlider, flowSlider;
    private Ui.Chip restoreAllChip;
    // ===== 选脸 = 选择编辑对象（多人分别用不同美颜设置）=====
    /** -1 = 全部（编辑全局设置）；>=0 = 正在编辑第几张脸（geomsOf(facePrev) 序号） */
    private int selFace = -1;
    /** true = values[0..12] / makeup / tone / studio 的纹理·流畅 当前是 selFace 这张脸的编辑副本 */
    private boolean faceEditActive = false;
    /** 全局设置备份：进入单脸编辑时保存，回到「全部」/ 写批量偏好 / 导出时使用 */
    private final int[] gVals = new int[P_COUNT];
    private final int[] gMakeup = new int[Makeup.COUNT];
    private final int[] gTone = new int[SkinTone.COUNT];
    private int gTexture, gFlow;
    /** 自动识别的每张脸性别（Gender.MALE/FEMALE/UNKNOWN），顺序同 geomsOf(facePrev) */
    private int[] faceGenders = new int[0];
    /** 批量偏好脏标记：只有全局参数改了才写 KEY_*，单脸编辑不污染自动美颜参数 */
    private boolean globalDirty = false;
    private Ui.Chip allFacesChip, genderChip;
    /** 需要人脸遮罩才能生效的新控件：置灰时整组不可拖不可点。 */
    private final java.util.ArrayList<Ui.Slider> faceSliders = new java.util.ArrayList<>();
    private final java.util.ArrayList<View> faceViews = new java.util.ArrayList<>();
    private boolean controlsOn = false;
    public interface ProjectResult { void apply(String recipe); }
    private ProjectResult projectResult;
    private Bitmap projectSource;
    private String projectRecipe;
    private boolean restoringProject;

    /** 进入专业编辑器的已调色画布；应用后只回传参数，不落地 JPEG。 */
    public static void openProject(Activity act,File source,Bitmap canvas,String recipe,ProjectResult callback) {
        if(I!=null || canvas==null || callback==null)throw new IllegalStateException("请先关闭其他精修页");
        BeautyPage p=new BeautyPage(act);p.srcFile=source;p.pinnedPhoto=true;
        p.projectSource=canvas;p.projectResult=callback;p.projectRecipe=recipe;
        p.autoEnabled=false;p.autoSaveOn=false;p.delOriginalOn=false;
        p.build();I=p;wanted=true;M3.setRotatable(p.root,p::rebuild);p.raise();
        if(recipe!=null && !recipe.isEmpty())try {
            p.restoringProject=true;org.json.JSONObject saved=new org.json.JSONObject(recipe);
            p.applyUserPreset(saved);org.json.JSONObject values=saved.getJSONObject("params");
            p.studio=PortraitStudio.read(values.optJSONObject("studio"));
            p.spotStrength=values.optInt("spot",0);p.spotAiOn=p.spotStrength>0;p.showGroup(p.curGroup);
        }catch(Exception e){p.snack("人像记录无法载入");}finally{p.restoringProject=false;}
        p.loadPhoto(source);
    }

    private void commitProject() {
        try {
            syncSelectedFace();
            org.json.JSONObject o=currentParamsObject("人像");org.json.JSONObject params=o.getJSONObject("params");
            params.put("studio",exportStudioSnapshot().json(true)); params.put("spot",spotAiOn?spotStrength:0);
            projectResult.apply(o.toString()); close();
        } catch(Exception e) {snack("无法应用人像参数："+e.getMessage());}
    }
    private boolean previewBusy = false;
    private boolean previewPending = false;
    /** 用户是否真正动过参数：没动过就不写 KEY_*，免得打开页面把「自动美化」存好的参数冲成全 0。 */
    private boolean userEdited = false;
    private final Runnable debounce = new Runnable() {
        @Override public void run() { startPreviewNow(); }
    };

    private BeautyPage(Activity act) {
        a = act;
        den = act.getResources().getDisplayMetrics().density;
        // 打开即「无效果」：滑杆全 0、参数全中性、预设条高亮「无效果」、预览显示原图。
        // 刻意不读上次的参数（KEY_VALS / KEY_FLASH / KEY_TONE / KEY_MAKEUP / adj_vals / relight_vals），
        // 也不拿出厂默认当初值 —— 出厂值是「重置」和预设点选时才用的。
        // 「自动美化」（BeautyAuto）读的仍是同一份 KEY_*；本页在用户真正调整前不写盘，见 persistCurrent()。
        for (int i = 0; i < P_COUNT; i++) values[i] = 0;
        for (int i = 0; i < adjParams.length; i++) adjParams[i] = 0;
        for (int i = 0; i < flashParams.length; i++) flashParams[i] = 0;
        for (int i = 0; i < toneParams.length; i++) toneParams[i] = 0;
        for (int i = 0; i < relightParams.length; i++) relightParams[i] = 0;
        int[] dm = Makeup.defaults();
        for (int i = 0; i < makeupParams.length; i++) makeupParams[i] = i < dm.length ? dm[i] : 0;
        tonePreset = 0;
        selectedPreset = NO_EFFECT_PRESET;
        selectedUser = -1;
        flashPresetSel = 0;   // 闪光落在「关闭」预设
        spotAiOn = false;
        spotStrength = 0;
        try {
            android.content.SharedPreferences sp = act.getSharedPreferences(
                    BeautyAuto.PREF, Activity.MODE_PRIVATE);
            autoEnabled = sp.getBoolean(BeautyAuto.KEY_AUTO, false);
            try { autoSaveOn = BeautyAuto.getAutoSave(a); } catch (Throwable ignored) { }
            try { delOriginalOn = BeautyAuto.getDeleteOriginal(a); } catch (Throwable ignored) { }
            try { hdrBeautyOn = BeautyAuto.getHdrBeauty(a); } catch (Throwable ignored) { }
            sanitizeMakeup();
        } catch (Throwable ignored) { }
    }

    // ================= 对外 =================

    /** 打开页（自动取最近一张成片） */
    public static void open(Activity act) {
        open(act, null);
    }

    /** 打开页并指定照片（合成结果卡片上的「美化」走这里） */
    public static void open(Activity act, String path) {
        if (act == null) return;
        wanted = true;
        Diag.log("beauty", "open() 被调用 path=" + path);
        try {
            NativeRes.init(act);
            if (I != null && I.a == act && I.root != null && I.root.getParent() != null) {
                if (path != null && !path.isEmpty() && (I.srcFile == null || !path.equals(I.srcFile.getAbsolutePath()))) {
                    I.pinnedPhoto = true;
                    I.loadPhoto(new File(path));
                } else if (path != null && !path.isEmpty()) {
                    I.pinnedPhoto = true;
                } else {
                    I.pinnedPhoto = false;
                }
                I.raise();
                return;
            }
            BeautyPage p = new BeautyPage(act);
            if (path != null && !path.isEmpty()) { p.srcFile = new File(path); p.pinnedPhoto = true; }
            Diag.log("beauty", "开始 build()");
            p.build();
            Diag.log("beauty", "build() 完成，root=" + (p.root != null));
            I = p;
            // 登记旋转重排：方向变了由本页自己按新方向重排（照片 / 参数 / 妆容都不丢）
            M3.setRotatable(p.root, new M3.Rotatable() {
                @Override public void onRotated() { p.rebuild(); }
            });
            p.raise();
            p.loadPhoto(p.srcFile);
            Diag.log("beauty", "open 流程结束");
        } catch (Throwable t) {
            Log.e("BeautyPage", "open failed", t);
            // ★ 原来这里只写日志，界面上什么都不发生 —— 用户看到的就是「点了没反应」。
            //   传输大图时内存吃紧，模型加载可能抛 OOM，必须让人看到原因。
            try {
                UiDialog.snack(act, "打不开人像精修：" + t);
            } catch (Throwable ignored) { }
        }
    }

    public static void openFree(Activity act) {
        open(act, null);
    }

    public static void onActivityReady(Activity act) {
        if (wanted) open(act);
    }

    public static boolean isOpen() {
        return I != null && I.root != null && I.root.getParent() != null;
    }

    public static void closePage() {
        if (I != null) I.close();
    }

    // ================= 生命周期 =================

    private void raise() {
        try {
            ViewGroup h = host();
            if (root.getParent() == null) {
                h.addView(root, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            } else {
                root.bringToFront();
            }
            root.setVisibility(View.VISIBLE);
            applyInsets();
            root.post(new Runnable() {
                @Override public void run() { applyInsets(); }
            });
            root.setTranslationX(NativeRes.dp(18));
            root.setAlpha(0.4f);
            root.animate().translationX(0f).alpha(1f).setDuration(200)
                    .setInterpolator(new DecelerateInterpolator()).start();
            Diag.log("beauty", "raise 完成：parent=" + (root.getParent() != null)
                    + " w=" + root.getWidth() + " h=" + root.getHeight()
                    + " alpha=" + root.getAlpha() + " vis=" + root.getVisibility());
        } catch (Throwable t) {
            // ★ 原来这里是 catch (Throwable ignored)：页面挂不上去也一声不吭，
            //   用户看到的就是「点了没反应」。至少把原因写进日志。
            Diag.log("beauty", "raise 失败：" + t);
        }
    }

    private void close() {
        Diag.log("beauty", "close() 被调用，调用栈=" + android.util.Log.getStackTraceString(new Throwable()));
        wanted = false;
        studioWin = null; studioIv = null; stCursor = null; stTip = null;
        try {
            final FrameLayout r = root;
            if (r == null) { I = null; return; }
            M3.clearRotatable(r);
            r.animate().translationX(NativeRes.dp(18)).alpha(0f).setDuration(160).start();
            r.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        ViewGroup p = (ViewGroup) r.getParent();
                        if (p != null) p.removeView(r);
                    } catch (Throwable ignored) { }
                    if (projectSource != null && !projectSource.isRecycled()) projectSource.recycle();
                    projectSource=null;
                    if (I != null && I.root == r) { I.root = null; I = null; }
                }
            }, 190);
        } catch (Throwable ignored) { }
    }

    private ViewGroup host() {
        try {
            View v = a.findViewById(android.R.id.content);
            if (v instanceof ViewGroup) return (ViewGroup) v;
        } catch (Throwable ignored) { }
        return (ViewGroup) a.getWindow().getDecorView();
    }

    private void applyInsets() {
        try {
            int t = 0, b = 0;
            View d = a.getWindow().getDecorView();
            if (android.os.Build.VERSION.SDK_INT >= 30 && d != null) {
                android.view.WindowInsets wi = d.getRootWindowInsets();
                if (wi != null) {
                    t = wi.getInsets(android.view.WindowInsets.Type.statusBars()).top;
                    b = wi.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom;
                }
            }
            if (t <= 0) t = dimen("status_bar_height");
            if (b <= 0) b = dimen("navigation_bar_height");
            int[] loc = new int[2];
            try { root.getLocationOnScreen(loc); } catch (Throwable ignored) { }
            int padTop = Math.max(0, t - Math.max(0, loc[1]));
            int rootH = root.getHeight();
            int screenH = Ui.screenHeightPx(a);
            int bottomGap = rootH > 0 ? Math.max(0, screenH - (loc[1] + rootH)) : 0;
            int padBottom = Math.max(0, b - bottomGap);
            // 顶栏：Ui.appBar 建页时算过一次 inset，这里按窗口实际位置再补一次
            if (barView != null) {
                int inset = M3.statusBarInset(a);
                // 只有页面已经挂上去时，padTop 才是可信的（没挂上去时 loc 恒为 0）
                if (inset <= 0 && root.getParent() != null) inset = padTop;
                ViewGroup.LayoutParams lp = barView.getLayoutParams();
                if (lp != null && lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    barView.setLayoutParams(lp);
                }
                barView.setPadding(barView.getPaddingLeft(), inset, barView.getPaddingRight(), 0);
                barView.setMinimumHeight(inset + Ui.dp(a, 56));
            }
            // 底部操作条：补导航栏安全边距
            if (actionBarHost != null) {
                // 与专业编辑页底部操作条同一套内边距（底部 S3 + 导航栏安全边距）
                actionBarHost.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2),
                        Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S3) + padBottom);
            }
        } catch (Throwable ignored) { }
    }

    private int dimen(String name) {
        try {
            int i = a.getResources().getIdentifier(name, "dimen", "android");
            return i == 0 ? 0 : a.getResources().getDimensionPixelSize(i);
        } catch (Throwable t) { return 0; }
    }

    // ================= 布局 =================

    // 布局（风格 B · 纯黑专业工作台）：
    //   横屏（Ui.sideMode：横向且 ≥600dp）：Ui.workbench 左右双栏 —— 左侧纯黑预览画布吃剩余宽度，
    //                    右栏固定 Ui.rightColumnWidth（30%，夹 320–420dp），内容为
    //                    功能模块芯片 → 参数区 → 预设条 → 操作条；
    //                    自动化状态条与批量设置挪到顶栏下面（不再占右栏顶部）。
    //   竖屏：上下布局 —— 预览画布（30% 屏高）→ 分隔线 → 参数区 → 底部操作条。
    // 一次只显示一个分组的参数；预设条单行横向滚动，不换行堆高。

    /**
     * 是否用左右分栏：与其它「画面 + 控制」页统一走 {@link Ui#sideMode}（横屏且 ≥600dp）。
     *
     * <p>★ 不能只看 {@code Ui.wide()}：这台平板竖屏就有 800dp，wide 为真，但分栏后右栏只剩
     * 约 330dp —— 标签行、预设条和底部操作条都会被右边缘切掉（实机截图确认）。
     * 必须同时满足「横向」才分栏，竖屏一律上下堆叠。</p>
     */
    private boolean twoPane() {
        return Ui.sideMode(a);
    }

    private void build() {
        root = new FrameLayout(a);
        root.setBackgroundColor(M3.BG);
        root.setClickable(true);
        root.setFocusable(true);
        buildContent();
        if(projectResult==null)ui.postDelayed(autoTick,1000);
        if(projectResult==null)ui.postDelayed(() -> {if(root!=null)flushPendingDeletes();},2500);
    }

    /**
     * 只建内容（根视图已存在时复用它）。
     *
     * <p>旋转重排走这里：根视图本身不动（页面在 content 里的层级不变），
     * 只把里面的内容按新方向重建一次。</p>
     */
    private void buildContent() {
        if (root == null) return;
        LinearLayout col = Ui.vbox(a);
        root.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 1) 顶栏：返回 + 标题 + 右上说明（保存入口统一放操作条，全页只有一个主操作）
        Ui.AppBar bar = Ui.appBar(a, "人像精修", new Runnable() {
            @Override public void run() { close(); }
        });
        bar.addIcon(M3Icon.INFO, new View.OnClickListener() {
            @Override public void onClick(View v) { showHelp(); }
        });
        barView = bar.view;
        col.addView(barView, new LinearLayout.LayoutParams(-1, -2));

        final boolean side = twoPane();

        // 横屏：自动化状态条 + 批量设置挪到顶栏下面，右栏顶部只留分组标签
        // （原来这张卡展开后约 150px，横屏也照占右栏）。
        if (side && projectResult==null) {
            col.addView(buildBatchBar(), Ui.lp(-1, Ui.dp(a, Ui.TOUCH)));
        }

        // 2) 参数列：功能模块切换 → 参数区 → 预设条
        LinearLayout paramCol = Ui.vbox(a);
        if (!side && projectResult==null) {
            paramCol.addView(buildBatchBar(), Ui.lp(-1, Ui.dp(a, Ui.TOUCH)));
        }
        paramCol.setBackgroundColor(M3.SURFACE);
        paramCol.addView(buildTabs(), Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        ScrollView sc = new ScrollView(a);
        sc.setFillViewport(true);
        sc.setVerticalScrollBarEnabled(false);
        sc.setOverScrollMode(View.OVER_SCROLL_NEVER);
        paramSc = sc;
        groupBox = Ui.vbox(a);
        groupBox.setPadding(Ui.dp(a, Ui.S3), 0, Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S3));
        body = groupBox;
        sc.addView(groupBox, new ScrollView.LayoutParams(-1, -2));
        paramCol.addView(sc, Ui.lpWeight(-1, 0, 1f));
        paramCol.addView(buildPresetBar(), Ui.lp(-1, -2));

        // 3) 预览画布：纯黑，占尽可能大的面积
        FrameLayout pv = buildPreview();

        // 4) 操作条：宽屏放右侧栏底部，窄屏放屏幕底部
        View action = buildActionBar();

        if (side) {
            paramCol.addView(action, Ui.lp(-1, -2));
            // 右栏宽度与专业调色 / HDR / 取景 / 灯光统一（窗口宽 30%，夹 320–420dp），
            // 相邻两个修图页的画布大小不再跳变。
            col.addView(Ui.workbench(a, pv, paramCol), Ui.lpWeight(-1, 0, 1f));
        } else {
            final int screenH = Ui.screenHeightPx(a);
            final int previewH = Math.max(Ui.dp(a, 200), (int) (screenH * 0.39f));
            col.addView(pv, Ui.lp(-1, previewH));
            col.addView(Ui.hairline(a));   // 画布与参数区之间的分隔线
            col.addView(paramCol, Ui.lpWeight(-1, 0, 1f));
            col.addView(action, Ui.lp(-1, -2));
        }

        if (projectResult == null) buildBatchOverlay(side);
        paintAutoPill();
        // 保持用户当前所在的分组（旋转重排时不能跳回第一组）
        showGroup(curGroup);
        noBars(root);
        applyInsets();
    }

    /**
     * 屏幕方向变了：就地按新方向重排，状态不清空。
     *
     * <p>只重建本页根视图里的内容，下层页面不受影响。当前照片、全部参数、
     * 已选妆容色板都在字段里，重建后自动接回；正在进行的处理（保存 / 批量）
     * 跑在后台线程里，重排不会取消它。</p>
     */
    private void rebuild() {
        try {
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
                final int scY = paramSc != null ? paramSc.getScrollY() : 0;
                final String name = nameTxt != null ? nameTxt.getText().toString() : "";
                final String status = statusTxt != null ? statusTxt.getText().toString() : "";
                final boolean batchOpen = batchOverlay != null
                        ? batchOverlay.getVisibility() == View.VISIBLE
                        : (batchSettings != null && batchSettings.getVisibility() == View.VISIBLE);
                final boolean hasImage = shownBmp != null && !shownBmp.isRecycled();
                // 旋转重排：保留精修二级窗口的原始快照、撤销栈、当前工具与缩放位置
                final boolean reopenStudio = studioWin != null;
                studioWin = null; studioIv = null; stCursor = null; stTip = null;
                stLastX = stLastY = -1f; stMulti = false;

                root.removeAllViews();
                buildContent();

                // 预览画布：直接接回当前位图，不重新解码（正在进行的处理不受影响）
                peeking = false;
                restorePreviewState(hasImage);
                if (nameTxt != null) nameTxt.setText(name);
                if (statusTxt != null) statusTxt.setText(status);
                if (compareBtn != null) compareBtn.setText(comparing ? "返回效果" : "前后对比");
                if (doneBtn != null && saving) doneBtn.setText("处理中…");
                if (batchOverlay != null) {
                    batchOverlay.setVisibility(batchOpen ? View.VISIBLE : View.GONE);
                } else if (batchSettings != null) {
                    batchSettings.setVisibility(batchOpen ? View.VISIBLE : View.GONE);
                }
                // 控件可用性按当前加载 / 保存状态恢复
                boolean bodyOk = (prevBodyPose != null || prevBodyGeo != null);
                setControlsEnabled(!loading && !saving && hasImage && ((prevPlan != null) || bodyOk));
                applyInsets();
                // 根视图高度要等下一帧布局才对，inset 补一次
                root.post(new Runnable() {
                    @Override public void run() { applyInsets(); }
                });
                // 重排后新的状态条还没 attach 到窗口，autoTick 的续跑条件会断链，这里接上
                ui.removeCallbacks(autoTick);
                if(projectResult==null)ui.postDelayed(autoTick, 1000);

                if (paramSc != null && scY > 0) {
                    paramSc.post(new Runnable() {
                        @Override public void run() {
                            try {
                                if (paramSc != null) paramSc.scrollTo(0, scY);
                            } catch (Throwable ignored) { }
                        }
                    });
                }
                if (reopenStudio) root.post(new Runnable() { @Override public void run() {
                    if (root != null && studioWin == null) openStudioWindow();
                }});
                Diag.log("beauty", "旋转重排完成 wide=" + Ui.wide(a));
            } finally {
                rotating = false;
            }
        } catch (Throwable t) {
            Diag.log("beauty", "旋转重排失败：" + t);
        }
    }

    /**
     * 旋转重排后把预览画布的状态层接回来：
     * 有图 → 收起状态层并贴回当前位图；正在加载 / 没图 / 打不开 → 重建对应的状态层。
     */
    private void restorePreviewState(boolean hasImage) {
        try {
            if (hasImage) {
                hidePreviewState();
                refreshPreviewImage();
                return;
            }
            if (loading) {
                showPreviewState(-1, "正在加载照片…", null, null, null);
            } else if (loadFailed) {
                showPreviewState(M3Icon.WARNING, "这张照片打不开",
                        "换一张试试", "换一张",
                        new View.OnClickListener() {
                            @Override public void onClick(View v) { showPicker(); }
                        });
            } else {
                showPreviewState(M3Icon.PHOTO, "还没有可美化的照片",
                        "从相册选一张，或等相机传来成片", "选择照片",
                        new View.OnClickListener() {
                            @Override public void onClick(View v) { showPicker(); }
                        });
            }
        } catch (Throwable ignored) { }
    }

    /**
     * Ui.panes 的宽屏分支里左右栏是 wrap 高度；预览区要占满，
     * 这里把两栏改成 match parent（只在宽屏分支调用）。
     */
    private static void fillHeight(View v) {
        try {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp != null && lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
                v.setLayoutParams(lp);
            }
        } catch (Throwable ignored) { }
    }

    // ================= 手动精修 / 液化二级窗口 =================

    private void openStudioWindow() {
        if (root == null || loading || saving) return;
        if (studioWin != null) return;
        if (prevW <= 0 || prevH <= 0 || ((shownBmp == null || shownBmp.isRecycled())
                && (prevOrigBmp == null || prevOrigBmp.isRecycled()))) {
            snack("还没有可精修的图片");
            return;
        }
        final boolean reopenSession = studioBackup != null;
        if (!reopenSession) {
            studioBackup = studio.copy();
            stUndo.clear();
            stBrushMode = 0;
            stScale = 1f; stPanX = 0f; stPanY = 0f;
        }
        stLastX = stLastY = -1f; stMulti = false;
        studioWin = new FrameLayout(a);
        studioWin.setBackgroundColor(M3.BG);
        studioWin.setClickable(true);
        studioWin.setFocusable(true);
        LinearLayout col = Ui.vbox(a);
        Ui.AppBar bar = Ui.appBar(a, "手动精修 · 液化", new Runnable() {
            @Override public void run() { closeStudioWindow(false); }
        });
        bar.addText("取消", v -> closeStudioWindow(false));
        bar.addText("应用", v -> closeStudioWindow(true));
        col.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout canvas = new FrameLayout(a);
        canvas.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        studioIv = new ImageView(a);
        studioIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        canvas.addView(studioIv, new FrameLayout.LayoutParams(-1, -1));
        stCursor = new StudioCursor(a);
        canvas.addView(stCursor, new FrameLayout.LayoutParams(-1, -1));
        View touch = new View(a);
        touch.setClickable(true);
        canvas.addView(touch, new FrameLayout.LayoutParams(-1, -1));
        touch.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, final android.view.MotionEvent e) {
                return studioTouch(v, e);
            }
        });
        col.addView(canvas, Ui.lpWeight(-1, 0, 1f));

        LinearLayout panel = Ui.vbox(a);
        panel.setBackgroundColor(M3.SURFACE);
        panel.addView(Ui.hairline(a), new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(a, 1))));
        int pad = Ui.dp(a, Ui.S4);
        Ui.Segmented seg = new Ui.Segmented(a, new String[]{"液化", "修复", "保护", "提亮", "压暗"}, stBrushMode,
                new Ui.OnSeg() {
                    @Override public void onSelected(int i) {
                        stBrushMode = i;
                        updateStudioTip();
                    }
                });
        panel.addView(seg.view, new LinearLayout.LayoutParams(-1, -2));
        Ui.Slider sizeSlider = new Ui.Slider(a, "笔径", "", 2, 60, 1, brushSize, new Ui.OnSlider() {
            @Override public void onChanged(int v, boolean user) {
                if (user) { brushSize = v; if (stCursor != null) stCursor.invalidate(); }
            }
        });
        panel.addView(sizeSlider.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        Ui.Slider strengthSlider = new Ui.Slider(a, "力度", "%", 5, 100, 5, stStrength, new Ui.OnSlider() {
            @Override public void onChanged(int v, boolean user) {
                if (user) stStrength = v;
            }
        });
        panel.addView(strengthSlider.view, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        stTip = Ui.caption(a, "");
        panel.addView(stTip, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        LinearLayout acts = Ui.hbox(a);
        TextView undoBtn = Ui.button(a, "撤回一笔", Ui.BTN_GHOST, v -> undoStudioStroke());
        undoBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
        undoBtn.setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0);
        TextView clearBtn = Ui.button(a, "清空全部", Ui.BTN_GHOST, v -> {
            studio.points.clear(); studio.warp.clear(); stUndo.clear(); schedulePreview(20);
        });
        clearBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
        clearBtn.setPadding(Ui.dp(a, 4), 0, Ui.dp(a, 4), 0);
        acts.addView(undoBtn, Ui.lpWeight(0, Ui.dp(a, Ui.TOUCH), 1f));
        acts.addView(clearBtn, Ui.lpWeight(a, 0, Ui.dp(a, Ui.TOUCH), 1f, Ui.S2, 0, 0, 0));
        panel.addView(acts, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        int nav = 0;
        try {
            int id = a.getResources().getIdentifier("navigation_bar_height", "dimen", "android");
            if (id != 0) nav = a.getResources().getDimensionPixelSize(id);
        } catch (Throwable ignored) { }
        panel.setPadding(pad, Ui.dp(a, Ui.S2), pad, Ui.dp(a, Ui.S4) + nav);
        col.addView(panel, new LinearLayout.LayoutParams(-1, -2));
        studioWin.addView(col, new FrameLayout.LayoutParams(-1, -1));
        root.addView(studioWin, new FrameLayout.LayoutParams(-1, -1));
        updateStudioImage();
        updateStudioTip();
        snack("单指使用工具 · 双指缩放和平移");
    }

    private void updateStudioImage() {
        if (studioIv == null) return;
        Bitmap b = shownBmp != null && !shownBmp.isRecycled() ? shownBmp : prevOrigBmp;
        if (b != null && !b.isRecycled()) studioIv.setImageBitmap(b);
        applyStudioTransform();
    }

    private void applyStudioTransform() {
        if (studioIv == null) return;
        studioIv.setScaleX(stScale);
        studioIv.setScaleY(stScale);
        studioIv.setTranslationX(stPanX);
        studioIv.setTranslationY(stPanY);
        if (stCursor != null) stCursor.invalidate();
    }

    private void updateStudioTip() {
        if (stTip == null) return;
        String s;
        switch (stBrushMode) {
            case 0: s = "单指向任意方向推拉局部形状 · 双指缩放 / 平移"; break;
            case 1: s = "单指涂抹修复小瑕疵 · 双指缩放 / 平移"; break;
            case 2: s = "单指涂抹保护区域（最后用原图恢复）· 双指缩放 / 平移"; break;
            case 3: s = "单指涂抹提亮 · 双指缩放 / 平移"; break;
            default: s = "单指涂抹压暗 · 双指缩放 / 平移"; break;
        }
        stTip.setText(s);
    }

    private void closeStudioWindow(boolean apply) {
        if (studioWin == null) return;
        if (!apply && studioBackup != null) {
            studio = studioBackup;
        }
        studioBackup = null;
        try { root.removeView(studioWin); } catch (Throwable ignored) { }
        studioWin = null; studioIv = null; stCursor = null; stTip = null;
        stUndo.clear();
        stLastX = stLastY = -1f; stMulti = false;
        schedulePreview(20);
        snack(apply ? "已应用到当前照片" : "已取消本次手动精修");
    }

    private void undoStudioStroke() {
        if (stUndo.isEmpty()) { snack("没有可撤回的笔迹"); return; }
        int[] last = stUndo.remove(stUndo.size() - 1);
        if (last[0] == 0) {
            for (int i = 0; i < last[1] && !studio.points.isEmpty(); i++) {
                studio.points.remove(studio.points.size() - 1);
            }
        } else {
            for (int i = 0; i < last[1] && !studio.warp.isEmpty(); i++) {
                studio.warp.remove(studio.warp.size() - 1);
            }
        }
        schedulePreview(20);
    }

    private boolean studioTouch(View v, android.view.MotionEvent e) {
        final int action = e.getActionMasked();
        final int n = e.getPointerCount();
        final int W = v.getWidth(), H = v.getHeight();
        if (W <= 0 || H <= 0 || prevW <= 0 || prevH <= 0) return true;
        final float base = Math.min(W / (float) prevW, H / (float) prevH) * stScale;
        if (action == android.view.MotionEvent.ACTION_DOWN) {
            stMulti = false;
            stStrokePoints = studio.points.size();
            stStrokeWarp = studio.warp.size();
            stLastX = stLastY = -1f;
            if (stCursor != null) stCursor.set(e.getX(), e.getY());
        }
        if (n >= 2) {
            if (!stMulti) {
                stMulti = true;
                while (studio.points.size() > stStrokePoints) studio.points.remove(studio.points.size() - 1);
                while (studio.warp.size() > stStrokeWarp) studio.warp.remove(studio.warp.size() - 1);
                stPrevDist = studioDist(e);
                stPrevMidX = studioMid(e, true);
                stPrevMidY = studioMid(e, false);
                stLastX = stLastY = -1f;
                schedulePreview(20);
            } else if (action == android.view.MotionEvent.ACTION_MOVE) {
                float d = studioDist(e);
                float mx = studioMid(e, true), my = studioMid(e, false);
                if (stPrevDist > 1f && d > 1f) {
                    stScale = Math.max(1f, Math.min(6f, stScale * (d / stPrevDist)));
                }
                stPanX += mx - stPrevMidX;
                stPanY += my - stPrevMidY;
                float maxX = Math.max(0f, (stScale - 1f) * W * 0.5f);
                float maxY = Math.max(0f, (stScale - 1f) * H * 0.5f);
                stPanX = Math.max(-maxX, Math.min(maxX, stPanX));
                stPanY = Math.max(-maxY, Math.min(maxY, stPanY));
                stPrevDist = d;
                stPrevMidX = mx;
                stPrevMidY = my;
                applyStudioTransform();
            }
            if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
                stMulti = false;
                if (stCursor != null) stCursor.clear();
            }
            return true;
        }
        if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
            if (!stMulti) {
                if (studio.points.size() > stStrokePoints) {
                    stUndo.add(new int[]{0, studio.points.size() - stStrokePoints});
                    schedulePreview(20);
                } else if (studio.warp.size() > stStrokeWarp) {
                    stUndo.add(new int[]{1, studio.warp.size() - stStrokeWarp});
                    schedulePreview(20);
                }
            }
            stMulti = false;
            stLastX = stLastY = -1f;
            if (stCursor != null) stCursor.clear();
            return true;
        }
        if (stMulti) return true;
        if (action == android.view.MotionEvent.ACTION_DOWN || action == android.view.MotionEvent.ACTION_MOVE) {
            if (stCursor != null) stCursor.set(e.getX(), e.getY());
            float nx = 0.5f + (e.getX() - W * 0.5f - stPanX) / (base * prevW);
            float ny = 0.5f + (e.getY() - H * 0.5f - stPanY) / (base * prevH);
            if (nx < 0f || nx > 1f || ny < 0f || ny > 1f) return true;
            studioBrushAt(nx, ny);
        }
        return true;
    }

    private static float studioDist(android.view.MotionEvent e) {
        float dx = e.getX(0) - e.getX(1), dy = e.getY(0) - e.getY(1);
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private static float studioMid(android.view.MotionEvent e, boolean xAxis) {
        return xAxis ? (e.getX(0) + e.getX(1)) * 0.5f : (e.getY(0) + e.getY(1)) * 0.5f;
    }

    private void studioBrushAt(float nx, float ny) {
        final float radius = brushSize * 0.00055f;
        if (stBrushMode == 0) {
            if (studio.warp.size() >= 1200) return;
            final float flowRadius = brushSize * 0.0014f;
            if (stLastX < 0f) { stLastX = nx; stLastY = ny; return; }
            float dnX = nx - stLastX, dnY = ny - stLastY;
            float pix = (float) Math.hypot(dnX * prevW, dnY * prevH);
            if (pix < 1.0f) return;
            // 力度衰减 + 单步上限：细拖只做很小的局部推拉，避免轻轻一划就变形过度
            float k = 0.45f * (stStrength / 100f);
            float pushX = dnX * k, pushY = dnY * k;
            float plen = (float) Math.hypot(pushX, pushY);
            float cap = 0.012f * (stStrength / 100f) * 2f;
            if (plen > cap && plen > 1e-6f) { pushX = pushX / plen * cap; pushY = pushY / plen * cap; }
            studio.warp.add(new float[]{stLastX, stLastY, pushX, pushY, flowRadius});
            stLastX = nx; stLastY = ny;
            schedulePreview(65);
        } else {
            if (studio.points.size() >= 512) return;
            boolean first = stLastX < 0f;
            if (!first) {
                float dx = (nx - stLastX) * prevW, dy = (ny - stLastY) * prevH;
                if (Math.hypot(dx, dy) <= radius * Math.min(prevW, prevH) * 0.6f) return;
            }
            studio.points.add(new float[]{nx, ny, radius, stBrushMode, first ? 1 : 0});
            stLastX = nx; stLastY = ny;
            schedulePreview(80);
        }
    }

    private final class StudioCursor extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float x = -1f, y = -1f;
        StudioCursor(android.content.Context c) {
            super(c);
            p.setStyle(Paint.Style.STROKE);
            p.setColor(Ui.alpha(M3.PRIMARY, 0.92f));
            p.setStrokeWidth(Math.max(1f, 1.5f * den));
            setWillNotDraw(false);
        }
        void set(float x, float y) { this.x = x; this.y = y; invalidate(); }
        void clear() { x = -1f; y = -1f; invalidate(); }
        @Override protected void onDraw(Canvas cv) {
            if (x < 0f || prevW <= 0 || prevH <= 0 || getWidth() <= 0 || getHeight() <= 0) return;
            float viewScale = Math.min(getWidth() / (float) prevW, getHeight() / (float) prevH) * stScale;
            float r = Math.max(4f, (stBrushMode == 0 ? brushSize * 0.0014f : brushSize * 0.00055f) * Math.min(prevW, prevH) * viewScale);
            cv.drawCircle(x, y, r, p);
            cv.drawCircle(x, y, Math.max(1f, 1.5f * den), p);
        }
    }

    private void paintPickFaceBtn() {
        if (pickFaceBtn == null) return;
        String label;
        if (pickingPerson) label = "选脸中";
        else if (faceEditActive && selFace >= 0) label = "脸" + (selFace + 1) + "·" + shortGender(effectiveGender(selFace));
        else label = "选脸";
        pickFaceBtn.setText(label);
        boolean on = pickingPerson || faceEditActive;
        if (pickFaceBtn instanceof Ui.Chip) ((Ui.Chip) pickFaceBtn).setOn(on);
        else pickFaceBtn.setTypeface(android.graphics.Typeface.create("sans-serif",
                on ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL));
    }

    private static String shortGender(int g) {
        return g == com.fish.lumixhdr.Gender.MALE ? "男"
                : (g == com.fish.lumixhdr.Gender.FEMALE ? "女" : "未识别");
    }

    /** 这张脸当前认定的性别：选脸里人工改过优先，否则用自动识别结果。 */
    private int effectiveGender(int idx) {
        java.util.List<SlimFit.Geom> gs = geomsOf(facePrev);
        if (idx < 0 || idx >= gs.size() || prevW <= 0 || prevH <= 0) return com.fish.lumixhdr.Gender.UNKNOWN;
        try {
            PortraitStudio.FaceSet fs = studio.findFace(gs.get(idx), prevW, prevH);
            if (fs != null && fs.gender >= 0) return fs.gender;
        } catch (Throwable ignored) { }
        return idx < faceGenders.length ? faceGenders[idx] : com.fish.lumixhdr.Gender.UNKNOWN;
    }

    private void cancelPick() {
        pickGen++;
        pickLoading = false;
        pickCandidates = java.util.Collections.emptyList();
        if (faceOverlay != null) faceOverlay.invalidate();
    }

    private void togglePickFace() {
        if (loading || saving) return;
        pickingPerson = !pickingPerson;
        brushMode = 0;
        paintPickFaceBtn();
        if (pickingPerson) {
            if (splitOn) toggleSplit();
            requestPickCandidates();
            snack("点按要单独设置的那张脸");
        } else {
            cancelPick();
            snack("已取消选脸");
        }
        if (faceOverlay != null) faceOverlay.invalidate();
    }

    /** 进入选脸模式后先检测并显示全部候选脸，而不是等点下去才出现框。 */
    private void requestPickCandidates() {
        final Bitmap bmp = prevOrigBmp;
        final int ticket = ++pickGen;
        pickCandidates = java.util.Collections.emptyList();
        pickLoading = false;
        if (bmp == null || bmp.isRecycled() || prevW <= 0) {
            if (faceOverlay != null) faceOverlay.invalidate();
            return;
        }
        pickLoading = true;
        if (faceOverlay != null) faceOverlay.invalidate();
        new Thread(new Runnable() {
            @Override public void run() {
                final java.util.ArrayList<SlimFit.Geom> found = new java.util.ArrayList<>();
                try {
                    FaceFind.Found f = FaceFind.find(bmp, a, -1, -1);
                    if (f != null) {
                        if (f.geoms != null) for (SlimFit.Geom g : f.geoms) if (g != null) found.add(g);
                        if (found.isEmpty() && f.geom != null) found.add(f.geom);
                    }
                } catch (Throwable ignored) { }
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (ticket != pickGen || !pickingPerson || root == null) return;
                        pickLoading = false;
                        pickCandidates = found;
                        if (faceOverlay != null) faceOverlay.invalidate();
                        if (found.isEmpty()) snack("没有检测到可选的人脸");
                    }
                });
            }
        }, "BeautyPickFaces").start();
    }

    /** 预览上的人脸框：标出正在处理的人脸；选脸模式提示可点选。 */
    private final class FaceOverlay extends View {
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint badge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hintBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arrow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
        FaceOverlay(android.content.Context c) {
            super(c);
            stroke.setStyle(Paint.Style.STROKE);
            fill.setStyle(Paint.Style.FILL);
            badge.setStyle(Paint.Style.FILL);
            hintBg.setStyle(Paint.Style.FILL);
            arrow.setStyle(Paint.Style.STROKE);
            dot.setStyle(Paint.Style.FILL);
            outline.setStyle(Paint.Style.STROKE);
            label.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD));
        }
        @Override protected void onDraw(Canvas cv) {
            try {
                float den = getResources().getDisplayMetrics().density;
                float sden = getResources().getDisplayMetrics().scaledDensity;
                float strokeW = Math.max(1f, 2f * den);
                stroke.setStrokeWidth(strokeW);
                stroke.setColor(Ui.alpha(M3.PRIMARY, 0.92f));
                fill.setColor(Ui.alpha(M3.PRIMARY, 0.07f));
                badge.setColor(Ui.alpha(M3.PRIMARY, 0.95f));
                label.setColor(M3.ON_PRIMARY);
                label.setTextSize(11.5f * sden);
                Paint.FontMetrics fm = label.getFontMetrics();
                float badgeH = fm.descent - fm.ascent + 7f * den;
                float padH = 6f * den;

                if (pickingPerson) {
                    String tip = pickLoading ? "正在识别人脸…"
                            : (pickCandidates.isEmpty() ? "未检测到可选人脸" : "正在选脸 · 点按要单独设置的那张脸");
                    label.setTextSize(12f * sden);
                    float tw = label.measureText(tip);
                    float bw = tw + 20f * den, bh = label.getFontMetrics().descent - label.getFontMetrics().ascent + 10f * den;
                    float bx = Math.max(8f * den, (getWidth() - bw) * 0.5f);
                    float by = 10f * den;
                    hintBg.setColor(Ui.alpha(M3.SURFACE_CONTAINER_HIGHEST, 0.92f));
                    cv.drawRoundRect(new android.graphics.RectF(bx, by, bx + bw, by + bh), Ui.dp(a, Ui.R_BTN), Ui.dp(a, Ui.R_BTN), hintBg);
                    label.setColor(M3.ON_SURFACE);
                    cv.drawText(tip, bx + 10f * den, by + 5f * den - label.getFontMetrics().ascent, label);
                    label.setColor(M3.ON_PRIMARY);
                    label.setTextSize(11.5f * sden);
                    fm = label.getFontMetrics();
                    badgeH = fm.descent - fm.ascent + 7f * den;
                }

                if (prevW <= 0 || prevH <= 0) return;
                float sx = previewBoxW / prevW, sy = previewBoxH / prevH;
                float scale = (fillMode ? Math.max(sx, sy) : Math.min(sx, sy)) * zoomScale;
                if (scale <= 0f) return;
                float ox = previewBoxW * 0.5f + panX;
                float oy = previewBoxH * 0.5f + panY;

                // 塑形可视化：切到「塑形」分组时在预览上叠加真实位移箭头（含 AI 面部流畅）
                if (curGroup == 1 && overlayFields != null && !overlayFields.isEmpty()) {
                    arrow.setColor(Ui.alpha(M3.SAFELIGHT, 0.95f));
                    arrow.setStrokeWidth(Math.max(1f, 1.3f * den));
                    dot.setColor(Ui.alpha(M3.SAFELIGHT, 0.95f));
                    outline.setColor(Ui.alpha(M3.SAFELIGHT, 0.30f));
                    outline.setStrokeWidth(Math.max(1f, den));
                    float stepView = 18f * den;
                    float stepWork = Math.max(5f, stepView / scale);
                    for (SlimFit.Field fld : overlayFields) {
                        if (fld == null) continue;
                        float fx0 = ox + (fld.bx0 - prevW * 0.5f) * scale;
                        float fy0 = oy + (fld.by0 - prevH * 0.5f) * scale;
                        float fx1 = ox + (fld.bx1 - prevW * 0.5f) * scale;
                        float fy1 = oy + (fld.by1 - prevH * 0.5f) * scale;
                        cv.drawRoundRect(new android.graphics.RectF(fx0, fy0, fx1, fy1),
                                6f * den, 6f * den, outline);
                        for (float wy = fld.by0 + stepWork * 0.5f; wy <= fld.by1; wy += stepWork) {
                            int y = Math.round(wy);
                            for (float wx = fld.bx0 + stepWork * 0.5f; wx <= fld.bx1; wx += stepWork) {
                                int x = Math.round(wx);
                                int dqx = fld.rawDx(x, y), dqy = fld.rawDy(x, y);
                                if (dqx == 0 && dqy == 0) continue;
                                float px0 = ox + (x - prevW * 0.5f) * scale;
                                float py0 = oy + (y - prevH * 0.5f) * scale;
                                float px1 = px0 + dqx * 0.0625f * scale;
                                float py1 = py0 + dqy * 0.0625f * scale;
                                float vlen = (float) Math.hypot(px1 - px0, py1 - py0);
                                if (vlen < 0.45f * den) continue;
                                cv.drawCircle(px0, py0, 1.2f * den, dot);
                                cv.drawLine(px0, py0, px1, py1, arrow);
                                float ang = (float) Math.atan2(py1 - py0, px1 - px0);
                                float ah = Math.min(6f * den, Math.max(2f * den, vlen * 0.55f));
                                cv.drawLine(px1, py1, px1 - (float) Math.cos(ang - 0.55f) * ah,
                                        py1 - (float) Math.sin(ang - 0.55f) * ah, arrow);
                                cv.drawLine(px1, py1, px1 - (float) Math.cos(ang + 0.55f) * ah,
                                        py1 - (float) Math.sin(ang + 0.55f) * ah, arrow);
                            }
                        }
                    }
                }

                boolean pickMode = pickingPerson;
                java.util.List<SlimFit.Geom> gs;
                if (pickMode) {
                    gs = pickCandidates != null ? pickCandidates : java.util.Collections.<SlimFit.Geom>emptyList();
                    if (gs.isEmpty()) return;
                } else {
                    if (facePrev == null || prevPlan == null) return;
                    gs = geomsOf(facePrev);
                    if (gs.isEmpty()) return;
                    boolean shapeShow = curGroup == 1 && overlayFields != null && !overlayFields.isEmpty();
                    if (gs.size() == 1 && !faceEditActive && !shapeShow) return;
                }
                float rad = 10f * den;
                for (int i = 0; i < gs.size(); i++) {
                    SlimFit.Geom g = gs.get(i);
                    if (g == null) continue;
                    float x0 = ox + (g.bx - prevW * 0.5f) * scale;
                    float y0 = oy + (g.by - prevH * 0.5f) * scale;
                    float x1 = ox + (g.bx + g.bw - prevW * 0.5f) * scale;
                    float y1 = oy + (g.by + g.bh - prevH * 0.5f) * scale;
                    if (x1 < x0) { float t = x0; x0 = x1; x1 = t; }
                    if (y1 < y0) { float t = y0; y0 = y1; y1 = t; }
                    android.graphics.RectF r = new android.graphics.RectF(x0, y0, x1, y1);
                    final boolean sel = !pickMode && faceEditActive && i == selFace;
                    if (sel) {
                        outline.setStrokeWidth(strokeW * 2f);
                        outline.setColor(M3.PRIMARY);
                        cv.drawRoundRect(r, rad, rad, outline);
                    }
                    cv.drawRoundRect(r, rad, rad, fill);
                    cv.drawRoundRect(r, rad, rad, stroke);
                    String text;
                    if (pickMode) text = "点这张";
                    else {
                        int gd = effectiveGender(i);
                        text = "脸" + (i + 1) + "·" + shortGender(gd) + (sel ? "·已选" : "");
                    }
                    float tw = label.measureText(text);
                    float bw = tw + padH * 2f;
                    float bx = Math.max(2f * den, Math.min(getWidth() - bw - 2f * den, x0));
                    float by = y0 - badgeH - 2f * den;
                    if (by < 2f * den) by = y0 + 2f * den;
                    if (by + badgeH > getHeight() - 2f * den) by = Math.max(2f * den, y1 - badgeH - 2f * den);
                    cv.drawRoundRect(new android.graphics.RectF(bx, by, bx + bw, by + badgeH),
                            6f * den, 6f * den, badge);
                    cv.drawText(text, bx + padH, by + 3.5f * den - fm.ascent, label);
                }
            } catch (Throwable ignored) { }
        }
    }

    /** 预览区：纯黑画布 + 适应预览 + 单指拖动 + 双击回中 + 状态层（空/加载/失败） */
    private FrameLayout buildPreview() {
        final FrameLayout pv = new FrameLayout(a);
        pv.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        previewBox = pv;

        preview = new ImageView(a);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        pv.addView(preview, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 可拖动前后分屏：裁切容器的宽度 = 分隔线位置，里面的原图视图保持整幅画布尺寸
        // 并跟着平移 / 缩放，所以分隔线两侧的像素严格对齐（左原图、右效果）。
        splitClip = new FrameLayout(a);
        splitClip.setVisibility(View.GONE);
        splitOrig = new ImageView(a);
        splitOrig.setScaleType(ImageView.ScaleType.FIT_CENTER);
        splitClip.addView(splitOrig, new FrameLayout.LayoutParams(-1, -1));
        pv.addView(splitClip, new FrameLayout.LayoutParams(0, -1, Gravity.START));

        splitLine = new View(a);
        splitLine.setBackgroundColor(M3.ON_SURFACE);
        splitLine.setVisibility(View.GONE);
        pv.addView(splitLine, new FrameLayout.LayoutParams(
                Math.max(1, Ui.dp(a, 2)), -1, Gravity.START));

        // 人脸框叠加层：多人 / 选脸时直接标出正在处理的是哪张脸
        faceOverlay = new FaceOverlay(a);
        pv.addView(faceOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        pv.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                 int ol, int ot, int orr, int ob) {
                previewBoxW = r - l;
                previewBoxH = b - t;
                clampPan();
                applyPreviewPan();
                applySplitLayout();
            }
        });
        final android.view.GestureDetector gd = new android.view.GestureDetector(a,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDown(android.view.MotionEvent e) { return true; }
                    @Override public boolean onScroll(android.view.MotionEvent e1,
                                                      android.view.MotionEvent e2, float dx, float dy) {
                        // 双指移动是缩放，不能当平移
                        if (e2.getPointerCount() >= 2) return false;
                        panPreview(-dx, -dy);
                        return true;
                    }
                    @Override public boolean onDoubleTap(android.view.MotionEvent e) {
                        float cx = previewBoxW * 0.5f, cy = previewBoxH * 0.5f;
                        float fx = e.getX() - cx, fy = e.getY() - cy;
                        if (zoomScale > 1.01f) {
                            zoomScale = 1f; panX = 0f; panY = 0f;
                        } else {
                            zoomScale = 2.5f;
                            // 以双击点为中心放大（该点保持不动）
                            panX = fx * (1f - zoomScale);
                            panY = fy * (1f - zoomScale);
                        }
                        clampPan();
                        applyPreviewPan();
                        return true;
                    }
                });
        // v29：双指缩放（用户要求：图片太小看不清细节）；v80：以捏合焦点为锚点缩放（同图库编辑器）
        final android.view.ScaleGestureDetector sgd = new android.view.ScaleGestureDetector(a,
                new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override public boolean onScale(android.view.ScaleGestureDetector d) {
                        float os = zoomScale;
                        float ns = os * d.getScaleFactor();
                        if (ns < 1f) ns = 1f;
                        if (ns > 6f) ns = 6f;
                        if (ns != os) {
                            float r = ns / os;
                            float cx = previewBoxW * 0.5f, cy = previewBoxH * 0.5f;
                            float fx = d.getFocusX() - cx, fy = d.getFocusY() - cy;
                            panX = panX * r + fx * (1f - r);
                            panY = panY * r + fy * (1f - r);
                            zoomScale = ns;
                            clampPan();
                            applyPreviewPan();
                        }
                        return true;
                    }
                });
        pv.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, android.view.MotionEvent e) {
                // 分屏开着时，落在分隔线附近的那一下是拖分隔线，不交给平移 / 缩放
                if (splitOn) {
                    int act = e.getActionMasked();
                    if (act == android.view.MotionEvent.ACTION_DOWN) {
                        splitDragging = Math.abs(e.getX() - splitFrac * previewBoxW) <= Ui.dp(a, 28);
                    } else if (act == android.view.MotionEvent.ACTION_UP
                            || act == android.view.MotionEvent.ACTION_CANCEL) {
                        splitDragging = false;
                    }
                    if (splitDragging) {
                        if (act == android.view.MotionEvent.ACTION_DOWN
                                || act == android.view.MotionEvent.ACTION_MOVE) {
                            splitFrac = Math.max(0.02f,
                                    Math.min(0.98f, e.getX() / Math.max(1f, previewBoxW)));
                            applySplitLayout();
                        }
                        return true;
                    }
                }
                // v33：两个 detector 都必须接收【全部】事件。
                // 上一版按指针数分流，导致 ScaleGestureDetector 收不到 ACTION_DOWN，
                // 手势永远不初始化 → 捏合和双击全废。
                boolean canBrush = brushMode != 0 && controlsOn && prevPlan != null;
                if ((pickingPerson || canBrush) && !splitOn && !loading && !saving) {
                    sgd.onTouchEvent(e);
                    return handlePortraitTouch(e);
                }
                sgd.onTouchEvent(e);
                gd.onTouchEvent(e);
                return true;
            }
        });

        // 状态层：空态 / 加载态 / 失败态（画布上给明确出口）
        previewState = new FrameLayout(a);
        pv.addView(previewState, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 左上角小胶囊：按住看原图
        TextView peek = overlayPill("按住看原图");
        peek.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, android.view.MotionEvent e) {
                try {
                    int act = e.getActionMasked();
                    if (act == android.view.MotionEvent.ACTION_DOWN) {
                        peeking = true;
                        if (prevOrigBmp != null && !prevOrigBmp.isRecycled() && preview != null) {
                            preview.setImageBitmap(prevOrigBmp);
                        }
                        v.setAlpha(0.6f);
                    } else if (act == android.view.MotionEvent.ACTION_UP
                            || act == android.view.MotionEvent.ACTION_CANCEL) {
                        peeking = false;
                        refreshPreviewImage();
                        v.setAlpha(1f);
                    }
                } catch (Throwable ignored) { }
                return true;
            }
        });
        FrameLayout.LayoutParams pkp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        pkp.leftMargin = Ui.dp(a, Ui.S3);
        pkp.topMargin = Ui.dp(a, Ui.S3);
        pv.addView(peek, pkp);

        // 右上角工具：分屏对比 / 适应·填充
        LinearLayout pvTools = Ui.hbox(a);
        splitPill = overlayPill("分屏对比");
        splitPill.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleSplit(); }
        });
        pvTools.addView(splitPill, Ui.lpMargin(a, -2, -2, 0, 0, Ui.S2, 0));
        fitPill = overlayPill("适应");
        fitPill.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                fillMode = !fillMode;
                applyFitMode();
            }
        });
        pvTools.addView(fitPill, Ui.lp(-2, -2));
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        tlp.rightMargin = Ui.dp(a, Ui.S3);
        tlp.topMargin = Ui.dp(a, Ui.S3);
        pv.addView(pvTools, tlp);

        // 直方图：与编辑器同一套观感
        previewHistogram = new com.fish.lumixhub.HistogramView(a);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                Ui.dp(a, 124), Ui.dp(a, 58), Gravity.TOP | Gravity.END);
        hlp.rightMargin = Ui.dp(a, Ui.S3);
        hlp.topMargin = Ui.dp(a, Ui.S3) + Ui.dp(a, 40);
        previewHistogram.setTranslucent(true);
        if(twoPane())pv.addView(previewHistogram, hlp);

        // 底部左边：文件名 + 状态（一行一条小字）
        LinearLayout info = Ui.vbox(a);
        info.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2));
        nameTxt = Ui.text(a, "正在找最近一张成片…", 13, M3.ON_SURFACE, true);
        nameTxt.setSingleLine(true);
        nameTxt.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        statusTxt = Ui.text(a, "", 11, M3.ON_SURFACE_VARIANT, false);
        statusTxt.setSingleLine(true);
        statusTxt.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(nameTxt, Ui.lp(-1, -2));
        info.addView(statusTxt, Ui.lpMargin(a, -1, -2, 0, 2, 0, 0));
        info.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER, Ui.R_M));
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START);
        ilp.leftMargin = Ui.dp(a, Ui.S2);
        ilp.rightMargin = Ui.dp(a, 88);
        ilp.bottomMargin = Ui.dp(a, Ui.S2);
        pv.addView(info, ilp);

        // 右下角：换图（换一张照片的出口）
        TextView pick = Ui.button(a, "换图", Ui.BTN_SECONDARY, Ui.TOUCH, new View.OnClickListener() {
            @Override public void onClick(View v) { showPicker(); }
        });
        FrameLayout.LayoutParams pklp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        pklp.rightMargin = Ui.dp(a, Ui.S3);
        pklp.bottomMargin = Ui.dp(a, Ui.S3);
        if(projectResult==null)pv.addView(pick, pklp);
        return pv;
    }

    /**
     * 预览画布状态层：icon < 0 表示加载态，否则是空态 / 失败态。
     * 每一种状态都给出明确出口（换图 / 选照片）。
     */
    private void showPreviewState(int icon, String title, String sub, String actionText,
                                  View.OnClickListener l) {
        if (previewState == null) return;
        try {
            previewState.removeAllViews();
            previewState.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
            previewState.setVisibility(View.VISIBLE);
            View content;
            if (icon >= 0) {
                content = Ui.empty(a, icon, title, sub, actionText, l);
            } else {
                LinearLayout box = Ui.vbox(a);
                box.setGravity(Gravity.CENTER_HORIZONTAL);
                box.addView(Ui.progress(a, true), Ui.lp(-1, Ui.dp(a, 4)));
                box.addView(Ui.body(a, title), Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
                if (sub != null && sub.length() > 0) {
                    box.addView(Ui.caption(a, sub), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
                }
                content = box;
            }
            previewState.addView(content, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        } catch (Throwable ignored) { }
    }

    /** 收起状态层（照片已就绪）。 */
    private void hidePreviewState() {
        if (previewState == null) return;
        try {
            previewState.removeAllViews();
            previewState.setBackgroundColor(0x00000000);
            previewState.setVisibility(View.GONE);
        } catch (Throwable ignored) { }
    }

    /** 预览画布上的小胶囊（深灰底 + 细描边）。 */
    private TextView overlayPill(String s) {
        TextView t = Ui.text(a, s, 11, M3.ON_SURFACE, false);
        t.setGravity(Gravity.CENTER);
        t.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2));
        t.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGH, Ui.R_BTN));
        t.setClickable(true);
        return t;
    }

    private void panPreview(float dx, float dy) {
        panX += dx;
        panY += dy;
        clampPan();
        applyPreviewPan();
    }

    /** 拖动范围限制在图片边界内（适配后没有可拖余量时自动归零） */
    private void clampPan() {
        float bw = previewBoxW, bh = previewBoxH;
        if (bw <= 0f || bh <= 0f) return;
        // v29：可平移范围随缩放放大
        float overX = Math.max(0f, (zoomScale - 1f) * bw * 0.5f);
        float overY = Math.max(0f, (zoomScale - 1f) * bh * 0.5f);
        if (panX > overX) panX = overX;
        if (panX < -overX) panX = -overX;
        if (panY > overY) panY = overY;
        if (panY < -overY) panY = -overY;
    }

    private void applyPreviewPan() {
        if (preview == null) return;
        if (faceOverlay != null) faceOverlay.invalidate();
        preview.setTranslationX(panX);
        preview.setTranslationY(panY);
        preview.setScaleX(zoomScale);
        preview.setScaleY(zoomScale);
        if (splitOrig != null && splitOn) {
            splitOrig.setTranslationX(panX);
            splitOrig.setTranslationY(panY);
            splitOrig.setScaleX(zoomScale);
            splitOrig.setScaleY(zoomScale);
        }
    }

    /** 适应 / 填充：预览与分屏里的原图必须同一个缩放类型，否则两侧对不齐。 */
    private void applyFitMode() {
        try {
            android.widget.ImageView.ScaleType st = fillMode
                    ? android.widget.ImageView.ScaleType.CENTER_CROP
                    : android.widget.ImageView.ScaleType.FIT_CENTER;
            if (preview != null) preview.setScaleType(st);
            if (splitOrig != null) splitOrig.setScaleType(st);
            if (fitPill != null) fitPill.setText(fillMode ? "填充" : "适应");
            clampPan();
            applyPreviewPan();
        } catch (Throwable ignored) { }
    }

    /** 开 / 关可拖动前后分屏。 */
    private void toggleSplit() {
        try {
            if (!splitOn && (prevOrigBmp == null || prevOrigBmp.isRecycled())) {
                snack("还没有原图可以对比");
                return;
            }
            splitOn = !splitOn;
            if (splitPill != null) splitPill.setText(splitOn ? "退出分屏" : "分屏对比");
            if (splitClip != null) splitClip.setVisibility(splitOn ? View.VISIBLE : View.GONE);
            if (splitLine != null) splitLine.setVisibility(splitOn ? View.VISIBLE : View.GONE);
            if (splitOn && splitOrig != null && prevOrigBmp != null) {
                splitOrig.setImageBitmap(prevOrigBmp);
            }
            applySplitLayout();
        } catch (Throwable ignored) { }
    }

    /** 分屏几何：裁切容器宽 = 分隔线位置；里面的原图保持整幅画布尺寸。 */
    private void applySplitLayout() {
        try {
            if (splitClip == null || splitOrig == null || splitLine == null) return;
            int bw = (int) previewBoxW, bh = (int) previewBoxH;
            if (bw <= 0 || bh <= 0) return;
            int x = Math.max(0, Math.min(bw, Math.round(splitFrac * bw)));
            FrameLayout.LayoutParams clp = (FrameLayout.LayoutParams) splitClip.getLayoutParams();
            clp.width = splitOn ? x : 0;
            clp.height = bh;
            splitClip.setLayoutParams(clp);

            FrameLayout.LayoutParams olp = (FrameLayout.LayoutParams) splitOrig.getLayoutParams();
            olp.width = bw;
            olp.height = bh;
            splitOrig.setLayoutParams(olp);
            splitOrig.setTranslationX(panX);
            splitOrig.setTranslationY(panY);
            splitOrig.setScaleX(zoomScale);
            splitOrig.setScaleY(zoomScale);

            FrameLayout.LayoutParams llp = (FrameLayout.LayoutParams) splitLine.getLayoutParams();
            llp.width = Math.max(1, Ui.dp(a, 2));
            llp.height = bh;
            llp.leftMargin = Math.max(0, x - Ui.dp(a, 1));
            splitLine.setLayoutParams(llp);
        } catch (Throwable ignored) { }
    }

    /**
     * 自动化状态条（紧凑一行，固定 44dp）。
     *
     * <p>v82：这里原来是一张占地方的大卡（状态点 + 标题 + 一句长说明 + 进度条 + 三个开关胶囊），
     * 手机竖屏时把预览和参数区挤得没法用。现在只留一条极简状态条：状态点 + 「自动化」 +
     * 一句极短状态 + 「设置」入口；会改状态的那三个开关（批量美颜 / 自动保存 / 删除原片）
     * 全部收进二级菜单（{@link #buildBatchSettings}），功能一个不少。</p>
     */
    private View buildBatchBar() {
        FrameLayout holder = new FrameLayout(a);
        holder.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER, Ui.R_M));
        holder.setClipToOutline(true);
        batchBar = holder;

        LinearLayout row = Ui.hbox(a);
        row.setPadding(Ui.dp(a, Ui.S3), 0, Ui.dp(a, Ui.S2), 0);

        batchDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        row.addView(batchDot, Ui.lpMargin(a, Ui.dp(a, 8), Ui.dp(a, 8), 0, 0, Ui.S2, 0));

        row.addView(Ui.h3(a, "自动化"), Ui.lp(-2, -2));

        // 短状态：最多一行；原来那句长说明挪到二级菜单里
        batchState = Ui.oneLine(Ui.caption(a, "批量美颜 · 关"));
        batchState.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        row.addView(batchState, Ui.lpWeight(a, 0, -2, 1f, Ui.S2, 0, 0, 0));

        TextView set = Ui.textAction(a, "设置", new View.OnClickListener() {
            @Override public void onClick(View v) { toggleBatchSettings(); }
        });
        set.setGravity(Gravity.CENTER);
        row.addView(set, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), Ui.S2, 0, 0, 0));

        holder.addView(row, new FrameLayout.LayoutParams(-1, -1));

        // 队列进度贴在状态条底边，不额外占高度
        batchProgress = Ui.progress(a, true);
        batchProgress.setVisibility(View.GONE);
        holder.addView(batchProgress,
                new FrameLayout.LayoutParams(-1, Ui.dp(a, 4), Gravity.BOTTOM));
        return holder;
    }

    /** 批量设置做成遮罩上的二级面板：不挤压预览与参数区，内容超长可滚动。 */
    private void buildBatchOverlay(boolean side) {
        batchOverlay = null; batchScroll = null; batchSettings = null;
        FrameLayout ov = new FrameLayout(a);
        ov.setBackgroundColor(0xB3000000);
        ov.setClickable(true);
        ov.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggleBatchSettings(); }
        });
        LinearLayout card = (LinearLayout) buildBatchSettings();
        card.setVisibility(View.VISIBLE);
        card.setClickable(true);
        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { }
        });
        ScrollView sv = new ScrollView(a);
        sv.setFillViewport(false);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setClipToPadding(false);
        sv.addView(card, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                side ? Ui.dp(a, 560) : ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        int m = Ui.dp(a, side ? Ui.S4 : Ui.S3);
        lp.topMargin = m; lp.bottomMargin = m;
        if (!side) { lp.leftMargin = Ui.dp(a, Ui.S2); lp.rightMargin = Ui.dp(a, Ui.S2); }
        ov.addView(sv, lp);
        ov.setVisibility(View.GONE);
        root.addView(ov, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        batchOverlay = ov;
        batchScroll = sv;
    }

    /** 批量美颜设置卡（放在遮罩二级面板里）。 */
    private View buildBatchSettings() {
        LinearLayout card = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_L, Ui.S4);
        batchSettings = card;
        LinearLayout head = Ui.hbox(a);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.h3(a, "自动化设置"), Ui.lpWeight(a, 0, -2, 1f, 0, 0, 0, 0));
        head.addView(Ui.textAction(a, "关闭", new View.OnClickListener() {
            @Override public void onClick(View v) { toggleBatchSettings(); }
        }), Ui.lp(-2, Ui.dp(a, Ui.TOUCH)));
        card.addView(head, Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S2));
        // 大卡删掉后，那句长状态说明挪到这里（状态条上只留一句极短状态）
        batchDetail = Ui.oneLine(Ui.caption(a, "批量美颜已关闭 · 新照片不自动处理"));
        card.addView(batchDetail, Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S2));

        swAuto = new Ui.SwitchRow(a, "批量自动美颜", "导入一批照片后后台排队逐张处理", autoEnabled,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton btn, boolean checked) {
                        if (syncing) return;
                        autoEnabled = checked;
                        persistAutoPrefs();
                        // 与原来的「批量美颜」胶囊一致：给一句反馈
                        if (statusTxt != null) {
                            statusTxt.setText(autoEnabled
                                    ? "自动美化已开启：新照片会自动另存一份美化版"
                                    : "自动美化已关闭：新照片不会被自动处理");
                        }
                    }
                });
        swDel = new Ui.SwitchRow(a, "美化后删除手机原片", "只删手机里那份，相机机身不受影响", delOriginalOn,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton btn, boolean checked) {
                        if (syncing) return;
                        if (checked && !delOriginalOn) {
                            // 删除原片不可恢复：先拨回去，用户确认后才真正打开
                            syncing = true;
                            try { btn.setChecked(false); } catch (Throwable ignored) { }
                            syncing = false;
                            confirmDeleteOriginal();
                            return;
                        }
                        delOriginalOn = checked;
                        persistAutoPrefs();
                        if (statusTxt != null) {
                            statusTxt.setText(delOriginalOn
                                    ? "美化成功后删除手机原片（相机里的不删）"
                                    : "保留手机原片");
                        }
                    }
                });
        swSave = new Ui.SwitchRow(a, "自动保存", "加载完成后直接输出，无需手动保存", autoSaveOn,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton btn, boolean checked) {
                        if (syncing) return;
                        autoSaveOn = checked;
                        persistAutoPrefs();
                        // 与原来的「自动保存」胶囊一致：打开后马上把这张输出掉
                        if (autoSaveOn) maybeAutoSave();
                        if (statusTxt != null) {
                            statusTxt.setText(autoSaveOn
                                    ? "自动保存已开启：加载完会自动输出「原名-美化.jpg」"
                                    : "自动保存已关闭：需要手动点「保存」");
                        }
                    }
                });
        swHdr = new Ui.SwitchRow(a, "HDR 成片也自动美颜", "原片保留，不参与删除开关", hdrBeautyOn,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton btn, boolean checked) {
                        if (syncing) return;
                        hdrBeautyOn = checked;
                        persistAutoPrefs();
                    }
                });
        card.addView(swAuto.view, Ui.lp(-1, -2));
        card.addView(swDel.view, Ui.lp(-1, -2));
        card.addView(swSave.view, Ui.lp(-1, -2));
        card.addView(swHdr.view, Ui.lp(-1, -2));
        card.addView(Ui.sectionTitle(a, "自动美颜 · 男女分别预设程度"));
        card.addView(Ui.caption(a, "仅用于自动 / 批量美颜；默认跟随当前（与旧行为一致）；不确定时按当前程度"),
                Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S1));
        card.addView(buildGenderRow("男士美颜程度", true), Ui.lp(-1, -2));
        card.addView(Ui.hairline(a), Ui.lpMargin(a, -1, 1, 0, Ui.S1, 0, Ui.S1));
        card.addView(buildGenderRow("女士美颜程度", false), Ui.lp(-1, -2));

        TextView runNow = Ui.button(a, "立即批量美颜（今天已有的照片）", Ui.BTN_SECONDARY,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        try {
                            int n = BeautyAuto.scanToday(a);
                            snack(n > 0 ? ("已加入 " + n + " 张，后台开始美颜") : "今天没有待处理的相机照片");
                        } catch (Throwable t) {
                            snack("启动失败：" + t);
                        }
                    }
                });
        card.addView(runNow, Ui.lpMargin(a, -1, Ui.dp(a, Ui.TOUCH), 0, Ui.S3, 0, 0));
        return card;
    }

    /** 自动美颜男女程度档位：-1 跟随当前 / 0 关 / 1..100 按比例 */
    private static final int[] GENDER_PCT_OPT = {-1, 0, 50, 75, 100};
    private static final String[] GENDER_PCT_NAMES = {"跟随当前", "关", "轻 50%", "中 75%", "满 100%"};
    private Ui.Chip[] genderMaleChips = new Ui.Chip[GENDER_PCT_OPT.length];
    private Ui.Chip[] genderFemaleChips = new Ui.Chip[GENDER_PCT_OPT.length];

    private View buildGenderRow(String title, boolean male) {
        LinearLayout box = Ui.vbox(a);
        box.addView(Ui.label(a, title), Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S1));
        LinearLayout row = Ui.hbox(a);
        Ui.Chip[] chips = new Ui.Chip[GENDER_PCT_OPT.length];
        int[] cur = BeautyAuto.getGenderPct(a);
        int now = male ? cur[0] : cur[1];
        for (int i = 0; i < GENDER_PCT_OPT.length; i++) {
            final int val = GENDER_PCT_OPT[i];
            final boolean isMale = male;
            Ui.Chip c = Ui.chip(a, GENDER_PCT_NAMES[i], now == val);
            c.setTextSize(12f);
            c.setPadding(Ui.dp(a, 7), 0, Ui.dp(a, 7), 0);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    int[] p = BeautyAuto.getGenderPct(a);
                    if (isMale) p[0] = val; else p[1] = val;
                    BeautyAuto.setGenderPct(a, p[0], p[1]);
                    paintGenderPctChips();
                    snack((isMale ? "男士" : "女士") + "自动美颜程度：" + GENDER_PCT_NAMES[indexOfGenderOpt(val)]);
                }
            });
            chips[i] = c;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH));
            if (i > 0) lp.leftMargin = Ui.dp(a, 4);
            row.addView(c, lp);
        }
        if (male) genderMaleChips = chips; else genderFemaleChips = chips;
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(a);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setClipToPadding(false);
        hs.addView(row);
        box.addView(hs);
        return box;
    }

    private static int indexOfGenderOpt(int val) {
        for (int i = 0; i < GENDER_PCT_OPT.length; i++) if (GENDER_PCT_OPT[i] == val) return i;
        return 0;
    }

    private void paintGenderPctChips() {
        int[] cur = BeautyAuto.getGenderPct(a);
        for (int i = 0; i < GENDER_PCT_OPT.length; i++) {
            if (genderMaleChips != null && i < genderMaleChips.length && genderMaleChips[i] != null)
                genderMaleChips[i].setOn(cur[0] == GENDER_PCT_OPT[i]);
            if (genderFemaleChips != null && i < genderFemaleChips.length && genderFemaleChips[i] != null)
                genderFemaleChips[i].setOn(cur[1] == GENDER_PCT_OPT[i]);
        }
    }

    /** 展开 / 收起批量设置卡。 */
    private void toggleBatchSettings() {
        if (batchSettings == null && batchOverlay == null) return;
        boolean open;
        if (batchOverlay != null) {
            open = batchOverlay.getVisibility() != View.VISIBLE;
            batchOverlay.setVisibility(open ? View.VISIBLE : View.GONE);
        } else {
            open = batchSettings.getVisibility() != View.VISIBLE;
            batchSettings.setVisibility(open ? View.VISIBLE : View.GONE);
        }
        if (open) {
            paintGenderPctChips();
            paintBatchSwitches();
            if (batchScroll != null) batchScroll.scrollTo(0, 0);
        }
        // 展开时整条重画：状态条 + 开关一起对齐，避免两边显示不一致
        paintAutoPill();
    }

    /** 批量设置的 4 个开关统一落盘（SharedPreferences 键与原来一致）。 */
    private void persistAutoPrefs() {
        try {
            a.getSharedPreferences(BeautyAuto.PREF, Activity.MODE_PRIVATE)
                    .edit().putBoolean(BeautyAuto.KEY_AUTO, autoEnabled).apply();
        } catch (Throwable ignored) { }
        try { BeautyAuto.setDeleteOriginal(a, delOriginalOn); } catch (Throwable ignored) { }
        try {
            // 「自动保存」默认关闭只是页面打开时的行为；从未设置过就不要写成明确的 false，
            // 否则后台批量美颜会把「未设置」当成用户已关闭而静默跳过。
            android.content.SharedPreferences sp0 = a.getSharedPreferences(BeautyAuto.PREF, Activity.MODE_PRIVATE);
            if (sp0.contains(BeautyAuto.KEY_AUTOSAVE) || autoSaveOn) BeautyAuto.setAutoSave(a, autoSaveOn);
        } catch (Throwable ignored) { }
        try { BeautyAuto.setHdrBeauty(a, hdrBeautyOn); } catch (Throwable ignored) { }
        persistCurrent();
        paintAutoPill();
        paintBatchSwitches();
    }

    /** 把 4 个开关的状态画回 UI（避免开关和胶囊各说各话）。 */
    private void paintBatchSwitches() {
        syncing = true;
        try {
            if (swAuto != null) swAuto.setChecked(autoEnabled);
            if (swDel != null) swDel.setChecked(delOriginalOn);
            if (swSave != null) swSave.setChecked(autoSaveOn);
            if (swHdr != null) swHdr.setChecked(hdrBeautyOn);
        } catch (Throwable ignored) { }
        syncing = false;
    }

    /** 页内提示（替代系统 Toast）。 */
    private void snack(String msg) {
        try {
            UiDialog.snack(a, msg);
        } catch (Throwable t) {
            UiDialog.toast(a, msg);
        }
    }

    /** 功能模块切换：芯片行（Ui.chipScroll，窄屏横向滚动不挤）。 */
    private View buildTabs() {
        Ui.Chip[] chips = new Ui.Chip[TAB_NAMES.length];
        for (int i = 0; i < TAB_NAMES.length; i++) {
            final int idx = i;
            Ui.Chip c = Ui.chip(a, TAB_NAMES[i], i == curGroup);
            // 右栏 320–420dp 要整行放下 6 个分组标签，收窄字号与内边距，不截断
            c.setTextSize(12f);
            c.setPadding(Ui.dp(a, 6), 0, Ui.dp(a, 6), 0);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { showGroup(idx); }
            });
            chips[i] = c;
        }
        tabPills = chips;
        // 与专业编辑页一致：标签行纯黑底 + 左右留白，横向滚动不挤
        android.widget.HorizontalScrollView row = Ui.chipScroll(a, chips);
        row.setBackgroundColor(M3.BG);
        row.setPadding(Ui.dp(a, Ui.S3), 0, Ui.dp(a, Ui.S3), 0);
        return row;
    }

    private void paintTabs() {
        if (tabPills == null) return;
        for (int i = 0; i < tabPills.length; i++) {
            if (tabPills[i] != null) tabPills[i].setOn(i == curGroup);
        }
    }

    /** 切换分组：只重建参数区（分组标签 + 卡片），不重新加载照片 */
    private void showGroup(int g) {
        if (groupBox == null) return;
        curGroup = g;
        if(g!=0){ brushMode=0; if(pickingPerson){pickingPerson=false; cancelPick(); paintPickFaceBtn();} }
        groupBox.removeAllViews();
        textureSlider = null;
        flowSlider = null;
        restoreAllChip = null;
        faceSliders.clear();
        faceViews.clear();
        for (int i = 0; i < P_COUNT; i++) bars[i] = null;
        for (int i = 0; i < toneBars.length; i++) toneBars[i] = null;
        for (int i = 0; i < flashBars.length; i++) flashBars[i] = null;
        for (int i = 0; i < tempPills.length; i++) tempPills[i] = null;
        for (int i = 0; i < flashPresetPills.length; i++) flashPresetPills[i] = null;
        for (int i = 0; i < makeupBars.length; i++) makeupBars[i] = null;
        for (int i = 0; i < relightBars.length; i++) relightBars[i] = null;
        lightPad = null; lightReadout = null; lightPosPills = null;   // v85：光位控件随分组重建
        spotSwitch = null; spotBar = null; spotStatus = null; spotDlBtn = null; spotProgress = null;

        if (g == 0) {
            LinearLayout card = addParamCard(groupBox, "皮肤",
                    "多人照片可点「选脸」单独调某张脸；未单独设置的人脸共用当前参数");
            Ui.Chip pickChip = faceAction("选脸", this::togglePickFace);
            pickFaceBtn = pickChip;
            paintPickFaceBtn();
            java.util.ArrayList<View> rowChips = new java.util.ArrayList<>();
            rowChips.add(pickChip);
            if (faceEditActive && selFace >= 0) {
                allFacesChip = faceAction("全部", () -> selectFace(-1));
                rowChips.add(allFacesChip);
                genderChip = faceAction("性别·" + shortGender(effectiveGender(selFace)), this::toggleFaceGender);
                rowChips.add(genderChip);
            } else {
                allFacesChip = null; genderChip = null;
            }
            java.util.ArrayList<View> toolChips = new java.util.ArrayList<>();
            Ui.Chip brushToggle = faceAction("手动精修 / 液化", this::openStudioWindow);
            toolChips.add(brushToggle);
            restoreAllChip = localAction("恢复全部", () -> {
                if (srcFile == null || loading || saving) return;
                final boolean needReload = studio.legacyOnly();   // 旧锚点配方：清掉后要重新检测全部人脸
                exitFaceEdit(false);
                studio.faceSets.clear();
                studio.faceX = studio.faceY = -1;
                snack("已恢复全部人脸为统一设置");
                if (needReload) { loadPhoto(srcFile); return; }
                if (root != null) showGroup(curGroup);
                if (statusTxt != null) statusTxt.setText("已清除每张脸的单独设置，全部人脸跟随统一参数");
                ui.removeCallbacks(debounce);
                ui.post(debounce);
            });
            toolChips.add(restoreAllChip);
            card.addView(Ui.chipScroll(a, rowChips.toArray(new View[0])));
            card.addView(Ui.chipScroll(a, toolChips.toArray(new View[0])), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
            for (int i = 0; i < SKIN_COUNT; i++) {
                addSliderRow(card, i);
                if(i==0){textureSlider=studioSlider("纹理保留",PortraitStudio.TEXTURE,0);card.addView(textureSlider.view);}
            }
            // v84：「AI 祛痘」卡 —— 默认只留一个入口按钮，展开后才出现开关/强度/下载入口
            LinearLayout spotCard = addParamCard(groupBox, "AI 祛痘",
                    "MI-GAN 修复痘印斑点 · 默认关 · 模型按需下载（约 27 MB，不进安装包）");
            addSpotGroup(spotCard);
        } else if (g == 1) {
            LinearLayout card = addParamCard(groupBox, "塑形", "脸部轮廓与身体比例");
            for (int i = SKIN_COUNT; i < P_COUNT; i++) addSliderRow(card, i);
            card.addView(Ui.sectionTitle(a, "AI 轮廓"));
            flowSlider = studioSlider("AI 面部流畅", PortraitStudio.FLOW, 0);
            card.addView(flowSlider.view);
            card.addView(Ui.caption(a, "需要 478 关键点；切到此页时橙色箭头显示塑形位移"), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        } else if (g == 2) {
            // v30：肤色倾向改成可见色块（与化妆同一套色板组件）+ HTML 的 5 项滑杆
            LinearLayout card = addParamCard(groupBox, "肤色", "冷暖、亮度与饱和度");
            {
                final int[] tColors = new int[com.fish.lumixhdr.SkinTone.PRESETS.length];
                for (int i = 0; i < tColors.length; i++) {
                    int[] pv = com.fish.lumixhdr.SkinTone.PRESETS[i];
                    tColors[i] = toneSwatchColor(pv[com.fish.lumixhdr.SkinTone.P_TEMP],
                            pv[com.fish.lumixhdr.SkinTone.P_TINT]);
                }
                swatchRowOf(card, "倾向", tColors,
                        com.fish.lumixhdr.SkinTone.PRESET_NAMES,
                        toneSelArr, new SwatchPick() {
                            @Override public void onPick(int i) {
                                tonePreset = i;
                                leaveNoEffect();
                                int[] pv = com.fish.lumixhdr.SkinTone.preset(i);
                                System.arraycopy(pv, 0, toneParams, 0, toneParams.length);
                                paintToneBits();
                                if (!faceEditActive) globalDirty = true;
                                schedulePreview(120);
                            }
                        });
            }
            for (int i = 0; i < 5; i++) addToneSliderRow(card, i);
        } else if (g == 3) {
            // v85：参考像素蛋糕等修图 App 的光位交互 —— 顶部是方形光位触控板 + 灯位预设，
            //      4 项强度滑杆收进二级；原来的「闪光模拟」7 项整体收成「基础补光」子组（默认收起）
            LinearLayout card = addParamCard(groupBox, "光位 · 3D 重打光",
                    "在方框里拖光点：光从哪边来，脸就往哪边亮 · 全部为 0 时不生效");
            card.addView(Ui.chipScroll(a,faceAction("窗边柔光",() -> lightPreset(-45,-25,40,8,4,12,25,0)),
                    faceAction("蝴蝶光",() -> lightPreset(0,-55,52,16,14,9,10,0)),
                    faceAction("侧逆光",() -> lightPreset(92,-25,22,18,8,8,0,65)),
                    faceAction("日落暖光",() -> lightPreset(-82,-15,36,13,8,8,15,32)),
                    faceAction("棚拍高调",() -> lightPreset(5,-35,42,12,0,25,55,18))));
            addRelightGroup(card);
            LinearLayout studioCard=addParamCard(groupBox,"人物与环境","人物曝光与背景独立调整");
            String[] labels={"纹理保留","人物曝光","背景曝光","轮廓光","灯光冷暖","眼神光","柔光补光"};
            for (int j=1;j<labels.length;j++)studioCard.addView(studioSlider(labels[j],j,j==1 || j==2 || j==4?-100:0).view);
            LinearLayout flashCard = addParamCard(groupBox, "基础补光",
                    "原「闪光模拟」· 场景预设 + 补光强度与氛围（默认收起）");
            addFlashGroup(flashCard);
        } else if (g == 4) {
            // v13.3 化妆：口红/眼影/腮红/眉毛（478 关键点区域 + LAB 色度合成）
            // v19：色相不再用拨杆 —— 改成可直接看到颜色的色板（用户要求）
            // v53：色板 + 紧跟「这个颜色的浓度」—— 选颜色只改色相，绝不替你改别的滑杆。
            LinearLayout card = addParamCard(groupBox, "化妆", "先选颜色，再用下面的滑杆调浓淡");
            swatchRowOf(card, "口红", LIP_COLORS, LIP_NAMES,
                    lipSel, new SwatchPick() {
                        @Override public void onPick(int i) {
                            leaveNoEffect();
                            makeupParams[Makeup.P_LIP_H] = i;   // v61：存色板下标
                            paintMakeupBits(); if (!faceEditActive) globalDirty = true; schedulePreview(200);
                            if (statusTxt != null) statusTxt.setText(
                                    "口红已选「" + LIP_NAMES[i] + "」· 用下面的「口红浓度」控制浓淡");
                        }
                    });
            addMakeupSliderRow(card, Makeup.P_LIP_S);
            addMakeupSliderRow(card, Makeup.P_LIP_G);
            addMakeupSliderRow(card, Makeup.P_LIP_R);

            swatchRowOf(card, "眼影", swatchColors(EYE_HUES), EYE_NAMES,
                    eyeSel, new SwatchPick() {
                        @Override public void onPick(int i) {
                            leaveNoEffect();
                            makeupParams[Makeup.P_EYE_H] = EYE_HUES[i];
                            paintMakeupBits(); if (!faceEditActive) globalDirty = true; schedulePreview(200);
                            if (statusTxt != null) statusTxt.setText(
                                    "眼影已选「" + EYE_NAMES[i] + "」· 用下面的「眼影浓度」控制浓淡");
                        }
                    });
            addMakeupSliderRow(card, Makeup.P_EYE_S);
            addMakeupSliderRow(card, Makeup.P_EYE_R);

            swatchRowOf(card, "腮红", swatchColors(BLUSH_HUES), BLUSH_NAMES,
                    blushSel, new SwatchPick() {
                        @Override public void onPick(int i) {
                            leaveNoEffect();
                            makeupParams[Makeup.P_BLUSH_H] = BLUSH_HUES[i];
                            paintMakeupBits(); if (!faceEditActive) globalDirty = true; schedulePreview(200);
                            if (statusTxt != null) statusTxt.setText(
                                    "腮红已选「" + BLUSH_NAMES[i] + "」· 用下面的「腮红浓度」控制浓淡");
                        }
                    });
            addMakeupSliderRow(card, Makeup.P_BLUSH_S);
            addMakeupSliderRow(card, Makeup.P_BLUSH_R);
            // v81：原来这里把 P_LIP_R（口红范围）又加了一次，和上面的滑杆重复 —— 去掉重复项
            addMakeupSliderRow(card, Makeup.P_BROW_S);
        } else {
            // v80：基础调整分组（照搬图库「编辑 → 调整」的曝光这一类）
            LinearLayout adjCard = addParamCard(groupBox, "基础调整",
                    "曝光 · 对比度 · 高光 · 阴影 · 饱和度 · 色温");
            buildAdjustGroup(adjCard);
        }
        paintSliders();
        paintToneBits();
        paintFlashBits();
        paintRelightBits();
        paintSpotBits();
        paintMakeupBits();
        paintTabs();
        if (statusTxt != null && statusTxt.getText().length() == 0) {
            statusTxt.setText(TAB_HINTS[g]);
        }
        // 分组重建后新的控件要按当前可用状态置灰 / 恢复，不能因为换页就全部变亮
        setControlsEnabled(controlsOn);
    }

    /** 参数分区：统一分区标题（Ui.sectionTitle，同 HDR 页）+ Ui.card（返回卡片内容容器）。 */
    private LinearLayout addParamCard(LinearLayout parent, String label, String hint) {
        if (label != null && label.length() > 0) {
            parent.addView(Ui.sectionTitle(a, label));
        }
        LinearLayout card = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_L, Ui.S4);
        parent.addView(card, Ui.lp(-1, -2));
        if (hint != null && hint.length() > 0) {
            card.addView(Ui.caption(a, hint), Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S3));
        }
        return card;
    }

    /** 皮肤 / 塑形滑杆：Ui.Slider（0~100，步进 5，实时预览 300ms 防抖）。 */
    private Ui.Chip localAction(String title,Runnable run) {
        Ui.Chip chip=Ui.chip(a,title,false);chip.setOnClickListener(v -> run.run());return chip;
    }
    /** 依赖人脸遮罩的快捷芯片：无脸 / 加载中 / 保存中随控件一起置灰。 */
    private Ui.Chip faceAction(String title,Runnable run) {
        Ui.Chip chip=localAction(title,run);faceViews.add(chip);return chip;
    }
    private Ui.Slider studioSlider(String title,int key,int min) {
        Ui.Slider slider=new Ui.Slider(a,title,"",min,100,1,studio.settings[key],(v,user) -> {
            if(user && !syncing){
                studio.settings[key]=v;
                if(!faceEditActive || (key!=PortraitStudio.TEXTURE && key!=PortraitStudio.FLOW)) globalDirty=true;
                clearPresetHighlight();schedulePreview(110);
            }
        });
        if(min<0)slider.setSigned(true);
        faceSliders.add(slider);
        return slider;
    }
    private void resetStudio() {
        if (faceEditActive) {
            // 单脸编辑：只把这一个脸的纹理/流畅归零，其他脸的设置与精修笔迹不动
            studio.settings[PortraitStudio.TEXTURE] = 0;
            studio.settings[PortraitStudio.FLOW] = 0;
            if (textureSlider != null) textureSlider.setValue(0);
            if (flowSlider != null) flowSlider.setValue(0);
            return;
        }
        float x=studio.faceX,y=studio.faceY;studio.reset();studio.faceX=x;studio.faceY=y;
        brushMode=0;pickingPerson=false;if(textureSlider!=null)textureSlider.setValue(0);
        if(curGroup==3 || curGroup==0)showGroup(curGroup);
    }
    private void lightPreset(int x,int y,int key,int spec,int ao,int ambient,int soft,int rim) {
        int[] values={x,y,key,spec,ao,ambient};System.arraycopy(values,0,relightParams,0,values.length);
        studio.settings[PortraitStudio.SOFT]=soft;studio.settings[PortraitStudio.RIM]=rim;
        studio.settings[PortraitStudio.TEMP]=x==-82?58:0;
        globalDirty = true;
        showGroup(3);clearPresetHighlight();schedulePreview(40);
    }
    private void undoStroke() {
        if(studio.points.isEmpty())return;
        int pos=studio.points.size()-1;
        while(pos>0 && studio.points.get(pos).length>4 && studio.points.get(pos)[4]==0)pos--;
        studio.points.subList(pos,studio.points.size()).clear();schedulePreview(10);
    }
    /** 选脸点按：把候选框对应到 facePrev 的人脸序号（按中心距离）。 */
    private int matchFaceIndex(SlimFit.Geom cand, int fallback) {
        java.util.List<SlimFit.Geom> gs = geomsOf(facePrev);
        if (gs.isEmpty()) return -1;
        int best = -1; float bd = Float.MAX_VALUE;
        for (int i = 0; i < gs.size(); i++) {
            SlimFit.Geom g = gs.get(i);
            if (g == null) continue;
            float d = (float) Math.hypot(cand.cx - g.cx, cand.cy - g.cy);
            if (d < bd) { bd = d; best = i; }
        }
        if (best >= 0 && bd < Math.max(cand.bw, cand.bh) * 1.2f) return best;
        return (fallback >= 0 && fallback < gs.size()) ? fallback : -1;
    }

    /** 选脸 = 切换当前编辑对象（idx=-1 回到「全部」）。检测与导出始终处理全部人脸。 */
    private void selectFace(int idx) {
        if (loading || saving) return;
        java.util.List<SlimFit.Geom> gs = geomsOf(facePrev);
        if (idx >= gs.size() || prevPlan == null) idx = -1;
        if (idx == selFace && faceEditActive == (idx >= 0)) return;
        if (faceEditActive) {
            syncSelectedFace();
        } else if (idx >= 0) {
            System.arraycopy(values, 0, gVals, 0, PortraitStudio.FACE_VALS);
            System.arraycopy(makeupParams, 0, gMakeup, 0, makeupParams.length);
            System.arraycopy(toneParams, 0, gTone, 0, toneParams.length);
            gTexture = studio.settings[PortraitStudio.TEXTURE];
            gFlow = studio.settings[PortraitStudio.FLOW];
        }
        if (idx >= 0) {
            PortraitStudio.FaceSet fs = studio.findFace(gs.get(idx), prevW, prevH);
            if (fs != null && fs.overrides) {
                System.arraycopy(fs.vals, 0, values, 0, PortraitStudio.FACE_VALS);
                System.arraycopy(fs.makeup, 0, makeupParams, 0, makeupParams.length);
                System.arraycopy(fs.tone, 0, toneParams, 0, toneParams.length);
                studio.settings[PortraitStudio.TEXTURE] = fs.texture;
                studio.settings[PortraitStudio.FLOW] = fs.flow;
            } else {
                System.arraycopy(gVals, 0, values, 0, PortraitStudio.FACE_VALS);
                System.arraycopy(gMakeup, 0, makeupParams, 0, makeupParams.length);
                System.arraycopy(gTone, 0, toneParams, 0, toneParams.length);
                studio.settings[PortraitStudio.TEXTURE] = gTexture;
                studio.settings[PortraitStudio.FLOW] = gFlow;
            }
        } else if (faceEditActive) {
            System.arraycopy(gVals, 0, values, 0, PortraitStudio.FACE_VALS);
            System.arraycopy(gMakeup, 0, makeupParams, 0, makeupParams.length);
            System.arraycopy(gTone, 0, toneParams, 0, toneParams.length);
            studio.settings[PortraitStudio.TEXTURE] = gTexture;
            studio.settings[PortraitStudio.FLOW] = gFlow;
        }
        selFace = idx;
        faceEditActive = idx >= 0;
        if (root != null) showGroup(curGroup);
        if (statusTxt != null) statusTxt.setText(idx < 0
                ? "未单独设置的人脸共用当前参数"
                : "单独编辑 脸 " + (idx + 1) + "（" + shortGender(effectiveGender(idx)) + "）· 点「全部」回统一编辑");
        clearPresetHighlight();
        if (faceOverlay != null) faceOverlay.invalidate();
        ui.removeCallbacks(debounce);
        ui.post(debounce);
    }

    /** 退出单脸编辑：把全局备份恢复到编辑区（sync=true 时先把单脸改动写回 FaceSet）。 */
    private void exitFaceEdit(boolean sync) {
        if (!faceEditActive) return;
        if (sync) syncSelectedFace();
        System.arraycopy(gVals, 0, values, 0, PortraitStudio.FACE_VALS);
        System.arraycopy(gMakeup, 0, makeupParams, 0, makeupParams.length);
        System.arraycopy(gTone, 0, toneParams, 0, toneParams.length);
        studio.settings[PortraitStudio.TEXTURE] = gTexture;
        studio.settings[PortraitStudio.FLOW] = gFlow;
        faceEditActive = false;
        selFace = -1;
    }

    private boolean faceDiffersFromGlobal() {
        for (int i = 0; i < PortraitStudio.FACE_VALS; i++) if (values[i] != gVals[i]) return true;
        for (int i = 0; i < makeupParams.length; i++) if (makeupParams[i] != gMakeup[i]) return true;
        for (int i = 0; i < toneParams.length; i++) if (toneParams[i] != gTone[i]) return true;
        return studio.settings[PortraitStudio.TEXTURE] != gTexture
                || studio.settings[PortraitStudio.FLOW] != gFlow;
    }

    /** 找到或新建某张脸的 FaceSet；新建时按 fromEditing 从当前编辑区或全局备份填充（不能用全 0）。 */
    private PortraitStudio.FaceSet ensureFaceSetFor(java.util.List<SlimFit.Geom> gs, int idx, boolean fromEditing) {
        if (idx < 0 || idx >= gs.size() || prevW <= 0 || prevH <= 0) return null;
        SlimFit.Geom g = gs.get(idx);
        PortraitStudio.FaceSet fs = studio.findFace(g, prevW, prevH);
        if (fs != null) return fs;
        float[] b = PortraitStudio.normBox(g, prevW, prevH);
        if (b == null) return null;
        fs = new PortraitStudio.FaceSet();
        fs.nx = b[0]; fs.ny = b[1]; fs.nw = b[2]; fs.nh = b[3];
        if (fromEditing) {
            for (int i = 0; i < fs.vals.length && i < values.length; i++) fs.vals[i] = values[i];
            System.arraycopy(makeupParams, 0, fs.makeup, 0, fs.makeup.length);
            System.arraycopy(toneParams, 0, fs.tone, 0, fs.tone.length);
            fs.texture = studio.settings[PortraitStudio.TEXTURE];
            fs.flow = studio.settings[PortraitStudio.FLOW];
        } else {
            for (int i = 0; i < fs.vals.length; i++) fs.vals[i] = gVals[i];
            System.arraycopy(gMakeup, 0, fs.makeup, 0, fs.makeup.length);
            System.arraycopy(gTone, 0, fs.tone, 0, fs.tone.length);
            fs.texture = gTexture; fs.flow = gFlow;
        }
        // 与全局完全一致（比如只是为了纠正性别）→ 不冻结参数，之后改全局这张脸仍然跟着变
        boolean differs = fs.texture != gTexture || fs.flow != gFlow;
        for (int i = 0; i < fs.vals.length && !differs; i++) if (fs.vals[i] != gVals[i]) differs = true;
        for (int i = 0; i < fs.makeup.length && !differs; i++) if (fs.makeup[i] != gMakeup[i]) differs = true;
        for (int i = 0; i < fs.tone.length && !differs; i++) if (fs.tone[i] != gTone[i]) differs = true;
        fs.overrides = differs;
        studio.faceSets.add(fs);
        return fs;
    }

    /** 把当前单脸编辑写回 FaceSet（或还原为跟随全局）；切脸 / 预览 / 保存前调用。 */
    private void syncSelectedFace() {
        if (!faceEditActive || selFace < 0) return;
        java.util.List<SlimFit.Geom> gs = geomsOf(facePrev);
        if (selFace >= gs.size() || prevW <= 0 || prevH <= 0 || prevPlan == null) return;
        boolean changed = faceDiffersFromGlobal();
        PortraitStudio.FaceSet fs = studio.findFace(gs.get(selFace), prevW, prevH);
        if (!changed) {
            if (fs != null) {
                if (fs.gender >= 0) {
                    // 保留人工性别，参数回到跟随全局（防止改回 0 后还残留旧覆盖）
                    for (int i = 0; i < fs.vals.length; i++) fs.vals[i] = gVals[i];
                    System.arraycopy(gMakeup, 0, fs.makeup, 0, gMakeup.length);
                    System.arraycopy(gTone, 0, fs.tone, 0, gTone.length);
                    fs.texture = gTexture; fs.flow = gFlow;
                    fs.overrides = false;
                } else {
                    studio.faceSets.remove(fs);
                }
            }
            return;
        }
        fs = ensureFaceSetFor(gs, selFace, true);
        if (fs == null) return;
        for (int i = 0; i < fs.vals.length && i < values.length; i++) fs.vals[i] = values[i];
        System.arraycopy(makeupParams, 0, fs.makeup, 0, fs.makeup.length);
        System.arraycopy(toneParams, 0, fs.tone, 0, fs.tone.length);
        fs.texture = studio.settings[PortraitStudio.TEXTURE];
        fs.flow = studio.settings[PortraitStudio.FLOW];
        fs.overrides = true;
    }

    /** 选脸时手动纠正性别：写进该脸 FaceSet.gender，自动美颜分档也以它为准。 */
    private void toggleFaceGender() {
        if (!faceEditActive || selFace < 0 || loading || saving) return;
        java.util.List<SlimFit.Geom> gs = geomsOf(facePrev);
        if (selFace >= gs.size()) return;
        int cur = effectiveGender(selFace);
        int next = cur == com.fish.lumixhdr.Gender.MALE
                ? com.fish.lumixhdr.Gender.FEMALE : com.fish.lumixhdr.Gender.MALE;
        syncSelectedFace();
        PortraitStudio.FaceSet fs = ensureFaceSetFor(gs, selFace, true);
        if (fs == null) return;
        fs.gender = next;
        if (selFace < faceGenders.length) faceGenders[selFace] = next;
        if (root != null) showGroup(curGroup);
        if (faceOverlay != null) faceOverlay.invalidate();
        snack("脸 " + (selFace + 1) + " 已设为" + shortGender(next));
    }

    private int[] globalVals() {
        int[] v = values.clone();
        if (faceEditActive) System.arraycopy(gVals, 0, v, 0, PortraitStudio.FACE_VALS);
        return v;
    }
    private int[] globalMakeup() { return faceEditActive ? gMakeup.clone() : makeupParams.clone(); }
    private int[] globalTone() { return faceEditActive ? gTone.clone() : toneParams.clone(); }
    /** 导出用工作室快照：含每张脸的 FaceSet，但纹理/流畅用全局值（不是当前单脸的副本）。 */
    private PortraitStudio exportStudioSnapshot() {
        PortraitStudio s = studio.copy();
        if (faceEditActive) {
            s.settings[PortraitStudio.TEXTURE] = gTexture;
            s.settings[PortraitStudio.FLOW] = gFlow;
        }
        return s;
    }
    private org.json.JSONObject globalStudioJson(boolean local) throws Exception {
        return exportStudioSnapshot().json(local);
    }

    private boolean handlePortraitTouch(android.view.MotionEvent e) {
        int action=e.getActionMasked();
        if((!controlsOn || prevPlan == null) && !pickingPerson) {
            if(action==android.view.MotionEvent.ACTION_UP || action==android.view.MotionEvent.ACTION_CANCEL) strokeCancelled=true;
            return true;
        }
        if(action==android.view.MotionEvent.ACTION_DOWN){strokeCancelled=false;lastBrushX=-1;strokeStart=studio.points.size();}
        if(e.getPointerCount()>1 || action==android.view.MotionEvent.ACTION_CANCEL){
            if(strokeStart<=studio.points.size())studio.points.subList(strokeStart,studio.points.size()).clear();
            strokeCancelled=true;return true;
        }
        if(strokeCancelled || prevW<=0 || prevH<=0)return true;
        float sx=previewBoxW/prevW,sy=previewBoxH/prevH;
        float scale=(fillMode?Math.max(sx,sy):Math.min(sx,sy))*zoomScale;
        if (scale<=0)return true;
        float nx=.5f+(e.getX()-previewBoxW*.5f-panX)/(scale*prevW);
        float ny=.5f+(e.getY()-previewBoxH*.5f-panY)/(scale*prevH);
        if(nx<0 || nx>1 || ny<0 || ny>1)return true;
        if(pickingPerson) {
            if(action==android.view.MotionEvent.ACTION_UP && srcFile!=null) {
                float wx = nx * prevW, wy = ny * prevH;
                int idx = -1;
                java.util.List<SlimFit.Geom> cands = pickCandidates;
                if (cands != null) {
                    for (int i = 0; i < cands.size(); i++) {
                        SlimFit.Geom g = cands.get(i);
                        if (g == null) continue;
                        if (wx >= g.bx && wx <= g.bx + g.bw && wy >= g.by && wy <= g.by + g.bh) { idx = i; break; }
                    }
                    if (idx < 0) {
                        float best = Float.MAX_VALUE;
                        for (int i = 0; i < cands.size(); i++) {
                            SlimFit.Geom g = cands.get(i);
                            if (g == null) continue;
                            float d = (float) Math.hypot(wx - g.cx, wy - g.cy);
                            if (d < best && d < Math.max(g.bw, g.bh) * 1.1f) { best = d; idx = i; }
                        }
                    }
                }
                pickingPerson=false;cancelPick();paintPickFaceBtn();
                if (idx >= 0 && cands != null) {
                    int fi = matchFaceIndex(cands.get(idx), idx);
                    if (fi >= 0 && fi != selFace) selectFace(fi);
                    else if (fi >= 0) { showGroup(curGroup); snack("正在编辑 脸 " + (fi + 1)); }
                } else {
                    snack("请点在人脸框内");
                    if (faceOverlay != null) faceOverlay.invalidate();
                }
            }
            return true;
        }
        float radius=brushSize*.00055f;
        if(studio.points.size()<512 && (lastBrushX<0 || Math.hypot((nx-lastBrushX)*prevW,(ny-lastBrushY)*prevH)>radius*Math.min(prevW,prevH)*.6)) {
            studio.points.add(new float[]{nx,ny,radius,brushMode,lastBrushX<0?1:0});lastBrushX=nx;lastBrushY=ny;
            if(action==android.view.MotionEvent.ACTION_MOVE){ui.removeCallbacks(debounce);ui.postDelayed(debounce,140);}
        }
        if(action==android.view.MotionEvent.ACTION_UP) {clearPresetHighlight();schedulePreview(10);}
        return true;
    }

    private void addSliderRow(LinearLayout parent, final int idx) {
        String title = idx == P_EVEN ? "均匀肤色" : P_NAMES[idx];
        Ui.Slider s = new Ui.Slider(a, title, "", 0, 100, 5,
                snapTo(values[idx], 0, 100, 5),
                new Ui.OnSlider() {
                    @Override public void onChanged(int v, boolean fromUser) {
                        if (!fromUser || syncing) return;
                        values[idx] = v;
                        if (!faceEditActive || idx >= PortraitStudio.FACE_VALS) globalDirty = true;
                        if (idx >= SKIN_COUNT || selectedPreset == NO_EFFECT_PRESET) clearPresetHighlight();
                        schedulePreview(300);
                    }
                });
        bars[idx] = s;
        parent.addView(s.view, Ui.lp(-1, -2));
    }

    /** 把数值吸附到步进网格（Ui.Slider 的进度是按步长换算的）。 */
    private static int snapTo(int v, int lo, int hi, int step) {
        int st = step <= 0 ? 1 : step;
        int n = Math.round((v - lo) / (float) st) * st + lo;
        if (n < lo) n = lo;
        if (n > hi) n = hi;
        return n;
    }

    // ================= v80：基础「调整」分组 =================

    /** 「调整」分组：曝光 / 对比度 / 高光 / 阴影 / 饱和度 / 色温（-50~50，步进 1） */
    private void buildAdjustGroup(LinearLayout parent) {
        for (int i = 0; i < Adjust.COUNT; i++) {
            final int idx = i;
            Ui.Slider s = new Ui.Slider(a, Adjust.NAMES[i], "", -50, 50, 1, adjParams[i],
                    new Ui.OnSlider() {
                        @Override public void onChanged(int v, boolean fromUser) {
                            if (!fromUser || syncing) return;
                            adjParams[idx] = v;
                            leaveNoEffect();
                            globalDirty = true;
                            schedulePreview(120);
                        }
                    });
            s.setSigned(true);
            adjBars[i] = s;
            parent.addView(s.view, Ui.lp(-1, -2));
        }
        TextView zero = Ui.button(a, "全部归零", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) {
                for (int i = 0; i < adjParams.length; i++) adjParams[i] = 0;
                globalDirty = true;
                paintAdjust();
                schedulePreview(80);
            }
        });
        parent.addView(zero, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), 0, Ui.S3, 0, 0));
    }

    /** 把 adjParams 画回滑杆（恢复默认 / 全部归零 后调用） */
    private void paintAdjust() {
        syncing = true;
        try {
            for (int i = 0; i < Adjust.COUNT; i++) {
                if (adjBars[i] != null) adjBars[i].setValue(adjParams[i]);
            }
        } catch (Throwable ignored) { }
        syncing = false;
    }

    /** 口红色板：直接用真实色号的 HEX（v57，12 色，含大红/番茄红/复古红） */
    static final int[] LIP_HUES = buildLipHues();
    static final String[] LIP_NAMES = com.fish.lumixhdr.Makeup.LIP_NAMES;
    static final int[] LIP_COLORS = com.fish.lumixhdr.Makeup.LIP_HEX;

    static int[] buildLipHues() {
        int[] a = new int[com.fish.lumixhdr.Makeup.LIP_HEX.length];
        for (int i = 0; i < a.length; i++) {
            a[i] = com.fish.lumixhdr.Makeup.hexHue(com.fish.lumixhdr.Makeup.LIP_HEX[i]);
        }
        return a;
    }
    /** 眼影色板 */
    static final int[] EYE_HUES = {25, 340, 12, 282};
    static final String[] EYE_NAMES = {"大地", "粉棕", "橘棕", "灰紫"};
    /** 腮红色板 */
    static final int[] BLUSH_HUES = {350, 10, 340, 20};
    static final String[] BLUSH_NAMES = {"蜜桃", "珊瑚", "玫瑰", "杏橘"};

    /** 色相 → 可见颜色（HSL，用作色块底色；实际合成仍按 hue 走 LAB） */
    static int hslColor(int hue, float s, float l) {
        float hh = ((hue % 360) + 360) % 360 / 60f;
        int i = (int) Math.floor(hh);
        float f = hh - i;
        float p = l * (1 - s), q = l * (1 - s * f), t2 = l * (1 - s * (1 - f));
        float r, g, b;
        switch (i) {
            case 0: r = l; g = t2; b = p; break;
            case 1: r = q; g = l; b = p; break;
            case 2: r = p; g = l; b = t2; break;
            case 3: r = p; g = q; b = l; break;
            case 4: r = t2; g = p; b = l; break;
            default: r = l; g = p; b = q; break;
        }
        return 0xFF000000 | ((int) (r * 255) << 16) | ((int) (g * 255) << 8) | (int) (b * 255);
    }

    /** hue 数组 → 可见颜色数组（化妆色板） */
    static int[] swatchColors(int[] hues) {
        int[] out = new int[hues.length];
        for (int i = 0; i < hues.length; i++) out[i] = hslColor(hues[i], 0.60f, 0.46f);
        return out;
    }

    /** 当前 hue 在色板里的索引（找不到返回 -1，不高亮） */
    static int makeupIndexOfHue(int hue, int[] hues) {
        int best = -1, bd = 999;
        for (int i = 0; i < hues.length; i++) {
            int d = Math.abs(((hues[i] - hue) % 360 + 540) % 360 - 180);
            if (d < bd) { bd = d; best = i; }
        }
        return bd <= 25 ? best : -1;
    }

    /** 色板回调 */
    interface SwatchPick { void onPick(int idx); }

    /** v30：通用色板行 —— 化妆/肤色共用同一套（统一 UI 的关键） */
    /** v59：每行色板注册一个「重画选中圈」的任务；参数变了（切预设/载入）也能量准 */
    private final java.util.ArrayList<Runnable> swatchPaints = new java.util.ArrayList<Runnable>();

    private LinearLayout swatchRowOf(LinearLayout parent, String title, final int[] colors,
                                     final String[] labels, final int[] selRef, final SwatchPick cb) {
        LinearLayout box = Ui.vbox(a);
        // v81：标题单独一行（原来固定 112dp 宽，窄屏会被截断）
        if (title != null && title.length() > 0) {
            box.addView(Ui.label(a, title), Ui.lp(-1, -2));
        }
        // v57：色块一律横向滚动（口红 12 色，窄屏放不下就不截断）
        LinearLayout dots = Ui.hbox(a);
        for (int i = 0; i < colors.length; i++) {
            final int idx = i;
            TextView dot = new TextView(a);
            GradientDrawable gd = new GradientDrawable();
            gd.setShape(GradientDrawable.OVAL);
            gd.setColor(colors[i]);
            // 选中态：近白描边
            gd.setStroke(idx == selRef[0] ? Ui.dp(a, 3) : Ui.dp(a, 1),
                    idx == selRef[0] ? M3.PRIMARY : M3.OUTLINE_VARIANT);
            dot.setBackground(gd);
            dot.setContentDescription(labels[i]);
            // v81：触摸目标 34dp → 44dp
            dots.addView(dot, Ui.lpMargin(a, Ui.dp(a, 44), Ui.dp(a, 44), 0, 0, Ui.S2, 0));
            dot.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    selRef[0] = idx;
                    cb.onPick(idx);
                    for (int k = 0; k < swatchPaints.size(); k++) {
                        try { swatchPaints.get(k).run(); } catch (Throwable ignored) { }
                    }
                }
            });
        }
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(a);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setClipToPadding(false);
        hs.setOverScrollMode(View.OVER_SCROLL_NEVER);
        hs.addView(dots, new android.widget.HorizontalScrollView.LayoutParams(-2, -2));
        box.addView(hs, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        // 统一重画：任何时刻 selRef[0] 变了都能立刻把高亮圈画到对的位置
        final TextView[] dotArr = new TextView[colors.length];
        for (int i = 0; i < colors.length; i++) {
            dotArr[i] = (TextView) dots.getChildAt(i);
        }
        final Runnable paintSel = new Runnable() {
            @Override public void run() {
                for (int i = 0; i < dotArr.length; i++) {
                    if (dotArr[i] == null) continue;
                    GradientDrawable g2 = new GradientDrawable();
                    g2.setShape(GradientDrawable.OVAL);
                    g2.setColor(colors[i]);
                    g2.setStroke(i == selRef[0] ? Ui.dp(a, 3) : Ui.dp(a, 1),
                            i == selRef[0] ? M3.PRIMARY : M3.OUTLINE_VARIANT);
                    dotArr[i].setBackground(g2);
                }
            }
        };
        swatchPaints.add(paintSel);
        paintSel.run();
        parent.addView(box, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, Ui.S2));
        return box;
    }

    /** 肤色倾向 → 可见肤色（自然肤色基准 + 色温/色调偏移） */
    static int toneSwatchColor(int temp, int tint) {
        int r = 232 + Math.round(temp * 0.55f);
        int g = 198 - Math.round(tint * 0.35f) + Math.round(temp * 0.12f);
        int b = 176 - Math.round(temp * 0.55f) + Math.round(tint * 0.30f);
        r = Math.min(255, Math.max(120, r));
        g = Math.min(255, Math.max(110, g));
        b = Math.min(255, Math.max(95, b));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    /** 化妆滑杆（色相 0~360、强度/光泽/范围/眉毛 0~100；步进 5） */
    private void addMakeupSliderRow(LinearLayout parent, final int idx) {
        final boolean hue = (idx == Makeup.P_LIP_H || idx == Makeup.P_EYE_H || idx == Makeup.P_BLUSH_H);
        final int hi = hue ? 360 : 100;
        Ui.Slider s = new Ui.Slider(a, Makeup.NAMES[idx], "", 0, hi, 5,
                snapTo(makeupParams[idx], 0, hi, 5),
                new Ui.OnSlider() {
                    @Override public void onChanged(int v, boolean fromUser) {
                        if (!fromUser || syncing) return;
                        makeupParams[idx] = v;
                        selectedPreset = -1;
                        selectedUser = -1;
                        if (!faceEditActive) globalDirty = true;
                        paintPresetPills();
                        schedulePreview(300);
                    }
                });
        makeupBars[idx] = s;
        faceSliders.add(s);
        parent.addView(s.view, Ui.lp(-1, -2));
    }

    /** 预设条：内置 4 个 → 自定义 → 「+」，整条横向滚动、永不换行。 */
    private View buildPresetBar() {
        LinearLayout box = Ui.vbox(a);
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(a);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setFillViewport(false);
        hs.setOverScrollMode(View.OVER_SCROLL_NEVER);
        // v13.4 预设条：内置 4 个 → 自定义（按保存顺序追加在右侧）→ 「+」
        presetRow = Ui.hbox(a);
        presetRow.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2));
        hs.addView(presetRow, new android.widget.HorizontalScrollView.LayoutParams(-2, -2));
        box.addView(hs, Ui.lp(-1, -2));
        rebuildPresetBar();
        return box;
    }

    /**
     * 操作条：宽屏放右侧栏底部、窄屏放屏幕底部。
     * 「前后对比 / 重置 / 保存」位置固定；「保存」是全页唯一的主操作。
     */
    private View buildActionBar() {
        LinearLayout wrap = Ui.vbox(a);
        wrap.addView(Ui.hairline(a));
        LinearLayout bar = Ui.hbox(a);
        // 与专业编辑页底部操作条对齐：SURFACE 底、S3/S2/S3/S3 内边距、主操作右对齐且最小宽度 112dp
        bar.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S3));
        bar.setBackgroundColor(M3.SURFACE);
        actionBarHost = bar;

        compareBtn = actionBtn("前后对比", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { toggleCompare(); }
        });
        bar.addView(compareBtn, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), 0, 0, Ui.S2, 0));

        resetBtn = actionBtn("重置", Ui.BTN_TEXT, new View.OnClickListener() {
            @Override public void onClick(View v) {
                resetAll();
                schedulePreview(60);
            }
        });
        bar.addView(resetBtn, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), 0, 0, Ui.S2, 0));

        bar.addView(new View(a), Ui.lpWeight(0, 1, 1f));

        doneBtn = actionBtn(projectResult==null?"保存":"应用到图层", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { doSave(); }
        });
        doneBtn.setMinWidth(Ui.dp(a, 112));
        bar.addView(doneBtn, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), Ui.S2, 0, 0, 0));

        wrap.addView(bar, Ui.lp(-1, -2));
        return wrap;
    }

    /** 操作条按钮：收紧内边距，窄栏也放得下三个动作。 */
    private TextView actionBtn(String s, int style, View.OnClickListener l) {
        TextView t = Ui.button(a, s, style, l);
        t.setPadding(Ui.dp(a, Ui.S3), 0, Ui.dp(a, Ui.S3), 0);
        return t;
    }

    // v81：顶栏改用 Ui.appBar（返回 + 标题 + 右侧图标动作），
    //      原来的「完成」主按钮移到操作条（buildActionBar），全页只保留一个主操作。


    /** 全部说明文字都收在这里（v81：改用 UiDialog，暗色弹窗，不再是浅色系统框）。 */
    private void showHelp() {
        try {
            UiDialog.info(a, "人像美化 · 说明",
                    "· 皮肤：磨皮、美白、祛斑、亮眼\n"
                    + "· 塑形：瘦脸、鼻子嘴唇、身体轮廓\n"
                    + "· 肤色：冷暖、亮度、饱和度\n"
                    + "· 光影重构：在方框里拖光点定光位（左右 = 左右打光，上下 = 上下打光），"
                    + "「展开强度参数」调主光 / 高光 / 遮蔽 / 环境光；"
                    + "「基础补光」是原来的闪光模拟（场景预设一键切换 + 滑杆细调），默认收起\n"
                    + "· 化妆：口红、眼影、腮红、眉毛\n"
                    + "· 调整：曝光、对比度、高光、阴影、饱和度、色温\n\n"
                    + "拖动滑杆，预览会立刻跟着变；点「保存」按原尺寸另存为「原名-美化.jpg」，"
                    + "原图不会被覆盖。\n\n"
                    + "「前后对比」按钮切回原图，「按住看原图」可以按住随时对比。\n\n"
                    + "「自动化」区：批量美颜开着的时候，相机传到手机的新照片会自动套用当前参数"
                    + "另存一份。点「设置」或长按「批量美颜」可以展开详细开关，"
                    + "也可以选「美化后删除手机里的原片」——只删手机上那份，相机里的不受影响。\n\n"
                    + "预设条：最前面「无效果」一键归零回到原图；后面是内置 4 个预设 + 你自己存的（长按自定义预设可重命名 / 删除 / 覆盖）。");
        } catch (Throwable ignored) { }
    }

    // ================= 参数 / 预设 =================

    /** v13.4 预设 = 5 组全部一次填满（皮肤 6 + 塑形 5 + 肤色 6 + 闪光 5 + 化妆 9） */
    private void applyPreset(int idx) {
        applyPresetValues(idx);
            // v18.2 取消自动弹窗（用户要求）：点预设直接生效
    }

    /** 只填值不弹框（长按「恢复内置默认值」用） */
    private void applyPresetValues(int idx) {
        int[] p = PRESETS[idx];
        if (faceEditActive) {
            // 选脸编辑：预设只套用到这张脸（皮肤 + 面部塑形 + 化妆），全局/其他脸/闪光不动
            for (int i = 0; i < PortraitStudio.FACE_VALS && i < PRESET_P_SKIN_SHAPE; i++)
                values[i] = clamp(p[i], 0, 100);
            for (int i = 0; i < Makeup.COUNT; i++) makeupParams[i] = p[PRESET_P_MAKEUP + i];
            selectedPreset = -1;   // 单脸设置不是全局预设
            selectedUser = -1;
            paintSliders();
            paintMakeupBits();
            paintPresetPills();
            String msg = "已应用「" + PRESET_NAMES[idx] + "」到 脸 " + (selFace + 1) + " · 其他脸不变";
            if (statusTxt != null) statusTxt.setText(msg);
            snack(msg);
            schedulePreview(60);
            return;
        }
        selectedPreset = idx;
        selectedUser = -1;
        // v18：预设只覆盖前 11 项（皮肤/塑形）；收腰/窄肩/瘦手臂是独立功能，
        // 不写进预设，保持用户当前值 —— 否则 p[11..13] 的化妆参数会被当成身体塑形。
        for (int i = 0; i < PRESET_P_SKIN_SHAPE; i++) values[i] = clamp(p[i], 0, 100);
        // v35：内置预设自带闪光档位（与 HTML 对齐）。之前这里强制清零，
        // 所以切预设时闪光模拟永远是 0，用户完全看不出联动。
        // v53：预设【一律不带闪光】—— 闪光模拟还不成熟，交给用户自己加。
        for (int i = 0; i < com.fish.lumixhdr.FlashLook.COUNT; i++) flashParams[i] = 0;
        flashPresetSel = 0;   // 闪光全 0 → 高亮「关闭」预设
        for (int i = 0; i < Makeup.COUNT; i++) {
            makeupParams[i] = p[PRESET_P_MAKEUP + i];
        }
        paintSliders();
        paintMakeupBits();
        paintFlashBits();
        paintToneBits();
        paintPresetPills();
        globalDirty = true;
        persistCurrent();
        // v35：明确告诉用户「5 组都换过了」，不再静默
        String msg = "已应用「" + PRESET_NAMES[idx] + "」：皮肤·塑形·化妆（闪光未启用）";
        if (statusTxt != null) statusTxt.setText(msg);
        snack(msg);
        schedulePreview(60);   // v35：内置预设也必须刷预览，原来漏了这一步
    }

    /** 预设「调整」弹框：列出 5 组参数摘要；可直接微调，或另存为自定义预设 */
    private void showPresetAdjust(final int idx) {
        try {
            int[] p = PRESETS[idx];
            StringBuilder sb = new StringBuilder();
            sb.append("皮肤  ").append("磨皮 ").append(p[0]).append(" / 半径 ").append(p[1])
                    .append(" / 美白 ").append(p[2]).append(" / 均匀 ").append(p[3])
                    .append(" / 祛斑 ").append(p[4]).append(" / 亮眼 ").append(p[5]).append("\n");
            sb.append("塑形  ").append("瘦脸 ").append(p[6]).append(" / 下颌线 ").append(p[7])
                    .append(" / 下巴 ").append(p[8]).append(" / 大眼 ").append(p[9])
                    .append(" / 立体感 ").append(p[10]).append("\n");
            sb.append("「").append(PRESET_NAMES[idx]).append("」是一套配好的皮肤 + 塑形 + 化妆参数。\n")
                    .append("切过来之后，每个滑杆都可以继续单独微调。\n\n");
            sb.append("想微调：直接拖滑杆；想留档：点「另存为预设」。");
            UiDialog.confirm(a, "调整 · " + PRESET_NAMES[idx], sb.toString(),
                    "微调", null, "另存为预设", new Runnable() {
                        @Override public void run() { showSavePreset(); }
                    });
        } catch (Throwable ignored) { }
    }

    private void clearPresetHighlight() {
        if (selectedPreset != -1) {
            selectedPreset = -1;
            paintPresetPills();
        }
    }

    /** 离开「无效果」状态：任一参数被改动后取消「无效果」芯片高亮。 */
    private void leaveNoEffect() {
        if (selectedPreset == NO_EFFECT_PRESET) {
            selectedPreset = -1;
            paintPresetPills();
        }
    }

    /**
     * 预设条最前面的「无效果」：一键回到原图对比。
     *
     * <p>皮肤 + 塑形 18 项、基础调整、闪光 7 项、肤色全部归零；化妆恢复中性默认（强度全 0 = 不生效）。
     * 预览立即重算；持久化仍写原有键（数组全 0、KEY_PRESET = -2），BeautyAuto 读取后台参数时
     * 负数按自定义参数处理，照常应用零效果，不会破坏现有格式。</p>
     */
    private void applyNoEffect() {
        if (faceEditActive) {
            resetFaceOnly(false);
            if (statusTxt != null) statusTxt.setText("已将 脸 " + (selFace + 1) + " 设为无效果 · 其他脸不受影响");
            snack("已重置当前选中人脸 · 其他脸不受影响");
            return;
        }
        resetStudio();
        for (int i = 0; i < P_COUNT; i++) values[i] = 0;
        for (int i = 0; i < adjParams.length; i++) adjParams[i] = 0;
        for (int i = 0; i < flashParams.length; i++) flashParams[i] = 0;
        for (int i = 0; i < toneParams.length; i++) toneParams[i] = 0;
        for (int i = 0; i < relightParams.length; i++) relightParams[i] = 0;   // v83：光影同步归零
        spotAiOn = false; spotStrength = 0;   // v84：AI 祛痘同步关掉
        int[] dmk = Makeup.defaults();
        for (int i = 0; i < makeupParams.length; i++) {
            makeupParams[i] = i < dmk.length ? dmk[i] : 0;
        }
        tonePreset = 0;
        selectedPreset = NO_EFFECT_PRESET;
        selectedUser = -1;
        flashPresetSel = 0;   // 闪光同步落在「关闭」预设
        globalDirty = true;
        paintSliders();
        paintAdjust();
        paintToneBits();
        paintFlashBits();
        paintRelightBits();
        paintSpotBits();
        paintMakeupBits();
        paintPresetPills();
        globalDirty = true;
        persistCurrent();
        if (statusTxt != null) {
            statusTxt.setText("已切换为「无效果」：全部参数归零，预览回到原图");
        }
        snack("已切换为「无效果」· 可点「前后对比」查看原图");
    }

    /** 单脸编辑时「重置 / 无效果」：只改当前选中脸的皮肤/塑形/肤色/化妆/纹理/流畅 */
    private void resetFaceOnly(boolean defaults) {
        if (defaults) {
            int[] def = BeautyEngine.defaultParams();
            for (int i = 0; i < PortraitStudio.FACE_VALS && i < def.length; i++) values[i] = def[i];
            int[] dt = SkinTone.preset(0);
            System.arraycopy(dt, 0, toneParams, 0, Math.min(dt.length, toneParams.length));
            int[] dmk = Makeup.defaults();
            System.arraycopy(dmk, 0, makeupParams, 0, Math.min(dmk.length, makeupParams.length));
        } else {
            for (int i = 0; i < PortraitStudio.FACE_VALS; i++) values[i] = 0;
            for (int i = 0; i < toneParams.length; i++) toneParams[i] = 0;
            int[] dmk = Makeup.defaults();
            for (int i = 0; i < makeupParams.length; i++) makeupParams[i] = i < dmk.length ? dmk[i] : 0;
        }
        studio.settings[PortraitStudio.TEXTURE] = 0;
        studio.settings[PortraitStudio.FLOW] = 0;
        tonePreset = 0;
        if (textureSlider != null) textureSlider.setValue(0);
        if (flowSlider != null) flowSlider.setValue(0);
        paintSliders();
        paintToneBits();
        paintMakeupBits();
        clearPresetHighlight();
        schedulePreview(40);
    }

    /** v13「恢复默认」：皮肤 6 + 塑形 5 + 肤色 6 + 闪光 5 全部复位到出厂默认值 */
    private void resetAll() {
        if (faceEditActive) {
            resetFaceOnly(true);
            if (statusTxt != null) statusTxt.setText("已将 脸 " + (selFace + 1) + " 恢复默认 · 其他脸不受影响");
            return;
        }
        resetStudio();
        userEdited = true;   // 用户点了「重置」：这是明确动作，照常写盘
        globalDirty = true;
        int[] def = BeautyEngine.defaultParams();
        for (int i = 0; i < P_COUNT; i++) values[i] = def[i];
        int[] df = BeautyEngine.defaultFlash();
        for (int i = 0; i < flashParams.length; i++) {
            flashParams[i] = i < df.length ? df[i] : 0;
        }
        int[] dt = com.fish.lumixhdr.SkinTone.preset(0);
        for (int i = 0; i < toneParams.length; i++) {
            toneParams[i] = i < dt.length ? dt[i] : 0;
        }
        int[] dmk = Makeup.defaults();
        for (int i = 0; i < makeupParams.length; i++) {
            makeupParams[i] = i < dmk.length ? dmk[i] : 0;
        }
        tonePreset = 0;
        selectedPreset = -1;
        selectedUser = -1;
        for (int i = 0; i < adjParams.length; i++) adjParams[i] = 0;
        for (int i = 0; i < relightParams.length; i++) relightParams[i] = 0;   // v83：出厂默认就是全 0
        spotAiOn = false; spotStrength = 0;   // v84：AI 祛痘出厂默认就是关
        paintSliders();
        paintAdjust();
        paintPresetPills();
        paintToneBits();
        paintFlashBits();
        paintRelightBits();
        paintSpotBits();
        paintMakeupBits();
        clearFlashPresetHighlight();
        persistCurrent();
        statusTxt.setText("已恢复默认（皮肤 + 塑形 + 肤色 + 闪光 全部出厂值）");
    }

    /** 「重置为原图」：所有滑杆归零（不动肤色/闪光） */
    private void zeroAll() {
        if (faceEditActive) {
            resetFaceOnly(false);
            if (statusTxt != null) statusTxt.setText("已将 脸 " + (selFace + 1) + " 重置为原图 · 其他脸不受影响");
            return;
        }
        resetStudio();
        userEdited = true;   // 用户点了「重置为原图」：照常写盘
        globalDirty = true;
        for (int i = 0; i < P_COUNT; i++) values[i] = 0;
        for (int i = 0; i < adjParams.length; i++) adjParams[i] = 0;
        int[] dmk = Makeup.defaults();
        for (int i = 0; i < makeupParams.length; i++) makeupParams[i] = i < dmk.length ? dmk[i] : 0;
        for (int i = 0; i < relightParams.length; i++) relightParams[i] = 0;   // v83
        spotAiOn = false; spotStrength = 0;   // v84：AI 祛痘同步关掉
        selectedPreset = -1;
        selectedUser = -1;
        paintSliders();
        paintAdjust();
        paintPresetPills();
        paintMakeupBits();
        paintRelightBits();
        paintSpotBits();
        persistCurrent();
        statusTxt.setText(faceTrusted ? "已重置为原图（滑杆全 0）" : ("瘦脸已跳过：" + faceGate));
    }

    private void paintSliders() {
        syncing = true;
        try {
            for (int i = 0; i < P_COUNT; i++) {
                if (bars[i] != null) bars[i].setValue(snapTo(values[i], 0, 100, 5));
            }
        } finally { syncing = false; }
    }

    /**
     * v50：自动美化开启了「删除原片」，但后台没有写权限删不掉 —— 攒成待删清单，
     * 打开美化页时用一次系统删除授权框统一确认（Android 11+ 唯一官方路径）。
     */
    private void flushPendingDeletes() {
        try {
            final java.util.List<String> pend = BeautyAuto.takePendingDeletes(a);
            if (pend == null || pend.isEmpty()) return;
            final java.util.List<android.net.Uri> uris = new java.util.ArrayList<android.net.Uri>();
            for (String p : pend) {
                android.net.Uri u = findImageUri(p);
                if (u != null) uris.add(u);
            }
            if (uris.isEmpty()) return;
            UiDialog.confirm(a, "删除已美化的原片",
                    "有 " + uris.size() + " 张原片已经美化完成，可以从手机里删掉"
                            + "（相机机身里那一份不受影响）。\n\n点「删除」后系统会再弹一次确认框。",
                    "删除", new Runnable() {
                        @Override public void run() {
                            try {
                                if (android.os.Build.VERSION.SDK_INT >= 30) {
                                    android.app.PendingIntent pi = android.provider.MediaStore
                                            .createDeleteRequest(a.getContentResolver(), uris);
                                    a.startIntentSenderForResult(pi.getIntentSender(), 0x5EEE,
                                            null, 0, 0, 0);
                                    snack("请在系统弹框中确认删除");
                                } else {
                                    for (String p : pend) deleteOriginalFile(new File(p));
                                }
                            } catch (Throwable t) {
                                Log.d(TAG, "flushPendingDeletes failed: " + t);
                            }
                        }
                    }, "以后再说", null);
            Log.d(TAG, "待删原片 " + uris.size() + " 张，已请求系统确认");
        } catch (Throwable t) {
            Log.d(TAG, "flushPendingDeletes failed: " + t);
        }
    }

    /** 自动化状态条：状态点 + 一句短状态（长说明在二级菜单里）+ 队列进度。 */
    private void paintAutoPill() {
        if(projectResult!=null)return;
        int qT = 0, qD = 0;
        boolean working = false;
        try { qT = BeautyAuto.qTotal(); qD = BeautyAuto.qDone(); } catch (Throwable ignored) { }
        try { working = BeautyAuto.isWorking(); } catch (Throwable ignored) { }
        // ★ 批量美颜也必须以落盘值为准：这一项原来只在构造时读一次，页面实例被复用
        //   （或别处改了偏好）之后，状态条和二级菜单里的开关就会各说各话 ——
        //   实机反馈正是「条上写批量美颜 · 开，开关却是关的」。
        try {
            autoEnabled = a.getSharedPreferences(BeautyAuto.PREF, Activity.MODE_PRIVATE)
                    .getBoolean(BeautyAuto.KEY_AUTO, autoEnabled);
        } catch (Throwable ignored) { }
        // 删除原片以落盘值为准（原来每次刷新胶囊时也是读回来）
        try { delOriginalOn = BeautyAuto.getDeleteOriginal(a); } catch (Throwable ignored) { }
        if (batchDot != null) {
            batchDot.setTone(working ? Ui.TONE_WARN : (autoEnabled ? Ui.TONE_OK : Ui.TONE_NEUTRAL));
        }
        if (batchState != null) {
            batchState.setText(working
                    ? (qT > 0 ? ("美化中 " + Math.min(qD + 1, qT) + "/" + qT) : "美化中…")
                    : (autoEnabled ? "批量美颜 · 开" : "批量美颜 · 关"));
        }
        if (batchDetail != null) {
            batchDetail.setText(working
                    ? (qT > 0 ? ("正在处理 " + Math.min(qD + 1, qT) + "/" + qT + " 张")
                              : "正在后台处理…")
                    : (autoEnabled ? "批量美颜已开启 · 新照片自动另存一份"
                                   : "批量美颜已关闭 · 新照片不自动处理"));
        }
        // ★ 状态条与开关必须是同一个来源：画完状态条顺手把开关也对齐，
        //   任何时侯都不允许「条上写开、开关是关的」。
        paintBatchSwitches();
        if (batchProgress != null) {
            if (working) {
                if (qT > 0) {
                    batchProgress.setIndeterminate(false);
                    batchProgress.setMax(qT);
                    batchProgress.setProgress(Math.max(0, Math.min(qD, qT)));
                } else {
                    batchProgress.setIndeterminate(true);
                }
                batchProgress.setVisibility(View.VISIBLE);
            } else {
                batchProgress.setVisibility(View.GONE);
            }
        }
    }

    /**
     * v53：把化妆参数收敛到合法范围。
     * 旧版预设数组错位，会把「口红光泽」写成 350（色相跑到了浓度槽里），
     * 这类脏数据必须清掉，否则界面显示 350、实际效果也乱。
     */
    private static int nz(byte[] a) {
        if (a == null) return -1;
        int c = 0;
        for (int i = 0; i < a.length; i++) if (a[i] != 0) c++;
        return c;
    }

    /** 逐项校正到合法范围：旧版色相（0~360）自动映射成色板下标，其余项单独 clamp，不整体覆盖。 */
    private void sanitizeMakeup() {
        try {
            // v61 起口红存色板下标；默认值/旧数据里仍是色相，lipIndex 会映射到最近色号（合法下标原样返回）
            makeupParams[Makeup.P_LIP_H] = Makeup.lipIndex(makeupParams[Makeup.P_LIP_H]);
            makeupParams[Makeup.P_EYE_H] = clamp(makeupParams[Makeup.P_EYE_H], 0, 360);
            makeupParams[Makeup.P_BLUSH_H] = clamp(makeupParams[Makeup.P_BLUSH_H], 0, 360);
            makeupParams[Makeup.P_LIP_S] = clamp(makeupParams[Makeup.P_LIP_S], 0, 100);
            makeupParams[Makeup.P_LIP_G] = clamp(makeupParams[Makeup.P_LIP_G], 0, 100);
            makeupParams[Makeup.P_EYE_S] = clamp(makeupParams[Makeup.P_EYE_S], 0, 100);
            makeupParams[Makeup.P_BLUSH_S] = clamp(makeupParams[Makeup.P_BLUSH_S], 0, 100);
            makeupParams[Makeup.P_BLUSH_R] = clamp(makeupParams[Makeup.P_BLUSH_R], 0, 100);
            makeupParams[Makeup.P_BROW_S] = clamp(makeupParams[Makeup.P_BROW_S], 0, 100);
            makeupParams[Makeup.P_LIP_R] = clamp(makeupParams[Makeup.P_LIP_R], 0, 100);
            makeupParams[Makeup.P_EYE_R] = clamp(makeupParams[Makeup.P_EYE_R], 0, 100);
        } catch (Throwable ignored) { }
    }

    /** 打开「删除手机原片」前的确认：美化完会删掉手机里那份，删掉无法恢复。 */
    private void confirmDeleteOriginal() {
        try {
            UiDialog.confirm(a, "确认删除手机原片",
                    "打开后，每张美化完成的照片都会从手机里删掉原片，删除后无法恢复。\n\n"
                            + "相机机身里的那张不受影响。",
                    "打开", new Runnable() {
                        @Override public void run() {
                            delOriginalOn = true;
                            persistAutoPrefs();
                            if (statusTxt != null) statusTxt.setText("美化成功后删除手机原片（相机里的不删）");
                        }
                    },
                    "取消", null);
        } catch (Throwable t) {
            snack("打不开确认框，已保持关闭");
        }
    }

    /**
     * v50：长按「批量美颜」胶囊 → 设置。
     * v81：原来是浅色系统 AlertDialog（暗色页里很割裂），改成页面内的设置卡（buildBatchSettings）。
     */
    private void showAutoSettings() {
        try {
            toggleBatchSettings();
        } catch (Throwable t) {
            Log.d(TAG, "showAutoSettings failed: " + t);
        }
    }

    /** v50：预览区胶囊上显示队列进度（页面可见时每秒刷新） */
    /**
     * v64：自动保存 —— 开了开关、照片已经加载好、并且有可用人脸时才输出一次。
     * 没有可用人脸就不输出（和手动「完成」的判定保持一致，避免"能美化却不能保存"）。
     */
    private void maybeAutoSave() {
        if(projectResult!=null || faceEditActive)return;
        try {
            if (!autoSaveOn || saving || loading) return;
            if (srcFile == null || !srcFile.isFile()) return;
            // 无效果时不自动另存一份原样副本，也不写 done 标记（避免打开照片就多出文件）
            if (!hasAnyEffect()) {
                if (statusTxt != null) statusTxt.setText("当前无效果，未自动保存");
                return;
            }
            // v70：只自动保存「相机传来的原片」（松下命名 P1090532.jpg），
            //       并且同一个文件只处理一次（本地留记录，重启也不重复）。
            String base = srcFile.getName();
            String low = base.toLowerCase();
            if (low.contains("-美化")) {
                statusTxt.setText("这张已经是成品，不再自动美化");
                return;
            }
            // v71：包围曝光的单帧不美颜，等 HDR 合成完对 "-HDR.jpg" 做
            if (com.fish.lumixhdr.HdrBoot.isBracketFrame(srcFile)) {
                statusTxt.setText("这是包围曝光的一帧，等 HDR 合成后再美化");
                return;
            }
            if (!isCameraOriginal(base)) {
                statusTxt.setText("只自动处理相机传来的照片（P 开头编号）");
                return;
            }
            String key = srcFile.getAbsolutePath() + ":" + srcFile.length();
            if (key.equals(autoSavedFor)) return;
            try {
                android.content.SharedPreferences sp2 =
                        a.getSharedPreferences(BeautyAuto.PREF, Activity.MODE_PRIVATE);
                if (sp2.getString("done_" + key, null) != null) {
                    statusTxt.setText("这张已经美化过，跳过");
                    return;
                }
            } catch (Throwable ignored) { }
            boolean bodyOn = values[P_SLIM_WAIST] > 0 || values[P_SLIM_SHOULDER] > 0
                    || values[P_SLIM_ARM] > 0 || values[P_SLIM_HIP] > 0 || values[P_SLIM_LEG] > 0;
            if ((facePrev == null || facePrev.geom == null) && !bodyOn) {
                statusTxt.setText("没有识别到可用的人脸，未自动保存");
                return;
            }
            autoSavedFor = key;
            autoSaving = true;
            statusTxt.setText("自动保存中…");
            doSave();
        } catch (Throwable t) {
            Log.d(TAG, "maybeAutoSave failed: " + t);
        }
    }

    /** 当前是否至少有一项会改变画面的效果（全 0 / 全中性 = 无效果）。 */
    private boolean hasAnyEffect() {
        for (int v : values) if (v > 0) return true;
        for (int v : adjParams) if (v != 0) return true;
        if (!com.fish.lumixhdr.FlashLook.isOff(flashParams)) return true;
        if (!com.fish.lumixhdr.SkinTone.isOff(toneParams)) return true;
        if (com.fish.lumixhdr.Makeup.isOn(makeupParams)) return true;
        if (!com.fish.lumixhdr.Relight.isOff(relightParams)) return true;
        if (spotAiOn && spotStrength > 0) return true;
        if (studio != null) {
            if (studio.active()) return true;
            for (PortraitStudio.FaceSet fs : studio.faceSets) {
                if (fs == null || !fs.overrides) continue;
                for (int v : fs.vals) if (v > 0) return true;
                if (com.fish.lumixhdr.Makeup.isOn(fs.makeup)) return true;
                if (!com.fish.lumixhdr.SkinTone.isOff(fs.tone)) return true;
                if (fs.flow > 0) return true;
            }
        }
        return false;
    }

    /** v64：扫最新一张"源照片"（跳过自己产出的 -美化） */
    private File newestSourcePhoto() {
        File best = null;
        String root = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
        String[] dirs = {root + "/Pictures/LumixHub", root + "/DCIM/LumixHub", root + "/Download/LumixHub",
                root + "/Pictures/LUMIXLab", root + "/DCIM/LUMIXLab", root + "/Download/LUMIXLab"};
        for (String d : dirs) {
            File[] fs = null;
            try { fs = new File(d).listFiles(); } catch (Throwable ignored) { }
            if (fs == null) continue;
            for (File f : fs) {
                if (f == null || !f.isFile() || f.length() < 65536) continue;
                String n = f.getName().toLowerCase();
                if (!n.endsWith(".jpg") && !n.endsWith(".jpeg")) continue;
                if (n.contains("-美化")) continue;
                if (best == null || f.lastModified() > best.lastModified()) best = f;
            }
        }
        return best;
    }

    private final Runnable autoTick = new Runnable() {
        @Override public void run() {
            try { paintAutoPill(); } catch (Throwable ignored) { }
            autoTickN++;
            // 每 3 秒检查一次：相机传了新照片就自动切过去
            if (autoTickN % 3 == 0) {
                try {
                    if (autoEnabled && !pinnedPhoto && !loading && !saving && srcFile != null) {
                        File newest = newestSourcePhoto();
                        long wm = 0;
                        try { wm = com.fish.lumixhdr.BeautyAuto.watermark(a); } catch (Throwable ignored) { }
                        if (newest != null
                                && !newest.getAbsolutePath().equals(srcFile.getAbsolutePath())
                                && newest.lastModified() > wm
                                && newest.lastModified() > srcFile.lastModified()) {
                            statusTxt.setText("检测到新照片，正在切换…");
                            loadPhoto(newest);
                        }
                    }
                } catch (Throwable ignored) { }
            }
            if (batchBar != null && batchBar.isAttachedToWindow()) {
                ui.postDelayed(this, 1000);
            }
        }
    };

    /** 预设条高亮：内置按名字匹配，自定义按位置匹配。 */
    private void paintPresetPills() {
        if (presetRow == null) return;
        // 动态预设条：第 0 个是「预设」标签，第 1 个是「无效果」，之后依次内置 4 → 自定义 → 「+」
        for (int k = 0; k < presetRow.getChildCount(); k++) {
            View v = presetRow.getChildAt(k);
            if (!(v instanceof Ui.Chip)) continue;
            Ui.Chip chip = (Ui.Chip) v;
            if (chip == noEffectPill) {
                chip.setOn(selectedPreset == NO_EFFECT_PRESET);
                continue;
            }
            String s = chip.getText() == null ? "" : chip.getText().toString();
            if ("+".equals(s)) continue;
            int bi = -1;
            for (int i = 0; i < PRESET_NAMES.length; i++) {
                if (PRESET_NAMES[i].equals(s)) { bi = i; break; }
            }
            boolean sel;
            if (bi >= 0) {
                sel = (bi == selectedPreset);
            } else {
                // 自定义预设：只有当前应用的那个高亮（按位置；前面多了「预设」标签 + 「无效果」芯片）
                int idxInCustom = k - 2 - PRESET_NAMES.length;
                sel = (selectedUser >= 0 && idxInCustom == selectedUser);
            }
            chip.setOn(sel);
        }
    }

    // ================= 肤色分组 =================

    /** 肤色滑杆（色温/色调 -50~50 步进 5；亮度/饱和度/暗部 0~100 步进 1）。 */
    private void addToneSliderRow(LinearLayout parent, final int idx) {
        // v30：与 HTML 一致 —— 色温/色调/肤色亮度/肤色饱和度/皮肤暗部提亮
        String[] names = {"色温", "色调", "肤色亮度", "肤色饱和度", "皮肤暗部提亮"};
        final int pIdx = TONE_SLIDER_MAP[idx];
        final int lo = idx < 2 ? -50 : 0;
        final int hi = idx < 2 ? 50 : 100;
        final int step = idx < 2 ? 5 : 1;
        Ui.Slider s = new Ui.Slider(a, names[idx], "", lo, hi, step,
                snapTo(toneParams[pIdx], lo, hi, step),
                new Ui.OnSlider() {
                    @Override public void onChanged(int v, boolean fromUser) {
                        if (!fromUser || syncing) return;
                        toneParams[pIdx] = v;
                        leaveNoEffect();
                        if (!faceEditActive) globalDirty = true;
                        schedulePreview(300);
                    }
                });
        s.setSigned(true);
        toneBars[idx] = s;
        faceSliders.add(s);
        parent.addView(s.view, Ui.lp(-1, -2));
    }

    private void paintToneBits() {
        syncing = true;
        try {
            for (int i = 0; i < TONE_SLIDER_MAP.length; i++) {
                int pIdx = TONE_SLIDER_MAP[i];
                int lo = i < 2 ? -50 : 0;
                int hi = i < 2 ? 50 : 100;
                int step = i < 2 ? 5 : 1;
                if (toneBars[i] != null) toneBars[i].setValue(snapTo(toneParams[pIdx], lo, hi, step));
            }
        } catch (Throwable ignored) {
        } finally {
            syncing = false;
        }
    }

    // ================= 闪光分组 =================

    /**
     * v85：「基础补光」子组（原「闪光模拟」）：默认只留一个入口按钮，展开后是
     * 场景预设芯片 + 6 根滑杆 + 色温芯片。参数与展开前完全一致（FlashLook 7 项），只是收进二级。
     */
    private void addFlashGroup(LinearLayout parent) {
        final LinearLayout box = Ui.vbox(a);
        final TextView[] toggle = new TextView[1];
        toggle[0] = Ui.button(a, flashOpen ? "收起补光参数" : "展开补光参数", Ui.BTN_GHOST,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        flashOpen = !flashOpen;
                        toggle[0].setText(flashOpen ? "收起补光参数" : "展开补光参数");
                        box.setVisibility(flashOpen ? View.VISIBLE : View.GONE);
                        if (statusTxt != null) {
                            statusTxt.setText(flashOpen
                                    ? "基础补光已展开：场景预设一键填入，滑杆可继续细调"
                                    : "基础补光已收起");
                        }
                    }
                });
        parent.addView(toggle[0], Ui.lp(-1, -2));
        addFlashPresetRow(box);
        for (int i = 0; i < com.fish.lumixhdr.FlashLook.COUNT; i++) {
            if (i == com.fish.lumixhdr.FlashLook.P_TEMP) continue;
            addFlashSliderRow(box, i);
        }
        addTempRow(box);
        box.setVisibility(flashOpen ? View.VISIBLE : View.GONE);
        parent.addView(box, Ui.lp(-1, -2));
    }

    /** 闪光滑杆（0~100，步进 5）。 */
    private void addFlashSliderRow(LinearLayout parent, final int idx) {
        Ui.Slider s = new Ui.Slider(a, com.fish.lumixhdr.FlashLook.NAMES[idx], "", 0, 100, 5,
                snapTo(flashParams[idx], 0, 100, 5),
                new Ui.OnSlider() {
                    @Override public void onChanged(int v, boolean fromUser) {
                        if (!fromUser || syncing) return;
                        flashParams[idx] = v;
                        clearFlashPresetHighlight();
                        leaveNoEffect();
                        globalDirty = true;
                        schedulePreview(300);
                    }
                });
        flashBars[idx] = s;
        parent.addView(s.view, Ui.lp(-1, -2));
    }

    /** 闪光色温：冷 / 中性 / 暖（互斥芯片）。 */
    private void addTempRow(LinearLayout parent) {
        LinearLayout row = Ui.vbox(a);
        row.addView(Ui.label(a, "闪光色温"), Ui.lp(-1, -2));
        LinearLayout chips = Ui.hbox(a);
        String[] names = {"冷", "中性", "暖"};
        for (int i = 0; i < 3; i++) {
            final int temp = i - 1;   // -1 冷 / 0 中性 / 1 暖
            Ui.Chip c = Ui.chip(a, names[i],
                    flashParams[com.fish.lumixhdr.FlashLook.P_TEMP] == temp);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    flashParams[com.fish.lumixhdr.FlashLook.P_TEMP] = temp;
                    clearFlashPresetHighlight();
                    leaveNoEffect();
                    globalDirty = true;
                    paintFlashBits();
                    schedulePreview(40);
                }
            });
            tempPills[i] = c;
            chips.addView(c, Ui.lpMargin(a, -2, Ui.dp(a, 34), 0, 0, Ui.S2, 0));
        }
        row.addView(chips, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        parent.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        paintFlashBits();
    }

    /**
     * 闪光场景预设（v82）：放在「闪光模拟」Tab 顶部，一键填入 7 项参数
     * （关闭 / 自然补光 / 柔光 / 强闪 / 影棚感 / 夜景，中文标签与数值都来自 FlashLook）。
     * 用横向可滚动的芯片行，窄屏 / 平板不挤；高亮当前选中的预设。
     */
    private void addFlashPresetRow(LinearLayout parent) {
        LinearLayout row = Ui.vbox(a);
        row.addView(Ui.label(a, "场景预设"), Ui.lp(-1, -2));
        int n = com.fish.lumixhdr.FlashLook.PRESET_NAMES.length;
        Ui.Chip[] chips = new Ui.Chip[n];
        for (int i = 0; i < n; i++) {
            final int idx = i;
            Ui.Chip c = Ui.chip(a, com.fish.lumixhdr.FlashLook.PRESET_NAMES[i], i == flashPresetSel);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    int[] p = com.fish.lumixhdr.FlashLook.preset(idx);
                    System.arraycopy(p, 0, flashParams, 0, flashParams.length);
                    flashPresetSel = idx;
                    globalDirty = true;
                    leaveNoEffect();
                    paintFlashBits();
                    if (statusTxt != null) {
                        statusTxt.setText(idx == 0
                                ? "闪光已关闭：7 项参数全部归零"
                                : "闪光预设「" + com.fish.lumixhdr.FlashLook.PRESET_NAMES[idx] + "」已填入");
                    }
                    schedulePreview(60);
                }
            });
            flashPresetPills[i] = c;
            chips[i] = c;
        }
        row.addView(Ui.chipScroll(a, chips), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        parent.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        paintFlashBits();
    }

    /** 取消闪光预设的高亮（改了滑杆 / 色温就说明不是预设值了）。 */
    private void clearFlashPresetHighlight() {
        flashPresetSel = -1;
        for (Ui.Chip t : flashPresetPills) {
            if (t == null) continue;
            t.setOn(false);
        }
    }

    /** v59：把当前参数换算成色板选中索引，然后重画所有色板黄圈 */
    private void syncSwatchSelection() {
        lipSel[0] = com.fish.lumixhdr.Makeup.lipIndex(makeupParams[Makeup.P_LIP_H]);
        eyeSel[0] = makeupIndexOfHue(makeupParams[Makeup.P_EYE_H], EYE_HUES);
        blushSel[0] = makeupIndexOfHue(makeupParams[Makeup.P_BLUSH_H], BLUSH_HUES);
        if (tonePreset >= 0 && tonePreset < com.fish.lumixhdr.SkinTone.PRESET_NAMES.length) {
            toneSelArr[0] = tonePreset;
        }
        for (int k = 0; k < swatchPaints.size(); k++) {
            try { swatchPaints.get(k).run(); } catch (Throwable ignored) { }
        }
    }

    private void paintMakeupBits() {
        try { syncSwatchSelection(); } catch (Throwable ignored) { }
        syncing = true;
        try {
            for (int i = 0; i < Makeup.COUNT; i++) {
                Ui.Slider sb = makeupBars[i];
                if (sb != null) {
                    int hi = (i == Makeup.P_LIP_H || i == Makeup.P_EYE_H || i == Makeup.P_BLUSH_H) ? 360 : 100;
                    sb.setValue(snapTo(makeupParams[i], 0, hi, 5));
                }
            }
        } finally { syncing = false; }
    }

    private void paintFlashBits() {
        syncing = true;
        try {
            // v81：原来只刷前 4 根（羽化 / 暗角刷不到），这里按 FlashLook.COUNT 全刷
            for (int i = 0; i < com.fish.lumixhdr.FlashLook.COUNT; i++) {
                if (flashBars[i] != null) flashBars[i].setValue(snapTo(flashParams[i], 0, 100, 5));
            }
            for (int i = 0; i < 3; i++) {
                Ui.Chip t = tempPills[i];
                if (t == null) continue;
                t.setOn(flashParams[com.fish.lumixhdr.FlashLook.P_TEMP] == i - 1);
            }
            for (int i = 0; i < flashPresetPills.length; i++) {
                Ui.Chip c = flashPresetPills[i];
                if (c != null) c.setOn(i == flashPresetSel);
            }
        } finally { syncing = false; }
    }

    // ================= v83：光影分组（3D 光影重绘）=================

    /**
     * 「光影」参数组：默认只留一个入口按钮（竖屏不占大块空间），展开后才出现 6 根滑杆 + 重置。
     *
     * <p>6 项：光位 X / 光位 Y（-100~100，带正负号）/ 主光强度 / 高光强度 / 环境光遮蔽 / 环境光（0~100）。
     * 默认全部 0 —— Relight.isOff() 时引擎与预览都完全不进新代码路径，出图与改动前逐字节一致。</p>
     */
    private void addRelightGroup(LinearLayout parent) {
        // ---- v85：光位触控板（方形；横向 = 左右打光，纵向 = 上下打光）----
        lightPad = new LightPad(a, relightParams[Relight.P_LX], relightParams[Relight.P_LY],
                new OnLightPos() {
                    @Override public void onLight(int lx, int ly, boolean fromUser) {
                        if (!fromUser || syncing || prevPlan == null) return;
                        relightParams[Relight.P_LX] = lx;
                        relightParams[Relight.P_LY] = ly;
                        boolean auto = autoEnableKey();
                        leaveNoEffect();
                        globalDirty = true;
                        paintRelightBits();
                        schedulePreview(300);
                        if (auto && statusTxt != null) {
                            statusTxt.setText("已自动打开主光强度 " + LIGHT_AUTO_KEY
                                    + "（只动光位、强度全 0 时画面看不出变化）");
                        }
                    }
                });
        LinearLayout padHost = Ui.vbox(a);
        padHost.setGravity(Gravity.CENTER_HORIZONTAL);
        padHost.addView(lightPad, Ui.lp(-1, -2));
        faceViews.add(padHost);
        parent.addView(padHost, Ui.lp(-1, -2));

        // ---- 读数：把 -100..100 翻译成「偏左 70 · 偏上 40」----
        lightReadout = Ui.caption(a, "");
        parent.addView(lightReadout, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        // ---- 灯位预设（只改光位 X/Y，不动强度）----
        LinearLayout posRow = Ui.vbox(a);
        posRow.addView(Ui.label(a, "灯位预设"), Ui.lp(-1, -2));
        lightPosPills = new Ui.Chip[LIGHT_POS_NAMES.length];
        Ui.Chip[] posChips = new Ui.Chip[LIGHT_POS_NAMES.length];
        for (int i = 0; i < LIGHT_POS_NAMES.length; i++) {
            final int idx = i;
            Ui.Chip c = Ui.chip(a, LIGHT_POS_NAMES[i], false);
            c.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    relightParams[Relight.P_LX] = LIGHT_POS[idx][0];
                    relightParams[Relight.P_LY] = LIGHT_POS[idx][1];
                    boolean auto = autoEnableKey();
                    leaveNoEffect();
                    globalDirty = true;
                    paintRelightBits();
                    schedulePreview(120);
                    if (statusTxt != null) {
                        statusTxt.setText("灯位「" + LIGHT_POS_NAMES[idx] + "」已应用"
                                + (auto ? "（主光强度自动开到 " + LIGHT_AUTO_KEY + "）" : ""));
                    }
                }
            });
            lightPosPills[i] = c;
            posChips[i] = c;
            faceViews.add(c);
        }
        posRow.addView(Ui.chipScroll(a, posChips), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        parent.addView(posRow, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        final LinearLayout box = Ui.vbox(a);
        final TextView[] toggle = new TextView[1];
        toggle[0] = Ui.button(a, relightOpen ? "收起强度参数" : "展开强度参数", Ui.BTN_GHOST,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        relightOpen = !relightOpen;
                        toggle[0].setText(relightOpen ? "收起强度参数" : "展开强度参数");
                        box.setVisibility(relightOpen ? View.VISIBLE : View.GONE);
                        if (statusTxt != null) {
                            statusTxt.setText(relightOpen
                                    ? "光影已展开：6 项默认全 0，全部为 0 时不生效"
                                    : "光影已收起");
                        }
                    }
                });
        parent.addView(toggle[0], Ui.lp(-1, -2));
        for (int i = 0; i < Relight.COUNT; i++) {
            if (i == Relight.P_LX || i == Relight.P_LY) continue;   // v85：光位改用触控板
            final int idx = i;
            final boolean signed = false;
            final int lo = signed ? -100 : 0;
            Ui.Slider s = new Ui.Slider(a, Relight.NAMES[idx], "", lo, 100, 5,
                    snapTo(relightParams[idx], lo, 100, 5),
                    new Ui.OnSlider() {
                        @Override public void onChanged(int v, boolean fromUser) {
                            if (!fromUser || syncing) return;
                            relightParams[idx] = v;
                            leaveNoEffect();
                            globalDirty = true;
                            schedulePreview(300);
                        }
                    });
            if (signed) s.setSigned(true);
            relightBars[idx] = s;
            faceSliders.add(s);
            box.addView(s.view, Ui.lp(-1, -2));
        }
        TextView zero = Ui.button(a, "重置光影", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) {
                for (int i = 0; i < relightParams.length; i++) relightParams[i] = 0;
                globalDirty = true;
                paintRelightBits();
        paintSpotBits();
                schedulePreview(80);
                if (statusTxt != null) statusTxt.setText("光影已重置：6 项全部归零（不生效）");
            }
        });
        box.addView(zero, Ui.lp(-1, -2));
        box.setVisibility(relightOpen ? View.VISIBLE : View.GONE);
        parent.addView(box, Ui.lp(-1, -2));
        paintRelightBits();   // v85：卡片重建后把触控板 / 读数 / 预设芯片刷成当前值
    }

    /** 把 relightParams 刷到触控板 / 读数 / 灯位预设 / 强度滑杆上（程序设值，不触发回调）。 */
    private void paintRelightBits() {
        syncing = true;
        try {
            for (int i = 0; i < Relight.COUNT; i++) {
                Ui.Slider s = relightBars[i];
                if (s == null) continue;
                int lo = (i == Relight.P_LX || i == Relight.P_LY) ? -100 : 0;
                s.setValue(snapTo(relightParams[i], lo, 100, 5));
            }
            final int lx = relightParams[Relight.P_LX], ly = relightParams[Relight.P_LY];
            final boolean off = Relight.isOff(relightParams);
            if (lightPad != null) {
                lightPad.setLight(lx, ly);
                lightPad.setActive(!off);
            }
            if (lightReadout != null) {
                lightReadout.setText(lightText(lx, ly)
                        + (off ? " · 全部为 0（未启用）" : " · 主光 " + relightParams[Relight.P_KEY]));
            }
            if (lightPosPills != null) {
                for (int i = 0; i < lightPosPills.length; i++) {
                    Ui.Chip c = lightPosPills[i];
                    if (c != null) c.setOn(lx == LIGHT_POS[i][0] && ly == LIGHT_POS[i][1]);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            syncing = false;
        }
    }

    /** 光位读数文案：把 -100..100 翻译成「偏左 70 · 偏上 40」这种一眼能看懂的话。 */
    private static String lightText(int lx, int ly) {
        String h = lx == 0 ? "水平居中" : (lx < 0 ? "偏左 " + (-lx) : "偏右 " + lx);
        String v = ly == 0 ? "垂直居中" : (ly < 0 ? "偏上 " + (-ly) : "偏下 " + ly);
        return "光位：" + h + " · " + v;
    }

    /**
     * v85：4 项强度全是 0 时把主光强度抬到 LIGHT_AUTO_KEY，返回是否动了手。
     *
     * <p>只在用户主动拖光点 / 点灯位预设时调用 —— 默认档不会被它碰，出图仍与改动前逐字节一致。</p>
     */
    private boolean autoEnableKey() {
        if (relightParams[Relight.P_KEY] != 0 || relightParams[Relight.P_SPEC] != 0
                || relightParams[Relight.P_AO] != 0 || relightParams[Relight.P_AMBIENT] != 0) {
            return false;
        }
        relightParams[Relight.P_KEY] = LIGHT_AUTO_KEY;
        return true;
    }

    // ================= v85：光位触控板 =================

    /** 光位变化回调（fromUser = 用户在触控板上拖动 / 点按）。 */
    private interface OnLightPos { void onLight(int lx, int ly, boolean fromUser); }

    /**
     * 方形光位触控板：面板中心 = 正对相机的正面光；光点拖到哪，灯就在画面哪一侧。
     *
     * <p>只管「光位 X/Y」两项（Relight.P_LX / P_LY，-100..100，步长 5），强度在下面的滑杆里。
     * 程序设值走 {@link #setLight}，不会回调；拖动时要求外层滚动容器别抢触摸事件。</p>
     */
    private static final class LightPad extends View {
        private static final int MAX_DP = 260;    // 面板最大边长
        private static final int MIN_DP = 120;    // 再窄也要能拖
        private static final int INSET_DP = 18;   // 光点可达范围离边框的距离
        private int lx, ly;
        private boolean active;
        private boolean dragging;
        private final OnLightPos cb;
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);

        LightPad(android.content.Context c, int lx, int ly, OnLightPos cb) {
            super(c);
            this.lx = lx;
            this.ly = ly;
            this.cb = cb;
            setBackground(Ui.bg(c, M3.SURFACE_CONTAINER_HIGH, Ui.R_M));
            setClickable(true);
            setFocusable(true);
        }

        /** 程序设值（不触发回调）。 */
        void setLight(int nx, int ny) {
            if (lx == nx && ly == ny) return;
            lx = nx;
            ly = ny;
            invalidate();
        }

        /** 光影整体是否已启用（全 0 = 未启用时光点画淡一些）。 */
        void setActive(boolean a) {
            if (active == a) return;
            active = a;
            invalidate();
        }

        @Override protected void onMeasure(int wSpec, int hSpec) {
            int side = Ui.dp(getContext(), MAX_DP);
            int wMode = MeasureSpec.getMode(wSpec), wSize = MeasureSpec.getSize(wSpec);
            if (wMode == MeasureSpec.AT_MOST || wMode == MeasureSpec.EXACTLY) {
                side = Math.min(side, wSize);
            }
            int hMode = MeasureSpec.getMode(hSpec), hSize = MeasureSpec.getSize(hSpec);
            if (hMode == MeasureSpec.EXACTLY) side = Math.min(side, hSize);
            int min = Ui.dp(getContext(), MIN_DP);
            if (side < min) side = min;
            setMeasuredDimension(side, side);
        }

        /** 光点可达范围的半边长（留出内边距，光点不会压到边框上）。 */
        private float half() {
            return Math.max(1f, Math.min(getWidth(), getHeight()) / 2f
                    - Ui.dp(getContext(), INSET_DP));
        }

        @Override protected void onDraw(Canvas cv) {
            super.onDraw(cv);
            final float cx = getWidth() / 2f, cy = getHeight() / 2f, hf = half();
            // 网格：四象限淡线 + 中心十字
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(Ui.dp(getContext(), 1));
            line.setColor(Ui.alpha(M3.TEXT_3, 0.30f));
            cv.drawLine(cx - hf, cy - hf / 2f, cx + hf, cy - hf / 2f, line);
            cv.drawLine(cx - hf, cy + hf / 2f, cx + hf, cy + hf / 2f, line);
            cv.drawLine(cx - hf / 2f, cy - hf, cx - hf / 2f, cy + hf, line);
            cv.drawLine(cx + hf / 2f, cy - hf, cx + hf / 2f, cy + hf, line);
            line.setColor(Ui.alpha(M3.ON_SURFACE_VARIANT, 0.45f));
            cv.drawLine(cx - hf, cy, cx + hf, cy, line);
            cv.drawLine(cx, cy - hf, cx, cy + hf, line);
            // 中心小圆 = 主体（脸）
            line.setColor(Ui.alpha(M3.ON_SURFACE_VARIANT, 0.60f));
            cv.drawCircle(cx, cy, Ui.dp(getContext(), 10), line);
            // 光点 + 指向主体的连线
            final float px = cx + hf * lx / 100f, py = cy + hf * ly / 100f;
            dot.setStyle(Paint.Style.STROKE);
            dot.setStrokeWidth(Ui.dp(getContext(), 1.5f));
            dot.setColor(Ui.alpha(M3.PRIMARY, active ? 0.55f : 0.25f));
            cv.drawLine(cx, cy, px, py, dot);
            dot.setStyle(Paint.Style.FILL);
            dot.setColor(Ui.alpha(M3.PRIMARY, active ? 0.22f : 0.10f));
            cv.drawCircle(px, py, Ui.dp(getContext(), 22), dot);
            dot.setColor(Ui.alpha(M3.PRIMARY, active ? 1f : 0.55f));
            cv.drawCircle(px, py, Ui.dp(getContext(), dragging ? 11 : 9), dot);
        }

        /** 触摸位置 → 光位（-100..100，步长 5）。 */
        private void apply(float x, float y, boolean fromUser) {
            final float cx = getWidth() / 2f, cy = getHeight() / 2f, hf = half();
            int nx = Math.round((x - cx) / hf * 100f);
            int ny = Math.round((y - cy) / hf * 100f);
            if (nx < -100) nx = -100; else if (nx > 100) nx = 100;
            if (ny < -100) ny = -100; else if (ny > 100) ny = 100;
            nx = Math.round(nx / 5f) * 5;   // 步长 5，和滑杆一致
            ny = Math.round(ny / 5f) * 5;
            if (nx == lx && ny == ly) return;
            lx = nx;
            ly = ny;
            invalidate();
            if (cb != null) cb.onLight(nx, ny, fromUser);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            final int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                dragging = true;
                android.view.ViewParent p = getParent();
                if (p != null) p.requestDisallowInterceptTouchEvent(true);   // 别让外层滚动把拖动抢走
                apply(e.getX(), e.getY(), true);
                invalidate();
                return true;
            }
            if (act == MotionEvent.ACTION_MOVE) {
                if (dragging) apply(e.getX(), e.getY(), true);
                return true;
            }
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                dragging = false;
                android.view.ViewParent p = getParent();
                if (p != null) p.requestDisallowInterceptTouchEvent(false);
                invalidate();
                return true;
            }
            return super.onTouchEvent(e);
        }
    }

    // ================= v84：AI 祛痘（SpotInpaint / MI-GAN）=================

    /**
     * 「AI 祛痘」参数组：默认只留一个入口按钮（竖屏不占大块空间），展开后是
     * 开关 + 强度滑杆 + 模型状态文案 + 下载/取消入口 + 进度条。
     *
     * <p>开关默认关；关闭时既不传 pendingSpot 也不进预览的 AI 分支，出图与改动前逐字节一致。
     * 模型未就绪时必须给下载入口（ModelStore.download：多候选地址、断点续传、进度、可取消、
     * 先校验后原子改名），不让用户打开开关后毫无反应。</p>
     */
    private void addSpotGroup(LinearLayout parent) {
        final LinearLayout box = Ui.vbox(a);
        final TextView[] toggle = new TextView[1];
        toggle[0] = Ui.button(a, spotOpen ? "收起 AI 祛痘" : "展开 AI 祛痘", Ui.BTN_GHOST,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        spotOpen = !spotOpen;
                        toggle[0].setText(spotOpen ? "收起 AI 祛痘" : "展开 AI 祛痘");
                        box.setVisibility(spotOpen ? View.VISIBLE : View.GONE);
                        if (statusTxt != null) {
                            statusTxt.setText(spotOpen
                                    ? "AI 祛痘已展开：默认关；打开后若模型未下载请先点「下载模型」"
                                    : "AI 祛痘已收起");
                        }
                    }
                });
        parent.addView(toggle[0], Ui.lp(-1, -2));

        spotSwitch = new Ui.SwitchRow(a, "AI 祛痘",
                "用 MI-GAN 修复痘印 / 斑点 · 关闭时完全不影响出图", spotAiOn,
                new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton v, boolean on) {
                        if (syncing || on == spotAiOn) return;
                        spotAiOn = on;
                        if (on && spotStrength <= 0) spotStrength = 50;   // 打开即给一个能看见效果的强度
                        if (on && !spotReady()) {
                            snack("AI 祛痘模型尚未下载，请先点「下载 AI 祛痘模型」");
                        }
                        paintSpotBits();
                        schedulePreview(300);
                    }
                });
        box.addView(spotSwitch.view, Ui.lp(-1, -2));

        spotBar = new Ui.Slider(a, "AI 祛痘强度", "", 0, 100, 5,
                snapTo(spotStrength, 0, 100, 5),
                new Ui.OnSlider() {
                    @Override public void onChanged(int v, boolean fromUser) {
                        if (!fromUser || syncing) return;
                        spotStrength = v;
                        schedulePreview(300);
                    }
                });
        box.addView(spotBar.view, Ui.lp(-1, -2));

        spotStatus = Ui.caption(a, "模型状态：" + currentSpotState());
        box.addView(spotStatus, Ui.lp(-1, -2));

        spotProgress = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        spotProgress.setMax(100);
        spotProgress.setVisibility(spotDownloading ? View.VISIBLE : View.GONE);
        box.addView(spotProgress, Ui.lp(-1, -2));

        spotDlBtn = Ui.button(a, "下载 AI 祛痘模型（约 27 MB）", Ui.BTN_GHOST,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (spotDownloading) {
                            spotCancel = true;
                            if (statusTxt != null) statusTxt.setText("正在取消下载（已下载部分保留，可续传）…");
                        } else {
                            startSpotDownload();
                        }
                    }
                });
        box.addView(spotDlBtn, Ui.lp(-1, -2));

        box.setVisibility(spotOpen ? View.VISIBLE : View.GONE);
        parent.addView(box, Ui.lp(-1, -2));
        paintSpotBits();
    }

    /** 模型是否已落盘（字节数与清单一致；完整 SHA-256 由下载流程校验）。 */
    private boolean spotReady() {
        try {
            return ModelStore.has(a, SpotInpaint.MODEL);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 当前模型状态文案：未下载 / 下载中 xx% / 已就绪 / 校验失败可重试。 */
    private String currentSpotState() {
        if (spotDownloading) return spotState.length() == 0 ? "下载中 0%" : spotState;
        if (spotFailed) return spotState.length() == 0 ? "下载失败，可重试" : spotState;
        return spotReady() ? "已就绪" : "未下载";
    }

    /** 把 AI 祛痘的开关 / 滑杆 / 状态 / 下载入口刷到控件上（程序设值，不触发回调）。 */
    private void paintSpotBits() {
        syncing = true;
        try {
            if (spotSwitch != null) spotSwitch.setChecked(spotAiOn);
            if (spotBar != null) spotBar.setValue(snapTo(spotStrength, 0, 100, 5));
            spotState = currentSpotState();
            if (spotStatus != null) spotStatus.setText("模型状态：" + spotState);
            if (spotDlBtn != null) {
                spotDlBtn.setText(spotDownloading ? "取消下载" : "下载 AI 祛痘模型（约 27 MB）");
                // 已就绪且没在下载时不占地方；未就绪 / 下载中必须留入口
                spotDlBtn.setVisibility(spotDownloading || !spotReady() ? View.VISIBLE : View.GONE);
            }
            if (spotProgress != null) {
                spotProgress.setVisibility(spotDownloading ? View.VISIBLE : View.GONE);
            }
        } catch (Throwable ignored) {
        } finally {
            syncing = false;
        }
    }

    /** 下载模型（后台线程）：进度回调刷状态文案，可取消，失败可重试。 */
    private void startSpotDownload() {
        if (spotDownloading) return;
        spotDownloading = true;
        spotCancel = false;
        spotFailed = false;
        spotState = "下载中 0%";
        paintSpotBits();
        if (statusTxt != null) statusTxt.setText("正在下载 AI 祛痘模型（约 27 MB，可取消、可续传）…");
        new Thread(new Runnable() {
            @Override public void run() {
                String err = null;
                try {
                    ModelStore.download(a, SpotInpaint.MODEL, new ModelStore.Listener() {
                        @Override public void onProgress(final long done, final long total) {
                            final int pct = total > 0 ? (int) (done * 100L / total) : 0;
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    spotState = "下载中 " + pct + "%";
                                    if (spotProgress != null) {
                                        spotProgress.setVisibility(View.VISIBLE);
                                        spotProgress.setProgress(pct);
                                    }
                                    if (spotStatus != null) spotStatus.setText("模型状态：" + spotState);
                                }
                            });
                        }

                        @Override public boolean isCancelled() {
                            return spotCancel;
                        }
                    });
                } catch (Throwable t) {
                    err = (t.getMessage() == null) ? String.valueOf(t) : t.getMessage();
                }
                final String ferr = err;
                ui.post(new Runnable() {
                    @Override public void run() {
                        spotDownloading = false;
                        if (ferr == null) {
                            spotFailed = false;
                            spotState = "已就绪";
                            if (statusTxt != null) statusTxt.setText("AI 祛痘模型已下载并校验通过");
                            snack("AI 祛痘模型已就绪");
                        } else if (spotCancel) {
                            spotFailed = false;
                            spotState = "已取消（可续传）";
                            if (statusTxt != null) statusTxt.setText("模型下载已取消，再点一次可续传");
                        } else {
                            spotFailed = true;
                            spotState = (ferr.indexOf("校验") >= 0 ? "校验失败，可重试：" : "下载失败，可重试：") + ferr;
                            if (statusTxt != null) statusTxt.setText("模型下载失败：" + ferr);
                        }
                        paintSpotBits();
                        if (spotAiOn && spotStrength > 0) schedulePreview(200);
                    }
                });
            }
        }, "SpotModelDl").start();
    }

    // ================= 自定义预设（SharedPreferences JSON 列表）=================

    private static final String PRESET_PREF = "beauty_user_presets";
    /** 自定义预设上限 */
    static final int MAX_USER_PRESETS = 20;

    /** 保存当前全部参数为新预设：默认名「预设N」，上限 20 个 */
    private void showSavePreset() {
        try {
            final org.json.JSONArray arr = loadUserPresets();
            if (arr.length() >= MAX_USER_PRESETS) {
                snack("自定义预设已满 " + MAX_USER_PRESETS + " 个，请先删除一个");
                return;
            }
            UiDialog.input(a, "保存当前预设", "预设名字", "预设" + (arr.length() + 1),
                    new UiDialog.OnText() {
                        @Override public void onText(String s) {
                            String name = s == null ? "" : s.trim();
                            if (name.isEmpty()) name = "预设" + (arr.length() + 1);
                            saveUserPreset(name);
                        }
                    });
        } catch (Throwable ignored) { }
    }

    /**
     * 保存自定义预设（v13.4）：**5 组参数全部写入**，一个都不能漏。
     * 落盘结构：{version:2, name, order, params:{ skin_shape:[11], makeup:[9], flash:[5], tone:[6], tone_preset, preset }}
     */
    private void saveUserPreset(String name) {
        try {
            android.content.SharedPreferences sp = a.getSharedPreferences(PRESET_PREF, Activity.MODE_PRIVATE);
            org.json.JSONArray arr = new org.json.JSONArray(sp.getString("list", "[]"));
            if (arr.length() >= MAX_USER_PRESETS) {
                snack("自定义预设已满 " + MAX_USER_PRESETS + " 个，请先删除一个");
                return;
            }
            org.json.JSONObject o = currentParamsObject(name);
            o.put("order", nextOrder(arr));
            arr.put(o);
            saveUserPresets(arr);
            selectedPreset = -1;
            selectedUser = arr.length() - 1;
            rebuildPresetBar();
            persistCurrent();
            snack("已保存预设「" + name + "」（含光影和调整）");
        } catch (Throwable t) {
            snack("保存失败：" + t);
        }
    }

    /** 用当前参数构造预设对象（5 组全写 + 旧版兼容字段） */
    private org.json.JSONObject currentParamsObject(String name) throws Exception {
        org.json.JSONObject o = new org.json.JSONObject();
        o.put("version", 3);
        o.put("name", name);
        final int[] gv = globalVals(), gmk = globalMakeup(), gtn = globalTone();
        org.json.JSONObject pm = new org.json.JSONObject();
        pm.put("skin_shape", toJson(gv));           // 第 1~2 组：皮肤 6 + 塑形 5
        pm.put("makeup", toJson(gmk));              // 第 5 组：化妆 9
        pm.put("flash", toJson(flashParams));       // 第 4 组：闪光 5
        pm.put("tone", toJson(gtn));                // 第 3 组：肤色 6
        pm.put("studio", globalStudioJson(false));
        pm.put("adjust", toJson(adjParams));
        pm.put("relight", toJson(relightParams));
        pm.put("tone_preset", tonePreset);
        pm.put("preset", selectedPreset);
        o.put("params", pm);
        o.put("vals", toJson(gv));
        o.put("flash", toJson(flashParams));
        o.put("tone", toJson(gtn));
        return o;
    }

    private long nextOrder(org.json.JSONArray arr) {
        long max = 0;
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject o = arr.optJSONObject(i);
            if (o != null) max = Math.max(max, o.optLong("order", 0));
        }
        return Math.max(System.currentTimeMillis(), max + 1);
    }

    /** 覆盖为当前参数（保留名字与 order） */
    private void overwriteUserPreset(org.json.JSONObject o) {
        try {
            if (o == null) return;
            String name = o.optString("name", "预设");
            long order = o.optLong("order", 0);
            org.json.JSONObject no = currentParamsObject(name);
            no.put("order", order);
            org.json.JSONArray arr = loadUserPresets();
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject p = arr.optJSONObject(i);
                if (p == null) continue;
                if (p.optString("name", "").equals(name) && p.optLong("order", -1) == order) {
                    arr.put(i, no);
                    break;
                }
            }
            saveUserPresets(arr);
            rebuildPresetBar();
            snack("已覆盖「" + name + "」为当前参数");
        } catch (Throwable ignored) { }
    }

    /** 预设条：内置 4 个 → 自定义（按 order 升序）→「+」 */
    private void rebuildPresetBar() {
        if (presetRow == null) return;
        presetRow.removeAllViews();
        TextView label = Ui.label(a, "预设");
        presetRow.addView(label, Ui.lpMargin(a, -2, -2, 0, 0, Ui.S2, 0));
        // v82：最前面固定「无效果」芯片（一键归零 / 原图对比），内置 4 个预设顺延在后
        noEffectPill = mkPresetPill(NO_EFFECT_NAME);
        noEffectPill.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                applyNoEffect();
                schedulePreview(60);
            }
        });
        presetRow.addView(noEffectPill, Ui.lpMargin(a, -2, Ui.dp(a, 34), 0, 0, Ui.S2, 0));
        presetPills = new Ui.Chip[PRESET_NAMES.length];
        for (int i = 0; i < PRESET_NAMES.length; i++) {
            final int idx = i;
            Ui.Chip pill = mkPresetPill(PRESET_NAMES[i]);
            pill.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    applyPreset(idx);
                    schedulePreview(60);
                }
            });
            pill.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) { builtinLongPress(idx); return true; }
            });
            presetRow.addView(pill, Ui.lpMargin(a, -2, Ui.dp(a, 34), 0, 0, Ui.S2, 0));
            presetPills[i] = pill;
        }
        org.json.JSONArray arr = sortedUserPresets();
        for (int i = 0; i < arr.length(); i++) {
            final org.json.JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Ui.Chip pill = mkPresetPill(o.optString("name", "预设"));
            pill.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { applyUserPreset(o); }
            });
            pill.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) { customLongPress(o); return true; }
            });
            presetRow.addView(pill, Ui.lpMargin(a, -2, Ui.dp(a, 34), 0, 0, Ui.S2, 0));
        }
        Ui.Chip plus = mkPresetPill("+");
        plus.setTextColor(M3.PRIMARY);
        plus.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSavePreset(); }
        });
        presetRow.addView(plus, Ui.lpMargin(a, Ui.dp(a, 40), Ui.dp(a, 34), 0, 0, Ui.S2, 0));
        paintPresetPills();
    }

    private Ui.Chip mkPresetPill(String text) {
        Ui.Chip pill = Ui.chip(a, text, false);
        // 右栏 400dp 放得下 无效果 + 4 个内置 + “+”，不再只露出下一枚的一半边框
        pill.setTextSize(12f);
        pill.setPadding(Ui.dp(a, 9), 0, Ui.dp(a, 9), 0);
        pill.setLongClickable(true);
        return pill;
    }

    /** 内置预设长按：恢复内置默认值（内置不可删除） */
    private void builtinLongPress(final int idx) {
        try {
            UiDialog.sheet(a, "内置预设 · " + PRESET_NAMES[idx],
                    new String[]{"恢复内置默认值"}, null,
                    new UiDialog.OnPick() {
                        @Override public void onPicked(int which) {
                            applyPresetValues(idx);
                            if (statusTxt != null) {
                                statusTxt.setText("已恢复内置预设「" + PRESET_NAMES[idx] + "」的默认值");
                            }
                            schedulePreview(60);
                        }
                    });
        } catch (Throwable ignored) { }
    }

    /** 自定义预设长按：重命名 / 删除 / 覆盖为当前参数 */
    private void customLongPress(final org.json.JSONObject o) {
        try {
            UiDialog.sheet(a, o.optString("name", "预设"),
                    new String[]{"重命名", "删除", "覆盖为当前参数"}, null,
                    new UiDialog.OnPick() {
                        @Override public void onPicked(int which) {
                            if (which == 0) renameUserPreset(o);
                            else if (which == 1) deleteUserPreset(o);
                            else overwriteUserPreset(o);
                        }
                    });
        } catch (Throwable ignored) { }
    }

    /** 自定义预设按保存顺序（order 升序）排列 */
    private org.json.JSONArray sortedUserPresets() {
        org.json.JSONArray src = loadUserPresets();
        java.util.List<org.json.JSONObject> list = new java.util.ArrayList<org.json.JSONObject>();
        for (int i = 0; i < src.length(); i++) {
            org.json.JSONObject o = src.optJSONObject(i);
            if (o != null) list.add(o);
        }
        java.util.Collections.sort(list, new java.util.Comparator<org.json.JSONObject>() {
            @Override public int compare(org.json.JSONObject x, org.json.JSONObject y) {
                return Long.compare(x.optLong("order", 0), y.optLong("order", 0));
            }
        });
        org.json.JSONArray out = new org.json.JSONArray();
        for (org.json.JSONObject o : list) out.put(o);
        return out;
    }

    /**
     * 应用自定义预设：5 组全部同步（皮肤 6 + 塑形 5 + 肤色 6 + 闪光 5 + 化妆 9）。
     * 兼容 v2（params.makeup）/ v1（params.skin_shape 无 makeup）/ v12 旧格式（top-level）。
     * 缺字段一律用出厂默认值补齐。
     */
    private void applyUserPreset(org.json.JSONObject o) {
        if (o == null) return;
        try {
            final int[] vals = new int[P_COUNT];
            final int[] fl = new int[flashParams.length];
            final int[] tn = new int[toneParams.length];
            final int[] mk = new int[Makeup.COUNT];
            System.arraycopy(BeautyEngine.defaultParams(), 0, vals, 0, P_COUNT);
            int[] df = BeautyEngine.defaultFlash();
            for (int i = 0; i < fl.length; i++) fl[i] = i < df.length ? df[i] : 0;
            int[] dt = com.fish.lumixhdr.SkinTone.preset(0);
            for (int i = 0; i < tn.length; i++) tn[i] = i < dt.length ? dt[i] : 0;
            System.arraycopy(Makeup.defaults(), 0, mk, 0, Makeup.COUNT);
            int tp = 0;
            int selPreset = -1;
            org.json.JSONObject pm = o.optJSONObject("params");
            if (pm != null) {
                copyInto(pm.optJSONArray("skin_shape"), vals);
                copyInto(pm.optJSONArray("makeup"), mk);
                copyInto(pm.optJSONArray("flash"), fl);
                copyInto(pm.optJSONArray("tone"), tn);
                tp = pm.optInt("tone_preset", 0);
                selPreset = pm.optInt("preset", -1);
            } else {
                copyInto(o.optJSONArray("vals"), vals);
                copyInto(o.optJSONArray("flash"), fl);
                copyInto(o.optJSONArray("tone"), tn);
            }
            if (faceEditActive) {
                // 选脸编辑：只把这张脸能覆盖的参数（皮肤/塑形/肤色/化妆/纹理/流畅）套到当前脸
                System.arraycopy(vals, 0, values, 0, Math.min(PortraitStudio.FACE_VALS, P_COUNT));
                System.arraycopy(tn, 0, toneParams, 0, toneParams.length);
                System.arraycopy(mk, 0, makeupParams, 0, makeupParams.length);
                if (pm != null) {
                    PortraitStudio preset = PortraitStudio.read(pm.optJSONObject("studio"));
                    studio.settings[PortraitStudio.TEXTURE] = preset.settings[PortraitStudio.TEXTURE];
                    studio.settings[PortraitStudio.FLOW] = preset.settings[PortraitStudio.FLOW];
                }
                selectedPreset = -1;
                selectedUser = -1;
                if (root != null) showGroup(curGroup);
                else { paintSliders(); paintToneBits(); paintMakeupBits(); paintPresetPills(); }
                String nm0 = o.optString("name", "");
                if (statusTxt != null) statusTxt.setText("已应用预设「" + nm0 + "」到 脸 " + (selFace + 1) + " · 其他脸不变");
                schedulePreview(60);
                return;
            }
            System.arraycopy(vals, 0, values, 0, P_COUNT);
            System.arraycopy(fl, 0, flashParams, 0, flashParams.length);
            System.arraycopy(tn, 0, toneParams, 0, toneParams.length);
            System.arraycopy(mk, 0, makeupParams, 0, makeupParams.length);
            java.util.Arrays.fill(adjParams, 0);
            java.util.Arrays.fill(relightParams, 0);
            if (pm != null) {
                PortraitStudio preset=PortraitStudio.read(pm.optJSONObject("studio"));
                System.arraycopy(preset.settings,0,studio.settings,0,studio.settings.length);
                copyInto(pm.optJSONArray("adjust"), adjParams);
                copyInto(pm.optJSONArray("relight"), relightParams);
            }
            paintAdjust();
            paintRelightBits();
            tonePreset = (tp >= 0 && tp < com.fish.lumixhdr.SkinTone.PRESET_NAMES.length) ? tp : 0;
            selectedPreset = (selPreset >= 0 && selPreset < PRESET_NAMES.length) ? selPreset : -1;
            selectedUser = -1;
            flashPresetSel = com.fish.lumixhdr.FlashLook.isZero(flashParams) ? 0 : -1;
            String nm = o.optString("name", "");
            long od = o.optLong("order", 0);
            org.json.JSONArray srt = sortedUserPresets();
            for (int i = 0; i < srt.length(); i++) {
                org.json.JSONObject p = srt.optJSONObject(i);
                if (p != null && p.optString("name", "").equals(nm) && p.optLong("order", 0) == od) {
                    selectedUser = i;
                    break;
                }
            }
            paintSliders();
            paintToneBits();
            paintFlashBits();
            paintMakeupBits();
            paintTabs();
            paintPresetPills();
            globalDirty = true;
            persistCurrent();
            if(!restoringProject)showGroup(curGroup);
            statusTxt.setText("已应用预设「" + nm + "」 · 参数已同步");
            schedulePreview(60);
        } catch (Throwable ignored) { }
    }

    private void renameUserPreset(final org.json.JSONObject o) {
        if (o == null) return;
        try {
            UiDialog.input(a, "重命名预设", "预设名字", o.optString("name", "预设"),
                    new UiDialog.OnText() {
                        @Override public void onText(String s) {
                            try {
                                String n = s == null ? "" : s.trim();
                                if (n.isEmpty()) n = "预设";
                                org.json.JSONArray arr = loadUserPresets();
                                String oldName = o.optString("name", "");
                                long od = o.optLong("order", 0);
                                for (int i = 0; i < arr.length(); i++) {
                                    org.json.JSONObject p = arr.optJSONObject(i);
                                    if (p == null) continue;
                                    if (p.optString("name", "").equals(oldName)
                                            && p.optLong("order", 0) == od) {
                                        p.put("name", n);
                                        break;
                                    }
                                }
                                saveUserPresets(arr);
                                rebuildPresetBar();
                                snack("已重命名");
                            } catch (Throwable ignored) { }
                        }
                    });
        } catch (Throwable ignored) { }
    }

    private void deleteUserPreset(org.json.JSONObject o) {
        if (o == null) return;
        try {
            org.json.JSONArray arr = loadUserPresets();
            org.json.JSONArray out = new org.json.JSONArray();
            String nm = o.optString("name", "");
            long od = o.optLong("order", 0);
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject p = arr.optJSONObject(i);
                if (p == null) continue;
                if (p.optString("name", "").equals(nm) && p.optLong("order", 0) == od) continue;
                out.put(p);
            }
            saveUserPresets(out);
            selectedUser = -1;
            rebuildPresetBar();
            snack("已删除，其余预设左移补位");
        } catch (Throwable ignored) { }
    }

    private org.json.JSONArray loadUserPresets() {
        try {
            android.content.SharedPreferences sp = a.getSharedPreferences(PRESET_PREF, Activity.MODE_PRIVATE);
            return new org.json.JSONArray(sp.getString("list", "[]"));
        } catch (Throwable t) {
            return new org.json.JSONArray();
        }
    }

    private void saveUserPresets(org.json.JSONArray arr) {
        try {
            android.content.SharedPreferences sp = a.getSharedPreferences(PRESET_PREF, Activity.MODE_PRIVATE);
            sp.edit().putString("list", arr.toString()).apply();
        } catch (Throwable ignored) { }
    }


    private static org.json.JSONArray toJson(int[] v) {
        org.json.JSONArray a = new org.json.JSONArray();
        for (int x : v) a.put(x);
        return a;
    }

    private static void copyInto(org.json.JSONArray arr, int[] dst) {
        if (arr == null) return;
        for (int i = 0; i < dst.length && i < arr.length(); i++) dst[i] = arr.optInt(i);
    }

    /**
     * v13：选图页重做 —— 缩略图网格（3 列，长边 240 缩略图缓存到 files 目录，
     * 顶部当前选中项大预览长边 600），点格选中高亮、底部「用这张美化」进本页。
     * 来源：/sdcard/DCIM/LUMIXLab、/sdcard/Pictures/LUMIXLab、/sdcard/DCIM/Camera 的 jpg，
     * 按修改时间倒序最多 200 张。纯 Java + android.jar（ScrollView + GridLayout 手排）。
     */
    private void showPicker() {
        if(projectResult!=null)return;
        try {
            PhotoPicker.open(a, srcFile, new PhotoPicker.OnPick() {
                @Override public void onPick(File f) {
                    if (f != null) loadPhoto(f);
                }
            });
        } catch (Throwable t) {
            Log.d(TAG, "选图页失败：" + t);
        }
    }

    /** 最近的照片（LUMIXLab 目录优先，其次 Pictures 根） */
    static java.util.List<File> recentPhotos(int max) {
        String root = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
        String[] dirs = {root + "/Pictures/LumixHub", root + "/DCIM/LumixHub", root + "/Download/LumixHub",
                root + "/Pictures/LUMIXLab", root + "/DCIM/LUMIXLab",
                root + "/Download/LUMIXLab", root + "/Pictures", root + "/DCIM/Camera"};
        java.util.ArrayList<File> out = new java.util.ArrayList<File>();
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        for (String d : dirs) {
            File dir = new File(d);
            File[] fs = null;
            try { fs = dir.listFiles(); } catch (Throwable ignored) { }
            if (fs == null) continue;
            for (File f : fs) {
                if (f == null || !f.isFile() || f.length() < 8192) continue;
                String n = f.getName().toLowerCase();
                if (!n.endsWith(".jpg") && !n.endsWith(".jpeg")) continue;
                String low = n.toLowerCase();
                // v70：排除派生文件 —— 之前只排除 "-美化"，"X-美化-美化.jpg" 会被再次选中，
                // 于是自动保存 → 再选 → 再存，反复美化同一张。
                if (low.contains("-美化") || low.contains("-hdr") || low.contains("_thumb")
                        || low.startsWith(".")) continue;
                if (!seen.add(f.getAbsolutePath())) continue;
                out.add(f);
            }
        }
        java.util.Collections.sort(out, new java.util.Comparator<File>() {
            @Override public int compare(File x, File y) {
                return Long.compare(y.lastModified(), x.lastModified());
            }
        });
        if (out.size() > max) return new java.util.ArrayList<File>(out.subList(0, max));
        return out;
    }

    // ================= 照片加载 =================

    private void loadPhoto(File f) {
        if(saving)return;
        if(srcFile!=null && f!=null && !srcFile.equals(f)) {
            // 换图：上一张的选脸与单独设置都作废，先恢复全局参数再清空
            if (faceEditActive) exitFaceEdit(false);
            selFace = -1;
            faceGenders = new int[0];
            studio.faceSets.clear();
            studio.points.clear();studio.warp.clear();studio.faceX=studio.faceY=-1;
        }
        final boolean legacyOnly = studio.legacyOnly();
        final PortraitStudio legacySnap = legacyOnly ? studio.copy() : null;
        final int ticket = ++photoGeneration;
        loading = true;
        loadFailed = false;
        pickingPerson = false;
        pickGen++;
        pickLoading = false;
        pickCandidates = java.util.Collections.emptyList();
        overlayFields = java.util.Collections.emptyList();
        paintPickFaceBtn();
        setControlsEnabled(false);
        // 先把 ImageView 上的旧图摘掉：新图是后台线程解码的，中间有几百毫秒到几秒空窗，
        // 这期间 View 还挂着已回收的位图，下一帧绘制会抛 "trying to use a recycled bitmap"。
        try { if (preview != null) preview.setImageBitmap(null); } catch (Throwable ignored) { }
        // 重新载入前把上一张的位图放掉（不覆盖原图缓存以外的东西）
        try {
            if (prevOrigBmp != null && !prevOrigBmp.isRecycled()) prevOrigBmp.recycle();
        } catch (Throwable ignored) { }
        prevOrigBmp = null;
        try {
            if (shownBmp != null && !shownBmp.isRecycled() && shownBmp != prevOrigBmp) shownBmp.recycle();
        } catch (Throwable ignored) { }
        shownBmp = null;
        prevPlan = null;
        if (faceOverlay != null) faceOverlay.invalidate();
        prevMakeupPlans.clear();
        prevMakeupOwners.clear();
        prevBg = null;
        prevR = prevG = prevB = null;
        facePrev = null;
        faceTrusted = true;
        faceGate = "";
        statusTxt.setText("正在加载…");
        showPreviewState(-1, "正在加载照片…", null, null, null);
        final File file = f;
        new Thread(new Runnable() {
            @Override public void run() {
                File use = file;
                try {
                    if (use == null || !use.isFile()) use = pickLatestPhoto();
                } catch (Throwable ignored) { }
                if (use == null) {
                    ui.post(new Runnable() {
                        @Override public void run() {
                            loading = false;
                            statusTxt.setText("没找到可美化的照片");
                            nameTxt.setText("还没有照片，点「换图」选一张");
                            showPreviewState(M3Icon.PHOTO, "还没有可美化的照片",
                                    "从相册选一张，或等相机传来成片", "选择照片",
                                    new View.OnClickListener() {
                                        @Override public void onClick(View v) { showPicker(); }
                                    });
                        }
                    });
                    return;
                }
                final File chosen = use;
                Bitmap bmp = null;
                FaceFind.Found ff = null;
                Portrait.Plan plan = null;
                byte[][] planes = null;
                java.util.ArrayList<Makeup.Plan> makeupPlans = null;
                java.util.ArrayList<Integer> mkOwners = null;
                int[] gendersArr = null;
                com.fish.lumixhdr.BodyPose.Result pose = null;
                com.fish.lumixhdr.BodySlim.Geo geo = null;
                float[] person = null;
                com.fish.lumixhdr.FlashLook.Bg bg = null;
                String err = null;
                try {
                    bmp = projectSource==null ? decodeUpright(chosen, PREVIEW_SIDE) : projectSource.copy(Bitmap.Config.ARGB_8888,true);
                    if (bmp == null) err = "无法解码这张照片";
                    else {
                        int w = bmp.getWidth(), h = bmp.getHeight();
                        if (w < 32 || h < 32) err = "照片太小";
                        else {
                            ff = FaceFind.find(bmp, a);
                            if (ff != null && legacyOnly && legacySnap != null) {
                                // 旧版配方（只处理落点锚点最近的一张脸）：保持原语义
                                java.util.List<SlimFit.Geom> allG = new java.util.ArrayList<>();
                                if (ff.geoms != null) for (SlimFit.Geom g : ff.geoms) if (g != null) allG.add(g);
                                if (allG.isEmpty() && ff.geom != null) allG.add(ff.geom);
                                int pick = legacySnap.legacyAnchorPick(allG, w, h);
                                ff.geoms.clear();
                                if (pick >= 0) {
                                    SlimFit.Geom keep = allG.get(pick);
                                    ff.geoms.add(keep); ff.geom = keep; ff.faces = 1;   // detected 保留原值：多人图仍按多人处理
                                } else { ff.geom = null; ff.faces = 0; }
                            }
                            if (ff != null && ff.geom != null) {
                                int[] px = new int[w * h];
                                bmp.getPixels(px, 0, w, 0, 0, w, h);
                                byte[] r = new byte[w * h], g = new byte[w * h], b = new byte[w * h];
                                for (int i = 0; i < px.length; i++) {
                                    int c = px[i];
                                    r[i] = (byte) ((c >> 16) & 0xFF);
                                    g[i] = (byte) ((c >> 8) & 0xFF);
                                    b[i] = (byte) (c & 0xFF);
                                }
                                bg = com.fish.lumixhdr.FlashLook.lumaFrom(px, w, h);
                                px = null;
                                Portrait.Params pp = beautyParams(new int[P_COUNT]);
                                pp.beautyOn = true;
                                pp.total = 100;
                                Portrait.Face[] pfs = toFaces(ff);
                                byte[] body = null;
                                try {
                                    pose = com.fish.lumixhdr.BodyPose.compute(a, bmp, w, h);
                                    person = pose != null ? pose.seg : com.fish.lumixhdr.BodySeg.mask(a, bmp, w, h);
                                    if (person != null) {
                                        geo = com.fish.lumixhdr.BodySlim.buildGeo(person, w, h);
                                        body = new byte[w * h];
                                        for (int k = 0; k < body.length; k++) body[k] = (byte) clamp(Math.round(person[k] * 255f), 0, 255);
                                    }
                                } catch (RuntimeException ignored) { }
                                plan = Portrait.buildPlan(r, g, b, w, h,
                                        pfs, 100, pp, null, (ff.faces > 1 || ff.detected > 1) ? null : body);
                                plan.radMul = PREVIEW_RAD_MUL;
                                plan.beautyActive = true;
                                planes = new byte[][]{r, g, b};
                                // v13.3 化妆：用每张脸的 478 点在工作分辨率建遮罩（切滑杆不重建）
                                makeupPlans = new java.util.ArrayList<>();
                                mkOwners = new java.util.ArrayList<>();
                                java.util.List<SlimFit.Geom> gsAll = geomsOf(ff);
                                gendersArr = new int[gsAll.size()];
                                for (int gi = 0; gi < gsAll.size(); gi++) {
                                    try { gendersArr[gi] = com.fish.lumixhdr.Gender.guess(bmp, gsAll.get(gi), w, h); }
                                    catch (Throwable ignored) { gendersArr[gi] = com.fish.lumixhdr.Gender.UNKNOWN; }
                                }
                                for (int gi = 0; gi < gsAll.size(); gi++) {
                                    SlimFit.Geom mg = gsAll.get(gi);
                                    if (mg.lm == null || mg.lm.length < 478 * 2) continue;
                                    try {
                                        Makeup.Plan mp = Makeup.build(mg.lm, w, h, mg.fw, mg.fh);
                                        if (mp != null) { makeupPlans.add(mp); mkOwners.add(gi); }
                                    } catch (Throwable ignored) { }
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    err = "加载失败：" + t;
                }
                final Bitmap fb = bmp;
                final FaceFind.Found fff = ff;
                final Portrait.Plan fp = plan;
                final java.util.ArrayList<Makeup.Plan> fmp = makeupPlans;
                final java.util.ArrayList<Integer> fmkOwners = mkOwners;
                final int[] fgGenders = gendersArr;
                final com.fish.lumixhdr.BodyPose.Result readyPose = pose;
                final com.fish.lumixhdr.BodySlim.Geo readyGeo = geo;
                final float[] readyPerson = person;
                final byte[][] fplanes = planes;
                final com.fish.lumixhdr.FlashLook.Bg fbg = bg;
                final File fc = chosen;
                final String ferr = err;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (ticket != photoGeneration || root == null) { if (fb != null) fb.recycle(); return; }
                        loading = false;
                        if (fb == null) {
                            loadFailed = true;
                            statusTxt.setText(ferr == null ? "加载失败" : ferr);
                            showPreviewState(M3Icon.WARNING, "这张照片打不开",
                                    ferr == null ? "换一张试试" : ferr, "换一张",
                                    new View.OnClickListener() {
                                        @Override public void onClick(View v) { showPicker(); }
                                    });
                            return;
                        }
                        hidePreviewState();
                        srcFile = fc;
                        prevW = fb.getWidth();
                        prevH = fb.getHeight();
                        facePrev = fff;
                        prevPlan = fp;
                        prevMakeupPlans.clear();
                        prevMakeupOwners.clear();
                        if (fmp != null) prevMakeupPlans.addAll(fmp);
                        if (fmkOwners != null) prevMakeupOwners.addAll(fmkOwners);
                        faceGenders = fgGenders == null ? new int[0] : fgGenders;
                        java.util.List<SlimFit.Geom> loadedG = geomsOf(fff);
                        if (faceEditActive && (selFace < 0 || selFace >= loadedG.size())) {
                            // 重新载入同一张图后人脸数量/顺序变了：回到统一编辑，避免套错脸
                            exitFaceEdit(false);
                        }
                        if (faceOverlay != null) faceOverlay.invalidate();
                        prevBg = fbg;
                        if (fplanes != null) {
                            prevR = fplanes[0];
                            prevG = fplanes[1];
                            prevB = fplanes[2];
                        } else {
                            prevR = prevG = prevB = null;
                        }
                        // v19.1：预览分辨率跑一次人物分割，供身体塑形预览用
                        prevBodyGeo = readyGeo;
                        prevSeg = readyPerson;
                        prevBodyPose = readyPose;
                        prevDepth = null;
                        prevDepthN = null;
                        nameTxt.setText(fc.getName());
                        // v64：开了「自动保存」就直接输出，不用点完成（选脸失败 / 无脸不自动保存）
                        if (fff != null && fff.geom != null) maybeAutoSave();
                        if (fff == null || fff.geom == null) {
                            faceTrusted = false;
                            faceGate = "未检测到人脸";
                            if (legacyOnly) {
                                statusTxt.setText("未找到旧版配方选中的人脸 · 可点「恢复全部」切回自动识别");
                                setControlsEnabled(false);
                            } else if (prevBodyGeo != null) {
                                statusTxt.setText("没有识别到可用的人脸（瘦脸跳过）· 身体塑形仍可用");
                                setControlsEnabled(true);
                            } else {
                                statusTxt.setText("未识别到可用人脸，仅可预览原图");
                                setControlsEnabled(false);
                            }
                        } else {
                            // 几何合理性闸门逐脸判断：至少有一张可信就开放瘦脸滑杆；其余脸只做皮肤/肤色等不依赖位移场的效果
                            boolean anyTrusted = false;
                            boolean allTrusted = true;
                            String firstGate = null;
                            for (SlimFit.Geom fg : geomsOf(fff)) {
                                String gch = SlimFit.check(fg, prevW, prevH);
                                if (gch == null) anyTrusted = true;
                                else {
                                    allTrusted = false;
                                    if (firstGate == null) firstGate = gch;
                                }
                            }
                            faceTrusted = anyTrusted;
                            faceGate = anyTrusted ? "" : (firstGate == null ? "人脸框不可信" : firstGate);
                            if (faceTrusted) {
                                int total = Math.max(fff.detected, fff.faces);
                                StringBuilder st = new StringBuilder();
                                if (total > 1 || fff.faces > 1) {
                                    if (st.length() > 0) st.append(" · ");
                                    st.append("识别 ").append(total).append(" 张");
                                    if (fff.faces < total) st.append(" · 美化 ").append(fff.faces).append(" 张");
                                    else st.append(" · 全部美化");
                                }
                                if (!allTrusted) {
                                    if (st.length() > 0) st.append(" · ");
                                    st.append("部分人脸跳过瘦脸");
                                }
                                if (st.length() == 0) st.append("拖动滑杆实时预览 · 双指放大");
                                statusTxt.setText(st.toString());
                            } else {
                                statusTxt.setText("这张照片的脸识别不够准，瘦脸先跳过（其他效果正常）");
                                Log.d("LumixBeauty", "几何闸门拒绝：reason=" + faceGate
                                        + " box=" + Math.round(fff.geom.bx) + "," + Math.round(fff.geom.by)
                                        + " " + Math.round(fff.geom.bw) + "x" + Math.round(fff.geom.bh)
                                        + " ed=" + Math.round(fff.geom.ed) + " fw=" + Math.round(fff.geom.fw));
                            }
                            setControlsEnabled(true);
                        }
                        setPreviewBitmap(fb);
                        prevOrigBmp = fb;
                        Log.d("LumixBeauty", "load " + fc.getName() + " " + prevW + "x" + prevH
                                + " detector=" + (fff == null ? "none" : fff.kind)
                                + " log=" + (fff == null ? "" : fff.log));
                        // 首次预览：打开即「无效果」→ 直接刷原图。刻意不走 schedulePreview（它会写盘），
                        // 否则每次打开页面都会把「自动美化」存好的参数冲成全 0。
                        ui.removeCallbacks(debounce);
                        ui.postDelayed(debounce, 20);
                    }
                });
            }
        }, "BeautyLoad").start();
    }

    /** 最近一张成片：优先 LUMIXLab 目录里最新的 -HDR 成片，其次任意最新 JPG */
    /** v70：松下相机的原片命名，如 P1090532.JPG / P1090532.RW2 */
    private static boolean isCameraOriginal(String name) {
        return name != null && name.matches("(?i)^P\\d{7}(-HDR)?\\.(JPE?G|RW2)$");
    }

    static File pickLatestPhoto() {
        String root = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
        String[] lab = {
                root + "/Pictures/LUMIXLab",
                root + "/DCIM/LUMIXLab",
                root + "/Download/LUMIXLab",
        };
        String[] any = {
                root + "/Pictures/LUMIXLab",
                root + "/DCIM/LUMIXLab",
                root + "/Download/LUMIXLab",
                root + "/Pictures",
                root + "/DCIM/Camera",
        };
        File best = newestJpeg(lab, true);
        if (best == null) best = newestJpeg(any, false);
        return best;
    }

    private static File newestJpeg(String[] dirs, boolean onlyHdr) {
        File best = null;
        long bestT = 0;
        for (String d : dirs) {
            File dir = new File(d);
            File[] fs = null;
            try { fs = dir.listFiles(); } catch (Throwable ignored) { }
            if (fs == null) continue;
            for (File f : fs) {
                if (f == null || !f.isFile() || f.length() < 8192) continue;
                String n = f.getName().toLowerCase();
                if (!n.endsWith(".jpg") && !n.endsWith(".jpeg")) continue;
                if (onlyHdr && n.indexOf("-hdr") < 0 && n.indexOf("hdr") < 0) continue;
                long t = f.lastModified();
                if (t > bestT) { bestT = t; best = f; }
            }
        }
        return best;
    }

    // ================= 预览 =================

    private void schedulePreview(int delayMs) {
        userEdited = true;   // 走到这里都是用户 / 预设动作
        // 注意：这里不自动置 globalDirty —— 精修笔迹 / 撤回 / 取消等照片局部操作也会调这里，
        // 它们不能把批量美颜偏好写成当前页面的值；各全局参数回调自己标脏。
        persistCurrent();
        ui.removeCallbacks(debounce);
        ui.postDelayed(debounce, Math.max(0, delayMs));
    }

    /**
     * v13：把「当前参数」持久化 —— 「自动美化新照片」用的就是这一份
     *（当前选中的预设 或 用户手动调整后的当前滑杆值，皮肤 + 塑形 + 肤色 + 闪光全套）。
     */
    private void persistCurrent() {
        if (projectResult != null) return;
        if (!userEdited || !globalDirty) return;           // 只有真正改过全局参数才写，打开页面/只调单脸都不写
        try {
            android.content.SharedPreferences sp = a.getSharedPreferences(
                    BeautyAuto.PREF, Activity.MODE_PRIVATE);
            sp.edit()
                    .putString(BeautyAuto.KEY_VALS, toJson(globalVals()).toString())
                    .putString(BeautyAuto.KEY_FLASH, toJson(flashParams).toString())
                    .putString(BeautyAuto.KEY_TONE, toJson(globalTone()).toString())
                    .putString(BeautyAuto.KEY_MAKEUP, toJson(globalMakeup()).toString())
                    .putString("studio_light",globalStudioJson(false).toString())
                    .putString("adj_vals", toJson(adjParams).toString())
                    .putString("relight_vals", toJson(relightParams).toString())
                    .putInt(BeautyAuto.KEY_PRESET, selectedPreset)
                    .putBoolean(BeautyAuto.KEY_AUTO, autoEnabled)
                    .apply();
            globalDirty = false;
        } catch (Throwable ignored) { }
    }

    private static org.json.JSONArray jsonArr(String s) {
        if (s == null || s.length() == 0) return null;
        try {
            return new org.json.JSONArray(s);
        } catch (Throwable t) {
            return null;
        }
    }

    private void startPreviewNow() {
        if (loading || saving || root == null) return;
        if (prevR == null) return;
        boolean bodyOnPrev = values[P_SLIM_WAIST] > 0 || values[P_SLIM_SHOULDER] > 0
                || values[P_SLIM_ARM] > 0 || values[P_SLIM_HIP] > 0 || values[P_SLIM_LEG] > 0;
        if (facePrev == null || facePrev.geom == null) {
            // v19.1：全身照没脸时，只要开了身体塑形仍然要出预览
            // v80：只调「调整」分组（曝光等）时没脸也要出预览，否则滑杆看着像坏的
            // 「无效果」必须把预览刷回原图（无人脸的全身照也一样）
            if (!bodyOnPrev && Adjust.isOff(adjParams)
                    && Relight.isOff(relightParams)   // v83：只调光影时没脸也要出预览
                    && selectedPreset != NO_EFFECT_PRESET) return;
        }
        if (previewBusy) { previewPending = true; return; }
        previewBusy = true;
        syncSelectedFace();   // 单脸改动先写进 FaceSet，再按全局参数 + 逐脸 FaceSet 渲染
        final int ticket = photoGeneration;
        final int[] vals = globalVals();
        final int[] mkSnap = globalMakeup();
        final int[] tnSnap = globalTone();
        final PortraitStudio recipe = exportStudioSnapshot();
        new Thread(new Runnable() {
            @Override public void run() {
                Bitmap bmp = null;
                String err = null;
                try {
                    bmp = renderPreview(vals, mkSnap, tnSnap, recipe);
                } catch (Throwable t) {
                    err = String.valueOf(t);
                }
                final Bitmap fb = bmp;
                final String fe = err;
                ui.post(new Runnable() {
                    @Override public void run() {
                        previewBusy = false;
                        if (root == null) return;
                        if (ticket != photoGeneration) { if (fb != null) fb.recycle(); }
                        else if (fb != null) setPreviewBitmap(fb);
                        else if (fe != null) statusTxt.setText("预览失败：" + fe);
                        if (previewPending) {
                            previewPending = false;
                            startPreviewNow();
                        }
                    }
                });
            }
        }, "BeautyPreview").start();
    }

    private Bitmap renderPreview(int[] vals, int[] makeupNow, int[] toneNow, PortraitStudio recipe) {
        final int w = prevW, h = prevH;
        final int n = w * h;
        byte[] r = prevR.clone(), g = prevG.clone(), b = prevB.clone();
        final java.util.List<SlimFit.Geom> geoms = geomsOf(facePrev);
        final int nf = geoms.size();
        final PortraitStudio.FaceSet[] sets = recipe == null ? new PortraitStudio.FaceSet[0]
                : recipe.resolve(geoms, w, h);
        boolean perFace = false;
        for (int fi = 0; fi < sets.length; fi++) if (sets[fi] != null && sets[fi].overrides) { perFace = true; break; }
        final int[][] fVals = new int[nf][], fMk = new int[nf][], fTn = new int[nf][];
        final int[] fTex = new int[nf], fFlow = new int[nf];
        for (int fi = 0; fi < nf; fi++) {
            PortraitStudio.FaceSet fs = fi < sets.length ? sets[fi] : null;
            if (fs != null && !fs.overrides) fs = null;   // 仅性别纠正：参数仍跟随全局
            int[] fv = vals.clone();
            if (fs != null) {
                System.arraycopy(fs.vals, 0, fv, 0, Math.min(fs.vals.length, PortraitStudio.FACE_VALS));
                fMk[fi] = fs.makeup.clone();
                fTn[fi] = fs.tone.clone();
                fTex[fi] = fs.texture;
                fFlow[fi] = fs.flow;
            } else {
                fMk[fi] = makeupNow == null ? Makeup.defaults() : makeupNow.clone();
                fTn[fi] = toneNow == null ? new int[SkinTone.COUNT] : toneNow.clone();
                fTex[fi] = recipe == null ? 0 : recipe.settings[PortraitStudio.TEXTURE];
                fFlow[fi] = recipe == null ? 0 : recipe.settings[PortraitStudio.FLOW];
            }
            fVals[fi] = fv;
        }
        boolean skin = false;
        for (int fi = 0; fi < nf; fi++) {
            int[] fv = fVals[fi];
            if (fv[P_SMOOTH] > 0 || fv[P_WHITEN] > 0 || fv[P_EVEN] > 0
                    || fv[P_SPOT] > 0 || fv[P_EYES] > 0 || fv[P_CONTOUR] > 0) { skin = true; break; }
        }
        if (perFace && prevPlan != null) {
            // 逐脸独立设置：按每张脸自己的参数与 ROI 区域处理（与导出引擎同一套算法）
            for (int fi = 0; fi < nf; fi++) {
                int[] fv = fVals[fi];
                boolean fskin = fv[P_SMOOTH] > 0 || fv[P_WHITEN] > 0 || fv[P_EVEN] > 0
                        || fv[P_SPOT] > 0 || fv[P_EYES] > 0 || fv[P_CONTOUR] > 0;
                if (!fskin) continue;
                SlimFit.Geom fg = geoms.get(fi);
                int ed = Math.round(fg.ed);
                int ccx = Math.round(fg.cx), ccy = Math.round(fg.cy + 0.22f * ed);
                int rx = Math.round(ed * 1.12f * 1.45f) + 6, ry = Math.round(ed * 1.42f * 1.45f) + 6;
                int rx0 = clamp(ccx - rx, 0, w), rx1 = clamp(ccx + rx, 0, w);
                int ry0 = clamp(ccy - ry, 0, h), ry1 = clamp(ccy + ry, 0, h);
                int rw = rx1 - rx0, rh = ry1 - ry0;
                if (rw <= 8 || rh <= 8) continue;
                byte[] mask = cropMask(prevPlan.mask, w, h, rx0, ry0, rw, rh);
                if (mask == null) continue;
                BeautyEngine.restrictToFaceOwner(mask, rw, rh, rx0, ry0, w, h, w, h, geoms, fi);
                byte[] prot = cropMask(prevPlan.protect, w, h, rx0, ry0, rw, rh);
                if (prot != null) BeautyEngine.restrictToFaceOwner(prot, rw, rh, rx0, ry0, w, h, w, h, geoms, fi);
                byte[] eye = null, core = null, coreR = null, bridge = null, cheek = null;
                if (fv[P_EYES] > 0 && prevPlan.eye != null) {
                    eye = cropMask(prevPlan.eye, w, h, rx0, ry0, rw, rh);
                    if (eye != null) BeautyEngine.restrictToFaceOwner(eye, rw, rh, rx0, ry0, w, h, w, h, geoms, fi);
                }
                if (fv[P_CONTOUR] > 0 && prevPlan.core != null) {
                    core = cropMask(prevPlan.core, w, h, rx0, ry0, rw, rh);
                    coreR = cropMask(prevPlan.coreR, w, h, rx0, ry0, rw, rh);
                    if (core != null) BeautyEngine.restrictToFaceOwner(core, rw, rh, rx0, ry0, w, h, w, h, geoms, fi);
                    if (coreR != null) BeautyEngine.restrictToFaceOwner(coreR, rw, rh, rx0, ry0, w, h, w, h, geoms, fi);
                    if (prevPlan.bridge != null) {
                        bridge = cropMask(prevPlan.bridge, w, h, rx0, ry0, rw, rh);
                        cheek = cropMask(prevPlan.cheek, w, h, rx0, ry0, rw, rh);
                        if (bridge != null) BeautyEngine.restrictToFaceOwner(bridge, rw, rh, rx0, ry0, w, h, w, h, geoms, fi);
                        if (cheek != null) BeautyEngine.restrictToFaceOwner(cheek, rw, rh, rx0, ry0, w, h, w, h, geoms, fi);
                    }
                }
                Portrait.Plan rplan = new Portrait.Plan();
                rplan.w = rw; rplan.h = rh; rplan.faceW = fg.fw;
                Portrait.Params pp = BeautyEngine.portraitParams(fv);
                pp.beautyOn = true; pp.total = 100;
                rplan.p = pp;
                rplan.mask = mask; rplan.protect = prot; rplan.eye = eye;
                rplan.core = core; rplan.coreR = coreR; rplan.bridge = bridge; rplan.cheek = cheek;
                rplan.textureKeep = fTex[fi];
                rplan.beautyActive = true;
                rplan.radMul = BeautyEngine.radMulFor(fv, Math.max(w, h));
                byte[] rr = new byte[rw * rh], gg = new byte[rw * rh], bb = new byte[rw * rh];
                for (int y = 0; y < rh; y++) {
                    int srcOff = (ry0 + y) * w + rx0, dstOff = y * rw;
                    System.arraycopy(r, srcOff, rr, dstOff, rw);
                    System.arraycopy(g, srcOff, gg, dstOff, rw);
                    System.arraycopy(b, srcOff, bb, dstOff, rw);
                }
                rplan.applyBeauty(rr, gg, bb, rw, rh);
                for (int y = 0; y < rh; y++) {
                    int dstOff = (ry0 + y) * w + rx0, srcOff = y * rw;
                    System.arraycopy(rr, srcOff, r, dstOff, rw);
                    System.arraycopy(gg, srcOff, g, dstOff, rw);
                    System.arraycopy(bb, srcOff, b, dstOff, rw);
                }
            }
        } else if (skin && prevPlan != null) {
            Portrait.Params pp = prevPlan.p;
            pp.beautyOn = true;
            pp.total = 100;
            pp.v[Portrait.PARAM_SMOOTH] = vals[P_SMOOTH];
            pp.v[Portrait.PARAM_WHITEN] = vals[P_WHITEN];
            pp.v[Portrait.PARAM_EVEN] = vals[P_EVEN];
            pp.v[Portrait.PARAM_SPOT] = vals[P_SPOT];
            pp.v[Portrait.PARAM_EYES] = vals[P_EYES];
            pp.v[Portrait.PARAM_CONTOUR] = vals[P_CONTOUR];
            prevPlan.radMul = BeautyEngine.radMulFor(vals, Math.max(w, h));
            prevPlan.textureKeep=recipe.settings[PortraitStudio.TEXTURE];
            prevPlan.applyBeauty(r, g, b, w, h);
        }
        // v84：AI 祛痘预览 —— 与导出同一条 SpotInpaint 链路（皮肤之后、化妆之前）。
        // 开关关 / 强度 0 时整段不进；apply 返回 null（模型不可用 / 失败 / 没找到斑点）时
        // 保持现有阈值祛斑的预览不变。预览会慢（导出效果优先，用户已接受）。
        if (spotAiOn && spotStrength > 0 && prevPlan != null && prevPlan.mask != null) {
            try {
                long tsp = System.currentTimeMillis();
                int[] spx = new int[n];
                for (int i = 0; i < n; i++) {
                    spx[i] = 0xFF000000 | ((r[i] & 0xFF) << 16) | ((g[i] & 0xFF) << 8) | (b[i] & 0xFF);
                }
                Bitmap srcBmp = Bitmap.createBitmap(spx, w, h, Bitmap.Config.ARGB_8888);
                spx = null;
                Bitmap fixed = SpotInpaint.apply(a, srcBmp, prevPlan.mask, prevPlan.protect,
                        spotStrength, 0);
                if (fixed != null && fixed.getWidth() == w && fixed.getHeight() == h) {
                    int[] fpx = new int[n];
                    fixed.getPixels(fpx, 0, w, 0, 0, w, h);
                    for (int i = 0; i < n; i++) {
                        int c = fpx[i];
                        r[i] = (byte) ((c >> 16) & 0xFF);
                        g[i] = (byte) ((c >> 8) & 0xFF);
                        b[i] = (byte) (c & 0xFF);
                    }
                    fpx = null;
                    Log.d(TAG, "预览 AI 祛痘生效 用时 " + (System.currentTimeMillis() - tsp) + "ms");
                } else {
                    Log.d(TAG, "预览 AI 祛痘未生效（apply 返回 null），保持现有祛斑");
                }
                try { if (srcBmp != null && !srcBmp.isRecycled()) srcBmp.recycle(); } catch (Throwable ignored) { }
                try { if (fixed != null && !fixed.isRecycled()) fixed.recycle(); } catch (Throwable ignored) { }
            } catch (Throwable st) {
                Log.d(TAG, "预览 AI 祛痘失败：" + st);
            }
        }
        // v13.3 化妆：LAB 色度合成（放在皮肤之后、肤色/闪光之前，避免被磨平）
        if (!prevMakeupPlans.isEmpty()) {
            for (int mi = 0; mi < prevMakeupPlans.size(); mi++) {
                Makeup.Plan mp = prevMakeupPlans.get(mi);
                int fi = mi < prevMakeupOwners.size() ? prevMakeupOwners.get(mi) : 0;
                int[] mk = perFace && fi < nf ? fMk[fi] : makeupNow;
                if (mk == null || !Makeup.isOn(mk)) continue;
                try {
                    Makeup.apply(r, g, b, w, h, mp, mk.clone());
                } catch (Throwable ignored) { }
            }
        }
        int[] px = new int[n];
        for (int i = 0; i < n; i++) {
            px[i] = 0xFF000000 | ((r[i] & 0xFF) << 16) | ((g[i] & 0xFF) << 8) | (b[i] & 0xFF);
        }
        // 肤色（色彩空间变换）：有独立脸设置时按脸/参数分组，无则整图一趟（与原逻辑一致）
        if (perFace && prevPlan != null && prevPlan.mask != null && !geoms.isEmpty()) {
            java.util.LinkedHashMap<String, java.util.List<Integer>> toneGroups = new java.util.LinkedHashMap<>();
            for (int fi = 0; fi < nf; fi++) {
                int[] tp = fTn[fi];
                if (tp == null || com.fish.lumixhdr.SkinTone.isOff(tp)) continue;
                String key = java.util.Arrays.toString(tp);
                java.util.List<Integer> ids = toneGroups.get(key);
                if (ids == null) { ids = new java.util.ArrayList<Integer>(); toneGroups.put(key, ids); }
                ids.add(fi);
            }
            for (java.util.Map.Entry<String, java.util.List<Integer>> en : toneGroups.entrySet()) {
                java.util.List<Integer> ids = en.getValue();
                int[] tp = fTn[ids.get(0)].clone();
                byte[][] masks = new byte[ids.size()][];
                int[] mx = new int[ids.size()], my = new int[ids.size()];
                int[] mws = new int[ids.size()], mhs = new int[ids.size()];
                for (int q = 0; q < ids.size(); q++) {
                    int fi = ids.get(q);
                    byte[] fm = prevPlan.mask.clone();
                    BeautyEngine.restrictToFaceOwner(fm, w, h, 0, 0, w, h, w, h, geoms, fi);
                    masks[q] = fm; mx[q] = 0; my[q] = 0; mws[q] = w; mhs[q] = h;
                }
                int[] tmp = new int[n];
                com.fish.lumixhdr.SkinTone.applyMaskedMulti(px, tmp, w, h, 0, tp, masks, mx, my, mws, mhs);
                px = tmp;
            }
        } else if (!com.fish.lumixhdr.SkinTone.isOff(toneNow) && prevPlan != null && prevPlan.mask != null) {
            int[] tp = new int[n];
            com.fish.lumixhdr.SkinTone.applyMasked(px, tp, w, h, 0, toneNow.clone(), prevPlan.mask, 0, 0, w, h);
            px = tp;
        }
        // 闪光（线性域，整图）：v12 用 exp(-(d/r)^2) + 大半径高斯的平滑增益场
        // （r=2.2×脸宽、补光上限 0.7×、背景亮处少补），与「完成」保存走同一条实现
        // v22：预览也走【深度驱动闪光】—— 之前预览还是旧的径向补光（exp(-(d/r)^2) 按脸宽算距离），
        // 所以屏幕上看到的永远像"强行拉对比度"，只有保存才是真深度。现在两条路径同源。
        // v83：闪光或光影任一启用才跑深度；用 depthPair 一次推理同时拿「增益用」与「法线用」两份
        //（不能用 depth() + depthForNormals()，那样会推理两次）。两份数值与改动前逐字节相同。
        final boolean prevFlashOn = !com.fish.lumixhdr.FlashLook.isOff(flashParams);
        final boolean prevRelightOn = !Relight.isOff(relightParams);
        if ((prevFlashOn || prevRelightOn)
                && (prevDepth == null || (prevRelightOn && prevDepthN == null))
                && shownBmp != null && !shownBmp.isRecycled()) {
            try {
                long t0 = System.currentTimeMillis();
                com.fish.lumixhdr.DepthFlash.DepthPair pair =
                        com.fish.lumixhdr.DepthFlash.depthPair(a, shownBmp, w, h);
                if (pair != null) {
                    prevDepth = pair.gain;
                    prevDepthN = pair.normal;
                }
                Log.d("LumixBeauty", "预览深度图 " + w + "x" + h + " 用时 "
                        + (System.currentTimeMillis() - t0) + "ms"
                        + (pair == null ? "（失败）" : ""));
            } catch (Throwable dt) {
                Log.d("LumixBeauty", "预览深度失败：" + dt);
            }
        }
        if (prevFlashOn) {
            float[] dmap = prevDepth;
            if (dmap != null) {
                // 人物深度参考 = 脸部区域深度中位数
                float dRef = 0.45f;
                if (facePrev != null && facePrev.geom != null) {
                    try {
                        int fx0 = clamp(Math.round(facePrev.geom.cx), 0, w - 1);
                        int fy0 = clamp(Math.round(facePrev.geom.cy), 0, h - 1);
                        int rw2 = Math.max(4, Math.round(facePrev.geom.fw * 0.45f));
                        float sum = 0f; int cnt = 0;
                        for (int yy = Math.max(0, fy0 - rw2); yy < Math.min(h, fy0 + rw2); yy++) {
                            int row = yy * w;
                            for (int xx = Math.max(0, fx0 - rw2); xx < Math.min(w, fx0 + rw2); xx++) {
                                sum += dmap[row + xx]; cnt++;
                            }
                        }
                        if (cnt > 16) dRef = Math.max(0.12f, sum / cnt);
                    } catch (Throwable ignored) { }
                }
                float[] gain = com.fish.lumixhdr.DepthFlash.buildGain(dmap, w, h, flashParams.clone(), dRef);
                if (gain != null) {
                    int[] fx = px.clone();
                    com.fish.lumixhdr.DepthFlash.applyBand(fx, w, h, 0, gain, dmap, w, h, flashParams.clone());
                    px = fx;
                }
            } else if (facePrev != null && facePrev.geom != null) {
                // 深度不可用：退回旧径向补光，保证功能不丢
                com.fish.lumixhdr.FlashLook.Field fld = com.fish.lumixhdr.FlashLook.buildField(
                        w, h, facePrev.geom.cx, facePrev.geom.cy, facePrev.geom.fw,
                        flashParams.clone(), prevBg);
                int[] fx = new int[n];
                com.fish.lumixhdr.FlashLook.applyField(px, fx, w, h, 0, 0, fld);
                px = fx;
            }
        }
        // v83：光影预览 —— 独立一层，叠加在闪光之后；参数全 0 时整段不进（默认档预览不变）
        if (prevRelightOn && prevDepthN != null) {
            try {
                long tr = System.currentTimeMillis();
                float dRefN = 0.45f;
                if (facePrev != null && facePrev.geom != null) {
                    try {
                        int fx0 = clamp(Math.round(facePrev.geom.cx), 0, w - 1);
                        int fy0 = clamp(Math.round(facePrev.geom.cy), 0, h - 1);
                        int rw2 = Math.max(4, Math.round(facePrev.geom.fw * 0.45f));
                        float sum = 0f; int cnt = 0;
                        for (int yy = Math.max(0, fy0 - rw2); yy < Math.min(h, fy0 + rw2); yy++) {
                            int row = yy * w;
                            for (int xx = Math.max(0, fx0 - rw2); xx < Math.min(w, fx0 + rw2); xx++) {
                                sum += prevDepthN[row + xx]; cnt++;
                            }
                        }
                        if (cnt > 16) dRefN = Math.max(0.12f, sum / cnt);
                    } catch (Throwable ignored) { }
                }
                Relight.Field rf = Relight.buildField(prevDepthN, w, h, relightParams.clone(), dRefN);
                if (rf != null) {
                    int[] fx = px.clone();
                    Relight.applyBand(fx, w, h, 0, rf, w, h);
                    px = fx;
                }
                Log.d("LumixBeauty", "预览光影 用时 " + (System.currentTimeMillis() - tr) + "ms");
            } catch (Throwable rt) {
                Log.d("LumixBeauty", "预览光影失败：" + rt);
            }
        }
        final java.util.ArrayList<SlimFit.Field> shapeFields = new java.util.ArrayList<>();
        for (int fi = 0; fi < nf; fi++) {
            SlimFit.Geom fg = geoms.get(fi);
            if (SlimFit.check(fg, w, h) != null) continue;
            int[] fv = fVals[fi];
            int flowStrength = fFlow[fi];
            SlimFit.Field field = SlimFit.build(fg, w, h,
                    fv[P_CHEEK], fv[P_JAW], fv[P_CHIN], fv[P_EYEBIG],
                    fv[P_NOSETHIN], fv[P_SMILE]);
            if (field != null) shapeFields.add(field);
            if (flowStrength > 0 && fg.lm != null && fg.lm.length >= 956) {
                SlimFit.Field flowField = SlimFit.buildFlow(fg, w, h, flowStrength);
                if (flowField != null) shapeFields.add(flowField);
            }
        }
        overlayFields = shapeFields;
        if (faceOverlay != null) {
            ui.post(new Runnable() { @Override public void run() {
                if (faceOverlay != null) faceOverlay.invalidate();
            }});
        }
        for (SlimFit.Field field : shapeFields) {
            int[] out = new int[n];
            SlimFit.warpArray(px, w, h, field, out);
            px = out;
        }
        // v19.1：身体塑形（预览）—— 之前预览完全没接这条，所以拉滑杆看不到任何变化
        // v36：换成 MLS 版形体塑形（5 滑杆；区分脸部/身体 —— 脸部链路 SlimFit 不动）
        if ((prevBodyPose != null || prevBodyGeo != null)
                && (vals[P_SLIM_WAIST] > 0 || vals[P_SLIM_SHOULDER] > 0 || vals[P_SLIM_ARM] > 0
                    || vals[P_SLIM_HIP] > 0 || vals[P_SLIM_LEG] > 0)) {
            try {
                boolean ok = false;
                if (prevBodyPose != null) {
                    // v38：真实骨骼链路
                    ok = com.fish.lumixhdr.BodyPose.apply(px, w, h, prevBodyPose,
                            w / (float) prevW,
                            vals[P_SLIM_WAIST], vals[P_SLIM_SHOULDER], vals[P_SLIM_ARM],
                            vals[P_SLIM_HIP], vals[P_SLIM_LEG]);
                }
                if (!ok && prevBodyGeo != null) {
                    com.fish.lumixhdr.BodyShapeMLS.apply(px, w, h, prevBodyGeo,
                            prevSeg, prevW, prevH,
                            vals[P_SLIM_WAIST] / 100f, vals[P_SLIM_SHOULDER] / 100f,
                            vals[P_SLIM_ARM] / 100f,
                            -vals[P_SLIM_HIP] / 100f,
                            vals[P_SLIM_LEG] / 100f);
                }
            } catch (Throwable bt) {
                Log.d("LumixBeauty", "身体塑形预览异常：" + bt);
            }
        }
        // v80：基础调整（曝光/对比度/高光/阴影/饱和度/色温）——预览与保存走同一套算法
        if (!Adjust.isOff(adjParams)) {
            try { Adjust.apply(px, w, h, adjParams); } catch (Throwable ignored) { }
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.setPixels(px, 0, w, 0, 0, w, h);
        recipe.apply(a,bmp,prevOrigBmp,prevSeg,w,h,facePrev==null?null:facePrev.geom,recipe.needsHeal() && (spotAiOn || SpotInpaint.available(a)));
        return bmp;
    }

    private void setPreviewBitmap(Bitmap bmp) {
        if (preview == null) return;
        if (!peeking && !comparing) preview.setImageBitmap(bmp);
        clampPan();
        applyPreviewPan();
        if (previewHistogram != null && bmp != null && !bmp.isRecycled()) {
            try { previewHistogram.updateFrom(bmp); } catch (Throwable ignored) { }
        }
        if (splitOn) applySplitLayout();
        if (studioWin != null && studioIv != null && bmp != null && !bmp.isRecycled()) {
            studioIv.setImageBitmap(bmp);
            applyStudioTransform();
        }
        if (shownBmp != null && shownBmp != bmp && shownBmp != prevOrigBmp && !shownBmp.isRecycled()) {
            try { shownBmp.recycle(); } catch (Throwable ignored) { }
        }
        shownBmp = bmp;
    }

    /** 按当前状态刷新预览画面（对比中显示原图，否则显示美化结果）。 */
    private void refreshPreviewImage() {
        if (preview == null) return;
        Bitmap b = comparing ? prevOrigBmp : shownBmp;
        if (b != null && !b.isRecycled()) preview.setImageBitmap(b);
        clampPan();
        applyPreviewPan();
    }

    /** 前后对比：切回原图 / 回到美化结果。 */
    private void toggleCompare() {
        comparing = !comparing;
        if (compareBtn != null) compareBtn.setText(comparing ? "返回效果" : "前后对比");
        refreshPreviewImage();
        if (statusTxt != null) {
            statusTxt.setText(comparing
                    ? "对比中：画面是原图 · 再点一次回到美化结果"
                    : "拖动滑杆实时预览 · 双指放大");
        }
    }

    private boolean hasFace478() {
        for (SlimFit.Geom g : geomsOf(facePrev)) {
            if (g.lm != null && g.lm.length >= 956) return true;
        }
        return false;
    }

    private void setControlsEnabled(boolean on) {
        controlsOn = on;
        try {
            for (int i = 0; i < P_COUNT; i++) {
                if (bars[i] != null) {
                // v19.1：三类滑杆各有各的前提
                //   皮肤   -> 需要皮肤遮罩（prevPlan）
                //   脸部塑形 -> 需要人脸可信（faceTrusted）
                //   身体塑形 -> 需要人物分割（prevBodyGeo），与脸无关
                boolean bodySlim = (i >= P_SLIM_WAIST && i <= P_SLIM_LEG);
                boolean faceShape = (i >= SKIN_COUNT && i < P_SLIM_WAIST);
                boolean en = on && (bodySlim ? (prevBodyPose != null || prevBodyGeo != null)
                        : (faceShape ? faceTrusted : (prevPlan != null)));
                // v81：Ui.Slider 用置灰（setMuted）代替 setEnabled，整行一起变淡
                bars[i].setMuted(!en);
            }
            }
            // 纹理保留 / 精修笔 / 布光预设 / 人物与环境滑杆：都依赖人脸遮罩
            boolean faceOk = on && prevPlan != null;
            for (int i = 0; i < faceSliders.size(); i++) {
                Ui.Slider sl = faceSliders.get(i);
                if (sl != null) sl.setMuted(!faceOk);
            }
            for (int i = 0; i < faceViews.size(); i++) {
                View fv = faceViews.get(i);
                if (fv != null) {
                    setViewEnabledDeep(fv, faceOk);
                    fv.setAlpha(faceOk ? 1f : 0.45f);
                }
            }
            if (flowSlider != null) {
                boolean canFlow = faceOk && hasFace478();
                flowSlider.setMuted(!canFlow);
            }
            if (restoreAllChip != null) {
                boolean canRestore = !loading && !saving && srcFile != null
                        && (on || faceEditActive || !studio.faceSets.isEmpty() || studio.legacyOnly());
                restoreAllChip.setEnabled(canRestore);
                restoreAllChip.setAlpha(canRestore ? 1f : 0.45f);
            }
            if (doneBtn != null) {
                doneBtn.setEnabled(on);
                doneBtn.setAlpha(on ? 1f : 0.45f);
            }
            if (resetBtn != null) {
                resetBtn.setEnabled(on);
                resetBtn.setAlpha(on ? 1f : 0.45f);
            }
            for (Ui.Chip t : presetPills) if (t != null) t.setEnabled(on && faceTrusted);
        } catch (Throwable ignored) { }
    }

    /** 控件组整组启用/禁用：分段按钮、光位板等容器必须把子控件一起关掉。 */
    private static void setViewEnabledDeep(View v, boolean enabled) {
        if (v == null) return;
        v.setEnabled(enabled);
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) setViewEnabledDeep(g.getChildAt(i), enabled);
        }
    }

    // ================= 完成：全分辨率应用 + 另存 =================

    private void doSave() {
        if (saving || loading) return;
        if(projectResult!=null){commitProject();return;}
        final boolean wasAuto = autoSaving;
        autoSaving = false;
        if (srcFile == null || !srcFile.isFile()) {
            snack("没有可保存的照片");
            return;
        }
        if (facePrev == null || facePrev.geom == null) {
            // v18：没检测到脸时，只要开了身体塑形仍然可以保存（跳过瘦脸，只做身体）
            boolean bodyOn = values[P_SLIM_WAIST] > 0 || values[P_SLIM_SHOULDER] > 0
                    || values[P_SLIM_ARM] > 0 || values[P_SLIM_HIP] > 0 || values[P_SLIM_LEG] > 0;
            if (!bodyOn) {
                snack("没有识别到可用的人脸，不需要美化");
                return;
            }
        }
        syncSelectedFace();
        saving = true;
        setControlsEnabled(false);
        if (doneBtn != null) doneBtn.setText("处理中…");
        statusTxt.setText("正在全分辨率应用并另存…");
        final int[] vals = globalVals();
        final int[] fl = flashParams.clone();
        final int[] toneNow = globalTone();
        final int[] makeupNow = globalMakeup();
        final int[] adjNow = adjParams.clone();
        final int[] rlNow = relightParams.clone();   // v83：光影参数走引擎的 pending 通道
        // v84：AI 祛痘走引擎自己的 pending 通道；开关关 / 强度 0 时传 null，引擎完全不走 AI
        final int[] spotNow = (spotAiOn && spotStrength > 0)
                ? new int[]{1, spotStrength, 0} : null;
        final File src = srcFile;
        final PortraitStudio session = exportStudioSnapshot();
        // 自动/批量路径才按男女程度缩放；手动保存保持用户看到的效果
        final int[] genderPctNow = wasAuto ? BeautyAuto.getGenderPct(a) : null;
        new Thread(new Runnable() {
            @Override public void run() {
                BeautyEngine.Extras ex = new BeautyEngine.Extras(adjNow, rlNow, spotNow, session);
                ex.genderPct = genderPctNow;
                final BeautyEngine.Result rr = BeautyEngine.applyFull(a, src, vals, fl, toneNow, makeupNow,
                        "-美化", ex);
                ui.post(new Runnable() {
                    @Override public void run() {
                        saving = false;
                        setControlsEnabled(true);
                        if (doneBtn != null) doneBtn.setText(projectResult==null?"保存":"应用到图层");
                        if (statusTxt != null) statusTxt.setText(rr.message);
                        snack(rr.message.replace('\n', ' '));
                        // 只有真正产出了 -美化.jpg 才提供「删原图」入口（用户要求：前提是触发了美颜）
                        if (rr.outPath != null && rr.outPath.length() > 0 && rr.bytes > 0) {
                            // 成片已落盘：让相册与首页立刻看到新文件（人像精修保存后刷新闭环）
                            try { com.fish.lumixhub.GalleryPage.refreshIfOpen(); } catch (Throwable ignored) { }
                            try { com.fish.lumixhub.MainActivity.refreshHome(); } catch (Throwable ignored) { }
                            if (wasAuto) {
                            try {
                                a.getSharedPreferences(BeautyAuto.PREF, Activity.MODE_PRIVATE)
                                        .edit().putString("done_" + src.getAbsolutePath()
                                                + ":" + src.length(), "1").apply();
                            } catch (Throwable ignored) { }
                        }
                        if (!wasAuto && rr.completeEffects && (!rr.spotRequested || rr.spotApplied)) askDeleteOriginal(src);
                        }
                    }
                });
            }
        }, "BeautySave").start();
    }

    /**
     * 美化成功后询问是否删除原图（v16）。
     * 用户明确要求：只有「触发了美颜」的照片才允许删原图 —— 调用点已由 outPath/bytes 把关。
     */
    private void askDeleteOriginal(final File src) {
        if (src == null || !src.isFile()) return;
        final String name = src.getName();
        if (name.toLowerCase().indexOf("-美化") >= 0) return;   // 绝不删产物
        final Activity act = a;
        if (act == null || act.isFinishing()) return;
        final android.content.SharedPreferences sp =
                act.getSharedPreferences("beauty_del_original", 0);
        final int mode = sp.getInt("mode", 0);                  // 0=每次问 1=总是删 2=总是保留
        if (mode == 2) return;
        if (mode == 1) { deleteOriginalFile(src); return; }
        try {
            // v81：三个选项（删除 / 保留 / 每次都问）用底部选择面板，替代浅色系统弹框
            UiDialog.sheet(act, "删除原图 · 原图：" + name,
                    new String[]{"删除原图（无法恢复）", "保留原图", "以后每次都问"}, null,
                    new UiDialog.OnPick() {
                        @Override public void onPicked(int which) {
                            if (which == 0) {
                                sp.edit().putInt("mode", 0).apply();
                                deleteOriginalFile(src);
                            } else if (which == 1) {
                                sp.edit().putInt("mode", 2).apply();    // 以后不再问
                            } else {
                                sp.edit().putInt("mode", 0).apply();
                            }
                        }
                    });
            if (statusTxt != null) {
                statusTxt.setText("美化版已保存 · 删除原图后相册里也会消失，无法恢复");
            }
        } catch (Throwable t) {
            Log.d(TAG, "askDeleteOriginal failed: " + t);
        }
    }

    /**
     * 删原图。
     * Android 11+ 上 App 没有写权限时不允许直接删别的 App 创建的文件，
     * 必须用 MediaStore.createDeleteRequest() 弹系统授权框（用户在系统弹框里确认后系统自己删）。
     * API < 30 或拿不到 Uri 时退回 ContentResolver.delete / File.delete。
     */
    private void deleteOriginalFile(final File src) {
        if (src == null || !src.isFile()) {
            snack("原图已不存在");
            return;
        }
        final String path = src.getAbsolutePath();
        final String name = src.getName();
        if (name.toLowerCase().indexOf("-美化") >= 0) {
            snack("拒绝删除美化产物");
            return;
        }
        // ① Android 11+：系统删除授权框（唯一官方可行路径）
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            android.net.Uri u = findImageUri(path);
            if (u != null) {
                try {
                    java.util.List<android.net.Uri> one =
                            java.util.Collections.singletonList(u);
                    android.app.PendingIntent pi = android.provider.MediaStore
                            .createDeleteRequest(a.getContentResolver(), one);
                    a.startIntentSenderForResult(pi.getIntentSender(), 0x5EED,
                            null, 0, 0, 0);
                    snack("请在系统弹框中确认删除");
                    Log.d(TAG, "deleteOriginal: createDeleteRequest uri=" + u);
                    return;
                } catch (Throwable t) {
                    Log.d(TAG, "createDeleteRequest failed: " + t);
                }
            } else {
                Log.d(TAG, "deleteOriginal: no MediaStore Uri for " + path);
            }
        }
        // ② 退回：直接 ContentResolver / File
        new Thread(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                String err = "";
                try {
                    android.net.Uri col = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                    int n = a.getContentResolver().delete(col,
                            android.provider.MediaStore.Images.Media.DATA + "=?",
                            new String[]{path});
                    ok = n > 0;
                    if (!ok) err = "MediaStore n=0";
                } catch (Throwable t) {
                    err = t.toString();
                }
                if (!ok) {
                    try {
                        ok = src.delete();
                        if (!ok) err = err + " | file.delete=false";
                    } catch (Throwable t) {
                        err = err + " | " + t;
                    }
                }
                final boolean fok = ok;
                final String ferr = err;
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (fok) {
                            snack("已删除原图 " + name);
                            if (statusTxt != null) statusTxt.setText("已删除原图 " + name + "，美化版已保留");
                            // 原图已删除：相册详情若正引用它，需要立刻收口
                            try { com.fish.lumixhub.GalleryPage.refreshIfOpen(); } catch (Throwable ignored) { }
                            try { com.fish.lumixhub.MainActivity.refreshHome(); } catch (Throwable ignored) { }
                        } else {
                            snack("删除失败（需系统授权，可能需手动删）：" + ferr);
                        }
                    }
                });
            }
        }, "BeautyDelOrig").start();
    }

    /** 用文件绝对路径查 MediaStore Uri（系统删除授权框需要 Uri） */
    private android.net.Uri findImageUri(String absPath) {
        try {
            android.net.Uri col = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            android.database.Cursor c = a.getContentResolver().query(col,
                    new String[]{android.provider.MediaStore.Images.Media._ID},
                    android.provider.MediaStore.Images.Media.DATA + "=?",
                    new String[]{absPath}, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) {
                        long id = c.getLong(0);
                        return android.content.ContentUris.withAppendedId(col, id);
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "findImageUri failed: " + t);
        }
        return null;
    }

    /** 全分辨率应用：工作分辨率定位/建遮罩 → 全分辨率区域 remap → 另存 -美化.jpg */
    private String applyFull(File src, int[] vals) {
        final long t0 = System.currentTimeMillis();
        Bitmap work = null, full = null;
        try {
            work = decodeUpright(src, WORK_SIDE);
            if (work == null) return "无法解码原图";
            final int ww = work.getWidth(), wh = work.getHeight();
            FaceFind.Found ff = FaceFind.find(work, a);
            SlimFit.Geom gw = ff.geom;
            if (gw == null) gw = geomFromPreview(ww, wh);
            if (gw == null) return "未检测到人脸，未保存";
            // 几何合理性闸门（工作分辨率再校一次）：不可信就只做皮肤、不做瘦脸
            String gate = SlimFit.check(gw, ww, wh);
            boolean trusted = (gate == null);
            SlimFit.Field field = trusted ? SlimFit.build(gw, ww, wh,
                    vals[P_CHEEK], vals[P_JAW], vals[P_CHIN], vals[P_EYEBIG]) : null;
            if (!trusted) {
                Log.d("LumixBeauty", "全分辨率几何闸门拒绝：reason=" + gate + " box="
                        + Math.round(gw.bx) + "," + Math.round(gw.by) + " "
                        + Math.round(gw.bw) + "x" + Math.round(gw.bh)
                        + " ed=" + Math.round(gw.ed) + " fw=" + Math.round(gw.fw));
            }
            boolean skin = vals[P_SMOOTH] > 0 || vals[P_WHITEN] > 0 || vals[P_EVEN] > 0
                    || vals[P_SPOT] > 0 || vals[P_EYES] > 0;
            Portrait.Plan wplan = null;
            long tPlan = 0;
            if (skin) {
                long tp = System.currentTimeMillis();
                int[] wp = new int[ww * wh];
                work.getPixels(wp, 0, ww, 0, 0, ww, wh);
                byte[] wr = new byte[ww * wh], wg = new byte[ww * wh], wb = new byte[ww * wh];
                for (int i = 0; i < wp.length; i++) {
                    int c = wp[i];
                    wr[i] = (byte) ((c >> 16) & 0xFF);
                    wg[i] = (byte) ((c >> 8) & 0xFF);
                    wb[i] = (byte) (c & 0xFF);
                }
                wp = null;
                Portrait.Params pp = beautyParams(vals);
                Portrait.Face pf = toFace(gw);
                wplan = Portrait.buildPlan(wr, wg, wb, ww, wh, new Portrait.Face[]{pf}, 100, pp, null);
                wr = wg = wb = null;
                tPlan = System.currentTimeMillis() - tp;
            }
            work.recycle();
            work = null;

            full = decodeUpright(src, 0);
            if (full == null) return "无法解码全分辨率原图";
            if (!full.isMutable()) {
                Bitmap m = full.copy(Bitmap.Config.ARGB_8888, true);
                try { full.recycle(); } catch (Throwable ignored) { }
                full = m;
            }
            final int fullW = full.getWidth(), fullH = full.getHeight();
            SlimFit.Geom gF = scaleGeom(gw, ww, wh, fullW, fullH);

            long tSkin = 0, tWarp = 0;
            // ---------- ① 皮肤：全分辨率区域（遮罩从工作分辨率上采样）----------
            if (skin && wplan != null) {
                long ts = System.currentTimeMillis();
                final int ed = Math.round(gF.ed);
                final int ccx = Math.round(gF.cx);
                final int ccy = Math.round(gF.cy + 0.22f * ed);
                int rx = Math.round(ed * 1.12f * 1.45f) + 6;
                int ry = Math.round(ed * 1.42f * 1.45f) + 6;
                int rx0 = clamp(ccx - rx, 0, fullW), rx1 = clamp(ccx + rx, 0, fullW);
                int ry0 = clamp(ccy - ry, 0, fullH), ry1 = clamp(ccy + ry, 0, fullH);
                final int rw = rx1 - rx0, rh = ry1 - ry0;
                if (rw > 8 && rh > 8) {
                    byte[] mask = new byte[rw * rh];
                    byte[] prot = new byte[rw * rh];
                    byte[] eye = null;
                    upsampleMask(wplan.mask, ww, wh, mask, rw, rh, rx0, ry0, fullW, fullH);
                    upsampleMask(wplan.protect, ww, wh, prot, rw, rh, rx0, ry0, fullW, fullH);
                    if (vals[P_EYES] > 0 && wplan.eye != null) {
                        eye = new byte[rw * rh];
                        upsampleMask(wplan.eye, ww, wh, eye, rw, rh, rx0, ry0, fullW, fullH);
                    }
                    int[] rp = new int[rw * rh];
                    full.getPixels(rp, 0, rw, rx0, ry0, rw, rh);
                    byte[] rr = new byte[rw * rh], gg = new byte[rw * rh], bb = new byte[rw * rh];
                    for (int i = 0; i < rp.length; i++) {
                        int c = rp[i];
                        rr[i] = (byte) ((c >> 16) & 0xFF);
                        gg[i] = (byte) ((c >> 8) & 0xFF);
                        bb[i] = (byte) (c & 0xFF);
                    }
                    Portrait.Params pp = beautyParams(vals);
                    Portrait.Plan rplan = new Portrait.Plan();
                    rplan.w = rw;
                    rplan.h = rh;
                    rplan.p = pp;
                    rplan.mask = mask;
                    rplan.protect = prot;
                    rplan.eye = eye;
                    rplan.beautyActive = true;
                    rplan.radMul = Math.round(Math.max(fullW, fullH) * 100f / WORK_SIDE);
                    rplan.applyBeauty(rr, gg, bb, rw, rh);
                    for (int i = 0; i < rp.length; i++) {
                        rp[i] = 0xFF000000 | ((rr[i] & 0xFF) << 16) | ((gg[i] & 0xFF) << 8) | (bb[i] & 0xFF);
                    }
                    full.setPixels(rp, 0, rw, rx0, ry0, rw, rh);
                    rp = null; rr = gg = bb = null; mask = prot = eye = null;
                }
                wplan.mask = null;
                wplan.protect = null;
                wplan.eye = null;
                wplan = null;
                tSkin = System.currentTimeMillis() - ts;
            }

            // ---------- ② 塑形：全分辨率区域反向采样 ----------
            if (field != null) {
                long tw = System.currentTimeMillis();
                final float s = (fullW / (float) ww + fullH / (float) wh) * 0.5f;
                final int maxD = Math.round(field.maxAbs * s) + 3;
                int x0 = clamp((int) Math.floor(field.bx0 * s) - maxD, 0, fullW);
                int x1 = clamp((int) Math.ceil((field.bx1 + 1) * s) + maxD, 0, fullW);
                int y0 = clamp((int) Math.floor(field.by0 * s) - maxD, 0, fullH);
                int y1 = clamp((int) Math.ceil((field.by1 + 1) * s) + maxD, 0, fullH);
                if (x1 - x0 > 8 && y1 - y0 > 8) {
                    final int pad = maxD + 4;
                    int sx0 = clamp(x0 - pad, 0, fullW), sx1 = clamp(x1 + pad, 0, fullW);
                    int sy0 = clamp(y0 - pad, 0, fullH), sy1 = clamp(y1 + pad, 0, fullH);
                    final int sw = sx1 - sx0, sh = sy1 - sy0;
                    final int ow = x1 - x0, oh = y1 - y0;
                    int[] srx = new int[sw * sh];
                    full.getPixels(srx, 0, sw, sx0, sy0, sw, sh);
                    int[] dst = new int[ow * oh];
                    SlimFit.warpRegion(srx, sw, sh, sx0, sy0, dst, ow, oh, x0, y0,
                            ww, wh, fullW, fullH, field);
                    full.setPixels(dst, 0, ow, x0, y0, ow, oh);
                    srx = null; dst = null;
                }
                tWarp = System.currentTimeMillis() - tw;
            }

            // ---------- ③ 另存「原名-美化.jpg」（不覆盖原图）----------
            File dir = src.getParentFile();
            String base = src.getName().replaceAll("(?i)\\.(jpe?g|png)$", "");
            OutputStore.Written w = OutputStore.writeJpeg(a, full, dir.getAbsolutePath(),
                    base + "-美化.jpg", "beauty:" + src.getName(), 92);
            long cost = System.currentTimeMillis() - t0;
            Log.d("LumixBeauty", "save out=" + w.absPath + " " + fullW + "x" + fullH
                    + " bytes=" + w.bytes + " cost=" + cost + "ms plan=" + tPlan
                    + " skin=" + tSkin + " warp=" + tWarp
                    + " face=" + gw.info()
                    + " trusted=" + trusted + (gate == null ? "" : " gate=" + gate)
                    + " field=" + (field == null ? "未变形" : field.info));
            try { full.recycle(); } catch (Throwable ignored) { }
            full = null;

            // run-log（人工复核用）
            try {
                JSONObject o = new JSONObject();
                o.put("src", src.getAbsolutePath());
                o.put("out", w.absPath);
                o.put("out_name", w.name);
                o.put("bytes", w.bytes);
                o.put("width", fullW);
                o.put("height", fullH);
                o.put("elapsed_ms", cost);
                o.put("plan_ms", tPlan);
                o.put("skin_ms", tSkin);
                o.put("warp_ms", tWarp);
                o.put("faces", 1);
                JSONObject v = new JSONObject();
                for (int i = 0; i < P_COUNT; i++) v.put(P_NAMES[i], vals[i]);
                o.put("params", v);
                o.put("face", gw.info());
                o.put("face_trusted", trusted);
                o.put("face_gate", gate == null ? "" : gate);
                o.put("field", field == null ? "" : field.info);
                RunLog.appendEvent(a, "beauty_save", o);
            } catch (Throwable ignored) { }

            return (w.bytes > 0 ? "已保存 " : "已写文件 ")
                    + (w.name == null ? base + "-美化.jpg" : w.name)
                    + "  " + fullW + "x" + fullH
                    + "  " + (cost / 1000) + "." + (cost % 1000) / 100 + "s"
                    + (trusted ? "" : "（人脸框不可信，已跳过瘦脸）");
        } catch (Throwable t) {
            return "保存失败：" + t;
        } finally {
            try { if (work != null && !work.isRecycled()) work.recycle(); } catch (Throwable ignored) { }
            try { if (full != null && !full.isRecycled()) full.recycle(); } catch (Throwable ignored) { }
        }
    }

    /** 预览分辨率的人脸几何 → 工作分辨率（万一工作分辨率检测失败时兜底） */
    private SlimFit.Geom geomFromPreview(int ww, int wh) {
        if (facePrev == null || facePrev.geom == null || prevW <= 0) return null;
        float s = (ww / (float) prevW + wh / (float) prevH) * 0.5f;
        return facePrev.geom.scaled(s);
    }

    /** 工作分辨率几何 → 全分辨率几何 */
    private static SlimFit.Geom scaleGeom(SlimFit.Geom g, int ww, int wh, int fullW, int fullH) {
        SlimFit.Geom o = new SlimFit.Geom();
        o.ux = g.ux; o.uy = g.uy; o.vx = g.vx; o.vy = g.vy;
        o.cx = g.cx * fullW / ww;
        o.cy = g.cy * fullH / wh;
        float s = (fullW / (float) ww + fullH / (float) wh) * 0.5f;
        o.ed = g.ed * s;
        o.fw = g.fw * s;
        o.fh = g.fh * s;
        o.ex1 = g.ex1 * s; o.ey1 = g.ey1 * s;
        o.ex2 = g.ex2 * s; o.ey2 = g.ey2 * s;
        return o;
    }

    /** 遮罩从工作分辨率双线性上采样到全分辨率区域 */
    private static void upsampleMask(byte[] src, int sw, int sh, byte[] dst,
                                     int dw, int dh, int dx0, int dy0, int fullW, int fullH) {
        if (src == null || dst == null) return;
        final float fx = (float) sw / Math.max(1, fullW);
        final float fy = (float) sh / Math.max(1, fullH);
        for (int y = 0; y < dh; y++) {
            float sy = (dy0 + y) * fy;
            if (sy < 0f) sy = 0f;
            if (sy > sh - 1) sy = sh - 1;
            int y0 = (int) sy;
            int y1 = (y0 + 1 < sh) ? y0 + 1 : y0;
            float ay = sy - y0;
            int row = y * dw;
            int r0 = y0 * sw, r1 = y1 * sw;
            for (int x = 0; x < dw; x++) {
                float sx = (dx0 + x) * fx;
                if (sx < 0f) sx = 0f;
                if (sx > sw - 1) sx = sw - 1;
                int x0 = (int) sx;
                int x1 = (x0 + 1 < sw) ? x0 + 1 : x0;
                float ax = sx - x0;
                int v00 = src[r0 + x0] & 0xFF, v10 = src[r0 + x1] & 0xFF;
                int v01 = src[r1 + x0] & 0xFF, v11 = src[r1 + x1] & 0xFF;
                int v = Math.round((1f - ax) * (1f - ay) * v00 + ax * (1f - ay) * v10
                        + (1f - ax) * ay * v01 + ax * ay * v11);
                dst[row + x] = (byte) (v > 255 ? 255 : (v < 0 ? 0 : v));
            }
        }
    }

    private static Portrait.Params beautyParams(int[] vals) {
        return BeautyEngine.portraitParams(vals);
    }

    /** 从整图遮罩（w×h）裁出一块 ROI 蒙版；源为空返回 null。 */
    private static byte[] cropMask(byte[] src, int sw, int sh, int x0, int y0, int cw, int ch) {
        if (src == null || cw <= 0 || ch <= 0 || x0 < 0 || y0 < 0 || x0 + cw > sw || y0 + ch > sh) return null;
        if (src.length < sw * sh) return null;
        byte[] out = new byte[cw * ch];
        for (int y = 0; y < ch; y++) {
            System.arraycopy(src, (y0 + y) * sw + x0, out, y * cw, cw);
        }
        return out;
    }

    private static java.util.List<SlimFit.Geom> geomsOf(FaceFind.Found ff) {
        java.util.ArrayList<SlimFit.Geom> out = new java.util.ArrayList<>();
        if (ff == null) return out;
        if (ff.geoms != null) for (SlimFit.Geom g : ff.geoms) if (g != null) out.add(g);
        if (out.isEmpty() && ff.geom != null) out.add(ff.geom);
        return out;
    }

    private static Portrait.Face[] toFaces(FaceFind.Found ff) {
        java.util.List<SlimFit.Geom> gs = geomsOf(ff);
        if (gs.isEmpty()) return new Portrait.Face[0];
        Portrait.Face[] out = new Portrait.Face[gs.size()];
        for (int i = 0; i < out.length; i++) out[i] = toFace(gs.get(i));
        return out;
    }

    private static Portrait.Face toFace(SlimFit.Geom g) {
        Portrait.Face f = new Portrait.Face();
        f.lm = g.lm;      // 478 点（真实下颌线/眼轮廓）→ Portrait 建多边形遮罩
        f.eyeDist = Math.max(6, Math.round(g.ed));
        f.lx = Math.round(g.ex1);
        f.ly = Math.round(g.ey1);
        f.rx = Math.round(g.ex2);
        f.ry = Math.round(g.ey2);
        f.w = Math.max(8, Math.round(g.fw));
        f.h = Math.max(8, Math.round(g.fh * 1.8f));
        f.x = Math.max(0, Math.round(g.cx - g.fw * 0.5f));
        f.y = Math.max(0, Math.round(g.cy - g.fh * 0.44f));
        f.conf = 1f;
        return f;
    }

    // ================= 解码（EXIF 摆正） =================

    /**
     * 解码 JPEG 到指定长边（maxLong<=0 = 原尺寸）并按 EXIF 方向摆正。
     * 全分辨率时请求 inMutable，调用方可以直接 setPixels。
     */
    public static Bitmap decodeUpright(File f, int maxLong) {
        if (f == null || !f.isFile()) return null;
        BitmapFactory.Options b = new BitmapFactory.Options();
        b.inJustDecodeBounds = true;
        try { BitmapFactory.decodeFile(f.getAbsolutePath(), b); } catch (Throwable t) { return null; }
        if (b.outWidth <= 0 || b.outHeight <= 0) return null;
        int sample = 1;
        if (maxLong > 0) {
            while (b.outWidth / sample > maxLong * 2 && b.outHeight / sample > maxLong * 2) sample *= 2;
            if (sample > 1 && b.outWidth / (sample * 2) >= maxLong && b.outHeight / (sample * 2) >= maxLong) sample *= 2;
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = Math.max(1, sample);
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        o.inMutable = (maxLong <= 0);
        Bitmap bmp = null;
        try { bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), o); } catch (Throwable t) { bmp = null; }
        if (bmp == null) {
            o.inSampleSize = Math.max(1, sample) * 2;
            o.inMutable = true;
            try { bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), o); } catch (Throwable t) { return null; }
            if (bmp == null) return null;
        }
        if (maxLong > 0) {
            int L = Math.max(bmp.getWidth(), bmp.getHeight());
            if (L > maxLong) {
                float sc = (float) maxLong / L;
                Bitmap s = null;
                try {
                    s = Bitmap.createScaledBitmap(bmp,
                            Math.max(1, Math.round(bmp.getWidth() * sc)),
                            Math.max(1, Math.round(bmp.getHeight() * sc)), true);
                } catch (Throwable ignored) { }
                if (s != null && s != bmp) { bmp.recycle(); bmp = s; }
            }
        }
        int orient = readOrientation(f);
        return applyOrientation(bmp, orient);
    }

    private static int readOrientation(File f) {
        try {
            android.media.ExifInterface ex = new android.media.ExifInterface(f.getAbsolutePath());
            return ex.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL);
        } catch (Throwable t) {
            return android.media.ExifInterface.ORIENTATION_NORMAL;
        }
    }

    private static Bitmap applyOrientation(Bitmap bmp, int orient) {
        if (bmp == null || orient <= 0 || orient == 1) return bmp;
        Matrix m = new Matrix();
        switch (orient) {
            case 2: m.postScale(-1f, 1f); break;
            case 3: m.postRotate(180f); break;
            case 4: m.postScale(1f, -1f); break;
            case 5: m.postRotate(90f); m.postScale(-1f, 1f); break;
            case 6: m.postRotate(90f); break;
            case 7: m.postRotate(-90f); m.postScale(-1f, 1f); break;
            case 8: m.postRotate(-90f); break;
            default: return bmp;
        }
        try {
            Bitmap out = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (out != null && out != bmp) {
                bmp.recycle();
                return out;
            }
        } catch (Throwable ignored) { }
        return bmp;
    }

    // ---------------- 小工具 ----------------

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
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
