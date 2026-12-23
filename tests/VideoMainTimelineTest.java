import com.fish.lumixhub.VideoMainClip;
import com.fish.lumixhub.VideoMainTimeline;
import com.fish.lumixhub.VideoMotion;

public class VideoMainTimelineTest {
    static int pass = 0, fail = 0;
    static void ok(String n, boolean c) { if (c) pass++; else { fail++; System.out.println("FAIL " + n); } }
    static void eq(String n, long e, long a) { if (e == a) pass++; else { fail++; System.out.println("FAIL " + n + " exp=" + e + " act=" + a); } }
    static VideoMainClip clip(long srcIn, long dur, long start, long srcDur) {
        VideoMainClip c = new VideoMainClip(srcIn, dur, start);
        c.srcDurUs = srcDur;
        return c;
    }
    public static void main(String[] args) {
        VideoMainTimeline tl = new VideoMainTimeline();
        tl.clips.add(clip(0, 1000000L, 0L, 10000000L));
        tl.clips.add(clip(2000000L, 1000000L, 2000000L, 10000000L));   // 中间留 1s 空隙
        tl.clips.add(clip(4000000L, 1000000L, 3000000L, 10000000L));   // 紧接第二段
        eq("总长按最后一段结束", 4000000L, tl.totalUs());
        eq("第1段命中", 0, tl.indexAt(500000L));
        eq("空隙返回-1", -1, tl.indexAt(1500000L));
        eq("第2段命中", 1, tl.indexAt(2500000L));
        eq("第3段命中", 2, tl.indexAt(3900000L));
        eq("末尾等于总长不算命中", -1, tl.indexAt(4000000L));
        ok("有间隙不做转场", tl.boundaryUs(0) < 0L);
        eq("紧邻段有转场边界", 3000000L, tl.boundaryUs(1));
        eq("最后一段无边界", -1L, tl.boundaryUs(2));
        eq("源时间映射含入点", 2700000L, tl.clips.get(1).sourceAt(2700000L));

        // 拖动不补位、不重叠
        VideoMainTimeline m = new VideoMainTimeline();
        m.clips.add(clip(0, 1000000L, 0L, 10000000L));
        m.clips.add(clip(0, 1000000L, 2000000L, 10000000L));
        m.clips.add(clip(0, 1000000L, 4000000L, 10000000L));
        m.move(1, 500000L);       // 往前拖，不能压到第一段末尾 1s
        eq("往前夹到前段末尾", 1000000L, m.clips.get(1).startUs);
        m.move(1, 3500000L);      // 往后拖，不能压到第三段 4s（需留 1s）
        eq("往后夹到后段之前", 3000000L, m.clips.get(1).startUs);
        eq("拖动第二段不影响第三段位置", 4000000L, m.clips.get(2).startUs);
        eq("拖动第二段不影响第一段位置", 0L, m.clips.get(0).startUs);

        // 删除留空隙不自动补位
        m.remove(1);
        eq("删除后第三段不左移", 4000000L, m.clips.get(1).startUs);
        eq("删除后留下空隙", -1, m.indexAt(2500000L));
        eq("删除后总长不变（末段仍在4s）", 5000000L, m.totalUs());

        // 裁剪约束
        VideoMainTimeline t = new VideoMainTimeline();
        t.clips.add(clip(1000000L, 1000000L, 1000000L, 10000000L)); // 1s..2s, srcIn=1s
        t.clips.add(clip(0L, 1000000L, 3000000L, 10000000L));       // 3s..4s
        eq("左端最远退到源0点", 0L, t.trimLeft(0, 0L));
        eq("左端裁剪后源入点归0", 0L, t.clips.get(0).srcInUs);
        eq("左端裁剪后右端保持2s", 2000000L, t.clips.get(0).endUs());
        t.trimLeft(0, 1500000L);
        eq("左端不能短于最小时长", 1500000L, t.clips.get(0).startUs);
        eq("左端右移后源入点同步增加", 1500000L, t.clips.get(0).srcInUs);
        eq("右端不能越过下一段起点", 3000000L, t.trimRight(0, 9000000L));
        eq("右端裁后时长", 1500000L, t.clips.get(0).durUs);
        t.trimRight(0, 1100000L);
        eq("右端不能短于最小时长", 2000000L, t.clips.get(0).endUs());

        // 分割
        VideoMainTimeline sp = new VideoMainTimeline();
        VideoMainClip c0 = clip(1000000L, 4000000L, 0L, 10000000L);
        c0.anim.inType = VideoMotion.AN_FADE;
        sp.clips.add(c0);
        eq("切点太靠近左端失败", -1, sp.split(0, 300000L));
        eq("失败后片段数不变", 1, sp.clips.size());
        int ni = sp.split(0, 2000000L);
        eq("分割成功返回右段下标", 1, ni);
        eq("左段时长", 2000000L, sp.clips.get(0).durUs);
        eq("右段源入点", 3000000L, sp.clips.get(1).srcInUs);
        eq("右段时间线紧接左段", 2000000L, sp.clips.get(1).startUs);
        eq("右段时长", 2000000L, sp.clips.get(1).durUs);
        ok("右段拷贝动画", sp.clips.get(1).anim.inType == VideoMotion.AN_FADE);
        eq("分割后两段相接可转场", 2000000L, sp.boundaryUs(0));
        eq("总长保持", 4000000L, sp.totalUs());

        System.out.println("VideoMainTimelineTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }
}
