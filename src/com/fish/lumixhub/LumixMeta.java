package com.fish.lumixhub;

/**
 * LUMIX UDP 帧头部里「当前曝光三要素」的读取器（纯 Java，无 android 依赖）。
 *
 * <p>依据官方 Lumix Flow 1.7 的反汇编取证（见 {@code build/flow-forensics-min.md}）：
 * <ul>
 *   <li>{@code RemoteUDPPacketManager.D(byte[], off, len)} = 取 {@code b[off, off+len)} 再转小写十六进制；</li>
 *   <li>{@code BASE_DATA.initFILEDMAP()} 的 {@code Map<Integer, String>} 的 Integer 键 = <b>该字段的字节长度</b>
 *       （totalsize/seqno/dataflag/pts/exheadersize 五处与其它方法里真实的 {@code D(b,off,len)} 逐一吻合，确定）；</li>
 *   <li>字段按插入顺序连续排列，因此偏移可由长度累加推出：
 *       totalsize@0(2) · version@2(2) · seqno@4(4) · dataflag@8(1) · srcid@9(6) · srcsubid@15(1) ·
 *       datatype@16(1) · reserve1@17(1) · pts@18(4) · totaldatasize@22(4) · dataoffset@26(4) ·
 *       exheadersize@30(2) · … 头部总长 119 字节。</li>
 * </ul>
 *
 * <p>★ 偏移里只有 totalsize / seqno / dataflag / pts / exheadersize 五个是<b>确证</b>的，
 * 其余（含 Av/Tv/Sv）是<b>按长度累加推断</b>的。所以本类<b>只提供读取</b>，
 * 是否采信由 {@link LiveParam#applyMeta} 用「必须落在 get-setting 候选集合里」来把关：
 * 认不上就什么都不显示，绝不把推断出来的偏移当成事实去显示读数。</p>
 *
 * <p>偏移基准：官方这些方法的入参 byte[] 的第 0 字节。我们自己的
 * {@code LumixFrameAssembler} 读的是 {@code fragLen=0..1}、{@code seq=4..7}、{@code flags=8}、
 * {@code metaLen=30..31} —— 与官方四个独立字段完全一致，所以可以直接用同一套下标。</p>
 */
public final class LumixMeta {

    private LumixMeta() { }

    /** 头部总长：官方 61 个字段按长度累加到 numSettingValue 结束。[推断] */
    public static final int HEADER_LEN = 119;

    /** 光圈块：max / min / current（各 2 字节）。 */
    public static final int OFF_AV_MAX_1 = 48, OFF_AV_MIN_1 = 52, OFF_AV_CURRENT_1 = 56;
    /** 快门块。 */
    public static final int OFF_TV_MAX_1 = 60, OFF_TV_MIN_1 = 64, OFF_TV_CURRENT_1 = 68;
    /** 感光度块（ISO）。 */
    public static final int OFF_SV_MAX_1 = 72, OFF_SV_MIN_1 = 76, OFF_SV_CURRENT_1 = 80;
    /** 曝光补偿（1 字节）。 */
    public static final int OFF_CURRENT_EXPOSURE = 84;
    /** settingValue 条目数（1 字节）。 */
    public static final int OFF_NUM_SETTING_VALUE = 118;

    /** 这段字节够不够读。 */
    public static boolean has(byte[] b, int off, int len) {
        return b != null && off >= 0 && len > 0 && off + len <= b.length;
    }

    /** 无符号 8 位。 */
    public static int u8(byte[] b, int off) {
        return has(b, off, 1) ? (b[off] & 0xFF) : -1;
    }

    /** 无符号 16 位大端（网络序；官方是按字节顺序转 hex 的）。 */
    public static int u16(byte[] b, int off) {
        if (!has(b, off, 2)) return -1;
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    /** 读一个「max/min/current」三元组；任何一个读不到就返回 null。 */
    public static int[] triple(byte[] b, int offMax, int offMin, int offCur) {
        if (!has(b, offCur, 2) || !has(b, offMin, 2) || !has(b, offMax, 2)) return null;
        return new int[]{ u16(b, offMax), u16(b, offMin), u16(b, offCur) };
    }

    /**
     * 三元组自洽吗：min ≤ current ≤ max。
     *
     * <p>这是「偏移猜对了没有」的第一道闸：三个字段用的是同一套相对结构，
     * 一起读出来必须满足区间关系；偏移猜错时几乎不可能恰好满足。</p>
     */
    public static boolean plausible(int max, int min, int cur) {
        return min >= 0 && cur >= 0 && max >= 0 && min <= cur && cur <= max;
    }
}
