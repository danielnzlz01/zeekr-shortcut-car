/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.kooo.evcam.AppLog;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.telemetry.Readings;
import com.kooo.evcam.telemetry.Signal;
import com.kooo.evcam.telemetry.Telemetry;

/**
 * Display 3 AR-HUD window coordinator for {@link RadxaHudClient} (Radxa BT HUD) and
 * {@link HudMirrorService} (Mirror HUD).
 *
 * <p>Manages Day/Night telemetry synchronization, blind-spot / reverse camera cutout bounds from
 * {@code SideViewHudWindow}, live Mirror HUD canvas previews, and incoming {@code hud_cfg} JSON
 * syncs from OpenZeekr (including Radxa stream codec and Bluetooth bitrate cap).</p>
 */
public final class HudNavServer {

    private static final String TAG = "HudNavServer";
    private static final String TELEMETRY_USER = "hud_nav";

    private static final Object LOCK = new Object();
    private static volatile HudNavServer instance;
    private static volatile Runnable configAppliedListener;

    private final Context appCtx;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile HudNavWindow radxaWindow;
    private volatile HudNavWindow mirrorWindow;
    private volatile boolean sideViewActive;
    private volatile HudNavConfig.HudRect sideViewLeftRect;
    private volatile HudNavConfig.HudRect sideViewRightRect;
    private volatile float sideViewLeftAlpha;
    private volatile float sideViewRightAlpha;
    private volatile boolean nightMode;
    private volatile boolean telemetryAcquired;

    private final Telemetry.Listener dayNightListener = this::onReadings;

    private HudNavServer(Context appCtx) {
        this.appCtx = appCtx.getApplicationContext();
    }

    public static void install(Application app) {
        if (app == null) return;
        synchronized (LOCK) {
            if (instance != null) return;
            instance = new HudNavServer(app);
        }
    }

    /** Optional main-thread callback notified whenever an external {@code hud_cfg} is applied. */
    public static void setConfigAppliedListener(Runnable listener) {
        configAppliedListener = listener;
    }

    /** Returns the highest-priority active HUD window (Radxa BT HUD > Mirror HUD). */
    private HudNavWindow currentWindow() {
        HudNavWindow w = radxaWindow;
        return w != null ? w : mirrorWindow;
    }

    /**
     * Persists and live-applies a {@link HudNavConfig} received over BT RFCOMM or {@code ntfy}
     * {@code hud_cfg} while using Radxa BT HUD or Mirror HUD.
     */
    public static void applyExternalConfig(Context ctx, HudNavConfig cfg) {
        applyExternalConfig(ctx, cfg, null);
    }

    /**
     * Persists and live-applies a {@link HudNavConfig} to a specific preset profile
     * ({@link HudNavConfig#PROFILE_BT_HUD} or {@link HudNavConfig#PROFILE_MIRROR_HUD}), or routes
     * to whichever HUD window is currently active when {@code profile} is {@code null}.
     */
    public static void applyExternalConfig(Context ctx, HudNavConfig cfg, String profile) {
        if (ctx == null || cfg == null) return;
        HudNavServer srv = instance;
        String target = profile;
        if (target == null && srv != null) {
            if (srv.radxaWindow != null) {
                target = HudNavConfig.PROFILE_BT_HUD;
            } else if (srv.mirrorWindow != null) {
                target = HudNavConfig.PROFILE_MIRROR_HUD;
            }
        }
        if (HudNavConfig.PROFILE_BT_HUD.equals(target)) {
            HudNavConfig.saveForBtHud(ctx, cfg);
            if (srv != null) {
                HudNavWindow rw = srv.radxaWindow;
                if (rw != null) rw.updateConfig(cfg);
            }
        } else if (HudNavConfig.PROFILE_MIRROR_HUD.equals(target)) {
            HudNavConfig.saveForMirrorHud(ctx, cfg);
            if (srv != null) {
                HudNavWindow mw = srv.mirrorWindow;
                if (mw != null) mw.updateConfig(cfg);
            }
        } else {
            HudNavConfig.save(ctx, cfg);
            if (srv != null) {
                HudNavWindow rw = srv.radxaWindow;
                if (rw != null) rw.updateConfig(cfg);
                HudNavWindow mw = srv.mirrorWindow;
                if (mw != null) mw.updateConfig(cfg);
            }
        }
        notifyConfigApplied(srv);
    }

