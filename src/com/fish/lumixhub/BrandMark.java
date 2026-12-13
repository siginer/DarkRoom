package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/**
 * darkroom 品牌标识：一枚光圈 + 中心安全灯红点。
 *
 * <p>开屏、导航栏、Hero 都用它，保证品牌出现在每个关键位置且完全一致。
 * 光圈几何与 launcher 图标同源：外环 + 六片叶片围出的内六边形开口 + 中心红点。</p>
 *
 * <p>几何参数（除注明外都相对外环半径 R = 视图边长 * ringScale）：
 * <ul>
 *   <li>内六边形外接圆半径 hexR = R * (0.16 + 0.30 * open)，open = 0 合拢、1 张开</li>
 *   <li>叶片外沿半径 throat = R * 0.78，叶片与外环之间留一圈黑缝</li>
 *   <li>外环描边宽度 = R * 0.072，自左上向右下渐暗</li>
 *   <li>中心红点半径 = 视图边长 * 0.048 * (0.35 + 0.65 * open)</li>
 * </ul>
 */
public final class BrandMark extends View {

    private static final int BLADES = 6;
    /** 六边形内切圆系数 cos 30°。 */
    private static final float APOTHEM_K = 0.8660254f;
    /** 叶片外沿半径 / 外环半径。 */
    private static final float THROAT = 0.78f;
    /** 外环描边宽度 / 外环半径。 */
    private static final float RING_W = 0.072f;
    /** 叶片本体由亮到暗的 alpha。 */
    private static final int BLADE_HI = 248;
    private static final int BLADE_LO = 188;
    /** 叶片接缝：暗缝与亮边的宽度，均相对外环半径。 */
    private static final float SEAM_W = 0.010f;
    private static final float SEAM_LIT_W = 0.008f;
    /** 亮边相对接缝的偏移，相对外环半径。 */
    private static final float SEAM_OFF = 0.013f;
    /** 红点与辉光半径，相对视图边长。 */
    private static final float DOT_R = 0.048f;
    private static final float DOT_GLOW = 0.070f;
    /** 合拢时六边形半径占外环半径的比例，以及张开跨度。 */
    private static final float HEX_MIN = 0.16f;
    private static final float HEX_SPAN = 0.30f;

    private float ringScale = 0.30f;
    private int ringColor = M3.ON_SURFACE;
    private int dotColor = M3.SAFELIGHT;
    /** 整体旋转角（度），开屏动画用。 */
    private float spin;
    /** 0..1：叶片张开程度。0 = 合拢（内六边形收小），1 = 完全张开。 */
    private float open = 1f;

    private final Paint bladePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint seamPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint litPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path bladePath = new Path();
    private final RectF arcBox = new RectF();
    private final float[] hitA = new float[2];
    private final float[] hitB = new float[2];
    private final float[] seamX = new float[BLADES];
    private final float[] seamY = new float[BLADES];
    private final float[] seamX2 = new float[BLADES];
    private final float[] seamY2 = new float[BLADES];
    private final float[] seamNx = new float[BLADES];
    private final float[] seamNy = new float[BLADES];

    public BrandMark(Context c) {
        super(c);
        bladePaint.setStyle(Paint.Style.FILL);
        seamPaint.setStyle(Paint.Style.STROKE);
        seamPaint.setStrokeCap(Paint.Cap.BUTT);
        litPaint.setStyle(Paint.Style.STROKE);
        litPaint.setStrokeCap(Paint.Cap.BUTT);
        ringPaint.setStyle(Paint.Style.STROKE);
        dotPaint.setStyle(Paint.Style.FILL);
        glowPaint.setStyle(Paint.Style.FILL);
    }

    /** 外环半径占整个视图边长的比例。 */
    public BrandMark ringScale(float v) { ringScale = v; invalidate(); return this; }

    public BrandMark colors(int ring, int dot) {
        ringColor = ring;
        dotColor = dot;
        invalidate();
        return this;
    }

    public void setSpin(float deg) { spin = deg; invalidate(); }

