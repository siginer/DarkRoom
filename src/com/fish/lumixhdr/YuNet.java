package com.fish.lumixhdr;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.util.Log;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 设备端人脸检测：用 Lab 自己 APK 里已有的 ONNX Runtime 跑 YuNet（232KB，MIT）。
 *
 * 为什么不用 android.media.FaceDetector：真机实测它对「戴眼镜 + 头部 3D 偏转」的真人照片
 * 直接返回 0 张脸，瘦脸被静默跳过。YuNet 在同一批人像上 PC 实测检出率 100%（score 0.79~0.92）。
 *
 * 约束：注入版只能替换 classes2.dex，不能加 native 库 / 不能改 Manifest / 不能引 AAR。
 *   · ONNX Runtime 的 Java 类在**原版 classes.dex** 里（ai.onnxruntime.*，未混淆），
 *     原生库 libonnxruntime.so / libonnxruntime4j_jni.so 原版 APK 已带 —— 直接用；
 *   · YuNet 模型作为 assets/fish/yunet.onnx 塞进重打包的 APK（只加数据文件，不加库、不改 Manifest）；
 *   · 全部走**反射**调用 ai.onnxruntime，编译期不依赖它（javac 只有 android.jar）。
 *
 * 预处理（PC 端与 OpenCV FaceDetectorYN 逐值对齐验证过）：
 *   整图缩放到 640x640（拉伸；模型是静态 640x640 输入），像素值保持 0~255（不除 255），通道顺序 B,G,R，
 *   输入名 "input"，形状 [1,3,320,320]。输出 12 个张量：
 *   cls_8/16/32、obj_8/16/32、bbox_8/16/32、kps_8/16/32。
 * 解码（也逐值对齐验证过）：
 *   score = sqrt(cls*obj)；cx=(col+bbox0)*stride，cy=(row+bbox1)*stride，
 *   w=exp(bbox2)*stride，h=exp(bbox3)*stride；关键点 x=(kps[2i]+col)*stride。
 */
public final class YuNet {

    /** 模型在 APK assets 里的路径 */
    public static final String ASSET = "fish/yunet.onnx";

    /** 网络输入边长（模型是静态 640x640 —— ORT 不接受其它尺寸；PC 端逐值对齐验证过） */
    private static final int SIZE = 640;
    private static final int[] STRIDES = {8, 16, 32};
    private static final String[] OUT_NAMES = {
            "cls_8", "cls_16", "cls_32",
            "obj_8", "obj_16", "obj_32",
            "bbox_8", "bbox_16", "bbox_32",
            "kps_8", "kps_16", "kps_32"};
    /** 分数阈值 / NMS IoU */
    private static final float SCORE_TH = 0.55f;
    private static final float NMS_IOU = 0.30f;

    /** 检测结果（坐标已换回调用方位图坐标） */
    public static final class Det {
        public float score;
        /** 人脸框（宽高） */
        public float x, y, w, h;
        /** 5 个关键点：左眼/右眼/鼻尖/右嘴角/左嘴角，各 2 个 float */
        public float[] kps = new float[10];
    }

    private static final Object LOCK = new Object();
    private static Object env;
    private static Object session;
    private static Method mCreateTensor;
    private static Method mRun;
    private static Method mResultGet;
    private static Method mOptGet;
    private static Method mGetFloatBuffer;
    private static Method mClose;
    private static boolean initTried;
    private static String initErr = "";
    private static long initMs;

    private YuNet() { }

    /** ONNX Runtime 是否可用的结局（给日志用） */
    public static String status() {
        if (!initTried) return "未初始化";
        if (session == null) return "不可用：" + initErr;
        return "OK（YuNet ONNX · 初始化 " + initMs + "ms）";
    }

