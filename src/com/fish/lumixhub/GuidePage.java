package com.fish.lumixhub;

import android.app.Activity;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 使用手册：按主题展开成「做完一步点下一步」的图文向导（不检测、不改设置）。
 *
 * <p>每个主题卡片默认收起，只显示标题 + 入口 + 安全提示；点标题区展开后，
 * 一次只显示当前这一步的标题与详细说明，底部「上一步 / 下一步」手动翻页。
 * 长解释、原理与边界仍收在每节的「?」里；安全关键内容（部署向导的拆电池 /
 * 不要先关机、灯光勿对人眼）常驻可见，不进「?」。</p>
 *
 * <p>只读页面：不改任何设置、不发任何请求，旋转不需要重排。</p>
 */
public final class GuidePage {

    private static GuidePage I;

    private final Activity a;
    private final FrameLayout root;

    /** 教程里的一步：短标题 + 详细说明。 */
    private static final class Step {
        final String title;
        final String detail;
        Step(String title, String detail) { this.title = title; this.detail = detail; }
    }

    private static Step[] steps(Step... s) { return s; }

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

        body.addView(Ui.caption(a, "每个主题点开后按步骤走：看完一步点「下一步」，不会检测或改动任何设置；「?」里有完整原理与注意事项。"),
                Ui.lpMargin(a, -1, -2, 0, 0, 0, Ui.S3));

        topic(body, "快速上手", "首页「连接相机」或导航「相机」", null,
                "相机菜单路径：MENU › Wi-Fi › Wi-Fi 功能 › 新连接 › 用智能手机控制（Remote Shooting & View）。\n\n"
                + "只要遥控、不需要取景时，可选「仅 BLE 遥控（不开 Wi-Fi）」。\n"
                + "G100D / S5 等没有 Lab 蓝牙服务的机型，请用二维码方式连接。",
                steps(
                        new Step("相机开 Wi-Fi 遥控",
                                "相机开机并确认电量充足；进入菜单 MENU › Wi-Fi › Wi-Fi 功能 › 新连接 › 用智能手机控制（Remote Shooting & View），然后停在遥控界面，不要退出或熄屏。"),
                        new Step("打开 App 并进「相机」页",
                                "手机打开 Wi-Fi 和蓝牙。回到 App 首页，点顶部的「连接相机」，或点底部导航「相机」；首页顶部显示「未连接」时都可以从这里开始。"),
                        new Step("找到并连接相机",
                                "点「扫描附近相机」，等列表里出现你的机型后点「连接热点」。扫不到或老机型改用「扫相机 Wi-Fi 二维码」；也可以从相册里选一张带二维码的照片。"),
                        new Step("确认已连接",
                                "连上后首页顶部会变成「已连接 · 机型」，这时实时取景、相机文件、快门遥控、灯光等入口就都可以用了。"),
                        new Step("用完断开",
                                "回到「相机」页点「断开连接」，再在相机上退出遥控模式，省电也避免下次连错设备。")
                ));

        topic(body, "相机连接", "导航「相机」", null,
                "相机须保持在「智能手机控制」模式；相机退出遥控或熄屏会断开连接，回来点一次「重连」即可。\n"
                + "扫码页里也可以「从相册选二维码」。",
                steps(
                        new Step("让相机停在遥控模式",
                                "相机必须保持在「智能手机控制」模式并保持亮屏；相机退出遥控、熄屏或进入回放都会断开连接。"),
                        new Step("开始扫描",
                                "进入「相机」页点「扫描附近相机」。新机型会先通过蓝牙配网，再自动把相机热点连到手机；首次系统会请求 Wi-Fi / 蓝牙权限，请点允许。"),
                        new Step("连接热点",
                                "在列表里点对应相机的「连接热点」。如果列表能看到热点但总连不上，先在手机 Wi-Fi 设置里删掉同名的旧记录，再回来重试。"),
                        new Step("用二维码兜底",
                                "相机屏幕显示二维码时点「扫相机 Wi-Fi 二维码」；不能扫码就点「从相册选二维码」，选一张包含相机屏幕二维码的照片。"),
                        new Step("连不上看日志",
                                "连不上时展开页内「诊断日志」，点「复制日志」把内容发给开发者。连上后点「断开连接」可主动断开。")
                ));

