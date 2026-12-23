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
 * 视频套 LUT 导出：硬解 → OpenGL ES 3.0 套 3D LUT → H.264 硬编 → MP4 封装，音频原样透传。
 *
 * <p>为什么走 GL 而不是「解码成像素数组在 CPU 上套 LUT」：相机视频常见 HEVC 10-bit，
 * CPU 路径要自己处理 10bit 采样、BT.601/709 矩阵和有限/全范围，踩错一个就是整体偏色；
 * 解码器直接渲染到 Surface、编码器直接吃 Surface，中间只插一段着色器，
 * 色深与矩阵都由系统完成，4K 也能跑满硬解速度。</p>
 *
 * <p>管线：{@code MediaExtractor} 选视频轨 → {@code MediaCodec} 解码到
 * {@link SurfaceTexture}（OES 纹理）→ 片元着色器按 3D LUT 做三线性采样并按强度与原片混合
 * → 渲染到编码器输入 Surface（带原始时间戳）→ {@code MediaCodec} 编 H.264 →
 * {@link MediaMuxer} 写 MP4；音频轨不解码，按原时间戳原样搬进封装。</p>
 *
 * <p>输出固定是 8bit H.264 MP4（兼容性最好），原片的旋转信息写进封装，不做二次旋转；
 * LUT 按原片色彩空间直接套用，不做色彩空间转换。</p>
 *
 * <p>整个过程必须在后台线程调用（内部会创建 EGL 上下文，线程结束时销毁）。</p>
 */
final class VideoLutExport {

    /** 进度回调：{@code pct < 0} 表示这一阶段算不出百分比。 */
    interface Stage {
        void onStage(String stage, int pct);
    }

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

    private static final String FRAGMENT =
            "#version 300 es\n"
            + "#extension GL_OES_EGL_image_external_essl3 : require\n"
            + "precision highp float;\n"
            + "precision highp sampler3D;\n"
            + "uniform samplerExternalOES uOes;\n"
            + "uniform sampler3D uLut;\n"
            + "uniform float uStrength;\n"
            + "uniform float uLutSize;\n"
            + "in vec2 vTex;\n"
            + "out vec4 oColor;\n"
            // 4×4 有序抖动：8bit 输出在平滑渐变上会出色带，量化前抖 ±0.5 个色阶把它打散，
            // 与照片侧 LutData.applyRows 的做法保持一致。
            + "float bayer4(vec2 p) {\n"
            + "    const float m[16] = float[16](\n"
            + "        -0.500,  0.000, -0.375,  0.125,\n"
            + "         0.250, -0.250,  0.375, -0.125,\n"
            + "        -0.313,  0.188, -0.438,  0.063,\n"
            + "         0.438, -0.063,  0.313, -0.188);\n"
            + "    int x = int(mod(p.x, 4.0));\n"
            + "    int y = int(mod(p.y, 4.0));\n"
            + "    return m[y * 4 + x] / 255.0;\n"
            + "}\n"
            + "void main() {\n"
            + "    vec3 c = clamp(texture(uOes, vTex).rgb, 0.0, 1.0);\n"
            + "    vec3 coord = (c * (uLutSize - 1.0) + 0.5) / uLutSize;\n"
            + "    vec3 l = texture(uLut, coord).rgb;\n"
            + "    vec3 r = mix(c, l, uStrength) + bayer4(gl_FragCoord.xy);\n"
            + "    oColor = vec4(clamp(r, 0.0, 1.0), 1.0);\n"
            + "}\n";

    private volatile boolean cancelled;

    /** SurfaceTexture 收到新帧的标志（由回调线程写、导出线程读）。 */
    private boolean frameReady;
    private final Object frameLock = new Object();

    private long lastStageMs;
    private int lastStagePct = -2;

    /** 请求取消：导出线程会在下一轮循环里退出并删掉半成品。 */
    void cancel() {
        cancelled = true;
    }

    /**
     * 同步导出一个视频。成功返回后 {@code dst} 就是完整的新文件；失败抛异常（中文原因）。
     *
     * @param src      原视频
     * @param lut      要套的 LUT
     * @param strength 强度 0..1（0 = 原片，1 = 完全套 LUT）
     * @param dst      输出文件（.mp4）
     * @param stage    进度回调，可为 null
     */
    void run(File src, EditorPage.LutData lut, float strength, File dst, Stage stage) throws Exception {
        if (src == null || !src.isFile()) throw new Exception("视频文件不存在");
        if (lut == null || lut.data == null || lut.size < 2) throw new Exception("LUT 数据不可用");
        if (dst == null) throw new Exception("输出路径不可用");
        cancelled = false;      // 复用同一实例时，上一轮的取消标志不能带到这一轮
        float str = strength;
        if (Float.isNaN(str)) str = 0f;
        if (str < 0f) str = 0f;
        if (str > 1f) str = 1f;

        MediaExtractor ex = new MediaExtractor();
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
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
        boolean muxerStarted = false;
        boolean done = false;

        try {
            ex.setDataSource(src.getAbsolutePath());

            int vTrack = -1;
            int aTrack = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m == null) continue;
                if (m.startsWith("video/") && vTrack < 0) vTrack = i;
                else if (m.startsWith("audio/") && aTrack < 0) aTrack = i;
            }
            if (vTrack < 0) throw new Exception("这个文件里没有视频轨");

