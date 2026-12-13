package com.fish.lumixhdr;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * v0.3 核心：安全删除。
 *
 * 事故背景：
 *   老版本靠 DISPLAY_NAME(不含扩展名) + MediaStore.DATA 去匹配原片再删。
 *   Android 10+ 拿不到 DATA 列，退化成"按文件名盲删"，历史上一轮误删了用户 3 张照片。
 *
 * 新规则（三道闸，任何一道不过就拒绝，并写日志）：
 *   ① 记名：本 App 每次写输出文件，ContentResolver.insert() 一返回就立刻把
 *      Uri + _ID 追加进 SharedPreferences 里的 JSON 登记表（owned=true）。
 *   ② 认门：删除只接受"登记表里存在，且 owned=true"的 Uri。凡是不在表里的一律
 *      REFUSED_NOT_REGISTERED；在表里但 owned=false 的一律 REFUSED_NOT_OWNED。
 *      用户相机拍的 RW2/JPG 从来没有被本 App insert 过，所以永远进不了这张表 ——
 *      也就是本 App 在代码层面不可能删用户的照片。
 *   ③ 演练：dry-run 默认开启，只打印"将要删除 X 个（uri 列表）"，不执行。
 *      必须在设置里显式关掉 dry-run 才会真的调 ContentResolver.delete(uri, null, null)。
 *
 * 注意：全程用 ContentResolver.delete，不用 File.delete（文件路径可以被拼错，Uri 不会）。
 */
public final class SafeDelete {

    /** 注入版：登记表存放在宿主 Lab 的 SharedPreferences 里（进程内注入，天然同 uid） */
    public static final String PREF = "hdr_safe_delete_v3";
    private static final String KEY_REG = "owned_uris";
    private static final String KEY_DRY = "dry_run";
    private static final int MAX_ENTRIES = 500;

    public static final int ALLOWED = 1;
    public static final int DRY_RUN_ONLY = 2;
    public static final int REFUSED_NOT_REGISTERED = 3;
    public static final int REFUSED_NOT_OWNED = 4;
    public static final int REFUSED_ERROR = 5;

    /** 登记表里的一条 */
    public static final class Entry {
        public String uri = "";
        public long id = -1;
        public String path = "";
        public String name = "";
        public long bytes = 0;
        public String groupKey = "";
        public long addedAt = 0;
        public String kind = "app_inserted";
        public boolean owned = true;

        String toJson() {
            JSONObject o = new JSONObject();
            RunLog.p(o, "uri", uri);
            RunLog.p(o, "id", id);
            RunLog.p(o, "path", path);
            RunLog.p(o, "name", name);
            RunLog.p(o, "bytes", bytes);
            RunLog.p(o, "group_key", groupKey);
            RunLog.p(o, "added_at", addedAt);
            RunLog.p(o, "kind", kind);
            RunLog.p(o, "owned", owned);
            return o.toString();
        }

        static Entry fromJson(JSONObject o) {
            Entry e = new Entry();
            e.uri = o.optString("uri", "");
            e.id = o.optLong("id", -1);
            e.path = o.optString("path", "");
            e.name = o.optString("name", "");
            e.bytes = o.optLong("bytes", 0);
            e.groupKey = o.optString("group_key", "");
            e.addedAt = o.optLong("added_at", 0);
            e.kind = o.optString("kind", "app_inserted");
            e.owned = o.optBoolean("owned", true);
            return e;
        }
    }

    /** 一次删除判定的结果 */
    public static final class Verdict {
        public int code = REFUSED_ERROR;
        public String uri = "";
        public String reason = "";
        public int deletedRows = 0;

        public String label() {
            switch (code) {
                case ALLOWED: return "ALLOWED";
                case DRY_RUN_ONLY: return "DRY_RUN_ONLY";
                case REFUSED_NOT_REGISTERED: return "REFUSED_NOT_REGISTERED";
                case REFUSED_NOT_OWNED: return "REFUSED_NOT_OWNED";
                default: return "REFUSED_ERROR";
            }
        }

        public boolean wouldDelete() {
            return code == ALLOWED || code == DRY_RUN_ONLY;
        }
    }

    private SafeDelete() { }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------------
    // 登记表
    // ---------------------------------------------------------------

