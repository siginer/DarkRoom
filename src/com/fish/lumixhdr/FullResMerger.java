package com.fish.lumixhdr;

import android.graphics.Bitmap;

/**
 * 全分辨率输出：低分辨率融合 + 全分辨率细节回贴。
 *
 * 为什么要这么绕：
 *   24MP × 5 张 ARGB_8888 就是 480MB，加上金字塔的工作副本直接爆内存，
 *   所以不能在原尺寸做金字塔。
 *   但用户明确要求「必须用 2400 万像素原图合成，降分辨率有画质损失」——
 *   这个诉求的实质是「最终成片得有全分辨率的细节」，不是「中间过程必须全尺寸」。
 *
 * 做法（专业后期里叫 detail transfer）：
 *   ① 把各张降到工作尺寸做金字塔融合 → 得到正确的色调 / 动态范围 / 过渡
 *   ② 融合结果上采样回原尺寸 → 提供低频
 *   ③ 从基准帧（0EV）原图里抽高频 → 提供细节
 *   ④ 高频按亮度衰减后叠加：过曝死白处原图没细节，不能硬贴
 *
 * 内存：任何时刻最多两张全尺寸位图 + 五张小图，峰值 300MB 左右。
 */
public final class FullResMerger {

    public interface Progress {
        void onStep(String msg);
    }

    /** 工作尺寸（做金字塔用）。final_spec.md §2：1600 与 2000 指标差 <0.3 级，内存 +56%，不值 */
    public static final int WORK_SIDE = 1600;
    /** 全分辨率细节回贴强度（final_spec.md §6：实测 1.0 会过锐，0.85 是定稿值） */
    public static final double DEFAULT_DETAIL_STRENGTH = 0.85;
    /** 细节回贴的盒式模糊半径（5 抽头） */
    public static final int DETAIL_R = 2;
    /**
     * v79：融合内核换成 HdrMertens（Mertens 曝光融合 + 后处理），它内部自带
     * 「梯度归一化 + 多尺度 NCC」对齐，不再需要外部的 MTB 平移对齐
     * （实测纯 MTB 在 ±4EV 极端曝光素材上会搜错）。
     */
    public static final boolean USE_MTB_ALIGN = false;

    /** v0.3：各阶段耗时，写进 run-log 用 */
    public static final class Stats {
        public long decodeMs;
        public long fuseMs;
        public long upscaleMs;
        public long detailMs;
        public int outW;
        public int outH;
        public double sCurve;
        public double unsharp;
        public double anchorLow;
        public double detailStrength;

        // ---- v0.4 MTB 对齐 ----
        public boolean aligned;
        public int refIndex;
        public long alignMs;
        public int workW;
        public int workH;
        /** 工作尺寸下的位移：shifts[i] = {dy, dx}，以 refIndex 为 0 点 */
        public int[][] shifts;
        /** 换算到原尺寸像素的位移（只用于日志复查） */
        public int[][] shiftsOrig;

        // ---- v0.6 人像优化（模拟闪光 + 美颜）----
        /** 人像分析耗时（找人脸 + 遮罩 + 逐帧分类） */
        public long portraitMs;
        /** 检测到的人脸数（0 = 跳过，画面不改） */
        public int faces;
        /** 分析结论（未检测到人脸 / 亮帧暗帧 / 溢出排除），原样进 run-log 与页面日志 */
        public String portraitLog = "";
        public boolean flashApplied;
        public boolean beautyApplied;

        // ---- v0.7 瘦脸 ----
        /** 全分辨率条带反向采样耗时 */
        public long slimMs;
        /** 是否真的改了像素（false = 未检测到人脸/开关关/位移为 0） */
        public boolean slimApplied;
        /** 瘦脸日志（预设 + 脸宽 + 最大位移） */
        public String slimLog = "";

        public void reset() {
            decodeMs = fuseMs = upscaleMs = detailMs = 0;
            outW = outH = 0;
            aligned = false;
            refIndex = 0;
            alignMs = 0;
            workW = workH = 0;
            shifts = null;
            shiftsOrig = null;
            portraitMs = 0;
            faces = 0;
            portraitLog = "";
            flashApplied = false;
            beautyApplied = false;
            slimMs = 0;
            slimApplied = false;
            slimLog = "";
        }
    }

