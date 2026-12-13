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
 * v0.3：输出写盘改走 MediaStore.insert()，拿到 Uri 立刻登记所有权。
 *
 * 为什么不再直接 FileOutputStream 写文件：
 *   登记表记的是 Uri + _ID，File 路径在 Android 10+ 已经不是稳定标识；
 *   只有"我自己 insert 出来的 Uri"才能证明这条记录是我写的，
 *   后续的删除才敢按这个 Uri 去 ContentResolver.delete。
 *
 * 流程（API 29+）：
 *   insert(IS_PENDING=1) → 拿到 uri/_id → 立刻 SafeDelete.register()
 *   → 写字节 → IS_PENDING=0 → 回读 DISPLAY_NAME/_SIZE 修正登记表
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
    }

    private OutputStore() { }

    /**
     * @param absDir      绝对目录，如 /storage/emulated/0/Pictures/LUMIXLab
     * @param displayName 期望文件名（若已存在会自动加 -2/-3 后缀，不覆盖用户已有文件）
     */
    public static Written writeJpeg(Context ctx, Bitmap bmp, String absDir, String displayName,
                                    String groupKey, int quality) {
        Written w = new Written();
        w.relativePath = toRelativePath(absDir);
        String name = uniqueName(ctx, w.relativePath, absDir, displayName);
        w.name = name;

        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentResolver cr = ctx.getContentResolver();
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, w.relativePath);
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);

                if (uri != null) {
                    long id = parseId(uri);
                    // ★★ 记名：insert 一返回就登记，写字节之前就完成，失败也留在表里
                    SafeDelete.register(ctx, uri, id, new File(absDir, name).getAbsolutePath(),
                            name, 0, groupKey);
                    w.registered = true;
                    w.uri = uri;
                    w.id = id;
                    w.mediaStore = true;

                    OutputStream os = cr.openOutputStream(uri);
                    CountingStream cs = new CountingStream(os);
                    BufferedOutputStream bos = new BufferedOutputStream(cs, 1 << 16);
                    try {
                        if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)) {
                            throw new java.io.IOException("Bitmap.compress 返回 false");
                        }
                        bos.flush();
                    } finally {
                        try { bos.close(); } catch (Throwable ignored) { }
                    }
                    w.bytes = cs.count;

                    ContentValues clr = new ContentValues();
                    clr.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    cr.update(uri, clr, null, null);

                    // 回读真实落盘名/大小（MediaStore 可能改名）
                    Cursor cur = null;
                    try {
                        cur = cr.query(uri, new String[]{
                                MediaStore.MediaColumns.DISPLAY_NAME,
                                MediaStore.MediaColumns.SIZE}, null, null, null);
                        if (cur != null && cur.moveToFirst()) {
                            String fn = cur.getString(0);
                            if (fn != null && !fn.isEmpty()) name = fn;
                            long size = cur.getLong(1);
                            if (size > 0) w.bytes = size;
                        }
                    } finally {
                        if (cur != null) try { cur.close(); } catch (Throwable ignored) { }
                    }
                    w.name = name;
                    w.absPath = new File(absDir, name).getAbsolutePath();
                    SafeDelete.updateBytes(ctx, uri, w.bytes);
                    return w;
                }
            } catch (Throwable t) {
                // 落到下面的文件直写；此时没有 Uri，登记表里也不会出现这条
                w.mediaStore = false;
            }
            if (w.uri != null) {
                // 已 insert 但写失败：把自己这条 pending 记录收掉（本函数自己 insert 的，不经过门禁）
                try { ctx.getContentResolver().delete(w.uri, null, null); } catch (Throwable ignored) { }
                w.uri = null;
                w.registered = false;
                w.id = -1;
            }
        }

        // ---- 回落：直接写文件（API 28 及以下，或 MediaStore 不可用）----
        File out = new File(absDir, name);
        try {
            FileOutputStream fos = new FileOutputStream(out);
            CountingStream cs = new CountingStream(fos);
            BufferedOutputStream bos = new BufferedOutputStream(cs, 1 << 16);
            try {
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos);
                bos.flush();
            } finally {
                try { bos.close(); } catch (Throwable ignored) { }
            }
            w.absPath = out.getAbsolutePath();
            w.name = out.getName();
            w.bytes = cs.count;
            w.registered = false;
        } catch (Throwable t) {
            w.absPath = out.getAbsolutePath();
        }
        return w;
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
