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

        Segment(long startUs, long endUs) {
            this.startUs = startUs;
            this.endUs = endUs;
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
        /** 是否保留原声。 */
        boolean withAudio = true;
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

    private static final String VERTEX =
            "#version 300 es\n"
            + "in vec2 aPos;\n"
            + "in vec2 aTex;\n"
            + "uniform mat4 uTexMatrix;\n"
            + "out vec2 vTex;\n"
            + "void main() {\n"
            + "    vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;\n"
            + "    gl_Position = vec4(aPos, 0.0, 1.0);\n"
            + "}\n";

    /** 调色主体：与 {@link VideoGrade#grade} 的 ①~⑤ 步逐项对应，中间不做额外 clamp。 */
    private static final String GRADE_BODY =
            "    vec3 c = clamp(texture(uOes, vTex).rgb, 0.0, 1.0);\n"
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
            + "    v = clamp(v, 0.0, 1.0);\n";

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

    /** 只调色、不套 LUT。 */
    private static final String FRAGMENT_PLAIN =
            FRAGMENT_HEAD
            + BAYER_FN
            + "void main() {\n"
            + GRADE_BODY
            + "    vec3 r = v + bayer4(gl_FragCoord.xy);\n"
            + "    oColor = vec4(clamp(r, 0.0, 1.0), 1.0);\n"
            + "}\n";

    /** 调色之后套 3D LUT（三线性），再按强度与调色结果混合。 */
    private static final String FRAGMENT_LUT =
            FRAGMENT_HEAD
            + "precision highp sampler3D;\n"
            + "uniform sampler3D uLut;\n"
            + "uniform float uStrength;\n"
            + "uniform float uLutSize;\n"
            + BAYER_FN
            + "void main() {\n"
            + GRADE_BODY
            + "    vec3 coord = (v * (uLutSize - 1.0) + 0.5) / uLutSize;\n"
            + "    vec3 l = texture(uLut, coord).rgb;\n"
            + "    vec3 r = mix(v, l, uStrength) + bayer4(gl_FragCoord.xy);\n"
            + "    oColor = vec4(clamp(r, 0.0, 1.0), 1.0);\n"
            + "}\n";

    private volatile boolean cancelled;

    /** SurfaceTexture 收到新帧的标志（由回调线程写、导出线程读）。 */
    private boolean frameReady;
    private final Object frameLock = new Object();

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
        synchronized (frameLock) { frameReady = false; }

        try {
            if (dst.exists()) { try { dst.delete(); } catch (Throwable ignored) { } }
        } catch (Throwable ignored) { }

        float strength = opt.lutStrength;
        if (Float.isNaN(strength)) strength = 0f;
        if (strength < 0f) strength = 0f;
        if (strength > 1f) strength = 1f;
        EditorPage.LutData lut = opt.lut;
        if (lut != null && (lut.data == null || lut.size < 2)) {
            Diag.log(TAG, "LUT 数据不可用，按不套 LUT 处理");
            lut = null;
        }
        final boolean useLut = lut != null && strength > 0f;
        VideoGrade.Params grade = opt.grade != null ? opt.grade : new VideoGrade.Params();

        MediaExtractor exV = new MediaExtractor();
        AudioPump audio = null;
        SurfaceTexture surfaceTexture = null;
        Surface decSurface = null;
        Surface encSurface = null;
        HandlerThread frameThread = null;
        EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
        EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        EGLSurface eglSurf = EGL14.EGL_NO_SURFACE;
        int oesTex = 0;
        int lutTex = 0;
        int program = 0;
        boolean done = false;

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
            for (int i = 0; i < segs.size(); i++) {
                for (int j = i + 1; j < segs.size(); j++) {
                    Segment a = segs.get(i);
                    Segment b = segs.get(j);
                    if (a.startUs < b.endUs && b.startUs < a.endUs) {
                        throw new Exception("第 " + (i + 1) + " 段与第 " + (j + 1) + " 段重叠");
                    }
                }
            }
            // 每段在输出时间轴上的起点 = 前面各段长度之和
            long[] offsets = new long[segs.size()];
            long totalUs = 0L;
            for (int i = 0; i < segs.size(); i++) {
                offsets[i] = totalUs;
                totalUs += segs.get(i).endUs - segs.get(i).startUs;
            }

            // ---------- 输出尺寸 ----------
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
            long srcBitrate = longOf(vf, MediaFormat.KEY_BIT_RATE, 0L);
            long bitrate;
            if (srcBitrate > 0L && outW == srcW && outH == srcH) {
                bitrate = srcBitrate;
            } else {
                bitrate = (long) (outW * (long) outH * fps * 0.12f);
            }
            if (bitrate < 1500000L) bitrate = 1500000L;
            if (bitrate > 80000000L) bitrate = 80000000L;

            report(stage, "准备…", -1);

            // ---------- 编码器 ----------
            MediaFormat ef = MediaFormat.createVideoFormat("video/avc", outW, outH);
            ef.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            ef.setInteger(MediaFormat.KEY_BIT_RATE, (int) Math.min(bitrate, Integer.MAX_VALUE));
            ef.setInteger(MediaFormat.KEY_FRAME_RATE, Math.max(1, Math.round(fps)));
            ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            copyColorInfo(vf, ef, outW, outH);
            try {
                encoder = MediaCodec.createEncoderByType("video/avc");
                try {
                    encoder.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                } catch (Throwable t) {
                    // 个别编码器不认色彩标准这几个键：去掉再配一次
                    MediaFormat plain = MediaFormat.createVideoFormat("video/avc", outW, outH);
                    plain.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                    plain.setInteger(MediaFormat.KEY_BIT_RATE, (int) Math.min(bitrate, Integer.MAX_VALUE));
                    plain.setInteger(MediaFormat.KEY_FRAME_RATE, Math.max(1, Math.round(fps)));
                    plain.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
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

            program = buildProgram(VERTEX, useLut ? FRAGMENT_LUT : FRAGMENT_PLAIN);
            int aPos = GLES30.glGetAttribLocation(program, "aPos");
            int aTex = GLES30.glGetAttribLocation(program, "aTex");
            int uTexMatrix = GLES30.glGetUniformLocation(program, "uTexMatrix");
            int uOes = GLES30.glGetUniformLocation(program, "uOes");
            int uGain = GLES30.glGetUniformLocation(program, "uGain");
            int uWbR = GLES30.glGetUniformLocation(program, "uWbR");
            int uWbB = GLES30.glGetUniformLocation(program, "uWbB");
            int uWbG = GLES30.glGetUniformLocation(program, "uWbG");
            int uContrast = GLES30.glGetUniformLocation(program, "uContrast");
            int uShadows = GLES30.glGetUniformLocation(program, "uShadows");
            int uHighlights = GLES30.glGetUniformLocation(program, "uHighlights");
            int uSaturation = GLES30.glGetUniformLocation(program, "uSaturation");
            int uLut = -1;
            int uStrength = -1;
            int uLutSize = -1;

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

            int lutSize = 2;
            if (useLut) {
                lutTex = buildLutTexture(lut);
                lutSize = lutTextureSize(lut);
                uLut = GLES30.glGetUniformLocation(program, "uLut");
                uStrength = GLES30.glGetUniformLocation(program, "uStrength");
                uLutSize = GLES30.glGetUniformLocation(program, "uLutSize");
            }

            // 调色系数在这里算好交给着色器，系数与 VideoGrade 的常量一一对应
            GLES30.glUseProgram(program);
            GLES30.glUniform1i(uOes, 0);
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
            if (useLut) {
                GLES30.glUniform1i(uLut, 1);
                GLES30.glUniform1f(uStrength, strength);
                GLES30.glUniform1f(uLutSize, lutSize);
            }

            surfaceTexture = new SurfaceTexture(oesTex);
            frameThread = new HandlerThread("vedit-frame");
            frameThread.start();
            Handler frameHandler = new Handler(frameThread.getLooper());
            surfaceTexture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                @Override public void onFrameAvailable(SurfaceTexture st) {
                    synchronized (frameLock) {
                        frameReady = true;
                        frameLock.notifyAll();
                    }
                }
            }, frameHandler);
            decSurface = new Surface(surfaceTexture);

            // ---------- 解码器 ----------
            report(stage, "准备解码器…", -1);
            try {
                decoder = MediaCodec.createDecoderByType(mime);
                try {
                    decoder.configure(vf, decSurface, null, 0);
                } catch (Throwable t) {
                    // 原格式里带着旋转 / 色彩等附加键，个别解码器不认：换成精简格式再试
                    decoder.configure(plainVideoFormat(vf, mime, srcW, srcH), decSurface, null, 0);
                }
                decoder.start();
            } catch (Throwable t) {
                throw new Exception("这台设备解不了这种视频（" + mime + " "
                        + srcW + "x" + srcH + "）：" + t);
            }

            // ---------- 封装 ----------
            muxer = new MediaMuxer(dst.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            // 旋转只在这里处理一次：写进封装，GL 里不再转
            try { muxer.setOrientationHint(rotation); } catch (Throwable ignored) { }

            // 音频轨必须在封装启动前加好，所以这里先定方案（透传 / 转码）
            if (opt.withAudio && aTrack >= 0) {
                try {
                    MediaExtractor exA = new MediaExtractor();
                    exA.setDataSource(src.getAbsolutePath());
                    exA.selectTrack(aTrack);
                    audio = new AudioPump(exA, exA.getTrackFormat(aTrack), muxer);
                    if (!audio.prepare()) {
                        audio.release();
                        audio = null;
                    }
                } catch (Throwable t) {
                    Diag.log(TAG, "音频准备失败，只导出画面：" + t);
                    audio = null;
                }
            } else if (!opt.withAudio) {
                Diag.log(TAG, "按参数不保留原声");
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

            // ---------- 逐段转码 ----------
            for (int si = 0; si < segs.size() && !encoderDone; si++) {
                Segment seg = segs.get(si);
                long segLen = seg.endUs - seg.startUs;
                long offset = offsets[si];
                String segText = "转码片段 " + (si + 1) + "/" + segs.size() + "…";
                report(stage, segText, pctOf(offset, totalUs));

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
                synchronized (frameLock) { frameReady = false; }
                exV.seekTo(seg.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

                boolean inputDone = false;
                boolean decoderDone = false;
                // 喂过段末的样点、也拿到过段末之后的输出帧，才可以停手：
                // 有 B 帧时，显示时间在段内的帧会依赖显示时间在段外的参考帧，不能一见段末就停。
                boolean sawInBeyond = false;
                boolean sawOutBeyond = false;
                boolean feedStop = false;
                int segFrames = 0;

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
                            // ★ 输出到 Surface 时 BufferInfo.size 常常是 0，不能用 size 判断有没有画面
                            decoder.releaseOutputBuffer(out, true);
                            if (!awaitFrame()) {
                                throw new Exception(cancelled
                                        ? "已取消" : "解码帧没有送达（设备可能不支持这个编码）");
                            }
                            surfaceTexture.updateTexImage();
                            long outUs = offset + (srcPtsUs - seg.startUs);
                            if (outUs < 0L) outUs = 0L;
                            if (outUs <= lastFrameOutUs) outUs = lastFrameOutUs + 1L;
                            lastFrameOutUs = outUs;
                            surfaceTexture.getTransformMatrix(texMatrix);

                            GLES30.glViewport(0, 0, outW, outH);
                            GLES30.glClearColor(0f, 0f, 0f, 1f);
                            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
                            GLES30.glUseProgram(program);
                            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
                            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
                            GLES30.glUniform1i(uOes, 0);
                            if (useLut) {
                                GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
                                GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex);
                                GLES30.glUniform1i(uLut, 1);
                            }
                            GLES30.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
                            quadPos.position(0);
                            quadTex.position(0);
                            GLES30.glEnableVertexAttribArray(aPos);
                            GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 8, quadPos);
                            GLES30.glEnableVertexAttribArray(aTex);
                            GLES30.glVertexAttribPointer(aTex, 2, GLES30.GL_FLOAT, false, 8, quadTex);
                            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
                            GLES30.glDisableVertexAttribArray(aPos);
                            GLES30.glDisableVertexAttribArray(aTex);

                            EGLExt.eglPresentationTimeANDROID(dpy, eglSurf, outUs * 1000L);
                            if (!EGL14.eglSwapBuffers(dpy, eglSurf)) {
                                throw new Exception("渲染到编码器失败（EGL 错误 "
                                        + EGL14.eglGetError() + "）");
                            }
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
                    Diag.log(TAG, "第 " + (si + 1) + " 段没有取到画面");
                }
            }

            if (frames <= 0) throw new Exception("一帧都没解出来");

            // ---------- 合成：音频拼接 ----------
            report(stage, "合成…", 0);
            if (audio != null) {
                audio.run(segs, offsets, stage, totalUs);
            }

            // ---------- 写盘 ----------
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

            done = true;
            Diag.log(TAG, "导出完成：" + dst.getName() + " 帧数=" + frames
                    + " 尺寸=" + outW + "x" + outH + " 码率=" + bitrate);
        } finally {
            // ---------- 收尾：无论成败都要把编解码器 / EGL / 线程放掉 ----------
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
                    if (program != 0) GLES30.glDeleteProgram(program);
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
            if (!done || muxerStopFailed) {
                try { if (dst.exists()) dst.delete(); } catch (Throwable ignored) { }
            }
            if (done && muxerStopFailed) {
                throw new Exception("封装收尾失败，输出文件不完整");
            }
        }
    }

    // ---------------- 编码器输出 ----------------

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

        /** 定方案并把音频轨加进封装（必须在封装启动前完成）。 */
        boolean prepare() {
            if ("audio/mp4a-latm".equals(mime)) {
                try {
                    muxTrack = mux.addTrack(srcFormat);
                    passthrough = true;
                    ready = true;
                    return true;
                } catch (Throwable t) {
                    Diag.log(TAG, "音频透传轨加不进去，改成转码：" + t);
                }
            } else {
                Diag.log(TAG, "音频编码 " + mime + " 不支持透传，改成转码");
            }
            try {
                int sr = intOf(srcFormat, MediaFormat.KEY_SAMPLE_RATE, 44100);
                int ch = intOf(srcFormat, MediaFormat.KEY_CHANNEL_COUNT, 2);
                if (sr <= 0) sr = 44100;
                if (ch <= 0) ch = 2;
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
                Diag.log(TAG, "音频转码初始化失败，只导出画面：" + t);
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
                if (passthrough) {
                    pumpPassthrough(seg, offset, stage, totalUs);
                } else {
                    pumpTranscode(seg, offset, stage, totalUs);
                }
            }
            if (!passthrough) finishEncoder();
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
            while (!decDone) {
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
                                    Diag.log(TAG, "音频解码输入缓冲太小，丢一个样点");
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
                    if (ib == null) return;
                    if (ib.remaining() < pcm.length) {
                        Diag.log(TAG, "音频编码输入缓冲太小（" + ib.remaining()
                                + " < " + pcm.length + "），丢一段");
                        return;
                    }
                    ib.clear();
                    ib.put(pcm);
                    if (firstInPts == Long.MIN_VALUE) firstInPts = pts;
                    enc.queueInputBuffer(in, 0, pcm.length, Math.max(0L, pts), 0);
                    return;
                }
                drainEncoderOut(null, 0L);
                if (System.currentTimeMillis() > deadline) {
                    Diag.log(TAG, "音频编码器长时间不给输入缓冲，丢一段（会有轻微音画漂移）");
                    return;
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
    private static byte[] aacSpecificConfig(int sampleRate, int channels) {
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
    private static final class Scratch {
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

    private static int buildProgram(String vs, String fs) throws Exception {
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
    private static int lutTextureSize(EditorPage.LutData lut) {
        if (lut.is1D) return FLAT_TO_3D_SIZE;
        return Math.max(2, Math.min(MAX_LUT_SIZE, lut.size));
    }

    /**
     * 把 LUT 装进 3D 纹理（RGBA8）。纹理坐标顺序是 x=R、y=G、z=B，
     * 和 {@link EditorPage.LutData} 的 {@code (r + g·n + b·n²)} 排法一致。
     */
    private static int buildLutTexture(EditorPage.LutData lut) {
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

    private static FloatBuffer directFloats(float[] src) {
        ByteBuffer bb = ByteBuffer.allocateDirect(src.length * 4).order(ByteOrder.nativeOrder());
        FloatBuffer fb = bb.asFloatBuffer();
        fb.put(src);
        fb.position(0);
        return fb;
    }

    // ---------------- 杂项 ----------------

    /** 等 SurfaceTexture 收到新帧（回调线程会 notify）。 */
    private boolean awaitFrame() throws InterruptedException {
        synchronized (frameLock) {
            long deadline = System.currentTimeMillis() + FRAME_WAIT_MS;
            while (!frameReady) {
                // 分片等待：cancel() 只置标志、不会唤醒这里，不分片就要干等到超时才退出
                if (cancelled) return false;
                long left = deadline - System.currentTimeMillis();
                if (left <= 0L) return false;
                frameLock.wait(Math.min(left, 200L));
            }
            frameReady = false;
            return true;
        }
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
    private static int pctOf(long processedUs, long totalUs) {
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

    private static int intOf(MediaFormat f, String key, int def) {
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