            MediaFormat vf = ex.getTrackFormat(vTrack);
            String mime = vf.getString(MediaFormat.KEY_MIME);
            int srcW = intOf(vf, MediaFormat.KEY_WIDTH, 0);
            int srcH = intOf(vf, MediaFormat.KEY_HEIGHT, 0);
            if (srcW <= 0 || srcH <= 0) throw new Exception("读不到视频尺寸");
            // 编码器要偶数边长：奇数边往下取 1 像素，着色器整屏铺满，缩放自动完成
            int outW = (srcW % 2 == 0) ? srcW : srcW - 1;
            int outH = (srcH % 2 == 0) ? srcH : srcH - 1;
            if (outW < 2 || outH < 2) throw new Exception("视频尺寸太小");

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

            float fps = floatOf(vf, MediaFormat.KEY_FRAME_RATE, 0f);
            if (fps <= 0f || fps > 240f) fps = 30f;
            long srcBitrate = longOf(vf, MediaFormat.KEY_BIT_RATE, 0L);
            long bitrate = srcBitrate > 0L
                    ? srcBitrate
                    : (long) (outW * (long) outH * fps * 0.12f);
            if (bitrate < 1500000L) bitrate = 1500000L;
            if (bitrate > 80000000L) bitrate = 80000000L;

            report(stage, "准备编码器…", -1);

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

            program = buildProgram(VERTEX, FRAGMENT);
            int aPos = GLES30.glGetAttribLocation(program, "aPos");
            int aTex = GLES30.glGetAttribLocation(program, "aTex");
            int uTexMatrix = GLES30.glGetUniformLocation(program, "uTexMatrix");
            int uOes = GLES30.glGetUniformLocation(program, "uOes");
            int uLut = GLES30.glGetUniformLocation(program, "uLut");
            int uStrength = GLES30.glGetUniformLocation(program, "uStrength");
            int uLutSize = GLES30.glGetUniformLocation(program, "uLutSize");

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

            lutTex = buildLutTexture(lut);
            int lutSize = lutTextureSize(lut);

            surfaceTexture = new SurfaceTexture(oesTex);
            frameThread = new HandlerThread("vlut-frame");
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
            try { muxer.setOrientationHint(rotation); } catch (Throwable ignored) { }
            int audioMuxTrack = -1;
            if (aTrack >= 0) {
                MediaFormat af = ex.getTrackFormat(aTrack);
                String am = af.getString(MediaFormat.KEY_MIME);
                // 只搬 MP4 里能直接装的音频；其它编码（PCM 等）直接放弃音频轨
                if ("audio/mp4a-latm".equals(am) || "audio/mpeg".equals(am)) {
                    try {
                        audioMuxTrack = muxer.addTrack(af);
                    } catch (Throwable t) {
                        Diag.log("vlut", "音频轨加不进去，只导出画面：" + t);
                        audioMuxTrack = -1;
                    }
                } else {
                    Diag.log("vlut", "音频编码 " + am + " 不透传，只导出画面");
                }
            }
            int videoMuxTrack = -1;
            final List<byte[]> pendingAudio = new ArrayList<byte[]>();
            final List<long[]> pendingAudioMeta = new ArrayList<long[]>();

            ex.selectTrack(vTrack);
            if (aTrack >= 0) ex.selectTrack(aTrack);

            int maxInput = intOf(vf, MediaFormat.KEY_MAX_INPUT_SIZE, 0);
            ByteBuffer scratch = ByteBuffer.allocate(Math.max(8 * 1024 * 1024, maxInput));

            FloatBuffer quadPos = directFloats(new float[]{
                    -1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f
            });
            FloatBuffer quadTex = directFloats(new float[]{
                    0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f
            });
            float[] texMatrix = new float[16];

            MediaCodec.BufferInfo dinfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo einfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo ainfo = new MediaCodec.BufferInfo();

            boolean inputDone = false;
            boolean decoderDone = false;
            boolean encoderDone = false;
            long lastPtsUs = 0L;
            long lastPtsNs = -1L;
            int frames = 0;
            // 已读出但还没送进解码器的样点（只可能是视频样点；音频样点当场搬走，不占输入槽）
            boolean sampleLoaded = false;
            boolean eosReady = false;
            int sampleSize = 0;
            int sampleFlags = 0;
            int sampleTrack = -1;
            long samplePts = 0L;

