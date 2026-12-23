package com.fish.lumixhdr;

/**
 * 形体塑形（身体部分）—— 骨架比例横向压缩版（v45）。
 *
 * ============================ 为什么要重写 ============================
 * 旧实现（MLS + 离散控制点 + GRID=8 粗网格 + 按分割概率乘位移）有四个结构性缺陷，
 * 导致「拉 10% 就画面破碎、腿边缘坑坑洼洼」：
 *
 *   ① 位移是从分割概率反推的：腿边缘 pv≈0.35 处 gate=0（位移被掐死），
 *      而腿内部几像素处 gate=1（位移拉满）→ 在 2~3 像素内发生剧烈对撞 → 撕裂/锯齿。
 *   ② 控制点是沿骨轴放的 6 对离散点 + GRID=8 粗网格（比全身照的小腿半宽还大），
 *      点与点之间必然鼓出来 → 波浪形凹坑。
 *   ③ 肢体半径写死 0.075×肩宽（全身照≈5.6px），而真实小腿半宽 12~16px，
 *      控制点落在肉里，边缘根本没被推到。
 *   ④ 强度是"推多少像素"，不随骨架尺度缩放，人小的时候相对形变爆炸。
 *
 * ============================ 现在的算法 ============================
 * 核心：**把每段身体当成胶囊，沿骨轴做连续的横向比例压缩**（用户的原话：
 * 「整体把腿抠出来，然后直接压缩腿，让它变细一点，相当于横向的比例压缩」）。
 *
 * 对任意骨骼轴上的像素（有向横向距离 d，该处平滑半宽 R）：
 *   目标是把原图 [0, R] 等比例压到 [0, (1-s)R]，于是
 *     内部   a ≤ (1-s)R :  a_src = a / (1 - s)     ← 严格线性，边缘曲线原样平移
 *     外侧   (1-s)R < a < R_out : 三次 Hermite 从 R 平滑接到 R_out（C1 连续、严格单调）
 *     更外   a ≥ R_out : 位移 = 0（背景一个像素都不动）
 *   这个映射处处严格单调 → 数学上不可能折叠/破碎；
 *   原图真实的皮肤/布料边缘被完整搬到新位置 → 不依赖粗糙蒙版抠图，零锯齿；
 *   中间那段退让出来的空隙由紧邻的真实背景补齐。
 *
 * 强度严格按骨架比例：滑杆 p∈[0,100] → 缩窄比例 s = MAX_SLIM × p/100，
 * MAX_SLIM = 0.20（满量程最多收 20%）。所以人小拉满也是 20%，人大拉 10% 也是 2%。
 *
 * 半宽 R 从真实骨骼尺度推导（并沿轴做高斯平滑），不写死像素：
 *   躯干：肩 0.56sw / 腰 0.44sw / 胯 0.55sw 的平滑包络，再被「到手臂的净空」光滑截断；
 *   肢体：沿骨轴采样分割蒙版测出真实半宽 → 中值 + 高斯平滑 → 贴合小腿肚/手臂的自然曲线。
 *
 * 躯干与四肢的 R/R_out 全部预先烘成 1D 曲线并做 3 遍高斯平滑，
 * 逐像素只做一次线性查表 → 没有任何台阶、尖刺、接缝。
 *
 * 本类不 import 任何 android 类，PC 上可直接 javac 编译。
 */
public final class BodyShape {

    private BodyShape() { }

    /** 满量程横向缩窄比例：滑杆 100 = 收窄 20% */
    public static final float MAX_SLIM = 0.20f;
    /** 躯干轴向采样站数 */
    static final int NU = 96;
    /** 肢体弧长采样站数 */
    static final int NB = 40;
    /** 躯干轴向范围（u：肩线=0，髋线=1） */
    static final float U_MIN = -0.30f, U_MAX = 1.50f;

    // ------------------------------------------------------------------ 输入

    /** 人体几何（工作分辨率像素坐标） */
    public static final class Geom {
        public float lsx, lsy, rsx, rsy;          // 肩
        public float lex, ley, rex, rey;          // 肘
        public float lwx, lwy, rwx, rwy;          // 腕
        public float lhx, lhy, rhx, rhy;          // 髋
        public float lkx, lky, rkx, rky;          // 膝
        public float lax, lay, rax, ray;          // 踝
        public boolean legOK = true;

        /** 工作分辨率前景概率（行优先 w*h），用于测量真实半宽；null 则用骨架比例估算 */
        public float[] fg;
        public int fgW, fgH;

        public float sw() { return Math.abs(lsx - rsx); }
        public float yShoulder() { return (lsy + rsy) * 0.5f; }
        public float yHip() { return (lhy + rhy) * 0.5f; }
        public float torso() { return Math.max(1f, yHip() - yShoulder()); }
        public float cx() { return (lhx + rhx) * 0.5f; }
    }

    /** 五个滑杆（面板原始范围） */
    public static final class Params {
        public float shoulder;  // -100..100  负=窄肩
        public float arm;       // 0..100
        public float waist;     // 0..100
        public float hip;       // -100..100  负=收胯
        public float leg;       // 0..100
        public static Params of(float sh, float arm, float waist, float hip, float leg) {
            Params p = new Params();
            p.shoulder = sh; p.arm = arm; p.waist = waist; p.hip = hip; p.leg = leg;
            return p;
        }
        public boolean isNeutral() {
            return Math.abs(shoulder) < 0.01f && Math.abs(arm) < 0.01f && Math.abs(waist) < 0.01f
                    && Math.abs(hip) < 0.01f && Math.abs(leg) < 0.01f;
        }
    }

