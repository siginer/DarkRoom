package com.fish.lumixhub;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * 悬浮快门球（简化版 Fab）：拖动定位，点一下触发「闪光 + 快门」。
 * 需要「显示在其他应用上层」权限；只在灯光页打开期间有效。
 *
 * <p>0.5.45：只做配色对齐（近白主操作色 + 语义描边，去掉金色），
 * 位置、拖动吸附与触发逻辑不变。</p>
 */
public final class FloatingShot {

    private static FloatingShot I;

    private final Context app;
    private final WindowManager wm;
    private View ball;
    private WindowManager.LayoutParams lp;

    private int downX, downY, startX, startY;
    private boolean dragging;

    private FloatingShot(Context c) {
        app = c.getApplicationContext();
        wm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
    }

    public static boolean isShown() { return I != null && I.ball != null; }

    public static boolean allowed(Context c) {
        return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(c);
    }

    public static void toggle(Activity a) {
        if (a == null) return;
        if (isShown()) { hide(); return; }
        if (!allowed(a)) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + a.getPackageName()));
                a.startActivity(i);
                UiDialog.snack(a, "授予「显示在其他应用上层」后再点悬浮快门");
            } catch (Throwable t) {
                UiDialog.toast(a, "没有悬浮窗权限");
            }
            return;
        }
        if (I == null) I = new FloatingShot(a);
        I.show();
    }

    public static void hide() {
        if (I == null || I.wm == null || I.ball == null) return;
        try { I.wm.removeView(I.ball); } catch (Throwable ignored) { }
        I.ball = null;
    }

    private void show() {
        if (ball != null || wm == null) return;
        TextView v = new TextView(app);
        v.setText("●");
        v.setTextColor(M3.ON_PRIMARY);
        v.setTextSize(22);
        v.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(M3.PRIMARY);
        g.setStroke(dp(2), M3.OUTLINE);
        v.setBackground(g);
        v.setElevation(dp(8));

        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        lp = new WindowManager.LayoutParams(dp(58), dp(58), type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = dp(18);
        lp.y = dp(260);

        v.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = (int) e.getRawX();
                        downY = (int) e.getRawY();
                        startX = lp.x;
                        startY = lp.y;
                        dragging = false;
                        view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(70).start();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int dx = (int) e.getRawX() - downX;
                        int dy = (int) e.getRawY() - downY;
                        if (!dragging && (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6))) dragging = true;
                        if (dragging) {
                            lp.x = startX + dx;
                            lp.y = startY + dy;
                            try { wm.updateViewLayout(ball, lp); } catch (Throwable ignored) { }
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        view.animate().scaleX(1f).scaleY(1f).setDuration(90).start();
                        if (!dragging) {
                            view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                            LampPage.triggerShotStatic();
                        }
                        return true;
                }
                return false;
            }
        });

        ball = v;
        try { wm.addView(ball, lp); } catch (Throwable t) { ball = null; }
    }

    private int dp(float v) {
        return (int) (v * app.getResources().getDisplayMetrics().density + 0.5f);
    }
}
