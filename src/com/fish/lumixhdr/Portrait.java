package com.fish.lumixhdr;

/**
 * 人像优化（模拟闪光 + 美颜）—— 工作分辨率整数实现。
 *
 * 为什么单独成类、且不 import 任何 android 类：
 *   · 所有效果（遮罩 / 加权 / 磨皮 / 美白 / 肤色均匀 / 亮眼 / 祛斑 / 立体）都是
 *     byte[] / short[] 上的整数运算，方便在 PC 上单独跑数值自测（tools/portrait_selftest）；
 *   · 只有「找人脸」这一步必须走 android.media.FaceDetector，放在 PortraitDetect 里。
 *
 * 硬约束（任务书 §3）：
 *   · 遮罩、参数、导向滤波引导图全部在 1600 长边工作分辨率（FullResMerger.WORK_SIDE）算；
 *   · 全分辨率只做逐像素套用 + 192 行条带（由 FullResMerger.addDetail 按 detail[] 衰减细节）；
 *   · 全程整数 / 查表，没有逐像素 float pow/exp；盒式模糊复用 HdrLook.boxBlurH/V。
 *
 * 两个模块：
 *   A) 模拟闪光（不额外拍摄，只改融合权重）
 *      人脸椭圆内 → 亮帧（0EV/+1EV）权重↑、已溢出的亮帧自动排除；
 *      椭圆外     → 暗帧（-1/-2EV）权重↑，背景沉下去；
 *      椭圆边界羽化 → 看起来像补光的光线衰减。
 *   B) 美颜（像素蛋糕式参数化 + 预设）
 *      磨皮（导向滤波式边缘保持基底 + 频率分离）/ 美白 / 肤色均匀 / 亮眼 /
 *      祛斑祛痘 / 立体（默认关），全部乘皮肤遮罩；眼周、唇部、深色区域受保护。
 *
 * v81 两处修正（数值可在 PC 上用 PortraitMath 单测复现）：
 *   ① 肤色均匀的局部色度均值改成【遮罩加权】（PortraitMath.maskedMeanH/V）：
 *      旧写法对整个区域做普通盒式模糊，窗口里的背景/头发/眼白/唇色一起进平均，
 *      皮肤被背景色度带偏（实测强蓝背景旁 Cb +18 / Cr -11，默认档 +3/-4）→ 偏色。
 *   ② 祛斑力度改成【按滑杆线性】+ 阈值随力度从 18 降到 6：
 *      旧的超线性曲线让 25~40 档完全无效（22 级瑕疵去除量 0 级）。
 *      默认档（<=20）仍然完全不动，逐字节保持旧观感。
 */
public final class Portrait {

    private Portrait() { }

    // ------------------------------------------------------------------
    // 参数（0~100，与 UI 一一对应）
    // ------------------------------------------------------------------

    /** 预设名（横向胶囊，命名参考像素蛋糕） */
    /** 没检测到人脸时的统一日志文案（PortraitDetect / buildPlan / run-log 共用） */
    public static final String NO_FACE_LOG = "未检测到人脸，已跳过人像优化";

    public static final String[] PRESET_NAMES = {"自然", "通透", "奶油", "立体", "写真"};
    /** 参数名（顺序与 PRESETS 列一致） */
    public static final String[] PARAM_NAMES = {"磨皮", "美白", "肤色均匀", "亮眼", "祛斑祛痘", "立体"};

    public static final int PARAM_SMOOTH = 0;
    public static final int PARAM_WHITEN = 1;
    public static final int PARAM_EVEN = 2;
    public static final int PARAM_EYES = 3;
    public static final int PARAM_SPOT = 4;
    public static final int PARAM_CONTOUR = 5;
    public static final int PARAM_COUNT = 6;

    // ------------------------------------------------------------------
    // v12：478 点真实轮廓遮罩常数
    // ------------------------------------------------------------------

    /**
     * 脸部外轮廓：MediaPipe FACEMESH_FACE_OVAL（35 点绕一圈闭合）。
     * 含下颌线 16 点（152/148/176/149/150/136/172/58/132/93/234 + 377/400/378/379/365/397/288/361/323/454）、
     * 脸颊锚点 234/454、颞部 127/162/21/54/103/67/109/10/338/297/332/284/251/389/356。
     */
    static final int[] LM_FACE_OVAL = {
            10, 338, 297, 332, 284, 251, 389, 356, 454, 323, 361, 397, 365, 379, 378,
            400, 377, 152, 148, 176, 149, 150, 136, 172, 58, 132, 93, 234, 127, 162,
            21, 54, 103, 67, 109};
    /** 左眼轮廓（MediaPipe 33/7/163/144/145/153/154/155/133，绕一圈） */
    static final int[] LM_EYE_POLY_L = {33, 7, 163, 144, 145, 153, 154, 155, 133};
    /** 右眼轮廓（MediaPipe 362/382/381/380/374/373/390/249/263，绕一圈） */
    static final int[] LM_EYE_POLY_R = {362, 382, 381, 380, 374, 373, 390, 249, 263};
    /** 立体感羽化宽度 = 0.25 × 脸宽；从真实下颌线「向内」羽化，多边形外 alpha 恒为 0 */
    static final float CONTOUR_FEATHER_K = 0.25f;
    /** 眼轮廓羽化半径（px，2~3px；多边形外不再扩散提亮） */
    static final int EYE_FEATHER_PX = 2;
    /**
     * v13.4 亮眼重做（用户实机反馈：几乎不动）：
     *   ① 眼轮廓多边形外扩 2px（羽化带），虹膜天然在多边形内；
     *   ② 强度上限回到 80%（v12 曾压到 45%）；
     *   ③ 高光保护改成软衰减：Y 0.9→1.0 线性降到 0（不再硬跳过）；
     *   ④ 眼白（低饱和+高亮）单独小幅提亮 Δ≤12；虹膜做微对比。
     */
    static final int EYE_STRENGTH_PCT = 80;
    /** 眼内基础提亮上限（级，满档） */
    static final int EYE_LIFT_MAX = 18;
    /** 眼白额外提亮上限（级） */
    static final int EYE_WHITE_MAX = 12;
    /** 虹膜微对比系数（×1000 缩放） */
    static final int EYE_SHARP_PCT = 55;
    /** 眼白判定：低饱和阈值（|Cb-128|+|Cr-128|） */
    static final int EYE_WHITE_SAT = 22;
    /** coreR 的归一化尺度：距离=0.42×脸宽处视为脸中心（coreR=0） */
    static final float CONTOUR_RADIUS_K = 0.42f;
    /**
     * v13.2 立体感重做（用户反馈：旧版把鼻中点亮成光斑，很假）：
     * 改成两段式柔和塑形 —— ① 鼻梁中线轻提亮（满档 Δ≤6 级，沿鼻梁纵向渐变）
     * ② 颧骨下方/脸颊外侧轻压暗（满档 Δ≤8 级，羽化 ≥0.3×脸宽）。禁止中心亮斑。
     */
    static final int CONTOUR_BRIGHT_MAX = 6;
    static final int CONTOUR_DARK_MAX = 8;
    /**
     * v13.4 整脸皮肤多边形（478）：额头一线（10/338/297/332/284/251/21/54/103/67/109）
     * + 颞部 + 脸颊（234/454）+ 下颌线（16 点）+ 下巴。用它与肤色色域取交得到 skin mask，
     * 覆盖额头 / 眼窝上缘 / 下巴（旧版用「向内羽化 0.25fw 的脸多边形」，额头被削掉一圈）。
     */
    static final int[] LM_SKIN_FACE = {
            10, 338, 297, 332, 284, 251, 389, 356, 454, 323, 361, 397, 365, 379, 378,
            400, 377, 152, 148, 176, 149, 150, 136, 172, 58, 132, 93, 234, 127, 162,
            21, 54, 103, 67, 109};

    /** 鼻梁中线点（478）：鼻根 168 → 6 → 197 → 鼻尖 195 */
    static final int[] LM_NOSE_LINE = {168, 6, 197, 195};
    /** 鼻梁半宽 = 0.12×脸宽 */
    static final float NOSE_HALF_K = 0.12f;
    /** 脸颊压暗椭圆：中心 = 颧骨点(234/454) 内移 0.12fw + 下移 0.24fw；半径 0.30fw / 0.22fw */
    static final float CHEEK_OFF_X_K = 0.12f;
    static final float CHEEK_OFF_Y_K = 0.24f;
    static final float CHEEK_RX_K = 0.30f;
    static final float CHEEK_RY_K = 0.22f;

    // ------------------------------------------------------------------
    // v13：皮肤类参数强度曲线
    // ------------------------------------------------------------------
    // 需求：新的 100 档 ≈ v12 的 1.8~2.2 倍强度，但**默认档观感必须完全不变**。
    // 做法：不直接放大滑杆值（会被 eff() 的 0~100 截断），而是在「强度 Q100」上做一条
    // 以出厂默认档为锚点的曲线：grade(v) = v（v ≤ 默认档，逐字节保持 v12 行为）；
    // v > 默认档时线性放大的量，使 v=100 时达到 MULT_*（200 = 2.0 倍、160 = 1.6 倍）。
    // 各效果再把这个「强度」线性地乘进自己的实现系数（半径 / 保留率 / 提亮量 / 阈值），
    // 所以默认档的整数运算顺序和 v12 一模一样 —— 同参数输出逐像素相同。

