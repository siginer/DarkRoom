package com.fish;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import com.fish.lumixhub.M3;
import com.fish.lumixhub.M3Icon;

/**
 * 旧版页面的统一组件层（已升级到 Material 3）。
 *
 * 页面本身（HDR / 人像美化 / 专业编辑 / 实时取景 / 扫码）沿用原有布局逻辑，
 * 这里保证它们和 M3 主框架使用同一套颜色、字体、圆角与状态层：
 *   - bar：M3 small top app bar（左返回 + 左标题，右侧动作）；
 *   - card：M3 filled card（surfaceContainerHigh + 16dp 圆角 + 状态层）；
 *   - primaryButton / ghostButton：M3 filled / outlined 按钮；
 *   - switchRow / sliderRow / pill：M3 配色。
 */
public final class UiKit {

    private UiKit() { }

    public interface OnSlider {
        void onChanged(int value, boolean fromUser);
    }

    public static TextView txt(Activity a, String s, int color, float designSp) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, NativeRes.textPx("text_" + (int) designSp, designSp));
        t.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        t.setIncludeFontPadding(false);
        return t;
    }

    /** M3 top app bar：左返回 + 左标题 + 右侧动作。 */
    public static FrameLayout bar(Activity a, String title, final Runnable back) {
        FrameLayout bar = new FrameLayout(a);
        bar.setBackgroundColor(NativeRes.C_BAR);

        FrameLayout backBox = new FrameLayout(a);
        backBox.setBackground(M3.ripple(a, 0x00000000, 24, 0));
        backBox.setClickable(true);
        backBox.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (back != null) back.run(); }
        });
        M3Icon ic = new M3Icon(a, M3Icon.BACK);
        ic.setColor(NativeRes.C_TXT);
        backBox.addView(ic, new FrameLayout.LayoutParams(NativeRes.dp(22), NativeRes.dp(22), Gravity.CENTER));
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(
                NativeRes.dp(40), NativeRes.dp(40), Gravity.START | Gravity.CENTER_VERTICAL);
        bp.leftMargin = NativeRes.dp(4);
        bar.addView(backBox, bp);

        TextView t = txt(a, title, NativeRes.C_TXT, 20);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START | Gravity.CENTER_VERTICAL);
        tp.leftMargin = NativeRes.dp(50);
        bar.addView(t, tp);
        return bar;
    }

    public static void addBarAction(FrameLayout bar, TextView action, int rightMarginDp) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END);
        lp.rightMargin = NativeRes.dp(rightMarginDp);
        bar.addView(action, lp);
    }

    public static TextView helpButton(Activity a, final String title, final String message) {
        TextView help = txt(a, "?", NativeRes.C_ACCENT, 16);
        help.setGravity(Gravity.CENTER);
        help.setClickable(true);
        help.setPadding(NativeRes.dp(12), 0, NativeRes.dp(12), 0);
        help.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { info(a, title, message); }
        });
        return help;
    }

    public static void info(Activity a, String title, String message) {
        try {
            new AlertDialog.Builder(a).setTitle(title).setMessage(message)
                    .setPositiveButton("知道了", null).show();
        } catch (Throwable ignored) { }
    }

    /** M3 filled card：主卡片底 + 1dp 描边，暗色下有清晰层次。 */
    public static LinearLayout card(Activity a) {
        LinearLayout c = new LinearLayout(a);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(M3.rippleStroked(a, M3.SURFACE_CONTAINER, M3.SHAPE_L, M3.OUTLINE_VARIANT));
        c.setClipToOutline(true);
        c.setPadding(NativeRes.cardPad(), NativeRes.dp(8), NativeRes.cardPad(), NativeRes.dp(8));
        return c;
    }

    public static View groupTitle(Activity a, String title) {
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, NativeRes.dp(2), 0, 0);
        TextView t = txt(a, title, M3.PRIMARY, 12);
        t.setLetterSpacing(0.06f);
        t.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        col.addView(t);
        View line = new View(a);
        line.setBackgroundColor(M3.OUTLINE_VARIANT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, NativeRes.line()));
        lp.topMargin = NativeRes.dp(3);
        col.addView(line, lp);
        return col;
    }

    public static SeekBar sliderRow(Activity a, LinearLayout parent, String name, int lo, int hi, int step,
                                    int value, final TextView[] valOut, final OnSlider cb) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, NativeRes.dp(2), 0, 0);
        TextView label = txt(a, name, NativeRes.C_TXT, 13);
        label.setSingleLine(true);
        row.addView(label, new LinearLayout.LayoutParams(NativeRes.dp(84), ViewGroup.LayoutParams.WRAP_CONTENT));

        final SeekBar sb = new SeekBar(a);
        sb.setMax(hi - lo);
        sb.setProgress(Math.max(0, value - lo));
        tintSeekBar(sb);
        row.addView(sb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView val = txt(a, String.valueOf(value), NativeRes.C_ACCENT, 13);
        val.setGravity(Gravity.END);
        val.setSingleLine(true);
        LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(NativeRes.dp(48), ViewGroup.LayoutParams.WRAP_CONTENT);
        vp.leftMargin = NativeRes.dp(4);
        row.addView(val, vp);
        valOut[0] = val;
        final int[] cur = new int[]{value};
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                int v = p + lo;
                if (step > 1) {
                    int snapped = Math.round(v / (float) step) * step;
                    if (snapped < lo) snapped = lo;
                    if (snapped > hi) snapped = hi;
                    if (snapped != v) {
                        v = snapped;
                        s.setProgress(snapped - lo);
                    }
                }
                cur[0] = v;
                val.setText(String.valueOf(v));
                if (cb != null) cb.onChanged(v, true);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        parent.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, NativeRes.dp(38)));
        return sb;
    }

    public static SeekBar editorSliderRow(Activity a, LinearLayout parent, String name,
                                          int lo, int hi, int step, int value,
                                          final TextView[] valOut, final OnSlider cb) {
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(NativeRes.dp(16), NativeRes.dp(7), NativeRes.dp(16), NativeRes.dp(3));

        LinearLayout top = new LinearLayout(a);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = txt(a, name, NativeRes.C_TXT, 14);
        top.addView(label, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView val = txt(a, String.valueOf(value), NativeRes.C_TXT, 14);
        val.setGravity(Gravity.END);
        val.setSingleLine(true);
        top.addView(val, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(top, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final SeekBar sb = new SeekBar(a);
        final int span = Math.max(1, hi - lo);
        sb.setMax(span);
        sb.setProgress(clampInt(value - lo, 0, span));
        tintSeekBar(sb);
        sb.setPadding(NativeRes.dp(2), 0, NativeRes.dp(2), 0);
        col.addView(sb, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, NativeRes.dp(26)));
        valOut[0] = val;

        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                int v = p + lo;
                if (step > 1) {
                    int snapped = Math.round(v / (float) step) * step;
                    if (snapped != v) {
                        v = snapped;
                        s.setProgress(v - lo);
                    }
                }
                val.setText(String.valueOf(v));
                if (cb != null) cb.onChanged(v, true);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        parent.addView(col, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sb;
    }

    private static void tintSeekBar(SeekBar sb) {
        try {
            sb.setProgressTintList(NativeRes.tint(M3.PRIMARY));
            sb.setProgressBackgroundTintList(NativeRes.tint(M3.SURFACE_VARIANT));
            sb.setThumbTintList(NativeRes.tint(M3.PRIMARY));
        } catch (Throwable ignored) { }
    }

    public static View editorSection(Activity a, String title) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(NativeRes.dp(16), NativeRes.dp(10), NativeRes.dp(16), NativeRes.dp(2));
        View bar = new View(a);
        bar.setBackgroundColor(M3.PRIMARY);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                NativeRes.dp(3), NativeRes.dp(14));
        bp.rightMargin = NativeRes.dp(8);
        row.addView(bar, bp);
        row.addView(txt(a, title, NativeRes.C_TXT, 14));
        return row;
    }

    public static View divider(Activity a) {
        View v = new View(a);
        v.setBackgroundColor(M3.OUTLINE_VARIANT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, NativeRes.line()));
        lp.leftMargin = NativeRes.dp(16);
        lp.rightMargin = NativeRes.dp(16);
        v.setLayoutParams(lp);
        return v;
    }

    private static int clampInt(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** M3 filter chip。 */
    public static TextView pill(Activity a, String text, boolean selected) {
        TextView t = txt(a, text, selected ? M3.ON_PRIMARY_CONTAINER : NativeRes.C_TXT_SUB, 11);
        t.setGravity(Gravity.CENTER);
        t.setPadding(NativeRes.dp(16), NativeRes.dp(5), NativeRes.dp(16), NativeRes.dp(5));
        t.setClickable(true);
        int h = NativeRes.dp(30);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(h / 2f);
        g.setColor(selected ? M3.PRIMARY_CONTAINER : 0x00000000);
        if (!selected) g.setStroke(2, M3.OUTLINE);
        t.setBackground(g);
        return t;
    }

    public static View switchRow(Activity a, String label, boolean checked,
                                 android.widget.CompoundButton.OnCheckedChangeListener l) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(NativeRes.cardPad(), NativeRes.dp(6), NativeRes.cardPad(), NativeRes.dp(6));
        row.addView(txt(a, label, NativeRes.C_TXT, 13),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        android.widget.Switch sw = new android.widget.Switch(a);
        sw.setChecked(checked);
        try {
            int[][] states = new int[][]{ {android.R.attr.state_checked}, {} };
            sw.setThumbTintList(new android.content.res.ColorStateList(states,
                    new int[]{M3.ON_PRIMARY, M3.OUTLINE}));
            sw.setTrackTintList(new android.content.res.ColorStateList(states,
                    new int[]{M3.PRIMARY, M3.SURFACE_VARIANT}));
        } catch (Throwable ignored) { }
        sw.setOnCheckedChangeListener(l);
        row.addView(sw);
        return row;
    }

    /** M3 filled button。 */
    public static TextView primaryButton(Activity a, String text, View.OnClickListener l) {
        TextView t = txt(a, text, M3.ON_PRIMARY, 14);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setPadding(NativeRes.dp(24), 0, NativeRes.dp(24), 0);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(NativeRes.dp(20));
        g.setColor(M3.PRIMARY);
        t.setBackground(g);
        t.setClickable(true);
        t.setOnClickListener(l);
        return t;
    }

    /** M3 outlined button。 */
    public static TextView ghostButton(Activity a, String text, View.OnClickListener l) {
        TextView t = txt(a, text, M3.PRIMARY, 14);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setPadding(NativeRes.dp(20), 0, NativeRes.dp(20), 0);
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(NativeRes.dp(20));
        g.setColor(0x00000000);
        g.setStroke(Math.max(2, NativeRes.dp(1)), M3.OUTLINE);
        t.setBackground(g);
        t.setClickable(true);
        t.setOnClickListener(l);
        return t;
    }
}
