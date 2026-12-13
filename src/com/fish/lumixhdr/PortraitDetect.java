package com.fish.lumixhdr;

import android.graphics.Bitmap;
import android.graphics.PointF;
import android.media.FaceDetector;

/**
 * 找人脸 + 构建人像 Plan（唯一碰 android 类的人像代码）。
 *
 * 检测器用系统自带 android.media.FaceDetector（任务书要求，不引第三方）：
 *   · 只在 ≤1024px 的缩图上跑一次（缩图必须 RGB_565，FaceDetector 的硬要求）；
 *   · 得到人脸矩形 + 双眼（Face.getMidPoint / eyesDistance / pose 反推）；
 *   · 再统一换算回 1600 长边的工作分辨率（和融合/美颜同一坐标系）；
 *   · 遮罩、羽化、参数全部交给 Portrait（纯 Java）算。
 *
 * 逐帧分类（给模拟闪光用）：
 *   · 亮帧 = 0EV 及以上（含 +1EV），最多 2 帧；
 *   · 暗帧 = -1EV/-2EV；
 *   · 人脸区已溢出的亮帧自动排除（避免「补光」补到一片死白）。
 */
final class PortraitDetect {

    private PortraitDetect() { }

    /** 检测缩图最长边 */
    private static final int DETECT_SIDE = 1024;
    /** 溢出判定：人脸区 Y>=252 的像素占比超过这个值就算溢出 */
    private static final double CLIP_FRAC = 0.02;

    private static volatile boolean failedOnce = false;

