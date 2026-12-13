package com.fish.lumixhdr;

/**
 * 形体塑形 —— MLS-Rigid 版（替换 BodySlim 的解析位移场）。
 *
 * 为什么要换：BodySlim 用的是「逐行解析位移场」——每个像素各自算位移，
 * 位移梯度大的地方（腰侧、手臂根部）必然出现拉丝/剪切；这是模型本身的问题，调参压不住。
 * 本类改用 Moving Least Squares 刚体变形（Schaefer 2006）：
 *
 *     对每个像素 v 解一个刚体最小二乘：
 *         w_i = 1/|p_i - v|^(2a)
 *         p* = Σw p / Σw ,  q* = Σw q / Σw
 *         θ  = atan2( Σw <p̂,q̂>⊥ , Σw <p̂,q̂> )
 *         f(v) = q* + R(θ)(v - p*)
 *
 *   单控制点主导的区域近似刚体 → 腰侧不会把手臂拉歪，手臂内部也不会被剪切。
 *
 * 接口与 BodySlim.apply 完全一致（int[] argb 原地改），只是位移场算法不同，
 * 所以 BeautyEngine 里只需把 BodySlim.apply 换成 BodyShapeMLS.apply 一行。
 *
 * 纯 Java，不 import 任何 android 类，可在 PC 上直接 javac 编译 + 跑自测。
 */
public final class BodyShapeMLS {

    /** 全局增益：滑杆满量程只保留 70%（与模拟器 SHAPE_GAIN 一致，避免拉过头） */
    public static final float GAIN = 0.70f;
    /** 肩/腰/胯控制点相对半宽的横向插入位置（0 = 中轴，1 = 轮廓） */
    private static final float[] SH_FRAC = {0.05f, 0.10f, 0.15f, 0.20f};
    private static final float[] WAIST_FRAC = {0.42f, 0.50f, 0.58f, 0.66f, 0.74f};
    private static final float[] ARM_FRAC = {0.24f, 0.32f, 0.40f};
    private static final float[] HIP_FRAC = {0.84f, 0.90f, 0.96f, 1.00f};
    /** MLS 计算网格步长（粗网格 + 双线性上采样；MLS 场是低频的） */
    private static final int GRID = 8;
    /** 位移逐像素上限（相对半宽），防爆 */
    private static final float CAP = 0.32f;

    private BodyShapeMLS() { }

    /** 与 BodySlim.apply 同签名的三滑杆入口（收腰 / 窄肩 / 瘦手臂） */
    public static void apply(int[] argb, int w, int h, BodySlim.Geo g,
                             float waist, float shoulder, float arm) {
        apply(argb, w, h, g, waist, shoulder, arm, 0f, 0f);
    }

    /**
     * 五滑杆入口。
     *
     * @param waist    收腰 0~1
     * @param shoulder 窄肩 0~1（正 = 内收）
     * @param arm      瘦手臂 0~1
     * @param hip      臀胯 -1~1（负 = 收胯，正 = 丰臀）
     * @param leg      瘦腿 0~1（BodySlim.Geo 覆盖不到腿时为 0 无效）
     */
    public static void apply(int[] argb, int w, int h, BodySlim.Geo g,
                             float waist, float shoulder, float arm, float hip, float leg) {
        apply(argb, w, h, g, null, 0, 0, waist, shoulder, arm, hip, leg);
    }

