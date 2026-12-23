package com.fish.lumixhdr;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import com.fish.lumixhub.ModelStore;

import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 祛痘祛斑（MI-GAN pipeline 版 ONNX，按需下载，不进 APK）。
 *
 * <p>数据流（方案 §3.3）：皮肤 ROI 内高通残差阈值化 → 连通域 → 按面积/长宽比/填充率过滤
 * → 膨胀 2~4px → 按斑点簇包围盒裁剪并把长边缩放到 512 → ORT CPU 推理（2 线程）
 * → <b>只在膨胀遮罩内替换</b> + 边缘羽化后与原图混合。</p>
 *
 * <p>阶段 0（PC 实测，已复测）结论，直接决定这里的写法：</p>
 * <ul>
 *   <li>输入 {@code image} uint8 [N,3,H,W]（RGB、CHW、<b>0..255 直喂不做归一化</b>），
 *       输入 {@code mask} uint8 [N,1,H,W]，输出 {@code result} uint8 [N,3,H,W]，尺寸 = 输入尺寸。</li>
 *   <li><b>遮罩极性：255 = 保留，0 = 要修复</b>（mask 全 255 时输出与输入逐像素相同，maxdiff 0）。</li>
 *   <li>H/W 动态（512 / 640 / 1672×2508 / 517×389 都跑通），所以裁剪块不必是正方形。</li>
 *   <li><b>硬伤</b>：pipeline 按包围盒整块回贴，<b>遮罩外的像素也会被改</b>（24×24 小洞实测遮罩外
 *       75 px 被改、maxdiff 3；单斑测试 27 px、maxdiff 40）。所以绝不能直接用模型输出，
 *       必须自己做「只在膨胀遮罩内替换 + 边缘羽化」。</li>
 *   <li><b>遮罩质量决定上限</b>：25% 像素的粗糙阈值遮罩会把整张脸抹平；只遮小斑点（2.35% 像素）时
 *       效果干净、无色块无接缝。所以遮罩必须严格限制在斑点内，并且加了「单簇遮罩占比过高就跳过」的守卫。</li>
 *   <li>耗时：桌面 x86、intra_op=2 约 0.7 秒/次，与洞大小基本无关（内部固定 512）→ 必须限制簇数。</li>
 * </ul>
 *
 * <p>为什么把纯算法部分写成不碰 android 的 public static 方法：这样遮罩生成 / 连通域过滤 / 膨胀 /
 * 裁剪尺寸 / 羽化混合都能在 PC 上用 {@code tests/SpotInpaintTest.java} 直接跑数值自测，
 * 与 {@code Portrait} / {@code PortraitMath} 的既有传统一致。</p>
 *
 * <p>会话一律通过 {@link ModelStore#createSession} 获取（自带 2 线程 + 校验 + 落盘），
 * 本类<b>不自己反射建会话</b>；ORT 的调用（建张量 / run / 取输出）走反射，
 * 因为编译期 classpath 里没有 onnxruntime.jar。</p>
 */
public final class SpotInpaint {

    /** 模型文件名（同时是 ModelStore 清单里的名字） */
    public static final String MODEL = "migan_pipeline_v2.onnx";

    private static final String TAG = "LumixSpotInpaint";
    /** run-log 事件名 */
    private static final String EVENT = "spot_inpaint";

    /** 模型输入长边。实测 H/W 动态，这里统一把裁剪块长边缩放到 512。 */
    public static final int SIDE = 512;
    /** 单图最多处理簇数（调用方传 <=0 时用这个） */
    public static final int DEFAULT_MAX_CLUSTERS = 8;

    /** 高通残差阈值：0 档。与 PortraitMath.SPOT_TH0 同口径。 */
    public static final int SPOT_TH0 = 18;
    /** 100 档时阈值降到 9（阶段 0 实测 th=9 只遮小斑点时效果干净） */
    public static final int SPOT_TH_DROP = 9;

    /** 皮肤遮罩低于此值不算「确定在皮肤里」（避开脸缘羽化带） */
    public static final int SKIN_MIN = 128;
    /** 保护遮罩达到此值即完全不参与（眼/眉/唇） */
    public static final int PROTECT_MAX = 128;

    /** 长宽比上限：细长条一律当五官边缘 / 发丝丢掉 */
    public static final int ASPECT_MAX = 4;
    /** 填充率下限（百分比）：area*100 >= bw*bh*FILL_MIN_PCT 才算「一团」，弧线/细线不算 */
    public static final int FILL_MIN_PCT = 25;

    /** 修复遮罩膨胀半径下限 / 上限（px） */
    public static final int DILATE_MIN = 2;
    public static final int DILATE_MAX = 4;
    /** 羽化半径（px，在膨胀遮罩【内侧】羽化，遮罩外 alpha 恒为 0） */
    public static final int FEATHER_PX = 2;

    /** 单簇修复遮罩占裁剪块面积超过 1/8 就跳过这一簇（防「整张脸被抹平」） */
    public static final int COVER_NUM = 1;
    public static final int COVER_DEN = 8;

    // ------------------------------------------------------------------
    // 纯 Java 部分（不碰 android，可在 PC 上单测）
    // ------------------------------------------------------------------

    /** 连通域（8 邻域）。坐标是闭区间。 */
    public static final class Blob {
        public final int id;
        public final int x0, y0, x1, y1;
        public final int area;

        Blob(int id, int x0, int y0, int x1, int y1, int area) {
            this.id = id;
            this.x0 = x0; this.y0 = y0; this.x1 = x1; this.y1 = y1;
            this.area = area;
        }

        public int bw() { return x1 - x0 + 1; }
        public int bh() { return y1 - y0 + 1; }
    }

    /** 斑点簇：一簇 = 一批挨得够近的斑点，共用一次裁剪 + 一次推理。 */
    public static final class Cluster {
        /**
         * 簇序号（从 1 起，0 保留给「不属于任何簇」）。
         * 划分阶段先临时存连通域 id，排序截断后<b>改写成与 {@link ClusterPlan#id} 一一对应的最终序号</b>。
         */
        public int idx;
        public int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE;
        public int x1 = -1, y1 = -1;
        /** 簇内斑点像素数 */
        public int area;

        Cluster(int idx) { this.idx = idx; }

        void add(int x, int y) {
            area++;
            if (x < x0) x0 = x;
            if (x > x1) x1 = x;
            if (y < y0) y0 = y;
            if (y > y1) y1 = y;
        }
    }

    /** 簇划分结果。 */
    public static final class ClusterPlan {
        /** 长度 w*h：0 = 不属于任何被选中的簇；>0 = 簇的 idx */
        public final int[] id;
        /** 已按面积降序、已截断到 maxClusters */
        public final Cluster[] clusters;

        ClusterPlan(int[] id, Cluster[] clusters) {
            this.id = id;
            this.clusters = clusters;
        }
    }

    /** 高通半径：按长边 1/160 取（阶段 0 在 640 裁剪块上用的是 4），夹在 3..12。 */
    public static int highpassRadius(int w, int h) {
        int longSide = Math.max(w, h);
        int r = longSide / 160;
        if (r < 3) r = 3;
        if (r > 12) r = 12;
        return r;
    }

    /** 修复遮罩膨胀半径（2~4 px）。 */
    public static int dilateRadius(int r) {
        int d = r / 3;
        if (d < DILATE_MIN) d = DILATE_MIN;
        if (d > DILATE_MAX) d = DILATE_MAX;
        return d;
    }

    /** 簇聚合半径：比膨胀半径大得多，保证不同簇的修复遮罩互不重叠。 */
    public static int clusterRadius(int r) {
        int c = 3 * r;
        return c < 8 ? 8 : c;
    }

    /** 斑点最小面积（去传感器噪点 / 毛孔）。 */
    public static int minArea(int r) {
        int a = r * r / 4;
        return a < 4 ? 4 : a;
    }

    /** 斑点最大面积（超过就不是「斑点」，是阴影 / 色块，整团丢掉）。 */
    public static int maxArea(int r) {
        return 16 * r * r;
    }

    /** 祛斑阈值：随力度线性从 SPOT_TH0 降到 SPOT_TH0 - SPOT_TH_DROP。 */
    public static int spotThreshold(int strength) {
        int s = strength < 0 ? 0 : (strength > 100 ? 100 : strength);
        return SPOT_TH0 - (s * SPOT_TH_DROP) / 100;
    }

    /** BT.601 整数亮度（与 Portrait / HdrLook 同口径）。 */
    public static byte[] lumaOf(int[] argb, int n) {
        byte[] y = new byte[n];
        for (int i = 0; i < n; i++) {
            int v = argb[i];
            int rr = (v >> 16) & 0xFF, gg = (v >> 8) & 0xFF, bb = v & 0xFF;
            y[i] = (byte) ((77 * rr + 150 * gg + 29 * bb) >> 8);
        }
        return y;
    }

    /** 可分离盒式模糊（边缘 clamp，四舍五入），返回新数组，不改 src。 */
    public static byte[] boxBlur(byte[] src, int w, int h, int r) {
        int n = w * h;
        byte[] out = new byte[n];
        if (r < 1) {
            System.arraycopy(src, 0, out, 0, n);
            return out;
        }
        int[] tmp = new int[n];
        int[] pre = new int[w + 1];
        // 横向：前缀和
        for (int y = 0; y < h; y++) {
            int row = y * w;
            pre[0] = 0;
            for (int x = 0; x < w; x++) pre[x + 1] = pre[x] + (src[row + x] & 0xFF);
            for (int x = 0; x < w; x++) {
                int xa = x - r; if (xa < 0) xa = 0;
                int xb = x + r; if (xb > w - 1) xb = w - 1;
                int cnt = xb - xa + 1;
                tmp[row + x] = (pre[xb + 1] - pre[xa] + cnt / 2) / cnt;
            }
        }
        // 纵向：前缀和
        int[] pv = new int[h + 1];
        for (int x = 0; x < w; x++) {
            pv[0] = 0;
            for (int y = 0; y < h; y++) pv[y + 1] = pv[y] + tmp[y * w + x];
            for (int y = 0; y < h; y++) {
                int ya = y - r; if (ya < 0) ya = 0;
                int yb = y + r; if (yb > h - 1) yb = h - 1;
                int cnt = yb - ya + 1;
                out[y * w + x] = (byte) ((pv[yb + 1] - pv[ya] + cnt / 2) / cnt);
            }
        }
        return out;
    }

    /**
     * 候选斑点（未过滤、未膨胀）：皮肤 ROI 内、且不在保护区内、且高通残差 d = Y - 盒式基底 ≤ -阈值。
     * <p>只取【暗】残差：阶段 0 只验证了暗斑口径，亮残差会把皮肤高光一起吃掉，风险大。</p>
     *
     * @return 长度 w*h，255 = 候选
     */
    public static byte[] candidateMask(int[] argb, int w, int h, byte[] skin, byte[] protect, int strength) {
        int n = w * h;
        byte[] y = lumaOf(argb, n);
        byte[] base = boxBlur(y, w, h, highpassRadius(w, h));
        int th = spotThreshold(strength);
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            if (skin == null || (skin[i] & 0xFF) < SKIN_MIN) continue;
            if (protect != null && (protect[i] & 0xFF) >= PROTECT_MAX) continue;
            int d = (y[i] & 0xFF) - (base[i] & 0xFF);
            if (d <= -th) out[i] = (byte) 255;
        }
        return out;
    }

    /**
     * 8 邻域连通域标记（迭代 BFS，不用递归，避免深色大块爆栈）。
     *
     * @param labelsOrNull 传非 null 时写入标签（0 = 背景，>0 = Blob.id）；传 null 则只返回统计
     */
    public static Blob[] findBlobs(byte[] bin, int w, int h, int[] labelsOrNull) {
        int n = w * h;
        int[] labels = labelsOrNull != null ? labelsOrNull : new int[n];
        if (labelsOrNull != null) Arrays.fill(labels, 0);
        List<Blob> out = new ArrayList<Blob>();
        int[] stack = new int[n];
        for (int i = 0; i < n; i++) {
            if ((bin[i] & 0xFF) == 0 || labels[i] != 0) continue;
            int id = out.size() + 1;
            int sp = 0;
            stack[sp++] = i;
            labels[i] = id;
            int x0 = i % w, x1 = x0, y0 = i / w, y1 = y0, area = 0;
            while (sp > 0) {
                int p = stack[--sp];
                int px = p % w, py = p / w;
                area++;
                if (px < x0) x0 = px;
                if (px > x1) x1 = px;
                if (py < y0) y0 = py;
                if (py > y1) y1 = py;
                for (int dy = -1; dy <= 1; dy++) {
                    int ny = py + dy;
                    if (ny < 0 || ny >= h) continue;
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int nx = px + dx;
                        if (nx < 0 || nx >= w) continue;
                        int q = ny * w + nx;
                        if ((bin[q] & 0xFF) == 0 || labels[q] != 0) continue;
                        labels[q] = id;
                        stack[sp++] = q;
                    }
                }
            }
            out.add(new Blob(id, x0, y0, x1, y1, area));
        }
        return out.toArray(new Blob[0]);
    }

    /**
     * 一个连通域算不算「斑点」：
     * 面积太小（噪点）/ 太大（阴影色块）/ 太细长（五官边缘、发丝）/ 填充率太低（弧线细线）都丢。
     */
    public static boolean keepBlob(Blob b, int r) {
        if (b.area < minArea(r)) return false;
        if (b.area > maxArea(r)) return false;
        int bw = b.bw(), bh = b.bh();
        int mx = Math.max(bw, bh), mn = Math.min(bw, bh);
        if (mn <= 0) return false;
        if (mx > ASPECT_MAX * mn) return false;
        if (b.area * 100L < (long) bw * bh * FILL_MIN_PCT) return false;
        return true;
    }

    /** 按 {@link #keepBlob} 过滤连通域，返回只保留合格斑点的新数组（255 = 斑点）。 */
    public static byte[] filterBlobs(byte[] bin, int w, int h, int r) {
        int n = w * h;
        int[] labels = new int[n];
        Blob[] blobs = findBlobs(bin, w, h, labels);
        boolean[] keep = new boolean[blobs.length + 1];
        for (int i = 0; i < blobs.length; i++) keep[blobs[i].id] = keepBlob(blobs[i], r);
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            int id = labels[i];
            if (id > 0 && keep[id]) out[i] = (byte) 255;
        }
        return out;
    }

    /** 可分离最大值膨胀（0/255 掩码），返回新数组。 */
    public static byte[] dilate(byte[] bin, int w, int h, int r) {
        int n = w * h;
        if (r < 1) {
            byte[] cp = new byte[n];
            System.arraycopy(bin, 0, cp, 0, n);
            return cp;
        }
        byte[] tmp = new byte[n];
        byte[] out = new byte[n];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int xa = x - r; if (xa < 0) xa = 0;
                int xb = x + r; if (xb > w - 1) xb = w - 1;
                byte m = 0;
                for (int k = xa; k <= xb; k++) {
                    if (bin[row + k] != 0) { m = (byte) 255; break; }
                }
                tmp[row + x] = m;
            }
        }
        for (int y = 0; y < h; y++) {
            int ya = y - r; if (ya < 0) ya = 0;
            int yb = y + r; if (yb > h - 1) yb = h - 1;
            for (int x = 0; x < w; x++) {
                byte m = 0;
                for (int k = ya; k <= yb; k++) {
                    if (tmp[k * w + x] != 0) { m = (byte) 255; break; }
                }
                out[y * w + x] = m;
            }
        }
        return out;
    }

    /**
     * 把斑点聚成簇：先把斑点图膨胀到「簇半径」再取连通域，每个连通域 = 一簇，
     * 簇的包围盒/面积按<b>原始斑点像素</b>统计。
     *
     * @param maxClusters <=0 表示不截断；>0 时按面积降序只留前 N 簇
     */
    public static ClusterPlan planClusters(byte[] accepted, int w, int h, int r, int maxClusters) {
        int n = w * h;
        byte[] seed = dilate(accepted, w, h, clusterRadius(r));
        int[] seedLabels = new int[n];
        Blob[] blobs = findBlobs(seed, w, h, seedLabels);
        Cluster[] all = new Cluster[blobs.length];
        for (int i = 0; i < blobs.length; i++) all[i] = new Cluster(blobs[i].id);
        for (int i = 0; i < n; i++) {
            if ((accepted[i] & 0xFF) == 0) continue;
            int id = seedLabels[i];
            if (id <= 0 || id > all.length) continue;
            all[id - 1].add(i % w, i / w);
        }
        List<Cluster> list = new ArrayList<Cluster>();
        for (int i = 0; i < all.length; i++) {
            if (all[i].area > 0) list.add(all[i]);
        }
        Collections.sort(list, new Comparator<Cluster>() {
            public int compare(Cluster a, Cluster b) {
                if (a.area != b.area) return b.area - a.area;      // 面积降序
                return a.idx - b.idx;                              // 面积相同按序号，保证结果稳定
            }
        });
        if (maxClusters > 0 && list.size() > maxClusters) {
            list = new ArrayList<Cluster>(list.subList(0, maxClusters));
        }
        int[] remap = new int[blobs.length + 1];
        Cluster[] clusters = new Cluster[list.size()];
        for (int i = 0; i < list.size(); i++) {
            Cluster c = list.get(i);
            int blobId = c.idx;
            c.idx = i + 1;                 // 改写成最终序号，ClusterPlan.id 里存的就是它
            clusters[i] = c;
            remap[blobId] = i + 1;
        }
        int[] id = new int[n];
        for (int i = 0; i < n; i++) {
            if ((accepted[i] & 0xFF) == 0) continue;
            int lab = seedLabels[i];
            if (lab > 0 && lab < remap.length) id[i] = remap[lab];
        }
        return new ClusterPlan(id, clusters);
    }

    /**
     * 模型输入尺寸：长边一律缩放到 {@code target}（不足则上采样，超过则缩小），短边按比例、至少 8。
     *
     * @return {宽, 高}
     */
    public static int[] scaledSize(int w, int h, int target) {
        if (w <= 0 || h <= 0) return new int[] { target, target };
        int longSide = Math.max(w, h);
        int nw, nh;
        if (w >= h) {
            nw = target;
            nh = (int) Math.round((double) h * target / longSide);
        } else {
            nh = target;
            nw = (int) Math.round((double) w * target / longSide);
        }
        if (nw < 8) nw = 8;
        if (nh < 8) nh = 8;
        if (nw > target) nw = target;
        if (nh > target) nh = target;
        return new int[] { nw, nh };
    }

    /** ARGB 双线性缩放（与 DepthFlash.resize 同写法，逐通道插值）。 */
    public static int[] resizeArgb(int[] src, int sw, int sh, int dw, int dh) {
        int[] out = new int[dw * dh];
        final float fx = (float) (sw - 1) / Math.max(1, dw - 1);
        final float fy = (float) (sh - 1) / Math.max(1, dh - 1);
        for (int y = 0; y < dh; y++) {
            float sy = y * fy;
            int y0 = (int) sy;
            int y1 = Math.min(sh - 1, y0 + 1);
            float wy = sy - y0;
            int r0 = y0 * sw, r1 = y1 * sw, dst = y * dw;
            for (int x = 0; x < dw; x++) {
                float sx = x * fx;
                int x0 = (int) sx;
                int x1 = Math.min(sw - 1, x0 + 1);
                float wx = sx - x0;
                int a00 = src[r0 + x0], a01 = src[r0 + x1], a10 = src[r1 + x0], a11 = src[r1 + x1];
                int out0 = 0;
                for (int ch = 0; ch < 3; ch++) {
                    int sh8 = ch * 8;
                    float p00 = (a00 >> sh8) & 0xFF, p01 = (a01 >> sh8) & 0xFF;
                    float p10 = (a10 >> sh8) & 0xFF, p11 = (a11 >> sh8) & 0xFF;
                    float t = (p00 * (1 - wx) + p01 * wx) * (1 - wy) + (p10 * (1 - wx) + p11 * wx) * wy;
                    int v = (int) (t + 0.5f);
                    if (v < 0) v = 0;
                    if (v > 255) v = 255;
                    out0 |= (v << sh8);
                }
                out[dst + x] = 0xFF000000 | out0;
            }
        }
        return out;
    }

    /** 单通道掩码双线性缩放，返回 0..255 的原始插值值（阈值化由调用方做）。 */
    public static byte[] resizeMask(byte[] src, int sw, int sh, int dw, int dh) {
        byte[] out = new byte[dw * dh];
        final float fx = (float) (sw - 1) / Math.max(1, dw - 1);
        final float fy = (float) (sh - 1) / Math.max(1, dh - 1);
        for (int y = 0; y < dh; y++) {
            float sy = y * fy;
            int y0 = (int) sy;
            int y1 = Math.min(sh - 1, y0 + 1);
            float wy = sy - y0;
            int r0 = y0 * sw, r1 = y1 * sw, dst = y * dw;
            for (int x = 0; x < dw; x++) {
                float sx = x * fx;
                int x0 = (int) sx;
                int x1 = Math.min(sw - 1, x0 + 1);
                float wx = sx - x0;
                float a = (src[r0 + x0] & 0xFF) * (1 - wx) + (src[r0 + x1] & 0xFF) * wx;
                float b = (src[r1 + x0] & 0xFF) * (1 - wx) + (src[r1 + x1] & 0xFF) * wx;
                int v = (int) (a * (1 - wy) + b * wy + 0.5f);
                if (v < 0) v = 0;
                if (v > 255) v = 255;
                out[dst + x] = (byte) v;
            }
        }
        return out;
    }

    /** ARGB → CHW uint8（模型输入布局，RGB 顺序，0..255 直喂）。 */
    public static byte[] toChw(int[] argb, int w, int h) {
        int n = w * h;
        byte[] out = new byte[n * 3];
        for (int i = 0; i < n; i++) {
            int v = argb[i];
            out[i] = (byte) ((v >> 16) & 0xFF);
            out[n + i] = (byte) ((v >> 8) & 0xFF);
            out[2 * n + i] = (byte) (v & 0xFF);
        }
        return out;
    }

    /** CHW uint8 → ARGB（不透明）。 */
    public static int[] fromChw(byte[] chw, int w, int h) {
        int n = w * h;
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            out[i] = 0xFF000000
                    | ((chw[i] & 0xFF) << 16)
                    | ((chw[n + i] & 0xFF) << 8)
                    | (chw[2 * n + i] & 0xFF);
        }
        return out;
    }

    /**
     * 修复遮罩 → 混合 alpha（裁剪块坐标系）。
     *
     * <p>先对膨胀遮罩做半径 feather 的盒式模糊，再<b>与遮罩本身取 min</b> ——
     * 保证遮罩外 alpha 恒为 0（模型会改遮罩外像素，这是阶段 0 实测的硬伤），
     * 羽化只发生在遮罩内侧的过渡带里。最后乘皮肤遮罩 ×（1 - 保护）× 力度。</p>
     *
     * @param repair  裁剪块内的膨胀修复遮罩（255 = 要替换）
     * @param imgW    原图宽（用来把裁剪块坐标换回原图坐标取 skin / protect）
     * @param kQ8     力度（0..256）
     * @return 长度 pw*ph 的 alpha（0..255）
     */
    public static byte[] featherAlpha(byte[] repair, int pw, int ph, int feather,
                                      byte[] skin, byte[] protect, int imgW, int x0, int y0, int kQ8) {
        byte[] blur = boxBlur(repair, pw, ph, feather);
        byte[] out = new byte[pw * ph];
        for (int yy = 0; yy < ph; yy++) {
            int gy = y0 + yy;
            for (int xx = 0; xx < pw; xx++) {
                int i = yy * pw + xx;
                int rv = repair[i] & 0xFF;
                if (rv == 0) continue;                        // 遮罩外恒 0
                int a = Math.min(blur[i] & 0xFF, rv);
                int g = gy * imgW + (x0 + xx);
                int sk = (skin == null) ? 255 : (skin[g] & 0xFF);
                int pr = (protect == null) ? 0 : (protect[g] & 0xFF);
                a = a * sk >> 8;                              // 皮肤遮罩
                a = a * (256 - pr) >> 8;                      // mask × (1 - protect)，与 Portrait 同口径
                a = a * kQ8 >> 8;                             // 力度
                if (a < 0) a = 0;
                if (a > 255) a = 255;
                out[i] = (byte) a;
            }
        }
        return out;
    }

    /**
     * 按 alpha 把 patch 混进 dst（dst 原地改）。alpha = 0 的像素一个字节都不动。
     *
     * @param dst  目标整图（长度 imgW*imgH）
     * @param x0,y0 patch 在整图里的左上角
     */
    public static void pasteBlended(int[] dst, int imgW, int imgH, int x0, int y0,
                                    int[] patch, int pw, int ph, byte[] alpha) {
        for (int yy = 0; yy < ph; yy++) {
            int gy = y0 + yy;
            if (gy < 0 || gy >= imgH) continue;
            for (int xx = 0; xx < pw; xx++) {
                int gx = x0 + xx;
                if (gx < 0 || gx >= imgW) continue;
                int a = alpha[yy * pw + xx] & 0xFF;
                if (a == 0) continue;
                int o = dst[gy * imgW + gx];
                int p = patch[yy * pw + xx];
                int r = (o >> 16) & 0xFF, g = (o >> 8) & 0xFF, b = o & 0xFF;
                int pr = (p >> 16) & 0xFF, pg = (p >> 8) & 0xFF, pb = p & 0xFF;
                int nr = r + (((pr - r) * a + 127) / 255);
                int ng = g + (((pg - g) * a + 127) / 255);
                int nb = b + (((pb - b) * a + 127) / 255);
                dst[gy * imgW + gx] = 0xFF000000 | (nr << 16) | (ng << 8) | nb;
            }
        }
    }

    // ------------------------------------------------------------------
    // 对外 API
    // ------------------------------------------------------------------

    private static final Object LOCK = new Object();
    private static Object session;
    private static String lastErr = "";

    private static Object env;
    private static Object uint8Type;
    private static java.lang.reflect.Method mCreateTensor;
    private static java.lang.reflect.Method mRun;
    private static java.lang.reflect.Method mResultGet;
    private static java.lang.reflect.Method mOptGet;
    private static java.lang.reflect.Method mGetByteBuffer;
    private static java.lang.reflect.Method mCloseTensor;
    private static java.lang.reflect.Method mCloseResult;

    private SpotInpaint() { }

    /** 模型是否可用（已下载 + 校验通过 + 能建会话）。会缓存会话，重复调用不重复建。 */
    public static boolean available(Context ctx) {
        if (ctx == null) return false;
        return ensure(ctx);
    }

    /** 状态文案（给日志 / 界面用）。 */
    public static String status() {
        synchronized (LOCK) {
            if (session != null) return "OK（SpotInpaint · " + MODEL + "）";
            return "不可用：" + (lastErr.isEmpty() ? "尚未初始化" : lastErr);
        }
    }

    /** 释放会话（换图 / 页面销毁时调用；不调用也不会崩，只是占着内存）。 */
    public static void release() {
        synchronized (LOCK) {
            Object s = session;
            session = null;
            if (s == null) return;
            try {
                java.lang.reflect.Method m = s.getClass().getMethod("close");
                m.invoke(s);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * AI 祛痘祛斑。
     *
     * @param src         工作分辨率位图（ARGB_8888），只读，不得被改写
     * @param skin        皮肤遮罩（长度 w*h，0..255），只在 >0 处找斑点
     * @param protect     保护遮罩（长度 w*h，0..255），眼/眉/唇，不参与；可传 null
     * @param strength    0..100，0 = 不处理
     * @param maxClusters 单图最多处理簇数（传 <=0 用默认 8）
     * @return 处理后的新位图；未启用/模型不可用/失败/没找到斑点返回 null（调用方回落旧算法）
     */
    public static Bitmap apply(Context ctx, Bitmap src, byte[] skin, byte[] protect,
                               int strength, int maxClusters) {
        if (ctx == null || src == null) return null;
        final int st = strength < 0 ? 0 : (strength > 100 ? 100 : strength);
        if (st <= 0) {
            event(ctx, "skip", "强度为 0，未启用 AI 祛痘");
            return null;
        }
        final int w = src.getWidth(), h = src.getHeight();
        if (w < 16 || h < 16) {
            event(ctx, "skip", "图片过小：" + w + "×" + h);
            return null;
        }
        final int n = w * h;
        if (skin == null || skin.length < n) {
            event(ctx, "fail", "皮肤遮罩缺失或长度不符");
            return null;
        }
        final byte[] prot;
        if (protect == null) {
            prot = null;
        } else if (protect.length >= n) {
            prot = protect;
        } else {
            event(ctx, "fail", "保护遮罩长度不符");
            return null;
        }
        final int mc = maxClusters > 0 ? maxClusters : DEFAULT_MAX_CLUSTERS;
        if (!ensure(ctx)) return null;

        final long t0 = System.currentTimeMillis();
        final int[] px = new int[n];
        try {
            src.getPixels(px, 0, w, 0, 0, w, h);
        } catch (Throwable t) {
            event(ctx, "fail", "读取位图像素失败：" + t);
            return null;
        }

        // ---- 1) 遮罩：候选 → 连通域过滤 → 簇 ----
        final int r = highpassRadius(w, h);
        final byte[] cand = candidateMask(px, w, h, skin, prot, st);
        final byte[] accepted = filterBlobs(cand, w, h, r);
        final ClusterPlan plan = planClusters(accepted, w, h, r, mc);
        if (plan.clusters.length == 0) {
            event(ctx, "no_spot", "皮肤 ROI 内没找到可处理的斑点（阈值 " + spotThreshold(st) + "）");
            return null;
        }

        // ---- 2) 逐簇：裁剪 → 缩放到 512 → 推理 → 只在膨胀遮罩内回贴 ----
        final int[] out = px.clone();
        final int dr = dilateRadius(r);
        final int pad = Math.max(16, 4 * r);
        final int kQ8 = st * 256 / 100;
        int done = 0, skipped = 0;
        for (int ci = 0; ci < plan.clusters.length; ci++) {
            Cluster c = plan.clusters[ci];
            int cx0 = Math.max(0, c.x0 - pad), cy0 = Math.max(0, c.y0 - pad);
            int cx1 = Math.min(w - 1, c.x1 + pad), cy1 = Math.min(h - 1, c.y1 + pad);
            int pw = cx1 - cx0 + 1, ph = cy1 - cy0 + 1;
            if (pw < 8 || ph < 8) { skipped++; continue; }

            int[] crop = new int[pw * ph];
            byte[] repair = new byte[pw * ph];
            for (int yy = 0; yy < ph; yy++) {
                int grow = (cy0 + yy) * w + cx0;
                int lrow = yy * pw;
                for (int xx = 0; xx < pw; xx++) {
                    crop[lrow + xx] = px[grow + xx];
                    if (plan.id[grow + xx] == c.idx) repair[lrow + xx] = (byte) 255;
                }
            }
            byte[] rep = dilate(repair, pw, ph, dr);

            // 覆盖占比守卫：遮罩太大就跳过这一簇，绝不把整片皮肤交给模型重绘
            int cover = 0;
            for (int i = 0; i < rep.length; i++) if (rep[i] != 0) cover++;
            if ((long) cover * COVER_DEN > (long) pw * ph * COVER_NUM) {
                skipped++;
                continue;
            }

            int[] sz = scaledSize(pw, ph, SIDE);
            int mw = sz[0], mh = sz[1];
            int[] imgS = resizeArgb(crop, pw, ph, mw, mh);
            byte[] mS = resizeMask(rep, pw, ph, mw, mh);
            byte[] imgChw = toChw(imgS, mw, mh);
            // 模型遮罩极性：255 = 保留，0 = 要修复（阶段 0 实测）
            byte[] maskChw = new byte[mw * mh];
            for (int i = 0; i < maskChw.length; i++) {
                maskChw[i] = ((mS[i] & 0xFF) >= 128) ? (byte) 0 : (byte) 255;
            }

            byte[] resChw;
            try {
                resChw = infer(imgChw, maskChw, mw, mh);
            } catch (Throwable t) {
                Throwable cause = t;
                if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) {
                    cause = t.getCause();
                }
                event(ctx, "infer_fail", "推理失败（簇 " + (ci + 1) + "/" + plan.clusters.length + "）："
                        + cause.getClass().getSimpleName() + ": " + cause.getMessage());
                return null;
            }

            int[] patchS = fromChw(resChw, mw, mh);
            int[] patch = resizeArgb(patchS, mw, mh, pw, ph);
            byte[] alpha = featherAlpha(rep, pw, ph, FEATHER_PX, skin, prot, w, cx0, cy0, kQ8);
            pasteBlended(out, w, h, cx0, cy0, patch, pw, ph, alpha);
            done++;
        }

        if (done == 0) {
            event(ctx, "no_spot", "共 " + plan.clusters.length + " 簇，但全部被跳过（遮罩占比过高或裁剪块过小）");
            return null;
        }

        Bitmap result;
        try {
            result = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            event(ctx, "fail", "生成结果位图失败：" + t);
            return null;
        }
        event(ctx, "ok", "处理 " + done + " 簇，跳过 " + skipped + " 簇，耗时 "
                + (System.currentTimeMillis() - t0) + "ms（阈值 " + spotThreshold(st) + "）");
        return result;
    }

    // ------------------------------------------------------------------
    // 会话与推理（反射调 ORT）
    // ------------------------------------------------------------------

    /** 会话是否就绪（缓存）；失败原因记 run-log，允许之后重试（模型可能稍后才下载完）。 */
    private static boolean ensure(Context ctx) {
        synchronized (LOCK) {
            if (session != null) return true;
            if (!ModelStore.has(ctx, MODEL)) {
                lastErr = "模型未下载或清单未回填：" + MODEL;
                event(ctx, "unavailable", lastErr);
                return false;
            }
            try {
                initReflection();
                session = ModelStore.createSession(ctx, MODEL);
                lastErr = "";
                return true;
            } catch (Throwable t) {
                Throwable cause = t;
                if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) {
                    cause = t.getCause();
                }
                lastErr = cause.getClass().getSimpleName() + ": " + cause.getMessage();
                session = null;
                event(ctx, "session_fail", "建会话失败：" + lastErr);
                return false;
            }
        }
    }

    /**
     * 反射取 ORT 的方法句柄。
     *
     * <p>uint8 张量的创建方式（javap 查证）：
     * {@code public static OnnxTensor createTensor(OrtEnvironment, ByteBuffer, long[], OnnxJavaType)}，
     * 第四个参数必须是 {@code OnnxJavaType.UINT8}（3 参数的 ByteBuffer 重载默认按 INT8 解释，
     * 本模型会直接报错）。缓冲区用 direct + nativeOrder，填满后 flip()（prepareBuffer 按 remaining() 计字节数）。</p>
     */
    private static void initReflection() throws Exception {
        if (mCreateTensor != null) return;
        Class<?> cEnv = Class.forName("ai.onnxruntime.OrtEnvironment");
        Class<?> cType = Class.forName("ai.onnxruntime.OnnxJavaType");
        Class<?> cTensor = Class.forName("ai.onnxruntime.OnnxTensor");
        Class<?> cSess = Class.forName("ai.onnxruntime.OrtSession");
        Class<?> cResult = Class.forName("ai.onnxruntime.OrtSession$Result");
        env = cEnv.getMethod("getEnvironment").invoke(null);
        uint8Type = cType.getField("UINT8").get(null);
        mCreateTensor = cTensor.getMethod("createTensor", cEnv, ByteBuffer.class, long[].class, cType);
        mRun = cSess.getMethod("run", Map.class);
        mResultGet = cResult.getMethod("get", String.class);
        mOptGet = Class.forName("java.util.Optional").getMethod("get");
        mGetByteBuffer = cTensor.getMethod("getByteBuffer");
        mCloseTensor = cTensor.getMethod("close");
        mCloseResult = cResult.getMethod("close");
    }

    /**
     * 跑一次推理。
     *
     * @param imgChw  长度 3*mw*mh，RGB / CHW / 0..255 直喂
     * @param maskChw 长度 mw*mh，255 = 保留，0 = 要修复
     * @return 长度 3*mw*mh 的 CHW 结果
     */
    /** 已有模型才使用；不会因为一次手动涂抹自动下载。 */
    public static boolean repairPatch(Context ctx, int[] crop, int w, int h, byte[] repair) {
        if(w<16 || h<16 || crop.length!=w*h || repair.length!=w*h || !ensure(ctx))return false;
        try {
            int[] size=scaledSize(w,h,SIDE);int mw=size[0],mh=size[1];
            int[] down=resizeArgb(crop,w,h,mw,mh);
            byte[] alpha=resizeMask(repair,w,h,mw,mh);
            for(int i=0;i<alpha.length;i++)alpha[i]=(alpha[i]&255)>=128?(byte)0:(byte)255;
            byte[] restored=infer(toChw(down,mw,mh),alpha,mw,mh);
            int[] patch=resizeArgb(fromChw(restored,mw,mh),mw,mh,w,h);
            System.arraycopy(patch,0,crop,0,crop.length);return true;
        }catch(Exception e){return false;}
    }

    private static byte[] infer(byte[] imgChw, byte[] maskChw, int mw, int mh) throws Exception {
        Object sess;
        synchronized (LOCK) {
            sess = session;
        }
        if (sess == null) throw new IllegalStateException("会话未就绪");

        ByteBuffer ib = ByteBuffer.allocateDirect(imgChw.length).order(ByteOrder.nativeOrder());
        ib.put(imgChw);
        ib.flip();
        ByteBuffer mb = ByteBuffer.allocateDirect(maskChw.length).order(ByteOrder.nativeOrder());
        mb.put(maskChw);
        mb.flip();

        Object tImg = null, tMask = null, result = null;
        try {
            tImg = mCreateTensor.invoke(null, env, ib, new long[] { 1, 3, mh, mw }, uint8Type);
            tMask = mCreateTensor.invoke(null, env, mb, new long[] { 1, 1, mh, mw }, uint8Type);
            Map<String, Object> feeds = new HashMap<String, Object>();
            feeds.put("image", tImg);
            feeds.put("mask", tMask);
            result = mRun.invoke(sess, feeds);
            Object opt = mResultGet.invoke(result, "result");
            Object tensor = mOptGet.invoke(opt);
            ByteBuffer ob = (ByteBuffer) mGetByteBuffer.invoke(tensor);
            int need = 3 * mw * mh;
            if (ob == null || ob.capacity() < need) {
                throw new IllegalStateException("输出尺寸不符：期望 " + need + " 字节，实际 "
                        + (ob == null ? -1 : ob.capacity()));
            }
            byte[] out = new byte[need];
            for (int i = 0; i < need; i++) out[i] = ob.get(i);
            return out;
        } finally {
            closeQuietly(mCloseResult, result);
            closeQuietly(mCloseTensor, tImg);
            closeQuietly(mCloseTensor, tMask);
        }
    }

    private static void closeQuietly(java.lang.reflect.Method m, Object target) {
        if (m == null || target == null) return;
        try { m.invoke(target); } catch (Throwable ignored) { }
    }

    /** 记一条 run-log 事件（写不进去不能影响主流程）。 */
    private static void event(Context ctx, String result, String note) {
        try {
            JSONObject o = new JSONObject();
            o.put("model", MODEL);
            o.put("result", result);
            if (note != null) o.put("note", note);
            RunLog.appendEvent(ctx, EVENT, o);
        } catch (Throwable ignored) {
        }
        try {
            Log.d(TAG, result + " " + (note == null ? "" : note));
        } catch (Throwable ignored) {
        }
    }
}