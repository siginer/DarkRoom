package com.fish.lumixhub;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * 全局传输进度浮层。
 *
 * <p>原来进度条是 WifiPage 自己 root 里的一个子视图 —— 只有「相机连接」页在最前面时才看得见。
 * 后台自动传输是脱离页面的（由快门事件 / 心跳驱动），用户一旦退到工作台、相册、LUT，
 * 进度条就整块消失了，屏幕上只剩下相机的「正在传输」提示，看起来就像卡死。</p>
 *
 * <p>这里把它挂到 Activity 的 content 上，并每次都 bringToFront()，
 * 于是不管当前是哪个页面、哪个弹层，进度条都在最上面。</p>
 *
 * <p>0.5.45：只做配色与排版对齐（纯黑画布 + 近白 + 语义色），
 * 行为、位置、抬升策略一律不动。</p>
 */
public final class TransferHud {

    private static TransferHud I;

    private final Activity a;
    private final FrameLayout host;
    private final LinearLayout card;
    private final TextView titleTv;
    private final TextView pctTv;
    private final TextView cancelTv;
    private final ProgressBar bar;

    /** 用户点了「取消」时要回调的动作（由 WifiPage 设成"本轮传完这张就停"）。 */
    private Runnable onCancel;

    private TransferHud(Activity act, ViewGroup content) {
        this.a = act;
        this.host = new FrameLayout(act);
        this.host.setClipChildren(false);

        card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(Ui.dp(act, Ui.S4), Ui.dp(act, Ui.S3), Ui.dp(act, Ui.S4), Ui.dp(act, Ui.S3));
        GradientDrawable bg = M3.rounded(act, M3.SURFACE_CONTAINER_HIGH, Ui.R_L);
        bg.setStroke(Math.max(1, Ui.dp(act, 1)), M3.OUTLINE_VARIANT);
        card.setBackground(bg);
        card.setVisibility(View.GONE);

        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        titleTv = Ui.text(act, "", 13, M3.ON_SURFACE, false);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        row.addView(titleTv, new LinearLayout.LayoutParams(0, -2, 1f));

        pctTv = Ui.num(act, "", 14, M3.PRIMARY);
        pctTv.setGravity(Gravity.END);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-2, -2);
        plp.leftMargin = Ui.dp(act, Ui.S3);
        row.addView(pctTv, plp);

