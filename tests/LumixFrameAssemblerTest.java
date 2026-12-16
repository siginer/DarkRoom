import com.fish.lumixhub.wifi.LumixFrameAssembler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * LumixFrameAssembler 纯 Java 单测（不依赖 Android / JUnit）：javac + java 直接跑。
 *
 * 编译运行：
 *   javac -encoding UTF-8 -d build/test-classes src/com/fish/lumixhub/wifi/LumixFrameAssembler.java tests/LumixFrameAssemblerTest.java
 *   java -cp build/test-classes LumixFrameAssemblerTest
 */
public final class LumixFrameAssemblerTest {

    private static int fail;
    private static int pass;
    private static final byte[] MAGIC = {
            (byte) 0xfc, (byte) 0x84, (byte) 0xa7, (byte) 0xd0, (byte) 0xba,
            (byte) 0x76, 0x00, 0x21, (byte) 0xff
    };

    public static void main(String[] args) {
        inOrder();
        outOfOrder();
        duplicateIgnored();
        missingFragmentThenNewFrame();
        metaIsCopiedFromReusedBuffer();
        singlePacketForm();
        legacyHeadWithoutMagic();
        corruptInputsDoNotBreakNextFrame();
        intervalOverflowDropsFrame();
        System.out.println("LumixFrameAssemblerTest: " + pass + " 通过, " + fail + " 失败");
        if (fail > 0) System.exit(1);
    }

    private static void inOrder() {
        final List<byte[]> frames = new ArrayList<byte[]>();
        final List<byte[]> metas = new ArrayList<byte[]>();
        final int[] metaLenSeen = {-1};
        LumixFrameAssembler a = new LumixFrameAssembler(new LumixFrameAssembler.FrameHandler() {
            @Override public void onFrame(byte[] jpeg) { frames.add(jpeg); }
        });
        a.setMetaHandler(new LumixFrameAssembler.MetaHandler() {
            @Override public void onMeta(byte[] packet, int metaLen) {
                metas.add(packet);
                metaLenSeen[0] = metaLen;
            }
        });
        byte[] jpeg = jpeg(200);
        byte[] meta = new byte[]{1, 2, 3, 4, 5, 6};
        feed(a, frag(0, 1, jpeg.length, 0, meta, Arrays.copyOfRange(jpeg, 0, 80)));
        feed(a, frag(1, 1, jpeg.length, 80, new byte[0], Arrays.copyOfRange(jpeg, 80, 140)));
        eq("顺序：前两片还没完不出帧", 0, frames.size());
        feed(a, frag(2, 0, jpeg.length, 140, new byte[0], Arrays.copyOfRange(jpeg, 140, jpeg.length)));
        eq("顺序：三片到齐出一帧", 1, frames.size());
        check("顺序：输出与原始 JPEG 一致", Arrays.equals(jpeg, frames.get(0)));
        eq("顺序：元数据回调一次", 1, metas.size());
        eq("顺序：元数据长度", 6, metaLenSeen[0]);
        check("顺序：元数据内容在 32B 头之后", Arrays.equals(meta, Arrays.copyOfRange(metas.get(0), 32, 38)));
    }

    private static void outOfOrder() {
        final List<byte[]> frames = new ArrayList<byte[]>();
        LumixFrameAssembler a = newAssembler(frames);
        byte[] jpeg = jpeg(150);
        feed(a, frag(0, 1, jpeg.length, 0, new byte[]{9, 8}, Arrays.copyOfRange(jpeg, 0, 50)));
        // 故意先喂「最后一片」，再喂中间缺的那片
        byte[] f3 = frag(3, 0, jpeg.length, 110, new byte[0], Arrays.copyOfRange(jpeg, 110, jpeg.length));
        feed(a, f3);
        eq("乱序：最后一片先到但中间有洞，不出帧", 0, frames.size());
        feed(a, frag(2, 1, jpeg.length, 70, new byte[0], Arrays.copyOfRange(jpeg, 70, 110)));
        eq("乱序：还差第 1 片，不出帧", 0, frames.size());
        feed(a, frag(1, 1, jpeg.length, 50, new byte[0], Arrays.copyOfRange(jpeg, 50, 70)));
        eq("乱序：缺片补齐后出一帧", 1, frames.size());
        check("乱序：输出与原始 JPEG 一致", Arrays.equals(jpeg, frames.get(0)));
    }

