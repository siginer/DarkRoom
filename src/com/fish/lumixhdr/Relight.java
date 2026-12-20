package com.fish.lumixhdr;

/**
 * 3D 光影重绘（方案 §4.2 的自写实现，无第三方模型、无许可约束）。
 *
 * <p>管线：归一化逆深度 → 轻度低通 → Scharr 梯度 → 法线 → 线性域光照合成
 * （环境光 + 主光 Lambert × 1/d² 衰减 + Blinn-Phong 高光 + AO）→ 守卫 → 条带写回。</p>
 *
 * <p>坐标系：x 向右、y 向下、z 指向相机。深度数组是「近度」（逆深度，越大越近）；
 * 主体（r = depth / dRef = 1）落在 z = 0 平面上，r 越大越靠近相机（z 越大）。</p>
 *
 * <p>颜色口径与 {@code DepthFlash} 逐点一致（sRGB→线性查表、knee K=0.78、线性→sRGB），
 * 但本类不引用 DepthFlash（那份带 android 依赖，且正在并行改动），自己实现一份，
 * 由 tests/RelightTest 对点验证。</p>
 *
 * <p>纯 Java、零 android 依赖：可以像 VideoGrade 那样用 javac 直接跑单测。</p>
 *
 * <p>已知取舍（相对方案 §4.3）：法线用「轻度盒式低通 + 噪声/边缘守卫」而不是双边滤波 ——
 * 双边在大图上代价高，守卫同样能保证「交界不劈白描边、噪声不变成贯穿条纹」。</p>
 */
public final class Relight {

    // ---------------- 参数（新增「光影」组，默认全 0 = 未启用） ----------------

    /** 光位 X：-100 = 画面最左，+100 = 画面最右 */
    public static final int P_LX = 0;
    /** 光位 Y：-100 = 画面最上，+100 = 画面最下 */
    public static final int P_LY = 1;
    /** 主光强度 0..100 */
    public static final int P_KEY = 2;
    /** 高光强度 0..100 */
    public static final int P_SPEC = 3;
    /** 环境光遮蔽（AO）强度 0..100 */
    public static final int P_AO = 4;
    /** 环境光（填充光）0..100 */
    public static final int P_AMBIENT = 5;
    public static final int COUNT = 6;

    public static final String[] NAMES = {
            "光位 X（左-右+）",
            "光位 Y（上-下+）",
            "主光强度",
            "高光强度",
            "环境光遮蔽",
            "环境光"};

    // ---------------- 口径常量 ----------------

    /** 乘性光照的下限 / 上限（与 DepthFlash 的 0.04 下限同思路） */
    public static final float MUL_MIN = 0.04f;
    public static final float MUL_MAX = 4.0f;
    /** 加性高光上限（防极端参数把画面刷白） */
    public static final float ADD_MAX = 4.0f;

    /** 灯在主体平面前方的高度（z 方向，主体平面 z=0）。公开：供调用方/单测复算几何。 */
    public static final float LIGHT_Z = 0.9f;
    /** 光位 X/Y 的归一化幅度：100 = 画面边缘。公开：供调用方/单测复算几何。 */
    public static final float LIGHT_XY = 1.0f;
    /** 近度 r 每变化 1 对应 z 变化多少。公开：供调用方/单测复算几何。 */
    public static final float Z_SCALE = 1.0f;
    /** 近度上限（r = depth/dRef），防止除零后的天文数字 */
    private static final float R_MAX = 3.0f;

