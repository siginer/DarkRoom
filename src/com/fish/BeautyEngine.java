package com.fish;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;

import com.fish.lumixhdr.FaceFind;
import com.fish.lumixhdr.FlashLook;
import com.fish.lumixhdr.Gender;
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

    /** 单次任务的参数快照：手动导出和后台批量不再通过静态变量互相覆盖。 */
    public static final class Extras {
        final int[] adjust, relight, spot;
        final PortraitStudio studio;
        Bitmap input; boolean inMemory;
        /** 自动美颜的男女程度 [男, 女]：-1 = 跟随当前（100%），0 = 关（不美化该性别），1..99 = 按比例缩放；null = 不区分 */
        public int[] genderPct;
        public Extras(int[] adjust, int[] relight, int[] spot) {
            this(adjust,relight,spot,null);
        }
        public Extras(int[] adjust, int[] relight, int[] spot, PortraitStudio local) {
            this.studio=local==null?new PortraitStudio():local.copy();
            this.adjust = adjust == null ? null : adjust.clone();
            this.relight = relight == null ? null : relight.clone();
            this.spot = spot == null ? null : spot.clone();
        }
    }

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
        Bitmap pixels;
        public String message = "";
        public String outPath = "";
        public String outName = "";
        public long bytes;
        public long costMs, planMs, skinMs, flashMs, warpMs, makeupMs;
        public int faces;
        public int detectedFaces;
        public boolean spotPartial;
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
        public boolean completeEffects, spotRequested, spotApplied;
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
        return applyFull(ctx, src, vals, flash, tone, makeup, suffix, null);
    }

    public static Result applyFull(Context ctx, File src, int[] vals, int[] flash, int[] tone,
                                   int[] makeup, String suffix, Extras extras) {
        Result res = new Result();
        final long t0 = System.currentTimeMillis();
        Bitmap work = null, full = null;
        final int[] relight = extras == null ? null : extras.relight;
        final int[] spot = extras == null ? null : extras.spot;
        final boolean spotOn = spot != null && spot.length > SPOT_STRENGTH
                && spot[SPOT_ON] != 0 && spot[SPOT_STRENGTH] > 0;
        res.spotRequested=spotOn;
        final int spotStrength = spotOn ? clamp(spot[SPOT_STRENGTH], 0, 100) : 0;
        final int spotClusters = (spotOn && spot.length > SPOT_CLUSTERS) ? spot[SPOT_CLUSTERS] : 0;
        byte[] spotSkinW = null, spotProtW = null;   // 工作分辨率遮罩（AI 步骤用）
        final int P_SMOOTH = BeautyPage.P_SMOOTH, P_WHITEN = BeautyPage.P_WHITEN,
                P_EVEN = BeautyPage.P_EVEN, P_SPOT = BeautyPage.P_SPOT, P_EYES = BeautyPage.P_EYES,
                P_CHEEK = BeautyPage.P_CHEEK, P_JAW = BeautyPage.P_JAW, P_CHIN = BeautyPage.P_CHIN,
                P_EYEBIG = BeautyPage.P_EYEBIG, P_NOSETHIN = BeautyPage.P_NOSETHIN,
            P_SMILE = BeautyPage.P_SMILE, P_CONTOUR = BeautyPage.P_CONTOUR;
        try {
            PortraitStudio studio=extras==null ? new PortraitStudio() : extras.studio;
            Bitmap input=extras==null ? null : extras.input;
            if(input!=null) {
                float scale=Math.min(1f,WORK_SIDE/(float)Math.max(input.getWidth(),input.getHeight()));
                work=Bitmap.createScaledBitmap(input,Math.max(1,Math.round(input.getWidth()*scale)),Math.max(1,Math.round(input.getHeight()*scale)),true);
                if(work==input) work=input.copy(Bitmap.Config.ARGB_8888,false);
            } else work = BeautyPage.decodeUpright(src, WORK_SIDE);
            if (work == null) { res.message = "无法解码原图"; return res; }
            final int ww = work.getWidth(), wh = work.getHeight();
            FaceFind.Found ff = FaceFind.find(work, ctx);
            final java.util.ArrayList<SlimFit.Geom> geoms = new java.util.ArrayList<>();
            if (ff.geoms != null) for (SlimFit.Geom g : ff.geoms) if (g != null) geoms.add(g);
            if (geoms.isEmpty() && ff.geom != null) geoms.add(ff.geom);
            boolean legacySingle = false;
            if (!geoms.isEmpty() && studio.legacyOnly()) {
                // 旧版配方（落点锚点只修一张脸）：保留原语义，只处理离锚点最近的那一张
                int li = studio.legacyAnchorPick(geoms, ww, wh);
                if (li < 0) geoms.clear();
                else { SlimFit.Geom keep = geoms.get(li); geoms.clear(); geoms.add(keep); legacySingle = true; }
            }
            SlimFit.Geom gw = geoms.isEmpty() ? null : geoms.get(0);
            if (gw == null) { res.message = "没有识别到可用的人脸，未保存"; return res; }
            res.faces = geoms.size();
            res.detectedFaces = Math.max(ff.detected, geoms.size());
            final boolean truncatedFaces = !legacySingle && res.detectedFaces > res.faces;
            // ---------- 逐脸参数：独立设置（按归一化脸框匹配）+ 自动男女程度 ----------
            final int nf = geoms.size();
            final PortraitStudio.FaceSet[] faceSets = studio.resolve(geoms, ww, wh);
            final int[][] fVals = new int[nf][];
            final int[][] fMakeup = new int[nf][];
            final int[][] fTone = new int[nf][];
            final int[] fTex = new int[nf];
            final int[] fFlow = new int[nf];
            final int[] genderPct = extras == null ? null : extras.genderPct;
            final boolean genderOn = genderPct != null && genderPct.length >= 2 && (genderPct[0] >= 0 || genderPct[1] >= 0);
            final int[] gGuess = new int[nf];
            final int[] gPct = new int[nf];
            java.util.Arrays.fill(gPct, 100);
            boolean genderOffPartial = false;
            boolean applied = false;   // 是否有任何一步真的改到了像素（全无效果时不另存副本）
            for (int fi = 0; fi < nf; fi++) {
                PortraitStudio.FaceSet fs = faceSets[fi];
                int[] fv = (vals == null ? new int[BeautyPage.P_COUNT] : vals).clone();
                int[] fm;
                int[] ft;
                int tex;
                int flow;
                if (fs != null && fs.overrides) {
                    System.arraycopy(fs.vals, 0, fv, 0, Math.min(fs.vals.length, BeautyPage.P_CONTOUR + 1));
                    fm = fs.makeup.clone();
                    ft = fs.tone.clone();
                    tex = fs.texture; flow = fs.flow;
                } else {
                    fm = makeup == null ? Makeup.defaults() : makeup.clone();
                    ft = tone == null ? new int[SkinTone.COUNT] : tone.clone();
                    tex = studio.settings[PortraitStudio.TEXTURE];
                    flow = studio.settings[PortraitStudio.FLOW];
                }
                gGuess[fi] = Gender.UNKNOWN;
                if (genderOn) {
                    // 选脸里人工改过性别就以人工为准，没改过再自动识别
                    int gd = (fs != null && (fs.gender == Gender.MALE || fs.gender == Gender.FEMALE))
                            ? fs.gender : Gender.guess(work, geoms.get(fi), ww, wh);
                    gGuess[fi] = gd;
                    int pct = 100;   // 认不出来就不动，避免把男士档误套给女士
                    if (gd == Gender.MALE) pct = genderPct[0] < 0 ? 100 : Math.min(100, genderPct[0]);
                    else if (gd == Gender.FEMALE) pct = genderPct[1] < 0 ? 100 : Math.min(100, genderPct[1]);
                    gPct[fi] = pct;
                    if (pct < 100) {
                        if (pct <= 0) {
                            // 男女程度设成「关」：该脸不美化。若原本有参数，视为部分未处理（保留原片、不删除）
                            boolean hadWork = flow > 0 || (ft != null && !SkinTone.isOff(ft))
                                    || (fm != null && Makeup.isOn(fm));
                            for (int q = 0; q <= BeautyPage.P_CONTOUR && q < fv.length && !hadWork; q++)
                                if (fv[q] > 0) hadWork = true;
                            if (hadWork) genderOffPartial = true;
                        }
                        for (int q = 0; q <= BeautyPage.P_CONTOUR && q < fv.length; q++)
                            fv[q] = clamp(Math.round(fv[q] * pct / 100f), 0, 100);
                        for (int q = 0; q < SkinTone.COUNT && q < ft.length; q++)
                            ft[q] = Math.round(ft[q] * pct / 100f);
                        if (fm != null) {
                            fm[Makeup.P_LIP_S] = Math.round(fm[Makeup.P_LIP_S] * pct / 100f);
                            fm[Makeup.P_EYE_S] = Math.round(fm[Makeup.P_EYE_S] * pct / 100f);
                            fm[Makeup.P_BLUSH_S] = Math.round(fm[Makeup.P_BLUSH_S] * pct / 100f);
                            fm[Makeup.P_BROW_S] = Math.round(fm[Makeup.P_BROW_S] * pct / 100f);
                        }
                        flow = Math.round(flow * pct / 100f);
                        if (pct <= 0) tex = 0;
                    }
                }
                fVals[fi] = fv; fMakeup[fi] = fm; fTone[fi] = ft; fTex[fi] = tex; fFlow[fi] = flow;
            }
            // 全零 / 全中性：不另存一份和原图一样的副本（批量自动处理也不会产出无效果文件）
            boolean anyFaceWork = false;
            for (int fi = 0; fi < nf; fi++) {
                int[] fv = fVals[fi];
                if (fv[P_SMOOTH] > 0 || fv[P_WHITEN] > 0 || fv[P_EVEN] > 0 || fv[P_SPOT] > 0
                        || fv[P_EYES] > 0 || fv[P_CONTOUR] > 0 || fv[P_CHEEK] > 0 || fv[P_JAW] > 0
                        || fv[P_CHIN] > 0 || fv[P_EYEBIG] > 0 || fv[P_NOSETHIN] > 0 || fv[P_SMILE] > 0
                        || fFlow[fi] > 0 || Makeup.isOn(fMakeup[fi])
                        || (fTone[fi] != null && !SkinTone.isOff(fTone[fi]))) anyFaceWork = true;
            }
            boolean bodyWork = vals != null && vals.length > BeautyPage.P_SLIM_LEG
                    && (vals[BeautyPage.P_SLIM_WAIST] > 0 || vals[BeautyPage.P_SLIM_SHOULDER] > 0
                        || vals[BeautyPage.P_SLIM_ARM] > 0 || vals[BeautyPage.P_SLIM_HIP] > 0
                        || vals[BeautyPage.P_SLIM_LEG] > 0);
            boolean anyWork = anyFaceWork || bodyWork || spotOn
                    || (flash != null && !FlashLook.isOff(flash))
                    || (relight != null && !Relight.isOff(relight))
                    || (extras != null && extras.adjust != null && !Adjust.isOff(extras.adjust))
                    || studio.active();
            if (!anyWork) {
                res.message = "当前参数没有效果，未另存副本";
                res.completeEffects = false;
                if (extras != null && extras.inMemory && extras.input != null) {
                    res.outW = extras.input.getWidth();
                    res.outH = extras.input.getHeight();
                    res.pixels = extras.input.copy(Bitmap.Config.ARGB_8888, true);
                }
                return res;
            }
            final java.util.ArrayList<SlimFit.Field> fields = new java.util.ArrayList<>();
            SlimFit.Field field = null;
            boolean trusted = false;
            boolean allTrusted = true;
            String gate = null;
            boolean flowRequested = false;
            boolean flowAll = true;
            for (int fi0 = 0; fi0 < nf; fi0++) {
                SlimFit.Geom fg = geoms.get(fi0);
                int[] fv0 = fVals[fi0];
                int fl0 = fFlow[fi0];
                if (fl0 > 0) flowRequested = true;
                String gchk = SlimFit.check(fg, ww, wh);
                boolean flowOk = false;
                if (gchk == null) {
                    trusted = true;
                    SlimFit.Field fld = SlimFit.build(fg, ww, wh,
                            fv0[P_CHEEK], fv0[P_JAW], fv0[P_CHIN], fv0[P_EYEBIG],
                            fv0[P_NOSETHIN], fv0[P_SMILE]);
                    if (fld != null) { fields.add(fld); if (field == null) field = fld; }
                    if (fl0 > 0 && fg.lm != null && fg.lm.length >= 956) {
                        SlimFit.Field flowFld = SlimFit.buildFlow(fg, ww, wh, fl0);
                        if (flowFld != null) { fields.add(flowFld); if (field == null) field = flowFld; flowOk = true; }
                    }
                } else {
                    allTrusted = false;
                    if (gate == null) gate = gchk;
                }
                if (fl0 > 0 && !flowOk) flowAll = false;
            }
            res.trusted = trusted;
            res.gate = gate == null ? "" : gate;
            res.faceInfo = gw.info() + (geoms.size() > 1 ? " · 共 " + geoms.size() + " 张脸" : "");
            res.fieldInfo = field == null ? "" : (field.info + (fields.size() > 1 ? " · " + fields.size() + " 张脸" : ""));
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
            // v13.3 化妆：478 点区域遮罩在工作分辨率按人脸分别建一次（区域上采样到全分辨率对应人脸区）
            final java.util.ArrayList<SlimFit.Geom> makeupGeoms = new java.util.ArrayList<>();
            final java.util.ArrayList<Makeup.Plan> makeupPlans = new java.util.ArrayList<>();
            final java.util.ArrayList<int[]> makeupUse = new java.util.ArrayList<>();
            int makeupAsk = 0;
            for (int fi0 = 0; fi0 < nf; fi0++) if (Makeup.isOn(fMakeup[fi0])) makeupAsk++;
            final boolean makeupReq = makeupAsk > 0;
            if (makeupReq) {
                long tm = System.currentTimeMillis();
                for (int fi0 = 0; fi0 < nf; fi0++) {
                    if (!Makeup.isOn(fMakeup[fi0])) continue;
                    SlimFit.Geom fg = geoms.get(fi0);
                    if (fg.lm == null || fg.lm.length < 478 * 2) continue;
                    Makeup.Plan mk = Makeup.build(fg.lm, ww, wh, fg.fw, fg.fh);
                    if (mk != null) { makeupPlans.add(mk); makeupGeoms.add(fg); makeupUse.add(fMakeup[fi0]); }
                }
                if (makeupPlans.isEmpty())
                    throw new IllegalStateException("无法定位妆容区域，请关闭化妆后重试");
                res.makeupMs = System.currentTimeMillis() - tm;
                res.makeupInfo = makeupPlans.get(0).log
                        + (makeupPlans.size() > 1 ? " · " + makeupPlans.size() + " 张脸" : "");
            }
            final boolean makeupOn = !makeupPlans.isEmpty();
            final boolean makeupPartial = makeupReq && makeupPlans.size() < makeupAsk;
            // v19：只调肤色（皮肤滑杆全 0）时也要建皮肤蒙版，否则下面会退回整图改色 —— 环境跟着变色
            boolean tonePre = false, skin = false;
            for (int fi0 = 0; fi0 < nf; fi0++) {
                int[] fv0 = fVals[fi0];
                if (fv0[P_SMOOTH] > 0 || fv0[P_WHITEN] > 0 || fv0[P_EVEN] > 0
                        || fv0[P_SPOT] > 0 || fv0[P_EYES] > 0 || fv0[P_CONTOUR] > 0) skin = true;
                if (fTone[fi0] != null && !SkinTone.isOff(fTone[fi0])) tonePre = true;
            }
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
                Portrait.Face[] pfs = toFaces(geoms);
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
                // 多人 / 手动只选其中一张脸时不做全身皮肤分割，避免误改画面里的其他人
                if(geoms.size()>1 || ff.detected>1) {bodySkin=null;bodyROI=null;}
                wplan = Portrait.buildPlan(wr, wg, wb, ww, wh, pfs, 100, pp, null, bodySkin);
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
                    if (bodyPose == null && bodyGeo == null) throw new IllegalStateException("未找到可塑形的身体，请关闭身体塑形后重试");
                    res.bodyMs = System.currentTimeMillis() - tb0;
                }
            }
            if(studio.usesSeg() && bodySegM==null) bodySegM=BodySeg.mask(ctx,work,ww,wh);
            work.recycle();
            work = null;

            full = input==null ? BeautyPage.decodeUpright(src, 0) : input.copy(Bitmap.Config.ARGB_8888,true);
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
            final long beforeHash = pixelsHash(full, fullW, fullH);

            // v14：把 ③ 步每个脸部的蒙版与 ROI 记下来，供 ④ 步肤色变换限定使用
            final java.util.ArrayList<byte[]> toneMasks = new java.util.ArrayList<>();
            final java.util.ArrayList<int[]> toneRects = new java.util.ArrayList<>();
            final java.util.ArrayList<Integer> toneOwners = new java.util.ArrayList<>();
            boolean skinPartial = false;
            // ---------- ③ 皮肤：全分辨率按每张人脸区域处理（每张脸用自己的参数）----------
            if ((skin || tonePre) && wplan != null) {
                long ts = System.currentTimeMillis();
                int skinAsk = 0, skinDone = 0;
                for (int fi = 0; fi < geoms.size(); fi++) {
                    SlimFit.Geom fge = geoms.get(fi);
                    final int[] fv = fVals[fi];
                    boolean fskin = fv[P_SMOOTH] > 0 || fv[P_WHITEN] > 0 || fv[P_EVEN] > 0
                            || fv[P_SPOT] > 0 || fv[P_EYES] > 0 || fv[P_CONTOUR] > 0;
                    boolean ftone = fTone[fi] != null && !SkinTone.isOff(fTone[fi]);
                    if (fskin) skinAsk++;
                    if (!fskin && !ftone) continue;
                    SlimFit.Geom fgF = scaleGeom(fge, ww, wh, fullW, fullH);
                    int ed = Math.round(fgF.ed);
                    int ccx = Math.round(fgF.cx);
                    int ccy = Math.round(fgF.cy + 0.22f * ed);
                    int rx = Math.round(ed * 1.12f * 1.45f) + 6;
                    int ry = Math.round(ed * 1.42f * 1.45f) + 6;
                    // v32：单脸时皮肤遮罩里并入身体分割区域，处理范围跟着放大；
                    // 多人 / 手动只选一张时不走身体分割，避免误改画面里的其他人。
                    if (bodyROI != null && geoms.size() == 1) {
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
                    if (rw <= 8 || rh <= 8) continue;
                    byte[] mask = new byte[rw * rh];
                    upsampleMask(wplan.mask, ww, wh, mask, rw, rh, rx0, ry0, fullW, fullH);
                    // 相邻人脸 ROI 可能重叠：按「离哪张脸中心更近」分配像素，保证每个像素只处理一次
                    restrictToFaceOwner(mask, rw, rh, rx0, ry0, ww, wh, fullW, fullH, geoms, fi);
                    toneMasks.add(mask);
                    toneRects.add(new int[]{rx0, ry0, rw, rh});
                    toneOwners.add(fi);
                    if (fskin) {
                        byte[] prot = new byte[rw * rh];
                        byte[] eye = null, core = null, coreR = null;
                        upsampleMask(wplan.protect, ww, wh, prot, rw, rh, rx0, ry0, fullW, fullH);
                        restrictToFaceOwner(prot, rw, rh, rx0, ry0, ww, wh, fullW, fullH, geoms, fi);
                        if (fv[P_EYES] > 0 && wplan.eye != null) {
                            eye = new byte[rw * rh];
                            upsampleMask(wplan.eye, ww, wh, eye, rw, rh, rx0, ry0, fullW, fullH);
                            restrictToFaceOwner(eye, rw, rh, rx0, ry0, ww, wh, fullW, fullH, geoms, fi);
                        }
                        if (fv[P_CONTOUR] > 0 && wplan.core != null) {
                            core = new byte[rw * rh];
                            coreR = new byte[rw * rh];
                            upsampleMask(wplan.core, ww, wh, core, rw, rh, rx0, ry0, fullW, fullH);
                            upsampleMask(wplan.coreR, ww, wh, coreR, rw, rh, rx0, ry0, fullW, fullH);
                            restrictToFaceOwner(core, rw, rh, rx0, ry0, ww, wh, fullW, fullH, geoms, fi);
                            restrictToFaceOwner(coreR, rw, rh, rx0, ry0, ww, wh, fullW, fullH, geoms, fi);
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
                        Portrait.Params pp = portraitParams(fv);
                        Portrait.Plan rplan = new Portrait.Plan();
                        rplan.w = rw;
                        rplan.h = rh;
                        rplan.faceW = fgF.fw;
                        rplan.p = pp;
                        rplan.mask = mask;
                        rplan.protect = prot;
                        rplan.eye = eye;
                        rplan.core = core;
                        rplan.coreR = coreR;
                        rplan.textureKeep = fTex[fi];
                        if (fv[P_CONTOUR] > 0 && wplan.bridge != null) {
                            rplan.bridge = new byte[rw * rh];
                            rplan.cheek = new byte[rw * rh];
                            upsampleMask(wplan.bridge, ww, wh, rplan.bridge, rw, rh, rx0, ry0, fullW, fullH);
                            upsampleMask(wplan.cheek, ww, wh, rplan.cheek, rw, rh, rx0, ry0, fullW, fullH);
                            restrictToFaceOwner(rplan.bridge, rw, rh, rx0, ry0, ww, wh, fullW, fullH, geoms, fi);
                            restrictToFaceOwner(rplan.cheek, rw, rh, rx0, ry0, ww, wh, fullW, fullH, geoms, fi);
                        }
                        rplan.beautyActive = true;
                        rplan.radMul = radMulFor(fv, Math.max(fullW, fullH));
                        rplan.applyBeauty(rr, gg, bb, rw, rh);
                        for (int i = 0; i < rp.length; i++) {
                            rp[i] = 0xFF000000 | ((rr[i] & 0xFF) << 16) | ((gg[i] & 0xFF) << 8) | (bb[i] & 0xFF);
                        }
                        full.setPixels(rp, 0, rw, rx0, ry0, rw, rh);
                        skinDone++;
                        applied = true;
                    }
                }
                skinPartial = skinDone < skinAsk;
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
                int appliedFaces = 0;
                String spotNote = null;
                try {
                    if (!SpotInpaint.available(ctx)) {
                        res.spotInfo = "模型未就绪，保持现有祛斑（" + SpotInpaint.status() + "）";
                    } else {
                        // 只取每张脸的区域（不并入身体 bbox）：AI 只修痘印/斑点
                        int spotAsk = 0;
                        for (int fi0 = 0; fi0 < geoms.size(); fi0++) if (gPct[fi0] > 0) spotAsk++;
                        for (int fi = 0; fi < geoms.size(); fi++) {
                            if (gPct[fi] <= 0) continue;   // 该脸男女程度设为「关」：一点不动
                            final int faceSpotStrength = clamp(Math.round(spotStrength * gPct[fi] / 100f), 1, 100);
                            SlimFit.Geom fge = geoms.get(fi);
                            SlimFit.Geom fgF = scaleGeom(fge, ww, wh, fullW, fullH);
                            final int ed = Math.round(fgF.ed);
                            final int ccx = Math.round(fgF.cx);
                            final int ccy = Math.round(fgF.cy + 0.22f * ed);
                            final int rx = Math.round(ed * 1.12f * 1.45f) + 6;
                            final int ry = Math.round(ed * 1.42f * 1.45f) + 6;
                            int sx0 = clamp(ccx - rx, 0, fullW), sx1 = clamp(ccx + rx, 0, fullW);
                            int sy0 = clamp(ccy - ry, 0, fullH), sy1 = clamp(ccy + ry, 0, fullH);
                            int sw = sx1 - sx0, sh = sy1 - sy0;
                            if (sw <= 32 || sh <= 32) {
                                if (spotNote == null) spotNote = "人脸区域过小，跳过 AI 祛痘";
                                continue;
                            }
                            byte[] skinM = new byte[sw * sh];
                            byte[] protM = new byte[sw * sh];
                            upsampleMask(spotSkinW, ww, wh, skinM, sw, sh, sx0, sy0, fullW, fullH);
                            restrictToFaceOwner(skinM, sw, sh, sx0, sy0, ww, wh, fullW, fullH, geoms, fi);
                            if (spotProtW != null) {
                                upsampleMask(spotProtW, ww, wh, protM, sw, sh, sx0, sy0, fullW, fullH);
                                restrictToFaceOwner(protM, sw, sh, sx0, sy0, ww, wh, fullW, fullH, geoms, fi);
                            }
                            Bitmap region = null, fixed = null;
                            try {
                                region = Bitmap.createBitmap(full, sx0, sy0, sw, sh);
                                fixed = SpotInpaint.apply(ctx, region, skinM, protM, faceSpotStrength, spotClusters);
                                if (fixed != null && fixed.getWidth() == sw && fixed.getHeight() == sh) {
                                    int[] op = new int[sw * sh];
                                    fixed.getPixels(op, 0, sw, 0, 0, sw, sh);
                                    full.setPixels(op, 0, sw, sx0, sy0, sw, sh);
                                    op = null;
                                    appliedFaces++;
                                } else if (spotNote == null) {
                                    spotNote = "AI 祛痘未生效（apply 返回 null），保持现有祛斑";
                                }
                            } finally {
                                try { if (fixed != null && !fixed.isRecycled()) fixed.recycle(); } catch (Throwable ignored) { }
                                try { if (region != null && region != full && !region.isRecycled()) region.recycle(); } catch (Throwable ignored) { }
                            }
                        }
                        if (appliedFaces > 0) {
                            res.spotApplied = true;
                            applied = true;
                            res.spotPartial = appliedFaces < Math.max(1, spotAsk);
                            res.spotInfo = "AI 祛痘已生效（强度 " + spotStrength + "）"
                                    + (spotAsk > 1 ? " · " + appliedFaces + "/" + spotAsk + " 张脸" : "");
                            if (res.spotPartial && spotNote != null) res.spotInfo += " · " + spotNote;
                        } else if (spotNote != null) {
                            res.spotInfo = spotNote;
                        }
                    }
                } catch (Throwable st) {
                    res.spotInfo = "AI 祛痘异常，已回落现有祛斑：" + st;
                    Log.d("LumixBeauty", "AI 祛痘失败：" + st);
                }
                res.spotMs = System.currentTimeMillis() - tsp;
            }

            // ---------- ③b 化妆：478 关键点区域 + LAB 色度合成（全分辨率逐脸区域）----------
            if (makeupOn && !makeupPlans.isEmpty()) {
                long tm = System.currentTimeMillis();
                for (int mi = 0; mi < makeupPlans.size(); mi++) {
                    SlimFit.Geom mgF = scaleGeom(makeupGeoms.get(mi), ww, wh, fullW, fullH);
                    Makeup.Plan mkPlan = makeupPlans.get(mi);
                    final int ed = Math.round(mgF.ed);
                    final int ccx = Math.round(mgF.cx);
                    final int ccy = Math.round(mgF.cy + 0.22f * ed);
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
                        // 把工作分辨率遮罩质心换算到这个全分辨率 ROI 的局部坐标（范围收缩绕质心缩放）
                        final float mkSx = fullW / (float) ww, mkSy = fullH / (float) wh;
                        rmk.cxL = mkPlan.cxL * mkSx - rx0; rmk.cyL = mkPlan.cyL * mkSy - ry0;
                        rmk.cxE = mkPlan.cxE * mkSx - rx0; rmk.cyE = mkPlan.cyE * mkSy - ry0;
                        rmk.cxB = mkPlan.cxB * mkSx - rx0; rmk.cyB = mkPlan.cyB * mkSy - ry0;
                        rmk.cxG = mkPlan.cxG * mkSx - rx0; rmk.cyG = mkPlan.cyG * mkSy - ry0;
                        int[] mpx = new int[rw * rh];
                        full.getPixels(mpx, 0, rw, rx0, ry0, rw, rh);
                        byte[] mr = new byte[rw * rh], mg = new byte[rw * rh], mb = new byte[rw * rh];
                        for (int i = 0; i < mpx.length; i++) {
                            int c = mpx[i];
                            mr[i] = (byte) ((c >> 16) & 0xFF);
                            mg[i] = (byte) ((c >> 8) & 0xFF);
                            mb[i] = (byte) (c & 0xFF);
                        }
                        Makeup.apply(mr, mg, mb, rw, rh, rmk, makeupUse.get(mi));
                        for (int i = 0; i < mpx.length; i++) {
                            mpx[i] = 0xFF000000 | ((mr[i] & 0xFF) << 16) | ((mg[i] & 0xFF) << 8) | (mb[i] & 0xFF);
                        }
                        full.setPixels(mpx, 0, rw, rx0, ry0, rw, rh);
                        applied = true;
                    }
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
                        applied = true;
                        res.flashInfo = (res.flashInfo == null ? "" : res.flashInfo) + " · 已退回径向补光";
                    }
                }
                // 肤色：按脸分组（独立肤色参数不同才分组；常见情况只有一组 = 与旧版一样一条带一趟）
                java.util.List<int[]> gTone = new java.util.ArrayList<>();
                java.util.List<java.util.List<Integer>> gIdx = new java.util.ArrayList<>();
                for (int ti = 0; ti < toneMasks.size(); ti++) {
                    int faceIdx = toneOwners.get(ti);
                    int[] tp = fTone[faceIdx];
                    if (tp == null || SkinTone.isOff(tp)) continue;
                    int gi = -1;
                    for (int g2 = 0; g2 < gTone.size(); g2++)
                        if (java.util.Arrays.equals(gTone.get(g2), tp)) { gi = g2; break; }
                    if (gi < 0) { gi = gTone.size(); gTone.add(tp); gIdx.add(new java.util.ArrayList<Integer>()); }
                    gIdx.get(gi).add(ti);
                }
                final int ng = gTone.size();
                byte[][][] gM = new byte[ng][][];
                int[][] gX = new int[ng][], gY = new int[ng][], gW = new int[ng][], gH = new int[ng][];
                for (int gi = 0; gi < ng; gi++) {
                    java.util.List<Integer> ids = gIdx.get(gi);
                    int m = ids.size();
                    gM[gi] = new byte[m][]; gX[gi] = new int[m]; gY[gi] = new int[m];
                    gW[gi] = new int[m]; gH[gi] = new int[m];
                    for (int q = 0; q < m; q++) {
                        int ti = ids.get(q);
                        gM[gi][q] = toneMasks.get(ti);
                        int[] rc = toneRects.get(ti);
                        gX[gi][q] = rc[0]; gY[gi][q] = rc[1]; gW[gi][q] = rc[2]; gH[gi][q] = rc[3];
                    }
                }
                for (int y = 0; y < fullH; y += bandRows) {
                    int rows = Math.min(bandRows, fullH - y);
                    full.getPixels(band, 0, fullW, 0, y, fullW, rows);
                    int[] cur = band;
                    if (toneOn) {
                        if (toneMasks.isEmpty() || toneRects.isEmpty()) {
                            throw new IllegalStateException("肤色选区不可用，未对整张照片改色");
                        }
                        // 只改每人脸皮肤蒙版内的像素；蒙版外（墙、花丛、衣服）原样不动。
                        // 逐脸蒙版已按归属去重（restrictToFaceOwner），分组串行叠加互不覆盖。
                        for (int gi = 0; gi < ng; gi++) {
                            SkinTone.applyMaskedMulti(cur, tmp, fullW, rows, y, gTone.get(gi),
                                    gM[gi], gX[gi], gY[gi], gW[gi], gH[gi]);
                            cur = tmp;
                        }
                        if (ng > 0) applied = true;
                    }
                    if (flashOn && depthGain != null) {
                        System.arraycopy(cur, 0, out, 0, fullW * rows);
                        DepthFlash.applyBand(out, fullW, rows, y, depthGain, depthMap, fullW, fullH, flash);
                        cur = out;
                        applied = true;
                    }
                    // v83：光影作为【独立一层】叠加在同一趟条带里（不替换 DepthFlash 的增益模型，
                    // 现有 7 项闪光参数的出图完全不受影响）；relightField 为 null（参数全 0）时不进来。
                    if (relightField != null) {
                        Relight.applyBand(cur, fullW, rows, y, relightField, fullW, fullH);
                        applied = true;
                    }
                    full.setPixels(cur, 0, fullW, 0, y, fullW, rows);
                }
                res.flashMs = System.currentTimeMillis() - tf;
            }

            // ---------- ⑤ 塑形：全分辨率按每张可信人脸区域反向采样 ----------
            if (!fields.isEmpty()) {
                long tw = System.currentTimeMillis();
                for (SlimFit.Field fld : fields) {
                    final float s = (fullW / (float) ww + fullH / (float) wh) * 0.5f;
                    final int maxD = Math.round(fld.maxAbs * s) + 3;
                    int x0 = clamp((int) Math.floor(fld.bx0 * s) - maxD, 0, fullW);
                    int x1 = clamp((int) Math.ceil((fld.bx1 + 1) * s) + maxD, 0, fullW);
                    int y0 = clamp((int) Math.floor(fld.by0 * s) - maxD, 0, fullH);
                    int y1 = clamp((int) Math.ceil((fld.by1 + 1) * s) + maxD, 0, fullH);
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
                                ww, wh, fullW, fullH, fld);
                        full.setPixels(dst, 0, ow, x0, y0, ow, oh);
                        applied = true;
                    }
                }
                res.warpMs = System.currentTimeMillis() - tw;
            }

            // ---------- ⑤' 身体塑形：收腰 / 窄肩 / 瘦手臂（全分辨率）----------
            if ((bodyPose != null || bodyGeo != null) && bodyP != null) {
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
                    if (!shaped && bodyGeo == null && bodySegM != null) bodyGeo = BodySlim.buildGeo(bodySegM, ww, wh);
                    if (!shaped && bodyGeo == null) throw new IllegalStateException("身体选区不可用");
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
                    applied = true;
                } catch (Throwable bt) {
                    throw new IllegalStateException("塑形处理失败，未保存不完整的照片", bt);
                }
                res.bodyMs = (res.bodyMs <= 0 ? 0 : res.bodyMs) + (System.currentTimeMillis() - tb);
            }

            // ---------- ⑤'' 基础调整（曝光/对比度/高光/阴影/饱和度/色温）----------
            int[] adj = extras == null ? null : extras.adjust;
            if (adj != null && !Adjust.isOff(adj)) {
                applied = true;
                int[] ax = new int[fullW * Math.min(256, fullH)];
                for (int y = 0; y < fullH; y += 256) {
                    int rows = Math.min(256, fullH - y);
                    full.getPixels(ax, 0, fullW, 0, y, fullW, rows);
                    Adjust.apply(ax, fullW, rows, adj);
                    full.setPixels(ax, 0, fullW, 0, y, fullW, rows);
                }
            }

            if (studio.active()) {
                applied = true;
                boolean protect=false;
                for(float[] point:studio.points) if(point[3]==PortraitStudio.PROTECT) protect=true;
                Bitmap original=protect?(input!=null?input:BeautyPage.decodeUpright(src,0)):null;
                try {
                    if(protect && (original==null || original.getWidth()!=fullW || original.getHeight()!=fullH))
                        throw new IllegalStateException("无法回读保护区域");
                    studio.apply(ctx, full, original, bodySegM, ww, wh, gF, studio.needsHeal() && (spotOn || SpotInpaint.available(ctx)));
                } finally { if(original!=null && original!=input)original.recycle(); }
            }
            if(extras!=null && extras.inMemory) {res.pixels=full;full=null;return res;}
            if (!applied || pixelsHash(full, fullW, fullH) == beforeHash) {
                // 一步没执行，或执行完像素和原图逐位一致（如只画了保护笔迹 / 没有可修复的斑点）：
                // 不另存和原图一样的副本，批量自动处理也不会删原片
                res.message = "当前参数没有效果，未另存副本";
                res.completeEffects = false;
                return res;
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
            res.completeEffects = allTrusted && !truncatedFaces && !skinPartial && !makeupPartial
                    && !genderOffPartial
                    && (!flowRequested || flowAll)
                    && (!spotOn || (res.spotApplied && !res.spotPartial))
                    && (!flashOn || res.flashInfo == null || !res.flashInfo.contains("退回"))
                    && (!relightOn || (res.relightInfo != null && res.relightInfo.startsWith("光影已启用")));
            try { full.recycle(); } catch (Throwable ignored) { }
            full = null;
            res.message = (w.bytes > 0 ? "已保存 " : "已写文件 ") + res.outName
                    + "  " + fullW + "x" + fullH + "  " + (cost / 1000) + "." + (cost % 1000) / 100 + "s"
                    + (geoms.size() > 1 ? " · " + geoms.size() + " 张人脸" : "")
                    + (trusted ? "" : "（人脸框不可信，已跳过瘦脸）")
                    + (truncatedFaces ? " · 人脸超过上限，仅处理最大的 " + res.faces + " 张" : "")
                    + (skinPartial ? " · 部分人脸区域过小，皮肤未完整处理" : "")
                    + (makeupPartial ? " · 部分人脸缺少关键点，妆容未完整应用" : "")
                    + (genderOffPartial ? " · 部分人脸因男女程度设为关闭未美化" : "")
                    + (flowRequested && !flowAll ? " · 部分人脸缺少关键点，面部流畅未完整应用" : "")
                    + (spotOn && !res.spotApplied ? " · AI 未应用" : "")
                    + (res.spotPartial ? " · AI 仅部分人脸生效" : "")
                    + (!res.completeEffects ? " · 部分效果未完整应用，已保留原片" : "");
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

    /** 未压缩像素摘要：写盘前比对处理前后，逐位相同视为没有效果。 */
    private static long pixelsHash(Bitmap b, int w, int h) {
        final int rows = Math.min(256, h);
        int[] buf = new int[w * rows];
        long hsh = 1469598103934665603L;
        for (int y = 0; y < h; y += rows) {
            int n = Math.min(rows, h - y);
            b.getPixels(buf, 0, w, 0, y, w, n);
            int len = w * n;
            for (int i = 0; i < len; i++) hsh = (hsh ^ buf[i]) * 1099511628211L;
        }
        return hsh;
    }

    /** 已调色位图直接进入人像，不生成中间 JPEG。调用方始终拥有 input。 */
    public static Bitmap renderPortrait(Context ctx, File src, Bitmap input, String json) throws Exception {
        if(json==null || json.isEmpty())return input;
        JSONObject document=new JSONObject(json);
        JSONObject pm=document.getJSONObject("params");
        int[] values=readVector(pm,"skin_shape",new int[BeautyPage.P_COUNT]);
        int[] makeup=readVector(pm,"makeup",Makeup.defaults());
        int[] flash=readVector(pm,"flash",new int[FlashLook.COUNT]);
        int[] tone=readVector(pm,"tone",new int[SkinTone.COUNT]);
        int spot=pm.optInt("spot",0);
        Extras extra=new Extras(readVector(pm,"adjust",Adjust.defaults()),readVector(pm,"relight",Relight.defaults()),
                spot>0?new int[]{1,spot,0}:null,PortraitStudio.read(pm.optJSONObject("studio")));
        extra.inMemory=true;extra.input=input;
        Result result=applyFull(ctx,src,values,flash,tone,makeup,"",extra);
        if(result.pixels==null)throw new IllegalStateException(result.message);
        return result.pixels;
    }
    private static int[] readVector(JSONObject pm,String name,int[] defaults) {
        org.json.JSONArray values=pm.optJSONArray(name);
        if(values!=null)for(int j=0;j<defaults.length;j++)defaults[j]=values.optInt(j,defaults[j]);
        return defaults;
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

    public static Portrait.Face[] toFaces(java.util.List<SlimFit.Geom> gs) {
        if (gs == null || gs.isEmpty()) return new Portrait.Face[0];
        Portrait.Face[] out = new Portrait.Face[gs.size()];
        for (int i = 0; i < out.length; i++) out[i] = toFace(gs.get(i));
        return out;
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

    /** 多人时按最近人脸中心分配像素，避免重叠 ROI 被两张脸重复处理。 */
    public static void restrictToFaceOwner(byte[] arr, int rw, int rh, int rx0, int ry0,
                                            int ww, int wh, int fullW, int fullH,
                                            java.util.List<SlimFit.Geom> geoms, int faceIndex) {
        if (arr == null || geoms == null || geoms.size() <= 1) return;
        final float invX = ww / (float) Math.max(1, fullW);
        final float invY = wh / (float) Math.max(1, fullH);
        for (int y = 0; y < rh; y++) {
            float wy = (ry0 + y) * invY;
            int row = y * rw;
            for (int x = 0; x < rw; x++) {
                int idx = row + x;
                if ((arr[idx] & 0xFF) == 0) continue;
                float wx = (rx0 + x) * invX;
                int nearest = 0;
                float best = Float.MAX_VALUE;
                for (int k = 0; k < geoms.size(); k++) {
                    SlimFit.Geom g = geoms.get(k);
                    float dx = wx - g.cx, dy = wy - g.cy;
                    float d = dx * dx + dy * dy;
                    if (d < best - 1e-4f || (Math.abs(d - best) <= 1e-4f && k < nearest)) {
                        best = d; nearest = k;
                    }
                }
                if (nearest != faceIndex) arr[idx] = 0;
            }
        }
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
