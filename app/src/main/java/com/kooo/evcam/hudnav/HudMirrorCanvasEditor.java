/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.ContextThemeWrapper;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;
import com.kooo.evcam.AppLog;
import com.kooo.evcam.R;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.ui.CamDialogs;
import com.kooo.evcam.ui.MotionPolicy;

import java.util.Locale;

/**
 * Full-screen translucent overlay on Display 0 allowing the driver to drag, resize any edge/corner
 * independently (free width &amp; height), or two-finger pinch the exact screen region mirrored onto
 * Display 3 (AR-HUD) by {@link HudMirror}.
 *
 * <p>Live-previews changes onto the windshield HUD while dragging so Waze or stock Android Auto
 * can be framed directly underneath the overlay.</p>
 */
public final class HudMirrorCanvasEditor {

    private static final String TAG = "HudMirrorCanvasEditor";

    private static final int DIM = 0x88000000;
    private static final int LABEL_BG = 0xC0000000;
    private static final float STROKE_DP = 3f;
    private static final float HANDLE_RADIUS_DP = 12f;
    private static final float REACH_DP = 44f;
    private static final float MARGIN_DP = 28f;

    private static final int HIT_NONE = 0;
    private static final int HIT_MOVE = 1;
    private static final int HIT_LEFT = 1 << 1;
    private static final int HIT_TOP = 1 << 2;
    private static final int HIT_RIGHT = 1 << 3;
    private static final int HIT_BOTTOM = 1 << 4;

    public interface Listener {
        void onSaved();
    }

    private static HudMirrorCanvasEditor current;

    private final Context appCtx;
    private final Context themedCtx;
    private final WindowManager windowManager;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CanvasFrameView frameView;
    private final View root;

    private final ScreenState.Listener screenListener = new ScreenState.Listener() {
        @Override
        public void onScreenOff() {
            main.post(() -> dismiss(true));
        }

        @Override
        public void onScreenOn() {
        }
    };

    /** Opens the full-screen drag-and-pinch capture box editor on Display 0. */
    public static boolean show(Context context, Listener listener) {
        if (context == null) return false;
        if (current != null) return true;
        HudMirrorCanvasEditor editor = new HudMirrorCanvasEditor(context, listener);
        if (editor.attach()) {
            current = editor;
            return true;
        }
        return false;
    }

    /** Dismisses the editor without saving if currently open. */
    public static void cancel() {
        if (current != null) {
            current.dismiss(true);
        }
    }

    private HudMirrorCanvasEditor(Context context, Listener listener) {
        this.appCtx = context.getApplicationContext();
        this.themedCtx = new ContextThemeWrapper(
                com.kooo.evcam.settings.Languages.localized(this.appCtx), R.style.Theme_Cam);
        this.listener = listener;
        this.windowManager = (WindowManager) this.appCtx.getSystemService(Context.WINDOW_SERVICE);
        this.frameView = new CanvasFrameView(this.themedCtx);
        this.root = buildRoot();
    }

