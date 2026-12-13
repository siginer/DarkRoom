package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * 线形图标，24dp 网格，按 View 实际尺寸等比绘制，不引入图片素材。
 *
 * 统一 2dp 描边、圆头圆角；颜色由 setColor() 控制。
 * 新增图标只往后加常量，不要改动已有编号（页面里是按编号引用的）。
 */
public final class M3Icon extends View {

    public static final int HOME = 0;
    public static final int PHOTO = 1;
    public static final int CAMERA = 2;
    public static final int BOLT = 3;
    public static final int SEARCH = 4;
    public static final int STACK = 5;
    public static final int FACE = 6;
    public static final int CHEVRON = 7;
    public static final int BACK = 8;
    public static final int REFRESH = 9;
    public static final int SETTINGS = 10;
    public static final int FOLDER = 11;
    public static final int CLOSE = 12;
    public static final int CHECK = 13;
    public static final int PLUS = 14;
    public static final int MINUS = 15;
    public static final int INFO = 16;
    public static final int WARNING = 17;
    public static final int DOWNLOAD = 18;
    public static final int TRASH = 19;
    public static final int SHARE = 20;
    public static final int PLAY = 21;
    public static final int PAUSE = 22;
    public static final int GRID = 23;
    public static final int LIST = 24;
    public static final int FILTER = 25;
    public static final int STAR = 26;
    public static final int TIMER = 27;
    public static final int SUN = 28;
    public static final int LINK = 29;
    public static final int WIFI = 30;
    public static final int BLUETOOTH = 31;
    public static final int BATTERY = 32;
    public static final int MORE = 33;
    public static final int EDIT = 34;
    public static final int CROP = 35;
    public static final int SLIDERS = 36;
    public static final int LAYERS = 37;
    public static final int EYE = 38;
    public static final int LOCK = 39;
    public static final int SORT = 40;
    public static final int QR = 41;
    public static final int SWAP = 42;
    public static final int ARROW_UP = 43;
    public static final int ARROW_DOWN = 44;
    public static final int TARGET = 45;
    public static final int POWER = 46;
    public static final int SPARKLE = 47;
    public static final int CHEVRON_DOWN = 48;
    public static final int CHEVRON_UP = 49;
    /** 进入净画面：四角向外的角标。 */
    public static final int FULLSCREEN = 50;
    /** 退出净画面：四角向内的箭头。 */
    public static final int FULLSCREEN_EXIT = 51;
    /** 右侧面板展开中：矩形 + 右侧一条竖线。 */
    public static final int PANEL_RIGHT = 52;
    /** 右侧面板已收起：同一个矩形，右侧只剩一条短横。 */
    public static final int PANEL_RIGHT_OFF = 53;
    /** 使用手册：摊开的书。 */
    public static final int BOOK = 54;

    private final int type;
    private int color = M3.ON_SURFACE_VARIANT;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();

