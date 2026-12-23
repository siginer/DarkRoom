package com.fish.lumixhdr;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.util.Log;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * 设备端高密度人脸关键点：MediaPipe face_landmarks_detector (478 点) 转 ONNX，跑在 Lab 自带的
 * ONNX Runtime 上（与 YuNet 同一套反射调用；只加 assets 数据，不加 native / AAR / Manifest）。
 *
 * 模型来源与许可：MediaPipe Face Landmarker 的 face_landmarks_detector.tflite（Apache-2.0）
 *   用 tflite2onnx 0.4.1 转 ONNX（opset 11，float32），PC 上与 TFLite 逐值对齐（maxdiff 4.6e-3 / 值域 ±4000，
 *   即相对误差 <1e-6），并与 MediaPipe FaceLandmarker 的 478 点比对：中位误差 0.76% 脸宽。
 *
 * 输入：1x3x256x256，RGB，像素 /255（模型元数据 scale=255），由 YuNet 的脸框+眼线角裁剪出旋转正方形：
 *   side = 1.10 × max(boxW, boxH)，中心 = 脸框中心，旋转 = 眼线角（与 PC kp_pc.crop_square 同一套矩阵）。
 * 输出：Identity[1,1434,1,1] = 478×3 个关键点（x,y,z，单位 = 256 像素空间）；
 *       Identity_1 = 人脸存在性分数（真人脸 20~24，非人脸 -14；阈值 >0）。
 * 478 点索引与 MediaPipe FaceMesh 一致（下颌线 132/58/172/136/150/149/176/148/152/377/400/378/379/365/397/288/361，
 * 颧骨 234/454，眼轮廓 33..133 / 362..263，虹膜中心 468/473）。
 */
public final class FaceLand {

    /** 模型在 APK assets 里的路径 */
    public static final String ASSET = "fish/face_landmarks.onnx";
    /** 网络输入边长（静态 256x256） */
    private static final int SIZE = 256;
    /** 裁剪边长 = CROP_K × max(脸框宽,高)（PC 5 张人像标定，绝对误差最小的 1.10） */
    private static final float CROP_K = 1.10f;
    /** 人脸存在性阈值（真人脸 20+，非人脸为负） */
    private static final float PRESENCE_MIN = 0f;
    /** 478 点 × 3 */
    private static final int OUT_FLOATS = 478 * 3;

    /** 检测结果（pts = 478×2 位图坐标；由调用方自己判断是否可信） */
    public static final class Res {
        public float[] pts = null;
        public float presence;
        public long ms;
        public float side, cx, cy, angle;
    }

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
    private static boolean dumped;

    private FaceLand() { }

