package com.fish.lumixhdr;

/**
 * 化妆（v13.3）：478 关键点区域 + LAB 色度合成 —— 不做 GAN，也不自己乱调。
 *
 * 为什么这么实现：BeautyGAN / PSGAN 这类妆容迁移需要 PyTorch 权重，设备端跑不了；
 * 业界开源方案（MediaPipe 关键点 + 颜色混合）通行做法就是「关键点区域 mask + LAB 空间
 * 只改 a/b 色度、保留 L 亮度纹理」，这里照做：
 *   嘴唇  ：478 嘴唇外轮廓（61/185/40/39/37/0/267/269/270/409/291/375/321/405/314/17/84/181/91/146）
 *           多边形 mask，羽化 3px；LAB 的 a/b 向目标色相偏移（保留原亮度纹理）；光泽 = 上唇中点小范围提亮（Δ≤10）
 *   眼影  ：上眼睑点（33/133/159/145/154/155/153 与 362/263/386/374/380/381/382）向上 0.35×眼高的带状区
 *   腮红  ：两颊点(234/454) 下移 0.18×脸宽为心、半径 0.28×脸宽 的椭圆，高斯羽化
 *   眉毛  ：眉部点（70/63/105/66/107/55/65/52/53/46 与 296/293/334/336/300/285/295/282/283/276）多边形内轻微加深（Δ≤12）
 * 全效果都做「高光(>0.9) / 阴影(<0.08) 保护」，避免糊成一片。
 * 纯 Java / 无 android 依赖（与 Portrait 一样可以在 PC 上单测）。
 */
public final class Makeup {

    // ---- 参数下标（顺序 = UI 顺序）----
    public static final int P_LIP_H = 0;
    public static final int P_LIP_S = 1;
    public static final int P_LIP_G = 2;
    public static final int P_EYE_H = 3;
    public static final int P_EYE_S = 4;
    public static final int P_BLUSH_H = 5;
    public static final int P_BLUSH_S = 6;
    public static final int P_BLUSH_R = 7;
    public static final int P_BROW_S = 8;
    /** v59：范围（遮罩空间缩放）—— 口红/眼影也加，解决 478 点遮罩溢出嘴外/眼外 */
    public static final int P_LIP_R = 9;
    public static final int P_EYE_R = 10;
    public static final int COUNT = 11;

    /** 名称必须与参数下标一一对应（UI 只是按自己的顺序挑选渲染） */
    public static final String[] NAMES = {"口红色相", "口红强度", "口红光泽",
            "眼影色相", "眼影强度", "腮红色相", "腮红强度", "腮红范围", "眉毛加深",
            "口红范围", "眼影范围"};

    /** 出厂默认：强度全 0（不化妆）；色相/范围保持中性常见值 */
    // 按参数下标：口红H S G | 眼影H S | 腮红H S R | 眉 | 口红R 眼影R
    public static final int[] DEFAULTS = {350, 0, 0,  20, 0,  350, 0, 50, 0,  60, 70};

    /** 各效果满档色度幅度（LAB 的 C 目标值）与混合系数 */
    /**
     * v57：口红色板 —— 用真实大牌色号近似的 HEX 值，而不是「色相 + 固定色度」。
     *   原来的做法所有颜色都挤在 338°~16°、固定 chroma，渲染出来全是暗红，
     *   连「大红」都没有。改成每个色号自带 hue + chroma：
     *     正红/番茄红给高 chroma（够艳），裸粉/豆沙给低 chroma（够柔）。
     *   色块直接用 HEX 画，所见即所得。
     */
    public static final String[] LIP_NAMES = {
            "裸粉", "豆沙", "玫瑰", "珊瑚橘", "西柚", "正红",
            "复古红", "砖红", "枫叶红", "番茄红", "玫红", "梅子"};
    /** 近似真实色号：#E8B4B8 裸粉 / #A9656B 豆沙 / #B23A48 玫瑰 / #E2583E 珊瑚橘 /
     *  #E4665C 西柚 / #D0021B 正红(大红) / #8E1B2B 复古红 / #A33B24 砖红 /
     *  #B4452E 枫叶红 / #D2371E 番茄红 / #C2185B 玫红 / #6E2340 梅子 */
    public static final int[] LIP_HEX = {
            0xFFE8B4B8, 0xFFA9656B, 0xFFB23A48, 0xFFE2583E, 0xFFE4665C, 0xFFD0021B,
            0xFF8E1B2B, 0xFFA33B24, 0xFFB4452E, 0xFFD2371E, 0xFFC2185B, 0xFF6E2340};

