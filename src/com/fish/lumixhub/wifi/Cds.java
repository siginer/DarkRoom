package com.fish.lumixhub.wifi;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 相机 UPnP ContentDirectory（端口 60606）的 Browse 请求与 DIDL-Lite 解析。
 *
 * 只在 playmode 下可用；recmode 会返回 UPnP 701（No such object）。
 * 每次 Browse 最多 50 条，容器（间隔拍摄/连拍组）需要按 ObjectID 再 Browse 一次。
 */
public final class Cds {

    public static final String CDS_PATH = "/Server0/CDS_control";
    public static final String SOAP_ACTION =
            "\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"";
    public static final String UA = "Panasonic MIL DLNA CP UPnP/1.0";

    private Cds() { }

    public static final class BrowseResult {
        public String didl = "";
        public int returned;
        public int total;
        public String errorCode;   // null = 成功
        public String errorDesc = "";
    }

    public static final class Didl {
        public final List<CamFile> items = new ArrayList<>();
        public final List<Container> containers = new ArrayList<>();
    }

    public static final class Container {
        public String id = "";
        public String title = "";
        public int childCount;
    }

    public static String browseBody(String objectId, int start, int count) {
        String oid = objectId == null ? "0" : objectId;
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\""
                + " s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body>"
                + "<u:Browse xmlns:u=\"urn:schemas-upnp-org:service:ContentDirectory:1\""
                + " xmlns:pana=\"urn:schemas-panasonic-com:pana\">"
                + "<ObjectID>" + escape(oid) + "</ObjectID>"
                + "<BrowseFlag>BrowseDirectChildren</BrowseFlag>"
                + "<Filter>*</Filter>"
                + "<StartingIndex>" + start + "</StartingIndex>"
                + "<RequestedCount>" + count + "</RequestedCount>"
                + "<SortCriteria></SortCriteria>"
                + "<pana:X_FromCP>LumixLink2.0</pana:X_FromCP>"
                + "</u:Browse>"
                + "</s:Body>"
                + "</s:Envelope>";
    }

    /** 发一次 Browse。cameraIp 是相机热点地址（192.168.54.1）。 */
    public static BrowseResult browse(String cameraIp, String objectId, int start, int count)
            throws Exception {
        String url = "http://" + cameraIp + ":60606" + CDS_PATH;
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        try {
            con.setRequestMethod("POST");
            con.setConnectTimeout(6000);
            con.setReadTimeout(20000);
            con.setDoOutput(true);
            con.setRequestProperty("SOAPACTION", SOAP_ACTION);
            con.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            con.setRequestProperty("User-Agent", UA);
            byte[] body = browseBody(objectId, start, count).getBytes(StandardCharsets.UTF_8);
            con.setFixedLengthStreamingMode(body.length);
            OutputStream os = con.getOutputStream();
            os.write(body);
            os.close();

            int code = con.getResponseCode();
            InputStream is = code >= 400 ? con.getErrorStream() : con.getInputStream();
            String text = readAll(is);
            BrowseResult r = parseBrowse(text);
            if (code >= 400 && r.errorCode == null) {
                r.errorCode = "HTTP " + code;
                r.errorDesc = text.length() > 200 ? text.substring(0, 200) : text;
            }
            return r;
        } finally {
            con.disconnect();
        }
    }

    public static BrowseResult parseBrowse(String soap) {
        BrowseResult r = new BrowseResult();
        String err = first(soap, "(?s)<(?:\\w+:)?errorCode>(.*?)</(?:\\w+:)?errorCode>");
        if (err != null) {
            r.errorCode = err.trim();
            String d = first(soap, "(?s)<(?:\\w+:)?errorDescription>(.*?)</(?:\\w+:)?errorDescription>");
            r.errorDesc = d == null ? "" : unescape(d.trim());
            return r;
        }
        String res = first(soap, "(?s)<(?:\\w+:)?Result>(.*?)</(?:\\w+:)?Result>");
        r.didl = res == null ? "" : unescape(res);
        r.returned = intOf(first(soap, "(?s)<(?:\\w+:)?NumberReturned>(.*?)</(?:\\w+:)?NumberReturned>"));
        r.total = intOf(first(soap, "(?s)<(?:\\w+:)?TotalMatches>(.*?)</(?:\\w+:)?TotalMatches>"));
        if (res == null) {
            r.errorCode = "no-result";
            r.errorDesc = soap.length() > 200 ? soap.substring(0, 200) : soap;
        }
        return r;
    }

    public static Didl parseDidl(String didl) throws Exception {
        Didl out = new Didl();
        if (didl == null || didl.trim().isEmpty()) return out;

        XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
        p.setInput(new StringReader(didl));

        CamFile item = null;
        Container cont = null;
        String tag = null;
        int ev;
        while ((ev = p.next()) != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                String n = local(p.getName());
                if (n.equals("item")) {
                    item = new CamFile();
                    item.id = attr(p, "id");
                    String cls = attr(p, "upnp:class");
                    item.upnpClass = cls == null ? "" : cls;
                } else if (n.equals("container")) {
                    cont = new Container();
                    cont.id = attr(p, "id");
                    cont.childCount = intOf(attr(p, "childCount"));
                } else if (item != null) {
                    tag = n;
                    if (n.equals("res")) {
                        String url = p.nextText();
                        item.addRes(url == null ? "" : url.trim(),
                                attr(p, "protocolInfo"), longOf(attr(p, "size")));
                        tag = null;
                    }
                }
            } else if (ev == XmlPullParser.TEXT) {
                String txt = p.getText();
                if (item != null && tag != null) {
                    if (tag.equals("title")) item.title = txt == null ? "" : txt.trim();
                    else if (tag.equals("date")) item.date = txt == null ? "" : txt.trim();
                    else if (tag.equals("class")) item.upnpClass = txt == null ? "" : txt.trim();
                } else if (cont != null && "title".equals(tag)) {
                    cont.title = txt == null ? "" : txt.trim();
                }
            } else if (ev == XmlPullParser.END_TAG) {
                String n = local(p.getName());
                if (n.equals("item") && item != null) {
                    item.finish();
                    out.items.add(item);
                    item = null;
                    tag = null;
                } else if (n.equals("container") && cont != null) {
                    out.containers.add(cont);
                    cont = null;
                    tag = null;
                } else {
                    tag = null;
                }
            }
        }
        return out;
    }

    // ---------------- 小工具 ----------------

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) {
            bos.write(buf, 0, n);
            if (bos.size() > 4 * 1024 * 1024) break;
        }
        is.close();
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String local(String name) {
        if (name == null) return "";
        int i = name.indexOf(':');
        return i >= 0 ? name.substring(i + 1) : name;
    }

    private static String attr(XmlPullParser p, String name) {
        String v = p.getAttributeValue(null, name);
        if (v == null) v = p.getAttributeValue(null, local(name));
        return v;
    }

    private static String first(String s, String regex) {
        Matcher m = Pattern.compile(regex).matcher(s == null ? "" : s);
        return m.find() ? m.group(1) : null;
    }

    private static int intOf(String s) {
        try { return s == null || s.trim().isEmpty() ? 0 : Integer.parseInt(s.trim()); }
        catch (Exception e) { return 0; }
    }

    private static long longOf(String s) {
        try { return s == null || s.trim().isEmpty() ? -1 : Long.parseLong(s.trim()); }
        catch (Exception e) { return -1; }
    }

    public static String unescape(String s) {
        if (s == null) return "";
        return s.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
