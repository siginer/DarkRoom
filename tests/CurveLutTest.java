import com.fish.lumixhub.CurveLut;

/**
 * CurveLut 纯 Java 单测（不依赖 Android / JUnit）：javac + java 直接跑。
 *
 * 编译运行：
 *   javac -encoding UTF-8 -source 8 -target 8 -d build/curvelut-test-classes \
 *       src/com/fish/lumixhub/CurveLut.java tests/CurveLutTest.java
 *   java -cp build/curvelut-test-classes CurveLutTest
 *
 * 覆盖：恒等曲线输出严格恒等（旧实现这里不恒等）、端点、非均匀控制点、严格穿过控制点、
 * 单调性、不过冲、越界夹取、控制点重合、控制点乱序、退化输入、eval 与 build 一致、
 * 黑场 / 白场端点、isIdentity 判定。
 */
public final class CurveLutTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        identityIsExact();
        endpoints();
        nonUniformPoints();
        monotonic();
        noOvershoot();
        clampsOutOfRange();
        duplicatePoints();
        unorderedPoints();
        degenerateInput();
        evalMatchesBuild();
        blackWhitePoints();
        isIdentityHelper();
        normalizeHelper();
        System.out.println("CurveLutTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    // ---------------- 1. 恒等曲线 ----------------

    private static void identityIsExact() {
        int[] lut = CurveLut.build(CurveLut.identityPoints());
        int bad = -1;
        for (int i = 0; i < 256; i++) {
            if (lut[i] != i) { bad = i; break; }
        }
        eq("恒等曲线输出严格恒等 LUT（首个不一致下标）", -1, bad);
        // 旧实现用 smoothstep 插值：直线上不再是直线，1/8 处会算成 20 而不是 32
        eq("恒等曲线 1/8 处", 32, lut[32]);
        eq("恒等曲线 1/2 处", 128, lut[128]);
        eq("恒等曲线 3/4 处", 191, lut[191]);
        // 只有两个端点也必须严格恒等
        int[] two = CurveLut.build(new float[]{0f, 0f, 1f, 1f});
        true_("两个端点的直线也是恒等", CurveLut.isIdentity(two));
    }

    // ---------------- 2. 端点 ----------------

    private static void endpoints() {
        int[] lut = CurveLut.build(new float[]{0f, 0f, 0.5f, 0.5f, 1f, 1f});
        eq("起点输出", 0, lut[0]);
        eq("终点输出", 255, lut[255]);
        // 端点 y 可以动（黑场 / 白场），x 不动
        int[] lifted = CurveLut.build(new float[]{0f, 0.25f, 1f, 1f});
        eq("黑场抬到 0.25 的起点", 64, lifted[0]);
        eq("黑场抬起的终点仍为白", 255, lifted[255]);
    }

    // ---------------- 3. 非均匀控制点 ----------------

    private static void nonUniformPoints() {
        float[] pts = new float[]{0f, 0f, 0.2f, 0.35f, 0.65f, 0.8f, 1f, 1f};
        true_("严格穿过 (0.2,0.35)", near(CurveLut.eval(pts, 0.2f), 0.35f));
        true_("严格穿过 (0.65,0.8)", near(CurveLut.eval(pts, 0.65f), 0.8f));
        true_("严格穿过两个端点", near(CurveLut.eval(pts, 0f), 0f) && near(CurveLut.eval(pts, 1f), 1f));
        int[] lut = CurveLut.build(pts);
        // x=64/255=0.251 落在 (0.2,0.35)-(0.65,0.8) 段内，Hermite 实算 ≈0.4171 → 106
        eq("非均匀控制点的 1/4 附近输出", 106, lut[64]);
    }

    // ---------------- 4. 单调性 ----------------

    private static void monotonic() {
        float[] pts = new float[]{0f, 0f, 0.25f, 0.15f, 0.5f, 0.55f, 0.75f, 0.85f, 1f, 1f};
        int[] lut = CurveLut.build(pts);
        boolean mono = true;
        int at = -1;
        for (int i = 1; i < 256; i++) {
            if (lut[i] < lut[i - 1]) { mono = false; at = i; break; }
        }
        true_("单调控制点 → LUT 单调不减（反转下标 " + at + "）", mono);
        // S 曲线（暗部压、亮部提）仍然是单调的
        int[] s = CurveLut.build(new float[]{0f, 0f, 0.25f, 0.12f, 0.75f, 0.88f, 1f, 1f});
        boolean sm = true;
        for (int i = 1; i < 256; i++) if (s[i] < s[i - 1]) { sm = false; break; }
        true_("S 曲线仍然单调", sm);
    }

    // ---------------- 5. 不过冲 ----------------

    private static void noOvershoot() {
        // 人为造一个「中间塌下去」的曲线：段内不许越过两端控制点的取值范围
        float[] pts = new float[]{0f, 0f, 0.3f, 0.95f, 0.7f, 0.05f, 1f, 1f};
        float[][] seg = new float[][]{
                {0f, 0f, 0.3f, 0.95f}, {0.3f, 0.95f, 0.7f, 0.05f}, {0.7f, 0.05f, 1f, 1f}};
        boolean ok = true;
        String where = "";
        for (int s = 0; s < seg.length; s++) {
            float x0 = seg[s][0], y0 = seg[s][1], x1 = seg[s][2], y1 = seg[s][3];
            float lo = Math.min(y0, y1) - 1e-4f;
            float hi = Math.max(y0, y1) + 1e-4f;
            for (int k = 0; k <= 40; k++) {
                float x = x0 + (x1 - x0) * k / 40f;
                float y = CurveLut.eval(pts, x);
                if (y < lo || y > hi) {
                    ok = false;
                    where = "段" + s + " x=" + x + " y=" + y;
                    break;
                }
            }
            if (!ok) break;
        }
        true_("段内不过冲（不越过两端控制点范围）" + where, ok);
    }

    // ---------------- 6. 越界夹取 ----------------

    private static void clampsOutOfRange() {
        int[] lut = CurveLut.build(new float[]{-1f, -0.5f, 0.5f, 1.5f, 2f, 3f});
        boolean inRange = true;
        for (int i = 0; i < 256; i++) {
            if (lut[i] < 0 || lut[i] > 255) { inRange = false; break; }
        }
        true_("越界控制点夹到 0..255", inRange);
        eq("负控制点夹到 0", 0, lut[0]);
        eq("大于 1 的控制点夹到 255", 255, lut[255]);
    }

    // ---------------- 7. 控制点重合 ----------------

    private static void duplicatePoints() {
        int[] dup = CurveLut.build(new float[]{0f, 0f, 0.5f, 0.5f, 0.5f, 0.9f, 1f, 1f});
        int[] ref = CurveLut.build(new float[]{0f, 0f, 0.5f, 0.9f, 1f, 1f});
        boolean same = true;
        for (int i = 0; i < 256; i++) {
            if (dup[i] != ref[i]) { same = false; break; }
        }
        true_("x 相同的点合并（取最后一个）", same);
        boolean ok = true;
        for (int i = 0; i < 256; i++) if (dup[i] < 0 || dup[i] > 255) { ok = false; break; }
        true_("重合点不会产生非法输出", ok);
    }

    // ---------------- 8. 控制点乱序 ----------------

    private static void unorderedPoints() {
        int[] un = CurveLut.build(new float[]{1f, 1f, 0f, 0f, 0.5f, 0.5f});
        int[] ref = CurveLut.build(CurveLut.identityPoints());
        boolean same = true;
        for (int i = 0; i < 256; i++) {
            if (un[i] != ref[i]) { same = false; break; }
        }
        true_("乱序控制点归一化后与有序一致", same);
    }

    // ---------------- 9. 退化输入 ----------------

    private static void degenerateInput() {
        true_("null 控制点 → 恒等", CurveLut.isIdentity(CurveLut.build(null)));
        true_("空数组 → 恒等", CurveLut.isIdentity(CurveLut.build(new float[0])));
        true_("长度不足 → 恒等", CurveLut.isIdentity(CurveLut.build(new float[]{0.5f, 0.5f})));
        true_("只有一个有效点 → 恒等", CurveLut.isIdentity(CurveLut.build(new float[]{0.5f, 0.5f, 0.5f, 0.5f})));
    }

    // ---------------- 10. eval 与 build 一致 ----------------

    private static void evalMatchesBuild() {
        float[] pts = new float[]{0f, 0.05f, 0.4f, 0.3f, 0.9f, 0.95f, 1f, 1f};
        int[] lut = CurveLut.build(pts);
        int worst = 0;
        for (int i = 0; i < 256; i++) {
            int d = Math.abs(Math.round(CurveLut.eval(pts, i / 255f) * 255f) - lut[i]);
            if (d > worst) worst = d;
        }
        true_("eval 与 build 一致（最大误差 ≤ 1，实际 " + worst + "）", worst <= 1);
    }

    // ---------------- 11. 黑场 / 白场 ----------------

    private static void blackWhitePoints() {
        int[] lut = CurveLut.build(new float[]{0f, 0.25f, 1f, 0.8f});
        eq("黑场 0.25 的起点", 64, lut[0]);
        eq("白场 0.8 的终点", 204, lut[255]);
    }

    // ---------------- 12. isIdentity ----------------

    private static void isIdentityHelper() {
        true_("null 视为恒等", CurveLut.isIdentity(null));
        true_("恒等 LUT 认得出", CurveLut.isIdentity(CurveLut.identityLut()));
        int[] broken = CurveLut.identityLut();
        broken[100] = 101;
        true_("改过一项就不算恒等", !CurveLut.isIdentity(broken));
        true_("长度不对不算恒等", !CurveLut.isIdentity(new int[]{0, 1, 2}));
    }

    // ---------------- 13. normalize ----------------

    private static void normalizeHelper() {
        float[] n = CurveLut.normalize(new float[]{1f, 1f, 0f, 0f, 0.5f, 0.5f});
        eq("归一化后点数", 3, n.length / 2);
        true_("归一化按 x 升序", n[0] <= n[2] && n[2] <= n[4]);
        float[] d = CurveLut.normalize(new float[]{0.2f, 0.4f, 0.2f, 0.8f});
        eq("同 x 合并后只剩一个点", 1, d.length / 2);
        true_("合并后取最后一个的 y", near(d[1], 0.8f));
        true_("合并到一个点时曲线退化成恒等",
                CurveLut.isIdentity(CurveLut.build(new float[]{0.2f, 0.4f, 0.2f, 0.8f})));
        float[] c = CurveLut.normalize(new float[]{-1f, 2f, 3f, -4f});
        true_("归一化把 x 夹到 0..1", c[0] >= 0f && c[2] <= 1f);
        true_("归一化把 y 夹到 0..1", c[1] >= 0f && c[3] >= 0f && c[3] <= 1f);
    }

    // ---------------- 工具 ----------------

    private static boolean near(float a, float b) {
        return Math.abs(a - b) < 1e-4f;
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
