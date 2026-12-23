package com.fish.lumixhdr;

import android.graphics.Bitmap;
import java.io.File;

/** 高频扩展：只在参考帧亮度接近剪切、且其他曝光保留了可信纹理的位置补细节。
 * 每次仅读一张全尺寸源图，按行带做反向亚像素采样，沿用融合器估计的坐标与去鬼影权重。 */
final class BracketDetail {
    private BracketDetail() { }
    private static int y(int p) { return (77*((p>>16)&255)+150*((p>>8)&255)+29*(p&255))>>8; }
    private static int add(int value,int delta) { return Math.min(255,Math.max(0,value+delta)); }
    private static float unit(float x) {return Math.max(0,Math.min(1,x));}
    static void recover(Bitmap dst,String[] paths,int orientation,int side,int reference,int[] thumb,
                        HdrMertens.FloatResult fused,float strength,int mode) {
        final int w=dst.getWidth(),h=dst.getHeight(),tw=fused.w,th=fused.h;
        if(thumb==null || fused.transforms==null) return;
        int n=paths.length;
        // 高质量选取两端曝光；极致逐帧按像素选择可信的来源。
        int dim=-1,bright=-1,lowest=256,highest=-1;
        int[] scores=new int[n];
        for(int k=0;k<n;k++) {
            if(k==reference) continue;
            Bitmap sample=EmbeddedJpeg.extractBitmap(new File(paths[k]),orientation,120);
            if(sample==null) throw new IllegalStateException("无法读取曝光帧 "+(k+1));
            int[] p=new int[sample.getWidth()*sample.getHeight()];
            sample.getPixels(p,0,sample.getWidth(),0,0,sample.getWidth(),sample.getHeight());sample.recycle();
            long sum=0;for(int px:p)sum+=y(px);scores[k]=(int)(sum/p.length);
            if(scores[k]<lowest){lowest=scores[k];dim=k;}
            if(scores[k]>highest){highest=scores[k];bright=k;}
        }
        // 每个工作分辨率单元只接收一个曝光源，避免逐帧累加过锐。
        byte[] chosen=new byte[tw*th];java.util.Arrays.fill(chosen,(byte)-1);
        for(int j=0;j<th;j++)for(int i=0;i<tw;i++) {
            int at=j*tw+i,ref=y(thumb[at]); if(ref>32 && ref<217)continue;
            float best=-1;
            for(int k=0;k<n;k++) {
                if(k==reference || (mode==1 && k!=dim && k!=bright))continue;
                float trust=trust(fused,k,at);
                if(trust<.58f) continue;
                float target=ref>128?lowest:highest;
                float score=trust-.001f*Math.abs(scores[k]-target);
                if(mode==2)score=trust-.002f*Math.abs(scores[k]-(ref>128?Math.max(52,lowest):Math.min(200,highest)));
                if(score>best){best=score;chosen[at]=(byte)k;}
            }
        }
        for(int k=0;k<n;k++) {
            if(k==reference)continue;
            boolean needed=false;for(byte idx:chosen)if(idx==k){needed=true;break;}
            if(!needed)continue;
            Bitmap source=EmbeddedJpeg.extractBitmap(new File(paths[k]),orientation,side);
            if(source==null)throw new IllegalStateException("无法读取原尺寸帧 "+(k+1));
            try {
                if(source.getWidth()!=w || source.getHeight()!=h)throw new IllegalArgumentException("源帧尺寸改变");
                float dx=fused.transforms.t[k][1]*w/tw,dy=fused.transforms.t[k][0]*h/th;
                float angle=fused.transforms.rot[k],cs=(float)Math.cos(angle),sn=(float)Math.sin(angle);
                float cx=(w-1)*.5f,cy=(h-1)*.5f;
                int padding=4+(int)Math.ceil(Math.abs(dy)+Math.abs(sn)*w+Math.abs(1-cs)*h);
                int band=96;
                int[] raw=new int[w*Math.min(h,band+2*padding)], pixels=new int[w*band];
                for(int top=0;top<h;top+=band) {
                    int rows=Math.min(band,h-top),first=Math.max(0,top-padding),end=Math.min(h,top+rows+padding);
                    source.getPixels(raw,0,w,0,first,w,end-first);
                    dst.getPixels(pixels,0,w,0,top,w,rows);
                    for(int j=0;j<rows;j++) {
                        int ty=(int)((long)(top+j)*th/h);float oy=top+j-cy;
                        for(int i=0;i<w;i++) {
                            int at=ty*tw+(int)((long)i*tw/w);if(chosen[at]!=k)continue;
                            float sx=cs*(i-cx)-sn*oy+cx+dx,sy=sn*(i-cx)+cs*oy+cy+dy-first;
                            if(sx<2 || sx>=w-3 || sy<2 || sy>=end-first-3)continue;
                            int index=(int)sy*w+(int)sx;
                            float fx=sx-(int)sx,fy=sy-(int)sy;
                            float center=sample(raw,index,w,fx,fy);
                            float surround=.25f*(sample(raw,index-2,w,fx,fy)+sample(raw,index+2,w,fx,fy)
                                    +sample(raw,index-2*w,w,fx,fy)+sample(raw,index+2*w,w,fx,fy));
                            float detail=center-surround; int l=y(thumb[at]);
                            float recover=l>128?unit((l-217)/29f):unit((32-l)/24f);
                            float gate=unit((center-9)/25f)*unit((247-center)/25f)*unit((Math.abs(detail)-1.5f)/4f);
                            int d=Math.round(Math.max(-18,Math.min(18,detail))*strength*recover*gate*trust(fused,k,at));
                            int pos=j*w+i,px=pixels[pos];
                            pixels[pos]=0xff000000|(add((px>>16)&255,d)<<16)|(add((px>>8)&255,d)<<8)|add(px&255,d);
                        }
                    }
                    dst.setPixels(pixels,0,w,0,top,w,rows);
                }
            } finally {source.recycle();}
        }
    }
    private static float trust(HdrMertens.FloatResult result,int k,int index) {
        return result.confidence==null || result.confidence[k]==null?1:(result.confidence[k][index]&255)/255f;
    }
    private static float sample(int[] raw,int index,int w,float fx,float fy) {
        float a=y(raw[index])*(1-fx)+y(raw[index+1])*fx;
        float b=y(raw[index+w])*(1-fx)+y(raw[index+w+1])*fx;
        return a+(b-a)*fy;
    }
    static void markMotion(Bitmap bitmap,byte[] mask,int mw,int mh) {
        int w=bitmap.getWidth(),h=bitmap.getHeight();int[] row=new int[w];
        for(int j=0;j<h;j++) {
            bitmap.getPixels(row,0,w,0,j,w,1);
            for(int i=0;i<w;i++) {
                int t=mask[j*mh/h*mw+i*mw/w]&255;
                if(t<25)continue;
                int a=t*3/4,px=row[i];row[i]=0xff000000|((a+((px>>16)&255)*(255-a)/255)<<16)
                        |((((px>>8)&255)*(255-a)/255)<<8)|((px&255)*(255-a)/255);
            }
            bitmap.setPixels(row,0,w,0,j,w,1);
        }
    }
}
