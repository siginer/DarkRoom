package com.fish.lumixhub;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Matrix;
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
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 视频转 Live（动态照片）导出：截取原视频的一段 → 硬解 → OpenGL ES 3.0 缩放 → 硬编 H.264 8bit →
 * MP4 封装，再取封面帧编码成 JPEG，把 MP4 的原始字节追加在 JPEG 后面，
 * 并在 JPEG 的 Exif APP1 之后写两套 Motion Photo 的 XMP（旧版 MicroVideo + 新版 MotionPhoto/Container）。
 *
 * <p>管线与 {@link VideoLutExport} 一致（解码到 {@link SurfaceTexture}、编码器直接吃 Surface），
 * 差别只在于：不套 LUT、只截取一段时间、时间戳从 0 开始、输出是 JPEG+MP4 的合成文件。</p>
 *
 * <p>旋转只处理一处：原片的旋转写进封装（{@code MediaMuxer.setOrientationHint}），
 * 解码格式里把 rotation 键去掉，避免个别机型解码到 Surface 时自己再转一次。</p>
 *
 * <p>整个过程必须在后台线程调用（内部会创建 EGL 上下文，线程结束时销毁）。</p>
 */
final class LivePhotoExport {

    /** 导出选项。 */
    static final class Options {
        /** 片段起点（微秒，原视频时间轴）。 */
        long startUs;
        /** 片段终点（微秒，必须大于 startUs）。 */
        long endUs;
        /** 封面帧在原视频里的时间（微秒，落在 [startUs, endUs] 内）。 */
        long coverUs;
        /** 动态片段是否带原声。 */
        boolean withAudio;
        /** 片段与封面的长边上限（像素，<=0 表示不缩放）。 */
        int maxLongSide = 1920;
        /** 导出容器：Android Motion Photo、华为/荣耀原生 LIVE_ 尾标或 Apple Live Photo 配对。 */
        int format = FORMAT_ANDROID;
        static final int FORMAT_ANDROID = 0;
        static final int FORMAT_HUAWEI = 1;
        static final int FORMAT_APPLE = 2;
    }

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

    /** 片段码率范围：低于下限画面糊，高于上限 Motion Photo 体积太大。 */
    private static final long MIN_BITRATE = 1500000L;
    private static final long MAX_BITRATE = 40000000L;

    /** 封面 JPEG 质量。 */
    private static final int JPEG_QUALITY = 92;

    /** XMP APP1 段的标准命名空间前缀（后面跟一个 0 字节）。 */
    private static final String XMP_NS = "http://ns.adobe.com/xap/1.0/";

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
            + "uniform samplerExternalOES uOes;\n"
            + "in vec2 vTex;\n"
            + "out vec4 oColor;\n"
            + "void main() {\n"
            + "    oColor = vec4(clamp(texture(uOes, vTex).rgb, 0.0, 1.0), 1.0);\n"
            + "}\n";

    /** 原视频的探测结果。 */
    private static final class SrcInfo {
        String mime;
        int width;
        int height;
        int rotation;
        float fps;
        long bitrate;
        long durationUs;
        boolean hasAudio;
    }

    /** 片段转码结果（用来算封面在片段内的时间）。 */
    private static final class Clip {
        /** 片段第一帧在原视频里的时间（微秒）。 */
        long baseUs;
        /** 最后一帧在片段内的时间（微秒）。 */
        long lastRelUs;
        int frames;
        /** 各显示帧在片段内的时间，用于写华为动态照片的封面帧号。 */
        long[] frameTimesUs;
    }

    /** 预先读进内存的音频样点（片段范围内的）。 */
    private static final class AudioClip {
        /** 封装用的轨格式：透传时是源格式，转码时是编码器输出格式。 */
        MediaFormat format;
        final List<byte[]> data = new ArrayList<byte[]>();
        /** 每项 {片段内时间戳, flags}。 */
        final List<long[]> meta = new ArrayList<long[]>();
    }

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
     * 同步执行，必须在后台线程调用。
     *
     * @return 主输出文件（Motion Photo 的 .jpg）
     * @throws Exception 失败原因（中文），失败时不得留下半成品
     */
    File run(Activity a, File video, Options opt, Stage stage) throws Exception {
        return run(a, video, opt, stage, null);
    }

