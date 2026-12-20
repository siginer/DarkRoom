import com.fish.lumixhdr.Relight;

import java.util.Random;

/**
 * Relight 纯 Java 单测（不依赖 Android / JUnit）：javac + java 直接跑。
 *
 * 编译运行：
 *   javac -nowarn -encoding UTF-8 -source 8 -target 8 -d <out> \
 *       src/com/fish/lumixhdr/Relight.java tests/RelightTest.java
 *   java -cp <out> RelightTest
 *
 * 覆盖：参数默认全 0 / 未启用恒等（逐字节）、颜色口径与 DepthFlash 对点一致、
 * 法线归一化、光位左右上下方向、主光强度单调、高光只在受光方向、AO 只压暗凹陷、
 * 交界与噪声守卫、极端参数不出界、耗时基线。
 */
public final class RelightTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        paramsAndDefaults();
        identityWhenOff();
        colorMathMatchesDepthFlash();
        normals();
        lightDirection();
        keyMonotonic();
        specOnlyOnLitSide();
        aoOnlyDarkensPits();
        guards();
        extremeBounds();
        performance();
        System.out.println("RelightTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    // ---------------- 工具 ----------------

    private static void check(boolean ok, String what) {
        if (ok) { pass++; } else { fail++; System.out.println("  失败: " + what); }
    }

    private static int r(int v) { return (v >> 16) & 0xFF; }
    private static int g(int v) { return (v >> 8) & 0xFF; }
    private static int b(int v) { return v & 0xFF; }
    private static int a(int v) { return (v >>> 24) & 0xFF; }

    private static int[] params(int lx, int ly, int key, int spec, int ao, int amb) {
        int[] p = new int[Relight.COUNT];
        p[Relight.P_LX] = lx;
        p[Relight.P_LY] = ly;
        p[Relight.P_KEY] = key;
        p[Relight.P_SPEC] = spec;
        p[Relight.P_AO] = ao;
        p[Relight.P_AMBIENT] = amb;
        return p;
    }

    /**
     * 抛物面凸起（amp>0）或凹陷（amp<0）：base + amp*(1 - d²/R²)，超出半径为 base。
     * into != null 时在原数组上「叠加」delta（用于同一张图上放多个凸起/凹陷）。
     */
    private static float[] bump(int w, int h, int cx, int cy, int R, float base, float amp, float[] into) {
        float[] d = (into != null) ? into : new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float dx = x - cx, dy = y - cy;
                float t = 1f - (dx * dx + dy * dy) / (float) (R * R);
                float v = (t > 0f) ? amp * t : 0f;
                d[y * w + x] = (into != null) ? (d[y * w + x] + v) : (base + v);
            }
        }
        return d;
    }

    private static float[] flat(int w, int h, float v) {
        float[] d = new float[w * h];
        for (int i = 0; i < d.length; i++) d[i] = v;
        return d;
    }

    // ---- DepthFlash 的颜色口径（单测内独立复刻，用来对点验证） ----

    private static float refS2L(int i) {
        float c = i / 255f;
        return (c <= 0.04045f) ? (c / 12.92f) : (float) Math.pow((c + 0.055f) / 1.055f, 2.4);
    }

    private static float refKnee(float v) {
        final float K = 0.78f;
        if (v <= K) return v;
        float k = v - K;
        return K + k / (1f + k * 2.5f);
    }

    private static int refLin2srgb(float v) {
        if (v <= 0f) return 0;
        if (v >= 1f) return 255;
        float s = (v <= 0.0031308f) ? (v * 12.92f) : (1.055f * (float) Math.pow(v, 1.0 / 2.4) - 0.055f);
        int i = Math.round(s * 255f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    // ---------------- 用例 ----------------

    private static void paramsAndDefaults() {
        int[] d = Relight.defaults();
        boolean allZero = d != null && d.length == Relight.COUNT;
        if (allZero) for (int v : d) if (v != 0) allZero = false;
        check(allZero, "defaults() 应当是长度 COUNT 的全 0 数组");
        check(Relight.isOff(Relight.defaults()), "默认参数必须判定为未启用");
        check(Relight.isOff(null), "null 参数必须判定为未启用");
        check(Relight.isOff(new int[3]), "长度不足的参数必须判定为未启用");
        check(!Relight.isOff(params(0, 0, 0, 0, 0, 1)), "任一项非 0 就不能算未启用");
        check(Relight.NAMES != null && Relight.NAMES.length == Relight.COUNT, "NAMES 长度应当等于 COUNT");
        float[] depth = bump(64, 64, 32, 32, 20, 0.5f, 0.4f, null);
        check(Relight.buildField(depth, 64, 64, Relight.defaults(), 0.5f) == null,
                "未启用时 buildField 必须返回 null");
    }

    private static void identityWhenOff() {
        Random rnd = new Random(7);
        final int w = 64, h = 64;
        int[] px = new int[w * h];
        for (int i = 0; i < px.length; i++) {
            px[i] = (rnd.nextInt(256) << 24) | (rnd.nextInt(256) << 16)
                    | (rnd.nextInt(256) << 8) | rnd.nextInt(256);
        }
        int[] before = px.clone();
        float[] depth = bump(w, h, 32, 32, 20, 0.5f, 0.4f, null);
        Relight.Field f = Relight.buildField(depth, w, h, Relight.defaults(), 0.5f);
        Relight.applyBand(px, w, h, 0, f, w, h);
        boolean same = true;
        for (int i = 0; i < px.length; i++) if (px[i] != before[i]) same = false;
        check(same, "参数全 0（field=null）时输出必须逐字节相同");

        // 只动光位、不给任何光强：场是「中性场」，applyBand 仍必须逐字节不变
        int[] px2 = before.clone();
        Relight.Field neutral = Relight.buildField(depth, w, h, params(-60, 40, 0, 0, 0, 0), 0.5f);
        boolean neutralField = neutral != null;
        if (neutralField) {
            for (int i = 0; i < neutral.mul.length; i++) {
                if (neutral.mul[i] != 1f || neutral.add[i] != 0f) neutralField = false;
            }
        }
        check(neutralField, "只有光位、没有光强时光照场必须处处中性（mul=1, add=0）");
        Relight.applyBand(px2, w, h, 0, neutral, w, h);
        boolean same2 = true;
        for (int i = 0; i < px2.length; i++) if (px2[i] != before[i]) same2 = false;
        check(same2, "中性场 applyBand 必须逐字节不变");

        // 模拟调用方：256 行条带循环，全 0 参数下整图逐字节不变
        final int W = 300, H = 200;
        int[] img = new int[W * H];
        for (int i = 0; i < img.length; i++) {
            img[i] = (rnd.nextInt(256) << 24) | (rnd.nextInt(256) << 16)
                    | (rnd.nextInt(256) << 8) | rnd.nextInt(256);
        }
        int[] imgBefore = img.clone();
        float[] dep = bump(W, H, 150, 100, 60, 0.5f, 0.4f, null);
        Relight.Field off = Relight.buildField(dep, W, H, Relight.defaults(), 0.5f);
        for (int y0 = 0; y0 < H; y0 += 256) {
            int rows = Math.min(256, H - y0);
            int[] band = new int[W * rows];
            System.arraycopy(img, y0 * W, band, 0, W * rows);
            Relight.applyBand(band, W, rows, y0, off, W, H);
            System.arraycopy(band, 0, img, y0 * W, W * rows);
        }
        boolean same3 = true;
        for (int i = 0; i < img.length; i++) if (img[i] != imgBefore[i]) same3 = false;
        check(same3, "256 行条带循环 + 全 0 参数：整图必须逐字节不变");
    }

    private static void colorMathMatchesDepthFlash() {
        boolean s2l = true;
        for (int i = 0; i < 256; i++) {
            if (Relight.srgb2lin(i) != refS2L(i)) s2l = false;
        }
        check(s2l, "sRGB→线性查表必须与 DepthFlash 逐点一致");

        float[] kv = {0f, 0.001f, 0.5f, 0.78f, 0.7800001f, 0.79f, 1f, 2f, 5f, 100f};
        boolean kn = true;
        for (float v : kv) if (Relight.knee(v) != refKnee(v)) kn = false;
        check(kn, "knee 必须与 DepthFlash 逐点一致");

        float[] lv = {0f, 0.001f, 0.0031308f, 0.01f, 0.2f, 0.5f, 0.78f, 1f, 1.5f, -1f};
        boolean l2s = true;
        for (float v : lv) if (Relight.lin2srgb(v) != refLin2srgb(v)) l2s = false;
        check(l2s, "线性→sRGB 必须与 DepthFlash 逐点一致");

        // 端到端：lin = S2L[c]*mul + add → knee → sRGB，与参考实现逐像素比对
        Random rnd = new Random(21);
        final int w = 8, h = 8;
        Relight.Field f = new Relight.Field(w, h);
        for (int i = 0; i < f.mul.length; i++) { f.mul[i] = 1.5f; f.add[i] = 0.1f; }
        int[] px = new int[w * h];
        for (int i = 0; i < px.length; i++) {
            px[i] = (rnd.nextInt(256) << 24) | (rnd.nextInt(256) << 16)
                    | (rnd.nextInt(256) << 8) | rnd.nextInt(256);
        }
        int[] before = px.clone();
        Relight.applyBand(px, w, h, 0, f, w, h);
        boolean e2e = true;
        for (int i = 0; i < px.length; i++) {
            int c = before[i];
            int er = refLin2srgb(refKnee(refS2L((c >> 16) & 0xFF) * 1.5f + 0.1f));
            int eg = refLin2srgb(refKnee(refS2L((c >> 8) & 0xFF) * 1.5f + 0.1f));
            int eb = refLin2srgb(refKnee(refS2L(c & 0xFF) * 1.5f + 0.1f));
            if (r(px[i]) != er || g(px[i]) != eg || b(px[i]) != eb || a(px[i]) != a(c)) e2e = false;
        }
        check(e2e, "applyBand 的线性域合成必须与 DepthFlash 口径逐像素一致（含 alpha 保留）");
    }

    private static void normals() {
        final int w = 32, h = 32;
        float[] nr = Relight.normals(flat(w, h, 0.5f), w, h);
        boolean flatOk = nr != null && nr.length == w * h * 3;
        if (flatOk) {
            for (int i = 0; i < nr.length; i += 3) {
                if (nr[i] != 0f || nr[i + 1] != 0f || nr[i + 2] != 1f) flatOk = false;
            }
        }
        check(flatOk, "平坦深度必须得到 (0,0,1)");

        Random rnd = new Random(5);
        final int w2 = 64, h2 = 48;
        float[] noisy = new float[w2 * h2];
        for (int i = 0; i < noisy.length; i++) noisy[i] = rnd.nextFloat();
        float[] n2 = Relight.normals(noisy, w2, h2);
        boolean unit = n2 != null && n2.length == w2 * h2 * 3;
        if (unit) {
            for (int i = 0; i < n2.length; i += 3) {
                float len = (float) Math.sqrt(n2[i] * n2[i] + n2[i + 1] * n2[i + 1] + n2[i + 2] * n2[i + 2]);
                if (Math.abs(len - 1f) > 1e-4f || n2[i + 2] <= 0f) unit = false;
            }
        }
        check(unit, "法线必须是单位长度且 z 分量为正");

        // 深度沿 x 递增 → 法线 x 分量为负（指向远侧）
        float[] ramp = new float[w2 * h2];
        for (int y = 0; y < h2; y++) for (int x = 0; x < w2; x++) ramp[y * w2 + x] = x / (float) (w2 - 1);
        float[] n3 = Relight.normals(ramp, w2, h2);
        boolean dirOk = n3 != null;
        if (dirOk) {
            for (int y = 4; y < h2 - 4; y++) {
                for (int x = 4; x < w2 - 4; x++) {
                    if (n3[(y * w2 + x) * 3] >= 0f) dirOk = false;
                }
            }
        }
        check(dirOk, "深度沿 x 递增时法线 x 分量必须为负");

        check(Relight.normals(null, w, h) == null, "depth=null 必须返回 null");
        check(Relight.normals(new float[10], w, h) == null, "depth 长度不足必须返回 null");
        check(Relight.normals(flat(2, 2, 0.5f), 2, 2) == null, "尺寸过小必须返回 null");
    }

    private static void lightDirection() {
        final int w = 200, h = 200, cx = 100, cy = 100, R = 50;
        float[] depth = bump(w, h, cx, cy, R, 0.5f, 0.45f, null);
        final float dRef = 0.5f;
        final int left = cy * w + (cx - 25), right = cy * w + (cx + 25);
        final int top = (cy - 25) * w + cx, bottom = (cy + 25) * w + cx;

        Relight.Field fl = Relight.buildField(depth, w, h, params(-100, 0, 80, 0, 0, 0), dRef);
        check(fl != null && fl.mul[left] > fl.mul[right], "光位在左：左侧必须比右侧亮");
        Relight.Field fr = Relight.buildField(depth, w, h, params(100, 0, 80, 0, 0, 0), dRef);
        check(fr != null && fr.mul[right] > fr.mul[left], "光位在右：右侧必须比左侧亮");
        Relight.Field ft = Relight.buildField(depth, w, h, params(0, -100, 80, 0, 0, 0), dRef);
        check(ft != null && ft.mul[top] > ft.mul[bottom], "光位在上：上侧必须比下侧亮");
        Relight.Field fb = Relight.buildField(depth, w, h, params(0, 100, 80, 0, 0, 0), dRef);
        check(fb != null && fb.mul[bottom] > fb.mul[top], "光位在下：下侧必须比上侧亮");

        // 经 applyBand 落到像素上：受光面亮、背光面暗
        int[] px = new int[w * h];
        for (int i = 0; i < px.length; i++) px[i] = 0xFF808080;
        Relight.applyBand(px, w, h, 0, fl, w, h);
        check(r(px[left]) > r(px[right]), "applyBand 后受光面必须比背光面亮");
        check(r(px[right]) < 0x80, "背光面必须被压暗（不是整体提亮）");
    }

    private static void keyMonotonic() {
        final int w = 200, h = 200, cx = 100, cy = 100;
        float[] depth = bump(w, h, cx, cy, 50, 0.5f, 0.45f, null);
        final int lit = cy * w + (cx - 25), unlit = cy * w + (cx + 25);
        int[] keys = {10, 40, 70, 100};
        float prevLit = -1f, prevUnlit = 2f;
        boolean mono = true;
        int prevPx = -1;
        for (int k : keys) {
            Relight.Field f = Relight.buildField(depth, w, h, params(-100, 0, k, 0, 0, 0), 0.5f);
            if (f == null) { mono = false; break; }
            if (!(f.mul[lit] > prevLit)) mono = false;
            if (!(f.mul[unlit] < prevUnlit)) mono = false;
            prevLit = f.mul[lit];
            prevUnlit = f.mul[unlit];
            int[] px = new int[w * h];
            for (int i = 0; i < px.length; i++) px[i] = 0xFF808080;
            Relight.applyBand(px, w, h, 0, f, w, h);
            if (!(r(px[lit]) >= prevPx)) mono = false;
            prevPx = r(px[lit]);
        }
        check(mono, "主光强度加大：受光面单调变亮、背光面单调变暗");
    }

    private static void specOnlyOnLitSide() {
        // dRef 取 1：这样 Relight.normals() 与 buildField 内部的法线同口径，可以逐像素复算 n·l
        final int w = 200, h = 200, cx = 100, cy = 100;
        float[] depth = bump(w, h, cx, cy, 50, 0.4f, 0.6f, null);
        Relight.Field f = Relight.buildField(depth, w, h, params(-100, 0, 60, 100, 0, 0), 1f);
        float[] nr = Relight.normals(depth, w, h);
        boolean ok = f != null && nr != null;
        float maxLit = 0f, maxUnlit = 0f, maxDeepUnlit = 0f;
        final float[] TH = {-0.05f, -0.10f, -0.15f, -0.20f, -0.25f, -0.30f, -0.40f};
        final float[] deepMax = new float[TH.length];
        if (ok) {
            final float asp = h / (float) w;
            final float Lx = -1f * Relight.LIGHT_XY, Ly = 0f, Lz = Relight.LIGHT_Z;
            for (int y = 0; y < h; y++) {
                final float py = (2f * y / (h - 1f) - 1f) * asp;
                for (int x = 0; x < w; x++) {
                    final float px = 2f * x / (w - 1f) - 1f;
                    final float pz = Relight.Z_SCALE * (depth[y * w + x] - 1f);
                    final float dx = Lx - px, dy = Ly - py, dz = Lz - pz;
                    final float inv = 1f / (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                    final int i = y * w + x;
                    final float ndl = nr[i * 3] * dx * inv + nr[i * 3 + 1] * dy * inv + nr[i * 3 + 2] * dz * inv;
                    final float a = f.add[i];
                    if (a < 0f || Float.isNaN(a)) ok = false;
                    if (ndl > 0f) maxLit = Math.max(maxLit, a);
                    else maxUnlit = Math.max(maxUnlit, a);
                    if (ndl <= -0.05f) maxDeepUnlit = Math.max(maxDeepUnlit, a);
                    for (int t = 0; t < TH.length; t++) {
                        if (ndl <= TH[t]) deepMax[t] = Math.max(deepMax[t], a);
                    }
                }
            }
        }
        StringBuilder table = new StringBuilder();
        for (int t = 0; t < TH.length; t++) {
            table.append("n·l≤").append(TH[t]).append("→").append(deepMax[t]).append(" ");
        }
        maxDeepUnlit = deepMax[6];   // n·l ≤ -0.40
        check(ok && maxLit > 0.02f, "受光侧必须出现高光（add > 0）");
        // 光照场最后有 2 像素盒式平滑，所以「背光」判据取明确背光（n·l ≤ -0.40）：
        // 那里必须严格为 0；紧贴明暗交界的那一圈允许平滑渗出（见阈值表，量级 ≤ 1e-4）
        check(ok && maxDeepUnlit == 0f, "明确背光处（n·l ≤ -0.40）高光必须严格为 0");
        check(ok && maxUnlit <= maxLit * 0.01f, "背光侧高光必须可忽略（≤ 受光侧的 1%）");
        System.out.println("  高光：受光 max=" + maxLit + "，背光 max=" + maxUnlit
                + "，明确背光 max=" + maxDeepUnlit
                + "（阈值表 " + table + "）");

        Relight.Field f0 = Relight.buildField(depth, w, h, params(-100, 0, 60, 0, 0, 0), 1f);
        boolean none = f0 != null;
        if (none) for (float a : f0.add) if (a != 0f) none = false;
        check(none, "高光强度为 0 时 add 必须全 0");
    }

    private static void aoOnlyDarkensPits() {
        final int w = 200, h = 200;
        float[] depth = flat(w, h, 0.5f);
        bump(w, h, 60, 100, 30, 0.5f, -0.25f, depth);   // 凹陷（更远）
        bump(w, h, 140, 100, 30, 0.5f, 0.25f, depth);   // 凸起（更近）
        Relight.Field f = Relight.buildField(depth, w, h, params(0, 0, 0, 0, 100, 0), 0.5f);
        boolean ok = f != null;
        float pit = 1f, bumpV = 1f, corner = 1f, maxMul = 0f, maxAdd = 0f;
        if (ok) {
            pit = f.mul[100 * w + 60];
            bumpV = f.mul[100 * w + 140];
            corner = f.mul[10 * w + 10];
            for (int i = 0; i < f.mul.length; i++) {
                maxMul = Math.max(maxMul, f.mul[i]);
                maxAdd = Math.max(maxAdd, f.add[i]);
            }
        }
        check(ok && pit < 0.9f, "AO 必须压暗凹陷（凹陷中心 mul < 0.9）");
        check(ok && Math.abs(bumpV - 1f) < 1e-4f, "AO 不得压暗凸起（凸起中心 mul ≈ 1）");
        check(ok && Math.abs(corner - 1f) < 1e-4f, "AO 不得影响平坦区域（mul ≈ 1）");
        check(ok && maxMul <= 1f + 1e-4f, "只开 AO 时任何地方都不允许变亮");
        check(ok && maxAdd == 0f, "只开 AO 时不得产生高光");
        System.out.println("  AO：凹陷中心 mul=" + pit + "，凸起中心 mul=" + bumpV);
    }

    private static void guards() {
        // ① 人物/背景交界（深度台阶）：交界处必须比内部更接近中性，不劈白描边
        final int w = 200, h = 200;
        float[] step = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) step[y * w + x] = (x < 100) ? 0.8f : 0.2f;
        }
        Relight.Field f = Relight.buildField(step, w, h, params(-100, 0, 100, 100, 0, 0), 0.8f);
        boolean ok = f != null;
        float edgeDev = 0f, edgeAdd = 0f, innerDev = 0f, innerAdd = 0f;
        if (ok) {
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    float m = f.mul[y * w + x], a = f.add[y * w + x];
                    if (Float.isNaN(m) || Float.isNaN(a)) ok = false;
                    if (x >= 96 && x <= 104) {
                        edgeDev = Math.max(edgeDev, Math.abs(m - 1f));
                        edgeAdd = Math.max(edgeAdd, a);
                    } else if (x >= 20 && x <= 60) {
                        innerDev = Math.max(innerDev, Math.abs(m - 1f));
                        innerAdd = Math.max(innerAdd, a);
                    }
                }
            }
        }
        check(ok && edgeDev < innerDev * 0.5f, "深度台阶处的光照偏离必须远小于内部（不劈白描边）");
        check(ok && edgeAdd < innerAdd, "深度台阶处的高光必须弱于内部");
        System.out.println("  守卫：台阶 |mul-1| 交界=" + edgeDev + " 内部=" + innerDev
                + "；add 交界=" + edgeAdd + " 内部=" + innerAdd);

        // ② 深度高频噪声：不能变成贯穿画面的假光照条纹（相邻像素的 mul 抖动要小）
        Random rnd = new Random(13);
        float[] clean = new float[w * h];
        float[] noisy = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float v = 0.4f + 0.2f * x / (float) w;
                clean[y * w + x] = v;
                noisy[y * w + x] = v + (rnd.nextFloat() - 0.5f) * 0.04f;
            }
        }
        int[] p = params(-80, -60, 100, 100, 0, 0);
        Relight.Field fc = Relight.buildField(clean, w, h, p, 0.5f);
        Relight.Field fn = Relight.buildField(noisy, w, h, p, 0.5f);
        float ec = 0f, en = 0f;
        boolean ok2 = fc != null && fn != null;
        if (ok2) {
            for (int y = 0; y < h; y++) {
                for (int x = 1; x < w; x++) {
                    ec += Math.abs(fc.mul[y * w + x] - fc.mul[y * w + x - 1]);
                    en += Math.abs(fn.mul[y * w + x] - fn.mul[y * w + x - 1]);
                }
            }
            ec /= (w - 1) * h;
            en /= (w - 1) * h;
        }
        check(ok2 && en < 0.05f, "深度噪声下的横向光照抖动必须很小（不出现贯穿条纹）");
        check(ok2 && en <= ec * 5f + 0.01f, "深度噪声带来的抖动不得显著放大");
        System.out.println("  守卫：相邻像素 |Δmul| 无噪声=" + ec + " 有噪声=" + en);
    }

    private static void extremeBounds() {
        Random rnd = new Random(11);
        int[] wild = {Integer.MAX_VALUE, Integer.MIN_VALUE, 1000, -1000, 100, -100, 0, 1};
        boolean inRange = true;
        for (int k = 0; k < 120; k++) {
            int[] p = params(wild[rnd.nextInt(wild.length)], wild[rnd.nextInt(wild.length)],
                    wild[rnd.nextInt(wild.length)], wild[rnd.nextInt(wild.length)],
                    wild[rnd.nextInt(wild.length)], wild[rnd.nextInt(wild.length)]);
            if (Relight.isOff(p)) p[Relight.P_KEY] = 100;
            int w = 5 + rnd.nextInt(40), h = 5 + rnd.nextInt(40);
            float[] depth = new float[w * h];
            for (int i = 0; i < depth.length; i++) {
                int t = rnd.nextInt(10);
                depth[i] = (t == 0) ? Float.NaN : (t == 1) ? Float.POSITIVE_INFINITY
                        : (t == 2) ? -5f : (t == 3) ? 1e9f : rnd.nextFloat();
            }
            float dRef = (k % 4 == 0) ? Float.NaN : (k % 4 == 1) ? 0f : (k % 4 == 2) ? -1f : 0.5f;
            Relight.Field f;
            try {
                f = Relight.buildField(depth, w, h, p, dRef);
            } catch (Throwable t) {
                inRange = false;
                System.out.println("  失败: 极端参数抛异常 " + t);
                continue;
            }
            if (f == null) { inRange = false; continue; }
            for (int i = 0; i < f.mul.length; i++) {
                float m = f.mul[i], a = f.add[i];
                if (Float.isNaN(m) || m < Relight.MUL_MIN - 1e-6f || m > Relight.MUL_MAX + 1e-6f) inRange = false;
                if (Float.isNaN(a) || a < 0f || a > Relight.ADD_MAX + 1e-6f) inRange = false;
            }
            int[] px = new int[w * h];
            for (int i = 0; i < px.length; i++) {
                px[i] = (rnd.nextInt(256) << 24) | (rnd.nextInt(256) << 16)
                        | (rnd.nextInt(256) << 8) | rnd.nextInt(256);
            }
            int[] before = px.clone();
            Relight.applyBand(px, w, h, 0, f, w, h);
            for (int i = 0; i < px.length; i++) {
                if (r(px[i]) < 0 || r(px[i]) > 255 || g(px[i]) < 0 || g(px[i]) > 255
                        || b(px[i]) < 0 || b(px[i]) > 255) inRange = false;
                if (a(px[i]) != a(before[i])) inRange = false;
            }
        }
        check(inRange, "极端参数 / 极端深度：mul∈[0.04,4]、add≥0、无 NaN、输出 0..255 且 alpha 不变");

        // 场尺寸与整图不一致（双线性采样路径）也要能跑
        float[] dep = bump(64, 64, 32, 32, 20, 0.5f, 0.4f, null);
        Relight.Field small = Relight.buildField(dep, 64, 64, params(-80, -50, 70, 60, 50, 20), 0.5f);
        int[] px = new int[128 * 96];
        for (int i = 0; i < px.length; i++) px[i] = 0xFF808080;
        boolean ok = small != null;
        try {
            Relight.applyBand(px, 128, 96, 0, small, 128, 96);
        } catch (Throwable t) {
            ok = false;
        }
        boolean changed = false;
        for (int v : px) if (v != 0xFF808080) changed = true;
        check(ok && changed, "场尺寸与整图不一致时必须走双线性采样并生效");
    }

    private static void performance() {
        final int w = 700, h = 700;
        Random rnd = new Random(3);
        float[] depth = bump(w, h, 350, 350, 260, 0.5f, 0.4f, null);
        for (int i = 0; i < depth.length; i++) depth[i] += (rnd.nextFloat() - 0.5f) * 0.01f;
        int[] p = params(-60, -40, 70, 60, 50, 20);

        long t0 = System.currentTimeMillis();
        Relight.Field f = Relight.buildField(depth, w, h, p, 0.5f);
        long build = System.currentTimeMillis() - t0;
        System.out.println("  700x700 光照场构建耗时 " + build + " ms");
        check(f != null && build < 20000, "700x700 光照场构建不应当超过 20 秒");

        final int W = 1600, H = 1200;
        int[] img = new int[W * H];
        for (int i = 0; i < img.length; i++) {
            img[i] = 0xFF000000 | (rnd.nextInt(256) << 16) | (rnd.nextInt(256) << 8) | rnd.nextInt(256);
        }
        long t1 = System.currentTimeMillis();
        for (int y0 = 0; y0 < H; y0 += 256) {
            int rows = Math.min(256, H - y0);
            int[] band = new int[W * rows];
            System.arraycopy(img, y0 * W, band, 0, W * rows);
            Relight.applyBand(band, W, rows, y0, f, W, H);
            System.arraycopy(band, 0, img, y0 * W, W * rows);
        }
        long apply = System.currentTimeMillis() - t1;
        System.out.println("  1600x1200 条带写回（700x700 场双线性）耗时 " + apply + " ms");
        check(apply < 20000, "1600x1200 条带写回不应当超过 20 秒");

        // 直接索引路径（同尺寸场）
        long t2 = System.currentTimeMillis();
        for (int y0 = 0; y0 < h; y0 += 256) {
            int rows = Math.min(256, h - y0);
            int[] band = new int[w * rows];
            for (int i = 0; i < band.length; i++) band[i] = 0xFF808080;
            Relight.applyBand(band, w, rows, y0, f, w, h);
        }
        long direct = System.currentTimeMillis() - t2;
        System.out.println("  700x700 条带写回（同尺寸场直接索引）耗时 " + direct + " ms");
    }
}
