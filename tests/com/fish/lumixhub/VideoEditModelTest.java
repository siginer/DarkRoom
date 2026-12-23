package com.fish.lumixhub;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * VideoEditModel 纯 Java 单测（不依赖 Android / JUnit）：javac + java 直接跑。
 *
 * 覆盖：遮罩 alpha 数学（线性 / 椭圆 / 矩形 / 羽化 / 反转 / 硬边）、变宽还原的画布与显示宽高映射
 * （含 90°/270° 旋转交换宽高轴）、叠加层适配与仿射（位置 / 缩放 / 旋转 / 旋转元数据）、
 * 时间线映射与叠加片段拖动约束、轨道布局几何、pasp 容器像素宽高比探测与建议倍率（只给建议、不自动启用）。
 */
public final class VideoEditModelTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) throws Exception {
        maskNoneAndLinear();
        maskEllipse();
        maskRect();
        maskFeatherAndInvert();
        anamorphicBasics();
        anamorphicMainGeometry();
        overlayFitCases();
        overlayDisplayTransform();
        overlayCodedRotation();
        timelineMapping();
        overlayDragConstraints();
        overlayCreate();
        overlayTracks();
        overlaySnap();
        trimSnap();
        overlaySplit();
        audioSplit();
        timelineGeometry();
        laneLayout();
        paspDetection();
        exportPreviewConsistency();

