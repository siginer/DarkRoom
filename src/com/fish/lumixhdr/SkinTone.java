package com.fish.lumixhdr;

/**
 * 「肤色」色彩空间变换（不需要模型）：色温 / 色调 / 饱和度 / 亮度 / 高光-阴影分离微调。
 * 5 个内置预设 + 3 个连续滑杆（色温 -50~+50、色调 -50~+50、肤色亮度 0~100）。
 * 纯 Java，预览与全分辨率共用。
 */
public final class SkinTone {

    /** 参数下标：temp/tint 为 -50~50，其余 0~100 */
    public static final int P_TEMP = 0;
    public static final int P_TINT = 1;
    public static final int P_BRIGHT = 2;
    public static final int P_SAT = 3;
    public static final int P_HI = 4;
    public static final int P_SHADOW = 5;
    public static final int COUNT = 6;

    public static final String[] PRESET_NAMES = {"自然", "冷白", "蜜桃", "小麦", "暖调"};
    /** [temp, tint, bright, sat, hi, shadow] */
    public static final int[][] PRESETS = {
            {0, 0, 0, 0, 0, 0},
            {-18, 4, 6, -8, 2, 4},
            {14, 10, 3, 6, 0, 3},
            {8, -6, -4, 10, 2, -2},
            {20, 2, 2, 8, 1, 3},
    };

    private SkinTone() { }

    public static boolean isOff(int[] p) {
        if (p == null) return true;
        for (int i = 0; i < COUNT; i++) if (p[i] != 0) return false;
        return true;
    }

    /** 整块像素色彩变换（原地写 dst） */
    public static void apply(int[] src, int[] dst, int w, int h, int[] p) {
        if (src == null || dst == null || p == null) return;
        final int temp = clamp(p[P_TEMP], -50, 50);
        final int tint = clamp(p[P_TINT], -50, 50);
        final int bright = clamp(p[P_BRIGHT], 0, 100);
        final int sat = clamp(p[P_SAT], 0, 100);
        final int hi = clamp(p[P_HI], 0, 100);
        final int shadow = clamp(p[P_SHADOW], 0, 100);
        if (temp == 0 && tint == 0 && bright == 0 && sat == 0 && hi == 0 && shadow == 0) {
            System.arraycopy(src, 0, dst, 0, w * h);
            return;
        }
        final float t = temp / 50f;          // -1..1
        final float ti = tint / 50f;
        // 色温：暖 = R↑B↓；色调：洋红 = R↑G↓，绿 = 反之
        final float gr = 1f + 0.10f * t + 0.045f * ti;
        final float gg = 1f - 0.05f * ti;
        final float gb = 1f - 0.10f * t + 0.02f * ti;
        final float brightK = 1f + 0.20f * (bright / 100f);      // 亮度最多 +20%
        final float satK = 1f + 0.55f * (sat / 100f);            // 饱和度最多 +55%（可负由预设给负值不可能；这里只加）
        final float hiK = 0.18f * (hi / 100f);                   // 高光提亮
        final float shK = 0.22f * (shadow / 100f);               // 阴影提亮
        for (int i = 0; i < w * h; i++) {
            int c = src[i];
            int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
            float fr = r * gr * brightK, fg = g * gg * brightK, fb = b * gb * brightK;
            // 饱和度（以亮度为轴）
            float luma = 0.299f * fr + 0.587f * fg + 0.114f * fb;
            fr = luma + (fr - luma) * satK;
            fg = luma + (fg - luma) * satK;
            fb = luma + (fb - luma) * satK;
            // 高光/阴影分离微调（平滑分割）
            float ln = luma / 255f;
            float hiW = smooth(ln, 0.55f, 1.0f);
            float shW = 1f - smooth(ln, 0.0f, 0.45f);
            float lift = (hiK * hiW + shK * shW) * 255f;
            fr += lift; fg += lift; fb += lift;
            int rr = clamp8(Math.round(fr)), gg2 = clamp8(Math.round(fg)), bb = clamp8(Math.round(fb));
            dst[i] = 0xFF000000 | (rr << 16) | (gg2 << 8) | bb;
        }
    }

