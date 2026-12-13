package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/**
 * 可拖控制点的四通道色调曲线（0=RGB 主通道，1=红，2=绿，3=蓝）。
 *
 * <p>★ 坐标约定（与 {@link CurveLut} 完全一致）：</p>
 * <ul>
 *   <li>x = 输入亮度：0=黑（左）→ 1=白（右）；</li>
 *   <li>y = 输出亮度：0=黑（下）→ 1=白（上）。</li>
 * </ul>
 * 屏幕坐标 y 向下，所以触摸坐标只在入口翻一次：y = 1 - touchY / height。
 * 之前这里把 y 反着存（左下角记成 (0,1)），生成 LUT 时再翻回来 —— 两处各翻一次，
 * 一旦有一处漏改，画面和曲线就对不上。现在 y 本身就是输出亮度，没有第二处翻转。</p>
 *
 * <p>端点固定：第一个点 x 恒为 0、最后一个点 x 恒为 1（y 可以拖，做黑场 / 白场调整）。
 * 中间点按 x 升序存放，拖动时被夹在左右邻居之间，不会互相穿越；
 * 同一 x 只允许存在一个点（加重复点会在生成 LUT 时除零）。</p>
 *
 * <p>交互：点击空白处加点、双击中间点删点、拖动控制点。拖动过程中每帧回调
 * {@link OnCurve}（实时预览），手指抬起再回调一次 {@link OnCurveSettled}（精确渲染）。</p>
 */
public final class CurveView extends View {

    /** 曲线变化回调：拖动过程中每一帧都会来一次。 */
    public interface OnCurve {
        void onCurve(int[][] luts);
    }

    /** 手指抬起（本次拖动结束）回调一次：此时应当做一次全分辨率精确渲染。 */
    public interface OnCurveSettled {
        void onCurveSettled(int[][] luts);
    }

    /** 单通道最多控制点数。 */
    private static final int MAX_POINTS = 12;
    /** 相邻控制点的最小 x 间距（1 个色阶），避免出现零长度的段。 */
    private static final float MIN_GAP = 1f / 255f;
    /** 双击判定窗口（ms）。 */
    private static final long DOUBLE_TAP_MS = 320L;

    /** 通道配色：主通道用近白（不再用金色），RGB 用统一的语义红/绿/蓝。全部取自 M3。 */
    private static final int[] CH_COLOR = new int[]{
            M3.ON_SURFACE, M3.ERROR, M3.OK, M3.CHANNEL_BLUE
    };

    private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dimLine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotFill = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** 每通道控制点：扁平 [x0,y0,x1,y1,...]，按 x 升序，y = 输出亮度。 */
    private final float[][] pts = new float[4][];
    /** LUT 缓存：控制点没变就不重算（onDraw 每帧要画 4 条曲线）。 */
    private final int[][] lutCache = new int[4][];

    private final OnCurve cb;
    private OnCurveSettled settledCb;
    private int channel = 0;
    private int drag = -1;
    private boolean dragMoved;
    private boolean changed;
    private int tapIdx = -1;
    private long tapTime;

    public CurveView(Context c, OnCurve cb) {
        super(c);
        this.cb = cb;
        setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        setMinimumHeight(Math.round(c.getResources().getDisplayMetrics().density * 180));
        grid.setColor(M3.OUTLINE);
        grid.setStrokeWidth(1f);
        line.setStrokeWidth(3f);
        line.setStyle(Paint.Style.STROKE);
        dimLine.setStrokeWidth(1.5f);
        dimLine.setStyle(Paint.Style.STROKE);
        dot.setStyle(Paint.Style.STROKE);
        dot.setStrokeWidth(2.5f);
        dotFill.setStyle(Paint.Style.FILL);
        dotFill.setColor(M3.SURFACE_CONTAINER_LOWEST);
        for (int ch = 0; ch < 4; ch++) {
            pts[ch] = CurveLut.identityPoints();
            lutCache[ch] = null;
        }
    }

    public void setChannel(int ch) {
        channel = Math.max(0, Math.min(3, ch));
        drag = -1;
        invalidate();
    }

    public int channel() { return channel; }

    /** 注册「手指抬起」回调（一次拖动结束时来一次）。 */
    public void setOnSettled(OnCurveSettled l) { settledCb = l; }

    /** 四个通道全部复位成恒等。 */
    public void reset() {
        for (int ch = 0; ch < 4; ch++) resetChannel(ch);
        fire();
        fireSettled();
        invalidate();
    }

    /** 当前通道复位成恒等。 */
    public void resetCurrentChannel() {
        resetChannel(channel);
        fire();
        fireSettled();
        invalidate();
    }

