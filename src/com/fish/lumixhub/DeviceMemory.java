package com.fish.lumixhub;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;

import org.json.JSONObject;

import java.util.Collections;

/**
 * 无感连接：记住连过的相机（SSID / 热点密码 / 蓝牙名 / 机型 / 线路），
 * 以及可选的系统 Wi-Fi 自动连接（WifiNetworkSuggestion）。
 *
 * <p>存的是「最近一次成功握手的那台相机」。外部只在两个地方读写：</p>
 * <ul>
 *   <li>握手成功（WifiPage.connectCamera / CamBle 就绪）→ {@link #save}</li>
 *   <li>关闭「记住这台设备」/ 点「忘记这台设备」→ {@link #clear}</li>
 * </ul>
 */
public final class DeviceMemory {

    private static final String PREF = "lumix_hub_settings";
    private static final String K_DEVICE = "remembered_device";
    private static final String K_SUG_SSID = "wifi_suggest_ssid";
    private static final String K_SUG_PASS = "wifi_suggest_pass";

    /** addNetworkSuggestions 之外的自定义失败码（负数，不与系统状态码冲突）。 */
    public static final int ERR_NO_WIFI = -100;
    public static final int ERR_NO_DEVICE = -101;
    public static final int ERR_BAD_PASS = -102;
    public static final int ERR_EXCEPTION = -103;

    /** 记住的一台相机。 */
    public static final class Device {
        public String ssid = "";
        public String pass = "";
        public String ble = "";
        public String model = "";
        public boolean lab;
        public long ts;
    }

