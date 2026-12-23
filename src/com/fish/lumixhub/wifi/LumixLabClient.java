package com.fish.lumixhub.wifi;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * S9 / LUMIX Lab 线：https://<gateway>/auth + /remote/* + /media/gallery/*。
 * 参考 Pixelshop 的开源实现（LumixControlService / LumixImportPrototype）：
 *   - /auth  {AppInfo,FriendlyName,Uuid} → Data.AuthToken
 *   - 后续 Authorization 头字面值是 'Bearer <token>'（含单引号）
 *   - current-sd 按机身实际介质选择 SD1/SD2/SSD，业务错误不能当成选择成功
 *   - gallery/info 的 Rating 字段必须存在（null），否则业务 403
 */
public final class LumixLabClient {

    private static final String TAG = "LumixLab";
    private static final String APP_INFO = "LUMIX LUT Creators APP 3.1.0";
    /** /auth 的 FriendlyName：Lab 线相机上显示的连接名，与 M3.BRAND 保持一致。 */
    private static final String FRIENDLY = "DarkRoom";

    private final String host;
    private final LumixCam.Log log;
    private final Object ioLock = new Object();
    /** 媒体接口（缩略图 / 缩图 / 原图下载）相机一次只处理一个请求，单独串行，避免彼此把对方卡死。 */
    private final Object mediaLock = new Object();
    /** 图库分页读取的取消标记：页面关闭或开始下载时尽快收手。 */
    private volatile boolean galleryCancelled;
    /** 最近一次 gallery 是否只拿到部分列表（超时 / 中途失败）。 */
    public volatile boolean lastGalleryPartial;
    public String token = "";
    public String preferredSd = "SD1";
    public String lastError = "";
    /** 最近一次 get-state 观察到的 cammode，供后台看门狗无额外开销地判断。 */
    private volatile String lastMode = "";
    /** 本会话是否已成功选过 SD 卡槽；选过就不再重复轮询，省掉每次的 4 次往返。 */
    private volatile boolean sdConfirmed;

    public LumixLabClient(String host, LumixCam.Log log) {
        this.host = host;
        this.log = log;
    }

    // ---------------- TLS / HTTP ----------------

