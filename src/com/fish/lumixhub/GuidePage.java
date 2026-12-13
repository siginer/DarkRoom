package com.fish.lumixhub;

import android.app.Activity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 使用手册：把现有功能「怎么进、怎么用」写成一份可翻的说明。
 *
 * <p>结构与设置页一致：顶栏 + 「分组标签 + 卡片」。每节写清三件事：
 * 入口（从哪儿进）、步骤（怎么用）、提示（坑在哪）。文案与各页面真实的按钮文案对齐，
 * 改界面文案时这里要一起改。</p>
 *
 * <p>只读页面：不改任何设置、不发任何请求，旋转不需要重排。</p>
 */
public final class GuidePage {

    private static GuidePage I;

    private final Activity a;
    private final FrameLayout root;

    private GuidePage(Activity act) {
        a = act;
        root = new FrameLayout(act);
        root.setBackgroundColor(M3.BG);
        root.setClickable(true);
        root.setFocusable(true);
    }

    public static void open(Activity act) {
        if (act == null) return;
        try {
            if (I != null && I.a == act && I.root.getParent() != null) { I.root.bringToFront(); return; }
            GuidePage p = new GuidePage(act);
            p.build();
            I = p;
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            M3.enter(p.root);
        } catch (Throwable t) {
            UiDialog.snack(act, "打开使用手册失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    public static void closePage() {
        if (I == null) return;
        M3.exitAndRemove(I.root);
        I = null;
    }

    private void build() {
        Ui.Scaffold sc = Ui.scaffold(a, "使用手册", new Runnable() {
            @Override public void run() { closePage(); }
        });
        LinearLayout body = sc.body;

        // ---------------- 快速上手 ----------------
        topic(body, "快速上手", "首页（工作台）", new String[]{
                "相机开机 → MENU › Wi-Fi › Wi-Fi 功能 › 新连接 › 用智能手机控制（Remote Shooting & View）。",
                "回到本应用「相机」页 → 「扫描附近相机」；老机型点「扫相机 Wi-Fi 二维码」→ 选中你的相机并连接。",
                "连上后首页顶部会变成「已连接 · 机型」，实时取景、相机文件、快门遥控就都能用了。"
        }, "只想遥控、不想开 Wi-Fi 取景，可以选「仅 BLE 遥控（不开 Wi-Fi）」。G100D / S5 这类没有 Lab 蓝牙服务的机型，用扫码连接最快。");

        // ---------------- 相机连接 ----------------
        topic(body, "相机连接", "导航「相机」；或首页顶部的「连接管理」", new String[]{
                "「扫描附近相机」会列出附近相机，点「连接热点」完成配对。",
                "相机屏幕上有二维码时用「扫相机 Wi-Fi 二维码」；扫码页里也可以「从相册选二维码」。",
                "连不上就展开「诊断日志」，点「复制日志」把内容发给开发者。",
                "用完点「断开连接」。"
        }, "相机必须停在「智能手机控制」模式；相机退出遥控或熄屏会断连，回来点一次「重连」即可。");

        // ---------------- 实时取景 ----------------
        topic(body, "实时取景", "首页「实时取景」（没连相机会先把你带到相机页）", new String[]{
                "竖屏：画面在上、下方是控制坞——先看快捷参数条（ISO / 快门 / 光圈 / 曝光补偿 / 白平衡，横滑、整格可点），再是快门行（参数 / 快门 / 重连 / 停止）。横屏：画面在左、控制栏在右，侧栏可收起。",
                "点「参数」打开完整面板，逐项点选候选值。",
                "监看辅助：斑马、峰值、假色各自独立开关；假色会盖在斑马之上。",
                "顶栏的下载图标 = 存当前帧，存进系统相册 Pictures/LumixHub（存的是相机原始帧）。画面左上角带实时帧率。"
        }, "取景期间屏幕常亮，退出取景自动恢复；画面断了点「重连」，不用退出重进。");

        // ---------------- 相机文件与下载 ----------------
        topic(body, "相机文件与下载", "首页「相机文件」，或首页顶部的「相机文件」按钮", new String[]{
                "列表里浏览机身照片；点「选择」进入多选，可「全选当前」或「今天拍的」。",
                "「下载所选」把照片下到本机；单张进详情页可以「下载原图」或「下载 JPG」。",
                "选中的包围曝光组可以直接「合成所选」去跑 HDR；页面顶部的「手动合成 HDR」也能直接进合成页。"
        }, "下载位置固定在 Pictures/LumixHub（设置 › 存储 里能看到）。列表很长时底部有「继续加载后 80 张」。");

        // ---------------- 快门遥控 ----------------
        topic(body, "快门遥控", "首页「快门遥控」", new String[]{
                "页面上的快门按钮就是远程释放，不会改相机当前模式。",
                "「悬浮快门球」可以浮在其它应用上按；需要先给「显示在其他应用上层」权限（设置 › 操作 › 悬浮快门权限）。"
        }, "想边看画面边按，直接点页面里的「实时取景」。");

        // ---------------- 灯光控制 ----------------
        topic(body, "灯光控制", "导航「灯光」或首页「灯光控制」（要先在 设置 › 模块 打开「闪光灯控制」）", new String[]{
                "「扫描」找到灯 → 「连接」；连上后显示电量与状态。",
                "先在「手动 / 自动测光」里选一个：自动测光按平板环境光推算亮度 / 亮灯时长 / 闪光节点（三根滑杆会置灰）。",
                "手动时在「闪光与时序」里调这三根，或点「快闪 / 正常拍摄 / 极暗模式」预设；调好可以「存为预设」存成自己的一套。",
                "「自检」里的「测闪光」「测快门」「走一遍」用来确认灯和相机都听话。",
                "「半按预亮」在「实验」卡片里（带「未验证」标记）：默认关，每次进这一页都要重新打开并点「确定开启」。点「设置」展开后先选光源「补光灯 / 闪光灯灯珠」，每个光源只显示两行（补光灯＝自动灭灯 + 补光灯亮度；灯珠＝自动脉宽 + 灯珠亮度）；「快门后保持」0–500 ms 两种光源都生效，设 0 就是读到松手立刻灭。"
        }, "不要对着人或动物的眼睛，也不要贴脸用；灯珠亮度超过 30% 第一次会弹安全提醒。");

        // ---------------- 本机相册 ----------------
        topic(body, "本机相册", "导航「相册」", new String[]{
                "这里是本机照片（含从相机下载下来的）。",
                "点开一张照片，详情页里可以直接进「专业调色」「人像精修」或「套用 LUT」。"
        }, "相册里的照片就是 Pictures/LumixHub 等目录里的文件。");

        // ---------------- 专业调色 ----------------
        topic(body, "专业调色", "首页「专业调色」→ 先在应用内选一张照片 → 进编辑器", new String[]{
                "曲线不在弹窗里：切到「曲线」标签页（横屏在右栏、竖屏在画面下方），画面始终看得见。",
                "先点通道芯片选「RGB 主 / 红 R / 绿 G / 蓝 B」，再拖控制点——画面跟着实时预览，松手后自动补一帧全分辨率。",
                "空白处点一下加点，双击中间点删除；两端点只能上下拖，用来压黑场、提白场。「重置本通道」「全部重置」回到直线。",
                "曲线控制点会随工程保存，关掉重开还在；撤销 / 重做也能回退。",
                "其它调色项按标签页分组调；直方图与缩放状态在旋转屏幕后保留。",
                "编辑器里也可以直接进「人像精修」继续修人。"
        }, "面板底部的状态行写着「通道 · 控制点数 · 恒等（画面不变）/ 已调整」。曲线是叠在其它参数之上的，想回到原图先点「全部重置」。");

        // ---------------- LUT 与机身传输 ----------------
        topic(body, "LUT 与机身传输", "首页「LUT 与机身传输」", new String[]{
                "列表里是官方与本机的 .cube 风格；点进详情可以「套照片」「写入机身槽位」「删除本地 LUT」。",
                "官方条目可以「下载并套到照片」或「只下载到本机库」。"
        }, "「写入机身槽位」需要相机支持 REAL TIME LUT；写入后可在相机上直接选。");

        // ---------------- HDR 多帧合成 ----------------
        topic(body, "HDR 多帧合成", "首页「HDR 多帧合成」；或相机文件页的「手动合成 HDR」", new String[]{
                "先设「识别范围」（文件夹 / 日期），页面会自动找出包围曝光组。",
                "组列表里点一组看预览，再调合成参数：「S 曲线」「锐化 USM」「暗部锚定」「细节回贴」。参数是「下次合成生效」，改完再点合成；「恢复默认配方」一键回到默认。",
                "合成在后台跑，界面顶部有常驻进度；合完的组会打上已合成标记。"
        }, "需要同一场景的包围曝光连拍（-1 / 0 / +1 EV 这类）；识别不到就检查照片是不是在同一文件夹、同一日期。画面里有人或物体走动时，合成会自动压掉运动重影。");

        // ---------------- 人像精修 ----------------
        topic(body, "人像精修", "首页「人像精修」；或相册 / 编辑器里的照片", new String[]{
                "选一张有人脸的照片进页面。",
                "按滑杆调磨皮、肤色、瘦脸瘦身等强度，画面实时预览。"
        }, "检测不到人脸时不会硬拉，避免把画面拉歪。");

        // ---------------- 设置 ----------------
        topic(body, "设置", "首页右上角齿轮（宽屏在侧栏底部）", new String[]{
                "模块：开关「闪光灯控制」，关掉后首页和导航都不再显示灯光入口。",
                "操作：音量键快门、悬浮快门权限。",
                "存储：下载位置、清除缩略图缓存、清除 HDR 已合成标记。",
                "关于：合成进度通知、版本号。"
        }, "改了「闪光灯控制」后首页会重建一次。");

        // ---------------- 常见问题 ----------------
        body.addView(Ui.sectionTitle(a, "常见问题"));
        LinearLayout faq = Ui.card(a);
        faq.addView(faqItem("扫描不到相机？",
                "确认相机停在「智能手机控制」模式；老机型改用「扫相机 Wi-Fi 二维码」；还不行就复制诊断日志。"),
                new LinearLayout.LayoutParams(-1, -2));
        faq.addView(faqItem("取景黑屏或断流？",
                "点「重连」；相机退出遥控模式或熄屏会断，重连即可。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        faq.addView(faqItem("参数面板里看不到当前值？",
                "点开那一项，在候选里选即可；部分项目的当前值要等相机回传，界面会保持「点开选择」，不会给你错读数。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        faq.addView(faqItem("下载的照片找不到？",
                "在系统相册的 Pictures/LumixHub。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        faq.addView(faqItem("改了设置没反应？",
                "「闪光灯控制」改动后首页会重建；其它开关即时生效。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        body.addView(faq, Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S4));

        root.addView(sc.root, new FrameLayout.LayoutParams(-1, -1));
    }

    /** 一节：分组标签 + 卡片（入口 / 步骤 / 提示）。 */
    private void topic(LinearLayout body, String title, String entry, String[] steps, String tip) {
        body.addView(Ui.sectionTitle(a, title));
        LinearLayout card = Ui.card(a);
        boolean first = true;
        if (entry != null && !entry.isEmpty()) {
            card.addView(Ui.caption(a, "入口：" + entry), new LinearLayout.LayoutParams(-1, -2));
            first = false;
        }
        for (int i = 0; i < steps.length; i++) {
            TextView s = Ui.body(a, (i + 1) + ". " + steps[i]);
            card.addView(s, Ui.lpMargin(a, -1, -2, 0, first ? 0 : Ui.S2, 0, 0));
            first = false;
        }
        if (tip != null && !tip.isEmpty()) {
            card.addView(Ui.caption(a, "提示：" + tip),
                    Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        }
        body.addView(card, Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S4));
    }

    /** 常见问题里的一问一答。 */
    private LinearLayout faqItem(String q, String ans) {
        LinearLayout box = Ui.vbox(a);
        box.addView(Ui.text(a, q, 14, M3.ON_SURFACE, true), new LinearLayout.LayoutParams(-1, -2));
        box.addView(Ui.body(a, ans), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        return box;
    }
}