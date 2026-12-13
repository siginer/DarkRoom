package com.fish.lumixhdr;

import android.util.Log;

/**
 * 身体塑形：解析位移场（收腰 / 窄肩 / 瘦手臂）。
 *
 * 移植自 PC 验证版 build_body_warp6.py，那版做过量化验证：
 *   · 连续性 max|d(shift)/dx| = 0.15~0.73 px/px（旧 PDE 版是 2.7，会出断层）
 *   · 衰减带落在轮廓【内侧】，u=1（真实轮廓）处严格归零 → 背景位移为 0
 *   · 位移公式 dx=(x-cx)·(1/(1-k)-1)，k>0 在结构上只可能向内收，不会方向出错
 *   · 只用「身体纵向分段」定区间，不依赖肘/腕关节坐标 → 手插口袋也不会错位
 *
 * 与网页版的差异：网页版用 MediaPipe Pose 拿肩线/髋线，这里没有 Pose，
 * 改用「人物 bbox 比例」推算纵向锚点（头顶→肩≈0.18H，髋≈0.52H）。
 * 三张全身测试图已确认这套比例可用。
 */
public final class BodySlim {

    /** 滑杆 → 三档强度上限（k 值，0~1 表示每侧最多收掉半宽的百分之多少） */
    public static final float K_WAIST = 0.24f;
    public static final float K_SHOULDER = 0.17f;
    public static final float K_ARM = 0.15f;

    private BodySlim() { }

    /** 人物几何（从分割蒙版推出来） */
    public static final class Geo {
        public int w, h;
        /** 中轴 x（蒙版质心） */
        public float cx;
        /** 塑形区间（像素） */
        public float yTop, yBot;
        /** 逐行半宽，长度 rows，索引 i 对应 y = yTop + (yBot-yTop)*i/(rows-1) */
        public float[] half;
        public int rows;
        /** 人物 bbox（诊断用） */
        public int bx0, by0, bx1, by1;

        /** 按比例缩放到另一个分辨率（工作分辨率 → 全分辨率） */
        public Geo scaled(float s) {
            if (s == 1f) return this;
            Geo g = new Geo();
            g.w = Math.round(w * s);
            g.h = Math.round(h * s);
            g.cx = cx * s;
            g.yTop = yTop * s;
            g.yBot = yBot * s;
            g.rows = rows;
            g.half = new float[rows];
            for (int i = 0; i < rows; i++) g.half[i] = half[i] * s;
            g.bx0 = Math.round(bx0 * s);
            g.by0 = Math.round(by0 * s);
            g.bx1 = Math.round(bx1 * s);
            g.by1 = Math.round(by1 * s);
            return g;
        }

        public String info() {
            return "cx=" + Math.round(cx) + " y=[" + Math.round(yTop) + "," + Math.round(yBot) + "]"
                    + " bbox=" + bx0 + "," + by0 + "-" + bx1 + "," + by1
                    + " rows=" + rows;
        }
    }