    public void setOpen(float v) {
        open = Math.max(0f, Math.min(1f, v));
        invalidate();
    }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        int h = MeasureSpec.getSize(hSpec);
        int s = Math.min(w, h);
        if (s <= 0) s = Ui.dp(getContext(), 40);
        setMeasuredDimension(s, s);
    }

    @Override protected void onDraw(Canvas cv) {
        float size = Math.min(getWidth(), getHeight());
        if (size <= 0) return;
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float ringR = size * ringScale;
        if (ringR <= 0f) return;
        float hexR = ringR * (HEX_MIN + HEX_SPAN * open);
        float throat = ringR * THROAT;

        cv.save();
        cv.rotate(spin, cx, cy);
        drawBlades(cv, cx, cy, ringR, hexR, throat);
        drawSeams(cv, ringR);
        drawRing(cv, cx, cy, ringR);
        cv.restore();

        // 中心安全灯：红点 + 一圈克制的辉光
        float glowR = size * DOT_GLOW;
        glowPaint.setShader(new RadialGradient(cx, cy, glowR,
                withAlpha(dotColor, 55), withAlpha(dotColor, 0), Shader.TileMode.CLAMP));
        cv.drawCircle(cx, cy, glowR, glowPaint);
        dotPaint.setColor(dotColor);
        cv.drawCircle(cx, cy, size * DOT_R * (0.35f + 0.65f * open), dotPaint);
    }

    /**
     * 六片叶片：每片内边是内六边形的一条弦，侧边是弦的延长线，
     * 外沿切在 throat 圆上；六片正好铺满外环与六边形之间的环带。
     */
    private void drawBlades(Canvas cv, float cx, float cy, float ringR, float hexR, float throat) {
        float apothem = hexR * APOTHEM_K;
        double step = Math.PI * 2 / BLADES;
        for (int k = 0; k < BLADES; k++) {
            float px = cx + hexR * (float) Math.cos(step * k);
            float py = cy + hexR * (float) Math.sin(step * k);
            float nx = cx + hexR * (float) Math.cos(step * (k + 1));
            float ny = cy + hexR * (float) Math.sin(step * (k + 1));
            float ox = cx + hexR * (float) Math.cos(step * (k - 1));
            float oy = cy + hexR * (float) Math.sin(step * (k - 1));

            float adx = px - ox;
            float ady = py - oy;
            float al = (float) Math.sqrt(adx * adx + ady * ady);
            adx /= al;
            ady /= al;
            float bdx = nx - px;
            float bdy = ny - py;
            float bl = (float) Math.sqrt(bdx * bdx + bdy * bdy);
            bdx /= bl;
            bdy /= bl;

            rayHit(hitA, cx, cy, px, py, adx, ady, throat);
            rayHit(hitB, cx, cy, nx, ny, bdx, bdy, throat);

            bladePath.reset();
            bladePath.moveTo(px, py);
            bladePath.lineTo(nx, ny);
            bladePath.lineTo(hitB[0], hitB[1]);
            float angP = (float) Math.toDegrees(Math.atan2(hitA[1] - cy, hitA[0] - cx));
            float angQ = (float) Math.toDegrees(Math.atan2(hitB[1] - cy, hitB[0] - cx));
            float sweep = angP - angQ;
            if (sweep > 0f) sweep -= 360f;
            arcBox.set(cx - throat, cy - throat, cx + throat, cy + throat);
            bladePath.arcTo(arcBox, angQ, sweep);
            bladePath.lineTo(hitA[0], hitA[1]);
            bladePath.close();

            // 每片沿自身弦的法线横向渐变，六片各自成形而不是一整块
            double mid = step * k + Math.PI / 6.0;
            float ux = (float) Math.cos(mid);
            float uy = (float) Math.sin(mid);
            bladePaint.setShader(new LinearGradient(
                    cx + apothem * ux, cy + apothem * uy,
                    cx + 2f * apothem * ux, cy + 2f * apothem * uy,
                    withAlpha(ringColor, BLADE_HI), withAlpha(ringColor, BLADE_LO), Shader.TileMode.CLAMP));
            cv.drawPath(bladePath, bladePaint);

            seamX[k] = nx;
            seamY[k] = ny;
            seamX2[k] = hitB[0];
            seamY2[k] = hitB[1];
            seamNx[k] = ux;
            seamNy[k] = uy;
        }
    }

    /** 叶片接缝：先压一条暗缝，再在亮的一侧压一道高光边，像金属叶片叠在一起。 */
    private void drawSeams(Canvas cv, float ringR) {
        seamPaint.setColor(withAlpha(0xFF000000, 235));
        seamPaint.setStrokeWidth(Math.max(1f, ringR * SEAM_W));
        litPaint.setColor(withAlpha(ringColor, 225));
        litPaint.setStrokeWidth(Math.max(1f, ringR * SEAM_LIT_W));
        for (int k = 0; k < BLADES; k++) {
            cv.drawLine(seamX[k], seamY[k], seamX2[k], seamY2[k], seamPaint);
            float ox = seamNx[k] * ringR * SEAM_OFF;
            float oy = seamNy[k] * ringR * SEAM_OFF;
            cv.drawLine(seamX[k] + ox, seamY[k] + oy, seamX2[k] + ox, seamY2[k] + oy, litPaint);
        }
    }

    /** 外环：自左上向右下渐暗的描边。 */
    private void drawRing(Canvas cv, float cx, float cy, float ringR) {
        float d = ringR * 0.7071068f;
        ringPaint.setShader(new LinearGradient(cx - d, cy - d, cx + d, cy + d,
                withAlpha(ringColor, 255), withAlpha(ringColor, 188), Shader.TileMode.CLAMP));
        ringPaint.setStrokeWidth(Math.max(1f, ringR * RING_W));
        cv.drawCircle(cx, cy, ringR, ringPaint);
    }

    /** 射线（单位方向）与以 (cx,cy) 为心、rad 为半径的圆的交点。 */
    private static void rayHit(float[] out, float cx, float cy, float sx, float sy, float dx, float dy, float rad) {
        float fx = sx - cx;
        float fy = sy - cy;
        float b = dx * fx + dy * fy;
        float c = fx * fx + fy * fy - rad * rad;
        float disc = b * b - c;
        if (disc < 0f) disc = 0f;
        float t = -b + (float) Math.sqrt(disc);
        if (t < 0f) t = 0f;
        out[0] = sx + t * dx;
        out[1] = sy + t * dy;
    }

    private static int withAlpha(int color, int alpha) {
        if (alpha < 0) alpha = 0;
        if (alpha > 255) alpha = 255;
        return (color & 0x00FFFFFF) | (alpha << 24);
    }
}


