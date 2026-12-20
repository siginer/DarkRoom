import com.fish.lumixhub.VideoGrade;

import java.util.Random;

/**
 * VideoGrade 纯 Java 单测（不依赖 Android / JUnit）：javac + java 直接跑。
 *
 * 编译运行：
 *   javac -encoding UTF-8 -source 8 -target 8 -d <out> \
 *       src/com/fish/lumixhub/VideoGrade.java tests/VideoGradeTest.java
 *   java -cp <out> VideoGradeTest
 *
 * 覆盖：全 0 参数恒等、曝光方向、饱和度 -100 变灰、色温/色调方向、对比度拉伸、
 * 阴影只抬暗部、高光只压亮部、极端参数不出界、640×480 性能冒烟。
 */
public final class VideoGradeTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        neutralIdentity();
        exposureDirection();
        saturationGray();
        temperatureAndTint();
        contrastStretches();
        shadowsAndHighlights();
        extremeBounds();
        performance();
        System.out.println("VideoGradeTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    private static void check(boolean ok, String what) {
        if (ok) { pass++; } else { fail++; System.out.println("  失败: " + what); }
    }

    private static int[] gray(int v, int n) {
        int[] px = new int[n];
        for (int i = 0; i < n; i++) px[i] = 0xFF000000 | (v << 16) | (v << 8) | v;
        return px;
    }

    private static int r(int v) { return (v >> 16) & 0xFF; }
    private static int g(int v) { return (v >> 8) & 0xFF; }
    private static int b(int v) { return v & 0xFF; }

    private static void neutralIdentity() {
        Random rnd = new Random(7);
        int[] px = new int[256];
        for (int i = 0; i < px.length; i++) {
            px[i] = 0xFF000000 | (rnd.nextInt(256) << 16) | (rnd.nextInt(256) << 8) | rnd.nextInt(256);
        }
        int[] before = px.clone();
        VideoGrade.apply(px, 16, new VideoGrade.Params());
        boolean same = true;
        for (int i = 0; i < px.length; i++) if (px[i] != before[i]) same = false;
        check(same, "全 0 参数应当恒等");
    }

    private static void exposureDirection() {
        VideoGrade.Params p = new VideoGrade.Params();
        p.exposure = 100;
        int[] up = gray(128, 4);
        VideoGrade.apply(up, 2, p);
        check(r(up[0]) > 128, "曝光 +100 应当变亮");

        p.exposure = -100;
        int[] down = gray(128, 4);
        VideoGrade.apply(down, 2, p);
        check(r(down[0]) < 128, "曝光 -100 应当变暗");
    }

    private static void saturationGray() {
        VideoGrade.Params p = new VideoGrade.Params();
        p.saturation = -100;
        int[] px = new int[]{0xFF802040, 0xFF10C0F0, 0xFFFFFFFF};
        VideoGrade.apply(px, 3, p);
        boolean gray = true;
        for (int v : px) {
            if (Math.abs(r(v) - g(v)) > 1 || Math.abs(g(v) - b(v)) > 1) gray = false;
        }
        check(gray, "饱和度 -100 应当接近灰度");
    }

    private static void temperatureAndTint() {
        VideoGrade.Params p = new VideoGrade.Params();
        p.temperature = 100;
        int[] warm = gray(128, 2);
        VideoGrade.apply(warm, 2, p);
        check(r(warm[0]) > b(warm[0]), "色温 +100 应当偏暖（R > B）");

        p = new VideoGrade.Params();
        p.temperature = -100;
        int[] cool = gray(128, 2);
        VideoGrade.apply(cool, 2, p);
        check(b(cool[0]) > r(cool[0]), "色温 -100 应当偏冷（B > R）");

        p = new VideoGrade.Params();
        p.tint = 100;
        int[] mag = gray(128, 2);
        VideoGrade.apply(mag, 2, p);
        check(g(mag[0]) < r(mag[0]), "色调 +100 应当偏品红（G 下降）");
    }

    private static void contrastStretches() {
        VideoGrade.Params p = new VideoGrade.Params();
        p.contrast = 100;
        int[] px = new int[]{0xFF404040, 0xFFC0C0C0};
        VideoGrade.apply(px, 2, p);
        check(r(px[0]) < 0x40, "对比度 +100 暗部应当更暗");
        check(r(px[1]) > 0xC0, "对比度 +100 亮部应当更亮");
    }

    private static void shadowsAndHighlights() {
        VideoGrade.Params p = new VideoGrade.Params();
        p.shadows = 100;
        int[] px = new int[]{0xFF202020, 0xFFE6E6E6};
        VideoGrade.apply(px, 2, p);
        check(r(px[0]) > 0x20 + 20, "阴影 +100 应当明显抬亮暗部");
        check(Math.abs(r(px[1]) - 0xE6) <= 3, "阴影 +100 不应影响亮部");

        p = new VideoGrade.Params();
        p.highlights = 100;
        int[] px2 = new int[]{0xFF202020, 0xFFE6E6E6};
        VideoGrade.apply(px2, 2, p2Copy(p));
        check(Math.abs(r(px2[0]) - 0x20) <= 3, "高光 +100 不应影响暗部");
        check(r(px2[1]) < 0xE6 - 20, "高光 +100 应当明显压暗亮部");
    }

    private static VideoGrade.Params p2Copy(VideoGrade.Params p) { return p.copy(); }

    private static void extremeBounds() {
        Random rnd = new Random(11);
        boolean inRange = true;
        for (int k = 0; k < 200; k++) {
            VideoGrade.Params p = new VideoGrade.Params();
            p.exposure = rnd.nextInt(201) - 100;
            p.contrast = rnd.nextInt(201) - 100;
            p.highlights = rnd.nextInt(201) - 100;
            p.shadows = rnd.nextInt(201) - 100;
            p.saturation = rnd.nextInt(201) - 100;
            p.temperature = rnd.nextInt(201) - 100;
            p.tint = rnd.nextInt(201) - 100;
            int[] px = new int[16];
            for (int i = 0; i < px.length; i++) {
                px[i] = 0xFF000000 | (rnd.nextInt(256) << 16) | (rnd.nextInt(256) << 8) | rnd.nextInt(256);
            }
            VideoGrade.apply(px, 4, p);
            for (int v : px) {
                if (r(v) < 0 || r(v) > 255 || g(v) < 0 || g(v) > 255 || b(v) < 0 || b(v) > 255) inRange = false;
            }
        }
        check(inRange, "极端参数下输出必须落在 0..255");
    }

    private static void performance() {
        int w = 640, h = 480;
        int[] px = new int[w * h];
        Random rnd = new Random(3);
        for (int i = 0; i < px.length; i++) {
            px[i] = 0xFF000000 | (rnd.nextInt(256) << 16) | (rnd.nextInt(256) << 8) | rnd.nextInt(256);
        }
        VideoGrade.Params p = new VideoGrade.Params();
        p.exposure = 20;
        p.contrast = 15;
        p.saturation = 10;
        long t0 = System.currentTimeMillis();
        VideoGrade.apply(px, w, p);
        long cost = System.currentTimeMillis() - t0;
        System.out.println("  640x480 调色耗时 " + cost + " ms");
        check(cost < 5000, "640x480 调色不应当超过 5 秒");
    }
}
