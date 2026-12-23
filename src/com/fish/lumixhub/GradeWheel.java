package com.fish.lumixhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.SweepGradient;
import android.view.MotionEvent;
import android.view.View;

final class GradeWheel extends View {
    interface Change { void change(int x,int y); }
    private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Change change;
    private float x,y;
    GradeWheel(Context c,int x,int y,Change cb){super(c);this.x=x*.01f;this.y=y*.01f;change=cb;setContentDescription("色轮：向周围拖动改变色调");}
    @Override protected void onDraw(Canvas c) {
        float cx=getWidth()*.5f,cy=getHeight()*.5f,r=Math.min(cx,cy)*.84f;
        p.setShader(new SweepGradient(cx,cy,new int[]{0xffe26b59,0xffd5c263,0xff74ba92,0xff6babd6,0xffab7cbd,0xffe26b59},null));
        c.drawCircle(cx,cy,r,p);p.setShader(null);p.setColor(Ui.alpha(M3.BG,.76f));c.drawCircle(cx,cy,r*.79f,p);
        p.setColor(M3.ON_SURFACE);c.drawCircle(cx+x*r,cy+y*r,Ui.dp(getContext(),5),p);
    }
    @Override public boolean onTouchEvent(MotionEvent e){
        if(e.getActionMasked()==MotionEvent.ACTION_CANCEL)return true;
        if(e.getActionMasked()==MotionEvent.ACTION_DOWN && getParent()!=null)getParent().requestDisallowInterceptTouchEvent(true);
        float cx=getWidth()*.5f,cy=getHeight()*.5f,r=Math.max(1,Math.min(cx,cy)*.84f);
        x=(e.getX()-cx)/r;y=(e.getY()-cy)/r;float len=Math.max(1,(float)Math.hypot(x,y));x/=len;y/=len;
        if(Math.hypot(x,y)<.08){x=0;y=0;}change.change(Math.round(100*x),Math.round(100*y));invalidate();return true;
    }
}