    /**
     * 懒加载 ONNX Runtime + 模型（一次性）。失败不抛异常，返回 false 让调用方回落 FaceDetector。
     */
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
                // 关闭 ORT 自带日志噪音（部分 ROM 上会刷屏）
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
                Log.d("LumixYuNet", "ONNX Runtime + YuNet 就绪：" + initMs + "ms（classes.dex 自带 ORT，模型来自 assets/" + ASSET + "）");
                return true;
            } catch (Throwable t) {
                Throwable cause = t;
                if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) cause = t.getCause();
                initErr = cause.getClass().getSimpleName() + ": " + cause.getMessage();
                session = null;
                initMs = System.currentTimeMillis() - t0;
                Log.d("LumixYuNet", "ONNX 初始化失败（" + initMs + "ms），将回落 FaceDetector：" + initErr);
                try { t.printStackTrace(); } catch (Throwable ignored) { }
                return false;
            }
        }
    }

    /**
     * 检测所有人脸（调用方任意位图；内部缩到 640x640）。
     * @return 按分数降序的人脸列表；null = 没检出 / ONNX 不可用
     */
    public static java.util.List<Det> detectAll(Context ctx, Bitmap bmp) {
        if (bmp == null || bmp.getWidth() < 32 || bmp.getHeight() < 32) return null;
        if (!ensure(ctx)) return null;
        final int bw = bmp.getWidth(), bh = bmp.getHeight();
        Bitmap small = null;
        Object tensor = null;
        Object result = null;
        String stage = "开始";
        try {
            stage = "缩放";
            small = Bitmap.createScaledBitmap(bmp, SIZE, SIZE, true);
            if (small == null) return null;
            stage = "取像素";
            int[] px = new int[SIZE * SIZE];
            small.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE);
            final int n = SIZE * SIZE;
            // B,G,R 三个通道，0~255（不除 255）
            ByteBuffer bb = ByteBuffer.allocateDirect(n * 3 * 4).order(ByteOrder.nativeOrder());
            FloatBuffer in = bb.asFloatBuffer();
            for (int i = 0; i < n; i++) {
                int c = px[i];
                in.put(i, (float) (c & 0xFF));            // B
                in.put(n + i, (float) ((c >> 8) & 0xFF)); // G
                in.put(2 * n + i, (float) ((c >> 16) & 0xFF)); // R
            }
            stage = "建输入张量";
            tensor = mCreateTensor.invoke(null, env, in, new long[]{1, 3, SIZE, SIZE});
            Map<String, Object> feed = new HashMap<String, Object>();
            feed.put("input", tensor);
            stage = "推理 run";
            result = mRun.invoke(session, feed);
            stage = "解码";

            List<Det> cands = new ArrayList<Det>();
            for (int si = 0; si < STRIDES.length; si++) {
                int stride = STRIDES[si];
                int rows = SIZE / stride, cols = SIZE / stride;
                int cells = rows * cols;
                float[] cls = output(result, "cls_" + stride, cells);
                float[] obj = output(result, "obj_" + stride, cells);
                float[] bbox = output(result, "bbox_" + stride, cells * 4);
                float[] kps = output(result, "kps_" + stride, cells * 10);
                if (cls == null || obj == null || bbox == null || kps == null) continue;
                for (int idx = 0; idx < cells; idx++) {
                    float cs = cls[idx], os = obj[idx];
                    if (cs <= 0f || os <= 0f) continue;
                    float score = (float) Math.sqrt(cs * os);
                    if (score < SCORE_TH) continue;
                    int r = idx / cols, c = idx - r * cols;
                    int b4 = idx * 4;
                    Det d = new Det();
                    d.score = score;
                    float cx = (c + bbox[b4]) * stride;
                    float cy = (r + bbox[b4 + 1]) * stride;
                    d.w = (float) Math.exp(bbox[b4 + 2]) * stride;
                    d.h = (float) Math.exp(bbox[b4 + 3]) * stride;
                    d.x = cx - d.w * 0.5f;
                    d.y = cy - d.h * 0.5f;
                    int k10 = idx * 10;
                    for (int q = 0; q < 5; q++) {
                        d.kps[q * 2] = (kps[k10 + q * 2] + c) * stride;
                        d.kps[q * 2 + 1] = (kps[k10 + q * 2 + 1] + r) * stride;
                    }
                    cands.add(d);
                }
            }
            if (cands.isEmpty()) {
                Log.d("LumixYuNet", "检测：0 张脸（" + SIZE + "x" + SIZE + " 输入，score 阈值 " + SCORE_TH + "）");
                return null;
            }
            // 按分数排序 + NMS
            Collections.sort(cands, new java.util.Comparator<Det>() {
                @Override public int compare(Det a, Det b) {
                    return Float.compare(b.score, a.score);
                }
            });
            List<Det> keep = new ArrayList<Det>();
            for (Det d : cands) {
                boolean dup = false;
                for (Det k : keep) {
                    if (iou(d, k) > NMS_IOU) { dup = true; break; }
                }
                if (!dup) keep.add(d);
            }
            // 640x640 → 原位图坐标（拉伸，所以 x/y 分开缩放）
            float sx = (float) bw / SIZE, sy = (float) bh / SIZE;
            List<Det> out = new ArrayList<Det>();
            for (Det b : keep) {
                Det d = new Det();
                d.score = b.score;
                d.x = b.x * sx;
                d.y = b.y * sy;
                d.w = b.w * sx;
                d.h = b.h * sy;
                for (int q = 0; q < 5; q++) {
                    d.kps[q * 2] = b.kps[q * 2] * sx;
                    d.kps[q * 2 + 1] = b.kps[q * 2 + 1] * sy;
                }
                out.add(d);
            }
            StringBuilder sb = new StringBuilder();
            for (Det d : out) {
                sb.append('[').append(Math.round(d.w)).append('x').append(Math.round(d.h))
                  .append(" @").append(Math.round(d.x)).append(',').append(Math.round(d.y))
                  .append(" s=").append(Math.round(d.score * 100) / 100f).append("] ");
            }
            Log.d("LumixYuNet", "检测：" + out.size() + " 张脸 " + sb + "（候选 " + cands.size() + "）");
            return out;
        } catch (Throwable t) {
            Throwable cause = t;
            if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) cause = t.getCause();
            Log.d("LumixYuNet", "检测异常（阶段=" + stage + "）："
                    + cause.getClass().getName() + ": " + cause.getMessage());
            try { cause.printStackTrace(); } catch (Throwable ignored) { }
            return null;
        } finally {
            try { if (result != null) mClose.invoke(result); } catch (Throwable ignored) { }
            try { if (tensor != null) tensor.getClass().getMethod("close").invoke(tensor); } catch (Throwable ignored) { }
            try { if (small != null && small != bmp) small.recycle(); } catch (Throwable ignored) { }
        }
    }

    /** 兼容入口：只取「面积最大」的一张（调用方通常只处理主脸） */
    public static Det detect(Context ctx, Bitmap bmp) {
        java.util.List<Det> all = detectAll(ctx, bmp);
        if (all == null || all.isEmpty()) return null;
        Det best = all.get(0);
        for (Det d : all) {
            if (d.w * d.h > best.w * best.h) best = d;
        }
        return best;
    }

    // ---------------- 内部 ----------------

    /** 读一个输出张量成一维 float 数组（长度不够/类型不对返回 null） */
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

    private static float iou(Det a, Det b) {
        float x1 = Math.max(a.x, b.x);
        float y1 = Math.max(a.y, b.y);
        float x2 = Math.min(a.x + a.w, b.x + b.w);
        float y2 = Math.min(a.y + a.h, b.y + b.h);
        float iw = x2 - x1, ih = y2 - y1;
        if (iw <= 0f || ih <= 0f) return 0f;
        float inter = iw * ih;
        float uni = a.w * a.h + b.w * b.h - inter;
        return uni <= 0f ? 0f : inter / uni;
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