    // ------------------------------------------------------------------ 输出

    /** 躯干：沿脊柱轴线的左右两条 1D 半径包络 */
    static final class Torso {
        float shX, shY, ux, uy, nx, ny, len;
        float sSh, sWaist, sHip;          // 已乘 MAX_SLIM 的比例
        float[] rN, roN, rP, roP;         // per-bin 半宽 / 外边界
        float[] mul;                      // per-bin 比例倍率（按手臂净空自动收放）
    }

    /** 肢体：两段折线（髋→膝→踝 或 肩→肘→腕）+ 弧长 1D 半径包络 */
    static final class Limb {
        float ax, ay, mx, my, bx, by;     // 三个关节
        float s;
        float t0, t1;                     // 生效轴向范围（弧长归一化）
        float[] r, ro;                    // per-bin
    }

    /** 位移场：只存解析参数，不存逐像素位移 */
    public static final class Field {
        public int workW, workH;
        public int bx0, by0, bx1, by1;    // 计算 bbox（工作分辨率）
        public float maxAbs;              // 估算最大位移（工作像素），用于 info
        public String info = "";
        Torso torso;
        Limb[] limbs;
    }

    // ------------------------------------------------------------------ 主入口

    public static Field build(int workW, int workH, Geom g, Params p) {
        if (g == null || p == null || p.isNeutral()) return null;
        if (workW < 16 || workH < 16) return null;
        final float sw = g.sw();
        if (sw < 8f) return null;

        final float shX = (g.lsx + g.rsx) * 0.5f, shY = (g.lsy + g.rsy) * 0.5f;
        final float hpX = (g.lhx + g.rhx) * 0.5f, hpY = (g.lhy + g.rhy) * 0.5f;
        float vx = hpX - shX, vy = hpY - shY;
        float len = (float) Math.sqrt(vx * vx + vy * vy);
        if (len < 12f) return null;
        final float ux = vx / len, uy = vy / len;
        final float nx = -uy, ny = ux;

        // 骨架比例 → 满量程比例（负数=外扩）
        final float sSh = clamp(-p.shoulder / 100f * MAX_SLIM * 0.75f, -0.14f, 0.14f);
        final float sWaist = clamp(p.waist / 100f * MAX_SLIM, -0.20f, 0.20f);
        final float sHip = clamp(-p.hip / 100f * MAX_SLIM * 0.90f, -0.18f, 0.18f);
        final float sArm = clamp(p.arm / 100f * MAX_SLIM, -0.20f, 0.20f);
        final float sLeg = clamp(p.leg / 100f * MAX_SLIM, -0.20f, 0.20f);

        Field f = new Field();
        f.workW = workW; f.workH = workH;

        // ---------- 躯干 ----------
        if (Math.abs(sSh) > 1e-4f || Math.abs(sWaist) > 1e-4f || Math.abs(sHip) > 1e-4f) {
            f.torso = buildTorso(g, sw, shX, shY, ux, uy, nx, ny, len, sSh, sWaist, sHip);
        }

        // ---------- 四肢 ----------
        java.util.ArrayList<Limb> list = new java.util.ArrayList<Limb>(4);
        if (Math.abs(sArm) > 1e-4f) {
            Limb la = buildArm(g, sw, g.lsx, g.lsy, g.lex, g.ley, g.lwx, g.lwy, sArm);
            if (la != null) list.add(la);
            Limb ra = buildArm(g, sw, g.rsx, g.rsy, g.rex, g.rey, g.rwx, g.rwy, sArm);
            if (ra != null) list.add(ra);
        }
        if (Math.abs(sLeg) > 1e-4f && g.legOK) {
            Limb[] legs = buildLegs(g, sw, sLeg);
            if (legs != null) for (Limb l : legs) list.add(l);
        }
        if (!list.isEmpty()) f.limbs = list.toArray(new Limb[list.size()]);

        if (f.torso == null && f.limbs == null) return null;

        // ---------- bbox（工作分辨率） ----------
        float minX = shX, maxX = shX, minY = shY, maxY = shY;
        float[] jx = {g.lsx, g.rsx, g.lex, g.rex, g.lwx, g.rwx,
                g.lhx, g.rhx, g.lkx, g.rkx, g.lax, g.rax};
        float[] jy = {g.lsy, g.rsy, g.ley, g.rey, g.lwy, g.rwy,
                g.lhy, g.rhy, g.lky, g.rky, g.lay, g.ray};
        for (int i = 0; i < jx.length; i++) {
            if (jx[i] != 0f || jy[i] != 0f) {
                minX = Math.min(minX, jx[i]); maxX = Math.max(maxX, jx[i]);
                minY = Math.min(minY, jy[i]); maxY = Math.max(maxY, jy[i]);
            }
        }
        float pad = 1.15f * sw;
        f.bx0 = Math.max(0, (int) Math.floor(minX - pad));
        f.bx1 = Math.min(workW - 1, (int) Math.ceil(maxX + pad));
        f.by0 = Math.max(0, (int) Math.floor(minY - pad));
        f.by1 = Math.min(workH - 1, (int) Math.ceil(maxY + pad));
        if (f.bx1 <= f.bx0 || f.by1 <= f.by0) return null;

        // 最大位移估算（1.15 倍留余量），用于 info / 快速跳过
        float mx = 0f;
        float maxS = Math.max(Math.max(Math.abs(sWaist), Math.abs(sHip)),
                Math.max(Math.abs(sArm), Math.abs(sLeg)));
        mx = 0.66f * sw * maxS * 1.15f;
        f.maxAbs = mx;
        f.info = String.format("body sw=%.1f L=%.1f | 肩%.0f 腰%.0f 胯%.0f 臂%.0f 腿%.0f %% | maxDisp≈%.1fpx | %s",
                sw, len, sSh * 100f, sWaist * 100f, sHip * 100f, sArm * 100f, sLeg * 100f, mx,
                f.limbs == null ? "躯干" : ("躯干+肢体" + f.limbs.length));
        return f;
    }

