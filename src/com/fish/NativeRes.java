package com.fish;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.drawable.Drawable;
import android.util.TypedValue;

/**
 * Lumix Lab 原生视觉参数的运行时读取器。
 *
 * 参数来源不是拍脑袋：由 aapt2 dump resources 从原厂 Lab APK 里挖出来
 * （labpack/evidence/res_dump_utf8.txt），再按设备实际配置取用：
 *
 *   color/base_background            #000000  页面底色
 *   color/base_content               #1A1A1A  标题栏 / 卡片底色
 *   color/gray_l10                   #1A1A1A  卡片底色
 *   color/base_select                #FFDD00  品牌黄（强调色）
 *   color/dark_theme_text_main       #E5FFFFFF 主文字
 *   color/dark_theme_text_sub        #99E4E4E4 次文字
 *   color/color_60_gray_l100         #99FFFFFF 更弱的文字
 *   color/gray_l45                   #707070  1px 分隔线
 *   color/base_warning               #F04E4E  警告
 *   color/base_widget / gray_l60     #999999
 *
 * 尺寸全部来自原厂 dimens_* / text_*，它们以 360dp 设计宽为基值，
 * 在不同 sw 宽度上按 sw/360 等比放大（本机 sw800dp → ×2.222）：
 *   标题栏高 = dimens_47 (47) ；返回图标 dimens_30 (30) + marginTop dimens_11 (11) + marginBottom dimens_6 (6)
 *   卡片圆角 dimens_10 (10)、卡片内边距 dimens_16 (16)、页面左右边距 dimens_12 (12)
 *   分隔线 dimens_1 (1)、SeekBar 高度 dimens_42 (42)
 *   字号 text_11 / text_13 / text_15 / text_16 / text_20
 *
 * 运行时优先用 getIdentifier 取原厂资源（得到本机实际 px），取不到才退回上面的基值，
 * 这样在任何尺寸的设备上都能和原生页面同比例。
 */
public final class NativeRes {

    /** 运行时主题色：由 Material 3「风格 A 暗色影像工作台」色板写入。 */
    public static int C_BG      = 0xFF0E1014;
    public static int C_BAR     = 0xFF14171D;
    public static int C_CARD    = 0xFF181B22;
    public static int C_ACCENT  = 0xFFE5B84B;
    public static int C_TXT     = 0xFFF2F4F7;
    public static int C_TXT_SUB = 0xFF9BA3B0;
    public static int C_TXT_60  = 0x999BA3B0;
    public static int C_LINE    = 0xFF2A2F3B;
    public static int C_WARN    = 0xFFE56B6F;
    public static int C_GRAY15  = 0xFF15181F;
    public static int C_GRAY20  = 0xFF20242E;
    public static int C_GRAY60  = 0xFF4C5361;
    public static int C_POP     = 0xFFF2F4F7;
    public static final int C_BLACK   = 0xFF000000;
    public static final int C_WHITE   = 0xFFFFFFFF;

    /** 360dp 设计宽（原厂 dimens/text 的基准） */
    private static final float DESIGN_W = 360f;

    private static Context app;
    private static Resources res;
    private static float scale = 0f;
    private static float density = 2f;
    private static float scaledDensity = 2f;

    private NativeRes() { }

    public static synchronized void init(Context c) {
        if (c == null) return;
        try { com.fish.lumixhub.M3.init(c); } catch (Throwable ignored) { }
        applyTheme();
        if (scale > 0) return;
        try {
            app = c.getApplicationContext();
            res = app.getResources();
            android.util.DisplayMetrics dm = res.getDisplayMetrics();
            density = dm.density <= 0 ? 2f : dm.density;
            scaledDensity = dm.scaledDensity <= 0 ? density : dm.scaledDensity;
            float wDp = dm.widthPixels / density;
            scale = wDp / DESIGN_W;
            if (scale < 1f) scale = 1f;
            // 大屏平板不再按宽度无限放大：13sp 在 800dp 平板上会被放到 29sp，
            // 按钮和字都失真。封顶 1.25，接近 Material 的原生比例。
            if (scale > 1.25f) scale = 1.25f;
            if (scale > 4f) scale = 4f;
        } catch (Throwable t) {
            scale = 1.75f;   // 兜底（约 630dp 宽平板）
        }
    }

