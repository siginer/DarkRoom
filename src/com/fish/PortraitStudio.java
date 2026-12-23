package com.fish;

import android.graphics.Bitmap;
import com.fish.lumixhdr.Makeup;
import com.fish.lumixhdr.SkinTone;
import com.fish.lumixhdr.SlimFit;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;

/** 按原片归一化的局部历史。保护、修复、加深减淡均不写入批量默认值。 */
public final class PortraitStudio {
    static final int HEAL=1,PROTECT=2,LIGHTEN=3,DARKEN=4,LIQUIFY=5;
    static final int TEXTURE=0,PERSON=1,BACK=2,RIM=3,TEMP=4,EYE=5,SOFT=6,FLOW=7;
    final int[] settings=new int[8];
    final ArrayList<float[]> points=new ArrayList<>();
    /** 手动液化笔迹：{nx, ny, 位移dx/宽, 位移dy/高, 作用半径/短边} */
    final ArrayList<float[]> warp=new ArrayList<>();
    /** 旧版「只处理这一张脸」的落点锚点（老项目兼容；新流程选脸 = 选编辑对象，不再写这里） */
    float faceX=-1,faceY=-1;

    /** 单脸独立设置可覆盖的参数个数：皮肤 6 + 面部塑形 7（P_SMOOTH..P_CONTOUR） */
    public static final int FACE_VALS = BeautyPage.P_CONTOUR + 1;

    /**
     * 一张人脸的独立美颜设置。锚点是「归一化脸框」（0..1，相对整图宽高）：
     * 预览 1440 与导出 1600 的检测顺序 / 大小会有出入，靠框重合度一对一匹配到同一个人，
     * 匹配不上就不套用（不会把这张脸的参数套给别的脸）。
     */
    public static final class FaceSet {
        public float nx, ny, nw, nh;            // 归一化中心 + 宽高
        public final int[] vals = new int[FACE_VALS];
        public final int[] makeup = new int[Makeup.COUNT];
        public final int[] tone = new int[SkinTone.COUNT];
        public int texture, flow;
        /** 人工纠正的性别：-1 未指定（用自动识别）/ 0 女 / 1 男 */
        public int gender = -1;
        /** true = 这张脸有独立的皮肤/塑形/肤色/化妆/纹理/流畅覆盖；false = 只做了性别纠正，参数仍跟随全局 */
        public boolean overrides = false;
        FaceSet copy() {
            FaceSet f = new FaceSet();
            f.nx = nx; f.ny = ny; f.nw = nw; f.nh = nh;
            System.arraycopy(vals, 0, f.vals, 0, vals.length);
            System.arraycopy(makeup, 0, f.makeup, 0, makeup.length);
            System.arraycopy(tone, 0, f.tone, 0, tone.length);
            f.texture = texture; f.flow = flow; f.gender = gender; f.overrides = overrides;
            return f;
        }
    }
    final ArrayList<FaceSet> faceSets = new ArrayList<>();

