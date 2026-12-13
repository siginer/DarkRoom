package com.fish.lumixhdr;

import android.graphics.Bitmap;

/**
 * 把工作分辨率的瘦脸位移场上采样到全分辨率、按 192 行条带反向采样落地。
 *
 * 为什么不在全分辨率整图做：
 *   24MP 的 int[] 是 96MB，开两份必爆（Java 堆上限 256MB，实测峰值已 128MB）；
 *   这里只处理「支撑域 ± 最大位移」这一块（这张人脸约占全图 12~18%），
 *   条带缓冲恒定（约 3~5MB），并且只 setPixels 改写这一块。
 *
 * 为什么整块替掉 up 位图，而不是分开改低频/高频：
 *   融合结果 = 上采样低频 + 全分辨率高频，两者是加性的；
 *   直接对合成结果做一次反向采样，等价于「对源图做一次 warp」，
 *   低频和高频天然对齐，不会在脸轮廓上出现双边缘/鬼影。
 */
public final class SlimWarp {

    /** 条带高度（与 FullResMerger.addDetail 一致，内存可预期） */
    private static final int BAND = 192;

    private SlimWarp() { }

    /**
     * 原地应用位移场：out(x,y) = src(x - dx, y - dy)。
     *
     * @param bmp    全分辨率成片（会被原地改写）
     * @param f      工作分辨率位移场（Slim.build 产出）
     * @param workW  位移场宽（= 工作分辨率宽）
     * @param workH  位移场高
     * @return 实际改写的行数；0 表示没有位移（调用方据此跳过耗时统计）
     */
    public static int apply(Bitmap bmp, Slim.Field f, int workW, int workH) {
        if (bmp == null || f == null || workW <= 8 || workH <= 8) return 0;
        final int fullW = bmp.getWidth();
        final int fullH = bmp.getHeight();
        if (fullW <= 8 || fullH <= 8) return 0;
        final int maxD = f.maxAbs + 2;

        // 全分辨率支撑域：工作分辨率 bbox 放大 + 最大位移余量 +1
        int fx0 = (int) ((long) f.bx0 * fullW / workW) - maxD - 1;
        int fx1 = (int) ((long) (f.bx1 + 1) * fullW / workW) + maxD + 1;
        int fy0 = (int) ((long) f.by0 * fullH / workH) - maxD - 1;
        int fy1 = (int) ((long) (f.by1 + 1) * fullH / workH) + maxD + 1;
        if (fx0 < 0) fx0 = 0;
        if (fy0 < 0) fy0 = 0;
        if (fx1 > fullW) fx1 = fullW;
        if (fy1 > fullH) fy1 = fullH;
        final int bw = fx1 - fx0;
        if (bw < 4 || fy1 - fy0 < 2) return 0;

        final int[] xMap = new int[bw];
        for (int c = 0; c < bw; c++) {
            int gx = (int) ((long) (fx0 + c) * workW / fullW);
            if (gx >= workW) gx = workW - 1;
            xMap[c] = gx;
        }

        // 上一批「原始像素」缓存：保证需要用到已经写过的行时仍取原始像素
        final int cacheRows = maxD + 1;
        final int[] cache = new int[cacheRows * bw];
        int cacheTop = fy0 - cacheRows;
        for (int i = 0; i < cacheRows; i++) {
            int y = cacheTop + i;
            int sy = y < 0 ? 0 : (y >= fullH ? fullH - 1 : y);
            bmp.getPixels(cache, i * bw, bw, fx0, sy, bw, 1);
        }

        int warped = 0;
        int y0 = fy0;
        while (y0 < fy1) {
            int y1 = y0 + BAND;
            if (y1 > fy1) y1 = fy1;
            int rows = y1 - y0;

            int sY0 = y0 - maxD;
            if (sY0 < 0) sY0 = 0;
            int sY1 = y1 + maxD;
            if (sY1 > fullH) sY1 = fullH;
            int nS = sY1 - sY0;
            int[] src = new int[nS * bw];

            // ① 已经写过的行：从原始像素缓存取
            for (int y = sY0; y < y0; y++) {
                int ci = y - cacheTop;
                if (ci >= 0 && ci < cacheRows) {
                    System.arraycopy(cache, ci * bw, src, (y - sY0) * bw, bw);
                } else {
                    int sy = y < 0 ? 0 : y;
                    bmp.getPixels(src, (y - sY0) * bw, bw, fx0, sy, bw, 1);
                }
            }
            // ② 还没写过的行：位图里仍是原始像素，整块读
            if (sY1 > y0) {
                bmp.getPixels(src, (y0 - sY0) * bw, bw, fx0, y0, bw, sY1 - y0);
            }

            // ③ 反向采样
            int[] dst = new int[rows * bw];
            Slim.warpBand(src, bw, fx0, sY0, nS, dst, bw, fx0, y0, rows,
                    workW, workH, fullW, fullH, f, xMap);
            bmp.setPixels(dst, 0, bw, fx0, y0, bw, rows);
            warped += rows;

            // ④ 更新缓存：本批读到的原始行里最后 cacheRows 行
            int newTop = y1 - cacheRows;
            for (int i = 0; i < cacheRows; i++) {
                int y = newTop + i;
                int si = y - sY0;
                if (si >= 0 && si < nS) {
                    System.arraycopy(src, si * bw, cache, i * bw, bw);
                }
            }
            cacheTop = newTop;
            y0 = y1;
        }
        return warped;
    }
}
