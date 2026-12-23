package com.fish.lumixhub;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * 独立音频轨真实混音（导出引擎 Android 侧，单条 44.1kHz 立体声 AAC-LC 音轨）。
 *
 * <p>管线（Options.audioClips 非空时启用；为空时仍走旧的 AudioPump，行为不变）：</p>
 * <ol>
 *   <li>在成片文件同目录建临时 PCM 文件（整条时间线 44.1kHz 立体声 16-bit 交错，长度 = 视频/主轨总时长；
 *       起始为 0，未写入处即静音；setLength 在常见文件系统上为稀疏文件）。</li>
 *   <li>混音阶段（同一时刻只开一个 MediaCodec 解码器，内存有界）：
 *     <ul>
 *       <li>主轨原声（withAudio 且主视频有音轨）：按 segments 顺序、以各段绝对 timelineStartUs 为起点混入，增益 1；
 *           空隙不写入（= 静音）。</li>
 *       <li>每个 audioClips 项：取文件第一条音频轨（纯音频容器或带音轨的视频容器均可；WAV 等 audio/raw 直接读 PCM），
 *           解码 [srcInUs, min(srcInUs + durUs, srcDurUs)]，经 {@link VideoAudioMixMath.Resampler} 线性重采样到 44.1kHz 立体声，
 *           映射到 [startUs, startUs + durUs)（超出成片总长截掉），每采样点增益 = VideoAudioClip.gainAt(时间线微秒)。</li>
 *       <li>叠加进临时文件：按 2048 帧块读改写，sum 后硬限幅到 [-32768, 32767]（不回绕爆音）。</li>
 *     </ul></li>
 *   <li>编码阶段：按 4096 帧块顺序读临时 PCM → MediaCodec AAC-LC（44.1k / 2ch / 128kbps）→ MediaMuxer 音轨
 *       （音轨在 muxer.start() 之前由 {@link #prepare()} 预先加入，csd-0 = AudioSpecificConfig）。</li>
 * </ol>
 *
 * <p>失败路径：片段文件缺失 / 无音轨 / 时长不可用（{@link #validateClips}，在重活开始前就报错）、
 * 解码超时 / 解码失败 / 无任何混音样点 / 编码器超时均抛中文异常中止导出，不静默生成缺音频的成片。</p>
 *
 * <p>临时文件在 {@link #release()} 删除（成功、失败、取消都会走）。</p>
 */
final class VideoAudioMix {

    private static final String TAG = "vaudio";
    private static final int RATE = VideoAudioMixMath.RATE;
    private static final int CHANNELS = VideoAudioMixMath.CHANNELS;
    private static final int FRAME_BYTES = VideoAudioMixMath.FRAME_BYTES;
    private static final int READ_BLOCK_FRAMES = 4096;
    private static final long DECODE_TIMEOUT_US = 10000L;
    private static final long STALL_TIMEOUT_MS = 8000L;
    private static final long ENC_WAIT_MS = 5000L;
    private static final int ENC_BITRATE = 128000;

    private final VideoEditExport owner;
    private final File mainSrc;
    private final boolean mixMain;
    private final List<VideoEditExport.Segment> segs;
    private final long[] offsets;
    private final long totalUs;
    private final long totalSamples;
    private final List<VideoAudioClip> clips;
    private final MediaMuxer mux;
    private final File dst;

    private final MediaCodec.BufferInfo ainfo = new MediaCodec.BufferInfo();
    private MediaCodec enc;
    private int muxTrack = -1;
    private File tmp;
    private RandomAccessFile raf;
    private boolean encDone;
    private long lastOutUs = -1L;
    private long firstInPts = Long.MIN_VALUE;
    private long firstOutPts = Long.MIN_VALUE;
    private long ptsDelta;
    private boolean ptsDeltaKnown;

    VideoAudioMix(VideoEditExport owner, File mainSrc, boolean mixMain,
                  List<VideoEditExport.Segment> segs, long[] offsets, long totalUs,
                  List<VideoAudioClip> clips, MediaMuxer mux, File dst) {
        this.owner = owner;
        this.mainSrc = mainSrc;
        this.mixMain = mixMain;
        this.segs = segs;
        this.offsets = offsets;
        this.totalUs = totalUs;
        this.totalSamples = VideoAudioMixMath.samplesForUs(totalUs);
        this.clips = clips;
        this.mux = mux;
        this.dst = dst;
    }

    /**
     * 提前校验独立音频轨片段：文件存在、有音轨、时长 / 入点可用。任何问题抛中文异常中止导出。
     * 完全落在成片之外的片段仍要求文件可用（由混音阶段按位置跳过）。
     */
    static void validateClips(List<VideoAudioClip> clips) throws Exception {
        if (clips == null) return;
        for (int i = 0; i < clips.size(); i++) {
            VideoAudioClip c = clips.get(i);
            if (c == null) throw new Exception("第 " + (i + 1) + " 个音频片段是空的");
            String nm = clipLabel(c, i);
            if (c.path == null || c.path.isEmpty() || !new File(c.path).isFile()) {
                throw new Exception("音频片段文件不存在：" + nm);
            }
            if (c.durUs <= 0L) throw new Exception("音频片段时长不可用：" + nm);
            if (c.srcInUs < 0L) throw new Exception("音频片段入点不能为负：" + nm);
            MediaExtractor probe = new MediaExtractor();
            boolean has = false;
            try {
                probe.setDataSource(c.path);
                for (int k = 0; k < probe.getTrackCount(); k++) {
                    String m = probe.getTrackFormat(k).getString(MediaFormat.KEY_MIME);
                    if (m != null && m.startsWith("audio/")) { has = true; break; }
                }
            } catch (Exception e) {
                throw new Exception("音频片段无法读取（" + nm + "）：" + e.getMessage(), e);
            } finally {
                try { probe.release(); } catch (Throwable ignored) { }
            }
            if (!has) throw new Exception("音频片段没有音轨：" + nm);
        }
    }

    /** 把混合音轨加进封装（必须在 muxer.start() 之前调用）：44.1kHz 立体声 AAC-LC。 */
    boolean prepare() {
        try {
            MediaFormat mf = MediaFormat.createAudioFormat("audio/mp4a-latm", RATE, CHANNELS);
            mf.setByteBuffer("csd-0", ByteBuffer.wrap(VideoEditExport.aacSpecificConfig(RATE, CHANNELS)));
            muxTrack = mux.addTrack(mf);
            return muxTrack >= 0;
        } catch (Throwable t) {
            Diag.log(TAG, "混音音轨初始化失败：" + t);
            return false;
        }
    }

    /** 混音 + 编码写出混合音轨。必须在视频帧已全部写入封装（muxer 已 start）之后调用。 */
    void run(VideoEditExport.Stage stage) throws Exception {
        if (totalSamples <= 0L) throw new Exception("成片时长为零，无法混音");
        if (muxTrack < 0) throw new Exception("混音音轨没有准备好");
        try {
            tmp = File.createTempFile("lumix-mix-", ".pcm", tempDir());
            raf = new RandomAccessFile(tmp, "rw");
            raf.setLength(totalSamples * (long) FRAME_BYTES);
        } catch (Exception e) {
            throw new Exception("混音临时文件创建失败：" + e.getMessage(), e);
        }

        // ---------- 1) 混音到临时 PCM（同一时刻只开一个解码器，内存有界） ----------
        MixWriter writer = new MixWriter(raf, totalSamples);
        if (mixMain) {
            if (mainSrc == null || !mainSrc.isFile()) throw new Exception("主轨原声文件不存在，无法混音");
            for (int i = 0; i < segs.size(); i++) {
                if (owner.isCancelled()) throw new Exception("已取消");
                VideoEditExport.Segment s = segs.get(i);
                long off = offsets[i];
                long len = s.endUs - s.startUs;
                // 绝对时间线映射：该段原声放在 [off, off+len)；段间 / 首段前空隙不写入（= 静音）
                mixSource("主轨原声", mainSrc, s.startUs, s.endUs, off, off + len, null, writer, stage);
            }
        }
        for (int ci = 0; ci < clips.size(); ci++) {
            if (owner.isCancelled()) throw new Exception("已取消");
            VideoAudioClip c = clips.get(ci);
            if (c == null) continue;
            String nm = clipLabel(c, ci);
            if (c.startUs >= totalUs) {
                Diag.log(TAG, "音频片段起点超出成片末尾，跳过：" + nm);
                continue;
            }
            long tlEnd = Math.min(c.endUs(), totalUs);
            long durEff = tlEnd - c.startUs;
            if (durEff <= 0L) continue;
            long srcIn = Math.max(0L, c.srcInUs);
            long srcEnd = srcIn + durEff;
            if (c.srcDurUs > 0L) srcEnd = Math.min(srcEnd, c.srcDurUs);
            if (srcEnd <= srcIn) {
                Diag.log(TAG, "音频片段源区间为空，跳过：" + nm);
                continue;
            }
            File f = new File(c.path);
            if (!f.isFile()) throw new Exception("音频片段文件不存在：" + nm);
            mixSource(nm, f, srcIn, srcEnd, c.startUs, tlEnd, c, writer, stage);
        }
        writer.flush();
        if (writer.failed != null) {
            throw new Exception("混音临时文件读写失败：" + writer.failed.getMessage(), writer.failed);
        }
        if (writer.added <= 0L && writer.silent <= 0L) throw new Exception("没有可混音的音频内容，未发布成片");

        // ---------- 2) 读临时 PCM → AAC-LC 编码 → 封装 ----------
        encodeMixed(stage);
    }

    /** 释放编码器并删除临时 PCM（无论成功、失败、取消都要调用）。 */
    void release() {
        try { if (enc != null) { try { enc.stop(); } catch (Throwable ignored) { } enc.release(); } } catch (Throwable ignored) { }
        enc = null;
        try { if (raf != null) raf.close(); } catch (Throwable ignored) { }
        raf = null;
        if (tmp != null) {
            try { if (tmp.exists()) tmp.delete(); } catch (Throwable ignored) { }
            tmp = null;
        }
    }

    private File tempDir() {
        File dir = dst != null ? dst.getParentFile() : null;
        if (dir != null && dir.isDirectory() && dir.canWrite()) return dir;
        return null;   // null = 系统默认临时目录
    }

    private static String clipLabel(VideoAudioClip c, int index) {
        if (c != null && c.name != null && !c.name.isEmpty()) return c.name;
        if (c != null && c.path != null && !c.path.isEmpty()) {
            String p = c.path;
            int cut = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
            return cut >= 0 && cut + 1 < p.length() ? p.substring(cut + 1) : p;
        }
        return "第 " + (index + 1) + " 个音频片段";
    }

    // ==================== 混音：解码 + 重采样 + 叠加临时文件 ====================

    private void mixSource(final String label, final File file, final long srcStartUs, final long srcEndUs,
                           final long tlStartUs, final long tlEndUs, final VideoAudioClip clip,
                           final MixWriter writer, final VideoEditExport.Stage stage) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        try {
            try {
                ex.setDataSource(file.getAbsolutePath());
            } catch (Exception e) {
                throw new Exception(label + "无法读取（" + e.getMessage() + "）", e);
            }
            int aTrack = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String m = null;
                try { m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME); } catch (Throwable ignored) { }
                if (m != null && m.startsWith("audio/")) { aTrack = i; break; }
            }
            if (aTrack < 0) throw new Exception(label + "没有音轨");
            MediaFormat fmt = ex.getTrackFormat(aTrack);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            if (mime == null) throw new Exception(label + "音轨格式不可用");
            int sr = VideoEditExport.intOf(fmt, MediaFormat.KEY_SAMPLE_RATE, 44100);
            int ch = VideoEditExport.intOf(fmt, MediaFormat.KEY_CHANNEL_COUNT, 2);
            if (sr <= 0) sr = 44100;
            if (ch <= 0) ch = 1;
            ex.selectTrack(aTrack);
            ex.seekTo(Math.max(0L, srcStartUs), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

            final VideoAudioMixMath.Sink sink = new VideoAudioMixMath.Sink() {
                @Override public void onSample(long k, float l, float r) {
                    if (k < 0L || k >= totalSamples) return;
                    float g = 1f;
                    if (clip != null) {
                        g = clip.gainAt(VideoAudioMixMath.usOfSample(k));
                        if (!(g > 0f)) {
                            // 合法静音（音量 0% / 淡入淡出边界）：跳过写入，但计入「有可混音内容」，
                            // 避免全是合法静音的独立音频轨被误判成解码失败而中止导出
                            writer.silent++;
                            return;
                        }
                    }
                    try {
                        writer.add(k, l * g, r * g);
                    } catch (IOException e) {
                        writer.failed = e;
                    }
                }
            };

            if (mime.startsWith("audio/raw")) {
                // WAV 等线性 PCM：MediaExtractor 直接给 PCM 采样，不走 MediaCodec
                int pcmEnc = VideoEditExport.intOf(fmt, "pcm-encoding", 2);
                if (pcmEnc != 2) throw new Exception(label + " PCM 编码不受支持（只支持 16-bit）");
                mixRaw(label, ex, sr, ch, srcEndUs, tlStartUs, srcStartUs, tlEndUs, srcEndUs,
                        sink, writer, stage);
                return;
            }

            try {
                dec = MediaCodec.createDecoderByType(mime);
                dec.configure(fmt, null, null, 0);
                dec.start();
            } catch (Throwable t) {
                throw new Exception(label + "音频解码器初始化失败：" + t, t);
            }

            VideoEditExport.Scratch scratch = new VideoEditExport.Scratch(1024 * 1024);
            MediaCodec.BufferInfo dinfo = new MediaCodec.BufferInfo();
            byte[] pcm = new byte[64 * 1024];
            float[] lr = new float[8192];
            VideoAudioMixMath.Resampler rs = null;
            boolean inDone = false, decDone = false;
            long lastProgress = SystemClock.uptimeMillis();
            while (!decDone) {
                if (owner.isCancelled()) throw new Exception("已取消");
                if (SystemClock.uptimeMillis() - lastProgress > STALL_TIMEOUT_MS) {
                    throw new Exception(label + "音频解码超时，未发布不完整成片");
                }
                // 1) 喂样点（到源出点即停）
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
                            ex.advance();
                            if (t >= srcEndUs) {
                                dec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inDone = true;
                            } else if (ib != null) {
                                if (ib.remaining() < size) {
                                    throw new Exception(label + "音频解码缓存不足，未发布不完整成片");
                                }
                                ByteBuffer sb = scratch.buffer();
                                ib.clear();
                                sb.position(0);
                                sb.limit(size);
                                ib.put(sb);
                                int kf = (flags & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                                dec.queueInputBuffer(in, 0, size, Math.max(0L, t), kf);
                            }
                        }
                    }
                }
                // 2) 取解码输出 PCM
                int out = dec.dequeueOutputBuffer(dinfo, DECODE_TIMEOUT_US);
                if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    // 等下一轮
                } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    int pcmEnc = VideoEditExport.intOf(of, "pcm-encoding", 2);
                    if (pcmEnc != 2) throw new Exception(label + "音频解码输出不是 16-bit PCM，暂不支持");
                    int nsr = VideoEditExport.intOf(of, MediaFormat.KEY_SAMPLE_RATE, sr);
                    int nch = VideoEditExport.intOf(of, MediaFormat.KEY_CHANNEL_COUNT, ch);
                    if (nsr > 0) sr = nsr;
                    if (nch > 0) ch = nch;
                } else if (out >= 0) {
                    lastProgress = SystemClock.uptimeMillis();
                    boolean eos = (dinfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (eos) {
                        dec.releaseOutputBuffer(out, false);
                        decDone = true;
                    } else {
                        long pts = dinfo.presentationTimeUs;
                        ByteBuffer ob = dec.getOutputBuffer(out);
                        if (ob != null && dinfo.size > 0) {
                            int size = dinfo.size;
                            if (pcm.length < size) pcm = new byte[size];
                            ob.position(dinfo.offset);
                            ob.limit(dinfo.offset + size);
                            ob.get(pcm, 0, size);
                            int frames = size / (2 * ch);
                            if (frames > 0) {
                                if (lr.length < frames * 2) lr = new float[frames * 2];
                                VideoAudioMixMath.pcm16ToStereo(pcm, 0, frames, ch, lr);
                                if (rs == null) {
                                    rs = new VideoAudioMixMath.Resampler(sr, tlStartUs, srcStartUs, tlEndUs, srcEndUs);
                                }
                                long firstFrame = Math.round(pts * (double) sr / 1000000.0);
                                rs.push(lr, frames, firstFrame, sink);
                            }
                        }
                        dec.releaseOutputBuffer(out, false);
                        if (writer.failed != null) {
                            throw new Exception(label + "混音临时文件读写失败：" + writer.failed.getMessage(), writer.failed);
                        }
                        long rel = pts - srcStartUs;
                        if (rel < 0L) rel = 0L;
                        long span = tlEndUs - tlStartUs;
                        if (rel > span) rel = span;
                        owner.reportStage(stage, "混合音频…", VideoEditExport.pctOf(tlStartUs + rel, totalUs));
                    }
                }
            }
            if (rs != null) rs.finish(sink);
            if (writer.failed != null) {
                throw new Exception(label + "混音临时文件读写失败：" + writer.failed.getMessage(), writer.failed);
            }
        } catch (Exception e) {
            if (owner.isCancelled() || "已取消".equals(e.getMessage())) throw new Exception("已取消");
            String msg = e.getMessage();
            if (msg != null && msg.startsWith(label)) throw e;
            throw new Exception(label + "混音失败：" + msg, e);
        } finally {
            try { if (dec != null) { try { dec.stop(); } catch (Throwable ignored) { } dec.release(); } } catch (Throwable ignored) { }
            try { ex.release(); } catch (Throwable ignored) { }
        }
    }

    /** WAV 等 audio/raw：MediaExtractor 样点就是 16-bit PCM，直接按绝对源帧坐标交给重采样器。 */
    private void mixRaw(String label, MediaExtractor ex, int sr, int ch,
                        long srcEndUs, long tlStartUs, long srcStartUs, long tlEndUs, long srcBoundUs,
                        VideoAudioMixMath.Sink sink, MixWriter writer, VideoEditExport.Stage stage)
            throws Exception {
        VideoAudioMixMath.Resampler rs =
                new VideoAudioMixMath.Resampler(sr, tlStartUs, srcStartUs, tlEndUs, srcBoundUs);
        VideoEditExport.Scratch scratch = new VideoEditExport.Scratch(1024 * 1024);
        byte[] bytes = new byte[64 * 1024];
        float[] lr = new float[8192];
        long lastReport = -1L;
        while (true) {
            if (owner.isCancelled()) throw new Exception("已取消");
            int size = scratch.read(ex);
            if (size < 0) break;
            long t = Math.max(0L, ex.getSampleTime());
            ex.advance();
            if (t >= srcEndUs) break;
            if (size > bytes.length) bytes = new byte[size];
            ByteBuffer sb = scratch.buffer();
            sb.position(0);
            sb.limit(size);
            sb.get(bytes, 0, size);
            int frames = size / (2 * ch);
            if (frames <= 0) continue;
            if (lr.length < frames * 2) lr = new float[frames * 2];
            VideoAudioMixMath.pcm16ToStereo(bytes, 0, frames, ch, lr);
            long firstFrame = Math.round(t * (double) sr / 1000000.0);
            rs.push(lr, frames, firstFrame, sink);
            if (writer.failed != null) {
                throw new Exception(label + "混音临时文件读写失败：" + writer.failed.getMessage(), writer.failed);
            }
            if (t - lastReport >= 200000L) {
                lastReport = t;
                long tl = tlStartUs + Math.max(0L, Math.min(tlEndUs - tlStartUs, t - srcStartUs));
                owner.reportStage(stage, "混合音频…", VideoEditExport.pctOf(tl, totalUs));
            }
        }
        rs.finish(sink);
        if (writer.failed != null) {
            throw new Exception(label + "混音临时文件读写失败：" + writer.failed.getMessage(), writer.failed);
        }
    }

    // ==================== 编码：临时 PCM → AAC-LC → 封装 ====================

    private void encodeMixed(VideoEditExport.Stage stage) throws Exception {
        try {
            enc = MediaCodec.createEncoderByType("audio/mp4a-latm");
            MediaFormat ef = MediaFormat.createAudioFormat("audio/mp4a-latm", RATE, CHANNELS);
            ef.setInteger(MediaFormat.KEY_BIT_RATE, ENC_BITRATE);
            ef.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();
        } catch (Throwable t) {
            throw new Exception("混音音频编码器初始化失败：" + t, t);
        }
        byte[] buf = new byte[READ_BLOCK_FRAMES * FRAME_BYTES];
        long k = 0L;
        try {
            raf.seek(0L);
        } catch (IOException e) {
            throw new Exception("混音数据读取失败：" + e.getMessage(), e);
        }
        while (k < totalSamples) {
            if (owner.isCancelled()) throw new Exception("已取消");
            int frames = (int) Math.min(READ_BLOCK_FRAMES, totalSamples - k);
            int want = frames * FRAME_BYTES;
            int got = 0;
            try {
                while (got < want) {
                    int n = raf.read(buf, got, want - got);
                    if (n <= 0) break;
                    got += n;
                }
            } catch (IOException e) {
                throw new Exception("混音数据读取失败：" + e.getMessage(), e);
            }
            for (int i = got; i < want; i++) buf[i] = 0;   // 文件尾按静音补齐
            feedPcm(buf, want, k);
            drainEncoderOut(stage);
            k += frames;
            owner.reportStage(stage, "合成音频…", VideoEditExport.pctOf(k * 1000000L / RATE, totalUs));
        }
        finishEncoder();
        if (lastOutUs < 0L) throw new Exception("没有写入任何混音音频样点，未发布成片");
    }

    /** 把一段 PCM 喂给 AAC 编码器（按编码器输入缓冲容量自动分块，PTS 按采样下标连续）。 */
    private void feedPcm(byte[] pcm, int len, long startSample) throws Exception {
        int off = 0;
        long deadline = System.currentTimeMillis() + ENC_WAIT_MS;
        while (off < len) {
            if (owner.isCancelled()) throw new Exception("已取消");
            int in = enc.dequeueInputBuffer(0);
            if (in >= 0) {
                ByteBuffer ib = enc.getInputBuffer(in);
                if (ib == null) throw new Exception("无法取得混音 AAC 编码缓冲");
                int cap = ib.remaining() & ~3;
                if (cap <= 0) throw new Exception("混音 AAC 编码缓冲不可用");
                int n = Math.min(cap, len - off) & ~3;
                if (n <= 0) throw new Exception("混音 AAC 编码缓冲不足");
                ib.clear();
                ib.put(pcm, off, n);
                long pts = (startSample + off / FRAME_BYTES) * 1000000L / RATE;
                if (firstInPts == Long.MIN_VALUE) firstInPts = pts;
                enc.queueInputBuffer(in, 0, n, pts, 0);
                off += n;
                deadline = System.currentTimeMillis() + ENC_WAIT_MS;
            } else {
                drainEncoderOut(null);
                if (System.currentTimeMillis() > deadline) {
                    throw new Exception("混音音频编码器超时，未发布成片");
                }
                try {
                    Thread.sleep(2L);
                } catch (InterruptedException ie) {
                    throw new Exception("已取消");
                }
            }
        }
    }

    /** 排 AAC 编码器输出并写进封装（时间戳按首帧差值拉回并从 0 单调递增）。 */
    private void drainEncoderOut(VideoEditExport.Stage stage) throws Exception {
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
                    mux.writeSampleData(muxTrack, ob, ainfo);
                    lastOutUs = mapped;
                    if (stage != null) {
                        owner.reportStage(stage, "合成音频…", VideoEditExport.pctOf(mapped, totalUs));
                    }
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
            int in = enc.dequeueInputBuffer(ENC_WAIT_MS * 1000L);
            if (in >= 0) {
                enc.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            }
        } catch (Throwable t) {
            Diag.log(TAG, "混音编码器收尾失败：" + t);
        }
        long deadline = System.currentTimeMillis() + ENC_WAIT_MS;
        while (!encDone && System.currentTimeMillis() < deadline) {
            if (owner.isCancelled()) throw new Exception("已取消");
            drainEncoderOut(null);
        }
        if (!encDone) throw new Exception("混音编码结尾未写入，未发布成片");
    }

    /** 临时 PCM 文件的块读改写缓冲：块内叠加（硬限幅），切块时回写。 */
    private static final class MixWriter {
        private final RandomAccessFile raf;
        private final long totalSamples;
        private final short[] buf = new short[VideoAudioMixMath.MIX_BLOCK_FRAMES * 2];
        private final byte[] raw = new byte[VideoAudioMixMath.MIX_BLOCK_FRAMES * VideoAudioMixMath.FRAME_BYTES];
        private long bufBase = -1L;
        private boolean dirty;
        long added;
        long silent;   // 合法静音采样数（音量 0% / 淡入淡出边界），用于区分「解码/映射失败」与「用户设为静音」
        IOException failed;

        MixWriter(RandomAccessFile raf, long totalSamples) {
            this.raf = raf;
            this.totalSamples = totalSamples;
        }

        void add(long k, float l, float r) throws IOException {
            if (failed != null) throw failed;
            if (k < 0L || k >= totalSamples) return;
            long base = (k / VideoAudioMixMath.MIX_BLOCK_FRAMES) * VideoAudioMixMath.MIX_BLOCK_FRAMES;
            if (base != bufBase) {
                flush();
                load(base);
            }
            int idx = (int) (k - base);
            VideoAudioMixMath.addFrame(buf, idx, l, r);
            dirty = true;
            added++;
        }

        private void load(long base) throws IOException {
            bufBase = base;
            dirty = false;
            int frames = (int) Math.min(VideoAudioMixMath.MIX_BLOCK_FRAMES, totalSamples - base);
            int want = frames * VideoAudioMixMath.FRAME_BYTES;
            raf.seek(base * (long) VideoAudioMixMath.FRAME_BYTES);
            int got = 0;
            while (got < want) {
                int n = raf.read(raw, got, want - got);
                if (n <= 0) break;
                got += n;
            }
            for (int i = got; i < want; i++) raw[i] = 0;
            VideoAudioMixMath.bytesToShorts(raw, frames, buf);
        }

        void flush() throws IOException {
            if (bufBase < 0L || !dirty) return;
            int frames = (int) Math.min(VideoAudioMixMath.MIX_BLOCK_FRAMES, totalSamples - bufBase);
            VideoAudioMixMath.shortsToBytes(buf, frames, raw);
            raf.seek(bufBase * (long) VideoAudioMixMath.FRAME_BYTES);
            raf.write(raw, 0, frames * VideoAudioMixMath.FRAME_BYTES);
            dirty = false;
        }
    }
}
