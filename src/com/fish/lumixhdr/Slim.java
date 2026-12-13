package com.fish.lumixhdr;

/**
 * 瘦脸（liquify 式局部缩放）：工作分辨率算位移场 → 全分辨率条带反向采样。
 *
 * 为什么这么分：
 *   · 位移场只在「双眼中点 + 脸轴（u=眼向, v=垂直线指向下巴）」的几何上算，
 *     与像素无关，所以在 1600 长边工作分辨率算一次就够（1600x1067 ≈ 1.7MP）；
 *   · 全分辨率（24MP）只在条带里按反向采样取源像素，不整图做浮点场；
 *   · 场上限 ±5% 脸宽、超出的截断，保证不会把脸拉变形。
 *
 * 方向（上一版踩过的坑，必须按这个符号）：
 *   控制点向内收（dst 比 src 更靠脸中线），反向采样 = 输出像素取 src(x - dx, y - dy)。
 *   写成 x + dx 会把脸拉宽 —— 这里用注释 + 桌面自测双向钉死。
 *
 * 本类不 import 任何 android 类，PC 上可直接编译跑数值自测
 * （tools/slim_selftest/SlimSelfTest.java）。Bitmap 的条带搬运在 SlimWarp。
 */
public final class Slim {

    private Slim() { }

    /** 三档预设（与 HdrPage 的胶囊一一对应） */
    public static final String[] PRESET_NAMES = {"自然", "精致", "小脸"};
    public static final int PRESET_COUNT = 3;

    /** 脸颊横向内收量，单位 = fw / 1000（自然 0.030 / 精致 0.050 / 小脸 0.075） */
    static final int[] K_CHEEK = {30, 50, 75};
    /** 下颌横向内收量，单位 = fw / 1000（0.030 / 0.050 / 0.075） */
    static final int[] K_JAW   = {30, 50, 75};
    /** 下巴上提量，单位 = fh / 1000（0.006 / 0.010 / 0.016） */
    static final int[] K_CHIN  = {6, 10, 16};

    /** 高斯权重半径 = RAD × fw（任务书 0.34） */
    static final float RAD = 0.34f;
    /** 位移逐像素截断 = LIMIT × fw（任务书 5%） */
    static final float LIMIT = 0.05f;

    /**
     * 控制点位置（相对「双眼中点 M」，沿脸轴 u / v，单位：fd = 一个眼距 IPD）。
     *
     * 为什么用「眼距 + 双眼中点」而不是检测器给的脸框坐标：
     *   android.media.FaceDetector 只给 getMidPoint()（双眼中点）和 eyesDistance()，
     *   脸框（PortraitDetect 里 2.35×眼距 宽、3.35×眼距 高）是按人像比例反推的，
     *   比 PC 实验里 YuNet 那种「内脸小框」大约 2.6 倍高；直接套 PC 的 fh 归一化值
     *   会把控制点落到脖子/胸口。这里把同一批解剖位置用眼距归一化重写：
     *   脸颊 3 层（眼高 / 眼下 0.55 眼距 / 眼下 1.05 眼距）、下颌 3 层、
     *   下巴（眼下 1.50 眼距），横向半宽 0.50fw/0.46fw/0.38fw/0.22fw/0.10fw，
     *   与任务书的 0.50/0.50/0.46/0.38/0.22/0.10 完全一致（fw = 2.35×眼距，横向不用换算）。
     */
    static final float[] CHEEK_A = {0.50f, 0.50f, 0.46f};
    static final float[] CHEEK_T = {0.00f, 0.55f, 1.05f};
    static final float[] JAW_A   = {0.38f, 0.22f, 0.10f};
    static final float[] JAW_T   = {1.20f, 1.35f, 1.45f};
    static final float CHIN_T    = 1.50f;
    /** 固定点：鼻子（双眼中点下方 0.50 眼距）、两嘴角（±0.16fw / 下方 0.78 眼距） */
    static final float NOSE_T    = 0.50f;
    static final float MOUTH_A   = 0.16f;
    static final float MOUTH_T   = 0.78f;
    /** fw 与眼距的换算（PortraitDetect 用 2.35×眼距 当脸宽） */
    static final float FW_PER_IPD = 2.35f;

    /** 位移场（工作分辨率；只存支撑域） */
    public static final class Field {
        public int workW, workH;
        /** Q4 定点像素位移（值/16 = 像素）：输出像素取 src(x-dx, y-dy) */
        public short[] dx, dy;
        public int bw, bh;
        public int bx0, by0, bx1, by1;
        /** 支撑域内最大 |位移|（像素，向上取整） */
        public int maxAbs;
        public int preset;
        /** 写进日志的一句话 */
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

