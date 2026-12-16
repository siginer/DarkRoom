import com.fish.lumixhub.wifi.AutoTransferLedger;
import com.fish.lumixhub.wifi.CamFile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * AutoTransferLedger 纯 Java 单测：
 *   javac -encoding UTF-8 -d build/test-classes src/com/fish/lumixhub/wifi/CamFile.java src/com/fish/lumixhub/wifi/AutoTransferLedger.java tests/AutoTransferLedgerTest.java
 *   java -cp build/test-classes AutoTransferLedgerTest
 */
public final class AutoTransferLedgerTest {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        freshFilters();
        primeAndBaseline();
        successMarksSeen();
        failureCountingAndGiveUp();
        failuresArePerItem();
        nullSafety();
        System.out.println("AutoTransferLedgerTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    private static void freshFilters() {
        AutoTransferLedger l = new AutoTransferLedger();
        CamFile jpg = file("1", "P1000001.JPG", "labfull:1:2:100");
        CamFile heif = file("2", "P1000002.HIF", "labfull:2:6:80");
        CamFile video = file("3", "P1000003.MP4", "labfull:3:2:900");
        video.video = true;
        CamFile raw = file("4", "P1000004.RW2", "labfull:4:1:2000");
        CamFile noUrl = file("5", "P1000005.JPG", null);
        CamFile noId = file("", "P1000006.JPG", "labfull:6:2:10");
        List<CamFile> q = Arrays.asList(jpg, heif, video, raw, noUrl, noId, null);
        List<CamFile> fresh = l.fresh(q);
        eq("只留 JPG/HEIF（跳过视频 / 纯 RAW / 无地址 / 无 id / null）", 2, fresh.size());
        check("JPG 保留", fresh.get(0) == jpg);
        check("HEIF 保留", fresh.get(1) == heif);
        eq("空队列安全", 0, l.fresh(null).size());
        eq("空列表安全", 0, l.fresh(new ArrayList<CamFile>()).size());
    }

    private static void primeAndBaseline() {
        AutoTransferLedger l = new AutoTransferLedger();
        CamFile a = file("1", "A.JPG", "labfull:1:2:10");
        CamFile b = file("2", "B.RW2", "labfull:2:1:20");
        b.video = false;
        CamFile c = file("3", "C.MP4", "labfull:3:2:30");
        c.video = true;
        l.prime(Arrays.asList(a, b, c, null));
        eq("基线记入所有条目", 3, l.seenCount());
        check("基线后 hasSeen", l.hasSeen());
        check("基线 JPG 已见", l.isSeen("1"));
        check("基线 RAW 也在 seen 里（但 fresh 仍会跳过它）", l.isSeen("2"));
        eq("基线后 fresh 为空", 0, l.fresh(Arrays.asList(a, b, c)).size());
        CamFile d = file("4", "D.JPG", "labfull:4:2:40");
        List<CamFile> fresh = l.fresh(Arrays.asList(a, b, c, d));
        eq("基线之后的新照片才进 fresh", 1, fresh.size());
        check("新照片是 D", fresh.get(0) == d);
        l.prime(null);
        eq("null 基线不改账本", 3, l.seenCount());
    }

    private static void successMarksSeen() {
        AutoTransferLedger l = new AutoTransferLedger();
        CamFile a = file("10", "A.JPG", "labfull:10:2:10");
        check("初始未见过", !l.isSeen("10"));
        l.recordFailure("10");
        l.recordFailure("10");
        eq("失败两次计数为 2", 2, l.fails("10"));
        check("失败两次不会被当成已处理", !l.isSeen("10"));
        l.recordSuccess("10");
        check("成功后进 seen", l.isSeen("10"));
        eq("成功后清掉失败计数", 0, l.fails("10"));
        eq("成功后 fresh 不再包含", 0, l.fresh(Arrays.asList(a)).size());
    }

    private static void failureCountingAndGiveUp() {
        AutoTransferLedger l = new AutoTransferLedger();
        String id = "20";
        eq("第 1 次失败", 1, l.recordFailure(id));
        check("未到阈值不放弃", !l.giveUpIfHopeless(id));
        eq("第 2 次失败", 2, l.recordFailure(id));
        check("两次失败仍不放弃", !l.giveUpIfHopeless(id));
        eq("第 3 次失败", 3, l.recordFailure(id));
        check("恰好 3 次：giveUpIfHopeless 返回 true", l.giveUpIfHopeless(id));
        check("放弃后记入 seen", l.isSeen(id));
        eq("放弃后清掉失败计数", 0, l.fails(id));
        check("放弃后再次查询不再返回 true", !l.giveUpIfHopeless(id));
        eq("放弃后 fresh 不再包含", 0, l.fresh(Arrays.asList(file(id, "A.JPG", "labfull:20:2:1"))).size());
        eq("MAX_ITEM_FAILS 常量 = 3", 3, AutoTransferLedger.MAX_ITEM_FAILS);
    }

    private static void failuresArePerItem() {
        AutoTransferLedger l = new AutoTransferLedger();
        l.recordFailure("a");
        l.recordFailure("a");
        l.recordFailure("b");
        eq("a 失败 2 次", 2, l.fails("a"));
        eq("b 失败 1 次", 1, l.fails("b"));
        check("a 还未到阈值", !l.giveUpIfHopeless("a"));
        l.recordSuccess("a");
        check("a 成功后已处理", l.isSeen("a"));
        check("b 不受 a 影响仍可重试", !l.isSeen("b"));
        eq("b 的失败计数保留", 1, l.fails("b"));
    }

    private static void nullSafety() {
        AutoTransferLedger l = new AutoTransferLedger();
        check("null id 不算已见", !l.isSeen(null));
        l.markSeen(null);
        l.markSeen("");
        l.recordSuccess(null);
        eq("null/空 id 不改账本", 0, l.seenCount());
        eq("null id 失败计数 0", 0, l.recordFailure(null));
        check("null id 不放弃", !l.giveUpIfHopeless(null));
        eq("null id 查询失败数 0", 0, l.fails(null));
    }

    private static CamFile file(String id, String name, String originalUrl) {
        CamFile f = new CamFile();
        f.id = id;
        f.name = name;
        f.title = name;
        f.originalUrl = originalUrl;
        return f;
    }

    private static void eq(String name, long want, long got) {
        if (want == got) { pass++; }
        else { fail++; System.out.println("FAIL " + name + ": want=" + want + " got=" + got); }
    }

    private static void check(String name, boolean ok) {
        if (ok) { pass++; }
        else { fail++; System.out.println("FAIL " + name); }
    }
}
