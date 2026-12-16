package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.OverScroller;
import android.widget.TextView;

/**
 * 相机参数大拨盘（参考 Lumix Flow）：大字当前读数 + 惯性滚轮 + 刻度尺 + 两侧步进箭头。
 *
 * <p>左右拖动或惯性滑行时，大字读数与刻度实时跟着走；松手后自动吸附到最近一项。
 * 只负责「选」，不负责「写」：滚轮在拖动过程中只改 UI，由调用方在吸附稳定或点确定后
 * 再决定要不要写回相机。</p>
 *
 * <p>「手动输入」收在拨盘右下角，作为低权重的次要出口，由调用方按需挂接；
 * 有候选列表的参数默认不需要弹键盘。</p>
 */
public final class UiDial extends FrameLayout {

    /** 选中项变化时实时回调（拖动 / 惯性滑行 / 点箭头都会触发）。 */
    public interface OnPreview {
        void onPreview(int index, String label);
    }

    /** 滚轮吸附稳定（或步进动画结束）时回调一次。 */
    public interface OnSettled {
        void onSettled(int index, String label);
    }

    private final String[] labels;
    private final TextView[] items;
    private final GradientDrawable[] itemBgs;
    private final TextView big;
    private final TextView counter;
    private final TextView hint;
    private final TextView manualBtn;
    private final WheelScroller scroller;
    private final TickView ticks;
    private final View spacerL, spacerR;
    private final TextView arrowL, arrowR;
    private final RepeatStep stepL, stepR;
    private final int itemW;
    private int pad = -1;
    private int sel;
    private int styledSel = -1;
    private boolean previewed;
    private OnPreview onPreview;
    private OnSettled onSettled;

