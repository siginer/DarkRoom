package com.fish.lumixhub.s9;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 04DA:FFFE 相机服务模式命令控制台（CDC-ACM 115200 8N1，DTR+RTS=1）。
 *
 * <p>协议照搬 Python 端 kit/s9mod/console.py 与 S9FlashOTG/SerialConsole.java：
 * 每条命令以 CR 结尾，相机回显命令并在提示符 {@code >} 处结束。支持的命令只有：
 * version / dq / eq / echo / avio_lut_read_test / read_ow / write_ow。
 * 所有 RAM 读写都走这里；dq 一次固定回 16 字节（两个 qword 的十六进制文本）。</p>
 */
public final class S9Console implements AutoCloseable {

    public static final int VID = 0x04DA;
    public static final int PID_SERVICE = 0x2370;
    public static final int PID_NORMAL = 0x2372;
    public static final int PID_CDC = 0xFFFE;

    private static final Charset LATIN1 = Charset.forName("ISO-8859-1");
    private static final long IDLE_GAP_MS = 250;
    private static final long DQ_TIMEOUT_MS = 4000;
    private static final long EQ_TIMEOUT_MS = 4000;
    private static final Pattern DUMP_RE =
            Pattern.compile("([0-9A-Fa-f]{16}):\\s*([0-9A-Fa-f]{16})\\s+([0-9A-Fa-f]{16})");
    private static final Pattern NATIVE_RE = Pattern.compile("S9_NATIVE_RESULT_(-?[0-9]+)");
    private static final Pattern MODEL_RE = Pattern.compile("Modelname\\s*:\\s*(\\S+)");
    private static final Pattern FW_RE = Pattern.compile("Version\\s*:\\s*([0-9A-Za-z._-]+)");
    private static final Pattern INT_RE = Pattern.compile("-?[0-9]+");
    private static final Pattern OW_RE = Pattern.compile("[0-9A-Fa-f]{1,4}");

    private final UsbDeviceConnection conn;
    private final UsbInterface commIface, dataIface;
    private final UsbEndpoint epIn, epOut;

    private S9Console(UsbDeviceConnection c, UsbInterface comm, UsbInterface data,
                      UsbEndpoint in, UsbEndpoint out) {
        conn = c;
        commIface = comm;
        dataIface = data;
        epIn = in;
        epOut = out;
    }