    /**
     * 带人物蒙版的入口：门控直接用分割概率，**轮廓外一个像素都不动**（最稳，推荐引擎用这个）。
     *
     * @param mask 工作分辨率人物概率 0~1，行优先（mw*mh）；null 则退回 half 门控
     */
    public static void apply(int[] argb, int w, int h, BodySlim.Geo g,
                             float[] mask, int mw, int mh,
                             float waist, float shoulder, float arm, float hip, float leg) {
        if (argb == null || g == null || w < 16 || h < 16) return;
        float kW = clamp01(waist) * GAIN, kS = clamp01(shoulder) * GAIN;
        float kA = clamp01(arm) * GAIN, kH = clamp(hip, -1f, 1f) * GAIN, kL = clamp01(leg) * GAIN;
        if (kW < 1e-3f && kS < 1e-3f && kA < 1e-3f && Math.abs(kH) < 1e-3f && kL < 1e-3f) return;

        final int n = w * h;
        final int[] src = new int[n];
        System.arraycopy(argb, 0, src, 0, n);

        // ---------- 1) 控制点（源 → 目标） ----------
        final float span = Math.max(1f, g.yBot - g.yTop);
        final int MAXPT = 80;
        float[] px = new float[MAXPT], py = new float[MAXPT];
        float[] qx = new float[MAXPT], qy = new float[MAXPT];
        int cnt = 0;

        // 5 个锚点：上方 / 胸口 / 下方 / 左右远点（防止 MLS 全局漂移）
        cnt = add(px, py, qx, qy, cnt, g.cx, g.yTop - 2.2f * span, 0f, 0f);
        cnt = add(px, py, qx, qy, cnt, g.cx, g.yTop + 0.22f * span, 0f, 0f);
        cnt = add(px, py, qx, qy, cnt, g.cx, Math.min(h - 1f, g.yBot + 2.0f * span), 0f, 0f);
        cnt = add(px, py, qx, qy, cnt, Math.max(0f, g.cx - 3f * maxHalf(g)), g.yBot, 0f, 0f);
        cnt = add(px, py, qx, qy, cnt, Math.min(w - 1f, g.cx + 3f * maxHalf(g)), g.yBot, 0f, 0f);

        // 各段的横向收缩：控制点放在轮廓边缘（±half），朝中轴移动
        cnt = addBand(px, py, qx, qy, cnt, g, SH_FRAC, kS * 0.55f * maxHalf(g) * 0.5f, w, h);
        cnt = addBand(px, py, qx, qy, cnt, g, WAIST_FRAC, kW * 1.00f * maxHalf(g) * 0.5f, w, h);
        cnt = addBand(px, py, qx, qy, cnt, g, HIP_FRAC, kH * 0.85f * maxHalf(g) * 0.5f, w, h);
        cnt = addBand(px, py, qx, qy, cnt, g, ARM_FRAC, kA * 0.70f * maxHalf(g) * 0.5f, w, h);
        if (cnt <= 5) return;

        // ---------- 2) 支撑域 ----------
        int sx0 = Integer.MAX_VALUE, sx1 = -1, sy0 = Integer.MAX_VALUE, sy1 = -1;
        for (int i = 0; i < cnt; i++) {
            sx0 = Math.min(sx0, (int) Math.floor(px[i]));
            sx1 = Math.max(sx1, (int) Math.ceil(px[i]));
            sy0 = Math.min(sy0, (int) Math.floor(py[i]));
            sy1 = Math.max(sy1, (int) Math.ceil(py[i]));
        }
        sx0 = Math.max(0, sx0 - 8); sx1 = Math.min(w - 1, sx1 + 8);
        sy0 = Math.max(0, sy0 - 8); sy1 = Math.min(h - 1, sy1 + 8);
        final int bw = sx1 - sx0 + 1, bh = sy1 - sy0 + 1;
        if (bw < 8 || bh < 8) return;

        // ---------- 3) 粗网格 MLS ----------
        final int gw = (bw + GRID - 1) / GRID + 1, gh = (bh + GRID - 1) / GRID + 1;
        final float[] gdx = new float[gw * gh], gdy = new float[gw * gh];
        final float[] wbuf = new float[cnt];
        final float capPx = CAP * maxHalf(g);

        for (int gy = 0; gy < gh; gy++) {
            final float vy = sy0 + gy * (float) GRID;
            for (int gx = 0; gx < gw; gx++) {
                final float vx = sx0 + gx * (float) GRID;
                float wsum = 0f;
                for (int i = 0; i < cnt; i++) {
                    float ddx = vx - px[i], ddy = vy - py[i];
                    float wt = 1f / (ddx * ddx + ddy * ddy + 1e-3f);
                    wbuf[i] = wt; wsum += wt;
                }
                float inv = 1f / wsum;
                float psx = 0f, psy = 0f, qsx = 0f, qsy = 0f;
                for (int i = 0; i < cnt; i++) {
                    float wt = wbuf[i];
                    psx += wt * px[i]; psy += wt * py[i];
                    qsx += wt * qx[i]; qsy += wt * qy[i];
                }
                psx *= inv; psy *= inv; qsx *= inv; qsy *= inv;
                float dot = 0f, crs = 0f;
                for (int i = 0; i < cnt; i++) {
                    float wt = wbuf[i];
                    float ax = px[i] - psx, ay = py[i] - psy;
                    float bx = qx[i] - qsx, by = qy[i] - qsy;
                    dot += wt * (ax * bx + ay * by);
                    crs += wt * (ax * by - ay * bx);
                }
                float th = (float) Math.atan2(crs, dot);
                float c = (float) Math.cos(th), s = (float) Math.sin(th);
                float rx = vx - psx, ry = vy - psy;
                float fx = c * rx - s * ry + qsx;
                float fy = s * rx + c * ry + qsy;
                float ddx = fx - vx, ddy = fy - vy;
                float m = (float) Math.sqrt(ddx * ddx + ddy * ddy);
                if (m > capPx && m > 1e-4f) { float sc = capPx / m; ddx *= sc; ddy *= sc; }
                gdx[gy * gw + gx] = ddx;
                gdy[gy * gw + gx] = ddy;
            }
        }

        // ---------- 4) 逐像素反向采样（双线性取场 + 双线性取色） ----------
        //   支援域边界必须严格归零：MLS 是全局的，边界处位移不为 0 会在 bbox 边缘留下接缝。
        //   这里在 bbox 内做 24px 的边界淡出窗，彻底消除接缝（锚点之外的保险）。
        final int MARG = 24;
        for (int y = sy0; y <= sy1; y++) {
            float wy = edgeWin(y, sy0, sy1, MARG);
            if (wy <= 0.002f) continue;
            // 人物轮廓门控：只在 |x-cx| <= 1.35·half 内动，外面一个像素都不碰（背景锁定）
            final float frac = (y - g.yTop) / span;
            final float half = Math.max(6f, halfAt(g, frac));
            final float invHalf = 1f / half;
            float fy = (y - sy0) / (float) GRID;
            int y0 = (int) fy; float ty = fy - y0;
            int y1 = Math.min(gh - 1, y0 + 1);
            final int rowOff = y * w;
            for (int x = sx0; x <= sx1; x++) {
                float wx = edgeWin(x, sx0, sx1, MARG);
                if (wx <= 0.002f) continue;
                // 双重门控：蒙版概率 × 轮廓距离，取更严的那个
                // （蒙版会把白墙/白门误判成人物，只靠它会拖到背景；只靠 half 又会漏掉歪姿）
                float u = Math.abs(x - g.cx) * invHalf;
                if (u > 1.02f) continue;
                float gateHalf = 1f - sstep((u - 0.86f) / 0.16f);
                float bodyGate = gateHalf;
                if (mask != null && mw > 0 && mh > 0) {
                    float pv = sampleMask(mask, mw, mh, x, w, y, h);
                    bodyGate = Math.min(gateHalf, sstep((pv - 0.22f) / 0.30f));
                }
                if (bodyGate <= 0.002f) continue;
                float fx = (x - sx0) / (float) GRID;
                int x0 = (int) fx; float tx = fx - x0;
                int x1 = Math.min(gw - 1, x0 + 1);
                int i00 = y0 * gw + x0, i10 = y0 * gw + x1, i01 = y1 * gw + x0, i11 = y1 * gw + x1;
                float gate = wx * wy * bodyGate;
                float dxv = lerp2(gdx[i00], gdx[i10], gdx[i01], gdx[i11], tx, ty) * gate;
                float dyv = lerp2(gdy[i00], gdy[i10], gdy[i01], gdy[i11], tx, ty) * gate;
                if (Math.abs(dxv) < 0.05f && Math.abs(dyv) < 0.05f) continue;
                // SlimWarp 的约定：out(x,y) = src(x - dx, y - dy)  →  这里 MLS 给的是正向位移，直接减
                float sx = x - dxv, sy = y - dyv;
                if (sx < 0f) sx = 0f; else if (sx > w - 1.001f) sx = w - 1.001f;
                if (sy < 0f) sy = 0f; else if (sy > h - 1.001f) sy = h - 1.001f;
                int ix = (int) sx, iy = (int) sy;
                float ax = sx - ix, ay = sy - iy;
                int ix1 = Math.min(w - 1, ix + 1), iy1 = Math.min(h - 1, iy + 1);
                int c00 = src[iy * w + ix], c10 = src[iy * w + ix1];
                int c01 = src[iy1 * w + ix], c11 = src[iy1 * w + ix1];
                argb[rowOff + x] = bilinear(c00, c10, c01, c11, ax, ay);
            }
        }
    }

