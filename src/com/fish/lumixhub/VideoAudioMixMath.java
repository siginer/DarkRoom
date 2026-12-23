package com.fish.lumixhub;

import java.util.ArrayList;
import java.util.List;

/**
 * 视频剪辑导出引擎新增能力的纯 Java 数学（不依赖 android.*，可脱离设备单测）：
 * <ul>
 *   <li>主轨 / 叠加层的入场 / 出场动画几何：在 {@link VideoEditModel} 的 D 空间 / 编码画布换算上叠加
 *       {@link VideoMotion.Fx}（alpha 之外的部分：缩放与 D 空间平移）；</li>
 *   <li>主轨相邻片段转场：生效边界（有效时长 / 边界时间 / 窗口）与窗口判定；</li>
 *   <li>独立音频轨混音：44.1kHz 立体声 16-bit PCM 的声道转换、流式线性重采样、硬限幅叠加。</li>
 * </ul>
 *
 * <p>导出 GL 与（如需对齐的）预览只取这一套公式；改动时两边一起生效。</p>
 */
public final class VideoAudioMixMath {

    private VideoAudioMixMath() { }

    // ==================== 一、主轨 / 叠加层动画几何 ====================

    /**
     * 主轨 V1 在「编码画布 NDC」里的仿射（含入场 / 出场动画）：
     * <pre>
     * 基础：coded = diag(mq0, mq1) · aPos      （变宽还原；mq = VideoEditModel.mainQuad(rotation, anamorphic)）
     * 动画：scale 是 D 空间各向同性缩放 → coded 线性部分整体乘 scale（旋转正交，D 空间均匀缩放 = 编码画布均匀缩放）；
     *       (dx, dy) 是 D 空间平移（半画布、y 向上）→ coded 平移 = rot(dx, dy, +rotation)。
     * 即：coded = scale · diag(mq0, mq1) · aPos + rot(dx, dy, normDeg(rotation))
     * </pre>
     * 无动画（fx = null，或 alpha=1 / scale=1 / dx=dy=0）时与旧导出几何逐项相同。
     */
    public static void mainAffine(VideoMotion.Fx fx, float mq0, float mq1, int rotation, VideoEditModel.Mat2 out) {
        if (out == null) return;
        float s = fx == null ? 1f : fx.scale;
        float dx = fx == null ? 0f : fx.dx;
        float dy = fx == null ? 0f : fx.dy;
        if (Float.isNaN(s)) s = 1f;
        if (Float.isNaN(dx)) dx = 0f;
        if (Float.isNaN(dy)) dy = 0f;
        out.m00 = mq0 * s;
        out.m01 = 0f;
        out.m10 = 0f;
        out.m11 = mq1 * s;
        float[] sh = VideoEditModel.rot(dx, dy, VideoEditModel.normDeg(rotation));
        out.tx = sh[0];
        out.ty = sh[1];
    }