    /** 主光满格时「背光面」被压到多少（1 - KEY_MAX = 0.15，再乘 AO） */
    private static final float KEY_MAX = 0.85f;
    /** 环境光满格时整体抬亮多少 */
    private static final float AMB_MAX = 0.50f;
    /** 高光满格时的加性幅度 */
    private static final float SPEC_MAX = 0.80f;
    /** AO 满格时凹陷最多压暗多少 */
    private static final float AO_MAX = 0.90f;
    /** Blinn-Phong 指数（固定；方案里「指数可调」这版没有对应滑杆） */
    private static final float SHININESS = 32f;
    /** n·l 低于这个值就不给高光（保证「高光只在受光方向出现」） */
    private static final float SPEC_GATE = 0.20f;
    /** 1/d² 衰减的钳制范围（相对「灯到主体中心」的距离） */
    private static final float ATT_MIN = 0.05f;
    private static final float ATT_MAX = 2.5f;
    /** AO：模糊深度与自身的差 → 遮蔽量 的放大系数 */
    private static final float AO_SCALE = 12f;

    /** 法线用深度的轻度低通半径（像素） */
    private static final int NORMAL_BLUR_R = 2;
    /** AO 小尺度 / 噪声判据用的模糊半径（按长边的 1/70 取） */
    private static final float AO_BLUR_SMALL_DIV = 70f;
    /** AO 大尺度用的模糊半径（按长边的 1/20 取） */
    private static final float AO_BLUR_LARGE_DIV = 20f;
    /** 细守卫图的平滑半径（按长边的 1/180 取） */
    private static final float GUARD_BLUR_DIV = 180f;
    /** 最终光照场的去条纹平滑半径（像素） */
    private static final int FIELD_BLUR_R = 2;

    /** 噪声判据：粗梯度/细梯度 的比值低于 NOISE_LO 视为高频噪声（法线压平） */
    private static final float NOISE_LO = 0.10f;
    private static final float NOISE_HI = 0.50f;
    /** 梯度守卫：中心差分跨度（像素）、放大系数、惩罚幂（沿用 DepthFlash 的 5 / 10） */
    private static final int GUARD_STEP = 2;
    private static final float GUARD_K = 5f;
    private static final float GUARD_POW = 10f;

    /** sRGB → 线性 的 256 项查表（与 DepthFlash 完全同式） */
    private static final float[] S2L = new float[256];
    static {
        for (int i = 0; i < 256; i++) {
            float c = i / 255f;
            S2L[i] = (c <= 0.04045f) ? (c / 12.92f)
                    : (float) Math.pow((c + 0.055f) / 1.055f, 2.4);
        }
    }

    private Relight() { }

    // ---------------- 参数 ----------------

    /** 默认档：全部 0（= 未启用，调用方应直接跳过，保证默认档逐字节不变）。 */
    public static int[] defaults() {
        return new int[COUNT];
    }

    /** 参数是否「未启用」：null / 长度不足 / 全部为 0 都算未启用。 */
    public static boolean isOff(int[] p) {
        if (p == null || p.length < COUNT) return true;
        for (int i = 0; i < COUNT; i++) {
            if (p[i] != 0) return false;
        }
        return true;
    }

    // ---------------- 颜色口径（与 DepthFlash 逐点一致，单测对点验证） ----------------

    /** sRGB 8bit → 线性（查表）。 */
    public static float srgb2lin(int c8) {
        if (c8 < 0) c8 = 0;
        if (c8 > 255) c8 = 255;
        return S2L[c8];
    }

    /** 线性域高光软滚降：K=0.78 以上按 K + k/(1+2.5k) 压。 */
    public static float knee(float v) {
        final float K = 0.78f;
        if (v <= K) return v;
        float k = v - K;
        return K + k / (1f + k * 2.5f);
    }

