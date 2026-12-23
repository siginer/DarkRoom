package com.fish.lumixhub.wifi;

import android.media.MediaScannerConnection;
import android.os.Environment;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一台 LUMIX 相机的 Wi-Fi 客户端。
 *
 * 兼容思路（实测依据：sapoepsilon/lumix-remote 的 S5 协议文档 + libgphoto2 + LUMIX Sync 2.0.17 反编译）：
 *   1. 先拉 :60606/Lumix/Server0/ddd，按 X_CamCapability 是否以 1 结尾决定明文/加密握手；
 *      S5 没有该字段 → 明文 req_acc；S9/S5II 等新机型可能走 req_acc_g + req_acc_e。
 *   2. 握手成功后若 accctrl 回复带第 5 个字段，则后续所有 cam.cgi 带 X-SESSION_ID。
 *   3. 所有命令串行；err_busy 1s 重试最多 5 次。
 *   4. recmode/playmode 有硬限速（≥10s 间隔、60s 内最多 3 次）—— S5 会被频繁切模式卡死。
 *   5. 列目录只在 playmode；取景只在 recmode。两者不能同时。
 */
public final class LumixCam {

    public static final String DEFAULT_IP = "192.168.54.1";
    public static final int FILES_PORT = 50001;
    public static final int UPNP_PORT = 60606;

    public interface Log { void line(String s); }
    public interface Progress { void on(long done, long total); }

    private final String ip;
    private final String clientId;
    private final Log log;
    private final Object lock = new Object();
    /** Lab 复合操作锁：认证、图库、模式切换和保活不能交叉插入。 */
    private final Object labSessionLock = new Object();
    private final LinkedList<Long> modeSwitches = new LinkedList<>();
    /** 上一次模式切换的方向与时间：用来识别 rec→play→rec 这种成对切换，跳过 10s 间隔限速。 */
    private String lastModeValue;
    private long lastModeAt;

    private String sessionId;
    private volatile boolean capturing;
    /** 正在下载/传输：期间不要发 /remote/get-state 保活，否则相机会中断大图传输（S9 实测会掉到 0%） */
    public volatile boolean transferInProgress;
    /**
     * 上报给相机的连接名：相机屏幕上「正在受到远程控制」显示的就是它，
     * 握手（accctrl）与 setsetting device_name 都用这个值。
     * 与 M3.BRAND 保持一致；wifi 包刻意不依赖 UI 层，所以这里写的是字面量。
     */
    private String deviceName = "DarkRoom";
    /** 最近一次 Lab stop-stream 的时间：官方要求 stopstream 后 2.5s 内不切模式，否则 err_busy 会锁一分钟 */
    private volatile long lastStreamStop;


    public String model = "";
    public String modelNumber = "";
    public String firmware = "";
    public String udn = "";
    public String capability = "";
    public boolean encrypted;
    /** 最近一次 getstate 原文，排障用 */
    public String lastStateRaw = "";
    /** 最近一次握手失败原因，界面直接显示 */
    public String lastError = "";
    /** true = S9 / LUMIX Lab 线（HTTPS /remote + /media），false = 经典 cam.cgi */
    public boolean lab;
    /** true = 已知是 LUMIX Lab 机型（S9 等），跳过 cam.cgi 直接 /auth */
    public boolean labHint;
    /**
     * 机型线路（{@link CameraLine#route}）：1=LAB 新机型，2=SYNC 老机型，3=IMAGE 无蓝牙老机型。
     *
     * <p>为什么要单独存一份：{@link #lab} 是「这次连接实际走成了哪条会话」，
     * 而 camLine 是「这台机器属于哪一代」。两者必须分开——
     * 老机型一旦进了 cam.cgi 分支就再也不会去碰 operatepriority / /remote/*，
     * 也不该被当成 Lab 去做 play/recmode 那套高频切换。</p>
     */
    public int camLine = CameraLine.SYNC;
    /** 老机型 CDS 根容器 ObjectID：首次探测成功后缓存，避免每次 listAll 都试一遍。 */
    private String rootOid;
    /** 上次成功的 Lab token，进程重启后优先复用 */
    public String preToken = "";
    private LumixLabClient labClient;

    /** 可选：下载完成后用来触发媒体扫描；为空则跳过扫描（文件仍在，相册可能晚一点看到）。 */
    public android.content.Context scanCtx;

    public LumixCam(String ip, String clientId, Log log) {
        this.ip = ip == null || ip.isEmpty() ? DEFAULT_IP : ip;
        this.clientId = clientId == null ? "" : clientId;
        this.log = log;
    }

    public String ip() { return ip; }
    public String sessionId() { return sessionId; }
    public String labToken() { return labClient == null ? "" : labClient.token; }
    public LumixLabClient labApi() { return labClient; }
    public String deviceName() { return deviceName; }

    /** 中文线路名，写日志和界面状态用。 */
    public String lineName() {
        if (lab && labClient != null) return "新机型 LUMIX Lab";
        return camLine == CameraLine.IMAGE ? "老机型 LUMIX Image App" : "老机型 LUMIX Sync";
    }

    /** getstate 的 cammode（rec / play）；老机型专用，读不到返回空串。 */
    public String stateMode() {
        try {
            String m = state().get("cammode");
            return m == null ? "" : m;
        } catch (Throwable t) {
            return "";
        }
    }

