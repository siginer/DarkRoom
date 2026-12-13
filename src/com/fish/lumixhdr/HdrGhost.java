package com.fish.lumixhdr;

/**
 * 运动鬼影抑制（ghosting rejection）—— 判定「某一帧在这个像素上是否还和基准帧
 * 对得上」，对不上就把这帧在这里的权重降下来。
 *
 * 为什么现在需要它：包围曝光各帧之间隔了 1/3~1 秒，手持抖动、被摄体移动都会让
 * 同一个像素在不同帧里拍到不同的东西。Mertens 融合是「逐像素挑曝光好的那一帧」，
 * 一旦挑中了「动过的那张」，画面上就会出现同一个物体两份的重影。
 * 现在的管线里除了「边缘参考锁定」（只在强边缘 ±2px 用基准帧）之外，
 * **完全没有基于内容一致性的鬼影剔除**。
 *
 * 怎么判：用局部归一化互相关（NCC，9x9 窗口）。
 *   · NCC 对「线性缩放」不变 —— 不同曝光正好就是线性缩放，所以
 *     ±1EV / ±2EV 的曝光差不会被误判成运动；
 *   · NCC 对整体亮度偏移也不变；
 *   · 被摄体动了 → 窗口内的结构变了 → NCC 掉下来。
 * 为什么必须「局部」：整图相关度会被大片静止背景稀释，定位不到「哪一块动了」。
 *
 * 保守设计（静止画面必须完全不受影响）：
 *   · 局部方差太低的平坦区域直接不判定（那里本来就没有鬼影可判，
 *     而且暗部噪声会把 NCC 拉低，误判风险最高）；
 *   · 只有 NCC 明显偏低才降权，且最多降到 floor（留一点，避免出现硬缝）；
 *   · 降权作用在「原始权重」上，之后统一重新归一化，权重和仍然是 1。
 *
 * 纯 Java、无 Android 依赖 → 可单测（tests/HdrPipelineTest.java）。
 */
public final class HdrGhost {

    private HdrGhost() { }

    /** 判定参数（保守默认值，见类注释）。 */
    public static final class Options {
        /** 总开关 */
        public boolean enabled = true;
        /** NCC >= 此值 = 一致，不降权 */
        public float t0 = 0.60f;
        /** NCC <= 此值 = 完全对不上，降到 floor */
        public float t1 = 0.25f;
        /** 最狠也保留这么多（0 = 完全踢掉，>0 = 避免硬缝） */
        public float floor = 0.20f;
        /**
         * 参考帧的局部方差下限：低于它 = 这一块本来就没有可靠结构，不判定。
         *
         * 这条门限同时挡住「暗部噪声区」—— 那里 NCC 本来就接近 0，
         * 判成运动就会把多帧降噪的收益也一起毁掉。
         */
        public float minVar = 5e-4f;
        /**
         * 待检帧的局部方差相对参考帧的下限。
         *
         * 为什么不能也用绝对值：曝光差 1 档，帧里的结构强度就差 4 倍（振幅差 2 倍），
         * 差 2 档差 16 倍 —— 用绝对门限的话，欠曝帧永远被判成「没有结构」，
         * 鬼影抑制恰恰在最该生效的欠曝帧上失效。所以这里用相对门限。
         */
        public float minVarRatio = 0.04f;
        /** NCC 窗口半径（工作分辨率像素） */
        public int radius = 4;
    }

