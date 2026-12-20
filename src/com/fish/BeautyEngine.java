package com.fish;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;

import com.fish.lumixhdr.FaceFind;
import com.fish.lumixhdr.FlashLook;
import com.fish.lumixhdr.Makeup;
import com.fish.lumixhdr.OutputStore;
import com.fish.lumixhdr.Portrait;
import com.fish.lumixhdr.RunLog;
import com.fish.lumixhdr.BodySeg;
import com.fish.lumixhdr.BodyPose;
import com.fish.lumixhdr.DepthFlash;
import com.fish.lumixhdr.Relight;
import com.fish.lumixhdr.BodySlim;
import com.fish.lumixhdr.SkinTone;
import com.fish.lumixhdr.SlimFit;
import com.fish.lumixhdr.SpotInpaint;

/**
 * 全分辨率美化引擎（人像美化页「完成」和「新照片自动美化」共用）。
 *
 * 流程：
 *   ① 工作分辨率（长边 1600）定位主脸 + 建皮肤遮罩 + 算瘦脸位移场
 *   ② 全分辨率解码
 *   ③ 皮肤：遮罩从工作分辨率上采样到全分辨率人脸区域 → 磨皮/美白/肤色均匀/祛斑/亮眼/立体感
 *   ④ 闪光：整图按 256 行条带做线性域补光/压暗/暗角/色温（FlashLook）
 *   ⑤ 塑形：全分辨率区域反向采样 src(x-dx, y-dy)（大眼也在同一张位移场里）
 *   ⑥ 编码另存「原名 + suffix」，不覆盖原图（MediaStore 登记，相册可见）
 *
 * 内存：全分辨率位图 1 张（GPU/native）+ 区域数组（≤3MP），Java 堆峰值 <120MB。
 */
public final class BeautyEngine {

    /** 工作分辨率长边（定位/遮罩/位移场） */
    public static final int WORK_SIDE = 1600;
    /** 预览磨皮半径基准（1600 基准） */
    public static final int BASE_RAD_MUL = 100;

    private BeautyEngine() { }

    /**
     * v80：基础调整（曝光/对比度/高光/阴影/饱和度/色温）。
     * 人像美化页「调整」分组在调 applyFull 之前写进来、引擎读到后立刻清空，
     * 这样既不影响其它调用方，也不需要改 applyFull 的签名（多处调用）。
     */
    public static volatile int[] pendingAdjust = null;

    /**
     * v83：3D 光影重绘参数（Relight.P_*，6 项）。
     * 与 pendingAdjust 同一机制：页面在调 applyFull 之前写进来、引擎读到后立刻清空，
     * 不改 applyFull 的签名（多处调用）。null / 全 0 = 未启用，引擎完全不进新代码路径。
     */
    public static volatile int[] pendingRelight = null;

    /**
     * v84：AI 祛痘祛斑参数（SpotInpaint / MI-GAN），与 pendingAdjust 同一机制：
     * 页面在调 applyFull 之前写进来、引擎进函数就取走并清空，不改 applyFull 的签名。
     * 数组布局：{@link #SPOT_ON} 开关（0/1）、{@link #SPOT_STRENGTH} 强度 0..100、
     * {@link #SPOT_CLUSTERS} 单图最多簇数（&lt;=0 用 SpotInpaint 默认 8）。
     * null / 开关 0 / 强度 0 = 未启用，引擎完全不进 AI 代码路径，出图与改动前逐字节一致。
     */
    public static volatile int[] pendingSpot = null;
    /** pendingSpot 下标：开关（0 = 关） */
    public static final int SPOT_ON = 0;
    /** pendingSpot 下标：强度 0..100（0 = 不处理） */
    public static final int SPOT_STRENGTH = 1;
    /** pendingSpot 下标：单图最多处理簇数（<=0 用默认 8） */
    public static final int SPOT_CLUSTERS = 2;

    /** 默认美化参数（11 项）：磨皮/半径/美白/肤色均匀/祛斑/亮眼 + 塑形(自然) + 大眼/立体感 */
    public static int[] defaultParams() {
        // v23：16 项，顺序与 BeautyPage.P_NAMES 一致
        // 磨皮 柔焦 祛斑 美白 均匀 亮眼 | 瘦脸 下颌线 下巴 大眼 瘦鼻翼 微笑唇 立体 收腰 窄肩 瘦手臂
        return new int[]{40, 50, 20, 18, 25, 20, 15, 10, 10, 0, 0, 0, 0, 0, 0, 0, 0, 0};   // v36: 18 项（+收胯/瘦腿）
    }

    /** 默认闪光参数（默认关：全 0、中性色温） */
    public static int[] defaultFlash() {
        return new int[]{0, 0, 60, 0, 60, 0, 0};   // v23: 7 项（fill darken fexp bgatten feather vignette temp），默认全关、羽化 60
    }

    /** 处理结果（给 run-log / UI 用） */
    public static final class Result {
        public String message = "";
        public String outPath = "";
        public String outName = "";
        public long bytes;
        public long costMs, planMs, skinMs, flashMs, warpMs, makeupMs;
        public int faces;
        public boolean trusted = true;
        public String gate = "";
        public String faceInfo = "";
        public String bodyInfo = "";
        public String flashInfo = "";
        public long depthMs;
        public long bodyMs;
        public String fieldInfo = "";
        public String makeupInfo = "";
        public String relightInfo = "";
        public long relightMs;
        /** v84：AI 祛痘状态文案（未启用时保持空串）与耗时 */
        public String spotInfo = "";
        public long spotMs;
        public int outW, outH;
    }

    /**
     * @param vals   11 个滑杆参数（顺序见 BeautyPage.P_*）
     * @param flash  5 个闪光参数（FlashLook.P_*）
     * @param suffix 输出后缀，如 "-美化"（最终名 = 原名 + suffix + ".jpg"）
     */
    public static Result applyFull(Context ctx, File src, int[] vals, int[] flash, String suffix) {
        return applyFull(ctx, src, vals, flash, null, null, suffix);
    }

    /** @param tone 6 个肤色参数（SkinTone.P_*），null/全 0 = 不变 */
    public static Result applyFull(Context ctx, File src, int[] vals, int[] flash, int[] tone, String suffix) {
        return applyFull(ctx, src, vals, flash, tone, null, suffix);
    }