    /** 线性 → sRGB 8bit（四舍五入，钳到 0..255）。 */
    public static int lin2srgb(float v) {
        if (Float.isNaN(v) || v <= 0f) return 0;
        if (v >= 1f) return 255;
        float s = (v <= 0.0031308f) ? (v * 12.92f)
                : (1.055f * (float) Math.pow(v, 1.0 / 2.4) - 0.055f);
        int i = Math.round(s * 255f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    // ---------------- 法线 ----------------

    /**
     * 归一化法线场：长度 w*h*3，每个像素 (nx, ny, nz)，x 右 / y 下 / z 指向相机。
     *
     * <p>n = normalize(-∂z/∂x·k, -∂z/∂y·k, 1)，梯度用 Scharr；深度先做一次轻度盒式低通，
     * 再用「粗梯度 / 细梯度」比值把高频噪声处的法线压平（噪声不能变成贯穿画面的假光照条纹）。</p>
     *
     * @param depth 归一化逆深度（0 远 1 近），长度至少 w*h
     * @return 长度 w*h*3 的单位法线；入参非法（null / 太小 / 不足 w*h）时返回 null
     */
    public static float[] normals(float[] depth, int w, int h) {
        Prep pr = prepare(depth, w, h, 1f);
        if (pr == null) return null;
        final float[] out = new float[w * h * 3];
        final float[] o = new float[3];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                normalAt(pr, w, h, x, y, o);
                final int i = (y * w + x) * 3;
                out[i] = o[0];
                out[i + 1] = o[1];
                out[i + 2] = o[2];
            }
        }
        return out;
    }

    // ---------------- 光照场 ----------------

    /** 线性域光照场：lin = srgb2lin(c) * mul + add。mul=1、add=0 即不变。 */
    public static final class Field {
        /** 场的宽高（可以和整图尺寸不同，applyBand 会双线性采样） */
        public final int w, h;
        /** 乘性光照，取值 [MUL_MIN, MUL_MAX] */
        public final float[] mul;
        /** 加性高光，取值 [0, ADD_MAX] */
        public final float[] add;

        public Field(int w, int h) {
            if (w < 1 || h < 1) throw new IllegalArgumentException("Field 尺寸非法: " + w + "x" + h);
            this.w = w;
            this.h = h;
            this.mul = new float[w * h];
            this.add = new float[w * h];
        }
    }

