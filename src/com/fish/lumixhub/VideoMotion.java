package com.fish.lumixhub;

/**
 * 视频剪辑的转场与入场 / 出场动画数学（纯 Java，不依赖 android.*）。
 * 预览 CPU 合成与导出 GL 都只调用这里，改公式时两边一起生效。
 */
public final class VideoMotion {

    private VideoMotion() { }

    public static final long MIN_TRANSITION_US = 100000L;
    public static final long MAX_TRANSITION_US = 2000000L;
    public static final long MIN_ANIM_US = 100000L;
    public static final long MAX_ANIM_US = 3000000L;
    public static final long DEFAULT_TRANSITION_US = 400000L;
    public static final long DEFAULT_ANIM_US = 300000L;

    // ==================== 转场（主轨相邻片段边界） ====================
    public static final int TR_NONE = 0, TR_DISSOLVE = 1, TR_BLACK = 2, TR_WHITE = 3;
    public static final String[] TRANSITION_NAMES = {"无", "叠化", "闪黑", "闪白"};

    public static final class Transition {
        public int type = TR_NONE;
        public long durUs = DEFAULT_TRANSITION_US;

        public Transition() { }

        public Transition(int type, long durUs) { set(type, durUs); }

        public void set(int type, long durUs) {
            this.type = (type < TR_NONE || type > TR_WHITE) ? TR_NONE : type;
            this.durUs = clampDur(durUs, MIN_TRANSITION_US, MAX_TRANSITION_US, DEFAULT_TRANSITION_US);
        }

        public boolean isOn() { return type != TR_NONE && durUs > 0L; }

        public void reset() { type = TR_NONE; durUs = DEFAULT_TRANSITION_US; }

        public Transition copy() {
            Transition t = new Transition();
            t.type = type;
            t.durUs = durUs;
            return t;
        }
    }

    // ==================== 入场 / 出场动画（片段级） ====================
    public static final int AN_NONE = 0, AN_FADE = 1, AN_ZOOM = 2,
            AN_LEFT = 3, AN_RIGHT = 4, AN_UP = 5, AN_DOWN = 6;
    /** 入场动画名称（按类型下标）。 */
    public static final String[] IN_NAMES = {"无", "淡入", "放大进入", "从左滑入", "从右滑入", "从上滑入", "从下滑入"};
    /** 出场动画名称（按类型下标）。 */
    public static final String[] OUT_NAMES = {"无", "淡出", "缩小退出", "向左滑出", "向右滑出", "向上滑出", "向下滑出"};
    /** 滑动动画位移幅度（D 空间半画布 = 1）。 */
    public static final float SLIDE_AMOUNT = 0.35f;
    /** 缩放动画的起止比例（小端）。 */
    public static final float ZOOM_SMALL = 0.72f;

    public static final class Anim {
        public int inType = AN_NONE;
        public long inUs = DEFAULT_ANIM_US;
        public int outType = AN_NONE;
        public long outUs = DEFAULT_ANIM_US;

        public boolean isOn() { return inType != AN_NONE || outType != AN_NONE; }

        public void reset() {
            inType = AN_NONE; outType = AN_NONE;
            inUs = DEFAULT_ANIM_US; outUs = DEFAULT_ANIM_US;
        }

        public void normalize() {
            if (inType < AN_NONE || inType > AN_DOWN) inType = AN_NONE;
            if (outType < AN_NONE || outType > AN_DOWN) outType = AN_NONE;
            inUs = clampDur(inUs, MIN_ANIM_US, MAX_ANIM_US, DEFAULT_ANIM_US);
            outUs = clampDur(outUs, MIN_ANIM_US, MAX_ANIM_US, DEFAULT_ANIM_US);
        }

        public Anim copy() {
            Anim a = new Anim();
            a.inType = inType; a.inUs = inUs; a.outType = outType; a.outUs = outUs;
            return a;
        }
    }

    /** 一帧的动画包络：alpha 相乘、scale 相乘、位移相加（单位 = 半画布）。 */
    public static final class Fx {
        public float alpha = 1f;
        public float scale = 1f;
        public float dx, dy;

        public void reset() { alpha = 1f; scale = 1f; dx = 0f; dy = 0f; }
    }

