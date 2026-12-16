package com.fish.lumixhdr;

/**
 * 「闪光」模拟（线性域）：
 *   sRGB → 线性 → 乘性增益场 → Reinhard 高光软滚降 → 微对比 → 色温 → 回 sRGB。
 *
 * v12 修复（用户实机反馈「补光边界成一个圈」）：
 *   ① 增益场形状：near = exp(-(d/r)^2)，r = 2.2×脸宽（由脸宽自适应）。
 *      旧版是 near = (1-d²/R²)²(3-2(1-d²/R²)) 的 smoothstep，d=R 处函数导数突变 + 之后恒 0，
 *      所以背景上能看到明确的环形边界；指数平方场处处 C∞ 连续，没有边界。
 *   ② 大半径高斯：增益场在粗网格（长边 ≤480）上算完后做 3 次可分离盒式模糊
 *      （σ ≈ 0.35×脸宽），再用双线性采样回全分辨率 → 彻底消除台阶/环。
 *   ③ 补光上限 = 旧值 0.7×（0.95 → 0.665×补光强度）；背景亮度自适应：
 *      背景本来就亮的地方少补（最多减 55%，脸中心不参与，避免把脸压灰）；
 *      背景压暗用同一张平滑场的 (1-near)，补光与压暗边界不再重合形成双环。
 *
 * 纯 Java（无 android import）：预览与全分辨率共用同一套实现。
 */
public final class FlashLook {

    // v22：参数与名称完全对齐「美颜算法模拟器」HTML 的「闪光」Tab（7 项，顺序一致）
    public static final int P_FILL = 0;      // 人物 / 近景提亮
    public static final int P_DARKEN = 1;    // 背景压暗（深度衰减）
    public static final int P_FEXP = 2;      // 衰减范围（越大中景也压）
    public static final int P_BGATTEN = 3;   // 远处降对比降饱和
    public static final int P_FEATHER = 4;   // 边缘羽化（防抠图描边）
    public static final int P_VIGNETTE = 5;  // 氛围暗角
    public static final int P_TEMP = 6;      // 闪光灯色温（-50~50）
    public static final int COUNT = 7;

    /** 兼容旧名（旧代码里写的 P_FALLOFF） */
    public static final int P_FALLOFF = P_FEXP;

    public static final String[] NAMES = {
            "人物 / 近景提亮",
            "背景压暗（深度衰减）",
            "衰减范围（越大中景也压）",
            "远处降对比降饱和",
            "边缘羽化（防抠图描边）",
            "氛围暗角",
            "闪光灯色温"};

    /** 补光增益上限系数：旧 0.95 × 0.7 = 0.665 */
    static final float FILL_GAIN_MAX = 0.665f;
    /** 补光半径 = 2.2 × 脸宽 */
    static final float FILL_RADIUS_K = 2.2f;
    /** 增益场高斯平滑 σ = 0.35 × 脸宽 */
    static final float FIELD_BLUR_K = 0.35f;
    /** 背景压暗上限系数（保持旧值） */
    static final float DARKEN_GAIN_MAX = 0.55f;
    /** 背景亮度自适应的最大削减比例 */
    static final float BG_ADAPT_MAX = 0.55f;
    /** 背景亮度低频网格长边 */
    private static final int BG_GRID_MAX = 96;
    /** 增益场粗网格长边 */
    private static final int FIELD_GRID_MAX = 480;

    // sRGB <-> 线性 查表（256 / 4096）
    private static final float[] SRGB2LIN = new float[256];
    private static final float[] LIN2SRGB = new float[4097];
    static {
        for (int i = 0; i < 256; i++) {
            float c = i / 255f;
            SRGB2LIN[i] = (c <= 0.04045f) ? (c / 12.92f) : (float) Math.pow((c + 0.055f) / 1.055f, 2.4f);
        }
        for (int i = 0; i <= 4096; i++) {
            float c = i / 4096f;
            float s = (c <= 0.0031308f) ? (12.92f * c) : (1.055f * (float) Math.pow(c, 1.0 / 2.4f) - 0.055f);
            LIN2SRGB[i] = s < 0 ? 0 : (s > 1f ? 1f : s);
        }
    }

