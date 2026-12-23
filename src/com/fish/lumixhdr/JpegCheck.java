package com.fish.lumixhdr;

import java.io.IOException;
import java.io.InputStream;

/** 流式核对长度、首尾标记，补足 BitmapFactory 对截断 JPEG 的宽松容错。 */
public final class JpegCheck {
    private JpegCheck() { }
    public static void verify(InputStream in, long expected) throws IOException {
        if (expected < 4 || in.read() != 255 || in.read() != 216) throw new IOException("缺少 JPEG 文件头");
        long length = 2;
        int a = -1, b = -1, n;
        byte[] buf = new byte[65536];
        while ((n = in.read(buf)) != -1) {
            if (n == 0) continue;
            length += n;
            a = n > 1 ? buf[n - 2] & 255 : b;
            b = buf[n - 1] & 255;
        }
        if (length != expected || a != 255 || b != 217) throw new IOException("JPEG 不完整");
    }
}
