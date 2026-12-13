package com.fish.lumixhdr;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.Set;

/**
 * 验收/调试专用：模拟「相机把新拍的包围曝光照片传到手机」。
 *
 * ── 为什么需要这个类 ─────────────────────────────────────────────
 * 验收「合成后删除手机里的原片」时必须让被删文件的 MediaStore owner 是 Lab 自己：
 *   · 真实相机传输：Lab 用 ContentResolver.insert() 把照片写进 Pictures/LUMIXLab，
 *     MediaStore 里 owner_package_name = com.panasonic.jp.lumixlab → Lab 有权删除。
 *   · adb push 出来的文件：MediaProvider 扫描后 owner 是 com.android.shell，
 *     Lab（只有 READ_EXTERNAL_STORAGE，没有 MANAGE_EXTERNAL_STORAGE）删不了，
 *     这样测出来的「删除失败」是权限问题，不是功能问题，测不出真实行为。
 * 所以验收时用这个 Hook 走和真实传输**完全相同**的写入路径（MediaStore.insert，
 * 以 Lab 身份），再让 HdrBoot 正常扫描 / 合成 / 删除。
 *
 * ── 触发条件（用户正常使用时零影响）────────────────────────────
 *   /sdcard/fish_hdr_import/ 目录存在，且里面有 .RW2/.JPG/.JPEG 文件时，
 *   下一轮检测先把这些文件按原名复制进 Pictures/LUMIXLab/（目标同名已存在就跳过），
 *   然后照常走 HdrBoot 的扫描/分组/合成/删除。
 *   没有这个目录（默认情况）时本类什么都不做。
 *
 * ── 验收完怎么关掉 ───────────────────────────────────────────
 *   把 /sdcard/fish_hdr_import 删掉即可；本类只由 HdrBoot.checkOnce() 调用。
 */
public final class TransferSim {

    private static final String TAG = "LumixHdr";
    private static final String IN_DIR_NAME = "fish_hdr_import";
    private static final String DEST_REL = "Pictures/LUMIXLab/";

    /** 本次进程里已经处理过的文件名（避免每 8 秒重复导入） */
    private static final Set<String> done = new HashSet<>();
    private static long lastCheckAt = 0;

    private TransferSim() { }

    /** HdrBoot 每轮检测前调用；没有 /sdcard/fish_hdr_import 时直接返回 */
    public static synchronized void maybeImport(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < 29) return;
        long now = System.currentTimeMillis();
        if (now - lastCheckAt < 2000) return;
        lastCheckAt = now;
        try {
            File in = new File(Environment.getExternalStorageDirectory(), IN_DIR_NAME);
            if (!in.isDirectory()) return;
            File[] fs = in.listFiles();
            if (fs == null || fs.length == 0) return;
            for (File f : fs) {
                if (f == null || !f.isFile()) continue;
                String up = f.getName().toUpperCase();
                if (!up.endsWith(".RW2") && !up.endsWith(".JPG") && !up.endsWith(".JPEG")) continue;
                if (done.contains(f.getName())) continue;
                if (importOne(ctx, f)) done.add(f.getName());
            }
        } catch (Throwable t) {
            log("测试导入异常: " + t);
        }
    }

    /** 按原名 + 原字节，用 MediaStore.insert() 以 Lab 身份写进 Pictures/LUMIXLab/ */
    private static boolean importOne(Context ctx, File src) {
        String name = src.getName();
        File dir = new File(Environment.getExternalStorageDirectory(), "Pictures/LUMIXLab");
        if (new File(dir, name).exists()) {
            log("测试导入跳过（目标已存在）: " + name);
            return true;
        }
        Uri uri = null;
        ContentResolver cr = ctx.getContentResolver();
        try {
            long size = src.length();
            String mime = name.toUpperCase().endsWith(".RW2") ? "image/x-panasonic-rw2" : "image/jpeg";
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, DEST_REL);
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) {
                log("测试导入失败（insert 返回 null）: " + name);
                return false;
            }
            InputStream in = new BufferedInputStream(new FileInputStream(src), 1 << 16);
            OutputStream out = new BufferedOutputStream(cr.openOutputStream(uri), 1 << 16);
            long total = 0;
            try {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    total += n;
                }
                out.flush();
            } finally {
                try { out.close(); } catch (Throwable ignored) { }
                try { in.close(); } catch (Throwable ignored) { }
            }
            ContentValues clr = new ContentValues();
            clr.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, clr, null, null);
            log("测试导入成功（模拟相机传输）: " + name + " ← " + size + " B → " + uri
                    + "（owner=Lab，可被本 App 删除）");
            JSONObject o = new JSONObject();
            RunLog.p(o, "name", name);
            RunLog.p(o, "bytes", total);
            RunLog.p(o, "src", src.getAbsolutePath());
            RunLog.p(o, "uri", uri.toString());
            RunLog.p(o, "dest", DEST_REL + name);
            RunLog.appendEvent(ctx, "test_import", o);
            return true;
        } catch (Throwable t) {
            log("测试导入失败 " + name + ": " + t);
            // 收掉自己刚 insert 的半成品（本函数自己 insert 的，不经过门禁）
            if (uri != null) {
                try { cr.delete(uri, null, null); } catch (Throwable ignored) { }
            }
            return false;
        }
    }

    private static void log(String msg) {
        try { android.util.Log.i(TAG, msg); } catch (Throwable ignored) { }
    }
}
