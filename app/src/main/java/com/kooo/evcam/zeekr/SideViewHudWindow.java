/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * Portions Copyright (C) 2026 FerixzTanz - https://github.com/FerixzTanz
 * Portions Copyright (C) 2026 lelelolo - https://github.com/lelelolo
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.zeekr;

import android.app.Presentation;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Size;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;

import com.kooo.evcam.AppConfig;
import com.kooo.evcam.AppLog;
import com.kooo.evcam.AutoFitTextureView;
import com.kooo.evcam.blackbox.BlackBox;

/**
 * 盲区画面在 HUD 上的窗口（2026-10-21）：和中控屏那个（{@link SideViewWindow}）同一个画面（{@link SideViewPicture}），只换窗口。
 *
 * <h3>窗口</h3>
 *
 * <p>在 HUD 那块屏（{@link HudScreen}）上开一个透明的 {@link Presentation}，画面按设置放在里面（{@link HudPicture#place}：
 * 左灯靠左、右灯靠右）。不接点击、没有关闭按钮：HUD 不是触摸屏。系统在那块屏没了时会自己收掉 Presentation，
 * 所以 {@link #isAttached()} 每次都问它一句，服务发现不挂着了就当这一段 HUD 用不了。</p>
 *
 * <h3>左右两个画面（项目所有者 2026-11-04）</h3>
 *
 * <p>后视镜上的灯左右可能同时亮：这个窗口铺满那块屏、本身透明，左右两个画面各画在自己的位置上，一块画布同时画两个
 * （不多占一块环视的输出）。两个画面各管各的：显示、收起、淡出（{@link SideViewFade}，画的时候乘上去）、
 * 「先盖黑、等新帧」（{@link SideViewPicture} 一侧一份）。画面外面不画东西，原厂在 HUD 上显示的照样看得见。</p>
 *
 * <h3>HUD 是投影</h3>
 *
 * <p>黑色是不亮：黑底、盖黑在 HUD 上都是「什么也没有」。画面过一条对比度曲线（白天、夜间各一档），四边渐隐到黑，
 * 可以左右翻转（像车门上的后视镜）；窗口按设置的透明度显示，夜间模式时再乘夜间亮度（{@link HudPicture}）。
 * 这一侧后视镜上的灯亮着时，画面四周描一圈边（{@link SideViewAlert}），画在对比度曲线和四边渐隐之外，粗细跟着画面大小。</p>
 *
 * <p>备着、显示和中控屏一样：备着时窗口 alpha 0、画布建好后不可见、画面留在环视的会话里。</p>
 *
 * <p>来源：FerixzTanz 的 CAMCORDER（SideViewHudPanel，GPL-3.0）—— 用 Presentation 投 HUD、透明窗口、对比度和渐隐的画法；
 * 他在自己的 7X 上实车用着。代码照我们的窗口和画面结构自己写。</p>
 */
public class SideViewHudWindow extends ViewGroup implements SideViewOutputWindow {

    private static final String TAG = "SideViewHud";

    private static final long TICK_MS = 250L;

    /** 一侧的画面：显示着没有、画面本身（盖黑、等新帧）、淡到哪了。 */
    private final class Picture {
        final int lane;
        final SideViewPicture picture;
        final SideViewFade fade;
        boolean shown;
        /** 收起前的淡出淡到哪了：1 正常，0 看不见。 */
        float alpha = 1f;

        Picture(int lane) {
            this.lane = lane;
            this.picture = new SideViewPicture(appConfig);
            this.fade = new SideViewFade(a -> {
                alpha = a;
                invalidate();
                reportHudNavBounds();
            });
        }
    }

