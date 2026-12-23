/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import android.app.Application;
import android.content.Context;
import android.view.Display;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.kooo.evcam.AppLog;
import com.kooo.evcam.alarm.AlertStore;
import com.kooo.evcam.alarm.CarBtBridgeServer;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.telemetry.Readings;
import com.kooo.evcam.telemetry.Signal;
import com.kooo.evcam.telemetry.Telemetry;
import com.kooo.evcam.zeekr.HudScreen;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Local 5 GHz AA Wi-Fi TCP receiver on port {@value HudNavProtocol#PORT} for OpenZeekr's
 * Windshield AR-HUD stream.
 *
 * <ul>
 *   <li>Starts listening ONLY while the head-unit screen is ON (closes immediately on screen OFF
 *       so there is zero parked battery drain).</li>
 *   <li>Authenticates every connecting client in constant time using the paired {@code ntfy}
 *       topic-derived SHA-256 token ({@link CarBtBridgeServer#verifyAuthToken}).</li>
 *   <li>Routes live H.264 frames, telemetry, and instant live config updates to {@link HudNavWindow}
 *       on {@link HudScreen} ({@code Display 3}, {@code 1440x480}).</li>
 * </ul>
 */
public final class HudNavServer implements ScreenState.Listener {

    private static final String TAG = "HudNavServer";
    private static final String TELEMETRY_USER = "hud-nav";
    static final int CLIENT_SO_TIMEOUT_MS = 6_000;
    private static final long CONFIG_SAVE_DEBOUNCE_MS = 500L;

    private static final Object LOCK = new Object();
    private static volatile HudNavServer instance;

    private final Context appCtx;
    private final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile boolean listening;
    private volatile long generation;
    private volatile ServerSocket serverSocket;
    private volatile Socket activeClient;
    private volatile HudNavWindow activeWindow;
    private volatile HudNavWindow radxaWindow;
    private volatile HudNavWindow mirrorWindow;
    private volatile HudNavWindow.StatusCallback activeStatusCallback;
    private volatile boolean sideViewActive;
    private volatile HudNavConfig.HudRect sideViewLeftRect;
    private volatile HudNavConfig.HudRect sideViewRightRect;
    private volatile float sideViewLeftAlpha;
    private volatile float sideViewRightAlpha;
    private volatile boolean nightMode;
    private volatile boolean telemetryAcquired;
    private volatile HudNavConfig pendingSaveConfig;
    private final Runnable debouncedSaveConfig = this::flushPendingConfigSaveOnMain;

    private final Telemetry.Listener dayNightListener = this::onReadings;

    private HudNavServer(Context appCtx) {
        this.appCtx = appCtx.getApplicationContext();
    }

    /** Returns the highest-priority active HUD window (TCP 19783 > Radxa Cluster > Mirror). */
    private HudNavWindow currentWindow() {
        HudNavWindow w = activeWindow;
        if (w != null) return w;
        w = radxaWindow;
        return w != null ? w : mirrorWindow;
    }

    /**
     * Persists and live-applies a {@link HudNavConfig} received outside TCP 19783 (e.g. over BT
     * RFCOMM or {@code ntfy} {@code hud_cfg} while using Radxa HUD or Experimental HUD Mirror).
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
                HudNavWindow aw = srv.activeWindow;
                if (aw != null) aw.updateConfig(cfg);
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
                HudNavWindow aw = srv.activeWindow;
                if (aw != null) aw.updateConfig(cfg);
                HudNavWindow rw = srv.radxaWindow;
                if (rw != null) rw.updateConfig(cfg);
                HudNavWindow mw = srv.mirrorWindow;
                if (mw != null) mw.updateConfig(cfg);
            }
        }
    }

    /**
     * Parses external {@code hud_cfg} JSON using the target profile's currently saved config as
     * fallback so custom Display 0 drag-and-pinch {@code mirrorCanvas*} bounds are preserved
     * and BT HUD / Mirror HUD profiles never overwrite each other.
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
        BlackBox.note("HUD config synced [" + (profile != null ? profile : "default")
                + "]: pos=" + merged.posXPct + "," + merged.posYPct
                + " size=" + merged.widthPct + "x" + merged.heightPct
                + " z=" + merged.mapZoomPct + "% op=" + merged.opacityPct
                + "% boost=" + merged.brightnessBoostDayPct + "/" + merged.brightnessBoostNightPct
                + "% crush=" + merged.blackCrush
                + "% canvas=" + merged.mirrorCanvasWidthPct + "x" + merged.mirrorCanvasHeightPct + "%");
    }

    /** True when OpenZeekr's dedicated AA TCP projection stream is actively connected on port 19783. */
    public static boolean hasActiveTcpClient() {
        HudNavServer srv = instance;
        return srv != null && srv.activeClient != null;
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
        HudNavServer srv = instance;
        if (srv == null && ctx != null) {
            Context app = ctx.getApplicationContext();
            if (app instanceof Application) {
                install((Application) app);
                srv = instance;
            }
        }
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
                if (srv.activeWindow == null && srv.radxaWindow == null) {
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
        HudNavServer srv = instance;
        if (srv == null && ctx != null) {
            Context app = ctx.getApplicationContext();
            if (app instanceof Application) {
                install((Application) app);
                srv = instance;
            }
        }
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
                if (srv.activeWindow == null && srv.mirrorWindow == null) {
                    shouldReleaseTel = true;
                }
            }
        }
        if (shouldReleaseTel) {
            srv.releaseDayNightTelemetry();
        }
    }

    /**
     * Pushes a lightweight status line (e.g. {@code auto_sentry=standby}) over the currently
     * authenticated OpenZeekr HUD TCP link if one is open; no-op when disconnected.
     */
    public static void pushStatus(String msg) {
        if (msg == null || msg.isEmpty()) return;
        HudNavServer srv = instance;
        if (srv == null) return;
        HudNavWindow.StatusCallback cb = srv.activeStatusCallback;
        if (cb != null) {
            cb.onStatus(msg);
        }
    }

    private void flushPendingConfigSaveOnMain() {
        HudNavConfig cfg = pendingSaveConfig;
        if (cfg != null) {
            pendingSaveConfig = null;
            HudNavConfig.save(appCtx, cfg);
        }
    }

    public static void install(Application app) {
        if (app == null) return;
        synchronized (LOCK) {
            if (instance != null) return;
            HudNavServer srv = new HudNavServer(app);
            instance = srv;
            ScreenState.addListener(srv);
            if (!ScreenState.dark()) {
                srv.startListening();
            }
        }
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

    @Override
    public void onScreenOn() {
        startListening();
    }

    @Override
    public void onScreenOff() {
        stopListening();
    }

    private void scheduleConfigSave(HudNavConfig cfg) {
        if (cfg == null) return;
        pendingSaveConfig = cfg;
        mainHandler.removeCallbacks(debouncedSaveConfig);
        mainHandler.postDelayed(debouncedSaveConfig, CONFIG_SAVE_DEBOUNCE_MS);
    }

    private void flushPendingConfigSave() {
        mainHandler.removeCallbacks(debouncedSaveConfig);
        HudNavConfig cfg = pendingSaveConfig;
        if (cfg != null) {
            pendingSaveConfig = null;
            HudNavConfig.save(appCtx, cfg);
        }
    }

    private void startListening() {
        final long gen;
        synchronized (LOCK) {
            if (listening) return;
            listening = true;
            gen = ++generation;
        }
        Thread t = new Thread(() -> runAcceptLoop(gen), "hud-nav-server-" + gen);
        t.setDaemon(true);
        t.start();
    }

    private void stopListening() {
        ServerSocket ss;
        Socket cs;
        HudNavWindow w;
        synchronized (LOCK) {
            listening = false;
            generation++;
            ss = serverSocket;
            serverSocket = null;
            cs = activeClient;
            activeClient = null;
            w = activeWindow;
            activeWindow = null;
        }
        flushPendingConfigSave();
        releaseDayNightTelemetry();
        closeQuietly(cs);
        closeQuietly(ss);
        if (w != null) {
            w.detach();
        }
    }

    private void runAcceptLoop(long gen) {
        long backoffMs = 2_000L;
        while (listening && gen == generation) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(HudNavProtocol.PORT));
                synchronized (LOCK) {
                    if (!listening || gen != generation) {
                        closeQuietly(ss);
                        return;
                    }
                    serverSocket = ss;
                }
                backoffMs = 2_000L;
                AppLog.i(TAG, "Listening on TCP port " + HudNavProtocol.PORT + " for OpenZeekr HUD stream");
                while (listening && gen == generation) {
                    Socket client = ss.accept();
                    if (client == null) continue;
                    handleClientReplaced(client, gen);
                }
            } catch (IOException e) {
                if (!listening || gen != generation) {
                    return;
                }
                AppLog.w(TAG, "HUD TCP accept error (retrying): " + e.getMessage());
                closeQuietly(ss);
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                backoffMs = Math.min(15_000L, backoffMs * 2L);
            }
        }
    }

    private void handleClientReplaced(Socket client, long gen) {
        Thread t = new Thread(() -> serveClient(client, gen), "hud-nav-client");
        t.setDaemon(true);
        t.start();
    }

    private void serveClient(Socket socket, long gen) {
        HudNavWindow window = null;
        final Object outLock = new Object();
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(CLIENT_SO_TIMEOUT_MS);
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 64 * 1024));
            final java.io.DataOutputStream out = new java.io.DataOutputStream(
                    new java.io.BufferedOutputStream(socket.getOutputStream(), 4096));
            HudNavWindow.StatusCallback sendStatus = msg -> {
                if (msg == null || msg.isEmpty() || socket.isClosed()) return;
                synchronized (outLock) {
                    try {
                        HudNavProtocol.writePacket(out, HudNavProtocol.TYPE_STATUS,
                                msg.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    } catch (Throwable ignored) {
                    }
                }
            };

            HudNavProtocol.readAndVerifyPreamble(in);

            // First packet MUST be AUTH
            HudNavProtocol.Packet authPkt = HudNavProtocol.readPacket(in);
            if (authPkt.type != HudNavProtocol.TYPE_AUTH) {
                AppLog.w(TAG, "HUD client rejected: first packet not AUTH (" + authPkt.type + ")");
                sendStatus.onStatus("rejected: first packet not AUTH");
                return;
            }
            String authUtf8 = authPkt.payloadUtf8();
            String token = extractAuthToken(authUtf8);
            boolean isProbe = extractAuthProbe(authUtf8);
            String expectedTopic = AlertStore.of(appCtx).topic();
            if (!CarBtBridgeServer.verifyAuthToken(expectedTopic, token)) {
                AppLog.w(TAG, "HUD client rejected: auth token mismatch");
                sendStatus.onStatus("rejected: auth token mismatch");
                return;
            }

            Display hudDisplay = HudScreen.find(appCtx);
            if (isProbe) {
                int displayId = hudDisplay != null ? hudDisplay.getDisplayId() : -1;
                boolean streaming = hasActiveTcpClient();
                sendStatus.onStatus("pong:display=" + displayId + ";streaming=" + streaming);
                return;
            }
            if (hudDisplay == null) {
                BlackBox.note("HUD AR导航：未找到 Display 3（HUD 关闭或不可用）");
                sendStatus.onStatus("Display 3 not found (HUD off)");
                return;
            }

            // Authenticated real streaming client: now replace any previous client/window cleanly.
            Socket prevClient;
            HudNavWindow prevWindow;
            synchronized (LOCK) {
                if (!listening || gen != generation) {
                    return;
                }
                prevClient = activeClient;
                activeClient = socket;
                prevWindow = activeWindow;
                activeWindow = null;
            }
            closeQuietly(prevClient);
            if (prevWindow != null) {
                prevWindow.detachSync(1_000L);
            }

            // Yield Experimental HUD Mirror if running so Display 3 never has two windows stacked.
            HudMirror.stopIfRunning();

            // Synchronously detach any lingering previous window on main thread BEFORE attaching a new one.
            HudNavWindow stale;
            synchronized (LOCK) {
                stale = activeWindow;
                activeWindow = null;
            }
            if (stale != null) {
                stale.detachSync(1_000L);
            }

            // CRITICAL: ViewGroup / TextureView MUST be constructed on the Android main thread.
            window = createWindowOnMain(hudDisplay, sendStatus);
            if (window == null) {
                sendStatus.onStatus("window creation on main thread failed");
                return;
            }
            HudNavConfig persistedCfg = HudNavConfig.load(appCtx);
            window.updateConfig(persistedCfg);
            window.setNight(nightMode);
            window.setSideViewActive(sideViewActive);
            window.setSideViewCutoutBounds(
                    sideViewLeftRect, sideViewLeftAlpha, sideViewRightRect, sideViewRightAlpha);

            synchronized (LOCK) {
                if (!listening || gen != generation || activeClient != socket) {
                    window.detach();
                    window = null;
                    return;
                }
                activeWindow = window;
                activeStatusCallback = sendStatus;
            }
            window.attach();
            acquireDayNightTelemetry();
            BlackBox.note("HUD AR导航：OpenZeekr 本地 Wi-Fi 流已认证连接");
            sendStatus.onStatus("auth ok -> attaching Display " + hudDisplay.getDisplayId());

            boolean stoppedCleanly = false;
            while (!stoppedCleanly && listening && gen == generation && !socket.isClosed()) {
                HudNavProtocol.Packet pkt = HudNavProtocol.readPacket(in);
                switch (pkt.type) {
                    case HudNavProtocol.TYPE_STOP: {
                        AppLog.i(TAG, "OpenZeekr HUD stream received TYPE_STOP -> detaching immediately");
                        stoppedCleanly = true;
                        break;
                    }
                    case HudNavProtocol.TYPE_PING: {
                        sendStatus.onStatus("pong:" + pkt.payloadUtf8());
                        break;
                    }
                    case HudNavProtocol.TYPE_CONFIG: {
                        HudNavConfig baseCfg = HudNavConfig.load(appCtx);
                        HudNavConfig cfg = HudNavConfig.fromJson(pkt.payloadUtf8(), baseCfg);
                        scheduleConfigSave(cfg);
                        window.updateConfig(cfg);
                        break;
                    }
                    case HudNavProtocol.TYPE_TELEMETRY: {
                        HudNavTelemetry tel = HudNavTelemetry.fromJson(pkt.payloadUtf8());
                        window.updateTelemetry(tel);
                        break;
                    }
                    case HudNavProtocol.TYPE_VIDEO_CONFIG: {
                        if (pkt.payload.length > 8) {
                            ByteBuffer bb = ByteBuffer.wrap(pkt.payload).order(ByteOrder.BIG_ENDIAN);
                            int w = bb.getInt();
                            int h = bb.getInt();
                            byte[] csd = new byte[pkt.payload.length - 8];
                            bb.get(csd);
                            window.onVideoConfig(w, h, csd);
                        }
                        break;
                    }
                    case HudNavProtocol.TYPE_VIDEO_FRAME: {
                        if (pkt.payload.length > 8) {
                            ByteBuffer bb = ByteBuffer.wrap(pkt.payload).order(ByteOrder.BIG_ENDIAN);
                            long ptsUs = bb.getLong();
                            byte[] au = new byte[pkt.payload.length - 8];
                            bb.get(au);
                            window.onVideoFrame(ptsUs, au);
                        }
                        break;
                    }
                    default:
                        break;
                }
            }
        } catch (EOFException ignored) {
            AppLog.i(TAG, "OpenZeekr HUD stream closed cleanly");
        } catch (IOException e) {
            AppLog.i(TAG, "OpenZeekr HUD stream ended: " + e.getMessage());
        } catch (Throwable t) {
            AppLog.w(TAG, "OpenZeekr HUD client error", t);
        } finally {
            flushPendingConfigSave();
            closeQuietly(socket);
            boolean shouldReleaseTel = false;
            synchronized (LOCK) {
                if (activeClient == socket) {
                    activeClient = null;
                    activeStatusCallback = null;
                }
                if (window != null && activeWindow == window) {
                    activeWindow = null;
                    if (mirrorWindow == null && radxaWindow == null) {
                        shouldReleaseTel = true;
                    }
                }
            }
            if (shouldReleaseTel) {
                releaseDayNightTelemetry();
            }
            if (window != null) {
                window.detach();
            }
        }
    }

    private HudNavWindow createWindowOnMain(Display hudDisplay, HudNavWindow.StatusCallback cb) {
        return createWindowOnMainStatic(appCtx, hudDisplay, cb);
    }

    static HudNavWindow createWindowOnMainStatic(Context ctx, Display hudDisplay, HudNavWindow.StatusCallback cb) {
        final java.util.concurrent.atomic.AtomicReference<HudNavWindow> ref = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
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
            HudNavWindow aw = activeWindow;
            if (aw != null) aw.setNight(night);
            HudNavWindow rw = radxaWindow;
            if (rw != null) rw.setNight(night);
            HudNavWindow mw = mirrorWindow;
            if (mw != null) mw.setNight(night);
        }
    }

    static String extractAuthToken(String json) {
        if (json == null || json.trim().isEmpty()) return "";
        try {
            JsonElement el = JsonParser.parseString(json);
            if (!el.isJsonObject()) return "";
            JsonObject o = el.getAsJsonObject();
            if (o.has("token") && o.get("token").isJsonPrimitive()) {
                return o.get("token").getAsString();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    static boolean extractAuthProbe(String json) {
        if (json == null || json.trim().isEmpty()) return false;
        try {
            JsonElement el = JsonParser.parseString(json);
            if (!el.isJsonObject()) return false;
            JsonObject o = el.getAsJsonObject();
            return o.has("probe") && o.get("probe").isJsonPrimitive() && o.get("probe").getAsBoolean();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void closeQuietly(ServerSocket ss) {
        if (ss != null) {
            try {
                ss.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
