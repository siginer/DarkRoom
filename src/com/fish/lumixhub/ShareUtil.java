package com.fish.lumixhub;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import java.io.File;
import java.util.Locale;

/** 本机相册详情的「分享 / 播放视频」：统一走 ShareProvider，不需要 AndroidX。 */
public final class ShareUtil {

    private ShareUtil() { }

    /** 按扩展名判断是不是视频（本机相册与相机相册共用）。 */
    public static boolean isVideoName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.US);
        return n.endsWith(".mp4") || n.endsWith(".mov") || n.endsWith(".m4v")
                || n.endsWith(".mts") || n.endsWith(".m2ts") || n.endsWith(".avi")
                || n.endsWith(".3gp");
    }

    public static String mimeOf(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.US);
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".rw2")) return "image/x-panasonic-rw2";
        if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "video/mp4";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".mts") || n.endsWith(".m2ts")) return "video/mp2t";
        if (n.endsWith(".avi")) return "video/x-msvideo";
        if (n.endsWith(".3gp")) return "video/3gpp";
        return "application/octet-stream";
    }

    public static Uri uriOf(File f) {
        return Uri.parse("content://" + ShareProvider.AUTHORITY + "/f?p=" + Uri.encode(f.getAbsolutePath()));
    }

    public static void share(Activity a, File f) {
        if (a == null || f == null || !f.isFile()) return;
        Uri uri = uriOf(f);
        String mime = mimeOf(f.getName());
        boolean video = isVideoName(f.getName());

        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType(mime);
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.putExtra(Intent.EXTRA_SUBJECT, f.getName());
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newUri(a.getContentResolver(), f.getName(), uri));
        try {
            a.startActivity(Intent.createChooser(send, video ? "分享视频" : "分享照片"));
        } catch (Throwable t) {
            try {
                Intent fallback = new Intent(Intent.ACTION_SEND);
                fallback.setType(mime);
                fallback.putExtra(Intent.EXTRA_STREAM, uri);
                fallback.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                fallback.setClipData(ClipData.newUri(a.getContentResolver(), f.getName(), uri));
                a.startActivity(fallback);
            } catch (Throwable t2) {
                Toast.makeText(a, "没有可用的分享应用", Toast.LENGTH_SHORT).show();
            }
        }
    }

    /** 用系统播放器打开本机视频（走 ShareProvider 授权，避免 file:// 暴露异常）。 */
    public static void openVideo(Activity a, File f) {
        if (a == null || f == null || !f.isFile()) return;
        Uri uri = uriOf(f);
        Intent view = new Intent(Intent.ACTION_VIEW);
        view.setDataAndType(uri, mimeOf(f.getName()));
        view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        view.setClipData(ClipData.newUri(a.getContentResolver(), f.getName(), uri));
        try {
            a.startActivity(view);
        } catch (Throwable t) {
            try {
                a.startActivity(Intent.createChooser(new Intent(view), "播放视频")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            } catch (Throwable t2) {
                Toast.makeText(a, "没有可用的视频播放器", Toast.LENGTH_SHORT).show();
            }
        }
    }
}
