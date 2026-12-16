package com.fish.lumixhub.wifi;

import java.util.Arrays;

/**
 * Panasonic 32B 分片头 + Q0 元数据 + JPEG 帧重组器（对齐 Pixelshop LumixControlService.ets:1580）。
 * 兼容 Lab DTLS 解密负载（带 9B magic）与 Sync 明文流。
 *
 * <p>分片按偏移重组，允许同一帧内的分片乱序到达；只有最后一片（flags bit0 = 0）
 * 到齐且 [0,total) 全部覆盖才吐出一帧。缺片 / 越界 / 区间表溢出时直接丢弃这一帧，
 * 等下一个帧头包（seq=0）重建 —— 绝不把半帧当整帧交出去。</p>
 *
 * <p>{@link #feed(byte[], int)} 不复制输入、不保留缓冲区引用，收包循环可以放心复用同一个
 * datagram 缓冲；只有元数据旁路和最终吐出的 JPEG 会各自拷一份。</p>
 */
public final class LumixFrameAssembler {

    private static final byte[] MAGIC = new byte[]{
            (byte) 0xfc, (byte) 0x84, (byte) 0xa7, (byte) 0xd0, (byte) 0xba,
            (byte) 0x76, 0x00, 0x21, (byte) 0xff
    };
    private static final int MAX_JPEG = 8 * 1024 * 1024;
    /** 单帧内乱序空洞的最多段数；顺序到达时分片会不断并入同一段，常年只有 1 段。 */
    private static final int MAX_INTERVALS = 64;

    public interface FrameHandler {
        void onFrame(byte[] jpeg);
    }

    /**
     * exheader 元数据回调：只在帧头包上触发，拿到的是 32B 头之后、JPEG 之前那一段原始字节。
     *
     * <p>纯只读旁路：重组逻辑一个字都不改，只是把以前直接跳过的这段字节交给调用方。
     * 官方 Lumix Flow 的当前值（光圈 / 快门 / ISO / 白平衡 …）就藏在这段里。</p>
     */
    public interface MetaHandler {
        /**
         * @param packet  帧头包的独立拷贝（可保留，不受收包缓冲复用影响）
         * @param metaLen 偏移 30 读出的 exheader 长度
         */
        void onMeta(byte[] packet, int metaLen);
    }

    private final FrameHandler handler;
    private MetaHandler metaHandler;

    /** 挂一个元数据旁路回调；不挂就完全不触发。 */
    public void setMetaHandler(MetaHandler m) { this.metaHandler = m; }

    private byte[] jpegBuf;
    private int jpegTotal;
    private boolean assembling;
    /** 是否已见到最后一片（flags bit0 = 0）。乱序时它可能比中间片先到。 */
    private boolean lastSeen;
    /** 已收到的字节区间，按起点升序、互不重叠、相邻已合并。 */
    private final int[] ivStart = new int[MAX_INTERVALS];
    private final int[] ivEnd = new int[MAX_INTERVALS];
    private int ivCount;

    public LumixFrameAssembler(FrameHandler handler) {
        this.handler = handler;
    }

    /** 兼容入口：整个数组即一个分片。 */
    public void feed(byte[] frag) {
        if (frag != null) feed(frag, frag.length);
    }

