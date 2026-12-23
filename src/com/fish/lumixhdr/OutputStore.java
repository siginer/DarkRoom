package com.fish.lumixhdr;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.OutputStream;

/**
 * v0.3：输出写盘改走 MediaStore.insert()，成片回读成功后登记所有权。
 *
 * 为什么不再直接 FileOutputStream 写文件：
 *   登记表记的是 Uri + _ID，File 路径在 Android 10+ 已经不是稳定标识；
 *   只有"我自己 insert 出来的 Uri"才能证明这条记录是我写的，
 *   后续的删除才敢按这个 Uri 去 ContentResolver.delete。
 *
 * 流程（API 29+）：
 *   insert(IS_PENDING=1) → 拿到 uri/_id → 写入并回读
 *   → IS_PENDING=0 → 回读 DISPLAY_NAME/_SIZE 后登记
 *   → 返回给调用方写 run-log。
 */
public final class OutputStore {

    public static final int JPEG_QUALITY = 95;

    /** 一次写盘的结果 */
    public static final class Written {
        public Uri uri;                 // 可能为 null（老系统回落 File 写）
        public long id = -1;
        public String name = "";
        public String absPath = "";
        public String relativePath = "";
        public long bytes = 0;
        public boolean registered = false;   // 是否进了登记表（= 将来可被安全删除）
        public boolean mediaStore = false;
        public boolean verified;
    }

    private OutputStore() { }

    /**
     * @param absDir      绝对目录，如 /storage/emulated/0/Pictures/LUMIXLab
     * @param displayName 期望文件名（若已存在会自动加 -2/-3 后缀，不覆盖用户已有文件）
     */
    public static Written writeJpeg(Context ctx, Bitmap bmp, String absDir, String displayName,
                                    String groupKey, int quality) {
        return writeJpeg(ctx, bmp, absDir, displayName, groupKey, quality, null);
    }

