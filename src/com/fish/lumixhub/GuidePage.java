package com.fish.lumixhub;

import android.app.Activity;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 使用手册：只留「怎么进 + 几条要点」，长解释收进每节的「?」。
 *
 * <p>默认每节只显示标题 + 一行入口；点按卡片展开 3–5 条短要点；「?」里是完整说明（原理、边界、坑）。
 * 安全关键内容（部署向导的拆电池 / 不要先关机、灯光勿对人眼）保持常驻可见，不进「?」。</p>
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

        topic(body, "快速上手", "首页「连接相机」", new String[]{
                "相机开 Wi-Fi › 智能手机控制",
                "本应用「相机」页 →「扫描附近相机」",
                "老机型改用「扫相机 Wi-Fi 二维码」",
                "连上后首页显示机型，取景 / 文件 / 快门可用"
        }, null,
                "相机菜单路径：MENU › Wi-Fi › Wi-Fi 功能 › 新连接 › 用智能手机控制（Remote Shooting & View）。\n\n"
                + "只要遥控、不需要取景时，可选「仅 BLE 遥控（不开 Wi-Fi）」。\n"
                + "G100D / S5 等没有 Lab 蓝牙服务的机型，请用二维码方式连接。");

        topic(body, "相机连接", "导航「相机」", new String[]{
                "点「扫描附近相机」→「连接热点」",
                "相机屏幕有二维码就用「扫码」",
                "连不上时展开「诊断日志」复制",
                "用完点「断开连接」"
        }, null,
                "相机须保持在「智能手机控制」模式；相机退出遥控或熄屏会断开连接，回来点一次「重连」即可。\n"
                + "扫码页里也可以「从相册选二维码」。");

        topic(body, "实时取景", "首页「实时取景」", new String[]{
                "快捷条：ISO / 快门 / 光圈 / 曝光 / 白平衡",
                "点「参数」打开完整面板",
                "斑马纹 / 峰值 / 假色可单独开关",
                "顶栏下载图标保存当前帧",
                "画面中断点「重连」"
        }, null,
                "竖屏：画面在上、控制区在下；横屏：画面在左、控制栏在右（侧栏可收起）。\n"
                + "假色优先于斑马纹显示。取景期间屏幕常亮，退出后自动恢复。\n"
                + "画面左上角显示实时帧率；保存的是相机原始帧，存到 Pictures/LumixHub。");

        topic(body, "相机文件与下载", "首页「相机文件」", new String[]{
                "浏览机身照片，点「选择」多选",
                "「下载所选」保存到本机",
                "详情页可「下载原图」或「下载 JPG」",
                "包围曝光组可「合成所选」"
        }, null,
                "下载位置固定为 Pictures/LumixHub（设置 › 存储可查看）。\n"
                + "列表较长时底部有「继续加载后 80 张」。页面顶部「手动合成 HDR」也能进合成页。");

        topic(body, "快门遥控", "首页「快门遥控」", new String[]{
                "点快门盘远程释放，不改曝光模式",
                "「悬浮快门球」可浮在其他应用上",
                "需要画面时进「实时取景」"
        }, null,
                "悬浮快门球需先授予「显示在其他应用上层」权限：设置 › 操作 › 悬浮快门权限。");

        topic(body, "部署向导", "灯光控制页底部「⚠ 部署向导」", new String[]{
                "① 三键服务模式开机 → OTG 接手机 →「连接并只读检查」",
                "② 备份扇区后输入 YES，刷入 State 8",
                "③ 拔线（不要先关机）→ 直接拆电池 30 秒 → 装回正常开机",
                "④ 相机设 USB 大容量存储 → 写入 SD 卡",
                "还原：底部「还原原厂 State 0」，输入 UNINSTALL"
        }, "仅 LUMIX DC-S9 固件 0210 · 操作中不要拔线、断电、关机",
                "① 检测到 04DA:2370 时会写 RAM 0x9340=1 开启串口控制台，按提示拔插一次 USB 线，待 04DA:FFFE 出现后自动继续；完成后显示当前 State，可「只读重新探测」。\n\n"
                + "② 写入前只读备份七条白名单扇区到手机；State 0 起执行 8 步（install-1..7 + update-1），中间态自动续刷，每步都有回执校验、读回比对与整块复核。\n\n"
                + "③ 服务模式与 0x9340 都在 RAM，拆电池断电即复原；先正常关机可能把 0x9340=1 写回存档，冷启动后仍是控制台。刷完 Flash 必须先做这一步，相机才能正常开机。\n\n"
                + "④ 也可「导出到手机存储」后把 S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG 复制到卡根；写入后安全弹出并重新开关机一次。连灯可选：回灯光页连一次灯可自动填 MAC，也可手填或留空。\n\n"
                + "还原执行 revert-1 + restore-1..7，中间态自动续卸；只写 SD 卡文件时可跳过第②步。");

        topic(body, "灯光控制", "导航「灯光」（先在 设置 › 模块 打开）", new String[]{
                "「扫描」找到灯 →「连接」",
                "手动 / 自动测光 二选一",
                "「闪光与时序」调三项，或用预设",
                "「自检」：测闪光 / 测快门 / 走一遍"
        }, "请勿对着人眼或动物眼睛使用，也不要贴近面部",
                "自动测光按平板环境光推算亮度 / 亮灯时长 / 闪光节点（三根滑杆置灰）。\n"
                + "手动模式下可调这三项，或用「快闪 / 正常拍摄 / 极暗模式」预设，调完可「存为预设」。\n"
                + "「半按预亮」在「实验」卡片里（标注未验证）：默认关闭，每次进页需重新开启并点「确定开启」。\n"
                + "灯珠亮度超过 30% 时首次会弹出安全提醒。");

        topic(body, "本机相册", "导航「相册」", new String[]{
                "显示本机照片（含相机下载的）",
                "详情页可进「专业调色」「人像精修」「套用 LUT」"
        }, null,
                "相册展示的是 Pictures/LumixHub 等目录中的文件。");

        topic(body, "专业调色", "首页「专业调色」→ 选一张照片", new String[]{
                "「曲线」标签页，画面始终可见",
                "先选通道，再拖控制点",
                "空白处点按加点，双击中点删除",
                "「全部重置」还原直线",
                "蒙版：拖画面移动，右上白点改大小"
        }, null,
                "曲线控制点随工程保存，关闭重开后仍保留；也可用撤销 / 重做回退。\n"
                + "面板底部状态行显示「通道 · 控制点数 · 恒等 / 已调整」。\n"
                + "直方图与缩放状态在旋转屏幕后保留；编辑器里也能直接进「人像精修」。");

        topic(body, "LUT 与机身传输", "首页「LUT 与机身传输」", new String[]{
                "列表看官方与本机 .cube",
                "详情可「套照片」「写入机身槽位」",
                "官方条目可只下载到本机"
        }, null,
                "「写入机身槽位」需要相机支持 REAL TIME LUT，写入后可在相机上直接选。详情页也可「删除本地 LUT」。");

        topic(body, "HDR 多帧合成", "首页「HDR 多帧合成」", new String[]{
                "先设「识别范围」（文件夹 / 日期）",
                "点一组看预览，再调合成参数",
                "后台合成，顶部显示进度"
        }, null,
                "合成参数：S 曲线、锐化 USM、暗部锚定、细节回贴；下次合成时生效，「恢复默认配方」回到默认值。\n"
                + "需要同一场景的包围曝光连拍（如 -1 / 0 / +1 EV）；没识别到就检查是否同文件夹、同日期。\n"
                + "画面里有人或物体移动时，合成会自动抑制运动重影。");

        topic(body, "人像精修", "首页「人像精修」", new String[]{
                "选一张有人脸的照片",
                "拖滑杆调磨皮、肤色、瘦脸",
                "打开时默认「无效果」，预览是原图"
        }, null,
                "未检测到人脸时不会强行变形，避免画面失真。");

        topic(body, "设置", "首页齿轮（宽屏在侧栏底部）", new String[]{
                "模块：闪光灯控制开关",
                "操作：音量键快门、悬浮权限",
                "存储：下载位置、清缓存"
        }, null,
                "关闭「闪光灯控制」后首页与导航不再显示灯光入口，修改后首页会重建一次。");

        // ---------------- 常见问题 ----------------
        body.addView(Ui.sectionTitle(a, "常见问题"));
        LinearLayout faq = Ui.card(a);
        faq.addView(faqItem("扫描不到相机？",
                "确认相机在「智能手机控制」模式；老机型改用二维码。"),
                new LinearLayout.LayoutParams(-1, -2));
        faq.addView(faqItem("取景黑屏或断流？",
                "点「重连」；相机退出遥控或熄屏会断开。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        faq.addView(faqItem("参数面板看不到当前值？",
                "点开该项，在候选里选一个。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        faq.addView(faqItem("下载的照片找不到？",
                "在系统相册的 Pictures/LumixHub。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        faq.addView(faqItem("修改设置后未生效？",
                "「闪光灯控制」改动后首页会重建；其他开关即时生效。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        body.addView(faq, Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S4));

        root.addView(sc.root, new FrameLayout.LayoutParams(-1, -1));
    }

    /**
     * 一节：标题 + 入口一行（常驻）→ 安全提示（常驻）→ 点按展开的短要点 → 「?」里放完整说明。
     */
    private void topic(LinearLayout body, String title, String entry, String[] steps,
                       String safety, String help) {
        body.addView(Ui.sectionTitle(a, title));
        final LinearLayout card = Ui.card(a);
        card.setClickable(true);
        card.setFocusable(true);

        LinearLayout head = Ui.hbox(a);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(a, title, 15, M3.ON_SURFACE, true),
                new LinearLayout.LayoutParams(0, -2, 1f));
        if (help != null && !help.isEmpty()) head.addView(Ui.helpBtn(a, title, help));
        card.addView(head, new LinearLayout.LayoutParams(-1, -2));

        if (entry != null && !entry.isEmpty()) {
            card.addView(Ui.caption(a, "入口：" + entry), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        }
        if (safety != null && !safety.isEmpty()) {
            card.addView(Ui.text(a, safety, 12, Ui.toneColor(Ui.TONE_WARN), false),
                    Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        }

        final String[] st = steps;
        final LinearLayout more = Ui.vbox(a);
        for (int i = 0; i < st.length; i++) {
            more.addView(Ui.body(a, "· " + st[i]), Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        }
        more.setVisibility(View.GONE);
        card.addView(more, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        final TextView hint = Ui.caption(a, "点按展开 " + st.length + " 条要点");
        card.addView(hint, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));

        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean open = more.getVisibility() != View.VISIBLE;
                more.setVisibility(open ? View.VISIBLE : View.GONE);
                hint.setText(open ? "点按收起" : ("点按展开 " + st.length + " 条要点"));
            }
        });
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
