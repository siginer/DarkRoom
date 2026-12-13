package com.fish.lumixhdr;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.fish.lumixhub.M3;
import com.fish.lumixhub.Ui;

import java.lang.ref.WeakReference;

/**
 * HDR 合成常驻进度条（v0.5.32）。
 *
 * 用户要求：所有自动合成都得有一个「优先级比较高」的提示 —— 要么一直贴在底部，
 * 要么顶部常驻进度条；而且不能只显示一个模糊的进度，要同时看得到
 *   · 当前这一组（单张/单组）的进度
 *   · 整批（比如今天 10 组）的总进度
 *
 * 这里挂到 Activity 的 content 上，位于底部导航栏上方，任何页面/弹层之上；
 * 每 250ms 轮询 HdrBoot 的批次状态，合成结束先显示「完成」，2.6 秒后自动收起。
 * 后台（App 不在前台）由 MergeNotify 用通知接管同一份进度。
 *
 * <p>0.5.45 视觉改造：走 M3 / Ui 设计系统 —— 纯黑底（M3.SURFACE_CONTAINER_LOWEST）+
 * 近白进度条（M3.PRIMARY）+ 语义色状态点（进行中 WARN / 完成 OK / 失败 ERROR）。
 * 位置与避让逻辑（底部 84dp、左右 14dp、置顶、不吃触摸）一概不动。</p>
 */
public final class MergeHud {

    private static WeakReference<MergeHud> I = new WeakReference<>(null);