    static float[] normBox(SlimFit.Geom g, int W, int H) {
        if (g == null || W <= 0 || H <= 0) return null;
        float x0 = g.bx, y0 = g.by, x1 = g.bx + g.bw, y1 = g.by + g.bh;
        if (!(g.bw > 1f) || !(g.bh > 1f)) {
            float hw = Math.max(4f, g.fw * 0.5f), hh = Math.max(4f, g.fh * 1.45f);
            x0 = g.cx - hw; x1 = g.cx + hw;
            y0 = g.cy - hh * 0.48f; y1 = y0 + hh * 2f;
        }
        float nx0 = Math.max(0f, Math.min(1f, x0 / W)), ny0 = Math.max(0f, Math.min(1f, y0 / H));
        float nx1 = Math.max(0f, Math.min(1f, x1 / W)), ny1 = Math.max(0f, Math.min(1f, y1 / H));
        if (nx1 - nx0 < 0.005f || ny1 - ny0 < 0.005f) return null;
        return new float[]{(nx0 + nx1) * 0.5f, (ny0 + ny1) * 0.5f, nx1 - nx0, ny1 - ny0};
    }
    static float overlap(FaceSet fs, float cx, float cy, float w, float h) {
        float ax0 = fs.nx - fs.nw * 0.5f, ay0 = fs.ny - fs.nh * 0.5f;
        float ax1 = fs.nx + fs.nw * 0.5f, ay1 = fs.ny + fs.nh * 0.5f;
        float bx0 = cx - w * 0.5f, by0 = cy - h * 0.5f, bx1 = cx + w * 0.5f, by1 = cy + h * 0.5f;
        float ix = Math.min(ax1, bx1) - Math.max(ax0, bx0), iy = Math.min(ay1, by1) - Math.max(ay0, by0);
        if (ix <= 0f || iy <= 0f) return 0f;
        float inter = ix * iy, uni = fs.nw * fs.nh + w * h - inter;
        return uni <= 0f ? 0f : inter / uni;
    }
    /** 按归一化框重合度找唯一匹配的脸（IoU >= 0.45）；找不到返回 null。 */
    FaceSet findFace(SlimFit.Geom g, int W, int H) {
        float[] b = normBox(g, W, H);
        if (b == null) return null;
        FaceSet best = null; float bestIoU = 0.45f;
        for (FaceSet fs : faceSets) {
            float s = overlap(fs, b[0], b[1], b[2], b[3]);
            if (s > bestIoU) { bestIoU = s; best = fs; }
        }
        return best;
    }
    /** 一对一给检测到的每张脸匹配独立设置；同一套设置不会分给两张脸。 */
    public FaceSet[] resolve(java.util.List<SlimFit.Geom> geoms, int W, int H) {
        if (geoms == null) return new FaceSet[0];
        FaceSet[] out = new FaceSet[geoms.size()];
        boolean[] used = new boolean[faceSets.size()];
        for (int i = 0; i < geoms.size(); i++) {
            float[] b = normBox(geoms.get(i), W, H);
            if (b == null) continue;
            int bj = -1; float best = 0.45f;
            for (int j = 0; j < faceSets.size(); j++) {
                if (used[j]) continue;
                float s = overlap(faceSets.get(j), b[0], b[1], b[2], b[3]);
                if (s > best) { best = s; bj = j; }
            }
            if (bj >= 0) { out[i] = faceSets.get(bj); used[bj] = true; }
        }
        return out;
    }
    /** 找到或新建一张脸的独立设置（用于当前编辑对象 / 性别纠正）。 */
    FaceSet ensureFace(SlimFit.Geom g, int W, int H) {
        FaceSet fs = findFace(g, W, H);
        if (fs != null) return fs;
        float[] b = normBox(g, W, H);
        if (b == null) return null;
        FaceSet n = new FaceSet();
        n.nx = b[0]; n.ny = b[1]; n.nw = b[2]; n.nh = b[3];
        faceSets.add(n);
        return n;
    }
    /** 旧版配方（用落点锚点只修一张脸）：在全部检出里找离落点最近的一张；没有返回 -1。 */
    int legacyAnchorPick(java.util.List<SlimFit.Geom> geoms, int W, int H) {
        if (faceX < 0f || faceY < 0f || geoms == null || geoms.isEmpty()) return -1;
        int bi = -1; float best = 1.2f;
        for (int i = 0; i < geoms.size(); i++) {
            SlimFit.Geom g = geoms.get(i);
            if (g == null) continue;
            float dx = (faceX * W - g.cx) / Math.max(1f, g.bw > 1f ? g.bw : g.fw);
            float dy = (faceY * H - g.cy) / Math.max(1f, g.bh > 1f ? g.bh : g.fh * 1.45f);
            float d = dx * dx + dy * dy;
            if (d < best) { best = d; bi = i; }
        }
        return bi;
    }
    boolean legacyOnly() { return faceX >= 0f && faceY >= 0f && faceSets.isEmpty(); }