    public static UsbDevice find(UsbManager um, int pid) {
        if (um == null) return null;
        try {
            for (UsbDevice d : um.getDeviceList().values()) {
                if (d.getVendorId() == VID && d.getProductId() == pid) return d;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** 打开 04DA:FFFE 的 CDC 串口控制台并完成同步。 */
    public static S9Console open(UsbManager m, UsbDevice d) throws IOException {
        if (m == null || d == null) throw new IOException("USB 设备为空");
        UsbDeviceConnection c = m.openDevice(d);
        if (c == null) throw new IOException("openDevice 返回 null（权限或设备被占用）");
        UsbInterface data = null, comm = null;
        UsbEndpoint in = null, out = null;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface it = d.getInterface(i);
            if (it.getInterfaceClass() == 10) data = it;
            if (it.getInterfaceClass() == 2) comm = it;
        }
        if (data != null) {
            for (int e = 0; e < data.getEndpointCount(); e++) {
                UsbEndpoint ep = data.getEndpoint(e);
                if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                if (ep.getDirection() == UsbConstants.USB_DIR_IN) {
                    if (in == null) in = ep;
                } else if (out == null) {
                    out = ep;
                }
            }
        }
        if (in == null || out == null) {
            for (int i = 0; i < d.getInterfaceCount(); i++) {
                UsbInterface it = d.getInterface(i);
                if (it.getInterfaceClass() == 2) continue;
                for (int e = 0; e < it.getEndpointCount(); e++) {
                    UsbEndpoint ep = it.getEndpoint(e);
                    if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
                    if (ep.getDirection() == UsbConstants.USB_DIR_IN) {
                        if (in == null) in = ep;
                    } else if (out == null) {
                        out = ep;
                    }
                }
            }
        }
        if (in == null || out == null) {
            StringBuilder shape = new StringBuilder();
            for (int q = 0; q < d.getInterfaceCount(); q++) {
                UsbInterface it = d.getInterface(q);
                shape.append("if").append(q).append("=").append(it.getInterfaceClass())
                        .append("/").append(it.getInterfaceSubclass())
                        .append(" ep").append(it.getEndpointCount()).append(" ");
            }
            c.close();
            throw new IOException("设备没有 CDC bulk 端点。接口普查: " + shape);
        }
        if (comm != null) c.claimInterface(comm, true);
        if (data != null) {
            if (!c.claimInterface(data, true)) {
                c.close();
                throw new IOException("claimInterface(data) 失败（被别的 App 占用？）");
            }
        }
        S9Console sc = new S9Console(c, comm, data, in, out);
        sc.setControlLineState(true);
        sc.setBaud(115200);
        sc.sync();
        return sc;
    }

    private void setControlLineState(boolean dtrRts) {
        try { conn.controlTransfer(0x21, 0x22, dtrRts ? 0x03 : 0x00, 0, new byte[0], 0, 50); }
        catch (Throwable ignored) { }
    }

    private void setBaud(int b) {
        try {
            byte[] p = new byte[7];
            p[0] = (byte) (b & 0xFF); p[1] = (byte) ((b >> 8) & 0xFF);
            p[2] = (byte) ((b >> 16) & 0xFF); p[3] = (byte) ((b >> 24) & 0xFF);
            p[4] = 0; p[5] = 0; p[6] = 8;
            conn.controlTransfer(0x21, 0x20, 0, 0, p, p.length, 50);
        } catch (Throwable ignored) { }
    }

    // ---------------- 底层收发 ----------------

    private void writeRaw(byte[] data) throws IOException {
        int off = 0;
        long deadline = System.currentTimeMillis() + 8000;
        while (off < data.length) {
            int n = Math.min(64, data.length - off);
            int sent = conn.bulkTransfer(epOut, data, off, n, 3000);
            if (sent <= 0) {
                if (System.currentTimeMillis() > deadline) throw new IOException("串口写超时");
                sleep(5);
                continue;
            }
            off += sent;
        }
    }

    private void sendLine(String text) throws IOException {
        writeRaw((text + "\r").getBytes(LATIN1));
    }

    private byte[] readChunk(int timeoutMs) {
        byte[] buf = new byte[512];
        try {
            int n = conn.bulkTransfer(epIn, buf, buf.length, timeoutMs);
            if (n > 0) return Arrays.copyOf(buf, n);
        } catch (Throwable ignored) { }
        return new byte[0];
    }

    private void discardInput() {
        for (int i = 0; i < 32; i++) {
            if (readChunk(10).length == 0) break;
        }
    }

    /** 连上后先发几条裸 CR 吸掉开场残留/丢掉的首字节（真机常见）。 */
    public void sync() {
        for (int i = 0; i < 6; i++) {
            discardInput();
            try { writeRaw(new byte[]{(byte) 0x0D}); } catch (Throwable ignored) { }
            sleep(200);
        }
        discardInput();
    }

    private static final String[] ALLOWED = {
            "dq", "eq", "echo", "avio_lut_read_test", "sx", "rx", "version",
            "se", "read_ow", "write_ow"
    };

    private static void validate(String text) throws IOException {
        String s = text == null ? "" : text.trim();
        if (s.isEmpty()) throw new IOException("空命令");
        String head = s.split(" ")[0];
        for (String a : ALLOWED) if (a.equals(head)) return;
        throw new IOException("命令不在白名单：" + head);
    }

    /** 发一条命令并等回显+提示符；返回原文（含回显）。 */
    public String command(String text, long timeoutMs) throws IOException {
        validate(text);
        sendLine(text);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long deadline = System.currentTimeMillis() + Math.max(200, timeoutMs);
        long last = System.currentTimeMillis();
        while (System.currentTimeMillis() < deadline) {
            byte[] chunk = readChunk(50);
            if (chunk.length > 0) {
                out.write(chunk, 0, chunk.length);
                last = System.currentTimeMillis();
                String s = new String(out.toByteArray(), LATIN1);
                if (s.indexOf(62) >= 0) break;
            } else if (out.size() > 0 && System.currentTimeMillis() - last >= IDLE_GAP_MS) {
                break;
            }
        }
        if (out.size() == 0) throw new IOException("控制台无应答：" + text);
        String all = new String(out.toByteArray(), LATIN1);
        if (!echoOk(text, all)) {
            throw new IOException("回显不匹配：发 " + text + " 收 "
                    + all.substring(0, Math.min(80, all.length())).replace("\r", " ").replace("\n", " "));
        }
        return all;
    }

    private static boolean echoOk(String sent, String received) {
        int i = 0;
        while (i < received.length()) {
            char ch = received.charAt(i);
            if (ch == 13 || ch == 10 || ch == 32 || ch == 62 || ch == 27) { i++; continue; }
            break;
        }
        String head = received.substring(i);
        if (head.startsWith(sent)) return true;
        if (sent.length() > 1 && head.startsWith(sent.substring(1))) return true;
        return false;
    }

    // ---------------- 基本命令 ----------------

    /** version 应答 → {机型, 固件号}；解析失败抛异常。 */
    public String[] version() throws IOException {
        String text = command("version", 4000);
        Matcher mm = MODEL_RE.matcher(text);
        Matcher fm = FW_RE.matcher(text);
        if (mm.find() && fm.find()) return new String[]{mm.group(1), fm.group(1)};
        throw new IOException("version 应答无法解析：" + text.substring(0, Math.min(100, text.length())));
    }

    /** dq addr：一次固定返回 16 字节，按需要拼出 length 字节。 */
    public byte[] dqBytes(long addr, int length) throws IOException {
        if (length <= 0) throw new IOException("dq length 必须为正");
        if ((addr & 7) != 0) throw new IOException("dq 地址不是 8 字节对齐：0x" + Long.toHexString(addr));
        int padded = (length + 15) / 16 * 16;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int off = 0; off < padded; off += 16) {
            int span = Math.min(16, padded - off);
            String text = command("dq " + Long.toHexString(addr + off), DQ_TIMEOUT_MS);
            out.write(parseDump(text, span));
        }
        return Arrays.copyOf(out.toByteArray(), length);
    }

    private static byte[] parseDump(String text, int expected) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Matcher m = DUMP_RE.matcher(text);
        while (m.find()) {
            long lo = Long.parseUnsignedLong(m.group(2), 16);
            long hi = Long.parseUnsignedLong(m.group(3), 16);
            writeLe64(out, lo);
            writeLe64(out, hi);
            if (out.size() >= expected) break;
        }
        if (out.size() < expected) {
            throw new IOException("dq 应答太短：需要 " + expected + " 实得 " + out.size());
        }
        return Arrays.copyOf(out.toByteArray(), expected);
    }