    /** 测试可指定临时目录，正式导出仍写 Pictures/LumixHub。 */
    File run(Activity a, File video, Options opt, Stage stage, File outputDir) throws Exception {
        if (video == null || !video.isFile()) throw new Exception("视频文件不存在");
        if (opt == null) throw new Exception("导出选项不可用");
        if (opt.startUs < 0L) throw new Exception("片段起点无效");
        if (opt.endUs <= opt.startUs) throw new Exception("片段终点必须大于起点");
        if (opt.coverUs < opt.startUs || opt.coverUs > opt.endUs) throw new Exception("封面帧不在所选范围内");

        report(stage, "准备中…", -1);
        checkCancel();

        SrcInfo src = probe(video);
        long startUs = opt.startUs;
        long endUs = opt.endUs;
        if (src.durationUs > 0L && endUs > src.durationUs) endUs = src.durationUs;
        if (endUs <= startUs) throw new Exception("所选范围超出视频长度");
        long coverUs = opt.coverUs;
        if (coverUs < startUs) coverUs = startUs;
        if (coverUs > endUs) coverUs = endUs;

        // 输出尺寸：长边不超上限，保持宽高比，偶数边长
        int outW = src.width;
        int outH = src.height;
        if (opt.maxLongSide > 0) {
            int longSide = Math.max(outW, outH);
            if (longSide > opt.maxLongSide) {
                double s = opt.maxLongSide / (double) longSide;
                outW = (int) Math.round(outW * s);
                outH = (int) Math.round(outH * s);
            }
        }
        outW -= outW % 2;
        outH -= outH % 2;
        if (outW < 2 || outH < 2) throw new Exception("视频尺寸太小");

        // 码率参考原片并按缩放比例折算，clamp 到合理范围
        double areaScale = (outW * (double) outH) / (src.width * (double) src.height);
        long bitrate = src.bitrate > 0L
                ? (long) (src.bitrate * areaScale)
                : (long) (outW * (long) outH * src.fps * 0.12f);
        if (bitrate < MIN_BITRATE) bitrate = MIN_BITRATE;
        if (bitrate > MAX_BITRATE) bitrate = MAX_BITRATE;

        File dir = outputDir != null ? outputDir : new File(Environment.getExternalStorageDirectory(), "Pictures/LumixHub");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("建不了输出目录：" + dir.getPath());
        if (!dir.isDirectory()) throw new Exception("输出目录不可用：" + dir.getPath());

        if (opt.format != Options.FORMAT_ANDROID && opt.format != Options.FORMAT_HUAWEI
                && opt.format != Options.FORMAT_APPLE)
            throw new Exception("不支持的动态照片格式");
        File out = pickOutFile(dir, video.getName(), opt.format);
        String appleStem = null;
        File appleMov = null, appleZip = null, tmpAppleMov = null, tmpAppleZip = null;
        File tmpOut = new File(dir, "." + out.getName() + ".tmp");
        if (opt.format == Options.FORMAT_APPLE) {
            appleStem = out.getName().substring(0, out.getName().length() - 4); // .JPG
            appleMov = new File(dir, appleStem + ".MOV");
            appleZip = new File(dir, appleStem + ".pvt.zip");
            tmpOut = new File(dir, "." + appleStem + ".JPG.tmp");
            tmpAppleMov = new File(dir, "." + appleStem + ".MOV.tmp");
            tmpAppleZip = new File(dir, "." + appleStem + ".pvt.zip.tmp");
        }
        File tmpMp4 = new File(dir, "." + out.getName() + ".mp4.tmp");
        boolean done = false;
        try {
            // ---------- 音频：先把片段范围内的样点读进内存 ----------
            AudioClip audio = null;
            if (opt.withAudio && src.hasAudio) {
                report(stage, "准备中 · 读取音轨", -1);
                audio = buildAudio(video, startUs, endUs);
                if (audio == null) Diag.log("live", "所选范围内没有可用音轨，只导出画面");
            }

            // ---------- 片段转码 ----------
            report(stage, "转码片段…", 0);
            Clip clip = transcodeClip(video, src, tmpMp4, outW, outH, bitrate, startUs, endUs, audio, stage);
            checkCancel();

            // ---------- 封面 ----------
            report(stage, "生成封面…", -1);
            byte[] coverJpeg = grabCover(video, coverUs, src, opt.maxLongSide);
            checkCancel();

            // ---------- 合成 ----------
            report(stage, "合成动态照片…", -1);
            long coverRelUs = Math.max(0L, Math.min(coverUs - clip.baseUs, clip.lastRelUs));
            if (opt.format == Options.FORMAT_APPLE) {
                int[] coverDims = jpegDimensions(coverJpeg);
                String uuid = AppleLivePhoto.newIdentifier();
                Date when = new Date();
                byte[] still = AppleLivePhoto.buildStillJpeg(coverJpeg, uuid, coverDims[0], coverDims[1], when);
                byte[] movie = AppleLivePhoto.buildMovie(readAllBytes(tmpMp4), uuid, coverRelUs, outW, outH, when);
                writeBytes(tmpOut, still);
                writeBytes(tmpAppleMov, movie);
                AppleLivePhoto.writePvtZip(tmpAppleZip, appleStem, still, movie);
                checkCancel();
                if (out.exists() || appleMov.exists() || appleZip.exists())
                    throw new Exception("同名文件已存在，未覆盖：" + out.getName());
                if (!tmpOut.renameTo(out)) throw new Exception("写入 " + out.getName() + " 失败");
                if (!tmpAppleMov.renameTo(appleMov)) {
                    try { out.delete(); } catch (Throwable ignored) { }
                    throw new Exception("写入 " + appleMov.getName() + " 失败");
                }
                if (!tmpAppleZip.renameTo(appleZip)) {
                    try { out.delete(); } catch (Throwable ignored) { }
                    try { appleMov.delete(); } catch (Throwable ignored) { }
                    throw new Exception("写入 " + appleZip.getName() + " 失败");
                }
            } else if (opt.format == Options.FORMAT_HUAWEI) {
                writeHuaweiPhoto(tmpOut, coverJpeg, tmpMp4, coverRelUs, clip.frameTimesUs, clip.frames, stage);
                checkCancel();
                if (out.exists()) throw new Exception("同名文件已存在，未覆盖：" + out.getName());
                if (!tmpOut.renameTo(out)) throw new Exception("写入 " + out.getName() + " 失败");
            } else {
                writeAndroidPhoto(tmpOut, coverJpeg, tmpMp4, coverRelUs, stage);
                checkCancel();
                if (out.exists()) throw new Exception("同名文件已存在，未覆盖：" + out.getName());
                if (!tmpOut.renameTo(out)) throw new Exception("写入 " + out.getName() + " 失败");
            }
            done = true;
            report(stage, "写入文件…", 100);
            long totalBytes = out.length() + (appleMov != null ? appleMov.length() : 0L) + (appleZip != null ? appleZip.length() : 0L);
            Diag.log("live", "导出完成：" + out.getName() + " 格式=" + opt.format + " 帧数=" + clip.frames
                    + " 尺寸=" + outW + "x" + outH + " 码率=" + bitrate + " 体积=" + totalBytes + "B");
            return out;
        } finally {
            try { if (tmpMp4.exists()) tmpMp4.delete(); } catch (Throwable ignored) { }
            if (!done) {
                try { if (tmpOut.exists()) tmpOut.delete(); } catch (Throwable ignored) { }
                try { if (tmpAppleMov != null && tmpAppleMov.exists()) tmpAppleMov.delete(); } catch (Throwable ignored) { }
                try { if (tmpAppleZip != null && tmpAppleZip.exists()) tmpAppleZip.delete(); } catch (Throwable ignored) { }
            }
        }
    }

    // ==================== 探测 ====================

