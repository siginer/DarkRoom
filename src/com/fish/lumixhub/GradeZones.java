package com.fish.lumixhub;

/** 纯数值色轮与分色调整；所有像素通道格式为 0..1。 */
public final class GradeZones {
    private static final float[] HUES={0,30,60,120,180,225,275,315};
    private GradeZones(){}
    static boolean active(int[][] values){
        if(values!=null)for(int[] a:values)if(a!=null)for(int v:a)if(v!=0)return true;
        return false;
    }
    public static void wheels(float[] p,int[][] wheel) {
        if(wheel==null)return;
        float lum=clip(.2126f*p[0]+.7152f*p[1]+.0722f*p[2]);
        float shadow=(1-lum)*(1-lum),middle=2*lum*(1-lum),high=lum*lum;
        float x=.0017f*(wheel[0][0]*shadow+wheel[1][0]*middle+wheel[2][0]*high);
        float y=.0017f*(wheel[0][1]*shadow+wheel[1][1]*middle+wheel[2][1]*high);
        p[0]+=x-y*.62f;p[1]+=y;p[2]-=x+y*.22f;
    }
    public static void hsl(float[] p,int[][] bands) {
        if(bands==null)return;
        float r=clip(p[0]),g=clip(p[1]),b=clip(p[2]),hi=Math.max(r,Math.max(g,b)),lo=Math.min(r,Math.min(g,b));
        float delta=hi-lo;
        if(delta<.00001f)return;
        float l=(hi+lo)*.5f,s=delta/(1-Math.abs(2*l-1));
        float hue=60*(hi==r?(g-b)/delta:hi==g?2+(b-r)/delta:4+(r-g)/delta);
        if(hue<0)hue+=360;
        float dh=0,ds=0,dl=0;
        for(int i=0;i<8;i++) {
            float d=Math.abs(hue-HUES[i]);d=Math.min(d,360-d);float w=Math.max(0,1-d/45);
            dh+=w*bands[i][0];ds+=w*bands[i][1];dl+=w*bands[i][2];
        }
        if(dh==0 && ds==0 && dl==0)return;
        hue=(hue+dh*.42f+360)%360;s=clip(s*(1+ds*.01f));l=clip(l+dl*.003f*s);
        float c=(1-Math.abs(2*l-1))*s,x=c*(1-Math.abs(hue/60%2-1)),m=l-c*.5f;
        int zone=Math.min(5,(int)(hue/60));
        p[0]=m+(zone==0||zone==5?c:zone==1||zone==4?x:0);
        p[1]=m+(zone==1||zone==2?c:zone==0||zone==3?x:0);
        p[2]=m+(zone==3||zone==4?c:zone==2||zone==5?x:0);
    }
    static float clip(float x){return Math.max(0,Math.min(1,x));}
}
