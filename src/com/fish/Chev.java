package com.fish;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

/** 返回箭头 "‹"，画成两笔线，跟 Lab 标题栏的返回键一致 */
public final class Chev extends Drawable {

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    public Chev(int color, float strokePx) {
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(strokePx);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        float w = b.width(), h = b.height(), l = b.left, t = b.top;
        if (w <= 0 || h <= 0) return;
        path.reset();
        path.moveTo(l + w * 0.625f, t + h * 0.13f);
        path.lineTo(l + w * 0.335f, t + h * 0.50f);
        path.lineTo(l + w * 0.625f, t + h * 0.87f);
        canvas.drawPath(path, p);
    }

    @Override public void setAlpha(int a) { p.setAlpha(a); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter cf) { p.setColorFilter(cf); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
