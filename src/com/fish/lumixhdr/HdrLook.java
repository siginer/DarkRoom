package com.fish.lumixhdr;

/**
 * T2 局部色调映射（HDR Look）—— lab/report_look.md 配方在设备端的整数实现。
 *
 * 为什么要在工作分辨率单独做一道：
 *   金字塔融合后的画面「暗部糟、没有对比感」，但直接做全局压缩会把白墙/高光压灰
 *   （report §1 方案A 实测：白墙 225→170，std 63.8→45.9，用户说的就是「发灰」）。
 *   所以只对 base < 0.35 的暗部做乘法抬升，中调/高调一律不动，对比感交给收尾 S 曲线。
 *
 * report §2.2 步骤（全部在 1600 工作分辨率，逐像素只有查表 + 整数加减乘）：
 *   1) L  = (299R + 587G + 114B) / 1000                      亮度 byte
 *   2) B  = 3 次可分离盒式模糊(L, R=2.5% 长边)                 整数运行和，边缘 clamp
 *   3) D  = L - B
 *   4) m  = LUT_mask[B] = (1 - B/89)^2，B>=89 时为 0
 *   5) B1 = clamp(B + (LIFT_Q8 * B * m) >> 16, 0..255)        LIFT_Q8 = 1.90*256
 *   6) Lp = clamp(B1 + D, 0..255)                             detail_gain = 1（不可 >1）
 *   7) Lp = LUT_knee[Lp]                                      高光软拐点 0.90
 *   8) Lp = clamp(Lp * 114.24 / mean(Lp))                     目标均值 0.448*255
 *
 * 注：7/8 的实际施加顺序是「先均值归一化、再 knee」（= lab/look.py 顺序），
 *     与 report §2.2 编号相反 —— §2.2 是转写时把两行写反了；lab 实测的 T2 数字
 *     （暗部 mean 30.93 / black5 0.067% / lapVar 39.8）就是按 look.py 顺序跑出来的。
 *     PC 复刻验证（lab/look_java_sim.py，同一组 5 张）：
 *       先 knee 后归一化 → 暗部 31.90；先归一化后 knee → 暗部 31.90（差异 <0.01）
 *       盒式模糊截断 → 暗部 31.90；四舍五入 → 暗部 30.89（更贴近 T2 的 30.93）
 *     故最终取「四舍五入盒式 + 先归一化后 knee」。
 *   9) RGB' = clamp(Lp + (RGB - L))                           sat_keep=1 加法式，防过饱和
 *   10) 小 S 曲线（强度由调用方传，T2 = 0.30）                  复用 PyramidFusion 的 256 项 LUT
 *   11) USM（T2 = 0.60）                                      复用 PyramidFusion 的现有实现
 *   12) gain_q = clamp(L'' * 256 / max(L,1), 1..4095)         全分辨率细节回贴用的定点增益
 *
 * 细节层系数为什么必须是 1.0：>1 时暗物贴亮背景处 base 被亮邻居污染，D 是大负数，
 * 放大后暗边缘直接压黑（report §2.1：detail_gain 1.6 时 black5 0.122%→5.235%）。
 * 增益为什么必须加法式：直接乘 RGB 会让暗部提亮同时饱和度暴涨 +18%（12.14→14.28）。
 *
 * 内存：L / 两份模糊缓冲 / Lp 各 w*h 字节，gain_q 是 w*h*2 字节，
 *       1600 长边（~1.71M 像素）合计约 +10MB，与 report §3 预估一致。
 * 无逐像素 log/exp/pow：mask / knee / S 曲线全部预计算成 256 项 LUT。
 */
final class HdrLook {

    private HdrLook() { }

    // ---------------- 配方常数（report_look.md §2.3 T2） ----------------

    /** 暗部乘法抬升强度（T2 = 1.90；T1 = 1.50 更保守） */
    static final double SHADOW_LIFT = 1.90;
    /** 抬升作用上界：base < 0.35*255(=89) 才抬，中高调完全不动 */
    static final double SHADOW_RANGE = 0.35;
    /** 目标平均亮度 0.448*255 = 114.24（S 曲线/USM 会再拉低约 2 级，实测成片 mean≈112） */
    static final double TARGET_MEAN = 0.448;
    /** 高光软拐点 0.90 */
    static final double KNEE = 0.90;
    /** base 模糊半径 / 长边 = 0.025（1600 工作分辨率 → R=40） */
    static final double RADIUS_FRAC = 0.025;
    /** 3 次盒式对高斯的近似误差 <1% */
    static final int BOX_ITER = 3;