    /** 成片必须关闭、校验长度和尾标、重新解码成功；任何失败均不得授权清理源片。 */
    public static Written writeJpeg(Context ctx, Bitmap bmp, String absDir, String displayName,
                                    String groupKey, int quality, File exifSource) {
        final Written w = new Written();
        w.relativePath = toRelativePath(absDir);
        final String name = uniqueName(ctx, w.relativePath, absDir, displayName);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = ctx.getContentResolver();
            Uri uri = null;
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, w.relativePath);
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    long size = encode(bmp, quality, cr.openOutputStream(uri));
                    if (exifSource != null) {
                        try (android.os.ParcelFileDescriptor fd = cr.openFileDescriptor(uri, "rw")) {
                            if (fd == null) throw new java.io.IOException("无法写入拍摄信息");
                            copyExif(exifSource, new android.media.ExifInterface(fd.getFileDescriptor()));
                            size = fd.getStatSize();
                        }
                    }
                    check(cr, uri, null, size, bmp.getWidth(), bmp.getHeight());
                    ContentValues clr = new ContentValues();
                    clr.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    if (cr.update(uri, clr, null, null) != 1) throw new java.io.IOException("无法发布成片");
                    try (Cursor row = cr.query(uri, new String[]{ MediaStore.MediaColumns.DISPLAY_NAME,
                            MediaStore.MediaColumns.SIZE }, null, null, null)) {
                        if (row == null || !row.moveToFirst() || row.getLong(1) != size)
                            throw new java.io.IOException("成片长度不符");
                        w.name = row.getString(0);
                    }
                    if (w.name == null || w.name.isEmpty()) throw new java.io.IOException("文件名不可用");
                    w.uri = uri;
                    w.id = parseId(uri);
                    w.absPath = new File(absDir, w.name).getAbsolutePath();
                    w.bytes = size;
                    w.mediaStore = true;
                    w.verified = true;
                    try {
                        SafeDelete.register(ctx, uri, w.id, w.absPath, w.name, size, groupKey);
                        w.registered = true;
                    } catch (RuntimeException ignored) { }
                    return w;
                }
            } catch (Exception problem) {
                // 只清理本次 insert 的记录。不扩大允许删除的目录。
                if (uri != null) {
                    try { cr.delete(uri, null, null); } catch (Exception ignored) { }
                }
            }
        }
        File destination = new File(absDir, name);
        boolean created = false;
        try {
            if (!destination.createNewFile()) throw new java.io.IOException("文件已存在，请重试");
            created = true;
            long size = encode(bmp, quality, new FileOutputStream(destination));
            if (exifSource != null) {
                copyExif(exifSource, new android.media.ExifInterface(destination.getAbsolutePath()));
                size = destination.length();
            }
            check(null, null, destination, size, bmp.getWidth(), bmp.getHeight());
            w.absPath = destination.getAbsolutePath();
            w.name = destination.getName();
            w.bytes = size;
            w.verified = true;
            try { android.media.MediaScannerConnection.scanFile(ctx, new String[]{w.absPath}, null, null); }
            catch (RuntimeException ignored) { }
            return w;
        } catch (Exception failure) {
            if (created) try { destination.delete(); } catch (RuntimeException ignored) { }
            throw new IllegalStateException("照片写入或回读失败，原片已保留：" + failure.getMessage(), failure);
        }
    }

    private static long encode(Bitmap bmp, int quality, OutputStream os) throws java.io.IOException {
        if (os == null) throw new java.io.IOException("无法打开输出流");
        CountingStream cs = new CountingStream(os);
        try (BufferedOutputStream bos = new BufferedOutputStream(cs, 65536)) {
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos))
                throw new java.io.IOException("JPEG 编码失败");
            bos.flush();
            if (os instanceof FileOutputStream) ((FileOutputStream) os).getFD().sync();
        }
        return cs.count;
    }

    private static java.io.InputStream open(ContentResolver cr, Uri uri, File file) throws java.io.IOException {
        java.io.InputStream in = file == null ? cr.openInputStream(uri) : new java.io.FileInputStream(file);
        if (in == null) throw new java.io.IOException("无法读取成片");
        return in;
    }

    private static void check(ContentResolver cr, Uri uri, File file, long expected, int width, int height)
            throws java.io.IOException {
        try (java.io.InputStream in = open(cr, uri, file)) { JpegCheck.verify(in, expected); }
        android.graphics.BitmapFactory.Options info = new android.graphics.BitmapFactory.Options();
        info.inJustDecodeBounds = true;
        try (java.io.InputStream in = open(cr, uri, file)) { android.graphics.BitmapFactory.decodeStream(in, null, info); }
        if (info.outWidth != width || info.outHeight != height) throw new java.io.IOException("成片尺寸不符");
        info.inJustDecodeBounds = false;
        info.inSampleSize = 1;
        while (Math.max(width,height) / info.inSampleSize > 768) info.inSampleSize *= 2;
        try (java.io.InputStream in = open(cr, uri, file)) {
            Bitmap thumb = android.graphics.BitmapFactory.decodeStream(in, null, info);
            if (thumb == null) throw new java.io.IOException("成片解码失败");
            thumb.recycle();
        }
    }

    // 仅白名单中的拍摄参数，禁止复制 GPS、序列号、旧缩略图与旋转方向。
    private static void copyExif(File source, android.media.ExifInterface dst) throws java.io.IOException {
        android.media.ExifInterface src = new android.media.ExifInterface(source.getAbsolutePath());
        for (String tag : new String[]{"DateTimeOriginal", "DateTimeDigitized", "DateTime", "Make", "Model",
                "LensModel", "FocalLength", "FNumber", "ExposureTime", "ISOSpeedRatings", "ExposureBiasValue",
                "WhiteBalance", "Flash", "MeteringMode", "FocalLengthIn35mmFilm"}) {
            String value = src.getAttribute(tag);
            if (value != null) dst.setAttribute(tag, value);
        }
        dst.setAttribute("Orientation", "1");
        dst.saveAttributes();
    }

    // ---------------------------------------------------------------

    /** /storage/emulated/0/Pictures/LUMIXLab → Pictures/LUMIXLab/ */
    static String toRelativePath(String absDir) {
        String root = Environment.getExternalStorageDirectory().getAbsolutePath();
        String p = absDir;
        if (p.startsWith(root)) {
            p = p.substring(root.length());
        }
        while (p.startsWith("/")) p = p.substring(1);
        if (!p.isEmpty() && !p.endsWith("/")) p = p + "/";
        return p;
    }

    /** 不覆盖已有文件：P1090434-HDR.jpg 占用就用 P1090434-HDR-2.jpg */
    static String uniqueName(Context ctx, String relativePath, String absDir, String desired) {
        if (!taken(ctx, relativePath, absDir, desired)) return desired;
        String base = desired;
        String ext = "";
        int dot = desired.lastIndexOf('.');
        if (dot > 0) { base = desired.substring(0, dot); ext = desired.substring(dot); }
        for (int i = 2; i < 1000; i++) {
            String cand = base + "-" + i + ext;
            if (!taken(ctx, relativePath, absDir, cand)) return cand;
        }
        return base + "-" + System.currentTimeMillis() + ext;
    }

    private static boolean taken(Context ctx, String relativePath, String absDir, String name) {
        try {
            if (new File(absDir, name).exists()) return true;
        } catch (Throwable ignored) { }
        Cursor cur = null;
        try {
            cur = ctx.getContentResolver().query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.RELATIVE_PATH + "=? AND "
                            + MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                    new String[]{relativePath, name}, null);
            return cur != null && cur.moveToFirst();
        } catch (Throwable t) {
            return false;
        } finally {
            if (cur != null) try { cur.close(); } catch (Throwable ignored) { }
        }
    }

    static long parseId(Uri uri) {
        try {
            return Long.parseLong(uri.getLastPathSegment());
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 计数输出流：拿到真实写入字节数（_SIZE 查询失败时的兜底） */
    static final class CountingStream extends FilterOutputStream {
        long count = 0;

        CountingStream(OutputStream out) {
            super(out);
        }

        @Override public void write(int b) throws java.io.IOException {
            out.write(b);
            count++;
        }

        @Override public void write(byte[] b, int off, int len) throws java.io.IOException {
            out.write(b, off, len);
            count += len;
        }

        @Override public void close() throws java.io.IOException {
            out.close();
        }
    }
}
