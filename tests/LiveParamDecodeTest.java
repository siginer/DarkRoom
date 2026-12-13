import com.fish.lumixhub.LiveParam;

/**
 * LiveParam 标签解码与 Q0 读数接入的纯 Java 单测（不依赖 Android / JUnit）。
 *
 * 编译运行（tests/org/json 是给 PC 用的最小 org.json 替身）：
 *   javac -encoding UTF-8 -d build/test-classes tests/org/json/*.java \
 *       src/com/fish/lumixhub/LumixCodes.java src/com/fish/lumixhub/LiveParam.java \
 *       tests/LiveParamDecodeTest.java
 *   java -cp build/test-classes LiveParamDecodeTest
 *
 * 覆盖：相机不给 subitem 时按类型解码、S1RM2 把值域挂在 Data[type] 下的形状、
 * 编码形态判不出来时整组不解、Q0 读数接入（认上候选 / 只摆读数 / 重读后仍在）。
 */
public final class LiveParamDecodeTest {

    private static int pass;
    private static int fail;

    private static final int ISO = 0, SHUTTER = 1, FOCAL = 2, EXPOSURE = 3, WB = 4, AFMODE = 6;

    public static void main(String[] args) {
        typedDomainDecode();
        cameraSubitemWins();
        unknownTypeStaysRaw();
        ambiguousDomainNotDecoded();
        q0LabelMatchesCandidate();
        q0LabelWithoutCandidate();
        q0LabelSurvivesReparse();
        q0LabelBeatsStaleCurrent();
        q0LabelWhenRowFailed();
        System.out.println("LiveParamDecodeTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    private static void typedDomainDecode() {
        LiveParam.Item wb = parse(WB,
                "{\"Header\":{\"ResponseCode\":200},\"Data\":{\"Result\":0,\"whitebalance\":["
              + "{\"item\":\"0x0002\"},{\"item\":\"0x8008\"},{\"item\":\"0x0004\"}]}}");
        true_("白平衡值域挂在 Data[type] 下也能解", wb.ok);
        eq("白平衡候选数", 3, wb.values.size());
        eq("白平衡标签 0", "自动", wb.labels.get(0));
        eq("白平衡标签 1", "阴天", wb.labels.get(1));
        eq("白平衡标签 2", "日光", wb.labels.get(2));
        eq("白平衡读数不露编码", "点开选择", wb.display());

        LiveParam.Item ss = parse(SHUTTER,
                "{\"Data\":{\"Result\":0,\"shtrspeed\":["
              + "{\"item\":\"0x00001F40\"},{\"item\":\"0x007A1200\"}]}}");
        eq("快门毫秒字 1/8", "1/8", ss.labels.get(0));
        eq("快门毫秒字 1/8000", "1/8000", ss.labels.get(1));

        LiveParam.Item apex = parse(SHUTTER,
                "{\"Data\":{\"shtrspeed\":[{\"item\":\"1784/256\"},{\"item\":\"3320/256\"}]}}");
        eq("快门 N/256 1/125", "1/125", apex.labels.get(0));
        eq("快门 N/256 1/8000", "1/8000", apex.labels.get(1));

        LiveParam.Item iso = parse(ISO,
                "{\"Data\":{\"iso\":[{\"item\":\"0x00000064\"},{\"item\":\"0xffffffff\"}]}}");
        eq("ISO 十六进制解成数值", "100", iso.labels.get(0));
        eq("ISO 哨兵解成 AUTO", "AUTO", iso.labels.get(1));

        LiveParam.Item ev = parse(EXPOSURE,
                "{\"Data\":{\"exposure\":[{\"item\":\"0x0000\"},{\"item\":\"0x8001\"},{\"item\":\"0x0002\"}]}}");
        eq("曝光补偿居中", "0.0", ev.labels.get(0));
        eq("曝光补偿负档", "-0.3", ev.labels.get(1));
        eq("曝光补偿正档", "+0.7", ev.labels.get(2));

        LiveParam.Item focal = parse(FOCAL,
                "{\"Data\":{\"focal\":[{\"item\":\"0x0300\"},{\"item\":\"0x0400\"}]}}");
        eq("光圈 Av×256 F2.8", "F2.8", focal.labels.get(0));
        eq("光圈 Av×256 F4", "F4", focal.labels.get(1));

        LiveParam.Item single = parse(WB, "{\"Data\":{\"whitebalance\":[{\"item\":\"0x8008\"}]}}");
        eq("单候选当前值保留原串", "0x8008", single.current);
        eq("单候选当前标签解出来", "阴天", single.currentLabel);
        eq("单候选读数", "阴天", single.display());
    }

    private static void cameraSubitemWins() {
        LiveParam.Item wb = parse(WB,
                "{\"Data\":{\"whitebalance\":["
              + "{\"item\":\"0x0002\",\"subitem\":[\"AWB\"]},"
              + "{\"item\":\"0x8008\",\"subitem\":[\"Cloudy\"]}]}}");
        eq("相机给了显示串就不覆盖", "AWB", wb.labels.get(0));
        eq("相机给了显示串就不覆盖 2", "Cloudy", wb.labels.get(1));
    }

    private static void unknownTypeStaysRaw() {
        LiveParam.Item af = parse(AFMODE, "{\"Data\":{\"afmode\":[{\"item\":\"0x0001\"}]}}");
        eq("没有标签表的类型不解", "0x0001", af.labels.get(0));
        eq("没有标签表时显示未识别", "未识别", af.display());
    }

    private static void ambiguousDomainNotDecoded() {
        LiveParam.Item ss = parse(SHUTTER, "{\"Data\":{\"shtrspeed\":[{\"item\":\"0x0064\"}]}}");
        eq("编码形态判不出时不给错读数", "未识别", ss.display());
        eq("判不出时标签留原串", "0x0064", ss.labels.get(0));
    }

    private static void q0LabelMatchesCandidate() {
        LiveParam.Item wb = parse(WB,
                "{\"Data\":{\"whitebalance\":[{\"item\":\"0x0002\"},{\"item\":\"0x8008\"}]}}");
        LiveParam.applyMetaLabel(wb, 0x8008, "阴天");
        eq("Q0 数值认上候选", "0x8008", wb.current);
        eq("Q0 读数", "阴天", wb.metaText);
        eq("Q0 读数摆到界面", "阴天", wb.display());
        true_("标记来自元数据", wb.fromMeta);
    }

    private static void q0LabelWithoutCandidate() {
        LiveParam.Item ss = parse(SHUTTER,
                "{\"Data\":{\"shtrspeed\":[{\"item\":\"0x00001F40\"},{\"item\":\"0x007A1200\"}]}}");
        LiveParam.applyMetaLabel(ss, Integer.MIN_VALUE, "1/125");
        eq("候选里没有对应项时不伪造当前值", "", ss.current);
        eq("读数照样摆出来", "1/125", ss.display());

        LiveParam.Item ss2 = parse(SHUTTER,
                "{\"Data\":{\"shtrspeed\":[{\"item\":\"0x00001F40\"},{\"item\":\"0x007A1200\"}]}}");
        LiveParam.applyMetaLabel(ss2, Integer.MIN_VALUE, "1/8");
        eq("按解码后的读数认候选", "0x00001F40", ss2.current);
        eq("认上后读数", "1/8", ss2.display());
    }

    private static void q0LabelSurvivesReparse() {
        LiveParam.Item ss = parse(SHUTTER, "{\"Data\":{\"shtrspeed\":[{\"item\":\"0x00001F40\"}]}}");
        LiveParam.applyMetaLabel(ss, Integer.MIN_VALUE, "1/125");
        LiveParam.parse(ss, "{\"Data\":{\"shtrspeed\":[{\"item\":\"0x00001F40\"}]}}");
        eq("重读响应后 Q0 读数还在", "1/125", ss.display());
    }

    private static void q0LabelBeatsStaleCurrent() {
        LiveParam.Item wb = parse(WB,
                "{\"Data\":{\"whitebalance\":[{\"item\":\"0x0002\"},{\"item\":\"0x0004\"}]}}");
        LiveParam.applyMetaLabel(wb, 0x0002, "自动");
        eq("先认自动", "0x0002", wb.current);
        LiveParam.applyMetaLabel(wb, 0x0004, "日光");
        eq("Q0 改口后当前值跟着改", "0x0004", wb.current);
        eq("Q0 改口后读数跟着改", "日光", wb.display());
    }

    private static void q0LabelWhenRowFailed() {
        LiveParam.Item wb = LiveParam.create(WB);
        LiveParam.parse(wb, "{\"Header\":{\"ResponseCode\":403},\"Data\":{}}");
        true_("这一行本身失败", !wb.ok);
        eq("失败行读数", "—", wb.display());
        LiveParam.applyMetaLabel(wb, Integer.MIN_VALUE, "阴天");
        eq("有 Q0 读数时不再说读不到", "阴天", wb.rowText());
    }

    // ---------------- 工具 ----------------

    private static LiveParam.Item parse(int row, String raw) {
        LiveParam.Item it = LiveParam.create(row);
        LiveParam.parse(it, raw);
        return it;
    }

    private static void eq(String name, String expect, String got) {
        if (expect == null ? got == null : expect.equals(got)) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "：期望 [" + expect + "]，实际 [" + got + "]"); }
    }

    private static void eq(String name, int expect, int got) {
        if (expect == got) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "：期望 " + expect + "，实际 " + got); }
    }

    private static void true_(String name, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name); }
    }
}