    /**
     * 由人脸几何构建位移场（工作分辨率）。
     *
     * @param w,h     工作分辨率宽高
     * @param cx,cy   双眼中点（工作分辨率像素）
     * @param fw,fh   人脸框宽高（工作分辨率像素；fw≈2.35×眼距）
     * @param ux,uy   脸横轴单位向量（左眼→右眼，已从 pose 反推）
     * @param ex1,ey1 左眼像素坐标；ex2,ey2 右眼像素坐标（固定点用）
     * @param preset  0 自然 / 1 精致 / 2 小脸；越界夹到 [0,2]
     */
    public static Field build(int w, int h, float cx, float cy, float fw, float fh,
                              float ux, float uy,
                              float ex1, float ey1, float ex2, float ey2,
                              int preset) {
        if (w <= 8 || h <= 8 || fw < 8f) return null;
        if (preset < 0) preset = 0;
        if (preset >= PRESET_COUNT) preset = PRESET_COUNT - 1;
        final int kCheek = K_CHEEK[preset], kJaw = K_JAW[preset], kChin = K_CHIN[preset];

        // v = 垂直于 u、指向下巴（解剖学下方）。u≈(1,0) 时 v≈(0,1)。
        final float vx = -uy, vy = ux;
        final float fd = fw / FW_PER_IPD;             // 一个眼距（像素）
        final float rad = RAD * fw;
        final float lim = LIMIT * fw;
        final float kc = kCheek * fw / 1000f;         // 脸颊内收像素
        final float kj = kJaw * fw / 1000f;           // 下颌内收像素
        final float kch = kChin * fh / 1000f;         // 下巴上提像素
        final float lift = 0.02f * fh;                // 下颌同时上提 0.02fh

        // ---- 控制点（src → dst）：脸颊 6 / 下颌 6 / 下巴 1 / 固定点 5 ----
        int n = 6 + 6 + 1 + 5;
        float[] sx = new float[n], sy = new float[n], dxp = new float[n], dyp = new float[n];
        int k = 0;
        for (int i = 0; i < CHEEK_A.length; i++) {
            for (int sg = -1; sg <= 1; sg += 2) {
                float a = sg * CHEEK_A[i] * fw;
                float t = CHEEK_T[i] * fd;
                sx[k] = cx + ux * a + vx * t;
                sy[k] = cy + uy * a + vy * t;
                dxp[k] = -sg * kc * ux;               // 沿 u 向脸中线收
                dyp[k] = -sg * kc * uy;
                k++;
            }
        }
        for (int i = 0; i < JAW_A.length; i++) {
            for (int sg = -1; sg <= 1; sg += 2) {
                float a = sg * JAW_A[i] * fw;
                float t = JAW_T[i] * fd;
                sx[k] = cx + ux * a + vx * t;
                sy[k] = cy + uy * a + vy * t;
                dxp[k] = -sg * kj * ux - lift * vx;    // 内收 + 沿 v 上提（-v）
                dyp[k] = -sg * kj * uy - lift * vy;
                k++;
            }
        }
        // 下巴：沿 v 上提 k_chin×fh
        sx[k] = cx + vx * (CHIN_T * fd);
        sy[k] = cy + vy * (CHIN_T * fd);
        dxp[k] = -kch * vx;
        dyp[k] = -kch * vy;
        k++;
        // 固定点：两眼（真实坐标，不动）
        sx[k] = ex1; sy[k] = ey1; dxp[k] = 0f; dyp[k] = 0f; k++;
        sx[k] = ex2; sy[k] = ey2; dxp[k] = 0f; dyp[k] = 0f; k++;
        // 固定点：鼻 / 两嘴角（框推算，固定不动）
        sx[k] = cx + vx * (NOSE_T * fd);
        sy[k] = cy + vy * (NOSE_T * fd);
        dxp[k] = 0f; dyp[k] = 0f; k++;
        for (int sg = -1; sg <= 1; sg += 2) {
            float a = sg * MOUTH_A * fw;
            float t = MOUTH_T * fd;
            sx[k] = cx + ux * a + vx * t;
            sy[k] = cy + uy * a + vy * t;
            dxp[k] = 0f; dyp[k] = 0f; k++;
        }

        // ---- 支撑域：所有控制点圆盘的并集，夹到图内 ----
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            if (sx[i] - rad < minX) minX = sx[i] - rad;
            if (sx[i] + rad > maxX) maxX = sx[i] + rad;
            if (sy[i] - rad < minY) minY = sy[i] - rad;
            if (sy[i] + rad > maxY) maxY = sy[i] + rad;
        }
        int bx0 = Math.max(0, (int) Math.floor(minX));
        int by0 = Math.max(0, (int) Math.floor(minY));
        int bx1 = Math.min(w - 1, (int) Math.ceil(maxX));
        int by1 = Math.min(h - 1, (int) Math.ceil(maxY));
        if (bx1 <= bx0 || by1 <= by0) return null;
        int bw = bx1 - bx0 + 1, bh = by1 - by0 + 1;