    /**
     * @param makeup 9 个化妆参数（Makeup.P_*），null/强度全 0 = 不化妆
     */
    public static Result applyFull(Context ctx, File src, int[] vals, int[] flash, int[] tone,
                                   int[] makeup, String suffix) {
        Result res = new Result();
        final long t0 = System.currentTimeMillis();
        Bitmap work = null, full = null;
        // 「光影」参数：进函数就取走并清空（早退路径也不会把它留给下一次调用）
        final int[] relight = pendingRelight;
        pendingRelight = null;
        // v84：「AI 祛痘」参数：进函数就取走并清空（早退路径也不会留给下一次调用）。
        // 只有「开关非 0 且强度 > 0」才认为启用 —— 关闭时下面任何 AI 分支都不进，
        // 也不会调用 SpotInpaint.available()（那会建 ORT 会话）。
        final int[] spot = pendingSpot;
        pendingSpot = null;
        final boolean spotOn = spot != null && spot.length > SPOT_STRENGTH
                && spot[SPOT_ON] != 0 && spot[SPOT_STRENGTH] > 0;
        final int spotStrength = spotOn ? clamp(spot[SPOT_STRENGTH], 0, 100) : 0;
        final int spotClusters = (spotOn && spot.length > SPOT_CLUSTERS) ? spot[SPOT_CLUSTERS] : 0;
        byte[] spotSkinW = null, spotProtW = null;   // 工作分辨率遮罩（AI 步骤用）
        final int P_SMOOTH = BeautyPage.P_SMOOTH, P_WHITEN = BeautyPage.P_WHITEN,
                P_EVEN = BeautyPage.P_EVEN, P_SPOT = BeautyPage.P_SPOT, P_EYES = BeautyPage.P_EYES,
                P_CHEEK = BeautyPage.P_CHEEK, P_JAW = BeautyPage.P_JAW, P_CHIN = BeautyPage.P_CHIN,
                P_EYEBIG = BeautyPage.P_EYEBIG, P_NOSETHIN = BeautyPage.P_NOSETHIN,
            P_SMILE = BeautyPage.P_SMILE, P_CONTOUR = BeautyPage.P_CONTOUR;
        try {
            work = BeautyPage.decodeUpright(src, WORK_SIDE);
            if (work == null) { res.message = "无法解码原图"; return res; }
            final int ww = work.getWidth(), wh = work.getHeight();
            FaceFind.Found ff = FaceFind.find(work, ctx);
            SlimFit.Geom gw = ff.geom;
            res.faces = ff.faces;
            if (gw == null) { res.message = "没有识别到可用的人脸，未保存"; return res; }
            String gate = SlimFit.check(gw, ww, wh);
            boolean trusted = (gate == null);
            res.trusted = trusted;
            res.gate = gate == null ? "" : gate;
            res.faceInfo = gw.info();
            SlimFit.Field field = trusted ? SlimFit.build(gw, ww, wh,
                    vals[P_CHEEK], vals[P_JAW], vals[P_CHIN], vals[P_EYEBIG],
                    vals[P_NOSETHIN], vals[P_SMILE]) : null;
            res.fieldInfo = field == null ? "" : field.info;
            // 模拟闪光：低频背景亮度图（「背景本来就亮的地方少补」）——必须在 work 位图回收前取
            final boolean flashOnEarly = flash != null && !FlashLook.isOff(flash);
            FlashLook.Bg flashBg = null;
            if (flashOnEarly) {
                try {
                    int[] wpb = new int[ww * wh];
                    work.getPixels(wpb, 0, ww, 0, 0, ww, wh);
                    flashBg = FlashLook.lumaFrom(wpb, ww, wh);
                    wpb = null;
                } catch (Throwable ignored) { }
            }
            // v13.3 化妆：478 点区域遮罩在工作分辨率建一次（区域上采样到全分辨率人脸区）
            final boolean makeupOn = makeup != null && Makeup.isOn(makeup) && gw.lm != null;
            Makeup.Plan mkPlan = null;
            if (makeupOn) {
                long tm = System.currentTimeMillis();
                mkPlan = Makeup.build(gw.lm, ww, wh, gw.fw, gw.fh);
                res.makeupMs = System.currentTimeMillis() - tm;
                res.makeupInfo = mkPlan.log;
            }
            // v19：只调肤色（皮肤滑杆全 0）时也要建皮肤蒙版，否则下面会退回整图改色 —— 环境跟着变色
            boolean tonePre = tone != null && !SkinTone.isOff(tone);
            boolean skin = vals[P_SMOOTH] > 0 || vals[P_WHITEN] > 0 || vals[P_EVEN] > 0
                    || vals[P_SPOT] > 0 || vals[P_EYES] > 0 || vals[P_CONTOUR] > 0;
            int[] bodyROI = null;   // v32：身体 bbox（工作分辨率），皮肤 ROI 按它扩大
            float[] bodySegM = null;   // v36：人物分割（MLS 门控用，工作分辨率）
            Portrait.Plan wplan = null;
            long tPlan = 0;
            // v84：AI 祛痘也要工作分辨率的皮肤/保护遮罩；开关关闭时条件与改动前完全一致
            if (skin || tonePre || spotOn) {
                long tp = System.currentTimeMillis();
                int[] wp = new int[ww * wh];
                work.getPixels(wp, 0, ww, 0, 0, ww, wh);
                byte[] wr = new byte[ww * wh], wg = new byte[ww * wh], wb = new byte[ww * wh];
                for (int i = 0; i < wp.length; i++) {
                    int c = wp[i];
                    wr[i] = (byte) ((c >> 16) & 0xFF);
                    wg[i] = (byte) ((c >> 8) & 0xFF);
                    wb[i] = (byte) (c & 0xFF);
                }
                wp = null;
                Portrait.Params pp = portraitParams(vals);
                Portrait.Face pf = toFace(gw);
                // v26：先跑一次人物分割，把身体范围并进皮肤遮罩（与 HTML 一致）
                byte[] bodySkin = null;
                try {
                    long tb0 = System.currentTimeMillis();
                    float[] seg = BodySeg.mask(ctx, work, ww, wh);
                    if (seg != null) {
                        bodySkin = new byte[ww * wh];
                        for (int si = 0; si < bodySkin.length; si++) {
                            float v = seg[si];
                            if (v < 0f) v = 0f; else if (v > 1f) v = 1f;
                            bodySkin[si] = (byte) Math.round(v * 255f);
                        }
                        res.bodyInfo = "皮肤遮罩含身体区域";
                        // v32：同时记下身体 bbox —— 皮肤 ROI 要按它扩大，否则身体永远在 ROI 外
                        int bx0 = ww, by0 = wh, bx1 = -1, by1 = -1;
                        for (int bi = 0; bi < bodySkin.length; bi++) {
                            if ((bodySkin[bi] & 0xFF) > 127) {
                                int bxx = bi % ww, byy = bi / ww;
                                if (bxx < bx0) bx0 = bxx;
                                if (bxx > bx1) bx1 = bxx;
                                if (byy < by0) by0 = byy;
                                if (byy > by1) by1 = byy;
                            }
                        }
                        if (bx1 > bx0 && by1 > by0) bodyROI = new int[]{bx0, by0, bx1, by1};
                    }
                    res.bodyMs = System.currentTimeMillis() - tb0;
                } catch (Throwable bt) {
                    Log.d("LumixBeauty", "皮肤遮罩分割失败：" + bt);
                }
                wplan = Portrait.buildPlan(wr, wg, wb, ww, wh, new Portrait.Face[]{pf}, 100, pp, null, bodySkin);
                wr = wg = wb = null;
                // v84：③ 步结束会把 wplan.mask / wplan.protect 置空，这里先留一份引用给 AI 步骤
                if (spotOn && wplan != null) { spotSkinW = wplan.mask; spotProtW = wplan.protect; }
                // 遮罩来源写进日志：478 点真实轮廓多边形 / 椭圆回落
                res.faceInfo = gw.info() + " · 遮罩=" + wplan.maskSrc;
                tPlan = System.currentTimeMillis() - tp;
            }
            // ---------- ③' 身体塑形几何（工作分辨率跑分割，全分辨率再 apply）----------
            BodySlim.Geo bodyGeo = null;          // 旧链路（姿态失败时兜底）
            BodyPose.Result bodyPose = null;      // v38：真实骨骼链路
            int[] bodyP = null;
            if (vals != null && vals.length > BeautyPage.P_SLIM_ARM) {
                int bq1 = vals[BeautyPage.P_SLIM_WAIST];
                int bq2 = vals[BeautyPage.P_SLIM_SHOULDER];
                int bq3 = vals[BeautyPage.P_SLIM_ARM];
                int bq4 = (vals.length > BeautyPage.P_SLIM_HIP) ? vals[BeautyPage.P_SLIM_HIP] : 0;
                int bq5 = (vals.length > BeautyPage.P_SLIM_LEG) ? vals[BeautyPage.P_SLIM_LEG] : 0;
                if (bq1 > 0 || bq2 > 0 || bq3 > 0 || bq4 > 0 || bq5 > 0) {
                    long tb0 = System.currentTimeMillis();
                    int hq = (vals.length > BeautyPage.P_SLIM_HIP) ? vals[BeautyPage.P_SLIM_HIP] : 0;
                    int lq = (vals.length > BeautyPage.P_SLIM_LEG) ? vals[BeautyPage.P_SLIM_LEG] : 0;
                    bodyP = new int[]{bq1, bq2, bq3, hq, lq};
                    try {
                        // v38 主链路：分割 + RTMPose-s 真实骨骼
                        bodyPose = BodyPose.compute(ctx, work, ww, wh);
                        if (bodyPose != null) {
                            bodySegM = bodyPose.seg;
                            res.bodyInfo = bodyPose.info;
                            // 身体 bbox（给皮肤 ROI 用）
                            int bx0 = ww, by0 = wh, bx1 = -1, by1 = -1;
                            float[] sg = bodyPose.seg;
                            for (int bi = 0; bi < sg.length; bi++) {
                                if (sg[bi] > 0.5f) {
                                    int bxx = bi % ww, byy = bi / ww;
                                    if (bxx < bx0) bx0 = bxx;
                                    if (bxx > bx1) bx1 = bxx;
                                    if (byy < by0) by0 = byy;
                                    if (byy > by1) by1 = byy;
                                }
                            }
                            if (bx1 > bx0 && by1 > by0) bodyROI = new int[]{bx0, by0, bx1, by1};
                        } else {
                            // 兜底：姿态不可用时退回纯分割几何（效果差但不会完全没反应）
                            float[] seg = BodySeg.mask(ctx, work, ww, wh);
                            if (seg != null) {
                                bodySegM = seg;
                                bodyGeo = BodySlim.buildGeo(seg, ww, wh);
                                if (bodyGeo != null) {
                                    res.bodyInfo = "姿态失败，退回分割几何 " + bodyGeo.info();
                                    bodyROI = new int[]{bodyGeo.bx0, bodyGeo.by0, bodyGeo.bx1, bodyGeo.by1};
                                }
                            }
                        }
                    } catch (Throwable bt) {
                        res.bodyInfo = "身体塑形异常 " + bt;
                    }
                    if (bodyPose == null && bodyGeo == null) res.bodyInfo = "骨骼/分割都失败（跳过身体塑形）";
                    res.bodyMs = System.currentTimeMillis() - tb0;
                }
            }
            work.recycle();
            work = null;

            full = BeautyPage.decodeUpright(src, 0);
            if (full == null) { res.message = "无法解码全分辨率原图"; return res; }
            if (!full.isMutable()) {
                Bitmap m = full.copy(Bitmap.Config.ARGB_8888, true);
                try { full.recycle(); } catch (Throwable ignored) { }
                full = m;
            }
            final int fullW = full.getWidth(), fullH = full.getHeight();
            res.outW = fullW;
            res.outH = fullH;
            SlimFit.Geom gF = scaleGeom(gw, ww, wh, fullW, fullH);

            // v14：把 ③ 步的脸部蒙版与 ROI 记下来，供 ④ 步肤色变换限定使用
            byte[] toneMask = null;
            int toneX0 = 0, toneY0 = 0, toneW = 0, toneH = 0;
            // ---------- ③ 皮肤：全分辨率区域 ----------
            if (skin && wplan != null) {
                long ts = System.currentTimeMillis();
                int ed = Math.round(gF.ed);
                int ccx = Math.round(gF.cx);
                int ccy = Math.round(gF.cy + 0.22f * ed);
                int rx = Math.round(ed * 1.12f * 1.45f) + 6;
                int ry = Math.round(ed * 1.42f * 1.45f) + 6;
                // v32：皮肤遮罩里已经并入了身体分割区域，处理范围必须跟着放大 ——
                // 否则身体（脖子/手臂）永远落在 ROI 之外，脸美颜了身体没变，肤色不一致。
                if (bodyROI != null) {
                    final float sx = fullW / (float) ww, sy = fullH / (float) wh;
                    int bx0 = Math.round(bodyROI[0] * sx) - 4;
                    int by0 = Math.round(bodyROI[1] * sy) - 4;
                    int bx1 = Math.round(bodyROI[2] * sx) + 4;
                    int by1 = Math.round(bodyROI[3] * sy) + 4;
                    ccx = (bx0 + bx1) / 2;
                    ccy = (by0 + by1) / 2;
                    rx = Math.max(rx, (bx1 - bx0) / 2);
                    ry = Math.max(ry, (by1 - by0) / 2);
                }
                int rx0 = clamp(ccx - rx, 0, fullW), rx1 = clamp(ccx + rx, 0, fullW);
                int ry0 = clamp(ccy - ry, 0, fullH), ry1 = clamp(ccy + ry, 0, fullH);
                int rw = rx1 - rx0, rh = ry1 - ry0;
                if (rw > 8 && rh > 8) {
                    byte[] mask = new byte[rw * rh];
                    toneMask = mask; toneX0 = rx0; toneY0 = ry0; toneW = rw; toneH = rh;
                    byte[] prot = new byte[rw * rh];
                    byte[] eye = null, core = null, coreR = null;
                    upsampleMask(wplan.mask, ww, wh, mask, rw, rh, rx0, ry0, fullW, fullH);
                    upsampleMask(wplan.protect, ww, wh, prot, rw, rh, rx0, ry0, fullW, fullH);
                    if (vals[P_EYES] > 0 && wplan.eye != null) {
                        eye = new byte[rw * rh];
                        upsampleMask(wplan.eye, ww, wh, eye, rw, rh, rx0, ry0, fullW, fullH);
                    }
                    if (vals[P_CONTOUR] > 0 && wplan.core != null) {
                        core = new byte[rw * rh];
                        coreR = new byte[rw * rh];
                        upsampleMask(wplan.core, ww, wh, core, rw, rh, rx0, ry0, fullW, fullH);
                        upsampleMask(wplan.coreR, ww, wh, coreR, rw, rh, rx0, ry0, fullW, fullH);
                    }
                    int[] rp = new int[rw * rh];
                    full.getPixels(rp, 0, rw, rx0, ry0, rw, rh);
                    byte[] rr = new byte[rw * rh], gg = new byte[rw * rh], bb = new byte[rw * rh];
                    for (int i = 0; i < rp.length; i++) {
                        int c = rp[i];
                        rr[i] = (byte) ((c >> 16) & 0xFF);
                        gg[i] = (byte) ((c >> 8) & 0xFF);
                        bb[i] = (byte) (c & 0xFF);
                    }
                    Portrait.Params pp = portraitParams(vals);
                    Portrait.Plan rplan = new Portrait.Plan();
                    rplan.w = rw;
                    rplan.h = rh;
                    rplan.faceW = gF.fw;          // v13.4 肤色均匀半径 = 0.12×脸宽（全分辨率）
                    rplan.p = pp;
                    rplan.mask = mask;
                    rplan.protect = prot;
                    rplan.eye = eye;
                    rplan.core = core;
                    rplan.coreR = coreR;
                    rplan.beautyActive = true;
                    rplan.radMul = radMulFor(vals, Math.max(fullW, fullH));
                    rplan.applyBeauty(rr, gg, bb, rw, rh);
                    for (int i = 0; i < rp.length; i++) {
                        rp[i] = 0xFF000000 | ((rr[i] & 0xFF) << 16) | ((gg[i] & 0xFF) << 8) | (bb[i] & 0xFF);
                    }
                    full.setPixels(rp, 0, rw, rx0, ry0, rw, rh);
                    rp = null; rr = gg = bb = null;
                }
                if (wplan != null) {
                    wplan.mask = null; wplan.protect = null; wplan.eye = null;
                    wplan.core = null; wplan.coreR = null;
                }
                res.skinMs = System.currentTimeMillis() - ts;
            }

            // ---------- ③a AI 祛痘祛斑（SpotInpaint / MI-GAN）----------
            // 独立步骤（方案 §3.2）：不替换 Portrait.applyBeauty 的阈值祛斑。
            // spotOn=false（开关关 / 强度 0 / 没走 pending 通道）时整段一步都不走；
            // apply 返回 null（未启用 / 模型不可用 / 失败 / 没找到斑点）时不动 full，
            // 现有阈值祛斑的结果原样保留。
            if (spotOn && spotSkinW != null) {
                long tsp = System.currentTimeMillis();
                try {
                    if (!SpotInpaint.available(ctx)) {
                        res.spotInfo = "模型未就绪，保持现有祛斑（" + SpotInpaint.status() + "）";
                    } else {
                        // 只取脸部区域（不并入身体 bbox）：AI 只修痘印/斑点，
                        // 身体范围会把裁剪块与簇数放大很多，内存与耗时都不可控。
                        final int ed = Math.round(gF.ed);
                        final int ccx = Math.round(gF.cx);
                        final int ccy = Math.round(gF.cy + 0.22f * ed);
                        final int rx = Math.round(ed * 1.12f * 1.45f) + 6;
                        final int ry = Math.round(ed * 1.42f * 1.45f) + 6;
                        int sx0 = clamp(ccx - rx, 0, fullW), sx1 = clamp(ccx + rx, 0, fullW);
                        int sy0 = clamp(ccy - ry, 0, fullH), sy1 = clamp(ccy + ry, 0, fullH);
                        int sw = sx1 - sx0, sh = sy1 - sy0;
                        if (sw > 32 && sh > 32) {
                            // 遮罩按 apply 的约定：长度 = 位图宽×高（这里是脸部区域 sw×sh）
                            byte[] skinM = new byte[sw * sh];
                            byte[] protM = new byte[sw * sh];
                            upsampleMask(spotSkinW, ww, wh, skinM, sw, sh, sx0, sy0, fullW, fullH);
                            if (spotProtW != null) {
                                upsampleMask(spotProtW, ww, wh, protM, sw, sh, sx0, sy0, fullW, fullH);
                            }
                            Bitmap region = null, fixed = null;
                            try {
                                region = Bitmap.createBitmap(full, sx0, sy0, sw, sh);
                                fixed = SpotInpaint.apply(ctx, region, skinM, protM, spotStrength, spotClusters);
                                if (fixed != null && fixed.getWidth() == sw && fixed.getHeight() == sh) {
                                    int[] op = new int[sw * sh];
                                    fixed.getPixels(op, 0, sw, 0, 0, sw, sh);
                                    full.setPixels(op, 0, sw, sx0, sy0, sw, sh);
                                    op = null;
                                    res.spotInfo = "AI 祛痘已生效（强度 " + spotStrength + "）";
                                } else {
                                    res.spotInfo = "AI 祛痘未生效（apply 返回 null），保持现有祛斑";
                                }
                            } finally {
                                try { if (fixed != null && !fixed.isRecycled()) fixed.recycle(); } catch (Throwable ignored) { }
                                try { if (region != null && region != full && !region.isRecycled()) region.recycle(); } catch (Throwable ignored) { }
                            }
                        } else {
                            res.spotInfo = "人脸区域过小，跳过 AI 祛痘";
                        }
                    }
                } catch (Throwable st) {
                    res.spotInfo = "AI 祛痘异常，已回落现有祛斑：" + st;
                    Log.d("LumixBeauty", "AI 祛痘失败：" + st);
                }
                res.spotMs = System.currentTimeMillis() - tsp;
            }

            // ---------- ③b 化妆：478 关键点区域 + LAB 色度合成（全分辨率人脸区）----------
            if (makeupOn && mkPlan != null) {
                long tm = System.currentTimeMillis();
                final int ed = Math.round(gF.ed);
                final int ccx = Math.round(gF.cx);
                final int ccy = Math.round(gF.cy + 0.22f * ed);
                final int rx = Math.round(ed * 1.12f * 1.45f) + 6;
                final int ry = Math.round(ed * 1.42f * 1.45f) + 6;
                final int rx0 = clamp(ccx - rx, 0, fullW), rx1 = clamp(ccx + rx, 0, fullW);
                final int ry0 = clamp(ccy - ry, 0, fullH), ry1 = clamp(ccy + ry, 0, fullH);
                final int rw = rx1 - rx0, rh = ry1 - ry0;
                if (rw > 8 && rh > 8) {
                    Makeup.Plan rmk = new Makeup.Plan();
                    rmk.w = rw;
                    rmk.h = rh;
                    rmk.lips = new byte[rw * rh];
                    rmk.gloss = new byte[rw * rh];
                    rmk.eye = new byte[rw * rh];
                    rmk.blush = new byte[rw * rh];
                    rmk.brow = new byte[rw * rh];
                    upsampleMask(mkPlan.lips, ww, wh, rmk.lips, rw, rh, rx0, ry0, fullW, fullH);
                    upsampleMask(mkPlan.gloss, ww, wh, rmk.gloss, rw, rh, rx0, ry0, fullW, fullH);
                    upsampleMask(mkPlan.eye, ww, wh, rmk.eye, rw, rh, rx0, ry0, fullW, fullH);
                    upsampleMask(mkPlan.blush, ww, wh, rmk.blush, rw, rh, rx0, ry0, fullW, fullH);
                    upsampleMask(mkPlan.brow, ww, wh, rmk.brow, rw, rh, rx0, ry0, fullW, fullH);
                    int[] mpx = new int[rw * rh];
                    full.getPixels(mpx, 0, rw, rx0, ry0, rw, rh);
                    byte[] mr = new byte[rw * rh], mg = new byte[rw * rh], mb = new byte[rw * rh];
                    for (int i = 0; i < mpx.length; i++) {
                        int c = mpx[i];
                        mr[i] = (byte) ((c >> 16) & 0xFF);
                        mg[i] = (byte) ((c >> 8) & 0xFF);
                        mb[i] = (byte) (c & 0xFF);
                    }
                    Makeup.apply(mr, mg, mb, rw, rh, rmk, makeup);
                    for (int i = 0; i < mpx.length; i++) {
                        mpx[i] = 0xFF000000 | ((mr[i] & 0xFF) << 16) | ((mg[i] & 0xFF) << 8) | (mb[i] & 0xFF);
                    }
                    full.setPixels(mpx, 0, rw, rx0, ry0, rw, rh);
                }
                res.makeupMs += System.currentTimeMillis() - tm;
            }

            // ---------- ④ 肤色 + 闪光：整图条带（肤色用色彩空间变换，闪光用线性域）----------
            boolean toneOn = tonePre;
            boolean flashOn = flash != null && !FlashLook.isOff(flash);
            // v83：「光影」参数全 0（Relight.isOff）→ relightOn=false，下面整条新路径一步都不走，
            // 出图与改动前逐字节一致（深度只是改用 depthPair 取同一份 pair.gain，数值与 depth() 相同）。
            final boolean relightOn = !Relight.isOff(relight);
            if (toneOn || flashOn || relightOn) {
                long tf = System.currentTimeMillis();
                int bandRows = 256;
                int[] band = new int[fullW * bandRows];
                int[] tmp = new int[fullW * bandRows];
                int[] out = new int[fullW * bandRows];
                // 闪光增益场整图只建一次（exp 形 + σ=0.35×脸宽 高斯平滑 + 粗网格双线性）
                // v20：深度驱动闪光（移植自美颜算法模拟器）。失败自动退回旧径向补光。
                float[] depthGain = null;
                float[] depthMap = null;
                Relight.Field relightField = null;
                if (flashOn || relightOn) {
                    try {
                        long td = System.currentTimeMillis();
                        // v83：一次推理同时拿两份深度 —— pair.gain 喂现有增益场（与 depth() 逐字节相同），
                        // pair.normal 留给光影。不能 depth() + depthForNormals()，那样会推理两次（单次 4~8s）。
                        DepthFlash.DepthPair pair = DepthFlash.depthPair(ctx, full, fullW, fullH);
                        depthMap = (pair != null && flashOn) ? pair.gain : null;
                        if (depthMap != null) {
                            // 人物深度参考 = 脸部区域深度中位数（自动适应全景/特写）
                            float dRef = 0.45f;
                            try {
                                int fx = clamp(Math.round(gF.cx), 0, fullW - 1);
                                int fy = clamp(Math.round(gF.cy), 0, fullH - 1);
                                int rw2 = Math.max(6, Math.round(gF.fw * 0.45f));
                                float sum = 0f; int cnt = 0;
                                for (int yy = Math.max(0, fy - rw2); yy < Math.min(fullH, fy + rw2); yy++) {
                                    int row = yy * fullW;
                                    for (int xx = Math.max(0, fx - rw2); xx < Math.min(fullW, fx + rw2); xx++) {
                                        sum += depthMap[row + xx]; cnt++;
                                    }
                                }
                                if (cnt > 32) dRef = Math.max(0.12f, sum / cnt);
                            } catch (Throwable ignored) { }
                            depthGain = DepthFlash.buildGain(depthMap, fullW, fullH, flash, dRef);
                            res.flashInfo = "深度闪光 dRef=" + String.format("%.3f", dRef);
                        }
                        if (relightOn && pair != null && pair.normal != null) {
                            long tr = System.currentTimeMillis();
                            relightField = buildRelightField(pair.normal, fullW, fullH, relight, gF);
                            res.relightMs = System.currentTimeMillis() - tr;
                            res.relightInfo = (relightField == null) ? "光影场构建失败"
                                    : ("光影已启用 场=" + relightField.w + "x" + relightField.h);
                        }
                        res.depthMs = System.currentTimeMillis() - td;
                    } catch (Throwable dt) {
                        res.flashInfo = "深度闪光失败：" + dt;
                    }
                    if (flashOn && depthGain == null) {
                        // 退回旧的径向补光（光影单独启用时没有闪光增益可退回）
                        FlashLook.Field flashField0 = FlashLook.buildField(fullW, fullH, gF.cx, gF.cy, gF.fw, flash, flashBg);
                        final FlashLook.Field ff0 = flashField0;
                        for (int y = 0; y < fullH; y += 256) {
                            int rr = Math.min(256, fullH - y);
                            full.getPixels(band, 0, fullW, 0, y, fullW, rr);
                            FlashLook.applyField(band, out, fullW, rr, 0, y, ff0);
                            full.setPixels(out, 0, fullW, 0, y, fullW, rr);
                        }
                        res.flashInfo = (res.flashInfo == null ? "" : res.flashInfo) + " · 已退回径向补光";
                    }
                }
                for (int y = 0; y < fullH; y += bandRows) {
                    int rows = Math.min(bandRows, fullH - y);
                    full.getPixels(band, 0, fullW, 0, y, fullW, rows);
                    int[] cur = band;
                    if (toneOn) {
                        if (toneMask != null && toneW > 0 && toneH > 0) {
                            // 只改肤色蒙版内的像素；蒙版外（墙、花丛、衣服）原样不动
                            SkinTone.applyMasked(cur, tmp, fullW, rows, y, tone,
                                    toneMask, toneX0, toneY0, toneW, toneH);
                        } else {
                            SkinTone.apply(cur, tmp, fullW, rows, tone);
                        }
                        cur = tmp;
                    }
                    if (flashOn && depthGain != null) {
                        System.arraycopy(cur, 0, out, 0, fullW * rows);
                        DepthFlash.applyBand(out, fullW, rows, y, depthGain, depthMap, fullW, fullH, flash);
                        cur = out;
                    }
                    // v83：光影作为【独立一层】叠加在同一趟条带里（不替换 DepthFlash 的增益模型，
                    // 现有 7 项闪光参数的出图完全不受影响）；relightField 为 null（参数全 0）时不进来。
                    if (relightField != null) {
                        Relight.applyBand(cur, fullW, rows, y, relightField, fullW, fullH);
                    }
                    full.setPixels(cur, 0, fullW, 0, y, fullW, rows);
                }
                res.flashMs = System.currentTimeMillis() - tf;
            }

            // ---------- ⑤ 塑形：全分辨率区域反向采样 ----------
            if (field != null) {
                long tw = System.currentTimeMillis();
                final float s = (fullW / (float) ww + fullH / (float) wh) * 0.5f;
                final int maxD = Math.round(field.maxAbs * s) + 3;
                int x0 = clamp((int) Math.floor(field.bx0 * s) - maxD, 0, fullW);
                int x1 = clamp((int) Math.ceil((field.bx1 + 1) * s) + maxD, 0, fullW);
                int y0 = clamp((int) Math.floor(field.by0 * s) - maxD, 0, fullH);
                int y1 = clamp((int) Math.ceil((field.by1 + 1) * s) + maxD, 0, fullH);
                if (x1 - x0 > 8 && y1 - y0 > 8) {
                    final int pad = maxD + 4;
                    int sx0 = clamp(x0 - pad, 0, fullW), sx1 = clamp(x1 + pad, 0, fullW);
                    int sy0 = clamp(y0 - pad, 0, fullH), sy1 = clamp(y1 + pad, 0, fullH);
                    final int sw = sx1 - sx0, sh = sy1 - sy0;
                    final int ow = x1 - x0, oh = y1 - y0;
                    int[] srx = new int[sw * sh];
                    full.getPixels(srx, 0, sw, sx0, sy0, sw, sh);
                    int[] dst = new int[ow * oh];
                    SlimFit.warpRegion(srx, sw, sh, sx0, sy0, dst, ow, oh, x0, y0,
                            ww, wh, fullW, fullH, field);
                    full.setPixels(dst, 0, ow, x0, y0, ow, oh);
                    srx = null; dst = null;
                }
                res.warpMs = System.currentTimeMillis() - tw;
            }

            // ---------- ⑤' 身体塑形：收腰 / 窄肩 / 瘦手臂（全分辨率）----------
            if (bodyGeo != null && bodyP != null) {
                long tb = System.currentTimeMillis();
                try {
                    final float sScale = (fullW / (float) ww + fullH / (float) wh) * 0.5f;
                    int[] all = new int[fullW * fullH];
                    full.getPixels(all, 0, fullW, 0, 0, fullW, fullH);
                    boolean shaped = false;
                    if (bodyPose != null) {
                        // v38：真实骨骼链路（肩/腰/胯/腿都落在关节点上）
                        shaped = BodyPose.apply(all, fullW, fullH, bodyPose, sScale,
                                bodyP[0], bodyP[1], bodyP[2], bodyP[3], bodyP[4]);
                    }
                    if (!shaped && bodyGeo != null) {
                        // 兜底：旧分割几何
                        BodySlim.Geo gFull = bodyGeo.scaled(sScale);
                        com.fish.lumixhdr.BodyShapeMLS.apply(all, fullW, fullH, gFull,
                                bodySegM, ww, wh,
                                bodyP[0] / 100f, bodyP[1] / 100f, bodyP[2] / 100f,
                                -bodyP[3] / 100f,
                                bodyP[4] / 100f);
                    }
                    full.setPixels(all, 0, fullW, 0, 0, fullW, fullH);
                    all = null;
                } catch (Throwable bt) {
                    res.bodyInfo = (res.bodyInfo == null ? "" : res.bodyInfo) + " · apply异常 " + bt;
                }
                res.bodyMs = (res.bodyMs <= 0 ? 0 : res.bodyMs) + (System.currentTimeMillis() - tb);
            }

            // ---------- ⑤'' 基础调整（曝光/对比度/高光/阴影/饱和度/色温）----------
            if (pendingAdjust != null) {
                int[] adj = pendingAdjust;
                pendingAdjust = null;
                if (!com.fish.Adjust.isOff(adj)) {
                    try {
                        int[] ax = new int[fullW * fullH];
                        full.getPixels(ax, 0, fullW, 0, 0, fullW, fullH);
                        com.fish.Adjust.apply(ax, fullW, fullH, adj);
                        full.setPixels(ax, 0, fullW, 0, 0, fullW, fullH);
                        ax = null;
                    } catch (Throwable at) { }
                }
            }

            // ---------- ⑥ 另存（不覆盖原图）----------
            File dir = src.getParentFile();
            String base = src.getName().replaceAll("(?i)\\.(jpe?g|png)$", "");
            OutputStore.Written w = OutputStore.writeJpeg(ctx, full, dir.getAbsolutePath(),
                    base + suffix + ".jpg", "beauty:" + src.getName(), 92);
            long cost = System.currentTimeMillis() - t0;
            res.costMs = cost;
            res.planMs = tPlan;
            res.outPath = w.absPath == null ? "" : w.absPath;
            res.outName = w.name == null ? (base + suffix + ".jpg") : w.name;
            res.bytes = w.bytes;
            try { full.recycle(); } catch (Throwable ignored) { }
            full = null;
            res.message = (w.bytes > 0 ? "已保存 " : "已写文件 ") + res.outName
                    + "  " + fullW + "x" + fullH + "  " + (cost / 1000) + "." + (cost % 1000) / 100 + "s"
                    + (trusted ? "" : "（人脸框不可信，已跳过瘦脸）");
            LogSave(ctx, src, vals, flash, tone, makeup, relight, spot, suffix, res, trusted, gate, gw, field);
            return res;
        } catch (Throwable t) {
            res.message = "保存失败：" + t;
            return res;
        } finally {
            try { if (work != null && !work.isRecycled()) work.recycle(); } catch (Throwable ignored) { }
            try { if (full != null && !full.isRecycled()) full.recycle(); } catch (Throwable ignored) { }
        }
    }

