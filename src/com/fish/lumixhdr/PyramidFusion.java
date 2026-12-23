package com.fish.lumixhdr;

import android.graphics.Bitmap;

/**
 * 拉普拉斯金字塔曝光融合（Mertens）。
 *
 * 为什么不能用单层加权：
 *   单层是「一个像素挑一张图」的加权，相邻像素的权重稍微跳变一下，
 *   输出就会斑驳得像水彩画，物体边缘还会出白描边。
 *   金字塔在多个尺度上分别混合，低频（大结构）和平滑、高频（细节）单独处理，
 *   这才是曝光融合该有的样子。
 *
 * 内存控制：
 *   全程用 byte[] 存 8bit 通道（不用 float 三通道），金字塔 4 层，
 *   1600x2400 的情况下 5 张图大约 300MB，靠 largeHeap 撑住。
 */
public final class PyramidFusion {

    public interface Progress {
        void onStep(String msg);
    }

    private static final int LEVELS = 4;

    /** 一张图的平面数据：R/G/B 分别连续存放 */
    static final class Plane {
        int w, h;
        byte[] r, g, b;

        Plane(int w, int h) {
            this.w = w;
            this.h = h;
            int n = w * h;
            r = new byte[n];
            g = new byte[n];
            b = new byte[n];
        }
    }

    /**
     * 设备端最终参数：
     *   T2 局部 TMO（lab/report_look.md §2）：只抬 base<0.35 的暗部，中高调不动，
     *       detail_gain 固定 1.0、sat_keep 固定 1.0（加法式色度保留）
     *   S 曲线 0.25 -> 0.30（T2：补回暗部抬升后的全局对比感）
     *   USM   0.60 不变（lapVar 36.5 -> 39.8，局部对比更强且不加噪）
     *   ALPHA 0.25 不变（report §4 anchor 扫描：降到 0.10 暗部只多 +0.5 级，
     *       但亮部 -3 级、全局 std -1.5，得不偿失）
     */
    public static final double DEFAULT_SCURVE = 0.30;
    public static final double DEFAULT_UNSHARP = 0.60;
    /** 最低频向 0EV 基准帧锚定的比例；0 = 旧行为（完全用融合结果的最低温） */
    public static final double DEFAULT_ANCHOR_LOW = 0.25;

    /** 老签名（默认参数），保持调用点兼容 */
    public static Bitmap fuse(Bitmap[] src, int longSide, Progress cb) {
        return fuse(src, longSide, DEFAULT_SCURVE, DEFAULT_UNSHARP, DEFAULT_ANCHOR_LOW, 0, cb);
    }

    /**
     * v0.3：S 曲线强度 / USM 强度 由设置传入，便于"同一批素材不同参数"对比。
     *
     * @param sCurveStrength 0.16 = 老版本默认；0 关闭；建议 0~0.6
     * @param unsharpAmount  0.45 = 老版本默认；0 关闭；建议 0~2.0
     */
    public static Bitmap fuse(Bitmap[] src, int longSide,
                              double sCurveStrength, double unsharpAmount, Progress cb) {
        return fuse(src, longSide, sCurveStrength, unsharpAmount, DEFAULT_ANCHOR_LOW, 0, cb);
    }

    /**
     * v0.5：带「最低频锚定 0EV」的版本（lab/final_spec.md §5.7）。
     *
     * 为什么必须锚定：设备端把最低频也按「良好曝光」权重混合，而权重峰值在中灰，
     * 整幅画面会被拉向中灰 —— 实测输出比 0EV 原片亮 2.40 级、对比度低 2.2。
     * 把最低频按 ALPHA=0.25 拉回 0EV 基准帧的最低频后，偏差降到 +1.70 级。
     * 内存：baseLow 就是帧 gp[LEVELS-1][ref]，不需要额外分配。
     *
     * @param anchorLow 0 = 完全用融合结果（旧行为）；1 = 完全用基准帧；默认 0.25
     * @param refIndex  基准帧下标（0EV 那张）
     */
    public static Bitmap fuse(Bitmap[] src, int longSide,
                              double sCurveStrength, double unsharpAmount,
                              double anchorLow, int refIndex, Progress cb) {
        return fuse(src, longSide, sCurveStrength, unsharpAmount, anchorLow, refIndex, cb, null);
    }