    /**
     * 从分割蒙版构建几何。
     * @param mask 0~1 概率，长度 w*h
     * @return null = 蒙版不可用（人物太小/为空）
     */
    public static Geo buildGeo(float[] mask, int w, int h) {
        if (mask == null || mask.length < w * h || w < 16 || h < 16) return null;

        // ---- 1) bbox + 质心（阈值 0.5）----
        long sumX = 0, cnt = 0;
        int x0 = w, y0 = h, x1 = -1, y1 = -1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                if (mask[row + x] > 0.5f) {
                    sumX += x; cnt++;
                    if (x < x0) x0 = x;
                    if (x > x1) x1 = x;
                    if (y < y0) y0 = y;
                    if (y > y1) y1 = y;
                }
            }
        }
        if (cnt < (long) (w * h) * 0.01 || x1 <= x0 || y1 <= y0) return null;

        Geo g = new Geo();
        g.w = w; g.h = h;
        g.cx = (float) sumX / cnt;
        g.bx0 = x0; g.by0 = y0; g.bx1 = x1; g.by1 = y1;

        final float H = y1 - y0;
        // 纵向锚点：头顶→肩 ≈ 0.18H，髋 ≈ 0.52H（全身人像平均比例）
        final float yShoulder = y0 + H * 0.18f;
        final float yHip = y0 + H * 0.52f;
        // 塑形区间：肩线略上 → 髋下 14%（与网页版 v6 一致）
        g.yTop = yShoulder - H * 0.03f;
        g.yBot = yHip + H * 0.14f;
        if (g.yBot - g.yTop < 8f) return null;

        // ---- 2) 逐行半宽（左右分别取，避免把贴身的物体算进来）----
        final int rows = 96;
        g.rows = rows;
        g.half = new float[rows];
        for (int i = 0; i < rows; i++) {
            float fy = g.yTop + (g.yBot - g.yTop) * i / (float) (rows - 1);
            int yy = (int) (fy + 0.5f);
            if (yy < 0) yy = 0;
            if (yy >= h) yy = h - 1;
            int row = yy * w;
            int lx = -1, rx = -1;
            for (int x = 0; x < w; x++) {
                if (mask[row + x] > 0.5f) { lx = x; break; }
            }
            for (int x = w - 1; x >= 0; x--) {
                if (mask[row + x] > 0.5f) { rx = x; break; }
            }
            float half;
            if (lx < 0 || rx <= lx) {
                half = 24f;                      // 该行没人：给个默认值，靠 gate 自然归零
            } else {
                float hl = g.cx - lx, hr = rx - g.cx;
                half = Math.max(hl, hr);
                // 上限：不超过 bbox 宽的一半（防止手臂张开时把半宽撑爆）
                half = Math.min(half, (x1 - x0) * 0.62f);
                half = Math.max(half, 12f);
            }
            g.half[i] = half;
        }
        // ---- 3) 平滑半宽（中值 + 高斯），消除手臂/裙摆造成的锯齿 ----
        smoothInPlace(g.half);
        return g;
    }

    /**
     * 施加塑形（原地改 argb）。
     *
     * @param waist    收腰 0~1（滑杆 /100）
     * @param shoulder 窄肩 0~1
     * @param arm      瘦手臂 0~1
     */
    public static void apply(int[] argb, int w, int h, Geo g,
                             float waist, float shoulder, float arm) {
        if (argb == null || g == null || w < 16 || h < 16) return;
        if (waist <= 0.001f && shoulder <= 0.001f && arm <= 0.001f) return;

        final float kW = K_WAIST * clamp01(waist);
        final float kS = K_SHOULDER * clamp01(shoulder);
        final float kA = K_ARM * clamp01(arm);
        final float span = Math.max(1f, g.yBot - g.yTop);
        final int rows = g.rows;
        final int[] src = new int[w * h];
        System.arraycopy(argb, 0, src, 0, w * h);

        for (int y = 0; y < h; y++) {
            final float frac = (y - g.yTop) / span;
            final boolean inRange = frac > -0.06f && frac < 1.06f;
            float wWaist = 0f, wShoulder = 0f, wArm = 0f;
            if (inRange) {
                float f = clamp01(frac);
                // 两端严格 0 的窗
                float window = (float) Math.pow(Math.sin(Math.PI * f), 0.55);
                wWaist = window * (float) Math.exp(-sq((f - 0.58f) / 0.20f));
                wShoulder = window * (float) Math.exp(-sq((f - 0.09f) / 0.085f));
                wArm = window * (float) Math.exp(-sq((f - 0.32f) / 0.135f));
            }
            // 该行半宽（双线性插值 rows 表）
            float half = halfAt(g, frac);
            final int rowOff = y * w;
            for (int x = 0; x < w; x++) {
                final float dxc = x - g.cx;
                final float u = Math.abs(dxc) / half;
                if (u >= 1.0f) { continue; }              // 轮廓外：一个像素都不动
                // gate：u<0.68 全效，u=1.0 严格归零
                final float gate = 1f - smoothstep(0.68f, 1.0f, u);
                if (gate <= 0.001f) continue;
                float k = (kW * wWaist + kS * wShoulder + kA * wArm) * gate;
                if (k <= 0.0005f) continue;
                if (k > 0.36f) k = 0.36f;
                // v19.1：位移改成「中心 0 → 轮廓内侧(0.85)峰值 → 轮廓处归零」的钟形，
                // 幅度固定为 k*half*0.30，【不随离中轴距离增长】。
                // 旧写法 (x-cx)/(1-k) 会让越远的地方位移越大 —— 张开的手臂被拉宽就是它。
                float shape = (u <= 0.85f) ? (u / 0.85f) : ((1f - u) / 0.15f);
                if (shape < 0f) shape = 0f;
                float shift = k * half * 0.30f * shape;
                float sx = x + (dxc >= 0f ? shift : -shift);
                if (sx < 0f) sx = 0f;
                if (sx > w - 1.001f) sx = w - 1.001f;
                int ix = (int) sx;
                float fx = sx - ix;
                int c0 = src[rowOff + ix];
                int c1 = (ix + 1 < w) ? src[rowOff + ix + 1] : c0;
                argb[rowOff + x] = mul(c0, 1f - fx) + mul(c1, fx);
            }
        }
    }

    // ---------------- 内部工具 ----------------

    private static float halfAt(Geo g, float frac) {
        if (g.half == null || g.rows <= 1) return 24f;
        float t = clamp01(frac) * (g.rows - 1);
        int i = (int) t;
        if (i >= g.rows - 1) return g.half[g.rows - 1];
        float f = t - i;
        return g.half[i] * (1 - f) + g.half[i + 1] * f;
    }

    /** ARGB 线性混合（分量各自插值；alpha 固定 0xFF 由调用方保证） */
    private static int mul(int c, float k) {
        int a = (int) (((c >>> 24) & 0xFF) * k);
        int r = (int) (((c >> 16) & 0xFF) * k);
        int gg = (int) (((c >> 8) & 0xFF) * k);
        int b = (int) ((c & 0xFF) * k);
        return (a << 24) | (r << 16) | (gg << 8) | b;
    }

    /** 中值(5) + 高斯(σ=2) 平滑 */
    private static void smoothInPlace(float[] v) {
        int n = v.length;
        if (n < 5) return;
        float[] t = new float[n];
        for (int i = 0; i < n; i++) {
            float[] w = new float[5];
            for (int k = -2; k <= 2; k++) {
                int j = i + k;
                if (j < 0) j = 0;
                if (j >= n) j = n - 1;
                w[k + 2] = v[j];
            }
            // 5 元中值
            for (int a = 0; a < 5; a++) {
                for (int b = a + 1; b < 5; b++) {
                    if (w[b] < w[a]) { float tmp = w[a]; w[a] = w[b]; w[b] = tmp; }
                }
            }
            t[i] = w[2];
        }
        // 高斯 σ=2，半径 4
        final float[] gk = {0.0545f, 0.2442f, 0.4026f, 0.2442f, 0.0545f};
        for (int i = 0; i < n; i++) {
            float s = 0f;
            for (int k = -2; k <= 2; k++) {
                int j = i + k;
                if (j < 0) j = 0;
                if (j >= n) j = n - 1;
                s += t[j] * gk[k + 2];
            }
            v[i] = s;
        }
    }

    private static float sq(float v) { return v * v; }
    private static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }

    private static float smoothstep(float e0, float e1, float x) {
        float t = (x - e0) / (e1 - e0);
        if (t < 0f) t = 0f;
        if (t > 1f) t = 1f;
        return t * t * (3f - 2f * t);
    }
}