    private FlashLook() { }

    /** 参数是否全关（全 0 且中性色温）→ 调用方可以直接跳过 */
    public static boolean isOff(int[] p) {
        if (p == null) return true;
        return p[P_FILL] <= 0 && p[P_DARKEN] <= 0 && p[P_VIGNETTE] <= 0 && p[P_TEMP] == 0;
    }

    // ------------------------------------------------------------------
    // 背景亮度低频图（「背景本来就亮的地方少补」用）
    // ------------------------------------------------------------------

    /** 低频背景亮度图：gw×gh 网格、step 像素一格、值 0..1 */
    public static final class Bg {
        public final int gw, gh, step;
        public final float[] luma;

        public Bg(int gw, int gh, int step) {
            this.gw = gw;
            this.gh = gh;
            this.step = step;
            this.luma = new float[gw * gh];
        }
    }

    /**
     * 从位图像素（ARGB int[]）生成低频背景亮度图：按 BG_GRID_MAX 长边降采样 + 3 次盒式平滑。
     * 只需要「哪片区域本来就亮」这个低频信息，所以网格很粗（约 96×64），代价可忽略。
     */
    public static Bg lumaFrom(int[] px, int w, int h) {
        if (px == null || w < 8 || h < 8) return null;
        int step = Math.max(4, Math.round(Math.max(w, h) / (float) BG_GRID_MAX));
        int gw = (w + step - 1) / step, gh = (h + step - 1) / step;
        Bg bg = new Bg(gw, gh, step);
        for (int gy = 0; gy < gh; gy++) {
            int y0 = gy * step, y1 = Math.min(h, y0 + step);
            for (int gx = 0; gx < gw; gx++) {
                int x0 = gx * step, x1 = Math.min(w, x0 + step);
                long sum = 0;
                int cnt = 0;
                for (int y = y0; y < y1; y++) {
                    int row = y * w;
                    for (int x = x0; x < x1; x++) {
                        int c = px[row + x];
                        sum += (77 * ((c >> 16) & 0xFF) + 150 * ((c >> 8) & 0xFF) + 29 * (c & 0xFF)) >> 8;
                        cnt++;
                    }
                }
                bg.luma[gy * gw + gx] = cnt == 0 ? 0.5f : (sum / (float) cnt) / 255f;
            }
        }
        int r = Math.max(1, Math.max(gw, gh) / 10);
        float[] t1 = new float[gw * gh], t2 = new float[gw * gh];
        for (int it = 0; it < 3; it++) {
            boxBlurF(bg.luma, t1, gw, gh, r, true);
            boxBlurF(t1, t2, gw, gh, r, false);
            System.arraycopy(t2, 0, bg.luma, 0, gw * gh);
        }
        return bg;
    }

    // ------------------------------------------------------------------
    // 增益场
    // ------------------------------------------------------------------

    /** 一次合成的增益场（粗网格 + 双线性采样；只读，可被多个条带复用） */
    public static final class Field {
        public int gw, gh, step;
        public int fullW, fullH;
        /** 高斯平滑后的补光场 0..1 */
        public float[] near;
        /** 低频背景亮度（null = 不做亮度自适应） */
        public Bg bg;
        public float faceGain, bgDark, vigK, temp;
        public float invMaxR2;
    }

