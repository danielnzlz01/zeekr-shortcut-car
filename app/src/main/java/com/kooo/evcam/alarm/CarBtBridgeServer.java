/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.alarm;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import androidx.core.content.ContextCompat;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.kooo.evcam.alarm.ntfy.NtfyRequest;
import com.kooo.evcam.blackbox.BlackBox;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;

/**
 * Optional local-first Classic Bluetooth RFCOMM/SPP bridge server paired with {@code OpenZeekr}'s
 * {@code CarBtBridgeClient}.
 *
 * <ul>
 *   <li>Runs only while {@link SnapshotCommands} is eligible to listen (awake/driving/Sentry), and
 *       closes its {@link BluetoothServerSocket} immediately when parked/asleep (zero idle drain).</li>
 *   <li>Uses encrypted RFCOMM ({@code listenUsingRfcommWithServiceRecord}) plus a constant-time
 *       topic-derived SHA-256 auth token so arbitrary paired apps cannot issue commands and the
 *       raw {@code ntfy} topic is never transmitted or logged.</li>
 *   <li>Gracefully degrades to {@code ntfy}-only if the head-unit container rejects custom SDP
 *       RFCOMM registration (logs once to {@link BlackBox}, never spin-loops).</li>
 * </ul>
 */
public final class CarBtBridgeServer {

    public static final UUID BRIDGE_UUID = UUID.fromString("9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7d");
    public static final String SERVICE_NAME = "OpenZeekrBridge";
    public static final UUID EVENT_STREAM_UUID = UUID.fromString("9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7e");
    public static final String EVENT_SERVICE_NAME = "OpenZeekrEvents";

    public static final int MAX_JSON_BYTES = 64 * 1024;
    public static final int MAX_REQ_BIN_BYTES = 512 * 1024;
    public static final int MAX_RESP_BIN_BYTES = 4 * 1024 * 1024;
    public static final int PACED_CHUNK_BYTES = 4 * 1024;
    public static final int MIN_PACED_CHUNK_BYTES = 2 * 1024;
    public static final int MAX_PACED_CHUNK_BYTES = 8 * 1024;
    public static final int PACED_ACK_BYTE = 0x06;
    private static final long PACED_ACK_TIMEOUT_MS = 4_000L;

    private static final String AUTH_SALT = "oz-bt-v1:";
    private static final int AUTH_HEX_LEN = 32;

    /** Framed message exchanged over RFCOMM: length-prefixed UTF-8 JSON + optional binary payload. */
    public static final class Frame {
        public final String json;
        public final byte[] binary;

        public Frame(String json, byte[] binary) {
            this.json = json == null ? "" : json;
            this.binary = binary == null ? new byte[0] : binary;
        }
    }

    // ================================================================= Pure Framing & Auth Helpers