        float[] ax = new float[bw * bh];
        float[] ay = new float[bw * bh];
        float[] ws = new float[bw * bh];
        final float invRad = 1f / Math.max(1f, rad);
        for (int i = 0; i < n; i++) {
            float p0x = sx[i], p0y = sy[i], ddx = dxp[i], ddy = dyp[i];
            boolean moved = (ddx * ddx + ddy * ddy) > 1e-6f;
            int x0 = Math.max(bx0, (int) Math.floor(p0x - rad));
            int x1 = Math.min(bx1, (int) Math.ceil(p0x + rad));
            int y0 = Math.max(by0, (int) Math.floor(p0y - rad));
            int y1 = Math.min(by1, (int) Math.ceil(p0y + rad));
            for (int y = y0; y <= y1; y++) {
                float dy2 = y - p0y;
                int row = (y - by0) * bw;
                for (int x = x0; x <= x1; x++) {
                    float ddx2 = x - p0x;
                    float dist = (float) Math.sqrt(ddx2 * ddx2 + dy2 * dy2);
                    float q = 1f - dist * invRad;
                    if (q <= 0f) continue;
                    // smoothstep(q) = q²(3-2q)
                    float wgt = q * q * (3f - 2f * q);
                    int idx = row + (x - bx0);
                    ws[idx] += wgt;
                    if (moved) {
                        ax[idx] += wgt * ddx;
                        ay[idx] += wgt * ddy;
                    }
                }
            }
        }

        // ---- 加权归一化 + 截断 ----
        short[] fdx = new short[bw * bh];
        short[] fdy = new short[bw * bh];
        int maxAbs = 0;
        final float q4 = 16f;
        for (int i = 0; i < bw * bh; i++) {
            float s = ws[i];
            if (s < 1e-4f) continue;
            if (s < 1f) s = 1f;                       // 与 PC 版 ws=max(ws,1) 一致
            float dvx = ax[i] / s;
            float dvy = ay[i] / s;
            if (dvx > lim) dvx = lim; else if (dvx < -lim) dvx = -lim;
            if (dvy > lim) dvy = lim; else if (dvy < -lim) dvy = -lim;
            int qx = Math.round(dvx * q4);
            int qy = Math.round(dvy * q4);
            if (qx > 32767) qx = 32767; else if (qx < -32768) qx = -32768;
            if (qy > 32767) qy = 32767; else if (qy < -32768) qy = -32768;
            fdx[i] = (short) qx;
            fdy[i] = (short) qy;
            int axq = Math.abs(qx), ayq = Math.abs(qy);
            int m = axq > ayq ? axq : ayq;
            if (m > maxAbs) maxAbs = m;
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
        f.preset = preset;
        f.info = "瘦脸=" + PRESET_NAMES[preset]
                + " k_cheek=" + kCheek + "/1000 k_jaw=" + kJaw + "/1000 k_chin=" + kChin + "/1000"
                + " · 脸宽 " + (int) fw + "px 眼距 " + (int) fd + "px"
                + " · 支撑 " + bw + "x" + bh + " 最大位移 " + f.maxAbs + "px";
        return f;
    }