    /**
     * T2 局部色调映射版（lab/report_look.md §2）：除返回融合后的工作分辨率 Bitmap 外，
     * 还把定点亮度增益 gain_q 写进 gainOut，供全分辨率细节回贴按 gain_q/256 缩放。
     * gainOut = null 时其余行为与老签名相同（只是不返回增益）。
     */
    public static Bitmap fuse(Bitmap[] src, int longSide,
                              double sCurveStrength, double unsharpAmount,
                              double anchorLow, int refIndex, Progress cb,
                              HdrLook.Gain gainOut) {
        return fuse(src, longSide, sCurveStrength, unsharpAmount, anchorLow, refIndex, cb,
                gainOut, null);
    }

    /**
     * 人像优化版（2026-11-27）：在原有 T2 流水线上插两刀 ——
     *   ① 归一化权重之后：模拟闪光按人脸椭圆改每帧权重，再归一化回去；
     *   ② 收尾（TMO/S 曲线/USM/gain）之后：美颜在工作分辨率做完全部像素处理。
     *
     * 为什么闪光要改权重而不是事后提亮：
     *   用户原话「人脸选用亮的那张，背景选用暗的那张，然后融合」——这正是融合权重本身。
     *   权重改在金字塔之前，亮帧的干净肤色 / 暗帧的背景氛围直接进融合，噪点和过渡都对。
     *
     * 为什么美颜放最后、且 gain 先算：
     *   gain_q 是全分辨率细节回贴的亮度倍率；如果先美颜再算 gain，磨皮会连带把
     *   0EV 的高频（毛孔）也放大。先算 gain 再美颜，细节回贴的倍率只跟 T2 有关，
     *   皮肤区的细节量单独由 Portrait.detail[] 衰减（FullResMerger.addDetail）。
     */
    public static Bitmap fuse(Bitmap[] src, int longSide,
                              double sCurveStrength, double unsharpAmount,
                              double anchorLow, int refIndex, Progress cb,
                              HdrLook.Gain gainOut, Portrait.Plan portrait) {
        if (sCurveStrength < 0) sCurveStrength = 0;
        if (sCurveStrength > 0.9) sCurveStrength = 0.9;
        if (unsharpAmount < 0) unsharpAmount = 0;
        if (unsharpAmount > 3.0) unsharpAmount = 3.0;
        if (anchorLow < 0) anchorLow = 0;
        if (anchorLow > 1) anchorLow = 1;
        if (refIndex < 0 || refIndex >= src.length) refIndex = 0;
        final double ALPHA = anchorLow;
        final int REF = refIndex;

        int n = src.length;
        if (n == 0) return null;

        // ---- 统一尺寸 ----
        int ow = src[0].getWidth(), oh = src[0].getHeight();
        float k = 1f;
        if (Math.max(ow, oh) > longSide) k = (float) longSide / Math.max(ow, oh);
        int w = Math.max(8, Math.round(ow * k));
        int h = Math.max(8, Math.round(oh * k));

        if (cb != null) cb.onStep("  融合尺寸 " + w + "x" + h + "\n");

        // ---- 转 Plane + 权重 ----
        Plane[] pl = new Plane[n];
        Plane[] wt = new Plane[n];      // 权重也用 byte 存（0~255），省内存
        for (int i = 0; i < n; i++) {
            Bitmap b = src[i];
            if (b.getWidth() != w || b.getHeight() != h) {
                b = Bitmap.createScaledBitmap(src[i], w, h, true);
            }
            pl[i] = toPlane(b, w, h);
            if (b != src[i]) b.recycle();
            if (cb != null) cb.onStep("    载入 " + (i + 1) + "/" + n + "\n");
        }

        // ---- 权重：对比度 × 饱和度 × 良好曝光，然后归一化 ----
        for (int i = 0; i < n; i++) {
            wt[i] = weight(pl[i]);
            if (cb != null) cb.onStep("    权重 " + (i + 1) + "/" + n + "\n");
        }
        normalizeWeights(wt, w, h);

        // ---- 模拟闪光（人像）：只改融合权重，不额外拍一张、不额外提亮 ----
        //   脸内 → 亮帧（0EV/+1EV，已溢出帧被 PortraitDetect 排除）权重↑；
        //   脸外 → 暗帧（-1/-2EV）权重↑；椭圆边界羽化 = 补光的光线衰减。
        if (portrait != null && portrait.flashActive && portrait.flash != null) {
            if (portrait.w == w && portrait.h == h) {
                byte[][] ws = new byte[n][];
                for (int i = 0; i < n; i++) ws[i] = wt[i].r;
                boolean changed = portrait.applyFlash(ws, w, h);
                if (changed) normalizeWeights(wt, w, h);
                if (cb != null) cb.onStep("    模拟闪光：人脸内亮帧↑ / 背景暗帧↑"
                        + (changed ? "（已重归一化）" : "（无变化）") + (char) 10);
            } else if (cb != null) {
                cb.onStep("    模拟闪光：尺寸不匹配，跳过" + (char) 10);
            }
        }

        // ---- 高斯金字塔（权重只到 LEVELS-1 层，最后一层用平均） ----
        Plane[][] gw = new Plane[LEVELS][];
        gw[0] = wt;
        for (int l = 1; l < LEVELS; l++) {
            gw[l] = new Plane[n];
            for (int i = 0; i < n; i++) gw[l][i] = downsample(gw[l - 1][i]);
        }

        // ---- 拉普拉斯金字塔（图） ----
        Plane[][] lap = new Plane[LEVELS][];
        Plane[][] gp = new Plane[LEVELS][];
        gp[0] = pl;
        for (int l = 1; l < LEVELS; l++) {
            gp[l] = new Plane[n];
            for (int i = 0; i < n; i++) gp[l][i] = downsample(gp[l - 1][i]);
        }
        for (int l = 0; l < LEVELS - 1; l++) {
            lap[l] = new Plane[n];
            for (int i = 0; i < n; i++) lap[l][i] = laplacian(gp[l][i], gp[l + 1][i]);
            gp[l] = null;   // 及时释放
        }
        // v0.5：最低频锚定要用「0EV 基准帧的最低频」，就是 gp[LEVELS-1][REF]，
        // 复用这一层，不额外分配（final_spec.md §5.7 / §8）。
        Plane baseLow = null;
        if (ALPHA > 0 && gp[LEVELS - 1] != null && REF < gp[LEVELS - 1].length) {
            baseLow = gp[LEVELS - 1][REF];
        }
        lap[LEVELS - 1] = gp[LEVELS - 1];
        gp = null;

        // ---- 逐层加权融合 ----
        Plane[] fused = new Plane[LEVELS];
        for (int l = 0; l < LEVELS; l++) {
            fused[l] = blendLevel(lap[l], gw[l], n, l == LEVELS - 1);
            // 最低频锚定 0EV（§5.7）：out = clamp(round((1-ALPHA)*blended + ALPHA*baseLow))
            if (l == LEVELS - 1 && baseLow != null && ALPHA > 0) {
                anchorLowest(fused[l], baseLow, ALPHA);
                if (cb != null) cb.onStep("    最低频锚定 " + baseLow.w + "x" + baseLow.h
                        + " alpha=" + ALPHA + "\n");
            }
            if (cb != null) cb.onStep("    融合第 " + (l + 1) + "/" + LEVELS + " 层\n");
            lap[l] = null;
            gw[l] = null;
        }
        baseLow = null;

        // ---- 重建 ----
        Plane res = fused[LEVELS - 1];
        for (int l = LEVELS - 2; l >= 0; l--) {
            Plane up = upsample(res, fused[l].w, fused[l].h);
            res = add(up, fused[l]);
            fused[l] = null;
        }

        // ---- 收尾：T2 局部 TMO -> S 曲线 -> USM ----
        // 融合后的画面暗部糟、没有对比感（report §0）：先在 base<0.35 只抬暗部，
        // 中高调一律不动（白墙 226->230），再用 S 曲线补全局对比、USM 补局部对比。
        // 最后用「变换后亮度 / 原始亮度」算定点增益，给全分辨率细节回贴用 —— 否则
        // 暗部抬升后 0EV 的细节会显得过弱（report §2.2 step 12）。
        HdrLook.Gain gain = HdrLook.apply(res);
        if (cb != null) cb.onStep("    局部 TMO T2 抬暗部 lift=" + HdrLook.SHADOW_LIFT
                + " range=" + HdrLook.SHADOW_RANGE + (char) 10);
        sCurve(res, sCurveStrength);
        unsharp(res, unsharpAmount);
        HdrLook.finishGain(gain, res);
        if (gainOut != null && gain != null) {
            gainOut.w = gain.w;
            gainOut.h = gain.h;
            gainOut.q = gain.q;
        }

        // ---- 美颜（人像）：工作分辨率整数实现，只改被皮肤遮罩覆盖的像素 ----
        if (portrait != null && portrait.beautyActive && portrait.mask != null
                && portrait.w == w && portrait.h == h) {
            portrait.applyBeauty(res.r, res.g, res.b, w, h);
            portrait.buildDetail();
            if (cb != null) cb.onStep("    美颜：磨皮/美白/肤色均匀/亮眼/祛斑/立体（仅皮肤区）"
                    + (char) 10);
        }

        return toBitmap(res);
    }

