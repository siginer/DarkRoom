package com.fish.lumixhub;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.fish.NativeRes;
import com.fish.UiKit;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import org.json.JSONObject;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 扫相机屏幕上的 Wi-Fi 二维码，解析出 SSID/密码后回填到图传页并直接连热点。
 *
 * 支持三种载荷：
 *   1. 标准 Wi-Fi QR：WIFI:T:WPA;S:S9-XXXX;P:password;;
 *   2. JSON：{"ssid":"...","password":"..."}
 *   3. 纯文本：SSID: xxx / PASSWORD: yyy（松下部分机型/固件会这么给）
 *
 * 相机预览 + ZXing core 纯 Java 解码；不加 native、不加 AAR 资源。
 *
 * <p>界面：取景区纯黑，取景框按屏幕大小自适应；状态用「状态点 + 一句话」；
 * 没有相机权限时给出明确的授权入口，另有「从相册选二维码」兜底。</p>
 */
public final class QrScanPage {

    private static QrScanPage I;

    private final Activity a;
    private final FrameLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextureView preview;
    /** 预览框：按相机缓冲区的真实宽高比摆放，画面不会被拉变形。 */
    private FrameLayout previewHolder;
    private TextView status;
    private FrameLayout guide;
    /** 取景区（黑画布 + 预览 + 取景框）：旋转后按新尺寸重算取景框。 */
    private FrameLayout stage;
    /** 状态点：和 status 文案一起表达「等待 / 已识别 / 失败」。 */
    private View statusDot;
    /** 权限引导卡片（没有相机权限时显示）。 */
    private LinearLayout permBox;
    private TextView permMsg;

    private CameraManager cm;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private HandlerThread decodeThread;
    private Handler decodeHandler;
    private Size previewSize, qrSize;
    private String cameraId;
    /** 相机传感器朝向（度）；拿不到时为 -1，按「不旋转」处理，保持旧行为。 */
    private int sensorOrientation = -1;
    /** 是否前置摄像头（前置的旋转公式与后置不同）。 */
    private boolean frontFacing;
    /** 上一次实际施加到 TextureView 的旋转角（只用于打日志，避免每次布局刷一行）。 */
    private int appliedRotation = -1;

    private final AtomicBoolean decoding = new AtomicBoolean(false);
    private volatile boolean found;
    private final MultiFormatReader zx = new MultiFormatReader();

    private QrScanPage(Activity act) {
        this.a = act;
        this.root = new FrameLayout(act);
        this.root.setBackgroundColor(M3.BG);
        this.root.setClickable(true);
        this.root.setFocusable(true);
    }

    public static void open(Activity act) {
        if (act == null) return;
        try {
            NativeRes.init(act);
            if (I != null && I.a == act && I.root.getParent() != null) { I.root.bringToFront(); return; }
            QrScanPage p = new QrScanPage(act);
            p.build();
            I = p;
            ((ViewGroup) act.findViewById(android.R.id.content))
                    .addView(p.root, new FrameLayout.LayoutParams(-1, -1));
            // 旋转：取景框按新方向重算（只动取景框尺寸，不碰相机预览 / 相机会话）
            M3.setRotatable(p.root, new M3.Rotatable() {
                @Override public void onRotated() { p.updatePreviewLayout(); }
            });
            p.startIfPermitted();
        } catch (Throwable t) {
            UiDialog.snack(act, "打开扫码页失败：" + t);
        }
    }

    public static boolean isOpen() { return I != null && I.root.getParent() != null; }

    public static void closePage() {
        if (I == null) return;
        I.stopCamera();
        try { M3.clearRotatable(I.root); } catch (Throwable ignored) { }
        try {
            ViewGroup p = (ViewGroup) I.root.getParent();
            if (p != null) p.removeView(I.root);
        } catch (Throwable ignored) { }
        I = null;
    }

    // ---------------- 界面 ----------------

    private void build() {
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);

        Ui.AppBar bar = Ui.appBar(a, "扫码连接相机", new Runnable() {
            @Override public void run() { closePage(); }
        });
        bar.addIcon(M3Icon.INFO, new View.OnClickListener() {
            @Override public void onClick(View v) {
                UiDialog.info(a, "扫码连接 · 说明",
                        "1. 相机：MENU › Wi-Fi › Wi-Fi 功能 › 新连接 › 用智能手机控制（Remote Shooting & View）。\n"
                      + "2. 相机屏幕会显示 SSID、密码与二维码；按 MENU/SET 可放大二维码。\n"
                      + "3. 将二维码置于取景框内，识别成功后应用会自动填入 SSID/密码并连接热点。\n\n"
                      + "G100D / S5 这类没有 Lab 蓝牙服务的机型，用这个方式最快。");
            }
        });
        col.addView(bar.view, new LinearLayout.LayoutParams(-1, -2));

