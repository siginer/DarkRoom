package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;

/** 支持双指缩放、单指平移、双击适应的图片视图，并能把屏幕坐标反算成图片归一化坐标。 */
public final class ZoomImageView extends ImageView {

    public interface TapListener {
        void onDown(float nx, float ny);
        void onTap(float nx, float ny);
        void onDrag(float nx, float ny);
    }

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
                float next = Math.max(1f, Math.min(6f, zoom * factor));
                factor = next / zoom;
                zoom = next;
                matrix.postScale(factor, factor, d.getFocusX(), d.getFocusY());
                clamp();
                setImageMatrix(matrix);
                return true;
            }
        });
        gestureDetector = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDoubleTap(MotionEvent e) {
                resetZoom();
                return true;
            }
        });
    }

    public void setTapListener(TapListener l) { tapListener = l; }
    public void setPanEnabled(boolean on) { panEnabled = on; }
    public float zoom() { return zoom; }

    @Override public void setImageBitmap(android.graphics.Bitmap bm) {
        super.setImageBitmap(bm);
        post(new Runnable() { @Override public void run() { resetZoom(); } });
    }

    @Override public void setImageDrawable(Drawable d) {
        super.setImageDrawable(d);
        post(new Runnable() { @Override public void run() { resetZoom(); } });
    }

    public void resetZoom() {
        Drawable d = getDrawable();
        int vw = getWidth(), vh = getHeight();
        if (d == null || vw <= 0 || vh <= 0) return;
        int iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
        if (iw <= 0 || ih <= 0) return;
        float s = Math.min(vw / (float) iw, vh / (float) ih);
        base.reset();
        base.postScale(s, s);
        base.postTranslate((vw - iw * s) * 0.5f, (vh - ih * s) * 0.5f);
        matrix.set(base);
        zoom = 1f;
        setImageMatrix(matrix);
    }

    public void zoomBy(float factor) {
        float next = Math.max(1f, Math.min(6f, zoom * factor));
        factor = next / zoom;
        zoom = next;
        matrix.postScale(factor, factor, getWidth() * 0.5f, getHeight() * 0.5f);
        clamp();
        setImageMatrix(matrix);
    }

    public void setZoom(float z) {
        float target = Math.max(1f, Math.min(6f, z));
        float factor = target / zoom;
        zoom = target;
        matrix.postScale(factor, factor, getWidth() * 0.5f, getHeight() * 0.5f);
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

        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            lastX = e.getX(); lastY = e.getY();
            getParent().requestDisallowInterceptTouchEvent(true);
            if (tapListener != null) {
                PointF p = mapPoint(e.getX(), e.getY());
                if (p != null) tapListener.onDown(p.x, p.y);
            }
            return true;
        }
        if (e.getActionMasked() == MotionEvent.ACTION_MOVE && panEnabled && zoom > 1.02f) {
            float dx = e.getX() - lastX, dy = e.getY() - lastY;
            lastX = e.getX(); lastY = e.getY();
            matrix.postTranslate(dx, dy);
            clamp();
            setImageMatrix(matrix);
            return true;
        }
        if (e.getActionMasked() == MotionEvent.ACTION_MOVE && tapListener != null) {
            PointF p = mapPoint(e.getX(), e.getY());
            if (p != null) tapListener.onDrag(p.x, p.y);
            return true;
        }
        if (e.getActionMasked() == MotionEvent.ACTION_UP && tapListener != null) {
            PointF p = mapPoint(e.getX(), e.getY());
            if (p != null) tapListener.onTap(p.x, p.y);
            return true;
        }
        return true;
    }
}
