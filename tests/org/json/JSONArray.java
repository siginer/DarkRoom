package org.json;

import java.util.ArrayList;
import java.util.List;

/**
 * 测试用最小 org.json.JSONArray 替身。
 *
 * <p>只实现 LiveParam 用到的 {@code length()} / {@code opt(int)}，语义与 Android 的 org.json 一致：
 * 越界返回 null，JSON null 存成 {@link JSONObject#NULL}。</p>
 */
public final class JSONArray {

    final List<Object> items = new ArrayList<Object>();

    public JSONArray() { }

    public int length() { return items.size(); }

    public Object opt(int index) {
        if (index < 0 || index >= items.size()) return null;
        return items.get(index);
    }

    public JSONArray put(Object v) {
        items.add(v == null ? JSONObject.NULL : v);
        return this;
    }

    @Override public String toString() { return String.valueOf(items); }
}