    // ------------------------------------------------------------------ 躯干构建

    private static Torso buildTorso(Geom g, float sw, float shX, float shY,
                                    float ux, float uy, float nx, float ny, float len,
                                    float sSh, float sWaist, float sHip) {
        Torso t = new Torso();
        t.shX = shX; t.shY = shY; t.ux = ux; t.uy = uy; t.nx = nx; t.ny = ny; t.len = len;
        t.sSh = sSh; t.sWaist = sWaist; t.sHip = sHip;

        final float armR = 0.13f * sw;
        float[] rN = new float[NU], roN = new float[NU];
        float[] rP = new float[NU], roP = new float[NU];
        // 每行允许的比例倍率（按手臂净空自动收放），最后平滑成连续曲线
        float[] mulN = new float[NU], mulP = new float[NU];

        for (int i = 0; i < NU; i++) {
            float u = U_MIN + (U_MAX - U_MIN) * i / (NU - 1f);
            // 比例回退值（没有蒙版时用）
            float rbProp = sw * (0.56f * bell(u, -0.35f, 0.00f, 0.52f)
                    + 0.44f * bell(u, 0.10f, 0.58f, 1.02f)
                    + 0.55f * smoothstep(0.62f, 1.10f, u));
            rbProp = clamp(rbProp, 0.40f * sw, 0.60f * sw);

            float cxu = shX + ux * len * u;
            float cyu = shY + uy * len * u;

            // 手臂净空：把实测/外边界限制在手臂内侧，绝不采样到手臂
            float limN = 0.82f * sw, limP = 0.82f * sw;
            if (u > 0.18f) {
                float wCap = smoothstep(0.18f, 0.36f, u);
                float dNeg = Float.MAX_VALUE, dPos = Float.MAX_VALUE;
                for (int side = 0; side < 2; side++) {
                    float sx = side == 0 ? g.lsx : g.rsx, sy = side == 0 ? g.lsy : g.rsy;
                    float ex = side == 0 ? g.lex : g.rex, ey = side == 0 ? g.ley : g.rey;
                    float wx = side == 0 ? g.lwx : g.rwx, wy = side == 0 ? g.lwy : g.rwy;
                    float d = armSignedNormal(g, shX, shY, ux, uy, nx, ny, len, u,
                            sx, sy, ex, ey, wx, wy, cxu, cyu);
                    if (d != Float.MAX_VALUE) {
                        if (d < 0f) dNeg = Math.min(dNeg, d); else dPos = Math.min(dPos, d);
                    }
                }
                if (dNeg != Float.MAX_VALUE) {
                    float armIn = Math.abs(dNeg) - armR;
                    limN = limN * (1f - wCap) + Math.max(0.30f * sw, armIn) * wCap;
                }
                if (dPos != Float.MAX_VALUE) {
                    float armIn = Math.abs(dPos) - armR;
                    limP = limP * (1f - wCap) + Math.max(0.30f * sw, armIn) * wCap;
                }
            }
            // 头部/颈部区域（u<0.10）不要越过 0.62sw，免得把头发算进肩宽
            float headCap = 0.62f * sw + 0.20f * sw * smoothstep(-0.02f, 0.16f, u);
            limN = Math.min(limN, headCap);
            limP = Math.min(limP, headCap);

            // 实测半宽（关键）：直接量到真实轮廓，R 才会等于真实半宽，
            // 缩窄后轮廓才会真的往里收。之前用比例估值 → 真实边缘落在过渡带里不动。
            float mn = measureSideHalf(g, cxu, cyu, -nx, -ny, 0.82f * sw, rbProp);
            float mp = measureSideHalf(g, cxu, cyu, nx, ny, 0.82f * sw, rbProp);

            // 关键：外边界 RO 精确落在「手臂内缘」和「真实轮廓」的较小者上 ——
            // RO 处位移恒为 0，所以手臂一个像素都不会被拉动（之前 R 顶到手臂内缘，
            // 手臂边界的位移最大，等于把胳膊整体往内拉 → 视觉上胳膊变粗）。
            float rn = clamp(Math.min(mn, limN * 0.92f), 0.24f * sw, 0.84f * sw);
            float rp = clamp(Math.min(mp, limP * 0.92f), 0.24f * sw, 0.84f * sw);
            float ron = Math.min(limN, Math.max(rn + 2.0f, rn * 1.85f));
            float rop = Math.min(limP, Math.max(rp + 2.0f, rp * 1.85f));

            // 收窄多少必须由「可用空隙」决定：退让出来的窄带要靠 [R, RO] 这段背景去填。
            // 空隙宽 G = RO - R，若 s*R > 1.9*G 就会把手把背景拉成糊状，故按行限制 s。
            float gN = ron - rn, gP = rop - rp;
            float sMaxN = gN > 1.2f ? 1.9f * gN / Math.max(1f, rn) : 0.02f;
            float sMaxP = gP > 1.2f ? 1.9f * gP / Math.max(1f, rp) : 0.02f;
            float sMaxRow = Math.min(sMaxN, sMaxP);
            mulN[i] = Math.min(1f, sMaxRow / 0.20f);
            mulP[i] = mulN[i];
            rN[i] = rn; roN[i] = ron; rP[i] = rp; roP[i] = rop;
        }

        // 3 遍高斯平滑 → 彻底消除手臂净空带来的任何拐点
        smooth1d(mulN, 6, 3);
        for (int i = 0; i < NU; i++) mulP[i] = mulN[i];
        smooth1d(rN, 4, 3); smooth1d(roN, 4, 3);
        smooth1d(rP, 4, 3); smooth1d(roP, 4, 3);
        // 平滑后重新保证 ro >= r + tail（防止抹平后出现 ro<r 导致除零/反向）
        for (int i = 0; i < NU; i++) {
            float minTail = Math.max(3f, 0.35f * rN[i]);
            if (roN[i] < rN[i] + minTail) roN[i] = rN[i] + minTail;
            if (roP[i] < rP[i] + minTail) roP[i] = rP[i] + minTail;
        }
        t.rN = rN; t.roN = roN; t.rP = rP; t.roP = roP;
        t.mul = mulN;
        return t;
    }

