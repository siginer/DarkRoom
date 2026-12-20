package com.fish.lumixhub.lamp;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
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
import android.util.Log;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * 灯侧：扫描 → 连接 → 武装 → 闪光。
 *
 * 协议来自 Insta360 Flash 的真机实测：
 *   控制帧 FE EF FE <cmd> 00 <len> <载荷>，写 CE81
 *   E1 = 通道/武装（mode 0 白光=闪光用；mode 1 色温=常亮补光）
 *   E2 = 闪光（start, 亮度, 亮多久 u16 LE, 延迟 u16 LE）
 *   上报 FC EF FE E0/CE，走 CE82
 *
 * 两条硬规则（踩过才知道）：
 *   1. 必须先 E1 武装，否则 E2 会被整帧丢弃、而且不报错。
 *   2. 亮度低于 12 会被静默忽略。
 *
 * ★ 扫描必须用 BluetoothAdapter.startDiscovery()，不能用 BluetoothLeScanner。
 *   这盏灯的广播特性和 LE 扫描通道不兼容，startScan 怎么调参数都是零命中，
 *   而系统发现一次就能看到。原因未深究，工程结论就一条：找灯走 startDiscovery。
 */
public final class Lamp {

    public static final int S_IDLE = 0;
    public static final int S_SCANNING = 1;
    public static final int S_CONNECTING = 2;
    public static final int S_READY = 3;

    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final int KEEPALIVE_MS = 5000;
    private static final int DISC_MS = 13000;
    /** 先跑 LE 扫描的时间；之后切系统发现（两者同时跑会互相打断） */
    private static final int LE_MS = 6000;
    private static final long GAP = 250;

    public static final class Dev {
        public final String name;
        public final String addr;
        public final int rssi;
        final BluetoothDevice dev;
        Dev(String n, String a, int r, BluetoothDevice d) { name = n; addr = a; rssi = r; dev = d; }
        public String label() { return (name == null || name.length() == 0 ? "(无名)" : name) + "  " + rssi + "dBm"; }
    }

    private static final String TAG = "FishLamp";
    private static Lamp I;
    private static SharedPreferences sp;
    private static final Handler H = new Handler(Looper.getMainLooper());

    private Context app;
    private BluetoothAdapter A;
    private BluetoothGatt G;
    private BluetoothGattCharacteristic wc, nc, kc;

    public int state = S_IDLE;
    public String lastError = "";
    public int battery = -1;
    public boolean charging;
    public boolean armed;
    public boolean filling;

    private final ArrayList<Dev> found = new ArrayList<Dev>();
    /** 扫到但认不出是灯的设备：照样列给用户手动选，不再丢掉 */
    private final ArrayList<Dev> others = new ArrayList<Dev>();
    private final ArrayList<Runnable> watchers = new ArrayList<Runnable>();
    private BroadcastReceiver rx;
    private int retry;
    private boolean closed;
    private long busyUntil;

    // LE 扫描兜底：新手机上系统发现（startDiscovery）扫不到纯 BLE 设备时靠它
    private BluetoothLeScanner LS;
    private boolean leOn;
    private final HashSet<String> seenAddrs = new HashSet<String>();

    private Lamp(Context c) { app = c.getApplicationContext(); }

    public static void init(Context c) {
        if (c != null && sp == null) sp = c.getApplicationContext().getSharedPreferences("lumix_hub_lamp", 0);
        if (I == null && c != null) I = new Lamp(c);
    }

    private static String pref(String k, String d) {
        try { String v = sp == null ? d : sp.getString(k, d); return v == null ? d : v; }
        catch (Throwable t) { return d; }
    }

    private static int prefInt(String k, int d) {
        try { return sp == null ? d : sp.getInt(k, d); } catch (Throwable t) { return d; }
    }

    private static void put(String k, String v) {
        try { if (sp != null) sp.edit().putString(k, v).apply(); } catch (Throwable ignored) { }
    }

    private static void putInt(String k, int v) {
        try { if (sp != null) sp.edit().putInt(k, v).apply(); } catch (Throwable ignored) { }
    }

    public static Lamp get() { return I; }

    public static void watch(Runnable r) {
        if (I == null || r == null) return;
        if (!I.watchers.contains(r)) I.watchers.add(r);
    }

    public static void unwatch(Runnable r) { if (I != null) I.watchers.remove(r); }