        // 取景区：纯黑画布 + 自适应取景框
        stage = new FrameLayout(a);
        stage.setBackgroundColor(M3.SURFACE_CONTAINER_LOWEST);
        previewHolder = new FrameLayout(a);
        preview = new TextureView(a);
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) { openCamera(); }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                updatePreviewLayout();
            }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) { return true; }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
        previewHolder.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        guide = new FrameLayout(a);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(0x00000000);
        gd.setCornerRadius(Ui.dp(a, Ui.R_L));
        gd.setStroke(Math.max(1, Ui.dp(a, 2)), M3.PRIMARY);
        guide.setBackground(gd);
        previewHolder.addView(guide, new FrameLayout.LayoutParams(
                Ui.dp(a, 260), Ui.dp(a, 260), Gravity.CENTER));

        // 预览框 + 提示：整体在取景区里居中
        // TextureView 没有内在尺寸，父容器必须先有宽高，否则预览面根本不会创建
        int initW = Math.max(Ui.dp(a, 240), Ui.screenWidthPx(a));
        int initH = (int) (initW / previewAspect());
        int maxInitH = (int) (Ui.screenHeightPx(a) * 0.72f);
        if (maxInitH > 0 && initH > maxInitH) {
            initH = maxInitH;
            initW = (int) (initH * previewAspect());
        }
        LinearLayout center = Ui.vbox(a);
        center.setGravity(Gravity.CENTER);
        center.addView(previewHolder, new LinearLayout.LayoutParams(initW, initH));
        TextView tip = Ui.caption(a, "将相机屏幕上的二维码置于取景框内");
        tip.setGravity(Gravity.CENTER);
        center.addView(tip, Ui.lpMargin(a, -1, -2, 0, Ui.S3, 0, 0));
        stage.addView(center, new FrameLayout.LayoutParams(-1, -1));

        // 取景区尺寸变了（旋转 / 宽窄屏切换）：预览框与取景框按新尺寸重算
        stage.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                  int ol, int ot, int or, int ob) {
                updatePreviewLayout();
            }
        });

        col.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1f));

        // 状态：状态点 + 一句话
        statusDot = Ui.dot(a, Ui.TONE_NEUTRAL, 8);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(Ui.dp(a, 8), Ui.dp(a, 8));
        dlp.rightMargin = Ui.dp(a, Ui.S2);
        LinearLayout statusRow = Ui.hbox(a);
        statusRow.addView(statusDot, dlp);
        status = Ui.body(a, "正在打开相机…");
        status.setMaxLines(2);
        status.setEllipsize(TextUtils.TruncateAt.END);
        statusRow.addView(status, new LinearLayout.LayoutParams(0, -2, 1f));

        LinearLayout statusCard = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_M, Ui.S3);
        statusCard.addView(statusRow, new LinearLayout.LayoutParams(-1, -2));
        col.addView(statusCard, Ui.lpMargin(a, -1, -2, Ui.S4, Ui.S3, Ui.S4, 0));

        // 权限引导：只在拿不到相机权限时出现
        permBox = Ui.card(a, M3.SURFACE_CONTAINER, Ui.R_L, Ui.S4);
        permBox.setVisibility(View.GONE);
        permBox.addView(Ui.h3(a, "需要相机权限"), new LinearLayout.LayoutParams(-1, -2));
        permMsg = Ui.body(a, "相机权限被拒绝；可点下方按钮重新授权，或改用「从相册选二维码」。");
        permBox.addView(permMsg, Ui.lpMargin(a, -1, -2, 0, Ui.S2, 0, 0));
        LinearLayout permBtns = Ui.hbox(a);
        TextView grant = Ui.button(a, "去授权", Ui.BTN_PRIMARY, new View.OnClickListener() {
            @Override public void onClick(View v) { requestCamera(); }
        });
        TextView sysSet = Ui.button(a, "系统设置", Ui.BTN_GHOST, new View.OnClickListener() {
            @Override public void onClick(View v) { openAppSettings(); }
        });
        LinearLayout.LayoutParams grantLp = new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f);
        permBtns.addView(grant, grantLp);
        LinearLayout.LayoutParams setLp = new LinearLayout.LayoutParams(0, Ui.dp(a, Ui.TOUCH), 1f);
        setLp.leftMargin = Ui.dp(a, Ui.S2);
        permBtns.addView(sysSet, setLp);
        permBox.addView(permBtns, Ui.lpMargin(a, -1, -2, 0, Ui.S4, 0, 0));
        col.addView(permBox, Ui.lpMargin(a, -1, -2, Ui.S4, Ui.S3, Ui.S4, 0));

        // 操作区
        LinearLayout bottom = new LinearLayout(a);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setPadding(Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S3), Ui.dp(a, Ui.S4), Ui.dp(a, Ui.S4));
        TextView pick = Ui.button(a, "从相册选二维码", Ui.BTN_SECONDARY, new View.OnClickListener() {
            @Override public void onClick(View v) { pickImage(); }
        });
        bottom.addView(pick, new LinearLayout.LayoutParams(-1, Ui.dp(a, Ui.TOUCH)));
        col.addView(bottom, new LinearLayout.LayoutParams(-1, -2));

        root.addView(col, new FrameLayout.LayoutParams(-1, -1));
    }

    /**
     * 预览框按可用区域 + 相机缓冲区的真实宽高比重算（旋转后画面不会被拉变形）。
     *
     * <p>★ 相机给的是横着的 16:9 缓冲，TextureView 直接铺满取景区就会被拉变形
     * （竖屏尤其明显，横竖屏切换后比例也跟着错）。这里让预览框保持缓冲区的宽高比，
     * 多出来的地方留黑边。</p>
     *
     * <p>只改预览框这一个 View 的 LayoutParams：不碰 TextureView、不重建相机会话，
     * 正在扫的码不会中断。</p>
     */
    private void updatePreviewLayout() {
        try {
            if (stage == null || previewHolder == null) return;
            int sw = stage.getWidth();
            int sh = stage.getHeight();
            if (sw <= 0 || sh <= 0) {
                sw = Ui.screenWidthPx(a);
                sh = Ui.screenHeightPx(a);
            }
            if (sw <= 0 || sh <= 0) return;
            float ar = previewAspect();
            // 提示文字占掉的高度
            int availH = Math.max(Ui.dp(a, 120), sh - Ui.dp(a, 24) - Ui.dp(a, Ui.S3));
            int w = sw;
            int h = (int) (sw / ar);
            if (h > availH) {
                h = availH;
                w = (int) (availH * ar);
            }
            if (w <= 0 || h <= 0) return;
            ViewGroup.LayoutParams lp = previewHolder.getLayoutParams();
            if (lp == null || lp.width != w || lp.height != h) {
                previewHolder.setLayoutParams(new LinearLayout.LayoutParams(w, h));
            }
            applyPreviewRotation(w, h);
            updateGuideSize();
        } catch (Throwable ignored) { }
    }

    /**
     * 预览框该摆成的宽高比：缓冲区宽高比，要转 90°/270° 时取倒数。
     *
     * <p>★ 相机给的是传感器方向的缓冲（后置通常横着 16:9）。竖屏要把画面转正，
     * 预览框就得按「转正之后」的宽高比摆，否则要么被拉变形、要么四周留大黑边。</p>
     */
    private float previewAspect() {
        float ar = bufferAspect();
        return rotated() ? 1f / ar : ar;
    }

    /** 相机预览缓冲区的宽高比（还没拿到尺寸时按 16:9 兜底）。 */
    private float bufferAspect() {
        try {
            if (previewSize != null && previewSize.getWidth() > 0 && previewSize.getHeight() > 0) {
                return previewSize.getWidth() / (float) previewSize.getHeight();
            }
        } catch (Throwable ignored) { }
        return 16f / 9f;
    }

    /** 屏幕当前旋转角（度）。 */
    private int displayDegrees() {
        try {
            int r = a.getWindowManager().getDefaultDisplay().getRotation();
            if (r == Surface.ROTATION_90) return 90;
            if (r == Surface.ROTATION_180) return 180;
            if (r == Surface.ROTATION_270) return 270;
        } catch (Throwable ignored) { }
        return 0;
    }

    /**
     * 画面相对相机缓冲区需要顺时针转的总角度（0/90/180/270）。
     *
     * <p>后置：(传感器朝向 − 屏幕旋转) mod 360；前置：(传感器朝向 + 屏幕旋转) mod 360。
     * 这个角度只用来算「转正后」的画面宽高比，不能整个施加到 TextureView 上：
     * Camera2 的 TextureView 预览链路**已经自动按传感器朝向补偿过**，应用只需要再补屏幕旋转。</p>
     */
    private int previewRotation() {
        if (sensorOrientation < 0) return 0;
        int deg = displayDegrees();
        int r = frontFacing ? (sensorOrientation + deg) % 360
                            : (sensorOrientation - deg + 360) % 360;
        return (r / 90 * 90) % 360;
    }

    /**
     * 实际施加在 TextureView 上的旋转角（顺时针，度）：只补屏幕旋转。
     *
     * <p>TextureView 会自动把传感器方向的缓冲区转到「设备自然方向」，但不会处理屏幕旋转。
     * 后置：逆时针转屏幕旋转角 → setRotation(-display)；前置方向相反 → setRotation(+display)。
     * 如果这里再加 sensorOrientation 就是二次旋转，画面会横过来并伴随拉伸变形 ——
     * 这正是之前「画面是扁的、而且不是正的」的原因。</p>
     */
    private int viewRotation() {
        int deg = displayDegrees();
        if (frontFacing) return deg;
        return deg == 0 ? 0 : (360 - deg) % 360;
    }

    /** 预览是否要转 90°/270°（转正后宽高要互换）。 */
    private boolean rotated() {
        int r = previewRotation();
        return r == 90 || r == 270;
    }

    /**
     * 按 Camera2 官方推荐的三步法摆放 TextureView（兼容自然横屏平板）：
     *
     * <p>1. TextureView 的**布局尺寸必须等于预览缓冲区像素尺寸**（previewW×previewH）。
     * TextureView 会拿测量宽高回写 SurfaceTexture#setDefaultBufferSize；布局比例一旦和
     * 缓冲区不一致，相机画面就会被拉伸（竖着看就是「扁的」）。所以不能再靠互换布局宽高
     * 来凑方向。</p>
     *
     * <p>2. 用 setScaleX/setScaleY 还原传感器朝向造成的长宽互换：传感器 90°/270°
     * （自然竖屏）时源画面是 previewH×previewW，否则是 previewW×previewH。</p>
     *
     * <p>3. 只按屏幕旋转角 setRotation（后置 -display，前置 +display），再把整体等比
     * 缩放进预览框。旋转与缩放都绕视图中心，TextureView 居中放在 previewHolder 里，
     * 转完刚好铺满预览框，既不变形也不裁切。</p>
     *
     * <p>只改 TextureView 的布局参数/变换，不重建相机会话，正在扫的码不会中断。</p>
     */
    private void applyPreviewRotation(int holderW, int holderH) {
        try {
            if (preview == null || previewSize == null || holderW <= 0 || holderH <= 0) return;
            int pw = previewSize.getWidth();
            int ph = previewSize.getHeight();
            if (pw <= 0 || ph <= 0) return;

            // 1) 布局尺寸 = 相机缓冲区像素尺寸（也是 TextureView 回写给 SurfaceTexture 的缓冲区尺寸）
            ViewGroup.LayoutParams lp = preview.getLayoutParams();
            if (lp == null || lp.width != pw || lp.height != ph) {
                preview.setLayoutParams(new FrameLayout.LayoutParams(pw, ph, Gravity.CENTER));
            }

            // 2) 还原传感器方向造成的长宽比（自然竖屏：源画面宽高互换）
            int so = sensorOrientation < 0 ? 0 : sensorOrientation;
            boolean naturalPortrait = (so == 90 || so == 270);
            float srcW = naturalPortrait ? ph : pw;
            float srcH = naturalPortrait ? pw : ph;
            float scaleX = srcW / pw;
            float scaleY = srcH / ph;

            // 3) 只补屏幕旋转（TextureView 已处理传感器方向）
            int rot = viewRotation();
            boolean swap = rot == 90 || rot == 270;
            float fpW = swap ? srcH : srcW;
            float fpH = swap ? srcW : srcH;
            // 预览框比例与 fpW:fpH 一致；取较小值兜底，宁可留一点边也不裁掉或拉伸
            float fit = Math.min(holderW / fpW, holderH / fpH);
            scaleX *= fit;
            scaleY *= fit;

            if (Math.abs(preview.getScaleX() - scaleX) > 0.0005f) preview.setScaleX(scaleX);
            if (Math.abs(preview.getScaleY() - scaleY) > 0.0005f) preview.setScaleY(scaleY);
            if (appliedRotation != rot) {
                appliedRotation = rot;
                android.util.Log.i("QrScan", "预览变换 sensor=" + sensorOrientation
                        + " display=" + displayDegrees() + " front=" + frontFacing
                        + " viewRot=" + rot + " buf=" + pw + "x" + ph
                        + " src=" + (int) srcW + "x" + (int) srcH
                        + " holder=" + holderW + "x" + holderH
                        + " scale=" + scaleX + "," + scaleY);
            }
            if (Math.abs(preview.getRotation() - rot) > 0.5f) preview.setRotation(rot);
        } catch (Throwable ignored) { }
    }

    /**
     * 取景框按当前可用区域重算尺寸（旋转 / 宽窄屏切换后调用）。
     *
     * <p>★ 方框必须完整落在预览画面里：按预览框的实际尺寸算，超了会被裁掉一半 ——
     * 这正是横竖屏切换后「取景框只剩半截」的来源。</p>
     */
    private void updateGuideSize() {
        try {
            if (guide == null || previewHolder == null) return;
            int w = previewHolder.getWidth();
            int h = previewHolder.getHeight();
            if (w <= 0 || h <= 0) {
                w = Ui.screenWidthPx(a);
                h = Ui.screenHeightPx(a);
            }
            if (w <= 0 || h <= 0) return;
            int side = Math.min(w, h);
            float d = density();
            int gsDp = (int) (side / d * 0.62f);
            if (gsDp < 180) gsDp = 180;
            if (gsDp > 340) gsDp = 340;
            int gs = Ui.dp(a, gsDp);
            if (gs > side) gs = side;
            ViewGroup.LayoutParams lp = guide.getLayoutParams();
            if (lp != null && lp.width == gs && lp.height == gs) return;
            guide.setLayoutParams(new FrameLayout.LayoutParams(gs, gs, Gravity.CENTER));
        } catch (Throwable ignored) { }
    }

    /** 屏幕密度（方向无关，取一次就够）。 */
    private float density() {
        try {
            int dpi = a.getResources().getConfiguration().densityDpi;
            if (dpi > 0) return dpi / 160f;
        } catch (Throwable ignored) { }
        try {
            float d = a.getResources().getDisplayMetrics().density;
            if (d > 0f) return d;
        } catch (Throwable ignored) { }
        return 2f;
    }

    private void startIfPermitted() {
        if (a.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            showPerm(false, null);
            openCamera();
        } else {
            requestCamera();
            showPerm(true, "尚未获得相机权限，授权后才能扫码；也可先使用「从相册选二维码」。");
            setStatus("请允许相机权限后再扫码");
        }
    }

    /** 申请相机权限（沿用原来的 requestCode 3001）。 */
    private void requestCamera() {
        try {
            a.requestPermissions(new String[]{Manifest.permission.CAMERA}, 3001);
        } catch (Throwable t) {
            setStatus("无法申请相机权限：" + t.getMessage());
        }
    }

    /** 打开系统应用详情页，用户可以在那里手动开权限。 */
    private void openAppSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
        } catch (Throwable t) {
            UiDialog.snack(a, "打不开系统设置");
        }
    }

    private void showPerm(boolean show, String msg) {
        if (permBox == null) return;
        permBox.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show && msg != null && permMsg != null) permMsg.setText(msg);
    }

    /** MainActivity 转发权限结果。 */
    public static void onPermissionResult(int requestCode, int[] grantResults) {
        if (requestCode != 3001 || I == null) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            I.showPerm(false, null);
            I.openCamera();
        } else {
            I.showPerm(true, "相机权限被拒绝；可点下方按钮重新授权，或改用「从相册选二维码」。");
            I.setStatus("相机权限被拒绝；可到系统设置里开启，或改用「从相册选二维码」");
        }
    }

    // ---------------- Camera2 ----------------

    private void openCamera() {
        if (device != null || preview == null || !preview.isAvailable()) return;
        try {
            cm = (CameraManager) a.getSystemService(Context.CAMERA_SERVICE);
            cameraId = pickCamera(cm);
            if (cameraId == null) { setStatus("没有找到后置相机"); return; }

            CameraCharacteristics ch = cm.getCameraCharacteristics(cameraId);
            // 传感器朝向决定预览要转多少度才正（拿不到就不转，行为与原来一致）
            Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = so == null ? -1 : so;
            Integer lf = ch.get(CameraCharacteristics.LENS_FACING);
            frontFacing = lf != null && lf == CameraCharacteristics.LENS_FACING_FRONT;
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) { setStatus("相机不支持预览"); return; }
            previewSize = choose(map.getOutputSizes(SurfaceTexture.class), 1280, 720);
            qrSize = choose(map.getOutputSizes(android.graphics.ImageFormat.YUV_420_888), 1280, 720);
            // 相机缓冲区的宽高比定了：预览框按真实比例再摆一次
            updatePreviewLayout();

            if (a.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                startIfPermitted();
                return;
            }
            setStatus("正在打开相机…");
            cm.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice camera) {
                    device = camera;
                    createSession();
                }
                @Override public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    device = null;
                    setStatus("相机被占用/断开");
                }
                @Override public void onError(CameraDevice camera, int error) {
                    camera.close();
                    device = null;
                    setStatus("相机打开失败 code=" + error);
                }
            }, ui);
        } catch (Throwable t) {
            setStatus("打开相机异常：" + t.getMessage());
        }
    }

    private void createSession() {
        try {
            SurfaceTexture st = preview.getSurfaceTexture();
            if (st == null) return;
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface previewSurface = new Surface(st);

            if (decodeThread == null) {
                decodeThread = new HandlerThread("qr-decode");
                decodeThread.start();
                decodeHandler = new Handler(decodeThread.getLooper());
            }
            reader = ImageReader.newInstance(qrSize.getWidth(), qrSize.getHeight(),
                    android.graphics.ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override public void onImageAvailable(ImageReader r) { onFrame(r); }
            }, decodeHandler);

            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(previewSurface);
            b.addTarget(reader.getSurface());
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);

            device.createCaptureSession(Arrays.asList(previewSurface, reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            try {
                                s.setRepeatingRequest(b.build(), null, ui);
                                setStatus("将相机屏幕上的二维码置于取景框内");
                            } catch (Throwable t) {
                                setStatus("预览启动失败：" + t.getMessage());
                            }
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            setStatus("预览配置失败");
                        }
                    }, ui);
        } catch (Throwable t) {
            setStatus("创建预览失败：" + t.getMessage());
        }
    }

    private void onFrame(ImageReader r) {
        if (found || decoding.get()) { Image old = r.acquireLatestImage(); if (old != null) old.close(); return; }
        Image img = null;
        try { img = r.acquireLatestImage(); } catch (Throwable ignored) { }
        if (img == null) return;
        if (!decoding.compareAndSet(false, true)) { img.close(); return; }
        try {
            int w = img.getWidth(), h = img.getHeight();
            Image.Plane p0 = img.getPlanes()[0];
            ByteBuffer y = p0.getBuffer();
            int rowStride = p0.getRowStride();
            byte[] data = new byte[w * h];
            for (int row = 0; row < h; row++) {
                y.position(row * rowStride);
                y.get(data, row * w, Math.min(w, y.remaining()));
            }
            String text = decode(data, w, h);
            if (text != null) {
                found = true;
                final String raw = text;
                ui.post(new Runnable() { @Override public void run() { onQr(raw); } });
            }
        } catch (Throwable ignored) {
        } finally {
            img.close();
            decoding.set(false);
        }
    }

    private String decode(byte[] data, int w, int h) {
        LuminanceSource src = new PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false);
        Map<DecodeHintType, Object> hints = new EnumMap<DecodeHintType, Object>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, new ArrayList<BarcodeFormat>(
                Arrays.asList(BarcodeFormat.QR_CODE)));
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        zx.setHints(hints);
        for (int i = 0; i < 4; i++) {
            try {
                BinaryBitmap bmp = new BinaryBitmap(new HybridBinarizer(src));
                Result r = zx.decodeWithState(bmp);
                if (r != null && r.getText() != null) return r.getText();
            } catch (Throwable ignored) { }
            try { src = src.rotateCounterClockwise(); } catch (Throwable t) { break; }
        }
        zx.reset();
        return null;
    }

    private void onQr(String raw) {
        WifiQr q = parse(raw);
        if (q == null || q.ssid == null || q.ssid.isEmpty()) {
            setStatus("识别到内容，但不是 Wi-Fi 二维码：" + brief(raw));
            found = false;
            return;
        }
        setStatus("已识别：" + q.ssid);
        WifiPage.acceptQr(q.ssid, q.pass == null ? "" : q.pass, raw);
        ui.postDelayed(new Runnable() { @Override public void run() { closePage(); } }, 350);
    }

    private void pickImage() {
        try {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            a.startActivityForResult(Intent.createChooser(i, "选择二维码图片"), 3002);
        } catch (Throwable t) {
            setStatus("打不开相册：" + t.getMessage());
        }
    }

    public static void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != 3002 || I == null) return;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
        I.decodeUri(data.getData());
    }

    private void decodeUri(final Uri uri) {
        setStatus("正在解码图片…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    android.content.ContentResolver cr = a.getContentResolver();
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeStream(cr.openInputStream(uri), null, o);
                    int sample = 1;
                    while (o.outWidth / sample > 1800 || o.outHeight / sample > 1800) sample *= 2;
                    BitmapFactory.Options o2 = new BitmapFactory.Options();
                    o2.inSampleSize = sample;
                    Bitmap bm = BitmapFactory.decodeStream(cr.openInputStream(uri), null, o2);
                    if (bm == null) { setStatus("图片解码失败"); return; }
                    int w = bm.getWidth(), h = bm.getHeight();
                    android.util.Log.i("QrScan", "uri=" + uri + " bounds=" + o.outWidth + "x" + o.outHeight
                            + " sample=" + sample + " bitmap=" + w + "x" + h);
                    int[] pix = new int[w * h];
                    bm.getPixels(pix, 0, w, 0, 0, w, h);
                    LuminanceSource src = new RGBLuminanceSource(w, h, pix);
                    Map<DecodeHintType, Object> hints = new EnumMap<DecodeHintType, Object>(DecodeHintType.class);
                    hints.put(DecodeHintType.POSSIBLE_FORMATS, new ArrayList<BarcodeFormat>(
                            Arrays.asList(BarcodeFormat.QR_CODE)));
                    hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
                    MultiFormatReader rd = new MultiFormatReader();
                    rd.setHints(hints);
                    String text = null;
                    int[] cur = pix;
                    int cw = w, ch = h;
                    for (int i = 0; i < 4; i++) {
                        try {
                            LuminanceSource ls = (i == 0) ? src : new RGBLuminanceSource(cw, ch, cur);
                            Result r = rd.decodeWithState(new BinaryBitmap(new HybridBinarizer(ls)));
                            if (r != null && r.getText() != null) {
                                text = r.getText();
                                android.util.Log.i("QrScan", "decode ok at rot=" + (i * 90));
                                break;
                            }
                        } catch (Throwable t) {
                            android.util.Log.i("QrScan", "decode rot=" + (i * 90) + " fail: " + t);
                        }
                        // 手动顺时针转 90°，不依赖 ZXing 的 rotate 实现
                        int[] rot = new int[cw * ch];
                        for (int y = 0; y < ch; y++) {
                            for (int x = 0; x < cw; x++) {
                                rot[x * ch + (ch - 1 - y)] = cur[y * cw + x];
                            }
                        }
                        cur = rot;
                        int t2 = cw; cw = ch; ch = t2;
                    }
                    rd.reset();
                    bm.recycle();
                    if (text == null) { setStatus("图片里没识别到二维码"); return; }
                    final String raw = text;
                    ui.post(new Runnable() { @Override public void run() { onQr(raw); } });
                } catch (Throwable t) {
                    setStatus("解码失败：" + t.getMessage());
                }
            }
        }, "qr-image").start();
    }

    private void setStatus(final String s) {
        ui.post(new Runnable() {
            @Override public void run() {
                if (status != null) status.setText(s);
                setDotTone(toneOf(s));
            }
        });
    }

    /** 状态点颜色：绿=已识别，蓝灰=等待中，红=失败。 */
    private static int toneOf(String s) {
        if (s == null) return Ui.TONE_NEUTRAL;
        if (s.contains("失败") || s.contains("异常") || s.contains("被拒绝")
                || s.contains("没有找到") || s.contains("不支持") || s.contains("没识别到")
                || s.contains("打不开") || s.contains("断开")) {
            return Ui.TONE_ERR;
        }
        if (s.startsWith("已识别")) return Ui.TONE_OK;
        return Ui.TONE_WARN;
    }

    private void setDotTone(int tone) {
        if (statusDot == null) return;
        try {
            android.graphics.drawable.Drawable bg = statusDot.getBackground();
            if (bg instanceof android.graphics.drawable.GradientDrawable) {
                ((android.graphics.drawable.GradientDrawable) bg).setColor(Ui.toneColor(tone));
            }
        } catch (Throwable ignored) { }
    }

    private void stopCamera() {
        try { if (session != null) session.close(); } catch (Throwable ignored) { }
        session = null;
        try { if (device != null) device.close(); } catch (Throwable ignored) { }
        device = null;
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        reader = null;
        try { if (decodeThread != null) decodeThread.quitSafely(); } catch (Throwable ignored) { }
        decodeThread = null;
        decodeHandler = null;
    }

    // ---------------- 解析 ----------------

    public static final class WifiQr {
        public String ssid = "";
        public String pass = "";
        public String raw = "";
    }

    /** 兼容标准 WIFI: / JSON / 纯文本三种载荷。 */
    public static WifiQr parse(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;

        if (s.regionMatches(true, 0, "WIFI:", 0, 5)) {
            Map<String, String> m = parseWifiFields(s.substring(5));
            String ssid = m.get("S");
            if (ssid == null) ssid = m.get("SSID");
            if (ssid == null) return null;
            WifiQr q = new WifiQr();
            q.ssid = ssid;
            q.pass = m.get("P") == null ? "" : m.get("P");
            q.raw = raw;
            return q;
        }

        if (s.startsWith("{")) {
            try {
                JSONObject o = new JSONObject(s);
                String ssid = first(o, "ssid", "S", "SSID", "network");
                if (ssid != null) {
                    WifiQr q = new WifiQr();
                    q.ssid = ssid;
                    q.pass = first(o, "password", "pass", "pwd", "P");
                    q.raw = raw;
                    return q;
                }
            } catch (Throwable ignored) { }
        }

        // URL 查询参数：...?ssid=...&password=...
        try {
            if (s.startsWith("http://") || s.startsWith("https://")) {
                URI u = new URI(s);
                String qq = u.getRawQuery();
                if (qq != null) {
                    String ssid = null, pass = null;
                    for (String kv : qq.split("&")) {
                        int i = kv.indexOf('=');
                        if (i <= 0) continue;
                        String k = URLDecoder.decode(kv.substring(0, i), "UTF-8");
                        String v = URLDecoder.decode(kv.substring(i + 1), "UTF-8");
                        if (k.equalsIgnoreCase("ssid") || k.equalsIgnoreCase("s")) ssid = v;
                        if (k.toLowerCase().contains("pass") || k.equalsIgnoreCase("p")) pass = v;
                    }
                    if (ssid != null && !ssid.isEmpty()) {
                        WifiQr q = new WifiQr();
                        q.ssid = ssid;
                        q.pass = pass == null ? "" : pass;
                        q.raw = raw;
                        return q;
                    }
                }
            }
        } catch (Throwable ignored) { }

        // 松下机型二维码（实测 G100D）：
        //   MDL: DSC-1
        //   SSID: G100D-BC6FA7
        //   PW: 2fcdb3cf02109
        // 密码字段是 PW，不是 PASSWORD —— 这是之前只扫到名称的原因。
        Map<String, String> kv = new java.util.LinkedHashMap<String, String>();
        for (String line : s.split("\\r?\\n")) {
            int i = line.indexOf(':');
            if (i <= 0) continue;
            kv.put(line.substring(0, i).trim().toUpperCase(), line.substring(i + 1).trim());
        }
        String ssid = kv.get("SSID");
        String pass = kv.get("PW");
        if (pass == null) pass = kv.get("PASSWORD");
        if (pass == null) pass = kv.get("PASS");
        if (pass == null) pass = kv.get("PWD");
        if (ssid == null) ssid = kv.get("WIFI_SSID");
        if (ssid != null && !ssid.isEmpty()) {
            WifiQr q = new WifiQr();
            q.ssid = ssid;
            q.pass = pass == null ? "" : pass;
            q.raw = raw;
            return q;
        }

        // 纯文本兜底：SSID: xxx / PASSWORD|PW: yyy
        ssid = grab(s, "(?i)SSID\\s*[:=]\\s*([^;,\\n\\r]+)");
        pass = grab(s, "(?i)(?:PASSWORD|PASS\\s*CODE|PASSWD|PASS|PWD|PW)\\s*[:=]\\s*([^;,\\n\\r]+)");
        if (ssid != null) {
            WifiQr q = new WifiQr();
            q.ssid = ssid.trim();
            q.pass = pass == null ? "" : pass.trim();
            q.raw = raw;
            return q;
        }
        return null;
    }

    private static Map<String, String> parseWifiFields(String body) {
        Map<String, String> out = new java.util.LinkedHashMap<String, String>();
        StringBuilder cur = new StringBuilder();
        List<String> parts = new ArrayList<String>();
        boolean esc = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (esc) { cur.append(c); esc = false; continue; }
            if (c == '\\') { esc = true; continue; }
            if (c == ';') { parts.add(cur.toString()); cur.setLength(0); continue; }
            cur.append(c);
        }
        if (cur.length() > 0) parts.add(cur.toString());
        for (String p : parts) {
            int i = p.indexOf(':');
            if (i <= 0) continue;
            out.put(p.substring(0, i).trim().toUpperCase(), p.substring(i + 1));
        }
        return out;
    }

    private static String first(JSONObject o, String... keys) {
        for (String k : keys) {
            try {
                if (o.has(k)) {
                    String v = o.optString(k, "");
                    if (v != null && !v.isEmpty()) return v;
                }
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static String grab(String s, String regex) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex).matcher(s);
        return m.find() ? m.group(1) : null;
    }

    private static String brief(String s) {
        if (s == null) return "";
        s = s.replace("\n", " ").trim();
        return s.length() > 90 ? s.substring(0, 90) + "…" : s;
    }

    // ---------------- 尺寸 ----------------

    private static String pickCamera(CameraManager cm) {
        try {
            String best = null;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                Integer face = ch.get(CameraCharacteristics.LENS_FACING);
                if (face != null && face == CameraCharacteristics.LENS_FACING_BACK) return id;
                if (best == null) best = id;
            }
            return best;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Size choose(Size[] sizes, int tw, int th) {
        if (sizes == null || sizes.length == 0) return new Size(tw, th);
        Size best = null;
        double target = (double) tw / th;
        for (Size s : sizes) {
            if (s.getWidth() > 1920 || s.getHeight() > 1080) continue;
            double ar = (double) s.getWidth() / s.getHeight();
            if (Math.abs(ar - target) > 0.25) continue;
            if (best == null || s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight()) best = s;
        }
        if (best != null) return best;
        best = sizes[0];
        for (Size s : sizes) {
            if (s.getWidth() * s.getHeight() < best.getWidth() * best.getHeight()) best = s;
        }
        return best;
    }
}
