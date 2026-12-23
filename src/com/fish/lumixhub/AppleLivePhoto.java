package com.fish.lumixhub;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Apple Live Photo 配对：JPEG 的 Apple MakerNote tag 0x0011 与 MOV 的 content.identifier 同一 UUID；
 * MOV 另带 Apple mebx 元数据轨（still-image-time）和 QuickTime 风格 moov/meta。 */
final class AppleLivePhoto {
    private AppleLivePhoto() { }

    static final String CONTENT_IDENTIFIER = "com.apple.quicktime.content.identifier";
    static final String STILL_IMAGE_TIME = "com.apple.quicktime.still-image-time";
    private static final String[] KEY_NAMES = new String[]{
            "com.apple.quicktime.live-photo.auto",
            CONTENT_IDENTIFIER,
            "com.apple.quicktime.live-photo.vitality-score",
            "com.apple.quicktime.live-photo.vitality-scoring-version",
            "com.apple.quicktime.make",
            "com.apple.quicktime.model",
            "com.apple.quicktime.software",
            "com.apple.quicktime.creationdate"
    };
    private static final String[] CONTAINERS = new String[]{
            "trak", "mdia", "minf", "stbl", "edts", "tref", "dinf"
    };
    private static final int TYPE_ASCII = 2, TYPE_SHORT = 3, TYPE_LONG = 4, TYPE_UNDEFINED = 7;
    private static final int ESCAPE_TAG = 0x8769, MAKER_TAG = 0x927C;

    /** 781 字节的真实 Apple 元数据 trak 模板；每次按本文件的时间/尺寸/样本偏移原地改写。 */
    private static final String TEMPLATE_B64 = "AAADDXRyYWsAAABcdGtoZAAAAA/ffji13344tQAAAAUAAAAAAAADNQAAAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAADBlZHRzAAAAKGVsc3QAAAAAAAAAAgAAAzT/////AAEAAAAAAAEAAAAAAAEAAAAAAnltZGlhAAAAIG1kaGQAAAAA3344td9+OLUAAAJYAAAAAVXEAAAAAAA0aGRscgAAAABtaGxybWV0YWFwcGwAAAABAAAAABNDb3JlIE1lZGlhIE1ldGFkYXRhAAACHW1pbmYAAAAgZ21oZAAAABhnbWluAAAAAABAgACAAIAAAAAAAAAAADhoZGxyAAAAAGRobHJhbGlzYXBwbAAAAAAAAAAAF0NvcmUgTWVkaWEgRGF0YSBIYW5kbGVyAAAAJGRpbmYAAAAcZHJlZgAAAAAAAAABAAAADGFsaXMAAAABAAABmXN0YmwAAAE1c3RzZAAAAAAAAAABAAABJW1lYngAAAAAAAAAAQAAARVrZXlzAAAASAAAAAEAAAAwa2V5ZG1kdGFjb20uYXBwbGUucXVpY2t0aW1lLnN0aWxsLWltYWdlLXRpbWUAAAAQZHR5cAAAAAAAAABBAAAAWAAAAAIAAABAa2V5ZG1kdGFjb20uYXBwbGUucXVpY2t0aW1lLmxpdmUtcGhvdG8tc3RpbGwtaW1hZ2UtdHJhbnNmb3JtAAAAEGR0eXAAAAAAAAAAUwAAAG0AAAADAAAAVWtleWRtZHRhY29tLmFwcGxlLnF1aWNrdGltZS5saXZlLXBob3RvLXN0aWxsLWltYWdlLXRyYW5zZm9ybS1yZWZlcmVuY2UtZGltZW5zaW9ucwAAABBkdHlwAAAAAAAAAEcAAAAYc3R0cwAAAAAAAAABAAAAAQAAAAEAAAAcc3RzYwAAAAAAAAABAAAAAQAAAAEAAAABAAAAFHN0c3oAAAAAAAAAaQAAAAEAAAAUc3RjbwAAAAAAAAABAFb7zw==";

    static final class Box {
        final int start, size, header, end;
        final String type;
        Box(int start, int size, int header, String type) {
            this.start = start; this.size = size; this.header = header; this.type = type; this.end = start + size;
        }
        int body() { return start + header; }
    }

    static final class Entry {
        final int tag, type, count;
        final byte[] data;
        Entry(int tag, int type, int count, byte[] data) {
            this.tag = tag; this.type = type; this.count = count; this.data = data;
        }
    }

    static String newIdentifier() {
        return UUID.randomUUID().toString().toUpperCase(Locale.US);
    }

    // ==================== JPEG 侧 ====================