    /**
     * 叠加层在「编码画布 NDC」里的完整仿射（含入场 / 出场动画）：
     * <pre>
     * D 空间：D = fx.scale · (A · d_o) + t + (fx.dx, fx.dy)，A/t 为 VideoEditModel.overlayDisplay(ov, caD)；
     * 编码画布：p = Rot(+Rm) · (A' · Rot(-Ro) · l) + rot(t'.x, t'.y, +Rm)
     * </pre>
     * 与 {@link VideoEditModel#overlayCoded} 完全同构；fx 为单位量时结果与 overlayCoded 相同。
     */
    public static VideoEditModel.Mat2 overlayAffine(VideoEditModel.Overlay ov, VideoMotion.Fx fx,
                                                    int mainCodedW, int mainCodedH, int mainRotation) {
        int[] md = VideoEditModel.displaySize(mainCodedW, mainCodedH, mainRotation);
        float caD = (float) Math.max(1, md[0]) / Math.max(1, md[1]);
        VideoEditModel.Mat2 a = VideoEditModel.overlayDisplay(ov, caD);
        float s = fx == null ? 1f : fx.scale;
        float dx = fx == null ? 0f : fx.dx;
        float dy = fx == null ? 0f : fx.dy;
        if (Float.isNaN(s)) s = 1f;
        if (Float.isNaN(dx)) dx = 0f;
        if (Float.isNaN(dy)) dy = 0f;
        a.m00 *= s; a.m01 *= s; a.m10 *= s; a.m11 *= s;
        a.tx += dx;
        a.ty += dy;
        int rm = VideoEditModel.normDeg(mainRotation);
        VideoEditModel.Mat2 m = VideoEditModel.mul(VideoEditModel.rotMat(rm),
                VideoEditModel.mul(a, VideoEditModel.rotMat(-VideoEditModel.normDeg(ov.rotation))));
        float[] sh = VideoEditModel.rot(a.tx, a.ty, rm);
        m.tx = sh[0];
        m.ty = sh[1];
        return m;
    }

    // ==================== 二、主轨转场边界 ====================

    /** 一条生效的主轨转场（第 index 段与第 index+1 段之间的边界窗口）。 */
    public static final class Boundary {
        /** 边界下标：第 index 段（A）与第 index+1 段（B）之间。 */
        public final int index;
        /** VideoMotion.TR_*（非 NONE）。 */
        public final int type;
        /** 有效转场时长（已限制 ≤ 相邻两段较短者与 MAX，≥ MIN）。 */
        public final long durUs;
        /** 边界在输出时间线上的时间 = offsets[index + 1]。 */
        public final long boundaryUs;
        /** 是否叠化（其余为闪黑 / 闪白）。 */
        public final boolean dissolve;

        Boundary(int index, int type, long durUs, long boundaryUs) {
            this.index = index;
            this.type = type;
            this.durUs = durUs;
            this.boundaryUs = boundaryUs;
            this.dissolve = type == VideoMotion.TR_DISSOLVE;
        }

        /** 窗口起点 = boundaryUs - durUs / 2（与 VideoMotion.transitionProgress 同一算式）。 */
        public long startUs() { return boundaryUs - durUs / 2L; }

        /** 窗口终点（开）= startUs + durUs。 */
        public long endUs() { return startUs() + durUs; }

        /** 时间线 tUs 是否落在半开窗口 [startUs, endUs) 内（等价于 transitionProgress >= 0）。 */
        public boolean covers(long tUs) { return tUs >= startUs() && tUs < endUs(); }
    }

    private static final Boundary[] EMPTY_BOUNDARIES = new Boundary[0];

    /** 判定相邻主轨片段是否首尾相接（可做转场）的容差，与 VideoMainTimeline.TOUCH_TOL_US 一致。 */
    public static final long TOUCH_TOL_US = 1000L;

    /**
     * 预计算所有生效边界：对边界 i 取 transitions.get(i)（缺省 / 空 = 无转场），
     * d = VideoMotion.transitionDurUs(tr, len_i, len_{i+1})（d 已限制 ≤ 两段较短者与 MAX，< MIN 返回 0）。
     * 只返回 d > 0 且相邻两段首尾相接（后段起点 − 前段终点 ≤ TOUCH_TOL_US，中间没有空隙）的边界，按 i 递增；
     * 有空隙的边界不做转场。由于 d ≤ 相邻段长，相邻两条边界的窗口互不重叠（最多端点相接）。
     *
     * @param segLens     每段时长（endUs - startUs）
     * @param offsets     每段在输出时间线上的绝对起点（offsets[i+1] 即边界 i 的时间）
     * @param transitions 边界转场列表（下标 i = 段 i 与段 i+1 之间）
     */
    public static Boundary[] buildBoundaries(long[] segLens, long[] offsets, List<VideoMotion.Transition> transitions) {
        if (segLens == null || offsets == null || segLens.length < 2 || transitions == null || transitions.isEmpty()) {
            return EMPTY_BOUNDARIES;
        }
        List<Boundary> list = new ArrayList<Boundary>();
        int n = Math.min(segLens.length - 1, transitions.size());
        for (int i = 0; i < n; i++) {
            long prevEndUs = offsets[i] + segLens[i];
            if (offsets[i + 1] - prevEndUs > TOUCH_TOL_US) continue;   // 中间有空隙：不做转场
            VideoMotion.Transition t = transitions.get(i);
            long d = VideoMotion.transitionDurUs(t, segLens[i], segLens[i + 1]);
            if (d > 0L) list.add(new Boundary(i, t.type, d, offsets[i + 1]));
        }
        if (list.isEmpty()) return EMPTY_BOUNDARIES;
        return list.toArray(new Boundary[list.size()]);
    }

