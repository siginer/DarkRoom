package com.fish.lumixhub;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import java.io.File;

/** v0.5.32：本机相册详情的「分享」（走 ShareProvider，不需要 AndroidX）。 */
public final class ShareUtil {

    private ShareUtil() { }

    public static void share(Activity a, File f) {
        if (a == null || f == null || !f.isFile()) return;
        Uri uri = Uri.parse("content://" + ShareProvider.AUTHORITY + "/f?p=" + Uri.encode(f.getAbsolutePath()));
        String mime;
        String n = f.getName().toLowerCase(java.util.Locale.US);
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) mime = "image/jpeg";
        else if (n.endsWith(".png")) mime = "image/png";
        else if (n.endsWith(".mp4")) mime = "video/mp4";
        else mime = "application/octet-stream";

        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType(mime);
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.putExtra(Intent.EXTRA_SUBJECT, f.getName());
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        send.setClipData(ClipData.newUri(a.getContentResolver(), f.getName(), uri));
        try {
            a.startActivity(Intent.createChooser(send, "分享照片"));
        } catch (Throwable t) {
            try {
                Intent fallback = new Intent(Intent.ACTION_SEND);
                fallback.setType(mime);
                fallback.putExtra(Intent.EXTRA_STREAM, uri);
                fallback.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                a.startActivity(fallback);
            } catch (Throwable t2) {
                Toast.makeText(a, "没有可用的分享应用", Toast.LENGTH_SHORT).show();
            }
        }
    }
}