    /** 出厂默认滑杆值（BeautyEngine.defaultParams 的皮肤部分）——强度曲线锚点 */
    public static final int DEF_SMOOTH = 40;
    public static final int DEF_WHITEN = 18;
    public static final int DEF_EVEN = 25;
    public static final int DEF_EYES = 20;
    public static final int DEF_SPOT = 20;
    /** 100 档相对默认档的倍率（×100）：磨皮/美白/肤色均匀/祛斑 2.0×，亮眼 1.6× */
    public static final int MULT_SMOOTH = 200;
    public static final int MULT_WHITEN = 100;   // v13.4 用户实机反馈：美白太夸张 → 改回 1.0×（其余保持 2×）
    public static final int MULT_EVEN = 200;
    public static final int MULT_EYES = 145;
    public static final int MULT_SPOT = 200;
    /** 磨皮半径滑杆默认值（40+50=90 与 v12 一致；100 档上限 +50%：140 → 190） */
    public static final int DEF_SMOOTH_R = 50;
    /** 磨皮增强档半径额外放大上限（占默认档的百分比，25 = 半径 ×1.25） */
    static final int RAD_GAIN_MAX_PCT = 25;
    /**
     * 磨皮「边缘保护」阈值常数（v12 = 220）：亮度残差 d 的边缘保留权重 = d²/(d²+EDGE_CONST)。
     * 这是磨皮实际强度的主控门 —— 常数越大，越多中频纹理被当成「平坦区」抹掉。
     * v13：增强档把它按 EDGE_GAIN_MAX_PCT 线性放大（默认档不动 → 逐字节保持 v12）。
     */
    static final int EDGE_CONST0 = 220;
    static final int EDGE_GAIN_MAX_PCT = 200;
    /** 美白：亮度提升系数（与 v12 相同，放大由 whitenG 承担） */
    static final int WHITEN_LIFT_K = 26;
    /** 肤色均匀增强档：色度平滑半径放大上限（200 = ×3，由 evenG 线性给到） */
    static final int EVEN_RAD_GAIN_MAX_PCT = 110;
    /**
     * 祛斑增强档：亮斑阈值下降量（18 → 18-SPOT_TH_DROP）+ 去除力度上限。
     * v81：SPOT_TH_DROP 由 10 提到 12（阈值 18 → 6）。
     * 原因（实测）：旧阈值 18 远高于典型瑕疵的亮度残差 —— 12~16 级的痘印在任何档位
     * 都检测不到，22 级的也只去掉 6/22，滑杆拉到 100 还留着三分之一。
     */
    static final int SPOT_TH_DROP = 12;
    static final int SPOT_F_MAX = 256;

    /**
     * 预设取值表：[预设][磨皮, 美白, 肤色均匀, 亮眼, 祛斑, 立体]，0~100。
     * 取值思路（像素蛋糕同类预设的观感定位）：
     *   自然 = 轻微去油光、不改变肤色基调；通透 = 提亮去黄 + 亮眼，日系；
     *   奶油 = 重度磨皮 + 柔肤色，保留一点亮眼；立体 = 弱磨皮 + 明显轮廓光；
     *   写真 = 均衡偏强，适合出片。全部保守上限 62，避免塑料感（数值可在 UI 上再调）。
     */
    static final int[][] PRESETS = {
            {40, 18, 25, 20, 25,  0},
            {45, 34, 35, 40, 30, 12},
            {62, 26, 45, 15, 25,  0},
            {35, 20, 20, 25, 20, 55},
            {52, 30, 38, 35, 40, 35},
    };

    /** 模拟闪光默认值（开关默认关；打开后按这组值起手） */
    public static final int DEF_FILL = 60;      // 补光强度 %
    public static final int DEF_DARKEN = 40;    // 背景压暗 %
    public static final int DEF_RADIUS = 100;   // 影响半径 %
    public static final int DEF_TOTAL = 70;     // 美颜总强度 %

    /** 全部参数容器（HdrState 持久化 / UI / RunLog 共用一份结构） */
    public static final class Params {
        public boolean flashOn = false;
        public int flashFill = DEF_FILL;
        public int flashDarken = DEF_DARKEN;
        public int flashRadius = DEF_RADIUS;

        public boolean beautyOn = false;
        /** 预设下标 0..4；-1 = 自定义 */
        public int preset = 0;

        /** 瘦脸开关（v0.7，默认关） */
        public boolean slimOn = false;
        /** 瘦脸预设 0 自然 / 1 精致 / 2 小脸 */
        public int slimPreset = 1;
        public int total = DEF_TOTAL;
        public int[] v = new int[PARAM_COUNT];

        public Params() {
            loadPreset(0);
        }

        public void loadPreset(int idx) {
            if (idx < 0 || idx >= PRESETS.length) return;
            preset = idx;
            for (int i = 0; i < PARAM_COUNT; i++) v[i] = PRESETS[idx][i];
        }

        public String presetName() {
            if (preset < 0 || preset >= PRESET_NAMES.length) return "自定义";
            return PRESET_NAMES[preset];
        }

        /** 参数被单独调整 → 进入「自定义」 */
        public void markCustom() {
            preset = -1;
        }

        public boolean anyOn() {
            return flashOn || beautyOn || slimOn;
        }

        /** 瘦脸预设名 */
        public String slimPresetName() {
            if (slimPreset < 0 || slimPreset >= Slim.PRESET_NAMES.length) return Slim.PRESET_NAMES[0];
            return Slim.PRESET_NAMES[slimPreset];
        }

        /** 有实际效果要做（美颜总强度为 0 时等于关） */
        public boolean beautyActive() {
            return beautyOn && total > 0;
        }