        topic(body, "实时取景", "首页「实时取景」", null,
                "竖屏：画面在上、控制区在下；横屏：画面在左、控制栏在右（侧栏可收起）。\n"
                + "假色优先于斑马纹显示。取景期间屏幕常亮，退出后自动恢复。\n"
                + "画面左上角显示实时帧率；保存的是相机原始帧，存到 Pictures/LumixHub。",
                steps(
                        new Step("进入取景",
                                "先按「快速上手」连上相机，再点首页「实时取景」。竖屏画面在上、控制区在下；横屏画面在左、控制栏在右，侧栏可以收起。"),
                        new Step("用快捷参数条",
                                "底部快捷条依次是 ISO / 快门 / 光圈 / 曝光补偿 / 白平衡，可横向滑动、点一下展开候选值；选完画面会立刻反映新参数。"),
                        new Step("打开完整参数面板",
                                "点「参数」打开完整面板，逐项查看当前值并点选候选。拿不到读数时会显示「未识别」，不会给你一个错误的读数。"),
                        new Step("监看辅助",
                                "斑马纹、峰值对焦、假色、网格与水平仪都能单独开关，假色会盖在斑马纹之上。点画面还能触屏对焦（发给相机的是 0..1000 归一化坐标）。"),
                        new Step("保存当前帧与断流重连",
                                "顶栏下载图标可把当前帧保存到相册 Pictures/LumixHub；画面断了点「重连」继续，不用退出重进。取景期间屏幕保持常亮。")
                ));

        topic(body, "相机文件与下载", "首页「相机文件」", null,
                "下载位置固定为 Pictures/LumixHub（设置 › 存储可查看）。\n"
                + "列表较长时底部有「继续加载后 80 张」。页面顶部「手动合成 HDR」也能进合成页。",
                steps(
                        new Step("浏览机身文件",
                                "点首页「相机文件」或顶部「相机文件」按钮进入相机存储列表；列表较长时底部可点「继续加载后 80 张」。"),
                        new Step("多选与筛选",
                                "点「选择」进入多选，可选「全选当前」或「今天拍的」；也可按类型筛选 JPG / RAW / 视频等。"),
                        new Step("下载到本机",
                                "选好后点「下载所选」，文件会保存到 Pictures/LumixHub；页面顶部可切换下载格式（如 JPG / RAW / 视频）。"),
                        new Step("单张详情",
                                "不进入多选时点开一张可进详情页，选择「下载原图」或「下载 JPG」；视频点开可在应用内直接播放。"),
                        new Step("包围曝光合成",
                                "选中一组包围曝光照片后可直接「合成所选」去跑 HDR；页面顶部「手动合成 HDR」也能直接进入合成页。")
                ));

        topic(body, "快门遥控", "首页「快门遥控」", null,
                "悬浮快门球需先授予「显示在其他应用上层」权限：设置 › 操作 › 悬浮快门权限。",
                steps(
                        new Step("打开快门遥控",
                                "点首页「快门遥控」进入页面；点屏幕上的快门盘就会远程释放相机快门，不会改动相机当前的曝光模式。"),
                        new Step("打开悬浮快门球",
                                "点「悬浮快门球」可让快门按钮浮在其他应用上层；首次系统会要求授予「显示在其他应用上层」权限，也可到 设置 › 操作 › 悬浮快门权限 里开启。"),
                        new Step("边看边按",
                                "想边看画面边按快门，直接点页面里的「实时取景」；连接相机后蓝牙遥控器与音量键在后台、锁屏也能触发（需在设置里开启音量键快门）。")
                ));

