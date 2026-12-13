package com.fish.lumixhub;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;

/**
 * .cube LUT（1D 曲线 / 3D 网格）的解析与应用。
 *
 * <p>刻意不依赖 {@code android.*}：取景页要把相机推来的 V-Log 画面在平板上
 * 实时套一层 LUT，但这段数学必须能在没有相机的环境里单独验证，
 * 所以 {@code tests/CubeLutTest.java} 用 {@code javac + java} 就能跑完。</p>
 *
 * <p>认这几个指令：{@code LUT_3D_SIZE} / {@code LUT_1D_SIZE} / {@code TITLE} /
 * {@code DOMAIN_MIN} / {@code DOMAIN_MAX} / {@code LUT_3D_INPUT_RANGE} /
 * {@code LUT_1D_INPUT_RANGE}；其余 {@code LUT_*} 指令整行跳过（厂商扩展不该让整个文件
 * 读不进来），剩下的非注释、非空行必须正好是「r g b」三个浮点数。
 * 3D 的格点排列按 .cube 约定：<b>红色变化最快</b>
 * （格点下标 = r + g·N + b·N·N）。</p>
 *
 * <p>限制：一份文件只处理一张 LUT（3D 与 1D 不能混着出现，混着直接报错）；
 * {@code DOMAIN_MIN}/{@code DOMAIN_MAX} 按 R/G/B 三个通道分别做输入归一化；
 * 不做任何色彩空间转换，调用方自己决定这张 LUT 属于哪个色彩空间。</p>
 *
 * <p>性能：{@link #apply(int[], float)} 会被实时取景每帧调用，
 * 所以查表数据在解析阶段就算好，逐像素循环里除了返回数组不分配任何对象。</p>
 */
public final class CubeLut {

    /** 3D LUT 允许的最小边长（小于 2 没法插值）。 */
    private static final int MIN_SIZE_3D = 2;

    /** 3D LUT 允许的最大边长（65³ 已经够用，再大只是白占内存）。 */
    private static final int MAX_SIZE_3D = 65;

    /** 1D LUT 条目数上限（挡掉明显异常的文件）。 */
    private static final int MAX_SIZE_1D = 1 << 16;

    /** 解析时最多缓存多少行数据（够放下合法的 3D LUT 就行）。 */
    private static final int MAX_STORE_ROWS = 400000;

    /** .cube 基本都是 ASCII，按 UTF-8 解（带 BOM 的先剥掉）。 */
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** true = 1D 曲线，false = 3D 网格。 */
    private final boolean oneD;

    /** 3D 网格边长 / 1D 每通道条目数。 */
    private final int n;

    /** 3D 表：长度 n³·3，下标 (r + g·n + b·n²)·3 + 通道（0=R 1=G 2=B）。 */
    private final float[] table;

    /** 1D 曲线：每通道一条。 */
    private final float[] curveR;
    private final float[] curveG;
    private final float[] curveB;

    /** 256 个输入值分别落在哪个格点上（每通道一张，通道的 DOMAIN 可能不同）。 */
    private final int[] rLo;
    private final int[] gLo;
    private final int[] bLo;

    /** 对应格点之间的小数部分。 */
    private final float[] rFr;
    private final float[] gFr;
    private final float[] bFr;

    private CubeLut(boolean oneD, int n, float[] table,
                    float[] curveR, float[] curveG, float[] curveB,
                    float[] domMin, float[] domMax) {
        this.oneD = oneD;
        this.n = n;
        this.table = table;
        this.curveR = curveR;
        this.curveG = curveG;
        this.curveB = curveB;
        this.rLo = new int[256];
        this.gLo = new int[256];
        this.bLo = new int[256];
        this.rFr = new float[256];
        this.gFr = new float[256];
        this.bFr = new float[256];
        buildAxis(this.rLo, this.rFr, domMin[0], domMax[0], n);
        buildAxis(this.gLo, this.gFr, domMin[1], domMax[1], n);
        buildAxis(this.bLo, this.bFr, domMin[2], domMax[2], n);
    }

