package com.fish.lumixhdr;

/**
 * HdrMertens —— 「Mertens 曝光融合 + 后处理」的纯 Java 合成内核（v79 起替代旧的
 * 8-bit 金字塔融合 PyramidFusion）。
 *
 * 算法出处：Mertens/Kautz/Van Reeth 2007 "Exposure Fusion"（OpenCV MergeMertens、
 * Enfuse 同族）。本文件按论文独立重写，纯 Java、无 Android/.so 依赖。
 *
 * 为什么换它（2026-11-29 在 P1090621~625 手电筒素材上实测）：
 *   - 旧 8-bit 金字塔 + 手写 TMO：暗部色阶/断层明显；灯盘内部层次被压平；
 *   - 辐射域 TMO：高光能压下去，但灯盘内部 0.8 档的明暗层次会被压成一块白；
 *   - Mertens：逐像素挑"曝光良好"的那帧，灯盘 200~255 的层次原样保留，且颜色
 *     接近相机直出。它的短板（偏暗/发灰/噪点）由后处理尾巴补。
 *
 * 相对原版 Mertens 的两处改动（都是实测出来的）：
 *   ① float32 金字塔 —— 避免 8-bit 量化断层，最后一步才量化并加抖动；
 *   ② 参考帧（0EV）权重 ×refBias(=5) —— 暗部/中调回到相机直出观感，
 *      高光区参考帧本身过曝（权重≈0），仍由暗帧主导，鱼与熊掌兼得。
 *
 * 内存：权重(5×w·h·4B) + 单帧拉普拉斯(4/3·w·h·3·4B) + 单帧权重金字塔 +
 * 融合累加器(4/3·w·h·3·4B) + 输入帧。1600 长边约 150~200MB；设备上若吃紧
 * 可把 FullResMerger.WORK_SIDE 降到 1200（约 80~110MB）。
 */
public final class HdrMertens {

    private HdrMertens() { }

    /**
     * 内核实际生效的 S 曲线默认值。UI 的「S 曲线」滑块默认值必须跟它一致 ——
     * 以前页面写的是 30%，内核其实用的是 17%，滑块拖了也没反应（死参数）。
     */
    public static final float DEFAULT_SCURVE = 0.17f;
    /** 内核实际生效的 USM 默认值（同上，UI 滑块默认值要跟它一致） */
    public static final float DEFAULT_SHARPEN = 0.80f;

    /**
     * 「暗部锚定」滑块（0..1）→ 参考帧权重倍数 refBias。
     *
     * 口径：anchorLow = 0 → refBias = 1（原版 Mertens，画面完全由融合结果决定）；
     * anchorLow = 0.25（默认）→ refBias = 5（= 内核一直以来的默认值，成片不变）；
     * anchorLow = 1 → refBias = 17（画面几乎完全跟着 0EV 基准帧走）。
     */
    public static float refBiasFor(double anchorLow) {
        if (!(anchorLow > 0)) return 1f;
        float t = (float) Math.min(1.0, anchorLow) / 0.25f;
        if (t > 4f) t = 4f;
        return 1f + 4f * t;
    }

    public static final class Params {
        public float refBias = 5.0f;      // 参考帧权重倍数（1=原版 Mertens）
        public int levels = 6;            // 金字塔层数
        public float shoulder = 0.93f;    // 软肩部起点（防后处理把高光推爆）
        public float shadowLift = 1.1f;   // 暗部 toe 抬升
        public float sCurve = DEFAULT_SCURVE;    // 全局 S 曲线
        public float localGain = 0.45f;   // 导向滤波局部对比
        public float localRadiusFrac = 0.012f;
        public float saturation = 1.05f;  // 总饱和度
        public float chromaDenoise = 0.55f;
        public float lumaDenoise = 0.55f;
        public float sharpen = DEFAULT_SHARPEN;  // USM
        /** 运动鬼影抑制（局部 NCC 一致性），保守默认值 */
        public final HdrGhost.Options ghost = new HdrGhost.Options();
        public boolean rotation, strongGhost, needDetailWeights;
        public byte[] motion;
        public void setGhost(int level) {
            ghost.enabled = level > 0;
            strongGhost = level >= 3;
            ghost.t0 = level == 1 ? .48f : strongGhost ? .78f : .60f;
            ghost.t1 = level == 1 ? .15f : strongGhost ? .42f : .25f;
            ghost.floor = level == 1 ? .52f : strongGhost ? .02f : .20f;
        }
    }

    /** UI「HDR 强度」滑块 0~100 → 三个观感参数（页面已去掉滑块，保留供调试）。 */
    public static void setStrength(Params p, int pct) {
        if (pct < 0) pct = 0;
        if (pct > 100) pct = 100;
        float s = pct / 100f;
        p.shadowLift = 0.5f + 1.5f * s;
        p.sCurve = 0.10f + 0.15f * s;
        p.localGain = 0.30f + 0.30f * s;
    }

    public interface Progress {
        void onStep(String msg);
    }

    /** 工作分辨率亮度增益（×256），给全分辨率细节回贴用：
     *  q[i] = clamp(round(L_final * 256 / L_fused), 1..4095)。 */
    public static final class Gain {
        public int w, h;
        public short[] q;
    }

    // ------------------------------------------------------------------ 入口

    public static int[] process(int[][] frames, int refIndex, int w, int h, Params p,
                                Progress cb) {
        return process(frames, refIndex, w, h, p, cb, null);
    }

    /** 8bit 输出（工作分辨率量化一次）。全分辨率输出请用 {@link #processFloat}。 */
    public static int[] process(int[][] frames, int refIndex, int w, int h, Params p,
                                Progress cb, Gain gainOut) {
        FloatResult fr = processFloat(frames, refIndex, w, h, p, cb, gainOut);
        if (fr == null) return frames[0];
        return quantize8(fr.r, fr.g, fr.b, fr.w, fr.h);
    }

    /** 融合结果（float 0..1，不量化） */
    public static final class FloatResult {
        public int w, h;
        public float[] r, g, b;
        Transforms transforms;
        byte[][] confidence;
    }

