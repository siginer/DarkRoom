package com.fish.lumixhub;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 导出引擎新增能力的纯 Java 测试：自由时间线偏移、转场边界、动画几何、混音 PCM / 重采样。 */
public final class VideoEngineMixTest {

    static int pass = 0, fail = 0;

    static void check(boolean ok, String name) {
        if (ok) { pass++; return; }
        fail++;
        System.out.println("FAIL: " + name);
    }

    static void eq(long got, long want, String name) {
        check(got == want, name + " (got=" + got + " want=" + want + ")");
    }

    static void near(float got, float want, float eps, String name) {
        check(!Float.isNaN(got) && Math.abs(got - want) <= eps, name + " (got=" + got + " want=" + want + ")");
    }

    static void near(double got, double want, double eps, String name) {
        check(!Double.isNaN(got) && Math.abs(got - want) <= eps, name + " (got=" + got + " want=" + want + ")");
    }

    public static void main(String[] args) {
        timelineOffsets();
        boundaries();
        geometry();
        freeTimelineScenario();
        pcmBasics();
        resampler();
        System.out.println("VideoEngineMixTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    // ---------------- 1. 自由时间线绝对起点 ----------------
    static void timelineOffsets() {
        long[] off = VideoAudioMixMath.resolveTimelineOffsets(new long[]{-1L, -1L}, new long[]{2000000L, 3000000L});
        check(off.length == 2 && off[0] == 0L && off[1] == 2000000L, "旧模式累计起点");
        eq(VideoAudioMixMath.timelineTotalUs(off, new long[]{2000000L, 3000000L}), 5000000L, "旧模式总长");

        long[] lens = new long[]{1000000L, 2000000L};
        off = VideoAudioMixMath.resolveTimelineOffsets(new long[]{1000000L, 3000000L}, lens);
        check(off[0] == 1000000L && off[1] == 3000000L, "首段延迟 + 段间空隙保留绝对起点");
        eq(VideoAudioMixMath.timelineTotalUs(off, lens), 5000000L, "总长 = 最后一段终点（空隙不额外计入）");

        // 顺序重叠时后段向后夹紧，不倒退
        off = VideoAudioMixMath.resolveTimelineOffsets(new long[]{0L, 500000L}, new long[]{2000000L, 1000000L});
        check(off[0] == 0L && off[1] == 2000000L, "时间线重叠后段向后夹紧");

        // mixed：首段显式起点，后段缺省（<0）接前段
        off = VideoAudioMixMath.resolveTimelineOffsets(new long[]{1500000L, -1L}, new long[]{1000000L, 1000000L});
        check(off[0] == 1500000L && off[1] == 2500000L, "显式起点后缺省累计");

        long[] empty = VideoAudioMixMath.resolveTimelineOffsets(null, new long[0]);
        check(empty.length == 0, "空输入 offsets");
        eq(VideoAudioMixMath.timelineTotalUs(empty, new long[0]), 0L, "空输入总长");
    }

    // ---------------- 2. 转场边界 ----------------
    static void boundaries() {
        long[] lens = new long[]{2000000L, 2000000L};
        long[] offsets = new long[]{0L, 2000000L};
        List<VideoMotion.Transition> trs = new ArrayList<VideoMotion.Transition>();
        trs.add(new VideoMotion.Transition(VideoMotion.TR_DISSOLVE, 400000L));

        VideoAudioMixMath.Boundary[] bs = VideoAudioMixMath.buildBoundaries(lens, offsets, trs);
        check(bs.length == 1, "相接边界生成 1 条转场");
        VideoAudioMixMath.Boundary b = bs[0];
        check(b.index == 0 && b.type == VideoMotion.TR_DISSOLVE && b.dissolve, "边界下标与类型");
        eq(b.durUs, 400000L, "转场有效时长");
        eq(b.boundaryUs, 2000000L, "边界时间");
        eq(b.startUs(), 1800000L, "窗口起点");
        eq(b.endUs(), 2200000L, "窗口终点（开）");
        check(!b.covers(1799999L) && b.covers(1800000L) && b.covers(2199999L) && !b.covers(2200000L), "半开窗口判定");
        check(VideoAudioMixMath.activeBoundary(bs, 1800000L) == b, "窗口起点命中");
        check(VideoAudioMixMath.activeBoundary(bs, 2200000L) == null, "窗口外不命中");
        near(VideoAudioMixMath.dissolveWeightB(1800000L, b), 0f, 1e-4f, "叠化起点权重 0");
        near(VideoAudioMixMath.dissolveWeightB(2000000L, b), 0.5f, 1e-4f, "叠化边界点权重 0.5");
        check(VideoAudioMixMath.dissolveWeightB(2199999L, b) > 0.99f, "叠化终点接近 1");

        // 空隙边界不生效
        long[] gapped = new long[]{0L, 2500000L};
        VideoAudioMixMath.Boundary[] none = VideoAudioMixMath.buildBoundaries(lens, gapped, trs);
        check(none.length == 0, "空隙边界不做转场");

        // 超过任一相邻段长时被夹到较短段长
        long[] shortLens = new long[]{300000L, 2000000L};
        List<VideoMotion.Transition> trs2 = new ArrayList<VideoMotion.Transition>();
        trs2.add(new VideoMotion.Transition(VideoMotion.TR_BLACK, 1000000L));
        VideoAudioMixMath.Boundary[] bs2 = VideoAudioMixMath.buildBoundaries(shortLens, new long[]{0L, 300000L}, trs2);
        check(bs2.length == 1, "黑场转场边界存在");
        eq(bs2[0].durUs, 300000L, "转场时长不超过相邻较短段");
        near(VideoAudioMixMath.flashStrength(300000L, bs2[0]), 1f, 1e-3f, "闪黑边界处强度 1");
        near(VideoAudioMixMath.flashStrength(150000L + 150000L / 2L, bs2[0]), 0.5f, 0.02f, "闪黑中间强度约 0.5");
        near(VideoAudioMixMath.flashStrength(1000000L, bs2[0]), 0f, 1e-5f, "闪黑窗口外强度 0");

        // 极短相邻段 < MIN_TRANSITION_US → 不做转场
        long[] tiny = new long[]{80000L, 80000L};
        VideoAudioMixMath.Boundary[] bs3 = VideoAudioMixMath.buildBoundaries(tiny, new long[]{0L, 80000L}, trs);
        check(bs3.length == 0, "过短片段不做转场");

        check(VideoAudioMixMath.buildBoundaries(lens, offsets, null).length == 0, "无转场列表");
    }

    // ---------------- 3. 动画几何 ----------------
    static void geometry() {
        VideoEditModel.Mat2 m = new VideoEditModel.Mat2();
        VideoAudioMixMath.mainAffine(null, 1f, 0.5f, 0, m);
        near(m.m00, 1f, 1e-6f, "mainAffine 无动画 m00");
        near(m.m11, 0.5f, 1e-6f, "mainAffine 无动画 m11");
        near(m.tx, 0f, 1e-6f, "mainAffine 无动画 tx");
        near(m.ty, 0f, 1e-6f, "mainAffine 无动画 ty");

        VideoMotion.Fx fx = new VideoMotion.Fx();
        fx.alpha = 0.5f; fx.scale = 0.75f; fx.dx = 0.2f; fx.dy = 0.1f;
        VideoAudioMixMath.mainAffine(fx, 1f, 0.5f, 0, m);
        near(m.m00, 0.75f, 1e-6f, "mainAffine 缩放 m00");
        near(m.m11, 0.375f, 1e-6f, "mainAffine 缩放 m11");
        near(m.tx, 0.2f, 1e-6f, "mainAffine 平移 tx");
        near(m.ty, 0.1f, 1e-6f, "mainAffine 平移 ty");

        // rotation=90：D 空间平移 (0.2,0.1) 逆时针转 90° → (-0.1, 0.2)
        VideoAudioMixMath.mainAffine(fx, 1f, 1f, 90, m);
        near(m.tx, -0.1f, 1e-5f, "mainAffine 旋转 90 tx");
        near(m.ty, 0.2f, 1e-5f, "mainAffine 旋转 90 ty");

        // 叠加层：fx 单位量 = overlayCoded；fx 缩放/平移 = 改 ov 后的 overlayCoded
        VideoEditModel.Overlay ov = new VideoEditModel.Overlay();
        ov.srcW = 640; ov.srcH = 480; ov.rotation = 0;
        ov.posX = 0.2f; ov.posY = -0.1f; ov.scale = 1.2f; ov.rotationDeg = 30f; ov.opacity = 1f;
        VideoEditModel.Mat2 base = VideoEditModel.overlayCoded(ov, 1280, 720, 0);
        VideoEditModel.Mat2 got = VideoAudioMixMath.overlayAffine(ov, new VideoMotion.Fx(), 1280, 720, 0);
        near(got.m00, base.m00, 1e-5f, "overlayAffine 恒等 m00");
        near(got.m01, base.m01, 1e-5f, "overlayAffine 恒等 m01");
        near(got.m10, base.m10, 1e-5f, "overlayAffine 恒等 m10");
        near(got.m11, base.m11, 1e-5f, "overlayAffine 恒等 m11");
        near(got.tx, base.tx, 1e-5f, "overlayAffine 恒等 tx");
        near(got.ty, base.ty, 1e-5f, "overlayAffine 恒等 ty");

        VideoMotion.Fx fx2 = new VideoMotion.Fx();
        fx2.alpha = 0.5f; fx2.scale = 0.5f; fx2.dx = 0.15f; fx2.dy = 0.05f;
        VideoEditModel.Overlay mod = ov.copy();
        mod.scale = ov.scale * fx2.scale;
        mod.posX = ov.posX + fx2.dx;
        mod.posY = ov.posY + fx2.dy;
        VideoEditModel.Mat2 expect = VideoEditModel.overlayCoded(mod, 1280, 720, 0);
        got = VideoAudioMixMath.overlayAffine(ov, fx2, 1280, 720, 0);
        // fx.alpha 不参与几何
        near(got.m00, expect.m00, 1e-4f, "overlayAffine 动画 scale m00");
        near(got.m01, expect.m01, 1e-4f, "overlayAffine 动画 scale m01");
        near(got.tx, expect.tx, 1e-4f, "overlayAffine 动画平移 tx");
        near(got.ty, expect.ty, 1e-4f, "overlayAffine 动画平移 ty");

        // 主轨旋转 90 的叠加层几何一致性
        VideoEditModel.Mat2 rb = VideoEditModel.overlayCoded(ov, 720, 1280, 90);
        VideoEditModel.Mat2 rg = VideoAudioMixMath.overlayAffine(ov, null, 720, 1280, 90);
        near(rg.m00, rb.m00, 1e-5f, "overlayAffine 主轨旋转 90 m00");
        near(rg.tx, rb.tx, 1e-5f, "overlayAffine 主轨旋转 90 tx");
        near(rg.ty, rb.ty, 1e-5f, "overlayAffine 主轨旋转 90 ty");
    }

    // ---------------- 4. 自由剪辑场景：源区间可重叠，时间线留空隙 ----------------
    static void freeTimelineScenario() {
        VideoMainTimeline tl = new VideoMainTimeline();
        VideoMainClip a = new VideoMainClip(0L, 4000000L, 0L);
        a.srcDurUs = 4000000L;
        tl.clips.add(a);
        int ni = tl.split(0, 2000000L);
        check(ni == 1 && tl.clips.size() == 2, "分割成功");
        check(tl.clips.get(0).startUs == 0L && tl.clips.get(0).durUs == 2000000L, "左段原地");
        check(tl.clips.get(1).startUs == 2000000L && tl.clips.get(1).srcInUs == 2000000L, "右段紧接");

        tl.move(1, 3000000L);        // 后段右移 1 秒
        eq(tl.clips.get(1).startUs, 3000000L, "后段自由移动 1 秒");
        eq(tl.clips.get(0).endUs(), 2000000L, "前段不动");
        eq(tl.boundaryUs(0), -1L, "有 1 秒空隙 → 不能做转场");

        tl.trimRight(0, 2500000L);   // 前段延长 0.5 秒：源出点 2.5s，越过随后段源入点 2.0s
        eq(tl.clips.get(0).endUs(), 2500000L, "前段延长到 2.5s");
        eq(tl.clips.get(1).startUs, 3000000L, "后段位置不被推动");
        eq(tl.clips.get(1).endUs(), 5000000L, "总长 = 最后一段终点");
        eq(tl.totalUs(), 5000000L, "总长 5s");
        eq(tl.indexAt(2600000L), -1, "2.5s–3.0s 是空隙（黑场，不自动补位）");

        // 两段源区间发生重叠：[0, 2.5) 与 [2.0, 4.0) —— 导出端必须允许（逐段独立 seek）
        long aSrcEnd = tl.clips.get(0).srcInUs + tl.clips.get(0).durUs;
        long bSrcStart = tl.clips.get(1).srcInUs;
        long bSrcEnd = tl.clips.get(1).srcInUs + tl.clips.get(1).durUs;
        check(aSrcEnd > bSrcStart && bSrcStart < aSrcEnd ^ false, "前段源出点越过随后段源入点（真实重叠）");
        check(bSrcEnd == 4000000L, "后段源出点不动");

        // 引擎侧 offsets 仍只由绝对时间线起点决定，不受源区间重叠影响
        long[] lens = new long[]{tl.clips.get(0).durUs, tl.clips.get(1).durUs};
        long[] starts = new long[]{tl.clips.get(0).startUs, tl.clips.get(1).startUs};
        long[] off = VideoAudioMixMath.resolveTimelineOffsets(starts, lens);
        check(off[0] == 0L && off[1] == 3000000L, "导出一致：offsets 保留 0.5 秒空隙");
        eq(VideoAudioMixMath.timelineTotalUs(off, lens), 5000000L, "导出总长 5s");
        VideoAudioMixMath.Boundary[] bs = VideoAudioMixMath.buildBoundaries(lens, off,
                Arrays.asList(new VideoMotion.Transition(VideoMotion.TR_DISSOLVE, 400000L)));
        check(bs.length == 0, "源区间重叠但时间线有空隙：不强行转场、不报错");

        // 删除前段：后段位置保持
        tl.remove(0);
        eq(tl.clips.size(), 1, "删除后剩 1 段");
        eq(tl.clips.get(0).startUs, 3000000L, "删除前段不自动补位，后段绝对位置不变");
        eq(tl.indexAt(1000000L), -1, "删除后的开头 3 秒为黑场空隙");
    }

    // ---------------- 5. PCM / 限幅 ----------------
    static void pcmBasics() {
        eq(VideoAudioMixMath.samplesForUs(1000000L), 44100L, "1 秒采样数");
        eq(VideoAudioMixMath.usOfSample(44100L), 1000000L, "采样下标→微秒");
        eq(VideoAudioMixMath.sampleCeil(1L), 1L, "sampleCeil(1us)");
        eq(VideoAudioMixMath.sampleCeil(1000000L), 44100L, "sampleCeil(1s)");
        eq(VideoAudioMixMath.toPcm16(Float.NaN), 0L, "toPcm16 NaN→0");
        eq(VideoAudioMixMath.toPcm16(4f), 131072L, "toPcm16 上限夹紧");
        eq(VideoAudioMixMath.toPcm16(-4f), -131072L, "toPcm16 下限夹紧");

        // 单声道复制到左右
        byte[] mono = new byte[]{0x00, 0x40, 0x00, (byte) 0xC0};   // +16384, -16384
        float[] lr = new float[4];
        VideoAudioMixMath.pcm16ToStereo(mono, 0, 2, 1, lr);
        near(lr[0], 0.5f, 1e-4f, "单声道 L");
        near(lr[1], 0.5f, 1e-4f, "单声道 R 复制");
        near(lr[2], -0.5f, 1e-4f, "单声道 L 负值");
        near(lr[3], -0.5f, 1e-4f, "单声道 R 负值");

        // 立体声取前两声道
        byte[] st = new byte[]{0x00, 0x20, 0x00, (byte) 0xE0, 0x11, 0x22};   // L=+8192, R=-8192
        VideoAudioMixMath.pcm16ToStereo(st, 0, 1, 2, lr);
        near(lr[0], 0.25f, 1e-4f, "立体声 L");
        near(lr[1], -0.25f, 1e-4f, "立体声 R");

        // 往返
        short[] s = new short[]{1234, -2345, 32767, -32768};
        byte[] b = new byte[s.length * 2];
        VideoAudioMixMath.shortsToBytes(s, 2, b);
        short[] back = new short[s.length];
        VideoAudioMixMath.bytesToShorts(b, 2, back);
        check(back[0] == 1234 && back[1] == -2345 && back[2] == 32767 && back[3] == -32768, "short/byte 往返");

        // addFrame 硬限幅不回绕
        short[] mix = new short[]{30000, -30000};
        VideoAudioMixMath.addFrame(mix, 0, 1.0f, -1.0f);
        check(mix[0] == 32767 && mix[1] == -32768, "叠加超幅硬限幅不回绕");
        mix = new short[]{30000, -30000};
        VideoAudioMixMath.addFrame(mix, 0, 0.25f, -0.25f);   // +8192 / -8192
        eq(mix[0], 32767L, "30000+8192 上限");
        eq(mix[1], -32768L, "-30000-8192 下限");
        mix = new short[]{100, 200};
        VideoAudioMixMath.addFrame(mix, 0, 0.5f, -0.5f);   // +16384 / -16384
        eq(mix[0], 16484L, "正常叠加 L");
        eq(mix[1], -16184L, "正常叠加 R");
        VideoAudioMixMath.addFrame(mix, 9, 1f, 1f);   // 越界忽略
        eq(mix[0], 16484L, "越界帧不写入");

        // gainAt：音量与淡入淡出
        VideoAudioClip c = new VideoAudioClip();
        c.durUs = 1000000L; c.volume = 1f; c.fadeInUs = 200000L; c.fadeOutUs = 200000L;
        near(c.gainAt(0L), 0f, 1e-4f, "fadeIn 起点增益 0");
        near(c.gainAt(100000L), 0.5f, 1e-3f, "fadeIn 中点增益 0.5");
        near(c.gainAt(500000L), 1f, 1e-3f, "中段满增益");
        near(c.gainAt(900000L), 0.5f, 1e-3f, "fadeOut 中点增益 0.5");
        near(c.gainAt(999999L), 0.000005f, 5e-3f, "fadeOut 终点接近 0");
        c.volume = 2f;
        near(c.gainAt(500000L), 2f, 1e-3f, "音量 200%");
    }

    // ---------------- 6. 流式线性重采样 ----------------
    static void resampler() {
        // 6.1 44.1k → 44.1k 恒等（含 finish 的末帧 clamp）
        VideoAudioMixMath.Resampler rs = new VideoAudioMixMath.Resampler(44100, 0L, 0L, 100000L, 100000L);
        float[] lr = new float[4410 * 2];
        for (int i = 0; i < 4410; i++) {
            lr[i * 2] = i / 4410f;
            lr[i * 2 + 1] = -i / 4410f;
        }
        final List<long[]> got = new ArrayList<long[]>();
        final float[] last = new float[2];
        final int[] count = new int[1];
        final boolean[] mono = new boolean[]{true};
        VideoAudioMixMath.Sink sink = new VideoAudioMixMath.Sink() {
            @Override public void onSample(long k, float l, float r) {
                if (got.size() > 0 && k != got.get(got.size() - 1)[0] + 1) mono[0] = false;
                if (k == 100L) { last[0] = l; last[1] = r; }
                got.add(new long[]{k});
                count[0]++;
            }
        };
        rs.push(lr, 4410, 0L, sink);
        rs.finish(sink);
        eq(count[0], 4410L, "恒等重采样输出帧数");
        check(mono[0], "输出采样下标连续单调");
        near(last[0], 100f / 4410f, 1e-4f, "恒等重采样 k=100 左声道");
        near(last[1], -100f / 4410f, 1e-4f, "恒等重采样 k=100 右声道");

        // 6.2 48k → 44.1k，1 秒输出 44100 帧，k=441 对应源帧 480
        VideoAudioMixMath.Resampler up = new VideoAudioMixMath.Resampler(48000, 0L, 0L, 1000000L, 1000000L);
        float[] src = new float[48000 * 2];
        for (int i = 0; i < 48000; i++) { src[i * 2] = i / 48000f; src[i * 2 + 1] = 0f; }
        final long[] upCount = new long[1];
        final float[] sample441 = new float[1];
        VideoAudioMixMath.Sink sink2 = new VideoAudioMixMath.Sink() {
            @Override public void onSample(long k, float l, float r) {
                upCount[0]++;
                if (k == 441L) sample441[0] = l;
            }
        };
        // 分两块 + 重叠 50 帧（模拟解码块边界）
        up.push(src, 20000, 0L, sink2);
        float[] second = new float[28050 * 2];
        System.arraycopy(src, 19950 * 2, second, 0, 28050 * 2);
        up.push(second, 28050, 19950L, sink2);
        up.finish(sink2);
        eq(upCount[0], 44100L, "48k→44.1k 输出 1 秒帧数");
        near(sample441[0], 480f / 48000f, 1e-4f, "48k→44.1k k=441 线性插值");

        // 6.3 非零时间线起点 / 源入点：tl 1.0s..1.5s ← 源 2.0s..2.5s
        VideoAudioMixMath.Resampler mid = new VideoAudioMixMath.Resampler(44100, 1000000L, 2000000L, 1500000L, 3000000L);
        float[] block = new float[22051 * 2];
        for (int i = 0; i < 22051; i++) {
            block[i * 2] = 1f;
            block[i * 2 + 1] = -1f;
        }
        final long[] midK = new long[]{-1L, -2L};
        final long[] midCount = new long[1];
        final float[] midV = new float[2];
        VideoAudioMixMath.Sink sink3 = new VideoAudioMixMath.Sink() {
            @Override public void onSample(long k, float l, float r) {
                if (midK[0] < 0L) { midK[0] = k; midV[0] = l; midV[1] = r; }
                midK[1] = k;
                midCount[0]++;
            }
        };
        // 源帧 2.0s = 88200；输出 k 起点 = ceil(1.0s × 44100) = 44100
        mid.push(block, 22051, 88200L, sink3);
        mid.finish(sink3);
        check(midK[0] == 44100L, "偏移重采样起始下标 = 44100 (got=" + midK[0] + ")");
        near(midV[0], 1f, 1e-4f, "偏移重采样左声道");
        near(midV[1], -1f, 1e-4f, "偏移重采样右声道");
        check(midCount[0] == 22050L, "偏移重采样输出 0.5s = 22050 帧 (got=" + midCount[0] + ")");

        // 6.4 超出源出点：只输出到 0.2s
        VideoAudioMixMath.Resampler clip = new VideoAudioMixMath.Resampler(44100, 0L, 0L, 1000000L, 200000L);
        final long[] clipCount = new long[1];
        VideoAudioMixMath.Sink sink4 = new VideoAudioMixMath.Sink() {
            @Override public void onSample(long k, float l, float r) { clipCount[0]++; }
        };
        float[] full = new float[44100 * 2];
        clip.push(full, 44100, 0L, sink4);
        clip.finish(sink4);
        eq(clipCount[0], 8820L, "源出点截断：1s 时间线只输出 0.2s 采样");
    }
}