    /** 读原视频的轨信息（尺寸 / 旋转 / 帧率 / 码率 / 时长 / 有没有音轨）。 */
    private SrcInfo probe(File src) throws Exception {
        SrcInfo info = new SrcInfo();
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(src.getAbsolutePath());
            int vTrack = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m == null) continue;
                if (m.startsWith("video/")) {
                    if (vTrack < 0) vTrack = i;
                } else if (m.startsWith("audio/")) {
                    info.hasAudio = true;
                }
            }
            if (vTrack < 0) throw new Exception("这个文件里没有视频轨");
            MediaFormat vf = ex.getTrackFormat(vTrack);
            info.mime = vf.getString(MediaFormat.KEY_MIME);
            if (info.mime == null) info.mime = "video/unknown";
            info.width = intOf(vf, MediaFormat.KEY_WIDTH, 0);
            info.height = intOf(vf, MediaFormat.KEY_HEIGHT, 0);
            if (info.width <= 0 || info.height <= 0) throw new Exception("读不到视频尺寸");
            info.rotation = intOf(vf, MediaFormat.KEY_ROTATION, 0);
            info.durationUs = longOf(vf, MediaFormat.KEY_DURATION, 0L);
            info.fps = floatOf(vf, MediaFormat.KEY_FRAME_RATE, 0f);
            info.bitrate = longOf(vf, MediaFormat.KEY_BIT_RATE, 0L);
        } catch (Exception e) {
            throw e;
        } catch (Throwable t) {
            throw new Exception("读不了这个视频：" + t);
        } finally {
            try { ex.release(); } catch (Throwable ignored) { }
        }
        if (info.rotation == 0 || info.durationUs <= 0L) {
            // 老封装有时不给这两个值，退回元数据读取
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(src.getAbsolutePath());
                if (info.rotation == 0) {
                    try {
                        String r = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                        if (r != null) info.rotation = Integer.parseInt(r.trim());
                    } catch (Throwable ignored) { }
                }
                if (info.durationUs <= 0L) {
                    try {
                        String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                        if (d != null) info.durationUs = Long.parseLong(d.trim()) * 1000L;
                    } catch (Throwable ignored) { }
                }
            } catch (Throwable ignored) {
                // 元数据读不到就按 0 处理
            } finally {
                try { mmr.release(); } catch (Throwable ignored) { }
            }
        }
        if (info.fps <= 0f || info.fps > 240f) info.fps = 30f;
        return info;
    }

    // ==================== 片段转码 ====================

    /**
     * 截取 [startUs, endUs) 转成 H.264 8bit MP4，音频用 {@code audio} 里预先读好的样点。
     * 视频时间戳从 0 开始（以片段第一帧为基准）。
     */
    private Clip transcodeClip(File srcFile, SrcInfo src, File dst, int outW, int outH, long bitrate,
                               long startUs, long endUs, AudioClip audio, Stage stage) throws Exception {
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
        int program = 0;
        boolean muxerStarted = false;
        boolean ok = false;
        Clip clip = new Clip();
        try {
            ex.setDataSource(srcFile.getAbsolutePath());
            int vTrack = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) { vTrack = i; break; }
            }
            if (vTrack < 0) throw new Exception("这个文件里没有视频轨");
            MediaFormat vf = ex.getTrackFormat(vTrack);

            // ---------- 编码器 ----------
            MediaFormat ef = MediaFormat.createVideoFormat("video/avc", outW, outH);
            ef.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            ef.setInteger(MediaFormat.KEY_BIT_RATE, (int) Math.min(bitrate, (long) Integer.MAX_VALUE));
            ef.setInteger(MediaFormat.KEY_FRAME_RATE, Math.max(1, Math.round(src.fps)));
            ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            copyColorInfo(vf, ef, outW, outH);
            try {
                encoder = MediaCodec.createEncoderByType("video/avc");
            } catch (Throwable t) {
                throw new Exception("这台设备没有 H.264 编码器：" + t);
            }
            try {
                encoder.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Throwable t) {
                // 个别编码器不认色彩标准这几个键：去掉再配一次
                MediaFormat plain = MediaFormat.createVideoFormat("video/avc", outW, outH);
                plain.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                plain.setInteger(MediaFormat.KEY_BIT_RATE, (int) Math.min(bitrate, (long) Integer.MAX_VALUE));
                plain.setInteger(MediaFormat.KEY_FRAME_RATE, Math.max(1, Math.round(src.fps)));
                plain.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                try {
                    encoder.configure(plain, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                } catch (Throwable t2) {
                    throw new Exception("H.264 编码器配置失败（" + outW + "x" + outH + "）：" + t2);
                }
            }
            encSurface = encoder.createInputSurface();
            encoder.start();

            // ---------- EGL + GL ----------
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

            surfaceTexture = new SurfaceTexture(oesTex);
            frameThread = new HandlerThread("live-frame");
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
            try {
                decoder = MediaCodec.createDecoderByType(src.mime);
            } catch (Throwable t) {
                throw new Exception("这台设备解不了 " + src.mime + "：" + t);
            }
            try {
                // 旋转只在封装里处理：解码格式去掉 rotation，避免解码器自己再转一次
                decoder.configure(plainVideoFormat(vf, src.mime, src.width, src.height), decSurface, null, 0);
            } catch (Throwable t) {
                try {
                    decoder.configure(VideoExportOrientation.codedFrames(vf), decSurface, null, 0);
                } catch (Throwable t2) {
                    throw new Exception("这个视频解不了（" + src.mime + "，可能是 10bit / 4K 设备不支持）：" + t2);
                }
            }
            try {
                decoder.start();
            } catch (Throwable t) {
                throw new Exception("解码器启动失败（" + src.mime + "，可能是 10bit / 4K 设备不支持）：" + t);
            }

            // ---------- 封装 ----------
            muxer = new MediaMuxer(dst.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            VideoExportOrientation.write(muxer, src.rotation);
            int audioMuxTrack = -1;
            if (audio != null && audio.format != null && !audio.data.isEmpty()) {
                try {
                    audioMuxTrack = muxer.addTrack(audio.format);
                } catch (Throwable t) {
                    throw new Exception("音轨写不进封装：" + t);
                }
            }
            int videoMuxTrack = -1;

            ex.selectTrack(vTrack);
            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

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
            boolean encEos = false;
            long baseUs = -1L;
            long lastRelUs = 0L;
            int frames = 0;
            ArrayList<Long> frameTimes = new ArrayList<Long>();
            long clipLenUs = Math.max(1L, endUs - startUs);

            while (!encoderDone) {
                checkCancel();

                // 1) 喂解码器输入
                if (!inputDone && !decoderDone) {
                    int in = decoder.dequeueInputBuffer(0);
                    if (in >= 0) {
                        ByteBuffer ib = decoder.getInputBuffer(in);
                        if (ib == null) throw new Exception("解码器没有给输入缓冲");
                        scratch.clear();
                        int size = ex.readSampleData(scratch, 0);
                        long sampleUs = size < 0 ? -1L : ex.getSampleTime();
                        if (size < 0 || sampleUs >= endUs) {
                            decoder.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long pts = Math.max(0L, sampleUs);
                            ib.clear();
                            if (ib.remaining() < size) {
                                throw new Exception("解码器输入缓冲太小（" + ib.remaining()
                                        + " < " + size + "）");
                            }
                            scratch.position(0);
                            scratch.limit(size);
                            ib.put(scratch);
                            decoder.queueInputBuffer(in, 0, size, pts, 0);
                            ex.advance();
                        }
                    }
                }

                // 2) 取解码输出：片段范围内的帧渲染到编码器 Surface
                if (!decoderDone) {
                    int out = decoder.dequeueOutputBuffer(dinfo, DECODE_TIMEOUT_US);
                    if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        // 没帧：继续排编码器输出
                    } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // 解码格式变化不影响导出，忽略
                    } else if (out >= 0) {
                        boolean eos = (dinfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        long pts = dinfo.presentationTimeUs;
                        if (eos) {
                            decoder.releaseOutputBuffer(out, false);
                            decoderDone = true;
                        } else if (pts < startUs) {
                            // 起点之前的帧只解不渲染
                            decoder.releaseOutputBuffer(out, false);
                        } else if (pts >= endUs) {
                            // 出了片段终点：不再渲染，直接收尾
                            decoder.releaseOutputBuffer(out, false);
                            decoderDone = true;
                        } else {
                            // ★ 输出到 Surface 时 BufferInfo.size 常常是 0，不能用 size 判断有没有画面
                            decoder.releaseOutputBuffer(out, true);
                            if (!awaitFrame()) {
                                throw new Exception("解码帧没有送达（设备可能不支持这个编码）");
                            }
                            surfaceTexture.updateTexImage();
                            surfaceTexture.getTransformMatrix(texMatrix);
                            if (baseUs < 0L) baseUs = pts;
                            long relUs = pts - baseUs;
                            if (relUs < 0L) relUs = 0L;

                            GLES30.glViewport(0, 0, outW, outH);
                            GLES30.glClearColor(0f, 0f, 0f, 1f);
                            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
                            GLES30.glUseProgram(program);
                            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
                            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
                            GLES30.glUniform1i(uOes, 0);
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

                            EGLExt.eglPresentationTimeANDROID(dpy, eglSurf, relUs * 1000L);
                            if (!EGL14.eglSwapBuffers(dpy, eglSurf)) {
                                throw new Exception("渲染到编码器失败（EGL 错误 "
                                        + EGL14.eglGetError() + "）");
                            }
                            frames++;
                            frameTimes.add(relUs);
                            lastRelUs = relUs;
                            int pct = (int) Math.min(99L, relUs * 100L / clipLenUs);
                            report(stage, "转码片段 · " + frames + " 帧", pct);
                        }
                    }
                }
                if (decoderDone && !encEos) {
                    encoder.signalEndOfInputStream();
                    encEos = true;
                }

                // 3) 排编码器输出
                while (true) {
                    int e = encoder.dequeueOutputBuffer(einfo, 0L);
                    if (e == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (e == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (muxerStarted) throw new Exception("编码器格式变化了两次");
                        videoMuxTrack = muxer.addTrack(encoder.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                        // 封装开起来之后把预先读好的音频样点一次写进去
                        writeAudio(muxer, audioMuxTrack, audio, ainfo);
                        continue;
                    }
                    if (e >= 0) {
                        ByteBuffer ob = encoder.getOutputBuffer(e);
                        boolean cfg = (einfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        if (ob != null && einfo.size > 0 && !cfg) {
                            if (!muxerStarted) {
                                // 正常不会发生（格式变化一定先到），保险起见先丢这一帧
                                Diag.log("live", "封装还没开始就来了视频样点，丢弃");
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

            if (frames <= 0) throw new Exception("所选范围内没有解出画面");
            clip.baseUs = baseUs < 0L ? startUs : baseUs;
            clip.lastRelUs = lastRelUs;
            clip.frames = frames;
            clip.frameTimesUs = new long[frameTimes.size()];
            for (int i = 0; i < frameTimes.size(); i++) clip.frameTimesUs[i] = frameTimes.get(i);
            ok = true;
            return clip;
        } catch (Exception e) {
            throw e;
        } catch (Throwable t) {
            throw new Exception("片段转码失败（" + src.mime + "）：" + t);
        } finally {
            // ---------- 收尾：无论成败都要把编解码器 / EGL / 线程放掉 ----------
            try { if (decoder != null) { try { decoder.stop(); } catch (Throwable ignored) { } decoder.release(); } } catch (Throwable ignored) { }
            try { if (encoder != null) { try { encoder.stop(); } catch (Throwable ignored) { } encoder.release(); } } catch (Throwable ignored) { }
            try { if (muxer != null) { if (muxerStarted) { try { muxer.stop(); } catch (Throwable ignored) { } } muxer.release(); } } catch (Throwable ignored) { }
            try { if (decSurface != null) decSurface.release(); } catch (Throwable ignored) { }
            try { if (surfaceTexture != null) surfaceTexture.release(); } catch (Throwable ignored) { }
            try { if (encSurface != null) encSurface.release(); } catch (Throwable ignored) { }
            try { if (frameThread != null) frameThread.quit(); } catch (Throwable ignored) { }
            try {
                if (dpy != EGL14.EGL_NO_DISPLAY && ctx != EGL14.EGL_NO_CONTEXT) {
                    if (program != 0) GLES30.glDeleteProgram(program);
                    if (oesTex != 0) {
                        int[] ids = new int[]{oesTex};
                        GLES30.glDeleteTextures(1, ids, 0);
                    }
                    EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_CONTEXT);
                    if (eglSurf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, eglSurf);
                    EGL14.eglDestroyContext(dpy, ctx);
                }
            } catch (Throwable ignored) { }
            try { ex.release(); } catch (Throwable ignored) { }
            if (!ok) {
                try { if (dst.exists()) dst.delete(); } catch (Throwable ignored) { }
            }
        }
    }

    /** 把预先读好的音频样点按顺序写进封装。 */
    private static void writeAudio(MediaMuxer muxer, int track, AudioClip audio,
                                   MediaCodec.BufferInfo info) throws Exception {
        if (track < 0 || audio == null) return;
        for (int i = 0; i < audio.data.size(); i++) {
            byte[] data = audio.data.get(i);
            long[] meta = audio.meta.get(i);
            ByteBuffer bb = ByteBuffer.wrap(data);
            info.set(0, data.length, meta[0], (int) meta[1]);
            muxer.writeSampleData(track, bb, info);
        }
    }

    // ==================== 音频 ====================

    /**
     * 取片段范围内的原声：源样点是 AAC 就直接透传（裁剪到片段范围、时间戳减去片段起点、
     * 丢弃起点之前的样点），其它编码转成 AAC。片段内没有样点时返回 null。
     */
    private AudioClip buildAudio(File src, long startUs, long endUs) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(src.getAbsolutePath());
            int aTrack = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) { aTrack = i; break; }
            }
            if (aTrack < 0) return null;
            ex.selectTrack(aTrack);
            MediaFormat af = ex.getTrackFormat(aTrack);
            String am = af.getString(MediaFormat.KEY_MIME);
            if (am == null) return null;
            if ("audio/mp4a-latm".equals(am) || "audio/mpeg".equals(am)) {
                AudioClip clip = readAudioSamples(ex, af, startUs, endUs);
                if (clip != null && !clip.data.isEmpty()) return clip;
                Diag.log("live", "音频编码 " + am + " 透传没取到样点");
                return null;
            }
            Diag.log("live", "音频编码 " + am + " 不透传，转码成 AAC");
            return transcodeAudio(ex, af, am, startUs, endUs);
        } catch (Exception e) {
            throw e;
        } catch (Throwable t) {
            throw new Exception("读取音轨失败：" + t);
        } finally {
            try { ex.release(); } catch (Throwable ignored) { }
        }
    }

    /** 透传：只留 [startUs, endUs) 内的样点，时间戳减去片段起点，保证非负且不乱序。 */
    private AudioClip readAudioSamples(MediaExtractor ex, MediaFormat af, long startUs, long endUs) {
        AudioClip clip = new AudioClip();
        clip.format = af;
        int maxInput = intOf(af, MediaFormat.KEY_MAX_INPUT_SIZE, 0);
        ByteBuffer buf = ByteBuffer.allocate(Math.max(256 * 1024, maxInput));
        try {
            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        } catch (Throwable t) {
            Diag.log("live", "音轨定位失败：" + t);
            return null;
        }
        long lastRel = -1L;
        while (true) {
            buf.clear();
            int size = ex.readSampleData(buf, 0);
            if (size < 0) break;
            long pts = ex.getSampleTime();
            int flags = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            if (pts >= endUs) break;
            if (pts >= startUs) {
                long rel = pts - startUs;
                // 起点之前的样点已经丢掉；再兜一层，保证不写负时间戳、不写乱序
                if (rel > lastRel && size > 0) {
                    byte[] copy = new byte[size];
                    buf.position(0);
                    buf.limit(size);
                    buf.get(copy);
                    clip.data.add(copy);
                    clip.meta.add(new long[]{rel, flags});
                    lastRel = rel;
                }
            }
            ex.advance();
        }
        return clip;
    }

    /** 源音频不是 AAC 时：解码 → AAC 编码，时间戳同样换算到片段内。 */
    private AudioClip transcodeAudio(MediaExtractor ex, MediaFormat af, String mime,
                                     long startUs, long endUs) throws Exception {
        int sampleRate = intOf(af, MediaFormat.KEY_SAMPLE_RATE, 0);
        int channels = intOf(af, MediaFormat.KEY_CHANNEL_COUNT, 0);
        if (sampleRate <= 0 || channels <= 0) throw new Exception("音轨参数读不出来，无法转码音频");
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        try {
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(af, null, null, 0);
            decoder.start();

            long srcBitrate = longOf(af, MediaFormat.KEY_BIT_RATE, 0L);
            long bitrate = srcBitrate > 0L ? srcBitrate : 128000L;
            if (bitrate < 96000L) bitrate = 96000L;
            if (bitrate > 256000L) bitrate = 256000L;
            MediaFormat ef = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels);
            ef.setInteger(MediaFormat.KEY_BIT_RATE, (int) bitrate);
            ef.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            encoder = MediaCodec.createEncoderByType("audio/mp4a-latm");
            encoder.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            AudioClip clip = new AudioClip();
            MediaCodec.BufferInfo dinfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo einfo = new MediaCodec.BufferInfo();
            ByteBuffer scratch = ByteBuffer.allocate(Math.max(256 * 1024, intOf(af, MediaFormat.KEY_MAX_INPUT_SIZE, 0)));
            ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

            boolean inputDone = false;
            boolean decoderDone = false;
            boolean encoderDone = false;
            boolean encEos = false;
            long lastRel = -1L;

            while (!encoderDone) {
                checkCancel();
                if (!inputDone && !decoderDone) {
                    int in = decoder.dequeueInputBuffer(0);
                    if (in >= 0) {
                        ByteBuffer ib = decoder.getInputBuffer(in);
                        scratch.clear();
                        int size = ex.readSampleData(scratch, 0);
                        long sampleUs = size < 0 ? -1L : ex.getSampleTime();
                        if (size < 0 || sampleUs >= endUs) {
                            decoder.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long pts = Math.max(0L, sampleUs);
                            if (ib != null && ib.remaining() >= size) {
                                scratch.position(0);
                                scratch.limit(size);
                                ib.clear();
                                ib.put(scratch);
                                decoder.queueInputBuffer(in, 0, size, pts, 0);
                            } else {
                                // 缓冲放不下这个样点：丢一个空的，别把封装搞乱
                                decoder.queueInputBuffer(in, 0, 0, pts, 0);
                            }
                            ex.advance();
                        }
                    }
                }

                if (!decoderDone) {
                    int out = decoder.dequeueOutputBuffer(dinfo, DECODE_TIMEOUT_US);
                    if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        // 没数据
                    } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // PCM 格式变化不影响，编码器按源采样率 / 声道数配的
                    } else if (out >= 0) {
                        boolean eos = (dinfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        if (!eos) {
                            long pts = dinfo.presentationTimeUs;
                            ByteBuffer ob = decoder.getOutputBuffer(out);
                            if (pts >= startUs && pts < endUs && ob != null && dinfo.size > 0) {
                                long rel = pts - startUs;
                                if (rel > lastRel) {
                                    int in2 = encoder.dequeueInputBuffer(5000L);
                                    if (in2 >= 0) {
                                        ByteBuffer eb = encoder.getInputBuffer(in2);
                                        ob.position(dinfo.offset);
                                        ob.limit(dinfo.offset + dinfo.size);
                                        if (eb != null && eb.remaining() >= dinfo.size) {
                                            eb.clear();
                                            eb.put(ob);
                                            encoder.queueInputBuffer(in2, 0, dinfo.size, rel, 0);
                                        } else {
                                            encoder.queueInputBuffer(in2, 0, 0, rel, 0);
                                        }
                                        lastRel = rel;
                                    }
                                }
                            }
                        } else {
                            decoderDone = true;
                        }
                        decoder.releaseOutputBuffer(out, false);
                    }
                }
                if (decoderDone && !encEos) {
                    int in2 = encoder.dequeueInputBuffer(5000L);
                    if (in2 >= 0) {
                        encoder.queueInputBuffer(in2, 0, 0, Math.max(0L, lastRel),
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        encEos = true;
                    }
                }

                while (true) {
                    int e = encoder.dequeueOutputBuffer(einfo, 0L);
                    if (e == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (e == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        clip.format = encoder.getOutputFormat();
                        continue;
                    }
                    if (e >= 0) {
                        boolean cfg = (einfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        ByteBuffer ob = encoder.getOutputBuffer(e);
                        if (ob != null && einfo.size > 0 && !cfg && einfo.presentationTimeUs >= 0L) {
                            byte[] copy = new byte[einfo.size];
                            ob.position(einfo.offset);
                            ob.limit(einfo.offset + einfo.size);
                            ob.get(copy);
                            clip.data.add(copy);
                            clip.meta.add(new long[]{einfo.presentationTimeUs,
                                    (einfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                            ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0});
                        }
                        encoder.releaseOutputBuffer(e, false);
                        if ((einfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true;
                            break;
                        }
                    }
                }
            }
            if (clip.format == null || clip.data.isEmpty()) return null;
            return clip;
        } catch (Exception e) {
            throw e;
        } catch (Throwable t) {
            throw new Exception("音频转码失败（" + mime + "）：" + t);
        } finally {
            try { if (decoder != null) { try { decoder.stop(); } catch (Throwable ignored) { } decoder.release(); } } catch (Throwable ignored) { }
            try { if (encoder != null) { try { encoder.stop(); } catch (Throwable ignored) { } encoder.release(); } } catch (Throwable ignored) { }
        }
    }

    // ==================== 封面 ====================

    /** 取原视频 coverUs 那一帧，按旋转与长边上限整理好，编码成 JPEG。 */
    private byte[] grabCover(File src, long coverUs, SrcInfo info, int maxLongSide) throws Exception {
        Bitmap bmp;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(src.getAbsolutePath());
            bmp = mmr.getFrameAtTime(coverUs, MediaMetadataRetriever.OPTION_CLOSEST);
            if (bmp == null) {
                bmp = mmr.getFrameAtTime(coverUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            }
        } catch (Throwable t) {
            throw new Exception("取封面帧失败：" + t);
        } finally {
            try { mmr.release(); } catch (Throwable ignored) { }
        }
        if (bmp == null) throw new Exception("取不到封面帧");

        Bitmap cur = bmp;
        try {
            int bw = cur.getWidth();
            int bh = cur.getHeight();
            // MediaMetadataRetriever 多数机型已经按旋转摆正；只有返回的还是编码方向的尺寸时才自己转
            boolean quarter = info.rotation == 90 || info.rotation == 270;
            boolean needRotate = quarter && info.width != info.height
                    && bw == info.width && bh == info.height;
            if (needRotate) {
                Matrix m = new Matrix();
                m.postRotate(info.rotation);
                Bitmap r = Bitmap.createBitmap(cur, 0, 0, bw, bh, m, true);
                if (r != null && r != cur) {
                    if (cur != bmp) cur.recycle();
                    cur = r;
                }
            }
            int tw = cur.getWidth();
            int th = cur.getHeight();
            if (maxLongSide > 0) {
                int longSide = Math.max(tw, th);
                if (longSide > maxLongSide) {
                    double s = maxLongSide / (double) longSide;
                    int dw = Math.max(1, (int) Math.round(tw * s));
                    int dh = Math.max(1, (int) Math.round(th * s));
                    Bitmap sc = Bitmap.createScaledBitmap(cur, dw, dh, true);
                    if (sc != null && sc != cur) {
                        if (cur != bmp) cur.recycle();
                        cur = sc;
                    }
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (!cur.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, bos)) {
                throw new Exception("封面编码成 JPEG 失败");
            }
            byte[] out = bos.toByteArray();
            if (out.length < 4) throw new Exception("封面编码成 JPEG 失败");
            return out;
        } finally {
            if (cur != bmp) cur.recycle();
            bmp.recycle();
        }
    }

    // ==================== Motion Photo 合成 ====================

    /** 只接收本流程由 Bitmap 新编码的封面（没有原片的 Exif / XMP）。 */
    void writeAndroidPhoto(File dst, byte[] jpeg, File mp4, long coverUs, Stage stage) throws Exception {
        long length = mp4.length();
        if (length <= 0L) throw new Exception("片段文件是空的");
        // 旧版 ExoPlayer 先找 Exif，再找 XMP；新版 Media3 会扫描所有 APP1。
        byte[] xmp = buildApp1(buildXmp(length, coverUs));
        byte[] exif = orientationExif();
        report(stage, "写入文件…", 0);
        writeMotionPhoto(dst, jpeg, exif, xmp, null, mp4, length, stage);
        checkCancel();
        if (dst.length() != jpeg.length + exif.length + xmp.length + length)
            throw new Exception("合成文件长度与预期不符");
        verifyMotionPhoto(dst, length, coverUs);
    }

    /** 华为/荣耀原生动态照片：JPEG + MP4 + 60 字节尾标（版本/帧号、播放区间、LIVE_视频长度）。 */
    void writeHuaweiPhoto(File dst, byte[] jpeg, File mp4, long coverUs, long[] frameTimesUs, int frames,
                          Stage stage) throws Exception {
        long length = mp4.length();
        if (length <= 0L) throw new Exception("片段文件是空的");
        byte[] exif = orientationExif();
        byte[] trailer = buildHuaweiTrailer(length, coverUs, frameTimesUs, frames);
        report(stage, "写入文件…", 0);
        writeMotionPhoto(dst, jpeg, exif, null, trailer, mp4, length, stage);
        checkCancel();
        if (dst.length() != jpeg.length + exif.length + length + trailer.length)
            throw new Exception("合成文件长度与预期不符");
        verifyHuaweiPhoto(dst, length, coverUs);
    }

    /** 与 OpenHarmony MovingPhotoFileUtils::MergeFile / WriteExtraData 相同：3 个 20 字节 ASCII 尾部字段。 */
    static byte[] buildHuaweiTrailer(long videoLen, long coverRelUs, long[] frameTimesUs, int frames) throws Exception {
        if (frames <= 0) throw new Exception("动态片段没有画面");
        int bestIndex = 0;
        long bestDelta = Long.MAX_VALUE;
        if (frameTimesUs != null && frameTimesUs.length > 0) {
            for (int i = 0; i < frameTimesUs.length; i++) {
                long delta = Math.abs(frameTimesUs[i] - coverRelUs);
                if (delta < bestDelta) { bestDelta = delta; bestIndex = i; }
            }
            bestIndex = Math.max(0, Math.min(frames - 1, bestIndex));
        }
        long ms = Math.max(0L, coverRelUs / 1000L);
        String play = ms < 600L ? "0:" + ms : (ms - 600L) + ":" + ms;
        long liveSize = videoLen + 20L;
        byte[] out = new byte[60];
        putAsciiPadded(out, 0, "v3_f" + bestIndex);
        putAsciiPadded(out, 20, play);
        putAsciiPadded(out, 40, "LIVE_" + liveSize);
        return out;
    }

    private static void putAsciiPadded(byte[] dst, int offset, String value) throws Exception {
        if (value.length() > 20) throw new Exception("华为动态照片尾标字段过长：" + value);
        for (int i = 0; i < 20; i++) {
            dst[offset + i] = (byte) (i < value.length() ? value.charAt(i) : ' ');
        }
    }

    /** JPEG 封面像素已经摆正。标准大端 TIFF，IFD0 只声明 Orientation=1，不伪造机型或拍摄信息。 */
    private static byte[] orientationExif() {
        ByteBuffer out = ByteBuffer.allocate(36).order(ByteOrder.BIG_ENDIAN);
        out.putShort((short) 0xFFE1).putShort((short) 34);
        out.putInt(0x45786966).putShort((short) 0); // Exif\0\0
        out.putShort((short) 0x4D4D).putShort((short) 42).putInt(8);
        out.putShort((short) 1); // IFD0: one entry
        out.putShort((short) 0x0112).putShort((short) 3).putInt(1);
        out.putShort((short) 1).putShort((short) 0).putInt(0);
        return out.array();
    }

    /**
     * 两套元数据一起写（旧版 MicroVideo + 新版 MotionPhoto / Container），
     * 数值都按实际文件算：偏移量 = 从文件末尾往回数到 MP4 起始位置的字节数。
     */
    private static byte[] buildXmp(long mp4Len, long coverRelUs) {
        String s = "<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n"
                + "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n"
                + " <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n"
                + "  <rdf:Description rdf:about=\"\""
                + " xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\""
                + " xmlns:Container=\"http://ns.google.com/photos/1.0/container/\""
                + " xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\""
                + " GCamera:MicroVideo=\"1\""
                + " GCamera:MicroVideoVersion=\"1\""
                + " GCamera:MicroVideoOffset=\"" + mp4Len + "\""
                + " GCamera:MicroVideoPresentationTimestampUs=\"" + coverRelUs + "\""
                + " GCamera:MotionPhoto=\"1\""
                + " GCamera:MotionPhotoVersion=\"1\""
                + " GCamera:MotionPhotoPresentationTimestampUs=\"" + coverRelUs + "\">\n"
                + "   <Container:Directory>\n"
                + "    <rdf:Seq>\n"
                + "     <rdf:li rdf:parseType=\"Resource\">\n"
                + "      <Container:Item Item:Mime=\"image/jpeg\" Item:Semantic=\"Primary\" Item:Length=\"0\"/>\n"
                + "     </rdf:li>\n"
                + "     <rdf:li rdf:parseType=\"Resource\">\n"
                + "      <Container:Item Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\" Item:Length=\""
                + mp4Len + "\"/>\n"
                + "     </rdf:li>\n"
                + "    </rdf:Seq>\n"
                + "   </Container:Directory>\n"
                + "  </rdf:Description>\n"
                + " </rdf:RDF>\n"
                + "</x:xmpmeta>\n"
                + "<?xpacket end=\"w\"?>";
        try {
            return s.getBytes("UTF-8");
        } catch (Throwable t) {
            // UTF-8 一定可用，兜底走平台默认编码
            return s.getBytes();
        }
    }

    /** 把 XMP 包成一个 APP1 段（FFE1 + 长度 + 命名空间前缀 + 0 字节 + XMP）。 */
    private static byte[] buildApp1(byte[] xmp) throws Exception {
        byte[] ns;
        try {
            ns = XMP_NS.getBytes("UTF-8");
        } catch (Throwable t) {
            ns = XMP_NS.getBytes();
        }
        int payload = ns.length + 1 + xmp.length;
        int segLen = payload + 2;
        if (segLen > 0xFFFF) throw new Exception("XMP 元数据太长，塞不进 APP1 段");
        byte[] out = new byte[2 + segLen];
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xE1;
        out[2] = (byte) ((segLen >> 8) & 0xFF);
        out[3] = (byte) (segLen & 0xFF);
        System.arraycopy(ns, 0, out, 4, ns.length);
        out[4 + ns.length] = 0;
        System.arraycopy(xmp, 0, out, 5 + ns.length, xmp.length);
        return out;
    }

    /**
     * 写合成文件：SOI → 可选 JFIF APP0 → Exif APP1 → XMP APP1 → JPEG 剩余部分 → MP4。
     */
    private void writeMotionPhoto(File dst, byte[] coverJpeg, byte[] exif, byte[] app1, byte[] trailer,
                                  File mp4, long mp4Len, Stage stage) throws Exception {
        if (coverJpeg.length < 4 || (coverJpeg[0] & 0xFF) != 0xFF || (coverJpeg[1] & 0xFF) != 0xD8
                || (coverJpeg[coverJpeg.length - 2] & 255) != 255 || (coverJpeg[coverJpeg.length - 1] & 255) != 217) {
            throw new Exception("封面 JPEG 数据不对");
        }
        int header = 2;
        if (coverJpeg.length >= 6 && (coverJpeg[2] & 255) == 255 && (coverJpeg[3] & 255) == 224) {
            int size = ((coverJpeg[4] & 255) << 8) | (coverJpeg[5] & 255);
            if (size < 2 || size + 4 > coverJpeg.length - 2) throw new Exception("封面 APP0 长度异常");
            header = size + 4;
        }
        FileOutputStream fos = new FileOutputStream(dst);
        FileInputStream fis = null;
        try {
            fos.write(coverJpeg, 0, header);
            fos.write(exif);
            if (app1 != null) fos.write(app1);
            fos.write(coverJpeg, header, coverJpeg.length - header);
            fis = new FileInputStream(mp4);
            byte[] buf = new byte[64 * 1024];
            long copied = 0L;
            int n;
            while ((n = fis.read(buf)) > 0) {
                checkCancel();
                fos.write(buf, 0, n);
                copied += n;
                if (mp4Len > 0L) {
                    report(stage, "写入文件…", (int) Math.min(99L, copied * 100L / mp4Len));
                } else {
                    report(stage, "写入文件…", -1);
                }
            }
            if (copied != mp4Len) throw new Exception("片段文件长度对不上（" + copied + " != " + mp4Len + "）");
            if (trailer != null) fos.write(trailer);
            fos.flush();
        } finally {
            try { if (fis != null) fis.close(); } catch (Throwable ignored) { }
            try { fos.close(); } catch (Throwable ignored) { }
        }
    }

    /** 直接探测成品里的视频轨，拒绝只有 ftyp 或只有一帧的文件。 */
    static void verifyMotionPhoto(File f, long length, long coverUs) throws Exception {
        verifyVideoBlock(f, f.length() - length, length, coverUs);
    }

    /** 华为尾标用 open/read(-60, SEEK_END) 判定；之后校验 LIVE_ 长度、版本/播放标签与内嵌 MP4。 */
    static void verifyHuaweiPhoto(File f, long expectedVideoLen, long coverUs) throws Exception {
        long total = f.length();
        if (total <= 60L) throw new Exception("华为动态照片太短");
        byte[] tail = new byte[60];
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(total - 60L);
            raf.readFully(tail);
        }
        String version = new String(tail, 0, 20, "US-ASCII");
        String play = new String(tail, 20, 20, "US-ASCII");
        String live = new String(tail, 40, 20, "US-ASCII");
        if (!live.startsWith("LIVE_")) throw new Exception("华为动态照片缺少 LIVE_ 尾标");
        long liveSize;
        try { liveSize = Long.parseLong(live.substring(5).trim()); }
        catch (Throwable t) { throw new Exception("华为动态照片 LIVE_ 长度无效"); }
        if (expectedVideoLen > 0L && liveSize != expectedVideoLen + 20L)
            throw new Exception("华为动态照片 LIVE_ 长度与视频长度对不上");
        if (!version.trim().matches("v[1-6]_f\\d+(_[cn])?"))
            throw new Exception("华为动态照片版本标签无效：" + version.trim());
        if (!play.trim().matches("\\d+:\\d+"))
            throw new Exception("华为动态照片播放区间标签无效：" + play.trim());
        long start = total - liveSize - 40L;
        long videoLen = total - start - 60L;
        verifyVideoBlock(f, start, videoLen, coverUs);
    }

    private static void verifyVideoBlock(File f, long start, long length, long coverUs) throws Exception {
        if (length < 8 || start < 2L) throw new Exception("动态照片偏移量异常");
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(start - 2);
            if (raf.readUnsignedShort() != 0xFFD9) throw new Exception("封面与视频边界异常");
            raf.seek(start + 4);
            if (raf.readInt() != 0x66747970) throw new Exception("动态照片偏移量没指到 MP4 起始位置");
            MediaExtractor media = new MediaExtractor();
            try {
                media.setDataSource(raf.getFD(), start, length);
                for (int i = 0; i < media.getTrackCount(); i++) {
                    MediaFormat fmt = media.getTrackFormat(i);
                    if (!"video/avc".equals(fmt.getString(MediaFormat.KEY_MIME))) continue;
                    media.selectTrack(i);
                    long duration = longOf(fmt, MediaFormat.KEY_DURATION, 0L);
                    if (coverUs < 0 || coverUs >= duration) throw new Exception("动态照片封面时间超出片段范围");
                    if (media.getSampleTime() >= 0 && media.advance() && media.getSampleTime() >= 0) return;
                    break;
                }
                throw new Exception("动态照片缺少可播放的视频片段");
            } finally { media.release(); }
        }
    }

    /** Android 文件名以 MP.jpg 结尾；华为/荣耀用 LIVE.jpg；Apple 用 APPLE.JPG + APPLE.MOV + .pvt.zip。 */
    static File pickOutFile(File dir, String srcName) {
        return pickOutFile(dir, srcName, Options.FORMAT_ANDROID);
    }

    static File pickOutFile(File dir, String srcName, int format) {
        String base = srcName;
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        if (base.trim().isEmpty() || Character.isWhitespace(base.charAt(0)) || base.startsWith(".")) base = "IMG_" + base;
        boolean apple = format == Options.FORMAT_APPLE;
        String tag = format == Options.FORMAT_APPLE ? "_APPLE" : (format == Options.FORMAT_HUAWEI ? "_LIVE" : "_MP");
        String ext = apple ? ".JPG" : ".jpg";
        File f = new File(dir, base + tag + ext);
        if (outputExists(f, format)) {
            String stamp = new SimpleDateFormat("HHmmss", Locale.US).format(new Date());
            f = new File(dir, base + "_" + stamp + tag + ext);
            int n = 1;
            while (outputExists(f, format)) {
                f = new File(dir, base + "_" + stamp + "_" + n + tag + ext);
                n++;
            }
        }
        return f;
    }

    private static boolean outputExists(File main, int format) {
        if (main.exists()) return true;
        if (format != Options.FORMAT_APPLE) return false;
        String n = main.getName();
        String stem = n.substring(0, n.length() - 4);
        File dir = main.getParentFile();
        return new File(dir, stem + ".MOV").exists() || new File(dir, stem + ".pvt.zip").exists();
    }

    private static int[] jpegDimensions(byte[] jpeg) throws Exception {
        int pos = 2;
        while (pos + 4 <= jpeg.length && (jpeg[pos] & 255) == 0xFF) {
            int m = jpeg[pos + 1] & 255;
            if (m == 0xD8 || m == 0x01 || (m >= 0xD0 && m <= 0xD7)) { pos += 2; continue; }
            int len = ((jpeg[pos + 2] & 255) << 8) | (jpeg[pos + 3] & 255);
            if (len < 2 || pos + 2 + len > jpeg.length) break;
            if ((m >= 0xC0 && m <= 0xC3) || (m >= 0xC5 && m <= 0xC7) || (m >= 0xC9 && m <= 0xCB) || (m >= 0xCD && m <= 0xCF)) {
                if (pos + 9 > jpeg.length) break;
                int h = ((jpeg[pos + 5] & 255) << 8) | (jpeg[pos + 6] & 255);
                int w = ((jpeg[pos + 7] & 255) << 8) | (jpeg[pos + 8] & 255);
                if (w > 0 && h > 0) return new int[]{w, h};
            }
            if (m == 0xDA) break;
            pos += 2 + len;
        }
        throw new Exception("读不到封面 JPEG 尺寸");
    }

    private static byte[] readAllBytes(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static void writeBytes(File file, byte[] data) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(data); }
    }

    // ==================== GL 资源 ====================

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

    private static FloatBuffer directFloats(float[] src) {
        ByteBuffer bb = ByteBuffer.allocateDirect(src.length * 4).order(ByteOrder.nativeOrder());
        FloatBuffer fb = bb.asFloatBuffer();
        fb.put(src);
        fb.position(0);
        return fb;
    }

    // ==================== 杂项 ====================

    /** 取消检查：cancel() 之后尽快退出。 */
    private void checkCancel() throws Exception {
        if (cancelled) throw new Exception("已取消");
    }

    /** 等 SurfaceTexture 收到新帧（回调线程会 notify）。 */
    private boolean awaitFrame() throws InterruptedException {
        synchronized (frameLock) {
            long deadline = System.currentTimeMillis() + FRAME_WAIT_MS;
            while (!frameReady) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0L) return false;
                frameLock.wait(left);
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

    /**
     * 把原片的色彩标准 / 范围 / 传递特性抄给编码器；输出固定 8bit SDR，
     * 遇到 BT2020 / HDR 传递特性一律退回按分辨率给的通用默认，免得 8bit H.264 带上设备不认的标记。
     */
    private static void copyColorInfo(MediaFormat from, MediaFormat to, int w, int h) {
        try {
            int std = intOf(from, MediaFormat.KEY_COLOR_STANDARD, -1);
            if (std != MediaFormat.COLOR_STANDARD_BT601_NTSC
                    && std != MediaFormat.COLOR_STANDARD_BT601_PAL
                    && std != MediaFormat.COLOR_STANDARD_BT709) {
                std = (w >= 1280 || h >= 720)
                        ? MediaFormat.COLOR_STANDARD_BT709
                        : MediaFormat.COLOR_STANDARD_BT601_NTSC;
            }
            to.setInteger(MediaFormat.KEY_COLOR_STANDARD, std);
            int range = intOf(from, MediaFormat.KEY_COLOR_RANGE, -1);
            if (range != MediaFormat.COLOR_RANGE_FULL && range != MediaFormat.COLOR_RANGE_LIMITED) {
                range = MediaFormat.COLOR_RANGE_LIMITED;
            }
            to.setInteger(MediaFormat.KEY_COLOR_RANGE, range);
            int tr = intOf(from, MediaFormat.KEY_COLOR_TRANSFER, -1);
            if (tr == MediaFormat.COLOR_TRANSFER_LINEAR || tr == MediaFormat.COLOR_TRANSFER_SDR_VIDEO) {
                to.setInteger(MediaFormat.KEY_COLOR_TRANSFER, tr);
            }
        } catch (Throwable ignored) {
            // 个别机型不认这些键：外层会在 configure 失败时去掉重试
        }
    }

    /** 精简版视频格式（只留解码必需的信息，去掉 rotation 等提示键）。 */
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
