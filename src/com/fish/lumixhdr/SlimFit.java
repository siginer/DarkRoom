package com.fish.lumixhdr;

/**
 * 人像美化页的瘦脸 / 大眼几何（任务书「PC 已验证」版的照抄实现）。
 *
 * 坐标系（由 FaceFind 从 android.media.FaceDetector 的双眼 + 眼距反推）：
 *   · 原点 O = 双眼中点；u = 双眼连线单位向量（左眼→右眼）
 *   · v = 垂直 u、指向下巴（图像里向下的那一侧，vy > 0）
 *   · fw = 脸宽（≈2.35×眼距），fh = 眼睛到下巴的高度（≈1.80×眼距）
 *
 * ── v2 重做（用户实测反馈：旧版"压颧骨/下颌线不动/都在动下巴"）──
 * 旧版病灶（478 关键点实测，见 evidence/slim2/metrics.json）：
 *   旧脸颊点 (±0.50fw, 0.05fh) 正好压在颧骨弓上（b≈0.09ed），权重吃满 → 压颧骨；
 *   旧下颌点 (±0.38/0.22/0.10fw, 0.90/1.00/1.05fh) 的 b = 1.62~1.89ed，落在下巴上，
 *   而真实下颌角（gonion）在 b≈1.32ed = 0.73fh → 下颌线几乎不动、下巴被拉；
 *   旧位移上限 3.5%fw + 半径 0.34fw 让位移进一步被摊薄。
 *
 * 新几何（a 单位 fw、b 单位 fh，实测换算 fw=2.35ed、fh=1.80ed）：
 *   下颌线二次曲线：耳下 E=(±0.50, 0.28) → 下巴 C=(0, 1.06)，中间控制点 (±0.58, 0.86)
 *       （5 张人像 478 轮廓最小二乘拟合中位数；曲线中点正好落在 gonion 上）
 *   每侧等距 5 个下颌控制点（t=(i+1)/6），位移沿 u 向内收；
 *   权重 w(t)=t^1.6 × (1-smoothstep(0.55→0.85,t))，峰值归一化 → 落在 t≈0.6~0.7
 *   脸颊只保留 (±0.46, 0.62) 一层，位移 = 旧版的 35%
 *   下巴 (0, 1.10) 只做上提，幅度 = 旧版的 30%
 *   固定点：双眼 / 鼻尖 / 两嘴角（位移 0，参与权重把五官钉住）
 *
 * 两个滑杆（都通到美化页「塑形」组）：
 *   瘦脸   0~100：主控下颌线收窄，100 时下颌点峰值位移 4.5%fw（实测下颌角宽度 -9.6%）
 *   下颌线 0~100：把人脸下半部从 U 形往 V 形改 —— 下颌点向「耳下—下巴连线」投影靠拢
 *
 * 位移：
 *   高斯权重 w = smoothstep(1 - dist/(0.22·fw))，smoothstep(q)=q²(3-2q)
 *   → 加权归一化（除以权重和，和 < 1 按 1，避免远处被放大）
 *   → 逐像素截断 ±5% fw（任务书）
 *   → 反向采样 out(x,y) = src(x - dx, y - dy)（写成 x + dx 会把脸拉宽，已踩过）
 *   大眼：每只眼睛 0.55×眼距 半径内径向放大，滑杆 100 时 +15%，同一个位移场里
 *
 * 纯 Java（不 import 任何 android 类）：PC 上可跑数值自测；Bitmap 的像素读写
 * 全部由 BeautyPage 负责（工作分辨率算位移场 → 全分辨率按位移场 remap）。
 */
public final class SlimFit {

    private SlimFit() { }

    /** 人脸几何（单位：当前位图像素） */
    public static final class Geom {
        public float cx, cy;           // 双眼中点
        public float ed;               // 眼距
        public float ux, uy;           // 眼向（左眼→右眼）
        public float vx, vy;           // 垂直向下（指向下巴）
        public float fw, fh;           // 脸宽 / 眼睛→下巴高
        public float ex1, ey1, ex2, ey2; // 双眼
        /**
         * 5 个关键点（左眼/右眼/鼻尖/右嘴角/左嘴角，各 2 个 float，与 geom 同坐标系）。
         * YuNet 检出时有值（真实五官位置，做「固定点」最准）；
         * 回落 FaceDetector 时为 null，固定点按脸框比例推算。
         */
        public float[] kps;
        /**
         * 478 个真实关键点（x,y 交替，与 geom 同坐标系；与 MediaPipe FaceMesh 索引一致）。
         * ONNX 478 模型检出时有值 —— 瘦脸/大眼直接用真实下颌线/脸颊/眼轮廓点；
         * 只有 YuNet 框+5点 或 FaceDetector 回落时为 null，走旧的框推算逻辑。
         */
        public float[] lm;
        /** 检测来源：onnx478 / yunet / yunet5 / facedetector */
        public String source = "";
        /** 检测框（与 geom 同坐标系；几何合理性闸门用） */
        public float bx, by, bw, bh;
        /** 关键点收拢（侧脸/大角度）时用检测框推回眼距与眼睛位置：可用于皮肤遮罩，但不做塑形 */
        public boolean kpsSynthetic;

        public Geom scaled(float s) {
            Geom g = new Geom();
            g.cx = cx * s; g.cy = cy * s; g.ed = ed * s;
            g.ux = ux; g.uy = uy; g.vx = vx; g.vy = vy;
            g.fw = fw * s; g.fh = fh * s;
            g.ex1 = ex1 * s; g.ey1 = ey1 * s; g.ex2 = ex2 * s; g.ey2 = ey2 * s;
            g.source = source;
            g.kpsSynthetic = kpsSynthetic;
            g.bx = bx * s; g.by = by * s; g.bw = bw * s; g.bh = bh * s;
            if (kps != null) {
                g.kps = new float[kps.length];
                for (int i = 0; i < kps.length; i++) g.kps[i] = kps[i] * s;
            }
            if (lm != null) {
                g.lm = new float[lm.length];
                for (int i = 0; i < lm.length; i++) g.lm[i] = lm[i] * s;
            }
            return g;
        }

        public String info() {
            return (source == null || source.isEmpty() ? "" : source + " ") + "脸宽 " + Math.round(fw)
                    + "px 眼距 " + Math.round(ed) + "px 轴向 "
                    + Math.round(Math.toDegrees(Math.atan2(uy, ux))) + "°";
        }
    }

    /** 位移场（工作分辨率；只有支撑域，四分之一像素定点） */
    public static final class Field {
        public int workW, workH;
        public short[] dx, dy;          // Q4：值 / 16 = 像素
        public int bw, bh, bx0, by0, bx1, by1;
        public int maxAbs;              // 支撑域内最大位移（像素，向上取整）
        public String info = "";

