import com.fish.lumixhdr.HdrGhost;
import com.fish.lumixhdr.HdrMertens;
import com.fish.lumixhdr.HdrUpscale;

/**
 * HDR 合成管线纯 Java 单测（不依赖 Android / JUnit）：javac + java 直接跑。
 *
 * 编译运行（tests/org/json 是给 PC 用的最小 org.json 替身）：
 *   javac -encoding UTF-8 -d build/test-classes \
 *       src/com/fish/lumixhdr/HdrMertens.java src/com/fish/lumixhdr/HdrGhost.java \
 *       src/com/fish/lumixhdr/HdrUpscale.java tests/HdrPipelineTest.java
 *   java -cp build/test-classes HdrPipelineTest
 *
 * 覆盖：
 *   · 运动鬼影抑制（HdrGhost）：静止画面必须完全不降权、曝光差不能被误判成运动、
 *     无关内容要能被判出来、平坦区域不判定；
 *   · 融合端到端（HdrMertens.process）：静止素材开/关鬼影抑制输出必须一致；
 *     运动物体在开启抑制后要回到基准帧（鬼影消失）；
 *   · 权重函数：高光由欠曝帧接管（不能一片死白）、中灰不被拉偏；
 *   · 量化 + 抖动（HdrUpscale）：四舍五入不偏暗、半值被抖动打散、越界 clamp；
 *   · 上采样映射（HdrUpscale）：中心对齐 + 边缘 clamp + 线性斜坡插值正确；
 *   · 参数口径：refBiasFor 映射、UI 默认值与内核默认值一致。
 *
 * 覆盖不到的（原因见交付报告）：对齐/融合的端到端像素结果依赖 Android 的
 * Bitmap 与真机素材，FullResMerger 的条带索引同理（依赖 android.graphics.Bitmap）。
 */
public final class HdrPipelineTest {

    private static int pass;
    private static int fail;

    private static final int W = 96;
    private static final int H = 72;