        topic(body, "部署向导", "灯光控制页最底部「⚠ 部署向导（高级 · 会改写相机 Flash）」",
                "仅 LUMIX DC-S9 固件 0210 · 操作中不要拔线、断电、关机",
                "页面是分步向导：顶部芯片「① 检查 / ② 刷入 / ③ 冷启动 / ④ SD 卡 / 还原」可直接跳到任意节点，底部「上一步 / 下一步」顺序推进，一次只显示当前一步。\n\n"
                + "① 检测到 04DA:2370 时会写 RAM 0x9340=1 开启串口控制台，按提示拔插一次 USB 线，待 04DA:FFFE 出现后自动继续；完成后显示当前 State，可「只读重新探测」。\n\n"
                + "② 写入前只读备份七条白名单扇区到手机；State 0 起执行 8 步（install-1..7 + update-1），中间态自动续刷，每步都有回执校验、读回比对与整块复核。\n\n"
                + "③ 服务模式与 0x9340 都在 RAM，拆电池断电即复原；先正常关机可能把 0x9340=1 写回存档，冷启动后仍是控制台。刷完 Flash 必须先做这一步，相机才能正常开机。\n\n"
                + "④ 首次写入点「选择 SD 卡目录并写入」；卡上已有旧版文件时点「更新 SD 卡文件（删旧换新）」：先删除旧的 S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG，再写入新版并逐文件回读 SHA-256。也可「导出到手机存储」后手动复制到卡根。写入后安全弹出并重新开关机一次。连灯可选：回灯光页连一次灯可自动填 MAC，也可手填或留空。\n\n"
                + "④-附：卡在服务模式时，第④步「服务模式检测 / 退出」自动显示当前 USB 模式：04DA:2370 / 04DA:FFFE = 服务模式，04DA:2372 = 正常模式。点「退出服务模式（清除 0x9340）」会把 RAM 选择子 0x9340 写成 0000 并回读确认（只写 RAM）；之后必须拔线 → 保持开机直接拆电池 30 秒 → 装回只拨电源开关正常开机（不要按三键），重新连 OTG 看到 04DA:2372 才算退出成功。\n\n"
                + "还原执行 revert-1 + restore-1..7，中间态自动续卸；还原节点里还有「删除 SD 卡里的部署文件」：选 SD 卡根目录后只删除 S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG 三个现役部署文件，以及旧版自启包遗留的 S9PRMR.DAT（有才删）；按文件名精确匹配，不会删照片和其它文件。第④步「更新」只处理现役三个文件，同样不碰照片和其它文件。只写 SD 卡文件时可跳过第②步。",
                steps(
                        new Step("进入部署向导",
                                "只支持 LUMIX DC-S9，固件必须是 0210。先给相机和手机充好电；进入灯光控制页最底部「⚠ 部署向导（高级 · 会改写相机 Flash）」卡片 → 展开 → 点「进入部署向导」并确认高风险提示。普通拍摄不需要进入这里。进入后是分步向导：顶部芯片可直接跳到某一步，底部「上一步 / 下一步」顺序走。"),
                        new Step("① 三键服务模式 + 只读检查",
                                "相机关机，按住 回放键 + AF-ON + 下方向键，拨电源 ON 保持 2~3 秒进入服务模式；用 OTG 线把相机接到手机。点「连接并只读检查」，按提示拔插一次 USB 线等 04DA:FFFE 出现；完成后显示机型、固件与当前 Flash State。这一步只写 RAM，不碰 Flash。"),
                        new Step("② 刷入 State 8",
                                "用顶部芯片「② 刷入」或点「下一步」进入第②步，点「刷入 State 8」并按提示输入大写 YES。App 会先只读备份七条白名单扇区到手机，再逐步写入并逐字节回读校验；全程约 1–4 分钟，期间不要拔线、断电或关机。已是 State 8 会安全退出，不写任何字节。"),
                        new Step("③ 冷启动",
                                "拔掉 USB / OTG 线，相机保持开机——不要先用电源开关关机；保持开机直接拆电池，静置 30 秒，再装回电池只拨电源开关正常开机（不要按服务模式三键）。开机后机背应显示 S9 闪光灯面板。"),
                        new Step("④ 写入 SD 卡（含删旧换新）",
                                "相机正常开机，菜单把 USB 模式设为「USB 大容量存储」并用数据线连手机。若手机看不到 U 盘，先看第④步的「服务模式检测」：显示 04DA:2370 / 04DA:FFFE 说明相机还在服务模式，点「退出服务模式（清除 0x9340）」，再按提示拔线 → 保持开机直接拆电池 30 秒 → 装回只拨电源开关正常开机，重新接 OTG 等到显示 04DA:2372 再往下做。确认灯 MAC（可回灯光页连灯自动填入，或手填 AA:BB:CC:DD:EE:FF）；首次写入点「选择 SD 卡目录并写入」，卡上已有旧文件要替换时点「更新 SD 卡文件（删旧换新）」，在文件选择器里选卡根目录——更新会先删掉旧的 S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG，再写入新版并逐文件回读校验。完成后在系统里「安全移除 / 弹出」，拔线再关机开机一次生效。"),
                        new Step("需要还原时",
                                "用顶部芯片「还原」进入：点「还原回原厂 State 0」并输入大写 UNINSTALL，App 会逐步擦回原厂 State 0 并回读校验；完成后同样按第③步冷启动。还原节点里还有「删除 SD 卡里的部署文件」：选 SD 卡根目录后只删除 S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG 三个现役部署文件，以及旧版自启包遗留的 S9PRMR.DAT（有才删）；照片和其它文件不动，删完先安全弹出再拔线。只写 SD 卡、不刷 Flash 时可跳过第②步与还原。")
                ));

