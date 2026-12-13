import com.fish.lumixhub.LumixQ0;

/**
 * LumixQ0 纯 Java 单测（不依赖 Android / JUnit）。
 *
 * 编译运行：
 *   javac -encoding UTF-8 -d build/test-classes src/com/fish/lumixhub/LumixCodes.java \
 *       src/com/fish/lumixhub/LumixQ0.java tests/LumixQ0Test.java
 *   java -cp build/test-classes LumixQ0Test
 *
 * 覆盖：标准帧、带对焦框与图标区的帧（固定偏移会错位的那种）、设置块缺失、
 * 曝光字 0xffff 回头部字节、块被截断、metaLen 越界，以及「任何长度都不抛异常」。
 */
public final class LumixQ0Test {

    private static int pass;
    private static int fail;

    public static void main(String[] args) {
        standardFrame();
        focusFramesAndIcons();
        noSettingsBlock();
        exposureSentinel();
        truncated();
        neverThrows();
        System.out.println("LumixQ0Test: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    // ---------------- 帧构造 ----------------

    private static final int[] BLOCK = {
            0x8001,        // 0  exposure 字（-1/3 EV）
            400,           // 1  iso
            0x8008,        // 2  whitebalance
            3,             // 3  recmode2
            0x0001,        // 4  photostyle
            2,             // 5  focusmode
            4,             // 6  quality
            2,             // 7  aspect
            1,             // 8  lightmetering
            2,             // 9  liveviewsize
            1,             // 10 operate
            1              // 11 pictureformat
    };

    private static int blockStart(int nff, int nic) { return 119 + nff * 16 + nic; }

    private static byte[] frame(int nff, int nic, int nsv, int av, int tv, int expByte, int focusDist) {
        byte[] pkt = new byte[1024];
        int c = 32;
        pkt[c + 4] = 7;                       // zoomPos
        pkt[c + 15] = (byte) nff;             // 对焦框数
        c += 16 + nff * 16;
        put16(pkt, c + 8, av);
        put16(pkt, c + 20, tv & 0xFFFF);
        c += 36;
        pkt[c] = (byte) expByte;
        put16(pkt, c + 1, focusDist);
        c += 5;
        pkt[c] = (byte) nic;
        c += 1 + nic;
        c += 28;
        pkt[c] = (byte) nsv;
        c += 1;
        int bs = c;
        put16(pkt, bs, BLOCK[0]);
        put32(pkt, bs + 4, BLOCK[1]);
        put16(pkt, bs + 10, BLOCK[2]);
        put16(pkt, bs + 14, BLOCK[3]);
        put16(pkt, bs + 18, BLOCK[4]);
        put16(pkt, bs + 20, BLOCK[5]);
        put16(pkt, bs + 22, BLOCK[6]);
        put16(pkt, bs + 28, BLOCK[7]);
        put16(pkt, bs + 34, BLOCK[8]);
        pkt[bs + 36] = (byte) BLOCK[9];
        pkt[bs + 38] = (byte) BLOCK[10];
        put16(pkt, bs + 54, BLOCK[11]);
        int metaLen = bs + 75 - 32;
        put16(pkt, 30, metaLen);
        return pkt;
    }

    private static int metaLenOf(int nff, int nic) { return blockStart(nff, nic) + 75 - 32; }

    private static void put16(byte[] b, int off, int v) {
        b[off] = (byte) ((v >> 8) & 0xFF);
        b[off + 1] = (byte) (v & 0xFF);
    }

    private static void put32(byte[] b, int off, long v) {
        put16(b, off, (int) ((v >> 16) & 0xFFFF));
        put16(b, off + 2, (int) (v & 0xFFFF));
    }

    // ---------------- 用例 ----------------

    private static void standardFrame() {
        byte[] pkt = frame(0, 0, 73, 768, 1784, -2, 1234);
        LumixQ0.Info q = LumixQ0.parse(pkt, metaLenOf(0, 0));
        true_("标准帧解出", q.ok);
        true_("标准帧设置块解出", q.hasSettings);
        eq("zoomPos", 7, q.zoomPos);
        eq("avCur256", 768, q.avCur256);
        eq("tvCur256", 1784, q.tvCur256);
        eq("快门读数", "1/125", q.shutterLabel);
        eq("光圈读数", "F2.8", q.apertureLabel);
        eq("对焦距离", 1234, q.focusDistance);
        eq("曝光 1/3 档", -1, q.evThirds);
        eq("曝光读数", "-0.3", q.evLabel);
        eq("ISO 数值", 400L, q.iso);
        eq("ISO 读数", "400", q.isoLabel);
        eq("白平衡数值", 0x8008, q.wb);
        eq("白平衡读数", "阴天", q.wbLabel);
        eq("模式数值", 3, q.recmode2);
        eq("模式读数", "M", q.modeLabel);
        eq("照片风格数值", 1, q.photoStyle);
        eq("照片风格读数", "生动", q.photoStyleLabel);
        eq("对焦模式数值", 2, q.focusMode);
        eq("画质数值", 4, q.quality);
        eq("画质读数", "RAW+FINE", q.qualityLabel);
        eq("画幅数值", 2, q.aspect);
        eq("画幅读数", "3:2", q.aspectLabel);
        eq("测光数值", 1, q.metering);
        eq("测光读数", "多重", q.meteringLabel);
        eq("取景尺寸数值", 2, q.liveviewSize);
        eq("取景尺寸读数", "精细", q.lvQualityLabel);
        eq("操作优先级", 1, q.operate);
        eq("存储格式数值", 1, q.pictureFormat);
        eq("存储格式读数", "RAW+JPEG/HEIF", q.pictureFormatLabel);
        eq("设置条目数", 73, q.nsv);
    }

    private static void focusFramesAndIcons() {
        // 两格对焦框 + 3 字节图标区：固定偏移会整体错位，游标版应该照常解出来
        byte[] pkt = frame(2, 3, 73, 1024, 3320, 1, 555);
        LumixQ0.Info q = LumixQ0.parse(pkt, metaLenOf(2, 3));
        true_("带对焦框的帧解出", q.ok);
        true_("带对焦框的设置块解出", q.hasSettings);
        eq("带对焦框 avCur", 1024, q.avCur256);
        eq("带对焦框 tvCur", 3320, q.tvCur256);
        eq("带对焦框快门读数", "1/8000", q.shutterLabel);
        eq("带对焦框光圈读数", "F4", q.apertureLabel);
        eq("带对焦框白平衡读数", "阴天", q.wbLabel);
        eq("带对焦框 ISO 读数", "400", q.isoLabel);
        eq("带对焦框对焦距离", 555, q.focusDistance);
    }

    private static void noSettingsBlock() {
        byte[] pkt = frame(0, 0, 10, 768, 1784, -2, 100);
        LumixQ0.Info q = LumixQ0.parse(pkt, metaLenOf(0, 0));
        true_("头部仍解出", q.ok);
        true_("设置块没解出", !q.hasSettings);
        eq("快门读数仍在", "1/125", q.shutterLabel);
        eq("曝光回头部字节", -2, q.evThirds);
        eq("曝光读数", "-0.7", q.evLabel);
        eq("白平衡没读到", -1, q.wb);
        eq("白平衡读数为空", "", q.wbLabel);
    }

    private static void exposureSentinel() {
        byte[] pkt = frame(0, 0, 73, 768, 1784, 2, 100);
        put16(pkt, blockStart(0, 0), 0xffff);      // 曝光字 0xffff → 回头部字节
        LumixQ0.Info q = LumixQ0.parse(pkt, metaLenOf(0, 0));
        eq("0xffff 用头部曝光字节", 2, q.evThirds);
        eq("0xffff 曝光读数", "+0.7", q.evLabel);
    }

    private static void truncated() {
        byte[] pkt = frame(0, 0, 73, 768, 1784, -2, 1234);
        LumixQ0.Info q = LumixQ0.parse(pkt, 40);
        true_("截断时不谎称解出", !q.ok);
        true_("截断时没有设置块", !q.hasSettings);
        eq("截断时读数为空", "", q.shutterLabel);
        true_("null 包安全", !LumixQ0.parse(null, 100).ok);
        true_("metaLen 0 安全", !LumixQ0.parse(pkt, 0).ok);
        true_("负 metaLen 安全", !LumixQ0.parse(pkt, -5).ok);
    }

    private static void neverThrows() {
        byte[] pkt = frame(1, 2, 73, 768, 1784, -2, 1234);
        int bad = 0;
        for (int len = 0; len <= pkt.length; len++) {
            try {
                LumixQ0.parse(pkt, len);
            } catch (Throwable t) {
                bad++;
                System.out.println("  FAIL metaLen=" + len + " 抛异常：" + t);
            }
        }
        true_("任何 metaLen 都不抛异常", bad == 0);
        true_("空数组安全", !LumixQ0.parse(new byte[0], 100).ok);
    }

    // ---------------- 工具 ----------------

    private static void eq(String name, String expect, String got) {
        if (expect == null ? got == null : expect.equals(got)) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "：期望 [" + expect + "]，实际 [" + got + "]"); }
    }

    private static void eq(String name, int expect, int got) {
        if (expect == got) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "：期望 " + expect + "，实际 " + got); }
    }

    private static void eq(String name, long expect, long got) {
        if (expect == got) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name + "：期望 " + expect + "，实际 " + got); }
    }

    private static void true_(String name, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + name); }
        else { fail++; System.out.println("  FAIL " + name); }
    }
}
