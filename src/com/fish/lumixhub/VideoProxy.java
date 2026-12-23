package com.fish.lumixhub;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;

import java.io.File;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * 视频「代理」（v86）：把原片转成 720p 精简副本（H.264 8-bit + AAC），剪辑时用代理。
 *
 * <p>为什么：4K / 10-bit / 超高码率的原片，硬解吃资源、拖动卡，有的设备甚至解不了。
 * 代理先缩到长边 1280 再编一遍 H.264，预览、时间轴取帧、导出都走它；<b>原片永远不动</b>。</p>
 *
 * <p>硬前提：<b>生成代理必须先能解码原片</b> —— 代理本身就是「把原片解码出来再缩小编码」，
 * 所以本机解不了原片的设备（例如解码器只认 8-bit、尺寸上限 1920×1088 的老平板遇到
 * 4K 10-bit HEVC 的 MOV）没法在本机生成代理，只能先在能解码的手机 / 电脑上转好。
 * 这条约束写在这里，调用方（{@link VideoEditPage}）负责把原因用中文告诉用户。</p>
 *
 * <p>存放：应用私有目录 {@code files/proxy/<键>.v2.mp4}（不进用户相册，不占图库）。
 * 键 = 原片 路径 + 大小 + 修改时间 的 SHA-1 前 16 位；原片被替换 / 重写后键就变，
 * 旧代理自然失效，不会把旧片的代理拿来剪新片。</p>
 *
 * <p>生成走 {@link VideoEditExport}（与剪辑导出同一套管线：硬解 → GL 缩放 → H.264 + AAC），
 * 参数是「一段整片 + 调色全 0 + 不套 LUT + 长边 1280 + 保留原声」。</p>
 */
public final class VideoProxy {

    private static final String TAG = "vproxy";

    /** 代理的长边上限（像素）：1280 = 720p 档。 */
    public static final int LONG_SIDE = 1280;

    private VideoProxy() { }

    /** 代理缓存目录；建不出来也会返回这个路径（后续失败会抛异常）。 */
    public static File dir(Context c) {
        File d = new File(c.getFilesDir(), "proxy");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** 原片 → 代理键（SHA-1 前 16 位十六进制）；拿不到返回 null。 */
    public static String key(File src) {
        if (src == null) return null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            String raw = src.getAbsolutePath() + "|" + src.length() + "|" + src.lastModified();
            byte[] h = md.digest(raw.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                int v = h[i] & 0xFF;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    // v1 可能已将旋转烘进像素又写进 MP4；这种缓存必须从原片重建，不能再转一次补救。
    private static final String SUFFIX = ".v2.mp4";

    /** 旧代理中没有旋转的仍可直接使用。只探测旧代理的小文件头，不读取原片。 */
    private static boolean legacyUnrotated(File proxy) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(proxy.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    return !f.containsKey(MediaFormat.KEY_ROTATION) || f.getInteger(MediaFormat.KEY_ROTATION) == 0;
                }
            }
        } catch (Exception ignored) {
            // 无法读出有效视频轨的旧代理也不应再被选中。
        } finally { ex.release(); }
        return false;
    }

    /** 已有且非空的代理；没有返回 null。 */
    public static File existing(Context c, File src) {
        if (c == null || src == null || !src.isFile()) return null;
        if (isProxy(c, src)) return null;   // 代理本身不再生成代理
        String k = key(src);
        if (k == null) return null;
        File d = dir(c);
        File f = new File(d, k + SUFFIX);
        if (f.isFile() && f.length() > 0L) return f;
        File old = new File(d, k + ".mp4");
        return old.isFile() && old.length() > 0L && legacyUnrotated(old) ? old : null;
    }