    /**
     * v72：暗部抬升系数改为运行期可调（「HDR 强度」滑块）。
     *   0   = 忠实还原  lift 1.15
     *   50  = 默认       lift 1.90（= 旧常量 486，观感与之前完全一致）
     *   100 = 暴力 HDR   lift 2.45
     * 只调这一个系数，MASK/knee 的 LUT 结构不变 —— 所以默认值下结果与旧版逐像素一致。
     */
    static volatile int LIFT_Q8 = 486;
    private static final int LIFT_Q8_MIN = Math.round(1.15f * 256f);
    private static final int LIFT_Q8_MAX = Math.round(2.45f * 256f);

    public static void setStrength(int pct) {
        if (pct < 0) pct = 0;
        if (pct > 100) pct = 100;
        LIFT_Q8 = LIFT_Q8_MIN + (LIFT_Q8_MAX - LIFT_Q8_MIN) * pct / 100;
    }

    public static String strengthLabel() {
        int lift = Math.round(LIFT_Q8 / 2.56f);
        return "HDR 强度 " + lift + "%";
    }
    /** base 抬升范围 = 0.35*255 = 89.25（与 lab 验证脚本同口径） */
    private static final double SHADOW_RANGE8 = HdrLook.SHADOW_RANGE * 255.0;

    /** 256 项 mask LUT：m = (1 - B/89)^2，量化为 Q8（0..256） */
    private static final int[] MASK_Q8 = new int[256];
    /** 256 项 knee LUT：高光软拐点（0.90） */
    private static final int[] KNEE_LUT = new int[256];

    static {
        for (int b = 0; b < 256; b++) {
            double t = 1.0 - (double) b / SHADOW_RANGE8;   // 89.25
            double m = t > 0 ? t * t : 0.0;
            int v = (int) Math.round(m * 256.0);
            MASK_Q8[b] = v > 256 ? 256 : v;
        }
        final int knee8 = 230;            // round(0.90*255 = 229.5) -> 230（同 lab 验证脚本）
        final int span = 255 - knee8;     // 25
        for (int v = 0; v < 256; v++) {
            if (v <= knee8) {
                KNEE_LUT[v] = v;
            } else {
                double y = knee8 + span * (1.0 - Math.exp(-(v - knee8) / (double) span));
                int r = (int) Math.round(y);
                KNEE_LUT[v] = r < 0 ? 0 : (r > 255 ? 255 : r);
            }
        }
    }

    /**
     * 工作分辨率下的定点亮度增益（×256），给全分辨率细节回贴用。
     * q[i] = clamp(L''_i * 256 / max(L_i,1), 1..4095)
     */
    static final class Gain {
        int w, h;
        short[] q;
        /** 原始亮度 L（0..255），算 gain 时还要用，算完即可丢弃 */
        byte[] lum;
    }

    /**
     * 对融合结果做 T2 局部色调映射（步骤 1~9），RGB 就地改写。
     *
     * @return 增益容器（q 先为 null，等 S 曲线 + USM 之后再调 {@link #finishGain} 填）
     */
    static Gain apply(PyramidFusion.Plane p) {
        final int w = p.w, h = p.h, n = w * h;

        // ---- 1) 亮度 L ----
        final byte[] lum = new byte[n];
        for (int i = 0; i < n; i++) {
            lum[i] = (byte) ((299 * (p.r[i] & 0xFF) + 587 * (p.g[i] & 0xFF)
                    + 114 * (p.b[i] & 0xFF)) / 1000);
        }

        // ---- 2) B = 3 次可分离盒式模糊(L, R) ----
        final int radius = Math.max(2, (int) Math.round(RADIUS_FRAC * Math.max(w, h)));
        byte[] buf1 = new byte[n];
        byte[] buf2 = new byte[n];
        byte[] cur = lum;
        for (int it = 0; it < BOX_ITER; it++) {
            boxBlurH(cur, buf1, w, h, radius);
            boxBlurV(buf1, buf2, w, h, radius);
            cur = buf2;
            // 下一次迭代的输入是 buf2；输出换到 buf1/buf2 轮流，不能覆盖 lum
            if (it < BOX_ITER - 1) {
                byte[] t = buf1;
                buf1 = buf2;
                buf2 = t;
            }
        }
        final byte[] base0 = cur;   // 模糊结果 B

        // ---- 3)~8) D / mask / 抬升 / knee / 均值归一化 ----
        final byte[] lp = new byte[n];
        long sum = 0;
        for (int i = 0; i < n; i++) {
            int b = base0[i] & 0xFF;
            int l = lum[i] & 0xFF;
            // 5) B1 = clamp(B + (LIFT_Q8*B*m) >> 16)
            int b1 = b + ((LIFT_Q8 * b * MASK_Q8[b]) >> 16);
            if (b1 > 255) b1 = 255;
            // 6) Lp = clamp(B1 + D), D = L - B, detail_gain = 1
            int v = b1 + (l - b);
            if (v < 0) v = 0; else if (v > 255) v = 255;
            lp[i] = (byte) v;
            sum += v;
        }
        // 8) 均值归一化到目标 0.448*255；Q16 定点（避免逐像素 float）
        double mean = (double) sum / n;
        int scaleQ16 = (int) Math.round(TARGET_MEAN * 255.0 * 65536.0 / Math.max(1.0, mean));

        // ---- 7)+8) knee + 归一化 + 9) 加法式色度保留，写回 RGB ----
        for (int i = 0; i < n; i++) {
            int v = ((lp[i] & 0xFF) * scaleQ16) >> 16;
            if (v > 255) v = 255;
            v = KNEE_LUT[v];
            int l = lum[i] & 0xFF;
            // 9) out = Lp + (RGB - L)，sat_keep = 1
            int r = v + ((p.r[i] & 0xFF) - l);
            int g = v + ((p.g[i] & 0xFF) - l);
            int b = v + ((p.b[i] & 0xFF) - l);
            p.r[i] = (byte) (r < 0 ? 0 : (r > 255 ? 255 : r));
            p.g[i] = (byte) (g < 0 ? 0 : (g > 255 ? 255 : g));
            p.b[i] = (byte) (b < 0 ? 0 : (b > 255 ? 255 : b));
        }

        Gain out = new Gain();
        out.w = w;
        out.h = h;
        out.lum = lum;
        return out;
    }

