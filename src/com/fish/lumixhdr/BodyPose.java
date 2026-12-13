package com.fish.lumixhdr;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

/**
 * 身体骨骼绑定（第二阶段）：
 *
 *   分割 selfie_seg → 人物 bbox → ROI(192:256) → RTMPose-s 17 点
 *   → BodyShape.Geom（真实肩/肘/腕/髋/膝/踝）→ BodyShape.build 位移场
 *
 * 为什么必须有这一步：
 *   旧链路（BodySlim.Geo）只有「分割轮廓 + 包围盒百分比」，肩在哪腰在哪全靠猜。
 *   人一歪/一抬手/一胖，猜出来的位置就错，控制带压在错误部位上 ——
 *   收腰会把人整体推细、窄肩会把上半身推宽、瘦腿完全不动。
 *   RTMPose-s 给的是**真实关节点**，控制带才能落在身体上。
 */
public final class BodyPose {

    private BodyPose() { }

    /** 一次姿态计算的全部结果（工作分辨率） */
    public static final class Result {
        /** 真实骨骼几何（坐标 = 传入 Bitmap 的像素坐标） */
        public BodyShape.Geom geom;
        /** 人物分割概率 0~1，长度 w*h；同时写进 geom.fg 供轮廓门控 */
        public float[] seg;
        public int w, h;
        public String info = "";
        /** 关键点置信度中位数（太低说明姿态不可信） */
        public float scoreMed;
    }

    /**
     * 跑一次「分割 + 姿态」，得到骨骼几何。
     *
     * @param bmp 与 (w,h) 对应的位图（预览是预览分辨率，保存是工作分辨率）
     * @return null = 分割/姿态不可用（调用方应跳过身体塑形，脸部照常）
     */
    public static Result compute(Context ctx, Bitmap bmp, int w, int h) {
        if (ctx == null || bmp == null || w < 32 || h < 32) return null;
        long t0 = System.currentTimeMillis();
        try {
            // ---- 1) 人物分割 ----
            float[] seg = BodySeg.mask(ctx, bmp, w, h);
            if (seg == null) {
                Log.d("LumixBodyPose", "分割失败，跳过身体塑形");
                return null;
            }

            // ---- 2) 分割 bbox → 姿态 ROI（按 192:256 比例扩） ----
            float[] roi = PoseLand.roiFromMask(seg, w, h, 0.50f, 1.30f);
            if (roi == null) {
                Log.d("LumixBodyPose", "分割 bbox 为空，跳过姿态");
                return null;
            }

            // ---- 3) RTMPose-s ----
            RtmPoseDecode.Pose pose = PoseLand.detect(ctx, bmp, roi[0], roi[1], roi[2], roi[3]);
            if (pose == null) {
                Log.d("LumixBodyPose", "姿态推理失败，跳过身体塑形");
                return null;
            }

            // ---- 4) 17 点 → Geom（scale=1：pose 坐标已是 bmp 像素） ----
            BodyShape.Geom g = RtmPoseDecode.toGeom(pose, 1f);
            if (g == null) return null;
            g.fg = seg;
            g.fgW = w;
            g.fgH = h;

            // 置信度中位数（COCO 17 点）
            float[] sc = pose.score.clone();
            java.util.Arrays.sort(sc);
            float med = sc[sc.length / 2];

            Result r = new Result();
            r.geom = g;
            r.seg = seg;
            r.w = w;
            r.h = h;
            r.scoreMed = med;
            r.info = String.format("骨骼 肩%.0f,%.0f 髋%.0f,%.0f | 左膝%.0f,%.0f 左踝%.0f,%.0f | 右膝%.0f,%.0f 右踝%.0f,%.0f | 置信%.2f 腿%s",
                    g.lsx, g.lsy, g.lhx, g.lhy,
                    g.lkx, g.lky, g.lax, g.lay,
                    g.rkx, g.rky, g.rax, g.ray,
                    med, g.legOK ? "可用" : "不可用");
            Log.d("LumixBodyPose", r.info + " · " + (System.currentTimeMillis() - t0) + "ms");
            return r;
        } catch (Throwable t) {
            Log.d("LumixBodyPose", "异常：" + t);
            return null;
        }
    }

    /**
     * 把 5 个滑杆值（0~100）转成 BodyShape.Params 并施加形变。
     *
     * @param work   目标像素数组（实际尺寸用 w,h）
     * @param scale  位移场缩放：字段是在 f.workW 分辨率上建的，应用到 w 宽时传 w/(float)f.workW
     */
    public static boolean apply(int[] argb, int w, int h, Result bp, float scale,
                                int waist, int shoulder, int arm, int hip, int leg) {
        if (argb == null || bp == null || bp.geom == null || w < 16 || h < 16) return false;
        if (waist <= 0 && shoulder <= 0 && arm <= 0 && hip <= 0 && leg <= 0) return false;
        try {
            // 语义映射（BodyShape 的 shoulder/hip 是 -100~100，负值为收）
            BodyShape.Params p = BodyShape.Params.of(
                    -shoulder,        // 窄肩 → 负
                    arm,
                    waist,
                    -hip,             // 收胯 → 负
                    leg);             // 瘦腿 → 正
            if (p.isNeutral()) return false;
            BodyShape.Field f = BodyShape.build(bp.w, bp.h, bp.geom, p);
            if (f == null) {
                Log.d("LumixBodyPose", "位移场为空（参数太小或几何非法）");
                return false;
            }
            Log.d("LumixBodyPose", "形变场 " + f.info);
            BodyShape.applyTo(argb, w, h, f, scale, bp.seg, bp.w, bp.h);
            return true;
        } catch (Throwable t) {
            Log.d("LumixBodyPose", "形变异常：" + t);
            return false;
        }
    }
}
