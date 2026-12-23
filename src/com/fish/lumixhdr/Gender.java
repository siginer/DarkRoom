package com.fish.lumixhdr;

import android.graphics.Bitmap;
import android.util.Log;

/**
 * 简单男女识别（不加载模型，纯启发式）：给「选脸」和自动美颜男女程度用。
 *
 * 有 478 关键点时按五官位置精准取样；只有检测框时退回框内比例取样。
 * 只当加权证据，不追求学术准确率：置信不足返回 UNKNOWN（按 100% 处理，不缩放），
 * 识别错了可在选脸后手动改性别。
 *   · 唇妆：唇心比脸颊更红更饱和（口红 → 女）
 *   · 眼妆：眼睑上方明显偏红/偏暗（眼影、眼线 → 女）
 *   · 胡影：上唇、下巴、下颌两侧比脸颊暗且偏蓝（胡青、胡茬 → 男）
 *   · 眉毛：眉区比皮肤黑得明显（浓眉 → 男）
 *   · 下颌宽比：下颌宽 / 颧骨宽（男更宽）
 */
public final class Gender {
    public static final int FEMALE = 0, MALE = 1, UNKNOWN = -1;

    private Gender() { }

    public static int guess(Bitmap bmp, SlimFit.Geom g, int W, int H) {
        if (bmp == null || bmp.isRecycled() || g == null) return UNKNOWN;
        try {
            if (g.lm != null && g.lm.length >= 956 && g.fw >= 16f) return guessByLandmarks(bmp, g);
            return guessByBox(bmp, g);
        } catch (Throwable t) {
            Log.d("LumixGender", "识别异常: " + t);
            return UNKNOWN;
        }
    }

    // ------------------------------------------------------------------
    // 478 关键点取样
    // ------------------------------------------------------------------

    private static final class Stat {
        int n;
        double luma, cr, rg;
        int red, dark, vivid;
        void add(int r, int gg, int b) {
            int y = (77 * r + 150 * gg + 29 * b) >> 8;
            if (y < 28 || y > 250) return;
            int cr = 128 + ((128 * r - 107 * gg - 21 * b) >> 8);
            luma += y; cr_ += cr; rg += (r - gg); n++;
            if (y < darkY) dark++;
            if (cr - refCr > 14 && (r - gg) > refRg + 20) red++;
            if (cr > 166 && (r - gg) > 58 && y > 70 && y < 222) vivid++;
        }
        double cr_;
        float refCr, refRg, darkY = -1f;
        float meanL() { return n > 0 ? (float) (luma / n) : 0f; }
        float meanCr() { return n > 0 ? (float) (cr_ / n) : 0f; }
        float meanRg() { return n > 0 ? (float) (rg / n) : 0f; }
        float frac(int v) { return n > 0 ? v / (float) n : 0f; }
    }

    /** 旋转椭圆取样（按人脸朝向 u/v，坐标都在工作位图里）。 */
    private static Stat sample(Bitmap bmp, float cx, float cy, float rx, float ry,
                               float ux, float uy, float vx, float vy, float refCr, float refRg, float refL) {
        Stat st = new Stat();
        st.refCr = refCr; st.refRg = refRg;
        st.darkY = refL > 0f ? refL * 0.62f : -1f;
        final int bw = bmp.getWidth(), bh = bmp.getHeight();
        float ex = (float) Math.sqrt(rx * rx * ux * ux + ry * ry * vx * vx);
        float ey = (float) Math.sqrt(rx * rx * uy * uy + ry * ry * vy * vy);
        int x0 = Math.max(0, (int) Math.floor(cx - ex)), x1 = Math.min(bw - 1, (int) Math.ceil(cx + ex));
        int y0 = Math.max(0, (int) Math.floor(cy - ey)), y1 = Math.min(bh - 1, (int) Math.ceil(cy + ey));
        if (x1 < x0 || y1 < y0) return st;
        float irx = 1f / Math.max(0.5f, rx), iry = 1f / Math.max(0.5f, ry);
        int step = Math.max(1, Math.round(Math.min(rx, ry) / 6f));
        for (int y = y0; y <= y1; y += step) {
            float dy = y - cy;
            for (int x = x0; x <= x1; x += step) {
                float dx = x - cx;
                float a = (dx * ux + dy * uy) * irx, b = (dx * vx + dy * vy) * iry;
                if (a * a + b * b > 1f) continue;
                int c = bmp.getPixel(x, y);
                st.add((c >> 16) & 0xFF, (c >> 8) & 0xFF, c & 0xFF);
            }
        }
        return st;
    }

