package com.fish.lumixhub;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;

/**
 * 弹层：对话框 / 底部面板 / 页内提示条。
 *
 * 全部用 {@link Ui} 的组件自绘，不依赖系统主题 —— 系统 AlertDialog 在暗色页面里会弹出浅色框，
 * 视觉割裂（0.5.44 的风险清单里记过这一条）。
 */
public final class UiDialog {

    private UiDialog() { }

    public interface OnPick { void onPicked(int index); }
    public interface OnText { void onText(String s); }

    private static WeakReference<View> lastSnack;

    // ---------------- 对话框 ----------------

    /** 纯提示：只有「知道了」。 */
    public static void info(Activity a, String title, String msg) {
        confirm(a, title, msg, "知道了", null, null, null);
    }

    /**
     * 帮助弹窗：与 {@link #info} 同风格，但正文包在限高 ScrollView 里（最高约屏高 60%），
     * 长说明不会顶出屏幕。给「?」按钮和页面级帮助用。
     */
    public static void help(Activity a, String title, String msg) {
        if (!usable(a)) return;
        final Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout box = Ui.vbox(a);
        box.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGH, Ui.R_XL));
        int p = Ui.dp(a, Ui.S6);
        box.setPadding(p, p, p, Ui.dp(a, Ui.S5));

        if (title != null && title.length() > 0) {
            box.addView(Ui.text(a, title, 18, M3.ON_SURFACE, true), new LinearLayout.LayoutParams(-1, -2));
        }
        if (msg != null && msg.length() > 0) {
            TextView m = Ui.text(a, msg, 14, M3.ON_SURFACE_VARIANT, false);
            m.setLineSpacing(Ui.dp(a, 3), 1f);
            int maxH = (int) (a.getResources().getDisplayMetrics().heightPixels * 0.6f);
            MaxScrollView sv = new MaxScrollView(a, maxH);
            sv.setVerticalScrollBarEnabled(false);
            sv.addView(m, new ScrollView.LayoutParams(-1, -2));
            box.addView(sv, Ui.lpMargin(a, -1, -2, 0,
                    title == null || title.isEmpty() ? 0 : Ui.S3, 0, 0));
        }

        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        TextView pos = Ui.button(a, "知道了", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { d.dismiss(); }
        });
        row.addView(pos, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        box.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S5, 0, 0));

        showCentered(a, d, box);
    }

    /** 限高 ScrollView：内容不足时按内容高，超过 maxH 才滚动。 */
    private static final class MaxScrollView extends ScrollView {
        private final int maxH;
        MaxScrollView(Context c, int maxH) { super(c); this.maxH = maxH; }
        @Override protected void onMeasure(int wSpec, int hSpec) {
            super.onMeasure(wSpec, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST));
        }
    }

    /** 确认框：正/负按钮可为空（为空则不显示）。 */
    public static void confirm(Activity a, String title, String msg,
                               String posText, final Runnable onPos,
                               String negText, final Runnable onNeg) {
        if (!usable(a)) return;
        final Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout box = Ui.vbox(a);
        box.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGH, Ui.R_XL));
        int p = Ui.dp(a, Ui.S6);
        box.setPadding(p, p, p, Ui.dp(a, Ui.S5));

        if (title != null && title.length() > 0) {
            TextView t = Ui.text(a, title, 18, M3.ON_SURFACE, true);
            box.addView(t, new LinearLayout.LayoutParams(-1, -2));
        }
        if (msg != null && msg.length() > 0) {
            TextView m = Ui.text(a, msg, 14, M3.ON_SURFACE_VARIANT, false);
            m.setLineSpacing(Ui.dp(a, 3), 1f);
            box.addView(m, Ui.lpMargin(a, -1, -2, 0, title == null || title.isEmpty() ? 0 : Ui.S3, 0, 0));
        }

        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        if (negText != null && negText.length() > 0) {
            TextView neg = Ui.button(a, negText, Ui.BTN_TEXT, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    d.dismiss();
                    if (onNeg != null) onNeg.run();
                }
            });
            row.addView(neg, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), 0, 0, Ui.S2, 0));
        }
        if (posText != null && posText.length() > 0) {
            TextView pos = Ui.button(a, posText, Ui.BTN_PRIMARY, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    d.dismiss();
                    if (onPos != null) onPos.run();
                }
            });
            row.addView(pos, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        }
        box.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S5, 0, 0));

        showCentered(a, d, box);
    }

    /** 单行输入框。 */
    public static void input(Activity a, String title, String hint, String def, final OnText onOk) {
        if (!usable(a)) return;
        final Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout box = Ui.vbox(a);
        box.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGH, Ui.R_XL));
        int p = Ui.dp(a, Ui.S6);
        box.setPadding(p, p, p, Ui.dp(a, Ui.S5));

        if (title != null && title.length() > 0) {
            box.addView(Ui.text(a, title, 18, M3.ON_SURFACE, true),
                    new LinearLayout.LayoutParams(-1, -2));
        }

        final EditText et = new EditText(a);
        et.setText(def == null ? "" : def);
        et.setHint(hint == null ? "" : hint);
        et.setTextColor(M3.ON_SURFACE);
        et.setHintTextColor(M3.TEXT_3);
        et.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_M));
        et.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3));
        box.addView(et, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));

        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        TextView neg = Ui.button(a, "取消", Ui.BTN_TEXT, new View.OnClickListener() {
            @Override public void onClick(View v) { d.dismiss(); }
        });
        row.addView(neg, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), 0, 0, Ui.S2, 0));
        TextView pos = Ui.button(a, "确定", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) {
                String s = et.getText() == null ? "" : et.getText().toString().trim();
                d.dismiss();
                if (onOk != null) onOk.onText(s);
            }
        });
        row.addView(pos, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        box.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S5, 0, 0));

        showCentered(a, d, box);
    }

    /**
     * 自定义内容弹窗：标题 + 调用方给的 View + 正/负按钮。
     * 用于日期选择、选片列表这类标准对话框装不下的内容。
     */
    public static void custom(Activity a, String title, View content,
                              String posText, final Runnable onPos,
                              String negText, final Runnable onNeg) {
        if (!usable(a) || content == null) return;
        final Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout box = Ui.vbox(a);
        box.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGH, Ui.R_XL));
        int p = Ui.dp(a, Ui.S6);
        box.setPadding(p, p, p, Ui.dp(a, Ui.S5));

        if (title != null && title.length() > 0) {
            box.addView(Ui.text(a, title, 18, M3.ON_SURFACE, true),
                    new LinearLayout.LayoutParams(-1, -2));
        }
        box.addView(content, Ui.lpMargin(a, -1, -2, 0, title == null || title.isEmpty() ? 0 : Ui.S4, 0, 0));

        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        if (negText != null && negText.length() > 0) {
            TextView neg = Ui.button(a, negText, Ui.BTN_TEXT, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    d.dismiss();
                    if (onNeg != null) onNeg.run();
                }
            });
            row.addView(neg, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), 0, 0, Ui.S2, 0));
        }
        if (posText != null && posText.length() > 0) {
            TextView pos = Ui.button(a, posText, Ui.BTN_PRIMARY, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    d.dismiss();
                    if (onPos != null) onPos.run();
                }
            });
            row.addView(pos, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        }
        box.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S5, 0, 0));

        showCentered(a, d, box);
    }

    // ---------------- 底部面板 ----------------

    /** 底部选择面板：标题 + 若干行。icons 可为 null。 */
    public static void sheet(Activity a, String title, final String[] items, int[] icons, final OnPick cb) {
        if (!usable(a) || items == null || items.length == 0) return;
        final Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout box = Ui.vbox(a);
        GradientDrawable g = new GradientDrawable();
        g.setColor(M3.SURFACE_CONTAINER);
        float r = Ui.dp(a, Ui.R_XL);
        g.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        box.setBackground(g);
        box.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S6));

        View handle = new View(a);
        GradientDrawable hg = new GradientDrawable();
        hg.setColor(M3.OUTLINE);
        hg.setCornerRadius(Ui.dp(a, 2));
        handle.setBackground(hg);
        LinearLayout handleWrap = Ui.vbox(a);
        handleWrap.setGravity(Gravity.CENTER_HORIZONTAL);
        handleWrap.addView(handle, new LinearLayout.LayoutParams(Ui.dp(a, 36), Ui.dp(a, 4)));
        box.addView(handleWrap, new LinearLayout.LayoutParams(-1, -2));

        if (title != null && title.length() > 0) {
            box.addView(Ui.text(a, title, 16, M3.ON_SURFACE, true),
                    Ui.lpMargin(a, -1, -2, Ui.S2, Ui.S4, Ui.S2, Ui.S2));
        }

        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            int icon = icons != null && i < icons.length ? icons[i] : -1;
            LinearLayout r2 = Ui.row(a, icon, items[i], null, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    d.dismiss();
                    if (cb != null) cb.onPicked(idx);
                }
            });
            box.addView(r2, new LinearLayout.LayoutParams(-1, -2));
        }

        d.setContentView(box);
        d.setCanceledOnTouchOutside(true);
        try {
            d.show();
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(0x00000000));
                w.setGravity(Gravity.BOTTOM);
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.dimAmount = 0.6f;
                w.setAttributes(lp);
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            }
        } catch (Throwable ignored) { }
    }

    /**
     * 可滚动的底部选择面板：候选很多（ISO 档位、画幅框）时用，避免整列超出屏幕。
     *
     * <p>语义与 {@link #sheet} 完全一致 —— 点一行就关闭并回调下标 —— 只是内容包在
     * 限高（屏幕 60%）的 ScrollView 里。</p>
     */
    public static void scrollSheet(Activity a, String title, final String[] items, int[] icons, final OnPick cb) {
        if (!usable(a) || items == null || items.length == 0) return;
        final Dialog d = new Dialog(a);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout box = Ui.vbox(a);
        GradientDrawable g = new GradientDrawable();
        g.setColor(M3.SURFACE_CONTAINER);
        float r = Ui.dp(a, Ui.R_XL);
        g.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        box.setBackground(g);
        box.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S6));

        View handle = new View(a);
        GradientDrawable hg = new GradientDrawable();
        hg.setColor(M3.OUTLINE);
        hg.setCornerRadius(Ui.dp(a, 2));
        handle.setBackground(hg);
        LinearLayout handleWrap = Ui.vbox(a);
        handleWrap.setGravity(Gravity.CENTER_HORIZONTAL);
        handleWrap.addView(handle, new LinearLayout.LayoutParams(Ui.dp(a, 36), Ui.dp(a, 4)));
        box.addView(handleWrap, new LinearLayout.LayoutParams(-1, -2));

        if (title != null && title.length() > 0) {
            box.addView(Ui.text(a, title, 16, M3.ON_SURFACE, true),
                    Ui.lpMargin(a, -1, -2, Ui.S2, Ui.S4, Ui.S2, Ui.S2));
        }

        LinearLayout list = Ui.vbox(a);
        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            int icon = icons != null && i < icons.length ? icons[i] : -1;
            LinearLayout row = Ui.row(a, icon, items[i], null, new View.OnClickListener() {
                @Override public void onClick(View v) {
                    d.dismiss();
                    if (cb != null) cb.onPicked(idx);
                }
            });
            list.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }

        ScrollView sv = new ScrollView(a);
        sv.setVerticalScrollBarEnabled(false);
        sv.addView(list, new ScrollView.LayoutParams(-1, -2));
        int maxH = (int) (a.getResources().getDisplayMetrics().heightPixels * 0.6f);
        box.addView(sv, new LinearLayout.LayoutParams(-1, maxH));

        d.setContentView(box);
        d.setCanceledOnTouchOutside(true);
        try {
            d.show();
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(0x00000000));
                w.setGravity(Gravity.BOTTOM);
                w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.dimAmount = 0.6f;
                w.setAttributes(lp);
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            }
        } catch (Throwable ignored) { }
    }

    // ---------------- 页内提示条 ----------------

    /** 页内提示条（暗色胶囊，2.4 秒自动消失）。比系统 Toast 更贴合主题。 */
    public static void snack(Activity a, String msg) {
        if (!usable(a) || msg == null || msg.length() == 0) return;
        try {
            ViewGroup content = (ViewGroup) a.findViewById(android.R.id.content);
            if (content == null) { toast(a, msg); return; }

            View old = lastSnack == null ? null : lastSnack.get();
            if (old != null && old.getParent() == content) content.removeView(old);

            final TextView t = Ui.text(a, msg, 14, M3.ON_SURFACE, false);
            t.setBackground(Ui.bg(a, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_BTN));
            t.setPadding(Ui.dp(a, 18), Ui.dp(a, Ui.S3), Ui.dp(a, 18), Ui.dp(a, Ui.S3));
            t.setTag("lumix-hud");   // 与 TransferHud 一致：首页触摸闸门会跳过它
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2,
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            lp.bottomMargin = Ui.dp(a, 104);
            content.addView(t, lp);
            lastSnack = new WeakReference<View>(t);
            M3.markAnimating(t, 800);

            t.setAlpha(0f);
            t.setTranslationY(Ui.dp(a, 12));
            t.animate().alpha(1f).translationY(0f).setDuration(200).start();
            t.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        t.animate().alpha(0f).setDuration(160).withEndAction(new Runnable() {
                            @Override public void run() {
                                try {
                                    ViewGroup p = (ViewGroup) t.getParent();
                                    if (p != null) p.removeView(t);
                                } catch (Throwable ignored) { }
                            }
                        }).start();
                    } catch (Throwable ignored) { }
                }
            }, 2400);
        } catch (Throwable t) {
            toast(a, msg);
        }
    }

    /** 系统 Toast（后台线程或拿不到 Activity 时兜底）。 */
    public static void toast(Context c, String msg) {
        try {
            Toast.makeText(c, msg, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) { }
    }

    // ---------------- 内部 ----------------

    private static boolean usable(Activity a) {
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }

    private static void showCentered(Activity a, final Dialog d, View content) {
        d.setContentView(content);
        d.setCanceledOnTouchOutside(true);
        try {
            d.show();
            Window w = d.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(0x00000000));
                int screenW = a.getResources().getDisplayMetrics().widthPixels;
                int maxW = Ui.dp(a, 420);
                w.setLayout(Math.min(maxW, (int) (screenW * 0.92f)), WindowManager.LayoutParams.WRAP_CONTENT);
                w.setGravity(Gravity.CENTER);
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.dimAmount = 0.6f;
                w.setAttributes(lp);
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            }
        } catch (Throwable ignored) { }
    }
}