    /** 这个文件是不是代理目录里的。 */
    public static boolean isProxy(Context c, File f) {
        if (c == null || f == null) return false;
        File p = f.getParentFile();
        if (p == null) return false;
        try {
            return p.getCanonicalPath().equals(dir(c).getCanonicalPath());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 生成代理（阻塞，必须后台线程调用）：解码原片 → 缩到长边 1280 → 编 H.264 + AAC → 写进代理目录。
     * 已有代理直接返回；取消走 {@code job.cancel()}，会抛「已取消」并清掉半成品。
     *
     * @param job   调用方持有的导出实例（用来取消；传 null 则内部新建）
     * @param stage 进度回调（可为 null）
     * @return 生成好的代理文件
     */
    public static File generate(Context c, File src, VideoEditExport job, VideoEditExport.Stage stage)
            throws Exception {
        if (c == null || src == null || !src.isFile()) throw new Exception("原片不存在");
        File have = existing(c, src);
        if (have != null) return have;
        String k = key(src);
        if (k == null) throw new Exception("算不出代理缓存键");
        long dur = durationUs(src);
        if (dur <= 0L) throw new Exception("读不出视频时长");

        // 整段保留、不调色、不套 LUT：代理只负责「缩小 + 换更好解的编码」，不改变画面风格
        VideoEditExport.Options opt = new VideoEditExport.Options();
        opt.segments.add(new VideoEditExport.Segment(0L, dur));
        opt.maxLongSide = LONG_SIDE;
        opt.withAudio = true;

        VideoEditExport ex = (job != null) ? job : new VideoEditExport();
        File dir = dir(c);
        File tmp = new File(dir, k + ".part");
        File out = new File(dir, k + SUFFIX);
        try {
            if (tmp.exists()) { try { tmp.delete(); } catch (Throwable ignored) { } }
            ex.run(src, opt, tmp, stage);
            if (!tmp.isFile() || tmp.length() <= 0L) throw new Exception("代理文件没有生成出来");
            if (out.exists()) { try { out.delete(); } catch (Throwable ignored) { } }
            if (!tmp.renameTo(out)) throw new Exception("代理文件改名失败");
            // 仅在新代理落盘后才替换同一原片的旧缓存；取消或失败时保留原文件。
            try { new File(dir, k + ".mp4").delete(); } catch (SecurityException ignored) { }
            Diag.log(TAG, "代理生成：" + src.getName() + " → " + out.getName()
                    + "（" + out.length() + " B）");
            return out;
        } catch (Exception e) {
            try { if (tmp.exists()) tmp.delete(); } catch (Throwable ignored) { }
            throw e;
        }
    }

    /** 删除原片对应的代理（如果有）。 */
    public static void remove(Context c, File src) {
        if (c == null || src == null) return;
        String k = key(src);
        if (k == null) return;
        File d = dir(c);
        for (String suffix : new String[]{SUFFIX, ".mp4"}) {
            File out = new File(d, k + suffix);
            try { if (out.isFile()) out.delete(); } catch (SecurityException ignored) { }
        }
    }

    /** 视频文件的时长（微秒）：MediaExtractor 优先，拿不到再用 MediaMetadataRetriever；读不出返回 0。 */
    public static long durationUs(File f) {
        long dur = 0L;
        if (f == null || !f.isFile()) return 0L;
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat mf = ex.getTrackFormat(i);
                String m = mf.getString(MediaFormat.KEY_MIME);
                if (m == null || !m.startsWith("video/")) continue;
                try {
                    if (mf.containsKey(MediaFormat.KEY_DURATION)) {
                        dur = mf.getLong(MediaFormat.KEY_DURATION);
                    }
                } catch (Throwable ignored) { }
                break;
            }
        } catch (Throwable ignored) {
        } finally {
            try { ex.release(); } catch (Throwable ignored) { }
        }
        if (dur > 0L) return dur;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (d != null) dur = Long.parseLong(d.trim()) * 1000L;
        } catch (Throwable ignored) {
        } finally {
            try { mmr.release(); } catch (Throwable ignored) { }
        }
        return dur > 0L ? dur : 0L;
    }

    /** 原片的长边（像素）：probe 结果优先，其次元数据；读不出返回 0。 */
    public static int longSide(File f, VideoProbe.Result r) {
        if (r != null && r.info != null && r.info.width > 0 && r.info.height > 0) {
            return Math.max(r.info.width, r.info.height);
        }
        if (f == null || !f.isFile()) return 0;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(f.getAbsolutePath());
            int w = 0, h = 0;
            try {
                String s = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                if (s != null) w = Integer.parseInt(s.trim());
            } catch (Throwable ignored) { }
            try {
                String s = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                if (s != null) h = Integer.parseInt(s.trim());
            } catch (Throwable ignored) { }
            return Math.max(w, h);
        } catch (Throwable t) {
            return 0;
        } finally {
            try { mmr.release(); } catch (Throwable ignored) { }
        }
    }

    /** 代理的一句话描述：「1280×720 · 约 3.2 MB」。 */
    public static String describe(File proxy) {
        if (proxy == null) return "";
        StringBuilder sb = new StringBuilder();
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(proxy.getAbsolutePath());
            String w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            if (w != null && h != null) sb.append(w).append("×").append(h);
        } catch (Throwable ignored) {
        } finally {
            try { mmr.release(); } catch (Throwable ignored) { }
        }
        if (sb.length() > 0) sb.append(" · ");
        long b = proxy.length();
        if (b >= 1024L * 1024L) {
            sb.append(String.format(Locale.US, "约 %.1f MB", b / (1024f * 1024f)));
        } else {
            sb.append("约 ").append(Math.max(1L, b / 1024L)).append(" KB");
        }
        return sb.toString();
    }
}
