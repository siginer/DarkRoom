import com.fish.lumixhub.LiveParam;

import java.util.ArrayList;
import java.util.List;

/**
 * LiveParam 纯 Java 单测（不依赖 Android / JUnit）：javac + java 直接跑。
 *
 * 编译运行（tests/org/json 是给 PC 用的最小 org.json 替身）：
 *   javac -encoding UTF-8 -d build/test-classes tests/org/json/*.java \
 *       src/com/fish/lumixhub/LiveParam.java tests/LiveParamTest.java
 *   java -cp build/test-classes LiveParamTest
 *
 * 覆盖：官方单元素形状、多元素候选、current 标记、Data 层显式 Value、业务错误码、
 * 缺字段、非法 JSON、空响应、Data 直接是 item/subitem、大小写不敏感、别名轮换、
 * Min/Max 数值范围、字符串数组、subitem 是字符串、单候选兜底、ValueList、数字 item、
 * 嵌套 subitem 对象、dump 文本、未加载态。
 */
public final class LiveParamTest {

    private static int pass;
    private static int fail;

    // 行下标，和 LiveParam.TITLES / KEYS 对应
    private static final int ISO = 0, FOCAL = 2, EXPOSURE = 3, WB = 4,
            FOCUSMODE = 5, AFMODE = 6, DRIVEMODE = 7, PHOTOSTYLE = 8;

