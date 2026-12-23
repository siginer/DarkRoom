package com.fish.lumixhub;

public final class VideoGradeAdvancedTest {
    private static void near(float actual,float expected) {if(Math.abs(actual-expected)>1e-5f)throw new AssertionError(actual+" != "+expected);}
    public static void main(String[] args) {
        float[] px={.1f,.2f,.8f}; GradeZones.wheels(px,null); near(px[2],.8f);
        float[] dark={.2f,.2f,.2f}; int[][] wheels=new int[3][2]; wheels[0][0]=100;
        GradeZones.wheels(dark,wheels); if(dark[0]<=.2f || dark[2]>=.2f)throw new AssertionError("色轮未分离高光");
        float[] saturated={.8f,.2f,.2f}; int[][] bands=new int[8][3]; bands[0][1]=-100;
        GradeZones.hsl(saturated,bands); if(saturated[0]-saturated[1]>=.6f)throw new AssertionError("HSL 未降低红色饱和");
        near(GradeZones.clip(-1),0); near(GradeZones.clip(2),1);
        VideoGrade.Params p=new VideoGrade.Params(); if(p.advanced())throw new AssertionError("默认不应进入高级调色");
        p.curves=new int[4][]; for(int i=0;i<4;i++)p.curves[i]=CurveLut.identityLut();
        if(p.advanced())throw new AssertionError("恒等曲线不应触发高级路径");
        p.curves[0]=CurveLut.build(new float[]{0,0,.25f,.1f,.75f,.9f,1,1});
        if(!p.advanced())throw new AssertionError("非恒等曲线必须进入导出与预览");
        float[] input={.2f,.2f,.2f}; VideoGrade.grade(input,new VideoGrade.Params()); near(input[2],.2f);
        VideoGrade.grade(input,p); if(input[0]>=.2f)throw new AssertionError("曲线未作用");
        VideoGrade.Params copy=p.copy(); copy.curves[0][100]=0; if(p.curves[0][100]==0)throw new AssertionError("曲线未深拷贝");
        VideoGrade.Params hsl=new VideoGrade.Params(); hsl.hsl[2][2]=20; if(!hsl.advanced())throw new AssertionError("HSL 未接入");
        VideoGrade.Params hc=hsl.copy(); hc.hsl[2][2]=0; if(hsl.hsl[2][2]==0)throw new AssertionError("HSL 未深拷贝");
        hsl.reset(); if(hsl.advanced() || hsl.hsl[2][2]!=0)throw new AssertionError("重置不完整");
        System.out.println("VideoGradeAdvancedTest OK");
    }
}
