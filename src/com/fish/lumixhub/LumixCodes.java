package com.fish.lumixhub;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 相机设置值的「编码 → 人读数」解码表（纯 Java，无 android / org.json 依赖）。
 *
 * <p>为什么需要它：{@code /remote/get-setting} 给的 {@code item} 是内部编码
 * （白平衡 {@code 0x8008}、快门 {@code 0x00001F40}、光圈 {@code 0x0300}），
 * 相机把给人看的显示串放在同一元素的 {@code subitem} 里。相机没给 {@code subitem}
 * 时，面板就只能摆十六进制 —— 这正是「参数条显示 0x8008」的直接原因。</p>
 *
 * <p>取值口径来自 Pixelshop（github.com/PixelStudioforEveryone/Pixelshop）
 * 逐字节核对过的实现与抓包报告，这里按同一套表移植：
 * <ul>
 *   <li>{@code iso}：无符号 32 位 ISO 值，{@code 0xffffffff} = AUTO；</li>
 *   <li>{@code shtrspeed}：{@code "N/256"}（N = APEX Tv×256，16 位有符号）
 *       或 32 位快门字（{@code 0xFFFFFFFF}=B、{@code 0x0FFFFFFF}/{@code 0x0FFFFFFE}=自动、
 *       bit31=秒档、否则分数档）；</li>
 *   <li>{@code focal}（光圈）：APEX Av×256；</li>
 *   <li>{@code exposure}：{@code 0x0000} 居中、bit15 为负、单位 1/3 EV；</li>
 *   <li>{@code whitebalance} / {@code photostyle} / {@code aspectratio} /
 *       {@code lightmetering} / {@code liveviewsize}：16 位编码查表。</li>
 * </ul>
 *
 * <p>★ 两条硬规矩：<b>解不出来就返回 null</b>（调用方显示「未识别」，绝不把编码原样摆出去，
 * 更不编一个像样的错读数）；<b>快门和光圈的编码形态有歧义</b>（同一个 16 位字既可能是
 * APEX×256 也可能是快门毫秒字），必须靠整组候选值一起判，判不出来就整组不解。</p>
 */
public final class LumixCodes {

    private LumixCodes() { }

    /** 英寸符号：写成字符常量，源码里就不必出现转义引号。 */
    private static final char INCH = 34;

    // ---------------- 原始值解析 ----------------

    /** {@code 0x} + 至少 4 位小写十六进制。 */
    public static String hexWord(long v) {
        String s = Long.toHexString(v & 0xFFFFFFFFL);
        while (s.length() < 4) s = "0" + s;
        return "0x" + s;
    }

