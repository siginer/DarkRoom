import com.fish.lumixhub.wifi.AutoTransferState;
import com.fish.lumixhub.wifi.AutoTransferState.Action;

/**
 * 纯 Java 断言测试（不依赖 Android / JUnit），直接在 PC 上跑：
 *
 *   javac -encoding UTF-8 -d build/test-classes \
 *       src/com/fish/lumixhub/wifi/AutoTransferState.java tests/AutoTransferStateTest.java
 *   java -cp build/test-classes AutoTransferStateTest
 *
 * 覆盖：官方状态 0..5、越界/未知值，以及"旧布尔判定会把 2 误判成停止"。
 */
public final class AutoTransferStateTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        // ---- 1. 官方 0..5 映射（0 是空操作：官方比较链只有 1/2/3/4/5 分叉）----
        expect("value=0 → NOOP", Action.NOOP, AutoTransferState.actionFor(0));
        expect("value=1 → START", Action.START, AutoTransferState.actionFor(1));
        expect("value=2 → REFRESH_SETTING", Action.REFRESH_SETTING, AutoTransferState.actionFor(2));
        expect("value=3 → READY", Action.READY, AutoTransferState.actionFor(3));
        expect("value=4 → ERROR", Action.ERROR, AutoTransferState.actionFor(4));
        expect("value=5 → ERROR", Action.ERROR, AutoTransferState.actionFor(5));

        // ---- 2. 未知值 ----
        int[] unknown = {-1, 6, 7, 52, 255, 256, Integer.MAX_VALUE};
        for (int u : unknown) {
            expect("unknown " + u + " → UNKNOWN", Action.UNKNOWN, AutoTransferState.actionFor(u));
        }

        // ---- 3. 只有 4 / 5 允许清掉"已启动"；0 是空操作，不得清 ----
        for (int v = 0; v <= 5; v++) {
            boolean stops = AutoTransferState.actionFor(v) == Action.STOP
                    || AutoTransferState.actionFor(v) == Action.ERROR;
            boolean shouldStop = (v == 4 || v == 5);
            check("value=" + v + " 清启动标记=" + stops + "（期望 " + shouldStop + "）", stops == shouldStop);
        }
        check("value=0 不是 STOP", AutoTransferState.actionFor(0) != Action.STOP);

        // ---- 4. 官方状态 2/3 都必须读设置 ----
        for (int v = 0; v <= 5; v++) {
            boolean expected = (v == 2 || v == 3);
            check("value=" + v + " 读取待传设置=" + AutoTransferState.shouldReadSetting(v)
                    + "（期望 " + expected + "）", AutoTransferState.shouldReadSetting(v) == expected);
        }
        check("未知值不触发设置读取", !AutoTransferState.shouldReadSetting(9));

        // ---- 5. 旧布尔判定的缺陷：2 被误判成停止 ----
        check("旧判定 legacyStartedFlag(2)==false（这就是误判）",
                !AutoTransferState.legacyStartedFlag(2));
        check("新判定 actionFor(2)!=STOP", AutoTransferState.actionFor(2) != Action.STOP);

        // ---- 5. 真实序列复现：1(启动) → 2(要求读设置) → 3(ready) ----
        boolean started = simulate(new int[]{1, 2, 3});
        check("序列 1→2→3 后 started 仍为 true（收到 2 不许停）", started);

        // 旧逻辑走同一条序列会被打断
        boolean legacy = legacySimulate(new int[]{1, 2, 3});
        check("同一序列旧布尔逻辑会停在 value=2（started=false）", !legacy);

        // 0 是空操作：官方不改状态，我们也不改
        check("序列 1→0 后 started 仍为 true（官方对 0 无动作）", simulate(new int[]{1, 0}));
        // 4/5 明确错误
        check("序列 1→4 后 started=false", !simulate(new int[]{1, 4}));
        check("序列 1→5 后 started=false", !simulate(new int[]{1, 5}));
        // 未知值不改变状态
        check("序列 1→9(未知) 后 started 保持 true", simulate(new int[]{1, 9}));
        check("序列 1→3→9(未知) 后 started 保持 true", simulate(new int[]{1, 3, 9}));

        // ---- 6. 标签不为空 ----
        for (Action a : Action.values()) {
            check("label(" + a + ") 非空", AutoTransferState.label(a) != null
                    && AutoTransferState.label(a).length() > 0);
        }

        System.out.println();
        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    /** 按改造后的 CamBle 语义模拟 started 变化。 */
    private static boolean simulate(int[] values) {
        boolean started = false;
        for (int v : values) {
            switch (AutoTransferState.actionFor(v)) {
                case STOP:
                case ERROR:
                    started = false;
                    break;
                case START:
                    started = true;
                    break;
                default:
                    // REFRESH_SETTING / READY / UNKNOWN：不得改变 started
                    break;
            }
        }
        return started;
    }

    /** 0.5.22 的行为：started = (value == 1)。 */
    private static boolean legacySimulate(int[] values) {
        boolean started = false;
        for (int v : values) started = AutoTransferState.legacyStartedFlag(v);
        return started;
    }

    private static void expect(String name, Action want, Action got) {
        check(name + "（实际 " + got + "）", want == got);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  [PASS] " + name);
        } else {
            failed++;
            System.out.println("  [FAIL] " + name);
        }
    }
}