    /**
     * 构建线性域光照场（整图一次，条带复用）。
     *
     * @param depth 归一化逆深度（0 远 1 近），长度至少 w*h
     * @param p     「光影」参数（Relight.P_*）
     * @param dRef  人物深度参考（脸部区域深度中位数），用来把深度归一到「主体 = 1」
     * @return 光照场；参数未启用（isOff）或入参非法时返回 null（调用方必须判空）
     */
    public static Field buildField(float[] depth, int w, int h, int[] p, float dRef) {
        if (p == null || isOff(p)) return null;
        Prep pr = prepare(depth, w, h, dRef);
        if (pr == null) return null;

        final int n = w * h;
        final float lx = clamp(p[P_LX], -100, 100) / 100f * LIGHT_XY;
        final float ly = clamp(p[P_LY], -100, 100) / 100f * LIGHT_XY;
        final float keyK = KEY_MAX * clamp(p[P_KEY], 0, 100) / 100f;
        final float specK = SPEC_MAX * clamp(p[P_SPEC], 0, 100) / 100f;
        final float aoK = AO_MAX * clamp(p[P_AO], 0, 100) / 100f;
        final float ambK = AMB_MAX * clamp(p[P_AMBIENT], 0, 100) / 100f;

        // 画面坐标归一到 [-1,1]；y 按宽归一，保持 x/y 各向同性（斜率才不会被拉伸）
        final float asp = h / (float) w;
        final float Lx = lx;
        final float Ly = ly * asp;
        final float Lz = LIGHT_Z;
        // 中性参考：正对相机的主体（n=(0,0,1)、z=0、位于画面中心）应当得到 mul = 1
        final float dl0sq = Lx * Lx + Ly * Ly + Lz * Lz;
        final float ref = Lz / (float) Math.sqrt(dl0sq);
        final float invRef = 1f / Math.max(1e-3f, ref);
        // 宽守卫的差分跨度与 AO 大尺度一致：交界处的假遮蔽要按同一尺度压掉
        final int wideStep = Math.max(GUARD_STEP, aoLargeRadius(w, h));

        final float[] mul = new float[n];
        final float[] add = new float[n];
        final float[] guard = new float[n];
        final float[] nrm = new float[3];

        for (int y = 0; y < h; y++) {
            final float py = ((h > 1) ? (2f * y / (h - 1f) - 1f) : 0f) * asp;
            final int row = y * w;
            for (int x = 0; x < w; x++) {
                final int i = row + x;
                final float px = (w > 1) ? (2f * x / (w - 1f) - 1f) : 0f;
                // 表面点：主体平面 z=0，越近 z 越大
                final float pz = Z_SCALE * (pr.zs[i] - 1f);

                // 主光方向与 1/d² 衰减
                final float dx = Lx - px, dy = Ly - py, dz = Lz - pz;
                final float dl2 = dx * dx + dy * dy + dz * dz;
                final float inv = 1f / (float) Math.sqrt(Math.max(1e-8f, dl2));
                final float lxn = dx * inv, lyn = dy * inv, lzn = dz * inv;
                float att = dl0sq / Math.max(1e-6f, dl2);
                if (att < ATT_MIN) att = ATT_MIN;
                else if (att > ATT_MAX) att = ATT_MAX;

                normalAt(pr, w, h, x, y, nrm);
                final float nx = nrm[0], ny = nrm[1], nz = nrm[2];
                float ndl = nx * lxn + ny * lyn + nz * lzn;
                if (ndl < 0f) ndl = 0f;
                // shading：正对相机的主体 = 1；朝向灯 > 1；背光 < 1
                final float shading = ndl * att * invRef;

                // AO：两个尺度的「模糊深度 - 自身」，取较大者；只在「比周围远」（凹陷）时为正
                float occ = Math.max(pr.zc[i] - pr.zs[i], pr.zcL[i] - pr.zs[i]) * AO_SCALE;
                if (occ < 0f) occ = 0f;
                else if (occ > 1f) occ = 1f;
                // 宽守卫：深度交界（人物/背景）不是凹陷，不能因此压出一圈暗边
                final int wxm = Math.max(0, x - wideStep), wxp = Math.min(w - 1, x + wideStep);
                final int wym = Math.max(0, y - wideStep), wyp = Math.min(h - 1, y + wideStep);
                final float wdx = pr.zs[row + wxp] - pr.zs[row + wxm];
                final float wdy = pr.zs[wyp * w + x] - pr.zs[wym * w + x];
                float wg = (float) Math.sqrt(wdx * wdx + wdy * wdy) * GUARD_K;
                if (wg > 1f) wg = 1f;
                occ *= 1f / (1f + wg * wg * GUARD_POW);
                final float ao = 1f - aoK * occ;

                mul[i] = (1f + ambK + keyK * (shading - 1f)) * ao;

                // Blinn-Phong 高光：h = normalize(l + v)，v = (0,0,1)（正交视图）
                float a = 0f;
                if (specK > 0f && ndl > 0f) {
                    final float hx = lxn, hy = lyn, hz = lzn + 1f;
                    final float hinv = 1f / (float) Math.sqrt(hx * hx + hy * hy + hz * hz);
                    final float ndh = (nx * hx + ny * hy + nz * hz) * hinv;
                    if (ndh > 0f) {
                        final float gate = smoothstep(0f, SPEC_GATE, ndl);
                        a = specK * att * gate * (float) Math.pow(ndh, SHININESS);
                    }
                }
                add[i] = a;

                // 细守卫：深度梯度大的地方（人物/背景交界）把光照拉回中性
                final int xm = Math.max(0, x - GUARD_STEP), xp = Math.min(w - 1, x + GUARD_STEP);
                final int ym = Math.max(0, y - GUARD_STEP), yp = Math.min(h - 1, y + GUARD_STEP);
                final float gdx = pr.zs[row + xp] - pr.zs[row + xm];
                final float gdy = pr.zs[yp * w + x] - pr.zs[ym * w + x];
                float dg = (float) Math.sqrt(gdx * gdx + gdy * gdy) * GUARD_K;
                if (dg > 1f) dg = 1f;
                guard[i] = 1f / (1f + dg * dg * GUARD_POW);
            }
        }

        // 守卫图本身要平滑：否则「背景压暗 + 交界拉回 1」会在人物外侧留下一圈亮边
        boxBlur(guard, w, h, Math.max(2, Math.round(Math.max(w, h) / GUARD_BLUR_DIV)));

        for (int i = 0; i < n; i++) {
            final float m = 1f + (mul[i] - 1f) * guard[i];
            final float a = add[i] * guard[i];
            mul[i] = clampMul(m);
            add[i] = clampAdd(a);
        }

        // 最终再去一次条纹：深度高频噪声不该变成贯穿画面的假光照
        boxBlur(mul, w, h, FIELD_BLUR_R);
        boxBlur(add, w, h, FIELD_BLUR_R);
        for (int i = 0; i < n; i++) {
            mul[i] = clampMul(mul[i]);
            add[i] = clampAdd(add[i]);
        }

        Field f = new Field(w, h);
        System.arraycopy(mul, 0, f.mul, 0, n);
        System.arraycopy(add, 0, f.add, 0, n);
        return f;
    }

