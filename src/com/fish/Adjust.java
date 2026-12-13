package com.fish;

/**
 * 基础调整（照搬图库「编辑 → 调整」里的曝光那一类）：曝光 / 对比度 / 高光 / 阴影 / 饱和度 / 色温。
 *
 * 作用于预览位图和最终全分辨率成片（人像美化页新增的「调整」分组）。
 * 参数范围统一 -50..50，0 = 不动：
 *   曝光   : EV = v/25（-50 → -2EV，+50 → +2EV）
 *   对比度 : S 形，v/50
 *   高光   : 只压/提亮部
 *   阴影   : 只压/提暗部
 *   饱和度 : v/50
 *   色温   : 蓝↔黄
 */
public final class Adjust {

    public static final int COUNT = 6;
    public static final int P_EXPOSURE = 0;
    public static final int P_CONTRAST = 1;
    public static final int P_HIGHLIGHT = 2;
    public static final int P_SHADOW = 3;
    public static final int P_SATURATION = 4;
    public static final int P_TEMP = 5;

    public static final String[] NAMES = {"曝光", "对比度", "高光", "阴影", "饱和度", "色温"};

    private Adjust() { }

    public static int[] defaults() { return new int[COUNT]; }

    public static boolean isOff(int[] a) {
        if (a == null) return true;
        for (int v : a) if (v != 0) return false;
        return true;
    }

    /** px 为 ARGB_8888 数组，原地修改。 */
    public static void apply(int[] px, int w, int h, int[] a) {
        if (px == null || a == null || a.length < COUNT || isOff(a)) return;
        float ev = a[P_EXPOSURE] / 25f;
        float gain = (float) Math.pow(2.0, ev);
        float con = a[P_CONTRAST] / 50f;
        float hi = a[P_HIGHLIGHT] / 50f;
        float sh = a[P_SHADOW] / 50f;
        float sat = 1f + a[P_SATURATION] / 50f;
        float temp = a[P_TEMP] / 50f;
        if (sat < 0f) sat = 0f;

        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            float r = ((c >> 16) & 0xFF);
            float g = ((c >> 8) & 0xFF);
            float b = (c & 0xFF);

            // ① 曝光（线性域乘增益）
            if (gain != 1f) {
                r *= gain;
                g *= gain;
                b *= gain;
            }
            // ② 色温（暖：红↑蓝↓；冷反之）
            if (temp != 0f) {
                float tr = 1f + 0.22f * temp;
                float tb = 1f - 0.22f * temp;
                r *= tr;
                b *= tb;
            }
            r = clamp(r);
            g = clamp(g);
            b = clamp(b);

            // ③ 高光 / 阴影（按亮度分区，平滑过渡）
            if (hi != 0f || sh != 0f) {
                float l = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f;
                if (hi != 0f) {
                    // 只影响 0.5 以上的亮部
                    float m = smooth(l, 0.5f, 1.0f) * hi;
                    r += (255f - r) * m * 0.55f;
                    g += (255f - g) * m * 0.55f;
                    b += (255f - b) * m * 0.55f;
                }
                if (sh != 0f) {
                    // 只影响 0.5 以下的暗部
                    float m = smooth(0.5f - l, 0f, 0.5f) * sh;
                    r += (255f - r) * m * 0.35f * 0.5f;
                    g += (255f - g) * m * 0.35f * 0.5f;
                    b += (255f - b) * m * 0.35f * 0.5f;
                }
            }

            // ④ 对比度（围绕 128 的 S 形）
            if (con != 0f) {
                float f = 1f + 0.75f * con;
                r = 128f + (r - 128f) * f;
                g = 128f + (g - 128f) * f;
                b = 128f + (b - 128f) * f;
            }

            // ⑤ 饱和度
            if (sat != 1f) {
                float l = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                r = l + (r - l) * sat;
                g = l + (g - l) * sat;
                b = l + (b - l) * sat;
            }

            int rr = (int) (clamp(r) + 0.5f);
            int gg = (int) (clamp(g) + 0.5f);
            int bb = (int) (clamp(b) + 0.5f);
            px[i] = 0xFF000000 | (rr << 16) | (gg << 8) | bb;
        }
    }

    private static float smooth(float x, float lo, float hi) {
        if (x <= lo) return 0f;
        if (x >= hi) return 1f;
        float t = (x - lo) / (hi - lo);
        return t * t * (3f - 2f * t);
    }

    private static float clamp(float v) {
        return v < 0f ? 0f : (v > 255f ? 255f : v);
    }
}
