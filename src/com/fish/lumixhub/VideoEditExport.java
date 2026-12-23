package com.fish.lumixhub;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES30;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 视频「剪辑 + 调色」导出：多段裁剪拼接 + 七项调色 + 3D LUT → H.264 MP4。
 *
 * <p>管线：{@code MediaExtractor} 选视频轨 → {@code MediaCodec} 硬解到
 * {@link SurfaceTexture}（OES 纹理）→ 片元着色器先做七项调色（与 {@link VideoGrade#grade}
 * 逐项一致），再按强度套 3D LUT，最后有序抖动 + clamp → 渲染到编码器输入 Surface →
 * {@code MediaCodec} 编 H.264 → {@code MediaMuxer} 写 MP4。</p>
 *
 * <p>多段拼接：每段先 {@code seekTo(startUs, SEEK_TO_PREVIOUS_SYNC)} 拿到关键帧，
 * 解码器从关键帧开始吃样点，输出端按 {@code [startUs, endUs)} 逐帧过滤——所以截取是帧级精确的，
 * 不会「从关键帧提前」。段间对解码器 {@code flush()} 再重新 seek。输出时间戳
 * {@code = 前面各段累计时长 + (帧时间戳 − 本段起点)}，因此第二段紧接第一段结束，中间没有黑帧也没有重复帧。</p>
 *
 * <p>音频：单独开一个 {@code MediaExtractor}，等画面全部写完后再按段拼接，
 * 时间戳算法与画面一致；优先透传 AAC 源样点，源不是 AAC（或封装不收）时转码成 AAC。</p>
 *
 * <p>旋转：不在 GL 里转，只用 {@code setOrientationHint} 写进封装，二选一，绝不做两次。</p>
 *
 * <p>整个过程必须在后台线程调用（内部会创建 EGL 上下文，线程结束时销毁）。</p>
 */
final class VideoEditExport {

    /** 一段保留区间（微秒，原视频时间轴）。 */
    static final class Segment {
        long startUs;
        long endUs;
        /** 该段在输出时间线上的绝对起点（微秒）；< 0 = 旧行为：按前序段长累计首尾相接。 */
        long timelineStartUs = -1L;

        Segment(long startUs, long endUs) {
            this.startUs = startUs;
            this.endUs = endUs;
            this.timelineStartUs = -1L;
        }

        Segment(long startUs, long endUs, long timelineStartUs) {
            this.startUs = startUs;
            this.endUs = endUs;
            this.timelineStartUs = timelineStartUs;
        }
    }

    static final class Options {
        /** 保留的片段，按导出顺序拼接；至少一段。 */
        final java.util.List<Segment> segments = new java.util.ArrayList<Segment>();
        /** 七项调色（-100..100）。 */
        VideoGrade.Params grade = new VideoGrade.Params();
        /** 要套的 LUT，可为 null（不套）。 */
        EditorPage.LutData lut;
        /** LUT 强度 0..1。 */
        float lutStrength = 1f;
        /** 输出长边上限（像素）；0 = 原分辨率。 */
        int maxLongSide = 0;
        /** 是否保留原声（只保留主轨原声；叠加轨原声不做混音、恒静音）。 */
        boolean withAudio = true;
        boolean hevc, sdrOutput, requireAudio;
        int bitrateMbps;
        int frameLimit;
        /** 主轨变宽还原倍率：1.00 = 关闭（与原导出完全一致）。 */
        float anamorphic = 1f;
        /** 主轨遮罩；null 或 type=NONE = 不遮。 */
        VideoEditModel.Mask mask;
        /** 叠加轨（轨道1/2/3…）：按列表顺序从下到上叠在主轨之上（调用方按轨道序号升序排列）。 */
        final java.util.List<VideoEditModel.Overlay> overlays = new java.util.ArrayList<VideoEditModel.Overlay>();
        /** 主轨相邻片段边界的转场：下标 i = 第 i 段与第 i+1 段之间；可为空或比边界数短（缺省 = 无转场）。 */
        final java.util.List<VideoMotion.Transition> transitions = new java.util.ArrayList<VideoMotion.Transition>();
        /** 主轨每段的入场 / 出场动画：下标 = segments 下标；可为空或比段数短（缺省 = 无动画）。 */
        final java.util.List<VideoMotion.Anim> segmentAnims = new java.util.ArrayList<VideoMotion.Anim>();
        /** 独立音频轨片段：与主轨原声混音；为空时沿用旧音频管线。 */
        final java.util.List<VideoAudioClip> audioClips = new java.util.ArrayList<VideoAudioClip>();
    }

    interface Stage {
        void onStage(String stage, int pct);
    }

    private static final String TAG = "vedit";

    /** 编码器输入 Surface 要求 EGL_RECORDABLE_ANDROID 配置。 */
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final int EGL_OPENGL_ES3_BIT_KHR = 0x0040;

    /** 解码器出队等待（微秒）。 */
    private static final long DECODE_TIMEOUT_US = 10000L;

    /** 等一帧送到 SurfaceTexture 的上限；超时基本就是解码器不出图。 */
    private static final long FRAME_WAIT_MS = 8000L;

    /** 读样点缓冲的扩容上限；单个样点比它还大就直接报错，不做静默截断。 */
    private static final int MAX_SAMPLE_BYTES = 32 * 1024 * 1024;

    /** 3D LUT 纹理边长上限：65³ 足够，再大只是白占显存。 */
    private static final int MAX_LUT_SIZE = 65;

    /** 1D 曲线展开成 3D 网格时用的边长。 */
    private static final int FLAT_TO_3D_SIZE = 17;

    /** 片段结束点允许超出元数据时长的容差（半秒），避免时长取整造成误报。 */
    private static final long SEGMENT_TOLERANCE_US = 500000L;

    static final String VERTEX =
            "#version 300 es\n"
            + "in vec2 aPos;\n"
            + "in vec2 aTex;\n"
            + "uniform mat4 uTexMatrix;\n"
            + "out vec2 vTex;\n"
            + "void main() {\n"
            + "    vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;\n"
            + "    gl_Position = vec4(aPos, 0.0, 1.0);\n"
            + "}\n";

    /** 调色主体（片元着色器函数）：与 {@link VideoGrade#grade} 的 ①~⑤ 步逐项对应，中间不做额外 clamp。 */
    private static final String GRADE_FN =
            "vec3 gradeColor(vec3 c) {\n"
            // ① 线性化（gamma 2.2）→ 曝光增益 → 白平衡
            + "    vec3 lin = pow(c, vec3(2.2)) * uGain;\n"
            + "    lin.r *= uWbR;\n"
            + "    lin.b *= uWbB;\n"
            + "    lin.g *= uWbG;\n"
            // ② 回到伽马空间
            + "    vec3 v = pow(max(lin, vec3(0.0)), vec3(1.0 / 2.2));\n"
            // ③ 对比度：绕 0.5 缩放
            + "    v = (v - 0.5) * uContrast + 0.5;\n"
            // ④ 阴影 / 高光：按亮度遮罩加偏移
            + "    float y = clamp(dot(v, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);\n"
            + "    float ms = (1.0 - y) * (1.0 - y);\n"
            + "    float mh = y * y;\n"
            + "    float delta = uShadows * ms - uHighlights * mh;\n"
            + "    v += vec3(delta);\n"
            // ⑤ 饱和度：绕亮度缩放
            + "    float y2 = dot(v, vec3(0.2126, 0.7152, 0.0722));\n"
            + "    v = y2 + (v - y2) * uSaturation;\n"
            // 最后才 clamp 到 0..1
            + "    return clamp(v, 0.0, 1.0);\n"
            + "}\n";

    /** 4×4 有序抖动：8bit 输出在平滑渐变上会出色带，量化前抖 ±0.5 个色阶把它打散。 */
    private static final String BAYER_FN =
            "float bayer4(vec2 p) {\n"
            + "    const float m[16] = float[16](\n"
            + "        -0.500,  0.000, -0.375,  0.125,\n"
            + "         0.250, -0.250,  0.375, -0.125,\n"
            + "        -0.313,  0.188, -0.438,  0.063,\n"
            + "         0.438, -0.063,  0.313, -0.188);\n"
            + "    int x = int(mod(p.x, 4.0));\n"
            + "    int y = int(mod(p.y, 4.0));\n"
            + "    return m[y * 4 + x] / 255.0;\n"
            + "}\n";

    private static final String FRAGMENT_HEAD =
            "#version 300 es\n"
            + "#extension GL_OES_EGL_image_external_essl3 : require\n"
            + "precision highp float;\n"
            + "uniform samplerExternalOES uOes;\n"
            + "uniform float uGain;\n"
            + "uniform float uWbR;\n"
            + "uniform float uWbB;\n"
            + "uniform float uWbG;\n"
            + "uniform float uContrast;\n"
            + "uniform float uShadows;\n"
            + "uniform float uHighlights;\n"
            + "uniform float uSaturation;\n"
            + "in vec2 vTex;\n"
            + "out vec4 oColor;\n";

    /** 只调色、不套 LUT（实时监看 / 兼容旧路径）。 */
    static final String FRAGMENT_PLAIN =
            FRAGMENT_HEAD
            + GRADE_FN
            + BAYER_FN
            + "void main() {\n"
            + "    vec3 v = gradeColor(clamp(texture(uOes, vTex).rgb, 0.0, 1.0));\n"
            + "    vec3 r = v + bayer4(gl_FragCoord.xy);\n"
            + "    oColor = vec4(clamp(r, 0.0, 1.0), 1.0);\n"
            + "}\n";

    /** 调色之后套 3D LUT（三线性），再按强度与调色结果混合（{@link StudioPlayer} 用它）。 */
    static final String FRAGMENT_LUT =
            FRAGMENT_HEAD
            + "precision highp sampler3D;\n"
            + "uniform sampler3D uLut;\n"
            + "uniform float uStrength;\n"
            + "uniform float uLutSize;\n"
            + GRADE_FN
            + BAYER_FN
            + "void main() {\n"
            + "    vec3 v = gradeColor(clamp(texture(uOes, vTex).rgb, 0.0, 1.0));\n"
            + "    vec3 coord = (v * (uLutSize - 1.0) + 0.5) / uLutSize;\n"
            + "    vec3 l = texture(uLut, coord).rgb;\n"
            + "    vec3 r = mix(v, l, uStrength) + bayer4(gl_FragCoord.xy);\n"
            + "    oColor = vec4(clamp(r, 0.0, 1.0), 1.0);\n"
            + "}\n";

    /**
     * 分层合成顶点着色器：aPos 是图层局部坐标 [-1,1]²（解码帧方向）。
     * uXform = (m00, m01, m10, m11) + uShift 把它送到画布 NDC（变宽 / 位置 / 缩放 / 旋转 / 旋转元数据都在这里）；
     * vMask = Rot(uMaskRot)·aPos，再乘 uMaskScale 得到遮罩局部坐标（显示正向）。
     */
    static final String VERTEX_LAYER =
            "#version 300 es\n"
            + "in vec2 aPos;\n"
            + "in vec2 aTex;\n"
            + "uniform mat4 uTexMatrix;\n"
            + "uniform vec4 uXform;\n"
            + "uniform vec2 uShift;\n"
            + "uniform vec2 uMaskRot;\n"
            + "out vec2 vTex;\n"
            + "out vec2 vMask;\n"
            + "void main() {\n"
            + "    vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;\n"
            + "    vMask = vec2(aPos.x * uMaskRot.x - aPos.y * uMaskRot.y, aPos.x * uMaskRot.y + aPos.y * uMaskRot.x);\n"
            + "    vec2 p = vec2(uXform.x * aPos.x + uXform.y * aPos.y + uShift.x,\n"
            + "                  uXform.z * aPos.x + uXform.w * aPos.y + uShift.y);\n"
            + "    gl_Position = vec4(p, 0.0, 1.0);\n"
            + "}\n";

    private static final String LAYER_FRAG_HEAD =
            "#version 300 es\n"
            + "#extension GL_OES_EGL_image_external_essl3 : require\n"
            + "precision highp float;\n"
            + "precision highp sampler3D;\n"
            + "uniform samplerExternalOES uOes;\n"
            + "uniform sampler3D uLut;\n"
            + "uniform float uUseLut;\n"
            + "uniform float uStrength;\n"
            + "uniform float uLutSize;\n"
            + "uniform float uGrade;\n"
            + "uniform float uDither;\n"
            + "uniform float uGain;\n"
            + "uniform float uWbR;\n"
            + "uniform float uWbB;\n"
            + "uniform float uWbG;\n"
            + "uniform float uContrast;\n"
            + "uniform float uShadows;\n"
            + "uniform float uHighlights;\n"
            + "uniform float uSaturation;\n"
            + "uniform int uMaskType;\n"
            + "uniform vec4 uMaskA;\n"
            + "uniform vec2 uMaskB;\n"
            + "uniform vec2 uMaskScale;\n"
            + "uniform float uOpacity;\n"
            + "uniform float uPremul;\n"
            + "uniform float uSolid;\n"
            + "uniform vec3 uSolidColor;\n"
            + "in vec2 vTex;\n"
            + "in vec2 vMask;\n"
            + "out vec4 oColor;\n";

    /** 遮罩 alpha：与 {@link VideoEditModel.Mask#alpha} 逐项一致（羽化 0 走硬边阶跃）。 */
    private static final String MASK_FN =
            "float maskAlpha(vec2 p) {\n"
            + "    if (uMaskType == 0) return 1.0;\n"
            + "    float fw = clamp(uMaskB.x, 0.0, 1.0) * 0.5;\n"
            + "    float a;\n"
            + "    if (uMaskType == 1) {\n"
            + "        float d = dot(p, uMaskA.xy) - uMaskA.z;\n"
            + "        a = fw <= 1e-5 ? (d >= 0.0 ? 1.0 : 0.0) : smoothstep(-fw, fw, d);\n"
            + "    } else if (uMaskType == 2) {\n"
            + "        vec2 q = (p - uMaskA.xy) / max(uMaskA.zw, vec2(1e-4));\n"
            + "        float r = length(q);\n"
            + "        a = fw <= 1e-5 ? (r <= 1.0 ? 1.0 : 0.0) : 1.0 - smoothstep(1.0 - fw, 1.0 + fw, r);\n"
            + "    } else {\n"
            + "        vec2 q = abs(p - uMaskA.xy) - uMaskA.zw;\n"
            + "        float d = max(q.x, q.y);\n"
            + "        a = fw <= 1e-5 ? (d <= 0.0 ? 1.0 : 0.0) : 1.0 - smoothstep(-fw, fw, d);\n"
            + "    }\n"
            + "    return uMaskB.y > 0.5 ? 1.0 - a : a;\n"
            + "}\n";

    /**
     * 分层合成片元着色器：主轨 = 调色 + LUT + 抖动；叠加层 = 原始颜色（uGrade=0 / uUseLut=0 / uDither=0）。
     * 输出 alpha = 遮罩 × 不透明度，由 GL 混合叠到下层（V1 在最底、黑底之上）。
     */
    static final String FRAGMENT_LAYER =
            LAYER_FRAG_HEAD
            + GRADE_FN
            + BAYER_FN
            + MASK_FN
            + "void main() {\n"
            + "    vec3 c;\n"
            + "    if (uSolid > 0.5) { c = uSolidColor; } else { c = clamp(texture(uOes, vTex).rgb, 0.0, 1.0); }\n"
            + "    vec3 v = uGrade > 0.5 ? gradeColor(c) : c;\n"
            + "    if (uUseLut > 0.5) {\n"
            + "        vec3 coord = (v * (uLutSize - 1.0) + 0.5) / uLutSize;\n"
            + "        vec3 l = texture(uLut, coord).rgb;\n"
            + "        v = mix(v, l, uStrength);\n"
            + "    }\n"
            + "    if (uDither > 0.5) v += bayer4(gl_FragCoord.xy);\n"
            + "    float a = clamp(maskAlpha(vMask * uMaskScale) * uOpacity, 0.0, 1.0);\n"
            + "    vec3 rgb = clamp(v, 0.0, 1.0);\n"
            + "    oColor = uPremul > 0.5 ? vec4(rgb * a, a) : vec4(rgb, a);\n"
            + "}\n";

    // ---------------- 合成层（多轨 / 遮罩 / 变宽还原） ----------------

    private static final float[] ONE = new float[]{1f, 1f};
    /** identity 纹理矩阵（纯色全画布叠层用；uSolid=1 时着色器不采样纹理）。 */
    private static final float[] IDENTITY_TEX = new float[]{1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f};

    /** 单个 SurfaceTexture 的「新帧到达」信号；等待按 200ms 分片以响应取消。 */
    private final class FrameGate {
        private boolean ready;

        synchronized void signal() {
            ready = true;
            notifyAll();
        }

        synchronized void reset() {
            ready = false;
        }

        synchronized boolean await() throws InterruptedException {
            long deadline = System.currentTimeMillis() + FRAME_WAIT_MS;
            while (!ready) {
                if (cancelled) return false;
                long left = deadline - System.currentTimeMillis();
                if (left <= 0L) return false;
                wait(Math.min(left, 200L));
            }
            ready = false;
            return true;
        }
    }

    /**
     * 叠加轨一路：独立的 MediaExtractor + 硬解 + SurfaceTexture（OES 纹理）。
     * 按主轨时间领取「显示时间 ≤ target 的最后一帧」；下一帧还没到点时先压在解码器输出槽里（pendingOut），
     * 纹理始终停在该显示的那一帧，所以主轨逐帧推进时叠加画面与时间对得上。
     */
    private final class OverlayLayer {
        final VideoEditModel.Overlay ov;
        final VideoEditModel.Mat2 xform;
        final long srcInUs, srcEndUs;
        final FrameGate gate = new FrameGate();
        final float[] texMatrix = new float[16];
        final Scratch scratch = new Scratch(4 * 1024 * 1024);
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int oesTex;
        SurfaceTexture st;
        Surface surface;
        MediaExtractor ex;
        MediaCodec dec;
        boolean started, inputDone, eosQueued, decDone, closed, hasRendered;
        int pendingOut = -1;
        long pendingPts;
        boolean sampleLoaded;
        int sampleSize;
        long samplePts;
        int sampleFlags;
        int vTrack = -1;
        String mime;

        OverlayLayer(VideoEditModel.Overlay ov) {
            this.ov = ov;
            this.xform = VideoEditModel.overlayCoded(ov, mainCodedW, mainCodedH, mainRotation);
            this.srcInUs = Math.max(0L, ov.srcInUs);
            this.srcEndUs = srcInUs + Math.max(1L, ov.durUs);
        }

        void start() throws Exception {
            try {
                ex = new MediaExtractor();
                ex.setDataSource(ov.path);
                for (int i = 0; i < ex.getTrackCount(); i++) {
                    MediaFormat f = ex.getTrackFormat(i);
                    String m = f.getString(MediaFormat.KEY_MIME);
                    if (m != null && m.startsWith("video/") && vTrack < 0) {
                        vTrack = i;
                        mime = m;
                    }
                }
                if (vTrack < 0) throw new Exception("没有视频轨");
                MediaFormat vf = ex.getTrackFormat(vTrack);
                int sw = intOf(vf, MediaFormat.KEY_WIDTH, 0);
                int sh = intOf(vf, MediaFormat.KEY_HEIGHT, 0);
                int[] ids = new int[1];
                GLES30.glGenTextures(1, ids, 0);
                oesTex = ids[0];
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
                GLES30.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
                GLES30.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
                st = new SurfaceTexture(oesTex);
                st.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                    @Override public void onFrameAvailable(SurfaceTexture s) { gate.signal(); }
                }, frameHandler);
                surface = new Surface(st);
                dec = MediaCodec.createDecoderByType(mime);
                try {
                    dec.configure(VideoExportOrientation.codedFrames(vf), surface, null, 0);
                } catch (Throwable t) {
                    // 个别解码器不认色彩等附加键：换精简格式再试
                    dec.configure(plainVideoFormat(vf, mime, sw, sh), surface, null, 0);
                }
                dec.start();
                ex.selectTrack(vTrack);
                ex.seekTo(srcInUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                started = true;
            } catch (Exception e) {
                throw new Exception("叠加片段解码器初始化失败（" + ov.name + "）：" + e.getMessage(), e);
            }
        }

        private void feed() throws Exception {
            if (!inputDone) {
                if (!sampleLoaded) {
                    int size = scratch.read(ex);
                    if (size < 0) {
                        inputDone = true;
                    } else {
                        long t = Math.max(0L, ex.getSampleTime());
                        int fl = ex.getSampleFlags();
                        if (t >= srcEndUs) {
                            inputDone = true;      // 超出出点：不再喂样点，直接收尾
                        } else {
                            sampleLoaded = true;
                            sampleSize = size;
                            samplePts = t;
                            sampleFlags = fl;
                        }
                        ex.advance();
                    }
                }
                if (!inputDone && sampleLoaded) {
                    int in = dec.dequeueInputBuffer(0);
                    if (in >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(in);
                        if (ib == null) throw new Exception("叠加轨解码器没有给输入缓冲");
                        if (ib.remaining() < sampleSize) throw new Exception("叠加轨解码输入缓冲太小");
                        ib.clear();
                        ByteBuffer sb = scratch.buffer();
                        sb.position(0);
                        sb.limit(sampleSize);
                        ib.put(sb);
                        int decFlags = (sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                        dec.queueInputBuffer(in, 0, sampleSize, samplePts, decFlags);
                        sampleLoaded = false;
                    }
                }
            } else if (!eosQueued) {
                int in = dec.dequeueInputBuffer(0);
                if (in >= 0) {
                    dec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    eosQueued = true;
                }
            }
        }

        private void render(int out) throws Exception {
            dec.releaseOutputBuffer(out, true);
            if (!gate.await()) {
                throw new Exception(cancelled ? "已取消" : "叠加轨解码帧没有送达（" + ov.name + "）");
            }
            st.updateTexImage();
            st.getTransformMatrix(texMatrix);
            hasRendered = true;
        }

        /** 把纹理推进到「显示时间 ≤ targetUs 的最后一帧」；叠加片段第一帧晚于 target 时也先显示第一帧。 */
        void ensureFrame(long targetUs) throws Exception {
            if (closed) return;
            if (!started) start();
            long deadline = System.currentTimeMillis() + 8000L;
            while (true) {
                if (cancelled) throw new Exception("已取消");
                if (pendingOut >= 0) {
                    if (pendingPts <= targetUs || !hasRendered) {
                        int out = pendingOut;
                        pendingOut = -1;
                        render(out);
                        continue;
                    }
                    return;
                }
                if (decDone) return;
                feed();
                int out = dec.dequeueOutputBuffer(info, 2000L);
                if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (System.currentTimeMillis() > deadline) {
                        throw new Exception("叠加轨解码超时（" + ov.name + "）");
                    }
                    continue;
                }
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                if (out < 0) continue;
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    dec.releaseOutputBuffer(out, false);
                    decDone = true;
                    return;
                }
                long pts = info.presentationTimeUs;
                if (pts < srcInUs) {
                    dec.releaseOutputBuffer(out, false);   // 关键帧到入点之间的帧丢掉
                    continue;
                }
                if (pts <= targetUs || !hasRendered) {
                    render(out);
                    if (pts >= srcEndUs) {
                        decDone = true;
                        return;
                    }
                } else {
                    pendingOut = out;
                    pendingPts = pts;
                }
            }
        }

        void close() {
            if (closed) return;
            closed = true;
            try { if (dec != null) { try { dec.stop(); } catch (Throwable ignored) { } dec.release(); } } catch (Throwable ignored) { }
            dec = null;
            try { if (surface != null) surface.release(); } catch (Throwable ignored) { }
            surface = null;
            try { if (st != null) st.release(); } catch (Throwable ignored) { }
            st = null;
            try { if (ex != null) ex.release(); } catch (Throwable ignored) { }
            ex = null;
            if (oesTex != 0) {
                try { GLES30.glDeleteTextures(1, new int[]{oesTex}, 0); } catch (Throwable ignored) { }
                oesTex = 0;
            }
        }
    }

    /** 图层合成器：一套着色器画主轨与所有叠加层（调色 / LUT / 抖动 / 变宽 / 变换 / 遮罩 / 不透明度）。 */
    private final class Compositor {
        final int lutTex;
        final FloatBuffer quadPos = directFloats(new float[]{-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f});
        final FloatBuffer quadTex = directFloats(new float[]{0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f});
        int program, aPos, aTex, uTexMatrix, uXform, uShift, uMaskRot, uMaskScale, uOes, uLut, uUseLut;
        int uStrength, uLutSize, uGain, uWbR, uWbB, uWbG, uContrast, uShadows, uHighlights, uSaturation;
        int uGrade, uDither, uMaskType, uMaskA, uMaskB, uOpacity;
        int uPremul, uSolid, uSolidColor;

        Compositor(int lutTex) {
            this.lutTex = lutTex;
        }

        void init() throws Exception {
            program = buildProgram(VERTEX_LAYER, FRAGMENT_LAYER);
            aPos = GLES30.glGetAttribLocation(program, "aPos");
            aTex = GLES30.glGetAttribLocation(program, "aTex");
            uTexMatrix = GLES30.glGetUniformLocation(program, "uTexMatrix");
            uXform = GLES30.glGetUniformLocation(program, "uXform");
            uShift = GLES30.glGetUniformLocation(program, "uShift");
            uMaskRot = GLES30.glGetUniformLocation(program, "uMaskRot");
            uMaskScale = GLES30.glGetUniformLocation(program, "uMaskScale");
            uOes = GLES30.glGetUniformLocation(program, "uOes");
            uLut = GLES30.glGetUniformLocation(program, "uLut");
            uUseLut = GLES30.glGetUniformLocation(program, "uUseLut");
            uStrength = GLES30.glGetUniformLocation(program, "uStrength");
            uLutSize = GLES30.glGetUniformLocation(program, "uLutSize");
            uGain = GLES30.glGetUniformLocation(program, "uGain");
            uWbR = GLES30.glGetUniformLocation(program, "uWbR");
            uWbB = GLES30.glGetUniformLocation(program, "uWbB");
            uWbG = GLES30.glGetUniformLocation(program, "uWbG");
            uContrast = GLES30.glGetUniformLocation(program, "uContrast");
            uShadows = GLES30.glGetUniformLocation(program, "uShadows");
            uHighlights = GLES30.glGetUniformLocation(program, "uHighlights");
            uSaturation = GLES30.glGetUniformLocation(program, "uSaturation");
            uGrade = GLES30.glGetUniformLocation(program, "uGrade");
            uDither = GLES30.glGetUniformLocation(program, "uDither");
            uMaskType = GLES30.glGetUniformLocation(program, "uMaskType");
            uMaskA = GLES30.glGetUniformLocation(program, "uMaskA");
            uMaskB = GLES30.glGetUniformLocation(program, "uMaskB");
            uOpacity = GLES30.glGetUniformLocation(program, "uOpacity");
            uPremul = GLES30.glGetUniformLocation(program, "uPremul");
            uSolid = GLES30.glGetUniformLocation(program, "uSolid");
            uSolidColor = GLES30.glGetUniformLocation(program, "uSolidColor");
            GLES30.glUseProgram(program);
            GLES30.glUniform1i(uOes, 0);
            GLES30.glUniform1i(uLut, 1);
        }

        /** 调色系数在这里算好交给着色器，系数与 VideoGrade 的常量一一对应（与旧管线一致）。 */
        void setGrade(VideoGrade.Params grade, float strength, int lutSize) {
            GLES30.glUseProgram(program);
            GLES30.glUniform1f(uGain, (float) Math.pow(2.0, clampParam(grade.exposure) / 100f * 1.5f));
            float wt = clampParam(grade.temperature) / 100f;
            float wti = clampParam(grade.tint) / 100f;
            GLES30.glUniform1f(uWbR, 1f + 0.25f * wt);
            GLES30.glUniform1f(uWbB, 1f - 0.25f * wt);
            GLES30.glUniform1f(uWbG, 1f - 0.20f * wti);
            GLES30.glUniform1f(uContrast, 1f + 0.6f * (clampParam(grade.contrast) / 100f));
            GLES30.glUniform1f(uShadows, 0.35f * (clampParam(grade.shadows) / 100f));
            GLES30.glUniform1f(uHighlights, 0.35f * (clampParam(grade.highlights) / 100f));
            GLES30.glUniform1f(uSaturation, 1f + (clampParam(grade.saturation) / 100f));
            GLES30.glUniform1f(uStrength, strength);
            GLES30.glUniform1f(uLutSize, Math.max(2, lutSize));
        }

        void draw(float[] texMatrix, int tex, VideoEditModel.Mat2 xf, float maskC, float maskS,
                  float[] maskScale, boolean grade, boolean dither, boolean useLut, float strength,
                  int lutSize, float opacity, VideoEditModel.Mask mask) {
            drawInternal(texMatrix, tex, xf, maskC, maskS, maskScale, grade, dither, useLut, strength,
                    lutSize, opacity, mask, false, 0f, 0f, 0f, 0f);
        }

        /** premul=true：输出预乘颜色（rgb·a, a），配合 GL_ONE / GL_ONE 做转场叠化的精确线性混合。 */
        void draw(float[] texMatrix, int tex, VideoEditModel.Mat2 xf, float maskC, float maskS,
                  float[] maskScale, boolean grade, boolean dither, boolean useLut, float strength,
                  int lutSize, float opacity, VideoEditModel.Mask mask, boolean premul) {
            drawInternal(texMatrix, tex, xf, maskC, maskS, maskScale, grade, dither, useLut, strength,
                    lutSize, opacity, mask, premul, 0f, 0f, 0f, 0f);
        }

        /** 纯色全画布叠层（闪黑 / 闪白）：identity 变换铺满画布、无遮罩、不调色 / 不 LUT / 不抖动，alpha = 强度。 */
        void drawSolid(float r, float g, float b, float alpha, int anyTex) {
            drawInternal(IDENTITY_TEX, anyTex, new VideoEditModel.Mat2(), 0f, 1f, ONE,
                    false, false, false, 0f, 2, alpha, null, false, 1f, r, g, b);
        }

        private void drawInternal(float[] texMatrix, int tex, VideoEditModel.Mat2 xf, float maskC, float maskS,
                                  float[] maskScale, boolean grade, boolean dither, boolean useLut, float strength,
                                  int lutSize, float opacity, VideoEditModel.Mask mask, boolean premul,
                                  float solid, float solidR, float solidG, float solidB) {
            GLES30.glUseProgram(program);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex);
            GLES30.glUniform1i(uOes, 0);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex);
            GLES30.glUniform1i(uLut, 1);
            GLES30.glUniform1f(uUseLut, useLut ? 1f : 0f);
            GLES30.glUniform1f(uStrength, strength);
            GLES30.glUniform1f(uLutSize, Math.max(2, lutSize));
            GLES30.glUniform1f(uGrade, grade ? 1f : 0f);
            GLES30.glUniform1f(uDither, dither ? 1f : 0f);
            GLES30.glUniform1f(uPremul, premul ? 1f : 0f);
            GLES30.glUniform1f(uSolid, solid);
            GLES30.glUniform3f(uSolidColor, solidR, solidG, solidB);
            GLES30.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
            GLES30.glUniform4f(uXform, xf.m00, xf.m01, xf.m10, xf.m11);
            GLES30.glUniform2f(uShift, xf.tx, xf.ty);
            GLES30.glUniform2f(uMaskRot, maskC, maskS);
            GLES30.glUniform2f(uMaskScale, maskScale[0], maskScale[1]);
            int type = mask == null ? VideoEditModel.Mask.NONE : mask.type;
            float a0 = 0f, a1 = 0f, a2 = 0f, a3 = 0f;
            float feather = 0f;
            float inv = 0f;
            if (mask != null) {
                if (type == VideoEditModel.Mask.LINEAR) {
                    double rad = Math.toRadians(mask.angleDeg);
                    a0 = (float) Math.cos(rad);
                    a1 = (float) Math.sin(rad);
                    a2 = mask.pos;
                } else if (type == VideoEditModel.Mask.ELLIPSE) {
                    a0 = mask.cx; a1 = mask.cy; a2 = mask.rx; a3 = mask.ry;
                } else if (type == VideoEditModel.Mask.RECT) {
                    a0 = mask.cx; a1 = mask.cy; a2 = mask.hw; a3 = mask.hh;
                }
                feather = mask.feather < 0f ? 0f : (mask.feather > 1f ? 1f : mask.feather);
                inv = mask.invert ? 1f : 0f;
            }
            GLES30.glUniform1i(uMaskType, type);
            GLES30.glUniform4f(uMaskA, a0, a1, a2, a3);
            GLES30.glUniform2f(uMaskB, feather, inv);
            GLES30.glUniform1f(uOpacity, opacity);
            quadPos.position(0);
            quadTex.position(0);
            GLES30.glEnableVertexAttribArray(aPos);
            GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 8, quadPos);
            GLES30.glEnableVertexAttribArray(aTex);
            GLES30.glVertexAttribPointer(aTex, 2, GLES30.GL_FLOAT, false, 8, quadTex);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
            GLES30.glDisableVertexAttribArray(aPos);
            GLES30.glDisableVertexAttribArray(aTex);
        }

        void release() {
            if (program != 0) {
                try { GLES30.glDeleteProgram(program); } catch (Throwable ignored) { }
                program = 0;
            }
        }
    }

    // ---------------- 主轨动画 / 转场 / 空隙黑帧辅助 ----------------

    /**
     * 主轨 V1 单层绘制：fx 决定 alpha（乘进不透明度）/ scale（D 空间均匀缩放）/ (dx, dy)（D 空间平移，按 mainRotation 转到编码画布）。
     * premul=true 用于叠化（输出预乘颜色，配合 GL_ONE / GL_ONE）；无动画时与旧导出逐项一致。
     */
    private static void drawMainLayer(Compositor comp, float[] texMatrix, int tex, VideoMotion.Fx fx, float weight,
                                      boolean premul, VideoEditModel.Mat2 xf, float mq0, float mq1, int rotation,
                                      float maskC, float maskS, boolean useLut, float strength, int lutSize,
                                      VideoEditModel.Mask mask) {
        VideoAudioMixMath.mainAffine(fx, mq0, mq1, rotation, xf);
        float a = fx == null ? 1f : fx.alpha;
        a *= weight;
        if (a < 0f) a = 0f; else if (a > 1f) a = 1f;
        comp.draw(texMatrix, tex, xf, maskC, maskS, ONE, true, true, useLut, strength, lutSize, a, mask, premul);
    }

    /** 按主轨输出时间 outUs 推进 / 关闭叠加轨图层（主轨帧与空隙黑帧共用）。 */
    private void advanceOverlays(long outUs, List<VideoEditModel.Overlay> ovs, OverlayLayer[] layerByOv,
                                 List<OverlayLayer> openedLayers) throws Exception {
        for (int oi = 0; oi < ovs.size(); oi++) {
            VideoEditModel.Overlay ov = ovs.get(oi);
            if (outUs < ov.startUs || outUs >= ov.endUs()) {
                OverlayLayer dead = layerByOv[oi];
                if (dead != null) {
                    layerByOv[oi] = null;
                    openedLayers.remove(dead);
                    dead.close();
                }
                continue;
            }
            OverlayLayer ly = layerByOv[oi];
            if (ly == null) {
                ly = new OverlayLayer(ov);
                layerByOv[oi] = ly;
                openedLayers.add(ly);
            }
            ly.ensureFrame(VideoEditModel.overlaySourceUs(ov, outUs));
        }
    }

    /**
     * 按时间线时间 outUs 画所有活跃 V2 叠加层（含入场 / 出场动画）：
     * 局部时间 = clamp(outUs - ov.startUs, 0, ov.durUs)；alpha 乘到 opacity（再乘遮罩 alpha），
     * scale 乘到 D 空间适配缩放，dx/dy 加到 D 空间位置；之后再转编码画布（overlayAffine）。
     * 调用前必须已清黑底、开 GL_BLEND 且混合函数为 SRC_ALPHA / ONE_MINUS_SRC_ALPHA。
     */
    private void drawOverlays(long outUs, List<VideoEditModel.Overlay> ovs, OverlayLayer[] layerByOv, Compositor comp) {
        for (int oi = 0; oi < ovs.size(); oi++) {
            OverlayLayer ly = layerByOv[oi];
            if (ly == null || !ly.hasRendered) continue;
            VideoEditModel.Overlay ov = ovs.get(oi);
            float op = ov.opacity;
            if (op < 0f) op = 0f; else if (op > 1f) op = 1f;
            VideoMotion.Anim anim = ov.anim;
            VideoEditModel.Mat2 xf = ly.xform;
            if (anim != null && anim.isOn() && ov.durUs > 0L) {
                long local = outUs - ov.startUs;
                if (local < 0L) local = 0L; else if (local > ov.durUs) local = ov.durUs;
                VideoMotion.Fx fx = new VideoMotion.Fx();
                VideoMotion.clipFx(anim, local, ov.durUs, fx);
                op *= fx.alpha;
                if (op <= 0f) continue;
                xf = VideoAudioMixMath.overlayAffine(ov, fx, mainCodedW, mainCodedH, mainRotation);
            }
            if (op <= 0f) continue;
            float[] mrot = VideoEditModel.maskRot(ov.rotation);
            comp.draw(ly.texMatrix, ly.oesTex, xf, mrot[0], mrot[1], ONE,
                    false, false, false, 0f, 2, op, ov.mask);
        }
    }

    /** 把当前帧按输出时间 outUs（微秒）的 PTS 呈现给编码器输入 Surface。 */
    private void swapFrame(EGLDisplay dpy, EGLSurface eglSurf, long outUs) throws Exception {
        EGLExt.eglPresentationTimeANDROID(dpy, eglSurf, outUs * 1000L);
        if (!EGL14.eglSwapBuffers(dpy, eglSurf)) {
            throw new Exception("渲染到编码器失败（EGL 错误 " + EGL14.eglGetError() + "）");
        }
    }

    /** 纯黑全画布清屏（空隙黑帧：调色 / LUT 不参与，不把黑底调亮）。 */
    private static void clearBlack(int outW, int outH) {
        GLES30.glViewport(0, 0, outW, outH);
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST);
        GLES30.glDisable(GLES30.GL_BLEND);
        GLES30.glClearColor(0f, 0f, 0f, 1f);
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
        GLES30.glEnable(GLES30.GL_BLEND);
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA);
    }

    /**
     * 主轨空隙（首段之前 / 段间）生成真实黑底帧：时长 ≥ 一帧时，按帧间隔 frameUs = 1e6 / fps
     * 在 [gapStartUs, gapEndUs) 内逐帧渲染（tUs = gapStartUs + round(k · frameUs)），
     * 黑底之上仍按当前时间线时间绘制活跃的 V2 叠加层（含动画 / 变换 / 遮罩），并以 tUs 作为 PTS 送编码器。
     * 这样播放器不会在时间戳空洞处冻结上一帧。返回生成的黑帧数。
     */
    private int renderGapFrames(long gapStartUs, long gapEndUs, float fps,
                                EGLDisplay dpy, EGLSurface eglSurf, int outW, int outH, Compositor comp,
                                List<VideoEditModel.Overlay> ovs, OverlayLayer[] layerByOv,
                                List<OverlayLayer> openedLayers, Stage stage, long totalUs) throws Exception {
        if (gapEndUs <= gapStartUs || fps <= 0f) return 0;
        double frameUs = 1000000.0 / (double) fps;
        if ((double) (gapEndUs - gapStartUs) + 1e-6 < frameUs) return 0;   // 不足一帧：不生成黑帧
        int made = 0;
        for (long k = 0L; k < 100000000L; k++) {
            if (cancelled) throw new Exception("已取消");
            long tUs = gapStartUs + Math.round((double) k * frameUs);
            if (tUs >= gapEndUs) break;
            if (tUs <= lastFrameOutUs) continue;
            lastFrameOutUs = tUs;
            advanceOverlays(tUs, ovs, layerByOv, openedLayers);
            clearBlack(outW, outH);
            drawOverlays(tUs, ovs, layerByOv, comp);
            GLES30.glDisable(GLES30.GL_BLEND);
            swapFrame(dpy, eglSurf, tUs);
            frames++;
            made++;
            report(stage, "黑场填充 " + frames + " 帧", pctOf(tUs, totalUs));
            if (drainEncoder()) {
                encoderDone = true;
                break;
            }
        }
        return made;
    }

    /**
     * 主轨转场邻帧静帧：独立的 MediaExtractor + 硬解 + SurfaceTexture（OES 纹理），
     * 把主视频某一段的首帧（B 首帧）或末帧（A 末帧）解到自己的纹理。
     * 解到目标帧后立刻释放解码器 / 提取器 / Surface（只保留 SurfaceTexture 与 OES 纹理），
     * 转场窗口结束后 close() 释放纹理；不会长期占用额外解码器。
     */
    private final class StillFrame {
        final float[] texMatrix = new float[16];
        final FrameGate gate = new FrameGate();
        final Scratch scratch = new Scratch(1024 * 1024);
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int oesTex;
        SurfaceTexture st;
        boolean closed;

        /**
         * @param lastMode false = 取源区间 [loUs, hiUs) 的第一帧；true = 取该区间最后一帧（纹理停在最后一帧）
         */
        void load(String path, String mime, int srcW, int srcH, long loUs, long hiUs, boolean lastMode) throws Exception {
            MediaExtractor ex = null;
            MediaCodec dec = null;
            Surface surface = null;
            try {
                int[] ids = new int[1];
                GLES30.glGenTextures(1, ids, 0);
                oesTex = ids[0];
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
                GLES30.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
                GLES30.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
                GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
                st = new SurfaceTexture(oesTex);
                st.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                    @Override public void onFrameAvailable(SurfaceTexture s) { gate.signal(); }
                }, frameHandler);
                surface = new Surface(st);
                ex = new MediaExtractor();
                ex.setDataSource(path);
                int vTrack = -1;
                MediaFormat vf = null;
                for (int i = 0; i < ex.getTrackCount(); i++) {
                    MediaFormat f = ex.getTrackFormat(i);
                    String m = f.getString(MediaFormat.KEY_MIME);
                    if (m != null && m.startsWith("video/") && vTrack < 0) { vTrack = i; vf = f; }
                }
                if (vTrack < 0 || vf == null) throw new Exception("主视频没有视频轨");
                ex.selectTrack(vTrack);
                dec = MediaCodec.createDecoderByType(mime);
                try {
                    dec.configure(VideoExportOrientation.codedFrames(vf), surface, null, 0);
                } catch (Throwable t) {
                    dec.configure(plainVideoFormat(vf, mime, srcW, srcH), surface, null, 0);
                }
                dec.start();
                ex.seekTo(Math.max(0L, lastMode ? hiUs - 1L : loUs), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

                boolean got = false;
                boolean inputDone = false, eosQueued = false, decDone = false;
                boolean sampleLoaded = false;
                int sampleSize = 0, sampleFlags = 0;
                long samplePts = 0L;
                long lastProgress = System.currentTimeMillis();
                while (!decDone && !(got && !lastMode)) {
                    if (cancelled) throw new Exception("已取消");
                    if (System.currentTimeMillis() - lastProgress > FRAME_WAIT_MS) {
                        throw new Exception("转场邻帧解码超时");
                    }
                    if (!inputDone) {
                        if (!sampleLoaded) {
                            int size = scratch.read(ex);
                            if (size < 0) {
                                inputDone = true;
                            } else {
                                long t = Math.max(0L, ex.getSampleTime());
                                int fl = ex.getSampleFlags();
                                ex.advance();
                                if (t > hiUs + 2000000L) {
                                    inputDone = true;      // 已越过区间足够远：不再喂，收尾
                                } else {
                                    sampleLoaded = true;
                                    sampleSize = size;
                                    samplePts = t;
                                    sampleFlags = fl;
                                }
                            }
                        }
                        if (!inputDone && sampleLoaded) {
                            int in = dec.dequeueInputBuffer(0);
                            if (in >= 0) {
                                ByteBuffer ib = dec.getInputBuffer(in);
                                if (ib == null) throw new Exception("转场邻帧解码器没有给输入缓冲");
                                if (ib.remaining() < sampleSize) throw new Exception("转场邻帧解码输入缓冲太小");
                                ib.clear();
                                ByteBuffer sb = scratch.buffer();
                                sb.position(0);
                                sb.limit(sampleSize);
                                ib.put(sb);
                                int df = (sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                                dec.queueInputBuffer(in, 0, sampleSize, samplePts, df);
                                sampleLoaded = false;
                            }
                        }
                    } else if (!eosQueued) {
                        int in = dec.dequeueInputBuffer(0);
                        if (in >= 0) {
                            dec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eosQueued = true;
                        }
                    }
                    int out = dec.dequeueOutputBuffer(info, DECODE_TIMEOUT_US);
                    if (out == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                    if (out < 0) continue;
                    lastProgress = System.currentTimeMillis();
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    long pts = info.presentationTimeUs;
                    if (eos) {
                        dec.releaseOutputBuffer(out, false);
                        decDone = true;
                    } else if (pts < loUs) {
                        dec.releaseOutputBuffer(out, false);
                    } else if (lastMode) {
                        if (pts >= hiUs) {
                            // 已越过段末：不再渲染，纹理停在段内最后一帧
                            dec.releaseOutputBuffer(out, false);
                            decDone = true;
                        } else {
                            gate.reset();
                            dec.releaseOutputBuffer(out, true);
                            if (!gate.await()) {
                                if (cancelled) throw new Exception("已取消");
                                throw new Exception("转场邻帧没有送达");
                            }
                            st.updateTexImage();
                            st.getTransformMatrix(texMatrix);
                            got = true;
                        }
                    } else {
                        // FIRST：第一帧 ≥ loUs
                        gate.reset();
                        dec.releaseOutputBuffer(out, true);
                        if (!gate.await()) {
                            if (cancelled) throw new Exception("已取消");
                            throw new Exception("转场邻帧没有送达");
                        }
                        st.updateTexImage();
                        st.getTransformMatrix(texMatrix);
                        got = true;
                        decDone = true;
                    }
                }
                if (!got) throw new Exception("没有解出可用的转场帧");
            } finally {
                try { if (dec != null) { try { dec.stop(); } catch (Throwable ignored) { } dec.release(); } } catch (Throwable ignored) { }
                try { if (surface != null) surface.release(); } catch (Throwable ignored) { }
                try { if (ex != null) ex.release(); } catch (Throwable ignored) { }
            }
        }

        void close() {
            if (closed) return;
            closed = true;
            try { if (st != null) st.release(); } catch (Throwable ignored) { }
            st = null;
            if (oesTex != 0) {
                try { GLES30.glDeleteTextures(1, new int[]{oesTex}, 0); } catch (Throwable ignored) { }
                oesTex = 0;
            }
        }
    }

    private volatile boolean cancelled;

    /** 主轨解码帧到达信号（回调线程置位、导出线程等待）。 */
    private FrameGate mainGate;
    /** 所有 SurfaceTexture 共用的帧回调 Handler（回调线程）。 */
    private Handler frameHandler;
    /** 当前导出的主轨编码尺寸与旋转（叠加层矩阵按它换算到同一编码画布）。 */
    private int mainCodedW, mainCodedH, mainRotation;

    private long lastStageMs;
    private int lastStagePct = -2;

    // 一次导出期间的共享状态（run() 内部使用，导出结束后全部释放）
    private MediaCodec decoder;
    private MediaCodec encoder;
    private MediaMuxer muxer;
    private int videoMuxTrack = -1;
    private boolean muxerStarted;
    private boolean encoderDone;
    private final MediaCodec.BufferInfo einfo = new MediaCodec.BufferInfo();
    private long lastVideoOutUs = -1L;
    private long lastFrameOutUs = -1L;
    private int frames;

    /** 请求取消：导出线程会在下一轮循环里退出并删掉半成品。 */
    void cancel() {
        cancelled = true;
    }

    /** 供混音管线查询是否已请求取消。 */
    boolean isCancelled() { return cancelled; }

    /** 供混音管线转发阶段进度（与导出共用同一套节流）。 */
    void reportStage(Stage stage, String text, int pct) { report(stage, text, pct); }

    /**
     * 同步导出。成功返回后 {@code dst} 是完整文件；失败抛中文异常且不留半成品。
     *
     * @param src   原视频
     * @param opt   剪辑 / 调色参数
     * @param dst   输出文件（.mp4）
     * @param stage 进度回调，可为 null
     */
    void run(File src, Options opt, File dst, Stage stage) throws Exception {
        if (src == null || !src.isFile()) throw new Exception("视频文件不存在");
        if (opt == null) throw new Exception("导出参数不可用");
        if (dst == null) throw new Exception("输出路径不可用");
        if (opt.segments == null || opt.segments.isEmpty()) throw new Exception("至少要保留一段视频");

        // 复用同一个实例时，上一轮的取消标志不能带到这一轮
        cancelled = false;
        frames = 0;
        lastVideoOutUs = -1L;
        lastFrameOutUs = -1L;
        videoMuxTrack = -1;
        muxerStarted = false;
        encoderDone = false;
        decoder = null;
        encoder = null;
        muxer = null;
        mainCodedW = 0;
        mainCodedH = 0;
        mainRotation = 0;
        mainGate = null;
        frameHandler = null;

        if (dst.exists() || dst.getCanonicalFile().equals(src.getCanonicalFile()))
            throw new Exception("输出文件已存在，未覆盖");
        long expectedUs = 0;
        boolean mustHaveAudio = false;

        float strength = opt.lutStrength;
        if (Float.isNaN(strength)) strength = 0f;
        if (strength < 0f) strength = 0f;
        if (strength > 1f) strength = 1f;
        EditorPage.LutData lut = opt.lut;
        if (lut != null && (lut.data == null || lut.size < 2)) {
            throw new Exception("LUT 数据不可用，请更换或关闭 LUT");
        }
        final boolean useLut = lut != null && strength > 0f;
        VideoGrade.Params grade = opt.grade != null ? opt.grade : new VideoGrade.Params();

        MediaExtractor exV = new MediaExtractor();
        AudioPump audio = null;
        VideoAudioMix mixed = null;
        StillFrame still = null;
        SurfaceTexture surfaceTexture = null;
        Surface decSurface = null;
        Surface encSurface = null;
        HandlerThread frameThread = null;
        EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
        EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        EGLSurface eglSurf = EGL14.EGL_NO_SURFACE;
        int oesTex = 0;
        int lutTex = 0;
        Compositor comp = null;
        final List<OverlayLayer> openedLayers = new ArrayList<OverlayLayer>();
        boolean done = false, created = false;

        try {
            exV.setDataSource(src.getAbsolutePath());

            int vTrack = -1;
            int aTrack = -1;
            for (int i = 0; i < exV.getTrackCount(); i++) {
                MediaFormat f = exV.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m == null) continue;
                if (m.startsWith("video/") && vTrack < 0) vTrack = i;
                else if (m.startsWith("audio/") && aTrack < 0) aTrack = i;
            }
            if (vTrack < 0) throw new Exception("这个文件里没有视频轨");

            // 独立音频轨（混音）与主轨原声的校验：
            //   · audioClips 为空：沿用旧条件（withAudio 且（源有音轨 或 requireAudio）→ 成片必须有原声；代理缺原声沿用旧中文报错）。
            //   · audioClips 非空：改走混音管线（输出单条 44.1kHz 立体声 AAC-LC）；主轨无音轨也照常输出混音轨，
            //     但旧 requireAudio 语义保留（withAudio 且 requireAudio 而源无音轨时仍报同样的错）。
            final boolean hasClips = opt.audioClips != null && !opt.audioClips.isEmpty();
            final boolean needOriginal = opt.withAudio && (aTrack >= 0 || opt.requireAudio);
            if (needOriginal && aTrack < 0) throw new Exception("代理缺少原声音轨，请改用原片或明确关闭保留原声");
            mustHaveAudio = needOriginal || hasClips;
            MediaFormat vf = exV.getTrackFormat(vTrack);
            String mime = vf.getString(MediaFormat.KEY_MIME);
            int srcW = intOf(vf, MediaFormat.KEY_WIDTH, 0);
            int srcH = intOf(vf, MediaFormat.KEY_HEIGHT, 0);
            if (srcW <= 0 || srcH <= 0) throw new Exception("读不到视频尺寸");

            int rotation = intOf(vf, MediaFormat.KEY_ROTATION, 0);
            long durationUs = longOf(vf, MediaFormat.KEY_DURATION, 0L);
            if (rotation == 0 || durationUs <= 0L) {
                // 老封装有时不给这两个值，退回元数据读取
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(src.getAbsolutePath());
                    if (rotation == 0) {
                        try {
                            String r = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                            if (r != null) rotation = Integer.parseInt(r.trim());
                        } catch (Throwable ignored) { }
                    }
                    if (durationUs <= 0L) {
                        try {
                            String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                            if (d != null) durationUs = Long.parseLong(d.trim()) * 1000L;
                        } catch (Throwable ignored) { }
                    }
                } catch (Throwable ignored) {
                    // 元数据读不到就按 0 处理：进度条走不确定态
                } finally {
                    try { mmr.release(); } catch (Throwable ignored) { }
                }
            }

            // ---------- 片段校验 ----------
            List<Segment> segs = new ArrayList<Segment>(opt.segments);
            for (int i = 0; i < segs.size(); i++) {
                Segment s = segs.get(i);
                if (s == null) throw new Exception("第 " + (i + 1) + " 段是空的");
                if (s.startUs < 0L) throw new Exception("第 " + (i + 1) + " 段起点不能为负");
                if (s.endUs <= s.startUs) throw new Exception("第 " + (i + 1) + " 段长度为零或为负");
                if (durationUs > 0L && s.endUs > durationUs + SEGMENT_TOLERANCE_US) {
                    throw new Exception("第 " + (i + 1) + " 段超出了视频时长");
                }
            }
            // 注意：主轨自由剪辑下，各段是「源时间区间 + 绝对时间线起点」的独立引用，源区间允许重叠 / 先后重复
            // （例：分割后把后段右移留空隙，再把前段延长或把后段左端左退，时间线仍不重叠但源区间会重叠）。
            // 导出逐段独立 seek 解码，不依赖源区间互斥，因此这里不拒绝源区间重叠；只校验上面的单段边界与时长。
            // 主轨自由时间线：每段的输出起点 = Segment.timelineStartUs（≥0 时用显式绝对起点，允许首段之前 / 段间空隙；
            // <0 保持旧行为 = 前一段结束）。若传入顺序出现重叠，后段起点夹到不小于前段结束，避免时间戳倒退。
            // 输出总时长 = 最后一个主轨段的起点 + 该段时长（全为旧模式时即各段时长之和）。
            final int nSegs = segs.size();
            final long[] segLens = new long[nSegs];
            long[] tlStarts = new long[nSegs];
            for (int i = 0; i < nSegs; i++) {
                Segment s = segs.get(i);
                segLens[i] = s.endUs - s.startUs;
                tlStarts[i] = s.timelineStartUs;
            }
            long[] offsets = VideoAudioMixMath.resolveTimelineOffsets(tlStarts, segLens);
            long totalUs = VideoAudioMixMath.timelineTotalUs(offsets, segLens);
            // 主轨每段动画 / 相邻边界转场（转场仅在相邻段首尾相接、中间无空隙时生效）
            final VideoMotion.Anim[] segAnims = new VideoMotion.Anim[nSegs];
            for (int i = 0; i < nSegs; i++) {
                segAnims[i] = (opt.segmentAnims != null && i < opt.segmentAnims.size()) ? opt.segmentAnims.get(i) : null;
            }
            final VideoAudioMixMath.Boundary[] boundaries =
                    VideoAudioMixMath.buildBoundaries(segLens, offsets, opt.transitions);
            // 独立音频轨片段提前校验（文件缺失 / 无音轨 / 时长不可用 → 中文异常中止，不白跑视频编码）
            if (hasClips) VideoAudioMix.validateClips(opt.audioClips);

            // ---------- 输出尺寸 ----------
            expectedUs = totalUs;
            int outW = srcW;
            int outH = srcH;
            if (opt.maxLongSide > 0) {
                int longSide = Math.max(srcW, srcH);
                if (longSide > opt.maxLongSide) {
                    double sc = (double) opt.maxLongSide / (double) longSide;
                    outW = (int) Math.round(srcW * sc);
                    outH = (int) Math.round(srcH * sc);
                }
            }
            // 编码器要偶数边长：奇数边往下取 1 像素，着色器整屏铺满，缩放自动完成
            outW = (outW % 2 == 0) ? outW : outW - 1;
            outH = (outH % 2 == 0) ? outH : outH - 1;
            if (outW < 2 || outH < 2) throw new Exception("输出尺寸太小（" + outW + "x" + outH + "）");

            float fps = floatOf(vf, MediaFormat.KEY_FRAME_RATE, 0f);
            if (fps <= 0f || fps > 240f) fps = 30f;
            final boolean decimate = opt.frameLimit > 0 && opt.frameLimit < fps;
            if (decimate) fps = opt.frameLimit;
            long srcBitrate = longOf(vf, MediaFormat.KEY_BIT_RATE, intOf(vf, MediaFormat.KEY_BIT_RATE, 0));
            long bitrate;
            if (srcBitrate > 0L && outW == srcW && outH == srcH) {
                bitrate = srcBitrate;
            } else {
                bitrate = (long) (outW * (long) outH * fps * 0.12f);
            }
            if (bitrate < 1500000L) bitrate = 1500000L;
            if (bitrate > 80000000L) bitrate = 80000000L;
            if (opt.bitrateMbps > 0) bitrate = Math.min(200, opt.bitrateMbps) * 1000000L;
            String videoMime = opt.hevc ? "video/hevc" : "video/avc";

            // ---------- 变宽还原 / 遮罩 / 叠加轨 ----------
            mainCodedW = srcW;
            mainCodedH = srcH;
            mainRotation = rotation;
            final float anam = VideoEditModel.clampAnamorphic(opt.anamorphic);
            final VideoEditModel.Mask mainMask = opt.mask != null ? opt.mask.copy() : new VideoEditModel.Mask();
            final float[] mq = VideoEditModel.mainQuad(rotation, anam);
            final VideoEditModel.Mat2 mainDrawXf = new VideoEditModel.Mat2();
            final float[] mainMaskRot = VideoEditModel.maskRot(rotation);
            final float mainMaskRotC = mainMaskRot[0];
            final float mainMaskRotS = mainMaskRot[1];
            final List<VideoEditModel.Overlay> ovs = new ArrayList<VideoEditModel.Overlay>();
            if (opt.overlays != null) {
                for (int oi = 0; oi < opt.overlays.size(); oi++) {
                    VideoEditModel.Overlay srcOv = opt.overlays.get(oi);
                    if (srcOv == null || !srcOv.visible) continue;   // 隐藏层不参与预览 / 导出
                    if (srcOv.path == null || srcOv.path.isEmpty() || !new File(srcOv.path).isFile()) {
                        throw new Exception("叠加片段文件不存在：" + (srcOv.name == null ? "" : srcOv.name));
                    }
                    if (srcOv.durUs <= 0L || srcOv.srcInUs < 0L) throw new Exception("叠加片段时长或入点不可用");
                    if (srcOv.startUs < 0L) throw new Exception("叠加片段起点不能为负");
                    VideoEditModel.Overlay copy = srcOv.copy();
                    if (copy.srcDurUs > 0L && copy.srcInUs + copy.durUs > copy.srcDurUs + SEGMENT_TOLERANCE_US) {
                        copy.durUs = copy.srcDurUs - copy.srcInUs;
                        if (copy.durUs <= 0L) throw new Exception("叠加片段超出源素材时长");
                    }
                    if (copy.startUs >= totalUs) continue;      // 完全落在成片之外：不参与
                    ovs.add(copy);
                }
            }
            final OverlayLayer[] layerByOv = new OverlayLayer[ovs.size()];

            report(stage, "准备…", -1);

            // ---------- 编码器 ----------
            MediaFormat ef = MediaFormat.createVideoFormat(videoMime, outW, outH);
            ef.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            ef.setInteger(MediaFormat.KEY_BIT_RATE, (int) Math.min(bitrate, Integer.MAX_VALUE));
            ef.setFloat(MediaFormat.KEY_FRAME_RATE, fps);
            ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            if (opt.sdrOutput) {
                ef.setInteger(MediaFormat.KEY_COLOR_STANDARD,MediaFormat.COLOR_STANDARD_BT709);
                ef.setInteger(MediaFormat.KEY_COLOR_TRANSFER,MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
                ef.setInteger(MediaFormat.KEY_COLOR_RANGE,MediaFormat.COLOR_RANGE_LIMITED);
            } else copyColorInfo(vf, ef, outW, outH);
            try {
                encoder = MediaCodec.createEncoderByType(videoMime);
                try {
                    encoder.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                } catch (Throwable t) {
                    // 个别编码器不认色彩标准这几个键：去掉再配一次
                    MediaFormat plain = MediaFormat.createVideoFormat(videoMime, outW, outH);
                    plain.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                    plain.setInteger(MediaFormat.KEY_BIT_RATE, (int) Math.min(bitrate, Integer.MAX_VALUE));
                    plain.setInteger(MediaFormat.KEY_FRAME_RATE, Math.max(1,Math.round(fps)));
                    plain.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                    if (opt.sdrOutput) throw new Exception("编码器不接受 Rec.709 输出标记", t);
                    encoder.configure(plain, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                }
                encSurface = encoder.createInputSurface();
                encoder.start();
            } catch (Throwable t) {
                // 4K / 10bit 源片最常在这里翻车，给一句能看懂的中文原因
                throw new Exception("编码器初始化失败（" + outW + "x" + outH + "）：" + t);
            }

            // ---------- EGL + GL ----------
            report(stage, "准备渲染管线…", -1);
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (dpy == EGL14.EGL_NO_DISPLAY) throw new Exception("拿不到 EGL 显示设备");
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) throw new Exception("EGL 初始化失败");
            int[] cfgAttr = new int[]{
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
            };
            EGLConfig[] cfgs = new EGLConfig[1];
            int[] cfgCount = new int[1];
            if (!EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, cfgCount, 0) || cfgCount[0] <= 0) {
                throw new Exception("没有可用的 EGL 配置（需要 OpenGL ES 3.0）");
            }
            ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE}, 0);
            if (ctx == EGL14.EGL_NO_CONTEXT) throw new Exception("创建 EGL 上下文失败（设备可能不支持 ES 3.0）");
            eglSurf = EGL14.eglCreateWindowSurface(dpy, cfgs[0], encSurface,
                    new int[]{EGL14.EGL_NONE}, 0);
            if (eglSurf == EGL14.EGL_NO_SURFACE) throw new Exception("创建编码输入 Surface 失败");
            if (!EGL14.eglMakeCurrent(dpy, eglSurf, eglSurf, ctx)) throw new Exception("EGL 上下文绑定失败");

            int lutSize;
            {
                // 不套 LUT 时也放一张恒等 3D 纹理：着色器里 sampler3D 始终指向有效纹理，避免严格驱动报采样器类型冲突
                EditorPage.LutData lutForTex = useLut ? lut : StudioLook.identity();
                lutTex = buildLutTexture(lutForTex);
                lutSize = lutTextureSize(lutForTex);
            }
            comp = new Compositor(lutTex);
            comp.init();
            comp.setGrade(grade, strength, lutSize);

            frameThread = new HandlerThread("vedit-frame");
            frameThread.start();
            frameHandler = new Handler(frameThread.getLooper());

            int[] texIds = new int[1];
            GLES30.glGenTextures(1, texIds, 0);
            oesTex = texIds[0];
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
            GLES30.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);

            mainGate = new FrameGate();
            surfaceTexture = new SurfaceTexture(oesTex);
            surfaceTexture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                @Override public void onFrameAvailable(SurfaceTexture st) {
                    mainGate.signal();
                }
            }, frameHandler);
            decSurface = new Surface(surfaceTexture);

            // ---------- 解码器 ----------
            report(stage, "准备解码器…", -1);
            try {
                decoder = MediaCodec.createDecoderByType(mime);
                try {
                    decoder.configure(VideoExportOrientation.codedFrames(vf), decSurface, null, 0);
                } catch (Throwable t) {
                    // 个别解码器不认色彩等附加键：换精简格式再试
                    decoder.configure(plainVideoFormat(vf, mime, srcW, srcH), decSurface, null, 0);
                }
                decoder.start();
            } catch (Throwable t) {
                throw new Exception("这台设备解不了这种视频（" + mime + " "
                        + srcW + "x" + srcH + "）：" + t);
            }

            // ---------- 封装 ----------
            if(!dst.createNewFile())throw new Exception("输出文件已存在，未覆盖");
            created=true;
            muxer = new MediaMuxer(dst.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            // 旋转只在这里处理一次：写进封装，GL 里不再转
            VideoExportOrientation.write(muxer, rotation);

            // 音频轨必须在封装启动前加好，所以这里先定方案（混音 / 透传 / 转码）
            if (hasClips) {
                // 独立音频轨真实混音：主轨原声（withAudio 且主视频有音轨时按绝对 timelineStartUs 混入）+ 各 audioClips
                boolean mixMain = opt.withAudio && aTrack >= 0;
                mixed = new VideoAudioMix(this, src, mixMain, segs, offsets, totalUs,
                        new ArrayList<VideoAudioClip>(opt.audioClips), muxer, dst);
                try {
                    if (!mixed.prepare()) throw new Exception("混音音轨初始化失败");
                } catch (Exception t) {
                    throw new Exception("无法初始化混音音频轨，已停止导出", t);
                }
            } else if (mustHaveAudio) {
                MediaExtractor exA = new MediaExtractor();
                try {
                    exA.setDataSource(src.getAbsolutePath());
                    exA.selectTrack(aTrack);
                    audio = new AudioPump(exA, exA.getTrackFormat(aTrack), muxer);
                    // 主轨时间线有空隙（首段之前 / 段间）时 AAC 透传无法凭空补静音，强制走「解码 → 补静音 → 转码」
                    boolean gaps = false;
                    long prevEnd = 0L;
                    for (int i = 0; i < segs.size(); i++) {
                        if (offsets[i] > prevEnd) gaps = true;
                        prevEnd = offsets[i] + segLens[i];
                    }
                    if (!audio.prepare(gaps)) throw new Exception("音频转码初始化失败");
                } catch (Exception t) {
                    if (audio == null) exA.release();
                    throw new Exception("无法保留原声，已停止导出。可关闭保留原声后重试", t);
                }
            }

            exV.selectTrack(vTrack);

            int maxInput = intOf(vf, MediaFormat.KEY_MAX_INPUT_SIZE, 0);
            Scratch videoScratch = new Scratch(Math.max(8 * 1024 * 1024, maxInput));

            FloatBuffer quadPos = directFloats(new float[]{
                    -1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f
            });
            FloatBuffer quadTex = directFloats(new float[]{
                    0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f
            });
            float[] texMatrix = new float[16];

            MediaCodec.BufferInfo dinfo = new MediaCodec.BufferInfo();
            int stillKind = 0, stillBoundary = -1;   // 当前缓存的转场静帧：1 = B 首帧，2 = A 末帧

            // ---------- 逐段转码 ----------
            for (int si = 0; si < segs.size() && !encoderDone; si++) {
                Segment seg = segs.get(si);
                long segLen = seg.endUs - seg.startUs;
                long offset = offsets[si];
                String segText = "转码片段 " + (si + 1) + "/" + segs.size() + "…";
                report(stage, segText, pctOf(offset, totalUs));

                // 主轨空隙（首段之前 / 段间）：按帧间隔补真实黑底帧（V2 叠加层照常绘制），PTS = 空隙起点 + k·帧间隔
                long prevEndUs = (si == 0) ? 0L : (offsets[si - 1] + segLens[si - 1]);
                if (offset > prevEndUs) {
                    renderGapFrames(prevEndUs, offset, fps, dpy, eglSurf, outW, outH, comp,
                            ovs, layerByOv, openedLayers, stage, totalUs);
                    if (encoderDone) break;
                }

                if (si > 0) {
                    try {
                        decoder.flush();
                    } catch (Throwable t) {
                        throw new Exception("解码器重置失败：" + t);
                    }
                    // 段与段之间强制一个关键帧，拼接处更好定位
                    try {
                        Bundle params = new Bundle();
                        params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                        encoder.setParameters(params);
                    } catch (Throwable ignored) { }
                }
                if (mainGate != null) mainGate.reset();
                exV.seekTo(seg.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

                boolean inputDone = false;
                boolean decoderDone = false;
                // 喂过段末的样点、也拿到过段末之后的输出帧，才可以停手：
                // 有 B 帧时，显示时间在段内的帧会依赖显示时间在段外的参考帧，不能一见段末就停。
                boolean sawInBeyond = false;
                boolean sawOutBeyond = false;
                boolean feedStop = false;
                int segFrames = 0;
                long lastSlot = -1L;

                while (!decoderDone) {
                    if (cancelled) throw new Exception("已取消");

                    // 1) 喂解码器输入
                    if (!inputDone) {
                        int in = decoder.dequeueInputBuffer(0);
                        if (in >= 0) {
                            if (feedStop) {
                                decoder.queueInputBuffer(in, 0, 0, 0,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                ByteBuffer ib = decoder.getInputBuffer(in);
                                if (ib == null) throw new Exception("解码器没有给输入缓冲");
                                int size = videoScratch.read(exV);
                                if (size < 0) {
                                    decoder.queueInputBuffer(in, 0, 0, 0,
                                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                    inputDone = true;
                                } else {
                                    long pts = Math.max(0L, exV.getSampleTime());
                                    int flags = exV.getSampleFlags();
                                    if (pts >= seg.endUs) sawInBeyond = true;
                                    ByteBuffer sb = videoScratch.buffer();
                                    ib.clear();
                                    if (ib.remaining() < size) {
                                        throw new Exception("解码器输入缓冲太小（" + ib.remaining()
                                                + " < " + size + "）");
                                    }
                                    sb.position(0);
                                    sb.limit(size);
                                    ib.put(sb);
                                    // 关键帧标志照抄给解码器：个别硬解要靠它认出首帧
                                    int decFlags = (flags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                            ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                                    decoder.queueInputBuffer(in, 0, size, pts, decFlags);
                                    exV.advance();
                                    if (sawInBeyond && sawOutBeyond) feedStop = true;
                                }
                            }
                        }
                    }

                    // 2) 取解码输出：帧级精确过滤 [startUs, endUs)
                    int out = decoder.dequeueOutputBuffer(dinfo, DECODE_TIMEOUT_US);
                    if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        // 没帧：继续排编码器输出
                    } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // 解码格式变化不影响导出，忽略
                    } else if (out >= 0) {
                        boolean eos = (dinfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        long srcPtsUs = dinfo.presentationTimeUs;
                        if (eos) {
                            decoder.releaseOutputBuffer(out, false);
                            decoderDone = true;
                        } else if (srcPtsUs < seg.startUs || srcPtsUs >= seg.endUs) {
                            // 段外的帧直接丢，不渲染
                            if (srcPtsUs >= seg.endUs) sawOutBeyond = true;
                            decoder.releaseOutputBuffer(out, false);
                        } else {
                            long slot=-1L;
                            if(decimate) {
                                slot=Math.round((srcPtsUs-seg.startUs)*(double)opt.frameLimit/1000000.0);
                                long slotUs=slot*1000000L/opt.frameLimit;
                                if((segFrames>0 && slot<=lastSlot) || slotUs>=seg.endUs-seg.startUs) {decoder.releaseOutputBuffer(out,false);continue;}
                            }
                            // ★ 输出到 Surface 时 BufferInfo.size 常常是 0，不能用 size 判断有没有画面
                            decoder.releaseOutputBuffer(out, true);
                            if (!awaitFrame()) {
                                throw new Exception(cancelled
                                        ? "已取消" : "解码帧没有送达（设备可能不支持这个编码）");
                            }
                            surfaceTexture.updateTexImage();
                            long outUs = offset + (decimate ? slot*1000000L/opt.frameLimit : srcPtsUs - seg.startUs);
                            if(decimate) lastSlot=slot;
                            if (outUs < 0L) outUs = 0L;
                            if (outUs <= lastFrameOutUs) outUs = lastFrameOutUs + 1L;
                            lastFrameOutUs = outUs;
                            surfaceTexture.getTransformMatrix(texMatrix);

                            // 段内局部时间（入场 / 出场动画与转场用；decimate 模式也一致 = outUs - 段在时间线上的起点）
                            long localUs = outUs - offset;
                            if (localUs < 0L) localUs = 0L; else if (localUs > segLen) localUs = segLen;

                            // ---------- 叠加轨：按主轨时间推进 / 领取对应的叠加帧 ----------
                            advanceOverlays(outUs, ovs, layerByOv, openedLayers);

                            // ---------- 转场状态：只在相邻段首尾相接（无空隙）的边界窗口内生效 ----------
                            VideoAudioMixMath.Boundary trb = VideoAudioMixMath.activeBoundary(boundaries, outUs);
                            boolean trAdjacent = trb != null && (si == trb.index || si == trb.index + 1);
                            boolean trDissolve = trAdjacent && trb.dissolve;
                            if (trDissolve) {
                                // 叠化邻帧静帧：前半段（当前是 A）取 B 首帧；后半段（当前是 B）取 A 末帧。
                                // 与当前段 / 边界不对应时关闭重建；窗口外立即释放（纹理 + SurfaceTexture）。
                                boolean curIsA = si == trb.index;
                                int wantKind = curIsA ? 1 : 2;
                                if (still != null && (stillKind != wantKind || stillBoundary != trb.index)) {
                                    still.close();
                                    still = null;
                                    stillKind = 0;
                                    stillBoundary = -1;
                                }
                                if (still == null) {
                                    long slo, shi;
                                    boolean lastMode;
                                    if (curIsA) {
                                        Segment sb = segs.get(trb.index + 1);
                                        slo = sb.startUs; shi = sb.endUs; lastMode = false;
                                    } else {
                                        Segment sa = segs.get(trb.index);
                                        slo = sa.startUs; shi = sa.endUs; lastMode = true;
                                    }
                                    StillFrame sf = new StillFrame();
                                    try {
                                        sf.load(src.getAbsolutePath(), mime, srcW, srcH, slo, shi, lastMode);
                                    } catch (Exception e) {
                                        try { sf.close(); } catch (Throwable ignored) { }
                                        if (cancelled) throw new Exception("已取消");
                                        throw new Exception("转场画面准备失败：" + e.getMessage(), e);
                                    }
                                    still = sf;
                                    stillKind = wantKind;
                                    stillBoundary = trb.index;
                                }
                            } else if (still != null) {
                                still.close();
                                still = null;
                                stillKind = 0;
                                stillBoundary = -1;
                            }

                            // ---------- 多轨合成：黑底 → V1（动画 / 转场 / 调色 + LUT + 变宽 + 遮罩）→ V2…（动画 + 变换 + 不透明度 + 遮罩） ----------
                            clearBlack(outW, outH);

                            if (trDissolve) {
                                // 叠化：在主轨 V1 层内混合（B 权重 = mix，A 权重 = 1 - mix）。
                                // 片元输出预乘颜色 + GL_ONE / GL_ONE 叠加在清黑后的画布上：
                                //   结果 = (1-mix)·aA·A + mix·aB·B（精确线性混合，无交叉衰减），a = 该层动画 alpha。
                                float mix = VideoAudioMixMath.dissolveWeightB(outUs, trb);
                                float wA = 1f - mix;
                                boolean curIsA = si == trb.index;
                                VideoMotion.Fx curFx = new VideoMotion.Fx();
                                VideoMotion.clipFx(segAnims[si], localUs, segLen, curFx);
                                GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE);
                                if (curIsA) {
                                    // A 当前帧（当前源时间）+ B 首帧（源 segB.startUs，局部时间 0 的动画 fx）
                                    drawMainLayer(comp, texMatrix, oesTex, curFx, wA, true, mainDrawXf,
                                            mq[0], mq[1], mainRotation, mainMaskRotC, mainMaskRotS,
                                            useLut, strength, lutSize, mainMask);
                                    VideoMotion.Fx bFx = new VideoMotion.Fx();
                                    VideoMotion.clipFx(segAnims[trb.index + 1], 0L, segLens[trb.index + 1], bFx);
                                    drawMainLayer(comp, still.texMatrix, still.oesTex, bFx, mix, true, mainDrawXf,
                                            mq[0], mq[1], mainRotation, mainMaskRotC, mainMaskRotS,
                                            useLut, strength, lutSize, mainMask);
                                } else {
                                    // A 末帧（源段末，局部时间 = 段长的动画 fx）+ B 当前帧
                                    VideoMotion.Fx aFx = new VideoMotion.Fx();
                                    VideoMotion.clipFx(segAnims[trb.index], segLens[trb.index], segLens[trb.index], aFx);
                                    drawMainLayer(comp, still.texMatrix, still.oesTex, aFx, wA, true, mainDrawXf,
                                            mq[0], mq[1], mainRotation, mainMaskRotC, mainMaskRotS,
                                            useLut, strength, lutSize, mainMask);
                                    drawMainLayer(comp, texMatrix, oesTex, curFx, mix, true, mainDrawXf,
                                            mq[0], mq[1], mainRotation, mainMaskRotC, mainMaskRotS,
                                            useLut, strength, lutSize, mainMask);
                                }
                                GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA);
                            } else {
                                // 主轨 V1 当前帧 + 入场 / 出场动画（无动画时几何 / alpha 与旧导出逐项一致）
                                VideoMotion.Fx curFx = new VideoMotion.Fx();
                                VideoMotion.clipFx(segAnims[si], localUs, segLen, curFx);
                                // 遮罩局部坐标 = 图层图像自己的归一化坐标（随图层旋转 / 拉伸，与预览一致）→ 缩放恒为 1
                                drawMainLayer(comp, texMatrix, oesTex, curFx, 1f, false, mainDrawXf,
                                        mq[0], mq[1], mainRotation, mainMaskRotC, mainMaskRotS,
                                        useLut, strength, lutSize, mainMask);
                                if (trAdjacent && !trb.dissolve) {
                                    // 闪黑 / 闪白：V1 层内再叠一层纯黑 / 纯白，强度 = flashAmount(p)（0→1→0，边界最强）；
                                    // V2 叠加层在其后叠加，不被闪色覆盖
                                    float amt = VideoAudioMixMath.flashStrength(outUs, trb);
                                    if (amt > 0f) {
                                        if (trb.type == VideoMotion.TR_WHITE) comp.drawSolid(1f, 1f, 1f, amt, oesTex);
                                        else comp.drawSolid(0f, 0f, 0f, amt, oesTex);
                                    }
                                }
                            }

                            // V2 叠加层在 V1（含转场 / 闪色）之后照常叠加，只受自己的动画 / 变换 / 遮罩影响
                            drawOverlays(outUs, ovs, layerByOv, comp);
                            GLES30.glDisable(GLES30.GL_BLEND);

                            swapFrame(dpy, eglSurf, outUs);
                            frames++;
                            segFrames++;
                            long doneUs = offset + Math.min(segLen, srcPtsUs - seg.startUs);
                            report(stage, segText + " " + frames + " 帧", pctOf(doneUs, totalUs));
                        }
                    }

                    // 3) 排编码器输出
                    if (drainEncoder()) {
                        encoderDone = true;
                        break;
                    }
                }

                if (segFrames <= 0) {
                    // 极短片段可能正好落在两帧之间：不报错，时间轴按名义长度走，音画不会错位
                    throw new Exception("第 " + (si + 1) + " 段没有画面，已取消不完整的输出");
                }
                // 尾帧保持：稀疏 / 可变帧率源（如低帧率录屏）最后一段的末帧可能离时间线终点还有一长段，
                // 不补帧的话封装器按上一帧间隔估算末帧时长，成片时长会明显短于时间线（且会被成片校验拒绝）。
                // 末段若在时间线终点前已无新帧，把最后一帧按 ≤50ms 的步长保持到终点（画面与预览「末帧停留到片段结束」一致），
                // 并保证最后一帧紧贴终点，使末帧间隔不超过步长、轨道时长与时间线长度吻合。
                if (si == segs.size() - 1 && !encoderDone) {
                    long endHoldUs = totalUs - 1L;
                    if (lastFrameOutUs < endHoldUs) {
                        double frameUs = 1000000.0 / (double) fps;
                        long stepUs = Math.max(1000L, Math.round(Math.min(frameUs, 50000.0)));
                        long tUs = lastFrameOutUs + stepUs;
                        while (!encoderDone) {
                            if (cancelled) throw new Exception("已取消");
                            long atUs = Math.min(tUs, endHoldUs);
                            long holdLocal = atUs - offset;
                            if (holdLocal < 0L) holdLocal = 0L; else if (holdLocal > segLen) holdLocal = segLen;
                            VideoMotion.Fx holdFx = new VideoMotion.Fx();
                            VideoMotion.clipFx(segAnims[si], holdLocal, segLen, holdFx);
                            advanceOverlays(atUs, ovs, layerByOv, openedLayers);
                            clearBlack(outW, outH);
                            drawMainLayer(comp, texMatrix, oesTex, holdFx, 1f, false, mainDrawXf,
                                    mq[0], mq[1], mainRotation, mainMaskRotC, mainMaskRotS,
                                    useLut, strength, lutSize, mainMask);
                            drawOverlays(atUs, ovs, layerByOv, comp);
                            GLES30.glDisable(GLES30.GL_BLEND);
                            swapFrame(dpy, eglSurf, atUs);
                            lastFrameOutUs = atUs;
                            frames++;
                            report(stage, "尾帧保持 " + frames + " 帧", pctOf(atUs, totalUs));
                            if (drainEncoder()) {
                                encoderDone = true;
                                break;
                            }
                            if (atUs >= endHoldUs) break;
                            tUs += stepUs;
                        }
                    }
                }
            }

            if (frames <= 0) throw new Exception("一帧都没解出来");

            // ---------- 合成：音频拼接 ----------
            report(stage, "写盘…", -1);
            if (!encoderDone) {
                encoder.signalEndOfInputStream();
                long deadline = System.currentTimeMillis() + 30000L;
                while (!encoderDone) {
                    if (cancelled) throw new Exception("已取消");
                    if (drainEncoder()) {
                        encoderDone = true;
                        break;
                    }
                    if (System.currentTimeMillis() > deadline) {
                        throw new Exception("编码器迟迟不出结尾帧，导出超时");
                    }
                }
            }

            if (!muxerStarted || lastVideoOutUs < 0) throw new Exception("没有可播放的画面");
            if (mixed != null) {
                report(stage, "混合音频…", 0);
                mixed.run(stage);
            } else if (audio != null) {
                report(stage, "拼接原声…", 0);
                audio.run(segs, offsets, stage, totalUs);
            }
            done = true;
            Diag.log(TAG, "导出完成：" + dst.getName() + " 帧数=" + frames
                    + " 尺寸=" + outW + "x" + outH + " 码率=" + bitrate);
        } finally {
            // ---------- 收尾：无论成败都要把编解码器 / EGL / 线程放掉 ----------
            if (mixed != null) {
                try { mixed.release(); } catch (Throwable ignored) { }
                mixed = null;
            }
            if (audio != null) {
                try { audio.release(); } catch (Throwable ignored) { }
            }
            try { if (decoder != null) { try { decoder.stop(); } catch (Throwable ignored) { } decoder.release(); } } catch (Throwable ignored) { }
            try { if (encoder != null) { try { encoder.stop(); } catch (Throwable ignored) { } encoder.release(); } } catch (Throwable ignored) { }
            boolean muxerStopFailed = false;
            try {
                if (muxer != null) {
                    if (muxerStarted) {
                        try {
                            muxer.stop();
                        } catch (Throwable t) {
                            // 一帧都没写进去时 stop() 会失败，这种文件是坏的，不能当成功交出去
                            muxerStopFailed = true;
                            Diag.log(TAG, "封装收尾失败：" + t);
                        }
                    }
                    muxer.release();
                }
            } catch (Throwable ignored) { }
            try { if (decSurface != null) decSurface.release(); } catch (Throwable ignored) { }
            try { if (surfaceTexture != null) surfaceTexture.release(); } catch (Throwable ignored) { }
            try { if (encSurface != null) encSurface.release(); } catch (Throwable ignored) { }
            try { if (frameThread != null) frameThread.quit(); } catch (Throwable ignored) { }
            try {
                // GL 资源要在上下文仍然 current 的时候删；不要 eglTerminate
                if (dpy != EGL14.EGL_NO_DISPLAY && ctx != EGL14.EGL_NO_CONTEXT) {
                    for (int i = 0; i < openedLayers.size(); i++) {
                        try { openedLayers.get(i).close(); } catch (Throwable ignored) { }
                    }
                    openedLayers.clear();
                    if (still != null) {
                        try { still.close(); } catch (Throwable ignored) { }
                        still = null;
                    }
                    if (comp != null) comp.release();
                    if (oesTex != 0) {
                        int[] ids = new int[]{oesTex, lutTex};
                        GLES30.glDeleteTextures(2, ids, 0);
                    }
                    EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT);
                    if (eglSurf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, eglSurf);
                    EGL14.eglDestroyContext(dpy, ctx);
                }
            } catch (Throwable ignored) { }
            try { exV.release(); } catch (Throwable ignored) { }
            decoder = null;
            encoder = null;
            muxer = null;
            if (created && (!done || muxerStopFailed)) {
                try { if (dst.exists()) dst.delete(); } catch (Throwable ignored) { }
            }
            if (done && muxerStopFailed) {
                throw new Exception("封装收尾失败，输出文件不完整");
            }
        }
        try { verifyOutput(dst, expectedUs, mustHaveAudio); }
        catch (Exception failed) { dst.delete(); throw failed; }
    }

    static boolean hasAudio(File source) {
        MediaExtractor probe = new MediaExtractor();
        try {
            probe.setDataSource(source.getAbsolutePath());
            for(int i=0;i<probe.getTrackCount();i++) {
                String mime=probe.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if(mime!=null && mime.startsWith("audio/")) return true;
            }
        } catch(Exception ignored) { }
        finally { probe.release(); }
        return false;
    }

    static void verifyOutput(File file, long expected, boolean sound) throws Exception {
        MediaExtractor probe=new MediaExtractor();
        try {
            probe.setDataSource(file.getAbsolutePath());
            boolean video=false,audio=false;
            for(int i=0;i<probe.getTrackCount();i++) {
                MediaFormat fmt=probe.getTrackFormat(i);
                String mime=fmt.getString(MediaFormat.KEY_MIME);
                if(mime==null) continue;
                long duration=longOf(fmt,MediaFormat.KEY_DURATION,0L);
                if(mime.startsWith("video/")) {
                    video = duration>0 && Math.abs(duration-expected) <= Math.max(250000L,expected/1000L);
                } else if(mime.startsWith("audio/")) audio = duration>0 && Math.abs(duration-expected)<=Math.max(350000L,expected/500L);
            }
            if (!video) throw new Exception("视频轨或时长异常，未发布成片");
            if (sound && !audio) throw new Exception("原声缺失或时长不符，未发布成片");
        } finally { probe.release(); }
    }

    /**
     * 把编码器里已经出来的样点写进封装。返回 true 表示已经拿到结尾帧。
     * 时间戳兜底成单调递增：重复 / 回退会让 writeSampleData 直接失败。
     */
    private boolean drainEncoder() throws Exception {
        while (true) {
            int e = encoder.dequeueOutputBuffer(einfo, 0L);
            if (e == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
            if (e == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxerStarted) throw new Exception("编码器格式变化了两次");
                try {
                    videoMuxTrack = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                } catch (Throwable t) {
                    throw new Exception("封装启动失败：" + t);
                }
                muxerStarted = true;
                continue;
            }
            if (e >= 0) {
                ByteBuffer ob = encoder.getOutputBuffer(e);
                boolean cfg = (einfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (ob != null && einfo.size > 0 && !cfg) {
                    if (!muxerStarted) {
                        // 正常不会发生（格式变化一定先到），保险起见先丢这一帧
                        Diag.log(TAG, "封装还没开始就来了视频样点，丢弃");
                    } else {
                        long p = einfo.presentationTimeUs;
                        if (p < 0L) p = 0L;
                        if (p <= lastVideoOutUs) {
                            Diag.log(TAG, "编码器给了回退的时间戳 " + p + "，改成 " + (lastVideoOutUs + 1L));
                            p = lastVideoOutUs + 1L;
                        }
                        lastVideoOutUs = p;
                        einfo.presentationTimeUs = p;
                        ob.position(einfo.offset);
                        ob.limit(einfo.offset + einfo.size);
                        muxer.writeSampleData(videoMuxTrack, ob, einfo);
                    }
                }
                encoder.releaseOutputBuffer(e, false);
                if ((einfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true;
            }
        }
    }

    // ---------------- 音频 ----------------

    /**
     * 音频拼接：按段顺序把 [startUs, endUs) 范围内的样点搬进封装，
     * 时间戳 =（样点时间 − 该段起点）+ 前面各段累计时长。
     * 源是 AAC 就直接透传；否则解码后转码成 AAC-LC。
     */
    private final class AudioPump {
        private final MediaExtractor ex;
        private final MediaFormat srcFormat;
        private final String mime;
        private final MediaMuxer mux;
        private final Scratch scratch = new Scratch(1024 * 1024);
        private final MediaCodec.BufferInfo dinfo = new MediaCodec.BufferInfo();
        private final MediaCodec.BufferInfo ainfo = new MediaCodec.BufferInfo();
        private MediaCodec dec;
        private MediaCodec enc;
        private boolean passthrough;
        private boolean ready;
        private int muxTrack = -1;
        private long lastOutUs = -1L;
        private boolean encDone;
        private long firstInPts = Long.MIN_VALUE;
        private long firstOutPts = Long.MIN_VALUE;
        private long ptsDelta;
        private boolean ptsDeltaKnown;

        AudioPump(MediaExtractor ex, MediaFormat srcFormat, MediaMuxer mux) {
            this.ex = ex;
            this.srcFormat = srcFormat;
            this.mux = mux;
            String m = null;
            try { m = srcFormat.getString(MediaFormat.KEY_MIME); } catch (Throwable ignored) { }
            this.mime = m;
        }

        private int outSampleRate = 44100, outChannels = 2;

        /**
         * 定方案并把音频轨加进封装（必须在封装启动前完成）。
         * forceTranscode=true（主轨时间线有空隙）：AAC 透传无法凭空补静音，强制走解码 → 补零 PCM → 转码。
         */
        boolean prepare(boolean forceTranscode) {
            if (!forceTranscode && "audio/mp4a-latm".equals(mime)) {
                try {
                    muxTrack = mux.addTrack(srcFormat);
                    passthrough = true;
                    ready = true;
                    return true;
                } catch (Throwable t) {
                    Diag.log(TAG, "音频透传轨加不进去，改成转码：" + t);
                }
            } else if (forceTranscode) {
                Diag.log(TAG, "主轨时间线有空隙，原声改成解码后补静音再转码");
            } else {
                Diag.log(TAG, "音频编码 " + mime + " 不支持透传，改成转码");
            }
            try {
                int sr = intOf(srcFormat, MediaFormat.KEY_SAMPLE_RATE, 44100);
                int ch = intOf(srcFormat, MediaFormat.KEY_CHANNEL_COUNT, 2);
                if (sr <= 0) sr = 44100;
                if (ch <= 0) ch = 2;
                outSampleRate = sr;
                outChannels = ch;
                dec = MediaCodec.createDecoderByType(mime);
                dec.configure(srcFormat, null, null, 0);
                dec.start();
                enc = MediaCodec.createEncoderByType("audio/mp4a-latm");
                MediaFormat ef = MediaFormat.createAudioFormat("audio/mp4a-latm", sr, ch);
                ef.setInteger(MediaFormat.KEY_BIT_RATE, ch > 2 ? 192000 : 128000);
                ef.setInteger(MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                enc.start();
                // 音频轨格式自己拼：编码器的 csd 要等第一帧输出才有，而封装必须在启动前就拿到轨
                MediaFormat mf = MediaFormat.createAudioFormat("audio/mp4a-latm", sr, ch);
                mf.setByteBuffer("csd-0", ByteBuffer.wrap(aacSpecificConfig(sr, ch)));
                muxTrack = mux.addTrack(mf);
                passthrough = false;
                ready = true;
                return true;
            } catch (Throwable t) {
                Diag.log(TAG, "无法保留原声，停止导出：" + t);
                ready = false;
                return false;
            }
        }

        void run(List<Segment> segs, long[] offsets, Stage stage, long totalUs) throws Exception {
            if (!ready) return;
            for (int i = 0; i < segs.size(); i++) {
                if (cancelled) throw new Exception("已取消");
                Segment seg = segs.get(i);
                long offset = offsets[i];
                long prevEnd = 0L;
                if (i > 0) {
                    Segment ps = segs.get(i - 1);
                    prevEnd = offsets[i - 1] + (ps.endUs - ps.startUs);
                }
                if (passthrough) {
                    pumpPassthrough(seg, offset, stage, totalUs);
                } else {
                    // 主轨空隙（首段之前 / 段间）：按绝对时间线补静音 PCM，保持音轨连续、总长 = 视频总长
                    if (offset > prevEnd) pumpSilence(prevEnd, offset - prevEnd, stage, totalUs);
                    pumpTranscode(seg, offset, stage, totalUs);
                }
            }
            if (!passthrough) finishEncoder();
            if(lastOutUs<0)throw new Exception("没有写入任何原声音频样点");
        }

        /** 补静音：按输出采样率生成零 PCM 块（带正确 PTS）喂给 AAC 编码器。 */
        private void pumpSilence(long startUs, long durUs, Stage stage, long totalUs) throws Exception {
            if (durUs <= 0L) return;
            long frames = Math.round(durUs * (double) outSampleRate / 1000000.0);
            long done = 0L;
            while (done < frames) {
                if (cancelled) throw new Exception("已取消");
                int n = (int) Math.min(1024L, frames - done);
                byte[] zero = new byte[n * outChannels * 2];
                long pts = startUs + Math.round(done * 1000000.0 / (double) outSampleRate);
                feedEncoder(zero, pts);
                drainEncoderOut(stage, totalUs);
                done += n;
                reportAudio(stage, pts, totalUs);
            }
        }

        /** 透传：直接搬压缩样点。 */
        private void pumpPassthrough(Segment seg, long offset, Stage stage, long totalUs)
                throws Exception {
            ex.seekTo(seg.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            while (true) {
                if (cancelled) throw new Exception("已取消");
                int size = scratch.read(ex);
                if (size < 0) break;
                long t = ex.getSampleTime();
                int flags = ex.getSampleFlags();
                ex.advance();
                // 音轨起点晚于片段起点时会先读到段前的样点：丢掉
                if (t < seg.startUs) continue;
                if (t >= seg.endUs) break;
                long mapped = offset + (t - seg.startUs);
                if (mapped < 0L) mapped = 0L;
                // 乱序 / 重复的样点不写，宁可留一个空洞也不能让封装失败
                if (mapped <= lastOutUs) continue;
                int kf = (flags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                ByteBuffer bb = scratch.buffer();
                bb.position(0);
                bb.limit(size);
                ainfo.set(0, size, mapped, kf);
                if (muxerStarted) {
                    mux.writeSampleData(muxTrack, bb, ainfo);
                } else {
                    Diag.log(TAG, "封装还没启动，跳过一个音频样点");
                }
                lastOutUs = mapped;
                reportAudio(stage, mapped, totalUs);
            }
        }

        /** 转码：解码成 PCM 再编成 AAC。 */
        private void pumpTranscode(Segment seg, long offset, Stage stage, long totalUs)
                throws Exception {
            dec.flush();
            ex.seekTo(seg.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            boolean inDone = false;
            boolean decDone = false;
            long lastProgress=android.os.SystemClock.uptimeMillis();
            while (!decDone) {
                if(android.os.SystemClock.uptimeMillis()-lastProgress>8000)throw new Exception("音频解码超时，未发布不完整声音");
                if (cancelled) throw new Exception("已取消");
                if (!inDone) {
                    int in = dec.dequeueInputBuffer(0);
                    if (in >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(in);
                        int size = scratch.read(ex);
                        if (size < 0) {
                            dec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            long t = ex.getSampleTime();
                            int flags = ex.getSampleFlags();
                            if (t >= seg.endUs) {
                                dec.queueInputBuffer(in, 0, 0, 0,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inDone = true;
                            } else if (ib != null) {
                                ByteBuffer sb = scratch.buffer();
                                if (ib.remaining() < size) {
                                    throw new Exception("设备音频解码缓存不足，未保存静音成片");
                                } else {
                                    ib.clear();
                                    sb.position(0);
                                    sb.limit(size);
                                    ib.put(sb);
                                    int kf = (flags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                            ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                                    dec.queueInputBuffer(in, 0, size, Math.max(0L, t), kf);
                                }
                            }
                            ex.advance();
                        }
                    }
                }

                int out = dec.dequeueOutputBuffer(dinfo, DECODE_TIMEOUT_US);
                if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    // 没数据
                } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // PCM 格式变化不影响搬运
                } else if (out >= 0) {
                    lastProgress=android.os.SystemClock.uptimeMillis();
                    boolean eos = (dinfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (eos) {
                        dec.releaseOutputBuffer(out, false);
                        decDone = true;
                    } else {
                        long t = dinfo.presentationTimeUs;
                        if (t >= seg.startUs && t < seg.endUs) {
                            ByteBuffer ob = dec.getOutputBuffer(out);
                            if (ob != null && dinfo.size > 0) {
                                byte[] pcm = new byte[dinfo.size];
                                ob.position(dinfo.offset);
                                ob.limit(dinfo.offset + dinfo.size);
                                ob.get(pcm);
                                feedEncoder(pcm, offset + (t - seg.startUs));
                            }
                        }
                        dec.releaseOutputBuffer(out, false);
                    }
                }
                drainEncoderOut(stage, totalUs);
            }
        }

        /** 把一段 PCM 喂给 AAC 编码器；拿不到输入缓冲就先把编码器输出排掉再试。 */
        private void feedEncoder(byte[] pcm, long pts) throws Exception {
            long deadline = System.currentTimeMillis() + 5000L;
            while (true) {
                if (cancelled) throw new Exception("已取消");
                int in = enc.dequeueInputBuffer(0);
                if (in >= 0) {
                    ByteBuffer ib = enc.getInputBuffer(in);
                    if (ib == null) throw new Exception("无法取得 AAC 编码缓冲");
                    if (ib.remaining() < pcm.length) {
                        throw new Exception("AAC 输入缓冲不足，未保存不完整的原声");
                    }
                    ib.clear();
                    ib.put(pcm);
                    if (firstInPts == Long.MIN_VALUE) firstInPts = pts;
                    enc.queueInputBuffer(in, 0, pcm.length, Math.max(0L, pts), 0);
                    return;
                }
                drainEncoderOut(null, 0L);
                if (System.currentTimeMillis() > deadline) {
                    throw new Exception("音频编码器超时，未发布成片");
                }
                try {
                    Thread.sleep(2L);
                } catch (InterruptedException ie) {
                    throw new Exception("已取消");
                }
            }
        }

        /** 排 AAC 编码器输出并写进封装。 */
        private void drainEncoderOut(Stage stage, long totalUs) throws Exception {
            while (true) {
                int e = enc.dequeueOutputBuffer(ainfo, 0L);
                if (e == MediaCodec.INFO_TRY_AGAIN_LATER) return;
                if (e == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                if (e >= 0) {
                    boolean cfg = (ainfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    boolean eos = (ainfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    ByteBuffer ob = enc.getOutputBuffer(e);
                    if (ob != null && ainfo.size > 0 && !cfg) {
                        long p = ainfo.presentationTimeUs;
                        if (firstOutPts == Long.MIN_VALUE) {
                            firstOutPts = p;
                            if (firstInPts != Long.MIN_VALUE) {
                                // 编码器可能整体平移时间戳（编码延迟），按第一帧的差值拉回来
                                ptsDelta = firstInPts - firstOutPts;
                                ptsDeltaKnown = true;
                            }
                        }
                        long mapped = p + (ptsDeltaKnown ? ptsDelta : 0L);
                        if (mapped < 0L) mapped = 0L;
                        if (mapped <= lastOutUs) mapped = lastOutUs + 1L;
                        ainfo.presentationTimeUs = mapped;
                        ainfo.flags = MediaCodec.BUFFER_FLAG_KEY_FRAME;
                        ob.position(ainfo.offset);
                        ob.limit(ainfo.offset + ainfo.size);
                        if (muxerStarted) {
                            mux.writeSampleData(muxTrack, ob, ainfo);
                        } else {
                            Diag.log(TAG, "封装还没启动，跳过一个音频样点");
                        }
                        lastOutUs = mapped;
                        reportAudio(stage, mapped, totalUs);
                    }
                    enc.releaseOutputBuffer(e, false);
                    if (eos) {
                        encDone = true;
                        return;
                    }
                }
            }
        }

        private void finishEncoder() throws Exception {
            if (enc == null || encDone) return;
            try {
                int in = enc.dequeueInputBuffer(5000);
                if (in >= 0) {
                    enc.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
            } catch (Throwable t) {
                Diag.log(TAG, "音频编码器收尾失败：" + t);
            }
            long deadline = System.currentTimeMillis() + 5000L;
            while (!encDone && System.currentTimeMillis() < deadline) {
                if (cancelled) throw new Exception("已取消");
                drainEncoderOut(null, 0L);
            }
            if (!encDone) throw new Exception("原声编码结尾未写入，未发布成片");
        }

        private void reportAudio(Stage stage, long mappedUs, long totalUs) {
            if (stage == null) return;
            report(stage, "合成…", pctOf(mappedUs, totalUs));
        }

        void release() {
            try { if (dec != null) { try { dec.stop(); } catch (Throwable ignored) { } dec.release(); } } catch (Throwable ignored) { }
            try { if (enc != null) { try { enc.stop(); } catch (Throwable ignored) { } enc.release(); } } catch (Throwable ignored) { }
            try { if (ex != null) ex.release(); } catch (Throwable ignored) { }
        }
    }

    /** AAC-LC 的 AudioSpecificConfig（两字节），给封装当 csd-0 用。 */
    static byte[] aacSpecificConfig(int sampleRate, int channels) {
        int[] rates = new int[]{
                96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
        };
        int freqIndex = 4;
        for (int i = 0; i < rates.length; i++) {
            if (rates[i] == sampleRate) {
                freqIndex = i;
                break;
            }
        }
        int objectType = 2;   // AAC-LC
        int chanCfg = Math.max(1, Math.min(7, channels));
        byte[] asc = new byte[2];
        asc[0] = (byte) ((objectType << 3) | (freqIndex >> 1));
        asc[1] = (byte) (((freqIndex & 1) << 7) | (chanCfg << 3));
        return asc;
    }

    // ---------------- 读样点 ----------------

    /**
     * 读样点缓冲。{@code readSampleData} 返回 -1 有两种可能：真没样点了，或者缓冲放不下当前样点。
     * 放不下时必须扩容重读，绝不能当成结尾——那会把后面的视频静默截断。
     */
    static final class Scratch {
        private ByteBuffer buf;

        Scratch(int initial) {
            buf = ByteBuffer.allocate(Math.max(64 * 1024, initial));
        }

        ByteBuffer buffer() {
            return buf;
        }

        int read(MediaExtractor ex) throws Exception {
            buf.clear();
            int size = ex.readSampleData(buf, 0);
            while (size < 0) {
                long need = ex.getSampleSize();
                if (need <= 0L || need <= buf.capacity()) {
                    // 没有样点了（缓冲够大却还读不出就是读失败），按结尾处理
                    if (need > 0L) {
                        Diag.log(TAG, "样点 " + need + " 字节读不出来（缓冲 "
                                + buf.capacity() + "），按结尾处理");
                    }
                    break;
                }
                if (need > MAX_SAMPLE_BYTES) {
                    throw new Exception("单帧数据太大（" + need + " 字节），超出处理上限");
                }
                buf = ByteBuffer.allocate((int) need + 4096);
                buf.clear();
                size = ex.readSampleData(buf, 0);
            }
            return size;
        }
    }

    // ---------------- GL 资源 ----------------

    static int buildProgram(String vs, String fs) throws Exception {
        int v = compile(GLES30.GL_VERTEX_SHADER, vs);
        int f = compile(GLES30.GL_FRAGMENT_SHADER, fs);
        int p = GLES30.glCreateProgram();
        GLES30.glAttachShader(p, v);
        GLES30.glAttachShader(p, f);
        GLES30.glLinkProgram(p);
        int[] ok = new int[1];
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0);
        GLES30.glDeleteShader(v);
        GLES30.glDeleteShader(f);
        if (ok[0] == 0) {
            String log = GLES30.glGetProgramInfoLog(p);
            GLES30.glDeleteProgram(p);
            throw new Exception("着色器链接失败：" + log);
        }
        return p;
    }

    private static int compile(int type, String src) throws Exception {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, src);
        GLES30.glCompileShader(s);
        int[] ok = new int[1];
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES30.glGetShaderInfoLog(s);
            GLES30.glDeleteShader(s);
            throw new Exception("着色器编译失败：" + log);
        }
        return s;
    }

    /** LUT 在纹理里的边长：3D 用原边长（超上限就重采样），1D 展开成小网格。 */
    static int lutTextureSize(EditorPage.LutData lut) {
        if (lut.is1D) return FLAT_TO_3D_SIZE;
        return Math.max(2, Math.min(MAX_LUT_SIZE, lut.size));
    }

    /**
     * 把 LUT 装进 3D 纹理（RGBA8）。纹理坐标顺序是 x=R、y=G、z=B，
     * 和 {@link EditorPage.LutData} 的 {@code (r + g·n + b·n²)} 排法一致。
     */
    static int buildLutTexture(EditorPage.LutData lut) {
        int n = lutTextureSize(lut);
        byte[] px = new byte[n * n * n * 4];
        int i = 0;
        for (int b = 0; b < n; b++) {
            for (int g = 0; g < n; g++) {
                for (int r = 0; r < n; r++) {
                    float rr, gg, bb;
                    if (!lut.is1D && lut.size == n) {
                        int src = ((b * n + g) * n + r) * 3;
                        rr = lut.data[src];
                        gg = lut.data[src + 1];
                        bb = lut.data[src + 2];
                    } else {
                        // 1D 曲线，或边长超上限需要重采样：直接按坐标问 LUT
                        float[] v = lut.map(r / (n - 1f), g / (n - 1f), b / (n - 1f));
                        rr = v[0];
                        gg = v[1];
                        bb = v[2];
                    }
                    px[i++] = toByte(rr);
                    px[i++] = toByte(gg);
                    px[i++] = toByte(bb);
                    px[i++] = (byte) 0xFF;
                }
            }
        }
        ByteBuffer bb = ByteBuffer.allocateDirect(px.length).order(ByteOrder.nativeOrder());
        bb.put(px);
        bb.position(0);
        int[] ids = new int[1];
        GLES30.glGenTextures(1, ids, 0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, ids[0]);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, n, n, n, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bb);
        return ids[0];
    }

    private static byte toByte(float v) {
        if (Float.isNaN(v) || v <= 0f) return 0;
        if (v >= 1f) return (byte) 0xFF;
        return (byte) Math.round(v * 255f);
    }

    static FloatBuffer directFloats(float[] src) {
        ByteBuffer bb = ByteBuffer.allocateDirect(src.length * 4).order(ByteOrder.nativeOrder());
        FloatBuffer fb = bb.asFloatBuffer();
        fb.put(src);
        fb.position(0);
        return fb;
    }

    // ---------------- 杂项 ----------------

    /** 等主轨 SurfaceTexture 收到新帧（回调线程会 notify，分片等待以响应取消）。 */
    private boolean awaitFrame() throws InterruptedException {
        return mainGate != null && mainGate.await();
    }

    /** 进度节流：同一百分比不重复刷，阶段文案变化才立刻报。 */
    private void report(Stage stage, String text, int pct) {
        if (stage == null) return;
        long now = System.currentTimeMillis();
        if (pct == lastStagePct && now - lastStageMs < 400L) return;
        lastStageMs = now;
        lastStagePct = pct;
        stage.onStage(text, pct);
    }

    /** 已处理时长 / 保留总时长；总时长未知时返回 -1。 */
    static int pctOf(long processedUs, long totalUs) {
        if (totalUs <= 0L) return -1;
        long p = processedUs * 100L / totalUs;
        if (p < 0L) p = 0L;
        if (p > 100L) p = 100L;
        return (int) p;
    }

    private static int clampParam(int v) {
        if (v < -100) return -100;
        if (v > 100) return 100;
        return v;
    }

    static int intOf(MediaFormat f, String key, int def) {
        try {
            if (f.containsKey(key)) return f.getInteger(key);
        } catch (Throwable ignored) { }
        return def;
    }

    private static long longOf(MediaFormat f, String key, long def) {
        try {
            if (f.containsKey(key)) return f.getLong(key);
        } catch (Throwable ignored) { }
        return def;
    }

    private static float floatOf(MediaFormat f, String key, float def) {
        try {
            if (f.containsKey(key)) return f.getFloat(key);
        } catch (Throwable ignored) { }
        try {
            if (f.containsKey(key)) return f.getInteger(key);
        } catch (Throwable ignored) { }
        return def;
    }

    /** 把原片的色彩标准 / 范围 / 传递特性抄给编码器，没写时按分辨率给一个通用默认。 */
    private static void copyColorInfo(MediaFormat from, MediaFormat to, int w, int h) {
        try {
            int std = intOf(from, MediaFormat.KEY_COLOR_STANDARD, -1);
            if (std < 0) {
                std = (w >= 1280 || h >= 720)
                        ? MediaFormat.COLOR_STANDARD_BT709
                        : MediaFormat.COLOR_STANDARD_BT601_NTSC;
            }
            to.setInteger(MediaFormat.KEY_COLOR_STANDARD, std);
            to.setInteger(MediaFormat.KEY_COLOR_RANGE,
                    intOf(from, MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED));
            int tr = intOf(from, MediaFormat.KEY_COLOR_TRANSFER, -1);
            if (tr >= 0) to.setInteger(MediaFormat.KEY_COLOR_TRANSFER, tr);
        } catch (Throwable ignored) {
            // 个别机型不认这些键：外层会在 configure 失败时去掉重试
        }
    }

    /** 精简版视频格式（只留解码必需的信息），原格式 configure 失败时兜底用。 */
    private static MediaFormat plainVideoFormat(MediaFormat src, String mime, int w, int h) {
        MediaFormat f = MediaFormat.createVideoFormat(mime, w, h);
        String[] keys = new String[]{"csd-0", "csd-1", "csd-2"};
        for (String k : keys) {
            try {
                if (src.containsKey(k)) f.setByteBuffer(k, src.getByteBuffer(k));
            } catch (Throwable ignored) { }
        }
        try {
            int fr = src.getInteger(MediaFormat.KEY_FRAME_RATE);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fr);
        } catch (Throwable ignored) { }
        return f;
    }
}
