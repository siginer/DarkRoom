package com.fish.lumixhdr;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.media.FaceDetector;
import android.util.Log;

/**
 * 只依赖系统 android.media.FaceDetector 的人脸定位（人像美化页用）。
 *
 * FaceDetector 只给「双眼中点 + 眼距 + 姿态角」，没有脸框也没有五官点；
 * 这里按人像比例反推（与 PortraitDetect 同一口径）：
 *   脸宽 fw = 2.35 × 眼距；眼睛→下巴高 fh = 1.80 × 眼距（YuNet 实测 2.44×ed / 2.91×ed 折回来）
 *
 * 检测策略：把图缩到 ≤1024 长边（FaceDetector 必须 RGB_565），先在 0° 试；
 * 不行再试 ±18° / ±36°（照片里的头经常是歪的，FaceDetector 对滚转很敏感，
 * 转正再检能明显提高检出率）。检到后把几何按旋转/缩放反算回原位图坐标。
 *
 * 不参与「合成」流程（合成页已不再做人像），只服务于独立的「人像美化」页。
 */
public final class FaceFind {

    /** 检测缩图长边（FaceDetector 内部对分辨率敏感，1024 稳定） */
    private static final int DET_SIDE = 1024;
    /** 依次尝试的旋转角（度）：0 先试，歪头再转正 */
    private static final float[] ANGLES = {0f, -18f, 18f, -36f, 36f};

    /** 检测结果（geom 为 null = 没检出） */
    public static final class Found {
        public SlimFit.Geom geom;
        public int faces;
        /** 实际用的检测器：yunet / facedetector */
        public String kind = "";
        public String log = "";
    }

    private FaceFind() { }

    /**
     * 检测人脸：优先 Lab 自带的 ONNX Runtime + YuNet（检出率稳定），
     * 加载失败/异常时回落到 android.media.FaceDetector，并在日志里区分来源。
     */
    public static Found find(Bitmap src, Context ctx) {
        if (src == null) {
            Found out = new Found();
            out.log = "没有可检测的图像";
            return out;
        }
        if (ctx != null) {
            try {
                java.util.List<YuNet.Det> all = YuNet.detectAll(ctx, src);
                if (all != null && !all.isEmpty()) {
                    // 只美化主角：按面积降序取第一张，同面积取更靠画面中心的
                    final float imgCx = src.getWidth() * 0.5f, imgCy = src.getHeight() * 0.5f;
                    YuNet.Det main = all.get(0);
                    for (YuNet.Det d : all) {
                        float am = main.w * main.h, ad = d.w * d.h;
                        if (ad > am * 1.02f) { main = d; continue; }
                        if (Math.abs(ad - am) <= am * 0.02f) {
                            float dm = (main.x + main.w * 0.5f - imgCx) * (main.x + main.w * 0.5f - imgCx)
                                    + (main.y + main.h * 0.5f - imgCy) * (main.y + main.h * 0.5f - imgCy);
                            float dd = (d.x + d.w * 0.5f - imgCx) * (d.x + d.w * 0.5f - imgCx)
                                    + (d.y + d.h * 0.5f - imgCy) * (d.y + d.h * 0.5f - imgCy);
                            if (dd < dm) main = d;
                        }
                    }
                    // 主角闸门：面积 ≥ 全图 0.5%、宽高比 0.6~1.1
                    float areaPct = (main.w * main.h) / ((float) src.getWidth() * src.getHeight());
                    float ar = main.w / Math.max(1f, main.h);
                    int others = 0;
                    for (YuNet.Det d : all) {
                        if (d == main) continue;
                        if (d.w * d.h >= main.w * main.h * 0.35f) others++;   // ≥35% 主脸才算是「另一张脸」
                    }
                    Found out = new Found();
                    out.faces = all.size();
                    out.kind = "yunet";
                    // v18.1：按用户要求 —— 【不做面积过滤】。
                    // 全身照的脸只占画面 0.2%~0.5%，但那就是这张照片唯一的主角，必须处理。
                    // 这里只挡「明显不是脸」的误检（<0.02% 面积、极度畸形比例），
                    // 主体选择已经由上面的「面积降序 + 同面积取靠中心」保证了。
                    // v64：统一「够不够做人像美化」的判定（之前这里放得太松，
                    // 风景照/纹理也会被当成脸 → 自动美化会去美化风景，
                    // 而手动保存时引擎又判没有脸，前后矛盾）。
                    if (!usableFace(main.score, areaPct, ar, true)) {
                        out.geom = null;
                        out.log = "没有识别到可用的人脸（面积 " + Math.round(areaPct * 1000) / 10f
                                + "%、宽高比 " + Math.round(ar * 100) / 100f
                                + "、置信 " + fmt(main.score) + "）";
                        return out;
                    }
                    // 优先：ONNX 478 点（真实下颌线/脸颊/眼轮廓）；失败自动回落 YuNet 框+5点
                    SlimFit.Geom gl = geomFromLandmarks(ctx, src, main);
                    if (gl != null) {
                        out.geom = gl;
                        out.log = "关键点来源=ONNX478 · 478 点 · 置信 " + fmt(main.score)
                                + " · 面积 " + Math.round(areaPct * 1000) / 10f + "%"
                                + " · 脸宽 " + Math.round(gl.fw) + "px 眼距 " + Math.round(gl.ed) + "px"
                                + (others > 0 ? " · 忽略其他 " + others + " 张脸" : "");
                        return out;
                    }
                    out.geom = geomFromYuNet(main);
                    out.kind = "yunet5";
                    out.log = "关键点来源=YuNet5（ONNX478 不可用/失败）· 置信 " + fmt(main.score)
                            + " · 面积 " + Math.round(areaPct * 1000) / 10f + "%"
                            + (others > 0 ? " · 忽略其他 " + others + " 张脸" : "");
                    return out;
                }
            } catch (Throwable ignored) { }
        }
        Found f = findFaceDetector(src);
        f.kind = "facedetector";
        if (f.geom != null) {
            f.log = "FaceDetector 人脸 · 眼距 " + Math.round(f.geom.ed) + "px";
            f.geom.source = "facedetector";
        } else {
            f.log = "未检测到人脸（YuNet " + (ctx == null ? "未启用" : "失败")
                    + " · FaceDetector 亦未检出）";
        }
        return f;
    }