    // ---------------- 条带写回 ----------------

    /**
     * 按条带应用光照场（线性域：lin = srgb2lin(c) * mul + add，再 knee + sRGB 写回）。
     *
     * <p>f == null 时什么都不做（参数未启用 → 输出与输入逐字节相同）；
     * 单个像素 mul==1 且 add==0 时同样原样保留（连 alpha 都不动）。</p>
     *
     * @param px     条带 ARGB（原地写）
     * @param w      条带宽
     * @param rows   条带行数
     * @param y0     条带在全图中的起始行
     * @param f      光照场；f.w/f.h 与 fullW/fullH 不一致时按双线性采样
     * @param fullW,fullH 整图尺寸
     */
    public static void applyBand(int[] px, int w, int rows, int y0, Field f, int fullW, int fullH) {
        if (px == null || f == null || w <= 0 || rows <= 0) return;
        final int n = w * rows;
        if (px.length < n || f.mul.length < f.w * f.h) return;
        final boolean direct = (f.w == fullW && f.h == fullH);
        for (int y = 0; y < rows; y++) {
            final int gy = y0 + y;
            final int row = y * w;
            for (int x = 0; x < w; x++) {
                float m, a;
                if (direct) {
                    final int fi = gy * fullW + x;
                    if (fi < 0 || fi >= f.mul.length) continue;
                    m = f.mul[fi];
                    a = f.add[fi];
                } else {
                    final float fx = (x + 0.5f) * f.w / (float) fullW - 0.5f;
                    final float fy = (gy + 0.5f) * f.h / (float) fullH - 0.5f;
                    m = bilinear(f.mul, f.w, f.h, fx, fy);
                    a = bilinear(f.add, f.w, f.h, fx, fy);
                }
                if (Float.isNaN(m)) m = 1f;
                if (Float.isNaN(a)) a = 0f;
                m = clampMul(m);
                a = clampAdd(a);
                if (m == 1f && a == 0f) continue;   // 恒等：逐字节不动
                final int c = px[row + x];
                final float lr = knee(srgb2lin((c >> 16) & 0xFF) * m + a);
                final float lg = knee(srgb2lin((c >> 8) & 0xFF) * m + a);
                final float lb = knee(srgb2lin(c & 0xFF) * m + a);
                px[row + x] = (c & 0xFF000000)
                        | (lin2srgb(lr) << 16) | (lin2srgb(lg) << 8) | lin2srgb(lb);
            }
        }
    }

    // ---------------- 内部：预处理 ----------------

    /** 预处理结果：轻度低通的近度、两份大半径低通的近度、Scharr 梯度 */
    private static final class Prep {
        /** 轻度低通后的近度（法线 / 着色用） */
        final float[] zs;
        /** 小尺度大半径低通（噪声判据 + AO 小尺度） */
        final float[] zc;
        /** 大尺度低通（AO 大尺度） */
        final float[] zcL;
        /** Scharr 梯度（每像素深度变化） */
        final float[] gx;
        final float[] gy;