    /**
     * 带皮肤蒙版的变换（v14）。
     * 只有蒙版内的像素参与色温/色调/饱和/亮度变换，蒙版外原样输出 ——
     * 修「改肤色把墙/花丛/衣服一起改掉」。
     *
     * @param y0 当前条带在全图中的起始行
     * @param mask 脸 ROI 的灰度蒙版（0..255）
     * @param mx0/my0/mw/mh 蒙版在全图中的位置与尺寸
     */
    public static void applyMasked(int[] src, int[] dst, int w, int h, int y0, int[] p,
                                   byte[] mask, int mx0, int my0, int mw, int mh) {
        if (src == null || dst == null) return;
        if (p == null || mask == null || isOff(p)) {
            System.arraycopy(src, 0, dst, 0, w * h);
            return;
        }
        final float t = clamp(p[P_TEMP], -50, 50) / 50f;
        final float ti = clamp(p[P_TINT], -50, 50) / 50f;
        final float brightK = 1f + 0.20f * (clamp(p[P_BRIGHT], 0, 100) / 100f);
        final float satK = 1f + 0.55f * (clamp(p[P_SAT], 0, 100) / 100f);
        final float hiK = 0.18f * (clamp(p[P_HI], 0, 100) / 100f);
        final float shK = 0.22f * (clamp(p[P_SHADOW], 0, 100) / 100f);
        final float gr = 1f + 0.10f * t + 0.045f * ti;
        final float gg = 1f - 0.05f * ti;
        final float gb = 1f - 0.10f * t + 0.02f * ti;

        for (int yy = 0; yy < h; yy++) {
            final int mrow = (y0 + yy) - my0;
            final boolean inRow = mrow >= 0 && mrow < mh;
            final int rowOff = yy * w;
            for (int x = 0; x < w; x++) {
                final int i = rowOff + x;
                float wt = 0f;
                if (inRow) {
                    final int mc = x - mx0;
                    if (mc >= 0 && mc < mw) wt = (mask[mrow * mw + mc] & 0xFF) / 255f;
                }
                if (wt <= 0.002f) { dst[i] = src[i]; continue; }

                final int c = src[i];
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                float fr = r * gr * brightK, fg = g * gg * brightK, fb = b * gb * brightK;
                float luma = 0.299f * fr + 0.587f * fg + 0.114f * fb;
                fr = luma + (fr - luma) * satK;
                fg = luma + (fg - luma) * satK;
                fb = luma + (fb - luma) * satK;
                float ln = luma / 255f;
                float hiW = smooth(ln, 0.55f, 1.0f);
                float shW = 1f - smooth(ln, 0.0f, 0.45f);
                float lift = (hiK * hiW + shK * shW) * 255f;
                fr += lift; fg += lift; fb += lift;

                int rr = clamp8(Math.round(fr)), gg2 = clamp8(Math.round(fg)), bb = clamp8(Math.round(fb));
                if (wt < 0.998f) {
                    rr = clamp8(Math.round(r + (rr - r) * wt));
                    gg2 = clamp8(Math.round(g + (gg2 - g) * wt));
                    bb = clamp8(Math.round(b + (bb - b) * wt));
                }
                dst[i] = 0xFF000000 | (rr << 16) | (gg2 << 8) | bb;
            }
        }
    }