    /** 把 Material 3 暗色工作台色板同步到旧版页面的 NativeRes 色板。 */
    private static void applyTheme() {
        try {
            C_BG = com.fish.lumixhub.M3.BG;
            C_BAR = com.fish.lumixhub.M3.SURFACE;
            C_CARD = com.fish.lumixhub.M3.SURFACE_CONTAINER;
            C_ACCENT = com.fish.lumixhub.M3.PRIMARY;
            C_TXT = com.fish.lumixhub.M3.ON_SURFACE;
            C_TXT_SUB = com.fish.lumixhub.M3.ON_SURFACE_VARIANT;
            C_TXT_60 = (com.fish.lumixhub.M3.ON_SURFACE_VARIANT & 0x00FFFFFF) | 0x99000000;
            C_LINE = com.fish.lumixhub.M3.OUTLINE_VARIANT;
            C_WARN = com.fish.lumixhub.M3.ERROR;
            C_GRAY15 = com.fish.lumixhub.M3.SURFACE_CONTAINER_LOW;
            C_GRAY20 = com.fish.lumixhub.M3.SURFACE_CONTAINER_HIGH;
            C_GRAY60 = com.fish.lumixhub.M3.OUTLINE;
            C_POP = com.fish.lumixhub.M3.ON_SURFACE;
        } catch (Throwable ignored) { }
    }

    /** 设备缩放比：本机 sw800dp → 2.222 */
    public static float scale() { return scale <= 0 ? 1.75f : scale; }

    /** 设计 dp → 实际 px（乘缩放比） */
    public static int dp(float designDp) {
        return (int) (designDp * scale() * density + 0.5f);
    }

    /** 设计 sp → 实际 px（乘缩放比） */
    public static int spPx(float designSp) {
        return (int) (designSp * scale() * scaledDensity + 0.5f);
    }

    /** 设计 sp → 直接给 TextView.setTextSize(COMPLEX_UNIT_SP) 用 */
    public static float sp(float designSp) {
        return designSp * scale();
    }

    // ---------------- 原厂资源读取 ----------------

    private static int id(String name, String type) {
        try {
            if (res == null) return 0;
            int i = res.getIdentifier(name, type, app == null ? "com.panasonic.jp.lumixlab" : app.getPackageName());
            return i;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 原厂 dimens_* 的基值（360dp 设计值），取不到时返回 fallback */
    public static int dimen(String name, int fallbackDesign) {
        try {
            int i = id(name, "dimen");
            if (i > 0) return res.getDimensionPixelSize(i);
        } catch (Throwable ignored) { }
        return dp(fallbackDesign);
    }

    /** 原厂 text_* 字号（px）。注意原厂把它声明成 sp，getDimensionPixelSize 已按字体缩放换算 */
    public static int textPx(String name, float fallbackDesignSp) {
        try {
            int i = id(name, "dimen");
            if (i > 0) return res.getDimensionPixelSize(i);
        } catch (Throwable ignored) { }
        return spPx(fallbackDesignSp);
    }

    /** 原厂颜色，取不到用兜底 */
    public static int color(String name, int fallback) {
        try {
            int i = id(name, "color");
            if (i > 0) return res.getColor(i);
        } catch (Throwable ignored) { }
        return fallback;
    }

    /** 原厂 drawable（返回箭头 PNG / 卡片圆角 shape / SeekBar thumb 等） */
    public static Drawable drawable(String name) {
        try {
            int i = id(name, "drawable");
            if (i > 0) return res.getDrawable(i, null);
        } catch (Throwable ignored) { }
        return null;
    }

    // ---------------- 常用尺寸快捷方式（单位：设计 dp/sp） ----------------

    /** 标题栏高度：原厂 dimens_47 */
    public static int barH() { return dimen("dimens_47", 47); }
    /** 标题栏返回图标：原厂 dimens_30 */
    public static int backIcon() { return dimen("dimens_30", 30); }
    /** 卡片圆角：原厂 dimens_10 */
    public static int radius() { return dimen("dimens_10", 10); }
    /** 页面左右边距：原厂 dimens_12 */
    public static int pagePad() { return dimen("dimens_12", 12); }
    /** 卡片内边距：原厂 dimens_16 */
    public static int cardPad() { return dimen("dimens_16", 16); }
    /** 分隔线：原厂 dimens_1 */
    public static int line() { return Math.max(1, dimen("dimens_1", 1)); }

    /** ColorStateList 单色（避免 android.content.res.ColorStateList 的额外导入） */
    public static android.content.res.ColorStateList tint(int color) {
        return android.content.res.ColorStateList.valueOf(color);
    }

    /** 通用：TextView 样式 */
    public static android.widget.TextView text(Context c, String s, int colorPx, float spDesign) {
        android.widget.TextView t = new android.widget.TextView(c);
        t.setText(s);
        t.setTextColor(colorPx);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, spPx(spDesign));
        return t;
    }

    /** 原生胶囊按钮底：实心（主）/描边（次） */
    public static android.graphics.drawable.GradientDrawable pill(int fill, int stroke, int heightPx) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(heightPx / 2f);
        if (stroke != 0) g.setStroke(Math.max(1, (int) (1 * scale() * density)), stroke);
        return g;
    }
}
