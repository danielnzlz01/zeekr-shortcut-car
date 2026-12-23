/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import android.app.Presentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import java.util.Locale;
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
    static final long VIDEO_SILENCE_MS = 6_000L;

    /** Single active Display 3 Presentation invariant (touched strictly on main thread). */
    private static Presentation activeDisplay3Presentation;

    public interface StatusCallback {
        void onStatus(String message);
    }

    /** Callback delivering a GPU {@link Surface} backed by this window's {@link TextureView} for Display 0 screen mirroring. */
    public interface MirrorSurfaceListener {
        void onMirrorSurfaceReady(Surface surface, int width, int height);
        void onMirrorSurfaceDestroyed();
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

    static final int SIDEVIEW_CUTOUT_MARGIN_PX = 6;

    private final Paint fadePaint = new Paint();
    private final Paint cutoutPaint = new Paint();
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect jpegSrcRect = new Rect();
    private final Rect jpegDstRect = new Rect();
    private final Matrix cropMatrix = new Matrix();

    private Presentation presentation;
    private FrameLayout root;
    private boolean attached;
    private boolean night;
    private boolean sideViewActive;
    private HudNavConfig.HudRect sideViewLeftRect;
    private HudNavConfig.HudRect sideViewRightRect;
    private float sideViewLeftAlpha;
    private float sideViewRightAlpha;
    private boolean hasVideoFrames;
    private boolean hasTelemetry;
    private volatile boolean mirrorMode;
    private volatile boolean radxaClusterMode;
    private volatile float radxaRightTrimFrac;
    private volatile boolean jpegRenderMode;
    private volatile Bitmap activeJpegBitmap;
    private volatile MirrorSurfaceListener mirrorSurfaceListener;
    private volatile Surface mirrorSurface;
    private volatile boolean released;

    private HudNavConfig config = HudNavConfig.defaults();
    private HudNavTelemetry telemetry = HudNavTelemetry.empty();

    private Paint crushPaint;
    private int lastCrushStrength = -1;
    private int lastBrightnessBoostPct = -1;

    private int fadeW;
    private int fadeH;
    private float fadePx;
    private float fadeBottomPx = -1f;
    private Shader[] fadeShaders;

    private final Runnable videoSilenceWatchdog = () -> {
        if (hasVideoFrames) {
            hasVideoFrames = false;
            applyVisibilityAndAlpha();
            invalidate();
            AppLog.i(TAG, "HUD video silence watchdog (" + VIDEO_SILENCE_MS + " ms) -> hiding stale frame");
        }
    };

    private String lastLoggedProjSignature = "";
    private boolean frameBoundsSampledForSource = false;
    private final Runnable sampleFrameBoundsTask = this::sampleFrameBoundsOnMain;

    // Decoder state (touched exclusively on decodeExec)
    private Surface decoderSurface;
    private MediaCodec codec;
    private byte[] cachedCodecConfig;
    private byte[] cachedKeyframeAu;
    private long cachedKeyframePtsUs;
    private Bitmap jpegBackBufferA;
    private Bitmap jpegBackBufferB;
    private boolean jpegUseSlotA = true;
    private volatile int cachedWidth = 800;
    private volatile int cachedHeight = 480;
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
        cutoutPaint.setColor(0xFF000000);
        cutoutPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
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
        // Dismiss Display 3 Presentation FIRST on main thread so no ghost frame lingers while MediaCodec stops.
        mainHandler.post(this::detachOnMain);
        shutdownDecoderAsync();
    }

    /** Synchronously detaches Display 3 Presentation on the main thread before a replacement window attaches. */
    public void detachSync(long timeoutMs) {
        released = true;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachOnMain();
        } else {
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            mainHandler.post(() -> {
                try {
                    detachOnMain();
                } finally {
                    latch.countDown();
                }
            });
            try {
                latch.await(Math.max(100L, timeoutMs), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        shutdownDecoderAsync();
    }

    private void shutdownDecoderAsync() {
        try {
            decodeExec.execute(() -> {
                releaseCodecLocked();
                releaseSurfaceOnlyLocked();
                jpegBackBufferA = null;
                jpegBackBufferB = null;
            });
        } catch (Throwable ignored) {
        }
        decodeExec.shutdown();
    }

    public void updateConfig(HudNavConfig cfg) {
        if (cfg == null) return;
        mainHandler.post(() -> {
            if (released) return;
            this.config = cfg;
            if (lastReportedEnabled == null || lastReportedEnabled != cfg.enabled) {
                lastReportedEnabled = cfg.enabled;
                emitStatus("config enabled=" + cfg.enabled + " crop=" + cfg.cropPreset + " pos=" + cfg.position);
            }
            updateCrushPaint();
            int hudW = getWidth() > 0 ? getWidth() : 1440;
            int hudH = getHeight() > 0 ? getHeight() : 480;
            if (mirrorMode) {
                applyCropTransform();
            } else {
                HudNavConfig.ViewportProjection proj = computeCurrentProjection(hudW, hudH);
                boolean sizeChanged = proj.drawWidth != textureView.getMeasuredWidth()
                        || proj.drawHeight != textureView.getMeasuredHeight();
                if (sizeChanged) {
                    requestLayout();
                } else {
                    applyCropTransform();
                }
            }
            applyVisibilityAndAlpha();
            invalidate();
        });
    }

    public void setRadxaClusterMode(boolean enabled, float rightTrimFrac) {
        this.radxaClusterMode = enabled;
        this.radxaRightTrimFrac = Math.max(0f, Math.min(0.45f, rightTrimFrac));
        mainHandler.post(() -> {
            if (released) return;
            requestLayout();
            applyCropTransform();
            applyVisibilityAndAlpha();
            invalidate();
        });
    }

    public void updateTelemetry(HudNavTelemetry tel) {
        if (tel == null) return;
        mainHandler.post(() -> {
            if (released) return;
            boolean prevCluster = isClusterVideoSource();
            boolean navChanged = this.telemetry.navActive != tel.navActive;
            this.telemetry = tel;
            this.hasTelemetry = true;
            // Live telemetry heartbeats confirm AA projection is still alive even when Waze's
            // VFR encoder sends zero delta frames while parked or stopped at a red light.
            if (hasVideoFrames) {
                armVideoSilenceWatchdogOnMain();
            }
            if (prevCluster != isClusterVideoSource()) {
                frameBoundsSampledForSource = false;
                requestLayout();
                applyCropTransform();
                scheduleFrameBoundsSampleOnMain();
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
                updateCrushPaint();
                applyVisibilityAndAlpha();
                invalidate();
            }
        });
    }

    /**
     * Switches this window into GPU screen-mirror mode (Display 0 {@code MediaProjection} -> Display 3)
     * reusing the exact same {@link HudNavConfig} framing, crop, black-crush, Day/Night brightness boost,
     * and smooth blind-spot cutout fade pipeline.
     */
    public void enableMirrorMode(int srcWidth, int srcHeight, MirrorSurfaceListener listener) {
        this.mirrorMode = true;
        this.mirrorSurfaceListener = listener;
        this.cachedWidth = srcWidth > 0 ? srcWidth : 1920;
        this.cachedHeight = srcHeight > 0 ? srcHeight : 1080;
        mainHandler.post(() -> {
            if (released) return;
            this.hasTelemetry = false;
            requestLayout();
            applyCropTransform();
            applyVisibilityAndAlpha();
            invalidate();
            SurfaceTexture st = textureView.getSurfaceTexture();
            if (st != null && textureView.isAvailable()) {
                deliverMirrorSurfaceOnMain(st, cachedWidth, cachedHeight);
            }
        });
    }

    private void deliverMirrorSurfaceOnMain(SurfaceTexture st, int srcW, int srcH) {
        releaseMirrorSurfaceOnly();
        try {
            st.setDefaultBufferSize(Math.max(1, srcW), Math.max(1, srcH));
        } catch (Throwable ignored) {
        }
        Surface s = new Surface(st);
        mirrorSurface = s;
        MirrorSurfaceListener cb = mirrorSurfaceListener;
        if (cb != null) {
            cb.onMirrorSurfaceReady(s, Math.max(1, srcW), Math.max(1, srcH));
        }
    }

    private void releaseMirrorSurfaceOnly() {
        Surface old = mirrorSurface;
        mirrorSurface = null;
        if (old != null) {
            try {
                old.release();
            } catch (Throwable ignored) {
            }
        }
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

    public void setSideViewCutoutBounds(HudNavConfig.HudRect left, HudNavConfig.HudRect right) {
        setSideViewCutoutBounds(left, left != null ? 1f : 0f, right, right != null ? 1f : 0f);
    }

    public void setSideViewCutoutBounds(
            HudNavConfig.HudRect left,
            float leftAlpha,
            HudNavConfig.HudRect right,
            float rightAlpha
    ) {
        float la = left != null ? Math.max(0f, Math.min(1f, leftAlpha)) : 0f;
        float ra = right != null ? Math.max(0f, Math.min(1f, rightAlpha)) : 0f;
        HudNavConfig.HudRect normLeft = la > 0f ? left : null;
        HudNavConfig.HudRect normRight = ra > 0f ? right : null;
        Runnable apply = () -> {
            if (released) return;
            boolean changed = !rectsEqual(this.sideViewLeftRect, normLeft)
                    || !rectsEqual(this.sideViewRightRect, normRight)
                    || computeCutoutAlphaByte(this.sideViewLeftAlpha) != computeCutoutAlphaByte(la)
                    || computeCutoutAlphaByte(this.sideViewRightAlpha) != computeCutoutAlphaByte(ra);
            this.sideViewLeftRect = normLeft;
            this.sideViewRightRect = normRight;
            this.sideViewLeftAlpha = la;
            this.sideViewRightAlpha = ra;
            this.sideViewActive = (normLeft != null || normRight != null);
            if (changed) {
                invalidate();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply.run();
        } else {
            mainHandler.post(apply);
        }
    }

    /** Converts a normalized {@code 0..1} blind-spot fade alpha into a clamped {@code 0..255} byte. */
    static int computeCutoutAlphaByte(float alpha) {
        if (Float.isNaN(alpha) || alpha <= 0f) return 0;
        if (alpha >= 1f) return 255;
        return Math.round(alpha * 255f);
    }

    private static boolean rectsEqual(HudNavConfig.HudRect a, HudNavConfig.HudRect b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.left == b.left && a.top == b.top && a.width == b.width && a.height == b.height;
    }

    private void armVideoSilenceWatchdogOnMain() {
        mainHandler.removeCallbacks(videoSilenceWatchdog);
        if (!released) {
            mainHandler.postDelayed(videoSilenceWatchdog, VIDEO_SILENCE_MS);
        }
    }

    private void scheduleFrameBoundsSampleOnMain() {
        mainHandler.removeCallbacks(sampleFrameBoundsTask);
        if (!released && !frameBoundsSampledForSource) {
            mainHandler.postDelayed(sampleFrameBoundsTask, 1_200L);
        }
    }

    /** Package-private helper for unit tests verifying video-silence watchdog & single-Presentation invariant. */
    boolean hasVideoFramesForTest() {
        return hasVideoFrames;
    }

    void triggerVideoFrameReceivedForTest() {
        hasVideoFrames = true;
        armVideoSilenceWatchdogOnMain();
    }

    static Presentation activeDisplay3PresentationForTest() {
        return activeDisplay3Presentation;
    }

    static void setActiveDisplay3PresentationForTest(Presentation p) {
        activeDisplay3Presentation = p;
    }

    /**
     * Feeds an independent JPEG frame (e.g. from Radxa {@code RXFD} JPEG mode) decoded on
     * {@link #decodeExec} with double-buffered {@code inBitmap} reuse so GC stays flat, then
     * rendered through the exact same black-crush, Day/Night boost, edge-fade, blind-spot cutout,
     * and OpenZeekr BT HUD geometry pipeline.
     */
    public void onJpegFrame(byte[] jpegBytes, int offset, int length) {
        if (released || jpegBytes == null || length <= 0
                || offset < 0 || offset + length > jpegBytes.length) {
            return;
        }
        final byte[] copy = new byte[length];
        System.arraycopy(jpegBytes, offset, copy, 0, length);
        decodeExec.execute(() -> {
            if (released) return;
            if (!jpegRenderMode) {
                jpegRenderMode = true;
                // Release hardware H.264 codec immediately and hide TextureView so no frozen
                // H.264 frame can bleed underneath or linger during live H.264 -> JPEG switch.
                releaseCodecLocked();
                cachedKeyframeAu = null;
                reportedFirstFrame = false;
                mainHandler.post(() -> {
                    if (released) return;
                    textureView.setVisibility(View.INVISIBLE);
                    invalidate();
                });
            }

            Bitmap reusable = jpegUseSlotA ? jpegBackBufferA : jpegBackBufferB;
            if (reusable != null && (reusable == activeJpegBitmap || reusable.isRecycled())) {
                reusable = jpegUseSlotA ? jpegBackBufferB : jpegBackBufferA;
                if (reusable == activeJpegBitmap || (reusable != null && reusable.isRecycled())) {
                    reusable = null;
                }
            }

            Bitmap decoded = decodeJpegWithReuse(copy, reusable);
            if (decoded == null) {
                return;
            }
            if (jpegUseSlotA) {
                jpegBackBufferA = decoded;
            } else {
                jpegBackBufferB = decoded;
            }
            jpegUseSlotA = !jpegUseSlotA;

            final int w = decoded.getWidth();
            final int h = decoded.getHeight();
            final boolean dimChanged = (w > 0 && h > 0 && (cachedWidth != w || cachedHeight != h));
            if (w > 0 && h > 0) {
                cachedWidth = w;
                cachedHeight = h;
            }
            final Bitmap front = decoded;
            mainHandler.post(() -> {
                if (released || !jpegRenderMode) return;
                activeJpegBitmap = front;
                if (dimChanged) {
                    requestLayout();
                    applyCropTransform();
                }
                if (!hasVideoFrames) {
                    hasVideoFrames = true;
                    applyVisibilityAndAlpha();
                }
                armVideoSilenceWatchdogOnMain();
                invalidate();
            });
        });
    }

    private static Bitmap decodeJpegWithReuse(byte[] bytes, Bitmap reusable) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inMutable = true;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        opts.inSampleSize = 1;
        if (reusable != null) {
            opts.inBitmap = reusable;
            try {
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            } catch (IllegalArgumentException ignored) {
                opts.inBitmap = null;
            }
        }
        try {
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        } catch (Throwable t) {
            AppLog.w(TAG, "HUD JPEG decode failed: " + t.getMessage());
            return null;
        }
    }

    /** Feeds H.264 SPS/PPS codec config received from OpenZeekr or Radxa. */
    public void onVideoConfig(int width, int height, byte[] spsPps) {
        if (released || spsPps == null || spsPps.length == 0) return;
        final int w = width > 0 ? width : 800;
        final int h = height > 0 ? height : 480;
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
            boolean switchedFromJpeg = jpegRenderMode;
            if (switchedFromJpeg) {
                jpegRenderMode = false;
                reportedFirstFrame = false;
                cachedKeyframeAu = null;
            }
            boolean dimChanged = (cachedWidth != w || cachedHeight != h);
            cachedWidth = w;
            cachedHeight = h;
            cachedCodecConfig = copy;
            if (dimChanged || switchedFromJpeg) {
                if (dimChanged) {
                    cachedKeyframeAu = null;
                }
                mainHandler.post(() -> {
                    if (released) return;
                    if (switchedFromJpeg) {
                        activeJpegBitmap = null;
                        textureView.setVisibility(View.VISIBLE);
                    }
                    frameBoundsSampledForSource = false;
                    requestLayout();
                    applyCropTransform();
                    applyVisibilityAndAlpha();
                    scheduleFrameBoundsSampleOnMain();
                    invalidate();
                });
            }
            emitStatus("video config rx " + w + "x" + h + " (" + copy.length + "B)");
            if (decoderSurface != null && decoderSurface.isValid()) {
                configureDecoderLocked();
            }
        });
    }

    /** Feeds an encoded H.264 access unit received from OpenZeekr or Radxa. */
    public void onVideoFrame(long ptsUs, byte[] au) {
        if (released || au == null || au.length == 0) return;
        final byte[] copy = au.clone();
        decodeExec.execute(() -> {
            if (released) return;
            if (jpegRenderMode) {
                jpegRenderMode = false;
                reportedFirstFrame = false;
                mainHandler.post(() -> {
                    if (released) return;
                    activeJpegBitmap = null;
                    textureView.setVisibility(View.VISIBLE);
                    requestLayout();
                    applyCropTransform();
                    applyVisibilityAndAlpha();
                    invalidate();
                });
            }
            int startOff = findAnnexBStartOffset(copy);
            if (startOff < 0) return;
            int len = copy.length - startOff;
            boolean isSync = containsIdrOrSps(copy);
            // Always cache the newest keyframe even before SurfaceTexture / MediaCodec is ready
            // so Display 3 decodes its first frame immediately on attach instead of waiting for
            // Gearhead's next infrequent cluster IDR frame.
            if (isSync) {
                if (startOff == 0) {
                    cachedKeyframeAu = copy;
                } else {
                    byte[] trimmed = new byte[len];
                    System.arraycopy(copy, startOff, trimmed, 0, len);
                    cachedKeyframeAu = trimmed;
                }
                cachedKeyframePtsUs = Math.max(0L, ptsUs);
            }
            if (codec == null) {
                if (decoderSurface != null && decoderSurface.isValid() && cachedCodecConfig != null) {
                    configureDecoderLocked();
                } else {
                    return;
                }
            }
            if (codec == null) return;
            if (awaitingSyncFrame) {
                if (!isSync) {
                    return;
                }
                awaitingSyncFrame = false;
                emitStatus("keyframe rx (" + len + "B) -> decoding");
            }
            feedAuLocked(copy, startOff, len, Math.max(0L, ptsUs));
        });
    }

    private void feedAuLocked(byte[] data, int startOff, int len, long ptsUs) {
        MediaCodec c = codec;
        if (c == null || data == null || len <= 0) return;
        try {
            int inIdx = c.dequeueInputBuffer(8_000);
            if (inIdx >= 0) {
                ByteBuffer inBuf = c.getInputBuffer(inIdx);
                if (inBuf != null && inBuf.capacity() >= len) {
                    inBuf.clear();
                    inBuf.put(data, startOff, len);
                    c.queueInputBuffer(inIdx, 0, len, ptsUs, 0);
                } else {
                    c.queueInputBuffer(inIdx, 0, 0, ptsUs, 0);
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
    }

    // ------------------------------------------------------------------ SurfaceTextureListener

    @Override
    public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width, int height) {
        applyCropTransform();
        emitStatus("surface ready " + width + "x" + height);
        if (mirrorMode) {
            deliverMirrorSurfaceOnMain(surface, cachedWidth, cachedHeight);
            return;
        }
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
        if (mirrorMode) {
            try {
                surface.setDefaultBufferSize(Math.max(1, cachedWidth), Math.max(1, cachedHeight));
            } catch (Throwable ignored) {
            }
        }
        applyCropTransform();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
        if (mirrorMode) {
            MirrorSurfaceListener cb = mirrorSurfaceListener;
            if (cb != null) {
                cb.onMirrorSurfaceDestroyed();
            }
            releaseMirrorSurfaceOnly();
        }
        decodeExec.execute(() -> {
            releaseCodecLocked();
            releaseSurfaceOnlyLocked();
        });
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {
        if (jpegRenderMode) {
            return;
        }
        if (!hasVideoFrames) {
            hasVideoFrames = true;
            applyVisibilityAndAlpha();
        }
        if (!mirrorMode) {
            armVideoSilenceWatchdogOnMain();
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
            // Replay cached IDR keyframe immediately if one arrived before SurfaceTexture was ready.
            if (cachedKeyframeAu != null && cachedKeyframeAu.length > 0) {
                awaitingSyncFrame = false;
                emitStatus("replaying cached keyframe (" + cachedKeyframeAu.length + "B)");
                feedAuLocked(cachedKeyframeAu, 0, cachedKeyframeAu.length, cachedKeyframePtsUs);
            }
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
        boolean decodedAny = false;
        for (int i = 0; i < 8; i++) {
            int outIdx = c.dequeueOutputBuffer(info, 0);
            if (outIdx >= 0) {
                c.releaseOutputBuffer(outIdx, true);
                decodedAny = true;
                if (!reportedFirstFrame) {
                    reportedFirstFrame = true;
                    emitStatus("first video frame decoded -> Display " + display.getDisplayId());
                    // Break any SurfaceTexture updateTexImage chicken-and-egg: reveal the map
                    // panel on the main thread the instant the first frame renders to the Surface.
                    mainHandler.post(() -> {
                        if (released) return;
                        if (!hasVideoFrames) {
                            hasVideoFrames = true;
                            applyVisibilityAndAlpha();
                        }
                        armVideoSilenceWatchdogOnMain();
                        scheduleFrameBoundsSampleOnMain();
                        invalidate();
                    });
                }
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = c.getOutputFormat();
                int[] dims = extractVisibleDimensions(f, cachedWidth, cachedHeight);
                int w = dims[0];
                int h = dims[1];
                int rawW = f.containsKey(MediaFormat.KEY_WIDTH) ? f.getInteger(MediaFormat.KEY_WIDTH) : w;
                int rawH = f.containsKey(MediaFormat.KEY_HEIGHT) ? f.getInteger(MediaFormat.KEY_HEIGHT) : h;
                if (w > 0 && h > 0) {
                    boolean changed = (cachedWidth != w || cachedHeight != h);
                    cachedWidth = w;
                    cachedHeight = h;
                    emitStatus("format " + w + "x" + h
                            + ((rawW != w || rawH != h) ? " (raw " + rawW + "x" + rawH + ")" : ""));
                    mainHandler.post(() -> {
                        if (released) return;
                        if (changed) {
                            requestLayout();
                        }
                        applyCropTransform();
                        scheduleFrameBoundsSampleOnMain();
                    });
                }
            } else {
                break;
            }
        }
        if (decodedAny && reportedFirstFrame) {
            mainHandler.post(() -> {
                if (!released) {
                    if (!hasVideoFrames) {
                        hasVideoFrames = true;
                        applyVisibilityAndAlpha();
                        invalidate();
                    }
                    armVideoSilenceWatchdogOnMain();
                }
            });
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

    /** Dismisses any lingering prior Display 3 Presentation so two Waze HUD maps can never stack. */
    static void dismissLingeringPresentationOnMain() {
        Presentation stale = activeDisplay3Presentation;
        activeDisplay3Presentation = null;
        if (stale != null) {
            try {
                Window sw = stale.getWindow();
                if (sw != null) {
                    WindowManager.LayoutParams a = sw.getAttributes();
                    a.alpha = 0f;
                    sw.setAttributes(a);
                }
            } catch (Throwable ignored) {
            }
            try {
                stale.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    private void attachOnMain() {
        if (released || isAttached()) return;
        dismissLingeringPresentationOnMain();
        Throwable lastErr = null;
        // Keep HudNavWindow on default Presentation (TYPE_PRIVATE_PRESENTATION) first so
        // SideViewHudWindow (TYPE_APPLICATION_OVERLAY) ALWAYS renders strictly in front of Waze HUD.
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
                activeDisplay3Presentation = p;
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
                    if (activeDisplay3Presentation == p) {
                        activeDisplay3Presentation = null;
                    }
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
        mainHandler.removeCallbacks(videoSilenceWatchdog);
        mainHandler.removeCallbacks(sampleFrameBoundsTask);
        releaseMirrorSurfaceOnly();
        Presentation p = presentation;
        FrameLayout frame = root;
        presentation = null;
        root = null;
        attached = false;
        hasVideoFrames = false;
        activeJpegBitmap = null;
        if (p != null) {
            if (activeDisplay3Presentation == p) {
                activeDisplay3Presentation = null;
            }
            try {
                Window w = p.getWindow();
                if (w != null) {
                    WindowManager.LayoutParams a = w.getAttributes();
                    a.alpha = 0f;
                    w.setAttributes(a);
                }
            } catch (Throwable ignored) {
            }
        }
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
        if (!mirrorMode && !radxaClusterMode && !config.enabled) return false;
        // SideViewHudWindow now projects strictly in front of HudNavWindow on Display 3,
        // so keep the Waze map live underneath rather than hiding it during turn signals.
        return hasVideoFrames;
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
        } else if (!jpegRenderMode && (config.enabled || mirrorMode || radxaClusterMode) && !textureView.isAvailable()) {
            attrs.alpha = 0.01f;
        } else {
            attrs.alpha = 0f;
        }
        window.setAttributes(attrs);
    }

    private void updateCrushPaint() {
        int boost = config.effectiveBrightnessBoostPct(night);
        if (config.blackCrush == lastCrushStrength && boost == lastBrightnessBoostPct) {
            return;
        }
        lastCrushStrength = config.blackCrush;
        lastBrightnessBoostPct = boost;
        if (config.blackCrush <= 0 && boost <= 100) {
            crushPaint = null;
        } else {
            Paint p = new Paint();
            p.setColorFilter(new ColorMatrixColorFilter(
                    new ColorMatrix(HudNavConfig.buildBlackCrushMatrix(
                            config.blackCrush, boost))));
            crushPaint = p;
        }
    }

    private boolean isClusterVideoSource() {
        if (mirrorMode) {
            return false;
        }
        if (radxaClusterMode) {
            return true;
        }
        if (hasTelemetry) {
            return telemetry.isFromCluster();
        }
        return (cachedWidth <= 960 && cachedHeight <= 600)
                || (cachedWidth >= 1200 && cachedHeight >= 700 && cachedHeight <= 768);
    }

    /**
     * Reads visible video dimensions from a {@link MediaFormat}, preferring the H.264 crop rect
     * ({@code crop-right - crop-left + 1} x {@code crop-bottom - crop-top + 1}) so Qualcomm
     * 32-aligned slice heights (e.g. {@code 736} for {@code 720p}) never corrupt crop math.
     */
    static int[] extractVisibleDimensions(MediaFormat f, int fallbackW, int fallbackH) {
        if (f == null) return new int[]{fallbackW, fallbackH};
        int w = fallbackW;
        int h = fallbackH;
        if (f.containsKey("crop-left") && f.containsKey("crop-right")) {
            int cw = f.getInteger("crop-right") - f.getInteger("crop-left") + 1;
            if (cw > 0) w = cw;
        } else if (f.containsKey(MediaFormat.KEY_WIDTH)) {
            int kw = f.getInteger(MediaFormat.KEY_WIDTH);
            if (kw > 0) w = kw;
        }
        if (f.containsKey("crop-top") && f.containsKey("crop-bottom")) {
            int ch = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1;
            if (ch > 0) h = ch;
        } else if (f.containsKey(MediaFormat.KEY_HEIGHT)) {
            int kh = f.getInteger(MediaFormat.KEY_HEIGHT);
            if (kh > 0) h = kh;
        }
        return new int[]{w, h};
    }

    /**
     * Pure helper measuring the non-black pixel bounding box of a raw decoded video frame so
     * diagnostics can verify whether Gearhead/Waze filled the active strip or added side bars.
     */
    static String measureActiveFrameBounds(int[] pixels, int w, int h) {
        if (pixels == null || w <= 0 || h <= 0 || pixels.length < w * h) {
            return "invalid";
        }
        int minX = w;
        int maxX = -1;
        int minY = h;
        int maxY = -1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int argb = pixels[row + x];
                int r = (argb >> 16) & 0xFF;
                int g = (argb >> 8) & 0xFF;
                int b = argb & 0xFF;
                if (r >= 12 || g >= 12 || b >= 12) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        if (maxX < minX || maxY < minY) {
            return "empty";
        }
        int x0Pct = Math.round((minX * 100f) / w);
        int x1Pct = Math.round(((maxX + 1) * 100f) / w);
        int y0Pct = Math.round((minY * 100f) / h);
        int y1Pct = Math.round(((maxY + 1) * 100f) / h);
        return String.format(Locale.US, "x=%d..%d%% y=%d..%d%% (%dx%d)", x0Pct, x1Pct, y0Pct, y1Pct, w, h);
    }

    private void sampleFrameBoundsOnMain() {
        if (released || frameBoundsSampledForSource || !hasVideoFrames || !textureView.isAvailable()) {
            return;
        }
        Bitmap bmp = null;
        try {
            final int sw = 160;
            final int sh = 90;
            bmp = textureView.getBitmap(sw, sh);
            if (bmp == null) return;
            int bw = bmp.getWidth();
            int bh = bmp.getHeight();
            int[] px = new int[bw * bh];
            bmp.getPixels(px, 0, bw, 0, 0, bw, bh);
            frameBoundsSampledForSource = true;
            String src = isClusterVideoSource() ? "cluster" : "main";
            emitStatus("frame bounds [" + src + " " + cachedWidth + "x" + cachedHeight + "] "
                    + measureActiveFrameBounds(px, bw, bh));
        } catch (Throwable ignored) {
        } finally {
            if (bmp != null) {
                try {
                    bmp.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private HudNavConfig.ViewportProjection computeProjectionForPanel(int panelW, int panelH) {
        if (mirrorMode) {
            return config.computeMirrorViewportProjection(cachedWidth, cachedHeight, panelW, panelH);
        }
        return config.computeViewportProjection(
                isClusterVideoSource(),
                cachedWidth,
                cachedHeight,
                panelW,
                panelH,
                radxaClusterMode ? radxaRightTrimFrac : 0f
        );
    }

    private HudNavConfig.ViewportProjection computeCurrentProjection(int hudW, int hudH) {
        if (mirrorMode) {
            return config.computeMirrorViewportProjection(cachedWidth, cachedHeight, hudW, hudH);
        }
        HudNavConfig.HudRect panel = config.computeHudRect(hudW, hudH);
        return computeProjectionForPanel(panel.width, panel.height);
    }

    private void applyCropTransform() {
        int tw = textureView.getWidth();
        int th = textureView.getHeight();
        if (tw <= 0 || th <= 0) return;
        int hudW = getWidth() > 0 ? getWidth() : 1440;
        int hudH = getHeight() > 0 ? getHeight() : 480;
        boolean cluster = isClusterVideoSource();
        HudNavConfig.HudRect panel = mirrorMode
                ? new HudNavConfig.HudRect(0, 0, hudW, hudH)
                : config.computeHudRect(hudW, hudH);
        HudNavConfig.ViewportProjection proj = computeProjectionForPanel(panel.width, panel.height);
        HudNavConfig.CropRectF crop = proj.sourceCrop;
        if (mirrorMode) {
            // In mirrorMode, TextureView stays fixed at full HUD size with identity transform;
            // drawTextureChild applies the exact 1:1 sub-rect crop & scale directly on Canvas so
            // VirtualDisplay never suffers TextureView resize / setDefaultBufferSize clipping.
            cropMatrix.reset();
            textureView.setTransform(cropMatrix);
        } else {
            float sx = 1f / crop.width();
            float sy = 1f / crop.height();
            cropMatrix.reset();
            cropMatrix.setScale(sx, sy);
            cropMatrix.postTranslate(-crop.left * tw * sx, -crop.top * th * sy);
            textureView.setTransform(cropMatrix);
        }

        String sig = String.format(Locale.US,
                "proj src=%s %dx%d panel=%dx%d -> draw=%dx%d (tv=%dx%d) crop=%.2f..%.2f,%.2f..%.2f mH=%d z=%d%% panX=%d%% boost=%d/%d%% canvas=%d,%d/%dx%d%%",
                mirrorMode ? "mirror" : (cluster ? "cluster" : "main"),
                cachedWidth, cachedHeight,
                panel.width, panel.height,
                proj.drawWidth, proj.drawHeight,
                tw, th,
                crop.left, crop.right, crop.top, crop.bottom,
                config.widescreenMarginH, config.mapZoomPct,
                config.mainPanXPct, config.brightnessBoostDayPct, config.brightnessBoostNightPct,
                config.mirrorCanvasXPct, config.mirrorCanvasYPct,
                config.mirrorCanvasWidthPct, config.mirrorCanvasHeightPct);
        if (!sig.equals(lastLoggedProjSignature)) {
            lastLoggedProjSignature = sig;
            emitStatus(sig);
        }
    }

    /**
     * Pure helper computing the exact Canvas {@code [scaleX, scaleY, translateX, translateY]}
     * that maps normalized sub-rect {@code crop} inside a fixed {@code tvW x tvH} TextureView
     * onto a {@code drawW x drawH} HUD panel (applied as {@code canvas.scale(sx, sy)} followed by
     * {@code canvas.translate(tx, ty)}).
     */
    static float[] computeMirrorCanvasTransform(
            float tvW,
            float tvH,
            float drawW,
            float drawH,
            HudNavConfig.CropRectF crop
    ) {
        float safeTvW = Math.max(1f, tvW);
        float safeTvH = Math.max(1f, tvH);
        float cw = crop != null ? Math.max(0.05f, crop.width()) : 1f;
        float ch = crop != null ? Math.max(0.05f, crop.height()) : 1f;
        float left = crop != null ? crop.left : 0f;
        float top = crop != null ? crop.top : 0f;
        float scaleX = drawW / (cw * safeTvW);
        float scaleY = drawH / (ch * safeTvH);
        float tx = -left * safeTvW;
        float ty = -top * safeTvH;
        return new float[]{scaleX, scaleY, tx, ty};
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, heightSpec);
        int measuredW = Math.max(1, getMeasuredWidth());
        int measuredH = Math.max(1, getMeasuredHeight());
        if (mirrorMode) {
            // Keep TextureView at fixed full-HUD dimensions so dragging/resizing the capture box
            // never triggers TextureView.onSizeChanged -> SurfaceTexture.setDefaultBufferSize().
            textureView.measure(
                    MeasureSpec.makeMeasureSpec(measuredW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(measuredH, MeasureSpec.EXACTLY)
            );
            return;
        }
        HudNavConfig.ViewportProjection proj = computeCurrentProjection(measuredW, measuredH);
        textureView.measure(
                MeasureSpec.makeMeasureSpec(Math.max(1, proj.drawWidth), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(Math.max(1, proj.drawHeight), MeasureSpec.EXACTLY)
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
        // Kick HWUI immediately if TextureView hasn't initialized its SurfaceTexture yet.
        if (attached && (config.enabled || mirrorMode || radxaClusterMode) && !textureView.isAvailable()) {
            postInvalidate();
        }
    }

    // ------------------------------------------------------------------ Drawing on Display 3

    @Override
    protected void dispatchDraw(Canvas canvas) {
        if (getWidth() <= 0 || getHeight() <= 0) return;
        if (!shouldRenderNow()) {
            // Keep TextureView surface alive even when hidden so H.264 frames resume instantaneously
            // (never draw TextureView while JPEG mode is active so no stale H.264 frame can bleed through).
            if (!jpegRenderMode && (config.enabled || mirrorMode || radxaClusterMode)
                    && (!textureView.isAvailable() || !hasVideoFrames)) {
                drawChild(canvas, textureView, getDrawingTime());
            }
            return;
        }

        HudNavConfig.HudRect rect = mirrorMode
                ? new HudNavConfig.HudRect(0, 0, getWidth(), getHeight())
                : config.computeHudRect(getWidth(), getHeight());
        if (hasVideoFrames) {
            drawMapPanel(canvas, rect);
        }
    }

    /**
     * Maps a Display 3 blind-spot camera rectangle (expanded by {@code marginPx}) into the local
     * {@code [0..panelW] x [0..panelH]} coordinate space of the drawn Waze map panel.
     * Returns {@code null} when the two rectangles do not intersect.
     */
    static HudNavConfig.HudRect computeLocalCutoutRect(
            HudNavConfig.HudRect displayCutout,
            int panelOriginX,
            int panelOriginY,
            int panelW,
            int panelH,
            int marginPx
    ) {
        if (displayCutout == null || displayCutout.width <= 0 || displayCutout.height <= 0
                || panelW <= 0 || panelH <= 0) {
            return null;
        }
        int m = Math.max(0, marginPx);
        int localLeft = Math.max(0, (displayCutout.left - m) - panelOriginX);
        int localTop = Math.max(0, (displayCutout.top - m) - panelOriginY);
        int localRight = Math.min(panelW, (displayCutout.left + displayCutout.width + m) - panelOriginX);
        int localBottom = Math.min(panelH, (displayCutout.top + displayCutout.height + m) - panelOriginY);
        if (localRight <= localLeft || localBottom <= localTop) {
            return null;
        }
        return new HudNavConfig.HudRect(localLeft, localTop, localRight - localLeft, localBottom - localTop);
    }

    private void drawTextureChild(Canvas canvas, int drawW, int drawH, HudNavConfig.CropRectF crop) {
        if (jpegRenderMode) {
            Bitmap bmp = activeJpegBitmap;
            if (bmp != null && !bmp.isRecycled()) {
                int bw = bmp.getWidth();
                int bh = bmp.getHeight();
                if (bw > 0 && bh > 0) {
                    int sl = crop != null ? Math.max(0, Math.min(bw - 1, Math.round(crop.left * bw))) : 0;
                    int st = crop != null ? Math.max(0, Math.min(bh - 1, Math.round(crop.top * bh))) : 0;
                    int sr = crop != null ? Math.max(sl + 1, Math.min(bw, Math.round(crop.right * bw))) : bw;
                    int sb = crop != null ? Math.max(st + 1, Math.min(bh, Math.round(crop.bottom * bh))) : bh;
                    jpegSrcRect.set(sl, st, sr, sb);
                    jpegDstRect.set(0, 0, drawW, drawH);
                    canvas.drawBitmap(bmp, jpegSrcRect, jpegDstRect, bitmapPaint);
                }
            }
            return;
        }
        if (mirrorMode) {
            int tvW = textureView.getWidth();
            int tvH = textureView.getHeight();
            if (tvW > 0 && tvH > 0 && crop != null) {
                float[] xf = computeMirrorCanvasTransform(tvW, tvH, drawW, drawH, crop);
                int s = canvas.save();
                canvas.scale(xf[0], xf[1]);
                canvas.translate(xf[2], xf[3]);
                drawChild(canvas, textureView, getDrawingTime());
                canvas.restoreToCount(s);
                return;
            }
        }
        drawChild(canvas, textureView, getDrawingTime());
    }

    private void drawMapPanel(Canvas canvas, HudNavConfig.HudRect rect) {
        HudNavConfig.ViewportProjection proj = computeProjectionForPanel(rect.width, rect.height);
        int w = proj.drawWidth;
        int h = proj.drawHeight;
        if (w <= 0 || h <= 0) return;

        int panelOriginX = rect.left + proj.drawLeft;
        int panelOriginY = rect.top + proj.drawTop;
        int leftAlphaByte = computeCutoutAlphaByte(sideViewLeftAlpha);
        int rightAlphaByte = computeCutoutAlphaByte(sideViewRightAlpha);
        HudNavConfig.HudRect leftCut = leftAlphaByte > 0
                ? computeLocalCutoutRect(sideViewLeftRect, panelOriginX, panelOriginY, w, h, SIDEVIEW_CUTOUT_MARGIN_PX)
                : null;
        HudNavConfig.HudRect rightCut = rightAlphaByte > 0
                ? computeLocalCutoutRect(sideViewRightRect, panelOriginX, panelOriginY, w, h, SIDEVIEW_CUTOUT_MARGIN_PX)
                : null;
        boolean hasCutout = (leftCut != null || rightCut != null);

        int outer = canvas.save();
        canvas.translate(panelOriginX, panelOriginY);
        canvas.clipRect(0, 0, w, h);
        // Never draw an opaque Color.BLACK rectangle: keep pure transparent alpha (0x00000000)
        // so there is zero dark/gray box on the AR-HUD backlight in garages or night driving.
        float fade = Math.min(w, h) * (config.edgeFadePct / 100f);
        boolean needsLayer = (fade > 0f) || hasCutout;
        int fadeLayer = needsLayer ? canvas.saveLayer(0f, 0f, w, h, null) : canvas.save();
        if (crushPaint != null) {
            int crushLayer = canvas.saveLayer(0f, 0f, w, h, crushPaint);
            drawTextureChild(canvas, w, h, proj.sourceCrop);
            canvas.restoreToCount(crushLayer);
        } else {
            drawTextureChild(canvas, w, h, proj.sourceCrop);
        }
        if (fade > 0f) {
            eraseEdges(canvas, w, h, fade);
        }
        if (leftCut != null) {
            cutoutPaint.setAlpha(leftAlphaByte);
            canvas.drawRect(leftCut.left, leftCut.top,
                    leftCut.left + leftCut.width, leftCut.top + leftCut.height, cutoutPaint);
        }
        if (rightCut != null) {
            cutoutPaint.setAlpha(rightAlphaByte);
            canvas.drawRect(rightCut.left, rightCut.top,
                    rightCut.left + rightCut.width, rightCut.top + rightCut.height, cutoutPaint);
        }
        canvas.restoreToCount(fadeLayer);
        canvas.restoreToCount(outer);
    }

    /** Bottom edge feathering is kept gentle/off at <=8% so Waze's car arrow & ETA stay vivid. */
    static float computeBottomFadePx(int edgeFadePct, float sideFadePx) {
        if (edgeFadePct <= 8 || sideFadePx <= 0f) return 0f;
        return sideFadePx * 0.35f;
    }

    private void eraseEdges(Canvas canvas, int width, int height, float fade) {
        float bottomFade = computeBottomFadePx(config.edgeFadePct, fade);
        if (fadeShaders == null || fadeW != width || fadeH != height
                || fadePx != fade || fadeBottomPx != bottomFade) {
            int opaque = 0xFF000000;
            int clear = 0x00000000;
            fadeShaders = new Shader[]{
                    new LinearGradient(0f, 0f, fade, 0f, opaque, clear, Shader.TileMode.CLAMP),
                    new LinearGradient(width, 0f, width - fade, 0f, opaque, clear, Shader.TileMode.CLAMP),
                    new LinearGradient(0f, 0f, 0f, fade, opaque, clear, Shader.TileMode.CLAMP),
                    bottomFade > 0f
                            ? new LinearGradient(0f, height, 0f, height - bottomFade, opaque, clear, Shader.TileMode.CLAMP)
                            : null
            };
            fadeW = width;
            fadeH = height;
            fadePx = fade;
            fadeBottomPx = bottomFade;
        }
        fadePaint.setShader(fadeShaders[0]);
        canvas.drawRect(0f, 0f, fade, height, fadePaint);
        fadePaint.setShader(fadeShaders[1]);
        canvas.drawRect(width - fade, 0f, width, height, fadePaint);
        fadePaint.setShader(fadeShaders[2]);
        canvas.drawRect(0f, 0f, width, fade, fadePaint);
        if (bottomFade > 0f && fadeShaders[3] != null) {
            fadePaint.setShader(fadeShaders[3]);
            canvas.drawRect(0f, height - bottomFade, width, height, fadePaint);
        }
        fadePaint.setShader(null);
    }
}
