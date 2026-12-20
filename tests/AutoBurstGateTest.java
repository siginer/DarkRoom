import com.fish.lumixhub.wifi.AutoBurstGate;

/** AutoBurstGate 纯 Java 单测（不依赖 Android / JUnit）。 */
public final class AutoBurstGateTest {
    private static int pass, fail;
    private static void eq(String name, Object want, Object got) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (ok) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + " 期望=" + want + " 实际=" + got); }
    }
    public static void main(String[] args) {
        // 默认构造：单张只等 FIRST_QUIET，连拍才切到 QUIET
        eq("默认观察窗口 1.5s", 1500L, AutoBurstGate.FIRST_QUIET_MS);
        eq("默认整组静默 6s", 6000L, AutoBurstGate.QUIET_MS);
        eq("默认封顶 18s", 18000L, AutoBurstGate.MAX_WAIT_MS);
        AutoBurstGate s = new AutoBurstGate();
        eq("单张：首事件 1.5s 后检查", 1500L, s.onEvent(0));
        eq("单张：不是 burst", false, s.isBurst());
        eq("单张：1499 还差 1ms", 1L, s.dueIn(1499));
        eq("单张：1500 到点", 0L, s.dueIn(1500));
        s.clear();
        eq("清理后不挂起", false, s.pending());

        // 两张在观察窗内到达 → burst，静默窗口重置为 6s
        AutoBurstGate b = new AutoBurstGate();
        eq("第 1 张 at=0 → 等 1500", 1500L, b.onEvent(0));
        eq("第 2 张 at=700（窗内）→ burst，等 6000", 6000L, b.onEvent(700));
        eq("burst 标记", true, b.isBurst());
        eq("at=1000 第 3 张 → due=7000", 6000L, b.onEvent(1000));
        eq("t=6999 还差 1ms", 1L, b.dueIn(6999));
        eq("t=7000 到点", 0L, b.dueIn(7000));
        b.clear();
        eq("清理后 burst 复位", false, b.isBurst());

        // 单张在 1.5s 放行后再来的第二张，属于下一次独立事件
        AutoBurstGate n = new AutoBurstGate();
        eq("第一张 at=0", 1500L, n.onEvent(0));
        eq("放行点 t=1500", 0L, n.dueIn(1500));
        n.clear();
        eq("t=1600 新事件重新按单张 1500", 1500L, n.onEvent(1600));
        eq("此时不是 burst", false, n.isBurst());

        // 连续来 5 张：最后一张后等满 6s；最长封顶
        AutoBurstGate g = new AutoBurstGate();
        g.onEvent(0); g.onEvent(300); g.onEvent(600); g.onEvent(900);
        eq("第 5 张 at=1200 → due=7200", 6000L, g.onEvent(1200));
        eq("t=7199 还差 1ms", 1L, g.dueIn(7199));
        eq("t=7200 到点", 0L, g.dueIn(7200));

        AutoBurstGate cap = new AutoBurstGate(1500, 6000, 12000);
        cap.onEvent(0); cap.onEvent(100);
        eq("封顶前持续来事件 at=6000 → due=12000", 6000L, cap.onEvent(6000));
        eq("at=11000 新事件 → 封顶 12000，只剩 1000", 1000L, cap.onEvent(11000));
        eq("t=12000 到点", 0L, cap.dueIn(12000));

        // 旧两参构造保持原语义（两段相同）
        AutoBurstGate old = new AutoBurstGate(5000, 15000);
        eq("旧构造首事件 5000", 5000L, old.onEvent(0));
        eq("旧构造 due=3000 再报 5000", 5000L, old.onEvent(3000));
        old.clear();
        eq("旧构造清理", false, old.pending());
        System.out.println("AutoBurstGateTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }
}