    private static void writeLe64(ByteArrayOutputStream out, long v) {
        for (int i = 0; i < 8; i++) out.write((int) ((v >>> (i * 8)) & 0xFF));
    }

    /** eq addr value：按 8 字节 qword 写 RAM（一次一条命令）。 */
    public int eqBytes(long addr, byte[] data) throws IOException {
        if ((addr & 7) != 0) throw new IOException("eq 地址不是 8 字节对齐：0x" + Long.toHexString(addr));
        if (data == null || (data.length % 8) != 0) throw new IOException("eq 数据长度不是 8 的倍数");
        int count = 0;
        for (int off = 0; off < data.length; off += 8) {
            long v = 0;
            for (int i = 7; i >= 0; i--) v = (v << 8) | (data[off + i] & 0xFFL);
            command(String.format(Locale.US, "eq %x %016x", addr + off, v), EQ_TIMEOUT_MS);
            count++;
        }
        return count;
    }

    /** 读 USB 选择子半字（默认 0x9340）。 */
    public int readOw(int address) throws IOException {
        String text = command("read_ow " + Integer.toHexString(address & 0xFFFF), 3000);
        String[] lines = text.split("\r|\n");
        for (String ln : lines) {
            String t = stripAnsi(ln);
            while (t.startsWith(">")) t = t.substring(1).trim();
            if (t.isEmpty()) continue;
            if (t.equalsIgnoreCase("read_ow " + Integer.toHexString(address & 0xFFFF))) continue;
            if (OW_RE.matcher(t).matches()) return Integer.parseInt(t, 16);
        }
        throw new IOException("read_ow 应答无法解析");
    }

    /** 写 USB 选择子半字（0x9340：1=开串口，0=关串口退出服务模式）。 */
    public void writeOw(int value, int address) throws IOException {
        command(String.format(Locale.US, "write_ow %x %04x", address & 0xFFFF, value & 0xFFFF), 3000);
    }

    /** 触发原生调用（分派指针指向的函数）并读回 STAT 里的返回值。 */
    public Long nativeCall(long timeoutMs) throws IOException {
        command("avio_lut_read_test", timeoutMs);
        String echo = command("echo $" + "{_STAT}", 6000);
        Long v = parseStat(echo);
        if (v != null && v >= 0x80000000L) v -= 0x100000000L;
        return v;
    }

    private static String stripAnsi(String s) {
        return s.replace(String.valueOf((char) 27) + "[0m", "");
    }

    private static Long parseStat(String text) {
        Matcher m = NATIVE_RE.matcher(text);
        if (m.find()) {
            try { return Long.parseLong(m.group(1)); } catch (Throwable ignored) { }
        }
        String[] lines = text.split("\r|\n");
        for (String ln : lines) {
            if (ln.contains("_STAT") || ln.contains("echo")) continue;
            String t = stripAnsi(ln).trim();
            while (t.startsWith(">")) t = t.substring(1).trim();
            if (t.isEmpty()) continue;
            if (INT_RE.matcher(t).matches()) {
                try { return Long.parseLong(t); } catch (Throwable ignored) { }
            }
        }
        return null;
    }

    // ---------------- 恢复 ----------------

    /** 把卡在「只回 NAK」的相机推出来。 */
    public boolean recover() {
        for (int i = 0; i < 6; i++) {
            try { writeRaw(new byte[]{(byte) 0x0D}); } catch (Throwable ignored) { }
            sleep(200);
            discardInput();
        }
        for (int i = 0; i < 8; i++) {
            try { writeRaw(new byte[]{(byte) 0x0A}); } catch (Throwable ignored) { }
            sleep(300);
            byte[] tail = readChunk(200);
            if (tail.length == 0 || tail[tail.length - 1] != 0x15) break;
        }
        try { version(); return true; } catch (Throwable ignored) { }
        sync();
        try { version(); return true; } catch (Throwable ignored) { }
        return false;
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignore) { }
    }

    @Override public void close() {
        setControlLineState(false);
        try { if (dataIface != null) conn.releaseInterface(dataIface); } catch (Throwable ignored) { }
        try { if (commIface != null) conn.releaseInterface(commIface); } catch (Throwable ignored) { }
        try { conn.close(); } catch (Throwable ignored) { }
    }
}