    /**
     * 喂一个分片。
     *
     * @param buf 数据报缓冲（调用方可能复用，本方法不保留引用）
     * @param len 本数据报有效长度
     */
    public void feed(byte[] buf, int len) {
        if (buf == null || len < 32 || len > buf.length) return;
        int fragLen = ((buf[0] & 0xff) << 8) | (buf[1] & 0xff);
        if (fragLen < 32 || fragLen > len) return;

        long seq = u32(buf, 4);
        int flags = buf[8] & 0xff;
        int metaLen = ((buf[30] & 0xff) << 8) | (buf[31] & 0xff);
        int dataStart = 32 + metaLen;
        if (dataStart > fragLen) return;

        boolean isHead = seq == 0 || seq == 0xffffffffL;
        // 帧头包才带完整的 exheader；给旁路一份独立拷贝（buf 被收包循环复用）
        if (metaHandler != null && metaLen > 0 && isHead) {
            try { metaHandler.onMeta(Arrays.copyOf(buf, fragLen), metaLen); } catch (Throwable ignored) { }
        }

        boolean magicOk = true;
        for (int i = 0; i < MAGIC.length; i++) {
            if (buf[9 + i] != MAGIC[i]) { magicOk = false; break; }
        }
        if (!magicOk) {
            boolean headOk = isHead && dataStart + 1 < fragLen
                    && (buf[dataStart] & 0xff) == 0xff && (buf[dataStart + 1] & 0xff) == 0xd8;
            boolean contOk = !isHead && assembling && jpegBuf != null;
            if (!headOk && !contOk) return;
        }

        if (seq == 0xffffffffL) {
            reset();
            emit(Arrays.copyOfRange(buf, dataStart, fragLen));
            return;
        }
        if (seq == 0) {
            reset();
            long total = u32(buf, 22);
            if (total <= 0 || total > MAX_JPEG) return;
            jpegBuf = new byte[(int) total];
            jpegTotal = (int) total;
            assembling = true;
            if (!append(buf, dataStart, fragLen)) { reset(); return; }
            if ((flags & 1) == 0) lastSeen = true;
            if (lastSeen && covered()) finish();
            return;
        }
        // 续传片：头包丢了或还没到就收不到可拼的帧，直接丢这一段
        if (!assembling || jpegBuf == null) return;
        if (!append(buf, dataStart, fragLen)) { reset(); return; }
        if ((flags & 1) == 0) lastSeen = true;
        if (lastSeen && covered()) finish();
    }

    /** @return false 表示越界或区间表溢出（这一帧废掉） */
    private boolean append(byte[] g, int dataStart, int gLen) {
        if (jpegBuf == null) return false;
        long offL = u32(g, 26);
        int len = gLen - dataStart;
        if (offL < 0 || len < 0 || offL + len > jpegBuf.length) return false;
        if (len == 0) return true;
        int off = (int) offL;
        if (!addInterval(off, off + len)) return false;
        System.arraycopy(g, dataStart, jpegBuf, off, len);
        return true;
    }

    /**
     * 把 [start,end) 并进区间表。
     * 完全被已有区间包住的分片视为重复，直接忽略；部分重叠则合并。
     */
    private boolean addInterval(int start, int end) {
        int i = 0;
        while (i < ivCount && ivEnd[i] < start) i++;
        if (i < ivCount && ivStart[i] <= start && end <= ivEnd[i]) return true;

        int nStart = start, nEnd = end;
        int j = i;
        while (j < ivCount && ivStart[j] <= end) {
            if (ivStart[j] < nStart) nStart = ivStart[j];
            if (ivEnd[j] > nEnd) nEnd = ivEnd[j];
            j++;
        }
        int removed = j - i;
        int newCount = ivCount - removed + 1;
        if (newCount > MAX_INTERVALS) return false;
        if (ivCount - j > 0) {
            System.arraycopy(ivStart, j, ivStart, i + 1, ivCount - j);
            System.arraycopy(ivEnd, j, ivEnd, i + 1, ivCount - j);
        }
        ivStart[i] = nStart;
        ivEnd[i] = nEnd;
        ivCount = newCount;
        return true;
    }

    private boolean covered() {
        return jpegTotal > 0 && ivCount == 1 && ivStart[0] == 0 && ivEnd[0] >= jpegTotal;
    }

    private void finish() {
        byte[] buf = jpegBuf;
        boolean ok = assembling && lastSeen && buf != null && covered();
        reset();
        if (ok) emit(buf);
    }

    private void emit(byte[] jpeg) {
        if (jpeg == null || jpeg.length < 4) return;
        if ((jpeg[0] & 0xff) != 0xff || (jpeg[1] & 0xff) != 0xd8) return;
        if (handler != null) handler.onFrame(jpeg);
    }

    private void reset() {
        assembling = false;
        jpegBuf = null;
        jpegTotal = 0;
        lastSeen = false;
        ivCount = 0;
    }

    private static long u32(byte[] d, int off) {
        return ((d[off] & 0xffL) << 24) | ((d[off + 1] & 0xffL) << 16)
                | ((d[off + 2] & 0xffL) << 8) | ((d[off + 3] & 0xffL));
    }
}
