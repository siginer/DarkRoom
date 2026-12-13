package com.fish.lumixhub;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * darkroom 的 Material 3 设计系统（纯平台 API 实现，无第三方依赖）。
 *
 * 视觉方向：风格 B「纯黑专业工作台」。
 *   - 单一固定暗色色板：纯黑画布 + 分层深灰卡片 + 近白主操作色；
 *     金色退场，只保留 M3.WARM 一个语义暖色用于闪光 / 曝光标记。
 *     不再跟随系统浅色模式，避免「黑底黑字」的割裂。
 *   - 字体：M3 type scale（Roboto / sans-serif-medium），label 用 500 字重。
 *   - 形状：M3 shape scale（XS 4 / S 8 / M 12 / L 16 / XL 28 / Full）。
 *   - 动效：见 M3Motion（shared axis / fade through / container reveal / fade）。
 *   - 组件：small top app bar、filled / tonal / text button、卡片、状态层水波纹。
 *
 * 约定：所有页面在构建 UI 之前必须已经调用过 init()（NativeRes.init 会代调）。
 */
public final class M3 {

    private static final String PREF = "lumix_hub_settings";
    private static final String K_THEME = "theme_mode"; // 仅为兼容旧设置项保留

    // ---------------- 颜色角色（风格 A · 暗色影像工作台，固定不随系统变化） ----------------
    public static int BG = 0xFF000000;                            // 纯黑画布
    public static int SURFACE = 0xFF0A0B0D;                       // 顶栏 / 导航栏 / 抽屉
    public static int SURFACE_LOW = 0xFF0B0C0E;
    public static int SURFACE_HIGH = 0xFF18191C;
    public static int SURFACE_HIGHEST = 0xFF202226;
    public static int SURFACE_CONTAINER_LOWEST = 0xFF000000;      // 预览画布（与画布同深）
    public static int SURFACE_CONTAINER_LOW = 0xFF0B0C0E;
    public static int SURFACE_CONTAINER = 0xFF111214;             // 主卡片底
    public static int SURFACE_CONTAINER_HIGH = 0xFF18191C;        // 高亮卡片 / 次按钮底
    public static int SURFACE_CONTAINER_HIGHEST = 0xFF202226;     // 图标底 / 输入框底

    public static int PRIMARY = 0xFFF2F3F5;                       // 主操作：近白（不再用金色做主色）
    public static int ON_PRIMARY = 0xFF0A0B0D;                    // 近白上的深黑文字
    public static int PRIMARY_CONTAINER = 0xFF24262B;             // 选中容器
    public static int ON_PRIMARY_CONTAINER = 0xFFF2F3F5;
    public static int SECONDARY = 0xFFB4B9C2;
    public static int ON_SECONDARY = 0xFF101114;
    public static int SECONDARY_CONTAINER = 0xFF1C1E22;
    public static int ON_SECONDARY_CONTAINER = 0xFFD9DCE2;
    public static int TERTIARY = 0xFFB4B9C2;
    public static int ON_TERTIARY = 0xFF101114;
    public static int TERTIARY_CONTAINER = 0xFF1C1E22;
    public static int ON_TERTIARY_CONTAINER = 0xFFD9DCE2;

    public static int ON_SURFACE = 0xFFF2F3F5;                    // 主文字
    public static int ON_SURFACE_VARIANT = 0xFF9DA2AB;            // 次文字
    public static int SURFACE_VARIANT = 0xFF1E2024;
    public static int OUTLINE = 0xFF34373D;
    public static int OUTLINE_VARIANT = 0xFF1F2125;
    public static int ERROR = 0xFFE5484D;
    public static int ON_ERROR = 0xFF1A0506;
    public static int ERROR_CONTAINER = 0xFF2A1012;
    public static int ON_ERROR_CONTAINER = 0xFFFFD5D6;
    public static int INVERSE_SURFACE = 0xFFF2F3F5;
    public static int INVERSE_ON_SURFACE = 0xFF0A0B0D;

