package com.fish.lumixhdr;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 「哪些组已经合成过」的持久化记录 + v0.3 调参项。
 *
 * 为什么必须有：
 *   Lab 连着相机开自动传输时，只要触发一次检测，就会把目录里所有 AEB 组扫一遍。
 *   如果没记账，以前拍过的每一组都会重新合成一次 —— 用户明确提过这个担心。
 *
 * 三重保险：
 *   ① 输出文件存在 → 直接当成已完成（最常见的情况）
 *   ② 指纹记录在 SharedPreferences（就算用户把输出删了也不会重做）
 *   ③ 调用方可以只处理比「上次水位」更新的文件
 *
 * v0.3/v4 新增：
 *   · getSCurve()/getUnsharp() —— S 曲线 / USM 强度可调，默认值与融合内核实际生效的值一致
 *     （HdrMertens.DEFAULT_SCURVE / DEFAULT_SHARPEN）；以前这两个默认值跟内核对不上，
 *     滑块拖了也不生效，现在内核直接读这里的值。
 *   · getForceRedo()           —— 忽略"已处理"，用于同素材换参数重算对比
 *   · getDeleteOriginals()     —— 开关归开关，真正删什么由 SafeDelete 的登记表门禁决定
 *
 * 注意：这些 SharedPreferences 落在宿主进程（com.panasonic.jp.lumixlab）名下，
 *       和注入版老代码用的 "hdr_state" 是同一位置，老记录可以直接沿用。
 */
public final class HdrState {

    private static final String PREF = "hdr_state";
    private static final String KEY_DONE = "done_keys";
    /** v0.5.35：清除已合成标记的时间点；早于它的成片不再被当成「已合成」。 */
    private static final String KEY_CLEAR_AT = "clear_at";

    private final SharedPreferences sp;

