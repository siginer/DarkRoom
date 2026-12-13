package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 横向拨杆：左右滑动选值，正中那一项高亮，松手自动吸附。
 *
 * <p>光圈 / 快门 / ISO / 白平衡这类相机参数用它选 —— 候选本身就是可读文本，
 * 拨到哪一项，上方的大字读数就是哪一项，不用去读相机内部的编码。</p>
 *
 * <p>只负责「选」，不负责「写」：值要等调用方点确定才发回相机，
 * 滑动过程中不会误改机身设置。</p>
 */
public final class UiDial extends FrameLayout {

    private final String[] labels;
    private final TextView[] items;
    private final TextView big;
    private final HorizontalScrollView scroller;
    private final View spacerL, spacerR;
    private final int itemW;
    private int pad = -1;
    private int sel;
    private boolean settling;

    private final Runnable settle = new Runnable() {
        @Override public void run() {
            if (pad < 0) return;
            settling = true;
            try { scroller.smoothScrollTo(pad + sel * itemW, 0); } catch (Throwable ignored) { }
            scroller.postDelayed(new Runnable() {
                @Override public void run() { settling = false; }
            }, 240);
        }
    };

    public UiDial(Context c, String[] labels, int selected) {
        super(c);
        this.labels = labels == null ? new String[0] : labels;
        final int n = this.labels.length;
        itemW = Ui.dp(c, 88);
        sel = Math.max(0, Math.min(n - 1, selected));

        LinearLayout col = Ui.vbox(c);

        big = Ui.num(c, n > 0 ? this.labels[sel] : "", 26, M3.ON_SURFACE);
        big.setGravity(Gravity.CENTER);
        big.setSingleLine(true);
        col.addView(big, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout strip = Ui.hbox(c);
        spacerL = new View(c);
        strip.addView(spacerL, new LinearLayout.LayoutParams(0, 1));
        items = new TextView[n];
        for (int i = 0; i < n; i++) {
            final int idx = i;
            TextView t = Ui.text(c, this.labels[i], 13, M3.TEXT_3, false);
            t.setGravity(Gravity.CENTER);
            t.setSingleLine(true);
            t.setClickable(true);
            t.setFocusable(true);
            t.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { scrollToIndex(idx); }
            });
            items[i] = t;
            strip.addView(t, new LinearLayout.LayoutParams(itemW, Ui.dp(c, 56)));
        }
        spacerR = new View(c);
        strip.addView(spacerR, new LinearLayout.LayoutParams(0, 1));

        scroller = new HorizontalScrollView(c);
        scroller.setHorizontalScrollBarEnabled(false);
        scroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroller.setClipToPadding(false);
        scroller.addView(strip, new HorizontalScrollView.LayoutParams(-2, Ui.dp(c, 56)));
        scroller.setOnScrollChangeListener(new View.OnScrollChangeListener() {
            @Override public void onScrollChange(View v, int sx, int sy, int ox, int oy) {
                if (pad < 0) return;
                int idx = indexAt(sx);
                if (idx != sel) applySel(idx);
                if (settling) return;
                scroller.removeCallbacks(settle);
                scroller.postDelayed(settle, 140);
            }
        });
        col.addView(scroller, Ui.lpMargin(c, -1, Ui.dp(c, 56), 0, Ui.S2, 0, 0));

        FrameLayout markRow = new FrameLayout(c);
        View mark = new View(c);
        mark.setBackgroundColor(M3.SAFELIGHT);
        markRow.addView(mark, new FrameLayout.LayoutParams(Ui.dp(c, 2), Ui.dp(c, 14), Gravity.CENTER));
        col.addView(markRow, new LinearLayout.LayoutParams(-1, Ui.dp(c, 14)));

        TextView hint = Ui.caption(c, "左右滑动选择");
        hint.setGravity(Gravity.CENTER);
        col.addView(hint, Ui.lpMargin(c, -1, -2, 0, Ui.S2, 0, 0));

        addView(col, new FrameLayout.LayoutParams(-1, -2));
        applySel(sel);

        addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                int ol, int ot, int or, int ob) {
                int w = r - l;
                if (w <= 0 || w == or - ol) return;
                int p = Math.max(0, (w - itemW) / 2);
                if (p == pad) return;
                pad = p;
                spacerL.setLayoutParams(new LinearLayout.LayoutParams(p, 1));
                spacerR.setLayoutParams(new LinearLayout.LayoutParams(p, 1));
                scroller.post(new Runnable() {
                    @Override public void run() {
                        if (pad < 0) return;
                        scroller.scrollTo(pad + sel * itemW, 0);
                    }
                });
            }
        });
    }

    /** 当前选中的下标。 */
    public int selected() { return sel; }

    private int indexAt(int sx) {
        if (items.length == 0) return 0;
        int center = sx + scroller.getWidth() / 2;
        int idx = Math.round((center - pad - itemW / 2f) / itemW);
        return Math.max(0, Math.min(items.length - 1, idx));
    }

    private void applySel(int idx) {
        if (items.length == 0) return;
        sel = Math.max(0, Math.min(items.length - 1, idx));
        for (int i = 0; i < items.length; i++) {
            boolean on = i == sel;
            items[i].setTextColor(on ? M3.ON_SURFACE : M3.TEXT_3);
            items[i].setTextSize(TypedValue.COMPLEX_UNIT_SP, on ? 16 : 13);
            items[i].setTypeface(Typeface.create("sans-serif", on ? Typeface.BOLD : Typeface.NORMAL));
        }
        big.setText(labels[sel]);
    }

    private void scrollToIndex(int idx) {
        if (pad < 0) return;
        applySel(idx);
        settling = true;
        try { scroller.smoothScrollTo(pad + sel * itemW, 0); } catch (Throwable ignored) { }
        scroller.postDelayed(new Runnable() {
            @Override public void run() { settling = false; }
        }, 240);
    }
}