        topic(body, "灯光控制", "导航「灯光」（先在 设置 › 模块 打开）",
                "请勿对着人眼或动物眼睛使用，也不要贴近面部",
                "自动测光按平板环境光推算亮度 / 亮灯时长 / 闪光节点（三根滑杆置灰）。\n"
                + "手动模式下可调这三项，或用「快闪 / 正常拍摄 / 极暗模式」预设，调完可「存为预设」。\n"
                + "「半按预亮」在「实验」卡片里（标注未验证）：默认关闭，每次进页需重新开启并点「确定开启」。\n"
                + "灯珠亮度超过 30% 时首次会弹出安全提醒。",
                steps(
                        new Step("打开模块并进入",
                                "先在 设置 › 模块 打开「闪光灯控制」，首页和导航才会出现灯光入口；点导航「灯光」或首页「灯光控制」进入。"),
                        new Step("扫描并连接灯",
                                "点「扫描」：先跑 6 秒 BLE 扫描，再切系统发现；期间按钮变成「终止扫描」，可随时停。结果里认成灯的排前面，其他蓝牙设备列在下方，整行点按或点右侧「连接」都能连。"),
                        new Step("选择测光方式",
                                "先选「手动 / 自动测光」。自动测光按平板环境光推算亮度、亮灯时长与闪光节点（三根滑杆置灰）；手动模式可自己拖三根滑杆。"),
                        new Step("调闪光与时序",
                                "手动模式可调这三项，或点「快闪 / 正常拍摄 / 极暗模式」预设快速套用；调好可点「存为预设」保存成自己的一套。"),
                        new Step("自检与实验功能",
                                "「自检」卡片里可测闪光、测快门或「走一遍」确认灯和相机都听话。「半按预亮」在「实验」卡片（标注未验证）：默认关，每次进页需重新打开并点「确定开启」。灯珠亮度超过 30% 首次会弹安全提醒。")
                ));

        topic(body, "本机相册", "导航「相册」", null,
                "相册展示的是 Pictures/LumixHub 等目录中的文件。",
                steps(
                        new Step("浏览本机照片",
                                "点底部导航「相册」，显示 Pictures/LumixHub 等目录里的本机照片，包括从相机下载的照片和截图。"),
                        new Step("打开照片详情",
                                "点一张照片进详情，可进入「专业调色」「人像精修」或「套用 LUT」；视频可直接在应用内播放。"),
                        new Step("删除与整理",
                                "在详情里删除照片会同步刷新相册；相机下载的原图与 JPG 会分别列出，按文件名与类型区分。")
                ));

        topic(body, "专业调色", "首页「专业调色」→ 选一张照片", null,
                "曲线控制点随工程保存，关闭重开后仍保留；也可用撤销 / 重做回退。\n"
                + "面板底部状态行显示「通道 · 控制点数 · 恒等 / 已调整」。\n"
                + "直方图与缩放状态在旋转屏幕后保留；编辑器里也能直接进「人像精修」。",
                steps(
                        new Step("选图进编辑器",
                                "点首页「专业调色」，先在应用内选一张照片进编辑器；画面始终可见，横屏控制栏在右、竖屏在下方。"),
                        new Step("选通道调曲线",
                                "切到「曲线」标签页，先点通道芯片选「RGB 主 / 红 R / 绿 G / 蓝 B」，再拖控制点；画面实时预览，松手后自动补一帧全分辨率。"),
                        new Step("加删控制点",
                                "在曲线空白处点一下加点，双击中间点删除；两端点只能上下拖，用来压黑场、提白场。「重置本通道」「全部重置」回到直线。"),
                        new Step("蒙版与其它标签",
                                "蒙版拖画面移动，右上白点改大小；其它调色项按标签页分组调整；直方图与缩放状态旋转后保留。"),
                        new Step("保存与继续修",
                                "曲线控制点随工程保存，关掉重开还在，撤销 / 重做可回退；编辑器里也能直接进「人像精修」。")
                ));