    public static void main(String[] args) {
        officialSingleElement();
        multiElementNoMarker();
        markedCurrent();
        explicitValue();
        businessError();
        missingType();
        malformed();
        emptyResponse();
        dataIsSettingItself();
        caseInsensitive();
        aliasRotate();
        minMaxRange();
        stringArray();
        subitemIsString();
        singleOptionFallback();
        valueList();
        numericItem();
        nestedSubitem();
        dumpText();
        notLoadedYet();
        codeDetection();
        metaCurrent();
        System.out.println("LiveParamTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    private static void officialSingleElement() {
        LiveParam.Item it = parse(ISO,
                "{\"Header\":{\"ResponseCode\":200,\"messages\":\"\"},"
              + "\"Data\":{\"iso\":[{\"item\":\"0x0A\",\"subitem\":[\"ISO 100\",\"ISO 200\"]}]}}");
        true_("官方形状解析成功", it.ok);
        eq("官方形状当前值", "0x0A", it.current);
        eq("官方形状读数解成人读数", "10", it.display());
        true_("0x0A 判为编码", LiveParam.looksLikeCode("0x0A"));
        true_("官方形状候选含 item", it.values.contains("0x0A"));
        true_("官方形状候选含 subitem", it.values.contains("ISO 100") && it.values.contains("ISO 200"));
        eq("官方形状候选数", 3, it.values.size());
        true_("副标题带类型键", it.sub().startsWith("iso"));
    }

    private static void multiElementNoMarker() {
        LiveParam.Item it = parse(WB,
                "{\"Data\":{\"whitebalance\":["
              + "{\"item\":\"0x01\",\"subitem\":[\"AWB\"]},"
              + "{\"item\":\"0x02\",\"subitem\":[\"晴天\"]}]}}");
        true_("多元素解析成功", it.ok);
        eq("多元素候选数", 2, it.values.size());
        eq("多元素当前值为空", "", it.current);
        eq("多元素读数", "点开选择", it.display());
        eq("多元素标签 0", "AWB", it.labels.get(0));
        eq("多元素标签 1", "晴天", it.labels.get(1));
        eq("多元素值 0", "0x01", it.values.get(0));
    }

    private static void markedCurrent() {
        LiveParam.Item it = parse(FOCUSMODE,
                "{\"Data\":{\"focusmode\":[{\"item\":\"afs\"},{\"item\":\"afc\",\"current\":true}]}}");
        true_("带标记解析成功", it.ok);
        eq("带标记当前值", "afc", it.current);
        eq("带标记读数", "afc", it.display());
    }

    private static void explicitValue() {
        LiveParam.Item it = parse(ISO,
                "{\"Data\":{\"Value\":\"200\",\"iso\":[{\"item\":\"100\"},{\"item\":\"200\"}]}}");
        true_("显式 Value 解析成功", it.ok);
        eq("显式 Value 当前值", "200", it.current);
        eq("显式 Value 读数", "200", it.display());
        eq("显式 Value 候选数", 2, it.values.size());
    }

    private static void businessError() {
        LiveParam.Item it = parse(ISO,
                "{\"Header\":{\"ResponseCode\":403,\"Messages\":\"err_critical\"},\"Data\":{}}");
        true_("业务错误不算成功", !it.ok);
        true_("业务错误带状态码", it.error.contains("403"));
        true_("业务错误带消息", it.error.contains("err_critical"));
        eq("业务错误读数", "—", it.display());
        true_("业务错误副标题带原因", it.sub().contains("403"));
    }

    private static void missingType() {
        LiveParam.Item it = parse(ISO, "{\"Data\":{\"foo\":1}}");
        true_("缺字段不算成功", !it.ok);
        true_("缺字段报错提到类型键", it.error.contains("iso"));
    }

    private static void malformed() {
        LiveParam.Item it = parse(ISO, "{not json");
        true_("非法 JSON 不算成功", !it.ok);
        true_("非法 JSON 报错是解析失败", it.error.startsWith("解析失败"));

        LiveParam.Item it2 = parse(ISO, "[1,2,3]");
        true_("顶层不是对象时失败", !it2.ok);
    }

    private static void emptyResponse() {
        LiveParam.Item it = parse(ISO, null);
        true_("null 响应失败", !it.ok);
        eq("null 响应原因", "相机没有返回内容", it.error);

        LiveParam.Item it2 = parse(ISO, "   ");
        true_("空白响应失败", !it2.ok);
        eq("空白响应原因", "相机没有返回内容", it2.error);
    }

    private static void dataIsSettingItself() {
        LiveParam.Item it = parse(ISO,
                "{\"Data\":{\"item\":\"100\",\"subitem\":[\"100\",\"200\"]}}");
        true_("Data 即设置解析成功", it.ok);
        eq("Data 即设置当前值", "100", it.current);
        eq("Data 即设置候选数", 2, it.values.size());
    }

    private static void caseInsensitive() {
        LiveParam.Item it = parse(ISO, "{\"data\":{\"ISO\":[{\"item\":\"100\"}]}}");
        true_("大小写不敏感解析成功", it.ok);
        eq("大小写不敏感当前值", "100", it.current);
    }

    private static void aliasRotate() {
        // 官方 ResCameraSetting$Data 里光圈只有 focal 一个键，没有别名可轮换
        LiveParam.Item it = LiveParam.create(FOCAL);
        eq("光圈主键", "focal", LiveParam.keyOf(it));
        true_("光圈没有别名", !LiveParam.rotateKey(it));
        eq("无别名时键不变", "focal", LiveParam.keyOf(it));
        eq("行标题", "光圈", it.title);

        // ISO：官方别名是驼峰的 sensitivityDb（旧的 sensitivity_db 会被相机 400 拒掉）
        LiveParam.Item iso = LiveParam.create(ISO);
        eq("ISO 主键", "iso", LiveParam.keyOf(iso));
        true_("ISO 有别名", LiveParam.rotateKey(iso));
        eq("ISO 别名", "sensitivityDb", LiveParam.keyOf(iso));
        true_("ISO 别名用完", !LiveParam.rotateKey(iso));

        // 快门：官方是 shtrspeed / shtrspeedAngle / shtrspeedSyncro
        LiveParam.Item ss = LiveParam.create(1);
        eq("快门主键", "shtrspeed", LiveParam.keyOf(ss));
        true_("快门别名 1", LiveParam.rotateKey(ss));
        eq("快门别名 1 键名", "shtrspeedAngle", LiveParam.keyOf(ss));
        true_("快门别名 2", LiveParam.rotateKey(ss));
        eq("快门别名 2 键名", "shtrspeedSyncro", LiveParam.keyOf(ss));
        true_("快门别名用完", !LiveParam.rotateKey(ss));

        // 只有主键的行不能轮换
        LiveParam.Item one = LiveParam.create(AFMODE);
        true_("单键行不能轮换", !LiveParam.rotateKey(one));
    }

    private static void minMaxRange() {
        LiveParam.Item it = parse(EXPOSURE,
                "{\"Data\":{\"exposure\":{\"MinValue\":-3,\"MaxValue\":3}}}");
        true_("范围解析成功", it.ok);
        eq("范围候选数", 7, it.values.size());
        eq("范围首项", "-3", it.values.get(0));
        eq("范围末项", "3", it.values.get(6));
    }

    private static void stringArray() {
        LiveParam.Item it = parse(DRIVEMODE,
                "{\"Data\":{\"drivemode\":[\"single\",\"burst\",\"timer\"]}}");
        true_("字符串数组解析成功", it.ok);
        eq("字符串数组候选数", 3, it.values.size());
        eq("字符串数组末项", "timer", it.values.get(2));
    }

    private static void subitemIsString() {
        LiveParam.Item it = parse(DRIVEMODE,
                "{\"Data\":{\"drivemode\":[{\"item\":\"0x01\",\"subitem\":\"单张\"}]}}");
        true_("subitem 是字符串解析成功", it.ok);
        eq("subitem 是字符串当前值", "0x01", it.current);
        true_("subitem 是字符串进候选", it.values.contains("单张"));
    }

    private static void singleOptionFallback() {
        LiveParam.Item it = parse(AFMODE, "{\"Data\":{\"afmode\":[{\"item\":\"afs\"}]}}");
        true_("单候选解析成功", it.ok);
        eq("单候选兜底成当前值", "afs", it.current);
    }

    private static void valueList() {
        LiveParam.Item it = parse(PHOTOSTYLE,
                "{\"Data\":{\"photostyle\":{\"Value\":\"0x01\",\"ValueList\":[\"0x01\",\"0x02\"]}}}");
        true_("ValueList 解析成功", it.ok);
        eq("ValueList 当前值", "0x01", it.current);
        eq("ValueList 候选数", 2, it.values.size());
    }

    private static void numericItem() {
        LiveParam.Item it = parse(ISO, "{\"Data\":{\"iso\":[{\"item\":100},{\"item\":200}]}}");
        true_("数字 item 解析成功", it.ok);
        eq("数字 item 不带小数点", "100", it.values.get(0));
        eq("数字 item 第二项", "200", it.values.get(1));
    }

    private static void nestedSubitem() {
        LiveParam.Item it = parse(ISO,
                "{\"Data\":{\"iso\":[{\"item\":\"100\",\"subitem\":[{\"name\":\"ISO 100\"}]}]}}");
        true_("嵌套 subitem 解析成功", it.ok);
        eq("嵌套 subitem 当前值", "100", it.current);
        true_("嵌套 subitem 进候选", it.values.contains("ISO 100"));
    }

    private static void dumpText() {
        List<LiveParam.Item> items = new ArrayList<LiveParam.Item>();
        items.add(parse(ISO, "{\"Data\":{\"iso\":[{\"item\":\"100\"}]}}"));
        items.add(parse(WB, "{\"Data\":{\"foo\":1}}"));
        String d = LiveParam.dump(items);
        true_("dump 含标题行", d.contains("【ISO / iso】"));
        true_("dump 含当前值", d.contains("当前：100"));
        true_("dump 含原始响应", d.contains("\"item\":\"100\""));
        true_("dump 含失败原因", d.contains("失败："));
        eq("空列表 dump 为空串", "", LiveParam.dump(null));
    }

    private static void notLoadedYet() {
        LiveParam.Item it = LiveParam.create(ISO);
        eq("未加载读数", "读取中…", it.display());
        eq("未加载副标题", "iso", it.sub());
        true_("未加载没有候选", !it.hasOptions());
    }

    private static void codeDetection() {
        true_("X0000 是编码", LiveParam.looksLikeCode("X0000"));
        true_("AB123 是编码", LiveParam.looksLikeCode("AB123"));
        true_("0x1F 是编码", LiveParam.looksLikeCode("0x1F"));
        true_("编码两端空格也认", LiveParam.looksLikeCode("  X0000  "));
        true_("ISO 100 不是编码", !LiveParam.looksLikeCode("ISO 100"));
        true_("1/125 不是编码", !LiveParam.looksLikeCode("1/125"));
        true_("f/2.8 不是编码", !LiveParam.looksLikeCode("f/2.8"));
        true_("5600K 不是编码", !LiveParam.looksLikeCode("5600K"));
        true_("纯数字不是编码", !LiveParam.looksLikeCode("102400"));
        true_("英文单词不是编码", !LiveParam.looksLikeCode("afc"));
        true_("中文不是编码", !LiveParam.looksLikeCode("晴天"));
        true_("空串不是编码", !LiveParam.looksLikeCode(""));
        true_("null 不是编码", !LiveParam.looksLikeCode(null));
        true_("超长串不判编码", !LiveParam.looksLikeCode("X0000X0000X0000"));
    }

    private static void metaCurrent() {
        LiveParam.Item it = parse(FOCAL,
                "{\"Data\":{\"focal\":[{\"item\":\"160\"},{\"item\":\"280\"}]}}");
        eq("元数据前当前值为空", "", it.current);
        true_("认上候选", LiveParam.applyMeta(it, 160));
        eq("认上后当前值", "160", it.current);
        true_("标记来自元数据", it.fromMeta);
        eq("元数据原始值", 160, it.metaValue);
        true_("认不上不改", !LiveParam.applyMeta(it, 999));
        eq("认不上时当前值保持", "160", it.current);

        // 十六进制候选也能认，且当前值保留相机给的原串
        LiveParam.Item wb = parse(WB, "{\"Data\":{\"whitebalance\":[{\"item\":\"0x0002\"}]}}");
        true_("十六进制候选认上", LiveParam.applyMeta(wb, 2));
        eq("十六进制当前值保留原串", "0x0002", wb.current);

        // 重读响应后，元数据认出来的值要留着（响应里本来就没有当前值）
        LiveParam.parse(it, "{\"Data\":{\"focal\":[{\"item\":\"160\"},{\"item\":\"280\"}]}}");
        eq("重读后当前值仍在", "160", it.current);
        true_("重读后仍标记元数据", it.fromMeta);

        // 候选里已经没有它了 → 认不上，读数必须清掉，不能摆着旧值
        LiveParam.parse(it, "{\"Data\":{\"focal\":[{\"item\":\"280\"}]}}");
        eq("候选里没它了就清掉", "", it.current);
        true_("清掉后不再标记元数据", !it.fromMeta);

        // 没有候选时一律不认
        LiveParam.Item empty = parse(FOCAL, "{\"Data\":{\"focal\":[]}}");
        true_("空候选不认", !LiveParam.applyMeta(empty, 160));

        eq("numOf 十进制", 160, LiveParam.numOf("160"));
        eq("numOf 十六进制", 160, LiveParam.numOf("0xA0"));
        eq("numOf 大写十六进制", 2, LiveParam.numOf("0X02"));
        eq("numOf 解析不了", Integer.MIN_VALUE, LiveParam.numOf("abc"));
        eq("numOf null", Integer.MIN_VALUE, LiveParam.numOf(null));
        eq("numOf 空串", Integer.MIN_VALUE, LiveParam.numOf("  "));
    }

    // ---------------- 工具 ----------------

    private static LiveParam.Item parse(int row, String raw) {
        LiveParam.Item it = LiveParam.create(row);
        LiveParam.parse(it, raw);
        return it;
    }

    private static void eq(String name, String expect, String got) {
        if (expect.equals(got)) { pass++; System.out.println("  ok   " + name); }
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