    private void resetChannel(int ch) {
        pts[ch] = CurveLut.identityPoints();
        lutCache[ch] = null;
    }

    /**
     * 恢复控制点形状（撤销 / 重做 / 重新打开编辑器时用）。
     *
     * @param ptsAll 每通道扁平 [x,y,...]，y = 输出亮度；null 的通道按恒等处理
     */
    public void setPoints(float[][] ptsAll) {
        if (ptsAll == null) return;
        for (int i = 0; i < 4; i++) {
            float[] src = (i < ptsAll.length) ? ptsAll[i] : null;
            float[] np = (src == null || src.length < 4)
                    ? CurveLut.identityPoints()
                    : CurveLut.normalize(src);
            // 端点 x 锁死：左端在 0、右端在 1，中间点才是可拖的
            np[0] = 0f;
            np[np.length - 2] = 1f;
            pts[i] = np;
            lutCache[i] = null;
        }
        invalidate();
    }

    /** 取四个通道的控制点（副本）。 */
    public float[][] pointsAll() {
        float[][] out = new float[4][];
        for (int i = 0; i < 4; i++) out[i] = pts[i].clone();
        return out;
    }

    /** 取某通道的控制点（副本，扁平 [x,y,...]）。 */
    public float[] points(int ch) {
        if (ch < 0 || ch > 3) return null;
        return pts[ch].clone();
    }

    private void fire() {
        changed = true;
        if (cb != null) cb.onCurve(buildAll());
    }

    private void fireSettled() {
        if (!changed) return;
        changed = false;
        if (settledCb != null) settledCb.onCurveSettled(buildAll());
    }

    /** 四通道 LUT（每次返回新的数组，调用方可以安全持有）。 */
    public int[][] buildAll() {
        int[][] out = new int[4][];
        for (int ch = 0; ch < 4; ch++) {
            int[] l = build(ch);
            out[ch] = (l == null) ? null : l.clone();
        }
        return out;
    }

    public int[] build() { return build(0); }

    public int[] build(int ch) {
        if (ch < 0 || ch > 3) ch = 0;
        if (lutCache[ch] == null) lutCache[ch] = CurveLut.build(pts[ch]);
        return lutCache[ch];
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        // 调用方给了精确高度就用它的，否则用默认高度（别把弹窗/面板的高度顶掉）
        if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.EXACTLY) {
            h = Math.round(getResources().getDisplayMetrics().density * 220);
        }
        setMeasuredDimension(w, h);
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        for (int i = 1; i < 4; i++) {
            c.drawLine(w * i / 4f, 0, w * i / 4f, h, grid);
            c.drawLine(0, h * i / 4f, w, h * i / 4f, grid);
        }
        // 恒等参考线：左下 → 右上（0=黑 在下、1=白 在上）
        c.drawLine(0, h, w, 0, grid);
        for (int ch = 0; ch < 4; ch++) {
            if (ch == channel) continue;
            dimLine.setColor(Ui.alpha(CH_COLOR[ch], 0.34f));
            drawLut(c, build(ch), w, h, dimLine);
        }
        int[] active = build(channel);
        line.setColor(CH_COLOR[channel]);
        drawLut(c, active, w, h, line);

