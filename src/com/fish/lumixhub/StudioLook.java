package com.fish.lumixhub;

/** 技术 LUT → 基础校色 → 创意 LUT。合成为同一张表供静帧、监看和编码器共用。 */
final class StudioLook {
    private StudioLook() { }
    static EditorPage.LutData identity() { return bake(2,null,new VideoGrade.Params(),null,0); }
    static EditorPage.LutData bake(int n, EditorPage.LutData input, VideoGrade.Params grade,
                                  EditorPage.LutData creative,float mix) {
        EditorPage.LutData table=new EditorPage.LutData(); table.size=n; table.data=new float[n*n*n*3];
        float[] rgb=new float[3],tmp=new float[3]; int k=0;
        for(int b=0;b<n;b++) for(int g=0;g<n;g++) for(int r=0;r<n;r++) {
            float x=r/(n-1f),y=g/(n-1f),z=b/(n-1f);
            if(input!=null) input.mapInto(x,y,z,rgb);
            else {rgb[0]=x;rgb[1]=y;rgb[2]=z;}
            if(!grade.isNeutral()) VideoGrade.grade(rgb,grade);
            if(creative!=null && mix>0) {
                creative.mapInto(rgb[0],rgb[1],rgb[2],tmp);
                for(int ch=0;ch<3;ch++) rgb[ch]+=(tmp[ch]-rgb[ch])*mix;
            }
            for(int ch=0;ch<3;ch++) table.data[k++]=Math.round(255*Math.max(0,Math.min(1,rgb[ch])))/255f;
        }
        return table;
    }
}
