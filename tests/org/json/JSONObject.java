package org.json;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 测试用最小 org.json.JSONObject 替身（带一个够用的 JSON 解析器）。
 *
 * <p>为什么需要它：LiveParam 的容错解析必须能在没有相机的机器上验证，
 * 而 android.jar 里的 org.json 全是抛 "Stub!" 的空壳，PC 上跑不了。
 * 这里只实现 LiveParam 真正用到的方法，语义刻意贴近 Android 的 org.json：</p>
 * <ul>
 *   <li>{@code opt(key)} 缺键返回 null，JSON null 返回 {@link #NULL}（不是 null）；</li>
 *   <li>{@code optInt(key, def)} 对数字和可解析的字符串都取值；</li>
 *   <li>整数解析成 Integer / Long，小数解析成 Double（保证 {@code String.valueOf} 不带 ".0"）；</li>
 *   <li>解析失败抛 {@link JSONException}，和真库一样是受检异常。</li>
 * </ul>
 */
public final class JSONObject {

    /** JSON null 的哨兵：真库里它也不是 null，LiveParam 靠 {@code ==} 判它。 */
    public static final Object NULL = new Object() {
        @Override public String toString() { return "null"; }
    };

    private final Map<String, Object> map = new LinkedHashMap<String, Object>();

    public JSONObject() { }

    public JSONObject(String src) throws JSONException {
        if (src == null) throw new JSONException("源字符串为 null");
        Parser p = new Parser(src);
        Object v = p.value();
        p.ws();
        if (!p.eof()) throw new JSONException("末尾有多余内容");
        if (!(v instanceof JSONObject)) throw new JSONException("顶层不是对象");
        map.putAll(((JSONObject) v).map);
    }

    public Object opt(String key) {
        if (key == null) return null;
        return map.get(key);
    }

    public boolean has(String key) { return key != null && map.containsKey(key); }

    public int length() { return map.size(); }

    public Iterator<String> keys() { return new ArrayList<String>(map.keySet()).iterator(); }

    public int optInt(String key, int def) {
        Object v = opt(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt(((String) v).trim()); } catch (Throwable t) { return def; }
        }
        return def;
    }

    public JSONObject put(String key, Object v) {
        map.put(key, v == null ? NULL : v);
        return this;
    }

    @Override public String toString() { return String.valueOf(map); }

    // ---------------- 解析器 ----------------

    private static final class Parser {
        private final String s;
        private int i;

        Parser(String s) { this.s = s; }

        boolean eof() { return i >= s.length(); }

        void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private char peek() { return i < s.length() ? s.charAt(i) : '\0'; }

        Object value() throws JSONException {
            ws();
            if (eof()) throw new JSONException("意外结束");
            char c = s.charAt(i);
            switch (c) {
                case '{': return object();
                case '[': return array();
                case '"': return string();
                case 't': lit("true"); return Boolean.TRUE;
                case 'f': lit("false"); return Boolean.FALSE;
                case 'n': lit("null"); return NULL;
                default: return number();
            }
        }

        private void lit(String w) throws JSONException {
            if (!s.startsWith(w, i)) throw new JSONException("期望 " + w);
            i += w.length();
        }

        private JSONObject object() throws JSONException {
            JSONObject o = new JSONObject();
            i++;
            ws();
            if (peek() == '}') { i++; return o; }
            while (true) {
                ws();
                if (peek() != '"') throw new JSONException("键必须是字符串");
                String k = string();
                ws();
                if (peek() != ':') throw new JSONException("缺冒号");
                i++;
                o.map.put(k, value());
                ws();
                char c = peek();
                if (c == ',') { i++; continue; }
                if (c == '}') { i++; return o; }
                throw new JSONException("对象里缺逗号或右花括号");
            }
        }

        private JSONArray array() throws JSONException {
            JSONArray a = new JSONArray();
            i++;
            ws();
            if (peek() == ']') { i++; return a; }
            while (true) {
                a.items.add(value());
                ws();
                char c = peek();
                if (c == ',') { i++; continue; }
                if (c == ']') { i++; return a; }
                throw new JSONException("数组里缺逗号或右方括号");
            }
        }

        private String string() throws JSONException {
            if (peek() != '"') throw new JSONException("缺引号");
            i++;
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (eof()) throw new JSONException("字符串没结束");
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c != '\\') { sb.append(c); continue; }
                if (eof()) throw new JSONException("转义没结束");
                char e = s.charAt(i++);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 > s.length()) throw new JSONException("转义 u 不完整");
                        sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                        break;
                    default: throw new JSONException("未知转义 " + e);
                }
            }
        }

        private Object number() throws JSONException {
            int st = i;
            if (peek() == '-') i++;
            int digits = 0;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') { i++; digits++; }
            if (digits == 0) throw new JSONException("不是数字");
            boolean fp = false;
            if (i < s.length() && s.charAt(i) == '.') {
                fp = true;
                i++;
                int d2 = 0;
                while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') { i++; d2++; }
                if (d2 == 0) throw new JSONException("小数点后缺数字");
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                fp = true;
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                int d3 = 0;
                while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') { i++; d3++; }
                if (d3 == 0) throw new JSONException("指数缺数字");
            }
            String t = s.substring(st, i);
            try {
                if (fp) return Double.valueOf(t);
                long v = Long.parseLong(t);
                if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) return Integer.valueOf((int) v);
                return Long.valueOf(v);
            } catch (NumberFormatException e) {
                throw new JSONException("数字格式错：" + t);
            }
        }
    }
}
