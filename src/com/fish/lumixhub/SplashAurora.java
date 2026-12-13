package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

/**
 * 开屏底：极光色调 + 三团缓慢漂移的彩色光晕。
 *
 * <p>恢复自 LumixFlash 1.19 的 {@code MainActivity.Backdrop}：底色之上压一层对角极光色调，
 * 再叠三团漂移光晕（青 / 蓝紫 / 品红，取自那个时代的图标）。旧版后来把这三团光晕删掉了
 * （注释里写着"看着像细胞在游"），理由是主界面要一直盯着看；开屏只有两秒，不存在这个问题，
 * 漂移恰恰是它最好看的地方，所以这里按原样放回来。</p>
 *
 * <p>与 {@link BrandMark} 同步：光圈在中心张开，光晕同时从中心向外铺开；
 * 开屏整体淡出时这一层跟着一起淡，不需要自己管结束。</p>
 *
 * <p>色值说明：这里的四个极光色是品牌例外（见 UI规范.md「颜色」一节），不属于 M3 界面色板，
 * 只出现在开屏这一屏。</p>
 */
public final class SplashAurora extends View {

    /** 极光四色：取自 LumixFlash 时代的图标（青 / 蓝 / 紫 / 品红）。 */
    private static final int TEAL = 0xFF2FBFAE;
    private static final int BLUE = 0xFF0E7FB8;
    private static final int VIOLET = 0xFF7A3FB8;
    private static final int MAGENTA = 0xFFC44FA0;

    /** 光晕核心 / 中段的不透明度（边缘收到 0）。 */
    private static final int CORE_A = 0x3C;
    private static final int MID_A = 0x18;

    /** 淡入时长（秒）：与光圈张开的 620ms 对齐。 */
    private static final float FADE_IN = 0.5f;
    /** 兜底：超过这个时长就不再重绘，避免异常情况下一直空转。 */
    private static final float MAX_S = 8f;

    /**
     * 三团光晕：{基准 x, 基准 y, 半径, 漂移 x, 漂移 y, 角速度 x, 角速度 y, 相位}。
     * 基准位置相对视图宽高，半径与漂移幅度相对短边。
     */
    private static final float[][] BLOOMS = {
            {0.20f, 0.26f, 0.62f, 0.09f, 0.07f, 0.95f, 0.71f, 0.0f},
            {0.80f, 0.38f, 0.58f, 0.08f, 0.10f, 0.83f, 1.07f, 2.1f},
            {0.45f, 0.80f, 0.66f, 0.11f, 0.06f, 0.74f, 0.90f, 4.2f},
    };

    private final Paint tintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ambPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** 单位半径的光晕：位置和大小全靠画布矩阵，绘制期间不再新建着色器。 */
    private final RadialGradient[] glows = new RadialGradient[BLOOMS.length];

    private LinearGradient tint;
    private float w, h;
    private long t0;
    private boolean running;

    public SplashAurora(Context c) {
        super(c);
        int[] hues = {TEAL, VIOLET, MAGENTA};
        for (int i = 0; i < glows.length; i++) {
            int color = hues[i];
            glows[i] = new RadialGradient(0f, 0f, 1f,
                    new int[]{withAlpha(color, CORE_A), withAlpha(color, MID_A), withAlpha(color, 0)},
                    new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP);
        }
    }

    /** 开始漂移：一般在视图加进开屏层之后调用。 */
    public void start() {
        t0 = SystemClock.uptimeMillis();
        running = true;
        postInvalidateOnAnimation();
    }

    public void stop() { running = false; }

    @Override protected void onSizeChanged(int nw, int nh, int ow, int oh) {
        w = nw;
        h = nh;
        if (w <= 0 || h <= 0) return;
        // 对角极光色调：青 → 蓝 → 紫 → 品红，压得很淡，只做氛围。
        // 端点外扩 12%：画布摆动时四个角仍落在渐变内，不会被端色拉成一块死色。
        tint = new LinearGradient(-w * 0.12f, -h * 0.12f, w * 1.12f, h * 1.12f,
                new int[]{withAlpha(TEAL, 0x26), withAlpha(BLUE, 0x1C), 0x000A2440,
                        withAlpha(VIOLET, 0x1B), withAlpha(MAGENTA, 0x24)},
                new float[]{0f, 0.26f, 0.52f, 0.76f, 1f}, Shader.TileMode.CLAMP);
        // 顶部环境光：从屏幕上方往下衰减，给一点纵深
        ambPaint.setShader(new RadialGradient(w * 0.5f, -h * 0.12f, h * 0.55f,
                new int[]{0x12FFFFFF, 0x00FFFFFF}, null, Shader.TileMode.CLAMP));
        if (running) postInvalidateOnAnimation();
    }

    @Override protected void onDetachedFromWindow() {
        running = false;
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas cv) {
        if (!running || w <= 0 || h <= 0) return;
        float t = (SystemClock.uptimeMillis() - t0) / 1000f;
        if (t >= MAX_S) { running = false; return; }

        // 整体强度：前 0.5s 从 0 涨到 1，与光圈张开同步
        float k = Math.min(1f, t / FADE_IN);
        float e = 1f - (1f - k) * (1f - k) * (1f - k);
        int alpha = (int) (255 * e);
        float m = Math.min(w, h);

        // ① 对角极光色调：整体缓慢摆动，画布转一点，色调跟着流动
        cv.save();
        cv.rotate(5f * (float) Math.sin(t * 0.6f), w * 0.5f, h * 0.5f);
        tintPaint.setShader(tint);
        tintPaint.setAlpha(alpha);
        cv.drawRect(-w, -h, w * 2f, h * 2f, tintPaint);
        cv.restore();

        // ② 三团漂移光晕：从中心向外铺开，之后各自漂
        float spread = 0.55f + 0.45f * e;
        for (int i = 0; i < BLOOMS.length; i++) drawBloom(cv, i, t, m, spread, alpha);

        // ③ 顶部环境光
        ambPaint.setAlpha(alpha);
        cv.drawRect(0f, 0f, w, h, ambPaint);

        postInvalidateOnAnimation();
    }

    private void drawBloom(Canvas cv, int i, float t, float m, float spread, int alpha) {
        float[] b = BLOOMS[i];
        float cx = w * b[0] + m * b[3] * (float) Math.sin(t * b[5] + b[7]);
        float cy = h * b[1] + m * b[4] * (float) Math.cos(t * b[6] + b[7] * 1.7f);
        float rad = m * b[2] * spread * (1f + 0.08f * (float) Math.sin(t * 1.3f + b[7]));
        if (rad <= 0f) return;
        glowPaint.setShader(glows[i]);
        glowPaint.setAlpha(alpha);
        cv.save();
        cv.translate(cx, cy);
        cv.scale(rad, rad);
        cv.drawCircle(0f, 0f, 1f, glowPaint);
        cv.restore();
    }

    private static int withAlpha(int color, int alpha) {
        if (alpha < 0) alpha = 0;
        if (alpha > 255) alpha = 255;
        return (color & 0x00FFFFFF) | (alpha << 24);
    }
}
