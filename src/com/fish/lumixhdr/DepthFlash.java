package com.fish.lumixhdr;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * 深度驱动的闪光模拟（移植自美颜算法模拟器的 GLSL 实现）。
 *
 * 网页版那套的核心：闪光灯≈点光源，光强 ∝ 1/距离²。用 Depth Anything V2 从照片估出
 * 逐像素深度，按 r = 深度/人物距离 做**连续**衰减 —— 近处自然亮、远处自然暗，
 * 没有人物/背景分割硬边，也不会出现"头顶变透明/衣服被染色"。
 *
 * 与旧 FlashLook 的区别：旧版是按脸宽算 exp 形径向距离，**没有任何深度信息**；
 * 这里是真的逐像素深度。
 *
 * 模型：Depth Anything V2 Small（quant），ONNX，26 MB，输入 [1,3,H,W] ImageNet 归一化，
 * 输出 predicted_depth [1,H,W]（逆深度，值越大越近）。
 *
 * 关键修正（网页版踩过的坑，这里照搬）：
 *   · 深度图必须大幅低通 —— Depth Anything 对细碎纹理（树冠/叶缝）估出来的高频是噪声，
 *     直接乘进增益会变成"假光照细线"，照片上就是贯穿的竖直条纹。
 *   · 梯度守卫：深度梯度大的地方（人物/背景交界）把压暗拉回 1.0，避免劈出白描边。
 */
public final class DepthFlash {

    public static final String ASSET = "fish/depth_da2.onnx";
    /** 网络输入边长。
     *  模型训练尺寸是 518，但用户明确"不嫌卡、要更高分辨率" —— 提到 700 后
     *  深度图的高频细节更多（细枝、栏杆、边缘），闪光衰减的轮廓更贴合实际物体。
     *  代价：单次推理从 ~1.5s 涨到 ~4-8s（只在换图时跑一次，有缓存）。 */
    private static final int SIDE = 700;

    private static final Object LOCK = new Object();
    private static Object env;
    private static Object session;
    private static java.lang.reflect.Method mCreateTensor;
    private static java.lang.reflect.Method mRun;
    private static java.lang.reflect.Method mResultGet;
    private static java.lang.reflect.Method mOptGet;
    private static java.lang.reflect.Method mGetFloatBuffer;
    private static java.lang.reflect.Method mClose;
    private static boolean initTried;
    private static String initErr = "";
    private static long initMs;

    /** sRGB → 线性 的 256 项查表 */
    private static final float[] S2L = new float[256];
    static {
        for (int i = 0; i < 256; i++) {
            float c = i / 255f;
            S2L[i] = (c <= 0.04045f) ? (c / 12.92f)
                    : (float) Math.pow((c + 0.055f) / 1.055f, 2.4);
        }
    }

    private DepthFlash() { }

    public static String status() {
        if (!initTried) return "未初始化";
        if (session == null) return "不可用：" + initErr;
        return "OK（DepthFlash · 初始化 " + initMs + "ms）";
    }

