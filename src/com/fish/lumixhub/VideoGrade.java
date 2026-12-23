package com.fish.lumixhub;

/**
 * 基础调色的数学（纯 Java，不依赖 android.*，可以脱离设备单测）。
 *
 * <p>视频剪辑页的预览（CPU 逐像素）和导出（OpenGL 着色器）必须颜色一致，
 * 所以公式只在这里定义一份：着色器按这里的顺序与系数逐项实现，
 * 改系数时两边要一起改。</p>
 *
 * <p>处理顺序（全部在 0..1 的显示值上做，最后 clamp）：</p>
 * <ol>
 *   <li>线性化（gamma 2.2）→ 曝光增益（EV = exposure/100 × 1.5）→ 白平衡（R/B 随色温、G 随色调）</li>
 *   <li>回到伽马空间（pow 1/2.2）</li>
 *   <li>对比度：绕 0.5 缩放，系数 1 + 0.6 × contrast/100</li>
 *   <li>阴影 / 高光：按亮度遮罩加偏移，系数 0.35（阴影只抬暗部，高光只压亮部）</li>
 *   <li>饱和度：绕亮度缩放，系数 1 + saturation/100</li>
 * </ol>
 * <p>LUT 在这之后套用：对调色后的颜色查表，再按强度与调色结果混合。</p>
 */
public final class VideoGrade {

    /** 七项调色参数，取值 -100..100，0 = 不动。 */
    public static final class Params {
        public int exposure;
        public int contrast;
        public int highlights;
        public int shadows;
        public int saturation;
        public int temperature;
        public int tint;
        int[][] curves;
        float[][] points;
        int[][] wheels=new int[3][2],hsl=new int[8][3];
        public boolean advanced(){
            if(GradeZones.active(wheels) || GradeZones.active(hsl))return true;
            if(curves!=null)for(int[] c:curves)if(c!=null && !CurveLut.isIdentity(c))return true;
            return false;
        }

        public boolean isNeutral() {
            return exposure == 0 && contrast == 0 && highlights == 0 && shadows == 0
                    && saturation == 0 && temperature == 0 && tint == 0 && !advanced();
        }

        public void reset() {
            exposure = 0;
            contrast = 0;
            highlights = 0;
            shadows = 0;
            saturation = 0;
            temperature = 0;
            tint = 0; curves=null;points=null;wheels=new int[3][2];hsl=new int[8][3];
        }

        public Params copy() {
            Params p = new Params();
            p.exposure = exposure;
            p.contrast = contrast;
            p.highlights = highlights;
            p.shadows = shadows;
            p.saturation = saturation;
            p.temperature = temperature;
            p.tint = tint;
            if(curves!=null){p.curves=new int[curves.length][];for(int i=0;i<curves.length;i++)if(curves[i]!=null)p.curves[i]=curves[i].clone();}
            if(points!=null){p.points=new float[points.length][];for(int i=0;i<points.length;i++)if(points[i]!=null)p.points[i]=points[i].clone();}
            for(int i=0;i<3;i++)p.wheels[i]=wheels[i].clone();
            for(int i=0;i<8;i++)p.hsl[i]=hsl[i].clone();
            return p;
        }
    }

    private static final float GAMMA = 2.2f;
    private static final float INV_GAMMA = 1f / GAMMA;
    /** 曝光滑杆满格对应的 EV。 */
    private static final float EXPOSURE_EV = 1.5f;
    /** 色温滑杆满格对 R / B 的增益偏移。 */
    private static final float WB_TEMP = 0.25f;
    /** 色调滑杆满格对 G 的增益偏移。 */
    private static final float WB_TINT = 0.20f;
    /** 对比度滑杆满格对「绕 0.5 缩放」系数的偏移。 */
    private static final float CONTRAST = 0.6f;
    /** 阴影 / 高光滑杆满格的偏移量。 */
    private static final float TONE = 0.35f;

    private static final float LR = 0.2126f;
    private static final float LG = 0.7152f;
    private static final float LB = 0.0722f;

    private VideoGrade() { }