    public static final int LIP_COUNT = LIP_HEX.length;

    /**
     * v61：口红色板按【下标】存储，不再按色相。
     *   正红#D0021B / 玫瑰#B23A48 / 复古红#8E1B2B / 豆沙#A9656B / 裸粉#E8B4B8
     *   的色相全在 353°~357°，只存色相根本分不开 —— 选正红会指到玫瑰。
     *   存下标后每个色号各自带 色相 + 彩度 + 亮度，互不混淆。
     *   旧数据（存的是 0~360 的色相）自动映射到最近的色号，不会崩。
     */
    public static int lipIndex(int stored) {
        if (stored >= 0 && stored < LIP_COUNT) return stored;
        int best = 0, bestD = 999;
        for (int i = 0; i < LIP_COUNT; i++) {
            int d = Math.abs(((hexHue(LIP_HEX[i]) - stored) % 360 + 540) % 360 - 180);
            if (d < bestD) { bestD = d; best = i; }
        }
        return best;
    }

    public static int lipHueAt(int idx) { return hexHue(LIP_HEX[lipIndex(idx)]); }

    public static float lipChromaAt(int idx) {
        float sat = hexSat(LIP_HEX[lipIndex(idx)]);
        return 20f + 58f * sat;
    }

    /** HEX → 色相（0~359） */
    public static int hexHue(int rgb) {
        int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
        float rf = r / 255f, gf = g / 255f, bf = b / 255f;
        float mx = Math.max(rf, Math.max(gf, bf)), mn = Math.min(rf, Math.min(gf, bf));
        float d = mx - mn;
        if (d < 1e-6f) return 0;
        float h;
        if (mx == rf) h = ((gf - bf) / d) % 6f;
        else if (mx == gf) h = (bf - rf) / d + 2f;
        else h = (rf - gf) / d + 4f;
        h *= 60f;
        if (h < 0) h += 360f;
        return Math.round(h) % 360;
    }

    /** HEX → 饱和度 0~1 */
    public static float hexSat(int rgb) {
        int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
        float rf = r / 255f, gf = g / 255f, bf = b / 255f;
        float mx = Math.max(rf, Math.max(gf, bf)), mn = Math.min(rf, Math.min(gf, bf));
        if (mx < 1e-6f) return 0f;
        return (mx - mn) / mx;
    }

    /** 口红色度：由该色号自身的饱和度决定（艳的更艳、裸的更柔） */
    public static float lipChromaFor(int hue) {
        // 兼容入口：传色相时先映射到色号
        return lipChromaAt(lipIndex(hue));
    }

    private static float lipChromaForHueLegacy(int hue) {
        float best = LIP_CHROMA;
        int bestD = 999;
        for (int i = 0; i < LIP_HEX.length; i++) {
            int h = hexHue(LIP_HEX[i]);
            int d = Math.abs(((h - hue) % 360 + 540) % 360 - 180);
            if (d < bestD) {
                bestD = d;
                float sat = hexSat(LIP_HEX[i]);
                best = 20f + 58f * sat;      // 裸粉≈40，正红≈78
            }
        }
        return bestD <= 12 ? best : LIP_CHROMA;
    }

    static final float LIP_CHROMA = 54f;   // v54：42→54，口红更明显
    static final float EYE_CHROMA = 36f;   // v54：30→36   // v53：22→30，眼影更明显
    static final float BLUSH_CHROMA = 40f; // v54：34→40 // v53：26→34
    static final int GLOSS_MAX = 10;     // 光泽提亮上限（级）
    static final int BROW_MAX = 12;      // 眉毛加深上限（级）
    static final int LIP_FEATHER = 3;    // 唇羽化 px（工作分辨率 1600 基准）
    static final int EYE_BAND_PCT = 35;  // 眼影带高 = 0.35×眼高