    public static PortraitStudio batch(String s) {
        try {PortraitStudio p=read(new JSONObject(s));p.points.clear();p.warp.clear();p.faceX=p.faceY=-1;p.faceSets.clear();return p;}
        catch(Exception ignored) {return new PortraitStudio();}
    }
    PortraitStudio copy() {
        PortraitStudio p=new PortraitStudio(); System.arraycopy(settings,0,p.settings,0,settings.length);
        p.points.addAll(points);
        for(float[] v:warp) p.warp.add(v.clone());
        for(FaceSet f:faceSets) p.faceSets.add(f.copy());
        p.faceX=faceX;p.faceY=faceY;return p;
    }
    void reset(){java.util.Arrays.fill(settings,0);points.clear();warp.clear();faceSets.clear();faceX=faceY=-1;}
    JSONObject json(boolean local) throws Exception {
        JSONObject out=new JSONObject();JSONArray values=new JSONArray();for(int v:settings)values.put(v);out.put("light",values);
        if(local) {
            out.put("faceX",(double)faceX).put("faceY",(double)faceY);
            JSONArray history=new JSONArray();
            for(float[] point:points){JSONArray entry=new JSONArray();for(float v:point)entry.put((double)v);history.put(entry);}
            out.put("points",history);
            JSONArray flows=new JSONArray();
            for(float[] w:warp){JSONArray entry=new JSONArray();for(float v:w)entry.put((double)v);flows.put(entry);}
            out.put("warp",flows);
            JSONArray faces=new JSONArray();
            for(FaceSet f:faceSets){
                JSONObject o=new JSONObject();
                o.put("x",(double)f.nx).put("y",(double)f.ny).put("w",(double)f.nw).put("h",(double)f.nh);
                JSONArray fv=new JSONArray();for(int v:f.vals)fv.put(v);o.put("v",fv);
                JSONArray fm=new JSONArray();for(int v:f.makeup)fm.put(v);o.put("m",fm);
                JSONArray ft=new JSONArray();for(int v:f.tone)ft.put(v);o.put("t",ft);
                o.put("tex",f.texture).put("flow",f.flow).put("g",f.gender);
                if(!f.overrides)o.put("ov",false);
                faces.put(o);
            }
            out.put("faces",faces);
        }
        return out;
    }
    static PortraitStudio read(JSONObject obj){
        PortraitStudio p=new PortraitStudio();if(obj==null)return p;
        JSONArray v=obj.optJSONArray("light");
        if(v!=null)for(int j=0;j<p.settings.length;j++)p.settings[j]=Math.max(-100,Math.min(100,v.optInt(j)));
        p.faceX=(float)obj.optDouble("faceX",-1);p.faceY=(float)obj.optDouble("faceY",-1);
        JSONArray h=obj.optJSONArray("points");
        if(h!=null)for(int j=0;j<Math.min(512,h.length());j++) {
            JSONArray a=h.optJSONArray(j);if(a==null || a.length()<4 || a.length()>5)continue;
            float x=(float)a.optDouble(0,-1),y=(float)a.optDouble(1,-1),r=(float)a.optDouble(2,0);int type=a.optInt(3);
            if(x>=0 && x<=1 && y>=0 && y<=1 && r>0 && r<=.2f && type>=1 && type<=4)p.points.add(new float[]{x,y,r,type,a.length()>4?a.optInt(4):1});
        }
        JSONArray fq=obj.optJSONArray("faces");
        if(fq!=null)for(int j=0;j<Math.min(16,fq.length());j++){
            JSONObject o=fq.optJSONObject(j);if(o==null)continue;
            FaceSet f=new FaceSet();
            f.nx=(float)o.optDouble("x",-1);f.ny=(float)o.optDouble("y",-1);
            f.nw=(float)o.optDouble("w",0);f.nh=(float)o.optDouble("h",0);
            if(f.nx<0||f.nx>1||f.ny<0||f.ny>1||f.nw<=0.004f||f.nw>1||f.nh<=0.004f||f.nh>1)continue;
            JSONArray fv=o.optJSONArray("v");if(fv!=null)for(int q=0;q<f.vals.length;q++)f.vals[q]=Math.max(0,Math.min(100,fv.optInt(q)));
            JSONArray fm=o.optJSONArray("m");if(fm!=null)for(int q=0;q<f.makeup.length;q++)f.makeup[q]=fm.optInt(q);
            JSONArray ft=o.optJSONArray("t");if(ft!=null)for(int q=0;q<f.tone.length;q++)f.tone[q]=Math.max(-50,Math.min(100,ft.optInt(q)));
            f.texture=Math.max(0,Math.min(100,o.optInt("tex",0)));
            f.flow=Math.max(0,Math.min(100,o.optInt("flow",0)));
            f.gender=o.optInt("g",-1);if(f.gender<0||f.gender>1)f.gender=-1;
            f.overrides=o.optBoolean("ov",true);
            p.faceSets.add(f);
        }
        JSONArray wq=obj.optJSONArray("warp");
        if(wq!=null)for(int j=0;j<Math.min(1200,wq.length());j++) {
            JSONArray a=wq.optJSONArray(j);if(a==null || a.length()<5)continue;
            float x=(float)a.optDouble(0,-1),y=(float)a.optDouble(1,-1),dx=(float)a.optDouble(2,0),dy=(float)a.optDouble(3,0),r=(float)a.optDouble(4,0);
            if(x>=0 && x<=1 && y>=0 && y<=1 && r>0 && r<=.2f && Math.abs(dx)<=.4f && Math.abs(dy)<=.4f)
                p.warp.add(new float[]{x,y,dx,dy,r});
        }
        return p;
    }
    boolean usesSeg(){return settings[PERSON]!=0 || settings[BACK]!=0 || settings[RIM]!=0 || settings[TEMP]!=0 || settings[SOFT]!=0;}
    boolean needsHeal(){for(float[] p:points)if((int)p[3]==HEAL)return true;return false;}
    boolean active(){return usesSeg() || settings[EYE]!=0 || !points.isEmpty() || !warp.isEmpty();}
    private static int channel(float x){return Math.max(0,Math.min(255,Math.round(x)));}
    private static int rgb(float r,float g,float b){return 0xff000000|(channel(r)<<16)|(channel(g)<<8)|channel(b);}
    private static float unit(float x){return Math.max(0,Math.min(1,x));}
    void apply(android.content.Context ctx,Bitmap target,Bitmap source,float[] mask,int mw,int mh,SlimFit.Geom face,boolean useAi) {
        if(!active())return;
        int w=target.getWidth(),h=target.getHeight();
        if(usesSeg() && (mask==null || mask.length<mw*mh)) throw new IllegalStateException("无法分离人物与背景");
        if(usesSeg() || settings[EYE]>0) {
            float person=(float)Math.pow(2,settings[PERSON]/100f),bg=(float)Math.pow(2,settings[BACK]/100f);
            int[] line=new int[w]; int radius=Math.max(1,Math.round(Math.min(mw,mh)*.012f));
            for(int y=0;y<h;y++) {
                target.getPixels(line,0,w,0,y,w,1);
                int sy=y*mh/h;
                for(int x=0;x<w;x++) {
                    int sx=x*mw/w;float m=mask==null?0:unit(mask[sy*mw+sx]);
                    float light=bg+(person-bg)*m;
                    if(settings[SOFT]!=0)light+=m*settings[SOFT]*.004f*unit(1.2f-(float)Math.hypot((x/(float)w-.38f)*1.6f,y/(float)h-.32f));
                    float rim=0;
                    if(settings[RIM]>0 && m>.02f) {
                        float edge=Math.min(mask[sy*mw+Math.max(0,sx-radius)],mask[sy*mw+Math.min(mw-1,sx+radius)]);
                        edge=Math.min(edge,mask[Math.max(0,sy-radius)*mw+sx]);
                        rim=unit(m-edge)*settings[RIM]*.72f;
                    }
                    if(settings[EYE]>0 && face!=null) {
                        float rad=Math.max(1.25f,face.ed*.035f);
                        float d1=(float)Math.hypot(x-face.ex1+rad*.5f,y-face.ey1+rad*.5f);
                        float d2=(float)Math.hypot(x-face.ex2+rad*.5f,y-face.ey2+rad*.5f);
                        rim+=settings[EYE]*1.65f*unit(1-Math.min(d1,d2)/rad);
                    }
                    float temp=settings[TEMP]*m*.0016f;int c=line[x];
                    line[x]=rgb(((c>>16)&255)*light*(1+temp)+rim,((c>>8)&255)*light+rim,(c&255)*light*(1-temp)+rim);
                }
                target.setPixels(line,0,w,0,y,w,1);
            }
        }
        for(float[] seg:warp) applyWarpStamp(target,w,h,seg);
        int aiBudget=useAi?4:0;
        for(int pass=0;pass<2;pass++) for(float[] point:points) {
            int type=(int)point[3]; if((pass==1)!=(type==PROTECT))continue;
            int r=Math.max(2,Math.round(point[2]*Math.min(w,h))),cx=Math.round((w-1)*point[0]),cy=Math.round((h-1)*point[1]);
            int margin=type==HEAL?Math.max(10,Math.min(96,r)):0;
            int left=Math.max(0,cx-r-margin),top=Math.max(0,cy-r-margin);
            int bw=Math.min(w,cx+r+margin+1)-left,bh=Math.min(h,cy+r+margin+1)-top;
            if(bw<=0 || bh<=0)continue;
            int[] pixels=new int[bw*bh];target.getPixels(pixels,0,bw,left,top,bw,bh);
            int[] orig=null;
            if(type==PROTECT && source!=null){orig=new int[bw*bh];source.getPixels(orig,0,bw,left,top,bw,bh);}
            if(type==PROTECT && orig==null) continue;
            int[] ring=type==HEAL?pixels.clone():null;
            boolean repaired=false;
            if(type==HEAL && aiBudget>0 && (point.length<5 || point[4]>0)) {
                aiBudget--;
                byte[] repair=new byte[bw*bh];
                for(int yy=0;yy<bh;yy++)for(int xx=0;xx<bw;xx++)
                    if(Math.hypot(left+xx-cx,top+yy-cy)<r)repair[yy*bw+xx]=(byte)255;
                repaired=com.fish.lumixhdr.SpotInpaint.repairPatch(ctx,ring,bw,bh,repair);
            }
            for(int y=0;y<bh;y++)for(int x=0;x<bw;x++) {
                float d=(float)Math.hypot(left+x-cx,top+y-cy)/r;
                if(d>=1)continue;
                float a=unit((1-d)*2.8f);a=a*a*(3-2*a);
                int pos=y*bw+x,c=pixels[pos],rr=(c>>16)&255,g=(c>>8)&255,b=c&255;
                if(type==LIGHTEN || type==DARKEN) {
                    float factor=1+(type==LIGHTEN?.21f:-.18f)*a;
                    pixels[pos]=rgb(rr*factor,g*factor,b*factor);continue;
                }
                float tr=0,tg=0,tb=0;
                if(type==PROTECT) {int q=orig[pos];tr=(q>>16)&255;tg=(q>>8)&255;tb=q&255;}
                else if(repaired){int q=ring[pos];tr=(q>>16)&255;tg=(q>>8)&255;tb=q&255;}
                else {
                    float total=0;
                    for(int j=0;j<16;j++) {
                        double angle=j*Math.PI/8;int xx=Math.round(cx-left+(float)Math.cos(angle)*r),yy=Math.round(cy-top+(float)Math.sin(angle)*r);
                        if(xx<0 || xx>=bw || yy<0 || yy>=bh)continue;
                        int q=ring[yy*bw+xx];float weight=1f/(1+(xx-x)*(xx-x)+(yy-y)*(yy-y));
                        tr+=weight*((q>>16)&255);tg+=weight*((q>>8)&255);tb+=weight*(q&255);total+=weight;
                    }
                    if(total<=0)continue; tr/=total;tg/=total;tb/=total;
                }
                pixels[pos]=rgb(rr+(tr-rr)*a,g+(tg-g)*a,b+(tb-b)*a);
            }
            target.setPixels(pixels,0,bw,left,top,bw,bh);
        }
    }