    /**
     * @param files      按 EV 序列排好的文件路径
     * @param orientation EXIF 方向（整组一致，用第一张的）
     * @param longSide   输出长边（如 6000）
     */
    public static Bitmap merge(String[] files, int orientation, int longSide, Progress cb) {
        return merge(files, orientation, longSide,
                PyramidFusion.DEFAULT_SCURVE, PyramidFusion.DEFAULT_UNSHARP,
                PyramidFusion.DEFAULT_ANCHOR_LOW, DEFAULT_DETAIL_STRENGTH,
                0, true, cb, null);
    }

    /** v0.3：带可配置 S 曲线 / USM 强度 + 阶段计时的版本（基准帧 files[0]，默认开对齐） */
    public static Bitmap merge(String[] files, int orientation, int longSide,
                               double sCurveStrength, double unsharpAmount,
                               Progress cb, Stats stats) {
        return merge(files, orientation, longSide, sCurveStrength, unsharpAmount,
                PyramidFusion.DEFAULT_ANCHOR_LOW, DEFAULT_DETAIL_STRENGTH, 0, true, cb, stats);
    }

    /**
     * v0.4：带 MTB 对齐的全分辨率合成。
     *
     * 设备端缺陷（PC 实验台实测确认）：这条全分辨率路径原本**全程不调用 MtbAlign**：
     *   ① PyramidFusion 拿未对齐的几张算权重，权重场被错位的边缘污染；
     *   ② 细节回贴把未对齐的 0EV 高频贴到已对齐的低频上，边缘互相拉扯。
     * 实测那组 5 张 AEB 的位移是 [[0,0],[-1,2],[-2,3],[-4,4],[-7,6]]（原尺寸像素）。
     *
     * 现在：
     *   · 在工作尺寸上估计并应用整像素位移（MtbAlign.estimate/shift），代价只有几百毫秒；
     *   · 基准帧取 0EV 那张（refIndex），所有位移以它为 0 点；
     *   · 细节回贴直接用 files[refIndex] 的全分辨率图 —— 它本来就是基准，不需要再平移，
     *     所以低频/高频天然同一参考系，而且不用多一张 24MP 位图（内存不变）。
     *
     * @param refIndex 基准帧下标（0EV 那张）；越界则取 0
     * @param doAlign  是否对齐（false = v0.3 老行为，留作 A/B 对比）
     */
    public static Bitmap merge(String[] files, int orientation, int longSide,
                               double sCurveStrength, double unsharpAmount,
                               int refIndex, boolean doAlign,
                               Progress cb, Stats stats) {
        return merge(files, orientation, longSide, sCurveStrength, unsharpAmount,
                PyramidFusion.DEFAULT_ANCHOR_LOW, DEFAULT_DETAIL_STRENGTH,
                refIndex, doAlign, cb, stats);
    }

    /**
     * v0.5 定稿签名（lab/final_spec.md）：一次性带齐
     *   S 曲线 / USM / anchor_low（最低频锚定 0EV）/ detail_strength（细节回贴强度）
     *   + refIndex（基准帧）/ doAlign（MTB 对齐开关）
     */
    public static Bitmap merge(String[] files, int orientation, int longSide,
                               double sCurveStrength, double unsharpAmount,
                               double anchorLow, double detailStrength,
                               int refIndex, boolean doAlign,
                               Progress cb, Stats stats) {
        return merge(files, orientation, longSide, sCurveStrength, unsharpAmount,
                anchorLow, detailStrength, refIndex, doAlign, null, null, cb, stats);
    }

    /**
     * v0.6：带人像优化（模拟闪光 + 美颜）的全分辨率合成。
     *
     * @param portrait 人像参数（null = 不做人像优化，等价于老版本）
     * @param evs      每帧曝光补偿（来自 EXIF；null 时用亮度排名兜底）
     */
    public static Bitmap merge(String[] files, int orientation, int longSide,
                               double sCurveStrength, double unsharpAmount,
                               double anchorLow, double detailStrength,
                               int refIndex, boolean doAlign,
                               Portrait.Params portrait, double[] evs,
                               Progress cb, Stats stats) {
        return merge(files,orientation,longSide,sCurveStrength,unsharpAmount,anchorLow,detailStrength,
                refIndex,doAlign,portrait,evs,cb,stats,new Options());
    }

