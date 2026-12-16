package com.fish.lumixhub;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

/**
 * darkroom 组件层（风格 B · 纯黑专业工作台）。
 *
 * 设计原则：
 *   1. 颜色只从 {@link M3} 取，不写死色值；语义色（OK / WARN / ERROR / WARM）只用于状态。
 *   2. 尺寸只走间距刻度 {@link #S1}..{@link #S7} 与圆角 {@link #R_S}..{@link #R_XL}。
 *   3. 可点击元素最小 44dp，列表行 56dp；数值读数用 {@link #num}（等宽数字）。
 *   4. 页面根必须 clickable，接住触摸，避免事件穿透到下层页面。
 *
 * 页面改造时优先用这里的组件，不要再手写 GradientDrawable / 颜色常量。
 */
public final class Ui {

    private Ui() { }

    // ---------------- 刻度 ----------------

    /** 间距刻度（dp）：4 / 8 / 12 / 16 / 20 / 24 / 32。 */
    public static final int S1 = 4, S2 = 8, S3 = 12, S4 = 16, S5 = 20, S6 = 24, S7 = 32;
    /** 圆角刻度（dp）。 */
    public static final int R_S = 8, R_M = 12, R_L = 16, R_XL = 24;
    /** 最小可点击尺寸（dp）。 */
    public static final int TOUCH = 44;

    // 按钮样式
    public static final int BTN_PRIMARY = 0;    // 近白实心：页面唯一主操作
    public static final int BTN_SECONDARY = 1;  // 深灰实心：次操作
    public static final int BTN_GHOST = 2;      // 描边：并列操作
    public static final int BTN_TEXT = 3;       // 纯文字：低权重操作
    public static final int BTN_DANGER = 4;     // 危险操作

    // 语义色调
    public static final int TONE_NEUTRAL = 0;
    public static final int TONE_OK = 1;
    public static final int TONE_WARN = 2;
    public static final int TONE_ERR = 3;
    public static final int TONE_WARM = 4;

    public interface OnSlider { void onChanged(int value, boolean fromUser); }
    public interface OnSeg { void onSelected(int index); }

    // ---------------- 基础 ----------------

    public static int dp(Context c, float v) { return M3.dp(c, v); }
    public static int dp(Context c, int v) { return M3.dp(c, v); }

    /** 给颜色加透明度（0..1）。 */
    public static int alpha(int color, float a) {
        int aa = (int) (Math.max(0f, Math.min(1f, a)) * 255 + 0.5f);
        return (color & 0x00FFFFFF) | (aa << 24);
    }

    public static int toneColor(int tone) {
        switch (tone) {
            case TONE_OK: return M3.OK;
            case TONE_WARN: return M3.WARN;
            case TONE_ERR: return M3.ERROR;
            case TONE_WARM: return M3.WARM;
            default: return M3.TEXT_3;
        }
    }

    // ---------------- 文本 ----------------

