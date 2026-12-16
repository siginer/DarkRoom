package com.fish.lumixhub.wifi;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 自动传输的「已处理 / 失败计数」账本（纯 Java，不依赖 Android）。
 *
 * <p>历史真机事故几乎都出在这本账上，所以规则集中在这里并用单测钉死：</p>
 * <ul>
 *   <li>只有下载成功才进 seen —— 失败的照片保留，下一次事件还能再试；</li>
 *   <li>单张照片连续失败 {@link #MAX_ITEM_FAILS} 次后才放弃（进 seen）；</li>
 *   <li>相机整体拒绝（err_critical / err_busy）不能记到某张照片头上，调用方不得调
 *       {@link #recordFailure(String)}；</li>
 *   <li>自动传输只取 JPG / HEIF 条目，视频与纯 RAW 条目跳过（RAW 走相机相册手动下）。</li>
 * </ul>
 */
public final class AutoTransferLedger {

    /** 同一张照片累计失败多少次后放弃。 */
    public static final int MAX_ITEM_FAILS = 3;

    private final Set<String> seen = new HashSet<String>();
    private final Map<String, Integer> fails = new HashMap<String, Integer>();

    /** 是否已处理过（基线 / 下载成功 / 放弃）。 */
    public synchronized boolean isSeen(String id) {
        return id != null && seen.contains(id);
    }

    public synchronized int seenCount() {
        return seen.size();
    }

    public synchronized boolean hasSeen() {
        return !seen.isEmpty();
    }

    /** 显式记为已处理，并清掉它的失败计数。 */
    public synchronized void markSeen(String id) {
        if (id == null || id.isEmpty()) return;
        seen.add(id);
        fails.remove(id);
    }

    /**
     * 建立基线：把当前已有的条目全部记为已见（含视频 / 纯 RAW），只影响去重、不触发下载。
     */
    public synchronized void prime(List<CamFile> existing) {
        if (existing == null) return;
        for (CamFile f : existing) {
            if (f != null && f.id != null && !f.id.isEmpty()) seen.add(f.id);
        }
    }

    /**
     * 从队列里筛出真正要自动下载的条目：JPG / HEIF（有 originalUrl / labfull），
     * 跳过视频、纯 RAW、已处理过的，以及缺 id 的坏条目。
     */
    public synchronized List<CamFile> fresh(List<CamFile> queue) {
        List<CamFile> out = new ArrayList<CamFile>();
        if (queue == null) return out;
        for (CamFile f : queue) {
            if (f == null || f.id == null || f.id.isEmpty()) continue;
            if (f.video || f.isRawOnly()) continue;
            if (f.originalUrl == null || f.originalUrl.isEmpty()) continue;
            if (seen.contains(f.id)) continue;
            out.add(f);
        }
        return out;
    }

    /** 下载成功：记入 seen 并清掉失败计数。 */
    public synchronized void recordSuccess(String id) {
        markSeen(id);
    }

    /** 这张照片当前的连续失败次数（0 = 没失败过）。 */
    public synchronized int fails(String id) {
        if (id == null) return 0;
        Integer n = fails.get(id);
        return n == null ? 0 : n.intValue();
    }

    /**
     * 某张照片单独失败（网络抖动 / 文件损坏等，非相机整体拒绝）：计数 +1。
     *
     * @return 累计失败次数
     */
    public synchronized int recordFailure(String id) {
        if (id == null || id.isEmpty()) return 0;
        int n = fails(id) + 1;
        fails.put(id, Integer.valueOf(n));
        return n;
    }

    /**
     * 如果这张照片已经失败到阈值就放弃它：记入 seen、清掉计数并返回 true。
     * 没到阈值返回 false（继续保留待重试）。
     */
    public synchronized boolean giveUpIfHopeless(String id) {
        if (id == null || id.isEmpty()) return false;
        Integer n = fails.get(id);
        if (n == null || n.intValue() < MAX_ITEM_FAILS) return false;
        seen.add(id);
        fails.remove(id);
        return true;
    }
}