        System.out.println("VideoEditModelTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    // ---------------- 遮罩 ----------------

    private static void maskNoneAndLinear() {
        VideoEditModel.Mask m = new VideoEditModel.Mask();
        eq("遮罩默认是「无」", VideoEditModel.Mask.NONE, m.type);
        near("无遮罩恒为 1", 1f, m.alpha(0.9f, -0.7f));
        near("无遮罩恒为 1（另一侧）", 1f, m.alpha(-1f, 1f));

        m.type = VideoEditModel.Mask.LINEAR;
        m.angleDeg = 0f; m.pos = 0f; m.feather = 0f;
        near("线性 0° 羽化 0：右半显示", 1f, m.alpha(0.5f, 0f));
        near("线性 0° 羽化 0：左半遮住", 0f, m.alpha(-0.5f, 0f));
        near("线性 0° 羽化 0：过零点取显示侧", 1f, m.alpha(0f, 0f));
        near("线性 0°：y 不影响结果", 1f, m.alpha(0.2f, 0.9f));

        m.angleDeg = 90f;
        near("线性 90°：上半显示", 1f, m.alpha(0f, 0.5f));
        near("线性 90°：下半遮住", 0f, m.alpha(0f, -0.5f));
        near("线性 90°：x 不影响结果", 0f, m.alpha(0.9f, -0.2f));

        m.angleDeg = 0f; m.pos = 0.5f; m.feather = 0f;
        near("线性位置 +0.5：中心被遮住", 0f, m.alpha(0f, 0f));
        near("线性位置 +0.5：右侧仍显示", 1f, m.alpha(0.8f, 0f));
        near("线性位置 +0.5：位置右侧边界", 1f, m.alpha(0.5f, 0f));

        // 羽化 100% → 过渡带半宽 0.5：中点为 0.5，过渡带端点分别是 1 / 0
        m.pos = 0f; m.feather = 1f;
        near("线性羽化 100%：中心 0.5", 0.5f, m.alpha(0f, 0f));
        near("线性羽化 100%：+0.5 处全显示", 1f, m.alpha(0.5f, 0f));
        near("线性羽化 100%：-0.5 处全遮住", 0f, m.alpha(-0.5f, 0f));
        near("线性羽化 100%：+0.25 处 smoothstep(0.75)=0.84375", 0.84375f, m.alpha(0.25f, 0f));
        float mid = m.alpha(0.125f, 0f); // t=(0.125+0.5)/1=0.625 → 0.625²(3-1.25)
        near("线性羽化 100%：+0.125 处 0.68359375", 0.68359375f, mid);
        boolean mono = true;
        float prev = -1f;
        for (int i = 0; i <= 40; i++) {
            float a = m.alpha(-1f + i * 0.05f, 0f);
            if (a < prev - 1e-6f) mono = false;
            prev = a;
        }
        true_("线性渐变 alpha 沿轴单调不减", mono);
    }

    private static void maskEllipse() {
        VideoEditModel.Mask m = new VideoEditModel.Mask();
        m.type = VideoEditModel.Mask.ELLIPSE;
        m.cx = 0f; m.cy = 0f; m.rx = 0.5f; m.ry = 0.5f; m.feather = 0f;
        near("椭圆中心显示", 1f, m.alpha(0f, 0f));
        near("椭圆内显示", 1f, m.alpha(0.49f, 0f));
        near("椭圆外遮住（x）", 0f, m.alpha(0.51f, 0f));
        near("椭圆外遮住（y）", 0f, m.alpha(0f, 0.51f));
        near("椭圆边界属内侧", 1f, m.alpha(0.5f, 0f));
        // 0.3,0.3 → r = sqrt(0.36+0.36)=0.8485 < 1
        near("椭圆对角线上内点显示", 1f, m.alpha(0.3f, 0.3f));
        near("椭圆对角线上外点遮住", 0f, m.alpha(0.4f, 0.4f));

        m.cx = 0.5f; m.cy = -0.5f; m.rx = 0.25f; m.ry = 0.5f;
        near("椭圆平移后中心显示", 1f, m.alpha(0.5f, -0.5f));
        near("椭圆平移后旧中心遮住", 0f, m.alpha(0f, 0f));
        near("椭圆 x 半径 0.25：0.74 在界内", 1f, m.alpha(0.74f, -0.5f));
        near("椭圆 x 半径 0.25：0.76 在界外", 0f, m.alpha(0.76f, -0.5f));

        m.cx = 0f; m.cy = 0f; m.rx = 0.5f; m.ry = 0.5f; m.feather = 1f; // fw = 0.5
        // r = 0.5 → 1 - smoothstep(0.5, 1.5, 0.5) = 1
        near("椭圆羽化：r=0.5 全显示", 1f, m.alpha(0.25f, 0f));
        // r = 1.0 → 1 - smoothstep(0.5,1.5,1.0) = 1 - 0.5 = 0.5
        near("椭圆羽化：r=1 处 0.5", 0.5f, m.alpha(0.5f, 0f));
        // r = 1.5 → 0
        near("椭圆羽化：r=1.5 全遮住", 0f, m.alpha(0.75f, 0f));
    }

    private static void maskRect() {
        VideoEditModel.Mask m = new VideoEditModel.Mask();
        m.type = VideoEditModel.Mask.RECT;
        m.cx = 0f; m.cy = 0f; m.hw = 0.5f; m.hh = 0.25f; m.feather = 0f;
        near("矩形中心显示", 1f, m.alpha(0f, 0f));
        near("矩形内显示", 1f, m.alpha(0.49f, 0.24f));
        near("矩形边界属内侧", 1f, m.alpha(0.5f, 0.25f));
        near("矩形 x 外遮住", 0f, m.alpha(0.51f, 0f));
        near("矩形 y 外遮住", 0f, m.alpha(0f, 0.26f));
        near("矩形角外遮住", 0f, m.alpha(0.6f, 0.3f)); // max 有向距离 > 0

        m.cx = -0.5f; m.cy = 0.5f; m.hw = 0.5f; m.hh = 0.5f; m.feather = 0.5f; // fw = 0.25
        // 有向距离 d = max(|x-cx|-hw, |y-cy|-hh)
        near("矩形羽化：中心 1", 1f, m.alpha(-0.5f, 0.5f));
        // 右边缘 d=0 → 1 - smoothstep(-0.25,0.25,0) = 0.5
        near("矩形羽化：边缘 0.5", 0.5f, m.alpha(0f, 0.5f));
        // d=0.25 → 0
        near("矩形羽化：过渡带外 0", 0f, m.alpha(0.25f, 0.5f));
        // 内部 d=-0.125 → t=0.25 → 1 - 0.15625 = 0.84375
        near("矩形羽化：内部过渡 0.84375", 0.84375f, m.alpha(-0.125f, 0.5f));
    }

    private static void maskFeatherAndInvert() {
        VideoEditModel.Mask m = new VideoEditModel.Mask();
        m.type = VideoEditModel.Mask.ELLIPSE;
        m.rx = 0.5f; m.ry = 0.5f; m.feather = 0f; m.invert = true;
        near("反转：中心被遮住", 0f, m.alpha(0f, 0f));
        near("反转：外部显示", 1f, m.alpha(0.9f, 0.9f));
        near("反转：边界 1-1=0", 0f, m.alpha(0.5f, 0f));

        m.invert = false;
        m.feather = 0.5f; // fw = 0.25
        near("椭圆羽化半档：r=0.75 全显示", 1f, m.alpha(0.375f, 0f));
        near("椭圆羽化半档：r=1.0 半透明", 0.5f, m.alpha(0.5f, 0f));
        near("椭圆羽化半档：r=1.25 全遮住", 0f, m.alpha(0.625f, 0f));

        m.feather = 2f; // 超界钳到 1
        near("羽化超界按 1 处理（r=1 仍 0.5）", 0.5f, m.alpha(0.5f, 0f));

        VideoEditModel.Mask copy = m.copy();
        copy.rx = 0.9f;
        near("copy 深拷贝：原对象 rx 不变", 0.5f, m.rx);
        m.reset();
        eq("reset 回到无遮罩", VideoEditModel.Mask.NONE, m.type);
        eq("reset 清掉反转", false, m.invert);
        near("reset 羽化回 0.2", 0.2f, m.feather);
        near("smooth(0,1,0.5)=0.5", 0.5f, VideoEditModel.smooth(0f, 1f, 0.5f));
        near("smooth clamp 下界", 0f, VideoEditModel.smooth(0f, 1f, -3f));
        near("smooth clamp 上界", 1f, VideoEditModel.smooth(0f, 1f, 3f));
    }

    // ---------------- 变宽还原 ----------------

    private static void anamorphicBasics() {
        near("钳制：低于 1 落回 1", 1f, VideoEditModel.clampAnamorphic(0.5f));
        near("钳制：高于 3 落到 3", 3f, VideoEditModel.clampAnamorphic(9.9f));
        near("钳制：NaN 按关闭", 1f, VideoEditModel.clampAnamorphic(Float.NaN));
        near("钳制：保留两位", 1.33f, VideoEditModel.clampAnamorphic(1.334f));
        near("钳制：原值", 2f, VideoEditModel.clampAnamorphic(2f));
        true_("关闭判定：1.00 关闭", VideoEditModel.anamorphicOff(1f));
        true_("关闭判定：0.9 关闭", VideoEditModel.anamorphicOff(0.9f));
        true_("关闭判定：1.33 不关闭", !VideoEditModel.anamorphicOff(1.33f));
        eq("文本：关", "关", VideoEditModel.anamorphicText(1f));
        eq("文本：1.33×", "1.33×", VideoEditModel.anamorphicText(1.33f));
        eq("文本：1.50×", "1.50×", VideoEditModel.anamorphicText(1.5f));
        eq("文本：2.00×", "2.00×", VideoEditModel.anamorphicText(2f));
        eq("文本：自定义两位小数", "1.47×", VideoEditModel.anamorphicText(1.47f));

        int[] d0 = VideoEditModel.displaySize(1920, 1080, 0);
        eq("显示尺寸 0°：宽", 1920, d0[0]);
        eq("显示尺寸 0°：高", 1080, d0[1]);
        int[] d90 = VideoEditModel.displaySize(1920, 1080, 90);
        eq("显示尺寸 90°：宽高交换（宽）", 1080, d90[0]);
        eq("显示尺寸 90°：高", 1920, d90[1]);
        int[] d270 = VideoEditModel.displaySize(1920, 1080, 270);
        eq("显示尺寸 270°：宽", 1080, d270[0]);
        eq("显示尺寸 270°：高", 1920, d270[1]);
        int[] dNeg = VideoEditModel.displaySize(1920, 1080, -90);
        eq("显示尺寸 -90° 归一成 270°", 1080, dNeg[0]);
    }

    private static void anamorphicMainGeometry() {
        float[] off = VideoEditModel.mainQuad(0, 1f);
        near("主轨 1.0x：半宽 1", 1f, off[0]);
        near("主轨 1.0x：半高 1", 1f, off[1]);
        float[] off90 = VideoEditModel.mainQuad(90, 1.00f);
        near("主轨 1.0x 旋转 90：仍满屏", 1f, off90[0]);
        near("主轨 1.0x 旋转 90：仍满屏", 1f, off90[1]);

        float[] q2 = VideoEditModel.mainQuad(0, 2f);
        near("2.0x 0°：编码半宽 1", 1f, q2[0]);
        near("2.0x 0°：编码半高 0.5", 0.5f, q2[1]);
        float[] q2r = VideoEditModel.mainQuad(90, 2f);
        near("2.0x 旋转 90°：编码半宽 0.5（收缩落在编码 x 轴）", 0.5f, q2r[0]);
        near("2.0x 旋转 90°：编码半高 1", 1f, q2r[1]);
        float[] q2r270 = VideoEditModel.mainQuad(270, 2f);
        near("2.0x 旋转 270°：编码半宽 0.5", 0.5f, q2r270[0]);
        near("2.0x 旋转 270°：编码半高 1", 1f, q2r270[1]);
        float[] q18 = VideoEditModel.mainQuad(180, 1.8f);
        near("1.8x 180°：半宽 1", 1f, q18[0]);
        near("1.8x 180°：半高 1/1.8", 1f / 1.8f, q18[1]);

        float[] ext = VideoEditModel.mainDisplayExtents(2f);
        near("显示内容半宽 1", 1f, ext[0]);
        near("显示内容半高 0.5", 0.5f, ext[1]);
        float[] extOff = VideoEditModel.mainDisplayExtents(1f);
        near("关闭：显示半宽 1", 1f, extOff[0]);
        near("关闭：显示半高 1", 1f, extOff[1]);

        // 旋转方向：orientation hint 为顺时针；显示←编码 = 逆时针转 -rotation
        float[] r = VideoEditModel.maskRot(90);
        near("maskRot(90).x = cos(-90)=0", 0f, r[0]);
        near("maskRot(90).y = sin(-90)=-1", -1f, r[1]);
        float[] rr = VideoEditModel.rot(1f, 0f, 90f);
        near("rot(1,0,90)=x 0", 0f, rr[0]);
        near("rot(1,0,90)=y 1", 1f, rr[1]);
    }

    private static void overlayFitCases() {
        // 主轨 16:9，叠加也是 16:9 → 满画布
        float[] a = VideoEditModel.overlayFit(1920, 1080, 1f, 16f / 9f);
        near("同画幅适配：hx=1", 1f, a[0]);
        near("同画幅适配：hy=1", 1f, a[1]);
        // 叠加为竖屏 9:16（0.5625）放进 16:9 画布 → 高度满，宽度 = 0.3164
        float[] b = VideoEditModel.overlayFit(1080, 1920, 1f, 16f / 9f);
        near("竖屏叠加：hx=ratio", (9f / 16f) / (16f / 9f), b[0]);
        near("竖屏叠加：hy=1", 1f, b[1]);
        true_("竖屏叠加在横屏画布内左右留黑", b[0] < 0.32f);
        // 叠加为 2.39:1 放进 16:9 → 宽度满，高度 = caD/A
        float[] c = VideoEditModel.overlayFit(2390, 1000, 1f, 16f / 9f);
        near("宽幅叠加：hx=1", 1f, c[0]);
        near("宽幅叠加：hy=caD/A", (16f / 9f) / 2.39f, c[1]);
        true_("宽幅叠加上下留黑", c[1] < 1f);
        // 叠加自己开 2.0x 变宽：竖屏 9:16 → 显示 1.125:1 → ratio 0.6328
        float[] d = VideoEditModel.overlayFit(1080, 1920, 2f, 16f / 9f);
        near("叠加自身变宽 2x：hx", (0.5625f * 2f) / (16f / 9f), d[0]);
        near("叠加自身变宽 2x：hy", 1f, d[1]);
    }

    private static void overlayDisplayTransform() {
        VideoEditModel.Overlay ov = new VideoEditModel.Overlay();
        ov.srcW = 1920; ov.srcH = 1080; ov.rotation = 0;
        ov.anamorphic = 1f; ov.scale = 1f; ov.posX = 0f; ov.posY = 0f; ov.rotationDeg = 0f;
        float ca = 16f / 9f;
        VideoEditModel.Mat2 m = VideoEditModel.overlayDisplay(ov, ca);
        float[] p = m.map(1f, 1f);
        near("默认叠加：右上角 D.x=1", 1f, p[0]);
        near("默认叠加：右上角 D.y=1", 1f, p[1]);
        float[] q = m.map(-0.5f, 0.25f);
        near("默认叠加：线性恒等 x", -0.5f, q[0]);
        near("默认叠加：线性恒等 y", 0.25f, q[1]);

        ov.scale = 0.5f;
        m = VideoEditModel.overlayDisplay(ov, ca);
        p = m.map(1f, 1f);
        near("缩放 0.5：右上角 x=0.5", 0.5f, p[0]);
        near("缩放 0.5：右上角 y=0.5", 0.5f, p[1]);

        ov.scale = 1f; ov.posX = 0.25f; ov.posY = -0.5f;
        m = VideoEditModel.overlayDisplay(ov, ca);
        p = m.map(0f, 0f);
        near("平移：中心 x=0.25", 0.25f, p[0]);
        near("平移：中心 y=-0.5", -0.5f, p[1]);

        // 旋转：对非正方形画布，90° 旋转要保持像素各向同性（圆还是圆）
        // 取 D 空间里一个各向同性的小向量 (0.05, 0.05) 旋转 90° 应变成 (-0.05, 0.05)
        // 为此先看逆变换：d_o = A^-1 (D - t)
        ov.posX = 0f; ov.posY = 0f; ov.rotationDeg = 90f; ov.scale = 1f;
        m = VideoEditModel.overlayDisplay(ov, ca);
        float[] inv = new float[4];
        true_("旋转 90° 矩阵可逆", m.invert(inv));
        // 局部点 (1,0) 映射
        float[] e1 = m.map(1f, 0f);
        // Q0=(ca,0) → 逆时针 90 → (0, ca) → D=(0, ca)
        near("旋转 90°：局部 x 轴 → D.y = caD", ca, e1[1]);
        near("旋转 90°：局部 x 轴 → D.x = 0", 0f, e1[0]);
        // 局部点 (0,1)：Q0=(0,1) → (-1, 0) → D.x = -1/ca, D.y=0
        float[] e2 = m.map(0f, 1f);
        near("旋转 90°：局部 y 轴 → D.x = -1/caD", -1f / ca, e2[0]);
        near("旋转 90°：局部 y 轴 → D.y = 0", 0f, e2[1]);
        // 各向同性：同样像素长度 1.0（在 Q 空间 = 高度单位）的局部 x 轴与 y 轴向量
        // |Q(e1)| = |e1.y| = ca；|Q(e2)| = |e2.x|*ca = 1 → 不相等？注意局部 x/y 本身就是归一化坐标，
        // 不是像素坐标；各向同性验证看旋转 45°：A^T A 应为 diag(hx²,hy²)*s²（无剪切）
        ov.rotationDeg = 45f;
        m = VideoEditModel.overlayDisplay(ov, ca);
        // 正交列向量在像素空间 Q 里应保持正交：Q 空间 A_Q = diag(ca,1) · A · diag(1/ca, 1)
        float a00 = m.m00, a01 = m.m01, a10 = m.m10, a11 = m.m11;
        // A_Q = [[a00, a01*ca],[a10/ca, a11]]
        float qx = a00, qy = a10 / ca;        // Q 空间里 d_o.x 轴的像
        float rx = a01 * ca, ry = a11;        // Q 空间里 d_o.y 轴的像
        near("旋转 45°：像素空间两轴等长", (float) Math.sqrt(qx * qx + qy * qy),
                (float) Math.sqrt(rx * rx + ry * ry));
        near("旋转 45°：像素空间两轴正交", 0f, qx * rx + qy * ry);

        // 旋转元数据：叠加层 90° 时通过 overlayCoded 才能对（display 矩阵不含元数据旋转）
        ov.rotation = 90; ov.srcW = 1920; ov.srcH = 1080; ov.rotationDeg = 0f; ov.scale = 1f;
        // 主轨 16:9，叠加显示为 9:16
        m = VideoEditModel.overlayDisplay(ov, ca);
        near("叠加旋转元数据 90°：适配 hx = 竖屏比例", (9f / 16f) / ca, m.m00);
        near("叠加旋转元数据 90°：适配 hy = 1", 1f, m.m11);
    }

    private static void overlayCodedRotation() {
        VideoEditModel.Overlay ov = new VideoEditModel.Overlay();
        ov.srcW = 1280; ov.srcH = 720; ov.rotation = 0; ov.scale = 1f;

        // 主轨 1920x1080 Rm=0，叠加 16:9 Ro=0 → 恒等
        VideoEditModel.Mat2 m = VideoEditModel.overlayCoded(ov, 1920, 1080, 0);
        near("编码矩阵（无旋转）：m00=1", 1f, m.m00);
        near("编码矩阵（无旋转）：m01=0", 0f, m.m01);
        near("编码矩阵（无旋转）：m10=0", 0f, m.m10);
        near("编码矩阵（无旋转）：m11=1", 1f, m.m11);
        near("编码矩阵（无旋转）：tx=0", 0f, m.tx);
        near("编码矩阵（无旋转）：ty=0", 0f, m.ty);

        // 主轨顺时针 90°（编码 1920x1080，显示 1080x1920 竖屏）
        m = VideoEditModel.overlayCoded(ov, 1920, 1080, 90);
        float[] p = m.map(1f, 0f);
        // D = (1,0) → 编码 = rot(D, +90) = (0, 1)
        near("主轨 90°：编码 x = 0", 0f, p[0]);
        near("主轨 90°：编码 y = 1", 1f, p[1]);
        p = m.map(0f, 1f);
        // 主轨 90° 时显示画布是竖屏（1080x1920），16:9 叠加适配为 {hx0=1, hy0 = 0.5625 ÷ (16/9) = 0.3164}
        // 局部 y 轴 → D=(0, 0.3164) → 编码 = rot(+90) = (-0.3164, 0)
        float expectHy = (9f / 16f) / (16f / 9f);
        near("主轨 90°：局部 y 轴 → 编码 x = -hy0", -expectHy, p[0]);
        near("主轨 90°：局部 y 轴 → 编码 y = 0", 0f, p[1]);
        true_("主轨 90°：竖屏画布下 16:9 叠加只占 0.3164 高", Math.abs(expectHy - 0.31640625f) < 1e-4f);
        ov.posX = 0.5f;
        m = VideoEditModel.overlayCoded(ov, 1920, 1080, 90);
        near("主轨 90° + posX=0.5：平移落在编码 y 轴", 0.5f, m.ty);
        near("主轨 90° + posX=0.5：平移编码 x 不变", 0f, m.tx);
        ov.posX = 0f;

        // 叠加自身旋转元数据 90°（主轨 0°）：编码坐标要逆时针转 -90°
        ov.rotation = 90;
        m = VideoEditModel.overlayCoded(ov, 1920, 1080, 0);
        // 竖屏叠加自然适配：hx0 = 0.3164, hy0 = 1；局部 (1,0) → d_o = rot(-90)(1,0) = (0,-1) → D=(0,-1)
        p = m.map(1f, 0f);
        near("叠加 Ro=90：局部 x 轴 → D.x=0", 0f, p[0]);
        near("叠加 Ro=90：局部 x 轴 → D.y=-1", -1f, p[1]);
        p = m.map(0f, 1f);
        near("叠加 Ro=90：局部 y 轴 → D.x = hx0", (9f / 16f) / (16f / 9f), p[0]);
        near("叠加 Ro=90：局部 y 轴 → D.y=0", 0f, p[1]);
        float[] mr = VideoEditModel.maskRot(90);
        near("叠加遮罩局部旋转 x=cos(-90)=0", 0f, mr[0]);
        near("叠加遮罩局部旋转 y=sin(-90)=-1", -1f, mr[1]);
    }

    // ---------------- 时间线 ----------------

    private static List<long[]> segs(long... v) {
        List<long[]> l = new ArrayList<long[]>();
        for (int i = 0; i + 1 < v.length; i += 2) l.add(new long[]{v[i], v[i + 1]});
        return l;
    }

    private static void timelineMapping() {
        List<long[]> s = segs(0, 2000000L, 5000000L, 6000000L);
        eq("总时长 = 各段之和", 3000000L, VideoEditModel.totalUs(s));
        eq("第 0 段起点 0", 0L, VideoEditModel.timelineSegStart(s, 0));
        eq("第 1 段起点 2s", 2000000L, VideoEditModel.timelineSegStart(s, 1));
        eq("源 5.5s（第 1 段）→ 时间线 2.5s", 2500000L, VideoEditModel.timelineOfSource(s, 1, 5500000L));
        eq("源越界夹到段尾", 2000000L, VideoEditModel.timelineOfSource(s, 0, 9000000L));
        eq("源早于段头夹到段头", 2000000L, VideoEditModel.timelineOfSource(s, 1, 0L));

        long[] r = VideoEditModel.sourceAtTimeline(s, 2500000L);
        eq("时间线 2.5s → 第 1 段", 1, (int) r[0]);
        eq("时间线 2.5s → 源 5.5s", 5500000L, r[1]);
        r = VideoEditModel.sourceAtTimeline(s, 0L);
        eq("时间线 0 → 第 0 段", 0, (int) r[0]);
        eq("时间线 0 → 源 0", 0L, r[1]);
        r = VideoEditModel.sourceAtTimeline(s, 99999999L);
        eq("越界 → 最后一段", 1, (int) r[0]);
        eq("越界 → 段尾", 6000000L, r[1]);
        r = VideoEditModel.sourceAtTimeline(s, -5L);
        eq("负值夹到 0", 0L, r[1]);
        eq("空列表安全", -1, (int) VideoEditModel.sourceAtTimeline(new ArrayList<long[]>(), 100L)[0]);
        eq("空列表总长 0", 0L, VideoEditModel.totalUs(new ArrayList<long[]>()));

        VideoEditModel.Overlay ov = new VideoEditModel.Overlay();
        ov.startUs = 1000000L; ov.durUs = 1500000L; ov.srcInUs = 500000L; ov.srcDurUs = 4000000L;
        true_("叠加在起点前不活跃", !VideoEditModel.overlayActive(ov, 999999L));
        true_("叠加在起点活跃", VideoEditModel.overlayActive(ov, 1000000L));
        true_("叠加在中段活跃", VideoEditModel.overlayActive(ov, 2400000L));
        true_("叠加在终点不活跃（右开区间）", !VideoEditModel.overlayActive(ov, 2500000L));
        eq("叠加入点处源时间 = 源入点", 500000L, VideoEditModel.overlaySourceUs(ov, 1000000L));
        eq("叠加中段源时间", 1000000L, VideoEditModel.overlaySourceUs(ov, 1500000L));
        eq("叠加末尾源时间钳住", 2000000L, VideoEditModel.overlaySourceUs(ov, 9000000L));
        eq("叠加起点前源时间钳住", 500000L, VideoEditModel.overlaySourceUs(ov, 0L));
    }

    private static void overlayDragConstraints() {
        VideoEditModel.Overlay ov = new VideoEditModel.Overlay();
        ov.startUs = 1000000L; ov.durUs = 2000000L; ov.srcInUs = 1000000L; ov.srcDurUs = 5000000L;
        long total = 8000000L;
        // 移动：夹在 [0, total-dur]
        VideoEditModel.applyOverlayMove(ov, 1200000L, total);
        eq("移动：正常", 1200000L, ov.startUs);
        VideoEditModel.applyOverlayMove(ov, 99999999L, total);
        eq("移动：越尾夹到 total-dur", 6000000L, ov.startUs);
        VideoEditModel.applyOverlayMove(ov, -500L, total);
        eq("移动：越头夹到 0", 0L, ov.startUs);
        eq("移动不改时长", 2000000L, ov.durUs);
        eq("移动不改源入点", 1000000L, ov.srcInUs);

        // 左端裁剪
        ov.startUs = 1000000L; ov.durUs = 2000000L; ov.srcInUs = 1000000L; ov.srcDurUs = 5000000L;
        VideoEditModel.applyOverlayTrimLeft(ov, 1500000L);
        eq("左裁：起点 +0.5", 1500000L, ov.startUs);
        eq("左裁：源入点 +0.5", 1500000L, ov.srcInUs);
        eq("左裁：时长 -0.5", 1500000L, ov.durUs);
        // 左裁到源入点 0 为止（起点还能再减 1.5s，但源入点只允许减 1.5s；这里从 1.5 → 拖到 0：delta=-1.5 → 源入点 0，起点 0，时长 3s）
        VideoEditModel.applyOverlayTrimLeft(ov, 0L);
        eq("左裁：拖到时间线 0（源入点同时归零）", 0L, ov.startUs);
        eq("左裁：源入点归零", 0L, ov.srcInUs);
        eq("左裁：时长补到 3s", 3000000L, ov.durUs);
        // 起点受 0 限制：源入点还有余量时起点不能为负
        ov.startUs = 200000L; ov.durUs = 2000000L; ov.srcInUs = 1000000L; ov.srcDurUs = 5000000L;
        VideoEditModel.applyOverlayTrimLeft(ov, -1000000L);
        eq("左裁：起点最小 0", 0L, ov.startUs);
        eq("左裁：只移动了 0.2，源入点 0.8", 800000L, ov.srcInUs);
        eq("左裁：时长 2.2", 2200000L, ov.durUs);
        // 不能短于 MIN_OVERLAY_US
        ov.startUs = 0L; ov.durUs = 1000000L; ov.srcInUs = 0L; ov.srcDurUs = 5000000L;
        VideoEditModel.applyOverlayTrimLeft(ov, 9000000L);
        eq("左裁：最短 0.2s", VideoEditModel.MIN_OVERLAY_US, ov.durUs);
        eq("左裁：起点停在 dur-MIN", 1000000L - VideoEditModel.MIN_OVERLAY_US, ov.startUs);
        eq("左裁：源入点同步", 1000000L - VideoEditModel.MIN_OVERLAY_US, ov.srcInUs);

        // 右端裁剪
        ov.startUs = 1000000L; ov.durUs = 2000000L; ov.srcInUs = 1000000L; ov.srcDurUs = 5000000L;
        VideoEditModel.applyOverlayTrimRight(ov, 2500000L, total);
        eq("右裁：时长 1.5s", 1500000L, ov.durUs);
        VideoEditModel.applyOverlayTrimRight(ov, 99999999L, total);
        eq("右裁：不超过源剩余（5-1=4s）", 4000000L, ov.durUs);
        VideoEditModel.applyOverlayTrimRight(ov, 1000000L, total);
        eq("右裁：不短于 MIN", VideoEditModel.MIN_OVERLAY_US, ov.durUs);
        ov.startUs = 7500000L; ov.durUs = 500000L; ov.srcInUs = 0L; ov.srcDurUs = 5000000L;
        VideoEditModel.applyOverlayTrimRight(ov, 9000000L, total);
        eq("右裁：不超过时间线总长", 500000L, ov.durUs);
    }

    private static void overlayCreate() {
        VideoEditModel.Overlay o = VideoEditModel.createOverlay("a.mp4", "a.mp4", 1920, 1080, 90,
                10000000L, 6000000L, 2000000L);
        eq("新建：起点 = 播放头", 2000000L, o.startUs);
        eq("新建：时长吃满主轨剩余 4s", 4000000L, o.durUs);
        eq("新建：源入点 0", 0L, o.srcInUs);
        eq("新建：默认缩放 1", 1f, o.scale);
        eq("新建：默认不透明度 1", 1f, o.opacity);
        eq("新建：默认可见", true, o.visible);
        eq("新建：默认遮罩无", VideoEditModel.Mask.NONE, o.mask.type);
        near("新建：默认变宽关", 1f, o.anamorphic);

        // 播放头贴尾：往前挪到能放下 MIN
        VideoEditModel.Overlay e = VideoEditModel.createOverlay("b.mp4", "b.mp4", 1280, 720, 0,
                1000000L, 5000000L, 4999000L);
        eq("贴尾新建：起点 = total-MIN", 5000000L - VideoEditModel.MIN_OVERLAY_US, e.startUs);
        eq("贴尾新建：时长 = MIN", VideoEditModel.MIN_OVERLAY_US, e.durUs);

        // 叠加比主轨长：从播放头起吃满剩余
        VideoEditModel.Overlay big = VideoEditModel.createOverlay("c.mp4", "c.mp4", 1280, 720, 0,
                60000000L, 3000000L, 1000000L);
        eq("长叠加：起点", 1000000L, big.startUs);
        eq("长叠加：时长吃满剩余", 2000000L, big.durUs);

        // 主轨很短、叠加也很短：时长不短于 MIN（源时长未知按 MIN）
        VideoEditModel.Overlay tiny = VideoEditModel.createOverlay("d.mp4", "d.mp4", 10, 10, 0,
                0L, 100000L, 0L);
        eq("极短主轨：时长至少 MIN", VideoEditModel.MIN_OVERLAY_US, tiny.durUs);

        // 深拷贝
        o.posX = 0.3f; o.mask.type = VideoEditModel.Mask.ELLIPSE; o.mask.rx = 0.8f;
        VideoEditModel.Overlay c = o.copy();
        c.posX = -0.9f; c.mask.rx = 0.1f; c.startUs = 0L;
        near("copy 深拷贝：posX 不变", 0.3f, o.posX);
        near("copy 深拷贝：遮罩 rx 不变", 0.8f, o.mask.rx);
        eq("copy 深拷贝：startUs 不变", 2000000L, o.startUs);
    }


    private static VideoEditModel.Overlay ovOn(int track, long startUs, long durUs, String name) {
        VideoEditModel.Overlay o = new VideoEditModel.Overlay();
        o.track = track; o.startUs = startUs; o.durUs = durUs;
        o.path = name; o.name = name; o.srcDurUs = 10000000L;
        return o;
    }

    private static void overlayTracks() {
        eq("轨道序号负数夹到 0（轨道1）", 0, VideoEditModel.overlayTrackId(-3));
        eq("轨道序号超限夹到 11（轨道12）", 11, VideoEditModel.overlayTrackId(99));
        eq("轨道序号原样保留", 4, VideoEditModel.overlayTrackId(4));

        List<VideoEditModel.Overlay> l = new ArrayList<VideoEditModel.Overlay>();
        eq("空列表已用轨道数 0", 0, VideoEditModel.overlayTrackCount(l));
        VideoEditModel.Overlay a = ovOn(0, 0L, 2000000L, "a");
        VideoEditModel.Overlay b = ovOn(0, 2000000L, 2000000L, "b");
        VideoEditModel.Overlay c = ovOn(1, 1000000L, 2000000L, "c");
        l.add(a); l.add(b); l.add(c);
        eq("已用轨道数 = 最高序号 + 1", 2, VideoEditModel.overlayTrackCount(l));

        // 同轨可多片段：相接不算重叠，真重叠才算占用
        true_("同轨相接可用", VideoEditModel.overlayTrackFree(l, -1, 0, 4000000L, 1000000L));
        true_("同轨重叠被占用", !VideoEditModel.overlayTrackFree(l, -1, 0, 1000000L, 1000000L));
        true_("同轨忽略自己后可用", VideoEditModel.overlayTrackFree(l, 0, 0, 500000L, 1000000L));
        true_("相接边界不算重叠（轨道2 从 3s 开始）", VideoEditModel.overlayTrackFree(l, -1, 1, 3000000L, 500000L));
        true_("新轨道永远空闲", VideoEditModel.overlayTrackFree(l, -1, 5, 0L, 2000000L));

        // 自动排轨：从轨道1向上找第一个空闲轨道，都占用则新建
        eq("轨道1被占、轨道2空 → 返回轨道2", 1, VideoEditModel.overlayFreeTrackFor(l, 0L, 500000L));
        eq("已有轨道都占 → 新建轨道3（返回 2）", 2, VideoEditModel.overlayFreeTrackFor(l, 2500000L, 500000L));
        List<VideoEditModel.Overlay> only = new ArrayList<VideoEditModel.Overlay>();
        only.add(a); only.add(b);
        eq("空档段复用轨道1", 0, VideoEditModel.overlayFreeTrackFor(only, 5000000L, 1000000L));
        eq("轨道1被占且无其它轨 → 新建轨道2（返回 1）", 1, VideoEditModel.overlayFreeTrackFor(only, 2500000L, 500000L));

        List<VideoEditModel.Overlay> full = new ArrayList<VideoEditModel.Overlay>();
        for (int t = 0; t < VideoEditModel.MAX_OVERLAY_TRACKS; t++) full.add(ovOn(t, 0L, 10000000L, "f" + t));
        eq("已用轨道数 12", 12, VideoEditModel.overlayTrackCount(full));
        eq("12 条轨道都被占用时返回 -1", -1, VideoEditModel.overlayFreeTrackFor(full, 1000000L, 1000000L));

        // 同轨水平拖动夹紧：只在本轨空档内移动，不压邻居、不跳越
        List<VideoEditModel.Overlay> g = new ArrayList<VideoEditModel.Overlay>();
        g.add(ovOn(0, 0L, 2000000L, "p1"));
        g.add(ovOn(0, 5000000L, 2000000L, "p2"));
        g.add(ovOn(0, 9000000L, 2000000L, "p3"));
        eq("夹紧：want=-5s 贴左邻居末尾 2s", 2000000L,
                VideoEditModel.clampOverlayStartOnTrack(g, -1, 0, -5000000L, 2000000L, 15000000L, 2000000L));
        eq("夹紧：want=9s 贴右邻居开头前 3s", 3000000L,
                VideoEditModel.clampOverlayStartOnTrack(g, -1, 0, 9000000L, 2000000L, 15000000L, 2000000L));
        eq("夹紧：空档内 want=2.5s 保持", 2500000L,
                VideoEditModel.clampOverlayStartOnTrack(g, -1, 0, 2500000L, 2000000L, 15000000L, 2000000L));
        eq("夹紧：按 fallback 所在空档 [7,9) 夹紧", 7000000L,
                VideoEditModel.clampOverlayStartOnTrack(g, -1, 0, 0L, 1500000L, 15000000L, 7500000L));
        eq("夹紧：另轨邻居不影响本轨", 0L,
                VideoEditModel.clampOverlayStartOnTrack(g, -1, 1, 0L, 2000000L, 15000000L, 0L));
        eq("夹紧：无邻居不超过总长-时长", 7000000L,
                VideoEditModel.clampOverlayStartOnTrack(new ArrayList<VideoEditModel.Overlay>(), -1, 0, 20000000L, 3000000L, 10000000L, 0L));
        eq("夹紧：忽略自己后不被自身原位置挡住", 7500000L,
                VideoEditModel.clampOverlayStartOnTrack(g, 1, 0, 7500000L, 1500000L, 15000000L, 5000000L));

        // 主轨缩短（总长 3s）后同轨 [0,2)+[2,4)：第二段在总长内的空档被前邻占满 → 保持原位，不压前邻
        List<VideoEditModel.Overlay> shrunk = new ArrayList<VideoEditModel.Overlay>();
        shrunk.add(ovOn(0, 0L, 2000000L, "sh1"));
        shrunk.add(ovOn(0, 2000000L, 2000000L, "sh2"));
        eq("主轨缩短：第二段原位松手不被前推压到前邻", 2000000L,
                VideoEditModel.clampOverlayStartOnTrack(shrunk, 1, 0, 2000000L, 2000000L, 3000000L, 2000000L));
        eq("主轨缩短：第二段向左拖也保持原位（无合法空档）", 2000000L,
                VideoEditModel.clampOverlayStartOnTrack(shrunk, 1, 0, 1500000L, 2000000L, 3000000L, 2000000L));
        true_("被保持原位的第二段与前邻不重叠", VideoEditModel.overlayTrackFree(shrunk, 1, 0, 2000000L, 2000000L));
        // 若前邻只到 1s：总长 3s 内有合法落点 [1,3)，按空档夹到 1s
        List<VideoEditModel.Overlay> room = new ArrayList<VideoEditModel.Overlay>();
        room.add(ovOn(0, 0L, 1000000L, "rm1"));
        room.add(ovOn(0, 2000000L, 2000000L, "rm2"));
        eq("主轨缩短但有空档：want=1.5s 夹到 1s（贴前邻末尾）", 1000000L,
                VideoEditModel.clampOverlayStartOnTrack(room, 1, 0, 1500000L, 2000000L, 3000000L, 2000000L));

        long[] bounds = VideoEditModel.overlayTrackBounds(g, -1, 0, 3000000L);
        eq("同轨边界：前邻末尾 2s", 2000000L, bounds[0]);
        eq("同轨边界：后邻开头 5s", 5000000L, bounds[1]);
        bounds = VideoEditModel.overlayTrackBounds(g, 1, 0, 5000000L);
        eq("同轨边界（忽略自己）：前邻末尾 2s", 2000000L, bounds[0]);
        eq("同轨边界（忽略自己）：后邻是 9s 的 p3", 9000000L, bounds[1]);

        // 渲染排序：轨道序号小的（低层）在前，高层在后；同轨按起点先后
        List<VideoEditModel.Overlay> s = new ArrayList<VideoEditModel.Overlay>();
        s.add(ovOn(2, 0L, 1000000L, "t3a"));
        s.add(ovOn(0, 5000000L, 1000000L, "t1b"));
        s.add(ovOn(1, 1000000L, 1000000L, "t2"));
        s.add(ovOn(0, 0L, 1000000L, "t1a"));
        VideoEditModel.sortOverlaysForRender(s);
        eq("排序后第 0 = 轨道1 起点早", "t1a", s.get(0).name);
        eq("排序后第 1 = 轨道1 起点晚", "t1b", s.get(1).name);
        eq("排序后第 2 = 轨道2", "t2", s.get(2).name);
        eq("排序后第 3 = 轨道3（最上层最后画）", "t3a", s.get(3).name);
        eq("排序后第 0 起点 0", 0L, s.get(0).startUs);

        a.track = 5;
        eq("copy 保留轨道序号", 5, a.copy().track);

        // 跨轨落点：纯竖拖保持原起点（即使超过缩短后的总长-时长），有横向位移才夹进总长
        eq("跨轨纯竖拖保留原起点 2s", 2000000L,
                VideoEditModel.overlayCrossTrackStart(2000000L, 2000000L, 2000000L, 3000000L));
        eq("跨轨带横向位移夹进总长上限 1s", 1000000L,
                VideoEditModel.overlayCrossTrackStart(2000000L, 2500000L, 2000000L, 3000000L));
        eq("跨轨横向拖到负值夹到 0", 0L,
                VideoEditModel.overlayCrossTrackStart(1000000L, -500000L, 2000000L, 3000000L));
        List<VideoEditModel.Overlay> dstTrack = new ArrayList<VideoEditModel.Overlay>();
        dstTrack.add(ovOn(1, 0L, 2000000L, "dst0"));
        long drop = VideoEditModel.overlayCrossTrackStart(2000000L, 2000000L, 2000000L, 3000000L);
        eq("跨轨纯竖拖 2s 落点", 2000000L, drop);
        true_("跨轨纯竖拖可与目标轨 [0,2) 紧贴不冲突", VideoEditModel.overlayTrackFree(dstTrack, -1, 1, drop, 2000000L));

        // 同轨重叠整理：合法数据不动；重叠时后一段顺延到前一段末尾；不跨轨影响
        List<VideoEditModel.Overlay> ok = new ArrayList<VideoEditModel.Overlay>();
        ok.add(ovOn(0, 0L, 2000000L, "x1"));
        ok.add(ovOn(0, 2000000L, 2000000L, "x2"));
        ok.add(ovOn(1, 1000000L, 2000000L, "y1"));
        VideoEditModel.resolveOverlayTrackOverlaps(ok);
        eq("合法同轨相接不移动", 2000000L, ok.get(1).startUs);
        eq("异轨原本同区间也不动", 1000000L, ok.get(2).startUs);

        List<VideoEditModel.Overlay> bad = new ArrayList<VideoEditModel.Overlay>();
        bad.add(ovOn(0, 0L, 2000000L, "m1"));
        bad.add(ovOn(0, 1000000L, 2000000L, "m2"));
        bad.add(ovOn(0, 1500000L, 1000000L, "m3"));
        bad.add(ovOn(1, 1000000L, 2000000L, "other"));
        VideoEditModel.resolveOverlayTrackOverlaps(bad);
        eq("重叠：第一段保持原位", 0L, bad.get(0).startUs);
        eq("重叠：第二段顺延到 2s", 2000000L, bad.get(1).startUs);
        eq("重叠：第三段顺延到 4s", 4000000L, bad.get(2).startUs);
        eq("重叠：异轨不受影响", 1000000L, bad.get(3).startUs);
        eq("重叠：时长不变", 2000000L, bad.get(1).durUs);

        // 列表顺序与时间顺序相反时，仍按起点先后排开
        List<VideoEditModel.Overlay> rev = new ArrayList<VideoEditModel.Overlay>();
        rev.add(ovOn(0, 1000000L, 2000000L, "late"));
        rev.add(ovOn(0, 0L, 2000000L, "early"));
        VideoEditModel.resolveOverlayTrackOverlaps(rev);
        eq("乱序重叠：早的留在 0s", 0L, rev.get(1).startUs);
        eq("乱序重叠：晚的顺延到 2s", 2000000L, rev.get(0).startUs);

        // 主轨缩短后重开：超出当前总长的片段保持原位置（不往回平移造成重叠）
        List<VideoEditModel.Overlay> tail = new ArrayList<VideoEditModel.Overlay>();
        tail.add(ovOn(0, 0L, 2000000L, "s1"));
        tail.add(ovOn(0, 2000000L, 2000000L, "s2"));
        VideoEditModel.resolveOverlayTrackOverlaps(tail);
        eq("总长缩短：后段不被拉回", 2000000L, tail.get(1).startUs);
    }

    // ---------------- 拖动吸附对齐（snapStartOrEnd 纯函数） ----------------

    private static void overlaySnap() {
        List<Long> targets = new ArrayList<Long>();
        targets.add(Long.valueOf(0L));
        targets.add(Long.valueOf(2000000L));
        targets.add(Long.valueOf(5000000L));
        VideoEditModel.Snap s = new VideoEditModel.Snap();

        // 起点靠近 2s（差 100ms ≤ 150ms）：吸附到 2s
        VideoEditModel.snapStartOrEnd(1900000L, 1000000L, 150000L, targets, s);
        eq("吸附：起点靠近 2s → 起点=2s", 2000000L, s.startUs);
        eq("吸附：起点对齐线=2s", 2000000L, s.guideUs);

        // 末尾靠近 5s（末尾 5.08s，差 80ms）：起点 = 5s − 1s = 4s
        VideoEditModel.snapStartOrEnd(4080000L, 1000000L, 150000L, targets, s);
        eq("吸附：末尾靠近 5s → 起点=4s", 4000000L, s.startUs);
        eq("吸附：末尾对齐线=5s", 5000000L, s.guideUs);

        // 正常末尾吸附：want 1.1s、时长 1s → 末尾 2.1s 距 2s 100ms → 起点 1s
        VideoEditModel.snapStartOrEnd(1100000L, 1000000L, 150000L, targets, s);
        eq("吸附：末尾靠近 2s → 起点=1s", 1000000L, s.startUs);
        eq("吸附：末尾对齐线=2s", 2000000L, s.guideUs);

        // 超出阈值：2.2s 距 2s 200ms > 150ms，不吸附
        VideoEditModel.snapStartOrEnd(2200000L, 1000000L, 150000L, targets, s);
        eq("不吸附：超出阈值保持原起点", 2200000L, s.startUs);
        eq("不吸附：对齐线=-1", -1L, s.guideUs);

        // 起点靠近 0
        VideoEditModel.snapStartOrEnd(100000L, 1000000L, 150000L, targets, s);
        eq("吸附：起点靠近 0 → 起点=0", 0L, s.startUs);
        eq("吸附：起点对齐线=0", 0L, s.guideUs);

        // 阈值边界：恰好等于阈值吸附，超出 1us 不吸附
        VideoEditModel.snapStartOrEnd(2150000L, 1000000L, 150000L, targets, s);
        eq("吸附：恰等阈值仍吸附", 2000000L, s.startUs);
        eq("吸附：恰等阈值对齐线=2s", 2000000L, s.guideUs);
        VideoEditModel.snapStartOrEnd(2150001L, 1000000L, 150000L, targets, s);
        eq("不吸附：超阈值 1us 不吸附", 2150001L, s.startUs);
        eq("不吸附：超阈值 1us 对齐线=-1", -1L, s.guideUs);

        // 末尾吸附导致起点为负：放弃（目标 0.9s、时长 1s、want 0 → 末尾 1s 距 0.9s 100ms 但起点 -0.1s）
        List<Long> only9 = new ArrayList<Long>();
        only9.add(Long.valueOf(900000L));
        VideoEditModel.snapStartOrEnd(0L, 1000000L, 150000L, only9, s);
        eq("吸附：末尾对齐会致起点为负 → 保持原起点", 0L, s.startUs);
        eq("吸附：末尾对齐会致起点为负 → 无对齐线", -1L, s.guideUs);

        // 多候选取最近：目标 1s / 2s，want 1.1s 时长 1s → 末尾 2.1s 距 2s 100ms 比起点距 1s 100ms 平手，先遍历到 1s 起点
        List<Long> two = new ArrayList<Long>();
        two.add(Long.valueOf(1000000L));
        two.add(Long.valueOf(2000000L));
        VideoEditModel.snapStartOrEnd(1100000L, 1000000L, 150000L, two, s);
        eq("吸附：多候选按最近/先后取 1s", 1000000L, s.startUs);
        eq("吸附：多候选对齐线=1s", 1000000L, s.guideUs);
        // 再近一点：want 1.02s → 起点距 1s 20ms 胜出
        VideoEditModel.snapStartOrEnd(1020000L, 1000000L, 150000L, two, s);
        eq("吸附：起点更近时取起点候选", 1000000L, s.startUs);
        eq("吸附：起点更近时对齐线=1s", 1000000L, s.guideUs);
        // 末尾更近：want 1.19s → 末尾 2.19s 距 2s 190ms 超阈；want 1.12s → 末尾 2.12s 距 2s 120ms，起点距 1s 120ms 平手先到 1s
        // 用 duration 1.1s：want 0.82s → 末尾 1.92s 距 2s 80ms < 起点距 1s 180ms → 末尾候选胜出
        VideoEditModel.snapStartOrEnd(820000L, 1100000L, 150000L, two, s);
        eq("吸附：末尾候选更近 → 起点=0.9s", 900000L, s.startUs);
        eq("吸附：末尾候选更近 → 对齐线=2s", 2000000L, s.guideUs);

        // 空 / null / 非正阈值：原样返回，guide=-1
        s.startUs = 123L; s.guideUs = 456L;
        VideoEditModel.snapStartOrEnd(1900000L, 1000000L, 150000L, null, s);
        eq("null 目标：保持原起点", 1900000L, s.startUs);
        eq("null 目标：对齐线=-1", -1L, s.guideUs);
        s.startUs = 123L; s.guideUs = 456L;
        VideoEditModel.snapStartOrEnd(1900000L, 1000000L, 150000L, new ArrayList<Long>(), s);
        eq("空目标：保持原起点", 1900000L, s.startUs);
        eq("空目标：对齐线=-1", -1L, s.guideUs);
        s.startUs = 123L; s.guideUs = 456L;
        VideoEditModel.snapStartOrEnd(1900000L, 1000000L, 0L, targets, s);
        eq("阈值 0：保持原起点", 1900000L, s.startUs);
        eq("阈值 0：对齐线=-1", -1L, s.guideUs);
        // out 为 null 不抛异常
        VideoEditModel.snapStartOrEnd(1900000L, 1000000L, 150000L, targets, null);
        // 目标列表含 null 元素跳过
        List<Long> withNull = new ArrayList<Long>();
        withNull.add(null);
        withNull.add(Long.valueOf(2000000L));
        VideoEditModel.snapStartOrEnd(1900000L, 1000000L, 150000L, withNull, s);
        eq("目标含 null：跳过 null 仍吸附 2s", 2000000L, s.startUs);
        eq("目标含 null：对齐线=2s", 2000000L, s.guideUs);
        true_("Snap 默认对齐线=-1", new VideoEditModel.Snap().guideUs == -1L);
    }

    // ---------------- 裁剪手柄单边吸附（snapPoint 纯函数） ----------------

    private static void trimSnap() {
        List<Long> targets = new ArrayList<Long>();
        targets.add(Long.valueOf(0L));
        targets.add(Long.valueOf(2000000L));
        targets.add(Long.valueOf(5000000L));
        VideoEditModel.Snap s = new VideoEditModel.Snap();

        // 阈值内：裁剪边 1.9s 靠近 2s → 吸附到 2s
        VideoEditModel.snapPoint(1900000L, 150000L, targets, s);
        eq("裁剪吸附：1.9s 靠近 2s → 2s", 2000000L, s.startUs);
        eq("裁剪吸附：对齐线=2s", 2000000L, s.guideUs);

        // 末尾裁剪边 5.08s 靠近 5s → 吸附 5s
        VideoEditModel.snapPoint(5080000L, 150000L, targets, s);
        eq("裁剪吸附：右端 5.08s 靠近 5s → 5s", 5000000L, s.startUs);
        eq("裁剪吸附：右端对齐线=5s", 5000000L, s.guideUs);

        // 靠近 0（含负值被拖出 0 左侧）
        VideoEditModel.snapPoint(60000L, 150000L, targets, s);
        eq("裁剪吸附：60ms 靠近 0 → 0", 0L, s.startUs);
        eq("裁剪吸附：靠近 0 对齐线=0", 0L, s.guideUs);
        VideoEditModel.snapPoint(-50000L, 150000L, targets, s);
        eq("裁剪吸附：负值靠近 0 → 0", 0L, s.startUs);
        eq("裁剪吸附：负值对齐线=0", 0L, s.guideUs);

        // 超出阈值：2.2s 距 2s 200ms > 150ms 不吸附
        VideoEditModel.snapPoint(2200000L, 150000L, targets, s);
        eq("裁剪不吸附：超出阈值保持原值", 2200000L, s.startUs);
        eq("裁剪不吸附：对齐线=-1", -1L, s.guideUs);

        // 阈值边界：恰等阈值吸附，超出 1us 不吸附
        VideoEditModel.snapPoint(2150000L, 150000L, targets, s);
        eq("裁剪吸附：恰等阈值仍吸附", 2000000L, s.startUs);
        eq("裁剪吸附：恰等阈值对齐线=2s", 2000000L, s.guideUs);
        VideoEditModel.snapPoint(2150001L, 150000L, targets, s);
        eq("裁剪不吸附：超阈值 1us 不吸附", 2150001L, s.startUs);
        eq("裁剪不吸附：超阈值 1us 对齐线=-1", -1L, s.guideUs);

        // 多候选取最近（同距取先遍历到的）
        List<Long> two = new ArrayList<Long>();
        two.add(Long.valueOf(1000000L));
        two.add(Long.valueOf(1040000L));
        VideoEditModel.snapPoint(1020000L, 150000L, two, s);
        eq("裁剪吸附：多候选同距取先到 1s", 1000000L, s.startUs);
        eq("裁剪吸附：多候选同距对齐线=1s", 1000000L, s.guideUs);
        VideoEditModel.snapPoint(1030000L, 150000L, two, s);
        eq("裁剪吸附：多候选取最近 1.04s", 1040000L, s.startUs);
        eq("裁剪吸附：多候选最近对齐线=1.04s", 1040000L, s.guideUs);

        // 空 / null / 非正阈值：原样返回，guide=-1
        s.startUs = 123L; s.guideUs = 456L;
        VideoEditModel.snapPoint(1900000L, 150000L, null, s);
        eq("裁剪 null 目标：保持原值", 1900000L, s.startUs);
        eq("裁剪 null 目标：对齐线=-1", -1L, s.guideUs);
        s.startUs = 123L; s.guideUs = 456L;
        VideoEditModel.snapPoint(1900000L, 150000L, new ArrayList<Long>(), s);
        eq("裁剪空目标：保持原值", 1900000L, s.startUs);
        eq("裁剪空目标：对齐线=-1", -1L, s.guideUs);
        s.startUs = 123L; s.guideUs = 456L;
        VideoEditModel.snapPoint(1900000L, 0L, targets, s);
        eq("裁剪阈值 0：保持原值", 1900000L, s.startUs);
        eq("裁剪阈值 0：对齐线=-1", -1L, s.guideUs);
        VideoEditModel.snapPoint(1900000L, 150000L, targets, null);

        // 目标列表含 null 元素跳过
        List<Long> withNull = new ArrayList<Long>();
        withNull.add(null);
        withNull.add(Long.valueOf(2000000L));
        VideoEditModel.snapPoint(1900000L, 150000L, withNull, s);
        eq("裁剪目标含 null：跳过 null 仍吸附 2s", 2000000L, s.startUs);
        eq("裁剪目标含 null：对齐线=2s", 2000000L, s.guideUs);
    }

    private static void overlaySplit() {
        // 带变换 / 遮罩 / 动画的轨道片段（轨道2 = track 1，时间线 1.0s 起，源入 0.5s，长 2.0s）
        VideoEditModel.Overlay ov = new VideoEditModel.Overlay();
        ov.path = "/tmp/a.mp4"; ov.name = "a"; ov.track = 1;
        ov.startUs = 1000000L; ov.srcInUs = 500000L; ov.durUs = 2000000L; ov.srcDurUs = 5000000L;
        ov.srcW = 1280; ov.srcH = 720; ov.rotation = 90;
        ov.anamorphic = 1.33f; ov.posX = 0.2f; ov.posY = -0.3f; ov.scale = 1.5f;
        ov.rotationDeg = 15f; ov.opacity = 0.6f; ov.visible = false;
        ov.mask.type = VideoEditModel.Mask.ELLIPSE; ov.mask.feather = 0.4f;
        ov.anim.inType = 1; ov.anim.inUs = 300000L;
        List<VideoEditModel.Overlay> ovs = new ArrayList<VideoEditModel.Overlay>();
        ovs.add(ov);

        int ni = VideoEditModel.splitOverlay(ovs, 0, 2250000L, VideoEditModel.MIN_OVERLAY_US);
        eq("轨道分割：右半下标 = 1", 1, ni);
        eq("轨道分割：列表变为 2 段", 2, ovs.size());
        VideoEditModel.Overlay left = ovs.get(0), right = ovs.get(1);
        eq("轨道分割：左半时长 1.25s", 1250000L, left.durUs);
        eq("轨道分割：左半起点不变", 1000000L, left.startUs);
        eq("轨道分割：左半源入点不变", 500000L, left.srcInUs);
        eq("轨道分割：右半起点 = 切点", 2250000L, right.startUs);
        eq("轨道分割：右半源入点顺延 1.25s", 1750000L, right.srcInUs);
        eq("轨道分割：右半时长 0.75s", 750000L, right.durUs);
        eq("轨道分割：右半同轨", 1, right.track);
        true_("轨道分割：右半是独立副本", left != right);
        eq("轨道分割：右半复制源路径", "/tmp/a.mp4", right.path);
        near("轨道分割：右半复制缩放", 1.5f, right.scale);
        true_("轨道分割：右半复制遮罩", right.mask != left.mask && right.mask.type == VideoEditModel.Mask.ELLIPSE
                && Math.abs(right.mask.feather - 0.4f) < 1e-6f);
        eq("轨道分割：右半复制动画", 300000L, right.anim.inUs);
        eq("轨道分割：右半复制旋转", 90, right.rotation);
        true_("轨道分割：左右首尾相接且总长不变", left.startUs + left.durUs == right.startUs
                && right.startUs + right.durUs == 3000000L);

        // 拒绝：左半 / 右半不足最小长度（0.2s）、切点在边界、下标越界，均不改动
        eq("轨道分割：左半不足 0.2s 拒绝", -1, VideoEditModel.splitOverlay(ovs, 0, 1150000L, VideoEditModel.MIN_OVERLAY_US));
        eq("轨道分割：右半不足 0.2s 拒绝", -1, VideoEditModel.splitOverlay(ovs, 0, 2100000L, VideoEditModel.MIN_OVERLAY_US));
        eq("轨道分割：切点=起点拒绝", -1, VideoEditModel.splitOverlay(ovs, 0, 1000000L, VideoEditModel.MIN_OVERLAY_US));
        eq("轨道分割：切点=末尾拒绝", -1, VideoEditModel.splitOverlay(ovs, 0, 2250000L, VideoEditModel.MIN_OVERLAY_US));
        eq("轨道分割：下标越界拒绝", -1, VideoEditModel.splitOverlay(ovs, 2, 1500000L, VideoEditModel.MIN_OVERLAY_US));
        eq("轨道分割：拒绝后列表仍 2 段", 2, ovs.size());
        eq("轨道分割：拒绝后左半时长不变", 1250000L, left.durUs);

        // 恰等最小长度允许切；超出 1us 拒绝
        VideoEditModel.Overlay small = new VideoEditModel.Overlay();
        small.startUs = 0L; small.durUs = 400000L; small.srcDurUs = 1000000L; small.track = 0;
        List<VideoEditModel.Overlay> one = new ArrayList<VideoEditModel.Overlay>();
        one.add(small);
        eq("轨道分割：右半仅差 1us 拒绝", -1, VideoEditModel.splitOverlay(one, 0, 200001L, 200000L));
        eq("轨道分割：恰等 0.2s 允许", 1, VideoEditModel.splitOverlay(one, 0, 200000L, 200000L));
        eq("轨道分割：恰等后左半 0.2s", 200000L, one.get(0).durUs);
        eq("轨道分割：恰等后右半 0.2s", 200000L, one.get(1).durUs);

        // 空 / null 安全
        eq("轨道分割：null 列表返回 -1", -1, VideoEditModel.splitOverlay(null, 0, 100000L, 1L));
        List<VideoEditModel.Overlay> withNull = new ArrayList<VideoEditModel.Overlay>();
        withNull.add(null);
        eq("轨道分割：空元素返回 -1", -1, VideoEditModel.splitOverlay(withNull, 0, 100000L, 1L));
        eq("轨道分割：空元素列表不被修改", 1, withNull.size());
    }

    private static void audioSplit() {
        VideoAudioClip c = new VideoAudioClip();
        c.path = "/tmp/m.mp4"; c.name = "m"; c.startUs = 1000000L; c.srcInUs = 400000L;
        c.durUs = 2000000L; c.srcDurUs = 6000000L; c.volume = 1.5f;
        c.fadeInUs = 500000L; c.fadeOutUs = 600000L;

        VideoAudioClip r = c.splitAt(2000000L, 100000L);
        true_("音频分割：成功返回右半", r != null);
        if (r != null) {
            eq("音频分割：左半起点不变", 1000000L, c.startUs);
            eq("音频分割：左半时长 1.0s", 1000000L, c.durUs);
            eq("音频分割：左半源入点不变", 400000L, c.srcInUs);
            eq("音频分割：右半起点 = 切点", 2000000L, r.startUs);
            eq("音频分割：右半源入点顺延 1.0s", 1400000L, r.srcInUs);
            eq("音频分割：右半时长 1.0s", 1000000L, r.durUs);
            near("音频分割：右半继承音量", 1.5f, r.volume);
            eq("音频分割：右半继承源总时长", 6000000L, r.srcDurUs);
            eq("音频分割：右半继承路径", "/tmp/m.mp4", r.path);
            eq("音频分割：右半继承名称", "m", r.name);
            eq("音频分割：左半保留淡入", 500000L, c.fadeInUs);
            eq("音频分割：左半淡出清零", 0L, c.fadeOutUs);
            eq("音频分割：右半淡入清零", 0L, r.fadeInUs);
            eq("音频分割：右半继承淡出", 600000L, r.fadeOutUs);
        }

        // 淡入 / 淡出超过各自半边时长时夹到半边时长
        VideoAudioClip c2 = new VideoAudioClip();
        c2.startUs = 0L; c2.durUs = 1000000L; c2.srcDurUs = 5000000L;
        c2.fadeInUs = 800000L; c2.fadeOutUs = 900000L;
        VideoAudioClip r2 = c2.splitAt(400000L, 100000L);
        true_("音频分割：短段成功", r2 != null);
        if (r2 != null) {
            eq("音频分割：左半淡入夹到 0.4s", 400000L, c2.fadeInUs);
            eq("音频分割：右半淡出夹到 0.6s", 600000L, r2.fadeOutUs);
        }

        // 拒绝：切点在边界 / 任一半不足 0.1s 时不改动原片段
        VideoAudioClip c3 = new VideoAudioClip();
        c3.startUs = 1000000L; c3.srcInUs = 0L; c3.durUs = 1000000L; c3.srcDurUs = 2000000L; c3.volume = 1f;
        true_("音频分割：切点=起点拒绝", c3.splitAt(1000000L, 100000L) == null);
        true_("音频分割：切点=末尾拒绝", c3.splitAt(2000000L, 100000L) == null);
        true_("音频分割：左半不足 0.1s 拒绝", c3.splitAt(1099999L, 100000L) == null);
        true_("音频分割：右半不足 0.1s 拒绝", c3.splitAt(1900001L, 100000L) == null);
        eq("音频分割：拒绝后时长不变", 1000000L, c3.durUs);
        eq("音频分割：拒绝后起点不变", 1000000L, c3.startUs);
        eq("音频分割：拒绝后源入点不变", 0L, c3.srcInUs);

        // 恰等最小长度允许切
        VideoAudioClip exact = new VideoAudioClip();
        exact.durUs = 200000L; exact.srcDurUs = 200000L;
        VideoAudioClip er = exact.splitAt(100000L, 100000L);
        true_("音频分割：恰等最小长度允许", er != null);
        eq("音频分割：恰等后左半 0.1s", 100000L, exact.durUs);
        if (er != null) eq("音频分割：恰等后右半 0.1s", 100000L, er.durUs);
        VideoAudioClip empty = new VideoAudioClip();
        true_("音频分割：零长片段拒绝", empty.splitAt(0L, 1L) == null);
    }

    // ---------------- 导出 GL 路径 vs 预览 CPU 路径：同一套数学的一致性 ----------------

    /**
     * 导出在「编码画布」里画（再按旋转元数据顺时针转 Rm 显示），预览在「显示方向」里画。
     * 把导出的编码坐标按播放器规则转回显示坐标后，必须与预览公式逐点一致（含旋转元数据 / 变宽 / 变换）。
     */
    private static void exportPreviewConsistency() {
        int[] rotations = {0, 90, 180, 270};
        // 主轨变宽：导出 diag(mainQuad) + 旋转提示 ↔ 预览 mainDisplayExtents
        for (int rm : rotations) {
            for (float f : new float[]{1f, 1.33f, 1.5f, 2f}) {
                float[] q = VideoEditModel.mainQuad(rm, f);
                float[] ext = VideoEditModel.mainDisplayExtents(f);
                float[][] pts = {{1f, 0f}, {0f, 1f}, {0.37f, -0.61f}, {-0.8f, 0.25f}};
                boolean ok = true;
                boolean maskOk = true;
                for (float[] l : pts) {
                    // ---- 导出：编码画布点 → 播放器按顺时针 Rm 转回显示（CCW 旋转 -Rm） ----
                    float[] pc = {q[0] * l[0], q[1] * l[1]};
                    float[] dExp = VideoEditModel.rot(pc[0], pc[1], -rm);
                    // ---- 预览：显示方向局部点 → 内容显示范围 ----
                    float[] ld = VideoEditModel.rot(l[0], l[1], -rm);
                    float[] dPrev = {ld[0] * ext[0], ld[1] * ext[1]};
                    if (Math.abs(dExp[0] - dPrev[0]) > 1e-4f || Math.abs(dExp[1] - dPrev[1]) > 1e-4f) ok = false;
                    // ---- 遮罩局部坐标：图层图像自己的归一化坐标（随图层旋转 / 拉伸，缩放恒为 1）----
                    // 导出顶点 vMask = rot(aPos,-Rm)；预览遮罩点 = 内容局部坐标 D / ext = rot(l,-Rm)
                    float[] mr = VideoEditModel.maskRot(rm);
                    float vx = l[0] * mr[0] - l[1] * mr[1];
                    float vy = l[0] * mr[1] + l[1] * mr[0];
                    float[] mExp = {vx, vy};
                    float[] mPrev = {dPrev[0] / ext[0], dPrev[1] / ext[1]};
                    if (Math.abs(mExp[0] - mPrev[0]) > 1e-4f || Math.abs(mExp[1] - mPrev[1]) > 1e-4f) maskOk = false;
                }
                true_("主轨 变宽 " + f + " 旋转 " + rm + "°：导出与预览显示坐标一致", ok);
                true_("主轨 变宽 " + f + " 旋转 " + rm + "°：遮罩局部坐标一致", maskOk);
            }
        }

        // 叠加层：导出 overlayCoded（编码，含两层旋转）→ 播放器转回显示 ↔ 预览 overlayDisplay（正向）
        VideoEditModel.Overlay ov = new VideoEditModel.Overlay();
        for (int rm : rotations) {
            for (int ro : rotations) {
                float[][] configs = {
                        {1f, 0f, 0f, 0f, 1f},     // 默认
                        {0.5f, 0.2f, -0.3f, 45f, 0.7f},  // 缩放 / 位置 / 旋转 / 不透明度无关
                        {1.6f, -0.5f, 0.4f, -120f, 1.2f}
                };
                for (float[] cfg : configs) {
                    ov.srcW = 1280; ov.srcH = 720; ov.rotation = ro;
                    ov.anamorphic = cfg[4] > 1.1f ? 1.5f : 1f;
                    ov.scale = cfg[0]; ov.posX = cfg[1]; ov.posY = cfg[2]; ov.rotationDeg = cfg[3];
                    VideoEditModel.Mat2 coded = VideoEditModel.overlayCoded(ov, 1920, 1080, rm);
                    int[] md = VideoEditModel.displaySize(1920, 1080, rm);
                    float caD = (float) md[0] / md[1];
                    VideoEditModel.Mat2 prev = VideoEditModel.overlayDisplay(ov, caD);
                    boolean ok = true;
                    float[][] pts = {{1f, 1f}, {-1f, 0.3f}, {0.25f, -0.75f}};
                    for (float[] l : pts) {
                        // 导出：p_coded = coded(l)，显示 = rot(p_coded, -Rm)
                        float[] pc = coded.map(l[0], l[1]);
                        float[] dExp = VideoEditModel.rot(pc[0], pc[1], -rm);
                        // 预览：d_o = rot(l, -Ro)，D = A·d_o + t
                        float[] dO = VideoEditModel.rot(l[0], l[1], -ro);
                        float[] dPrev = prev.map(dO[0], dO[1]);
                        if (Math.abs(dExp[0] - dPrev[0]) > 1e-4f || Math.abs(dExp[1] - dPrev[1]) > 1e-4f) ok = false;
                    }
                    true_("叠加 旋转 Rm=" + rm + " Ro=" + ro + " 配置" + cfg[0] + "/" + cfg[3] + "：导出与预览显示坐标一致", ok);
                }
            }
        }
        // 关键不变量：主轨 0°、叠加与主轨同画幅 0° 默认参数时矩阵为单位阵（无叠加时与旧导出完全一致）
        ov.srcW = 1920; ov.srcH = 1080; ov.rotation = 0; ov.anamorphic = 1f;
        ov.scale = 1f; ov.posX = 0f; ov.posY = 0f; ov.rotationDeg = 0f;
        VideoEditModel.Mat2 m0 = VideoEditModel.overlayCoded(ov, 1920, 1080, 0);
        near("默认叠加矩阵 m00=1", 1f, m0.m00);
        near("默认叠加矩阵 m11=1", 1f, m0.m11);
        near("默认叠加矩阵 m01=0", 0f, m0.m01);
        near("默认叠加矩阵 m10=0", 0f, m0.m10);
        // 叠加遮罩：导出 vMask = rot(aPos,-Ro) ↔ 预览 d_o
        for (int ro : rotations) {
            float[] mr = VideoEditModel.maskRot(ro);
            float[] dO = VideoEditModel.rot(0.42f, -0.33f, -ro);
            float vx = 0.42f * mr[0] - (-0.33f) * mr[1];
            float vy = 0.42f * mr[1] + (-0.33f) * mr[0];
            near("叠加遮罩局部坐标 x 一致 Ro=" + ro, dO[0], vx);
            near("叠加遮罩局部坐标 y 一致 Ro=" + ro, dO[1], vy);
        }
    }

    // ---------------- 几何 / 布局 ----------------

    private static void timelineGeometry() {
        near("xOf：中点", 50f, VideoEditModel.xOf(5000000L, 0L, 10000000L, 0f, 100f));
        near("xOf：起点", 10f, VideoEditModel.xOf(0L, 0L, 10000000L, 10f, 110f));
        near("xOf：越界按比例外推（交给调用方裁剪）", 130f, VideoEditModel.xOf(12000000L, 0L, 10000000L, 10f, 110f));
        eq("usOf：中点", 5000000L, VideoEditModel.usOf(50f, 0L, 10000000L, 0f, 100f));
        eq("usOf：左侧越界夹住", 0L, VideoEditModel.usOf(-30f, 0L, 10000000L, 0f, 100f));
        eq("usOf：右侧越界夹住", 10000000L, VideoEditModel.usOf(300f, 0L, 10000000L, 0f, 100f));
        eq("xOf/usOf 往返", 2300000L, VideoEditModel.usOf(
                VideoEditModel.xOf(2300000L, 0L, 10000000L, 10f, 110f), 0L, 10000000L, 10f, 110f));
        near("span=0 不除零返回 left", 10f, VideoEditModel.xOf(100L, 0L, 0L, 10f, 110f));

        VideoEditModel.Rect r = VideoEditModel.blockRect(2000000L, 5000000L, 1000000L, 4000000L, 10f, 110f, 20f, 60f);
        near("blockRect：左边 2s→(2-1)/4=0.25", 35f, r.l);
        near("blockRect：右边 5s→(5-1)/4=1.0", 110f, r.r);
        near("blockRect：top", 20f, r.t);
        near("blockRect：bottom", 60f, r.b);
        near("blockRect：宽", 75f, r.width());
        true_("blockRect：不空", !r.empty());

        VideoEditModel.Rect left = VideoEditModel.blockRect(0L, 500000L, 1000000L, 4000000L, 10f, 110f, 20f, 60f);
        near("blockRect：整块在视窗左侧被裁空 l=left", 10f, left.l);
        near("blockRect：整块在视窗左侧被裁空 r=left", 10f, left.r);
        true_("blockRect：裁空", left.empty());

        VideoEditModel.Rect right = VideoEditModel.blockRect(9000000L, 12000000L, 1000000L, 4000000L, 10f, 110f, 20f, 60f);
        near("blockRect：整块在右侧 l=right", 110f, right.l);
        near("blockRect：整块在右侧 r=right", 110f, right.r);

        VideoEditModel.Rect over = VideoEditModel.blockRect(0L, 9000000L, 1000000L, 4000000L, 10f, 110f, 20f, 60f);
        near("blockRect：超宽块左裁到 left", 10f, over.l);
        near("blockRect：超宽块右裁到 right", 110f, over.r);

        // 缩放原点：origin=2s, span=2s，块 2.5s–3.5s → 25..75
        VideoEditModel.Rect z = VideoEditModel.blockRect(2500000L, 3500000L, 2000000L, 2000000L, 0f, 100f, 0f, 10f);
        near("blockRect：局部视窗左", 25f, z.l);
        near("blockRect：局部视窗右", 75f, z.r);
    }

    private static void laneLayout() {
        float[] l = VideoEditModel.lanes(0f, 120f, 12f);
        eq("lanes 返回 7 个界标", 7, l.length);
        float ruleBot = l[0], v2t = l[1], v2b = l[2], v1t = l[3], v1b = l[4], a1t = l[5], a1b = l[6];
        true_("标尺底 ≤ V2 顶", ruleBot <= v2t);
        true_("V2 顶 < V2 底", v2t < v2b);
        true_("V2 底 < V1 顶", v2b < v1t);
        true_("V1 顶 < V1 底", v1t < v1b);
        true_("V1 底 ≤ A1 顶", v1b <= a1t);
        true_("A1 顶 < A1 底", a1t < a1b);
        near("A1 底贴视图底", 120f, a1b);
        true_("V1 主轨最高（占大头）", (v1b - v1t) > (v2b - v2t));
        true_("V2 轨比 A1 轨高", (v2b - v2t) > (a1b - a1t));

        // 矮时间线（58px）也要全放得下且不越界
        float[] s = VideoEditModel.lanes(5f, 63f, 12f);
        boolean ordered = s[0] <= s[1] && s[1] < s[2] && s[2] < s[3] && s[3] < s[4] && s[4] <= s[5] && s[5] < s[6];
        true_("矮视图轨道顺序正确", ordered);
        true_("矮视图不越界", s[0] >= 5f && s[6] <= 63f + 1e-3f);
        true_("矮视图 V1 至少 2px", s[4] - s[3] >= 2f);

        // 高度变化时布局连续
        float[] h1 = VideoEditModel.lanes(0f, 80f, 12f);
        float[] h2 = VideoEditModel.lanes(0f, 160f, 12f);
        true_("更高的视图 V1 轨不矮于矮视图", (h2[4] - h2[3]) >= (h1[4] - h1[3]));
    }

    // ---------------- pasp ----------------

    private static void paspDetection() throws Exception {
        // 造一个 pasp box：size=16 + "pasp" + h=4 + v=3 → 1.3333
        byte[] buf = new byte[64];
        int p = 8;
        putU32(buf, p, 16);
        buf[p + 4] = 'p'; buf[p + 5] = 'a'; buf[p + 6] = 's'; buf[p + 7] = 'p';
        putU32(buf, p + 8, 4);
        putU32(buf, p + 12, 3);
        float f = VideoEditModel.parsePasp(buf, 0, buf.length);
        near("pasp 4:3 → 1.3333", 4f / 3f, f);

        // size 字段不对（不是 16）应当忽略
        putU32(buf, p, 20);
        near("pasp 长度字段不对应忽略", 0f, VideoEditModel.parsePasp(buf, 0, buf.length));
        putU32(buf, p, 16);
        // v=0 非法
        putU32(buf, p + 12, 0);
        near("pasp v=0 忽略", 0f, VideoEditModel.parsePasp(buf, 0, buf.length));
        putU32(buf, p + 12, 3);
        // 偏移窗口内才找得到
        near("pasp 窗口外找不到", 0f, VideoEditModel.parsePasp(buf, 0, 8));
        near("pasp 空数组安全", 0f, VideoEditModel.parsePasp(null, 0, 10));
        // 2.0x 像素比
        putU32(buf, p + 8, 2); putU32(buf, p + 12, 1);
        near("pasp 2:1 → 2.0", 2.0f, VideoEditModel.parsePasp(buf, 0, buf.length));

        near("建议倍率：4/3 → 1.33", 1.33f, VideoEditModel.suggestedAnamorphic(4f / 3f));
        near("建议倍率：1.5 → 1.50", 1.50f, VideoEditModel.suggestedAnamorphic(1.5f));
        near("建议倍率：1.82 → 1.80（误差 0.03 内对齐常见倍率）", 1.80f, VideoEditModel.suggestedAnamorphic(1.82f));
        near("建议倍率：1.85 离开常见档位误差 → 保留两位", 1.85f, VideoEditModel.suggestedAnamorphic(1.85f));
        near("建议倍率：1.6 → 1.60", 1.60f, VideoEditModel.suggestedAnamorphic(1.6f));
        near("建议倍率：1.0 → 关", 1f, VideoEditModel.suggestedAnamorphic(1.0f));
        near("建议倍率：0.5 → 关", 1f, VideoEditModel.suggestedAnamorphic(0.5f));
        near("建议倍率：> 3 不启用", 1f, VideoEditModel.suggestedAnamorphic(3.5f));
        near("建议倍率：NaN → 关", 1f, VideoEditModel.suggestedAnamorphic(Float.NaN));
        // 建议值只是纯函数换算，不改变任何全局 / 默认状态：默认关闭（1.00）必须仍是管线的起点
        near("默认变宽关闭：1.00 视为关", 1f, VideoEditModel.clampAnamorphic(1f));
        true_("默认变宽关闭：anamorphicOff(1.0) 为真", VideoEditModel.anamorphicOff(1f));
        true_("探测到 1.33× 也不代表已启用：建议值本身仍只是数值", VideoEditModel.suggestedAnamorphic(4f / 3f) > 1f);

        // 真实文件扫描：pasp 落在第二个 512KB 块里，验证跨块续扫
        File tmp = File.createTempFile("pasp", ".bin");
        try {
            byte[] big = new byte[600 * 1024];
            int q = 530 * 1024 + 7;
            putU32(big, q, 16);
            big[q + 4] = 'p'; big[q + 5] = 'a'; big[q + 6] = 's'; big[q + 7] = 'p';
            putU32(big, q + 8, 2); putU32(big, q + 12, 1);
            FileOutputStream fos = new FileOutputStream(tmp);
            fos.write(big);
            fos.close();
            near("文件扫描跨块找到 pasp=2.0", 2.0f, VideoEditModel.scanPasp(tmp));
        } finally {
            tmp.delete();
        }
        near("不存在的文件返回 0", 0f, VideoEditModel.scanPasp(new File("Z:/no/such/file.mp4")));
    }

    private static void putU32(byte[] b, int p, long v) {
        b[p] = (byte) ((v >> 24) & 255);
        b[p + 1] = (byte) ((v >> 16) & 255);
        b[p + 2] = (byte) ((v >> 8) & 255);
        b[p + 3] = (byte) (v & 255);
    }

    // ---------------- 断言 ----------------

    private static void true_(String what, boolean ok) {
        if (ok) { pass++; }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    private static void eq(String what, Object want, Object got) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (ok) { pass++; }
        else { fail++; System.out.println("  FAIL " + what + "  want=" + want + " got=" + got); }
    }

    private static void near(String what, float want, float got) {
        if (Math.abs(want - got) <= 1e-4f) { pass++; }
        else { fail++; System.out.println("  FAIL " + what + "  want=" + want + " got=" + got); }
    }
}
