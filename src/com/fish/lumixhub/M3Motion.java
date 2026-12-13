package com.fish.lumixhub;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.app.Activity;
import android.graphics.Path;
import android.os.Build;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewAnimationUtils;
import android.view.ViewGroup;
import android.view.animation.Interpolator;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;

/**
 * Material 3 Motion 的实现（Google 官方文档 m3.material.io/styles/motion）。
 *
 * 覆盖官方四套转场：
 *   1. Shared axis（X/Y）—— 页面 push / pop、连接步骤前进后退；位移 + 淡入淡出。
 *   2. Fade through —— 底部导航切换顶层目的地：旧页 90ms 淡出，新页 210ms 淡入 + 92%→100% 缩放。
 *   3. Container transform —— 从卡片/缩略图展开到页面：以起点为圆心的圆形展开 + 缩放（平台 API 近似）。
 *   4. Fade —— 弹窗 / 提示：只做透明度过渡。
 *
 * 另含：列表 stagger 入场、按压缩放反馈、导航指示器 spring。
 * 时长与曲线采用 M3 easing tokens：emphasized / emphasized-decelerate / emphasized-accelerate / standard。
 */
public final class M3Motion {

    public static final int DUR_SHORT4 = 200;
    public static final int DUR_MEDIUM1 = 250;
    public static final int DUR_MEDIUM2 = 300;
    public static final int DUR_LONG1 = 450;

    public static final Interpolator EMPHASIZED = new PathInterpolator(0.2f, 0f, 0f, 1f);
    public static final Interpolator EMPH_DECEL = new PathInterpolator(0.05f, 0.7f, 0.1f, 1f);
    public static final Interpolator EMPH_ACCEL = new PathInterpolator(0.3f, 0f, 0.8f, 0.15f);
    public static final Interpolator STANDARD = new PathInterpolator(0.2f, 0f, 0f, 1f);
    public static final Interpolator SPRING = new OvershootInterpolator(1.2f);

    private M3Motion() { }

    private static int dp(View v, float value) {
        return (int) (value * v.getResources().getDisplayMetrics().density + 0.5f);
    }

    // ---------------- 1. Shared axis ----------------

