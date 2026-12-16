package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;

/** 支持双指缩放、单指平移、双击放大/适应、按钮缩放的图片视图，并能把屏幕坐标反算成图片归一化坐标。 */
public final class ZoomImageView extends ImageView {

    public interface TapListener {
        void onDown(float nx, float ny);
        void onTap(float nx, float ny);
        void onDrag(float nx, float ny);
        /** 手指抬起 / 取消（无论是否落在图片范围内都会回调）。 */
        void onRelease();
    }

    private static final float MAX_ZOOM = 6f;
    private static final float DOUBLE_TAP_ZOOM = 2.5f;

    private final Matrix matrix = new Matrix();
    private final Matrix base = new Matrix();
    private final float[] vals = new float[9];
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private TapListener tapListener;
    private boolean panEnabled = true;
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
                return true;
            }
            @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                return true;
            }
        });
        gestureDetector = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDoubleTap(MotionEvent e) {
                // 双击：未放大 → 以双击点为中心放大；已放大 → 回到适应
                if (zoom > 1.05f) resetZoom();
                else zoomAt(e.getX(), e.getY(), DOUBLE_TAP_ZOOM);
                return true;
            }
        });
    }

    public void setTapListener(TapListener l) { tapListener = l; }
    public void setPanEnabled(boolean on) { panEnabled = on; }
    public float zoom() { return zoom; }

    @Override public void setImageBitmap(Bitmap bm) {
        super.setImageBitmap(bm);
        post(new Runnable() { @Override public void run() { resetZoom(); } });
    }

    /**
     * 换预览位图但保留用户的缩放 / 平移。
     *
     * <p>编辑时每次调参数渲染都会换一张位图，旧实现每换一次就 resetZoom() 回到「适应」，
     * 表现就是「怎么放大都会弹回去 / 放大不了」。这里：位图尺寸没变（普通参数渲染）时
     * 矩阵原样保留；尺寸变了（旋转 / 裁剪 / 反挤压）时按原倍率与视野中心恢复。</p>
     */
    public void setImageBitmapKeepZoom(final Bitmap bm) {
        if (bm == null) { super.setImageBitmap(null); return; }
        Drawable old = getDrawable();
        int ow = old == null ? 0 : old.getIntrinsicWidth();
        int oh = old == null ? 0 : old.getIntrinsicHeight();
        final float prevZoom = zoom;
        PointF center = null;
        if (ow > 0 && oh > 0 && getWidth() > 0 && getHeight() > 0) {
            center = mapPoint(getWidth() * 0.5f, getHeight() * 0.5f);
        }
        final boolean sameSize = (ow == bm.getWidth() && oh == bm.getHeight());
        super.setImageBitmap(bm);
        if (sameSize && prevZoom > 1.01f) {
            return;                      // 尺寸没变：缩放与平移原样保留
        }
        final PointF c = center;
        post(new Runnable() {
            @Override public void run() {
                if (prevZoom <= 1.01f || c == null) { resetZoom(); return; }
                resetZoom();
                restoreZoom(c.x, c.y, prevZoom);
            }
        });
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