        Prep(float[] zs, float[] zc, float[] zcL, float[] gx, float[] gy) {
            this.zs = zs;
            this.zc = zc;
            this.zcL = zcL;
            this.gx = gx;
            this.gy = gy;
        }
    }

    /** AO 大尺度模糊半径。 */
    private static int aoLargeRadius(int w, int h) {
        return Math.max(4, Math.round(Math.max(w, h) / AO_BLUR_LARGE_DIV));
    }

    /** 深度 → 近度 r = depth/dRef（钳制 + NaN 保护）→ 两份低通 + Scharr 梯度。 */
    private static Prep prepare(float[] depth, int w, int h, float dRef) {
        if (depth == null || w < 3 || h < 3) return null;
        final int n = w * h;
        if (depth.length < n) return null;

        float ref = dRef;
        if (Float.isNaN(ref) || Float.isInfinite(ref) || ref <= 0f) ref = 1f;
        if (ref < 0.10f) ref = 0.10f;

        final float[] zs = new float[n];
        for (int i = 0; i < n; i++) {
            float d = depth[i];
            if (Float.isNaN(d) || Float.isInfinite(d)) d = 0f;
            float r = d / ref;
            if (r < 0f) r = 0f;
            else if (r > R_MAX) r = R_MAX;
            zs[i] = r;
        }
        // 法线用：轻度低通（压掉像素级量化台阶，又不抹平轮廓）
        boxBlur(zs, w, h, NORMAL_BLUR_R);

        // 噪声判据 + AO 小尺度
        final float[] zc = zs.clone();
        final int rs = Math.max(3, Math.round(Math.max(w, h) / AO_BLUR_SMALL_DIV));
        boxBlur(zc, w, h, rs);
        boxBlur(zc, w, h, rs);

        // AO 大尺度
        final float[] zcL = zs.clone();
        final int rl = aoLargeRadius(w, h);
        boxBlur(zcL, w, h, rl);
        boxBlur(zcL, w, h, rl);

        final float[] gx = new float[n];
        final float[] gy = new float[n];
        scharr(zs, w, h, gx, gy);
        return new Prep(zs, zc, zcL, gx, gy);
    }

    /** Scharr 梯度（除以 32 后等价于「行/列方向平滑过的中心差分」），边缘 clamp。 */
    private static void scharr(float[] a, int w, int h, float[] gx, float[] gy) {
        for (int y = 0; y < h; y++) {
            final int ym = (y > 0 ? y - 1 : y) * w;
            final int y0 = y * w;
            final int yp = (y < h - 1 ? y + 1 : y) * w;
            for (int x = 0; x < w; x++) {
                final int xm = x > 0 ? x - 1 : x;
                final int xp = x < w - 1 ? x + 1 : x;
                final float l = 3f * a[ym + xm] + 10f * a[y0 + xm] + 3f * a[yp + xm];
                final float r = 3f * a[ym + xp] + 10f * a[y0 + xp] + 3f * a[yp + xp];
                final float u = 3f * a[ym + xm] + 10f * a[ym + x] + 3f * a[ym + xp];
                final float d = 3f * a[yp + xm] + 10f * a[yp + x] + 3f * a[yp + xp];
                gx[y0 + x] = (r - l) / 32f;
                gy[y0 + x] = (d - u) / 32f;
            }
        }
    }

