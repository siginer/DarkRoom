package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/** 实时 RGB + 亮度直方图。 */
public final class HistogramView extends View {

    private final Paint pL = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pR = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pG = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pB = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bg = new Paint();

    private final int[] hL = new int[256];
    private final int[] hR = new int[256];
    private final int[] hG = new int[256];
    private final int[] hB = new int[256];
    private int peak = 1;

    public HistogramView(Context c) {
        super(c);
        bg.setColor(com.fish.lumixhub.M3.SURFACE_CONTAINER);
        // 四条曲线半透明叠画，颜色一律从 M3 取（通道蓝见 M3.CHANNEL_BLUE）
        setup(pL, Ui.alpha(M3.ON_SURFACE, 0.47f));
        setup(pR, Ui.alpha(M3.ERROR, 0.40f));
        setup(pG, Ui.alpha(M3.OK, 0.40f));
        setup(pB, Ui.alpha(M3.CHANNEL_BLUE, 0.40f));
    }

    /**
     * 半透明底：取景页把直方图叠在画面左下角时用，少压画面。
     * 其它页面（编辑器等）保持不透明卡片底。
     */
    public void setTranslucent(boolean on) {
        bg.setColor(on ? Ui.alpha(M3.BG, 0.55f) : M3.SURFACE_CONTAINER);
        invalidate();
    }

    private static void setup(Paint p, int color) {
        p.setColor(color);
        p.setStyle(Paint.Style.FILL);
    }

    public void updateFrom(Bitmap bm) {
        if (bm == null || bm.isRecycled()) return;
        int w = bm.getWidth(), h = bm.getHeight();
        int step = Math.max(1, Math.min(w, h) / 180);
        for (int i = 0; i < 256; i++) hL[i] = hR[i] = hG[i] = hB[i] = 0;
        int[] row = new int[w];
        for (int y = 0; y < h; y += step) {
            bm.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x += step) {
                int c = row[x];
                int r = (c >> 16) & 0xff, g = (c >> 8) & 0xff, b = c & 0xff;
                int l = (299 * r + 587 * g + 114 * b) / 1000;
                hR[r]++; hG[g]++; hB[b]++; hL[l]++;
            }
        }
        peak = measurePeak();
        postInvalidate();
    }

    /**
     * 直接喂已经算好的计数（取景页用：帧在收包线程解完，统计交给 LiveAnalyze 在
     * 独立线程里做，避免在这里再读一遍 Bitmap）。
     *
     * @param rgbl 长度必须 ≥ 1024：0..255 是 R，256..511 是 G，512..767 是 B，768..1023 是亮度
     */
    public void updateCounts(int[] rgbl) {
        if (rgbl == null || rgbl.length < 1024) return;
        System.arraycopy(rgbl, 0, hR, 0, 256);
        System.arraycopy(rgbl, 256, hG, 0, 256);
        System.arraycopy(rgbl, 512, hB, 0, 256);
        System.arraycopy(rgbl, 768, hL, 0, 256);
        peak = measurePeak();
        postInvalidate();
    }

    /** 峰值：两头各去掉 2 段，避免纯黑 / 纯白把整条曲线压扁。 */
    private int measurePeak() {
        int m = 1;
        for (int i = 2; i < 254; i++) {
            if (hL[i] > m) m = hL[i];
            if (hR[i] > m) m = hR[i];
            if (hG[i] > m) m = hG[i];
            if (hB[i] > m) m = hB[i];
        }
        return m;
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        c.drawRoundRect(0, 0, w, h, 12f, 12f, bg);
        drawCh(c, hR, w, h, pR);
        drawCh(c, hG, w, h, pG);
        drawCh(c, hB, w, h, pB);
        drawCh(c, hL, w, h, pL);
    }

    private void drawCh(Canvas c, int[] hist, int w, int h, Paint p) {
        Path path = new Path();
        path.moveTo(0, h);
        for (int i = 0; i < 256; i++) {
            float x = i / 255f * w;
            float v = Math.min(1f, hist[i] / (float) peak);
            float y = h - v * (h - 6f);
            path.lineTo(x, y);
        }
        path.lineTo(w, h);
        path.close();
        c.drawPath(path, p);
    }
}
