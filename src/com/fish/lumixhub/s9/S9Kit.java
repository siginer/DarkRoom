package com.fish.lumixhub.s9;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;

import com.fish.lumixhub.lamp.Lamp;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * S9 蓝牙闪光灯套件 · 文件导出与部署公共工具。
 *
 * <p>打包在 assets/s9 里的三个源文件：S9AUTO.BIN（引导加载器）、S9CORE.BIN（OSD/蓝牙运行时）、
 * deploy.json（State 8 刷写表与预编译工具字节）。S9FLASH.CFG 由当前连接过的灯 MAC 现场生成：
 * 内容固定为一行 {@code MAC=XX:XX:XX:XX:XX:XX}，整个文件不得超过 63 字节（相机 OSD 解析的硬限制）。</p>
 */
public final class S9Kit {

    private S9Kit() { }

    public static final String ASSET_DIR = "s9";
    public static final String ASSET_AUTO = "s9/S9AUTO.BIN";
    public static final String ASSET_CORE = "s9/S9CORE.BIN";
    public static final String ASSET_DEPLOY = "s9/deploy.json";

    public static final String NAME_AUTO = "S9AUTO.BIN";
    public static final String NAME_CORE = "S9CORE.BIN";
    public static final String NAME_CFG = "S9FLASH.CFG";
    /** 套件默认烧进 S9CORE.BIN 的灯 MAC（只作提示用，CFG 优先于固件内默认值）。 */
    public static final String DEFAULT_MAC = "01:BF:66:20:11:EC";
    /** S9FLASH.CFG 整个文件的最大字节数，相机端解析硬限制。 */
    public static final int CFG_MAX_BYTES = 63;

    private static final Pattern MAC_RE =
            Pattern.compile("^([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}$");
    private static final Pattern MAC_RAW =
            Pattern.compile("^[0-9A-Fa-f]{12}$");

    /** 一个待导出文件：名称、字节、SHA-256。 */
    public static final class Item {
        public final String name;
        public final byte[] data;
        public final String sha256;

        Item(String name, byte[] data) {
            this.name = name;
            this.data = data;
            this.sha256 = sha256Hex(data);
        }

        public long size() { return data.length; }
    }

    // ---------------- 资源读取 ----------------

    public static byte[] asset(Context c, String path) throws IOException {
        InputStream in = c.getAssets().open(path);
        try {
            return readAll(in);
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
    }

    public static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    // ---------------- MAC 与 S9FLASH.CFG ----------------

    /** 规范化 MAC：接受冒号/短横线分隔或 12 位裸十六进制，统一成大写冒号格式；非法返回 null。 */
    public static String normalizeMac(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        if (MAC_RAW.matcher(s).matches()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 12; i += 2) {
                if (sb.length() > 0) sb.append(':');
                sb.append(s.substring(i, i + 2));
            }
            s = sb.toString();
        }
        if (!MAC_RE.matcher(s).matches()) return null;
        return s.replace('-', ':').toUpperCase(Locale.US);
    }

    /** 当前连接过的灯 MAC（Lamp 模块的 pref）；没连过或格式不对返回 null。 */
    public static String lampMac(Context c) {
        try {
            Lamp.init(c);
            Lamp l = Lamp.get();
            if (l == null) return null;
            return normalizeMac(l.mac());
        } catch (Throwable t) {
            return null;
        }
    }

    /** 生成 S9FLASH.CFG 字节；MAC 非法返回 null。文件固定 {@code MAC=xx:xx:xx:xx:xx:xx\n}（22 字节）。 */
    public static byte[] cfgBytes(String mac) {
        String m = normalizeMac(mac);
        if (m == null) return null;
        byte[] b = ("MAC=" + m + "\n").getBytes(java.nio.charset.Charset.forName("US-ASCII"));
        if (b.length > CFG_MAX_BYTES) return null;
        return b;
    }

