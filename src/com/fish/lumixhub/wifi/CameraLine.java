package com.fish.lumixhub.wifi;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Panasonic 三线机型路由表，对齐 Pixelshop 的 LumixCameraService.ets：
 *   - LAB  : S9 / S5M2 / S5M2X / GH7 / G9M2 / S1RM2 / S1M2 / S1M2E / L10
 *            走 https://<gateway>/auth + /remote/* + /media/*
 *   - SYNC : S1H / S1R / G100D / G100 / GH5M2 / GH6 / GH1 / 初代 S5
 *            走 BLE 下发凭据 + cam.cgi + DLNA
 *   - IMAGE: GH5 / GH5S / G9 / GX85 / GX9 / G95 / TZ / FZ 等无蓝牙老机型
 *            走手动热点/二维码 + cam.cgi + DLNA
 */
public final class CameraLine {

    public static final int LAB = 1;
    public static final int SYNC = 2;
    public static final int IMAGE = 3;

    private static final Set<String> LAB_TOKENS = new HashSet<String>(Arrays.asList(
            "S5M2X", "S5M2", "S1RM2", "S1RII", "S1M2E", "S1IIE",
            "S1M2", "S1II", "S9", "GH7", "G9M2", "G9II", "L10"));

    private static final Set<String> SYNC_TOKENS = new HashSet<String>(Arrays.asList(
            "S1H", "S1R", "G100D", "G100", "GH5M2", "GH6", "GH1", "S5", "ZS300", "TZ300"));

    private static final Set<String> IMAGE_TOKENS = new HashSet<String>(Arrays.asList(
            "TZ99", "ZS99", "G90", "G91", "G95", "G95D", "TZ95", "TZ95D", "TZ96", "TZ96D",
            "TZ97", "ZS80", "ZS80D", "FZ1000M2", "FZ10002", "LX100M2", "FT7", "TS7", "GX9",
            "TZ200", "TZ200D", "TZ202", "TZ202D", "TZ220", "TZ220D", "ZS200", "ZS200D",
            "ZS220", "ZS220D", "GF10", "GH5S", "G9", "GH5", "TZ90", "TZ91", "TZ92", "TZ93",
            "ZS70", "FZ80", "FZ82", "GF9", "GX800", "GX850", "FZ2000", "FZ2500", "LX9",
            "LX10", "LX15", "G80", "G81", "G85", "GX80", "GX85", "TZ100", "TZ101", "TZ110",
            "ZS100", "ZS110", "TZ80", "TZ81", "ZS60", "FZ300", "FZ330", "GX8", "G7", "G70",
            "GF8", "GF7", "TZ70", "TZ71", "TZ57", "TZ58", "ZS45", "ZS50", "SZ10", "GM5",
            "GM1S", "LX100", "GH4", "TZ55", "TZ56", "ZS35", "TZ60", "TZ61", "ZS40", "SZ8",
            "GM1", "GX7", "LF1", "G6", "GF6", "G97", "GH3"));

    private CameraLine() { }

    /**
     * 按 Pixelshop 顺序判定：Lab token 优先于初代 S5 / Wi-Fi-only，避免 S9/S1RM2 被误归 Sync。
     */
    public static int route(String raw, boolean fromBle) {
        String[] parts = tokens(raw);
        for (String t : parts) if (LAB_TOKENS.contains(t)) return LAB;
        for (String t : parts) if (SYNC_TOKENS.contains(t)) return SYNC;
        if (fromBle) return SYNC;
        for (String t : parts) if (IMAGE_TOKENS.contains(t)) return IMAGE;
        return IMAGE;
    }

    public static boolean isLab(String raw) {
        return route(raw, false) == LAB;
    }

    public static String label(int line) {
        return line == LAB ? "LUMIX Lab" : line == SYNC ? "LUMIX Sync" : "LUMIX Image App";
    }

    /** SSID 是否像松下相机热点。 */
    public static boolean isPanasonicSsid(String ssid) {
        if (ssid == null || ssid.isEmpty()) return false;
        String u = ssid.trim().toUpperCase(Locale.US);
        if (u.startsWith("LUMIX") || u.startsWith("PANASONIC") || u.startsWith("DC-")
                || u.startsWith("DMC-")) return true;
        String[] parts = tokens(u);
        if (parts.length == 0) return false;
        String head = parts[0];
        return LAB_TOKENS.contains(head) || SYNC_TOKENS.contains(head) || IMAGE_TOKENS.contains(head);
    }

    private static String[] tokens(String raw) {
        if (raw == null || raw.isEmpty()) return new String[0];
        String s = raw.toUpperCase(Locale.US)
                .replace("PANASONIC", " ")
                .replace("LUMIX", " ")
                .replace("DMC-", " ")
                .replace("DC-", " ");
        return s.split("[^A-Z0-9]+");
    }
}