    static byte[] buildStillJpeg(byte[] jpeg, String identifier, int width, int height, Date when) throws Exception {
        if (jpeg == null || jpeg.length < 4 || (jpeg[0] & 255) != 0xFF || (jpeg[1] & 255) != 0xD8
                || (jpeg[jpeg.length - 2] & 255) != 0xFF || (jpeg[jpeg.length - 1] & 255) != 0xD9)
            throw new Exception("封面 JPEG 数据不对");
        checkIdentifier(identifier);
        byte[] maker = buildMakerNote(identifier);
        byte[] tiff = buildTiff(maker, width, height, when);
        byte[] app1 = buildExifApp1(tiff);
        int insert = 2;
        if (jpeg.length >= 6 && (jpeg[2] & 255) == 255 && (jpeg[3] & 255) == 0xE0) {
            int len = ((jpeg[4] & 255) << 8) | (jpeg[5] & 255);
            if (len >= 2 && 4 + len <= jpeg.length) insert = 4 + len;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(jpeg.length + app1.length);
        out.write(jpeg, 0, insert);
        out.write(app1);
        out.write(jpeg, insert, jpeg.length - insert);
        byte[] result = out.toByteArray();
        verifyStillJpeg(result, identifier);
        return result;
    }

    private static void checkIdentifier(String id) throws Exception {
        if (id == null || id.length() != 36)
            throw new Exception("Live Photo 标识符无效");
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F') || (c >= 'a' && c <= 'f') || c == '-'))
                throw new Exception("Live Photo 标识符无效");
        }
    }

    private static byte[] buildMakerNote(String identifier) throws Exception {
        byte[] value = (identifier + "\0").getBytes(StandardCharsets.US_ASCII);
        byte[] out = new byte[1568]; // 真机长度：macOS ImageIO 对很短的自造 MakerNote 不解析
        byte[] head = new byte[]{'A','p','p','l','e',' ','i','O','S',0,0,1};
        System.arraycopy(head, 0, out, 0, head.length);
        byte[] inner = new byte[]{0x4D,0x4D,0x00,0x2A,0x00,0x01,0x00,0x09,0x00,0x00,0x00,0x01,0x00,0x00};
        System.arraycopy(inner, 0, out, 12, inner.length);
        int ifd = 26; // 12 字节签名 + 14 字节 Apple 内部 TIFF 头
        putU16(out, ifd, 1);
        putU16(out, ifd + 2, 0x0011);
        putU16(out, ifd + 4, TYPE_ASCII);
        putU32(out, ifd + 6, value.length);
        putU32(out, ifd + 10, ifd + 2 + 12 + 4);
        putU32(out, ifd + 14, 0);
        System.arraycopy(value, 0, out, ifd + 2 + 12 + 4, value.length);
        return out;
    }

