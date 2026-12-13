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
 * 人物分割（MediaPipe Selfie Segmentation，ONNX）。
 *
 * 用途：给 BodySlim 提供「人物轮廓」——身体塑形需要知道每一行人物的左右边界，
 * 光有 478 人脸点拿不到躯干宽度。这是 A 方案的核心模型。
 *
 * 模型来源与许可：MediaPipe Selfie Segmentation（Apache-2.0），
 *   ONNX 版来自 onnx-community/mediapipe_selfie_segmentation（已直接发布 ONNX，无需转换）。
 *
 * 输入：pixel_values [1,3,256,256]，RGB，像素 /255，CHW 布局
 * 输出：alphas [1,1,256,256]，人像概率 0~1
 *
 * 与 FaceLand 一样走反射调用 ONNX Runtime —— 编译期不需要 onnxruntime.jar，
 * 运行时用 Lab 自带的 libonnxruntime.so（只加 assets 数据，不改 native/AAR/Manifest）。
 */
public final class BodySeg {

    public static final String ASSET = "fish/selfie_seg.onnx";
    private static final int SIZE = 256;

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

    private BodySeg() { }

    public static String status() {
        if (!initTried) return "未初始化";
        if (session == null) return "不可用：" + initErr;
        return "OK（BodySeg · 初始化 " + initMs + "ms）";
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
                if (model == null || model.length < 4096) throw new IllegalStateException("assets/" + ASSET + " 读不到");
                session = cEnv.getMethod("createSession", byte[].class, cOpts).invoke(env, model, opts);
                mCreateTensor = cTensor.getMethod("createTensor", cEnv, FloatBuffer.class, long[].class);
                mRun = cSess.getMethod("run", Map.class);
                mResultGet = cResult.getMethod("get", String.class);
                mOptGet = Class.forName("java.util.Optional").getMethod("get");
                mGetFloatBuffer = cTensor.getMethod("getFloatBuffer");
                mClose = cResult.getMethod("close");
                initMs = System.currentTimeMillis() - t0;
                Log.d("LumixBodySeg", "分割模型就绪：" + initMs + "ms（" + ASSET + " " + (model.length / 1024) + "KB）");
                return true;
            } catch (Throwable t) {
                Throwable cause = t;
                if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) cause = t.getCause();
                initErr = cause.getClass().getSimpleName() + ": " + cause.getMessage();
                session = null;
                initMs = System.currentTimeMillis() - t0;
                Log.d("LumixBodySeg", "分割模型初始化失败：" + initErr);
                return false;
            }
        }
    }

    /**
     * 跑一次分割。
     *
     * @return 长度为 outW*outH 的人像概率（0~1，行优先）；失败返回 null
     */
    public static float[] mask(Context ctx, Bitmap bmp, int outW, int outH) {
        if (ctx == null || bmp == null || outW < 8 || outH < 8) return null;
        if (!ensure(ctx)) return null;
        Object tensor = null, result = null;
        try {
            // 1) 缩到 256x256（ARGB）
            Bitmap small = Bitmap.createScaledBitmap(bmp, SIZE, SIZE, true);
            int[] px = new int[SIZE * SIZE];
            small.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE);
            if (small != bmp) { try { small.recycle(); } catch (Throwable ignored) { } }

            // 2) ARGB -> RGB float CHW /255
            final int n = SIZE * SIZE;
            ByteBuffer bb = ByteBuffer.allocateDirect(n * 3 * 4).order(ByteOrder.nativeOrder());
            FloatBuffer in = bb.asFloatBuffer();
            float[] buf = new float[n * 3];
            for (int i = 0; i < n; i++) {
                int c = px[i];
                buf[i] = ((c >> 16) & 0xFF) / 255f;
                buf[n + i] = ((c >> 8) & 0xFF) / 255f;
                buf[2 * n + i] = (c & 0xFF) / 255f;
            }
            in.put(buf);
            in.rewind();

            tensor = mCreateTensor.invoke(null, env, in, new long[]{1, 3, SIZE, SIZE});
            Map<String, Object> feed = new HashMap<String, Object>();
            feed.put("pixel_values", tensor);
            result = mRun.invoke(session, feed);

            Object opt = mResultGet.invoke(result, "alphas");
            Object outTensor = mOptGet.invoke(opt);
            FloatBuffer fb = (FloatBuffer) mGetFloatBuffer.invoke(outTensor);
            float[] alpha = new float[n];
            fb.get(alpha);

            // 3) 双线性放大到目标尺寸
            return resizeMask(alpha, SIZE, SIZE, outW, outH);
        } catch (Throwable t) {
            Throwable cause = t;
            if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) cause = t.getCause();
            Log.d("LumixBodySeg", "分割推理失败：" + cause);
            return null;
        } finally {
            try { if (result != null) mClose.invoke(result); } catch (Throwable ignored) { }
            try { if (tensor != null) tensor.getClass().getMethod("close").invoke(tensor); } catch (Throwable ignored) { }
        }
    }

    /** 双线性缩放（不引入 android 依赖） */
    private static float[] resizeMask(float[] src, int sw, int sh, int dw, int dh) {
        float[] out = new float[dw * dh];
        final float fx = (float) (sw - 1) / Math.max(1, dw - 1);
        final float fy = (float) (sh - 1) / Math.max(1, dh - 1);
        for (int y = 0; y < dh; y++) {
            float sy = y * fy;
            int y0 = (int) sy; int y1 = Math.min(sh - 1, y0 + 1);
            float wy = sy - y0;
            int row0 = y0 * sw, row1 = y1 * sw;
            int dst = y * dw;
            for (int x = 0; x < dw; x++) {
                float sx = x * fx;
                int x0 = (int) sx; int x1 = Math.min(sw - 1, x0 + 1);
                float wx = sx - x0;
                float a = src[row0 + x0] * (1 - wx) + src[row0 + x1] * wx;
                float b = src[row1 + x0] * (1 - wx) + src[row1 + x1] * wx;
                out[dst + x] = a * (1 - wy) + b * wy;
            }
        }
        return out;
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
            Log.d("LumixBodySeg", "readAsset " + name + " 失败：" + t);
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
        }
    }
}
