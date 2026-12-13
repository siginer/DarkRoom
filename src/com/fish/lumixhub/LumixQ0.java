package com.fish.lumixhub;

/**
 * Q0 元数据块（UDP 帧 exheader）的游标式解析器（纯 Java，无 android 依赖）。
 *
 * <p>为什么另起一个类：{@link LumixMeta} 的偏移是按官方字段长度累加推断出来的，
 * 而且假设「没有对焦框、没有图标区」。Pixelshop 的实现是<b>对着抓包逐字节核过</b>的，
 * 而且对焦框数量与图标区长度都是按字节里读出来的实际值跳的 —— 对焦框一多，
 * 固定偏移就整体错位。两套口径在「无对焦框、无图标」时完全一致（Av/Tv/Sv 当前值
 * 分别落在 56 / 68 / 80，曝光字节落在 84），所以这里按游标版实现，旧路径留作兜底。</p>
 *
 * <p>布局（全部有边界检查，块被截断时返回已解出的字段）：</p>
 * <pre>
 *   c=32            固定 16 字节头：zoomPos = u8(c+4)、对焦框数 nff = u8(c+15)
 *   跳过 nff*16     对焦框（越界时按剩余长度夹取）
 *   c+=36           Av/Tv/Sv 块：avCur = u16(c+8)、tvCur = i16(c+20)，均为 APEX×256
 *   c+=5            currentExposure = i8(c)、focusDistance = u16(c+1)
 *   c+=1+图标字节   图标数 nic = u8(c)，图标区按 nic 跳过
 *   c+=28           固定保留区
 *   nsv = u8(c)     设置条目数；c+=1 之后就是设置块起点 bs
 *   设置块（实际 75 字节，numSettingValue 只数到 73）：
 *     exposure bs+0 · iso bs+4(u32) · whitebalance bs+10 · recmode2 bs+14 ·
 *     photostyle bs+18 · focusmode bs+20 · quality bs+22 · aspect bs+28 ·
 *     lightmetering bs+34 · liveviewsize bs+36(u8) · operate bs+38(u8) ·
 *     pictureformat bs+54
 * </pre>
 *
 * <p>解不出来的字段一律留默认值（-1 / 空串），调用方按「有就读、没有就不动」处理。</p>
 */
public final class LumixQ0 {

    private LumixQ0() { }

    /** 一次解析的结果。标签为 null 表示这一项没有可显示的读数。 */
    public static final class Info {
        /** 头部 + Av/Tv/Sv 块解出来了。 */
        public boolean ok;
        /** 设置块（nsv>=40 且长度够）解出来了。 */
        public boolean hasSettings;

        public int zoomPos = -1;
        public int avCur256 = -1;
        public int tvCur256 = Integer.MIN_VALUE;
        public int focusDistance = -1;
        /** 头部那一个曝光字节（i8，1/3 EV）。 */
        public int currentExposure = Integer.MIN_VALUE;
        public int evThirds = Integer.MIN_VALUE;
        public long iso = -1;
        public int wb = -1;
        public int recmode2 = -1;
        public int photoStyle = -1;
        public int focusMode = -1;
        public int quality = -1;
        public int aspect = -1;
        public int metering = -1;
        public int liveviewSize = -1;
        public int operate = -1;
        public int pictureFormat = -1;
        public int nsv = -1;

        public String shutterLabel = "";
        public String apertureLabel = "";
        public String evLabel = "";
        public String isoLabel = "";
        public String wbLabel = "";
        public String modeLabel = "";
        public String photoStyleLabel = "";
        public String qualityLabel = "";
        public String aspectLabel = "";
        public String meteringLabel = "";
        public String lvQualityLabel = "";
        public String pictureFormatLabel = "";
    }

