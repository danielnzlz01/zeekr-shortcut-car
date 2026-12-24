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

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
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
 *   <li>Supports the full-duplex {@code "RXFD\x02\x00"} framed dual-mode protocol (live toggle
 *       between independent paced JPEG frames and re-encoded Constrained Baseline H.264, live
 *       150–750 kbps bitrate cap slider, and automatic debounced {@code PAUSE}/{@code RESUME}
 *       yielding during OpenZeekr bulk Bluetooth transfers), while retaining {@code "RXTS\x01\x00"}
 *       MPEG-TS fallback for older Radxa binaries.</li>
 * </ul>
 */
public final class RadxaHudClient implements ScreenState.Listener {

    private static final String TAG = "RadxaHudClient";

    /** Dedicated Classic BT RFCOMM UUID (separate from OpenZeekr's CarBtBridgeServer UUIDs). */
    public static final UUID RADXA_HUD_BT_UUID = UUID.fromString("9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7f");
    public static final String RADXA_HUD_BT_SERVICE = "RadxaHudStream";

    /** 6-byte v2 full-duplex framed stream header sent by Rust {@code radxa-bt-hud}. */
    public static final byte[] STREAM_PREAMBLE_RXFD = new byte[]{'R', 'X', 'F', 'D', 0x02, 0x00};

    /** Legacy 6-byte v1 raw MPEG-TS stream header kept for backwards compatibility. */
    public static final byte[] STREAM_PREAMBLE = new byte[]{'R', 'X', 'T', 'S', 0x01, 0x00};

    /** Stream protocol discriminator returned by {@link #detectStreamProtocol(byte[])}. */
    public static final int PROTO_UNKNOWN = 0;
    public static final int PROTO_LEGACY_RXTS = 1;
    public static final int PROTO_FRAMED_RXFD = 2;

    /** RXFD v2 Radxa -> Car frame types. */
    public static final int FRAME_TYPE_JPEG = 0x01;
    public static final int FRAME_TYPE_H264_CONFIG = 0x02;
    public static final int FRAME_TYPE_H264_AU = 0x03;
    public static final int FRAME_TYPE_STATS = 0x04;
    public static final int FRAME_FLAG_KEYFRAME = 0x01;

    /** RXFD v2 Car -> Radxa 5-byte control command modes. */
    public static final int CMD_MODE_PAUSE = 0x00;
    public static final int CMD_MODE_JPEG = 0x01;
    public static final int CMD_MODE_H264 = 0x02;

    /** Max RXFD frame payload accepted (512 KB guards against corrupted headers). */
    static final int MAX_RXFD_FRAME_BYTES = 512 * 1024;

    /** Zeekr 7X native cluster SDR right margin ({@code widthMargin=167} of {@code 800 px}). */
    public static final float ZEEKR_CLUSTER_RIGHT_TRIM_FRAC = 167f / 800f;

    /** RXFD v2 streams are pre-cropped & downscaled on Radxa to 480x368. */
    static final int RXFD_DEFAULT_WIDTH = 480;
    static final int RXFD_DEFAULT_HEIGHT = 368;
    private static final int LEGACY_DEFAULT_WIDTH = 800;
    private static final int LEGACY_DEFAULT_HEIGHT = 480;

    private static final long PREAMBLE_TIMEOUT_MS = 5_000L;
    private static final long IDLE_WATCHDOG_MS = 10_000L;

    /**
     * Release debounce on {@link #endBtYield()}: multi-chunk transfers ({@code diag_json},
     * {@code usb_video_chunk}) open consecutive RFCOMM sockets separated by ~100–600 ms. Holding
     * the yield for 1.8 s after the last chunk prevents PAUSE -> RESUME -> burst -> PAUSE thrash.
     */
    static final long BT_YIELD_RELEASE_DEBOUNCE_MS = 1_800L;

