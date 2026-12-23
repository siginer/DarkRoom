package com.fish.lumixhub;

/**
 * 独立音频轨上的一个音频片段（纯 Java 模型）：时间线起点与源入出点分开记，不自动跟随主轨拉伸。
 */
public final class VideoAudioClip {

    public String path = "";
    public String name = "";
    /** 时间线上的起点（微秒，锚定主轨输出时间轴）。 */
    public long startUs;
    /** 源素材入点（微秒）。 */
    public long srcInUs;
    /** 时间线上的持续时长（微秒）。 */
    public long durUs;
    /** 源素材总时长（微秒，0 = 未知）。 */
    public long srcDurUs;
    /** 音量倍率 0..2（1 = 原音量）。 */
    public float volume = 1f;
    /** 淡入 / 淡出时长（微秒，0 = 关）。 */
    public long fadeInUs = 0L;
    public long fadeOutUs = 0L;

    public VideoAudioClip() { }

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

    /** 该时间线时间点的线性增益（音量 × 淡入 × 淡出），不在片段内返回 0。 */
    public float gainAt(long timelineUs) {
        if (!activeAt(timelineUs)) return 0f;
        float v = volume;
        if (Float.isNaN(v) || v < 0f) v = 0f;
        if (v > 2f) v = 2f;
        long local = timelineUs - startUs;
        if (fadeInUs > 0L && local < fadeInUs) {
            v *= clamp01(local / (float) fadeInUs);
        }
        long rem = durUs - local;
        if (fadeOutUs > 0L && rem < fadeOutUs) {
            v *= clamp01(rem / (float) fadeOutUs);
        }
        return v;
    }

    private static float clamp01(float x) { return x < 0f ? 0f : (x > 1f ? 1f : x); }

    public VideoAudioClip copy() {
        VideoAudioClip c = new VideoAudioClip();
        c.path = path; c.name = name; c.startUs = startUs; c.srcInUs = srcInUs;
        c.durUs = durUs; c.srcDurUs = srcDurUs; c.volume = volume;
        c.fadeInUs = fadeInUs; c.fadeOutUs = fadeOutUs;
        return c;
    }

    /**
     * 在时间线时间 tUs 处分割本片段（左右两半都至少 minDurUs 微秒）。
     * 成功：本对象变为左半（时长 = tUs - startUs，保留淡入并夹到左半时长，淡出清零），
     * 返回右半新片段（起点 = tUs、源入点顺延 left、时长 = 原 endUs - tUs，继承音量与淡出并夹到右半时长、淡入清零）；
     * 失败（tUs 不在片段内部 / 任一半过短）返回 null，不改动本对象。
     */
    public VideoAudioClip splitAt(long tUs, long minDurUs) {
        if (durUs <= 0L) return null;
        long min = Math.max(1L, minDurUs);
        long left = tUs - startUs;
        long right = endUs() - tUs;
        if (left < min || right < min) return null;
        VideoAudioClip r = copy();
        r.startUs = tUs;
        r.srcInUs = srcInUs + left;
        r.durUs = right;
        r.fadeInUs = 0L;
        r.fadeOutUs = Math.min(fadeOutUs, right);
        durUs = left;
        fadeInUs = Math.min(fadeInUs, left);
        fadeOutUs = 0L;
        return r;
    }

    /**
     * 新音频片段的默认时长：素材自身时长，且不超过时间线剩余（不自动拉长素材去填满）。
     * 素材时长未知返回 0。
     */
    public static long defaultDuration(long srcDurUs, long atUs, long totalUs) {
        long sd = Math.max(0L, srcDurUs);
        if (sd <= 0L) return 0L;
        if (totalUs <= 0L) return sd;
        long start = Math.max(0L, Math.min(atUs, totalUs));
        long rem = totalUs - start;
        // 播放头已在时间线末尾（没有剩余可放区间）时返回 0，由界面提示重新定位，绝不把片段放到导出范围之外
        return rem > 0L ? Math.min(sd, rem) : 0L;
    }

    public static VideoAudioClip create(String path, String name, long srcDurUs, long atUs, long totalUs) {
        VideoAudioClip c = new VideoAudioClip();
        c.path = path == null ? "" : path;
        c.name = name == null ? "" : name;
        c.srcDurUs = Math.max(0L, srcDurUs);
        c.startUs = totalUs > 0L ? Math.max(0L, Math.min(atUs, totalUs)) : Math.max(0L, atUs);
        c.durUs = defaultDuration(c.srcDurUs, c.startUs, totalUs);
        return c;
    }
}
