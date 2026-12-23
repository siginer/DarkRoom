package com.fish.lumixhub;

import java.io.*;
import java.util.Base64;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/** 归一化坐标下的 1024² 灰度选区。缩放、预览与导出共享同一份采样函数。 */
public final class StudioMask {
    private StudioMask() { }
    public static final int SIDE = 1024, SIZE = SIDE * SIDE;
    public static byte[] blank() { return new byte[SIZE]; }
    public static String pack(byte[] data) throws IOException {
        if (data == null) return "";
        if (data.length != SIZE) throw new IOException("蒙版尺寸错误");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DeflaterOutputStream stream = new DeflaterOutputStream(out)) { stream.write(data); }
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }
    public static byte[] unpack(String s) throws IOException {
        if (s == null || s.isEmpty()) return null;
        if (s.length() > SIZE * 2) throw new IOException("蒙版数据超出范围");
        byte[] raw = blank();
        try (DataInputStream in = new DataInputStream(new InflaterInputStream(
                new ByteArrayInputStream(Base64.getDecoder().decode(s))))) {
            in.readFully(raw);
            if (in.read() != -1) throw new IOException("蒙版数据超出范围");
        } catch (IllegalArgumentException ex) { throw new IOException("蒙版格式不正确", ex); }
        return raw;
    }
    public static float sample(byte[] mask, float x, float y) {
        if (mask == null) return 0;
        x = clip(x) * (SIDE - 1); y = clip(y) * (SIDE - 1);
        int x0 = (int) x, y0 = (int) y, x1 = Math.min(SIDE - 1, x0 + 1), y1 = Math.min(SIDE - 1, y0 + 1);
        float tx = x - x0, ty = y - y0;
        float a = (mask[y0 * SIDE + x0] & 255) * (1 - tx) + (mask[y0 * SIDE + x1] & 255) * tx;
        float b = (mask[y1 * SIDE + x0] & 255) * (1 - tx) + (mask[y1 * SIDE + x1] & 255) * tx;
        return (a + (b - a) * ty) / 255f;
    }
    private static float clip(float x) { return Math.min(1f, Math.max(0, x)); }
    public static void stroke(byte[] mask, float ax, float ay, float bx, float by, float radius,
                              float aspect, float feather, boolean erase) {
        float sx = Math.max(1f, aspect), sy = Math.max(1f, 1 / Math.max(0.01f, aspect));
        float r = Math.max(1.5f, radius * (SIDE - 1));
        ax *= SIDE - 1; ay *= SIDE - 1; bx *= SIDE - 1; by *= SIDE - 1;
        float vx = (bx - ax) * sx, vy = (by - ay) * sy;
        float denom = Math.max(.0001f, vx * vx + vy * vy);
        int left = Math.max(0, (int) (Math.min(ax,bx) - r / sx)), right = Math.min(SIDE-1,(int)(Math.max(ax,bx) + r / sx));
        int top = Math.max(0, (int) (Math.min(ay,by) - r / sy)), bottom = Math.min(SIDE-1,(int)(Math.max(ay,by) + r / sy));
        for (int y=top; y<=bottom; y++) for (int x=left; x<=right; x++) {
            float dx=(x-ax)*sx, dy=(y-ay)*sy;
            float t=clip((dx*vx+dy*vy)/denom);
            dx-=t*vx; dy-=t*vy;
            if (dx*dx+dy*dy > r*r) continue;
            float k=clip((1-(float)Math.sqrt(dx*dx+dy*dy)/r)/Math.max(.01f,feather));
            int value=Math.round(255*k*k*(3-2*k)), idx=y*SIDE+x, old=mask[idx]&255;
            mask[idx]=(byte)(erase ? Math.min(old,255-value) : Math.max(old,value));
        }
    }
    public static void combine(byte[] dest, byte[] other, int op) {
        for(int i=0;i<dest.length;i++) {
            int a=dest[i]&255, b=other[i]&255;
            dest[i]=(byte)(op==1? Math.max(a,b) : op==2? a*(255-b)/255 : op==3? a*b/255 : b);
        }
    }
}