    /** ONNX Runtime 是否可用（给日志用） */
    public static String status() {
        if (!initTried) return "未初始化";
        if (session == null) return "不可用：" + initErr;
        return "OK（FaceLand 478 · 初始化 " + initMs + "ms）";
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
                if (model == null || model.length < 1024) throw new IllegalStateException("assets/" + ASSET + " 读不到");
                session = cEnv.getMethod("createSession", byte[].class, cOpts).invoke(env, model, opts);
                mCreateTensor = cTensor.getMethod("createTensor", cEnv, FloatBuffer.class, long[].class);
                mRun = cSess.getMethod("run", Map.class);
                mResultGet = cResult.getMethod("get", String.class);
                mOptGet = Class.forName("java.util.Optional").getMethod("get");
                mGetFloatBuffer = cTensor.getMethod("getFloatBuffer");
                mClose = cResult.getMethod("close");
                initMs = System.currentTimeMillis() - t0;
                Log.d("LumixFaceLand", "ONNX Runtime + FaceLand 478 点模型就绪：" + initMs + "ms（"
                        + ASSET + " " + (model.length / 1024) + "KB）");
                return true;
            } catch (Throwable t) {
                Throwable cause = t;
                if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) cause = t.getCause();
                initErr = cause.getClass().getSimpleName() + ": " + cause.getMessage();
                session = null;
                initMs = System.currentTimeMillis() - t0;
                Log.d("LumixFaceLand", "ONNX 初始化失败（" + initMs + "ms），将回落 YuNet 框+5点：" + initErr);
                try { t.printStackTrace(); } catch (Throwable ignored) { }
                return false;
            }
        }
    }

    /**
     * 对 YuNet 检出的人脸跑 478 点。
     * @return null = 不可用/失败；presence<=0 时返回非 null 但 pts==null（模型判非人脸）
     */
    public static Res detect(Context ctx, Bitmap bmp, YuNet.Det det) {
        if (ctx == null || bmp == null || det == null || det.w < 8 || det.h < 8) return null;
        if (!ensure(ctx)) return null;
        Res out = new Res();
        // 裁剪几何：脸框中心 + 眼线角（与 PC 完全一致）
        out.cx = det.x + det.w * 0.5f;
        out.cy = det.y + det.h * 0.5f;
        out.side = CROP_K * Math.max(det.w, det.h);
        float ex = det.kps[2] - det.kps[0], ey = det.kps[3] - det.kps[1];
        out.angle = (float) Math.toDegrees(Math.atan2(ey, ex));
        if (out.side < 24f) return null;

        Bitmap crop = null;
        Object tensor = null, result = null;
        long t0 = System.currentTimeMillis();
        String stage = "裁剪";
        try {
            // ---- 1) 旋转正方形裁剪 -> 256x256（Matrix 与 OpenCV getRotationMatrix2D 正角=逆时针 对齐）----
            final float s = SIZE / out.side;
            final double rr = Math.toRadians(out.angle);
            final float co = (float) Math.cos(rr), si = (float) Math.sin(rr);
            Matrix m = new Matrix();
            m.setValues(new float[]{
                    s * co, s * si, 128f - s * (co * out.cx + si * out.cy),
                    -s * si, s * co, 128f - s * (-si * out.cx + co * out.cy),
                    0f, 0f, 1f});
            crop = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(crop);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            cv.drawBitmap(bmp, m, paint);

            // ---- 2) ARGB -> RGB float [1,3,256,256]，/255（与 PC 预处理逐值对齐）----
            stage = "取像素";
            int[] px = new int[SIZE * SIZE];
            crop.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE);
            final int n = SIZE * SIZE;
            ByteBuffer bb = ByteBuffer.allocateDirect(n * 3 * 4).order(ByteOrder.nativeOrder());
            FloatBuffer in = bb.asFloatBuffer();
            final float inv255 = 1f / 255f;
            for (int i = 0; i < n; i++) {
                int c = px[i];
                in.put(i, ((c >> 16) & 0xFF) * inv255);          // R
                in.put(n + i, ((c >> 8) & 0xFF) * inv255);       // G
                in.put(2 * n + i, (c & 0xFF) * inv255);          // B
            }
            if (!dumped) {
                dumped = true;
                Log.d("LumixFaceLand", "预处理自检：输入 1x3x" + SIZE + "x" + SIZE
                        + " RGB/255（首像素 R=" + Math.round(px[0] >> 16 & 0xFF)
                        + " G=" + Math.round(px[0] >> 8 & 0xFF) + " B=" + Math.round(px[0] & 0xFF)
                        + "）· 裁剪 side=1.10×max(框宽,框高) 旋转=眼线角 · 输入名 input_12");
            }
            stage = "建输入张量";
            tensor = mCreateTensor.invoke(null, env, in, new long[]{1, 3, SIZE, SIZE});
            Map<String, Object> feed = new HashMap<String, Object>();
            feed.put("input_12", tensor);
            stage = "推理 run";
            result = mRun.invoke(session, feed);
            long t1 = System.currentTimeMillis();

            // ---- 3) 输出解码：Identity = 478×3（256 像素空间）----
            stage = "解码";
            float[] lm = output(result, "Identity", OUT_FLOATS);
            if (lm == null) throw new IllegalStateException("Identity 输出读不到");
            float[] pr = output(result, "Identity_1", 1);
            out.presence = (pr == null) ? 0f : pr[0];
            out.ms = t1 - t0;
            if (!(out.presence > PRESENCE_MIN)) {
                Log.d("LumixFaceLand", "关键点来源=ONNX478 但人脸存在性低（presence=" + fmt(out.presence)
                        + "），判为非人脸");
                // 返回非 null 但 pts==null：调用方据此区分「模型明确判非人脸」和「模型不可用」
                return out;
            }
            // ---- 4) 256 像素空间 -> 位图坐标（逆变换）----
            final float invS = out.side / SIZE;
            float[] pts = new float[478 * 2];
            final float ccx = out.cx, ccy = out.cy;
            for (int i = 0; i < 478; i++) {
                float u = lm[i * 3], v = lm[i * 3 + 1];
                float d = (u - 128f) * invS, e = (v - 128f) * invS;
                pts[i * 2] = ccx + co * d - si * e;
                pts[i * 2 + 1] = ccy + si * d + co * e;
            }
            out.pts = pts;
            Log.d("LumixFaceLand", "关键点来源=ONNX478 · 推理=" + out.ms + "ms · presence=" + fmt(out.presence)
                    + " · 裁剪 side=" + Math.round(out.side) + "px 角度=" + fmt(out.angle) + "° · 输出 478 点");
            return out;
        } catch (Throwable t) {
            Throwable cause = t;
            if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) cause = t.getCause();
            Log.d("LumixFaceLand", "478 点失败（阶段=" + stage + "）：" + cause.getClass().getSimpleName()
                    + ": " + cause.getMessage() + " → 回落 YuNet 框+5点");
            try { cause.printStackTrace(); } catch (Throwable ignored) { }
            return null;
        } finally {
            try { if (result != null) mClose.invoke(result); } catch (Throwable ignored) { }
            try { if (tensor != null) tensor.getClass().getMethod("close").invoke(tensor); } catch (Throwable ignored) { }
            try { if (crop != null && !crop.isRecycled()) crop.recycle(); } catch (Throwable ignored) { }
        }
    }

    // ---------------- 内部 ----------------

    private static float[] output(Object result, String name, int expect) {
        try {
            Object opt = mResultGet.invoke(result, name);
            if (opt == null) return null;
            Object val = mOptGet.invoke(opt);
            if (val == null) return null;
            FloatBuffer fb = (FloatBuffer) mGetFloatBuffer.invoke(val);
            if (fb == null) return null;
            float[] a = new float[expect];
            int have = Math.min(expect, fb.remaining());
            fb.get(a, 0, have);
            return a;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String fmt(float v) {
        return String.valueOf(Math.round(v * 100f) / 100f);
    }

    private static byte[] readAsset(Context ctx, String name) {
        InputStream in = null;
        try {
            AssetManager am = ctx.getAssets();
            in = am.open(name);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(262144);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }
}
