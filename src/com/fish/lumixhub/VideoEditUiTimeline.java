package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;

import java.util.List;
import java.util.Locale;

/**
 * 剪映移动版式多轨时间线（固定居中播放头 / 双指缩放 / 主轨 + 轨道1/2/3…（同轨多片段、可竖直拖动换轨）/ 音频各自独立行，自由摆放不自动补位）。
 *
 * <p>轨道顺序：标尺 → 叠加轨道（轨道N 在最上 … 轨道1 在最下，最上方保留一条空轨可拖入新建）→ 主轨（底层 V1）→ 音频行。
 * 一条叠加轨道可放多个不重叠片段；按住轨道片段可上下拖到其它轨道（松手落到空闲轨道；目标被占用则保持原轨）。
 * 播放头固定在视口水平中点；拖动时冻结视口原点，松手后重新居中。轨道内容与模型直接由 {@link Host} 提供，本 View 只做绘制与手势判定。</p>
 */
public final class VideoEditUiTimeline extends View {

    public static final int SEL_NONE = 0, SEL_MAIN = 1, SEL_OVERLAY = 2, SEL_AUDIO = 3, SEL_TRANSITION = 4;

    private static final int ROW_MAIN = 0, ROW_OVERLAY = 1, ROW_AUDIO = 2, ROW_HINT_OV = 3, ROW_HINT_AUDIO = 4;

    private static final int DRAG_NONE = 0, DRAG_SCRUB = 1, DRAG_MAIN_TRIM = 2,
            DRAG_OV_MOVE = 3, DRAG_OV_LEFT = 4, DRAG_OV_RIGHT = 5,
            DRAG_AU_MOVE = 6, DRAG_AU_LEFT = 7, DRAG_AU_RIGHT = 8, DRAG_MAIN_MOVE = 9;

    /** 时间线向宿主页面取数据 / 回报手势。 */
    public interface Host {
        VideoMainTimeline timeline();
        long totalUs();
        long playheadUs();

        int selKind();
        int selIndex();

        List<VideoEditModel.Overlay> overlays();
        List<VideoAudioClip> audios();
        VideoMotion.Transition transitionAt(int i);

        int stripCount();
        Bitmap stripFrame(int k);
        long durationUs();
        Bitmap overlayThumb(String path);
        /** 当前吸附对齐线时间（-1 = 无）。 */
        long snapGuideUs();
        /** 跨轨拖动时宿主算好的浮层落点（含吸附）；没有时返回 fallbackUs。 */
        long overlayDragPreviewUs(int idx, long fallbackUs);

        void onScrub(long timelineUs, boolean settled);
        void onSelectMain(int idx);
        void onSelectOverlay(int idx);
        void onSelectAudio(int idx);
        void onSelectTransition(int idx);
        void onGestureStart();

        void onMainMove(int idx, long wantStart, boolean settled);
        /** 裁剪：origEdgeUs / origStartUs / origEndUs 为手势按下时的原始边缘；want 为「原边缘 + 水平位移」，位移为 0 时 want == orig。 */
        void onMainTrim(int segIdx, int which, long origEdgeUs, long wantUs, boolean settled);
        void onOverlayMove(int idx, long wantStart, int wantTrack, long origStartUs, int origTrack, boolean settled);
        void onOverlayTrimLeft(int idx, long origStartUs, long wantStart, boolean settled);
        void onOverlayTrimRight(int idx, long origEndUs, long wantEnd, boolean settled);
        void onAudioMove(int idx, long wantStart, boolean settled);
        void onAudioTrimLeft(int idx, long origStartUs, long wantStart, boolean settled);
        void onAudioTrimRight(int idx, long origEndUs, long wantEnd, boolean settled);

        void onAddOverlay();
        void onAddAudio();

        /** 手势被取消 / 双指缩放打断：不重新吸附、不重新夹紧，直接恢复拖动前的起点并清掉吸附预览。 */
        void onMainRestore(int idx, long origStartUs);
        void onOverlayRestore(int idx, long origStartUs, int origTrack);
        void onAudioRestore(int idx, long origStartUs);

        /** 裁剪手势被取消：恢复裁剪前的起点 / 源入点 / 时长（主轨 / 轨道片段 / 音频）。 */
        void onMainTrimRestore(int idx, long origStartUs, long origSrcInUs, long origDurUs);
        void onOverlayTrimRestore(int idx, long origStartUs, long origSrcInUs, long origDurUs);
        void onAudioTrimRestore(int idx, long origStartUs, long origSrcInUs, long origDurUs);
    }

    private final Host host;
    private final float den;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint.FontMetrics fm = new Paint.FontMetrics();
    private final RectF rr = new RectF();
    private final Rect src = new Rect();
    private final Path tri = new Path();

    private final float gutterW, pad, rulerH, rowH, gap;
    private float trackLeft, trackRight, cx;

    private int rowCount;
    private int[] rowType = new int[12];
    private int[] rowIdx = new int[12];
    private float[] rowTop = new float[12];
    private float[] rowBottom = new float[12];
    private float contentH;

    private float magnify = 1f;
    private int dragMode = DRAG_NONE, dragIdx = -1, dragWhich = 0, tapAdd = 0;
    private long dragOrigStartUs, dragOrigSrcInUs, dragOrigDurUs, dragOriginUs, dragSpanUs;
    private float downX, downY, dragLastX;
    private int dragTargetTrack = -1, dragOrigTrack = 0;
    private boolean moved, frozen, pinching, lockParent;
    private long lastTapT;
    private float lastTapX;
    private final int slop;

    private final ScaleGestureDetector scale;

