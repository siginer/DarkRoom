import com.fish.lumixhub.VideoAudioClip;
import com.fish.lumixhub.VideoMotion;

public class VideoMotionTest {
    static int pass = 0, fail = 0;
    static void ok(String name, boolean c) { if (c) pass++; else { fail++; System.out.println("FAIL " + name); } }
    static void near(String name, float exp, float act, float eps) { if (Math.abs(exp - act) <= eps) pass++; else { fail++; System.out.println("FAIL " + name + " exp=" + exp + " act=" + act); } }
    static void eq(String name, long exp, long act) { if (exp == act) pass++; else { fail++; System.out.println("FAIL " + name + " exp=" + exp + " act=" + act); } }

    public static void main(String[] args) {
        // ---- 转场 ----
        VideoMotion.Transition tr = new VideoMotion.Transition(VideoMotion.TR_DISSOLVE, 400000L);
        ok("叠化开启", tr.isOn());
        eq("有效转场受短段限制", 300000L, VideoMotion.transitionDurUs(tr, 300000L, 2000000L));
        eq("无效类型不算转场", 0L, VideoMotion.transitionDurUs(new VideoMotion.Transition(9, 400000L), 1000000L, 1000000L));
        eq("无转场", 0L, VideoMotion.transitionDurUs(new VideoMotion.Transition(), 1000000L, 1000000L));
        near("叠化边界前", 0f, VideoMotion.transitionProgress(800000L, 1000000L, 400000L), 1e-4f);
        near("叠化窗口起点", 0f, VideoMotion.transitionProgress(800000L, 1000000L, 400000L), 1e-4f);
        near("叠化边界点", 0.5f, VideoMotion.transitionProgress(1000000L, 1000000L, 400000L), 1e-4f);
        near("叠化窗口内", 0.75f, VideoMotion.transitionProgress(1100000L, 1000000L, 400000L), 1e-4f);
        near("叠化窗口后", -1f, VideoMotion.transitionProgress(1200000L, 1000000L, 400000L), 1e-4f);
        near("dissolve 起点", 0f, VideoMotion.dissolveMix(0f), 1e-5f);
        near("dissolve 中点", 0.5f, VideoMotion.dissolveMix(0.5f), 1e-5f);
        near("dissolve 终点", 1f, VideoMotion.dissolveMix(1f), 1e-5f);
        near("闪黑峰值", 1f, VideoMotion.flashAmount(0.5f), 1e-5f);
        near("闪黑两端", 0f, VideoMotion.flashAmount(0f), 1e-5f);
        near("闪白两端下", 0f, VideoMotion.flashAmount(1f), 1e-5f);

        // ---- 入场 / 出场动画 ----
        VideoMotion.Anim a = new VideoMotion.Anim();
        VideoMotion.Fx fx = new VideoMotion.Fx();
        VideoMotion.clipFx(a, 0L, 1000000L, fx);
        near("默认无动画 alpha", 1f, fx.alpha, 1e-5f);
        near("默认无动画 scale", 1f, fx.scale, 1e-5f);

        a.inType = VideoMotion.AN_FADE; a.inUs = 300000L;
        VideoMotion.clipFx(a, 0L, 1000000L, fx);
        near("淡入起点 alpha=0", 0f, fx.alpha, 1e-5f);
        VideoMotion.clipFx(a, 150000L, 1000000L, fx);
        near("淡入中点", 0.5f, fx.alpha, 1e-5f);
        VideoMotion.clipFx(a, 300000L, 1000000L, fx);
        near("淡入结束", 1f, fx.alpha, 1e-5f);
        VideoMotion.clipFx(a, 600000L, 1000000L, fx);
        near("中段无变化", 1f, fx.alpha, 1e-5f);

        a.reset();
        a.outType = VideoMotion.AN_FADE; a.outUs = 200000L;
        VideoMotion.clipFx(a, 900000L, 1000000L, fx);
        near("淡出中点", 0.5f, fx.alpha, 1e-5f);
        VideoMotion.clipFx(a, 1000000L, 1000000L, fx);
        near("淡出结束", 0f, fx.alpha, 1e-5f);

        a.reset();
        a.inType = VideoMotion.AN_ZOOM; a.inUs = 300000L;
        VideoMotion.clipFx(a, 0L, 1000000L, fx);
        near("放大进入起点", VideoMotion.ZOOM_SMALL, fx.scale, 1e-4f);
        near("放大进入不改 alpha", 1f, fx.alpha, 1e-5f);
        VideoMotion.clipFx(a, 300000L, 1000000L, fx);
        near("放大进入结束", 1f, fx.scale, 1e-4f);

        a.reset();
        a.inType = VideoMotion.AN_LEFT; a.inUs = 200000L;
        VideoMotion.clipFx(a, 0L, 1000000L, fx);
        near("从左滑入起点 dx", -VideoMotion.SLIDE_AMOUNT, fx.dx, 1e-4f);
        near("从左滑入起点 dy", 0f, fx.dy, 1e-5f);
        a.reset();
        a.outType = VideoMotion.AN_RIGHT; a.outUs = 200000L;
        VideoMotion.clipFx(a, 1000000L, 1000000L, fx);
        near("向右滑出终点 dx", VideoMotion.SLIDE_AMOUNT, fx.dx, 1e-4f);

        // 入场 + 出场重叠时叠加
        a.reset();
        a.inType = VideoMotion.AN_FADE; a.inUs = 300000L;
        a.outType = VideoMotion.AN_FADE; a.outUs = 300000L;
        VideoMotion.clipFx(a, 150000L, 300000L, fx);
        near("首尾重叠动画 alpha 相乘", 0.25f, fx.alpha, 1e-4f);
        eq("入场时长不超过片段", 200000L, VideoMotion.inDurUs(a, 200000L));

        // ---- 独立音频片段 ----
        VideoAudioClip ac = VideoAudioClip.create("/x/a.mp3", "a.mp3", 10000000L, 500000L, 2000000L);
        eq("音频起点", 500000L, ac.startUs);
        eq("音频默认时长不超过时间线剩余", 1500000L, ac.durUs);
        ok("音频片段激活", ac.activeAt(500000L) && ac.activeAt(1999999L) && !ac.activeAt(2000000L) && !ac.activeAt(0L));
        eq("音频映射源时间", 700000L, ac.sourceAt(1200000L));
        near("音量默认 1", 1f, ac.gainAt(1000000L), 1e-5f);
        ac.volume = 0.5f;
        ac.fadeInUs = 200000L; ac.fadeOutUs = 400000L;
        near("淡入起点 0", 0f, ac.gainAt(500000L), 1e-5f);
        near("淡入中点", 0.25f, ac.gainAt(600000L), 1e-4f);
        near("淡出中点", 0.25f, ac.gainAt(1800000L), 1e-4f);
        near("片段外 0", 0f, ac.gainAt(3000000L), 1e-5f);
        VideoAudioClip longer = VideoAudioClip.create("/x/b.wav", "b.wav", 5000000L, 0L, 2000000L);
        eq("不自动拉长填满时间线（只取素材时长）", 2000000L, longer.durUs);
        VideoAudioClip shortSrc = VideoAudioClip.create("/x/c.wav", "c.wav", 800000L, 0L, 5000000L);
        eq("短素材不被拉伸到整条时间线", 800000L, shortSrc.durUs);
        eq("未知素材时长返回 0", 0L, VideoAudioClip.defaultDuration(0L, 0L, 1000000L));
        eq("播放头在时间线末尾不加出范围外片段", 0L, VideoAudioClip.defaultDuration(2000000L, 2000000L, 2000000L));
        eq("播放头越过时间线末尾返回 0", 0L, VideoAudioClip.defaultDuration(2000000L, 3000000L, 2000000L));
        VideoAudioClip atEnd = VideoAudioClip.create("/x/e.wav", "e.wav", 2000000L, 2000000L, 2000000L);
        eq("末尾创建时长为 0 供调用方拒绝", 0L, atEnd.durUs);
        VideoAudioClip cp = ac.copy();
        cp.volume = 2f;
        near("copy 独立", 0.5f, ac.volume, 1e-5f);

        System.out.println("VideoMotionTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }
}
