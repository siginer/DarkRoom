package com.fish.lumixhub.wifi;

/**
 * DTLS 记录序号的 64 位滑动窗口：抗重放，同时容忍窗口内（乱序不超过 63 条）的记录。
 *
 * <p>用法分两步：收到记录先 {@link #acceptable(long)} 预检（不推进窗口），
 * AEAD 解密成功后再 {@link #mark(long)} 记账。解密失败的记录不推进窗口，
 * 免得一条伪造编号把合法记录挤出窗口。</p>
 *
 * <p>纯 Java，不依赖 Android / javax.crypto。</p>
 */
public final class DtlsSeqWindow {

    private static final int WINDOW = 64;

    /** 已成功记账的最高序号；-1 表示还没收过任何记录。 */
    private long highest = -1;
    /** bit i = highest - i 已收过（bit 0 即 highest 自身）。 */
    private long mask = 0L;

    /** 重置窗口；seenSeq 本身视为已收（例如握手阶段已用掉的 seq 0）。 */
    public void reset(long seenSeq) {
        highest = seenSeq;
        mask = 1L;
    }

    /** 这个序号现在还能收吗？只判断不改状态。 */
    public boolean acceptable(long seq) {
        if (seq > highest) return true;
        long diff = highest - seq;
        if (diff >= WINDOW) return false;
        return (mask & (1L << diff)) == 0;
    }

    /** 解密成功后记账（重复记账无副作用）。 */
    public void mark(long seq) {
        if (seq > highest) {
            long shift = seq - highest;
            mask = shift >= WINDOW ? 1L : ((mask << shift) | 1L);
            highest = seq;
        } else {
            long diff = highest - seq;
            if (diff < WINDOW) mask |= (1L << diff);
        }
    }
}
