package com.fish.lumixhdr;

import android.graphics.Bitmap;

/**
 * MTB（Median Threshold Bitmap）对齐 —— Java 版。
 *
 * 为什么用 MTB 而不用互相关/相位相关：
 *   包围曝光各张的亮度分布完全不同（±2EV），互相关会被曝光差带偏。
 *   MTB 只比「比中值亮还是暗」，对曝光差不敏感，是 Ward 专门为 HDR 设计的。
 *
 * 流程：缩到 1/4 → 二值化 → 金字塔逐层搜索最小 XOR 差异 → 换算回原尺寸。
 */
public final class MtbAlign {

    /** 返回每张相对基准帧需要平移的量：out[i] = {dy, dx} */
    public static int[][] estimate(Bitmap[] imgs, int workSide) {
        int n = imgs.length;
        int[][] shifts = new int[n][];
        shifts[0] = new int[]{0, 0};
        if (n <= 1) return shifts;

        // 统一到工作尺寸
        int w = imgs[0].getWidth(), h = imgs[0].getHeight();
        float k = 1f;
        if (workSide > 0 && Math.max(w, h) > workSide) {
            k = (float) workSide / Math.max(w, h);
        }
        int ww = Math.max(8, Math.round(w * k));
        int hh = Math.max(8, Math.round(h * k));

        short[][] gray = new short[n][];
        for (int i = 0; i < n; i++) {
            Bitmap b = imgs[i];
            if (b.getWidth() != ww || b.getHeight() != hh) {
                b = Bitmap.createScaledBitmap(imgs[i], ww, hh, true);
            }
            int[] px = new int[ww * hh];
            b.getPixels(px, 0, ww, 0, 0, ww, hh);
            if (b != imgs[i]) b.recycle();

            short[] g = new short[ww * hh];
            for (int p = 0; p < px.length; p++) {
                int c = px[p];
                int r = (c >> 16) & 0xFF, gg = (c >> 8) & 0xFF, bb = c & 0xFF;
                g[p] = (short) ((299 * r + 587 * gg + 114 * bb) / 1000);
            }
            gray[i] = g;
        }

        boolean[][] bits = new boolean[n][];
        for (int i = 0; i < n; i++) bits[i] = threshold(gray[i], ww, hh);

        double scale = (double) w / ww;   // 工作尺寸 → 原尺寸

        for (int i = 1; i < n; i++) {
            int[] s = search(bits[0], bits[i], ww, hh);
            shifts[i] = new int[]{
                    (int) Math.round(s[0] * scale),
                    (int) Math.round(s[1] * scale)
            };
        }
        return shifts;
    }

    /** 中值阈值二值化 */
    private static boolean[] threshold(short[] g, int w, int h) {
        int[] hist = new int[256];
        for (short v : g) hist[v & 0xFF]++;
        int half = g.length / 2, acc = 0, med = 128;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (acc >= half) { med = i; break; }
        }
        boolean[] b = new boolean[g.length];
        for (int p = 0; p < g.length; p++) b[p] = (g[p] & 0xFF) > med;
        return b;
    }

    /**
     * 粗到细搜索。返回 {dy, dx}：把第二张平移 (dy,dx) 后与第一张最吻合。
     */
    private static int[] search(boolean[] ref, boolean[] mov, int w, int h) {
        int dy = 0, dx = 0;
        // 三个尺度：1/4 → 1/2 → 原尺寸工作图
        int[] factors = {4, 2, 1};
        int[] radius = {6, 2, 1};

        for (int li = 0; li < factors.length; li++) {
            int f = factors[li];
            if (w / f < 16 || h / f < 16) continue;

            boolean[] r = downsample(ref, w, h, f);
            boolean[] m = downsample(mov, w, h, f);
            int rw = w / f, rh = h / f;
            if (rw < 8 || rh < 8) continue;

            int by = dy / f, bx = dx / f;
            int bestY = by, bestX = bx;
            long bestCost = Long.MAX_VALUE;

            int rad = radius[li];
            for (int oy = -rad; oy <= rad; oy++) {
                for (int ox = -rad; ox <= rad; ox++) {
                    int cy = by + oy, cx = bx + ox;
                    long cost = xorCost(r, m, rw, rh, cy, cx);
                    if (cost < bestCost) {
                        bestCost = cost; bestY = cy; bestX = cx;
                    }
                }
            }
            dy = bestY * f;
            dx = bestX * f;
        }
        return new int[]{dy, dx};
    }

    /** 只比中心区域：np.roll 式的循环边界会把对侧内容卷进来，纯噪声 */
    private static long xorCost(boolean[] a, boolean[] b, int w, int h, int dy, int dx) {
        int m = 3;
        long cost = 0;
        for (int y = m; y < h - m; y++) {
            int sy = y - dy;
            if (sy < m || sy >= h - m) continue;
            int row = y * w, srow = sy * w;
            for (int x = m; x < w - m; x++) {
                int sx = x - dx;
                if (sx < m || sx >= w - m) continue;
                if (a[row + x] != b[srow + sx]) cost++;
            }
        }
        return cost;
    }

    private static boolean[] downsample(boolean[] src, int w, int h, int f) {
        if (f == 1) return src;
        int nw = w / f, nh = h / f;
        boolean[] out = new boolean[nw * nh];
        for (int y = 0; y < nh; y++) {
            for (int x = 0; x < nw; x++) {
                // 取块内多数
                int cnt = 0, tot = 0;
                for (int dy = 0; dy < f; dy++) {
                    int sy = y * f + dy;
                    if (sy >= h) break;
                    for (int dx = 0; dx < f; dx++) {
                        int sx = x * f + dx;
                        if (sx >= w) break;
                        if (src[sy * w + sx]) cnt++;
                        tot++;
                    }
                }
                out[y * nw + x] = tot > 0 && cnt * 2 > tot;
            }
        }
        return out;
    }

    /** 按位移平移位图（边缘用 clamp 复制，避免黑边） */
    public static Bitmap shift(Bitmap src, int dy, int dx) {
        if (dy == 0 && dx == 0) return src;
        int w = src.getWidth(), h = src.getHeight();
        int[] in = new int[w * h];
        src.getPixels(in, 0, w, 0, 0, w, h);
        int[] out = new int[w * h];

        for (int y = 0; y < h; y++) {
            int sy = y - dy;
            if (sy < 0) sy = 0;
            if (sy >= h) sy = h - 1;
            int row = y * w, srow = sy * w;
            for (int x = 0; x < w; x++) {
                int sx = x - dx;
                if (sx < 0) sx = 0;
                if (sx >= w) sx = w - 1;
                out[row + x] = in[srow + sx];
            }
        }
        Bitmap res = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        res.setPixels(out, 0, w, 0, 0, w, h);
        return res;
    }
}
