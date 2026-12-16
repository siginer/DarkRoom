package com.fish.lumixhub;

/**
 * 取景监看辅助的像素分析（直方图 / 斑马 / 峰值对焦）。
 *
 * <p>刻意不依赖 {@code android.graphics}：整条分析管线可以在纯 Java 里跑，
 * {@code tests/LiveAnalyzeTest.java} 用 {@code javac + java} 就能验，不需要真机。</p>
 *
 * <p>输入统一是 {@code int[] argb}（每像素一个 0xAARRGGBB，按行优先排列），
 * 调用方负责先把帧降采样到分析尺寸（取景页用宽 320），这里只管算。</p>
 */
public final class LiveAnalyze {

    private LiveAnalyze() { }

    /** 直方图输出长度：R/G/B/L 各 256 段。 */
    public static final int HIST_LEN = 1024;

    /** Rec.601 亮度（0..255）。 */
    public static int luma(int argb) {
        int r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF;
        return (299 * r + 587 * g + 114 * b) / 1000;
    }

    /**
     * RGB + 亮度直方图。
     *
     * @param argb 像素数组
     * @param out  长度必须 ≥ {@link #HIST_LEN}；写入前会被清零
     *             （0..255 是 R，256..511 是 G，512..767 是 B，768..1023 是亮度）
     */
    public static void histogram(int[] argb, int[] out) {
        if (argb == null || out == null || out.length < HIST_LEN) return;
        for (int i = 0; i < HIST_LEN; i++) out[i] = 0;
        for (int i = 0; i < argb.length; i++) {
            int c = argb[i];
            int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
            out[r]++;
            out[HIST_LEN / 4 + g]++;
            out[HIST_LEN / 2 + b]++;
            out[HIST_LEN / 4 * 3 + (299 * r + 587 * g + 114 * b) / 1000]++;
        }
    }

