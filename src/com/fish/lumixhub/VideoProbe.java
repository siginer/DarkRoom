package com.fish.lumixhub;

import android.app.Activity;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Range;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 视频「这台设备解不解得动」探测：先弄清文件真实编码，再对照本机解码器能力给中文结论。
 *
 * <p>为什么要有它：相机（尤其 Lumix）拍的 MOV 可能是 10-bit HEVC、4K 以上、超高码率，
 * 手机解不了的时候播放 / 剪辑调色 / 转 Live 都是黑屏或静默失败，用户完全不知道原因。
 * 这里把「为什么解不了 + 怎么办」写成一句人话，直接弹给用户。</p>
 *
 * <p>两条探测路径：
 * <ol>
 *   <li>{@link MediaExtractor} + {@link MediaFormat}：拿 mime / profile / 宽高 / 码率（首选）；</li>
 *   <li>{@link #parseAtoms(File)} 自己走 MP4/MOV 的 atoms（moov → trak → mdia → minf → stbl → stsd），
 *       读 hvcC / avcC / colr 拿 fourcc、profile、tier、level、色度、位深 —— MediaExtractor
 *       解析失败时的兜底，同时补齐 MediaExtractor 拿不到的位深。</li>
 * </ol>
 * 判定用 {@link MediaCodecList}（REGULAR_CODECS，含软件解码器）的真实能力，尺寸 / 10-bit / 码率分开判。</p>
 *
 * <p>铁律：探测失败（解析不出来、拿不到能力）一律按「未知」处理，{@link Result#unknown} 为 true，
 * 调用方照旧走原流程，绝不因此拦住用户。只有明确判定解不了（{@link Result#blocked}）才提示，
 * 而且提示里带「仍然继续」，不会把能播的视频锁死。</p>
 *
 * <p>纯 Java 部分（atoms 解析 + 判定 + 文案）不碰 android.*，可以脱离设备单测：
 * 用 android.jar 编译本文件，在桌面 JVM 上只跑这几个方法即可（android 类是惰性加载的）。</p>
 */
public final class VideoProbe {

    private VideoProbe() { }

    // HEVC 档位（与 MediaCodecInfo.CodecProfileLevel 的取值一致，这里写死是为了纯 Java 可测）
    public static final int HEVC_PROFILE_MAIN = 1;
    public static final int HEVC_PROFILE_MAIN10 = 2;
    public static final int HEVC_PROFILE_MAIN_STILL = 4;
    public static final int HEVC_PROFILE_MAIN10_HDR10 = 4096;
    public static final int HEVC_PROFILE_MAIN10_HDR10_PLUS = 8192;

    /** 单个 atom：起止位置 + 类型。 */
    private static final class Atom {
        long start;
        long body;
        long end;
        String type;
    }

    /** 探测到的视频编码信息。字段全是「不知道就是 0 / null」，不猜。 */
    public static final class Info {
        /** MediaExtractor 给的 mime，例如 video/hevc；atoms 兜底时由 fourcc 反推。 */
        public String mime;
        /** stsd 里的编码 fourcc，例如 hvc1 / avc1 / apcn。 */
        public String fourcc;
        /** 容器主品牌，例如 qt（MOV）、isom（MP4）。 */
        public String containerBrand;
        /** 音轨 fourcc，例如 lpcm（相机原始 PCM）。 */
        public String audioFourcc;
        public int width;
        public int height;
        /** 码率（bps）。 */
        public long bitrate;
        /** 码率是按文件大小 / 时长估算出来的，不是容器里写的。 */
        public boolean bitrateEstimated;
        public int frameRate;
        /** 档位：HEVC 用 HEVC_PROFILE_*，AVC 用 MediaCodecInfo 的 AVCProfile*。 */
        public int profile;
        public int level;
        public boolean highTier;
        /** 色度格式：0 = 4:2:0，1 = 4:2:2，2 = 4:4:4；-1 = 不知道。 */
        public int chromaFormat = -1;
        public int bitDepthLuma;
        public int bitDepthChroma;
        public int colorStandard;
        /** hvcC / avcC 里的原始 profile_idc 与 level_idc（只作记录，判定用上面的 profile / level）。 */
        public int profileIdc;
        public int levelIdc;
        /** colr(nclx) 的三原色 / 传递函数 / 矩阵系数。 */
        public int primaries;
        public int transfer;
        public int matrix;
        public long durationUs;
        /** 探测来源：extractor / atoms / extractor+atoms。 */
        public String source = "";
    }

    /** 一个解码器的能力（从 MediaCodecList 抄下来的纯数据）。 */
    public static final class Caps {
        public String name = "";
        public String mime = "";
        public boolean software;
        public int maxW;
        public int maxH;
        public long maxBitrate;
        /** 声明的尺寸范围是否可信。 */
        public boolean sizeKnown;
        /** 针对当前视频尺寸，isSizeSupported 的结果（sizeKnown 为 false 时无意义）。 */
        public boolean sizeOk;
        /** 声明的码率上限是否可信。 */
        public boolean bitrateKnown;
        /** 声明支持的档位；空 = 未知（按「不拦」处理）。 */
        public int[] profiles = new int[0];
    }

    /** 探测结论。 */
    public static final class Result {
        /** true = 明确判定本机解不了，需要给用户看中文诊断。 */
        public boolean blocked;
        /** true = 探测不出来（解析失败 / 拿不到解码器能力），调用方照旧走原流程。 */
        public boolean unknown;
        /** 静态判定说解不了、但平台实际能解（findDecoderForFormat 或试解成功），已放行。 */
        public boolean rescued;
        public String mime = "";
        /** 探测来源：extractor / atoms / extractor+atoms。 */
        public String source = "";
        public Info info;
        public boolean noDecoder;
        public boolean sizeExceeded;
        public boolean tenBitUnsupported;
        public boolean profileUnsupported;
        public boolean bitrateTooHigh;
        /** 技术原因（中文，分号分隔）。 */
        public String reason = "";
        /** 出路（中文，分号分隔）。 */
        public String advice = "";
        /** 给用户看的一句话：真实原因 + 出路。 */
        public String message = "";
    }

    // ==================== Android 侧：整体探测 ====================

    /**
     * 探测一个视频文件本机能不能解码。必须在后台线程调用（会读文件、可能试解一帧）。
     * 任何异常都收敛成「未知」，不会抛给调用方。
     */
    public static Result probe(File f) {
        Result unknown = new Result();
        unknown.unknown = true;
        if (f == null || !f.isFile()) return unknown;
        try {
            Ex ex = fromExtractor(f);
            Info atoms = parseAtoms(f);
            Info info = merge(ex == null ? null : ex.info, atoms, f.length());
            if (info == null) return unknown;
            List<Caps> caps;
            try {
                caps = decoderCaps(info);
            } catch (Throwable t) {
                return unknown;
            }
            Result r = judge(info, caps);
            if (r.unknown || !r.blocked) return r;
            // 静态能力表偶尔会漏报（比如硬件解码器没把 Main 10 写进 profileLevels），
            // 所以下结论之前再给平台两次机会：先问它「有没有解码器认这个格式」，再真解一帧。
            if (rescuedByFormat(ex)) {
                r.blocked = false;
                r.rescued = true;
                r.message = "";
                return r;
            }
            if (smokeDecode(f) == 1) {
                r.blocked = false;
                r.rescued = true;
                r.message = "";
                return r;
            }
            return r;
        } catch (Throwable t) {
            try { Diag.log("vprobe", "探测失败，按未知处理：" + t); } catch (Throwable ignored) { }
            return unknown;
        }
    }

    /** 不可解码时弹中文诊断；可解码 / 未知时直接放行。返回 true = 可以继续走原流程。 */
    public static boolean promptIfBlocked(Activity a, Result r, Runnable onContinue) {
        if (a == null || r == null || !r.blocked || r.message == null || r.message.length() == 0) {
            if (onContinue != null) onContinue.run();
            return true;
        }
        try {
            UiDialog.confirm(a, "当前设备无法解码这段视频", r.message,
                    "仍然继续", onContinue, "取消", null);
        } catch (Throwable t) {
            // 弹窗都弹不出来就别拦人
            if (onContinue != null) onContinue.run();
            return true;
        }
        return false;
    }

    /** MediaExtractor 解析结果 + 它给的原始 MediaFormat（试解码 / findDecoderForFormat 要用）。 */
    private static final class Ex {
        Info info;
        MediaFormat format;
    }

    private static Ex fromExtractor(File f) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            int n = ex.getTrackCount();
            for (int i = 0; i < n; i++) {
                MediaFormat mf = ex.getTrackFormat(i);
                if (mf == null) continue;
                String mime = mf.getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.toLowerCase(Locale.US).startsWith("video/")) continue;
                Info info = new Info();
                info.mime = mime;
                info.width = intOf(mf, MediaFormat.KEY_WIDTH);
                info.height = intOf(mf, MediaFormat.KEY_HEIGHT);
                info.bitrate = intOf(mf, MediaFormat.KEY_BIT_RATE);
                info.frameRate = intOf(mf, MediaFormat.KEY_FRAME_RATE);
                info.profile = intOf(mf, MediaFormat.KEY_PROFILE);
                info.level = intOf(mf, MediaFormat.KEY_LEVEL);
                info.colorStandard = intOf(mf, MediaFormat.KEY_COLOR_STANDARD);
                long dur = longOf(mf, MediaFormat.KEY_DURATION);
                info.durationUs = dur;
                info.source = "extractor";
                Ex out = new Ex();
                out.info = info;
                out.format = mf;
                return out;
            }
            return null;
        } catch (Throwable t) {
            try { Diag.log("vprobe", "MediaExtractor 解析失败：" + t); } catch (Throwable ignored) { }
            return null;
        } finally {
            try { ex.release(); } catch (Throwable ignored) { }
        }
    }

    private static int intOf(MediaFormat mf, String key) {
        try {
            if (!mf.containsKey(key)) return 0;
            return mf.getInteger(key);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static long longOf(MediaFormat mf, String key) {
        try {
            if (!mf.containsKey(key)) return 0L;
            return mf.getLong(key);
        } catch (Throwable t) {
            return 0L;
        }
    }

    /** 列出本机所有能解这个 mime 的解码器（含软件解码器）及其能力。 */
    private static List<Caps> decoderCaps(Info info) {
        List<Caps> out = new ArrayList<Caps>();
        String mime = info.mime != null && info.mime.length() > 0 ? info.mime : mimeFromFourcc(info.fourcc);
        if (mime == null || mime.length() == 0) return out;
        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        MediaCodecInfo[] infos = list.getCodecInfos();
        if (infos == null) return out;
        boolean hasSize = info.width > 0 && info.height > 0;
        for (int i = 0; i < infos.length; i++) {
            MediaCodecInfo ci = infos[i];
            if (ci == null) continue;
            try {
                if (ci.isEncoder()) continue;
            } catch (Throwable ignored) { }
            String[] types;
            try {
                types = ci.getSupportedTypes();
            } catch (Throwable t) {
                continue;
            }
            if (types == null) continue;
            boolean match = false;
            for (int k = 0; k < types.length; k++) {
                if (types[k] != null && mime.equalsIgnoreCase(types[k])) { match = true; break; }
            }
            if (!match) continue;
            MediaCodecInfo.CodecCapabilities cc;
            try {
                cc = ci.getCapabilitiesForType(mime);
            } catch (Throwable t) {
                continue;
            }
            if (cc == null) continue;
            MediaCodecInfo.VideoCapabilities vc = null;
            try {
                vc = cc.getVideoCapabilities();
            } catch (Throwable ignored) { }
            if (vc == null) continue;   // 不是视频解码器，别拿它下结论
            Caps c = new Caps();
            try { c.name = ci.getName(); } catch (Throwable ignored) { }
            c.mime = mime;
            try { c.software = ci.isSoftwareOnly(); } catch (Throwable ignored) { }
            try {
                MediaCodecInfo.CodecProfileLevel[] pls = cc.profileLevels;
                if (pls != null && pls.length > 0) {
                    int[] ps = new int[pls.length];
                    int n = 0;
                    for (int k = 0; k < pls.length; k++) {
                        if (pls[k] == null) continue;
                        ps[n++] = pls[k].profile;
                    }
                    int[] trimmed = new int[n];
                    System.arraycopy(ps, 0, trimmed, 0, n);
                    c.profiles = trimmed;
                }
            } catch (Throwable ignored) { }
            try {
                Range<Integer> w = vc.getSupportedWidths();
                Range<Integer> h = vc.getSupportedHeights();
                if (w != null && h != null) {
                    c.maxW = w.getUpper();
                    c.maxH = h.getUpper();
                    c.sizeKnown = true;
                }
            } catch (Throwable ignored) { }
            try {
                if (hasSize && c.sizeKnown) c.sizeOk = vc.isSizeSupported(info.width, info.height);
            } catch (Throwable ignored) {
                c.sizeKnown = false;
            }
            try {
                Range<Integer> br = vc.getBitrateRange();
                if (br != null) {
                    c.maxBitrate = br.getUpper();
                    c.bitrateKnown = true;
                }
            } catch (Throwable ignored) { }
            out.add(c);
        }
        return out;
    }

    private static boolean rescuedByFormat(Ex ex) {
        if (ex == null || ex.format == null) return false;
        try {
            String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(ex.format);
            return name != null && name.length() > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 真解一帧试试（不挂 Surface，解到 ByteBuffer）。返回 1 = 解出来了，-1 = 说明不了问题。
     * 只有静态判定已经说「解不了」时才会走到这里，正常视频完全不受影响。
     */
    private static int smokeDecode(File f) {
        MediaExtractor ex = null;
        MediaCodec codec = null;
        try {
            ex = new MediaExtractor();
            ex.setDataSource(f.getAbsolutePath());
            int track = -1;
            MediaFormat fmt = null;
            int n = ex.getTrackCount();
            for (int i = 0; i < n; i++) {
                MediaFormat mf = ex.getTrackFormat(i);
                if (mf == null) continue;
                String m = mf.getString(MediaFormat.KEY_MIME);
                if (m != null && m.toLowerCase(Locale.US).startsWith("video/")) { track = i; fmt = mf; break; }
            }
            if (track < 0 || fmt == null) return -1;
            ex.selectTrack(track);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            if (mime == null) return -1;
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(fmt, null, null, 0);
            codec.start();
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            long deadline = System.currentTimeMillis() + 3000L;
            boolean inputDone = false;
            while (System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(10000L);
                    if (in >= 0) {
                        ByteBuffer bb = codec.getInputBuffer(in);
                        int sz = bb == null ? -1 : ex.readSampleData(bb, 0);
                        if (sz < 0) {
                            codec.queueInputBuffer(in, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(in, 0, sz, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(bi, 10000L);
                if (out >= 0) {
                    boolean eos = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    boolean got = bi.size > 0;
                    codec.releaseOutputBuffer(out, false);
                    if (got) return 1;
                    if (eos) return -1;
                }
            }
            return -1;
        } catch (Throwable t) {
            try { Diag.log("vprobe", "试解失败：" + t); } catch (Throwable ignored) { }
            return -1;
        } finally {
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Throwable ignored) { }
            try { if (ex != null) ex.release(); } catch (Throwable ignored) { }
        }
    }

    // ==================== 纯 Java：atoms 兜底解析 ====================

    /** 一条轨道（trak）里我们关心的东西。 */
    private static final class Track {
        String handler;
        String sampleFourcc;
        String audioFourcc;
        int width;
        int height;
        int displayW;
        int displayH;
        int profileIdc;
        int levelIdc;
        boolean highTier;
        int chromaFormat = -1;
        int bitDepthLuma;
        int bitDepthChroma;
        int primaries;
        int transfer;
        int matrix;
        long durationUs;
    }

    /**
     * 自己解析 MP4 / MOV 的 atoms，拿 fourcc / profile / tier / level / 色度 / 位深 / 宽高。
     *
     * <p>只读必要片段：顶层和容器层只读每个 atom 的头（8 或 16 字节），mdat 直接跳过，
     * 只有 stsd / hvcC / avcC / colr / tkhd / mdhd 这些小 atom 才真的读内容，stsd 最多读 1 MB。
     * 160 MB 的 MOV 也是秒回。</p>
     *
     * @return 解析不出来返回 null（调用方按「未知」处理，不拦用户）
     */
    public static Info parseAtoms(File f) {
        if (f == null || !f.isFile()) return null;
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            long len = raf.length();
            if (len < 16L) return null;
            Info info = new Info();
            info.source = "atoms";
            walk(raf, 0L, len, 0, null, info);
            if (info.fourcc == null && info.containerBrand == null) return null;
            if (info.mime == null) info.mime = mimeFromFourcc(info.fourcc);
            if (info.profile <= 0) info.profile = profileFromIdc(info.fourcc, info.profileIdc);
            if (info.level <= 0) info.level = info.levelIdc;
            return info;
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (raf != null) raf.close(); } catch (Throwable ignored) { }
        }
    }

    private static void walk(RandomAccessFile raf, long start, long end, int depth, Track t, Info info) {
        if (depth > 8) return;
        long pos = start;
        int guard = 0;
        while (pos + 8L <= end && guard++ < 8192) {
            Atom a = readAtom(raf, pos, end);
            if (a == null || a.end <= pos) break;
            handleAtom(raf, a, depth, t, info);
            pos = a.end;
        }
    }

    private static void handleAtom(RandomAccessFile raf, Atom a, int depth, Track t, Info info) {
        String type = a.type;
        if ("moov".equals(type)) {
            walk(raf, a.body, a.end, depth + 1, null, info);
        } else if ("trak".equals(type)) {
            Track nt = new Track();
            walk(raf, a.body, a.end, depth + 1, nt, info);
            mergeTrack(info, nt);
        } else if ("mdia".equals(type) || "minf".equals(type) || "stbl".equals(type)) {
            walk(raf, a.body, a.end, depth + 1, t, info);
        } else if ("ftyp".equals(type)) {
            if (depth == 0 && a.body + 4L <= a.end) {
                byte[] b = read(raf, a.body, 4);
                String brand = b == null ? null : fourcc(b, 0);
                if (brand != null) info.containerBrand = brand.trim();   // "qt  " 后面是空格补位
            }
        } else if (t == null) {
            return;
        } else if ("hdlr".equals(type)) {
            byte[] b = read(raf, a.body, 12);
            if (b != null && b.length >= 12) t.handler = fourcc(b, 8);
        } else if ("tkhd".equals(type)) {
            byte[] b = read(raf, a.body, 96);
            if (b != null && b.length >= 84) {
                int ver = b[0] & 0xFF;
                int off = ver == 1 ? 88 : 76;
                if (off + 8 <= b.length) {
                    t.displayW = (int) (u32(b, off) / 65536L);
                    t.displayH = (int) (u32(b, off + 4) / 65536L);
                }
            }
        } else if ("mdhd".equals(type)) {
            byte[] b = read(raf, a.body, 36);
            if (b != null && b.length >= 24) {
                int ver = b[0] & 0xFF;
                long ts;
                long dur;
                if (ver == 1) {
                    if (b.length < 32) return;
                    ts = u32(b, 20);
                    dur = u64(b, 24);
                } else {
                    ts = u32(b, 12);
                    dur = u32(b, 16);
                }
                if (ts > 0L && dur > 0L) t.durationUs = (long) (dur * 1000000.0 / ts);
            }
        } else if ("stsd".equals(type)) {
            parseStsd(raf, a, t);
        }
    }

    private static Atom readAtom(RandomAccessFile raf, long pos, long limit) {
        if (pos + 8L > limit) return null;
        byte[] h = read(raf, pos, 8);
        if (h == null) return null;
        long size = u32(h, 0);
        int hdr = 8;
        if (size == 1L) {
            if (pos + 16L > limit) return null;
            byte[] h2 = read(raf, pos + 8L, 8);
            if (h2 == null) return null;
            size = u64(h2, 0);
            hdr = 16;
        } else if (size == 0L) {
            size = limit - pos;
        }
        if (size < hdr) return null;
        long end = pos + size;
        if (end > limit || end < pos) end = limit;   // 尾部被截断也尽量读到头
        Atom a = new Atom();
        a.start = pos;
        a.body = pos + hdr;
        a.end = end;
        a.type = fourcc(h, 4);
        return a;
    }

    private static void parseStsd(RandomAccessFile raf, Atom a, Track t) {
        long size = a.end - a.body;
        if (size < 16L) return;
        int cap = (int) Math.min(size, 1L << 20);
        byte[] b = read(raf, a.body, cap);
        if (b == null || b.length < 16) return;
        long count = u32(b, 4);
        int q = 8;
        for (long i = 0; i < count && q + 8 <= b.length; i++) {
            long esize = u32(b, q);
            if (esize < 8L) break;
            String fc = fourcc(b, q + 4);
            int eEnd = (int) Math.min((long) b.length, q + esize);
            if (isVideoFourcc(fc)) {
                if (t.sampleFourcc == null) t.sampleFourcc = fc;
                if (q + 36 <= b.length) {
                    t.width = u16(b, q + 32);
                    t.height = u16(b, q + 34);
                }
                parseSampleEntryChildren(b, q + 86, eEnd, t);
            } else if (isAudioFourcc(fc)) {
                if (t.audioFourcc == null) t.audioFourcc = fc;
            }
            if (q + esize > b.length) break;
            q += (int) esize;
        }
    }

    /** 视频 sample entry 后面挂的小 atom：hvcC / avcC / colr。 */
    private static void parseSampleEntryChildren(byte[] b, int start, int end, Track t) {
        int child = start;
        int guard = 0;
        while (child + 8 <= end && guard++ < 256) {
            long csz = u32(b, child);
            if (csz < 8L) break;
            String ctyp = fourcc(b, child + 4);
            int cb = child + 8;
            int cEnd = (int) Math.min((long) end, child + csz);
            if ("hvcC".equals(ctyp) && cb + 19 <= cEnd) {
                int pb = b[cb + 1] & 0xFF;
                t.highTier = ((pb >> 5) & 1) == 1;
                t.profileIdc = pb & 0x1F;
                t.levelIdc = b[cb + 12] & 0xFF;
                t.chromaFormat = b[cb + 16] & 3;
                t.bitDepthLuma = (b[cb + 17] & 7) + 8;
                t.bitDepthChroma = (b[cb + 18] & 7) + 8;
            } else if ("avcC".equals(ctyp) && cb + 4 <= cEnd) {
                t.profileIdc = b[cb + 1] & 0xFF;
                t.levelIdc = b[cb + 3] & 0xFF;
            } else if ("colr".equals(ctyp) && cb + 10 <= cEnd) {
                if ("nclx".equals(fourcc(b, cb))) {
                    t.primaries = u16(b, cb + 4);
                    t.transfer = u16(b, cb + 6);
                    t.matrix = u16(b, cb + 8);
                }
            }
            if (child + csz > end) break;
            child += (int) csz;
        }
    }

    private static void mergeTrack(Info info, Track t) {
        boolean video = "vide".equals(t.handler) || (t.handler == null && t.sampleFourcc != null);
        if (!video) {
            if (t.audioFourcc != null && info.audioFourcc == null) info.audioFourcc = t.audioFourcc;
            return;
        }
        if (t.sampleFourcc == null) return;
        info.fourcc = t.sampleFourcc;
        info.width = t.width > 0 ? t.width : t.displayW;
        info.height = t.height > 0 ? t.height : t.displayH;
        info.profileIdc = t.profileIdc;
        info.levelIdc = t.levelIdc;
        info.highTier = t.highTier;
        info.chromaFormat = t.chromaFormat;
        info.bitDepthLuma = t.bitDepthLuma;
        info.bitDepthChroma = t.bitDepthChroma;
        info.primaries = t.primaries;
        info.transfer = t.transfer;
        info.matrix = t.matrix;
        if (t.durationUs > 0L) info.durationUs = t.durationUs;
    }

    /** 把两条路径的结果合并：extractor 优先，atoms 补它拿不到的（位深、fourcc、容器、音频）。 */
    private static Info merge(Info e, Info at, long fileLen) {
        if (e == null && at == null) return null;
        Info o = new Info();
        if (e != null) {
            o.mime = e.mime;
            o.width = e.width;
            o.height = e.height;
            o.bitrate = e.bitrate;
            o.frameRate = e.frameRate;
            o.profile = e.profile;
            o.level = e.level;
            o.colorStandard = e.colorStandard;
            o.durationUs = e.durationUs;
        }
        if (at != null) {
            if (o.mime == null) o.mime = at.mime;
            if (o.fourcc == null) o.fourcc = at.fourcc;
            if (o.width <= 0) o.width = at.width;
            if (o.height <= 0) o.height = at.height;
            if (o.profile <= 0) o.profile = at.profile;
            if (o.level <= 0) o.level = at.level;
            if (o.bitDepthLuma <= 0) o.bitDepthLuma = at.bitDepthLuma;
            if (o.bitDepthChroma <= 0) o.bitDepthChroma = at.bitDepthChroma;
            if (o.chromaFormat < 0) o.chromaFormat = at.chromaFormat;
            if (!o.highTier) o.highTier = at.highTier;
            if (o.durationUs <= 0L) o.durationUs = at.durationUs;
            if (o.profileIdc <= 0) o.profileIdc = at.profileIdc;
            if (o.levelIdc <= 0) o.levelIdc = at.levelIdc;
            if (o.primaries <= 0) o.primaries = at.primaries;
            if (o.transfer <= 0) o.transfer = at.transfer;
            if (o.matrix <= 0) o.matrix = at.matrix;
            if (o.containerBrand == null) o.containerBrand = at.containerBrand;
            if (o.audioFourcc == null) o.audioFourcc = at.audioFourcc;
        }
        // 10-bit 的 HEVC 一定是 Main 10：位深说 10 而档位还停在 Main，就按 Main 10 记
        boolean hevc = o.mime != null && o.mime.toLowerCase(Locale.US).contains("hevc");
        if (hevc && o.bitDepthLuma >= 10 && o.profile == HEVC_PROFILE_MAIN) o.profile = HEVC_PROFILE_MAIN10;
        if (hevc && o.profile <= 0 && o.bitDepthLuma >= 10) o.profile = HEVC_PROFILE_MAIN10;
        // 拿不到码率：按文件大小 / 时长估一个，提示里会写明是估算
        if (o.bitrate <= 0L && o.durationUs > 0L && fileLen > 0L) {
            o.bitrate = (long) (fileLen * 8.0 * 1000000.0 / o.durationUs);
            o.bitrateEstimated = true;
        }
        o.source = (e != null && at != null) ? "extractor+atoms" : (e != null ? "extractor" : "atoms");
        return o;
    }

    // ==================== 纯 Java：判定 ====================

    /**
     * 对照解码器能力判断能不能解。尺寸 / 10-bit / 码率 / 档位分开判，互不掩盖。
     *
     * @param info 文件编码信息；为 null 或认不出编码 → 未知
     * @param caps 本机解码器能力；为 null 或空 → 未知（不拦）
     */
    public static Result judge(Info info, List<Caps> caps) {
        Result r = new Result();
        r.info = info;
        if (info == null) { r.unknown = true; return r; }
        String mime = info.mime != null && info.mime.length() > 0 ? info.mime : mimeFromFourcc(info.fourcc);
        if (mime == null || mime.length() == 0) { r.unknown = true; return r; }
        r.mime = mime;
        r.source = info.source == null ? "" : info.source;
        if (caps == null || caps.isEmpty()) { r.unknown = true; return r; }

        List<Caps> ds = new ArrayList<Caps>();
        for (int i = 0; i < caps.size(); i++) {
            Caps c = caps.get(i);
            if (c != null && c.mime != null && mime.equalsIgnoreCase(c.mime)) ds.add(c);
        }
        if (ds.isEmpty()) {
            r.blocked = true;
            r.noDecoder = true;
            r.reason = "本机没有 " + codecName(mime) + " 解码器";
            r.advice = adviceFor(r, info);
            r.message = buildMessage(info, mime, r);
            return r;
        }

        boolean hasSize = info.width > 0 && info.height > 0;
        boolean hasBitrate = info.bitrate > 0L;
        boolean hasProfile = info.profile > 0;
        boolean tenBit = info.bitDepthLuma >= 10 || info.bitDepthChroma >= 10;

        // 硬件解码器排在前面：先说「硬解差在哪」，再说「软解差在哪」
        Collections.sort(ds, new Comparator<Caps>() {
            @Override public int compare(Caps x, Caps y) {
                boolean sx = x.software;
                boolean sy = y.software;
                if (sx == sy) return 0;
                return sx ? 1 : -1;
            }
        });

        // 逐个解码器看它差在哪；只要有一个全过就是能解，行为完全不变。
        // 尺寸 / 10-bit / 码率 / 档位分开判，互不掩盖。
        boolean fSize = false;
        boolean fTen = false;
        boolean fProfile = false;
        boolean fBitrate = false;
        boolean usable = false;
        List<String> lines = new ArrayList<String>();
        for (int i = 0; i < ds.size(); i++) {
            Caps c = ds.get(i);
            List<String> fails = new ArrayList<String>();
            boolean knownProfiles = c.profiles != null && c.profiles.length > 0;
            if (hasSize && c.sizeKnown && !c.sizeOk) {
                fSize = true;
                fails.add("尺寸上限 " + c.maxW + "×" + c.maxH + "，解不了 "
                        + info.width + "×" + info.height);
            }
            if (tenBit && knownProfiles && !supportsTenBit(mime, c.profiles)) {
                fTen = true;
                fails.add("只支持 8-bit，不支持 10-bit");
            } else if (hasProfile && knownProfiles && !contains(c.profiles, info.profile)) {
                fProfile = true;
                String pn = profileName(mime, info.profile);
                fails.add("不支持 " + (pn != null ? pn : ("档位 " + info.profile)) + " 档");
            }
            if (hasBitrate && c.bitrateKnown && c.maxBitrate > 0L && info.bitrate > c.maxBitrate) {
                fBitrate = true;
                fails.add("码率上限 " + mbps(c.maxBitrate) + " Mbps（视频约 "
                        + mbps(info.bitrate) + " Mbps）");
            }
            if (fails.isEmpty()) { usable = true; break; }
            String line = (c.software ? "软件解码器" : "硬件解码器")
                    + (c.name != null && c.name.length() > 0 ? "（" + c.name + "）" : "")
                    + "：" + join(fails, "、");
            if (!lines.contains(line)) lines.add(line);
        }
        if (usable) { r.blocked = false; return r; }

        r.sizeExceeded = fSize;
        r.tenBitUnsupported = fTen;
        r.profileUnsupported = fProfile;
        r.bitrateTooHigh = fBitrate;
        r.blocked = true;
        StringBuilder reason = new StringBuilder();
        int keep = Math.min(lines.size(), 3);
        for (int i = 0; i < keep; i++) {
            if (i > 0) reason.append("；");
            reason.append(lines.get(i));
        }
        if (lines.size() > keep) {
            reason.append("（另有 ").append(lines.size() - keep).append(" 个解码器同样解不了）");
        }
        if (lines.isEmpty()) {
            reason.append("没有解码器能同时满足这段视频的分辨率、位深和码率");
        }
        r.reason = reason.toString();
        r.advice = adviceFor(r, info);
        r.message = buildMessage(info, mime, r);
        return r;
    }

    // ==================== 纯 Java：文案 ====================

    /** 给用户看的一句话：这段视频是什么 + 为什么解不了 + 怎么办。 */
    public static String buildMessage(Info info, String mime, Result r) {
        StringBuilder sb = new StringBuilder();
        sb.append("这段视频是 ").append(describe(info, mime)).append("，当前设备无法解码");
        if (r != null && r.reason != null && r.reason.length() > 0) sb.append("：").append(r.reason);
        sb.append("。");
        if (info != null && isPcmAudio(info.audioFourcc)) {
            sb.append("它的音轨是相机原始 PCM 录音，转码时也要一并转成 AAC，否则会没有声音。");
        }
        if (r != null && r.advice != null && r.advice.length() > 0) {
            sb.append("建议：").append(r.advice).append("。");
        }
        return sb.toString();
    }

    /** 「10-bit HEVC（Main 10）、3840×1600、约 197 Mbps」这样的描述。 */
    public static String describe(Info info, String mime) {
        List<String> parts = new ArrayList<String>();
        int depth = Math.max(info.bitDepthLuma, info.bitDepthChroma);
        String head = (depth > 0 ? depth + "-bit " : "") + codecName(mime);
        String pn = profileName(mime, info.profile);
        if (pn != null) head = head + "（" + pn + "）";
        parts.add(head);
        if (info.width > 0 && info.height > 0) parts.add(info.width + "×" + info.height);
        if (info.bitrate > 0L) {
            parts.add("约 " + mbps(info.bitrate) + " Mbps" + (info.bitrateEstimated ? "（按文件大小估算）" : ""));
        }
        if (isMovBrand(info.containerBrand)) parts.add("MOV 封装");
        return join(parts, "、");
    }

    private static String adviceFor(Result r, Info info) {
        List<String> as = new ArrayList<String>();
        boolean tenBit = info != null && (info.bitDepthLuma >= 10 || info.bitDepthChroma >= 10);
        if (r.tenBitUnsupported || tenBit) {
            as.add("相机里改拍 8-bit（普通的 MP4 / 4K 30p 模式就是 8-bit）");
        }
        if (r.sizeExceeded) as.add("分辨率降到 FHD（1920×1080）以内");
        if (r.bitrateTooHigh) as.add("码率调低（别用 ALL-I / 高码率模式）");
        if (r.noDecoder || r.profileUnsupported) as.add("改用 H.264 MP4 拍摄");
        as.add("或先用电脑转码成 H.264 MP4 再传进来");
        return join(as, "；");
    }

    public static String codecName(String mime) {
        if (mime == null) return "未知编码";
        String m = mime.toLowerCase(Locale.US);
        if (m.contains("hevc")) return "HEVC";
        if (m.contains("avc")) return "H.264";
        if (m.contains("av1")) return "AV1";
        if (m.contains("vp9")) return "VP9";
        if (m.contains("vp8")) return "VP8";
        if (m.contains("mp4v")) return "MPEG-4";
        if (m.contains("prores")) return "Apple ProRes";
        if (m.contains("mpeg2")) return "MPEG-2";
        return mime;
    }

    /** 档位的中文名；不认识就返回 null（不编造）。 */
    public static String profileName(String mime, int profile) {
        if (profile <= 0 || mime == null) return null;
        String m = mime.toLowerCase(Locale.US);
        if (m.contains("hevc")) {
            switch (profile) {
                case HEVC_PROFILE_MAIN: return "Main";
                case HEVC_PROFILE_MAIN10: return "Main 10";
                case HEVC_PROFILE_MAIN_STILL: return "Main Still";
                case HEVC_PROFILE_MAIN10_HDR10: return "Main 10 HDR10";
                case HEVC_PROFILE_MAIN10_HDR10_PLUS: return "Main 10 HDR10+";
                default: return null;
            }
        }
        if (m.contains("avc")) {
            switch (profile) {
                case 1: return "Baseline";
                case 2: return "Main";
                case 4: return "Extended";
                case 8: return "High";
                case 16: return "High 10";
                case 32: return "High 4:2:2";
                case 64: return "High 4:4:4";
                default: return null;
            }
        }
        return null;
    }

    // ==================== 纯 Java：小工具 ====================

    /** fourcc → Android mime。认不出来返回 null。 */
    public static String mimeFromFourcc(String fourcc) {
        if (fourcc == null || fourcc.length() < 4) return null;
        String f = fourcc.toLowerCase(Locale.US);
        if (f.startsWith("hvc") || f.startsWith("hev")) return "video/hevc";
        if (f.startsWith("avc")) return "video/avc";
        if (f.startsWith("av01")) return "video/av1";
        if (f.startsWith("vp09")) return "video/x-vnd.android.vp9";
        if (f.startsWith("vp08")) return "video/x-vnd.android.vp8";
        if (f.startsWith("mp4v")) return "video/mp4v-es";
        if (f.startsWith("ap4") || f.startsWith("apc") || f.startsWith("apn") || f.startsWith("apx")) {
            return "video/prores";
        }
        return null;
    }

    /** hvcC / avcC 里的 profile_idc → MediaCodecInfo 的档位常量。 */
    public static int profileFromIdc(String fourcc, int idc) {
        if (idc <= 0) return 0;
        String mime = mimeFromFourcc(fourcc);
        if (mime == null) return 0;
        if (mime.contains("hevc")) return idc;   // HEVC 的 idc 与 CodecProfileLevel 一致
        if (mime.contains("avc")) {
            switch (idc) {
                case 66: return 1;
                case 77: return 2;
                case 88: return 4;
                case 100: return 8;
                case 110: return 16;
                case 122: return 32;
                case 244: return 64;
                default: return 0;
            }
        }
        return 0;
    }

    private static boolean isVideoFourcc(String fc) {
        if (fc == null) return false;
        String f = fc.toLowerCase(Locale.US);
        return f.startsWith("hvc") || f.startsWith("hev") || f.startsWith("avc") || f.startsWith("av01")
                || f.startsWith("vp09") || f.startsWith("vp08") || f.startsWith("mp4v")
                || f.startsWith("ap4") || f.startsWith("apc") || f.startsWith("apn") || f.startsWith("apx")
                || f.startsWith("mjp") || f.startsWith("jpeg");
    }

    private static boolean isAudioFourcc(String fc) {
        if (fc == null) return false;
        String f = fc.toLowerCase(Locale.US);
        return f.startsWith("mp4a") || f.startsWith("lpcm") || f.startsWith("sowt") || f.startsWith("twos")
                || f.startsWith("in24") || f.startsWith("in32") || f.startsWith("fl32") || f.startsWith("fl64")
                || f.startsWith("alac") || f.startsWith("ac-3") || f.startsWith("ec-3");
    }

    /** 容器主品牌是不是 QuickTime（"qt  " 补位空格已去掉，这里再兜一次）。 */
    private static boolean isMovBrand(String brand) {
        return brand != null && "qt".equals(brand.trim());
    }

    private static boolean isPcmAudio(String fc) {
        if (fc == null) return false;
        String f = fc.toLowerCase(Locale.US);
        return f.startsWith("lpcm") || f.startsWith("sowt") || f.startsWith("twos")
                || f.startsWith("in24") || f.startsWith("in32") || f.startsWith("fl32") || f.startsWith("fl64");
    }

    private static boolean supportsTenBit(String mime, int[] profiles) {
        if (mime == null) return true;
        String m = mime.toLowerCase(Locale.US);
        if (m.contains("hevc")) {
            return contains(profiles, HEVC_PROFILE_MAIN10)
                    || contains(profiles, HEVC_PROFILE_MAIN10_HDR10)
                    || contains(profiles, HEVC_PROFILE_MAIN10_HDR10_PLUS);
        }
        if (m.contains("avc")) {
            return contains(profiles, 16) || contains(profiles, 32) || contains(profiles, 64);
        }
        return true;   // 别的编码不判位深
    }

    private static boolean contains(int[] a, int v) {
        if (a == null) return false;
        for (int i = 0; i < a.length; i++) if (a[i] == v) return true;
        return false;
    }

    private static String mbps(long bps) {
        double v = bps / 1000000.0;
        if (v >= 10.0) return String.format(Locale.US, "%.0f", v);
        return String.format(Locale.US, "%.1f", v);
    }

    private static String join(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    private static byte[] read(RandomAccessFile raf, long pos, int n) {
        if (n <= 0 || pos < 0L) return null;
        byte[] b = new byte[n];
        try {
            raf.seek(pos);
            raf.readFully(b);
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    private static long u32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24)
                | ((long) (b[off + 1] & 0xFF) << 16)
                | ((long) (b[off + 2] & 0xFF) << 8)
                | (long) (b[off + 3] & 0xFF);
    }

    private static long u64(byte[] b, int off) {
        return (u32(b, off) << 32) | u32(b, off + 4);
    }

    private static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static final Charset LATIN1 = Charset.forName("ISO-8859-1");

    private static String fourcc(byte[] b, int off) {
        if (off + 4 > b.length) return null;
        return new String(b, off, 4, LATIN1);
    }
}