    public static String stableClientId(String seed) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest((seed + "|fish.lumixhub|v1").getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) sb.append(String.format(Locale.US, "%02X", h[i]));
            return "4D454930-0100-1000-8001-" + sb;
        } catch (Throwable t) {
            return "4D454930-0100-1000-8001-020A0003BD13";
        }
    }

    // ---------------- 底层 HTTP ----------------

    public static final class Reply {
        public int status;
        public String text = "";
        public String result = "";
        public String[] csv = new String[0];

        public boolean ok() { return "ok".equals(result); }
    }

    private static String enc(String v) {
        if (v == null) return "";
        StringBuilder sb = new StringBuilder();
        byte[] b = v.getBytes(StandardCharsets.UTF_8);
        for (byte x : b) {
            int c = x & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~' || c == '/' || c == ':' ) {
                sb.append((char) c);
            } else {
                sb.append('%').append(String.format(Locale.US, "%02X", c));
            }
        }
        return sb.toString();
    }

    private static String query(String mode, String type, String value, String value2) {
        StringBuilder sb = new StringBuilder("mode=").append(enc(mode));
        if (type != null) sb.append("&type=").append(enc(type));
        if (value != null) sb.append("&value=").append(enc(value));
        if (value2 != null) sb.append("&value2=").append(enc(value2));
        return sb.toString();
    }

    /** 发一条 cam.cgi，串行 + err_busy 重试。 */
    public Reply cgi(String mode, String type, String value, String value2) {
        return cgi(mode, type, value, value2, 6000);
    }

    public Reply cgi(String mode, String type, String value, String value2, int timeoutMs) {
        String q = query(mode, type, value, value2);
        Reply last = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            synchronized (lock) {
                last = cgiOnce(q, timeoutMs);
            }
            if (last == null) break;
            boolean busy = "err_busy".equals(last.result) || last.text.contains("err_busy");
            if (!busy) break;
            sleep(1000);
        }
        if (last == null) {
            last = new Reply();
            last.result = "err_no_reply";
            last.text = "no reply";
        }
        if (!last.ok()) log.line("cam.cgi " + q + " → " + last.result);
        return last;
    }

    private Reply cgiOnce(String q, int timeoutMs) {
        HttpURLConnection con = null;
        try {
            URL u = new URL("http://" + ip + "/cam.cgi?" + q);
            con = (HttpURLConnection) u.openConnection();
            con.setConnectTimeout(Math.min(4000, timeoutMs));
            con.setReadTimeout(timeoutMs);
            con.setRequestProperty("User-Agent", "LUMIX Sync");
            con.setRequestProperty("Accept", "*/*");
            if (sessionId != null && !sessionId.isEmpty()) {
                con.setRequestProperty("X-SESSION_ID", sessionId);
            }
            int code = con.getResponseCode();
            InputStream is = code >= 400 ? con.getErrorStream() : con.getInputStream();
            String text = readAll(is);
            Reply r = new Reply();
            r.status = code;
            r.text = text.trim();
            parseReply(r);
            return r;
        } catch (Throwable t) {
            Reply r = new Reply();
            r.status = -1;
            r.result = "err_io";
            r.text = String.valueOf(t);
            return r;
        } finally {
            if (con != null) con.disconnect();
        }
    }

    private static void parseReply(Reply r) {
        String t = r.text == null ? "" : r.text.trim();
        if (t.startsWith("<")) {
            String res = first(t, "(?s)<(?:\\w+:)?result>(.*?)</(?:\\w+:)?result>");
            r.result = res == null ? "" : res.trim();
            r.csv = new String[] { r.result };
        } else {
            r.csv = t.split(",", -1);
            r.result = r.csv.length > 0 ? r.csv[0].trim() : "";
        }
    }

    public String getRaw(int port, String path, int timeoutMs) {
        HttpURLConnection con = null;
        try {
            URL u = new URL("http://" + ip + ":" + port + path);
            con = (HttpURLConnection) u.openConnection();
            con.setConnectTimeout(4000);
            con.setReadTimeout(timeoutMs);
            con.setRequestProperty("User-Agent", "LumixHub/0.4");
            int code = con.getResponseCode();
            InputStream is = code >= 400 ? con.getErrorStream() : con.getInputStream();
            return readAll(is);
        } catch (Throwable t) {
            return "";
        } finally {
            if (con != null) con.disconnect();
        }
    }

    // ---------------- 握手 ----------------

    /**
     * 用 ddd 里的机型名判定线路，并落一条可核对的分线日志。
     *
     * <p>真机踩过的坑：旧版本只用 SSID 猜 {@link #labHint}，机型一旦识别不出来就默认 SYNC，
     * 但 {@link #lab} 只有握手成功才置位，两条信息从来不一致，于是「这台到底是新机型还是老机型」
     * 在代码里没有唯一答案。现在统一以 camLine 为准，日志里直接把判定依据打出来。</p>
     */
    private void applyLineFromModel() {
        String raw = (modelNumber + " " + model).trim();
        if (raw.isEmpty()) return;
        int line = CameraLine.route(raw, false);
        camLine = line;
        log.line("分线：机型「" + raw + "」→ " + lineName()
                + (line == CameraLine.LAB ? "（新机型：/auth + /remote + /media）"
                        : "（老机型：cam.cgi + DLNA，全程不碰 operatepriority）"));
    }

    /** 拉 ddd → 判断握手代际 → 轮询到相机批准。 */
    public boolean ensureAccess(long timeoutMs) {
        synchronized (labSessionLock) {
            return ensureAccessLocked(timeoutMs);
        }
    }

    private boolean ensureAccessLocked(long timeoutMs) {
        if (labHint) {
            camLine = CameraLine.LAB;
            log.line("Lab 机型：跳过 cam.cgi，直接 HTTPS /auth …");
            LumixLabClient lc = new LumixLabClient(ip, log);
            if (preToken != null && !preToken.isEmpty()) {
                lc.token = preToken;
                if (lc.state(clientId)) {
                    labClient = lc;
                    lab = true;
                    camLine = CameraLine.LAB;
                    model = "LUMIX Lab";
                    lastError = "";
                    log.line("复用上次 Lab token，会话有效");
                    return true;
                }
                log.line("旧 token 失效，重新 /auth");
            }
            if (lc.auth(clientId)) {
                labClient = lc;
                lab = true;
                camLine = CameraLine.LAB;
                model = "LUMIX Lab";
                lastError = "";
                log.line("LUMIX Lab 会话已建立（Wi-Fi 直连，无需 BLE）");
                return true;
            }
            lastError = "Lab /auth 失败：" + lc.lastError
                    + "。已停止重试；请在机身退出远程控制后重新连接，禁止换用未登记 UUID。";
            log.line(lastError);
            lab = false;
            labClient = null;
            return false;
        }

        // 相机刚开热点时 HTTP 服务往往还没起来，ddd 要等几秒，不能只试一次。
        String ddd = "";
        for (int i = 0; i < 8; i++) {
            ddd = getRaw(UPNP_PORT, "/Lumix/Server0/ddd", 6000);
            if (!ddd.isEmpty()) break;
            log.line("ddd 还没响应（第 " + (i + 1) + "/8 次），1.5s 后重试…");
            sleep(1500);
        }
        boolean haveDdd = !ddd.isEmpty();
        if (!haveDdd) {
            boolean p80 = portOpen(80);
            boolean p60606 = portOpen(UPNP_PORT);
            log.line("ddd 拉不到。端口探测：80=" + p80 + " / 60606=" + p60606);
            if (!p80) {
                log.line("80 也不通：手机没真正路由到相机热点（或相机不在 Remote Shooting & View）。");
                return false;
            }
            // S9 实测：刚开热点时 60606 还没起，但 cam.cgi(80) 已经可用。
            // 不能因为 ddd 失败就放弃，直接用 cam.cgi 握手；进 playmode 后再补 ddd。
            log.line("60606 未就绪，跳过 ddd，直接走 cam.cgi 握手（之后切 playmode 再补）");
            encrypted = false;
        } else {
            model = tag(ddd, "modelName");
            modelNumber = tag(ddd, "modelNumber");
            firmware = tag(ddd, "X_FirmVersion");
            udn = tag(ddd, "UDN");
            capability = tag(ddd, "X_CamCapability");
            encrypted = capability.endsWith("1");
            applyLineFromModel();
            log.line("ddd: " + model + " / " + modelNumber + " / fw " + firmware
                    + (capability.isEmpty() ? "（无 X_CamCapability）" : " / cap " + capability));
        }
        log.line("握手方式：" + (encrypted ? "req_acc_g → req_acc_e（加密）" : "先试 req_acc（明文）"));

        long deadline = System.currentTimeMillis() + timeoutMs;
        int nonce = 0;
        boolean granted = false;
        boolean waitingLogged = false;

        while (System.currentTimeMillis() < deadline) {
            Reply r;
            if (encrypted) {
                if (nonce == 0) {
                    Reply g = cgi("accctrl", "req_acc_g", clientId, null);
                    nonce = parseNonce(g.text);
                    if (nonce == 0) {
                        log.line("req_acc_g 没给 nonce（" + brief(g.text) + "），回退明文 req_acc");
                        encrypted = false;
                        continue;
                    }
                    log.line(String.format(Locale.US, "req_acc_g → nonce 0x%08X", nonce));
                }
                r = cgi("accctrl", "req_acc_e", encryptAcc(clientId, nonce), encryptAcc(deviceName, nonce));
            } else {
                r = cgi("accctrl", "req_acc", clientId, deviceName);
            }

            // 有些固件（S9 等）accctrl 返回 XML：<camrply><result>ok,,remote,encrypted,<sid></result></camrply>。
            // 用原始 text 判断 startsWith("ok") 永远失败，会一直轮询到超时。
            // 必须用 parseReply 解析出的 result（XML 取 <result> 内容，CSV 取第一段）。
            String raw = r.text == null ? "" : r.text.trim();
            String t;
            if (raw.startsWith("<")) {
                // XML：取 <result> 内容（可能本身就是 CSV）
                t = r.result == null ? "" : r.result.trim();
                if (t.isEmpty()) t = raw;
            } else {
                // CSV：必须保留整行，第 5 段才是 session
                t = raw;
            }
            log.line("accctrl HTTP " + r.status + " raw: " + raw);
            if (r.status == 404) {
                // S9 这一代没有 cam.cgi，改走 LUMIX Lab 的 HTTPS 线
                log.line("cam.cgi 404，尝试 LUMIX Lab HTTPS /auth …");
                LumixLabClient lc = new LumixLabClient(ip, log);
                if (lc.auth(clientId)) {
                    labClient = lc;
                    lab = true;
                    camLine = CameraLine.LAB;
                    model = "LUMIX Lab";
                    lastError = "";
                    log.line("LUMIX Lab 会话已建立（S9 线）");
                    return true;
                }
                lastError = "该机型不提供 /cam.cgi，且 Lab /auth 失败：" + lc.lastError;
                log.line(lastError);
                return false;
            }
            if (t.startsWith("ok_under_research")) {
                if (!waitingLogged) {
                    log.line("相机正在等待确认：请在相机屏幕上点「允许 / OK」");
                    waitingLogged = true;
                }
                sleep(1000);
                continue;
            }
            if (t.startsWith("ok")) {
                parseSession(t, r.text);
                granted = true;
                log.line("握手成功：" + brief(t) + (sessionId == null ? "" : " · session=" + sessionId));
                break;
            }
            if (t.contains("err_user_refused")) {
                log.line("相机拒绝了本次连接（err_user_refused）");
                return false;
            }
            if (t.contains("err_others_requesting")) {
                log.line("另一台设备正在连相机（err_others_requesting）——先关掉 LUMIX Lab / Sync");
                return false;
            }
            if (t.contains("err_non_support")) {
                log.line("相机不支持该握手（err_non_support）");
                return false;
            }
            if (encrypted && (t.contains("err_param") || t.contains("err_reject"))) {
                log.line("加密握手被拒（" + brief(t) + "），回退明文 req_acc");
                encrypted = false;
                nonce = 0;
                continue;
            }
            if (!encrypted && (t.contains("err_param") || t.contains("err_reject") || t.contains("err_non_support"))) {
                // 没有 ddd 时不知道是不是加密机型：明文被拒就改试加密握手
                log.line("明文握手被拒（" + brief(t) + "），改试 req_acc_g / req_acc_e");
                encrypted = true;
                nonce = 0;
                continue;
            }
            log.line("握手轮询：" + brief(t));
            sleep(1000);
        }

        if (!granted) {
            lastError = "握手超时（" + (timeoutMs / 1000) + "s），请查看诊断日志里的 accctrl 原文";
            log.line(lastError);
            return false;
        }

        // 没有 ddd 时，握手成功后切一次 playmode，让 UPnP/CDS 起来再补 ddd
        if (!haveDdd) {
            log.line("握手成功；切 playmode 让 UPnP/CDS 就绪…");
            playMode();
            String d2 = getRaw(UPNP_PORT, "/Lumix/Server0/ddd", 6000);
            if (!d2.isEmpty()) {
            model = tag(d2, "modelName");
            modelNumber = tag(d2, "modelNumber");
            firmware = tag(d2, "X_FirmVersion");
            udn = tag(d2, "UDN");
            capability = tag(d2, "X_CamCapability");
            applyLineFromModel();
                log.line("补到 ddd: " + model + " / " + modelNumber + " / fw " + firmware);
            } else {
                log.line("60606 仍不可用（列目录会失败，取景/拍照仍可走 cam.cgi）");
            }
        }

        // 后段：设备名 / RAW / 能力 / 状态
        cgi("setsetting", "device_name", deviceName, null);
        Reply raw = cgi("setsetting", "raw_img_send", "enable", null);
        if (!raw.ok() && !"err_param".equals(raw.result)) {
            log.line("raw_img_send=enable → " + raw.result + "（部分机型不支持，忽略）");
        }
        cgi("getinfo", "capability", null, null, 10000);
        cgi("getinfo", "allmenu", null, null, 20000);
        cgi("getinfo", "curmenu", null, null, 10000);
        cgi("getinfo", "lens", null, null);
        Reply st = cgi("getstate", null, null, null);
        if ("high".equals(stateValue(st.text, "temperature"))) {
            log.line("相机温度过高（temperature=high），暂停操作");
            return false;
        }
        return true;
    }

    private void parseSession(String accText, String rawText) {
        String[] f = accText == null ? new String[0] : accText.split(",", -1);
        if (f.length >= 5 && !f[4].trim().isEmpty()) {
            sessionId = f[4].trim();
            return;
        }
        // XML 固件可能把 session 放在独立标签里
        String sid = tag(rawText, "session_id");
        if (sid.isEmpty()) sid = tag(rawText, "sessionId");
        if (sid.isEmpty()) sid = tag(rawText, "session");
        if (!sid.isEmpty()) sessionId = sid;
    }

    static int parseNonce(String text) {
        if (text == null) return 0;
        String t = text.trim();
        // CSV：ok,<8 hex>
        String[] f = t.split(",", -1);
        if (f.length >= 2 && "ok".equals(f[0].trim())) {
            try { return (int) (Long.parseLong(f[1].trim(), 16) & 0xFFFFFFFFL); }
            catch (Throwable ignored) { }
        }
        // XML：<nonce>...</nonce> / <nonce_value>...</nonce_value>
        String n = tag(t, "nonce");
        if (n.isEmpty()) n = tag(t, "nonce_value");
        if (n.isEmpty()) n = tag(t, "nonceValue");
        if (!n.isEmpty()) {
            try { return (int) (Long.parseLong(n.trim(), 16) & 0xFFFFFFFFL); }
            catch (Throwable ignored) { }
        }
        return 0;
    }

    /** LUMIX Sync 的 req_acc_e 变换：0xFF 补齐到 4 字节，大端 uint32 异或 nonce，字节反转，%08x。 */
    static String encryptAcc(String text, int nonce) {
        int n = nonce == 0 ? 0x9024A5EC : nonce;
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        int padded = (raw.length + 3) / 4 * 4;
        byte[] b = new byte[padded];
        System.arraycopy(raw, 0, b, 0, raw.length);
        for (int i = raw.length; i < padded; i++) b[i] = (byte) 0xFF;

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < padded; i += 4) {
            int v = ((b[i] & 0xFF) << 24) | ((b[i + 1] & 0xFF) << 16)
                    | ((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF);
            v ^= n;
            int rev = Integer.reverseBytes(v);
            sb.append(String.format(Locale.US, "%08x", rev));
        }
        return sb.toString();
    }

    // ---------------- 状态与模式 ----------------

    public Map<String, String> state() {
        Reply r = cgi("getstate", null, null, null);
        lastStateRaw = r.text == null ? "" : r.text;
        Map<String, String> m = new TreeMap<>();
        if (!r.ok()) return m;
        // G100D 的返回是 <camr><result>ok</result><state>...</state></camr>，
        // 直接从整段跑 <tag>value</tag> 会先命中外层 <camr> 并把里面全吞掉，
        // 结果 cammode 永远是 null。必须先截出 <state>...</state> 再解析子项。
        String block = r.text == null ? "" : r.text;
        int a = block.indexOf("<state>");
        int b = block.indexOf("</state>");
        if (a >= 0 && b > a) block = block.substring(a + "<state>".length(), b);
        Matcher mm = Pattern.compile("(?s)<(\\w+)>(.*?)</\\1>").matcher(block);
        while (mm.find()) m.put(mm.group(1), mm.group(2).trim());
        return m;
    }

    private static String stateValue(String xml, String key) {
        Matcher mm = Pattern.compile("(?s)<" + key + ">(.*?)</" + key + ">").matcher(xml == null ? "" : xml);
        return mm.find() ? mm.group(1).trim() : "";
    }

    /** playmode：列目录/下载前必须。带硬限速，避免把 S5 切死。 */
    public boolean playMode() {
        Map<String, String> st = state();
        if ("play".equals(st.get("cammode"))) return true;
        if (!switchMode("playmode")) return false;
        for (int i = 0; i < 30; i++) {
            sleep(500);
            if ("play".equals(state().get("cammode"))) return true;
        }
        log.line("切 playmode 后 cammode 仍是 " + state().get("cammode")
                + "；getstate=" + brief(lastStateRaw));
        return false;
    }

    /** recmode：取景/拍摄前必须。 */
    public boolean recMode() {
        Map<String, String> st = state();
        if ("rec".equals(st.get("cammode"))) return true;
        if (!switchMode("recmode")) return false;
        for (int i = 0; i < 30; i++) {
            sleep(500);
            if ("rec".equals(state().get("cammode"))) return true;
        }
        log.line("切 recmode 后 cammode 仍是 " + state().get("cammode")
                + "；getstate=" + brief(lastStateRaw));
        return false;
    }

    private boolean switchMode(String value) {
        synchronized (lock) {
            long now = System.currentTimeMillis();
            while (!modeSwitches.isEmpty() && now - modeSwitches.getFirst() > 60000) modeSwitches.removeFirst();
            // ★ 老机型的实时传输天生就是「rec → play（Browse/取图）→ rec」成对切换。
            //   旧限速对成对切换也照打：间隔 10s + 60s 内最多 3 次 —— 等于拍两张就要等 40 秒，
            //   表现就是「连上之后老机型卡在那里」，而新机型（Lab 线）根本不走这条路。
            //   这里只放宽「换方向」的那一次（rec↔play），同方向连发仍按 10s 老规矩；
            //   Lab 线的 60s 上限保持 3 次不变，老机型放到 8 次（= 4 个来回/分钟）。
            boolean flip = lastModeValue != null && !lastModeValue.equals(value);
            long sinceLast = lastModeAt <= 0 ? Long.MAX_VALUE : now - lastModeAt;
            boolean quickFlip = flip && sinceLast < 10000;
            if (quickFlip) {
                log.line(value + "：与 " + (sinceLast / 1000.0) + "s 前的 " + lastModeValue
                        + " 成对切换，跳过 10s 限速");
            } else if (!modeSwitches.isEmpty()) {
                long wait = modeSwitches.getLast() + 10000 - now;
                if (wait > 0) {
                    log.line("模式切换限速：等 " + (wait / 1000) + "s（相机怕频繁切）");
                    sleep(wait);
                }
            }
            now = System.currentTimeMillis();
            while (!modeSwitches.isEmpty() && now - modeSwitches.getFirst() > 60000) modeSwitches.removeFirst();
            // 老机型每次实时传输本来就是 rec→play→rec 一对，上限 3 次等于「一分钟只允许
            // 拍一张半」；放宽到 6 次（3 对）既够用，又不至于把相机切晕。
            int cap = (lab && labClient != null) ? 3 : 6;
            if (modeSwitches.size() >= cap) {
                long wait = modeSwitches.getFirst() + 60000 - now;
                if (wait > 0) {
                    log.line("60s 内已切 " + modeSwitches.size() + " 次（上限 " + cap + "），等 "
                            + (wait / 1000) + "s");
                    sleep(wait);
                }
            }
            modeSwitches.addLast(System.currentTimeMillis());
            lastModeValue = value;
            lastModeAt = System.currentTimeMillis();
        }
        Reply r = cgi("camcmd", null, value, null, 10000);
        log.line(value + " → " + r.result);
        return r.ok() || "ok_shoot_mode_changed".equals(r.result) || "wifi_reset".equals(r.result);
    }

    // ---------------- 列目录 ----------------

    public static volatile boolean manualGalleryOpen;

    /** 让正在进行的 Lab 图库分页读取尽快停止（页面关闭 / 开始下载时调用）。 */
    public void cancelList() {
        if (lab && labClient != null) labClient.cancelGallery();
    }

    /** 最近一次 Lab 图库读取是否只拿到部分列表（超时 / 中途停止）。 */
    public boolean lastListPartial() {
        return lab && labClient != null && labClient.lastGalleryPartial;
    }

    public List<CamFile> listAll(int max) throws Exception {
        if (lab && labClient != null && !manualGalleryOpen) {
            log.line("已阻止非手动相册的完整图库读取");
            StackTraceElement[] galleryStack = Thread.currentThread().getStackTrace();
            for (int i = 3; i < galleryStack.length && i < 12; i++) {
                log.line("被阻止的图库调用栈 " + galleryStack[i].getClassName() + "." + galleryStack[i].getMethodName());
            }
            throw new Exception("只有手动打开相机相册才能读取完整图库");
        }        synchronized (labSessionLock) {
            return listAllLocked(max);
        }
    }

    /**
     * 后台图库监控专用：只读最新 n 张，用于「比基线新就自动传」。
     *
     * <p>与 {@link #listAll} 的区别：不做全量分页扫描，代价只有一个 current-sd + count + 一页 info；
     * 也不受「只有手动相册才能读图库」的限制 —— 官方 /auto-transfer/get-content-info 在 S9 上
     * 长期返回空队列（真机连续实测），图库比对才是可靠的新照片发现方式。</p>
     */
    public List<CamFile> listLatest(int n) throws Exception {
        synchronized (labSessionLock) {
            if (lab && labClient != null) return labList(n);
            return listAllLocked(n);
        }
    }

    private List<CamFile> listAllLocked(int max) throws Exception {        if (lab && labClient != null) return labList(max);
        if (!playMode()) throw new Exception("相机没有进入 playmode（cammode=" + stateMode() + "）");
        String root = resolveRootOid();
        List<CamFile> out = new ArrayList<>();
        int start = 0;
        int total = Integer.MAX_VALUE;
        int guard = 0;
        while (start < total && guard++ < 40 && out.size() < max) {
            Cds.BrowseResult r = browseRetry(root, start, 50);
            Cds.Didl d = Cds.parseDidl(r.didl);
            out.addAll(d.items);
            for (Cds.Container c : d.containers) {
                int need = c.childCount <= 0 ? 200 : Math.min(c.childCount, 500);
                int s = 0;
                int g2 = 0;
                while (s < need && g2++ < 20 && out.size() < max) {
                    Cds.BrowseResult cr = browseRetry(c.id, s, Math.min(50, need - s));
                    Cds.Didl cd = Cds.parseDidl(cr.didl);
                    out.addAll(cd.items);
                    if (cr.returned <= 0) break;
                    s += cr.returned;
                }
            }
            total = r.total;
            if (r.returned <= 0) break;
            start += r.returned;
        }
        Collections.sort(out, new Comparator<CamFile>() {
            @Override public int compare(CamFile a, CamFile b) {
                return num(b.id + b.name) - num(a.id + a.name);
            }
        });
        if (out.size() > max) out = new ArrayList<>(out.subList(0, max));
        log.line("列出 " + out.size() + " 个文件（相机报告 " + total + "）");
        return out;
    }

    /** 官方 Lab 拍摄后自动传输队列（通道①：/auto-transfer/get-content-info，不切 playmode，不调 transfer/notify）。 */
    public List<CamFile> listAutoTransfers(int max) {
        synchronized (labSessionLock) {
            if (!lab || labClient == null) return null;
            return toTransferFiles(labClient.autoTransferList(max));
        }
    }

    /** 官方 Lab 相机端手动发图队列（通道②：/media/transfer/count + /media/transfer/info，需配对 transfer/notify）。 */
    public List<CamFile> listPendingTransfers(int max) {
        synchronized (labSessionLock) {
            if (!lab || labClient == null) return null;
            return toTransferFiles(labClient.transferList(max));
        }
    }

    private List<CamFile> toTransferFiles(List<LumixLabClient.Item> items) {
        List<CamFile> out = new ArrayList<CamFile>();
        if (items == null) return out;
        for (LumixLabClient.Item it : items) {
            if (it.id.isEmpty()) continue;
            // Type: 1=RAW, 2=JPEG, 3=RAW+JPEG, 6=HEIF, 7=RAW+HEIF
            boolean hasJpg = it.type == 2 || it.type == 3;
            boolean hasHeif = it.type == 6 || it.type == 7;
            if (hasJpg || hasHeif) {
                int reqType = hasHeif ? 6 : 2;
                String defExt = hasHeif ? ".HIF" : ".JPG";
                CamFile f = new CamFile();
                f.id = it.id + ":" + reqType;
                f.title = it.id;
                String low = it.name.toLowerCase(Locale.US);
                f.name = (low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".hif"))
                        ? it.name : stripExt(it.name) + defExt;
                f.date = it.date;
                f.size = it.size;
                f.orientation = it.orientation;
                f.thumbUrl = labThumbUrl(it, reqType);
                f.previewUrl = labThumbUrl(it, reqType);
                f.originalUrl = "labfull:" + it.id + ":" + reqType + ":" + it.size;
                out.add(f);
            } else if (it.type == 1) {
                CamFile f = new CamFile();
                f.id = it.id + ":1";
                f.title = it.id;
                f.name = it.name.toLowerCase(Locale.US).endsWith(".rw2") ? it.name : stripExt(it.name) + ".RW2";
                f.date = it.date;
                f.size = it.rawSize > 0 ? it.rawSize : it.size;
                f.orientation = it.orientation;
                f.thumbUrl = labThumbUrl(it, 1);
                f.previewUrl = labThumbUrl(it, 1);
                f.originalUrl = "labfull:" + it.id + ":1:" + f.size;
                out.add(f);
            }
        }
        return out;
    }

    public void notifyTransferDone(CamFile f, boolean ok) {
        if (!lab || labClient == null || f == null) return;
        String id = f.title != null && !f.title.isEmpty() ? f.title : f.id.split(":")[0];
        if (id != null && !id.isEmpty()) {
            labClient.transferNotify(id, ok ? "ok" : "ng");
        }
    }

    public void setSdSlot(String slot) {
        if (lab && labClient != null && slot != null && !slot.isEmpty()) {
            labClient.preferredSd = slot;
        } else if (!lab && slot != null && !slot.isEmpty()) {
            try { cgi("setsetting", "sd_memory", slot.toLowerCase(Locale.US), null, 5000); }
            catch (Throwable ignored) { }
        }
    }

    /** 缩略图 URL 带上图片类型，媒体接口坏掉时可以回退到 /media/image?ImageSize=2。 */
    private static String labThumbUrl(LumixLabClient.Item it, int type) {
        String tk = it.authToken == null ? "" : it.authToken;
        return "labthumb:" + it.id + ":" + type + ":" + tk;
    }

    /**
     * 把相机从「远程控制 / 手机优先」态交还机身。
     *
     * <p>相机被接管时图库与推流会整片回 {@code err_critical}。2026-12-07 S9 实测：
     * 快门走过 Wi-Fi 接管路径（{@code operatepriority=0x01}）之后，
     * {@code gallery/count}、{@code gallery/info}、{@code start-stream} 全部 err_critical，
     * 相机屏显「正在受到远程控制」。先交还机身再重试一次，成功率明显更高。</p>
     */
    public boolean releaseRemote() {
        if (!lab || labClient == null) return false;
        synchronized (labSessionLock) {
            try {
                boolean ok = labClient.bodyPriority();
                log.line("交还机身优先（解除远程控制）=" + (ok ? "ok" : "被拒"));
                sleep(400);
                return ok;
            } catch (Throwable t) {
                log.line("交还机身优先异常：" + t.getMessage());
                return false;
            }
        }
    }

    private List<CamFile> labList(int max) throws Exception {
        List<CamFile> out = new ArrayList<CamFile>();
        List<LumixLabClient.Item> items;
        try {
            items = labClient.gallery(max);
        } catch (Exception first) {
            // 相机被留在远程控制 / 手机优先态时图库整片回 err_critical：先交还机身再试一次
            log.line("图库读取失败（" + first.getMessage() + "），先交还机身再重试一次");
            releaseRemote();
            items = labClient.gallery(max);
        }
        for (LumixLabClient.Item it : items) {
            if (it.id.isEmpty()) continue;
            String low = it.name.toLowerCase(Locale.US);
            boolean isVid = it.type == 4 || it.type == 5 || low.endsWith(".mp4") || low.endsWith(".mov");
            if (isVid) {
                CamFile f = new CamFile();
                f.id = it.id + ":4";
                f.name = low.endsWith(".mp4") || low.endsWith(".mov") ? it.name : (stripExt(it.name) + ".MP4");
                f.date = it.date;
                f.size = it.size;
                f.orientation = it.orientation;
                f.video = true;
                f.thumbUrl = labThumbUrl(it, 4);
                f.previewUrl = labThumbUrl(it, 4);
                f.originalUrl = "labfull:" + it.id + ":" + (it.type > 0 ? it.type : 4) + ":" + it.size;
                out.add(f);
                continue;
            }
            boolean hasJpg = it.type == 2 || it.type == 3;
            // 只有相机真的报告了 RAW 尺寸才生成 RW2 条目：否则会凭空多出一个
            // 0 字节的假 RAW，下载必然失败并污染日志（真机 P1090740.RW2 就是这么来的）。
            boolean hasRaw = it.rawSize > 0 && (it.type == 1 || it.type == 3);
            if (hasJpg) {
                CamFile f = new CamFile();
                f.id = it.id + ":2";
                f.name = low.endsWith(".jpg") ? it.name : stripExt(it.name) + ".JPG";
                f.date = it.date;
                f.size = it.size;
                f.orientation = it.orientation;
                f.thumbUrl = labThumbUrl(it, 2);
                f.previewUrl = labThumbUrl(it, 2);
                f.originalUrl = "labfull:" + it.id + ":2:" + it.size;
                out.add(f);
            }
            if (hasRaw) {
                CamFile f = new CamFile();
                f.id = it.id + ":1";
                f.name = stripExt(it.name) + ".RW2";
                f.date = it.date;
                f.size = it.rawSize;
                f.orientation = it.orientation;
                f.thumbUrl = labThumbUrl(it, 1);
                f.previewUrl = labThumbUrl(it, 1);
                f.rawUrl = "labfull:" + it.id + ":1:" + it.rawSize;
                out.add(f);
            }
        }
        if (out.size() > max) out = new ArrayList<CamFile>(out.subList(0, max));
        return out;
    }

    private Cds.BrowseResult browseRetry(String oid, int start, int count) throws Exception {
        Cds.BrowseResult r = null;
        for (int i = 0; i < 3; i++) {
            r = Cds.browse(ip, oid, start, count);
            if (r.errorCode == null) return r;
            if ("701".equals(r.errorCode)) {
                // ★ 701 的真正含义不是「等一下就好」，而是「相机不在回放态 / 这个 ObjectID 它不认」。
                //   旧代码只是 sleep(1500) 再盲试三次，相机根本没被切过去，于是三次必失败，
                //   listAll 抛异常 → 调用方连 returnToRec 都跑不到 → 相机永久停在回放/远程控制。
                //   这里必须回读 cammode，不在 play 就真的补发一次 playmode。
                String m = stateMode();
                log.line("Browse 701（No such object）· ObjectID=\"" + oid + "\" · cammode="
                        + (m.isEmpty() ? "(读不到)" : m) + " → 第 " + (i + 1) + "/3 次重试");
                if (!"play".equalsIgnoreCase(m)) {
                    boolean sw = playMode();
                    log.line("701 补救：补发 playmode " + (sw ? "ok" : "失败"));
                } else {
                    // 已经是 play 还 701 —— 多半是根容器 ObjectID 不对，交给 resolveRootOid 处理。
                    sleep(500);
                }
                continue;
            }
            throw new Exception("Browse " + r.errorCode + " " + r.errorDesc);
        }
        throw new Exception("Browse 失败：" + (r == null ? "?" : r.errorCode + " " + r.errorDesc)
                + "（cammode=" + stateMode() + "）");
    }

    /**
     * 探测老机型 CDS 的根容器 ObjectID。
     *
     * <p>G100D 真机实证：ObjectID="0" 一路 701 No such object，而相机明明已在回放态。
     * 各代 Lumix 的 CDS 根 ID 并不统一（0 / 1 / -1 / 0$0），旧代码写死 "0"，
     * 于是老机型的「实时传输」和「相机相册」全都走不通。这里按候选表逐个试一遍，
     * 第一个能返回容器的就缓存下来，后续 listAll 直接复用。</p>
     */
    private String resolveRootOid() {
        if (rootOid != null) return rootOid;
        String[] cand = { "0", "1", "-1", "0$0", "" };
        for (String c : cand) {
            try {
                Cds.BrowseResult r = Cds.browse(ip, c, 0, 1);
                if (r.errorCode == null) {
                    rootOid = c;
                    log.line("CDS 根容器 ObjectID = \"" + c + "\"（返回 " + r.returned + "/" + r.total + "）");
                    return c;
                }
                log.line("CDS 根容器试 \"" + c + "\" → " + r.errorCode + " " + r.errorDesc);
            } catch (Throwable t) {
                log.line("CDS 根容器试 \"" + c + "\" 异常：" + t.getMessage());
            }
        }
        rootOid = "0";
        log.line("CDS 根容器探测全部失败，回退 \"0\"（相机可能不在回放态）");
        return rootOid;
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s.trim()); } catch (Throwable t) { return 0; }
    }

    private static int num(String s) {
        String d = s == null ? "" : s.replaceAll("\\D", "");
        try { return d.isEmpty() ? 0 : Integer.parseInt(d.length() > 9 ? d.substring(0, 9) : d); }
        catch (Throwable t) { return 0; }
    }

    // ---------------- 下载 ----------------

    /** 取相机图床上的字节（缩略图/预览图用），走 :50001，带会话头。 */
    public byte[] fetchBytes(String url, int timeoutMs) throws Exception {
        if (lab && labClient != null) {
            if (url.startsWith("labthumb:")) {
                String rest = url.substring("labthumb:".length());
                int c1 = rest.indexOf(':');
                int c2 = c1 < 0 ? -1 : rest.indexOf(':', c1 + 1);
                String id = c1 < 0 ? rest : rest.substring(0, c1);
                int type = 0;
                String tk = "";
                if (c2 > c1) {
                    try { type = Integer.parseInt(rest.substring(c1 + 1, c2)); } catch (Throwable ignored) { }
                    tk = rest.substring(c2 + 1);
                } else if (c1 >= 0) {
                    // 兼容 0.5.39 的旧格式 labthumb:<id>:<token>
                    tk = rest.substring(c1 + 1);
                }
                // S9 的 /media/gallery/thumbnail 会稳定回 58 字节业务错误；先走已经验证
                // 可用的 /media/image?ImageSize=2。拿到 JPEG 就直接用，拿不到再回缩略图接口。
                if (type == 1 || type == 2 || type == 6) {
                    try {
                        byte[] d = labClient.imageScaled(id, type);
                        if (d != null && d.length > 3
                                && (d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8) {
                            return d;
                        }
                        log.line("Lab 缩图回退不是 JPEG，改走 thumbnail id=" + id + " type=" + type);
                    } catch (Throwable t) {
                        log.line("Lab 缩图回退失败：" + t.getMessage() + "，改走 thumbnail id=" + id);
                    }
                }
                return labClient.thumbnail(id, tk, "");
            }
            if (url.startsWith("labfull:")) {
                String[] p = url.split(":", 4);
                if (p.length >= 4) {
                    return labClient.image(p[1], Integer.parseInt(p[2]), parseLong(p[3]));
                }
            }
        }
        String path = new URL(url).getPath();
        HttpURLConnection con = null;
        InputStream is = null;
        try {
            con = (HttpURLConnection) new URL("http://" + ip + ":" + FILES_PORT + path).openConnection();
            con.setConnectTimeout(5000);
            con.setReadTimeout(timeoutMs);
            con.setRequestProperty("User-Agent", "LumixHub/0.4");
            if (sessionId != null && !sessionId.isEmpty()) con.setRequestProperty("X-SESSION_ID", sessionId);
            int code = con.getResponseCode();
            if (code != 200 && code != 206) throw new Exception("HTTP " + code);
            is = con.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[32 * 1024];
            int n;
            while ((n = is.read(b)) > 0) {
                bos.write(b, 0, n);
                if (bos.size() > 8 * 1024 * 1024) break;
            }
            return bos.toByteArray();
        } finally {
            try { if (is != null) is.close(); } catch (Throwable ignored) { }
            if (con != null) con.disconnect();
        }
    }

    /** HTTP 快门：先确保 recmode，再发 capture。用于没有 BLE 快门时的兜底。 */
    public boolean capture() {
        try {
            if (!recMode()) return false;
            Reply r = cgi("camcmd", null, "capture", null, 10000);
            return r.ok();
        } catch (Throwable t) { return false; }
    }

    /**
     * 记录"刚刚停过流"。官方/同族协议实测：stopstream 之后 2.5s 内切模式会被 err_busy 拒，
     * 甚至把模式切换锁住一分钟（Sync 线文档明确写了这条）。这里统一在切模式前补等待。
     */
    public void noteStreamStopped() {
        lastStreamStop = System.currentTimeMillis();
    }

    private void waitAfterStreamStop() {
        long since = System.currentTimeMillis() - lastStreamStop;
        if (lastStreamStop > 0 && since >= 0 && since < 2700) {
            long w = 2700 - since;
            log.line("stop-stream 后等 " + w + "ms 再切模式（避免 err_busy 锁一分钟）");
            sleep(w);
        }
    }

    /** recmode 之后再轮询 cammode：相机忙时 200 之后也要几秒才真正切过去。 */
    private boolean pollRec(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            sleep(400);
            String m = labClient.camMode();
            if ("rec".equalsIgnoreCase(m)) return true;
        }
        return false;
    }

    /** Lab 线当前 cammode（rec/play）；非 Lab 返回空串。 */
    public String labCamMode() {
        return (lab && labClient != null) ? labClient.camMode() : "";
    }

    /** Lab 线：相机是否正在拍摄/处理（连拍、包围曝光整组拍完前为 true；非 Lab 恒 false）。 */
    public boolean cameraOperating() {
        synchronized (labSessionLock) {
            return (lab && labClient != null) && labClient.operating();
        }
    }

    /** 最近一次保活读到的 cammode（不额外发请求），供 UI 看门狗判断是否需要拉回拍摄态。 */
    public String labLastMode() {
        return (lab && labClient != null) ? labClient.lastKnownMode() : "";
    }

    /** best-effort：把操作优先权交回机身，避免相机停在"手机优先"时机身按键不动。 */
    public void ensureBodyPriority() {
        if (lab && labClient != null) {
            boolean ok = labClient.bodyPriority();
            if (!ok) {
                // 相机刚 stop-stream / 正在切模式时会回 403 err_reject，隔一下再补一次。
                sleep(600);
                ok = labClient.bodyPriority();
            }
            log.line("operatepriority→机身优先 " + (ok ? "ok" : "被拒/不支持"));
        }
    }

    /**
     * 取景启动专用：stop-stream 之后等够 2.7s，强制补一次 recmode，并轮询 cammode 直到真的回到 rec。
     * 返回最后一次读到的 cammode（"rec" = 成功）。
     */
    public String forceRecAfterStop(long timeoutMs) {
        if (!(lab && labClient != null)) return recMode() ? "rec" : "";
        waitAfterStreamStop();
        String before = labClient.camMode();
        log.line("停流后 cammode=" + before + "，强制发 recmode");
        labClient.camCmd("recmode");
        long deadline = System.currentTimeMillis() + Math.max(2000, timeoutMs);
        String m = before;
        while (System.currentTimeMillis() < deadline) {
            sleep(400);
            m = labClient.camMode();
            if ("rec".equalsIgnoreCase(m)) {
                log.line("相机已回到拍摄态 rec（" + timeoutMs + "ms 内）");
                return "rec";
            }
        }
        log.line("强制 recmode 后仍是 cammode=" + m);
        return m;
    }

    /** 自动传输收尾用：少量重试切回拍摄态，不长时间阻塞。 */
    public boolean returnToRec() {
        synchronized (labSessionLock) {
            return returnToRecLocked();
        }
    }

    private boolean returnToRecLocked() {
        if (lab && labClient != null) {
            waitAfterStreamStop();
            String initial = labClient.camMode();
            if ("rec".equalsIgnoreCase(initial)) {
                labClient.bodyPriority();
                log.line("cammode 回读=rec，无需切模式");
                return true;
            }
            // 同 leaveGalleryToShootingLocked：退出只能「交还机身」，不能「手机接管」，
            // 否则相机屏显「正在受到远程控制」，机身快门失效。
            // ★ 真机实测（S9，20-05 自动传输下载完 31 张后）：只发 recmode 会回 ok 但相机仍停在 play
            //   （自动回放 / 菜单残留）。先发与 captureStillLocked 相同的解锁三连，再 recmode。
            try {
                // 只发 capture_cancel（S9 上 menu_exit / autoreviewunlock 都是 400 err_param，少两笔无效请求）
                labClient.camCmd("capture_cancel");
                sleep(120);
            } catch (Throwable ignored) { }
            log.line("恢复拍摄态：当前 cammode=" + initial + "，交还机身并 stop-stream");
            labClient.bodyPriority();
            labClient.stopStreamQuiet();
            sleep(400);
            for (int i = 0; i < 3; i++) {
                boolean sent = labClient.camCmd("recmode");
                // ★ pollRec 原来给 6000ms —— 每 400ms 打一次 get-state，等于 15 次往返。
                //   相机在「远程控制残留」下会一直报假 play，这 6 秒必然跑满，再乘 3 轮
                //   就是 18 秒：日志里 get-state 每 0.5 秒一条就是这么来的。
                //   而这段时间正在占着相机唯一的那条 HTTP 通道，大图下载直接掉到几百 KB/s。
                if (sent && pollRec(1600)) {
                    labClient.bodyPriority();
                    log.line("returnToRec 成功并回读 rec，已交还机身优先");
                    return true;
                }
                if (sent) {
                    // recmode 已经回来了 ok，相机却仍报 play —— 这是假 play。
                    // 再问下去没有任何收益，只会继续抢带宽，按「已交还」收手。
                    labClient.bodyPriority();
                    log.line("returnToRec：recmode 返回 ok，但相机仍报 cammode="
                            + labClient.camMode() + "（远程控制残留的假 play）→ 按已交还处理，不再轮询");
                    return true;
                }
                log.line("returnToRec 第 " + (i + 1) + " 轮未发出 recmode，cammode=" + labClient.camMode());
                sleep(600);
            }
            String actual = labClient.camMode();
            labClient.bodyPriority();
            log.line("returnToRec 失败，实际 cammode=" + actual);
            return false;
        }
        // ★★★ 老机型（LUMIX Sync / Image App 线）这里原来直接 `return true` —— 一行不执行。
        //    后果是真机实证的「老机型卡在远程控制」：
        //      · listAll() 为了 Browse CDS 会先发 playmode，相机切进回放态；
        //      · 传完/失败后调用 returnToRec()，却什么也没发；
        //      · 相机就一直停在回放/远程控制画面，机身取景和快门全废，
        //        而 App 里还显示「后台传输已开启 · 等待新照片」。
        //    Lab 线用 /remote/camcmd recmode，老机型必须用 cam.cgi?mode=camcmd&value=recmode。
        return oldLineBackToRec("returnToRec");
    }

    /**
     * 老机型专用：回读 cammode，不在 rec 就发一次 recmode 并回读确认。
     *
     * <p>老机型的 recmode 没有 Lab 那套 operatepriority 讲究，一条 camcmd 就够；
     * 但 must 回读，因为相机忙时会先回 ok 再慢慢切。</p>
     */
    private boolean oldLineBackToRec(String why) {
        // stopstream / stop-stream 之后相机 2.7s 内会拒掉模式切换（err_busy），统一在这里等够。
        waitAfterStreamStop();
        String before = stateMode();
        if ("rec".equalsIgnoreCase(before)) {
            log.line(why + "：cammode 已是 rec，机身保持拍摄态");
            return true;
        }
        log.line(why + "：cammode=" + (before.isEmpty() ? "(读不到)" : before)
                + " → 发 recmode 交还机身（老机型线）");
        boolean ok = recMode();
        String after = stateMode();
        log.line(why + "：recmode " + (ok ? "ok" : "失败") + "，回读 cammode="
                + (after.isEmpty() ? "(读不到)" : after));
        return ok;
    }

    /**
     * 手动相册/取景退出：把相机从回放态拉回拍摄态。
     *
     * <p>实测结论（S9，0.5.26）：退出相册后相机屏显「正在受到远程控制」，机身既不能取景
     * 也不能拍 —— 元凶是 operatepriority 用反了。0x01 是「手机接管」，只能出现在需要
     * App 控制机身的时候；退出流程里再调它，就等于把相机锁死在远程控制态。
     * 正确顺序：交还机身 0x00 → stop-stream → recmode → 回读确认 rec。</p>
     *
     * <p>回读不到 rec 会重试 3 轮，避免把相机留在无人可控的状态。</p>
     */
    public boolean leaveGalleryToShooting() {
        synchronized (labSessionLock) {
            if (lab && labClient != null) return leaveGalleryToShootingLocked();
        }
        return recMode();
    }

    /**
     * 退出实时取景：取景是真的开过流的，必须先 stop-stream 再切回拍摄态。
     * 相册浏览不需要，别混用（否则多一次必然 403 的请求 + 2.7 秒空等）。
     */
    public boolean leaveLiveToShooting() {
        synchronized (labSessionLock) {
            if (!(lab && labClient != null)) return recMode();
            labClient.stopStreamQuiet();
            return leaveGalleryToShootingLocked();
        }
    }

    /**
     * 轻量模式自愈：仅当相机不在拍摄态时，才走一遍官方恢复时序。
     * 用在后台自动传输检查前 —— 相机被留在回放态时，AUTO_TRANSFER_OBJ 永远不会来。
     *
     * @return true 表示当前已在拍摄态（或已成功切回）；false 表示仍旧失败。
     */
    public boolean ensureShootingMode() {
        synchronized (labSessionLock) {
            if (!lab || labClient == null) {
                // ★ 老机型原来这里也是 `return true` —— 于是「相册退出恢复拍摄态」这条流程
                //   对老机型完全空转，状态栏却报「已恢复拍摄态」。改成真的回读 + 切回。
                return oldLineBackToRec("ensureShootingMode");
            }
            String m = labClient.camMode();
            if ("rec".equalsIgnoreCase(m)) return true;
            // ★ 状态读不出来（空 / "?"）说明相机此刻根本不响应：这时硬发 recmode 只会
            //   把一串 err_critical 越刷越死（S9 实测）。直接放弃本轮，等下次再试。
            if (m == null || m.trim().isEmpty() || "?".equals(m.trim())) {
                log.line("ensureShootingMode：cammode 读不到（" + m + "），相机无响应，本轮不刷模式");
                return false;
            }
            log.line("ensureShootingMode：当前 cammode=" + m + "，开始恢复拍摄态");
            return leaveGalleryToShootingLocked();
        }
    }

    /**
     * 取原图前确保相机处于回放态（play）。
     *
     * <p>实测结论（S9，0.5.26 现场）：/media/image 取原图在 <b>rec 模式</b>下会返回
     * HTTP 200 + 58 字节 {@code {"Header":{"ResponseCode":400,"Messages":"err_critical"}}}，
     * 相机内部空转约 5 秒才放弃；同一张照片在 play 模式下 122ms 就返回流（len=-1）。
     * 日志里 175 次 err_critical 全部落在 rec 模式期间，而 13:10/13:12 两批成功
     * 下载时 cammode 都是 play。</p>
     *
     * <p>代价是切到 play 的这十几秒机身不能拍摄，所以只在确实有照片要传时才调用，
     * 传完由 {@link #returnToRec()} 交还 —— 没有新照片时相机始终留在 rec，
     * 取景、机身快门、连拍都不受影响。</p>
     *
     * @return true 表示当前已在回放态（或已成功切过去）。
     */
    public boolean ensurePlayMode() {
        synchronized (labSessionLock) {
            if (!lab || labClient == null) return true;
            waitAfterStreamStop();
            String m = labClient.camMode();
            // ★★ 绝不能因为 cammode 报 play 就直接返回 true。
            //    真机实测（S9，12-02 13:27）：相机在「远程控制残留」状态下 get-state 照样报
            //    cammode=play，但 /media/image 一律回 58 字节
            //    {"ResponseCode":400,"Messages":"err_critical"}。之前的版本信了这个假 play，
            //    跳过 playmode，于是取图永远失败、还以为是别的原因。
            //    playmode 本身是幂等的：相机已经在回放态时直接回 ok，代价只有一次 400ms 轮询。
            log.line("准备取图：cammode=" + m + " → 下发 playmode 确认（不信任 get-state 的 play）");
            // 最多两轮：第一轮没切成先把操作权交还机身、等相机缓一下再补一次。
            // 刚拍完 / 底座还在写卡时连发 3 轮 playmode 最容易把 err_busy 打成 err_critical。
            for (int i = 0; i < 2; i++) {
                if (labClient.camCmd("playmode") && pollPlay(2500)) {
                    log.line("已确认回放态 play（取原图必需）· 第 " + (i + 1) + " 轮");
                    return true;
                }
                log.line("第 " + (i + 1) + " 轮 playmode 未生效，cammode=" + labClient.camMode()
                        + "，lastError=" + labClient.lastError);
                if (i == 0) {
                    labClient.bodyPriority();
                    sleep(900);
                }
            }
            return false;
        }
    }

    /** playmode 之后再轮询 cammode：相机忙时 200 之后也要几秒才真正切过去。 */
    private boolean pollPlay(long timeoutMs) {
        // 先立刻查一次：相机本来就在回放态时不用白等 400ms（批量传输每次都要走这里）。
        if ("play".equalsIgnoreCase(labClient.camMode())) return true;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            sleep(400);
            if ("play".equalsIgnoreCase(labClient.camMode())) return true;
        }
        return false;
    }

    /** 已持锁版本，供 ensureShootingMode 复用。 */
    private boolean leaveGalleryToShootingLocked() {        // ★ 三个真机踩到的点：
        //   1) 0x01 是「手机接管」，退出时调它会把相机锁进「正在受到远程控制」——绝不能调；
        //   2) 相册浏览根本没开过流，stop-stream 只会回 403 err_critical，白白拖慢退出；
        //   3) 相机在回放态会回 403 err_reject(Result=12) 拒绝 recmode，
        //      硬轮 3 轮 18 秒只会拖到 Wi-Fi 掉线，不如快速失败交给用户手动按播放键。
        boolean body = labClient.bodyPriority();
        noteStreamStopped();
        waitAfterStreamStop();
        boolean rec = false;
        for (int i = 0; i < 2 && !rec; i++) {
            if (labClient.camCmd("recmode")) rec = pollRec(3000);
            if (!rec) {
                log.line("第 " + (i + 1) + " 轮 recmode 未生效，cammode=" + labClient.camMode());
                sleep(500);
            }
        }
        if (rec) labClient.bodyPriority();   // 少数固件 recmode 后会重置优先级，补一次交还
        log.line("退出手动相册：交还机身=" + body + "，recmode=" + rec + "（已回读）");
        return rec;
    }
    /** 退出会话/切模式前的轻量恢复：尽量把相机从回放态切回拍摄态，最多约 10s。 */
    public boolean releaseToRec() {
        synchronized (labSessionLock) {
            return releaseToRecLocked();
        }
    }

    private boolean releaseToRecLocked() {
        // 断开也走同一套 recmode → playmode → recmode 与最终状态校验。
        return returnToRecLocked();
    }

    /** 手动从图库/播放态切回拍摄态；返回是否成功。 */
    public boolean switchToRec() {
        synchronized (labSessionLock) {
            return switchToRecLocked();
        }
    }

    private boolean switchToRecLocked() {
        if (lab && labClient != null) return returnToRecLocked();
        return recMode();
    }
    /**
     * 快门「预准备」：把相机从图库/播放态解锁、回到 rec 态，但**不拍照**。
     *
     * <p>为什么需要：Lab 线的 {@link #captureStill()} 里带着一串前置动作
     * （capture_cancel / menu_exit / autoreviewunlock / switchToRec），实测要 500~800ms。
     * 如果按下快门时才做，闪光灯早就闪完了 —— 拍到的其实是闪光之后的画面。
     * 所以灯控页在空闲时先调一次，真正按快门时只发一条 capture，闪光时序才对得上。</p>
     */
    public void prepareShot() {
        synchronized (labSessionLock) {
            if (!lab || labClient == null) return;
            try {
                labClient.camCmd("capture_cancel");
                labClient.camCmd("menu_exit");
                labClient.camCmd("autoreviewunlock");
                switchToRec();
                log.line("快门预准备完成（已解锁并回到拍摄态）");
            } catch (Throwable t) {
                log.line("快门预准备异常：" + t.getMessage());
            }
        }
    }

    /**
     * 灯控页用的快门（Lab 线）：**真·WiFi 遥控拍照**。
     *
     * <p>★ 0.5.26 之前这里只发了一条 {@code capture} —— 相机每次都回
     * {@code Result:0}（"我收到了"），但**完全不动**。原因不是命令名错，是
     * <b>operatepriority</b>：相机当时处在 `0x00`「机身优先」，远程快门等于没有权限，
     * 命令被当成"知道了"直接丢掉。整个工程里 {@code phonePriority()} 从来没人调用过，
     * 所以相机永远停在机身优先 —— 用户看到的就是「灯闪了、相机不拍」。</p>
     *
     * <p>正确时序（对应 LUMIX Lab 遥控拍摄）：</p>
     * <ol>
     *   <li>{@code operatepriority=0x01} 手机接管 —— 这一步不做，后面全是空转；</li>
     *   <li>确认 {@code cammode=rec}（play 态下拍摄命令同样无效）；</li>
     *   <li>{@code capture_cancel} 解锁可能卡住的菜单 / 自动回放；</li>
     *   <li>{@code capture} 真正按下快门；</li>
     *   <li>320ms 后 {@code capture_cancel} 释放快门状态（官方时序）；</li>
     *   <li>约 1s 后 {@code operatepriority=0x00} 交还机身，否则相机屏显
     *       「正在受到远程控制」，机身自己的快门按钮会失效。</li>
     * </ol>
     *
     * @return true 表示相机接受了拍摄命令（且回读到了证据）
     */
    public boolean labShoot() {
        synchronized (labSessionLock) {
            if (!lab || labClient == null) return capture();
            boolean ok = false;
            try {
                // ① 手机接管：不接管的话 capture 会被静默丢弃
                boolean pri = labClient.phonePriority();
                log.line("WiFi 快门：接管相机=" + (pri ? "ok" : "被拒"));

                // ② 必须是拍摄态。play 态下 capture 一样只回 ok 不动作。
                String mode = labClient.camMode();
                if (!"rec".equalsIgnoreCase(mode)) {
                    log.line("WiFi 快门：当前 cammode=" + mode + "，先发 recmode");
                    labClient.camCmd("recmode");
                    pollRec(2000);
                    log.line("WiFi 快门：recmode 后 cammode=" + labClient.camMode());
                }

                // ③ 解锁菜单 / 自动回放残留
                labClient.camCmd("capture_cancel");
                sleep(120);

                // ④ 真正按快门
                ok = labClient.camCmd("capture");
                log.line("WiFi 快门：capture " + (ok ? "已接受" : "被拒"));

                if (ok) {
                    // ⑤ 官方时序：等曝光完成再释放快门状态
                    sleep(320);
                    labClient.camCmd("capture_cancel");
                    // 取证：相机真拍的话，待传队列至少会出现新文件。
                    // 只回 Result:0 但队列不涨，就是"命令被收下、相机没动"。
                    sleep(700);
                    int cnt = labClient.transferCount();
                    log.line("WiFi 快门取证：待传队列=" + cnt + "，cammode=" + labClient.camMode());
                }
            } catch (Throwable t) {
                log.line("WiFi 快门异常：" + t.getMessage());
            } finally {
                // ⑥ 无论成败都交还机身，否则相机被锁在「正在受到远程控制」
                try {
                    labClient.bodyPriority();
                    log.line("WiFi 快门：已交还机身优先");
                } catch (Throwable ignored) { }
            }
            return ok;
        }
    }

    /**
     * 灯控页用的快门。
     *
     * <p>Lab 线（S9 等）走 {@link #labShoot()}：必须带 operatepriority 接管，
     * 否则相机收了命令也不拍。老机型仍走原来的 CGI 通道。</p>
     */
    public boolean shutterNow() {
        synchronized (labSessionLock) {
            if (!lab || labClient == null) return capture();
            return labShoot();
        }
    }

    public boolean captureStill() {
        synchronized (labSessionLock) {
            return captureStillLocked();
        }
    }

    private boolean captureStillLocked() {
        if (lab && labClient != null) {
            capturing = true;
            try {
                // 图库/自动传输可能刚结束，先把相机从播放态解锁；这些失败不阻断
                labClient.camCmd("capture_cancel");
                labClient.camCmd("menu_exit");
                labClient.camCmd("autoreviewunlock");
                sleep(300);
                boolean rec = switchToRec();
                if (rec) {
                    sleep(500);
                    log.line("拍照前 cammode=" + labClient.camMode());
                }
                if (!rec) {
                    log.line("相机没有离开图库态，直接走 BLE 快门");
                    CamBle b = CamBle.get();
                    if (b != null && b.ready()) { b.shoot(true); return true; }
                    return false;
                }
                if (labClient.camCmd("capture")) {
                    // 官方 Lab 时序：capture 成功 280ms 后发 capture_cancel 释放快门状态
                    sleep(280);
                    labClient.camCmd("capture_cancel");
                    log.line("Lab capture ok；已发 capture_cancel");
                    return true;
                }
                sleep(700);
                if (labClient.camCmd("capture")) {
                    sleep(280);
                    labClient.camCmd("capture_cancel");
                    log.line("Lab capture 重试 ok；已发 capture_cancel");
                    return true;
                }
                CamBle ble = CamBle.get();
                if (ble != null && ble.ready()) {
                    ble.shoot(true);
                    log.line("Lab capture 失败，已回退 BLE 快门");
                    return true;
                }
                return false;
            } finally {
                capturing = false;
            }
        }
        return capture();
    }

    /** 静默保活：相机空闲一段时间会收 Wi-Fi，页面上每 2~3 秒补一条 getstate。 */
    /** 返回 false 表示这一轮探测失败；由页面决定是否提示/重连，不直接判死。 */
    public boolean keepAlive() {
        if (capturing || transferInProgress) return true;
        synchronized (labSessionLock) {
            if (capturing || transferInProgress) return true;
            if (lab && labClient != null) {
                // 只探测，不重新认证。认证由 ensureAccess 独占，杜绝保活认证风暴。
                return labClient.state(null);
            }
        }
        synchronized (lock) {
            try {
                Reply r = cgiOnce("mode=getstate", 4000);
                return r != null && r.ok();
            } catch (Throwable ignored) { return false; }
        }
    }
    /**
     * 已下载到 Pictures/LumixHub 的本地文件；没有就返回 null。
     * 相机断开时「合成所选」靠它复用旧文件，不再因为连不上相机而把整批判失败。
     */
    public static File localFileFor(CamFile f, boolean raw) {
        if (f == null) return null;
        File dir = defaultDir();
        if (raw && f.rawUrl != null) {
            String base = stripExt(f.name);
            String ext = extOf(f.rawUrl).toUpperCase();
            java.util.List<String> cand = new java.util.ArrayList<>();
            if (!ext.isEmpty() && !ext.equals(".JPG") && !ext.equals(".JPEG")) {
                cand.add(base + ext);
            }
            cand.add(base + ".RW2");
            cand.add(base + ".RAW");
            cand.add(base + ".DNG");
            String ln = f.name == null ? "" : f.name.toLowerCase(java.util.Locale.US);
            if (ln.endsWith(".rw2") || ln.endsWith(".raw") || ln.endsWith(".dng")) {
                cand.add(f.name);
            }
            for (String n : cand) {
                if (n == null || n.isEmpty()) continue;
                File x = new File(dir, n);
                if (x.isFile() && x.length() > 1024) return x;
            }
        }
        String[] cand = new String[]{f.name, stripExt(f.name) + ".JPG", stripExt(f.name) + ".JPEG"};
        for (String n : cand) {
            if (n == null || n.isEmpty()) continue;
            File x = new File(dir, n);
            if (x.isFile() && x.length() > 1024) return x;
        }
        return null;
    }

    public File download(CamFile f, boolean raw, File dir, Progress p) throws Exception {
        String url = raw ? f.rawUrl : f.originalUrl;
        if (url == null) throw new Exception("没有可下载的 " + (raw ? "RAW" : "原图"));
        if (lab && labClient != null && url.startsWith("labfull:")) {
            String[] pp = url.split(":", 4);
            if (pp.length < 4) throw new Exception("Lab 下载地址无效");
            String imgId = pp[1];
            int reqType = Integer.parseInt(pp[2]);
            long expected = parseLong(pp[3]);
            // Lab 的 RAW 原图必须落成 .RW2：之前统一用 f.name（通常是 .JPG），
            // 结果 20MB 的 RW2 被当成 JPEG 交给 BitmapFactory，RAW 预览直接黑屏。
            String labName = f.name;
            if (raw && !labName.toUpperCase(java.util.Locale.US).endsWith(".RW2")) {
                labName = stripExt(labName) + ".RW2";
            }
            File dest = new File(dir, labName);
            File part = new File(dir, labName + ".part");
            if (dest.exists() && (expected <= 0 || dest.length() == expected)) {
                if (p != null) p.on(dest.length(), dest.length());
                log.line("已存在，跳过：" + labName);
                return dest;
            }
            Exception lastErr = null;
            transferInProgress = true;
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    long got = labClient.downloadToFile(imgId, reqType, expected, part, p);
                    if (expected > 0 && got != expected) {
                        if (got > expected) {
                            try { part.delete(); } catch (Throwable ignored) { }
                        }
                        throw new Exception("长度不符：" + got + "/" + expected);
                    }
                    if (dest.exists()) dest.delete();
                    if (!part.renameTo(dest)) throw new Exception("重命名失败");
                    if (scanCtx != null) {
                        MediaScannerConnection.scanFile(scanCtx, new String[]{dest.getAbsolutePath()}, null, null);
                    }
                    transferInProgress = false;
                    if (p != null) p.on(dest.length(), dest.length());
                    log.line("Lab 下载完成：" + dest.getName() + " " + dest.length() + "B");
                    return dest;
                } catch (Exception e) {
                    String em = e.getMessage() == null ? "" : e.getMessage();
                    lastErr = e;
                    log.line("Lab 下载重试 " + (attempt + 1) + "/3：" + em
                            + "（已收 " + (part.exists() ? part.length() : 0) + "B）");
                    // 相机整体拒绝（err_critical / err_busy）时不要连着重试同一张：
                    // 越打越死；先交还机身优先，把错误交给上层按退避节奏重试。
                    if (em.contains("err_critical") || em.contains("err_busy")) {
                        try { labClient.bodyPriority(); } catch (Throwable ignored) { }
                        break;
                    }
                    if (attempt < 2) sleep(1200);
                }
            }
            transferInProgress = false;
            throw new Exception("Lab 下载失败：" + (lastErr == null ? "?" : lastErr.getMessage()));
        }
        String rawExt = extOf(url).toUpperCase();
        if (rawExt.isEmpty() || rawExt.indexOf(':') >= 0) rawExt = ".RW2";
        final String name = raw ? (stripExt(f.name) + rawExt) : f.name;
        if (name == null || name.isEmpty()) throw new Exception("文件名为空");
        File dest = new File(dir, name);
        File part = new File(dir, name + ".part");
        long total = raw ? -1 : f.size;
        // ★ 先看本地是否已经下过，再决定要不要切 playmode。
        //   之前 playMode() 在前：相机一旦断线，即使文件早已在本地，也会直接抛
        //   “相机没有进入 playmode”，于是「合成所选」把已下载的 5 张全判失败，
        //   最后只报“能用的照片不足 2 张”。
        if (dest.exists() && dest.length() > 0 && (total <= 0 || dest.length() == total)) {
            log.line("已存在，跳过：" + name);
            if (p != null) p.on(dest.length(), dest.length());
            return dest;
        }
        if (!playMode()) throw new Exception("相机没有进入 playmode");

        Exception last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                long t = downloadOnce(url, part, total, p);
                if (t > 0) total = t;
                if (total > 0 && part.length() != total) {
                    throw new Exception("长度不符：收到 " + part.length() + " / 应为 " + total);
                }
                if (dest.exists()) dest.delete();
                if (!part.renameTo(dest)) throw new Exception("重命名失败 " + part);
                if (scanCtx != null) {
                    MediaScannerConnection.scanFile(scanCtx, new String[]{dest.getAbsolutePath()}, null, null);
                }
                if (p != null) p.on(dest.length(), total > 0 ? total : dest.length());
                log.line("下载完成：" + dest.getAbsolutePath() + "  " + dest.length() + " B");
                return dest;
            } catch (Exception e) {
                last = e;
                long have = part.exists() ? part.length() : 0;
                log.line("下载中断（第 " + (attempt + 1) + "/3 次）：" + e.getMessage()
                        + "；已收 " + have + " B，准备断点续传");
                if (attempt < 2) sleep(1200);
            }
        }
        throw new Exception("下载失败：" + (last == null ? "?" : last.getMessage()));
    }

    /** 单次尝试；失败时保留 .part，下一次用 Range 续传。 */
    private long downloadOnce(String url, File part, long knownTotal, Progress p) throws Exception {
        long t0 = System.currentTimeMillis();
        long have = part.exists() ? part.length() : 0;
        String path = new URL(url).getPath();
        HttpURLConnection con = null;
        InputStream is = null;
        FileOutputStream fos = null;
        try {
            con = (HttpURLConnection) new URL("http://" + ip + ":" + FILES_PORT + path).openConnection();
            con.setConnectTimeout(8000);
            con.setReadTimeout(30000);
            con.setUseCaches(false);
            con.setRequestProperty("Accept-Encoding", "identity");
            con.setRequestProperty("User-Agent", "LumixHub/0.4");
            if (sessionId != null && !sessionId.isEmpty()) con.setRequestProperty("X-SESSION_ID", sessionId);
            if (have > 0) con.setRequestProperty("Range", "bytes=" + have + "-");
            log.line("GET " + url + "  have=" + have);
            int code = con.getResponseCode();
            log.line("HTTP " + code + "  len=" + con.getContentLengthLong());
            if (code == 200 && have > 0) {
                have = 0;
                part.delete();
            } else if (code != 200 && code != 206) {
                throw new Exception("HTTP " + code);
            }
            long len = con.getContentLengthLong();
            long total = knownTotal > 0 ? knownTotal : (len > 0 ? have + len : -1);
            if (len > 0 && knownTotal > 0 && have + len < knownTotal) {
                // 相机给的范围不完整，按实际长度继续
                total = have + len;
            }
            is = con.getInputStream();
            fos = new FileOutputStream(part, have > 0);
            byte[] buf = new byte[256 * 1024];
            long done = have;
            int n;
            long last = 0;
            while ((n = is.read(buf)) > 0) {
                fos.write(buf, 0, n);
                done += n;
                if (p != null && System.currentTimeMillis() - last > 120) {
                    last = System.currentTimeMillis();
                    p.on(done, total);
                }
            }
            fos.flush();
            fos.close();
            fos = null;
            long ms = Math.max(1, System.currentTimeMillis() - t0);
            log.line(String.format(java.util.Locale.US,
                    "下载速度 %.1f MB/s（%.1f MB / %.1f s）",
                    (done - have) / 1048576.0 * 1000.0 / ms,
                    (done - have) / 1048576.0, ms / 1000.0));
            return total > 0 ? total : done;
        } finally {
            try { if (is != null) is.close(); } catch (Throwable ignored) { }
            try { if (fos != null) fos.close(); } catch (Throwable ignored) { }
            if (con != null) con.disconnect();
        }
    }

    public static File defaultDir() {
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES), "LumixHub");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    // ---------------- 小工具 ----------------

    private static String stripExt(String s) {
        int i = s == null ? -1 : s.lastIndexOf('.');
        return i > 0 ? s.substring(0, i) : (s == null ? "" : s);
    }

    private static String extOf(String url) {
        String base = CamFile.baseName(url);
        int i = base.lastIndexOf('.');
        return i >= 0 ? base.substring(i) : "";
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = is.read(b)) > 0) {
            bos.write(b, 0, n);
            if (bos.size() > 4 * 1024 * 1024) break;
        }
        is.close();
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String tag(String xml, String name) {
        Matcher m = Pattern.compile("(?s)<" + name + ">(.*?)</" + name + ">").matcher(xml == null ? "" : xml);
        return m.find() ? m.group(1).trim() : "";
    }

    private static String first(String s, String regex) {
        Matcher m = Pattern.compile(regex).matcher(s == null ? "" : s);
        return m.find() ? m.group(1) : null;
    }

    private static String brief(String s) {
        if (s == null) return "";
        s = s.replace("\n", " ").trim();
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    /** 端口是否可连（诊断用；不依赖 ICMP，模拟器/部分机型也能用）。 */
    public static boolean portOpen(int port) {
        java.net.Socket s = new java.net.Socket();
        try {
            s.connect(new java.net.InetSocketAddress(DEFAULT_IP, port), 2000);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { s.close(); } catch (Throwable ignored) { }
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