    private static void duplicateIgnored() {
        final List<byte[]> frames = new ArrayList<byte[]>();
        LumixFrameAssembler a = newAssembler(frames);
        byte[] jpeg = jpeg(90);
        byte[] f0 = frag(0, 1, jpeg.length, 0, new byte[0], Arrays.copyOfRange(jpeg, 0, 30));
        byte[] f1 = frag(1, 1, jpeg.length, 30, new byte[0], Arrays.copyOfRange(jpeg, 30, 60));
        byte[] f2 = frag(2, 0, jpeg.length, 60, new byte[0], Arrays.copyOfRange(jpeg, 60, jpeg.length));
        feed(a, f0);
        feed(a, f1);
        feed(a, f1);   // 重复分片
        feed(a, f0);   // 头包重放（开始一个新帧后又被顶掉？这里 f0 会 reset 重建）
        // f0 第二次到达会把当前组装的帧重置为只含第 0 片：继续喂 f1/f2 仍能拼回完整帧
        feed(a, f1);
        feed(a, f2);
        eq("重复分片：最终只出一帧", 1, frames.size());
        check("重复分片：内容正确", Arrays.equals(jpeg, frames.get(0)));
    }

    private static void missingFragmentThenNewFrame() {
        final List<byte[]> frames = new ArrayList<byte[]>();
        LumixFrameAssembler a = newAssembler(frames);
        byte[] jpegA = jpeg(120);
        feed(a, frag(0, 1, jpegA.length, 0, new byte[0], Arrays.copyOfRange(jpegA, 0, 40)));
        feed(a, frag(1, 1, jpegA.length, 40, new byte[0], Arrays.copyOfRange(jpegA, 40, 80)));
        // 第 2 片丢了；最后一片先到
        feed(a, frag(3, 0, jpegA.length, 120 - 20, new byte[0], Arrays.copyOfRange(jpegA, 100, 120)));
        eq("缺片：永远不出半帧", 0, frames.size());
        byte[] jpegB = jpeg(60);
        feed(a, frag(0, 1, jpegB.length, 0, new byte[0], Arrays.copyOfRange(jpegB, 0, 30)));
        feed(a, frag(1, 0, jpegB.length, 30, new byte[0], Arrays.copyOfRange(jpegB, 30, jpegB.length)));
        eq("缺片：下一帧头包重建后正常出帧", 1, frames.size());
        check("缺片：出来的是完整的下一帧 B", Arrays.equals(jpegB, frames.get(0)));
    }

    private static void metaIsCopiedFromReusedBuffer() {
        final List<byte[]> frames = new ArrayList<byte[]>();
        final List<byte[]> metas = new ArrayList<byte[]>();
        LumixFrameAssembler a = newAssembler(frames);
        a.setMetaHandler(new LumixFrameAssembler.MetaHandler() {
            @Override public void onMeta(byte[] packet, int metaLen) { metas.add(packet); }
        });
        byte[] jpeg = jpeg(40);
        byte[] meta = new byte[]{0x11, 0x22, 0x33, 0x44};
        byte[] buf = frag(0, 0, jpeg.length, 0, meta, jpeg);
        a.feed(buf, buf.length);
        Arrays.fill(buf, (byte) 0);   // 模拟收包线程复用并覆盖缓冲
        eq("复用缓冲：元数据拷贝不受原缓冲改写影响", 1, metas.size());
        check("复用缓冲：回调里字节未被清零", metas.get(0)[32] == 0x11 && metas.get(0)[35] == 0x44);
        eq("复用缓冲：整帧照常输出", 1, frames.size());
    }

    private static void singlePacketForm() {
        final List<byte[]> frames = new ArrayList<byte[]>();
        LumixFrameAssembler a = newAssembler(frames);
        byte[] jpeg = jpeg(50);
        feed(a, frag(0xffffffff, 0, 0, 0, new byte[]{7}, jpeg));
        eq("单包帧（seq=0xffffffff）：直接出帧", 1, frames.size());
        check("单包帧：内容正确", Arrays.equals(jpeg, frames.get(0)));
    }

    private static void legacyHeadWithoutMagic() {
        final List<byte[]> frames = new ArrayList<byte[]>();
        LumixFrameAssembler a = newAssembler(frames);
        byte[] jpeg = jpeg(70);
        byte[] f = frag(0, 0, jpeg.length, 0, new byte[0], jpeg);
        for (int i = 9; i < 18; i++) f[i] = 0;    // 没有 MAGIC，靠 JPEG SOI 放行
        feed(a, f);
        eq("无 magic 的帧头包：SOI 校验通过后出帧", 1, frames.size());
        check("无 magic：内容正确", Arrays.equals(jpeg, frames.get(0)));
    }