        public int rawDx(int x, int y) {
            if (x < bx0 || x > bx1 || y < by0 || y > by1) return 0;
            return dx[(y - by0) * bw + (x - bx0)];
        }
        public int rawDy(int x, int y) {
            if (x < bx0 || x > bx1 || y < by0 || y > by1) return 0;
            return dy[(y - by0) * bw + (x - bx0)];
        }
    }

    // ---- 下颌线二次曲线（单位：a=fw、b=fh，相对双眼中点 O）----
    /** 耳下点 E */
    private static final float EAR_A = 0.50f;
    private static final float EAR_B = 0.28f;
    /** 曲线终点 = 下巴 C */
    private static final float CHIN_C_B = 1.06f;
    /** 二次曲线中间控制点（478 轮廓最小二乘拟合中位数，曲线中点落在 gonion） */
    private static final float BEZ_A = 0.58f;
    private static final float BEZ_B = 0.86f;
    /** 每侧下颌控制点数 */
    private static final int JAW_N = 5;
    /** 权重 w(t)=t^1.6，末端收口把峰值压到 t≈0.6~0.7 */
    private static final float TAPER_FROM = 0.55f;
    private static final float TAPER_TO   = 0.85f;

    // ---- 脸颊（只保留一层，避免压颧骨）/ 下巴 ----
    private static final float CHEEK_A = 0.46f;
    private static final float CHEEK_B = 0.62f;
    private static final float CHIN_PT_B = 1.10f;
    /** 固定点（FaceDetector 回落路径用）：鼻尖、两嘴角 */
    private static final float NOSE_B  = 0.30f;
    private static final float MOUTH_A = 0.16f;
    private static final float MOUTH_B = 0.62f;

    /** 高斯半径 = 0.22 × fw（0.34 会把嘴角/颧骨一起拖） */
    private static final float RAD = 0.22f;
    /** 逐像素截断 = 5% fw（任务书） */
    private static final float LIMIT = 0.05f;
    /** 瘦脸=100 时下颌点峰值位移 4.5% fw */
    private static final float K_JAW = 0.045f;
    /** 脸颊位移 = 旧版（0.09fw @100）的 35% */
    private static final float K_CHEEK = 0.35f * 0.09f;
    /** 下巴上提 = 旧版（0.008fh @100）的 30% */
    private static final float K_CHIN = 0.30f * 0.008f;
    /** 下颌线=100 时下颌点向弦线靠拢的比例 */
    private static final float JL_MAX = 0.20f;
    /** 大眼：半径 0.55ed，滑杆 100 → 放大 15% */
    private static final float EYE_R = 0.55f;
    private static final float EYE_MAX = 0.15f;

    // =================== v3：真实 478 关键点方案（MediaPipe FaceMesh 拓扑） ===================
    /** 478 点索引：下颌线（左/右，耳侧→下巴） */
    public static final int[] LM_JAW_L = {132, 58, 172, 136, 150, 149, 176, 148};
    public static final int[] LM_JAW_R = {361, 288, 397, 365, 379, 378, 400, 377};
    public static final int LM_CHIN = 152;
    public static final int LM_CHEEK_L = 234, LM_CHEEK_R = 454;
    public static final int LM_NOSE = 1;
    public static final int LM_MOUTH_L = 61, LM_MOUTH_R = 291;
    public static final int LM_INNER_EYE_L = 133, LM_INNER_EYE_R = 362;
    public static final int LM_FOREHEAD = 10;
    /** 眼轮廓（各 9 点，取均值当眼中心） */
    public static final int[] LM_EYE_L = {33, 7, 163, 144, 145, 153, 154, 155, 133};
    public static final int[] LM_EYE_R = {362, 382, 381, 380, 374, 373, 390, 249, 263};
    /** 新方案：高斯半径 0.16fw（比旧 0.22 更集中，位移不被多控制点摊薄） */
    private static final float LM_RAD = 0.16f;
    /** 新方案：瘦脸=100 时下颌点峰值 3.5%fw（PC 实测下颌角宽度 -4.9%，颧骨/眼/嘴 0 变化） */
    private static final float LM_K_JAW = 0.035f;

    /**
     * 几何合理性闸门：人脸框不满足下面任何一条就判定「不可信」，不要硬套瘦脸（用户实机反馈）。
     *   ① 面积占比合理（0.4% ~ 70%）
     *   ② 宽高比 0.6 ~ 1.1（放宽到 0.55~1.2 兼容轻微偏转/EXIF 方向）
     *   ③ 双眼间距 ≥ 0.30 × 脸宽
     *   ④ 眼睛在脸框上半部（相对高度 < 0.55）
     * @return null = 可信；否则是写日志/UI 用的原因
     */
    public static String check(Geom g, int imgW, int imgH) {
        if (g == null) return "没有可用的人脸";
        if (g.kpsSynthetic) return "侧脸关键点不稳定（仅做皮肤/肤色）";
        if (imgW <= 8 || imgH <= 8) return "图像尺寸异常";
        if (g.bw < 8f || g.bh < 8f) return "人脸框无效";
        float area = (g.bw * g.bh) / ((float) imgW * imgH);
        // v28：面积闸门从 0.4% 降到 0.08% —— 全身照的脸本来就只有 0.3~0.5%，
        // 那就是这张照片唯一的主角，不能因为小就整张跳过塑形（用户明确要求）。
        if (area < 0.0008f) return "脸太小（占比 " + pct(area) + "）";
        if (area > 0.80f) return "脸太大/框异常（占比 " + pct(area) + "）";
        float ar = g.bw / Math.max(1f, g.bh);
        if (ar < 0.42f || ar > 1.55f) return "脸框宽高比异常（" + round2(ar) + "）";
        if (g.fw > 1f && g.ed / g.fw < 0.20f) return "眼距偏小（" + round2(g.ed / g.fw) + "×脸宽）";
        float eyeY = (g.ey1 + g.ey2) * 0.5f;
        float rel = (eyeY - g.by) / Math.max(1f, g.bh);
        if (rel > 0.60f) return "眼睛不在脸框上半部（" + round2(rel) + "）";
        if (rel < -0.20f) return "眼睛在脸框外（" + round2(rel) + "）";
        return null;
    }

    private static String pct(float v) { return Math.round(v * 1000f) / 10f + "%"; }

    private static String round2(float v) { return String.valueOf(Math.round(v * 100f) / 100f); }

