package com.fish.lumixhub.s9;

import android.content.Context;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * DC-S9 (FW 0210) State 8 Flash 持久化底座的手机端刷写引擎。
 *
 * <p>协议与参数全部来自 01_state8_base 的 kit.s9mod（installflow / blockfnv / inmcu /
 * moverflow / dispatch）与 build/_install.py、_flashprobe.py；本类只搬运 ROM 里跑过的
 * 同一条路径：</p>
 * <ul>
 *   <li>把 1112 B 的 S9PERS 模块与 492 B 的 S9FLPR 交接蹦床写进 RAM 空地（0x11F502240..）；</li>
 *   <li>改分派指针槽 0x11F60B908 后发 avio_lut_read_test，让固件自己去执行跳板，
 *       再读 STAT 与见证/回执区，最后一定把指针槽还原成原厂 0x11C758BE0；</li>
 *   <li>每条 512 B 扇区镜像先摆进源暂存 0x11F502A80，发 OP_WRITE，再 OP_READ 读回逐字节比对；</li>
 *   <li>整块 FNV 复核用 312 B 的 S9FREAD 蹦床（0x11F503000）按 16 KiB 分段链式计算三块。</li>
 * </ul>
 * <p>安全纪律：只写七条白名单扇区；不碰 EEPROM 0x10F810000..0x10F9163FF；
 * RAM 写入只限自己实测过的暂存区、STATE/WITNESS/回执区与分派指针槽。</p>
 */
public final class S9Flash {

    public interface Log { void line(String s); }

    public interface Progress { void onStep(String name, int before, int after, int phase); }

    /** 链里的一步：名称、目标扇区、状态迁移、512 B 镜像。 */
    public static final class Step {
        public final String name;
        public final long address;
        public final int before, after;
        public final byte[] image;

        Step(String name, long address, int before, int after, byte[] image) {
            this.name = name; this.address = address; this.before = before; this.after = after;
            this.image = image;
        }
    }

    private static final int PAGE = 512;
    private static final int PARAM_BYTES = 0x28;
    private static final long POINT_TIMEOUT = 60000;
    private static final long FNV_TIMEOUT = 60000;

    private final S9Console link;
    private final Log log;

    private final String model, firmware;
    private final long ramLo, ramHi;
    private final long load, target, trampWitness, moduleReceipt, moduleCtx;
    private final long holeLo, holeHi, fnvLo, fnvHi, stageSrc, stageBack;
    private final long stateAddr, witnessAddr, pointerAddr, pointerStock;
    private final long[] blocks;
    private final long blockSize, chunk;
    private final long[] sectors;
    private final long stOk;
    private final int opWrite, opRead, opProbe;
    private final long freadMagic, freadSentinel;
    private final int freadStageDone;
    private final long flprMagic;
    private final int maxState;
    private final byte[] pers, flpr, fread;
    private final JSONArray installChain, uninstallChain, stateTable;

    /** 最近一次 probeState 的结果。 */
    public int lastState = -1;
    public long[] lastFnv = new long[3];
    private boolean freadLoaded;