    /**
     * 时间线时间 tUs 上生效的转场；没有返回 null。
     * 窗口 [boundaryUs - d/2, boundaryUs + d/2)：窗口外返回 null，边界点 p = 0.5（与 transitionProgress 一致）。
     */
    public static Boundary activeBoundary(Boundary[] bs, long tUs) {
        if (bs == null) return null;
        for (int i = 0; i < bs.length; i++) {
            Boundary b = bs[i];
            if (b.covers(tUs)) return b;
        }
        return null;
    }

    /** 叠化权重：A 权重 = 1 - mix，B 权重 = mix（mix = VideoMotion.dissolveMix(p)）。 */
    public static float dissolveWeightB(long tUs, Boundary b) {
        float p = VideoMotion.transitionProgress(tUs, b.boundaryUs, b.durUs);
        return p < 0f ? 0f : VideoMotion.dissolveMix(p);
    }

    /** 闪黑 / 闪白覆盖强度（0→1→0，边界处最强）；窗口外 0。 */
    public static float flashStrength(long tUs, Boundary b) {
        float p = VideoMotion.transitionProgress(tUs, b.boundaryUs, b.durUs);
        return p < 0f ? 0f : VideoMotion.flashAmount(p);
    }

    // ==================== 二·五、主轨自由时间线（绝对起点 / 允许空隙） ====================

    /**
     * 解析主轨各段在输出时间线上的绝对起点（微秒）：
     * timelineStartUs[i] >= 0 时用显式绝对起点（允许首段之前 / 段与段之间留空，空隙 = 黑场）；
     * < 0 时接在前一段结束处（旧行为：累计首尾相接）。
     * 若顺序上出现重叠（显式起点早于前段结束 / 乱序），后段起点夹到不小于前段结束，避免时间戳倒退。
     * 返回数组与 lens 等长；输出总时长见 {@link #timelineTotalUs}。
     */
    public static long[] resolveTimelineOffsets(long[] timelineStartUs, long[] lens) {
        int n = lens == null ? 0 : lens.length;
        long[] offsets = new long[n];
        long end = 0L;
        for (int i = 0; i < n; i++) {
            long len = Math.max(0L, lens[i]);
            long tl = (timelineStartUs != null && i < timelineStartUs.length && timelineStartUs[i] >= 0L)
                    ? timelineStartUs[i] : end;
            if (i > 0 && tl < end) tl = end;
            if (tl < 0L) tl = 0L;
            offsets[i] = tl;
            end = tl + len;
        }
        return offsets;
    }

    /** 主轨输出总时长 = 最后一个主轨段的起点 + 该段时长（空输入 0）；全旧模式时即各段时长之和。 */
    public static long timelineTotalUs(long[] offsets, long[] lens) {
        if (offsets == null || lens == null || offsets.length == 0 || lens.length == 0) return 0L;
        int i = Math.min(offsets.length, lens.length) - 1;
        return offsets[i] + Math.max(0L, lens[i]);
    }

    // ==================== 三、混音 PCM / 重采样数学 ====================