    /**
     * 构建位移场（工作分辨率）。四个滑杆全 0 或没有脸时返回 null（调用方跳过重采样）。
     *
     * @param cheek 瘦脸 0~100（主控下颌线收窄）
     * @param jaw   下颌线 0~100（U 形→V 形：下颌点向「耳下—下巴连线」靠拢）
     * @param chin  下巴 0~100（只做小幅上提）
     * @param bigEye 大眼 0~100
     */
    public static Field build(Geom g, int w, int h, int cheek, int jaw, int chin, int bigEye) {
        return build(g, w, h, cheek, jaw, chin, bigEye, 0, 0);
    }

    /** v23：加瘦鼻翼 / 微笑唇（与 HTML 塑形 Tab 对齐） */
    public static Field build(Geom g, int w, int h, int cheek, int jaw, int chin, int bigEye,
                              int noseThin, int smile) {
        if (g == null || w <= 8 || h <= 8 || g.fw < 8f) return null;
        // 有 478 点 → 真实下颌线/脸颊/眼轮廓做控制点；否则回落框+5点推算
        if (g.lm != null && g.lm.length >= 956) {
            Field f = buildFromLandmarks(g, w, h, cheek, jaw, chin, bigEye, noseThin, smile);
            if (f != null) return f;
        }
        return buildFromBox(g, w, h, cheek, jaw, chin, bigEye);
    }

    /**
     * AI 面部流畅：用 478 点沿下颌线 → 下巴 → 另一侧下颌线做邻域平滑，
     * 把轮廓上的局部凹凸推向更顺滑的弧线（不改动脸颊/五官锚点）。
     * 纯几何位移场，与瘦脸共用同一套重采样。
     */
    public static Field buildFlow(Geom g, int w, int h, int strength) {
        if (g == null || g.lm == null || g.lm.length < 956 || w <= 8 || h <= 8 || g.fw < 12f) return null;
        strength = clamp(strength, 0, 100);
        if (strength <= 0) return null;
        final float[] lm = g.lm;
        final int nL = LM_JAW_L.length, nR = LM_JAW_R.length;
        final int n = nL + 1 + nR;
        float[] ox = new float[n], oy = new float[n];
        int k = 0;
        for (int i = 0; i < nL; i++) {
            int id = LM_JAW_L[i];
            ox[k] = lm[id * 2]; oy[k] = lm[id * 2 + 1]; k++;
        }
        ox[k] = lm[LM_CHIN * 2]; oy[k] = lm[LM_CHIN * 2 + 1]; k++;
        for (int i = nR - 1; i >= 0; i--) {
            int id = LM_JAW_R[i];
            ox[k] = lm[id * 2]; oy[k] = lm[id * 2 + 1]; k++;
        }
        float[] sx = java.util.Arrays.copyOf(ox, n), sy = java.util.Arrays.copyOf(oy, n);
        for (int pass = 0; pass < 2; pass++) {
            float[] tx = java.util.Arrays.copyOf(sx, n), ty = java.util.Arrays.copyOf(sy, n);
            for (int i = 1; i < n - 1; i++) {
                tx[i] = 0.25f * sx[i - 1] + 0.5f * sx[i] + 0.25f * sx[i + 1];
                ty[i] = 0.25f * sy[i - 1] + 0.5f * sy[i] + 0.25f * sy[i + 1];
            }
            sx = tx; sy = ty;
        }
        final float maxMove = 0.022f * g.fw * (strength / 100f);
        final float rad = 0.12f * g.fw;
        float[] px = new float[n], py = new float[n], ddx = new float[n], ddy = new float[n];
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        float maxDisp = 0f;
        for (int i = 0; i < n; i++) {
            px[i] = ox[i]; py[i] = oy[i];
            float dx = i == 0 || i == n - 1 ? 0f : (sx[i] - ox[i]) * 1.8f;
            float dy = i == 0 || i == n - 1 ? 0f : (sy[i] - oy[i]) * 1.8f;
            float len = (float) Math.sqrt(dx * dx + dy * dy);
            if (len > maxMove) { dx = dx / len * maxMove; dy = dy / len * maxMove; }
            ddx[i] = dx; ddy[i] = dy;
            if (len > maxDisp) maxDisp = len;
            minX = Math.min(minX, px[i] - rad); maxX = Math.max(maxX, px[i] + rad);
            minY = Math.min(minY, py[i] - rad); maxY = Math.max(maxY, py[i] + rad);
        }
        if (maxDisp < 0.02f) return null;
        int bx0 = Math.max(0, (int) Math.floor(minX));
        int by0 = Math.max(0, (int) Math.floor(minY));
        int bx1 = Math.min(w - 1, (int) Math.ceil(maxX));
        int by1 = Math.min(h - 1, (int) Math.ceil(maxY));
        if (bx1 <= bx0 || by1 <= by0) return null;
        final int bw = bx1 - bx0 + 1, bh = by1 - by0 + 1;
        float[] ax = new float[bw * bh], ay = new float[bw * bh], ws = new float[bw * bh];
        final float invRad = 1f / Math.max(1f, rad);
        for (int i = 0; i < n; i++) {
            if (ddx[i] == 0f && ddy[i] == 0f) continue;
            int x0 = Math.max(bx0, (int) Math.floor(px[i] - rad));
            int x1 = Math.min(bx1, (int) Math.ceil(px[i] + rad));
            int y0 = Math.max(by0, (int) Math.floor(py[i] - rad));
            int y1 = Math.min(by1, (int) Math.ceil(py[i] + rad));
            if (x1 < x0 || y1 < y0) continue;
            for (int y = y0; y <= y1; y++) {
                float dy2 = y - py[i];
                int row = (y - by0) * bw;
                for (int x = x0; x <= x1; x++) {
                    float dx2 = x - px[i];
                    float dist = (float) Math.sqrt(dx2 * dx2 + dy2 * dy2);
                    float q = 1f - dist * invRad;
                    if (q <= 0f) continue;
                    float wgt = q * q * (3f - 2f * q);
                    int idx = row + (x - bx0);
                    ws[idx] += wgt;
                    ax[idx] += wgt * ddx[i];
                    ay[idx] += wgt * ddy[i];
                }
            }
        }
        final float lim = 0.05f * g.fw;
        short[] fdx = new short[bw * bh], fdy = new short[bw * bh];
        int maxAbs = 0;
        for (int idx = 0; idx < fdx.length; idx++) {
            float s = ws[idx];
            if (s < 0.0001f) continue;
            float dvx = ax[idx] / Math.max(1f, s);
            float dvy = ay[idx] / Math.max(1f, s);
            if (dvx > lim) dvx = lim; else if (dvx < -lim) dvx = -lim;
            if (dvy > lim) dvy = lim; else if (dvy < -lim) dvy = -lim;
            fdx[idx] = (short) Math.round(dvx * 16f);
            fdy[idx] = (short) Math.round(dvy * 16f);
            int m = Math.max(Math.abs(fdx[idx]), Math.abs(fdy[idx]));
            if (m > maxAbs) maxAbs = m;
        }
        if (maxAbs == 0) return null;
        Field f = new Field();
        f.workW = w; f.workH = h;
        f.bw = bw; f.bh = bh; f.bx0 = bx0; f.by0 = by0; f.bx1 = bx1; f.by1 = by1;
        f.dx = fdx; f.dy = fdy;
        f.maxAbs = (maxAbs + 15) / 16 + 1;
        f.info = "面部流畅 " + strength + "（轮廓平滑）· 支撑 " + bw + "x" + bh + " 最大位移 " + f.maxAbs + "px";
        return f;
    }

