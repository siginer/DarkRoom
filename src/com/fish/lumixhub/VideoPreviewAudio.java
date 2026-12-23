package com.fish.lumixhub;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;

import java.io.File;
import java.util.concurrent.ArrayBlockingQueue;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 编辑页复杂工程（多轨 / 遮罩 / 变宽 / 转场 / 动画 / 独立音频 / 主轨空隙）的预览音频：
 * 按播放头分窗混音，最多预取两块 44.1kHz 双声道 PCM，不落盘。
 */
final class VideoPreviewAudio {
    interface Position { long timelineUs(); void ready(); }

    private static final String TAG = "vaudio";
    private static final int RATE = VideoAudioMixMath.RATE;
    private static final int CHANNELS = VideoAudioMixMath.CHANNELS;
    private static final int FRAME_BYTES = VideoAudioMixMath.FRAME_BYTES;
    private static final long DECODE_TIMEOUT_US = 10000L;
    private static final long STALL_TIMEOUT_MS = 8000L;

    private final File mainSrc;
    private final boolean mixMain;
    /** 主轨各段：{srcStartUs, srcEndUs, tlStartUs}。 */
    private final List<long[]> segs;
    private final long totalUs;
    private final long totalSamples;
    private final List<VideoAudioClip> clips;

    private volatile boolean stopped;
    private volatile AudioTrack track;
    private Thread worker;
    private volatile Thread producer;
    private final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(2);
    private static final byte[] END = new byte[0];

    VideoPreviewAudio(File mainSrc, boolean mixMain, List<long[]> segs, long totalUs,
                      List<VideoAudioClip> clips) {
        this.mainSrc = mainSrc;
        this.mixMain = mixMain;
        this.segs = new ArrayList<long[]>();
        if (segs != null) {
            for (int i = 0; i < segs.size(); i++) {
                long[] s = segs.get(i);
                if (s != null) this.segs.add(s.clone());
            }
        }
        this.totalUs = Math.max(0L, totalUs);
        this.totalSamples = VideoAudioMixMath.samplesForUs(this.totalUs);
        this.clips = new ArrayList<VideoAudioClip>();
        if (clips != null) {
            for (int i = 0; i < clips.size(); i++) {
                VideoAudioClip c = clips.get(i);
                if (c != null) this.clips.add(c.copy());
            }
        }
    }

    boolean empty() { return totalSamples <= 0L || (!mixMain && clips.isEmpty()); }

    void start(final Position pos) {
        if (empty()) { Diag.log(TAG, "预览音频：没有可播放的音频"); return; }
        worker = new Thread(new Runnable() {
            @Override public void run() { runPlay(pos); }
        }, "vprev-audio");
        worker.start();
    }

    void stop() {
        stopped = true;
        AudioTrack t = track;
        if (t != null) {
            try { t.pause(); } catch (Throwable ignored) { }
        }
        if (producer != null) producer.interrupt();
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
    }

