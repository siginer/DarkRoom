package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.View;

/**
 * 取景叠加层：斑马 / 峰值覆盖层、网格线、画幅框、中心标记、触屏对焦框。
 *
 * <p>它和预览 {@code ImageView} 是同一个父容器里同样大小的两个兄弟视图，
 * 所以「画面内容矩形」用同一套 FIT_CENTER 公式算出来就能和画面逐像素对齐；
 * 捏合放大时由 {@link LivePage} 给两者施加同一组 scale / translation。</p>
 *
 * <p>本视图不接收触摸（不 clickable / focusable），点击事件会落到下面的预览上。</p>
 */
public final class LiveOverlayView extends View {

    // ---- 网格 ----
    public static final int GRID_OFF = 0;
    public static final int GRID_THIRDS = 1;
    public static final int GRID_CROSS = 2;
    public static final int GRID_DIAGONAL = 3;
    public static final String[] GRID_NAMES = {"关", "三分", "十字", "对角"};

    // ---- 画幅框（下标 0 = 关）----
    public static final float[][] GUIDES = {
            {0f, 0f},
            {4f, 3f}, {3f, 2f}, {16f, 9f}, {1f, 1f},
            {4f, 5f}, {5f, 4f}, {9f, 16f},
            {1.33f, 1f}, {1.66f, 1f}, {1.85f, 1f}, {2.39f, 1f}, {2f, 1f}
    };
    public static final String[] GUIDE_NAMES = {
            "关", "4:3", "3:2", "16:9", "1:1",
            "4:5", "5:4", "9:16",
            "1.33:1", "1.66:1", "1.85:1", "2.39:1", "2:1"
    };

    /** 触屏对焦框显示时长（ms）。 */
    private static final long AF_LIFE = 1400L;
    /** 对焦框收拢动画时长（ms）。 */
    private static final long AF_SHRINK = 220L;

    private int frameW = 640, frameH = 432;
    private int grid = GRID_OFF;
    private int guide = 0;
    private boolean center;
    private boolean clean;

    private Bitmap analysis;
    private final Rect src = new Rect();
    private final RectF dst = new RectF();

    private boolean afOn;
    private float afX, afY;
    private long afAt;

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strong = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mask = new Paint();
    private final Paint afPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public LiveOverlayView(Context c) {
        super(c);
        setClickable(false);
        setFocusable(false);

        float d = c.getResources().getDisplayMetrics().density;
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(Math.max(1f, d));
        line.setColor(Ui.alpha(M3.ON_SURFACE, 0.55f));

        strong.setStyle(Paint.Style.STROKE);
        strong.setStrokeWidth(Math.max(1.5f, 1.5f * d));
        strong.setStrokeCap(Paint.Cap.ROUND);
        strong.setColor(Ui.alpha(M3.ON_SURFACE, 0.92f));

        mask.setStyle(Paint.Style.FILL);
        mask.setColor(Ui.alpha(M3.BG, 0.58f));

        afPaint.setStyle(Paint.Style.STROKE);
        afPaint.setStrokeWidth(Math.max(2f, 2f * d));
        afPaint.setStrokeCap(Paint.Cap.SQUARE);
        afPaint.setColor(M3.ON_SURFACE);
    }

    private int dp(float v) { return M3.dp(getContext(), v); }

    // ---------------- 状态 ----------------

    /** 画面实际像素尺寸：内容矩形按它算，旋转 / 换分辨率都要更新。 */
    public void setFrame(int w, int h) {
        if (w <= 0 || h <= 0) return;
        if (w == frameW && h == frameH) return;
        frameW = w;
        frameH = h;
        invalidate();
    }

    public void setGrid(int mode) {
        if (mode < GRID_OFF || mode > GRID_DIAGONAL) mode = GRID_OFF;
        grid = mode;
        invalidate();
    }

    public int grid() { return grid; }

    public void setGuide(int index) {
        if (index < 0 || index >= GUIDES.length) index = 0;
        guide = index;
        invalidate();
    }

    public int guide() { return guide; }

    public void setCenterMark(boolean on) { center = on; invalidate(); }

    public boolean centerMark() { return center; }

    /** 净画面：所有叠加层一律不画。 */
    public void setClean(boolean on) { clean = on; invalidate(); }

    /** 斑马 / 峰值合成好的覆盖层（透明底），传 null 清掉。 */
    public void setAnalysis(Bitmap b) {
        analysis = b;
        invalidate();
    }

    /** 在画面坐标（帧像素）处亮一个触屏对焦框。 */
    public void showAf(float fx, float fy) {
        afX = fx;
        afY = fy;
        afAt = SystemClock.uptimeMillis();
        afOn = true;
        postInvalidateOnAnimation();
    }