    /**
     * 478 点真实控制点（v3）：
     *   · 下颌线 16 点（132/58/172/136/150/149/176/148 + 361/288/397/365/379/378/400/377），
     *     权重按解剖高度 b = ((p-O)·v)/fh：0.30 以下(颧骨)不拉，0.60~0.85(下颌角/颊)满权重，0.85~1.02 收口；
     *     位移沿 u 向脸中线收，峰值 3.5%fw@滑杆100；下颌线滑杆沿「耳下—下巴」弦线靠拢。
     *   · 下巴 152 只上提；固定锚点 = 颧骨(234/454，脸宽不缩) / 鼻尖 / 两嘴角 / 内眼角 / 额头。
     *   · 大眼用真实眼轮廓中心（FaceFind 已写入 ex1/ey1/ex2/ey2），半径 0.55ed。
     */
    public static Field buildFromLandmarks(Geom g, int w, int h, int cheek, int jaw, int chin, int bigEye) {
        return buildFromLandmarks(g, w, h, cheek, jaw, chin, bigEye, 0, 0);
    }

    public static Field buildFromLandmarks(Geom g, int w, int h, int cheek, int jaw, int chin, int bigEye,
                                           int noseThin, int smile) {
        if (g == null || g.lm == null || g.lm.length < 956 || w <= 8 || h <= 8) return null;
        final float[] lm = g.lm;
        cheek = clamp(cheek, 0, 100);
        jaw = clamp(jaw, 0, 100);
        chin = clamp(chin, 0, 100);
        bigEye = clamp(bigEye, 0, 100);
        noseThin = clamp(noseThin, 0, 100);
        smile = clamp(smile, 0, 100);
        final float fw = g.fw, fh = g.fh;
        final float rad = LM_RAD * fw;
        final float lim = LIMIT * fw;
        final float ux = g.ux, uy = g.uy, vx = g.vx, vy = g.vy;
        final float cx = g.cx, cy = g.cy;
        final float slimK = LM_K_JAW * fw * (cheek / 100f);
        final float jlK = JL_MAX * (jaw / 100f);
        final float chinK = K_CHIN * fh * (chin / 100f);
        final float noseK = 0.055f * g.ed * (noseThin / 100f);
        final float smileK = 0.055f * g.ed * (smile / 100f);
        if (slimK <= 0f && jlK <= 0f && chinK <= 0f && bigEye <= 0
                && noseK <= 0f && smileK <= 0f) return null;

        // 16 下颌控制点 + 1 下巴 + 8 锚点 + 2 鼻翼 + 2 嘴角
        final int nAll = 16 + 1 + 8 + 4;
        float[] px = new float[nAll], py = new float[nAll];
        float[] ddx = new float[nAll], ddy = new float[nAll];
        int k = 0;
        for (int side = 0; side < 2; side++) {
            final int[] ids = (side == 0) ? LM_JAW_L : LM_JAW_R;
            final float sign = (side == 0) ? -1f : 1f;   // -1 = 图像左侧
            final float earX = lm[ids[0] * 2], earY = lm[ids[0] * 2 + 1];
            final float chinX = lm[LM_CHIN * 2], chinY = lm[LM_CHIN * 2 + 1];
            final float chx = chinX - earX, chy = chinY - earY;
            final float ll = chx * chx + chy * chy;
            for (int i = 0; i < ids.length; i++) {
                final int id = ids[i];
                final float pX = lm[id * 2], pY = lm[id * 2 + 1];
                final float b = (((pX - cx) * vx) + ((pY - cy) * vy)) / Math.max(1f, fh);
                final float wt = jawWeight(b);
                float du = -sign * slimK * wt;   // u 方向内收
                float dv = 0f;
                if (ll > 1e-6f) {
                    float s = (((pX - earX) * chx) + ((pY - earY) * chy)) / ll;
                    if (s < 0f) s = 0f; else if (s > 1f) s = 1f;
                    final float qx = earX + s * chx, qy = earY + s * chy;
                    final float ex = qx - pX, ey = qy - pY;
                    du += jlK * wt * ((ex * ux) + (ey * uy));
                    dv += jlK * wt * ((ex * vx) + (ey * vy));
                }
                px[k] = pX; py[k] = pY;
                ddx[k] = (ux * du) + (vx * dv);
                ddy[k] = (uy * du) + (vy * dv);
                k++;
            }
        }
        // 下巴：只沿 v 上提
        px[k] = lm[LM_CHIN * 2]; py[k] = lm[LM_CHIN * 2 + 1];
        ddx[k] = -chinK * vx; ddy[k] = -chinK * vy; k++;
        // 固定锚点（位移 0，参与权重归一化把脸宽/五官钉住）
        final int[] anchors = {LM_CHEEK_L, LM_CHEEK_R, LM_NOSE, LM_MOUTH_L, LM_MOUTH_R,
                LM_INNER_EYE_L, LM_INNER_EYE_R, LM_FOREHEAD};
        for (int i = 0; i < anchors.length; i++) {
            px[k] = lm[anchors[i] * 2]; py[k] = lm[anchors[i] * 2 + 1];
            ddx[k] = 0f; ddy[k] = 0f; k++;
        }
        // ---- v23 瘦鼻翼：两鼻翼点(129/358)朝鼻尖(4)靠拢 ----
        if (noseK > 0f) {
            final float tipX = lm[LM_NOSE * 2], tipY = lm[LM_NOSE * 2 + 1];
            final int[] alars = {129, 358};
            for (int ai = 0; ai < alars.length; ai++) {
                final float ax2 = lm[alars[ai] * 2], ay2 = lm[alars[ai] * 2 + 1];
                float dxn = tipX - ax2, dyn = tipY - ay2;
                final float dl = (float) Math.sqrt(dxn * dxn + dyn * dyn);
                px[k] = ax2; py[k] = ay2;
                if (dl > 0.5f) { ddx[k] = dxn / dl * noseK; ddy[k] = dyn / dl * noseK; }
                else { ddx[k] = 0f; ddy[k] = 0f; }
                k++;
            }
        } else { for (int ai = 0; ai < 2; ai++) { px[k] = cx; py[k] = cy; ddx[k] = 0f; ddy[k] = 0f; k++; } }
        // ---- v23 微笑唇：两嘴角(61/291)沿 -v（向上）微抬 ----
        if (smileK > 0f) {
            final int[] corners = {LM_MOUTH_L, LM_MOUTH_R};
            for (int ci = 0; ci < corners.length; ci++) {
                px[k] = lm[corners[ci] * 2]; py[k] = lm[corners[ci] * 2 + 1];
                ddx[k] = -vx * smileK * 0.85f;
                ddy[k] = -vy * smileK * 0.85f;
                k++;
            }
        } else { for (int ci = 0; ci < 2; ci++) { px[k] = cx; py[k] = cy; ddx[k] = 0f; ddy[k] = 0f; k++; } }

        // ---- 支撑域：控制点圆盘并集 ∪ 眼睛放大圆 ----
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < nAll; i++) {
            if (px[i] - rad < minX) minX = px[i] - rad;
            if (px[i] + rad > maxX) maxX = px[i] + rad;
            if (py[i] - rad < minY) minY = py[i] - rad;
            if (py[i] + rad > maxY) maxY = py[i] + rad;
        }
        final float eyeR = EYE_R * g.ed;
        if (bigEye > 0) {
            minX = Math.min(minX, g.ex1 - eyeR); maxX = Math.max(maxX, g.ex1 + eyeR);
            minY = Math.min(minY, g.ey1 - eyeR); maxY = Math.max(maxY, g.ey1 + eyeR);
            minX = Math.min(minX, g.ex2 - eyeR); maxX = Math.max(maxX, g.ex2 + eyeR);
            minY = Math.min(minY, g.ey2 - eyeR); maxY = Math.max(maxY, g.ey2 + eyeR);
        }
        int bx0 = Math.max(0, (int) Math.floor(minX));
        int by0 = Math.max(0, (int) Math.floor(minY));
        int bx1 = Math.min(w - 1, (int) Math.ceil(maxX));
        int by1 = Math.min(h - 1, (int) Math.ceil(maxY));
        if (bx1 <= bx0 || by1 <= by0) return null;
        final int bw = bx1 - bx0 + 1, bh = by1 - by0 + 1;

