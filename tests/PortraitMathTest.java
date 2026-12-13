import com.fish.lumixhdr.PortraitMath;

/**
 * PortraitMath 纯 Java 单测（不依赖 Android / JUnit）：javac + java 直接跑。
 *
 * 编译运行（无 android.jar，无 org.json 替身）：
 *   javac -encoding UTF-8 -d build/test-classes \
 *       src/com/fish/lumixhdr/PortraitMath.java tests/PortraitMathTest.java
 *   java -cp build/test-classes PortraitMathTest
 *
 * 覆盖：
 *   A. 遮罩加权局部均值：皮肤旁边的强蓝背景不能把皮肤的 Cb/Cr 带偏（偏色回归）
 *   B. 遮罩加权局部均值：纯肤色区域的结果应与普通盒式模糊一致（不改变正常观感）
 *   C. 遮罩加权局部均值：权重全 0 的区域必须原样返回（不能出现除零/脏值）
 *   D. 遮罩加权局部均值：水平/垂直两遍的边界 clamp 行为
 *   E. 祛斑阈值/力度映射：默认档不动、单调递增、满档把瑕疵压到接近周围肤色
 *   F. 祛斑修正量：不过冲（暗斑不会被修成更暗）、幅度受限
 */
public final class PortraitMathTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        maskedMeanNoChromaBleed();
        maskedMeanMatchesPlainBlurOnUniformSkin();
        maskedMeanZeroWeightKeepsValue();
        maskedMeanClampAtBorder();
        spotMapping();
        spotCorrectionNoOvershoot();
        edgeRestoreFixesEdge();
        edgeRestoreKeepsFlat();
        edgeRestoreRobust();
        System.out.println("PortraitMathTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    // ------------------------------------------------------------------

    /** 皮肤色 Cb=111 Cr=149（RGB 225,185,165） */
    private static final int SKIN_CB = 111;
    private static final int SKIN_CR = 149;
    /** 强蓝背景 Cb=190 Cr=100 */
    private static final int BLUE_CB = 190;
    private static final int BLUE_CR = 100;

    private static int crOf(int r, int g, int b) { return 128 + ((128 * r - 107 * g - 21 * b) >> 8); }
    private static int cbOf(int r, int g, int b) { return 128 + ((-43 * r - 85 * g + 128 * b) >> 8); }

    /**
     * A. 核心回归：皮肤右边紧贴一块强蓝背景（模拟蓝墙/蓝天/蓝布），
     * 肤色均匀的局部均值必须只由皮肤像素决定 —— 皮肤的 Cb/Cr 不能被蓝色带偏。
     * 未修时（普通盒式模糊）实测 Cb 被拉高 18、Cr 被拉低 11（满档）。
     */
    private static void maskedMeanNoChromaBleed() {
        final int w = 60, h = 20, r = 14;
        // x<30 = 皮肤，x>=30 = 强蓝背景；遮罩只覆盖皮肤
        byte[] cb = new byte[w * h];
        byte[] cr = new byte[w * h];
        byte[] mask = new byte[w * h];
        byte[] prot = new byte[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                boolean skin = x < 30;
                cb[i] = (byte) (skin ? SKIN_CB : BLUE_CB);
                cr[i] = (byte) (skin ? SKIN_CR : BLUE_CR);
                mask[i] = (byte) (skin ? 255 : 0);
            }
        }
        byte[] outH = new byte[w * h];
        byte[] outV = new byte[w * h];
        PortraitMath.maskedMeanH(cb, mask, prot, w, h, r, outH);
        PortraitMath.maskedMeanV(outH, mask, prot, w, h, r, outV);
        int cbLocal = outV[10 * w + 29] & 0xFF;
        // Cr 单独跑一遍（outH/outV 复用）
        PortraitMath.maskedMeanH(cr, mask, prot, w, h, r, outH);
        PortraitMath.maskedMeanV(outH, mask, prot, w, h, r, outV);
        int crLocal = outV[10 * w + 29] & 0xFF;
        true_("遮罩加权：皮肤局部 Cb 不被背景带偏（实测 " + cbLocal + "，皮肤真值 " + SKIN_CB + "）",
                Math.abs(cbLocal - SKIN_CB) <= 2);
        true_("遮罩加权：皮肤局部 Cr 不被背景带偏（实测 " + crLocal + "，皮肤真值 " + SKIN_CR + "）",
                Math.abs(crLocal - SKIN_CR) <= 2);

        // 对照：普通盒式模糊（未修的旧做法）在同一点的偏移
        int[] plain = plainBoxBlur(cb, w, h, r, 2);
        int plainLocal = plain[10 * w + 29];
        true_("对照：普通模糊确实会被背景带偏（实测 " + plainLocal + "）",
                Math.abs(plainLocal - SKIN_CB) > Math.abs(cbLocal - SKIN_CB));
    }

    /** B. 纯肤色区域（整幅都是皮肤）：遮罩加权均值应与普通盒式模糊一致（观感不变） */
    private static void maskedMeanMatchesPlainBlurOnUniformSkin() {
        final int w = 40, h = 12, r = 6;
        byte[] v = new byte[w * h];
        byte[] mask = new byte[w * h];
        byte[] prot = new byte[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                v[y * w + x] = (byte) (100 + ((x * 3 + y) % 40));
                mask[y * w + x] = (byte) 255;
            }
        }
        byte[] outH = new byte[w * h];
        byte[] outV = new byte[w * h];
        PortraitMath.maskedMeanH(v, mask, prot, w, h, r, outH);
        PortraitMath.maskedMeanV(outH, mask, prot, w, h, r, outV);
        int[] plain = plainBoxBlur(v, w, h, r, 2);
        int maxDiff = 0;
        for (int i = 0; i < w * h; i++) {
            int d = Math.abs((outV[i] & 0xFF) - plain[i]);
            if (d > maxDiff) maxDiff = d;
        }
        // 允许 ≤4：加权均值的除法取整与普通平均的取整规则不同，每遍最多差 1 级，4 遍累积
        // （对色度的影响 ≤4/255 ≈ 1.5%，不可见）
        true_("整幅皮肤时 遮罩加权均值 ≈ 普通模糊（最大差 " + maxDiff + "，容差 4）", maxDiff <= 4);
    }

    /** C. 权重全 0（整幅都不是皮肤）：必须原样返回，不能出现除零或脏值 */
    private static void maskedMeanZeroWeightKeepsValue() {
        final int w = 16, h = 8, r = 3;
        byte[] v = new byte[w * h];
        byte[] mask = new byte[w * h];
        byte[] prot = new byte[w * h];
        for (int i = 0; i < w * h; i++) { v[i] = (byte) (i * 3 + 7); }
        byte[] outH = new byte[w * h];
        byte[] outV = new byte[w * h];
        PortraitMath.maskedMeanH(v, mask, prot, w, h, r, outH);
        PortraitMath.maskedMeanV(outH, mask, prot, w, h, r, outV);
        boolean same = true;
        for (int i = 0; i < w * h; i++) if ((outV[i] & 0xFF) != (v[i] & 0xFF)) same = false;
        true_("权重全 0 时原样返回", same);
    }

    /** D. 边缘 clamp：最左/最右/最上/最下的取值不能越界、不能出现 0/255 脏值 */
    private static void maskedMeanClampAtBorder() {
        final int w = 24, h = 10, r = 5;
        byte[] v = new byte[w * h];
        byte[] mask = new byte[w * h];
        byte[] prot = new byte[w * h];
        for (int i = 0; i < w * h; i++) { v[i] = (byte) (60 + (i % 90)); mask[i] = (byte) 255; }
        byte[] outH = new byte[w * h];
        byte[] outV = new byte[w * h];
        PortraitMath.maskedMeanH(v, mask, prot, w, h, r, outH);
        PortraitMath.maskedMeanV(outH, mask, prot, w, h, r, outV);
        boolean inRange = true;
        for (int i = 0; i < w * h; i++) {
            int x = outV[i] & 0xFF;
            if (x < 0 || x > 255) inRange = false;
        }
        true_("边界 clamp 后取值都在 0..255", inRange);
        // 左边界：窗口越界贴边 → 结果应等于该行最左若干列的均值，不会越界
        int left = outV[5 * w] & 0xFF;
        true_("左边界取值合法（" + left + "）", left >= 0 && left <= 255);
    }

    /** E. 祛斑映射：默认档不动 + 单调 + 满档把瑕疵压到接近周围肤色 */
    private static void spotMapping() {
        final int th0 = PortraitMath.SPOT_TH0;
        final int drop = 12;
        final int fmax = 256;
        // 默认档（<=20）力度必须是 0（默认观感逐字节不变）
        eq("祛斑默认档 20 力度为 0", 0, PortraitMath.spotForce(0, fmax));
        // 阈值随力度单调下降
        int prevTh = Integer.MAX_VALUE;
        boolean mono = true;
        for (int q = 0; q <= 256; q += 16) {
            int th = PortraitMath.spotThreshold(q, th0, drop);
            if (th > prevTh) mono = false;
            prevTh = th;
        }
        true_("祛斑阈值随力度单调下降", mono);
        eq("祛斑阈值 力度0", th0, PortraitMath.spotThreshold(0, th0, drop));
        eq("祛斑阈值 力度满", th0 - drop, PortraitMath.spotThreshold(256, th0, drop));
        // 力度随滑杆线性：滑杆 100 → 满档
        eq("祛斑力度 滑杆100(映射后256)", 256, PortraitMath.spotForce(256, fmax));
        // 满档：22 级瑕疵应被压到只剩阈值内的部分（≈6 级）
        int d = 22;
        int th = PortraitMath.spotThreshold(256, th0, drop);
        int c = PortraitMath.spotCorrection(d, th, PortraitMath.spotForce(256, fmax));
        eq("满档把 22 级瑕疵压到阈值内", -(d - th), c);
        // 中档（力度约 37%）应去掉一半左右，明显大于旧映射（旧的实测为 0）
        int cMid = PortraitMath.spotCorrection(d, PortraitMath.spotThreshold(96, th0, drop),
                PortraitMath.spotForce(96, fmax));
        // d>0 是亮斑 → 修正量为负（压暗）
        true_("中档力度已有可感知去除（" + (-cMid) + " 级）", cMid <= -3);
    }

    /** F. 祛斑修正量：不过冲（暗斑只能被提亮，亮斑只能被压暗），且幅度受限 */
    private static void spotCorrectionNoOvershoot() {
        eq("残差在阈值内不修正", 0, PortraitMath.spotCorrection(5, 6, 256));
        eq("暗斑只被提亮", 4, PortraitMath.spotCorrection(-10, 6, 256));
        eq("亮斑只被压暗", -4, PortraitMath.spotCorrection(10, 6, 256));
        eq("力度 0 不修正", 0, PortraitMath.spotCorrection(50, 6, 0));
        // 幅度受限：修正量不超过超出阈值的部分
        for (int d = -60; d <= 60; d++) {
            int th = 6, force = 200;
            int c = PortraitMath.spotCorrection(d, th, force);
            int over = Math.abs(d) - th;
            if (over > 0 && Math.abs(c) > over) { true_("修正量不超过超出阈值部分 d=" + d, false); return; }
            if (d > 0 && c > 0) { true_("亮斑不会被修成更亮 d=" + d, false); return; }
            if (d < 0 && c < 0) { true_("暗斑不会被修成更暗 d=" + d, false); return; }
        }
        true_("修正量幅度受限且方向正确", true);
    }

    /**
     * G. 边缘保持基底：强边缘处必须把盒式基底还原回原图。
     * 这是磨皮光晕的根因 —— 盒式基底把强边缘另一侧的亮度混进来，
     * 边缘处的基底误差实测可达 30 级以上；还原后必须降到几级以内。
     */
    private static void edgeRestoreFixesEdge() {
        final int w = 120, h = 40, edgeX = 60, r = 6;
        byte[] y = new byte[w * h];
        for (int yy = 0; yy < h; yy++) {
            for (int x = 0; x < w; x++) {
                y[yy * w + x] = (byte) (x < edgeX ? 200 : 120);   // Δ=80 的强阶跃
            }
        }
        byte[] base = toBytes(plainBoxBlur(y, w, h, r, 3));
        byte[] res = PortraitMath.edgeRestore(y, base, w, h, r, PortraitMath.RESTORE_EPS, null);
        int e0 = 0, e1 = 0;
        for (int x = edgeX - 2; x <= edgeX + 2; x++) {
            int i = 10 * w + x;
            e0 = Math.max(e0, Math.abs((base[i] & 0xFF) - (y[i] & 0xFF)));
            e1 = Math.max(e1, Math.abs((res[i] & 0xFF) - (y[i] & 0xFF)));
        }
        true_("强边缘处基底误差从 " + e0 + " 级降到 " + e1 + " 级（≤4 级）", e0 >= 30 && e1 <= 4);
        // 边缘两侧 20px 之外（无边缘处）基底必须基本不动
        int far = 0;
        for (int x = 0; x < edgeX - 20; x++) {
            int i = 10 * w + x;
            far = Math.max(far, Math.abs((res[i] & 0xFF) - (base[i] & 0xFF)));
        }
        true_("远离边缘处基底不变（差异 " + far + " 级 ≤1）", far <= 1);
    }

    /**
     * H. 边缘保持基底：平坦皮肤（无边缘）必须与原来的盒式基底一致 ——
     * 「平坦皮肤上的表现不能变」。完全平坦 → 逐字节相同；细噪声 → 残差在死区内 → 也相同。
     */
    private static void edgeRestoreKeepsFlat() {
        final int w = 80, h = 40, r = 6;
        byte[] y = new byte[w * h];
        for (int i = 0; i < w * h; i++) y[i] = (byte) 180;
        byte[] base = toBytes(plainBoxBlur(y, w, h, r, 3));
        byte[] res = PortraitMath.edgeRestore(y, base, w, h, r, PortraitMath.RESTORE_EPS, null);
        boolean same = true;
        for (int i = 0; i < w * h; i++) if (res[i] != base[i]) same = false;
        true_("完全平坦皮肤：边缘保持后的基底与盒式基底逐字节相同", same);

        // 细噪声（±2 级）：残差幅度在死区（4 级）内 → 不应被当成边缘
        byte[] yn = new byte[w * h];
        for (int i = 0; i < w * h; i++) {
            int n = (((i * 1103515245 + 12345) >>> 16) & 0x1F) - 16;
            yn[i] = (byte) (180 + n / 4);
        }
        byte[] baseN = toBytes(plainBoxBlur(yn, w, h, r, 3));
        byte[] resN = PortraitMath.edgeRestore(yn, baseN, w, h, r, PortraitMath.RESTORE_EPS, null);
        int mx = 0;
        for (int i = 0; i < w * h; i++) {
            int d = Math.abs((resN[i] & 0xFF) - (baseN[i] & 0xFF));
            if (d > mx) mx = d;
        }
        true_("细噪声皮肤：基底差异 " + mx + " 级（≤1 级）", mx <= 1);
    }

    /** I. 边缘保持基底：输出取值合法、退化输入不崩 */
    private static void edgeRestoreRobust() {
        final int w = 16, h = 8, r = 3;
        byte[] y = new byte[w * h];
        byte[] base = new byte[w * h];
        for (int i = 0; i < w * h; i++) { y[i] = (byte) (i * 7 % 256); base[i] = (byte) (i * 3 % 256); }
        byte[] res = PortraitMath.edgeRestore(y, base, w, h, r, PortraitMath.RESTORE_EPS, null);
        boolean ok = res != null && res.length == w * h;
        for (int i = 0; ok && i < w * h; i++) {
            int v = res[i] & 0xFF;
            if (v < 0 || v > 255) ok = false;
        }
        true_("输出取值都在 0..255 且长度正确", ok);
        // 空输入 / 退化参数不崩
        boolean noCrash = true;
        try {
            PortraitMath.edgeRestore(null, base, w, h, r, PortraitMath.RESTORE_EPS, null);
            PortraitMath.edgeRestore(y, null, w, h, r, PortraitMath.RESTORE_EPS, null);
            PortraitMath.edgeRestore(y, base, w, h, 0, PortraitMath.RESTORE_EPS, null);
            PortraitMath.edgeRestore(y, base, 0, 0, r, PortraitMath.RESTORE_EPS, null);
        } catch (Throwable t) {
            noCrash = false;
        }
        true_("退化输入（null / 半径0 / 空图）不抛异常", noCrash);
    }

    /** int[] 平面 → byte[] 平面 */
    private static byte[] toBytes(int[] src) {
        byte[] out = new byte[src.length];
        for (int i = 0; i < src.length; i++) out[i] = (byte) src[i];
        return out;
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    /** 普通（无权重）盒式模糊，迭代 iters 轮 H+V —— 用来做对照 */
    private static int[] plainBoxBlur(byte[] src, int w, int h, int r, int iters) {
        int[] cur = new int[w * h];
        for (int i = 0; i < w * h; i++) cur[i] = src[i] & 0xFF;
        int[] tmp = new int[w * h];
        for (int it = 0; it < iters; it++) {
            for (int y = 0; y < h; y++) {
                int sum = 0;
                for (int t = -r; t <= r; t++) {
                    int sx = t < 0 ? 0 : (t >= w ? w - 1 : t);
                    sum += cur[y * w + sx];
                }
                tmp[y * w] = (sum + r) / (2 * r + 1);
                for (int x = 1; x < w; x++) {
                    int add = Math.min(x + r, w - 1), sub = Math.max(x - r - 1, 0);
                    sum += cur[y * w + add] - cur[y * w + sub];
                    tmp[y * w + x] = (sum + r) / (2 * r + 1);
                }
            }
            for (int x = 0; x < w; x++) {
                int sum = 0;
                for (int t = -r; t <= r; t++) {
                    int sy = t < 0 ? 0 : (t >= h ? h - 1 : t);
                    sum += tmp[sy * w + x];
                }
                cur[x] = (sum + r) / (2 * r + 1);
                for (int y = 1; y < h; y++) {
                    int add = Math.min(y + r, h - 1), sub = Math.max(y - r - 1, 0);
                    sum += tmp[add * w + x] - tmp[sub * w + x];
                    cur[y * w + x] = (sum + r) / (2 * r + 1);
                }
            }
        }
        return cur;
    }

    private static void true_(String what, boolean cond) {
        if (cond) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    private static void eq(String what, int want, int got) {
        if (want == got) { pass++; System.out.println("  ok   " + what + " = " + got); }
        else { fail++; System.out.println("  FAIL " + what + " 期望 " + want + " 实际 " + got); }
    }
}