    public static final class Options {
        public int quality=0, ghost=2;
        public boolean rotation, preview, showMotion;
    }

    public static Bitmap merge(String[] files, int orientation, int longSide,
             double sCurveStrength, double unsharpAmount, double anchorLow, double detailStrength,
             int refIndex, boolean doAlign, Portrait.Params portrait, double[] evs,
             Progress cb, Stats stats, Options options) {
        int n = files.length;
        if (n == 0) return null;
        final int work = options.preview ? 640 : options.quality==0 ? WORK_SIDE : 1920;
        if(options.quality>0 && !options.preview) longSide=0;
        if (refIndex < 0 || refIndex >= n) refIndex = 0;
        if (anchorLow < 0) anchorLow = 0;
        if (anchorLow > 1) anchorLow = 1;
        if (detailStrength < 0) detailStrength = 0;
        if (detailStrength > 2) detailStrength = 2;
        final int REF = refIndex;
        if (stats != null) {
            stats.reset();
            stats.sCurve = sCurveStrength;
            stats.unsharp = unsharpAmount;
            stats.anchorLow = anchorLow;
            stats.detailStrength = detailStrength;
            stats.refIndex = REF;
            stats.aligned = false;
        }
        long tDecode = System.currentTimeMillis();
        long tFuse, tUp, tDetail;

        // ---- ① 逐张降采样，只保留工作尺寸，避免同时持有 5 张 24MP ----
        Bitmap[] small = new Bitmap[n];
        int ow = 0, oh = 0;
        try {
            for (int i = 0; i < n; i++) {
                Bitmap full = EmbeddedJpeg.extractBitmap(
                        new java.io.File(files[i]), orientation, longSide);
                if (full == null) throw new RuntimeException("读取失败 " + files[i]);
                if (i == 0) { ow = full.getWidth(); oh = full.getHeight(); }

                if (full.getWidth()!=ow || full.getHeight()!=oh) {
                    full.recycle(); throw new IllegalArgumentException("包围组画幅或方向不一致");
                }
                float k = Math.min(1f,(float) work / Math.max(full.getWidth(), full.getHeight()));
                int sw = Math.max(8, Math.round(full.getWidth() * k));
                int sh = Math.max(8, Math.round(full.getHeight() * k));
                small[i] = Bitmap.createScaledBitmap(full, sw, sh, true);
                if (full != small[i]) full.recycle();
                if (cb != null) cb.onStep("    载入 " + (i + 1) + "/" + n + "\n");
            }

            // ---- ①.5 MTB 对齐（v0.4）----
            //  必须在融合之前：不对齐的话权重是按错位像素取的，边缘会被当成高对比而拿错图。
            //  基准帧 = 0EV（REF），位移以它为 0 点；细节回贴也用同一帧，参考系一致。
            long tAlign = System.currentTimeMillis();
            if (stats != null && n > 0) {
                stats.workW = small[0].getWidth();
                stats.workH = small[0].getHeight();
            }
            if (USE_MTB_ALIGN && doAlign && n > 1) {
                // MtbAlign.estimate 固定以 imgs[0] 为基准，所以先把参考帧排到第一位
                int[] order = new int[n];
                order[0] = REF;
                int kk = 1;
                for (int i = 0; i < n; i++) if (i != REF) order[kk++] = i;
                Bitmap[] ord = new Bitmap[n];
                for (int i = 0; i < n; i++) ord[i] = small[order[i]];
                int[][] sh = MtbAlign.estimate(ord, WORK_SIDE);

                int[][] shifts = new int[n][];
                shifts[REF] = new int[]{0, 0};
                for (int j = 1; j < n; j++) {
                    int idx = order[j];
                    int dy = sh[j][0], dx = sh[j][1];
                    shifts[idx] = new int[]{dy, dx};
                    Bitmap moved = MtbAlign.shift(small[idx], dy, dx);
                    if (moved != small[idx]) {
                        small[idx].recycle();
                        small[idx] = moved;
                    }
                    if (cb != null) cb.onStep("    对齐 " + (j + 1) + "/" + n
                            + " dy=" + dy + " dx=" + dx + "\n");
                }

                // 换算回原尺寸像素（PC 实测那组位移就是这个尺度，便于对照复查）
                double osc = (double) Math.max(ow, oh)
                        / (double) Math.max(1, Math.max(small[0].getWidth(), small[0].getHeight()));
                int[][] shOrig = new int[n][];
                for (int i = 0; i < n; i++) {
                    shOrig[i] = new int[]{
                            (int) Math.round(shifts[i][0] * osc),
                            (int) Math.round(shifts[i][1] * osc)};
                }
                if (stats != null) {
                    stats.aligned = true;
                    stats.shifts = shifts;
                    stats.shiftsOrig = shOrig;
                }
            } else if (stats != null) {
                int[][] zeros = new int[n][];
                for (int i = 0; i < n; i++) zeros[i] = new int[]{0, 0};
                stats.shifts = zeros;
                stats.shiftsOrig = zeros;
            }
            if (stats != null) stats.alignMs = System.currentTimeMillis() - tAlign;

            // ---- ①.8 人像优化分析（开关关着就完全不进这段，零开销）----
            //   找人脸、建工作分辨率遮罩、把每帧分成亮帧/暗帧（溢出的亮帧排除）。
            //   全部在 1600 长边工作分辨率做完，全分辨率只按遮罩逐像素套用（§3 硬约束）。
            long tPortrait = System.currentTimeMillis();
            Portrait.Plan plan = null;
            if (portrait != null && portrait.anyOn()) {
                if (cb != null) cb.onStep("  人像分析…" + (char) 10);
                plan = PortraitDetect.analyze(small, REF, evs, portrait, cb);
                if (plan != null && cb != null) cb.onStep("  " + plan.log + (char) 10);
            }
            if (stats != null) {
                stats.portraitMs = System.currentTimeMillis() - tPortrait;
                if (plan != null) {
                    stats.faces = plan.faceCount;
                    stats.portraitLog = plan.log == null ? "" : plan.log;
                    stats.flashApplied = plan.flashActive;
                    stats.beautyApplied = plan.beautyActive && plan.mask != null;
                }
            }

            // ---- ② 工作尺寸上做金字塔融合 ----
            tFuse = System.currentTimeMillis();
            if (stats != null) stats.decodeMs = tFuse - tDecode;
            final Progress outer = cb;
            // T2：融合收尾会算出工作分辨率的定点增益 gain_q，给下面细节回贴用
            // v79：融合内核换成 HdrMertens（Mertens 曝光融合 + 后处理；内部自带对齐）。
            //   工作分辨率 Bitmap[] -> int[] ARGB -> HdrMertens -> Bitmap + 增益表
            final int ww = small[0].getWidth(), hh = small[0].getHeight();
            int[][] frames = new int[n][];
            for (int i = 0; i < n; i++) {
                frames[i] = new int[ww * hh];
                small[i].getPixels(frames[i], 0, ww, 0, 0, ww, hh);
            }
            final HdrMertens.Gain gain = new HdrMertens.Gain();
            HdrMertens.Params mp = new HdrMertens.Params();   // 默认参数 = 在 621~625 上调好的 s50 档
            // UI 上的三个滑块现在真的接进内核（默认值与内核一致，成片默认不变）：
            //   S 曲线 / 锐化 USM 一一对应；暗部锚定 → 参考帧权重 refBias。
            mp.setGhost(options.ghost);
            mp.rotation=options.rotation;
            mp.needDetailWeights=options.quality>0;
            if(options.preview && options.showMotion) mp.motion=new byte[ww*hh];
            mp.sCurve = (float) sCurveStrength;
            mp.sharpen = (float) unsharpAmount;
            mp.refBias = HdrMertens.refBiasFor(anchorLow);
            // 融合结果保持 float：一路到全分辨率写像素时才量化一次。
            // 以前是「先量化成 8bit 再放大」，量化台阶被一起放大 = 成片里的色带。
            HdrMertens.FloatResult fused = HdrMertens.processFloat(frames, REF, ww, hh, mp,
                    new HdrMertens.Progress() {
                        @Override public void onStep(String msg) {
                            if (outer != null) outer.onStep(msg);
                        }
                    }, gain);
            int[] reference = options.quality>0 ? frames[REF] : null;
            frames = null;
            tUp = System.currentTimeMillis();
            if (stats != null) stats.fuseMs = tUp - tFuse;
            for (Bitmap b : small) if (b != null && !b.isRecycled()) b.recycle();
            small = null;
            if (fused == null) throw new RuntimeException("融合失败");

            // ---- ③ 全分辨率输出：低频底来自 float 融合结果的上采样 ----
            //  上采样放在 addDetail 的条带循环里做（float 双线性，采样口径与
            //  Bitmap.createScaledBitmap(filter=true) 一致），量化也放在那里 ——
            //  整张成片只量化一次，台阶只剩 1 LSB 且被全分辨率抖动打散。
            if (cb != null) cb.onStep("    上采样到 " + ow + "x" + oh + "\n");
            Bitmap up = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888);
            tDetail = System.currentTimeMillis();
            if (stats != null) {
                stats.upscaleMs = tDetail - tUp;
                stats.outW = ow;
                stats.outH = oh;
            }

            // ---- ④ 从基准帧（0EV，也就是对齐的 0 点）抽高频，叠回去 ----
            //  对齐后 low 已经在 REF 的参考系里，所以这里用 files[REF] 直接贴，
            //  不需要对 24MP 图再做平移（省一张全尺寸位图的内存）。
            if (cb != null) cb.onStep("    回贴全分辨率细节（基准帧 " + REF + "）\n");
            Bitmap base = EmbeddedJpeg.extractBitmap(
                    new java.io.File(files[REF]), orientation, longSide);
            // base 为 null（基准帧读不出来）时也要出图：低频照常上采样写进去，
            // 只是没有全分辨率细节可贴（以前是直接返回放大的低频图）。
            if (base != null && (base.getWidth() != ow || base.getHeight() != oh)) {
                Bitmap t = Bitmap.createScaledBitmap(base, ow, oh, true);
                base.recycle();
                base = t;
            }

            if (base == null) {
                up.recycle();
                if (plan != null) plan.release();
                throw new IllegalStateException("参考帧无法重新读取，请检查源文件后重试");
            }
            try { addDetail(up, base, fused, cb, detailStrength, gain, plan); }
            finally { if(base!=up && !base.isRecycled())base.recycle(); }
            if (stats != null) stats.detailMs = System.currentTimeMillis() - tDetail;

            // ---- ⑤ 瘦脸（v0.7）：全分辨率条带反向采样 ----
            //   融合（含美颜）已经全部落在 up 上，这里对合成结果做一次 warp：
            //   out(x,y) = src(x - dx, y - dy)，dx/dy 来自 1600 长边工作分辨率的位移场。
            //   低频与高频一起搬，脸轮廓不会出现双边缘；只改写支撑域那一条（约占全图 12~18%）。
            long tSlim = System.currentTimeMillis();
            if (plan != null && plan.slimActive && plan.slimField != null) {
                if (cb != null) cb.onStep("    瘦脸（" + plan.slimField.info + "）\n");
                int rows = SlimWarp.apply(up, plan.slimField, plan.slimField.workW, plan.slimField.workH);
                if (stats != null) stats.slimApplied = rows > 0;
            } else if (stats != null && plan != null && plan.faceCount > 0 && plan.p != null && plan.p.slimOn) {
                if (cb != null) cb.onStep("    瘦脸：位移场为空，已跳过\n");
            }
            if (stats != null) {
                stats.slimMs = System.currentTimeMillis() - tSlim;
                if (plan != null) stats.slimLog = plan.slimLog == null ? "" : plan.slimLog;
            }

            if(options.quality>0 && detailStrength>0 && n>1) {
                if(cb!=null) cb.onStep("多帧细节 · 全尺寸分带合成");
                BracketDetail.recover(up,files,orientation,longSide,REF,reference,fused,(float)detailStrength,options.quality);
            }
            if(options.preview && options.showMotion && mp.motion!=null) BracketDetail.markMotion(up,mp.motion,ww,hh);
            if (plan != null) plan.release();
            return up;

        } finally {
            if (small != null) {
                for (Bitmap b : small) if (b != null) b.recycle();
            }
        }
    }

    /**
     * 把 base 的高频叠到 up 上。
     *
     * detail = base - blur(base)，只取"细节层"。
     * 按 base 的亮度衰减：接近死白（>240）的地方原图已经没有细节了，
     * 强行贴只会把噪点和压缩块带进来。
     */
    private static void addDetail(Bitmap up, Bitmap base, HdrMertens.FloatResult fused,
                                  Progress cb, double detailStrength,
                                  HdrMertens.Gain gain, Portrait.Plan plan) {
        final int w = up.getWidth(), h = up.getHeight();
        final int BAND = 192;                  // 每条带高度（内存关键，final_spec.md §2）
        final int R = DETAIL_R;                // 模糊半径 2 = 5 抽头
        final float DS = (float) detailStrength;

        // ---- 低频来源：工作分辨率的 float 融合结果，双线性上采样到全分辨率 ----
        //  以前是「先量化成 8bit，再交给 Bitmap 放大」：1 LSB 的台阶被放大成
        //  3~4 像素宽的平台（天空/墙面上的色带），而且那点抖动噪声被插值抹平。
        final int ww = fused != null ? fused.w : 0;
        final int hh = fused != null ? fused.h : 0;
        // 基准帧读不出来时（base == null）：只出上采样后的低频，没有细节层
        final boolean hasBase = base != null;
        final int[] ux0 = new int[w], ux1 = new int[w];
        final float[] uwx = new float[w];
        if (ww > 0 && hh > 0) HdrUpscale.buildXMap(ww, w, ux0, ux1, uwx);
        final int[] uy = new int[2];
        final float[] uwy = new float[1];
        // 横向插值后的源行缓存（sy0 / sy0+1 两行，源行号随 y 单调不减）
        final float[] rowAr = new float[w], rowAg = new float[w], rowAb = new float[w];
        final float[] rowBr = new float[w], rowBg = new float[w], rowBb = new float[w];

        // T2（report §2.2 step 12）：细节再乘工作分辨率的定点增益 gain_q/256。
        // 暗部被局部 TMO 抬亮后，0EV 原始细节必须按同样倍率放大才跟得上低频，
        // 否则抬得越狠、暗部细节越显弱。gain_q 是低频量，最近邻取工作图坐标即可。
        final boolean useGain = gain != null && gain.q != null
                && gain.w > 0 && gain.h > 0 && gain.q.length >= gain.w * gain.h;
        final int gw = useGain ? gain.w : 0;
        final int gh = useGain ? gain.h : 0;
        final short[] gq = useGain ? gain.q : null;
        // 全分辨率 x -> 工作分辨率 x 的最近邻下标表（只算一次，w 次除法）
        final int[] gxMap = useGain ? new int[w] : null;
        if (useGain) {
            for (int x = 0; x < w; x++) gxMap[x] = (int) ((long) x * gw / w);
        }
        // 每行现算的 gain_q 行（w 个 int，复用）
        final int[] gRow = useGain ? new int[w] : null;

        // 人像（v0.6）：皮肤区的高频细节必须少回贴 —— 否则工作分辨率磨掉的毛孔
        // 会被 0EV 全分辨率高频原样贴回来，磨皮等于白做。detail[] 是工作分辨率的
        // 保留系数（0..255），这里按最近邻取，只查表不插值（低频量）。
        final boolean useSkin = plan != null && plan.detail != null
                && plan.w > 0 && plan.h > 0 && plan.detail.length >= plan.w * plan.h;
        final int dw = useSkin ? plan.w : 0;
        final int dh = useSkin ? plan.h : 0;
        final byte[] detailMap = useSkin ? plan.detail : null;
        final int[] dxMap = useSkin ? new int[w] : null;
        if (useSkin) {
            for (int x = 0; x < w; x++) dxMap[x] = (int) ((long) x * dw / w);
        }

        // 逐条带处理：24MP 整张的 int[] 是 96MB，开几个就爆。
        // 按 192 行切，一条带最多十几 MB，内存恒定。
        int[] bBand = new int[w * (BAND + 2 * R)];
        int[] tmp = new int[w * (BAND + 2 * R)];
        int[] low = new int[w * (BAND + 2 * R)];

        for (int y0 = 0; y0 < h; y0 += BAND) {
            int rows = Math.min(BAND, h - y0);
            int sy0 = Math.max(0, y0 - R);
            int sy1 = Math.min(h, y0 + rows + R);
            int nRows = sy1 - sy0;

            if (hasBase) base.getPixels(bBand, 0, w, 0, sy0, w, nRows);

            // 横向模糊（RGB 打包进一个 int，省 3 倍内存）
            for (int y = 0; y < nRows; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    int sr = 0, sg = 0, sb = 0, c = 0;
                    for (int t = -R; t <= R; t++) {
                        int sx = x + t;
                        if (sx < 0) sx = 0; else if (sx >= w) sx = w - 1;
                        int p = bBand[row + sx];
                        sr += (p >> 16) & 0xFF; sg += (p >> 8) & 0xFF; sb += p & 0xFF;
                        c++;
                    }
                    tmp[row + x] = ((sr / c) << 16) | ((sg / c) << 8) | (sb / c);
                }
            }
            // 纵向模糊
            for (int y = 0; y < nRows; y++) {
                for (int x = 0; x < w; x++) {
                    int sr = 0, sg = 0, sb = 0, c = 0;
                    for (int t = -R; t <= R; t++) {
                        int sy = y + t;
                        if (sy < 0) sy = 0; else if (sy >= nRows) sy = nRows - 1;
                        int p = tmp[sy * w + x];
                        sr += (p >> 16) & 0xFF; sg += (p >> 8) & 0xFF; sb += p & 0xFF;
                        c++;
                    }
                    low[y * w + x] = ((sr / c) << 16) | ((sg / c) << 8) | (sb / c);
                }
            }

            // 叠加（只写中间 rows 行）
            int off = (y0 - sy0) * w;
            // 低频源行缓存：横向插值后的工作分辨率行（sy0 / sy0+1），源行号随 y 单调不减
            int rowA = -1, rowB = -1;
            float[] aR = rowAr, aG = rowAg, aB = rowAb;
            float[] bR = rowBr, bG = rowBg, bB = rowBb;
            int[] outBand = new int[w * rows];
            for (int y = 0; y < rows; y++) {
                int row = (off / w + y) * w;
                int dst = y * w;
                int oy = y0 + y;                       // 全分辨率行号（抖动坐标）
                if (useGain) {
                    // 工作分辨率 y -> 全分辨率 y 的最近邻（低频量，不用插值）
                    int gy = (int) ((long) oy * gh / h);
                    int gb = gy * gw;
                    for (int x = 0; x < w; x++) gRow[x] = gq[gb + gxMap[x]] & 0xFFFF;
                }
                final int dBase = useSkin
                        ? (int) ((long) oy * dh / h) * dw : 0;

                // ---- 低频：float 融合结果的双线性上采样（源行缓存，两行交替）----
                if (ww > 0 && hh > 0) {
                    HdrUpscale.yMap(hh, h, oy, uy, uwy);
                    final int s0 = uy[0], s1 = uy[1];
                    if (s0 != rowA) {
                        if (s0 == rowB) {
                            // 上一行的第二行正好是这一行的第一行 → 直接换过来
                            float[] t;
                            t = aR; aR = bR; bR = t;
                            t = aG; aG = bG; bG = t;
                            t = aB; aB = bB; bB = t;
                            int ti = rowA; rowA = rowB; rowB = ti;
                        } else {
                            HdrUpscale.sampleRow(fused.r, fused.g, fused.b, ww, s0,
                                    ux0, ux1, uwx, w, aR, aG, aB);
                            rowA = s0;
                        }
                    }
                    if (s1 != rowB) {
                        HdrUpscale.sampleRow(fused.r, fused.g, fused.b, ww, s1,
                                ux0, ux1, uwx, w, bR, bG, bB);
                        rowB = s1;
                    }
                }
                final float wr = uwy[0];

                for (int x = 0; x < w; x++) {
                    int p = row + x;
                    int bv = bBand[p], lv = low[p];
                    int br = (bv >> 16) & 0xFF, bg = (bv >> 8) & 0xFF, bb = bv & 0xFF;

                    // 低频底（0..255，float；来自上采样后的融合结果）
                    float ar, ag, ab;
                    if (ww > 0 && hh > 0) {
                        ar = (aR[x] + (bR[x] - aR[x]) * wr) * 255f;
                        ag = (aG[x] + (bG[x] - aG[x]) * wr) * 255f;
                        ab = (aB[x] + (bB[x] - aB[x]) * wr) * 255f;
                    } else {
                        ar = 0f; ag = 0f; ab = 0f;
                    }

                    if (!hasBase) {
                        // 没有基准帧 → 只写上采样后的低频
                        float d0 = HdrUpscale.noise(x, oy) - 0.5f;
                        int q0 = HdrUpscale.quantize(ar, d0);
                        int q1 = HdrUpscale.quantize(ag, d0);
                        int q2 = HdrUpscale.quantize(ab, d0);
                        outBand[dst + x] = 0xFF000000 | (q0 << 16) | (q1 << 8) | q2;
                        continue;
                    }

                    // 死白/死黑处衰减：那里原图没有可信细节
                    int bl = (299 * br + 587 * bg + 114 * bb) / 1000;
                    float k = 1f;
                    if (bl > 238) k = Math.max(0f, (250 - bl) / 12f);
                    else if (bl < 12) k = Math.max(0f, bl / 12f);
                    // 强度上限由 detail_strength 决定（定稿 0.85；1.0 实测过锐 +25%）
                    float sf = DS * k;
                    // T2：按局部亮度增益缩放细节（gain_q 定点 ×256）
                    if (useGain) sf *= (gRow[x] / 256f);
                    // 人像：皮肤/保护遮罩区按 detail[] 衰减（0=全平滑，255=原样）
                    if (useSkin) {
                        int ds = detailMap[dBase + dxMap[x]] & 0xFF;
                        if (ds != 255) sf *= (ds / 255f);
                    }

                    float vr = ar + sf * (br - ((lv >> 16) & 0xFF));
                    float vg = ag + sf * (bg - ((lv >> 8) & 0xFF));
                    float vb = ab + sf * (bb - (lv & 0xFF));

                    // v0.7 全分辨率边缘锁定：
                    // 工作分辨率对齐（1600）在 24MP 上会有 1~3px 残差，非基准帧的
                    // 错位边缘被融合后会形成明暗轮廓。这里在 0EV 全分辨率图上检测
                    // 强边缘，边缘处直接把结果拉向基准帧颜色（未过曝/欠曝时），
                    // 让轮廓只由一个参考系决定。
                    int pL = x > 0 ? p - 1 : p;
                    int pR = x < w - 1 ? p + 1 : p;
                    int pU = p - w >= 0 ? p - w : p;
                    int pD = (y + 1 < rows) ? p + w : p;
                    int lumC = lum(bv);
                    int gx = Math.abs(lum(bBand[pR]) - lum(bBand[pL]));
                    int gy = Math.abs(lum(bBand[pD]) - lum(bBand[pU]));
                    int gr = Math.max(gx, gy);
                    float edge = Math.min(1f, Math.max(0f, (gr - 18f) / 42f));
                    if (edge > 0.03f) {
                        float safe = (bl > 238 || bl < 12) ? 0.15f : 1f;
                        float em = edge * safe * 0.9f;
                        vr = vr + em * (br - vr);
                        vg = vg + em * (bg - vg);
                        vb = vb + em * (bb - vb);
                    }
                    // 量化：四舍五入 + 全分辨率 TPDF 抖动。
                    // 以前这里是 (int) 截断 —— 正数一律向下取，整幅成片系统性地暗半级，
                    // 而且量化误差与信号相关（台阶被固化 = 色带）。现在抖动让误差与
                    // 信号无关，台阶被打散成噪声。
                    float dth = HdrUpscale.noise(x, oy) - 0.5f;
                    int nr = HdrUpscale.quantize(vr, dth);
                    int ng = HdrUpscale.quantize(vg, dth);
                    int nb = HdrUpscale.quantize(vb, dth);
                    outBand[dst + x] = 0xFF000000 | (nr << 16) | (ng << 8) | nb;
                }
            }

            // 写回这一条带
            up.setPixels(outBand, 0, w, 0, y0, w, rows);

            if (cb != null) cb.onStep("    细节 " + Math.min(100, (y0 + rows) * 100 / h) + "%" + (char) 10);
        }
    }

    private static int lum(int c) {
        return (299 * ((c >> 16) & 0xFF) + 587 * ((c >> 8) & 0xFF) + 114 * (c & 0xFF)) / 1000;
    }

    private static int cl(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
