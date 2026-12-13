package com.fish.lumixhub.wifi;

import java.util.Arrays;

/**
 * Panasonic 32B 分片头 + Q0 元数据 + JPEG 帧重组器（对齐 Pixelshop LumixControlService.ets:1580）。
 * 兼容 Lab DTLS 解密负载（带 9B magic）与 Sync 明文流。
 */
public final class LumixFrameAssembler {

    private static final byte[] MAGIC = new byte[]{
            (byte) 0xfc, (byte) 0x84, (byte) 0xa7, (byte) 0xd0, (byte) 0xba,
            (byte) 0x76, 0x00, 0x21, (byte) 0xff
    };
    private static final int MAX_JPEG = 8 * 1024 * 1024;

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
         * @param packet  整包（官方 updateData 的入参就是它，偏移基准 = 第 0 字节）
         * @param metaLen 偏移 30 读出的 exheader 长度
         */
        void onMeta(byte[] packet, int metaLen);
    }

    private final FrameHandler handler;
    private MetaHandler metaHandler;

    /** 挂一个元数据旁路回调；不挂就完全不触发。 */
    public void setMetaHandler(MetaHandler m) { this.metaHandler = m; }
    private byte[] jpegBuf;
    private int jpegFilled;
    private boolean assembling;
    private long expectedSeq;

    public LumixFrameAssembler(FrameHandler handler) {
        this.handler = handler;
    }

    public void feed(byte[] frag) {
        if (frag == null || frag.length < 32) return;
        int fragLen = ((frag[0] & 0xff) << 8) | (frag[1] & 0xff);
        if (fragLen < 32 || fragLen > frag.length) return;
        byte[] g = fragLen < frag.length ? Arrays.copyOf(frag, fragLen) : frag;

        long seq = u32(g, 4);
        int flags = g[8] & 0xff;
        int metaLen = ((g[30] & 0xff) << 8) | (g[31] & 0xff);
        int dataStart = 32 + metaLen;
        if (dataStart > g.length) return;

        // 帧头包才带完整的 exheader；续传包没有，别把空段喂给调用方
        if (metaHandler != null && metaLen > 0 && (seq == 0 || seq == 0xffffffffL)) {
            try { metaHandler.onMeta(g, metaLen); } catch (Throwable ignored) { }
        }

        boolean magicOk = true;
        for (int i = 0; i < MAGIC.length; i++) {
            if (g[9 + i] != MAGIC[i]) { magicOk = false; break; }
        }
        if (!magicOk) {
            boolean isHead = seq == 0 || seq == 0xffffffffL;
            boolean headOk = isHead && dataStart + 1 < g.length
                    && (g[dataStart] & 0xff) == 0xff && (g[dataStart + 1] & 0xff) == 0xd8;
            boolean contOk = !isHead && assembling && seq == expectedSeq;
            if (!headOk && !contOk) return;
        }

        if (seq == 0xffffffffL) {
            reset();
            emit(Arrays.copyOfRange(g, dataStart, g.length));
            return;
        }
        if (seq == 0) {
            reset();
            long total = u32(g, 22);
            if (total <= 0 || total > MAX_JPEG) return;
            jpegBuf = new byte[(int) total];
            jpegFilled = 0;
            assembling = true;
            expectedSeq = 1;
            append(g, dataStart);
            if ((flags & 1) == 0) finish();
            return;
        }
        if (!assembling || jpegBuf == null || seq != expectedSeq) {
            reset();
            return;
        }
        expectedSeq = (seq + 1) & 0xffffffffL;
        append(g, dataStart);
        if ((flags & 1) == 0) finish();
    }

    private void append(byte[] g, int dataStart) {
        if (jpegBuf == null) return;
        long off = u32(g, 26);
        int len = g.length - dataStart;
        if (off < 0 || len < 0 || off + len > jpegBuf.length) {
            reset();
            return;
        }
        if (len > 0) System.arraycopy(g, dataStart, jpegBuf, (int) off, len);
        jpegFilled += len;
    }

    private void finish() {
        byte[] buf = jpegBuf;
        boolean ok = assembling && buf != null && jpegFilled == buf.length;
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
        jpegFilled = 0;
    }

    private static long u32(byte[] d, int off) {
        return ((d[off] & 0xffL) << 24) | ((d[off + 1] & 0xffL) << 16)
                | ((d[off + 2] & 0xffL) << 8) | (d[off + 3] & 0xffL);
    }
}