    /**
     * 解析一帧的 Q0 元数据。
     *
     * @param pkt     整个 UDP 分片（exheader 从偏移 32 开始）
     * @param metaLen 偏移 30..31 读出的 exheader 长度；用它把读取范围夹在元数据块内
     */
    public static Info parse(byte[] pkt, int metaLen) {
        Info info = new Info();
        if (pkt == null || metaLen <= 0) return info;
        int end = Math.min(pkt.length, 32 + metaLen);
        if (end <= 32) return info;

        int c = 32;
        if (c + 16 > end) return info;
        info.zoomPos = u8(pkt, c + 4);
        int nff = u8(pkt, c + 15);
        c += 16;
        int frames = nff;
        if (c + frames * 16 > end) frames = Math.max(0, (end - c) / 16);
        c += frames * 16;

        if (c + 36 > end) return info;
        int avCur = u16(pkt, c + 8);
        int tvCur = i16(pkt, c + 20);
        c += 36;

        if (c + 5 > end) return info;
        int currentExposure = i8(pkt, c);
        info.focusDistance = u16(pkt, c + 1);
        c += 5;

        if (c + 1 > end) return info;
        int nic = u8(pkt, c);
        int iconBytes = Math.min(nic, end - (c + 1));
        c += 1 + Math.max(0, iconBytes);

        if (c + 28 > end) return info;
        c += 28;

        if (c + 1 > end) return info;
        int nsv = u8(pkt, c);
        c += 1;

        info.ok = true;
        info.nsv = nsv;
        info.avCur256 = avCur;
        info.tvCur256 = tvCur;
        info.currentExposure = currentExposure;
        info.shutterLabel = LumixCodes.formatShutter(tvCur);
        info.apertureLabel = LumixCodes.formatAperture(avCur);

        int bs = c;
        if (nsv >= 40 && bs + 40 <= end) {
            info.hasSettings = true;
            int exposureWord = u16(pkt, bs);
            long iso = u32(pkt, bs + 4);
            int wb = u16(pkt, bs + 10);
            int recmode2 = u16(pkt, bs + 14);
            int quality = u16(pkt, bs + 22);
            int aspect = u16(pkt, bs + 28);
            int metering = u16(pkt, bs + 34);
            int lvSize = u8(pkt, bs + 36);
            int operate = u8(pkt, bs + 38);

            info.evThirds = exposureWord == 0xffff ? currentExposure : LumixCodes.evThirdsOf(exposureWord);
            info.evLabel = LumixCodes.formatEv(info.evThirds);
            info.iso = iso;
            info.isoLabel = orEmpty(LumixCodes.isoLabelOf(iso));
            info.wb = wb;
            info.wbLabel = orEmpty(LumixCodes.wbLabelOf(wb));
            info.recmode2 = recmode2;
            info.modeLabel = orEmpty(LumixCodes.modeLabelOf(recmode2));
            info.quality = quality;
            info.qualityLabel = orEmpty(LumixCodes.qualityLabelOf(quality));
            info.aspect = aspect;
            info.aspectLabel = orEmpty(LumixCodes.aspectLabelOf(aspect));
            info.metering = metering;
            info.meteringLabel = orEmpty(LumixCodes.meteringLabelOf(metering));
            info.liveviewSize = lvSize;
            info.lvQualityLabel = orEmpty(LumixCodes.lvQualityLabelOf(lvSize));
            info.operate = operate;
            if (nsv >= 20) {
                int ps = u16(pkt, bs + 18);
                info.photoStyle = ps;
                info.photoStyleLabel = orEmpty(LumixCodes.photoStyleLabelOf(ps));
            }
            if (nsv >= 22) info.focusMode = u16(pkt, bs + 20);
            if (nsv >= 56 && bs + 56 <= end) {
                int pf = u16(pkt, bs + 54);
                info.pictureFormat = pf;
                info.pictureFormatLabel = orEmpty(LumixCodes.pictureFormatLabelOf(pf));
            }
        } else if (nsv > 0 && bs + 2 <= end) {
            // 设置块不完整：退回头部那一个曝光字节
            info.evThirds = currentExposure;
            info.evLabel = LumixCodes.formatEv(currentExposure);
        }
        return info;
    }

    private static String orEmpty(String s) { return s == null ? "" : s; }

    private static int u8(byte[] b, int off) { return b[off] & 0xFF; }

    private static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int i16(byte[] b, int off) {
        int v = u16(b, off);
        return v >= 0x8000 ? v - 0x10000 : v;
    }

    private static int i8(byte[] b, int off) {
        int v = b[off] & 0xFF;
        return v >= 0x80 ? v - 0x100 : v;
    }

    private static long u32(byte[] b, int off) {
        return ((long) u16(b, off) << 16) | (long) u16(b, off + 2);
    }
}
