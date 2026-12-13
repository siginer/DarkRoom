package com.fish.lumixhdr;

/**
 * 人像美颜里与 Android 无关的纯数学部分（PC 上可直接编译跑单测）。
 *
 * 为什么单独成类：Portrait 依赖 HdrState（android.content），PC 上没法单独编译，
 * 所以把「能用纯 Java 单测覆盖的数学」抽到这个类里：
 *   ① 遮罩加权的局部均值（肤色均匀用）
 *      —— 只统计「真正会被处理到的皮肤像素」，眼/眉/唇/头发/背景不参与平均，
 *         这样背景的色度不会渗进皮肤造成偏色（蓝墙/蓝天旁边的皮肤被拉蓝）。
 *   ② 祛斑的阈值/力度映射与修正量（幅度受限、绝不过冲）。
 *
 * 全部是整数运算，没有浮点、没有 android 依赖。
 */
public final class PortraitMath {

    private PortraitMath() { }

    // ------------------------------------------------------------------
    // ① 遮罩加权的局部均值
    // ------------------------------------------------------------------

    /**
     * 有效权重 = 皮肤遮罩 × (1 - 保护遮罩)。
     * 与 Portrait.applyBeauty 里真正参与处理的像素集合完全一致。
     */
    public static int weightAt(byte[] mask, byte[] protect, int i) {
        if (mask == null) return 0;
        int m = mask[i] & 0xFF;
        if (protect != null) m = (m * (256 - (protect[i] & 0xFF))) >> 8;
        return m;
    }

    /** 权重为 0 时退回原值；否则取加权平均（结果夹在 0..255）。 */
    static int weightedMean(int num, int den, int fallback) {
        if (den <= 0) return fallback;
        int v = (num + (den >> 1)) / den;
        if (v < 0) v = 0; else if (v > 255) v = 255;
        return v;
    }

    /**
     * 水平方向遮罩加权均值（边缘 clamp，窗口 [x-r, x+r]，越界贴边）。
     * 权重随像素位置变化时不能直接用普通盒式模糊，所以这里维护两个运行和：
     * Σ(权重×值) 与 Σ(权重)。
     */
    public static void maskedMeanH(byte[] v, byte[] mask, byte[] protect,
                                   int w, int h, int r, byte[] out) {
        if (v == null || out == null || w <= 0 || h <= 0 || r <= 0) return;
        for (int y = 0; y < h; y++) {
            final int row = y * w;
            int sumV = 0, sumW = 0;
            for (int t = -r; t <= r; t++) {
                int sx = t < 0 ? 0 : (t >= w ? w - 1 : t);
                int i = row + sx;
                int wt = weightAt(mask, protect, i);
                sumV += wt * (v[i] & 0xFF);
                sumW += wt;
            }
            out[row] = (byte) weightedMean(sumV, sumW, v[row] & 0xFF);
            for (int x = 1; x < w; x++) {
                int add = x + r;
                if (add >= w) add = w - 1;
                int sub = x - r - 1;
                if (sub < 0) sub = 0;
                int ia = row + add, is = row + sub;
                int wa = weightAt(mask, protect, ia);
                int ws = weightAt(mask, protect, is);
                sumV += wa * (v[ia] & 0xFF) - ws * (v[is] & 0xFF);
                sumW += wa - ws;
                out[row + x] = (byte) weightedMean(sumV, sumW, v[row + x] & 0xFF);
            }
        }
    }

    /**
     * 垂直方向遮罩加权均值（边缘 clamp）。
     * 逐行推进（行主序，缓存友好）：窗口 [y-r, y+r]，
     * 「离开窗口的行」从环形缓冲取，「进入窗口的行」直接读源数组。
     */
    public static void maskedMeanV(byte[] v, byte[] mask, byte[] protect,
                                   int w, int h, int r, byte[] out) {
        if (v == null || out == null || w <= 0 || h <= 0 || r <= 0) return;
        final int rows = r + 1;
        final byte[] ring = new byte[rows * w];
        final int[] sumV = new int[w];
        final int[] sumW = new int[w];
        // 第 0 行：窗口 [-r..r]，越界贴边 → 第 0 行被算 r+1 次，第 1..r 行各一次
        for (int x = 0; x < w; x++) {
            int wt0 = weightAt(mask, protect, x);
            int sv = (r + 1) * wt0 * (v[x] & 0xFF);
            int sw = (r + 1) * wt0;
            for (int t = 1; t <= r && t < h; t++) {
                int i = t * w + x;
                int wt = weightAt(mask, protect, i);
                sv += wt * (v[i] & 0xFF);
                sw += wt;
            }
            sumV[x] = sv;
            sumW[x] = sw;
        }
        for (int y = 0; y < h; y++) {
            if (y > 0) {
                int add = y + r;
                if (add >= h) add = h - 1;
                int sub = y - r - 1;
                if (sub < 0) sub = 0;
                final int addRow = add * w;
                final int subSlot = (sub % rows) * w;
                for (int x = 0; x < w; x++) {
                    int wa = weightAt(mask, protect, addRow + x);
                    int ws = weightAt(mask, protect, subSlot + x);
                    sumV[x] += wa * (v[addRow + x] & 0xFF) - ws * (ring[subSlot + x] & 0xFF);
                    sumW[x] += wa - ws;
                }
            }
            final int outRow = y * w;
            for (int x = 0; x < w; x++) {
                out[outRow + x] = (byte) weightedMean(sumV[x], sumW[x], v[outRow + x] & 0xFF);
            }
            System.arraycopy(v, y * w, ring, (y % rows) * w, w);
        }
    }

