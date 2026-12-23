package com.fish.lumixhub;

import android.content.Context;
import android.content.SharedPreferences;

/** 应用级设置（闪光灯模块开关、音量键等）。 */
public final class AppSettings {

    private static final String PREF = "lumix_hub_settings";
    private static final String K_FLASH = "flash_enabled";
    private static final String K_VOLUME = "volume_shot";
    private static final String K_REMOTE_BG = "remote_bg_keys";
    private static final String K_AUTO_TRANSFER = "auto_transfer";
    private static final String K_DIAG_LOG = "diag_log";
    private static final String K_REMEMBER = "remember_device";
    private static final String K_WIFI_AUTO = "wifi_auto_join";

    private static SharedPreferences sp;

    private AppSettings() { }

    public static void init(Context c) {
        if (c != null && sp == null) {
            sp = c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
        }
    }

    private static boolean get(String k, boolean def) {
        try { return sp == null ? def : sp.getBoolean(k, def); } catch (Throwable t) { return def; }
    }

    private static void put(String k, boolean v) {
        try { if (sp != null) sp.edit().putBoolean(k, v).apply(); } catch (Throwable ignored) { }
    }

    /** 关闭后首页/底部导航不再显示灯光入口。 */
    public static boolean flashEnabled() { return get(K_FLASH, false); }
    public static void setFlashEnabled(boolean v) { put(K_FLASH, v); }

    /** 连接相机时是否同时开 Wi-Fi（AP + 图传/取景）；关掉=仅 BLE 遥控快门。 */
    public static boolean wifiOnConnect() { return get("wifi_on_connect_v2", true); }
    public static void setWifiOnConnect(boolean v) { put("wifi_on_connect_v2", v); }

    /** 音量键 / 遥控器按键当快门：连着相机或闪光灯时生效（0.5.62 起不再限灯光页）。 */
    public static boolean volumeShot() { return get(K_VOLUME, true); }
    public static void setVolumeShot(boolean v) { put(K_VOLUME, v); }

    /** 后台 / 锁屏也接管蓝牙遥控器的媒体键与音量键（默认开）。 */
    public static boolean remoteInBackground() { return get(K_REMOTE_BG, true); }
    public static void setRemoteInBackground(boolean v) { put(K_REMOTE_BG, v); }

    /** 自动传输新照片：相机拍完后自动下载到本机（自动化功能出厂默认关闭，可在「拍摄与传输」里开）。 */
    public static boolean autoTransfer() { return get(K_AUTO_TRANSFER, false); }
    public static void setAutoTransfer(boolean v) { put(K_AUTO_TRANSFER, v); }

    /** 诊断日志：默认关闭；排查问题时在「设置 → 诊断」开启（写 diag.log + 显示页内日志）。 */
    public static boolean diagLog() { return get(K_DIAG_LOG, false); }
    public static void setDiagLog(boolean v) { put(K_DIAG_LOG, v); }

    /** 无感连接：记住连过的相机，下次打开 App 自动重连（默认关闭）。 */
    public static boolean rememberDevice() { return get(K_REMEMBER, false); }
    public static void setRememberDevice(boolean v) { put(K_REMEMBER, v); }

    /** 无感连接：把记住的相机热点加入系统 Wi-Fi 自动连接（默认关闭，需同时开启记住设备）。 */
    public static boolean wifiAutoJoin() { return get(K_WIFI_AUTO, false); }
    public static void setWifiAutoJoin(boolean v) { put(K_WIFI_AUTO, v); }
}