    /**
     * 最低频锚定：把融合结果的最低频拉向基准帧（0EV）的最低频。
     * 只动 LEVELS-1 这一层（w/8 × h/8），像素量很小，耗时可忽略。
     */
    private static void anchorLowest(Plane fused, Plane baseLow, double alpha) {
        if (fused == null || baseLow == null) return;
        if (fused.w != baseLow.w || fused.h != baseLow.h) return;
        float a = (float) alpha;
        float b = 1f - a;
        int n = fused.w * fused.h;
        for (int i = 0; i < n; i++) {
            fused.r[i] = (byte) clamp8(Math.round(b * (fused.r[i] & 0xFF) + a * (baseLow.r[i] & 0xFF)));
            fused.g[i] = (byte) clamp8(Math.round(b * (fused.g[i] & 0xFF) + a * (baseLow.g[i] & 0xFF)));
            fused.b[i] = (byte) clamp8(Math.round(b * (fused.b[i] & 0xFF) + a * (baseLow.b[i] & 0xFF)));
        }
    }

    /** 快速 S 曲线：中间调加对比，两端不动 */
    private static void sCurve(Plane p, double strength) {
        int[] lut = new int[256];
        for (int i = 0; i < 256; i++) {
            double x = i / 255.0;
            double t = 2 * x - 1;
            double y = x + strength * (x - 0.5) * (1 - t * t);
            int v = (int) Math.round(y * 255);
            lut[i] = v < 0 ? 0 : (v > 255 ? 255 : v);
        }
        int n = p.w * p.h;
        for (int i = 0; i < n; i++) {
            p.r[i] = (byte) lut[p.r[i] & 0xFF];
            p.g[i] = (byte) lut[p.g[i] & 0xFF];
            p.b[i] = (byte) lut[p.b[i] & 0xFF];
        }
    }