    /** 只走系统 FaceDetector（老路径，留作回落/对照） */
    public static Found find(Bitmap src) {
        return find(src, null);
    }

    private static Found findFaceDetector(Bitmap src) {
        Found out = new Found();
        if (src == null) { out.log = "没有可检测的图像"; return out; }
        final int w = src.getWidth(), h = src.getHeight();
        if (w < 32 || h < 32) { out.log = "图像太小（" + w + "x" + h + "）"; return out; }

        float k = 1f;
        if (Math.max(w, h) > DET_SIDE) k = (float) DET_SIDE / Math.max(w, h);
        int dw = Math.max(64, Math.round(w * k));
        int dh = Math.max(64, Math.round(h * k));
        if ((dw & 1) == 1) dw++;
        if ((dh & 1) == 1) dh++;

        Bitmap base = null;
        try {
            base = Bitmap.createScaledBitmap(src, dw, dh, true);
            final boolean baseIsSrc = (base == src);
            try {
                for (int ai = 0; ai < ANGLES.length; ai++) {
                    float ang = ANGLES[ai];
                    Bitmap rot = base;
                    boolean rotCreated = false;
                    try {
                        if (ang != 0f) {
                            Matrix m = new Matrix();
                            m.postRotate(ang);
                            rot = Bitmap.createBitmap(base, 0, 0, dw, dh, m, true);
                            rotCreated = (rot != null && rot != base);
                        }
                        Bitmap det565 = rot.copy(Bitmap.Config.RGB_565, false);
                        if (det565 == null) continue;
                        FaceDetector fd = null;
                        FaceDetector.Face[] faces = null;
                        int found = 0;
                        try {
                            faces = new FaceDetector.Face[4];
                            fd = new FaceDetector(det565.getWidth(), det565.getHeight(), faces.length);
                            found = fd.findFaces(det565, faces);
                        } catch (Throwable t) {
                            continue;
                        } finally {
                            try { det565.recycle(); } catch (Throwable ignored) { }
                        }
                        if (found <= 0) continue;

                        // 取眼距最大（= 最大脸）的一张
                        FaceDetector.Face best = null;
                        float bestEyes = -1f;
                        for (int i = 0; i < found && i < faces.length; i++) {
                            FaceDetector.Face f = faces[i];
                            if (f == null) continue;
                            if (f.confidence() < 0.2f) continue;
                            float e = f.eyesDistance();
                            if (e > bestEyes) { bestEyes = e; best = f; }
                        }
                        if (best == null) continue;

                        PointF mid = new PointF();
                        best.getMidPoint(mid);
                        float pose = 0f;
                        try { pose = best.pose(2); } catch (Throwable ignored) { }
                        // FaceDetector.pose() 的实现是角度制还是弧度制在不同 ROM 上不一致：
                        // |值| > 1.7 当角度制（1.7rad ≈ 97° 已经不可能），否则当弧度制
                        if (Math.abs(pose) > 1.7f) pose = (float) Math.toRadians(pose);
                        if (Math.abs(pose) > 1.2f) pose = 0f;   // 仍然离谱 → 当正脸

                        // 旋转图上的几何 → 反算回 base 坐标
                        final float rad = (float) Math.toRadians(-ang);
                        final float ca = (float) Math.cos(rad), sa = (float) Math.sin(rad);
                        final float cx = dw * 0.5f, cy = dh * 0.5f;
                        float mx = mid.x - cx, my = mid.y - cy;
                        float bx = cx + (mx * ca - my * sa);
                        float by = cy + (mx * sa + my * ca);
                        float ux = (float) Math.cos(pose), uy = (float) Math.sin(pose);
                        float ubx = ux * ca - uy * sa;
                        float uby = ux * sa + uy * ca;
                        float ulen = (float) Math.sqrt(ubx * ubx + uby * uby);
                        if (ulen < 1e-4f) { ubx = 1f; uby = 0f; ulen = 1f; }
                        ubx /= ulen; uby /= ulen;

                        // 缩回原图坐标（宽高比一致，sx≈sy）
                        float sx = (float) w / dw, sy = (float) h / dh;
                        float big = Math.max(sx, sy);
                        SlimFit.Geom g = new SlimFit.Geom();
                        g.cx = bx * sx;
                        g.cy = by * sy;
                        g.ed = bestEyes * ((sx + sy) * 0.5f);
                        g.ux = ubx;
                        g.uy = uby;
                        g.vx = -uby;
                        g.vy = ubx;
                        if (g.vy < 0f) { g.vx = -g.vx; g.vy = -g.vy; }   // v 永远朝下（照片正立）
                        g.fw = 2.35f * g.ed;
                        g.fh = 1.80f * g.ed;
                        // 检测框（几何合理性闸门用；FaceDetector 无框 → 按 YuNet 比例反推）
                        g.bw = 2.35f * g.ed;
                        g.bh = 2.91f * g.ed;
                        g.bx = g.cx - g.bw * 0.5f;
                        g.by = g.cy - 0.40f * g.bh;
                        g.source = "facedetector";
                        g.ex1 = g.cx - 0.5f * g.ed * g.ux;
                        g.ey1 = g.cy - 0.5f * g.ed * g.uy;
                        g.ex2 = g.cx + 0.5f * g.ed * g.ux;
                        g.ey2 = g.cy + 0.5f * g.ed * g.uy;
                        if (g.fw < 24f) continue;

                        out.geom = g;
                        out.faces = 1;
                        out.log = "检测到人脸（试转角 " + Math.round(ang) + "° · " + g.info() + "）";
                        return out;
                    } finally {
                        if (rotCreated && rot != null) {
                            try { rot.recycle(); } catch (Throwable ignored) { }
                        }
                    }
                }
            } finally {
                if (base != null && !baseIsSrc) {
                    try { base.recycle(); } catch (Throwable ignored) { }
                }
            }
        } catch (Throwable t) {
            out.log = "人脸检测失败（" + t + "）";
            return out;
        }
        out.log = "未检测到人脸（已尝试 0/±18/±36°）";
        return out;
    }

