package com.fish.lumixhdr;

/**
 * RTMPose（mmpose simcc，256x192 输入）关键点解码 —— 纯 Java，无 android 依赖，PC 可自测。
 *
 * 为什么最终选 RTMPose 而不是 BlazePose：见 BODY_SHAPE_INTEGRATION.md 第九节。
 * 一句话：BlazePose 的 .task 用 tflite2onnx 0.4.1 转不出来（PAD / DENSIFY 算子不支持），
 * 而本工程是「只加 assets 数据 + 反射调用宿主 ORT」，RTMPose 有原生 ONNX 导出，零新增依赖。
 *
 * 模型 I/O（已实测）：
 *   输入  input      [1, 3, 256, 192] float32，**BGR**，按 (v - mean) / std 归一化
 *         mean = (123.675, 116.28, 103.53)  std = (58.395, 57.12, 57.375)
 *   输出  simcc_x    [1, 17, 384]   （384 = 2 x 192）
 *         simcc_y    [1, 17, 512]   （512 = 2 x 256）
 *   解码：第 k 个关键点 x = argmax(simcc_x[k]) / 2.0，y = argmax(simcc_y[k]) / 2.0（单位：输入图 192x256）
 *
 * COCO 17 点顺序：
 *   0 鼻 1/2 眼 3/4 耳 5 左肩 6 右肩 7 左肘 8 右肘 9 左腕 10 右腕
 *   11 左髋 12 右髋 13 左膝 14 右膝 15 左踝 16 右踝
 */
public final class RtmPoseDecode {

    public static final int NP = 17;
    public static final int IN_W = 192;
    public static final int IN_H = 256;

    /** 归一化常数（BGR） */
    public static final float[] MEAN = {123.675f, 116.28f, 103.53f};
    public static final float[] STD = {58.395f, 57.12f, 57.375f};

    /** 解码结果：图像像素坐标 + 置信度（simcc 峰值） */
    public static final class Pose {
        public float[] x = new float[NP];
        public float[] y = new float[NP];
        public float[] score = new float[NP];
        public float roiX, roiY, roiW, roiH;
        public int imgW, imgH;
    }

    private RtmPoseDecode() { }

    /**
     * 由「人物 bbox」算模型 ROI：按 192:256 的宽高比扩张（与训练一致），并夹在图像内。
     *
     * @param padK bbox 外扩系数（推荐 1.25）
     * @return {x0, y0, w, h}；非法返回 null
     */
    public static float[] roiFromBBox(float bx0, float by0, float bx1, float by1,
                                      int imgW, int imgH, float padK) {
        float bw = bx1 - bx0, bh = by1 - by0;
        if (bw < 16 || bh < 16) return null;
        float cx = (bx0 + bx1) * 0.5f, cy = (by0 + by1) * 0.5f;
        float wantAspect = IN_W / (float) IN_H;          // 0.75
        float w = bw * padK, h = bh * padK;
        if (w / h > wantAspect) h = w / wantAspect; else w = h * wantAspect;
        float x0 = cx - w * 0.5f, y0 = cy - h * 0.5f;
        // 夹进图像：整体平移而不是裁掉（保持宽高比）
        if (x0 < 0) x0 = 0;
        if (y0 < 0) y0 = 0;
        if (x0 + w > imgW) x0 = Math.max(0, imgW - w);
        if (y0 + h > imgH) y0 = Math.max(0, imgH - h);
        return new float[]{x0, y0, w, h};
    }

    /**
     * simcc 解码。
     *
     * @param sx     simcc_x 展平（长度 17*384）
     * @param sy     simcc_y 展平（长度 17*512）
     * @param roiX,roiY,roiW,roiH  roiFromBBox 的结果
     * @return null = 长度不对
     */
    public static Pose decode(float[] sx, float[] sy, float roiX, float roiY,
                              float roiW, float roiH, int imgW, int imgH) {
        if (sx == null || sy == null) return null;
        final int wx = 2 * IN_W, wy = 2 * IN_H;
        if (sx.length < NP * wx || sy.length < NP * wy) return null;
        Pose p = new Pose();
        p.roiX = roiX; p.roiY = roiY; p.roiW = roiW; p.roiH = roiH;
        p.imgW = imgW; p.imgH = imgH;
        final float kx = IN_W / (float) wx;     // 0.5
        final float ky = IN_H / (float) wy;     // 0.5
        for (int k = 0; k < NP; k++) {
            int bx = k * wx, by = k * wy;
            int ax = 0, ay = 0;
            float mx = sx[bx], my = sy[by];
            for (int i = 1; i < wx; i++) {
                float v = sx[bx + i];
                if (v > mx) { mx = v; ax = i; }
            }
            for (int i = 1; i < wy; i++) {
                float v = sy[by + i];
                if (v > my) { my = v; ay = i; }
            }
            // 输入图坐标 → 图像坐标
            float ix = ax * kx, iy = ay * ky;
            p.x[k] = clamp(roiX + ix * roiW / IN_W, 0f, imgW - 1f);
            p.y[k] = clamp(roiY + iy * roiH / IN_H, 0f, imgH - 1f);
            // simcc 峰值不在 [0,1]，用软归一化给一个可比量（argmax 越尖越可信）
            p.score[k] = (float) (1.0 - 1.0 / (1.0 + Math.max(0f, Math.min(mx, my))));
        }
        return p;
    }

    /** 转 BodyShape 需要的几何（可选缩放：图像像素 → 工作分辨率像素） */
    public static BodyShape.Geom toGeom(Pose p, float scale) {
        if (p == null) return null;
        BodyShape.Geom g = new BodyShape.Geom();
        g.lsx = p.x[5] * scale;  g.lsy = p.y[5] * scale;
        g.rsx = p.x[6] * scale;  g.rsy = p.y[6] * scale;
        g.lex = p.x[7] * scale;  g.ley = p.y[7] * scale;
        g.rex = p.x[8] * scale;  g.rey = p.y[8] * scale;
        g.lwx = p.x[9] * scale;  g.lwy = p.y[9] * scale;
        g.rwx = p.x[10] * scale; g.rwy = p.y[10] * scale;
        g.lhx = p.x[11] * scale; g.lhy = p.y[11] * scale;
        g.rhx = p.x[12] * scale; g.rhy = p.y[12] * scale;
        g.lkx = p.x[13] * scale; g.lky = p.y[13] * scale;
        g.rkx = p.x[14] * scale; g.rky = p.y[14] * scale;
        g.lax = p.x[15] * scale; g.lay = p.y[15] * scale;
        g.rax = p.x[16] * scale; g.ray = p.y[16] * scale;
        // 腿可用：踝点落在画面内且不低于髋（COCO 没有脚点，用可见度兜底）
        float yBot = p.imgH * 0.985f;
        g.legOK = p.y[15] < yBot && p.y[16] < yBot
                && p.y[15] > p.y[11] && p.y[16] > p.y[12];
        return g;
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