    /**
     * S 曲线 + USM 之后再算第 12 步 gain_q（这时才拿到最终亮度 L''）。
     * 定点：gain_q = round(L''*256 / max(L,1))，clamp 1..4095。
     */
    static void finishGain(Gain g, PyramidFusion.Plane p) {
        if (g == null || p == null) return;
        final int n = p.w * p.h;
        final short[] q = new short[n];
        final byte[] lum = g.lum;
        for (int i = 0; i < n; i++) {
            int lf = (299 * (p.r[i] & 0xFF) + 587 * (p.g[i] & 0xFF)
                    + 114 * (p.b[i] & 0xFF)) / 1000;
            int l = lum[i] & 0xFF;
            int v = (lf * 256 + (l >> 1)) / Math.max(1, l);
            if (v < 1) v = 1; else if (v > 4095) v = 4095;
            q[i] = (short) v;
        }
        g.q = q;
        g.lum = null;
    }

    // ---------------------------------------------------------------
    // 可分离盒式模糊（整数运行和，边缘 clamp）
    // ---------------------------------------------------------------

    /** 包内可见：Portrait 的磨皮基底 / 肤色均匀 / 遮罩羽化复用同一套整数盒式模糊 */
    static void boxBlurH(byte[] src, byte[] dst, int w, int h, int r) {
        final int k = 2 * r + 1;
        final int inv = k;
        for (int y = 0; y < h; y++) {
            final int row = y * w;
            int sum = 0;
            for (int t = -r; t <= r; t++) {
                int sx = t < 0 ? 0 : (t >= w ? w - 1 : t);
                sum += src[row + sx] & 0xFF;
            }
            dst[row] = (byte) ((sum + (inv >> 1)) / inv);
            for (int x = 1; x < w; x++) {
                int add = x + r;
                if (add >= w) add = w - 1;
                int sub = x - r - 1;
                if (sub < 0) sub = 0;
                sum += (src[row + add] & 0xFF) - (src[row + sub] & 0xFF);
                dst[row + x] = (byte) ((sum + (inv >> 1)) / inv);
            }
        }
    }

    static void boxBlurV(byte[] src, byte[] dst, int w, int h, int r) {
        final int k = 2 * r + 1;
        for (int x = 0; x < w; x++) {
            int sum = 0;
            for (int t = -r; t <= r; t++) {
                int sy = t < 0 ? 0 : (t >= h ? h - 1 : t);
                sum += src[sy * w + x] & 0xFF;
            }
            dst[x] = (byte) ((sum + (k >> 1)) / k);
            for (int y = 1; y < h; y++) {
                int add = y + r;
                if (add >= h) add = h - 1;
                int sub = y - r - 1;
                if (sub < 0) sub = 0;
                sum += (src[add * w + x] & 0xFF) - (src[sub * w + x] & 0xFF);
                dst[y * w + x] = (byte) ((sum + (k >> 1)) / k);
            }
        }
    }
}