    public M3Icon(Context c, int type) {
        super(c);
        this.type = type;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(2f, c.getResources().getDisplayMetrics().density * 1.8f));
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
    }

    public void setColor(int c) { color = c; invalidate(); }
    public int color() { return color; }
    public int type() { return type; }

    private void line(Canvas c, float x1, float y1, float x2, float y2) {
        c.drawLine(x1, y1, x2, y2, p);
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), s = Math.min(w, h);
        if (s <= 0) return;
        float l = (w - s) / 2f, t = (h - s) / 2f;
        p.setColor(color);
        path.reset();
        switch (type) {
            case HOME:
                path.moveTo(l + s * 0.14f, t + s * 0.47f);
                path.lineTo(l + s * 0.50f, t + s * 0.14f);
                path.lineTo(l + s * 0.86f, t + s * 0.47f);
                path.lineTo(l + s * 0.86f, t + s * 0.86f);
                path.lineTo(l + s * 0.14f, t + s * 0.86f);
                path.close();
                c.drawPath(path, p);
                path.reset();
                path.moveTo(l + s * 0.41f, t + s * 0.86f);
                path.lineTo(l + s * 0.41f, t + s * 0.62f);
                path.lineTo(l + s * 0.59f, t + s * 0.62f);
                path.lineTo(l + s * 0.59f, t + s * 0.86f);
                c.drawPath(path, p);
                break;
            case PHOTO:
                c.drawRoundRect(new RectF(l + s * 0.16f, t + s * 0.20f,
                        l + s * 0.84f, t + s * 0.80f), s * 0.10f, s * 0.10f, p);
                c.drawCircle(l + s * 0.36f, t + s * 0.38f, s * 0.055f, p);
                path.moveTo(l + s * 0.20f, t + s * 0.72f);
                path.lineTo(l + s * 0.42f, t + s * 0.50f);
                path.lineTo(l + s * 0.58f, t + s * 0.64f);
                path.lineTo(l + s * 0.70f, t + s * 0.54f);
                path.lineTo(l + s * 0.82f, t + s * 0.70f);
                c.drawPath(path, p);
                break;
            case CAMERA:
                c.drawRoundRect(new RectF(l + s * 0.14f, t + s * 0.30f,
                        l + s * 0.86f, t + s * 0.80f), s * 0.09f, s * 0.09f, p);
                c.drawCircle(l + s * 0.50f, t + s * 0.55f, s * 0.15f, p);
                path.moveTo(l + s * 0.34f, t + s * 0.30f);
                path.lineTo(l + s * 0.40f, t + s * 0.18f);
                path.lineTo(l + s * 0.60f, t + s * 0.18f);
                path.lineTo(l + s * 0.66f, t + s * 0.30f);
                c.drawPath(path, p);
                break;
            case BOLT:
                path.moveTo(l + s * 0.57f, t + s * 0.10f);
                path.lineTo(l + s * 0.28f, t + s * 0.56f);
                path.lineTo(l + s * 0.46f, t + s * 0.56f);
                path.lineTo(l + s * 0.39f, t + s * 0.90f);
                path.lineTo(l + s * 0.73f, t + s * 0.42f);
                path.lineTo(l + s * 0.53f, t + s * 0.42f);
                path.close();
                c.drawPath(path, p);
                break;
            case SEARCH:
                c.drawCircle(l + s * 0.44f, t + s * 0.44f, s * 0.24f, p);
                line(c, l + s * 0.62f, t + s * 0.62f, l + s * 0.82f, t + s * 0.82f);
                break;
            case STACK:
                c.drawRoundRect(new RectF(l + s * 0.18f, t + s * 0.18f,
                        l + s * 0.72f, t + s * 0.72f), s * 0.08f, s * 0.08f, p);
                c.drawRoundRect(new RectF(l + s * 0.28f, t + s * 0.28f,
                        l + s * 0.82f, t + s * 0.82f), s * 0.08f, s * 0.08f, p);
                break;
            case FACE:
                c.drawCircle(l + s * 0.5f, t + s * 0.5f, s * 0.32f, p);
                c.drawCircle(l + s * 0.38f, t + s * 0.42f, s * 0.03f, p);
                c.drawCircle(l + s * 0.62f, t + s * 0.42f, s * 0.03f, p);
                path.moveTo(l + s * 0.38f, t + s * 0.62f);
                path.quadTo(l + s * 0.5f, t + s * 0.72f, l + s * 0.62f, t + s * 0.62f);
                c.drawPath(path, p);
                break;
            case CHEVRON:
                path.moveTo(l + s * 0.40f, t + s * 0.24f);
                path.lineTo(l + s * 0.64f, t + s * 0.50f);
                path.lineTo(l + s * 0.40f, t + s * 0.76f);
                c.drawPath(path, p);
                break;
            case CHEVRON_DOWN:
                path.moveTo(l + s * 0.24f, t + s * 0.40f);
                path.lineTo(l + s * 0.50f, t + s * 0.64f);
                path.lineTo(l + s * 0.76f, t + s * 0.40f);
                c.drawPath(path, p);
                break;
            case CHEVRON_UP:
                path.moveTo(l + s * 0.24f, t + s * 0.60f);
                path.lineTo(l + s * 0.50f, t + s * 0.36f);
                path.lineTo(l + s * 0.76f, t + s * 0.60f);
                c.drawPath(path, p);
                break;
            case BACK:
                path.moveTo(l + s * 0.60f, t + s * 0.22f);
                path.lineTo(l + s * 0.34f, t + s * 0.50f);
                path.lineTo(l + s * 0.60f, t + s * 0.78f);
                c.drawPath(path, p);
                break;
            case REFRESH:
                // 顺时针回环、缺口在右侧；箭头必须长在弧线「终点」并指向缺口。
                // 早前箭头画在起点（-40 度）且朝着弧身内部，读起来就是箭头长在尾巴上。
                // 弧线从 30 度顺时针扫 300 度，终点落在 330 度（右上）。
                c.drawArc(new RectF(l + s * 0.18f, t + s * 0.18f,
                        l + s * 0.82f, t + s * 0.82f), 30, 300, false, p);
                // 终点 (0.777, 0.340) 处沿切线方向 (0.5, 0.866) 的开口 V 形箭头：臂长 0.13、半宽 0.12
                path.moveTo(l + s * 0.608f, t + s * 0.287f);
                path.lineTo(l + s * 0.777f, t + s * 0.340f);
                path.lineTo(l + s * 0.816f, t + s * 0.167f);
                c.drawPath(path, p);
                break;
            case SETTINGS:
                c.drawCircle(l + s * 0.5f, t + s * 0.5f, s * 0.16f, p);
                c.drawCircle(l + s * 0.5f, t + s * 0.5f, s * 0.32f, p);
                break;
            case FOLDER:
                path.moveTo(l + s * 0.16f, t + s * 0.30f);
                path.lineTo(l + s * 0.40f, t + s * 0.30f);
                path.lineTo(l + s * 0.48f, t + s * 0.40f);
                path.lineTo(l + s * 0.84f, t + s * 0.40f);
                path.lineTo(l + s * 0.84f, t + s * 0.78f);
                path.lineTo(l + s * 0.16f, t + s * 0.78f);
                path.close();
                c.drawPath(path, p);
                break;
            case CLOSE:
                line(c, l + s * 0.26f, t + s * 0.26f, l + s * 0.74f, t + s * 0.74f);
                line(c, l + s * 0.74f, t + s * 0.26f, l + s * 0.26f, t + s * 0.74f);
                break;
            case CHECK:
                path.moveTo(l + s * 0.22f, t + s * 0.52f);
                path.lineTo(l + s * 0.42f, t + s * 0.72f);
                path.lineTo(l + s * 0.78f, t + s * 0.30f);
                c.drawPath(path, p);
                break;
            case PLUS:
                line(c, l + s * 0.50f, t + s * 0.22f, l + s * 0.50f, t + s * 0.78f);
                line(c, l + s * 0.22f, t + s * 0.50f, l + s * 0.78f, t + s * 0.50f);
                break;
            case MINUS:
                line(c, l + s * 0.22f, t + s * 0.50f, l + s * 0.78f, t + s * 0.50f);
                break;
            case INFO:
                c.drawCircle(l + s * 0.5f, t + s * 0.5f, s * 0.34f, p);
                line(c, l + s * 0.50f, t + s * 0.46f, l + s * 0.50f, t + s * 0.68f);
                c.drawCircle(l + s * 0.50f, t + s * 0.34f, s * 0.02f, p);
                break;
            case WARNING:
                path.moveTo(l + s * 0.50f, t + s * 0.16f);
                path.lineTo(l + s * 0.88f, t + s * 0.82f);
                path.lineTo(l + s * 0.12f, t + s * 0.82f);
                path.close();
                c.drawPath(path, p);
                line(c, l + s * 0.50f, t + s * 0.42f, l + s * 0.50f, t + s * 0.60f);
                c.drawCircle(l + s * 0.50f, t + s * 0.70f, s * 0.02f, p);
                break;
            case DOWNLOAD:
                line(c, l + s * 0.50f, t + s * 0.16f, l + s * 0.50f, t + s * 0.60f);
                path.moveTo(l + s * 0.32f, t + s * 0.44f);
                path.lineTo(l + s * 0.50f, t + s * 0.62f);
                path.lineTo(l + s * 0.68f, t + s * 0.44f);
                c.drawPath(path, p);
                path.reset();
                path.moveTo(l + s * 0.18f, t + s * 0.66f);
                path.lineTo(l + s * 0.18f, t + s * 0.84f);
                path.lineTo(l + s * 0.82f, t + s * 0.84f);
                path.lineTo(l + s * 0.82f, t + s * 0.66f);
                c.drawPath(path, p);
                break;
            case ARROW_UP:
                line(c, l + s * 0.50f, t + s * 0.80f, l + s * 0.50f, t + s * 0.20f);
                path.moveTo(l + s * 0.30f, t + s * 0.40f);
                path.lineTo(l + s * 0.50f, t + s * 0.20f);
                path.lineTo(l + s * 0.70f, t + s * 0.40f);
                c.drawPath(path, p);
                break;
            case ARROW_DOWN:
                line(c, l + s * 0.50f, t + s * 0.20f, l + s * 0.50f, t + s * 0.80f);
                path.moveTo(l + s * 0.30f, t + s * 0.60f);
                path.lineTo(l + s * 0.50f, t + s * 0.80f);
                path.lineTo(l + s * 0.70f, t + s * 0.60f);
                c.drawPath(path, p);
                break;
            case TRASH:
                line(c, l + s * 0.18f, t + s * 0.30f, l + s * 0.82f, t + s * 0.30f);
                path.moveTo(l + s * 0.40f, t + s * 0.30f);
                path.lineTo(l + s * 0.40f, t + s * 0.20f);
                path.lineTo(l + s * 0.60f, t + s * 0.20f);
                path.lineTo(l + s * 0.60f, t + s * 0.30f);
                c.drawPath(path, p);
                path.reset();
                path.moveTo(l + s * 0.26f, t + s * 0.30f);
                path.lineTo(l + s * 0.30f, t + s * 0.82f);
                path.lineTo(l + s * 0.70f, t + s * 0.82f);
                path.lineTo(l + s * 0.74f, t + s * 0.30f);
                c.drawPath(path, p);
                line(c, l + s * 0.44f, t + s * 0.44f, l + s * 0.44f, t + s * 0.68f);
                line(c, l + s * 0.56f, t + s * 0.44f, l + s * 0.56f, t + s * 0.68f);
                break;
            case SHARE:
                c.drawCircle(l + s * 0.72f, t + s * 0.24f, s * 0.09f, p);
                c.drawCircle(l + s * 0.28f, t + s * 0.50f, s * 0.09f, p);
                c.drawCircle(l + s * 0.72f, t + s * 0.76f, s * 0.09f, p);
                line(c, l + s * 0.35f, t + s * 0.45f, l + s * 0.65f, t + s * 0.29f);
                line(c, l + s * 0.35f, t + s * 0.55f, l + s * 0.65f, t + s * 0.71f);
                break;
            case PLAY:
                path.moveTo(l + s * 0.34f, t + s * 0.22f);
                path.lineTo(l + s * 0.78f, t + s * 0.50f);
                path.lineTo(l + s * 0.34f, t + s * 0.78f);
                path.close();
                c.drawPath(path, p);
                break;
            case PAUSE:
                line(c, l + s * 0.36f, t + s * 0.24f, l + s * 0.36f, t + s * 0.76f);
                line(c, l + s * 0.64f, t + s * 0.24f, l + s * 0.64f, t + s * 0.76f);
                break;
            case GRID:
                c.drawRoundRect(new RectF(l + s * 0.16f, t + s * 0.16f, l + s * 0.44f, t + s * 0.44f), s * 0.05f, s * 0.05f, p);
                c.drawRoundRect(new RectF(l + s * 0.56f, t + s * 0.16f, l + s * 0.84f, t + s * 0.44f), s * 0.05f, s * 0.05f, p);
                c.drawRoundRect(new RectF(l + s * 0.16f, t + s * 0.56f, l + s * 0.44f, t + s * 0.84f), s * 0.05f, s * 0.05f, p);
                c.drawRoundRect(new RectF(l + s * 0.56f, t + s * 0.56f, l + s * 0.84f, t + s * 0.84f), s * 0.05f, s * 0.05f, p);
                break;
            case LIST:
                line(c, l + s * 0.34f, t + s * 0.26f, l + s * 0.82f, t + s * 0.26f);
                line(c, l + s * 0.34f, t + s * 0.50f, l + s * 0.82f, t + s * 0.50f);
                line(c, l + s * 0.34f, t + s * 0.74f, l + s * 0.82f, t + s * 0.74f);
                c.drawCircle(l + s * 0.20f, t + s * 0.26f, s * 0.03f, p);
                c.drawCircle(l + s * 0.20f, t + s * 0.50f, s * 0.03f, p);
                c.drawCircle(l + s * 0.20f, t + s * 0.74f, s * 0.03f, p);
                break;
            case FILTER:
                path.moveTo(l + s * 0.16f, t + s * 0.24f);
                path.lineTo(l + s * 0.84f, t + s * 0.24f);
                path.lineTo(l + s * 0.58f, t + s * 0.54f);
                path.lineTo(l + s * 0.58f, t + s * 0.80f);
                path.lineTo(l + s * 0.42f, t + s * 0.72f);
                path.lineTo(l + s * 0.42f, t + s * 0.54f);
                path.close();
                c.drawPath(path, p);
                break;
            case STAR:
                path.moveTo(l + s * 0.50f, t + s * 0.14f);
                path.lineTo(l + s * 0.62f, t + s * 0.40f);
                path.lineTo(l + s * 0.88f, t + s * 0.42f);
                path.lineTo(l + s * 0.68f, t + s * 0.60f);
                path.lineTo(l + s * 0.76f, t + s * 0.86f);
                path.lineTo(l + s * 0.50f, t + s * 0.72f);
                path.lineTo(l + s * 0.24f, t + s * 0.86f);
                path.lineTo(l + s * 0.32f, t + s * 0.60f);
                path.lineTo(l + s * 0.12f, t + s * 0.42f);
                path.lineTo(l + s * 0.38f, t + s * 0.40f);
                path.close();
                c.drawPath(path, p);
                break;
            case TIMER:
                c.drawCircle(l + s * 0.50f, t + s * 0.54f, s * 0.30f, p);
                line(c, l + s * 0.50f, t + s * 0.54f, l + s * 0.50f, t + s * 0.38f);
                line(c, l + s * 0.42f, t + s * 0.16f, l + s * 0.58f, t + s * 0.16f);
                break;
            case SUN:
                c.drawCircle(l + s * 0.50f, t + s * 0.50f, s * 0.16f, p);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI * i / 4;
                    float cx = (float) Math.cos(a), sy = (float) Math.sin(a);
                    line(c, l + s * (0.50f + 0.26f * cx), t + s * (0.50f + 0.26f * sy),
                            l + s * (0.50f + 0.36f * cx), t + s * (0.50f + 0.36f * sy));
                }
                break;
            case LINK:
                c.drawRoundRect(new RectF(l + s * 0.14f, t + s * 0.36f, l + s * 0.52f, t + s * 0.64f), s * 0.14f, s * 0.14f, p);
                c.drawRoundRect(new RectF(l + s * 0.48f, t + s * 0.36f, l + s * 0.86f, t + s * 0.64f), s * 0.14f, s * 0.14f, p);
                break;
            case WIFI:
                c.drawArc(new RectF(l + s * 0.12f, t + s * 0.20f, l + s * 0.88f, t + s * 0.96f), 225, 90, false, p);
                c.drawArc(new RectF(l + s * 0.28f, t + s * 0.36f, l + s * 0.72f, t + s * 0.80f), 225, 90, false, p);
                c.drawCircle(l + s * 0.50f, t + s * 0.74f, s * 0.04f, p);
                break;
            case BLUETOOTH:
                path.moveTo(l + s * 0.30f, t + s * 0.32f);
                path.lineTo(l + s * 0.70f, t + s * 0.68f);
                path.lineTo(l + s * 0.50f, t + s * 0.86f);
                path.lineTo(l + s * 0.50f, t + s * 0.14f);
                path.lineTo(l + s * 0.70f, t + s * 0.32f);
                path.lineTo(l + s * 0.30f, t + s * 0.68f);
                c.drawPath(path, p);
                break;
            case BATTERY:
                c.drawRoundRect(new RectF(l + s * 0.14f, t + s * 0.32f, l + s * 0.80f, t + s * 0.68f), s * 0.07f, s * 0.07f, p);
                line(c, l + s * 0.86f, t + s * 0.42f, l + s * 0.86f, t + s * 0.58f);
                c.drawRect(new RectF(l + s * 0.24f, t + s * 0.42f, l + s * 0.44f, t + s * 0.58f), p);
                break;
            case MORE:
                c.drawCircle(l + s * 0.24f, t + s * 0.50f, s * 0.04f, p);
                c.drawCircle(l + s * 0.50f, t + s * 0.50f, s * 0.04f, p);
                c.drawCircle(l + s * 0.76f, t + s * 0.50f, s * 0.04f, p);
                break;
            case EDIT:
                path.moveTo(l + s * 0.20f, t + s * 0.80f);
                path.lineTo(l + s * 0.24f, t + s * 0.62f);
                path.lineTo(l + s * 0.66f, t + s * 0.20f);
                path.lineTo(l + s * 0.80f, t + s * 0.34f);
                path.lineTo(l + s * 0.38f, t + s * 0.76f);
                path.close();
                c.drawPath(path, p);
                break;
            case CROP:
                line(c, l + s * 0.26f, t + s * 0.14f, l + s * 0.26f, t + s * 0.74f);
                line(c, l + s * 0.14f, t + s * 0.26f, l + s * 0.74f, t + s * 0.26f);
                line(c, l + s * 0.74f, t + s * 0.86f, l + s * 0.74f, t + s * 0.26f);
                line(c, l + s * 0.86f, t + s * 0.74f, l + s * 0.26f, t + s * 0.74f);
                break;
            case SLIDERS:
                line(c, l + s * 0.18f, t + s * 0.30f, l + s * 0.82f, t + s * 0.30f);
                line(c, l + s * 0.18f, t + s * 0.70f, l + s * 0.82f, t + s * 0.70f);
                c.drawCircle(l + s * 0.38f, t + s * 0.30f, s * 0.08f, p);
                c.drawCircle(l + s * 0.62f, t + s * 0.70f, s * 0.08f, p);
                break;
            case LAYERS:
                path.moveTo(l + s * 0.50f, t + s * 0.16f);
                path.lineTo(l + s * 0.86f, t + s * 0.36f);
                path.lineTo(l + s * 0.50f, t + s * 0.56f);
                path.lineTo(l + s * 0.14f, t + s * 0.36f);
                path.close();
                c.drawPath(path, p);
                path.reset();
                path.moveTo(l + s * 0.14f, t + s * 0.54f);
                path.lineTo(l + s * 0.50f, t + s * 0.74f);
                path.lineTo(l + s * 0.86f, t + s * 0.54f);
                c.drawPath(path, p);
                break;
            case EYE:
                path.moveTo(l + s * 0.12f, t + s * 0.50f);
                path.quadTo(l + s * 0.50f, t + s * 0.18f, l + s * 0.88f, t + s * 0.50f);
                path.quadTo(l + s * 0.50f, t + s * 0.82f, l + s * 0.12f, t + s * 0.50f);
                c.drawPath(path, p);
                c.drawCircle(l + s * 0.50f, t + s * 0.50f, s * 0.10f, p);
                break;
            case LOCK:
                c.drawRoundRect(new RectF(l + s * 0.22f, t + s * 0.44f, l + s * 0.78f, t + s * 0.84f), s * 0.07f, s * 0.07f, p);
                c.drawArc(new RectF(l + s * 0.34f, t + s * 0.16f, l + s * 0.66f, t + s * 0.60f), 180, 180, false, p);
                break;
            case SORT:
                line(c, l + s * 0.26f, t + s * 0.22f, l + s * 0.26f, t + s * 0.78f);
                path.moveTo(l + s * 0.16f, t + s * 0.66f);
                path.lineTo(l + s * 0.26f, t + s * 0.78f);
                path.lineTo(l + s * 0.36f, t + s * 0.66f);
                c.drawPath(path, p);
                path.reset();
                line(c, l + s * 0.74f, t + s * 0.78f, l + s * 0.74f, t + s * 0.22f);
                path.moveTo(l + s * 0.64f, t + s * 0.34f);
                path.lineTo(l + s * 0.74f, t + s * 0.22f);
                path.lineTo(l + s * 0.84f, t + s * 0.34f);
                c.drawPath(path, p);
                break;
            case QR:
                c.drawRect(new RectF(l + s * 0.16f, t + s * 0.16f, l + s * 0.42f, t + s * 0.42f), p);
                c.drawRect(new RectF(l + s * 0.58f, t + s * 0.16f, l + s * 0.84f, t + s * 0.42f), p);
                c.drawRect(new RectF(l + s * 0.16f, t + s * 0.58f, l + s * 0.42f, t + s * 0.84f), p);
                line(c, l + s * 0.58f, t + s * 0.58f, l + s * 0.84f, t + s * 0.58f);
                line(c, l + s * 0.58f, t + s * 0.72f, l + s * 0.72f, t + s * 0.72f);
                line(c, l + s * 0.58f, t + s * 0.84f, l + s * 0.84f, t + s * 0.84f);
                break;
            case SWAP:
                line(c, l + s * 0.20f, t + s * 0.36f, l + s * 0.78f, t + s * 0.36f);
                path.moveTo(l + s * 0.64f, t + s * 0.24f);
                path.lineTo(l + s * 0.78f, t + s * 0.36f);
                path.lineTo(l + s * 0.64f, t + s * 0.48f);
                c.drawPath(path, p);
                path.reset();
                line(c, l + s * 0.80f, t + s * 0.64f, l + s * 0.22f, t + s * 0.64f);
                path.moveTo(l + s * 0.36f, t + s * 0.52f);
                path.lineTo(l + s * 0.22f, t + s * 0.64f);
                path.lineTo(l + s * 0.36f, t + s * 0.76f);
                c.drawPath(path, p);
                break;
            case TARGET:
                c.drawCircle(l + s * 0.50f, t + s * 0.50f, s * 0.30f, p);
                c.drawCircle(l + s * 0.50f, t + s * 0.50f, s * 0.10f, p);
                line(c, l + s * 0.50f, t + s * 0.10f, l + s * 0.50f, t + s * 0.24f);
                line(c, l + s * 0.50f, t + s * 0.76f, l + s * 0.50f, t + s * 0.90f);
                line(c, l + s * 0.10f, t + s * 0.50f, l + s * 0.24f, t + s * 0.50f);
                line(c, l + s * 0.76f, t + s * 0.50f, l + s * 0.90f, t + s * 0.50f);
                break;
            case POWER:
                c.drawArc(new RectF(l + s * 0.22f, t + s * 0.24f, l + s * 0.78f, t + s * 0.80f), -60, 300, false, p);
                line(c, l + s * 0.50f, t + s * 0.14f, l + s * 0.50f, t + s * 0.46f);
                break;
            case SPARKLE:
                path.moveTo(l + s * 0.50f, t + s * 0.14f);
                path.lineTo(l + s * 0.58f, t + s * 0.42f);
                path.lineTo(l + s * 0.86f, t + s * 0.50f);
                path.lineTo(l + s * 0.58f, t + s * 0.58f);
                path.lineTo(l + s * 0.50f, t + s * 0.86f);
                path.lineTo(l + s * 0.42f, t + s * 0.58f);
                path.lineTo(l + s * 0.14f, t + s * 0.50f);
                path.lineTo(l + s * 0.42f, t + s * 0.42f);
                path.close();
                c.drawPath(path, p);
                break;
            case FULLSCREEN:
                // 四角向外的角标
                line(c, l + s * 0.16f, t + s * 0.34f, l + s * 0.16f, t + s * 0.16f);
                line(c, l + s * 0.16f, t + s * 0.16f, l + s * 0.34f, t + s * 0.16f);
                line(c, l + s * 0.66f, t + s * 0.16f, l + s * 0.84f, t + s * 0.16f);
                line(c, l + s * 0.84f, t + s * 0.16f, l + s * 0.84f, t + s * 0.34f);
                line(c, l + s * 0.84f, t + s * 0.66f, l + s * 0.84f, t + s * 0.84f);
                line(c, l + s * 0.84f, t + s * 0.84f, l + s * 0.66f, t + s * 0.84f);
                line(c, l + s * 0.34f, t + s * 0.84f, l + s * 0.16f, t + s * 0.84f);
                line(c, l + s * 0.16f, t + s * 0.84f, l + s * 0.16f, t + s * 0.66f);
                break;
            case FULLSCREEN_EXIT:
                // 四角向内的箭头
                line(c, l + s * 0.16f, t + s * 0.16f, l + s * 0.40f, t + s * 0.40f);
                line(c, l + s * 0.40f, t + s * 0.40f, l + s * 0.40f, t + s * 0.24f);
                line(c, l + s * 0.40f, t + s * 0.40f, l + s * 0.24f, t + s * 0.40f);
                line(c, l + s * 0.84f, t + s * 0.16f, l + s * 0.60f, t + s * 0.40f);
                line(c, l + s * 0.60f, t + s * 0.40f, l + s * 0.60f, t + s * 0.24f);
                line(c, l + s * 0.60f, t + s * 0.40f, l + s * 0.76f, t + s * 0.40f);
                line(c, l + s * 0.16f, t + s * 0.84f, l + s * 0.40f, t + s * 0.60f);
                line(c, l + s * 0.40f, t + s * 0.60f, l + s * 0.40f, t + s * 0.76f);
                line(c, l + s * 0.40f, t + s * 0.60f, l + s * 0.24f, t + s * 0.60f);
                line(c, l + s * 0.84f, t + s * 0.84f, l + s * 0.60f, t + s * 0.60f);
                line(c, l + s * 0.60f, t + s * 0.60f, l + s * 0.60f, t + s * 0.76f);
                line(c, l + s * 0.60f, t + s * 0.60f, l + s * 0.76f, t + s * 0.60f);
                break;
            case PANEL_RIGHT:
                c.drawRoundRect(new RectF(l + s * 0.14f, t + s * 0.20f,
                        l + s * 0.86f, t + s * 0.80f), s * 0.08f, s * 0.08f, p);
                line(c, l + s * 0.64f, t + s * 0.20f, l + s * 0.64f, t + s * 0.80f);
                break;
            case PANEL_RIGHT_OFF:
                c.drawRoundRect(new RectF(l + s * 0.14f, t + s * 0.20f,
                        l + s * 0.86f, t + s * 0.80f), s * 0.08f, s * 0.08f, p);
                line(c, l + s * 0.58f, t + s * 0.50f, l + s * 0.72f, t + s * 0.50f);
                break;
            case BOOK:
                // 摊开的书：两页共用一条书脊
                path.moveTo(l + s * 0.50f, t + s * 0.26f);
                path.lineTo(l + s * 0.18f, t + s * 0.20f);
                path.lineTo(l + s * 0.18f, t + s * 0.78f);
                path.lineTo(l + s * 0.50f, t + s * 0.84f);
                path.lineTo(l + s * 0.82f, t + s * 0.78f);
                path.lineTo(l + s * 0.82f, t + s * 0.20f);
                path.close();
                c.drawPath(path, p);
                line(c, l + s * 0.50f, t + s * 0.26f, l + s * 0.50f, t + s * 0.84f);
                break;
            default:
                c.drawCircle(l + s * 0.5f, t + s * 0.5f, s * 0.30f, p);
                break;
        }
    }
}