    public S9Flash(Context ctx, S9Console link, Log log) throws Exception {
        this.link = link;
        this.log = log;
        JSONObject doc = new JSONObject(new String(S9Kit.asset(ctx, S9Kit.ASSET_DEPLOY), "UTF-8"));
        JSONObject c = doc.getJSONObject("const");
        model = c.getString("model");
        firmware = c.getString("firmware");
        ramLo = c.getLong("ram_lo"); ramHi = c.getLong("ram_hi");
        load = c.getLong("load"); target = c.getLong("target");
        trampWitness = c.getLong("tramp_witness");
        moduleReceipt = c.getLong("module_receipt");
        moduleCtx = c.getLong("module_ctx");
        holeLo = c.getLong("hole_lo"); holeHi = c.getLong("hole_hi");
        fnvLo = c.getLong("fnv_lo"); fnvHi = c.getLong("fnv_hi");
        stageSrc = c.getLong("stage_src"); stageBack = c.getLong("stage_back");
        stateAddr = c.getLong("state"); witnessAddr = c.getLong("witness");
        pointerAddr = c.getLong("pointer"); pointerStock = c.getLong("pointer_stock");
        JSONArray bl = c.getJSONArray("blocks");
        blocks = new long[bl.length()];
        for (int i = 0; i < blocks.length; i++) blocks[i] = bl.getLong(i);
        blockSize = c.getLong("block_size"); chunk = c.getLong("chunk");
        JSONArray se = c.getJSONArray("sectors");
        sectors = new long[se.length()];
        for (int i = 0; i < sectors.length; i++) sectors[i] = se.getLong(i);
        stOk = c.getLong("st_ok");
        opWrite = c.getInt("op_write"); opRead = c.getInt("op_read"); opProbe = c.getInt("op_probe");
        freadMagic = c.getLong("fread_magic"); freadSentinel = c.getLong("fread_sentinel");
        freadStageDone = c.getInt("fread_stage_done");
        flprMagic = c.getLong("flpr_magic");
        maxState = c.getInt("max_state");
        JSONObject blobs = doc.getJSONObject("blobs");
        pers = Base64.decode(blobs.getString("s9pers"), Base64.DEFAULT);
        flpr = Base64.decode(blobs.getString("flpr"), Base64.DEFAULT);
        fread = Base64.decode(blobs.getString("fread"), Base64.DEFAULT);
        int flprLen = blobs.getInt("flpr_len");
        int freadLen = blobs.getInt("fread_len");
        if (!S9Kit.sha256Hex(pers).equals(blobs.getString("s9pers_sha256"))) {
            throw new IOException("内置 S9PERS 校验失败");
        }
        if (flpr.length < flprLen || !S9Kit.sha256Hex(Arrays.copyOf(flpr, flprLen))
                .equals(blobs.getString("flpr_sha256"))) {
            throw new IOException("内置 S9FLPR 蹦床校验失败");
        }
        if (fread.length < freadLen || !S9Kit.sha256Hex(Arrays.copyOf(fread, freadLen))
                .equals(blobs.getString("fread_sha256"))) {
            throw new IOException("内置 S9FREAD 蹦床校验失败");
        }
        if (pers.length % 8 != 0 || flpr.length % 8 != 0 || fread.length % 8 != 0) {
            throw new IOException("工具字节长度不是 8 的倍数");
        }
        JSONObject chains = doc.getJSONObject("chains");
        installChain = chains.getJSONArray("install");
        uninstallChain = chains.getJSONArray("uninstall");
        stateTable = doc.getJSONArray("states");
    }

    public int maxState() { return maxState; }
    public String modelName() { return model; }
    public String firmwareName() { return firmware; }

    private void emit(String s) {
        if (log != null) log.line(s);
    }

    // ---------------- 基础工具 ----------------

    private static long u32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    private static byte[] le64(long v) {
        byte[] b = new byte[8];
        for (int i = 0; i < 8; i++) b[i] = (byte) ((v >>> (8 * i)) & 0xFF);
        return b;
    }