    private static void LogSave(Context ctx, File src, int[] vals, int[] flash, int[] tone,
                                int[] makeup, int[] relight, int[] spot, String suffix,
                                Result r, boolean trusted, String gate,
                                SlimFit.Geom gw, SlimFit.Field field) {
        try {
            android.util.Log.d("LumixBeauty", "save" + ("-美化".equals(suffix) ? "" : "(" + suffix + ")")
                    + " out=" + r.outPath + " " + r.outW + "x" + r.outH
                    + " bytes=" + r.bytes + " cost=" + r.costMs + "ms plan=" + r.planMs
                    + " skin=" + r.skinMs + " flash=" + r.flashMs + " warp=" + r.warpMs
                    + " makeup=" + r.makeupMs + "ms(" + r.makeupInfo + ")"
                    + " faces=" + r.faces + " trusted=" + trusted + (gate == null ? "" : " gate=" + gate)
                    + " face=" + r.faceInfo + " field=" + (field == null ? "未变形" : r.fieldInfo)
                    + " relight=" + (r.relightInfo == null || r.relightInfo.length() == 0
                        ? "未启用" : (r.relightInfo + " " + r.relightMs + "ms"))
                    // v84：AI 祛痘未启用时不追加这个字段（默认档日志与改动前一致）
                    + (spotUsed(spot) ? (" spot=" + r.spotInfo + " " + r.spotMs + "ms") : ""));
        } catch (Throwable ignored) { }
        try {
            JSONObject o = new JSONObject();
            o.put("src", src.getAbsolutePath());
            o.put("out", r.outPath);
            o.put("out_name", r.outName);
            o.put("bytes", r.bytes);
            o.put("width", r.outW);
            o.put("height", r.outH);
            o.put("elapsed_ms", r.costMs);
            o.put("plan_ms", r.planMs);
            o.put("skin_ms", r.skinMs);
            o.put("flash_ms", r.flashMs);
            o.put("warp_ms", r.warpMs);
            o.put("makeup_ms", r.makeupMs);
            o.put("makeup", r.makeupInfo);
            o.put("faces", r.faces);
            o.put("face_trusted", trusted);
            o.put("face_gate", gate == null ? "" : gate);
            o.put("face", r.faceInfo);
            o.put("field", r.fieldInfo);
            JSONObject v = new JSONObject();
            for (int i = 0; i < BeautyPage.P_NAMES.length; i++) v.put(BeautyPage.P_NAMES[i], vals[i]);
            o.put("params", v);
            JSONObject f = new JSONObject();
            for (int i = 0; i < FlashLook.COUNT; i++) {
                f.put(i == FlashLook.P_TEMP ? "色温(-1冷/0中/1暖)" : FlashLook.NAMES[i], flash[i]);
            }
            o.put("flash", f);
            if (tone != null) {
                JSONObject t = new JSONObject();
                for (int i = 0; i < SkinTone.COUNT; i++) t.put("tone_" + i, tone[i]);
                o.put("tone", t);
            }
            if (makeup != null) {
                JSONObject mk = new JSONObject();
                for (int i = 0; i < Makeup.COUNT; i++) mk.put(Makeup.NAMES[i], makeup[i]);
                o.put("makeup", mk);
            }
            // v84：AI 祛痘启用时才写（是否启用 / 模型是否就绪 / apply 返回 null 的原因 / 耗时
            // 都在 spot_ai_info 里；SpotInpaint 与 ModelStore 自己也会各写一条 run-log 事件）
            if (spotUsed(spot)) {
                o.put("spot_ai_on", true);
                o.put("spot_ai_strength", spot[SPOT_STRENGTH]);
                o.put("spot_ai_clusters", spot.length > SPOT_CLUSTERS ? spot[SPOT_CLUSTERS] : 0);
                o.put("spot_ai_ms", r.spotMs);
                o.put("spot_ai_info", r.spotInfo);
            }
            // v83：光影参数全 0 时不写这个字段（默认档日志格式与改动前一致）
            if (relight != null && !Relight.isOff(relight)) {
                JSONObject rl = new JSONObject();
                for (int i = 0; i < Relight.COUNT; i++) rl.put(Relight.NAMES[i], relight[i]);
                o.put("relight", rl);
                o.put("relight_ms", r.relightMs);
                o.put("relight_info", r.relightInfo);
            }
            RunLog.appendEvent(ctx, "beauty_save", o);
        } catch (Throwable ignored) { }
    }

