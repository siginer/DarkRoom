import com.fish.lumixhub.LiveAnalyze;

/**
 * LiveAnalyze 纯 Java 单测（不依赖 Android / JUnit）：javac + java 直接跑。
 *
 * 编译运行：
 *   javac -encoding UTF-8 -d build/test-classes src/com/fish/lumixhub/LiveAnalyze.java tests/LiveAnalyzeTest.java
 *   java -cp build/test-classes LiveAnalyzeTest
 */
public final class LiveAnalyzeTest {

    private static int fail;
    private static int pass;

    public static void main(String[] args) {
        luma();
        histogram();
        zebra();
        peaking();
        falseColor();
        merge();
        robustness();
        System.out.println("LiveAnalyzeTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    private static void luma() {
        eq("纯白亮度", 255, LiveAnalyze.luma(0xFFFFFFFF));
        eq("纯黑亮度", 0, LiveAnalyze.luma(0xFF000000));
        eq("纯红亮度", 76, LiveAnalyze.luma(0xFFFF0000));
        eq("纯绿亮度", 149, LiveAnalyze.luma(0xFF00FF00));
        eq("纯蓝亮度", 29, LiveAnalyze.luma(0xFF0000FF));
    }

    private static void histogram() {
        int[] px = new int[]{
                0xFFFF0000, 0xFFFF0000,      // 两个纯红
                0xFF0000FF,                  // 一个纯蓝
                0xFF000000,                  // 一个纯黑
                0xFFFFFFFF                   // 一个纯白
        };
        int[] out = new int[LiveAnalyze.HIST_LEN];
        LiveAnalyze.histogram(px, out);
        // R 通道：两个纯红 + 一个纯白落在 255，纯蓝 + 纯黑落在 0
        eq("R 段 255 处计数", 3, out[255]);
        eq("R 段 0 处计数", 2, out[0]);
        // G 通道：纯红×2 + 纯蓝 + 纯黑都落在 0
        eq("G 段 0 处计数", 4, out[256]);
        eq("G 段 255 处计数", 1, out[256 + 255]);
        eq("B 段 255 处计数", 2, out[512 + 255]);
        eq("亮度段 0 处计数", 1, out[768]);
        eq("亮度段 255 处计数", 1, out[768 + 255]);
        eq("亮度段纯红处计数", 2, out[768 + LiveAnalyze.luma(0xFFFF0000)]);

        // 复用同一个数组：第二次调用必须先清零
        LiveAnalyze.histogram(px, out);
        eq("重算后 R 段仍为 3", 3, out[255]);
    }

    private static void zebra() {
        int w = 8, h = 4;
        int[] px = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) px[y * w + x] = x < 4 ? 0xFFFFFFFF : 0xFF000000;
        }
        int color = 0xCCFFFFFF;
        int[] out = LiveAnalyze.zebra(px, w, h, 200, color, 2);
        eq("斑马输出长度", w * h, out.length);
        int marked = 0, wrong = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean expect = x < 4 && ((x + y) / 2) % 2 == 0;
                boolean got = out[y * w + x] == color;
                if (got != expect) wrong++;
                if (got) marked++;
            }
        }
        eq("斑马标记位置全部正确", 0, wrong);
        true_("斑马有标记", marked > 0);

        // 阈值 255 仍然会抓到纯白（亮度正好 255），所以要「一格都不标」必须用 256
        int[] some = LiveAnalyze.zebra(px, w, h, 255, color, 2);
        int cntSome = 0;
        for (int i = 0; i < some.length; i++) if (some[i] != 0) cntSome++;
        true_("阈值 255 仍抓到纯白", cntSome > 0);

        // 阈值高于所有像素：一格都不该标
        int[] none = LiveAnalyze.zebra(px, w, h, 256, color, 2);
        int cnt = 0;
        for (int i = 0; i < none.length; i++) if (none[i] != 0) cnt++;
        eq("阈值 256 时无标记", 0, cnt);

        // 阈值 0：所有像素都过线，只剩条纹间隔
        int[] all = LiveAnalyze.zebra(px, w, h, 0, color, 2);
        int cntAll = 0;
        for (int i = 0; i < all.length; i++) if (all[i] != 0) cntAll++;
        true_("阈值 0 时标记数等于一半", cntAll == w * h / 2);
    }

    private static void peaking() {
        int w = 12, h = 12;
        int[] px = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) px[y * w + x] = x < 6 ? 0xFF000000 : 0xFFFFFFFF;
        }
        int color = 0xFFE8503C;
        int[] out = LiveAnalyze.peaking(px, w, h, 60, color);
        eq("峰值输出长度", w * h, out.length);

        int edge = 0, flat = 0, border = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean got = out[y * w + x] == color;
                boolean onEdgeColumn = x == 5 || x == 6;
                if (got && onEdgeColumn) edge++;
                if (got && !onEdgeColumn) flat++;
                if (got && (y == 0 || y == h - 1 || x == 0 || x == w - 1)) border++;
            }
        }
        true_("竖直边缘被标出", edge > 0);
        eq("平坦区不标", 0, flat);
        eq("最外一圈不参与", 0, border);

        // 阈值拉到极大：什么都不该标
        int[] none = LiveAnalyze.peaking(px, w, h, 100000, color);
        int cnt = 0;
        for (int i = 0; i < none.length; i++) if (none[i] != 0) cnt++;
        eq("阈值极大时无标记", 0, cnt);

        // 全黑图：没有梯度
        int[] black = new int[w * h];
        int[] none2 = LiveAnalyze.peaking(black, w, h, 1, color);
        int cnt2 = 0;
        for (int i = 0; i < none2.length; i++) if (none2[i] != 0) cnt2++;
        eq("全黑图无标记", 0, cnt2);
    }

    private static void falseColor() {
        // 色带边界：每档的上界落进本档，上界 +1 落进下一档
        eq("死黑档", LiveAnalyze.FALSE_COLORS[0], LiveAnalyze.falseColorOf(0));
        eq("死黑档上界", LiveAnalyze.FALSE_COLORS[0], LiveAnalyze.falseColorOf(8));
        eq("暗部档起点", LiveAnalyze.FALSE_COLORS[1], LiveAnalyze.falseColorOf(9));
        eq("中间调", LiveAnalyze.FALSE_COLORS[3], LiveAnalyze.falseColorOf(100));
        eq("过曝档", LiveAnalyze.FALSE_COLORS[7], LiveAnalyze.falseColorOf(255));
        eq("越界仍给最后一档", LiveAnalyze.FALSE_COLORS[7], LiveAnalyze.falseColorOf(999));

        // 档数与名称一一对应
        eq("档数与名称数一致", LiveAnalyze.FALSE_UPPER.length, LiveAnalyze.FALSE_NAMES.length);
        eq("色带单调不降", 1, monotonic(LiveAnalyze.FALSE_UPPER) ? 1 : 0);

        // 整帧：纯黑 → 紫，纯白 → 品红，长度与输入一致
        int[] px = new int[]{0xFF000000, 0xFFFFFFFF, 0xFF808080};
        int[] out = LiveAnalyze.falseColor(px, 3, 1);
        eq("假色层长度", 3, out.length);
        eq("纯黑落紫", LiveAnalyze.FALSE_COLORS[0], out[0]);
        eq("纯白落品红", LiveAnalyze.FALSE_COLORS[7], out[1]);
        eq("中灰落中间调", LiveAnalyze.falseColorOf(LiveAnalyze.luma(0xFF808080)), out[2]);

        // 假色不透明：盖在斑马 / 峰值上面必须完全取代
        int[] base = LiveAnalyze.zebra(px, 3, 1, 0, 0xFFFFFFFF, 1);
        int[] merged = LiveAnalyze.merge(base, out);
        eq("假色盖过斑马", LiveAnalyze.FALSE_COLORS[7], merged[1]);

        // 尺寸不够时返回等长全零数组，不抛
        int[] bad = LiveAnalyze.falseColor(new int[2], 4, 4);
        eq("像素不够时长度仍为 w*h", 16, bad.length);
        eq("像素不够时全透明", 0, bad[0]);
    }

    private static boolean monotonic(int[] a) {
        for (int i = 1; i < a.length; i++) if (a[i] <= a[i - 1]) return false;
        return true;
    }

    private static void merge() {
        int[] base = new int[]{0x00000000, 0x00000000, 0x00000000};
        int[] top = new int[]{0xCCFFFFFF, 0x00000000, 0xFFFFFFFF};
        int[] out = LiveAnalyze.merge(base, top);
        eq("merge 长度", 3, out.length);
        eq("alpha>0 处取 top", 0xCCFFFFFF, out[0]);
        eq("alpha=0 处保留 base", 0x00000000, out[1]);
        eq("不透明处取 top", 0xFFFFFFFF, out[2]);

        true_("base 为 null 返回 top", LiveAnalyze.merge(null, top) == top);
        true_("top 为 null 返回 base", LiveAnalyze.merge(base, null) == base);

        // top 比 base 短：多出来的部分原样保留
        int[] shorter = LiveAnalyze.merge(base, new int[]{0xCC112233});
        eq("top 短时保留 base 尾部", 0x00000000, shorter[2]);
        eq("top 短时前段仍覆盖", 0xCC112233, shorter[0]);
    }

    private static void robustness() {
        // 全部是「不该抛异常」而不是「返回值要对」
        try {
            LiveAnalyze.histogram(null, new int[1024]);
            LiveAnalyze.histogram(new int[4], null);
            LiveAnalyze.histogram(new int[4], new int[10]);
            LiveAnalyze.zebra(null, 4, 4, 100, 0xFFFFFFFF, 2);
            LiveAnalyze.zebra(new int[2], 4, 4, 100, 0xFFFFFFFF, 2);
            LiveAnalyze.zebra(new int[16], 0, 4, 100, 0xFFFFFFFF, 2);
            LiveAnalyze.zebra(new int[16], 4, 4, 100, 0xFFFFFFFF, 0);
            LiveAnalyze.peaking(null, 4, 4, 60, 0xFFFFFFFF);
            LiveAnalyze.peaking(new int[16], 2, 2, 60, 0xFFFFFFFF);
            LiveAnalyze.peaking(new int[16], 4, 4, 60, 0xFFFFFFFF);
            LiveAnalyze.merge(null, null);
            LiveAnalyze.falseColor(null, 4, 4);
            LiveAnalyze.falseColor(new int[2], 4, 4);
            LiveAnalyze.falseColor(new int[16], 0, 0);
            pass++;
            System.out.println("  ok   异常输入不抛");
        } catch (Throwable t) {
            fail++;
            System.out.println("  FAIL 异常输入抛了：" + t);
        }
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