    private void runPlay(Position pos) {
        try {
            final long atUs = Math.max(0, Math.min(totalUs, pos.timelineUs()));
            producer = new Thread(() -> {
                try {
                    for (long from = atUs; !stopped && from < totalUs; from += 1000000L) {
                        byte[] data = renderWindow(from, Math.min(totalUs, from + 1000000L));
                        if (stopped) return;
                        if (data.length > 0) queue.put(data);
                    }
                } catch (Exception e) {
                    if (!stopped) Diag.log(TAG, "预览混音中断：" + e);
                } finally {
                    if (!stopped) try { queue.put(END); } catch (InterruptedException ignored) { }
                }
            }, "preview-mix");
            producer.start();
            byte[] data = queue.take();
            if (data == END || stopped) return;
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build();
            int minBuf = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT);
            int bufSize = Math.max(Math.max(minBuf * 2, 16384), 8192 * FRAME_BYTES);
            AudioTrack t = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            if (stopped) { try { t.release(); } catch (Throwable ignored) { } return; }
            track = t;
            if (stopped) return;
            int prime = Math.min(data.length, bufSize);
            int off = t.write(data, 0, prime, AudioTrack.WRITE_NON_BLOCKING);
            if (off < 0 || stopped) return;
            t.play();
            pos.ready();
            long written = 0;
            while (!stopped && data != END) {
                while (off < data.length && !stopped) {
                    int n = t.write(data, off, data.length - off);
                    if (n <= 0) return;
                    off += n;
                }
                written += off / FRAME_BYTES;
                off = 0;
                data = queue.take();
            }
            long deadline = SystemClock.uptimeMillis() + 1000;
            while (!stopped && (t.getPlaybackHeadPosition() & 0xffffffffL) < written && SystemClock.uptimeMillis() < deadline) Thread.sleep(8);
        } catch (Throwable e) {
            if (!stopped) Diag.log(TAG, "预览音频失败：" + e);
        } finally {
            AudioTrack t = track;
            track = null;
            if (t != null) {
                try { t.stop(); } catch (Throwable ignored) { }
                try { t.release(); } catch (Throwable ignored) { }
            }
            stopped = true;
            if (producer != null) producer.interrupt();
            pos.ready();
        }
    }

    private byte[] renderWindow(long from, long until) {
        long base = VideoAudioMixMath.samplesForUs(from);
        int count = (int)(VideoAudioMixMath.samplesForUs(until) - base);
        MixWriter writer = new MixWriter(base, count);
        if (mixMain) for (long[] seg : segs) {
            if (stopped) break;
            mixRange(mainSrc, seg[2], seg[0], seg[1] - seg[0], from, until, null, writer);
        }
        for (VideoAudioClip c : clips) {
            if (stopped) break;
            if (c.path == null) continue;
            long len = c.endUs() - c.startUs;
            if (c.srcDurUs > 0) len = Math.min(len, c.srcDurUs - c.srcInUs);
            mixRange(new File(c.path), c.startUs, c.srcInUs, len, from, until, c, writer);
        }
        byte[] bytes = new byte[count * FRAME_BYTES];
        VideoAudioMixMath.shortsToBytes(writer.buf, count, bytes);
        return bytes;
    }

    private void mixRange(File file, long start, long src, long len, long from, long until,
                          VideoAudioClip clip, MixWriter writer) {
        long lo = Math.max(start, from), hi = Math.min(start + len, until);
        if (lo >= hi || file == null || !file.isFile()) return;
        try {
            mixSource("预览", file, src + (lo - start), src + (hi - start), lo, hi, clip, writer);
        } catch (Exception ex) {
            if (!stopped) Diag.log(TAG, "跳过无法解码的音频片段：" + ex);
        }
    }

    private void mixSource(final String label, final File file, final long srcStartUs, final long srcEndUs,
                           final long tlStartUs, final long tlEndUs, final VideoAudioClip clip,
                           final MixWriter writer) throws Exception {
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
            if (aTrack < 0) return;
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
                    if (clip != null) g = clip.gainAt(VideoAudioMixMath.usOfSample(k));
                    if (!(g > 0f)) return;
                    writer.add(k, l * g, r * g);
                }
            };

            if (mime.startsWith("audio/raw")) {
                int pcmEnc = VideoEditExport.intOf(fmt, "pcm-encoding", 2);
                if (pcmEnc != 2) throw new Exception(label + " PCM 编码不受支持（只支持 16-bit）");
                mixRaw(label, ex, sr, ch, srcEndUs, tlStartUs, srcStartUs, tlEndUs, srcEndUs, sink, writer);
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
            byte[] pcmBytes = new byte[64 * 1024];
            float[] lr = new float[8192];
            VideoAudioMixMath.Resampler rs = null;
            boolean inDone = false, decDone = false;
            long lastProgress = SystemClock.uptimeMillis();
            while (!decDone) {
                if (stopped) throw new Exception("已取消");
                if (SystemClock.uptimeMillis() - lastProgress > STALL_TIMEOUT_MS) {
                    throw new Exception(label + "音频解码超时");
                }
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
                                    throw new Exception(label + "音频解码缓存不足");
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
                int out = dec.dequeueOutputBuffer(dinfo, DECODE_TIMEOUT_US);
                if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    // 等下一轮
                } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    int pcmEnc = VideoEditExport.intOf(of, "pcm-encoding", 2);
                    if (pcmEnc != 2) throw new Exception(label + "音频解码输出不是 16-bit PCM");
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
                            if (pcmBytes.length < size) pcmBytes = new byte[size];
                            ob.position(dinfo.offset);
                            ob.limit(dinfo.offset + size);
                            ob.get(pcmBytes, 0, size);
                            int frames = size / (2 * ch);
                            if (frames > 0) {
                                if (lr.length < frames * 2) lr = new float[frames * 2];
                                VideoAudioMixMath.pcm16ToStereo(pcmBytes, 0, frames, ch, lr);
                                if (rs == null) rs = new VideoAudioMixMath.Resampler(sr, tlStartUs, srcStartUs, tlEndUs, srcEndUs);
                                long firstFrame = Math.round(pts * (double) sr / 1000000.0);
                                rs.push(lr, frames, firstFrame, sink);
                            }
                        }
                        dec.releaseOutputBuffer(out, false);
                    }
                }
            }
            if (rs != null) rs.finish(sink);
        } catch (Exception e) {
            if (stopped || "已取消".equals(e.getMessage())) throw new Exception("已取消");
            String msg = e.getMessage();
            if (msg != null && msg.startsWith(label)) throw e;
            throw new Exception(label + "混音失败：" + msg, e);
        } finally {
            try { if (dec != null) { try { dec.stop(); } catch (Throwable ignored) { } dec.release(); } } catch (Throwable ignored) { }
            try { ex.release(); } catch (Throwable ignored) { }
        }
    }

    private void mixRaw(String label, MediaExtractor ex, int sr, int ch,
                        long srcEndUs, long tlStartUs, long srcStartUs, long tlEndUs, long srcBoundUs,
                        VideoAudioMixMath.Sink sink, MixWriter writer) throws Exception {
        VideoAudioMixMath.Resampler rs =
                new VideoAudioMixMath.Resampler(sr, tlStartUs, srcStartUs, tlEndUs, srcBoundUs);
        VideoEditExport.Scratch scratch = new VideoEditExport.Scratch(1024 * 1024);
        byte[] bytes = new byte[64 * 1024];
        float[] lr = new float[8192];
        while (true) {
            if (stopped) throw new Exception("已取消");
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
        }
        rs.finish(sink);
    }

    private static final class MixWriter {
        final long base;
        final short[] buf;
        MixWriter(long base, int count) { this.base = base; buf = new short[count * 2]; }
        void add(long k, float l, float r) {
            long index = k - base;
            if (index >= 0 && index < buf.length / 2) VideoAudioMixMath.addFrame(buf, (int)index, l, r);
        }
    }
}
