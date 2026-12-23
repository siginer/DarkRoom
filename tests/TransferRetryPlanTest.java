import com.fish.lumixhub.wifi.TransferRetryPlan;

/**
 * 纯 Java 断言测试（不依赖 Android / JUnit），直接在 PC 上跑：
 *
 *   javac -encoding UTF-8 -d build/test-classes \
 *       src/com/fish/lumixhub/wifi/TransferRetryPlan.java tests/TransferRetryPlanTest.java
 *   java -cp build/test-classes TransferRetryPlanTest
 *
 * 覆盖：8 次退避序列、单次封顶、累计约 10 秒、越界参数、单调不减。
 */
public final class TransferRetryPlanTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        // ---- 1. MAX_RETRIES ----
        check("MAX_RETRIES == 8（实际 " + TransferRetryPlan.MAX_RETRIES + "）",
                TransferRetryPlan.MAX_RETRIES == 8);

        // ---- 2. 完整退避序列 ----
        // 300 → 450 → 675 → 1012.5(四舍五入 1013) → 1518.75(1519) → 封顶 2000 …
        long[] want = {300, 450, 675, 1013, 1519, 2000, 2000, 2000};
        for (int i = 0; i < want.length; i++) {
            long got = TransferRetryPlan.delayForRetry(i);
            check("retryIndex=" + i + " → " + want[i] + "ms（实际 " + got + "ms）", got == want[i]);
        }

        // ---- 3. 单次封顶 2000ms ----
        for (int i = 0; i < TransferRetryPlan.MAX_RETRIES; i++) {
            long got = TransferRetryPlan.delayForRetry(i);
            check("retryIndex=" + i + " 未超过封顶 2000ms（实际 " + got + "ms）", got <= 2000L);
        }

        // ---- 4. 累计等待约 10 秒（9957ms，允许 9.0~10.5s 区间）----
        long total = 0;
        for (int i = 0; i < TransferRetryPlan.MAX_RETRIES; i++) total += TransferRetryPlan.delayForRetry(i);
        check("累计等待 " + total + "ms 落在 9000..10500ms", total >= 9000L && total <= 10500L);
        check("totalWaitMs() 与逐项求和一致（" + TransferRetryPlan.totalWaitMs() + "）",
                TransferRetryPlan.totalWaitMs() == total);

        // ---- 5. 单调不减 ----
        long prev = 0;
        boolean monotonic = true;
        for (int i = 0; i < TransferRetryPlan.MAX_RETRIES; i++) {
            long cur = TransferRetryPlan.delayForRetry(i);
            if (cur < prev) monotonic = false;
            prev = cur;
        }
        check("退避序列单调不减", monotonic);

        // ---- 6. 越界参数一律 2000ms ----
        int[] outOfRange = {-1, -7, Integer.MIN_VALUE,
                TransferRetryPlan.MAX_RETRIES, TransferRetryPlan.MAX_RETRIES + 1,
                100, Integer.MAX_VALUE};
        for (int idx : outOfRange) {
            long got = TransferRetryPlan.delayForRetry(idx);
            check("越界 retryIndex=" + idx + " → 2000ms（实际 " + got + "ms）", got == 2000L);
        }

        // ---- 7. 真机场景：OBJ 后 Count=0，模拟补查在第 3 次才拿到照片 ----
        // 第 1 次查询是 OBJ 后 100ms 的初始检查，之后每次补查前才按序列等待；
        // 照片在第 4 次查询（初始 + 3 次补查）才出现时，累计退避等待应为 300+450+675 = 1425ms。
        int checks = 1;
        long waited = 0;
        for (int i = 0; i < TransferRetryPlan.MAX_RETRIES && checks < 4; i++) {
            waited += TransferRetryPlan.delayForRetry(i);
            checks++;
        }
        check("OBJ→Count=0 场景：第 4 次查询前累计退避 1425ms（实际 " + waited + "ms）", waited == 1425L);
        check("该场景用掉 " + checks + " 次查询，仍在上限内", checks <= TransferRetryPlan.MAX_RETRIES + 1);

        System.out.println();
        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        System.out.println("退避序列：" + dumpSequence());
        System.out.println("累计等待：" + TransferRetryPlan.totalWaitMs() + "ms");
        if (failed > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    private static String dumpSequence() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < TransferRetryPlan.MAX_RETRIES; i++) {
            if (i > 0) sb.append(" / ");
            sb.append(TransferRetryPlan.delayForRetry(i)).append("ms");
        }
        return sb.toString();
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