    /**
     * 多人版：同一趟条带里合并多个脸部 ROI 的皮肤蒙版（取最大权重），
     * 避免整张全分辨率蒙版占几十 MB，也避免逐脸调用时重复改色。
     */
    public static void applyMaskedMulti(int[] src, int[] dst, int w, int h, int y0, int[] p,
                                        byte[][] masks, int[] mx0s, int[] my0s, int[] mws, int[] mhs) {
        if (src == null || dst == null) return;
        int nr = masks == null || mx0s == null || my0s == null || mws == null || mhs == null ? 0 : masks.length;
        if (p == null || nr == 0 || isOff(p)) {
            System.arraycopy(src, 0, dst, 0, w * h);
            return;
        }
        final float t = clamp(p[P_TEMP], -50, 50) / 50f;
        final float ti = clamp(p[P_TINT], -50, 50) / 50f;
        final float brightK = 1f + 0.20f * (clamp(p[P_BRIGHT], 0, 100) / 100f);
        final float satK = 1f + 0.55f * (clamp(p[P_SAT], 0, 100) / 100f);
        final float hiK = 0.18f * (clamp(p[P_HI], 0, 100) / 100f);
        final float shK = 0.22f * (clamp(p[P_SHADOW], 0, 100) / 100f);
        final float gr = 1f + 0.10f * t + 0.045f * ti;
        final float gg = 1f - 0.05f * ti;
        final float gb = 1f - 0.10f * t + 0.02f * ti;
        final int[] act = new int[nr];
        final int[] rowIdx = new int[nr];
        for (int yy = 0; yy < h; yy++) {
            final int yg = y0 + yy;
            int na = 0;
            for (int r = 0; r < nr; r++) {
                if (masks[r] == null) continue;
                int mrow = yg - my0s[r];
                if (mrow >= 0 && mrow < mhs[r]) { act[na] = r; rowIdx[na] = mrow; na++; }
            }
            final int rowOff = yy * w;
            if (na == 0) {
                System.arraycopy(src, rowOff, dst, rowOff, w);
                continue;
            }
            for (int x = 0; x < w; x++) {
                final int i = rowOff + x;
                float wt = 0f;
                for (int a = 0; a < na; a++) {
                    int r = act[a];
                    int mc = x - mx0s[r];
                    if (mc >= 0 && mc < mws[r]) {
                        float v = (masks[r][rowIdx[a] * mws[r] + mc] & 0xFF) / 255f;
                        if (v > wt) wt = v;
                    }
                }
                if (wt <= 0.002f) { dst[i] = src[i]; continue; }
                final int c = src[i];
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                float fr = r * gr * brightK, fg = g * gg * brightK, fb = b * gb * brightK;
                float luma = 0.299f * fr + 0.587f * fg + 0.114f * fb;
                fr = luma + (fr - luma) * satK;
                fg = luma + (fg - luma) * satK;
                fb = luma + (fb - luma) * satK;
                float ln = luma / 255f;
                float hiW = smooth(ln, 0.55f, 1.0f);
                float shW = 1f - smooth(ln, 0.0f, 0.45f);
                float lift = (hiK * hiW + shK * shW) * 255f;
                fr += lift; fg += lift; fb += lift;
                int rr = clamp8(Math.round(fr)), gg2 = clamp8(Math.round(fg)), bb = clamp8(Math.round(fb));
                if (wt < 0.998f) {
                    rr = clamp8(Math.round(r + (rr - r) * wt));
                    gg2 = clamp8(Math.round(g + (gg2 - g) * wt));
                    bb = clamp8(Math.round(b + (bb - b) * wt));
                }
                dst[i] = 0xFF000000 | (rr << 16) | (gg2 << 8) | bb;
            }
        }
    }

    private static float smooth(float v, float a, float b) {
        if (v <= a) return 0f;
        if (v >= b) return 1f;
        float q = (v - a) / (b - a);
        return q * q * (3f - 2f * q);
    }

    private static int clamp8(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }
    private static int clamp(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }

    public static int[] preset(int idx) {
        if (idx < 0 || idx >= PRESETS.length) idx = 0;
        int[] a = new int[COUNT];
        System.arraycopy(PRESETS[idx], 0, a, 0, COUNT);
        return a;
    }
}