    public static List<Entry> list(Context c) {
        List<Entry> out = new ArrayList<>();
        String raw = sp(c).getString(KEY_REG, "");
        if (raw == null || raw.isEmpty()) return out;
        try {
            JSONArray a = new JSONArray(raw);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null) out.add(Entry.fromJson(o));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void save(Context c, List<Entry> list) {
        JSONArray a = new JSONArray();
        int from = Math.max(0, list.size() - MAX_ENTRIES);
        for (int i = from; i < list.size(); i++) {
            try { a.put(new JSONObject(list.get(i).toJson())); } catch (Throwable ignored) { }
        }
        sp(c).edit().putString(KEY_REG, a.toString()).commit();
    }

    /**
     * ① 记名：必须在 ContentResolver.insert() 返回后立刻调用。
     * 用 commit() 同步落盘，避免"登记还没写进磁盘 App 就被杀"的窗口。
     */
    public static Entry register(Context c, Uri uri, long id, String path,
                                 String name, long bytes, String groupKey) {
        Entry e = new Entry();
        e.uri = uri == null ? "" : uri.toString();
        e.id = id;
        e.path = path == null ? "" : path;
        e.name = name == null ? "" : name;
        e.bytes = bytes;
        e.groupKey = groupKey == null ? "" : groupKey;
        e.addedAt = System.currentTimeMillis();
        e.kind = "app_inserted";
        e.owned = true;
        List<Entry> all = list(c);
        // 同一个 Uri 重复登记就更新
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).uri.equals(e.uri)) { all.set(i, e); save(c, all); return e; }
        }
        all.add(e);
        save(c, all);
        return e;
    }

    public static void updateBytes(Context c, Uri uri, long bytes) {
        List<Entry> all = list(c);
        String u = uri == null ? "" : uri.toString();
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).uri.equals(u)) {
                all.get(i).bytes = bytes;
                save(c, all);
                return;
            }
        }
    }

    private static void unregister(Context c, String uri) {
        List<Entry> all = list(c);
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).uri.equals(uri)) { all.remove(i); save(c, all); return; }
        }
    }

    public static Entry findByUri(Context c, Uri uri) {
        if (uri == null) return null;
        String u = uri.toString();
        for (Entry e : list(c)) if (e.uri.equals(u)) return e;
        return null;
    }

    public static Entry findByPath(Context c, String path) {
        if (path == null || path.isEmpty()) return null;
        for (Entry e : list(c)) if (e.path.equals(path)) return e;
        return null;
    }

    /** 本 App 自己插入的文件（用来给"清理"做候选） */
    public static List<Entry> ownedEntries(Context c) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : list(c)) if (e.owned && !e.uri.isEmpty()) out.add(e);
        return out;
    }

    public static void clearRegistry(Context c) {
        sp(c).edit().remove(KEY_REG).commit();
    }

    // ---------------------------------------------------------------
    // dry-run 开关（默认开）
    // ---------------------------------------------------------------

    public static boolean isDryRun(Context c) {
        return sp(c).getBoolean(KEY_DRY, true);       // 默认 true —— 这是安全底线
    }

    public static void setDryRun(Context c, boolean v) {
        sp(c).edit().putBoolean(KEY_DRY, v).commit();
    }

    // ---------------------------------------------------------------
    // 判定 + 删除
    // ---------------------------------------------------------------

    /**
     * 闸门判定：只判定不执行。
     * @param uri 待删 Uri；原片没有 MediaStore Uri 时传 null（会被判 REFUSED_NOT_REGISTERED）
     */
    public static Verdict judge(Context c, Uri uri, String note) {
        Verdict v = new Verdict();
        v.uri = uri == null ? "" : uri.toString();
        if (uri == null || v.uri.isEmpty()) {
            v.code = REFUSED_NOT_REGISTERED;
            v.reason = "no_uri:" + (note == null ? "" : note);
            return v;
        }
        Entry e = findByUri(c, uri);
        if (e == null) {
            v.code = REFUSED_NOT_REGISTERED;
            v.reason = "not_in_registry";
            return v;
        }
        if (!e.owned) {
            v.code = REFUSED_NOT_OWNED;
            v.reason = "entry_not_owned";
            return v;
        }
        v.code = isDryRun(c) ? DRY_RUN_ONLY : ALLOWED;
        v.reason = isDryRun(c) ? "dry_run_on" : "ok";
        return v;
    }

    /** 真删（只有 judge 给出 ALLOWED 时才允许调用） */
    public static Verdict delete(Context c, Uri uri) {
        Verdict v = judge(c, uri, null);
        if (v.code != ALLOWED) return v;
        try {
            ContentResolver cr = c.getContentResolver();
            int rows = cr.delete(uri, null, null);
            v.deletedRows = rows;
            if (rows > 0) unregister(c, uri.toString());
            if (rows <= 0) { v.code = REFUSED_ERROR; v.reason = "delete_rows=0"; }
        } catch (Throwable t) {
            v.code = REFUSED_ERROR;
            v.reason = String.valueOf(t);
        }
        return v;
    }

    /** 原片从来不是我们插入的 —— 这条只为了把"拒绝"写进日志，永远不产生删除动作 */
    public static Verdict refuseOriginal(String path) {
        Verdict v = new Verdict();
        v.code = REFUSED_NOT_REGISTERED;
        v.uri = "";
        v.reason = "original_never_inserted_by_app:" + path;
        return v;
    }

    /**
     * 兜底核验：Uri 还在不在（可选）。删之前用它确认不是"幽灵条目"。
     */
    public static boolean exists(Context c, Uri uri) {
        if (uri == null) return false;
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(uri,
                    new String[]{MediaStore.MediaColumns._ID}, null, null, null);
            return cur != null && cur.moveToFirst();
        } catch (Throwable t) {
            return false;
        } finally {
            if (cur != null) try { cur.close(); } catch (Throwable ignored) { }
        }
    }

    /** 日志辅助：把 Uri 清单压成一行 */
    public static String joinUris(List<Uri> uris) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < uris.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(uris.get(i));
        }
        return sb.toString();
    }

    /** 日志辅助：把登记表压成一行 */
    public static String joinEntries(List<Entry> es) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < es.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(es.get(i).uri);
        }
        return sb.toString();
    }

    /** 是否有持久的写权限（MANAGE_EXTERNAL_STORAGE 下 insert/delete 都放行） */
    public static boolean hasPersistedWrite(Context c) {
        try {
            List<UriPermission> ps = c.getContentResolver().getPersistedUriPermissions();
            return ps != null && !ps.isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    // ===============================================================
    // fix2：真正删除「手机里的源片」（相机机身里的原片当然不受影响）
    //
    // 与上面「本 App 自己输出」的登记表门禁完全独立：这里的目标是
    // 相机传到手机上的原始照片（Lab 负责传输，所以 MediaStore 里 owner 是 Lab），
    // 删除权限、防误删全部靠下面四道闸，绝不按目录批量删。
    // ===============================================================

    /**
     * 允许删除源片的目录（相对外部存储根，末尾带 /）。
     *
     * 为什么只认这三个：相机传输的落点就这三个（Lab 的传输设置），
     * 别的路径一律跳过并记录 —— 即使传进来的 path 被伪造/被拼错也删不到别处。
     */
    public static final String[] SRC_DIR_WHITELIST = {
            "Pictures/LUMIXLab/",
            "DCIM/LUMIXLab/",
            "Download/LUMIXLab/",
    };

    /** 一个源片的删除结果（HdrBoot 会把它写进 run-log：路径 / 体积 / 结果） */
    public static final class SourceResult {
        public String path = "";
        public String name = "";
        public long bytes = 0;
        /** 命中的白名单目录（相对路径） */
        public String dir = "";
        /** deleted / skipped / failed */
        public String state = "failed";
        /** mediastore / file / ""（未执行） */
        public String method = "";
        public String uri = "";
        public int deletedRows = 0;
        public String reason = "";
    }

    /**
     * 删除这一组自己的源片（用组内 Rw2Exif.path 精确路径，绝不扫描目录批量删）。
     *
     * 只能在调用方确认「合成成功 && 开关打开」之后调用。
     */
    public static List<SourceResult> deleteSourceGroup(Context c, List<Rw2Exif> group) {
        List<SourceResult> out = new ArrayList<>();
        if (group == null || group.isEmpty()) return out;
        for (Rw2Exif e : group) {
            SourceResult r;
            try {
                r = deleteSourceFile(c, e);
            } catch (Throwable t) {
                r = new SourceResult();
                if (e != null) { r.path = e.path == null ? "" : e.path; r.name = e.name == null ? "" : e.name; r.bytes = e.fileSize; }
                r.state = "failed";
                r.reason = "exception:" + t;
            }
            out.add(r);
            logSourceResult(r);
        }
        return out;
    }

    /**
     * 删单个源片。四道闸：
     *   ① 路径必须位于 Pictures/LUMIXLab、DCIM/LUMIXLab、Download/LUMIXLab 之一；
     *   ② 文件名必须与扫描时一致（防同名替换）；
     *   ③ 体积必须与扫描时一致（防传一半 / 被换过）；
     *   ④ 先 ContentResolver.delete(uri)（Lab 是这些文件的创建者，走 MediaStore
     *      才不会在相册里留幽灵条目）；查不到 uri 或删除失败再退 File.delete；
     *      两者都失败把原因写进结果。
     */
    public static SourceResult deleteSourceFile(Context c, Rw2Exif e) {
        SourceResult r = new SourceResult();
        if (e == null) { r.state = "skipped"; r.reason = "null_entry"; return r; }
        r.path = e.path == null ? "" : e.path;
        r.name = e.name == null ? "" : e.name;
        r.bytes = e.fileSize;
        if (r.path.isEmpty() || r.name.isEmpty()) {
            r.state = "skipped";
            r.reason = "missing_meta";
            return r;
        }

        // ① 目录白名单
        String rel = allowedSrcDir(r.path);
        if (rel == null) {
            r.state = "skipped";
            r.reason = "dir_not_allowed";
            return r;
        }
        r.dir = rel;

        // ②③ 名字 + 体积必须与扫描时一致
        File f = new File(r.path);
        try {
            if (!f.isFile()) { r.state = "skipped"; r.reason = "file_missing"; return r; }
            if (!f.getName().equals(e.name)) { r.state = "skipped"; r.reason = "name_mismatch"; return r; }
            long len = f.length();
            if (e.fileSize <= 0 || len != e.fileSize) {
                r.state = "skipped";
                r.reason = "size_mismatch(" + len + "!=" + e.fileSize + ")";
                return r;
            }
        } catch (Throwable t) {
            r.state = "skipped";
            r.reason = "stat_failed:" + t;
            return r;
        }

        // ④ 优先走 MediaStore（relative_path + _display_name + _size 查 uri）
        Uri uri = findSourceUri(c, rel, e.name, e.fileSize);
        if (uri != null) {
            r.uri = uri.toString();
            try {
                int rows = c.getContentResolver().delete(uri, null, null);
                r.deletedRows = rows;
                if (rows > 0) {
                    r.state = "deleted";
                    r.method = "mediastore";
                    r.reason = "ok";
                    return r;
                }
                r.reason = "mediastore_rows=0";
            } catch (Throwable t) {
                r.reason = "mediastore_error:" + t;
            }
        } else {
            r.reason = "no_mediastore_row";
        }

        // ⑤ 回退 File.delete
        try {
            boolean ok = f.delete();
            if (ok) {
                r.state = "deleted";
                r.method = "file";
                r.reason = (r.reason.isEmpty() ? "file_delete_ok" : r.reason + ";file_delete_ok");
                return r;
            }
            r.reason = r.reason + ";file_delete_false";
        } catch (Throwable t) {
            r.reason = r.reason + ";file_delete_error:" + t;
        }
        r.state = "failed";
        return r;
    }

    /** 源片路径必须在三个 LUMIXLab 目录之一（在目录树里，防目录穿越） */
    public static String allowedSrcDir(String absPath) {
        if (absPath == null || absPath.isEmpty()) return null;
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root == null) return null;
            String p = new File(absPath).getCanonicalPath();
            for (String rel : SRC_DIR_WHITELIST) {
                File dir = new File(root, rel);
                String dirP = dir.getCanonicalPath();
                if (!dirP.endsWith(File.separator)) dirP = dirP + File.separator;
                if (p.startsWith(dirP) && p.length() > dirP.length()) return rel;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /**
     * 用 relative_path + _display_name + _size 查 MediaStore 行。
     * 先查 Files 表（RW2 / JPG 都在里面），再查 Images 表兜底。
     */
    public static Uri findSourceUri(Context c, String relPath, String name, long size) {
        if (relPath == null || relPath.isEmpty() || name == null || name.isEmpty()) return null;
        Uri[] bases = new Uri[]{
                MediaStore.Files.getContentUri("external"),
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        };
        String sel = MediaStore.MediaColumns.RELATIVE_PATH + "=? AND "
                + MediaStore.MediaColumns.DISPLAY_NAME + "=? AND "
                + MediaStore.MediaColumns.SIZE + "=?";
        String[] args = new String[]{relPath, name, String.valueOf(size)};
        for (Uri base : bases) {
            Cursor cur = null;
            try {
                cur = c.getContentResolver().query(base,
                        new String[]{MediaStore.MediaColumns._ID}, sel, args, null);
                if (cur != null && cur.moveToFirst()) {
                    long id = cur.getLong(0);
                    if (id > 0) return ContentUris.withAppendedId(base, id);
                }
            } catch (Throwable ignored) {
            } finally {
                if (cur != null) try { cur.close(); } catch (Throwable ignored) { }
            }
        }
        return null;
    }

    private static void logSourceResult(SourceResult r) {
        try {
            android.util.Log.i("LumixHdr", "删除手机源片 " + r.state + " · " + r.path
                    + " (" + r.bytes + " B) method=" + (r.method.isEmpty() ? "-" : r.method)
                    + (r.uri.isEmpty() ? "" : " uri=" + r.uri)
                    + (r.reason.isEmpty() ? "" : " reason=" + r.reason));
        } catch (Throwable ignored) { }
    }
}