    /** 单像素法线（含噪声守卫），写进 o[0..2]。 */
    private static void normalAt(Prep pr, int w, int h, int x, int y, float[] o) {
        // 斜率换算：每像素深度变化 → z/x 斜率（x 方向 1 个单位 = (w-1)/2 像素）
        final float k = Z_SCALE * (w - 1) * 0.5f;
        final int xm = x > 0 ? x - 1 : x;
        final int xp = x < w - 1 ? x + 1 : x;
        final int ym = y > 0 ? y - 1 : y;
        final int yp = y < h - 1 ? y + 1 : y;
        final int row = y * w;
        final int i = row + x;
        final float fx = pr.gx[i], fy = pr.gy[i];
        // 粗尺度梯度（中心差分）：比值越小说明细梯度越是高频噪声 / 硬边
        final float cx = pr.zc[row + xp] - pr.zc[row + xm];
        final float cy = pr.zc[yp * w + x] - pr.zc[ym * w + x];
        final float g1 = (float) Math.sqrt(fx * fx + fy * fy);
        final float g2 = (float) Math.sqrt(cx * cx + cy * cy);
        final float nw = smoothstep(NOISE_LO, NOISE_HI, g2 / (g1 + 1e-6f));
        final float tx = -fx * k * nw;
        final float ty = -fy * k * nw;
        final float inv = 1f / (float) Math.sqrt(tx * tx + ty * ty + 1f);
        o[0] = tx * inv;
        o[1] = ty * inv;
        o[2] = inv;
    }

    // ---------------- 内部：工具 ----------------

    /** 可分离盒式模糊（边缘 clamp，double 前缀和，O(1)/像素；常量场结果精确不变）。 */
    private static void boxBlur(float[] a, int w, int h, int r) {
        if (r < 1) return;
        if (r > w - 1) r = w - 1;
        if (r > h - 1) r = h - 1;
        if (r < 1) return;
        final double[] pre = new double[Math.max(w, h) + 1];
        final float[] tmp = new float[a.length];
        // 横向
        for (int y = 0; y < h; y++) {
            final int row = y * w;
            pre[0] = 0d;
            for (int x = 0; x < w; x++) pre[x + 1] = pre[x] + a[row + x];
            for (int x = 0; x < w; x++) {
                int x0 = x - r; if (x0 < 0) x0 = 0;
                int x1 = x + r; if (x1 > w - 1) x1 = w - 1;
                tmp[row + x] = (float) ((pre[x1 + 1] - pre[x0]) / (x1 - x0 + 1));
            }
        }
        // 纵向
        for (int x = 0; x < w; x++) {
            pre[0] = 0d;
            for (int y = 0; y < h; y++) pre[y + 1] = pre[y] + tmp[y * w + x];
            for (int y = 0; y < h; y++) {
                int y0 = y - r; if (y0 < 0) y0 = 0;
                int y1 = y + r; if (y1 > h - 1) y1 = h - 1;
                a[y * w + x] = (float) ((pre[y1 + 1] - pre[y0]) / (y1 - y0 + 1));
            }
        }
    }

    /** 双线性采样（边缘 clamp）。 */
    private static float bilinear(float[] a, int fw, int fh, float fx, float fy) {
        if (fx < 0f) fx = 0f; else if (fx > fw - 1) fx = fw - 1;
        if (fy < 0f) fy = 0f; else if (fy > fh - 1) fy = fh - 1;
        final int x0 = (int) fx, y0 = (int) fy;
        final int x1 = (x0 + 1 < fw) ? x0 + 1 : x0;
        final int y1 = (y0 + 1 < fh) ? y0 + 1 : y0;
        final float ax = fx - x0, ay = fy - y0;
        final int r0 = y0 * fw, r1 = y1 * fw;
        final float t = a[r0 + x0] * (1f - ax) + a[r0 + x1] * ax;
        final float b = a[r1 + x0] * (1f - ax) + a[r1 + x1] * ax;
        return t * (1f - ay) + b * ay;
    }

    private static float clampMul(float v) {
        if (Float.isNaN(v)) return 1f;
        if (v < MUL_MIN) return MUL_MIN;
        if (v > MUL_MAX) return MUL_MAX;
        return v;
    }

    private static float clampAdd(float v) {
        if (Float.isNaN(v)) return 0f;
        if (v < 0f) return 0f;
        if (v > ADD_MAX) return ADD_MAX;
        return v;
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = (x - e0) / (e1 - e0);
        if (t < 0f) t = 0f;
        if (t > 1f) t = 1f;
        return t * t * (3f - 2f * t);
    }
}
