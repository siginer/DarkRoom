package com.fish.lumixhub.wifi;

import java.util.ArrayList;
import java.util.List;

/** 相机 SD 卡上的一条内容（照片/视频，可能同时带 RAW）。 */
public final class CamFile {

    public String id = "";
    public String title = "";
    public String date = "";
    public String upnpClass = "";
    public long size = -1;

    public String originalUrl;   // DO...（JPG/MP4）
    public String rawUrl;        // DO....RW2
    public String previewUrl;    // DL...
    public String thumbUrl;      // DT...
    public String name = "";     // 显示名，例如 P1024091.JPG
    /** Lab gallery/info 给这张图单独签的 AuthToken / BurstId，缩略图接口要用。 */
    public String labToken = "";
    public String labBurst = "";
    /** 相机图库给的方向（EXIF Orientation 语义，1=正常）；缩图不带 EXIF 时靠它旋转。 */
    public int orientation;

    public boolean video;

    /**
     * 是否是纯 RAW 条目（.RW2 / .RAW / .DNG）。
     *
     * <p>S9 的待传队列会把同一张照片拆成 {@code P1090728.JPG} 和 {@code P1090728.RW2}
     * 两条。RAW 那条在 Lab 接口里根本没有「原图」可下（/media/image 只给 JPG），
     * 每次尝试都会抛「没有可下载的 原图」。留着它的唯一后果是：占掉队列一半额度、
     * 每轮都失败、攒够 3 次还被拉进黑名单。自动传输只关心 JPG，直接跳过。</p>
     */
    public boolean isRawOnly() {
        String n = name == null ? "" : name.toLowerCase(java.util.Locale.US);
        return n.endsWith(".rw2") || n.endsWith(".raw") || n.endsWith(".dng");
    }

    final List<Res> res = new ArrayList<>();

    static final class Res {
        String url;
        String protocol;
        long size = -1;
        String ext = "";
        String prefix = "";

        boolean isRaw() {
            return ext.equals(".rw2") || ext.equals(".raw")
                    || protocol.toLowerCase().contains("raw");
        }

        boolean isThumb() {
            return prefix.equals("DT") || protocol.contains("JPEG_TN");
        }

        boolean isPreview() {
            return prefix.equals("DL") || prefix.equals("DS")
                    || protocol.contains("JPEG_MED") || protocol.contains("JPEG_SM");
        }
    }

    void addRes(String url, String protocol, long size) {
        if (url == null || url.isEmpty()) return;
        Res r = new Res();
        r.url = url;
        r.protocol = protocol == null ? "" : protocol;
        r.size = size;
        r.ext = extOf(url);
        r.prefix = prefixOf(url);
        res.add(r);
    }

    /** 所有 res 收齐后调用：挑出原图/RAW/预览/缩略图，并推导显示名。 */
    void finish() {
        Res orig = null, raw = null, thumb = null, preview = null;
        for (Res r : res) {
            if (r.isRaw()) { if (raw == null || (r.size > raw.size)) raw = r; continue; }
            if (r.isThumb()) { if (thumb == null) thumb = r; continue; }
            if (r.isPreview()) { if (preview == null || r.size > preview.size) preview = r; continue; }
            if (orig == null || r.size > orig.size) orig = r;
        }
        if (orig != null) { originalUrl = orig.url; size = orig.size; }
        else if (raw != null) { originalUrl = raw.url; size = raw.size; }
        if (raw != null) rawUrl = raw.url;
        if (preview != null) previewUrl = preview.url;
        if (thumb != null) thumbUrl = thumb.url;
        else if (preview != null) thumbUrl = previewUrl;

        video = (upnpClass != null && upnpClass.toLowerCase().contains("videoitem"))
                || (orig != null && isVideoExt(orig.ext));

        name = deriveName();
    }

    private String deriveName() {
        String t = title == null ? "" : title.trim();
        String ext = "";
        if (originalUrl != null) ext = extOf(originalUrl);
        if (ext.isEmpty() && rawUrl != null) ext = extOf(rawUrl);

        if (!t.isEmpty() && t.lastIndexOf('.') > 0) {
            String te = t.substring(t.lastIndexOf('.')).toLowerCase();
            if (!ext.isEmpty() && !te.equals(ext)) {
                return t.substring(0, t.lastIndexOf('.')) + ext.toUpperCase();
            }
            return t;
        }
        // S5 的 title 形如 "102-4091"，卡上文件是 P1024091.JPG
        if (t.matches("\\d{3}-\\d{4}")) {
            return "P" + t.replace("-", "") + ext.toUpperCase();
        }
        if (originalUrl != null) {
            String base = baseName(originalUrl);
            // 去掉 DL/DT/DO 前缀
            if (base.length() > 2 && (base.startsWith("DO") || base.startsWith("DL") || base.startsWith("DT"))) {
                base = base.substring(2);
            }
            int dot = base.lastIndexOf('.');
            if (dot > 0) base = base.substring(0, dot);
            if (!base.isEmpty()) return base + ext.toUpperCase();
        }
        return t.isEmpty() ? id : t;
    }

    public String sizeText() {
        if (size < 0) return "";
        if (size >= 1024L * 1024 * 1024) return String.format(java.util.Locale.US, "%.1f GB", size / 1073741824.0);
        if (size >= 1024L * 1024) return String.format(java.util.Locale.US, "%.1f MB", size / 1048576.0);
        if (size >= 1024L) return String.format(java.util.Locale.US, "%d KB", size / 1024);
        return size + " B";
    }

    static String extOf(String url) {
        String base = baseName(url);
        int q = base.indexOf('?');
        if (q >= 0) base = base.substring(0, q);
        int dot = base.lastIndexOf('.');
        return dot >= 0 ? base.substring(dot).toLowerCase() : "";
    }

    static String prefixOf(String url) {
        String base = baseName(url).toUpperCase();
        return base.length() >= 2 ? base.substring(0, 2) : "";
    }

    static String baseName(String url) {
        int q = url.indexOf('?');
        if (q >= 0) url = url.substring(0, q);
        int s = Math.max(url.lastIndexOf('/'), url.lastIndexOf('\\'));
        return s >= 0 ? url.substring(s + 1) : url;
    }

    static boolean isVideoExt(String e) {
        return e.equals(".mp4") || e.equals(".mov") || e.equals(".mts")
                || e.equals(".m2ts") || e.equals(".avi");
    }
}