    private final Activity a;
    private final FrameLayout host;
    private final LinearLayout card;
    private final TextView titleTv;
    private final TextView countTv;
    private final TextView stageTv;
    private final TextView itemPctTv;
    private final TextView overallTv;
    private final ProgressBar itemBar;
    private final ProgressBar overallBar;
    /** 状态点：进行中 / 完成 / 失败 —— 语义色只用来表示状态 */
    private final Ui.Dot statusDot;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private boolean finishing;
    private long finishAt;
    private int lastOverall = -1;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            boolean keep = false;
            try { keep = refresh(); } catch (Throwable ignored) { }
            if (keep) ui.postDelayed(this, 250);
        }
    };

    private MergeHud(Activity act, ViewGroup content) {
        this.a = act;
        this.host = new FrameLayout(act);
        this.host.setClipChildren(false);

        card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(10), dp(14), dp(11));
        // 纯黑底 + 1dp 细描边（纯黑页面上一眼看不见，靠描边和阴影分层）
        android.graphics.drawable.GradientDrawable bg = M3.rounded(act, M3.SURFACE_CONTAINER_LOWEST, 14);
        bg.setStroke(Math.max(1, dp(1)), M3.OUTLINE);
        card.setBackground(bg);
        card.setElevation(dp(18));
        card.setVisibility(View.GONE);

        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        statusDot = Ui.dot(act, Ui.TONE_NEUTRAL, 8);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dlp.rightMargin = dp(8);
        head.addView(statusDot, dlp);

        titleTv = Ui.text(act, "HDR 自动合成", 13, M3.ON_SURFACE, true);
        titleTv.setSingleLine(true);
        head.addView(titleTv, new LinearLayout.LayoutParams(0, -2, 1f));

        countTv = Ui.text(act, "", 12, M3.PRIMARY, true);
        countTv.setSingleLine(true);
        head.addView(countTv, new LinearLayout.LayoutParams(-2, -2));

        card.addView(head, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout stageRow = new LinearLayout(act);
        stageRow.setOrientation(LinearLayout.HORIZONTAL);
        stageRow.setGravity(Gravity.CENTER_VERTICAL);
        stageTv = Ui.text(act, "", 11, M3.ON_SURFACE_VARIANT, false);
        stageTv.setSingleLine(true);
        stageTv.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        stageRow.addView(stageTv, new LinearLayout.LayoutParams(0, -2, 1f));
        itemPctTv = Ui.text(act, "", 11, M3.ON_SURFACE, true);
        stageRow.addView(itemPctTv, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
        slp.topMargin = dp(5);
        card.addView(stageRow, slp);

        itemBar = Ui.progress(act, false);
        itemBar.setMax(100);
        itemBar.setProgress(0);
        tint(itemBar, M3.PRIMARY);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(-1, dp(6));
        ilp.topMargin = dp(4);
        card.addView(itemBar, ilp);

        LinearLayout totalRow = new LinearLayout(act);
        totalRow.setOrientation(LinearLayout.HORIZONTAL);
        totalRow.setGravity(Gravity.CENTER_VERTICAL);
        overallTv = Ui.text(act, "总进度", 11, M3.ON_SURFACE_VARIANT, false);
        overallTv.setSingleLine(true);
        totalRow.addView(overallTv, new LinearLayout.LayoutParams(0, -2, 1f));
        card.addView(totalRow, new LinearLayout.LayoutParams(-1, -2));

        overallBar = Ui.progress(act, false);
        overallBar.setMax(100);
        overallBar.setProgress(0);
        // 总进度用半透明近白，和单组进度区分开
        tint(overallBar, Ui.alpha(M3.PRIMARY, 0.45f));
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(-1, dp(4));
        olp.topMargin = dp(2);
        card.addView(overallBar, olp);

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        // 底部导航栏约 64dp，再留 20dp 呼吸
        clp.bottomMargin = dp(84);
        clp.leftMargin = dp(14);
        clp.rightMargin = dp(14);
        host.addView(card, clp);

        content.addView(host, new FrameLayout.LayoutParams(-1, -1));
        host.setTag("lumix-merge-hud");
        host.setClickable(false);
        host.setFocusable(false);
        card.setClickable(false);
        card.setFocusable(false);
    }

    private int dp(float v) {
        return (int) (v * a.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static void tint(ProgressBar bar, int color) {        try {
            int[][] states = new int[][]{ {android.R.attr.state_enabled}, {} };
            bar.setProgressTintList(new ColorStateList(states, new int[]{color, M3.OUTLINE_VARIANT}));
        } catch (Throwable ignored) { }
    }

    /** 由 HdrBoot.beginBatch / MainActivity.onResume 调；没有 Activity 时静默跳过。 */
    public static void attach(Activity act) {
        if (act == null || act.isFinishing()) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final Activity target = act;
            act.runOnUiThread(new Runnable() {
                @Override public void run() { attach(target); }
            });
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed()) return;
        ViewGroup content = null;
        try { content = (ViewGroup) act.findViewById(android.R.id.content); } catch (Throwable ignored) { }
        if (content == null) return;
        MergeHud cur = I.get();
        if (cur != null && cur.a == act && cur.host.getParent() == content) {
            cur.startTicking();
            return;
        }
        if (cur != null) {
            try {
                cur.ui.removeCallbacksAndMessages(null);
                if (cur.host.getParent() != null) ((ViewGroup) cur.host.getParent()).removeView(cur.host);
            } catch (Throwable ignored) { }
        }
        try {
            MergeHud h = new MergeHud(act, content);
            I = new WeakReference<>(h);
            h.startTicking();
        } catch (Throwable ignored) { }
    }

    private void startTicking() {
        ui.removeCallbacks(tick);
        ui.post(tick);
    }

    private boolean refresh() {
        if (a == null || a.isFinishing()) return false;
        if (android.os.Build.VERSION.SDK_INT >= 17 && a.isDestroyed()) return false;
        boolean active = HdrBoot.batchActive();
        if (active) {
            finishing = false;
            card.setVisibility(View.VISIBLE);
            titleTv.setText(HdrBoot.batchTitle());
            int total = Math.max(1, HdrBoot.batchTotal());
            int done = Math.max(0, Math.min(total, HdrBoot.batchDone()));
            // 批次刚开始时 done=0 且还没进入 uiMerging，不能显示「第 0/n 组」。
            int current = Math.min(total, Math.max(1, done + (HdrBoot.uiIsMerging() ? 1 : 0)));
            countTv.setText("第 " + current + "/" + total + " 组");
            String stage = HdrBoot.uiStage();
            String name = HdrBoot.uiMergingGroup();
            String line = (name == null || name.isEmpty()) ? "准备下一组…" : name;
            if (stage != null && !stage.isEmpty()) line = "当前组：" + line + " · " + stage;
            else line = "当前组：" + line;
            stageTv.setText(line);
            int p = Math.max(0, Math.min(100, HdrBoot.uiProgress()));
            itemPctTv.setText("单组 " + p + "%");
            itemBar.setIndeterminate(false);
            itemBar.setProgress(p);
            int overall = HdrBoot.batchOverallPct();
            lastOverall = overall;
            overallTv.setText("总进度 " + overall + "%  ·  已完成 " + done + "/" + total + " 组");
            overallBar.setIndeterminate(false);
            overallBar.setProgress(overall);
            statusDot.setTone(Ui.TONE_WARN);
            raise();
            return true;
        } else {
            String result = HdrBoot.batchLastResult();
            if (!finishing && result != null && !result.isEmpty()
                    && HdrBoot.batchFinishedAt() > 0
                    && System.currentTimeMillis() - HdrBoot.batchFinishedAt() < 6000) {
                finishing = true;
                finishAt = System.currentTimeMillis();
                card.setVisibility(View.VISIBLE);
                titleTv.setText("HDR 合成结束");
                int total = Math.max(1, HdrBoot.batchTotal());
                int done = Math.max(0, Math.min(total, HdrBoot.batchDone()));
                countTv.setText(done + "/" + total + " 组");
                stageTv.setText(result);
                itemPctTv.setText("单组 100%");
                itemBar.setIndeterminate(false);
                itemBar.setProgress(100);
                overallTv.setText("总进度 100%  ·  已完成 " + done + "/" + total + " 组");
                overallBar.setIndeterminate(false);
                overallBar.setProgress(100);
                statusDot.setTone(result.contains("失败") ? Ui.TONE_ERR : Ui.TONE_OK);
                raise();
                return true;
            } else if (finishing && System.currentTimeMillis() - finishAt > 2600) {
                card.setVisibility(View.GONE);
                finishing = false;
            } else if (!finishing && card.getVisibility() == View.VISIBLE) {
                // 批次被外部打断（例如进程重启）时也别把旧卡片永远留在屏幕上
                card.setVisibility(View.GONE);
            }
        }
        if (finishing) return true;
        return false;
    }

    private void raise() {
        try {
            ViewGroup p = (ViewGroup) host.getParent();
            if (p == null || card.getVisibility() != View.VISIBLE) return;
            if (p.getChildAt(p.getChildCount() - 1) != host) host.bringToFront();
        } catch (Throwable ignored) { }
    }
}