    /** 页面进入：shared axis X（从右侧 32dp 滑入 + 淡入）。 */
    public static void pageIn(View root) {
        if (root == null) return;
        M3.markAnimating(root, DUR_LONG1 + 800);
        // ★ 页面根必须自己"接住"触摸。
        //   ViewGroup 在子视图返回 false 时会继续把事件派给下面的兄弟视图，
        //   而所有页面都是挂在 content 上的兄弟 —— 页面根不 clickable 的话，
        //   点在空白处就会穿透到下层的页面/首页卡片，"一层层叠着打开"。
        try { root.setClickable(true); root.setFocusable(true); } catch (Throwable ignored) { }
        root.animate().cancel();
        root.setAlpha(0f);
        root.setTranslationX(dp(root, 32));
        root.animate().alpha(1f).translationX(0f)
                .setDuration(DUR_LONG1).setInterpolator(EMPH_DECEL).start();
        // ★ 看门狗：入场动画一旦被取消（比如紧接着又调了一次 pageIn/pageOut），
        //   alpha 会永远停在 0 —— 页面明明加进去了却完全看不见，用户只会说「点不开」。
        //   动画时长 + 余量之后仍近乎透明，就强制拉回可见。
        root.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (root.getParent() != null && root.getAlpha() < 0.9f) {
                        root.animate().cancel();
                        root.setAlpha(1f);
                        root.setTranslationX(0f);
                        Diag.log("ui", "入场动画没跑完，已强制显示页面（alpha 卡在 " + root.getAlpha() + "）");
                    }
                } catch (Throwable ignored) { }
            }
        }, DUR_LONG1 + 500);
    }

    /** 页面进入：shared axis Y（从下方 24dp 滑入 + 淡入），用于纵向流程。 */
    public static void pageInY(View root) {
        if (root == null) return;
        M3.markAnimating(root, DUR_MEDIUM2 + 800);
        root.animate().cancel();
        root.setAlpha(0f);
        root.setTranslationY(dp(root, 24));
        root.animate().alpha(1f).translationY(0f)
                .setDuration(DUR_MEDIUM2).setInterpolator(EMPH_DECEL).start();
    }

    /** 页面退出：shared axis X 反向，结束后回调（用于关闭页面时再做 removeView）。 */
    public static void pageOut(final View root, final Runnable end) {
        if (root == null) { if (end != null) end.run(); return; }
        int dir = dp(root, 32);
        root.animate().cancel();
        root.animate().alpha(0f).translationX(dir)
                .setDuration(DUR_MEDIUM2).setInterpolator(EMPH_ACCEL)
                .withEndAction(new Runnable() {
                    @Override public void run() { if (end != null) end.run(); }
                }).start();
    }

    /** shared axis Y 退出（连接向导后退）。 */
    public static void pageOutY(final View root, final Runnable end) {
        if (root == null) { if (end != null) end.run(); return; }
        root.animate().cancel();
        root.animate().alpha(0f).translationY(dp(root, 24))
                .setDuration(DUR_MEDIUM1).setInterpolator(EMPH_ACCEL)
                .withEndAction(new Runnable() {
                    @Override public void run() { if (end != null) end.run(); }
                }).start();
    }

    // ---------------- 2. Fade through ----------------

    /** 顶层目的地切换：先淡出旧页（90ms），再淡入 + 92%→100% 缩放新页（210ms）。 */
    public static void fadeThrough(final View from, final View to) {
        if (to == null) return;
        if (from == null || from == to) { pageIn(to); return; }
        from.animate().cancel();
        from.animate().alpha(0f).setDuration(90).setInterpolator(STANDARD)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        from.setVisibility(View.GONE);
                        from.setAlpha(1f);
                        to.setVisibility(View.VISIBLE);
                        to.setAlpha(0f);
                        to.setScaleX(0.92f);
                        to.setScaleY(0.92f);
                        to.animate().alpha(1f).scaleX(1f).scaleY(1f)
                                .setDuration(210).setInterpolator(EMPH_DECEL).start();
                    }
                }).start();
    }

    // ---------------- 3. Container transform（近似） ----------------

    /**
     * 从起点控件（卡片 / 缩略图）展开到整个页面：原点圆形展开 + 轻微缩放。
     * 平台 API 没有 MaterialContainerTransform，这里用 CircularReveal + 缩放/透明度近似。
     */
    public static void containerReveal(Activity a, View root, View origin) {
        if (root == null) { pageIn(root); return; }
        if (root.getWidth() == 0 || root.getHeight() == 0) {
            // 等第一次布局完成再做圆形展开（起点/半径要按真实尺寸算）
            root.post(new Runnable() {
                @Override public void run() { containerReveal(a, root, origin); }
            });
            return;
        }
        root.setAlpha(1f);
        if (origin == null || Build.VERSION.SDK_INT < 21) { pageIn(root); return; }
        try {
            int[] o = new int[2];
            int[] r = new int[2];
            origin.getLocationInWindow(o);
            root.getLocationInWindow(r);
            float cx = o[0] - r[0] + origin.getWidth() / 2f;
            float cy = o[1] - r[1] + origin.getHeight() / 2f;
            float endRadius = (float) Math.hypot(root.getWidth(), root.getHeight());
            float startRadius = Math.max(origin.getWidth(), origin.getHeight()) / 2f;
            Animator reveal = ViewAnimationUtils.createCircularReveal(
                    root, (int) cx, (int) cy, startRadius, endRadius);
            reveal.setDuration(500);
            reveal.setInterpolator(EMPH_DECEL);
            root.setScaleX(0.96f);
            root.setScaleY(0.96f);
            root.animate().scaleX(1f).scaleY(1f).setDuration(500).setInterpolator(EMPH_DECEL).start();
            reveal.start();
        } catch (Throwable t) {
            pageIn(root);
        }
    }

    // ---------------- 4. Fade ----------------

    public static void fadeIn(View v) {
        if (v == null) return;
        v.setAlpha(0f);
        v.animate().alpha(1f).setDuration(DUR_SHORT4).setInterpolator(STANDARD).start();
    }

    public static void fadeOut(final View v, final Runnable end) {
        if (v == null) { if (end != null) end.run(); return; }
        v.animate().alpha(0f).setDuration(150).setInterpolator(STANDARD)
                .withEndAction(new Runnable() {
                    @Override public void run() { if (end != null) end.run(); }
                }).start();
    }

    // ---------------- 列表 / 组件动效 ----------------

    /** 列表 stagger 入场：fade through 风格的 16dp 上移 + 淡入。 */
    public static void stagger(View[] views, long startDelayMs) {
        if (views == null) return;
        for (int i = 0; i < views.length; i++) {
            final View v = views[i];
            if (v == null) continue;
            v.animate().cancel();
            v.setAlpha(0f);
            v.setTranslationY(dp(v, 16));
            v.animate().alpha(1f).translationY(0f)
                    .setStartDelay(startDelayMs + i * 40L)
                    .setDuration(DUR_MEDIUM2).setInterpolator(EMPH_DECEL).start();
        }
    }

    /** 可点击卡片的按下反馈（M3 state layer 的补充）：轻微缩放到 97%，松手弹回。 */
    public static void pressFeedback(final View v) {
        if (v == null) return;
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        view.animate().cancel();
                        view.animate().scaleX(0.97f).scaleY(0.97f)
                                .setDuration(120).setInterpolator(STANDARD).start();
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        view.animate().cancel();
                        view.animate().scaleX(1f).scaleY(1f)
                                .setDuration(220).setInterpolator(SPRING).start();
                        break;
                }
                return false;
            }
        });
    }

    /** 底部导航指示器：官方 NavigationBar 的 spring 入场。 */
    public static void navIndicator(View indicator, boolean selected) {
        if (indicator == null) return;
        indicator.animate().cancel();
        if (selected) {
            indicator.setScaleX(0.6f);
            indicator.setScaleY(0.6f);
            indicator.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(300).setInterpolator(SPRING).start();
        } else {
            indicator.animate().alpha(0f).scaleX(0.72f).scaleY(0.72f)
                    .setDuration(180).setInterpolator(STANDARD).start();
        }
    }

    /** 内容区切换：淡入 + 4dp 上移（M3 small expanses）。 */
    public static void contentSwap(View v) {
        if (v == null) return;
        v.animate().cancel();
        v.setAlpha(0f);
        v.setTranslationY(dp(v, 4));
        v.animate().alpha(1f).translationY(0f)
                .setDuration(DUR_MEDIUM1).setInterpolator(EMPH_DECEL).start();
    }
}