        topic(body, "LUT 与机身传输", "首页「LUT 与机身传输」", null,
                "「写入机身槽位」需要相机支持 REAL TIME LUT，写入后可在相机上直接选。详情页也可「删除本地 LUT」。",
                steps(
                        new Step("浏览 LUT 库",
                                "点首页「LUT 与机身传输」，列表包含官方 LUT 与本机 .cube 文件。"),
                        new Step("查看条目详情",
                                "点进任意条目，可「套照片」「写入机身槽位」或「删除本地 LUT」。"),
                        new Step("写入机身槽位",
                                "点「写入机身槽位」需要相机支持 REAL TIME LUT 并保持连接；写入后可在相机上直接选择该 LUT。"),
                        new Step("下载官方 LUT",
                                "官方条目可「下载并套到照片」或「只下载到本机库」，下载完成后同样可以套用到照片。")
                ));

        topic(body, "HDR 多帧合成", "首页「HDR 多帧合成」", null,
                "合成参数：S 曲线、锐化 USM、暗部锚定、细节回贴；下次合成时生效，「恢复默认配方」回到默认值。\n"
                + "需要同一场景的包围曝光连拍（如 -1 / 0 / +1 EV）；没识别到就检查是否同文件夹、同日期。\n"
                + "画面里有人或物体移动时，合成会自动抑制运动重影。",
                steps(
                        new Step("设置识别范围",
                                "点首页「HDR 多帧合成」，先选识别范围（文件夹或日期），页面会自动找出同一场景的包围曝光组。"),
                        new Step("选一组看预览",
                                "在组列表里点一组查看预览；需要同一场景的包围曝光连拍（如 -1 / 0 / +1 EV），没识别到就检查是否同文件夹、同日期。"),
                        new Step("调整合成参数",
                                "可调「S 曲线」「锐化 USM」「暗部锚定」「细节回贴」；参数下次合成时生效，改完再点合成，「恢复默认配方」可一键还原。"),
                        new Step("开始后台合成",
                                "点合成后任务在后台运行，页面顶部显示常驻进度；合完的组会打上已合成标记。画面里有人或物体移动时，合成会自动抑制运动重影。"),
                        new Step("从相机文件页进入",
                                "相机文件页顶部「手动合成 HDR」也能直接进入合成页；选中包围曝光照片可「合成所选」。")
                ));

        topic(body, "人像精修", "首页「人像精修」", null,
                "未检测到人脸时不会强行变形，避免画面失真。",
                steps(
                        new Step("选图进入",
                                "点首页「人像精修」，或从相册 / 编辑器里的照片进入；选一张有人脸的照片。"),
                        new Step("调磨皮与肤色",
                                "打开时默认「无效果」、预览是原图；拖动磨皮、肤色、瘦脸等滑杆，画面实时预览。"),
                        new Step("进阶功能",
                                "页面还有基础补光、AI 祛痘祛斑与 3D 光影重构：默认关闭 / 强度为 0，需要时再打开；AI 祛痘首次会按需下载模型（约 27 MB）。"),
                        new Step("换图与保存",
                                "未检测到人脸时不会强行变形；只有手动调参后才写回保存，换图或返回前可先看前后对比。")
                ));

        topic(body, "设置", "首页齿轮（宽屏在侧栏底部）", null,
                "关闭「闪光灯控制」后首页与导航不再显示灯光入口，修改后首页会重建一次。",
                steps(
                        new Step("进入设置",
                                "点首页右上角齿轮；宽屏在侧栏底部。"),
                        new Step("模块开关",
                                "「模块」里可以开关「闪光灯控制」；关掉后首页和导航不再显示灯光入口，修改后首页会重建一次。"),
                        new Step("操作与权限",
                                "「操作」里可设置音量键快门、悬浮快门权限等。"),
                        new Step("存储与关于",
                                "「存储」可查看下载位置、清缩略图缓存、清 HDR 已合成标记；「关于」里可查版本号、合成进度通知与开源许可。")
                ));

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
     * 一节：标题 + 入口（常驻）→ 安全提示（常驻）→ 点按展开的「一步一页」向导（做完一步手动点下一步）。
     */
    private void topic(LinearLayout body, String title, String entry, String safety, String help,
                       Step[] steps) {
        body.addView(Ui.sectionTitle(a, title));
        final LinearLayout card = Ui.card(a);

        final LinearLayout header = Ui.vbox(a);
        header.setClickable(true);
        header.setFocusable(true);
        LinearLayout head = Ui.hbox(a);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(a, title, 15, M3.ON_SURFACE, true),
                new LinearLayout.LayoutParams(0, -2, 1f));
        if (help != null && !help.isEmpty()) head.addView(Ui.helpBtn(a, title, help));
        header.addView(head, new LinearLayout.LayoutParams(-1, -2));

