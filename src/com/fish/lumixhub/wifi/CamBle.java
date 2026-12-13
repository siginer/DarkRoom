package com.fish.lumixhub.wifi;

import com.fish.lumixhub.WifiPage;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 相机侧：扫描 → 连接 → 登记 → 建会话 → 快门。
 *
 * 全套流程都是在真机上跑通并逐条验证过的，不是从文档抄的：
 *
 *  1) 扫描：广播里带 054ac620-3214-11e6-ac0d-0002a5d5c51b，名字是 S9-XXXXXX。
 *     地址是 RPA，每次连接都会变，所以只能按"名字前缀 + 广播 UUID"认，不能存地址。
 *  2) 连接：TRANSPORT_LE。相机接受任何 central，不需要先跟 LUMIX Lab 配对。
 *  3) 登记（关键）：读 239c7203 拿 4 字节 seed，然后按 seed 混淆写三笔，
 *     长度必须是 20 / 32 / 12 —— 长度错了相机会回 st=133 并主动断链。
 *  4) 会话：bd2014d1 写 01 → 02 → 03。
 *  5) 快门：bd2014d1 写 04（按下）→ 05（释放），一对一张，可重复。
 */
public final class CamBle {

    // ---- 广播与 GATT ----
    public static final UUID SVC_ADV  = UUID.fromString("054ac620-3214-11e6-ac0d-0002a5d5c51b");
    public static final UUID SVC_MAIN = UUID.fromString("1fe71b85-8344-4e6a-bf1a-ac7acdb3f8af");

    static final UUID CH_SEED     = UUID.fromString("239c7203-922f-43e9-bdf1-6d1fedf6f43f");
    static final UUID CH_APP_UUID = UUID.fromString("bff12e7f-5944-4eb6-a90f-48d8786157ea");
    static final UUID CH_APP_INFO = UUID.fromString("ed8b1352-5aa7-4155-b7c9-521292dd1932");
    static final UUID CH_FRIENDLY = UUID.fromString("05a797b6-9c2f-4d18-99a7-fa61a3880bfe");
    static final UUID CH_PAIR     = UUID.fromString("36f99090-e79b-4060-9ac7-89f3f8bf88d5");
    static final UUID CH_MODE     = UUID.fromString("7644371c-1ddc-4b16-832f-f07c322e311b");
    /** 遥控命令通道：Lab 的遥控页用 m() 写这条（旧文档记成了 bd2014d1，那条是自动传输） */
    static final UUID CH_SHOOT    = UUID.fromString("bd2014d1-be15-4fab-9f47-4d10437f3a89");
    /** 自动传输通道，保留常量做对照 */
    static final UUID CH_RCMD     = UUID.fromString("09b2bddf-452b-48e8-96de-92954f48c21b");
    static final UUID CH_SHOT_NTF = UUID.fromString("21bd7079-2f9a-40ac-91fd-89871a4ac364");
    /** 官方新照片待传通知：value=2 时读取 /media/transfer/count。 */
    static final UUID CH_IMAGE_NTF = UUID.fromString("0b29969b-a89a-4636-8e63-575d416663d6");
    static final UUID CH_AUTO_OBJ = UUID.fromString("30185b4a-f18f-44c1-9b19-1bf787956185");
    static final UUID CH_AUTO_START_NTF = UUID.fromString("52f8c131-dd62-4e34-9283-3086db261fad");
    static final UUID CH_AUTO_GET_SETTING = UUID.fromString("79780bf7-897e-4a4f-a4f2-ae51fa3fa51b");
    static final UUID CH_OP_NTF   = UUID.fromString("16726c35-52ef-4d00-868d-099549a90d9b");
    static final UUID CH_AP_STATE = UUID.fromString("dcba3a74-80bc-4919-8ef4-0c9f99cc20dd");
    /** 心跳：h=0x008C，16 字节，Lab 每隔一两秒发一次，前 4 字节是递增计数 */
    static final UUID CH_HB       = UUID.fromString("565b4253-8bac-46ae-8c5d-ec6f94fc8714");
    static final UUID CH_AM_RES   = UUID.fromString("6c875728-7636-425e-818a-f1d93a39e075");
    static final UUID CH_MODEL    = UUID.fromString("c623f9bd-beae-443b-b5e6-af4652b81343");
    static final UUID CH_FW       = UUID.fromString("d2a2a363-16a4-43df-89f4-7817be9f0cde");
    static final UUID CH_SERIAL   = UUID.fromString("f665a6cb-aac8-4c58-9601-3534a72f47c1");
    static final UUID CH_SSID     = UUID.fromString("657edba2-5bc8-42dd-974f-21871d7dbcd1");
    static final UUID CH_WIFI_PW  = UUID.fromString("42d509f7-f122-4816-92d1-5e402d9453cb");

    /** 官方登记里 APP_INFO 就是这一串 + NUL 补齐到 32 字节 */
    static final String APP_INFO = "LUMIX LUT Creators APP 3.1.0";

    public static final int S_IDLE = 0;
    public static final int S_SCANNING = 1;
    public static final int S_CONNECTING = 2;
    public static final int S_REGISTERING = 3;
    public static final int S_VERIFYING = 4;
    public static final int S_READY = 5;

    public static final class Dev {
        public final String name;
        public final String addr;
        public final int rssi;
        public final BluetoothDevice dev;
        /** 最后一次收到它广播的时刻（elapsedRealtime）。RPA 会轮换，越新越可靠 */
        public long lastSeen;
        Dev(String n, String a, int r, BluetoothDevice d) {
            name = n; addr = a; rssi = r; dev = d;
            lastSeen = android.os.SystemClock.elapsedRealtime();
        }
        public String label() { return (name == null || name.length() == 0 ? "(无名)" : name) + "  " + rssi + "dBm"; }
    }

    /** 给 UI 的回调（全部在主线程） */
    public interface Listener {
        void onLog(String s);
        void onState(String s);
        void onDevices(java.util.List<Dev> list);
        void onWifi(String ssid, String pass);
        void onReady(CamBle cam);
    }

    private static CamBle I;
    private static final Handler H = new Handler(Looper.getMainLooper());
    private Listener listener;
    private String lastCamName = "";
    private boolean wifiReported;
    private int wifiTries;
    /** 用户点了某一台后，等下一次广播拿到最新 RPA 就立刻连 */
    private String pendingName;
    private String lastConnectName;

    private Context app;
    private BluetoothAdapter A;
    private BluetoothLeScanner L;
    private BluetoothGatt G;
    private BluetoothDevice target;

    public int state = S_IDLE;
    public String lastError = "";
    public String model = "", firmware = "", serial = "";
    public String camName = "";
    public int battery = -1;

    private final ArrayList<Dev> found = new ArrayList<Dev>();
    private final ArrayList<Runnable> watchers = new ArrayList<Runnable>();

    private BluetoothGattCharacteristic cSeed, cUuid, cInfo, cFriend, cPair, cMode, cShoot, cRcmd, cHb, cModel;
    private byte[] seed4;
    /** 相机热点名与密码，从 BLE 读出来，连热点要用 */
    public String wifiSsid = "";
    /** true=登记后让相机开 AP；false=只保留 BLE 遥控快门，不拉 Wi-Fi。 */
    public boolean openAp = true;
    /** ACTION_MODE 限流：重复写会重置相机 Wi-Fi（AP_STATE 03→01），把活会话打成持续 403 */
    private volatile boolean apRequested;
    private volatile long apRequestedAt;
    /** 收到相机快门结果时回调（用于拍完自动传，避免轮询图库把相机切 play）。 */
    public interface ShotListener { void onShot(); }
    private volatile ShotListener shotListener;
    public void setShotListener(ShotListener l) { shotListener = l; }
    public String wifiPass = "";
    private final ArrayList<Dev> candidates = new ArrayList<Dev>();

