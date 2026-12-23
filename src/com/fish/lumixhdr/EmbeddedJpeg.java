package com.fish.lumixhdr;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;

import java.io.File;
import java.io.RandomAccessFile;

/**
 * 从松下 RW2 里取出内嵌的 JPEG 预览。
 *
 * 为什么这么做（而不是解 RAW 的 Bayer 数据）：
 *   RW2 文件里塞了 5 张 JPEG，其中最大一张是全尺寸 6000x4000，
 *   内容跟相机直出的 JPG 完全一致（实测纯白比例/均值都相同）。
 *   所以只要把这段字节抠出来交给 BitmapFactory 就行 ——
 *   不需要 libraw、不需要 NDK，纯 Java 搞定。
 *
 * 需要注意：内嵌预览没有自己的 Orientation 标记，是按传感器原始方向存的，
 * 要拿 RW2 主 IFD 的 0x0112 手动旋转（S9 竖拍时是 8 = 需要逆时针 90°）。
 */
public final class EmbeddedJpeg {

    /** 取 RW2 里最大的一张内嵌 JPEG 的原始字节；如果是 JPG 文件则取它本身 */
    public static byte[] extract(File f) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            long len = raf.length();

            // 相机设成只传 JPG 时，文件本身就是一个完整 JPEG，不存在"内嵌预览"。
            // 直接整份读出来 —— 下面那套扫描只读前 40% 的逻辑对它不成立
            //（JPEG 的结束标记在文件末尾，压根扫不到）。
            String nm = f.getName().toUpperCase();
            if (nm.endsWith(".JPG") || nm.endsWith(".JPEG")) {
                if (len <= 0 || len > 60L * 1024 * 1024) return null;
                byte[] all = new byte[(int) len];
                raf.readFully(all);
                return all;
            }
            // 全尺寸预览通常在文件前半部分；整文件读内存风险大，分块扫
            int chunk = 4 * 1024 * 1024;
            long bestStart = -1, bestEnd = -1;
            long bestSize = 0;

            // 简化策略：预览在文件前 40% 内（实测 21MB 的文件里在 293KB 处）
            long scanTo = Math.min(len, Math.max(chunk, (long) (len * 0.4)));
            byte[] buf = new byte[(int) Math.min(scanTo, 24L * 1024 * 1024)];
            raf.seek(0);
            raf.readFully(buf);

            int i = 0;
            while (true) {
                int soi = indexOfJpegSoi(buf, i);
                if (soi < 0) break;
                int eoi = indexOfEoi(buf, soi + 3);
                if (eoi < 0) break;
                long size = eoi + 2 - soi;
                if (size > bestSize) {
                    bestSize = size;
                    bestStart = soi;
                    bestEnd = eoi + 2;
                }
                i = soi + 3;
            }

            if (bestStart < 0 || bestSize < 64 * 1024) return null;   // 太小的不要
            byte[] out = new byte[(int) bestSize];
            System.arraycopy(buf, (int) bestStart, out, 0, (int) bestSize);
            return out;
        } catch (Throwable t) {
            return null;
        } finally {
            if (raf != null) try { raf.close(); } catch (Throwable ignored) { }
        }
    }

    /**
     * 提取并按 RW2 的 Orientation 转正。
     *
     * longSide：目标长边。解码时就按 2 的幂降采样（inSampleSize），
     * 不要先解 24MP 再缩 —— 软件旋转 24MP 位图实测要 1.2 秒，缩到 2000x3000 后快 4 倍。
     */
    public static Bitmap extractBitmap(File rw2, int orientation, int longSide) {
        byte[] jpg = extract(rw2);
        if (jpg == null) return null;

        BitmapFactory.Options opt = new BitmapFactory.Options();
        opt.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpg, 0, jpg.length, opt);
        int mx = Math.max(opt.outWidth, opt.outHeight);
        int sample = 1;
        while (longSide > 0 && mx / (sample * 2) >= longSide) sample *= 2;
        opt.inJustDecodeBounds = false;
        opt.inSampleSize = sample;
        opt.inPreferredConfig = Bitmap.Config.ARGB_8888;

        Bitmap bm = BitmapFactory.decodeByteArray(jpg, 0, jpg.length, opt);
        if (bm == null) return null;

        Bitmap rot = applyOrientation(bm, orientation);

        // 旋转后如果还比目标大，再缩一次（等比）
        if (longSide > 0 && Math.max(rot.getWidth(), rot.getHeight()) > longSide * 1.15f) {
            float k = (float) longSide / Math.max(rot.getWidth(), rot.getHeight());
            int nw = Math.max(2, Math.round(rot.getWidth() * k));
            int nh = Math.max(2, Math.round(rot.getHeight() * k));
            Bitmap sc = Bitmap.createScaledBitmap(rot, nw, nh, true);
            if (sc != rot) rot.recycle();
            rot = sc;
        }
        return rot;
    }

    /** EXIF Orientation → 旋转变换 */
    public static Bitmap applyOrientation(Bitmap src, int orientation) {
        if (orientation <= 1 || orientation > 8) return src;
        Matrix m = new Matrix();
        switch (orientation) {
            case 2: m.postScale(-1, 1); break;          // 水平翻转
            case 3: m.postRotate(180); break;
            case 4: m.postScale(1, -1); break;          // 垂直翻转
            case 5: m.postRotate(90); m.postScale(-1, 1); break;
            case 6: m.postRotate(90); break;            // 需要顺时针 90
            case 7: m.postRotate(-90); m.postScale(-1, 1); break;
            case 8: m.postRotate(-90); break;           // 需要逆时针 90（S9 竖拍就是这个）
            default: return src;
        }
        try {
            Bitmap out = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, true);
            if (out != src) src.recycle();
            return out;
        } catch (Throwable t) {
            return src;
        }
    }

    // ---------------- 扫描辅助 ----------------

    private static int indexOfJpegSoi(byte[] b, int from) {
        for (int i = Math.max(0, from); i + 3 < b.length; i++) {
            if ((b[i] & 0xFF) == 0xFF && (b[i + 1] & 0xFF) == 0xD8 && (b[i + 2] & 0xFF) == 0xFF) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfEoi(byte[] b, int from) {
        for (int i = Math.max(0, from); i + 1 < b.length; i++) {
            if ((b[i] & 0xFF) == 0xFF && (b[i + 1] & 0xFF) == 0xD9) return i;
        }
        return -1;
    }
}
