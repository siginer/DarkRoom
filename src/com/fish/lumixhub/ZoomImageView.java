package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;

/** 支持双指缩放、单指平移、双击放大/适应、按钮缩放的图片视图，并能把屏幕坐标反算成图片归一化坐标。 */
public final class ZoomImageView extends ImageView {

    /** 缩放倍率变化回调（缩放百分比读数用）。 */
    public interface ZoomListener { void onZoom(float zoom); }

    public interface TapListener {
        void onDown(float nx, float ny);
        void onTap(float nx, float ny);
        void onDrag(float nx, float ny);
        /** 手指抬起 / 取消（无论是否落在图片范围内都会回调）。 */
        void onRelease();
    }

    /**
     * 叠加层：在图片之上画蒙版的中心点 / 环 / 手柄。
     *
     * <p>只读矩阵、不动位图：画在视图坐标里，跟着手指走，不必等下一帧渲染。</p>
     */
    public interface Overlay {
        /**
         * @param c  画布（视图坐标）
         * @param m  图片像素坐标 -> 视图坐标的矩阵（只读，不要改）
         * @param iw 当前位图宽（px）
         * @param ih 当前位图高（px）
         */
        void draw(Canvas c, Matrix m, int iw, int ih);
    }

    private static final float MAX_ZOOM = 6f;
    private static final float DOUBLE_TAP_ZOOM = 2.5f;

    private final Matrix matrix = new Matrix();
    private final Matrix base = new Matrix();
    private final float[] vals = new float[9];
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private TapListener tapListener;
    private ZoomListener zoomListener;
    private Overlay overlay;
    private boolean panEnabled = true;
    /** 蒙版页关掉双击放大：单指永远归蒙版，不让「双击一下」把画面放大打乱手势。 */
    private boolean doubleTapEnabled = true;
    private float lastX, lastY;
    private float zoom = 1f;