    // ------------------------------------------------------------------ 工具

    private static int add(float[] px, float[] py, float[] qx, float[] qy, int n,
                           float x, float y, float dx, float dy) {
        if (n >= px.length) return n;
        px[n] = x; py[n] = y; qx[n] = x + dx; qy[n] = y + dy;
        return n + 1;
    }

    /**
     * 沿若干高度放「左、右各一个」控制点：位置取该行轮廓边缘（cx ∓ half），
     * 目标朝中轴移动 amp（amp 为负则向外，用于丰臀）。
     */
    private static int addBand(float[] px, float[] py, float[] qx, float[] qy, int n,
                               BodySlim.Geo g, float[] fracs, float amp, int w, int h) {
        if (Math.abs(amp) < 0.05f) return n;
        final float span = Math.max(1f, g.yBot - g.yTop);
        for (int i = 0; i < fracs.length; i++) {
            float f = fracs[i];
            float y = g.yTop + f * span;
            float half = Math.min(halfAt(g, f), 1.45f * medianHalf(g));
            if (half < 6f) continue;
            // 两端淡出，避免上/下边缘出现硬接缝
            float taper = 1f;
            if (i == 0) taper = 0.55f;
            if (i == fracs.length - 1) taper = 0.55f;
            float a = amp * taper;
            // v36：控制点收到轮廓内侧（0.85×half）—— MLS 是把轮廓推过去，
        // 控制点贴 ±half 时贴边背景必被一起拖；收进内侧后轮廓不动、背景不拖。
        float hx = half * 0.85f;
        float xl = g.cx - hx, xr = g.cx + hx;
            n = add(px, py, qx, qy, n, xl, y, +a, 0f);     // 左边缘朝 +x（内收）
            n = add(px, py, qx, qy, n, xr, y, -a, 0f);     // 右边缘朝 -x
        }
        return n;
    }

