import com.fish.lumixhub.CubeLut;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Random;

/**
 * CubeLut 纯 Java 单测（不依赖 Android / JUnit）：javac + java 直接跑。
 *
 * 编译运行：
 *   javac -encoding UTF-8 -source 8 -target 8 -d build/cubelut-test-classes \
 *       src/com/fish/lumixhub/CubeLut.java tests/CubeLutTest.java
 *   java -cp build/cubelut-test-classes CubeLutTest
 *
 * 覆盖：恒等 3D LUT 的插值精度、压暗 R 通道、红色变化最快的排列、
 * 1D 反相曲线、strength 混合、alpha 保留、边界入参、解析失败的中文报错、
 * 注释 / TITLE / CRLF / DOMAIN 的容错、文件读取，以及 640×480 的性能冒烟。
 */
public final class CubeLutTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        identity3d();
        darkenR3d();
        redFastest3d();
        invert1d();
        strengthMix();
        alphaKept();
        boundary();
        parseFailures();
        commentsAndDomains();
        fileParse();
        performance();
        System.out.println("CubeLutTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    // ---------------- 1. 恒等 3D LUT ----------------

    private static void identity3d() {
        final int n = 17;
        CubeLut lut = CubeLut.parse(bytes(build3d(n, new Grid() {
            public float[] at(int r, int g, int b) {
                float last = n - 1;
                return new float[]{r / last, g / last, b / last};
            }
        })));
        ok("恒等 LUT 不是 1D", !lut.is1D());
        eq("恒等 LUT 边长", n, lut.size());

        Random rnd = new Random(20240607L);
        int[] px = new int[512];
        for (int i = 0; i < px.length; i++) {
            px[i] = 0xFF000000
                    | (rnd.nextInt(256) << 16)
                    | (rnd.nextInt(256) << 8)
                    | rnd.nextInt(256);
        }
        int[] out = lut.apply(px, 1f);
        eq("恒等 LUT 输出长度", px.length, out.length);
        int maxErr = 0;
        for (int i = 0; i < px.length; i++) {
            for (int sh = 0; sh <= 16; sh += 8) {
                int e = Math.abs(((out[i] >> sh) & 0xFF) - ((px[i] >> sh) & 0xFF));
                if (e > maxErr) maxErr = e;
            }
        }
        ok("恒等 LUT 每个通道误差 ≤ 1（实际最大 " + maxErr + "）", maxErr <= 1);
    }

    // ---------------- 2. 压暗 R 通道的 3D LUT ----------------

    private static void darkenR3d() {
        CubeLut lut = CubeLut.parse(bytes(build3d(17, new Grid() {
            public float[] at(int r, int g, int b) {
                float last = 16f;
                return new float[]{r / last * 0.2f, g / last, b / last};
            }
        })));
        int[] out = lut.apply(new int[]{0xFFFF0000}, 1f);
        int r = (out[0] >>> 16) & 0xFF;
        int g = (out[0] >>> 8) & 0xFF;
        int b = out[0] & 0xFF;
        ok("压暗 R 后 R 明显变小（" + r + "）", r < 80);
        ok("压暗 R 后 R 确实变了（" + r + "）", r > 30);
        ok("压暗 R 后 G 不变", g == 0);
        ok("压暗 R 后 B 不变", b == 0);
        ok("压暗 R 后 alpha 不变", ((out[0] >>> 24) & 0xFF) == 255);
    }

    // ---------------- 3. 红色变化最快 ----------------

    private static void redFastest3d() {
        // N=2 只有 8 个格点：只有 (r=1,g=0,b=0) 输出纯红，其余全黑。
        // 如果按「蓝色最快」去读，文件里第 2 行会落到蓝色方向，纯红就会变黑。
        CubeLut lut = CubeLut.parse(bytes(build3d(2, new Grid() {
            public float[] at(int r, int g, int b) {
                if (r == 1 && g == 0 && b == 0) return new float[]{1f, 0f, 0f};
                return new float[]{0f, 0f, 0f};
            }
        })));
        eq("红色最快 LUT 边长", 2, lut.size());
        int[] out = lut.apply(new int[]{0xFFFF0000, 0xFF0000FF}, 1f);
        int r = (out[0] >>> 16) & 0xFF;
        int g = (out[0] >>> 8) & 0xFF;
        int b = out[0] & 0xFF;
        ok("纯红落在红色方向（R=" + r + " G=" + g + " B=" + b + "）", r >= 250 && g == 0 && b == 0);
        int br = (out[1] >>> 16) & 0xFF;
        int bg = (out[1] >>> 8) & 0xFF;
        int bb = out[1] & 0xFF;
        ok("纯蓝不落在红色方向（R=" + br + " G=" + bg + " B=" + bb + "）", br == 0 && bg == 0 && bb == 0);
    }

    // ---------------- 4. 1D 反相曲线 ----------------

    private static void invert1d() {
        StringBuilder sb = new StringBuilder();
        sb.append("LUT_1D_SIZE 3\n");
        sb.append("1 1 1\n");
        sb.append("0.5 0.5 0.5\n");
        sb.append("0 0 0\n");
        CubeLut lut = CubeLut.parse(bytes(sb.toString()));
        ok("1D 标记正确", lut.is1D());
        eq("1D 条目数", 3, lut.size());

        int[] out = lut.apply(new int[]{0xFF000000, 0xFFFFFFFF}, 1f);
        eq("1D 反相：0 → 255", 255, (out[0] >>> 16) & 0xFF);
        eq("1D 反相：255 → 0", 0, (out[1] >>> 16) & 0xFF);

        // 中间值必须单调下降
        int[] gray = new int[256];
        for (int i = 0; i < 256; i++) {
            gray[i] = 0xFF000000 | (i << 16) | (i << 8) | i;
        }
        int[] gout = lut.apply(gray, 1f);
        boolean mono = true;
        for (int i = 1; i < 256; i++) {
            int prev = (gout[i - 1] >>> 16) & 0xFF;
            int cur = (gout[i] >>> 16) & 0xFF;
            if (cur >= prev) {
                mono = false;
                break;
            }
        }
        ok("1D 反相曲线单调下降", mono);
        eq("1D 反相曲线中点（128 → 127）", 127, (gout[128] >>> 16) & 0xFF);
    }

    // ---------------- 5. strength 混合 ----------------

    private static void strengthMix() {
        CubeLut lut = CubeLut.parse(bytes(build3d(17, new Grid() {
            public float[] at(int r, int g, int b) {
                float last = 16f;
                return new float[]{r / last * 0.3f, g / last * 0.6f, b / last * 0.9f};
            }
        })));
        int[] px = new int[]{
                0xFFFF0000, 0xFF00FF00, 0xFF0000FF, 0xFF808080, 0xFF123456, 0xFFFFFFFF
        };
        int[] zero = lut.apply(px, 0f);
        boolean same = true;
        for (int i = 0; i < px.length; i++) {
            if (zero[i] != px[i]) {
                same = false;
            }
        }
        ok("strength=0 输出与输入完全相同", same);

        int[] full = lut.apply(px, 1f);
        boolean fullOk = true;
        for (int i = 0; i < px.length; i++) {
            if (full[i] == px[i]) {
                fullOk = false;
            }
        }
        ok("strength=1 输出与原图不同（真的套上了）", fullOk);

        int[] half = lut.apply(px, 0.5f);
        int worst = 0;
        for (int i = 0; i < px.length; i++) {
            for (int sh = 0; sh <= 16; sh += 8) {
                int o = (px[i] >> sh) & 0xFF;
                int f = (full[i] >> sh) & 0xFF;
                int h = (half[i] >> sh) & 0xFF;
                int mid = (o + f) / 2;
                int d = Math.abs(h - mid);
                if (d > worst) {
                    worst = d;
                }
            }
        }
        ok("strength=0.5 落在原图与满强度中间（最大偏差 " + worst + "）", worst <= 1);

        // strength 越界要被 clamp
        int[] over = lut.apply(px, 5f);
        boolean overOk = true;
        for (int i = 0; i < px.length; i++) {
            if (over[i] != full[i]) {
                overOk = false;
            }
        }
        ok("strength>1 按 1 处理", overOk);
        int[] under = lut.apply(px, -3f);
        boolean underOk = true;
        for (int i = 0; i < px.length; i++) {
            if (under[i] != px[i]) {
                underOk = false;
            }
        }
        ok("strength<0 按 0 处理", underOk);
    }

    // ---------------- 6. alpha 保留 ----------------

    private static void alphaKept() {
        CubeLut lut = CubeLut.parse(bytes(build3d(9, new Grid() {
            public float[] at(int r, int g, int b) {
                float last = 8f;
                return new float[]{r / last * 0.4f, g / last, b / last};
            }
        })));
        int[] px = new int[]{0x80FF0000, 0x80C0FF40, 0x01FFFFFF};
        int[] out = lut.apply(px, 1f);
        ok("strength=1 时 alpha 保留", ((out[0] >>> 24) & 0xFF) == 0x80
                && ((out[1] >>> 24) & 0xFF) == 0x80
                && ((out[2] >>> 24) & 0xFF) == 0x01);
        int[] half = lut.apply(px, 0.5f);
        ok("strength=0.5 时 alpha 保留", ((half[0] >>> 24) & 0xFF) == 0x80
                && ((half[1] >>> 24) & 0xFF) == 0x80
                && ((half[2] >>> 24) & 0xFF) == 0x01);
    }

    // ---------------- 7. 边界入参 ----------------

    private static void boundary() {
        CubeLut lut = CubeLut.parse(bytes(build3d(17, new Grid() {
            public float[] at(int r, int g, int b) {
                float last = 16f;
                return new float[]{r / last, g / last * 0.5f, b / last * 0.5f};
            }
        })));
        ok("null 入参返回长度为 0 的数组", lut.apply(null, 1f).length == 0);
        ok("空数组返回长度为 0 的数组", lut.apply(new int[0], 1f).length == 0);
        ok("null 入参不抛异常（strength=0）", lut.apply(null, 0f).length == 0);

        int[] black = new int[]{0xFF000000, 0x00000000, 0x01000000};
        int[] white = new int[]{0xFFFFFFFF, 0x00FFFFFF, 0x01FFFFFF};
        int[] ob = lut.apply(black, 1f);
        int[] ow = lut.apply(white, 1f);
        ok("全 0 / 全 255 输入不抛异常且输出在 0..255 内", inRange(ob) && inRange(ow));
    }

    // ---------------- 8. 解析失败 ----------------

    private static void parseFailures() {
        expectFail("空字节", new byte[0]);
        expectFail("null 字节", (byte[]) null);
        expectFail("没有 SIZE 声明", "1 1 1\n0 0 0\n");
        expectFail("3D 数据行数不足", "LUT_3D_SIZE 2\n0 0 0\n1 0 0\n");
        expectFail("3D 数据行数超出", "LUT_3D_SIZE 2\n"
                + "0 0 0\n1 0 0\n0 1 0\n1 1 0\n0 0 1\n1 0 1\n0 1 1\n1 1 1\n2 2 2\n");
        expectFail("1D 数据行数不符", "LUT_1D_SIZE 3\n0 0 0\n1 1 1\n");
        expectFail("一行只有 2 个数", "LUT_3D_SIZE 2\n0 0 0\n1 0\n");
        expectFail("一行只有 4 个数", "LUT_3D_SIZE 2\n0 0 0\n1 0 0 0\n");
        expectFail("非数字内容", "LUT_3D_SIZE 2\nabc 0 0\n");
        expectFail("非数字内容（字母混在里面）", "LUT_3D_SIZE 2\n1.0x 0 0\n");
        expectFail("1D SIZE=1", "LUT_1D_SIZE 1\n0 0 0\n");
        expectFail("3D SIZE=1", "LUT_3D_SIZE 1\n0 0 0\n");
        expectFail("3D SIZE 超过 65", "LUT_3D_SIZE 66\n");
        expectFail("SIZE 不是整数", "LUT_3D_SIZE abc\n");
        expectFail("SIZE 后面没有数值", "LUT_3D_SIZE\n");
        expectFail("3D 与 1D 同时出现", "LUT_3D_SIZE 2\n0 0 0\nLUT_1D_SIZE 2\n0 0 0\n1 1 1\n");
        expectFail("INPUT_RANGE 数值个数不对", "LUT_3D_SIZE 2\nLUT_3D_INPUT_RANGE 0 0 0 1 1 1\n"
                + "0 0 0\n1 0 0\n0 1 0\n1 1 0\n0 0 1\n1 0 1\n0 1 1\n1 1 1\n");
        expectFail("INPUT_RANGE 的 max 不大于 min", "LUT_3D_SIZE 2\nLUT_3D_INPUT_RANGE 1 0\n"
                + "0 0 0\n1 0 0\n0 1 0\n1 1 0\n0 0 1\n1 0 1\n0 1 1\n1 1 1\n");
    }

    // ---------------- 9. 注释 / TITLE / CRLF / 空行 / DOMAIN ----------------

    private static void commentsAndDomains() {
        StringBuilder sb = new StringBuilder();
        sb.append("# 这是注释\r\n");
        sb.append("TITLE \"my lut\"\r\n");
        sb.append("\r\n");
        sb.append("DOMAIN_MIN 0 0 0\r\n");
        sb.append("DOMAIN_MAX 1 1 1\r\n");
        sb.append("LUT_3D_SIZE 2\r\n");
        sb.append("# 数据开始\r\n");
        sb.append("0 0 0\r\n");
        sb.append("1 0 0\r\n");
        sb.append("0 1 0\r\n");
        sb.append("1 1 0\r\n");
        sb.append("\r\n");
        sb.append("0 0 1\r\n");
        sb.append("1 0 1\r\n");
        sb.append("0 1 1\r\n");
        sb.append("1 1 1\r\n");
        CubeLut lut = CubeLut.parse(bytes(sb.toString()));
        ok("注释 / TITLE / CRLF / 空行 / DOMAIN 都能解析", lut != null && !lut.is1D() && lut.size() == 2);
        int[] out = lut.apply(new int[]{0xFF000000, 0xFFFFFFFF}, 1f);
        ok("带注释的恒等 LUT 仍然正确", ((out[0] >>> 16) & 0xFF) == 0
                && ((out[1] >>> 16) & 0xFF) == 255
                && ((out[1] >>> 8) & 0xFF) == 255);

        // 非默认 DOMAIN：输入 0.25..0.75 被拉满到 0..1
        StringBuilder sb2 = new StringBuilder();
        sb2.append("DOMAIN_MIN 0.25 0.25 0.25\n");
        sb2.append("DOMAIN_MAX 0.75 0.75 0.75\n");
        sb2.append("LUT_3D_SIZE 2\n");
        sb2.append("0 0 0\n1 0 0\n0 1 0\n1 1 0\n0 0 1\n1 0 1\n0 1 1\n1 1 1\n");
        CubeLut lut2 = CubeLut.parse(bytes(sb2.toString()));
        int[] out2 = lut2.apply(new int[]{0xFF404040, 0xFFBFBFBF}, 1f);
        int lo = (out2[0] >>> 16) & 0xFF;
        int hi = (out2[1] >>> 16) & 0xFF;
        ok("DOMAIN_MIN/MAX 参与输入映射（0.25→" + lo + "，0.75→" + hi + "）", lo <= 2 && hi >= 254);

        // 厂商扩展指令不该让整个文件读不进来；INPUT_RANGE 要被当成 DOMAIN 接受
        StringBuilder sb3 = new StringBuilder();
        sb3.append("LUT_VENDOR_FOO 1 2 3\n");
        sb3.append("LUT_3D_INPUT_RANGE 0.0 1.0\n");
        sb3.append("LUT_3D_SIZE 2\n");
        sb3.append("0 0 0\n1 0 0\n0 1 0\n1 1 0\n0 0 1\n1 0 1\n0 1 1\n1 1 1\n");
        CubeLut lut3 = CubeLut.parse(bytes(sb3.toString()));
        int[] out3 = lut3.apply(new int[]{0xFF000000, 0xFFFFFFFF}, 1f);
        ok("未知 LUT_ 指令被跳过、INPUT_RANGE 被接受",
                lut3 != null && !lut3.is1D() && lut3.size() == 2
                        && ((out3[0] >>> 16) & 0xFF) == 0
                        && ((out3[1] >>> 16) & 0xFF) == 255);
    }

    // ---------------- 10. 从文件解析 ----------------

    private static void fileParse() {
        File f = null;
        try {
            f = File.createTempFile("cubelut-test", ".cube");
            OutputStream os = new FileOutputStream(f);
            try {
                os.write(bytes(build3d(4, new Grid() {
                    public float[] at(int r, int g, int b) {
                        float last = 3f;
                        return new float[]{r / last, g / last, b / last};
                    }
                })));
            } finally {
                os.close();
            }
            CubeLut lut = CubeLut.parse(f);
            ok("从文件解析成功", lut != null && !lut.is1D() && lut.size() == 4);
            int[] out = lut.apply(new int[]{0xFFFFFFFF}, 1f);
            ok("从文件解析出来的 LUT 数值正确", ((out[0] >>> 16) & 0xFF) == 255);
        } catch (IOException e) {
            fail++;
            System.out.println("  FAIL 从文件解析抛了 IO 异常：" + e);
        } finally {
            if (f != null) {
                f.delete();
            }
        }

        try {
            CubeLut.parse(new File("no-such-file-" + System.nanoTime() + ".cube"));
            fail++;
            System.out.println("  FAIL 文件不存在时应该抛 IOException");
        } catch (IOException e) {
            pass++;
            System.out.println("  ok   文件不存在时抛 IOException");
        } catch (Throwable t) {
            fail++;
            System.out.println("  FAIL 文件不存在时抛的不是 IOException：" + t);
        }
    }

    // ---------------- 11. 性能冒烟 ----------------

    private static void performance() {
        CubeLut lut = CubeLut.parse(bytes(build3d(17, new Grid() {
            public float[] at(int r, int g, int b) {
                float last = 16f;
                return new float[]{r / last, g / last, b / last};
            }
        })));
        int w = 640, h = 480;
        int[] px = new int[w * h];
        Random rnd = new Random(7L);
        for (int i = 0; i < px.length; i++) {
            px[i] = 0xFF000000
                    | (rnd.nextInt(256) << 16)
                    | (rnd.nextInt(256) << 8)
                    | rnd.nextInt(256);
        }
        long t0 = System.currentTimeMillis();
        int[] out = lut.apply(px, 1f);
        long dt = System.currentTimeMillis() - t0;
        eq("性能冒烟输出长度", w * h, out.length);
        ok("640×480 apply 耗时 " + dt + "ms < 3000ms", dt < 3000);
    }

    // ---------------- 工具 ----------------

    /** 造 .cube 用的小工具：给出格点 (r,g,b) 的输出。 */
    private interface Grid {
        float[] at(int r, int g, int b);
    }

    /** 按 .cube 约定生成文本：红色变化最快（b 最外层、r 最内层）。 */
    private static String build3d(int n, Grid g) {
        StringBuilder sb = new StringBuilder();
        sb.append("TITLE \"unit test\"\n");
        sb.append("LUT_3D_SIZE ").append(n).append('\n');
        for (int b = 0; b < n; b++) {
            for (int gg = 0; gg < n; gg++) {
                for (int r = 0; r < n; r++) {
                    float[] o = g.at(r, gg, b);
                    sb.append(num(o[0])).append(' ')
                            .append(num(o[1])).append(' ')
                            .append(num(o[2])).append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static String num(float v) {
        return Float.toString(v);
    }

    private static byte[] bytes(String s) {
        try {
            return s.getBytes("UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new RuntimeException(e);
        }
    }

    private static boolean inRange(int[] px) {
        for (int i = 0; i < px.length; i++) {
            for (int sh = 0; sh <= 16; sh += 8) {
                int v = (px[i] >> sh) & 0xFF;
                if (v < 0 || v > 255) {
                    return false;
                }
            }
        }
        return true;
    }

    /** 断言解析会抛 IllegalArgumentException。 */
    private static void expectFail(String name, String text) {
        expectFail(name, bytes(text));
    }

    private static void expectFail(String name, byte[] raw) {
        try {
            CubeLut.parse(raw);
            fail++;
            System.out.println("  FAIL " + name + "：应该抛 IllegalArgumentException 但没抛");
        } catch (IllegalArgumentException e) {
            pass++;
            System.out.println("  ok   " + name + "（" + e.getMessage() + "）");
        } catch (Throwable t) {
            fail++;
            System.out.println("  FAIL " + name + "：抛的不是 IllegalArgumentException：" + t);
        }
    }

    private static void ok(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("  ok   " + name);
        } else {
            fail++;
            System.out.println("  FAIL " + name);
        }
    }

    private static void eq(String name, int expect, int got) {
        if (expect == got) {
            pass++;
            System.out.println("  ok   " + name);
        } else {
            fail++;
            System.out.println("  FAIL " + name + "：期望 " + expect + "，实际 " + got);
        }
    }
}
