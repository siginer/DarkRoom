import com.fish.lumixhub.LumixMeta;

/**
 * LumixMeta 纯 Java 单测（不依赖 Android / JUnit）。
 *
 * 编译运行：
 *   javac -encoding UTF-8 -d build/test-classes src/com/fish/lumixhub/LumixMeta.java tests/LumixMetaTest.java
 *   java -cp build/test-classes LumixMetaTest
 */
public final class LumixMetaTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        readers();
        tripleAndPlausible();
        System.out.println("LumixMetaTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    private static void readers() {
        byte[] b = new byte[128];
        b[56] = 0x00;
        b[57] = (byte) 0xA0;
        eq("u16 大端", 160, LumixMeta.u16(b, 56));
        b[84] = (byte) 0x8F;
        eq("u8 曝光字节", 0x8F, LumixMeta.u8(b, 84));
        true_("越界返回 -1", LumixMeta.u16(b, 127) == -1);
        true_("null 安全", LumixMeta.u16(null, 0) == -1);
        true_("has 边界内", LumixMeta.has(b, 118, 1));
        true_("has 越界", !LumixMeta.has(b, 128, 1));
        true_("has 负偏移", !LumixMeta.has(b, -1, 1));
        true_("头部长度常量", LumixMeta.HEADER_LEN == 119);
    }

    private static void tripleAndPlausible() {
        byte[] b = new byte[128];
        b[48] = 0x03; b[49] = (byte) 0x20;   // max = 800
        b[52] = 0x00; b[53] = 0x64;          // min = 100
        b[56] = 0x00; b[57] = (byte) 0xA0;   // cur = 160
        int[] t = LumixMeta.triple(b, 48, 52, 56);
        eq("三元组长度", 3, t.length);
        eq("三元组 max", 800, t[0]);
        eq("三元组 min", 100, t[1]);
        eq("三元组 cur", 160, t[2]);
        true_("正常区间自洽", LumixMeta.plausible(800, 100, 160));
        true_("cur 超出 max 不自洽", !LumixMeta.plausible(100, 160, 800));
        true_("min 大于 cur 不自洽", !LumixMeta.plausible(800, 500, 160));
        true_("读到 -1 不自洽", !LumixMeta.plausible(-1, 0, 1));
        true_("字节不够返回 null", LumixMeta.triple(new byte[57], 48, 52, 56) == null);
        true_("null 包返回 null", LumixMeta.triple(null, 48, 52, 56) == null);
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