    /**
     * 融合内核主流程 —— 输出保持 float 精度。
     *
     * 为什么要留 float：以前这里直接量化成 8bit 再交给 Bitmap 放大到全分辨率，
     * 量化台阶会被一起放大（1 LSB → 3~4 像素宽的平台 = 成片里的色带）。
     * 现在一路 float 到最后写像素时才量化。
     */
    public static FloatResult processFloat(int[][] frames, int refIndex, int w, int h, Params p,
                                           Progress cb, Gain gainOut) {
        final int n = frames.length;
        final int levels = Math.max(2, p.levels);
        final int N = w * h;
        if (n < 1 || w < 8 || h < 8) return null;

        Transforms tr = estimateTransforms(frames, refIndex, w, h, cb, p.rotation);
        byte[][] confidence = p.needDetailWeights ? new byte[n][] : null;
        if (cb != null) cb.onStep("对齐完成（" + describeShifts(tr, refIndex) + "）");

        // ---- Pass 1: 原始权重 + 逐像素归一化（v81：在旋转+平移对齐后的图上算权重）
        float[][] W = new float[n][N];
        // 鬼影抑制要用基准帧的亮度图（只留一份）；没开就整段跳过
        float[] refLum = null;
        if (n > 1 && p.ghost != null && p.ghost.enabled) {
            float[] gr = new float[N], gg = new float[N], gb = new float[N];
            warpRgb(frames[refIndex], w, h, tr.t[refIndex][0], tr.t[refIndex][1],
                    tr.rot[refIndex], gr, gg, gb);
            refLum = luma(gr, gg, gb, N);
        }
        for (int k = 0; k < n; k++) {
            float[] r = new float[N], g = new float[N], b = new float[N];
            warpRgb(frames[k], w, h, tr.t[k][0], tr.t[k][1], tr.rot[k], r, g, b);
            rawWeightRgb(r, g, b, w, h, k == refIndex, p.refBias, W[k]);
            if (refLum != null && k != refIndex) {
                // 运动鬼影抑制：这一帧在这个像素上跟基准帧对不上 → 降权。
                // 降权作用在原始权重上，后面的逐像素归一化会把权重和重新拉回 1。
                float[] lum = luma(r, g, b, N);
                float[] f = HdrGhost.factor(refLum, lum, w, h, p.ghost);
                float ratio = HdrGhost.penalizedRatio(f);
                if (p.motion != null && p.motion.length >= N) for (int i=0;i<N;i++)
                    p.motion[i]=(byte)Math.max(p.motion[i]&255, Math.round(255*(1-f[i])));
                if (confidence != null) {
                    confidence[k]=new byte[N];
                    for(int i=0;i<N;i++) confidence[k][i]=(byte)Math.round(255*f[i]);
                }
                if (ratio < 0.5f || p.strongGhost) {
                    float[] wk = W[k];
                    for (int i = 0; i < N; i++) wk[i] *= f[i];
                    if (cb != null) cb.onStep("鬼影抑制 f" + k + "：降权 "
                            + Math.round(ratio * 100f) + "% 区域");
                } else if (cb != null) {
                    // 守门：被判定为「不一致」的面积过大 = 这不是鬼影，是参数不对
                    cb.onStep("鬼影抑制 f" + k + "：一致性过低，整帧不降权");
                }
            }
        }
        if (refLum != null) refLum = null;
        float wmax = 0f;
        for (int k = 0; k < n; k++) for (int i = 0; i < N; i++) if (W[k][i] > wmax) wmax = W[k][i];
        final float tiny = Math.max(wmax * 1e-6f, 1e-30f);
        float invN = 1f / n;
        for (int i = 0; i < N; i++) {
            float sum = 0f;
            for (int k = 0; k < n; k++) sum += W[k][i];
            if (sum > tiny) {
                float inv = 1f / sum;
                for (int k = 0; k < n; k++) W[k][i] *= inv;
            } else {
                for (int k = 0; k < n; k++) W[k][i] = invN;   // 全过曝/全黑 → 均分
            }
        }
        // v0.7 边缘参考锁定：工作分辨率下，强边缘附近 ±2px 只取参考帧。
        // 非参考帧哪怕只错 1px，也会在边缘旁边留下一条平行明暗鬼影；所以锁的是
        // “膨胀后的边缘带”，不是单像素边缘。
        try {
            int[] ref = frames[refIndex];
            boolean[] edge = new boolean[N];
            for (int y = 1; y < h - 1; y++) {
                int row = y * w;
                for (int x = 1; x < w - 1; x++) {
                    int pi = row + x;
                    int c = ref[pi];
                    float l = (((c >> 16) & 0xFF) * 0.299f + ((c >> 8) & 0xFF) * 0.587f
                            + (c & 0xFF) * 0.114f) / 255f;
                    if (l < 0.03f || l > 0.93f) continue;
                    int cl = ref[pi - 1], cr = ref[pi + 1], cu = ref[pi - w], cd = ref[pi + w];
                    float ll = (((cl >> 16) & 0xFF) * 0.299f + ((cl >> 8) & 0xFF) * 0.587f + (cl & 0xFF) * 0.114f) / 255f;
                    float lr = (((cr >> 16) & 0xFF) * 0.299f + ((cr >> 8) & 0xFF) * 0.587f + (cr & 0xFF) * 0.114f) / 255f;
                    float lu = (((cu >> 16) & 0xFF) * 0.299f + ((cu >> 8) & 0xFF) * 0.587f + (cu & 0xFF) * 0.114f) / 255f;
                    float ld = (((cd >> 16) & 0xFF) * 0.299f + ((cd >> 8) & 0xFF) * 0.587f + (cd & 0xFF) * 0.114f) / 255f;
                    if (Math.max(Math.abs(lr - ll), Math.abs(ld - lu)) > 0.045f) edge[pi] = true;
                }
            }
            // 水平膨胀 2px
            boolean[] tmp = new boolean[N];
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    boolean v = false;
                    for (int d = -2; d <= 2 && !v; d++) {
                        int xx = x + d;
                        if (xx >= 0 && xx < w && edge[row + xx]) v = true;
                    }
                    tmp[row + x] = v;
                }
            }
            // 垂直膨胀 2px，然后锁定权重
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    boolean v = false;
                    for (int d = -2; d <= 2 && !v; d++) {
                        int yy = y + d;
                        if (yy >= 0 && yy < h && tmp[yy * w + x]) v = true;
                    }
                    if (!v) continue;
                    int pi = row + x;
                    for (int k = 0; k < n; k++) W[k][pi] = (k == refIndex) ? 1f : 0f;
                }
            }
            if (cb != null) cb.onStep("边缘参考锁定完成（含 2px 膨胀）");
        } catch (Throwable ignored) { }
        if (cb != null) cb.onStep("权重图完成");

        // ---- 累加器（拉普拉斯金字塔各层）
        int[] lw = new int[levels], lh = new int[levels];
        int tw = w, th = h;
        for (int l = 0; l < levels; l++) { lw[l] = tw; lh[l] = th; tw = (tw + 1) / 2; th = (th + 1) / 2; }
        float[][] fR = new float[levels][], fG = new float[levels][], fB = new float[levels][];
        for (int l = 0; l < levels; l++) {
            fR[l] = new float[lw[l] * lh[l]];
            fG[l] = new float[lw[l] * lh[l]];
            fB[l] = new float[lw[l] * lh[l]];
        }

        // ---- Pass 2: 逐帧金字塔 + 加权融合（单帧驻留，控内存）
        for (int k = 0; k < n; k++) {
            float[] r = new float[N], g = new float[N], b = new float[N];
            warpRgb(frames[k], w, h, tr.t[k][0], tr.t[k][1], tr.rot[k], r, g, b);
            float[][] lpR = laplacianPyr(r, w, h, levels);
            float[][] lpG = laplacianPyr(g, w, h, levels);
            float[][] lpB = laplacianPyr(b, w, h, levels);
            float[][] wp = gaussianPyr(W[k], w, h, levels);
            for (int l = 0; l < levels; l++) {
                float[] a = fR[l], c = fG[l], d = fB[l], wl = wp[l];
                float[] xr = lpR[l], xg = lpG[l], xb = lpB[l];
                int m = a.length;
                for (int i = 0; i < m; i++) {
                    float ww = wl[i];
                    a[i] += ww * xr[i];
                    c[i] += ww * xg[i];
                    d[i] += ww * xb[i];
                }
            }
            W[k] = null;
            if (cb != null) cb.onStep("曝光融合 " + (k + 1) + "/" + n);
        }

        // ---- 重建
        float[] rr = fR[levels - 1], rg = fG[levels - 1], rb = fB[levels - 1];
        for (int l = levels - 2; l >= 0; l--) {
            rr = add(pyrUp(rr, lw[l + 1], lh[l + 1], lw[l], lh[l]), fR[l]);
            rg = add(pyrUp(rg, lw[l + 1], lh[l + 1], lw[l], lh[l]), fG[l]);
            rb = add(pyrUp(rb, lw[l + 1], lh[l + 1], lw[l], lh[l]), fB[l]);
        }
        if (cb != null) cb.onStep("金字塔重建完成");

        tailF(rr, rg, rb, w, h, p, cb, gainOut);

        FloatResult fr = new FloatResult();
        fr.w = w;
        fr.h = h;
        fr.transforms = tr; fr.confidence = confidence;
        fr.r = rr;
        fr.g = rg;
        fr.b = rb;
        return fr;
    }

    /** 每帧对齐参数：平移(dy,dx) + 绕中心旋转 rot（弧度）。v81：增加旋转补偿。 */
    static final class Transforms {
        float[][] t = new float[1][2];
        float[] rot = new float[1];
    }

    static String describeShifts(Transforms tr, int ref) {
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < tr.t.length; k++) {
            if (k == ref) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(String.format(java.util.Locale.US, "f%d(%.2f,%.2f,%+.3f°)",
                    k, tr.t[k][0], tr.t[k][1], Math.toDegrees(tr.rot[k])));
        }
        return sb.length() == 0 ? "单帧" : sb.toString();
    }

    // ------------------------------------------------------------------ 帧预处理

    /** 双线性采样：dest(x,y) = src(R*(x-c)+c+(dx,dy))。 */
    static void warpRgb(int[] argb, int w, int h, float dy, float dx, float rot,
                        float[] r, float[] g, float[] b) {
        final float cx = (w - 1) * 0.5f, cy = (h - 1) * 0.5f;
        final float c = (float) Math.cos(rot), s = (float) Math.sin(rot);
        for (int y = 0; y < h; y++) {
            int row = y * w;
            float oy = y - cy;
            for (int x = 0; x < w; x++) {
                float ox = x - cx;
                float sx = c * ox - s * oy + cx + dx;
                float sy = s * ox + c * oy + cy + dy;
                int x0 = (int) Math.floor(sx), y0 = (int) Math.floor(sy);
                float wx = sx - x0, wy = sy - y0;
                int cx0 = clampI(x0, w), cx1 = clampI(x0 + 1, w);
                int cy0 = clampI(y0, h), cy1 = clampI(y0 + 1, h);
                int c00 = argb[cy0 * w + cx0];
                int c10 = argb[cy0 * w + cx1];
                int c01 = argb[cy1 * w + cx0];
                int c11 = argb[cy1 * w + cx1];
                float w00 = (1 - wx) * (1 - wy), w10 = wx * (1 - wy);
                float w01 = (1 - wx) * wy, w11 = wx * wy;
                r[row + x] = (((c00 >> 16) & 0xFF) * w00 + ((c10 >> 16) & 0xFF) * w10
                        + ((c01 >> 16) & 0xFF) * w01 + ((c11 >> 16) & 0xFF) * w11) / 255f;
                g[row + x] = (((c00 >> 8) & 0xFF) * w00 + ((c10 >> 8) & 0xFF) * w10
                        + ((c01 >> 8) & 0xFF) * w01 + ((c11 >> 8) & 0xFF) * w11) / 255f;
                b[row + x] = ((c00 & 0xFF) * w00 + (c10 & 0xFF) * w10
                        + (c01 & 0xFF) * w01 + (c11 & 0xFF) * w11) / 255f;
            }
        }
    }

    static int clampI(int v, int n) {
        return v < 0 ? 0 : (v >= n ? n - 1 : v);
    }

    /** 亮度（Rec.709 系数，0..1）—— 鬼影一致性判定用 */
    static float[] luma(float[] r, float[] g, float[] b, int N) {
        float[] y = new float[N];
        for (int i = 0; i < N; i++) {
            y[i] = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i];
        }
        return y;
    }

    /** v81：基于对齐后 RGB 的 Mertens 权重（对比度 × 饱和度 × 良好曝光度）。 */
    static void rawWeightRgb(float[] r, float[] g, float[] b, int w, int h, boolean isRef,
                             float refBias, float[] wt) {
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int up = (y > 0 ? y - 1 : y) * w;
            int dn = (y < h - 1 ? y + 1 : y) * w;
            for (int x = 0; x < w; x++) {
                int i = row + x;
                int xm = x > 0 ? x - 1 : x;
                int xp = x < w - 1 ? x + 1 : x;
                float fr = r[i], fg = g[i], fb = b[i];
                float lum = 0.2126f * fr + 0.7152f * fg + 0.0722f * fb;
                float lL = 0.2126f * r[row + xm] + 0.7152f * g[row + xm] + 0.0722f * b[row + xm];
                float lR = 0.2126f * r[row + xp] + 0.7152f * g[row + xp] + 0.0722f * b[row + xp];
                float lU = 0.2126f * r[up + x] + 0.7152f * g[up + x] + 0.0722f * b[up + x];
                float lD = 0.2126f * r[dn + x] + 0.7152f * g[dn + x] + 0.0722f * b[dn + x];
                float lap = Math.abs(4f * lum - lL - lR - lU - lD);
                float mean = (fr + fg + fb) / 3f;
                float sat = (float) Math.sqrt(((fr - mean) * (fr - mean) + (fg - mean) * (fg - mean)
                        + (fb - mean) * (fb - mean)) / 3f);
                float dl = (lum - 0.5f) / 0.22f;
                float well = (float) Math.exp(-0.5f * dl * dl);
                float Wv = (lap + 1e-4f) * (sat + 1e-4f) * (well + 1e-4f);
                if (isRef) Wv *= refBias;
                wt[i] = Wv;
            }
        }
    }

    /** Mertens 权重（未归一化）：对比度 × 饱和度 × 良好曝光度。 */
    static void rawWeight(int[] argb, int w, int h, int dy, int dx, boolean isRef,
                          float refBias, float[] wt) {
        for (int y = 0; y < h; y++) {
            int sy = y + dy;
            if (sy < 0) sy = 0; else if (sy >= h) sy = h - 1;
            for (int x = 0; x < w; x++) {
                int sx = x + dx;
                if (sx < 0) sx = 0; else if (sx >= w) sx = w - 1;
                int c = argb[sy * w + sx];
                float fr = ((c >> 16) & 0xFF) / 255f;
                float fg = ((c >> 8) & 0xFF) / 255f;
                float fb = (c & 0xFF) / 255f;
                float lum = 0.2126f * fr + 0.7152f * fg + 0.0722f * fb;
                float lap = 0;
                float lL = srcLum(argb, w, h, sx - 1, sy), lR = srcLum(argb, w, h, sx + 1, sy);
                float lU = srcLum(argb, w, h, sx, sy - 1), lD = srcLum(argb, w, h, sx, sy + 1);
                lap = Math.abs(4f * lum - lL - lR - lU - lD);
                float mean = (fr + fg + fb) / 3f;
                float sat = (float) Math.sqrt(((fr - mean) * (fr - mean) + (fg - mean) * (fg - mean)
                        + (fb - mean) * (fb - mean)) / 3f);
                float dl = (lum - 0.5f) / 0.22f;
                float well = (float) Math.exp(-0.5f * dl * dl);
                float Wv = (lap + 1e-4f) * (sat + 1e-4f) * (well + 1e-4f);
                if (isRef) Wv *= refBias;
                wt[y * w + x] = Wv;
            }
        }
    }

    static float srcLum(int[] argb, int w, int h, int x, int y) {
        if (x < 0) x = 0; else if (x >= w) x = w - 1;
        if (y < 0) y = 0; else if (y >= h) y = h - 1;
        int c = argb[y * w + x];
        return (0.2126f * ((c >> 16) & 0xFF) + 0.7152f * ((c >> 8) & 0xFF) + 0.0722f * (c & 0xFF)) / 255f;
    }

    // ------------------------------------------------------------------ 金字塔

    static final float[] KERN = {1f / 16, 4f / 16, 6f / 16, 4f / 16, 1f / 16};

    static int reflect(int v, int n) {
        if (n <= 1) return 0;
        while (v < 0 || v >= n) {
            if (v < 0) v = -v - 1;
            if (v >= n) v = 2 * n - v - 1;
        }
        return v;
    }

    static float[] gauss5(float[] src, int w, int h) {
        float[] tmp = new float[w * h];
        float[] out = new float[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float s = 0;
                for (int t = -2; t <= 2; t++) {
                    s += KERN[t + 2] * src[row + reflect(x + t, w)];
                }
                tmp[row + x] = s;
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float s = 0;
                for (int t = -2; t <= 2; t++) {
                    s += KERN[t + 2] * tmp[reflect(y + t, h) * w + x];
                }
                out[y * w + x] = s;
            }
        }
        return out;
    }

    static float[][] gaussianPyr(float[] src, int w, int h, int levels) {
        float[][] pyr = new float[levels][];
        pyr[0] = src;
        int cw = w, ch = h;
        for (int l = 1; l < levels; l++) {
            float[] bl = gauss5(pyr[l - 1], cw, ch);
            int nw = (cw + 1) / 2, nh = (ch + 1) / 2;
            float[] o = new float[nw * nh];
            for (int y = 0; y < nh; y++) {
                int sy = Math.min(y * 2, ch - 1);
                for (int x = 0; x < nw; x++) {
                    int sx = Math.min(x * 2, cw - 1);
                    o[y * nw + x] = bl[sy * cw + sx];
                }
            }
            pyr[l] = o;
            cw = nw; ch = nh;
        }
        return pyr;
    }

    static float[][] laplacianPyr(float[] src, int w, int h, int levels) {
        float[][] gp = gaussianPyr(src, w, h, levels);
        float[][] lp = new float[levels][];
        int cw = w, ch = h;
        for (int l = 0; l < levels - 1; l++) {
            int nw = (cw + 1) / 2, nh = (ch + 1) / 2;
            float[] up = pyrUp(gp[l + 1], nw, nh, cw, ch);
            float[] lap = new float[cw * ch];
            for (int i = 0; i < lap.length; i++) lap[i] = gp[l][i] - up[i];
            lp[l] = lap;
            cw = nw; ch = nh;
        }
        lp[levels - 1] = gp[levels - 1];
        return lp;
    }

    /** 双线性上采样到精确目标尺寸（与 5-tap 高斯下采样配对，重建精确）。 */
    static float[] pyrUp(float[] src, int sw, int sh, int dw, int dh) {
        float[] out = new float[dw * dh];
        for (int y = 0; y < dh; y++) {
            float fy = (dh <= 1 || sh <= 1) ? 0f : (y * (sh - 1f)) / (dh - 1f);
            int y0 = (int) fy;
            if (y0 >= sh - 1) y0 = Math.max(0, sh - 2);
            int y1 = Math.min(sh - 1, y0 + 1);
            float wy = fy - y0;
            int row = y * dw;
            for (int x = 0; x < dw; x++) {
                float fx = (dw <= 1 || sw <= 1) ? 0f : (x * (sw - 1f)) / (dw - 1f);
                int x0 = (int) fx;
                if (x0 >= sw - 1) x0 = Math.max(0, sw - 2);
                int x1 = Math.min(sw - 1, x0 + 1);
                float wx = fx - x0;
                float a = src[y0 * sw + x0], b = src[y0 * sw + x1];
                float c = src[y1 * sw + x0], d = src[y1 * sw + x1];
                float top = a * (1 - wx) + b * wx;
                float bot = c * (1 - wx) + d * wx;
                out[row + x] = top * (1 - wy) + bot * wy;
            }
        }
        return out;
    }

    static float[] add(float[] a, float[] b) {
        float[] o = new float[a.length];
        for (int i = 0; i < o.length; i++) o[i] = a[i] + b[i];
        return o;
    }

    // ------------------------------------------------------------------ 后处理尾巴

    static void tailF(float[] r, float[] g, float[] b, int w, int h, Params p,
                      Progress cb, Gain gainOut) {
        final int N = w * h;
        // 0) clamp + 记录融合后亮度（算 detail 回贴增益用）
        float[] yFused = new float[N];
        for (int i = 0; i < N; i++) {
            r[i] = clamp01(r[i]); g[i] = clamp01(g[i]); b[i] = clamp01(b[i]);
            yFused[i] = Math.max(0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i], 1e-6f);
        }
        // 1) 软肩部
        float knee = p.shoulder;
        if (knee > 0 && knee < 1) {
            float span = 1f - knee;
            for (int i = 0; i < N; i++) {
                float Y = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i];
                if (Y <= knee) continue;
                float Y2 = knee + span * (float) (1 - Math.exp(-(Y - knee) / span));
                float s = Y2 / Y;
                r[i] *= s; g[i] *= s; b[i] *= s;
            }
        }
        // 2) 暗部 toe 抬升
        if (p.shadowLift > 0) {
            for (int i = 0; i < N; i++) {
                float Y = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i];
                if (Y <= 1e-6f) continue;
                float t = 1f - (Y > 1 ? 1f : Y);
                float Y2 = Y * (1f + p.shadowLift * t * t * t);
                float s = Y2 / Y;
                r[i] *= s; g[i] *= s; b[i] *= s;
            }
        }
        // 3) 局部对比（导向滤波）
        if (p.localGain > 0) {
            float[] Y = new float[N];
            for (int i = 0; i < N; i++) Y[i] = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i];
            int rad = Math.max(2, Math.round(p.localRadiusFrac * Math.max(w, h)));
            float[] base = guidedFilter(Y, w, h, rad, 0.02f);
            for (int i = 0; i < N; i++) {
                float det = Y[i] - base[i];
                float Y2 = Math.max(0f, base[i] + det * (1f + p.localGain));
                float s = Y[i] > 1e-6f ? Y2 / Y[i] : 1f;
                r[i] *= s; g[i] *= s; b[i] *= s;
            }
        }
        // 4) S 曲线
        if (p.sCurve > 0) {
            for (int i = 0; i < N; i++) {
                float Y = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i];
                float t = 2 * Y - 1;
                float Y2 = Math.max(0f, Y + p.sCurve * (Y - 0.5f) * (1 - t * t));
                float s = Y > 1e-6f ? Y2 / Y : 1f;
                r[i] *= s; g[i] *= s; b[i] *= s;
            }
        }
        // 5) 饱和度
        if (p.saturation != 1f) {
            for (int i = 0; i < N; i++) {
                float Y = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i];
                r[i] = Y + (r[i] - Y) * p.saturation;
                g[i] = Y + (g[i] - Y) * p.saturation;
                b[i] = Y + (b[i] - Y) * p.saturation;
            }
        }
        clamp3(r, g, b, N);
        // 6) 色度降噪（Cb/Cr 小半径盒式模糊）
        if (p.chromaDenoise > 0) {
            float[] ccb = new float[N], cr = new float[N];
            for (int i = 0; i < N; i++) {
                float Y = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i];
                ccb[i] = (b[i] - Y) * 0.564f + 0.5f;
                cr[i] = (r[i] - Y) * 0.713f + 0.5f;
            }
            float[] cb2 = boxBlur(boxBlur(ccb, w, h, 2), w, h, 2);
            float[] cr2 = boxBlur(boxBlur(cr, w, h, 2), w, h, 2);
            for (int i = 0; i < N; i++) {
                float ncb = ccb[i] + (cb2[i] - ccb[i]) * p.chromaDenoise;
                float ncr = cr[i] + (cr2[i] - cr[i]) * p.chromaDenoise;
                float Y = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i];
                float bb = Y + (ncb - 0.5f) / 0.564f;
                float rr = Y + (ncr - 0.5f) / 0.713f;
                float gg = (Y - 0.2126f * rr - 0.0722f * bb) / 0.7152f;
                r[i] = rr; g[i] = gg; b[i] = bb;
            }
            clamp3(r, g, b, N);
        }
        // 7) 暗部亮度降噪（导向滤波，按暗部加权）
        if (p.lumaDenoise > 0) {
            float[] Y = new float[N];
            for (int i = 0; i < N; i++) Y[i] = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i];
            int rad = Math.max(2, Math.round(0.004f * Math.max(w, h)));
            float[] base = guidedFilter(Y, w, h, rad, 0.012f);
            for (int i = 0; i < N; i++) {
                float m = (0.45f - Y[i]) / 0.45f;
                if (m < 0) m = 0; else if (m > 1) m = 1;
                m *= p.lumaDenoise;
                float Y2 = Y[i] + (base[i] - Y[i]) * m;
                float s = Y[i] > 1e-6f ? Y2 / Y[i] : 1f;
                r[i] *= s; g[i] *= s; b[i] *= s;
            }
            clamp3(r, g, b, N);
        }
        // 8) USM
        if (p.sharpen > 0) {
            float[] Y = new float[N];
            for (int i = 0; i < N; i++) Y[i] = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i];
            float[] blur = gaussBlur(Y, w, h, 1.2f);
            for (int i = 0; i < N; i++) {
                float Y2 = Y[i] + p.sharpen * (Y[i] - blur[i]);
                if (Y2 < 0) Y2 = 0; else if (Y2 > 1) Y2 = 1;
                float s = Y[i] > 1e-6f ? Y2 / Y[i] : 1f;
                r[i] *= s; g[i] *= s; b[i] *= s;
            }
        }
        clamp3(r, g, b, N);
        if (cb != null) cb.onStep("局部色调映射完成");

        // 9) 细节回贴增益（全分辨率用）
        if (gainOut != null) {
            short[] q = new short[N];
            for (int i = 0; i < N; i++) {
                float Yf = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i];
                int v = Math.round(Yf * 256f / yFused[i]);
                q[i] = (short) (v < 1 ? 1 : (v > 4095 ? 4095 : v));
            }
            gainOut.w = w;
            gainOut.h = h;
            gainOut.q = q;
        }

        // 10) 量化留给调用方：这里保持 float（0..1）精度，
        //     全分辨率输出会在最后写 8bit 像素时才量化一次（见 FullResMerger.addDetail）。
        //     以前是在工作分辨率就量化成 8bit 再放大 —— 1 LSB 的台阶被放大成
        //     3~4 像素宽的平台，成片的天空/墙面/皮肤上就是色带。
    }

    /**
     * 8bit 量化 + 位置哈希抖动。
     *
     * 抖动幅度 ±0.5 LSB：跟四舍五入的误差叠加后，量化误差是 ±1 LSB 的三角分布，
     * 且与信号无关 —— 台阶被打散成噪声而不是变成更大的台阶。
     * 同一像素三个通道用同一个抖动值 = 只抖亮度，不引入彩噪。
     */
    static int[] quantize8(float[] r, float[] g, float[] b, int w, int h) {
        final int N = w * h;
        int[] out = new int[N];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int i = row + x;
                float d = HdrUpscale.noise(x, y) - 0.5f;
                int rr = HdrUpscale.quantize(r[i] * 255f, d);
                int gg = HdrUpscale.quantize(g[i] * 255f, d);
                int bb = HdrUpscale.quantize(b[i] * 255f, d);
                out[i] = 0xFF000000 | (rr << 16) | (gg << 8) | bb;
            }
        }
        return out;
    }

    static void clamp3(float[] r, float[] g, float[] b, int N) {
        for (int i = 0; i < N; i++) {
            r[i] = clamp01(r[i]); g[i] = clamp01(g[i]); b[i] = clamp01(b[i]);
        }
    }

    static float clamp01(float v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }

    static int to8(float v) {
        int i = (int) (v * 255f + 0.5f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    // ------------------------------------------------------------------ 对齐（梯度归一化 + 多尺度 NCC）

    /**
     * v81：旋转补偿开关。实测（P1090626/621 两组）在 1600 工作分辨率上，
     * 旋转角度估计不稳定（±0.1° 量级，个别帧符号反了），开启后融合高频残差反而变差
     * （相机场景 47.6→65.7，手电筒场景 69.3→74.7）。所以默认关闭：
     * 目前只做「亚像素平移 + 双线性采样」，已把高频残差比旧整数对齐降 41%/23%。
     * 代码保留，等有更稳的角度估计（相位相关 log-polar / ECC）再打开。
     */
    static final boolean ROTATION_ENABLED = false;

    static final int[][] SHIFT_RADIUS = {{6, 4, 4, 4}};

    static Transforms estimateTransforms(int[][] frames, int refIndex, int w, int h, Progress cb) {
        return estimateTransforms(frames,refIndex,w,h,cb,ROTATION_ENABLED);
    }

    private static Transforms estimateTransforms(int[][] frames, int refIndex, int w, int h, Progress cb, boolean rotation) {
        final int n = frames.length;
        Transforms out = new Transforms();
        out.t = new float[n][2];
        out.rot = new float[n];
        if (n <= 1) return out;

        float[][][] feat = new float[n][4][];
        for (int k = 0; k < n; k++) {
            float[] g = gray(w, h, frames[k]);
            for (int l = 0; l < 3; l++) {
                int f = 1 << (3 - l);           // 8,4,2
                feat[k][l] = gradFeature(downsample(g, w, h, f), w / f, h / f);
            }
            feat[k][3] = gradFeature(g, w, h);
        }
        final int[] radius = SHIFT_RADIUS[0];
        for (int k = 0; k < n; k++) {
            if (k == refIndex) continue;
            int dy = 0, dx = 0;
            for (int l = 0; l < 4; l++) {
                int f = 1 << (3 - l);
                int fw = w / f, fh = h / f;
                if (fw < 40 || fh < 40) { dy *= 2; dx *= 2; continue; }
                int cy = Math.round((float) dy / f), cx = Math.round((float) dx / f);
                int rad = radius[l];
                int bestY = cy, bestX = cx;
                float best = -2f;
                for (int oy = -rad; oy <= rad; oy++) {
                    for (int ox = -rad; ox <= rad; ox++) {
                        float c = ncc(feat[refIndex][l], feat[k][l], fw, fh, cy + oy, cx + ox);
                        if (c > best || (c == best && oy * oy + ox * ox < (bestY - cy) * (bestY - cy) + (bestX - cx) * (bestX - cx))) {
                            best = c; bestY = cy + oy; bestX = cx + ox;
                        }
                    }
                }
                // 低纹理或整片剪白时，保留上一层可信位置，不要选搜索窗左上角。
                if (best < 0.08f) continue;
                dy = bestY * f;
                dx = bestX * f;
            }
            // ---- 亚像素精修（对全分辨率 NCC 3x3 峰值做抛物线拟合，±0.5px）
            float fdy = dy, fdx = dx;
            try {
                float c0 = ncc(feat[refIndex][3], feat[k][3], w, h, dy, dx);
                float cyM = ncc(feat[refIndex][3], feat[k][3], w, h, dy - 1, dx);
                float cyP = ncc(feat[refIndex][3], feat[k][3], w, h, dy + 1, dx);
                float cxM = ncc(feat[refIndex][3], feat[k][3], w, h, dy, dx - 1);
                float cxP = ncc(feat[refIndex][3], feat[k][3], w, h, dy, dx + 1);
                if (c0 >= 0.08f && cyM > -1.9f && cyP > -1.9f && cxM > -1.9f && cxP > -1.9f) {
                    float denY = cyM - 2f * c0 + cyP;
                    if (denY < -1e-6f) {
                        float t = 0.5f * (cyM - cyP) / denY;
                        fdy = dy + Math.max(-0.5f, Math.min(0.5f, t));
                    }
                    float denX = cxM - 2f * c0 + cxP;
                    if (denX < -1e-6f) {
                        float t = 0.5f * (cxM - cxP) / denX;
                        fdx = dx + Math.max(-0.5f, Math.min(0.5f, t));
                    }
                }
            } catch (Throwable ignored) { }
            out.t[k][0] = fdy;
            out.t[k][1] = fdx;

            // ---- v81：旋转补偿（默认关闭，见 ROTATION_ENABLED 注释）。相机手持每帧有约
            //   0.1~0.3° 的滚转；实测角度估计不稳，故当前只用亚像素平移。
            float bestTh = 0f;
            if (rotation && w>=320 && h>=320) try {
                final int f = 2;
                int fw = w / f, fh = h / f;
                float[] a = feat[refIndex][2], bf = feat[k][2];
                int cy = Math.round(fdy / f), cx = Math.round(fdx / f);
                float bestC = -2f;
                float step = (float) Math.toRadians(0.02);
                float lim = (float) Math.toRadians(0.5);
                for (float th = -lim; th <= lim + 1e-9f; th += step) {
                    for (int oy = -2; oy <= 2; oy += 2) {
                        for (int ox = -2; ox <= 2; ox += 2) {
                            float c = nccRot(a, bf, fw, fh, cy + oy, cx + ox, th);
                            if (c > bestC) { bestC = c; bestTh = th; }
                        }
                    }
                }
                float lo = bestTh - (float) Math.toRadians(0.03);
                float hi = bestTh + (float) Math.toRadians(0.03);
                float fstep = (float) Math.toRadians(0.005);
                for (float th = lo; th <= hi + 1e-9f; th += fstep) {
                    for (int oy = -2; oy <= 2; oy += 2) {
                        for (int ox = -2; ox <= 2; ox += 2) {
                            float c = nccRot(a, bf, fw, fh, cy + oy, cx + ox, th);
                            if (c > bestC) { bestC = c; bestTh = th; }
                        }
                    }
                }
                // 守门：角度太大 / NCC 太差 / 相对不旋转没有提升 → 回退纯平移
                float c0rot = nccRot(a, bf, fw, fh, cy, cx, 0f);
                if (bestC < 0.45f || Math.abs(bestTh) > Math.toRadians(0.48)
                        || bestC <= c0rot + 0.015f) {
                    bestTh = 0f;
                } else {
                    // 旋转后在全分辨率上做一次亚像素平移（3x3 NCC + 抛物线）
                    float[] fa = feat[refIndex][3], fb = feat[k][3];
                    int ty = Math.round(fdy), tx = Math.round(fdx);
                    float bC = -2f;
                    int bY = ty, bX = tx;
                    float[][] grid = new float[3][3];
                    for (int oy = -1; oy <= 1; oy++) {
                        for (int ox = -1; ox <= 1; ox++) {
                            float c = nccRot(fa, fb, w, h, ty + oy, tx + ox, bestTh);
                            grid[oy + 1][ox + 1] = c;
                            if (c > bC) { bC = c; bY = ty + oy; bX = tx + ox; }
                        }
                    }
                    float sdy = bY, sdx = bX;
                    float cc = grid[1][1];
                    if (cc > -1.9f) {
                        float dyM = grid[0][1], dyP = grid[2][1];
                        float dxM = grid[1][0], dxP = grid[1][2];
                        if (dyM > -1.9f && dyP > -1.9f) {
                            float den = dyM - 2f * cc + dyP;
                            if (den < -1e-6f) {
                                float t = 0.5f * (dyM - dyP) / den;
                                sdy = bY + Math.max(-0.5f, Math.min(0.5f, t));
                            }
                        }
                        if (dxM > -1.9f && dxP > -1.9f) {
                            float den = dxM - 2f * cc + dxP;
                            if (den < -1e-6f) {
                                float t = 0.5f * (dxM - dxP) / den;
                                sdx = bX + Math.max(-0.5f, Math.min(0.5f, t));
                            }
                        }
                    }
                    out.t[k][0] = sdy;
                    out.t[k][1] = sdx;
                }
            } catch (Throwable ignored) {
                bestTh = 0f;
            }
            // 只有全分辨率复核也优于纯平移时才使用旋转。
            if (bestTh != 0f) {
                float[] a = feat[refIndex][3], b = feat[k][3];
                float initial = nccRot(a,b,w,h,Math.round(fdy),Math.round(fdx),0f);
                float candidate = nccRot(a,b,w,h,Math.round(out.t[k][0]),Math.round(out.t[k][1]),bestTh);
                if(candidate < initial + .01f) { bestTh=0; out.t[k][0]=fdy; out.t[k][1]=fdx; }
            }
            out.rot[k] = bestTh;
        }
        return out;
    }

    static float[] gray(int w, int h, int[] argb) {
        float[] g = new float[w * h];
        for (int i = 0; i < g.length; i++) {
            int c = argb[i];
            g[i] = ((299 * ((c >> 16) & 0xFF) + 587 * ((c >> 8) & 0xFF) + 114 * (c & 0xFF)) / 1000) / 255f;
        }
        return g;
    }

    static float[] downsample(float[] src, int w, int h, int f) {
        if (f == 1) return src;
        int nw = Math.max(1, w / f), nh = Math.max(1, h / f);
        float[] out = new float[nw * nh];
        for (int y = 0; y < nh; y++) {
            for (int x = 0; x < nw; x++) {
                float s = 0f;
                int cnt = 0;
                for (int dy = 0; dy < f; dy++) {
                    int sy = y * f + dy;
                    if (sy >= h) break;
                    for (int dx = 0; dx < f; dx++) {
                        int sx = x * f + dx;
                        if (sx >= w) break;
                        s += src[sy * w + sx];
                        cnt++;
                    }
                }
                out[y * nw + x] = cnt > 0 ? s / cnt : 0f;
            }
        }
        return out;
    }

    static float[] gradFeature(float[] g, int w, int h) {
        float[] mag = new float[w * h];
        for (int y = 1; y < h - 1; y++) {
            for (int x = 1; x < w - 1; x++) {
                int i = y * w + x;
                float gx = (g[i + 1] - g[i - 1]) * 0.5f;
                float gy = (g[i + w] - g[i - w]) * 0.5f;
                mag[i] = (float) Math.sqrt(gx * gx + gy * gy);
            }
        }
        int r = Math.max(3, Math.min(w, h) / 128);
        float[] loc = boxBlur(mag, w, h, r);
        float[] f = new float[w * h];
        for (int i = 0; i < f.length; i++) {
            float v = mag[i] / (loc[i] + 1e-5f);
            f[i] = v > 6f ? 6f : v;
        }
        return f;
    }

    /** NCC（v81：自适应重叠区 + 隔点采样，控成本）。 */
    static float ncc(float[] a, float[] b, int w, int h, int dy, int dx) {
        return ncc(a, b, w, h, dy, dx, 2);
    }

    static float ncc(float[] a, float[] b, int w, int h, int dy, int dx, int step) {
        // v81：按位移自适应取重叠区 —— 之前固定 [m,h-m) 再 +dy，位移一大（>m）就整片越界，
        // 全分辨率那层一直返回 -2，等于只在 1/2 分辨率对齐（2px 量化），这就是虚影的根源。
        int m = 8;
        int y0 = Math.max(m, m - dy);
        int y1 = Math.min(h - m, h - m - dy);
        int x0 = Math.max(m, m - dx);
        int x1 = Math.min(w - m, w - m - dx);
        if (y1 - y0 < 64 || x1 - x0 < 64) return -2f;
        if (step < 1) step = 1;
        double sa = 0, sb = 0, saa = 0, sbb = 0, sab = 0;
        int cnt = 0;
        for (int y = y0; y < y1; y += step) {
            int ra = y * w, rb = (y + dy) * w;
            for (int x = x0; x < x1; x += step) {
                float va = a[ra + x];
                float vb = b[rb + x + dx];
                sa += va; sb += vb;
                saa += va * va; sbb += vb * vb; sab += va * vb;
                cnt++;
            }
        }
        if (cnt < 50) return -2f;
        double ma = sa / cnt, mb = sb / cnt;
        double va = saa - sa * ma;
        double vb2 = sbb - sb * mb;
        double cov = sab - sa * mb;
        double d = Math.sqrt(Math.max(va, 1e-12) * Math.max(vb2, 1e-12));
        return (float) (cov / d);
    }

    /** 带旋转的 NCC：dest(x,y) 采样 src(R*(x-c)+c+t)，用于估计相机手持滚转。 */
    static float nccRot(float[] a, float[] b, int w, int h, int dy, int dx, float th) {
        final float cx = (w - 1) * 0.5f, cy = (h - 1) * 0.5f;
        final float c = (float) Math.cos(th), s = (float) Math.sin(th);
        int m = 10;
        double sa = 0, sb = 0, saa = 0, sbb = 0, sab = 0;
        int cnt = 0;
        for (int y = m; y < h - m; y += 2) {
            float oy = y - cy;
            int row = y * w;
            for (int x = m; x < w - m; x += 2) {
                float ox = x - cx;
                float sx = c * ox - s * oy + cx + dx;
                float sy = s * ox + c * oy + cy + dy;
                if (sx < 1f || sy < 1f || sx >= w - 1f || sy >= h - 1f) continue;
                int x0 = (int) Math.floor(sx), y0 = (int) Math.floor(sy);
                float wx = sx - x0, wy = sy - y0;
                int i00 = y0 * w + x0, i10 = i00 + 1, i01 = i00 + w, i11 = i01 + 1;
                float vb = (b[i00] * (1 - wx) + b[i10] * wx) * (1 - wy)
                        + (b[i01] * (1 - wx) + b[i11] * wx) * wy;
                float va = a[row + x];
                sa += va; sb += vb;
                saa += va * va; sbb += vb * vb; sab += va * vb;
                cnt++;
            }
        }
        if (cnt < 200) return -2f;
        double ma = sa / cnt, mb = sb / cnt;
        double va = saa - sa * ma;
        double vb2 = sbb - sb * mb;
        double cov = sab - sa * mb;
        return (float) (cov / Math.sqrt(Math.max(va, 1e-12) * Math.max(vb2, 1e-12)));
    }

    // ------------------------------------------------------------------ 滤波

    static float[] boxBlur(float[] src, int w, int h, int rad) {
        if (rad < 1) return src.clone();
        int k = 2 * rad + 1;
        float[] tmp = new float[w * h];
        float[] out = new float[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            float sum = 0;
            for (int t = -rad; t <= rad; t++) {
                int sx = t < 0 ? 0 : (t >= w ? w - 1 : t);
                sum += src[row + sx];
            }
            for (int x = 0; x < w; x++) {
                tmp[row + x] = sum / k;
                int add = x + rad + 1, sub = x - rad;
                if (add >= w) add = w - 1;
                if (sub < 0) sub = 0;
                sum += src[row + add] - src[row + sub];
            }
        }
        for (int x = 0; x < w; x++) {
            float sum = 0;
            for (int t = -rad; t <= rad; t++) {
                int sy = t < 0 ? 0 : (t >= h ? h - 1 : t);
                sum += tmp[sy * w + x];
            }
            for (int y = 0; y < h; y++) {
                out[y * w + x] = sum / k;
                int add = y + rad + 1, sub = y - rad;
                if (add >= h) add = h - 1;
                if (sub < 0) sub = 0;
                sum += tmp[add * w + x] - tmp[sub * w + x];
            }
        }
        return out;
    }

    static float[] gaussBlur(float[] src, int w, int h, float sigma) {
        int rad = Math.max(1, Math.round(sigma * 0.9f));
        return boxBlur(boxBlur(src, w, h, rad), w, h, rad);
    }

    /** 导向滤波（He 2010）：单通道自引导。 */
    static float[] guidedFilter(float[] I, int w, int h, int rad, float eps) {
        int N = w * h;
        float[] meanI = boxBlur(I, w, h, rad);
        float[] prod = new float[N];
        for (int i = 0; i < N; i++) prod[i] = I[i] * I[i];
        float[] meanII = boxBlur(prod, w, h, rad);
        float[] a = new float[N], b = new float[N];
        for (int i = 0; i < N; i++) {
            float var = meanII[i] - meanI[i] * meanI[i];
            a[i] = var / (var + eps);
            b[i] = meanI[i] - a[i] * meanI[i];
        }
        float[] meanA = boxBlur(a, w, h, rad);
        float[] meanB = boxBlur(b, w, h, rad);
        float[] out = new float[N];
        for (int i = 0; i < N; i++) out[i] = meanA[i] * I[i] + meanB[i];
        return out;
    }
}