    // ---- 串行写队列 ----
    private static final class Op {
        final BluetoothGattCharacteristic c;
        final byte[] v;
        final long delay;
        final String tag;
        final boolean withResponse;
        /** 这一笔被「上一笔未完成」拒掉过几次。 */
        int tries;
        Op(BluetoothGattCharacteristic c, byte[] v, long delay, String tag, boolean withResponse) {
            this.c = c; this.v = v; this.delay = delay; this.tag = tag;
            this.withResponse = withResponse;
        }
    }
    private final ArrayDeque<Op> q = new ArrayDeque<Op>();
    private boolean busy;
    /** 当前这一笔是否在等回执。无响应写不等回执，它的回调必须被忽略，
     *  否则会误伤已经在排队/在发的那一笔（实测导致 05 被弹掉，永远拍不了）。*/
    private boolean awaiting;
    private long seq;   // 用于丢弃过期的超时回调

    private CamBle(Context c) { app = c.getApplicationContext(); }

    public static void init(Context c) {
        if (I != null || c == null) return;
        I = new CamBle(c);
        I.watchBond();
    }

    /**
     * 监听系统配对状态。
     *
     * 相机用的是会变的随机地址（RPA），配对记录绑的是"当时那个地址"。
     * 相机过几秒换地址，这条记录就失配 —— 系统日志里表现为反复刷
     * `btm_ble_match_random_bda not a LE paired device`。
     * 所以配对只当"一次性事件"处理：它一完成，系统往往会重建链路，
     * 我们要容忍那次掉线，而不是当成故障去猛重连。
     */
    private void watchBond() {
        try {
            BroadcastReceiver rx = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent it) {
                    try {
                        BluetoothDevice d = it.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                        int st = it.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                        String addr = d == null ? "?" : d.getAddress();
                        log("系统配对状态 " + addr + " → " + bondName(st));
                        bondState = st;
                        if (st == BluetoothDevice.BOND_BONDED) {
                            lastBondAt = android.os.SystemClock.elapsedRealtime();
                            if (G != null) {
                                log("配对完成，重新发现服务");
                                svcRequested = true;
                                startDiscover(G, 0);
                            }
                        }
                    } catch (Throwable ignored) { }
                }
            };
            app.registerReceiver(rx, new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED));
        } catch (Throwable t) { log("注册配对监听失败 " + t); }
    }

    static String bondName(int st) {
        switch (st) {
            case BluetoothDevice.BOND_NONE: return "未配对";
            case BluetoothDevice.BOND_BONDING: return "配对中";
            case BluetoothDevice.BOND_BONDED: return "已配对";
            default: return "?" + st;
        }
    }

    public static CamBle get() { return I; }

    public void setListener(Listener l) { listener = l; }

    private void log(String s) {
        if (listener != null) {
            final String msg = s;
            H.post(new Runnable() { @Override public void run() { listener.onLog(msg); } });
        }
    }

    public static void watch(Runnable r) {
        if (I == null || r == null) return;
        if (!I.watchers.contains(r)) I.watchers.add(r);
    }

    public static void unwatch(Runnable r) {
        if (I != null) I.watchers.remove(r);
    }

    private void fire() {
        if (listener != null) {
            H.post(new Runnable() {
                @Override public void run() {
                    if (listener == null) return;
                    listener.onState(statusText());
                    listener.onDevices(found());
                }
            });
        }
        if (watchers.isEmpty()) return;
        final Runnable[] arr = watchers.toArray(new Runnable[0]);
        H.post(new Runnable() {
            @Override public void run() {
                for (Runnable r : arr) { try { r.run(); } catch (Throwable ignored) { } }
            }
        });
    }

    public boolean ready() { return state == S_READY && G != null; }

    /** 最近一次连接的相机名（用于灯控页状态显示）。 */
    public String deviceName() { return lastConnectName == null ? "" : lastConnectName; }

    /**
     * 是否为 Lab 线机型。灯控页没有 Wi-Fi 会话时也要知道该不该先走
     * 心跳→01→02 会话，否则 S9 的 04/05 快门字节会被相机忽略。
     */
    public boolean labModel() {
        String n = lastConnectName == null ? "" : lastConnectName.toUpperCase(java.util.Locale.US);
        return n.startsWith("S9") || n.startsWith("S5M2") || n.startsWith("S1R2")
                || n.startsWith("GH7") || n.startsWith("G9M2");
    }
    public boolean scanning() { return state == S_SCANNING; }
    public boolean busyLink() { return state == S_CONNECTING || state == S_REGISTERING; }

    public List<Dev> found() {
        synchronized (found) { return new ArrayList<Dev>(found); }
    }

    public String statusText() {
        switch (state) {
            case S_SCANNING: return "搜索中";
            case S_CONNECTING: return "连接中";
            case S_REGISTERING: return "登记中";
            case S_VERIFYING: return "验证链路";
            case S_READY: return "已连接" + (camName.length() > 0 ? " · " + camName : "");
            default: return lastError.length() > 0 ? lastError : "未连接";
        }
    }

    // ================= 扫描 =================

    private boolean passFiltered;
    private final Runnable scanTimeout = new Runnable() {
        @Override public void run() { nextPass(); }
    };

    public void scan() {
        if (A == null) {
            BluetoothManager m = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
            A = m == null ? null : m.getAdapter();
            if (A != null) L = A.getBluetoothLeScanner();
        }
        if (A == null || !A.isEnabled() || L == null) {
            lastError = "蓝牙未打开";
            log("扫描失败：蓝牙未打开");
            fire();
            return;
        }
        if (state == S_SCANNING) { log("已经在扫了，忽略这次请求 ← 来自 " + caller()); return; }
        log("scan 来自 " + caller());
        // 系统发现（找灯）和 LE 扫描（找相机）会抢射频，不能同时跑
        if (G != null) disconnect();

        synchronized (found) { found.clear(); }
        state = S_SCANNING;
        passFiltered = false;
        lastError = "";
        fire();
        // ★ 不能按服务 UUID 过滤。实测：G100D 的传统广播里带 054ac620，能过；
        //   S9 走的扩展广播，同一台机器上加了 ScanFilter 就一条都收不到。
        //   所以统一不过滤，自己在回调里按名字 + 广播 UUID 认机。
        startPass(false);
    }

    private void startPass(boolean filtered) {
        passFiltered = filtered;
        log("开始扫描（不过滤，按名字/广播 UUID 认机）");
        try {
            ScanSettings st = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            List<ScanFilter> filters = null;
            if (filtered) {
                filters = Collections.singletonList(
                        new ScanFilter.Builder()
                                .setServiceUuid(new ParcelUuid(SVC_ADV))
                                .build());
            }
            L.startScan(filters, st, SCB);
        } catch (Throwable t) {
            log("startScan 异常 " + t);
            nextPass();
            return;
        }
        H.removeCallbacks(scanTimeout);
        H.postDelayed(scanTimeout, filtered ? 9000 : 9000);
    }

    /** 心跳续活：相机靠它判断客户端还在遥控态，隔一段时间补一条 */
    public void ping() {
        if (!ready()) return;
        enqueue(cHb, hb(), 0, "心跳续活", false);
    }

    /** 给灯那边用：找灯要独占射频，先把握着的相机扫描停掉 */
    public void stopScanPublic() {
        if (state != S_SCANNING) return;
        H.removeCallbacks(scanTimeout);
        try { if (L != null) L.stopScan(SCB); } catch (Throwable ignored) { }
        state = S_IDLE;
        log("相机扫描让位给找灯");
        fire();
    }

    private void nextPass() {
        try { L.stopScan(SCB); } catch (Throwable ignored) { }
        finishScan();
    }

    private int foundCount() {
        synchronized (found) { return found.size(); }
    }

    private void finishScan() {
        // ★ 扫描是异步的，它可能在链路已经就绪之后才收尾。
        //   这里如果无条件把 state 打回 S_IDLE，就会出现"刚显示已连接又变未连接"：
        //   UI 掉回未连接、ready() 变 false、按快门被直接跳过。
        //   只在"确实还在扫描"的时候才改状态。
        if (state != S_SCANNING) {
            log("扫描收尾时链路已就绪（" + statusText() + "），不动状态");
            return;
        }
        state = S_IDLE;
        int n = foundCount();
        log("扫描结束，命中 " + n + " 台相机");
        fire();
        if (n == 0) {
            lastError = "没搜到相机";
            fire();
            return;
        }
        // ★ 不再自动挑一台连。附近同时有 S9 和 G100D 时，自动挑会把用户想连的那台抢掉。
        //   现在只列出来，由用户点；点谁就连谁，失败也不回退到别的相机。
        log("扫描结束，命中 " + n + " 台；请在列表里点要连接的机型");
        fire();
    }

    private final ScanCallback SCB = new ScanCallback() {
        @Override public void onScanResult(int cb, ScanResult r) { take(r); }
        @Override public void onBatchScanResults(List<ScanResult> rs) { for (ScanResult r : rs) take(r); }
        @Override public void onScanFailed(int e) {
            log("扫描失败 code=" + e);
            lastError = "扫描失败 code=" + e;
            fire();
        }
    };

    private void take(ScanResult r) {
        if (r == null || r.getDevice() == null) return;
        BluetoothDevice d = r.getDevice();
        String nm = "";
        try { nm = d.getName() == null ? "" : d.getName(); } catch (Throwable ignored) { }
        if (nm.length() == 0) {
            try {
                if (r.getScanRecord() != null && r.getScanRecord().getDeviceName() != null) {
                    nm = r.getScanRecord().getDeviceName();
                }
            } catch (Throwable ignored) { }
        }
        nm = nm.trim();
        boolean ours = isCameraName(nm);
        if (!ours) {
            try {
                if (r.getScanRecord() != null && r.getScanRecord().getServiceUuids() != null) {
                    for (android.os.ParcelUuid u : r.getScanRecord().getServiceUuids()) {
                        if (SVC_ADV.equals(u.getUuid())) { ours = true; break; }
                    }
                }
            } catch (Throwable ignored) { }
        }
        if (!ours) return;

        String addr = d.getAddress();
        Dev same = null;
        if (pendingName != null && pendingName.equals(nm)) {
            pendingName = null;
            try { if (L != null) L.stopScan(SCB); } catch (Throwable ignored) { }
            log("拿到最新广播，立即连接 " + nm);
            connect(d, nm);
            return;
        }
        synchronized (found) {
            // ★ 相机用的是 RPA，地址每轮会换（5D:CA:EA… → 7E:9D:57…），
            //   所以"同一台"只能靠名字认。按地址去重会把同一台相机显示成两三台，
            //   而且旧地址那条已经失效，点它必然连不上。
            if (nm.length() > 0) {
                for (Dev x : found) {
                    if (x.name.equalsIgnoreCase(nm)) { same = x; break; }
                }
            }
            if (same != null) found.remove(same);
            found.add(new Dev(nm, addr, r.getRssi(), d));
            Collections.sort(found, new Comparator<Dev>() {
                @Override public int compare(Dev a, Dev b) { return b.rssi - a.rssi; }
            });
        }
        if (same == null) {
            log("发现相机 " + addr + "  " + nm + "  " + r.getRssi() + "dBm");
        } else if (!same.addr.equalsIgnoreCase(addr)) {
            log("相机地址轮换 " + same.addr + " → " + addr + "（同一台，仍是 " + nm + "）");
        }
        fire();
    }

    /** 走 LUMIX Lab 那一代（有 BLE 登记服务）。S9 是主力，其余按前缀兜底。 */
    private static boolean isLabGen(String n) {
        return CameraLine.isLab(n);
    }

    private static boolean isCameraName(String n) {
        return CameraLine.isPanasonicSsid(n);
    }

    // ================= 连接 =================

    /** 用户点选：如果广播已经超过 2.5 秒，地址可能轮换了，先重扫拿最新地址。 */
    public void connectChosen(String name) {
        if (name == null || name.isEmpty()) return;
        Dev fresh = null;
        synchronized (found) {
            for (Dev d : found) {
                if (name.equals(d.name)) { fresh = d; break; }
            }
        }
        long age = fresh == null ? Long.MAX_VALUE
                : android.os.SystemClock.elapsedRealtime() - fresh.lastSeen;
        if (fresh != null && age < 2500 && G == null) {
            log("用 " + age + "ms 前的广播直接连接 " + name);
            connect(fresh.dev, name);
            return;
        }
        pendingName = name;
        if (state == S_SCANNING) {
            log("等待 " + name + " 的下一条广播（拿最新地址）…");
            return;
        }
        log("地址可能已轮换，重扫 " + name + " …");
        scan();
    }

    public void connect(BluetoothDevice d, String name) {
        if (d == null) return;
        lastConnectName = name;
        // ★ 必须拦住重入。没有这道闸门时，扫描结束和用户点选会各发起一次连接，
        //   两条 GATT 同时往同一台相机写登记帧，互相抢"一笔未完成"的槽位，
        //   相机收到的字节错乱，直接 status=19 把我们踢掉。
        // ★★ 硬规则：只要手上还有 GATT 对象，就绝不再开第二条。
        //
        // 之前按 state 判断是错的：state 会在扫描/��记/探测之间跳，
        // 只要某一刻它恰好是 IDLE，闸门就放行 —— 实测同一台相机会被连两次
        // （两条 CONNECTED），相机发现两条 central 抢同一套登记帧，直接 status=19 踢人。
        // 判断依据只能是 G 本身，因为同一时刻能存在的 GATT 就一个。
        if (G != null || linking) {
            log("已有链路或正在建链（" + statusText() + "），拒绝重连 ← 来自 " + caller());
            return;
        }
        linking = true;
        log("connect 来自 " + caller());
        if (G != null) { try { G.close(); } catch (Throwable ignored) { } G = null; }
        target = d;
        camName = name == null ? "" : name;
        state = S_CONNECTING;
        lastError = "";
        fire();
        log("连接相机 " + d.getAddress() + "  " + camName);
        // ★ 看门狗：connectGatt 有时一个回调都不给（相机 BLE 卡住时就这样），
        //   那样 linking 会永远为 true，后续所有重连都被自己拒掉 —— 直接卡死。
        //   但它只对自己那一轮负责：轮次变了就闭嘴，别砍别人正在跑的链路。
        final int myAttempt = ++attempt;
        H.postDelayed(new Runnable() {
            @Override public void run() {
                if (myAttempt != attempt) return;              // 过期僵尸，直接无视
                if (linking && state != S_READY) {
                    log("本轮连接 30 秒没走完，重置状态重来");
                    failAndRetry();
                }
            }
        }, 30000);
        try {
            G = d.connectGatt(app, false, CB, BluetoothDevice.TRANSPORT_LE);
        } catch (Throwable t) {
            log("connectGatt 异常 " + t);
            state = S_IDLE;
            lastError = "连接异常";
            fire();
        }
    }

    private int retried;
    private boolean svcRequested;
    /** 最近一次系统配对完成/进行中的时间点，用来容忍配对后的链路重建 */
    private long lastBondAt;
    private int bondState = BluetoothDevice.BOND_NONE;
    /** 联动锁：从发起连接到登记成功/彻底失败为止，禁止任何第二次连接 */
    private boolean linking;
    /**
     * 连接轮次。每发起一次连接 +1。
     * ★ 看门狗必须认轮次：上一轮挂的 15 秒定时器如果不清，会在新一轮登记到一半时开火，
     *   把好链路砍掉 —— 日志里表现为"登记完成后 0.4 秒突然重置链路"。
     */
    private int attempt;

    /** discoverServices 可能因 GATT 忙返回 false（没有回调），必须自己重试并记日志。 */
    private void startDiscover(final BluetoothGatt g, final int tryNo) {
        if (g == null) return;
        boolean ok = false;
        try {
            ok = g.discoverServices();
        } catch (Throwable t) {
            log("发现服务异常 " + t);
        }
        log("discoverServices -> " + ok + "（第 " + (tryNo + 1) + " 次）");
        if (!ok && tryNo < 3) {
            H.postDelayed(new Runnable() {
                @Override public void run() {
                    if (g == G) startDiscover(g, tryNo + 1);
                }
            }, 1500);
        }
    }

    private final BluetoothGattCallback CB = new BluetoothGattCallback() {

        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int ns) {
            try {
                log("连接状态 status=" + status + " state=" + (ns == 2 ? "CONNECTED" : ns == 0 ? "DISCONNECTED" : ns));
                if (ns == BluetoothProfile.STATE_CONNECTED) {
                    svcRequested = false;
                    state = S_CONNECTING;
                    fire();
                    // 官方 LUMIX Lab 3.x 请求 MTU 57；旧线保留原策略。
                    g.requestMtu(isLabGen(camName) ? 57 : 517);
                    // G100D / S5 这一代（非 Lab 机型）需要先配对，否则 discoverServices
                    // 会返回 true 但永远不回调（实测 G100D：30 秒无 onServicesDiscovered）。
                    if (!isLabGen(camName) && g.getDevice() != null
                            && g.getDevice().getBondState() == BluetoothDevice.BOND_NONE) {
                        H.postDelayed(new Runnable() {
                            @Override public void run() {
                                try {
                                    boolean b = target != null && target.createBond();
                                    log("发起 BLE 配对 createBond -> " + b + "（相机若弹确认请点允许）");
                                } catch (Throwable t) {
                                    log("createBond 失败 " + t);
                                }
                            }
                        }, 1200);
                    }
                    // MTU 回调有的机器不来，4 秒兜底也要把服务发现推起来
                    H.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (state == S_CONNECTING && G != null && !svcRequested) {
                                log("没等到 MTU 回调，直接发现服务");
                                svcRequested = true;
                                startDiscover(G, 0);
                            }
                        }
                    }, 4000);
                } else if (ns == BluetoothProfile.STATE_DISCONNECTED) {
                    closeGatt();
                    if (state != S_IDLE) {
                        state = S_IDLE;
                        lastError = explain(status);
                        log("相机断开 → " + lastError);
                        fire();
                        // 掉线自动重连一次（相机被别的 App 抢走时多半连不上，别死循环）
                        long now = android.os.SystemClock.elapsedRealtime();
                        boolean justBonded = lastBondAt != 0 && now - lastBondAt < 12000;
                        if (justBonded || bondState == BluetoothDevice.BOND_BONDING) {
                            // 配对刚完成时系统会重建链路，这一次断开是正常的，不算失败
                            log("配对刚结束，系统在重建链路 → 2.5 秒后自动接回，不计入失败");
                            closeGatt();
                            state = S_IDLE;
                            fire();
                            H.postDelayed(new Runnable() {
                                @Override public void run() {
                                    if (state == S_IDLE && G == null) scan();
                                }
                            }, 2500);
                            return;
                        }
                        // 其它情况：等相机把上一条链路收干净再扫，成功率明显高。
                        if (status != 133) failAndRetry();
                    }
                }
            } catch (Throwable t) { log("连接回调异常 " + t); }
        }

        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            log("MTU=" + mtu + " status=" + status);
            if (svcRequested) return;
            svcRequested = true;
            startDiscover(g, 0);
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            try {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("服务发现失败 status=" + status);
                    state = S_IDLE; lastError = "服务发现失败"; fire(); return;
                }
                if (!index(g)) {
                    log("这台相机没有 LUMIX Lab 的登记服务（" + camName + "）");
                    log("→ 请在相机菜单里开 Wi-Fi（Remote Shooting & View），把屏幕上的 SSID/密码手填到下面");
                    lastError = "需要手动 Wi-Fi";
                    closeGatt();
                    state = S_IDLE;
                    fire();
                    return;
                }
                // 能走到这里说明这台确实有 Lab 登记服务，这时候才值得记住
                if (camName.length() > 0) lastCamName = camName;
                // 官方 3.1.0 先启用服务内所有 NOTIFY，再初始化关键通道。
                BluetoothGattService allSvc = g.getService(SVC_MAIN);
                if (allSvc != null) {
                    for (BluetoothGattCharacteristic c : allSvc.getCharacteristics()) {
                        if ((c.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                            try { g.setCharacteristicNotification(c, true); } catch (Throwable ignored) { }
                        }
                    }
                }
                state = S_REGISTERING;
                fire();
                log("登记前先启用官方新照片通知");
                final int registrationAttempt = attempt;
                final UUID[] notifyOrder = new UUID[]{CH_AUTO_OBJ, CH_IMAGE_NTF, CH_AUTO_START_NTF,
                        CH_SHOT_NTF, CH_OP_NTF, CH_AP_STATE, CH_AM_RES};
                for (int ni = 0; ni < notifyOrder.length; ni++) {
                    final UUID nu = notifyOrder[ni];
                    H.postDelayed(new Runnable() {
                        @Override public void run() { if (attempt == registrationAttempt) notifyOn(g, nu); }
                    }, ni * 300L);
                }
                H.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (state != S_REGISTERING || attempt != registrationAttempt) return;
                        log("通知订阅阶段结束，开始登记，读 seed");
                        if (!g.readCharacteristic(cSeed)) log("读 seed 请求未接受");
                    }
                }, notifyOrder.length * 300L);
            } catch (Throwable t) { log("服务发现回调异常 " + t); }
        }

        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int st) {
            try {
                byte[] v = c.getValue();
                if (CH_SEED.equals(c.getUuid())) {
                    if (st != 0 || v == null || v.length < 4) {
                        log("读 seed 失败 st=" + st);
                        state = S_IDLE; lastError = "读 seed 失败"; fire(); return;
                    }
                    register(g, v);
                    return;
                }
                if (CH_AUTO_GET_SETTING.equals(c.getUuid())) {
                    if (st == 0 && v != null && v.length > 0) {
                        int setting = v[0] & 255;
                        onAutoSettingRead(setting);
                        // 官方 Lz5/y1.c([B) 只看 byte[0]：==1 → 置"设置已开启"，否则清掉。
                        log("SETTING raw=" + hex(v) + " → enabled=" + (setting == 1));
                    } else {
                        // 失败不清 pending：交给 250ms 重试继续顶
                        log("读取 AUTO_TRANSFER_GET_SETTING 失败 st=" + st + " raw=" + hex(v)
                                + "（将重试）");
                    }
                    return;
                }
                if (CH_SSID.equals(c.getUuid())) {
                    wifiSsid = v == null ? "" : clean(new String(v)).trim();
                    log("相机热点名 = " + wifiSsid);
                    if (wifiPass.length() > 0) { fire(); maybeWifi(); }
                    return;
                }
                if (CH_WIFI_PW.equals(c.getUuid())) {
                    wifiPass = decodeWifiPassword(seed4, v == null ? new byte[0] : v);
                    log("相机热点密码已解码，长度=" + wifiPass.length() + "（值已脱敏）");
                    if (wifiSsid.length() > 0) { fire(); maybeWifi(); }
                    return;
                }
                String s = v == null ? "" : new String(v).trim();
                if (CH_MODEL.equals(c.getUuid())) {
                    model = clean(s);
                    if (state == S_VERIFYING) { markReady(); return; }
                }
                if (CH_FW.equals(c.getUuid())) firmware = clean(s);
                if (CH_SERIAL.equals(c.getUuid())) serial = clean(s);
                fire();
            } catch (Throwable t) { log("读回调异常 " + t); }
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int st) {
            if (st != 0) log("写 " + shortU(c.getUuid()) + " 回执异常 st=" + st);
            if (busy && awaiting) { awaiting = false; busy = false; q.poll(); afterOp(); }
            else if (busy) { log("忽略一笔无响应写的迟到回调"); }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            String hx = hex(v);
            UUID u = c.getUuid();
            if (CH_AUTO_OBJ.equals(u)) {
                log("相机：官方 AUTO_TRANSFER_OBJ 新对象通知 " + hx);
                // 官方 Lab 收到此通知后广播 AUTO_TRANSFER，再读取 transfer/count 和 transfer/info。
                WifiPage.onAutoTransferObject();
            }
            else if (CH_AUTO_START_NTF.equals(u)) {
                // ★ 这是状态机，不是布尔。官方 Lab 3.1.0 的 H5.d.onCharacteristicChanged：
                //   0=空操作（官方比较链无 0 分支）/ 1=启动 / 2 和 3=要求读 AUTO_TRANSFER_GET_SETTING / 4,5=错误。
                //   0.5.22 写成 started=(v==1)，相机下发 2 时被当成停止且不读设置，
                //   随后相机 status=19 主动断链。
                int val = v == null || v.length == 0 ? -1 : (v[0] & 255);
                AutoTransferState.Action act = AutoTransferState.actionFor(val);
                switch (act) {
                    case NOOP:
                        // 官方对 0 不做任何状态变更；这里也不清 started，避免下一轮又去写官方没有的 01。
                        log("官方自动传输通知 value=" + val + " → " + AutoTransferState.label(act)
                                + "，保持 started=" + autoTransferStarted + "；raw=" + hx);
                        break;
                    case STOP:
                        autoTransferStarted = false;
                        log("官方自动传输通知 value=" + val + " → " + AutoTransferState.label(act)
                                + "，已清启动标记；raw=" + hx);
                        break;
                    case START:
                        autoTransferStarted = true;
                        log("官方自动传输通知 value=" + val + " → " + AutoTransferState.label(act)
                                + "（官方状态 1），顺带读一次待传设置做诊断；raw=" + hx);
                        readAutoTransferSetting(g);
                        break;
                    case REFRESH_SETTING:
                        // 绝不能动 autoTransferStarted：相机这时是让我们"读设置"，不是让我们停。
                        log("相机请求读取自动待传设置（官方状态 2）：保持 started=" + autoTransferStarted
                                + "；raw=" + hx);
                        break;
                    case READY:
                        log("官方自动传输通知 value=" + val + " → " + AutoTransferState.label(act)
                                + "（官方状态 3），保持 started=" + autoTransferStarted + "；raw=" + hx);
                        break;
                    case ERROR:
                        autoTransferStarted = false;
                        log("官方自动传输通知 value=" + val + " → " + AutoTransferState.label(act)
                                + "（官方状态 " + val + "），已清启动标记；raw=" + hx);
                        break;
                    default:
                        log("官方自动传输通知 value=" + val + " → " + AutoTransferState.label(act)
                                + "，不改 started=" + autoTransferStarted + "；raw=" + hx);
                        break;
                }
                if (AutoTransferState.shouldReadSetting(val)) {
                    log("官方状态 " + val + " 要求读取 " + shortU(CH_AUTO_GET_SETTING));
                    readAutoTransferSetting(g);
                }
            }
            else if (CH_IMAGE_NTF.equals(u) && v != null && v.length > 0) {
                int val = v[0] & 255;
                log("官方相机发图通知（IMAGE_TRANSFER_NOTIFICATION）：value=" + val);
                if (val == 2) WifiPage.onCameraImageTransfer();
            }
            else if (CH_SHOT_NTF.equals(u)) {
                log("相机：快门结果 " + hx);
                ShotListener l = shotListener;
                if (l != null) l.onShot();
            }
            else if (CH_OP_NTF.equals(u)) log("相机：机身状态 " + hx);
            else if (CH_AP_STATE.equals(u)) log("相机：AP 状态 " + hx);
            else if (CH_AM_RES.equals(u)) log("相机：动作结果 " + hx);
        }    };

    /** 连错机型时换下一台候选，别让用户自己去列表里找 */
    private void tryNextCandidate() {
        Dev next = null;
        synchronized (candidates) {
            if (!candidates.isEmpty()) next = candidates.remove(0);
        }
        if (G != null) { try { G.close(); } catch (Throwable ignored) { } G = null; }
        state = S_IDLE;
        fire();
        if (next != null) {
            log("换下一台试试：" + next.name);
            connect(next.dev, next.name);
        } else {
            lastError = "附近没有支持 Lab 的相机";
            fire();
        }
    }

    private static String clean(String s) {
        int i = s.indexOf('\0');
        return i >= 0 ? s.substring(0, i) : s;
    }

    private static String explain(int status) {
        switch (status) {
            case 133: return "连接被拒（相机可能正被 LUMIX Lab 连着）";
            case 8:   return "连接超时，相机不在范围";
            case 19:  return "相机主动断开";
            case 255: return "连接失败";
            default:  return "断开 status=" + status;
        }
    }

    private boolean index(BluetoothGatt g) {
        BluetoothGattService s = g.getService(SVC_MAIN);
        if (s == null) { log("没有主服务 " + SVC_MAIN); return false; }
        cSeed = s.getCharacteristic(CH_SEED);
        cUuid = s.getCharacteristic(CH_APP_UUID);
        cInfo = s.getCharacteristic(CH_APP_INFO);
        cFriend = s.getCharacteristic(CH_FRIENDLY);
        cPair = s.getCharacteristic(CH_PAIR);
        cMode = s.getCharacteristic(CH_MODE);
        cShoot = s.getCharacteristic(CH_SHOOT);
        cRcmd = s.getCharacteristic(CH_RCMD);
        cHb = s.getCharacteristic(CH_HB);
        cModel = s.getCharacteristic(CH_MODEL);
        return cSeed != null && cUuid != null && cInfo != null && cFriend != null
                && cPair != null && cMode != null && cShoot != null;
    }

    private void notifyOn(BluetoothGatt g, UUID u) {
        try {
            log("开始订阅特征 " + u);
            BluetoothGattCharacteristic c = g.getService(SVC_MAIN) == null
                    ? null : g.getService(SVC_MAIN).getCharacteristic(u);
            if (c == null) { log("相机没有通知特征 " + u); return; }
            boolean localNotify = g.setCharacteristicNotification(c, true);
            log("特征已找到 " + shortU(u) + "，props=" + c.getProperties() + "，localNotify=" + localNotify);
            boolean indicate = (c.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
                    && (c.getProperties() & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
            byte[] enable = indicate ? android.bluetooth.BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    : android.bluetooth.BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
            android.bluetooth.BluetoothGattDescriptor d =
                    c.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"));
            if (d == null) { log("特征没有标准 CCCD " + u); return; }
            boolean accepted;
            if (Build.VERSION.SDK_INT >= 33) {
                accepted = g.writeDescriptor(d, enable) == 0;
            } else {
                d.setValue(enable);
                accepted = g.writeDescriptor(d);
            }
            log("订阅 " + (CH_IMAGE_NTF.equals(u) ? "IMAGE_TRANSFER_NOTIFICATION" : shortU(u))
                    + "，写入已接受=" + accepted);
        } catch (Throwable t) { log("订阅通知失败 " + t); }
    }
    // ================= 登记 =================

    private void register(BluetoothGatt g, byte[] seed) {
        seed4 = seed == null ? null : seed.clone();
        byte[] id = clientUuid();
        byte[] appUuid = fit(xorRev(seed, encodeProtocolString(id)), 20);
        byte[] info = padded(APP_INFO, 32);
        // 协议串本身已经按 4 字节块编码；不能再额外补到 20B。
        // 连接名与 M3.BRAND 保持一致；协议串自描述长度，9 字节编码后 16B，仍在单次写入范围内
        byte[] friendly = xorRev(seed, encodeProtocolString(utf8("DarkRoom")));

        log("seed=" + hex(seed) + "  身份=" + hex(id));
        log("登记三笔：APP_UUID " + appUuid.length + "B / APP_INFO " + info.length
                + "B / FRIENDLY " + friendly.length + "B");

        q.clear();
        busy = false;
        enqueue(cUuid, appUuid, 0, "APP_UUID");
        enqueue(cInfo, info, 350, "APP_INFO");
        enqueue(cFriend, friendly, 350, "FRIENDLY");
        enqueue(cPair, new byte[]{0x02}, 350, "提交注册");
        // ACTION_MODE=01 是"切远程模式 + 开 AP"。默认**不发**：相机会长出一个 Wi-Fi
        // 热点，安卓存过的话会自动连过去、把网顶掉。是否需要它才能按快门，
        // 目前证据不足（开着测过三枪也没拍下来），所以先关着，界面上留了开关单独验证。
        // ★ 无条件发送。20:12 那次能拍下来的配置里这一笔是发着的，
        //   而它之前受一个开关控制、会被存储里的旧值干扰 —— 导致"以为开着其实没发"。
        //   代价是相机会跟着开一个 Wi-Fi 热点；手机只有在系统里存过那个热点时才会自动连过去，
        //   不想被抢网就去 Wi-Fi 设置里把它「忘记」一次。
        // 默认不碰 ACTION_MODE：这条命令会让相机开 AP。
        // 只有用户在图库/实时传输/取景模式里明确点“开启 Wi-Fi”时才发。
        if (openAp) {
            if (shouldRequestAp()) {
                enqueue(cMode, new byte[]{0x01}, 350, "用户选择 Wi-Fi：开 AP");
            } else {
                log("本次连接已开过 AP，跳过重复 ACTION_MODE（重复写会重置相机 Wi-Fi）");
            }
            openAp = false;
        } else {
            log("仅 BLE 登记，不发 ACTION_MODE，不主动开 AP");
        }

    }

    /** 读相机热点凭据：连上它才能走 HTTP 拍照 */
    /** 手动补读一次热点凭据（自动读取失败时用） */
    public void readWifiNow() { readWifi(); }

    private void maybeWifi() {
        if (wifiReported) return;
        if (wifiSsid == null || wifiSsid.isEmpty()) return;
        if (wifiPass == null || wifiPass.isEmpty()) return;
        wifiReported = true;
        if (listener != null) listener.onWifi(wifiSsid, wifiPass);
    }

    private void readWifi() {
        if (G == null) return;
        BluetoothGattService svc = G.getService(SVC_MAIN);
        if (svc == null) return;
        if (wifiTries++ < 6 && (!wifiReported)) {
            H.postDelayed(new Runnable() {
                @Override public void run() { readWifi(); }
            }, 2600);
        }
        try {
            BluetoothGattCharacteristic a = svc.getCharacteristic(CH_SSID);
            if (a != null) G.readCharacteristic(a);
        } catch (Throwable t) { log("读 SSID 失败 " + t); }
        H.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    BluetoothGattCharacteristic b = G == null ? null
                            : G.getService(SVC_MAIN).getCharacteristic(CH_WIFI_PW);
                    if (b != null) G.readCharacteristic(b);
                } catch (Throwable t) { log("读密码失败 " + t); }
            }
        }, 400);
    }

    private void readInfo() {
        if (G == null) return;
        BluetoothGattService s = G.getService(SVC_MAIN);
        if (s == null) return;
        try { if (s.getCharacteristic(CH_MODEL) != null) G.readCharacteristic(s.getCharacteristic(CH_MODEL)); } catch (Throwable ignored) { }
        try { if (s.getCharacteristic(CH_FW) != null) G.readCharacteristic(s.getCharacteristic(CH_FW)); } catch (Throwable ignored) { }
        try { if (s.getCharacteristic(CH_SERIAL) != null) G.readCharacteristic(s.getCharacteristic(CH_SERIAL)); } catch (Throwable ignored) { }
    }

    /** 编码：1 字节长度 + 内容 + 补 0 到 4 字节块 + 最后一块用 0xff 填满 */
    static byte[] encodeProtocolString(byte[] v) {
        int len = v.length;
        int blockPad = (len % 4 == 0) ? 0 : 4 - (len % 4);
        int total = len + blockPad + 1;
        int finalPad = (total % 4 == 0) ? 0 : 4 - (total % 4);
        total += finalPad;
        byte[] out = new byte[total];
        java.util.Arrays.fill(out, (byte) 0xff);
        out[0] = (byte) (len & 0xff);
        System.arraycopy(v, 0, out, 1, len);
        for (int i = 0; i < blockPad; i++) out[1 + len + i] = 0;
        return out;
    }

    /** 每 4 字节先整体反转，再与 seed 前 4 字节顺序异或 */
    static byte[] xorRev(byte[] key, byte[] enc) {
        byte[] out = new byte[enc.length];
        for (int o = 0; o + 3 < enc.length; o += 4) {
            out[o]     = (byte) (enc[o + 3] ^ key[0]);
            out[o + 1] = (byte) (enc[o + 2] ^ key[1]);
            out[o + 2] = (byte) (enc[o + 1] ^ key[2]);
            out[o + 3] = (byte) (enc[o]     ^ key[3]);
        }
        return out;
    }

    /**
     * 解相机下发的 Wi-Fi 密码。照抄 Pixelshop 的 C5/g.1 实现：
     * 每 4 字节反转，然后**反序**用 seed（key[3]..key[0]），首字节是长度。
     * 注意编码侧是正序 key[0..3] —— 不对称，但这是官方实现的行为。
     */
    /** 稳定的 16 字节客户端身份：ANDROID_ID + 本应用签名派生，卸载重装不变。 */
    static byte[] clientUuid() {
        return clientUuidFromApp();
    }

    /** BLE 登记用的 16 字节身份 → 与 HTTP /auth 完全一致的 UUID 字符串。 */
    public static String clientUuidString() {
        byte[] b = clientUuid();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length; i++) {
            if (i == 4 || i == 6 || i == 8 || i == 10) sb.append('-');
            sb.append(String.format(java.util.Locale.US, "%02x", b[i] & 0xFF));
        }
        return sb.toString();
    }

    static byte[] clientUuidFromApp() {
        String aid = "";
        try {
            if (I != null && I.app != null) {
                aid = android.provider.Settings.Secure.getString(
                        I.app.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
            }
        } catch (Throwable ignored) { }
        if (aid == null) aid = "";
        byte[] out = new byte[16];
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest((aid + "|fish.lumixhub|v1").getBytes("UTF-8"));
            System.arraycopy(d, 0, out, 0, 16);
        } catch (Throwable t) {
            java.util.UUID u = java.util.UUID.randomUUID();
            long hi = u.getMostSignificantBits(), lo = u.getLeastSignificantBits();
            for (int i = 0; i < 8; i++) out[i] = (byte) (hi >> (56 - i * 8));
            for (int i = 0; i < 8; i++) out[8 + i] = (byte) (lo >> (56 - i * 8));
        }
        return out;
    }

    static String decodeWifiPassword(byte[] key, byte[] enc) {
        if (key == null || key.length < 4 || enc == null || enc.length < 4) return "";
        byte[] out = new byte[enc.length];
        for (int o = 0; o + 3 < enc.length; o += 4) {
            out[o]     = (byte) (enc[o + 3] ^ key[3]);
            out[o + 1] = (byte) (enc[o + 2] ^ key[2]);
            out[o + 2] = (byte) (enc[o + 1] ^ key[1]);
            out[o + 3] = (byte) (enc[o]     ^ key[0]);
        }
        int len = out[0] & 0xFF;
        if (len <= 0 || len > out.length - 1) return "";
        try { return new String(out, 1, len, "UTF-8").trim(); }
        catch (Throwable t) { return ""; }
    }

    /** 心跳帧：前 4 字节是递增计数，后面 12 字节固定（取自 Lab 抓包） */
    private static int hbCounter = 0x5818b69a;
    static byte[] hb() {
        hbCounter += 50;
        byte[] b = new byte[]{
                (byte) hbCounter, (byte) (hbCounter >> 8), (byte) (hbCounter >> 16), (byte) (hbCounter >> 24),
                (byte) 0xce, (byte) 0x12, (byte) 0xdf, (byte) 0x12,
                (byte) 0x82, (byte) 0xa1, (byte) 0xfd, (byte) 0x47,
                0x00, 0x00, 0x41, 0x00};
        return b;
    }

    static byte[] fit(byte[] in, int n) {
        byte[] out = new byte[n];
        System.arraycopy(in, 0, out, 0, Math.min(in.length, n));
        return out;
    }

    static byte[] padded(String s, int n) {
        byte[] e = utf8(s);
        byte[] out = new byte[n];
        System.arraycopy(e, 0, out, 0, Math.min(e.length, n));
        return out;
    }

    static byte[] utf8(String s) {
        try { return s.getBytes("UTF-8"); } catch (Throwable t) { return s.getBytes(); }
    }

    // ================= 会话与快门 =================

    private boolean sessionDone;
    private volatile boolean autoTransferStarted;

    /** 官方 AUTO_TRANSFER_GET_SETTING(79780bf7-…) 读回的值；-1 = 还没读到。 */
    public volatile int autoTransferSetting = -1;
    /** 读回 byte[0]==1 → 相机侧"自动待传设置已开启"（官方 Lz5/y1.c([B) 的判定）。 */
    public volatile boolean autoTransferSettingEnabled = false;
    /** 读设置的调度状态：pending 期间不再重复发起，改为有限重试 */
    private volatile boolean autoSettingPending;
    /** 本轮已尝试次数 */
    private int autoSettingTries;
    /** 轮次号：发起/取消时 +1，用来丢弃过期的重试回调 */
    private int autoSettingGen;
    /** 重试间隔与上限：250ms 一次，最多 8 次（≈2s），够相机把回包吐出来 */
    private static final long AUTO_SETTING_RETRY_MS = 250;
    private static final int AUTO_SETTING_MAX_TRIES = 8;

    public void session() {
        if (!ready() || sessionDone) return;
        sessionDone = true;
        log("建立遥控会话（照 Lab 抓包：心跳 → 01 → 02）");
        enqueue(cHb, hb(), 0, "心跳", false);
        enqueue(cShoot, new byte[]{0x01}, 120, "会话01", false);
        enqueue(cShoot, new byte[]{0x02}, 900, "会话02", false);
    }

    /**
     * 拍一张：04 按下 → 05 释放，间隔 300ms。
     * 这一对是验证过的：一对一张，可重复。
     */
    /** 用户选择图库/取景时再让相机开 AP（BLE 常驻，不默认开）。 */
    public void requestAp() {
        if (cMode == null) { log("没有 ACTION_MODE 特征，无法开 AP"); return; }
        openAp = false;
        if (!shouldRequestAp()) {
            log("AP 已请求过，跳过重复 ACTION_MODE（重复写会重置相机 Wi-Fi；15s 后可再请求）");
            return;
        }
        log("按用户选择开 AP（ACTION_MODE=01）");
        enqueue(cMode, new byte[]{0x01}, 0, "手动开启 Wi-Fi AP");
    }

    /** 15s 内只允许写一次 ACTION_MODE；允许用户在相机没开 AP 时稍后重试。 */
    private boolean shouldRequestAp() {
        long now = System.currentTimeMillis();
        if (apRequested && now - apRequestedAt < 15000) return false;
        apRequested = true;
        apRequestedAt = now;
        return true;
    }

    /**
     * 读官方 AUTO_TRANSFER_GET_SETTING。
     *
     * 旧版在写队列 busy 时直接"本次跳过"；真机上状态 2 之后紧接着出现 status=19 断链，
     * 而官方在同一条分支会排这一笔读。现在改为 pending 防重入 + 250ms 有限重试，
     * GATT 换人了就取消，四种结局（已发起 / 读取成功 / 重试中 / 最终跳过）日志可区分。
     */
    private void readAutoTransferSetting(final BluetoothGatt from) {
        if (from == null) return;
        if (autoSettingPending) {
            log("读取 AUTO_TRANSFER_GET_SETTING 已在排队，合并本次请求");
            return;
        }
        autoSettingPending = true;
        autoSettingTries = 0;
        final int gen = ++autoSettingGen;
        log("已发起读取 AUTO_TRANSFER_GET_SETTING（" + shortU(CH_AUTO_GET_SETTING) + "）");
        stepAutoSettingRead(from, gen);
    }

    private void stepAutoSettingRead(final BluetoothGatt from, final int gen) {
        H.postDelayed(new Runnable() {
            @Override public void run() {
                if (!autoSettingPending || gen != autoSettingGen) return;   // 已被读成功/取消
                if (G == null || G != from) {
                    autoSettingPending = false;
                    autoSettingGen++;
                    log("读取 AUTO_TRANSFER_GET_SETTING 取消（GATT 已切换）");
                    return;
                }
                BluetoothGattService svc;
                BluetoothGattCharacteristic ch;
                try {
                    svc = from.getService(SVC_MAIN);
                    ch = svc == null ? null : svc.getCharacteristic(CH_AUTO_GET_SETTING);
                } catch (Throwable t) {
                    log("读取 AUTO_TRANSFER_GET_SETTING 取特征异常 " + t);
                    autoSettingPending = false;
                    autoSettingGen++;
                    return;
                }
                if (ch == null) {
                    autoSettingPending = false;
                    log("读取 AUTO_TRANSFER_GET_SETTING 最终跳过：相机没有该特征");
                    return;
                }
                autoSettingTries++;
                boolean ok = false;
                try {
                    ok = from.readCharacteristic(ch);
                } catch (Throwable t) {
                    log("读取 AUTO_TRANSFER_GET_SETTING 异常 " + t);
                }
                if (ok) {
                    log("读取 AUTO_TRANSFER_GET_SETTING 已发出（第 " + autoSettingTries + " 次），等相机回复");
                } else {
                    log("读取 AUTO_TRANSFER_GET_SETTING 未被接受（第 " + autoSettingTries + " 次），重试中");
                }
                if (autoSettingTries >= AUTO_SETTING_MAX_TRIES) {
                    autoSettingPending = false;
                    log("读取 AUTO_TRANSFER_GET_SETTING 最终跳过：重试 " + autoSettingTries
                            + " 次仍未拿到回复，当前 autoTransferSetting=" + autoTransferSetting);
                    return;
                }
                stepAutoSettingRead(from, gen);
            }
        }, AUTO_SETTING_RETRY_MS);
    }

    /** 读成功：更新 autoTransferSetting 并结束本轮重试。 */
    private void onAutoSettingRead(int value) {
        autoTransferSetting = value;
        autoTransferSettingEnabled = value == 1;
        if (autoSettingPending) log("读取 AUTO_TRANSFER_GET_SETTING 已返回，结束重试");
        autoSettingPending = false;
        autoSettingGen++;   // 让挂着的重试回调失效
        autoSettingTries = 0;
    }

    /** 官方自动传输开关：Wi-Fi 已连接后写 01 启动，02 停止；WRITE_NO_RESPONSE。 */
    public synchronized void startAutoTransfer() {
        if (!ready()) { log("BLE 未就绪，暂时不能启动官方自动传输"); return; }
        if (autoTransferStarted) { log("官方自动传输已启动，跳过重复 01"); return; }
        if (cRcmd == null) { log("相机没有 AUTO_TRANSFER_START_CMD"); return; }
        autoTransferStarted = true;
        log("发送官方 AUTO_TRANSFER_START_CMD=01，启动拍摄后自动待传");
        enqueue(cRcmd, new byte[]{0x01}, 0, "AUTO_TRANSFER_START_CMD=01", false);
    }

    public synchronized void restartAutoTransfer() {
        autoTransferStarted = false;
        startAutoTransfer();
    }

    public synchronized void stopAutoTransfer() {
        autoTransferStarted = false;
        if (!ready() || cRcmd == null) return;
        log("发送官方 AUTO_TRANSFER_START_CMD=02，停止自动待传");
        enqueue(cRcmd, new byte[]{0x02}, 0, "AUTO_TRANSFER_START_CMD=02", false);
    }

    public void shoot() {
        shoot(false);
    }

    /**
     * 拍一张。
     *
     * @param needSession 是否为 Lab 线（S9 等）先建立遥控会话（心跳 → 0x01 → 0x02）。
     *   这套字节是照 S9 抓包得来的：S9 必须先有会话，否则 04/05 快门字节发出去
     *   相机不认（现象就是只有灯闪、相机不拍）。
     *   <b>老机型必须传 false</b> —— 它们本来就不需要这套会话，多发的 0x01/0x02
     *   属于未验证字节，可能干扰它们本来正常工作的快门通道。
     */
    public void shoot(boolean needSession) {
        if (!ready()) { log("相机没就绪，跳过拍照"); return; }
        // 队列是 FIFO，会话命令会排在快门前面自动跑完。
        if (needSession && !sessionDone) {
            log("首次拍照：先建立遥控会话再按快门");
            session();
        }
        // ★ 04 = 按下，05 = 释放，间隔 300ms。
        //   这个序列经真机实拍验证：一对字节对应一张照片，可重复。
        //   注意别和 05→04 的顺序混用 —— 那是另一条通道上的写法。
        log("拍照 04（按下）→ 10ms → 05（释放），无响应写");
        enqueue(cShoot, new byte[]{0x04}, 0, "快门按下", false);
        enqueue(cShoot, new byte[]{0x05}, 10, "快门释放", false);
    }

    // ================= 队列 =================

    private void enqueue(BluetoothGattCharacteristic c, byte[] v, long delay, String tag) {
        enqueue(c, v, delay, tag, true);
    }

    /**
     * @param withResponse 登记必须带响应（要确认相机收下了）；
     *   会话和快门走"无响应写"——原脚本 s9_remote.py 就是这么分的。
     *   两者在 ATT 层是不同 opcode（Write Request vs Write Command），
     *   相机的快门处理只认后者。
     */
    private void enqueue(BluetoothGattCharacteristic c, byte[] v, long delay, String tag,
                         boolean withResponse) {
        if (c == null) { log("队列跳过 " + tag + "（特征为空）"); return; }
        q.add(new Op(c, v, delay, tag, withResponse));
        pump();
    }

    private void pump() {
        if (busy) { log("队列：上一笔还没回执，等它"); return; }
        if (G == null) { log("队列：GATT 为空，发不出去"); return; }
        final Op op = q.peek();
        if (op == null) return;
        busy = true;
        final long mySeq = ++seq;
        log("队列→ " + op.tag + "（延 " + op.delay + "ms）");
        H.postDelayed(new Runnable() {
            @Override public void run() {
                if (!busy) { log("队列 " + op.tag + " 取消（busy 已被清）"); return; }
                if (G == null) { busy = false; log("队列 " + op.tag + " 放弃（GATT 没了）"); return; }
                boolean ok = doWrite(op);
                awaiting = ok && op.withResponse;
                if (ok) log("队列→ " + op.tag + " 已发出");
                if (!ok) {
                    // ★ 写被拒通常是「上一笔读还在飞」—— GATT 一次只允许一个未完成操作，
                    //   而 readWifi / readAutoTransferSetting 是绕过队列直接读的。
                    //   原来这里直接丢弃，快门那两笔会被静默吞掉，表现就是
                    //   「灯闪了、相机不拍」（LumixFlash 的注释也专门警告过这一点）。
                    //   改成重试几次再放弃。
                    op.tries++;
                    if (op.tries <= 6) {
                        log("队列 " + op.tag + " 被拒（上一笔未完成），第 " + op.tries + " 次重试");
                        busy = false;
                        H.postDelayed(new Runnable() {
                            @Override public void run() { pump(); }
                        }, 90);
                        return;
                    }
                    log("队列 " + op.tag + " 重试 6 次仍被拒，放弃这一笔");
                    busy = false; q.poll(); pump(); return;
                }
                // ★ 无响应写不会带来回执，发出去就算完，立刻推进队列。
                //   否则要等 2.5 秒超时兜底，会话 01→02 会被拖成三秒多，节奏全乱。
                if (!op.withResponse) { awaiting = false; busy = false; q.poll(); afterOp(); return; }
                // 回执没来也要往下走，否则整个队列卡死
                H.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (mySeq == seq && busy) {
                            log("写 " + op.tag + " 超时，继续");
                            awaiting = false; busy = false; q.poll(); afterOp();
                        }
                    }
                }, 2500);
            }
        }, op.delay);
    }

    /**
     * 一笔写完：队列空了就判断登记阶段是否跑完。
     *
     * 这里不直接报"就绪"，而是先读一次型号做存活探测。
     * 相机有时会在登记最后一笔之后把我们悄悄放掉（日志里表现为紧随其后的
     * status=255）。如果这时已经对外宣布"已连接"，用户按快门才发现拍不了。
     * 读得回来才算真连上，读不回来就走重试阶梯。
     */
    private void afterOp() {
        if (!q.isEmpty()) { pump(); return; }
        if (state == S_REGISTERING) {
            state = S_VERIFYING;
            log("登记完成，读一次型号确认链路还活着");
            fire();
            try { if (G != null && cModel != null) G.readCharacteristic(cModel); }
            catch (Throwable t) { log("存活探测发起失败 " + t); }
            H.postDelayed(new Runnable() {
                @Override public void run() {
                    if (state == S_VERIFYING) {
                        log("存活探测超时，当作连接失败处理");
                        failAndRetry();
                    }
                }
            }, 2200);
        }
    }

    private void markReady() {
        linking = false;
        state = S_READY;
        lastError = "";
        log("相机就绪：登记 + 存活探测都通过");
        retried = 0;
        fire();
        if (listener != null) listener.onReady(CamBle.this);
        // 相机进入远程模式后才会开热点；等它稳定一下再读 SSID/密码
        H.postDelayed(new Runnable() {
            @Override public void run() { readWifi(); }
        }, 2500);
    }

    /** 连接/登记/探测任一环节失败时走这里：退避后重来，最多三轮 */
    private void failAndRetry() {
        closeGatt();
        state = S_IDLE;
        if (retried < 3) {
            retried++;
            long wait = 2500L * retried;
            lastError = "连接不稳定，正在重试 " + retried + "/3";
            log(lastError + "（等 " + wait + "ms 再扫）");
            fire();
            H.postDelayed(new Runnable() {
                @Override public void run() {
                    if (state != S_IDLE) return;
                    pendingName = lastConnectName;
                    scan();
                }
            }, wait);
        } else {
            lastError = "连接失败，已重试 3 次";
            log(lastError + "：把相机蓝牙关一下再开，或把 LUMIX Lab 强停");
            fire();
        }
    }

    private boolean doWrite(Op op) {
        try {
            op.c.setWriteType(op.withResponse
                    ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            op.c.setValue(op.v);
            boolean ok = G.writeCharacteristic(op.c);
            if (!ok) log("写 " + op.tag + " 被拒（前一笔未完成）");
            return ok;
        } catch (Throwable t) {
            log("写 " + op.tag + " 异常 " + t);
            return false;
        }
    }

    // ================= 收尾 =================

    public void disconnect() {
        log("主动断开相机");
        sessionDone = false;
        try { if (G != null) G.disconnect(); } catch (Throwable ignored) { }
        closeGatt();
        state = S_IDLE;
        fire();
    }

    private void closeGatt() {
        autoTransferStarted = false;
        autoTransferSetting = -1;
        autoTransferSettingEnabled = false;
        autoSettingPending = false;
        autoSettingTries = 0;
        autoSettingGen++;          // 让挂着的重试回调失效
        wifiReported = false;
        wifiTries = 0;
        wifiSsid = "";
        wifiPass = "";
        linking = false;
        attempt++;                 // 让所有已挂的看门狗失效
        sessionDone = false;
        q.clear();
        busy = false;
        try { if (G != null) G.close(); } catch (Throwable ignored) { }
        G = null;
    }

    /** 谁调的？只取本类的几层方法名，够定位了 */
    static String caller() {
        StackTraceElement[] st = new Throwable().getStackTrace();
        StringBuilder b = new StringBuilder();
        int n = 0;
        for (int i = 2; i < st.length && n < 3; i++) {
            if (!st[i].getClassName().startsWith("com.fish.lumixflash.Cam")) continue;
            if (b.length() > 0) b.append('<');
            String cn = st[i].getClassName();
            int d = cn.indexOf('$');
            if (d > 0) b.append(cn.substring(d)).append('.');
            b.append(st[i].getMethodName());
            n++;
        }
        return b.length() == 0 ? "?" : b.toString();
    }

    static String shortU(UUID u) {
        String s = u.toString();
        return s.length() >= 8 ? s.substring(0, 8) : s;
    }

    static String hex(byte[] b) {
        if (b == null) return "null";
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.US, "%02x ", x));
        return s.toString().trim();
    }
}