    // ---- 478 点索引 ----
    static final int[] LM_LIPS_OUTER = {
            61, 185, 40, 39, 37, 0, 267, 269, 270, 409, 291,
            375, 321, 405, 314, 17, 84, 181, 91, 146};
    static final int[] LM_EYE_UP_L = {33, 133, 159, 145, 154, 155, 153};
    static final int[] LM_EYE_UP_R = {362, 263, 386, 374, 380, 381, 382};
    static final int[] LM_BROW_L = {70, 63, 105, 66, 107, 55, 65, 52, 53, 46};
    static final int[] LM_BROW_R = {296, 293, 334, 336, 300, 285, 295, 282, 283, 276};
    static final int LM_CHEEK_L = 234;
    static final int LM_CHEEK_R = 454;
    /** 上唇中点的 478 点（用于光泽小范围） */
    static final int[] LM_LIP_TOP = {0, 267, 269, 37, 39, 40};

    /**
     * v54：遮罩 γ 提权查表。
     * 嘴唇/眼影的 478 多边形遮罩边缘是软的（朝内羽化），直接拿 m/255 当 alpha，
     * 边缘一大片只有 0.2~0.4 的混色 → 看起来"颜色不明显"。
     * 用 γ=0.65 把软边抬起来，中间仍然饱和，观感立刻变明显（不是简单加 chroma）。
     */
    static final int[] MASK_G = new int[256];
    static {
        for (int i = 0; i < 256; i++) {
            MASK_G[i] = (int) Math.round(Math.pow(i / 255.0, 0.65) * 255.0);
        }
    }

    private Makeup() { }

    public static int[] defaults() {
        int[] a = new int[COUNT];
        System.arraycopy(DEFAULTS, 0, a, 0, COUNT);
        return a;
    }

    /** 是否有任何化妆项生效（强度都为 0 → 完全不动画面） */
    public static boolean isOn(int[] p) {
        if (p == null) return false;
        return p[P_LIP_S] > 0 || p[P_EYE_S] > 0 || p[P_BLUSH_S] > 0 || p[P_BROW_S] > 0;
    }

    // ==================================================================
    // 遮罩（工作分辨率）
    // ==================================================================
    public static final class Plan {
        public int w, h;
        public byte[] lips;      // 嘴唇
        public byte[] gloss;     // 上唇高光区
        public byte[] eye;       // 上眼睑带状
        public byte[] blush;     // 腮红（高斯）
        public byte[] brow;      // 眉毛
        // v59：各区域质心，范围收缩时绕它缩放
        public float cxL, cyL, cxE, cyE, cxB, cyB, cxG, cyG;
        public String log = "";
    }

