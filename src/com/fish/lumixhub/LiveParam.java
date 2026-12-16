package com.fish.lumixhub;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 相机参数面板的数据模型，以及对 {@code /remote/get-setting} 响应的容错解析。
 *
 * <p>官方 Lumix Flow 1.7 的响应结构是
 * {@code {header:{ResponseCode,messages}, data:{<type>: List<{item, subitem}>}}}，
 * 但 {@code item} 到底是「当前值」还是「候选值」、光圈对应的类型键叫什么，
 * 目前都没有实机确认过。所以这里按「能认出来就用、认不出来就如实报错」的原则写：
 * 键名大小写不敏感、认别名、认多种数组形状；解析失败时行上显示 {@code —}，
 * 并把原始 JSON 留在 {@link Item#raw} 里，诊断面板可以直接贴出来回报。</p>
 *
 * <p>任何情况下都不抛异常：参数面板坏了不能影响取景流。</p>
 */
public final class LiveParam {

    private LiveParam() { }

    /** 面板行顺序：与官方拍摄参数面板的常用项对齐。 */
    public static final String[] TITLES = {
            "ISO", "快门", "光圈", "曝光补偿", "白平衡",
            "对焦模式", "AF 模式", "驱动模式", "照片风格",
            "画幅", "测光", "取景尺寸"
    };

    /**
     * 每行要试的类型键，第一个是主键，后面是别名。
     * 主键没解析出来时 {@link #rotateKey} 会往下换，全部失败才报错。
     *
     * <p>★ 键名不是猜的：官方 Lumix Flow 1.7 的响应 Bean {@code ResCameraSetting$Data}
     * 一共 28 个类型字段（{@code LivePage.PROBE_KEYS} 就是这 28 个），JSON 键名与 Java 字段名一致。
     * 其中<b>没有</b> {@code afmode}、<b>没有</b> {@code shutterspeed}、<b>没有</b> {@code sensitivity_db} ——
     * 我们早期按直觉写的这三个别名，实机一律被相机 400 err_param 拒掉，现在删掉了。
     * 真正的别名是官方自己的驼峰变体：{@code sensitivityDb} / {@code shtrspeedAngle} / {@code shtrspeedSyncro}。</p>
     */
    public static final String[][] KEYS = {
            {"iso", "sensitivityDb"},
            {"shtrspeed", "shtrspeedAngle", "shtrspeedSyncro"},
            {"focal"},
            {"exposure"},
            {"whitebalance"},
            {"focusmode"},
            // 官方 get-setting 不支持 afmode（我们相机回 403 属正常）；这一行的当前值只能来自 UDP 元数据
            {"afmode"},
            {"drivemode"},
            {"photostyle"},
            {"aspectratio"},
            {"lightmetering"},
            {"liveviewsize"}
    };

    public static final int COUNT = TITLES.length;

    /** 一行参数。 */
    public static final class Item {
        public int row;
        public String type = "";
        public String title = "";
        /** 当前值：原样发回 set-setting 的字符串。 */
        public String current = "";
        /** 当前值的显示名；没有就等于 current。 */
        public String currentLabel = "";
        /** 候选显示名，与 {@link #values} 一一对应。 */
        public final List<String> labels = new ArrayList<String>();
        /** 候选值，与 {@link #labels} 一一对应。 */
        public final List<String> values = new ArrayList<String>();
        /** 最近一次 get-setting 的原始响应，诊断面板直接展示。 */
        public String raw = "";
        /** 当前值是否来自 UDP 帧元数据（不是来自响应）。 */
        public boolean fromMeta;
        /** 元数据里读到的原始数值；重读响应后靠它把当前值重新认回来。 */
        public int metaValue = Integer.MIN_VALUE;
        /** Q0 元数据给出的当前读数（只给人看；快门/光圈常见它与候选值编码不同，发不回去）。 */
        public String metaText = "";
        public boolean loaded;
        public boolean ok;
        public String error = "";
        int keyIdx;

        public boolean hasOptions() { return !values.isEmpty(); }

        /**
         * 行右侧读数：只给人看的文字。
         *
         * <p>相机返回的 {@code item} 常常是 {@code 0x8008}、{@code 0x00001F40} 这类内部编码，
         * 直接摆在界面上没人看得懂。取数顺序：Q0 元数据回读的当前读数 → 相机自己给的
         * {@code subitem} 显示串 → 按类型解码（{@link LumixCodes}）→ 原始值本身可读就用它。
         * 四条都不成立才显示「未识别」，原始值留在 {@link #raw} 里给诊断面板。</p>
         */
        public String display() {
            if (!metaText.isEmpty()) return metaText;
            if (!current.isEmpty()) {
                if (readable(currentLabel)) return currentLabel;
                String dec = LumixCodes.label(type, current, values);
                if (dec != null) return dec;
                if (readable(current)) return current;
                return "未识别";
            }
            if (!loaded) return "读取中…";
            if (!values.isEmpty()) return "点开选择";
            return "—";
        }

        /** 列表行副文案：只给结论，不把「响应里没有 xx 字段」这类内部原因摆到界面上。 */
        public String rowText() {
            if (!loaded && metaText.isEmpty()) return "读取中…";
            if (ok || !metaText.isEmpty()) return display();
            return "暂时读不到";
        }

        /** 行副标题：类型键 + 状态，解析失败时把原因带上。 */
        public String sub() {
            if (!loaded) return type;
            if (ok) return type + (values.isEmpty() ? "" : " · " + values.size() + " 项可选");
            return type + " · " + (error.isEmpty() ? "读取失败" : error);
        }
    }

    /**
     * 这个字符串像相机内部的编码（而不是给人看的读数）吗？
     *
     * <p>官方响应里 {@code item} 常常是 {@code 0x0A}、{@code X0000} 这类内部值。
     * 纯数字不判为编码 —— ISO 102400 这类本身就是正经读数；
     * 带空格、斜杠、小数点、单位（{@code ISO 100}、{@code 1/125}、{@code f/2.8}、{@code 5600K}）
     * 的也都不判为编码。</p>
     */
    public static boolean looksLikeCode(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.isEmpty() || t.length() > 12) return false;
        if (t.matches("^0[xX][0-9A-Fa-f]+$")) return true;        // 0x0A / 0X1F
        if (t.matches("^[A-Za-z]{1,3}[0-9]{2,}$")) return true;     // X0000 / AB123
        return false;
    }

    /**
     * 把候选值字符串解析成整数：带 {@code 0x} 前缀按十六进制，否则按十进制。
     *
     * <p>官方 {@code AppUtilManager.getHexString(String)} 就是「去掉前两个字符再按 16 进制解析」，
     * 这里宽松一点：没有 {@code 0x} 前缀就按十进制（我们相机回的部分 item 就是纯十进制）。
     * 解析不了返回 {@link Integer#MIN_VALUE}。</p>
     */
    public static int numOf(String s) {
        if (s == null) return Integer.MIN_VALUE;
        String t = s.trim();
        if (t.isEmpty()) return Integer.MIN_VALUE;
        try {
            if (t.length() > 2 && t.charAt(0) == '0' && (t.charAt(1) == 'x' || t.charAt(1) == 'X')) {
                return (int) Long.parseLong(t.substring(2), 16);
            }
            return Integer.parseInt(t);
        } catch (Throwable ignored) {
            return Integer.MIN_VALUE;
        }
    }

    /**
     * 用 UDP 帧元数据里读到的当前值去候选里认：认上了才写进 {@link Item#current}。
     *
     * <p>★ 这是「偏移是推断出来的」这件事的保险丝：元数据字段的偏移来自官方字段顺序 + 长度累加，
     * 只有 5 个头部字段是确证的。所以这里<b>要求读到的值必须恰好等于某个候选值</b>——
     * 认不上就什么都不改，界面继续显示「点开选择」。宁可不给读数，也不给错读数
     * （用户抱怨的「光圈数值还不对」就是错读数）。</p>
     *
     * @return 是否认上了
     */
    public static boolean applyMeta(Item it, int value) {
        if (it == null || value == Integer.MIN_VALUE || it.values.isEmpty()) return false;
        for (int i = 0; i < it.values.size(); i++) {
            if (numOf(it.values.get(i)) == value) {
                it.current = it.values.get(i);
                it.currentLabel = it.labels.get(i);
                it.fromMeta = true;
                it.metaValue = value;
                return true;
            }
        }
        return false;
    }

    /**
     * 用 Q0 元数据里的「当前值 + 读数」更新这一行。
     *
     * <p>数值能对上某个候选就把当前值认到那一项（拨杆能高亮、也能原样发回相机）；
     * 对不上（快门/光圈常见：元数据是 APEX×256，候选是 32 位快门字）就只把读数摆到界面上，
     * 不伪造一个发不回去的「当前值」。</p>
     *
     * @param value 元数据里的原始数值；没有就传 {@link Integer#MIN_VALUE}，只按读数认
     */
    public static void applyMetaLabel(Item it, int value, String label) {
        if (it == null || label == null || label.isEmpty()) return;
        it.metaText = label;
        if (value != Integer.MIN_VALUE && applyMeta(it, value)) return;
        if (it.fromMeta) {
            it.current = "";
            it.currentLabel = "";
            it.fromMeta = false;
            it.metaValue = Integer.MIN_VALUE;
        }
        for (int i = 0; i < it.values.size(); i++) {
            String lab = it.labels.get(i);
            if (LumixCodes.sameLabel(lab, label)
                    || LumixCodes.sameLabel(LumixCodes.label(it.type, it.values.get(i), it.values), label)) {
                it.current = it.values.get(i);
                it.currentLabel = lab;
                it.fromMeta = true;
                it.metaValue = value;
                return;
            }
        }
    }

    /** 当前值在候选里的下标；没有当前值或认不上候选时返回 -1。 */
    public static int currentIndex(Item it) {
        if (it == null || it.values.isEmpty()) return -1;
        return it.values.indexOf(it.current);
    }

    /**
     * 候选步进：按相机返回的候选顺序取相邻项（曝光补偿的候选通常就是 1/3 EV 一档）。
     * 没有当前下标（-1）时，向前一步取第一项，向后一步取最后一项。
     *
     * @return 新的候选下标；没有候选返回 -1
     */
    public static int stepIndex(Item it, int from, int dir) {
        if (it == null || it.values.isEmpty()) return -1;
        int n = it.values.size();
        if (from < 0) return dir >= 0 ? 0 : n - 1;
        return Math.max(0, Math.min(n - 1, from + (dir >= 0 ? 1 : -1)));
    }

    /** 这个串是给人看的读数（不是相机内部编码）吗？ */
    private static boolean readable(String s) {
        return s != null && !s.isEmpty() && !looksLikeCode(s);
    }

    /**
     * 相机没给 {@code subitem} 显示串时，按类型把候选值解成人读数。
     *
     * <p>快门 / 光圈的编码形态有歧义，{@link LumixCodes#decodable} 整组判不下来就一个都不解，
     * 宁可留「未识别」也不给一串错读数。</p>
     */
    private static void decodeOptions(Item it) {
        if (it.values.isEmpty()) return;
        if (!LumixCodes.decodable(it.type, it.values)) return;
        for (int i = 0; i < it.values.size(); i++) {
            String v = it.values.get(i);
            String lab = it.labels.get(i);
            // 相机自己给了可读显示串才跳过；"0x0001/0x0003/0x0004" 这种 subitem 拼起来的编码串要解成中文
            boolean camReadable = readable(lab) && !lab.equals(v)
                    && !lab.contains("0x") && !lab.contains("0X");
            if (camReadable) continue;
            String dec = LumixCodes.label(it.type, v, it.values);
            if (dec != null) it.labels.set(i, dec);
        }
    }

    // ---------------- 候选缓存 / 兜底（相机 get-setting 失败时也能转拨轮，不弹键盘） ----------------

    private static final String[][] CACHE_V = new String[COUNT][];
    private static final String[][] CACHE_L = new String[COUNT][];
    private static final String[] CACHE_C = new String[COUNT];
    private static final String[] CACHE_CL = new String[COUNT];

    /** 记下某行一次成功的候选（进程内缓存，供下次 get-setting 失败时回填）。 */
    public static void remember(Item it) {
        if (it == null || it.row < 0 || it.row >= COUNT || it.values.isEmpty()) return;
        try {
            CACHE_V[it.row] = it.values.toArray(new String[0]);
            CACHE_L[it.row] = it.labels.toArray(new String[0]);
            CACHE_C[it.row] = it.current == null ? "" : it.current;
            CACHE_CL[it.row] = it.currentLabel == null ? "" : it.currentLabel;
        } catch (Throwable ignored) { }
    }

    /** 用上次成功的候选回填这一行；没有缓存返回 false。 */
    public static boolean applyCache(Item it) {
        if (it == null || it.row < 0 || it.row >= COUNT) return false;
        String[] v = CACHE_V[it.row];
        String[] l = CACHE_L[it.row];
        if (v == null || l == null || v.length == 0) return false;
        it.values.clear();
        it.labels.clear();
        for (int i = 0; i < v.length; i++) {
            it.values.add(v[i]);
            // 缓存可能来自旧版本解码（如 ISO 高感/光圈十进制曾显示错值）：按当前解码器重算一遍标签
            String dec = null;
            try { dec = LumixCodes.label(it.type, v[i], it.values); } catch (Throwable ignored) { }
            it.labels.add(dec != null ? dec : (i < l.length ? l[i] : v[i]));
        }
        if (it.current.isEmpty() && CACHE_C[it.row] != null && !CACHE_C[it.row].isEmpty()) {
            it.current = CACHE_C[it.row];
            it.currentLabel = CACHE_CL[it.row] == null ? it.current : CACHE_CL[it.row];
        }
        it.ok = true;
        it.error = "";
        it.loaded = true;
        return true;
    }

    /**
     * 候选为空时的兜底：先用上次成功的缓存，再用内置档位表（ISO / EV / 白平衡 / 照片风格等）。
     * 这样点参数永远有拨轮可转，不会因为 get-setting 一时失败就弹出键盘输入。
     */
    public static void fillFallback(Item it) {
        if (it == null || !it.values.isEmpty()) return;
        if (applyCache(it)) return;
        String[][] fo = null;
        try {
            fo = LumixCodes.fallbackOptions(it.type);
            if (fo == null && it.row >= 0 && it.row < COUNT) fo = LumixCodes.fallbackOptions(KEYS[it.row][0]);
        } catch (Throwable ignored) { }
        if (fo == null || fo.length < 2 || fo[0] == null || fo[0].length == 0) return;
        it.values.clear();
        it.labels.clear();
        for (int i = 0; i < fo[0].length; i++) {
            it.values.add(fo[0][i]);
            it.labels.add(i < fo[1].length ? fo[1][i] : fo[0][i]);
        }
        if (it.current.isEmpty()) {
            if (it.row == 3 && it.values.contains("0x0000")) {
                it.current = "0x0000";
                it.currentLabel = LumixCodes.formatEv(0);
            } else if (it.row == 0 && it.values.contains("0xffffffff")) {
                it.current = "0xffffffff";
                it.currentLabel = "AUTO";
            } else {
                it.current = it.values.get(0);
                it.currentLabel = it.labels.get(0);
            }
        }
        it.ok = true;
        it.error = "";
        it.loaded = true;
    }

    /** 把进程内候选缓存序列化成字符串（LivePage 存进 SharedPreferences，重启后也能离线转拨轮）。 */
    public static String exportCache() {
        try {
            StringBuilder sb = new StringBuilder();
            for (int r = 0; r < COUNT; r++) {
                if (CACHE_V[r] == null || CACHE_V[r].length == 0) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append(r).append('|').append(enc(CACHE_C[r])).append('|').append(enc(CACHE_CL[r]));
                for (int i = 0; i < CACHE_V[r].length; i++) {
                    sb.append('|').append(enc(CACHE_V[r][i])).append('|')
                      .append(enc(CACHE_L[r] != null && i < CACHE_L[r].length ? CACHE_L[r][i] : CACHE_V[r][i]));
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    public static void importCache(String data) {
        if (data == null || data.trim().isEmpty()) return;
        try {
            String[] rows = data.split("\n");
            for (int k = 0; k < rows.length; k++) {
                String[] f = rows[k].split("\\|", -1);
                if (f.length < 4) continue;
                int r = Integer.parseInt(f[0]);
                if (r < 0 || r >= COUNT) continue;
                int pairs = (f.length - 3) / 2;
                if (pairs <= 0) continue;
                String[] v = new String[pairs];
                String[] l = new String[pairs];
                for (int i = 0; i < pairs; i++) {
                    v[i] = dec(f[3 + i * 2]);
                    l[i] = dec(f[4 + i * 2]);
                }
                CACHE_V[r] = v;
                CACHE_L[r] = l;
                CACHE_C[r] = dec(f[1]);
                CACHE_CL[r] = dec(f[2]);
            }
        } catch (Throwable ignored) { }
    }

    private static String enc(String s) {
        try { return java.net.URLEncoder.encode(s == null ? "" : s, "UTF-8"); }
        catch (Throwable t) { return ""; }
    }

    private static String dec(String s) {
        try { return java.net.URLDecoder.decode(s == null ? "" : s, "UTF-8"); }
        catch (Throwable t) { return s == null ? "" : s; }
    }

    public static Item create(int row) {
        Item it = new Item();
        it.row = Math.max(0, Math.min(COUNT - 1, row));
        it.title = TITLES[it.row];
        it.type = KEYS[it.row][0];
        return it;
    }

    /** 这一行当前要请求的类型键。 */
    public static String keyOf(Item it) {
        String[] ks = KEYS[it.row];
        return ks[Math.max(0, Math.min(ks.length - 1, it.keyIdx))];
    }

    /** 当前键没解析出来就换下一个别名；全部试过返回 false。 */
    public static boolean rotateKey(Item it) {
        if (it.keyIdx + 1 >= KEYS[it.row].length) return false;
        it.keyIdx++;
        it.type = KEYS[it.row][it.keyIdx];
        return true;
    }

    /**
     * 解析一次 get-setting 响应并就地更新这一行。
     *
     * @param raw 相机返回的原始 JSON；null / 空串按失败处理
     */
    public static Item parse(Item it, String raw) {
        return parseKeys(it, raw, KEYS[it.row]);
    }

    /**
     * 按给定的类型键解析一次 get-setting 响应（不依赖内置 {@link #KEYS} 表）。
     *
     * <p>「实时 LUT」这类设置不在 12 行面板里，但同样走 get-setting / set-setting，
     * 所以单独开一个入口，避免为了它去改 KEYS 表的形状。</p>
     */
    public static Item parseType(String type, String raw) {
        Item it = new Item();
        it.row = -1;
        it.type = type == null ? "" : type;
        it.title = it.type;
        return parseKeys(it, raw, new String[]{ it.type });
    }

    private static Item parseKeys(Item it, String raw, String[] keys) {
        // 响应里没有当前值（官方 get-setting 只给候选），所以上一轮认出来的当前值要留着：
        // 元数据认出来的优先；否则保留上一轮的值（写进去的值 / 唯一候选兜底）。
        final String keepCur = it.current;
        final String keepLabel = it.currentLabel;
        final boolean keepMeta = it.fromMeta;
        final int keepVal = it.metaValue;
        it.raw = raw == null ? "" : raw;
        it.current = "";
        it.currentLabel = "";
        it.fromMeta = false;
        it.labels.clear();
        it.values.clear();
        it.ok = false;
        it.error = "";
        it.loaded = true;
        if (raw == null || raw.trim().isEmpty()) {
            it.error = "相机没有返回内容";
            return it;
        }
        try {
            JSONObject root = new JSONObject(raw);
            JSONObject header = optObj(root, "Header");
            if (header != null && header.has("ResponseCode")) {
                int code = header.optInt("ResponseCode", 200);
                if (code != 200) {
                    String msg = optStr(header, "Messages", "messages");
                    it.error = "相机回 " + code + (msg == null ? "" : " " + msg);
                    return it;
                }
            }
            Object data = optCI(root, "Data");
            if (data == null) data = root;
            Object node = findKey(data, keys);
            if (node == null) node = findKey(root, keys);
            if (node == null && looksLikeSetting(data)) node = data;
            if (node == null) {
                it.error = "响应里没有 " + it.type + " 字段";
                return it;
            }

            collect(it, node, data);
            decodeOptions(it);

            // 只有一个候选时它必然就是当前值
            if (it.current.isEmpty() && it.values.size() == 1) {
                it.current = it.values.get(0);
                it.currentLabel = it.labels.get(0);
            }
            // 元数据认出来的当前值优先；否则把上一轮的值找回来（候选还在才算数）
            if (keepMeta && keepVal != Integer.MIN_VALUE) {
                it.current = "";
                it.currentLabel = "";
                applyMeta(it, keepVal);
            } else if (it.current.isEmpty() && !keepCur.isEmpty() && it.values.contains(keepCur)) {
                it.current = keepCur;
                it.currentLabel = keepLabel.isEmpty() ? keepCur : keepLabel;
            }
            if (!it.current.isEmpty() && !readable(it.currentLabel)) {
                String dec = LumixCodes.label(it.type, it.current, it.values);
                if (dec != null) it.currentLabel = dec;
            }
            // 元数据给的读数还在（Q0 每帧刷新），当前值却没认上候选：按读数再认一次
            if (it.current.isEmpty() && !it.metaText.isEmpty()) {
                applyMetaLabel(it, Integer.MIN_VALUE, it.metaText);
            }
            it.ok = !it.current.isEmpty() || !it.values.isEmpty();
            if (!it.ok) it.error = "响应结构无法识别";
        } catch (Throwable t) {
            it.error = "解析失败：" + t.getMessage();
        }
        return it;
    }

    /** 诊断面板用：把所有行的原始响应拼成一段可复制的文本。 */
    public static String dump(List<Item> items) {
        StringBuilder sb = new StringBuilder();
        if (items == null) return "";
        for (Item it : items) {
            sb.append("【").append(it.title).append(" / ").append(it.type).append("】")
              .append(it.ok ? "OK" : "失败：" + it.error).append('\n');
            if (!it.current.isEmpty()) sb.append("当前：").append(it.current).append('\n');
            if (!it.values.isEmpty()) sb.append("候选：").append(join(it.values)).append('\n');
            sb.append("原始：").append(it.raw.isEmpty() ? "(空)" : it.raw).append("\n\n");
        }
        return sb.toString();
    }

    // ---------------- 解析内部 ----------------

    private static void collect(Item it, Object node, Object data) {
        // 显式当前值优先：Data 层或节点层的 Current / SettingValue / Value
        String explicit = null;
        if (data instanceof JSONObject) {
            explicit = optStr((JSONObject) data, "Current", "CurrentValue", "SettingValue", "Value");
        }
        if (node instanceof JSONObject) {
            String v = optStr((JSONObject) node, "Current", "CurrentValue", "SettingValue");
            if (v != null) explicit = v;
        }
        if (explicit != null) it.current = explicit;

        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            Object first = arr.opt(0);
            if (arr.length() == 1 && first instanceof JSONObject) {
                // 只有一个元素：item 当当前值，subitem 当候选（官方最可能的形状）
                JSONObject o = (JSONObject) first;
                String item = optStr(o, "item");
                List<String> subs = optStrings(o, "subitem");
                if (item != null) {
                    if (it.current.isEmpty()) it.current = item;
                    addOption(it, item, item);
                }
                for (String s : subs) addOption(it, s, s);
            } else {
                for (int i = 0; i < arr.length(); i++) {
                    Object e = arr.opt(i);
                    if (e instanceof JSONObject) {
                        JSONObject o = (JSONObject) e;
                        String item = optStr(o, "item");
                        List<String> subs = optStrings(o, "subitem");
                        String value = item != null ? item : (subs.isEmpty() ? null : subs.get(0));
                        if (value == null) continue;
                        String label = subs.isEmpty() ? value : join(subs);
                        addOption(it, label, value);
                        if (it.current.isEmpty() && isMarkedCurrent(o)) {
                            it.current = value;
                            it.currentLabel = label;
                        }
                    } else {
                        addScalar(it, e);
                    }
                }
            }
        } else if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            String item = optStr(o, "item");
            if (item != null && it.current.isEmpty()) it.current = item;
            for (String s : optStrings(o, "subitem")) addOption(it, s, s);
            for (String k : new String[]{"ValueList", "List", "Candidates", "Options"}) {
                Object v = optCI(o, k);
                if (v instanceof JSONArray) {
                    addAll(it, (JSONArray) v);
                    break;
                }
            }
            if (it.values.isEmpty()) {
                Integer mn = optInt(o, "MinValue", "Min", "minimum");
                Integer mx = optInt(o, "MaxValue", "Max", "maximum");
                if (mn != null && mx != null && mx > mn && mx - mn <= 512) {
                    for (int v = mn; v <= mx; v++) addOption(it, String.valueOf(v), String.valueOf(v));
                }
            }
            // 同一节点里的 Value 就是当前值（Value + ValueList 这种组合），
            // 必须放在候选收集之后、无条件读一次，不能只在「没有候选」时才看
            String v = optStr(o, "Value");
            if (v != null) {
                if (it.current.isEmpty()) it.current = v;
                addOption(it, v, v);
            }
        } else {
            addScalar(it, node);
        }

        if (!it.current.isEmpty() && it.currentLabel.isEmpty()) {
            int idx = it.values.indexOf(it.current);
            it.currentLabel = idx >= 0 ? it.labels.get(idx) : it.current;
        }
    }

    private static void addScalar(Item it, Object e) {
        if (e instanceof String) {
            String s = ((String) e).trim();
            if (!s.isEmpty()) addOption(it, s, s);
        } else if (e instanceof Number) {
            String s = String.valueOf(e);
            addOption(it, s, s);
        }
    }

    private static void addAll(Item it, JSONArray arr) {
        for (int i = 0; i < arr.length(); i++) {
            Object e = arr.opt(i);
            if (e instanceof JSONObject) {
                JSONObject o = (JSONObject) e;
                String item = optStr(o, "item");
                List<String> subs = optStrings(o, "subitem");
                String value = item != null ? item : (subs.isEmpty() ? null : subs.get(0));
                if (value != null) addOption(it, subs.isEmpty() ? value : join(subs), value);
            } else {
                addScalar(it, e);
            }
        }
    }

    private static void addOption(Item it, String label, String value) {
        if (value == null || value.isEmpty()) return;
        if (it.values.contains(value)) return;
        it.values.add(value);
        it.labels.add(label == null || label.isEmpty() ? value : label);
    }

    /** 元素上有没有「当前」标记（current / selected / enable / SetEnable …）。 */
    private static boolean isMarkedCurrent(JSONObject o) {
        for (String k : new String[]{"current", "selected", "enable", "SetEnable", "active", "checked"}) {
            Object v = optCI(o, k);
            if (v instanceof Boolean && (Boolean) v) return true;
            if (v instanceof Number && ((Number) v).intValue() != 0) return true;
            if (v instanceof String) {
                String s = ((String) v).trim();
                if (s.equalsIgnoreCase("true") || s.equals("1") || s.equalsIgnoreCase("on")) return true;
            }
        }
        return false;
    }

    private static Object findKey(Object data, String[] keys) {
        if (data instanceof JSONObject) {
            JSONObject o = (JSONObject) data;
            for (String k : keys) {
                Object v = optCI(o, k);
                if (v == null) continue;
                if (v instanceof JSONObject && ((JSONObject) v).length() == 0) continue;
                if (v instanceof JSONArray && ((JSONArray) v).length() == 0) continue;
                return v;
            }
        } else if (data instanceof JSONArray) {
            JSONArray a = (JSONArray) data;
            for (int i = 0; i < a.length(); i++) {
                Object r = findKey(a.opt(i), keys);
                if (r != null) return r;
            }
        }
        return null;
    }

    private static boolean looksLikeSetting(Object o) {
        if (!(o instanceof JSONObject)) return false;
        JSONObject j = (JSONObject) o;
        for (String k : new String[]{"item", "subitem", "Value", "ValueList", "List",
                "Candidates", "Options", "MinValue", "MaxValue", "SettingValue"}) {
            if (optCI(j, k) != null) return true;
        }
        return false;
    }

    // ---------------- JSON 小工具（全部大小写不敏感，且不抛异常） ----------------

    private static Object optCI(JSONObject o, String key) {
        if (o == null || key == null) return null;
        Object v = o.opt(key);
        if (v == JSONObject.NULL) v = null;
        if (v != null) return v;
        Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (k != null && k.equalsIgnoreCase(key)) {
                Object r = o.opt(k);
                return r == JSONObject.NULL ? null : r;
            }
        }
        return null;
    }

    private static JSONObject optObj(JSONObject o, String key) {
        Object v = optCI(o, key);
        return v instanceof JSONObject ? (JSONObject) v : null;
    }

    private static String optStr(JSONObject o, String... keys) {
        if (o == null) return null;
        for (String k : keys) {
            Object v = optCI(o, k);
            if (v instanceof String) {
                String s = ((String) v).trim();
                if (!s.isEmpty()) return s;
            } else if (v instanceof Number) {
                return String.valueOf(v);
            }
        }
        return null;
    }

    private static Integer optInt(JSONObject o, String... keys) {
        if (o == null) return null;
        for (String k : keys) {
            Object v = optCI(o, k);
            if (v instanceof Number) return ((Number) v).intValue();
            if (v instanceof String) {
                try { return Integer.parseInt(((String) v).trim()); } catch (Throwable ignored) { }
            }
        }
        return null;
    }

    private static List<String> optStrings(JSONObject o, String key) {
        List<String> out = new ArrayList<String>();
        Object v = optCI(o, key);
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            for (int i = 0; i < a.length(); i++) {
                Object e = a.opt(i);
                if (e instanceof JSONObject) {
                    String s = optStr((JSONObject) e, "item", "name", "label", "value");
                    if (s != null) out.add(s);
                } else if (e instanceof String) {
                    String s = ((String) e).trim();
                    if (!s.isEmpty()) out.add(s);
                } else if (e instanceof Number) {
                    out.add(String.valueOf(e));
                }
            }
        } else if (v instanceof String) {
            // 官方 selftimer 的 subitem 就是单个字符串，不是数组
            String s = ((String) v).trim();
            if (!s.isEmpty()) out.add(s);
        } else if (v instanceof Number) {
            out.add(String.valueOf(v));
        }
        return out;
    }

    private static String join(List<String> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(" / ");
            sb.append(list.get(i));
        }
        return sb.toString();
    }
}
