package com.fish.lumixhub;

import android.app.Activity;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 开屏：纯黑底 + 漂移极光（{@link SplashAurora}）+ DarkRoom 光圈标识 + 字标 + 一道展开的细线 + 英文副标。
 *
 * <p>光圈叶片从合拢张开、字标上浮淡入、细线从中心向两侧展开，随后英文副标与中文副标依次浮现，
 * 约 1.45 秒后整体淡出；点一下可立刻跳过。窗口底色本身也是纯黑（AppTheme），
 * 所以从桌面图标到开屏不会闪白。</p>
 *
 * <p>字标与首页头部共用 {@link Wordmark}，光圈与导航栏、Hero 水印共用 {@link BrandMark}，
 * 品牌在全应用出现的位置几何完全一致。</p>
 */
public final class Splash {

    private Splash() { }

    /** 英文副标：与中文「暗房 · 显影 · 精修」一一对应，全大写 + 大字距。 */
    private static final String TAG_EN = "CAPTURE · DEVELOP · RETOUCH";
    private static final String TAG_CN = M3.BRAND_CN + " · 显影 · 精修";

    public static void show(final Activity a) {
        if (a == null) return;
        try {
            final ViewGroup content = (ViewGroup) a.findViewById(android.R.id.content);
            if (content == null) return;

            final FrameLayout layer = new FrameLayout(a);
            layer.setBackgroundColor(M3.BG);
            layer.setClickable(true);
            layer.setFocusable(true);
            // 页面守卫不把它当页面处理（不会被 bringToFront / 强制布局）
            layer.setTag("lumix-hud");

            // 极光底：恢复自 LumixFlash 1.19 的漂移光晕，垫在光圈与字标后面
            final SplashAurora aurora = new SplashAurora(a);
            layer.addView(aurora, new FrameLayout.LayoutParams(-1, -1));

            LinearLayout box = Ui.vbox(a);
            box.setGravity(Gravity.CENTER);

            final BrandMark mark = new BrandMark(a);
            mark.ringScale(0.30f);
            mark.setOpen(0f);
            int size = Ui.dp(a, 116);
            box.addView(mark, new LinearLayout.LayoutParams(size, size));

            final Wordmark word = new Wordmark(a).size(34f).tracking(0.10f).light(true);
            box.addView(word, Ui.lpMargin(a, -2, -2, 0, Ui.S5, 0, 0));

            // 一道从中心展开的细线：把字标和副标分开，也是唯一的中性装饰
            final View rule = new View(a);
            rule.setBackgroundColor(M3.OUTLINE);
            int ruleW = Ui.dp(a, 132);
            rule.setPivotX(ruleW / 2f);
            box.addView(rule, Ui.lpMargin(a, ruleW, Math.max(1, Ui.dp(a, 1)), 0, Ui.S4, 0, 0));

            final TextView tagEn = Ui.text(a, TAG_EN, 11, M3.TEXT_3, false);
            tagEn.setLetterSpacing(0.30f);
            box.addView(tagEn, Ui.lpMargin(a, -2, -2, 0, Ui.S4, 0, 0));

            final TextView tagCn = Ui.text(a, TAG_CN, 12, M3.TEXT_3, false);
            tagCn.setLetterSpacing(0.14f);
            box.addView(tagCn, Ui.lpMargin(a, -2, -2, 0, Ui.S2, 0, 0));

            layer.addView(box, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            content.addView(layer, new FrameLayout.LayoutParams(-1, -1));
            aurora.start();
            M3.markAnimating(layer, 2900);

            mark.setAlpha(0f);
            mark.setScaleX(0.72f);
            mark.setScaleY(0.72f);
            mark.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(520).setInterpolator(M3Motion.EMPH_DECEL).start();

            final long t0 = android.os.SystemClock.uptimeMillis();
            final Runnable open = new Runnable() {
                @Override public void run() {
                    long el = android.os.SystemClock.uptimeMillis() - t0;
                    float p = Math.min(1f, el / 620f);
                    float e = 1f - (1f - p) * (1f - p) * (1f - p);
                    mark.setOpen(e);
                    mark.setSpin(-38f * (1f - e));
                    if (p < 1f) layer.postDelayed(this, 16);
                }
            };
            layer.post(open);

            word.setAlpha(0f);
            word.setTranslationY(Ui.dp(a, 12));
            word.animate().alpha(1f).translationY(0f)
                    .setStartDelay(260).setDuration(420)
                    .setInterpolator(M3Motion.EMPH_DECEL).start();

            rule.setScaleX(0f);
            rule.animate().scaleX(1f)
                    .setStartDelay(420).setDuration(460)
                    .setInterpolator(M3Motion.EMPH_DECEL).start();

            tagEn.setAlpha(0f);
            tagEn.animate().alpha(1f).setStartDelay(520).setDuration(360).start();
            tagCn.setAlpha(0f);
            tagCn.animate().alpha(1f).setStartDelay(620).setDuration(360).start();

            final Runnable out = new Runnable() {
                private boolean done;

                @Override public void run() {
                    if (done) return;
                    done = true;
                    try {
                        layer.animate().cancel();
                        layer.animate().alpha(0f).setDuration(360)
                                .setInterpolator(M3Motion.EMPH_ACCEL)
                                .withEndAction(new Runnable() {
                                    @Override public void run() { remove(layer); }
                                }).start();
                        // 动画被取消时 endAction 不会回来，补一次兜底摘除
                        layer.postDelayed(new Runnable() {
                            @Override public void run() { remove(layer); }
                        }, 480);
                    } catch (Throwable t) {
                        remove(layer);
                    }
                }
            };
            // 1.9 秒：比原来多留 0.45 秒，让极光漂移有时间被看见（点一下仍然立刻跳过）
            layer.postDelayed(out, 1900);
            layer.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { out.run(); }
            });
        } catch (Throwable t) {
            Diag.log("ui", "开屏失败：" + t);
        }
    }

    private static void remove(View v) {
        try {
            ViewGroup p = (ViewGroup) v.getParent();
            if (p != null) p.removeView(v);
        } catch (Throwable ignored) { }
    }
}
