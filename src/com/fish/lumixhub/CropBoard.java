package com.fish.lumixhub;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/** 原图归一化的四角自由裁剪，拖动中间区域移动取景窗。 */
final class CropBoard extends View {
    final RectF rect;
    private final Bitmap image;
    private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
    private final RectF fit=new RectF();
    private final RectF box=new RectF();
    private int edge;
    private float oldX,oldY;
    CropBoard(Activity a,Bitmap bitmap,float left,float top,float right,float bottom) {
        super(a);image=bitmap;rect=new RectF(left,top,right,bottom);
        setContentDescription("拖动四角裁剪，拖动中心移动选区");setFocusable(true);
    }
    @Override protected void onMeasure(int ws,int hs) {
        int h=Math.min(Ui.dp(getContext(),360),(int)(getResources().getDisplayMetrics().heightPixels*.48f));
        setMeasuredDimension(MeasureSpec.getSize(ws),resolveSize(h,hs));
    }
    @Override protected void onDraw(Canvas c) {
        float m=Ui.dp(getContext(),10),w=getWidth(),h=getHeight();
        float s=Math.min((w-2*m)/image.getWidth(),(h-2*m)/image.getHeight()); if(s<=0)return;
        fit.set((w-image.getWidth()*s)/2,(h-image.getHeight()*s)/2,(w+image.getWidth()*s)/2,(h+image.getHeight()*s)/2);
        p.setAlpha(255);c.drawBitmap(image,null,fit,p);
        box.set(fit.left+rect.left*fit.width(),fit.top+rect.top*fit.height(),fit.left+rect.right*fit.width(),fit.top+rect.bottom*fit.height());
        p.setStyle(Paint.Style.FILL); p.setColor(Ui.alpha(M3.BG,.63f));
        c.drawRect(0,0,w,box.top,p);c.drawRect(0,box.bottom,w,h,p);
        c.drawRect(0,box.top,box.left,box.bottom,p);c.drawRect(box.right,box.top,w,box.bottom,p);
        p.setStyle(Paint.Style.STROKE);p.setColor(M3.ON_SURFACE);p.setStrokeWidth(Ui.dp(getContext(),1));c.drawRect(box,p);
        p.setColor(Ui.alpha(M3.ON_SURFACE,.45f));
        for(int i=1;i<=2;i++){
            float x=box.left+box.width()*i/3,y=box.top+box.height()*i/3;
            c.drawLine(x,box.top,x,box.bottom,p); c.drawLine(box.left,y,box.right,y,p);
        }
        p.setColor(M3.ON_SURFACE);p.setStrokeWidth(Ui.dp(getContext(),3));
        for(int i=0;i<4;i++) {
            float x=(i&1)==0?box.left:box.right,y=i<2?box.top:box.bottom;
            c.drawLine(x,y,x+((i&1)==0?m:-m),y,p);c.drawLine(x,y,x,y+(i<2?m:-m),p);
        }
    }
    @Override public boolean onTouchEvent(MotionEvent event) {
        if(fit.isEmpty())return false;
        float x=event.getX(),y=event.getY();
        if(event.getActionMasked()==MotionEvent.ACTION_DOWN) {
            float hit=Ui.dp(getContext(),22);edge=0;
            if(Math.abs(x-box.left)<hit || Math.abs(x-box.right)<hit)edge|=x<box.centerX()?1:2;
            if(Math.abs(y-box.top)<hit || Math.abs(y-box.bottom)<hit)edge|=y<box.centerY()?4:8;
            if(edge==0 && !box.contains(x,y))return false;
            oldX=x;oldY=y;getParent().requestDisallowInterceptTouchEvent(true);return true;
        }
        if(event.getActionMasked()==MotionEvent.ACTION_MOVE){
            float dx=(x-oldX)/fit.width(),dy=(y-oldY)/fit.height();oldX=x;oldY=y;
            if(edge==0)rect.offset(Math.max(-rect.left,Math.min(1-rect.right,dx)),Math.max(-rect.top,Math.min(1-rect.bottom,dy)));
            else {
                if((edge&1)!=0)rect.left=Math.max(0,Math.min(rect.right-.05f,rect.left+dx));
                if((edge&2)!=0)rect.right=Math.min(1,Math.max(rect.left+.05f,rect.right+dx));
                if((edge&4)!=0)rect.top=Math.max(0,Math.min(rect.bottom-.05f,rect.top+dy));
                if((edge&8)!=0)rect.bottom=Math.min(1,Math.max(rect.top+.05f,rect.bottom+dy));
            }
            invalidate();
        }
        return true;
    }
}