    // 语义色：只用于状态，不做装饰
    public static int OK = 0xFF3FB97C;                            // 已连接 / 成功
    public static int WARN = 0xFFD9A441;                          // 注意 / 进行中
    public static int WARM = 0xFFC9A86A;                          // 闪光 / 曝光标记（全应用唯一保留的暖色）
    public static int TEXT_3 = 0xFF6E747E;                        // 三级文字 / 占位 / 禁用
    /**
     * 通道蓝：直方图 / 曲线里的 B 通道专用色。
     *
     * <p>它不属于主题色（RGB 三个通道必须一眼可分，不能跟着语义色走），
     * 但同样只从这里取 —— 以前 HistogramView 和 CurveView 各写死一份同样的字面量。</p>
     */
    public static final int CHANNEL_BLUE = 0xFF5AA9E6;

    // ---------------- 品牌：darkroom ----------------
    /** 正式品牌名。UI 上出现应用名的地方一律走这里，不要再写死旧名。 */
    public static final String BRAND = "DarkRoom";
    /** 品牌副标。 */
    public static final String BRAND_CN = "暗房";
    /** 暗房安全灯红：品牌强调色，只用在 logo / 开屏 / 选中指示等品牌时刻。 */
    public static final int SAFELIGHT = 0xFFE8503C;
    /** 安全灯红的容器色（选中底 / 徽标底）。 */
    public static final int SAFELIGHT_CONTAINER = 0xFF2E100D;
    /** 安全灯红的暗调（描边 / 分隔）。 */
    public static final int SAFELIGHT_DIM = 0xFF5A1D17;

    // ---------------- 形状 / 尺寸 ----------------
    public static final int SHAPE_XS = 4;
    public static final int SHAPE_S = 8;
    public static final int SHAPE_M = 12;
    public static final int SHAPE_L = 16;
    public static final int SHAPE_XL = 28;
    public static final int SHAPE_FULL = 999;

    private static volatile boolean inited;

    private M3() { }

    /** 固定暗色工作台：始终返回 true，调用方不要再按浅色分支取色。 */
    public static boolean isDark() { return true; }

    // ---------------- 主题初始化 ----------------

    public static synchronized void init(Context c) {
        if (c == null) return;
        com.fish.lumixhub.AppSettings.init(c);
        if (inited) return;
        applyWorkspace();
        inited = true;
        android.util.Log.i("M3Theme", "init workspace BG=" + Integer.toHexString(BG)
                + " SURFACE=" + Integer.toHexString(SURFACE)
                + " ON_SURFACE=" + Integer.toHexString(ON_SURFACE)
                + " ON_SURFACE_VARIANT=" + Integer.toHexString(ON_SURFACE_VARIANT)
                + " PRIMARY=" + Integer.toHexString(PRIMARY));
    }

