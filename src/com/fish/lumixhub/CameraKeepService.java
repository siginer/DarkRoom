package com.fish.lumixhub;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * 相机连接常驻前台服务：保证切到后台或锁屏时 BLE 遥控快门与 Wi-Fi 实时传输不被系统回收。
 */
public final class CameraKeepService extends Service {

    private static final String CH_ID = "lumix_camera_session";
    private static final int NOTIF_ID = 4201;

    public static void start(Context c, String summary) { start(c, summary, -1); }
    public static void progress(Context c, String summary, int pct) { start(c, summary, pct); }
    private static void start(Context c, String summary, int pct) {
        if (c == null) return;
        try {
            Intent i = new Intent(c.getApplicationContext(), CameraKeepService.class);
            i.putExtra("summary", summary == null ? "相机会话在线" : summary);
            i.putExtra("progress", pct);
            if (Build.VERSION.SDK_INT >= 26) {
                c.getApplicationContext().startForegroundService(i);
            } else {
                c.getApplicationContext().startService(i);
            }
        } catch (Throwable ignored) { }
    }

    public static void stop(Context c) {
        if (c == null) return;
        try {
            c.getApplicationContext().stopService(new Intent(c.getApplicationContext(), CameraKeepService.class));
        } catch (Throwable ignored) { }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String msg = intent == null ? "相机会话在线" : intent.getStringExtra("summary");
        int pct = intent == null ? -1 : intent.getIntExtra("progress", -1);
        if (msg == null || msg.isEmpty()) msg = "相机会话在线";
        try {
            Notification n = buildNotif(msg, pct);
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable ignored) { }
        return START_STICKY;
    }

    private Notification buildNotif(String msg, int pct) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CH_ID, "相机会话保活",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 1, open, piFlags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(pct >= 0 ? M3.BRAND + " · 后台传图" : M3.BRAND + " · 相机已连接")
                .setContentText(msg)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setContentIntent(pi);
        if (pct >= 0) b.setProgress(100, Math.max(0, Math.min(100, pct)), false);
        return b.build();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
