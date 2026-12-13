package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.View;

/**
 * DarkRoom 字标：品牌名里两个大写字母 D / R 用安全灯红，其余近白；细体 + 宽字距。
 *
 * <p>开屏用大号，首页头部用小号，全应用只有这一套字标几何，保证品牌出现的地方完全一致。
 * 字距是手动逐字排的（不走 Paint 的 letterSpacing），这样每个字的位置都可控，
 * 后续要做逐字入场动画也不需要改绘制逻辑。</p>
 */
public final class Wordmark extends View {

    private static final String TEXT = "DarkRoom";

    private float sizeSp = 30f;
    /** 字距，单位 em。 */
    private float tracking = 0.08f;
    private boolean light = true;
    private int color = M3.ON_SURFACE;
    private int accent = M3.SAFELIGHT;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float textW;
    private float textH;
    private float ascent;

    public Wordmark(Context c) {
        super(c);
        paint.setSubpixelText(true);
    }

    /** 字号（sp）。 */
    public Wordmark size(float sp) { sizeSp = sp; requestLayout(); invalidate(); return this; }

    /** 字距（em）。 */
    public Wordmark tracking(float em) { tracking = em; requestLayout(); invalidate(); return this; }

    /** 细体（默认）或常规体。 */
    public Wordmark light(boolean v) { light = v; requestLayout(); invalidate(); return this; }

    /** 正文色与大写字母的强调色。 */
    public Wordmark colors(int base, int acc) {
        color = base;
        accent = acc;
        invalidate();
        return this;
    }

    private void prepare() {
        float px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp,
                getResources().getDisplayMetrics());
        paint.setTextSize(px);
        paint.setTypeface(Typeface.create(light ? "sans-serif-light" : "sans-serif", Typeface.NORMAL));
        float track = px * tracking;
        float w = 0f;
        for (int i = 0; i < TEXT.length(); i++) w += paint.measureText(TEXT, i, i + 1) + track;
        w -= track;
        Paint.FontMetrics fm = paint.getFontMetrics();
        ascent = fm.ascent;
        textW = w;
        textH = fm.descent - fm.ascent;
    }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        prepare();
        int w = (int) Math.ceil(textW);
        int h = (int) Math.ceil(textH);
        setMeasuredDimension(resolveSize(w, wSpec), resolveSize(h, hSpec));
    }

    @Override protected void onDraw(Canvas cv) {
        prepare();
        float track = paint.getTextSize() * tracking;
        float x = (getWidth() - textW) / 2f;
        float baseline = (getHeight() - textH) / 2f - ascent;
        for (int i = 0; i < TEXT.length(); i++) {
            char ch = TEXT.charAt(i);
            paint.setColor(ch == 'D' || ch == 'R' ? accent : color);
            cv.drawText(TEXT, i, i + 1, x, baseline, paint);
            x += paint.measureText(TEXT, i, i + 1) + track;
        }
    }
}
