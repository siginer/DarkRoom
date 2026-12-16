import com.fish.lumixhub.LumixCodes;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * LumixCodes 纯 Java 单测（不依赖 Android / JUnit）。
 *
 * 编译运行：
 *   javac -encoding UTF-8 -d build/test-classes src/com/fish/lumixhub/LumixCodes.java tests/LumixCodesTest.java
 *   java -cp build/test-classes LumixCodesTest
 *
 * 覆盖：原始值解析、快门两种编码、光圈、曝光补偿、ISO、各类型查表、
 * 以及「编码形态有歧义时整组不解」这条保守规矩。
 */
public final class LumixCodesTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        rawParsing();
        shutterFormat();
        shutterWord();
        apertureFormat();
        evAndIso();
        tables();
        dispatch();
        shutterDomain();
        apertureDomain();
        System.out.println("LumixCodesTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    private static void rawParsing() {
        eq("hexWord 补 4 位", "0x0004", LumixCodes.hexWord(4));
        eq("hexWord 保留高位", "0x8008", LumixCodes.hexWord(0x8008));
        true_("0x8008 是十六进制字", LumixCodes.isHexWord("0x8008"));
        true_("0X 大写也认", LumixCodes.isHexWord("0X1F"));
        true_("纯数字不是十六进制字", !LumixCodes.isHexWord("8008"));
        true_("显示串不是十六进制字", !LumixCodes.isHexWord("1/125"));
        true_("null 不是十六进制字", !LumixCodes.isHexWord(null));
        eq("word 十六进制", 32776L, LumixCodes.word("0x8008"));
        eq("word 十六进制长字", 8000L, LumixCodes.word("0x00001F40"));
        eq("word 十进制", 100L, LumixCodes.word("100"));
        eq("word 无符号 32 位", 4294967295L, LumixCodes.word("0xffffffff"));
        eq("word 解析不了", -1L, LumixCodes.word("abc"));
        eq("word null", -1L, LumixCodes.word(null));
        eq("word 负数不认", -1L, LumixCodes.word("-3"));
        eq("word 超长十六进制不认", -1L, LumixCodes.word("0x123456789"));

        eq("N/256 分子", 1784, LumixCodes.shutterNumerator("1784/256"));
        eq("N/256 负分子", -1254, LumixCodes.shutterNumerator("-1254/256"));
        eq("N/256 十六位补码回负", -1254, LumixCodes.shutterNumerator("64282/256"));
        eq("显示串 1/125 不是 N/256", Integer.MIN_VALUE, LumixCodes.shutterNumerator("1/125"));
        eq("无斜杠不是 N/256", Integer.MIN_VALUE, LumixCodes.shutterNumerator("0x06F8"));
        eq("null 不是 N/256", Integer.MIN_VALUE, LumixCodes.shutterNumerator(null));

        true_("同读数忽略空白", LumixCodes.sameLabel(" 1/125 ", "1/125"));
        true_("同读数忽略大小写", LumixCodes.sameLabel("F2.8", "f2.8"));
        true_("不同读数不等", !LumixCodes.sameLabel("F2.8", "F4"));
        true_("null 不等", !LumixCodes.sameLabel(null, "x"));
    }

    private static void shutterFormat() {
        eq("Tv 0 → 1 秒", "1" + '"', LumixCodes.formatShutter(0));
        eq("Tv 256 → 0.5 秒", "0.5" + '"', LumixCodes.formatShutter(256));
        eq("Tv 512 → 1/4", "1/4", LumixCodes.formatShutter(512));
        eq("Tv 1784 → 1/125", "1/125", LumixCodes.formatShutter(1784));
        eq("Tv 3320 → 1/8000", "1/8000", LumixCodes.formatShutter(3320));
        eq("Tv -256 → 2 秒", "2" + '"', LumixCodes.formatShutter(-256));
        eq("Tv -1280 → 32 秒", "32" + '"', LumixCodes.formatShutter(-1280));
    }

    private static void shutterWord() {
        eq("抓包核过 0x00001F40", "1/8", LumixCodes.formatShutterWord(0x00001F40L));
        eq("抓包核过 0x007A1200", "1/8000", LumixCodes.formatShutterWord(0x007A1200L));
        eq("秒档 0x800009C4", "2.5" + '"', LumixCodes.formatShutterWord(0x800009C4L));
        eq("分数档 0x00000640", "1/1.6", LumixCodes.formatShutterWord(0x00000640L));
        eq("秒档 0x80000640", "1.6" + '"', LumixCodes.formatShutterWord(0x80000640L));
        eq("B 门", "B", LumixCodes.formatShutterWord(0xFFFFFFFFL));
        eq("自动（读）", "自动", LumixCodes.formatShutterWord(0x0FFFFFFFL));
        eq("自动（写）", "自动", LumixCodes.formatShutterWord(0x0FFFFFFEL));
        eq("0 不可读", "--", LumixCodes.formatShutterWord(0));
    }

    private static void apertureFormat() {
        eq("Av 768 → F2.8", "F2.8", LumixCodes.formatAperture(768));
        eq("Av 1024 → F4", "F4", LumixCodes.formatAperture(1024));
        eq("Av 1536 → F8", "F8", LumixCodes.formatAperture(1536));
        eq("Av 248 → F1.4", "F1.4", LumixCodes.formatAperture(248));
        eq("负值不可读", "--", LumixCodes.formatAperture(-1));
        true_("标准档认得出", LumixCodes.apertureIndexOf(768) >= 0);
        true_("离谱值认不出", LumixCodes.apertureIndexOf(8192) < 0);
    }

    private static void evAndIso() {
        eq("0 档", "0.0", LumixCodes.formatEv(0));
        eq("+1/3", "+0.3", LumixCodes.formatEv(1));
        eq("-2/3", "-0.7", LumixCodes.formatEv(-2));
        eq("+1 档", "+1.0", LumixCodes.formatEv(3));
        eq("-3 档", "-3.0", LumixCodes.formatEv(-9));
        eq("0xffff 视作 0", 0, LumixCodes.evThirdsOf(0xffff));
        eq("bit15 为负", -1, LumixCodes.evThirdsOf(0x8001));
        eq("正档", 2, LumixCodes.evThirdsOf(0x0002));
        eq("0 就是 0", 0, LumixCodes.evThirdsOf(0));

        eq("ISO AUTO", "AUTO", LumixCodes.isoLabelOf(0xFFFFFFFFL));
        eq("ISO 数值", "100", LumixCodes.isoLabelOf(100));
        eq("ISO 0 不可读", "--", LumixCodes.isoLabelOf(0));
        eq("ISO 扩展低感 50（S9 带标记）", "50", LumixCodes.isoLabelOf(0x10000032L));
        eq("ISO 扩展低感 64（S9 带标记）", "64", LumixCodes.isoLabelOf(0x10000040L));
        eq("ISO 扩展低感 80（S9 带标记）", "80", LumixCodes.isoLabelOf(0x10000050L));
        eq("ISO 带标记取低 16 位", "976", LumixCodes.isoLabelOf(0xA00003D0L));
        eq("ISO 高感标记 0x20019000 = 102400", "102400", LumixCodes.isoLabelOf(0x20019000L));
        eq("ISO 高感标记 0x20013880 = 80000", "80000", LumixCodes.isoLabelOf(0x20013880L));
        eq("ISO 高感候选解码", "204800", LumixCodes.label("iso", "0x20032000", null));
    }

    private static void tables() {
        eq("白平衡 0x8008", "阴天", LumixCodes.wbLabelOf(0x8008));
        eq("白平衡 0x0004", "日光", LumixCodes.wbLabelOf(0x0004));
        eq("白平衡 0x0002", "自动", LumixCodes.wbLabelOf(0x0002));
        eq("白平衡 0x8014", "自动·冷", LumixCodes.wbLabelOf(0x8014));
        eq("白平衡未知码不解", null, LumixCodes.wbLabelOf(0x1234));

        eq("照片风格 0x0000", "标准", LumixCodes.photoStyleLabelOf(0x0000));
        eq("照片风格 0x0037", "L.经典金", LumixCodes.photoStyleLabelOf(0x0037));
        eq("照片风格自定义 1", "MY PHOTO STYLE 1", LumixCodes.photoStyleLabelOf(0x0013));
        eq("照片风格自定义 10", "MY PHOTO STYLE 10", LumixCodes.photoStyleLabelOf(0x001c));
        eq("照片风格未知码不解", null, LumixCodes.photoStyleLabelOf(0x0099));

        eq("画幅 1", "4:3", LumixCodes.aspectLabelOf(1));
        eq("画幅 0x0b", "2:1", LumixCodes.aspectLabelOf(0x0b));
        eq("画幅未知不解", null, LumixCodes.aspectLabelOf(0x99));
        eq("测光 0", "点", LumixCodes.meteringLabelOf(0));
        eq("测光 3", "高光", LumixCodes.meteringLabelOf(3));
        eq("取景尺寸 0", "流畅", LumixCodes.lvQualityLabelOf(0));
        eq("取景尺寸 2", "精细", LumixCodes.lvQualityLabelOf(2));
        eq("取景尺寸未知不解", null, LumixCodes.lvQualityLabelOf(9));
        eq("模式 3", "M", LumixCodes.modeLabelOf(3));
        eq("模式 0xc", "S&Q", LumixCodes.modeLabelOf(0x0c));
        eq("画质 4", "RAW+FINE", LumixCodes.qualityLabelOf(4));
        eq("存储格式 2", "RAW", LumixCodes.pictureFormatLabelOf(2));
    }

    private static void dispatch() {
        eq("白平衡分发", "阴天", LumixCodes.label("whitebalance", "0x8008", null));
        eq("白平衡大小写不敏感", "阴天", LumixCodes.label("WhiteBalance", "0x8008", null));
        eq("ISO AUTO", "AUTO", LumixCodes.label("iso", "0xffffffff", null));
        eq("ISO 十六进制", "100", LumixCodes.label("iso", "0x00000064", null));
        eq("ISO 扩展低感候选 50", "50", LumixCodes.label("iso", "0x10000032", null));
        eq("ISO 扩展低感候选 80", "80", LumixCodes.label("iso", "0x10000050", null));
        eq("曝光补偿负档", "-0.3", LumixCodes.label("exposure", "0x8001", null));
        eq("曝光补偿正档", "+0.7", LumixCodes.label("exposure", "0x0002", null));
        eq("曝光补偿居中", "0.0", LumixCodes.label("exposure", "0x0000", null));
        eq("曝光补偿 0xffff", "0.0", LumixCodes.label("exposure", "0xffff", null));
        eq("曝光补偿十进制不解", null, LumixCodes.label("exposure", "3", null));
        eq("照片风格分发", "生动", LumixCodes.label("photostyle", "0x0001", null));
        eq("画幅分发", "16:9", LumixCodes.label("aspectratio", "0x0003", null));
        eq("测光分发", "中央", LumixCodes.label("lightmetering", "0x0002", null));
        eq("取景尺寸分发", "精细", LumixCodes.label("liveviewsize", "0x02", null));
        eq("没有标签表的类型不解", null, LumixCodes.label("afmode", "0x0001", null));
        eq("驱动模式未知码不解", null, LumixCodes.label("drivemode", "0x00ff", null));
        eq("对焦模式未知码不解", null, LumixCodes.label("focusmode", "0x00ff", null));
        eq("对焦模式 AFS", "AFS 单次", LumixCodes.label("focusmode", "0x0004", null));
        eq("对焦模式 AFF", "AFF 灵活", LumixCodes.label("focusmode", "0x0005", null));
        eq("对焦模式 AFC", "AFC 连续", LumixCodes.label("focusmode", "0x0003", null));
        eq("驱动模式包围曝光", "包围曝光", LumixCodes.label("drivemode", "0x0003", null));
        eq("类型键为 null 不解", null, LumixCodes.label(null, "0x01", null));
        eq("值为 null 不解", null, LumixCodes.label("iso", null, null));
        eq("快门角度不解", null, LumixCodes.label("shtrspeedAngle", "0x044C", null));
    }

    private static void shutterDomain() {
        List<String> wordDomain = list("0x00001F40", "0x007A1200", "0x00000640");
        true_("毫秒字整组可解", LumixCodes.decodable("shtrspeed", wordDomain));
        eq("毫秒字 1/8", "1/8", LumixCodes.label("shtrspeed", "0x00001F40", wordDomain));
        eq("毫秒字 1/8000", "1/8000", LumixCodes.label("shtrspeed", "0x007A1200", wordDomain));

        List<String> apexDomain = list("0x06F8", "0x0CF8", "0x0000");
        true_("APEX 整组可解", LumixCodes.decodable("shtrspeed", apexDomain));
        eq("APEX 1/125", "1/125", LumixCodes.label("shtrspeed", "0x06F8", apexDomain));
        eq("APEX 1/8000", "1/8000", LumixCodes.label("shtrspeed", "0x0CF8", apexDomain));
        eq("APEX 1 秒", "1" + '"', LumixCodes.label("shtrspeed", "0x0000", apexDomain));

        List<String> apexText = list("1784/256", "3320/256");
        true_("N/256 整组可解", LumixCodes.decodable("shtrspeed", apexText));
        eq("N/256 1/125", "1/125", LumixCodes.label("shtrspeed", "1784/256", apexText));

        List<String> ambiguous = list("0x0064");
        true_("单档慢门判不出编码就不解", !LumixCodes.decodable("shtrspeed", ambiguous));
        eq("判不出时返回 null", null, LumixCodes.label("shtrspeed", "0x0064", ambiguous));

        eq("无候选时单值快门敢解", "1/8000", LumixCodes.label("shtrspeed", "0x0CF8", null));
        eq("无候选时单值慢门不猜", null, LumixCodes.label("shtrspeed", "0x0000", null));
        eq("无候选时 32 位字按毫秒解", "1/8", LumixCodes.label("shtrspeed", "0x00001F40", null));
        eq("哨兵 B 门", "B", LumixCodes.label("shtrspeed", "0xFFFFFFFF", null));
        eq("哨兵自动", "自动", LumixCodes.label("shtrspeed", "0x0FFFFFFF", null));
        eq("同步速度同口径", "1/8", LumixCodes.label("shtrspeedSyncro", "0x00001F40", wordDomain));
    }

    private static void apertureDomain() {
        List<String> apexDomain = list("0x0300", "0x0400");
        true_("Av×256 整组可解", LumixCodes.decodable("focal", apexDomain));
        eq("Av×256 F2.8", "F2.8", LumixCodes.label("focal", "0x0300", apexDomain));
        eq("Av×256 F4", "F4", LumixCodes.label("focal", "0x0400", apexDomain));

        List<String> tenths = list("28", "40");
        true_("f 值 ×10 整组可解", LumixCodes.decodable("focal", tenths));
        eq("f 值 ×10 F2.8", "F2.8", LumixCodes.label("focal", "28", tenths));
        eq("f 值 ×10 F4", "F4", LumixCodes.label("focal", "40", tenths));

        List<String> garbage = list("0x0001", "0x0002");
        true_("解不出标准光圈就不解", !LumixCodes.decodable("focal", garbage));
        eq("判不出时返回 null", null, LumixCodes.label("focal", "0x0001", garbage));

        eq("无候选时单值靠吸附闸", "F2.8", LumixCodes.label("focal", "0x0300", null));
        eq("无候选时离谱值不猜", null, LumixCodes.label("focal", "0x2000", null));
        eq("无候选时 Av 极小值就是 F1", "F1", LumixCodes.label("focal", "0x0001", null));
        eq("光圈十进制 F16", "F16", LumixCodes.label("focal", "160", null));
        eq("十进制越界不解", null, LumixCodes.label("focal", "1500", null));
        eq("十进制 f 值可解", "F2.8", LumixCodes.label("focal", "28", null));
    }

    // ---------------- 工具 ----------------

    private static List<String> list(String... items) {
        return new ArrayList<String>(Arrays.asList(items));
    }

    private static void eq(String name, String expect, String got) {
        if (expect == null ? got == null : expect.equals(got)) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "：期望 [" + expect + "]，实际 [" + got + "]"); }
    }

    private static void eq(String name, long expect, long got) {
        if (expect == got) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "：期望 " + expect + "，实际 " + got); }
    }

    private static void true_(String name, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name); }
    }
}
