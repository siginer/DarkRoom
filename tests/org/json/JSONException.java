package org.json;

/** 测试用最小替身：只覆盖 LiveParam 真正用到的那几个方法。 */
public class JSONException extends Exception {
    public JSONException(String s) { super(s); }
}