    /**
     * 建增益场（整图一次）：exp(-(d/r)^2) → 大半径高斯平滑 → 粗网格双线性采样。
     *
     * @param cx,cy 主脸中心（与像素同坐标系）
     * @param fw    脸宽（光晕尺度，r=2.2×fw）
     * @param bg    低频背景亮度图（null = 不做自适应）
     */
    public static Field buildField(int fullW, int fullH, float cx, float cy, float fw,
                                   int[] p, Bg bg) {
        Field f = new Field();
        f.fullW = fullW;
        f.fullH = fullH;
        float fill = clamp(p[P_FILL], 0, 100) / 100f;
        float darken = clamp(p[P_DARKEN], 0, 100) / 100f;
        float falloff = clamp(p[P_FALLOFF], 0, 100) / 100f;
        float vig = clamp(p[P_VIGNETTE], 0, 100) / 100f;
        f.temp = clamp(p[P_TEMP], -1, 1);
        // 光晕半径：≈2.2×脸宽；「光衰范围」滑杆在 0.85~1.15 之间微调（保留手感）
        float radius = Math.max(24f, fw * FILL_RADIUS_K * (0.85f + 0.30f * falloff));
        f.faceGain = FILL_GAIN_MAX * fill;
        f.bgDark = DARKEN_GAIN_MAX * darken;
        f.vigK = 0.55f * vig;
        f.bg = bg;
        f.invMaxR2 = 1f / Math.max(1f,
                (fullW * 0.5f) * (fullW * 0.5f) + (fullH * 0.5f) * (fullH * 0.5f));

        final int step = Math.max(2, Math.round(Math.max(fullW, fullH) / (float) FIELD_GRID_MAX));
        final int gw = (fullW + step - 1) / step, gh = (fullH + step - 1) / step;
        f.step = step;
        f.gw = gw;
        f.gh = gh;
        final float[] near = new float[gw * gh];
        final float invR2 = 1f / (radius * radius);
        for (int gy = 0; gy < gh; gy++) {
            float y = gy * step + step * 0.5f - cy;
            int row = gy * gw;
            for (int gx = 0; gx < gw; gx++) {
                float x = gx * step + step * 0.5f - cx;
                near[row + gx] = (float) Math.exp(-(x * x + y * y) * invR2);
            }
        }
        // 大半径高斯（3 次可分离盒式近似）：σ = 0.35×脸宽
        float sigmaCells = FIELD_BLUR_K * fw / step;
        int rb = Math.max(1, Math.round(sigmaCells - 0.5f));
        if (rb > gw / 2) rb = Math.max(1, gw / 2);
        if (rb > gh / 2) rb = Math.max(1, Math.min(rb, gh / 2));
        float[] t1 = new float[gw * gh], t2 = new float[gw * gh];
        for (int it = 0; it < 3; it++) {
            boxBlurF(near, t1, gw, gh, rb, true);
            boxBlurF(t1, t2, gw, gh, rb, false);
            System.arraycopy(t2, 0, near, 0, gw * gh);
        }
        f.near = near;
        return f;
    }

