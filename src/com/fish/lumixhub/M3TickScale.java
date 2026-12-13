package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** 滑杆下方的可见刻度：等距刻线 + 5 个端点/中间数值。 */
public final class M3TickScale extends View {

    private final String[] labels;
    private final Paint tick = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

    public M3TickScale(Context c, String... labels) {
        super(c);
        this.labels = labels == null ? new String[0] : labels;
        float d = c.getResources().getDisplayMetrics().density;
        tick.setColor(M3.OUTLINE_VARIANT);
        tick.setStrokeWidth(Math.max(1f, d));
        tick.setStrokeCap(Paint.Cap.ROUND);
        text.setColor(M3.ON_SURFACE_VARIANT);
        text.setTextSize(10f * c.getResources().getDisplayMetrics().scaledDensity);
        text.setTypeface(android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL));
        text.setTextAlign(Paint.Align.CENTER);
    }

    @Override protected void onMeasure(int w, int h) {
        int width = MeasureSpec.getSize(w);
        int height = (int) (22 * getResources().getDisplayMetrics().density);
        setMeasuredDimension(width, height);
    }

    @Override protected void onDraw(Canvas c) {
        if (labels.length == 0) return;
        float w = getWidth(), h = getHeight();
        float pad = 10 * getResources().getDisplayMetrics().density;
        float usable = Math.max(1, w - pad * 2);
        float tickTop = 0;
        float tickBottom = 5 * getResources().getDisplayMetrics().density;
        for (int i = 0; i < labels.length; i++) {
            float x = pad + usable * i / (float) (labels.length - 1);
            c.drawLine(x, tickTop, x, tickBottom, tick);
            float tx = x;
            if (i == 0) tx = Math.max(text.measureText(labels[i]) / 2f, x);
            if (i == labels.length - 1) tx = Math.min(w - text.measureText(labels[i]) / 2f, x);
            c.drawText(labels[i], tx, h - 3 * getResources().getDisplayMetrics().density, text);
        }
    }
}