    /** v84：pendingSpot 是否真的启用了 AI 祛痘（开关非 0 且强度 > 0）。 */
    private static boolean spotUsed(int[] spot) {
        return spot != null && spot.length > SPOT_STRENGTH
                && spot[SPOT_ON] != 0 && spot[SPOT_STRENGTH] > 0;
    }

    // ---------------- 参数映射 / 几何工具 ----------------

    /** 11 个滑杆 → Portrait.Params（立体感用 PARAM_CONTOUR） */
    public static Portrait.Params portraitParams(int[] vals) {
        Portrait.Params pp = new Portrait.Params();
        pp.flashOn = false;
        pp.beautyOn = true;
        pp.slimOn = false;
        pp.total = 100;
        pp.v[Portrait.PARAM_SMOOTH] = clamp(vals[BeautyPage.P_SMOOTH], 0, 100);
        pp.v[Portrait.PARAM_WHITEN] = clamp(vals[BeautyPage.P_WHITEN], 0, 100);
        pp.v[Portrait.PARAM_EVEN] = clamp(vals[BeautyPage.P_EVEN], 0, 100);
        pp.v[Portrait.PARAM_EYES] = clamp(vals[BeautyPage.P_EYES], 0, 100);
        pp.v[Portrait.PARAM_SPOT] = clamp(vals[BeautyPage.P_SPOT], 0, 100);
        pp.v[Portrait.PARAM_CONTOUR] = clamp(vals[BeautyPage.P_CONTOUR], 0, 100);
        return pp;
    }

