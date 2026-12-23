package com.fish.lumixhub;

import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import java.io.File;
import java.nio.ByteBuffer;

/** Android device test. Run via app_process with test dex + app APK, passing a fresh scratch directory.
 *  Compare actual displayed pixels: the broken output still has the correct MP4 rotation and size. */
public final class VideoExportRotationTest {
    private static final int FPS = 20;
    private static final long US = 1_000_000L;
    private static File dir;
    private static int failures;

    // Unequal corner luminances identify the orientation. The black square checks the aspect ratio.
    private static File source(String id, int w, int h, int degrees) throws Exception {
        File file = new File(dir, id + ".mp4");
        MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, 2500000);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec codec = MediaCodec.createEncoderByType("video/avc");
        MediaMuxer mux = new MediaMuxer(file.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try {
            mux.setOrientationHint(degrees);
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            int track = -1, frame = 0;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long deadline = android.os.SystemClock.elapsedRealtime() + 20000;
            while (true) {
                if (android.os.SystemClock.elapsedRealtime() > deadline) throw new AssertionError("source timeout");
                int i = frame <= FPS ? codec.dequeueInputBuffer(10000) : -1;
                if (i >= 0) {
                    boolean eos = frame == FPS;
                    if (!eos) {
                        Image image = codec.getInputImage(i);
                        int radius = Math.min(w, h) / 8;
                        for (int p = 0; p < 3; p++) {
                            Image.Plane plane = image.getPlanes()[p];
                            ByteBuffer buf = plane.getBuffer();
                            int stride = plane.getRowStride(), step = plane.getPixelStride();
                            for (int y = 0; y < (p == 0 ? h : h / 2); y++) {
                                for (int x = 0; x < (p == 0 ? w : w / 2); x++) {
                                    int luma = 55 + (x >= w / 2 ? 54 : 0) + (y >= h / 2 ? 108 : 0);
                                    if (Math.abs(x - w / 2) < radius && Math.abs(y - h / 2) < radius) luma = 16;
                                    buf.put(y * stride + x * step, (byte) (p == 0 ? luma : 128));
                                }
                            }
                        }
                    }
                    codec.queueInputBuffer(i, 0, eos ? 0 : w * h * 3 / 2, frame * US / FPS,
                            eos ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                    frame++;
                }
                int o = codec.dequeueOutputBuffer(info, 10000);
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = mux.addTrack(codec.getOutputFormat());
                    mux.start();
                } else if (o >= 0) {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0)
                        mux.writeSampleData(track, codec.getOutputBuffer(o), info);
                    codec.releaseOutputBuffer(o, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            mux.stop();
        } finally { codec.release(); mux.release(); }
        return file;
    }

    private static Bitmap display(File f, long time) throws Exception {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        // The file-descriptor overload may require a running Application on Android 12.
        try (java.io.RandomAccessFile in = new java.io.RandomAccessFile(f, "r")) {
            r.setDataSource(new android.media.MediaDataSource() {
                public synchronized int readAt(long pos, byte[] buf, int offset, int size) throws java.io.IOException {
                    in.seek(pos);
                    return in.read(buf, offset, size);
                }
                public long getSize() throws java.io.IOException { return in.length(); }
                public void close() { }
            });
            Bitmap b = r.getFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST);
            if (b == null) throw new AssertionError("missing frame: " + f);
            return b;
        } finally { r.release(); }
    }

    private static int[] corners(Bitmap b) {
        int[] levels = new int[4];
        for (int i = 0; i < 4; i++) levels[i] = b.getPixel(b.getWidth() * (1 + 2 * (i % 2)) / 4,
                b.getHeight() * (1 + 2 * (i / 2)) / 4) & 255;
        return levels;
    }

    private static int blackSpan(Bitmap b, boolean horizontal) {
        int x = b.getWidth() / 2, y = b.getHeight() / 2, n = 0;
        for (int i = 0; i < (horizontal ? b.getWidth() : b.getHeight()); i++)
            if ((b.getPixel(horizontal ? i : x, horizontal ? y : i) & 255) < 22) n++;
        return n;
    }

    private static void check(File ref, File out, int w, int h, long time) throws Exception {
        Bitmap a = display(ref, time), b = display(out, time);
        int[] before = corners(a), after = corners(b);
        int sx = blackSpan(b, true), sy = blackSpan(b, false);
        boolean ok = b.getWidth() == w && b.getHeight() == h && Math.abs(sx - sy) <= 5
                && Math.abs(sx - Math.min(w, h) / 4) <= 5;
        for (int i = 0; i < 4; i++) ok &= Math.abs(before[i] - after[i]) < 22;
        System.out.println((ok ? "PASS " : "FAIL ") + out.getName() + " @" + time + " "
                + b.getWidth() + "x" + b.getHeight() + " square=" + sx + "x" + sy + " corners="
                + java.util.Arrays.toString(before) + " -> " + java.util.Arrays.toString(after));
        a.recycle(); b.recycle();
        if (!ok) failures++;
    }

    private static File edit(String id, File src, VideoEditExport.Options opt) throws Exception {
        File dst = new File(dir, id + ".mp4");
        if (opt.segments.isEmpty()) opt.segments.add(new VideoEditExport.Segment(0, US));
        new VideoEditExport().run(src, opt, dst, null);
        return dst;
    }

    public static void main(String[] args) {
        try { run(args[0]); }
        catch (Throwable t) { t.printStackTrace(System.out); System.exit(1); }
    }

    private static void run(String path) throws Exception {
        dir = new File(path);
        if (!dir.mkdir()) throw new AssertionError("Use a new directory for each run");
        for (int r : new int[]{0, 90, 180, 270}) {
            File src = source("source" + r, 576, 384, r);
            File dst = edit("edit" + r, src, new VideoEditExport.Options());
            check(src, dst, r % 180 == 0 ? 576 : 384, r % 180 == 0 ? 384 : 576, 250000);
        }
        File portrait = source("native", 384, 576, 0);
        check(portrait, edit("native-edit", portrait, new VideoEditExport.Options()), 384, 576, 250000);
        File right = new File(dir, "source90.mp4"), left = new File(dir, "source270.mp4");
        File lut = new File(dir, "lut.mp4");
        new VideoLutExport().run(left, StudioLook.identity(), 1f, lut, null);
        check(left, lut, 384, 576, 250000);
        VideoEditExport.Options mix = new VideoEditExport.Options();
        mix.overlays.add(VideoEditModel.createOverlay(left.getPath(), "overlay", 576, 384, 270, US, US, 0));
        check(left, edit("overlay", portrait, mix), 384, 576, 250000);
        VideoEditExport.Options dissolve = new VideoEditExport.Options();
        dissolve.segments.add(new VideoEditExport.Segment(0, US / 2));
        dissolve.segments.add(new VideoEditExport.Segment(US / 2, US));
        dissolve.transitions.add(new VideoMotion.Transition(VideoMotion.TR_DISSOLVE, 400000));
        File transition = edit("transition", right, dissolve);
        check(right, transition, 384, 576, 450000);
        check(right, transition, 384, 576, 550000);
        File wide = source("wide", 1600, 900, 90);
        ContextWrapper scratch = new ContextWrapper(null) {
            @Override public File getFilesDir() { return dir; }
        };
        File rotatedCache = new File(VideoProxy.dir(scratch), VideoProxy.key(wide) + ".mp4");
        File nativeCache = new File(VideoProxy.dir(scratch), VideoProxy.key(portrait) + ".mp4");
        java.nio.file.Files.copy(wide.toPath(), rotatedCache.toPath());
        java.nio.file.Files.copy(portrait.toPath(), nativeCache.toPath());
        if (VideoProxy.existing(scratch, wide) != null || !nativeCache.equals(VideoProxy.existing(scratch, portrait)))
            throw new AssertionError("legacy cache selection");
        File proxy = VideoProxy.generate(scratch, wide, null, null);
        if (rotatedCache.exists() || !proxy.equals(VideoProxy.existing(scratch, wide)) || !nativeCache.isFile())
            throw new AssertionError("proxy replacement");
        System.out.println("PASS legacy cache + replacement");
        check(wide, proxy, 720, 1280, 250000);
        check(wide, edit("proxy-edit", proxy, new VideoEditExport.Options()), 720, 1280, 250000);
        MediaFormat srcFormat = MediaFormat.createVideoFormat("video/avc", 576, 384);
        srcFormat.setInteger(MediaFormat.KEY_ROTATION, 270);
        srcFormat.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
        MediaFormat coded = VideoExportOrientation.codedFrames(srcFormat);
        if (srcFormat.getInteger(MediaFormat.KEY_ROTATION) != 270 || coded.containsKey(MediaFormat.KEY_ROTATION)
                || coded.getInteger(MediaFormat.KEY_COLOR_STANDARD) != MediaFormat.COLOR_STANDARD_BT709)
            throw new AssertionError("wrong decoder metadata");
        System.out.println("PASS original format + decoder color metadata");
        MediaFormat hevcFormat = MediaFormat.createVideoFormat("video/hevc", 576, 384);
        if (new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
                .findEncoderForFormat(hevcFormat) != null) {
            VideoEditExport.Options hevc = new VideoEditExport.Options();
            hevc.hevc = true;
            hevc.lut = StudioLook.identity();
            check(right, edit("hevc-lut", right, hevc), 384, 576, 250000);
        } else System.out.println("SKIP HEVC encoder unavailable");
        if (failures > 0) throw new AssertionError(failures + " orientation checks failed");
    }
}