        public String summary() {
            StringBuilder sb = new StringBuilder();
            if (flashOn) sb.append("闪光 ").append(flashFill).append("%");
            if (beautyOn) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append("美颜 ").append(presetName()).append(" ").append(total).append("%");
            }
            if (slimOn) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append("瘦脸 ").append(slimPresetName());
            }
            if (sb.length() == 0) sb.append("关");
            return sb.toString();
        }

        public Params copy() {
            Params p = new Params();
            p.flashOn = flashOn;
            p.flashFill = flashFill;
            p.flashDarken = flashDarken;
            p.flashRadius = flashRadius;
            p.beautyOn = beautyOn;
            p.preset = preset;
            p.total = total;
            p.slimOn = slimOn;
            p.slimPreset = slimPreset;
            for (int i = 0; i < PARAM_COUNT; i++) p.v[i] = v[i];
            return p;
        }

        /** 按预设号新建一份参数（桌面自测 / 预设预览用） */
        public static Params fromPreset(int idx) {
            Params p = new Params();
            p.loadPreset(idx);
            return p;
        }

        public static Params fromState(HdrState st) {
            Params p = new Params();
            if (st == null) return p;
            p.flashOn = st.getFlashOn();
            p.flashFill = st.getFlashFill();
            p.flashDarken = st.getFlashDarken();
            p.flashRadius = st.getFlashRadius();
            p.beautyOn = st.getBeautyOn();
            p.preset = st.getBeautyPreset();
            p.total = st.getBeautyTotal();
            p.slimOn = st.getSlimOn();
            p.slimPreset = st.getSlimPreset();
            for (int i = 0; i < PARAM_COUNT; i++) p.v[i] = st.getBeautyParam(i);
            return p;
        }

        public void saveTo(HdrState st) {
            if (st == null) return;
            st.setFlashOn(flashOn);
            st.setFlashFill(flashFill);
            st.setFlashDarken(flashDarken);
            st.setFlashRadius(flashRadius);
            st.setBeautyOn(beautyOn);
            st.setBeautyPreset(preset);
            st.setBeautyTotal(total);
            st.setSlimOn(slimOn);
            st.setSlimPreset(slimPreset);
            for (int i = 0; i < PARAM_COUNT; i++) st.setBeautyParam(i, v[i]);
        }
    }

    // ------------------------------------------------------------------
    // 人脸（工作分辨率坐标；PortraitDetect 检测后换算好再传进来）
    // ------------------------------------------------------------------

    public static final class Face {
        public int x, y, w, h;      // 人脸矩形（工作分辨率）
        public int lx, ly;          // 左眼中心
        public int rx, ry;          // 右眼中心
        public int eyeDist;         // 双眼间距
        public float conf;
        /**
         * MediaPipe 478 点关键点（工作分辨率坐标，478×2 = 956 个 float）。
         * 有它就用真实轮廓多边形建遮罩（v12）；null = 回落旧椭圆遮罩。
         */
        public float[] lm;

        public int cx() { return x + w / 2; }
        public int cy() { return y + h / 2; }
    }

    // ------------------------------------------------------------------
    // Plan：一次合成的人像分析结果（工作分辨率遮罩 + 逐帧闪光分类）
    // ------------------------------------------------------------------

    public static final class Plan {
        public int w, h;
        public Params p;
        public Face[] faces = new Face[0];
        public int faceCount;

        /** 皮肤遮罩（人脸椭圆 ∩ 肤色），羽化后的 alpha 0..255 */
        public byte[] mask;
        /** 保护遮罩：眼周 / 唇部 / 深色区域，0..255（越大越不处理） */
        public byte[] protect;
        /** 亮眼作用区（双眼椭圆） */
        public byte[] eye;
        /** 人脸核心椭圆（立体轮廓用），另存归一化半径 0..255 */
        public byte[] core;
        public byte[] coreR;
        /** v13.2 立体感：鼻梁提亮权重 / 脸颊压暗权重（都 0~255，满档 Δ≤6 / Δ≤8 级） */
        public byte[] bridge;
        public byte[] cheek;
        /** v13.4 脸宽（像素，与遮罩同一坐标系）——肤色均匀的 a/b 平滑半径 = 0.12×脸宽 */
        public float faceW;
        /** 模拟闪光的人脸椭圆遮罩（按「影响半径」缩放） */
        public byte[] flash;

        /** 全分辨率细节回贴的保留系数：255 = 全部保留，越小越平滑 */
        public byte[] detail;

        /**
         * 盒式模糊半径倍率（百分比）。磨皮半径按「1600 长边工作分辨率」标定，
         * 预览 720 用 45、全分辨率区域（像素就是 24MP 原图像素）用 长边/1600×100；
         * 这样不同分辨率下的磨皮物理尺度一致。默认 100 = 1600 基准。
         */
        public int radMul = 100;
        public int textureKeep;

        /** 逐帧闪光分类：0 = 不参与，1 = 亮帧（脸内加权），2 = 暗帧（脸外加权） */
        public byte[] kinds;
        /** 因溢出被排除的帧下标 */
        public int[] clipped = new int[0];
        /** 进入分类的亮帧/暗帧帧号（日志用） */
        public int[] brightFrames = new int[0];
        public int[] darkFrames = new int[0];

        public boolean flashActive;
        public boolean beautyActive;

        /** 瘦脸：工作分辨率位移场（v0.7；faceCount=0 或开关关时为 null） */
        public Slim.Field slimField;
        public boolean slimActive;
        /** 瘦脸日志（预设/脸宽/最大位移），写进 run-log 与页面日志 */
        public String slimLog = "";
        /** 分析结论（写进 run-log 与页内日志） */
        public String log = "";
        /** 遮罩来源：「478 多边形」/「椭圆回落」——写进 run-log，便于对照设备日志 */
        public String maskSrc = "";

        /** 模拟闪光强度 Q8（0 → 2.5 倍） */
        int fillQ8, darkenQ8;

        public boolean applyFlash(byte[][] weights, int ww, int hh) {
            if (!flashActive || flash == null || kinds == null) return false;
            if (ww != w || hh != h) return false;
            final int n = ww * hh;
            final int nf = weights.length;
            final int fillQ8 = this.fillQ8, darkenQ8 = this.darkenQ8;
            for (int i = 0; i < n; i++) {
                // 注意：不能 `if (m == 0) continue` —— 用户要的是「背景（人脸椭圆外）
                // 选用暗的那张」，背景必须整体参与压暗；m=255 处才是纯脸内补光。
                int m = flash[i] & 0xFF;
                int inv = 255 - m;
                int inFill = (fillQ8 * m) >> 8;
                int outDark = (darkenQ8 * inv) >> 8;
                int inCut = (fillQ8 * m) >> 9;
                int outCut = (darkenQ8 * inv) >> 9;
                for (int k = 0; k < nf; k++) {
                    int kind = k < kinds.length ? (kinds[k] & 0xFF) : 0;
                    if (kind == 0) continue;
                    int mult;
                    if (kind == 1) mult = 256 + inFill - outCut;
                    else mult = 256 + outDark - inCut;
                    if (mult < 64) mult = 64;
                    else if (mult > 1024) mult = 1024;
                    int wk = weights[k][i] & 0xFF;
                    int v = (wk * mult) >> 8;
                    weights[k][i] = (byte) (v > 255 ? 255 : v);
                }
            }
            return true;
        }

        /**
         * 美颜主过程（工作分辨率，整数）。
         * 输入输出都是 RGB 平面；只改写真正被遮罩覆盖到的像素，其余原样保留，
         * 这样「没检测到人脸」或「参数为 0」时不可能改变画面。
         */
        public void applyBeauty(byte[] r, byte[] g, byte[] b, int ww, int hh) {
            if (!beautyActive || mask == null) return;
            if (ww != w || hh != h) return;
            final int n = ww * hh;
            final int total = clamp(p.total, 0, 100);
            if (total <= 0) return;
            final int S = (total * 256 + 50) / 100;              // Q8 总强度

            // v13：强度曲线（默认档及以下 = v12 原值；100 档 = 1.6~2.0 倍）
            final int smoothRaw = eff(p.v[PARAM_SMOOTH], S);
            final int whitenRaw = eff(p.v[PARAM_WHITEN], S);
            final int spotRaw = eff(p.v[PARAM_SPOT], S);
            final int smoothG = grade(smoothRaw, DEF_SMOOTH, MULT_SMOOTH);
            final int whitenG = grade(whitenRaw, DEF_WHITEN, MULT_WHITEN);
            final int evenG = grade(eff(p.v[PARAM_EVEN], S), DEF_EVEN, MULT_EVEN);
            final int eyesK = grade(eff(p.v[PARAM_EYES], S), DEF_EYES, MULT_EYES);
            // spotG 只用于「全部为 0 就直接返回」的判断；祛斑的实际力度走下面的 spotRaw 线性映射
            final int spotG = grade(spotRaw, DEF_SPOT, MULT_SPOT);
            final int contour = eff(p.v[PARAM_CONTOUR], S);
            if (smoothG == 0 && whitenG == 0 && evenG == 0 && eyesK == 0 && spotG == 0 && contour == 0) return;

            // ---- 1) YCbCr（BT.601 整数近似，与 PyramidFusion/HdrLook 同口径）----
            final byte[] Y = new byte[n];
            final byte[] Cb = new byte[n];
            final byte[] Cr = new byte[n];
            for (int i = 0; i < n; i++) {
                int rr = r[i] & 0xFF, gg = g[i] & 0xFF, bb = b[i] & 0xFF;
                Y[i] = (byte) ((77 * rr + 150 * gg + 29 * bb) >> 8);
                Cb[i] = (byte) (128 + ((-43 * rr - 85 * gg + 128 * bb) >> 8));
                Cr[i] = (byte) (128 + ((128 * rr - 107 * gg - 21 * bb) >> 8));
            }

            // ---- 2) 磨皮：3 次盒式模糊得基底（复用 HdrLook），再按亮度残差做边缘保持 ----
            final byte[] t1 = new byte[n];
            final byte[] t2 = new byte[n];
            // 半径：基数与 v12 逐字节一致（2..14 @radMul=100），增强档再乘 100%~200%
            //（v13：100 档磨皮半径 = 默认档 2 倍）
            final int radBase = 2 + (smoothRaw * 12) / 100;
            final int radGainPct = smoothG <= 100 ? 100
                    : 100 + (smoothG - 100) * RAD_GAIN_MAX_PCT / 100;
            final int rad = Math.max(1, radBase * radGainPct / 100 * radMul / 100); // 2..14 @1600 基准
            final byte[] base0 = box3(Y, t1, t2, ww, hh, rad);
            // v13.5 边缘保持的基底：盒式基底会把强边缘【另一侧】的亮度混进来，
            // 「频率分离」拿到的低频在边缘附近是错的 → 磨皮在边缘两侧留下光晕。
            // 这里用「边缘能量图」（空间聚合的残差能量）识别成片的强边缘，
            // 只在那些地方把基底还原成原图；平坦皮肤处权重≈0 → 基底逐字节不变。
            final byte[] base = PortraitMath.edgeRestore(Y, base0, ww, hh, rad,
                    PortraitMath.RESTORE_EPS, new byte[n]);

            // ---- 3) 亮度：边缘保持混合 + 频率分离 + 祛斑 ----
            // v13 祛斑修正：v12 的阈值 spotTh=18 高于「边缘保留后的高频 hi」能达到的最大值
            //（实测 hi≈d·(1-a8/256) 上限 ≈10）→ 该滑杆在 v12 里**完全无效**。
            // v13 改成两件事：
            //   ① 用未做边缘保留的原始高通 d = Y - 模糊基底 检测斑点（这才是斑点真正所在）
            //   ② 只在高于出厂默认档时生效：默认档及以下 spotQ8=0，画面与 v12 逐字节一致；
            //      100 档 spotQ8=256（阈值 18→8，去除力度 0→100%），满档满强度。
            // v81：祛斑力度改成【按滑杆线性】。
            // 旧的 grade() 是超线性曲线（v > 默认档后斜率一路变大），导致力度在低档位
            // 几乎为 0：实测滑杆 25~40 档对 22 级瑕疵的去除量是 0 级（完全无效）。
            // 现在按滑杆线性给力度：<= 默认档(=20)仍然完全不动（默认观感逐字节不变），
            // 25 档起开始有可感知的去除，100 档把瑕疵压到接近周围肤色。
            final int spotQ8 = spotRaw <= DEF_SPOT ? 0
                    : Math.min(256, (spotRaw - DEF_SPOT) * 256 / (100 - DEF_SPOT));
            final int spotTh = PortraitMath.spotThreshold(spotQ8, PortraitMath.SPOT_TH0, SPOT_TH_DROP);
            final int spotF = PortraitMath.spotForce(spotQ8, SPOT_F_MAX);
            final int highKeep0 = 256 - (smoothG * 190) / 100;    // 默认档 180（= v12 的 256-76）
            final int highKeep = highKeep0 < 0 ? 0 : highKeep0;   // 1.0 → 0.26 → 0（满档细节全抹平）
            final int edgeConst = smoothG <= 100 ? EDGE_CONST0
                    : EDGE_CONST0 * (100 + (smoothG - 100) * EDGE_GAIN_MAX_PCT / 100) / 100;
            for (int i = 0; i < n; i++) {
                int y = Y[i] & 0xFF;
                int bs0 = base0[i] & 0xFF;                        // 盒式基底（祛斑检测 / 亮眼锐化继续用它）
                int bs = base[i] & 0xFF;                          // 边缘保持后的基底
                int d = y - bs0;                                  // 原残差（祛斑检测用，行为与改前一致）
                int d2 = y - bs;                                  // 边缘保持后的残差（强边缘处≈0）
                int e2 = d2 * d2;
                int a8 = (e2 * 256) / (e2 + edgeConst);           // 边缘处 →256（保原图），平坦处 →0
                int sm = bs + ((d2 * a8) >> 8);                   // 导向滤波近似
                int hi = y - sm;
                int keep = highKeep;
                if (textureKeep > 0 && smoothG > 0 && Math.abs(d) < 24) {
                    // 只补回低振幅细纹，强色斑不随毛孔一起还原。
                    int weight = clamp(textureKeep, 0, 100) * (24-Math.abs(d));
                    keep += (256-keep)*weight/2400;
                }
                int ys = sm + ((hi * keep) >> 8);
                int prA = protect == null ? 0 : (protect[i] & 0xFF);
                int m = (mask[i] & 0xFF) * (256 - prA) >> 8;   // 皮肤 ∩ 非保护
                int yv = y + (((ys - y) * m) >> 8);
                if (spotF > 0) {                                  // 祛斑祛痘：直接压亮斑/提暗斑
                    // 不经过「边缘保持」通道：斑点正是 |d| 较大的小尺度残差，会被 a8 判成边缘保留下来，
                    // 所以这里按 d 直接做幅度受限的校正（校正量 ≤ 超出阈值部分，绝不反向过冲）。
                    int c = PortraitMath.spotCorrection(d, spotTh, spotF);
                    if (c != 0) yv += (c * m) >> 8;
                }
                if (whitenG > 0) {                                // 美白：暗部提亮曲线（高光留余量）
                    int lift = ((255 - yv) * whitenG * WHITEN_LIFT_K) / 10000;  // v13：默认档同 v12，100 档 2×
                    yv += (lift * m) >> 8;
                }
                if (eyesK > 0 && eye != null) {                   // v13.4 亮眼（眼多边形外扩 2px + 软高光衰减）
                    int em = eye[i] & 0xFF;
                    if (em != 0) {
                        int kk = (eyesK * em) >> 8;                       // 0..~255 强度×遮罩
                        // v13.4：强度上限按 EYE_STRENGTH_PCT=80% 折算（旧版被压到 45%）
                        final int liftCap = EYE_LIFT_MAX * EYE_STRENGTH_PCT / 100;
                        final int whiteCap = EYE_WHITE_MAX * EYE_STRENGTH_PCT / 100;
                        int lift = (kk * liftCap) / 255;                  // 眼内基础提亮（≤14 级 @80%）
                        int cbv0 = Cb[i] & 0xFF, crv0 = Cr[i] & 0xFF;
                        int sat = Math.abs(cbv0 - 128) + Math.abs(crv0 - 128);
                        // ④ 眼白（低饱和 + 较亮）单独再提 Δ≤12 级
                        if (sat < EYE_WHITE_SAT && yv > 110) {
                            int wl = (kk * whiteCap) / 255;
                            lift = Math.min(whiteCap + liftCap / 3, lift + wl);
                        }
                        // 虹膜微对比（局部残差锐化，暗区更明显）
                        int sharp = ((y - bs0) * kk * EYE_SHARP_PCT) / 25500;   // 用盒式基底（与改前一致）
                        // ③ 软高光保护：Y≥230 线性降到 0（不再硬跳过整块眼白）
                        int hp = 255;
                        if (yv >= 255) hp = 0;
                        else if (yv > 230) hp = (255 - yv) * 255 / 25;
                        yv += ((lift + sharp) * hp) >> 8;
                    }
                }
                // v13.2 立体感：两段式柔和塑形 —— 鼻梁中线轻提亮（≤6 级）+ 脸颊外侧轻压暗（≤8 级）
                // 旧的「中心亮斑」权重（core/coreR 径向）已废弃，鼻中不再有亮点。
                if (contour > 0 && bridge != null) {
                    int bm = bridge[i] & 0xFF;
                    int sh = cheek == null ? 0 : (cheek[i] & 0xFF);
                    if (bm != 0 || sh != 0) {
                        int dv = (bm * contour * CONTOUR_BRIGHT_MAX) / 25500
                                - (sh * contour * CONTOUR_DARK_MAX) / 25500;
                        yv += (dv * m) >> 8;      // 只作用在皮肤区（不碰眼睛/嘴唇/鼻孔）
                    }
                }
                Y[i] = (byte) clamp8(yv);
            }

            // ---- 4) 肤色均匀：只在 Cb/Cr 平滑，不动亮度 ----
            final byte[] cbS = new byte[n];
            final byte[] crS = new byte[n];
            if (evenG > 0) {
                // v13.4 肤色均匀重做（用户实机反馈：像没生效）：
                // 旧版借用磨皮半径（磨皮=0 时半径只有 1~2px，几乎无效），且作用域是旧的窄 mask。
                // 新版：a/b 通道做「≈0.12×脸宽」的大半径平滑（3 次盒式 ≈ 高斯），
                //       按强度线性混合（100 档 = 完全对齐该半径的局部均值），嘴/眼/眉已在 mask 里排除。
                final int cRad = Math.max(6, Math.round(Math.max(24f, faceW) * 0.12f));
                // v81：局部均值改成【遮罩加权】—— 只统计真正会被处理到的皮肤像素。
                // 旧写法对整个区域做普通盒式模糊：窗口里的背景/头发/眼白/唇色一起进了平均，
                // 皮肤被背景的色度带偏（实测：强蓝背景旁的皮肤 Cb 被拉高 18、Cr 被拉低 11；
                // 默认档也有 +3/-4）—— 这就是「肤色处理引入偏色」。
                // 加权后平均只看皮肤自己的邻域 → 偏色消失，代价不变（同样 2 轮 H+V）。
                // 权重 = 皮肤遮罩 × (1 - 保护遮罩)，与写回时真正改动的像素集合一致。
                PortraitMath.maskedMeanH(Cb, mask, protect, ww, hh, cRad, t1);
                PortraitMath.maskedMeanV(t1, mask, protect, ww, hh, cRad, cbS);
                PortraitMath.maskedMeanH(cbS, mask, protect, ww, hh, cRad, t1);
                PortraitMath.maskedMeanV(t1, mask, protect, ww, hh, cRad, cbS);
                PortraitMath.maskedMeanH(Cr, mask, protect, ww, hh, cRad, t1);
                PortraitMath.maskedMeanV(t1, mask, protect, ww, hh, cRad, crS);
                PortraitMath.maskedMeanH(crS, mask, protect, ww, hh, cRad, t1);
                PortraitMath.maskedMeanV(t1, mask, protect, ww, hh, cRad, crS);
            }
            // ---- 5) 美白去黄（Cb/Cr 微移）----
            final int cbShift = (whitenG * 9) / 100;
            final int crShift = (whitenG * 6) / 100;

            // ---- 6) 回写（只写被遮罩覆盖的像素；其余保持原始字节，保证无副作用）----
            for (int i = 0; i < n; i++) {
                int prW = protect == null ? 0 : (protect[i] & 0xFF);
                int m = (mask[i] & 0xFF) * (256 - prW) >> 8;
                int em = (eye == null) ? 0 : (eye[i] & 0xFF);      // 全分辨率路径 P_EYES=0 时 eye 为 null
                int cm = (core == null) ? 0 : (core[i] & 0xFF);    // 全分辨率路径 P_CONTOUR=0 时 core 为 null
                boolean touched = (m > 0) || (em > 0 && eyesK > 0) || (cm > 0 && contour > 0);
                if (!touched) continue;
                int yv = Y[i] & 0xFF;
                int cbv = Cb[i] & 0xFF;
                int crv = Cr[i] & 0xFF;
                if (evenG > 0 && m > 0) {
                    int k = (evenG * m) / 100;                    // 线性混合（满档 → 255 = 完全对齐局部均值）
                    if (k > 255) k = 255;
                    cbv += (((cbS[i] & 0xFF) - cbv) * k) >> 8;
                    crv += (((crS[i] & 0xFF) - crv) * k) >> 8;
                }
                if (whitenG > 0 && m > 0) {
                    cbv += (cbShift * m) >> 8;
                    crv -= (crShift * m) >> 8;
                }
                int dcb = cbv - 128, dcr = crv - 128;
                int rr = yv + ((359 * dcr) >> 8);
                int gg = yv - ((88 * dcb + 183 * dcr) >> 8);
                int bb = yv + ((454 * dcb) >> 8);
                r[i] = (byte) clamp8(rr);
                g[i] = (byte) clamp8(gg);
                b[i] = (byte) clamp8(bb);
            }
        }

        /** 由皮肤遮罩算全分辨率细节保留系数（addDetail 里按最近邻取） */
        public void buildDetail() {
            if (mask == null) return;
            final int n = w * h;
            final int smooth = p.v[PARAM_SMOOTH];
            final int total = clamp(p.total, 0, 100);
            final int S = (total * 256 + 50) / 100;
            final int sm = eff(smooth, S);
            final byte[] d = new byte[n];
            for (int i = 0; i < n; i++) {
                int m = (mask[i] & 0xFF) * (256 - (protect[i] & 0xFF)) >> 8;
                int keep = 255 - (m * (sm * 2)) / 255;            // 磨皮越强，回贴的皮肤细节越少
                if (keep < 26) keep = 26;                         // 至少留 10%，避免糊成一片
                d[i] = (byte) keep;
            }
            detail = d;
        }

        /** 全分辨率 (x,y) → 工作分辨率细节系数（0..255） */
        public int detailAt(int x, int y, int gw, int gh, int fw, int fh) {
            if (detail == null || gw <= 0 || gh <= 0) return 255;
            int gx = (int) ((long) x * gw / fw);
            int gy = (int) ((long) y * gh / fh);
            if (gx >= gw) gx = gw - 1;
            if (gy >= gh) gy = gh - 1;
            int i = gy * gw + gx;
            if (i < 0 || i >= detail.length) return 255;
            return detail[i] & 0xFF;
        }

        /** 释放大数组（合成结束前调用，别让 Plan 挂着 20MB 到下一组） */
        public void release() {
            slimField = null;
            mask = null;
            protect = null;
            eye = null;
            core = null;
            coreR = null;
            bridge = null;
            cheek = null;
            flash = null;
            detail = null;
        }
    }

    // ------------------------------------------------------------------
    // Plan 构建（遮罩全部在工作分辨率）
    // ------------------------------------------------------------------

    /**
     * 由参考帧（0EV，已对齐）的工作分辨率 RGB + 人脸几何，构建所有遮罩。
     *
     * @param radiusPct 模拟闪光影响半径（50~150%）
     */
    public static Plan buildPlan(byte[] r, byte[] g, byte[] b, int w, int h,
                                 Face[] faces, int radiusPct, Params p,
                                 byte[] kinds) {
        return buildPlan(r, g, b, w, h, faces, radiusPct, p, kinds, null);
    }

    /**
     * v26：多一个 bodySkin —— 来自人物分割（selfie_seg）的身体范围。
     * HTML 模拟器的皮肤遮罩是「AI 6 类分割（脸+脖子+手臂）」，APK 原来只有 478 点脸部多边形，
     * 全身照脸只有几十像素 → 磨皮/美白作用范围只有指甲盖大，视觉上等于失效。
     * 这里把分割区域并进皮肤多边形，后面照样过肤色域 + 减去眼/眉/唇。
     */
    public static Plan buildPlan(byte[] r, byte[] g, byte[] b, int w, int h,
                                 Face[] faces, int radiusPct, Params p,
                                 byte[] kinds, byte[] bodySkin) {
        Plan pl = new Plan();
        pl.w = w;
        pl.h = h;
        pl.p = p;
        pl.faces = faces == null ? new Face[0] : faces;
        pl.faceCount = pl.faces.length;
        pl.kinds = kinds;
        if (pl.faceCount == 0) {
            pl.log = NO_FACE_LOG;
            return pl;
        }

        final int n = w * h;
        final byte[] core = new byte[n];
        final byte[] bridgeMask = new byte[n];   // v13.2 鼻梁提亮
        final byte[] cheekMask = new byte[n];    // v13.2 脸颊压暗
        final byte[] coreR = new byte[n];
        java.util.Arrays.fill(coreR, (byte) 255);   // 归一化半径：0=中心，255=边缘（多脸取最小）
        final byte[] flash = new byte[n];
        final byte[] eye = new byte[n];
        final byte[] protect = new byte[n];
        final int rad = clamp(radiusPct, 50, 150);

        // ---- 人脸遮罩（v12）：优先 478 点真实轮廓多边形，无关键点时回落旧椭圆 ----
        boolean lmUsed = false;
        for (Face f : pl.faces) {
            if (f == null || f.w <= 4 || f.h <= 4) continue;
            // 椭圆回落的尺度：FaceDetector 只给眼距/中点/倾角，脸矩形是反推的
            // （hw≈2.35×眼距、hh≈3.35×眼距），用眼距定遮罩更稳。
            int ed = Math.max(6, f.eyeDist > 0 ? f.eyeDist : f.w / 3);
            int cx, cy;
            if (f.lx != 0 || f.rx != 0) {
                cx = (f.lx + f.rx) / 2;
                cy = (f.ly + f.ry) / 2 + Math.round(ed * 0.22f);   // 眼睛连线中点往下 ≈ 脸中心
            } else {
                cx = f.cx();
                cy = f.cy();
            }
            float fwLm = lmFaceWidth(f.lm);
            boolean poly = fwLm >= 16f;
            if (poly) {
                // ① 脸部多边形（下颌线 16 点 + 脸颊 234/454 + 颞部）→ 立体感/皮肤遮罩，
                //    从真实下颌线向内羽化 0.25×脸宽，多边形外严格为 0
                buildFacePoly(core, coreR, w, h, f.lm, fwLm);
                // ② 左右眼轮廓多边形 → 亮眼只作用在眼内（羽化 2~3px）
                buildEyePoly(eye, w, h, f.lm, EYE_FEATHER_PX);
                // ③ v13.2 立体感两段式遮罩：鼻梁中线带（纵向渐变）+ 脸颊外侧柔和压暗
                buildBridge(bridgeMask, w, h, f.lm, fwLm);
                buildCheek(cheekMask, w, h, f.lm, fwLm);
                lmUsed = true;
            } else {
                int rxS = Math.max(6, Math.round(ed * 1.12f));
                int ryS = Math.max(6, Math.round(ed * 1.42f));
                fillEllipse(core, coreR, w, h, cx, cy, rxS, ryS, 0.18f);
                int erx = Math.max(4, (int) (ed * 0.40f));
                int ery = Math.max(4, (int) (ed * 0.30f));
                fillEllipseAt(eye, w, h, f.lx, f.ly, erx, ery);
                fillEllipseAt(eye, w, h, f.rx, f.ry, erx, ery);
                // 无 478 点时的立体感回落：鼻梁窄条 + 两侧脸颊椭圆（同样只有 6/8 级上限）
                int bw = Math.max(3, Math.round(ed * 0.26f));
                int by0 = Math.max(0, cy - Math.round(ed * 0.55f));
                int by1 = Math.min(h - 1, cy + Math.round(ed * 0.95f));
                for (int yy = by0; yy <= by1; yy++) {
                    float t = (yy - by0) / Math.max(1f, (by1 - by0));
                    int wv = Math.round((float) Math.sin(t * Math.PI) * 255f);
                    int row = yy * w;
                    for (int xx = Math.max(0, cx - bw); xx <= Math.min(w - 1, cx + bw); xx++) {
                        if (wv > (bridgeMask[row + xx] & 0xFF)) bridgeMask[row + xx] = (byte) wv;
                    }
                }
                blurByte(bridgeMask, w, h, Math.max(1, bw / 2));
                int crx = Math.max(6, Math.round(ed * 0.55f));
                int cry = Math.max(5, Math.round(ed * 0.45f));
                fillEllipseAt(cheekMask, w, h, cx - Math.round(ed * 0.95f),
                        cy + Math.round(ed * 0.30f), crx, cry);
                fillEllipseAt(cheekMask, w, h, cx + Math.round(ed * 0.95f),
                        cy + Math.round(ed * 0.30f), crx, cry);
            }
            // 闪光的人脸椭圆（HDR 多帧补光权重用；美化页的模拟闪光走 FlashLook 的平滑增益场）
            int rxS = Math.max(6, Math.round(ed * 1.12f));
            int ryS = Math.max(6, Math.round(ed * 1.42f));
            int rxF = Math.max(6, Math.round(rxS * rad / 100f));
            int ryF = Math.max(6, Math.round(ryS * rad / 100f));
            fillEllipse(flash, null, w, h, cx, cy, rxF, ryF, 0.26f);
            // 眼周保护（磨皮不碰眼周；与亮眼作用区无关）
            int erxP = Math.max(4, (int) (ed * 0.40f));
            int eryP = Math.max(4, (int) (ed * 0.30f));
            fillEllipseAt(protect, w, h, f.lx, f.ly, (int) (erxP * 1.35f), (int) (eryP * 1.35f));
            fillEllipseAt(protect, w, h, f.rx, f.ry, (int) (erxP * 1.35f), (int) (eryP * 1.35f));
        }

        // ---- 保护遮罩：脸内深色（眉/睫/鼻孔/唇影）+ 高饱和（唇/腮红） ----
        for (int i = 0; i < n; i++) {
            if (core[i] == 0) continue;
            int rr = r[i] & 0xFF, gg = g[i] & 0xFF, bb = b[i] & 0xFF;
            int y = (77 * rr + 150 * gg + 29 * bb) >> 8;
            int mx = Math.max(rr, Math.max(gg, bb));
            int mn = Math.min(rr, Math.min(gg, bb));
            if (y < 55 || (mx - mn) > 85) protect[i] = (byte) 255;
        }

        // ---- v13.4 皮肤遮罩：478 整脸多边形 −（眼+眉+唇）∩ 肤色色域 ----
        // 用户实机反馈：旧版 skin mask 只有脸颊中心，额头/眼窝没覆盖。
        // 原因：旧版直接把「向内羽化 0.25×脸宽」的 core（立体感用）当皮肤区，额头被削掉一圈。
        // 新版：整脸多边形（含额头一线）→ 单独小羽化(3~5px) → 减去眼睛(外扩3px)/眉毛/嘴唇 → 与肤色区间取交。
        final byte[] skinPoly = new byte[n];
        boolean skinPolyOk = false;
        boolean anyEllipseFace = false;
        for (Face f : pl.faces) {
            if (f == null) continue;
            if (f.lm != null && f.lm.length >= 478 * 2 && lmFaceWidth(f.lm) >= 16f) {
                polyMaskMax(skinPoly, w, h, f.lm, LM_SKIN_FACE, 3);
                skinPolyOk = true;
            } else if (f.w > 4 && f.h > 4) {
                anyEllipseFace = true;
            }
        }
        // 多人合照里部分脸只有 5 点 / 椭圆：不能因为另一张有 478 点就把这张漏掉；
        // core 是所有脸核心椭圆的并集，对有 478 点的脸它是皮肤多边形的子集，OR 进来不会扩大范围。
        if (anyEllipseFace) {
            for (int i = 0; i < n; i++) {
                int cv = core[i] & 0xFF;
                if (cv > (skinPoly[i] & 0xFF)) skinPoly[i] = (byte) cv;
            }
        }
        if (!skinPolyOk && !anyEllipseFace) {
            for (int i = 0; i < n; i++) skinPoly[i] = core[i];
        }
        // v26：并入人物分割区域（脖子/手臂/露出的皮肤）—— 这是 HTML 那边的做法
        if (bodySkin != null && bodySkin.length >= n) {
            for (int i = 0; i < n; i++) {
                int bs = bodySkin[i] & 0xFF;
                if (bs > (skinPoly[i] & 0xFF)) skinPoly[i] = (byte) bs;
            }
        }
        // 排除区：眼睛外扩 3px + 眉毛 + 嘴唇（都来自 478 点）
        final byte[] excl = new byte[n];
        boolean exclOk = false;
        for (Face f : pl.faces) {
            if (f == null || f.lm == null || f.lm.length < 478 * 2) continue;
            if (lmFaceWidth(f.lm) < 16f) continue;
            polyMaskMax(excl, w, h, f.lm, LM_EYE_POLY_L, 3);
            polyMaskMax(excl, w, h, f.lm, LM_EYE_POLY_R, 3);
            polyMaskMax(excl, w, h, f.lm, Makeup.LM_BROW_L, 2);
            polyMaskMax(excl, w, h, f.lm, Makeup.LM_BROW_R, 2);
            polyMaskMax(excl, w, h, f.lm, Makeup.LM_LIPS_OUTER, 2);
            exclOk = true;
        }
        final byte[] skin = new byte[n];
        for (int i = 0; i < n; i++) {
            int sp = skinPoly[i] & 0xFF;
            if (sp == 0) continue;
            int rr = r[i] & 0xFF, gg = g[i] & 0xFF, bb = b[i] & 0xFF;
            int y = (77 * rr + 150 * gg + 29 * bb) >> 8;
            // LAB 思路的色域门：Y∈[0.15,0.97] → 38..247；Cb/Cr 落在肤色带
            if (y < 38 || y > 247) continue;
            int cb = 128 + ((-43 * rr - 85 * gg + 128 * bb) >> 8);
            int cr = 128 + ((128 * rr - 107 * gg - 21 * bb) >> 8);
            if (cb < 74 || cb > 128) continue;
            if (cr < 131 || cr > 180) continue;
            int ex = exclOk ? (excl[i] & 0xFF) : 0;
            skin[i] = (byte) ((sp * (255 - ex)) / 255);
        }
        if (exclOk) {
            // 保护遮罩同时并入眼/眉/唇：磨皮/美白/祛斑/肤色均匀都不碰这些区域
            for (int i = 0; i < n; i++) {
                if ((excl[i] & 0xFF) > (protect[i] & 0xFF)) protect[i] = excl[i];
            }
        }

        // ---- 羽化 ----
        // 脸/眼多边形遮罩在 buildFacePoly / buildEyePoly 里已按距离场羽化完成
        // （脸 0.25×脸宽、向内；眼 2~3px），这里只羽化皮肤/保护/闪光遮罩。
        int fr = Math.max(2, (int) Math.round(w * 0.005));        // 1600 长边 → ~5px
        blur(skin, w, h, Math.max(3, Math.min(5, Math.round(w * 0.0025f))));  // v13.4 羽化 3~5px
        blur(protect, w, h, fr);
        if (!lmUsed) {
            blur(core, w, h, Math.max(2, fr / 2));
            blur(eye, w, h, EYE_FEATHER_PX);
        }
        blur(flash, w, h, Math.max(3, fr));
        // 皮肤遮罩羽化后会外溢 2~3px：乘回「整脸皮肤多边形 alpha」（v13.4：以前乘的是
        // 向内收 0.25×脸宽的 core，等于把额头/下巴又削掉一圈 —— 这就是用户看到「只有脸颊中心」的根因）
        for (int i = 0; i < n; i++) {
            int sv = skin[i] & 0xFF;
            int spv = skinPoly[i] & 0xFF;
            if (sv > spv) skin[i] = (byte) spv;
        }

        pl.mask = skin;
        pl.protect = protect;
        pl.eye = eye;
        pl.core = core;
        pl.coreR = coreR;
        pl.bridge = bridgeMask;
        pl.cheek = cheekMask;
        pl.faceW = 0f;
        for (Face f : pl.faces) {
            if (f == null) continue;
            float fwv = lmFaceWidth(f.lm);
            if (fwv < 16f && f.eyeDist > 0) fwv = f.eyeDist * 2.35f;
            if (fwv > pl.faceW) pl.faceW = fwv;
        }
        if (pl.faceW < 16f) pl.faceW = 16f;
        pl.flash = flash;
        pl.flashActive = p.flashOn;
        pl.beautyActive = p.beautyActive();
        pl.maskSrc = lmUsed ? "478 多边形" : "椭圆回落";
        if (pl.log == null || pl.log.length() == 0) {
            pl.log = lmUsed ? "遮罩=478 点真实轮廓多边形" : "遮罩=椭圆（无 478 点）";
        }
        pl.fillQ8 = (p.flashFill * 640) / 100;                    // 0..640
        pl.darkenQ8 = (p.flashDarken * 640) / 100;

        // ---- 瘦脸（v0.7）：工作分辨率位移场 ----
        //   只用最大的那张脸（多脸时其余脸不动，避免两张脸的场叠在一起互相拉扯）。
        //   场是全分辨率的几何量，与像素无关，所以在工作分辨率算一次就够。
        if (p.slimOn) {
            Face f0 = null;
            for (Face f : pl.faces) {
                if (f != null && f.w > 8 && f.h > 8) { f0 = f; break; }
            }
            if (f0 != null) {
                float ex1 = f0.lx, ey1 = f0.ly, ex2 = f0.rx, ey2 = f0.ry;
                float ddx = ex2 - ex1, ddy = ey2 - ey1;
                float len = (float) Math.sqrt(ddx * ddx + ddy * ddy);
                float ux, uy;
                if (len < 1f) { ux = 1f; uy = 0f; } else { ux = ddx / len; uy = ddy / len; }
                float fwC = f0.w, fhC = f0.h;
                int ed = Math.max(6, f0.eyeDist > 0 ? f0.eyeDist : f0.w / 3);
                if (fwC < 8) fwC = ed * 2.35f;
                if (fhC < 8) fhC = ed * 3.35f;
                Slim.Field sf = Slim.build(w, h, (ex1 + ex2) * 0.5f, (ey1 + ey2) * 0.5f,
                        fwC, fhC, ux, uy, ex1, ey1, ex2, ey2, p.slimPreset);
                if (sf != null) {
                    pl.slimField = sf;
                    pl.slimActive = true;
                    pl.slimLog = sf.info;
                }
            }
        }
        return pl;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /** 参数 × 总强度（Q8）→ 实际 0~100 */
    private static int eff(int v, int S) {
        int out = (clamp(v, 0, 100) * S) / 256;
        return out > 100 ? 100 : out;
    }

    /**
     * v13 皮肤强度曲线（Q100）：默认档及以下原样返回；默认档→100 档线性放大，
     * 到 100 档正好等于 multPct（200 = 2.0 倍、160 = 1.6 倍）。
     * 例（磨皮，def=40，mult=200）：40→40、70→115、100→200。
     */
    public static int grade(int v, int def, int multPct) {
        int c = clamp(v, 0, 100);
        if (c <= def || def >= 100 || multPct <= 100) return c;
        int top = c * multPct / 100;                       // c=100 时的目标值
        return c + (int) ((long) (top - c) * (c - def) / (100 - def));
    }

    /**
     * 磨皮半径滑杆（0~100）→ radMul 百分比。
     * v12 是 40+radius（40..140）；v13 把上限提高 50% 到 190，且默认值 50 档不变（=90）：
     *   0..50 → 40+radius；50..100 → 90 + (radius-50)×2（50→90，100→190）。
     *
     * @param longSide 被处理图像长边；@param workSide 工作分辨率长边（BeautyEngine.WORK_SIDE）
     */
    public static int radMulFor(int radiusVal, int longSide, int workSide) {
        int r = clamp(radiusVal, 0, 100);
        int pct;
        if (r <= DEF_SMOOTH_R) pct = 40 + r;                    // 与 v12 完全一致（0..50 → 40..90）
        else pct = 40 + DEF_SMOOTH_R + (r - DEF_SMOOTH_R) * 12 / 5;   // 90..210（上限 +50%：140 → 210）
        long base = Math.round(longSide * 100f / Math.max(1, workSide));
        return (int) (base * pct / 100);
    }

    /** 羽化椭圆 alpha：q<=1 全值；1<q<1+f 线性衰减；q>=1+f 为 0 */
    static void fillEllipse(byte[] a, byte[] rOut, int w, int h,
                            int cx, int cy, int rx, int ry, float feather) {
        int x0 = Math.max(0, cx - (int) (rx * (1 + feather)) - 1);
        int x1 = Math.min(w - 1, cx + (int) (rx * (1 + feather)) + 1);
        int y0 = Math.max(0, cy - (int) (ry * (1 + feather)) - 1);
        int y1 = Math.min(h - 1, cy + (int) (ry * (1 + feather)) + 1);
        final long q0 = 1024L * 1024L;                            // 归一化圆边界
        final long invFeather = (long) (1024.0 / Math.max(0.02f, feather));
        final long qFeather = (long) (1024L * 1024L * (1.0 + feather) * (1.0 + feather));
        for (int y = y0; y <= y1; y++) {
            int dy = y - cy;
            long dyq = (long) dy * 1024 / Math.max(1, ry);
            long dy2 = dyq * dyq;
            int row = y * w;
            for (int x = x0; x <= x1; x++) {
                int dx = x - cx;
                long dxq = (long) dx * 1024 / Math.max(1, rx);
                long q = dxq * dxq + dy2;
                if (q >= qFeather) continue;
                int v;
                if (q <= q0) v = 255;
                else v = (int) ((qFeather - q) * 255 / Math.max(1, (qFeather - q0)));
                if (v > 255) v = 255;
                int idx = row + x;
                if (v > (a[idx] & 0xFF)) a[idx] = (byte) v;
                if (rOut != null) {
                    int rv = (int) Math.min(255L, Math.sqrt((double) q) * 255 / 1024);
                    if (rv < (rOut[idx] & 0xFF)) rOut[idx] = (byte) rv;
                }
            }
        }
    }

    /** 以 (cx,cy) 为中心的实心椭圆（小区域：眼周），边缘 1/4 羽化 */
    static void fillEllipseAt(byte[] a, int w, int h, int cx, int cy, int rx, int ry) {
        int x0 = Math.max(0, cx - rx), x1 = Math.min(w - 1, cx + rx);
        int y0 = Math.max(0, cy - ry), y1 = Math.min(h - 1, cy + ry);
        for (int y = y0; y <= y1; y++) {
            int dy = y - cy;
            int row = y * w;
            for (int x = x0; x <= x1; x++) {
                int dx = x - cx;
                long q = ((long) dx * dx * ry * ry) + ((long) dy * dy * rx * rx);
                long rr = (long) rx * rx * ry * ry;
                if (q > rr) continue;
                int v = 255;
                if (q > rr * 9 / 16) v = (int) ((rr - q) * 255 * 16 / (7 * rr));
                int idx = row + x;
                if (v > (a[idx] & 0xFF)) a[idx] = (byte) v;
            }
        }
    }

// ------------------------------------------------------------------
    // v12：478 点轮廓 → 真实多边形遮罩
    // ------------------------------------------------------------------

    /** 478 点是否可用（≥956 个 float） */
    static boolean hasLandmarks(float[] lm) {
        return lm != null && lm.length >= 956;
    }

    /** 脸宽 = 两颧骨点 234↔454 的距离（与 FaceFind.geomFromLandmarks 同口径） */
    static float lmFaceWidth(float[] lm) {
        if (!hasLandmarks(lm)) return 0f;
        float dx = lm[SlimFit.LM_CHEEK_R * 2] - lm[SlimFit.LM_CHEEK_L * 2];
        float dy = lm[SlimFit.LM_CHEEK_R * 2 + 1] - lm[SlimFit.LM_CHEEK_L * 2 + 1];
        float d = (float) Math.sqrt(dx * dx + dy * dy);
        return d > 1f ? d : 0f;
    }

    /**
     * 脸部多边形 → core（alpha 0..255）+ coreR（归一化半径 0 中心 / 255 下颌线）。
     *
     * 关键约束（用户实机反馈）：光影边界必须落在真实下颌线上，不能溢到头发/背景。
     * 做法：even-odd 扫描线填多边形 → 内部距离场 → alpha = smoothstep(d / (0.25×脸宽))，
     * 即「从下颌线向内 0.25×脸宽」过渡到全强度，多边形外 alpha 恒 0（再用盒式模糊平滑后
     * 乘回内部掩码，外部仍是严格 0），所以立体感/磨皮都不会越过下颌线。
     */
    /**
     * v13.2 鼻梁提亮权重（0~255）：沿 168→6→197→195 中线的窄带（半宽 0.12×脸宽），
     * 纵向权重 鼻根 0.45 → 鼻梁 1.0 → 鼻尖 0.70，横向用 smoothstep 羽化 → 没有中心尖峰。
     */
    static void buildBridge(byte[] bridge, int w, int h, float[] lm, float fw) {
        if (bridge == null || lm == null || lm.length < 478 * 2) return;
        final int N = LM_NOSE_LINE.length;
        float[] px = new float[N], py = new float[N], pw = new float[N];
        float[] rowW = {0.45f, 1.0f, 1.0f, 0.70f};
        for (int k = 0; k < N; k++) {
            int id = LM_NOSE_LINE[k];
            px[k] = lm[id * 2];
            py[k] = lm[id * 2 + 1];
            pw[k] = rowW[k];
        }
        float halfW = Math.max(3f, fw * NOSE_HALF_K);
        float soft = Math.max(1f, halfW * 0.55f);
        int y0 = Math.max(0, (int) Math.floor(py[0]));
        int y1 = Math.min(h - 1, (int) Math.ceil(py[N - 1]));
        for (int y = y0; y <= y1; y++) {
            // 找当前行所在段，线性插值中线 x 与纵向权重
            int seg = 0;
            while (seg < N - 2 && y > py[seg + 1]) seg++;
            float t;
            float dy = py[seg + 1] - py[seg];
            t = dy <= 0.0001f ? 0f : (y - py[seg]) / dy;
            if (t < 0f) t = 0f;
            if (t > 1f) t = 1f;
            float cx = px[seg] + (px[seg + 1] - px[seg]) * t;
            float wgt = pw[seg] + (pw[seg + 1] - pw[seg]) * t;
            int xa = Math.max(0, (int) Math.floor(cx - halfW - soft));
            int xb = Math.min(w - 1, (int) Math.ceil(cx + halfW + soft));
            int row = y * w;
            for (int x = xa; x <= xb; x++) {
                float d = Math.abs(x + 0.5f - cx);
                float a;
                if (d <= halfW) a = 1f;
                else if (d >= halfW + soft) continue;
                else {
                    float q = (d - halfW) / soft;
                    a = 1f - q * q * (3f - 2f * q);
                }
                int v = Math.round(a * wgt * 255f);
                if (v > (bridge[row + x] & 0xFF)) bridge[row + x] = (byte) Math.min(255, v);
            }
        }
        blurByte(bridge, w, h, Math.max(1, Math.round(fw * 0.02f)));
    }

    /** v13.2 脸颊外侧压暗权重：颧骨点内移+下移为心，椭圆 0.30fw × 0.22fw，高斯羽化 ≥0.3fw */
    static void buildCheek(byte[] cheek, int w, int h, float[] lm, float fw) {
        if (cheek == null || lm == null || lm.length < 478 * 2) return;
        final int L = 234, R = 454;
        float[] cx = {lm[L * 2], lm[R * 2]};
        float[] cy = {lm[L * 2 + 1], lm[R * 2 + 1]};
        float rx = Math.max(6f, fw * CHEEK_RX_K);
        float ry = Math.max(5f, fw * CHEEK_RY_K);
        for (int s = 0; s < 2; s++) {
            float dir = s == 0 ? 1f : -1f;                   // 左脸向外 -x，右脸向外 +x
            float ccx = cx[s] + dir * fw * 0.0f - fw * CHEEK_OFF_X_K * (s == 0 ? 1f : -1f);
            float ccy = cy[s] + fw * CHEEK_OFF_Y_K;
            int x0 = Math.max(0, (int) Math.floor(ccx - rx * 2f));
            int x1 = Math.min(w - 1, (int) Math.ceil(ccx + rx * 2f));
            int y0 = Math.max(0, (int) Math.floor(ccy - ry * 2f));
            int y1 = Math.min(h - 1, (int) Math.ceil(ccy + ry * 2f));
            for (int y = y0; y <= y1; y++) {
                int row = y * w;
                for (int x = x0; x <= x1; x++) {
                    float dx = (x + 0.5f - ccx) / rx;
                    float dy = (y + 0.5f - ccy) / ry;
                    float q = dx * dx + dy * dy;
                    if (q >= 1f) continue;
                    float a = (float) Math.exp(-q * 1.15f);   // 高斯羽化（边缘自然衰减）
                    int v = Math.round(a * 255f);
                    if (v > (cheek[row + x] & 0xFF)) cheek[row + x] = (byte) Math.min(255, v);
                }
            }
        }
    }

    /** 单通道盒式模糊（羽化遮罩用，避免依赖 HdrLook 的包级可见性） */
    static void blurByte(byte[] a, int w, int h, int r) {
        if (r <= 0) return;
        byte[] t = new byte[a.length];
        HdrLook.boxBlurH(a, t, w, h, r);
        HdrLook.boxBlurV(t, a, w, h, r);
    }

    static void buildFacePoly(byte[] core, byte[] coreR, int w, int h, float[] lm, float fw) {
        final int[] ids = LM_FACE_OVAL;
        final int m = ids.length;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < m; i++) {
            float x = lm[ids[i] * 2], y = lm[ids[i] * 2 + 1];
            if (x < minX) minX = x;
            if (x > maxX) maxX = x;
            if (y < minY) minY = y;
            if (y > maxY) maxY = y;
        }
        int x0 = clamp((int) Math.floor(minX) - 1, 0, w - 1);
        int x1 = clamp((int) Math.ceil(maxX) + 1, 0, w - 1);
        int y0 = clamp((int) Math.floor(minY) - 1, 0, h - 1);
        int y1 = clamp((int) Math.ceil(maxY) + 1, 0, h - 1);
        int bw = x1 - x0 + 1, bh = y1 - y0 + 1;
        if (bw < 8 || bh < 8) return;

        // 1) 多边形填充（even-odd 扫描线）
        byte[] inside = new byte[bw * bh];
        rasterPoly(inside, bw, bh, lm, ids, x0, y0);
        // 2) 内部距离场（Q4 定点，1 = 1/16px）
        int[] dist = chamferDist(inside, bw, bh);
        final int feather = Math.max(3, Math.round(fw * CONTOUR_FEATHER_K));
        // 3) alpha = smoothstep(d / feather)，外部恒 0
        byte[] a = new byte[bw * bh];
        final int span = feather * 16;                       // feather 的 Q4 表示
        for (int i = 0; i < a.length; i++) {
            if (inside[i] == 0) continue;
            int q = dist[i] * 256 / span;                    // Q8，0..>256
            if (q >= 256) {
                a[i] = (byte) 255;
                continue;
            }
            if (q <= 0) continue;
            int t = q;                                        // 0..255
            int s = (t * t * (3 * 256 - 2 * t)) >> 16;         // smoothstep(t) → Q8 0..256
            a[i] = (byte) Math.min(255, s);
        }
        // 4) 轻模糊（≈0.18×羽化）让过渡更接近高斯，再乘回内部掩码 → 外面严格 0
        int br = Math.max(1, Math.round(feather * 0.18f));
        int limH = Math.max(1, bw / 3), limV = Math.max(1, bh / 3);
        if (br > limH) br = limH;
        byte[] tmp = new byte[bw * bh];
        HdrLook.boxBlurH(a, tmp, bw, bh, br);
        HdrLook.boxBlurV(tmp, a, bw, bh, br);
        for (int i = 0; i < a.length; i++) {
            if (inside[i] == 0) a[i] = 0;
        }
        // 5) 写回 core（多脸取 max）+ coreR（多脸取 min）
        final int dRefQ4 = Math.max(4, Math.round(fw * CONTOUR_RADIUS_K)) * 16;
        for (int yy = 0; yy < bh; yy++) {
            int row = yy * bw;
            int grow = (y0 + yy) * w + x0;
            for (int xx = 0; xx < bw; xx++) {
                int i = row + xx;
                if (inside[i] == 0) continue;
                int al = a[i] & 0xFF;
                if (al > (core[grow + xx] & 0xFF)) core[grow + xx] = (byte) al;
                int cr = 255 - Math.min(255, dist[i] * 255 / dRefQ4);
                if (cr < (coreR[grow + xx] & 0xFF)) coreR[grow + xx] = (byte) cr;
            }
        }
    }

    /** 左右眼轮廓多边形 → eye 遮罩（只在眼内；羽化 EYE_FEATHER_PX） */
    static void buildEyePoly(byte[] eye, int w, int h, float[] lm, int feather) {
        polyMaskMax(eye, w, h, lm, LM_EYE_POLY_L, feather);
        polyMaskMax(eye, w, h, lm, LM_EYE_POLY_R, feather);
    }

    /** 单多边形填充 → 小半径盒式羽化 → 与 dst 取 max（只在 bbox 上算，省内存） */
    static void polyMaskMax(byte[] dst, int w, int h, float[] lm, int[] ids, int feather) {
        final int m = ids.length;
        float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < m; i++) {
            float x = lm[ids[i] * 2], y = lm[ids[i] * 2 + 1];
            if (x < minX) minX = x;
            if (x > maxX) maxX = x;
            if (y < minY) minY = y;
            if (y > maxY) maxY = y;
        }
        int x0 = clamp((int) Math.floor(minX) - feather - 1, 0, w - 1);
        int x1 = clamp((int) Math.ceil(maxX) + feather + 1, 0, w - 1);
        int y0 = clamp((int) Math.floor(minY) - feather - 1, 0, h - 1);
        int y1 = clamp((int) Math.ceil(maxY) + feather + 1, 0, h - 1);
        int bw = x1 - x0 + 1, bh = y1 - y0 + 1;
        if (bw < 3 || bh < 3) return;
        byte[] loc = new byte[bw * bh];
        rasterPoly(loc, bw, bh, lm, ids, x0, y0);
        if (feather > 0) {
            byte[] t = new byte[bw * bh];
            int fh = Math.min(feather, Math.max(1, bw / 3));
            int fv = Math.min(feather, Math.max(1, bh / 3));
            HdrLook.boxBlurH(loc, t, bw, bh, fh);
            HdrLook.boxBlurV(t, loc, bw, bh, fv);
        }
        for (int yy = 0; yy < bh; yy++) {
            int row = yy * bw;
            int grow = (y0 + yy) * w + x0;
            for (int xx = 0; xx < bw; xx++) {
                int v = loc[row + xx] & 0xFF;
                if (v > (dst[grow + xx] & 0xFF)) dst[grow + xx] = (byte) v;
            }
        }
    }

    /** even-odd 扫描线填充（bx0/by0 = 局部缓冲左上角，图像坐标） */
    static void rasterPoly(byte[] dst, int bw, int bh, float[] lm, int[] ids, int bx0, int by0) {
        final int m = ids.length;
        float[] xs = new float[m];
        for (int yy = 0; yy < bh; yy++) {
            final float sy = by0 + yy + 0.5f;
            int cnt = 0;
            for (int i = 0; i < m; i++) {
                int ia = ids[i], ib = ids[(i + 1) % m];
                float ay = lm[ia * 2 + 1], by = lm[ib * 2 + 1];
                if ((ay <= sy) == (by <= sy)) continue;
                float ax = lm[ia * 2], bx = lm[ib * 2];
                xs[cnt++] = ax + (sy - ay) * (bx - ax) / (by - ay);
            }
            if (cnt < 2) continue;
            java.util.Arrays.sort(xs, 0, cnt);
            int row = yy * bw;
            for (int k = 0; k + 1 < cnt; k += 2) {
                int xa = (int) Math.ceil(xs[k] - 0.5f) - bx0;
                int xb = (int) Math.floor(xs[k + 1] - 0.5f) - bx0;
                if (xb < 0 || xa >= bw) continue;
                if (xa < 0) xa = 0;
                if (xb >= bw) xb = bw - 1;
                for (int xx = xa; xx <= xb; xx++) dst[row + xx] = (byte) 255;
            }
        }
    }

    /** 内部距离场（到边界，Q4 定点；外部 = 0），3×3 chamfer 两遍扫描 */
    static int[] chamferDist(byte[] inside, int bw, int bh) {
        final int n = bw * bh;
        final int INF = 1 << 20;
        int[] d = new int[n];
        for (int i = 0; i < n; i++) d[i] = (inside[i] == 0) ? 0 : INF;
        final int A = 16, B = 23;                       // 1px / √2px（Q4）
        for (int y = 0; y < bh; y++) {
            int row = y * bw;
            for (int x = 0; x < bw; x++) {
                int i = row + x;
                if (d[i] == 0) continue;
                int best = d[i];
                if (x > 0) {
                    int t = d[i - 1] + A;
                    if (t < best) best = t;
                }
                if (y > 0) {
                    int t = d[i - bw] + A;
                    if (t < best) best = t;
                    if (x > 0) {
                        t = d[i - bw - 1] + B;
                        if (t < best) best = t;
                    }
                    if (x + 1 < bw) {
                        t = d[i - bw + 1] + B;
                        if (t < best) best = t;
                    }
                }
                d[i] = best;
            }
        }
        for (int y = bh - 1; y >= 0; y--) {
            int row = y * bw;
            for (int x = bw - 1; x >= 0; x--) {
                int i = row + x;
                if (d[i] == 0) continue;
                int best = d[i];
                if (x + 1 < bw) {
                    int t = d[i + 1] + A;
                    if (t < best) best = t;
                }
                if (y + 1 < bh) {
                    int t = d[i + bw] + A;
                    if (t < best) best = t;
                    if (x + 1 < bw) {
                        t = d[i + bw + 1] + B;
                        if (t < best) best = t;
                    }
                    if (x > 0) {
                        t = d[i + bw - 1] + B;
                        if (t < best) best = t;
                    }
                }
                d[i] = best;
            }
        }
        return d;
    }

    /** 盒式模糊一遍（羽化遮罩用），复用 HdrLook 的可分离整数盒式 */
    private static void blur(byte[] a, int w, int h, int rad) {
        int n = w * h;
        byte[] t1 = new byte[n];
        byte[] t2 = new byte[n];
        HdrLook.boxBlurH(a, t1, w, h, rad);
        HdrLook.boxBlurV(t1, t2, w, h, rad);
        System.arraycopy(t2, 0, a, 0, n);
    }

    /** 3 次盒式模糊（对高斯的近似），返回结果数组（不覆盖 src） */
    static byte[] box3(byte[] src, byte[] t1, byte[] t2, int w, int h, int rad) {
        byte[] cur = src;
        for (int it = 0; it < 3; it++) {
            HdrLook.boxBlurH(cur, t1, w, h, rad);
            HdrLook.boxBlurV(t1, t2, w, h, rad);
            cur = t2;
        }
        return cur;
    }

    static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    static int clamp8(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
