package com.fish.lumixhub;

import android.content.Context;
import android.content.SharedPreferences;

/** 应用级设置（闪光灯模块开关、音量键等）。 */
public final class AppSettings {

    private static final String PREF = "lumix_hub_settings";
    private static final String K_FLASH = "flash_enabled";
    private static final String K_VOLUME = "volume_shot";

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

    /** 音量键当快门（灯光页打开时）。 */
    /** 连接相机时是否同时开 Wi-Fi（AP + 图传/取景）；关掉=仅 BLE 遥控快门。 */
    public static boolean wifiOnConnect() { return get("wifi_on_connect_v2", true); }
    public static void setWifiOnConnect(boolean v) { put("wifi_on_connect_v2", v); }

    public static boolean volumeShot() { return get(K_VOLUME, true); }
    public static void setVolumeShot(boolean v) { put(K_VOLUME, v); }
}