    /**
     * 斑马纹：亮度达到阈值的像素按斜条纹打上半透明标记，其余保持全透明。
     *
     * @param threshold 亮度阈值（0..255），官方默认接近 100% IRE，即 235 上下
     * @param color     条纹颜色（含 alpha）
     * @param stripe    条纹周期（像素）；实际效果是 {@code ((x+y)/stripe)%2==0} 处落色
     * @return 长度 w*h 的 ARGB 数组，可直接当覆盖层画在预览上
     */
    public static int[] zebra(int[] argb, int w, int h, int threshold, int color, int stripe) {
        int n = Math.max(0, w) * Math.max(0, h);
        int[] out = new int[n];
        if (argb == null || w <= 0 || h <= 0 || argb.length < n) return out;
        int st = Math.max(1, stripe);
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int i = row + x;
                if (luma(argb[i]) >= threshold && ((x + y) / st) % 2 == 0) out[i] = color;
            }
        }
        return out;
    }

    /**
     * 峰值对焦：Sobel 梯度幅值达到阈值的像素打上标记色，其余全透明。
     *
     * <p>边界 1px 不参与（要取上下左右邻居），所以结果比输入小一圈。</p>
     *
     * @param threshold 梯度阈值；越大越只留强边缘
     * @return 长度 w*h 的 ARGB 数组
     */
    public static int[] peaking(int[] argb, int w, int h, int threshold, int color) {
        int n = Math.max(0, w) * Math.max(0, h);
        int[] out = new int[n];
        if (argb == null || w < 3 || h < 3 || argb.length < n) return out;
        int[] l = new int[n];
        for (int i = 0; i < n; i++) l[i] = luma(argb[i]);
        int[] gxs = new int[n];
        int[] gys = new int[n];
        int[] mag = new int[n];
        for (int y = 1; y < h - 1; y++) {
            int row = y * w;
            for (int x = 1; x < w - 1; x++) {
                int i = row + x;
                int gx = -l[i - w - 1] + l[i - w + 1]
                        - 2 * l[i - 1] + 2 * l[i + 1]
                        - l[i + w - 1] + l[i + w + 1];
                int gy = -l[i - w - 1] - 2 * l[i - w] - l[i - w + 1]
                        + l[i + w - 1] + 2 * l[i + w] + l[i + w + 1];
                gxs[i] = gx;
                gys[i] = gy;
                mag[i] = (gx < 0 ? -gx : gx) + (gy < 0 ? -gy : gy);
            }
        }
        // 细化成 1px 边（非极大值抑制）：沿梯度主轴只保留局部峰的第一个像素，解决峰值线条太粗
        for (int y = 1; y < h - 1; y++) {
            int row = y * w;
            for (int x = 1; x < w - 1; x++) {
                int i = row + x;
                int m = mag[i];
                if (m < threshold) continue;
                int gx = gxs[i], gy = gys[i];
                int agx = gx < 0 ? -gx : gx, agy = gy < 0 ? -gy : gy;
                boolean keep;
                if (agx >= agy) {
                    keep = m > mag[i - 1] && m >= mag[i + 1];
                } else {
                    keep = m > mag[i - w] && m >= mag[i + w];
                }
                if (keep) out[i] = color;
            }
        }
        return out;
    }

    /**
     * 假色（false color）色带：亮度落在哪一档就整体换成那一档的颜色。
     *
     * <p>这是**信号可视化色板**，不是界面色 —— 界面颜色一律从 {@code M3} 取，
     * 但假色的意义就在于用一套固定、约定俗成的色带标出曝光位置，
     * 换成主题色就失去意义了。所以这张表是本文件里唯一允许写死色值的地方。</p>
     */
    public static final int[] FALSE_UPPER = {8, 26, 64, 115, 166, 217, 235, 255};
    public static final int[] FALSE_COLORS = {
            0xFF9B59FF,   // 0–8     紫：死黑
            0xFF3D7BFF,   // 9–26    蓝：暗部
            0xFF2FBF71,   // 27–64   绿：偏暗
            0xFF9DA2AB,   // 65–115  灰：中间调
            0xFFF2C94C,   // 116–166 黄：偏亮
            0xFFF2994A,   // 167–217 橙：亮部
            0xFFEB5757,   // 218–235 红：接近过曝
            0xFFFF4FD8    // 236–255 品红：过曝
    };
    public static final String[] FALSE_NAMES = {
            "死黑", "暗部", "偏暗", "中间调", "偏亮", "亮部", "近过曝", "过曝"
    };

    /** 某一档亮度对应的假色。 */
    public static int falseColorOf(int luma) {
        for (int i = 0; i < FALSE_UPPER.length; i++) {
            if (luma <= FALSE_UPPER[i]) return FALSE_COLORS[i];
        }
        return FALSE_COLORS[FALSE_COLORS.length - 1];
    }

    /** 假色覆盖层：整帧按亮度分档换色（不透明，直接取代画面）。 */
    public static int[] falseColor(int[] argb, int w, int h) {
        int n = Math.max(0, w) * Math.max(0, h);
        int[] out = new int[n];
        if (argb == null || w <= 0 || h <= 0 || argb.length < n) return out;
        for (int i = 0; i < n; i++) out[i] = falseColorOf(luma(argb[i]));
        return out;
    }

    /**
     * 把两层覆盖层合成一层：{@code top} 里 alpha 不为 0 的像素覆盖 {@code base}。
     *
     * <p>斑马和峰值同时打开时用一次合成，避免叠加层画两张 Bitmap。</p>
     */
    public static int[] merge(int[] base, int[] top) {
        if (base == null) return top;
        if (top == null) return base;
        int[] out = new int[base.length];
        System.arraycopy(base, 0, out, 0, base.length);
        int n = Math.min(base.length, top.length);
        for (int i = 0; i < n; i++) {
            if ((top[i] >>> 24) != 0) out[i] = top[i];
        }
        return out;
    }
}