        cancelTv = Ui.text(act, "取消", 13, M3.ON_SURFACE_VARIANT, false);
        cancelTv.setGravity(Gravity.CENTER);
        cancelTv.setMinHeight(Ui.dp(act, Ui.TOUCH));
        cancelTv.setPadding(Ui.dp(act, Ui.S3), 0, Ui.dp(act, Ui.S1), 0);
        cancelTv.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(M3.stateLayer(M3.ON_SURFACE)),
                null, M3.rounded(act, 0x00000000, Ui.R_S)));
        cancelTv.setClickable(true);
        cancelTv.setFocusable(true);
        cancelTv.setVisibility(View.GONE);
        cancelTv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                final Runnable r = onCancel;
                cancelTv.setVisibility(View.GONE);
                setLine("正在取消，本张传完就停…", -1);
                if (r != null) {
                    try { r.run(); } catch (Throwable ignored) { }
                }
            }
        });
        row.addView(cancelTv, new LinearLayout.LayoutParams(-2, Ui.dp(act, Ui.TOUCH)));

        card.addView(row, new LinearLayout.LayoutParams(-1, -2));

        bar = Ui.progress(act, false);
        bar.setMax(100);
        bar.setProgress(0);
        try {
            int[][] states = new int[][]{ {android.R.attr.state_enabled}, {} };
            bar.setProgressTintList(new ColorStateList(states, new int[]{M3.PRIMARY, M3.OUTLINE_VARIANT}));
        } catch (Throwable ignored) { }
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-1, Ui.dp(act, 4));
        blp.topMargin = Ui.dp(act, Ui.S2);
        card.addView(bar, blp);

        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        // 抬到底部导航栏上面：MainActivity 的 tab 条约 64dp
        clp.bottomMargin = Ui.dp(act, 84);
        clp.leftMargin = Ui.dp(act, 14);
        clp.rightMargin = Ui.dp(act, 14);
        host.addView(card, clp);

        content.addView(host, new FrameLayout.LayoutParams(-1, -1));
        // 打个标记：MainActivity 的"触摸闸门"要靠它把浮层和真正的页面区分开，
        // 否则一显示进度条，整个首页的触摸都会被锁死。
        host.setTag("lumix-hud");
        // 自身不吃触摸：只有卡片区域可点（取消），空白处放行给下面的页面
        host.setClickable(false);
        host.setFocusable(false);
        card.setClickable(true);
        card.setFocusable(false);
    }

    /** 一开始传就调：显示文件名 + 取消按钮。 */
    public static void show(Activity act, String title, boolean cancellable, Runnable cancelAction) {
        final TransferHud h = ensure(act);
        if (h == null) {
            Diag.log("transfer", "浮层 show 失败：ensure 返回 null（act=" + act + "）");
            return;
        }
        h.onCancel = cancelAction;
        h.cancelTv.setVisibility(cancellable ? View.VISIBLE : View.GONE);
        h.bar.setProgress(0);
        h.bar.setIndeterminate(true);
        h.bar.setVisibility(View.VISIBLE);
        h.card.setVisibility(View.VISIBLE);
        h.setLine(title == null ? "" : title, -1);
        h.raise();
        Diag.log("transfer", "浮层 show：" + title + " parent=" + (h.host.getParent() != null)
                + " cardVis=" + (h.card.getVisibility() == View.VISIBLE)
                + " hostW=" + h.host.getWidth() + " hostH=" + h.host.getHeight());
    }

    /** 进度更新：pct &lt; 0 表示还不知道总大小（转圈）。 */
    public static void update(String title, int pct) {
        final TransferHud h = I;
        if (h == null) return;
        // 进度条和百分比文字必须用同一个数：这里自己夹到 0..100，
        // 调用方传超范围的值也不会出现「条满格、文字写 150%」。
        int p = pct < 0 ? -1 : (pct > 100 ? 100 : pct);
        h.bar.setIndeterminate(p < 0);
        if (p >= 0) h.bar.setProgress(p);
        h.setLine(title, p);
        h.raise();
    }

    /** 全部结束：显示结果 2.2 秒再收起。 */
    public static void finish(String msg) {
        final TransferHud h = I;
        if (h == null) {
            Diag.log("transfer", "浮层 finish 但 I==null：" + msg);
            return;
        }
        Diag.log("transfer", "浮层 finish：" + msg);
        h.cancelTv.setVisibility(View.GONE);
        h.bar.setIndeterminate(false);
        h.bar.setProgress(100);
        h.setLine(msg, 100);
        h.raise();
        final View root = h.host;
        root.postDelayed(new Runnable() {
            @Override public void run() {
                // 期间可能又开始了新一批，别把新进度条一起收掉
                if (I == h && h.card.getVisibility() == View.VISIBLE && h.bar.getProgress() >= 100) {
                    h.card.setVisibility(View.GONE);
                }
            }
        }, 2200);
    }

    /** 立即收起（页面销毁 / 断开相机时用）。 */
    public static void hide() {
        final TransferHud h = I;
        if (h != null) h.card.setVisibility(View.GONE);
    }

    /** 删除本张/本批之后收起，且不再延时。 */
    public static void dismiss() {
        final TransferHud h = I;
        if (h == null) return;
        h.onCancel = null;
        h.cancelTv.setVisibility(View.GONE);
        h.card.setVisibility(View.GONE);
    }

    private void setLine(String title, int pct) {
        try {
            titleTv.setText(title == null ? "" : title);
            pctTv.setText(pct < 0 ? "" : pct + "%");
        } catch (Throwable ignored) { }
    }

    private void raise() {
        // ★ 只有真的不在最上面时才 bringToFront()。
        //   update() 每个进度回调都会走这里（传输时一秒好几次），而 bringToFront()
        //   会先 remove 再 add 子视图 —— 每一次都让整个 content 重新 measure/layout 并全树重绘。
        //   明明已经在最上面还反复调它，是"传输时界面一顿一顿"的一个直接来源。
        try {
            ViewGroup p = (ViewGroup) host.getParent();
            if (p == null) return;
            if (p.getChildAt(p.getChildCount() - 1) == host) return;
            host.bringToFront();
        } catch (Throwable ignored) { }
    }

    private static TransferHud ensure(Activity act) {
        if (act == null || act.isFinishing()) return null;
        ViewGroup content = null;
        try { content = (ViewGroup) act.findViewById(android.R.id.content); } catch (Throwable ignored) { }
        if (content == null) return null;
        if (I != null && I.a == act && I.host.getParent() == content) return I;
        if (I != null) {
            try {
                if (I.host.getParent() != null) ((ViewGroup) I.host.getParent()).removeView(I.host);
            } catch (Throwable ignored) { }
        }
        try {
            I = new TransferHud(act, content);
        } catch (Throwable t) {
            Diag.log("transfer", "进度浮层创建失败：" + t);
            I = null;
        }
        return I;
    }
}
