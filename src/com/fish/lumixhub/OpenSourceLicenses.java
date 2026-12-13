package com.fish.lumixhub;

import android.app.Activity;
import android.content.res.AssetManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * 开源许可：把随 App 分发的第三方组件与模型的许可证原文展示给用户。
 *
 * <p>为什么必须有这一页：APK 里直接带了 `zxing-core.jar`（Apache-2.0）与
 * ONNX Runtime（MIT）。Apache-2.0 第 4 条要求「随附许可证副本」，MIT 要求
 * 「保留版权与许可声明」—— 只把文本放在 GitHub 仓库里不够，随 APK 分发时
 * 用户也要能看到，所以原文内置在 `assets/licenses/` 里（build.ps1 会整目录打包）。</p>
 *
 * <p>取不到文件时显示占位说明，不静默留白 —— 许可证缺失是要让人看见的事。</p>
 */
public final class OpenSourceLicenses {

    private OpenSourceLicenses() { }

    private static final String[] TITLES = {
            "ONNX Runtime（MIT）",
            "ZXing Core（Apache-2.0）",
            "AI 模型许可",
            "本应用许可（MIT）",
    };

    private static final String[] ASSETS = {
            "licenses/ONNX_RUNTIME_LICENSE.txt",
            "licenses/APACHE-2.0.txt",
            "licenses/MODELS.txt",
            "licenses/APP_LICENSE.txt",
    };

    /** 读 assets 里的许可证原文；读不到就返回空串。 */
    private static String readAsset(Activity a, String path) {
        try {
            AssetManager am = a.getAssets();
            InputStream in = am.open(path);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return bo.toString("UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    /** 在设置页「关于」里打开这一页。 */
    public static void show(Activity a) {
        if (a == null) return;
        ScrollView sc = new ScrollView(a);
        LinearLayout col = Ui.vbox(a);
        for (int i = 0; i < TITLES.length; i++) {
            col.addView(Ui.text(a, TITLES[i], 15, M3.ON_SURFACE, true),
                    Ui.lpMargin(a, -1, -2, 0, i == 0 ? 0 : Ui.S4, 0, 0));
            String t = readAsset(a, ASSETS[i]);
            if (t.length() == 0) t = "（未找到许可证文件：" + ASSETS[i] + "）";
            TextView tv = Ui.text(a, t, 11.5f, M3.ON_SURFACE_VARIANT, false);
            // 允许长按选中复制（系统剪贴板 API 不可用，这里走原生文本选择）
            tv.setTextIsSelectable(true);
            col.addView(tv, Ui.lpMargin(a, -1, -2, 0, Ui.S1, 0, 0));
        }
        sc.addView(col, new ScrollView.LayoutParams(-1, -2));
        UiDialog.custom(a, "开源许可", sc, "关闭", null, null, null);
    }
}