    /**
     * 磨皮半径滑杆（0~100）→ 盒式模糊半径倍率。
     * v13：上限提高 50%（40..210%，v12 是 40..140%），默认档 50 = 90% 不变（默认观感不变）。
     * 换算逻辑放在 Portrait（纯 Java），PC 台架与设备共用同一份实现。
     */
    public static int radMulFor(int[] vals, int longSide) {
        return Portrait.radMulFor(clamp(vals[BeautyPage.P_SMOOTH_R], 0, 100), longSide, WORK_SIDE);
    }

    public static Portrait.Face toFace(SlimFit.Geom g) {
        Portrait.Face f = new Portrait.Face();
        f.lm = g.lm;      // 478 点（真实下颌线/眼轮廓）→ Portrait 建多边形遮罩
        f.eyeDist = Math.max(6, Math.round(g.ed));
        f.lx = Math.round(g.ex1);
        f.ly = Math.round(g.ey1);
        f.rx = Math.round(g.ex2);
        f.ry = Math.round(g.ey2);
        f.w = Math.max(8, Math.round(g.fw));
        f.h = Math.max(8, Math.round(g.fh * 1.8f));
        f.x = Math.max(0, Math.round(g.cx - g.fw * 0.5f));
        f.y = Math.max(0, Math.round(g.cy - g.fh * 0.44f));
        f.conf = 1f;
        return f;
    }

