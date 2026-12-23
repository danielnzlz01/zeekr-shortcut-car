/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;
import android.view.Display;

import androidx.core.content.ContextCompat;

import com.kooo.evcam.AppConfig;
import com.kooo.evcam.AppLog;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.zeekr.HudScreen;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Direct Classic Bluetooth RFCOMM receiver for the Radxa Zero 3W ({@code aa-proxy-rs} +
 * {@code radxa-bt-hud}) live Waze cluster minimap stream.
 *
 * <ul>
 *   <li>Listens on dedicated RFCOMM UUID {@link #RADXA_HUD_BT_UUID} ({@value #RADXA_HUD_BT_SERVICE})
 *       ONLY while the head-unit screen is ON and {@link AppConfig#isRadxaHudEnabled()} is true
 *       (zero parked battery drain, zero Wi-Fi/Hotspot conflicts, 100% car 4G/5G preserved).</li>
 *   <li>Validates the 6-byte {@code "RXTS\x01\x00"} preamble, demuxes MPEG-TS -> H.264 Annex-B via
 *       {@link MpegTsH264Demuxer}, and projects directly onto Display 3 ({@link HudNavWindow})
 *       with automatic {@code 167/800} right-margin trim, Day/Night boost, blind-spot cutout fade,
 *       and live OpenZeekr Bluetooth HUD sliders.</li>
 * </ul>
 */
public final class RadxaHudClient implements ScreenState.Listener {

    private static final String TAG = "RadxaHudClient";

    /** Dedicated Classic BT RFCOMM UUID (separate from OpenZeekr's CarBtBridgeServer UUIDs). */
    public static final UUID RADXA_HUD_BT_UUID = UUID.fromString("9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7f");
    public static final String RADXA_HUD_BT_SERVICE = "RadxaHudStream";

    /** 6-byte stream header sent by {@code radxa-bt-hud} immediately before MPEG-TS packets. */
    public static final byte[] STREAM_PREAMBLE = new byte[]{'R', 'X', 'T', 'S', 0x01, 0x00};

    /** Zeekr 7X native cluster SDR right margin ({@code widthMargin=167} of {@code 800 px}). */
    public static final float ZEEKR_CLUSTER_RIGHT_TRIM_FRAC = 167f / 800f;

    private static final int DEFAULT_WIDTH = 800;
    private static final int DEFAULT_HEIGHT = 480;
    private static final long PREAMBLE_TIMEOUT_MS = 5_000L;
    private static final long IDLE_WATCHDOG_MS = 8_000L;

    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "radxa-bt-hud-watchdog");
        t.setDaemon(true);
        return t;
    });

    private static final Object LOCK = new Object();
    private static volatile RadxaHudClient instance;

    private final Context appCtx;
    private volatile boolean running;
    private volatile long generation;
    private volatile BluetoothServerSocket serverSocket;
    private volatile BluetoothSocket activeSocket;
    private volatile HudNavWindow activeWindow;
    private volatile String statusSummary = "Waiting for Radxa (Bluetooth)";
    private volatile String connectedPeer = "";
    private volatile String diagDetail = "bt=idle";

    private RadxaHudClient(Context appCtx) {
        this.appCtx = appCtx.getApplicationContext();
    }

    public static void install(Application app) {
        if (app == null) return;
        synchronized (LOCK) {
            if (instance != null) return;
            RadxaHudClient client = new RadxaHudClient(app);
            instance = client;
            ScreenState.addListener(client);
            boolean enabled = new AppConfig(app).isRadxaHudEnabled();
            if (!enabled) {
                client.statusSummary = "Disabled";
                client.diagDetail = "bt=disabled";
            } else if (!ScreenState.dark()) {
                client.startListening();
            } else {
                client.statusSummary = "Ready (screen off)";
                client.diagDetail = "bt=screen_off";
            }
        }
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        if (ctx != null) {
            new AppConfig(ctx.getApplicationContext()).setRadxaHudEnabled(enabled);
        }
        RadxaHudClient c = instance;
        if (c == null) return;
        if (enabled) {
            if (!ScreenState.dark()) {
                c.startListening();
            } else {
                c.statusSummary = "Ready (screen off)";
                c.diagDetail = "bt=screen_off";
            }
        } else {
            c.stopListening("Disabled", "bt=disabled");
        }
    }

    public static String getStatusSummary() {
        RadxaHudClient c = instance;
        return c != null ? c.statusSummary : "Not initialized";
    }

    public static String getConnectedHost() {
        RadxaHudClient c = instance;
        return c != null ? c.connectedPeer : "";
    }

    public static String getScanDebug() {
        RadxaHudClient c = instance;
        return c != null ? c.diagDetail : "";
    }

    /** Verifies the 6-byte {@code "RXTS\x01\x00"} RFCOMM stream preamble. */
    static boolean verifyPreamble(byte[] hdr) {
        if (hdr == null || hdr.length < STREAM_PREAMBLE.length) {
            return false;
        }
        for (int i = 0; i < STREAM_PREAMBLE.length; i++) {
            if (hdr[i] != STREAM_PREAMBLE[i]) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void onScreenOn() {
        if (new AppConfig(appCtx).isRadxaHudEnabled()) {
            startListening();
        }
    }

    @Override
    public void onScreenOff() {
        stopListening("Screen off", "bt=screen_off");
    }

    private void startListening() {
        final long gen;
        synchronized (LOCK) {
            if (running) return;
            running = true;
            gen = ++generation;
            statusSummary = "Listening on Bluetooth (RadxaHudStream)";
            diagDetail = "bt=starting";
        }
        Thread t = new Thread(() -> runAcceptLoop(gen), "radxa-bt-hud-" + gen);
        t.setDaemon(true);
        t.start();
    }

    private void stopListening(String summary, String detail) {
        BluetoothServerSocket ss;
        BluetoothSocket cs;
        HudNavWindow w;
        synchronized (LOCK) {
            running = false;
            generation++;
            ss = serverSocket;
            serverSocket = null;
            cs = activeSocket;
            activeSocket = null;
            w = activeWindow;
            activeWindow = null;
            connectedPeer = "";
            statusSummary = summary;
            diagDetail = detail;
        }
        closeQuietly(ss);
        closeQuietly(cs);
        detachWindow(w);
    }

    private boolean hasBluetoothConnectPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return true;
        }
        return ContextCompat.checkSelfPermission(appCtx, Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("MissingPermission")
    private void runAcceptLoop(long gen) {
        if (!hasBluetoothConnectPermission()) {
            statusSummary = "Bluetooth permission required";
            diagDetail = "bt=no_permission";
            BlackBox.note("Radxa BT HUD: BLUETOOTH_CONNECT permission not granted");
            return;
        }

        long backoffMs = 5_000L;
        boolean loggedListening = false;
        while (running && gen == generation) {
            BluetoothServerSocket server = null;
            try {
                BluetoothManager mgr = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = mgr != null ? mgr.getAdapter() : null;
                if (adapter == null || !adapter.isEnabled()) {
                    statusSummary = "Waiting for car Bluetooth";
                    diagDetail = "bt=adapter_off";
                    sleepQuietly(5_000L);
                    continue;
                }
                server = adapter.listenUsingRfcommWithServiceRecord(RADXA_HUD_BT_SERVICE, RADXA_HUD_BT_UUID);
                synchronized (LOCK) {
                    if (!running || gen != generation) {
                        closeQuietly(server);
                        return;
                    }
                    serverSocket = server;
                }
                statusSummary = "Listening on Bluetooth (RadxaHudStream)";
                diagDetail = "bt=listening uuid=" + RADXA_HUD_BT_UUID;
                if (!loggedListening) {
                    loggedListening = true;
                    AppLog.i(TAG, "Radxa BT HUD listening on RFCOMM UUID " + RADXA_HUD_BT_UUID);
                    BlackBox.note("Radxa BT HUD: listening on RFCOMM (" + RADXA_HUD_BT_SERVICE + ")");
                }
                backoffMs = 5_000L;

                while (running && gen == generation) {
                    BluetoothSocket client = server.accept();
                    if (client == null) continue;
                    if (!running || gen != generation) {
                        closeQuietly(client);
                        break;
                    }
                    // Replace any stale active socket cleanly and handle synchronously so only one stream owns Display 3.
                    BluetoothSocket prev;
                    synchronized (LOCK) {
                        prev = activeSocket;
                        activeSocket = client;
                    }
                    closeQuietly(prev);
                    handleBtClient(client, gen);
                }
            } catch (SecurityException se) {
                statusSummary = "Bluetooth permission denied";
                diagDetail = "bt=security_exception";
                BlackBox.note("Radxa BT HUD: SecurityException -> " + se.getMessage());
                return;
            } catch (IOException | RuntimeException e) {
                if (!running || gen != generation) {
                    return;
                }
                AppLog.w(TAG, "Radxa BT HUD accept error: " + e.getMessage());
                diagDetail = "bt=error:" + e.getMessage();
                sleepQuietly(backoffMs);
                backoffMs = Math.min(30_000L, backoffMs * 2L);
            } finally {
                synchronized (LOCK) {
                    if (serverSocket == server) {
                        serverSocket = null;
                    }
                }
                closeQuietly(server);
            }
        }
        detachActiveWindow();
    }

    @SuppressLint("MissingPermission")
    private void handleBtClient(BluetoothSocket socket, long gen) {
        String peer = "unknown";
        try {
            BluetoothDevice dev = socket.getRemoteDevice();
            if (dev != null && dev.getAddress() != null) {
                peer = dev.getAddress();
            }
        } catch (Throwable ignored) {
        }
        connectedPeer = peer;
        ScheduledFuture<?> preambleGuard = WATCHDOG.schedule(() -> closeQuietly(socket),
                PREAMBLE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        ScheduledFuture<?> idleGuard = null;

        final byte[][] latestCsd = new byte[1][];
        final int[] latestDims = new int[]{DEFAULT_WIDTH, DEFAULT_HEIGHT};
        final long[] framesRx = new long[]{0L};
        final long[] bytesWindow = new long[]{0L};
        final long[] windowStartMs = new long[]{SystemClock.elapsedRealtime()};
        final long[] lastDataMs = new long[]{SystemClock.elapsedRealtime()};
        final int[] lastKbps = new int[]{0};
        final boolean[] loggedActive = new boolean[]{false};

        try {
            InputStream rawIn = socket.getInputStream();
            DataInputStream dis = new DataInputStream(rawIn);
            byte[] hdr = new byte[STREAM_PREAMBLE.length];
            dis.readFully(hdr);
            preambleGuard.cancel(false);

            if (!verifyPreamble(hdr)) {
                AppLog.w(TAG, "Radxa BT HUD rejected bad preamble from " + peer);
                diagDetail = "bt=bad_preamble peer=" + peer;
                return;
            }

            statusSummary = "Connected (" + peer + ") · waiting for Waze";
            diagDetail = "bt=connected peer=" + peer;
            BlackBox.note("Radxa BT HUD: connected peer=" + peer);

            final String peerFinal = peer;
            idleGuard = WATCHDOG.scheduleAtFixedRate(() -> {
                long now = SystemClock.elapsedRealtime();
                if ((now - lastDataMs[0]) >= IDLE_WATCHDOG_MS) {
                    AppLog.i(TAG, "Radxa BT HUD read silence (" + IDLE_WATCHDOG_MS + "ms) -> closing socket");
                    closeQuietly(socket);
                }
            }, 2_000L, 2_000L, TimeUnit.MILLISECONDS);

            MpegTsH264Demuxer demuxer = new MpegTsH264Demuxer(new MpegTsH264Demuxer.Listener() {
                @Override
                public void onVideoConfig(int width, int height, byte[] spsPps) {
                    latestDims[0] = width;
                    latestDims[1] = height;
                    latestCsd[0] = spsPps;
                    HudNavWindow w = activeWindow;
                    if (w != null) {
                        w.onVideoConfig(width, height, spsPps);
                    }
                }

                @Override
                public void onVideoFrame(long ptsUs, byte[] accessUnit) {
                    if (!running || gen != generation || HudNavServer.hasActiveTcpClient()) {
                        return;
                    }
                    framesRx[0]++;
                    HudNavWindow w = ensureWindowAttached(gen, latestDims[0], latestDims[1], latestCsd[0]);
                    if (w != null) {
                        if (!loggedActive[0]) {
                            loggedActive[0] = true;
                            statusSummary = "Streaming via BT (" + peerFinal + ")";
                            BlackBox.note("Radxa BT HUD: Waze cluster stream active ("
                                    + latestDims[0] + "x" + latestDims[1] + ")");
                        }
                        w.onVideoFrame(ptsUs, accessUnit);
                    }
                }
            }, DEFAULT_WIDTH, DEFAULT_HEIGHT);

            byte[] buf = new byte[188 * 16];
            while (running && gen == generation) {
                int n = rawIn.read(buf);
                if (n < 0) {
                    break;
                }
                if (n > 0) {
                    long now = SystemClock.elapsedRealtime();
                    lastDataMs[0] = now;
                    bytesWindow[0] += n;
                    demuxer.feed(buf, 0, n);
                    long elapsed = now - windowStartMs[0];
                    if (elapsed >= 2_000L) {
                        lastKbps[0] = (int) Math.round((bytesWindow[0] * 8.0) / elapsed);
                        bytesWindow[0] = 0L;
                        windowStartMs[0] = now;
                        diagDetail = String.format(Locale.US,
                                "bt=streaming peer=%s frames=%d kbps=%d",
                                peerFinal, framesRx[0], lastKbps[0]);
                        if (loggedActive[0]) {
                            statusSummary = String.format(Locale.US,
                                    "Streaming via BT · %d kbps", lastKbps[0]);
                        }
                    }
                }
            }
            demuxer.flush();
        } catch (EOFException ignored) {
            AppLog.i(TAG, "Radxa BT HUD stream closed cleanly (" + peer + ")");
        } catch (IOException e) {
            AppLog.i(TAG, "Radxa BT HUD stream ended (" + peer + "): " + e.getMessage());
        } catch (Throwable t) {
            AppLog.w(TAG, "Radxa BT HUD client error", t);
        } finally {
            preambleGuard.cancel(false);
            if (idleGuard != null) {
                idleGuard.cancel(false);
            }
            closeQuietly(socket);
            synchronized (LOCK) {
                if (activeSocket == socket) {
                    activeSocket = null;
                }
            }
            detachActiveWindow();
            connectedPeer = "";
            if (running && gen == generation) {
                statusSummary = "Listening on Bluetooth (RadxaHudStream)";
                diagDetail = String.format(Locale.US,
                        "bt=listening last_peer=%s last_frames=%d last_kbps=%d",
                        peer, framesRx[0], lastKbps[0]);
                if (loggedActive[0]) {
                    BlackBox.note("Radxa BT HUD: stream ended (frames=" + framesRx[0]
                            + " lastKbps=" + lastKbps[0] + ")");
                }
            }
        }
    }

    private HudNavWindow ensureWindowAttached(long gen, int width, int height, byte[] csd) {
        HudNavWindow existing = activeWindow;
        if (existing != null) {
            return existing;
        }
        Display hudDisplay = HudScreen.find(appCtx);
        if (hudDisplay == null) {
            statusSummary = "Connected (BT) · HUD display unavailable";
            return null;
        }
        HudNavWindow created = HudNavServer.createWindowOnMainStatic(appCtx, hudDisplay, msg ->
                AppLog.d(TAG, "Radxa BT HUD window: " + msg));
        if (created == null) {
            return null;
        }
        created.setRadxaClusterMode(true, ZEEKR_CLUSTER_RIGHT_TRIM_FRAC);
        created.updateConfig(HudNavConfig.load(appCtx));
        synchronized (LOCK) {
            if (!running || gen != generation || HudNavServer.hasActiveTcpClient()) {
                created.detach();
                return null;
            }
            activeWindow = created;
        }
        HudNavServer.registerRadxaWindow(appCtx, created);
        created.attach();
        if (csd != null && csd.length > 0) {
            created.onVideoConfig(width, height, csd);
        }
        return created;
    }

    private void detachActiveWindow() {
        HudNavWindow w;
        synchronized (LOCK) {
            w = activeWindow;
            activeWindow = null;
        }
        detachWindow(w);
    }

    private static void detachWindow(HudNavWindow w) {
        if (w != null) {
            HudNavServer.unregisterRadxaWindow(w);
            w.detach();
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(BluetoothServerSocket ss) {
        if (ss != null) {
            try {
                ss.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void closeQuietly(BluetoothSocket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
