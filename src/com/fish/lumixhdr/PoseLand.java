package com.fish.lumixhdr;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * 设备端人体关键点：**RTMPose-s（mmpose simcc, 256x192）ONNX**，反射调用宿主 ONNX Runtime。
 *
 * 为什么最终是 RTMPose 而不是 BlazePose（实测结论，勿再改回）：
 *   · MediaPipe pose_landmarks_detector.tflite / pose_detector.tflite 用 tflite2onnx 0.4.1
 *     （最新版，也是 FaceLand 用的那版）**转不出来**：
 *        landmarks → IndexError（PAD 算子）
 *        detector  → NotImplementedError: Unsupported TFLite OP: 124 DENSIFY
 *   · 本工程架构是「只加 assets 数据 + 反射宿主 ORT」，不引入 AAR / native；
 *     而 RTMPose 有官方 ONNX 导出，走同一条反射路径即可，**零新增依赖**。
 *   · 实测（5 张照片、与 BlazePose Full 对关节中位偏差）6.3% sw，与 BlazePose Lite 的 5.4% 同量级，
 *     三者肩/髋/腰线落点全部正确；RTMPose 单姿态模型推理 9.3ms（PC，256x192）。
 *
 * 模型 I/O：input [1,3,256,192] float32 **BGR**，(v-mean)/std；
 *          simcc_x [1,17,384] / simcc_y [1,17,512] → 由 {@link RtmPoseDecode} 解码。
 *
 * 用法：
 * <pre>
 *   float[] roi = PoseLand.roiFromMask(segProb, w, h, 0.35f, 1.25f);   // 复用已有 selfie_seg
 *   RtmPoseDecode.Pose pp = PoseLand.detect(ctx, bitmap, roi[0], roi[1], roi[2], roi[3]);
 *   if (pp != null) {
 *       BodyShape.Geom g = RtmPoseDecode.toGeom(pp, workW / (float) bitmap.getWidth());
 *       BodyShape.Field f = BodyShape.build(workW, workH, g, params);
 *       if (f != null) SlimWarp.apply(bitmap, f, workW, workH);      // 复用现有落地管线
 *   }
 * </pre>
 */
public final class PoseLand {

    /** assets 里的模型路径（与 fish/face_landmarks.onnx 并列） */
    public static final String ASSET = "fish/rtmpose_s.onnx";
    private static final int IN_W = RtmPoseDecode.IN_W;   // 192
    private static final int IN_H = RtmPoseDecode.IN_H;   // 256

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

    private PoseLand() { }