    // ------------------------------------------------------------------

    /**
     * ONNX 478 点 → 统一人脸几何（框沿用 YuNet，五官/轮廓全部来自 478 点）。
     * 失败返回 null，调用方回落 geomFromYuNet。
     */
    private static SlimFit.Geom geomFromLandmarks(Context ctx, Bitmap src, YuNet.Det d) {
        long t0 = System.currentTimeMillis();
        FaceLand.Res r = FaceLand.detect(ctx, src, d);
        if (r == null || r.pts == null || r.pts.length < 956) return null;
        final float[] lm = r.pts;
        float lx = 0, ly = 0, rx = 0, ry = 0;
        int[] el = SlimFit.LM_EYE_L, er = SlimFit.LM_EYE_R;
        for (int i = 0; i < el.length; i++) { lx += lm[el[i] * 2]; ly += lm[el[i] * 2 + 1]; }
        for (int i = 0; i < er.length; i++) { rx += lm[er[i] * 2]; ry += lm[er[i] * 2 + 1]; }
        lx /= el.length; ly /= el.length; rx /= er.length; ry /= er.length;
        float ex = rx - lx, ey = ry - ly;
        float ed = (float) Math.sqrt(ex * ex + ey * ey);
        if (ed < 4f) return null;
        SlimFit.Geom g = new SlimFit.Geom();
        g.lm = lm;
        g.ed = ed;
        g.ux = ex / ed;
        g.uy = ey / ed;
        g.cx = (lx + rx) * 0.5f;
        g.cy = (ly + ry) * 0.5f;
        g.vx = -g.uy;
        g.vy = g.ux;
        if (g.vy < 0f) { g.vx = -g.vx; g.vy = -g.vy; }   // v 永远朝下
        g.ex1 = lx; g.ey1 = ly; g.ex2 = rx; g.ey2 = ry;
        // 脸宽 = 两颧骨点距离；眼睛→下巴高 = 下巴点沿 v 的投影
        float dx = lm[SlimFit.LM_CHEEK_R * 2] - lm[SlimFit.LM_CHEEK_L * 2];
        float dy = lm[SlimFit.LM_CHEEK_R * 2 + 1] - lm[SlimFit.LM_CHEEK_L * 2 + 1];
        g.fw = Math.max(24f, (float) Math.sqrt(dx * dx + dy * dy));
        float cxp = lm[SlimFit.LM_CHIN * 2] - g.cx, cyp = lm[SlimFit.LM_CHIN * 2 + 1] - g.cy;
        g.fh = Math.max(16f, cxp * g.vx + cyp * g.vy);
        g.bx = d.x; g.by = d.y; g.bw = d.w; g.bh = d.h;
        g.kps = new float[]{lx, ly, rx, ry,
                lm[SlimFit.LM_NOSE * 2], lm[SlimFit.LM_NOSE * 2 + 1],
                lm[SlimFit.LM_MOUTH_R * 2], lm[SlimFit.LM_MOUTH_R * 2 + 1],
                lm[SlimFit.LM_MOUTH_L * 2], lm[SlimFit.LM_MOUTH_L * 2 + 1]};
        g.source = "onnx478";
        Log.d("LumixFaceLand", "478 点几何：眼距 " + Math.round(ed) + "px 脸宽 " + Math.round(g.fw)
                + "px 眼→下巴 " + Math.round(g.fh) + "px · 478 推理 " + r.ms + "ms 总计 "
                + (System.currentTimeMillis() - t0) + "ms");
        return g;
    }