    private boolean attach() {
        if (windowManager == null) return false;
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.LEFT;
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            params.setFitInsetsTypes(0);
        }
        root.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        params.windowAnimations = MotionPolicy.overlayWindowAnimations(root.getContext());
        try {
            windowManager.addView(root, params);
            root.requestFocus();
            ScreenState.addListener(screenListener);
            return true;
        } catch (Exception e) {
            AppLog.e(TAG, "HUD mirror canvas editor attach failed", e);
            return false;
        }
    }

    private void dismiss(boolean restoreSaved) {
        if (current == this) {
            current = null;
        }
        ScreenState.removeListener(screenListener);
        try {
            windowManager.removeView(root);
        } catch (Exception e) {
            AppLog.w(TAG, "HUD mirror canvas editor remove failed: " + e);
        }
        if (restoreSaved) {
            HudNavServer.restoreSavedConfigToMirror(appCtx);
        }
    }

    private void save() {
        int[] c = frameView.currentCanvasPct();
        HudNavConfig updated = HudNavConfig.loadForMirrorHud(appCtx)
                .withSavedMirrorCanvas(c[0], c[1], c[2], c[3]);
        HudNavServer.applyExternalConfig(appCtx, updated, HudNavConfig.PROFILE_MIRROR_HUD);
        BlackBox.note("HUD 投屏区域已保存: X=" + c[0] + "% Y=" + c[1] + "% " + c[2] + "×" + c[3]
                + "% (HUD=" + updated.heightPct + "%)");
        dismiss(false);
        if (listener != null) {
            listener.onSaved();
        }
    }

    private void resetFullScreen() {
        frameView.setFullScreen();
    }

    private void restoreSavedCrop() {
        HudNavConfig cfg = HudNavConfig.loadForMirrorHud(appCtx);
        if (cfg.hasSavedMirrorCanvas()) {
            frameView.setSavedCrop(cfg.withActiveSavedMirrorCanvas());
        }
    }

    private DisplayMetrics realMetrics() {
        DisplayMetrics dm = new DisplayMetrics();
        DisplayManager mgr = appCtx.getSystemService(DisplayManager.class);
        Display d0 = mgr != null ? mgr.getDisplay(Display.DEFAULT_DISPLAY) : null;
        if (d0 != null) {
            d0.getRealMetrics(dm);
        }
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0) {
            return appCtx.getResources().getDisplayMetrics();
        }
        return dm;
    }

    private int dp(float value) {
        return Math.round(value * themedCtx.getResources().getDisplayMetrics().density);
    }

    @SuppressLint("ViewConstructor")
    private View buildRoot() {
        FrameLayout layout = new FrameLayout(themedCtx) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                    if (event.getAction() == KeyEvent.ACTION_UP) {
                        dismiss(true);
                    }
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        layout.setFocusableInTouchMode(true);
        layout.addView(frameView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Anchor buttons + hint near the top center so the Zeekr persistent bottom HVAC dock
        // never covers the Saved crop / Full screen / Cancel / Save controls.
        LinearLayout topControls = new LinearLayout(themedCtx);
        topControls.setOrientation(LinearLayout.VERTICAL);
        topControls.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout.LayoutParams topParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        topParams.topMargin = dp(48f);
        layout.addView(topControls, topParams);

        LinearLayout bar = new LinearLayout(themedCtx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        topControls.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        HudNavConfig initialCfg = HudNavConfig.loadForMirrorHud(appCtx);
        if (initialCfg.hasSavedMirrorCanvas()) {
            MaterialButton savedBtn = new MaterialButton(themedCtx);
            savedBtn.setText(R.string.hud_mirror_canvas_saved);
            savedBtn.setOnClickListener(v -> restoreSavedCrop());
            bar.addView(savedBtn, buttonParams());
            CamDialogs.paintButton(savedBtn, false);
        }

        MaterialButton fullBtn = new MaterialButton(themedCtx);
        fullBtn.setText(R.string.hud_mirror_canvas_full);
        fullBtn.setOnClickListener(v -> resetFullScreen());
        bar.addView(fullBtn, buttonParams());
        CamDialogs.paintButton(fullBtn, false);

        MaterialButton cancelBtn = new MaterialButton(themedCtx);
        cancelBtn.setText(R.string.action_cancel);
        cancelBtn.setOnClickListener(v -> dismiss(true));
        bar.addView(cancelBtn, buttonParams());
        CamDialogs.paintButton(cancelBtn, false);

        MaterialButton saveBtn = new MaterialButton(themedCtx);
        saveBtn.setText(R.string.action_save);
        saveBtn.setOnClickListener(v -> save());
        bar.addView(saveBtn, buttonParams());
        CamDialogs.paintButton(saveBtn, true);

        TextView hint = new TextView(themedCtx);
        hint.setTextAppearance(R.style.TextAppearance_Cam_Caption);
        hint.setTextColor(ContextCompat.getColor(themedCtx, R.color.status_overlay_text));
        hint.setText(R.string.hud_mirror_canvas_editor_hint);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(20), dp(10), dp(20), dp(10));
        hint.setBackground(pill(LABEL_BG));
        LinearLayout.LayoutParams hintParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintParams.topMargin = dp(10);
        topControls.addView(hint, hintParams);

        return layout;
    }

    private LinearLayout.LayoutParams buttonParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(6);
        lp.rightMargin = dp(6);
        return lp;
    }

    private GradientDrawable pill(int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(10));
        return shape;
    }

    @SuppressLint("ViewConstructor")
    private final class CanvasFrameView extends View {

        private final RectF box = new RectF();
        private final RectF startBox = new RectF();
        private final int[] screenLoc = new int[2];
        private boolean initialized;
        private boolean userModified;
        private boolean forcedFullScreen;
        private int hitMask = HIT_NONE;
        private boolean pinching;
        private float downX;
        private float downY;
        private float pinchStartSpan;
        private float pinchStartFocusX;
        private float pinchStartFocusY;
        private float pinchAnchorX;
        private float pinchAnchorY;

        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint handleFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint handleStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint labelBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Rect textBounds = new Rect();
        private final RectF labelRect = new RectF();

        CanvasFrameView(Context context) {
            super(context);
            int accent = ContextCompat.getColor(context, R.color.energy);
            strokePaint.setColor(accent);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(dp(STROKE_DP));
            handleFill.setColor(Color.WHITE);
            handleStroke.setColor(accent);
            handleStroke.setStyle(Paint.Style.STROKE);
            handleStroke.setStrokeWidth(dp(STROKE_DP));
            labelPaint.setColor(ContextCompat.getColor(context, R.color.status_overlay_text));
            labelPaint.setTextSize(context.getResources().getDimension(R.dimen.text_caption));
            labelBg.setColor(LABEL_BG);
        }

        private int viewW() {
            int w = getWidth();
            return w > 0 ? w : realMetrics().widthPixels;
        }

        private int viewH() {
            int h = getHeight();
            return h > 0 ? h : realMetrics().heightPixels;
        }

        private void readWindowOrigin() {
            screenLoc[0] = 0;
            screenLoc[1] = 0;
            if (isAttachedToWindow()) {
                getLocationOnScreen(screenLoc);
            }
        }

        private void ensureInitialized() {
            int w = viewW();
            int h = viewH();
            if (initialized || w <= 0 || h <= 0) return;
            initialized = true;
            DisplayMetrics rm = realMetrics();
            int realW = Math.max(w, rm.widthPixels);
            int realH = Math.max(h, rm.heightPixels);
            readWindowOrigin();
            HudNavConfig cfg = HudNavConfig.loadForMirrorHud(appCtx);
            HudNavConfig.HudRect r = cfg.canvasToScreenRect(realW, realH);
            float l = Math.max(0f, Math.min(w - 1f, r.left - screenLoc[0]));
            float t = Math.max(0f, Math.min(h - 1f, r.top - screenLoc[1]));
            float rr = Math.max(l + 1f, Math.min(w, (r.left + r.width) - screenLoc[0]));
            float rb = Math.max(t + 1f, Math.min(h, (r.top + r.height) - screenLoc[1]));
            box.set(l, t, rr, rb);
            forcedFullScreen = (cfg.mirrorCanvasWidthPct >= 100 && cfg.mirrorCanvasHeightPct >= 100);
        }

        void setFullScreen() {
            int w = viewW();
            int h = viewH();
            initialized = true;
            userModified = true;
            forcedFullScreen = true;
            box.set(0f, 0f, w, h);
            invalidate();
            pushLivePreview();
        }

        void setSavedCrop(HudNavConfig cfg) {
            int w = viewW();
            int h = viewH();
            if (cfg == null || w <= 0 || h <= 0) return;
            DisplayMetrics rm = realMetrics();
            int realW = Math.max(w, rm.widthPixels);
            int realH = Math.max(h, rm.heightPixels);
            readWindowOrigin();
            HudNavConfig.HudRect r = cfg.canvasToScreenRect(realW, realH);
            float l = Math.max(0f, Math.min(w - 1f, r.left - screenLoc[0]));
            float t = Math.max(0f, Math.min(h - 1f, r.top - screenLoc[1]));
            float rr = Math.max(l + 1f, Math.min(w, (r.left + r.width) - screenLoc[0]));
            float rb = Math.max(t + 1f, Math.min(h, (r.top + r.height) - screenLoc[1]));
            initialized = true;
            userModified = true;
            forcedFullScreen = false;
            box.set(l, t, rr, rb);
            invalidate();
            pushLivePreview();
        }

        int[] currentCanvasPct() {
            ensureInitialized();
            if (forcedFullScreen) {
                return new int[]{
                        HudNavConfig.DEFAULT_MIRROR_CANVAS_X_PCT,
                        HudNavConfig.DEFAULT_MIRROR_CANVAS_Y_PCT,
                        HudNavConfig.DEFAULT_MIRROR_CANVAS_WIDTH_PCT,
                        HudNavConfig.DEFAULT_MIRROR_CANVAS_HEIGHT_PCT
                };
            }
            DisplayMetrics rm = realMetrics();
            int realW = Math.max(viewW(), rm.widthPixels);
            int realH = Math.max(viewH(), rm.heightPixels);
            readWindowOrigin();
            int physLeft = Math.max(0, Math.min(realW - 1, Math.round(box.left) + screenLoc[0]));
            int physTop = Math.max(0, Math.min(realH - 1, Math.round(box.top) + screenLoc[1]));
            int physW = Math.max(1, Math.min(realW - physLeft, Math.round(box.width())));
            int physH = Math.max(1, Math.min(realH - physTop, Math.round(box.height())));
            return HudNavConfig.screenRectToCanvas(realW, realH, physLeft, physTop, physW, physH);
        }

        private void pushLivePreview() {
            int[] c = currentCanvasPct();
            HudNavServer.previewMirrorCanvas(appCtx, c[0], c[1], c[2], c[3]);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (!userModified) {
                initialized = false;
            }
            ensureInitialized();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            ensureInitialized();
            canvas.save();
            canvas.clipOutRect(box);
            canvas.drawColor(DIM);
            canvas.restore();

            canvas.drawRect(box, strokePaint);

            float cx = box.centerX();
            float cy = box.centerY();
            float r = dp(HANDLE_RADIUS_DP);
            float[] xs = {box.left, cx, box.right};
            float[] ys = {box.top, cy, box.bottom};
            for (float hx : xs) {
                for (float hy : ys) {
                    if (hx == cx && hy == cy) continue;
                    canvas.drawCircle(hx, hy, r, handleFill);
                    canvas.drawCircle(hx, hy, r, handleStroke);
                }
            }

            int[] c = currentCanvasPct();
            String badge = String.format(Locale.US, "%d%% × %d%%  (X %d%% · Y %d%%)", c[2], c[3], c[0], c[1]);
            labelPaint.getTextBounds(badge, 0, badge.length(), textBounds);
            float padH = dp(14);
            float padV = dp(8);
            float lw = textBounds.width() + 2 * padH;
            float lh = -labelPaint.ascent() + labelPaint.descent() + 2 * padV;
            float inset = dp(HANDLE_RADIUS_DP) + dp(8);
            float lx = Math.max(inset, Math.min(viewW() - lw - inset, box.left + inset));
            float ly = Math.max(inset, Math.min(viewH() - lh - inset, box.top + inset));
            labelRect.set(lx, ly, lx + lw, ly + lh);
            canvas.drawRoundRect(labelRect, dp(10), dp(10), labelBg);
            canvas.drawText(badge, lx + padH, ly + padV - labelPaint.ascent(), labelPaint);
        }

        private int hitTest(float x, float y) {
            float reach = dp(REACH_DP);
            boolean nearL = Math.abs(x - box.left) <= reach && y >= box.top - reach && y <= box.bottom + reach;
            boolean nearR = Math.abs(x - box.right) <= reach && y >= box.top - reach && y <= box.bottom + reach;
            boolean nearT = Math.abs(y - box.top) <= reach && x >= box.left - reach && x <= box.right + reach;
            boolean nearB = Math.abs(y - box.bottom) <= reach && x >= box.left - reach && x <= box.right + reach;
            int mask = HIT_NONE;
            if (nearL) mask |= HIT_LEFT;
            else if (nearR) mask |= HIT_RIGHT;
            if (nearT) mask |= HIT_TOP;
            else if (nearB) mask |= HIT_BOTTOM;
            if (mask != HIT_NONE) return mask;
            if (box.contains(x, y)) return HIT_MOVE;
            return HIT_NONE;
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent event) {
            ensureInitialized();
            int w = viewW();
            int h = viewH();
            float minW = w * 0.20f;
            float minH = h * 0.20f;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startBox.set(box);
                    downX = event.getX();
                    downY = event.getY();
                    pinching = false;
                    hitMask = hitTest(downX, downY);
                    return true;

                case MotionEvent.ACTION_POINTER_DOWN:
                    if (event.getPointerCount() == 2) {
                        pinching = true;
                        startBox.set(box);
                        pinchStartSpan = span(event);
                        pinchStartFocusX = (event.getX(0) + event.getX(1)) * 0.5f;
                        pinchStartFocusY = (event.getY(0) + event.getY(1)) * 0.5f;
                        pinchAnchorX = clamp01((pinchStartFocusX - startBox.left) / Math.max(1f, startBox.width()));
                        pinchAnchorY = clamp01((pinchStartFocusY - startBox.top) / Math.max(1f, startBox.height()));
                    }
                    return true;

                case MotionEvent.ACTION_MOVE:
                    if (pinching && event.getPointerCount() >= 2 && pinchStartSpan > 0f) {
                        userModified = true;
                        forcedFullScreen = false;
                        float curSpan = span(event);
                        float scale = curSpan / pinchStartSpan;
                        float focusX = (event.getX(0) + event.getX(1)) * 0.5f;
                        float focusY = (event.getY(0) + event.getY(1)) * 0.5f;
                        float newW = Math.max(minW, Math.min(w, startBox.width() * scale));
                        float newH = Math.max(minH, Math.min(h, startBox.height() * scale));
                        float newL = Math.max(0f, Math.min(w - newW, focusX - pinchAnchorX * newW));
                        float newT = Math.max(0f, Math.min(h - newH, focusY - pinchAnchorY * newH));
                        box.set(newL, newT, newL + newW, newT + newH);
                        invalidate();
                        pushLivePreview();
                    } else if (!pinching && hitMask != HIT_NONE) {
                        userModified = true;
                        forcedFullScreen = false;
                        float dx = event.getX() - downX;
                        float dy = event.getY() - downY;
                        if (hitMask == HIT_MOVE) {
                            float bw = startBox.width();
                            float bh = startBox.height();
                            float nl = Math.max(0f, Math.min(w - bw, startBox.left + dx));
                            float nt = Math.max(0f, Math.min(h - bh, startBox.top + dy));
                            box.set(nl, nt, nl + bw, nt + bh);
                        } else {
                            float l = startBox.left;
                            float t = startBox.top;
                            float r = startBox.right;
                            float b = startBox.bottom;
                            if ((hitMask & HIT_LEFT) != 0) {
                                l = Math.max(0f, Math.min(r - minW, startBox.left + dx));
                            }
                            if ((hitMask & HIT_RIGHT) != 0) {
                                r = Math.min(w, Math.max(l + minW, startBox.right + dx));
                            }
                            if ((hitMask & HIT_TOP) != 0) {
                                t = Math.max(0f, Math.min(b - minH, startBox.top + dy));
                            }
                            if ((hitMask & HIT_BOTTOM) != 0) {
                                b = Math.min(h, Math.max(t + minH, startBox.bottom + dy));
                            }
                            box.set(l, t, r, b);
                        }
                        invalidate();
                        pushLivePreview();
                    }
                    return true;

                case MotionEvent.ACTION_POINTER_UP:
                    if (pinching) {
                        pinching = false;
                        hitMask = HIT_NONE;
                    }
                    return true;

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    pinching = false;
                    hitMask = HIT_NONE;
                    return true;

                default:
                    return super.onTouchEvent(event);
            }
        }

        private float span(MotionEvent event) {
            float dx = event.getX(0) - event.getX(1);
            float dy = event.getY(0) - event.getY(1);
            return (float) Math.sqrt(dx * dx + dy * dy);
        }

        private float clamp01(float v) {
            return Math.max(0f, Math.min(1f, v));
        }
    }
}