    /** 对一块像素做闪光处理（原地写入 dst）。x0,y0 = 这块像素在整图的左上角 */
    public static void applyField(int[] src, int[] dst, int w, int h, int x0, int y0, Field f) {
        if (src == null || dst == null || f == null) return;
        if (f.faceGain == 0f && f.bgDark == 0f && f.vigK == 0f && f.temp == 0f) {
            System.arraycopy(src, 0, dst, 0, w * h);
            return;
        }
        final float[] near = f.near;
        final Bg bgG = f.bg;
        final float[] bg = bgG == null ? null : bgG.luma;
        final int gw = f.gw, gh = f.gh, step = f.step;
        final int bgw = bgG == null ? 1 : bgG.gw, bgh = bgG == null ? 1 : bgG.gh;
        final int bgStep = bgG == null ? 1 : bgG.step;
        final float faceGain = f.faceGain, bgDark = f.bgDark, vigK = f.vigK;
        final float gpR = f.temp == 0f ? 1f : (f.temp > 0f ? 1.045f : 0.965f);
        final float gpB = f.temp == 0f ? 1f : (f.temp > 0f ? 0.962f : 1.042f);
        final float icx = f.fullW * 0.5f, icy = f.fullH * 0.5f;
        final float invMaxR2 = f.invMaxR2;
        final float W = 1.25f;                       // Reinhard 白点（保留高光细节，不压成灰）
        final float invW2 = 1f / (W * W);
        final float contrast = 0.10f;                // 微对比（固定，很轻）
        for (int y = 0; y < h; y++) {
            final int gy = y0 + y;
            final int row = y * w;
            final float ddy = gy - icy;
            for (int x = 0; x < w; x++) {
                final int gx = x0 + x;
                // 平滑后的补光场（exp 形 + 大半径高斯 + 双线性）：处处连续，无环形边
                float nv = sample(near, gw, gh, step, gx, gy);
                float gain;
                if (bg != null) {
                    float lumBg = sample(bg, bgw, bgh, bgStep, gx, gy);
                    float t = (lumBg - 0.45f) / 0.55f;   // 背景亮度 >0.45 才开始削减
                    float adapt = 1f;
                    if (t > 0f) {
                        if (t > 1f) t = 1f;
                        adapt -= BG_ADAPT_MAX * t * (1f - nv);   // 脸中心不参与，避免把脸压灰
                    }
                    if (adapt < 0.25f) adapt = 0.25f;
                    gain = (1f + faceGain * nv * adapt) * (1f - bgDark * (1f - nv));
                } else {
                    gain = (1f + faceGain * nv) * (1f - bgDark * (1f - nv));
                }
                if (vigK > 0f) {
                    float ddx = gx - icx;
                    float r2 = (ddx * ddx + ddy * ddy) * invMaxR2;   // 0 中心 ~1.4 角
                    gain *= (1f - vigK * Math.min(1f, r2));
                }
                int c = src[row + x];
                float lr = SRGB2LIN[(c >> 16) & 0xFF] * gain;
                float lg = SRGB2LIN[(c >> 8) & 0xFF] * gain;
                float lb = SRGB2LIN[c & 0xFF] * gain;
                // 微对比（在线性域向中灰收一点）
                lr = 0.5f + (lr - 0.5f) * (1f + contrast);
                lg = 0.5f + (lg - 0.5f) * (1f + contrast);
                lb = 0.5f + (lb - 0.5f) * (1f + contrast);
                // Reinhard 软滚降（白点 W）
                lr = lr * (1f + lr * invW2) / (1f + lr);
                lg = lg * (1f + lg * invW2) / (1f + lg);
                lb = lb * (1f + lb * invW2) / (1f + lb);
                // 色温
                lr *= gpR;
                lb *= gpB;
                dst[row + x] = 0xFF000000
                        | (lin2srgb8(lr) << 16)
                        | (lin2srgb8(lg) << 8)
                        | lin2srgb8(lb);
            }
        }
    }

    /**
     * 兼容旧调用（没有背景亮度图 → 不做亮度自适应）。
     * 预览/其它页面直接用这个入口也不会再有环形边界。
     */
    public static void apply(int[] src, int[] dst, int w, int h, int x0, int y0, int fullW, int fullH,
                             float cx, float cy, float fw, int[] p) {
        if (src == null || dst == null || p == null) return;
        if (isOff(p) && clamp(p[P_VIGNETTE], 0, 100) == 0) {
            System.arraycopy(src, 0, dst, 0, w * h);
            return;
        }
        Field f = buildField(fullW, fullH, cx, cy, fw, p, null);
        applyField(src, dst, w, h, x0, y0, f);
    }

    // ---------------- 内部 ----------------

    /** 粗网格双线性采样（step = 一格多少像素；格中心对齐） */
    private static float sample(float[] a, int gw, int gh, int step, int px, int py) {
        float fx = (px + 0.5f) / step - 0.5f;
        float fy = (py + 0.5f) / step - 0.5f;
        if (fx < 0f) fx = 0f;
        else if (fx > gw - 1) fx = gw - 1;
        if (fy < 0f) fy = 0f;
        else if (fy > gh - 1) fy = gh - 1;
        int x0 = (int) fx, y0 = (int) fy;
        int x1 = (x0 + 1 < gw) ? x0 + 1 : x0;
        int y1 = (y0 + 1 < gh) ? y0 + 1 : y0;
        float ax = fx - x0, ay = fy - y0;
        int r0 = y0 * gw, r1 = y1 * gw;
        float top = (1f - ax) * a[r0 + x0] + ax * a[r0 + x1];
        float bot = (1f - ax) * a[r1 + x0] + ax * a[r1 + x1];
        return (1f - ay) * top + ay * bot;
    }