    private static int guessByLandmarks(Bitmap bmp, SlimFit.Geom g) {
        final float[] lm = g.lm;
        final float ux = g.ux, uy = g.uy, vx = g.vx, vy = g.vy;
        final float s = g.fw;
        final float cx = g.cx, cy = g.cy;
        // 两颊参考肤色
        Stat cL = sample(bmp, lm[50 * 2], lm[50 * 2 + 1], 0.11f * s, 0.085f * s, ux, uy, vx, vy, 0, 0, -1);
        Stat cR = sample(bmp, lm[280 * 2], lm[280 * 2 + 1], 0.11f * s, 0.085f * s, ux, uy, vx, vy, 0, 0, -1);
        int cn = cL.n + cR.n;
        if (cn < 12) return guessByBox(bmp, g);
        float cLuma = (float) ((cL.luma + cR.luma) / cn);
        float cCr = (float) ((cL.cr_ + cR.cr_) / cn);
        float cRg = (float) ((cL.rg + cR.rg) / cn);

        // 嘴唇：上下唇心 + 口红饱和度
        float mlx = lm[61 * 2], mly = lm[61 * 2 + 1], mrx = lm[291 * 2], mry = lm[291 * 2 + 1];
        float mw = (float) Math.hypot(mrx - mlx, mry - mly);
        float upx = (lm[0] + lm[13 * 2]) * 0.5f, upy = (lm[1] + lm[13 * 2 + 1]) * 0.5f;
        float lox = (lm[17 * 2] + lm[14 * 2]) * 0.5f, loy = (lm[17 * 2 + 1] + lm[14 * 2 + 1]) * 0.5f;
        Stat lUp = sample(bmp, upx, upy, 0.24f * mw, Math.max(2.2f, 0.09f * mw), ux, uy, vx, vy, cCr, cRg, cLuma);
        Stat lLo = sample(bmp, lox, loy, 0.24f * mw, Math.max(2.2f, 0.09f * mw), ux, uy, vx, vy, cCr, cRg, cLuma);
        float lh = (float) Math.hypot(lm[17 * 2] - lm[0], lm[17 * 2 + 1] - lm[1]);
        Stat lMid = sample(bmp, (lm[13 * 2] + lm[14 * 2]) * 0.5f, (lm[13 * 2 + 1] + lm[14 * 2 + 1]) * 0.5f,
                0.42f * mw, Math.max(0.34f * lh, 0.035f * s), ux, uy, vx, vy, cCr, cRg, cLuma);
        float lipCr = (lUp.meanCr() * lUp.n + lLo.meanCr() * lLo.n) / Math.max(1, lUp.n + lLo.n);
        float lipRg = (lUp.meanRg() * lUp.n + lLo.meanRg() * lLo.n) / Math.max(1, lUp.n + lLo.n);
        float lipRedDiff = lipCr - cCr;
        float lipRgDiff = lipRg - cRg;
        float lipVivid = lMid.frac(lMid.vivid);

        // 眼妆：用上下眼睑点算眼高，再取上眼睑上方（眼影/眼线区），避免把瞳孔暗度当眼妆
        int[][] eyeUp = {{160, 159, 158}, {387, 386, 385}};
        int[][] eyeLo = {{144, 145, 153}, {374, 380, 381}};
        int[][] eyeCorner = {{33, 133}, {263, 362}};
        float eRed = 0f, eDark = 0f, eN = 0f;
        for (int k = 0; k < 2; k++) {
            float eUx = 0, eUy = 0, lidX = 0, lidY = 0;
            for (int id : eyeUp[k]) { eUx += lm[id * 2]; eUy += lm[id * 2 + 1]; }
            for (int id : eyeLo[k]) { lidX += lm[id * 2]; lidY += lm[id * 2 + 1]; }
            eUx /= eyeUp[k].length; eUy /= eyeUp[k].length;
            lidX /= eyeLo[k].length; lidY /= eyeLo[k].length;
            float eh = Math.max(3f, (float) Math.hypot(eUx - lidX, eUy - lidY));
            float c0x = lm[eyeCorner[k][0] * 2], c0y = lm[eyeCorner[k][0] * 2 + 1];
            float c1x = lm[eyeCorner[k][1] * 2], c1y = lm[eyeCorner[k][1] * 2 + 1];
            float ew = Math.max(8f, (float) Math.hypot(c1x - c0x, c1y - c0y));
            // 上眼睑上方（-v 朝上）覆盖眼影/眼线区域
            float rx = 0.60f * ew, ry = 0.42f * eh + 0.015f * s;
            float ecx = eUx - vx * (0.50f * eh + ry * 0.75f), ecy = eUy - vy * (0.50f * eh + ry * 0.75f);
            Stat es = sample(bmp, ecx, ecy, rx, ry, ux, uy, vx, vy, cCr, cRg, cLuma);
            if (es.n > 0) { eRed += es.frac(es.red) * es.n; eDark += es.frac(es.dark) * es.n; eN += es.n; }
        }
        float eyeRed = eN > 0 ? eRed / eN : 0f;
        float eyeDark = eN > 0 ? eDark / eN : 0f;

        // 眉毛
        int[][] brows = {{70, 63, 105, 66, 107}, {300, 293, 334, 296, 336}};
        Stat brow = new Stat(); brow.refCr = cCr; brow.refRg = cRg; brow.darkY = cLuma - 38f;
        for (int[] ids : brows) {
            float bx = 0, by = 0;
            for (int id : ids) { bx += lm[id * 2]; by += lm[id * 2 + 1]; }
            bx /= ids.length; by /= ids.length;
            Stat bs = sample(bmp, bx - vx * 0.03f * s, by - vy * 0.03f * s, 0.24f * s, 0.028f * s, ux, uy, vx, vy, cCr, cRg, cLuma);
            brow.n += bs.n; brow.luma += bs.luma; brow.cr_ += bs.cr_; brow.rg += bs.rg; brow.dark += bs.dark;
        }
        float browContrast = cLuma - brow.meanL();
        float browDark = brow.frac(brow.dark);

        // 胡须阴影：上唇皮肤 + 下巴 + 两侧下颌
        Stat beard = new Stat();
        Stat m1 = sample(bmp, (lm[2 * 2] + lm[0]) * 0.5f - vx * 0.015f * s, (lm[2 * 2 + 1] + lm[1]) * 0.5f - vy * 0.015f * s,
                0.30f * mw, 0.040f * s, ux, uy, vx, vy, cCr, cRg, cLuma);
        Stat m2 = sample(bmp, lm[152 * 2] - vx * 0.075f * s, lm[152 * 2 + 1] - vy * 0.075f * s,
                0.15f * s, 0.075f * s, ux, uy, vx, vy, cCr, cRg, cLuma);
        Stat m3 = sample(bmp, (lm[172 * 2] + lm[136 * 2]) * 0.5f + ux * 0.09f * s, (lm[172 * 2 + 1] + lm[136 * 2 + 1]) * 0.5f + uy * 0.09f * s,
                0.075f * s, 0.070f * s, ux, uy, vx, vy, cCr, cRg, cLuma);
        Stat m4 = sample(bmp, (lm[397 * 2] + lm[365 * 2]) * 0.5f - ux * 0.09f * s, (lm[397 * 2 + 1] + lm[365 * 2 + 1]) * 0.5f - uy * 0.09f * s,
                0.075f * s, 0.070f * s, ux, uy, vx, vy, cCr, cRg, cLuma);
        for (Stat m : new Stat[]{m1, m2, m3, m4}) { beard.n += m.n; beard.luma += m.luma; beard.cr_ += m.cr_; beard.rg += m.rg; }
        float beardLuma = beard.n > 0 ? (float) (beard.luma / beard.n) : cLuma;
        float beardCr = beard.n > 0 ? (float) (beard.cr_ / beard.n) : cCr;
        float beardDark = cLuma - beardLuma;
        float beardCrDelta = cCr - beardCr;

        float jawRatio = 0f;
        float jx = lm[172 * 2] - lm[397 * 2], jy = lm[172 * 2 + 1] - lm[397 * 2 + 1];
        float fwx = lm[234 * 2] - lm[454 * 2], fwy = lm[234 * 2 + 1] - lm[454 * 2 + 1];
        float jw = (float) Math.hypot(jx, jy), fw = (float) Math.hypot(fwx, fwy);
        if (fw > 8f) jawRatio = jw / fw;

        int male = 0;
        // 胡影：暖光下胡青不一定偏蓝，主要看比脸颊暗多少
        if (beardDark > 15f) male += 2;
        else if (beardDark > 9f && beardCrDelta > -2f) male += 1;
        // 眼妆：眼睑偏暗且偏红（眼影/眼线）；仅偏红算弱证据
        if (eyeDark > 0.55f) male -= eyeRed > 0.10f ? 2 : 1;
        else if (eyeRed > 0.15f) male -= 1;
        // 很重的口红才作为证据，避免暖光下自然唇色误判
        if (lipVivid > 0.88f && lipRedDiff > 16f) male -= 1;
        if (browContrast > 34f && browDark > 0.30f) male += 1;
        if (jawRatio > 0.90f) male += 1;
        else if (jawRatio > 0f && jawRatio < 0.78f) male -= 1;
        final int verdict = male >= 2 ? MALE : (male <= -2 ? FEMALE : UNKNOWN);
        Log.d("LumixGender", "脸 @" + Math.round(cx) + "," + Math.round(cy)
                + " 唇Cr差=" + Math.round(lipRedDiff) + " 唇RG差=" + Math.round(lipRgDiff) + " 口红%=" + Math.round(lipVivid * 100)
                + " 眼红%=" + Math.round(eyeRed * 100) + " 眼暗%=" + Math.round(eyeDark * 100)
                + " 眉黑=" + Math.round(browContrast) + "/" + Math.round(browDark * 100) + "%"
                + " 胡影=" + Math.round(beardDark) + " 胡Cr差=" + Math.round(beardCrDelta)
                + " 颌比=" + Math.round(jawRatio * 100) / 100f
                + " score=" + male + " → " + (verdict == MALE ? "男" : (verdict == FEMALE ? "女" : "不确定")));
        return verdict;
    }