    /** 遮罩质心（权重=遮罩值）；空遮罩返回图像中心 */
    private static float[] centroid(byte[] m, int w, int h) {
        double sx = 0, sy = 0, sw = 0;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int v = m[row + x] & 0xFF;
                if (v == 0) continue;
                sx += (double) x * v; sy += (double) y * v; sw += v;
            }
        }
        if (sw < 1) return new float[]{w * 0.5f, h * 0.5f};
        return new float[]{(float) (sx / sw), (float) (sy / sw)};
    }

    /** 绕质心缩放采样遮罩：scale<1 → 遮罩向内收缩（只留中心），>1 → 外扩 */
    private static int sampleScaled(byte[] m, int w, int h, float cx, float cy,
                                    int x, int y, float scale) {
        float sx = cx + (x - cx) / scale;
        float sy = cy + (y - cy) / scale;
        if (sx < -1f || sy < -1f || sx > w || sy > h) return 0;
        int ix = (int) Math.floor(sx), iy = (int) Math.floor(sy);
        float tx = sx - ix, ty = sy - iy;
        int ix1 = Math.min(w - 1, Math.max(0, ix + 1)), iy1 = Math.min(h - 1, Math.max(0, iy + 1));
        ix = Math.min(w - 1, Math.max(0, ix)); iy = Math.min(h - 1, Math.max(0, iy));
        float a1 = (m[iy * w + ix] & 0xFF) * (1 - tx) + (m[iy * w + ix1] & 0xFF) * tx;
        float a2 = (m[iy1 * w + ix] & 0xFF) * (1 - tx) + (m[iy1 * w + ix1] & 0xFF) * tx;
        int v = Math.round(a1 * (1 - ty) + a2 * ty);
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /** 由 478 点建化妆遮罩；lm 为空 → 返回全 0 遮罩（不化妆） */
    public static Plan build(float[] lm, int w, int h, float fw, float fh) {
        Plan pl = new Plan();
        pl.w = w;
        pl.h = h;
        pl.lips = new byte[w * h];
        pl.gloss = new byte[w * h];
        pl.eye = new byte[w * h];
        pl.blush = new byte[w * h];
        pl.brow = new byte[w * h];
        if (lm == null || lm.length < 478 * 2 || fw < 8f) {
            pl.log = "无 478 点 → 化妆不可用";
            return pl;
        }
        // 嘴唇 + 上唇光泽区
        fillPoly(pl.lips, w, h, lm, LM_LIPS_OUTER);
        int lipPx = 0;
        for (int i = 0; i < pl.lips.length; i++) if (pl.lips[i] != 0) lipPx++;
        blur(pl.lips, w, h, Math.max(2, LIP_FEATHER));
        // 上唇：取嘴唇上边界到中线之间（用嘴中心 + 上唇点构造小多边形）
        int[] mouthTop = new int[LM_LIP_TOP.length + 2];
        System.arraycopy(LM_LIP_TOP, 0, mouthTop, 0, LM_LIP_TOP.length);
        mouthTop[LM_LIP_TOP.length] = 291;
        mouthTop[LM_LIP_TOP.length + 1] = 61;
        fillPolyAt(pl.gloss, w, h, lm, mouthTop);
        blur(pl.gloss, w, h, Math.max(1, LIP_FEATHER));
        // 眼影：上眼睑 + 向上 0.35×眼高 的带
        fillEyeBand(pl.eye, w, h, lm, LM_EYE_UP_L);
        fillEyeBand(pl.eye, w, h, lm, LM_EYE_UP_R);
        blur(pl.eye, w, h, Math.max(1, Math.round(fw * 0.012f)));
        // 腮红：两颊高斯椭圆
        fillCheek(pl.blush, w, h, lm[LM_CHEEK_L * 2], lm[LM_CHEEK_L * 2 + 1], fw);
        fillCheek(pl.blush, w, h, lm[LM_CHEEK_R * 2], lm[LM_CHEEK_R * 2 + 1], fw);
        // 眉毛
        fillPoly(pl.brow, w, h, lm, LM_BROW_L);
        fillPoly(pl.brow, w, h, lm, LM_BROW_R);
        blur(pl.brow, w, h, Math.max(1, Math.round(fw * 0.008f)));
        // v59：质心（范围缩放的中心）
        float[] cL = centroid(pl.lips, w, h); pl.cxL = cL[0]; pl.cyL = cL[1];
        float[] cE = centroid(pl.eye, w, h);  pl.cxE = cE[0]; pl.cyE = cE[1];
        float[] cB = centroid(pl.blush, w, h);pl.cxB = cB[0]; pl.cyB = cB[1];
        float[] cG = centroid(pl.gloss, w, h);pl.cxG = cG[0]; pl.cyG = cG[1];
        pl.log = "嘴唇 " + lipPx + "px · 眼影/腮红/眉毛 就绪";
        return pl;
    }

    /** 多边形填充（0/255） */
    static void fillPoly(byte[] dst, int w, int h, float[] lm, int[] ids) {
        float[] xs = new float[ids.length];
        float[] ys = new float[ids.length];
        for (int i = 0; i < ids.length; i++) {
            xs[i] = lm[ids[i] * 2];
            ys[i] = lm[ids[i] * 2 + 1];
        }
        fillPolyXY(dst, w, h, xs, ys);
    }

    static void fillPolyAt(byte[] dst, int w, int h, float[] lm, int[] ids) {
        fillPoly(dst, w, h, lm, ids);      // 已经是局部小多边形
    }

    /** 扫描线填充（even-odd），值 255 */
    static void fillPolyXY(byte[] dst, int w, int h, float[] xs, float[] ys) {
        int n = xs.length;
        if (n < 3) return;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            if (ys[i] < minY) minY = ys[i];
            if (ys[i] > maxY) maxY = ys[i];
        }
        int y0 = Math.max(0, (int) Math.floor(minY));
        int y1 = Math.min(h - 1, (int) Math.ceil(maxY));
        float[] nodeX = new float[n];
        for (int y = y0; y <= y1; y++) {
            float sy = y + 0.5f;
            int cnt = 0;
            for (int i = 0; i < n; i++) {
                int j = (i + 1) % n;
                float yi = ys[i], yj = ys[j];
                if ((yi <= sy && yj > sy) || (yj <= sy && yi > sy)) {
                    float t = (sy - yi) / (yj - yi);
                    nodeX[cnt++] = xs[i] + t * (xs[j] - xs[i]);
                }
            }
            if (cnt < 2) continue;
            java.util.Arrays.sort(nodeX, 0, cnt);
            int row = y * w;
            for (int k = 0; k + 1 < cnt; k += 2) {
                int xa = Math.max(0, (int) Math.ceil(nodeX[k] - 0.5f));
                int xb = Math.min(w - 1, (int) Math.floor(nodeX[k + 1] - 0.5f));
                for (int x = xa; x <= xb; x++) dst[row + x] = (byte) 255;
            }
        }
    }

    /** 上眼睑带状遮罩：眼睑点连成曲线上方 0.35×眼高 的窗 */
    static void fillEyeBand(byte[] dst, int w, int h, float[] lm, int[] ids) {
        int n = ids.length;
        float[] xs = new float[n * 2];
        float[] ys = new float[n * 2];
        float yMin = Float.MAX_VALUE, yMax = -Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            float y = lm[ids[i] * 2 + 1];
            if (y < yMin) yMin = y;
            if (y > yMax) yMax = y;
        }
        float eyeH = Math.max(2f, yMax - yMin);
        float band = Math.max(2f, eyeH * EYE_BAND_PCT / 100f);
        for (int i = 0; i < n; i++) {           // 下边界：眼睑点本身
            xs[i] = lm[ids[i] * 2];
            ys[i] = lm[ids[i] * 2 + 1];
        }
        for (int i = 0; i < n; i++) {           // 上边界：反向 + 上移 band
            int k = n - 1 - i;
            xs[n + i] = lm[ids[k] * 2];
            ys[n + i] = lm[ids[k] * 2 + 1] - band;
        }
        fillPolyXY(dst, w, h, xs, ys);
    }

    /** 腮红：颊点下方 0.18×脸宽为心、0.28×脸宽 高斯椭圆 */
    static void fillCheek(byte[] dst, int w, int h, float cx, float cy, float fw) {
        float rx = Math.max(4f, fw * 0.28f);
        float ry = Math.max(4f, fw * 0.22f);
        float ccx = cx;
        float ccy = cy + fw * 0.18f;
        int x0 = Math.max(0, (int) (ccx - rx * 2));
        int x1 = Math.min(w - 1, (int) (ccx + rx * 2));
        int y0 = Math.max(0, (int) (ccy - ry * 2));
        int y1 = Math.min(h - 1, (int) (ccy + ry * 2));
        for (int y = y0; y <= y1; y++) {
            int row = y * w;
            for (int x = x0; x <= x1; x++) {
                float dx = (x + 0.5f - ccx) / rx;
                float dy = (y + 0.5f - ccy) / ry;
                float q = dx * dx + dy * dy;
                if (q >= 1f) continue;
                int v = Math.round((float) Math.exp(-q * 1.3f) * 255f);
                if (v > (dst[row + x] & 0xFF)) dst[row + x] = (byte) Math.min(255, v);
            }
        }
    }

    static void blur(byte[] a, int w, int h, int r) {
        if (r <= 0) return;
        byte[] t = new byte[a.length];
        HdrLook.boxBlurH(a, t, w, h, r);
        HdrLook.boxBlurV(t, a, w, h, r);
    }

    // ==================================================================
    // 应用（LAB：只改 a/b，保留 L 亮度纹理）
    // ==================================================================
    /**
     * @param r/g/b  RGB 平面（原地修改）
     * @param p      9 项化妆参数
     */
    public static void apply(byte[] r, byte[] g, byte[] b, int w, int h, Plan pl, int[] p) {
        if (pl == null || p == null || !isOn(p)) return;
        if (pl.w != w || pl.h != h) return;
        final int n = w * h;
        final int lipS = clamp(p[P_LIP_S], 0, 100);
        final int eyeS = clamp(p[P_EYE_S], 0, 100);
        final int blushS = clamp(p[P_BLUSH_S], 0, 100);
        final int browS = clamp(p[P_BROW_S], 0, 100);
        // v59：范围 → 遮罩缩放（100→1.10 略外扩；60→0.88 收紧；0→0.55 只留中心）
        final float scL = 0.55f + 0.55f * (clamp(p[P_LIP_R], 0, 100) / 100f);
        final float scE = 0.55f + 0.55f * (clamp(p[P_EYE_R], 0, 100) / 100f);
        final float scB = 0.55f + 0.55f * (clamp(p[P_BLUSH_R], 0, 100) / 100f);
        final int gloss = clamp(p[P_LIP_G], 0, 100);
        final float lipC = lipS / 100f;
        final float eyeC = eyeS / 100f * 0.80f;   // v53：0.55→0.80      // 眼影上限较低
        final float blushC = blushS / 100f * 0.70f; // v53：0.45→0.70  // 腮红上限较低
        final float browK = browS / 100f;
        // 目标色度方向（由 UI 色相 → RGB → LAB a/b 方向，归一化到目标 chroma）
        float[] lipAB = new float[2], eyeAB = new float[2], blushAB = new float[2];
        final int li = lipIndex(p[P_LIP_H]);
        hueAB(lipHueAt(li), lipChromaAt(li), lipAB);
        hueAB(p[P_EYE_H], EYE_CHROMA, eyeAB);
        float blushChroma = BLUSH_CHROMA * (0.5f + clamp(p[P_BLUSH_R], 0, 100) / 200f);
        hueAB(p[P_BLUSH_H], blushChroma, blushAB);
        final float[] lab = new float[3];
        final float[] ab = new float[2];
        for (int i = 0; i < n; i++) {
            final int px2 = i % w, py2 = i / w;
            int lipM = sampleScaled(pl.lips, w, h, pl.cxL, pl.cyL, px2, py2, scL);
            int eyeM = sampleScaled(pl.eye, w, h, pl.cxE, pl.cyE, px2, py2, scE);
            int blushM = sampleScaled(pl.blush, w, h, pl.cxB, pl.cyB, px2, py2, scB);
            int browM = pl.brow[i] & 0xFF;
            if ((lipM | eyeM | blushM | browM) == 0) continue;
            int R = r[i] & 0xFF, G = g[i] & 0xFF, B = b[i] & 0xFF;
            rgb2lab(R, G, B, lab);
            float L = lab[0];
            float Ln = L / 100f;
            // 高光/阴影保护：>0.9 / <0.08 减弱混合，避免糊成一片
            float prot = 1f;
            if (Ln > 0.9f) prot = Math.max(0f, (1f - Ln) / 0.1f);
            else if (Ln < 0.08f) prot = Math.max(0f, Ln / 0.08f);
            boolean touched = false;
            if (lipM != 0 && lipC > 0f) {
                float k = MASK_G[lipM] / 255f * lipC * prot;
                ab[0] = lab[1] + (lipAB[0] - lab[1]) * k;
                ab[1] = lab[2] + (lipAB[1] - lab[2]) * k;
                lab[1] = ab[0];
                lab[2] = ab[1];
                // v58：浓艳色号同时压一点亮度 —— 只加色度的话，本来就很亮的嘴唇上
                // 只会变成"珊瑚/橘"，上不出正红。亮度下调量跟色号浓度成正比。
                float chromaNow = lipChromaAt(li);
                L -= ((chromaNow - 20f) / 58f) * 7f * k;
                touched = true;
                if (gloss > 0) {
                    int gm = sampleScaled(pl.gloss, w, h, pl.cxG, pl.cyG, px2, py2, scL);
                    if (gm != 0) {
                        L += GLOSS_MAX * (gloss / 100f) * (gm / 255f) * (lipM / 255f) * prot;
                        touched = true;
                    }
                }
            }
            if (eyeM != 0 && eyeC > 0f) {
                float k = MASK_G[eyeM] / 255f * eyeC * prot;
                lab[1] += (eyeAB[0] - lab[1]) * k;
                lab[2] += (eyeAB[1] - lab[2]) * k;
                touched = true;
            }
            if (blushM != 0 && blushC > 0f) {
                float k = MASK_G[blushM] / 255f * blushC * prot;
                lab[1] += (blushAB[0] - lab[1]) * k;
                lab[2] += (blushAB[1] - lab[2]) * k;
                touched = true;
            }
            if (browM != 0 && browK > 0f) {
                // 眉毛加深：按比例压 L（避免暗部被压成黑块 —— 固定 ΔL 在暗部等于掉几十级 sRGB）
                float f = 1f - BROW_MAX * browK * (browM / 255f) * prot / 100f;
                if (f < 0.5f) f = 0.5f;
                L *= f;
                touched = true;
            }
            if (!touched) continue;
            int[] rgb = lab2rgb(L, lab[1], lab[2]);
            r[i] = (byte) rgb[0];
            g[i] = (byte) rgb[1];
            b[i] = (byte) rgb[2];
        }
    }

    /** UI 色相（HSV 0~360，0=红/120=绿/240=蓝）→ LAB a/b 方向（归一化到 chroma 幅度） */
    static void hueAB(int hue, float chroma, float[] out) {
        float h = (hue % 360 + 360) % 360 / 360f;
        float[] rgb = hsv2rgb(h);
        float[] lab = new float[3];
        rgb2lab(Math.round(rgb[0] * 255f), Math.round(rgb[1] * 255f), Math.round(rgb[2] * 255f), lab);
        float c = (float) Math.hypot(lab[1], lab[2]);
        if (c < 0.001f) {
            out[0] = chroma * 0.9f;
            out[1] = chroma * 0.3f;
            return;
        }
        out[0] = lab[1] / c * chroma;
        out[1] = lab[2] / c * chroma;
    }

    static float[] hsv2rgb(float h) {
        float s = 1f, v = 1f;
        int i = (int) Math.floor(h * 6f);
        float f = h * 6f - i;
        float p = v * (1f - s);
        float q = v * (1f - f * s);
        float t = v * (1f - (1f - f) * s);
        switch (i % 6) {
            case 0: return new float[]{v, t, p};
            case 1: return new float[]{q, v, p};
            case 2: return new float[]{p, v, t};
            case 3: return new float[]{p, q, v};
            case 4: return new float[]{t, p, v};
            default: return new float[]{v, p, q};
        }
    }

    // ---- sRGB <-> CIELAB（D65），仅在妆容遮罩内逐像素用 ----
    static void rgb2lab(int R, int G, int B, float[] out) {
        float rl = srgb2lin(R / 255f), gl = srgb2lin(G / 255f), bl = srgb2lin(B / 255f);
        float X = rl * 0.4124564f + gl * 0.3575761f + bl * 0.1804375f;
        float Y = rl * 0.2126729f + gl * 0.7151522f + bl * 0.0721750f;
        float Z = rl * 0.0193339f + gl * 0.1191920f + bl * 0.9503041f;
        float fx = labF(X / 0.95047f), fy = labF(Y / 1.0f), fz = labF(Z / 1.08883f);
        out[0] = 116f * fy - 16f;
        out[1] = 500f * (fx - fy);
        out[2] = 200f * (fy - fz);
    }

    static int[] lab2rgb(float L, float a, float bb) {
        float fy = (L + 16f) / 116f;
        float fx = fy + a / 500f;
        float fz = fy - bb / 200f;
        float X = 0.95047f * labInvF(fx);
        float Y = 1.0f * labInvF(fy);
        float Z = 1.08883f * labInvF(fz);
        float rl = 3.2404542f * X - 1.5371385f * Y - 0.4985314f * Z;
        float gl = -0.9692660f * X + 1.8760108f * Y + 0.0415560f * Z;
        float bl = 0.0556434f * X - 0.2040259f * Y + 1.0572252f * Z;
        int R = clamp8(Math.round(lin2srgb(rl) * 255f));
        int G = clamp8(Math.round(lin2srgb(gl) * 255f));
        int B = clamp8(Math.round(lin2srgb(bl) * 255f));
        return new int[]{R, G, B};
    }

    static float srgb2lin(float v) {
        return v <= 0.04045f ? v / 12.92f : (float) Math.pow((v + 0.055f) / 1.055f, 2.4);
    }

    static float lin2srgb(float v) {
        if (v <= 0.0031308f) return v * 12.92f;
        return (float) (1.055 * Math.pow(v, 1.0 / 2.4) - 0.055);
    }

    static float labF(float t) {
        return t > 0.008856f ? (float) Math.cbrt(t) : (7.787f * t + 16f / 116f);
    }

    static float labInvF(float t) {
        float t3 = t * t * t;
        return t3 > 0.008856f ? t3 : (t - 16f / 116f) / 7.787f;
    }

    static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    static int clamp8(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