    // ------------------------------------------------------------------
    // ② 祛斑（祛斑祛痘）
    // ------------------------------------------------------------------

    /** 基础检测阈值（亮度残差，单位「级」）：力度 0 时用这个值。 */
    public static final int SPOT_TH0 = 18;

    /**
     * 祛斑检测阈值（亮度残差，单位「级」）。
     * 力度越大阈值越低：spotQ8=0 → th0（旧值，默认档逐字节不变），spotQ8=256 → th0-drop。
     * 为什么改：旧阈值 18 远高于典型瑕疵的残差（实测 12~16 级的痘印根本检测不到，
     * 22 级的也只去掉一小部分），滑杆 0~60 基本是死的。
     *
     * @param spotQ8 力度 0..256
     * @param th0    力度为 0 时的阈值
     * @param drop   力度拉满时阈值下降的量
     */
    public static int spotThreshold(int spotQ8, int th0, int drop) {
        int q = spotQ8 < 0 ? 0 : (spotQ8 > 256 ? 256 : spotQ8);
        return th0 - (q * drop) / 256;
    }

    /**
     * 祛斑去除力度。
     *
     * @param spotQ8 力度 0..256
     * @param fmax   力度上限（256 = 100%）
     */
    public static int spotForce(int spotQ8, int fmax) {
        int q = spotQ8 < 0 ? 0 : (spotQ8 > 256 ? 256 : spotQ8);
        return (q * fmax) / 256;
    }

    /**
     * 祛斑修正量（加到亮度上）：正 = 提亮暗斑，负 = 压暗暗斑。
     * 只修正「超出阈值」的部分，幅度受限，**绝不过冲**（不会把亮斑修成暗斑）。
     *
     * @param d     亮度残差（像素值 - 局部基底）
     * @param th    检测阈值
     * @param force 力度 0..256
     */
    public static int spotCorrection(int d, int th, int force) {
        if (force <= 0 || th < 0) return 0;
        if (d > th) {
            int c = ((d - th) * force) >> 8;
            return -c;
        }
        if (d < -th) {
            int c = ((-d - th) * force) >> 8;
            return c;
        }
        return 0;
    }

    // ------------------------------------------------------------------
    // ③ 边缘保持的磨皮基底（导向滤波式：残差能量图引导的边缘还原）
    // ------------------------------------------------------------------

    /**
     * 边缘能量图的正则项 eps（单位「级²」）。
     * E = 窗口内残差平方的平均：强边缘处 E 大、皮肤纹理处 E 小。
     * eps 越大 → 越不容易被判成边缘（纹理保留更好，但边缘还原变弱）。
     * PC 扫参（1600 基准 / 强边缘 ΔY=74 / 满档）：eps=16 → 边缘误差 1 级、
     * 平坦皮肤差异 0 级；eps=64 → 边缘误差 4 级（超标）。
     */
    public static final int RESTORE_EPS = 16;

    /**
     * 死区（单位「级」）：残差幅度不超过它的像素不计入边缘能量。
     * 皮肤毛孔/细纹在盒式基底上的残差通常 ≤3 级，用死区挡掉，
     * 纹理就不会被误判成边缘（PC 实测：无死区时真实平坦皮肤满档差 1 级，
     * 有死区差 0 级）。
     */
    public static final int RESTORE_DEAD = 4;

