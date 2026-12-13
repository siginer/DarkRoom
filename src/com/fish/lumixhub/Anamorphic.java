package com.fish.lumixhub;

import java.util.Locale;

/**
 * 反挤压（anamorphic de-squeeze）换算：纯数学，不依赖 Android。
 *
 * <p>变形宽银幕镜头拍出来的画面是横向压扁的，反挤压就是把那一个维度按倍率拉回来：
 * <b>水平</b>方向 = 把宽按倍率拉宽（画幅变宽），<b>垂直</b>方向 = 把高按倍率拉高。
 * 这里只负责「输入尺寸 + 倍率 + 方向 → 输出尺寸」的换算与上限钳制，
 * 真正的位图缩放由 EditorPage 的几何阶段完成。</p>
 *
 * <p>上限有两条，缺一不可：
 *   1. 长边 ≤ {@link #MAX_LONG_EDGE}（16384px）：倍率最多 4×，长边先兜住；
 *   2. 总像素 ≤ {@link #MAX_PIXELS}（4096×3072）：长边上限管不住极端画幅 ——
 *      4× 倍率会把像素数翻 4 倍，只看长边照样能撑出几百 MB 的位图，直接 OOM。
 * 超限时等比缩到上限（不静默丢精度：面板上会说明一句）。</p>
 */
public final class Anamorphic {

    private Anamorphic() { }

    /** 倍率下限：1.00 = 关闭（整条管线必须是 no-op）。 */
    public static final float MIN_FACTOR = 1.00f;
    /** 倍率上限。 */
    public static final float MAX_FACTOR = 4.00f;
    /** 步进：0.01。 */
    public static final float STEP = 0.01f;

    /** 反挤压后长边的像素上限。 */
    public static final int MAX_LONG_EDGE = 16384;
    /** 反挤压后的总像素预算（4096×3072）：超过就等比缩回去，避免 OOM。 */
    public static final int MAX_PIXELS = 4096 * 3072;

    /** 常见倍率（预设芯片）。 */
    private static final float[] PRESETS = {1.33f, 1.5f, 1.8f, 2.0f, 2.39f, 2.66f, 3.0f};
    /** 预设芯片的显示名（与 {@link #PRESETS} 一一对应）。 */
    private static final String[] PRESET_LABELS = {"1.33×", "1.5×", "1.8×", "2.0×", "2.39×", "2.66×", "3.0×"};

    /** 滑杆刻度数量：1.00 – 4.00，步进 0.01 → 301 档。 */
    public static int stepCount() {
        return Math.round((MAX_FACTOR - MIN_FACTOR) / STEP) + 1;
    }

    /** 预设个数。 */
    public static int presetCount() { return PRESETS.length; }

    /** 第 i 个预设倍率（越界返回下限值）。 */
    public static float presetAt(int i) {
        return (i >= 0 && i < PRESETS.length) ? PRESETS[i] : MIN_FACTOR;
    }

    /** 第 i 个预设的显示名（越界返回「1.00×」）。 */
    public static String presetLabel(int i) {
        return (i >= 0 && i < PRESET_LABELS.length) ? PRESET_LABELS[i] : "1.00×";
    }

    /**
     * 倍率钳制：落到 [1.00, 4.00] 并对齐到 0.01 步进。
     *
     * <p>NaN / 无穷按「关闭」处理（当关闭用，不让脏值把渲染搞崩）。</p>
     */
    public static float clampFactor(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return MIN_FACTOR;
        if (v < MIN_FACTOR) v = MIN_FACTOR;
        if (v > MAX_FACTOR) v = MAX_FACTOR;
        return Math.round(v * 100f) / 100f;
    }

    /** 是否等于关闭（倍率 1.00）：关闭时整条管线必须是 no-op，像素一个不改。 */
    public static boolean isOff(float v) {
        return clampFactor(v) <= MIN_FACTOR + 1e-4f;
    }

    /** 两个倍率是否落在同一个 0.01 步进上（芯片选中态用）。 */
    public static boolean sameFactor(float a, float b) {
        return Math.abs(clampFactor(a) - clampFactor(b)) < 1e-4f;
    }

