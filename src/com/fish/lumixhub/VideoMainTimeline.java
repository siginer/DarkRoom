package com.fish.lumixhub;

import java.util.ArrayList;
import java.util.List;

/**
 * 主轨自由时间线（纯 Java 模型）：片段按绝对时间线起点自由摆放，允许空隙（黑场），不自动补位。
 * 预览与导出共用同一套映射；clips 始终按 startUs 非降序排列且互不重叠（最小片段 0.5 秒）。
 */
public final class VideoMainTimeline {

    public static final long MIN_CLIP_US = 500000L;
    /** 判定两段是否首尾相接（可做转场）的容差。 */
    public static final long TOUCH_TOL_US = 1000L;

    public final List<VideoMainClip> clips = new ArrayList<VideoMainClip>();

    /** 时间线总长 = 最后一个片段的结束时间（空隙不延长总长，末尾之后的空轨不导出）。 */
    public long totalUs() {
        long t = 0L;
        for (int i = 0; i < clips.size(); i++) {
            long e = clips.get(i).endUs();
            if (e > t) t = e;
        }
        return t;
    }

    /** 时间线时间落在哪一段；落在空隙返回 -1（画面为黑场）。 */
    public int indexAt(long timelineUs) {
        for (int i = 0; i < clips.size(); i++) {
            if (clips.get(i).activeAt(timelineUs)) return i;
        }
        return -1;
    }

    /**
     * 第 i 段与第 i+1 段之间的转场边界时间；只有两段首尾相接（没有空隙）才返回边界时间，有空隙返回 -1。
     */
    public long boundaryUs(int i) {
        if (i < 0 || i + 1 >= clips.size()) return -1L;
        long end = clips.get(i).endUs();
        long nextStart = clips.get(i + 1).startUs;
        if (Math.abs(nextStart - end) <= TOUCH_TOL_US) return Math.max(end, nextStart);
        return -1L;
    }

    /** 自由拖动第 index 段的起点后的夹取结果：不越界、不压到前后片段；不改变时长、不自动补位。 */
    public long clampStart(int index, long wantStart) {
        if (index < 0 || index >= clips.size()) return 0L;
        VideoMainClip c = clips.get(index);
        long dur = Math.max(0L, c.durUs);
        long lo = 0L;
        if (index > 0) lo = clips.get(index - 1).endUs();
        long hi = Long.MAX_VALUE / 4L;
        if (index + 1 < clips.size()) hi = Math.max(lo, clips.get(index + 1).startUs - dur);
        if (hi < lo) hi = lo;
        if (wantStart < lo) wantStart = lo;
        if (wantStart > hi) wantStart = hi;
        return wantStart;
    }

    public void move(int index, long wantStart) {
        if (index < 0 || index >= clips.size()) return;
        clips.get(index).startUs = clampStart(index, wantStart);
    }

    /**
     * 拖第 index 段左端（改起点与源入点，右端保持不动）：
     * 起点不越过前一段末尾、不早于 0；时长不短于 MIN_CLIP_US；源入点不小于 0。
     * 返回实际的新起点。
     */
    public long trimLeft(int index, long wantStart) {
        if (index < 0 || index >= clips.size()) return 0L;
        VideoMainClip c = clips.get(index);
        long right = c.endUs();
        long minStart = 0L;
        if (index > 0) minStart = clips.get(index - 1).endUs();
        // 左端向左最多退到源入点 0（delta 不能小于 -srcInUs），向右最多到右端前 MIN_CLIP_US
        minStart = Math.max(minStart, c.startUs - c.srcInUs);
        long maxStart = Math.max(minStart, right - MIN_CLIP_US);
        long start = wantStart;
        if (start < minStart) start = minStart;
        if (start > maxStart) start = maxStart;
        long delta = start - c.startUs;
        c.startUs = start;
        c.srcInUs = Math.max(0L, c.srcInUs + delta);
        c.durUs = Math.max(0L, right - start);
        return c.startUs;
    }

    /**
     * 拖第 index 段右端（改时长，起点与源入点不变）：不越过下一段起点，不短于 MIN_CLIP_US，
     * 源出点不超过源素材总时长（srcDurUs > 0 时）。返回实际的新结束时间。
     */
    public long trimRight(int index, long wantEnd) {
        if (index < 0 || index >= clips.size()) return 0L;
        VideoMainClip c = clips.get(index);
        long minEnd = c.startUs + MIN_CLIP_US;
        long maxEnd = Long.MAX_VALUE / 4L;
        if (index + 1 < clips.size()) maxEnd = Math.min(maxEnd, clips.get(index + 1).startUs);
        if (c.srcDurUs > 0L) maxEnd = Math.min(maxEnd, c.startUs + Math.max(0L, c.srcDurUs - c.srcInUs));
        if (maxEnd < minEnd) maxEnd = minEnd;
        long end = wantEnd;
        if (end < minEnd) end = minEnd;
        if (end > maxEnd) end = maxEnd;
        c.durUs = Math.max(0L, end - c.startUs);
        return c.endUs();
    }

    /**
     * 在时间线时间 tUs 处分割第 index 段（左右都要 ≥ MIN_CLIP_US）。
     * 成功：原段变左半，新增右半（源入点 = 切点对应源时间，time start = tUs，动画拷贝一份），
     * 返回右半的新下标；失败返回 -1（不做任何修改）。
     */
    public int split(int index, long tUs) {
        if (index < 0 || index >= clips.size()) return -1;
        VideoMainClip c = clips.get(index);
        long left = tUs - c.startUs;
        long right = c.endUs() - tUs;
        if (left < MIN_CLIP_US || right < MIN_CLIP_US) return -1;
        VideoMainClip b = new VideoMainClip(c.srcInUs + left, right, tUs);
        b.srcDurUs = c.srcDurUs;
        b.anim = c.anim == null ? new VideoMotion.Anim() : c.anim.copy();
        c.durUs = left;
        clips.add(index + 1, b);
        return index + 1;
    }

    /** 删除第 index 段：直接移除，留空隙，后续片段不自动补位。 */
    public void remove(int index) {
        if (index >= 0 && index < clips.size()) clips.remove(index);
    }

    /** 按时间线顺序排序（仅用于读取草稿后修复顺序；不改变起点，不做磁吸补位）。 */
    public void sortByStart() {
        java.util.Collections.sort(clips, new java.util.Comparator<VideoMainClip>() {
            @Override public int compare(VideoMainClip a, VideoMainClip b) {
                return Long.compare(a.startUs, b.startUs);
            }
        });
    }
}