    private void fire() {
        if (watchers.isEmpty()) return;
        final Runnable[] arr = watchers.toArray(new Runnable[0]);
        H.post(new Runnable() {
            @Override public void run() {
                for (Runnable r : arr) { try { r.run(); } catch (Throwable ignored) { } }
            }
        });
    }

    /** 适配器只在 scan() 里初始化过，开机直接连记忆地址时会拿到 null —— 静默失败 */
    private boolean ensureAdapter() {
        if (A == null) {
            BluetoothManager m = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
            A = m == null ? null : m.getAdapter();
        }
        if (A == null || !A.isEnabled()) {
            lastError = "蓝牙未打开";
            Log.i(TAG, "灯：蓝牙不可用，连不了");
            fire();
            return false;
        }
        return true;
    }

    public boolean ready() { return state == S_READY && G != null && wc != null; }
    public boolean scanning() { return state == S_SCANNING; }
    public boolean busyLink() { return state == S_CONNECTING; }

    public List<Dev> found() {
        synchronized (found) { return new ArrayList<Dev>(found); }
    }

    /** 附近扫到、但没被认成灯的蓝牙设备（按信号强弱排序）。 */
    public List<Dev> others() {
        synchronized (others) { return new ArrayList<Dev>(others); }
    }

    /** 这一轮扫描一共见过多少个蓝牙地址（不分像不像灯）。 */
    public int seenCount() {
        synchronized (seenAddrs) { return seenAddrs.size(); }
    }

    public String mac() { return pref("mac", ""); }
    public String lampName() { return pref("name", ""); }

    public String statusText() {
        switch (state) {
            case S_SCANNING: return "搜索中";
            case S_CONNECTING: return "连接中";
            case S_READY:
                // 电量单独走下一行（lampInfo），这里只报身份和状态，避免同一块里出现两遍
                String n = lampName();
                return "已连接" + (n.length() > 0 ? " · " + n : "")
                        + (filling ? " · 常亮" : "");
            default: return lastError.length() > 0 ? lastError : "未连接";
        }
    }

    // ================= 扫描（系统发现，不是 LE 扫描）=================