    public static TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        t.setIncludeFontPadding(false);
        return t;
    }

    /** 页面主标题（仅首页 / 空状态用）。 */
    public static TextView h1(Context c, String s) {
        TextView t = text(c, s, 30, M3.ON_SURFACE, false);
        t.setLetterSpacing(-0.01f);
        return t;
    }

    /** 区块标题。 */
    public static TextView h2(Context c, String s) { return text(c, s, 22, M3.ON_SURFACE, false); }

    /** 卡片标题 / 列表主文案。 */
    public static TextView h3(Context c, String s) { return text(c, s, 17, M3.ON_SURFACE, true); }

    /** 正文说明。 */
    public static TextView body(Context c, String s) { return text(c, s, 14, M3.ON_SURFACE_VARIANT, false); }

    /** 次级说明 / 辅助文字。 */
    public static TextView caption(Context c, String s) { return text(c, s, 12, M3.ON_SURFACE_VARIANT, false); }

    /** 分组小标签（11sp、加粗、字距拉开、三级文字色）。 */
    public static TextView label(Context c, String s) {
        TextView t = text(c, s, 11, M3.TEXT_3, true);
        t.setLetterSpacing(0.08f);
        return t;
    }

    /** 数值读数：等宽数字，避免数值跳动时文字抖动。 */
    public static TextView num(Context c, String s, float sp, int color) {
        TextView t = text(c, s, sp, color, true);
        try { t.setFontFeatureSettings("tnum"); } catch (Throwable ignored) { }
        return t;
    }

    public static TextView oneLine(TextView t) {
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    /** 分组标题：自带上下间距，直接 addView 到纵向容器即可。 */
    public static TextView sectionTitle(Context c, String s) {
        TextView t = label(c, s);
        // 品牌标记：每个分组标题前一道安全灯红竖条，全应用统一
        t.setCompoundDrawables(safelightTick(c), null, null, null);
        t.setCompoundDrawablePadding(dp(c, S2));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(c, S6);
        lp.bottomMargin = dp(c, S3);
        t.setLayoutParams(lp);
        return t;
    }

    /** 品牌标记：3dp × 12dp 的安全灯红竖条（分组标题前缀）。 */
    public static android.graphics.drawable.Drawable safelightTick(Context c) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(M3.SAFELIGHT);
        g.setCornerRadius(dp(c, 2));
        g.setBounds(0, 0, Math.max(1, dp(c, 3)), dp(c, 12));
        return g;
    }

    // ---------------- 容器 ----------------

    public static LinearLayout vbox(Context c) {
        LinearLayout v = new LinearLayout(c);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }

    public static LinearLayout hbox(Context c) {
        LinearLayout h = new LinearLayout(c);
        h.setOrientation(LinearLayout.HORIZONTAL);
        h.setGravity(Gravity.CENTER_VERTICAL);
        return h;
    }

    public static LinearLayout.LayoutParams lp(int w, int h) { return new LinearLayout.LayoutParams(w, h); }

    public static LinearLayout.LayoutParams lp(int w, int h, int weight) {
        return new LinearLayout.LayoutParams(w, h, weight);
    }

    /** 带四边外边距（dp）的 LayoutParams。 */
    public static LinearLayout.LayoutParams lpMargin(Context c, int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.leftMargin = dp(c, l);
        lp.topMargin = dp(c, t);
        lp.rightMargin = dp(c, r);
        lp.bottomMargin = dp(c, b);
        return lp;
    }

    /** 带权重（float）的 LayoutParams。 */
    public static LinearLayout.LayoutParams lpWeight(int w, int h, float weight) {
        return new LinearLayout.LayoutParams(w, h, weight);
    }

    /** 带权重（float）与四边外边距（dp）的 LayoutParams。 */
    public static LinearLayout.LayoutParams lpWeight(Context c, int w, int h, float weight,
                                                     int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h, weight);
        lp.leftMargin = dp(c, l);
        lp.topMargin = dp(c, t);
        lp.rightMargin = dp(c, r);
        lp.bottomMargin = dp(c, b);
        return lp;
    }

    private static GradientDrawable fill(Context c, int color, float radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        if (stroke != 0) g.setStroke(Math.max(1, dp(c, 1)), stroke);
        return g;
    }

    private static RippleDrawable rippleFill(Context c, int color, float radiusDp, int stroke) {
        return new RippleDrawable(ColorStateList.valueOf(M3.stateLayer(M3.ON_SURFACE)),
                fill(c, color, radiusDp, stroke), fill(c, 0xFFFFFFFF, radiusDp, 0));
    }

    /** 纯色圆角背景（带 1dp 细描边）。 */
    public static GradientDrawable bg(Context c, int color, float radiusDp) {
        return fill(c, color, radiusDp, M3.OUTLINE_VARIANT);
    }

    /** 卡片：可指定描边色（0 表示不描边）。 */
    public static LinearLayout card(Context c, int fill, int radiusDp, int padDp, int strokeColor) {
        LinearLayout v = vbox(c);
        v.setBackground(fill(c, fill, radiusDp, strokeColor));
        v.setClipToOutline(true);
        int p = dp(c, padDp);
        v.setPadding(p, p, p, p);
        return v;
    }

    /** 可点击卡片：可指定描边色（0 表示不描边）。 */
    public static LinearLayout clickCard(Context c, int fill, int radiusDp, int padDp, int strokeColor,
                                          View.OnClickListener l) {
        LinearLayout v = vbox(c);
        v.setBackground(rippleFill(c, fill, radiusDp, strokeColor));
        v.setClipToOutline(true);
        int p = dp(c, padDp);
        v.setPadding(p, p, p, p);
        v.setClickable(true);
        v.setFocusable(true);
        if (l != null) v.setOnClickListener(l);
        M3Motion.pressFeedback(v);
        return v;
    }

    /** 静态卡片：surface 底 + 细描边 + 16dp 圆角 + 16dp 内边距。 */
    public static LinearLayout card(Context c) { return card(c, M3.SURFACE_CONTAINER, R_L, S4); }

    public static LinearLayout card(Context c, int fill, int radiusDp, int padDp) {
        LinearLayout v = vbox(c);
        v.setBackground(fill(c, fill, radiusDp, M3.OUTLINE_VARIANT));
        v.setClipToOutline(true);
        int p = dp(c, padDp);
        v.setPadding(p, p, p, p);
        return v;
    }

    /** 可点击卡片：带水波纹与按下缩放。 */
    public static LinearLayout clickCard(Context c, View.OnClickListener l) {
        return clickCard(c, M3.SURFACE_CONTAINER, R_L, S4, l);
    }

    public static LinearLayout clickCard(Context c, int fill, int radiusDp, int padDp, View.OnClickListener l) {
        LinearLayout v = vbox(c);
        v.setBackground(rippleFill(c, fill, radiusDp, M3.OUTLINE_VARIANT));
        v.setClipToOutline(true);
        int p = dp(c, padDp);
        v.setPadding(p, p, p, p);
        v.setClickable(true);
        v.setFocusable(true);
        if (l != null) v.setOnClickListener(l);
        M3Motion.pressFeedback(v);
        return v;
    }

    /**
     * 可点击的 FrameLayout 卡片：整卡水波纹 + 圆角裁切。
     *
     * <p>与 {@link #clickCard} 的区别：它是 FrameLayout，可以叠放「水印 / 装饰层」，
     * 而且 {@code setClipToOutline(true)} 会把**所有子视图**都裁到卡片圆角里，
     * 装饰层超出卡片也不会漏到圆角外面。</p>
     */
    public static FrameLayout clickFrame(Context c, int fillColor, float radiusDp, int padDp,
                                         View.OnClickListener l) {
        FrameLayout f = new FrameLayout(c);
        f.setBackground(rippleFill(c, fillColor, radiusDp, M3.OUTLINE_VARIANT));
        f.setClipToOutline(true);
        int p = dp(c, padDp);
        f.setPadding(p, p, p, p);
        f.setClickable(true);
        f.setFocusable(true);
        if (l != null) f.setOnClickListener(l);
        M3Motion.pressFeedback(f);
        return f;
    }

    /**
     * 可点击卡片，底色是自上而下的轻微渐变（顶部受光、底部沉下去），层次比纯色卡片好。
     * 仍带 1dp 描边、水波纹、按下缩放与圆角裁切。
     */
    public static LinearLayout clickCardGradient(Context c, int topColor, int bottomColor,
                                                 float radiusDp, int padDp, View.OnClickListener l) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{topColor, bottomColor});
        g.setCornerRadius(dp(c, radiusDp));
        g.setStroke(Math.max(1, dp(c, 1)), M3.OUTLINE_VARIANT);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(c, radiusDp));
        LinearLayout v = vbox(c);
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(M3.stateLayer(M3.ON_SURFACE)), g, mask));
        v.setClipToOutline(true);
        int p = dp(c, padDp);
        v.setPadding(p, p, p, p);
        v.setClickable(true);
        v.setFocusable(true);
        if (l != null) v.setOnClickListener(l);
        M3Motion.pressFeedback(v);
        return v;
    }

    /** 纵向间距。 */
    public static View gap(Context c, int dpValue) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(c, dpValue)));
        return v;
    }

    /** 1dp 分隔线。 */
    public static View hairline(Context c) {
        View v = new View(c);
        v.setBackgroundColor(M3.OUTLINE_VARIANT);
        v.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(1, dp(c, 1))));
        return v;
    }

    /** 竖向 1dp 分隔线（用于横向并排的按钮之间）。 */
    public static View vline(Context c, int heightDp) {
        View v = new View(c);
        v.setBackgroundColor(M3.OUTLINE_VARIANT);
        v.setLayoutParams(new LinearLayout.LayoutParams(Math.max(1, dp(c, 1)), dp(c, heightDp)));
        return v;
    }

    // ---------------- 页面骨架 ----------------

    /**
     * 页面根：纯黑底 + clickable。
     * 页面根必须自己接住触摸，否则点在空白处会穿透到下层页面（历史上出现过「一次点开四层」）。
     */
    public static LinearLayout page(Context c) {
        LinearLayout v = vbox(c);
        v.setBackgroundColor(M3.BG);
        v.setClickable(true);
        v.setFocusable(true);
        return v;
    }

    /** 顶栏：返回 + 标题 + 右侧动作区。 */
    public static final class AppBar {
        public final LinearLayout view;
        public final LinearLayout actions;
        public final TextView title;
        AppBar(LinearLayout view, LinearLayout actions, TextView title) {
            this.view = view; this.actions = actions; this.title = title;
        }
        public void setTitle(String s) { title.setText(s); }
        /** 右侧加一个图标动作。 */
        public void addIcon(int iconType, View.OnClickListener l) {
            actions.addView(iconButton(view.getContext(), iconType, M3.ON_SURFACE, l),
                    new LinearLayout.LayoutParams(dp(view.getContext(), 44), dp(view.getContext(), 44)));
        }
        /** 右侧加一个文字动作。 */
        public void addText(String s, View.OnClickListener l) {
            actions.addView(textAction(view.getContext(), s, l),
                    new LinearLayout.LayoutParams(-2, dp(view.getContext(), 44)));
        }
    }

    public static AppBar appBar(Activity a, String title, final Runnable back) {
        LinearLayout bar = new LinearLayout(a);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(M3.BG);
        int inset = M3.statusBarInset(a);
        bar.setPadding(dp(a, 4), inset, dp(a, 8), 0);
        bar.setMinimumHeight(inset + dp(a, 56));

        if (back != null) {
            FrameLayout b = iconButton(a, M3Icon.BACK, M3.ON_SURFACE, new View.OnClickListener() {
                @Override public void onClick(View v) { back.run(); }
            });
            bar.addView(b, new LinearLayout.LayoutParams(dp(a, 48), dp(a, 48)));
        }

        TextView t = text(a, title, 20, M3.ON_SURFACE, false);
        oneLine(t);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
        tlp.leftMargin = dp(a, back != null ? 4 : 12);
        bar.addView(t, tlp);

        LinearLayout actions = hbox(a);
        bar.addView(actions, new LinearLayout.LayoutParams(-2, dp(a, 48)));
        return new AppBar(bar, actions, t);
    }

    /** 标准页面骨架：顶栏 + 可滚动内容列。页面把内容 addView 到 {@code body}。 */
    public static final class Scaffold {
        public final LinearLayout root;
        public final AppBar bar;
        public final ScrollView scroll;
        public final LinearLayout body;
        Scaffold(LinearLayout root, AppBar bar, ScrollView scroll, LinearLayout body) {
            this.root = root; this.bar = bar; this.scroll = scroll; this.body = body;
        }
        public Scaffold add(View v) {
            body.addView(v, new LinearLayout.LayoutParams(-1, -2));
            return this;
        }
        public Scaffold add(View v, int topMarginDp) {
            body.addView(v, lpMargin(body.getContext(), -1, -2, 0, topMarginDp, 0, 0));
            return this;
        }
    }

    public static Scaffold scaffold(Activity a, String title, Runnable back) {
        LinearLayout root = page(a);
        AppBar bar = appBar(a, title, back);
        root.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(a);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        LinearLayout body = vbox(a);
        int pad = dp(a, wide(a) ? S6 : S4);
        body.setPadding(pad, dp(a, S2), pad, dp(a, S7));
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        return new Scaffold(root, bar, scroll, body);
    }

    /**
     * 当前窗口宽度（dp）。
     *
     * <p>★ 统一走 {@code Configuration.screenWidthDp}：它是系统给「当前窗口宽度」的权威值
     * （单位已经是 dp），而 {@code DisplayMetrics.widthPixels} 是像素、还要自己除 density ——
     * density 本身可能随配置变化（分屏、折叠屏、外接屏），除出来就会偏。
     * 页面「就地重排」时所有列数 / 双栏判断都应该走这里，不要各自读 DisplayMetrics。</p>
     */
    public static int screenWidthDp(Context c) {
        try {
            int w = c.getResources().getConfiguration().screenWidthDp;
            if (w > 0) return w;
        } catch (Throwable ignored) { }
        try {
            android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
            return (int) (dm.widthPixels / dm.density + 0.5f);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 当前窗口宽度（px）。需要按像素算列数 / 预览高度时用它，别自己读 DisplayMetrics。 */
    public static int screenWidthPx(Context c) {
        try {
            return c.getResources().getDisplayMetrics().widthPixels;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 当前窗口高度（px）。 */
    public static int screenHeightPx(Context c) {
        try {
            return c.getResources().getDisplayMetrics().heightPixels;
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 是否走平板式宽屏布局（>= 600dp）。
     *
     * <p>不只看传统平板：折叠屏展开后的内屏通常 600–840dp（很多机型展开竖屏宽度不到 720dp），
     * 用 720dp 会把它们当大手机处理。600dp 是 Android 官方的「large/medium 分界」，也是
     * 小尺寸平板与折叠屏内屏的共同下限 —— 展开后左上导航栏、双栏工作台、多列网格等平板
     * 布局都能生效；折叠态外屏一般 360–430dp，仍保持手机单栏布局。窗口尺寸变化时
     * &lt;activity&gt; 已声明 configChanges（含 screenSize/screenLayout/smallestScreenSize），
     * MainActivity 会在 onConfigurationChanged 里重建外壳并让打开中的页面就地重排。</p>
     */
    public static boolean wide(Context c) {
        return screenWidthDp(c) >= 600;
    }

    /**
     * 真正的横屏：窗口宽度大于高度。
     *
     * <p>★ 不要用 {@link #wide} 代替它：这台主力平板竖屏就有 800dp，{@code wide()} 在竖屏
     * 同样返回 true，而竖屏把控制栏塞在右边会把画面挤成一条。凡是「画面 + 控制」这类
     * 要按朝向摆的页面，取向判断一律走这里。</p>
     */
    public static boolean landscape(Context c) {
        return screenWidthPx(c) > screenHeightPx(c);
    }

    /**
     * 控制放侧边（否则放下方）：横屏且够宽。
     *
     * <p>取景 / 遥控这类页面的统一开关：横屏把控制栏放右侧，竖屏（含 800dp 的平板竖屏）
     * 把控制放在画面下方。</p>
     */
    public static boolean sideMode(Context c) {
        return landscape(c) && wide(c);
    }

    /** 内容区最大宽度（dp）：超宽屏不让正文拉得太散。 */
    public static int contentMaxWidth(Context c) {
        return Math.min(screenWidthDp(c), 1120);
    }

    /**
     * 双栏容器：宽屏左右并排，窄屏上下堆叠。
     * leftWeight 为宽屏下左栏占比（0..1）。
     */
    public static LinearLayout panes(Context c, View left, View right, float leftWeight) {
        LinearLayout box = vbox(c);
        if (wide(c)) {
            box.setOrientation(LinearLayout.HORIZONTAL);
            box.setGravity(Gravity.TOP);
            box.addView(left, new LinearLayout.LayoutParams(0, -2, leftWeight));
            box.addView(right, lpMargin(c, 0, -2, S4, 0, 0, 0));
            ((LinearLayout.LayoutParams) right.getLayoutParams()).weight = 1f - leftWeight;
        } else {
            box.addView(left, new LinearLayout.LayoutParams(-1, -2));
            box.addView(right, lpMargin(c, -1, -2, 0, S4, 0, 0));
        }
        return box;
    }

    // ---------------- 图标 ----------------

    public static FrameLayout iconButton(Context c, int type, int color, View.OnClickListener l) {
        FrameLayout box = new FrameLayout(c);
        box.setBackground(new RippleDrawable(ColorStateList.valueOf(M3.stateLayer(M3.ON_SURFACE)),
                null, fill(c, 0xFFFFFFFF, 22, 0)));
        box.setClickable(true);
        box.setFocusable(true);
        if (l != null) box.setOnClickListener(l);
        M3Icon ic = new M3Icon(c, type);
        ic.setColor(color);
        box.addView(ic, new FrameLayout.LayoutParams(dp(c, 22), dp(c, 22), Gravity.CENTER));
        return box;
    }

    /** 顶栏文字动作。 */
    public static TextView textAction(Context c, String s, View.OnClickListener l) {
        TextView t = text(c, s, 14, M3.ON_SURFACE, false);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, S3), 0, dp(c, S3), 0);
        t.setBackground(new RippleDrawable(ColorStateList.valueOf(M3.stateLayer(M3.ON_SURFACE)),
                null, fill(c, 0xFFFFFFFF, 12, 0)));
        t.setClickable(true);
        t.setFocusable(true);
        if (l != null) t.setOnClickListener(l);
        return t;
    }

    /** 圆形图标底：图标占一半尺寸。 */
    public static FrameLayout iconCircle(Context c, int bgColor, int iconColor, int type, int sizeDp) {
        FrameLayout f = new FrameLayout(c);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(bgColor);
        f.setBackground(g);
        M3Icon ic = new M3Icon(c, type);
        ic.setColor(iconColor);
        int is = Math.max(12, Math.round(sizeDp * 0.5f));
        f.addView(ic, new FrameLayout.LayoutParams(dp(c, is), dp(c, is), Gravity.CENTER));
        return f;
    }

    /** 状态圆点：可用 setTone() 改色，不用再自己建 GradientDrawable。 */
    public static final class Dot extends View {
        private int tone;
        public Dot(Context c, int tone, int sizeDp) {
            super(c);
            this.tone = tone;
            setLayoutParams(new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)));
            apply();
        }
        private void apply() {
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(toneColor(tone));
            setBackground(g);
        }
        public void setTone(int t) { tone = t; apply(); }
        public int tone() { return tone; }
    }

    /** 状态圆点。 */
    public static Dot dot(Context c, int tone, int sizeDp) { return new Dot(c, tone, sizeDp); }

    /** 小徽标：语义色 16% 底 + 语义色文字。 */
    public static Badge badge(Context c, String s, int tone) {
        return new Badge(c, s, tone);
    }

    /** 语义徽标：可用 setTone() 在运行期换语义色。 */
    public static final class Badge extends TextView {
        public Badge(Context c, String s, int tone) {
            super(c);
            setText(s);
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            setIncludeFontPadding(false);
            setGravity(Gravity.CENTER);
            setPadding(dp(c, S2), dp(c, 3), dp(c, S2), dp(c, 3));
            setTone(tone);
        }
        public void setTone(int tone) {
            int col = toneColor(tone);
            setTextColor(col);
            GradientDrawable g = new GradientDrawable();
            g.setColor(alpha(col, 0.16f));
            g.setCornerRadius(dp(getContext(), 10));
            setBackground(g);
        }
    }

    // ---------------- 按钮 ----------------

    public static TextView button(Context c, String s, int style, View.OnClickListener l) {
        return button(c, s, style, TOUCH, l);
    }

    public static TextView button(Context c, String s, int style, int heightDp, View.OnClickListener l) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setIncludeFontPadding(false);
        t.setMinHeight(dp(c, heightDp));
        t.setPadding(dp(c, S5), 0, dp(c, S5), 0);

        int fillColor, stroke, ripple, textColor;
        switch (style) {
            case BTN_PRIMARY:
                fillColor = M3.PRIMARY; stroke = 0;
                ripple = M3.stateLayer(M3.ON_PRIMARY); textColor = M3.ON_PRIMARY;
                break;
            case BTN_SECONDARY:
                fillColor = M3.SURFACE_CONTAINER_HIGH; stroke = M3.OUTLINE_VARIANT;
                ripple = M3.stateLayer(M3.ON_SURFACE); textColor = M3.ON_SURFACE;
                break;
            case BTN_GHOST:
                fillColor = 0x00000000; stroke = M3.OUTLINE;
                ripple = M3.stateLayer(M3.ON_SURFACE); textColor = M3.ON_SURFACE;
                break;
            case BTN_TEXT:
                fillColor = 0x00000000; stroke = 0;
                ripple = M3.stateLayer(M3.ON_SURFACE); textColor = M3.ON_SURFACE;
                break;
            case BTN_DANGER:
                fillColor = M3.ERROR_CONTAINER; stroke = 0;
                ripple = M3.stateLayer(M3.ON_ERROR_CONTAINER); textColor = M3.ON_ERROR_CONTAINER;
                break;
            default:
                fillColor = M3.SURFACE_CONTAINER_HIGH; stroke = M3.OUTLINE_VARIANT;
                ripple = M3.stateLayer(M3.ON_SURFACE); textColor = M3.ON_SURFACE;
                break;
        }
        t.setTextColor(textColor);
        t.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple),
                fill(c, fillColor, R_M, stroke), fill(c, 0xFFFFFFFF, R_M, 0)));
        t.setClickable(true);
        t.setFocusable(true);
        if (l != null) t.setOnClickListener(l);
        return t;
    }

    /** 一行等宽按钮：常用于并排的两个操作。 */
    public static LinearLayout buttonRow(Context c, View... buttons) {
        LinearLayout row = hbox(c);
        for (int i = 0; i < buttons.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(c, TOUCH), 1f);
            if (i > 0) lp.leftMargin = dp(c, S3);
            row.addView(buttons[i], lp);
        }
        return row;
    }

    // ---------------- 芯片 / 分段 ----------------

    /** 筛选芯片：选中态用容器色 + 描边，不用金色。 */
    public static Chip chip(Context c, String s, boolean selected) {
        return new Chip(c, s, selected);
    }

    /** 芯片：可用 setOn() 切换选中态（不要用 View.setSelected，它会走视图状态）。 */
    public static final class Chip extends TextView {
        public Chip(Context c, String s, boolean on) {
            super(c);
            setText(s);
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            setIncludeFontPadding(false);
            setGravity(Gravity.CENTER);
            setSingleLine(true);
            setMinHeight(dp(c, 40));
            setPadding(dp(c, 14), 0, dp(c, 14), 0);
            setClickable(true);
            setFocusable(true);
            setOn(on);
        }
        public void setOn(boolean on) {
            setTextColor(on ? M3.ON_SURFACE : M3.ON_SURFACE_VARIANT);
            setTypeface(Typeface.create("sans-serif", on ? Typeface.BOLD : Typeface.NORMAL));
            setBackground(fill(getContext(), on ? M3.PRIMARY_CONTAINER : 0x00000000, 20, M3.OUTLINE));
        }
        public boolean isOn() { return getCurrentTextColor() == M3.ON_SURFACE; }
    }

    /** 横向可滚动的芯片行：芯片不抢焦点，外层滚动不会跳。 */
    public static android.widget.HorizontalScrollView chipScroll(Context c, View... chips) {
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(c);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setClipToPadding(false);
        LinearLayout row = hbox(c);
        for (int i = 0; i < chips.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(c, TOUCH));
            if (i > 0) lp.leftMargin = dp(c, S2);
            row.addView(chips[i], lp);
        }
        hs.addView(row, new android.widget.HorizontalScrollView.LayoutParams(-2, dp(c, TOUCH)));
        return hs;
    }

    /** 圆形图标按钮（带细描边），用于工具条。 */
    public static FrameLayout circleIconButton(Context c, int type, int color, int sizeDp, View.OnClickListener l) {
        FrameLayout box = new FrameLayout(c);
        float r = sizeDp / 2f;
        box.setBackground(new RippleDrawable(ColorStateList.valueOf(M3.stateLayer(M3.ON_SURFACE)),
                fill(c, M3.SURFACE_CONTAINER_HIGH, r, M3.OUTLINE_VARIANT), fill(c, 0xFFFFFFFF, r, 0)));
        box.setClickable(true);
        box.setFocusable(true);
        if (l != null) box.setOnClickListener(l);
        M3Icon ic = new M3Icon(c, type);
        ic.setColor(color);
        int is = Math.max(14, Math.round(sizeDp * 0.5f));
        box.addView(ic, new FrameLayout.LayoutParams(dp(c, is), dp(c, is), Gravity.CENTER));
        return box;
    }

    /** 分段控件：互斥选项（模式切换、档位选择）。 */
    public static final class Segmented {
        public final LinearLayout view;
        private final TextView[] items;
        private final OnSeg cb;
        private int sel;

        public Segmented(Context c, String[] labels, int selected, OnSeg cb) {
            this.cb = cb;
            this.sel = Math.max(0, Math.min(labels.length - 1, selected));
            view = new LinearLayout(c);
            view.setOrientation(LinearLayout.HORIZONTAL);
            view.setBackground(fill(c, M3.SURFACE_CONTAINER, R_M, M3.OUTLINE_VARIANT));
            int p = dp(c, 3);
            view.setPadding(p, p, p, p);
            items = new TextView[labels.length];
            for (int i = 0; i < labels.length; i++) {
                final int idx = i;
                TextView t = text(c, labels[i], 13, M3.ON_SURFACE_VARIANT, false);
                t.setGravity(Gravity.CENTER);
                t.setSingleLine(true);
                t.setMinHeight(dp(c, TOUCH));
                t.setClickable(true);
                t.setFocusable(true);
                t.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (sel == idx) return;
                        select(idx);
                        if (Segmented.this.cb != null) Segmented.this.cb.onSelected(idx);
                    }
                });
                items[i] = t;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(c, TOUCH), 1f);
                view.addView(t, lp);
            }
            apply();
        }

        private void apply() {
            for (int i = 0; i < items.length; i++) {
                boolean on = i == sel;
                items[i].setTextColor(on ? M3.ON_SURFACE : M3.ON_SURFACE_VARIANT);
                items[i].setTypeface(Typeface.create("sans-serif", on ? Typeface.BOLD : Typeface.NORMAL));
                items[i].setBackground(on
                        ? fill(view.getContext(), M3.SURFACE_CONTAINER_HIGHEST, R_S, 0)
                        : null);
            }
        }

        public void select(int i) {
            if (i < 0 || i >= items.length) return;
            sel = i;
            apply();
        }

        public int selected() { return sel; }
    }

    // ---------------- 滑杆 ----------------

    /**
     * 参数滑杆：标题 + 数值读数 +（− / 滑杆 / +）。
     * 步长与范围由调用方给，组件内部按 step 换算进度，避免 0–100 映射误差。
     */
    public static final class Slider {
        public final LinearLayout view;
        private final TextView label;
        private final TextView val;
        private final SeekBar bar;
        private final TextView minus;
        private final TextView plus;
        private final int min, max, step;
        private final String unit;
        private boolean signed;
        private int value;
        private OnSlider cb;

        public Slider(Context c, String labelText, String unit, int min, int max, int step,
                      int value, OnSlider cb) {
            this.min = min;
            this.max = max;
            this.step = Math.max(1, step);
            this.unit = unit == null ? "" : unit;
            this.cb = cb;
            this.value = clamp(value);

            view = vbox(c);

            LinearLayout top = hbox(c);
            label = text(c, labelText, 14, M3.ON_SURFACE, false);
            top.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));
            val = num(c, show(this.value), 15, M3.ON_SURFACE);
            val.setGravity(Gravity.END);
            top.addView(val, new LinearLayout.LayoutParams(-2, -2));
            view.addView(top, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout row = hbox(c);
            minus = stepButton(c, "\u2212", -1);
            plus = stepButton(c, "+", 1);
            bar = new SeekBar(c);
            bar.setMax(Math.max(1, (max - min) / this.step));
            bar.setProgress(pos(this.value));
            try {
                bar.setProgressTintList(ColorStateList.valueOf(M3.PRIMARY));
                bar.setProgressBackgroundTintList(ColorStateList.valueOf(M3.SURFACE_VARIANT));
                bar.setThumbTintList(ColorStateList.valueOf(M3.PRIMARY));
            } catch (Throwable ignored) { }
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                    int v = clamp(min + p * Slider.this.step);
                    if (v == Slider.this.value) return;
                    Slider.this.value = v;
                    val.setText(show(v));
                    if (fromUser && Slider.this.cb != null) Slider.this.cb.onChanged(v, true);
                }
                @Override public void onStartTrackingTouch(SeekBar s) { }
                @Override public void onStopTrackingTouch(SeekBar s) { }
            });
            row.addView(minus, new LinearLayout.LayoutParams(dp(c, TOUCH), dp(c, TOUCH)));
            row.addView(bar, new LinearLayout.LayoutParams(0, dp(c, TOUCH), 1f));
            row.addView(plus, new LinearLayout.LayoutParams(dp(c, TOUCH), dp(c, TOUCH)));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, dp(c, TOUCH));
            rlp.topMargin = dp(c, 2);
            view.addView(row, rlp);
        }

        private TextView stepButton(Context c, String glyph, final int dir) {
            TextView t = text(c, glyph, 18, M3.ON_SURFACE, false);
            t.setGravity(Gravity.CENTER);
            t.setBackground(new RippleDrawable(ColorStateList.valueOf(M3.stateLayer(M3.ON_SURFACE)),
                    null, fill(c, 0xFFFFFFFF, 20, 0)));
            t.setClickable(true);
            t.setFocusable(true);
            t.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    int nv = clamp(Slider.this.value + dir * step);
                    if (nv == Slider.this.value) return;
                    Slider.this.value = nv;
                    bar.setProgress(pos(nv));
                    val.setText(show(nv));
                    if (cb != null) cb.onChanged(nv, true);
                }
            });
            return t;
        }

        private int clamp(int v) { return v < min ? min : (v > max ? max : v); }
        private int pos(int v) { return (clamp(v) - min) / step; }
        private String show(int v) { return (signed && v > 0 ? "+" : "") + v + unit; }

        /** 读数是否带正号（闪光节点这类有正负语义的参数用）。 */
        public void setSigned(boolean s) { signed = s; val.setText(show(value)); }

        /** 程序设值：不触发回调。 */
        public void setValue(int v) {
            value = clamp(v);
            bar.setProgress(pos(value));
            val.setText(show(value));
        }

        public int value() { return value; }

        public void setLabel(String s) { label.setText(s); }

        public void setCallback(OnSlider cb) { this.cb = cb; }

        /** 置灰（不可用但仍可见）。 */
        public void setMuted(boolean muted) {
            view.setAlpha(muted ? 0.45f : 1f);
            bar.setEnabled(!muted);
            minus.setEnabled(!muted);
            plus.setEnabled(!muted);
        }
    }

    // ---------------- 开关行 ----------------

    public static final class SwitchRow {
        public final LinearLayout view;
        public final Switch sw;
        public final TextView title;
        public final TextView sub;

        public SwitchRow(Context c, String titleText, String subText, final boolean checked,
                         final CompoundButton.OnCheckedChangeListener l) {
            view = hbox(c);
            view.setMinimumHeight(dp(c, 56));
            view.setPadding(0, dp(c, S2), 0, dp(c, S2));

            LinearLayout col = vbox(c);
            title = text(c, titleText, 15, M3.ON_SURFACE, false);
            col.addView(title, new LinearLayout.LayoutParams(-1, -2));
            if (subText != null && subText.length() > 0) {
                sub = text(c, subText, 12, M3.ON_SURFACE_VARIANT, false);
                col.addView(sub, lpMargin(c, -1, -2, 0, 2, 0, 0));
            } else {
                sub = null;
            }
            view.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));

            sw = new Switch(c) {
                private boolean fixed;

                @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
                    super.onSizeChanged(w, h, oldw, oldh);
                    if (w <= 0 || fixed) return;
                    fixed = true;
                    // ★ Switch 的滑块位置取决于「轨道宽 − 滑块宽」，而构造时这两个宽度还是 0，
                    //   于是 checked=true 也会把滑块画在最左边、看着像「关」。
                    //   真机实测：设置页「闪光灯控制」「音量键快门」默认值都是 true，却都显示关，
                    //   用户拨一下反而变成关。
                    //   布局完成后摘掉监听器、翻一下再翻回来，逼它按真实宽度重算位置。
                    post(new Runnable() {
                        @Override public void run() {
                            try {
                                setOnCheckedChangeListener(null);
                                boolean now = isChecked();
                                setChecked(!now);
                                setChecked(now);
                            } catch (Throwable ignored) { }
                            try { if (l != null) setOnCheckedChangeListener(l); }
                            catch (Throwable ignored) { }
                        }
                    });
                }
            };
            sw.setChecked(checked);
            try {
                int[][] states = new int[][]{ {android.R.attr.state_checked}, {} };
                // ★ 选中态必须在黑底上一眼可辨：原来滑块用近黑（M3.ON_PRIMARY）、轨道用近白，
                //   真机渲染出来滑块几乎融进背景、轨道发灰，「开」看起来像「关」
                //   （用户把「批量自动美颜 · 开」看成关，就是这么来的）。
                //   改成品牌安全灯红轨道 + 近白滑块。
                sw.setThumbTintList(new ColorStateList(states, new int[]{M3.ON_SURFACE, M3.OUTLINE}));
                sw.setTrackTintList(new ColorStateList(states, new int[]{M3.SAFELIGHT, M3.SURFACE_VARIANT}));
            } catch (Throwable ignored) { }
            // ★ 着色之后再把状态落一次并刷新。
            //   真机实测：新建的 Switch 偶尔会把构造时设的 checked 画成「未选中」——
            //   设置页「闪光灯控制」存的是 true，开关却显示关，拨一下反而变成关。
            //   监听器在这之后才挂，所以这次重设不会误触发回调。
            try {
                sw.setChecked(checked);
                sw.jumpDrawablesToCurrentState();
                sw.invalidate();
            } catch (Throwable ignored) { }
            // ★ Switch 的滑块位置 = 轨道宽 − 滑块宽，而构造时还没测量过，那个宽度是 0 ——
            //   于是 checked=true 也会把滑块画在最左边，看着像「关」。
            //   真机实测：设置页「闪光灯控制」存的是 true，开关却显示关，拨一下反而变成关。
            //   等布局完再落一次状态，位置才正确；值没变所以不会触发监听器。
            try {
                sw.setChecked(checked);
                sw.jumpDrawablesToCurrentState();
            } catch (Throwable ignored) { }
            if (l != null) sw.setOnCheckedChangeListener(l);
            view.addView(sw, new LinearLayout.LayoutParams(-2, -2));

            view.setClickable(true);
            view.setFocusable(true);
            view.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { sw.toggle(); }
            });
        }

        public void setChecked(boolean b) { sw.setChecked(b); }
        public boolean checked() { return sw.isChecked(); }
        public void setSub(String s) { if (sub != null) sub.setText(s); }
    }

    // ---------------- 列表行 ----------------

    /** 列表行：图标 + 主文案 + 副文案 + 右侧箭头。icon 传 -1 表示不要图标。 */
    public static LinearLayout row(Context c, int icon, String titleText, String subText, View.OnClickListener l) {
        LinearLayout r = hbox(c);
        r.setMinimumHeight(dp(c, 56));
        r.setPadding(dp(c, S3), dp(c, S3), dp(c, S3), dp(c, S3));
        r.setBackground(rippleFill(c, 0x00000000, R_M, 0));
        r.setClickable(l != null);
        r.setFocusable(l != null);
        if (l != null) r.setOnClickListener(l);

        if (icon >= 0) {
            r.addView(iconCircle(c, M3.SURFACE_CONTAINER_HIGHEST, M3.ON_SURFACE_VARIANT, icon, 36),
                    lpMargin(c, dp(c, 36), dp(c, 36), 0, 0, S3, 0));
        }

        LinearLayout col = vbox(c);
        TextView t = oneLine(text(c, titleText, 15, M3.ON_SURFACE, false));
        col.addView(t, new LinearLayout.LayoutParams(-1, -2));
        if (subText != null && subText.length() > 0) {
            TextView s = text(c, subText, 12, M3.ON_SURFACE_VARIANT, false);
            col.addView(s, lpMargin(c, -1, -2, 0, 2, 0, 0));
        }
        r.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));

        if (l != null) {
            M3Icon chev = new M3Icon(c, M3Icon.CHEVRON);
            chev.setColor(M3.TEXT_3);
            r.addView(chev, new LinearLayout.LayoutParams(dp(c, 18), dp(c, 18)));
        }
        return r;
    }

    /**
     * 取 {@link #row} 里的副文案 TextView（行没有副文案时返回 null）。
     *
     * <p>行结构固定为「图标? + 文本列 + 箭头」，第一个 LinearLayout 子视图就是文本列，
     * 它的第 2 个子视图是副文案。取景页用它就地刷新读数（网格 / 画幅 / 参数行），
     * 不必为每个会变的行另建一套视图。</p>
     */
    public static TextView rowSub(LinearLayout row) {
        try {
            if (row == null) return null;
            View col = null;
            for (int i = 0; i < row.getChildCount(); i++) {
                View c = row.getChildAt(i);
                if (c instanceof LinearLayout) { col = c; break; }
            }
            if (!(col instanceof LinearLayout)) return null;
            LinearLayout box = (LinearLayout) col;
            if (box.getChildCount() < 2) return null;
            View s = box.getChildAt(1);
            return s instanceof TextView ? (TextView) s : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 键值行：左标签右数值，数值用等宽数字。 */
    public static final class Kv {
        public final LinearLayout view;
        public final TextView k;
        public final TextView v;
        public Kv(Context c, String key, String value) {
            view = hbox(c);
            view.setMinimumHeight(dp(c, 40));
            k = text(c, key, 13, M3.ON_SURFACE_VARIANT, false);
            view.addView(k, new LinearLayout.LayoutParams(0, -2, 1f));
            v = num(c, value, 14, M3.ON_SURFACE);
            v.setGravity(Gravity.END);
            view.addView(v, new LinearLayout.LayoutParams(-2, -2));
        }
        public void set(String value) { v.setText(value); }
    }

    // ---------------- 空状态 / 进度 ----------------

    /** 空状态：图标 + 标题 + 说明 + 可选操作。 */
    public static LinearLayout empty(Context c, int icon, String titleText, String subText,
                                     String actionText, View.OnClickListener l) {
        LinearLayout box = vbox(c);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(c, S6), dp(c, S7), dp(c, S6), dp(c, S7));

        M3Icon ic = new M3Icon(c, icon);
        ic.setColor(M3.TEXT_3);
        box.addView(ic, new LinearLayout.LayoutParams(dp(c, 40), dp(c, 40)));

        TextView t = text(c, titleText, 16, M3.ON_SURFACE, false);
        t.setGravity(Gravity.CENTER);
        box.addView(t, lpMargin(c, -1, -2, 0, S4, 0, 0));

        if (subText != null && subText.length() > 0) {
            TextView s = text(c, subText, 13, M3.ON_SURFACE_VARIANT, false);
            s.setGravity(Gravity.CENTER);
            s.setLineSpacing(dp(c, 3), 1f);
            box.addView(s, lpMargin(c, -1, -2, 0, S2, 0, 0));
        }

        if (actionText != null && l != null) {
            TextView b = button(c, actionText, BTN_GHOST, l);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-2, dp(c, TOUCH));
            blp.topMargin = dp(c, S5);
            box.addView(b, blp);
        }
        return box;
    }

    /** 细进度条（4dp）。 */
    public static ProgressBar progress(Context c, boolean indeterminate) {
        ProgressBar p = new ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal);
        p.setIndeterminate(indeterminate);
        try {
            p.setProgressTintList(ColorStateList.valueOf(M3.PRIMARY));
            p.setProgressBackgroundTintList(ColorStateList.valueOf(M3.SURFACE_VARIANT));
            p.setIndeterminateTintList(ColorStateList.valueOf(M3.PRIMARY));
        } catch (Throwable ignored) { }
        p.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(c, 4)));
        return p;
    }

    /** 区块容器：标题 + 内容卡片，页面里成组使用。 */
    public static LinearLayout group(Context c, String titleText, View content) {
        LinearLayout box = vbox(c);
        if (titleText != null && titleText.length() > 0) {
            box.addView(sectionTitle(c, titleText));
        }
        box.addView(content, new LinearLayout.LayoutParams(-1, -2));
        return box;
    }
}