    public HdrState(Context c) {
        sp = c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public int getQuality() { return Math.max(0,Math.min(2,sp.getInt("studio_quality",0))); }
    public void setQuality(int value) { sp.edit().putInt("studio_quality",value).apply(); }
    public int getGhost() { return Math.max(0,Math.min(3,sp.getInt("studio_ghost",2))); }
    public void setGhost(int value) { sp.edit().putInt("studio_ghost",value).apply(); }
    public void setRotation(boolean value) { sp.edit().putBoolean("studio_rotation",value).apply(); }
    public boolean getRotation() { return sp.getBoolean("studio_rotation",false); }
    public void setReference(List<Rw2Exif> g,int index) {
        sp.edit().putInt("ref_"+fingerprint(g),index).apply();
    }
    public int reference(List<Rw2Exif> g) {
        int i=sp.getInt("ref_"+fingerprint(g),-1);
        if (i>=0 && i<g.size()) return i;
        int best=0; for(int k=1;k<g.size();k++) if(Math.abs(g.get(k).ev)<Math.abs(g.get(best).ev)) best=k;
        return best;
    }
    public FullResMerger.Options options(boolean preview,boolean motion) {
        FullResMerger.Options o=new FullResMerger.Options();
        o.quality=getQuality();o.ghost=getGhost();o.rotation=getRotation();o.preview=preview;o.showMotion=motion;
        return o;
    }

    public static String fingerprint(List<Rw2Exif> group) {
        StringBuilder sb = new StringBuilder();
        for (Rw2Exif e : group) {
            sb.append(e.name).append(':').append(e.fileSize).append(':')
              .append(e.dateTime).append(':').append(e.sequence).append(';');
        }
        return Integer.toHexString(sb.toString().hashCode());
    }

    private List<String> load() {
        String raw = sp.getString(KEY_DONE, "");
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String s : raw.split(",")) {
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    public boolean isDone(String key) {
        return load().contains(key);
    }

    public void markDone(String key) {
        List<String> list = load();
        if (list.contains(key)) return;
        list.add(key);
        // 只保留最近 300 条，别无限涨
        int from = Math.max(0, list.size() - 300);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < list.size(); i++) {
            if (sb.length() > 0) sb.append(',');
            sb.append(list.get(i));
        }
        android.content.SharedPreferences.Editor edit = sp.edit().putString(KEY_DONE, sb.toString());
        for (int i = 0; i < from; i++) edit.remove("output_" + list.get(i));
        edit.apply();
    }

    /** 已验证的组输出按组、按目录索引，避免同名跨卡串图。 */
    public void rememberOutput(String key, File file) {
        if (file == null || !file.isFile()) return;
        sp.edit().putString("output_" + key, file.getAbsolutePath()).apply();
    }

    public File outputFor(List<Rw2Exif> group) {
        if (group == null || group.isEmpty()) return null;
        String path = sp.getString("output_" + fingerprint(group), "");
        if (path == null || path.isEmpty()) return null;
        File output = new File(path), parent = new File(group.get(0).path).getParentFile();
        if (parent == null || !parent.equals(output.getParentFile()) || isOutputIgnored(output)) return null;
        return output.isFile() && output.length() > 0 ? output : null;
    }

    public void clear() {
        // 记录清除时间：旧成片继续留在相册里，但 HDR 页不再拿它当「已合成」。
        android.content.SharedPreferences.Editor edit = sp.edit().remove(KEY_DONE);
        for (String key : sp.getAll().keySet()) if (key.startsWith("output_")) edit.remove(key);
        edit.putLong(KEY_CLEAR_AT, System.currentTimeMillis()).apply();
    }

    /**
     * 这个成片是否是在「清除已合成标记」之前生成的。
     * 是的话，即使文件还在，也应该视为未合成，允许重新出片。
     */
    public boolean isOutputIgnored(File f) {
        if (f == null || !f.isFile()) return false;
        long t = sp.getLong(KEY_CLEAR_AT, 0L);
        return t > 0L && f.lastModified() <= t;
    }

    /** v0.5.32：设置页显示「已合成 N 组」用。 */
    public int doneCount() {
        return load().size();
    }

    // -------- 水位：只处理比它新的 --------

    public long getWatermark() {
        return sp.getLong("watermark", 0L);
    }

    public void setWatermark(long v) {
        sp.edit().putLong("watermark", v).apply();
    }

    // -------- 设置项：合成源 --------

    /** 0 = 自动，1 = 仅 JPEG(内嵌预览)，2 = 仅 RAW */
    public int getSourceMode() {
        return sp.getInt("source_mode", 0);
    }

    public void setSourceMode(int m) {
        sp.edit().putInt("source_mode", m).apply();
    }

    // -------- 设置项：v0.3 参数（默认值先留 0.16 / 0.45） --------

    /**
     * S 曲线强度，默认取内核实际生效的值（HdrMertens.DEFAULT_SCURVE = 0.17）。
     *
     * 以前这里默认 0.30，而融合内核一直用的是 0.17 —— 页面上写着「S 曲线 30%」，
     * 实际合成出来是 17%，滑块拖了也不生效（死参数）。现在内核读的就是这个值，
     * 滑块是真参数，默认成片跟以前一致。
     */
    public double getSCurve() {
        return sp.getFloat("s_curve", HdrMertens.DEFAULT_SCURVE);
    }

    public void setSCurve(double v) {
        if (v < 0) v = 0;
        if (v > 0.9) v = 0.9;
        sp.edit().putFloat("s_curve", (float) v).apply();
    }

    /**
     * USM 强度，默认取内核实际生效的值（HdrMertens.DEFAULT_SHARPEN = 0.80）。
     * 同 getSCurve()：以前页面写 60%、内核用 80%，滑块是死的，现在接通了。
     */
    public double getUnsharp() {
        return sp.getFloat("unsharp", HdrMertens.DEFAULT_SHARPEN);
    }

    public void setUnsharp(double v) {
        if (v < 0) v = 0;
        if (v > 3.0) v = 3.0;
        sp.edit().putFloat("unsharp", (float) v).apply();
    }


    // -------- 设置项：v0.5 定稿参数（lab/final_spec.md §2） --------

    /** 最低频锚定 0EV 的比例，默认 0.25（0 = 旧行为，画面偏亮 2.4 级） */
    public double getAnchorLow() {
        return sp.getFloat("anchor_low", (float) PyramidFusion.DEFAULT_ANCHOR_LOW);
    }

    public void setAnchorLow(double v) {
        if (v < 0) v = 0;
        if (v > 1) v = 1;
        sp.edit().putFloat("anchor_low", (float) v).apply();
    }

    /** 全分辨率细节回贴强度，默认 0.85（实测 1.0 会过锐） */
    public double getDetailStrength() {
        return sp.getFloat("detail_strength", (float) FullResMerger.DEFAULT_DETAIL_STRENGTH);
    }

    public void setDetailStrength(double v) {
        if (v < 0) v = 0;
        if (v > 2) v = 2;
        sp.edit().putFloat("detail_strength", (float) v).apply();
    }

    /** 强制重算：忽略「已处理」指纹与「输出已存在」，用于同素材换参数出可比对基准 */
    public boolean getForceRedo() {
        return sp.getBoolean("force_redo", false);
    }

    public void setForceRedo(boolean v) {
        sp.edit().putBoolean("force_redo", v).apply();
    }

    // -------- 设置项：v0.6 人像优化（模拟闪光 + 美颜），全部默认关 --------
    //
    // 为什么默认关：HDR 合成是「还原真实动态范围」的工具，人像优化会主动改变
    // 人脸曝光与皮肤质感 —— 属于用户显式选择的风格化，不能默认悄悄生效。
    // 键名带 portrait_ 前缀，老版本装过也不会有这些键，读到的就是默认值 = 关。

    public boolean getFlashOn() {
        return sp.getBoolean("portrait_flash_on", false);
    }

    public void setFlashOn(boolean v) {
        sp.edit().putBoolean("portrait_flash_on", v).apply();
    }

    /** 补光强度 0~100（人脸内亮帧加权幅度） */
    public int getFlashFill() {
        return sp.getInt("portrait_flash_fill", Portrait.DEF_FILL);
    }

    public void setFlashFill(int v) {
        sp.edit().putInt("portrait_flash_fill", clampInt(v, 0, 100)).apply();
    }

    /** 背景压暗 0~100（人脸外暗帧加权幅度） */
    public int getFlashDarken() {
        return sp.getInt("portrait_flash_darken", Portrait.DEF_DARKEN);
    }

    public void setFlashDarken(int v) {
        sp.edit().putInt("portrait_flash_darken", clampInt(v, 0, 100)).apply();
    }

    /** 影响半径 50~150%（人脸椭圆缩放，边界羽化跟着走） */
    public int getFlashRadius() {
        return sp.getInt("portrait_flash_radius", Portrait.DEF_RADIUS);
    }

    public void setFlashRadius(int v) {
        sp.edit().putInt("portrait_flash_radius", clampInt(v, 50, 150)).apply();
    }

    public boolean getBeautyOn() {
        return sp.getBoolean("portrait_beauty_on", false);
    }

    public void setBeautyOn(boolean v) {
        sp.edit().putBoolean("portrait_beauty_on", v).apply();
    }

    /** 美颜预设下标 0..4；-1 = 自定义 */
    public int getBeautyPreset() {
        int v = sp.getInt("portrait_beauty_preset", 0);
        return (v < -1 || v >= Portrait.PRESET_NAMES.length) ? 0 : v;
    }

    public void setBeautyPreset(int v) {
        sp.edit().putInt("portrait_beauty_preset", (v < -1 || v >= Portrait.PRESET_NAMES.length) ? -1 : v).apply();
    }

    /** 美颜总强度 0~100 */
    public int getBeautyTotal() {
        return sp.getInt("portrait_beauty_total", Portrait.DEF_TOTAL);
    }

    public void setBeautyTotal(int v) {
        sp.edit().putInt("portrait_beauty_total", clampInt(v, 0, 100)).apply();
    }

    /** 单项参数 0~100（下标见 Portrait.PARAM_*） */
    public int getBeautyParam(int idx) {
        if (idx < 0 || idx >= Portrait.PARAM_COUNT) return 0;
        int def = Portrait.PRESETS[0][idx];
        return sp.getInt("portrait_beauty_p" + idx, def);
    }

    public void setBeautyParam(int idx, int v) {
        if (idx < 0 || idx >= Portrait.PARAM_COUNT) return;
        sp.edit().putInt("portrait_beauty_p" + idx, clampInt(v, 0, 100)).apply();
    }

    // -------- 设置项：v0.7 瘦脸（默认关；预设 0 自然 / 1 精致 / 2 小脸）--------

    public boolean getSlimOn() {
        return sp.getBoolean("portrait_slim_on", false);
    }

    public void setSlimOn(boolean v) {
        sp.edit().putBoolean("portrait_slim_on", v).apply();
    }

    public int getSlimPreset() {
        int v = sp.getInt("portrait_slim_preset", 1);
        return (v < 0 || v >= Slim.PRESET_COUNT) ? 1 : v;
    }

    public void setSlimPreset(int v) {
        sp.edit().putInt("portrait_slim_preset", (v < 0 || v >= Slim.PRESET_COUNT) ? 1 : v).apply();
    }

    private static int clampInt(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    // -------- native3 首次运行的安全默认值 --------

    /**
     * 是否已经做过 native3 的一次性安全归位。
     *
     * 为什么需要：调试期「合成后删除原片 / 强制重算」这两个开关被打开过，
     * 它们会跨安装保留在 SharedPreferences 里 —— 新版本第一次跑必须把它们归位成默认关，
     * 否则用户一升级就看到「删除原片」是开的（虽然 dry-run，但吓人），
     * 而且强算会让同一组每次重启都重新合成出 -2/-3 文件。
     */
    public boolean getSafeDefaultsApplied() {
        return sp.getBoolean("safe_defaults_v1", false);
    }

    public void setSafeDefaultsApplied(boolean v) {
        sp.edit().putBoolean("safe_defaults_v1", v).apply();
    }

    /**
     * fix2 一次性归位（2026-11-27）。
     *
     * 为什么需要：老开关「合成后删除原片」只是 dry-run 计划；fix2 把它改成了
     * 「合成成功后真正删除手机里的这一组源片（相机机身里的不动）」。
     * 如果用户之前把老开关打开过（跨安装保留），升级后它会变成「真删」，
     * 语义变了必须重新确认 —— 所以新版本第一次跑先把开关归位成默认关。
     */
    public boolean getSafeDefaultsV2Applied() {
        return sp.getBoolean("safe_defaults_v2", false);
    }

    public void setSafeDefaultsV2Applied(boolean v) {
        sp.edit().putBoolean("safe_defaults_v2", v).apply();
    }

    /**
     * T2 配方（lab/report_look.md）是否已一次性写入。
     *
     * 为什么需要：调试期 native2-dbg / 早期 HdrPage 暴露过 s_curve / unsharp 滑杆，
     * 那些值会跨安装保留在 SharedPreferences 里 —— 一旦被改过，新版本读到的就不是
     * T2 定稿参数，成片看起来「改了但不对」。这里用一次性开关把四项归位成 T2：
     *   s_curve=0.30 / unsharp=0.60 / anchor_low=0.25 / detail_strength=0.85
     * 局部 TMO 本身没有开关（配方是产品定稿，不是可调项），常数在 HdrLook。
     */
    public boolean getLookT2Applied() {
        return sp.getBoolean("look_t2_v1", false);
    }

    public void setLookT2Applied(boolean v) {
        sp.edit().putBoolean("look_t2_v1", v).apply();
    }

    // -------- 设置项：自动合成（native3 新增，默认开） --------
    /**
     * 自动合成开关，默认 false（避免一连上就把照片全合成掉；用户可在 HDR 页手动打开）。
     * 关掉之后 HdrBoot 只识别不合成，用户可以在 HdrPage 里手动点「合成」。
     */
    public boolean getAutoMerge() {
        return sp.getBoolean("auto_merge", false);
    }

    public void setAutoMerge(boolean v) {
        sp.edit().putBoolean("auto_merge", v).apply();
    }

    /**
     * v0.5.32：HDR 页的日期筛选口径。
     * true = 按 EXIF 拍摄时间（默认，和「自动合成只处理当天拍的」一致）；
     * false = 按文件下载/落盘时间（旧行为）。
     */
    public boolean getDateByExif() {
        return sp.getBoolean("date_by_exif", true);
    }

    public void setDateByExif(boolean v) {
        sp.edit().putBoolean("date_by_exif", v).apply();
    }

    // -------- 最近一次合成结果（UI 显示用） --------

    // -------- 最近一次成片路径（v0.8：结果卡片的「美化」入口要用） --------

    public String getLastOutPath() {
        return sp.getString("last_out_path", "");
    }

    public String getLastOutName() {
        return sp.getString("last_out_name", "");
    }

    public void setLastOut(String path, String name) {
        sp.edit().putString("last_out_path", path == null ? "" : path)
                .putString("last_out_name", name == null ? "" : name).apply();
    }

    public String getLastResult() {
        return sp.getString("last_result", "");
    }

    public long getLastResultAt() {
        return sp.getLong("last_result_at", 0L);
    }

    public void setLastResult(String s) {
        sp.edit().putString("last_result", s == null ? "" : s).apply();
    }

    public void setLastResultAt(long t) {
        sp.edit().putLong("last_result_at", t).apply();
    }

    // -------- 设置项：删原片 --------

    /**
     * 「合成后删除手机里的原片（相机里的不动）」开关。默认 false。
     *
     * ★ v4 保护：老注入版按 DISPLAY_NAME 盲删删错过用户照片，v4 把那段整体删掉，
     *   「本 App 自己输出」的清理仍然只走 SafeDelete 的登记表门禁（没登记过的一律不删）。
     *
     * ★ fix2 新语义（用户原话）：删除机器/平板上由相机传输过来的那些**源片**，
     *   相机机身里的原片当然不受影响。实现：
     *     · 只在合成**成功之后**、本开关打开时才执行；
     *     · 只删这一组自己的那几个文件（组内 Rw2Exif.path 精确路径），绝不扫目录；
     *     · 路径必须在 Pictures/LUMIXLab、DCIM/LUMIXLab、Download/LUMIXLab 之一；
     *     · 文件名+体积必须与扫描时一致（防同名替换），否则跳过并记录；
     *     · 优先 ContentResolver.delete(uri)（Lab 是这些文件的创建者），
     *       查不到 uri 再退 File.delete，都失败写失败原因。
     *   具体见 SafeDelete.deleteSourceGroup()。
     */
    /** v72：HDR 强度 0~100，默认 50（保持既有观感） */
    public int getHdrStrength() { return sp.getInt("hdr_strength", 50); }
    public void setHdrStrength(int v) {
        if (v < 0) v = 0;
        if (v > 100) v = 100;
        sp.edit().putInt("hdr_strength", v).apply();
    }

    public boolean getDeleteOriginals() {
        return sp.getBoolean("delete_src_v3", false);
    }

    public void setDeleteOriginals(boolean v) {
        sp.edit().putBoolean("delete_src_v3", v).apply();
    }
}
