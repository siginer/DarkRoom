import com.fish.lumixhub.wifi.PreLight;

/**
 * PreLight 纯 Java 单测（不依赖 Android / JUnit）：javac + java 直接跑。
 *
 * 编译运行：
 *   javac -encoding UTF-8 -d build/prelight-test-classes \
 *       src/com/fish/lumixhub/wifi/PreLight.java tests/PreLightTest.java
 *   java -cp build/prelight-test-classes PreLightTest
 *
 * 覆盖：三判据齐备才点亮、相册键（cammode=play）不亮、写卡（sd_access=on）不亮、
 * op 回落熄灭、段内被熄过就不许再亮、6 秒上限与锁定、上限后 op 回落解锁、
 * 灯没连/手动常亮/灯拒点三种拒绝、reset（关开关）熄灭且可重复调用、
 * 大小写与布尔串容错、字段缺失不崩。
 */
public final class PreLightTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        lightsOnAllThree();
        albumKeyDoesNotLight();
        sdOnDoesNotLight();
        opDownTurnsOff();
        cammodePlayTurnsOffAndBlocks();
        maxHoldTurnsOffAndBlocks();
        unlockAfterOpDown();
        sdOnTurnsOff();
        lampNotConnected();
        lampBusyNotStolen();
        lampRejects();
        resetTurnsOff();
        caseAndBoolTolerant();
        missingFields();
        looseGateLightsOnFakePlay();
        looseGateStillBlocksSd();
        looseGateOffOnlyOnOpDown();
        delayHoldsOffLight();
        delayCancelledWhenReleased();
        delayNotAppliedWhenSdOn();
        holdConfigurable();
        confirmWindowBlocksImmediateLight();
        confirmVetoesWhenModeFlips();
        quickTapShorterThanConfirmMisses();
        flashClampNeverNegative();
        postOffDelaysTurnOff();
        postOffCancelledByNewPress();
        postOffKeepsBlockOnMaxHold();
        postOffResetClearsPending();
        postOffClamp();
        minGapBlocksRepeat();
        minGapAllowsAfterElapsed();
        minGapZeroDisabled();
        minGapClamp();

        System.out.println("PreLightTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    // ================= 用例 =================

    private static void lightsOnAllThree() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        PreLight.Event e = p.onState("true", "rec", "off", 1000);
        eq("三判据齐备 → 点亮", PreLight.ON, e == null ? -1 : e.act);
        eq("三判据齐备 → 原因", "op-up", e == null ? "" : e.reason);
        true_("三判据齐备 → 灯收到一次点亮", lamp.ons == 1);
        true_("三判据齐备 → 状态是亮", p.lit());
        eq("三判据齐备 → held=0", 0L, e == null ? -1L : e.heldMs);
    }

    private static void albumKeyDoesNotLight() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        PreLight.Event e = p.onState("true", "play", "off", 1000);
        true_("相册键（cammode=play）不点亮", e == null);
        true_("相册键 → 灯没动", lamp.ons == 0);
    }

    private static void sdOnDoesNotLight() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        PreLight.Event e = p.onState("true", "rec", "on", 1000);
        true_("写卡中（sd=on）不点亮", e == null);
        true_("写卡中 → 灯没动", lamp.ons == 0);
    }

    private static void opDownTurnsOff() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.onState("true", "rec", "off", 1000);
        PreLight.Event e = p.onState("false", "rec", "off", 3400);
        eq("op 回落 → 熄灭", PreLight.OFF, e == null ? -1 : e.act);
        eq("op 回落 → 原因", "op=false", e == null ? "" : e.reason);
        eq("op 回落 → 保持时长", 2400L, e == null ? -1L : e.heldMs);
        true_("op 回落 → 灯收到一次熄灭", lamp.offs == 1);
        true_("op 回落 → 状态是灭", !p.lit());
    }

    private static void cammodePlayTurnsOffAndBlocks() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.onState("true", "rec", "off", 1000);
        PreLight.Event e = p.onState("true", "play", "off", 1500);
        eq("转相册 → 熄灭", PreLight.OFF, e == null ? -1 : e.act);
        eq("转相册 → 原因", "cammode=play", e == null ? "" : e.reason);
        eq("转相册 → 保持时长", 500L, e == null ? -1L : e.heldMs);
        PreLight.Event e2 = p.onState("true", "rec", "off", 1800);
        true_("段内熄过就不许再亮（等 op 回落）", e2 == null && lamp.ons == 1);
    }

    private static void maxHoldTurnsOffAndBlocks() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.onState("true", "rec", "off", 1000);
        PreLight.Event before = p.onState("true", "rec", "off", 1000 + PreLight.MAX_HOLD_MS - 1);
        true_("6 秒差 1ms 还亮着", before == null && p.lit());
        PreLight.Event e = p.onState("true", "rec", "off", 1000 + PreLight.MAX_HOLD_MS);
        eq("到 6 秒 → 熄灭", PreLight.OFF, e == null ? -1 : e.act);
        eq("到 6 秒 → 原因", "max_hold=6000ms", e == null ? "" : e.reason);
        eq("到 6 秒 → 保持时长", (long) PreLight.MAX_HOLD_MS, e == null ? -1L : e.heldMs);
        PreLight.Event e2 = p.onState("true", "rec", "off", 9000);
        true_("超时后 op 还在 → 不许每 6 秒闪一次", e2 == null && lamp.ons == 1);
    }

    private static void unlockAfterOpDown() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.onState("true", "rec", "off", 1000);
        p.onState("true", "rec", "off", 1000 + PreLight.MAX_HOLD_MS); // 超时熄灭 + 锁定
        PreLight.Event e1 = p.onState("false", "rec", "off", 7500);
        true_("解锁前 op 回落不再重复熄灭", e1 == null);
        PreLight.Event e2 = p.onState("true", "rec", "off", 8000);
        eq("op 回落解锁后可以再点亮", PreLight.ON, e2 == null ? -1 : e2.act);
        true_("解锁后灯又收到一次点亮", lamp.ons == 2);
    }

    private static void sdOnTurnsOff() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.onState("true", "rec", "off", 1000);
        PreLight.Event e = p.onState("true", "rec", "on", 1600);
        eq("sd 变 on → 熄灭（这张已经按下去）", PreLight.OFF, e == null ? -1 : e.act);
        eq("sd 变 on → 原因", "sd=on", e == null ? "" : e.reason);
        eq("sd 变 on → 保持时长", 600L, e == null ? -1L : e.heldMs);
    }

    private static void lampNotConnected() {
        Fake lamp = new Fake();
        lamp.connected = false;
        PreLight p = new PreLight(lamp);
        PreLight.Event e = p.onState("true", "rec", "off", 1000);
        true_("灯没连 → 不点亮", e != null && e.dropped());
        eq("灯没连 → 原因", "lamp_not_connected", e == null ? "" : e.reason);
        eq("灯没连 → 计入 drop", 1, p.dropCount());
        // 同一按下段内灯晚连上：还允许补亮，不必等下一次半按
        lamp.connected = true;
        PreLight.Event e2 = p.onState("true", "rec", "off", 1200);
        eq("段内灯连上了 → 补亮", PreLight.ON, e2 == null ? -1 : e2.act);
    }

    private static void lampBusyNotStolen() {
        Fake lamp = new Fake();
        lamp.busy = true;
        PreLight p = new PreLight(lamp);
        PreLight.Event e = p.onState("true", "rec", "off", 1000);
        eq("手动常亮开着 → 不抢，只记 drop", "lamp_busy", e == null ? "" : e.reason);
        true_("手动常亮开着 → 灯没被改写", lamp.ons == 0);
        lamp.busy = false;
        PreLight.Event e2 = p.onState("true", "rec", "off", 1300);
        eq("常亮关了以后同段内可以补亮", PreLight.ON, e2 == null ? -1 : e2.act);
    }

    private static void lampRejects() {
        Fake lamp = new Fake();
        lamp.accept = false;
        PreLight p = new PreLight(lamp);
        PreLight.Event e = p.onState("true", "rec", "off", 1000);
        eq("灯拒点亮 → 只记 drop", "light_rejected", e == null ? "" : e.reason);
        true_("灯拒点亮 → 状态仍是灭", !p.lit());
    }

    private static void resetTurnsOff() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.onState("true", "rec", "off", 1000);
        PreLight.Event e = p.reset("switch_off", 2000);
        eq("关开关 → 熄灭", PreLight.OFF, e == null ? -1 : e.act);
        eq("关开关 → 原因", "switch_off", e == null ? "" : e.reason);
        eq("关开关 → 保持时长", 1000L, e == null ? -1L : e.heldMs);
        PreLight.Event e2 = p.reset("switch_off", 2100);
        true_("重复 reset 不重复熄灭", e2 == null && lamp.offs == 1);
    }

    private static void caseAndBoolTolerant() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        PreLight.Event e = p.onState("TRUE", "Rec", "OFF", 1000);
        eq("大小写不敏感", PreLight.ON, e == null ? -1 : e.act);
    }

    private static void missingFields() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        true_("全缺字段不崩、不亮", p.onState(null, null, null, 1000) == null);
        true_("op 真值但判据缺失 → 不亮", p.onState("true", null, null, 1100) == null);
        true_("灯一直没动", lamp.ons == 0);
        eq("统计：点亮 0 次", 0, p.onCount());
    }

    /** 假 play 兜底：cammode 一直报 play，但 Runner 判定机身确实在拍（宽松判据）。 */
    private static void looseGateLightsOnFakePlay() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        PreLight.Event e = p.onState("true", "play", "off", true, 1000);
        eq("宽松判据：cm=play 也能点亮", PreLight.ON, e == null ? -1 : e.act);
        true_("宽松判据：字段仍如实记录", "play".equals(e == null ? "" : e.cm));
    }

    private static void looseGateStillBlocksSd() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        PreLight.Event e = p.onState("true", "play", "on", true, 1000);
        true_("宽松判据：sd=on 仍然不亮", e == null && lamp.ons == 0);
    }

    /** 宽松态下 cm 一直是 play，不能因为「不是 rec」就每轮熄灭。 */
    private static void looseGateOffOnlyOnOpDown() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.onState("true", "play", "off", true, 1000);
        PreLight.Event keep = p.onState("true", "play", "off", true, 2000);
        true_("宽松判据：cm 一直 play 也不熄灭", keep == null && p.lit());
        PreLight.Event e = p.onState("false", "play", "off", true, 2500);
        eq("宽松判据：op 回落才熄灭", PreLight.OFF, e == null ? -1 : e.act);
        eq("宽松判据：保持时长", 1500L, e == null ? -1L : e.heldMs);
    }

    /** 延迟亮灯：到点之前一律不亮，到点那一轮才亮。 */
    private static void delayHoldsOffLight() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setDelayMs(300);
        PreLight.Event e1 = p.onState("true", "rec", "off", 1000);
        true_("延迟：刚检测到半按不亮", e1 == null && lamp.ons == 0);
        PreLight.Event e2 = p.onState("true", "rec", "off", 1200);
        true_("延迟：未到点仍不亮", e2 == null && lamp.ons == 0);
        PreLight.Event e3 = p.onState("true", "rec", "off", 1300);
        eq("延迟：到点才亮", PreLight.ON, e3 == null ? -1 : e3.act);
        true_("延迟：灯确实收到一次点亮", lamp.ons == 1);
        eq("延迟：保持时长从真正点亮算起", 0L, e3 == null ? -1L : e3.heldMs);
    }

    /** 延迟期内松手：这次就不该亮，而且下一次半按要重新计时。 */
    private static void delayCancelledWhenReleased() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setDelayMs(300);
        p.onState("true", "rec", "off", 1000);          // 排定 1300
        PreLight.Event rel = p.onState("false", "rec", "off", 1100);
        true_("延迟：松手时灯还没亮，不产生熄灭事件", rel == null && lamp.ons == 0);
        PreLight.Event kept = p.onState("true", "rec", "off", 1150);
        true_("延迟：同一段不会因为多次轮询而立刻亮", kept == null && lamp.ons == 0);
        PreLight.Event again = p.onState("true", "rec", "off", 1500);
        eq("延迟：重新按下后计时到点才亮", PreLight.ON, again == null ? -1 : again.act);
    }

    /** 判据不成立时延迟不该被排定，否则条件恢复的瞬间会「补亮」。 */
    private static void delayNotAppliedWhenSdOn() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setDelayMs(300);
        PreLight.Event e = p.onState("true", "rec", "on", 1000);
        true_("延迟：sd=on 不排定点亮", e == null && lamp.ons == 0);
        PreLight.Event e2 = p.onState("true", "rec", "on", 5000);
        true_("延迟：条件持续不成立时也不会补亮", e2 == null && lamp.ons == 0);
    }

    /** 自动灭灯时长可配置：设置 1200ms 就按 1200ms 算。 */
    private static void holdConfigurable() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setHoldMs(1200);
        p.onState("true", "rec", "off", 1000);
        PreLight.Event before = p.onState("true", "rec", "off", 2100);
        true_("自动灭灯：1200ms 差 100ms 还亮着", before == null && p.lit());
        PreLight.Event e = p.onState("true", "rec", "off", 2200);
        eq("自动灭灯：到点熄灭", PreLight.OFF, e == null ? -1 : e.act);
        eq("自动灭灯：原因里带实际时长", "max_hold=1200ms", e == null ? "" : e.reason);
        eq("自动灭灯：保持时长", 1200L, e == null ? -1L : e.heldMs);
    }

    /** 上升沿确认窗口：窗口内一律不亮，到点才亮。 */
    private static void confirmWindowBlocksImmediateLight() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setConfirmMs(150);
        PreLight.Event e1 = p.onState("true", "rec", "off", 1000);
        true_("确认窗口：刚按下不亮", e1 == null && lamp.ons == 0);
        PreLight.Event e2 = p.onState("true", "rec", "off", 1100);
        true_("确认窗口：未到点仍不亮", e2 == null && lamp.ons == 0);
        PreLight.Event e3 = p.onState("true", "rec", "off", 1150);
        eq("确认窗口：到点才亮", PreLight.ON, e3 == null ? -1 : e3.act);
    }

    /** 相册键的真因：op 先到、cammode 晚一步翻 play。确认窗口里 shooting 变 false 就不许亮。 */
    private static void confirmVetoesWhenModeFlips() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setConfirmMs(150);
        p.onState("true", "play", "off", true, 1000);          // 上升沿，shooting 暂为 true
        PreLight.Event e = p.onState("true", "play", "off", false, 1200); // 150ms 后 cammode 翻 play
        true_("确认窗口：cammode 翻走后不亮", e == null && lamp.ons == 0);
    }

    /** 比确认窗口还短的点按不亮 —— 这是这套判据的已知代价。 */
    private static void quickTapShorterThanConfirmMisses() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setConfirmMs(150);
        p.onState("true", "rec", "off", 1000);
        PreLight.Event up = p.onState("false", "rec", "off", 1100);
        true_("超短点按：松开时仍未确认，不亮", up == null && lamp.ons == 0);
        PreLight.Event later = p.onState("true", "rec", "off", 3000);
        true_("超短点按：不会补亮", later == null && lamp.ons == 0);
    }

    /** 灯珠时序参数一律非负：负数落到下限，超出落到上限。 */
    private static void flashClampNeverNegative() {
        eq("脉宽：负数落到下限", 100, PreLight.clampNonNegative(-500, 100, 2000));
        eq("脉宽：0 也落到下限", 100, PreLight.clampNonNegative(0, 100, 2000));
        eq("脉宽：超上限被钳住", 2000, PreLight.clampNonNegative(9999, 100, 2000));
        eq("亮度：负数落到下限", 15, PreLight.clampNonNegative(-1, 15, 30));
        eq("亮度：正常值原样", 25, PreLight.clampNonNegative(25, 15, 30));
    }

    // ================= 快门后保持（flash10） =================

    /** 快门后保持：op 回落不立刻灭，等 postOffMs 到点才灭；held 含保持时间。 */
    private static void postOffDelaysTurnOff() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setPostOffMs(100);
        p.onState("true", "rec", "off", 1000);
        PreLight.Event a = p.onState("false", "rec", "off", 1500);
        true_("保持：op 回落当轮不灭", a == null && p.lit() && lamp.offs == 0);
        PreLight.Event b = p.onState("false", "rec", "off", 1599);
        true_("保持：差 1ms 仍不灭", b == null && p.lit());
        PreLight.Event e = p.onState("false", "rec", "off", 1600);
        eq("保持：到点熄灭", PreLight.OFF, e == null ? -1 : e.act);
        eq("保持：原因沿用触发熄灭的那一个", "op=false", e == null ? "" : e.reason);
        eq("保持：held 含保持时间", 600L, e == null ? -1L : e.heldMs);
        true_("保持：灯收到一次熄灭", lamp.offs == 1);
    }

    /** 保持期内又出现上升沿（连着按第二次）：取消挂起，不叠加、不重发点亮。 */
    private static void postOffCancelledByNewPress() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setPostOffMs(100);
        p.onState("true", "rec", "off", 1000);
        PreLight.Event a = p.onState("false", "rec", "off", 1500);
        true_("保持期：先挂起", a == null && p.lit());
        PreLight.Event b = p.onState("true", "rec", "off", 1550);
        true_("保持期：新按下取消挂起，灯一直亮", b == null && p.lit() && lamp.offs == 0 && lamp.ons == 1);
        PreLight.Event c = p.onState("false", "rec", "off", 2000);
        true_("保持期：再次松手重新挂起", c == null && p.lit());
        PreLight.Event d = p.onState("false", "rec", "off", 2100);
        eq("保持期：重新挂起后到点熄灭", PreLight.OFF, d == null ? -1 : d.act);
        eq("保持期：hold 从第一次点亮算起", 1100L, d == null ? -1L : d.heldMs);
    }

    /** 自动灭灯到点被挂起，熄灭后 op 还在也不许复亮（否则每 holdMs 闪一次）。 */
    private static void postOffKeepsBlockOnMaxHold() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setHoldMs(1000);
        p.setPostOffMs(100);
        p.onState("true", "rec", "off", 1000);
        PreLight.Event a = p.onState("true", "rec", "off", 2000);
        true_("保持：到 1000ms 只挂起不灭", a == null && p.lit());
        PreLight.Event e = p.onState("true", "rec", "off", 2100);
        eq("保持：挂起到点熄灭", PreLight.OFF, e == null ? -1 : e.act);
        eq("保持：原因是自动灭灯", "max_hold=1000ms", e == null ? "" : e.reason);
        PreLight.Event e2 = p.onState("true", "rec", "off", 3000);
        true_("保持：熄灭后 op 仍为 true 也不复亮", e2 == null && lamp.ons == 1 && !p.lit());
    }

    /** reset（关开关/相机断开）要连挂起一起作废，别让旧时刻拖到下一段。 */
    private static void postOffResetClearsPending() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setPostOffMs(100);
        p.onState("true", "rec", "off", 1000);
        p.onState("false", "rec", "off", 1500);
        PreLight.Event r = p.reset("switch_off", 1550);
        eq("保持：reset 立刻熄灭", PreLight.OFF, r == null ? -1 : r.act);
        eq("保持：reset 的原因", "switch_off", r == null ? "" : r.reason);
        PreLight.Event e = p.onState("true", "rec", "off", 1600);
        eq("保持：reset 清掉挂起，新按下能重新亮", PreLight.ON, e == null ? -1 : e.act);
        true_("保持：只点亮一次、没有多出来的熄灭", lamp.ons == 2 && lamp.offs == 1);
    }

    /** 0–500 的区间钳制；0 表示不保持（立即熄灭）。 */
    private static void postOffClamp() {
        PreLight p = new PreLight(new Fake());
        eq("保持：默认 0", 0, p.postOffMs());
        p.setPostOffMs(-40);
        eq("保持：负数落到 0", 0, p.postOffMs());
        p.setPostOffMs(9999);
        eq("保持：超上限钳到 500", 500, p.postOffMs());
        p.setPostOffMs(120);
        eq("保持：正常值原样", 120, p.postOffMs());
    }

    // ================= 闪烁间隔 =================

    /** 间隔内又按一次：这次闪烁被忽略，灯不再亮。 */
    private static void minGapBlocksRepeat() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setMinGapMs(300);
        PreLight.Event e1 = p.onState("true", "rec", "off", 1000);
        eq("间隔：第一次正常点亮", PreLight.ON, e1 == null ? -1 : e1.act);
        p.onState("false", "rec", "off", 1100);                 // 松手 → 熄灭
        PreLight.Event e2 = p.onState("true", "rec", "off", 1200);   // 距上次点亮 200ms
        true_("间隔：不足 N ms 的重复闪烁被忽略", e2 != null && e2.dropped());
        eq("间隔：原因", "gap<300ms", e2 == null ? "" : e2.reason);
        true_("间隔：灯没有再亮", lamp.ons == 1);
        eq("间隔：计入 drop", 1, p.dropCount());
    }

    /** 间隔够了就能再闪。 */
    private static void minGapAllowsAfterElapsed() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setMinGapMs(300);
        p.onState("true", "rec", "off", 1000);
        p.onState("false", "rec", "off", 1100);
        PreLight.Event e = p.onState("true", "rec", "off", 1400);    // 距上次点亮 400ms
        eq("间隔：超过 N ms 可以再闪", PreLight.ON, e == null ? -1 : e.act);
        true_("间隔：灯亮了第二次", lamp.ons == 2);
    }

    /** 0 = 不限制。 */
    private static void minGapZeroDisabled() {
        Fake lamp = new Fake();
        PreLight p = new PreLight(lamp);
        p.setMinGapMs(0);
        p.onState("true", "rec", "off", 1000);
        p.onState("false", "rec", "off", 1050);
        PreLight.Event e = p.onState("true", "rec", "off", 1100);
        eq("间隔：0 = 不限制", PreLight.ON, e == null ? -1 : e.act);
    }

    /** 0–2000 的区间钳制。 */
    private static void minGapClamp() {
        PreLight p = new PreLight(new Fake());
        eq("间隔：默认 0", 0, p.minGapMs());
        p.setMinGapMs(-10);
        eq("间隔：负数落到 0", 0, p.minGapMs());
        p.setMinGapMs(9999);
        eq("间隔：超上限钳到 2000", 2000, p.minGapMs());
        p.setMinGapMs(300);
        eq("间隔：正常值原样", 300, p.minGapMs());
    }

    // ================= 假灯与断言 =================

    private static final class Fake implements PreLight.Light {
        boolean connected = true;
        boolean busy;
        boolean accept = true;
        int ons;
        int offs;

        @Override public boolean connected() { return connected; }
        @Override public boolean busy() { return busy; }
        @Override public boolean lightOn() {
            if (!accept) return false;
            ons++;
            return true;
        }
        @Override public void lightOff() { offs++; }
    }

    private static void true_(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    private static void eq(String what, Object want, Object got) {
        boolean ok = want == null ? got == null : want.equals(got);
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what + "  want=" + want + " got=" + got); }
    }
}