    /** Geo 的 half[] 双线性取值（与 BodySlim.halfAt 同逻辑） */
    private static float halfAt(BodySlim.Geo g, float frac) {
        if (g.half == null || g.rows <= 1) return 24f;
        float t = clamp01(frac) * (g.rows - 1);
        int i = (int) t;
        if (i >= g.rows - 1) return g.half[g.rows - 1];
        float f = t - i;
        return g.half[i] * (1 - f) + g.half[i + 1] * f;
    }

    private static float maxHalf(BodySlim.Geo g) {
        float m = 8f;
        if (g.half != null) for (float v : g.half) if (v > m) m = v;
        return m;
    }

    private static float lerp2(float a, float b, float c, float d, float tx, float ty) {
        float ab = a + (b - a) * tx;
        float cd = c + (d - c) * tx;
        return ab + (cd - ab) * ty;
    }

    private static int bilinear(int c00, int c10, int c01, int c11, float ax, float ay) {
        float w00 = (1 - ax) * (1 - ay), w10 = ax * (1 - ay);
        float w01 = (1 - ax) * ay, w11 = ax * ay;
        int a = (int) (((c00 >>> 24) & 0xFF) * w00 + ((c10 >>> 24) & 0xFF) * w10
                + ((c01 >>> 24) & 0xFF) * w01 + ((c11 >>> 24) & 0xFF) * w11);
        int r = (int) (((c00 >> 16) & 0xFF) * w00 + ((c10 >> 16) & 0xFF) * w10
                + ((c01 >> 16) & 0xFF) * w01 + ((c11 >> 16) & 0xFF) * w11);
        int g2 = (int) (((c00 >> 8) & 0xFF) * w00 + ((c10 >> 8) & 0xFF) * w10
                + ((c01 >> 8) & 0xFF) * w01 + ((c11 >> 8) & 0xFF) * w11);
        int b = (int) (((c00) & 0xFF) * w00 + ((c10) & 0xFF) * w10
                + ((c01) & 0xFF) * w01 + ((c11) & 0xFF) * w11);
        return (a << 24) | (r << 16) | (g2 << 8) | b;
    }

/** smoothstep（0..1 输入） */
    private static float sstep(float q) {
        if (q <= 0f) return 0f;
        if (q >= 1f) return 1f;
        return q * q * (3f - 2f * q);
    }

    /** 双线性采样人物概率（mask 在工作分辨率 mw x mh，目标在 w x h 分辨率） */
    /** half[] 的中位数（抗「背景被误判进蒙版」的离群值） */
    private static float medianHalf(BodySlim.Geo g) {
        if (g.half == null || g.half.length == 0) return 24f;
        float[] c = g.half.clone();
        java.util.Arrays.sort(c);
        return c[c.length / 2];
    }
    private static float sampleMask(float[] m, int mw, int mh, int x, int w, int y, int h) {
        float fx = (x + 0.5f) * mw / w - 0.5f;
        float fy = (y + 0.5f) * mh / h - 0.5f;
        int x0 = (int) Math.floor(fx), y0 = (int) Math.floor(fy);
        float ax = fx - x0, ay = fy - y0;
        int x1 = x0 + 1, y1 = y0 + 1;
        if (x0 < 0) x0 = 0;
        if (x1 < 0) x1 = 0;
        if (x0 > mw - 1) x0 = mw - 1;
        if (x1 > mw - 1) x1 = mw - 1;
        if (y0 < 0) y0 = 0;
        if (y1 < 0) y1 = 0;
        if (y0 > mh - 1) y0 = mh - 1;
        if (y1 > mh - 1) y1 = mh - 1;
        float v00 = m[y0 * mw + x0], v10 = m[y0 * mw + x1];
        float v01 = m[y1 * mw + x0], v11 = m[y1 * mw + x1];
        return (v00 * (1 - ax) + v10 * ax) * (1 - ay) + (v01 * (1 - ax) + v11 * ax) * ay;
    }
    private static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }
    private static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

    /** 支援域边界淡出窗：距 bbox 边界 margin 像素内平滑降到 0（消除接缝） */
    private static float edgeWin(int v, int v0, int v1, int margin) {
        int a = Math.min(v - v0, v1 - v);
        if (a >= margin) return 1f;
        if (a <= 0) return 0f;
        float t = a / (float) margin;
        return t * t * (3f - 2f * t);
    }
}