    public static SlimFit.Geom scaleGeom(SlimFit.Geom g, int ww, int wh, int fullW, int fullH) {
        SlimFit.Geom o = new SlimFit.Geom();
        o.ux = g.ux; o.uy = g.uy; o.vx = g.vx; o.vy = g.vy;
        o.cx = g.cx * fullW / ww;
        o.cy = g.cy * fullH / wh;
        float s = (fullW / (float) ww + fullH / (float) wh) * 0.5f;
        o.ed = g.ed * s;
        o.fw = g.fw * s;
        o.fh = g.fh * s;
        o.ex1 = g.ex1 * s; o.ey1 = g.ey1 * s;
        o.ex2 = g.ex2 * s; o.ey2 = g.ey2 * s;
        o.bx = g.bx * fullW / ww; o.by = g.by * fullH / wh;
        o.bw = g.bw * fullW / ww; o.bh = g.bh * fullH / wh;
        if (g.kps != null) {
            o.kps = new float[g.kps.length];
            for (int i = 0; i < g.kps.length; i += 2) {
                o.kps[i] = g.kps[i] * fullW / ww;
                o.kps[i + 1] = g.kps[i + 1] * fullH / wh;
            }
        }
        if (g.lm != null) {
            o.lm = new float[g.lm.length];
            for (int i = 0; i < g.lm.length; i += 2) {
                o.lm[i] = g.lm[i] * fullW / ww;
                o.lm[i + 1] = g.lm[i + 1] * fullH / wh;
            }
        }
        return o;
    }