    /** 单次手动液化：局部反采样位移，权重在笔刷内平滑衰减到边缘为 0。 */
    private static void applyWarpStamp(Bitmap target,int w,int h,float[] seg) {
        float nx=seg[0],ny=seg[1],ndx=seg[2],ndy=seg[3],nr=seg[4];
        float cx=nx*w,cy=ny*h,dx=ndx*w,dy=ndy*h;
        if(Math.abs(dx)<.01f && Math.abs(dy)<.01f)return;
        int r=Math.max(2,Math.round(nr*Math.min(w,h)));
        int margin=(int)Math.ceil(Math.hypot(dx,dy))+2;
        int left=Math.max(0,(int)Math.floor(cx-r-margin)),top=Math.max(0,(int)Math.floor(cy-r-margin));
        int right=Math.min(w-1,(int)Math.ceil(cx+r+margin)),bottom=Math.min(h-1,(int)Math.ceil(cy+r+margin));
        int bw=right-left+1,bh=bottom-top+1;
        if(bw<2 || bh<2)return;
        int[] src=new int[bw*bh];target.getPixels(src,0,bw,left,top,bw,bh);
        int[] dst=src.clone();
        float invR=1f/Math.max(1f,r);
        for(int y=0;y<bh;y++){
            float py=top+y, ddy=(py-cy)*invR;
            for(int x=0;x<bw;x++){
                float px=left+x, ddx=(px-cx)*invR;
                float d=(float)Math.sqrt(ddx*ddx+ddy*ddy);
                if(d>=1f)continue;
                float q=1f-d; float wt=q*q*(3f-2f*q);
                float sx=px-dx*wt-left, sy=py-dy*wt-top;
                dst[y*bw+x]=bilinear(src,bw,bh,sx,sy);
            }
        }
        target.setPixels(dst,0,bw,left,top,bw,bh);
    }

    private static int bilinear(int[] p,int w,int h,float fx,float fy) {
        if(fx<0)fx=0; else if(fx>w-1)fx=w-1;
        if(fy<0)fy=0; else if(fy>h-1)fy=h-1;
        int x0=(int)fx,y0=(int)fy,x1=Math.min(w-1,x0+1),y1=Math.min(h-1,y0+1);
        float ax=fx-x0,ay=fy-y0;
        int p00=p[y0*w+x0],p10=p[y0*w+x1],p01=p[y1*w+x0],p11=p[y1*w+x1];
        float r=(1-ay)*((1-ax)*((p00>>16)&255)+ax*((p10>>16)&255))+ay*((1-ax)*((p01>>16)&255)+ax*((p11>>16)&255));
        float g=(1-ay)*((1-ax)*((p00>>8)&255)+ax*((p10>>8)&255))+ay*((1-ax)*((p01>>8)&255)+ax*((p11>>8)&255));
        float b=(1-ay)*((1-ax)*(p00&255)+ax*(p10&255))+ay*((1-ax)*(p01&255)+ax*(p11&255));
        return 0xFF000000|(Math.round(r)<<16)|(Math.round(g)<<8)|Math.round(b);
    }
}
