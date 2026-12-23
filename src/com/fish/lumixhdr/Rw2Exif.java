package com.fish.lumixhdr;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.HashMap;

/**
 * 松下 RW2 的 EXIF / MakerNote 解析。
 *
 * 为什么自己写：
 *   PIL / exifread 都不认 RW2（文件头魔数 0x55，不是标准 TIFF 的 0x2A）
 *   Android 的 ExifInterface 同样不支持 RW2
 *
 * 关键用途：读出 MakerNote 里的 0x002A BurstMode。
 *   2 = AEB（自动曝光包围）—— 相机自己标的，判断包围曝光最硬的依据
 *   0 = 关闭（普通照片）
 * 0x002B 是组内序号，从 1 开始。
 */
public final class Rw2Exif {

    public static final int TAG_EXIF_IFD = 0x8769;
    public static final int TAG_DATETIME_ORIGINAL = 0x9003;
    public static final int TAG_EXPOSURE_BIAS = 0x9204;

    /** 松下 MakerNote 里我们关心的三个 */
    public static final int MN_TIME_SINCE_POWER_ON = 0x0029;
    public static final int MN_BURST_MODE = 0x002A;
    public static final int MN_SEQUENCE = 0x002B;

    public static final int BURST_OFF = 0;
    public static final int BURST_ON = 1;
    public static final int BURST_AEB = 2;

    public String path = "";
    public String name = "";
    /** 文件字节数，参与「已处理」指纹 */
    public long fileSize = 0;

    public float ev;
    public String dateTime = "";
    /** EXIF 0x0112，内嵌预览没带方向标记，要靠它手动转正 */
    public int orientation = 1;
    public String make = "";
    public String model = "";

    private final HashMap<Integer, String> strs = new HashMap<>();

    public int burstMode = -1;     // -1 = 没读到
    public int sequence = 0;
    public long powerOnMs = 0;

    public boolean isAeb() {
        return burstMode == BURST_AEB;
    }

    // ------------------------------------------------------------------

    private static final byte[] PANA_SIG = {'P', 'a', 'n', 'a', 's', 'o', 'n', 'i', 'c', 0, 0, 0};