    /** 混音采样率（输出音轨固定 44.1kHz 立体声 AAC-LC）。 */
    public static final int RATE = 44100;
    public static final int CHANNELS = 2;
    /** 一帧立体声 16-bit 的字节数。 */
    public static final int FRAME_BYTES = 4;
    /** 混音临时文件按块读改写时的块大小（帧）。 */
    public static final int MIX_BLOCK_FRAMES = 2048;
    public static final int PCM_MAX = 32767;
    public static final int PCM_MIN = -32768;

    /** 时间线微秒 → 混音采样数（四舍五入）。 */
    public static long samplesForUs(long us) {
        if (us <= 0L) return 0L;
        return (us * RATE + 500000L) / 1000000L;
    }

    /** 混音采样下标 k → 时间线微秒（向下取整；采样 k 覆盖 [k/RATE, (k+1)/RATE) 秒）。 */
    public static long usOfSample(long k) {
        if (k <= 0L) return 0L;
        return k * 1000000L / RATE;
    }

    /** 满足 k · 1e6 / RATE ≥ us 的最小 k（us ≤ 0 → 0）。 */
    public static long sampleCeil(long us) {
        if (us <= 0L) return 0L;
        return (us * RATE + 999999L) / 1000000L;
    }

    /** 一帧 float（可超 [-1,1]）→ 16-bit 定点；NaN 按 0，先夹到 [-4,4] 防溢出。 */
    public static int toPcm16(float v) {
        if (Float.isNaN(v)) return 0;
        if (v > 4f) v = 4f;
        else if (v < -4f) v = -4f;
        return Math.round(v * 32768f);
    }

    /**
     * 把一帧（L/R，已乘增益）叠加进 16-bit 立体声交错缓冲：原值 + 新值后硬限幅到 [-32768, 32767]，
     * 绝不回绕（爆音）。frameIndex 越界时忽略。
     */
    public static void addFrame(short[] mix, int frameIndex, float l, float r) {
        if (mix == null) return;
        int i = frameIndex * 2;
        if (i < 0 || i + 1 >= mix.length) return;
        int sl = mix[i] + toPcm16(l);
        if (sl > PCM_MAX) sl = PCM_MAX;
        else if (sl < PCM_MIN) sl = PCM_MIN;
        int sr = mix[i + 1] + toPcm16(r);
        if (sr > PCM_MAX) sr = PCM_MAX;
        else if (sr < PCM_MIN) sr = PCM_MIN;
        mix[i] = (short) sl;
        mix[i + 1] = (short) sr;
    }

    /**
     * 16-bit 小端交错 PCM → 立体声 float 交错（[L0, R0, L1, R1, ...]，范围约 [-1, 1)）。
     * 1 声道复制到左右；≥2 声道取前两声道。
     */
    public static void pcm16ToStereo(byte[] pcm, int off, int frames, int channels, float[] outLR) {
        if (pcm == null || outLR == null || frames <= 0 || channels <= 0) return;
        if (channels == 1) {
            for (int i = 0; i < frames; i++) {
                int o = off + i * 2;
                float v = (short) ((pcm[o] & 0xFF) | (pcm[o + 1] << 8)) / 32768f;
                outLR[i * 2] = v;
                outLR[i * 2 + 1] = v;
            }
        } else {
            int stride = channels * 2;
            for (int i = 0; i < frames; i++) {
                int o = off + i * stride;
                outLR[i * 2] = (short) ((pcm[o] & 0xFF) | (pcm[o + 1] << 8)) / 32768f;
                outLR[i * 2 + 1] = (short) ((pcm[o + 2] & 0xFF) | (pcm[o + 3] << 8)) / 32768f;
            }
        }
    }