    public static void main(String[] args) {
        ghostStaticIsInert();
        ghostIsExposureInvariant();
        ghostDetectsUnrelated();
        ghostFlatAreaNotJudged();
        fusionStaticUnchanged();
        fusionMotionSuppressed();
        fusionRecoversHighlight();
        fusionKeepsMidGray();
        quantizeRoundsNotTruncates();
        quantizeDithersHalfValue();
        quantizeClamps();
        ditherIsWhite();
        upscaleXMap();
        upscaleYMap();
        upscaleSampleRow();
        refBiasMapping();
        defaultsMatchKernel();
        System.out.println("HdrPipelineTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    // ================= 运动鬼影抑制 =================

    /** 静止画面：同一张图跟自己比，局部 NCC = 1，绝不能降权 */
    private static void ghostStaticIsInert() {
        float[] s = scene(W, H, 0);
        float[] f = HdrGhost.factor(s, s.clone(), W, H, new HdrGhost.Options());
        int bad = 0;
        for (float v : f) if (v < 0.999f) bad++;
        eq("鬼影：静止画面降权像素数", 0, bad);
    }

    /** 曝光差（线性缩放）不能被误判成运动 —— NCC 对缩放不变 */
    private static void ghostIsExposureInvariant() {
        float[] s = scene(W, H, 0);
        float[] dark = new float[s.length];
        for (int i = 0; i < s.length; i++) dark[i] = s[i] * 0.25f;   // -2EV
        float[] f = HdrGhost.factor(s, dark, W, H, new HdrGhost.Options());
        int bad = 0;
        for (float v : f) if (v < 0.999f) bad++;
        eq("鬼影：-2EV 曝光差不降权像素数", 0, bad);

        // 整体亮度偏置同样不该影响判定
        float[] off = new float[s.length];
        for (int i = 0; i < s.length; i++) off[i] = s[i] + 0.08f;
        float[] f2 = HdrGhost.factor(s, off, W, H, new HdrGhost.Options());
        int bad2 = 0;
        for (float v : f2) if (v < 0.999f) bad2++;
        eq("鬼影：亮度偏移不降权像素数", 0, bad2);
    }

    /** 内容完全无关（不同纹理）→ 必须判出来并强降权 */
    private static void ghostDetectsUnrelated() {
        float[] a = scene(W, H, 0);
        float[] b = scene(W, H, 1);       // 换一套纹理
        float[] f = HdrGhost.factor(a, b, W, H, new HdrGhost.Options());
        int strong = 0;
        for (float v : f) if (v <= 0.25f) strong++;
        true_("鬼影：无关内容被判为强降权", strong > f.length / 2);
        true_("鬼影：降权比例可统计", HdrGhost.penalizedRatio(f) > 0.5f);
    }

    /** 平坦区域（局部方差≈0）不判定 —— 暗部噪声不该被当成运动 */
    private static void ghostFlatAreaNotJudged() {
        float[] flat = new float[W * H];
        float[] noise = new float[W * H];
        java.util.Random rnd = new java.util.Random(7);
        for (int i = 0; i < flat.length; i++) {
            flat[i] = 0.2f;
            noise[i] = 0.2f + (rnd.nextFloat() - 0.5f) * 0.02f;   // 只有噪声
        }
        float[] f = HdrGhost.factor(flat, noise, W, H, new HdrGhost.Options());
        int bad = 0;
        for (float v : f) if (v < 0.999f) bad++;
        eq("鬼影：平坦噪声区不降权像素数", 0, bad);
    }

    // ================= 融合端到端 =================

    /** 静止素材：开/关鬼影抑制，输出必须一致 */
    private static void fusionStaticUnchanged() {
        float[] s = scene(W, H, 0);
        int[][] frames = new int[][]{
                grayFrame(s, 1.0f), grayFrame(s, 0.5f), grayFrame(s, 0.25f)};
        int[] withGuard = fuse(frames, true);
        int[] without = fuse(frames, false);
        int maxDiff = 0;
        long sum = 0;
        for (int i = 0; i < withGuard.length; i++) {
            int d = Math.abs(red(withGuard[i]) - red(without[i]));
            if (d > maxDiff) maxDiff = d;
            sum += d;
        }
        eq("融合：静止素材开/关鬼影抑制最大像素差", 0, maxDiff);
        eq("融合：静止素材开/关鬼影抑制平均像素差", 0L, sum);
    }

    /**
     * 运动素材：开启抑制后，运动区域应该回到基准帧（鬼影消失）。
     *
     * 这里把 refBias 调成 1，是为了把「鬼影抑制本身的作用」单独隔离出来：
     * 默认 refBias=5 时基准帧权重本来就压过其它帧，鬼影已经被压得很小，
     * 两种设置下的输出差别淹没在其它效应里。
     */
    private static void fusionMotionSuppressed() {
        float[] s = scene(W, H, 0);
        // 基准帧：物体区纹理是相位 0；另一帧：同一块地方纹理换了相位（= 物体动了）
        float[] moved = s.clone();
        repaintPhase(moved, 24, 16, 26, 26, (float) Math.PI);
        repaintPhase(s, 24, 16, 26, 26, 0f);
        int[][] frames = new int[][]{
                grayFrame(s, 1.0f), grayFrame(moved, 0.5f), grayFrame(s, 0.25f)};
        int[] withGuard = fuse(frames, true, 1f);
        int[] without = fuse(frames, false, 1f);
        int ox = 24, oy = 16, ow = 26, oh = 26;
        double dGuard = meanDiff(withGuard, frames[0], ox, oy, ow, oh);
        double dPlain = meanDiff(without, frames[0], ox, oy, ow, oh);
        true_("融合：开启鬼影抑制后运动区域更接近基准帧（"
                + fmt(dGuard) + " < " + fmt(dPlain) + "）", dGuard < dPlain * 0.9);
    }

    /** 高光恢复：基准帧过曝的地方，应该由欠曝帧接管（不能一片死白） */
    private static void fusionRecoversHighlight() {
        float[] s = scene(W, H, 0);
        // 在一块区域把基准帧打成纯白，其余不变
        float[] blown = s.clone();
        for (int y = 20; y < 44; y++) {
            for (int x = 20; x < 50; x++) blown[y * W + x] = 1.0f;
        }
        int[][] frames = new int[][]{
                grayFrame(blown, 1.0f), grayFrame(s, 0.35f), grayFrame(s, 0.12f)};
        int[] out = fuse(frames, false);
        float v = red(out[32 * W + 32]) / 255f;
        true_("融合：基准帧过曝处由欠曝帧接管（值=" + fmt(v) + "）", v > 0.3f && v < 0.99f);
    }

    /** 中灰不被拉偏：整幅中灰的融合结果应该还在中灰附近 */
    private static void fusionKeepsMidGray() {
        float[] s = new float[W * H];
        java.util.Random rnd = new java.util.Random(3);
        for (int i = 0; i < s.length; i++) {
            s[i] = 0.45f + (rnd.nextFloat() - 0.5f) * 0.10f;
        }
        int[][] frames = new int[][]{
                grayFrame(s, 1.0f), grayFrame(s, 0.5f), grayFrame(s, 0.25f)};
        int[] out = fuse(frames, false);
        double sum = 0;
        for (int i = 0; i < out.length; i++) sum += red(out[i]);
        double mean = sum / out.length / 255.0;
        true_("融合：中灰均值没被拉偏（mean=" + fmt(mean) + "）", mean > 0.35 && mean < 0.62);
    }

    // ================= 量化 + 抖动 =================

    /** 四舍五入，不是截断 —— 截断会让整幅成片系统性地暗半级 */
    private static void quantizeRoundsNotTruncates() {
        eq("量化：10.6 进位", 11, HdrUpscale.quantize(10.6f, 0f));
        eq("量化：10.4 不进位", 10, HdrUpscale.quantize(10.4f, 0f));
        eq("量化：0.5 进位", 1, HdrUpscale.quantize(0.5f, 0f));
        // 大量取整的平均误差应接近 0（截断的话是 -0.5）
        double err = 0;
        for (int i = 0; i < 1000; i++) {
            float v = 10.25f + i * 0.01f;
            err += HdrUpscale.quantize(v, 0f) - v;
        }
        err /= 1000.0;
        true_("量化：平均误差接近 0（=" + fmt(err) + "）", Math.abs(err) < 0.01);
    }

    /** 半值必须被抖动打散，否则就是固定偏一档 */
    private static void quantizeDithersHalfValue() {
        int c127 = 0, c128 = 0, other = 0;
        double sum = 0;
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                int v = HdrUpscale.quantize(127.5f, x, y);
                if (v == 127) c127++;
                else if (v == 128) c128++;
                else other++;
                sum += v;
            }
        }
        eq("抖动：半值只落在两档上", 0, other);
        true_("抖动：两档都有（127=" + c127 + " 128=" + c128 + "）",
                c127 > 1000 && c128 > 1000);
        true_("抖动：两档数量接近", Math.abs(c127 - c128) < 500);
        double mean = sum / (64.0 * 64.0);
        true_("抖动：均值无偏（=" + fmt(mean) + "）", Math.abs(mean - 127.5) < 0.2);
    }