    /**
     * Parses external {@code hud_cfg} JSON using the target profile's currently saved config as
     * fallback so custom Display 0 drag-and-pinch {@code mirrorCanvas*} bounds are preserved
     * and BT HUD / Mirror HUD profiles never overwrite each other.
     *
     * <p>When present in the JSON payload, also syncs {@code radxaCodec} and
     * {@code radxaBitrateKbps} live to {@link RadxaHudClient}.</p>
     */
    public static void applyExternalConfigJson(Context ctx, String json) {
        if (ctx == null || json == null || json.trim().isEmpty()) return;
        String profile = HudNavConfig.extractProfile(json);
        HudNavServer srv = instance;
        if (profile == null && srv != null) {
            if (srv.radxaWindow != null) {
                profile = HudNavConfig.PROFILE_BT_HUD;
            } else if (srv.mirrorWindow != null) {
                profile = HudNavConfig.PROFILE_MIRROR_HUD;
            }
        }
        HudNavConfig existing;
        if (HudNavConfig.PROFILE_BT_HUD.equals(profile)) {
            existing = HudNavConfig.loadForBtHud(ctx);
        } else if (HudNavConfig.PROFILE_MIRROR_HUD.equals(profile)) {
            existing = HudNavConfig.loadForMirrorHud(ctx);
        } else {
            existing = HudNavConfig.load(ctx);
        }
        HudNavConfig merged = HudNavConfig.fromJson(json, existing);
        applyExternalConfig(ctx, merged, profile);

        String radxaCodec = extractRadxaCodec(json);
        Integer radxaBitrate = extractRadxaBitrateKbps(json);
        if (radxaCodec != null) {
            RadxaHudClient.setCodec(ctx, radxaCodec);
        }
        if (radxaBitrate != null) {
            RadxaHudClient.setBitrateKbps(ctx, radxaBitrate);
        }
        if (radxaCodec != null || radxaBitrate != null) {
            notifyConfigApplied(srv);
        }

        StringBuilder note = new StringBuilder();
        note.append("HUD config synced [").append(profile != null ? profile : "default")
                .append("]: pos=").append(merged.posXPct).append(',').append(merged.posYPct)
                .append(" size=").append(merged.widthPct).append('x').append(merged.heightPct)
                .append(" z=").append(merged.mapZoomPct).append("% op=").append(merged.opacityPct)
                .append("% boost=").append(merged.brightnessBoostDayPct).append('/').append(merged.brightnessBoostNightPct)
                .append("% crush=").append(merged.blackCrush)
                .append("% canvas=").append(merged.mirrorCanvasWidthPct).append('x').append(merged.mirrorCanvasHeightPct).append('%');
        if (radxaCodec != null || radxaBitrate != null) {
            note.append(" radxa=").append(radxaCodec != null ? radxaCodec : "-")
                    .append('/').append(radxaBitrate != null ? radxaBitrate + "k" : "-");
        }
        BlackBox.note(note.toString());
    }

