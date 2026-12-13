package com.fish.lumixhdr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * HDR 自动合成的系统通知（后台兜底）。
 *
 * App 在前台时用户看 MergeHud 的双进度条；退到桌面/别的应用后，
 * 合成还在继续，这时用一条常驻通知显示「第 i/n 组 + 总进度」，
 * 结束再补一条可自动消失的完成通知。没有通知权限时整段静默。
 */
public final class MergeNotify {

    private static final int NOTI_ID = 0x5EEBD2;
    private static final String CH_ID = "hdr_merge_progress";
    private static final String CH_NAME = "HDR 合成";

    private MergeNotify() { }

    public static void update(Context ctx, boolean active, int done, int total, String stage) {
        update(ctx, active, done, total, stage, -1);
    }

    /**
     * @param overallPct 整批总进度（0~100）；传 -1 时退回按「已完成组数」显示。
     *                   合成一组可能要几十秒，只有 done/total 的话通知里的进度条会长期不动。
     */
    public static void update(Context ctx, boolean active, int done, int total, String stage, int overallPct) {
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            ensureChannel(ctx, nm);
            Notification.Builder b = new Notification.Builder(ctx, CH_ID);
            b.setSmallIcon(active ? android.R.drawable.stat_sys_download
                            : android.R.drawable.stat_sys_download_done)
                    .setContentTitle(active
                            ? "HDR 合成 " + Math.min(done + 1, Math.max(total, 1)) + "/" + Math.max(total, 1)
                            : "HDR 合成完成 " + done + "/" + Math.max(total, 1))
                    .setContentText(stage == null ? "" : stage)
                    .setOnlyAlertOnce(true)
                    .setOngoing(active)
                    .setAutoCancel(!active)
                    .setContentIntent(openApp(ctx));
            if (active) {
                if (overallPct >= 0) {
                    b.setProgress(100, Math.max(0, Math.min(100, overallPct)), false);
                } else {
                    b.setProgress(Math.max(1, total), Math.max(0, Math.min(done, total)), false);
                }
            }
            nm.notify(NOTI_ID, b.build());
        } catch (Throwable ignored) { }
    }

    public static void cancel(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTI_ID);
        } catch (Throwable ignored) { }
    }

    private static void ensureChannel(Context ctx, NotificationManager nm) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel ch = new NotificationChannel(CH_ID, CH_NAME,
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.setDescription("相机照片的 HDR 包围曝光合成进度");
        nm.createNotificationChannel(ch);
    }

    private static PendingIntent openApp(Context ctx) {
        try {
            Intent it = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
            if (it == null) return null;
            it.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            return PendingIntent.getActivity(ctx, 0x5EEB, it, flags);
        } catch (Throwable t) {
            return null;
        }
    }
}