    public ZoomImageView(Context c) {
        super(c);
        setScaleType(ScaleType.MATRIX);
        scaleDetector = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                float factor = d.getScaleFactor();
                float next = Math.max(1f, Math.min(MAX_ZOOM, zoom * factor));
                factor = next / zoom;
                zoom = next;
                matrix.postScale(factor, factor, d.getFocusX(), d.getFocusY());
                clamp();
                setImageMatrix(matrix);
                notifyZoom();
                return true;
            }
            @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                return true;
            }
        });
        gestureDetector = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (!doubleTapEnabled) return true;
                // 双击：未放大 → 以双击点为中心放大；已放大 → 回到适应
                if (zoom > 1.05f) resetZoom();
                else zoomAt(e.getX(), e.getY(), DOUBLE_TAP_ZOOM);
                return true;
            }
        });
    }

    public void setTapListener(TapListener l) { tapListener = l; }
    public void setZoomListener(ZoomListener l) { zoomListener = l; }

    private void notifyZoom() {
        try { if (zoomListener != null) zoomListener.onZoom(zoom); } catch (Throwable ignored) { }
    }
    public void setPanEnabled(boolean on) { panEnabled = on; }
    public void setDoubleTapEnabled(boolean on) { doubleTapEnabled = on; }
    public void setOverlay(Overlay o) { overlay = o; invalidate(); }
    public float zoom() { return zoom; }

    /** 图片像素 -> 视图像素的缩放系数（把 22dp 的触摸容差换算成图片像素用）。 */
    public float imageScale() {
        matrix.getValues(vals);
        float s = Math.abs(vals[Matrix.MSCALE_X]);
        return s < 0.0001f ? 1f : s;
    }

    @Override protected void onDraw(Canvas c) {
        super.onDraw(c);
        if (overlay == null) return;
        Drawable d = getDrawable();
        if (d == null) return;
        int iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
        if (iw <= 0 || ih <= 0) return;
        try { overlay.draw(c, matrix, iw, ih); } catch (Throwable ignored) { }
    }

    @Override public void setImageBitmap(Bitmap bm) {
        super.setImageBitmap(bm);
        // 换一张全新的图：复位到「适应」。同样同步做，别让新图先按旧矩阵画一帧
        if (getWidth() > 0 && getHeight() > 0) { resetZoom(); return; }
        post(new Runnable() { @Override public void run() { resetZoom(); } });
    }

    /**
     * 换预览位图但保留用户的缩放 / 平移。
     *
     * <p>编辑时每次调参数渲染都会换一张位图，旧实现每换一次就 resetZoom() 回到「适应」，
     * 表现就是「怎么放大都会弹回去 / 放大不了」。现在分两种情况：</p>
     *
     * <ul>
     *   <li><b>同比例换图</b>（曲线 / 蒙版拖动中的实时帧 800px ↔ 松手后的全分辨率帧、
     *       普通参数渲染）：直接按新旧尺寸把矩阵折算过去，<b>屏幕上的矩形一个像素都不动</b>，
     *       不复位、不重算、不跨帧。</li>
     *   <li><b>比例真的变了</b>（旋转 / 裁剪 / 反挤压）：按原倍率与视野中心恢复。</li>
     * </ul>
     *
     * <p>★ 为什么必须同步改矩阵：位图一换上去 ImageView 就 invalidate 了，而曲线拖动是 touch
     * 事件、在 Choreographer 的 INPUT 阶段进来，<b>同一帧的 TRAVERSAL 就会把「新位图 + 旧矩阵」
     * 画出去</b>；旧实现把矩阵修正 post 到下一条消息，于是每换一次尺寸左图就缩放一下 ——
     * 这就是「调节曲线时左图反复缩放」。</p>
     */
    public void setImageBitmapKeepZoom(final Bitmap bm) {
        if (bm == null) { super.setImageBitmap(null); return; }
        Drawable old = getDrawable();
        int ow = old == null ? 0 : old.getIntrinsicWidth();
        int oh = old == null ? 0 : old.getIntrinsicHeight();
        int nw = bm.getWidth(), nh = bm.getHeight();
        final float prevZoom = zoom;
        final boolean laidOut = getWidth() > 0 && getHeight() > 0;
        PointF center = null;
        if (ow > 0 && oh > 0 && laidOut) {
            center = mapPoint(getWidth() * 0.5f, getHeight() * 0.5f);
        }
        super.setImageBitmap(bm);

        // 同比例：屏幕矩形保持一模一样（preScale 把新位图坐标折回旧位图坐标，再走原矩阵）
        if (ow > 0 && oh > 0 && nw > 0 && nh > 0 && laidOut) {
            float arOld = ow / (float) oh, arNew = nw / (float) nh;
            if (Math.abs(arOld - arNew) <= arOld * 0.02f) {
                matrix.preScale(ow / (float) nw, oh / (float) nh);
                setImageMatrix(matrix);
                return;
            }
        }

        final PointF c = center;
        if (!laidOut) {
            // 视图还没量出尺寸：只能等布局后再复位
            post(new Runnable() {
                @Override public void run() {
                    if (prevZoom <= 1.01f || c == null) { resetZoom(); return; }
                    resetZoom();
                    restoreZoom(c.x, c.y, prevZoom);
                }
            });
            return;
        }
        // 比例变了（旋转 / 裁剪 / 反挤压）：同样同步恢复，不留「新位图 + 旧矩阵」的那一帧
        if (prevZoom <= 1.01f || c == null) { resetZoom(); return; }
        resetZoom();
        restoreZoom(c.x, c.y, prevZoom);
    }

    public void resetZoom() {
        Drawable d = getDrawable();
        int vw = getWidth(), vh = getHeight();
        if (d == null || vw <= 0 || vh <= 0) return;
        int iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
        if (iw <= 0 || ih <= 0) return;
        if (zoom > 1.01f) {
            // 放大状态下被重置＝用户会觉得「放大不了」，留一条来源日志方便定位
            try {
                StackTraceElement[] st = new Throwable().getStackTrace();
                String a = st.length > 1 ? (st[1].getClassName() + "." + st[1].getMethodName() + ":" + st[1].getLineNumber()) : "?";
                String b = st.length > 2 ? (st[2].getClassName() + "." + st[2].getMethodName() + ":" + st[2].getLineNumber()) : "?";
                Diag.log("zoom", "放大状态被重置 zoom=" + zoom + " 来自 " + a + " <- " + b);
            } catch (Throwable ignored) { }
        }
        float s = Math.min(vw / (float) iw, vh / (float) ih);
        base.reset();
        base.postScale(s, s);
        base.postTranslate((vw - iw * s) * 0.5f, (vh - ih * s) * 0.5f);
        matrix.set(base);
        zoom = 1f;
        setImageMatrix(matrix);
        notifyZoom();
    }

    public void zoomBy(float factor) {
        zoomAt(getWidth() * 0.5f, getHeight() * 0.5f, zoom * factor);
    }

    /** 以视图坐标 (fx, fy) 为中心缩放到目标倍率。 */
    public void zoomAt(float fx, float fy, float targetZoom) {
        float target = Math.max(1f, Math.min(MAX_ZOOM, targetZoom));
        float factor = target / zoom;
        if (Math.abs(factor - 1f) < 0.0001f) return;
        zoom = target;
        matrix.postScale(factor, factor, fx, fy);
        clamp();
        setImageMatrix(matrix);
        notifyZoom();
    }

    public void setZoom(float z) {
        zoomAt(getWidth() * 0.5f, getHeight() * 0.5f, z);
    }

    /** 在已 resetZoom 的基础上恢复倍率，并让图片归一化点 (nx, ny) 回到视野中心。 */
    private void restoreZoom(float nx, float ny, float z) {
        Drawable d = getDrawable();
        if (d == null) return;
        int iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
        int vw = getWidth(), vh = getHeight();
        if (iw <= 0 || ih <= 0 || vw <= 0 || vh <= 0) return;
        float zz = Math.max(1f, Math.min(MAX_ZOOM, z));
        matrix.postScale(zz, zz, vw * 0.5f, vh * 0.5f);
        zoom = zz;
        float[] p = new float[]{nx * iw, ny * ih};
        matrix.mapPoints(p);
        matrix.postTranslate(vw * 0.5f - p[0], vh * 0.5f - p[1]);
        clamp();
        setImageMatrix(matrix);
        notifyZoom();
    }

    private void clamp() {
        Drawable d = getDrawable();
        if (d == null) return;
        int iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
        int vw = getWidth(), vh = getHeight();
        if (iw <= 0 || ih <= 0) return;
        matrix.getValues(vals);
        float scale = vals[Matrix.MSCALE_X];
        float tx = vals[Matrix.MTRANS_X], ty = vals[Matrix.MTRANS_Y];
        float dw = iw * scale, dh = ih * scale;
        float minX = Math.min(0, vw - dw), maxX = Math.max(0, vw - dw);
        float minY = Math.min(0, vh - dh), maxY = Math.max(0, vh - dh);
        if (dw <= vw) tx = (vw - dw) * 0.5f; else tx = Math.max(minX, Math.min(maxX, tx));
        if (dh <= vh) ty = (vh - dh) * 0.5f; else ty = Math.max(minY, Math.min(maxY, ty));
        vals[Matrix.MTRANS_X] = tx;
        vals[Matrix.MTRANS_Y] = ty;
        matrix.setValues(vals);
    }

    /** 屏幕坐标 -> 图片归一化坐标（0..1），超出图片返回 null。 */
    public PointF mapPoint(float sx, float sy) {
        Drawable d = getDrawable();
        if (d == null) return null;
        int iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
        if (iw <= 0 || ih <= 0) return null;
        Matrix inv = new Matrix();
        if (!matrix.invert(inv)) return null;
        float[] p = new float[]{sx, sy};
        inv.mapPoints(p);
        float nx = p[0] / iw, ny = p[1] / ih;
        if (nx < 0 || nx > 1 || ny < 0 || ny > 1) return null;
        return new PointF(nx, ny);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        gestureDetector.onTouchEvent(e);
        scaleDetector.onTouchEvent(e);
        if (e.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN) {
            // 第二根手指落下：正在进行的单指手势立刻收尾，之后的双指缩放不再驱动蒙版
            if (tapListener != null) tapListener.onRelease();
            lastX = e.getX(); lastY = e.getY();
            return true;
        }
        if (scaleDetector.isInProgress()) {
            lastX = e.getX(); lastY = e.getY();
            return true;
        }
        if (e.getPointerCount() > 1) return true;

        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            lastX = e.getX(); lastY = e.getY();
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            if (tapListener != null) {
                PointF p = mapPoint(e.getX(), e.getY());
                if (p != null) tapListener.onDown(p.x, p.y);
            }
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE && panEnabled && zoom > 1.02f) {
            float dx = e.getX() - lastX, dy = e.getY() - lastY;
            lastX = e.getX(); lastY = e.getY();
            matrix.postTranslate(dx, dy);
            clamp();
            setImageMatrix(matrix);
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE && tapListener != null) {
            PointF p = mapPoint(e.getX(), e.getY());
            if (p != null) tapListener.onDrag(p.x, p.y);
            return true;
        }
        if (action == MotionEvent.ACTION_UP) {
            if (tapListener != null) {
                PointF p = mapPoint(e.getX(), e.getY());
                if (p != null) tapListener.onTap(p.x, p.y);
                tapListener.onRelease();
            }
            return true;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            if (tapListener != null) tapListener.onRelease();
            return true;
        }
        return true;
    }
}
