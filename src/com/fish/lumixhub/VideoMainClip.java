package com.fish.lumixhub;

/**
 * 主轨 V1 上的一个视频片段（纯 Java 模型）：绝对时间线起点 + 源入点/时长分开记。
 * 主轨与副轨一样自由摆放：删除/缩短/拖动后保留空隙（黑场），后续片段不自动补位。
 */
public final class VideoMainClip {

    /** 时间线上的绝对起点（微秒）。 */
    public long startUs;
    /** 源素材入点（微秒）。 */
    public long srcInUs;
    /** 持续时间（微秒）。 */
    public long durUs;
    /** 源素材总时长（微秒，0 = 未知）。 */
    public long srcDurUs;
    /** 该片段的入场 / 出场动画。 */
    public VideoMotion.Anim anim = new VideoMotion.Anim();

    public VideoMainClip() { }

    public VideoMainClip(long srcInUs, long durUs, long startUs) {
        this.srcInUs = Math.max(0L, srcInUs);
        this.durUs = Math.max(0L, durUs);
        this.startUs = Math.max(0L, startUs);
    }

    public long endUs() { return startUs + Math.max(0L, durUs); }

    public boolean activeAt(long timelineUs) {
        return durUs > 0L && timelineUs >= startUs && timelineUs < endUs();
    }

    /** 时间线时间 → 源素材时间（段内夹住）。 */
    public long sourceAt(long timelineUs) {
        long d = timelineUs - startUs;
        if (d < 0L) d = 0L;
        if (d > durUs) d = durUs;
        long s = srcInUs + d;
        if (srcDurUs > 0L && s > srcDurUs) s = srcDurUs;
        return Math.max(0L, s);
    }

    public VideoMainClip copy() {
        VideoMainClip c = new VideoMainClip();
        c.startUs = startUs; c.srcInUs = srcInUs; c.durUs = durUs; c.srcDurUs = srcDurUs;
        c.anim = anim == null ? new VideoMotion.Anim() : anim.copy();
        return c;
    }
}
