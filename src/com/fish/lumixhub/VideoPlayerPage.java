package com.fish.lumixhub;

import android.app.Activity;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.VideoView;

import java.io.File;
import java.util.Locale;

/**
 * 应用内全屏视频播放页。
 *
 * <p>点相册 / 相机文件里的「播放视频」立刻就能出画面：不再先排队等 VideoProbe 探测，
 * 也不再每次都弹系统的「打开方式」选择器。应用内解不了（MediaPlayer 报错）时再弹中文提示，
 * 用户可选择「用系统播放器」走 ShareUtil.openVideo。</p>
 *
 * <p>页面叠在 android.R.id.content 最上层；返回键由 MainActivity 分发给
 * isOpen() / closePage()；宿主 onPause 时调用 onHostPause() 暂停。</p>
 */
public final class VideoPlayerPage {

    private static VideoPlayerPage I;

    private final Activity a;
    private final File file;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private VideoView vv;
    private SeekBar seek;
    private TextView timeTxt;
    private TextView playBtn;

    private boolean prepared = false;
    private boolean released = false;
    private boolean dragging = false;
    private boolean fallbackShown = false;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (released || !prepared || vv == null) return;
            try {
                if (!dragging) {
                    int pos = vv.getCurrentPosition();
                    int dur = vv.getDuration();
                    if (dur > 0) {
                        if (seek != null) seek.setProgress(pos);
                        updateTime(pos, dur);
                    }
                }
                if (vv.isPlaying()) ui.postDelayed(this, 250);
            } catch (Throwable ignored) { }
        }
    };

    private VideoPlayerPage(Activity act, File f) {
        a = act;
        file = f;
        root = new FrameLayout(act);
        root.setBackgroundColor(M3.BG);
        root.setClickable(true);
        root.setFocusable(true);
        build();
    }

    /** 立即打开应用内播放页（调用线程：主线程）。 */
    public static void open(Activity act, File f) {
        if (act == null || f == null || !f.isFile()) return;
        try {
            if (I != null) closePage();
            VideoPlayerPage p = new VideoPlayerPage(act, f);
            I = p;
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            p.start();
        } catch (Throwable t) {
            try { UiDialog.snack(act, "打不开播放器：" + t); } catch (Throwable ignored) { }
        }
    }

    public static boolean isOpen() {
        return I != null && I.root.getParent() != null;
    }

    public static void closePage() {
        VideoPlayerPage p = I;
        I = null;
        if (p != null) p.release();
    }

    /** 宿主 Activity onPause：暂停播放，别在后台继续出声。 */
    public static void onHostPause() {
        VideoPlayerPage p = I;
        if (p != null) p.pauseSoft();
    }

    // ---------------- 界面 ----------------

    private void build() {
        LinearLayout col = Ui.vbox(a);
        col.setBackgroundColor(M3.BG);
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));

        Ui.AppBar bar = Ui.appBar(a, file.getName(), new Runnable() {
            @Override public void run() { closePage(); }
        });
        bar.addText("系统播放器", new View.OnClickListener() {
            @Override public void onClick(View v) { openExternally(); }
        });
        col.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        // 画面区：黑底吃满剩余高度
        FrameLayout stage = new FrameLayout(a);
        stage.setBackgroundColor(0xFF000000);
        vv = new VideoView(a);
        // 居中：VideoView 会按视频宽高比自己缩到合适尺寸，不给 gravity 会贴在左上角
        stage.addView(vv, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        col.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1f));

        // 底部控制条：暂停/播放 + 进度条 + 时间
        LinearLayout ctl = Ui.hbox(a);
        ctl.setGravity(Gravity.CENTER_VERTICAL);
        ctl.setBackgroundColor(M3.SURFACE_CONTAINER);
        ctl.setPadding(Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S2));
        playBtn = Ui.button(a, "暂停", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { toggle(); }
        });
        ctl.addView(playBtn, new LinearLayout.LayoutParams(Ui.dp(a, 84), Ui.dp(a, Ui.TOUCH)));

        seek = new SeekBar(a);
        seek.setMax(1);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && prepared && vv != null) {
                    try {
                        vv.seekTo(progress);
                        updateTime(progress, Math.max(1, vv.getDuration()));
                    } catch (Throwable ignored) { }
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) { dragging = false; }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f);
        slp.leftMargin = Ui.dp(a, Ui.S2);
        slp.rightMargin = Ui.dp(a, Ui.S2);
        ctl.addView(seek, slp);

        timeTxt = Ui.num(a, "00:00 / 00:00", 12, M3.ON_SURFACE_VARIANT);
        ctl.addView(timeTxt, new LinearLayout.LayoutParams(Ui.dp(a, 104), -2));
        col.addView(ctl, new LinearLayout.LayoutParams(-1, -2));
    }

    private void start() {
        try {
            vv.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer mp) {
                    if (released) return;
                    try {
                        prepared = true;
                        int dur = mp.getDuration();
                        if (seek != null && dur > 0) seek.setMax(dur);
                        mp.setLooping(false);
                        vv.start();
                        updateTime(0, dur);
                        if (playBtn != null) playBtn.setText("暂停");
                        ui.removeCallbacks(tick);
                        ui.post(tick);
                    } catch (Throwable ignored) { }
                }
            });
            vv.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer mp) {
                    try {
                        if (playBtn != null) playBtn.setText("重播");
                        if (seek != null) seek.setProgress(0);
                        updateTime(0, mp.getDuration());
                    } catch (Throwable ignored) { }
                    ui.removeCallbacks(tick);
                }
            });
            vv.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                    try { Diag.log("vplayer", "应用内播放失败 what=" + what + " extra=" + extra + " file=" + file.getName()); }
                    catch (Throwable ignored) { }
                    failFallback();
                    return true;
                }
            });
            vv.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { toggle(); }
            });
            vv.setVideoURI(Uri.fromFile(file));
            vv.requestFocus();
        } catch (Throwable t) {
            failFallback();
        }
    }

    private void toggle() {
        try {
            if (!prepared || vv == null || released) return;
            if (vv.isPlaying()) {
                vv.pause();
                if (playBtn != null) playBtn.setText("播放");
                ui.removeCallbacks(tick);
                updateTime(vv.getCurrentPosition(), vv.getDuration());
            } else {
                int dur = vv.getDuration();
                if (dur > 0 && vv.getCurrentPosition() >= dur - 200) vv.seekTo(0);
                vv.start();
                if (playBtn != null) playBtn.setText("暂停");
                ui.removeCallbacks(tick);
                ui.post(tick);
            }
        } catch (Throwable ignored) { }
    }

    private void pauseSoft() {
        try {
            if (vv != null && prepared && vv.isPlaying()) {
                vv.pause();
                if (playBtn != null) playBtn.setText("播放");
            }
            ui.removeCallbacks(tick);
        } catch (Throwable ignored) { }
    }

    /** 应用内解不了：只弹一次提示，用户可选系统播放器或取消。 */
    private void failFallback() {
        if (fallbackShown || released) return;
        fallbackShown = true;
        try {
            pauseSoft();
            UiDialog.confirm(a, "应用内播放器解不了这个视频",
                    "可以改用系统播放器打开（可能会再弹出播放器选择）。",
                    "用系统播放器", new Runnable() {
                        @Override public void run() { openExternally(); }
                    },
                    "取消", new Runnable() {
                        @Override public void run() { if (I != null) closePage(); }
                    });
        } catch (Throwable t) {
            if (I != null) closePage();
        }
    }

    private void openExternally() {
        final Activity act = a;
        final File f = file;
        closePage();
        try { ShareUtil.openVideo(act, f); } catch (Throwable ignored) { }
    }

    private void release() {
        released = true;
        ui.removeCallbacks(tick);
        try { if (vv != null) vv.stopPlayback(); } catch (Throwable ignored) { }
        try {
            ViewGroup p = (ViewGroup) root.getParent();
            if (p != null) p.removeView(root);
        } catch (Throwable ignored) { }
    }

    private void updateTime(int posMs, int durMs) {
        if (timeTxt == null) return;
        if (durMs <= 0) durMs = 1;
        if (posMs < 0) posMs = 0;
        timeTxt.setText(fmt(posMs) + " / " + fmt(durMs));
    }

    private static String fmt(int ms) {
        int s = Math.max(0, ms / 1000);
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }
}
