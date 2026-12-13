import com.fish.lumixhub.Anamorphic;

/**
 * 反挤压换算的纯 Java 单测（不依赖 Android / JUnit）：javac + java 直接跑。
 *
 * 编译运行：
 *   javac -encoding UTF-8 -d build/anamorphic-test-classes \
 *       src/com/fish/lumixhub/Anamorphic.java tests/AnamorphicTest.java
 *   java -cp build/anamorphic-test-classes AnamorphicTest
 *
 * 覆盖：倍率钳制与 0.01 步进、关闭即 no-op、滑杆刻度往返、水平/垂直方向语义、
 * 长边上限、像素预算、超限判定、预设倍率与读数格式。
 */
public final class AnamorphicTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        clampBasics();
        clampStep();
        offIsNoop();
        sameFactorStep();
        sliderRoundTrip();
        horizontalTarget();
        verticalTarget();
        targetNoopAtOne();
        longEdgeLimit();
        pixelBudget();
        exceedsDetection();
        presetsAndLabels();
        formatting();

        System.out.println("AnamorphicTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    // ================= 用例 =================

    private static void clampBasics() {
        eq("钳制：低于下限落到 1.00", 1.00f, Anamorphic.clampFactor(0.5f));
        eq("钳制：高于上限落到 4.00", 4.00f, Anamorphic.clampFactor(9.9f));
        eq("钳制：负数落到 1.00", 1.00f, Anamorphic.clampFactor(-3f));
        eq("钳制：NaN 按关闭处理", 1.00f, Anamorphic.clampFactor(Float.NaN));
        eq("钳制：无穷按关闭处理", 1.00f, Anamorphic.clampFactor(Float.POSITIVE_INFINITY));
        eq("钳制：区间内的原样", 2.39f, Anamorphic.clampFactor(2.39f));
    }

    private static void clampStep() {
        eq("步进：2.394 对齐到 2.39", 2.39f, Anamorphic.clampFactor(2.394f));
        eq("步进：1.005 对齐到 1.00", 1.00f, Anamorphic.clampFactor(1.0049f));
        eq("步进：3.999 对齐到 4.00", 4.00f, Anamorphic.clampFactor(3.999f));
    }

    private static void offIsNoop() {
        true_("关闭：1.00 视为关闭", Anamorphic.isOff(1.00f));
        true_("关闭：0.50 视为关闭", Anamorphic.isOff(0.50f));
        true_("关闭：2.39 不是关闭", !Anamorphic.isOff(2.39f));
    }

    private static void sameFactorStep() {
        true_("同档：2.39 与 2.3901 同档", Anamorphic.sameFactor(2.39f, 2.3901f));
        true_("同档：1.00 与 1.01 不同档", !Anamorphic.sameFactor(1.00f, 1.01f));
    }

    private static void sliderRoundTrip() {
        eq("刻度：1.00 → 0", 0, Anamorphic.stepIndex(1.00f));
        eq("刻度：2.39 → 139", 139, Anamorphic.stepIndex(2.39f));
        eq("刻度：4.00 → 300", 300, Anamorphic.stepIndex(4.00f));
        eq("刻度：越界钳到 300", 300, Anamorphic.stepIndex(9f));
        eq("刻度：越界钳到 0", 0, Anamorphic.stepIndex(0.2f));
        eq("刻度数：301 档", 301, Anamorphic.stepCount());
        eq("刻度往返：139 → 2.39", 2.39f, Anamorphic.factorFromIndex(139));
        eq("刻度往返：0 → 1.00", 1.00f, Anamorphic.factorFromIndex(0));
        eq("刻度往返：300 → 4.00", 4.00f, Anamorphic.factorFromIndex(300));
        eq("刻度往返：越界钳住", 1.00f, Anamorphic.factorFromIndex(-5));
    }

    private static void horizontalTarget() {
        int[] t = Anamorphic.targetSize(1000, 500, 2.0f, false);
        eq("水平：宽按倍率拉宽", 2000, t[0]);
        eq("水平：高不变", 500, t[1]);
    }

    private static void verticalTarget() {
        int[] t = Anamorphic.targetSize(1000, 500, 2.0f, true);
        eq("垂直：宽不变", 1000, t[0]);
        eq("垂直：高按倍率拉高", 1000, t[1]);
    }

    private static void targetNoopAtOne() {
        int[] t = Anamorphic.targetSize(1000, 500, 1.0f, false);
        eq("关闭：尺寸不变", 1000, t[0]);
        eq("关闭：高不变", 500, t[1]);
        int[] v = Anamorphic.targetSize(1000, 500, 1.0f, true);
        eq("关闭（垂直）：尺寸不变", 1000, v[0]);
        eq("关闭（垂直）：高不变", 500, v[1]);
    }

    private static void longEdgeLimit() {
        // 1000×500 拉 4× → 4000×500，长边 4000 超过上限 2000 → 等比缩到 2000×250
        int[] t = Anamorphic.targetSize(1000, 500, 4.0f, false, 2000, 0);
        eq("长边上限：长边被压到上限", 2000, t[0]);
        eq("长边上限：等比缩放保住比例", 250, t[1]);
        // 没超限就不动
        int[] u = Anamorphic.targetSize(1000, 500, 1.5f, false, 2000, 0);
        eq("长边上限：没超限不动", 1500, u[0]);
    }

    private static void pixelBudget() {
        // 1000×1000 水平拉 4× → 4000×1000 = 400 万像素，预算 100 万 → 等比缩到 2000×500
        int[] t = Anamorphic.targetSize(1000, 1000, 4.0f, false, 0, 1000000);
        true_("像素预算：结果不超过预算", (long) t[0] * (long) t[1] <= 1000000L);
        eq("像素预算：等比缩放保住比例", 2000, t[0]);
        eq("像素预算：等比缩放保住比例", 500, t[1]);
        true_("像素预算：确实缩过", t[0] < 4000);
    }

    private static void exceedsDetection() {
        true_("超限：4× 拉宽 4096 宽的图", Anamorphic.exceedsLimit(4096, 3072, 4.0f, false));
        true_("超限：关闭不算超", !Anamorphic.exceedsLimit(4096, 3072, 1.0f, false));
        true_("超限：小图不超", !Anamorphic.exceedsLimit(800, 600, 2.0f, false));
        true_("超限：垂直方向同理", Anamorphic.exceedsLimit(3072, 4096, 4.0f, true));
    }

    private static void presetsAndLabels() {
        eq("预设个数", 7, Anamorphic.presetCount());
        eq("预设 1.33×", 1.33f, Anamorphic.presetAt(0));
        eq("预设 2.39×", 2.39f, Anamorphic.presetAt(4));
        eq("预设 3.0×", 3.0f, Anamorphic.presetAt(6));
        eq("预设越界返回 1.00", 1.00f, Anamorphic.presetAt(-1));
        eq("预设标签 0", "1.33×", Anamorphic.presetLabel(0));
        eq("预设标签 4", "2.39×", Anamorphic.presetLabel(4));
        eq("预设标签 6", "3.0×", Anamorphic.presetLabel(6));
    }

    private static void formatting() {
        eq("格式：2.39", "2.39", Anamorphic.format(2.39f));
        eq("格式：1.50", "1.50", Anamorphic.format(1.5f));
        eq("格式：4.00", "4.00", Anamorphic.format(4f));
    }

    // ================= 断言 =================

    private static void true_(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    private static void eq(String what, Object want, Object got) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what + "  want=" + want + " got=" + got); }
    }
}
