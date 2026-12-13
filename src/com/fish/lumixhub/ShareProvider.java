package com.fish.lumixhub;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;

/**
 * v0.5.32：只读分享用的 ContentProvider。
 *
 * 没有 AndroidX，用不了 FileProvider；但直接把 file:// 丢给系统分享会在 Android 7+
 * 触发 FileUriExposedException。这里用框架自带的 ContentProvider 提供
 * content://com.fish.lumixhub.share/f?p=<路径>，只允许读「外部存储根目录下」的文件。
 */
public final class ShareProvider extends ContentProvider {

    public static final String AUTHORITY = "com.fish.lumixhub.share";

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws java.io.FileNotFoundException {
        if (mode != null && mode.contains("w")) throw new SecurityException("read-only");
        File f = fileOf(uri);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        File f;
        try { f = fileOf(uri); }
        catch (java.io.FileNotFoundException e) { throw new IllegalArgumentException(e); }
        String[] cols = projection != null ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor c = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
            else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
            else row[i] = null;
        }
        c.addRow(row);
        return c;
    }

    @Override public String getType(Uri uri) {
        String n;
        try { n = fileOf(uri).getName().toLowerCase(java.util.Locale.US); }
        catch (java.io.FileNotFoundException e) { return "application/octet-stream"; }
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".rw2")) return "image/x-panasonic-rw2";
        if (n.endsWith(".mp4")) return "video/mp4";
        return "application/octet-stream";
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }

    private File fileOf(Uri uri) throws java.io.FileNotFoundException {
        String p = uri == null ? null : uri.getQueryParameter("p");
        if (p == null || p.isEmpty()) throw new java.io.FileNotFoundException("no path");
        try {
            File root = Environment.getExternalStorageDirectory();
            File f = new File(p).getCanonicalFile();
            if (!f.isFile()) throw new java.io.FileNotFoundException(p);
            String rp = root.getCanonicalPath();
            if (!f.getAbsolutePath().startsWith(rp + File.separator)) {
                throw new SecurityException("outside external storage");
            }
            return f;
        } catch (java.io.IOException e) {
            throw new java.io.FileNotFoundException(p);
        }
    }
}