    /** 从躯干中轴沿 dir 方向量到真实轮廓的半宽（蒙版阈值 0.35），失败返回 fallback */
    private static float measureSideHalf(Geom g, float px, float py,
                                         float dx, float dy, float maxHalf, float fallback) {
        if (g.fg == null || g.fgW <= 0) return fallback;
        float lim = Math.max(4f, maxHalf);
        float last = 0f;
        boolean any = false;
        for (float d = 1f; d <= lim; d += 1f) {
            int x = Math.round(px + dx * d), y = Math.round(py + dy * d);
            if (x < 0 || x >= g.fgW || y < 0 || y >= g.fgH) break;
            if (g.fg[y * g.fgW + x] < 0.35f) break;
            last = d;
            any = true;
        }
        return any ? last : fallback;
    }

    private static float hpXof(Geom g) { return (g.lhx + g.rhx) * 0.5f; }
    private static float hpYof(Geom g) { return (g.lhy + g.rhy) * 0.5f; }

    /**
     * 在躯干轴向位置 u 处，求左右臂折线在「同一轴向切片」上的有向法向距离。
     * 取上臂与前臂两段在 u 处插值点的最小者，保证肘部切换不会产生阶跃
     * （两段的 u 插值结果在肘部相等，天然连续）。
     */
    private static float armSignedNormal(Geom g, float shX, float shY,
                                         float ux, float uy, float nx, float ny, float len, float u,
                                         float sx, float sy, float ex, float ey, float wx, float wy,
                                         float cxu, float cyu) {
        float best = Float.MAX_VALUE;
        // 上臂
        float u0 = ((sx - shX) * ux + (sy - shY) * uy) / len;
        float u1 = ((ex - shX) * ux + (ey - shY) * uy) / len;
        if (Math.abs(u1 - u0) > 1e-4f) {
            float ta = (u - u0) / (u1 - u0);
            if (ta >= -0.02f && ta <= 1.02f) {
                float tc = ta < 0f ? 0f : (ta > 1f ? 1f : ta);
                float px = sx + (ex - sx) * tc, py = sy + (ey - sy) * tc;
                float d = (px - cxu) * nx + (py - cyu) * ny;
                if (Math.abs(d) < Math.abs(best)) best = d;
            }
        }
        // 前臂
        u0 = ((ex - shX) * ux + (ey - shY) * uy) / len;
        u1 = ((wx - shX) * ux + (wy - shY) * uy) / len;
        if (Math.abs(u1 - u0) > 1e-4f) {
            float ta = (u - u0) / (u1 - u0);
            if (ta >= -0.02f && ta <= 1.02f) {
                float tc = ta < 0f ? 0f : (ta > 1f ? 1f : ta);
                float px = ex + (wx - ex) * tc, py = ey + (wy - ey) * tc;
                float d = (px - cxu) * nx + (py - cyu) * ny;
                if (Math.abs(d) < Math.abs(best)) best = d;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ 肢体构建

    /** 手臂：肩→肘→腕，弧形权重从三角肌下方起步（避免和窄肩重复叠加） */
    private static Limb buildArm(Geom g, float sw, float sx, float sy,
                                 float ex, float ey, float wx, float wy, float s) {
        if (sx == 0f && sy == 0f) return null;
        Limb l = new Limb();
        l.ax = sx; l.ay = sy; l.mx = ex; l.my = ey; l.bx = wx; l.by = wy;
        l.s = s;
        l.t0 = 0.02f; l.t1 = 1.00f;
        l.r = new float[NB];
        l.ro = new float[NB];
        float fb = 0.13f * sw;
        measureLimb(g, sx, sy, ex, ey, wx, wy, 0.34f * sw, fb, l.r);
        for (int i = 0; i < NB; i++) {
            float tail = Math.max(2f, 0.95f * l.r[i]);
            l.ro[i] = l.r[i] + tail;
        }
        return l;
    }

    /**
     * 腿：先判断「并腿 / 分腿」。
     *   并腿（两踝间距 < 0.42sw）：整对小腿用一条中轴线做整体压缩（中缝不撕开）；
     *   分腿：两腿各自独立压缩，并按两腿间距给内侧面收紧外边界。
     * 另外沿小腿采样分割蒙版，找裙摆下缘（两腿中线仍是前景的最大 t），
     * 让生效区间从裙摆下缘平滑升起 —— 长裙不会被拉伸变形。
     */
    private static Limb[] buildLegs(Geom g, float sw, float s) {
        float knD = (float) Math.hypot(g.lkx - g.rkx, g.lky - g.rky);
        float anD = (float) Math.hypot(g.lax - g.rax, g.lay - g.ray);
        float avgD = 0.5f * (knD + anD);
        boolean together = avgD < 0.42f * sw;

        if (together) {
            Limb l = new Limb();
            l.ax = (g.lkx + g.rkx) * 0.5f; l.ay = (g.lky + g.rky) * 0.5f;
            l.mx = l.ax; l.my = l.ay;
            l.bx = (g.lax + g.rax) * 0.5f; l.by = (g.lay + g.ray) * 0.5f;
            l.s = s;
            l.t0 = -0.08f; l.t1 = 1.10f;
            l.r = new float[NB];
            l.ro = new float[NB];
            float fb = 0.5f * avgD + 0.20f * sw;
            measureLimb(g, l.ax, l.ay, l.ax, l.ay, l.bx, l.by, 0.95f * sw, fb, l.r);
            for (int i = 0; i < NB; i++) {
                float tail = Math.max(2f, 0.95f * l.r[i]);
                l.ro[i] = l.r[i] + tail;
            }
            return new Limb[]{l};
        }

        float skirtT = skirtEndT(g, g.lkx, g.lky, g.lax, g.lay, g.rkx, g.rky, g.rax, g.ray);
        float t0 = Math.max(-0.10f, skirtT - 0.14f);

        Limb[] out = new Limb[2];
        for (int side = 0; side < 2; side++) {
            float knx = side == 0 ? g.lkx : g.rkx, kny = side == 0 ? g.lky : g.rky;
            float anx = side == 0 ? g.lax : g.rax, any_ = side == 0 ? g.lay : g.ray;
            float okx = side == 0 ? g.rkx : g.lkx, oky = side == 0 ? g.rky : g.lky;
            float oax = side == 0 ? g.rax : g.lax, oay = side == 0 ? g.ray : g.lay;

            Limb l = new Limb();
            l.ax = knx; l.ay = kny; l.mx = knx; l.my = kny;
            l.bx = anx; l.by = any_;
            l.s = s;
            l.t0 = t0; l.t1 = 1.10f;
            l.r = new float[NB];
            l.ro = new float[NB];
            measureLimb(g, knx, kny, knx, kny, anx, any_, 0.34f * sw, 0.16f * sw, l.r);

            // 外边界：外侧放宽，内侧被两腿间距夹住（中缝互不侵犯）
            float vx = anx - knx, vy = any_ - kny;
            float L = (float) Math.hypot(vx, vy);
            if (L < 4f) { L = 4f; vx = 0f; vy = 1f; }
            float ux2 = vx / L, uy2 = vy / L;
            float nx2 = -uy2, ny2 = ux2;
            for (int i = 0; i < NB; i++) {
                float t = i / (NB - 1f);
                float cxp = knx + vx * t, cyp = kny + vy * t;
                float oxp = okx + (oax - okx) * t, oyp = oky + (oay - oky) * t;
                float dLegs = (float) Math.hypot(oxp - cxp, oyp - cyp);
                // 判断这一站的正法向是否朝向另一条腿
                float innerSign = ((oxp - cxp) * nx2 + (oyp - cyp) * ny2) >= 0f ? 1f : -1f;
                float R = l.r[i];
                float ro = R + Math.max(2f, 0.95f * R);
                float capInner = 0.48f * dLegs;
                // 内侧面收紧（外侧不动）：用左右两半的对称近似，取保守值
                if (capInner < ro) ro = Math.max(R + 1.5f, capInner);
                l.ro[i] = ro;
                if (innerSign > 0f) { /* 仅记录，逐像素时对称处理 */ }
            }
            out[side] = l;
        }
        return out;
    }

    /** 沿小腿中线找裙摆下缘：中线仍然是前景的最大 t */
    private static float skirtEndT(Geom g, float lkx, float lky, float lax, float lay,
                                   float rkx, float rky, float rax, float ray) {
        if (g.fg == null || g.fgW <= 0) return -0.2f;
        float res = -0.2f;
        for (int i = 0; i <= 24; i++) {
            float t = i / 24f * 0.7f;
            float lx = lkx + (lax - lkx) * t, ly = lky + (lay - lky) * t;
            float rx = rkx + (rax - rkx) * t, ry = rky + (ray - rky) * t;
            int mx = Math.round((lx + rx) * 0.5f), my = Math.round((ly + ry) * 0.5f);
            if (mx >= 0 && mx < g.fgW && my >= 0 && my < g.fgH
                    && g.fg[my * g.fgW + mx] > 0.42f) res = t;
        }
        return res;
    }

    /**
     * 沿 3 点折线测量真实半宽（每站取 ±法向扫描分割边界），再中值 + 高斯平滑。
     * 无分割蒙版时用 fallback。
     */
    private static void measureLimb(Geom g, float ax, float ay, float mx, float my,
                                    float bx, float by, float maxR, float fallback,
                                    float[] out) {
        float l1 = (float) Math.hypot(mx - ax, my - ay);
        float l2 = (float) Math.hypot(bx - mx, by - my);
        float lt = Math.max(1f, l1 + l2);
        for (int i = 0; i < out.length; i++) {
            float sArc = i / (out.length - 1f);
            float dist = sArc * lt;
            float px, py, nx, ny;
            if (dist <= l1 || l2 < 1e-3f) {
                float t = l1 < 1e-3f ? 0f : dist / l1;
                px = ax + (mx - ax) * t; py = ay + (my - ay) * t;
                float dx = mx - ax, dy = my - ay;
                float dl = Math.max(1e-3f, (float) Math.hypot(dx, dy));
                nx = -dy / dl; ny = dx / dl;
            } else {
                float t = (dist - l1) / Math.max(1e-3f, l2);
                px = mx + (bx - mx) * t; py = my + (by - my) * t;
                float dx = bx - mx, dy = by - my;
                float dl = Math.max(1e-3f, (float) Math.hypot(dx, dy));
                nx = -dy / dl; ny = dx / dl;
            }
            float half = fallback;
            if (g.fg != null && g.fgW > 0) {
                float h = scanHalf(g, px, py, nx, ny, maxR);
                if (h > 0f) half = h;
            }
            out[i] = clamp(half, 0.40f * fallback, maxR);
        }
        // 中值 + 高斯，去掉分割毛刺
        median3(out);
        smooth1d(out, 3, 2);
    }

    /** 从 (px,py) 沿 ±法向扫描前景边界，返回半宽；失败返回 -1 */
    private static float scanHalf(Geom g, float px, float py, float nx, float ny, float maxR) {
        float l = 0f, r = 0f;
        boolean okL = false, okR = false;
        for (float d = 0f; d <= maxR; d += 1f) {
            if (!okL) {
                int x = Math.round(px - nx * d), y = Math.round(py - ny * d);
                if (x < 0 || x >= g.fgW || y < 0 || y >= g.fgH) { okL = true; l = d; }
                else if (g.fg[y * g.fgW + x] < 0.35f) { okL = true; l = d; }
            }
            if (!okR) {
                int x = Math.round(px + nx * d), y = Math.round(py + ny * d);
                if (x < 0 || x >= g.fgW || y < 0 || y >= g.fgH) { okR = true; r = d; }
                else if (g.fg[y * g.fgW + x] < 0.35f) { okR = true; r = d; }
            }
            if (okL && okR) break;
        }
        if (!okL || !okR) return -1f;
        float half = (l + r) * 0.5f;
        return half > 1.5f ? half : -1f;
    }

    // ------------------------------------------------------------------ 压缩核

    /**
     * 一维连续横向比例压缩：返回沿法向的采样偏移（a_src - a）。
     * s>0 缩窄（内容向内收），s<0 外扩。严格单调 → 不会折叠。
     */
    static float compressDelta(float a, float R, float RO, float s) {
        if (Math.abs(s) < 1e-5f || a <= 0f) return 0f;
        if (R < 2f) R = 2f;
        float ri = (1f - s) * R;
        float tailMin = Math.max(1.8f, 1.35f * Math.abs(s) * R);
        float rom = RO;
        if (s > 0f) {
            if (rom < R + tailMin) rom = R + tailMin;
        } else {
            if (rom < ri + tailMin) rom = ri + tailMin;
        }
        if (a >= rom) return 0f;
        if (a <= ri) {
            return a * (s / (1f - s));
        }
        float L = rom - ri;
        if (L < 1e-3f) return 0f;
        float tau = (a - ri) / L;
        float dF = rom - R;
        if (dF < 1e-3f) dF = 1e-3f;
        float m0 = Math.min(L / (1f - s), 2.4f * dF);
        float m1 = Math.min(L, 2.4f * dF);
        if (m0 < 0f) m0 = 0f;
        if (m1 < 0f) m1 = 0f;
        float t2 = tau * tau, t3 = t2 * tau;
        float h00 = 2f * t3 - 3f * t2 + 1f;
        float h10 = t3 - 2f * t2 + tau;
        float h01 = -2f * t3 + 3f * t2;
        float h11 = t3 - t2;
        float aSrc = h00 * R + h10 * m0 + h01 * rom + h11 * m1;
        return aSrc - a;
    }

    // ------------------------------------------------------------------ 应用到像素

    public static void applyTo(int[] argb, int w, int h, Field f, float scale,
                               float[] mask, int mw, int mh) {
        if (argb == null || f == null || w < 16 || h < 16) return;
        if (f.maxAbs <= 0.05f) return;
        final float sc = (scale > 0.05f) ? scale : 1f;
        final float invSc = 1f / sc;
        final int n = w * h;
        final int[] src = new int[n];
        System.arraycopy(argb, 0, src, 0, n);

        int x0 = Math.max(0, (int) Math.floor(f.bx0 * sc));
        int x1 = Math.min(w - 1, (int) Math.ceil(f.bx1 * sc));
        int y0 = Math.max(0, (int) Math.floor(f.by0 * sc));
        int y1 = Math.min(h - 1, (int) Math.ceil(f.by1 * sc));
        if (x1 <= x0 || y1 <= y0) return;

        final Torso t = f.torso;
        final Limb[] limbs = f.limbs;
        final int nl = limbs == null ? 0 : limbs.length;
        final boolean hasTorso = t != null
                && (Math.abs(t.sSh) > 1e-4f || Math.abs(t.sWaist) > 1e-4f || Math.abs(t.sHip) > 1e-4f);
        final float uSpan = U_MAX - U_MIN;

        for (int y = y0; y <= y1; y++) {
            final float wy = y * invSc;
            final int row = y * w;
            for (int x = x0; x <= x1; x++) {
                final float wx = x * invSc;
                float dxw = 0f, dyw = 0f;

                // ---------- 躯干 ----------
                if (hasTorso) {
                    float rx = wx - t.shX, ry = wy - t.shY;
                    float u = (rx * t.ux + ry * t.uy) / t.len;
                    if (u >= U_MIN && u <= U_MAX) {
                        float sU = t.sSh * bell(u, -0.18f, 0.04f, 0.38f)
                                + t.sWaist * bell(u, 0.16f, 0.58f, 1.05f)
                                + t.sHip * bell(u, 0.62f, 1.02f, 1.45f);
                        if (Math.abs(sU) > 1e-4f) {
                            if (sU > 0.20f) sU = 0.20f;
                            if (sU < -0.20f) sU = -0.20f;
                            float bf = (u - U_MIN) / uSpan * (NU - 1f);
                            int bi = (int) bf;
                            if (bi < 0) bi = 0;
                            if (bi > NU - 2) bi = NU - 2;
                            float bt = bf - bi;
                            float d = rx * t.nx + ry * t.ny;
                            float a = d < 0f ? -d : d;
                            float R, RO;
                            if (d < 0f) {
                                R = t.rN[bi] + (t.rN[bi + 1] - t.rN[bi]) * bt;
                                RO = t.roN[bi] + (t.roN[bi + 1] - t.roN[bi]) * bt;
                            } else {
                                R = t.rP[bi] + (t.rP[bi + 1] - t.rP[bi]) * bt;
                                RO = t.roP[bi] + (t.roP[bi + 1] - t.roP[bi]) * bt;
                            }
                            if (t.mul != null) sU *= t.mul[bi] + (t.mul[bi + 1] - t.mul[bi]) * bt;
                            float delta = compressDelta(a, R, RO, sU);
                            if (delta != 0f) {
                                float sgn = d < 0f ? -1f : 1f;
                                dxw = sgn * delta * t.nx;
                                dyw = sgn * delta * t.ny;
                            }
                        }
                    }
                }

                // ---------- 肢体 ----------
                for (int li = 0; li < nl; li++) {
                    Limb l = limbs[li];
                    // 最近点（两段折线）
                    float v1x = l.mx - l.ax, v1y = l.my - l.ay;
                    float v2x = l.bx - l.mx, v2y = l.by - l.my;
                    float L1 = (float) Math.hypot(v1x, v1y);
                    float L2 = (float) Math.hypot(v2x, v2y);
                    float LT = Math.max(1f, L1 + L2);

                    float d1 = segDist2(wx, wy, l.ax, l.ay, l.mx, l.my);
                    float d2 = segDist2(wx, wy, l.mx, l.my, l.bx, l.by);
                    boolean use1 = d1 <= d2;
                    float cpx, cpy, nxp, nyp, sArc;
                    if (use1) {
                        float t01;
                        if (L1 < 1e-3f) { t01 = 0f; nxp = 1f; nyp = 0f; }
                        else {
                            t01 = ((wx - l.ax) * v1x + (wy - l.ay) * v1y) / (L1 * L1);
                            if (t01 < 0f) t01 = 0f; else if (t01 > 1f) t01 = 1f;
                            nxp = -v1y / L1; nyp = v1x / L1;
                        }
                        cpx = l.ax + v1x * t01; cpy = l.ay + v1y * t01;
                        sArc = (t01 * L1) / LT;
                    } else {
                        float t12;
                        if (L2 < 1e-3f) { t12 = 0f; nxp = 1f; nyp = 0f; }
                        else {
                            t12 = ((wx - l.mx) * v2x + (wy - l.my) * v2y) / (L2 * L2);
                            if (t12 < 0f) t12 = 0f; else if (t12 > 1f) t12 = 1f;
                            nxp = -v2y / L2; nyp = v2x / L2;
                        }
                        cpx = l.mx + v2x * t12; cpy = l.my + v2y * t12;
                        sArc = (L1 + t12 * L2) / LT;
                    }
                    if (sArc < l.t0 - 0.25f || sArc > l.t1 + 0.25f) continue;

                    // 轴向权重：平滑起步/收尾
                    float wAx = smoothstep(l.t0, l.t0 + 0.12f, sArc)
                            * (1f - smoothstep(l.t1 - 0.12f, l.t1, sArc));
                    if (wAx <= 1e-3f) continue;
                    float sLoc = l.s * wAx;
                    if (Math.abs(sLoc) < 1e-4f) continue;

                    float bf = sArc * (NB - 1f);
                    int bi = (int) bf;
                    if (bi < 0) bi = 0;
                    if (bi > NB - 2) bi = NB - 2;
                    float bt = bf - bi;
                    // 像素到轴线最近点的距离
                    float dd = (float) Math.hypot(wx - cpx, wy - cpy);
                    float R = l.r[bi] + (l.r[bi + 1] - l.r[bi]) * bt;
                    float RO = l.ro[bi] + (l.ro[bi + 1] - l.ro[bi]) * bt;
                    if (dd >= RO) continue;
                    float delta = compressDelta(dd, R, RO, sLoc);
                    if (delta == 0f) continue;
                    // 位移沿法向，方向由像素位于轴线哪一侧决定
                    float sgn = ((wx - cpx) * nxp + (wy - cpy) * nyp) < 0f ? -1f : 1f;
                    dxw += sgn * delta * nxp;
                    dyw += sgn * delta * nyp;
                }

                if (dxw == 0f && dyw == 0f) continue;
                // compressDelta 返回的是「源位置偏移」(a_src - a)：缩窄时源在更外侧，
                // 所以采样坐标 = x + 位移。之前写成 x - 位移，等于把内侧内容往外拉 → 所有滑杆反向变宽。
                float sxf = x + dxw * sc;
                float syf = y + dyw * sc;
                if (sxf < 0f) sxf = 0f; else if (sxf > w - 1.001f) sxf = w - 1.001f;
                if (syf < 0f) syf = 0f; else if (syf > h - 1.001f) syf = h - 1.001f;
                int ix = (int) sxf, iy = (int) syf;
                float ax = sxf - ix, ay = syf - iy;
                int ix1 = Math.min(w - 1, ix + 1), iy1 = Math.min(h - 1, iy + 1);
                int c00 = src[iy * w + ix], c10 = src[iy * w + ix1];
                int c01 = src[iy1 * w + ix], c11 = src[iy1 * w + ix1];
                argb[row + x] = bilinear(c00, c10, c01, c11, ax, ay);
            }
        }
    }

    // ------------------------------------------------------------------ 工具

    private static float clampf(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }

    private static float segDist2(float px, float py, float ax, float ay, float bx, float by) {
        float vx = bx - ax, vy = by - ay;
        float wx = px - ax, wy = py - ay;
        float ll = vx * vx + vy * vy;
        float t = ll > 1e-4f ? (wx * vx + wy * vy) / ll : 0f;
        if (t < 0f) t = 0f; else if (t > 1f) t = 1f;
        float dx = wx - t * vx, dy = wy - t * vy;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

    static float smoothstep(float e0, float e1, float x) {
        float t = (x - e0) / Math.max(1e-5f, e1 - e0);
        if (t < 0f) t = 0f; else if (t > 1f) t = 1f;
        return t * t * (3f - 2f * t);
    }

    /** 钟形：u0 处 0 → uc 处 1 → u1 处 0（C1 连续） */
    static float bell(float u, float u0, float uc, float u1) {
        if (u <= uc) return smoothstep(u0, uc, u);
        return 1f - smoothstep(uc, u1, u);
    }

    private static void smooth1d(float[] a, int r, int passes) {
        int n = a.length;
        if (n < 3) return;
        float[] tmp = new float[n];
        for (int p = 0; p < passes; p++) {
            for (int i = 0; i < n; i++) {
                int lo = i - r < 0 ? 0 : i - r;
                int hi = i + r > n - 1 ? n - 1 : i + r;
                float s = 0f;
                for (int k = lo; k <= hi; k++) s += a[k];
                tmp[i] = s / (hi - lo + 1);
            }
            System.arraycopy(tmp, 0, a, 0, n);
        }
    }

    private static void median3(float[] a) {
        int n = a.length;
        float[] src = a.clone();
        for (int i = 0; i < n; i++) {
            float x = src[i > 0 ? i - 1 : 0], y = src[i], z = src[i < n - 1 ? i + 1 : n - 1];
            float m = Math.max(Math.min(x, y), Math.min(Math.max(x, y), z));
            a[i] = m;
        }
    }

    private static int bilinear(int c00, int c10, int c01, int c11, float tx, float ty) {
        int a = lerpCh((c00 >>> 24), (c10 >>> 24), (c01 >>> 24), (c11 >>> 24), tx, ty);
        int r = lerpCh((c00 >> 16) & 0xFF, (c10 >> 16) & 0xFF, (c01 >> 16) & 0xFF, (c11 >> 16) & 0xFF, tx, ty);
        int g = lerpCh((c00 >> 8) & 0xFF, (c10 >> 8) & 0xFF, (c01 >> 8) & 0xFF, (c11 >> 8) & 0xFF, tx, ty);
        int b = lerpCh(c00 & 0xFF, c10 & 0xFF, c01 & 0xFF, c11 & 0xFF, tx, ty);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static int lerpCh(int a, int b, int c, int d, float tx, float ty) {
        float ab = a + (b - a) * tx;
        float cd = c + (d - c) * tx;
        int v = Math.round(ab + (cd - ab) * ty);
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