    /** 风格 A 色板：单一暗色，不做浅色回退，也不跟随系统动态取色。 */
    private static void applyWorkspace() {
        BG = 0xFF000000;
        SURFACE = 0xFF0A0B0D;
        SURFACE_LOW = 0xFF0B0C0E;
        SURFACE_HIGH = 0xFF18191C;
        SURFACE_HIGHEST = 0xFF202226;
        SURFACE_CONTAINER_LOWEST = 0xFF000000;
        SURFACE_CONTAINER_LOW = 0xFF0B0C0E;
        SURFACE_CONTAINER = 0xFF111214;
        SURFACE_CONTAINER_HIGH = 0xFF18191C;
        SURFACE_CONTAINER_HIGHEST = 0xFF202226;

        PRIMARY = 0xFFF2F3F5;
        ON_PRIMARY = 0xFF0A0B0D;
        PRIMARY_CONTAINER = 0xFF24262B;
        ON_PRIMARY_CONTAINER = 0xFFF2F3F5;
        SECONDARY = 0xFFB4B9C2;
        ON_SECONDARY = 0xFF101114;
        SECONDARY_CONTAINER = 0xFF1C1E22;
        ON_SECONDARY_CONTAINER = 0xFFD9DCE2;
        TERTIARY = 0xFFB4B9C2;
        ON_TERTIARY = 0xFF101114;
        TERTIARY_CONTAINER = 0xFF1C1E22;
        ON_TERTIARY_CONTAINER = 0xFFD9DCE2;

        ON_SURFACE = 0xFFF2F3F5;
        ON_SURFACE_VARIANT = 0xFF9DA2AB;
        SURFACE_VARIANT = 0xFF1E2024;
        OUTLINE = 0xFF34373D;
        OUTLINE_VARIANT = 0xFF1F2125;
        ERROR = 0xFFE5484D;
        ON_ERROR = 0xFF1A0506;
        ERROR_CONTAINER = 0xFF2A1012;
        ON_ERROR_CONTAINER = 0xFFFFD5D6;
        INVERSE_SURFACE = 0xFFF2F3F5;
        INVERSE_ON_SURFACE = 0xFF0A0B0D;

        OK = 0xFF3FB97C;
        WARN = 0xFFD9A441;
        WARM = 0xFFC9A86A;
        TEXT_3 = 0xFF6E747E;
    }

    /** 外观模式：仅为兼容旧设置项保留，界面上不再生效（固定暗色）。 */
    public static int themeMode(Context c) {
        try {
            return c.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(K_THEME, 2);
        } catch (Throwable t) { return 2; }
    }

    public static void setThemeMode(Context c, int mode) {
        try {
            c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putInt(K_THEME, mode).apply();
        } catch (Throwable ignored) { }
        inited = false;
    }

    // ---------------- 尺寸 / 字体 ----------------

    public static int dp(Context c, float v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }

    public static int dp(View v, float size) { return dp(v.getContext(), size); }