    private static SSLContext trustAll() throws Exception {
        TrustManager[] tm = new TrustManager[]{new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String auth) { }
            @Override public void checkServerTrusted(X509Certificate[] chain, String auth) { }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }};
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, tm, new SecureRandom());
        return sc;
    }

    private HttpsURLConnection open(String path, String body, String tok, String accept) throws Exception {
        return open(path, body, tok, "application/json", accept, 15000);
    }

    private HttpsURLConnection open(String path, String body, String tok,
                                    String contentType, String accept) throws Exception {
        return open(path, body, tok, contentType, accept, 15000);
    }

    private HttpsURLConnection open(String path, String body, String tok,
                                    String contentType, String accept, int timeoutMs) throws Exception {
        URL u = new URL("https://" + host + path);
        HttpsURLConnection c = (HttpsURLConnection) u.openConnection();
        c.setSSLSocketFactory(trustAll().getSocketFactory());
        c.setHostnameVerifier(new HostnameVerifier() {
            @Override public boolean verify(String h, SSLSession s) { return true; }
        });
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", contentType == null ? "application/json" : contentType);
        c.setRequestProperty("Accept", accept == null ? "application/json" : accept);
        // 官方 LUMIX Lab 3.1.0 的 Lh6/a 接口中所有请求均不发送 X-API-Code 请求头
        // （X-API-Code 仅出现在响应体 HeaderBean 的反序列化字段里）。
        if (tok != null && tok.length() > 0) {
            // 回滚到 0.5.39 的写法：这台 S9 的 /remote/* 只认这个格式。
            // 之前改成裸 token 后 /remote/set-setting 直接 401 err_critical，
            // 远程控制页会永久卡住。相册缩略图的问题另行处理，不能再动这个头。
            c.setRequestProperty("Authorization", "'Bearer " + tok + "'");
        }
        byte[] b = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(b.length);
        OutputStream os = c.getOutputStream();
        if (b.length > 0) os.write(b);
        os.close();
        return c;
    }

    private byte[] read(HttpURLConnection c) throws Exception {
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (is != null) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            is.close();
        }
        byte[] data = bos.toByteArray();
        if (code < 200 || code >= 300) {
            String s = new String(data, StandardCharsets.UTF_8);
            lastError = "HTTP " + code + " " + (s.length() > 160 ? s.substring(0, 160) : s);
            if (log != null) log.line("Lab " + c.getURL().getPath() + " → " + lastError);
            throw new Exception(lastError);
        }
        return data;
    }

    private String postJson(String path, String body) throws Exception {
        return postJson(path, body, token, 15000);
    }

    private String postJson(String path, String body, String tok) throws Exception {
        return postJson(path, body, tok, 15000);
    }

    private String postJson(String path, String body, String tok, int timeoutMs) throws Exception {
        synchronized (ioLock) {
            HttpsURLConnection c = open(path, body, tok, "application/json", "application/json", timeoutMs);
            try {
                byte[] d = read(c);
                String s = new String(d, StandardCharsets.UTF_8);
                if (log != null) {
                    if (path.equals("/auth")) {
                        log.line("Lab /auth HTTP " + c.getResponseCode() + " (token)");
                    } else if (path.equals("/remote/get-state")) {
                        JSONObject st = null;
                        try { st = new JSONObject(s).optJSONObject("Data"); } catch (Throwable ignored) { }
                        log.line("Lab get-state HTTP " + c.getResponseCode()
                                + " cammode=" + (st == null ? "?" : st.optString("cammode", "?")));
                    } else {
                        log.line("Lab " + path + " HTTP " + c.getResponseCode() + " " + brief(s));
                    }
                }
                return s;
            } finally {
                c.disconnect();
            }
        }
    }

    private static String findString(Object node, String key) {
        if (node == null) return null;
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            Object direct = o.opt(key);
            if (direct instanceof String) return (String) direct;
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                String r = findString(o.opt(k), key);
                if (r != null && !r.isEmpty()) return r;
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                String r = findString(a.opt(i), key);
                if (r != null && !r.isEmpty()) return r;
            }
        }
        return null;
    }

    private static String brief(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ');
        return s.length() > 180 ? s.substring(0, 180) + "…" : s;
    }

    /** 完整原文（压成一行）：只在要看响应形状的地方用，比 brief 长得多，所以设上限。 */
    private static String full(String s) {
        if (s == null) return "(null)";
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() > 4000 ? t.substring(0, 4000) + "…（原文 " + t.length() + " 字符）" : t;
    }

    /** 传输层与业务层都成功；业务错误经常藏在外层 HTTP 200 内。 */
    private static boolean businessOk(JSONObject root) {
        if (root == null) return false;
        JSONObject header = root.optJSONObject("Header");
        if (header == null || !header.has("ResponseCode")) return true;
        return header.optInt("ResponseCode", -1) == 200;
    }

    /** Result 必须真实存在且为 0；图库 DataList 等异型响应绝不能算 camcmd 成功。 */
    private static boolean zeroResult(JSONObject root) {
        if (!businessOk(root)) return false;
        JSONObject data = root.optJSONObject("Data");
        return data != null && data.has("Result") && data.optInt("Result", -1) == 0;
    }

    private static String businessError(JSONObject root) {
        JSONObject header = root == null ? null : root.optJSONObject("Header");
        int code = header == null ? -1 : header.optInt("ResponseCode", -1);
        String msg = header == null ? "" : header.optString("Messages", "");
        return "code=" + code + (msg.isEmpty() ? "" : " message=" + msg);
    }
    // ---------------- 认证 ----------------

    /** 官方 openSession 的节奏：同一身份认证，失败后 800ms 只重试一次。 */
    public boolean auth(String uuid) {
        token = "";
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                JSONObject req = new JSONObject();
                req.put("AppInfo", APP_INFO);
                req.put("FriendlyName", FRIENDLY);
                req.put("Uuid", uuid);
                String raw = postJson("/auth", req.toString(), "");
                JSONObject root = new JSONObject(raw);
                JSONObject data = root.optJSONObject("Data");
                String value = data == null ? "" : data.optString("AuthToken", "");
                if (businessOk(root) && !value.isEmpty()) {
                    token = value;
                    lastError = "";
                    if (log != null) log.line("Lab 认证成功，token=received（值已脱敏）");
                    return true;
                }
                lastError = "Lab /auth 被拒：" + businessError(root) + " " + brief(raw);
                if (log != null) log.line(lastError);
            } catch (Throwable t) {
                lastError = "Lab /auth 失败：" + t.getMessage();
                if (log != null) log.line(lastError);
            }
            if (attempt == 0) {
                if (log != null) log.line("Lab /auth 同 UUID 重试 1/1（800ms）");
                try { Thread.sleep(800); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        token = "";
        return false;
    }
    /** 最近一次 get-state 读到的 cammode（rec/play），不额外发请求。 */
    public String lastKnownMode() {
        return lastMode == null ? "" : lastMode;
    }

    /** 确认会话/读状态；401/失效时用同一 UUID 重新 /auth 一次。 */
    public String camMode() {
        try {
            String raw = postJson("/remote/get-state", "{}");
            JSONObject root = new JSONObject(raw);
            JSONObject data = root.optJSONObject("Data");
            String m = data == null ? "" : data.optString("cammode", "");
            if (!m.isEmpty()) lastMode = m;
            return m;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 相机是否正在拍摄/处理（/remote/get-state 的 camera_operating）。
     *
     * <p>连拍 / 包围曝光时这个电平在整组拍完前保持 true；普通单张拍完通知到达时通常已回到 false。
     * 自动传输用它直接区分「还在拍整组」与「普通照片可立即取图」，不再靠固定定时器猜。
     * 读失败按 false 处理（宁可照常尝试传输，也不把用户卡住）。</p>
     */
    public boolean operating() {
        try {
            String raw = postJson("/remote/get-state", "{}");
            JSONObject root = new JSONObject(raw);
            JSONObject data = root.optJSONObject("Data");
            if (data == null) return false;
            String m = data.optString("cammode", "");
            if (!m.isEmpty()) lastMode = m;
            Object op = data.opt("camera_operating");
            if (op instanceof Boolean) return (Boolean) op;
            if (op != null) {
                String s = String.valueOf(op).trim();
                return "true".equalsIgnoreCase(s) || "1".equals(s);
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 只检查现有会话；认证是唯一 owner 的职责，保活不得自行 /auth。 */
    public boolean state(String uuid) {
        try {
            String raw = postJson("/remote/get-state", "{}");
            JSONObject root = new JSONObject(raw);
            JSONObject data = root.optJSONObject("Data");
            if (data != null) {
                String m = data.optString("cammode", "");
                if (!m.isEmpty()) lastMode = m;
            }
            if (businessOk(root) && data != null) {
                lastError = "";
                return true;
            }
            lastError = "get-state " + businessError(root);
        } catch (Throwable t) {
            lastError = "get-state 失败：" + t.getMessage();
        }
        return false;
    }
    /** /remote/camcmd，例如 recmode / capture / capture_cancel。 */
    public boolean camCmd(String command) {
        try {
            String raw = postJson("/remote/camcmd", "{\"Command\":\"" + command + "\"}");
            JSONObject root = new JSONObject(raw);
            if (!zeroResult(root)) {
                lastError = "camcmd " + command + " 被拒或响应异型："
                        + businessError(root) + " " + brief(raw);
                if (log != null) log.line(lastError);
                return false;
            }
            if (log != null) log.line("camcmd " + command + " ok（Data.Result=0）");
            return true;
        } catch (Throwable t) {
            lastError = "camcmd " + command + " 失败：" + t.getMessage();
            if (log != null) log.line(lastError);
            return false;
        }
    }

    /**
     * 开始录像（官方 Lab 命令 {@code video_recstart}）。
     *
     * <p>命令名取自官方 Lumix Lab 的 dex：{@code video_recstart} / {@code video_recstop}，
     * 与 {@code recmode} / {@code capture} 同属 {@code /remote/camcmd} 一族。</p>
     */
    public boolean videoRecStart() { return camCmd("video_recstart"); }

    /** 停止录像（官方 Lab 命令 {@code video_recstop}）。 */
    public boolean videoRecStop() { return camCmd("video_recstop"); }

    private boolean operatePriority(String value) {
        try {
            JSONObject req = new JSONObject();
            req.put("Type", "operatepriority");
            req.put("Value", value);
            String raw = postJson("/remote/set-setting", req.toString());
            JSONObject root = new JSONObject(raw);
            boolean ok = zeroResult(root);
            if (log != null) log.line("operatepriority=" + value + " → " + businessError(root)
                    + " result-ok=" + ok);
            return ok;
        } catch (Throwable t) {
            if (log != null) log.line("operatepriority=" + value + " 失败：" + t.getMessage());
            return false;
        }
    }

    /** 0x01：手机优先，仅用于官方 stop-stream → recmode 模式恢复。 */
    public boolean phonePriority() { return operatePriority("0x01"); }

    /** 0x00：恢复完成后交还机身按键和快门。 */
    public boolean bodyPriority() { return operatePriority("0x00"); }
    // ---------------- 实时取景（/remote/* + DTLS 1.2） ----------------

    private static final String[] PRIME_PRE = new String[]{
            "photostyle", "quality", "aspectratio", "drivemode", "selftimer",
            "exposure", "iso", "whitebalance", "recmode2", "lightmetering", "liveviewsize",
            "focusmode", "operatepriority", "recmode1", "sensitivity_db", "videoformat",
            "videoquality", "shtrspeed_angle", "crop_zoom"
    };
    private static final String[] PRIME_POST = new String[]{
            "focusmode", "aspectratio", "drivemode", "iso", "whitebalance",
            "focusmode", "videoquality", "aspectratio"
    };

    /**
     * 相机当前是否真的在给我们推流（start-stream 成功且还没 stop）。
     *
     * <p>用来避免「没开过取景却每次都发 stop-stream」：相机没在推流时，
     * /remote/stop-stream 恒定回 403 err_critical，而我们还会再重试一次 ——
     * 每张照片传完都白等 800ms，还让相机内部空转。</p>
     */
    public volatile boolean streamOn;

    public void stopStreamQuiet() {
        // 没正在推流就别发：相机一定回 403 err_critical，纯浪费往返
        if (!streamOn) {
            if (log != null) log.line("stop-stream 跳过：当前没有在推流");
            return;
        }
        // 相机刚做完相册/取景动作时会回 403 err_critical（不是致命错误，但相机此时仍认为
        // 自己被控制着）。静默重试一次，成功率明显更高，也避免后续 recmode 被连带拒绝。
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                String raw = postJson("/remote/stop-stream", "{}");
                JSONObject root = new JSONObject(raw);
                boolean ok = businessOk(root) || zeroResult(root);
                if (log != null) {
                    log.line("stop-stream → " + businessError(root) + (ok ? "（已停止）" : ""));
                }
                if (ok) {
                    streamOn = false;
                    return;
                }
            } catch (Throwable t) {
                if (log != null) log.line("stop-stream 忽略：" + t.getMessage());
            }
            if (attempt == 0) {
                if (log != null) log.line("stop-stream 未成功，800ms 后重试一次");
                try { Thread.sleep(800); } catch (InterruptedException ignored) { }
            }
        }
        // 两次都失败就认为已经停了，别再挂着这个标记
        streamOn = false;
    }
    public void primePipeline() {
        for (String k : PRIME_PRE) {
            try { postJson("/remote/get-setting", "{\"Type\":\"" + k + "\"}"); }
            catch (Throwable ignored) { }
        }
    }

    public void primePostLvport() {
        for (String k : PRIME_POST) {
            try { postJson("/remote/get-setting", "{\"Type\":\"" + k + "\"}"); }
            catch (Throwable ignored) { }
        }
    }

    public boolean startStream(int udpPort) {
        try {
            String raw = postJson("/remote/start-stream", "{\"UDPPortNumber\":" + udpPort + "}");
            JSONObject root = new JSONObject(raw);
            if (!zeroResult(root)) {
                lastError = "start-stream 被拒或响应异型：" + businessError(root);
                return false;
            }
            streamOn = true;
            return true;
        } catch (Throwable t) {
            lastError = "start-stream 失败：" + t.getMessage();
            return false;
        }
    }
    public int fetchLvPort() throws Exception {
        for (int i = 0; i < 25; i++) {
            try {
                String raw = postJson("/remote/get-lvport", "{}");
                JSONObject root = new JSONObject(raw);
                JSONObject header = root.optJSONObject("Header");
                int code = header == null ? 200 : header.optInt("ResponseCode", 200);
                if (code == 403) {
                    Thread.sleep(100);
                    continue;
                }
                JSONObject data = root.optJSONObject("Data");
                int p = data != null ? data.optInt("LvPort", 0) : root.optInt("LvPort", 0);
                if (p > 0) return p;
            } catch (Throwable t) {
                if (lastError != null && lastError.contains("403")) {
                    Thread.sleep(100);
                    continue;
                }
            }
            Thread.sleep(100);
        }
        throw new Exception("相机取景端口未就绪（get-lvport）");
    }

    /**
     * 触屏对焦（/remote/camctrl，Type=touch）。
     *
     * <p>x / y 是 <b>0..1000 归一化取景坐标</b>（画面宽、高各自归一化到 1000），不是取景帧像素。
     * 老代码按帧像素传（640×432 的帧传 431），相机把 431 当成「全幅 43%」—— 真机表现就是
     * 「点最下面只到屏幕一半」。</p>
     */
    public boolean touchAf(int x, int y, boolean on) {
        try {
            if (x < 0) x = 0; else if (x > 1000) x = 1000;
            if (y < 0) y = 0; else if (y > 1000) y = 1000;
            JSONObject req = new JSONObject();
            req.put("Type", "touch");
            req.put("Value", x + "/" + y);
            req.put("Value2", on ? "on" : "off");
            String raw = postJson("/remote/camctrl", req.toString());
            return zeroResult(new JSONObject(raw));
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------- 相机参数读写（/remote/get-setting · /remote/set-setting） ----------------

    /**
     * 读一个设置类型的原始响应，不做任何结构假设。
     *
     * <p>官方响应是 {@code {header, data:{<type>:[{item,subitem}]}}}，但类型键和字段语义
     * 都没有实机确认过，所以这里只负责把原文带回来，解析交给调用方（LiveParam）容错处理。</p>
     *
     * <p>不改 {@link #primePipeline()} / {@link #primePostLvport()}：那两个是推流链路的一部分，
     * 已经在 0.5.44 基线上验证过，不能动。</p>
     *
     * @return 原始 JSON 字符串；传输层失败返回 null 并写 {@link #lastError}
     */
    public String getSettingRaw(String type) {
        if (type == null || type.isEmpty()) return null;
        try {
            String raw = postJson("/remote/get-setting", "{\"Type\":\"" + type + "\"}");
            // postJson 只留 180 字符摘要；参数面板的形状必须看全文，所以这里补一条完整原文
            if (log != null) log.line("get-setting " + type + " 原文 " + full(raw));
            lastError = "";
            return raw;
        } catch (Throwable t) {
            lastError = "get-setting " + type + " 失败：" + t.getMessage();
            if (log != null) log.line("Lab " + lastError);
            return null;
        }
    }

    /**
     * 写一个设置项。
     *
     * <p>成功判据比 {@link #zeroResult} 宽一档：业务码必须是 200，而 {@code Data.Result}
     * 只有在真的存在时才要求为 0。原因是各机型的 set-setting 响应形状没有实机确认过，
     * 宁可少报一次「被拒」（写完还会重读一次刷新读数），也不要因为响应少个字段就误判失败。</p>
     */
    public boolean setSetting(String type, String value) {
        if (type == null || type.isEmpty() || value == null) return false;
        try {
            JSONObject req = new JSONObject();
            req.put("Type", type);
            req.put("Value", value);
            String raw = postJson("/remote/set-setting", req.toString());
            JSONObject root = new JSONObject(raw);
            JSONObject data = root.optJSONObject("Data");
            boolean ok = businessOk(root)
                    && (data == null || !data.has("Result") || data.optInt("Result", -1) == 0);
            if (log != null) {
                log.line("Lab set-setting " + type + "=" + value + " → " + businessError(root)
                        + " result-ok=" + ok);
            }
            lastError = ok ? "" : "set-setting " + type + " 被拒：" + businessError(root);
            return ok;
        } catch (Throwable t) {
            lastError = "set-setting " + type + " 失败：" + t.getMessage();
            if (log != null) log.line("Lab " + lastError);
            return false;
        }
    }
    // ---------------- 图库 ----------------

    public static final class Item {
        public String id = "";
        public int type;
        public long size;
        public long rawSize;
        public String name = "";
        public String date = "";
        public int orientation;
        /** gallery/info 每张图单独的 AuthToken；缩略图接口必须用它，不能用会话 token。 */
        public String authToken = "";
        public String burstId = "";
    }

    /** 让正在进行的图库分页读取在下一页边界处尽快停止。 */
    public void cancelGallery() {
        galleryCancelled = true;
    }

    public List<Item> gallery(int max) throws Exception {
        List<Item> out = new ArrayList<Item>();
        galleryCancelled = false;
        lastGalleryPartial = false;
        final long startedAt = System.currentTimeMillis();
        final long deadline = 18000L;
        final int reqTimeout = 6000;
        try {
            // 本会话已经成功选过一次卡槽就直接沿用：S9 上每次重新轮询 SD1/SSD/SD2/SD
            // 要多花约 2 秒，相机忙着传图时这几个请求还会全部回 403（真机实测）。
            if (!sdConfirmed) {
                // HTTP 200 里也可能是 err_param；只有 ResponseCode=200 且 Data.Result=0 才算选中。
                boolean slotSelected = false;
                String lastSlot = "";
                long sdStartedAt = System.currentTimeMillis();
                for (String slot : new String[]{preferredSd, "SD1", "SSD", "SD2", "SD"}) {
                    if (galleryCancelled) break;
                    if (slot == null || slot.isEmpty() || slot.equals(lastSlot)) continue;
                    lastSlot = slot;
                    // 相机忙 / 底座刚跑完时 current-sd 会超时：最多试 6 秒，不在候选上耗一分钟。
                    if (System.currentTimeMillis() - sdStartedAt > 6000L) break;
                    try {
                        String cs = postJson("/media/gallery/current-sd",
                                "{\"CurrentSd\":\"" + slot + "\"}", token, 4500);
                        JSONObject slotRoot = new JSONObject(cs);
                        if (zeroResult(slotRoot)) {
                            slotSelected = true;
                            sdConfirmed = true;
                            preferredSd = slot;
                            if (log != null) log.line("current-sd 已选择 " + slot + "（Data.Result=0）");
                            break;
                        }
                        lastError = "current-sd " + slot + " " + businessError(slotRoot);
                        if (log != null) log.line("current-sd " + slot + " 被拒：" + businessError(slotRoot));
                    } catch (Throwable t) {
                        if (log != null) log.line("current-sd " + slot + " 失败：" + t.getMessage());
                    }
                }
                if (!slotSelected && log != null) log.line("current-sd 未显式选中；继续读取并严格校验图库响应");
            }
            int total = 0;
            try {
                String countRaw = postJson("/media/gallery/count", "", token, reqTimeout);
                JSONObject countRoot = new JSONObject(countRaw);
                if (businessOk(countRoot)) total = countAny(countRoot);
                else if (log != null) log.line("gallery/count 业务错误：" + businessError(countRoot));
            } catch (Throwable t) {
                if (log != null) log.line("gallery/count 读取失败：" + t.getMessage());
            }
            final int page = 50;
            int start = total > max ? Math.max(0, total - max) : 0;
            int guard = 0;
            int pageCount = 0;
            int shapeRetries = 0;
            while (out.size() < max && guard++ < 200 && !galleryCancelled) {
                if (System.currentTimeMillis() - startedAt > deadline) {
                    lastGalleryPartial = true;
                    if (log != null) log.line("gallery/info 超过 " + (deadline / 1000)
                            + "s，先返回已读到的 " + out.size() + " 张");
                    break;
                }
                String info = null;
                JSONObject infoRoot = null;
                // 相机刚切 play / 刚退出传输时会短暂回 403 err_critical；
                // 只补一次（每次 6s 超时），避免一页卡 4×15s 让整页无限加载。
                try {
                    for (int attempt = 0; attempt < 2; attempt++) {
                        if (galleryCancelled) break;
                        try {
                            info = postJson("/media/gallery/info",
                                    "{\"StartIndex\":" + start + ",\"Limit\":" + page + ",\"Rating\":null}",
                                    token, reqTimeout);
                            infoRoot = new JSONObject(info);
                            if (businessOk(infoRoot)) break;
                            String err = businessError(infoRoot);
                            if (attempt < 1 && (err.contains("403") || err.contains("401"))) {
                                if (log != null) log.line("gallery/info 暂时 " + err + "，400ms 后重试 1/1");
                                Thread.sleep(400);
                                continue;
                            }
                            throw new Exception("gallery/info " + err);
                        } catch (Exception e) {
                            String em = e.getMessage();
                            if (attempt < 1 && !(em != null && em.startsWith("gallery/info "))) {
                                if (log != null) log.line("gallery/info 请求失败：" + em
                                        + "，400ms 后重试 1/1");
                                Thread.sleep(400);
                                continue;
                            }
                            throw e;
                        }
                    }
                } catch (Exception pageErr) {
                    if (!out.isEmpty() || pageCount > 0) {
                        lastGalleryPartial = true;
                        if (log != null) log.line("gallery/info 第 " + (pageCount + 1)
                                + " 页失败：" + pageErr.getMessage()
                                + "，先返回已读到的 " + out.size() + " 张");
                        break;
                    }
                    throw pageErr;
                }
                if (galleryCancelled) {
                    lastGalleryPartial = true;
                    if (log != null) log.line("gallery 已取消，先返回已读到的 " + out.size() + " 张");
                    break;
                }
                if (infoRoot == null) throw new Exception("gallery/info 无响应");
                pageCount++;
                if (pageCount == 1 && log != null) {
                    log.line("gallery/info HTTP " + brief(info));
                }
                JSONObject infoData = infoRoot.optJSONObject("Data");
                if (infoData == null || !infoData.has("DataList")) {
                    // 真机上观察到 Count 与 DataList 异型响应；不能把缺少列表当成空图库。
                    if (infoData != null && infoData.has("Count") && shapeRetries++ < 2) {
                        total = countAny(infoRoot);
                        if (log != null) log.line("gallery/info 暂时返回计数而非 DataList，400ms 后重取列表");
                        Thread.sleep(400);
                        continue;
                    }
                    throw new Exception("gallery/info 缺少 DataList，拒绝伪装成 0 张");
                }
                int before = out.size();
                collect(infoRoot, out);
                if (out.size() == before) break;
                start += page;
                if (total > 0 && start >= total) break;
                if (total <= 0 && pageCount >= 1) break;
            }
            Collections.sort(out, new Comparator<Item>() {
                @Override public int compare(Item a, Item b) { return b.name.compareTo(a.name); }
            });
            if (out.size() > max) out = new ArrayList<Item>(out.subList(0, max));
            if (log != null) log.line("Lab 图库 " + out.size() + " 张（总数 " + total
                    + "，分页 " + pageCount + " 次" + (lastGalleryPartial ? "，部分" : "") + "）"
                    + (out.isEmpty() ? "" : "，首项 token长度=" + out.get(0).authToken.length()
                    + " burst=" + out.get(0).burstId));
        } catch (Throwable t) {
            lastError = "Lab 图库失败：" + t.getMessage();
            if (log != null) log.line(lastError);
            if (t instanceof Exception) throw (Exception) t;
            throw new Exception(lastError, t);
        }
        return out;
    }

    private static int countAny(JSONObject root) {
        for (java.util.Iterator<String> it = root.keys(); it.hasNext(); ) {
            String k = it.next();
            Object v = root.opt(k);
            if (v instanceof JSONObject) {
                int n = countAny((JSONObject) v);
                if (n > 0) return n;
            } else if (v instanceof JSONArray) {
                int n = countAny((JSONArray) v);
                if (n > 0) return n;
            } else if (("Count".equals(k) || "TotalCount".equals(k)
                    || "ImageCount".equals(k) || "FileCount".equals(k))) {
                try {
                    int n = Integer.parseInt(String.valueOf(v));
                    if (n > 0) return n;
                } catch (Throwable ignored) { }
            }
        }
        return 0;
    }

    private static int countAny(JSONArray a) {
        for (int i = 0; i < a.length(); i++) {
            Object v = a.opt(i);
            if (v instanceof JSONObject) {
                int n = countAny((JSONObject) v);
                if (n > 0) return n;
            } else if (v instanceof JSONArray) {
                int n = countAny((JSONArray) v);
                if (n > 0) return n;
            }
        }
        return 0;
    }

    private static String val(JSONObject o, String... keys) {
        for (String k : keys) {
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String kk = it.next();
                if (kk.equalsIgnoreCase(k)) {
                    Object v = o.opt(kk);
                    if (v instanceof String) return (String) v;
                    if (v instanceof Number) return String.valueOf(v);
                }
            }
        }
        return "";
    }

    private static double num(JSONObject o, String... keys) {
        for (String k : keys) {
            for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
                String kk = it.next();
                if (kk.equalsIgnoreCase(k)) {
                    Object v = o.opt(kk);
                    if (v instanceof Number) return ((Number) v).doubleValue();
                    try { return Double.parseDouble(String.valueOf(v)); } catch (Throwable ignored) { }
                }
            }
        }
        return 0;
    }

    private static void collect(JSONObject o, List<Item> out) {
        // 先检查“当前对象”本身：DataList 的每个条目就是这个对象
        String id = val(o, "ImageId", "ImageID", "Imageid", "Id");
        if (!id.isEmpty()) {
            Item item = new Item();
            item.id = id;
            item.type = (int) num(o, "Type", "ImageType");
            if (item.type <= 0) item.type = 2;
            item.size = (long) num(o, "Size", "FileSize");
            item.rawSize = (long) num(o, "RawSize", "RawFileSize");
            item.name = val(o, "OriginalFileName", "FileName", "Name");
            item.date = val(o, "Date", "DateWithMs");
            item.orientation = (int) num(o, "Orientation");
            item.authToken = val(o, "AuthToken", "Token");
            item.burstId = val(o, "BurstId");
            if (item.name.isEmpty()) {
                String ext = item.type == 4 ? ".MP4" : (item.type == 2 ? ".JPG" : ".RW2");
                item.name = "P" + id + ext;
            }
            out.add(item);
        }
        for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) {
            String k = it.next();
            Object v = o.opt(k);
            if (v instanceof JSONObject) {
                collect((JSONObject) v, out);
            } else if (v instanceof JSONArray) {
                JSONArray a = (JSONArray) v;
                for (int i = 0; i < a.length(); i++) {
                    Object x = a.opt(i);
                    if (x instanceof JSONObject) collect((JSONObject) x, out);
                }
            }
        }
    }

    // ---------------- 媒体 ----------------

    public byte[] thumbnail(String imageId) throws Exception {
        return thumbnail(imageId, "", "");
    }

    public byte[] thumbnail(String imageId, String itemToken, String burstId) throws Exception {
        // 相机这条媒体接口一次只接一个请求。之前缩略图不走 ioLock，
        // CamGallery 两个线程同时打过去，相机会接受 TCP 但迟迟不回，
        // 两个 worker 都被占住，整页缩略图就一直停在“...”。
        synchronized (mediaLock) {
            JSONObject req = new JSONObject();
            req.put("ImageId", imageId);
            req.put("ThumbnailCategory", 1);
            // 官方 RequestThumbnailBean 的 BurstId 为 null 时 JSONObject.put 会直接删掉
            // 这个键；普通单张不是连拍，不能硬塞空串，否则相机可能判成非法连拍请求。
            if (burstId != null && !burstId.isEmpty()) req.put("BurstId", burstId);
            // 官方请求头：Content-Type=application/json，Accept=binary/octet-stream。
            HttpsURLConnection c = open("/media/gallery/thumbnail", req.toString(),
                    itemToken == null || itemToken.isEmpty() ? token : itemToken,
                    "application/json", "binary/octet-stream");
            try {
                byte[] d = read(c);
                if (log != null) {
                    String head = d == null ? "" : new String(d, 0, Math.min(d.length, 256),
                            StandardCharsets.UTF_8).replace('\n', ' ').replace('\r', ' ');
                    log.line("Lab 缩略图 " + imageId + " HTTP " + c.getResponseCode()
                            + " type=" + c.getContentType() + " bytes=" + (d == null ? 0 : d.length)
                            + " head=" + head);
                }
                return d;
            } catch (Exception e) {
                if (log != null) log.line("Lab 缩略图 " + imageId + " 失败：" + e.getMessage());
                throw e;
            } finally {
                c.disconnect();
            }
        }
    }

    public byte[] image(String imageId, int type, long size) throws Exception {
        // 官方 LlcService.f：ImageSize 是枚举值（1=原图，2=缩图），不是字节数；
        // 请求头固定 Content-Type: application/octet-stream, Accept: binary/octet-stream。
        synchronized (mediaLock) {
            JSONObject req = new JSONObject();
            req.put("ImageId", imageId);
            req.put("Type", type);
            req.put("ImageSize", 1);
            HttpsURLConnection c = open("/media/image", req.toString(), token,
                    "application/octet-stream", "binary/octet-stream");
            try {
                return read(c);
            } finally {
                c.disconnect();
            }
        }
    }

    /**
     * 图库缩略图兜底：走已经验证可下载的 /media/image，ImageSize=2 取缩图。
     *
     * <p>S9 的 /media/gallery/thumbnail 在部分固件/会话下会稳定回 HTTP 200 +
     * 58 字节业务错误 JSON，而 /media/image 下载原图是通的。缩略图接口修不好时，
     * 用同一张图的 ImageSize=2 至少能把网格和详情填出来，不能让整页一直空着。</p>
     */
    public byte[] imageScaled(String imageId, int type) throws Exception {
        synchronized (mediaLock) {
            JSONObject req = new JSONObject();
            req.put("ImageId", imageId);
            req.put("Type", type);
            req.put("ImageSize", 2);
            HttpsURLConnection c = open("/media/image", req.toString(), token,
                    "application/octet-stream", "binary/octet-stream");
            try {
                byte[] d = read(c);
                if (log != null) {
                    String head = d == null ? "" : new String(d, 0, Math.min(d.length, 16),
                            StandardCharsets.ISO_8859_1).replace('\n', ' ').replace('\r', ' ');
                    log.line("Lab 缩图 " + imageId + " type=" + type + " bytes="
                            + (d == null ? 0 : d.length) + " head=" + head);
                }
                return d;
            } finally {
                c.disconnect();
            }
        }
    }

    /**
     * 诊断专用：用 ImageSize=2（缩图）打一次同一个 {@code /media/image}。
     *
     * <p>目的只有一个 —— 把「接口不通」和「只有原图那一档被拒」分开：</p>
     * <ul>
     *   <li>缩图能取到 → 接口本身是通的，问题在 ImageSize=1 / 权限那一层；</li>
     *   <li>缩图也被拒 → 跟 ImageSize 无关，是会话或相机状态的问题
     *       （典型就是相机还停在远程控制/取景残留）。</li>
     * </ul>
     *
     * <p>永远不抛异常，只回一句人话给日志。</p>
     */
    private String probeImageSize2(String imageId, int type) {
        HttpsURLConnection c = null;
        try {
            JSONObject req = new JSONObject();
            req.put("ImageId", imageId);
            req.put("Type", type);
            req.put("ImageSize", 2);
            c = open("/media/image", req.toString(), token,
                    "application/octet-stream", "binary/octet-stream");
            int code = c.getResponseCode();
            InputStream is = c.getInputStream();
            byte[] buf = new byte[256];
            int n = is.read(buf);
            if (n <= 0) return "HTTP " + code + " 空响应";
            // JPEG = FF D8，RW2 = II/MM —— 真拿到图就说明缩图这一档是通的
            boolean jpeg = n >= 2 && (buf[0] & 0xFF) == 0xFF && (buf[1] & 0xFF) == 0xD8;
            if (jpeg) return "HTTP " + code + " 缩图可取（JPEG）→ 只有原图被拒";
            String txt = new String(buf, 0, Math.min(n, 200), StandardCharsets.UTF_8);
            return "HTTP " + code + " " + txt.replace('\n', ' ');
        } catch (Throwable t) {
            return "异常：" + t.getMessage();
        } finally {
            if (c != null) { try { c.disconnect(); } catch (Throwable ignored) { } }
        }
    }

    /** 流式 + Range 断点续传下载原图，对齐官方 LlcService.f（ImageSize=1、octet-stream、16MB 窗口）。 */
    public long downloadToFile(String imageId, int type, long expectedSize, java.io.File part, LumixCam.Progress progress) throws Exception {
        synchronized (mediaLock) {
            return downloadToFileLocked(imageId, type, expectedSize, part, progress);
        }
    }

    private long downloadToFileLocked(String imageId, int type, long expectedSize, java.io.File part, LumixCam.Progress progress) throws Exception {
        final long WINDOW = 16777215L; // 官方 LlcService.java: 0x00FFFFFF (~16MB)
        long t0 = System.currentTimeMillis();
        long startHave = part.exists() ? part.length() : 0;
        long have = part.exists() ? part.length() : 0;
        if (expectedSize > 0 && have >= expectedSize) {
            if (progress != null) progress.on(have, expectedSize);
            return have;
        }
        while (true) {
            JSONObject req = new JSONObject();
            req.put("ImageId", imageId);
            req.put("Type", type);
            // 官方 LlcService.f：ImageSize 为 1（原图）或 2（缩图），绝不能传文件字节数。
            req.put("ImageSize", 1);
            String bodyStr = req.toString();

            URL u = new URL("https://" + host + "/media/image");
            HttpsURLConnection c = (HttpsURLConnection) u.openConnection();
            c.setSSLSocketFactory(trustAll().getSocketFactory());
            c.setHostnameVerifier(new HostnameVerifier() {
                @Override public boolean verify(String h, SSLSession s) { return true; }
            });
            c.setConnectTimeout(8000);
            c.setReadTimeout(25000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/octet-stream");
            c.setRequestProperty("Accept", "binary/octet-stream");
            c.setUseCaches(false);
            c.setRequestProperty("Accept-Encoding", "identity");
            if (token != null && token.length() > 0) {
                c.setRequestProperty("Authorization", "'Bearer " + token + "'");
            }
            boolean ranged = have > 0 || (expectedSize > WINDOW);
            if (ranged) {
                long end = expectedSize > 0 ? Math.min(have + WINDOW, expectedSize) - 1 : -1;
                c.setRequestProperty("Range", "bytes=" + have + "-" + (end >= 0 ? end : ""));
            }
            byte[] b = bodyStr.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(b.length);
            OutputStream os = c.getOutputStream();
            os.write(b);
            os.close();

            try {
                int code = c.getResponseCode();
                if (log != null) log.line("/media/image HTTP " + code + " have=" + have
                        + " ranged=" + ranged + " len=" + c.getContentLengthLong()
                        + " 请求=" + bodyStr);
                if (code < 200 || code >= 300) {
                    throw new Exception("HTTP " + code);
                }
                // ★ 这台相机对 Range 请求仍然回 HTTP 200（不是 206），但返回的确实是
                //   从 have 开始的剩余字节：28,829,184B 的 RW2 第一段 16,777,215B，
                //   第二段正好 12,051,969B。之前这里把 200 当成“忽略 Range”，
                //   把 have 清零并截断 .part，导致 20MB 的 RAW 永远下不完。
                //   现在保留已收字节，继续追加，直到 have >= expectedSize。
                InputStream is = c.getInputStream();
                java.io.FileOutputStream fos = new java.io.FileOutputStream(part, have > 0);
                byte[] buf = new byte[256 * 1024];
                int n;
                long chunk = 0;
                java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
                try {
                    while ((n = is.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        if (head.size() < 512) head.write(buf, 0, Math.min(n, 512 - head.size()));
                        have += n;
                        chunk += n;
                        if (progress != null) progress.on(have, expectedSize > 0 ? expectedSize : have);
                    }
                } finally {
                    try { fos.close(); } catch (Throwable ignored) { }
                    try { if (is != null) is.close(); } catch (Throwable ignored) { }
                }
                // ★ 相机把业务错误伪装成 HTTP 200：body 只有几十字节，形如
                //   {"Header":{"ResponseCode":400, "Messages":"err_critical"}}。
                //   9MB 的原图不可能几十字节，也不可能以 '{' 开头（JPG=FF D8，RW2=II/MM）。
                //   必须把这段 JSON 从 .part 删掉：否则它会被当成"已下载 58 字节"，
                //   下一次 Range 就从 58 起，永远续不上，还会无限重试把相机打到彻底不响应。
                if (have > 0 && have <= 512 && (expectedSize <= 0 || expectedSize > have) && looksJsonBody(head)) {
                    part.delete();
                    // 顺带做一次「缩图」探测：ImageSize=2 数据量小、走同一接口。
                    // 缩图能取 → 接口本身是通的，只是原图那一档被相机拒绝；
                    // 缩图也被拒 → 问题不在 ImageSize，而在会话/权限层面。
                    // 不再额外打一次缩图探测：相机已经在拒绝时，多一个请求只会更慢更容易把 err_busy 打成 err_critical。
                    throw new Exception("相机拒绝取图（业务错误）：" + bodyText(head)
                            + "  [ImageId=" + imageId + " Type=" + type + "]");
                }
                if (!ranged || chunk <= 0) break;
                if (expectedSize > 0 && have >= expectedSize) break;
                if (expectedSize <= 0 && chunk < WINDOW) break;
            } finally {
                c.disconnect();
            }
        }
        if (log != null) {
            long ms = Math.max(1, System.currentTimeMillis() - t0);
            log.line(String.format(java.util.Locale.US,
                    "Lab 下载速度 %.1f MB/s（%.1f MB / %.1f s）",
                    (have - startHave) / 1048576.0 * 1000.0 / ms,
                    (have - startHave) / 1048576.0, ms / 1000.0));
        }
        return have;
    }

    /** 响应开头是否是 JSON（相机用它伪装业务错误，HTTP 状态却仍是 200）。 */
    private static boolean looksJsonBody(java.io.ByteArrayOutputStream head) {
        if (head == null || head.size() == 0) return false;
        byte[] b = head.toByteArray();
        for (int i = 0; i < b.length; i++) {
            int ch = b[i] & 255;
            if (ch == 32 || ch == 9 || ch == 10 || ch == 13) continue;
            return ch == '{' || ch == '[';
        }
        return false;
    }

    /** 把几十字节的错误响应体转成可读文本，便于日志定位（控制字符替换为点）。 */
    private static String bodyText(java.io.ByteArrayOutputStream head) {
        if (head == null || head.size() == 0) return "";
        try {
            String s = new String(head.toByteArray(), StandardCharsets.UTF_8).trim();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < s.length() && i < 200; i++) {
                char ch = s.charAt(i);
                sb.append(ch < 32 ? '.' : ch);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    // ---------------- 官方后台自动传输队列（通道①：AUTO_TRANSFER_OBJ） ----------------

    /** 一次 /auto-transfer/get-content-info 拉取结果（供上层按 HasNext 续拉）。 */
    public static final class AutoTransferBatch {
        public final List<Item> items = new ArrayList<Item>();
        public boolean hasNext;
        public boolean ok;
        public int responseCode = -1;
        public String message = "";
    }

    /**
     * 官方拍摄后自动传输接口：POST /auto-transfer/get-content-info（无请求体，只带 Authorization）。
     * 与相机手动发图通道（/media/transfer/count + info + notify）完全独立，不切 playmode，
     * 也不调用 /media/transfer/notify。
     */
    public AutoTransferBatch autoTransferContentInfo() {
        AutoTransferBatch batch = new AutoTransferBatch();
        try {
            String raw = postJson("/auto-transfer/get-content-info", "");
            JSONObject root = new JSONObject(raw);
            JSONObject header = root.optJSONObject("Header");
            if (header != null) {
                batch.responseCode = header.optInt("ResponseCode", -1);
                batch.message = header.optString("Messages", "");
            }
            if (!businessOk(root)) {
                lastError = "auto-transfer/get-content-info " + businessError(root);
                if (log != null) log.line("Lab " + lastError);
                return batch;
            }
            batch.ok = true;
            JSONObject data = root.optJSONObject("Data");
            if (data != null) {
                batch.hasNext = data.optInt("HasNext", 0) == 1;
                collect(data, batch.items);
            }
            if (log != null) {
                // 原样打印整个响应：空队列时相机给的是 "DataList": "[]"（字符串），
                // 有数据时结构未知。取图被拒（err_critical）时，ImageId/Type 的取值
                // 是否正确只能靠这段原始 JSON 判断，别再靠猜。
                String full = raw == null ? "" : raw.replaceAll("\\s+", " ");
                if (full.length() > 1600) full = full.substring(0, 1600) + "…(截断)";
                log.line("Lab auto-transfer/get-content-info 返回 " + batch.items.size()
                        + " 张（HasNext=" + (batch.hasNext ? 1 : 0) + "）原始=" + full);
            }
        } catch (Throwable t) {
            lastError = "auto-transfer/get-content-info 失败：" + t.getMessage();
            if (log != null) log.line(lastError);
        }
        return batch;
    }

    /** 连续拉取 /auto-transfer/get-content-info，直到 HasNext=0 或达到上限。 */
    public List<Item> autoTransferList(int max) {
        List<Item> out = new ArrayList<Item>();
        Set<String> ids = new HashSet<String>();
        int guard = 0;
        while (out.size() < max && guard++ < 20) {
            AutoTransferBatch b = autoTransferContentInfo();
            if (!b.ok) break;
            int before = out.size();
            for (Item it : b.items) {
                if (it == null || it.id == null || it.id.isEmpty()) continue;
                if (!ids.add(it.id)) continue;      // 同一 ImageId 只计一次
                out.add(it);
                if (out.size() >= max) break;
            }
            // ★ 关键：/auto-transfer/get-content-info 不接受任何游标参数，重复请求只会
            //   原样返回同一批照片。相机的 HasNext 恒为 1（表示"还有历史照片可传"，
            //   不是"还有下一页"）。若本轮没带来任何新 ImageId，再请求就是死循环——
            //   实测会把同一张复制成 20 项，下载时刷屏 19 次"已存在，跳过"。
            if (out.size() == before) break;
            if (!b.hasNext) break;
        }
        return out;
    }

    // ---------------- 官方相机端手动发图队列（通道②：IMAGE_TRANSFER_NOTIFICATION） ----------------

    public int transferCount() {
        try {
            String raw = postJson("/media/transfer/count", "");
            return countAny(new JSONObject(raw));
        } catch (Throwable t) {
            return 0;
        }
    }

    public List<Item> transferList(int max) {
        List<Item> out = new ArrayList<Item>();
        try {
            int count = transferCount();
            if (count <= 0) return out;
            int start = 0;
            int page = 50;
            int guard = 0;
            while (start < count && out.size() < max && guard++ < 40) {
                JSONObject req = new JSONObject();
                req.put("StartIndex", start);
                req.put("Limit", Math.min(page, count - start));
                String raw = postJson("/media/transfer/info", req.toString());
                JSONObject root = new JSONObject(raw);
                if (!businessOk(root)) {
                    lastError = "transfer/info " + businessError(root);
                    if (log != null) log.line("Lab " + lastError);
                    break;
                }
                int before = out.size();
                collect(root, out);
                if (out.size() == before) break;
                start += page;
            }
            if (log != null) log.line("Lab 相机手动发图队列 " + out.size() + " 张（相机待传 " + count + "）");
        } catch (Throwable t) {
            lastError = "transfer/info 失败：" + t;
            if (log != null) log.line(lastError);
        }
        return out;
    }

    /** 仅用于通道②（相机端手动发图）；通道①自动传输禁止调用。Value: "ok" / "skip" / "cancel" / "ng" */
    public boolean transferNotify(String imageId, String value) {
        try {
            JSONObject req = new JSONObject();
            req.put("Value", value);
            req.put("ImageId", imageId);
            postJson("/media/transfer/notify", req.toString());
            return true;
        } catch (Throwable t) {
            if (log != null) log.line("transfer/notify " + value + " 失败：" + t.getMessage());
            return false;
        }
    }

    // ---------------- 机身 REAL TIME LUT 传输管理（/lut/*） ----------------

    public static final class LutSlot {
        public int id;
        public String name = "";
        public int type = 3; // 1/2 内置，3 用户槽
        public String photoStyle = "";
        public boolean empty() { return name == null || name.trim().isEmpty(); }
    }

    public interface LutProgress {
        void onChunk(int sentBytes, int totalBytes, int chunk, int totalChunks);
    }

    public List<LutSlot> listLuts() throws Exception {
        String raw = postJson("/lut/info", "{}");
        JSONObject root = new JSONObject(raw);
        JSONObject data = root.optJSONObject("Data");
        JSONArray arr = data == null ? null : data.optJSONArray("DataList");
        List<LutSlot> out = new ArrayList<LutSlot>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                int id = o.optInt("LutId", -1);
                if (id < 0) continue;
                LutSlot sl = new LutSlot();
                sl.id = id;
                sl.name = o.optString("LutName", "");
                sl.type = o.optInt("LutType", 3);
                sl.photoStyle = o.optString("PhotoStyle", "");
                out.add(sl);
            }
        }
        Collections.sort(out, new Comparator<LutSlot>() {
            @Override public int compare(LutSlot a, LutSlot b) { return a.id - b.id; }
        });
        return out;
    }

    public void uploadLut(String filename, byte[] cubeBytes, int targetLutId, LutProgress cb) throws Exception {
        JSONObject prep = new JSONObject();
        prep.put("FileSize", cubeBytes.length);
        prep.put("LutId", targetLutId);
        prep.put("filename", filename);
        String prepRaw = postJson("/lut/send-prepare", prep.toString());
        JSONObject prepRoot = new JSONObject(prepRaw);
        JSONObject prepData = prepRoot.optJSONObject("Data");
        int res = prepData == null ? -1 : prepData.optInt("Result", -1);
        int bufsize = prepData == null ? 0 : prepData.optInt("bufsize", 0);
        if (res != 0) throw new Exception("相机拒绝写入槽位 " + targetLutId + " (Result=" + res + ")");
        if (bufsize <= 0) bufsize = 65536;
        int total = cubeBytes.length;
        int chunks = (total + bufsize - 1) / bufsize;
        for (int idx = 0; idx < chunks; idx++) {
            int start = idx * bufsize;
            int end = Math.min(total, start + bufsize);
            int len = end - start;
            URL u = new URL("https://" + host + "/lut/send");
            HttpsURLConnection c = (HttpsURLConnection) u.openConnection();
            c.setSSLSocketFactory(trustAll().getSocketFactory());
            c.setHostnameVerifier(new HostnameVerifier() {
                @Override public boolean verify(String h, SSLSession s) { return true; }
            });
            c.setConnectTimeout(12000);
            c.setReadTimeout(15000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Authorization", "'Bearer " + token + "'");
            c.setRequestProperty("Content-Type", "application/octet-stream");
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("transID", String.valueOf(idx));
            c.setFixedLengthStreamingMode(len);
            OutputStream os = c.getOutputStream();
            os.write(cubeBytes, start, len);
            os.close();
            try {
                byte[] rb = read(c);
                JSONObject cr = new JSONObject(new String(rb, StandardCharsets.UTF_8));
                JSONObject cd = cr.optJSONObject("Data");
                int cres = cd == null ? 0 : cd.optInt("Result", 0);
                if (cres != 0) throw new Exception("分块 " + (idx + 1) + "/" + chunks + " Result=" + cres);
            } finally {
                c.disconnect();
            }
            if (cb != null) cb.onChunk(end, total, idx + 1, chunks);
        }
    }

    public void deleteLut(int lutId) throws Exception {
        JSONObject req = new JSONObject();
        req.put("LutId", lutId);
        String raw = postJson("/lut/delete", req.toString());
        JSONObject data = new JSONObject(raw).optJSONObject("Data");
        int res = data == null ? 0 : data.optInt("Result", 0);
        if (res != 0) throw new Exception("相机拒绝删除 (Result=" + res + ")");
    }

    public void renameLut(int lutId, String newName) throws Exception {
        JSONObject req = new JSONObject();
        req.put("LutId", lutId);
        req.put("filename", newName);
        String raw = postJson("/lut/rename", req.toString());
        JSONObject data = new JSONObject(raw).optJSONObject("Data");
        int res = data == null ? 0 : data.optInt("Result", 0);
        if (res != 0) throw new Exception("相机拒绝重命名 (Result=" + res + ")");
    }

    public byte[] downloadLutFile(int lutId) throws Exception {
        JSONObject req = new JSONObject();
        req.put("LutId", lutId);
        HttpsURLConnection c = open("/lut/file", req.toString(), token, "binary/octet-stream");
        try { return read(c); }
        finally { c.disconnect(); }
    }
}
