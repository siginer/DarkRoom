package com.fish.lumixhub;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.fish.BeautyPage;
import com.fish.HdrPage;
import com.fish.PhotoPicker;
import com.fish.lumixhub.lamp.Lamp;
import com.fish.lumixhub.wifi.CamBle;
import com.fish.lumixhub.wifi.LumixCam;
import com.fish.lumixhdr.HdrBoot;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * darkroom 首页（风格 B · 纯黑专业工作台）。
 *
 * 结构：
 *   宽屏（>=720dp）：左侧导航栏 + 右侧内容列
 *   窄屏：内容列 + 底部导航栏
 *   内容列：品牌头 → 相机状态 Hero → 设备状态 → 本机作品 → 专业创作网格 → 权限横幅 → 版本
 *
 * 约定（不要改）：
 *   - 所有子页面都挂在 android.R.id.content 上，是 root 的兄弟视图；
 *     root 的触摸闸门负责在有页面盖住时彻底不接收触摸。
 *   - 页面打开统一走 traceOpen()，它负责异常兜底与视图树取证。
 */
public class MainActivity extends Activity {

    private static MainActivity live;

    private FrameLayout root;
    private LinearLayout col;
    private ScrollView scroll;
    private NavItem[] navItems;

    // 相机 Hero
    private FrameLayout heroCard;
    private View heroDot;
    private TextView heroTitle;
    private TextView heroSub;
    private LinearLayout heroActions;
    private String heroKey = "";

    // 设备状态
    private LinearLayout deviceBox;
    private DeviceRow rowCam;
    private DeviceRow rowLamp;
    private DeviceRow rowTransfer;
    private String devKey = "";

    /** 横屏 Hero 卡里的配对步骤提示（已连接时隐藏） */
    private TextView heroHint;
    /** 横屏左栏的三个紧凑状态 chip（竖屏为 null） */
    private StatusChip chipCam, chipLamp, chipTransfer;
    /** 横屏首页上部的 bento（布局后按实测溢出量自校正高度） */
    private View bentoView;
    /** 横屏「本机相册」卡里的最近照片条 */
    private LinearLayout recentStrip;
    private android.widget.ImageView[] recentIvs;
    /** 已解码的最近照片缩略图（旋转重排直接复用） */
    private android.graphics.Bitmap[] recentThumbs;
    /** 缩略图对应的「最近一张」文件名：变了才重新解码（轮询 2.5s 一次，不能每次都解 5 张图） */
    private volatile String thumbsFor = "";
    /** 横屏「专业创作」卡片用紧凑档（图标 32dp / 标题 14sp / 内边距 S3） */
    private boolean moduleCompact;
    private static final int RECENT_N = 5;

    private TextView galleryCount;
    /** 本机相册卡片第三行：最近一张成片名（横屏右栏「最近照片」入口用） */
    private TextView galleryRecent;
    /** 传输队列卡片的读数 */
    private TextView transferQueueTxt;
    /** 最近一张成片名（后台线程写、UI 线程读） */
    private volatile String recentName = "";
    private boolean countBusy;

    // 旋转重排要用的基线：窗口尺寸 / 方向 / 当前导航选中项
    private int lastW;
    private int lastH;
    private int lastOrient = -1;
    private int navSel;
    /** 上一次算出来的滚动比例：某个方向内容一屏放得下时沿用它。 */
    private float lastScrollFrac;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private ExecutorService counter;
    private boolean polling;

    private final Runnable pollTick = new Runnable() {
        @Override public void run() {
            if (!polling) return;
            refreshDynamic();
            ui.postDelayed(this, 2500);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        com.fish.NativeRes.init(this);
        AppSettings.init(this);
        M3.init(this);
        Diag.init(this);
        applySystemBars();
        try { HdrBoot.start(this); } catch (Throwable ignored) { }
        // 不向偏好写入自动处理默认值：新装保持关闭，升级保留用户选择。
        live = this;
        counter = Executors.newSingleThreadExecutor();

        root = new FrameLayout(this) {
            /**
             * ★ 首页"触摸闸门"。
             *
             * <p>所有子页面都是挂在 content 上的**兄弟视图**，不是窗口、不是 Fragment。
             * 而 Android 的 {@code ViewGroup.dispatchTouchEvent} 在某个子视图返回
             * {@code false} 时会**继续派发给下一个兄弟**。页面根布局如果不是 clickable，
             * 它只会把落在自己控件上的触摸吃掉，空白处的 DOWN 一律返回 false ——
             * 于是事件穿透到下面的首页，命中那几张专业创作卡片。</p>
             *
             * <p>这里在首页自己的根上兜住：只要 content 里还有别的兄弟（任何页面/浮层），
             * 首页就彻底不接收触摸。</p>
             */
            @Override public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
                if (isCoveredByPage()) return true;   // 吃掉，既不响应也不让穿透
                return super.dispatchTouchEvent(ev);
            }
        };
        root.setBackgroundColor(M3.BG);
        setContentView(root);
        M3.installPageLayoutGuard(this, root);

        buildShell();
        lastW = Ui.screenWidthPx(this);
        lastH = Ui.screenHeightPx(this);
        lastOrient = getResources().getConfiguration().orientation;
        // 后台 / 锁屏遥控：媒体键走媒体会话，音量键靠音量变化识别；要不要接管它自己判断
        RemoteKeys.start(this);
        ensureNotificationPermission();
        refreshDynamic();
        startEntrance();
        // 冷启动才放开屏；进程被系统恢复（b != null）时不重复放
        if (b == null) Splash.show(this);
        // 无感连接：开了「记住这台设备」时，开屏结束后自动打开连接页并重连记住的相机（待在 onCreate 之后 post）
        try { WifiPage.autoConnectOnLaunch(this); } catch (Throwable ignored) { }
    }