    /** 16-bit 立体声交错 short → 小端字节（frames 帧，写入 out[0 .. frames*4)）。 */
    public static void shortsToBytes(short[] src, int frames, byte[] out) {
        int n = frames * 2;
        for (int i = 0; i < n; i++) {
            short v = src[i];
            out[i * 2] = (byte) (v & 0xFF);
            out[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
    }

    /** 小端字节 → 16-bit 立体声交错 short（frames 帧，读取 in[0 .. frames*4)）。 */
    public static void bytesToShorts(byte[] in, int frames, short[] out) {
        int n = frames * 2;
        for (int i = 0; i < n; i++) {
            out[i] = (short) ((in[i * 2] & 0xFF) | (in[i * 2 + 1] << 8));
        }
    }

    /** 重采样输出回调：k = 时间线绝对采样下标（44.1k），l/r 为线性插值结果（未乘增益，约 [-1,1]）。 */
    public interface Sink {
        void onSample(long k, float l, float r);
    }

    /**
     * 流式线性重采样器：把源采样率 srcRate 的立体声 float 帧映射到 44.1kHz 时间线采样。
     *
     * <p>时间映射：源时间 = srcInUs + (时间线采样 k 的时间 − tlStartUs)；
     * 输出 k ∈ [ceil(tlStartUs·RATE/1e6), ceil(tlEndUs·RATE/1e6))，且只输出源时间 &lt; srcEndUs 的采样。
     * 源帧坐标 = round(pts · srcRate / 1e6)（绝对源帧下标），相邻解码块按坐标拼接；块间缺数据补零留白，
     * 重叠帧自动跳过；起点晚于区间起点时前面的输出采样留白（不回调）。</p>
     *
     * <p>内存有界：只保留当前未消费的极少量源帧（解码块大小）；末尾 finish() 用最后一个可用源帧保持（clamp）收尾。</p>
     */
    public static final class Resampler {
        private final int srcRate;
        private final double step;        // 每个输出采样前进的源帧数 = srcRate / 44100
        private final double srcEndFrame; // 源时间上界（绝对源帧坐标，开区间）
        private final long kEnd;          // 输出采样下标上界（开区间）
        private long k;
        private double p;                 // 下一个输出采样对应的绝对源帧位置
        private float[] bl = new float[512];
        private float[] br = new float[512];
        private int len;
        private long start;               // bl[0] 的绝对源帧下标
        private boolean finished;

        public Resampler(int srcRate, long tlStartUs, long srcInUs, long tlEndUs, long srcEndUs) {
            this.srcRate = Math.max(1, srcRate);
            this.step = (double) this.srcRate / (double) RATE;
            this.srcEndFrame = (double) srcEndUs * (double) this.srcRate / 1000000.0;
            long ks = sampleCeil(tlStartUs);
            this.k = ks;
            this.kEnd = sampleCeil(tlEndUs);
            double tlUs = (double) ks * 1000000.0 / (double) RATE;
            double p0 = ((double) srcInUs + (tlUs - (double) tlStartUs)) * (double) this.srcRate / 1000000.0;
            this.p = p0 < 0.0 ? 0.0 : p0;
            this.finished = ks >= kEnd || p >= srcEndFrame;
        }

        public long nextSampleIndex() { return k; }
        public boolean isFinished() { return finished; }
        public int sourceRate() { return srcRate; }

        /**
         * 推入一块解码后的立体声源帧（lr = [L0,R0,L1,R1,...]，firstFrame = 第一帧的绝对源帧下标）。
         * 块间可乱序/重叠/断裂（按绝对坐标对齐）；按需回调 sink 输出时间线采样。
         */
        public void push(float[] lr, int frames, long firstFrame, Sink sink) {
            if (finished || lr == null || frames <= 0) return;
            int off = 0;
            if (len <= 0) {
                start = firstFrame;
            } else {
                long end = start + len;
                if (firstFrame < end) {
                    long skip = end - firstFrame;
                    if (skip >= frames) {
                        drain(sink);
                        return;
                    }
                    off = (int) skip;
                    firstFrame = end;
                    frames -= off;
                } else if (firstFrame > end) {
                    long gap = firstFrame - end;
                    if (gap <= 2L * srcRate) {
                        appendZeros((int) gap);
                    } else {
                        // 大断裂：丢弃旧缓冲，直接跳到新位置；跳过的输出采样按静音留白
                        len = 0;
                        start = firstFrame;
                        long skipK = (long) Math.ceil(((double) firstFrame - p) / step);
                        if (skipK > 0L) {
                            k += skipK;
                            p += skipK * step;
                        }
                    }
                }
            }
            append(lr, off, frames);
            drain(sink);
        }

        /** 源数据结束：把还差右邻帧的位置用最后一个可用源帧保持（clamp）输出完。 */
        public void finish(Sink sink) {
            if (finished) return;
            finished = true;
            if (sink == null || len <= 0) return;
            while (true) {
                if (k >= kEnd || p >= srcEndFrame) return;
                long i0 = (long) Math.floor(p);
                long last = start + len - 1;
                if (i0 < start || i0 > last) return;
                int idx = (int) (i0 - start);
                int idx1 = Math.min(idx + 1, len - 1);
                double frac = idx1 == idx ? 0.0 : p - i0;
                float fl = (float) frac;
                float l = bl[idx] + (bl[idx1] - bl[idx]) * fl;
                float r = br[idx] + (br[idx1] - br[idx]) * fl;
                sink.onSample(k, l, r);
                k++;
                p += step;
            }
        }

        private void drain(Sink sink) {
            if (sink == null) return;
            while (!finished) {
                if (k >= kEnd || p >= srcEndFrame) {
                    finished = true;
                    break;
                }
                long i0 = (long) Math.floor(p);
                if (i0 < start) {
                    // 当前位置早于已解数据（起点晚到 / 数据断裂）：这些输出采样留白
                    long skip = (long) Math.ceil(((double) start - p) / step);
                    if (skip < 1L) skip = 1L;
                    k += skip;
                    p += skip * step;
                    continue;
                }
                long last = start + len - 1;
                if (i0 + 1 > last) break;   // 需要更多源数据（左邻 + 右邻都到位才插值）
                int idx = (int) (i0 - start);
                double frac = p - i0;
                float fl = (float) frac;
                float l = bl[idx] + (bl[idx + 1] - bl[idx]) * fl;
                float r = br[idx] + (br[idx + 1] - br[idx]) * fl;
                sink.onSample(k, l, r);
                k++;
                p += step;
            }
            prune();
        }

        private void prune() {
            if (len <= 0) return;
            long keepFrom = (long) Math.floor(p);
            if (keepFrom <= start) return;
            long drop = keepFrom - start;
            if (drop >= len) {
                len = 0;
                start = keepFrom;
                return;
            }
            int d = (int) drop;
            System.arraycopy(bl, d, bl, 0, len - d);
            System.arraycopy(br, d, br, 0, len - d);
            len -= d;
            start += d;
        }

        private void ensure(int need) {
            if (need <= bl.length) return;
            int cap = Math.max(need, bl.length * 2);
            float[] nl = new float[cap];
            float[] nr = new float[cap];
            System.arraycopy(bl, 0, nl, 0, len);
            System.arraycopy(br, 0, nr, 0, len);
            bl = nl;
            br = nr;
        }

        private void append(float[] lr, int off, int frames) {
            if (frames <= 0) return;
            ensure(len + frames);
            for (int i = 0; i < frames; i++) {
                bl[len + i] = lr[(off + i) * 2];
                br[len + i] = lr[(off + i) * 2 + 1];
            }
            len += frames;
        }

        private void appendZeros(int frames) {
            if (frames <= 0) return;
            ensure(len + frames);
            for (int i = 0; i < frames; i++) {
                bl[len + i] = 0f;
                br[len + i] = 0f;
            }
            len += frames;
        }
    }
}