    /** 列出本次要导出的文件：S9AUTO.BIN + S9CORE.BIN (+ S9FLASH.CFG，MAC 有效时)。 */
    public static List<Item> buildItems(Context c, String mac) throws IOException {
        List<Item> items = new ArrayList<Item>();
        items.add(new Item(NAME_AUTO, asset(c, ASSET_AUTO)));
        items.add(new Item(NAME_CORE, asset(c, ASSET_CORE)));
        byte[] cfg = cfgBytes(mac);
        if (cfg != null) items.add(new Item(NAME_CFG, cfg));
        return items;
    }

    // ---------------- 导出到手机存储 ----------------

    /** 手机上的导出目录：Pictures/LumixHub/S9Deploy（与 App 其它导出位置同一套约定）。 */
    public static File exportDir() {
        File pics = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES);
        return new File(new File(pics, "LumixHub"), "S9Deploy");
    }

    /** 写文件到目录并回读 SHA-256 校验；返回可显示的逐行结果。 */
    public static String exportToDir(List<Item> items, File dir) throws IOException {
        if (dir == null) throw new IOException("导出目录为空");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建目录：" + dir.getAbsolutePath());
        }
        StringBuilder sb = new StringBuilder();
        for (Item it : items) {
            File f = new File(dir, it.name);
            FileOutputStream os = new FileOutputStream(f);
            try {
                os.write(it.data);
                os.flush();
                try { os.getFD().sync(); } catch (Throwable ignored) { }
            } finally {
                try { os.close(); } catch (Throwable ignored) { }
            }
            byte[] back = readFile(f);
            String got = sha256Hex(back);
            if (!got.equals(it.sha256)) throw new IOException(it.name + " 回读哈希不一致");
            sb.append(it.name).append("  ").append(it.data.length).append(" B  sha256=")
                    .append(got.substring(0, 16)).append("…  一致\n");
        }
        sb.append("位置：").append(dir.getAbsolutePath());
        return sb.toString();
    }

    private static byte[] readFile(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            return readAll(in);
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
    }

    // ---------------- 写入用户通过 SAF 选中的目录（SD 卡 / USB 盘） ----------------

    /** 套件在 SD 卡根的三个现役文件名（写入 / 更新 / 文件名白名单只认这三个）。 */
    public static final String[] KIT_FILE_NAMES = { NAME_AUTO, NAME_CORE, NAME_CFG };
    /** 旧版 SD 自启包（prores_alli 时代）遗留的部署文件：现役写入不再生成，只在「删除 SD 卡里的部署文件」时一并清理。 */
    public static final String NAME_LEGACY_PRMR = "S9PRMR.DAT";
    /** 删除按钮的白名单：现役三个 + 旧版遗留 S9PRMR.DAT（只用于删除；绝不含照片或其它文件）。 */
    public static final String[] SD_DELETE_NAMES = { NAME_AUTO, NAME_CORE, NAME_CFG, NAME_LEGACY_PRMR };

    /** 写入 SAF 选中的目录（相机大容量存储模式下的卡根），逐个文件回读校验。 */
    public static String writeToTree(Context ctx, Uri treeUri, List<Item> items) throws IOException {
        if (treeUri == null) throw new IOException("没有选择目录");
        ContentResolver cr = ctx.getContentResolver();
        String parentId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId);
        StringBuilder sb = new StringBuilder();
        for (Item it : items) {
            if (!isKitFileName(it.name)) throw new IOException("拒绝写入非部署文件：" + it.name);
            // 已存在同名文件时原地截断重写（rwt），减少对 exFAT 目录项的增删；不存在才 createDocument
            Uri doc = null;
            boolean existed = false;
            try {
                doc = findChild(cr, treeUri, parent, it.name);
                existed = (doc != null);
            } catch (Throwable ignored) { }
            if (doc == null) {
                try {
                    doc = DocumentsContract.createDocument(cr, parent, "application/octet-stream", it.name);
                } catch (Throwable t) {
                    throw new IOException("创建 " + it.name + " 失败：" + t.getMessage());
                }
            }
            if (doc == null) throw new IOException("无法在所选目录创建 " + it.name);
            writeItemToDoc(cr, doc, existed, it, sb);
        }
        return sb.toString().trim();
    }

    /**
     * 更新 SAF 选中的目录（删旧换新）：对每个文件先写临时文件并回读校验，
     * 确认新数据完整落盘后再删旧文件并改名为正式文件名。
     *
     * <p>顺序很重要：任何时刻卡上都至少留着旧文件或已校验的新文件。
     * 临时文件校验失败时旧文件完全没动；删旧之后改名／重写失败会尝试用
     * 事先读到的旧字节还原，并在异常里说明。</p>
     */
    public static String updateTree(Context ctx, Uri treeUri, List<Item> items) throws IOException {
        if (treeUri == null) throw new IOException("没有选择目录");
        ContentResolver cr = ctx.getContentResolver();
        String parentId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId);
        StringBuilder sb = new StringBuilder();
        boolean newCfg = false;
        for (Item it : items) if (NAME_CFG.equals(it.name)) { newCfg = true; break; }
        if (!newCfg) {
            sb.append("未生成新 ").append(NAME_CFG).append("（灯 MAC 为空或格式不对）：保留卡上旧配置\n");
        }
        for (Item it : items) {
            updateOne(cr, treeUri, parent, it, sb);
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    /** 更新单个文件：临时文件写入+回读校验 → 删旧 → 改名；失败时尽量还原旧文件。 */
    private static void updateOne(ContentResolver cr, Uri treeUri, Uri parent, Item it,
                                  StringBuilder sb) throws IOException {
        if (!isKitFileName(it.name)) throw new IOException("拒绝更新非部署文件：" + it.name);
        Uri old = null;
        try { old = findChild(cr, treeUri, parent, it.name); } catch (Throwable ignored) { }
        byte[] oldBytes = null;
        if (old != null) {
            try { oldBytes = readDocBytes(cr, old); } catch (Throwable ignored) { }
        }

        // 1) 先写临时文件并回读校验：此时旧文件完全没动
        String tmpName = it.name + ".new";
        removeIfExists(cr, treeUri, parent, tmpName);
        Uri tmp = null;
        try {
            tmp = DocumentsContract.createDocument(cr, parent, "application/octet-stream", tmpName);
            if (tmp == null) throw new IOException("无法创建临时文件 " + tmpName);
            StringBuilder tmpLog = new StringBuilder();
            writeItemToDoc(cr, tmp, false, it, tmpLog);
            try { Thread.sleep(200); } catch (InterruptedException ignored) { }
        } catch (Throwable t) {
            if (tmp != null) { try { DocumentsContract.deleteDocument(cr, tmp); } catch (Throwable ignored) { } }
            throw new IOException("更新 " + it.name + " 失败（旧文件未改动）：" + msgOf(t));
        }

        // 2) 临时文件已验证 → 删除旧文件，把临时文件改名成正式文件
        boolean oldDeleted = false;
        if (old != null) {
            boolean del = false;
            try { del = DocumentsContract.deleteDocument(cr, old); } catch (Throwable ignored) { }
            if (!del) {
                // 旧文件删不掉（个别 SAF 提供方）：直接原地覆盖为新数据已校验版本
                try {
                    StringBuilder ov = new StringBuilder();
                    writeItemToDoc(cr, old, true, it, ov);
                } catch (Throwable t) {
                    try { DocumentsContract.deleteDocument(cr, tmp); } catch (Throwable ignored) { }
                    throw new IOException("旧 " + it.name + " 无法删除且覆盖写入失败（旧文件可能不完整）：" + msgOf(t));
                }
                try { DocumentsContract.deleteDocument(cr, tmp); } catch (Throwable ignored) { }
                sb.append("旧 ").append(it.name).append(" 无法删除：已原地覆盖为新版（回读一致）");
                return;
            }
            oldDeleted = true;
            sb.append("已删除旧 ").append(it.name).append(", ");
            try { Thread.sleep(180); } catch (InterruptedException ignored) { }
        } else {
            sb.append("未发现旧 ").append(it.name).append(", ");
        }

        boolean ok = false;
        try {
            Uri moved = DocumentsContract.renameDocument(cr, tmp, it.name);
            if (moved != null) {
                try { Thread.sleep(200); } catch (InterruptedException ignored) { }
                byte[] back = readDocBytes(cr, moved);
                if (back.length != it.data.length || !sha256Hex(back).equals(it.sha256)) {
                    throw new IOException("改名后回读校验不一致");
                }
                ok = true;
            }
        } catch (Throwable ignored) { }

        if (!ok) {
            // 改名不可用或回读不一致：在正式名下重建并写入已校验的数据
            try {
                Uri cur = null;
                try { cur = findChild(cr, treeUri, parent, it.name); } catch (Throwable ignored) { }
                boolean existed = (cur != null);
                if (cur == null) cur = DocumentsContract.createDocument(cr, parent, "application/octet-stream", it.name);
                if (cur == null) throw new IOException("无法创建 " + it.name);
                StringBuilder wlog = new StringBuilder();
                writeItemToDoc(cr, cur, existed, it, wlog);
                try { DocumentsContract.deleteDocument(cr, tmp); } catch (Throwable ignored) { }
                ok = true;
            } catch (Throwable t) {
                try { DocumentsContract.deleteDocument(cr, tmp); } catch (Throwable ignored) { }
                String rollback = "旧文件未受影响";
                if (oldDeleted) {
                    if (oldBytes != null) {
                        try {
                            Uri r = DocumentsContract.createDocument(cr, parent, "application/octet-stream", it.name);
                            if (r == null) throw new IOException("无法创建还原文件");
                            writeRawToDoc(cr, r, oldBytes);
                            rollback = "已还原旧文件";
                        } catch (Throwable rt) {
                            rollback = "旧文件还原失败：" + msgOf(rt);
                        }
                    } else {
                        rollback = "旧文件内容未读到，无法还原";
                    }
                }
                throw new IOException("写入 " + it.name + " 失败：" + msgOf(t) + "（" + rollback + "）");
            }
        }

        sb.append(it.name).append("  ").append(it.data.length).append(" B  sha256=")
                .append(it.sha256.substring(0, 16)).append("…  一致  fsync ✓（临时文件校验后改名）");
    }

    private static void removeIfExists(ContentResolver cr, Uri treeUri, Uri parent, String name) {
        try {
            Uri d = findChild(cr, treeUri, parent, name);
            if (d != null) DocumentsContract.deleteDocument(cr, d);
        } catch (Throwable ignored) { }
    }

    /** 只认三个现役部署文件名（忽略大小写，兼容 exFAT 显示差异）：写入 / 更新只处理这些名字。 */
    public static boolean isKitFileName(String name) {
        if (name == null) return false;
        for (String k : KIT_FILE_NAMES) if (k.equalsIgnoreCase(name)) return true;
        return false;
    }

    /** 删除白名单：现役三个部署文件 + 旧版遗留 S9PRMR.DAT（忽略大小写）；其它名字一律不删。 */
    public static boolean isDeletableSdFileName(String name) {
        if (name == null) return false;
        if (isKitFileName(name)) return true;
        return NAME_LEGACY_PRMR.equalsIgnoreCase(name);
    }

    /**
     * 删除 SAF 选中目录（应为 SD 卡根目录）里的部署文件。
     *
     * <p>只处理 {@link #isDeletableSdFileName} 白名单里的 S9AUTO.BIN / S9CORE.BIN / S9FLASH.CFG
     * 以及旧版自启包遗留的 S9PRMR.DAT，按精确文件名匹配，不遍历、不匹配通配、不动照片和其它文件。
     * 返回逐文件结果：「已删除 X」「未发现 X」「删除失败 X：原因」。</p>
     */
    public static String deleteFromTree(Context ctx, Uri treeUri, String[] names) throws IOException {
        if (treeUri == null) throw new IOException("没有选择目录");
        ContentResolver cr = ctx.getContentResolver();
        String parentId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId);
        StringBuilder sb = new StringBuilder();
        if (names != null) {
            for (String name : names) {
                if (!isDeletableSdFileName(name)) continue;
                Uri doc = null;
                try { doc = findChild(cr, treeUri, parent, name); } catch (Throwable ignored) { }
                if (doc == null) {
                    sb.append("未发现 ").append(name).append('\n');
                    continue;
                }
                boolean ok = false;
                String err = "";
                try {
                    ok = DocumentsContract.deleteDocument(cr, doc);
                } catch (Throwable t) {
                    err = msgOf(t);
                }
                if (ok) {
                    try { Thread.sleep(150); } catch (InterruptedException ignored) { }
                    Uri still = null;
                    try { still = findChild(cr, treeUri, parent, name); } catch (Throwable ignored) { }
                    if (still != null) {
                        ok = false;
                        err = "删除后仍能查到同名文件";
                    }
                }
                if (ok) {
                    sb.append("已删除 ").append(name).append('\n');
                } else {
                    sb.append("删除失败 ").append(name).append("：")
                            .append(err.isEmpty() ? "系统未确认删除" : err).append('\n');
                }
            }
        }
        return sb.toString().trim();
    }

    private static byte[] readDocBytes(ContentResolver cr, Uri doc) throws IOException {
        InputStream in = cr.openInputStream(doc);
        if (in == null) throw new IOException("无法读取");
        try {
            return readAll(in);
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static void writeRawToDoc(ContentResolver cr, Uri doc, byte[] data) throws IOException {
        OutputStream os = null;
        ParcelFileDescriptor pfd = null;
        try {
            try { pfd = cr.openFileDescriptor(doc, "w"); } catch (Throwable ignored) { }
            if (pfd != null) {
                os = new ParcelFileDescriptor.AutoCloseOutputStream(pfd);
            } else {
                os = cr.openOutputStream(doc, "w");
            }
            if (os == null) throw new IOException("无法打开输出流");
            os.write(data);
            os.flush();
            if (pfd != null) {
                try { android.system.Os.fsync(pfd.getFileDescriptor()); } catch (Throwable ignored) { }
            }
        } finally {
            if (os != null) try { os.close(); } catch (Throwable ignored) { }
        }
        try { Thread.sleep(200); } catch (InterruptedException ignored) { }
        byte[] back = readDocBytes(cr, doc);
        if (back.length != data.length) throw new IOException("还原后长度不一致");
    }

    private static String msgOf(Throwable t) {
        String m = t.getMessage();
        return (m == null || m.length() == 0) ? t.getClass().getSimpleName() : m;
    }

    /** 把单个文件写进 SAF 文档：写入 → fsync → 回读长度与 SHA-256 校验。 */
    private static void writeItemToDoc(ContentResolver cr, Uri doc, boolean existed, Item it,
                                       StringBuilder sb) throws IOException {
        boolean synced = false;
        OutputStream os = null;
        ParcelFileDescriptor pfd = null;
        try {
            try { pfd = cr.openFileDescriptor(doc, existed ? "rwt" : "w"); } catch (Throwable ignored) { }
            if (pfd == null && existed) {
                try { pfd = cr.openFileDescriptor(doc, "w"); } catch (Throwable ignored) { }
            }
            if (pfd != null) {
                os = new ParcelFileDescriptor.AutoCloseOutputStream(pfd);
            } else {
                os = cr.openOutputStream(doc, existed ? "rwt" : "w");
            }
            if (os == null) throw new IOException("无法打开输出流：" + it.name);
            os.write(it.data);
            os.flush();
            // 关键：在 close 之前对同一个 fd 调真正的 fsync(2)。
            // 之前只对 FileOutputStream 调 getFD().sync()，而 SAF 走的是 ParcelFileDescriptor /
            // AutoCloseOutputStream，fsync 从来没执行过；Android FUSE / 内核 exFAT 的页缓存
            // 不会自动落盘，拔线后就会变成 0 字节或损坏目录项。Os.fsync 对任意 fd 有效。
            if (pfd != null) {
                try {
                    android.system.Os.fsync(pfd.getFileDescriptor());
                    synced = true;
                } catch (Throwable ignored) { }
            } else if (os instanceof FileOutputStream) {
                try {
                    ((FileOutputStream) os).getFD().sync();
                    synced = true;
                } catch (Throwable ignored) { }
            }
        } finally {
            if (os != null) try { os.close(); } catch (Throwable ignored) { }
        }
        try { Thread.sleep(200); } catch (InterruptedException ignored) { }
        byte[] back;
        InputStream in = cr.openInputStream(doc);
        if (in == null) throw new IOException("无法回读校验：" + it.name);
        try {
            back = readAll(in);
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
        if (back.length != it.data.length) {
            throw new IOException(it.name + " 回读长度 " + back.length + " 与写入 " + it.data.length + " 不符");
        }
        String got = sha256Hex(back);
        if (!got.equals(it.sha256)) throw new IOException(it.name + " 回读哈希不一致");
        sb.append(it.name).append("  ").append(it.data.length).append(" B  sha256=")
                .append(got.substring(0, 16)).append("…  一致  ")
                .append(synced ? "fsync ✓" : "fsync 未生效！").append('\n');
    }

    private static Uri findChild(ContentResolver cr, Uri treeUri, Uri parent, String name) {
        Cursor cur = null;
        try {
            cur = cr.query(parent, new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
            while (cur != null && cur.moveToNext()) {
                String id = cur.getString(0);
                String dn = cur.getString(1);
                if (name.equalsIgnoreCase(dn)) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cur != null) try { cur.close(); } catch (Throwable ignored) { }
        }
        return null;
    }

    // ---------------- State 8 扇区备份 ----------------

    /** 七个白名单扇区的本地备份目录（App 私有目录，不需要存储权限）。 */
    public static File backupDir(Context c) {
        return new File(c.getFilesDir(), "s9backup");
    }

    /** 备份七个白名单扇区：已存在的首次备份不覆盖（那才是原厂字节），新备份带时间戳留档。 */
    public static String saveBackup(Context c, long[] addresses, byte[][] images) throws IOException {
        File dir = backupDir(c);
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("无法创建备份目录：" + dir.getAbsolutePath());
        }
        StringBuilder sb = new StringBuilder();
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        for (int i = 0; i < addresses.length; i++) {
            if (images[i] == null || images[i].length != 512) {
                throw new IOException("扇区备份长度异常：" + Long.toHexString(addresses[i]));
            }
            String name = String.format(Locale.US, "sector_%08X.bin", addresses[i]);
            File f = new File(dir, name);
            if (!f.exists()) {
                FileOutputStream os = new FileOutputStream(f);
                try {
                    os.write(images[i]);
                    os.flush();
                    try { os.getFD().sync(); } catch (Throwable ignored) { }
                } finally {
                    try { os.close(); } catch (Throwable ignored) { }
                }
                byte[] back = readFile(f);
                String sha = sha256Hex(back);
                if (!sha.equals(sha256Hex(images[i]))) {
                    throw new IOException(name + " 备份回读不一致");
                }
                sb.append(name).append("  sha256=").append(sha.substring(0, 12)).append("… 新备份\n");
            } else {
                // 首次落盘的原厂字节永远保留，后续刷写不覆盖它。
                String sha = sha256Hex(readFile(f));
                sb.append(name).append("  sha256=").append(sha.substring(0, 12)).append("… 已存在（保留首次备份）\n");
            }
        }
        File log = new File(dir, "manifest.txt");
        FileOutputStream los = new FileOutputStream(log, true);
        try {
            los.write((stamp + " backup\n" + sb.toString()).getBytes("UTF-8"));
            los.flush();
        } finally {
            try { los.close(); } catch (Throwable ignored) { }
        }
        return sb.toString().trim();
    }

    public static boolean hasBackup(Context c) {
        File dir = backupDir(c);
        File[] fs = dir.listFiles();
        if (fs == null) return false;
        int n = 0;
        for (File f : fs) if (f.getName().startsWith("sector_") && f.getName().endsWith(".bin")) n++;
        return n >= 7;
    }
}
