import com.fish.lumixhdr.SpotInpaint;

import java.util.Random;

/**
 * SpotInpaint 纯 Java 单测（不依赖 Android / JUnit / ORT）：javac + java 直接跑。
 *
 * 只覆盖不碰 android 的那一半：遮罩生成、连通域过滤、膨胀、簇划分与上限、
 * 裁剪尺寸、CHW 打包、羽化 alpha 与按 alpha 回贴。
 * apply()/available() 需要 Context + Bitmap + ORT 会话，由设备端验证。
 *
 * 编译运行（SpotInpaint 引用了 android/ModelStore/RunLog，编译期给 android.jar，
 * 依赖由 -sourcepath 自动带上；运行时也把 android.jar 放进 classpath，但测试不调用任何 android 方法）：
 *   javac -encoding UTF-8 -source 8 -target 8 -nowarn \
 *       -classpath <android.jar> -sourcepath src -d <out> \
 *       src/com/fish/lumixhdr/SpotInpaint.java tests/SpotInpaintTest.java
 *   java -cp <out>;<android.jar> SpotInpaintTest
 */
public final class SpotInpaintTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        thresholdMapping();
        radiusMapping();
        flatSkinNoSpot();
        detectDarkSpot();
        skinAndProtectRespected();
        blobFiltering();
        dilation();
        clustersAndLimit();
        cropSizing();
        chwRoundTrip();
        resizeSanity();
        featherAndPaste();
        performance();
        System.out.println("SpotInpaintTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    private static void check(boolean ok, String what) {
        if (ok) { pass++; } else { fail++; System.out.println("  失败: " + what); }
    }

    private static int gray(int v) { return 0xFF000000 | (v << 16) | (v << 8) | v; }

    private static int[] flat(int w, int h, int v) {
        int[] px = new int[w * h];
        int c = gray(v);
        for (int i = 0; i < px.length; i++) px[i] = c;
        return px;
    }

    private static byte[] full(int n, int v) {
        byte[] a = new byte[n];
        java.util.Arrays.fill(a, (byte) v);
        return a;
    }

    private static int count(byte[] a) {
        int c = 0;
        for (int i = 0; i < a.length; i++) if (a[i] != 0) c++;
        return c;
    }

    // ---------------- 阈值 / 半径映射 ----------------

    private static void thresholdMapping() {
        check(SpotInpaint.spotThreshold(0) == SpotInpaint.SPOT_TH0, "0 档阈值应当是 SPOT_TH0");
        check(SpotInpaint.spotThreshold(100) == SpotInpaint.SPOT_TH0 - SpotInpaint.SPOT_TH_DROP,
                "100 档阈值应当降到 9（阶段 0 实测口径）");
        boolean mono = true;
        for (int s = 1; s <= 100; s++) {
            if (SpotInpaint.spotThreshold(s) > SpotInpaint.spotThreshold(s - 1)) mono = false;
        }
        check(mono, "阈值应当随力度单调不增");
        check(SpotInpaint.spotThreshold(-5) == SpotInpaint.SPOT_TH0,
                "负力度应当按 0 处理");
        check(SpotInpaint.spotThreshold(200) == SpotInpaint.spotThreshold(100),
                "超过 100 应当按 100 处理");
    }

    private static void radiusMapping() {
        check(SpotInpaint.highpassRadius(640, 640) == 4, "640 长边高通半径应当是 4（阶段 0 口径）");
        check(SpotInpaint.highpassRadius(1600, 1200) == 10, "1600 长边高通半径应当是 10");
        check(SpotInpaint.highpassRadius(100, 100) == 3, "小图半径应当夹到下限 3");
        check(SpotInpaint.highpassRadius(8000, 6000) == 12, "大图半径应当夹到上限 12");
        boolean ok = true;
        for (int r = 1; r <= 20; r++) {
            int d = SpotInpaint.dilateRadius(r);
            if (d < SpotInpaint.DILATE_MIN || d > SpotInpaint.DILATE_MAX) ok = false;
        }
        check(ok, "膨胀半径必须落在 2~4 px");
        check(SpotInpaint.clusterRadius(3) >= 8, "簇半径不应当小于 8");
        check(SpotInpaint.clusterRadius(10) > SpotInpaint.dilateRadius(10) * 2,
                "簇半径必须大于两倍膨胀半径，否则相邻簇的修复遮罩会互相污染");
    }

    // ---------------- 遮罩生成 ----------------

    private static void flatSkinNoSpot() {
        int w = 400, h = 300;
        int[] px = flat(w, h, 200);
        byte[] skin = full(w * h, 255);
        byte[] cand = SpotInpaint.candidateMask(px, w, h, skin, null, 100);
        check(count(cand) == 0, "平坦皮肤上不应当有任何候选斑点");
        byte[] acc = SpotInpaint.filterBlobs(cand, w, h, SpotInpaint.highpassRadius(w, h));
        check(count(acc) == 0, "平坦皮肤过滤后应当仍然为空");
    }

    private static void detectDarkSpot() {
        int w = 400, h = 300;
        int[] px = flat(w, h, 200);
        for (int y = 100; y < 106; y++) {
            for (int x = 100; x < 106; x++) px[y * w + x] = gray(120);
        }
        byte[] skin = full(w * h, 255);
        int r = SpotInpaint.highpassRadius(w, h);
        byte[] cand = SpotInpaint.candidateMask(px, w, h, skin, null, 100);
        check(count(cand) == 36, "6×6 暗斑应当正好 36 个候选像素，实际 " + count(cand));
        byte[] acc = SpotInpaint.filterBlobs(cand, w, h, r);
        check(count(acc) == 36, "暗斑应当整体通过过滤，实际 " + count(acc));
        SpotInpaint.Blob[] blobs = SpotInpaint.findBlobs(acc, w, h, null);
        check(blobs.length == 1, "应当只有一个连通域");
        if (blobs.length == 1) {
            SpotInpaint.Blob b = blobs[0];
            check(b.x0 == 100 && b.y0 == 100 && b.x1 == 105 && b.y1 == 105,
                    "连通域包围盒应当是 (100,100)-(105,105)，实际 (" + b.x0 + "," + b.y0
                            + ")-(" + b.x1 + "," + b.y1 + ")");
            check(b.area == 36, "连通域面积应当是 36");
        }
        // 遮罩必须严格限制在斑点内：候选像素一个都不能落在斑点外
        boolean outside = false;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean in = (x >= 100 && x < 106 && y >= 100 && y < 106);
                if (!in && cand[y * w + x] != 0) outside = true;
            }
        }
        check(!outside, "遮罩外不得出现候选像素（阶段 0：粗糙遮罩会把脸抹平）");
    }

    private static void skinAndProtectRespected() {
        int w = 400, h = 300;
        int[] px = flat(w, h, 200);
        for (int y = 100; y < 106; y++) {
            for (int x = 100; x < 106; x++) px[y * w + x] = gray(120);
        }
        // 皮肤遮罩把斑点盖住 → 不参与
        byte[] skinOff = full(w * h, 255);
        for (int y = 100; y < 106; y++) {
            for (int x = 100; x < 106; x++) skinOff[y * w + x] = 0;
        }
        byte[] c1 = SpotInpaint.candidateMask(px, w, h, skinOff, null, 100);
        check(count(c1) == 0, "皮肤遮罩为 0 的地方不应当找斑点");
        // 保护遮罩（眼/眉/唇）盖住 → 不参与
        byte[] protect = full(w * h, 0);
        for (int y = 100; y < 106; y++) {
            for (int x = 100; x < 106; x++) protect[y * w + x] = (byte) 255;
        }
        byte[] c2 = SpotInpaint.candidateMask(px, w, h, full(w * h, 255), protect, 100);
        check(count(c2) == 0, "保护遮罩内的斑点不应当参与");
        // 羽化 alpha 同样受保护遮罩压制
        int pw = 40, ph = 40;
        byte[] repair = new byte[pw * ph];
        for (int y = 10; y < 30; y++) {
            for (int x = 10; x < 30; x++) repair[y * pw + x] = (byte) 255;
        }
        byte[] a0 = SpotInpaint.featherAlpha(repair, pw, ph, 2, null, null, pw, 0, 0, 256);
        check(a0[pw * 20 + 20] != 0, "无保护时遮罩中心 alpha 应当 > 0");
        // 保护遮罩按【裁剪块坐标系】给（imgW=pw，x0=y0=0），只压住中心一小块
        byte[] protLocal = new byte[pw * ph];
        for (int y = 19; y < 22; y++) {
            for (int x = 19; x < 22; x++) protLocal[y * pw + x] = (byte) 255;
        }
        byte[] a1 = SpotInpaint.featherAlpha(repair, pw, ph, 2, null, protLocal, pw, 0, 0, 256);
        check(a1[pw * 20 + 20] == 0, "保护遮罩内的 alpha 必须为 0");
        check(a1[pw * 15 + 20] != 0, "保护遮罩外（仍在修复遮罩内）的 alpha 应当 > 0");
    }

    // ---------------- 连通域过滤 ----------------

    private static void blobFiltering() {
        int w = 200, h = 200, r = 3;
        byte[] bin = new byte[w * h];
        // 合格斑点：6×6
        for (int y = 10; y < 16; y++) for (int x = 10; x < 16; x++) bin[y * w + x] = (byte) 255;
        // 噪点：1×1
        bin[40 * w + 10] = (byte) 255;
        // 过大色块：40×40
        for (int y = 60; y < 100; y++) for (int x = 10; x < 50; x++) bin[y * w + x] = (byte) 255;
        // 细长条（五官边缘 / 发丝）：1×20
        for (int x = 100; x < 120; x++) bin[10 * w + x] = (byte) 255;
        // 斜线（弧线/细线，填充率 10%）：10×10 对角
        for (int k = 0; k < 10; k++) bin[(150 + k) * w + (100 + k)] = (byte) 255;

        SpotInpaint.Blob[] blobs = SpotInpaint.findBlobs(bin, w, h, null);
        check(blobs.length == 5, "应当标出 5 个连通域，实际 " + blobs.length);

        byte[] kept = SpotInpaint.filterBlobs(bin, w, h, r);
        check(count(kept) == 36, "只有 6×6 斑点应当保留，实际保留 " + count(kept) + " 像素");
        check(kept[10 * w + 10] != 0, "合格斑点必须保留");
        check(kept[40 * w + 10] == 0, "1×1 噪点必须丢掉");
        check(kept[80 * w + 30] == 0, "40×40 大色块必须丢掉");
        check(kept[10 * w + 110] == 0, "细长条必须丢掉");
        check(kept[155 * w + 105] == 0, "低填充率斜线必须丢掉");

        SpotInpaint.Blob spot = null, noise = null;
        for (int i = 0; i < blobs.length; i++) {
            if (blobs[i].area == 36) spot = blobs[i];
            if (blobs[i].area == 1) noise = blobs[i];
        }
        check(spot != null && SpotInpaint.keepBlob(spot, r), "keepBlob 应当接受 6×6 斑点");
        check(noise != null && !SpotInpaint.keepBlob(noise, r), "keepBlob 应当拒绝 1×1 噪点");
    }

    // ---------------- 膨胀 ----------------

    private static void dilation() {
        int w = 60, h = 60;
        byte[] bin = new byte[w * h];
        bin[30 * w + 30] = (byte) 255;
        byte[] d2 = SpotInpaint.dilate(bin, w, h, 2);
        check(count(d2) == 25, "单点半径 2 膨胀应当是 5×5=25，实际 " + count(d2));
        byte[] d0 = SpotInpaint.dilate(bin, w, h, 0);
        check(count(d0) == 1, "半径 0 膨胀不应当改变面积");

        // 膨胀不得越界
        byte[] edge = new byte[w * h];
        edge[0] = (byte) 255;
        byte[] de = SpotInpaint.dilate(edge, w, h, 4);
        check(count(de) == 25, "左上角单点半径 4 膨胀后应当只剩 5×5=25（不越界），实际 " + count(de));

        // 膨胀后的遮罩必须包含原斑点，且斑点外才有新增
        boolean superset = true;
        for (int i = 0; i < bin.length; i++) if (bin[i] != 0 && d2[i] == 0) superset = false;
        check(superset, "膨胀结果必须包含原遮罩");
    }

    // ---------------- 簇划分与上限 ----------------

    private static void clustersAndLimit() {
        int w = 400, h = 300, r = 3;
        byte[] acc = new byte[w * h];
        int[] sizes = { 4, 5, 6, 7, 8, 9, 4, 5, 6, 7, 8, 9 };
        int k = 0;
        for (int gy = 0; gy < 3; gy++) {
            for (int gx = 0; gx < 4; gx++) {
                int s = sizes[k++];
                int bx = 40 + gx * 80, by = 40 + gy * 80;
                for (int y = by; y < by + s; y++) {
                    for (int x = bx; x < bx + s; x++) acc[y * w + x] = (byte) 255;
                }
            }
        }
        SpotInpaint.ClusterPlan all = SpotInpaint.planClusters(acc, w, h, r, 0);
        check(all.clusters.length == 12, "12 个互不相邻的斑点应当分成 12 簇，实际 " + all.clusters.length);
        boolean desc = true;
        for (int i = 1; i < all.clusters.length; i++) {
            if (all.clusters[i].area > all.clusters[i - 1].area) desc = false;
        }
        check(desc, "簇应当按面积降序排列");

        SpotInpaint.ClusterPlan top8 = SpotInpaint.planClusters(acc, w, h, r, 8);
        check(top8.clusters.length == 8, "maxClusters=8 应当只留 8 簇，实际 " + top8.clusters.length);
        int minKept = Integer.MAX_VALUE;
        for (int i = 0; i < top8.clusters.length; i++) {
            if (top8.clusters[i].area < minKept) minKept = top8.clusters[i].area;
        }
        check(minKept == 36, "留下的应当是面积最大的 8 簇（最小面积 36），实际最小 " + minKept);

        // 选中簇的 id 图面积必须与簇面积之和一致（不漏像素、不多像素）
        int sum = 0;
        for (int i = 0; i < top8.clusters.length; i++) sum += top8.clusters[i].area;
        int idCount = 0;
        for (int i = 0; i < top8.id.length; i++) if (top8.id[i] != 0) idCount++;
        check(idCount == sum, "簇 id 图的非零像素数应当等于各簇面积之和（" + sum + "），实际 " + idCount);

        // 每个簇的 idx 必须与 id 图一一对应 —— apply() 就是按这个取每簇的修复遮罩
        boolean mapped = true;
        for (int i = 0; i < top8.clusters.length; i++) {
            SpotInpaint.Cluster c = top8.clusters[i];
            int n = 0;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    if (top8.id[y * w + x] != c.idx) continue;
                    n++;
                    if (x < c.x0 || x > c.x1 || y < c.y0 || y > c.y1) mapped = false;
                }
            }
            if (n != c.area) mapped = false;
        }
        check(mapped, "每个簇的 idx 必须在 id 图里正好对应它的面积与包围盒");

        // 默认上限：apply() 传 <=0 时用 8，这里验证 planClusters 的截断行为
        check(SpotInpaint.DEFAULT_MAX_CLUSTERS == 8, "默认簇上限应当是 8");
    }

    // ---------------- 裁剪尺寸 ----------------

    private static void cropSizing() {
        int[] a = SpotInpaint.scaledSize(120, 100, SpotInpaint.SIDE);
        check(a[0] == 512 && a[1] == 427, "120×100 上采样应当是 512×427，实际 " + a[0] + "×" + a[1]);
        int[] b = SpotInpaint.scaledSize(1000, 800, SpotInpaint.SIDE);
        check(b[0] == 512 && b[1] == 410, "1000×800 缩小应当是 512×410，实际 " + b[0] + "×" + b[1]);
        int[] c = SpotInpaint.scaledSize(512, 512, SpotInpaint.SIDE);
        check(c[0] == 512 && c[1] == 512, "512×512 应当原样不动");
        int[] d = SpotInpaint.scaledSize(2000, 100, SpotInpaint.SIDE);
        check(d[0] == 512 && d[1] == 26, "2000×100 应当是 512×26，实际 " + d[0] + "×" + d[1]);
        int[] e = SpotInpaint.scaledSize(100, 2000, SpotInpaint.SIDE);
        check(e[1] == 512 && e[0] == 26, "100×2000 应当是 26×512，实际 " + e[0] + "×" + e[1]);
        boolean longSide = true;
        Random rnd = new Random(5);
        for (int i = 0; i < 200; i++) {
            int w = 1 + rnd.nextInt(3000), h = 1 + rnd.nextInt(3000);
            int[] s = SpotInpaint.scaledSize(w, h, SpotInpaint.SIDE);
            if (Math.max(s[0], s[1]) != SpotInpaint.SIDE) longSide = false;
            if (Math.min(s[0], s[1]) < 8) longSide = false;
            if (s[0] > SpotInpaint.SIDE || s[1] > SpotInpaint.SIDE) longSide = false;
        }
        check(longSide, "任意输入下长边必须正好是 512、短边不小于 8 且不超过 512");
    }

    // ---------------- CHW 打包 ----------------

    private static void chwRoundTrip() {
        int w = 7, h = 5;
        Random rnd = new Random(9);
        int[] px = new int[w * h];
        for (int i = 0; i < px.length; i++) {
            px[i] = 0xFF000000 | (rnd.nextInt(256) << 16) | (rnd.nextInt(256) << 8) | rnd.nextInt(256);
        }
        byte[] chw = SpotInpaint.toChw(px, w, h);
        check(chw.length == 3 * w * h, "CHW 长度应当是 3*w*h");
        // 布局检查：第 0 通道是 R
        check((chw[0] & 0xFF) == ((px[0] >> 16) & 0xFF), "CHW 第 0 通道应当是 R");
        check((chw[w * h] & 0xFF) == ((px[0] >> 8) & 0xFF), "CHW 第 1 通道应当是 G");
        check((chw[2 * w * h] & 0xFF) == (px[0] & 0xFF), "CHW 第 2 通道应当是 B");
        int[] back = SpotInpaint.fromChw(chw, w, h);
        boolean same = true;
        for (int i = 0; i < px.length; i++) if (back[i] != px[i]) same = false;
        check(same, "CHW 往返应当逐像素一致");
    }

    private static void resizeSanity() {
        int w = 40, h = 30;
        int[] px = flat(w, h, 137);
        int[] up = SpotInpaint.resizeArgb(px, w, h, 512, 384);
        boolean uniform = true;
        for (int i = 0; i < up.length; i++) {
            if (((up[i] >> 16) & 0xFF) != 137) uniform = false;
        }
        check(uniform, "纯色图缩放后必须仍是纯色");
        byte[] m = full(w * h, 255);
        byte[] mu = SpotInpaint.resizeMask(m, w, h, 512, 384);
        boolean allOn = true;
        for (int i = 0; i < mu.length; i++) if ((mu[i] & 0xFF) < 250) allOn = false;
        check(allOn, "全 255 遮罩缩放后必须仍然接近 255");
    }

    // ---------------- 羽化 alpha 与回贴 ----------------

    private static void featherAndPaste() {
        int pw = 60, ph = 60;
        byte[] repair = new byte[pw * ph];
        for (int y = 20; y < 40; y++) {
            for (int x = 20; x < 40; x++) repair[y * pw + x] = (byte) 255;
        }
        byte[] alpha = SpotInpaint.featherAlpha(repair, pw, ph, SpotInpaint.FEATHER_PX,
                null, null, pw, 0, 0, 256);

        // 关键：遮罩外 alpha 恒为 0（阶段 0 实测模型会改遮罩外像素）
        boolean outsideZero = true;
        for (int y = 0; y < ph; y++) {
            for (int x = 0; x < pw; x++) {
                boolean in = (x >= 20 && x < 40 && y >= 20 && y < 40);
                if (!in && alpha[y * pw + x] != 0) outsideZero = false;
            }
        }
        check(outsideZero, "膨胀遮罩外 alpha 必须恒为 0");
        check((alpha[30 * pw + 30] & 0xFF) >= 250, "遮罩中心 alpha 应当接近满值，实际 "
                + (alpha[30 * pw + 30] & 0xFF));
        int edgeIn = alpha[20 * pw + 20] & 0xFF;
        check(edgeIn > 0 && edgeIn < (alpha[30 * pw + 30] & 0xFF),
                "遮罩内侧边缘 alpha 应当介于 0 与中心值之间（羽化），实际 " + edgeIn);

        // alpha = 0 → 一个字节都不动
        int[] dst = flat(pw, ph, 100);
        int[] before = dst.clone();
        int[] patch = flat(pw, ph, 200);
        SpotInpaint.pasteBlended(dst, pw, ph, 0, 0, patch, pw, ph, new byte[pw * ph]);
        boolean untouched = true;
        for (int i = 0; i < dst.length; i++) if (dst[i] != before[i]) untouched = false;
        check(untouched, "alpha 全 0 时目标图必须逐像素不变");

        // alpha = 255 → 完全替换
        int[] dst2 = flat(pw, ph, 100);
        SpotInpaint.pasteBlended(dst2, pw, ph, 0, 0, patch, pw, ph, full(pw * ph, 255));
        boolean replaced = true;
        for (int i = 0; i < dst2.length; i++) if (dst2[i] != patch[i]) replaced = false;
        check(replaced, "alpha 全 255 时应当完全替换成 patch");

        // 实际羽化回贴：中心接近 patch，遮罩外保持原图
        int[] dst3 = flat(pw, ph, 100);
        SpotInpaint.pasteBlended(dst3, pw, ph, 0, 0, patch, pw, ph, alpha);
        int center = (dst3[30 * pw + 30] >> 16) & 0xFF;
        check(center >= 190, "遮罩中心应当接近 patch（200），实际 " + center);
        int corner = (dst3[0] >> 16) & 0xFF;
        check(corner == 100, "遮罩外必须保持原图（100），实际 " + corner);

        // 力度为 0 → alpha 全 0
        byte[] a0 = SpotInpaint.featherAlpha(repair, pw, ph, SpotInpaint.FEATHER_PX,
                null, null, pw, 0, 0, 0);
        check(count(a0) == 0, "力度 0 时 alpha 必须全 0");

        // 越界回贴不能抛异常，也不能改图
        int[] dst4 = flat(pw, ph, 100);
        int[] before4 = dst4.clone();
        byte[] aFull = full(20 * 20, 255);
        int[] p20 = flat(20, 20, 200);
        SpotInpaint.pasteBlended(dst4, pw, ph, -10, -10, p20, 20, 20, aFull);
        SpotInpaint.pasteBlended(dst4, pw, ph, 55, 55, p20, 20, 20, aFull);
        boolean changed = false;
        for (int i = 0; i < dst4.length; i++) if (dst4[i] != before4[i]) changed = true;
        check(changed, "部分越界的 patch 应当只改写落在图内的那部分");
    }

    // ---------------- 性能冒烟 ----------------

    private static void performance() {
        int w = 800, h = 600;
        int[] px = flat(w, h, 190);
        Random rnd = new Random(21);
        for (int k = 0; k < 40; k++) {
            int bx = 20 + rnd.nextInt(w - 40), by = 20 + rnd.nextInt(h - 40);
            int s = 3 + rnd.nextInt(8);
            for (int y = by; y < by + s; y++) {
                for (int x = bx; x < bx + s; x++) px[y * w + x] = gray(140);
            }
        }
        byte[] skin = full(w * h, 255);
        long t0 = System.currentTimeMillis();
        int r = SpotInpaint.highpassRadius(w, h);
        byte[] cand = SpotInpaint.candidateMask(px, w, h, skin, null, 100);
        byte[] acc = SpotInpaint.filterBlobs(cand, w, h, r);
        SpotInpaint.ClusterPlan plan = SpotInpaint.planClusters(acc, w, h, r, SpotInpaint.DEFAULT_MAX_CLUSTERS);
        long cost = System.currentTimeMillis() - t0;
        System.out.println("  800x600 遮罩生成耗时 " + cost + " ms，候选 " + count(cand)
                + " px，保留 " + count(acc) + " px，簇 " + plan.clusters.length);
        check(cost < 5000, "800x600 遮罩生成不应当超过 5 秒");
        check(count(acc) > 0, "合成斑点应当被检出");
        check(plan.clusters.length > 0 && plan.clusters.length <= SpotInpaint.DEFAULT_MAX_CLUSTERS,
                "簇数应当落在 1..8");
    }
}