    /**
     * 逐像素降权系数。
     *
     * @param ref 基准帧亮度（0..1），已与 mov 对齐
     * @param mov 待检帧亮度（0..1）
     * @return 长度 w*h，1 = 不降权，floor = 降到最狠
     */
    public static float[] factor(float[] ref, float[] mov, int w, int h, Options o) {
        final int n = w * h;
        float[] out = new float[n];
        if (o == null || !o.enabled || ref == null || mov == null) {
            java.util.Arrays.fill(out, 1f);
            return out;
        }
        if (ref.length < n || mov.length < n) {
            java.util.Arrays.fill(out, 1f);
            return out;
        }
        final int r = Math.max(1, o.radius);
        // 3 抽头预模糊：压掉暗部噪声，也把「对齐还差 1px」的影响摊薄，
        // 否则静态画面的 NCC 会被亚像素残差压低而误判成运动。
        float[] a = blur3(ref, w, h);
        float[] b = blur3(mov, w, h);
        // 局部一阶/二阶矩（盒式均值实现，滑动窗口和）
        float[] sa = boxAvg(a, w, h, r);
        float[] sb = boxAvg(b, w, h, r);
        float[] saa = boxAvg(mul(a, a), w, h, r);
        float[] sbb = boxAvg(mul(b, b), w, h, r);
        float[] sab = boxAvg(mul(a, b), w, h, r);
        final float span = o.t0 - o.t1;
        for (int i = 0; i < n; i++) {
            float ma = sa[i], mb = sb[i];
            float va = saa[i] - ma * ma;
            float vb = sbb[i] - mb * mb;
            // 参考帧没有可靠结构 → 不判定（平坦区域 / 暗部噪声区）
            if (va < o.minVar) { out[i] = 1f; continue; }
            // 待检帧的结构比参考帧弱太多（曝光差导致）→ 不判定
            if (vb < o.minVar * o.minVarRatio) { out[i] = 1f; continue; }
            float cov = sab[i] - ma * mb;
            float d = (float) Math.sqrt(va * vb);
            if (d < 1e-12f) { out[i] = 1f; continue; }
            float ncc = cov / d;
            if (ncc >= o.t0) { out[i] = 1f; continue; }
            if (ncc <= o.t1) { out[i] = o.floor; continue; }
            float t = (ncc - o.t1) / span;          // 0..1
            out[i] = o.floor + (1f - o.floor) * t;
        }
        return out;
    }

    /** 被降权像素的占比（用于日志/守门：占比过大说明参数不对，应当整帧放弃） */
    public static float penalizedRatio(float[] f) {
        if (f == null || f.length == 0) return 0f;
        int c = 0;
        for (float v : f) if (v < 0.999f) c++;
        return (float) c / (float) f.length;
    }

    // ------------------------------------------------------------------

    private static float[] mul(float[] a, float[] b) {
        float[] o = new float[a.length];
        for (int i = 0; i < a.length; i++) o[i] = a[i] * b[i];
        return o;
    }

    /** 3 抽头 [1 2 1]/4 可分离模糊，边缘 clamp */
    private static float[] blur3(float[] src, int w, int h) {
        float[] tmp = new float[w * h];
        float[] out = new float[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float l = src[row + (x > 0 ? x - 1 : 0)];
                float c = src[row + x];
                float rr = src[row + (x < w - 1 ? x + 1 : w - 1)];
                tmp[row + x] = (l + 2 * c + rr) * 0.25f;
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float u = tmp[(y > 0 ? y - 1 : 0) * w + x];
                float c = tmp[y * w + x];
                float d = tmp[(y < h - 1 ? y + 1 : h - 1) * w + x];
                out[y * w + x] = (u + 2 * c + d) * 0.25f;
            }
        }
        return out;
    }

    /** 可分离盒式均值（滑动窗口和，边缘 clamp） */
    private static float[] boxAvg(float[] src, int w, int h, int r) {
        float[] tmp = new float[w * h];
        float[] out = new float[w * h];
        final float inv = 1f / (2 * r + 1);
        for (int y = 0; y < h; y++) {
            int row = y * w;
            float sum = 0;
            for (int t = -r; t <= r; t++) sum += src[row + clamp(t, w)];
            for (int x = 0; x < w; x++) {
                tmp[row + x] = sum * inv;
                int add = x + r + 1, sub = x - r;
                sum += src[row + (add >= w ? w - 1 : add)] - src[row + (sub < 0 ? 0 : sub)];
            }
        }
        for (int x = 0; x < w; x++) {
            float sum = 0;
            for (int t = -r; t <= r; t++) sum += tmp[clamp(t, h) * w + x];
            for (int y = 0; y < h; y++) {
                out[y * w + x] = sum * inv;
                int add = y + r + 1, sub = y - r;
                sum += tmp[(add >= h ? h - 1 : add) * w + x] - tmp[(sub < 0 ? 0 : sub) * w + x];
            }
        }
        return out;
    }

    private static int clamp(int v, int n) {
        return v < 0 ? 0 : (v >= n ? n - 1 : v);
    }
}
