package com.fish.lumixhub;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.view.View;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** 亮度波形和色相分布读取调色后的静帧；音频波形由解码后的 PCM 生成。 */
final class MediaScopes extends View {
    private static final int GRID=80;
    private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
    private int[] values;
    private boolean vectors;
    MediaScopes(android.content.Context ctx){super(ctx);setContentDescription("调色波形与矢量示波器");}
    void setVectors(boolean on){vectors=on;invalidate();}
    void sample(Bitmap b) {
        if(b==null || b.isRecycled())return;
        int[] data=new int[GRID*GRID*2],row=new int[b.getWidth()];
        int stride=Math.max(1,b.getWidth()/120),ystep=Math.max(1,b.getHeight()/96);
        for(int y=0;y<b.getHeight();y+=ystep) {
            b.getPixels(row,0,row.length,0,y,row.length,1);
            for(int x=0;x<row.length;x+=stride) {
                int c=row[x];float r=((c>>16)&255)/255f,g=((c>>8)&255)/255f,blue=(c&255)/255f;
                float lum=.2126f*r+.7152f*g+.0722f*blue;
                int ix=Math.min(GRID-1,x*GRID/row.length),iy=Math.round((1-lum)*(GRID-1));
                data[iy*GRID+ix]++;
                ix=coord(.5f+(blue-lum)/1.8556f);iy=coord(.5f-(r-lum)/1.5748f);
                data[GRID*GRID+iy*GRID+ix]++;
            }
        }
        post(() -> {values=data;invalidate();});
    }
    private static int coord(float x){return Math.max(0,Math.min(GRID-1,Math.round((GRID-1)*x)));}
    @Override protected void onDraw(Canvas c) {
        c.drawColor(M3.BG);float w=getWidth(),h=getHeight(),size=Math.min(w,h);
        float boxW=vectors?size:w,boxH=h,left=(w-boxW)*.5f;
        p.setColor(M3.OUTLINE_VARIANT);
        for(int i=1;i<4;i++){float y=h*i/4;c.drawLine(0,y,w,y,p);}
        if(vectors){p.setStyle(Paint.Style.STROKE);c.drawCircle(w*.5f,h*.5f,size*.48f,p);p.setStyle(Paint.Style.FILL);c.drawLine(w*.5f,0,w*.5f,h,p);}
        if(values!=null)for(int y=0;y<GRID;y++)for(int x=0;x<GRID;x++){
            int weight=values[(vectors?GRID*GRID:0)+y*GRID+x];if(weight==0)continue;
            p.setColor(Ui.alpha(vectors?M3.CHANNEL_BLUE:M3.OK,Math.min(1,.17f+weight*.04f)));
            c.drawRect(left+x*boxW/GRID,y*boxH/GRID,left+(x+1)*boxW/GRID,(y+1)*boxH/GRID,p);
        }
        p.setColor(M3.ON_SURFACE_VARIANT);p.setTextSize(Ui.dp(getContext(),11));
        c.drawText(vectors?"Cb / Cr · 当前帧":"亮度波形 · 当前帧",Ui.dp(getContext(),8),Ui.dp(getContext(),15),p);
    }
    interface Cancel {boolean stop();}
    static float[] waveform(File file,long duration,Cancel stop) {
        if(duration<=0)return null;
        final int count=256;float[] peaks=new float[count];
        MediaExtractor extractor=new MediaExtractor();MediaCodec codec=null;
        try {
            extractor.setDataSource(file.getAbsolutePath());
            MediaFormat fmt=null;
            for(int i=0;i<extractor.getTrackCount();i++) {
                MediaFormat cand=extractor.getTrackFormat(i);
                if(String.valueOf(cand.getString("mime")).startsWith("audio/")){fmt=cand; extractor.selectTrack(i);break;}
            }
            if(fmt==null)return null;
            codec=MediaCodec.createDecoderByType(fmt.getString("mime"));codec.configure(fmt,null,null,0);codec.start();
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();boolean end=false;
            long deadline=SystemClock.uptimeMillis()+12000,furthest=0;
            int rate=fmt.containsKey("sample-rate")?fmt.getInteger("sample-rate"):48000;
            int channels=fmt.containsKey("channel-count")?fmt.getInteger("channel-count"):2;
            int encoding=2;
            while(SystemClock.uptimeMillis()<deadline && !stop.stop()) {
                if(!end) {
                    int in=codec.dequeueInputBuffer(1000);
                    if(in>=0){ByteBuffer bb=codec.getInputBuffer(in);if(bb==null)return null;bb.clear();int read=extractor.readSampleData(bb,0);
                        if(read<0){end=true;codec.queueInputBuffer(in,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);}
                        else{codec.queueInputBuffer(in,0,read,extractor.getSampleTime(),0);extractor.advance();}
                    }
                }
                int out=codec.dequeueOutputBuffer(info,1500);
                if(out==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
                    MediaFormat actual=codec.getOutputFormat(); if(actual.containsKey("pcm-encoding"))encoding=actual.getInteger("pcm-encoding");
                    if(actual.containsKey("sample-rate"))rate=actual.getInteger("sample-rate");
                    if(actual.containsKey("channel-count"))channels=actual.getInteger("channel-count");
                }else if(out>=0){
                    ByteBuffer bb=codec.getOutputBuffer(out);boolean eos=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;
                    if(bb!=null && info.size>0 && (encoding==2 || encoding==4)) {
                        bb.order(ByteOrder.nativeOrder());bb.position(info.offset);bb.limit(info.offset+info.size);
                        int j=0,bytes=encoding==4?4:2;
                        while(bb.remaining()>=bytes){
                            float value=encoding==4?Math.abs(bb.getFloat()):Math.abs(bb.getShort()/32768f);
                            long us=info.presentationTimeUs+j++*1000000L/Math.max(1,rate*channels);
                            int idx=(int)Math.max(0,Math.min(count-1,us*count/duration));peaks[idx]=Math.max(peaks[idx],Math.min(1,value));
                            furthest=Math.max(furthest,us);
                        }
                    }
                    codec.releaseOutputBuffer(out,false);
                    if(eos)return peaks;
                }
            }
            return !stop.stop() && furthest>=duration-1000000L?peaks:null;
        }catch(Exception e){return null;}
        finally { if(codec!=null){try{codec.stop();}catch(Exception ignored){}codec.release();}extractor.release(); }
    }
}