    /**
     * 解析 .cube 文本（1D 或 3D）。
     *
     * <p>失败一律抛 {@link IllegalArgumentException}，message 是可以直接给用户看的中文原因。</p>
     *
     * @param bytes .cube 文件的原始字节（UTF-8，可带 BOM）
     * @return 解析好的 LUT
     * @throws IllegalArgumentException 内容为空、没有 SIZE 声明、数据行数对不上等
     */
    public static CubeLut parse(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("LUT 文件是空的");
        }
        return parseText(decode(bytes));
    }

    /**
     * 从文件解析。
     *
     * @param f .cube 文件
     * @return 解析好的 LUT
     * @throws IOException 读文件失败
     * @throws IllegalArgumentException 文件内容不是合法的 .cube
     */
    public static CubeLut parse(File f) throws IOException {
        if (f == null) {
            throw new IllegalArgumentException("LUT 文件为空");
        }
        InputStream in = new FileInputStream(f);
        ByteArrayOutputStream bos = new ByteArrayOutputStream(64 * 1024);
        try {
            byte[] tmp = new byte[16 * 1024];
            int r;
            while ((r = in.read(tmp)) > 0) {
                bos.write(tmp, 0, r);
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // 关闭失败不影响解析结果
            }
        }
        return parse(bos.toByteArray());
    }

    /** true = 1D LUT（每通道一条曲线），false = 3D 网格。 */
    public boolean is1D() {
        return oneD;
    }

    /** 3D 网格边长（如 17 / 33）；1D 时为每通道条目数。 */
    public int size() {
        return n;
    }

    /**
     * 对 ARGB 像素数组套 LUT，返回新数组（长度与入参相同）。
     *
     * <p>alpha 原样保留；{@code strength} 取 0..1，0 = 原图、1 = 完全套 LUT，
     * 中间值与原图线性混合；输入越界值 clamp，输出 clamp 到 0..255；
     * 入参为 null 或空数组时返回长度为 0 的新数组（不抛异常）。</p>
     *
     * @param argb    0xAARRGGBB 像素数组
     * @param strength 混合强度 0..1（越界会 clamp，NaN 当 0 处理）
     * @return 套完 LUT 的新数组
     */
    public int[] apply(int[] argb, float strength) {
        if (argb == null || argb.length == 0) {
            return new int[0];
        }
        float s = strength;
        if (Float.isNaN(s)) {
            s = 0f;
        } else if (s < 0f) {
            s = 0f;
        } else if (s > 1f) {
            s = 1f;
        }
        int len = argb.length;
        int[] out = new int[len];
        if (s <= 0f) {
            System.arraycopy(argb, 0, out, 0, len);
            return out;
        }
        if (oneD) {
            apply1d(argb, out, len, s);
        } else {
            apply3d(argb, out, len, s);
        }
        return out;
    }

    // ---------------- 应用 ----------------

    /** 3D：三线性插值，逐像素不分配对象。 */
    private void apply3d(int[] argb, int[] out, int len, float s) {
        final float[] t = table;
        final int size = n;
        final int sn = 3 * size;        // G 方向一步（float 下标）
        final int sn2 = sn * size;      // B 方向一步
        final int[] rlo = rLo;
        final int[] glo = gLo;
        final int[] blo = bLo;
        final float[] rfr = rFr;
        final float[] gfr = gFr;
        final float[] bfr = bFr;
        for (int i = 0; i < len; i++) {
            int px = argb[i];
            int a = (px >>> 24) & 0xFF;
            int r8 = (px >>> 16) & 0xFF;
            int g8 = (px >>> 8) & 0xFF;
            int b8 = px & 0xFF;
            int p = 3 * ((blo[b8] * size + glo[g8]) * size + rlo[r8]);
            float fr = rfr[r8];
            float fg = gfr[g8];
            float fb = bfr[b8];
            float rr = sample(t, p, sn, sn2, fr, fg, fb, 0);
            float gg = sample(t, p, sn, sn2, fr, fg, fb, 1);
            float bb = sample(t, p, sn, sn2, fr, fg, fb, 2);
            out[i] = (a << 24)
                    | (mix(r8, rr, s) << 16)
                    | (mix(g8, gg, s) << 8)
                    | mix(b8, bb, s);
        }
    }

    /** 1D：每条曲线各自线性插值。 */
    private void apply1d(int[] argb, int[] out, int len, float s) {
        final float[] cr = curveR;
        final float[] cg = curveG;
        final float[] cb = curveB;
        final int[] rlo = rLo;
        final int[] glo = gLo;
        final int[] blo = bLo;
        final float[] rfr = rFr;
        final float[] gfr = gFr;
        final float[] bfr = bFr;
        for (int i = 0; i < len; i++) {
            int px = argb[i];
            int a = (px >>> 24) & 0xFF;
            int r8 = (px >>> 16) & 0xFF;
            int g8 = (px >>> 8) & 0xFF;
            int b8 = px & 0xFF;
            int ri = rlo[r8];
            int gi = glo[g8];
            int bi = blo[b8];
            float rr = cr[ri] + (cr[ri + 1] - cr[ri]) * rfr[r8];
            float gg = cg[gi] + (cg[gi + 1] - cg[gi]) * gfr[g8];
            float bb = cb[bi] + (cb[bi + 1] - cb[bi]) * bfr[b8];
            out[i] = (a << 24)
                    | (mix(r8, rr, s) << 16)
                    | (mix(g8, gg, s) << 8)
                    | mix(b8, bb, s);
        }
    }

    /**
     * 三线性插值：p 指向 (r0,g0,b0) 格点，sn/sn2 是 G/B 方向的下标步长。
     */
    private static float sample(float[] t, int p, int sn, int sn2,
                                float fr, float fg, float fb, int ch) {
        float a0 = t[p + ch];
        float a1 = t[p + 3 + ch];
        float b0 = t[p + sn + ch];
        float b1 = t[p + sn + 3 + ch];
        float c0 = t[p + sn2 + ch];
        float c1 = t[p + sn2 + 3 + ch];
        float d0 = t[p + sn2 + sn + ch];
        float d1 = t[p + sn2 + sn + 3 + ch];
        float x0 = a0 + (a1 - a0) * fr;
        float x1 = b0 + (b1 - b0) * fr;
        float x2 = c0 + (c1 - c0) * fr;
        float x3 = d0 + (d1 - d0) * fr;
        float y0 = x0 + (x1 - x0) * fg;
        float y1 = x2 + (x3 - x2) * fg;
        return y0 + (y1 - y0) * fb;
    }

    /** 原值与 LUT 结果按 strength 线性混合，最后 clamp 到 0..255。 */
    private static int mix(int orig, float lut, float s) {
        float v = orig + (lut * 255f - orig) * s;
        int i = Math.round(v);
        if (i < 0) {
            i = 0;
        } else if (i > 255) {
            i = 255;
        }
        return i;
    }

    /** 预先算好 256 个输入值落在哪个格点、格点之间占多少（每通道一张表）。 */
    private static void buildAxis(int[] lo, float[] fr, float dmin, float dmax, int n) {
        float span = dmax - dmin;
        float last = n - 1;
        for (int v = 0; v < 256; v++) {
            float t = (v / 255f - dmin) / span;
            if (t < 0f) {
                t = 0f;
            } else if (t > 1f) {
                t = 1f;
            }
            float pos = t * last;
            int i0 = (int) pos;
            if (i0 > n - 2) {
                i0 = n - 2;
            }
            if (i0 < 0) {
                i0 = 0;
            }
            lo[v] = i0;
            fr[v] = pos - i0;
        }
    }

    // ---------------- 解析 ----------------

    /** 解码并剥掉 UTF-8 BOM。 */
    private static String decode(byte[] bytes) {
        int off = 0;
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            off = 3;
        }
        return new String(bytes, off, bytes.length - off, UTF8);
    }

    private static CubeLut parseText(String text) {
        int size = 0;
        boolean oneD = false;
        float[] domMin = new float[]{0f, 0f, 0f};
        float[] domMax = new float[]{1f, 1f, 1f};
        float[] data = new float[3 * 64];
        int dataLen = 0;
        int rows = 0;

        int lineNo = 0;
        int len = text.length();
        int pos = 0;
        while (pos <= len) {
            int eol = text.indexOf('\n', pos);
            String raw;
            if (eol < 0) {
                raw = text.substring(pos);
                pos = len + 1;
            } else {
                raw = text.substring(pos, eol);
                pos = eol + 1;
            }
            lineNo++;
            String s = raw.trim();
            int hash = s.indexOf('#');
            if (hash >= 0) {
                s = s.substring(0, hash).trim();
            }
            if (s.isEmpty()) {
                continue;
            }

            if (isKey(s, "LUT_3D_SIZE")) {
                if (size != 0) {
                    if (oneD) {
                        throw new IllegalArgumentException("第 " + lineNo
                                + " 行：这个 LUT 文件同时声明了 LUT_1D_SIZE 和 LUT_3D_SIZE，"
                                + "一次只能处理一张 LUT");
                    }
                    continue;   // 同一个 SIZE 重复出现时以先出现的为准
                }
                int v = intValue(s, "LUT_3D_SIZE", lineNo);
                if (v < MIN_SIZE_3D || v > MAX_SIZE_3D) {
                    throw new IllegalArgumentException("第 " + lineNo + " 行：LUT_3D_SIZE 必须在 "
                            + MIN_SIZE_3D + ".." + MAX_SIZE_3D + " 之间，实际 " + v);
                }
                size = v;
                oneD = false;
                continue;
            }
            if (isKey(s, "LUT_1D_SIZE")) {
                if (size != 0) {
                    if (!oneD) {
                        throw new IllegalArgumentException("第 " + lineNo
                                + " 行：这个 LUT 文件同时声明了 LUT_3D_SIZE 和 LUT_1D_SIZE，"
                                + "一次只能处理一张 LUT");
                    }
                    continue;   // 同一个 SIZE 重复出现时以先出现的为准
                }
                int v = intValue(s, "LUT_1D_SIZE", lineNo);
                if (v < 2) {
                    throw new IllegalArgumentException("第 " + lineNo
                            + " 行：LUT_1D_SIZE 至少要 2（只有 1 个点没法插值），实际 " + v);
                }
                if (v > MAX_SIZE_1D) {
                    throw new IllegalArgumentException("第 " + lineNo
                            + " 行：LUT_1D_SIZE 太大了，实际 " + v + "（上限 " + MAX_SIZE_1D + "）");
                }
                size = v;
                oneD = true;
                continue;
            }
            if (isKey(s, "TITLE")) {
                continue;       // 标题整行忽略
            }
            if (isKey(s, "DOMAIN_MIN")) {
                parseDomain(s, domMin, "DOMAIN_MIN", lineNo);
                continue;
            }
            if (isKey(s, "DOMAIN_MAX")) {
                parseDomain(s, domMax, "DOMAIN_MAX", lineNo);
                continue;
            }
            if (isKey(s, "LUT_3D_INPUT_RANGE") || isKey(s, "LUT_1D_INPUT_RANGE")) {
                // 真实 .cube 里很常见：等价于 DOMAIN_MIN / DOMAIN_MAX 一起给
                String kw = firstWord(s);
                parseInputRange(s, kw, domMin, domMax, lineNo);
                continue;
            }
            if (s.startsWith("LUT_")) {
                // 其余 LUT_* 指令整行跳过：母版 LUT 常带厂商扩展，
                // 因为一条不认识的指令就把整个文件拒掉，取景页的 LUT 还原就没法用。
                continue;
            }

            // 数值行：必须正好 3 个数
            rows++;
            String[] parts = split(s);
            if (parts.length != 3) {
                throw new IllegalArgumentException("第 " + lineNo + " 行：数据行必须是 3 个数字（r g b），实际 "
                        + parts.length + " 个");
            }
            if (rows <= MAX_STORE_ROWS) {
                if (dataLen + 3 > data.length) {
                    int cap = data.length * 2;
                    if (cap < dataLen + 3) {
                        cap = dataLen + 3;
                    }
                    float[] nb = new float[cap];
                    System.arraycopy(data, 0, nb, 0, dataLen);
                    data = nb;
                }
                for (int k = 0; k < 3; k++) {
                    data[dataLen++] = floatValue(parts[k], lineNo, k + 1);
                }
            }
        }

        if (size == 0) {
            throw new IllegalArgumentException("LUT 文件里没有 LUT_3D_SIZE 或 LUT_1D_SIZE 声明");
        }
        int expect = oneD ? size : size * size * size;
        if (rows != expect) {
            throw new IllegalArgumentException((oneD ? "1D LUT" : "3D LUT")
                    + " 数据行数不对：声明 " + size + "，实际 " + rows + " 行（应为 " + expect + " 行）");
        }
        for (int c = 0; c < 3; c++) {
            if (domMax[c] - domMin[c] <= 0f) {
                throw new IllegalArgumentException("DOMAIN_MIN / DOMAIN_MAX 非法：第 " + c
                        + " 通道的 min=" + domMin[c] + "、max=" + domMax[c] + "（max 必须大于 min）");
            }
        }

        if (oneD) {
            float[] cr = new float[size];
            float[] cg = new float[size];
            float[] cb = new float[size];
            for (int i = 0; i < size; i++) {
                cr[i] = data[i * 3];
                cg[i] = data[i * 3 + 1];
                cb[i] = data[i * 3 + 2];
            }
            return new CubeLut(true, size, null, cr, cg, cb, domMin, domMax);
        }
        // 3D：文件里的行序就是格点下标序（红色变化最快）
        float[] table = new float[expect * 3];
        System.arraycopy(data, 0, table, 0, expect * 3);
        return new CubeLut(false, size, table, null, null, null, domMin, domMax);
    }

    /** 行首是不是这个关键字（大小写不敏感，后面必须跟空白或行尾）。 */
    private static boolean isKey(String s, String kw) {
        if (s.length() < kw.length()) {
            return false;
        }
        if (!s.regionMatches(true, 0, kw, 0, kw.length())) {
            return false;
        }
        if (s.length() == kw.length()) {
            return true;
        }
        return Character.isWhitespace(s.charAt(kw.length()));
    }

    /** 关键字后面的整数值。 */
    private static int intValue(String s, String kw, int lineNo) {
        String v = s.substring(kw.length()).trim();
        if (v.isEmpty()) {
            throw new IllegalArgumentException("第 " + lineNo + " 行：" + kw + " 后面没有写数值");
        }
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("第 " + lineNo + " 行：" + kw + " 的值「" + v + "」不是整数");
        }
    }

    /** DOMAIN_MIN / DOMAIN_MAX：写 1 个数就三个通道通用，写 3 个数就按 R/G/B 分开。 */
    private static void parseDomain(String s, float[] out, String kw, int lineNo) {
        String[] parts = split(s.substring(kw.length()).trim());
        if (parts.length == 1) {
            float v = floatValue(parts[0], lineNo, 1);
            out[0] = v;
            out[1] = v;
            out[2] = v;
            return;
        }
        if (parts.length != 3) {
            throw new IllegalArgumentException("第 " + lineNo + " 行：" + kw
                    + " 必须写 1 个或 3 个数值，实际 " + parts.length + " 个");
        }
        for (int k = 0; k < 3; k++) {
            out[k] = floatValue(parts[k], lineNo, k + 1);
        }
    }

    /** LUT_3D_INPUT_RANGE / LUT_1D_INPUT_RANGE：min max 两个数，三个通道通用。 */
    private static void parseInputRange(String s, String kw, float[] domMin, float[] domMax, int lineNo) {
        String[] parts = split(s.substring(kw.length()).trim());
        if (parts.length != 2) {
            throw new IllegalArgumentException("第 " + lineNo + " 行：" + kw
                    + " 必须写 2 个数值（min max），实际 " + parts.length + " 个");
        }
        float lo = floatValue(parts[0], lineNo, 1);
        float hi = floatValue(parts[1], lineNo, 2);
        if (hi <= lo) {
            throw new IllegalArgumentException("第 " + lineNo + " 行：" + kw
                    + " 非法：min=" + lo + "、max=" + hi + "（max 必须大于 min）");
        }
        for (int c = 0; c < 3; c++) {
            domMin[c] = lo;
            domMax[c] = hi;
        }
    }

    /** 浮点数：必须是合法且有限的数字。 */
    private static float floatValue(String s, int lineNo, int idx) {
        float v;
        try {
            v = Float.parseFloat(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("第 " + lineNo + " 行：第 " + idx
                    + " 个数「" + s + "」不是合法数字");
        }
        if (Float.isNaN(v) || Float.isInfinite(v)) {
            throw new IllegalArgumentException("第 " + lineNo + " 行：第 " + idx
                    + " 个数「" + s + "」不是有限数字");
        }
        return v;
    }

    /** 按空白切分（不用正则，解析期分配少一点）。 */
    private static String[] split(String s) {
        int count = 0;
        int len = s.length();
        boolean inWord = false;
        for (int i = 0; i < len; i++) {
            boolean ws = Character.isWhitespace(s.charAt(i));
            if (!ws && !inWord) {
                count++;
            }
            inWord = !ws;
        }
        String[] out = new String[count];
        int idx = 0;
        int i = 0;
        while (i < len) {
            while (i < len && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
            if (i >= len) {
                break;
            }
            int start = i;
            while (i < len && !Character.isWhitespace(s.charAt(i))) {
                i++;
            }
            out[idx++] = s.substring(start, i);
        }
        return out;
    }

    /** 行里的第一个词（报错时用）。 */
    private static String firstWord(String s) {
        String[] parts = split(s);
        return parts.length == 0 ? s : parts[0];
    }
}
