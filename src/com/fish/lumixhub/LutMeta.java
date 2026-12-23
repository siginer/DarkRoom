package com.fish.lumixhub;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.LinearLayout;

/**
 * 本机 LUT 的类型 / 色彩空间标注。
 *
 * <p>LUT 文件本身不携带这些信息；导入前让用户选一次，存在 SharedPreferences 里，
 * 供 LUT 中心、本机 LUT 选择器和实时取景列表显示。像素套用仍按 LUT 原值直接计算，
 * 不因标注做色彩空间转换。</p>
 */
public final class LutMeta {

    public static final int TYPE_LOOK = 0;
    public static final int TYPE_CONVERT = 1;

    public static final String SPACE_709 = "Rec.709";
    public static final String SPACE_VLOG = "V-Log";
    public static final String SPACE_HLG = "HLG";
    public static final String SPACE_LOGC = "ARRI LogC3";

    private static final String[] SPACES = {SPACE_709, SPACE_VLOG, SPACE_HLG, SPACE_LOGC};

    private static final String PREF = "lut_meta";

    public static final class Meta {
        public final int type;
        public final String space;

        public Meta(int type, String space) {
            this.type = type;
            this.space = (space == null || space.isEmpty()) ? SPACE_709 : space;
        }
    }

    public interface OnPicked {
        void onPicked(int type, String space);
    }

    private LutMeta() { }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 未标注返回 null（老版本导入的 LUT、官方下载或从机身拉回的 LUT）。 */
    public static Meta get(Context c, String fileName) {
        if (c == null || fileName == null || fileName.isEmpty()) return null;
        SharedPreferences p = sp(c);
        if (!p.contains("t_" + fileName)) return null;
        int t = p.getInt("t_" + fileName, TYPE_LOOK);
        String s = p.getString("s_" + fileName, SPACE_709);
        return new Meta(t, s);
    }

    public static void put(Context c, String fileName, int type, String space) {
        if (c == null || fileName == null || fileName.isEmpty()) return;
        sp(c).edit()
                .putInt("t_" + fileName, type)
                .putString("s_" + fileName, space == null ? SPACE_709 : space)
                .apply();
    }

    public static void remove(Context c, String fileName) {
        if (c == null || fileName == null || fileName.isEmpty()) return;
        sp(c).edit().remove("t_" + fileName).remove("s_" + fileName).apply();
    }

    /** 单行标注：「风格 · Rec.709」或「还原 · V-Log → Rec.709」。 */
    public static String label(Meta m) {
        if (m == null) return "";
        if (m.type == TYPE_CONVERT) return "还原 · " + m.space + " → Rec.709";
        return "风格 · " + m.space;
    }

    /** 卡片用短标注：还原 V-Log→709 / 风格 Rec.709。 */
    public static String shortLabel(Meta m) {
        if (m == null) return "";
        if (m.type == TYPE_CONVERT) return "还原 " + m.space + "→709";
        return "风格 " + m.space;
    }

    public static String brief(Context c, String fileName) {
        Meta m = get(c, fileName);
        return m == null ? "" : shortLabel(m);
    }

    public static String describe(Context c, String fileName) {
        Meta m = get(c, fileName);
        return m == null ? "未标注（按风格直接套用）" : label(m);
    }

    /** 导入前选择：类型 + 色彩空间。点「选择文件」才回调；取消不回调。 */
    public static void pick(final Activity a, final OnPicked cb) {
        if (a == null || cb == null) return;
        final int[] type = {TYPE_LOOK};
        final String[] space = {SPACE_709};

        LinearLayout col = Ui.vbox(a);

        col.addView(Ui.caption(a, "类型"), new LinearLayout.LayoutParams(-1, -2));
        final Ui.Chip cLook = Ui.chip(a, "风格", true);
        final Ui.Chip cConv = Ui.chip(a, "还原（Log→709）", false);
        LinearLayout typeRow = Ui.hbox(a);
        typeRow.addView(cLook, Ui.lpMargin(a, -2, Ui.dp(a, Ui.TOUCH), 0, 0, Ui.S2, 0));
        typeRow.addView(cConv, new LinearLayout.LayoutParams(-2, Ui.dp(a, Ui.TOUCH)));
        col.addView(typeRow, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));

        col.addView(Ui.caption(a, "色彩空间（LUT 输入空间）"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        final Ui.Chip[] spaceChips = new Ui.Chip[SPACES.length];
        for (int i = 0; i < SPACES.length; i++) {
            final String sp = SPACES[i];
            final Ui.Chip chip = Ui.chip(a, sp, SPACE_709.equals(sp));
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    space[0] = sp;
                    for (int j = 0; j < spaceChips.length; j++) {
                        spaceChips[j].setOn(spaceChips[j] == chip);
                    }
                }
            });
            spaceChips[i] = chip;
        }
        col.addView(Ui.chipScroll(a, (View[]) spaceChips),
                Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));

        final Runnable sync = new Runnable() {
            @Override public void run() {
                cLook.setOn(type[0] == TYPE_LOOK);
                cConv.setOn(type[0] == TYPE_CONVERT);
                for (int j = 0; j < spaceChips.length; j++) {
                    spaceChips[j].setOn(SPACES[j].equals(space[0]));
                }
            }
        };
        cLook.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                type[0] = TYPE_LOOK;
                if (!SPACE_709.equals(space[0])) space[0] = SPACE_709;
                sync.run();
            }
        });
        cConv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                type[0] = TYPE_CONVERT;
                if (SPACE_709.equals(space[0])) space[0] = SPACE_VLOG;
                sync.run();
            }
        });

        col.addView(Ui.caption(a, "风格 LUT 直接套用；还原 LUT 用于 Log 素材转 Rec.709。"),
                Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));

        UiDialog.custom(a, "导入 LUT", col, "选择文件", new Runnable() {
            @Override public void run() { cb.onPicked(type[0], space[0]); }
        }, "取消", null);
    }
}