    public UiDial(Context c, String[] labels, int selected) {
        super(c);
        this.labels = labels == null ? new String[0] : labels;
        final int n = this.labels.length;
        itemW = Ui.dp(c, 84);
        sel = Math.max(0, Math.min(Math.max(0, n - 1), selected));

        LinearLayout col = Ui.vbox(c);

        // 大字当前读数：固定高度 + 自动收字号，长读数不撑破弹窗也不截断
        big = Ui.num(c, n > 0 ? this.labels[sel] : "", 34, M3.ON_SURFACE);
        big.setGravity(Gravity.CENTER);
        big.setSingleLine(true);
        big.setIncludeFontPadding(false);
        try {
            big.setAutoSizeTextTypeUniformWithConfiguration(18, 34, 1, TypedValue.COMPLEX_UNIT_SP);
        } catch (Throwable ignored) { }
        col.addView(big, new LinearLayout.LayoutParams(-1, Ui.dp(c, 54)));

        counter = Ui.caption(c, n > 0 ? (sel + 1) + " / " + n : "");
        counter.setGravity(Gravity.CENTER);
        col.addView(counter, Ui.lpMargin(c, -1, -2, 0, 0, 0, Ui.S2));

        // 拨盘主体：左箭头 + 滚轮/刻度 + 右箭头
        LinearLayout wheelRow = Ui.hbox(c);
        wheelRow.setGravity(Gravity.CENTER_VERTICAL);
        arrowL = buildArrow(c, "\u2039");
        arrowR = buildArrow(c, "\u203A");
        wheelRow.addView(arrowL, new LinearLayout.LayoutParams(Ui.dp(c, 46), Ui.dp(c, 60)));

        LinearLayout wheelCol = Ui.vbox(c);
        FrameLayout wheelBox = new FrameLayout(c);
        wheelBox.setBackground(Ui.bg(c, M3.SURFACE_CONTAINER_LOW, Ui.R_M));

        final LinearLayout strip = Ui.hbox(c);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        spacerL = new View(c);
        strip.addView(spacerL, new LinearLayout.LayoutParams(0, 1));
        items = new TextView[n];
        itemBgs = new GradientDrawable[n];
        for (int i = 0; i < n; i++) {
            TextView t = Ui.text(c, this.labels[i], 14, M3.TEXT_3, false);
            t.setGravity(Gravity.CENTER);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            t.setPadding(Ui.dp(c, 2), 0, Ui.dp(c, 2), 0);
            items[i] = t;
            itemBgs[i] = Ui.bg(c, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_M);
            strip.addView(t, new LinearLayout.LayoutParams(itemW, Ui.dp(c, 56)));
        }
        spacerR = new View(c);
        strip.addView(spacerR, new LinearLayout.LayoutParams(0, 1));

        scroller = new WheelScroller(c);
        scroller.setHorizontalScrollBarEnabled(false);
        scroller.setVerticalScrollBarEnabled(false);
        scroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroller.setClipToPadding(false);
        scroller.setHorizontalFadingEdgeEnabled(false);
        scroller.addView(strip, new HorizontalScrollView.LayoutParams(-2, Ui.dp(c, 60)));
        wheelBox.addView(scroller, new FrameLayout.LayoutParams(-1, Ui.dp(c, 60)));
        wheelCol.addView(wheelBox, new LinearLayout.LayoutParams(-1, Ui.dp(c, 60)));

        ticks = new TickView(c);
        ticks.setGeometry(0, itemW, n);
        wheelCol.addView(ticks, Ui.lpMargin(c, -1, Ui.dp(c, 18), 0, Ui.S1, 0, 0));

        LinearLayout.LayoutParams wclp = new LinearLayout.LayoutParams(0, -2, 1f);
        wclp.leftMargin = Ui.dp(c, Ui.S2);
        wclp.rightMargin = Ui.dp(c, Ui.S2);
        wheelRow.addView(wheelCol, wclp);
        wheelRow.addView(arrowR, new LinearLayout.LayoutParams(Ui.dp(c, 46), Ui.dp(c, 60)));
        col.addView(wheelRow, new LinearLayout.LayoutParams(-1, -2));

        // 底部提示 + 右下角次要按钮「手动输入」
        LinearLayout foot = Ui.hbox(c);
        foot.setGravity(Gravity.CENTER_VERTICAL);
        hint = Ui.caption(c, "左右滑动选择 · 松手自动吸附");
        hint.setSingleLine(true);
        hint.setEllipsize(TextUtils.TruncateAt.END);
        foot.addView(hint, new LinearLayout.LayoutParams(0, -2, 1f));

        manualBtn = Ui.text(c, "手动输入", 12, M3.TEXT_3, false);
        manualBtn.setGravity(Gravity.CENTER);
        manualBtn.setSingleLine(true);
        manualBtn.setPadding(Ui.dp(c, Ui.S3), Ui.dp(c, Ui.S2), Ui.dp(c, Ui.S3), Ui.dp(c, Ui.S2));
        manualBtn.setClickable(true);
        manualBtn.setFocusable(true);
        manualBtn.setVisibility(View.GONE);
        foot.addView(manualBtn, new LinearLayout.LayoutParams(-2, -2));
        col.addView(foot, Ui.lpMargin(c, -1, -2, 0, Ui.S2, 0, 0));

        addView(col, new FrameLayout.LayoutParams(-1, -2));
        applySel(sel, false);

        // 弹窗宽度确定后重算左右留白，让第 sel 项正好落在滚轮正中
        scroller.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                int ol, int ot, int or, int ob) {
                int w = r - l;
                if (w <= 0 || w == or - ol) return;
                int p = Math.max(0, (w - itemW) / 2);
                if (p == pad) return;
                pad = p;
                spacerL.setLayoutParams(new LinearLayout.LayoutParams(p, 1));
                spacerR.setLayoutParams(new LinearLayout.LayoutParams(p, 1));
                ticks.setGeometry(pad, itemW, labels.length);
                strip.requestLayout();
            }
        });
        strip.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                int ol, int ot, int or, int ob) {
                if (r - l == or - ol) return;
                scroller.post(new Runnable() {
                    @Override public void run() { scroller.jumpToIndex(sel); }
                });
            }
        });

        stepL = new RepeatStep(arrowL, -1);
        stepR = new RepeatStep(arrowR, 1);
        arrowL.setOnTouchListener(stepL);
        arrowR.setOnTouchListener(stepR);
    }

    private TextView buildArrow(Context c, String glyph) {
        TextView t = Ui.text(c, glyph, 30, M3.ON_SURFACE, true);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setIncludeFontPadding(false);
        t.setBackground(Ui.bg(c, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_M));
        return t;
    }

    /** 当前选中的下标。 */
    public int selected() { return sel; }

    /** 底部提示文案（例如曝光补偿提示 ±1/3 EV）。 */
    public void setHint(String s) {
        if (hint != null && s != null) hint.setText(s);
    }

    public void setOnPreview(OnPreview l) { onPreview = l; }

    public void setOnSettled(OnSettled l) { onSettled = l; }

    /**
     * 挂接拨盘右下角的「手动输入」次要入口；传 null 隐藏。
     * 只有调用方挂了这个回调，按钮才会出现。
     */
    public void setOnManual(final Runnable r) {
        if (manualBtn == null) return;
        if (r == null) {
            manualBtn.setVisibility(View.GONE);
            manualBtn.setOnClickListener(null);
            return;
        }
        manualBtn.setVisibility(View.VISIBLE);
        manualBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { r.run(); }
        });
    }

    private void applySel(int idx, boolean notify) {
        int n = labels.length;
        if (n <= 0) return;
        int next = Math.max(0, Math.min(n - 1, idx));
        boolean changed = next != sel || !previewed;
        int old = styledSel;
        sel = next;
        // 只重设原选中项与新选中项，避免惯性滑行时整条候选反复 requestLayout
        if (old != sel) {
            if (old >= 0 && old < n) styleItem(old, false);
            styleItem(sel, true);
            styledSel = sel;
        }
        String s = labels[sel];
        big.setText(s);
        counter.setText((sel + 1) + " / " + n);
        arrowL.setAlpha(sel <= 0 ? 0.32f : 1f);
        arrowR.setAlpha(sel >= n - 1 ? 0.32f : 1f);
        previewed = true;
        if (notify && changed) {
            // 每换一档：轻震动 + 系统清脆按键音（跟随系统触感/提示音设置）
            try { performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); } catch (Throwable ignored) { }
            try { playSoundEffect(android.view.SoundEffectConstants.CLICK); } catch (Throwable ignored) { }
        }
        if (notify && changed && onPreview != null) onPreview.onPreview(sel, s);
    }

    /** 单项选中样式：高亮底 + 加粗 + 轻微放大。 */
    private void styleItem(int i, boolean on) {
        TextView t = items[i];
        t.setTextColor(on ? M3.ON_SURFACE : M3.TEXT_3);
        t.setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        t.setBackground(on ? itemBgs[i] : null);
        t.setScaleX(on ? 1.12f : 1f);
        t.setScaleY(on ? 1.12f : 1f);
    }

    private void notifySettled() {
        if (onSettled != null && labels.length > 0) onSettled.onSettled(sel, labels[sel]);
    }

    /** 第 idx 项居中时的 scrollX。 */
    private int targetX(int idx) { return idx * itemW; }

    private int maxScroll() {
        int n = labels.length;
        if (n <= 1) return 0;
        int cw = 2 * Math.max(0, pad) + n * itemW;
        int vw = scroller != null ? scroller.getWidth() : 0;
        if (vw > 0) return Math.max(0, cw - vw);
        return (n - 1) * itemW;
    }

    private int clampX(int x) {
        return Math.max(0, Math.min(maxScroll(), x));
    }

    /** 由 scrollX 反推最近的候选下标。 */
    private int indexAt(int sx) {
        int n = labels.length;
        if (n <= 1) return 0;
        int t = Math.max(0, Math.min(maxScroll(), sx));
        int idx = Math.round(t / (float) itemW);
        return Math.max(0, Math.min(n - 1, idx));
    }

    /** 滚轮滚动时同步刻度，并实时更新选中项（程序驱动的吸附动画不反向覆盖 sel）。 */
    private void onWheelScroll(int sx) {
        ticks.setOffset(sx);
        if (scroller != null && scroller.programmatic) return;
        int idx = indexAt(sx);
        if (idx != sel) applySel(idx, true);
    }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        scroller.stopAll();
        stepL.cancel();
        stepR.cancel();
    }

    /** 带惯性滑行与自动吸附的横向滚轮。 */
    private final class WheelScroller extends HorizontalScrollView {
        private final OverScroller osc;
        private VelocityTracker vt;
        private final int touchSlop;
        private final int minFling;
        private final int maxFling;
        private int activeId = -1;
        private float downX, lastX;
        private boolean downMoved;
        /** 程序驱动的滚动（吸附/步进/点选）期间不让 onWheelScroll 反向改 sel。 */
        private boolean programmatic;
        /** 0 无动画；1 惯性滑行；2 吸附 / 步进动画。 */
        private int animMode;
        private int animSettle;

        WheelScroller(Context c) {
            super(c);
            osc = new OverScroller(c);
            ViewConfiguration vc = ViewConfiguration.get(c);
            touchSlop = vc.getScaledTouchSlop();
            minFling = vc.getScaledMinimumFlingVelocity();
            maxFling = vc.getScaledMaximumFlingVelocity();
        }

        private final Runnable tick = new Runnable() {
            @Override public void run() {
                if (animMode == 0) return;
                if (osc.computeScrollOffset()) {
                    scrollTo(clampX(osc.getCurrX()), 0);
                    postOnAnimation(this);
                    return;
                }
                if (animMode == 1) {
                    // 惯性滑行结束 → 吸附到最近一项
                    animMode = 0;
                    programmatic = false;
                    snapToNearest(true);
                } else {
                    int settle = animSettle;
                    animMode = 0;
                    animSettle = 0;
                    scrollTo(clampX(targetX(sel)), 0);
                    programmatic = false;
                    if (settle != 0) notifySettled();
                }
            }
        };

        void stopAnimation() {
            osc.abortAnimation();
            removeCallbacks(tick);
            animMode = 0;
            animSettle = 0;
            programmatic = false;
        }

        void stopAll() {
            stopAnimation();
            activeId = -1;
            if (vt != null) {
                try { vt.recycle(); } catch (Throwable ignored) { }
                vt = null;
            }
        }

        private void startAnim(int mode, int settle) {
            animMode = mode;
            animSettle = settle;
            removeCallbacks(tick);
            postOnAnimation(tick);
        }

        private void snapToNearest(boolean settle) {
            int idx = indexAt(getScrollX());
            animateToIndex(idx, settle);
        }

        private void animateToIndex(int idx, boolean settle) {
            int n = labels.length;
            if (n <= 0) return;
            idx = Math.max(0, Math.min(n - 1, idx));
            int cur = getScrollX();
            int target = clampX(targetX(idx));
            stopAnimation();
            applySel(idx, true);
            if (cur == target) {
                if (settle) notifySettled();
                return;
            }
            programmatic = true;
            osc.startScroll(cur, 0, target - cur, 0, 200);
            startAnim(2, settle ? 1 : 0);
        }

        /** 箭头步进：按候选顺序前进 / 后退一项（曝光补偿即 ±1/3 EV），松手/停按后吸附。 */
        void stepFromArrow(int dir) {
            int n = labels.length;
            if (n <= 1) return;
            int next = Math.max(0, Math.min(n - 1, sel + (dir >= 0 ? 1 : -1)));
            if (next == sel) return;
            animateToIndex(next, true);
        }

        /** 布局完成后把当前项直接摆到正中，不触发预览 / 吸附回调。 */
        void jumpToIndex(int idx) {
            int n = labels.length;
            if (n <= 0) return;
            idx = Math.max(0, Math.min(n - 1, idx));
            stopAnimation();
            int target = clampX(targetX(idx));
            programmatic = true;
            scrollTo(target, 0);
            programmatic = false;
            ticks.setOffset(target);
        }

        @Override protected void onScrollChanged(int l, int t, int oldl, int oldt) {
            super.onScrollChanged(l, t, oldl, oldt);
            if (l != oldl) onWheelScroll(l);
        }

        @Override public boolean onTouchEvent(MotionEvent ev) {
            int n = labels.length;
            if (n <= 0) return false;
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    stopAnimation();
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    activeId = ev.getPointerId(0);
                    downX = lastX = ev.getX();
                    downMoved = false;
                    if (vt == null) vt = VelocityTracker.obtain(); else vt.clear();
                    vt.addMovement(ev);
                    return true;

                case MotionEvent.ACTION_MOVE: {
                    int pi = ev.findPointerIndex(activeId);
                    if (pi < 0) return true;
                    float x = ev.getX(pi);
                    if (!downMoved && Math.abs(x - downX) > touchSlop) downMoved = true;
                    float dx = lastX - x;
                    lastX = x;
                    if (downMoved && dx != 0f) {
                        scrollTo(clampX(getScrollX() + Math.round(dx)), 0);
                    }
                    if (vt != null) vt.addMovement(ev);
                    return true;
                }

                case MotionEvent.ACTION_POINTER_UP: {
                    int pointerIndex = ev.getActionIndex();
                    int pointerId = ev.getPointerId(pointerIndex);
                    if (pointerId == activeId) {
                        int newIndex = pointerIndex == 0 ? 1 : 0;
                        if (newIndex < ev.getPointerCount()) {
                            activeId = ev.getPointerId(newIndex);
                            lastX = ev.getX(newIndex);
                            downX = lastX;
                            downMoved = true;
                        }
                    }
                    if (vt != null) vt.addMovement(ev);
                    return true;
                }

                case MotionEvent.ACTION_UP: {
                    float x = ev.getX();
                    int pi = ev.findPointerIndex(activeId);
                    if (pi >= 0) x = ev.getX(pi);
                    int vx = 0;
                    if (vt != null) {
                        vt.addMovement(ev);
                        try {
                            vt.computeCurrentVelocity(1000, maxFling);
                            vx = Math.round(vt.getXVelocity(activeId));
                        } catch (Throwable ignored) { }
                        try { vt.recycle(); } catch (Throwable ignored) { }
                        vt = null;
                    }
                    activeId = -1;
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    if (!downMoved) {
                        // 点按某一项：把它转到正中
                        int contentX = getScrollX() + Math.round(x);
                        float rel = (contentX - Math.max(0, pad) - itemW / 2f) / (float) itemW;
                        int idx = Math.max(0, Math.min(n - 1, Math.round(rel)));
                        if (idx != sel) animateToIndex(idx, true);
                        else snapToNearest(false);
                    } else if (Math.abs(vx) >= minFling) {
                        programmatic = false;
                        int max = maxScroll();
                        osc.fling(getScrollX(), 0, vx, 0, 0, max, 0, 0);
                        startAnim(1, 0);
                    } else {
                        snapToNearest(true);
                    }
                    return true;
                }

                case MotionEvent.ACTION_CANCEL: {
                    activeId = -1;
                    if (vt != null) {
                        try { vt.recycle(); } catch (Throwable ignored) { }
                        vt = null;
                    }
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    if (downMoved) snapToNearest(true);
                    return true;
                }
            }
            return true;
        }
    }

    /** 两侧箭头的点按 / 长按连发步进。 */
    private final class RepeatStep implements View.OnTouchListener {
        private final View host;
        private final int dir;
        private boolean pressed;
        private final Runnable repeat = new Runnable() {
            @Override public void run() {
                if (!pressed) return;
                scroller.stepFromArrow(dir);
                host.postDelayed(this, 110);
            }
        };

        RepeatStep(View host, int dir) {
            this.host = host;
            this.dir = dir;
        }

        void cancel() {
            pressed = false;
            host.removeCallbacks(repeat);
        }

        @Override public boolean onTouch(View v, MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pressed = true;
                    v.setPressed(true);
                    scroller.stepFromArrow(dir);
                    host.removeCallbacks(repeat);
                    host.postDelayed(repeat, 420);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    pressed = false;
                    v.setPressed(false);
                    host.removeCallbacks(repeat);
                    return true;
            }
            return true;
        }
    }

    /** 滚轮下方的刻度尺：长刻度对齐每一项中心，四等分短刻度增加「刻度感」，中心对准的刻度用安全灯红。 */
    private static final class TickView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;
        private int count;
        private int itemW;
        private int pad;
        private int offset;

        TickView(Context c) {
            super(c);
            density = c.getResources().getDisplayMetrics().density;
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void setGeometry(int pad, int itemW, int count) {
            if (this.pad == pad && this.itemW == itemW && this.count == count) return;
            this.pad = pad;
            this.itemW = itemW;
            this.count = count;
            invalidate();
        }

        void setOffset(int sx) {
            if (offset == sx) return;
            offset = sx;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0 || count <= 0 || itemW <= 0) return;
            float cx = w / 2f;
            float quarter = itemW / 4f;
            float base = pad + itemW / 2f - offset;
            int maxK = (count - 1) * 4;
            int from = Math.max(-2, (int) Math.floor(-base / quarter) - 1);
            int to = Math.min(maxK + 2, (int) Math.ceil((w - base) / quarter) + 1);
            float full = Math.max(density * 4f, h * 0.62f);
            for (int k = from; k <= to; k++) {
                float x = base + k * quarter;
                if (x < -density || x > w + density) continue;
                boolean itemCenter = k >= 0 && k <= maxK && k % 4 == 0;
                boolean near = Math.abs(x - cx) < density * 1.2f;
                if (itemCenter) {
                    paint.setColor(near ? M3.SAFELIGHT : M3.ON_SURFACE_VARIANT);
                    paint.setStrokeWidth(density * (near ? 2.2f : 1.5f));
                    float half = near ? full / 2f : full * 0.32f;
                    canvas.drawLine(x, h / 2f - half, x, h / 2f + half, paint);
                } else {
                    paint.setColor(M3.OUTLINE);
                    paint.setStrokeWidth(density);
                    float half = (k % 2 == 0) ? full * 0.18f : full * 0.10f;
                    canvas.drawLine(x, h / 2f - half, x, h / 2f + half, paint);
                }
            }
            // 顶部中心固定指针
            paint.setColor(M3.SAFELIGHT);
            paint.setStrokeWidth(density * 2f);
            canvas.drawLine(cx, 0f, cx, density * 3f, paint);
        }
    }
}