    public static String status() {
        if (!initTried) return "未初始化";
        if (session == null) return "不可用：" + initErr;
        return "OK（RTMPose-s 17点 · 初始化 " + initMs + "ms）";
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
                byte[] model = readAsset(ctx, ASSET);
                if (model == null || model.length < 1024) {
                    throw new IllegalStateException("assets/" + ASSET + " 读不到");
                }
                session = cEnv.getMethod("createSession", byte[].class, cOpts).invoke(env, model, opts);
                mCreateTensor = cTensor.getMethod("createTensor", cEnv, FloatBuffer.class, long[].class);
                mRun = cSess.getMethod("run", Map.class);
                mResultGet = cResult.getMethod("get", String.class);
                mOptGet = Class.forName("java.util.Optional").getMethod("get");
                mGetFloatBuffer = cTensor.getMethod("getFloatBuffer");
                mClose = cResult.getMethod("close");
                initMs = System.currentTimeMillis() - t0;
                Log.d("LumixPoseLand", "PoseLand(RTMPose-s) 就绪：" + initMs + "ms，" + ASSET
                        + " " + (model.length / 1024) + "KB");
                return true;
            } catch (Throwable t) {
                Throwable cause = t;
                if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) {
                    cause = t.getCause();
                }
                initErr = cause.getClass().getSimpleName() + ": " + cause.getMessage();
                session = null;
                initMs = System.currentTimeMillis() - t0;
                Log.d("LumixPoseLand", "PoseLand 初始化失败（" + initMs + "ms），形体塑形将跳过：" + initErr);
                try { t.printStackTrace(); } catch (Throwable ignored) { }
                return false;
            }
        }
    }

    /**
     * 在给定 ROI 上跑 RTMPose。
     *
     * @param roiX,roiY,roiW,roiH 由 {@link #roiFromMask} 或 RtmPoseDecode.roiFromBBox 得到
     * @return null = 不可用/失败（调用方跳过身体塑形，脸部照常）
     */
    public static RtmPoseDecode.Pose detect(Context ctx, Bitmap bmp,
                                            float roiX, float roiY, float roiW, float roiH) {
        if (ctx == null || bmp == null || roiW < 32f || roiH < 32f) return null;
        if (!ensure(ctx)) return null;
        final int imgW = bmp.getWidth(), imgH = bmp.getHeight();

        Bitmap crop = null;
        Object tIn = null, tX = null, tY = null, result = null;
        long t0 = System.currentTimeMillis();
        try {
            // ---- 1) ROI → 192x256 ----
            float s = IN_W / roiW;
            Matrix m = new Matrix();
            m.setValues(new float[]{
                    s, 0f, -s * roiX,
                    0f, s, -s * roiY,
                    0f, 0f, 1f});
            crop = Bitmap.createBitmap(IN_W, IN_H, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(crop);
            cv.drawBitmap(bmp, m, new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG));

            // ---- 2) ARGB → BGR 三平面 float32 [1,3,256,192]，(v-mean)/std ----
            int[] px = new int[IN_W * IN_H];
            crop.getPixels(px, 0, IN_W, 0, 0, IN_W, IN_H);
            final int plane = IN_W * IN_H;
            float[] in = new float[3 * plane];
            final float[] mean = RtmPoseDecode.MEAN, std = RtmPoseDecode.STD;
            for (int i = 0; i < px.length; i++) {
                int c = px[i];
                in[i]              = (((c) & 0xFF) - mean[0]) / std[0];          // B
                in[plane + i]      = (((c >> 8) & 0xFF) - mean[1]) / std[1];     // G
                in[2 * plane + i]  = (((c >> 16) & 0xFF) - mean[2]) / std[2];    // R
            }
            tIn = mCreateTensor.invoke(null, env, FloatBuffer.wrap(in), new long[]{1, 3, IN_H, IN_W});

            // ---- 3) 推理 ----
            Map<String, Object> feeds = new HashMap<>();
            feeds.put("input", tIn);
            result = mRun.invoke(session, feeds);

            // ---- 4) 取 simcc_x / simcc_y ----
            float[] sx = readFloats(result, "simcc_x");
            float[] sy = readFloats(result, "simcc_y");
            if (sx == null || sy == null) throw new IllegalStateException("拿不到 simcc 输出");

            RtmPoseDecode.Pose pose = RtmPoseDecode.decode(sx, sy, roiX, roiY, roiW, roiH, imgW, imgH);
            Log.d("LumixPoseLand", "PoseLand " + (System.currentTimeMillis() - t0) + "ms, sx="
                    + sx.length + ", sy=" + sy.length
                    + ", 髋=(" + (pose == null ? "-" : String.format("%.0f/%.0f", pose.x[11], pose.x[12])) + ")");
            return pose;
        } catch (Throwable t) {
            Throwable cause = t;
            if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) {
                cause = t.getCause();
            }
            Log.d("LumixPoseLand", "PoseLand 推理失败（" + (System.currentTimeMillis() - t0) + "ms）："
                    + cause.getClass().getSimpleName() + ": " + cause.getMessage());
            return null;
        } finally {
            if (result != null) { try { mClose.invoke(result); } catch (Throwable ignored) { } }
            if (tIn != null) { try { tIn.getClass().getMethod("close").invoke(tIn); } catch (Throwable ignored) { } }
            if (crop != null) crop.recycle();
        }
    }

    private static float[] readFloats(Object result, String name) throws Exception {
        Object opt = mResultGet.invoke(result, name);
        Object tensor = mOptGet.invoke(opt);
        FloatBuffer fb = (FloatBuffer) mGetFloatBuffer.invoke(tensor);
        float[] arr = new float[fb.remaining()];
        fb.get(arr);
        return arr;
    }

    /** 由 selfie_seg 概率图算人物 bbox，再按 RTMPose 的 192:256 比例扩成 ROI */
    public static float[] roiFromMask(float[] prob, int w, int h, float thr, float padK) {
        if (prob == null || w < 8 || h < 8) return null;
        int x0 = w, x1 = -1, y0 = h, y1 = -1;
        int step = Math.max(1, Math.min(w, h) / 256);
        for (int y = 0; y < h; y += step) {
            int row = y * w;
            for (int x = 0; x < w; x += step) {
                if (prob[row + x] > thr) {
                    if (x < x0) x0 = x;
                    if (x > x1) x1 = x;
                    if (y < y0) y0 = y;
                    if (y > y1) y1 = y;
                }
            }
        }
        if (x1 <= x0 || y1 <= y0) return null;
        return RtmPoseDecode.roiFromBBox(x0, y0, x1, y1, w, h, padK);
    }

    private static byte[] readAsset(Context ctx, String path) {
        try {
            AssetManager am = ctx.getAssets();
            InputStream is = am.open(path);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            is.close();
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }
}