    /**
     * @param frames 工作分辨率位图（已对齐，全部同尺寸）
     * @param refIndex 0EV 基准帧下标
     * @param evs 每帧的曝光补偿（拿不到就传 null，用亮度排名兜底）
     * @param p 参数
     * @param cb 进度回调（可 null）
     * @return Plan（faceCount=0 表示未检测到人脸）；异常时返回 faceCount=0 的 Plan
     */
    static Portrait.Plan analyze(Bitmap[] frames, int refIndex, double[] evs,
                                 Portrait.Params p, FullResMerger.Progress cb) {
        if (frames == null || frames.length == 0 || p == null) return null;
        int w = frames[0].getWidth(), h = frames[0].getHeight();
        if (refIndex < 0 || refIndex >= frames.length) refIndex = 0;

        Portrait.Plan empty = new Portrait.Plan();
        empty.w = w;
        empty.h = h;
        empty.p = p;
        empty.log = Portrait.NO_FACE_LOG;

        Portrait.Face[] faces;
        try {
            faces = detect(frames, refIndex, w, h);
        } catch (Throwable t) {
            failedOnce = true;
            empty.log = "人脸检测不可用（" + t + "），已跳过人像优化";
            return empty;
        }
        boolean injected = false;
        if (faces == null || faces.length == 0) {
            // 验收调试：FaceDetector 漏检时，允许用 /sdcard/fish_hdr_slim_face.txt 注入几何
            float[] ov = (p != null && p.slimOn) ? Slim.loadFaceOverride(w, h) : null;
            if (ov == null) return empty;
            Portrait.Face f = new Portrait.Face();
            f.w = Math.round(ov[2]);
            f.h = Math.round(ov[3]);
            f.lx = Math.round(ov[6]);
            f.ly = Math.round(ov[7]);
            f.rx = Math.round(ov[8]);
            f.ry = Math.round(ov[9]);
            float edx = ov[8] - ov[6], edy = ov[9] - ov[7];
            f.eyeDist = Math.max(6, Math.round((float) Math.sqrt(edx * edx + edy * edy)));
            f.x = Math.max(0, Math.round(ov[0] - ov[2] * 0.5f));
            f.y = Math.max(0, Math.round(ov[1] - 0.44f * ov[3]));
            f.conf = 1f;
            faces = new Portrait.Face[]{f};
            injected = true;
        }

        if (cb != null) cb.onStep("  人像：检测到 " + faces.length + " 张脸\n");

        // ---- 逐帧亮度 / 溢出统计（只统计人脸区域，抽样步长 2）----
        int bx = w, by = h, bx1 = 0, by1 = 0;
        for (Portrait.Face f : faces) {
            if (f == null) continue;
            bx = Math.min(bx, f.x);
            by = Math.min(by, f.y);
            bx1 = Math.max(bx1, f.x + f.w);
            by1 = Math.max(by1, f.y + f.h);
        }
        bx = Math.max(0, bx - w / 40);
        by = Math.max(0, by - h / 40);
        bx1 = Math.min(w, bx1 + w / 40);
        by1 = Math.min(h, by1 + h / 40);
        int bw = Math.max(1, bx1 - bx), bh = Math.max(1, by1 - by);

        int nf = frames.length;
        double[] meanY = new double[nf];
        double[] clipFrac = new double[nf];
        int[] pix = new int[bw * bh];
        for (int f = 0; f < nf; f++) {
            Bitmap bmp = frames[f];
            if (bmp == null) { meanY[f] = 0; clipFrac[f] = 0; continue; }
            try {
                bmp.getPixels(pix, 0, bw, bx, by, bw, bh);
            } catch (Throwable t) {
                continue;
            }
            long sum = 0;
            int cnt = 0, clipped = 0;
            for (int y = 0; y < bh; y += 2) {
                int row = y * bw;
                for (int x = 0; x < bw; x += 2) {
                    int c = pix[row + x];
                    int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, bl = c & 0xFF;
                    int lum = (77 * r + 150 * g + 29 * bl) >> 8;
                    sum += lum;
                    if (lum >= 252) clipped++;
                    cnt++;
                }
            }
            meanY[f] = cnt > 0 ? (double) sum / cnt : 0;
            clipFrac[f] = cnt > 0 ? (double) clipped / cnt : 0;
        }
        pix = null;

        // ---- 分类：亮帧 / 暗帧 / 溢出排除 ----
        byte[] kinds = new byte[nf];
        int[] bright = new int[nf];
        int[] dark = new int[nf];
        int nb = 0, nd = 0;
        boolean useEv = evs != null && evs.length == nf && spread(evs) > 0.6;
        if (useEv) {
            for (int f = 0; f < nf; f++) {
                if (evs[f] >= -0.5) { if (nb < bright.length) bright[nb++] = f; }
                else if (evs[f] <= -0.75) { if (nd < dark.length) dark[nd++] = f; }
            }
        } else {
            // 没有 EV 就用亮度排名：最亮 2 帧当亮帧、最暗 2 帧当暗帧
            int[] order = new int[nf];
            for (int f = 0; f < nf; f++) order[f] = f;
            for (int i = 0; i < nf; i++) {
                for (int j = i + 1; j < nf; j++) {
                    if (meanY[order[j]] > meanY[order[i]]) { int t = order[i]; order[i] = order[j]; order[j] = t; }
                }
            }
            for (int i = 0; i < nf / 2 && i < 2; i++) bright[nb++] = order[i];
            for (int i = nf - 1; i >= 0 && nd < 2; i--) dark[nd++] = order[i];
        }
        // 亮帧最多 2 帧（优先 0EV 而不是 +2EV）
        if (nb > 2) {
            if (useEv) {
                for (int i = 0; i < nb; i++) {
                    for (int j = i + 1; j < nb; j++) {
                        if (evs[bright[j]] < evs[bright[i]]) { int t = bright[i]; bright[i] = bright[j]; bright[j] = t; }
                    }
                }
            }
            nb = 2;
        }
        // 溢出的亮帧排除
        int[] clipOut = new int[nf];
        int nc = 0;
        for (int i = 0; i < nb; i++) {
            int f = bright[i];
            if (clipFrac[f] >= CLIP_FRAC) { clipOut[nc++] = f; kinds[f] = 0; }
            else kinds[f] = 1;
        }
        for (int i = 0; i < nd; i++) {
            int f = dark[i];
            if (kinds[f] == 0) kinds[f] = 2;
        }
        int[] brightFinal = new int[nf], darkFinal = new int[nf];
        int nbf = 0, ndf = 0;
        for (int f = 0; f < nf; f++) {
            if (kinds[f] == 1) brightFinal[nbf++] = f;
            else if (kinds[f] == 2) darkFinal[ndf++] = f;
        }

        // ---- 取参考帧像素（工作分辨率）→ 构建遮罩 ----
        Portrait.Plan plan;
        try {
            int n = w * h;
            int[] px = new int[n];
            frames[refIndex].getPixels(px, 0, w, 0, 0, w, h);
            byte[] r = new byte[n], g = new byte[n], b = new byte[n];
            for (int i = 0; i < n; i++) {
                int c = px[i];
                r[i] = (byte) ((c >> 16) & 0xFF);
                g[i] = (byte) ((c >> 8) & 0xFF);
                b[i] = (byte) (c & 0xFF);
            }
            px = null;
            plan = Portrait.buildPlan(r, g, b, w, h, faces, p.flashRadius, p, kinds);
            r = null; g = null; b = null;
        } catch (Throwable t) {
            empty.log = "人像遮罩构建失败（" + t + "），已跳过人像优化";
            return empty;
        }
        if (plan == null) return empty;
        plan.clipped = trim(clipOut, nc);
        plan.brightFrames = trim(brightFinal, nbf);
        plan.darkFrames = trim(darkFinal, ndf);
        plan.flashActive = p.flashOn && (nbf > 0 || ndf > 0);
        plan.beautyActive = p.beautyActive();

        StringBuilder sb = new StringBuilder();
        sb.append("人像：检测到 ").append(faces.length).append(" 张脸");
        if (faces[0] != null) {
            sb.append("（最大 ").append(faces[0].w).append("x").append(faces[0].h)
              .append(" @").append(faces[0].x).append(",").append(faces[0].y).append("）");
        }
        if (p.flashOn) {
            if (plan.flashActive) {
                sb.append(" · 闪光亮帧");
                for (int i = 0; i < nbf; i++) sb.append(i == 0 ? "[" : ",").append(brightFinal[i]);
                if (nbf > 0) sb.append("]");
                sb.append(" 暗帧");
                for (int i = 0; i < ndf; i++) sb.append(i == 0 ? "[" : ",").append(darkFinal[i]);
                if (ndf > 0) sb.append("]");
            } else {
                sb.append(" · 闪光无可用亮/暗帧");
            }
            if (nc > 0) {
                sb.append(" 溢出排除");
                for (int i = 0; i < nc; i++) sb.append(i == 0 ? "[" : ",").append(clipOut[i]);
                sb.append("]");
            }
        }
        plan.log = sb.toString();
        return plan;
    }