            report(stage, "导出中…", 0);

            while (!encoderDone) {
                if (cancelled) throw new Exception("已取消");

                // 1) 喂解码器输入；音频样点顺手搬进封装
                //    ★ 先读样点、再按轨道分流：音频 / 其它轨道的样点绝不占用视频解码器输入槽
                //      （旧写法先 dequeueInputBuffer，非视频分支不归还，输入槽会被吞掉导致解码器饿死）。
                if (!inputDone) {
                    if (!sampleLoaded && !eosReady) {
                        scratch.clear();
                        int size = ex.readSampleData(scratch, 0);
                        // readSampleData 返回 -1 有两种可能：真没样点了，或者缓冲放不下当前样点。
                        // 放不下时必须扩容重读，绝不能当成结尾——那会把后面的视频静默截断。
                        while (size < 0) {
                            long need = ex.getSampleSize();
                            if (need <= 0L || need <= scratch.capacity()) {
                                // 没有样点了（缓冲够大却还读不出就是读失败），按结尾处理
                                if (need > 0L) {
                                    Diag.log("vlut", "样点 " + need + " 字节读不出来（缓冲 "
                                            + scratch.capacity() + "），按结尾处理");
                                }
                                break;
                            }
                            if (need > MAX_SAMPLE_BYTES) {
                                throw new Exception("单帧数据太大（" + need + " 字节），超出处理上限");
                            }
                            scratch = ByteBuffer.allocate((int) need + 4096);
                            scratch.clear();
                            size = ex.readSampleData(scratch, 0);
                        }
                        if (size < 0) {
                            eosReady = true;
                        } else {
                            sampleLoaded = true;
                            sampleSize = size;
                            samplePts = Math.max(0L, ex.getSampleTime());
                            sampleFlags = ex.getSampleFlags();
                            sampleTrack = ex.getSampleTrackIndex();
                            ex.advance();
                        }
                    }
                    if (sampleLoaded) {
                        if (sampleTrack == vTrack) {
                            int in = decoder.dequeueInputBuffer(0);
                            if (in >= 0) {
                                ByteBuffer ib = decoder.getInputBuffer(in);
                                if (ib == null) throw new Exception("解码器没有给输入缓冲");
                                ib.clear();
                                if (ib.remaining() < sampleSize) {
                                    throw new Exception("解码器输入缓冲太小（" + ib.remaining()
                                            + " < " + sampleSize + "）");
                                }
                                scratch.position(0);
                                scratch.limit(sampleSize);
                                ib.put(scratch);
                                // 关键帧标志照抄给解码器：个别硬解要靠它认出首帧
                                int decFlags = (sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                                decoder.queueInputBuffer(in, 0, sampleSize, samplePts, decFlags);
                                sampleLoaded = false;
                            }
                            // 拿不到输入槽就把样点留到下一轮；样点已 advance 过，不会重复也不会丢
                        } else {
                            if (sampleTrack == aTrack && audioMuxTrack >= 0) {
                                int kf = (sampleFlags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                                if (muxerStarted) {
                                    scratch.position(0);
                                    scratch.limit(sampleSize);
                                    ainfo.set(0, sampleSize, samplePts, kf);
                                    muxer.writeSampleData(audioMuxTrack, scratch, ainfo);
                                } else {
                                    byte[] copy = new byte[sampleSize];
                                    scratch.position(0);
                                    scratch.limit(sampleSize);
                                    scratch.get(copy);
                                    pendingAudio.add(copy);
                                    pendingAudioMeta.add(new long[]{samplePts, kf});
                                }
                            }
                            sampleLoaded = false;
                        }
                    } else if (eosReady) {
                        int in = decoder.dequeueInputBuffer(0);
                        if (in >= 0) {
                            decoder.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        }
                    }
                }

                // 2) 取解码输出：渲染一帧到编码器 Surface
                // 解码器出完结尾帧之后不再取输出：0 超时空转只会白烧 CPU
                int out = decoderDone
                        ? MediaCodec.INFO_TRY_AGAIN_LATER
                        : decoder.dequeueOutputBuffer(dinfo, DECODE_TIMEOUT_US);
                if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    // 没帧：继续排编码器输出
                } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // 解码格式变化不影响导出，忽略
                } else if (out >= 0) {
                    boolean eos = (dinfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (!eos) {
                        // ★ 输出到 Surface 时 BufferInfo.size 常常是 0，不能用 size 判断有没有画面
                        decoder.releaseOutputBuffer(out, true);
                        if (!awaitFrame()) {
                            throw new Exception(cancelled
                                    ? "已取消" : "解码帧没有送达（设备可能不支持这个编码）");
                        }
                        surfaceTexture.updateTexImage();
                        // 封装要求每条轨的时间戳递增：个别解码器会给 0 或重复的时间戳，这里兜住
                        long ptsNs = surfaceTexture.getTimestamp();
                        if (ptsNs < 0L) ptsNs = 0L;
                        if (ptsNs <= lastPtsNs) ptsNs = lastPtsNs + 1L;
                        lastPtsNs = ptsNs;
                        surfaceTexture.getTransformMatrix(texMatrix);

                        GLES30.glViewport(0, 0, outW, outH);
                        GLES30.glClearColor(0f, 0f, 0f, 1f);
                        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
                        GLES30.glUseProgram(program);
                        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
                        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
                        GLES30.glUniform1i(uOes, 0);
                        GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
                        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex);
                        GLES30.glUniform1i(uLut, 1);
                        GLES30.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
                        GLES30.glUniform1f(uStrength, str);
                        GLES30.glUniform1f(uLutSize, lutSize);
                        quadPos.position(0);
                        quadTex.position(0);
                        GLES30.glEnableVertexAttribArray(aPos);
                        GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 8, quadPos);
                        GLES30.glEnableVertexAttribArray(aTex);
                        GLES30.glVertexAttribPointer(aTex, 2, GLES30.GL_FLOAT, false, 8, quadTex);
                        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4);
                        GLES30.glDisableVertexAttribArray(aPos);
                        GLES30.glDisableVertexAttribArray(aTex);

                        EGLExt.eglPresentationTimeANDROID(dpy, eglSurf, ptsNs);
                        if (!EGL14.eglSwapBuffers(dpy, eglSurf)) {
                            throw new Exception("渲染到编码器失败（EGL 错误 "
                                    + EGL14.eglGetError() + "）");
                        }
                        frames++;
                        lastPtsUs = ptsNs / 1000L;
                        if (durationUs > 0L) {
                            int pct = (int) Math.min(99L, lastPtsUs * 100L / durationUs);
                            report(stage, "导出中 · " + frames + " 帧", pct);
                        } else {
                            report(stage, "导出中 · " + frames + " 帧", -1);
                        }
                    } else {
                        decoder.releaseOutputBuffer(out, false);
                        decoderDone = true;
                        encoder.signalEndOfInputStream();
                    }
                }

                // 3) 排编码器输出
                while (true) {
                    int e = encoder.dequeueOutputBuffer(einfo, 0L);
                    if (e == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (e == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (muxerStarted) throw new Exception("编码器格式变化了两次");
                        try {
                            videoMuxTrack = muxer.addTrack(encoder.getOutputFormat());
                            muxer.start();
                        } catch (Throwable t) {
                            throw new Exception("封装启动失败：" + t);
                        }
                        muxerStarted = true;
                        // 封装开起来之前攒下的音频样点先补写
                        for (int i = 0; i < pendingAudio.size(); i++) {
                            byte[] data = pendingAudio.get(i);
                            long[] meta = pendingAudioMeta.get(i);
                            ByteBuffer bb = ByteBuffer.wrap(data);
                            ainfo.set(0, data.length, meta[0], (int) meta[1]);
                            try {
                                muxer.writeSampleData(audioMuxTrack, bb, ainfo);
                            } catch (Throwable t) {
                                Diag.log("vlut", "补写音频样点失败：" + t);
                            }
                        }
                        pendingAudio.clear();
                        pendingAudioMeta.clear();
                        continue;
                    }
                    if (e >= 0) {
                        ByteBuffer ob = encoder.getOutputBuffer(e);
                        boolean cfg = (einfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        if (ob != null && einfo.size > 0 && !cfg) {
                            if (!muxerStarted) {
                                // 正常不会发生（格式变化一定先到），保险起见先丢这一帧
                                Diag.log("vlut", "封装还没开始就来了视频样点，丢弃");
                            } else {
                                ob.position(einfo.offset);
                                ob.limit(einfo.offset + einfo.size);
                                muxer.writeSampleData(videoMuxTrack, ob, einfo);
                            }
                        }
                        encoder.releaseOutputBuffer(e, false);
                        if ((einfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true;
                            break;
                        }
                    }
                }
            }

            if (frames <= 0) throw new Exception("一帧都没解出来");
            done = true;
            Diag.log("vlut", "导出完成：" + dst.getName() + " 帧数=" + frames
                    + " 尺寸=" + outW + "x" + outH + " 码率=" + bitrate);
        } finally {
            // ---------- 收尾：无论成败都要把编解码器 / EGL / 线程放掉 ----------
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
                            Diag.log("vlut", "封装收尾失败：" + t);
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
            try { ex.release(); } catch (Throwable ignored) { }
            if (!done || muxerStopFailed) {
                try { if (dst.exists()) dst.delete(); } catch (Throwable ignored) { }
            }
            if (done && muxerStopFailed) {
                throw new Exception("封装收尾失败，输出文件不完整");
            }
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
