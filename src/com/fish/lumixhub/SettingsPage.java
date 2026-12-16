package com.fish.lumixhub;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.io.File;

/**
 * 设置页。
 *
 * <p>结构：顶栏 + 「分组标签 + 卡片」——开关用 {@link Ui.SwitchRow}，
 * 可点入口用 {@link Ui.row}，只读信息用 {@link Ui.Kv}；
 * 危险操作先走 {@link UiDialog#confirm}，提示统一用 {@link UiDialog#snack}。</p>
 */
public final class SettingsPage {

    private static SettingsPage I;

    private final Activity a;
    private final FrameLayout root;
    private boolean changed;

    private SettingsPage(Activity act) {
        a = act;
        root = new FrameLayout(act);
        root.setBackgroundColor(M3.BG);
        root.setClickable(true);
        root.setFocusable(true);
    }

    public static void open(Activity act) {
        if (act == null) return;
        try {
            AppSettings.init(act);
            if (I != null && I.a == act && I.root.getParent() != null) { I.root.bringToFront(); return; }
            SettingsPage p = new SettingsPage(act);
            p.build();
            I = p;
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            M3.enter(p.root);
        } catch (Throwable t) {
            UiDialog.snack(act, "打开设置失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    public static void closePage() {
        if (I == null) return;
        Activity host = I.a;
        boolean rebuild = I.changed;
        if (rebuild) {
            try {
                ViewGroup p = (ViewGroup) I.root.getParent();
                if (p != null) p.removeView(I.root);
            } catch (Throwable ignored) { }
        } else {
            M3.exitAndRemove(I.root);
        }
        I = null;
        if (rebuild) {
            try { host.recreate(); } catch (Throwable ignored) { }
        }
    }

    private void build() {
        Ui.Scaffold sc = Ui.scaffold(a, "设置", new Runnable() {
            @Override public void run() { closePage(); }
        });
        LinearLayout body = sc.body;

        // ---------------- 模块 ----------------
        body.addView(Ui.sectionTitle(a, "模块"));
        LinearLayout cModule = Ui.card(a);
        cModule.addView(new Ui.SwitchRow(a, "闪光灯控制",
                "为 S9 设计的引闪控制，并非真正的氙气闪光灯；关闭后首页与导航不再显示灯光入口",
                AppSettings.flashEnabled(), new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        AppSettings.setFlashEnabled(v);
                        changed = true;
                    }
                }).view, new LinearLayout.LayoutParams(-1, -2));
        body.addView(cModule, new LinearLayout.LayoutParams(-1, -2));

        // ---------------- 操作 ----------------
        body.addView(Ui.sectionTitle(a, "操作"));
        LinearLayout cOps = Ui.card(a);
        cOps.addView(new Ui.SwitchRow(a, "音量键快门",
                "连着相机或闪光灯时，音量键触发闪光 + 快门（不再限灯光页）",
                AppSettings.volumeShot(), new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        AppSettings.setVolumeShot(v);
                    }
                }).view, new LinearLayout.LayoutParams(-1, -2));
        cOps.addView(Ui.hairline(a), new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(a, 1))));
        cOps.addView(new Ui.SwitchRow(a, "后台 / 锁屏遥控",
                "退到后台或锁屏后，蓝牙遥控器的媒体键与音量键照样触发快门与灯光",
                AppSettings.remoteInBackground(), new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        AppSettings.setRemoteInBackground(v);
                    }
                }).view, new LinearLayout.LayoutParams(-1, -2));
        cOps.addView(Ui.hairline(a), new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(a, 1))));
        cOps.addView(Ui.row(a, M3Icon.LOCK, "悬浮快门权限", "需要「显示在其他应用上层」权限",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        try {
                            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + a.getPackageName()));
                            a.startActivity(i);
                        } catch (Throwable t) {
                            UiDialog.snack(a, "无法打开悬浮窗权限设置");
                        }
                    }
                }), new LinearLayout.LayoutParams(-1, -2));
        body.addView(cOps, new LinearLayout.LayoutParams(-1, -2));

        // ---------------- 诊断 ----------------
        body.addView(Ui.sectionTitle(a, "诊断"));
        LinearLayout cDiag = Ui.card(a);
        cDiag.addView(new Ui.SwitchRow(a, "诊断日志",
                "记录连接 / 取景 / 自动传输日志到 Pictures/LumixHub/diag.log（默认关闭，排查问题时再开启）",
                AppSettings.diagLog(), new CompoundButton.OnCheckedChangeListener() {
                    @Override public void onCheckedChanged(CompoundButton b, boolean v) {
                        AppSettings.setDiagLog(v);
                        Diag.setEnabled(a, v);
                        UiDialog.snack(a, v ? "诊断日志已开启" : "诊断日志已关闭");
                    }
                }).view, new LinearLayout.LayoutParams(-1, -2));
        body.addView(cDiag, new LinearLayout.LayoutParams(-1, -2));

        // ---------------- 存储 ----------------
        body.addView(Ui.sectionTitle(a, "存储"));
        LinearLayout cStore = Ui.card(a);
        cStore.addView(new Ui.Kv(a, "下载位置", "Pictures/LumixHub").view,
                new LinearLayout.LayoutParams(-1, -2));
        cStore.addView(Ui.hairline(a), new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(a, 1))));
        cStore.addView(Ui.row(a, M3Icon.TRASH, "清除缩略图缓存",
                "清空相册选片与 HDR 卡片缓存的缩略图",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        int n = clearThumbs(new File(a.getCacheDir(), "picker_thumbs"));
                        n += com.fish.HdrPage.clearThumbCache(a);
                        UiDialog.snack(a, "已清理 " + n + " 个缓存文件");
                    }
                }), new LinearLayout.LayoutParams(-1, -2));
        cStore.addView(Ui.hairline(a), new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(a, 1))));
        int doneN = 0;
        try { doneN = new com.fish.lumixhdr.HdrState(a).doneCount(); } catch (Throwable ignored) { }
        cStore.addView(Ui.row(a, M3Icon.LAYERS, "已合成标记",
                doneN + " 组 · 清除后这些组会被视为未合成",
                new View.OnClickListener() {
                    @Override public void onClick(View v) { confirmClearHdrFlags(); }
                }), new LinearLayout.LayoutParams(-1, -2));
        body.addView(cStore, new LinearLayout.LayoutParams(-1, -2));

        // ---------------- 关于 ----------------
        body.addView(Ui.sectionTitle(a, "关于"));
        boolean notiOk = Build.VERSION.SDK_INT < 33
                || a.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        LinearLayout cAbout = Ui.card(a);
        cAbout.addView(Ui.row(a, M3Icon.INFO, "合成进度通知",
                notiOk ? "已允许 · 后台合成时显示常驻进度" : "未允许 · 点此去系统设置开启",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        try {
                            Intent it = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, a.getPackageName());
                            a.startActivity(it);
                        } catch (Throwable t) {
                            UiDialog.snack(a, "打开通知设置失败：" + t);
                        }
                    }
                }), new LinearLayout.LayoutParams(-1, -2));
        cAbout.addView(Ui.hairline(a), new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(a, 1))));
        String verName = "";
        try { verName = a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionName; }
        catch (Throwable ignored) { }
        cAbout.addView(new Ui.Kv(a, "版本", M3.BRAND + " " + verName).view,
                new LinearLayout.LayoutParams(-1, -2));
        cAbout.addView(Ui.hairline(a), new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(a, 1))));
        cAbout.addView(new Ui.Kv(a, "界面主题", "暗色影像工作台 · 全局统一，无需切换").view,
                new LinearLayout.LayoutParams(-1, -2));
        cAbout.addView(Ui.hairline(a), new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(a, 1))));
        cAbout.addView(Ui.row(a, M3Icon.BOOK, "开源许可", "第三方组件与模型的许可证原文",
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        OpenSourceLicenses.show(a);
                    }
                }), new LinearLayout.LayoutParams(-1, -2));
        body.addView(cAbout, new LinearLayout.LayoutParams(-1, -2));

        root.addView(sc.root, new FrameLayout.LayoutParams(-1, -1));
    }

    /** 清除已合成标记：破坏性操作，先确认再执行。 */
    private void confirmClearHdrFlags() {
        UiDialog.confirm(a, "清除已合成标记",
                "清除后，HDR 页可能把已合成的组重新识别为待合成。\n已生成的成片文件不会被删除。",
                "清除", new Runnable() {
                    @Override public void run() {
                        try {
                            new com.fish.lumixhdr.HdrState(a).clear();
                            UiDialog.snack(a, "已清除");
                        } catch (Throwable t) {
                            UiDialog.snack(a, "清除失败：" + t);
                        }
                    }
                },
                "取消", null);
    }

    private int clearThumbs(File dir) {
        if (dir == null || !dir.isDirectory()) return 0;
        int n = 0;
        File[] fs = dir.listFiles();
        if (fs == null) return 0;
        for (File f : fs) {
            if (f.isDirectory()) n += clearThumbs(f);
            else if (f.delete()) n++;
        }
        return n;
    }
}