    /** 浮点可分离盒式模糊（边缘 clamp） */
    private static void boxBlurF(float[] src, float[] dst, int w, int h, int r, boolean horiz) {
        final int k = 2 * r + 1;
        final float inv = 1f / k;
        if (horiz) {
            for (int y = 0; y < h; y++) {
                int row = y * w;
                float sum = 0f;
                for (int t = -r; t <= r; t++) {
                    int sx = t < 0 ? 0 : (t >= w ? w - 1 : t);
                    sum += src[row + sx];
                }
                dst[row] = sum * inv;
                for (int x = 1; x < w; x++) {
                    int add = x + r;
                    if (add >= w) add = w - 1;
                    int sub = x - r - 1;
                    if (sub < 0) sub = 0;
                    sum += src[row + add] - src[row + sub];
                    dst[row + x] = sum * inv;
                }
            }
        } else {
            int rowW = w;
            for (int x = 0; x < w; x++) {
                float sum = 0f;
                for (int t = -r; t <= r; t++) {
                    int sy = t < 0 ? 0 : (t >= h ? h - 1 : t);
                    sum += src[sy * rowW + x];
                }
                dst[x] = sum * inv;
                for (int y = 1; y < h; y++) {
                    int add = y + r;
                    if (add >= h) add = h - 1;
                    int sub = y - r - 1;
                    if (sub < 0) sub = 0;
                    sum += src[add * rowW + x] - src[sub * rowW + x];
                    dst[y * rowW + x] = sum * inv;
                }
            }
        }
    }

    /** 线性 [0,1] → sRGB 8bit（4096 级查表 + 最近邻） */
    private static int lin2srgb8(float v) {
        if (v <= 0f) return 0;
        if (v >= 1f) return 255;
        int i = (int) (v * 4096f);
        if (i > 4096) i = 4096;
        return (int) (LIN2SRGB[i] * 255f + 0.5f);
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    // ---- 6 个闪光预设（补光强度 / 背景压暗 / 光衰范围 / 暗角 / 色温）----
    // 第 0 个固定是「关闭」（7 项全 0），方便一键回到无闪光；其余沿用/扩展原预设标签。
    public static final String[] PRESET_NAMES = {"关闭", "自然补光", "柔光", "强闪", "影棚感", "夜景"};
    public static final int[][] PRESETS = {
            // fill, darken, fexp, bgatten, feather, vignette, temp
            {0, 0, 0, 0, 0, 0, 0},          // 关闭：7 项全 0（无效果）
            {45, 30, 55, 20, 60, 25, 0},    // 自然补光：中性
            {35, 18, 45, 10, 75, 8, 0},     // 柔光：补光更轻、羽化更长、暗角更淡
            {90, 70, 50, 35, 45, 35, 1},    // 强闪：补光更强、背景压暗更深、略暖
            {70, 55, 35, 28, 60, 15, 1},    // 影棚感：暖一点
            {55, 50, 70, 36, 65, 45, 0},    // 夜景：中性
    };

    /** 安全取预设副本（下标越界回落到「关闭」）。 */
    public static int[] preset(int idx) {
        if (idx < 0 || idx >= PRESETS.length) idx = 0;
        int[] out = new int[COUNT];
        System.arraycopy(PRESETS[idx], 0, out, 0, COUNT);
        return out;
    }

    /** 7 项是否全部为 0（对应「关闭」预设）。 */
    public static boolean isZero(int[] p) {
        if (p == null) return true;
        for (int i = 0; i < COUNT; i++) if (p[i] != 0) return false;
        return true;
    }
}