    /** 滑杆刻度：倍率 → 0..300 的整数位置。 */
    public static int stepIndex(float v) {
        int i = Math.round((clampFactor(v) - MIN_FACTOR) / STEP);
        if (i < 0) i = 0;
        int max = stepCount() - 1;
        if (i > max) i = max;
        return i;
    }

    /** 滑杆刻度 → 倍率。 */
    public static float factorFromIndex(int i) {
        int max = stepCount() - 1;
        if (i < 0) i = 0;
        if (i > max) i = max;
        // 再钳一次：1.00 + 139*0.01 在 float 下是 2.3899999，对齐到 0.01 才不会漂
        return clampFactor(MIN_FACTOR + i * STEP);
    }

    /**
     * 按倍率与方向算出目标尺寸（已含长边上限与像素预算）。
     *
     * @param w       原宽
     * @param h       原高
     * @param factor  倍率（1.00 = 不处理）
     * @param vertical true = 把高按倍率拉高；false = 把宽按倍率拉宽
     * @return {宽, 高}
     */
    public static int[] targetSize(int w, int h, float factor, boolean vertical) {
        return targetSize(w, h, factor, vertical, MAX_LONG_EDGE, MAX_PIXELS);
    }

    /**
     * 按倍率与方向算出目标尺寸（上限可传，便于单测）。
     *
     * @param maxLongEdge 长边上限（&lt;=0 = 不限制）
     * @param maxPixels   总像素预算（&lt;=0 = 不限制）
     * @return {宽, 高}
     */
    public static int[] targetSize(int w, int h, float factor, boolean vertical,
                                   int maxLongEdge, int maxPixels) {
        if (w < 1) w = 1;
        if (h < 1) h = 1;
        float f = clampFactor(factor);
        int tw, th;
        if (vertical) {
            tw = w;
            th = Math.round(h * f);
        } else {
            tw = Math.round(w * f);
            th = h;
        }
        if (tw < 1) tw = 1;
        if (th < 1) th = 1;

        // ① 长边上限
        int longEdge = Math.max(tw, th);
        if (maxLongEdge > 0 && longEdge > maxLongEdge) {
            float sc = maxLongEdge / (float) longEdge;
            tw = Math.max(1, Math.round(tw * sc));
            th = Math.max(1, Math.round(th * sc));
        }
        // ② 像素预算：长边上限管不住极端画幅（4× 倍率像素数翻 4 倍）
        if (maxPixels > 0) {
            long px = (long) tw * (long) th;
            if (px > maxPixels) {
                float sc = (float) Math.sqrt((double) maxPixels / (double) px);
                tw = Math.max(1, Math.round(tw * sc));
                th = Math.max(1, Math.round(th * sc));
            }
        }
        return new int[]{tw, th};
    }

    /** 反挤压后的尺寸是否超限（超了就要等比缩到上限，面板上也要说明一句）。 */
    public static boolean exceedsLimit(int w, int h, float factor, boolean vertical) {
        return exceedsLimit(w, h, factor, vertical, MAX_LONG_EDGE, MAX_PIXELS);
    }

    /** 反挤压后的尺寸是否超限（上限可传，便于单测）。 */
    public static boolean exceedsLimit(int w, int h, float factor, boolean vertical,
                                       int maxLongEdge, int maxPixels) {
        if (maxLongEdge <= 0 && maxPixels <= 0) return false;
        float f = clampFactor(factor);
        if (f <= MIN_FACTOR + 1e-4f) return false;
        if (w < 1) w = 1;
        if (h < 1) h = 1;
        int tw = vertical ? w : Math.round(w * f);
        int th = vertical ? Math.round(h * f) : h;
        if (maxLongEdge > 0 && Math.max(tw, th) > maxLongEdge) return true;
        if (maxPixels > 0 && (long) tw * (long) th > maxPixels) return true;
        return false;
    }

    /** 读数格式：两位小数（1.50 / 2.39）。 */
    public static String format(float v) {
        return String.format(Locale.US, "%.2f", clampFactor(v));
    }
}