    /**
     * 单像素调色：{@code rgb} 长度 3、取值 0..1，调用后原地写回（已 clamp 到 0..1）。
     *
     * <p>着色器必须与这里逐项一致。</p>
     */
    public static void grade(float[] rgb, Params p) {
        float r = clamp01(rgb[0]);
        float g = clamp01(rgb[1]);
        float b = clamp01(rgb[2]);

        // ① 线性光下做曝光与白平衡
        float gain = (float) Math.pow(2.0, p.exposure / 100f * EXPOSURE_EV);
        float lr = (float) Math.pow(r, GAMMA) * gain;
        float lg = (float) Math.pow(g, GAMMA) * gain;
        float lb = (float) Math.pow(b, GAMMA) * gain;

        float t = p.temperature / 100f;
        float ti = p.tint / 100f;
        lr *= 1f + WB_TEMP * t;
        lb *= 1f - WB_TEMP * t;
        lg *= 1f - WB_TINT * ti;

        // ② 回到伽马空间
        r = (float) Math.pow(Math.max(lr, 0f), INV_GAMMA);
        g = (float) Math.pow(Math.max(lg, 0f), INV_GAMMA);
        b = (float) Math.pow(Math.max(lb, 0f), INV_GAMMA);

        // ③ 对比度：绕 0.5 缩放
        float cf = 1f + CONTRAST * (p.contrast / 100f);
        r = (r - 0.5f) * cf + 0.5f;
        g = (g - 0.5f) * cf + 0.5f;
        b = (b - 0.5f) * cf + 0.5f;

        // ④ 阴影 / 高光：按亮度遮罩加偏移（暗部只受阴影影响，亮部只受高光影响）
        float y = clamp01(LR * r + LG * g + LB * b);
        float ms = (1f - y) * (1f - y);
        float mh = y * y;
        float delta = TONE * (p.shadows / 100f) * ms - TONE * (p.highlights / 100f) * mh;
        r += delta;
        g += delta;
        b += delta;

        // ⑤ 饱和度：绕亮度缩放
        float y2 = LR * r + LG * g + LB * b;
        float sf = 1f + (p.saturation / 100f);
        r = y2 + (r - y2) * sf;
        g = y2 + (g - y2) * sf;
        b = y2 + (b - y2) * sf;

        rgb[0] = clamp01(r);
        rgb[1] = clamp01(g);
        rgb[2] = clamp01(b);
        if(p.advanced()) {
            GradeZones.wheels(rgb,p.wheels); GradeZones.hsl(rgb,p.hsl);
            for(int ch=0;ch<3;ch++){
                float k=clamp01(rgb[ch]);
                if(p.curves!=null) { k=curve(p.curves[0],k); k=curve(p.curves[ch+1],k); }
                rgb[ch]=k;
            }
        }
    }

    /** 整图调色（原地改 px，alpha 原样保留）；参数全 0 时直接返回。 */
    public static void apply(int[] px, int w, Params p) {
        if (px == null || px.length == 0 || w <= 0 || p == null || p.isNeutral()) return;
        applyRows(px, w, 0, px.length / w, p);
    }

    /** 按行分段调色，调用方可以边算边报进度。 */
    public static void applyRows(int[] px, int w, int y0, int y1, Params p) {
        if (px == null || p == null || w <= 0 || px.length < w) return;
        final int h = px.length / w;
        if (y0 < 0) y0 = 0;
        if (y1 > h) y1 = h;
        if (y0 >= y1) return;
        final float[] c = new float[3];
        for (int y = y0; y < y1; y++) {
            final int row = y * w;
            for (int x = 0; x < w; x++) {
                final int v = px[row + x];
                c[0] = ((v >> 16) & 0xFF) / 255f;
                c[1] = ((v >> 8) & 0xFF) / 255f;
                c[2] = (v & 0xFF) / 255f;
                grade(c, p);
                px[row + x] = (v & 0xFF000000)
                        | (to8(c[0]) << 16) | (to8(c[1]) << 8) | to8(c[2]);
            }
        }
    }

    private static float curve(int[] lut,float input){
        if(lut==null)return input;float x=input*255f;int a=(int)x,b=Math.min(255,a+1);
        return (lut[a]+(lut[b]-lut[a])*(x-a))/255f;
    }
    private static float clamp01(float v) {
        if (Float.isNaN(v)) return 0f;
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static int to8(float v) {
        int i = Math.round(clamp01(v) * 255f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }
}