    public static void upsampleMask(byte[] src, int sw, int sh, byte[] dst,
                                    int dw, int dh, int dx0, int dy0, int fullW, int fullH) {
        if (src == null || dst == null) return;
        final float fx = (float) sw / Math.max(1, fullW);
        final float fy = (float) sh / Math.max(1, fullH);
        for (int y = 0; y < dh; y++) {
            float sy = (dy0 + y) * fy;
            if (sy < 0f) sy = 0f;
            if (sy > sh - 1) sy = sh - 1;
            int y0 = (int) sy;
            int y1 = (y0 + 1 < sh) ? y0 + 1 : y0;
            float ay = sy - y0;
            int row = y * dw;
            int r0 = y0 * sw, r1 = y1 * sw;
            for (int x = 0; x < dw; x++) {
                float sx = (dx0 + x) * fx;
                if (sx < 0f) sx = 0f;
                if (sx > sw - 1) sx = sw - 1;
                int x0 = (int) sx;
                int x1 = (x0 + 1 < sw) ? x0 + 1 : x0;
                float ax = sx - x0;
                int v00 = src[r0 + x0] & 0xFF, v10 = src[r0 + x1] & 0xFF;
                int v01 = src[r1 + x0] & 0xFF, v11 = src[r1 + x1] & 0xFF;
                int v = Math.round((1f - ax) * (1f - ay) * v00 + ax * (1f - ay) * v10
                        + (1f - ax) * ay * v01 + ax * ay * v11);
                dst[row + x] = (byte) (v > 255 ? 255 : (v < 0 ? 0 : v));
            }
        }
    }

