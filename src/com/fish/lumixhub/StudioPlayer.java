package com.fish.lumixhub;

import android.app.Activity;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.opengl.GLES11Ext;
import android.opengl.GLES30;
import android.opengl.GLSurfaceView;
import android.view.Surface;
import java.io.File;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** 编辑页的实时监看。与导出共用着色器和 LUT，解码器由主线程管理。 */
final class StudioPlayer extends GLSurfaceView implements GLSurfaceView.Renderer {
    interface Callback { void position(int segment,long us); void stopped(String reason); }
    private final Callback callback;
    private final File source;
    private final List<long[]> cuts=new ArrayList<>();
    private final FloatBuffer xy=VideoEditExport.directFloats(new float[]{-1,-1,1,-1,-1,1,1,1});
    private final FloatBuffer uv=VideoEditExport.directFloats(new float[]{0,0,1,0,0,1,1,1});
    private final float[] matrix=new float[16];
    private volatile boolean closed, sound;
    private volatile int vw=1,vh=1;
    private int sw,sh,oes,program,tex;
    private volatile EditorPage.LutData look;
    private EditorPage.LutData uploaded;
    private volatile VideoGrade.Params grade;
    private volatile float strength;
    private SurfaceTexture frames;
    private MediaPlayer player;
    private boolean seeking;
    private int index;
    private long first;
    private final Runnable clock=new Runnable(){
        @Override public void run() {
            if(closed || player==null || seeking) return;
            try {
                long time=player.getCurrentPosition()*1000L;
                if(time>=cuts.get(index)[1]) { advance(); return; }
                callback.position(index,Math.max(cuts.get(index)[0],time));
                postDelayed(this,16);
            } catch (RuntimeException e) { fail("回放已中断"); }
        }
    };
    StudioPlayer(Activity a,File file,List<long[]> segments,int start,long time,boolean audio,
                 VideoGrade.Params params, EditorPage.LutData lut,float mix,Callback cb) {
        super(a); source=file; callback=cb; sound=audio; grade=params.copy(); look=lut; strength=mix;
        for(long[] s:segments) cuts.add(s.clone());
        index=start; first=time;
        setEGLContextClientVersion(3); setRenderer(this); setRenderMode(RENDERMODE_WHEN_DIRTY);
    }
    void update(VideoGrade.Params p,EditorPage.LutData lut,float mix,boolean audio) {
        grade=p.copy(); look=lut; strength=mix; sound=audio;
        if (player!=null) player.setVolume(audio?1:0,audio?1:0);
        requestRender();
    }
    void close() {
        closed=true; removeCallbacks(clock);
        if (player!=null) {player.release();player=null;}
        queueEvent(() -> {
            if(frames!=null) { frames.setOnFrameAvailableListener(null); frames.release(); frames=null; }
            if(program!=0) GLES30.glDeleteProgram(program);
            GLES30.glDeleteTextures(2,new int[]{oes,tex},0);
        });
    }
    private void fail(String msg) { if(!closed) callback.stopped(msg); }
    private void open(SurfaceTexture stream) {
        if(closed || stream!=frames) return;
        try {
            if(player!=null) player.release();
            player=new MediaPlayer();
            Surface surface=new Surface(stream);
            try { player.setSurface(surface); } finally { surface.release(); }
            player.setDataSource(source.getAbsolutePath());
            player.setOnVideoSizeChangedListener((mp,w,h) -> {if(w>0 && h>0){vw=w;vh=h;}});
            player.setOnPreparedListener(mp -> {
                if(closed || player!=mp) return;
                mp.setVolume(sound?1:0,sound?1:0); seek(first);
            });
            player.setOnSeekCompleteListener(mp -> {
                if(closed || player!=mp) return;
                seeking=false; mp.start(); removeCallbacks(clock); post(clock);
            });
            player.setOnCompletionListener(mp -> { if (!closed && !seeking && mp==player) advance(); });
            player.setOnErrorListener((mp,w,e) -> {fail("本机无法回放此素材"); return true;});
            player.prepareAsync();
        } catch (Exception e) { fail("无法打开回放，请尝试代理"); }
    }
    private void seek(long time) {
        seeking=true; removeCallbacks(clock);
        player.seekTo(Math.max(0,(time+500)/1000), MediaPlayer.SEEK_CLOSEST);
    }
    private void advance() {
        if(closed || seeking) return;
        if(index+1>=cuts.size()) { fail(""); return; }
        if(player.isPlaying()) player.pause();
        first=cuts.get(++index)[0]; seek(first);
    }
    @Override public void onSurfaceCreated(GL10 gl,EGLConfig config) {
        if(closed) return;
        try {
            program=VideoEditExport.buildProgram(VideoEditExport.VERTEX,VideoEditExport.FRAGMENT_LUT);
            int[] ids=new int[1]; GLES30.glGenTextures(1,ids,0); oes=ids[0];
            int target=GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
            GLES30.glBindTexture(target,oes);
            GLES30.glTexParameteri(target,GLES30.GL_TEXTURE_MIN_FILTER,GLES30.GL_LINEAR);
            GLES30.glTexParameteri(target,GLES30.GL_TEXTURE_MAG_FILTER,GLES30.GL_LINEAR);
            GLES30.glTexParameteri(target,GLES30.GL_TEXTURE_WRAP_S,GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(target,GLES30.GL_TEXTURE_WRAP_T,GLES30.GL_CLAMP_TO_EDGE);
            if (frames!=null) frames.release();
            tex=0; uploaded=null;
            final SurfaceTexture stream=new SurfaceTexture(oes); frames=stream;
            stream.setOnFrameAvailableListener(st -> { if(!closed) requestRender(); });
            post(() -> open(stream));
        } catch(Exception e) { post(() -> fail("当前设备不支持实时着色")); }
    }
    @Override public void onSurfaceChanged(GL10 gl,int width,int height){sw=width; sh=height;}
    private int loc(String s) { return GLES30.glGetUniformLocation(program,s); }
    private void uniform(String s,float f) { GLES30.glUniform1f(loc(s),f); }
    @Override public void onDrawFrame(GL10 gl) {
        if (closed || frames==null || program==0 || sw<=0 || sh<=0) return;
        try {
            frames.updateTexImage(); frames.getTransformMatrix(matrix);
            GLES30.glClearColor(0,0,0,1); GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
            float scale=Math.min(sw/(float)vw,sh/(float)vh);
            int w=Math.max(1,Math.round(vw*scale)),h=Math.max(1,Math.round(vh*scale));
            GLES30.glViewport((sw-w)/2,(sh-h)/2,w,h);
            GLES30.glUseProgram(program);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,oes);
            GLES30.glUniform1i(loc("uOes"),0);
            GLES30.glUniformMatrix4fv(loc("uTexMatrix"),1,false,matrix,0);
            VideoGrade.Params p=grade;
            uniform("uGain",(float)Math.pow(2,p.exposure*.015)); uniform("uContrast",1+p.contrast*.006f);
            uniform("uWbR",1+p.temperature*.0025f); uniform("uWbB",1-p.temperature*.0025f); uniform("uWbG",1-p.tint*.002f);
            uniform("uShadows",p.shadows*.0035f);uniform("uHighlights",p.highlights*.0035f);uniform("uSaturation",1+p.saturation*.01f);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
            EditorPage.LutData lut=look;
            if(uploaded!=lut || tex==0) {
                if(tex!=0) GLES30.glDeleteTextures(1,new int[]{tex},0);
                tex=VideoEditExport.buildLutTexture(lut==null?StudioLook.identity():lut); uploaded=lut;
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D,tex); GLES30.glUniform1i(loc("uLut"),1);
            uniform("uLutSize",lut==null?2:VideoEditExport.lutTextureSize(lut)); uniform("uStrength",lut==null?0:strength);
            int pos=GLES30.glGetAttribLocation(program,"aPos"),tc=GLES30.glGetAttribLocation(program,"aTex");
            xy.position(0); uv.position(0);
            GLES30.glEnableVertexAttribArray(pos);GLES30.glEnableVertexAttribArray(tc);
            GLES30.glVertexAttribPointer(pos,2,GLES30.GL_FLOAT,false,8,xy);
            GLES30.glVertexAttribPointer(tc,2,GLES30.GL_FLOAT,false,8,uv);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP,0,4);
        } catch (RuntimeException e) { post(() -> fail("实时预览失败，已切回静帧")); }
    }
}