        float[] p = pts[channel];
        dot.setColor(CH_COLOR[channel]);
        for (int i = 0; i < p.length / 2; i++) {
            float px = p[i * 2] * w;
            // ★ y 是输出亮度（向上），画到屏幕上要翻成向下
            float py = h - p[i * 2 + 1] * h;
            float r = (i == drag) ? 9f : 6.5f;
            c.drawCircle(px, py, r, dotFill);
            c.drawCircle(px, py, r, dot);
        }
    }

    private static void drawLut(Canvas c, int[] lut, int w, int h, Paint p) {
        if (lut == null || lut.length == 0) return;
        float px = 0, py = h - lut[0] / 255f * h;
        for (int x = 1; x < lut.length; x++) {
            float nx = x / 255f * w;
            float ny = h - lut[x] / 255f * h;
            c.drawLine(px, py, nx, ny, p);
            px = nx;
            py = ny;
        }
    }

    // ---------------- 触摸 ----------------

    @Override public boolean onTouchEvent(MotionEvent e) {
        float w = Math.max(1, getWidth());
        float h = Math.max(1, getHeight());
        float x = clamp01(e.getX() / w);
        // ★ 屏幕 y 向下、曲线 y（输出亮度）向上：入口翻一次，后面全是同向的
        float y = clamp01(1f - e.getY() / h);
        int act = e.getActionMasked();
        long now = System.currentTimeMillis();

        if (act == MotionEvent.ACTION_DOWN) {
            // 面板里套着 ScrollView：必须先说「这次手势我全包」，否则一拖就变成滚页面
            try {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            } catch (Throwable ignored) { }
            changed = false;
            int hit = hitTest(x, y);
            if (hit >= 0) {
                // 双击：删掉中间控制点（两端点不能删）
                if (hit == tapIdx && now - tapTime < DOUBLE_TAP_MS) {
                    tapIdx = -1;
                    if (removePoint(hit)) {
                        drag = -1;
                        fire();
                        invalidate();
                        return true;
                    }
                }
                drag = hit;
                dragMoved = false;
            } else {
                drag = addPoint(x, y);
                dragMoved = true;
                fire();
                invalidate();
            }
            return true;
        }
        if (act == MotionEvent.ACTION_MOVE) {
            if (drag >= 0) {
                movePoint(drag, x, y);
                dragMoved = true;
                fire();
                invalidate();
            }
            return true;
        }
        if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
            if (drag >= 0 && !dragMoved) {
                tapIdx = drag;
                tapTime = now;
            } else {
                tapIdx = -1;
            }
            drag = -1;
            fireSettled();
            return true;
        }
        return true;
    }

    /** 命中测试：44dp 触摸直径（半径 22dp），距离按像素算。 */
    private int hitTest(float x, float y) {
        float[] p = pts[channel];
        int n = p.length / 2;
        float w = Math.max(1, getWidth());
        float h = Math.max(1, getHeight());
        float best = Ui.dp(getContext(), 22);
        int hit = -1;
        for (int i = 0; i < n; i++) {
            float dx = (p[i * 2] - x) * w;
            float dy = (p[i * 2 + 1] - y) * h;
            float d = (float) Math.sqrt(dx * dx + dy * dy);
            if (d <= best) {
                best = d;
                hit = i;
            }
        }
        return hit;
    }

    /** 空白处加点：按 x 插入到有序位置，避开端点与已有点。 */
    private int addPoint(float x, float y) {
        float[] p = pts[channel];
        int n = p.length / 2;
        if (n >= MAX_POINTS) return -1;
        float nx = x;
        if (nx < MIN_GAP) nx = MIN_GAP;
        if (nx > 1f - MIN_GAP) nx = 1f - MIN_GAP;
        for (int i = 0; i < n; i++) {
            if (Math.abs(p[i * 2] - nx) < MIN_GAP) return i; // 已经挨着了，不重复加
        }
        int k = n;
        for (int i = 0; i < n; i++) {
            if (nx < p[i * 2]) {
                k = i;
                break;
            }
        }
        float[] np = new float[(n + 1) * 2];
        System.arraycopy(p, 0, np, 0, k * 2);
        np[k * 2] = nx;
        np[k * 2 + 1] = clamp01(y);
        System.arraycopy(p, k * 2, np, (k + 1) * 2, (n - k) * 2);
        pts[channel] = np;
        lutCache[channel] = null;
        return k;
    }

    /** 删点：只允许删中间点，至少留两个端点。 */
    private boolean removePoint(int idx) {
        float[] p = pts[channel];
        int n = p.length / 2;
        if (idx <= 0 || idx >= n - 1 || n <= 2) return false;
        float[] np = new float[(n - 1) * 2];
        System.arraycopy(p, 0, np, 0, idx * 2);
        System.arraycopy(p, (idx + 1) * 2, np, idx * 2, (n - idx - 1) * 2);
        pts[channel] = np;
        lutCache[channel] = null;
        return true;
    }

    /**
     * 拖动控制点。
     * <p>端点：x 锁死（0 / 1），只改 y；中间点：x 夹在左右邻居之间（保持有序、不会穿越），
     * y 夹在 0..1。</p>
     */
    private void movePoint(int idx, float x, float y) {
        float[] p = pts[channel];
        int n = p.length / 2;
        if (idx < 0 || idx >= n) return;
        float ny = clamp01(y);
        float nx;
        if (idx == 0) {
            nx = 0f;
        } else if (idx == n - 1) {
            nx = 1f;
        } else {
            float lo = p[(idx - 1) * 2] + MIN_GAP;
            float hi = p[(idx + 1) * 2] - MIN_GAP;
            if (hi < lo) {
                float t = lo;
                lo = hi;
                hi = t;
            }
            nx = x < lo ? lo : (x > hi ? hi : x);
        }
        p[idx * 2] = nx;
        p[idx * 2 + 1] = ny;
        lutCache[channel] = null;
    }

    private static float clamp01(float v) {
        if (v < 0f) return 0f;
        if (v > 1f) return 1f;
        return v;
    }
}