    /** Safety auto-resume ceiling matching CarBtBridgeServer's 28–30 s transfer/drain timeouts. */
    static final long BT_YIELD_SAFETY_TIMEOUT_MS = 35_000L;

    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "radxa-bt-hud-watchdog");
        t.setDaemon(true);
        return t;
    });

    private static final ExecutorService CMD_TX_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "radxa-bt-hud-cmd-tx");
        t.setDaemon(true);
        return t;
    });

    private static final Object LOCK = new Object();
    private static final Object CMD_WRITE_LOCK = new Object();
    private static volatile RadxaHudClient instance;

    private static final BtYieldCoordinator BT_YIELD = new BtYieldCoordinator(
            WATCHDOG,
            BT_YIELD_RELEASE_DEBOUNCE_MS,
            BT_YIELD_SAFETY_TIMEOUT_MS,
            paused -> {
                RadxaHudClient c = instance;
                if (c != null) {
                    c.onBtYieldStateChanged(paused);
                }
            }
    );

    private final Context appCtx;
    private volatile boolean running;
    private volatile long generation;
    private volatile BluetoothServerSocket serverSocket;
    private volatile BluetoothSocket activeSocket;
    private volatile int activeProto = PROTO_UNKNOWN;
    private volatile HudNavWindow activeWindow;
    private volatile String statusSummary = "Waiting for Radxa (Bluetooth)";
    private volatile String connectedPeer = "";
    private volatile String diagDetail = "bt=idle";
    private volatile long lastDataAtMs;
    private volatile int desiredCodecMode = CMD_MODE_JPEG;
    private volatile int desiredBitrateKbps = AppConfig.RADXA_HUD_BITRATE_DEFAULT_KBPS;

    private RadxaHudClient(Context appCtx) {
        this.appCtx = appCtx.getApplicationContext();
        AppConfig cfg = new AppConfig(this.appCtx);
        this.desiredCodecMode = codecToCmdMode(cfg.getRadxaHudCodec());
        this.desiredBitrateKbps = cfg.getRadxaHudBitrateKbps();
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

    /** Persists the requested Radxa stream codec ({@code "jpeg"} / {@code "h264"}) and applies it live. */
    public static void setCodec(Context ctx, String codec) {
        if (ctx != null) {
            new AppConfig(ctx.getApplicationContext()).setRadxaHudCodec(codec);
        }
        RadxaHudClient c = instance;
        if (c == null) return;
        c.desiredCodecMode = codecToCmdMode(codec);
        c.sendCurrentControlAsync();
    }

    /** Persists the requested Radxa Bluetooth bitrate cap (150–750 kbps) and applies it live. */
    public static void setBitrateKbps(Context ctx, int kbps) {
        int snapped = AppConfig.snapRadxaHudBitrateKbps(kbps);
        if (ctx != null) {
            new AppConfig(ctx.getApplicationContext()).setRadxaHudBitrateKbps(snapped);
        }
        RadxaHudClient c = instance;
        if (c == null) return;
        c.desiredBitrateKbps = snapped;
        c.sendCurrentControlAsync();
    }

    /**
     * Pauses Radxa HUD streaming while OpenZeekr performs a bulk Classic BT transfer
     * ({@code diag_json}, {@code park_photo}, {@code usb_photo}, {@code usb_video_*}, etc.).
     * Returns {@code true} if this call transitioned the HUD from active streaming into PAUSE.
     */
    public static boolean beginBtYield() {
        return BT_YIELD.acquire();
    }

    /**
     * Releases one OpenZeekr BT yield reference; actual resume is debounced by
     * {@value #BT_YIELD_RELEASE_DEBOUNCE_MS} ms so multi-chunk transfers stay smoothly paused.
     */
    public static void endBtYield() {
        BT_YIELD.release();
    }

    public static boolean isBtYieldActive() {
        return BT_YIELD.isPaused();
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

    // ------------------------------------------------------------------ Pure Protocol & Yield Helpers

    /** Detects whether a 6-byte stream header is RXFD v2, legacy RXTS v1, or unknown. */
    static int detectStreamProtocol(byte[] hdr) {
        if (matchesPrefix(hdr, STREAM_PREAMBLE_RXFD)) {
            return PROTO_FRAMED_RXFD;
        }
        if (matchesPrefix(hdr, STREAM_PREAMBLE)) {
            return PROTO_LEGACY_RXTS;
        }
        return PROTO_UNKNOWN;
    }

    /** Verifies either legacy {@code "RXTS\x01\x00"} or v2 {@code "RXFD\x02\x00"} stream preamble. */
    static boolean verifyPreamble(byte[] hdr) {
        return detectStreamProtocol(hdr) != PROTO_UNKNOWN;
    }

    private static boolean matchesPrefix(byte[] hdr, byte[] expected) {
        if (hdr == null || hdr.length < expected.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if (hdr[i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    static int codecToCmdMode(String codec) {
        return AppConfig.RADXA_HUD_CODEC_H264.equalsIgnoreCase(codec)
                ? CMD_MODE_H264 : CMD_MODE_JPEG;
    }

    static String modeDisplayName(int mode) {
        if (mode == CMD_MODE_H264) return "H.264";
        if (mode == CMD_MODE_PAUSE) return "Paused";
        return "JPEG";
    }

    /**
     * Builds the 5-byte Car -> Radxa control command {@code ['C','M','D', mode, rate_kbps_div10]}.
     * Clamps {@code bitrateKbps} to {@code 150..750 kbps} ({@code 15..75} wire units).
     */
    static byte[] buildControlCommand(int mode, int bitrateKbps) {
        int clampedMode = (mode == CMD_MODE_PAUSE || mode == CMD_MODE_H264) ? mode : CMD_MODE_JPEG;
        int clampedRate = Math.max(
                AppConfig.RADXA_HUD_BITRATE_MIN_KBPS,
                Math.min(AppConfig.RADXA_HUD_BITRATE_MAX_KBPS, bitrateKbps));
        int div10 = Math.max(15, Math.min(75, Math.round(clampedRate / 10f)));
        return new byte[]{'C', 'M', 'D', (byte) clampedMode, (byte) div10};
    }

    /**
     * Ref-counted Classic BT yield coordinator with a release debounce (prevents thrashing between
     * consecutive chunks of {@code diag_json} / {@code usb_video_chunk}) and a safety auto-resume timer.
     */
    static final class BtYieldCoordinator {
        interface Listener {
            void onPausedChanged(boolean paused);
        }

        private final ScheduledExecutorService scheduler;
        private final long releaseDebounceMs;
        private final long safetyTimeoutMs;
        private final Listener listener;
        private int activeCount;
        private boolean paused;
        private ScheduledFuture<?> pendingResume;
        private ScheduledFuture<?> safetyTimer;

        BtYieldCoordinator(
                ScheduledExecutorService scheduler,
                long releaseDebounceMs,
                long safetyTimeoutMs,
                Listener listener) {
            this.scheduler = scheduler;
            this.releaseDebounceMs = Math.max(0L, releaseDebounceMs);
            this.safetyTimeoutMs = Math.max(100L, safetyTimeoutMs);
            this.listener = listener;
        }

        synchronized boolean isPaused() {
            return paused;
        }

        synchronized int activeCountForTest() {
            return activeCount;
        }

        boolean acquire() {
            boolean enteredPause = false;
            synchronized (this) {
                activeCount++;
                if (pendingResume != null) {
                    pendingResume.cancel(false);
                    pendingResume = null;
                }
                if (safetyTimer != null) {
                    safetyTimer.cancel(false);
                }
                safetyTimer = scheduler.schedule(
                        this::forceResumeOnSafetyTimeout, safetyTimeoutMs, TimeUnit.MILLISECONDS);
                if (!paused) {
                    paused = true;
                    enteredPause = true;
                }
            }
            if (enteredPause && listener != null) {
                listener.onPausedChanged(true);
            }
            return enteredPause;
        }

        void release() {
            boolean resumeNow = false;
            synchronized (this) {
                if (activeCount > 0) {
                    activeCount--;
                }
                if (activeCount == 0 && paused) {
                    if (pendingResume != null) {
                        pendingResume.cancel(false);
                        pendingResume = null;
                    }
                    if (releaseDebounceMs <= 0L) {
                        paused = false;
                        cancelSafetyLocked();
                        resumeNow = true;
                    } else {
                        pendingResume = scheduler.schedule(
                                this::completeDebouncedResume,
                                releaseDebounceMs,
                                TimeUnit.MILLISECONDS);
                    }
                }
            }
            if (resumeNow && listener != null) {
                listener.onPausedChanged(false);
            }
        }

        private void completeDebouncedResume() {
            boolean resumed = false;
            synchronized (this) {
                pendingResume = null;
                if (activeCount == 0 && paused) {
                    paused = false;
                    cancelSafetyLocked();
                    resumed = true;
                }
            }
            if (resumed && listener != null) {
                listener.onPausedChanged(false);
            }
        }

        private void forceResumeOnSafetyTimeout() {
            boolean resumed = false;
            synchronized (this) {
                safetyTimer = null;
                if (pendingResume != null) {
                    pendingResume.cancel(false);
                    pendingResume = null;
                }
                activeCount = 0;
                if (paused) {
                    paused = false;
                    resumed = true;
                }
            }
            if (resumed) {
                AppLog.w(TAG, "Radxa BT yield safety watchdog expired -> resuming stream");
                if (listener != null) {
                    listener.onPausedChanged(false);
                }
            }
        }

        private void cancelSafetyLocked() {
            if (safetyTimer != null) {
                safetyTimer.cancel(false);
                safetyTimer = null;
            }
        }
    }

    // ------------------------------------------------------------------ ScreenState & Lifecycle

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

    private void onBtYieldStateChanged(boolean paused) {
        if (!paused) {
            // Refresh idle watchdog timer on resume so Radxa has full grace to emit next frame.
            lastDataAtMs = SystemClock.elapsedRealtime();
        } else if (activeSocket != null && activeProto == PROTO_FRAMED_RXFD) {
            statusSummary = "Paused (OpenZeekr BT transfer)";
            diagDetail = String.format(Locale.US,
                    "bt=paused peer=%s mode=%s cap=%dk",
                    connectedPeer, modeDisplayName(desiredCodecMode), desiredBitrateKbps);
        }
        sendCurrentControlAsync();
    }

    private void sendCurrentControlAsync() {
        final BluetoothSocket sock = activeSocket;
        if (sock == null || activeProto != PROTO_FRAMED_RXFD) {
            return;
        }
        final int effectiveMode = BT_YIELD.isPaused() ? CMD_MODE_PAUSE : desiredCodecMode;
        final int capKbps = desiredBitrateKbps;
        final byte[] cmd = buildControlCommand(effectiveMode, capKbps);
        try {
            CMD_TX_EXEC.execute(() -> writeControlCommand(sock, cmd));
        } catch (Throwable ignored) {
        }
    }

    private static void writeControlCommand(BluetoothSocket sock, byte[] cmd) {
        if (sock == null || cmd == null || cmd.length != 5) return;
        synchronized (CMD_WRITE_LOCK) {
            try {
                OutputStream out = sock.getOutputStream();
                out.write(cmd);
                out.flush();
            } catch (IOException | RuntimeException e) {
                AppLog.d(TAG, "Radxa BT CMD write skipped: " + e.getMessage());
            }
        }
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
            activeProto = PROTO_UNKNOWN;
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
                    BluetoothSocket prev;
                    synchronized (LOCK) {
                        prev = activeSocket;
                        activeSocket = client;
                        activeProto = PROTO_UNKNOWN;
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

        final long[] framesRx = new long[]{0L};
        final int[] lastKbps = new int[]{0};
        final boolean[] loggedActive = new boolean[]{false};
        lastDataAtMs = SystemClock.elapsedRealtime();

        try {
            BufferedInputStream rawIn = new BufferedInputStream(socket.getInputStream(), 8192);
            DataInputStream dis = new DataInputStream(rawIn);
            byte[] hdr = new byte[STREAM_PREAMBLE.length];
            dis.readFully(hdr);
            preambleGuard.cancel(false);

            final int proto = detectStreamProtocol(hdr);
            if (proto == PROTO_UNKNOWN) {
                AppLog.w(TAG, "Radxa BT HUD rejected bad preamble from " + peer);
                diagDetail = "bt=bad_preamble peer=" + peer;
                return;
            }
            activeProto = proto;
            lastDataAtMs = SystemClock.elapsedRealtime();

            final String protoName = (proto == PROTO_FRAMED_RXFD) ? "RXFD" : "RXTS";
            statusSummary = "Connected (" + peer + ") · waiting for Waze";
            diagDetail = "bt=connected proto=" + protoName + " peer=" + peer;
            BlackBox.note("Radxa BT HUD: connected peer=" + peer + " proto=" + protoName);

            // Immediately send initial 5-byte CMD so Radxa starts in the user's chosen codec & bitrate cap.
            if (proto == PROTO_FRAMED_RXFD) {
                sendCurrentControlAsync();
            }

            idleGuard = WATCHDOG.scheduleAtFixedRate(() -> {
                if (BT_YIELD.isPaused()) {
                    return; // Do not tear down RFCOMM while intentionally paused for OpenZeekr BT!
                }
                long now = SystemClock.elapsedRealtime();
                if ((now - lastDataAtMs) >= IDLE_WATCHDOG_MS) {
                    AppLog.i(TAG, "Radxa BT HUD read silence (" + IDLE_WATCHDOG_MS + "ms) -> closing socket");
                    closeQuietly(socket);
                }
            }, 2_000L, 2_000L, TimeUnit.MILLISECONDS);

            if (proto == PROTO_FRAMED_RXFD) {
                pumpRxfdStream(dis, gen, peer, framesRx, lastKbps, loggedActive);
            } else {
                pumpLegacyRxtsStream(rawIn, gen, peer, framesRx, lastKbps, loggedActive);
            }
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
                    activeProto = PROTO_UNKNOWN;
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

    private void pumpRxfdStream(
            DataInputStream dis,
            long gen,
            String peer,
            long[] framesRx,
            int[] lastKbps,
            boolean[] loggedActive) throws IOException {
        byte[] latestCsd = null;
        byte[] payloadBuf = new byte[32 * 1024];
        long bytesWindow = 0L;
        long framesWindow = 0L;
        long windowStartMs = SystemClock.elapsedRealtime();
        int lastModeShown = desiredCodecMode;
        long ptsCounterUs = 0L;

        while (running && gen == generation) {
            int ftype = dis.readUnsignedByte();
            int flags = dis.readUnsignedByte();
            int len = dis.readInt();
            if (len < 0 || len > MAX_RXFD_FRAME_BYTES) {
                throw new IOException("RXFD invalid frame length: " + len);
            }
            if (len > payloadBuf.length) {
                payloadBuf = new byte[len];
            }
            if (len > 0) {
                dis.readFully(payloadBuf, 0, len);
            }

            long now = SystemClock.elapsedRealtime();
            lastDataAtMs = now;
            bytesWindow += (6L + len);

            if (ftype == FRAME_TYPE_JPEG) {
                lastModeShown = CMD_MODE_JPEG;
                if (!HudNavServer.hasActiveTcpClient() && len > 0) {
                    framesRx[0]++;
                    framesWindow++;
                    HudNavWindow w = ensureWindowAttached(
                            gen, RXFD_DEFAULT_WIDTH, RXFD_DEFAULT_HEIGHT, null, 0f);
                    if (w != null) {
                        if (!loggedActive[0]) {
                            loggedActive[0] = true;
                            BlackBox.note("Radxa BT HUD: RXFD JPEG stream active ("
                                    + RXFD_DEFAULT_WIDTH + "x" + RXFD_DEFAULT_HEIGHT
                                    + " cap=" + desiredBitrateKbps + "k)");
                        }
                        w.onJpegFrame(payloadBuf, 0, len);
                    }
                }
            } else if (ftype == FRAME_TYPE_H264_CONFIG) {
                lastModeShown = CMD_MODE_H264;
                if (len > 0) {
                    latestCsd = new byte[len];
                    System.arraycopy(payloadBuf, 0, latestCsd, 0, len);
                    HudNavWindow w = activeWindow;
                    if (w != null) {
                        w.onVideoConfig(RXFD_DEFAULT_WIDTH, RXFD_DEFAULT_HEIGHT, latestCsd);
                    }
                }
            } else if (ftype == FRAME_TYPE_H264_AU) {
                lastModeShown = CMD_MODE_H264;
                if (!HudNavServer.hasActiveTcpClient() && len > 0) {
                    framesRx[0]++;
                    framesWindow++;
                    ptsCounterUs += 66_667L; // ~15 fps monotonic PTS
                    HudNavWindow w = ensureWindowAttached(
                            gen, RXFD_DEFAULT_WIDTH, RXFD_DEFAULT_HEIGHT, latestCsd, 0f);
                    if (w != null) {
                        if (!loggedActive[0]) {
                            loggedActive[0] = true;
                            BlackBox.note("Radxa BT HUD: RXFD H.264 stream active ("
                                    + RXFD_DEFAULT_WIDTH + "x" + RXFD_DEFAULT_HEIGHT
                                    + " cap=" + desiredBitrateKbps + "k)");
                        }
                        byte[] auCopy = new byte[len];
                        System.arraycopy(payloadBuf, 0, auCopy, 0, len);
                        w.onVideoFrame(ptsCounterUs, auCopy);
                    }
                }
            } else if (ftype == FRAME_TYPE_STATS) {
                // Keepalive / Radxa telemetry (8 bytes); idle watchdog already refreshed above.
                if (len >= 7 && (payloadBuf[6] & 0xFF) == CMD_MODE_PAUSE && BT_YIELD.isPaused()) {
                    statusSummary = "Paused (OpenZeekr BT transfer)";
                }
            }

            long elapsed = now - windowStartMs;
            if (elapsed >= 2_000L) {
                int kbps = (int) Math.round((bytesWindow * 8.0) / elapsed);
                int fps = (int) Math.round((framesWindow * 1000.0) / elapsed);
                lastKbps[0] = kbps;
                bytesWindow = 0L;
                framesWindow = 0L;
                windowStartMs = now;
                int cap = desiredBitrateKbps;
                if (BT_YIELD.isPaused()) {
                    statusSummary = "Paused (OpenZeekr BT transfer)";
                    diagDetail = String.format(Locale.US,
                            "bt=paused proto=RXFD peer=%s frames=%d cap=%dk",
                            peer, framesRx[0], cap);
                } else {
                    String modeLabel = modeDisplayName(lastModeShown);
                    diagDetail = String.format(Locale.US,
                            "bt=streaming proto=RXFD mode=%s peer=%s fps=%d kbps=%d cap=%dk frames=%d",
                            modeLabel, peer, fps, kbps, cap, framesRx[0]);
                    if (loggedActive[0]) {
                        statusSummary = String.format(Locale.US,
                                "Streaming %s · %d fps · %d kbps (cap %dk)",
                                modeLabel, fps, kbps, cap);
                    }
                }
            }
        }
    }

    private void pumpLegacyRxtsStream(
            InputStream rawIn,
            long gen,
            String peer,
            long[] framesRx,
            int[] lastKbps,
            boolean[] loggedActive) throws IOException {
        final byte[][] latestCsd = new byte[1][];
        final int[] latestDims = new int[]{LEGACY_DEFAULT_WIDTH, LEGACY_DEFAULT_HEIGHT};
        long bytesWindow = 0L;
        long windowStartMs = SystemClock.elapsedRealtime();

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
                HudNavWindow w = ensureWindowAttached(
                        gen, latestDims[0], latestDims[1], latestCsd[0], ZEEKR_CLUSTER_RIGHT_TRIM_FRAC);
                if (w != null) {
                    if (!loggedActive[0]) {
                        loggedActive[0] = true;
                        statusSummary = "Streaming via BT (" + peer + ")";
                        BlackBox.note("Radxa BT HUD: legacy RXTS cluster stream active ("
                                + latestDims[0] + "x" + latestDims[1] + ")");
                    }
                    w.onVideoFrame(ptsUs, accessUnit);
                }
            }
        }, LEGACY_DEFAULT_WIDTH, LEGACY_DEFAULT_HEIGHT);

        byte[] buf = new byte[188 * 16];
        while (running && gen == generation) {
            int n = rawIn.read(buf);
            if (n < 0) {
                break;
            }
            if (n > 0) {
                long now = SystemClock.elapsedRealtime();
                lastDataAtMs = now;
                bytesWindow += n;
                demuxer.feed(buf, 0, n);
                long elapsed = now - windowStartMs;
                if (elapsed >= 2_000L) {
                    lastKbps[0] = (int) Math.round((bytesWindow * 8.0) / elapsed);
                    bytesWindow = 0L;
                    windowStartMs = now;
                    diagDetail = String.format(Locale.US,
                            "bt=streaming proto=RXTS peer=%s frames=%d kbps=%d",
                            peer, framesRx[0], lastKbps[0]);
                    if (loggedActive[0]) {
                        statusSummary = String.format(Locale.US,
                                "Streaming via BT (legacy) · %d kbps", lastKbps[0]);
                    }
                }
            }
        }
        demuxer.flush();
    }

    private HudNavWindow ensureWindowAttached(
            long gen, int width, int height, byte[] csd, float rightTrimFrac) {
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
        created.setRadxaClusterMode(true, rightTrimFrac);
        created.updateConfig(HudNavConfig.loadForBtHud(appCtx));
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