    /**
     * v83：用法线用深度建「光影」场。
     *
     * <p>先把深度缩到长边 700（模型原生分辨率）再交给 {@link Relight#buildField}，
     * 写回靠 {@link Relight#applyBand} 的双线性采样 —— 12MP 原图上省掉几百 MB 的中间数组
     * （buildField 内部要开 7~8 份 w*h 的 float）。</p>
     *
     * @param depthNorm 法线用深度（长度 fullW*fullH，归一化逆深度）
     * @param p         「光影」参数（Relight.P_*）
     * @return 光照场；入参非法或参数全 0 时为 null（调用方判空后完全不进新路径）
     */
    private static Relight.Field buildRelightField(float[] depthNorm, int fullW, int fullH,
                                                   int[] p, SlimFit.Geom gF) {
        if (depthNorm == null || depthNorm.length < fullW * fullH) return null;
        int dw = fullW, dh = fullH;
        final int longSide = Math.max(fullW, fullH);
        if (longSide > 700) {
            float k = 700f / longSide;
            dw = Math.max(16, Math.round(fullW * k));
            dh = Math.max(16, Math.round(fullH * k));
        }
        float[] small = (dw == fullW && dh == fullH) ? depthNorm
                : shrinkDepth(depthNorm, fullW, fullH, dw, dh);
        // 人物深度参考 = 脸部区域深度均值（与闪光链路同一口径）
        float dRef = 0.45f;
        try {
            int fx = clamp(Math.round(gF.cx), 0, fullW - 1);
            int fy = clamp(Math.round(gF.cy), 0, fullH - 1);
            int rw2 = Math.max(6, Math.round(gF.fw * 0.45f));
            float sum = 0f; int cnt = 0;
            for (int yy = Math.max(0, fy - rw2); yy < Math.min(fullH, fy + rw2); yy++) {
                int row = yy * fullW;
                for (int xx = Math.max(0, fx - rw2); xx < Math.min(fullW, fx + rw2); xx++) {
                    sum += depthNorm[row + xx]; cnt++;
                }
            }
            if (cnt > 32) dRef = Math.max(0.12f, sum / cnt);
        } catch (Throwable ignored) { }
        return Relight.buildField(small, dw, dh, p, dRef);
    }

    /** 面积平均缩小（只用于深度降采样，不改变任何既有链路）。 */
    private static float[] shrinkDepth(float[] src, int sw, int sh, int dw, int dh) {
        final float[] out = new float[dw * dh];
        for (int y = 0; y < dh; y++) {
            int y0 = (int) (y * (float) sh / dh);
            int y1 = Math.max(y0 + 1, (int) ((y + 1) * (float) sh / dh));
            if (y1 > sh) y1 = sh;
            for (int x = 0; x < dw; x++) {
                int x0 = (int) (x * (float) sw / dw);
                int x1 = Math.max(x0 + 1, (int) ((x + 1) * (float) sw / dw));
                if (x1 > sw) x1 = sw;
                float s = 0f; int c = 0;
                for (int yy = y0; yy < y1; yy++) {
                    int row = yy * sw;
                    for (int xx = x0; xx < x1; xx++) { s += src[row + xx]; c++; }
                }
                out[y * dw + x] = (c > 0) ? (s / c) : 0f;
            }
        }
        return out;
    }

    public static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
