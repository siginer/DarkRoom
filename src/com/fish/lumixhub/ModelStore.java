package com.fish.lumixhub;

import android.content.Context;
import android.util.Log;

import com.fish.lumixhdr.RunLog;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * AI 模型按需下载仓库：下载 / 落盘 / SHA-256 校验 / 按路径创建 ORT 会话。
 *
 * <p>模型<b>不进 APK、不进 assets</b>，运行时下载到
 * {@code ctx.getExternalFilesDir("models")}（与 RunLog 同口径，便于 adb pull 排查）。</p>
 *
 * <p>调用方约定：{@link #has} 为 false 或 {@link #createSession} 抛异常时，
 * 一律回落旧算法，并在 run-log 里留下原因（事件名固定 {@code model_store}）。</p>
 *
 * <p>清单（manifest）里的候选 URL / 字节数 / SHA-256 必须来自实测；未回填的条目
 * {@link Entry#isFilled()} 为 false，此时 {@link #has} 恒为 false、
 * {@link #download} 直接拒绝，绝不猜 URL 或哈希。</p>
 *
 * <p>一个条目可以有多个候选地址（官方 + 镜像），按顺序尝试；
 * 无论从哪个地址下到，落地后都强制校验字节数 + SHA-256，所以换镜像不影响完整性。</p>
 */
public final class ModelStore {

    private static final String TAG = "LumixModelStore";
    /** run-log 事件名（沿用 RunLog.appendEvent 的既有风格） */
    private static final String EVENT = "model_store";
    /** 外部私有目录下的子目录名 */
    private static final String DIR_NAME = "models";
    /** 下载中的临时文件后缀；校验通过后才原子改名成正式文件 */
    private static final String PART_SUFFIX = ".part";

    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;
    private static final int BUFFER = 1 << 16;
    /** 进度回调节流：每累计 1 MB 回调一次，避免把主线程刷爆 */
    private static final long PROGRESS_STEP = 1L << 20;

    /** 文件名白名单：只允许字母数字与 . _ -，杜绝路径穿越 */
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9._-]+");

    // ------------------------------------------------------------------
    // 清单常量。数值必须来自实测（本地复算 / 复测），绝不凭印象编造 URL 或哈希。
    // ------------------------------------------------------------------

    /** MI-GAN pipeline 版 ONNX（阶段 0 实测回填）：官方地址 */
    private static final String MIGAN_URL_OFFICIAL =
            "https://huggingface.co/andraniksargsyan/migan/resolve/main/migan_pipeline_v2.onnx";
    /** MI-GAN pipeline 版 ONNX：镜像地址（官方不可达时自动改用，下载后同样强制校验） */
    private static final String MIGAN_URL_MIRROR =
            "https://hf-mirror.com/andraniksargsyan/migan/resolve/main/migan_pipeline_v2.onnx";
    /** MI-GAN pipeline 版 ONNX：实测字节数 */
    private static final long MIGAN_BYTES = 28079181L;
    /** MI-GAN pipeline 版 ONNX：实测 SHA-256（小写十六进制） */
    private static final String MIGAN_SHA256 =
            "6f1f3530a1a2324b19752018ce756088b07973cda8d7d890034ace5c8a48c40b";

    // ---- 占位常量：给未来新增模型用 ----
    // 新模型先按占位条目入清单（见 MANIFEST 里的模板注释），此时 isFilled() 为 false，
    // has() 恒为 false、download() 直接拒绝；实测回填后再改掉。
    private static final String TBD_URL = "";
    private static final long TBD_BYTES = -1L;
    private static final String TBD_SHA256 = "";

    /** 清单条目：模型名（同时就是落盘文件名）→ 候选 URL / 字节数 / SHA-256 / 许可。 */
    public static final class Entry {
        public final String name;
        /** 首选下载地址（等于 urls[0]），给只认单个 URL 的调用方用 */
        public final String url;
        /** 候选下载地址，按顺序尝试：某个连不上 / 非 2xx / 校验不过就换下一个 */
        public final String[] urls;
        public final long bytes;
        public final String sha256;
        public final String license;
        public final String source;

        Entry(String name, String[] urls, long bytes, String sha256, String license, String source) {
            this.name = name;
            this.urls = urls == null ? new String[0] : urls.clone();
            this.url = this.urls.length > 0 ? this.urls[0] : "";
            this.bytes = bytes;
            this.sha256 = sha256 == null ? "" : sha256;
            this.license = license == null ? "" : license;
            this.source = source == null ? "" : source;
        }

        /** 条目是否已回填真实下载信息（占位条目返回 false）。 */
        public boolean isFilled() {
            return urls.length > 0 && urls[0].startsWith("http") && bytes > 0 && isSha256(sha256);
        }
    }

    /**
     * 下载进度 + 取消回调。用接口定义，便于调用方写匿名内部类：
     * <pre>
     * ModelStore.download(ctx, name, new ModelStore.Listener() {
     *     public void onProgress(long done, long total) { ... }
     *     public boolean isCancelled() { return cancelled; }
     * });
     * </pre>
     * 两个方法都可能在下载线程上被调用，UI 侧记得自己切回主线程。
     */
    public interface Listener {
        /** @param done 已落盘字节数；@param total 清单里的总字节数 */
        void onProgress(long done, long total);
        /** 返回 true 表示请求取消；下载会停在当前块并保留 .part 以便续传 */
        boolean isCancelled();
    }

    private static final Entry[] MANIFEST = {
            // 阶段 0 实测回填：官方地址不可达时自动换镜像，两条地址下载后都强制校验
            new Entry("migan_pipeline_v2.onnx",
                    new String[]{MIGAN_URL_OFFICIAL, MIGAN_URL_MIRROR},
                    MIGAN_BYTES, MIGAN_SHA256,
                    "MIT（© 2024 Picsart AI Research (PAIR)）",
                    "andraniksargsyan/migan（作者仓库，pipeline 版 ONNX）"),
            // 新增模型模板（实测回填前不要取消注释）：
            // new Entry("xxx.onnx", new String[]{TBD_URL}, TBD_BYTES, TBD_SHA256, "许可", "来源仓库"),
    };

    private ModelStore() { }

    // ------------------------------------------------------------------
    // 清单查询
    // ------------------------------------------------------------------

    /** 查清单条目；没有这个模型返回 null。 */
    public static Entry entry(String name) {
        if (name == null) return null;
        for (int i = 0; i < MANIFEST.length; i++) {
            if (MANIFEST[i].name.equals(name)) return MANIFEST[i];
        }
        return null;
    }

    /** 全部清单条目（UI 展示用）。 */
    public static List<Entry> all() {
        List<Entry> out = new ArrayList<Entry>();
        for (int i = 0; i < MANIFEST.length; i++) out.add(MANIFEST[i]);
        return out;
    }

    // ------------------------------------------------------------------
    // 落盘位置
    // ------------------------------------------------------------------

    /**
     * 模型目录：{@code ctx.getExternalFilesDir("models")}；
     * 外部存储不可用时退回内部 filesDir/models，保证不崩。
     */
    public static File dir(Context ctx) {
        if (ctx == null) throw new IllegalArgumentException("上下文为空");
        File d = null;
        try {
            d = ctx.getExternalFilesDir(DIR_NAME);
        } catch (Throwable ignored) {
        }
        if (d == null) {
            try {
                d = new File(ctx.getFilesDir(), DIR_NAME);
            } catch (Throwable ignored) {
            }
        }
        if (d == null) throw new IllegalStateException("模型目录不可用");
        if (!d.isDirectory() && !d.mkdirs() && !d.isDirectory()) {
            throw new IllegalStateException("模型目录创建失败：" + d.getAbsolutePath());
        }
        return d;
    }

    /**
     * 某个模型的落盘文件（不保证存在）。
     * 文件名走白名单 + 规范化后必须仍在模型目录内，防路径穿越。
     */
    public static File fileFor(Context ctx, String name) {
        checkName(name);
        File d = dir(ctx);
        File f = new File(d, name);
        try {
            String base = d.getCanonicalPath();
            String p = f.getCanonicalPath();
            if (!p.startsWith(base + File.separator)) {
                throw new IllegalArgumentException("非法的模型文件名：" + name);
            }
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("非法的模型文件名：" + name);
        }
        return f;
    }

    /**
     * 模型是否已就绪：清单条目已回填 + 文件存在 + 字节数与清单一致。
     * 未回填的占位条目恒为 false。（完整 SHA-256 校验见 {@link #verify}。）
     */
    public static boolean has(Context ctx, String name) {
        try {
            Entry e = entry(name);
            if (e == null || !e.isFilled()) return false;
            File f = fileFor(ctx, name);
            return f.isFile() && f.length() == e.bytes;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 校验
    // ------------------------------------------------------------------

    /** 文件的 SHA-256（小写十六进制）。回填清单时也用它取值。 */
    public static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        FileInputStream fis = new FileInputStream(f);
        try {
            byte[] buf = new byte[BUFFER];
            int r;
            while ((r = fis.read(buf)) > 0) md.update(buf, 0, r);
        } finally {
            try { fis.close(); } catch (Throwable ignored) { }
        }
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (int i = 0; i < d.length; i++) {
            sb.append(String.format(Locale.US, "%02x", Integer.valueOf(d[i] & 0xff)));
        }
        return sb.toString();
    }

    /**
     * 对已落盘的模型做完整校验（字节数 + SHA-256）。
     * 校验不过会删掉坏文件并抛中文异常，调用方据此回落旧算法。
     */
    public static void verify(Context ctx, String name) throws Exception {
        Entry e = requireFilled(name);
        File f = fileFor(ctx, name);
        if (!f.isFile()) {
            throw new Exception("模型文件缺失：" + f.getAbsolutePath() + "（请先下载）");
        }
        verifyFile(f, e);
    }

    // ------------------------------------------------------------------
    // 下载
    // ------------------------------------------------------------------

    /**
     * 下载指定模型并校验后原子改名，返回正式文件。
     *
     * <p>多候选地址：按 {@link Entry#urls} 顺序尝试，某个地址连接失败 / 非 2xx /
     * 下载后校验不过，就换下一个；全部失败才抛中文异常。用户取消不会换地址。</p>
     *
     * <p>断点续传：临时文件 {@code <name>.part} 保留，续传时发 {@code Range}；
     * 服务器不支持（返回 200）就从头重写。下载完先校验字节数与 SHA-256，
     * 通过后才 rename 成正式文件；校验失败会删掉坏文件。</p>
     *
     * <p>清单未回填时直接拒绝下载（不猜 URL / 哈希）。</p>
     */
    public static File download(Context ctx, String name, Listener l) throws Exception {
        Entry e = entry(name);
        if (e == null) {
            throw new Exception("清单里没有这个模型：" + name);
        }
        if (!e.isFilled()) {
            String msg = "模型 " + name + " 的下载地址 / 字节数 / SHA-256 尚未回填（待实测），已拒绝下载";
            event(ctx, name, "reject", msg);
            throw new Exception(msg);
        }

        File target = fileFor(ctx, name);
        if (has(ctx, name)) {
            try {
                verifyFile(target, e);
                event(ctx, name, "skip", "已存在且校验通过，跳过下载");
                return target;
            } catch (Throwable t) {
                deleteQuietly(target);   // 同名但内容不对：删掉重下
            }
        }

        File part = new File(dir(ctx), name + PART_SUFFIX);
        long t0 = System.currentTimeMillis();
        String[] urls = e.urls;
        String lastErr = "";
        for (int i = 0; i < urls.length; i++) {
            String err;
            try {
                err = fetch(urls[i], part, e, l);
            } catch (CancelledException ce) {
                event(ctx, name, "cancel", "下载已取消（临时文件保留，可续传）");
                throw new Exception("下载已取消（临时文件保留，可续传）");
            }
            if (err == null) {
                try {
                    verifyFile(part, e);   // 校验不过会删掉 .part
                } catch (Exception ve) {
                    err = ve.getMessage();
                }
            }
            if (err == null) {
                // 先校验，再原子改名
                if (target.exists() && !target.delete()) {
                    throw new Exception("旧模型文件删除失败：" + target.getAbsolutePath());
                }
                if (!part.renameTo(target)) {
                    throw new Exception("模型文件改名失败：" + part.getAbsolutePath());
                }
                event(ctx, name, "ok", "下载完成并校验通过（" + urls[i] + "），" + e.bytes
                        + " 字节，耗时 " + (System.currentTimeMillis() - t0) + "ms");
                return target;
            }
            lastErr = err;
            event(ctx, name, "url_fail", "第 " + (i + 1) + "/" + urls.length + " 个地址失败："
                    + urls[i] + " → " + err);
        }
        String msg = "下载失败（已尝试 " + urls.length + " 个地址）：" + lastErr;
        event(ctx, name, "error", msg);
        throw new Exception(msg);
    }

    /** 用户取消：不换地址，保留 .part 以便续传。 */
    private static final class CancelledException extends Exception {
        private static final long serialVersionUID = 1L;
    }

    /**
     * 用一个候选地址把模型下到 {@code .part}（支持 Range 续传）。
     *
     * @return null = 成功；非 null = 这个地址失败的中文原因（调用方换下一个地址）
     */
    private static String fetch(String url, File part, Entry e, Listener l) throws CancelledException {
        long have = part.isFile() ? part.length() : 0L;
        if (have > e.bytes) {
            deleteQuietly(part);
            have = 0L;
        }
        HttpURLConnection c = null;
        InputStream in = null;
        FileOutputStream fos = null;
        long done = have;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            c.setRequestProperty("User-Agent", "DarkRoom-ModelStore/1.0");
            if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");

            int code = c.getResponseCode();
            boolean append;
            if (code == 206 && have > 0) {
                append = true;    // 服务器接受了 Range：接着写
            } else if (code == 200) {
                append = false;   // 不支持续传：从头覆盖
                done = 0L;
            } else if (code == 416) {
                deleteQuietly(part);
                return "断点续传被服务器拒绝（HTTP 416），已清理临时文件";
            } else {
                return "HTTP " + code;
            }

            in = c.getInputStream();
            fos = new FileOutputStream(part, append);
            byte[] buf = new byte[BUFFER];
            long lastReport = done;
            int r;
            while ((r = in.read(buf)) > 0) {
                if (l != null && l.isCancelled()) throw new CancelledException();
                fos.write(buf, 0, r);
                done += r;
                if (done - lastReport >= PROGRESS_STEP) {
                    lastReport = done;
                    if (l != null) l.onProgress(done, e.bytes);
                }
            }
            fos.flush();
            if (l != null) l.onProgress(done, e.bytes);
            return null;
        } catch (CancelledException ce) {
            throw ce;
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + ": " + t.getMessage();
        } finally {
            if (fos != null) try { fos.close(); } catch (Throwable ignored) { }
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
            if (c != null) c.disconnect();
        }
    }

    // ------------------------------------------------------------------
    // 会话
    // ------------------------------------------------------------------

    /**
     * 按落盘路径创建 ORT 会话（反射调 {@code OrtEnvironment.createSession(String, SessionOptions)}）。
     *
     * <p>模型缺失 / 清单未回填 / 校验不过时抛中文异常，由调用方回落旧算法。
     * 返回的 OrtSession 归调用方所有，用完自己 close。</p>
     */
    public static Object createSession(Context ctx, String name) throws Exception {
        Entry e = entry(name);
        if (e == null) {
            throw new Exception("清单里没有这个模型：" + name);
        }
        if (!e.isFilled()) {
            String msg = "模型 " + name + " 的下载地址 / 字节数 / SHA-256 尚未回填（待实测），无法加载";
            event(ctx, name, "reject", msg);
            throw new Exception(msg);
        }
        File f = fileFor(ctx, name);
        if (!f.isFile()) {
            String msg = "模型文件缺失：" + f.getAbsolutePath() + "（请先下载）";
            event(ctx, name, "missing", msg);
            throw new Exception(msg);
        }
        try {
            verifyFile(f, e);
        } catch (Exception ex) {
            event(ctx, name, "verify_fail", ex.getMessage());
            throw ex;
        }

        long t0 = System.currentTimeMillis();
        try {
            Class<?> cEnv = Class.forName("ai.onnxruntime.OrtEnvironment");
            Class<?> cOpts = Class.forName("ai.onnxruntime.OrtSession$SessionOptions");
            Object env = cEnv.getMethod("getEnvironment").invoke(null);
            Object opts = cOpts.getConstructor().newInstance();
            try {
                cOpts.getMethod("setIntraOpNumThreads", int.class).invoke(opts, Integer.valueOf(2));
            } catch (Throwable ignored) { }
            try {
                Class<?> cLevel = Class.forName("ai.onnxruntime.OrtLoggingLevel");
                Object lvl = null;
                Object[] consts = cLevel.getEnumConstants();
                for (int i = 0; consts != null && i < consts.length; i++) {
                    if ("ORT_LOGGING_LEVEL_ERROR".equals(String.valueOf(consts[i]))) { lvl = consts[i]; break; }
                }
                if (lvl != null) cOpts.getMethod("setSessionLogLevel", cLevel).invoke(opts, lvl);
            } catch (Throwable ignored) { }

            Object session = cEnv.getMethod("createSession", String.class, cOpts)
                    .invoke(env, f.getAbsolutePath(), opts);
            event(ctx, name, "session_ok", "会话创建成功，耗时 " + (System.currentTimeMillis() - t0) + "ms");
            return session;
        } catch (Throwable t) {
            Throwable cause = t;
            if (t instanceof InvocationTargetException && t.getCause() != null) cause = t.getCause();
            String msg = "创建模型会话失败（" + name + "）：" + cause.getClass().getSimpleName()
                    + ": " + cause.getMessage();
            event(ctx, name, "session_fail", msg);
            throw new Exception(msg, cause);
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private static Entry requireFilled(String name) throws Exception {
        Entry e = entry(name);
        if (e == null) throw new Exception("清单里没有这个模型：" + name);
        if (!e.isFilled()) {
            throw new Exception("模型 " + name + " 的下载地址 / 字节数 / SHA-256 尚未回填（待实测）");
        }
        return e;
    }

    /** 字节数 + SHA-256 校验；不过就删掉坏文件并抛中文异常。 */
    private static void verifyFile(File f, Entry e) throws Exception {
        long len = f.length();
        if (len != e.bytes) {
            deleteQuietly(f);
            throw new Exception("模型 " + e.name + " 大小不符：期望 " + e.bytes + " 字节，实际 "
                    + len + " 字节（坏文件已删除）");
        }
        String got = sha256(f);
        if (!got.equalsIgnoreCase(e.sha256)) {
            deleteQuietly(f);
            throw new Exception("模型 " + e.name + " SHA-256 校验失败：期望 " + e.sha256
                    + "，实际 " + got + "（坏文件已删除）");
        }
    }

    private static void checkName(String name) {
        if (name == null || name.isEmpty() || name.length() > 64) {
            throw new IllegalArgumentException("非法的模型文件名：" + name);
        }
        if (!SAFE_NAME.matcher(name).matches()
                || ".".equals(name) || "..".equals(name)) {
            throw new IllegalArgumentException("非法的模型文件名：" + name);
        }
    }

    private static boolean isSha256(String s) {
        if (s == null || s.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char ch = s.charAt(i);
            boolean hex = (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    private static void deleteQuietly(File f) {
        try {
            if (f != null && f.exists()) f.delete();
        } catch (Throwable ignored) { }
    }

    /** 记一条 run-log 事件（写不进去不能影响主流程）。 */
    private static void event(Context ctx, String name, String result, String note) {
        try {
            JSONObject o = new JSONObject();
            o.put("model", name);
            o.put("result", result);
            if (note != null) o.put("note", note);
            RunLog.appendEvent(ctx, EVENT, o);
        } catch (Throwable ignored) {
        }
        try {
            Log.d(TAG, name + " " + result + " " + (note == null ? "" : note));
        } catch (Throwable ignored) { }
    }
}