    private static void corruptInputsDoNotBreakNextFrame() {
        final List<byte[]> frames = new ArrayList<byte[]>();
        LumixFrameAssembler a = newAssembler(frames);
        a.feed(null);
        a.feed(new byte[10]);
        a.feed(new byte[40], 40);
        byte[] bad = frag(0, 1, 1000, 0, new byte[0], new byte[]{1, 2, 3, 4});
        feed(a, bad);
        // offset 越界的续传片：废掉当前帧
        feed(a, frag(1, 1, 1000, 5000, new byte[0], new byte[]{1, 2}));
        byte[] ok = jpeg(64);
        feed(a, frag(0, 0, ok.length, 0, new byte[0], ok));
        eq("坏输入后下一帧仍能正常出帧", 1, frames.size());
        check("坏输入后输出正确", Arrays.equals(ok, frames.get(0)));
    }

    private static void intervalOverflowDropsFrame() {
        final List<byte[]> frames = new ArrayList<byte[]>();
        LumixFrameAssembler a = newAssembler(frames);
        int total = 200;
        byte[] jpeg = jpeg(total);
        // 头包只带第 0 字节，再喂所有偶数偏移的单字节分片（奇数偏移永远缺席）→
        // 每片都不相邻，区间数超过 64，整帧被丢弃
        feed(a, frag(0, 1, total, 0, new byte[0], new byte[]{jpeg[0]}));
        int seq = 0;
        for (int off = 2; off <= total - 2; off += 2) {
            seq++;
            byte[] f = frag(seq, off == total - 2 ? 0 : 1, total, off, new byte[0], new byte[]{jpeg[off]});
            a.feed(f, f.length);
        }
        eq("区间表溢出：这一帧不出", 0, frames.size());
        byte[] ok = jpeg(40);
        feed(a, frag(0, 0, ok.length, 0, new byte[0], ok));
        eq("区间表溢出后：下一帧重建成功", 1, frames.size());
        check("区间表溢出后：输出正确", Arrays.equals(ok, frames.get(0)));
        // 顺带确认：同样的输入如果按顺序喂，只有 1 段区间，不会溢出
        final List<byte[]> frames2 = new ArrayList<byte[]>();
        LumixFrameAssembler b = newAssembler(frames2);
        int chunk = 10;
        for (int off = 0; off < total; off += chunk) {
            int len = Math.min(chunk, total - off);
            int sq = off == 0 ? 0 : off / chunk;
            boolean last = off + len >= total;
            byte[] f = frag(sq, last ? 0 : 1, total, off, new byte[0], Arrays.copyOfRange(jpeg, off, off + len));
            feed(b, f);
        }
        eq("顺序 1 字节×10 分片 200B：正常出帧", 1, frames2.size());
        check("顺序分片：内容正确", Arrays.equals(jpeg, frames2.get(0)));
    }

    // ---------------- helpers ----------------

    private static LumixFrameAssembler newAssembler(final List<byte[]> frames) {
        return new LumixFrameAssembler(new LumixFrameAssembler.FrameHandler() {
            @Override public void onFrame(byte[] jpeg) { frames.add(jpeg); }
        });
    }

    private static void feed(LumixFrameAssembler a, byte[] frag) {
        a.feed(frag, frag.length);
    }

    /** 构造一个分片：32B 头 + meta + payload。 */
    private static byte[] frag(long seq, int flags, int total, int offset, byte[] meta, byte[] payload) {
        int len = 32 + meta.length + payload.length;
        byte[] b = new byte[len];
        b[0] = (byte) ((len >> 8) & 0xff);
        b[1] = (byte) (len & 0xff);
        putU32(b, 4, seq);
        b[8] = (byte) flags;
        System.arraycopy(MAGIC, 0, b, 9, MAGIC.length);
        putU32(b, 22, total);
        putU32(b, 26, offset);
        b[30] = (byte) ((meta.length >> 8) & 0xff);
        b[31] = (byte) (meta.length & 0xff);
        System.arraycopy(meta, 0, b, 32, meta.length);
        System.arraycopy(payload, 0, b, 32 + meta.length, payload.length);
        return b;
    }

    /** 造一段以 FFD8 开头、FFD9 结尾、长度可控的伪 JPEG。 */
    private static byte[] jpeg(int len) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) b[i] = (byte) (i * 7 + 3);
        b[0] = (byte) 0xff;
        b[1] = (byte) 0xd8;
        b[len - 2] = (byte) 0xff;
        b[len - 1] = (byte) 0xd9;
        return b;
    }

    private static void putU32(byte[] d, int off, long v) {
        d[off] = (byte) ((v >>> 24) & 0xff);
        d[off + 1] = (byte) ((v >>> 16) & 0xff);
        d[off + 2] = (byte) ((v >>> 8) & 0xff);
        d[off + 3] = (byte) (v & 0xff);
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