    public void clearAf() {
        afOn = false;
        invalidate();
    }

    // ---------------- 绘制 ----------------

    @Override protected void onDraw(Canvas c) {
        if (clean) return;
        int vw = getWidth(), vh = getHeight();
        if (vw <= 0 || vh <= 0 || frameW <= 0 || frameH <= 0) return;

        float base = Math.min(vw / (float) frameW, vh / (float) frameH);
        float dw = frameW * base, dh = frameH * base;
        dst.set((vw - dw) * 0.5f, (vh - dh) * 0.5f,
                (vw - dw) * 0.5f + dw, (vh - dh) * 0.5f + dh);

        if (analysis != null && !analysis.isRecycled()) {
            src.set(0, 0, analysis.getWidth(), analysis.getHeight());
            c.drawBitmap(analysis, src, dst, null);
        }
        if (guide > 0 && guide < GUIDES.length) drawGuide(c);
        if (grid != GRID_OFF) drawGrid(c);
        if (center) drawCenter(c);
        if (afOn) drawAf(c, base);
    }

    /** 画幅框：框外压暗，框本身 1dp 描边。 */
    private void drawGuide(Canvas c) {
        float r = GUIDES[guide][0] / GUIDES[guide][1];
        float gw = dst.width(), gh = dst.height();
        float w, h;
        if (gw / gh > r) { h = gh; w = gh * r; } else { w = gw; h = gw / r; }
        float cx = dst.centerX(), cy = dst.centerY();
        float l = cx - w / 2f, t = cy - h / 2f, rr = cx + w / 2f, b = cy + h / 2f;

        c.drawRect(dst.left, dst.top, dst.right, t, mask);
        c.drawRect(dst.left, b, dst.right, dst.bottom, mask);
        c.drawRect(dst.left, t, l, b, mask);
        c.drawRect(rr, t, dst.right, b, mask);
        c.drawRect(new RectF(l, t, rr, b), line);
    }

    private void drawGrid(Canvas c) {
        switch (grid) {
            case GRID_THIRDS:
                for (int i = 1; i <= 2; i++) {
                    float x = dst.left + dst.width() * i / 3f;
                    float y = dst.top + dst.height() * i / 3f;
                    c.drawLine(x, dst.top, x, dst.bottom, line);
                    c.drawLine(dst.left, y, dst.right, y, line);
                }
                break;
            case GRID_CROSS:
                c.drawLine(dst.centerX(), dst.top, dst.centerX(), dst.bottom, line);
                c.drawLine(dst.left, dst.centerY(), dst.right, dst.centerY(), line);
                break;
            case GRID_DIAGONAL:
                c.drawLine(dst.left, dst.top, dst.right, dst.bottom, line);
                c.drawLine(dst.right, dst.top, dst.left, dst.bottom, line);
                break;
            default:
                break;
        }
    }

    private void drawCenter(Canvas c) {
        float cx = dst.centerX(), cy = dst.centerY();
        float s = dp(10);
        c.drawLine(cx - s, cy, cx + s, cy, strong);
        c.drawLine(cx, cy - s, cx, cy + s, strong);
        c.drawCircle(cx, cy, dp(3), strong);
    }

    /** 触屏对焦框：四个角标先外扩再收拢，最后 300ms 淡出。 */
    private void drawAf(Canvas c, float base) {
        long el = SystemClock.uptimeMillis() - afAt;
        if (el >= AF_LIFE) { afOn = false; return; }

        float t = Math.min(1f, el / (float) AF_SHRINK);
        float half = dp(26) * (1f + 0.8f * (1f - t));
        float x = dst.left + afX * base;
        float y = dst.top + afY * base;
        float a = el > AF_LIFE - 300 ? Math.max(0f, (AF_LIFE - el) / 300f) : 1f;
        afPaint.setAlpha((int) (255 * a));

        float l = x - half, r = x + half, tt = y - half, b = y + half;
        float k = half * 0.42f;
        // 左上
        c.drawLine(l, tt, l + k, tt, afPaint);
        c.drawLine(l, tt, l, tt + k, afPaint);
        // 右上
        c.drawLine(r, tt, r - k, tt, afPaint);
        c.drawLine(r, tt, r, tt + k, afPaint);
        // 左下
        c.drawLine(l, b, l + k, b, afPaint);
        c.drawLine(l, b, l, b - k, afPaint);
        // 右下
        c.drawLine(r, b, r - k, b, afPaint);
        c.drawLine(r, b, r, b - k, afPaint);

        postInvalidateOnAnimation();
    }
}