    /**
     * 条带反向采样（纯 Java，不做任何 android 调用）。
     *
     * out(outX0+c, outY0+r) = src(outX - dx, outY - dy)，dx/dy 来自工作分辨率位移场，
     * 用最近邻把工作分辨率坐标映射到全分辨率（位移场本身是平滑低频量，不用插值）。
     *
     * @param src     源像素带（ARGB），覆盖 [srcX0, srcX0+srcStride) × [srcY0, srcY0+srcRows)
     * @param dst     输出像素带（ARGB），尺寸 dstW × outRows
     * @param xMap    长度 dstW：每个输出列对应的位移场列号（复用，避免每条带重算）
     */
    public static void warpBand(int[] src, int srcStride, int srcX0, int srcY0, int srcRows,
                                int[] dst, int dstW, int outX0, int outY0, int outRows,
                                int workW, int workH, int fullW, int fullH,
                                Field f, int[] xMap) {
        final int bx0 = f.bx0, by0 = f.by0, bx1 = f.bx1, by1 = f.by1, bw = f.bw;
        final short[] fdx = f.dx, fdy = f.dy;
        final int srcYmax = srcRows - 1, srcXmax = srcStride - 1;
        for (int r = 0; r < outRows; r++) {
            int outY = outY0 + r;
            int gy = (int) ((long) outY * workH / fullH);
            if (gy >= workH) gy = workH - 1;
            int fRow = (gy >= by0 && gy <= by1) ? (gy - by0) * bw : -1;
            int dstRow = r * dstW;
            // 源 y 偏移（带内相对坐标）
            float fyBase = outY - srcY0;
            for (int c = 0; c < dstW; c++) {
                int outX = outX0 + c;
                int dqx = 0, dqy = 0;
                if (fRow >= 0) {
                    int gx = xMap[c];
                    if (gx >= bx0 && gx <= bx1) {
                        int idx = fRow + (gx - bx0);
                        dqx = fdx[idx];
                        dqy = fdy[idx];
                    }
                }
                if (dqx == 0 && dqy == 0) {
                    int px = outX - srcX0;
                    int py = (int) fyBase;
                    if (px < 0) px = 0; else if (px > srcXmax) px = srcXmax;
                    if (py < 0) py = 0; else if (py > srcYmax) py = srcYmax;
                    dst[dstRow + c] = src[py * srcStride + px];
                    continue;
                }
                float fx = outX - dqx * 0.0625f - srcX0;
                float fy = fyBase - dqy * 0.0625f;
                int x0 = (int) fx, y0 = (int) fy;
                if (x0 < 0) { x0 = 0; fx = 0f; }
                if (x0 > srcXmax - 1) { x0 = srcXmax - 1 < 0 ? 0 : srcXmax - 1; fx = x0; }
                if (y0 < 0) { y0 = 0; fy = 0f; }
                if (y0 > srcYmax - 1) { y0 = srcYmax - 1 < 0 ? 0 : srcYmax - 1; fy = y0; }
                int x1 = x0 + 1; if (x1 > srcXmax) x1 = srcXmax;
                int y1 = y0 + 1; if (y1 > srcYmax) y1 = srcYmax;
                float ax = fx - x0, ay = fy - y0;
                int p00 = src[y0 * srcStride + x0];
                int p10 = src[y0 * srcStride + x1];
                int p01 = src[y1 * srcStride + x0];
                int p11 = src[y1 * srcStride + x1];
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
                dst[dstRow + c] = 0xFF000000 | (rr << 16) | (gg << 8) | bb;
            }
        }
    }

    /** 整图反向采样（PC 自测/工作分辨率小图用；设备端走 SlimWarp 的条带版） */
    public static void warpArray(int[] src, int w, int h, Field f, int[] dst) {
        int[] xMap = new int[w];
        for (int x = 0; x < w; x++) xMap[x] = x;
        warpBand(src, w, 0, 0, h, dst, w, 0, 0, h, w, h, w, h, f, xMap);
    }

    /**
     * 验收调试用几何注入（正常使用时文件不存在 = 零影响）。
     *
     * 背景：device 上只有 android.media.FaceDetector 可用，它对「戴眼镜 + 头部 3D 偏转」
     * 的人像会漏检。为了在真机上验证「位移场构建 → 全分辨率条带反向采样」这条链路
     * 以及量化脸宽变化，验收时把这张脸的手工几何写进 /sdcard/fish_hdr_slim_face.txt，
     * 格式（工作分辨率像素，一行空格分隔）：
     *   cx cy fw fh ux uy ex1 ey1 ex2 ey2
     * 生产路径仍然走 FaceDetector，检测不到就跳过、不改图。
     */
    public static float[] loadFaceOverride(int w, int h) {
        try {
            java.io.File f = new java.io.File("/sdcard/fish_hdr_slim_face.txt");
            if (!f.isFile()) return null;
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            String line = br.readLine();
            br.close();
            if (line == null || line.trim().isEmpty()) return null;
            String[] t = line.trim().split("[\\s,]+");
            if (t.length < 10) return null;
            float[] v = new float[10];
            for (int i = 0; i < 10; i++) v[i] = Float.parseFloat(t[i]);
            // 坐标必须在工作分辨率内，否则不用
            if (v[0] < 0 || v[0] > w || v[1] < 0 || v[1] > h) return null;
            if (v[2] < 8 || v[3] < 8) return null;
            return v;
        } catch (Throwable t) {
            return null;
        }
    }

    public static String presetName(int preset) {
        if (preset < 0 || preset >= PRESET_NAMES.length) return "关";
        return PRESET_NAMES[preset];
    }
}
