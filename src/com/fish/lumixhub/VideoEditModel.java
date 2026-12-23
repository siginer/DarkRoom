package com.fish.lumixhub;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.List;

/**
 * 视频剪辑（多轨 / 遮罩 / 变宽还原）的纯 Java 数学与数据模型。
 *
 * <p>不依赖 android.*，可以脱离设备单测（tests 下的 VideoEditModelTest）。导出（OpenGL 着色器）
 * 与预览（CPU 逐像素合成）都只从这里取几何 / 遮罩公式，改公式时两边一起生效。
 *
 * <p>坐标约定：
 * <ul>
 *   <li>「D 空间」= 主轨<b>显示方向</b>的归一化坐标，x、y 都在 [-1,1]，y 向上（半画布）。</li>
 *   <li>「编码画布 NDC」= 实际渲染 / 编码的画布（未旋转的编码尺寸），导出 GL 用它。</li>
 *   <li>遮罩 / 叠加层局部坐标 d_o 也是 [-1,1]²，y 向上，x 向右，作用在图像正向显示上。</li>
 * </ul>
 */
public final class VideoEditModel {

    private VideoEditModel() { }

    /** 变宽还原倍率范围。 */
    public static final float ANAM_MIN = 1.00f;
    public static final float ANAM_MAX = 3.00f;
    /** 叠加片段最短时长（微秒）。 */
    public static final long MIN_OVERLAY_US = 200000L;
    /** 常见变形宽银幕倍率（自动探测对齐用）。 */
    private static final float[] COMMON_ANAM = {1.33f, 1.50f, 1.80f, 2.00f, 2.39f, 2.66f};

    // ==================== 变宽还原（anamorphic desqueeze） ====================

    /** 按旋转元数据换算显示宽高：90° / 270° 交换宽高轴。 */
    public static int[] displaySize(int codedW, int codedH, int rotation) {
        int r = normDeg(rotation);
        if (r == 90 || r == 270) return new int[]{codedH, codedW};
        return new int[]{codedW, codedH};
    }

    public static int normDeg(int deg) {
        int r = deg % 360;
        return r < 0 ? r + 360 : r;
    }

    /** 倍率钳制到 [1.00, 3.00] 并对齐 0.01；NaN / 无穷按关闭（1.00）处理。 */
    public static float clampAnamorphic(float f) {
        if (Float.isNaN(f) || Float.isInfinite(f)) return ANAM_MIN;
        if (f < ANAM_MIN) f = ANAM_MIN;
        if (f > ANAM_MAX) f = ANAM_MAX;
        return Math.round(f * 100f) / 100f;
    }

    /** 是否等于关闭：关闭时整条管线必须是 no-op（与原导出逐像素一致）。 */
    public static boolean anamorphicOff(float f) {
        return clampAnamorphic(f) <= 1.0001f;
    }

    /** 倍率读数：「1.33×」「关」；非预设保留两位小数。 */
    public static String anamorphicText(float f) {
        float c = clampAnamorphic(f);
        if (c <= 1.0001f) return "关";
        if (Math.abs(c - 1.33f) < 0.005f) return "1.33×";
        if (Math.abs(c - 1.50f) < 0.005f) return "1.50×";
        if (Math.abs(c - 1.80f) < 0.005f) return "1.80×";
        if (Math.abs(c - 2.00f) < 0.005f) return "2.00×";
        return String.format(java.util.Locale.US, "%.2f×", c);
    }

    /**
     * 主轨在「编码画布 NDC」里的半宽 / 半高。
     *
     * <p>变宽还原后画面显示宽高比 = 显示宽 × f : 显示高。f≥1 时显示方向横向铺满画布、纵向按 1/f 收缩
     * （上下留黑边）。旋转 90/270 的素材编码轴与显示轴互换，收缩落在编码 x 轴上，所以：
     * 0°/180° → {1, 1/f}；90°/270° → {1/f, 1}。f=1 恒为 {1,1}（与原导出完全一致）。</p>
     */
    public static float[] mainQuad(int rotation, float factor) {
        float f = clampAnamorphic(factor);
        if (f <= 1.0001f) return new float[]{1f, 1f};
        int r = normDeg(rotation);
        if (r == 90 || r == 270) return new float[]{1f / f, 1f};
        return new float[]{1f, 1f / f};
    }

    /** 主轨内容在「显示 D 空间」里的半宽 / 半高：{1, 1/f}（f=1 → {1,1}）。预览（显示方向位图）用它。 */
    public static float[] mainDisplayExtents(float factor) {
        float f = clampAnamorphic(factor);
        return new float[]{1f, f <= 1.0001f ? 1f : 1f / f};
    }

    /** 逆时针旋转（度）。x 向右、y 向上。 */
    public static float[] rot(float x, float y, float deg) {
        double r = Math.toRadians(deg);
        float c = (float) Math.cos(r), s = (float) Math.sin(r);
        return new float[]{x * c - y * s, x * s + y * c};
    }

    /** 遮罩局部坐标旋转（顶点着色器 uniform）：把 aPos 转到显示正向 = 逆时针转 -rotation 度。 */
    public static float[] maskRot(int rotation) {
        double r = Math.toRadians(-normDeg(rotation));
        return new float[]{(float) Math.cos(r), (float) Math.sin(r)};
    }

