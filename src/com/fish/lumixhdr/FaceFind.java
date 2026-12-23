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

    /** 单人最多处理的人脸数（避免多人合照时内存/耗时失控） */
    public static final int MAX_FACES = 4;

    /** 检测结果（geom 为主脸；geoms 含全部可用人脸，按面积降序） */
    public static final class Found {
        public SlimFit.Geom geom;
        public final java.util.ArrayList<SlimFit.Geom> geoms = new java.util.ArrayList<>();
        /** 共检出多少张可用人脸（处理前，含因上限/手动选脸没有处理的） */
        public int detected;
        /** 实际参与处理的人脸数 */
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
    public static Found find(Bitmap src, Context ctx) {return find(src,ctx,-1,-1);}

    public static Found find(Bitmap src, Context ctx, float anchorX, float anchorY) {
        if (src == null) {
            Found out = new Found();
            out.log = "没有可检测的图像";
            return out;
        }
        final int sw = src.getWidth(), sh = src.getHeight();
        if (ctx != null) {
            try {
                java.util.List<YuNet.Det> all = detectYuNetAll(ctx, src);
                if (all != null && !all.isEmpty()) {
                    final float imgCx = sw * 0.5f, imgCy = sh * 0.5f;
                    // 先筛掉明显不成立的候选，再从「所有可用候选」里排序；
                    // 旧逻辑先取最大框再判可用，最大框不合格就直接无脸，会漏掉画面里其他有效人脸。
                    java.util.List<YuNet.Det> valid = new java.util.ArrayList<>();
                    YuNet.Det rejected = null;
                    for (YuNet.Det d : all) {
                        if (d == null || d.w <= 1f || d.h <= 1f) continue;
                        float ap = (d.w * d.h) / (sw * (float) sh);
                        float ar = d.w / Math.max(1f, d.h);
                        if (usableFace(d.score, ap, ar, false)) valid.add(d);
                        else if (rejected == null || d.w * d.h > rejected.w * rejected.h) rejected = d;
                    }
                    final int validTotal = valid.size();
                    // 选脸（anchorX/anchorY）现在只决定「编辑哪张脸 / 这张脸的独立设置」……
                    // 检测本身始终返回全部可用人脸，不再因为选了某张脸就把其他人排除掉。
                    if (!valid.isEmpty()) {
                        java.util.Collections.sort(valid, new java.util.Comparator<YuNet.Det>() {
                            @Override public int compare(YuNet.Det a, YuNet.Det b) {
                                float aa = a.w * a.h, ab = b.w * b.h;
                                if (Math.abs(aa - ab) > Math.max(aa, ab) * 0.02f) return Float.compare(ab, aa);
                                float da = (a.x + a.w * 0.5f - imgCx) * (a.x + a.w * 0.5f - imgCx)
                                        + (a.y + a.h * 0.5f - imgCy) * (a.y + a.h * 0.5f - imgCy);
                                float db = (b.x + b.w * 0.5f - imgCx) * (b.x + b.w * 0.5f - imgCx)
                                        + (b.y + b.h * 0.5f - imgCy) * (b.y + b.h * 0.5f - imgCy);
                                return Float.compare(da, db);
                            }
                        });
                        Found out = new Found();
                        out.kind = "yunet";
                        int accepted = 0;
                        YuNet.Det mainDet = null;
                        for (YuNet.Det d : valid) {
                            if (out.geoms.size() >= MAX_FACES) {
                                // 名额已满：仍要过一遍筛除，才能正确统计「共检出多少张」；但不参与处理
                                boolean[] chk = new boolean[1];
                                SlimFit.Geom probe = geomFromLandmarks(ctx, src, d, chk);
                                if (probe == null && chk[0] && skinFraction(src, d) < 0.22f) continue;
                                accepted++;
                                continue;
                            }
                            boolean[] rej = new boolean[1];
                            SlimFit.Geom gl = geomFromLandmarks(ctx, src, d, rej);
                            if (gl == null && rej[0]) {
                                // 478 模型明确判「非人脸」：再用肤色证据复核，避免红花 / 纹理被当成脸
                                float sk = skinFraction(src, d);
                                if (sk < 0.22f) {
                                    Log.d("LumixFaceLand", "丢弃非人脸候选 " + fmt(d.score)
                                            + " @" + Math.round(d.x) + "," + Math.round(d.y)
                                            + " " + Math.round(d.w) + "x" + Math.round(d.h)
                                            + " 肤色占比=" + Math.round(sk * 100) + "%");
                                    continue;
                                }
                            }
                            if (gl == null) gl = geomFromYuNet(d);
                            if (gl != null) {
                                accepted++;
                                out.geoms.add(gl);
                                if (mainDet == null) mainDet = d;
                            }
                        }
                        if (out.geoms.isEmpty()) {
                            out.log = "没有识别到可用的人脸";
                            return out;
                        }
                        out.geom = out.geoms.get(0);
                        final int total = accepted;
                        out.detected = total;
                        out.faces = out.geoms.size();
                        if (mainDet == null) mainDet = valid.get(0);
                        float areaPct = (mainDet.w * mainDet.h) / (sw * (float) sh);
                        String srcName = "onnx478".equals(out.geom.source) ? "ONNX478" : "YuNet5";
                        out.log = "关键点来源=" + srcName
                                + " · 共检出 " + total + " 张脸，处理 " + out.geoms.size() + " 张"
                                + " · 主脸置信 " + fmt(mainDet.score)
                                + " · 面积 " + Math.round(areaPct * 1000) / 10f + "%"
                                + " · 脸宽 " + Math.round(out.geom.fw) + "px 眼距 " + Math.round(out.geom.ed) + "px"
                                + (total > MAX_FACES ? " · 超过上限，仅处理最大的 " + MAX_FACES + " 张" : "");
                        return out;
                    }
                }
            } catch (Throwable ignored) { }
        }
        Found f = findFaceDetector(src);
        f.kind = "facedetector";
        if (f.geom != null) {
            f.geoms.add(f.geom);
            f.detected = 1;
            f.faces = f.geoms.size();
            f.log = "FaceDetector 人脸 · 眼距 " + Math.round(f.geom.ed) + "px";
            f.geom.source = "facedetector";
        } else {
            f.log = "未检测到人脸（YuNet " + (ctx == null ? "未启用" : "失败")
                    + " · FaceDetector 亦未检出）";
        }
        return f;
    }

    /**
     * YuNet 多次检测：整图一次 + 四角重叠分块各一次，再按框重合 / 中心距离做 NMS 合并。
     * 分块让合照、全身照里的小脸在 640 输入中占比更大；整图保证大脸和中间人物不丢。
     */
    private static java.util.List<YuNet.Det> detectYuNetAll(Context ctx, Bitmap src) {
        final int w = src.getWidth(), h = src.getHeight();
        java.util.List<YuNet.Det> out = new java.util.ArrayList<>();
        // 整图检测优先：整图框完整，合并重复时不会被分块里的高分残框替换
        java.util.List<YuNet.Det> full = YuNet.detectAll(ctx, src);
        if (full != null) {
            java.util.Collections.sort(full, new java.util.Comparator<YuNet.Det>() {
                @Override public int compare(YuNet.Det a, YuNet.Det b) { return Float.compare(b.score, a.score); }
            });
            for (YuNet.Det d : full) {
                if (d == null || d.score < 0.35f) continue;
                float ap = (d.w * d.h) / (w * (float) h);
                float ar = d.w / Math.max(1f, d.h);
                if (!usableFace(d.score, ap, ar, false)) continue;
                boolean dup = false;
                for (YuNet.Det o : out) if (similarDet(d, o)) { dup = true; break; }
                if (!dup) out.add(d);
            }
        }
        if (Math.max(w, h) >= 720) {
            int tw = Math.max(64, Math.round(w * 0.62f));
            int th = Math.max(64, Math.round(h * 0.62f));
            int[][] origins = {{0, 0}, {w - tw, 0}, {0, h - th}, {w - tw, h - th}};
            java.util.List<YuNet.Det> tileDets = new java.util.ArrayList<>();
            for (int[] o : origins) {
                if (o[0] < 0 || o[1] < 0 || o[0] + tw > w || o[1] + th > h) continue;
                // 该分块边界落在原图内部时，贴边的检测框是被裁掉的残脸，直接丢弃
                final boolean interiorLeft = o[0] > 0;
                final boolean interiorRight = o[0] + tw < w;
                final boolean interiorTop = o[1] > 0;
                final boolean interiorBottom = o[1] + th < h;
                Bitmap tile = null;
                try {
                    tile = Bitmap.createBitmap(src, o[0], o[1], tw, th);
                    java.util.List<YuNet.Det> ds = YuNet.detectAll(ctx, tile);
                    if (ds != null) {
                        for (YuNet.Det d : ds) {
                            if (d == null) continue;
                            final float edge = 3f;
                            if (interiorLeft && d.x <= edge) continue;
                            if (interiorTop && d.y <= edge) continue;
                            if (interiorRight && d.x + d.w >= tw - edge) continue;
                            if (interiorBottom && d.y + d.h >= th - edge) continue;
                            YuNet.Det m = new YuNet.Det();
                            m.score = d.score;
                            m.x = d.x + o[0];
                            m.y = d.y + o[1];
                            m.w = d.w;
                            m.h = d.h;
                            m.kps = new float[d.kps.length];
                            for (int k = 0; k + 1 < m.kps.length; k += 2) {
                                m.kps[k] = d.kps[k] + o[0];
                                m.kps[k + 1] = d.kps[k + 1] + o[1];
                            }
                            float ap = (m.w * m.h) / (w * (float) h);
                            float ar = m.w / Math.max(1f, m.h);
                            if (!usableFace(m.score, ap, ar, false)) continue;
                            tileDets.add(m);
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (tile != null && !tile.isRecycled() && tile != src) {
                        try { tile.recycle(); } catch (Throwable ignored) { }
                    }
                }
            }
            java.util.Collections.sort(tileDets, new java.util.Comparator<YuNet.Det>() {
                @Override public int compare(YuNet.Det a, YuNet.Det b) { return Float.compare(b.score, a.score); }
            });
            for (YuNet.Det d : tileDets) {
                boolean dup = false;
                for (YuNet.Det o : out) if (similarDet(d, o)) { dup = true; break; }
                if (!dup) out.add(d);
            }
        }
        return out;
    }

    private static boolean similarDet(YuNet.Det a, YuNet.Det b) {
        float ix0 = Math.max(a.x, b.x), iy0 = Math.max(a.y, b.y);
        float ix1 = Math.min(a.x + a.w, b.x + b.w), iy1 = Math.min(a.y + a.h, b.y + b.h);
        float iw = Math.max(0f, ix1 - ix0), ih = Math.max(0f, iy1 - iy0);
        float inter = iw * ih;
        float uni = a.w * a.h + b.w * b.h - inter;
        if (uni > 0f && inter / uni > 0.25f) return true;
        float ax = a.x + a.w * 0.5f, ay = a.y + a.h * 0.5f;
        float bx = b.x + b.w * 0.5f, by = b.y + b.h * 0.5f;
        float md = Math.min(Math.min(a.w, a.h), Math.min(b.w, b.h));
        float dx = ax - bx, dy = ay - by;
        return dx * dx + dy * dy < md * md * 0.16f;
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
    private static SlimFit.Geom geomFromLandmarks(Context ctx, Bitmap src, YuNet.Det d, boolean[] rejected) {
        long t0 = System.currentTimeMillis();
        FaceLand.Res r = FaceLand.detect(ctx, src, d);
        if (r == null) return null;                        // 模型不可用/异常 → 调用方回落 YuNet 框+5点
        if (r.pts == null || r.pts.length < 956) { rejected[0] = true; return null; }   // 模型判非人脸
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

    /** 候选框中心区域里肤色像素占比：用来否决「478 模型判非人脸 + 颜色不像皮肤」的误检（如红花、纹理）。 */
    private static float skinFraction(Bitmap src, YuNet.Det d) {
        if (src == null || src.isRecycled()) return 1f;
        Bitmap crop = null, small = null;
        try {
            final int sw = src.getWidth(), sh = src.getHeight();
            int x0 = Math.round(d.x + d.w * 0.15f), y0 = Math.round(d.y + d.h * 0.15f);
            int x1 = Math.round(d.x + d.w * 0.85f), y1 = Math.round(d.y + d.h * 0.85f);
            x0 = Math.max(0, Math.min(sw - 2, x0)); y0 = Math.max(0, Math.min(sh - 2, y0));
            x1 = Math.max(x0 + 2, Math.min(sw, x1)); y1 = Math.max(y0 + 2, Math.min(sh, y1));
            int cw = x1 - x0, ch = y1 - y0;
            if (cw < 4 || ch < 4) return 1f;
            crop = Bitmap.createBitmap(src, x0, y0, cw, ch);
            small = Bitmap.createScaledBitmap(crop, 24, 24, true);
            int[] px = new int[24 * 24];
            small.getPixels(px, 0, 24, 0, 0, 24, 24);
            int skin = 0;
            for (int c : px) {
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                int y = (77 * r + 150 * g + 29 * b) >> 8;
                if (y < 45 || y > 245) continue;
                int cb = 128 + ((-43 * r - 85 * g + 128 * b) >> 8);
                int cr = 128 + ((128 * r - 107 * g - 21 * b) >> 8);
                if (cb >= 74 && cb <= 130 && cr >= 131 && cr <= 178 && r >= g && r >= b - 6) skin++;
            }
            return skin / (float) px.length;
        } catch (Throwable t) {
            return 1f;
        } finally {
            try { if (small != null && small != crop && !small.isRecycled()) small.recycle(); } catch (Throwable ignored) { }
            try { if (crop != null && crop != src && !crop.isRecycled()) crop.recycle(); } catch (Throwable ignored) { }
        }
    }

    /** YuNet 输出 → 统一的人脸几何（框 + 双眼 + 5 关键点） */
    private static SlimFit.Geom geomFromYuNet(YuNet.Det d) {
        SlimFit.Geom g = new SlimFit.Geom();
        float ex = d.kps[2] - d.kps[0];
        float ey = d.kps[3] - d.kps[1];
        float ed = (float) Math.sqrt(ex * ex + ey * ey);
        final float boxW = Math.max(8f, d.w), boxH = Math.max(8f, d.h);
        // 侧脸 / 大角度时 YuNet 的 5 点会收拢（实测脸宽 123px 眼距仅 11px）：
        // 此时继续用眼距建椭圆/ROI 只会覆盖脸上一小块 —— 改用检测框推回完整脸部范围。
        if (ed < boxW * 0.22f) {
            ed = boxW * 0.32f;
            g.kpsSynthetic = true;
            g.ed = ed;
            g.ux = 1f; g.uy = 0f;
            g.vx = 0f; g.vy = 1f;
            g.cx = d.x + d.w * 0.5f;
            g.cy = d.y + d.h * 0.42f;
            g.ex1 = g.cx - ed * 0.5f; g.ey1 = g.cy;
            g.ex2 = g.cx + ed * 0.5f; g.ey2 = g.cy;
        } else {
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
        }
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
        if (areaPct < 0.0006f || areaPct > 0.85f) return false;
        if (ar < 0.42f || ar > 1.85f) return false;     // 允许 3/4 侧脸与轻微歪头
        float min = has478 ? 0.50f : 0.56f;
        if (areaPct < 0.0025f) min = Math.max(min, 0.68f);   // 很小的脸要求更高置信，压误检
        return score >= min;
    }

    private static String fmt(float v) {
        return String.valueOf(Math.round(v * 100f) / 100f);
    }
}