    private static byte[] buildTiff(byte[] maker, int width, int height, Date when) throws Exception {
        if (width <= 0 || height <= 0) throw new Exception("封面尺寸无效");
        String dt = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(when) + "\0";
        byte[] dtB = dt.getBytes(StandardCharsets.US_ASCII);
        byte[] make = "Apple\0".getBytes(StandardCharsets.US_ASCII);
        byte[] model = "iPhone\0".getBytes(StandardCharsets.US_ASCII);
        byte[] software = "17.7.2\0".getBytes(StandardCharsets.US_ASCII);
        int n0 = 6;
        int ifd0Off = 8;
        int ifd0End = ifd0Off + 2 + 12 * n0 + 4;
        int cursor = ifd0End;
        int makeOff = cursor; cursor += make.length;
        if ((cursor & 1) != 0) cursor++;
        int modelOff = cursor; cursor += model.length;
        if ((cursor & 1) != 0) cursor++;
        int softOff = cursor; cursor += software.length;
        if ((cursor & 1) != 0) cursor++;
        int dateOff = cursor; cursor += dtB.length;
        if ((cursor & 1) != 0) cursor++;
        int exifOff = cursor;
        int ne = 4;
        int exifSize = 2 + 12 * ne + 4;
        int makerOff = exifOff + exifSize;
        if ((makerOff & 1) != 0) makerOff++;
        int total = makerOff + maker.length;
        ByteBuffer b = ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN);
        b.put((byte) 'M').put((byte) 'M').putShort((short) 42).putInt(ifd0Off);
        b.position(ifd0Off);
        b.putShort((short) n0);
        b.putShort((short) 0x010F).putShort((short) TYPE_ASCII).putInt(make.length).putInt(makeOff);
        b.putShort((short) 0x0110).putShort((short) TYPE_ASCII).putInt(model.length).putInt(modelOff);
        b.putShort((short) 0x0112).putShort((short) TYPE_SHORT).putInt(1).putShort((short) 1).putShort((short) 0);
        b.putShort((short) 0x0131).putShort((short) TYPE_ASCII).putInt(software.length).putInt(softOff);
        b.putShort((short) 0x0132).putShort((short) TYPE_ASCII).putInt(dtB.length).putInt(dateOff);
        b.putShort((short) ESCAPE_TAG).putShort((short) TYPE_LONG).putInt(1).putInt(exifOff);
        b.putInt(0);
        b.position(makeOff); b.put(make);
        b.position(modelOff); b.put(model);
        b.position(softOff); b.put(software);
        b.position(dateOff); b.put(dtB);
        b.position(exifOff);
        b.putShort((short) ne);
        b.putShort((short) 0x9000).putShort((short) TYPE_UNDEFINED).putInt(4).put(new byte[]{'0','2','3','2'});
        b.putShort((short) MAKER_TAG).putShort((short) TYPE_UNDEFINED).putInt(maker.length).putInt(makerOff);
        b.putShort((short) 0xA002).putShort((short) TYPE_LONG).putInt(1).putInt(width);
        b.putShort((short) 0xA003).putShort((short) TYPE_LONG).putInt(1).putInt(height);
        b.putInt(0);
        b.position(makerOff); b.put(maker);
        return b.array();
    }

    private static byte[] buildExifApp1(byte[] tiff) throws Exception {
        int payload = 6 + tiff.length;
        int len = payload + 2;
        if (len > 0xFFFF) throw new Exception("Exif 太长，塞不进 APP1");
        ByteBuffer b = ByteBuffer.allocate(4 + payload).order(ByteOrder.BIG_ENDIAN);
        b.put((byte) 0xFF).put((byte) 0xE1).putShort((short) len);
        b.put(new byte[]{'E','x','i','f',0,0});
        b.put(tiff);
        return b.array();
    }

    static String readJpegIdentifier(byte[] jpeg) throws Exception {
        int pos = 2;
        byte[] tiff = null;
        while (pos + 4 <= jpeg.length && (jpeg[pos] & 255) == 0xFF) {
            int marker = jpeg[pos + 1] & 255;
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) { pos += 2; continue; }
            int len = readU16(jpeg, pos + 2);
            if (len < 2 || pos + 2 + len > jpeg.length) throw new Exception("JPEG 段长度异常");
            if (marker == 0xE1 && len >= 8 && jpeg[pos + 4] == 'E' && jpeg[pos + 5] == 'x' && jpeg[pos + 6] == 'i' && jpeg[pos + 7] == 'f'
                    && jpeg[pos + 8] == 0 && jpeg[pos + 9] == 0) {
                tiff = new byte[len - 8];
                System.arraycopy(jpeg, pos + 10, tiff, 0, tiff.length);
                break;
            }
            if (marker == 0xDA) break;
            pos += 2 + len;
        }
        if (tiff == null) throw new Exception("JPEG 缺少 Exif");
        if (readU16(tiff, 0) != 0x4D4D) throw new Exception("Exif 不是大端 TIFF");
        List<Entry> ifd0 = readIfd(tiff, (int) readU32(tiff, 4));
        int exifOff = -1;
        boolean orientationOk = false;
        for (Entry e : ifd0) {
            if (e.tag == ESCAPE_TAG) exifOff = valueInt(tiff, e);
            if (e.tag == 0x0112) orientationOk = valueInt(tiff, e) == 1;
        }
        if (exifOff <= 0 || !orientationOk) throw new Exception("JPEG Exif 方向/ExifIFD 异常");
        List<Entry> exif = readIfd(tiff, exifOff);
        for (Entry e : exif) {
            if (e.tag != MAKER_TAG) continue;
            byte[] maker = valueBytes(tiff, e);
            if (maker.length < 44 || !(maker[0] == 'A' && maker[1] == 'p' && maker[2] == 'p' && maker[3] == 'l' && maker[4] == 'e'))
                throw new Exception("Apple MakerNote 头异常");
            int count = readU16(maker, 26);
            for (int i = 0; i < count; i++) {
                int base = 28 + i * 12;
                if (readU16(maker, base) == 0x0011 && readU16(maker, base + 2) == TYPE_ASCII) {
                    int n = (int) readU32(maker, base + 4);
                    int off = (int) readU32(maker, base + 8);
                    if (off + n > maker.length) throw new Exception("ContentIdentifier 越界");
                    String id = new String(maker, off, n, StandardCharsets.US_ASCII);
                    int z = id.indexOf('\0');
                    return z >= 0 ? id.substring(0, z) : id;
                }
            }
            throw new Exception("MakerNote 缺少 ContentIdentifier");
        }
        throw new Exception("Exif 缺少 MakerNote");
    }

    private static void verifyStillJpeg(byte[] jpeg, String expected) throws Exception {
        String id = readJpegIdentifier(jpeg);
        if (!expected.equals(id)) throw new Exception("JPEG 配对标识不一致");
        if ((jpeg[jpeg.length - 2] & 255) != 0xFF || (jpeg[jpeg.length - 1] & 255) != 0xD9)
            throw new Exception("JPEG 尾部不完整");
    }

    // ==================== MOV 侧 ====================

    static byte[] buildMovie(byte[] mp4, String identifier, long coverRelUs, int refWidth, int refHeight, Date when) throws Exception {
        checkIdentifier(identifier);
        List<Box> tops = boxes(mp4, 0, mp4.length);
        if (tops.isEmpty() || !"ftyp".equals(tops.get(0).type)) throw new Exception("源视频缺少 ftyp");
        Box moov = null, mdat = null;
        ByteArrayOutputStream prefix = new ByteArrayOutputStream();
        byte[] qtFtyp = new byte[20];
        ByteBuffer fb = ByteBuffer.wrap(qtFtyp).order(ByteOrder.BIG_ENDIAN);
        fb.putInt(20).put("ftyp".getBytes(StandardCharsets.US_ASCII)).put("qt  ".getBytes(StandardCharsets.US_ASCII))
                .putInt(0).put("qt  ".getBytes(StandardCharsets.US_ASCII));
        prefix.write(qtFtyp);
        for (Box b : tops) {
            if ("ftyp".equals(b.type)) continue;
            if ("moov".equals(b.type)) {
                if (moov != null) throw new Exception("源视频有多个 moov");
                moov = b;
            } else if ("mdat".equals(b.type)) {
                if (mdat != null) throw new Exception("源视频有多个 mdat");
                mdat = b;
            } else prefix.write(mp4, b.start, b.size);
        }
        if (moov == null || mdat == null) throw new Exception("源视频缺少 moov 或 mdat");

        long oldMdatDataStart = mdat.body();
        int oldPayloadLen = (int) (mdat.end - oldMdatDataStart);
        int newMdatOffset = prefix.size();
        int mdatHeader = mdat.header == 16 ? 16 : 8;
        long mdatTotal = (long) mdatHeader + oldPayloadLen + 105L;
        if (mdatTotal > 0xFFFFFFFFL) mdatHeader = 16;
        if (mdatHeader == 16) mdatTotal = 16L + oldPayloadLen + 105L;
        if (mdatTotal > Integer.MAX_VALUE - 1024L) throw new Exception("输出视频过大，超出内存上限");
        long newMdatDataStart = (long) newMdatOffset + mdatHeader;
        long sampleOffset = newMdatDataStart + oldPayloadLen;
        long delta = newMdatDataStart - oldMdatDataStart;
        int newMdatEnd = (int) (sampleOffset + 105L);
        long oldMdatEnd = mdat.end;

        // 源 moov 除 meta 外的子盒原样保留，先把 chunk 偏移搬到新 mdat 位置。
        ByteArrayOutputStream inherited = new ByteArrayOutputStream();
        for (Box kid : boxes(mp4, moov.body(), moov.end)) {
            if ("meta".equals(kid.type)) continue;
            inherited.write(mp4, kid.start, kid.size);
        }
        byte[] body = inherited.toByteArray();
        int patchedCount = shiftChunkOffsets(body, delta, oldMdatDataStart, oldMdatEnd, newMdatDataStart, newMdatEnd);
        if (patchedCount == 0) throw new Exception("源视频没有可改写的 chunk 偏移");

        Box mvhd = null;
        int maxTrackId = 0;
        for (Box kid : boxes(mp4, moov.body(), moov.end)) {
            if ("mvhd".equals(kid.type)) mvhd = kid;
            if ("trak".equals(kid.type)) {
                for (Box tk : boxes(mp4, kid.body(), kid.end)) {
                    if (!"tkhd".equals(tk.type)) continue;
                    int version = mp4[tk.start + 8] & 255;
                    maxTrackId = Math.max(maxTrackId, (int) readU32(mp4, tk.start + (version == 1 ? 28 : 20)));
                }
            }
        }
        if (mvhd == null) throw new Exception("源视频缺少 mvhd");
        int mvVersion = mp4[mvhd.start + 8] & 255;
        int timescale;
        long movieDuration;
        long movieCreated;
        if (mvVersion == 1) {
            movieCreated = readU64(mp4, mvhd.start + 12);
            timescale = (int) readU32(mp4, mvhd.start + 28);
            movieDuration = readU64(mp4, mvhd.start + 32);
        } else {
            movieCreated = readU32(mp4, mvhd.start + 12);
            timescale = (int) readU32(mp4, mvhd.start + 20);
            movieDuration = readU32(mp4, mvhd.start + 24);
        }
        if (timescale <= 0) throw new Exception("源视频时间基无效");
        long stillUnits = Math.round(coverRelUs * (double) timescale / 1000000.0);
        if (stillUnits < 0) stillUnits = 0;
        if (movieDuration > 0 && stillUnits >= movieDuration) stillUnits = Math.max(0, movieDuration - 1);
        int trackId = maxTrackId + 1;
        byte[] sample = buildMetadataSample(refWidth, refHeight);
        byte[] template = Base64.decode(TEMPLATE_B64, Base64.DEFAULT);
        byte[] metaTrack = patchMetadataTrack(template, trackId, stillUnits, sampleOffset, sample, timescale, movieCreated);
        byte[] meta = buildMetaBox(identifier, when);

        ByteArrayOutputStream moovBody = new ByteArrayOutputStream(body.length + metaTrack.length + meta.length);
        moovBody.write(body);
        moovBody.write(metaTrack);
        moovBody.write(meta);
        byte[] mBody = moovBody.toByteArray();
        byte[] newMoov = new byte[8 + mBody.length];
        putU32(newMoov, 0, newMoov.length);
        newMoov[4] = 'm'; newMoov[5] = 'o'; newMoov[6] = 'o'; newMoov[7] = 'v';
        System.arraycopy(mBody, 0, newMoov, 8, mBody.length);
        Box newMvhd = null;
        for (Box kid : boxes(newMoov, 8, newMoov.length)) if ("mvhd".equals(kid.type)) { newMvhd = kid; break; }
        if (newMvhd == null) throw new Exception("重建 moov 缺少 mvhd");
        int nv = newMoov[newMvhd.start + 8] & 255;
        int nextOff = newMvhd.start + (nv == 1 ? 116 : 104);
        long oldNext = readU32(newMoov, nextOff);
        putU32(newMoov, nextOff, Math.max(oldNext, trackId + 1L));

        byte[] mdatHeaderBytes = new byte[mdatHeader];
        if (mdatHeader == 16) {
            putU32(mdatHeaderBytes, 0, 1);
            putU32(mdatHeaderBytes, 8, mdatTotal >>> 32);
            putU32(mdatHeaderBytes, 12, mdatTotal);
        } else {
            putU32(mdatHeaderBytes, 0, mdatTotal);
        }
        mdatHeaderBytes[4] = 'm'; mdatHeaderBytes[5] = 'd'; mdatHeaderBytes[6] = 'a'; mdatHeaderBytes[7] = 't';

        ByteArrayOutputStream out = new ByteArrayOutputStream(newMdatEnd + newMoov.length);
        out.write(prefix.toByteArray());
        out.write(mdatHeaderBytes);
        out.write(mp4, mdat.body(), oldPayloadLen);
        out.write(sample);
        out.write(newMoov);
        byte[] result = out.toByteArray();
        verifyMovie(result, identifier, stillUnits);
        return result;
    }

    private static byte[] buildMetadataSample(int refW, int refH) {
        ByteBuffer b = ByteBuffer.allocate(105).order(ByteOrder.BIG_ENDIAN);
        b.putInt(9).putInt(1).put((byte) -1);
        b.putInt(80).putInt(2);
        b.putDouble(1.0).putDouble(0.0).putDouble(0.0);
        b.putDouble(0.0).putDouble(1.0).putDouble(0.0);
        b.putDouble(0.0).putDouble(0.0).putDouble(1.0);
        b.putInt(16).putInt(3).putFloat((float) refW).putFloat((float) refH);
        return b.array();
    }

    private static byte[] patchMetadataTrack(byte[] template, int trackId, long stillUnits, long sampleOffset,
                                             byte[] sample, int movieTimescale, long movieCreated) throws Exception {
        byte[] t = template.clone();
        List<Box> all = new ArrayList<Box>();
        collectBoxes(t, 0, t.length, all);
        Box tkhd = null, elst = null, mdhd = null, stsz = null, stco = null, co64 = null;
        for (Box b : all) {
            if ("tkhd".equals(b.type) && tkhd == null) tkhd = b;
            else if ("elst".equals(b.type) && elst == null) elst = b;
            else if ("mdhd".equals(b.type) && mdhd == null) mdhd = b;
            else if ("stsz".equals(b.type) && stsz == null) stsz = b;
            else if ("stco".equals(b.type) && stco == null) stco = b;
            else if ("co64".equals(b.type) && co64 == null) co64 = b;
        }
        if (tkhd == null || elst == null || mdhd == null || stsz == null || (stco == null && co64 == null))
            throw new Exception("Apple 元数据轨模板不完整");
        int v = t[tkhd.start + 8] & 255;
        int tidOff = tkhd.start + (v == 1 ? 28 : 20);
        int durOff = tkhd.start + (v == 1 ? 36 : 28);
        putU32(t, tidOff, trackId);
        if (v == 1) {
            putU64(t, tkhd.start + 12, movieCreated); putU64(t, tkhd.start + 20, movieCreated); putU64(t, durOff, stillUnits + 1);
        } else {
            putU32(t, tkhd.start + 12, movieCreated & 0xFFFFFFFFL); putU32(t, tkhd.start + 16, movieCreated & 0xFFFFFFFFL);
            putU32(t, durOff, stillUnits + 1);
        }
        int ev = t[elst.start + 8] & 255;
        int count = (int) readU32(t, elst.start + 12);
        if (count < 2) throw new Exception("Apple 样式 trak 缺少 edit list");
        int e0 = elst.start + 16;
        if (ev == 1) {
            putU64(t, e0, stillUnits); putU64(t, e0 + 8, -1L); putU64(t, e0 + 20, 1); putU64(t, e0 + 28, 0);
        } else {
            putU32(t, e0, stillUnits); putU32(t, e0 + 4, 0xFFFFFFFFL); putU32(t, e0 + 12, 1); putU32(t, e0 + 16, 0);
        }
        int mv = t[mdhd.start + 8] & 255;
        if (mv == 1) {
            putU64(t, mdhd.start + 12, movieCreated); putU64(t, mdhd.start + 20, movieCreated);
            putU32(t, mdhd.start + 28, movieTimescale); putU64(t, mdhd.start + 32, 1);
        } else {
            putU32(t, mdhd.start + 12, movieCreated & 0xFFFFFFFFL); putU32(t, mdhd.start + 16, movieCreated & 0xFFFFFFFFL);
            putU32(t, mdhd.start + 20, movieTimescale); putU32(t, mdhd.start + 24, 1);
        }
        putU32(t, stsz.start + 12, sample.length);
        putU32(t, stsz.start + 16, 1);
        if (stco != null) {
            putU32(t, stco.start + 12, 1);
            putU32(t, stco.start + 16, sampleOffset);
        } else {
            putU32(t, co64.start + 12, 1);
            putU64(t, co64.start + 16, sampleOffset);
        }
        return t;
    }

    private static byte[] buildMetaBox(String identifier, Date when) throws Exception {
        byte[] hdlrBody = new byte[26];
        hdlrBody[8] = 'm'; hdlrBody[9] = 'd'; hdlrBody[10] = 't'; hdlrBody[11] = 'a';
        ByteArrayOutputStream keys = new ByteArrayOutputStream();
        keys.write(new byte[4]); // version/flags
        writeU32(keys, KEY_NAMES.length);
        for (String name : KEY_NAMES) {
            byte[] nb = name.getBytes(StandardCharsets.US_ASCII);
            writeU32(keys, 8 + nb.length);
            keys.write('m'); keys.write('d'); keys.write('t'); keys.write('a');
            keys.write(nb);
        }
        ByteArrayOutputStream ilst = new ByteArrayOutputStream();
        for (int i = 0; i < KEY_NAMES.length; i++) {
            String key = KEY_NAMES[i];
            int dataType;
            byte[] value;
            if (key.endsWith("live-photo.auto")) { dataType = 22; value = new byte[]{1}; }
            else if (key.equals(CONTENT_IDENTIFIER)) { dataType = 1; value = identifier.getBytes(StandardCharsets.UTF_8); }
            else if (key.endsWith("vitality-score")) { dataType = 23; value = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putFloat(1f).array(); }
            else if (key.endsWith("vitality-scoring-version")) { dataType = 21; value = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(4L).array(); }
            else if (key.endsWith(".make")) { dataType = 1; value = "Apple".getBytes(StandardCharsets.UTF_8); }
            else if (key.endsWith(".model")) { dataType = 1; value = "iPhone".getBytes(StandardCharsets.UTF_8); }
            else if (key.endsWith(".software")) { dataType = 1; value = "17.7.2".getBytes(StandardCharsets.UTF_8); }
            else { dataType = 1; value = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(when).getBytes(StandardCharsets.UTF_8); }
            byte[] dataBox = boxBytes("data", ByteBuffer.allocate(8 + value.length).order(ByteOrder.BIG_ENDIAN).putInt(dataType).putInt(0).put(value).array());
            byte[] item = new byte[8 + dataBox.length];
            putU32(item, 0, item.length);
            putU32(item, 4, i + 1); // ilst 子盒类型是 keys 表的 1 基下标
            System.arraycopy(dataBox, 0, item, 8, dataBox.length);
            ilst.write(item);
        }
        byte[] keysBox = boxBytes("keys", keys.toByteArray());
        byte[] ilstBox = boxBytes("ilst", ilst.toByteArray());
        byte[] hdlrBox = boxBytes("hdlr", hdlrBody);
        byte[] payload = new byte[hdlrBox.length + keysBox.length + ilstBox.length];
        int p = 0;
        System.arraycopy(hdlrBox, 0, payload, p, hdlrBox.length); p += hdlrBox.length;
        System.arraycopy(keysBox, 0, payload, p, keysBox.length); p += keysBox.length;
        System.arraycopy(ilstBox, 0, payload, p, ilstBox.length);
        return boxBytes("meta", payload); // moov 一级是 QuickTime 风格，不能加 version/flags
    }

    private static byte[] boxBytes(String type, byte[] payload) {
        byte[] b = new byte[8 + payload.length];
        putU32(b, 0, b.length);
        byte[] t = type.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(t, 0, b, 4, 4);
        System.arraycopy(payload, 0, b, 8, payload.length);
        return b;
    }

    private static void writeU32(ByteArrayOutputStream o, long v) {
        o.write((int) (v >>> 24) & 255); o.write((int) (v >>> 16) & 255);
        o.write((int) (v >>> 8) & 255); o.write((int) v & 255);
    }

    // ==================== 校验 ====================

    static String readMovieIdentifier(byte[] mov) throws Exception {
        List<Box> tops = boxes(mov, 0, mov.length);
        Box moov = null, mdat = null;
        for (Box b : tops) {
            if ("moov".equals(b.type)) moov = b;
            else if ("mdat".equals(b.type)) mdat = b;
        }
        if (moov == null || mdat == null) throw new Exception("MOV 缺少 moov/mdat");
        for (Box kid : boxes(mov, moov.body(), moov.end)) {
            if (!"meta".equals(kid.type)) continue;
            MapMeta m = readMeta(mov, kid);
            if (m.handlerIsMdta && m.values.containsKey(CONTENT_IDENTIFIER)) return m.values.get(CONTENT_IDENTIFIER);
        }
        throw new Exception("MOV 缺少 mdta content.identifier");
    }

    private static final class MapMeta {
        boolean handlerIsMdta;
        final java.util.Map<String, String> values = new java.util.HashMap<String, String>();
    }

    private static MapMeta readMeta(byte[] b, Box meta) throws Exception {
        // 组装后的 meta 是 QuickTime 风格：直接是 hdlr/keys/ilst 子盒。
        MapMeta out = new MapMeta();
        int p = meta.body();
        List<Box> kids = boxes(b, p, meta.end);
        List<String> keys = new ArrayList<String>();
        int ilstStart = -1, ilstEnd = -1;
        for (Box kid : kids) {
            if ("hdlr".equals(kid.type) && kid.size >= 12) {
                out.handlerIsMdta = b[kid.body() + 8] == 'm' && b[kid.body() + 9] == 'd' && b[kid.body() + 10] == 't' && b[kid.body() + 11] == 'a';
            } else if ("keys".equals(kid.type)) {
                int cnt = (int) readU32(b, kid.body() + 4);
                int q = kid.body() + 8;
                for (int i = 0; i < cnt; i++) {
                    int sz = (int) readU32(b, q);
                    if (sz < 8 || q + sz > kid.end) throw new Exception("MOV keys 结构异常");
                    keys.add(new String(b, q + 8, sz - 8, StandardCharsets.UTF_8));
                    q += sz;
                }
            } else if ("ilst".equals(kid.type)) { ilstStart = kid.body(); ilstEnd = kid.end; }
        }
        if (ilstStart >= 0) {
            int p2 = ilstStart;
            while (p2 + 8 <= ilstEnd) {
                int sz = (int) readU32(b, p2);
                if (sz < 8 || p2 + sz > ilstEnd) throw new Exception("MOV ilst 结构异常");
                int idx = (int) readU32(b, p2 + 4);
                if (idx >= 1 && idx <= keys.size()) {
                    int q = p2 + 8;
                    while (q + 8 <= p2 + sz) {
                        int ds = (int) readU32(b, q);
                        if (ds < 8 || q + ds > p2 + sz) break;
                        if (b[q + 4] == 'd' && b[q + 5] == 'a' && b[q + 6] == 't' && b[q + 7] == 'a') {
                            int dtype = (int) readU32(b, q + 8);
                            if (dtype == 1) {
                                String key = keys.get(idx - 1);
                                if (CONTENT_IDENTIFIER.equals(key))
                                    out.values.put(key, new String(b, q + 16, ds - 16, StandardCharsets.UTF_8));
                            }
                            break;
                        }
                        q += ds;
                    }
                }
                p2 += sz;
            }
        }
        return out;
    }

    static void verifyMovie(byte[] mov, String expectedId, long expectedStillUnits) throws Exception {
        List<Box> tops = boxes(mov, 0, mov.length);
        if (tops.isEmpty() || !"ftyp".equals(tops.get(0).type) || tops.get(0).size < 16)
            throw new Exception("MOV 缺少 QuickTime ftyp");
        Box ftyp = tops.get(0);
        if (!(mov[ftyp.body()] == 'q' && mov[ftyp.body() + 1] == 't' && mov[ftyp.body() + 2] == ' ' && mov[ftyp.body() + 3] == ' '))
            throw new Exception("MOV 不是 qt 品牌");
        Box moov = null, mdat = null;
        for (Box b : tops) {
            if ("moov".equals(b.type)) moov = b;
            else if ("mdat".equals(b.type)) mdat = b;
        }
        if (moov == null || mdat == null) throw new Exception("MOV 缺少 moov/mdat");
        if (!expectedId.equals(readMovieIdentifier(mov))) throw new Exception("MOV content.identifier 不一致");

        long mdatStart = mdat.body(), mdatEnd = mdat.end;
        int metaTracks = 0, chunkRefs = 0;
        boolean stillTimestampFound = false;
        long elapsed = 0;
        for (Box kid : boxes(mov, moov.body(), moov.end)) {
            if (!"trak".equals(kid.type)) continue;
            byte[] trackBytes = new byte[kid.size];
            System.arraycopy(mov, kid.start, trackBytes, 0, kid.size);
            boolean isMetaTrack = containsAscii(trackBytes, STILL_IMAGE_TIME) && containsBytes(trackBytes, "mebx".getBytes(StandardCharsets.US_ASCII));
            if (isMetaTrack) metaTracks++;
            List<Box> all = new ArrayList<Box>();
            collectBoxes(mov, kid.start, kid.end, all);
            for (Box b : all) {
                if ("elst".equals(b.type) && isMetaTrack) {
                    int ev = mov[b.start + 8] & 255;
                    int cnt = (int) readU32(mov, b.start + 12);
                    if (cnt > 0) {
                        long dur = ev == 1 ? readU64(mov, b.start + 16) : readU32(mov, b.start + 16);
                        if (dur == expectedStillUnits) stillTimestampFound = true;
                    }
                }
                if ("stco".equals(b.type) || "co64".equals(b.type)) {
                    int cnt = (int) readU32(mov, b.start + 12);
                    int step = "co64".equals(b.type) ? 8 : 4;
                    for (int i = 0; i < cnt; i++) {
                        int p = b.start + 16 + i * step;
                        long off = "co64".equals(b.type) ? readU64(mov, p) : readU32(mov, p);
                        if (off < mdatStart || off >= mdatEnd) throw new Exception("MOV chunk 偏移不在 mdat 内");
                        chunkRefs++;
                        if (isMetaTrack && i == 0) {
                            if (off + 105 > mdatEnd) throw new Exception("Apple 元数据样本越界");
                            if (readU32(mov, (int) off) != 9 || readU32(mov, (int) off + 4) != 1
                                    || (mov[(int) off + 8] & 255) != 0xFF)
                                throw new Exception("Apple still-image-time 样本异常");
                        }
                    }
                }
            }
        }
        if (metaTracks != 1) throw new Exception("MOV 缺少唯一的 Apple still-image-time 元数据轨");
        if (!stillTimestampFound) throw new Exception("still-image-time 时间位置不匹配");
        if (chunkRefs == 0) throw new Exception("MOV 没有有效媒体块");
    }

    // ==================== 打包 .pvt.zip ====================

    static void writePvtZip(File dst, String stem, byte[] jpeg, byte[] mov) throws Exception {
        String folder = stem + ".pvt";
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(dst))) {
            putZipBytes(zos, folder + "/" + stem + ".JPG", jpeg);
            putZipBytes(zos, folder + "/" + stem + ".MOV", mov);
            String plist = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                    + "<plist version=\"1.0\">\n<dict>\n"
                    + "  <key>PFVideoComplementMetadataVersionKey</key>\n  <string>1</string>\n"
                    + "</dict>\n</plist>\n";
            putZipBytes(zos, folder + "/metadata.plist", plist.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void putZipBytes(ZipOutputStream zos, String name, byte[] data) throws Exception {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    // ==================== 基础工具 ====================

    private static boolean containsAscii(byte[] b, String s) {
        return containsBytes(b, s.getBytes(StandardCharsets.US_ASCII));
    }

    private static boolean containsBytes(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
            return true;
        }
        return false;
    }

    private static List<Box> boxes(byte[] b, int start, int end) throws Exception {
        List<Box> out = new ArrayList<Box>();
        int p = start;
        while (p + 8 <= end) {
            long size = readU32(b, p);
            int hdr = 8;
            if (size == 1) {
                if (p + 16 > end) throw new Exception("box 头部截断");
                size = readU64(b, p + 8);
                hdr = 16;
            } else if (size == 0) size = end - p;
            if (size < hdr || p + size > end) throw new Exception("box 长度异常");
            String type = new String(b, p + 4, 4, StandardCharsets.ISO_8859_1);
            out.add(new Box(p, (int) size, hdr, type));
            p += (int) size;
        }
        if (p != end) throw new Exception("box 尾部有残缺数据");
        return out;
    }

    private static void collectBoxes(byte[] b, int start, int end, List<Box> out) throws Exception {
        for (Box box : boxes(b, start, end)) {
            out.add(box);
            for (String c : CONTAINERS) {
                if (c.equals(box.type)) {
                    collectBoxes(b, box.body(), box.end, out);
                    break;
                }
            }
        }
    }

    private static int shiftChunkOffsets(byte[] moovBody, long delta, long oldStart, long oldEnd, long newStart, long newEnd) throws Exception {
        List<Box> all = new ArrayList<Box>();
        collectBoxes(moovBody, 0, moovBody.length, all);
        int count = 0;
        for (Box b : all) {
            if ("stco".equals(b.type) || "co64".equals(b.type)) {
                boolean wide = "co64".equals(b.type);
                int n = (int) readU32(moovBody, b.start + 12);
                int step = wide ? 8 : 4;
                for (int i = 0; i < n; i++) {
                    int p = b.start + 16 + i * step;
                    long v = wide ? readU64(moovBody, p) : readU32(moovBody, p);
                    if (v < oldStart || v >= oldEnd) throw new Exception("源视频 chunk 不在 mdat 内");
                    long nv = v + delta;
                    if (nv < newStart || nv >= newEnd) throw new Exception("新 chunk 偏移越界");
                    if (wide) putU64(moovBody, p, nv); else putU32(moovBody, p, nv);
                    count++;
                }
            }
        }
        return count;
    }

    private static List<Entry> readIfd(byte[] b, int off) throws Exception {
        if (off <= 0 || off + 2 > b.length) throw new Exception("Exif IFD 偏移越界");
        int n = readU16(b, off);
        if (n > 512 || off + 2 + 12 * n + 4 > b.length) throw new Exception("Exif IFD 越界");
        List<Entry> out = new ArrayList<Entry>();
        for (int i = 0; i < n; i++) {
            int p = off + 2 + i * 12;
            int tag = readU16(b, p), type = readU16(b, p + 2);
            int cnt = (int) readU32(b, p + 4);
            int size = typeSize(type) * cnt;
            byte[] raw = new byte[12];
            System.arraycopy(b, p, raw, 0, 12);
            byte[] data;
            if (size <= 4) {
                data = new byte[4]; System.arraycopy(b, p + 8, data, 0, 4);
            } else {
                int vo = (int) readU32(b, p + 8);
                if (vo < 0 || vo + size > b.length) throw new Exception("Exif 值越界");
                data = new byte[size]; System.arraycopy(b, vo, data, 0, size);
            }
            out.add(new Entry(tag, type, cnt, data));
        }
        return out;
    }

    private static int valueInt(byte[] tiff, Entry e) throws Exception {
        if (e.type == TYPE_SHORT) return readU16(e.data, 0);
        if (e.type == TYPE_LONG) return (int) readU32(e.data, 0);
        throw new Exception("Exif 数值类型异常");
    }

    private static byte[] valueBytes(byte[] tiff, Entry e) throws Exception {
        int size = typeSize(e.type) * e.count;
        if (size <= 4) {
            byte[] r = new byte[size]; System.arraycopy(e.data, 0, r, 0, size); return r;
        }
        // readIfd 已按偏移取出，data 就是值本身
        return e.data.clone();
    }

    private static int typeSize(int type) {
        switch (type) {
            case 1: case 2: case 6: case 7: return 1;
            case 3: case 8: return 2;
            case 4: case 9: case 11: return 4;
            case 5: case 10: case 12: return 8;
            default: return 1;
        }
    }

    private static int readU16(byte[] b, int p) { return ((b[p] & 255) << 8) | (b[p + 1] & 255); }
    private static long readU32(byte[] b, int p) { return ((long) (b[p] & 255) << 24) | ((b[p + 1] & 255) << 16) | ((b[p + 2] & 255) << 8) | (b[p + 3] & 255); }
    private static long readU64(byte[] b, int p) { return (readU32(b, p) << 32) | readU32(b, p + 4); }
    private static void putU16(byte[] b, int p, int v) { b[p] = (byte) (v >>> 8); b[p + 1] = (byte) v; }
    private static void putU32(byte[] b, int p, long v) { b[p] = (byte) (v >>> 24); b[p + 1] = (byte) (v >>> 16); b[p + 2] = (byte) (v >>> 8); b[p + 3] = (byte) v; }
    private static void putU64(byte[] b, int p, long v) { putU32(b, p, v >>> 32); putU32(b, p + 4, v); }
}