    // ==================== 2×2 仿射（叠加层变换） ====================

    /** 2×2 线性部分 + 平移：p = M·l + t。 */
    public static final class Mat2 {
        public float m00 = 1f, m01, m10, m11 = 1f;
        public float tx, ty;

        public float[] map(float x, float y) {
            return new float[]{m00 * x + m01 * y + tx, m10 * x + m11 * y + ty};
        }

        public float[] linear(float x, float y) {
            return new float[]{m00 * x + m01 * y, m10 * x + m11 * y};
        }

        public Mat2 copy() {
            Mat2 m = new Mat2();
            m.m00 = m00; m.m01 = m01; m.m10 = m10; m.m11 = m11; m.tx = tx; m.ty = ty;
            return m;
        }

        /** 线性部分求逆，写入 out[0..3] = {i00,i01,i10,i11}；退化返回 false。 */
        public boolean invert(float[] out) {
            float det = m00 * m11 - m01 * m10;
            if (Math.abs(det) < 1e-9f) return false;
            float inv = 1f / det;
            out[0] = m11 * inv; out[1] = -m01 * inv; out[2] = -m10 * inv; out[3] = m00 * inv;
            return true;
        }
    }

    static Mat2 rotMat(float deg) {
        double r = Math.toRadians(deg);
        float c = (float) Math.cos(r), s = (float) Math.sin(r);
        Mat2 m = new Mat2();
        m.m00 = c; m.m01 = -s; m.m10 = s; m.m11 = c;
        return m;
    }

    static Mat2 mul(Mat2 a, Mat2 b) {
        Mat2 m = new Mat2();
        m.m00 = a.m00 * b.m00 + a.m01 * b.m10;
        m.m01 = a.m00 * b.m01 + a.m01 * b.m11;
        m.m10 = a.m10 * b.m00 + a.m11 * b.m10;
        m.m11 = a.m10 * b.m01 + a.m11 * b.m11;
        return m;
    }

    // ==================== 遮罩 ====================

    /**
     * 图层遮罩：无 / 线性渐变 / 椭圆 / 矩形。参数全部归一化，alpha(px,py) 与 GLSL 逐项一致。
     *
     * <p>px、py 是图层局部坐标（[-1,1]，y 向上，作用在图像正向显示上）。羽化 0..1 对应
     * 过渡带半宽 fw = feather × 0.5（线性：沿渐变轴的距离；椭圆：径向距离；矩形：有向距离）。
     * 羽化 = 0 时是硬边阶跃（与着色器同样先判 fw &lt;= 1e-5 走硬边，避免 smoothstep 边界未定义）。</p>
     */
    public static final class Mask {
        public static final int NONE = 0, LINEAR = 1, ELLIPSE = 2, RECT = 3;

        public int type = NONE;
        /** 线性：渐变轴角度（度，0 = 左→右，90 = 下→上），沿轴正向 alpha 从 0 到 1。 */
        public float angleDeg = 0f;
        /** 线性：沿轴偏移 -1..1（0 = 画面中心）。 */
        public float pos = 0f;
        /** 椭圆 / 矩形中心 -1..1。 */
        public float cx = 0f, cy = 0f;
        /** 椭圆半径（半画布 = 1）。 */
        public float rx = 0.5f, ry = 0.5f;
        /** 矩形半宽 / 半高（半画布 = 1）。 */
        public float hw = 0.5f, hh = 0.5f;
        /** 羽化 0..1。 */
        public float feather = 0.2f;
        /** 反转：遮罩内外对调。 */
        public boolean invert = false;

        public Mask() { }

        public boolean isOn() { return type != NONE; }

        /** 切换类型时的参数初值（保持已有参数不动，只把该类型明显非法值拉回默认）。 */
        public void setType(int t) {
            if (t < NONE || t > RECT) t = NONE;
            type = t;
        }

        public void reset() {
            type = NONE; angleDeg = 0f; pos = 0f; cx = 0f; cy = 0f;
            rx = 0.5f; ry = 0.5f; hw = 0.5f; hh = 0.5f; feather = 0.2f; invert = false;
        }

        public Mask copy() {
            Mask m = new Mask();
            m.type = type; m.angleDeg = angleDeg; m.pos = pos; m.cx = cx; m.cy = cy;
            m.rx = rx; m.ry = ry; m.hw = hw; m.hh = hh; m.feather = feather; m.invert = invert;
            return m;
        }

        /** 遮罩在该点的 alpha（0 = 全遮住、1 = 完全显示）。与导出着色器 maskAlpha 同一套数学。 */
        public float alpha(float px, float py) {
            if (type == NONE) return 1f;
            float fw = clamp01(feather) * 0.5f;
            float a;
            if (type == LINEAR) {
                double rad = Math.toRadians(angleDeg);
                float c = (float) Math.cos(rad), s = (float) Math.sin(rad);
                float d = px * c + py * s - pos;
                a = fw <= 1e-5f ? (d >= 0f ? 1f : 0f) : smooth(-fw, fw, d);
            } else if (type == ELLIPSE) {
                float ax = Math.max(1e-4f, rx), ay = Math.max(1e-4f, ry);
                float dx = (px - cx) / ax, dy = (py - cy) / ay;
                float r = (float) Math.sqrt(dx * dx + dy * dy);
                a = fw <= 1e-5f ? (r <= 1f ? 1f : 0f) : 1f - smooth(1f - fw, 1f + fw, r);
            } else {
                float dx = Math.abs(px - cx) - hw, dy = Math.abs(py - cy) - hh;
                float d = Math.max(dx, dy);
                a = fw <= 1e-5f ? (d <= 0f ? 1f : 0f) : 1f - smooth(-fw, fw, d);
            }
            return invert ? 1f - a : a;
        }
    }