    // ------------------------------------------------------------------
    // 只有检测框时的退路：按框内比例粗略取样
    // ------------------------------------------------------------------

    private static int guessByBox(Bitmap bmp, SlimFit.Geom g) {
        if (g.bw < 12f || g.bh < 12f) return UNKNOWN;
        Bitmap crop = null, small = null;
        try {
            final int bw = bmp.getWidth(), bh = bmp.getHeight();
            int x0 = Math.max(0, Math.round(g.bx + g.bw * 0.15f));
            int y0 = Math.max(0, Math.round(g.by + g.bh * 0.22f));
            int x1 = Math.min(bw, Math.round(g.bx + g.bw * 0.85f));
            int y1 = Math.min(bh, Math.round(g.by + g.bh * 0.95f));
            int cw = x1 - x0, ch = y1 - y0;
            if (cw < 10 || ch < 10) return UNKNOWN;
            int tw = Math.min(56, cw), th = Math.min(56, ch);
            crop = Bitmap.createBitmap(bmp, x0, y0, cw, ch);
            small = Bitmap.createScaledBitmap(crop, tw, th, true);
            int[] px = new int[tw * th];
            small.getPixels(px, 0, tw, 0, 0, tw, th);
            double lipCr = 0, cheekCr = 0, cheekY = 0;
            int lipN = 0, cheekN = 0;
            for (int yy = 0; yy < th; yy++) {
                float fy = (yy + 0.5f) / th;
                for (int xx = 0; xx < tw; xx++) {
                    float fx = (xx + 0.5f) / tw;
                    int c = px[yy * tw + xx];
                    int r = (c >> 16) & 0xFF, gg = (c >> 8) & 0xFF, b = c & 0xFF;
                    int cr = 128 + ((128 * r - 107 * gg - 21 * b) >> 8);
                    int luma = (77 * r + 150 * gg + 29 * b) >> 8;
                    if (fy >= 0.72f && fy <= 0.88f && fx >= 0.32f && fx <= 0.68f && luma > 70 && luma < 225) {
                        lipCr += cr; lipN++;
                    }
                    if (fy >= 0.46f && fy <= 0.64f && ((fx >= 0.14f && fx <= 0.32f) || (fx >= 0.68f && fx <= 0.86f)) && luma > 80) {
                        cheekCr += cr; cheekY += luma; cheekN++;
                    }
                }
            }
            if (lipN < 8 || cheekN < 8) return UNKNOWN;
            float diff = (float) (lipCr / lipN - cheekCr / cheekN);
            // 没有 478 点时证据不足（单看唇色会被暖光误导），一律返回不确定，交给选脸后人工改性别
            Log.d("LumixGender", "脸 @" + Math.round(g.cx) + "," + Math.round(g.cy)
                    + "（无478点）唇Cr差=" + Math.round(diff) + " → 不确定");
            return UNKNOWN;
        } catch (Throwable t) {
            return UNKNOWN;
        } finally {
            try { if (small != null && small != crop && !small.isRecycled()) small.recycle(); } catch (Throwable ignored) { }
            try { if (crop != null && crop != bmp && !crop.isRecycled()) crop.recycle(); } catch (Throwable ignored) { }
        }
    }
}
