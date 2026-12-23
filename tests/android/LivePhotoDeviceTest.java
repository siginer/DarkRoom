package com.fish.lumixhub.livetest;

import android.app.Activity;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.ExifInterface;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.os.Bundle;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 安装纯测试 APK 后，在与正式应用相同的系统权限下验证 Live 导出；不修改已安装应用或相册。 */
public final class LivePhotoDeviceTest extends Instrumentation {
    private static final String TAG = "LiveTest";
    private static final int W = 576, H = 384, FPS = 20, FRAMES = 20, ROT = 90;
    private static final long COVER = 700000L, LENGTH = 1000000L;
    private final StringBuilder log = new StringBuilder();
    private int checks;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            runTest();
            result.putString("result", log.toString());
            finish(Activity.RESULT_OK, result);
        } catch (Throwable t) {
            Log.e(TAG, "FAILED", t);
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            result.putString("error", sw.toString());
            result.putString("result", log.toString());
            finish(1, result);
        }
    }

    private void pass(String s) {
        log.append("PASS ").append(s).append('\n');
        checks++;
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static Object invoke(Object target, Method m, Object... args) throws Exception {
        try { return m.invoke(target, args); }
        catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new RuntimeException(cause);
        }
    }

    private void runTest() throws Exception {
        File work = new File(getTargetContext().getCacheDir(), "live-verify");
        deleteTree(work);
        require(work.mkdirs(), "make test dir");
        File src = makeSource(new File(work, "source90.mp4"));
        File outDir = new File(work, "out");
        require(outDir.mkdirs(), "make output dir");

        ClassLoader cl = getTargetContext().getClassLoader();
        Class<?> jobClass = Class.forName("com.fish.lumixhub.LivePhotoExport", false, cl);
        Class<?> optClass = Class.forName("com.fish.lumixhub.LivePhotoExport$Options", false, cl);
        Class<?> stageClass = Class.forName("com.fish.lumixhub.LivePhotoExport$Stage", false, cl);
        Constructor<?> oc = optClass.getDeclaredConstructor(); oc.setAccessible(true);
        Object opt = oc.newInstance();
        set(optClass, opt, "startUs", 0L);
        set(optClass, opt, "endUs", LENGTH);
        set(optClass, opt, "coverUs", COVER);
        set(optClass, opt, "withAudio", false);
        set(optClass, opt, "maxLongSide", 1920);
        Object stage = Proxy.newProxyInstance(cl, new Class<?>[]{stageClass}, (p, m, a) -> null);
        Constructor<?> jc = jobClass.getDeclaredConstructor(); jc.setAccessible(true);
        Object job = jc.newInstance();
        Method run = jobClass.getDeclaredMethod("run", Activity.class, File.class, optClass, stageClass, File.class);
        run.setAccessible(true);
        File out = (File) invoke(job, run, null, src, opt, stage, outDir);
        require(out.isFile() && out.length() > 1000, "live output missing/small");
        require("source90_MP.jpg".equals(out.getName()), "unexpected filename: " + out.getName());
        require(out.getParentFile().equals(outDir), "wrote outside test dir");
        pass("full run exported " + out.getName() + " " + out.length() + " B");
        for (File f : outDir.listFiles()) require(!f.getName().endsWith(".tmp"), "temp file left: " + f.getName());

        byte[] all = Files.readAllBytes(out.toPath());
        Parsed jpeg = inspectJpeg(all, out);
        pass("JPEG APP0=" + jpeg.app0 + " Exif(Orientation=1) before XMP at offset " + jpeg.xmpMarkerPos + " bytes=" + jpeg.xmpBytes);
        require(jpeg.mp4Len == jpeg.microOffset && jpeg.mp4Len == jpeg.containerLen, "offset/length mismatch");
        long ts = jpeg.timestampUs;
        require(ts >= 550000 && ts <= 800000, "cover timestamp out of range: " + ts);
        pass("XMP MotionPhoto=1 duration=" + jpeg.mp4Len + " timestamp=" + ts + " Container video length matches");
        int start = (int) (all.length - jpeg.mp4Len);
        require(start > 1000 && (all[start - 2] & 255) == 255 && (all[start - 1] & 255) == 217, "EOI boundary");
        require(new String(all, start + 4, 4, StandardCharsets.US_ASCII).equals("ftyp"), "MP4 boundary");
        pass("cover EOI immediately followed by MP4 ftyp");

        Bitmap cover = BitmapFactory.decodeByteArray(all, 0, all.length);
        require(cover != null, "BitmapFactory cannot decode final JPEG");
        validateFrame(cover, "cover");
        ExifInterface exif = new ExifInterface(out.getPath());
        require(exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) == ExifInterface.ORIENTATION_NORMAL, "platform ExifInterface orientation");
        pass("platform BitmapFactory + ExifInterface decode cover, upright 384x576 square");

        ByteArrayOutputStream embedded = new ByteArrayOutputStream();
        embedded.write(all, start, (int) jpeg.mp4Len);
        File mp4 = new File(work, "extracted.mp4");
        try (FileOutputStream fos = new FileOutputStream(mp4)) { fos.write(embedded.toByteArray()); }
        require(mp4.length() == jpeg.mp4Len, "extracted length");
        MediaExtractor mex = new MediaExtractor();
        long duration = 0;
        int count = 0, tracks = 0;
        try {
            mex.setDataSource(mp4.getPath());
            int vt = -1;
            for (int i = 0; i < mex.getTrackCount(); i++) {
                MediaFormat mf = mex.getTrackFormat(i);
                tracks++;
                if ("video/avc".equals(mf.getString(MediaFormat.KEY_MIME))) {
                    vt = i;
                    duration = mf.getLong(MediaFormat.KEY_DURATION);
                    require(mf.getInteger(MediaFormat.KEY_ROTATION) == ROT, "embedded orientation");
                }
            }
            require(vt >= 0 && tracks >= 1, "no embedded video track");
            require(duration > 850000 && duration < 1150000, "embedded duration: " + duration);
            mex.selectTrack(vt);
            while (mex.getSampleTime() >= 0 && mex.advance() && count < 1000) count++;
            count++;
            require(count >= FRAMES - 1, "embedded frame count too low: " + count);
        } finally { mex.release(); }
        pass("actual embedded MP4 parses: video/avc rotation=" + ROT + " duration=" + duration + " samples=" + count);

        Bitmap early = extractFrame(mp4, 150000L);
        Bitmap late = extractFrame(mp4, 900000L);
        validateFrame(early, "embedded early");
        validateFrame(late, "embedded late");
        int avgEarly = avgSample(early), avgLate = avgSample(late);
        require(avgLate - avgEarly > 10, "embedded video did not advance: " + avgEarly + " -> " + avgLate);
        pass("embedded video plays, decoded first/late frames upright; brightness " + avgEarly + " -> " + avgLate);

        // 用反射触发同一真实校验入口，确认它不会把仅带 ftyp 的假视频当成活图。
        Method verify = jobClass.getDeclaredMethod("verifyMotionPhoto", File.class, long.class, long.class);
        verify.setAccessible(true);
        File fake = new File(work, "fake_MP.jpg");
        byte[] fakeBytes = new byte[4 + 8];
        fakeBytes[0] = (byte) 0xFF; fakeBytes[1] = (byte) 0xD8;
        fakeBytes[2] = (byte) 0xFF; fakeBytes[3] = (byte) 0xD9;
        fakeBytes[7] = 8; // MP4 box size = 8, type at +4
        System.arraycopy("ftyp".getBytes(StandardCharsets.US_ASCII), 0, fakeBytes, 8, 4);
        try (FileOutputStream fos = new FileOutputStream(fake)) { fos.write(fakeBytes); }
        boolean rejected = false;
        try { verify.invoke(job, fake, 8L, 0L); } catch (InvocationTargetException e) { rejected = true; }
        require(rejected, "ftyp-only fake accepted by verifyMotionPhoto");
        pass("verify rejects JPEG + bare ftyp without playable video");

        Method pick = jobClass.getDeclaredMethod("pickOutFile", File.class, String.class);
        pick.setAccessible(true);
        File next = (File) invoke(job, pick, outDir, src.getName());
        require(next.getName().matches("source90_\\d{4,6}_MP\\.jpg"), "collision name: " + next.getName());
        require(!next.exists(), "collision returned existing file");
        pass("duplicate name still ends MP.jpg: " + next.getName());

        // ===== 华为 / 荣耀原生 LIVE_ 尾标（同一测试源 + 同一封面时刻） =====
        Object hwOpt = oc.newInstance();
        set(optClass, hwOpt, "startUs", 0L);
        set(optClass, hwOpt, "endUs", LENGTH);
        set(optClass, hwOpt, "coverUs", COVER);
        set(optClass, hwOpt, "withAudio", false);
        set(optClass, hwOpt, "maxLongSide", 1920);
        set(optClass, hwOpt, "format", 1);
        File hwDir = new File(work, "hw-out");
        require(hwDir.mkdirs(), "make Huawei output dir");
        Object hwJob = jc.newInstance();
        File hwOut = (File) invoke(hwJob, run, null, src, hwOpt, stage, hwDir);
        require("source90_LIVE.jpg".equals(hwOut.getName()), "unexpected Huawei filename: " + hwOut.getName());
        require(hwOut.getParentFile().equals(hwDir), "Huawei output outside test dir");
        pass("Huawei run exported " + hwOut.getName() + " " + hwOut.length() + " B");
        for (File f : hwDir.listFiles()) require(!f.getName().endsWith(".tmp"), "Huawei temp left: " + f.getName());

        byte[] hwAll = Files.readAllBytes(hwOut.toPath());
        require(hwAll.length > 1060, "Huawei output too short");
        String versionTag = new String(hwAll, hwAll.length - 60, 20, StandardCharsets.US_ASCII);
        String playTag = new String(hwAll, hwAll.length - 40, 20, StandardCharsets.US_ASCII);
        String liveTag = new String(hwAll, hwAll.length - 20, 20, StandardCharsets.US_ASCII);
        require(versionTag.startsWith("v3_f") && versionTag.trim().matches("v3_f\\d+"), "Huawei version tag: " + versionTag);
        int frameIndex = Integer.parseInt(versionTag.trim().substring(4));
        require(frameIndex >= 12 && frameIndex <= 16, "Huawei cover frame index: " + frameIndex);
        require("100:700".equals(playTag.trim()), "Huawei play tag: '" + playTag + "'");
        require(liveTag.startsWith("LIVE_"), "Huawei LIVE_ tag missing: " + liveTag);
        long hwLiveSize = Long.parseLong(liveTag.substring(5).trim());
        int hwVideoLen = (int) hwLiveSize - 20;
        int hwStart = hwAll.length - (int) hwLiveSize - 40;
        require(hwStart > 1000 && hwStart + hwVideoLen == hwAll.length - 60, "Huawei size formula");
        require((hwAll[hwStart - 2] & 255) == 255 && (hwAll[hwStart - 1] & 255) == 217, "Huawei cover EOI");
        require(new String(hwAll, hwStart + 4, 4, StandardCharsets.US_ASCII).equals("ftyp"), "Huawei MP4 start");
        pass("Huawei trailer: version='" + versionTag.trim() + "' play='" + playTag.trim() + "' live='" + liveTag.trim() + "'");
        Bitmap hwCover = BitmapFactory.decodeByteArray(hwAll, 0, hwStart);
        validateFrame(hwCover, "Huawei cover");
        ExifInterface hwExif = new ExifInterface(hwOut.getPath());
        require(hwExif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) == ExifInterface.ORIENTATION_NORMAL, "Huawei cover exif");
        pass("Huawei cover decodes upright, square, Exif Orientation=1");

        File hwMp4 = new File(work, "hw_extracted.mp4");
        try (FileOutputStream fos = new FileOutputStream(hwMp4)) { fos.write(hwAll, hwStart, hwVideoLen); }
        require(hwMp4.length() == hwVideoLen, "Huawei extracted length");
        MediaExtractor hmex = new MediaExtractor();
        long hwDuration = 0;
        int hwCount = 0;
        try {
            hmex.setDataSource(hwMp4.getPath());
            int vt = -1;
            for (int i = 0; i < hmex.getTrackCount(); i++) {
                MediaFormat mf = hmex.getTrackFormat(i);
                if ("video/avc".equals(mf.getString(MediaFormat.KEY_MIME))) {
                    vt = i; hwDuration = mf.getLong(MediaFormat.KEY_DURATION);
                    require(mf.getInteger(MediaFormat.KEY_ROTATION) == ROT, "Huawei embedded rotation");
                }
            }
            require(vt >= 0 && hwDuration > 850000 && hwDuration < 1150000, "Huawei video track/duration");
            hmex.selectTrack(vt);
            while (hmex.getSampleTime() >= 0 && hmex.advance() && hwCount < 1000) hwCount++;
            hwCount++;
            require(hwCount >= FRAMES - 1, "Huawei frames: " + hwCount);
        } finally { hmex.release(); }
        Bitmap hwEarly = extractFrame(hwMp4, 150000L);
        Bitmap hwLate = extractFrame(hwMp4, 900000L);
        validateFrame(hwEarly, "Huawei embedded early");
        validateFrame(hwLate, "Huawei embedded late");
        require(avgSample(hwLate) - avgSample(hwEarly) > 10, "Huawei embedded video did not advance");
        pass("Huawei embedded video parses and plays: rotation=" + ROT + " duration=" + hwDuration + " samples=" + hwCount);

        Method pickFmt = jobClass.getDeclaredMethod("pickOutFile", File.class, String.class, int.class);
        pickFmt.setAccessible(true);
        File nextHw = (File) invoke(hwJob, pickFmt, hwDir, src.getName(), 1);
        require(nextHw.getName().matches("source90_\\d{4,6}_LIVE\\.jpg"), "Huawei collision name: " + nextHw.getName());
        require(!nextHw.exists(), "Huawei collision returned existing file");
        pass("duplicate Huawei name still ends LIVE.jpg: " + nextHw.getName());

        // ===== Apple Live Photo：JPG(Apple MakerNote) + MOV(content.identifier + mebx still-image-time) + .pvt.zip =====
        Object appleOpt = oc.newInstance();
        set(optClass, appleOpt, "startUs", 0L);
        set(optClass, appleOpt, "endUs", LENGTH);
        set(optClass, appleOpt, "coverUs", COVER);
        set(optClass, appleOpt, "withAudio", false);
        set(optClass, appleOpt, "maxLongSide", 1920);
        set(optClass, appleOpt, "format", 2);
        File appleDir = new File(work, "apple-out");
        require(appleDir.mkdirs(), "make Apple output dir");
        Object appleJob = jc.newInstance();
        File appleJpeg = (File) invoke(appleJob, run, null, src, appleOpt, stage, appleDir);
        File appleMov = new File(appleDir, "source90_APPLE.MOV");
        File appleZip = new File(appleDir, "source90_APPLE.pvt.zip");
        require("source90_APPLE.JPG".equals(appleJpeg.getName()), "unexpected Apple filename: " + appleJpeg.getName());
        require(appleMov.isFile() && appleMov.length() > 1000L, "Apple MOV missing/small");
        require(appleZip.isFile() && appleZip.length() > 1000L, "Apple pvt.zip missing/small");
        pass("Apple run exported " + appleJpeg.getName() + ", " + appleMov.getName() + ", " + appleZip.getName());
        for (File f : appleDir.listFiles()) require(!f.getName().endsWith(".tmp"), "Apple temp left: " + f.getName());

        byte[] appleJ = Files.readAllBytes(appleJpeg.toPath());
        byte[] appleM = Files.readAllBytes(appleMov.toPath());
        require((appleJ[appleJ.length - 2] & 255) == 255 && (appleJ[appleJ.length - 1] & 255) == 217, "Apple JPEG EOI");
        Bitmap aCover = BitmapFactory.decodeByteArray(appleJ, 0, appleJ.length);
        validateFrame(aCover, "Apple cover");
        ExifInterface aExif = new ExifInterface(appleJpeg.getPath());
        require(aExif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) == ExifInterface.ORIENTATION_NORMAL, "Apple cover exif");
        Class<?> appleClass = Class.forName("com.fish.lumixhub.AppleLivePhoto", false, cl);
        Method jpegId = appleClass.getDeclaredMethod("readJpegIdentifier", byte[].class); jpegId.setAccessible(true);
        Method movieId = appleClass.getDeclaredMethod("readMovieIdentifier", byte[].class); movieId.setAccessible(true);
        String jid = (String) invoke(null, jpegId, appleJ);
        String mid = (String) invoke(null, movieId, appleM);
        require(jid.matches("[0-9A-F]{8}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{12}"), "Apple UUID: " + jid);
        require(jid.equals(mid), "JPEG/MOV identifiers differ: " + jid + " vs " + mid);
        pass("Apple JPEG MakerNote + MOV content.identifier share UUID " + jid);
        require(indexOfBytes(appleM, "com.apple.quicktime.still-image-time".getBytes(StandardCharsets.US_ASCII)) >= 0, "still-image-time key missing");
        require(indexOfBytes(appleM, "mebx".getBytes(StandardCharsets.US_ASCII)) >= 0, "mebx track missing");
        String brand = new String(appleM, 8, 4, StandardCharsets.US_ASCII);
        require("qt  ".equals(brand), "Apple MOV brand: " + brand);
        pass("Apple MOV has qt brand, mebx track and still-image-time");

        // 独立使用系统 MediaExtractor/解码器读取 MOV 视频轨，证明重排后偏移正确且仍可播放。
        MediaExtractor amex = new MediaExtractor();
        long aDuration = 0;
        int aCount = 0;
        try {
            amex.setDataSource(appleMov.getPath());
            int vt = -1;
            for (int i = 0; i < amex.getTrackCount(); i++) {
                MediaFormat mf = amex.getTrackFormat(i);
                if ("video/avc".equals(mf.getString(MediaFormat.KEY_MIME))) {
                    vt = i; aDuration = mf.getLong(MediaFormat.KEY_DURATION);
                    require(mf.getInteger(MediaFormat.KEY_ROTATION) == ROT, "Apple MOV rotation");
                }
            }
            require(vt >= 0 && aDuration > 850000 && aDuration < 1150000, "Apple MOV video track/duration");
            amex.selectTrack(vt);
            while (amex.getSampleTime() >= 0 && amex.advance() && aCount < 1000) aCount++;
            aCount++;
            require(aCount >= FRAMES - 1, "Apple MOV frames: " + aCount);
        } finally { amex.release(); }
        Bitmap aEarly = extractFrame(appleMov, 150000L);
        Bitmap aLate = extractFrame(appleMov, 900000L);
        validateFrame(aEarly, "Apple MOV early");
        validateFrame(aLate, "Apple MOV late");
        require(avgSample(aLate) - avgSample(aEarly) > 10, "Apple MOV playback did not advance");
        pass("Apple MOV decodes: rotation=" + ROT + " duration=" + aDuration + " samples=" + aCount);

        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(appleZip)) {
            String folder = "source90_APPLE.pvt/";
            java.util.zip.ZipEntry jz = zf.getEntry(folder + "source90_APPLE.JPG");
            java.util.zip.ZipEntry mz = zf.getEntry(folder + "source90_APPLE.MOV");
            java.util.zip.ZipEntry pz = zf.getEntry(folder + "metadata.plist");
            require(jz != null && mz != null && pz != null, "pvt.zip entries missing");
            require(java.util.Arrays.equals(appleJ, readZipEntry(zf, jz)), "pvt.zip JPG differs from pair");
            require(java.util.Arrays.equals(appleM, readZipEntry(zf, mz)), "pvt.zip MOV differs from pair");
            String plist = new String(readZipEntry(zf, pz), StandardCharsets.UTF_8);
            require(plist.contains("PFVideoComplementMetadataVersionKey") && plist.contains("<string>1</string>"), "metadata.plist wrong");
        }
        pass("pvt.zip contains same JPG+MOV and metadata.plist");

        File nextApple = (File) invoke(appleJob, pickFmt, appleDir, src.getName(), 2);
        require(nextApple.getName().matches("source90_\\d{4,6}_APPLE\\.JPG"), "Apple collision name: " + nextApple.getName());
        require(!nextApple.exists(), "Apple collision returned existing file");
        pass("duplicate Apple name: " + nextApple.getName());
    }

    private static byte[] readZipEntry(java.util.zip.ZipFile zf, java.util.zip.ZipEntry entry) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (java.io.InputStream in = zf.getInputStream(entry)) {
            byte[] b = new byte[4096]; int n;
            while ((n = in.read(b)) > 0) bos.write(b, 0, n);
        }
        return bos.toByteArray();
    }

    private static int indexOfBytes(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }

    private static void set(Class<?> c, Object obj, String field, Object value) throws Exception {
        Field f = c.getDeclaredField(field); f.setAccessible(true); f.set(obj, value);
    }

    private static final class Parsed {
        int app0, xmpMarkerPos, xmpBytes;
        long microOffset, mp4Len, containerLen, timestampUs;
    }

    private Parsed inspectJpeg(byte[] b, File file) throws Exception {
        require(b.length > 1000 && (b[0] & 255) == 0xFF && (b[1] & 255) == 0xD8, "not JPEG");
        int pos = 2;
        boolean exif = false, xmp = false;
        Parsed p = new Parsed();
        while (pos + 4 <= b.length && (b[pos] & 255) == 0xFF) {
            int marker = b[pos + 1] & 255;
            int len = ((b[pos + 2] & 255) << 8) | (b[pos + 3] & 255);
            require(len >= 2 && pos + 2 + len <= b.length, "bad JPEG marker length");
            if (marker == 0xE0) {
                require(!exif && !xmp, "APP0 after metadata");
                p.app0++;
            } else if (marker == 0xE1) {
                int data = pos + 4, size = len - 2;
                if (size >= 6 && b[data] == 'E' && b[data + 1] == 'x' && b[data + 2] == 'i' && b[data + 3] == 'f' && b[data + 4] == 0 && b[data + 5] == 0) {
                    require(!exif && !xmp, "duplicate/out-of-order Exif");
                    require(size >= 32 && b[data + 6] == 'M' && b[data + 7] == 'M', "Exif TIFF header");
                    int ifd = data + 14; // Exif\0\0 (6 bytes) + TIFF header (8 bytes)
                    int n = ((b[ifd] & 255) << 8) | (b[ifd + 1] & 255);
                    boolean found = false;
                    for (int i = 0; i < n; i++) {
                        int e = ifd + 2 + i * 12;
                        int tag = ((b[e] & 255) << 8) | (b[e + 1] & 255);
                        if (tag == 0x0112) {
                            int type = ((b[e + 2] & 255) << 8) | (b[e + 3] & 255);
                            int value = ((b[e + 8] & 255) << 8) | (b[e + 9] & 255);
                            require(type == 3 && value == 1, "Exif Orientation must be 1");
                            found = true;
                        }
                    }
                    require(found, "Exif Orientation missing");
                    exif = true;
                } else {
                    String ns = "http://ns.adobe.com/xap/1.0/\0";
                    String payload = new String(b, data, Math.min(size, ns.length()), StandardCharsets.ISO_8859_1);
                    if (ns.equals(payload)) {
                        require(exif && !xmp, "XMP must follow Exif exactly once");
                        p.xmpMarkerPos = pos;
                        p.xmpBytes = size - ns.length();
                        String xml = new String(b, data + ns.length(), size - ns.length(), StandardCharsets.UTF_8);
                        require(xml.contains("<x:xmpmeta") && xml.contains("GCamera:MotionPhoto=\"1\""), "MotionPhoto XMP missing");
                        p.microOffset = number(xml, "GCamera:MicroVideoOffset");
                        p.containerLen = number(xml, "video/mp4\" Item:Semantic=\"MotionPhoto\" Item:Length");
                        p.mp4Len = p.containerLen;
                        p.timestampUs = number(xml, "GCamera:MotionPhotoPresentationTimestampUs");
                        require(p.timestampUs == number(xml, "GCamera:MicroVideoPresentationTimestampUs"), "timestamps differ");
                        xmp = true;
                    }
                }
            } else if (marker == 0xDA) break;
            pos += 2 + len;
        }
        require(exif && xmp && p.mp4Len > 1000, "JPEG has no complete MotionPhoto metadata");
        return p;
    }

    private static long number(String xml, String prefix) {
        Matcher m = Pattern.compile(Pattern.quote(prefix) + "[^>]*?=\"(-?\\d+)\"").matcher(xml);
        if (!m.find()) {
            // Container:Length 的等号紧接数字，无需额外属性。
            m = Pattern.compile(Pattern.quote(prefix) + "=\"(-?\\d+)\"").matcher(xml);
            require(m.find(), "missing XMP field " + prefix);
        }
        return Long.parseLong(m.group(1));
    }

    private static void validateFrame(Bitmap b, String label) {
        require(b != null, label + " null");
        require(b.getWidth() == 384 && b.getHeight() == 576, label + " dims " + b.getWidth() + "x" + b.getHeight());
        int[] c = corners(b);
        require(c[0] > c[1] && c[2] > c[3] && c[2] > c[0] && c[3] > c[1], label + " rotated corners " + java.util.Arrays.toString(c));
        int hs = blackSpan(b, true), vs = blackSpan(b, false);
        require(Math.abs(hs - 95) <= 6 && Math.abs(vs - 95) <= 6, label + " square deformed " + hs + "x" + vs);
    }

    private static int[] corners(Bitmap b) {
        int[] levels = new int[4];
        for (int i = 0; i < 4; i++) levels[i] = b.getPixel(b.getWidth() * (1 + 2 * (i % 2)) / 4, b.getHeight() * (1 + 2 * (i / 2)) / 4) & 255;
        return levels;
    }

    private static int blackSpan(Bitmap b, boolean horizontal) {
        int cx = b.getWidth() / 2, cy = b.getHeight() / 2, n = 0;
        for (int i = 0; i < (horizontal ? b.getWidth() : b.getHeight()); i++)
            if ((b.getPixel(horizontal ? i : cx, horizontal ? cy : i) & 255) < 25) n++;
        return n;
    }

    private static int avgSample(Bitmap b) {
        int x = b.getWidth() / 4, y = b.getHeight() / 4;
        return ((b.getPixel(x, y) & 255) + (b.getPixel(b.getWidth() - x, y) & 255)
                + (b.getPixel(x, b.getHeight() - y) & 255) + (b.getPixel(b.getWidth() - x, b.getHeight() - y) & 255)) / 4;
    }

    private static Bitmap extractFrame(File mp4, long us) throws Exception {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try (RandomAccessFile raf = new RandomAccessFile(mp4, "r")) {
            r.setDataSource(new MediaDataSource() {
                public synchronized int readAt(long pos, byte[] buf, int off, int size) throws java.io.IOException {
                    if (pos >= raf.length()) return -1;
                    raf.seek(pos); return raf.read(buf, off, size);
                }
                public long getSize() throws java.io.IOException { return raf.length(); }
                public void close() { }
            });
            Bitmap b = r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST);
            require(b != null, "no decoded frame at " + us);
            return b;
        } finally { r.release(); }
    }

    /** 非对称四角亮度 + 中央黑色正方形；随时间整体变亮以确认是视频而不是静止封面。 */
    private File makeSource(File file) throws Exception {
        MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", W, H);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, 2500000);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec encoder = MediaCodec.createEncoderByType("video/avc");
        MediaMuxer mux = new MediaMuxer(file.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        boolean started = false;
        try {
            mux.setOrientationHint(ROT);
            encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int track = -1, frame = 0;
            long deadline = System.currentTimeMillis() + 20000;
            while (true) {
                require(System.currentTimeMillis() < deadline, "source encode timeout");
                int i = frame <= FRAMES ? encoder.dequeueInputBuffer(10000) : -1;
                if (i >= 0) {
                    boolean eos = frame == FRAMES;
                    if (!eos) {
                        Image image = encoder.getInputImage(i);
                        int radius = Math.min(W, H) / 8;
                        for (int p = 0; p < 3; p++) {
                            android.media.Image.Plane plane = image.getPlanes()[p];
                            ByteBuffer buf = plane.getBuffer();
                            int stride = plane.getRowStride(), step = plane.getPixelStride();
                            int pw = p == 0 ? W : W / 2, ph = p == 0 ? H : H / 2;
                            for (int y = 0; y < ph; y++) for (int x = 0; x < pw; x++) {
                                if (p != 0) { buf.put(y * stride + x * step, (byte) 128); continue; }
                                int luma = 70 + frame * 2 + (x >= W / 2 ? 30 : 0) + (y >= H / 2 ? 45 : 0);
                                if (Math.abs(x - W / 2) < radius && Math.abs(y - H / 2) < radius) luma = 16;
                                buf.put(y * stride + x * step, (byte) luma);
                            }
                        }
                    }
                    encoder.queueInputBuffer(i, 0, eos ? 0 : W * H * 3 / 2, frame * 1000000L / FPS,
                            eos ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                    frame++;
                }
                int o = encoder.dequeueOutputBuffer(info, 10000);
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = mux.addTrack(encoder.getOutputFormat());
                    mux.start(); started = true;
                } else if (o >= 0) {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0)
                        mux.writeSampleData(track, encoder.getOutputBuffer(o), info);
                    encoder.releaseOutputBuffer(o, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            if (started) mux.stop();
        } finally {
            encoder.release(); mux.release();
        }
        return file;
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        // noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