    private static long clampDur(long v, long lo, long hi, long def) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v <= 0L ? def : v;
    }

    public static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }

    /** 与 GLSL smoothstep(0,1,x) 相同。 */
    public static float smooth(float x) {
        float t = clamp01(x);
        return t * t * (3f - 2f * t);
    }

    public static String transitionName(int type) {
        return (type >= 0 && type < TRANSITION_NAMES.length) ? TRANSITION_NAMES[type] : TRANSITION_NAMES[0];
    }

    public static String inName(int type) {
        return (type >= 0 && type < IN_NAMES.length) ? IN_NAMES[type] : IN_NAMES[0];
    }

    public static String outName(int type) {
        return (type >= 0 && type < OUT_NAMES.length) ? OUT_NAMES[type] : OUT_NAMES[0];
    }

    /** 入场动画的有效时长（0 = 未启用）；不超过片段时长，避免动画永远播不完。 */
    public static long inDurUs(Anim a, long clipDurUs) {
        if (a == null || a.inType == AN_NONE || clipDurUs <= 0L) return 0L;
        long d = Math.min(a.inUs, MAX_ANIM_US);
        if (d < MIN_ANIM_US) d = MIN_ANIM_US;
        return Math.min(d, clipDurUs);
    }

    /** 出场动画的有效时长（0 = 未启用）；不超过片段时长。 */
    public static long outDurUs(Anim a, long clipDurUs) {
        if (a == null || a.outType == AN_NONE || clipDurUs <= 0L) return 0L;
        long d = Math.min(a.outUs, MAX_ANIM_US);
        if (d < MIN_ANIM_US) d = MIN_ANIM_US;
        return Math.min(d, clipDurUs);
    }

    /**
     * 计算片段局部时间 tUs（0..clipDurUs）时的动画包络。
     * 入场未结束、出场已开始的情况下两者叠加：alpha 相乘、scale 相乘、位移相加。
     */
    public static void clipFx(Anim a, long tUs, long clipDurUs, Fx out) {
        if (out == null) return;
        out.reset();
        if (a == null || clipDurUs <= 0L) return;
        if (tUs < 0L) tUs = 0L;
        if (tUs > clipDurUs) tUs = clipDurUs;
        long inD = inDurUs(a, clipDurUs);
        if (inD > 0L && tUs < inD) {
            applyAnim(a.inType, true, smooth(tUs / (float) inD), out);
        }
        long outD = outDurUs(a, clipDurUs);
        if (outD > 0L && tUs > clipDurUs - outD) {
            applyAnim(a.outType, false, smooth((tUs - (clipDurUs - outD)) / (float) outD), out);
        }
    }

    private static void applyAnim(int type, boolean in, float p, Fx o) {
        switch (type) {
            case AN_FADE:
                o.alpha *= in ? p : (1f - p);
                break;
            case AN_ZOOM:
                o.scale *= in ? (ZOOM_SMALL + (1f - ZOOM_SMALL) * p) : (1f - (1f - ZOOM_SMALL) * p);
                break;
            case AN_LEFT:
                o.dx += in ? -SLIDE_AMOUNT * (1f - p) : -SLIDE_AMOUNT * p;
                break;
            case AN_RIGHT:
                o.dx += in ? SLIDE_AMOUNT * (1f - p) : SLIDE_AMOUNT * p;
                break;
            case AN_UP:
                o.dy += in ? SLIDE_AMOUNT * (1f - p) : SLIDE_AMOUNT * p;
                break;
            case AN_DOWN:
                o.dy += in ? -SLIDE_AMOUNT * (1f - p) : -SLIDE_AMOUNT * p;
                break;
            default:
                break;
        }
    }

    /** 转场在相邻两段长度内允许的有效时长（0 = 不做转场）：不超过任一段长度与 MAX。 */
    public static long transitionDurUs(Transition t, long lenAUs, long lenBUs) {
        if (t == null || !t.isOn()) return 0L;
        long d = Math.min(t.durUs, MAX_TRANSITION_US);
        d = Math.min(d, Math.min(Math.max(0L, lenAUs), Math.max(0L, lenBUs)));
        return d >= MIN_TRANSITION_US ? d : 0L;
    }

    /**
     * 时间线时间 tUs 相对边界 boundaryUs、时长 dUs 的转场进度。
     * 窗口 [boundary - d/2, boundary + d/2)；窗口外返回 -1。p 从 0 到 1，边界点 p = 0.5。
     */
    public static float transitionProgress(long tUs, long boundaryUs, long dUs) {
        if (dUs <= 0L) return -1f;
        long start = boundaryUs - dUs / 2L;
        if (tUs < start || tUs >= start + dUs) return -1f;
        return (tUs - start) / (float) dUs;
    }

    /** 叠化：A→B 的混合权重（0→1）。 */
    public static float dissolveMix(float progress) {
        return smooth(progress);
    }

    /** 闪黑 / 闪白：颜色遮罩强度 0→1→0（峰值在边界 0.5 处）。 */
    public static float flashAmount(float progress) {
        float p = clamp01(progress);
        return 1f - Math.abs(2f * p - 1f);
    }
}
