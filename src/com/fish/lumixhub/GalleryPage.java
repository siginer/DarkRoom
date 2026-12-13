package com.fish.lumixhub;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

/**
 * 本机相册页外壳：顶栏 + 本机作品网格。
 *
 * <p>顶栏右侧直达「相机文件」；内容区交给 {@link LocalGallery}，
 * 网格按页面实际宽度自适应列数，宽屏不再贴左留大片空白。</p>
 */
public final class GalleryPage {

    private static GalleryPage I;

    private final Activity a;
    private final FrameLayout root;
    private LocalGallery gallery;

    private GalleryPage(Activity act) {
        a = act;
        root = new FrameLayout(act);
        root.setBackgroundColor(M3.BG);
        root.setClickable(true);
        root.setFocusable(true);
    }

    public static void open(Activity act) { open(act, null); }

    /** 从卡片/缩略图展开（Material Motion 的 container transform）。 */
    public static void open(final Activity act, final View origin) {
        if (act == null) return;
        try {
            if (I != null && I.a == act && I.root.getParent() != null) {
                I.root.bringToFront();
                I.gallery.reload();
                return;
            }
            GalleryPage p = new GalleryPage(act);
            p.build();
            I = p;
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            // 旋转：Activity 不再重建，页面就地按新方向重排（网格列数 / 详情大图）
            M3.setRotatable(p.root, new M3.Rotatable() {
                @Override public void onRotated() { p.relayout(); }
            });
            if (origin != null) {
                p.root.post(new Runnable() {
                    @Override public void run() { M3Motion.containerReveal(act, I.root, origin); }
                });
            } else {
                M3.enter(p.root);
            }
            p.gallery.reload();
        } catch (Throwable t) {
            UiDialog.snack(act, "打开相册失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    /** 编辑 / 美化 / HDR 保存成片后，让相册立刻看到新文件。 */
    public static void refreshIfOpen() {
        if (I == null || I.gallery == null) return;
        if (!isOpen()) return;
        I.gallery.reload();
        // 详情页若还开着：当前图还在就原地刷新，被删掉则内部自动关闭
        try { I.gallery.refreshDetail(); } catch (Throwable ignored) { }
        MainActivity.refreshHome();
    }

    public static void closePage() {
        if (I == null) return;
        if (I.gallery != null && I.gallery.hasDetail()) { I.gallery.closeDetail(); return; }
        try { if (I.gallery != null) I.gallery.close(); } catch (Throwable ignored) { }
        M3.clearRotatable(I.root);
        M3.exitAndRemove(I.root);
        I = null;
        MainActivity.refreshHome();
    }

    /**
     * 旋转后就地重排：把新方向交给相册组件（网格列数 + 详情大图的按钮排布）。
     *
     * <p>只重排视图，不重新读盘、不重新拉缩略图，也不碰用户正在做的多选。</p>
     */
    private void relayout() {
        try {
            if (gallery != null) gallery.onRotated();
        } catch (Throwable ignored) { }
    }

    private void build() {
        Ui.Scaffold sc = Ui.scaffold(a, "相册", new Runnable() {
            @Override public void run() { closePage(); }
        });
        sc.bar.addText("相机文件", new View.OnClickListener() {
            @Override public void onClick(View v) { CameraFilesPage.open(a); }
        });

        gallery = new LocalGallery(a, new LocalGallery.Listener() {
            @Override public void onOpenCamera() { CameraFilesPage.open(a); }
        });
        sc.add(gallery.view());

        root.addView(sc.root, new FrameLayout.LayoutParams(-1, -1));
    }
}