    public static boolean ensure(Context ctx) {
        synchronized (LOCK) {
            if (session != null) return true;
            if (initTried) return false;
            initTried = true;
            long t0 = System.currentTimeMillis();
            try {
                Class<?> cEnv = Class.forName("ai.onnxruntime.OrtEnvironment");
                Class<?> cOpts = Class.forName("ai.onnxruntime.OrtSession$SessionOptions");
                Class<?> cSess = Class.forName("ai.onnxruntime.OrtSession");
                Class<?> cTensor = Class.forName("ai.onnxruntime.OnnxTensor");
                Class<?> cResult = Class.forName("ai.onnxruntime.OrtSession$Result");

                env = cEnv.getMethod("getEnvironment").invoke(null);
                Object opts = cOpts.getConstructor().newInstance();
                try { cOpts.getMethod("setIntraOpNumThreads", int.class).invoke(opts, 2); } catch (Throwable ignored) { }
                try {
                    Class<?> cLevel = Class.forName("ai.onnxruntime.OrtLoggingLevel");
                    Object lvl = null;
                    for (Object o : cLevel.getEnumConstants()) {
                        if ("ORT_LOGGING_LEVEL_ERROR".equals(String.valueOf(o))) { lvl = o; break; }
                    }
                    if (lvl != null) cOpts.getMethod("setSessionLogLevel", cLevel).invoke(opts, lvl);
                } catch (Throwable ignored) { }

                byte[] model = readAsset(ctx, ASSET);
                if (model == null || model.length < 65536) throw new IllegalStateException("assets/" + ASSET + " 读不到");
                session = cEnv.getMethod("createSession", byte[].class, cOpts).invoke(env, model, opts);
                mCreateTensor = cTensor.getMethod("createTensor", cEnv, FloatBuffer.class, long[].class);
                mRun = cSess.getMethod("run", Map.class);
                mResultGet = cResult.getMethod("get", String.class);
                mOptGet = Class.forName("java.util.Optional").getMethod("get");
                mGetFloatBuffer = cTensor.getMethod("getFloatBuffer");
                mClose = cResult.getMethod("close");
                initMs = System.currentTimeMillis() - t0;
                Log.d("LumixDepthFlash", "深度模型就绪：" + initMs + "ms（" + ASSET + " "
                        + (model.length / 1024 / 1024) + "MB）");
                return true;
            } catch (Throwable t) {
                Throwable cause = t;
                if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) cause = t.getCause();
                initErr = cause.getClass().getSimpleName() + ": " + cause.getMessage();
                session = null;
                initMs = System.currentTimeMillis() - t0;
                Log.d("LumixDepthFlash", "深度模型初始化失败：" + initErr);
                return false;
            }
        }
    }

    /**
     * 跑一次深度估计（增益场用）。
     *
     * <p>输出与历史版本逐字节一致：推理 → 2%~98% 百分位归一化 → 3 次半径 10 盒式低通 → resize，
     * 运算顺序与取值一步未改（后处理抽到 {@link #gainBranch}，逻辑逐行照搬）。
     * 法线要用的那份轻度低通深度见 {@link #depthForNormals}；两份一次取齐见 {@link #depthPair}。
     *
     * @return 长度 outW*outH 的归一化逆深度（0=远 1=近）；失败返回 null
     */
    public static float[] depth(Context ctx, Bitmap bmp, int outW, int outH) {
        if (ctx == null || bmp == null || outW < 16 || outH < 16) return null;
        if (!ensure(ctx)) return null;
        // 这里【每次都重新推理】，不读缓存 —— 保证返回值与改动前完全一致。
        // 推理出的归一化结果会写进缓存，供随后同一张图的 depthForNormals/depthPair 复用，不重复跑模型。
        float[] raw = inferNormalized(ctx, bmp);
        if (raw == null) return null;
        rememberRaw(bmp, raw);
        return gainBranch(raw, outW, outH);
    }

    /**
     * 跑一次深度估计（法线用）：同一模型、同一 SIDE=700、同一 2%~98% 百分位归一化，
     * 但【不做】3 次半径 10 的盒式强低通，改为轻度低通 + 边缘保持（双边），再 resize。
     * 参数取值理由见 {@link #normalBranch}。
     *
     * <p>单独调用也不会重复推理：最近一次推理若用的就是这张 Bitmap（实例 + 尺寸 + generationId 都一致），
     * 直接复用其归一化结果、只补跑后处理；否则才推理一次并刷新缓存。
     *
     * @return 长度 outW*outH 的归一化逆深度（0=远 1=近）；失败返回 null
     */
    public static float[] depthForNormals(Context ctx, Bitmap bmp, int outW, int outH) {
        if (ctx == null || bmp == null || outW < 16 || outH < 16) return null;
        float[] raw = rawFor(ctx, bmp);
        if (raw == null) return null;
        return normalBranch(raw, outW, outH);
    }

    /**
     * 一次推理同时拿到两份深度，供「3D 光影重绘」接线用（调用方不必跑两次模型）。
     *
     * @return {@link DepthPair}；失败返回 null
     */
    public static DepthPair depthPair(Context ctx, Bitmap bmp, int outW, int outH) {
        if (ctx == null || bmp == null || outW < 16 || outH < 16) return null;
        float[] raw = rawFor(ctx, bmp);
        if (raw == null) return null;
        return new DepthPair(gainBranch(raw, outW, outH), normalBranch(raw, outW, outH));
    }

    /** 一次推理得到的两份深度（长度都是 outW*outH）。 */
    public static final class DepthPair {
        /** 增益场用：强低通版本，与 {@link #depth} 的返回值逐字节一致 */
        public final float[] gain;
        /** 法线用：轻度低通 + 边缘保持版本 */
        public final float[] normal;

        DepthPair(float[] gain, float[] normal) {
            this.gain = gain;
            this.normal = normal;
        }
    }

    /** 取归一化原始深度：命中缓存则复用（不重复推理），否则推理一次并写缓存。失败返回 null。 */
    private static float[] rawFor(Context ctx, Bitmap bmp) {
        float[] raw = cachedRaw(bmp);
        if (raw != null) return raw;
        if (!ensure(ctx)) return null;
        raw = inferNormalized(ctx, bmp);
        if (raw != null) rememberRaw(bmp, raw);
        return raw;
    }

    // ---------- 最近一次推理结果的缓存（700x700 float，约 2MB；Bitmap 只持弱引用，不妨碍回收） ----------
    private static final Object CACHE_LOCK = new Object();
    private static java.lang.ref.WeakReference<Bitmap> cacheBmp;
    private static int cacheGen = -1;
    private static int cacheW, cacheH;
    private static float[] cacheRaw;

    private static void rememberRaw(Bitmap bmp, float[] raw) {
        synchronized (CACHE_LOCK) {
            cacheBmp = new java.lang.ref.WeakReference<Bitmap>(bmp);
            cacheGen = genOf(bmp);
            cacheW = bmp.getWidth();
            cacheH = bmp.getHeight();
            cacheRaw = raw;
        }
    }

    /** 缓存里的数组是只读共享的（两条后处理分支都先 clone 再原地改），调用方不得写。 */
    private static float[] cachedRaw(Bitmap bmp) {
        synchronized (CACHE_LOCK) {
            if (cacheRaw == null || cacheBmp == null) return null;
            Bitmap b = cacheBmp.get();
            if (b == null || b != bmp) return null;
            if (bmp.getWidth() != cacheW || bmp.getHeight() != cacheH) return null;
            if (genOf(bmp) != cacheGen) return null; // 像素被改过（画布/滤镜），必须重推
            return cacheRaw;
        }
    }

    /** 丢弃缓存的推理结果（换图/释放大图时调用，避免白占 2MB）。 */
    public static void clearCache() {
        synchronized (CACHE_LOCK) {
            cacheBmp = null;
            cacheGen = -1;
            cacheW = 0;
            cacheH = 0;
            cacheRaw = null;
        }
    }

    private static int genOf(Bitmap bmp) {
        try { return bmp.getGenerationId(); } catch (Throwable t) { return -1; }
    }

    /**
     * 推理 + 2%~98% 百分位归一化，得到 SIDE*SIDE 的归一化逆深度（0 远 1 近）。
     * 一次推理的结果给两条后处理分支共用；失败返回 null。
     */
    private static float[] inferNormalized(Context ctx, Bitmap bmp) {
        Object tensor = null, result = null;
        try {
            Bitmap small = Bitmap.createScaledBitmap(bmp, SIDE, SIDE, true);
            int[] px = new int[SIDE * SIDE];
            small.getPixels(px, 0, SIDE, 0, 0, SIDE, SIDE);
            if (small != bmp) { try { small.recycle(); } catch (Throwable ignored) { } }

            final int n = SIDE * SIDE;
            final float[] mean = {0.485f, 0.456f, 0.406f};
            final float[] std = {0.229f, 0.224f, 0.225f};
            ByteBuffer bb = ByteBuffer.allocateDirect(n * 3 * 4).order(ByteOrder.nativeOrder());
            FloatBuffer in = bb.asFloatBuffer();
            float[] buf = new float[n * 3];
            for (int i = 0; i < n; i++) {
                int c = px[i];
                buf[i] = (((c >> 16) & 0xFF) / 255f - mean[0]) / std[0];
                buf[n + i] = (((c >> 8) & 0xFF) / 255f - mean[1]) / std[1];
                buf[2 * n + i] = ((c & 0xFF) / 255f - mean[2]) / std[2];
            }
            in.put(buf);
            in.rewind();

            tensor = mCreateTensor.invoke(null, env, in, new long[]{1, 3, SIDE, SIDE});
            Map<String, Object> feed = new HashMap<String, Object>();
            feed.put("pixel_values", tensor);
            result = mRun.invoke(session, feed);
            Object opt = mResultGet.invoke(result, "predicted_depth");
            Object outTensor = mOptGet.invoke(opt);
            FloatBuffer fb = (FloatBuffer) mGetFloatBuffer.invoke(outTensor);
            float[] raw = new float[n];
            fb.get(raw);

            // 百分位归一化（2%~98%），和网页版一致
            float[] sorted = raw.clone();
            java.util.Arrays.sort(sorted);
            float lo = sorted[(int) (n * 0.02f)];
            float hi = sorted[(int) (n * 0.98f)];
            float span = Math.max(1e-6f, hi - lo);
            for (int i = 0; i < n; i++) raw[i] = Math.max(0f, Math.min(1f, (raw[i] - lo) / span));

            return raw;
        } catch (Throwable t) {
            Throwable cause = t;
            if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) cause = t.getCause();
            Log.d("LumixDepthFlash", "深度推理失败：" + cause);
            return null;
        } finally {
            try { if (result != null) mClose.invoke(result); } catch (Throwable ignored) { }
            try { if (tensor != null) tensor.getClass().getMethod("close").invoke(tensor); } catch (Throwable ignored) { }
        }
    }

    // ---------- 两条后处理分支（共用同一份归一化原始深度） ----------

    /**
     * 增益场分支：3 次半径 10 盒式低通 + resize。逻辑与历史版本逐行一致，
     * {@link #depth} 的返回值全靠它保持不变 —— 改这里等于改历史调参结果，不要动。
     *
     * <p>输入先 clone 再原地低通：这样同一份 raw 能同时喂给法线分支，两边互不污染。
     * clone 不改变任何数值，输出与"直接对 raw 原地低通"逐位相同。
     */
    private static float[] gainBranch(float[] raw, int outW, int outH) {
        float[] a = raw.clone();
        // 强低通：只保留大尺度远近。
        // v33：原来半径 6×2 一次，700px 图上只相当于 0.86% —— 不足以压掉
        // 8bit 量化台阶，结果背景压暗会出现等高线状"阶梯"。改成 10×3。
        lowPass(a, SIDE, SIDE, 10);
        lowPass(a, SIDE, SIDE, 10);
        lowPass(a, SIDE, SIDE, 10);
        return resize(a, SIDE, SIDE, outW, outH);
    }

    /**
     * 法线分支：轻度低通 + 边缘保持（双边）+ resize，供求法线（n = normalize(-∂z/∂x·k, -∂z/∂y·k, 1)）用。
     *
     * <p>为什么不能复用增益场那份：3 次半径 10 的盒式低通等效 σ≈10.5px、支撑约 ±30px
     * （占 700px 的 4.3%），人物/背景的深度台阶会被摊成 ±30px 的缓坡。求梯度时缓坡两端
     * 梯度反号，法线在人物轮廓处翻转 —— 这正是"细节被抹平、轮廓处法线翻转"的来源。
     *
     * <p>参数取值理由（都在 SIDE=700 的归一化逆深度上，0 远 1 近）：
     * <ul>
     *   <li>轻度低通 = 盒式半径 2（5×5）一次：8bit 量化台阶是 1/255≈0.0039，5×5 平均把单像素
     *       台阶摊成约 1/25 的斜坡，2~3px 差分跨度上的台阶噪声降到 ~0.0006 量级，足以压掉
     *       "假光照条纹"；而 5px 只占 700px 的 0.7%，≥10px 的结构（发丝束、栏杆、五官起伏）基本保留。</li>
     *   <li>双边半径 3（7×7）、σs=2.0：窗口边缘的空间权重仍有 exp(-9/8)≈0.32，窗口内权重连续、
     *       无截断振铃；7px 覆盖约 1% 宽度，能抹平树冠/叶缝那类 2~4px 的碎纹理高频（DA2 在
     *       这类纹理上估出的高频是噪声，见类注释），又不会把轮廓抹宽。</li>
     *   <li>范围核 σr=0.06（有理式 1/(1+(Δ/σr)²)，省掉 exp）：平坦区残余噪声 <0.01，σr 是它的
     *       6 倍以上 → 平坦区被充分平均；人物/背景的归一化落差通常 ≥0.15（现有 buildGain 的
     *       梯度守卫把单像素 Δ≥0.2 视作硬边），Δ=0.15 时权重只剩 1/(1+6.25)≈0.14、Δ=0.3 时
     *       ≈0.04 —— 跨轮廓几乎不混色，台阶不被摊平。σr 再小平坦区压不住（法线细碎抖动），
     *       再大就退化成普通低通、轮廓重新被抹。</li>
     * </ul>
     * <p>代价：700×700×49≈2.4e7 次加权，纯 Java 约 0.1~0.3s，只在换图时跑一次。
     * <p>注意：边缘保持后轮廓处的深度梯度仍然很大且集中在 1~2px 内，法线在那里会陡变，
     * 合成端仍需保留梯度守卫（方案 §4.3），否则会劈出白描边。
     */
    private static float[] normalBranch(float[] raw, int outW, int outH) {
        float[] a = raw.clone();
        lowPass(a, SIDE, SIDE, 2);
        float[] b = bilateral(a, SIDE, SIDE, 3, 2.0f, 0.06f);
        return resize(b, SIDE, SIDE, outW, outH);
    }

    /**
     * 双边滤波（范围核用有理式 1/(1+(Δ/σr)²)，等价于高斯范围核的廉价近似，省掉 2.4e7 次 exp）。
     * 越界按"夹取到边缘"处理（等价于边缘复制），与 lowPass 的截断窗口口径一致，不引入黑边。
     * 中心点权重恒为 1，wsum 不会为 0。
     */
    private static float[] bilateral(float[] src, int w, int h, int radius, float sigmaS, float sigmaR) {
        final int side = 2 * radius + 1;
        // 空间权重只和偏移有关，先算成表
        float[] ws = new float[side * side];
        final float inv2s2 = 1f / (2f * sigmaS * sigmaS);
        for (int dy = -radius; dy <= radius; dy++) {
            for (int dx = -radius; dx <= radius; dx++) {
                ws[(dy + radius) * side + (dx + radius)] =
                        (float) Math.exp(-(dx * dx + dy * dy) * inv2s2);
            }
        }
        final float invR2 = 1f / (sigmaR * sigmaR);
        float[] out = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                final float c = src[y * w + x];
                float sum = 0f, wsum = 0f;
                for (int dy = -radius; dy <= radius; dy++) {
                    int yy = y + dy;
                    if (yy < 0) yy = 0; else if (yy > h - 1) yy = h - 1;
                    final int row = yy * w;
                    final int wrow = (dy + radius) * side + radius;
                    for (int dx = -radius; dx <= radius; dx++) {
                        int xx = x + dx;
                        if (xx < 0) xx = 0; else if (xx > w - 1) xx = w - 1;
                        final float v = src[row + xx];
                        final float d = v - c;
                        final float wgt = ws[wrow + dx] / (1f + d * d * invR2);
                        sum += v * wgt;
                        wsum += wgt;
                    }
                }
                out[y * w + x] = sum / wsum;
            }
        }
        return out;
    }

    /**
     * 构建增益场（对应网页版闪光段）。
     *
     * @param depth 归一化逆深度（0 远 1 近）
     * @param p     闪光参数（顺序见 FlashLook.P_*）
     * @param dRef  人物深度参考（取脸部区域深度中位数）
     * @return 长度 w*h 的亮度增益
     */
    public static float[] buildGain(float[] depth, int w, int h, int[] p, float dRef) {
        if (depth == null || depth.length < w * h) return null;
        final int n = w * h;
        float[] g = new float[n];

        final float fill = clamp01(p[FlashLook.P_FILL] / 100f);
        final float darken = clamp01(p[FlashLook.P_DARKEN] / 100f);
        final float falloff = clamp01(p[FlashLook.P_FEXP] / 100f);
        final float feather = clamp01(p[FlashLook.P_FEATHER] / 100f);

        final float dRefSafe = Math.max(0.10f, dRef);
        final float lo = 0.06f + (0.40f - 0.06f) * clamp01((0.5f + falloff * 2.5f) / 3f);
        // v52：羽化带【往人物内侧】跨过去（用户反馈：原来落在人物外侧，边缘是亮人+暗底，
        // 看起来像打了一圈轮廓光/光环）。让压暗稍微侵占一点人物主体 ——
        // 头发是黑的、身体是立体的，压进去几乎看不出来，但轮廓处的亮度落差被摊平了。
        // 「边缘羽化」滑杆直接控制侵入深度：0 → 6%，100 → 28%（r 单位）。
        final float innerK = 0.06f + 0.22f * feather;
        final float hi = Math.max(lo + 0.30f, 1.0f + innerK);
        final float floorGain = 1f - darken * 0.94f;
        final float boost = 1f + fill * 0.58f;

        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int i = row + x;
                float r = depth[i] / dRefSafe;
                float t = smoothstep(lo, hi, r);
                float gg = floorGain + (1f - floorGain) * t;

                // 梯度守卫：交界处不压暗（避免白描边）
                int xm = x > 0 ? x - 1 : x, xp = x < w - 1 ? x + 1 : x;
                int ym = y > 0 ? y - 1 : y, yp = y < h - 1 ? y + 1 : y;
                float dx = depth[row + xp] - depth[row + xm];
                float dy = depth[yp * w + x] - depth[ym * w + x];
                float dg = Math.min(1f, (float) Math.sqrt(dx * dx + dy * dy) * 5f);
                gg = 1f + (gg - 1f) / (1f + dg * dg * 10f);

                // 边缘羽化：羽化越大，深度过渡越柔（交界处不劈硬边）
                if (feather > 0.01f) {
                    gg = 1f + (gg - 1f) / (1f + dg * dg * (1f - feather) * 24f);
                }
                gg *= boost;
                if (gg < 0.04f) gg = 0.04f;
                if (gg > 2.10f) gg = 2.10f;
                g[i] = gg;
            }
        }
        // v33：增益场再平滑一次 —— 直接对最终 g 做低通，是消除"阶梯"最有效的一步
        lowPass(g, w, h, 4);
        return g;
    }

    /**
     * 按条带应用增益（线性域做，带高光 knee，和网页版一致）。
     *
     * @param px   条带 ARGB（原地写）
     * @param y0   条带在全图中的起始行
     */
    public static void applyBand(int[] px, int w, int rows, int y0, float[] gain,
                                 float[] depth, int fullW, int fullH, int[] p) {
        if (px == null || gain == null) return;
        final float bgattenK = clamp01(p[FlashLook.P_BGATTEN] / 100f);
        float tempT = clamp(p[FlashLook.P_TEMP] / 50f, -1f, 1f);
        float vigK = clamp01(p[FlashLook.P_VIGNETTE] / 100f);
        final int n = w * rows;
        for (int i = 0; i < n; i++) {
            int x = i % w;
            int y = i / w;
            int gy = y0 + y;
            float g = gain[gy * fullW + x];

            int c = px[i];
            int r = (c >> 16) & 0xFF, gg = (c >> 8) & 0xFF, b = c & 0xFF;
            float lr = S2L[r] * g, lg = S2L[gg] * g, lb = S2L[b] * g;

            // 闪光灯色温（只在中近景生效）
            if (tempT != 0f) {
                float dref = Math.min(1f, g * 0.6f);
                if (tempT > 0) { lr *= 1f + 0.075f * tempT * dref; lb *= 1f - 0.075f * tempT * dref; }
                else { lr *= 1f + 0.075f * tempT * dref; lb *= 1f - 0.075f * tempT * dref; }
            }
            // 远处降对比降饱和（大气透视）—— 越远的像素去饱和越强、对比越平
            if (bgattenK > 0.001f && depth != null) {
                int di = gy * fullW + x;
                if (di >= 0 && di < depth.length) {
                    float far = 1f - depth[di];
                    float att = Math.min(0.55f, bgattenK * far * far * 1.10f);
                    if (att > 0.001f) {
                        // v34：只降饱和度，【不动对比度/亮度】。
                        // 原来还有一段 lr*(1-att*0.2)+0.16*att 的"降对比"，
                        // 那是把暗部往中灰抬（0 → 0.16）—— 远景暗部直接变灰，很难看。
                        // 大气透视本质上就是"远处褪色"，褪色 = 降饱和，不该提亮暗部。
                        float luma = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb;
                        lr += (luma - lr) * att * 0.75f;
                        lg += (luma - lg) * att * 0.75f;
                        lb += (luma - lb) * att * 0.75f;
                    }
                }
            }
            // 暗角
            if (vigK > 0f) {
                float vx = (x / (float) fullW - 0.5f) * 1.0f;
                float vy = (gy / (float) fullH - 0.5f) * (fullH / (float) fullW);
                float vv = Math.min(1f, (vx * vx + vy * vy) * 1.45f);
                float vf = 1f - 0.55f * vigK * vv;
                lr *= vf; lg *= vf; lb *= vf;
            }
            // 高光 knee（线性域柔化）
            lr = knee(lr); lg = knee(lg); lb = knee(lb);

            px[i] = 0xFF000000
                    | (lin2srgb(lr) << 16) | (lin2srgb(lg) << 8) | lin2srgb(lb);
        }
    }

    // ---------- 工具 ----------
    private static float knee(float v) {
        final float K = 0.78f;
        if (v <= K) return v;
        float k = v - K;
        return K + k / (1f + k * 2.5f);
    }

    /** 线性 → sRGB（8bit 输出） */
    private static int lin2srgb(float v) {
        if (v <= 0f) return 0;
        if (v >= 1f) return 255;
        float s = (v <= 0.0031308f) ? (v * 12.92f)
                : (1.055f * (float) Math.pow(v, 1.0 / 2.4) - 0.055f);
        int i = Math.round(s * 255f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    /** 3x3 可分离盒式低通（重复调用近似高斯） */
    private static void lowPass(float[] a, int w, int h, int radius) {
        float[] tmp = new float[a.length];
        // 横向
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float s = 0f; int cnt = 0;
                int x0 = Math.max(0, x - radius), x1 = Math.min(w - 1, x + radius);
                for (int k = x0; k <= x1; k++) { s += a[row + k]; cnt++; }
                tmp[row + x] = s / cnt;
            }
        }
        // 纵向
        for (int y = 0; y < h; y++) {
            int y0 = Math.max(0, y - radius), y1 = Math.min(h - 1, y + radius);
            for (int x = 0; x < w; x++) {
                float s = 0f; int cnt = 0;
                for (int k = y0; k <= y1; k++) { s += tmp[k * w + x]; cnt++; }
                a[y * w + x] = s / cnt;
            }
        }
    }

    private static float[] resize(float[] src, int sw, int sh, int dw, int dh) {
        float[] out = new float[dw * dh];
        final float fx = (float) (sw - 1) / Math.max(1, dw - 1);
        final float fy = (float) (sh - 1) / Math.max(1, dh - 1);
        for (int y = 0; y < dh; y++) {
            float sy = y * fy;
            int y0 = (int) sy; int y1 = Math.min(sh - 1, y0 + 1);
            float wy = sy - y0;
            int r0 = y0 * sw, r1 = y1 * sw, dst = y * dw;
            for (int x = 0; x < dw; x++) {
                float sx = x * fx;
                int x0 = (int) sx; int x1 = Math.min(sw - 1, x0 + 1);
                float wx = sx - x0;
                float a = src[r0 + x0] * (1 - wx) + src[r0 + x1] * wx;
                float b = src[r1 + x0] * (1 - wx) + src[r1 + x1] * wx;
                out[dst + x] = a * (1 - wy) + b * wy;
            }
        }
        return out;
    }

    private static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }
    private static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

    private static float smoothstep(float e0, float e1, float x) {
        float t = (x - e0) / (e1 - e0);
        if (t < 0f) t = 0f;
        if (t > 1f) t = 1f;
        return t * t * (3f - 2f * t);
    }

    private static byte[] readAsset(Context ctx, String name) {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(name);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int r;
            while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
            return bos.toByteArray();
        } catch (Throwable t) {
            Log.d("LumixDepthFlash", "readAsset " + name + " 失败：" + t);
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
        }
    }
}
