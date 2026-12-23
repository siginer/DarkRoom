// Ported from S9FlashOTG (ServiceUsb.java): 04DA:2370 vendor bulk control channel of the
// DC-S9 service mode. Read-only probing plus RAM selector 0x9340=1; never touches flash.
package com.fish.lumixhub.s9;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/**
 * 服务模式 04DA:2370 的厂商接口协议（移植自仓库 tools/mlservice.py）。
 * 只做只读探测 + 写 RAM 选择子 0x9340=1，不写 Flash / EEPROM。
 */
public final class S9ServiceUsb implements AutoCloseable {

    public static final class Probe {
        public String modelId = "";
        public String fwAscii = "";
        public String p73 = "";
        public byte[] cfgLive;
        public byte[] cfg10;
        public byte[] cfg11;
        public int wLive, w10, w11;
    }

    private final UsbDeviceConnection conn;
    private final UsbInterface iface;
    private final UsbEndpoint epOut, epIn;

    private S9ServiceUsb(UsbDeviceConnection c, UsbInterface it, UsbEndpoint out, UsbEndpoint in) {
        conn = c; iface = it; epOut = out; epIn = in;
    }

    public static S9ServiceUsb open(UsbManager m, UsbDevice d) throws IOException {
        UsbDeviceConnection c = m.openDevice(d);
        if (c == null) throw new IOException("openDevice 返回 null（权限或设备被占用）");
        UsbInterface best = null;
        UsbEndpoint in = null, out = null;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface it = d.getInterface(i);
            if (it.getInterfaceClass() != UsbConstants.USB_CLASS_VENDOR_SPEC) continue;
            UsbEndpoint ti = null, to = null;
            for (int e = 0; e < it.getEndpointCount(); e++) {
                UsbEndpoint ep = it.getEndpoint(e);
                if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) { if (ti == null) ti = ep; }
                else { if (to == null) to = ep; }
            }
            if (ti != null && to != null) { best = it; in = ti; out = to; break; }
        }
        if (best == null) {
            c.close();
            throw new IOException("找不到厂商 bulk 接口（class 0xFF）；接口数=" + d.getInterfaceCount());
        }
        boolean claimed = c.claimInterface(best, true);
        if (!claimed) { c.close(); throw new IOException("claimInterface 失败（被别的 App 占用？）"); }
        return new S9ServiceUsb(c, best, out, in);
    }

    @Override public void close() {
        try { conn.releaseInterface(iface); } catch (Throwable ignored) { }
        try { conn.close(); } catch (Throwable ignored) { }
    }

    // ---------------- 包构造 / 校验（与 mlservice.py 逐字节一致） ----------------

    private static int sum(byte[] b, int from, int len) {
        int s = 0;
        for (int i = 0; i < len; i++) s += (b[from + i] & 0xFF);
        return s;
    }

    public static byte[] pktShort(int cmd) {
        byte[] b = new byte[16];
        b[0] = 0x08; b[1] = 0x00; b[2] = (byte) 0xFF; b[3] = (byte) cmd;
        b[14] = (byte) (sum(b, 1, 13) & 0xFF);
        b[15] = 0x00;
        return b;
    }

    public static byte[] pktSelector(int value) {
        if (value != 0 && value != 1) throw new IllegalArgumentException("selector value must be 0 or 1");
        byte[] b = pktShort(0x34);
        b[4] = (byte) (0x9340 & 0xFF);
        b[5] = (byte) ((0x9340 >> 8) & 0xFF);
        b[6] = (byte) (value & 0xFF);
        b[7] = 0x00;
        b[8] = 0x10;
        b[14] = (byte) (sum(b, 1, 13) & 0xFF);
        return b;
    }

    public static byte[] pktCbw(int length) {
        byte[] b = new byte[31];
        byte[] sig = new byte[]{0x55, 0x53, 0x42, 0x43, 0x00, 0x01, 0x02, 0x03}; // "USBC\0\1\2\3"
        System.arraycopy(sig, 0, b, 0, 8);
        b[8] = (byte) (length & 0xFF);
        b[9] = (byte) ((length >> 8) & 0xFF);
        b[10] = (byte) ((length >> 16) & 0xFF);
        b[11] = (byte) ((length >> 24) & 0xFF);
        b[12] = (byte) 0x80;
        b[14] = 0x0C;
        b[15] = (byte) 0xE5;
        return b;
    }

    public static byte[] pktConfig(int bank, boolean live) {
        if (!(bank == 0x10 || (bank == 0x11 && !live))) {
            throw new IllegalArgumentException("unsupported config bank=0x" + Integer.toHexString(bank) + " live=" + live);
        }
        byte[] b = pktCbw(0x2000);
        b[17] = 0x3E;
        b[18] = (byte) bank;
        b[19] = 0x00; b[20] = (byte) 0x90;      // u16 0x9000 LE
        b[21] = 0x00; b[22] = 0x20;             // u16 0x2000 LE
        b[23] = (byte) (live ? 0x02 : 0x00);
        return b;
    }

    public static byte[] pktFwBlock() {
        byte[] b = pktCbw(0x18);
        b[17] = (byte) 0xA3;
        return b;
    }

    private static byte[] decodeShort(byte[] resp, int expectedCmd) throws IOException {
        if (resp.length != 16)
            throw new IOException("short reply len=" + resp.length + " (expected 16): " + hex(resp));
        if (resp[0] != 0x08 || resp[1] != 0x00 || resp[2] != (byte) 0xFF || resp[3] != (byte) (expectedCmd & 0xFF))
            throw new IOException("short reply header mismatch (expected 08 00 ff " + String.format("%02x", expectedCmd & 0xFF) + "): " + hex(resp));
        if (resp[15] != 0x00)
            throw new IOException("short reply tail byte != 0x00: " + hex(resp));
        int ck = sum(resp, 1, 13) & 0xFF;
        if ((resp[14] & 0xFF) != ck)
            throw new IOException("short reply checksum 0x" + String.format("%02x", resp[14] & 0xFF) + " != calc 0x" + String.format("%02x", ck) + ": " + hex(resp));
        return Arrays.copyOfRange(resp, 4, 14);
    }

    private static void validateCsw(byte[] csw, int expectedLen) throws IOException {
        if (csw.length != 13)
            throw new IOException("CSW len=" + csw.length + " (expected 13): " + hex(csw));
        byte[] sig = new byte[]{0x55, 0x53, 0x42, 0x53, 0x00, 0x01, 0x02, 0x03}; // "USBS\0\1\2\3"
        for (int i = 0; i < 8; i++) if (csw[i] != sig[i])
            throw new IOException("CSW signature mismatch: " + hex(csw));
        if (csw[12] != 0x00)
            throw new IOException("CSW status=0x" + String.format("%02x", csw[12] & 0xFF) + " (non-zero)");
        int residue = (csw[8] & 0xFF) | ((csw[9] & 0xFF) << 8) | ((csw[10] & 0xFF) << 16) | ((csw[11] & 0xFF) << 24);
        if (residue != 0 && residue != expectedLen)
            throw new IOException("CSW unexpected residue=" + residue + " (expected 0 or " + expectedLen + ")");
    }

    // ---------------- USB 传输 ----------------

    private void control(int wIndex) throws IOException {
        int r = conn.controlTransfer(0x40, 0x00, 0x0000, wIndex, new byte[0], 0, 1500);
        if (r < 0) throw new IOException("controlTransfer(wIndex=" + wIndex + ") 失败");
    }

    private void bulkOut(byte[] data) throws IOException {
        if (data.length != 16 && data.length != 31)
            throw new IllegalArgumentException("bulk_out length " + data.length + " not in (16, 31)");
        int n = conn.bulkTransfer(epOut, data, data.length, 2000);
        if (n != data.length) throw new IOException("bulk OUT 写失败 n=" + n + " (want " + data.length + ")");
    }

    private byte[] bulkIn(int maxLen, int timeoutMs) throws IOException {
        byte[] buf = new byte[maxLen];
        int n = conn.bulkTransfer(epIn, buf, maxLen, timeoutMs);
        if (n < 0) return new byte[0];
        return Arrays.copyOf(buf, n);
    }

    public byte[] exchange(byte[] pkt, int expectedCmd) throws IOException {
        control(0);
        bulkOut(pkt);
        try { Thread.sleep(100); } catch (InterruptedException ignore) { }
        control(1);
        byte[] resp = bulkIn(0x400, 2000);
        if (resp.length == 1 && resp[0] == 0x08) {
            control(1);
            resp = bulkIn(0x400, 2000);
        }
        return decodeShort(resp, expectedCmd);
    }

    public byte[] readCbw(byte[] cbw) throws IOException {
        int expectedLen = (cbw[8] & 0xFF) | ((cbw[9] & 0xFF) << 8) | ((cbw[10] & 0xFF) << 16) | ((cbw[11] & 0xFF) << 24);
        bulkOut(cbw);
        try { Thread.sleep(100); } catch (InterruptedException ignore) { }
        byte[] data = bulkInExact(expectedLen, 3000);
        byte[] csw = bulkIn(0x400, 2000);
        if (csw.length == 0) csw = bulkIn(0x400, 2000);
        validateCsw(csw, expectedLen);
        return data;
    }

    private byte[] bulkInExact(int need, int timeoutMs) throws IOException {
        byte[] out = new byte[need];
        int got = 0;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (got < need) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) break;
            byte[] buf = new byte[need - got];
            int n = conn.bulkTransfer(epIn, buf, buf.length, (int) Math.min(remain, 2000));
            if (n > 0) { System.arraycopy(buf, 0, out, got, n); got += n; }
            else break;
        }
        if (got != need) throw new IOException("bulk IN 期望 " + need + " 字节，实际 " + got);
        return out;
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x ", x & 0xFF));
        return sb.toString().trim();
    }

    // ---------------- 业务 ----------------

    public Probe probe() throws IOException {
        Probe p = new Probe();
        byte[] r02 = exchange(pktShort(0x02), 0x03);
        p.modelId = new String(r02, 0, Math.min(7, r02.length), StandardCharsets.US_ASCII);
        byte[] r74 = exchange(pktShort(0x73), 0x74);
        p.p73 = new String(r74, StandardCharsets.US_ASCII).trim();
        byte[] a3 = readCbw(pktFwBlock());
        p.fwAscii = new String(a3, StandardCharsets.US_ASCII).trim();
        p.cfgLive = readCbw(pktConfig(0x10, true));
        p.cfg10 = readCbw(pktConfig(0x10, false));
        p.cfg11 = readCbw(pktConfig(0x11, false));
        p.wLive = u16(p.cfgLive, 0x680);
        p.w10 = u16(p.cfg10, 0x680);
        p.w11 = u16(p.cfg11, 0x680);
        return p;
    }

    /** 写 RAM 选择子 0x9340=1 并按校验逻辑回读核对；与 mlservice.py enable-console 一致。 */
    public void enableConsole(Probe st) throws IOException {
        byte[] ack = exchange(pktSelector(1), 0x01);
        for (byte b : ack) if (b != 0) throw new IOException("selector ACK 非全零: " + hex(ack));

        byte[] afterLive = readCbw(pktConfig(0x10, true));
        byte[] expect = Arrays.copyOf(st.cfgLive, st.cfgLive.length);
        expect[0x680] = 0x01;
        expect[0x681] = 0x00;
        if (!Arrays.equals(afterLive, expect)) {
            int diffAt = -1;
            for (int i = 0; i < Math.min(afterLive.length, expect.length); i++) {
                if (afterLive[i] != expect[i]) { diffAt = i; break; }
            }
            throw new IOException("live RAM 回读与预期不一致（首个差异偏移 0x" + Integer.toHexString(diffAt) + "）");
        }
        byte[] after10 = readCbw(pktConfig(0x10, false));
        byte[] after11 = readCbw(pktConfig(0x11, false));
        if (!Arrays.equals(after10, st.cfg10) || !Arrays.equals(after11, st.cfg11))
            throw new IOException("存档配置 bank 0x10/0x11 被意外改动，已中止！");
    }

    /** 写 RAM 选择子 0x9340=0（关闭串口控制台）并按校验逻辑回读核对；与 mlservice.py disable-console 一致。 */
    public void disableConsole(Probe st) throws IOException {
        if (st.w10 != 0 || st.w11 != 0)
            throw new IOException(String.format(Locale.US,
                    "存档配置的 0x9340 非原厂值（saved 0x10=0x%04X / 0x11=0x%04X），已中止", st.w10, st.w11));
        byte[] ack = exchange(pktSelector(0), 0x01);
        for (byte b : ack) if (b != 0) throw new IOException("selector ACK 非全零: " + hex(ack));

        byte[] afterLive = readCbw(pktConfig(0x10, true));
        byte[] expect = Arrays.copyOf(st.cfgLive, st.cfgLive.length);
        expect[0x680] = 0x00;
        expect[0x681] = 0x00;
        if (!Arrays.equals(afterLive, expect)) {
            int diffAt = -1;
            for (int i = 0; i < Math.min(afterLive.length, expect.length); i++) {
                if (afterLive[i] != expect[i]) { diffAt = i; break; }
            }
            throw new IOException("live RAM 回读与预期不一致（首个差异偏移 0x" + Integer.toHexString(diffAt) + "）");
        }
        byte[] after10 = readCbw(pktConfig(0x10, false));
        byte[] after11 = readCbw(pktConfig(0x11, false));
        if (!Arrays.equals(after10, st.cfg10) || !Arrays.equals(after11, st.cfg11))
            throw new IOException("存档配置 bank 0x10/0x11 被意外改动，已中止！");
    }
}
