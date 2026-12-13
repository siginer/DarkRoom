package com.fish.lumixhub;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * LUMIX Lab 官方社区 LUT（第一方服务器）客户端。
 *
 * 接口从开源项目 Pixelshop 的 LumixCommunity.ets 还原（抓包，无需登录）：
 *   POST https://lumix-base.jpn.panasonic.com/lutapi/v2/community/luts/filter
 *        {"language":"zh-CN","limit":"50","offset":"0","genre_code":""}
 *   POST .../community/luts/download {"code":"..."} -> application/zip（.cube 网格 33/17）
 *   图片 GET https://lumix-base.jpn.panasonic.com + thumbnail.path
 * 必需请求头：lutapp-api-key: 111 / Content-Type: application/json / User-Agent: okhttp/4.12.0
 *
 * 注意：相机热点没有外网，只建议在手机连接家用 Wi-Fi 时下载；下载后的 .cube 会进本机 LUT 库，
 *      然后可一键传到相机槽位。
 */
public final class LutOfficial {

    private static final String API = "https://lumix-base.jpn.panasonic.com/lutapi/v2";
    private static final String CDN = "https://lumix-base.jpn.panasonic.com";

    public static final class Item {
        public String code = "";
        public String title = "";
        public String creator = "";
        public String thumbPath = "";
        public int downloads;
        /**
         * 官方分类。接口在不同版本里要么给 {@code genre_code} 字符串，要么给 {@code genre} 对象，
         * 两个都留着：有值就用官方的，为空时由 LutGenre 按标题关键词兜底归类。
         */
        public String genreCode = "";
        public String genreName = "";

        /** 归到哪一个展示分类（本地推断结果）。 */
        public String genre = "";
    }

    private LutOfficial() { }

    public static String thumbUrl(Item it) {
        if (it == null || it.thumbPath.isEmpty()) return "";
        return it.thumbPath.startsWith("http") ? it.thumbPath : CDN + it.thumbPath;
    }

    /** 官方 LUT 列表（分页）。 */
    public static List<Item> fetchList(int limit, int offset) throws Exception {
        return fetchList(limit, offset, "");
    }

    /** 官方 LUT 列表（分页 + 分类过滤；genreCode 传空表示不限）。 */
    public static List<Item> fetchList(int limit, int offset, String genreCode) throws Exception {
        JSONObject req = new JSONObject();
        req.put("language", "zh-CN");
        req.put("limit", String.valueOf(limit));
        req.put("offset", String.valueOf(offset));
        req.put("genre_code", genreCode == null ? "" : genreCode);
        JSONObject root = postJson("/community/luts/filter", req.toString());
        JSONArray arr = root.optJSONArray("filter");
        List<Item> out = new ArrayList<Item>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Item it = new Item();
            it.code = o.optString("code", "");
            it.title = o.optString("title", "");
            it.downloads = o.optInt("download_number", 0);
            it.genreCode = o.optString("genre_code", "");
            JSONObject genreObj = o.optJSONObject("genre");
            if (genreObj != null) {
                it.genreName = genreObj.optString("name", "");
                if (it.genreCode.isEmpty()) it.genreCode = genreObj.optString("code", "");
            }
            JSONObject creator = o.optJSONObject("creator");
            if (creator != null) it.creator = creator.optString("name", "");
            JSONObject thumb = o.optJSONObject("thumbnail");
            if (thumb != null) it.thumbPath = thumb.optString("path", "");
            if (!it.code.isEmpty()) out.add(it);
        }
        return out;
    }

    /** 下载官方 zip（默认 33³ grid），返回原始字节。 */
    public static byte[] downloadZip(String code) throws Exception {
        JSONObject req = new JSONObject();
        req.put("code", code);
        return postBytes("/community/luts/download", req.toString(), "application/zip", 120000);
    }

    /** 下载缩略图 / 样例图。 */
    public static byte[] downloadImage(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "okhttp/4.12.0");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            return readAll(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    /** 解压 zip 里的所有 .cube 到本机库，返回写入数量。 */
    public static int extractCubes(byte[] zip, File dir, String fallbackName) throws Exception {
        if (dir == null) throw new Exception("LUT 目录不可用");
        if (!dir.exists()) dir.mkdirs();
        ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip));
        int n = 0;
        try {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String name = e.getName() == null ? "" : e.getName();
                if (!name.toLowerCase(Locale.US).endsWith(".cube")) continue;
                String base = new File(name).getName();
                if (base.isEmpty()) base = fallbackName;
                base = base.replaceAll("[\\\\/:*?\"<>|]", "_");
                if (!base.toLowerCase(Locale.US).endsWith(".cube")) base = base + ".cube";
                File out = new File(dir, base);
                if (out.exists()) out = new File(dir, safe(fallbackName) + "_" + (n + 1) + ".cube");
                FileOutputStream fos = new FileOutputStream(out);
                try {
                    byte[] buf = new byte[8192];
                    int r;
                    while ((r = zis.read(buf)) > 0) fos.write(buf, 0, r);
                } finally {
                    fos.close();
                }
                n++;
            }
        } finally {
            try { zis.close(); } catch (Throwable ignored) { }
        }
        if (n == 0) throw new Exception("压缩包里没有 .cube 文件");
        return n;
    }

    private static String safe(String s) {
        if (s == null || s.isEmpty()) return "official_lut";
        return s.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    // ---------------- HTTP ----------------

    private static JSONObject postJson(String path, String body) throws Exception {
        String raw = postString(path, body);
        return new JSONObject(raw);
    }

    private static String postString(String path, String body) throws Exception {
        byte[] b = postBytes(path, body, "application/json", 20000);
        return new String(b, "UTF-8");
    }

    private static byte[] postBytes(String path, String body, String accept, int readTimeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(API + path).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(10000);
        c.setReadTimeout(readTimeout);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", accept);
        c.setRequestProperty("User-Agent", "okhttp/4.12.0");
        c.setRequestProperty("lutapp-api-key", "111");
        try {
            OutputStream os = c.getOutputStream();
            try { os.write(body.getBytes("UTF-8")); } finally { os.close(); }
            int code = c.getResponseCode();
            InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            byte[] data = readAll(is);
            if (code != 200) {
                String snippet = "";
                try { snippet = new String(data, "UTF-8"); } catch (Throwable ignored) { }
                if (snippet.length() > 160) snippet = snippet.substring(0, 160);
                throw new Exception("官方服务器 HTTP " + code + " " + snippet);
            }
            return data;
        } catch (javax.net.ssl.SSLException ssl) {
            throw new Exception("连接官方 LUT 服务器失败（TLS/网络）：" + ssl.getMessage());
        } finally {
            c.disconnect();
        }
    }

    private static byte[] readAll(InputStream is) throws Exception {
        if (is == null) return new byte[0];
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[8192];
            int r;
            while ((r = is.read(buf)) > 0) bos.write(buf, 0, r);
        } finally {
            try { is.close(); } catch (Throwable ignored) { }
        }
        return bos.toByteArray();
    }
}