    /** Derives a 32-hex-char (128-bit) shared auth token from the paired {@code ntfy} topic. */
    public static String computeAuthToken(String topic) {
        if (!NtfyRequest.looksLikeTopic(topic)) {
            return "";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((AUTH_SALT + topic.trim()).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(AUTH_HEX_LEN);
            for (int i = 0; i < digest.length && sb.length() < AUTH_HEX_LEN; i++) {
                int b = digest[i] & 0xFF;
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }

    /** Constant-time verification of the phone's BT bridge auth token against the car's topic. */
    public static boolean verifyAuthToken(String expectedTopic, String providedToken) {
        if (providedToken == null) {
            return false;
        }
        String expected = computeAuthToken(expectedTopic);
        String actual = providedToken.trim().toLowerCase(Locale.ROOT);
        if (expected.isEmpty() || actual.length() != AUTH_HEX_LEN) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII),
                actual.getBytes(StandardCharsets.US_ASCII));
    }

    private static final int WRITE_CHUNK_BYTES = 512;

    /** Gzip-compresses a byte payload for fast Classic BT RFCOMM transfer (e.g. 500 KB JSON -> ~55 KB). */
    public static byte[] gzipBytes(byte[] raw) throws IOException {
        if (raw == null || raw.length == 0) {
            return new byte[0];
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(256, raw.length / 4));
        try (GZIPOutputStream gzos = new GZIPOutputStream(baos)) {
            gzos.write(raw);
        }
        return baos.toByteArray();
    }

    private static void writeChunked(OutputStream out, byte[] data, int off, int len) throws IOException {
        int pos = off;
        int end = off + len;
        while (pos < end) {
            int step = Math.min(WRITE_CHUNK_BYTES, end - pos);
            out.write(data, pos, step);
            out.flush();
            pos += step;
        }
    }

    public static void writeFrame(OutputStream out, String json, byte[] binary) throws IOException {
        byte[] jsonBytes = (json == null ? "{}" : json).getBytes(StandardCharsets.UTF_8);
        if (jsonBytes.length == 0 || jsonBytes.length > MAX_JSON_BYTES) {
            throw new IOException("JSON frame out of bounds: " + jsonBytes.length);
        }
        byte[] bin = binary == null ? new byte[0] : binary;
        if (bin.length > MAX_RESP_BIN_BYTES) {
            throw new IOException("Binary frame out of bounds: " + bin.length);
        }
        ByteArrayOutputStream hdr = new ByteArrayOutputStream(8 + jsonBytes.length);
        DataOutputStream dos = new DataOutputStream(hdr);
        dos.writeInt(jsonBytes.length);
        dos.write(jsonBytes);
        dos.writeInt(bin.length);
        dos.flush();
        byte[] hdrBytes = hdr.toByteArray();
        writeChunked(out, hdrBytes, 0, hdrBytes.length);
        if (bin.length > 0) {
            writeChunked(out, bin, 0, bin.length);
        }
    }

    /**
     * In-socket paced binary frame writer: writes the JSON header and streams {@code binary} in
     * 8 KB slices (using 512 B sub-MTU writes), waiting for a 1-byte {@code 0x06} ACK from the
     * phone after each slice so SA8295/AppLab Classic BT RFCOMM TX buffers never overflow while
     * keeping single-socket full EDR throughput (~150-250 KB/s).
     */
    public static int resolvePacedChunkBytes(int requested) {
        if (requested <= 0) {
            return PACED_CHUNK_BYTES;
        }
        return Math.max(MIN_PACED_CHUNK_BYTES, Math.min(MAX_PACED_CHUNK_BYTES, requested));
    }

    public static void writeFramePaced(
            OutputStream out,
            InputStream in,
            Runnable closeOnTimeout,
            String json,
            byte[] binary) throws IOException {
        writeFramePaced(out, in, closeOnTimeout, json, binary, PACED_CHUNK_BYTES);
    }

    public static void writeFramePaced(
            OutputStream out,
            InputStream in,
            Runnable closeOnTimeout,
            String json,
            byte[] binary,
            int pacedChunkBytes) throws IOException {
        final int sliceBytes = resolvePacedChunkBytes(pacedChunkBytes);
        byte[] jsonBytes = (json == null ? "{}" : json).getBytes(StandardCharsets.UTF_8);
        if (jsonBytes.length == 0 || jsonBytes.length > MAX_JSON_BYTES) {
            throw new IOException("JSON frame out of bounds: " + jsonBytes.length);
        }
        byte[] bin = binary == null ? new byte[0] : binary;
        if (bin.length > MAX_RESP_BIN_BYTES) {
            throw new IOException("Binary frame out of bounds: " + bin.length);
        }
        ByteArrayOutputStream hdr = new ByteArrayOutputStream(8 + jsonBytes.length);
        DataOutputStream dos = new DataOutputStream(hdr);
        dos.writeInt(jsonBytes.length);
        dos.write(jsonBytes);
        dos.writeInt(bin.length);
        dos.flush();
        byte[] hdrBytes = hdr.toByteArray();
        writeChunked(out, hdrBytes, 0, hdrBytes.length);
        if (bin.length == 0) {
            return;
        }
        if (bin.length <= sliceBytes) {
            writeChunked(out, bin, 0, bin.length);
            return;
        }
        int pos = 0;
        while (pos < bin.length) {
            int step = Math.min(sliceBytes, bin.length - pos);
            writeChunked(out, bin, pos, step);
            pos += step;
            ScheduledFuture<?> guard = SOCKET_WATCHDOG.schedule(
                    closeOnTimeout != null ? closeOnTimeout : () -> { },
                    PACED_ACK_TIMEOUT_MS,
                    TimeUnit.MILLISECONDS
            );
            int ack;
            try {
                ack = in.read();
            } finally {
                guard.cancel(false);
            }
            if (ack != PACED_ACK_BYTE) {
                throw new IOException("Paced ACK aborted at " + pos + "/" + bin.length
                        + " (chunk=" + sliceBytes + ", got=" + ack + ")");
            }
        }
    }

    public static Frame readFrame(InputStream in, int maxBinaryBytes) throws IOException {
        DataInputStream dis = new DataInputStream(in);
        int jsonLen = dis.readInt();
        if (jsonLen <= 0 || jsonLen > MAX_JSON_BYTES) {
            throw new IOException("Invalid JSON frame length: " + jsonLen);
        }
        byte[] jsonBytes = new byte[jsonLen];
        dis.readFully(jsonBytes);
        int binLen = dis.readInt();
        if (binLen < 0 || binLen > maxBinaryBytes) {
            throw new IOException("Invalid binary frame length: " + binLen);
        }
        byte[] binBytes = new byte[binLen];
        if (binLen > 0) {
            dis.readFully(binBytes);
        }
        return new Frame(new String(jsonBytes, StandardCharsets.UTF_8), binBytes);
    }

    public static String buildReplyJson(boolean ok, String reqId, String tags,
                                        String title, String message, long cfgVersion) {
        JsonObject obj = new JsonObject();
        obj.addProperty("ok", ok);
        obj.addProperty("reqId", reqId == null ? "" : reqId);
        obj.addProperty("tags", tags == null ? "" : tags);
        obj.addProperty("title", title == null ? "" : title);
        obj.addProperty("message", message == null ? "" : message);
        if (cfgVersion > 0L) {
            obj.addProperty("cfgVersion", cfgVersion);
        }
        obj.addProperty("transport", "bt");
        return obj.toString();
    }

    // ================================================================= Runtime Server Lifecycle

    private static final Object LOCK = new Object();
    private static final ExecutorService CLIENT_POOL = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "CarBtBridgeClient");
        t.setDaemon(true);
        return t;
    });
    private static final ScheduledExecutorService SOCKET_WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "CarBtBridgeWatchdog");
                t.setDaemon(true);
                return t;
            });
    private static final long REQ_READ_TIMEOUT_MS = 15_000L;

    private static volatile long generation;
    private static volatile Thread acceptThread;
    private static volatile Thread eventAcceptThread;
    private static volatile BluetoothServerSocket activeServerSocket;
    private static volatile BluetoothServerSocket activeEventServerSocket;
    private static volatile BluetoothSocket activeEventClientSocket;
    private static final Object EVENT_WRITE_LOCK = new Object();
    private static volatile String runtimeStatus = "stopped";
    private static volatile String eventRuntimeStatus = "stopped";
    private static volatile long initialBindDelayUntilElapsedMs;
    private static volatile boolean loggedUnsupported;
    private static volatile boolean loggedListening;
    private static volatile long lastOwnerBtAuthElapsedMs;
    private static final long OWNER_BT_RECENT_WINDOW_MS = 120_000L;

    private CarBtBridgeServer() {
    }

    /**
     * Requests a short grace period before initial RFCOMM bind (used after {@code MY_PACKAGE_REPLACED})
     * so the previous process's RFCOMM channel numbers release cleanly in Android's BT stack.
     */
    public static void delayInitialBindForUpgrade(long delayMs) {
        if (delayMs <= 0L) return;
        long target = android.os.SystemClock.elapsedRealtime() + Math.min(delayMs, 10_000L);
        if (target > initialBindDelayUntilElapsedMs) {
            initialBindDelayUntilElapsedMs = target;
        }
    }

    private static void awaitUpgradeBindGrace() throws InterruptedException {
        long until = initialBindDelayUntilElapsedMs;
        if (until <= 0L) return;
        long rem = until - android.os.SystemClock.elapsedRealtime();
        if (rem > 0L && rem <= 10_000L) {
            Thread.sleep(rem);
        }
    }

    /** Short ASCII runtime status for telemetry diagnostics (`listening`, `stopped`, `unsupported:...`). */
    public static String status() {
        return runtimeStatus;
    }

    /** Short ASCII runtime status for the dedicated RFCOMM event push channel. */
    public static String eventStatus() {
        if (activeEventClientSocket != null) {
            return "connected";
        }
        return eventRuntimeStatus;
    }

    /**
     * True when the owner's OpenZeekr phone has an active authenticated BT event stream OR
     * completed an authenticated BT RFCOMM RPC within the last 2 minutes.
     */
    public static boolean isOwnerBtRecentlyActive() {
        if (activeEventClientSocket != null) {
            return true;
        }
        long last = lastOwnerBtAuthElapsedMs;
        if (last <= 0L) {
            return false;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        return now >= last && (now - last) <= OWNER_BT_RECENT_WINDOW_MS;
    }

    private static void recordOwnerBtAuthenticated() {
        lastOwnerBtAuthElapsedMs = android.os.SystemClock.elapsedRealtime();
        try {
            com.kooo.evcam.automation.TripChargeRecorder.markOwnerBtConnected();
        } catch (Throwable ignored) {
        }
    }

    /** Formats a single newline-delimited JSON event line sent on the dedicated BT event channel. */
    public static String formatEventLine(String eventName, long tsSec) {
        JsonObject o = new JsonObject();
        o.addProperty("event", eventName == null ? "" : eventName);
        if (tsSec > 0L) {
            o.addProperty("tsSec", tsSec);
        }
        return o.toString() + "\n";
    }

    /** True when an authenticated OpenZeekr BT event-stream client is currently connected. */
    public static boolean hasEventClient() {
        return activeEventClientSocket != null;
    }

    /**
     * Pushes a lightweight event (e.g. {@code "park_photo_ready"}, {@code "drive_departed"}) over
     * the dedicated Classic BT event channel to OpenZeekr. Safe no-op when no phone event listener
     * is connected.
     */
    public static boolean broadcastEvent(String eventName, long tsSec) {
        BluetoothSocket sock = activeEventClientSocket;
        if (sock == null || eventName == null || eventName.isEmpty()) {
            return false;
        }
        final byte[] lineBytes = formatEventLine(eventName, tsSec).getBytes(StandardCharsets.UTF_8);
        synchronized (EVENT_WRITE_LOCK) {
            if (activeEventClientSocket != sock) {
                return false;
            }
            try {
                OutputStream out = sock.getOutputStream();
                out.write(lineBytes);
                out.flush();
                return true;
            } catch (IOException | RuntimeException e) {
                activeEventClientSocket = null;
                closeQuietly(sock);
                return false;
            }
        }
    }

    /** Short-lived staged WAV clip recorded on the car head unit for OpenZeekr headless Jarvis. */
    public static final class StagedVoiceClip {
        public final long clipId;
        public final byte[] wavBytes;
        public final boolean isConfirm;
        public final long createdElapsedMs;

        StagedVoiceClip(long clipId, byte[] wavBytes, boolean isConfirm, long createdElapsedMs) {
            this.clipId = clipId;
            this.wavBytes = wavBytes;
            this.isConfirm = isConfirm;
            this.createdElapsedMs = createdElapsedMs;
        }
    }

    private static final Object VOICE_CLIP_LOCK = new Object();
    private static StagedVoiceClip stagedVoiceClip;
    private static long nextVoiceClipId = 1L;

    public static long stageVoiceAudioClip(byte[] wavBytes, boolean isConfirm) {
        if (wavBytes == null || wavBytes.length == 0) {
            return 0L;
        }
        synchronized (VOICE_CLIP_LOCK) {
            long id = nextVoiceClipId++;
            stagedVoiceClip = new StagedVoiceClip(id, wavBytes, isConfirm,
                    android.os.SystemClock.elapsedRealtime());
            return id;
        }
    }

    public static StagedVoiceClip takeVoiceAudioClip(long clipId) {
        synchronized (VOICE_CLIP_LOCK) {
            StagedVoiceClip cur = stagedVoiceClip;
            if (cur == null) {
                return null;
            }
            long ageMs = android.os.SystemClock.elapsedRealtime() - cur.createdElapsedMs;
            if (ageMs > 45_000L) {
                stagedVoiceClip = null;
                return null;
            }
            if (clipId > 0L && cur.clipId != clipId) {
                return null;
            }
            stagedVoiceClip = null;
            return cur;
        }
    }

    public static void start(Context context) {
        if (context == null) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        synchronized (LOCK) {
            if (!hasBluetoothConnectPermission(appCtx)) {
                runtimeStatus = "no_permission";
                eventRuntimeStatus = "no_permission";
                return;
            }
            if (loggedUnsupported) {
                return;
            }
            boolean mainAlive = acceptThread != null && acceptThread.isAlive();
            boolean eventAlive = eventAcceptThread != null && eventAcceptThread.isAlive();
            if (mainAlive && eventAlive) {
                return;
            }
            final long gen = (!mainAlive && !eventAlive) ? ++generation : generation;
            if (!mainAlive) {
                Thread t = new Thread(() -> runAcceptLoop(appCtx, gen), "CarBtBridgeAccept");
                t.setDaemon(true);
                acceptThread = t;
                t.start();
            }
            if (!eventAlive) {
                Thread evT = new Thread(() -> runEventAcceptLoop(appCtx, gen), "CarBtEventAccept");
                evT.setDaemon(true);
                eventAcceptThread = evT;
                evT.start();
            }
        }
    }

    private static volatile boolean loggedEventListening;

    public static void stop() {
        BluetoothServerSocket toClose;
        BluetoothServerSocket evToClose;
        BluetoothSocket evClientToClose;
        Thread toInterrupt;
        Thread evToInterrupt;
        synchronized (LOCK) {
            generation++;
            toClose = activeServerSocket;
            activeServerSocket = null;
            evToClose = activeEventServerSocket;
            activeEventServerSocket = null;
            toInterrupt = acceptThread;
            acceptThread = null;
            evToInterrupt = eventAcceptThread;
            eventAcceptThread = null;
            if (!loggedUnsupported) {
                runtimeStatus = "stopped";
                eventRuntimeStatus = "stopped";
            }
        }
        synchronized (EVENT_WRITE_LOCK) {
            evClientToClose = activeEventClientSocket;
            activeEventClientSocket = null;
        }
        if (toClose != null) {
            try {
                toClose.close();
            } catch (IOException | RuntimeException ignored) {
            }
        }
        if (evToClose != null) {
            try {
                evToClose.close();
            } catch (IOException | RuntimeException ignored) {
            }
        }
        closeQuietly(evClientToClose);
        if (toInterrupt != null) {
            toInterrupt.interrupt();
        }
        if (evToInterrupt != null) {
            evToInterrupt.interrupt();
        }
    }

    @SuppressLint("MissingPermission")
    private static void runEventAcceptLoop(Context appCtx, long gen) {
        long backoffMs = 2_000L;
        boolean needRecoveredLog = false;
        while (gen == generation && !loggedUnsupported && !Thread.currentThread().isInterrupted()) {
            BluetoothServerSocket server = null;
            try {
                awaitUpgradeBindGrace();
                BluetoothManager mgr = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = mgr != null ? mgr.getAdapter() : null;
                if (adapter == null || !adapter.isEnabled()) {
                    eventRuntimeStatus = "bt_off";
                    needRecoveredLog = true;
                    Thread.sleep(5_000L);
                    continue;
                }
                server = adapter.listenUsingRfcommWithServiceRecord(EVENT_SERVICE_NAME, EVENT_STREAM_UUID);
                synchronized (LOCK) {
                    if (gen != generation) {
                        server.close();
                        return;
                    }
                    activeEventServerSocket = server;
                }
                eventRuntimeStatus = "listening";
                if (!loggedEventListening || needRecoveredLog) {
                    loggedEventListening = true;
                    needRecoveredLog = false;
                    BlackBox.note("BT event bridge: RFCOMM event channel listening");
                }
                backoffMs = 2_000L;
                while (gen == generation && !Thread.currentThread().isInterrupted()) {
                    BluetoothSocket client = server.accept();
                    if (client != null) {
                        handleEventClient(appCtx, client, gen);
                    }
                }
            } catch (SecurityException se) {
                eventRuntimeStatus = "unsupported:SecurityException";
                return;
            } catch (IOException | RuntimeException e) {
                if (gen != generation || loggedUnsupported || Thread.currentThread().isInterrupted()) {
                    return;
                }
                String errName = e.getClass().getSimpleName();
                eventRuntimeStatus = "retrying:" + errName;
                if (!needRecoveredLog) {
                    needRecoveredLog = true;
                    BlackBox.note("BT event bridge: listen error (" + errName + "), retrying in " + backoffMs + "ms");
                }
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                backoffMs = Math.min(30_000L, backoffMs * 2L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } finally {
                synchronized (LOCK) {
                    if (activeEventServerSocket == server) {
                        activeEventServerSocket = null;
                    }
                }
                if (server != null) {
                    try {
                        server.close();
                    } catch (IOException | RuntimeException ignored) {
                    }
                }
            }
        }
    }

    private static void handleEventClient(Context appCtx, BluetoothSocket socket, long gen) {
        Thread reader = new Thread(() -> {
            try (BluetoothSocket s = socket) {
                ScheduledFuture<?> authGuard = SOCKET_WATCHDOG.schedule(
                        () -> closeQuietly(s), REQ_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                final Frame req;
                try {
                    req = readFrame(s.getInputStream(), 1024);
                } finally {
                    authGuard.cancel(false);
                }
                JsonElement el = JsonParser.parseString(req.json);
                if (!el.isJsonObject()) {
                    return;
                }
                JsonObject obj = el.getAsJsonObject();
                String providedAuth = obj.has("auth") && obj.get("auth").isJsonPrimitive()
                        ? obj.get("auth").getAsString() : "";
                String topic = AlertStore.of(appCtx).topic();
                if (!verifyAuthToken(topic, providedAuth)) {
                    return;
                }
                BluetoothSocket prev;
                synchronized (EVENT_WRITE_LOCK) {
                    if (gen != generation) {
                        return;
                    }
                    prev = activeEventClientSocket;
                    activeEventClientSocket = s;
                    OutputStream out = s.getOutputStream();
                    out.write(formatEventLine("hello", System.currentTimeMillis() / 1000L)
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                if (prev != null && prev != s) {
                    closeQuietly(prev);
                }
                recordOwnerBtAuthenticated();
                com.kooo.evcam.voice.FloatingVoiceMicOverlay.notifyConnectionChanged();
                // Trigger auto HUD mirror at most once per event-channel session (not on every RPC).
                com.kooo.evcam.hudnav.HudMirror.onBluetoothConnected(appCtx);
                // Block until peer disconnects or server generation advances.
                InputStream in = s.getInputStream();
                while (gen == generation && in.read() != -1) {
                    // Ignore keepalive bytes.
                }
            } catch (Throwable ignored) {
            } finally {
                boolean cleared = false;
                synchronized (EVENT_WRITE_LOCK) {
                    if (activeEventClientSocket == socket) {
                        activeEventClientSocket = null;
                        cleared = true;
                    }
                }
                if (cleared) {
                    com.kooo.evcam.voice.FloatingVoiceMicOverlay.notifyConnectionChanged();
                }
            }
        }, "CarBtEventClient");
        reader.setDaemon(true);
        reader.start();
    }

    private static boolean hasBluetoothConnectPermission(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    @SuppressLint("MissingPermission")
    private static void runAcceptLoop(Context appCtx, long gen) {
        long backoffMs = 2_000L;
        int initialFailures = 0;
        while (gen == generation && !Thread.currentThread().isInterrupted()) {
            BluetoothServerSocket server = null;
            try {
                awaitUpgradeBindGrace();
                BluetoothManager mgr = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = mgr != null ? mgr.getAdapter() : null;
                if (adapter == null || !adapter.isEnabled()) {
                    runtimeStatus = "bt_off";
                    Thread.sleep(5_000L);
                    continue;
                }
                server = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, BRIDGE_UUID);
                synchronized (LOCK) {
                    if (gen != generation) {
                        server.close();
                        return;
                    }
                    activeServerSocket = server;
                }
                runtimeStatus = "listening";
                backoffMs = 2_000L;
                initialFailures = 0;
                if (!loggedListening) {
                    loggedListening = true;
                    BlackBox.note("BT bridge: RFCOMM local channel listening");
                }
                while (gen == generation && !Thread.currentThread().isInterrupted()) {
                    BluetoothSocket client = server.accept();
                    if (client != null) {
                        CLIENT_POOL.execute(() -> handleClient(appCtx, client));
                    }
                }
            } catch (SecurityException se) {
                runtimeStatus = "unsupported:SecurityException";
                noteUnsupportedOnce("SecurityException");
                return;
            } catch (IOException | RuntimeException e) {
                if (gen != generation || Thread.currentThread().isInterrupted()) {
                    return;
                }
                // Allow several transient bind retries right after boot / APK upgrade before giving up
                if (!loggedListening && ++initialFailures >= 6) {
                    String errName = e.getClass().getSimpleName();
                    runtimeStatus = "unsupported:" + errName;
                    noteUnsupportedOnce(errName);
                    return;
                }
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                backoffMs = Math.min(30_000L, backoffMs * 2L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } finally {
                synchronized (LOCK) {
                    if (activeServerSocket == server) {
                        activeServerSocket = null;
                    }
                }
                if (server != null) {
                    try {
                        server.close();
                    } catch (IOException | RuntimeException ignored) {
                    }
                }
            }
        }
    }

    private static void noteUnsupportedOnce(String reason) {
        if (!loggedUnsupported) {
            loggedUnsupported = true;
            BlackBox.note("BT bridge: head unit does not support RFCOMM server (" + reason + "), falling back to ntfy");
        }
    }

    private static void closeQuietly(BluetoothSocket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException | RuntimeException ignored) {
            }
        }
    }

    static long drainTimeoutMsFor(byte[] binary) {
        return (binary != null && binary.length > 0) ? 30_000L : 2_000L;
    }

    private static void writeFrameGuarded(BluetoothSocket s, String json, byte[] binary) throws IOException {
        long timeoutMs = (binary != null && binary.length > 0) ? 20_000L : 5_000L;
        ScheduledFuture<?> guard = SOCKET_WATCHDOG.schedule(
                () -> closeQuietly(s), timeoutMs, TimeUnit.MILLISECONDS);
        try {
            writeFrame(s.getOutputStream(), json, binary);
        } finally {
            guard.cancel(false);
        }
    }

    /**
     * Waits for the phone client to finish reading our reply frame and close its RFCOMM socket
     * (signaled by EOF / IOException on {@code in.read()}). On Android Classic Bluetooth RFCOMM,
     * calling {@code socket.close()} immediately after flushing a 100-512 KB payload sends an
     * RFCOMM DISC that drops in-flight TX-buffer bytes before the phone receives them.
     */
    static void waitForClientDrain(InputStream in, Runnable closeOnTimeout, long timeoutMs) {
        if (in == null || timeoutMs <= 0L) {
            return;
        }
        ScheduledFuture<?> guard = SOCKET_WATCHDOG.schedule(
                closeOnTimeout != null ? closeOnTimeout : () -> { },
                timeoutMs,
                TimeUnit.MILLISECONDS
        );
        try {
            while (in.read() != -1) {
                // Drain any unexpected trailing byte until the client closes after reading the frame.
            }
        } catch (IOException | RuntimeException ignored) {
            // Peer closed or safety timer closed the socket; drain complete.
        } finally {
            guard.cancel(false);
        }
    }

    /**
     * Returns {@code true} for bulk/multi-chunk OpenZeekr BT commands that benefit from pausing
     * Radxa HUD streaming, while leaving lightweight live RPCs (like {@code hud_cfg} slider drags)
     * unpaused so the Waze HUD stays live during adjustment.
     */
    public static boolean shouldYieldRadxaHudFor(SnapshotCommands.CommandKind kind) {
        if (kind == null) {
            return false;
        }
        switch (kind) {
            case DIAG_JSON:
            case PARK_PHOTO:
            case USB_LIST:
            case USB_PHOTO:
            case USB_VIDEO_LIST:
            case USB_VIDEO_FIND:
            case USB_VIDEO_THUMB:
            case USB_VIDEO_CLIP:
            case USB_VIDEO_CHUNK:
            case SNAP:
            case ENHANCE:
            case EVENT:
            case SYNC_LOGS:
            case SAVE_DETER_AUDIO:
            case VOICE_AUDIO_FETCH:
                return true;
            default:
                return false;
        }
    }

    private static void handleClient(Context appCtx, BluetoothSocket socket) {
        final long startedAtMs = android.os.SystemClock.elapsedRealtime();
        String cmdLabel = "unknown";
        boolean yieldedRadxa = false;
        try (BluetoothSocket s = socket) {
            ScheduledFuture<?> reqGuard = SOCKET_WATCHDOG.schedule(
                    () -> closeQuietly(s), REQ_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            final Frame req;
            try {
                req = readFrame(s.getInputStream(), MAX_REQ_BIN_BYTES);
            } finally {
                reqGuard.cancel(false);
            }
            JsonElement el = JsonParser.parseString(req.json);
            if (!el.isJsonObject()) {
                writeFrameGuarded(s,
                        buildReplyJson(false, "", "", "Invalid request", "Malformed JSON", 0L), null);
                waitForClientDrain(s.getInputStream(), () -> closeQuietly(s), drainTimeoutMsFor(null));
                return;
            }
            JsonObject obj = el.getAsJsonObject();
            String providedAuth = obj.has("auth") && obj.get("auth").isJsonPrimitive()
                    ? obj.get("auth").getAsString() : "";
            String topic = AlertStore.of(appCtx).topic();
            if (!verifyAuthToken(topic, providedAuth)) {
                writeFrameGuarded(s,
                        buildReplyJson(false, "", "", "Unauthorized", "Auth token mismatch", 0L), null);
                waitForClientDrain(s.getInputStream(), () -> closeQuietly(s), drainTimeoutMsFor(null));
                return;
            }
            recordOwnerBtAuthenticated();
            boolean wantPaced = obj.has("paced")
                    && obj.get("paced").isJsonPrimitive()
                    && obj.get("paced").getAsBoolean();
            // Default to MAX_PACED_CHUNK_BYTES (8 KB) when older clients omit pacedChunkBytes.
            int pacedSliceBytes = MAX_PACED_CHUNK_BYTES;
            if (obj.has("pacedChunkBytes") && obj.get("pacedChunkBytes").isJsonPrimitive()) {
                try {
                    pacedSliceBytes = resolvePacedChunkBytes(obj.get("pacedChunkBytes").getAsInt());
                } catch (RuntimeException ignored) {
                    pacedSliceBytes = PACED_CHUNK_BYTES;
                }
            }

            long nowSec = System.currentTimeMillis() / 1000L;
            boolean hasBin = req.binary != null && req.binary.length > 0;
            SnapshotCommands.CommandSpec spec =
                    SnapshotCommands.CommandSpec.parseDirectJson(req.json, nowSec, hasBin);
            if (spec == null) {
                writeFrameGuarded(s,
                        buildReplyJson(false, "", "", "Invalid command", "Command rejected or expired", 0L), null);
                waitForClientDrain(s.getInputStream(), () -> closeQuietly(s), drainTimeoutMsFor(null));
                return;
            }
            cmdLabel = spec.kind.wire;
            boolean newlyPausedRadxa = false;
            if (shouldYieldRadxaHudFor(spec.kind)) {
                newlyPausedRadxa = com.kooo.evcam.hudnav.RadxaHudClient.beginBtYield();
                yieldedRadxa = true;
            }

            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<Frame> replyRef = new AtomicReference<>();
            SnapshotCommands.dispatchLocalBridgeCommand(spec, hasBin ? req.binary : null,
                    (ok, reqId, tags, title, message, cfgVersion, binary) -> {
                        String replyJson = buildReplyJson(ok, reqId, tags, title, message, cfgVersion);
                        replyRef.compareAndSet(null, new Frame(replyJson, binary));
                        latch.countDown();
                    });

            long waitSec = timeoutSecondsFor(spec.kind);
            boolean completed = latch.await(waitSec, TimeUnit.SECONDS);
            Frame reply = completed ? replyRef.get() : null;
            if (reply == null) {
                reply = new Frame(
                        buildReplyJson(false, spec.reqId, "", "Timed out", "Car handler timed out", 0L),
                        null);
            }
            if (newlyPausedRadxa && reply.binary != null && reply.binary.length > pacedSliceBytes) {
                // Brief grace drain so any in-flight 512 B Radxa chunk clears before bulk TX starts.
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            if (wantPaced && reply.binary != null && reply.binary.length > pacedSliceBytes) {
                long txStartMs = android.os.SystemClock.elapsedRealtime();
                writeFramePaced(s.getOutputStream(), s.getInputStream(), () -> closeQuietly(s),
                        reply.json, reply.binary, pacedSliceBytes);
                long txElapsedMs = Math.max(0L, android.os.SystemClock.elapsedRealtime() - txStartMs);
                BlackBox.note("BT bridge: paced " + cmdLabel + " " + (reply.binary.length / 1024) + " kB"
                        + " in " + txElapsedMs + "ms (" + (pacedSliceBytes / 1024) + "KB)");
            } else {
                writeFrameGuarded(s, reply.json, reply.binary);
                waitForClientDrain(s.getInputStream(), () -> closeQuietly(s), drainTimeoutMsFor(reply.binary));
            }
        } catch (Throwable t) {
            long elapsedMs = Math.max(0L, android.os.SystemClock.elapsedRealtime() - startedAtMs);
            BlackBox.note("BT bridge error (" + cmdLabel + ", " + elapsedMs + "ms): "
                    + t.getClass().getSimpleName()
                    + (t.getMessage() != null ? " " + t.getMessage() : ""));
        } finally {
            if (yieldedRadxa) {
                com.kooo.evcam.hudnav.RadxaHudClient.endBtYield();
            }
        }
    }

    static long timeoutSecondsFor(SnapshotCommands.CommandKind kind) {
        if (kind == SnapshotCommands.CommandKind.SNAP
                || kind == SnapshotCommands.CommandKind.ENHANCE
                || kind == SnapshotCommands.CommandKind.EVENT
                || kind == SnapshotCommands.CommandKind.DIAG_JSON
                || kind == SnapshotCommands.CommandKind.PARK_PHOTO
                || kind == SnapshotCommands.CommandKind.USB_PHOTO
                || kind == SnapshotCommands.CommandKind.USB_VIDEO_LIST
                || kind == SnapshotCommands.CommandKind.USB_VIDEO_THUMB
                || kind == SnapshotCommands.CommandKind.USB_VIDEO_CLIP) {
            return 28L;
        }
        if (kind == SnapshotCommands.CommandKind.SECURE_ALL
                || kind == SnapshotCommands.CommandKind.TEST_DETER
                || kind == SnapshotCommands.CommandKind.WARN
                || kind == SnapshotCommands.CommandKind.WARN_AUDIO
                || kind == SnapshotCommands.CommandKind.SAVE_DETER_AUDIO
                || kind == SnapshotCommands.CommandKind.USB_VIDEO_CHUNK) {
            return 18L;
        }
        return 10L;
    }
}
