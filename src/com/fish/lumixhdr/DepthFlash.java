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
     * 跑一次深度估计。
     * @return 长度 outW*outH 的归一化逆深度（0=远 1=近）；失败返回 null
     */
    public static float[] depth(Context ctx, Bitmap bmp, int outW, int outH) {
        if (ctx == null || bmp == null || outW < 16 || outH < 16) return null;
        if (!ensure(ctx)) return null;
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

            // 强低通：只保留大尺度远近。
            // v33：原来半径 6×2 一次，700px 图上只相当于 0.86% —— 不足以压掉
            // 8bit 量化台阶，结果背景压暗会出现等高线状"阶梯"。改成 10×3。
            lowPass(raw, SIDE, SIDE, 10);
            lowPass(raw, SIDE, SIDE, 10);
            lowPass(raw, SIDE, SIDE, 10);

            return resize(raw, SIDE, SIDE, outW, outH);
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