    public static Rw2Exif read(File f) {
        Rw2Exif out = new Rw2Exif();
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            long len = Math.min(raf.length(), 1024 * 1024);   // 头部 1MB 足够
            byte[] buf = new byte[(int) len];
            raf.readFully(buf);
            out.parse(buf);
        } catch (Throwable t) {
            // 解析失败就返回默认值，不要抛
        } finally {
            if (raf != null) try { raf.close(); } catch (Throwable ignored) { }
        }
        try { out.fileSize = f.length(); } catch (Throwable ignored) { }
        return out;
    }

    private void parse(byte[] buf) {
        if (buf.length < 16) return;

        // JPG 的话先跳到 APP1 里的 TIFF 段
        int start = 0;
        if ((buf[0] & 0xFF) == 0xFF && (buf[1] & 0xFF) == 0xD8) {
            int i = 2;
            while (i + 10 < buf.length) {
                if ((buf[i] & 0xFF) != 0xFF) break;
                int marker = buf[i + 1] & 0xFF;
                int segLen = ((buf[i + 2] & 0xFF) << 8) | (buf[i + 3] & 0xFF);
                if (marker == 0xE1
                        && buf[i + 4] == 'E' && buf[i + 5] == 'x' && buf[i + 6] == 'i' && buf[i + 7] == 'f') {
                    start = i + 10;
                    break;
                }
                i += 2 + segLen;
            }
        }

        if (buf.length < start + 8) return;
        boolean le;
        if (buf[start] == 'I' && buf[start + 1] == 'I') le = true;
        else if (buf[start] == 'M' && buf[start + 1] == 'M') le = false;
        else return;

        int magic = u16(buf, start + 2, le);
        if (magic != 42 && magic != 85) return;     // 42 = TIFF, 85 = RW2

        int ifdOff = (int) u32(buf, start + 4, le) + start;
        HashMap<Integer, long[]> tags = new HashMap<>();
        // ★ base = TIFF 头相对整个文件的偏移：
        //   RW2 的 TIFF 头就在 0，base=0；JPG 的 TIFF 头在 APP1 段里（我们的 buffer 里 start=12）。
        //   EXIF 里所有「值偏移」都是相对 TIFF 基址的，必须 +base ——
        //   不加的话 JPG 的 Make/Model/DateTimeOriginal 全读成空，
        //   HdrBoot.group() 会因为 dateTime 都是 "" 把不同时间拍的 AEB 组混在一起，整组识别不出来。
        //   这是「相机只传 JPG 时新拍的照片永远不合成」的根因。
        readIfd(buf, ifdOff, le, 0, start, tags, strs);

        String mk = strs.get(0x010F); if (mk != null) make = mk;
        String md = strs.get(0x0110); if (md != null) model = md;
        String dt = strs.get(TAG_DATETIME_ORIGINAL);
        // v74：很多「经相机传输」的 JPG 只有 IFD0 的 DateTime(0x0132)，没有
        // DateTimeOriginal(0x9003)。以前 fallback 缺失 → dateTime 全空 → 分组/去重全乱。
        if (dt == null || dt.trim().isEmpty()) dt = strs.get(0x0132);
        if (dt != null) dateTime = dt;
        long[] oriTag = tags.get(0x0112);
        if (oriTag != null) orientation = (int) oriTag[0];
        long[] evTag = tags.get(TAG_EXPOSURE_BIAS);
        if (evTag != null && evTag[1] != 0) ev = (float) ((double) evTag[0] / evTag[1]);

        parseMakerNote(buf);
    }

    /** MakerNote：'Panasonic' + 3 个 0，之后是小端 IFD（没有自己的字节序标记） */
    private void parseMakerNote(byte[] buf) {
        int sig = indexOf(buf, PANA_SIG);
        if (sig < 0) return;
        int base = sig + 12;
        if (base + 2 > buf.length) return;

        int n = u16(buf, base, true);
        if (n <= 0 || n > 500) return;

        for (int i = 0; i < n; i++) {
            int p = base + 2 + i * 12;
            if (p + 12 > buf.length) break;
            int tag = u16(buf, p, true);
            int typ = u16(buf, p + 2, true);
            long cnt = u32(buf, p + 4, true);
            int size = typeSize(typ);
            long total = size * cnt;
            if (total <= 0 || total > 64) continue;   // 只要标量

            int vp = total <= 4 ? p + 8 : (int) u32(buf, p + 8, true);
            if (vp < 0 || vp + total > buf.length) continue;

            long v;
            if (typ == 3) v = u16(buf, vp, true);
            else if (typ == 4) v = u32(buf, vp, true);
            else continue;

            if (tag == MN_BURST_MODE) burstMode = (int) v;
            else if (tag == MN_SEQUENCE) sequence = (int) v;
            else if (tag == MN_TIME_SINCE_POWER_ON) powerOnMs = v;
        }
    }

    // ------------------------------------------------------------------

    private static void readIfd(byte[] buf, int off, boolean le, int depth, int base,
                                HashMap<Integer, long[]> out, HashMap<Integer, String> strsOut) {
        if (depth > 2 || off <= 0 || off + 2 > buf.length) return;
        int n = u16(buf, off, le);
        if (n <= 0 || n > 500) return;

        for (int i = 0; i < n; i++) {
            int p = off + 2 + i * 12;
            if (p + 12 > buf.length) break;
            int tag = u16(buf, p, le);
            int typ = u16(buf, p + 2, le);
            long cnt = u32(buf, p + 4, le);
            int size = typeSize(typ);
            long total = size * cnt;
            if (total <= 0) continue;

            int vp = total <= 4 ? p + 8 : (int) u32(buf, p + 8, le) + base;
            if (vp < 0 || vp + total > buf.length) continue;

            if (typ == 3) {
                out.put(tag, new long[]{u16(buf, vp, le), 0});
            } else if (typ == 4) {
                out.put(tag, new long[]{u32(buf, vp, le), 0});
            } else if (typ == 5 || typ == 10) {
                long num = (int) u32(buf, vp, le);
                long den = (int) u32(buf, vp + 4, le);
                if (den != 0) out.put(tag, new long[]{num, den});
            } else if (typ == 2) {
                // ASCII 直接解出来存着，偏移和长度在这之后没用了
                int n2 = (int) Math.min(total, 128);
                StringBuilder sb = new StringBuilder(n2);
                for (int k = 0; k < n2; k++) {
                    byte c = buf[vp + k];
                    if (c == 0) break;
                    sb.append((char) (c & 0xFF));
                }
                strsOut.put(tag, sb.toString());
            }

            if (tag == TAG_EXIF_IFD && typ == 4) {
                // EXIF 子 IFD 的偏移同样相对 TIFF 基址
                readIfd(buf, (int) u32(buf, vp, le) + base, le, depth + 1, base, out, strsOut);
            }
        }
    }

    private static int typeSize(int typ) {
        switch (typ) {
            case 1: case 2: case 6: case 7: return 1;
            case 3: case 8: return 2;
            case 4: case 9: case 11: return 4;
            case 5: case 10: case 12: return 8;
            default: return 0;
        }
    }

    private static int u16(byte[] b, int o, boolean le) {
        if (o + 2 > b.length) return 0;
        return le ? ((b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8))
                  : (((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF));
    }

    private static long u32(byte[] b, int o, boolean le) {
        if (o + 4 > b.length) return 0;
        if (le) {
            return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8)
                    | ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24);
        }
        return ((b[o] & 0xFFL) << 24) | ((b[o + 1] & 0xFFL) << 16)
                | ((b[o + 2] & 0xFFL) << 8) | (b[o + 3] & 0xFFL);
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