    /** USM：原图 + amount × (原图 - 模糊) */
    private static void unsharp(Plane p, double amount) {
        byte[] br = blur(p.r, p.w, p.h);
        byte[] bg = blur(p.g, p.w, p.h);
        byte[] bb = blur(p.b, p.w, p.h);
        int n = p.w * p.h;
        for (int i = 0; i < n; i++) {
            int dr = (p.r[i] & 0xFF) - (br[i] & 0xFF);
            int dg = (p.g[i] & 0xFF) - (bg[i] & 0xFF);
            int db = (p.b[i] & 0xFF) - (bb[i] & 0xFF);
            p.r[i] = (byte) clamp8((int) ((p.r[i] & 0xFF) + amount * dr));
            p.g[i] = (byte) clamp8((int) ((p.g[i] & 0xFF) + amount * dg));
            p.b[i] = (byte) clamp8((int) ((p.b[i] & 0xFF) + amount * db));
        }
    }

    // ---------------------------------------------------------------
    // 图像转换
    // ---------------------------------------------------------------

    private static Plane toPlane(Bitmap b, int w, int h) {
        int[] px = new int[w * h];
        b.getPixels(px, 0, w, 0, 0, w, h);
        Plane p = new Plane(w, h);
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            p.r[i] = (byte) ((c >> 16) & 0xFF);
            p.g[i] = (byte) ((c >> 8) & 0xFF);
            p.b[i] = (byte) (c & 0xFF);
        }
        return p;
    }

    private static Bitmap toBitmap(Plane p) {
        int[] px = new int[p.w * p.h];
        for (int i = 0; i < px.length; i++) {
            px[i] = 0xFF000000
                    | ((p.r[i] & 0xFF) << 16)
                    | ((p.g[i] & 0xFF) << 8)
                    | (p.b[i] & 0xFF);
        }
        Bitmap b = Bitmap.createBitmap(p.w, p.h, Bitmap.Config.ARGB_8888);
        b.setPixels(px, 0, p.w, 0, 0, p.w, p.h);
        return b;
    }

    // ---------------------------------------------------------------
    // 权重
    // ---------------------------------------------------------------

    private static Plane weight(Plane p) {
        int w = p.w, h = p.h;
        Plane o = new Plane(w, h);
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int i = row + x;
                int r = p.r[i] & 0xFF, g = p.g[i] & 0xFF, b = p.b[i] & 0xFF;
                int lum = (299 * r + 587 * g + 114 * b) / 1000;

                // 对比度：拉普拉斯绝对值
                int lap = 0;
                if (x > 0 && x < w - 1 && y > 0 && y < h - 1) {
                    int lL = lumAt(p, i - 1), lR = lumAt(p, i + 1);
                    int lU = lumAt(p, i - w), lD = lumAt(p, i + w);
                    lap = Math.abs(4 * lum - lL - lR - lU - lD);
                    if (lap > 255) lap = 255;
                }

                // 饱和度
                int mx = Math.max(r, Math.max(g, b));
                int mn = Math.min(r, Math.min(g, b));
                int sat = mx - mn;

                // 良好曝光：离中灰越远越低
                double dl = (lum - 128) / 255.0;
                double well = Math.exp(-(dl * dl) / (2 * 0.2 * 0.2));

                double val = Math.pow(lap / 255.0 + 0.004, 0.75)
                        * Math.pow(sat / 255.0 + 0.004, 0.75)
                        * (well + 0.004);
                if (val > 1.0) val = 1.0;
                o.r[i] = (byte) ((int) (val * 255));
            }
        }
        return o;
    }

    private static int lumAt(Plane p, int i) {
        return (299 * (p.r[i] & 0xFF) + 587 * (p.g[i] & 0xFF) + 114 * (p.b[i] & 0xFF)) / 1000;
    }

    /** 逐像素归一化，保证各张权重和为 255 */
    private static void normalizeWeights(Plane[] wt, int w, int h) {
        int n = wt.length;
        for (int i = 0; i < w * h; i++) {
            int sum = 0;
            for (int k = 0; k < n; k++) sum += wt[k].r[i] & 0xFF;
            if (sum < 8) {
                // 全都很低（比如大片死黑），均分
                int each = Math.max(1, 255 / n);
                for (int k = 0; k < n; k++) wt[k].r[i] = (byte) each;
            } else {
                for (int k = 0; k < n; k++) {
                    int v = (wt[k].r[i] & 0xFF) * 255 / sum;
                    wt[k].r[i] = (byte) Math.min(255, v);
                }
            }
        }
    }

    // ---------------------------------------------------------------
    // 金字塔基本操作（可分离 5 点二项式核）
    // ---------------------------------------------------------------

    private static final int[] KERN = {1, 4, 6, 4, 1};

    /** 5x5 二项式模糊，可分离 */
    private static byte[] blur(byte[] src, int w, int h) {
        byte[] tmp = new byte[src.length];
        byte[] out = new byte[src.length];
        // 横向
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int acc = 0;
                for (int t = -2; t <= 2; t++) {
                    int sx = x + t;
                    if (sx < 0) sx = 0; else if (sx >= w) sx = w - 1;
                    acc += KERN[t + 2] * (src[row + sx] & 0xFF);
                }
                tmp[row + x] = (byte) (acc >> 4);
            }
        }
        // 纵向
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int acc = 0;
                for (int t = -2; t <= 2; t++) {
                    int sy = y + t;
                    if (sy < 0) sy = 0; else if (sy >= h) sy = h - 1;
                    acc += KERN[t + 2] * (tmp[sy * w + x] & 0xFF);
                }
                out[y * w + x] = (byte) (acc >> 4);
            }
        }
        return out;
    }

    private static Plane downsample(Plane p) {
        byte[] br = blur(p.r, p.w, p.h);
        byte[] bg = blur(p.g, p.w, p.h);
        byte[] bb = blur(p.b, p.w, p.h);
        int nw = Math.max(1, p.w / 2), nh = Math.max(1, p.h / 2);
        Plane o = new Plane(nw, nh);
        for (int y = 0; y < nh; y++) {
            int sr = (y * 2) * p.w, dr = y * nw;
            for (int x = 0; x < nw; x++) {
                o.r[dr + x] = br[sr + x * 2];
                o.g[dr + x] = bg[sr + x * 2];
                o.b[dr + x] = bb[sr + x * 2];
            }
        }
        return o;
    }

    /** 上采样到目标尺寸，返回以 128 为基准的差值（用于拉普拉斯重建） */
    private static Plane upsample(Plane p, int w, int h) {
        Plane o = new Plane(w, h);
        float sx = (float) p.w / w, sy = (float) p.h / h;
        for (int y = 0; y < h; y++) {
            float fy = y * sy;
            int y0 = (int) fy; if (y0 >= p.h) y0 = p.h - 1;
            int y1 = Math.min(y0 + 1, p.h - 1);
            float wy = fy - y0;
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float fx = x * sx;
                int x0 = (int) fx; if (x0 >= p.w) x0 = p.w - 1;
                int x1 = Math.min(x0 + 1, p.w - 1);
                float wx = fx - x0;

                int a = y0 * p.w + x0, b = y0 * p.w + x1;
                int c = y1 * p.w + x0, d = y1 * p.w + x1;

                o.r[row + x] = bilin(p.r, a, b, c, d, wx, wy);
                o.g[row + x] = bilin(p.g, a, b, c, d, wx, wy);
                o.b[row + x] = bilin(p.b, a, b, c, d, wx, wy);
            }
        }
        return o;
    }

    private static byte bilin(byte[] s, int a, int b, int c, int d, float wx, float wy) {
        float top = (s[a] & 0xFF) * (1 - wx) + (s[b] & 0xFF) * wx;
        float bot = (s[c] & 0xFF) * (1 - wx) + (s[d] & 0xFF) * wx;
        float v = top * (1 - wy) + bot * wy;
        int i = Math.round(v);
        return (byte) (i < 0 ? 0 : (i > 255 ? 255 : i));
    }

    /** 拉普拉斯层 = 当前层 - 上采样(下一层)，存为 128 偏移 */
    private static Plane laplacian(Plane cur, Plane next) {
        Plane up = upsample(next, cur.w, cur.h);
        Plane o = new Plane(cur.w, cur.h);
        int n = cur.w * cur.h;
        for (int i = 0; i < n; i++) {
            o.r[i] = (byte) clamp8((cur.r[i] & 0xFF) - (up.r[i] & 0xFF) + 128);
            o.g[i] = (byte) clamp8((cur.g[i] & 0xFF) - (up.g[i] & 0xFF) + 128);
            o.b[i] = (byte) clamp8((cur.b[i] & 0xFF) - (up.b[i] & 0xFF) + 128);
        }
        return o;
    }

    private static Plane add(Plane up, Plane lap) {
        Plane o = new Plane(up.w, up.h);
        int n = up.w * up.h;
        for (int i = 0; i < n; i++) {
            o.r[i] = (byte) clamp8((up.r[i] & 0xFF) + (lap.r[i] & 0xFF) - 128);
            o.g[i] = (byte) clamp8((up.g[i] & 0xFF) + (lap.g[i] & 0xFF) - 128);
            o.b[i] = (byte) clamp8((up.b[i] & 0xFF) + (lap.b[i] & 0xFF) - 128);
        }
        return o;
    }

    /**
     * 一层上按权重混合。
     * 拉普拉斯层是带 128 偏移存的（为了塞进 byte），融合时要先减掉、最后加回；
     * 最低频层是原始值，没有偏移。
     */
    private static Plane blendLevel(Plane[] lap, Plane[] gw, int n, boolean isLowest) {
        int w = lap[0].w, h = lap[0].h;
        Plane o = new Plane(w, h);
        int np = w * h;
        int bias = isLowest ? 0 : 128;
        for (int i = 0; i < np; i++) {
            long sr = 0, sg = 0, sb = 0, sum = 0;
            for (int k = 0; k < n; k++) {
                int wk = gw[k].r[i] & 0xFF;
                if (wk == 0) continue;
                sr += (long) wk * ((lap[k].r[i] & 0xFF) - bias);
                sg += (long) wk * ((lap[k].g[i] & 0xFF) - bias);
                sb += (long) wk * ((lap[k].b[i] & 0xFF) - bias);
                sum += wk;
            }
            if (sum == 0) sum = 1;
            o.r[i] = (byte) clamp8((int) (sr / sum) + bias);
            o.g[i] = (byte) clamp8((int) (sg / sum) + bias);
            o.b[i] = (byte) clamp8((int) (sb / sum) + bias);
        }
        return o;
    }

    private static int clamp8(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
