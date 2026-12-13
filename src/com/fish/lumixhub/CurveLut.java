package com.fish.lumixhub;

/**
 * 色调曲线：控制点 → 256 项查找表（纯 Java，不依赖 Android，可单测）。
 *
 * <p>★ 坐标约定（全工程统一，CurveView 同）：</p>
 * <ul>
 *   <li>x = 输入亮度：0=黑（左）→ 1=白（右）；</li>
 *   <li>y = 输出亮度：0=黑（下）→ 1=白（上）。</li>
 * </ul>
 * y 就是 LUT 的输出值，不用再在别处翻来翻去 —— 之前 CurveView 把 y 反着存
 * （左下角记成 (0,1)），生成 LUT 时再翻一次，两处各翻一次最容易错位。</p>
 *
 * <p>插值用单调三次 Hermite（Fritsch–Carlson）：</p>
 * <ul>
 *   <li>严格穿过每个控制点；</li>
 *   <li>控制点共线时结果就是那条直线 ⇒ <b>恒等曲线输出严格恒等 LUT</b>；</li>
 *   <li>不过冲：曲线不会跑到相邻控制点的取值范围之外；</li>
 *   <li>控制点单调时曲线也单调（不会自己造出反转 / 色阶断层）。</li>
 * </ul>
 */
public final class CurveLut {

    /** LUT 项数（8bit 灰阶）。 */
    public static final int SIZE = 256;

    private CurveLut() { }

    /** 恒等控制点：(0,0) (0.5,0.5) (1,1) —— 三点共线，插值结果就是严格恒等。 */
    public static float[] identityPoints() {
        return new float[]{0f, 0f, 0.5f, 0.5f, 1f, 1f};
    }

    /** 恒等 LUT：out[i] == i。 */
    public static int[] identityLut() {
        int[] out = new int[SIZE];
        for (int i = 0; i < SIZE; i++) out[i] = i;
        return out;
    }

    /** 这条 LUT 是不是恒等（没改过）。null 视为恒等。 */
    public static boolean isIdentity(int[] lut) {
        if (lut == null) return true;
        if (lut.length != SIZE) return false;
        for (int i = 0; i < SIZE; i++) if (lut[i] != i) return false;
        return true;
    }

    /**
     * 归一化控制点：
     * <ul>
     *   <li>按 x 升序（稳定排序，x 相同时后加入的点排在后面）；</li>
     *   <li>x / y 都夹到 0..1；</li>
     *   <li>x 重复的点只留最后一个（避免除零和零长度的段）；</li>
     *   <li>不足两个点时退回恒等。</li>
     * </ul>
     *
     * @param pts 扁平数组 [x0,y0,x1,y1,...]
     * @return 归一化后的扁平数组（新的数组，不改入参）
     */
    public static float[] normalize(float[] pts) {
        if (pts == null || pts.length < 4) return identityPoints();
        int n = pts.length / 2;
        float[] xs = new float[n];
        float[] ys = new float[n];
        for (int i = 0; i < n; i++) {
            xs[i] = clamp01(pts[i * 2]);
            ys[i] = clamp01(pts[i * 2 + 1]);
        }
        // 稳定插入排序（按 x 升序）
        for (int i = 1; i < n; i++) {
            float kx = xs[i], ky = ys[i];
            int j = i - 1;
            while (j >= 0 && xs[j] > kx) {
                xs[j + 1] = xs[j];
                ys[j + 1] = ys[j];
                j--;
            }
            xs[j + 1] = kx;
            ys[j + 1] = ky;
        }
        // x 相同的只留最后一个
        int m = 0;
        for (int i = 0; i < n; i++) {
            if (i + 1 < n && xs[i + 1] == xs[i]) continue;
            xs[m] = xs[i];
            ys[m] = ys[i];
            m++;
        }
        // 只剩一个点时也如实返回（一个点没法定义曲线，由 build/eval 兜底成恒等）
        if (m < 1) return identityPoints();
        float[] out = new float[m * 2];
        for (int i = 0; i < m; i++) {
            out[i * 2] = xs[i];
            out[i * 2 + 1] = ys[i];
        }
        return out;
    }