    private final AppConfig appConfig;
    private final Display display;
    private final AutoFitTextureView textureView;
    private final Picture left;
    private final Picture right;
    private final Picture rear;
    private final FisheyeMesh.Painter paintTexture = this::drawTextureOnce;
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** 四边渐隐用的（和收起前的淡出不是一回事）。 */
    private final Paint fadePaint = new Paint();
    /** 后视镜上的灯亮着时的边框（{@link SideViewAlert}），两侧各一级。 */
    private final SideViewEdge edge = new SideViewEdge();

    enum MountMode {
        OVERLAY,
        PRESENTATION
    }

    /** Sticky per-process flag once the OS or App Lab rejects TYPE_APPLICATION_OVERLAY on the HUD display. */
    private static volatile boolean overlayModeRejected;

    static MountMode[] mountOrder(boolean cluster, boolean overlayRejected) {
        if (cluster || overlayRejected) {
            return new MountMode[]{MountMode.PRESENTATION};
        }
        return new MountMode[]{MountMode.OVERLAY, MountMode.PRESENTATION};
    }

    static int overlayFlags(boolean anyShown) {
        int flags = WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        if (!anyShown) {
            flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        }
        return flags;
    }

    private Presentation presentation;
    private WindowManager overlayWindowManager;
    private WindowManager.LayoutParams overlayParams;
    private FrameLayout root;
    private boolean attached;
    private boolean geometryNoted;
    private boolean night;
    /** 画面过的对比度曲线；对比度 100 时是 null（原样）。 */
    private Paint tonePaint;
    private boolean mirrored;
    private int fadePercent;
    /** 渐隐的四条带按这个尺寸建的；尺寸、渐隐变了才重建。 */
    private int fadeWidth;
    private int fadeHeight;
    private float fadePx;
    private Shader[] fadeShaders;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!isShowing()) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            for (Picture p : allPictures()) {
                if (p.shown && p.picture.checkStale(now)) {
                    if (p.picture.isStale()) {
                        AppLog.i(TAG, (cluster() ? "Cluster" : "HUD") + " side view '" + LaneCycle.labelOf(p.lane) + "' no new frame for "
                                + SideViewPicture.STALE_MS + " ms: covering");
                    }
                    invalidate();
                }
            }
            // 边框在闪就换亮暗（闪跟着这一下走，见 SideViewEdge）
            if (edge.tick(left.shown, right.shown)) {
                invalidate();
            }
            handler.postDelayed(this, TICK_MS);
        }
    };

    public SideViewHudWindow(Context context, AppConfig appConfig, Display display) {
        super(context);
        this.appConfig = appConfig;
        this.display = display;
        this.left = new Picture(LaneCycle.LEFT);
        this.right = new Picture(LaneCycle.RIGHT);
        this.rear = new Picture(LaneCycle.REAR);
        // 铺满那块屏、本身透明：只在两个画面的位置上画（原厂在 HUD 上显示的不挡）
        setBackgroundColor(0);
        setWillNotDraw(false);
        textureView = new AutoFitTextureView(context);
        addView(textureView);
        fadePaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
        readLook();
    }

    private Picture[] allPictures() {
        return new Picture[]{left, right, rear};
    }

    /** 这块窗口在哪块屏上（黑匣子用）。 */
    public int displayId() {
        return display.getDisplayId();
    }

    @Override
    public AutoFitTextureView getTextureView() {
        return textureView;
    }

    @Override
    public void setSourceSize(Size size) {
        boolean changed = left.picture.setSourceSize(size);
        changed |= right.picture.setSourceSize(size);
        changed |= rear.picture.setSourceSize(size);
        if (changed) {
            invalidate();
        }
    }

    @Override
    public boolean hasGeometry() {
        return left.picture.hasGeometry();
    }

    /** 挂着：系统在那块屏没了时会自己收掉 Presentation，所以每次问它一句。 */
    @Override
    public boolean isAttached() {
        if (!attached) {
            return false;
        }
        if (overlayWindowManager != null) {
            return root != null && display.isValid();
        }
        return presentation != null && presentation.isShowing();
    }

    @Override
    public boolean isShowing() {
        return isAttached() && (left.shown || right.shown || rear.shown);
    }

    @Override
    public boolean isShowing(int side) {
        return isAttached() && picture(side).shown;
    }

    @Override
    public void applyAim() {
        invalidate();
    }

    @Override
    public void setAlert(int side, int level) {
        if (edge.set(side, level) && isShowing(side)) {
            invalidate();
        }
    }

    /** 车辆是不是夜间模式：夜间换夜间对比度，透明度再乘夜间亮度。服务每次判定时给。 */
    public void setNight(boolean night) {
        if (this.night != night) {
            this.night = night;
            readLook();
            applyWindowAlpha();
            invalidate();
        }
    }

    /** 设置页改了 HUD 的设置：照新的大小位置、对比度、透明度、翻转、渐隐重画。 */
    public void applyConfig() {
        readLook();
        if (isAttached()) {
            requestLayout();
            applyWindowAlpha();
        }
        invalidate();
    }

    private void readLook() {
        int contrast = contrast(night);
        if (HudPicture.toneIsIdentity(contrast)) {
            tonePaint = null;
        } else {
            Paint paint = new Paint();
            paint.setColorFilter(new ColorMatrixColorFilter(new ColorMatrix(HudPicture.toneMatrix(contrast))));
            tonePaint = paint;
        }
        mirrored = mirror();
        fadePercent = edgeFade();
        fadeShaders = null;
    }


    protected boolean cluster() {
        return false;
    }

    protected HudPicture.Rect pictureRect(int width, int height, int side) {
        if (side == LaneCycle.REAR) {
            return HudPicture.placeCenter(width, height, appConfig.getHudHeight(),
                    appConfig.getHudShape(), appConfig.getHudVertical());
        }
        return HudPicture.place(width, height, appConfig.getHudHeight(), appConfig.getHudShape(), appConfig.getHudEdge(),
                appConfig.getHudVertical(), side == LaneCycle.RIGHT);
    }

    protected int contrast(boolean night) {
        return appConfig.getHudContrast(night);
    }

    protected boolean mirror() {
        return appConfig.isHudMirrored();
    }

    protected int edgeFade() {
        return appConfig.getHudFade();
    }

    protected float opacity(boolean night) {
        return HudPicture.opacity(appConfig.getHudOpacity(), appConfig.getHudNight(), night);
    }

    protected void placeWindow(Window window) {
    }

    protected int presentationTheme() {
        return 0;
    }

    private Picture picture(int side) {
        if (side == LaneCycle.REAR) return rear;
        return side == LaneCycle.RIGHT ? right : left;
    }

    // ------------------------------------------------------------------ 窗口

    /** 挂上，两侧都不显示（备着）；已经挂着就只是把两侧都收起。 */
    @Override
    public void attachHidden(int side) {
        for (Picture p : allPictures()) {
            p.fade.stop();
            p.shown = false;
        }
        attach();
    }

    /** 显示这一侧，另一侧照旧（两侧可以同时显示）。 */
    @Override
    public void show(int side) {
        Picture p = picture(side);
        // 淡出中又显示，或者上一次淡完收起的：回到正常
        p.fade.restore();
        if (!(isAttached() && p.shown)) {
            p.picture.beginShowing(SystemClock.uptimeMillis());
        }
        p.shown = true;
        attach();
    }

    @Override
    public void conceal(int side) {
        Picture p = picture(side);
        p.fade.stop();
        if (!isAttached() || !p.shown) {
            return;
        }
        p.shown = false;
        if (!isShowing()) {
            handler.removeCallbacks(tick);
        }
        applyWindowAlpha();
        syncCanvas();
        invalidate();
    }

    @Override
    public void fadeOut(int side, long durationMs) {
        if (isShowing(side)) {
            picture(side).fade.start(durationMs);
        }
    }

    @Override
    public boolean isFading(int side) {
        return picture(side).fade.isFading();
    }

    /** 当场移走：Presentation 收掉，画布在这一下被收走，服务把它交给管线留着（{@link com.kooo.evcam.camera.CanvasSlot#keep}）。 */
    @Override
    public void detach() {
        handler.removeCallbacks(tick);
        for (Picture p : allPictures()) {
            p.fade.stop();
            p.shown = false;
        }
        if (!cluster()) {
            com.kooo.evcam.hudnav.HudNavServer.onSideViewHudBounds(null, 0f, null, 0f);
        }
        Presentation p = presentation;
        WindowManager wm = overlayWindowManager;
        FrameLayout frame = root;
        presentation = null;
        overlayWindowManager = null;
        overlayParams = null;
        root = null;
        attached = false;
        if (wm != null && frame != null) {
            try {
                wm.removeViewImmediate(frame);
            } catch (Throwable t) {
                AppLog.w(TAG, (cluster() ? "Cluster" : "HUD") + " overlay window detach failed: " + t);
            }
        }
        if (frame != null) {
            try {
                frame.removeView(this);
            } catch (Exception ignored) {
                // already detached
            }
        }
        if (p != null) {
            try {
                p.dismiss();
            } catch (Exception e) {
                AppLog.w(TAG, (cluster() ? "Cluster" : "HUD") + " window dismiss failed: " + e);
            }
        }
    }

    private Context createOverlayContext() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return getContext().createWindowContext(
                    display, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return getContext().createDisplayContext(display)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        }
        return getContext().createDisplayContext(display);
    }

    private void attachOverlay() {
        Context overlayCtx = createOverlayContext();
        WindowManager wm = (WindowManager) overlayCtx.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) {
            throw new IllegalStateException("Overlay WindowManager unavailable for display " + display.getDisplayId());
        }
        geometryNoted = false;
        FrameLayout frame = new FrameLayout(overlayCtx);
        frame.setBackgroundColor(0);
        if (getParent() instanceof ViewGroup) {
            ((ViewGroup) getParent()).removeView(this);
        }
        frame.addView(this, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        boolean anyShown = left.shown || right.shown || rear.shown;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                overlayFlags(anyShown),
                PixelFormat.TRANSLUCENT);
        lp.alpha = anyShown ? opacity(night) : 0f;
        lp.setTitle("SideViewHud");
        try {
            wm.addView(frame, lp);
        } catch (Throwable t) {
            try {
                frame.removeView(this);
            } catch (Throwable ignored) {
            }
            throw t;
        }
        overlayWindowManager = wm;
        overlayParams = lp;
        root = frame;
        attached = true;
        reportHudNavBounds();
        syncCanvas();
        BlackBox.note("SideView (HUD) window mount mode: overlay");
    }

    private void attachPresentation() {
        Presentation p = null;
        FrameLayout frame = null;
        try {
            int theme = presentationTheme();
            p = theme == 0 ? new Presentation(getContext(), display)
                    : new Presentation(getContext(), display, theme);
            geometryNoted = false;
            frame = new FrameLayout(p.getContext());
            frame.setBackgroundColor(0);
            if (getParent() instanceof ViewGroup) {
                ((ViewGroup) getParent()).removeView(this);
            }
            frame.addView(this, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            p.setContentView(frame);
            Window window = p.getWindow();
            if (window != null) {
                window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
                window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                window.setBackgroundDrawable(new ColorDrawable(0));
                placeWindow(window);
            }
            presentation = p;
            root = frame;
            attached = true;
            applyWindowAlpha();
            syncCanvas();
            p.show();
            if (!cluster()) {
                BlackBox.note("SideView (HUD) window mount mode: default");
            }
        } catch (Throwable t) {
            if (frame != null) {
                try {
                    frame.removeView(this);
                } catch (Throwable ignored) {
                }
            }
            if (p != null) {
                try {
                    p.dismiss();
                } catch (Throwable ignored) {
                }
            }
            presentation = null;
            root = null;
            attached = false;
            throw t;
        }
    }

    /** 没挂就挂上（铺满那块屏的透明窗口），挂着就照两侧此刻显示没有换窗口的透明度、画布可见不可见。 */
    private void attach() {
        if (!isAttached()) {
            if (attached) {
                // 系统收掉了（那块屏没了）：先收干净，服务据此当这一段 HUD 用不了
                detach();
                return;
            }
            MountMode[] modes = mountOrder(cluster(), overlayModeRejected);
            Throwable lastAttachErr = null;
            for (MountMode mode : modes) {
                try {
                    if (mode == MountMode.OVERLAY) {
                        attachOverlay();
                    } else {
                        attachPresentation();
                    }
                    lastAttachErr = null;
                    break;
                } catch (Throwable t) {
                    lastAttachErr = t;
                    if (mode == MountMode.OVERLAY) {
                        overlayModeRejected = true;
                        AppLog.w(TAG, "HUD overlay window add failed on display " + display.getDisplayId()
                                + "; falling back to Presentation: " + t);
                    } else {
                        AppLog.w(TAG, (cluster() ? "Cluster" : "HUD") + " window add failed (default, display "
                                + display.getDisplayId() + "): " + t);
                    }
                    presentation = null;
                    overlayWindowManager = null;
                    overlayParams = null;
                    root = null;
                    attached = false;
                }
            }
            if (lastAttachErr != null) {
                AppLog.e(TAG, (cluster() ? "Cluster" : "HUD") + " window add failed (display "
                        + display.getDisplayId() + ")", lastAttachErr);
                detach();
                return;
            }
        } else {
            applyWindowAlpha();
            syncCanvas();
        }
        if (left.shown || right.shown || rear.shown) {
            handler.removeCallbacks(tick);
            handler.postDelayed(tick, TICK_MS);
        }
        invalidate();
    }

    private HudPicture.Rect placement(int side) {
        return pictureRect(getWidth(), getHeight(), side);
    }

    private void reportHudNavBounds() {
        if (cluster()) {
            return;
        }
        int w = getWidth();
        int h = getHeight();
        if ((w <= 0 || h <= 0) && display != null) {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            display.getRealMetrics(dm);
            w = dm.widthPixels;
            h = dm.heightPixels;
        }
        float leftAlpha = left.shown ? Math.max(0f, Math.min(1f, left.alpha)) : 0f;
        float rightAlpha = right.shown ? Math.max(0f, Math.min(1f, right.alpha)) : 0f;
        float rearAlpha = rear.shown ? Math.max(0f, Math.min(1f, rear.alpha)) : 0f;
        HudPicture.Rect leftRect = (leftAlpha > 0f && w > 0 && h > 0) ? pictureRect(w, h, LaneCycle.LEFT) : null;
        HudPicture.Rect rightRect = (rightAlpha > 0f && w > 0 && h > 0) ? pictureRect(w, h, LaneCycle.RIGHT) : null;
        HudPicture.Rect rearRect = (rearAlpha > 0f && w > 0 && h > 0) ? pictureRect(w, h, LaneCycle.REAR) : null;
        if (rearRect != null) {
            com.kooo.evcam.hudnav.HudNavServer.onSideViewHudBounds(rearRect, rearAlpha, null, 0f);
            return;
        }
        com.kooo.evcam.hudnav.HudNavServer.onSideViewHudBounds(leftRect, leftAlpha, rightRect, rightAlpha);
    }

    /** 有一侧显示着时按设置的透明度（夜间再乘夜间亮度），两侧都不显示（备着）时全透明。 */
    private void applyWindowAlpha() {
        reportHudNavBounds();
        boolean anyShown = left.shown || right.shown || rear.shown;
        float targetAlpha = anyShown ? opacity(night) : 0f;
        WindowManager wm = overlayWindowManager;
        WindowManager.LayoutParams lp = overlayParams;
        FrameLayout frame = root;
        if (wm != null && lp != null && frame != null) {
            lp.alpha = targetAlpha;
            lp.flags = overlayFlags(anyShown);
            try {
                wm.updateViewLayout(frame, lp);
            } catch (Throwable t) {
                AppLog.w(TAG, "HUD overlay window update failed: " + t);
            }
            return;
        }
        Presentation p = presentation;
        Window window = p != null ? p.getWindow() : null;
        if (window == null) {
            return;
        }
        WindowManager.LayoutParams attrs = window.getAttributes();
        attrs.alpha = targetAlpha;
        window.setAttributes(attrs);
    }

    @Override
    public void syncCanvas() {
        int visibility = left.shown || right.shown || rear.shown || !textureView.isAvailable()
                ? View.VISIBLE : View.INVISIBLE;
        if (textureView.getVisibility() != visibility) {
            textureView.setVisibility(visibility);
        }
    }

    @Override
    public void noteFrame() {
        long now = SystemClock.uptimeMillis();
        boolean redraw = left.picture.noteFrame(now, left.shown);
        redraw |= right.picture.noteFrame(now, right.shown);
        redraw |= rear.picture.noteFrame(now, rear.shown);
        if (redraw) {
            invalidate();
        }
    }

    @Override
    public String describe() {
        String windowState;
        if (overlayWindowManager != null) {
            windowState = (attached && root != null && display.isValid()) ? "overlay" : "overlay-gone";
        } else {
            windowState = presentation == null ? "none" : presentation.isShowing() ? "showing" : "gone";
        }
        return "display=" + display.getDisplayId() + " attached=" + attached
                + " presentation=" + windowState
                + " left=" + describe(left) + " right=" + describe(right) + " rear=" + describe(rear)
                + " canvas=" + (textureView.isAvailable() ? "ready" : "none")
                + " geometry=" + (hasGeometry() ? "known" : "unknown") + " night=" + night;
    }

    private String describe(Picture p) {
        return !p.shown ? "hidden" : (p.picture.covered() ? "covered" : "live") + (p.fade.isFading() ? "+fading" : "")
                + "+edge:" + edge.describe(p.lane);
    }

    // ------------------------------------------------------------------ 布局与绘制

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, heightSpec);
        // 画布照一个画面的大小（左右两个一样大，互为镜像），实际取景由 dispatchDraw 的网格决定
        HudPicture.Rect rect = pictureRect(getMeasuredWidth(), getMeasuredHeight(), LaneCycle.LEFT);
        textureView.measure(MeasureSpec.makeMeasureSpec(Math.max(1, rect.width), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(Math.max(1, rect.height), MeasureSpec.EXACTLY));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        textureView.layout(0, 0, textureView.getMeasuredWidth(), textureView.getMeasuredHeight());
        if (changed && (left.shown || right.shown || rear.shown)) {
            reportHudNavBounds();
        }
        if (attached && !geometryNoted && getWidth() > 0) {
            geometryNoted = true;
            int[] at = new int[2];
            getLocationOnScreen(at);
            BlackBox.note("SideView " + (cluster() ? "(Cluster)" : "(HUD)") + " window: display " + display.getDisplayId()
                    + " at (" + at[0] + ", " + at[1] + "), " + getWidth() + "x" + getHeight());
        }
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        if (getWidth() <= 0 || getHeight() <= 0) {
            return;
        }
        if (!left.shown && !right.shown && !rear.shown) {
            // 备着：窗口是透明的。画布还没建好时照画一次，它才建得出来
            if (!textureView.isAvailable()) {
                drawTextureOnce(canvas);
            }
            return;
        }
        for (Picture p : allPictures()) {
            if (p.shown) {
                drawPicture(canvas, p);
            }
        }
    }

    /** 一侧的画面画在它自己的位置上：底下铺黑（HUD 上不亮），淡出时整个乘上淡到哪了。 */
    private void drawPicture(Canvas canvas, Picture p) {
        HudPicture.Rect rect = placement(p.lane);
        int width = rect.width;
        int height = rect.height;
        if (width <= 0 || height <= 0) {
            return;
        }
        int tvW = textureView.getWidth() > 0 ? textureView.getWidth() : width;
        int tvH = textureView.getHeight() > 0 ? textureView.getHeight() : height;
        int outer = canvas.save();
        canvas.translate(rect.left, rect.top);
        canvas.clipRect(0, 0, width, height);
        if (p.alpha < 1f) {
            canvas.saveLayerAlpha(0f, 0f, width, height, Math.round(255 * Math.max(0f, p.alpha)));
        }
        canvas.drawColor(0xFF000000);
        // 边框（SideViewAlert）：画在画面之后、对比度曲线和四边渐隐之外，不被它们改色、擦掉；收起前的淡出照乘
        float edgePx = SideViewAlert.hudStrokePx(width, height);
        if (!p.picture.live()) {
            // 盖着：画一次子视图（不画就不取帧），再盖黑 —— HUD 上什么也没有（灯亮着照样描边：那是车给的，不靠画面）
            p.picture.draw(canvas, width, height, tvW, tvH, p.lane, paintTexture);
            edge.draw(canvas, p.lane, width, height, edgePx);
            canvas.restoreToCount(outer);
            return;
        }
        float fade = HudPicture.fadePx(fadePercent, width, height);
        boolean layer = tonePaint != null || fade > 0f;
        int save = layer ? canvas.saveLayer(0f, 0f, width, height, tonePaint) : canvas.save();
        if (mirrored) {
            canvas.scale(-1f, 1f, width / 2f, height / 2f);
        }
        p.picture.draw(canvas, width, height, tvW, tvH, p.lane, paintTexture);
        if (fade > 0f) {
            if (mirrored) {
                canvas.scale(-1f, 1f, width / 2f, height / 2f);
            }
            eraseEdges(canvas, width, height, fade);
        }
        canvas.restoreToCount(save);
        edge.draw(canvas, p.lane, width, height, edgePx);
        canvas.restoreToCount(outer);
    }

    /** 四条渐变带，把画面从边上往里擦成透明（底下是黑的：HUD 上不亮）：最外沿擦净，到带的内沿不擦。 */
    private void eraseEdges(Canvas canvas, int width, int height, float fade) {
        if (fadeShaders == null || fadeWidth != width || fadeHeight != height || fadePx != fade) {
            int opaque = 0xFF000000;
            int clear = 0x00000000;
            fadeShaders = new Shader[]{
                    new LinearGradient(0f, 0f, fade, 0f, opaque, clear, Shader.TileMode.CLAMP),
                    new LinearGradient(width, 0f, width - fade, 0f, opaque, clear, Shader.TileMode.CLAMP),
                    new LinearGradient(0f, 0f, 0f, fade, opaque, clear, Shader.TileMode.CLAMP),
                    new LinearGradient(0f, height, 0f, height - fade, opaque, clear, Shader.TileMode.CLAMP)};
            fadeWidth = width;
            fadeHeight = height;
            fadePx = fade;
        }
        fadePaint.setShader(fadeShaders[0]);
        canvas.drawRect(0f, 0f, fade, height, fadePaint);
        fadePaint.setShader(fadeShaders[1]);
        canvas.drawRect(width - fade, 0f, width, height, fadePaint);
        fadePaint.setShader(fadeShaders[2]);
        canvas.drawRect(0f, 0f, width, fade, fadePaint);
        fadePaint.setShader(fadeShaders[3]);
        canvas.drawRect(0f, height - fade, width, height, fadePaint);
        fadePaint.setShader(null);
    }

    private void drawTextureOnce(Canvas canvas) {
        drawChild(canvas, textureView, getDrawingTime());
    }
}