    public void scan() {
        if (!ensureAdapter()) return;
        // 系统发现会打断 LE 扫描，先把相机那边停掉，避免两边都扫不到
        
        if (G != null) disconnect();
        synchronized (found) { found.clear(); }
        synchronized (others) { others.clear(); }
        state = S_SCANNING;
        lastError = "";
        fire();

        if (rx == null) {
            rx = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent it) {
                    try {
                        String a = it.getAction();
                        if (BluetoothDevice.ACTION_FOUND.equals(a)) {
                            BluetoothDevice d = (BluetoothDevice) it.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                            short r = it.getShortExtra(BluetoothDevice.EXTRA_RSSI, (short) -127);
                            // 广播里带的名字最准：没配对过的设备 getName() 常常是 null
                            String en = null;
                            try { en = it.getStringExtra(BluetoothDevice.EXTRA_NAME); } catch (Throwable ignored) { }
                            take(d, r, null, en);
                        } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(a)) {
                            Log.i(TAG, "系统发现结束，共 " + found.size() + " 个候选");
                        }
                    } catch (Throwable ignored) { }
                }
            };
            IntentFilter f = new IntentFilter();
            f.addAction(BluetoothDevice.ACTION_FOUND);
            f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
            try {
                if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(rx, f, Context.RECEIVER_EXPORTED);
                else app.registerReceiver(rx, f);
            } catch (Throwable t) { Log.i(TAG, "注册发现广播失败 " + t); rx = null; }
        }

        synchronized (seenAddrs) { seenAddrs.clear(); }

        // 先跑 LE 扫描（无过滤 + 低延迟）：新手机上系统发现扫不到纯 BLE 设备，全靠它。
        // 两者不同时跑 —— 系统发现会打断 LE 扫描，所以 LE 先跑 LE_MS，之后再切系统发现。
        if (startLe()) H.postDelayed(startClassicTask, LE_MS);
        else startClassic();
        H.postDelayed(stopScan, DISC_MS);
    }

    private final Runnable startClassicTask = new Runnable() {
        @Override public void run() { if (state == S_SCANNING) startClassic(); }
    };

    private boolean startLe() {
        try {
            if (A == null) return false;
            LS = A.getBluetoothLeScanner();
            if (LS == null) { Log.i(TAG, "没有 LE 扫描器，直接走系统发现"); return false; }
            ScanSettings st = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            LS.startScan(null, st, LSCB);
            leOn = true;
            Log.i(TAG, "开始 LE 扫描（无过滤，低延迟）");
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "LE 扫描启动失败 " + t);
            leOn = false;
            return false;
        }
    }

    private void stopLe() {
        if (!leOn) return;
        leOn = false;
        try { if (LS != null) LS.stopScan(LSCB); } catch (Throwable ignored) { }
    }

    private void startClassic() {
        stopLe();
        try {
            if (A.isDiscovering()) A.cancelDiscovery();
            boolean ok = A.startDiscovery();
            Log.i(TAG, "开始系统发现 ok=" + ok + "（约 12 秒）");
            if (!ok) { state = S_IDLE; lastError = "发现启动失败"; fire(); return; }
        } catch (Throwable t) {
            Log.i(TAG, "startDiscovery 异常 " + t);
            state = S_IDLE; lastError = "发现异常"; fire(); return;
        }
    }

    private final ScanCallback LSCB = new ScanCallback() {
        @Override public void onScanResult(int callbackType, ScanResult result) {
            try {
                if (result == null) return;
                take(result.getDevice(), result.getRssi(), result.getScanRecord());
            } catch (Throwable ignored) { }
        }

        @Override public void onScanFailed(int errorCode) {
            Log.i(TAG, "LE 扫描失败 code=" + errorCode);
            leOn = false;
            if (state == S_SCANNING) H.post(startClassicTask);
        }
    };

    private final Runnable stopScan = new Runnable() {
        @Override public void run() { stopScan0(); }
    };

    private void stopScan0() { stopScan0(false); }

    /** 只收摊扫描相关的定时器 / 广播 / LE 扫描（不动连接状态）。 */
    private void cancelScanWork() {
        H.removeCallbacks(stopScan);
        H.removeCallbacks(startClassicTask);
        stopLe();
        try { if (A != null && A.isDiscovering()) A.cancelDiscovery(); } catch (Throwable ignored) { }
        if (rx != null) { try { app.unregisterReceiver(rx); } catch (Throwable ignored) { } rx = null; }
    }

    /** @param byUser 用户点了「停止扫描」：不再往状态栏写「没扫到」那类判读文案 */
    private void stopScan0(boolean byUser) {
        boolean was = state == S_SCANNING;
        cancelScanWork();
        if (was) state = S_IDLE;
        int n;
        synchronized (found) { n = found.size(); }
        int m;
        synchronized (others) { m = others.size(); }
        int raw;
        synchronized (seenAddrs) { raw = seenAddrs.size(); }
        Log.i(TAG, "灯扫描结束" + (byUser ? "（手动终止）" : "")
                + "：候选灯 " + n + " 个，其他设备 " + m + " 个（附近蓝牙设备 " + raw + " 个）");
        if (was && n == 0) {
            if (byUser) lastError = "";
            else lastError = raw > 0
                    ? "没识别出灯，附近有 " + raw + " 个蓝牙设备，可在下面手动选择"
                    : "没扫到任何蓝牙设备（确认灯已开机、蓝牙权限已给全）";
        }
        fire();
    }

    /** 手动终止扫描（页面上的「终止扫描」按钮）。 */
    public void stopScanPublic() { if (state == S_SCANNING) stopScan0(true); }

    private void take(BluetoothDevice d, int rssi) { take(d, rssi, null, null); }

    private void take(BluetoothDevice d, int rssi, ScanRecord rec) { take(d, rssi, rec, null); }

    /**
     * 记一台扫到的设备。
     *
     * <p>名字按「广播 EXTRA_NAME → LE 广播包 → 系统缓存 getName()」取：新手机上没配对过的设备
     * {@code getName()} 常常直接返回 null，旧顺序会把它当无名设备，灯就这么被漏掉了。</p>
     *
     * <p>认不出是灯的设备不再丢，统一进 {@link #others}，由页面列出来让用户手动选。</p>
     */
    private void take(BluetoothDevice d, int rssi, ScanRecord rec, String extraName) {
        if (d == null) return;
        String addr = d.getAddress();
        if (addr == null) return;
        synchronized (seenAddrs) { seenAddrs.add(addr.toUpperCase(Locale.US)); }

        String nm = extraName == null ? "" : extraName;
        if (nm.length() == 0 && rec != null) {
            try { String s = rec.getDeviceName(); if (s != null) nm = s; } catch (Throwable ignored) { }
        }
        if (nm.length() == 0) {
            try { String s = d.getName(); if (s != null) nm = s; } catch (Throwable ignored) { }
        }
        nm = nm.trim();

        String ln = nm.toLowerCase(Locale.US);
        boolean ours = ln.contains("insta360") || ln.contains("flash") || ln.contains("light");
        // 名字拿不到时（新手机上常见：没配对过、广播里没带名字），按灯的服务短号 ce80~ce8f 认
        if (!ours && rec != null) {
            try {
                List<ParcelUuid> uu = rec.getServiceUuids();
                if (uu != null) {
                    for (ParcelUuid pu : uu) {
                        if (pu != null && isCe8(pu.getUuid())) { ours = true; break; }
                    }
                }
            } catch (Throwable ignored) { }
        }

        if (ours) {
            boolean changed;
            synchronized (found) { changed = upsert(found, nm, addr, rssi, d); }
            // 之前没认出时记在 others 里，现在认出是灯了，挪走
            boolean moved;
            synchronized (others) { moved = removeAddr(others, addr); }
            if (changed || moved) {
                Log.i(TAG, "发现可能的灯 " + addr + "  " + nm + "  " + rssi + "dBm");
                fire();
            }
            return;
        }

        // 已经认成灯的地址不再回落到 others
        synchronized (found) { if (findAddr(found, addr) != null) return; }
        boolean changed;
        synchronized (others) { changed = upsert(others, nm, addr, rssi, d); }
        if (changed) {
            Log.i(TAG, "未识别设备 " + addr + "  name=" + nm + "  " + rssi + "dBm");
            fire();
        }
    }

    private static Dev findAddr(List<Dev> list, String addr) {
        for (Dev x : list) if (x.addr.equalsIgnoreCase(addr)) return x;
        return null;
    }

    private static boolean removeAddr(List<Dev> list, String addr) {
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).addr.equalsIgnoreCase(addr)) { list.remove(i); return true; }
        }
        return false;
    }

    /** 按地址去重入库；之前没名字、这次有了就换一条。返回列表是否变了。 */
    private static boolean upsert(ArrayList<Dev> list, String nm, String addr, int rssi, BluetoothDevice d) {
        Dev old = findAddr(list, addr);
        if (old != null) {
            if (old.name.length() == 0 && nm.length() > 0) {
                list.remove(old);
                list.add(new Dev(nm, addr, rssi, d));
                sortByRssi(list);
                return true;
            }
            return false;
        }
        list.add(new Dev(nm, addr, rssi, d));
        sortByRssi(list);
        return true;
    }

    private static void sortByRssi(ArrayList<Dev> list) {
        Collections.sort(list, new Comparator<Dev>() {
            @Override public int compare(Dev a, Dev b) { return b.rssi - a.rssi; }
        });
    }

    // ================= 连接 =================

    public void connectTo(String mac, String name) {
        if (mac == null || mac.length() == 0) return;
        if (!ensureAdapter()) return;
        put("mac", mac);
        put("name", name == null ? "" : name);
        retry = 0;
        closed = false;
        BluetoothDevice d = null;
        synchronized (found) {
            for (Dev x : found) if (x.addr.equalsIgnoreCase(mac)) { d = x.dev; break; }
        }
        if (d == null) {
            synchronized (others) {
                for (Dev x : others) if (x.addr.equalsIgnoreCase(mac)) { d = x.dev; break; }
            }
        }
        if (d == null && A != null) {
            try { d = A.getRemoteDevice(mac); } catch (Throwable ignored) { }
        }
        if (d == null) {
            lastError = "拿不到设备对象";
            Log.i(TAG, "灯：getRemoteDevice 失败 " + mac);
            fire();
            return;
        }
        connectDevice(d);
    }

    public void connect() {
        if (mac().length() == 0) { scan(); return; }
        connectTo(mac(), lampName());
    }

    private void connectDevice(BluetoothDevice d) {
        // 连接前先停扫描：发现 / LE 扫描期间 connectGatt 常常直接失败或极慢
        stopScan0();
        if (G != null) { try { G.close(); } catch (Throwable ignored) { } G = null; }
        state = S_CONNECTING;
        lastError = "";
        fire();
        Log.i(TAG, "连接灯 " + d.getAddress());
        try { G = d.connectGatt(app, false, CB, BluetoothDevice.TRANSPORT_LE); }
        catch (Throwable t) {
            Log.i(TAG, "灯 connectGatt 异常 " + t);
            state = S_IDLE; lastError = "连接异常"; fire();
        }
    }

    public void forget() {
        put("mac", "");
        put("name", "");
        disconnect();
        Log.i(TAG, "已忘记这盏灯");
        fire();
    }

    /**
     * 用户主动断开：不管正在扫描、连接中还是已连接，都一口气停干净回到空闲。
     * 页面上的「断开 / 取消连接 / 停止扫描」都走这里；旧 GATT 的迟到回调会被 g != G 挡掉。
     */
    public void disconnect() {
        closed = true;
        cancelScanWork();
        H.removeCallbacks(keepAlive);
        BluetoothGatt g = G;
        G = null;
        wc = null; nc = null; kc = null;
        try { if (g != null) g.disconnect(); } catch (Throwable ignored) { }
        try { if (g != null) g.close(); } catch (Throwable ignored) { }
        state = S_IDLE;
        armed = false;
        filling = false;
        lastError = "";
        retry = 0;
        Log.i(TAG, "灯：已断开 / 已停止扫描");
        fire();
    }

    private final BluetoothGattCallback CB = new BluetoothGattCallback() {

        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int ns) {
            // 已被断开/重连替换掉的旧 GATT 回调迟到：不能让它改掉当前状态或错误文案
            if (g != G) return;
            if (ns == BluetoothProfile.STATE_CONNECTED) {
                retry = 0;
                lastError = "";
                Log.i(TAG, "灯已连上，发现服务");
                try { g.discoverServices(); } catch (Throwable ignored) { }
            } else if (ns == BluetoothProfile.STATE_DISCONNECTED) {
                state = S_IDLE;
                armed = false;
                H.removeCallbacks(keepAlive);
                if (status == 133 || status == 255) lastError = "连接被拒，灯可能被别的 App 连着";
                else if (status != 0) lastError = "灯断开 status=" + status;
                else lastError = "灯已断开";
                Log.i(TAG, lastError);
                fire();
                if (!closed && retry < 4 && status != 133) {
                    long wait = 1200L * (++retry);
                    H.postDelayed(new Runnable() {
                        @Override public void run() { if (!closed && state == S_IDLE) connect(); }
                    }, wait);
                }
            }
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (g != G) return;
            if (status != BluetoothGatt.GATT_SUCCESS) {
                lastError = "灯服务发现失败"; state = S_IDLE; fire(); return;
            }
            wc = null; nc = null; kc = null;
            pick(g);
            if (wc == null) { lastError = "这盏灯没有可写通道"; state = S_IDLE; fire(); return; }
            try {
                int p = wc.getProperties();
                if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                    wc.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                } else {
                    wc.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                }
            } catch (Throwable ignored) { }
            if (nc != null) {
                try {
                    g.setCharacteristicNotification(nc, true);
                    BluetoothGattDescriptor d = nc.getDescriptor(CCCD);
                    if (d != null) {
                        if (Build.VERSION.SDK_INT >= 33) {
                            g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                        } else {
                            d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                            g.writeDescriptor(d);
                        }
                    }
                } catch (Throwable t) { Log.i(TAG, "灯订阅失败 " + t); }
            }
            state = S_READY;
            retry = 0;
            Log.i(TAG, "灯就绪");
            fire();
            H.postDelayed(new Runnable() {
                @Override public void run() { arm(); }
            }, 400);
            H.removeCallbacks(keepAlive);
            H.postDelayed(keepAlive, KEEPALIVE_MS);
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (g != G) return;
            parse(c.getValue());
        }

        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int st) {
            if (g != G) return;
            if (st == 0 && c.getValue() != null) {
                String s = new String(c.getValue()).trim();
                if (s.length() > 0 && !s.startsWith("FC")) { /* 固件版本串，忽略 */ }
            }
        }
    };

    /**
     * 不写死 UUID：遍历所有服务，找短号 ce80~ce8f 里的写/通知/读通道，
     * 短号正好对上 ce81/ce82/ce83 的加权重。换一版硬件也挑得对。
     */
    private void pick(BluetoothGatt g) {
        int bestW = -1, bestN = -1, bestK = -1;
        try {
            for (BluetoothGattService s : g.getServices()) {
                boolean ce8 = isCe8(s.getUuid());
                for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                    int p = c.getProperties();
                    int k = shortUuid(c.getUuid());
                    int base = ce8 ? 10 : 0;
                    boolean canW = (p & (BluetoothGattCharacteristic.PROPERTY_WRITE
                            | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0;
                    boolean canN = (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY
                            | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0;
                    boolean canR = (p & BluetoothGattCharacteristic.PROPERTY_READ) != 0;
                    if (canW) { int sc = base + (k == 0xce81 ? 6 : 0); if (sc > bestW) { bestW = sc; wc = c; } }
                    if (canN) { int sc = base + (k == 0xce82 ? 6 : 0); if (sc > bestN) { bestN = sc; nc = c; } }
                    if (canR) { int sc = base + (k == 0xce83 ? 6 : 0); if (sc > bestK) { bestK = sc; kc = c; } }
                }
            }
        } catch (Throwable t) { Log.i(TAG, "挑通道出错 " + t); }
        Log.i(TAG, "灯通道 写=" + (wc == null ? "无" : shortU(wc.getUuid()))
                + " 通知=" + (nc == null ? "无" : shortU(nc.getUuid()))
                + " 保活=" + (kc == null ? "无" : shortU(kc.getUuid())));
    }

    private static int shortUuid(UUID u) {
        if (u == null) return -1;
        String s = u.toString();
        if (s.length() != 36 || !s.startsWith("0000")
                || !s.endsWith("-0000-1000-8000-00805f9b34fb")) return -1;
        try { return Integer.parseInt(s.substring(4, 8), 16); } catch (Throwable t) { return -1; }
    }

    private static boolean isCe8(UUID u) {
        int k = shortUuid(u);
        return k >= 0xce80 && k <= 0xce8f;
    }

    private final Runnable keepAlive = new Runnable() {
        @Override public void run() {
            if (state == S_READY && G != null && kc != null) {
                try { G.readCharacteristic(kc); } catch (Throwable ignored) { }
                H.postDelayed(this, KEEPALIVE_MS);
            }
        }
    };

    // ================= 帧 =================

    private static byte[] frame(int cmd, byte[] payload) {
        byte[] f = new byte[6 + payload.length];
        f[0] = (byte) 0xFE; f[1] = (byte) 0xEF; f[2] = (byte) 0xFE;
        f[3] = (byte) cmd; f[4] = 0x00; f[5] = (byte) payload.length;
        System.arraycopy(payload, 0, f, 6, payload.length);
        return f;
    }

    private static byte[] e1(int mode, int bright, int v2, int v3) {
        return frame(0xE1, new byte[]{(byte) mode, (byte) bright, (byte) v2, (byte) v3});
    }

    private static byte[] e2(int bright, int pulseMs) {
        int p = Math.max(0, Math.min(pulseMs, 2000));
        return frame(0xE2, new byte[]{
                0x01, (byte) bright,
                (byte) (p & 0xFF), (byte) ((p >> 8) & 0xFF),
                0x00, 0x00});
    }

    private boolean send(byte[] f) {
        if (G == null || wc == null) return false;
        try {
            wc.setValue(f);
            if (!G.writeCharacteristic(wc)) {
                H.postDelayed(new Runnable() {
                    @Override public void run() { send(f); }
                }, 60);
                return false;
            }
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "灯写异常 " + t);
            return false;
        }
    }

    // ================= 动作 =================

    /** 武装到白光通道。熄灯帧本身也是一次武装（mode=0 + v2=1）。 */
    public void arm() {
        if (!ready()) return;
        send(e1(0x00, bright(), 0x01, 0x00));
        armed = true;
        filling = false;
        Log.i(TAG, "灯已武装 " + bright() + "%");
        fire();
    }

    public void off() {
        if (!ready()) return;
        send(e1(0x00, 0x00, 0x01, 0x00));
        armed = true;
        filling = false;
        fire();
    }

    /** 常亮补光（色温通道）。点亮之后 E2 会失效，要重新 arm。 */
    public void fillOn() { fillOn(fillBright()); }

    /** 指定亮度常亮。暗光辅助对焦用低亮度，别晃眼。 */
    public void fillOn(int pct) {
        if (!ready()) return;
        int b = Math.max(15, Math.min(pct, 100));
        send(e1(0x01, b, 0x7C, 0x15));
        armed = false;
        filling = true;
        Log.i(TAG, "补光常亮 " + b + "% 5500K");
        fire();
    }

    public void toggleFill() { if (filling) arm(); else fillOn(); }

    static final class FlashStats {
        int requested, done, dropped;
    }
    public final FlashStats stats = new FlashStats();

    /**
     * 闪一下。
     *
     * 灯闪完还要 busy 约 pulse+120ms，期间再发会被自己的去重吞掉（表现为隔张不闪），
     * 所以这里做了闸门；调用方按 burstGap >= pulse+200 排间隔就安全。
     */
    /** 指定亮度闪一次（TTL 自动档用；普通路径走下面那个读 Prefs 的重载） */
    public void flash(final int ms, final int brightPct) {
        stats.requested++;
        if (!ready()) { stats.dropped++; return; }
        long now = android.os.SystemClock.uptimeMillis();
        if (now < busyUntil) { stats.dropped++; return; }
        if (!armed) {
            arm();
            H.postDelayed(new Runnable() {
                @Override public void run() { flash(ms, brightPct); }
            }, 70);
            return;
        }
        int p = Math.max(100, Math.min(ms, 2000));
        int b = Math.max(15, Math.min(brightPct, 100));
        busyUntil = now + p + 120;
        if (send(e2(b, p))) stats.done++;
        Log.i(TAG, "闪光 " + p + "ms " + b + "%");
    }

    public void flash(int ms) {
        stats.requested++;
        if (!ready()) { stats.dropped++; return; }
        long now = android.os.SystemClock.uptimeMillis();
        if (now < busyUntil) { stats.dropped++; return; }
        if (!armed) { arm(); H.postDelayed(new Runnable() {
            @Override public void run() { flash(ms); }
        }, 70); return; }
        int p = Math.max(100, Math.min(ms, 2000));
        busyUntil = now + p + 120;
        if (send(e2(bright(), p))) stats.done++;
        Log.i(TAG, "闪光 " + p + "ms " + bright() + "%");
    }

    /**
     * 续亮专用：跳过 busyUntil 去重，直接补一发 E2。
     *
     * <p>为什么需要单独一个入口：{@link #flash(int,int)} 的 {@code busyUntil}（p+120ms 内拒绝重复）
     * 是按「用户手按快门」的节奏设计的。灯珠预亮要在上一发结束的那一刻无缝接上，
     * 那个边界正好落在 busyUntil 里 —— 用 flash() 续发会被静默丢掉，表现就是「亮一下、黑一段」。
     * 这里只给预亮续发用：调用方负责先 arm（首发）；E1 会立刻改写白光通道，所以续发期间不能再发 E1。</p>
     *
     * @return false 表示 BLE 写入没被接受（调用方重试）
     */
    public boolean flashContinue(int ms, int brightPct) {
        if (!ready()) return false;
        int p = Math.max(100, Math.min(ms, 2000));
        int b = Math.max(15, Math.min(brightPct, 100));
        busyUntil = android.os.SystemClock.uptimeMillis() + p + 120;
        return send(e2(b, p));
    }

    /**
     * 立刻停止正在进行的 E2 脉冲（协议里的 {@code start=0}）。
     *
     * <p>为什么需要：脉冲是灯自己按 {@code pulse} 计时的，{@link #off()} 只把白光通道亮度置 0，
     * 是否顺带取消计时没有实测依据。灯珠预亮松手时先发一帧 stop，再 off，避免「松手后还亮到脉宽结束」。</p>
     */
    public void flashStop() {
        if (!ready()) return;
        send(frame(0xE2, new byte[]{0x00, 0x00, 0x00, 0x00, 0x00, 0x00}));
    }

    public int bright() { return Math.max(15, Math.min(100, prefInt("bright", 100))); }
    public void setBright(int v) { putInt("bright", Math.max(15, Math.min(100, v))); }
    public int pulse() { return Math.max(100, Math.min(2000, prefInt("pulse", 600))); }
    public void setPulse(int v) { putInt("pulse", Math.max(100, Math.min(2000, v))); }
    /** 0=关闭 1=对焦辅助 2=持续补光 */
    public int fillMode() { return Math.max(0, Math.min(2, prefInt("fill_mode", 0))); }
    public void setFillMode(int v) { putInt("fill_mode", Math.max(0, Math.min(2, v))); }
    public int fillBright() { return Math.max(15, Math.min(100, prefInt("fill_bright", 20))); }
    public void setFillBright(int v) { putInt("fill_bright", Math.max(15, Math.min(100, v))); }
    public int lead() { return Math.max(-300, Math.min(300, prefInt("lead", 0))); }
    public void setLead(int v) { putInt("lead", Math.max(-300, Math.min(300, v))); }
    public int burst() { return Math.max(1, Math.min(6, prefInt("burst", 1))); }
    public void setBurst(int v) { putInt("burst", Math.max(1, Math.min(6, v))); }
    public int gap() { return Math.max(300, Math.min(3000, prefInt("gap", 900))); }
    public void setGap(int v) { putInt("gap", Math.max(300, Math.min(3000, v))); }
    /** TTL 自动档：按平板环境光实时推算亮度/脉宽/节点 */
    public boolean ttlAuto() { return prefInt("ttl_auto", 0) == 1; }
    public void setTtlAuto(boolean on) { putInt("ttl_auto", on ? 1 : 0); }

    /** 自定义预设：名字\u001F亮度\u001F脉宽\u001F节点，多条用 \u001E 分隔。 */
    public List<String[]> presets() {
        List<String[]> out = new ArrayList<String[]>();
        String raw = pref("presets", "");
        if (raw.length() == 0) return out;
        for (String row : raw.split("\u001E")) {
            String[] c = row.split("\u001F");
            if (c.length < 4) continue;
            try {
                out.add(new String[]{c[0], c[1], c[2], c[3]});
            } catch (Throwable ignored) { }
        }
        return out;
    }

    public void savePreset(String name, int b, int p, int l) {
        String n = name == null ? "" : name.replace("\u001F", " ").replace("\u001E", " ").trim();
        if (n.length() == 0) return;
        List<String[]> list = presets();
        for (int i = list.size() - 1; i >= 0; i--) {
            if (n.equals(list.get(i)[0])) list.remove(i);
        }
        list.add(new String[]{n, String.valueOf(b), String.valueOf(p), String.valueOf(l)});
        writePresets(list);
    }

    public void removePreset(String name) {
        List<String[]> list = presets();
        for (int i = list.size() - 1; i >= 0; i--) {
            if (name != null && name.equals(list.get(i)[0])) list.remove(i);
        }
        writePresets(list);
    }

    private void writePresets(List<String[]> list) {
        StringBuilder sb = new StringBuilder();
        for (String[] p : list) {
            if (p == null || p.length < 4) continue;
            if (sb.length() > 0) sb.append('\u001E');
            sb.append(p[0]).append('\u001F').append(p[1]).append('\u001F')
                    .append(p[2]).append('\u001F').append(p[3]);
        }
        put("presets", sb.toString());
    }

    private void parse(byte[] v) {
        if (v == null || v.length < 6) return;
        if ((v[0] & 0xFF) != 0xFC || (v[1] & 0xFF) != 0xEF) return;
        int type = v[3] & 0xFF;
        if (type == 0xCE) {
            // 心跳帧：FC EF FE CE 00 08 00 00 <电量> <充电> 00 00 00 00
            //                              ↑6     ↑7    ↑8    ↑9
            // 电量在第 8 字节、充电标志在第 9。早前写成 7/8，结果 v[7] 恒为 0
            // 被当成电量（显示 0%），真正的电量被当成充电标志（显示正在充电）。
            if (v.length >= 10) {
                battery = v[8] & 0xFF;
                charging = (v[9] & 0xFF) != 0;
                Log.i(TAG, "灯心跳 电量=" + battery + "% 充电=" + charging);
                fire();
            }
        } else if (type == 0xE0) {
            // 状态：<mode> <bright> <v2> <v3>
            if (v.length >= 10) {
                int mode = v[6] & 0xFF;
                int br = v[7] & 0xFF;
                int flag = v[8] & 0xFF;
                armed = (mode == 0) && flag == 1;
                filling = (mode == 1);
                Log.i(TAG, "灯状态 mode=" + mode + " 亮度=" + br + " 标志=" + flag);
                fire();
            }
        }
    }

    static String shortU(UUID u) {
        String s = u.toString();
        return s.length() >= 8 ? s.substring(0, 8) : s;
    }
}