    /** YuNet 输出 → 统一的人脸几何（框 + 双眼 + 5 关键点） */
    private static SlimFit.Geom geomFromYuNet(YuNet.Det d) {
        SlimFit.Geom g = new SlimFit.Geom();
        float ex = d.kps[2] - d.kps[0];
        float ey = d.kps[3] - d.kps[1];
        float ed = (float) Math.sqrt(ex * ex + ey * ey);
        if (ed < 4f) ed = Math.max(4f, d.w * 0.4f);
        g.ed = ed;
        g.ux = ex / ed;
        g.uy = ey / ed;
        g.cx = (d.kps[0] + d.kps[2]) * 0.5f;
        g.cy = (d.kps[1] + d.kps[3]) * 0.5f;
        g.vx = -g.uy;
        g.vy = g.ux;
        if (g.vy < 0f) { g.vx = -g.vx; g.vy = -g.vy; }   // v 永远朝下
        g.ex1 = d.kps[0];
        g.ey1 = d.kps[1];
        g.ex2 = d.kps[2];
        g.ey2 = d.kps[3];
        // 脸宽用 YuNet 框宽（≈2.4×眼距）；fh = 0.62×框高 = 眼睛→下巴（PC 实测比例）
        g.fw = Math.max(24f, d.w);
        g.fh = Math.max(16f, d.h * 0.62f);
        g.bx = d.x;
        g.by = d.y;
        g.bw = d.w;
        g.bh = d.h;
        g.kps = new float[]{d.kps[0], d.kps[1], d.kps[2], d.kps[3],
                d.kps[4], d.kps[5], d.kps[6], d.kps[7], d.kps[8], d.kps[9]};
        g.source = "yunet";
        return g;
    }

    /**
     * v64：一张「脸」够不够格做人像美化。
     *   · 置信度：真人脸通常 0.85+，纹理/风景误检多在 0.5~0.7
     *   · 面积：全身照主角脸约 0.2%~0.5%，所以下限取 0.15%，不误伤全身照
     *   · 宽高比：正脸 0.6~1.4
     *   · 有 478 点（说明五官结构成立）可以放宽置信度，只有 5 点时要求更高
     */
    public static boolean usableFace(float score, float areaPct, float ar, boolean has478) {
        if (areaPct < 0.0015f || areaPct > 0.75f) return false;
        if (ar < 0.60f || ar > 1.40f) return false;
        return has478 ? score >= 0.60f : score >= 0.85f;
    }

    private static String fmt(float v) {
        return String.valueOf(Math.round(v * 100f) / 100f);
    }
}