        float[] ax = new float[bw * bh];
        float[] ay = new float[bw * bh];
        float[] ws = new float[bw * bh];
        final float invRad = 1f / Math.max(1f, rad);
        for (int i = 0; i < nAll; i++) {
            int x0 = Math.max(bx0, (int) Math.floor(px[i] - rad));
            int x1 = Math.min(bx1, (int) Math.ceil(px[i] + rad));
            int y0 = Math.max(by0, (int) Math.floor(py[i] - rad));
            int y1 = Math.min(by1, (int) Math.ceil(py[i] + rad));
            if (x1 < x0 || y1 < y0) continue;
            final float p0x = px[i], p0y = py[i];
            final float dxi = ddx[i], dyi = ddy[i];
            final boolean moved = (dxi != 0f || dyi != 0f);
            for (int y = y0; y <= y1; y++) {
                float dy2 = y - p0y;
                int row = (y - by0) * bw;
                for (int x = x0; x <= x1; x++) {
                    float dx2 = x - p0x;
                    float dist = (float) Math.sqrt(dx2 * dx2 + dy2 * dy2);
                    float q = 1f - dist * invRad;
                    if (q <= 0f) continue;
                    float wgt = q * q * (3f - 2f * q);
                    int idx = row + (x - bx0);
                    ws[idx] += wgt;
                    if (moved) {
                        ax[idx] += wgt * dxi;
                        ay[idx] += wgt * dyi;
                    }
                }
            }
        }

        // ---- 归一化 + 截断 + 大眼（真实眼中心径向放大）----
        short[] fdx = new short[bw * bh];
        short[] fdy = new short[bw * bh];
        final float eyeScale = bigEye > 0 ? (1f + EYE_MAX * bigEye / 100f) : 1f;
        final float eyeK = 1f - 1f / eyeScale;
        final float invEyeR = 1f / Math.max(1f, eyeR);
        int maxAbs = 0;
        for (int j = 0; j < bh; j++) {
            int y = by0 + j;
            float ey1 = y - g.ey1, ey2 = y - g.ey2;
            int row = j * bw;
            for (int i = 0; i < bw; i++) {
                int x = bx0 + i;
                int idx = row + i;
                float s = ws[idx];
                if (s < 1f) s = 1f;
                float dvx = ax[idx] / s;
                float dvy = ay[idx] / s;
                if (bigEye > 0) {
                    float ex1 = x - g.ex1, ex2 = x - g.ex2;
                    float d1 = (float) Math.sqrt(ex1 * ex1 + ey1 * ey1);
                    float q1 = 1f - d1 * invEyeR;
                    if (q1 > 0f) {
                        float w1 = q1 * q1 * (3f - 2f * q1);
                        dvx += ex1 * eyeK * w1;
                        dvy += ey1 * eyeK * w1;
                    }
                    float d2 = (float) Math.sqrt(ex2 * ex2 + ey2 * ey2);
                    float q2 = 1f - d2 * invEyeR;
                    if (q2 > 0f) {
                        float w2 = q2 * q2 * (3f - 2f * q2);
                        dvx += ex2 * eyeK * w2;
                        dvy += ey2 * eyeK * w2;
                    }
                }
                if (dvx > lim) dvx = lim; else if (dvx < -lim) dvx = -lim;
                if (dvy > lim) dvy = lim; else if (dvy < -lim) dvy = -lim;
                fdx[idx] = (short) Math.round(dvx * 16f);
                fdy[idx] = (short) Math.round(dvy * 16f);
                int a1 = Math.abs(fdx[idx]), a2 = Math.abs(fdy[idx]);
                int m = a1 > a2 ? a1 : a2;
                if (m > maxAbs) maxAbs = m;
            }
        }