    /**
     * 边缘保持的磨皮基底。
     *
     * 做法（全部整数）：
     *   d  = src - base0                     盒式基底的残差
     *   E  = mean(d²)                        半径 r 窗口内的「边缘能量」（残差 ≤ 死区的不计）
     *   λ  = E/(E+eps)                       边缘权重（Q8，饱和到 256）
     *   base = base0 + λ·d                   强边缘处基底还原成原图
     *
     * 为什么这样能消光晕：光晕的根源是盒式基底把强边缘【另一侧】的亮度混了进来，
     * 于是基底在边缘附近是错的，后面「频率分离」拿到的低频就是错的。
     * 这里用【空间聚合】的边缘能量图判断「这一片是不是成片的强边缘」：
     *   · 强边缘：窗口里到处是大幅残差 → E 大 → λ→1 → 基底还原成原图 → 无残差 → 无光晕；
     *   · 皮肤纹理：残差零散且幅度小 → E 小 → λ≈0 → 基底与原来逐字节一致。
     * 与「导向滤波」的区别：这里不重新拟合局部线性模型（那会把平坦区多糊一层），
     * 只在检测到成片强边缘的地方把基底拉回原图，所以平坦皮肤的行为完全不变。
     *
     * @param src   原亮度平面（byte[]）
     * @param base0 盒式基底（byte[]）
     * @param r     能量图窗口半径（像素）
     * @param eps   正则项（级²）
     * @param out   输出缓冲（长度 = w*h）；传 null 则新建
     */
    public static byte[] edgeRestore(byte[] src, byte[] base0, int w, int h,
                                     int r, int eps, byte[] out) {
        final int n = w * h;
        if (src == null || base0 == null || n <= 0 || w <= 0 || h <= 0) return base0;
        final int rr = r < 1 ? 1 : r;
        final short[] e = new short[n];      // d²/2（short 装得下 255²/2）
        final short[] t = new short[n];      // 临时
        final int dead = RESTORE_DEAD;
        for (int i = 0; i < n; i++) {
            int d = (src[i] & 0xFF) - (base0[i] & 0xFF);
            e[i] = (d > dead || d < -dead) ? (short) ((d * d) >> 1) : 0;
        }
        boxHShort(e, t, w, h, rr);
        boxVShort(t, e, w, h, rr);           // e = E（= mean(d²)/2）
        final byte[] dst = (out != null && out.length == n) ? out : new byte[n];
        final int eps2 = eps >> 1;
        for (int i = 0; i < n; i++) {
            int d = (src[i] & 0xFF) - (base0[i] & 0xFF);
            int lam = (e[i] * 256) / (e[i] + eps2);
            if (lam > 256) lam = 256;
            int bs = (base0[i] & 0xFF) + ((d * lam) >> 8);
            dst[i] = (byte) (bs < 0 ? 0 : (bs > 255 ? 255 : bs));
        }
        return dst;
    }

    /**
     * 可分离盒式模糊（水平），整数运行和 + 边缘 clamp。
     * 与 HdrLook.boxBlurH 同口径，只是元素类型是 short（能量图要装 d² 的均值），
     * 所以这里放在 PortraitMath 里，PC 上能单独编译跑单测。
     */
    private static void boxHShort(short[] src, short[] dst, int w, int h, int r) {
        final int k = 2 * r + 1;
        final int half = k >> 1;
        for (int y = 0; y < h; y++) {
            final int row = y * w;
            int sum = 0;
            for (int t = -r; t <= r; t++) {
                int sx = t < 0 ? 0 : (t >= w ? w - 1 : t);
                sum += src[row + sx];
            }
            dst[row] = (short) ((sum + half) / k);
            for (int x = 1; x < w; x++) {
                int add = x + r; if (add >= w) add = w - 1;
                int sub = x - r - 1; if (sub < 0) sub = 0;
                sum += src[row + add] - src[row + sub];
                dst[row + x] = (short) ((sum + half) / k);
            }
        }
    }

    /** 可分离盒式模糊（垂直），整数运行和 + 边缘 clamp（与 HdrLook.boxBlurV 同口径） */
    private static void boxVShort(short[] src, short[] dst, int w, int h, int r) {
        final int k = 2 * r + 1;
        final int half = k >> 1;
        for (int x = 0; x < w; x++) {
            int sum = 0;
            for (int t = -r; t <= r; t++) {
                int sy = t < 0 ? 0 : (t >= h ? h - 1 : t);
                sum += src[sy * w + x];
            }
            dst[x] = (short) ((sum + half) / k);
            for (int y = 1; y < h; y++) {
                int add = y + r; if (add >= h) add = h - 1;
                int sub = y - r - 1; if (sub < 0) sub = 0;
                sum += src[add * w + x] - src[sub * w + x];
                dst[y * w + x] = (short) ((sum + half) / k);
            }
        }
    }

}
