import com.fish.lumixhub.wifi.DtlsSeqWindow;

/**
 * DtlsSeqWindow 纯 Java 单测：
 *   javac -encoding UTF-8 -d build/test-classes src/com/fish/lumixhub/wifi/DtlsSeqWindow.java tests/DtlsSeqWindowTest.java
 *   java -cp build/test-classes DtlsSeqWindowTest
 */
public final class DtlsSeqWindowTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        basic();
        reorderAndReplay();
        windowBoundary();
        shiftKeepsSeenBits();
        acceptableDoesNotMutate();
        System.out.println("DtlsSeqWindowTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    private static void basic() {
        DtlsSeqWindow w = new DtlsSeqWindow();
        check("初始空窗口接受 seq 0", w.acceptable(0));
        w.reset(0);
        check("握手后 reset(0)：seq 0 视为已收", !w.acceptable(0));
        check("reset(0)：seq 1 可收", w.acceptable(1));
        w.mark(1);
        check("mark(1) 后重复 1 被拒", !w.acceptable(1));
        check("mark(1) 后 seq 2 可收", w.acceptable(2));
    }

    private static void reorderAndReplay() {
        DtlsSeqWindow w = new DtlsSeqWindow();
        w.reset(0);
        w.mark(1);
        w.mark(5);
        check("乱序：2 仍可收", w.acceptable(2));
        check("乱序：3 仍可收", w.acceptable(3));
        check("乱序：4 仍可收", w.acceptable(4));
        check("重放：5 被拒", !w.acceptable(5));
        check("重放：1 被拒", !w.acceptable(1));
        check("太旧：0 被拒", !w.acceptable(0));
        w.mark(3);
        check("mark(3) 后 3 被拒", !w.acceptable(3));
        check("mark(3) 后 2 仍可收", w.acceptable(2));
        w.mark(2);
        w.mark(4);
        check("补齐后 1..5 全部被拒", !w.acceptable(1) && !w.acceptable(2) && !w.acceptable(3)
                && !w.acceptable(4) && !w.acceptable(5));
        check("补齐后 6 可收", w.acceptable(6));
    }

    private static void windowBoundary() {
        DtlsSeqWindow w = new DtlsSeqWindow();
        w.reset(0);
        w.mark(1);
        w.mark(100);           // 跳得比窗口大：窗口整体平移
        check("大跳后 100 已收", !w.acceptable(100));
        check("大跳后 101 可收", w.acceptable(101));
        check("大跳后 diff=63（37）可收", w.acceptable(37));
        check("大跳后 diff=64（36）被拒", !w.acceptable(36));
        check("大跳后 1 被挤出窗口", !w.acceptable(1));
    }

    private static void shiftKeepsSeenBits() {
        DtlsSeqWindow w = new DtlsSeqWindow();
        w.reset(10);
        w.mark(12);
        check("shift：11 未收可收", w.acceptable(11));
        check("shift：10 已收被拒", !w.acceptable(10));
        check("shift：12 已收被拒", !w.acceptable(12));
        w.mark(11);
        w.mark(70);            // shift = 58 < 64：旧窗口里已收的 10/11/12 要跟着平移
        check("平移后 70 已收", !w.acceptable(70));
        check("平移后 71 可收", w.acceptable(71));
        check("平移后 12（diff=58）仍记得已收", !w.acceptable(12));
        check("平移后 11（diff=59）仍记得已收", !w.acceptable(11));
        check("平移后 10（diff=60）仍记得已收", !w.acceptable(10));
        check("平移后 9（diff=61，未收）可收", w.acceptable(9));
        check("平移后 7（diff=63，未收）可收", w.acceptable(7));
        check("平移后 6（diff=64）被拒", !w.acceptable(6));
    }

    private static void acceptableDoesNotMutate() {
        DtlsSeqWindow w = new DtlsSeqWindow();
        w.reset(0);
        // 模拟：seq 5 的包收到但解密失败 → 只预检不记账，窗口不能被它推进
        check("预检 5 可收", w.acceptable(5));
        check("再预检 5 仍可收（未记账）", w.acceptable(5));
        check("预检 5 不把中间 2..4 挤掉", w.acceptable(2) && w.acceptable(3) && w.acceptable(4));
        check("预检 5 不把最高序号推进到 5：6 本来就可收", w.acceptable(6));
        w.mark(1);
        check("记账 1 后 5 仍可收（失败包没占位）", w.acceptable(5));
    }

    private static void check(String name, boolean ok) {
        if (ok) { pass++; }
        else { fail++; System.out.println("FAIL " + name); }
    }
}