        Field f = new Field();
        f.workW = w; f.workH = h;
        f.bw = bw; f.bh = bh; f.bx0 = bx0; f.by0 = by0; f.bx1 = bx1; f.by1 = by1;
        f.dx = fdx; f.dy = fdy;
        f.maxAbs = (maxAbs + 15) / 16 + 1;
        f.info = "瘦脸 " + cheek + "/下颌线 " + jaw + "/下巴 " + chin + "/大眼 " + bigEye
                + "（478 点真实下颌线：峰值 " + fmt(slimK) + "px 弦线靠拢 " + fmt(jlK * 100f) + "%"
                + " 下巴上提 " + fmt(chinK) + "px）· " + g.info()
                + " · 支撑 " + bw + "x" + bh + " 最大位移 " + f.maxAbs + "px";
        return f;
    }

    /** 下颌线权重：b 为沿 v 的解剖高度（0=眼线，1=下巴）；0.30 以下不拉，0.60~0.85 满权重，0.85 后收口 */
    private static float jawWeight(float b) {
        float r = (b - 0.30f) / 0.30f;
        if (r < 0f) r = 0f; else if (r > 1f) r = 1f;
        r = r * r * (3f - 2f * r);
        float f = (b - 0.85f) / 0.17f;
        if (f < 0f) f = 0f; else if (f > 1f) f = 1f;
        f = f * f * (3f - 2f * f);
        return r * (1f - f);
    }

    /** 旧路径：脸框 + 5 点推算控制点（YuNet5 / FaceDetector 回落） */
    private static Field buildFromBox(Geom g, int w, int h, int cheek, int jaw, int chin, int bigEye) {
        if (g == null || w <= 8 || h <= 8 || g.fw < 8f) return null;
        cheek = clamp(cheek, 0, 100);
        jaw = clamp(jaw, 0, 100);
        chin = clamp(chin, 0, 100);
        bigEye = clamp(bigEye, 0, 100);
        final float fw = g.fw, fh = g.fh;
        final float rad = RAD * fw;
        final float lim = LIMIT * fw;
        final float ux = g.ux, uy = g.uy, vx = g.vx, vy = g.vy;
        final float cx = g.cx, cy = g.cy;

        // 瘦脸 = 下颌线收窄量（像素）；下颌线 = 向弦线靠拢比例；脸颊/下巴是固定小幅陪衬
        final float slimK  = K_JAW * fw * (cheek / 100f);
        final float jlK    = JL_MAX * (jaw / 100f);
        final float cheekK = K_CHEEK * fw * (cheek / 100f);
        final float chinK  = K_CHIN * fh * (chin / 100f);
        if (slimK <= 0f && jlK <= 0f && cheekK <= 0f && chinK <= 0f && bigEye <= 0) return null;

        // ---- 10 个下颌控制点 + 2 脸颊 + 1 下巴 + 5 固定点 ----
        final int nAll = JAW_N * 2 + 2 + 1 + 5;
        float[] px = new float[nAll], py = new float[nAll];
        float[] ddx = new float[nAll], ddy = new float[nAll];
        int k = 0;

        // 下颌线权重：w(t)=t^1.6 × 末端收口，归一化到峰值 1（峰值 t≈0.6~0.7）
        final float[] wt = new float[JAW_N];
        float wmax = 0f;
        for (int i = 0; i < JAW_N; i++) {
            float t = (i + 1f) / (JAW_N + 1f);
            float wp = (float) Math.pow(t, 1.6);
            float uu = (t - TAPER_FROM) / (TAPER_TO - TAPER_FROM);
            if (uu < 0f) uu = 0f; else if (uu > 1f) uu = 1f;
            wp *= (1f - uu * uu * (3f - 2f * uu));
            wt[i] = wp;
            if (wp > wmax) wmax = wp;
        }
        if (wmax > 1e-6f) for (int i = 0; i < JAW_N; i++) wt[i] /= wmax;

        // 耳下 E、下巴 C、二次曲线中间控制点 P1（(a,b) 像素，相对 O）
        final float eA = EAR_A * fw, eB = EAR_B * fh;
        final float cB = CHIN_C_B * fh;
        final float p1A = BEZ_A * fw, p1B = BEZ_B * fh;
        for (int sg = -1; sg <= 1; sg += 2) {
            final float ea = sg * eA, eb = eB;              // 耳下点
            final float cea = -ea, ceb = cB - eb;           // 弦向量 E->C
            final float ll = cea * cea + ceb * ceb;
            for (int i = 0; i < JAW_N; i++) {
                final float t = (i + 1f) / (JAW_N + 1f), omt = 1f - t;
                // 二次 Bézier B(t) = (1-t)²E + 2t(1-t)P1 + t²C
                final float pa = omt * omt * ea + 2f * t * omt * (sg * p1A) + t * t * 0f;
                final float pb = omt * omt * eb + 2f * t * omt * p1B + t * t * cB;
                // 下颌线：向「耳下—下巴连线」投影靠拢（0 = 不动，100 = 靠拢 20%）
                float qa = pa, qb = pb;
                if (ll > 1e-6f) {
                    float s = ((pa - ea) * cea + (pb - eb) * ceb) / ll;
                    if (s < 0f) s = 0f; else if (s > 1f) s = 1f;
                    qa = ea + s * cea;
                    qb = eb + s * ceb;
                }
                final float da = -sg * slimK * wt[i] + jlK * wt[i] * (qa - pa);
                final float db = jlK * wt[i] * (qb - pb);
                px[k] = cx + ux * pa + vx * pb;
                py[k] = cy + uy * pa + vy * pb;
                ddx[k] = ux * da + vx * db;
                ddy[k] = uy * da + vy * db;
                k++;
            }
        }
        // 脸颊（只保留一层，避免压颧骨）：沿 u 向内收 = 旧版 35%
        for (int sg = -1; sg <= 1; sg += 2) {
            final float a = sg * CHEEK_A * fw, b = CHEEK_B * fh;
            px[k] = cx + ux * a + vx * b;
            py[k] = cy + uy * a + vy * b;
            ddx[k] = -sg * cheekK * ux;
            ddy[k] = -sg * cheekK * uy;
            k++;
        }
        // 下巴：只沿 v 向上提（= 旧版 30%），不做横向收窄
        px[k] = cx + vx * (CHIN_PT_B * fh);
        py[k] = cy + vy * (CHIN_PT_B * fh);
        ddx[k] = -chinK * vx;
        ddy[k] = -chinK * vy;
        k++;
        // 固定点：双眼 / 鼻尖 / 两嘴角（位移 0，但参与权重把五官钉住）
        // YuNet 检出时直接用 5 个真实关键点；FaceDetector 回落时按脸框比例推算。
        if (g.kps != null && g.kps.length >= 10) {
            for (int i = 0; i < 5; i++) {
                px[k] = g.kps[i * 2];
                py[k] = g.kps[i * 2 + 1];
                ddx[k] = 0f;
                ddy[k] = 0f;
                k++;
            }
        } else {
            px[k] = g.ex1; py[k] = g.ey1; ddx[k] = 0f; ddy[k] = 0f; k++;
            px[k] = g.ex2; py[k] = g.ey2; ddx[k] = 0f; ddy[k] = 0f; k++;
            px[k] = cx + vx * (NOSE_B * fh); py[k] = cy + vy * (NOSE_B * fh);
            ddx[k] = 0f; ddy[k] = 0f; k++;
            for (int sg = -1; sg <= 1; sg += 2) {
                float a = sg * MOUTH_A * fw;
                float b = MOUTH_B * fh;
                px[k] = cx + ux * a + vx * b;
                py[k] = cy + uy * a + vy * b;
                ddx[k] = 0f; ddy[k] = 0f; k++;
            }
        }

        // ---- 支撑域：所有点圆盘的并集 ∪ 眼睛放大圆，夹到图内 ----
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < nAll; i++) {
            if (px[i] - rad < minX) minX = px[i] - rad;
            if (px[i] + rad > maxX) maxX = px[i] + rad;
            if (py[i] - rad < minY) minY = py[i] - rad;
            if (py[i] + rad > maxY) maxY = py[i] + rad;
        }
        final float eyeR = EYE_R * g.ed;
        if (bigEye > 0) {
            minX = Math.min(minX, g.ex1 - eyeR); maxX = Math.max(maxX, g.ex1 + eyeR);
            minY = Math.min(minY, g.ey1 - eyeR); maxY = Math.max(maxY, g.ey1 + eyeR);
            minX = Math.min(minX, g.ex2 - eyeR); maxX = Math.max(maxX, g.ex2 + eyeR);
            minY = Math.min(minY, g.ey2 - eyeR); maxY = Math.max(maxY, g.ey2 + eyeR);
        }
        int bx0 = Math.max(0, (int) Math.floor(minX));
        int by0 = Math.max(0, (int) Math.floor(minY));
        int bx1 = Math.min(w - 1, (int) Math.ceil(maxX));
        int by1 = Math.min(h - 1, (int) Math.ceil(maxY));
        if (bx1 <= bx0 || by1 <= by0) return null;
        final int bw = bx1 - bx0 + 1, bh = by1 - by0 + 1;

        // ---- 加权累积（float 数组只在这个支撑域里，1~2MP 以内）----
        float[] ax = new float[bw * bh];
        float[] ay = new float[bw * bh];
        float[] ws = new float[bw * bh];
        final float invRad = 1f / Math.max(1f, rad);
        for (int i = 0; i < nAll; i++) {
            int x0 = Math.max(bx0, (int) Math.floor(px[i] - rad));
            int x1 = Math.min(bx1, (int) Math.ceil(px[i] + rad));
            int y0 = Math.max(by0, (int) Math.floor(py[i] - rad));
            int y1 = Math.min(by1, (int) Math.ceil(py[i] + rad));
            if (x1 < x0 || y1 < y0) continue;
            final float p0x = px[i], p0y = py[i];
            final float dxi = ddx[i], dyi = ddy[i];
            final boolean moved = (dxi != 0f || dyi != 0f);
            for (int y = y0; y <= y1; y++) {
                float dy2 = y - p0y;
                int row = (y - by0) * bw;
                for (int x = x0; x <= x1; x++) {
                    float dx2 = x - p0x;
                    float dist = (float) Math.sqrt(dx2 * dx2 + dy2 * dy2);
                    float q = 1f - dist * invRad;
                    if (q <= 0f) continue;
                    float wgt = q * q * (3f - 2f * q);   // smoothstep
                    int idx = row + (x - bx0);
                    ws[idx] += wgt;
                    if (moved) {
                        ax[idx] += wgt * dxi;
                        ay[idx] += wgt * dyi;
                    }
                }
            }
        }

        // ---- 归一化 + 截断 + 大眼（径向放大），写 Q4 ----
        short[] fdx = new short[bw * bh];
        short[] fdy = new short[bw * bh];
        final float eyeScale = bigEye > 0 ? (1f + EYE_MAX * bigEye / 100f) : 1f;
        final float eyeK = 1f - 1f / eyeScale;      // src 往眼中心收 → 放大
        final float invEyeR = 1f / Math.max(1f, eyeR);
        int maxAbs = 0;
        int n = bw * bh;
        for (int j = 0; j < bh; j++) {
            int y = by0 + j;
            float ey1 = y - g.ey1, ey2 = y - g.ey2;
            int row = j * bw;
            for (int i = 0; i < bw; i++) {
                int x = bx0 + i;
                int idx = row + i;
                float s = ws[idx];
                if (s < 1f) s = 1f;
                float dvx = ax[idx] / s;
                float dvy = ay[idx] / s;
                if (bigEye > 0) {
                    float ex1 = x - g.ex1, ex2 = x - g.ex2;
                    float d1 = (float) Math.sqrt(ex1 * ex1 + ey1 * ey1);
                    float q1 = 1f - d1 * invEyeR;
                    if (q1 > 0f) {
                        float w1 = q1 * q1 * (3f - 2f * q1);
                        dvx += ex1 * eyeK * w1;
                        dvy += ey1 * eyeK * w1;
                    }
                    float d2 = (float) Math.sqrt(ex2 * ex2 + ey2 * ey2);
                    float q2 = 1f - d2 * invEyeR;
                    if (q2 > 0f) {
                        float w2 = q2 * q2 * (3f - 2f * q2);
                        dvx += ex2 * eyeK * w2;
                        dvy += ey2 * eyeK * w2;
                    }
                }
                if (dvx > lim) dvx = lim; else if (dvx < -lim) dvx = -lim;
                if (dvy > lim) dvy = lim; else if (dvy < -lim) dvy = -lim;
                int qx = Math.round(dvx * 16f);
                int qy = Math.round(dvy * 16f);
                fdx[idx] = (short) qx;
                fdy[idx] = (short) qy;
                int a1 = Math.abs(qx), a2 = Math.abs(qy);
                int m = a1 > a2 ? a1 : a2;
                if (m > maxAbs) maxAbs = m;
            }
        }

        Field f = new Field();
        f.workW = w;
        f.workH = h;
        f.bw = bw;
        f.bh = bh;
        f.bx0 = bx0;
        f.by0 = by0;
        f.bx1 = bx1;
        f.by1 = by1;
        f.dx = fdx;
        f.dy = fdy;
        f.maxAbs = (maxAbs + 15) / 16 + 1;
        f.info = "瘦脸 " + cheek + "/下颌线 " + jaw + "/下巴 " + chin + "/大眼 " + bigEye
                + "（下颌点峰值 " + fmt(slimK) + "px 弦线靠拢 " + fmt(jlK * 100f) + "%"
                + " 脸颊 " + fmt(cheekK) + "px 下巴上提 " + fmt(chinK) + "px）"
                + " · " + g.info()
                + " · 支撑 " + bw + "x" + bh + " 最大位移 " + f.maxAbs + "px";
        return f;
    }

    private static String fmt(float v) {
        return String.valueOf(Math.round(v * 10000f) / 10000f);
    }

    // =================================================================
    // 重采样（反向采样：out(x,y) = src(x - dx, y - dy)）
    // =================================================================

    /** 同分辨率整图重采样（预览用） */
    public static void warpArray(int[] src, int w, int h, Field f, int[] dst) {
        if (src == null || f == null || dst == null || w <= 0 || h <= 0) return;
        final int bx0 = f.bx0, by0 = f.by0, bx1 = f.bx1, by1 = f.by1, bw = f.bw;
        final short[] fdx = f.dx, fdy = f.dy;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            boolean inRow = (y >= by0 && y <= by1);
            int fRow = inRow ? (y - by0) * bw : -1;
            for (int x = 0; x < w; x++) {
                int dqx = 0, dqy = 0;
                if (inRow && x >= bx0 && x <= bx1) {
                    int idx = fRow + (x - bx0);
                    dqx = fdx[idx];
                    dqy = fdy[idx];
                }
                if (dqx == 0 && dqy == 0) {
                    dst[row + x] = src[row + x];
                    continue;
                }
                float fx = x - dqx * 0.0625f;
                float fy = y - dqy * 0.0625f;
                dst[row + x] = sampleBilinear(src, w, h, fx, fy);
            }
        }
    }

    /**
     * 全分辨率区域重采样：位移场是工作分辨率算的，这里按坐标比例映射到全分辨率。
     *
     * @param src    源像素（整图区域 [srcX0,srcX0+srcW) × [srcY0,srcY0+srcH)，stride=srcW）
     * @param dst    输出像素（outW × outH，stride=outW）
     * @param outX0  输出区域在全图中的左上角
     */
    public static void warpRegion(int[] src, int srcW, int srcH, int srcX0, int srcY0,
                                  int[] dst, int outW, int outH, int outX0, int outY0,
                                  int workW, int workH, int fullW, int fullH, Field f) {
        if (src == null || f == null || dst == null) return;
        final int bx0 = f.bx0, by0 = f.by0, bx1 = f.bx1, by1 = f.by1, bw = f.bw;
        final short[] fdx = f.dx, fdy = f.dy;
        final float sx = (float) fullW / Math.max(1, workW);
        final float sy = (float) fullH / Math.max(1, workH);
        for (int r = 0; r < outH; r++) {
            int oy = outY0 + r;
            int gy = (int) ((long) oy * workH / Math.max(1, fullH));
            if (gy >= workH) gy = workH - 1;
            int fRow = (gy >= by0 && gy <= by1) ? (gy - by0) * bw : -1;
            int dstRow = r * outW;
            for (int c = 0; c < outW; c++) {
                int ox = outX0 + c;
                int dqx = 0, dqy = 0;
                if (fRow >= 0) {
                    int gx = (int) ((long) ox * workW / Math.max(1, fullW));
                    if (gx >= workW) gx = workW - 1;
                    if (gx >= bx0 && gx <= bx1) {
                        int idx = fRow + (gx - bx0);
                        dqx = fdx[idx];
                        dqy = fdy[idx];
                    }
                }
                if (dqx == 0 && dqy == 0) {
                    int px = ox - srcX0, py = oy - srcY0;
                    if (px < 0) px = 0; else if (px >= srcW) px = srcW - 1;
                    if (py < 0) py = 0; else if (py >= srcH) py = srcH - 1;
                    dst[dstRow + c] = src[py * srcW + px];
                    continue;
                }
                float fx = ox - dqx * 0.0625f * sx - srcX0;
                float fy = oy - dqy * 0.0625f * sy - srcY0;
                dst[dstRow + c] = sampleBilinear(src, srcW, srcH, fx, fy);
            }
        }
    }

    /** 双线性采样（坐标超界夹到边缘） */
    private static int sampleBilinear(int[] p, int w, int h, float fx, float fy) {
        int x0 = (int) Math.floor(fx), y0 = (int) Math.floor(fy);
        float ax = fx - x0, ay = fy - y0;
        if (x0 < 0) { x0 = 0; ax = 0f; }
        if (y0 < 0) { y0 = 0; ay = 0f; }
        if (x0 > w - 1) { x0 = w - 1; ax = 0f; }
        if (y0 > h - 1) { y0 = h - 1; ay = 0f; }
        int x1 = x0 + 1; if (x1 > w - 1) x1 = w - 1;
        int y1 = y0 + 1; if (y1 > h - 1) y1 = h - 1;
        int p00 = p[y0 * w + x0], p10 = p[y0 * w + x1];
        int p01 = p[y1 * w + x0], p11 = p[y1 * w + x1];
        int r00 = (p00 >> 16) & 0xFF, g00 = (p00 >> 8) & 0xFF, b00 = p00 & 0xFF;
        int r10 = (p10 >> 16) & 0xFF, g10 = (p10 >> 8) & 0xFF, b10 = p10 & 0xFF;
        int r01 = (p01 >> 16) & 0xFF, g01 = (p01 >> 8) & 0xFF, b01 = p01 & 0xFF;
        int r11 = (p11 >> 16) & 0xFF, g11 = (p11 >> 8) & 0xFF, b11 = p11 & 0xFF;
        int wr00 = Math.round((1f - ax) * (1f - ay) * 256f);
        int wr10 = Math.round(ax * (1f - ay) * 256f);
        int wr01 = Math.round((1f - ax) * ay * 256f);
        int wr11 = Math.round(ax * ay * 256f);
        int rr = (r00 * wr00 + r10 * wr10 + r01 * wr01 + r11 * wr11) >> 8;
        int gg = (g00 * wr00 + g10 * wr10 + g01 * wr01 + g11 * wr11) >> 8;
        int bb = (b00 * wr00 + b10 * wr10 + b01 * wr01 + b11 * wr11) >> 8;
        if (rr > 255) rr = 255; else if (rr < 0) rr = 0;
        if (gg > 255) gg = 255; else if (gg < 0) gg = 0;
        if (bb > 255) bb = 255; else if (bb < 0) bb = 0;
        return 0xFF000000 | (rr << 16) | (gg << 8) | bb;
    }

    static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