    public static TextView text(Context c, String s, float sp, int color, boolean medium) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif", medium ? Typeface.BOLD : Typeface.NORMAL));
        t.setIncludeFontPadding(false);
        if (sp >= 28f) t.setLetterSpacing(-0.01f);
        return t;
    }

    // type scale：display / headline / title / body / label
    public static TextView display(Context c, String s) { return text(c, s, 36, ON_SURFACE, false); }
    public static TextView headline(Context c, String s) { return text(c, s, 32, ON_SURFACE, false); }
    public static TextView titleLarge(Context c, String s) { return text(c, s, 22, ON_SURFACE, false); }
    public static TextView title(Context c, String s) { return text(c, s, 16, ON_SURFACE, true); }
    public static TextView body(Context c, String s) { return text(c, s, 14, ON_SURFACE_VARIANT, false); }
    public static TextView bodySmall(Context c, String s) { return text(c, s, 12, ON_SURFACE_VARIANT, false); }
    public static TextView label(Context c, String s) { return text(c, s, 12, ON_SURFACE_VARIANT, true); }
    public static TextView labelLarge(Context c, String s) { return text(c, s, 14, ON_SURFACE, true); }

    // ---------------- 形状 / 状态层 ----------------

    public static GradientDrawable shape(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusDp * 2.6f);
        return g;
    }

    public static GradientDrawable rounded(Context c, int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        return g;
    }

    /** M3 组件会忽略调用方传的 rippleColor，统一用 onSurface 12% 状态层，浅/深色都正确。 */
    public static int stateLayer(int base) {
        return (base & 0x00FFFFFF) | 0x1F000000;
    }

    public static RippleDrawable ripple(Context c, int color, float radiusDp, int rippleColor) {
        GradientDrawable mask = rounded(c, 0xFFFFFFFF, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(stateLayer(ON_SURFACE)),
                rounded(c, color, radiusDp), mask);
    }

    /** M3 filled card：默认主卡片底 + 1dp 细描边，暗色下更有层次。 */
    public static LinearLayout card(Context c, int color, float radiusDp) {
        LinearLayout v = new LinearLayout(c);
        v.setOrientation(LinearLayout.VERTICAL);
        int bg = color == 0 ? SURFACE_CONTAINER : color;
        int radius = radiusDp <= 0 ? SHAPE_M : (int) radiusDp;
        v.setBackground(rippleStroked(c, bg, radius, OUTLINE_VARIANT));
        v.setClipToOutline(true);
        return v;
    }

    /** 带 1dp 描边的状态层背景。 */
    public static RippleDrawable rippleStroked(Context c, int color, float radiusDp, int strokeColor) {
        GradientDrawable mask = rounded(c, 0xFFFFFFFF, radiusDp);
        GradientDrawable fill = rounded(c, color, radiusDp);
        if (strokeColor != 0) fill.setStroke(Math.max(1, dp(c, 1)), strokeColor);
        return new RippleDrawable(ColorStateList.valueOf(stateLayer(ON_SURFACE)), fill, mask);
    }

    // ---------------- M3 按钮 ----------------

    public static TextView filledButton(Context c, String s, View.OnClickListener l) {
        TextView t = text(c, s, 14, ON_PRIMARY, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 24), 0, dp(c, 24), 0);
        t.setBackground(buttonBg(PRIMARY, dp(c, 20), M3.stateLayer(ON_PRIMARY), OUTLINE_VARIANT, false));
        t.setClickable(true);
        t.setOnClickListener(l);
        return t;
    }

    public static TextView tonalButton(Context c, String s, View.OnClickListener l) {
        TextView t = text(c, s, 14, ON_SECONDARY_CONTAINER, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 24), 0, dp(c, 24), 0);
        t.setBackground(buttonBg(SECONDARY_CONTAINER, dp(c, 20), M3.stateLayer(ON_SECONDARY_CONTAINER), OUTLINE_VARIANT, false));
        t.setClickable(true);
        t.setOnClickListener(l);
        return t;
    }

    public static TextView outlinedButton(Context c, String s, View.OnClickListener l) {
        TextView t = text(c, s, 14, PRIMARY, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 24), 0, dp(c, 24), 0);
        t.setBackground(buttonBg(0x00000000, dp(c, 20), M3.stateLayer(PRIMARY), OUTLINE, true));
        t.setClickable(true);
        t.setOnClickListener(l);
        return t;
    }

    public static TextView textButton(Context c, String s, View.OnClickListener l) {
        TextView t = text(c, s, 14, PRIMARY, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 12), dp(c, 8), dp(c, 12), dp(c, 8));
        t.setBackground(buttonBg(0x00000000, dp(c, 20), M3.stateLayer(PRIMARY), 0, false));
        t.setClickable(true);
        t.setOnClickListener(l);
        return t;
    }

    private static RippleDrawable buttonBg(int fill, float radiusDp, int ripple, int stroke, boolean outlined) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(fill);
        // 用 dp→px 需要 Context；这里以像素近似：调用处传的是 dp 值，统一按密度换算一次
        float px = radiusDp;
        bg.setCornerRadius(px);
        if (outlined) bg.setStroke(2, stroke);
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.RECTANGLE);
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(px);
        return new RippleDrawable(ColorStateList.valueOf(ripple), bg, mask);
    }

    // ---------------- M3 small top app bar ----------------

    /** 状态栏原始高度（px）：优先读窗口 inset，取不到退回系统 dimens，再退回 24dp。 */
    public static int statusBarHeight(Context c) {
        int h = 0;
        try {
            Activity a = c instanceof Activity ? (Activity) c : null;
            if (a != null && a.getWindow() != null) {
                android.view.WindowInsets wi = a.getWindow().getDecorView().getRootWindowInsets();
                if (wi != null) h = wi.getSystemWindowInsetTop();
            }
        } catch (Throwable ignored) { }
        if (h <= 0) {
            try {
                int id = c.getResources().getIdentifier("status_bar_height", "dimen", "android");
                if (id > 0) h = c.getResources().getDimensionPixelSize(id);
            } catch (Throwable ignored) { }
        }
        return h > 0 ? h : dp(c, 24);
    }

    /**
     * 当前窗口真正压到内容上用掉的安全边距（px）。
     *
     * 非 edge-to-edge 时 android.R.id.content 本身已经在状态栏下方（y≈44px），
     * 这时再补一个 statusBarHeight 会算两遍，顶栏会凭空高出一截。
     * 这里用「状态栏高度 - 内容区顶部偏移」得到实际缺口，只有真被压住时才补。
     */
    public static int statusBarInset(Context c) {
        int raw = statusBarHeight(c);
        if (!(c instanceof Activity)) return raw;
        try {
            Activity a = (Activity) c;
            View content = a.findViewById(android.R.id.content);
            View decor = a.getWindow() == null ? null : a.getWindow().getDecorView();
            if (content != null && decor != null && content.getHeight() > 0) {
                int[] cl = new int[2];
                int[] dl = new int[2];
                content.getLocationOnScreen(cl);
                decor.getLocationOnScreen(dl);
                int contentTop = Math.max(0, cl[1] - dl[1]);
                return Math.max(0, raw - contentTop);
            }
        } catch (Throwable ignored) { }
        // 还没完成布局时按「窗口已让开状态栏」处理，避免首帧多出一截空白
        return 0;
    }

    /** 含状态栏安全边距的标准顶栏总高度：有效 inset + 56dp 内容高。 */
    public static int topBarHeight(Context c) {
        return statusBarInset(c) + dp(c, 56);
    }

    public static LinearLayout topBar(Activity a, String title, final Runnable back) {
        LinearLayout bar = new LinearLayout(a);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(a, 4), 0, dp(a, 8), 0);
        bar.setBackgroundColor(BG);

        FrameLayout backBox = new FrameLayout(a);
        backBox.setBackground(ripple(a, 0x00000000, 24, 0));
        backBox.setClickable(true);
        backBox.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (back != null) back.run(); }
        });
        M3Icon ic = new M3Icon(a, M3Icon.BACK);
        ic.setColor(ON_SURFACE);
        backBox.addView(ic, new FrameLayout.LayoutParams(dp(a, 24), dp(a, 24), Gravity.CENTER));
        bar.addView(backBox, new LinearLayout.LayoutParams(dp(a, 48), dp(a, 48)));

        TextView t = text(a, title, 22, ON_SURFACE, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
        lp.leftMargin = dp(a, 4);
        bar.addView(t, lp);
        return bar;
    }

    /**
     * 含状态栏安全边距的顶栏：高度 = statusBarHeight + 56dp，背景 SURFACE。
     * 用在需要自己处理顶部安全区的页面（相册 / 编辑器），避免顶栏被状态栏遮挡。
     */
    public static LinearLayout topBarWithInset(Activity a, String title, final Runnable back) {
        int contentH = dp(a, 56);
        LinearLayout bar = new LinearLayout(a);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(a, 4), statusBarInset(a), dp(a, 8), 0);
        bar.setMinimumHeight(topBarHeight(a));
        bar.setBackgroundColor(SURFACE);

        FrameLayout backBox = new FrameLayout(a);
        backBox.setBackground(ripple(a, 0x00000000, 24, 0));
        backBox.setClickable(true);
        backBox.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (back != null) back.run(); }
        });
        M3Icon ic = new M3Icon(a, M3Icon.BACK);
        ic.setColor(ON_SURFACE);
        backBox.addView(ic, new FrameLayout.LayoutParams(dp(a, 24), dp(a, 24), Gravity.CENTER));
        bar.addView(backBox, new LinearLayout.LayoutParams(dp(a, 48), contentH));

        TextView t = text(a, title, 22, ON_SURFACE, false);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, contentH, 1f);
        lp.leftMargin = dp(a, 4);
        bar.addView(t, lp);
        return bar;
    }

    // ---------------- 旋转重排 ----------------

    /**
     * 页面根实现它：屏幕方向变了之后由 MainActivity 统一回调，页面就地按新方向重排。
     *
     * <p>历史问题：manifest 里只声明了 orientation|screenSize，平板旋转时 screenLayout 也会变，
     * 系统直接重建 Activity —— 打开着的页面（正在调色的照片）连同状态一起消失。
     * 现在把旋转相关的配置全部交给应用自己处理：不重建 Activity，页面就地重排，
     * 既不丢状态，也不会出现「按旧方向排好的布局被新方向裁掉」。</p>
     */
    public interface Rotatable { void onRotated(); }

    private static final java.util.WeakHashMap<View, Rotatable> ROTATABLE =
            new java.util.WeakHashMap<View, Rotatable>();

    /** 页面把自己的根视图和重排回调登记进来。 */
    public static void setRotatable(View pageRoot, Rotatable r) {
        if (pageRoot == null || r == null) return;
        try { ROTATABLE.put(pageRoot, r); } catch (Throwable ignored) { }
    }

    public static void clearRotatable(View pageRoot) {
        if (pageRoot == null) return;
        try { ROTATABLE.remove(pageRoot); } catch (Throwable ignored) { }
    }

    /**
     * Activity 销毁时整表清空。
     *
     * <p>注册表是 {@code WeakHashMap<View, Rotatable>}，而回调（value）通常会强引用页面实例、
     * 页面实例又强引用 root（key）—— 形成自引用，条目不会自己失效。页面关闭时都会调
     * {@link #clearRotatable}，但漏调就会让整棵视图树常驻；这里在 onDestroy 兜一次底。</p>
     */
    public static void clearAllRotatable() {
        try { ROTATABLE.clear(); } catch (Throwable ignored) { }
    }

    /** 屏幕方向变了：让 content 里每一层页面按新方向就地重排（自上而下）。 */
    public static void dispatchRotated(Activity a) {
        if (a == null) return;
        try {
            ViewGroup content = (ViewGroup) a.findViewById(android.R.id.content);
            if (content == null) return;
            for (int i = content.getChildCount() - 1; i >= 0; i--) {
                View c = content.getChildAt(i);
                if (c == null) continue;
                Rotatable r = ROTATABLE.get(c);
                if (r == null) continue;
                try {
                    r.onRotated();
                } catch (Throwable t) {
                    Diag.log("ui", "旋转重排失败：" + c.getClass().getSimpleName() + " " + t);
                }
            }
        } catch (Throwable ignored) { }
    }

    // ---------------- 动效（委托 M3Motion） ----------------

    public static void enter(View v) { M3Motion.pageIn(v); }

    public static void enterStagger(View[] views, long startDelayMs) {
        M3Motion.stagger(views, startDelayMs);
    }

    public static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    /** 页面退出（shared axis 反向），结束后执行 end。 */
    public static void exit(View root, Runnable end) { M3Motion.pageOut(root, end); }

    /**
     * 页面退出动画后从父布局移除；parent 为空时什么都不做。
     *
     * <p>★ 这里必须带兜底：`pageOut` 用的是 `withEndAction` 摘视图，而
     * `ViewPropertyAnimator.cancel()` **不会**执行 endAction（`pageIn` / `pageOut`
     * 开头都会 cancel 一次）。一旦这个动画被别人取消，endAction 就永久丢失 ——
     * 页面以 alpha≈0 留在 content 里，变成一个**透明全屏层**，
     * 之后点屏幕上任何地方都不会有反应（用户看到的正是「图库/灯光/LUT/人像/HDR 全都点不开」）。
     * 所以 400ms 后无条件再摘一次，保证它一定消失。</p>
     */
    public static void exitAndRemove(final View root) {
        if (root == null) return;
        final ViewGroup p = (ViewGroup) root.getParent();
        if (p == null) return;
        final boolean[] done = new boolean[1];
        M3Motion.pageOut(root, new Runnable() {
            @Override public void run() {
                if (done[0]) return;
                done[0] = true;
                try { p.removeView(root); } catch (Throwable ignored) { }
            }
        });
        // 兜底：动画被 cancel / 页面所在窗口被切走时，endAction 可能永远不回来
        root.postDelayed(new Runnable() {
            @Override public void run() {
                if (done[0]) return;
                done[0] = true;
                try {
                    root.animate().cancel();
                    root.setAlpha(0f);
                    p.removeView(root);
                    Diag.log("ui", "退场动画没跑完，已强制摘除残留页面（防止透明层压住界面）");
                } catch (Throwable ignored) { }
            }
        }, 400);
    }

    /**
     * 给 Activity 的 content 装一个「页面布局兜底」。
     *
     * <p>真机上出现过：连上相机后，页面已经 addView 成功、visibility/alpha 都正常，
     * 但 getWidth/getHeight 一直是 0×0，用户看到的就是“所有功能都打不开”。
     * 这里在每次挂入新页面时检查一次；仍然 0×0 就按 content 的实际尺寸强制
     * measure/layout 一次，先保证页面可见可点，不等下一次 WindowTraversal。</p>
     */
    public static void installPageLayoutGuard(Activity a, final View mainRoot) {
        if (a == null) return;
        try {
            final ViewGroup content = (ViewGroup) a.findViewById(android.R.id.content);
            if (content == null) return;
            content.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
                @Override public void onChildViewAdded(View parent, View child) {
                    if (child == null || child == mainRoot) return;
                    if ("lumix-hud".equals(child.getTag())) return;
                    try { child.bringToFront(); } catch (Throwable ignored) { }
                    ensurePageLayout(child, "add");
                }
                @Override public void onChildViewRemoved(View parent, View child) { }
            });
        } catch (Throwable t) {
            Diag.log("ui", "安装页面布局兜底失败：" + t);
        }
    }

    /** 页面根视图如果一直没有被父布局测量，强制按父尺寸测一次。 */
    public static void ensurePageLayout(final View page, final String where) {
        if (page == null) return;
        final Runnable check = new Runnable() {
            @Override public void run() {
                try {
                    if (page.getParent() == null) return;
                    if (page.getWidth() > 0 && page.getHeight() > 0) return;
                    ViewParent vp = page.getParent();
                    if (!(vp instanceof ViewGroup)) return;
                    ViewGroup p = (ViewGroup) vp;
                    int w = p.getWidth(), h = p.getHeight();
                    if (w <= 0 || h <= 0) return;
                    ViewGroup.LayoutParams lp = page.getLayoutParams();
                    if (lp == null || lp.width != ViewGroup.LayoutParams.MATCH_PARENT
                            || lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
                        page.setLayoutParams(new FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT));
                    }
                    page.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
                    page.layout(0, 0, w, h);
                    p.requestLayout();
                    Diag.log("ui", "页面根视图 0×0，已强制布局（" + where + "）："
                            + page.getClass().getSimpleName() + " → " + w + "×" + h);
                } catch (Throwable t) {
                    Diag.log("ui", "强制页面布局失败（" + where + "）：" + t);
                }
            }
        };
        page.post(check);
        page.postDelayed(check, 260);
        page.postDelayed(check, 900);
    }

    // 正在入场 / 淡入的视图保护期：sweepGhostPages 不能把它们当成僵死页面删掉。
    private static final java.util.WeakHashMap<View, Long> GRACE = new java.util.WeakHashMap<View, Long>();

    /** 标记一个视图正在做入场 / 淡入动画，保护期内不会被 sweepGhostPages 误删。 */
    public static void markAnimating(View v, long protectMs) {
        if (v == null) return;
        try {
            GRACE.put(v, android.os.SystemClock.uptimeMillis() + Math.max(0, protectMs));
        } catch (Throwable ignored) { }
    }

    public static boolean isAnimating(View v) {
        if (v == null) return false;
        try {
            Long until = GRACE.get(v);
            return until != null && until > android.os.SystemClock.uptimeMillis();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 把 content 里 alpha≈0 的僵死页面清掉：它们看不见，却会吃掉所有点击。 */
    public static void sweepGhostPages(Activity a) {
        if (a == null) return;
        try {
            ViewGroup content = (ViewGroup) a.findViewById(android.R.id.content);
            if (content == null) return;
            // 第 0 个是 MainActivity 自己的根视图（setContentView 的那个），永远别动它
            for (int i = content.getChildCount() - 1; i >= 1; i--) {
                View c = content.getChildAt(i);
                if (c == null) continue;
                // 正在入场 / 淡入的页面与提示条：alpha 此刻本来就是 0，删掉等于把正在打开的页面摘掉
                if (isAnimating(c)) continue;
                // MainActivity 自己的根视图也是 content 的子视图，它永远 alpha=1，不受影响
                if (c.getAlpha() < 0.05f) {
                    try {
                        c.animate().cancel();
                        content.removeView(c);
                        Diag.log("ui", "清掉一个 alpha=" + c.getAlpha() + " 的僵死页面");
                    } catch (Throwable ignored) { }
                }
            }
        } catch (Throwable ignored) { }
    }

    /**
     * 把 content 里每一层"页面"的真实状态写进 diag.log。
     *
     * <p>排查"点了没反应"时最缺的就是这个：页面明明 addView 成功了，但用户看不见、
     * 点不到。日志里只有 open() 成功，看不出它是不是 alpha=0、高 0 像素、
     * 被 elevation 更高的兄弟盖住、或者干脆排在 MainActivity 根视图下面。</p>
     *
     * @param where 触发点标记，方便在日志里对应是哪一次点击
     */
    public static void dumpContent(Activity a, String where) {
        if (a == null) return;
        try {
            ViewGroup content = (ViewGroup) a.findViewById(android.R.id.content);
            if (content == null) { Diag.log("tree", where + " content=null"); return; }
            int n = content.getChildCount();
            StringBuilder sb = new StringBuilder();
            sb.append(where).append(" content 子视图=").append(n);
            for (int i = 0; i < n; i++) {
                View c = content.getChildAt(i);
                if (c == null) { sb.append(" | #").append(i).append("=null"); continue; }
                sb.append(" | #").append(i).append(' ')
                  .append(c.getClass().getSimpleName())
                  .append(" vis=").append(c.getVisibility() == View.VISIBLE ? "V"
                          : c.getVisibility() == View.INVISIBLE ? "I" : "G")
                  .append(" a=").append(Math.round(c.getAlpha() * 100) / 100f)
                  .append(" sz=").append(c.getWidth()).append('x').append(c.getHeight())
                  .append(" xy=").append(Math.round(c.getX())).append(',').append(Math.round(c.getY()))
                  .append(" trX=").append(Math.round(c.getTranslationX()))
                  .append(" trY=").append(Math.round(c.getTranslationY()))
                  .append(" el=").append(c.getElevation())
                  .append(" clk=").append(c.isClickable() ? 1 : 0);
            }
            Diag.log("tree", sb.toString());
            // 顺带记一帧"上一次绘制有没有真的发生"
            Diag.log("tree", where + " content 尺寸=" + content.getWidth() + "x" + content.getHeight()
                    + " 窗口焦点=" + (a.hasWindowFocus() ? 1 : 0));
        } catch (Throwable t) {
            Diag.log("tree", where + " dump 失败：" + t);
        }
    }
}