    // ------------------------------------------------------------------

    private static Portrait.Face[] detect(Bitmap[] frames, int refIndex, int w, int h) {
        Bitmap src = frames[refIndex];
        if (src == null) return new Portrait.Face[0];
        float k = 1f;
        if (Math.max(w, h) > DETECT_SIDE) k = (float) DETECT_SIDE / Math.max(w, h);
        int dw = Math.max(8, Math.round(w * k));
        int dh = Math.max(8, Math.round(h * k));
        Bitmap scaled = null;
        Bitmap det = null;
        boolean scaledIsSrc = false;
        try {
            scaled = Bitmap.createScaledBitmap(src, dw, dh, true);
            scaledIsSrc = (scaled == src);
            det = scaled.copy(Bitmap.Config.RGB_565, false);
            if (det == null) return new Portrait.Face[0];
            FaceDetector fd = null;
            FaceDetector.Face[] raw = new FaceDetector.Face[8];
            int found;
            try {
                fd = new FaceDetector(dw, dh, raw.length);
            } catch (Throwable t) {
                raw = new FaceDetector.Face[2];
                fd = new FaceDetector(dw, dh, raw.length);
            }
            found = fd.findFaces(det, raw);
            if (found <= 0) return new Portrait.Face[0];

            float sx = (float) w / dw, sy = (float) h / dh;
            java.util.ArrayList<Portrait.Face> out = new java.util.ArrayList<Portrait.Face>();
            final int minW = Math.max(24, w / 24);
            PointF mid = new PointF();
            for (int i = 0; i < found && i < raw.length; i++) {
                FaceDetector.Face f = raw[i];
                if (f == null) continue;
                float conf = f.confidence();
                if (conf < 0.2f) continue;
                f.getMidPoint(mid);
                float eyes = f.eyesDistance();
                float pose = 0f;
                try { pose = f.pose(2); } catch (Throwable ignored) { }   // 2 = 绕 Z 轴（眼睛连线倾角）
                Portrait.Face pf = new Portrait.Face();
                pf.conf = conf;
                pf.eyeDist = Math.max(6, Math.round(eyes * sx));
                int mcx = Math.round(mid.x * sx);
                int mcy = Math.round(mid.y * sy);
                int hw = Math.max(8, Math.round(eyes * 2.35f * sx));      // 脸宽 ≈ 2.35 × 眼距
                int hh = Math.max(8, Math.round(eyes * 3.35f * sx));      // 脸高 ≈ 3.35 × 眼距
                if (hw < minW) continue;
                pf.w = hw;
                pf.h = hh;
                pf.x = Math.max(0, mcx - hw / 2);
                pf.y = Math.max(0, mcy - (int) (hh * 0.44f));
                if (pf.x + pf.w > w) pf.w = w - pf.x;
                if (pf.y + pf.h > h) pf.h = h - pf.y;
                if (pf.w <= 8 || pf.h <= 8) continue;
                float dx = 0.5f * eyes * (float) Math.cos(pose) * sx;
                float dy = 0.5f * eyes * (float) Math.sin(pose) * sy;
                pf.lx = Math.round(mcx - dx);
                pf.ly = Math.round(mcy - dy);
                pf.rx = Math.round(mcx + dx);
                pf.ry = Math.round(mcy + dy);
                out.add(pf);
            }
            // 大的脸优先（后续同名数组按面积排序，日志与遮罩都更合理）
            for (int i = 0; i < out.size(); i++) {
                for (int j = i + 1; j < out.size(); j++) {
                    if (out.get(j).w * out.get(j).h > out.get(i).w * out.get(i).h) {
                        Portrait.Face t = out.get(i);
                        out.set(i, out.get(j));
                        out.set(j, t);
                    }
                }
            }
            return out.toArray(new Portrait.Face[0]);
        } finally {
            if (det != null) { try { det.recycle(); } catch (Throwable ignored) { } }
            // ★ createScaledBitmap 在尺寸不变时会直接返回原对象：绝不能 recycle（会把融合用的工作帧删掉）
            if (scaled != null && !scaledIsSrc) { try { scaled.recycle(); } catch (Throwable ignored) { } }
        }
    }

    private static double spread(double[] evs) {
        double mn = Double.MAX_VALUE, mx = -Double.MAX_VALUE;
        for (double e : evs) { if (e < mn) mn = e; if (e > mx) mx = e; }
        return mx - mn;
    }

    private static int[] trim(int[] a, int n) {
        int[] o = new int[n];
        System.arraycopy(a, 0, o, 0, n);
        return o;
    }
}