    /** Extracts optional {@code "radxaCodec"} string from a {@code hud_cfg} JSON object, or null if absent. */
    static String extractRadxaCodec(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            JsonElement el = JsonParser.parseString(json);
            if (!el.isJsonObject()) return null;
            JsonObject o = el.getAsJsonObject();
            if (o.has("radxaCodec") && o.get("radxaCodec").isJsonPrimitive()) {
                String v = o.get("radxaCodec").getAsString();
                if (v != null && !v.trim().isEmpty()) {
                    return v.trim();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Extracts optional {@code "radxaBitrateKbps"} integer from a {@code hud_cfg} JSON object, or null if absent. */
    static Integer extractRadxaBitrateKbps(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            JsonElement el = JsonParser.parseString(json);
            if (!el.isJsonObject()) return null;
            JsonObject o = el.getAsJsonObject();
            if (o.has("radxaBitrateKbps") && o.get("radxaBitrateKbps").isJsonPrimitive()) {
                return o.get("radxaBitrateKbps").getAsInt();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void notifyConfigApplied(HudNavServer srv) {
        Runnable cb = configAppliedListener;
        if (cb == null) return;
        if (srv != null) {
            srv.mainHandler.post(cb);
        } else {
            new Handler(Looper.getMainLooper()).post(cb);
        }
    }

    /** Live-previews a dragged Display 0 capture canvas on Display 3 (preserving user's HUD display size) without saving yet. */
    public static void previewMirrorCanvas(Context ctx, int xPct, int yPct, int widthPct, int heightPct) {
        if (ctx == null) return;
        HudNavServer srv = instance;
        if (srv == null) return;
        HudNavWindow mw = srv.mirrorWindow;
        if (mw != null) {
            HudNavConfig cur = HudNavConfig.loadForMirrorHud(ctx);
            mw.updateConfig(cur.withMirrorCanvas(xPct, yPct, widthPct, heightPct));
        }
    }

    /** Re-applies the persisted Mirror HUD {@link HudNavConfig} to the active Mirror HUD (e.g. on editor cancel). */
    public static void restoreSavedConfigToMirror(Context ctx) {
        if (ctx == null) return;
        HudNavServer srv = instance;
        if (srv == null) return;
        HudNavWindow mw = srv.mirrorWindow;
        if (mw != null) {
            mw.updateConfig(HudNavConfig.loadForMirrorHud(ctx));
        }
    }

    /** Registers the Experimental HUD Mirror {@link HudNavWindow} for Day/Night, blind-spot fade, and live config. */
    static void registerMirrorWindow(Context ctx, HudNavWindow window) {
        if (window == null) return;
        HudNavServer srv = ensureInstance(ctx);
        if (srv == null) return;
        synchronized (LOCK) {
            srv.mirrorWindow = window;
        }
        srv.acquireDayNightTelemetry();
        window.setNight(srv.nightMode);
        window.setSideViewActive(srv.sideViewActive);
        window.setSideViewCutoutBounds(
                srv.sideViewLeftRect, srv.sideViewLeftAlpha,
                srv.sideViewRightRect, srv.sideViewRightAlpha);
    }

    /** Unregisters the Experimental HUD Mirror {@link HudNavWindow} and releases telemetry if idle. */
    static void unregisterMirrorWindow(HudNavWindow window) {
        HudNavServer srv = instance;
        if (srv == null || window == null) return;
        boolean shouldReleaseTel = false;
        synchronized (LOCK) {
            if (srv.mirrorWindow == window) {
                srv.mirrorWindow = null;
                if (srv.radxaWindow == null) {
                    shouldReleaseTel = true;
                }
            }
        }
        if (shouldReleaseTel) {
            srv.releaseDayNightTelemetry();
        }
    }

    /** Registers the Radxa cluster {@link HudNavWindow} for Day/Night, blind-spot fade, and live BT config. */
    static void registerRadxaWindow(Context ctx, HudNavWindow window) {
        if (window == null) return;
        HudNavServer srv = ensureInstance(ctx);
        if (srv == null) return;
        synchronized (LOCK) {
            srv.radxaWindow = window;
        }
        srv.acquireDayNightTelemetry();
        window.setNight(srv.nightMode);
        window.setSideViewActive(srv.sideViewActive);
        window.setSideViewCutoutBounds(
                srv.sideViewLeftRect, srv.sideViewLeftAlpha,
                srv.sideViewRightRect, srv.sideViewRightAlpha);
    }

    /** Unregisters the Radxa cluster {@link HudNavWindow} and releases telemetry if idle. */
    static void unregisterRadxaWindow(HudNavWindow window) {
        HudNavServer srv = instance;
        if (srv == null || window == null) return;
        boolean shouldReleaseTel = false;
        synchronized (LOCK) {
            if (srv.radxaWindow == window) {
                srv.radxaWindow = null;
                if (srv.mirrorWindow == null) {
                    shouldReleaseTel = true;
                }
            }
        }
        if (shouldReleaseTel) {
            srv.releaseDayNightTelemetry();
        }
    }

    private static HudNavServer ensureInstance(Context ctx) {
        HudNavServer srv = instance;
        if (srv == null && ctx != null) {
            Context app = ctx.getApplicationContext();
            if (app instanceof Application) {
                install((Application) app);
                srv = instance;
            }
        }
        return srv;
    }

    /** Called by {@code SideViewHudWindow} when blind-spot camera visibility on Display 3 changes. */
    public static void onSideViewHudActive(boolean active) {
        HudNavServer srv = instance;
        if (srv == null) return;
        srv.sideViewActive = active;
        if (!active) {
            srv.sideViewLeftRect = null;
            srv.sideViewRightRect = null;
            srv.sideViewLeftAlpha = 0f;
            srv.sideViewRightAlpha = 0f;
        }
        HudNavWindow w = srv.currentWindow();
        if (w != null) {
            w.setSideViewActive(active);
            if (!active) {
                w.setSideViewCutoutBounds(null, 0f, null, 0f);
            }
        }
    }

    /** Backwards-compatible overload defaulting active cutout alphas to full opacity (1.0). */
    public static void onSideViewHudBounds(
            com.kooo.evcam.zeekr.HudPicture.Rect left,
            com.kooo.evcam.zeekr.HudPicture.Rect right
    ) {
        onSideViewHudBounds(left, left != null ? 1f : 0f, right, right != null ? 1f : 0f);
    }

    /**
     * Called by {@code SideViewHudWindow} with exact Display 3 pixel bounds and live fade alpha
     * ({@code 0..1}) for any active left and/or right blind-spot camera panel so {@link HudNavWindow}
     * smoothly cross-fades its transparent cutout in lockstep with {@code SideViewFade}.
     */
    public static void onSideViewHudBounds(
            com.kooo.evcam.zeekr.HudPicture.Rect left,
            float leftAlpha,
            com.kooo.evcam.zeekr.HudPicture.Rect right,
            float rightAlpha
    ) {
        HudNavServer srv = instance;
        if (srv == null) return;
        float la = Math.max(0f, Math.min(1f, leftAlpha));
        float ra = Math.max(0f, Math.min(1f, rightAlpha));
        HudNavConfig.HudRect l = (left != null && left.width > 0 && left.height > 0 && la > 0f)
                ? new HudNavConfig.HudRect(left.left, left.top, left.width, left.height) : null;
        HudNavConfig.HudRect r = (right != null && right.width > 0 && right.height > 0 && ra > 0f)
                ? new HudNavConfig.HudRect(right.left, right.top, right.width, right.height) : null;
        if (l == null) la = 0f;
        if (r == null) ra = 0f;
        srv.sideViewLeftRect = l;
        srv.sideViewRightRect = r;
        srv.sideViewLeftAlpha = la;
        srv.sideViewRightAlpha = ra;
        srv.sideViewActive = (l != null || r != null);
        HudNavWindow w = srv.currentWindow();
        if (w != null) {
            w.setSideViewCutoutBounds(l, la, r, ra);
        }
    }

    static HudNavWindow createWindowOnMainStatic(Context ctx, Display hudDisplay, HudNavWindow.StatusCallback cb) {
        final java.util.concurrent.atomic.AtomicReference<HudNavWindow> ref = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                ref.set(new HudNavWindow(ctx, hudDisplay, cb));
            } catch (Throwable t) {
                AppLog.e(TAG, "Failed to construct HudNavWindow on main thread", t);
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ref.get();
    }

    private void acquireDayNightTelemetry() {
        synchronized (LOCK) {
            if (telemetryAcquired) return;
            telemetryAcquired = true;
        }
        try {
            Telemetry.get().acquire(appCtx, TELEMETRY_USER);
            Telemetry.get().addListener(dayNightListener);
            onReadings(Telemetry.get().readings());
        } catch (Throwable ignored) {
        }
    }

    private void releaseDayNightTelemetry() {
        synchronized (LOCK) {
            if (!telemetryAcquired) return;
            telemetryAcquired = false;
        }
        try {
            Telemetry.get().removeListener(dayNightListener);
            Telemetry.get().release(TELEMETRY_USER);
        } catch (Throwable ignored) {
        }
    }

    private void onReadings(Readings r) {
        if (r == null) return;
        boolean night = Integer.valueOf(Signal.NIGHT).equals(r.code(Signal.DAY_NIGHT));
        if (night != nightMode) {
            nightMode = night;
            HudNavWindow rw = radxaWindow;
            if (rw != null) rw.setNight(night);
            HudNavWindow mw = mirrorWindow;
            if (mw != null) mw.setNight(night);
        }
    }
}