    private static byte[] request(int op, long sector, int length, int offset, long ptr) {
        byte[] b = new byte[24];
        putInt(b, 0, op);
        putInt(b, 4, (int) sector);
        putInt(b, 8, length);
        putInt(b, 12, offset);
        for (int i = 0; i < 8; i++) b[16 + i] = (byte) ((ptr >>> (8 * i)) & 0xFF);
        return b;
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF); b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF); b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static String hex(long v) { return String.format(Locale.US, "0x%08X", v & 0xFFFFFFFFL); }

    private static boolean allZero(byte[] b) {
        for (byte x : b) if (x != 0) return false;
        return true;
    }

    private static String hexBytes(byte[] b, int max) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(max, b.length); i++) {
            if (i > 0) sb.append(" ");
            sb.append(String.format(Locale.US, "%02x", b[i] & 0xFF));
        }
        return sb.toString();
    }

    private void assertSector(long addr) throws IOException {
        for (long s : sectors) if (s == addr) return;
        throw new IOException("拒绝访问七条白名单之外的扇区：" + hex(addr));
    }

    // ---------------- 识别与前期装载 ----------------

    /** version 取机型/固件并核对（只支持 DC-S9 / 0210）。 */
    public String[] identifyAndCheck() throws IOException {
        String[] v = link.version();
        String gotModel = v[0], gotFw = v[1];
        if (!firmware.equals(gotFw) || gotModel == null
                || gotModel.toUpperCase(Locale.US).indexOf("S9") < 0) {
            throw new IOException("机型/固件不符：" + gotModel + " / FW " + gotFw
                    + "，本向导只支持 " + model + " / FW " + firmware);
        }
        return v;
    }

    /** 清零暂存区 → 装载 S9PERS 与 S9FLPR → OP_PROBE 空跑自检（零 Flash 写入）。 */
    public void prepare() throws IOException {
        emit("清零暂存区（空地 0x11F502240..0x11F503000 与读块蹦床页）…");
        clearScratch();
        emit("装载持久化模块 S9PERS（" + pers.length + " B）…");
        writeVerify(target, pers);
        emit("  S9PERS 已装载并回读一致");
        emit("装载交接蹦床 S9FLPR（" + flpr.length + " B）…");
        writeVerify(load, flpr);
        emit("  S9FLPR 已装载并回读一致");
        emit("模块自检 OP_PROBE（不碰 Flash）…");
        byte[] receipt = triggerOnce(request(opProbe, sectors[0], PAGE, 0, 0));
        long st = u32(receipt, 4);
        if (st != stOk) {
            throw new IOException("模块自检未通过：回执 " + hexBytes(receipt, 16)
                    + "（status=" + hex(st) + "）");
        }
        emit("模块自检通过（status=" + hex(st) + "）");
    }

    private void clearScratch() throws IOException {
        ensureZero(holeLo, (int) (holeHi - holeLo));
        ensureZero(fnvLo, (int) (fnvHi - fnvLo));
    }

    private void ensureZero(long base, int len) throws IOException {
        byte[] cur = link.dqBytes(base, len);
        if (allZero(cur)) return;
        emit("  0x" + Long.toHexString(base) + " 有残留，整段清零并复验…");
        byte[] zeros = new byte[0x400];
        for (int off = 0; off < len; off += zeros.length) {
            int n = Math.min(zeros.length, len - off);
            byte[] part = n == zeros.length ? zeros : Arrays.copyOf(zeros, n);
            link.eqBytes(base + off, part);
        }
        byte[] back = link.dqBytes(base, len);
        if (!allZero(back)) throw new IOException("暂存区 0x" + Long.toHexString(base) + " 清零后仍有非零字节");
    }

    private void writeVerify(long addr, byte[] data) throws IOException {
        link.eqBytes(addr, data);
        byte[] back = link.dqBytes(addr, data.length);
        for (int i = 0; i < data.length; i++) {
            if (back[i] != data[i]) {
                throw new IOException("回读不符：0x" + Long.toHexString(addr) + "+0x"
                        + Integer.toHexString(i) + " 读到 0x" + String.format(Locale.US, "%02X", back[i] & 0xFF)
                        + " 期望 0x" + String.format(Locale.US, "%02X", data[i] & 0xFF));
            }
        }
    }

    // ---------------- 分派指针 ----------------

    private long readPointer() throws IOException {
        byte[] raw = link.dqBytes(pointerAddr, 8);
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (raw[i] & 0xFFL);
        return v;
    }

    private void point(long entry) throws IOException {
        if (entry < ramLo || entry > ramHi) throw new IOException("分派目标越出 RAM 窗口");
        link.eqBytes(pointerAddr, le64(entry));
        for (int attempt = 0; attempt < 4; attempt++) {
            if (readPointer() == entry) { S9Console.sleep(50); return; }
            S9Console.sleep(50);
        }
        throw new IOException("分派指针槽写入后回读不符：期望 0x" + Long.toHexString(entry)
                + " 实际 0x" + Long.toHexString(readPointer()));
    }

    private void restore() throws IOException {
        link.eqBytes(pointerAddr, le64(pointerStock));
        for (int attempt = 0; attempt < 4; attempt++) {
            if (readPointer() == pointerStock) return;
            S9Console.sleep(50);
        }
        throw new IOException("分派指针槽还原失败：读到 0x" + Long.toHexString(readPointer())
                + "，原厂值应为 0x" + Long.toHexString(pointerStock));
    }

    // ---------------- 触发 S9PERS（OP_WRITE / OP_READ / OP_PROBE）----------------

    private byte[] triggerOnce(byte[] req) throws IOException {
        link.eqBytes(trampWitness, new byte[32]);
        link.eqBytes(moduleReceipt, new byte[16]);
        link.eqBytes(moduleCtx, req);
        byte[] echo = link.dqBytes(moduleCtx, 24);
        if (!Arrays.equals(echo, req)) throw new IOException("请求块回读不符");
        byte[] wit;
        point(load);
        try {
            Long v = link.nativeCall(POINT_TIMEOUT);
            if (v == null) throw new IOException("原生调用没有返回 STAT");
            wit = link.dqBytes(trampWitness, 32);
        } finally {
            restore();
        }
        long magic = u32(wit, 0);
        long step = u32(wit, 4);
        long st = u32(wit, 8);
        if (magic != flprMagic) {
            throw new IOException("蹦床未被执行（见证首字 " + hex(magic) + "）；分派通路不可用或指针被抢占");
        }
        if (step != 3) {
            throw new IOException("蹦床校验失败（阶段 " + step + "，状态 " + hex(st) + "）");
        }
        return link.dqBytes(moduleReceipt, 16);
    }

    private void checkReceipt(byte[] re, int op, long sector, int length, String label) throws IOException {
        long rop = u32(re, 0);
        long status = u32(re, 4);
        long rlen = u32(re, 8);
        long rsec = u32(re, 12);
        if (rop != op) {
            throw new IOException(label + "回执操作码 " + hex(rop) + " 不是期望的 " + op);
        }
        if (status != stOk) {
            throw new IOException(label + "机内返回码 " + hex(status) + " 不是成功码 " + hex(stOk));
        }
        if (rlen != length) {
            throw new IOException(label + "回执字节数 " + rlen + " 与请求 " + length + " 不符");
        }
        if (rsec != (sector & 0xFFFFFFFFL)) {
            throw new IOException(label + "回执扇区 " + hex(rsec) + " 与请求 " + hex(sector) + " 不符");
        }
    }

    /** OP_READ 读一个白名单扇区（512 B）。 */
    public byte[] readSector(long addr) throws IOException {
        assertSector(addr);
        byte[] re = triggerOnce(request(opRead, addr, PAGE, 0, stageBack));
        checkReceipt(re, opRead, addr, PAGE, "读回");
        return link.dqBytes(stageBack, PAGE);
    }

    /** 写一个白名单扇区：摆源 → OP_WRITE → 回执校验 → OP_READ 读回逐字节比对。 */
    public void writeSector(long addr, byte[] image) throws IOException {
        assertSector(addr);
        if (image == null || image.length != PAGE) throw new IOException("扇区镜像必须是 512 字节");
        link.eqBytes(stageSrc, image);
        byte[] re = triggerOnce(request(opWrite, addr, PAGE, 0, stageSrc));
        checkReceipt(re, opWrite, addr, PAGE, "写");
        byte[] re2 = triggerOnce(request(opRead, addr, PAGE, 0, stageBack));
        checkReceipt(re2, opRead, addr, PAGE, "写后读回");
        byte[] back = link.dqBytes(stageBack, PAGE);
        for (int i = 0; i < PAGE; i++) {
            if (back[i] != image[i]) {
                throw new IOException("写后读回不一致：0x" + Long.toHexString(addr) + "+0x"
                        + Integer.toHexString(i) + " 读回 " + String.format(Locale.US, "%02X", back[i] & 0xFF)
                        + " 镜像 " + String.format(Locale.US, "%02X", image[i] & 0xFF));
            }
        }
    }

    // ---------------- 整块 FNV 与状态识别 ----------------

    /** 用 S9FREAD 蹦床算三块整块 FNV，返回识别出的 State（0..8），未知返回 -1。 */
    public int probeState() throws IOException {
        if (!freadLoaded) {
            emit("装载读块蹦床 S9FREAD（" + fread.length + " B）…");
            writeVerify(fnvLo, fread);
            freadLoaded = true;
        }
        long[] fnv = new long[blocks.length];
        int totalChunks = (int) ((blockSize + chunk - 1) / chunk);
        for (int b = 0; b < blocks.length; b++) {
            emit("读取 Flash 块 " + (b + 1) + "/" + blocks.length + "（" + hex(blocks[b]) + "）…");
            long state = 0x811C9DC5L;
            int ci = 0;
            for (long off = 0; off < blockSize; off += chunk) {
                ci++;
                emit("  块 " + b + " · 分段 " + ci + "/" + totalChunks + " 计算 FNV…");
                long len = Math.min(chunk, blockSize - off);
                state = fnvChunk(blocks[b] + off, len, state);
            }
            fnv[b] = state;
            emit("  块 " + b + " @" + hex(blocks[b]) + " 整块 FNV = " + hex(state));
        }
        lastFnv = fnv;
        lastState = identify(fnv);
        return lastState;
    }

    private long fnvChunk(long src, long length, long stateIn) throws IOException {
        byte[] param = new byte[PARAM_BYTES];
        for (int i = 0; i < 8; i++) param[i] = (byte) ((src >>> (8 * i)) & 0xFF);
        for (int i = 0; i < 8; i++) param[8 + i] = (byte) ((length >>> (8 * i)) & 0xFF);
        putInt(param, 0x10, (int) stateIn);
        link.eqBytes(witnessAddr, new byte[16]);
        link.eqBytes(stateAddr, param);
        byte[] wit;
        long nv;
        point(fnvLo);
        try {
            Long v = link.nativeCall(FNV_TIMEOUT);
            if (v == null) throw new IOException("读块调用没有返回 STAT");
            nv = v;
            wit = link.dqBytes(witnessAddr, 16);
        } finally {
            restore();
        }
        byte[] pb = link.dqBytes(stateAddr, PARAM_BYTES);
        long magic = u32(wit, 0);
        long stage = u32(wit, 4);
        long lastret = u32(wit, 8);
        if (magic != freadMagic) {
            throw new IOException("读块蹦床未被执行（见证首字 " + hex(magic) + "）");
        }
        if (stage != freadStageDone) {
            throw new IOException("读块失败（阶段 " + stage + "，lastret=" + hex(lastret) + "）");
        }
        if (nv != freadSentinel) {
            throw new IOException("读块返回哨兵不符：" + hex(nv) + "，期望 " + hex(freadSentinel));
        }
        return u32(pb, 0x10);
    }

    private int identify(long[] fnv) throws IOException {
        try {
            for (int i = 0; i < stateTable.length(); i++) {
                JSONObject row = stateTable.getJSONObject(i);
                JSONArray arr = row.getJSONArray("fnv");
                boolean eq = true;
                for (int b = 0; b < blocks.length; b++) {
                    if ((arr.getLong(b) & 0xFFFFFFFFL) != (fnv[b] & 0xFFFFFFFFL)) { eq = false; break; }
                }
                if (eq) return row.getInt("state");
            }
        } catch (Exception e) {
            throw new IOException("内置状态表解析失败：" + e.getMessage());
        }
        return -1;
    }

    // ---------------- 备份与执行链 ----------------

    /** 只读备份七条白名单扇区（各 512 B）。 */
    public byte[][] backupSectors() throws IOException {
        byte[][] out = new byte[sectors.length][];
        for (int i = 0; i < sectors.length; i++) {
            out[i] = readSector(sectors[i]);
            emit("  备份扇区 " + hex(sectors[i]) + " sha256="
                    + S9Kit.sha256Hex(out[i]).substring(0, 12) + "…");
        }
        return out;
    }

    public long[] sectorAddresses() {
        return Arrays.copyOf(sectors, sectors.length);
    }

    /** 按当前 State 过滤出待执行步骤：install 取 state_before >= cur，uninstall 取 <= cur。 */
    public List<Step> chain(boolean install, int curState) throws Exception {
        JSONArray arr = install ? installChain : uninstallChain;
        List<Step> out = new ArrayList<Step>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            int before = o.getInt("state_before");
            if (install ? before >= curState : before <= curState) {
                String name = o.getString("name");
                byte[] img = Base64.decode(o.getString("image"), Base64.DEFAULT);
                if (img.length != PAGE || !S9Kit.sha256Hex(img).equals(o.getString("sha256"))) {
                    throw new IOException("内置步骤镜像校验失败：" + name);
                }
                out.add(new Step(name, o.getLong("address"), before,
                        o.getInt("state_after"), img));
            }
        }
        return out;
    }

    /** 执行 install（→State 8）或 uninstall（→State 0）：每步写后读回 + 整块 FNV 复核。 */
    public String runChain(boolean install, int curState, Progress p) throws Exception {
        List<Step> todo = chain(install, curState);
        if (todo.isEmpty()) {
            return install ? "当前已是 State " + maxState + "，无需刷写" : "当前已是原厂 State 0，无需卸载";
        }
        if (todo.get(0).before != curState) {
            throw new IOException("起始状态不符：当前 State " + curState + "，计划从 State "
                    + todo.get(0).before + " 起步");
        }
        int st = curState;
        int done = 0;
        for (Step s : todo) {
            if (s.before != st) throw new IOException("计划状态不连续：" + s.name);
            if (p != null) p.onStep(s.name, s.before, s.after, 0);
            emit("→ " + s.name + "：" + hex(s.address) + "（State " + s.before + " → " + s.after + "）");
            writeSector(s.address, s.image);
            emit("  写入并读回一致（512 B）");
            int now = probeState();
            if (now != s.after) {
                throw new IOException(s.name + " 写后整块复核为 State " + now
                        + "（期望 " + s.after + "），已中止后续写入");
            }
            st = s.after;
            done++;
            emit("  " + s.name + " 完成，整块 FNV 复核 State " + now + " ✓");
            if (p != null) p.onStep(s.name, s.before, s.after, 1);
        }
        return "已执行 " + done + " 步，当前 Flash 为 State " + st;
    }

    /** 收尾：把暂存区清零（退出前必须调用）。 */
    public void cleanup() throws IOException {
        clearScratch();
    }
}