        if (entry != null && !entry.isEmpty()) {
            header.addView(Ui.caption(a, "入口：" + entry), Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        }
        if (safety != null && !safety.isEmpty()) {
            header.addView(Ui.text(a, safety, 12, Ui.toneColor(Ui.TONE_WARN), false),
                    Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        }
        final TextView hint = Ui.caption(a, "点按开始 · 共 " + steps.length + " 步 · 做完一步点下一步");
        header.addView(hint, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        card.addView(header, new LinearLayout.LayoutParams(-1, -2));

        final LinearLayout panel = Ui.vbox(a);
        panel.setVisibility(View.GONE);
        panel.setPadding(0, Ui.dp(a, Ui.S3), 0, 0);
        panel.addView(Ui.hairline(a), new LinearLayout.LayoutParams(-1, Math.max(1, Ui.dp(a, 1))));
        final TextView progress = Ui.caption(a, "");
        panel.addView(progress, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        final TextView stepTitle = Ui.text(a, "", 15, M3.ON_SURFACE, true);
        panel.addView(stepTitle, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        final TextView stepDetail = Ui.body(a, "");
        stepDetail.setLineSpacing(Ui.dp(a, 3), 1f);
        panel.addView(stepDetail, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        panel.addView(Ui.caption(a, "按自己的节奏来：看完一步点「下一步」，本教程不会检测或改动任何设置。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        final TextView btnPrev = Ui.button(a, "‹ 上一步", Ui.BTN_GHOST, null);
        final TextView btnNext = Ui.button(a, "下一步 ›", Ui.BTN_PRIMARY, null);
        LinearLayout row = Ui.hbox(a);
        row.addView(btnPrev, new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f));
        LinearLayout.LayoutParams nextLp = new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f);
        nextLp.leftMargin = Ui.dp(a, Ui.S3);
        row.addView(btnNext, nextLp);
        panel.addView(row, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        card.addView(panel, new LinearLayout.LayoutParams(-1, -2));

        final int[] idx = { 0 };
        final boolean[] open = { false };

        final Runnable render = new Runnable() {
            @Override public void run() {
                int n = steps.length;
                int i = idx[0];
                if (i < 0) i = 0;
                if (i >= n) i = n - 1;
                idx[0] = i;
                progress.setText("第 " + (i + 1) + " / " + n + " 步");
                stepTitle.setText(steps[i].title);
                stepDetail.setText(steps[i].detail);
                btnPrev.setEnabled(i > 0);
                btnPrev.setAlpha(i > 0 ? 1f : 0.35f);
                btnNext.setText(i == n - 1 ? "完成 ✓" : "下一步 ›");
            }
        };

        header.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                open[0] = !open[0];
                panel.setVisibility(open[0] ? View.VISIBLE : View.GONE);
                hint.setText(open[0] ? "点按收起 · 共 " + steps.length + " 步"
                        : "点按开始 · 共 " + steps.length + " 步 · 做完一步点下一步");
                if (open[0]) render.run();
                panel.requestLayout();
                card.requestLayout();
                body.requestLayout();
            }
        });

        btnPrev.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (idx[0] > 0) { idx[0]--; render.run(); }
            }
        });
        btnNext.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (idx[0] < steps.length - 1) {
                    idx[0]++;
                    render.run();
                } else {
                    // 最后一步：显示完成并收起；再次展开从第 1 步重看
                    open[0] = false;
                    panel.setVisibility(View.GONE);
                    hint.setText("已走完本节 ✓ · 点按可重看");
                    idx[0] = 0;
                    panel.requestLayout();
                    card.requestLayout();
                    body.requestLayout();
                }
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