    /** 这个串是 {@code 0x} 开头的十六进制字吗？ */
    public static boolean isHexWord(String raw) {
        if (raw == null) return false;
        String t = raw.trim();
        if (t.length() < 3) return false;
        if (t.charAt(0) != '0') return false;
        char x = t.charAt(1);
        if (x != 'x' && x != 'X') return false;
        for (int i = 2; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    /** 原始值 → 无符号 32 位整数；解析不了返回 -1。 */
    public static long word(String raw) {
        if (raw == null) return -1;
        String t = raw.trim();
        if (t.isEmpty()) return -1;
        try {
            if (isHexWord(t)) {
                String h = t.substring(2);
                if (h.length() > 8) return -1;
                return Long.parseLong(h, 16);
            }
            long v = Long.parseLong(t);
            if (v < 0 || v > 0xFFFFFFFFL) return -1;
            return v;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * {@code "N/256"} 形式的分子（16 位有符号）；不是这个形状返回 {@link Integer#MIN_VALUE}。
     *
     * <p>分母必须是 256：显示串 {@code 1/125} 也会被拆成两半，不挡住就会把读数当成编码再解一遍。</p>
     */
    public static int shutterNumerator(String raw) {
        if (raw == null) return Integer.MIN_VALUE;
        String t = raw.trim();
        int slash = t.indexOf('/');
        if (slash <= 0 || slash != t.lastIndexOf('/')) return Integer.MIN_VALUE;
        if (!t.substring(slash + 1).trim().equals("256")) return Integer.MIN_VALUE;
        try {
            int n = Integer.parseInt(t.substring(0, slash).trim());
            if (n >= 0x8000 && n <= 0xFFFF) n -= 0x10000;
            return n;
        } catch (Throwable ignored) {
            return Integer.MIN_VALUE;
        }
    }

    /** 两个读数串是不是同一个意思（忽略大小写与空白）。 */
    public static boolean sameLabel(String a, String b) {
        if (a == null || b == null) return false;
        return squash(a).equals(squash(b));
    }

    private static String squash(String s) {
        StringBuilder sb = new StringBuilder();
        String t = s.trim();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == ' ' || c == 160 || c == 12288) continue;
            sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    // ---------------- 快门 ----------------

    private static final double[] SHUTTER_DENS = {
            1.3, 1.6, 2, 2.5, 3.2, 4, 5, 6.4, 8, 10, 13, 16, 20, 25, 32, 40, 50, 64, 80, 100,
            125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200,
            4000, 5000, 6400, 8000
    };

    private static final double[] SHUTTER_SECS = {
            0.4, 0.5, 0.6, 0.8, 1, 1.3, 1.6, 2, 2.5, 3.2, 4, 5, 6.4, 8, 10, 13, 16, 20, 25,
            32, 40, 50, 64
    };

    public static final long SHUTTER_WORD_BULB = 0xFFFFFFFFL;
    public static final long SHUTTER_WORD_AUTO_R = 0x0FFFFFFFL;
    public static final long SHUTTER_WORD_AUTO_W = 0x0FFFFFFEL;

    public static final int SHUTTER_UNKNOWN = 0;
    public static final int SHUTTER_APEX = 1;
    public static final int SHUTTER_WORD = 2;

    private static int nearestIndex(double x, double[] values) {
        int best = 0;
        double bestDist = Double.MAX_VALUE;
        for (int i = 0; i < values.length; i++) {
            double d = Math.abs(Math.log(x / values[i]));
            if (d < bestDist) { bestDist = d; best = i; }
        }
        return best;
    }

    /** 去掉多余的 {@code .0}。 */
    public static String trimNumber(double v) {
        String s = String.format(Locale.US, "%.1f", v);
        if (s.endsWith(".0")) s = s.substring(0, s.length() - 2);
        return s;
    }

    /** APEX Tv×256（有符号，负数是慢门）→ {@code 1/250} 或 {@code 1.3"}。 */
    public static String formatShutter(int tv256) {
        double tv = tv256 / 256.0;
        double seconds = Math.pow(2, -tv);
        if (!(seconds > 0) || Double.isInfinite(seconds)) return "--";
        if (seconds <= 0.35) {
            double den = SHUTTER_DENS[nearestIndex(1 / seconds, SHUTTER_DENS)];
            return "1/" + trimNumber(den);
        }
        double sec = SHUTTER_SECS[nearestIndex(seconds, SHUTTER_SECS)];
        return trimNumber(sec) + INCH;
    }

    /**
     * 松下 32 位快门字 → 读数。
     *
     * <p>bit31 不是可以掩掉的标志位：{@code 0x00000640}（1/1.6"）与 {@code 0x80000640}（1.6"）
     * 是两个不同的档。抓包核过的两个例子：{@code 0x00001F40} = 1/8"、{@code 0x007A1200} = 1/8000"。</p>
     */
    public static String formatShutterWord(long word) {
        long v = word & 0xFFFFFFFFL;
        if (v == SHUTTER_WORD_BULB) return "B";
        if (v == SHUTTER_WORD_AUTO_R || v == SHUTTER_WORD_AUTO_W) return "自动";
        long milli = v & 0x7FFFFFFFL;
        if (milli == 0) return "--";
        double seconds = milli / 1000.0;
        if ((v & 0x80000000L) != 0) return trimNumber(seconds) + INCH;
        return "1/" + trimNumber(seconds);
    }

    /**
     * 这个原始值是不是按 32 位字写的？
     *
     * <p>不能只看数值：抓包里的 {@code 0x00001F40} 数值只有 8000（没超 16 位），
     * 但它是 8 位十六进制的 32 位快门字，按 APEX 解会错成 1/8000。所以十六进制位数也要算。</p>
     */
    private static boolean wideWord(String raw) {
        if (!isHexWord(raw)) return false;
        return raw.trim().length() - 2 > 4;
    }

    private static int tvOf(long w) {
        int v = (int) (w & 0xFFFF);
        return v >= 0x8000 ? v - 0x10000 : v;
    }

    private static double secondsOfTv(int tv256) {
        return Math.pow(2, -(tv256 / 256.0));
    }

    /**
     * 整组快门候选值用的是哪种编码。
     *
     * <p>16 位以内的字两种编码都讲得通，所以只有在「整组按 APEX 解都落在标准档、
     * 至少三档不同、且最快一档快过 1/60 秒」时才敢认 APEX —— 16 位快门字根本表达不出
     * 比 1/65 秒更快的档，这条不成立就说明不是毫秒字。</p>
     */
    private static int shutterModeOf(List<String> domain) {
        if (domain == null || domain.isEmpty()) return SHUTTER_UNKNOWN;
        boolean anyApex = false;
        boolean anyWord = false;
        int total = 0;
        for (int i = 0; i < domain.size(); i++) {
            String s = domain.get(i);
            if (s == null) continue;
            total++;
            if (shutterNumerator(s) != Integer.MIN_VALUE) { anyApex = true; continue; }
            long w = word(s);
            if (w < 0) continue;
            if (w > 0xFFFF || wideWord(s)) anyWord = true;
        }
        if (total == 0) return SHUTTER_UNKNOWN;
        if (anyWord) return SHUTTER_WORD;
        if (anyApex) return SHUTTER_APEX;
        int n = 0;
        double fastest = Double.MAX_VALUE;
        Set<String> distinct = new HashSet<String>();
        for (int i = 0; i < domain.size(); i++) {
            String s = domain.get(i);
            if (s == null) continue;
            long w = word(s);
            if (w < 0 || w > 0xFFFF) continue;
            n++;
            int tv = tvOf(w);
            double seconds = secondsOfTv(tv);
            if (seconds < fastest) fastest = seconds;
            distinct.add(formatShutter(tv));
        }
        if (n > 0 && distinct.size() >= 3 && fastest < 1.0 / 60.0) return SHUTTER_APEX;
        return SHUTTER_UNKNOWN;
    }

    private static String shutterLabel(String raw, List<String> domain) {
        int n = shutterNumerator(raw);
        if (n != Integer.MIN_VALUE) return formatShutter(n);
        long w = word(raw);
        if (w < 0) return null;
        if (w == SHUTTER_WORD_BULB) return "B";
        if (w == SHUTTER_WORD_AUTO_R || w == SHUTTER_WORD_AUTO_W) return "自动";
        int mode = shutterModeOf(domain);
        if (mode == SHUTTER_WORD) return formatShutterWord(w);
        if (mode == SHUTTER_APEX) return formatShutter(tvOf(w));
        if (w > 0xFFFF || wideWord(raw)) return formatShutterWord(w);
        // 没有候选集、值又是 16 位以内的字：只有解出来比 1/100 秒更快才敢断定是 APEX
        int tv = tvOf(w);
        return secondsOfTv(tv) < 1.0 / 100.0 ? formatShutter(tv) : null;
    }

    // ---------------- 光圈 ----------------

    private static final double[] APERTURES = {
            1, 1.1, 1.2, 1.4, 1.6, 1.8, 2, 2.2, 2.5, 2.8, 3.2, 3.5, 4, 4.5, 5, 5.6, 6.3, 7.1, 8,
            9, 10, 11, 13, 14, 16, 18, 20, 22, 25, 29, 32
    };

    public static final int APERTURE_UNKNOWN = 0;
    public static final int APERTURE_APEX = 1;
    public static final int APERTURE_TENTHS = 2;

    /** APEX Av×256 → {@code F4.5}。 */
    public static String formatAperture(int av256) {
        if (av256 < 0) return "--";
        double f = Math.pow(2, (av256 / 256.0) / 2.0);
        return "F" + trimNumber(APERTURES[nearestIndex(f, APERTURES)]);
    }

    /** Av×256 落在标准光圈表的哪一档；认不出返回 -1。 */
    public static int apertureIndexOf(int av256) {
        if (av256 < 0) return -1;
        double f = Math.pow(2, (av256 / 256.0) / 2.0);
        int idx = nearestIndex(f, APERTURES);
        return Math.abs(Math.log(f / APERTURES[idx])) <= 0.08 ? idx : -1;
    }

    private static double fOfAv(long av256) {
        return Math.pow(2, (av256 / 256.0) / 2.0);
    }

    /** 整组光圈候选值用的是哪种编码。 */
    private static int apertureModeOf(List<String> domain) {
        if (domain == null || domain.isEmpty()) return APERTURE_APEX;
        int total = 0, hex = 0, apexOk = 0, tenths = 0;
        Set<String> distinct = new HashSet<String>();
        for (int i = 0; i < domain.size(); i++) {
            String s = domain.get(i);
            if (s == null) continue;
            String t = s.trim();
            if (t.isEmpty()) continue;
            total++;
            if (isHexWord(t)) {
                hex++;
                long w = word(t);
                if (w >= 0 && w <= 0xFFFF) {
                    double f = fOfAv(w);
                    if (f >= 0.8 && f <= 64) {
                        int idx = nearestIndex(f, APERTURES);
                        if (Math.abs(Math.log(f / APERTURES[idx])) <= 0.08) {
                            apexOk++;
                            distinct.add(trimNumber(APERTURES[idx]));
                        }
                    }
                }
            } else {
                long d = word(t);
                if (d >= 8 && d <= 999) { tenths++; distinct.add(trimNumber(d / 10.0)); }
            }
        }
        if (total == 0) return APERTURE_UNKNOWN;
        if (hex > 0 && hex * 10 >= total * 8 && apexOk * 10 >= hex * 8 && distinct.size() >= 2) {
            return APERTURE_APEX;
        }
        if (tenths * 10 >= total * 8 && distinct.size() >= 2) return APERTURE_TENTHS;
        return APERTURE_UNKNOWN;
    }

    private static String apertureLabel(String raw, List<String> domain) {
        if (apertureModeOf(domain) == APERTURE_UNKNOWN) return null;
        String t = raw.trim();
        if (!isHexWord(t)) {
            // 纯十进制 8..999：机身直接给的 f 值 ×10（f/2.8 → 28、f/16 → 160）
            long d = word(t);
            if (d >= 8 && d <= 999) return "F" + trimNumber(d / 10.0);
            return null;
        }
        long w = word(t);
        if (w < 0 || w > 0xFFFF) return null;
        double f = fOfAv(w);
        if (f < 0.8 || f > 64) return null;
        int idx = nearestIndex(f, APERTURES);
        // 吸附误差超过 8% 就不是 Av×256，宁可不显示也不给错光圈
        if (Math.abs(Math.log(f / APERTURES[idx])) > 0.08) return null;
        return "F" + trimNumber(APERTURES[idx]);
    }

    // ---------------- 曝光补偿 / ISO ----------------

    /** 1/3 EV 步数 → {@code +0.7}。 */
    public static String formatEv(int thirds) {
        if (thirds == 0) return "0.0";
        String sign = thirds < 0 ? "-" : "+";
        return sign + String.format(Locale.US, "%.1f", Math.abs(thirds) / 3.0);
    }

    /** 曝光字 → 1/3 EV 步数（{@code 0xffff} 视作 0）。 */
    public static int evThirdsOf(int value) {
        if (value == 0xffff) return 0;
        return (value & 0x8000) != 0 ? -(value & 0x7fff) : value;
    }

    private static String exposureLabel(String raw) {
        if (!isHexWord(raw)) return null;
        long w = word(raw);
        if (w < 0 || w > 0xFFFF) return null;
        int thirds = evThirdsOf((int) w);
        if (thirds < -36 || thirds > 36) return null;
        return formatEv(thirds);
    }

    /**
     * ISO 字 → 读数（{@code 0xffffffff} = AUTO）。
     *
     * <p>S9 等机型的扩展低感光度 / 状态值高位带标记（实测候选：{@code 0x10000032} /
     * {@code 0x10000040} / {@code 0x10000050} = ISO 50 / 64 / 80）。直接按 32 位整数显示
     * 会变成 268435536 这种乱值，还把取景快捷条撑到显示不全 —— 这里只认合理范围
     * （≤ 4096000），高位带标记时取低 16 位再判断。</p>
     */
    public static String isoLabelOf(long v) {
        long x = v & 0xFFFFFFFFL;
        if (x == 0xFFFFFFFFL) return "AUTO";
        if (x == 0) return "--";
        if (x <= 4096000L) return String.valueOf(x);
        // S9 等机型用高字节带标记：0x10000032/40/50 = ISO 50/64/80；0x20000000|ISO = 64000..204800。
        // 低 24 位才是 ISO 数值（之前只取低 16 位，把 0x20013880 解成了 14464 这种超范围乱值）。
        long low = x & 0x00FFFFFFL;
        if (low >= 1 && low <= 4096000L) return String.valueOf(low);
        return "--";
    }

    private static String isoLabel(String raw) {
        long w = word(raw);
        if (w < 0) return null;
        if (w == 0xFFFFFFFFL) return "AUTO";
        if (w == 0) return null;
        String s = isoLabelOf(w);
        if (s == null || s.isEmpty() || "--".equals(s)) return null;
        return s;
    }

    // ---------------- 查表类 ----------------

    private static final int[] WB_KEYS = {
            0x0002, 0x8014, 0x8015, 0x0004, 0x8008, 0x800f, 0x0006, 0x0007,
            0x800b, 0x800c, 0x800d, 0x800e, 0x8010, 0x8011, 0x8012, 0x8013
    };
    private static final String[] WB_NAMES = {
            "自动", "自动·冷", "自动·暖", "日光", "阴天", "阴影", "卤素灯", "闪光",
            "白设置1", "白设置2", "白设置3", "白设置4", "色温1", "色温2", "色温3", "色温4"
    };

    private static final int[] ASPECT_KEYS = {0x0001, 0x0002, 0x0003, 0x0004, 0x000a, 0x000b};
    private static final String[] ASPECT_NAMES = {"4:3", "3:2", "16:9", "1:1", "65:24", "2:1"};

    private static final int[] METERING_KEYS = {0x0001, 0x0002, 0x0000, 0x0003};
    private static final String[] METERING_NAMES = {"多重", "中央", "点", "高光"};

    private static final int[] LVQ_KEYS = {0x00, 0x01, 0x02};
    private static final String[] LVQ_NAMES = {"流畅", "标准", "精细"};

    private static final int[] QUALITY_KEYS = {0x0000, 0x0001, 0x0003, 0x0004, 0x0005};
    private static final String[] QUALITY_NAMES = {"JPG FINE", "JPG STD.", "RAW", "RAW+FINE", "RAW+STD."};

    private static final int[] PICFMT_KEYS = {0x0000, 0x0001, 0x0002};
    private static final String[] PICFMT_NAMES = {"JPEG/HEIF", "RAW+JPEG/HEIF", "RAW"};

    private static final int[] MODE_KEYS = {0x0000, 0x0001, 0x0002, 0x0003, 0x0005, 0x0007,
            0x0008, 0x0009, 0x000a, 0x000c};
    private static final String[] MODE_NAMES = {"P", "A", "S", "M", "CM", "iA", "C1", "C2", "C3", "S&Q"};

    private static final int[] PS_KEYS = {
            0x0000, 0x0001, 0x0002, 0x002c, 0x0012, 0x0004, 0x0005, 0x0003, 0x000f, 0x0011,
            0x002d, 0x0032, 0x0034, 0x0029, 0x002a, 0x000e, 0x0028, 0x0031, 0x0010, 0x001d,
            0x0023, 0x002b, 0x0030, 0x0033, 0x0036, 0x0037
    };
    private static final String[] PS_NAMES = {
            "标准", "生动", "自然", "L.新经典", "平直", "风景画", "人像", "单色", "L.单色", "L.单色D",
            "L.单色S", "LEICA 单色", "Cinelike A2", "电影动态范围2", "电影模式视频2", "Like709",
            "V-Log", "实时LUT", "HLG2100", "HLG 标准", "HLG 单色", "HLG", "HLG2100 Full",
            "ARRI LogC3", "L.经典", "L.经典金"
    };

    private static String tableLabel(String raw, int[] keys, String[] names) {
        long w = word(raw);
        if (w < 0 || w > 0xFFFF) return null;
        int v = (int) w;
        for (int i = 0; i < keys.length; i++) if (keys[i] == v) return names[i];
        return null;
    }

    public static String wbLabelOf(int v) { return lookup(v, WB_KEYS, WB_NAMES); }
    public static String aspectLabelOf(int v) { return lookup(v, ASPECT_KEYS, ASPECT_NAMES); }
    public static String meteringLabelOf(int v) { return lookup(v, METERING_KEYS, METERING_NAMES); }
    public static String lvQualityLabelOf(int v) { return lookup(v, LVQ_KEYS, LVQ_NAMES); }
    public static String qualityLabelOf(int v) { return lookup(v, QUALITY_KEYS, QUALITY_NAMES); }
    public static String pictureFormatLabelOf(int v) { return lookup(v, PICFMT_KEYS, PICFMT_NAMES); }
    public static String modeLabelOf(int v) { return lookup(v, MODE_KEYS, MODE_NAMES); }

    public static String photoStyleLabelOf(int v) {
        String s = lookup(v, PS_KEYS, PS_NAMES);
        if (s != null) return s;
        if (v >= 0x0013 && v <= 0x001c) return "MY PHOTO STYLE " + (v - 0x0012);
        return null;
    }

    private static String lookup(int v, int[] keys, String[] names) {
        int x = v & 0xFFFF;
        for (int i = 0; i < keys.length; i++) if (keys[i] == x) return names[i];
        return null;
    }

    // ---------------- 分发 ----------------

    private static String norm(String type) {
        return type == null ? "" : type.trim().toLowerCase(Locale.US);
    }

    /**
     * 整组候选值能不能可信地解成人读数。
     *
     * <p>只有快门和光圈需要看整组（编码形态有歧义）；其余类型逐值解，解不出来就不显示。</p>
     */
    public static boolean decodable(String type, List<String> domain) {
        String t = norm(type);
        if (domain == null || domain.isEmpty()) return true;
        if (t.equals("shtrspeed") || t.equals("shtrspeedsyncro")) {
            return shutterModeOf(domain) != SHUTTER_UNKNOWN;
        }
        if (t.equals("focal")) return apertureModeOf(domain) != APERTURE_UNKNOWN;
        return true;
    }

    /** 按类型键把一个原始值解成人读数；解不出来返回 null。 */
    public static String label(String type, String raw) { return label(type, raw, null); }

    /**
     * 按类型键把一个原始值解成人读数；解不出来返回 null。
     *
     * @param domain 这一行的全部候选值（快门 / 光圈靠它定编码形态），可为 null
     */
    public static String label(String type, String raw, List<String> domain) {
        if (raw == null) return null;
        String t = norm(type);
        if (t.equals("iso") || t.equals("sensitivitydb")) return isoLabel(raw);
        if (t.equals("shtrspeed") || t.equals("shtrspeedsyncro")) return shutterLabel(raw, domain);
        if (t.equals("focal")) return apertureLabel(raw, domain);
        if (t.equals("exposure")) return exposureLabel(raw);
        if (t.equals("whitebalance")) return tableLabel(raw, WB_KEYS, WB_NAMES);
        if (t.equals("photostyle")) return photoStyleLabel(raw);
        if (t.equals("focusmode")) return focusModeLabel(raw);
        if (t.equals("drivemode")) return driveModeLabel(raw);
        if (t.equals("aspectratio")) return tableLabel(raw, ASPECT_KEYS, ASPECT_NAMES);
        if (t.equals("lightmetering")) return tableLabel(raw, METERING_KEYS, METERING_NAMES);
        if (t.equals("liveviewsize")) return tableLabel(raw, LVQ_KEYS, LVQ_NAMES);
        if (t.equals("quality")) return tableLabel(raw, QUALITY_KEYS, QUALITY_NAMES);
        if (t.equals("pictureformat")) return tableLabel(raw, PICFMT_KEYS, PICFMT_NAMES);
        if (t.equals("recmode2")) return tableLabel(raw, MODE_KEYS, MODE_NAMES);
        return null;
    }

    private static String photoStyleLabel(String raw) {
        long w = word(raw);
        if (w < 0 || w > 0xFFFF) return null;
        return photoStyleLabelOf((int) w);
    }

    /** 对焦模式（S9 候选：0x0004 / 0x0005 / 0x0003；Q0 当前值同编码）。 */
    public static String focusModeLabelOf(int v) {
        switch (v & 0xFFFF) {
            case 0x0004: return "AFS 单次";
            case 0x0005: return "AFF 灵活";
            case 0x0003: return "AFC 连续";
            case 0x0001: return "MF 手动";
            case 0x0002: return "AF 辅助";
            default: return null;
        }
    }

    /** 驱动模式（S9 候选：0x0000 单张 / 0x0001 连拍 / 0x0009 预拍 / 0x0004 定时 / 0x0003 包围）。 */
    public static String driveModeLabelOf(int v) {
        switch (v & 0xFFFF) {
            case 0x0000: return "单张";
            case 0x0001: return "连拍";
            case 0x0009: return "预拍/连拍";
            case 0x0004: return "自拍定时";
            case 0x0003: return "包围曝光";
            default: return null;
        }
    }

    private static String focusModeLabel(String raw) {
        long w = word(raw);
        if (w < 0 || w > 0xFFFF) return null;
        return focusModeLabelOf((int) w);
    }

    private static String driveModeLabel(String raw) {
        long w = word(raw);
        if (w < 0 || w > 0xFFFF) return null;
        return driveModeLabelOf((int) w);
    }

    /**
     * 相机没返回候选（get-setting 超时/被拒）时的内置兜底档位：返回 {values[], labels[]}。
     * 只覆盖编码已确证的曝光相关项，保证实时取景里点参数永远能弹出可转的拨轮而不是键盘。
     */
    public static String[][] fallbackOptions(String type) {
        String t = norm(type);
        if (t.equals("iso") || t.equals("sensitivitydb")) return isoFallback();
        if (t.equals("exposure")) return evFallback();
        if (t.equals("whitebalance")) return tableOptions(WB_KEYS, WB_NAMES, false);
        if (t.equals("photostyle")) return tableOptions(PS_KEYS, PS_NAMES, false);
        if (t.equals("aspectratio")) return tableOptions(ASPECT_KEYS, ASPECT_NAMES, false);
        if (t.equals("lightmetering")) return tableOptions(METERING_KEYS, METERING_NAMES, false);
        if (t.equals("liveviewsize")) return tableOptions(LVQ_KEYS, LVQ_NAMES, true);
        if (t.equals("quality")) return tableOptions(QUALITY_KEYS, QUALITY_NAMES, false);
        if (t.equals("focusmode")) {
            return new String[][]{
                    {"0x0004", "0x0005", "0x0003"},
                    {"AFS 单次", "AFF 灵活", "AFC 连续"}};
        }
        if (t.equals("drivemode")) {
            return new String[][]{
                    {"0x0000", "0x0001", "0x0009", "0x0004", "0x0003"},
                    {"单张", "连拍", "预拍/连拍", "自拍定时", "包围曝光"}};
        }
        return null;
    }

    private static String[][] tableOptions(int[] keys, String[] names, boolean byteHex) {
        int n = Math.min(keys.length, names.length);
        String[] values = new String[n];
        String[] labels = new String[n];
        for (int i = 0; i < n; i++) {
            values[i] = byteHex
                    ? String.format(Locale.US, "0x%02x", keys[i])
                    : String.format(Locale.US, "0x%04x", keys[i]);
            labels[i] = names[i];
        }
        return new String[][]{values, labels};
    }

    private static String[][] evFallback() {
        int lo = -9, hi = 9;
        String[] values = new String[hi - lo + 1];
        String[] labels = new String[values.length];
        for (int i = lo; i <= hi; i++) {
            int k = i - lo;
            int w = i < 0 ? (0x8000 | (-i)) : i;
            values[k] = String.format(Locale.US, "0x%04x", w);
            labels[k] = formatEv(i);
        }
        return new String[][]{values, labels};
    }

    private static String[][] isoFallback() {
        long[] isos = {0xFFFFFFFFL, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800,
                1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800,
                16000, 20000, 25600, 32000, 40000, 51200, 64000, 80000, 102400, 128000,
                160000, 204800};
        String[] values = new String[isos.length];
        String[] labels = new String[isos.length];
        for (int i = 0; i < isos.length; i++) {
            long v = isos[i];
            if (v == 0xFFFFFFFFL) {
                values[i] = "0xffffffff";
                labels[i] = "AUTO";
            } else if (v == 50) {
                values[i] = "0x10000032";
                labels[i] = "50";
            } else if (v == 64) {
                values[i] = "0x10000040";
                labels[i] = "64";
            } else if (v == 80) {
                values[i] = "0x10000050";
                labels[i] = "80";
            } else if (v >= 64000) {
                // 高感光度候选带 0x20000000 标记（与相机返回的原样格式一致）
                values[i] = String.format(Locale.US, "0x%08x", 0x20000000L | v);
                labels[i] = String.valueOf(v);
            } else {
                values[i] = String.format(Locale.US, "0x%08x", v);
                labels[i] = String.valueOf(v);
            }
        }
        return new String[][]{values, labels};
    }
}