    private static void quantizeClamps() {
        eq("量化：负数夹到 0", 0, HdrUpscale.quantize(-3f, 0f));
        eq("量化：超界夹到 255", 255, HdrUpscale.quantize(300f, 0f));
        eq("量化：带抖动也不越界", 255, HdrUpscale.quantize(255.4f, 0.49f));
        eq("量化：带抖动不越下界", 0, HdrUpscale.quantize(-0.4f, -0.49f));
    }

    /** 抖动噪声本身：均匀、均值 0.5（换算成偏移是 0）、相邻像素不相关 */
    private static void ditherIsWhite() {
        double sum = 0;
        int n = 0;
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                float u = HdrUpscale.noise(x, y);
                if (u < 0f || u >= 1f) { eq("抖动：取值范围", 0, 1); return; }
                sum += u;
                n++;
            }
        }
        double mean = sum / n;
        true_("抖动：均值约 0.5（=" + fmt(mean) + "）", Math.abs(mean - 0.5) < 0.02);
        // 相邻像素差的相关性应接近 0
        double sxy = 0, sx = 0, sy = 0, sxx = 0, syy = 0;
        int m = 0;
        for (int y = 1; y < 63; y++) {
            for (int x = 1; x < 63; x++) {
                double a = HdrUpscale.noise(x, y);
                double b = HdrUpscale.noise(x + 1, y);
                sxy += a * b; sx += a; sy += b; sxx += a * a; syy += b * b;
                m++;
            }
        }
        double cov = sxy / m - (sx / m) * (sy / m);
        double var = Math.sqrt((sxx / m - (sx / m) * (sx / m))
                * (syy / m - (sy / m) * (sy / m)));
        true_("抖动：相邻像素不相关（corr=" + fmt(var > 0 ? cov / var : 0) + "）",
                Math.abs(cov / (var > 0 ? var : 1)) < 0.1);
    }

    // ================= 上采样映射 =================

    /** 中心对齐 + 边缘 clamp（口径与 Bitmap.createScaledBitmap(filter=true) 一致） */
    private static void upscaleXMap() {
        int dw = 8;
        int[] x0 = new int[dw], x1 = new int[dw];
        float[] wx = new float[dw];
        HdrUpscale.buildXMap(4, dw, x0, x1, wx);
        eq("上采样：首列夹到源 0", 0, x0[0]);
        eq("上采样：首列权重", 0f, wx[0]);
        eq("上采样：第 1 列源下标", 0, x0[1]);
        true_("上采样：第 1 列权重", wx[1] > 0.2f && wx[1] < 0.3f);
        eq("上采样：末列夹到源末", 3, x0[dw - 1]);
        eq("上采样：末列权重", 0f, wx[dw - 1]);
        for (int x = 0; x < dw; x++) {
            if (x1[x] < x0[x] || x1[x] > 3 || wx[x] < 0f || wx[x] > 1f) {
                eq("上采样：映射越界", 0, 1);
                return;
            }
        }
        eq("上采样：映射全部合法", 0, 0);
    }

    private static void upscaleYMap() {
        int[] sy = new int[2];
        float[] wy = new float[1];
        HdrUpscale.yMap(4, 8, 0, sy, wy);
        eq("上采样：首行夹到源 0", 0, sy[0]);
        HdrUpscale.yMap(4, 8, 7, sy, wy);
        eq("上采样：末行夹到源末", 3, sy[0]);
        eq("上采样：末行权重", 0f, wy[0]);
    }

    /** 线性斜坡插值必须精确 */
    private static void upscaleSampleRow() {
        int sw = 4, dw = 8;
        float[] src = new float[sw];
        for (int i = 0; i < sw; i++) src[i] = i * 0.25f;
        int[] x0 = new int[dw], x1 = new int[dw];
        float[] wx = new float[dw];
        HdrUpscale.buildXMap(sw, dw, x0, x1, wx);
        float[] dr = new float[dw];
        HdrUpscale.sampleRow(src, src, src, sw, 0, x0, x1, wx, dw, dr, dr, dr);
        // 目标像素中心对应的源坐标 = (x+0.5)*0.5-0.5，夹到 [0,3]
        for (int x = 0; x < dw; x++) {
            double want = Math.max(0, Math.min(3, (x + 0.5) * 0.5 - 0.5)) * 0.25;
            if (Math.abs(dr[x] - want) > 1e-5) {
                eq("上采样：第 " + x + " 列插值", (float) want, dr[x]);
                return;
            }
        }
        eq("上采样：斜坡插值全部精确", 0, 0);
    }

    // ================= 参数口径 =================

    /** 「暗部锚定」→ 参考帧权重：默认值必须落在内核一直用的 5 */
    private static void refBiasMapping() {
        eq("锚定 0 → refBias 1", 1f, HdrMertens.refBiasFor(0.0));
        eq("锚定 0.25 → refBias 5（= 内核旧默认，成片不变）", 5f, HdrMertens.refBiasFor(0.25));
        eq("锚定 0.5 → refBias 9", 9f, HdrMertens.refBiasFor(0.5));
        eq("锚定 1 → refBias 17", 17f, HdrMertens.refBiasFor(1.0));
    }

    /** UI 滑块默认值必须等于内核默认值，否则滑块是死的 */
    private static void defaultsMatchKernel() {
        HdrMertens.Params p = new HdrMertens.Params();
        eq("内核默认 S 曲线 = UI 默认", HdrMertens.DEFAULT_SCURVE, p.sCurve);
        eq("内核默认 USM = UI 默认", HdrMertens.DEFAULT_SHARPEN, p.sharpen);
        eq("内核默认 refBias = 锚定默认值映射值", HdrMertens.refBiasFor(0.25), p.refBias);
    }

    // ================= 工具 =================

    private static int[] fuse(int[][] frames, boolean ghost) {
        return fuse(frames, ghost, 5f);
    }

    private static int[] fuse(int[][] frames, boolean ghost, float refBias) {
        HdrMertens.Params p = new HdrMertens.Params();
        p.ghost.enabled = ghost;
        p.refBias = refBias;
        return HdrMertens.process(frames, 0, W, H, p, null);
    }

    /**
     * 带纹理的静态场景：缓变底色 + 正弦纹理。
     *
     * 纹理刻意用「正弦」而不是硬边条纹：正弦的逐像素梯度只有 ~0.018，
     * 低于管线里「边缘参考锁定」的 0.045 阈值 —— 所以强边缘锁定不会先一步
     * 把参考帧之外的所有帧都踢掉，鬼影抑制的效果才测得出来。
     */
    private static float[] scene(int w, int h, int seed) {
        float[] s = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                s[y * w + x] = clamp01(base(x, y, w, h) + tex(x, y, seed * 1.7f));
            }
        }
        return s;
    }

    /** 底色（缓变） */
    private static float base(int x, int y, int w, int h) {
        return 0.30f + 0.20f * (x / (float) w) + 0.10f * (y / (float) h);
    }

    /** 纹理（正弦，振幅 0.05 → 局部方差够 NCC 判定，逐像素梯度又低于边缘锁定阈值） */
    private static float tex(int x, int y, float phase) {
        return 0.05f * (float) Math.sin((x * 0.9f + y * 0.6f) * 0.39f + phase);
    }

    /** 在指定区域把纹理换成另一个相位（= 这一块的内容变了，但边缘强度不变） */
    private static void repaintPhase(float[] s, int ox, int oy, int ow, int oh, float phase) {
        for (int y = oy; y < oy + oh; y++) {
            for (int x = ox; x < ox + ow; x++) {
                s[y * W + x] = clamp01(base(x, y, W, H) + tex(x, y, phase));
            }
        }
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static int[] grayFrame(float[] s, float scale) {
        int[] f = new int[s.length];
        for (int i = 0; i < s.length; i++) {
            float v = s[i] * scale;
            if (v < 0f) v = 0f;
            if (v > 1f) v = 1f;
            int q = (int) Math.round(v * 255f);
            f[i] = 0xFF000000 | (q << 16) | (q << 8) | q;
        }
        return f;
    }

    private static int red(int argb) {
        return (argb >> 16) & 0xFF;
    }

    /** 输出与参考图在指定矩形内的平均绝对差（只看红通道：测试场景是灰度） */
    private static double meanDiff(int[] out, int[] ref, int ox, int oy, int ow, int oh) {
        double sum = 0;
        int n = 0;
        for (int y = oy; y < oy + oh; y++) {
            for (int x = ox; x < ox + ow; x++) {
                sum += Math.abs(red(out[y * W + x]) - red(ref[y * W + x]));
                n++;
            }
        }
        return n == 0 ? 0 : sum / n;
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.US, "%.4f", v);
    }

    private static void eq(String name, int expect, int got) {
        if (expect == got) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "：期望 " + expect + "，实际 " + got); }
    }

    private static void eq(String name, long expect, long got) {
        if (expect == got) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "：期望 " + expect + "，实际 " + got); }
    }

    private static void eq(String name, float expect, float got) {
        if (Math.abs(expect - got) < 1e-4f) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "：期望 " + expect + "，实际 " + got); }
    }

    private static void true_(String name, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name); }
    }
}