    public VideoEditUiTimeline(Context c, Host host) {
        super(c);
        this.host = host;
        this.den = c.getResources().getDisplayMetrics().density;
        this.gutterW = dp(48f);
        this.pad = dp(4f);
        this.rulerH = dp(22f);
        this.rowH = dp(46f);
        this.gap = dp(3f);
        this.slop = Math.max(4, ViewConfiguration.get(c).getScaledTouchSlop());
        setBackgroundColor(M3.SURFACE);
        p.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        scale = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                pinching = true;
                dragMode = DRAG_NONE; tapAdd = 0; frozen = false;
                return true;
            }
            @Override public boolean onScale(ScaleGestureDetector d) {
                magnify = Math.max(1f, Math.min(64f, magnify * d.getScaleFactor()));
                invalidate();
                return true;
            }
            @Override public void onScaleEnd(ScaleGestureDetector d) {
                invalidate();
            }
        });
        layoutRows();
    }

    private float dp(float v) { return v * den; }

    // ==================== 几何 ====================

    private long total() { return Math.max(1L, host.totalUs()); }

    private long spanUs() {
        long s = (long) (total() / Math.max(1f, magnify));
        return Math.max(100000L, s);
    }

    private double pxPerUs() {
        // 手势期间冻结时间比例：拖动主轨末段等会改变总时长，若比例随总长变化，
        // 预览位置与松手落点会漂移（MOVE / UP 用到的 pxPerUs 必须与绘制一致）。
        long span = frozen ? Math.max(1L, dragSpanUs) : spanUs();
        return Math.max(1f, trackRight - trackLeft) / (double) span;
    }

    private long viewOriginUs() {
        if (frozen) return dragOriginUs;
        return host.playheadUs() - spanUs() / 2L;
    }

    private float xOf(long us) {
        return trackLeft + (float) ((double) (us - viewOriginUs()) * pxPerUs());
    }

    private float xWith(long us, long originUs) {
        return trackLeft + (float) ((double) (us - originUs) * pxPerUs());
    }

    private long tAtDrag(float x) {
        return dragOriginUs + (long) ((double) (x - trackLeft) / pxPerUs());
    }

    private void ensureRows(int n) {
        if (rowType.length >= n) return;
        int cap = Math.max(n, rowType.length * 2);
        rowType = java.util.Arrays.copyOf(rowType, cap);
        rowIdx = java.util.Arrays.copyOf(rowIdx, cap);
        rowTop = java.util.Arrays.copyOf(rowTop, cap);
        rowBottom = java.util.Arrays.copyOf(rowBottom, cap);
    }

    private void addRow(int type, int idx, float top) {
        ensureRows(rowCount + 1);
        rowType[rowCount] = type;
        rowIdx[rowCount] = idx;
        rowTop[rowCount] = top;
        rowBottom[rowCount] = top + rowH;
        rowCount++;
    }

    /** 重新计算轨道行（行数随轨道1/2/3… 与音频数量变化）。可从宿主 UI 线程随时调用。 */
    public void refreshGeometry() {
        updateTrackWidth(getWidth());
        layoutRows();
        requestLayout();
        invalidate();
    }

    /** 时间线内容高度（像素）：标尺 + 所有轨道行 + 底部留白。 */
    public int contentHeight() {
        return (int) Math.ceil(contentH);
    }

    /** 指定音频片段所在行的顶部 y（像素）；找不到返回 -1。供宿主在分割 / 新增后滚动到选中片段。 */
    public int audioRowTop(int idx) {
        for (int r = 0; r < rowCount; r++) {
            if (rowType[r] == ROW_AUDIO && rowIdx[r] == idx) return (int) rowTop[r];
        }
        return -1;
    }

    private void updateTrackWidth(int w) {
        trackLeft = gutterW;
        trackRight = Math.max(trackLeft + dp(40f), w - dp(6f));
        cx = (trackLeft + trackRight) * 0.5f;
    }

    private void layoutRows() {
        rowCount = 0;
        float y = rulerH;
        List<VideoEditModel.Overlay> ovs = host.overlays();
        int usedTracks = VideoEditModel.overlayTrackCount(ovs);
        // 上层轨道在上、轨道1 紧贴主轨；已用轨道上方永远保留一条空轨作为「拖入新建」落点。
        // 没有任何轨道片段时只显示轨道1（空，可点击添加）。
        int topTrack = usedTracks == 0 ? 0 : Math.min(usedTracks, VideoEditModel.MAX_OVERLAY_TRACKS - 1);
        for (int t = topTrack; t >= 0; t--) {
            addRow(ROW_OVERLAY, t, y);
            y += rowH + gap;
        }
        addRow(ROW_MAIN, -1, y);
        y += rowH + gap;
        List<VideoAudioClip> aus = host.audios();
        if (aus == null || aus.isEmpty()) {
            addRow(ROW_HINT_AUDIO, -1, y);
            y += rowH + gap;
        } else {
            for (int i = 0; i < aus.size(); i++) {
                addRow(ROW_AUDIO, i, y);
                y += rowH + gap;
            }
        }
        contentH = y + dp(3f);
    }

    public float zoomMagnify() { return magnify; }

    /** 缩放：factor = 0 复位为 1×，否则按倍率缩放（夹在 1..64）。播放头始终居中。 */
    public void zoom(float factor) {
        magnify = factor == 0f ? 1f : Math.max(1f, Math.min(64f, magnify * factor));
        frozen = false;
        invalidate();
    }

    public void follow() { invalidate(); }

    /** 拖动吸附阈值（时间单位）：约 10dp 对应的时长，随缩放自动变化。 */
    public long snapThresholdUs() {
        double px = pxPerUs();
        if (px <= 0.0) return 0L;
        return Math.max(1000L, (long) (dp(10f) / px));
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        updateTrackWidth(w);
        layoutRows();
    }

    /**
     * ScrollView 会沿滚动方向用 UNSPECIFIED 测量子视图（忽略 LayoutParams.height），
     * 自定义 View 必须按轨道行数给出内容高度，否则高度为 0、整条时间线（标尺 / 轨名 / 片段 / 播放头）都看不见。
     */
    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int wMode = MeasureSpec.getMode(widthMeasureSpec);
        int w = wMode == MeasureSpec.UNSPECIFIED
                ? Math.max(1, getResources().getDisplayMetrics().widthPixels)
                : MeasureSpec.getSize(widthMeasureSpec);
        updateTrackWidth(w);
        layoutRows();
        int wantH = Math.max(1, (int) Math.ceil(contentH));
        setMeasuredDimension(w, resolveSize(wantH, heightMeasureSpec));
    }

    private float rowMid(int i) { return (rowTop[i] + rowBottom[i]) * 0.5f; }

    private int rowAt(float y) {
        for (int i = 0; i < rowCount; i++) {
            if (y >= rowTop[i] && y <= rowBottom[i]) return i;
        }
        return -1;
    }

    // ==================== 绘制 ====================

    private void text(Canvas c, String s, float x, float cy, float sp, int color, Paint.Align align) {
        p.setStyle(Paint.Style.FILL);
        p.setTextSize(sp * den);
        p.setColor(color);
        p.setTextAlign(align);
        p.getFontMetrics(fm);
        c.drawText(s, x, cy - (fm.ascent + fm.descent) * 0.5f, p);
        p.setTextAlign(Paint.Align.LEFT);
    }

    private static long niceStep(float pxPerSec) {
        final long[] steps = {500000L, 1000000L, 2000000L, 5000000L, 10000000L,
                15000000L, 30000000L, 60000000L, 120000000L, 300000000L, 600000000L};
        for (long s : steps) if (pxPerSec * (s / 1000000f) >= 56f) return s;
        return 600000000L;
    }

    private static String tickLabel(long us, long step) {
        long ms = Math.max(0L, us / 1000L);
        long sec = ms / 1000L;
        if (step < 1000000L) return String.format(Locale.US, "%d:%02d.%d", sec / 60L, sec % 60L, (ms / 100L) % 10L);
        return String.format(Locale.US, "%d:%02d", sec / 60L, sec % 60L);
    }

    private static String transitionShort(VideoMotion.Transition tr) {
        if (tr == null || !tr.isOn()) return "+";
        if (tr.type == VideoMotion.TR_DISSOLVE) return "叠";
        if (tr.type == VideoMotion.TR_BLACK) return "黑";
        if (tr.type == VideoMotion.TR_WHITE) return "白";
        return "+";
    }

    private void drawHandles(Canvas c, float l, float r, float top, float bot, int color) {
        float hw = dp(4.5f), bh = Math.max(dp(14f), Math.min(bot - top - dp(8f), dp(26f))), by = (top + bot) * 0.5f;
        if (l >= trackLeft - 1f && l <= trackRight + 1f) drawHandle(c, l, hw, bh, by, color);
        if (r >= trackLeft - 1f && r <= trackRight + 1f) drawHandle(c, r, hw, bh, by, color);
    }

    /** 单个裁剪手柄：4.5dp 宽圆角竖条 + 深色握持刻线，命中区放宽到约 18dp（手指好按）。 */
    private void drawHandle(Canvas c, float x, float hw, float bh, float by, int color) {
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        rr.set(x - hw * 0.5f, by - bh * 0.5f, x + hw * 0.5f, by + bh * 0.5f);
        c.drawRoundRect(rr, hw * 0.5f, hw * 0.5f, p);
        p.setColor(Ui.alpha(M3.BG, 0.72f));
        rr.set(x - dp(0.6f), by - bh * 0.22f, x + dp(0.6f), by + bh * 0.22f);
        c.drawRoundRect(rr, dp(0.6f), dp(0.6f), p);
    }

    /** 画一个轨道片段（缩略图平铺 + 名称 + 选中边框 / 手柄）。ghost=true 表示拖动浮层。 */
    private void drawOverlayClip(Canvas c, VideoEditModel.Overlay ov, int ovIndex, float top, float bot,
                                 long origin, long startUs, boolean ghost, int ghostColor) {
        float l = xWith(startUs, origin), r = xWith(startUs + ov.durUs, origin);
        if (r < trackLeft || l > trackRight) return;
        float cl = Math.max(trackLeft, l), cr = Math.min(trackRight, r);
        if (cr <= cl) return;
        boolean on = host.selKind() == SEL_OVERLAY && host.selIndex() == ovIndex;
        Bitmap th = host.overlayThumb(ov.path);
        int save = c.save();
        c.clipRect(cl, top, cr, bot);
        if (th != null && !th.isRecycled()) {
            float cellW = Math.max(dp(8f), (bot - top) * ((float) th.getWidth() / Math.max(1, th.getHeight())));
            p.setStyle(Paint.Style.FILL);
            p.setColor(M3.SURFACE_CONTAINER_LOWEST);
            c.drawRect(cl, top, cr, bot, p);
            for (float x = cl; x < cr; x += cellW) {
                rr.set(x, top, x + cellW, bot);
                c.drawBitmap(th, null, rr, p);
            }
            p.setColor(Ui.alpha(M3.SURFACE_CONTAINER_LOWEST, (on || ghost) ? 0.22f : 0.5f));
            c.drawRect(cl, top, cr, bot, p);
        } else {
            p.setStyle(Paint.Style.FILL);
            p.setColor((on || ghost) ? Ui.alpha(ghost && ghostColor == M3.ERROR ? M3.ERROR : M3.SAFELIGHT, 0.30f) : M3.SURFACE_CONTAINER_HIGH);
            c.drawRect(cl, top, cr, bot, p);
        }
        if (!ov.visible) {
            p.setColor(Ui.alpha(M3.BG, 0.62f));
            c.drawRect(cl, top, cr, bot, p);
        }
        c.restoreToCount(save);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(dp(ghost ? 2.2f : (on ? 1.8f : 1f)));
        p.setColor(ghost ? ghostColor : (on ? M3.SAFELIGHT : M3.OUTLINE));
        c.drawRect(cl, top, cr, bot, p);
        p.setStyle(Paint.Style.FILL);
        c.save();
        c.clipRect(cl + dp(3f), top, cr - dp(3f), bot);
        String name = (ov.name == null || ov.name.isEmpty()) ? "轨道片段" : ov.name;
        text(c, name, cl + dp(6f), (top + bot) * 0.5f, 10f, M3.ON_SURFACE, Paint.Align.LEFT);
        c.restore();
        if (on && !ghost) drawHandles(c, l, r, top, bot, M3.SAFELIGHT);
        drawAnimBadge(c, cl, cr, top, ov.anim != null && ov.anim.isOn());
    }

    private static boolean trackHasClip(List<VideoEditModel.Overlay> ovs, int track) {
        if (ovs == null) return false;
        for (int i = 0; i < ovs.size(); i++) {
            VideoEditModel.Overlay o = ovs.get(i);
            if (o != null && VideoEditModel.overlayTrackId(o.track) == track) return true;
        }
        return false;
    }

    private boolean selectedOverlayOnTrack(int track, List<VideoEditModel.Overlay> ovs) {
        if (host.selKind() != SEL_OVERLAY || ovs == null) return false;
        int si = host.selIndex();
        if (si < 0 || si >= ovs.size()) return false;
        VideoEditModel.Overlay o = ovs.get(si);
        return o != null && VideoEditModel.overlayTrackId(o.track) == track;
    }

    private int rowForTrack(int track) {
        for (int r = 0; r < rowCount; r++) {
            if (rowType[r] == ROW_OVERLAY && rowIdx[r] == track) return r;
        }
        return -1;
    }

    private VideoEditModel.Overlay overlayAt(int idx) {
        List<VideoEditModel.Overlay> ovs = host.overlays();
        if (ovs == null || idx < 0 || idx >= ovs.size()) return null;
        return ovs.get(idx);
    }

    /** 手指 y 所在的目标轨道（轨道区上方 → 最顶行/空轨；主轨及以下 → 轨道1；缝隙取最近行）。 */
    private int trackAtY(float y) {
        int topTrack = 0, nearest = 0;
        float topRowTop = Float.MAX_VALUE, bestD = Float.MAX_VALUE;
        boolean any = false;
        for (int r = 0; r < rowCount; r++) {
            if (rowType[r] != ROW_OVERLAY) continue;
            if (!any) { any = true; topTrack = rowIdx[r]; topRowTop = rowTop[r]; }
            if (y >= rowTop[r] - gap * 0.5f && y <= rowBottom[r] + gap * 0.5f) return rowIdx[r];
            float d = y < rowTop[r] ? rowTop[r] - y : (y > rowBottom[r] ? y - rowBottom[r] : 0f);
            if (d < bestD) { bestD = d; nearest = rowIdx[r]; }
        }
        if (!any) return 0;
        if (y < topRowTop) return topTrack;
        return nearest;
    }

    private void drawAnimBadge(Canvas c, float cl, float cr, float top, boolean on) {
        if (!on || cr - cl < dp(34f)) return;
        float bx = cr - dp(6f), by = top + dp(10f);
        rr.set(bx - dp(9f), by - dp(7f), bx + dp(2f), by + dp(7f));
        p.setStyle(Paint.Style.FILL);
        p.setColor(Ui.alpha(M3.SAFELIGHT, 0.85f));
        c.drawRoundRect(rr, dp(2f), dp(2f), p);
        text(c, "动", bx - dp(3.5f), by, 8.5f, M3.BG, Paint.Align.CENTER);
    }

    @Override protected void onDraw(Canvas c) {
        final long origin = viewOriginUs();
        final long total = total();
        final float w = getWidth();
        if (w <= 0 || trackRight <= trackLeft) return;
        c.drawColor(M3.SURFACE);

        // ---- 时间标尺 ----
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(1f, dp(1f)));
        p.setColor(M3.OUTLINE);
        c.drawLine(trackLeft, rulerH, trackRight, rulerH, p);
        float pxPerSec = (float) (pxPerUs() * 1000000.0);
        long step = niceStep(pxPerSec);
        long t0 = (origin / step) * step;
        if (origin < 0L && origin % step != 0L) t0 -= step;
        final long endUs = origin + (frozen ? Math.max(1L, dragSpanUs) : spanUs());
        final float phX = xWith(host.playheadUs(), origin);
        final boolean phVisible = phX >= trackLeft - dp(2f) && phX <= trackRight + dp(2f);
        for (long t = t0; t <= endUs + step; t += step) {
            if (t < 0L) continue;
            float x = xWith(t, origin);
            if (x < trackLeft - 1f || x > trackRight + 1f) continue;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, dp(1f)));
            p.setColor(M3.OUTLINE);
            c.drawLine(x, dp(11f), x, rulerH, p);
            String lab = tickLabel(t, step);
            float lx = x + dp(3f);
            p.setTextSize(9f * den);
            float tw = p.measureText(lab);
            // 标签超出右边界或被播放头三角/竖线压住时只保留刻度线，避免截断的「0:」或首字符被遮住
            boolean hitPlayhead = phVisible && lx - dp(1f) <= phX + dp(7f) && lx + tw >= phX - dp(7f);
            if (lx + tw <= trackRight + dp(1f) && !hitPlayhead) {
                text(c, lab, lx, rulerH * 0.48f, 9f, M3.ON_SURFACE_VARIANT, Paint.Align.LEFT);
            }
        }

        // ---- 左侧轨名栏（在裁剪轨道区之前画，保证不被裁掉；用 FontMetrics 垂直居中） ----
        final List<VideoEditModel.Overlay> ovsLabel = host.overlays();
        final int usedTrackLabel = VideoEditModel.overlayTrackCount(ovsLabel);
        for (int i = 0; i < rowCount; i++) {
            String label, sub = null;
            int subColor = M3.TEXT_3;
            switch (rowType[i]) {
                case ROW_MAIN: label = "主轨"; sub = "底层"; break;
                case ROW_OVERLAY: {
                    int t = rowIdx[i];
                    label = "轨道" + (t + 1);
                    if (!trackHasClip(ovsLabel, t)) {
                        sub = usedTrackLabel == 0 ? "点击添加" : "拖入新建";
                    } else if (t == usedTrackLabel - 1) {
                        sub = "最上层";
                        subColor = M3.SAFELIGHT;
                    } else {
                        sub = "叠加层";
                    }
                    break;
                }
                case ROW_AUDIO: label = "音频" + (rowIdx[i] + 1); break;
                case ROW_HINT_OV: label = "轨道"; sub = "点击添加"; break;
                default: label = "音频"; sub = "点击添加"; break;
            }
            boolean activeRow = (rowType[i] == ROW_MAIN && host.selKind() == SEL_MAIN)
                    || (rowType[i] == ROW_OVERLAY && selectedOverlayOnTrack(rowIdx[i], ovsLabel))
                    || (rowType[i] == ROW_AUDIO && host.selKind() == SEL_AUDIO && host.selIndex() == rowIdx[i]);
            c.save();
            c.clipRect(0f, rowTop[i], gutterW - dp(2f), rowBottom[i]);
            if (sub != null) {
                text(c, label, dp(4f), rowMid(i) - dp(5f), 9.5f, activeRow ? M3.ON_SURFACE : M3.TEXT_3, Paint.Align.LEFT);
                text(c, sub, dp(4f), rowMid(i) + dp(6f), 7.5f, subColor, Paint.Align.LEFT);
            } else {
                text(c, label, dp(4f), rowMid(i), 10f, activeRow ? M3.ON_SURFACE : M3.TEXT_3, Paint.Align.LEFT);
            }
            c.restore();
        }

        // ---- 轨道区 ----
        final List<VideoEditModel.Overlay> ovsAll = host.overlays();
        final boolean movingOv = dragMode == DRAG_OV_MOVE && moved && ovsAll != null
                && dragIdx >= 0 && dragIdx < ovsAll.size() && ovsAll.get(dragIdx) != null;
        // 竖直拖动：目标轨 / 浮层起点 / 是否可落下（跨轨取宿主预览落点，含吸附）
        int ghostTrack = -1;
        long ghostStartUs = 0L;
        boolean ghostOk = true;
        if (movingOv) {
            VideoEditModel.Overlay mv0 = ovsAll.get(dragIdx);
            ghostTrack = dragTargetTrack;
            if (VideoEditModel.overlayTrackId(mv0.track) == ghostTrack) {
                ghostStartUs = mv0.startUs;
            } else {
                long fb = VideoEditModel.overlayCrossTrackStart(dragOrigStartUs,
                        dragOrigStartUs + deltaFromDown(dragLastX), mv0.durUs, total());
                ghostStartUs = host.overlayDragPreviewUs(dragIdx, fb);
            }
            ghostOk = VideoEditModel.overlayTrackFree(ovsAll, dragIdx, ghostTrack, ghostStartUs, mv0.durUs);
        }
        c.save();
        c.clipRect(trackLeft, rulerH, trackRight, contentH);
        for (int i = 0; i < rowCount; i++) {
            rr.set(trackLeft, rowTop[i], trackRight, rowBottom[i]);
            p.setStyle(Paint.Style.FILL);
            p.setColor(M3.SURFACE_CONTAINER_LOWEST);
            c.drawRoundRect(rr, dp(3f), dp(3f), p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, dp(1f)));
            p.setColor(M3.OUTLINE_VARIANT);
            c.drawRoundRect(rr, dp(3f), dp(3f), p);
            if (rowType[i] == ROW_OVERLAY) {
                int t = rowIdx[i];
                if (movingOv && t == dragTargetTrack) {
                    // 竖直拖动时的目标轨道高亮（可落下：琥珀色；被占用：错误红）
                    int hiCol = ghostOk ? M3.WARN : M3.ERROR;
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(Ui.alpha(hiCol, 0.10f));
                    c.drawRoundRect(rr, dp(3f), dp(3f), p);
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(dp(1.5f));
                    p.setColor(hiCol);
                    c.drawRoundRect(rr, dp(3f), dp(3f), p);
                }
                if (!trackHasClip(ovsAll, t)) {
                    int usedNow = VideoEditModel.overlayTrackCount(ovsAll);
                    String hint = usedNow == 0 ? "＋ 点击添加片段" : "＋ 拖入片段到这里新建 轨道" + (t + 1);
                    text(c, hint, trackLeft + dp(8f), rowMid(i), 10f, M3.TEXT_3, Paint.Align.LEFT);
                }
            } else if (rowType[i] == ROW_HINT_AUDIO) {
                text(c, "＋ 音频（点击添加）", trackLeft + dp(8f), rowMid(i), 10f, M3.TEXT_3, Paint.Align.LEFT);
            }
        }

        // ---- 主轨片段卡片（自由摆放，允许空隙黑场；不自动补位） ----
        int mi = -1;
        for (int i = 0; i < rowCount; i++) { if (rowType[i] == ROW_MAIN) { mi = i; break; } }
        if (mi < 0) { c.restore(); return; }
        final float mTop = rowTop[mi] + dp(1f), mBot = rowBottom[mi] - dp(1f);
        final VideoMainTimeline tl = host.timeline();
        final List<VideoMainClip> clips = tl.clips;
        final int n = clips.size();
        final int sc = host.stripCount();
        final long durUs = host.durationUs();
        for (int i = 0; i < n; i++) {
            VideoMainClip mc = clips.get(i);
            if (mc == null) continue;
            long st = mc.startUs;
            long len = Math.max(0L, mc.durUs);
            long srcIn = mc.srcInUs, srcEnd = mc.srcInUs + len;
            float l = xWith(st, origin), r = xWith(st + len, origin);
            if (r < trackLeft || l > trackRight) continue;
            float cl = Math.max(trackLeft, l), cr = Math.min(trackRight, r);
            if (cr <= cl) continue;
            boolean on = host.selKind() == SEL_MAIN && host.selIndex() == i;
            boolean drawn = false;
            if (sc > 0 && durUs > 0L) {
                for (int k = 0; k < sc; k++) {
                    Bitmap b = host.stripFrame(k);
                    if (b == null || b.isRecycled()) continue;
                    long c0 = (long) ((double) k / sc * durUs);
                    long c1 = (long) ((double) (k + 1) / sc * durUs);
                    long a0 = Math.max(srcIn, c0), a1 = Math.min(srcEnd, c1);
                    if (a1 <= a0) continue;
                    float x0 = xWith(st + (a0 - srcIn), origin);
                    float x1 = xWith(st + (a1 - srcIn), origin);
                    if (x1 < trackLeft || x0 > trackRight) continue;
                    int bw = b.getWidth(), bh = b.getHeight();
                    float f0 = (float) (a0 - c0) / Math.max(1L, c1 - c0);
                    float f1 = (float) (a1 - c0) / Math.max(1L, c1 - c0);
                    int sx0 = Math.round(f0 * bw);
                    int sx1 = Math.max(sx0 + 1, Math.round(f1 * bw));
                    if (sx1 > bw) sx1 = bw;
                    src.set(Math.min(sx0, bw - 1), 0, sx1, bh);
                    rr.set(Math.max(trackLeft, x0), mTop, Math.min(trackRight, x1), mBot);
                    if (rr.right > rr.left) {
                        int save = c.save();
                        c.clipRect(rr.left, rr.top, rr.right, rr.bottom);
                        c.drawBitmap(b, src, rr, p);
                        c.restoreToCount(save);
                    }
                    drawn = true;
                }
            }
            if (!drawn) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(on ? Ui.alpha(M3.PRIMARY, 0.22f) : M3.SURFACE_CONTAINER_HIGH);
                c.drawRect(cl, mTop, cr, mBot, p);
            }
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(on ? 2f : 1f));
            p.setColor(on ? M3.PRIMARY : Ui.alpha(M3.OUTLINE, 0.9f));
            c.drawRect(cl, mTop, cr, mBot, p);
            p.setStyle(Paint.Style.FILL);
            if (on) drawHandles(c, l, r, mTop, mBot, M3.PRIMARY);
            c.save();
            c.clipRect(cl + dp(3f), mTop, cr - dp(3f), mBot);
            text(c, "片段" + (i + 1) + " · " + String.format(Locale.US, "%.1fs", len / 1000000f),
                    cl + dp(6f), mTop + dp(10f), 9.5f, M3.ON_SURFACE, Paint.Align.LEFT);
            c.restore();
            VideoMotion.Anim an = mc.anim;
            drawAnimBadge(c, cl, cr, mTop, an != null && an.isOn());
        }

        // ---- 叠加轨道（轨道1/2/3…）：每行可放多个不重叠片段 ----
        if (ovsAll != null) {
            for (int row = 0; row < rowCount; row++) {
                if (rowType[row] != ROW_OVERLAY) continue;
                int track = rowIdx[row];
                float top = rowTop[row] + dp(1f), bot = rowBottom[row] - dp(1f);
                for (int i = 0; i < ovsAll.size(); i++) {
                    VideoEditModel.Overlay ov = ovsAll.get(i);
                    if (ov == null || VideoEditModel.overlayTrackId(ov.track) != track) continue;
                    if (movingOv && i == dragIdx) continue;   // 拖动中的片段最后按目标轨道画浮层
                    drawOverlayClip(c, ov, i, top, bot, origin, ov.startUs, false, 0);
                }
            }
            // 竖直拖动浮层：吸附到目标轨道行，跨轨时尚未提交模型（可落下 / 被占用用边框色区分）
            if (movingOv && ghostTrack >= 0) {
                int grow = rowForTrack(ghostTrack);
                if (grow >= 0) {
                    VideoEditModel.Overlay mv = ovsAll.get(dragIdx);
                    drawOverlayClip(c, mv, dragIdx, rowTop[grow] + dp(1f), rowBottom[grow] - dp(1f),
                            origin, ghostStartUs, true, ghostOk ? M3.WARN : M3.ERROR);
                    if (!ghostOk) {
                        // 被占用时在浮层左上角加「已占用」角标，不只靠颜色区分
                        float gl = xWith(ghostStartUs, origin);
                        float bw = dp(36f), bh = dp(14f);
                        float bx0 = Math.max(trackLeft + dp(2f), Math.min(trackRight - bw - dp(2f), gl));
                        rr.set(bx0, rowTop[grow] + dp(3f), bx0 + bw, rowTop[grow] + dp(3f) + bh);
                        p.setStyle(Paint.Style.FILL);
                        p.setColor(M3.ERROR);
                        c.drawRoundRect(rr, dp(3f), dp(3f), p);
                        text(c, "已占用", bx0 + bw * 0.5f, rowTop[grow] + dp(3f) + bh * 0.5f, 8.5f,
                                M3.ON_SURFACE, Paint.Align.CENTER);
                    }
                }
            }
        }

        // ---- 音频轨 ----
        List<VideoAudioClip> aus = host.audios();
        for (int row = 0; row < rowCount; row++) {
            if (rowType[row] != ROW_AUDIO || aus == null) continue;
            int ri = rowIdx[row];
            if (ri < 0 || ri >= aus.size()) continue;
            VideoAudioClip au = aus.get(ri);
            float top = rowTop[row] + dp(1f), bot = rowBottom[row] - dp(1f);
            float l = xWith(au.startUs, origin), r = xWith(au.endUs(), origin);
            boolean on = host.selKind() == SEL_AUDIO && host.selIndex() == ri;
            float cl = Math.max(trackLeft, l), cr = Math.min(trackRight, r);
            if (cr <= cl) continue;
            p.setStyle(Paint.Style.FILL);
            p.setColor(on ? Ui.alpha(M3.CHANNEL_BLUE, 0.44f) : Ui.alpha(M3.CHANNEL_BLUE, 0.24f));
            c.drawRect(cl, top, cr, bot, p);
            // 简单波形装饰（确定性，不表示真实振幅）
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, dp(1f)));
            p.setColor(Ui.alpha(M3.CHANNEL_BLUE, 0.85f));
            float mid = (top + bot) * 0.5f, half = Math.max(dp(2f), (bot - top) * 0.28f);
            for (float x = cl + dp(4f); x < cr - dp(2f); x += dp(4f)) {
                long sec = (long) ((x - l) / Math.max(0.0001, pxPerUs() * 1000000.0));
                int h = (int) ((sec * 2654435761L) >>> 8) & 7;
                float amp = half * (0.35f + h / 7f * 0.65f);
                c.drawLine(x, mid - amp, x, mid + amp, p);
            }
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(on ? 1.8f : 1f));
            p.setColor(on ? M3.SAFELIGHT : M3.OUTLINE);
            c.drawRect(cl, top, cr, bot, p);
            p.setStyle(Paint.Style.FILL);
            c.save();
            c.clipRect(cl + dp(3f), top, cr - dp(3f), bot);
            String name = (au.name == null || au.name.isEmpty()) ? ("音频" + (ri + 1)) : au.name;
            text(c, name, cl + dp(6f), top + dp(9f), 9.5f, M3.ON_SURFACE, Paint.Align.LEFT);
            c.restore();
            if (on) drawHandles(c, l, r, top, bot, M3.SAFELIGHT);
        }

        // ---- 主轨片段交界的转场标记（仅首尾相接的边界有；无 = 加号小方块，有转场高亮） ----
        for (int i = 0; i + 1 < n; i++) {
            long b = tl.boundaryUs(i);
            if (b < 0L) continue;   // 有空隙的边界不能加转场，不画标记
            float bx = xWith(b, origin);
            if (bx < trackLeft - dp(2f) || bx > trackRight + dp(2f)) continue;
            VideoMotion.Transition tr = host.transitionAt(i);
            boolean has = tr != null && tr.isOn();
            boolean sel = host.selKind() == SEL_TRANSITION && host.selIndex() == i;
            float cy = mTop + dp(10f);
            float hs = dp(9f);
            rr.set(bx - hs, cy - hs, bx + hs, cy + hs);
            p.setStyle(Paint.Style.FILL);
            p.setColor(has ? M3.SAFELIGHT : M3.SURFACE_CONTAINER_HIGHEST);
            c.drawRoundRect(rr, dp(3f), dp(3f), p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, dp(sel ? 1.8f : 1f)));
            p.setColor(sel ? M3.PRIMARY : (has ? M3.SAFELIGHT : M3.OUTLINE));
            c.drawRoundRect(rr, dp(3f), dp(3f), p);
            text(c, transitionShort(tr), bx, cy, 8.5f,
                    has ? M3.BG : M3.ON_SURFACE_VARIANT, Paint.Align.CENTER);
        }
        c.restore();

        // ---- 播放头（固定视口水平中点；拖动时随手指 / 冻结原点） ----
        float xc = xWith(host.playheadUs(), origin);
        if (xc >= trackLeft - dp(2f) && xc <= trackRight + dp(2f)) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1.5f, dp(1.5f)));
            p.setColor(M3.SAFELIGHT);
            c.drawLine(xc, dp(2f), xc, contentH, p);
            float d = dp(5f);
            tri.reset();
            tri.moveTo(xc - d, dp(1f));
            tri.lineTo(xc + d, dp(1f));
            tri.lineTo(xc, dp(10f));
            tri.close();
            p.setStyle(Paint.Style.FILL);
            p.setColor(M3.SAFELIGHT);
            c.drawPath(tri, p);
        }

        // ---- 吸附对齐线（拖动片段靠近 0 / 播放头 / 其他片段起止点时显示；画在播放头之上，
        //      吸附到播放头时「对齐」标签仍清晰、虚线不被播放头实线盖住） ----
        final long guideUs = host.snapGuideUs();
        if (guideUs >= 0L) {
            float gx = xWith(guideUs, origin);
            if (gx >= trackLeft - dp(1f) && gx <= trackRight + dp(1f)) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(Math.max(1.5f, dp(1.5f)));
                p.setColor(M3.PRIMARY);
                for (float yy = rulerH + dp(2f); yy < contentH; yy += dp(9f)) {
                    c.drawLine(gx, yy, gx, Math.min(contentH, yy + dp(5f)), p);
                }
                float tw = dp(30f);
                float tx = Math.max(trackLeft, Math.min(trackRight - tw, gx - tw * 0.5f));
                rr.set(tx, rulerH + dp(2f), tx + tw, rulerH + dp(17f));
                p.setStyle(Paint.Style.FILL);
                p.setColor(M3.PRIMARY);
                c.drawRoundRect(rr, dp(3f), dp(3f), p);
                text(c, "对齐", tx + tw * 0.5f, rulerH + dp(9.5f), 8.5f, M3.ON_PRIMARY, Paint.Align.CENTER);
            }
        }
    }

    // ==================== 手势 ====================

    private void startScrub() {
        dragMode = DRAG_SCRUB;
        dragIdx = -1;
    }

    private long deltaFromDown(float x) {
        return (long) ((double) (x - downX) / pxPerUs());
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (host.timeline().clips.isEmpty() || host.totalUs() <= 0L) return false;
        scale.onTouchEvent(e);
        final int act = e.getActionMasked();
        if (act == MotionEvent.ACTION_DOWN) {
            pinching = false;
            downX = e.getX(); downY = e.getY();
            moved = false; tapAdd = 0; dragMode = DRAG_NONE; dragIdx = -1; dragWhich = 0;
            dragOrigStartUs = 0L; dragOrigSrcInUs = 0L; dragOrigDurUs = 0L; dragTargetTrack = -1; dragOrigTrack = 0; dragLastX = 0f;
            lockParent = false;
            dragSpanUs = spanUs();
            dragOriginUs = host.playheadUs() - dragSpanUs / 2L;
            frozen = true;
            // 双击标尺复位到 1×（剪映习惯：双指捏合缩放、双击标尺恢复全览）
            if (downY < rulerH) {
                long nowT = e.getEventTime();
                if (lastTapT != 0L && nowT - lastTapT <= 300L && Math.abs(downX - lastTapX) <= dp(32f)) {
                    lastTapT = 0L;
                    magnify = 1f; frozen = false;
                    invalidate();
                    return true;
                }
                lastTapT = nowT; lastTapX = downX;
            } else {
                lastTapT = 0L;
            }
            onDown(downX, downY);
            // 命中可拖动的片段 / 手柄时立刻接管父级拦截（外层是纵向 ScrollView），
            // 否则竖向拖动换轨会在超过 touch slop 时被父级抢走变成滚动。
            if (lockParent && getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            invalidate();
            return true;
        }
        if (e.getPointerCount() > 1) {
            pinching = true;
            cancelDrag();
            dragMode = DRAG_NONE; dragIdx = -1; tapAdd = 0; frozen = false; lockParent = false;
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
            invalidate();
            return true;
        }
        if (pinching) {
            if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                pinching = false;
                dragMode = DRAG_NONE; dragIdx = -1; tapAdd = 0; frozen = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                invalidate();
            }
            return true;
        }
        switch (act) {
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (!moved && dx * dx + dy * dy > slop * slop) {
                    moved = true;
                    // 真正开始拖动才记撤销点；单纯点选不污染撤销栈
                    if (dragMode != DRAG_NONE && dragMode != DRAG_SCRUB) host.onGestureStart();
                }
                if (!moved || dragMode == DRAG_NONE) return true;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                handleDrag(e.getX(), e.getY());
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (act == MotionEvent.ACTION_UP && !moved && dragMode == DRAG_NONE && tapAdd != 0) {
                    if (tapAdd == 1) host.onAddOverlay(); else host.onAddAudio();
                }
                // 剪映习惯：轻点标尺 / 空白 / 片段任意位置，播放头立即跳到该处并居中
                if (act == MotionEvent.ACTION_UP && !moved && tapAdd == 0 && isTapScrubMode(dragMode)) {
                    host.onScrub(tAtDrag(e.getX()), true);
                }
                if (act == MotionEvent.ACTION_UP && moved && dragMode != DRAG_NONE) {
                    settleDrag(e.getX(), e.getY());
                } else if (act == MotionEvent.ACTION_CANCEL) {
                    // 手势被取消（父级滚动接管等）：拖动中的片段回到原位并清掉吸附预览
                    cancelDrag();
                }
                dragMode = DRAG_NONE; dragIdx = -1; dragWhich = 0; tapAdd = 0; frozen = false;
                dragTargetTrack = -1; dragLastX = 0f; lockParent = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                invalidate();
                return true;
            }
            default:
                break;
        }
        return true;
    }

    /** 手势被取消 / 被双指缩放打断：拖动中的片段回到原位（宿主同步清掉对齐线与跨轨预览）。 */
    private void cancelDrag() {
        if (!moved || dragIdx < 0) return;   // 未超过移动阈值的手势没有改动过模型 / 撤销栈
        if (dragMode == DRAG_MAIN_MOVE) {
            host.onMainRestore(dragIdx, dragOrigStartUs);
        } else if (dragMode == DRAG_OV_MOVE) {
            host.onOverlayRestore(dragIdx, dragOrigStartUs, dragOrigTrack);
        } else if (dragMode == DRAG_AU_MOVE) {
            host.onAudioRestore(dragIdx, dragOrigStartUs);
        } else if (dragMode == DRAG_MAIN_TRIM) {
            host.onMainTrimRestore(dragIdx, dragOrigStartUs, dragOrigSrcInUs, dragOrigDurUs);
        } else if (dragMode == DRAG_OV_LEFT || dragMode == DRAG_OV_RIGHT) {
            host.onOverlayTrimRestore(dragIdx, dragOrigStartUs, dragOrigSrcInUs, dragOrigDurUs);
        } else if (dragMode == DRAG_AU_LEFT || dragMode == DRAG_AU_RIGHT) {
            host.onAudioTrimRestore(dragIdx, dragOrigStartUs, dragOrigSrcInUs, dragOrigDurUs);
        }
    }

    private static boolean isTapScrubMode(int mode) {
        return mode == DRAG_SCRUB;
    }

    /** 裁剪手柄的命中半径：常规 18dp；短片段按自身宽度的 1/4 收窄，保证中间仍可拖动。 */
    private float handleTol(float l, float r) {
        return Math.min(dp(18f), Math.max(dp(8f), (r - l) * 0.25f));
    }

    private void onDown(float x, float y) {
        if (y < rulerH) { startScrub(); return; }
        int row = rowAt(y);
        if (row < 0) { startScrub(); return; }
        int type = rowType[row], ri = rowIdx[row];
        float top = rowTop[row], bot = rowBottom[row];
        if (type == ROW_HINT_OV) { tapAdd = 1; return; }
        if (type == ROW_HINT_AUDIO) { tapAdd = 2; return; }
        final float tol = dp(18f);

        if (type == ROW_MAIN) {
            final VideoMainTimeline tl = host.timeline();
            final List<VideoMainClip> clips = tl.clips;
            final int n = clips.size();
            // 1) 主轨相接边界的转场标记（仅相接边界；片段顶部小方块，点开直达转场面板）
            for (int i = 0; i + 1 < n; i++) {
                long b = tl.boundaryUs(i);
                if (b < 0L) continue;
                float bx = xWith(b, dragOriginUs);
                if (Math.abs(x - bx) <= dp(15f) && y <= top + dp(22f)) {
                    host.onSelectTransition(i);
                    return;
                }
            }
            // 2) 选中片段后才启用两端裁剪手柄（避免第一下就误裁；短片段自动收窄命中区）
            final int selMain = host.selKind() == SEL_MAIN ? host.selIndex() : -1;
            if (selMain >= 0 && selMain < n) {
                VideoMainClip mc = clips.get(selMain);
                if (mc != null) {
                    float l = xWith(mc.startUs, dragOriginUs), r = xWith(mc.endUs(), dragOriginUs);
                    float tolI = Math.min(tol, handleTol(l, r));
                    boolean dl = Math.abs(x - l) <= tolI, dr = Math.abs(x - r) <= tolI;
                    if (dl || dr) {
                        boolean left = dl && (Math.abs(x - l) <= Math.abs(x - r));
                        dragMode = DRAG_MAIN_TRIM;
                        dragIdx = selMain;
                        dragWhich = left ? 1 : 2;
                        dragOrigStartUs = mc.startUs;
                        dragOrigSrcInUs = mc.srcInUs;
                        dragOrigDurUs = mc.durUs;
                        lockParent = true;
                        return;
                    }
                }
            }
            // 3) 片段内：选中并横向拖动改起点（不压前后片段、不推动其他轨道）；空隙 / 空白：拖播放头
            for (int i = 0; i < n; i++) {
                VideoMainClip mc = clips.get(i);
                if (mc == null) continue;
                float l = xWith(mc.startUs, dragOriginUs), r = xWith(mc.endUs(), dragOriginUs);
                if (x >= l && x <= r) {
                    if (!(host.selKind() == SEL_MAIN && host.selIndex() == i)) host.onSelectMain(i);
                    dragIdx = i;
                    dragOrigStartUs = mc.startUs;
                    dragMode = DRAG_MAIN_MOVE;
                    lockParent = true;
                    return;
                }
            }
            startScrub();
            return;
        }

        if (type == ROW_OVERLAY) {
            // 一行轨道可含多个片段：按所在轨道 + 片段命中；空轨点按添加，已有片段的空隙拖播放头
            List<VideoEditModel.Overlay> ovs = host.overlays();
            int track = ri;
            boolean hasAny = false;
            if (ovs != null) {
                for (int i = 0; i < ovs.size(); i++) {
                    VideoEditModel.Overlay o = ovs.get(i);
                    if (o != null && VideoEditModel.overlayTrackId(o.track) == track) { hasAny = true; break; }
                }
                int best = -1;
                for (int i = 0; i < ovs.size(); i++) {
                    VideoEditModel.Overlay ov = ovs.get(i);
                    if (ov == null || VideoEditModel.overlayTrackId(ov.track) != track) continue;
                    float l = xWith(ov.startUs, dragOriginUs), r = xWith(ov.endUs(), dragOriginUs);
                    if (x >= l && x <= r) { best = i; break; }
                }
                if (best < 0) {
                    for (int i = 0; i < ovs.size(); i++) {
                        VideoEditModel.Overlay ov = ovs.get(i);
                        if (ov == null || VideoEditModel.overlayTrackId(ov.track) != track) continue;
                        float l = xWith(ov.startUs, dragOriginUs), r = xWith(ov.endUs(), dragOriginUs);
                        if (x >= l - dp(10f) && x <= r + dp(10f)) { best = i; break; }
                    }
                }
                if (best >= 0) {
                    VideoEditModel.Overlay ov = ovs.get(best);
                    boolean already = host.selKind() == SEL_OVERLAY && host.selIndex() == best;
                    if (!already) host.onSelectOverlay(best);
                    dragIdx = best;
                    dragOrigStartUs = ov.startUs;
                    dragOrigSrcInUs = ov.srcInUs;
                    dragOrigDurUs = ov.durUs;
                    dragOrigTrack = VideoEditModel.overlayTrackId(ov.track);
                    dragTargetTrack = dragOrigTrack;
                    dragMode = DRAG_OV_MOVE;
                    lockParent = true;
                    if (already) {
                        float l = xWith(ov.startUs, dragOriginUs), r = xWith(ov.endUs(), dragOriginUs);
                        float tolI = Math.min(tol, handleTol(l, r));
                        if (Math.abs(x - l) <= tolI && Math.abs(x - l) <= Math.abs(x - r)) dragMode = DRAG_OV_LEFT;
                        else if (Math.abs(x - r) <= tolI) dragMode = DRAG_OV_RIGHT;
                    }
                    return;
                }
            }
            if (!hasAny) { tapAdd = 1; return; }
            startScrub();
            return;
        }

        if (type == ROW_AUDIO) {
            List<VideoAudioClip> aus = host.audios();
            if (aus != null && ri >= 0 && ri < aus.size()) {
                VideoAudioClip c = aus.get(ri);
                float l = xWith(c.startUs, dragOriginUs), r = xWith(c.endUs(), dragOriginUs);
                if (x >= l - tol && x <= r + tol) {
                    boolean already = host.selKind() == SEL_AUDIO && host.selIndex() == ri;
                    if (!already) host.onSelectAudio(ri);
                    dragIdx = ri;
                    dragOrigStartUs = c.startUs;
                    dragOrigSrcInUs = c.srcInUs;
                    dragOrigDurUs = c.durUs;
                    dragMode = DRAG_AU_MOVE;
                    lockParent = true;
                    if (already) {
                        float tolI = Math.min(tol, handleTol(l, r));
                        if (Math.abs(x - l) <= tolI && Math.abs(x - l) <= Math.abs(x - r)) dragMode = DRAG_AU_LEFT;
                        else if (Math.abs(x - r) <= tolI) dragMode = DRAG_AU_RIGHT;
                    }
                    return;
                }
            }
            startScrub();
            return;
        }

        startScrub();
    }

    private void handleDrag(float x, float y) {
        switch (dragMode) {
            case DRAG_SCRUB:
                host.onScrub(tAtDrag(x), false);
                break;
            case DRAG_MAIN_MOVE:
                host.onMainMove(dragIdx, dragOrigStartUs + deltaFromDown(x), false);
                break;
            case DRAG_MAIN_TRIM: {
                long origEdge = dragWhich == 1 ? dragOrigStartUs : dragOrigStartUs + dragOrigDurUs;
                host.onMainTrim(dragIdx, dragWhich, origEdge, origEdge + deltaFromDown(x), false);
                break;
            }
            case DRAG_OV_MOVE: {
                long want = dragOrigStartUs + deltaFromDown(x);
                int tt = trackAtY(y);
                dragTargetTrack = tt;
                dragLastX = x;
                // 通知宿主计算落点与吸附预览：同轨实时提交模型，跨轨只更新浮层与对齐线（松手才提交）
                host.onOverlayMove(dragIdx, want, tt, dragOrigStartUs, dragOrigTrack, false);
                break;
            }
            case DRAG_OV_LEFT:
                host.onOverlayTrimLeft(dragIdx, dragOrigStartUs, dragOrigStartUs + deltaFromDown(x), false);
                break;
            case DRAG_OV_RIGHT:
                host.onOverlayTrimRight(dragIdx, dragOrigStartUs + dragOrigDurUs,
                        dragOrigStartUs + dragOrigDurUs + deltaFromDown(x), false);
                break;
            case DRAG_AU_MOVE:
                host.onAudioMove(dragIdx, dragOrigStartUs + deltaFromDown(x), false);
                break;
            case DRAG_AU_LEFT:
                host.onAudioTrimLeft(dragIdx, dragOrigStartUs, dragOrigStartUs + deltaFromDown(x), false);
                break;
            case DRAG_AU_RIGHT:
                host.onAudioTrimRight(dragIdx, dragOrigStartUs + dragOrigDurUs,
                        dragOrigStartUs + dragOrigDurUs + deltaFromDown(x), false);
                break;
            default:
                break;
        }
    }

    private void settleDrag(float x, float y) {
        switch (dragMode) {
            case DRAG_SCRUB:
                host.onScrub(tAtDrag(x), true);
                break;
            case DRAG_MAIN_MOVE:
                host.onMainMove(dragIdx, dragOrigStartUs + deltaFromDown(x), true);
                break;
            case DRAG_MAIN_TRIM: {
                long origEdge = dragWhich == 1 ? dragOrigStartUs : dragOrigStartUs + dragOrigDurUs;
                host.onMainTrim(dragIdx, dragWhich, origEdge, origEdge + deltaFromDown(x), true);
                break;
            }
            case DRAG_OV_MOVE: {
                int tt = trackAtY(y);   // 以松手位置判定目标轨（最后一次 MOVE 与 UP 可能跨行）
                host.onOverlayMove(dragIdx, dragOrigStartUs + deltaFromDown(x), tt, dragOrigStartUs, dragOrigTrack, true);
                break;
            }
            case DRAG_OV_LEFT:
                host.onOverlayTrimLeft(dragIdx, dragOrigStartUs, dragOrigStartUs + deltaFromDown(x), true);
                break;
            case DRAG_OV_RIGHT:
                host.onOverlayTrimRight(dragIdx, dragOrigStartUs + dragOrigDurUs,
                        dragOrigStartUs + dragOrigDurUs + deltaFromDown(x), true);
                break;
            case DRAG_AU_MOVE:
                host.onAudioMove(dragIdx, dragOrigStartUs + deltaFromDown(x), true);
                break;
            case DRAG_AU_LEFT:
                host.onAudioTrimLeft(dragIdx, dragOrigStartUs, dragOrigStartUs + deltaFromDown(x), true);
                break;
            case DRAG_AU_RIGHT:
                host.onAudioTrimRight(dragIdx, dragOrigStartUs + dragOrigDurUs,
                        dragOrigStartUs + dragOrigDurUs + deltaFromDown(x), true);
                break;
            default:
                break;
        }
    }
}