    /** Android 13+ 不申请就收不到 HDR 后台合成进度通知；未授权时申请。 */
    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return;
        try {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 9103);
            }
        } catch (Throwable ignored) { }
    }

    @Override protected void onResume() {
        super.onResume();
        polling = true;
        ui.removeCallbacks(pollTick);
        ui.post(pollTick);
        selectNav(0);
        // 回到前台：如果后台还在自动合成，把常驻双进度条重新挂出来
        try {
            HdrBoot.setUiActivity(this);
            if (HdrBoot.batchActive()) com.fish.lumixhdr.MergeHud.attach(this);
        } catch (Throwable ignored) { }
        // 从别的界面回来时顺手清一遍透明残留页（它会让整个首页点不动）
        M3.sweepGhostPages(this);
    }

    @Override protected void onPause() {
        super.onPause();
        polling = false;
        ui.removeCallbacks(pollTick);
        try { VideoEditPage.onHostPause(); } catch (Throwable ignored) { }
        try { VideoPlayerPage.onHostPause(); } catch (Throwable ignored) { }
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        polling = false;
        ui.removeCallbacks(pollTick);
        if (counter != null) counter.shutdownNow();
        if (live == this) live = null;
        M3.clearAllRotatable();
    }

    /**
     * 屏幕旋转 / 窗口尺寸变化：**不重建 Activity**，就地重排。
     *
     * <p>manifest 已把 orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden|
     * keyboard|navigation|uiMode|density 全部声明为应用自己处理，系统不会再走 onCreate ——
     * 打开着的页面（正在调色的照片、正在下载的列表）连同状态一起保留。这里做两件事：
     * 首页外壳按新方向重建，然后让 content 里每一层页面自己就地重排。</p>
     *
     * <p>页面重排放在 {@code post} 里：{@code onConfigurationChanged} 回调那一刻窗口还没按
     * 新尺寸重新测量，页面按旧像素宽度算列数就会排错。</p>
     */
    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        try {
            applySystemBars();
            // uiMode / keyboardHidden / density 变化也会走到这里，但布局尺寸没变：
            // 只有窗口尺寸或方向真的变了才整套重排（否则接个键盘就把正在调色的页面重渲染一遍）。
            int w = Ui.screenWidthPx(this);
            int h = Ui.screenHeightPx(this);
            int o = newConfig != null ? newConfig.orientation : -1;
            if (w == lastW && h == lastH && o == lastOrient) return;
            lastW = w;
            lastH = h;
            lastOrient = o;
            rebuildShell();
            root.post(new Runnable() {
                @Override public void run() {
                    try {
                        M3.dispatchRotated(MainActivity.this);
                        Diag.log("ui", "旋转重排完成：宽屏=" + Ui.wide(MainActivity.this)
                                + " " + Ui.screenWidthPx(MainActivity.this)
                                + "x" + Ui.screenHeightPx(MainActivity.this));
                    } catch (Throwable t) {
                        Diag.log("ui", "旋转重排异常：" + t);
                    }
                }
            });
        } catch (Throwable t) {
            Diag.log("ui", "旋转处理异常：" + t);
        }
    }

    /** 当前滚动位置占可滚动范围的比例（0..1）。 */
    private float scrollFrac() {
        try {
            if (scroll == null) return lastScrollFrac;
            int max = scrollMax();
            // 内容一屏就放得下（max <= 0）时比例没有意义：保留上一次的有效比例，
            // 否则「横屏滚到底 → 转竖屏 → 转回横屏」会直接跳回顶部。
            if (max <= 0) return lastScrollFrac;
            float f = Math.max(0f, Math.min(1f, scroll.getScrollY() / (float) max));
            lastScrollFrac = f;
            return f;
        } catch (Throwable t) {
            return lastScrollFrac;
        }
    }

    /** 可滚动范围（px）。 */
    private int scrollMax() {
        try {
            if (scroll == null || scroll.getChildCount() == 0) return 0;
            return Math.max(0, scroll.getChildAt(0).getHeight() - scroll.getHeight());
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 旋转后按新方向重建首页外壳；已打开的页面与它们的 state 一律不动。 */
    private void rebuildShell() {
        if (root == null) return;
        try {
            final int keepNav = navSel;
            // ★ 按比例恢复滚动位置：两个方向内容高度不同，同一个像素 Y 会落到不同区块上
            final float keepFrac = scrollFrac();
            root.removeAllViews();
            // Hero 动作区要按新方向重排：清掉缓存键，refreshDynamic 会重建它
            heroKey = "";
            buildShell();
            // 外壳是新的：把导航选中项和滚动位置接回去，别让用户「旋转一下就回到顶部」
            selectNav(keepNav);
            if (scroll != null) {
                scroll.post(new Runnable() {
                    @Override public void run() {
                        try { scroll.scrollTo(0, (int) (keepFrac * scrollMax())); }
                        catch (Throwable ignored) { }
                    }
                });
            }
            refreshDynamic();
        } catch (Throwable t) {
            Diag.log("ui", "首页外壳重建失败：" + t);
        }
    }

    /** 供相册 / 编辑器等子页关闭后刷新首页状态。 */
    public static void refreshHome() {
        final MainActivity a = live;
        if (a == null) return;
        a.runOnUiThread(new Runnable() {
            @Override public void run() { a.refreshDynamic(); }
        });
    }

    // ---------------- 系统栏 ----------------

    private void applySystemBars() {
        try {
            getWindow().setStatusBarColor(M3.BG);
            getWindow().setNavigationBarColor(M3.BG);
            // 固定暗色工作台：状态栏图标保持浅色，绝不加 LIGHT_STATUS_BAR
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        } catch (Throwable ignored) { }
    }

    // ---------------- 外壳：导航 + 内容 ----------------

    private void buildShell() {
        boolean wide = Ui.wide(this);
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(shell, new FrameLayout.LayoutParams(-1, -1));

        if (wide) shell.addView(buildRail(), new LinearLayout.LayoutParams(Ui.dp(this, 88), -1));

        FrameLayout main = new FrameLayout(this);
        shell.addView(main, new LinearLayout.LayoutParams(0, -1, 1f));

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        main.addView(scroll, new FrameLayout.LayoutParams(-1, -1));

        col = Ui.vbox(this);
        int pad = Ui.dp(this, wide ? Ui.S6 : Ui.S4);
        int bottom = wide ? Ui.dp(this, Ui.S7) : Ui.dp(this, 96);
        col.setPadding(pad, M3.statusBarInset(this) + Ui.dp(this, Ui.S4), pad, bottom);
        // 首页是 bento 仪表盘，不是正文列：横屏要铺满整行宽，这里不套 contentMaxWidth
        scroll.addView(col, new ScrollView.LayoutParams(-1, -2));

        buildContent();

        if (!wide) buildBottomNav(main);
    }

    /** 宽屏左侧导航栏。 */
    private View buildRail() {
        LinearLayout rail = Ui.vbox(this);
        rail.setBackgroundColor(M3.SURFACE);
        rail.setPadding(0, M3.statusBarInset(this), 0, Ui.dp(this, Ui.S3));

        // 品牌标：darkroom 光圈（与图标 / 开屏同一套几何）
        BrandMark logo = new BrandMark(this);
        logo.ringScale(0.34f);
        LinearLayout logoWrap = Ui.vbox(this);
        logoWrap.setGravity(Gravity.CENTER_HORIZONTAL);
        logoWrap.addView(logo, new LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 40)));
        rail.addView(logoWrap, Ui.lpMargin(this, -1, -2, 0, Ui.S4, 0, Ui.S5));

        // 矮窗口（横屏手机/折叠屏半折）下导航项不能被裁掉：中间这块放进可滚动容器
        ScrollView navScroll = new ScrollView(this);
        navScroll.setVerticalScrollBarEnabled(false);
        navScroll.setClipToPadding(false);
        navScroll.setFillViewport(true);
        LinearLayout items = Ui.vbox(this);
        items.setGravity(Gravity.CENTER_HORIZONTAL);
        navScroll.addView(items, new ScrollView.LayoutParams(-1, -2));
        rail.addView(navScroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        navItems = buildNavItems();
        for (int i = 0; i < navItems.length; i++) {
            items.addView(navItems[i].view, new LinearLayout.LayoutParams(-1, Ui.dp(this, 68)));
        }

        LinearLayout foot = Ui.vbox(this);
        foot.setGravity(Gravity.CENTER_HORIZONTAL);
        foot.addView(Ui.iconButton(this, M3Icon.SETTINGS, M3.ON_SURFACE_VARIANT,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { SettingsPage.open(MainActivity.this); }
                }), new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
        rail.addView(foot, new LinearLayout.LayoutParams(-1, -2));

        // 右边缘 1dp 分隔线
        View edge = new View(this);
        edge.setBackgroundColor(M3.OUTLINE_VARIANT);
        FrameLayout wrap = new FrameLayout(this);
        wrap.addView(rail, new FrameLayout.LayoutParams(-1, -1));
        wrap.addView(edge, new FrameLayout.LayoutParams(Math.max(1, Ui.dp(this, 1)), -1, Gravity.END));
        selectNav(0);
        return wrap;
    }

    /** 窄屏底部导航栏。 */
    private void buildBottomNav(FrameLayout main) {
        int h = Ui.dp(this, 64);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(M3.SURFACE);
        main.addView(bar, new FrameLayout.LayoutParams(-1, h, Gravity.BOTTOM));

        View divider = new View(this);
        divider.setBackgroundColor(M3.OUTLINE_VARIANT);
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(-1, Math.max(1, Ui.dp(this, 1)), Gravity.BOTTOM);
        dlp.bottomMargin = h;
        main.addView(divider, dlp);

        navItems = buildNavItems();
        for (int i = 0; i < navItems.length; i++) {
            bar.addView(navItems[i].view, new LinearLayout.LayoutParams(0, -1, 1f));
        }
        selectNav(0);
    }

    private NavItem[] buildNavItems() {
        List<NavItem> list = new ArrayList<NavItem>();
        list.add(new NavItem("工作台", M3Icon.HOME, null));
        list.add(new NavItem("相册", M3Icon.PHOTO, "gallery"));
        list.add(new NavItem("相机", M3Icon.CAMERA, "camera"));
        if (AppSettings.flashEnabled()) list.add(new NavItem("灯光", M3Icon.BOLT, "lamp"));
        list.add(new NavItem("教程", M3Icon.BOOK, "guide"));
        NavItem[] arr = list.toArray(new NavItem[0]);
        for (int i = 0; i < arr.length; i++) {
            final int idx = i;
            // ★ 按目标分发，不按下标：灯光入口是条件出现的，下标会错位
            final String target = arr[i].target;
            arr[i].view.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (target == null) { selectNav(0); return; }
                    // ★ 先清掉可能残留的透明僵死页面：它压在界面上会把点击全吃掉，
                    //   表现就是「所有功能都点不开」。清完再开页面。
                    M3.sweepGhostPages(MainActivity.this);
                    selectNav(idx);
                    Diag.log("nav", "点击导航：" + idx);
                    if ("gallery".equals(target)) GalleryPage.open(MainActivity.this);
                    else if ("camera".equals(target)) WifiPage.open(MainActivity.this);
                    else if ("lamp".equals(target)) LampPage.open(MainActivity.this);
                    else if ("guide".equals(target)) GuidePage.open(MainActivity.this);
                }
            });
        }
        return arr;
    }

    private final class NavItem {
        final LinearLayout view;
        final View indicator;
        final M3Icon icon;
        final TextView label;
        /** 点击后要开的页面；null = 工作台本身（只切选中态）。 */
        final String target;

        NavItem(String text, int type, String target) {
            this.target = target;
            view = new LinearLayout(MainActivity.this);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setGravity(Gravity.CENTER);
            view.setClickable(true);
            view.setFocusable(true);

            FrameLayout box = new FrameLayout(MainActivity.this);
            indicator = new View(MainActivity.this);
            // 选中态用安全灯红的容器色：导航是品牌时刻，全应用只有这里和 logo 用红色
            indicator.setBackground(Ui.bg(MainActivity.this, M3.SAFELIGHT_CONTAINER, Ui.R_BTN));
            indicator.setAlpha(0f);
            box.addView(indicator, new FrameLayout.LayoutParams(
                    Ui.dp(MainActivity.this, 48), Ui.dp(MainActivity.this, 28), Gravity.CENTER));
            icon = new M3Icon(MainActivity.this, type);
            icon.setColor(M3.ON_SURFACE_VARIANT);
            box.addView(icon, new FrameLayout.LayoutParams(
                    Ui.dp(MainActivity.this, 22), Ui.dp(MainActivity.this, 22), Gravity.CENTER));
            view.addView(box, new LinearLayout.LayoutParams(-1, Ui.dp(MainActivity.this, 32)));

            label = Ui.text(MainActivity.this, text, 11, M3.ON_SURFACE_VARIANT, false);
            view.addView(label, Ui.lpMargin(MainActivity.this, -2, -2, 0, 3, 0, 0));
        }

        void setSelected(boolean on) {
            M3Motion.navIndicator(indicator, on);
            icon.setColor(on ? M3.ON_SURFACE : M3.ON_SURFACE_VARIANT);
            label.setTextColor(on ? M3.ON_SURFACE : M3.ON_SURFACE_VARIANT);
            label.setTypeface(Typeface.create("sans-serif",
                    on ? Typeface.BOLD : Typeface.NORMAL));
        }
    }

    private void selectNav(int idx) {
        navSel = idx;
        if (navItems == null) return;
        for (int i = 0; i < navItems.length; i++) navItems[i].setSelected(i == idx);
    }

    // ---------------- 首页内容 ----------------

    private void buildContent() {
        // 每次重建都从头来：旧视图里的引用不能带到新布局里
        recentStrip = null;
        bentoView = null;
        recentIvs = new android.widget.ImageView[RECENT_N];
        heroHint = null;
        chipCam = null; chipLamp = null; chipTransfer = null;
        rowCam = null; rowLamp = null; rowTransfer = null;
        deviceBox = null;

        // ---- 标题区：压成一行（品牌标 + 工作台 + 副标题），高度让给内容 ----
        col.addView(buildHeaderRow(), Ui.lpMargin(this, -1, -2, 0, 0, 0, Ui.S3));

        if (Ui.sideMode(this)) buildHomeLandscape();
        else buildHomePortrait();

        // ---- 权限警示（已授权则不占空间）----
        if (!hasAllFiles()) {
            col.addView(buildPermissionBanner(), Ui.lpMargin(this, -1, -2, 0, Ui.S5, 0, 0));
        }

        String verName = "";
        try { verName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Throwable ignored) { }
        TextView ver = Ui.text(this, M3.BRAND + " " + verName + " · " + M3.BRAND_CN + "工作台",
                11, M3.TEXT_3, false);
        col.addView(ver, Ui.lpMargin(this, -1, -2, 0, Ui.S6, 0, 0));

        applyRecentThumbs();
    }

    /** 标题区压成一行：品牌标 + 工作台 + 副标题（横屏原来三行太散太高）。 */
    private View buildHeaderRow() {
        LinearLayout head = Ui.hbox(this);
        final boolean wide = Ui.wide(this);

        // 左侧这一串装进一个吃满剩余宽度的容器：窄屏（手机竖屏）右端还要留给设置按钮。
        // 全部平铺在 head 里时总宽约 420dp，超过手机竖屏约 328dp 的可用宽度，
        // 排在最后的设置按钮会被挤出可视区——0.5.64 手机竖屏看不到设置入口就是这个原因。
        LinearLayout left = Ui.hbox(this);
        BrandMark mark = new BrandMark(this);
        mark.ringScale(0.34f);
        left.addView(mark, Ui.lpMargin(this, Ui.dp(this, 22), Ui.dp(this, 22), 0, 0, Ui.S2, 0));
        // 字标与开屏共用同一套几何（D / R 用安全灯红）
        Wordmark word = new Wordmark(this).size(15f).tracking(0.06f).light(false);
        left.addView(word, new LinearLayout.LayoutParams(-2, -2));
        left.addView(Ui.label(this, M3.BRAND_CN), Ui.lpMargin(this, -2, -2, Ui.S2, 0, 0, 0));
        left.addView(Ui.vline(this, 14), Ui.lpMargin(this, Math.max(1, Ui.dp(this, 1)),
                Ui.dp(this, 14), Ui.S3, 0, Ui.S3, 0));
        left.addView(Ui.text(this, "工作台", 17, M3.ON_SURFACE, true), Ui.lp(-2, -2));
        // 副标题是装饰信息，只有宽屏（≥600dp，Ui.wide）放得下；窄屏硬放会把设置按钮顶出屏幕，竖屏直接省略
        if (wide) {
            left.addView(Ui.caption(this, "松下相机 · 拍摄、传输与精修"),
                    Ui.lpMargin(this, -2, -2, Ui.S2, 0, 0, 0));
        }
        head.addView(left, new LinearLayout.LayoutParams(0, -2, 1f));

        if (!wide) {
            head.addView(Ui.iconButton(this, M3Icon.SETTINGS, M3.ON_SURFACE_VARIANT,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) { SettingsPage.open(MainActivity.this); }
                    }), new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        }
        return head;
    }

    /**
     * 横屏首页：上部 bento（左 Hero + 状态 chip 行 / 右 本机相册 + 传输队列），
     * 下方全宽铺「专业创作」。
     *
     * <p>bento 的高度按「一屏刚好装下」反算：不出垂直滚动条、不留左空右挤、末行不孤卡。</p>
     */
    private void buildHomeLandscape() {
        final int tileH = Ui.dp(this, 128);
        final int rows = 2;                                   // 4 + 3 两行
        final int gridH = rows * tileH + (rows - 1) * Ui.dp(this, Ui.S3);
        final int fixed = M3.statusBarInset(this) + Ui.dp(this, Ui.S4)   // 顶部内边距
                + Ui.dp(this, 36) + Ui.dp(this, Ui.S3)                   // 标题行 + 间距
                + Ui.dp(this, Ui.S4)                                     // bento 上间距
                + Ui.dp(this, Ui.S6 + 14 + Ui.S3)                        // 「专业创作」分组标题
                + gridH
                + (hasAllFiles() ? 0 : Ui.dp(this, Ui.S5 + 72))          // 权限横幅（通常没有）
                + Ui.dp(this, Ui.S6 + 16)                                // 版本行
                + Ui.dp(this, Ui.S7);                                    // 底部内边距
        int bentoH = Ui.screenHeightPx(this) - fixed;
        bentoH = Math.max(Ui.dp(this, 200), Math.min(Ui.dp(this, 360), bentoH));

        LinearLayout bento = new LinearLayout(this);
        bento.setOrientation(LinearLayout.HORIZONTAL);
        bento.setGravity(Gravity.TOP);

        // 左 42%：Hero 卡（吃满高度）+ 一行紧凑状态 chip（代替原来整张「设备」卡）
        LinearLayout left = Ui.vbox(this);
        heroCard = buildHeroCard(true);
        left.addView(heroCard, new LinearLayout.LayoutParams(-1, 0, 1f));
        left.addView(buildStatusChips(), Ui.lpMargin(this, -1, Ui.dp(this, 44), 0, Ui.S2, 0, 0));

        // 右 58%：本机相册（带最近照片条）+ 传输队列紧凑一行
        LinearLayout right = Ui.vbox(this);
        right.addView(buildGalleryCard(true), new LinearLayout.LayoutParams(-1, 0, 1f));
        right.addView(buildTransferCard(true), Ui.lpMargin(this, -1, Ui.dp(this, 44), 0, Ui.S2, 0, 0));

        // ★ 两栏高度必须跟着 bento 走（MATCH_PARENT）：bento 高度会被下面的实测校正改，
        //   写死 bentoH 的话 bento 一缩、两栏还按原高度排，chip 行就被裁掉一半。
        bento.addView(left, new LinearLayout.LayoutParams(0, -1, 0.42f));
        bento.addView(right, Ui.lpMargin(this, 0, -1, Ui.S4, 0, 0, 0));
        ((LinearLayout.LayoutParams) right.getLayoutParams()).weight = 0.58f;
        col.addView(bento, Ui.lpMargin(this, -1, bentoH, 0, Ui.S4, 0, 0));
        bentoView = bento;
        // ★ 手算的固定部分必然差几 dp：布局稳定后按实测溢出量校正。
        //   否则「差一点点就一屏」会留下一条滚动条、手一滑整页就上移 —— 这正是用户报的问题。
        //   挂在布局变化上持续校正（缩略图 / 配对提示晚到会再改高度）；只减不增，减到不溢出为止。
        col.post(new Runnable() { @Override public void run() { fitBentoHeight(); } });
        col.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                    int ol, int ot, int or, int ob) {
                if (b != ob) fitBentoHeight();
            }
        });

        col.addView(Ui.sectionTitle(this, "专业创作"));
        col.addView(buildModuleGrid(true, tileH));
    }

    /**
     * 按实测溢出量把 bento 缩到刚好一屏：只减不增，缩到下限还溢出就认了。
     *
     * <p>缩高由 Hero 卡 / 相册卡的 weight 1 吸收，底部的状态 chip 行与传输队列卡是固定高度，
     * 永远完整可见（两栏已改成 MATCH_PARENT，跟着 bento 走）。</p>
     */
    private void fitBentoHeight() {
        try {
            if (bentoView == null || scroll == null) return;
            int over = col.getHeight() - scroll.getHeight();
            if (over <= 0) return;
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) bentoView.getLayoutParams();
            int nh = Math.max(Ui.dp(this, 200), lp.height - over - Ui.dp(this, 4));
            if (nh != lp.height) {
                lp.height = nh;
                bentoView.setLayoutParams(lp);
            }
        } catch (Throwable ignored) { }
    }

    /** 竖屏首页：保持原有单列结构（Hero → 设备卡 → 本机作品 → 专业创作）。 */
    private void buildHomePortrait() {
        heroCard = buildHeroCard(false);
        col.addView(heroCard, Ui.lpMargin(this, -1, -2, 0, Ui.S4, 0, 0));

        col.addView(Ui.sectionTitle(this, "设备"));
        deviceBox = Ui.card(this);
        rowCam = new DeviceRow(M3Icon.CAMERA, "相机", new View.OnClickListener() {
            @Override public void onClick(View v) { traceOpen("相机连接", new Runnable() {
                @Override public void run() { WifiPage.open(MainActivity.this); }
            }); }
        });
        rowLamp = new DeviceRow(M3Icon.BOLT, "闪光灯", new View.OnClickListener() {
            @Override public void onClick(View v) { traceOpen("灯光控制", new Runnable() {
                @Override public void run() { LampPage.open(MainActivity.this); }
            }); }
        });
        rowTransfer = new DeviceRow(M3Icon.DOWNLOAD, "传输", new View.OnClickListener() {
            @Override public void onClick(View v) { traceOpen("相机文件", new Runnable() {
                @Override public void run() { CameraFilesPage.open(MainActivity.this); }
            }); }
        });
        deviceBox.addView(rowCam.view, new LinearLayout.LayoutParams(-1, -2));
        deviceBox.addView(Ui.hairline(this));
        deviceBox.addView(rowLamp.view, new LinearLayout.LayoutParams(-1, -2));
        deviceBox.addView(Ui.hairline(this));
        deviceBox.addView(rowTransfer.view, new LinearLayout.LayoutParams(-1, -2));
        rowLamp.view.setVisibility(AppSettings.flashEnabled() ? View.VISIBLE : View.GONE);
        col.addView(deviceBox);

        col.addView(Ui.sectionTitle(this, "本机作品"));
        col.addView(buildGalleryCard(false), new LinearLayout.LayoutParams(-1, -2));
        col.addView(buildTransferCard(false), Ui.lpMargin(this, -1, -2, 0, Ui.S3, 0, 0));

        col.addView(Ui.sectionTitle(this, "专业创作"));
        col.addView(buildModuleGrid(false, Ui.dp(this, 148)));
    }

    /** 横屏左栏：一行紧凑状态 chip（相机 / 闪光灯 / 传输），可点进对应页。 */
    private View buildStatusChips() {
        LinearLayout row = Ui.hbox(this);
        chipCam = new StatusChip("相机", new View.OnClickListener() {
            @Override public void onClick(View v) { traceOpen("相机连接", new Runnable() {
                @Override public void run() { WifiPage.open(MainActivity.this); }
            }); }
        });
        chipLamp = new StatusChip("闪光灯", new View.OnClickListener() {
            @Override public void onClick(View v) { traceOpen("灯光控制", new Runnable() {
                @Override public void run() { LampPage.open(MainActivity.this); }
            }); }
        });
        chipTransfer = new StatusChip("传输", new View.OnClickListener() {
            @Override public void onClick(View v) { traceOpen("相机文件", new Runnable() {
                @Override public void run() { CameraFilesPage.open(MainActivity.this); }
            }); }
        });
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(0, Ui.dp(this, 44), 1f);
        row.addView(chipCam.view, l1);
        LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(0, Ui.dp(this, 44), 1f);
        l2.leftMargin = Ui.dp(this, Ui.S2);
        row.addView(chipLamp.view, l2);
        LinearLayout.LayoutParams l3 = new LinearLayout.LayoutParams(0, Ui.dp(this, 44), 1f);
        l3.leftMargin = Ui.dp(this, Ui.S2);
        row.addView(chipTransfer.view, l3);
        chipLamp.view.setVisibility(AppSettings.flashEnabled() ? View.VISIBLE : View.GONE);
        return row;
    }

    /** 紧凑状态 chip：状态点 + 名称 + 读数（横向一行，44dp）。 */
    private final class StatusChip {
        final LinearLayout view;
        private final View dot;
        private final TextView value;

        StatusChip(String name, View.OnClickListener click) {
            view = Ui.clickCard(MainActivity.this, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3, click);
            view.setOrientation(LinearLayout.HORIZONTAL);
            view.setGravity(Gravity.CENTER_VERTICAL);
            dot = Ui.dot(MainActivity.this, Ui.TONE_NEUTRAL, 7);
            view.addView(dot, Ui.lpMargin(MainActivity.this, Ui.dp(MainActivity.this, 7),
                    Ui.dp(MainActivity.this, 7), 0, 0, Ui.S2, 0));
            view.addView(Ui.text(MainActivity.this, name, 13, M3.ON_SURFACE, false), Ui.lp(-2, -2));
            value = Ui.oneLine(Ui.text(MainActivity.this, "—", 12, M3.ON_SURFACE_VARIANT, false));
            value.setGravity(Gravity.END);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(0, -2, 1f);
            vlp.leftMargin = Ui.dp(MainActivity.this, Ui.S2);
            view.addView(value, vlp);
        }

        void set(int tone, String text) {
            GradientDrawableHolder.recolor(dot, Ui.toneColor(tone));
            value.setText(text);
        }
    }

    /** 最近照片缩略图解码（后台线程调用）：只解 JPG / JPEG，长边压到 320px 以内。 */
    private android.graphics.Bitmap[] loadRecentThumbs() {
        android.graphics.Bitmap[] out = new android.graphics.Bitmap[RECENT_N];
        try {
            File dir = LumixCam.defaultDir();
            File[] fs = dir == null ? null : dir.listFiles();
            if (fs == null) return out;
            List<File> jpgs = new ArrayList<File>();
            for (File f : fs) {
                if (f == null || !f.isFile() || f.length() < 4096) continue;
                String n = f.getName().toLowerCase(Locale.US);
                if (n.endsWith(".jpg") || n.endsWith(".jpeg")) jpgs.add(f);
            }
            java.util.Collections.sort(jpgs, new java.util.Comparator<File>() {
                @Override public int compare(File a, File b) {
                    return b.lastModified() == a.lastModified() ? 0
                            : (b.lastModified() > a.lastModified() ? 1 : -1);
                }
            });
            for (int i = 0; i < jpgs.size() && i < RECENT_N; i++) {
                try {
                    String path = jpgs.get(i).getAbsolutePath();
                    android.graphics.BitmapFactory.Options o =
                            new android.graphics.BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    android.graphics.BitmapFactory.decodeFile(path, o);
                    int side = Math.max(o.outWidth, o.outHeight);
                    int sample = 1;
                    while (side / sample > 320) sample *= 2;
                    android.graphics.BitmapFactory.Options o2 =
                            new android.graphics.BitmapFactory.Options();
                    o2.inSampleSize = sample;
                    out[i] = android.graphics.BitmapFactory.decodeFile(path, o2);
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        return out;
    }

    /** 把缓存的最近照片缩略图贴回当前视图（旋转重排后直接复用，不用重新解码）。 */
    private void applyRecentThumbs() {
        try {
            if (recentStrip == null || recentIvs == null) return;
            boolean any = false;
            for (int i = 0; i < recentIvs.length; i++) {
                android.widget.ImageView iv = recentIvs[i];
                if (iv == null) continue;
                android.graphics.Bitmap b = recentThumbs != null && i < recentThumbs.length
                        ? recentThumbs[i] : null;
                if (b != null && !b.isRecycled()) {
                    iv.setImageBitmap(b);
                    any = true;
                }
            }
            recentStrip.setVisibility(any ? View.VISIBLE : View.GONE);
        } catch (Throwable ignored) { }
    }

    private FrameLayout buildHeroCard(boolean fill) {
        final FrameLayout card = Ui.clickFrame(this, M3.SURFACE_CONTAINER, Ui.R_XL, Ui.S5,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { traceOpen("相机连接", new Runnable() {
                        @Override public void run() { WifiPage.open(MainActivity.this); }
                    }); }
                });

        // 暗房光圈水印：画进卡片背景（不是子视图）。
        // ★ 208dp 的子视图会把卡片高度撑到 247dp，而内容只有约 110dp，底部会留一大片空白；
        //   画进背景就完全不参与测量，卡片高度只由内容决定，超出圆角的部分由 clipToOutline 裁掉。
        float radius = Ui.dp(this, Ui.R_XL);
        android.graphics.drawable.GradientDrawable mask = new android.graphics.drawable.GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(radius);
        if (fill) {
            // 横屏 bento：这张卡只占左栏，右边没有大片空白可填，
            // 那张占 40% 面积的装饰光圈图不再画（它不含任何信息）。
            card.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(M3.stateLayer(M3.ON_SURFACE)),
                    Ui.bg(this, M3.SURFACE_CONTAINER, Ui.R_XL), mask));
        } else {
            card.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(M3.stateLayer(M3.ON_SURFACE)),
                    new HeroBg(radius, Ui.dp(this, 208), Math.max(1, Ui.dp(this, 1))), mask));
        }

        LinearLayout box = Ui.vbox(this);
        if (fill) {
            // 横屏：内容垂直居中，卡片高度由 bento 反算，空白均分而不是全堆在下面
            box.setGravity(Gravity.CENTER_VERTICAL);
            card.addView(box, new FrameLayout.LayoutParams(-1, -1));
        } else {
            card.addView(box, new FrameLayout.LayoutParams(-1, -2));
        }

        LinearLayout top = Ui.hbox(this);
        heroDot = Ui.dot(this, Ui.TONE_NEUTRAL, 9);
        top.addView(heroDot, Ui.lpMargin(this, Ui.dp(this, 9), Ui.dp(this, 9), 0, 0, Ui.S3, 0));
        heroTitle = Ui.oneLine(Ui.text(this, "未连接相机", 20, M3.ON_SURFACE, true));
        top.addView(heroTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        M3Icon chev = new M3Icon(this, M3Icon.CHEVRON);
        chev.setColor(M3.TEXT_3);
        top.addView(chev, new LinearLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20)));
        box.addView(top, new LinearLayout.LayoutParams(-1, -2));

        heroSub = Ui.text(this, "", 13, M3.ON_SURFACE_VARIANT, false);
        box.addView(heroSub, Ui.lpMargin(this, -1, -2, 0, Ui.S2, 0, 0));

        heroActions = Ui.hbox(this);
        box.addView(heroActions, Ui.lpMargin(this, -1, -2, 0, Ui.S4, 0, 0));

        if (fill) {
            // 未连接时给一句真实有用的配对步骤（不是装饰图）
            heroHint = Ui.text(this, "", 12, M3.TEXT_3, false);
            heroHint.setLineSpacing(Ui.dp(this, 3), 1f);
            box.addView(heroHint, Ui.lpMargin(this, -1, -2, 0, Ui.S4, 0, 0));
        }
        return card;
    }

    private View buildGalleryCard(boolean withStrip) {
        LinearLayout card = Ui.clickCard(this, M3.SURFACE_CONTAINER, Ui.R_L, Ui.S4,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        Diag.log("nav", "点击 本机相册卡片");
                        GalleryPage.open(MainActivity.this, v);
                    }
                });
        if (withStrip) {
            // 横屏：标题行 + 最近照片条（条吃满卡片剩余高度，不再是「只有两行字」的空卡）
            LinearLayout top = Ui.hbox(this);
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.addView(Ui.iconCircle(this, M3.SURFACE_CONTAINER_HIGHEST, M3.ON_SURFACE,
                            M3Icon.PHOTO, 32),
                    new LinearLayout.LayoutParams(Ui.dp(this, 32), Ui.dp(this, 32)));
            LinearLayout c = Ui.vbox(this);
            c.addView(Ui.text(this, "本机相册", 15, M3.ON_SURFACE, true),
                    new LinearLayout.LayoutParams(-1, -2));
            galleryCount = Ui.text(this, "正在统计…", 12, M3.ON_SURFACE_VARIANT, false);
            c.addView(galleryCount, Ui.lpMargin(this, -1, -2, 0, 2, 0, 0));
            galleryRecent = Ui.oneLine(Ui.text(this, "", 11, M3.TEXT_3, false));
            c.addView(galleryRecent, Ui.lpMargin(this, -1, -2, 0, 2, 0, 0));
            top.addView(c, Ui.lpMargin(this, 0, -2, Ui.S3, 0, 0, 0));
            ((LinearLayout.LayoutParams) c.getLayoutParams()).weight = 1f;
            M3Icon chev = new M3Icon(this, M3Icon.CHEVRON);
            chev.setColor(M3.TEXT_3);
            top.addView(chev, new LinearLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20)));
            card.addView(top, new LinearLayout.LayoutParams(-1, -2));

            recentStrip = Ui.hbox(this);
            recentStrip.setGravity(Gravity.TOP);
            recentStrip.setVisibility(View.GONE);
            for (int i = 0; i < RECENT_N; i++) {
                FrameLayout cell = new FrameLayout(this);
                cell.setClipToOutline(true);
                cell.setBackground(Ui.bg(this, M3.SURFACE_CONTAINER_HIGHEST, Ui.R_S));
                android.widget.ImageView iv = new android.widget.ImageView(this);
                iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
                cell.addView(iv, new FrameLayout.LayoutParams(-1, -1));
                if (recentIvs != null && i < recentIvs.length) recentIvs[i] = iv;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1f);
                if (i > 0) lp.leftMargin = Ui.dp(this, Ui.S2);
                recentStrip.addView(cell, lp);
            }
            LinearLayout.LayoutParams slp = Ui.lpMargin(this, -1, 0, 0, Ui.S3, 0, 0);
            slp.weight = 1f;
            card.addView(recentStrip, slp);
            return card;
        }
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);

        card.addView(Ui.iconCircle(this, M3.SURFACE_CONTAINER_HIGHEST, M3.ON_SURFACE, M3Icon.PHOTO, 44),
                new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));

        LinearLayout c = Ui.vbox(this);
        c.addView(Ui.text(this, "本机相册", 16, M3.ON_SURFACE, true), new LinearLayout.LayoutParams(-1, -2));
        galleryCount = Ui.text(this, "正在统计…", 12, M3.ON_SURFACE_VARIANT, false);
        c.addView(galleryCount, Ui.lpMargin(this, -1, -2, 0, 3, 0, 0));
        galleryRecent = Ui.oneLine(Ui.text(this, "", 12, M3.TEXT_3, false));
        c.addView(galleryRecent, Ui.lpMargin(this, -1, -2, 0, 2, 0, 0));
        card.addView(c, Ui.lpMargin(this, 0, -2, Ui.S3, 0, 0, 0));
        ((LinearLayout.LayoutParams) c.getLayoutParams()).weight = 1f;

        M3Icon chev = new M3Icon(this, M3Icon.CHEVRON);
        chev.setColor(M3.TEXT_3);
        card.addView(chev, new LinearLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20)));
        return card;
    }

    /** 传输队列卡：横屏右栏里与「最近照片」并列，传输状态一眼可见。 */
    private View buildTransferCard(boolean compact) {
        LinearLayout card = Ui.clickCard(this, M3.SURFACE_CONTAINER,
                compact ? Ui.R_M : Ui.R_L, compact ? Ui.S3 : Ui.S4,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { traceOpen("相机文件", new Runnable() {
                        @Override public void run() { CameraFilesPage.open(MainActivity.this); }
                    }); }
                });
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        if (compact) {
            // 横屏：空态压成紧凑一行（原来一张整高卡只写「空闲」两个字）
            card.setMinimumHeight(Ui.dp(this, 44));
            card.addView(Ui.iconCircle(this, M3.SURFACE_CONTAINER_HIGHEST, M3.ON_SURFACE,
                            M3Icon.DOWNLOAD, 28),
                    new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28)));
            card.addView(Ui.text(this, "传输队列", 14, M3.ON_SURFACE, true),
                    Ui.lpMargin(this, -2, -2, Ui.S2, 0, 0, 0));
            transferQueueTxt = Ui.oneLine(Ui.text(this, "空闲", 12, M3.ON_SURFACE_VARIANT, false));
            transferQueueTxt.setGravity(Gravity.END);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(0, -2, 1f);
            vlp.leftMargin = Ui.dp(this, Ui.S2);
            card.addView(transferQueueTxt, vlp);
            M3Icon chev = new M3Icon(this, M3Icon.CHEVRON);
            chev.setColor(M3.TEXT_3);
            card.addView(chev, new LinearLayout.LayoutParams(Ui.dp(this, 18), Ui.dp(this, 18)));
            return card;
        }

        card.addView(Ui.iconCircle(this, M3.SURFACE_CONTAINER_HIGHEST, M3.ON_SURFACE, M3Icon.DOWNLOAD, 44),
                new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));

        LinearLayout c = Ui.vbox(this);
        c.addView(Ui.text(this, "传输队列", 16, M3.ON_SURFACE, true), new LinearLayout.LayoutParams(-1, -2));
        transferQueueTxt = Ui.text(this, "空闲", 12, M3.ON_SURFACE_VARIANT, false);
        c.addView(transferQueueTxt, Ui.lpMargin(this, -1, -2, 0, 3, 0, 0));
        card.addView(c, Ui.lpMargin(this, 0, -2, Ui.S3, 0, 0, 0));
        ((LinearLayout.LayoutParams) c.getLayoutParams()).weight = 1f;

        M3Icon chev = new M3Icon(this, M3Icon.CHEVRON);
        chev.setColor(M3.TEXT_3);
        card.addView(chev, new LinearLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20)));
        return card;
    }

    private View buildPermissionBanner() {
        LinearLayout card = Ui.clickCard(this, M3.ERROR_CONTAINER, Ui.R_L, Ui.S4,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { openAllFiles(); }
                });
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout c = Ui.vbox(this);
        c.addView(Ui.text(this, "未授予所有文件访问权限", 13, M3.ON_ERROR_CONTAINER, true),
                new LinearLayout.LayoutParams(-1, -2));
        c.addView(Ui.text(this, "下载与导出可能失败", 12, M3.ERROR, false),
                Ui.lpMargin(this, -1, -2, 0, 2, 0, 0));
        card.addView(c, new LinearLayout.LayoutParams(0, -2, 1f));

        card.addView(Ui.textAction(this, "去授权", new View.OnClickListener() {
            @Override public void onClick(View v) { openAllFiles(); }
        }), new LinearLayout.LayoutParams(-2, Ui.dp(this, 40)));
        return card;
    }

    /**
     * 「专业创作」网格。
     *
     * @param landscape 横屏：全宽铺 4 + 4 两行（闪光灯关闭时 4 + 3），末行几张卡等宽拉伸铺满整行（不补空位，
     *                  避免出现孤卡，也不为了凑列数把末行留一半空白）。
     * @param cardH     单卡高度（px），由调用方按「一屏刚好装下」算出来。
     */
    private View buildModuleGrid(boolean landscape, int cardH) {
        moduleCompact = landscape;
        List<View> cards = new ArrayList<View>();
        cards.add(moduleCard(M3Icon.FACE, "人像精修", "磨皮 · 塑形 · 妆容",
                new View.OnClickListener() {
                    @Override public void onClick(View v) { traceOpen("人像精修", new Runnable() {
                        @Override public void run() { BeautyPage.openFree(MainActivity.this); }
                    }); }
                }));
        cards.add(moduleCard(M3Icon.STACK, "HDR 多帧合成", "包围曝光 · 自动融合",
                new View.OnClickListener() {
                    @Override public void onClick(View v) { traceOpen("HDR 合成", new Runnable() {
                        @Override public void run() { HdrPage.openFree(MainActivity.this); }
                    }); }
                }));
        cards.add(moduleCard(M3Icon.FOLDER, "LUT 与机身传输", ".cube 风格库 · REAL TIME LUT",
                new View.OnClickListener() {
                    @Override public void onClick(View v) { traceOpen("LUT 与机身传输", new Runnable() {
                        @Override public void run() { LutStudioPage.open(MainActivity.this); }
                    }); }
                }));
        // 调色 / 快门遥控 / 实时取景：相机控制里的能力直接并列到专业创作，不再藏在二级入口后面
        cards.add(moduleCard(M3Icon.SLIDERS, "专业调色", "光影 · 曲线 · 蒙版",
                new View.OnClickListener() {
                    @Override public void onClick(View v) { traceOpen("专业调色", new Runnable() {
                        @Override public void run() { openEditorPicker(); }
                    }); }
                }));
        cards.add(moduleCard(M3Icon.TARGET, "快门遥控", "远程释放快门 · 不改变相机模式",
                new View.OnClickListener() {
                    @Override public void onClick(View v) { traceOpen("快门遥控", new Runnable() {
                        @Override public void run() { ShutterPage.open(MainActivity.this); }
                    }); }
                }));
        cards.add(moduleCard(M3Icon.EYE, "实时取景", "画面 · 构图 · 对焦",
                new View.OnClickListener() {
                    @Override public void onClick(View v) { traceOpen("实时取景", new Runnable() {
                        @Override public void run() { openLiveView(); }
                    }); }
                }));
        if (AppSettings.flashEnabled()) {
            cards.add(moduleCard(M3Icon.BOLT, "灯光控制", "为 S9 设计 · 非氙气闪光灯",
                    new View.OnClickListener() {
                        @Override public void onClick(View v) { traceOpen("灯光控制", new Runnable() {
                            @Override public void run() { LampPage.open(MainActivity.this); }
                        }); }
                    }));
        }
        cards.add(moduleCard(M3Icon.DOWNLOAD, "相机文件", "浏览并下载机身照片",
                new View.OnClickListener() {
                    @Override public void onClick(View v) { traceOpen("相机文件", new Runnable() {
                        @Override public void run() { CameraFilesPage.open(MainActivity.this); }
                    }); }
                }));

        int cols = landscape ? 4 : (Ui.wide(this) ? 4 : 2);
        final int gap = Ui.dp(this, Ui.S3);
        LinearLayout grid = Ui.vbox(this);
        for (int i = 0; i < cards.size(); i += cols) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.TOP);
            int end = Math.min(i + cols, cards.size());
            int m = end - i;
            int[] spans = rowSpans(landscape, cols, m);
            // ★ 列间距放进格子自己的右内边距（不是卡片的左外边距）：这样权重 1 = 正好一列、
            //   权重 2 = 正好跨两列，末行的列边界与首行落在同一条线上，不会出现「末行卡片更宽、
            //   分隔线错开」的参差感。
            for (int j = 0; j < m; j++) {
                FrameLayout cell = new FrameLayout(this);
                if (j != m - 1) cell.setPadding(0, 0, gap, 0);
                cell.addView(cards.get(i + j), new FrameLayout.LayoutParams(-1, -1));
                row.addView(cell, new LinearLayout.LayoutParams(0, cardH, spans[j]));
            }
            // 竖屏仍补空位，保持列宽一致（横屏末行靠跨列占满，不补）
            if (!landscape) {
                for (int j = m; j < cols; j++) {
                    FrameLayout cell = new FrameLayout(this);
                    if (j != cols - 1) cell.setPadding(0, 0, gap, 0);
                    row.addView(cell, new LinearLayout.LayoutParams(0, cardH, 1f));
                }
            }
            grid.addView(row, Ui.lpMargin(this, -1, -2, 0, i > 0 ? Ui.S3 : 0, 0, 0));
        }
        return grid;
    }

    /**
     * 一行里各张卡跨几列。
     *
     * <p>横屏末行不满时，把多出来的列位尽量均分给末行的卡：3 张 → [1,1,2]、2 张 → [2,2]、
     * 1 张 → [4]。末行同样占满 4 列、列边界与首行完全对齐，右边缘也齐。
     * 竖屏一律 1 列，缺的补空位。</p>
     */
    private static int[] rowSpans(boolean landscape, int cols, int m) {
        int[] spans = new int[Math.max(0, m)];
        for (int j = 0; j < spans.length; j++) spans[j] = 1;
        if (!landscape || m <= 0 || m >= cols) return spans;
        int extra = cols - m;
        int k = m - 1;
        while (extra > 0) {
            spans[k]++;
            extra--;
            k--;
            if (k < 0) k = m - 1;
        }
        return spans;
    }

    private View moduleCard(int icon, String title, String sub, View.OnClickListener click) {
        // 横屏全宽 4 列、卡片更矮：图标 / 字号 / 内边距一起收一档，标题不被切半个字
        final boolean compact = moduleCompact;
        final int iconDp = compact ? 32 : 40;
        LinearLayout card = Ui.clickCardGradient(this, M3.SURFACE_CONTAINER_HIGH, M3.SURFACE_CONTAINER_LOW,
                compact ? Ui.R_M : Ui.R_L, compact ? Ui.S3 : Ui.S4, click);
        card.addView(Ui.iconCircle(this, M3.SURFACE_CONTAINER_HIGHEST, M3.ON_SURFACE, icon, iconDp),
                new LinearLayout.LayoutParams(Ui.dp(this, iconDp), Ui.dp(this, iconDp)));
        TextView t = Ui.oneLine(Ui.text(this, title, compact ? 14 : 15, M3.ON_SURFACE, true));
        card.addView(t, Ui.lpMargin(this, -1, -2, 0, compact ? Ui.S2 : Ui.S3, 0, 0));
        TextView s = Ui.text(this, sub, compact ? 11 : 12, M3.ON_SURFACE_VARIANT, false);
        s.setMaxLines(2);
        s.setEllipsize(android.text.TextUtils.TruncateAt.END);
        card.addView(s, Ui.lpMargin(this, -1, -2, 0, compact ? 2 : 3, 0, 0));
        return card;
    }

    /** 专业调色：先在应用内选一张照片，再进编辑器（不再藏在本机相册里）。 */
    private void openEditorPicker() {
        PhotoPicker.open(this, null, new PhotoPicker.OnPick() {
            @Override public void onPick(File f) {
                if (f == null) { toast("没有选中照片"); return; }
                EditorPage.open(MainActivity.this, f.getAbsolutePath());
            }
        }, "用这张调色");
    }

    /** 实时取景：没连相机就先把用户带到连接页，别让入口点了没反应。 */
    private void openLiveView() {
        LumixCam c = connectedCam();
        if (c == null) {
            toast("相机未连接，先配对相机");
            WifiPage.open(this);
            return;
        }
        LivePage.open(this, c);
    }

    /** 设备状态行：状态点 + 名称 + 当前值 + 箭头。 */
    private final class DeviceRow {
        final LinearLayout view;
        private final View dot;
        private final TextView value;

        DeviceRow(int icon, String name, View.OnClickListener click) {
            view = Ui.hbox(MainActivity.this);
            view.setMinimumHeight(Ui.dp(MainActivity.this, 52));
            view.setClickable(click != null);
            view.setFocusable(click != null);
            if (click != null) view.setOnClickListener(click);

            dot = Ui.dot(MainActivity.this, Ui.TONE_NEUTRAL, 8);
            view.addView(dot, Ui.lpMargin(MainActivity.this, Ui.dp(MainActivity.this, 8),
                    Ui.dp(MainActivity.this, 8), Ui.S1, 0, Ui.S3, 0));

            view.addView(Ui.iconCircle(MainActivity.this, M3.SURFACE_CONTAINER_HIGHEST,
                            M3.ON_SURFACE_VARIANT, icon, 32),
                    Ui.lpMargin(MainActivity.this, Ui.dp(MainActivity.this, 32),
                            Ui.dp(MainActivity.this, 32), 0, 0, Ui.S3, 0));

            view.addView(Ui.text(MainActivity.this, name, 15, M3.ON_SURFACE, false),
                    new LinearLayout.LayoutParams(-2, -2));

            value = Ui.oneLine(Ui.text(MainActivity.this, "—", 13, M3.ON_SURFACE_VARIANT, false));
            value.setGravity(Gravity.END);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(0, -2, 1f);
            vlp.leftMargin = Ui.dp(MainActivity.this, Ui.S3);
            view.addView(value, vlp);

            M3Icon chev = new M3Icon(MainActivity.this, M3Icon.CHEVRON);
            chev.setColor(M3.TEXT_3);
            view.addView(chev, new LinearLayout.LayoutParams(Ui.dp(MainActivity.this, 18), Ui.dp(MainActivity.this, 18)));
        }

        void set(int tone, String text) {
            GradientDrawableHolder.recolor(dot, Ui.toneColor(tone));
            value.setText(text);
        }
    }

    /**
     * Hero 卡片底：圆角填充 + 1dp 描边 + 右下角的暗房光圈水印。
     *
     * <p>水印与 {@link BrandMark} 同一套几何（外环 + 六片叶片交出的内六边形 + 中心安全灯红点），
     * 只是画在背景里，不参与测量，也不会漏到卡片圆角外面。</p>
     */
    private static final class HeroBg extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint fill =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint stroke =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint mark =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint dot =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        /** 水印叶片：实心填充，与 BrandMark 的叶片同源。 */
        private final android.graphics.Paint blade =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final float radius;
        private final float markSize;
        private final float strokeW;

        HeroBg(float radiusPx, float markSizePx, float strokePx) {
            radius = radiusPx;
            markSize = markSizePx;
            strokeW = strokePx;
            stroke.setStyle(android.graphics.Paint.Style.STROKE);
            mark.setStyle(android.graphics.Paint.Style.STROKE);
            mark.setStrokeCap(android.graphics.Paint.Cap.ROUND);
        }

        @Override public void draw(android.graphics.Canvas cv) {
            android.graphics.Rect b = getBounds();
            if (b.width() <= 0 || b.height() <= 0) return;
            android.graphics.RectF rf = new android.graphics.RectF(b);
            fill.setColor(M3.SURFACE_CONTAINER);
            cv.drawRoundRect(rf, radius, radius, fill);
            stroke.setColor(M3.OUTLINE_VARIANT);
            stroke.setStrokeWidth(strokeW);
            cv.drawRoundRect(rf, radius, radius, stroke);

            // 水印：中心落在右下角内侧一点，露出一大半；被卡片圆角裁掉。
            // 几何与 BrandMark 同源（外环 + 六片实心叶片围出的内六边形 + 中心红点）：
            //   hexR = R * (0.16 + 0.30 * open)，全开即 0.46R；叶片外沿 throat = 0.78R；
            //   外环描边 0.072R；红点半径 = 画布边长 * 0.048。
            // 水印只取轮廓：叶片不画渐变、不画接缝 —— 5% 透明度下那些层次本来也看不见。
            float cx = b.right - markSize * 0.40f;
            float cy = b.bottom - markSize * 0.40f;
            float ringR = markSize * 0.44f;
            float hexR = ringR * 0.46f;
            float throat = ringR * 0.78f;
            mark.setColor(Ui.alpha(M3.ON_SURFACE, 0.055f));
            mark.setStrokeWidth(Math.max(1.5f, ringR * 0.072f));
            blade.setColor(Ui.alpha(M3.ON_SURFACE, 0.055f));
            dot.setColor(Ui.alpha(M3.SAFELIGHT, 0.18f));

            cv.save();
            cv.rotate(-16f, cx, cy);
            cv.drawCircle(cx, cy, ringR, mark);

            android.graphics.Path path = new android.graphics.Path();
            android.graphics.RectF arc = new android.graphics.RectF(
                    cx - throat, cy - throat, cx + throat, cy + throat);
            float[] ha = new float[2];
            float[] hb = new float[2];
            double step = Math.PI * 2 / 6.0;
            for (int k = 0; k < 6; k++) {
                float px = cx + hexR * (float) Math.cos(step * k);
                float py = cy + hexR * (float) Math.sin(step * k);
                float nx = cx + hexR * (float) Math.cos(step * (k + 1));
                float ny = cy + hexR * (float) Math.sin(step * (k + 1));
                float ox = cx + hexR * (float) Math.cos(step * (k - 1));
                float oy = cy + hexR * (float) Math.sin(step * (k - 1));

                // 两条侧边分别是「上一条弦」和「本条弦」的延长线
                float adx = px - ox, ady = py - oy;
                float al = (float) Math.sqrt(adx * adx + ady * ady);
                if (al == 0f) continue;
                adx /= al;
                ady /= al;
                float bdx = nx - px, bdy = ny - py;
                float bl = (float) Math.sqrt(bdx * bdx + bdy * bdy);
                if (bl == 0f) continue;
                bdx /= bl;
                bdy /= bl;

                rayHit(ha, cx, cy, px, py, adx, ady, throat);
                rayHit(hb, cx, cy, nx, ny, bdx, bdy, throat);

                path.reset();
                path.moveTo(px, py);
                path.lineTo(nx, ny);
                path.lineTo(hb[0], hb[1]);
                float angP = (float) Math.toDegrees(Math.atan2(ha[1] - cy, ha[0] - cx));
                float angQ = (float) Math.toDegrees(Math.atan2(hb[1] - cy, hb[0] - cx));
                float sweep = angP - angQ;
                if (sweep > 0f) sweep -= 360f;
                path.arcTo(arc, angQ, sweep);
                path.lineTo(ha[0], ha[1]);
                path.close();
                cv.drawPath(path, blade);
            }
            cv.restore();
            cv.drawCircle(cx, cy, markSize * 0.048f, dot);
        }

        /** 射线（单位方向）与以 (cx,cy) 为心、rad 为半径的圆的交点。 */
        private static void rayHit(float[] out, float cx, float cy, float sx, float sy,
                                   float dx, float dy, float rad) {
            float fx = sx - cx;
            float fy = sy - cy;
            float bq = dx * fx + dy * fy;
            float c = fx * fx + fy * fy - rad * rad;
            float disc = bq * bq - c;
            if (disc < 0f) disc = 0f;
            float t = -bq + (float) Math.sqrt(disc);
            if (t < 0f) t = 0f;
            out[0] = sx + t * dx;
            out[1] = sy + t * dy;
        }

        @Override public void setAlpha(int alpha) { }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
        @Override public void getOutline(android.graphics.Outline outline) {
            outline.setRoundRect(getBounds(), radius);
        }
    }

    /** 圆点换色（避免为一个小圆点再建 GradientDrawable 工厂）。 */
    private static final class GradientDrawableHolder {
        static void recolor(View v, int color) {
            try {
                android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
                g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                g.setColor(color);
                v.setBackground(g);
            } catch (Throwable ignored) { }
        }
    }

    // ---------------- 动态刷新：连接状态 + 设备 + 相册张数 ----------------

    private LumixCam connectedCam() {
        try {
            return WifiPage.currentCam();
        } catch (Throwable t) {
            return null;
        }
    }

    private void refreshDynamic() {
        LumixCam cam = connectedCam();
        boolean on = cam != null;
        String model = "";
        if (on) {
            model = cam.model == null ? "" : cam.model.trim();
            String devName = cam.deviceName();
            if (model.isEmpty() && devName != null && !"DarkRoom".equals(devName.trim())) {
                model = devName.trim();
            }
            if (model.isEmpty()) model = "LUMIX 相机";
        }

        // ---- Hero ----
        String key = on + "|" + model;
        if (!key.equals(heroKey)) {
            heroKey = key;
            GradientDrawableHolder.recolor(heroDot, on ? M3.OK : M3.TEXT_3);
            heroTitle.setText(on ? "已连接 · " + model : "未连接相机");
            heroSub.setText(on
                    ? "Wi-Fi 已配对 · 可浏览相机文件、实时取景或遥控拍摄"
                    : "点击配对相机，或扫码连接老机型");
            if (heroHint != null) {
                // 横屏 Hero 卡下半部原来是一片空白：未连接时给真实可用的配对步骤，已连接就收起来
                heroHint.setText("相机开 Wi-Fi →「连接相机」→ 选机型 → 输密码");
                heroHint.setVisibility(on ? View.GONE : View.VISIBLE);
            }

            heroActions.removeAllViews();
            if (on) {
                heroActions.addView(Ui.button(this, "相机文件", Ui.BTN_PRIMARY, new View.OnClickListener() {
                    @Override public void onClick(View v) { CameraFilesPage.open(MainActivity.this); }
                }), new LinearLayout.LayoutParams(-2, Ui.dp(this, Ui.TOUCH)));
                heroActions.addView(Ui.button(this, "实时取景", Ui.BTN_SECONDARY, new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        LumixCam c = connectedCam();
                        if (c == null) { toast("相机未连接"); return; }
                        LivePage.open(MainActivity.this, c);
                    }
                }), Ui.lpMargin(this, -2, Ui.dp(this, Ui.TOUCH), Ui.S3, 0, 0, 0));
                // 窄屏放三个按钮会把最后一个裁掉；整张卡片本身就是「连接管理」入口
                if (Ui.wide(this)) {
                    heroActions.addView(Ui.button(this, "连接管理", Ui.BTN_GHOST, new View.OnClickListener() {
                        @Override public void onClick(View v) { WifiPage.open(MainActivity.this); }
                    }), Ui.lpMargin(this, -2, Ui.dp(this, Ui.TOUCH), Ui.S3, 0, 0, 0));
                }
            } else {
                heroActions.addView(Ui.button(this, "连接相机", Ui.BTN_PRIMARY, new View.OnClickListener() {
                    @Override public void onClick(View v) { WifiPage.open(MainActivity.this); }
                }), new LinearLayout.LayoutParams(-2, Ui.dp(this, Ui.TOUCH)));
                heroActions.addView(Ui.button(this, "扫码连接", Ui.BTN_GHOST, new View.OnClickListener() {
                    @Override public void onClick(View v) { QrScanPage.open(MainActivity.this); }
                }), Ui.lpMargin(this, -2, Ui.dp(this, Ui.TOUCH), Ui.S3, 0, 0, 0));
            }
        }

        refreshDevices(cam, on, model);
        refreshGalleryCount();
    }

    private void refreshDevices(LumixCam cam, boolean wifiOn, String model) {
        // 相机
        String camText;
        String camShort;
        int camTone;
        boolean ble = false;
        String bleName = "";
        if (wifiOn) {
            camText = model + " · Wi-Fi 遥控";
            camShort = model;
            camTone = Ui.TONE_OK;
        } else {
            try {
                CamBle b = CamBle.get();
                if (b != null && b.ready()) { ble = true; bleName = b.deviceName(); }
            } catch (Throwable ignored) { }
            if (ble) {
                camText = (bleName == null || bleName.isEmpty() ? "蓝牙遥控" : bleName + " · 蓝牙遥控");
                camShort = "蓝牙遥控";
                camTone = Ui.TONE_OK;
            } else {
                camText = "未连接";
                camShort = "未连接";
                camTone = Ui.TONE_NEUTRAL;
            }
        }
        // 竖屏走整行 DeviceRow，横屏走半行宽的 chip：两条路径都判空，别让另一条 NPE
        if (rowCam != null) rowCam.set(camTone, camText);
        if (chipCam != null) chipCam.set(camTone, camShort);

        // 闪光灯
        String lampText = "未连接";
        int lampTone = Ui.TONE_NEUTRAL;
        if (AppSettings.flashEnabled()) {
            try {
                Lamp l = Lamp.get();
                if (l != null) {
                    if (l.ready()) {
                        String n = l.lampName();
                        lampText = (n == null || n.isEmpty() ? "已连接" : n) + " · 就绪";
                        lampTone = Ui.TONE_OK;
                    } else if (l.scanning()) {
                        lampText = "扫描中…";
                        lampTone = Ui.TONE_WARN;
                    } else if (l.busyLink()) {
                        lampText = "连接中…";
                        lampTone = Ui.TONE_WARN;
                    } else {
                        String st = l.statusText();
                        lampText = (st == null || st.isEmpty()) ? "未连接" : st;
                    }
                }
            } catch (Throwable ignored) { }
        }
        if (rowLamp != null) rowLamp.set(lampTone, lampText);
        if (chipLamp != null) {
            // chip 只有半行宽：就绪 / 扫描中 / 连接中用短词；状态文本太长就退回「未连接」，不截半个字
            chipLamp.set(lampTone, lampTone == Ui.TONE_OK ? "就绪"
                    : (lampTone == Ui.TONE_WARN ? lampText
                    : (lampText.length() <= 6 ? lampText : "未连接")));
        }

        // 传输
        boolean transferring = false;
        try { transferring = WifiPage.isTransferring(); } catch (Throwable ignored) { }
        boolean autoOn = false;
        try { autoOn = AppSettings.autoTransfer(); } catch (Throwable ignored) { }
        String transferText = transferring ? "传输中…"
                : (wifiOn ? (autoOn ? "空闲 · 自动传输" : "空闲 · 手动下载") : "空闲");
        if (rowTransfer != null) {
            rowTransfer.set(transferring ? Ui.TONE_WARN : Ui.TONE_NEUTRAL, transferText);
        }
        if (chipTransfer != null) {
            chipTransfer.set(transferring ? Ui.TONE_WARN : Ui.TONE_NEUTRAL,
                    transferring ? "传输中…" : (wifiOn ? (autoOn ? "自动" : "手动") : "空闲"));
        }
        if (transferQueueTxt != null) transferQueueTxt.setText(transferText);
    }

    private void refreshGalleryCount() {
        if (galleryCount == null || countBusy) return;
        countBusy = true;
        counter.execute(new Runnable() {
            @Override public void run() {
                final int n = countLocalPhotos();
                // 最近一张变了才重新解码缩略图；没变就复用缓存（轮询每 2.5s 一次）
                final String newest = recentName;
                final android.graphics.Bitmap[] thumbs;
                if (!newest.equals(thumbsFor)) {
                    thumbs = loadRecentThumbs();
                    thumbsFor = newest;
                } else {
                    thumbs = recentThumbs;
                }
                ui.post(new Runnable() {
                    @Override public void run() {
                        countBusy = false;
                        if (galleryCount == null) return;
                        galleryCount.setText(n > 0
                                ? "共 " + n + " 张照片 · 浏览 / 调色 / 精修 / HDR"
                                : "暂无照片 · 从相机导入开始");
                        if (galleryRecent != null) {
                            galleryRecent.setText(recentName.isEmpty() ? "" : "最近一张：" + recentName);
                        }
                        recentThumbs = thumbs;
                        applyRecentThumbs();
                    }
                });
            }
        });
    }

    private int countLocalPhotos() {
        try {
            File dir = LumixCam.defaultDir();
            File[] fs = dir == null ? null : dir.listFiles();
            if (fs == null) return 0;
            int n = 0;
            String newest = "";
            long newestT = -1L;
            for (File f : fs) {
                if (f == null || !f.isFile() || f.length() < 4096) continue;
                String name = f.getName().toLowerCase(Locale.US);
                if (name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".rw2")) {
                    n++;
                    if (f.lastModified() > newestT) { newestT = f.lastModified(); newest = f.getName(); }
                }
            }
            recentName = newest;
            return n;
        } catch (Throwable t) {
            return 0;
        }
    }

    // ---------------- 取证 / 入场 ----------------

    /**
     * 带取证的入口点击：记录"点前 / 点后 400ms / 点后 1.6s"三个时刻的 content 视图树。
     *
     * <p>用户报的"专业创作点了没反应、几分钟后才一股脑打开"用普通日志查不出来：
     * {@code open()} 全部返回成功，但页面对用户不可见。只有把每一层的
     * alpha / 尺寸 / translation / elevation / 叠放序号都记下来，才能判断是
     * 页面没挂上、挂上了但透明、还是被压在下面。异常也在这里兜住并弹提示，
     * 不让点击"静默失败"。</p>
     */
    private void traceOpen(final String name, final Runnable open) {
        Diag.log("nav", "点击 " + name);
        M3.dumpContent(this, "点击前[" + name + "]");
        final long t0 = android.os.SystemClock.uptimeMillis();
        try {
            open.run();
        } catch (Throwable t) {
            Diag.log("nav", name + " 打开抛异常：" + t);
            toast("打不开" + name + "：" + t);
        }
        Diag.log("nav", name + " open() 返回，耗时 " + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
        root.postDelayed(new Runnable() {
            @Override public void run() { M3.dumpContent(MainActivity.this, "+400ms[" + name + "]"); }
        }, 400);
        root.postDelayed(new Runnable() {
            @Override public void run() { M3.dumpContent(MainActivity.this, "+1600ms[" + name + "]"); }
        }, 1600);
    }

    /**
     * content 里除了首页自己的根视图以外，还有没有**真正的页面**盖在上面？
     *
     * <p>有 ⇒ 首页必须彻底不接收触摸（见构造函数里的闸门）。</p>
     *
     * <p>注意传输浮层 {@link TransferHud} 也挂在 content 上，但它只是一个底部小卡片，
     * 不能因为它在就把整个首页锁死 —— 所以带 {@code lumix-hud} 标记的子视图要跳过。
     * 判定条件用"高度占满 content"而不是"MATCH_PARENT"，浮层会被自动排除。</p>
     */
    private boolean isCoveredByPage() {
        try {
            android.view.ViewParent p = root.getParent();
            if (!(p instanceof android.view.ViewGroup)) return false;
            android.view.ViewGroup content = (android.view.ViewGroup) p;
            int n = content.getChildCount();
            if (n <= 1) return false;
            int h = content.getHeight();
            if (h <= 0) h = 1;
            for (int i = 0; i < n; i++) {
                View c = content.getChildAt(i);
                if (c == null || c == root) continue;
                Object tag = c.getTag();
                // 传输浮层 / 合成进度浮层 / 页内提示条都是 HUD，不能因为它们把首页锁死
                if (tag != null && String.valueOf(tag).endsWith("-hud")) continue;
                if (c.getVisibility() != View.VISIBLE) continue;
                if (c.getAlpha() < 0.05f) continue;
                if (c.getHeight() >= h * 0.6f) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private void startEntrance() {
        List<View> anim = new ArrayList<View>();
        if (col != null) {
            for (int i = 0; i < Math.min(7, col.getChildCount()); i++) anim.add(col.getChildAt(i));
        }
        M3Motion.stagger(anim.toArray(new View[0]), 40);
    }

    // ---------------- 系统事件 ----------------

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (LampPage.isOpen() && (keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER)) {
            LampPage.triggerShotStatic();
            return true;
        }
        if (LampPage.isOpen() && AppSettings.volumeShot()
                && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            LampPage.triggerShotStatic();
            return true;
        }
        // ★ 0.5.62：不在灯光页时也认遥控器 / 音量键 / 媒体键。
        //   只在真的连着相机或闪光灯时才吃掉按键；没连上照旧交给系统（用户只是在调音量）。
        if (event != null && event.getRepeatCount() == 0
                && AppSettings.volumeShot() && RemoteShot.isRemoteKey(keyCode) && RemoteShot.ready()) {
            RemoteShot.fire(this);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        QrScanPage.onPermissionResult(requestCode, grantResults);
        LampPage.onPermissionResult(requestCode, permissions, grantResults);
        // 蓝牙扫描权限（2001 / 2002）：不接这一条的话，授权后要靠 WifiPage 自己轮询才生效
        try { WifiPage.onPermissionResult(requestCode, permissions, grantResults); }
        catch (Throwable ignored) { }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (DeployPage.onActivityResult(requestCode, resultCode, data)) return;
        QrScanPage.onActivityResult(requestCode, resultCode, data);
        com.fish.PhotoPicker.onActivityResult(requestCode, resultCode, data);
        EditorPage.onActivityResult(requestCode, resultCode, data);
        LutStudioPage.onActivityResult(requestCode, resultCode, data);
        VideoEditPage.onActivityResult(requestCode, resultCode, data);   // 剪辑页 V2 叠加片段的系统文件选择
        // 人像精修的「删原图」走系统 MediaStore 删除授权框，返回后同步相册
        if (requestCode == 0x5EED) {
            try { GalleryPage.refreshIfOpen(); } catch (Throwable ignored) { }
            refreshHome();
        }
    }

    @Override public void onBackPressed() {
        // 按叠放顺序从最上层开始关：精修 / HDR 可以叠在编辑器或相册详情之上
        // LUT 选择器可能叠在 LUT 中心之上（「套到照片」），所以它排最前面
        // 应用内全屏视频播放器在最上层，先关它
        if (VideoPlayerPage.isOpen()) { VideoPlayerPage.closePage(); return; }
        if (VideoEditPage.isOpen()) { VideoEditPage.closePage(); return; }
        if (LutPicker.isOpen()) { LutPicker.closePage(); return; }
        // 选图页会叠在首页 / 人像精修之上，必须排在它们前面先吃掉这一下返回，
        // 否则系统返回会直接把 Activity 退掉（表现为「从专业调色进去，返回就退到桌面」）。
        if (com.fish.PhotoPicker.isOpen()) { com.fish.PhotoPicker.closePage(); return; }
        // 扫码页从 Wi-Fi 页弹出来，一直漏在返回栈外面：按返回会把底下的 Wi-Fi 页关掉，
        // 扫码页留在屏幕上（和 LUT 详情是同一个毛病）。
        if (QrScanPage.isOpen()) { QrScanPage.closePage(); return; }
        if (BeautyPage.isOpen()) { BeautyPage.closePage(); return; }
        if (HdrPage.isOpen()) { HdrPage.closePage(); return; }
        if (EditorPage.isOpen()) { EditorPage.closePage(); return; }
        // ★ LUT 中心内部可能叠着「LUT 详情」页，必须先让它自己吃掉这一下返回，
        //   否则系统返回会直接把整个 LUT 中心抽走，详情页孤零零留在屏幕上。
        if (LutStudioPage.back()) return;
        if (LutStudioPage.isOpen()) { LutStudioPage.closePage(); return; }
        if (DeployPage.isOpen()) { DeployPage.closePage(); return; }
        if (SettingsPage.isOpen()) { SettingsPage.closePage(); return; }
        if (GuidePage.isOpen()) { GuidePage.closePage(); return; }
        if (CameraFilesPage.isOpen()) { CameraFilesPage.closePage(); return; }
        if (GalleryPage.isOpen()) { GalleryPage.closePage(); return; }
        if (LampPage.isOpen()) { LampPage.closePage(); return; }
        if (LivePage.isOpen()) { LivePage.closePage(); return; }
        // 快门遥控页：从首页「专业创作」直接进，可能叠在连接页上面
        if (ShutterPage.isOpen()) { ShutterPage.closePage(); return; }
        if (WifiPage.isOpen()) { WifiPage.closePage(); return; }
        super.onBackPressed();
    }

    private boolean hasAllFiles() {
        return Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
    }

    private void openAllFiles() {
        if (Build.VERSION.SDK_INT < 30) { toast("当前系统不需要该权限"); return; }
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            try { startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); }
            catch (Throwable t2) { toast("请到系统设置里手动授予"); }
        }
    }

    private void toast(String s) { UiDialog.snack(this, s); }
}