    private DeviceMemory() { }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 读记住的设备；没有则返回 null。 */
    public static Device get(Context c) {
        if (c == null) return null;
        try {
            String s = sp(c).getString(K_DEVICE, "");
            if (s == null || s.isEmpty()) return null;
            JSONObject o = new JSONObject(s);
            Device d = new Device();
            d.ssid = o.optString("ssid", "");
            d.pass = o.optString("pass", "");
            d.ble = o.optString("ble", "");
            d.model = o.optString("model", "");
            d.lab = o.optBoolean("lab", false);
            d.ts = o.optLong("ts", 0L);
            if (d.ssid == null || d.ssid.isEmpty()) return null;
            return d;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 记住一台相机。SSID 不能为空；本次没读到的字段（比如老机型扫码直连时还没有蓝牙名）
     * 沿用上次同一 SSID 的记录。只有 {@link AppSettings#rememberDevice()} 打开时才应该调用。
     */
    public static boolean save(Context c, String ssid, String pass, String ble, String model, boolean lab) {
        if (c == null) return false;
        String s = ssid == null ? "" : ssid.trim();
        if (s.isEmpty()) return false;
        String p = pass == null ? "" : pass;
        String b = ble == null ? "" : ble.trim();
        String m = model == null ? "" : model.trim();
        try {
            Device old = get(c);
            if (old != null && s.equals(old.ssid)) {
                if (p.isEmpty()) p = old.pass;
                if (b.isEmpty()) b = old.ble;
            }
            Device d = new Device();
            d.ssid = s;
            d.pass = p;
            d.ble = b;
            d.model = m;
            d.lab = lab;
            d.ts = System.currentTimeMillis();
            JSONObject o = new JSONObject();
            o.put("ssid", d.ssid);
            o.put("pass", d.pass);
            o.put("ble", d.ble);
            o.put("model", d.model);
            o.put("lab", d.lab);
            o.put("ts", d.ts);
            sp(c).edit().putString(K_DEVICE, o.toString()).apply();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 忘记设备：删记录并撤掉系统 Wi-Fi 建议。 */
    public static void clear(Context c) {
        if (c == null) return;
        try { applySuggestion(c, false); } catch (Throwable ignored) { }
        try { sp(c).edit().remove(K_DEVICE).apply(); } catch (Throwable ignored) { }
    }

    /** 当前是否已经把这个热点加进了系统 Wi-Fi 建议（以成功登记时记下的 SSID 为准）。 */
    public static boolean suggestionActive(Context c) {
        Device d = get(c);
        if (d == null || d.ssid.isEmpty()) return false;
        try {
            return d.ssid.equals(sp(c).getString(K_SUG_SSID, ""));
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 打开 / 关闭系统 Wi-Fi 自动连接（Android 10+ 的 WifiNetworkSuggestion）。
     *
     * <p>开着的时候：相机热点出现时系统会自动加入，不用每次点系统 WLAN 弹框；
     * 第一次加入后系统可能弹一条「网络建议」通知，需要用户点一次允许。
     * 关掉时把之前登记的建议撤掉。</p>
     *
     * @return 0 = 成功；正数 = 系统返回的 STATUS_NETWORK_SUGGESTIONS_ERROR_*；负数 = 本类的 ERR_*
     */
    public static int applySuggestion(Context c, boolean enable) {
        if (c == null) return ERR_NO_WIFI;
        WifiManager wm = null;
        try {
            wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        } catch (Throwable ignored) { }
        if (wm == null) return ERR_NO_WIFI;

        SharedPreferences p = sp(c);
        // 先撤掉上一次登记的那条（密码可能变了，remove 需要按旧参数重建）
        String oldS = "";
        String oldP = "";
        try {
            oldS = p.getString(K_SUG_SSID, "");
            oldP = p.getString(K_SUG_PASS, "");
        } catch (Throwable ignored) { }
        if (oldS != null && !oldS.isEmpty()) {
            try {
                wm.removeNetworkSuggestions(Collections.singletonList(buildSuggestion(oldS, oldP)));
            } catch (Throwable ignored) { }
            p.edit().remove(K_SUG_SSID).remove(K_SUG_PASS).apply();
        }
        if (!enable) return WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS;

        Device d = get(c);
        if (d == null || d.ssid.isEmpty()) return ERR_NO_DEVICE;
        WifiNetworkSuggestion sg;
        try {
            sg = buildSuggestion(d.ssid, d.pass);
        } catch (IllegalArgumentException badPass) {
            return ERR_BAD_PASS;
        } catch (Throwable t) {
            return ERR_EXCEPTION;
        }
        int st;
        try {
            st = wm.addNetworkSuggestions(Collections.singletonList(sg));
        } catch (SecurityException se) {
            return ERR_EXCEPTION;
        } catch (Throwable t) {
            return ERR_EXCEPTION;
        }
        if (st == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
            p.edit().putString(K_SUG_SSID, d.ssid).putString(K_SUG_PASS, d.pass).apply();
        }
        return st;
    }

    private static WifiNetworkSuggestion buildSuggestion(String ssid, String pass) {
        WifiNetworkSuggestion.Builder b = new WifiNetworkSuggestion.Builder().setSsid(ssid);
        if (pass != null && !pass.isEmpty()) {
            if (pass.length() < 8 || pass.length() > 63) {
                throw new IllegalArgumentException("bad passphrase length");
            }
            b.setWpa2Passphrase(pass);
        }
        return b.build();
    }

    /** 状态码 → 给用户看的一句话。 */
    public static String statusMessage(int st) {
        if (st == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
            return "已加入系统 Wi-Fi 自动连接（若系统弹出「网络建议」通知，请点允许）";
        }
        if (st == WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_APP_DISALLOWED) {
            return "系统关闭了本应用的 Wi-Fi 建议权限，请在系统 WLAN 设置里打开";
        }
        if (st == WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE) {
            return "系统 Wi-Fi 自动连接已存在";
        }
        if (st == WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_EXCEEDS_MAX_PER_APP) {
            return "系统 Wi-Fi 建议数量已满，请先清理系统的已保存网络建议";
        }
        if (st == ERR_NO_WIFI) return "本机没有可用的 Wi-Fi 服务";
        if (st == ERR_NO_DEVICE) return "暂无已记住的设备，请先连接一次相机";
        if (st == ERR_BAD_PASS) return "相机热点密码格式不支持加入系统自动连接";
        if (st == ERR_EXCEPTION) return "加入系统 Wi-Fi 自动连接失败（可能需要「附近的设备」权限）";
        return "系统 Wi-Fi 自动连接失败（状态码 " + st + "）";
    }
}