    /**
     * 生成 256 项 LUT。
     *
     * @param pts 控制点（扁平 [x,y,...]，y 为输出亮度）
     * @return 长度 256 的 LUT，取值 0..255
     */
    public static int[] build(float[] pts) {
        int[] out = new int[SIZE];
        float[] p = normalize(pts);
        int n = p.length / 2;
        if (n < 2) return identityLut(); // 一个点定不了曲线
        float[] xs = new float[n];
        float[] ys = new float[n];
        float[] m = new float[n];
        for (int i = 0; i < n; i++) {
            xs[i] = p[i * 2];
            ys[i] = p[i * 2 + 1];
        }
        tangents(xs, ys, m);
        for (int i = 0; i < SIZE; i++) {
            float y = hermite(xs, ys, m, i / 255f);
            int q = Math.round(y * 255f);
            out[i] = q < 0 ? 0 : (q > 255 ? 255 : q);
        }
        return out;
    }

    /**
     * 求曲线在输入 t（0..1）处的输出亮度（0..1）。
     * 与 {@link #build} 用的是同一套插值，单测里用来核对曲线形状。
     */
    public static float eval(float[] pts, float t) {
        float[] p = normalize(pts);
        int n = p.length / 2;
        if (n < 2) return clamp01(t); // 一个点定不了曲线 → 恒等
        float[] xs = new float[n];
        float[] ys = new float[n];
        float[] m = new float[n];
        for (int i = 0; i < n; i++) {
            xs[i] = p[i * 2];
            ys[i] = p[i * 2 + 1];
        }
        tangents(xs, ys, m);
        return hermite(xs, ys, m, clamp01(t));
    }

    // ---------------- 内部 ----------------

    /**
     * Fritsch–Carlson 单调斜率：
     * <ul>
     *   <li>端点用单边差分，中间用两边差分的平均；</li>
     *   <li>斜率与区间方向不一致时置 0（避免自己造出拐点）；</li>
     *   <li>α²+β² &gt; 9 时整体缩回，保证不过冲。</li>
     * </ul>
     */
    private static void tangents(float[] xs, float[] ys, float[] m) {
        int n = xs.length;
        if (n < 2) return;
        int seg = n - 1;
        float[] d = new float[seg];
        for (int i = 0; i < seg; i++) {
            float dx = xs[i + 1] - xs[i];
            d[i] = dx == 0f ? 0f : (ys[i + 1] - ys[i]) / dx;
        }
        m[0] = d[0];
        m[n - 1] = d[seg - 1];
        for (int i = 1; i < n - 1; i++) m[i] = (d[i - 1] + d[i]) * 0.5f;
        for (int i = 0; i < seg; i++) {
            if (d[i] == 0f) {
                m[i] = 0f;
                m[i + 1] = 0f;
                continue;
            }
            float a = m[i] / d[i];
            float b = m[i + 1] / d[i];
            if (a < 0f) m[i] = 0f;
            if (b < 0f) m[i + 1] = 0f;
            a = m[i] / d[i];
            b = m[i + 1] / d[i];
            float s = a * a + b * b;
            if (s > 9f) {
                float tau = 3f / (float) Math.sqrt(s);
                m[i] = tau * a * d[i];
                m[i + 1] = tau * b * d[i];
            }
        }
    }

    /** 三次 Hermite 求值：区间外取端点值，区间内插值，结果夹在 0..1。 */
    private static float hermite(float[] xs, float[] ys, float[] m, float x) {
        int n = xs.length;
        if (n < 2) return clamp01(ys[0]);
        int seg = 0;
        while (seg < n - 2 && x > xs[seg + 1]) seg++;
        float x0 = xs[seg];
        float x1 = xs[seg + 1];
        if (x <= x0) return clamp01(ys[seg]);
        if (x >= x1) return clamp01(ys[seg + 1]);
        float h = x1 - x0;
        float t = (x - x0) / h;
        float t2 = t * t;
        float t3 = t2 * t;
        float h00 = 2f * t3 - 3f * t2 + 1f;
        float h10 = t3 - 2f * t2 + t;
        float h01 = -2f * t3 + 3f * t2;
        float h11 = t3 - t2;
        float y = h00 * ys[seg] + h10 * h * m[seg] + h01 * ys[seg + 1] + h11 * h * m[seg + 1];
        return clamp01(y);
    }

    private static float clamp01(float v) {
        if (v < 0f) return 0f;
        if (v > 1f) return 1f;
        return v;
    }
}