    /** 与 GLSL smoothstep 相同：t = clamp((x-e0)/(e1-e0), 0, 1); t*t*(3-2t)。 */
    public static float smooth(float e0, float e1, float x) {
        float t = (x - e0) / (e1 - e0);
        if (t < 0f) t = 0f; else if (t > 1f) t = 1f;
        return t * t * (3f - 2f * t);
    }

    private static float clamp(float v, float lo, float hi) {
        if (Float.isNaN(v)) return lo;
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float clamp01(float v) { return clamp(v, 0f, 1f); }

    // ==================== 叠加片段（V2） ====================

    /** 主轨上方的轨道片段（轨道1/2/3…，每一层是一条可放多个不重叠片段的轨道）。时间线锚点与源入出点分开记。 */
    public static final class Overlay {
        public String path = "";
        public String name = "";
        /** 所在轨道序号（0 = 轨道1，向上递增；同轨片段不可时间重叠）。 */
        public int track = 0;
        /** 时间线上的起点（微秒，锚定主轨输出时间轴）。 */
        public long startUs;
        /** 源素材入点（微秒）。 */
        public long srcInUs;
        /** 时间线上的持续时长（微秒）。 */
        public long durUs;
        /** 源素材总时长（微秒，0 = 未知）。 */
        public long srcDurUs;
        public int srcW = 1, srcH = 1, rotation;
        /** 叠加片段自己的变宽还原倍率。 */
        public float anamorphic = 1f;
        /** 位置：-1..1（单位 = 半画布，0 = 居中）。 */
        public float posX = 0f, posY = 0f;
        /** 缩放：1 = 适配画布。 */
        public float scale = 1f;
        /** 旋转：度，逆时针为正。 */
        public float rotationDeg = 0f;
        /** 不透明度 0..1。 */
        public float opacity = 1f;
        public boolean visible = true;
        public Mask mask = new Mask();
        /** 入场 / 出场动画（片段局部时间，见 VideoMotion.clipFx）。 */
        public VideoMotion.Anim anim = new VideoMotion.Anim();

        public long endUs() { return startUs + durUs; }

        public Overlay copy() {
            Overlay o = new Overlay();
            o.path = path; o.name = name; o.track = track;
            o.startUs = startUs; o.srcInUs = srcInUs; o.durUs = durUs;
            o.srcDurUs = srcDurUs; o.srcW = srcW; o.srcH = srcH; o.rotation = rotation;
            o.anamorphic = anamorphic; o.posX = posX; o.posY = posY; o.scale = scale;
            o.rotationDeg = rotationDeg; o.opacity = opacity; o.visible = visible;
            o.mask = mask == null ? new Mask() : mask.copy();
            o.anim = anim == null ? new VideoMotion.Anim() : anim.copy();
            return o;
        }
    }

    /** 叠加层自然适配主轨画布后的显示半宽 / 半高（D 空间，未乘用户缩放）。 */
    public static float[] overlayFit(int ovDispW, int ovDispH, float ovAnamorphic, float mainDispAspect) {
        float caO = (float) Math.max(1, ovDispW) / Math.max(1, ovDispH);
        float ad = caO * clampAnamorphic(ovAnamorphic);
        float ratio = ad / Math.max(1e-4f, mainDispAspect);
        if (ratio >= 1f) return new float[]{1f, 1f / ratio};
        return new float[]{ratio, 1f};
    }

    /**
     * 叠加层在「主轨显示画布 D 空间」的仿射：D = A·d_o + t。
     * d_o 是叠加层正向显示坐标（[-1,1]²），先按自然比例适配主轨画布，再缩放 / 旋转（逆时针，像素各向同性）/ 平移。
     */
    public static Mat2 overlayDisplay(Overlay ov, float mainDispAspect) {
        int[] od = displaySize(ov.srcW, ov.srcH, ov.rotation);
        float[] fit = overlayFit(od[0], od[1], ov.anamorphic, mainDispAspect);
        float hx0 = fit[0], hy0 = fit[1];
        float s = clamp(ov.scale, 0.01f, 20f);
        double th = Math.toRadians(ov.rotationDeg);
        float c = (float) Math.cos(th), sn = (float) Math.sin(th);
        float caD = Math.max(1e-4f, mainDispAspect);
        Mat2 m = new Mat2();
        m.m00 = hx0 * s * c;
        m.m01 = -hy0 * s * sn / caD;
        m.m10 = hx0 * s * caD * sn;
        m.m11 = hy0 * s * c;
        m.tx = ov.posX;
        m.ty = ov.posY;
        return m;
    }

    /**
     * 叠加层在「主轨编码画布 NDC」的完整仿射（导出 GL 用）：p = Rot(+Rm)·(A·(Rot(-Ro)·l) + t)。
     * 其中 l 是叠加层解码帧的局部坐标 aPos（编码方向），Ro 为叠加层旋转元数据，Rm 为主轨旋转元数据。
     */
    public static Mat2 overlayCoded(Overlay ov, int mainCodedW, int mainCodedH, int mainRotation) {
        int[] md = displaySize(mainCodedW, mainCodedH, mainRotation);
        float caD = (float) Math.max(1, md[0]) / Math.max(1, md[1]);
        Mat2 a = overlayDisplay(ov, caD);
        Mat2 m = mul(rotMat(normDeg(mainRotation)), mul(a, rotMat(-normDeg(ov.rotation))));
        float[] sh = rot(a.tx, a.ty, normDeg(mainRotation));
        m.tx = sh[0];
        m.ty = sh[1];
        return m;
    }

    // ==================== 时间线 ====================

    /** 保留段总时长（= 输出时间线总长）。 */
    public static long totalUs(List<long[]> segs) {
        if (segs == null) return 0L;
        long sum = 0L;
        for (long[] s : segs) if (s != null && s[1] > s[0]) sum += s[1] - s[0];
        return sum;
    }

    /** 第 index 段在输出时间线上的起点。 */
    public static long timelineSegStart(List<long[]> segs, int index) {
        if (segs == null) return 0L;
        long t = 0L;
        for (int i = 0; i < index && i < segs.size(); i++) {
            long[] s = segs.get(i);
            if (s != null && s[1] > s[0]) t += s[1] - s[0];
        }
        return t;
    }

    /** 时间线时间 → {段下标, 源时间}；超出末尾夹到最后一段末尾。 */
    public static long[] sourceAtTimeline(List<long[]> segs, long tUs) {
        if (segs == null || segs.isEmpty()) return new long[]{-1, 0L};
        if (tUs < 0L) tUs = 0L;
        long t = 0L;
        for (int i = 0; i < segs.size(); i++) {
            long[] s = segs.get(i);
            if (s == null || s[1] <= s[0]) continue;
            long len = s[1] - s[0];
            if (tUs < t + len) return new long[]{i, s[0] + (tUs - t)};
            t += len;
        }
        for (int i = segs.size() - 1; i >= 0; i--) {
            long[] s = segs.get(i);
            if (s != null && s[1] > s[0]) return new long[]{i, s[1]};
        }
        return new long[]{-1, 0L};
    }

    /** 源时间（落在 segments.get(index) 内）→ 输出时间线时间。 */
    public static long timelineOfSource(List<long[]> segs, int index, long srcUs) {
        if (segs == null || index < 0 || index >= segs.size()) return 0L;
        long[] s = segs.get(index);
        long v = srcUs - s[0];
        if (v < 0L) v = 0L;
        if (v > s[1] - s[0]) v = s[1] - s[0];
        return timelineSegStart(segs, index) + v;
    }

    public static boolean overlayActive(Overlay ov, long tUs) {
        return ov != null && ov.durUs > 0L && tUs >= ov.startUs && tUs < ov.endUs();
    }

    /** 时间线时间 → 叠加源素材时间（段内夹住）。 */
    public static long overlaySourceUs(Overlay ov, long tUs) {
        long d = tUs - ov.startUs;
        if (d < 0L) d = 0L;
        if (d > ov.durUs) d = ov.durUs;
        long s = ov.srcInUs + d;
        if (ov.srcDurUs > 0L && s > ov.srcDurUs - 1L) s = Math.max(0L, ov.srcDurUs - 1L);
        return s;
    }

    /** 移动叠加片段：起点夹在 [0, 总长 − 时长]。 */
    public static long clampOverlayStart(long wantStart, long durUs, long totalUs) {
        long max = totalUs > 0L ? Math.max(0L, totalUs - Math.max(0L, durUs)) : Long.MAX_VALUE / 4L;
        if (wantStart < 0L) wantStart = 0L;
        if (wantStart > max) wantStart = max;
        return wantStart;
    }

    public static void applyOverlayMove(Overlay ov, long wantStart, long totalUs) {
        ov.startUs = clampOverlayStart(wantStart, ov.durUs, totalUs);
    }

    /**
     * 跨轨竖直拖动落点：纯竖直拖动（want == orig）保持原起点、不因总长夹紧而横移
     * （与「上一层 / 下一层」一致）；有横向位移时才把起点夹进 [0, 总长 − 时长]。
     */
    public static long overlayCrossTrackStart(long origStartUs, long wantStart, long durUs, long totalUs) {
        long orig = Math.max(0L, origStartUs);
        if (wantStart == origStartUs) return orig;
        return clampOverlayStart(wantStart, durUs, totalUs);
    }

    /** 拖动片段吸附结果：startUs = 吸附后的起点；guideUs = 对齐的时间点（未吸附为 -1）。 */
    public static final class Snap {
        public long startUs;
        public long guideUs = -1L;
    }

    /**
     * 拖动片段吸附（纯函数）：若片段起点或末尾与任一目标时间点（0 / 播放头 / 其他片段起止点）
     * 的距离 ≤ thresholdUs，则取最近者吸附；末尾对齐时起点 = 目标 − 时长（起点为负则放弃）。
     * 未吸附时 startUs = wantStart、guideUs = -1。
     */
    public static void snapStartOrEnd(long wantStart, long durUs, long thresholdUs, List<Long> targets, Snap out) {
        if (out == null) return;
        out.startUs = wantStart;
        out.guideUs = -1L;
        if (targets == null || targets.isEmpty() || thresholdUs <= 0L || durUs < 0L) return;
        final long end = wantStart + durUs;
        long bestDist = thresholdUs + 1L, bestStart = wantStart, bestGuide = -1L;
        for (int i = 0; i < targets.size(); i++) {
            Long box = targets.get(i);
            if (box == null) continue;
            long t = box.longValue();
            long ds = t - wantStart;
            if (ds < 0L) ds = -ds;
            if (ds <= thresholdUs && ds < bestDist) {
                bestDist = ds;
                bestStart = t;
                bestGuide = t;
            }
            long de = t - end;
            if (de < 0L) de = -de;
            if (de <= thresholdUs && de < bestDist) {
                long st = t - durUs;
                if (st >= 0L) {
                    bestDist = de;
                    bestStart = st;
                    bestGuide = t;
                }
            }
        }
        if (bestGuide >= 0L) {
            out.startUs = bestStart;
            out.guideUs = bestGuide;
        }
    }

    /**
     * 裁剪手柄单边吸附（纯函数）：把要停靠的单个时间点（裁剪后的起点或末尾）吸附到最近的目标点
     * （0 / 播放头 / 其他片段起止点）；距离 ≤ thresholdUs 才吸附，同距取先遍历到的目标。
     * 未吸附时 startUs = wantUs、guideUs = -1。
     */
    public static void snapPoint(long wantUs, long thresholdUs, List<Long> targets, Snap out) {
        if (out == null) return;
        out.startUs = wantUs;
        out.guideUs = -1L;
        if (targets == null || targets.isEmpty() || thresholdUs <= 0L) return;
        long bestDist = thresholdUs + 1L, bestT = wantUs, bestGuide = -1L;
        for (int i = 0; i < targets.size(); i++) {
            Long box = targets.get(i);
            if (box == null) continue;
            long t = box.longValue();
            long d = t - wantUs;
            if (d < 0L) d = -d;
            if (d <= thresholdUs && d < bestDist) {
                bestDist = d;
                bestT = t;
                bestGuide = t;
            }
        }
        if (bestGuide >= 0L) {
            out.startUs = bestT;
            out.guideUs = bestGuide;
        }
    }

    /** 拖叠加片段左端：起点 / 源入点同步移动，时长反补；不越过源 0 点，不短于 MIN_OVERLAY_US。 */
    public static void applyOverlayTrimLeft(Overlay ov, long wantStart) {
        long delta = wantStart - ov.startUs;
        long minDelta = Math.max(-ov.startUs, -ov.srcInUs);
        long maxDelta = ov.durUs - MIN_OVERLAY_US;
        if (maxDelta < minDelta) maxDelta = minDelta;
        if (delta < minDelta) delta = minDelta;
        if (delta > maxDelta) delta = maxDelta;
        ov.startUs += delta;
        ov.srcInUs += delta;
        ov.durUs -= delta;
    }

    /** 拖叠加片段右端：改时长；不超过源素材剩余长度，也不超过时间线总长。 */
    public static void applyOverlayTrimRight(Overlay ov, long wantEnd, long totalUs) {
        long maxDur = ov.srcDurUs > 0L ? ov.srcDurUs - ov.srcInUs : ov.durUs;
        if (totalUs > 0L) maxDur = Math.min(maxDur, totalUs - ov.startUs);
        if (maxDur < MIN_OVERLAY_US) maxDur = MIN_OVERLAY_US;
        long dur = wantEnd - ov.startUs;
        if (dur < MIN_OVERLAY_US) dur = MIN_OVERLAY_US;
        if (dur > maxDur) dur = maxDur;
        ov.durUs = dur;
    }

    /**
     * 在时间线时间 tUs 处分割第 index 个轨道片段（左右两半都至少 minDurUs 微秒）。
     * 成功：原片段保留为左半（时长 = tUs - startUs），右半副本（同轨、起点 = tUs、源入点顺延 left、
     * 时长 = 原 endUs - tUs，变换 / 遮罩 / 动画原样复制）插入到 index + 1，返回右半下标；
     * 失败（下标越界 / tUs 不在片段内部 / 任一半过短）返回 -1，不改动列表。
     */
    public static int splitOverlay(List<Overlay> ovs, int index, long tUs, long minDurUs) {
        if (ovs == null || index < 0 || index >= ovs.size()) return -1;
        Overlay ov = ovs.get(index);
        if (ov == null || ov.durUs <= 0L) return -1;
        long min = Math.max(1L, minDurUs);
        long left = tUs - ov.startUs;
        long right = ov.endUs() - tUs;
        if (left < min || right < min) return -1;
        Overlay r = ov.copy();
        r.startUs = tUs;
        r.srcInUs = ov.srcInUs + left;
        r.durUs = right;
        ov.durUs = left;
        ovs.add(index + 1, r);
        return index + 1;
    }

    /** 新叠加片段的默认摆位：优先从当前播放头开始，时长尽量吃满主轨剩余（至少 MIN_OVERLAY_US）。 */
    public static Overlay createOverlay(String path, String name, int w, int h, int rotation,
                                        long srcDurUs, long totalUs, long atUs) {
        Overlay o = new Overlay();
        o.path = path == null ? "" : path;
        o.name = name == null ? "" : name;
        o.srcW = Math.max(1, w);
        o.srcH = Math.max(1, h);
        o.rotation = normDeg(rotation);
        o.srcDurUs = Math.max(0L, srcDurUs);
        long total = Math.max(0L, totalUs);
        long srcDur = Math.max(MIN_OVERLAY_US, o.srcDurUs > 0L ? o.srcDurUs : MIN_OVERLAY_US);
        long start = Math.max(0L, atUs);
        if (total > 0L && start > total - MIN_OVERLAY_US) start = Math.max(0L, total - MIN_OVERLAY_US);
        long dur = Math.min(srcDur, total > 0L ? Math.max(0L, total - start) : srcDur);
        if (dur < MIN_OVERLAY_US) {
            start = total > 0L ? Math.max(0L, total - Math.min(srcDur, total)) : 0L;
            dur = Math.min(srcDur, total > 0L ? Math.max(0L, total - start) : srcDur);
        }
        if (dur <= 0L) dur = srcDur;
        if (dur < MIN_OVERLAY_US) dur = MIN_OVERLAY_US;   // 主轨本身极短时也保证叠加最短时长
        o.startUs = start;
        o.durUs = dur;
        o.srcInUs = 0L;
        return o;
    }

    // ==================== 叠加轨道规则（轨道1/2/3…） ====================

    /** 主轨上方最多可用的叠加轨道数（轨道1..轨道12）。 */
    public static final int MAX_OVERLAY_TRACKS = 12;

    /** 轨道序号夹紧到 [0, MAX_OVERLAY_TRACKS-1]。 */
    public static int overlayTrackId(int raw) {
        if (raw < 0) return 0;
        return Math.min(raw, MAX_OVERLAY_TRACKS - 1);
    }

    /** 已使用的叠加轨道数（0..MAX_OVERLAY_TRACKS）：0 表示还没有轨道片段。 */
    public static int overlayTrackCount(List<Overlay> ovs) {
        int max = -1;
        if (ovs != null) {
            for (int i = 0; i < ovs.size(); i++) {
                Overlay o = ovs.get(i);
                if (o == null || o.durUs <= 0L) continue;
                int t = overlayTrackId(o.track);
                if (t > max) max = t;
            }
        }
        return max + 1;
    }

    /** 目标轨道在 [startUs, startUs + durUs) 内是否空闲（忽略 ignoreIdx 自己）。 */
    public static boolean overlayTrackFree(List<Overlay> ovs, int ignoreIdx, int track, long startUs, long durUs) {
        if (ovs == null || durUs <= 0L) return true;
        long endUs = startUs + durUs;
        for (int i = 0; i < ovs.size(); i++) {
            if (i == ignoreIdx) continue;
            Overlay o = ovs.get(i);
            if (o == null || o.durUs <= 0L) continue;
            if (overlayTrackId(o.track) != track) continue;
            if (startUs < o.endUs() && o.startUs < endUs) return false;
        }
        return true;
    }

    /** 从轨道1（track = 0）向上找第一条在该时间段空闲的轨道；都被占用则在最上方新建；已满返回 -1。 */
    public static int overlayFreeTrackFor(List<Overlay> ovs, long startUs, long durUs) {
        int n = overlayTrackCount(ovs);
        for (int t = 0; t < n; t++) {
            if (overlayTrackFree(ovs, -1, t, startUs, durUs)) return t;
        }
        if (n < MAX_OVERLAY_TRACKS) return n;
        return -1;
    }

    /**
     * 同轨水平拖动夹紧：只允许在 fallbackStart 所在的同轨空档内移动，前后被相邻片段夹住
     * （不压、不推、不跳越邻居）；总是返回合法起点。
     */
    public static long clampOverlayStartOnTrack(List<Overlay> ovs, int ignoreIdx, int track, long wantStart,
                                                long durUs, long totalUs, long fallbackStart) {
        long maxStart = totalUs > 0L ? Math.max(0L, totalUs - Math.max(0L, durUs)) : Long.MAX_VALUE / 4L;
        // 按原始起点（不预先夹到总长）判断左右邻居，避免主轨缩短后把原空档判错、与同轨邻居重叠
        long fb = fallbackStart < 0L ? 0L : fallbackStart;
        long lo = 0L;
        long hi = Long.MAX_VALUE / 4L;
        if (ovs != null) {
            for (int i = 0; i < ovs.size(); i++) {
                if (i == ignoreIdx) continue;
                Overlay o = ovs.get(i);
                if (o == null || o.durUs <= 0L) continue;
                if (overlayTrackId(o.track) != track) continue;
                long os = o.startUs, oe = o.endUs();
                if (oe <= fb) {
                    if (oe > lo) lo = oe;          // 左边的同轨片段：贴在其末尾之后
                } else if (os >= fb) {
                    if (os < hi) hi = os;          // 右边的同轨片段：贴在其开头之前
                }
            }
        }
        long upper = maxStart;
        if (hi < Long.MAX_VALUE / 8) upper = Math.min(upper, hi - durUs);
        if (upper < lo) return fb;                 // 空档异常：保持原位置
        long cand = wantStart < lo ? lo : (wantStart > upper ? upper : wantStart);
        if (cand < 0L) cand = 0L;
        if (cand > maxStart) cand = maxStart;
        if (!overlayTrackFree(ovs, ignoreIdx, track, cand, durUs)) return fb;   // 落点仍冲突：保持原位置
        return cand;
    }

    /** 同轨邻居边界：{前一个片段末尾, 后一个片段开头}（没有时分别为 0 / Long.MAX_VALUE/4）。 */
    public static long[] overlayTrackBounds(List<Overlay> ovs, int ignoreIdx, int track, long curStartUs) {
        long prevEnd = 0L;
        long nextStart = Long.MAX_VALUE / 4L;
        if (ovs != null) {
            for (int i = 0; i < ovs.size(); i++) {
                if (i == ignoreIdx) continue;
                Overlay o = ovs.get(i);
                if (o == null || o.durUs <= 0L) continue;
                if (overlayTrackId(o.track) != track) continue;
                if (o.endUs() <= curStartUs && o.endUs() > prevEnd) prevEnd = o.endUs();
                if (o.startUs >= curStartUs && o.startUs < nextStart) nextStart = o.startUs;
            }
        }
        return new long[]{prevEnd, nextStart};
    }

    /**
     * 恢复草稿 / 撤销后整理同轨重叠：合法数据原样不动；若同轨出现重叠，按起点先后把后一段
     * 顺延到前一段末尾（保持片段顺序、不裁剪、不丢片段）。
     */
    public static void resolveOverlayTrackOverlaps(List<Overlay> ovs) {
        if (ovs == null || ovs.size() <= 1) return;
        int[] ids = new int[ovs.size()];
        for (int t = 0; t < MAX_OVERLAY_TRACKS; t++) {
            int cnt = 0;
            for (int i = 0; i < ovs.size(); i++) {
                Overlay o = ovs.get(i);
                if (o == null || o.durUs <= 0L || overlayTrackId(o.track) != t) continue;
                ids[cnt++] = i;
            }
            if (cnt <= 1) continue;
            // 按 (startUs, 原下标) 插入排序，保持同起点时原有顺序
            for (int a = 1; a < cnt; a++) {
                int v = ids[a];
                Overlay ov = ovs.get(v);
                int b = a - 1;
                while (b >= 0) {
                    Overlay ob = ovs.get(ids[b]);
                    if (ob.startUs < ov.startUs || (ob.startUs == ov.startUs && ids[b] < v)) break;
                    ids[b + 1] = ids[b];
                    b--;
                }
                ids[b + 1] = v;
            }
            long prevEnd = 0L;
            for (int k = 0; k < cnt; k++) {
                Overlay o = ovs.get(ids[k]);
                if (o.startUs < prevEnd) o.startUs = prevEnd;
                prevEnd = o.startUs + o.durUs;
            }
        }
    }

    /** 预览 / 导出叠放顺序：轨道序号小（低层）在前，高层在后；同轨按起点先后（稳定排序）。 */
    public static void sortOverlaysForRender(List<Overlay> list) {
        if (list == null || list.size() <= 1) return;
        java.util.Collections.sort(list, new java.util.Comparator<Overlay>() {
            @Override public int compare(Overlay a, Overlay b) {
                int ta = a == null ? 0 : overlayTrackId(a.track);
                int tb = b == null ? 0 : overlayTrackId(b.track);
                if (ta != tb) return ta < tb ? -1 : 1;
                long sa = a == null ? 0L : a.startUs, sb = b == null ? 0L : b.startUs;
                if (sa != sb) return sa < sb ? -1 : 1;
                return 0;
            }
        });
    }

    // ==================== 轨道布局 / 时间线几何 ====================

    /** 轴对齐矩形（时间线绘制用，单位像素）。 */
    public static final class Rect {
        public float l, t, r, b;

        public Rect() { }

        public Rect(float l, float t, float r, float b) {
            this.l = l; this.t = t; this.r = r; this.b = b;
        }

        public float width() { return Math.max(0f, r - l); }
        public boolean empty() { return r <= l; }
    }

    public static float xOf(long us, long originUs, long spanUs, float left, float right) {
        if (spanUs <= 0L) return left;
        double f = (double) (us - originUs) / (double) spanUs;
        return left + (float) ((right - left) * f);
    }

    public static long usOf(float x, long originUs, long spanUs, float left, float right) {
        if (right <= left || spanUs <= 0L) return originUs;
        float f = (x - left) / (right - left);
        if (f < 0f) f = 0f; else if (f > 1f) f = 1f;
        long v = originUs + Math.round((double) f * (double) spanUs);
        long max = originUs + spanUs;
        if (v < originUs) v = originUs;
        if (v > max) v = max;
        return v;
    }

    /** 片段块在轨道上的矩形：裁剪到可视 [left,right]，完全出屏时 l == r（空）。 */
    public static Rect blockRect(long startUs, long endUs, long originUs, long spanUs,
                                 float left, float right, float top, float bottom) {
        float l = xOf(startUs, originUs, spanUs, left, right);
        float r = xOf(endUs, originUs, spanUs, left, right);
        if (l < left) l = left;
        if (r > right) r = right;
        if (r < left) r = left;
        if (l > right) l = right;
        return new Rect(l, top, r, bottom);
    }

    /**
     * 轨道行纵向布局（时间标尺 + V2 叠加轨 + V1 主轨 + A1 原声轨）。
     * 返回 {rulerBottom, v2Top, v2Bottom, v1Top, v1Bottom, a1Top, a1Bottom}，全部夹在 [top, bottom] 内。
     * 矮时间线也能完整放下三条轨道（高度按比例压缩）。
     */
    public static float[] lanes(float top, float bottom, float pad) {
        float h = Math.max(0f, bottom - top);
        if (h <= 0f) return new float[]{top, top, top, top, top, top, top};
        float gap = Math.min(2f, Math.max(1f, pad * 0.12f));
        if (h < 24f) gap = Math.min(gap, h * 0.05f);
        float rulerH = Math.min(pad, h * 0.16f);
        float rest = h - rulerH - gap * 3f;
        if (rest <= 0f) {
            float b = Math.min(bottom, top + rulerH);
            return new float[]{b, b, b, b, b, b, b};
        }
        // 三轨高度：V2 至少约 1.85×pad、A1 至少约 1.5×pad（保证 9sp 轨道标签和一行提示可读），
        // 剩余高度全部给 V1 主轨缩略图；很矮的时间线按比例一起压缩，保证三轨顺序不越界。
        float v2H = clamp(h * 0.17f, pad * 1.85f, pad * 2.4f);
        float a1H = clamp(h * 0.12f, pad * 1.5f, pad * 1.8f);
        float v1H = rest - v2H - a1H;
        if (v1H < rest * 0.2f) {
            float sum = v2H + a1H;
            float allow = rest * 0.80f;
            if (sum > 0f) {
                float k = allow / sum;
                v2H *= k;
                a1H *= k;
            }
            v1H = rest - v2H - a1H;
        }
        float rulerBottom = top + rulerH;
        float v2Top = rulerBottom + gap;
        float v2Bot = v2Top + v2H;
        float v1Top = v2Bot + gap;
        float v1Bot = v1Top + v1H;
        float a1Top = v1Bot + gap;
        return new float[]{rulerBottom, v2Top, v2Bot, v1Top, v1Bot, a1Top, bottom};
    }

    /** 百分比读数（滑杆用）→ 倍率等小工具。 */
    public static float pct(int v) { return v / 100f; }

    // ==================== 容器像素宽高比（pasp）自动探测 ====================

    /**
     * 在字节块里找 MP4 的 {@code pasp} box（4 字节长度 + "pasp" + hSpacing + vSpacing）；
     * 返回 hSpacing / vSpacing（仅接受 1.0..4.0），找不到返回 0。
     */
    public static float parsePasp(byte[] data, int off, int len) {
        if (data == null) return 0f;
        int end = Math.min(data.length, off + Math.max(0, len));
        for (int i = Math.max(off, 4); i + 12 <= end; i++) {
            if (data[i] == 'p' && data[i + 1] == 'a' && data[i + 2] == 's' && data[i + 3] == 'p') {
                if (u32(data, i - 4) != 16L) continue;
                long h = u32(data, i + 4);
                long v = u32(data, i + 8);
                if (h <= 0L || v <= 0L) continue;
                float f = (float) h / (float) v;
                if (f >= 1.001f && f <= 4.0f) return f;
            }
        }
        return 0f;
    }

    private static long u32(byte[] b, int p) {
        return ((long) (b[p] & 255) << 24) | ((long) (b[p + 1] & 255) << 16)
                | ((long) (b[p + 2] & 255) << 8) | (long) (b[p + 3] & 255);
    }

    /** 扫描文件前 64MB 找 pasp；读不到返回 0（自动探测失败以手动设置为准）。 */
    public static float scanPasp(File f) {
        if (f == null || !f.isFile()) return 0f;
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            long limit = Math.min(raf.length(), 64L * 1024L * 1024L);
            byte[] buf = new byte[512 * 1024 + 16];
            long pos = 0L;
            while (pos < limit) {
                int want = (int) Math.min(buf.length, limit - pos);
                raf.seek(pos);
                int got = raf.read(buf, 0, want);
                if (got <= 0) break;
                float r = parsePasp(buf, 0, got);
                if (r > 0f) return r;
                if (got <= 16) break;
                pos += got - 16;
            }
        } catch (Throwable ignored) {
        } finally {
            if (raf != null) try { raf.close(); } catch (Throwable ignored) { }
        }
        return 0f;
    }

    /**
     * 探测到的容器像素宽高比 → 「建议倍率」：对齐常见倍率（误差 0.03 内），否则保留两位小数；无效返回 1。
     *
     * <p>只是给 UI 的建议值：<b>绝不自动启用</b>变宽还原（默认恒为关闭 1.00），必须由用户主动点击建议芯片才套用。</p>
     */
    public static float suggestedAnamorphic(float raw) {
        if (Float.isNaN(raw) || raw < 1.02f || raw > ANAM_MAX) return 1f;
        for (float c : COMMON_ANAM) {
            if (Math.abs(raw - c) <= 0.03f) return c;
        }
        return clampAnamorphic(raw);
    }
}
