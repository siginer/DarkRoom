package com.fish.lumixhdr;

/**
 * 工作分辨率 → 全分辨率的双线性上采样 + 8bit 量化/抖动（纯 Java，无 Android 依赖）。
 *
 * 为什么要有它：原来的做法是「先把融合结果量化成 8bit，再交给
 * Bitmap.createScaledBitmap 放大到 24MP」。8bit 量化发生在 1600px 的工作分辨率上，
 * 放大 3.75 倍之后，1 个 LSB 的台阶变成 3~4 像素宽的平台 —— 成片里的天空、
 * 墙面、皮肤上就会出现「色带（banding）」，而且工作分辨率那点抖动噪声
 * 被双线性插值抹平，根本压不住台阶。
 *
 * 正确做法：融合结果一路保持 float，放大也用 float，
 * **只在最后写进 8bit 像素时量化一次**，并在全分辨率上加 TPDF 抖动。
 *
 * 采样口径与 Android Bitmap.createScaledBitmap(filter=true) 一致：
 *   中心对齐 src = (dst + 0.5) * sw/dw - 0.5，边缘 clamp。
 * 所以换成 float 之后画面位置不会漂移，只有精度变高。
 */
public final class HdrUpscale {

    private HdrUpscale() { }

    /**
     * 目标列 x → 源列 x0/x1 + 插值权重。
     *
     * @param x0 源列下标（长度 >= dw）
     * @param x1 相邻源列下标（长度 >= dw）
     * @param wx 权重，0 = 全取 x0，1 = 全取 x1（长度 >= dw）
     */
    public static void buildXMap(int sw, int dw, int[] x0, int[] x1, float[] wx) {
        if (sw < 1) sw = 1;
        if (dw < 1) dw = 1;
        final float scale = (float) sw / (float) dw;
        for (int x = 0; x < dw; x++) {
            float sx = (x + 0.5f) * scale - 0.5f;
            if (sx < 0f) sx = 0f;
            if (sx > sw - 1f) sx = sw - 1f;
            int i0 = (int) sx;
            float t = sx - i0;
            int i1 = i0 + 1;
            if (i1 > sw - 1) i1 = sw - 1;
            x0[x] = i0;
            x1[x] = i1;
            wx[x] = t;
        }
    }

    /**
     * 源行 sy 横向插值到 dw 宽。
     *
     * @param sr/sg/sb 源图三通道（长度 >= sw*sh）
     * @param dr/dg/db 输出行（长度 >= dw）
     */
    public static void sampleRow(float[] sr, float[] sg, float[] sb, int sw, int sy,
                                 int[] x0, int[] x1, float[] wx, int dw,
                                 float[] dr, float[] dg, float[] db) {
        final int base = sy * sw;
        for (int x = 0; x < dw; x++) {
            final int a = base + x0[x];
            final int b = base + x1[x];
            final float t = wx[x];
            dr[x] = sr[a] + (sr[b] - sr[a]) * t;
            dg[x] = sg[a] + (sg[b] - sg[a]) * t;
            db[x] = sb[a] + (sb[b] - sb[a]) * t;
        }
    }

    /**
     * 目标行 y → 源行 sy[0]/sy[1] + 纵向权重 wy[0]。
     */
    public static void yMap(int sh, int dh, int y, int[] sy, float[] wy) {
        if (sh < 1) sh = 1;
        if (dh < 1) dh = 1;
        final float scale = (float) sh / (float) dh;
        float s = (y + 0.5f) * scale - 0.5f;
        if (s < 0f) s = 0f;
        if (s > sh - 1f) s = sh - 1f;
        int i0 = (int) s;
        float t = s - i0;
        int i1 = i0 + 1;
        if (i1 > sh - 1) i1 = sh - 1;
        sy[0] = i0;
        sy[1] = i1;
        wy[0] = t;
    }

    /**
     * 8bit 量化：四舍五入 + 抖动。
     *
     * @param v      0..255 的浮点值
     * @param dither [-0.5, 0.5] 的 LSB 偏移
     * @return 0..255
     */
    public static int quantize(float v, float dither) {
        int i = (int) Math.floor(v + dither + 0.5f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    /**
     * 位置哈希 → [0,1) 均匀噪声。
     *
     * 同一像素的三个通道用同一个值 = 只抖亮度、不引入彩噪；
     * 相邻像素互不相关 = 台阶被打散成噪声，而不是变成更大的台阶。
     */
    public static float noise(int x, int y) {
        int h = x * 0x9E3779B1 + y * 0x85EBCA77;
        h ^= h >>> 15;
        h *= 0x2C1B3C6D;
        h ^= h >>> 12;
        h *= 0x297A2D39;
        h ^= h >>> 15;
        return (h >>> 8) * (1.0f / 16777216f);
    }

    /** 0..255 浮点值 → 带抖动的 8bit 整数 */
    public static int quantize(float v, int x, int y) {
        return quantize(v, noise(x, y) - 0.5f);
    }
}
