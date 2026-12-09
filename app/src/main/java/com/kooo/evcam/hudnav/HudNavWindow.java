/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import android.app.Presentation;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;

import com.kooo.evcam.AppLog;
import com.kooo.evcam.blackbox.BlackBox;

import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Transparent Windshield AR-HUD {@link Presentation} on {@code Display 3} ({@code 1440x480}).
 *
 * <p>Decodes OpenZeekr's live Waze H.264 stream on hardware {@link MediaCodec} straight onto a
 * {@link TextureView}, crops to the Waze map pane via GPU {@link Matrix}, crushes Waze Always-Dark
 * map backgrounds to pure {@code #000000} (invisible on HUD glass) via {@link ColorMatrix}, feathers
 * all four edges with {@code DST_OUT}, and renders crisp vector Arrival SoC / ETA &amp; Mexico
 * Fotocívicas / Police pills underneath.</p>
 */
public final class HudNavWindow extends ViewGroup implements TextureView.SurfaceTextureListener {

    private static final String TAG = "HudNavWindow";
    private static final String MIME_AVC = "video/avc";

    public interface StatusCallback {
        void onStatus(String message);
    }

    private final Display display;
    private final TextureView textureView;
    private final StatusCallback statusCallback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService decodeExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hud-nav-decoder");
        t.setDaemon(true);
        return t;
    });

    private final Paint fadePaint = new Paint();
    private final Paint pillBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF pillRect = new RectF();
    private final Matrix cropMatrix = new Matrix();

    private Presentation presentation;
    private FrameLayout root;
    private boolean attached;
    private boolean night;
    private boolean sideViewActive;
    private boolean hasVideoFrames;
    private volatile boolean released;

    private HudNavConfig config = HudNavConfig.defaults();
    private HudNavTelemetry telemetry = HudNavTelemetry.empty();

    private Paint crushPaint;
    private int lastCrushStrength = -1;

    private int fadeW;
    private int fadeH;
    private float fadePx;
    private Shader[] fadeShaders;

    // Decoder state (touched exclusively on decodeExec)
    private Surface decoderSurface;
    private MediaCodec codec;
    private byte[] cachedCodecConfig;
    private int cachedWidth = 1280;
    private int cachedHeight = 720;
    private boolean awaitingSyncFrame = true;
    private boolean reportedFirstFrame = false;
    private boolean reportedLayout = false;
    private Boolean lastReportedEnabled = null;

    public HudNavWindow(Context context, Display display) {
        this(context, display, null);
    }

    public HudNavWindow(Context context, Display display, StatusCallback statusCallback) {
        super(context);
        this.display = display;
        this.statusCallback = statusCallback;
        setBackgroundColor(0);
        setWillNotDraw(false);

        textureView = new TextureView(context);
        textureView.setOpaque(false);
        textureView.setSurfaceTextureListener(this);
        addView(textureView);

        fadePaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));

        pillBgPaint.setStyle(Paint.Style.FILL);
        pillBgPaint.setColor(Color.argb(180, 0, 0, 0));

        pillBorderPaint.setStyle(Paint.Style.STROKE);
        pillBorderPaint.setStrokeWidth(2.5f);

        textPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        textPaint.setTextSize(26f);
        textPaint.setTextAlign(Paint.Align.LEFT);
    }

    private void emitStatus(String msg) {
        StatusCallback cb = statusCallback;
        if (cb != null && msg != null) {
            try {
                cb.onStatus(msg);
            } catch (Throwable ignored) {
            }
        }
    }

    public int displayId() {
        return display.getDisplayId();
    }

    public boolean isAttached() {
        return attached && presentation != null && presentation.isShowing();
    }

    public void attach() {
        mainHandler.post(this::attachOnMain);
    }

    public void detach() {
        released = true;
        decodeExec.execute(this::releaseCodecLocked);
        decodeExec.shutdown();
        try {
            decodeExec.awaitTermination(1500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        mainHandler.post(this::detachOnMain);
    }

    public void updateConfig(HudNavConfig cfg) {
        if (cfg == null) return;
        mainHandler.post(() -> {
            this.config = cfg;
            if (lastReportedEnabled == null || lastReportedEnabled != cfg.enabled) {
                lastReportedEnabled = cfg.enabled;
                emitStatus("config enabled=" + cfg.enabled + " crop=" + cfg.cropPreset + " pos=" + cfg.position);
            }
            updateCrushPaint();
            applyCropTransform();
            requestLayout();
            applyVisibilityAndAlpha();
            invalidate();
        });
    }

    public void updateTelemetry(HudNavTelemetry tel) {
        if (tel == null) return;
        mainHandler.post(() -> {
            boolean srcChanged = this.telemetry.isFromCluster() != tel.isFromCluster();
            boolean navChanged = this.telemetry.navActive != tel.navActive;
            this.telemetry = tel;
            if (srcChanged) {
                applyCropTransform();
            }
            if (navChanged || !hasVideoFrames) {
                applyVisibilityAndAlpha();
            }
            invalidate();
        });
    }

    public void setNight(boolean night) {
        mainHandler.post(() -> {
            if (this.night != night) {
                this.night = night;
                applyVisibilityAndAlpha();
                invalidate();
            }
        });
    }

    public void setSideViewActive(boolean active) {
        mainHandler.post(() -> {
            if (this.sideViewActive != active) {
                this.sideViewActive = active;
                applyVisibilityAndAlpha();
                invalidate();
            }
        });
    }

    /** Feeds H.264 SPS/PPS codec config received from OpenZeekr. */
    public void onVideoConfig(int width, int height, byte[] spsPps) {
        if (released || spsPps == null || spsPps.length == 0) return;
        final int w = width > 0 ? width : 1280;
        final int h = height > 0 ? height : 720;
        final int startOff = findAnnexBStartOffset(spsPps);
        final byte[] copy;
        if (startOff > 0) {
            copy = new byte[spsPps.length - startOff];
            System.arraycopy(spsPps, startOff, copy, 0, copy.length);
        } else {
            copy = spsPps.clone();
        }
        decodeExec.execute(() -> {
            if (released) return;
            cachedWidth = w;
            cachedHeight = h;
            cachedCodecConfig = copy;
            emitStatus("video config rx " + w + "x" + h + " (" + copy.length + "B)");
            if (decoderSurface != null && decoderSurface.isValid()) {
                configureDecoderLocked();
            }
        });
    }

    /** Feeds an encoded H.264 access unit received from OpenZeekr. */
    public void onVideoFrame(long ptsUs, byte[] au) {
        if (released || au == null || au.length == 0) return;
        final byte[] copy = au.clone();
        decodeExec.execute(() -> {
            if (released) return;
            if (codec == null) {
                if (decoderSurface != null && decoderSurface.isValid() && cachedCodecConfig != null) {
                    configureDecoderLocked();
                } else {
                    return;
                }
            }
            if (codec == null) return;
            int startOff = findAnnexBStartOffset(copy);
            if (startOff < 0) return;
            int len = copy.length - startOff;
            if (awaitingSyncFrame) {
                if (!containsIdrOrSps(copy)) {
                    return;
                }
                awaitingSyncFrame = false;
                emitStatus("keyframe rx (" + len + "B) -> decoding");
            }
            try {
                int inIdx = codec.dequeueInputBuffer(8_000);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                    if (inBuf != null && inBuf.capacity() >= len) {
                        inBuf.clear();
                        inBuf.put(copy, startOff, len);
                        codec.queueInputBuffer(inIdx, 0, len, Math.max(0L, ptsUs), 0);
                    } else {
                        codec.queueInputBuffer(inIdx, 0, 0, Math.max(0L, ptsUs), 0);
                    }
                }
                drainDecoderLocked();
            } catch (IllegalStateException e) {
                AppLog.w(TAG, "Decoder state error -> resetting: " + e.getMessage());
                emitStatus("decoder reset: " + e.getMessage());
                releaseCodecLocked();
            } catch (Throwable t) {
                AppLog.w(TAG, "Decoder feed failed: " + t.getMessage());
            }
        });
    }

    // ------------------------------------------------------------------ SurfaceTextureListener

    @Override
    public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width, int height) {
        applyCropTransform();
        emitStatus("surface ready " + width + "x" + height);
        decodeExec.execute(() -> {
            if (released) return;
            releaseSurfaceOnlyLocked();
            decoderSurface = new Surface(surface);
            if (cachedCodecConfig != null) {
                configureDecoderLocked();
            }
        });
    }

    @Override
    public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surface, int width, int height) {
        applyCropTransform();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
        decodeExec.execute(() -> {
            releaseCodecLocked();
            releaseSurfaceOnlyLocked();
        });
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {
        if (!hasVideoFrames) {
            hasVideoFrames = true;
            applyVisibilityAndAlpha();
        }
        invalidate();
    }

    // ------------------------------------------------------------------ Hardware MediaCodec

    private void configureDecoderLocked() {
        releaseCodecLocked();
        if (decoderSurface == null || !decoderSurface.isValid() || cachedCodecConfig == null) {
            return;
        }
        try {
            MediaFormat fmt = MediaFormat.createVideoFormat(MIME_AVC, cachedWidth, cachedHeight);
            MediaCodec c = MediaCodec.createDecoderByType(MIME_AVC);
            c.configure(fmt, decoderSurface, null, 0);
            c.start();
            // Queue raw Annex-B SPS/PPS via BUFFER_FLAG_CODEC_CONFIG (universally accepted by
            // Qualcomm c2.qti.avc.decoder even when SPS+PPS are concatenated in one buffer).
            boolean queuedCsd = false;
            for (int attempt = 0; attempt < 5 && !queuedCsd; attempt++) {
                int inIdx = c.dequeueInputBuffer(50_000);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = c.getInputBuffer(inIdx);
                    if (inBuf != null && inBuf.capacity() >= cachedCodecConfig.length) {
                        inBuf.clear();
                        inBuf.put(cachedCodecConfig);
                        c.queueInputBuffer(inIdx, 0, cachedCodecConfig.length, 0L,
                                MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
                        queuedCsd = true;
                    }
                }
            }
            codec = c;
            awaitingSyncFrame = true;
            AppLog.i(TAG, "HUD H.264 decoder configured " + cachedWidth + "x" + cachedHeight);
            emitStatus("decoder ready " + cachedWidth + "x" + cachedHeight + (queuedCsd ? "" : " (csd-pending)"));
        } catch (Throwable t) {
            AppLog.e(TAG, "HUD H.264 decoder configure failed", t);
            emitStatus("decoder err: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            releaseCodecLocked();
        }
    }

    private void drainDecoderLocked() {
        MediaCodec c = codec;
        if (c == null) return;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        for (int i = 0; i < 8; i++) {
            int outIdx = c.dequeueOutputBuffer(info, 0);
            if (outIdx >= 0) {
                c.releaseOutputBuffer(outIdx, true);
                if (!reportedFirstFrame) {
                    reportedFirstFrame = true;
                    emitStatus("first video frame decoded -> Display " + display.getDisplayId());
                    // Break any SurfaceTexture updateTexImage chicken-and-egg: reveal the map
                    // panel on the main thread the instant the first frame renders to the Surface.
                    mainHandler.post(() -> {
                        if (!hasVideoFrames) {
                            hasVideoFrames = true;
                            applyVisibilityAndAlpha();
                        }
                        invalidate();
                    });
                }
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = c.getOutputFormat();
                int w = f.containsKey(MediaFormat.KEY_WIDTH) ? f.getInteger(MediaFormat.KEY_WIDTH) : cachedWidth;
                int h = f.containsKey(MediaFormat.KEY_HEIGHT) ? f.getInteger(MediaFormat.KEY_HEIGHT) : cachedHeight;
                if (w > 0 && h > 0) {
                    cachedWidth = w;
                    cachedHeight = h;
                    mainHandler.post(this::applyCropTransform);
                }
            } else {
                break;
            }
        }
    }

    private void releaseCodecLocked() {
        MediaCodec c = codec;
        codec = null;
        awaitingSyncFrame = true;
        if (c != null) {
            try {
                c.stop();
            } catch (Throwable ignored) {
            }
            try {
                c.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private void releaseSurfaceOnlyLocked() {
        Surface s = decoderSurface;
        decoderSurface = null;
        if (s != null) {
            try {
                s.release();
            } catch (Throwable ignored) {
            }
        }
    }

    /** Finds the first Annex-B 3-byte or 4-byte start code offset, or -1 if none present. */
    static int findAnnexBStartOffset(byte[] data) {
        if (data == null || data.length < 4) return -1;
        for (int i = 0; i <= data.length - 4; i++) {
            if (data[i] == 0 && data[i + 1] == 0) {
                if (data[i + 2] == 1) return i;
                if (data[i + 2] == 0 && data[i + 3] == 1) return i;
            }
        }
        return -1;
    }

    /** Quick Annex-B NALU scan for IDR (type 5) or SPS (type 7) so decoder starts cleanly. */
    static boolean containsIdrOrSps(byte[] data) {
        if (data == null || data.length < 5) return false;
        for (int i = 0; i < data.length - 4; i++) {
            if (data[i] == 0 && data[i + 1] == 0) {
                int naluIdx = -1;
                if (data[i + 2] == 1) {
                    naluIdx = i + 3;
                } else if (data[i + 2] == 0 && data[i + 3] == 1 && i + 4 < data.length) {
                    naluIdx = i + 4;
                }
                if (naluIdx >= 0 && naluIdx < data.length) {
                    int naluType = data[naluIdx] & 0x1F;
                    if (naluType == 5 || naluType == 7) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ Window & Layout

    private void attachOnMain() {
        if (released || isAttached()) return;
        Throwable lastErr = null;
        // Try default Presentation type first (proven on Zeekr 7X Display 3 by SideViewHudWindow),
        // then fall back to TYPE_APPLICATION_OVERLAY if Application context rejects TYPE_PRESENTATION.
        for (boolean useOverlayType : new boolean[]{false, true}) {
            Presentation p = null;
            FrameLayout frame = null;
            try {
                p = new Presentation(getContext(), display, android.R.style.Theme_Translucent_NoTitleBar);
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
                    if (useOverlayType) {
                        window.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY);
                    }
                    window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                            | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
                    window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                    window.setBackgroundDrawable(new ColorDrawable(0));
                    window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
                }
                presentation = p;
                root = frame;
                attached = true;
                updateCrushPaint();
                applyVisibilityAndAlpha();
                p.show();
                String mode = useOverlayType ? "overlay" : "default";
                BlackBox.note("HUD AR导航窗口已挂载到屏 " + display.getDisplayId() + " (" + mode + ")");
                emitStatus("attached Display " + display.getDisplayId() + " (" + mode + ")");
                return;
            } catch (Throwable t) {
                lastErr = t;
                AppLog.w(TAG, "HUD Presentation attach (" + (useOverlayType ? "overlay" : "default") + ") failed: " + t);
                if (frame != null) {
                    try { frame.removeView(this); } catch (Throwable ignored) {}
                }
                if (p != null) {
                    try { p.dismiss(); } catch (Throwable ignored) {}
                }
                presentation = null;
                root = null;
                attached = false;
            }
        }
        AppLog.e(TAG, "HUD AR nav Presentation attach failed", lastErr);
        emitStatus("attach failed: " + (lastErr != null
                ? lastErr.getClass().getSimpleName() + ": " + lastErr.getMessage() : "unknown"));
        detachOnMain();
    }

    private void detachOnMain() {
        Presentation p = presentation;
        FrameLayout frame = root;
        presentation = null;
        root = null;
        attached = false;
        hasVideoFrames = false;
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
    }

    private boolean shouldRenderNow() {
        if (!config.enabled) return false;
        if (config.onlyWhileNavigating && !telemetry.navActive) return false;
        if (sideViewActive && config.autoFadeOnBlindSpot) return false;
        return hasVideoFrames || hasAnyVectorPill();
    }

    private boolean hasAnyVectorPill() {
        if (config.previewPills && (config.showArrivalPill || config.showCameraAlerts)) {
            return true;
        }
        boolean arr = config.showArrivalPill && (telemetry.hasArrivalSoc() || !telemetry.eta.isEmpty());
        boolean cam = config.showCameraAlerts && telemetry.hasAlert();
        return arr || cam;
    }

    private void applyVisibilityAndAlpha() {
        Presentation p = presentation;
        Window window = p != null ? p.getWindow() : null;
        if (window == null) return;
        WindowManager.LayoutParams attrs = window.getAttributes();
        // Keep a tiny non-zero alpha while TextureView is initializing so Android's HWUI
        // creates the SurfaceTexture and fires onSurfaceTextureAvailable immediately.
        if (shouldRenderNow()) {
            attrs.alpha = config.effectiveAlpha(night);
        } else if (config.enabled && !textureView.isAvailable()) {
            attrs.alpha = 0.01f;
        } else {
            attrs.alpha = 0f;
        }
        window.setAttributes(attrs);
    }

    private void updateCrushPaint() {
        if (config.blackCrush == lastCrushStrength) return;
        lastCrushStrength = config.blackCrush;
        if (config.blackCrush <= 0) {
            crushPaint = null;
        } else {
            Paint p = new Paint();
            p.setColorFilter(new ColorMatrixColorFilter(
                    new ColorMatrix(HudNavConfig.buildBlackCrushMatrix(config.blackCrush))));
            crushPaint = p;
        }
    }

    private void applyCropTransform() {
        int tw = textureView.getWidth();
        int th = textureView.getHeight();
        if (tw <= 0 || th <= 0) return;
        HudNavConfig.CropRectF crop = config.computeSourceCropRect(telemetry.isFromCluster());
        float sx = 1f / crop.width();
        float sy = 1f / crop.height();
        cropMatrix.reset();
        cropMatrix.setScale(sx, sy);
        cropMatrix.postTranslate(-crop.left * tw * sx, -crop.top * th * sy);
        textureView.setTransform(cropMatrix);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, heightSpec);
        HudNavConfig.HudRect rect = config.computeHudRect(getMeasuredWidth(), getMeasuredHeight());
        textureView.measure(
                MeasureSpec.makeMeasureSpec(Math.max(1, rect.width), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(Math.max(1, rect.height), MeasureSpec.EXACTLY)
        );
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        textureView.layout(0, 0, textureView.getMeasuredWidth(), textureView.getMeasuredHeight());
        applyCropTransform();
        if (attached && !reportedLayout && getWidth() > 0 && getHeight() > 0) {
            reportedLayout = true;
            emitStatus("layout " + getWidth() + "x" + getHeight());
        }
    }

    // ------------------------------------------------------------------ Drawing on Display 3

    @Override
    protected void dispatchDraw(Canvas canvas) {
        if (getWidth() <= 0 || getHeight() <= 0) return;
        if (!shouldRenderNow()) {
            // Keep TextureView surface alive even when hidden so frames resume instantaneously.
            if (config.enabled && (!textureView.isAvailable() || !hasVideoFrames)) {
                drawChild(canvas, textureView, getDrawingTime());
            }
            return;
        }

        HudNavConfig.HudRect rect = config.computeHudRect(getWidth(), getHeight());
        if (hasVideoFrames) {
            drawMapPanel(canvas, rect);
        }
        drawTelemetryStrip(canvas, rect);
    }

    private void drawMapPanel(Canvas canvas, HudNavConfig.HudRect rect) {
        int w = rect.width;
        int h = rect.height;
        if (w <= 0 || h <= 0) return;

        int outer = canvas.save();
        canvas.translate(rect.left, rect.top);
        canvas.clipRect(0, 0, w, h);
        // Never draw an opaque Color.BLACK rectangle: keep pure transparent alpha (0x00000000)
        // so there is zero dark/gray box on the AR-HUD backlight in garages or night driving.
        float fade = Math.min(w, h) * (config.edgeFadePct / 100f);
        int fadeLayer = (fade > 0f) ? canvas.saveLayer(0f, 0f, w, h, null) : canvas.save();
        if (crushPaint != null) {
            int crushLayer = canvas.saveLayer(0f, 0f, w, h, crushPaint);
            drawChild(canvas, textureView, getDrawingTime());
            canvas.restoreToCount(crushLayer);
        } else {
            drawChild(canvas, textureView, getDrawingTime());
        }
        if (fade > 0f) {
            eraseEdges(canvas, w, h, fade);
        }
        canvas.restoreToCount(fadeLayer);
        canvas.restoreToCount(outer);
    }

    private void drawTelemetryStrip(Canvas canvas, HudNavConfig.HudRect rect) {
        boolean realArr = telemetry.hasArrivalSoc() || !telemetry.eta.isEmpty();
        boolean realCam = telemetry.hasAlert();
        boolean showArr = config.showArrivalPill && (realArr || config.previewPills);
        boolean showCam = config.showCameraAlerts && (realCam || config.previewPills);
        if (!showArr && !showCam) return;

        String arrText = "";
        int arrColor = Color.rgb(34, 197, 94); // emerald green
        boolean arrUrgent = false;
        if (showArr) {
            if (realArr) {
                StringBuilder sb = new StringBuilder();
                if (telemetry.hasArrivalSoc()) {
                    sb.append("Arr ").append(telemetry.arrSoc).append('%');
                    if (telemetry.lowArr || telemetry.arrSoc <= 10) {
                        arrColor = Color.rgb(255, 69, 58); // red
                        arrUrgent = true;
                    } else if (telemetry.arrSoc <= 20) {
                        arrColor = Color.rgb(255, 179, 0); // amber
                    }
                }
                if (!telemetry.eta.isEmpty()) {
                    if (sb.length() > 0) sb.append(" · ");
                    sb.append(telemetry.eta);
                }
                if (telemetry.remM > 0) {
                    if (sb.length() > 0) sb.append(" · ");
                    sb.append(HudNavTelemetry.formatDist(telemetry.remM));
                }
                arrText = sb.toString();
            } else {
                arrText = "Arr 64% · 14:16 · 6.5 km";
            }
        }

        String camText = "";
        int camColor = Color.rgb(255, 179, 0); // amber
        boolean camUrgent = false;
        if (showCam) {
            if (realCam) {
                camUrgent = telemetry.overspeed;
                String distStr = HudNavTelemetry.formatDist(telemetry.alertDistM);
                if (HudNavTelemetry.ALERT_POLICE.equals(telemetry.alertKind)) {
                    camText = "POLICE · " + distStr;
                    camColor = Color.rgb(56, 189, 248); // sky blue
                } else if (HudNavTelemetry.ALERT_REDLIGHT.equals(telemetry.alertKind)) {
                    camText = "RED LIGHT · " + distStr;
                    camColor = Color.rgb(255, 69, 58); // vivid red
                } else if (HudNavTelemetry.ALERT_AVERAGE.equals(telemetry.alertKind)) {
                    camText = (telemetry.alertSpeed > 0 ? "AVG " + telemetry.alertSpeed : "AVG CAM") + " · " + distStr;
                    camColor = telemetry.overspeed ? Color.rgb(255, 69, 58) : Color.rgb(56, 189, 248);
                } else {
                    camText = (telemetry.alertSpeed > 0 ? "CAM " + telemetry.alertSpeed : "CAM") + " · " + distStr;
                    camColor = telemetry.overspeed ? Color.rgb(255, 69, 58) : Color.rgb(255, 179, 0);
                }
            } else {
                camText = "CAM 80 · 320 m";
            }
        }

        float padX = 16f;
        float pillH = 44f;
        float gap = 14f;
        float arrW = arrText.isEmpty() ? 0f : textPaint.measureText(arrText) + padX * 2f;
        float camW = camText.isEmpty() ? 0f : textPaint.measureText(camText) + padX * 2f;
        float totalW = arrW + camW + (!arrText.isEmpty() && !camText.isEmpty() ? gap : 0f);

        float centerX = rect.left + rect.width / 2f;
        float x = Math.max(12f, Math.min(getWidth() - totalW - 12f, centerX - totalW / 2f));
        // Smart vertical placement: prefer below map, then above map, else tucked inside bottom edge.
        float y;
        if (rect.top + rect.height + pillH + 12f <= getHeight()) {
            y = rect.top + rect.height + 6f;
        } else if (rect.top >= pillH + 12f) {
            y = rect.top - pillH - 6f;
        } else {
            y = Math.max(8f, getHeight() - pillH - 8f);
        }

        if (!camText.isEmpty()) {
            drawPill(canvas, x, y, camW, pillH, camText, camColor, camUrgent);
            x += camW + gap;
        }
        if (!arrText.isEmpty()) {
            drawPill(canvas, x, y, arrW, pillH, arrText, arrColor, arrUrgent);
        }
    }

    private void drawPill(Canvas canvas, float x, float y, float w, float h, String text, int color, boolean urgent) {
        pillRect.set(x, y, x + w, y + h);
        canvas.drawRoundRect(pillRect, h / 2f, h / 2f, pillBgPaint);
        pillBorderPaint.setColor(color);
        pillBorderPaint.setStrokeWidth(urgent ? 3.5f : 2.2f);
        canvas.drawRoundRect(pillRect, h / 2f, h / 2f, pillBorderPaint);

        textPaint.setColor(color);
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baseline = y + (h - (fm.descent - fm.ascent)) / 2f - fm.ascent;
        canvas.drawText(text, x + 16f, baseline, textPaint);
    }

    private void eraseEdges(Canvas canvas, int width, int height, float fade) {
        if (fadeShaders == null || fadeW != width || fadeH != height || fadePx != fade) {
            int opaque = 0xFF000000;
            int clear = 0x00000000;
            fadeShaders = new Shader[]{
                    new LinearGradient(0f, 0f, fade, 0f, opaque, clear, Shader.TileMode.CLAMP),
                    new LinearGradient(width, 0f, width - fade, 0f, opaque, clear, Shader.TileMode.CLAMP),
                    new LinearGradient(0f, 0f, 0f, fade, opaque, clear, Shader.TileMode.CLAMP),
                    new LinearGradient(0f, height, 0f, height - fade, opaque, clear, Shader.TileMode.CLAMP)
            };
            fadeW = width;
            fadeH = height;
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
}
