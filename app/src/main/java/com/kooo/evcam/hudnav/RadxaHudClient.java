/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.Display;

import com.kooo.evcam.AppConfig;
import com.kooo.evcam.AppLog;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.zeekr.HudScreen;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Automatic client for the Radxa Zero 3W ({@code aa-proxy-rs}) live Waze cluster media tap
 * ({@code tcp://<radxa-sta0-ip>:12346}) over the Zeekr 7X's built-in Car Wi-Fi Hotspot.
 *
 * <ul>
 *   <li>Runs ONLY while the head-unit screen is ON and {@link AppConfig#isRadxaHudEnabled()} is
 *       true (zero parked battery drain).</li>
 *   <li>Auto-discovers the Radxa on the car hotspot: cached IP -> {@code /proc/net/arp} matching
 *       fixed {@code sta0} MAC {@value #RADXA_STA_MAC} -> fast parallel port {@value #MEDIA_TAP_PORT}
 *       subnet scan, verified by MPEG-TS sync byte {@code 0x47}.</li>
 *   <li>Keeps Display 3 clean/detached while AA is idle (null TS packets); attaches
 *       {@link HudNavWindow} automatically on the first decoded Waze H.264 frame, auto-trims the
 *       Zeekr 7X's right-side {@code 167/800} cluster margin, and detaches cleanly on silence.</li>
 * </ul>
 */
public final class RadxaHudClient implements ScreenState.Listener {

    private static final String TAG = "RadxaHudClient";
    private static final String PREFS = "radxa_hud_client";
    private static final String KEY_CACHED_HOST = "cached_host";

    /** Fixed locally-administered MAC assigned to the Radxa's virtual {@code sta0} interface. */
    public static final String RADXA_STA_MAC = "02:aa:7a:03:00:01";
    /** {@code aa-proxy-rs} default cluster video tap port ({@code media_dump_base_port 12345 + 1}). */
    public static final int MEDIA_TAP_PORT = 12346;
    /** Zeekr 7X native cluster SDR right margin ({@code widthMargin=167} of {@code 800 px}). */
    public static final float ZEEKR_CLUSTER_RIGHT_TRIM_FRAC = 167f / 800f;

    /** Zeekr 7X Qualcomm T-Box 5 GHz Car Hotspot subnet (e.g. Radxa sta0 = 192.168.225.12). */
    public static final String ZEEKR_TBOX_HOTSPOT_PREFIX = "192.168.225.";

    private static final int DEFAULT_WIDTH = 800;
    private static final int DEFAULT_HEIGHT = 480;
    private static final int PROBE_CONNECT_TIMEOUT_MS = 350;
    private static final int VERIFY_READ_TIMEOUT_MS = 1_500;
    private static final int STREAM_SO_TIMEOUT_MS = 2_000;
    private static final long IDLE_DETACH_MS = 6_000L;
    private static final long REDISCOVER_BACKOFF_MS = 3_500L;
    private static final int SCAN_THREADS = 32;

    private static final Object LOCK = new Object();
    private static volatile RadxaHudClient instance;

    private final Context appCtx;
    private volatile boolean running;
    private volatile long generation;
    private volatile Socket activeSocket;
    private volatile HudNavWindow activeWindow;
    private volatile String statusSummary = "Waiting for Radxa on car hotspot";
    private volatile String connectedHost = "";
    private volatile String lastScanDebug = "";
    private volatile String lastLoggedScanKey = "";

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
            } else if (!ScreenState.dark()) {
                client.startWorker();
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
                c.startWorker();
            } else {
                c.statusSummary = "Ready (screen off)";
            }
        } else {
            c.stopWorker("Disabled");
        }
    }

    public static String getStatusSummary() {
        RadxaHudClient c = instance;
        return c != null ? c.statusSummary : "Not initialized";
    }

    public static String getConnectedHost() {
        RadxaHudClient c = instance;
        return c != null ? c.connectedHost : "";
    }

    public static String getScanDebug() {
        RadxaHudClient c = instance;
        return c != null ? c.lastScanDebug : "";
    }

    @Override
    public void onScreenOn() {
        if (new AppConfig(appCtx).isRadxaHudEnabled()) {
            startWorker();
        }
    }

    @Override
    public void onScreenOff() {
        stopWorker("Screen off");
    }

    private void startWorker() {
        final long gen;
        synchronized (LOCK) {
            if (running) return;
            running = true;
            gen = ++generation;
            statusSummary = "Scanning car hotspot...";
        }
        Thread t = new Thread(() -> runLoop(gen), "radxa-hud-client-" + gen);
        t.setDaemon(true);
        t.start();
    }

    private void stopWorker(String reason) {
        Socket s;
        HudNavWindow w;
        synchronized (LOCK) {
            running = false;
            generation++;
            s = activeSocket;
            activeSocket = null;
            w = activeWindow;
            activeWindow = null;
            connectedHost = "";
            statusSummary = reason;
        }
        closeQuietly(s);
        detachWindow(w);
    }

    private void runLoop(long gen) {
        AppLog.i(TAG, "Radxa HUD client started (port " + MEDIA_TAP_PORT + ")");
        while (running && gen == generation) {
            if (HudNavServer.hasActiveTcpClient()) {
                detachActiveWindow();
                statusSummary = "Paused (OpenZeekr TCP HUD active)";
                sleepQuietly(2_000L);
                continue;
            }
            statusSummary = "Scanning car hotspot...";
            String host = discoverRadxaHost(gen);
            if (!running || gen != generation) {
                break;
            }
            if (host == null) {
                statusSummary = "Waiting for Radxa on car hotspot";
                sleepQuietly(REDISCOVER_BACKOFF_MS);
                continue;
            }
            saveCachedHost(host);
            connectedHost = host;
            BlackBox.note("Radxa HUD: connected to " + host + ":" + MEDIA_TAP_PORT);
            streamFromHost(host, gen);
            connectedHost = "";
            detachActiveWindow();
            if (running && gen == generation) {
                sleepQuietly(1_500L);
            }
        }
        detachActiveWindow();
        AppLog.i(TAG, "Radxa HUD client stopped");
    }

    private void streamFromHost(String host, long gen) {
        Socket socket = null;
        try {
            socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(STREAM_SO_TIMEOUT_MS);
            socket.connect(new InetSocketAddress(host, MEDIA_TAP_PORT), 2_000);
            synchronized (LOCK) {
                if (!running || gen != generation) {
                    closeQuietly(socket);
                    return;
                }
                activeSocket = socket;
            }
            statusSummary = "Connected (" + host + ") · waiting for Waze/AA";

            final byte[][] latestCsd = new byte[1][];
            final int[] latestDims = new int[]{DEFAULT_WIDTH, DEFAULT_HEIGHT};
            final long[] lastVideoFrameMs = new long[]{0L};
            final boolean[] loggedActive = new boolean[]{false};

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
                    lastVideoFrameMs[0] = SystemClock.elapsedRealtime();
                    HudNavWindow w = ensureWindowAttached(gen, latestDims[0], latestDims[1], latestCsd[0]);
                    if (w != null) {
                        if (!loggedActive[0]) {
                            loggedActive[0] = true;
                            statusSummary = "Streaming from " + host;
                            BlackBox.note("Radxa HUD: Waze cluster stream active (" + latestDims[0] + "x" + latestDims[1] + ")");
                        }
                        w.onVideoFrame(ptsUs, accessUnit);
                    }
                }
            }, DEFAULT_WIDTH, DEFAULT_HEIGHT);

            InputStream in = socket.getInputStream();
            byte[] buf = new byte[188 * 32];
            while (running && gen == generation && !socket.isClosed()) {
                if (HudNavServer.hasActiveTcpClient()) {
                    detachActiveWindow();
                    return;
                }
                int n;
                try {
                    n = in.read(buf);
                } catch (SocketTimeoutException timeout) {
                    n = 0;
                }
                if (n < 0) {
                    break;
                }
                if (n > 0) {
                    demuxer.feed(buf, 0, n);
                }
                // Auto-hide Display 3 when AA disconnects and aa-proxy-rs emits only null TS packets.
                if (activeWindow != null && lastVideoFrameMs[0] > 0L
                        && (SystemClock.elapsedRealtime() - lastVideoFrameMs[0]) >= IDLE_DETACH_MS) {
                    AppLog.i(TAG, "Radxa HUD stream idle for " + IDLE_DETACH_MS + " ms -> detaching Display 3");
                    BlackBox.note("Radxa HUD: stream idle -> detached");
                    detachActiveWindow();
                    loggedActive[0] = false;
                    statusSummary = "Connected (" + host + ") · waiting for Waze/AA";
                }
            }
            demuxer.flush();
        } catch (IOException e) {
            AppLog.i(TAG, "Radxa HUD stream ended (" + host + "): " + e.getMessage());
        } catch (Throwable t) {
            AppLog.w(TAG, "Radxa HUD unexpected error", t);
        } finally {
            synchronized (LOCK) {
                if (activeSocket == socket) {
                    activeSocket = null;
                }
            }
            closeQuietly(socket);
        }
    }

    private HudNavWindow ensureWindowAttached(long gen, int width, int height, byte[] csd) {
        HudNavWindow existing = activeWindow;
        if (existing != null) {
            return existing;
        }
        Display hudDisplay = HudScreen.find(appCtx);
        if (hudDisplay == null) {
            statusSummary = "Connected (" + connectedHost + ") · HUD display unavailable";
            return null;
        }
        HudNavWindow created = HudNavServer.createWindowOnMainStatic(appCtx, hudDisplay, msg ->
                AppLog.d(TAG, "Radxa HUD window: " + msg));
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

    // ------------------------------------------------------------------ Auto-Discovery

    static final class LocalWifiSubnet {
        final String ifaceName;
        final String selfIp;
        final String prefix24;

        LocalWifiSubnet(String ifaceName, String selfIp, String prefix24) {
            this.ifaceName = ifaceName;
            this.selfIp = selfIp;
            this.prefix24 = prefix24;
        }

        @Override
        public String toString() {
            return ifaceName + ":" + selfIp;
        }
    }

    private String discoverRadxaHost(long gen) {
        List<LocalWifiSubnet> subnets = mergeWithZeekrTboxSubnet(findWifiHotspotSubnets());
        String cached = loadCachedHost();

        StringBuilder diag = new StringBuilder();
        diag.append("ifaces=").append(subnets)
                .append(" cached=").append(cached == null || cached.isEmpty() ? "none" : cached);

        // 1. Fast path: try cached last-known IP first.
        if (cached != null && !cached.isEmpty() && verifyMpegTsEndpoint(cached, MEDIA_TAP_PORT)) {
            recordScanDebug(diag + " -> hit(cached) " + cached);
            return cached;
        }
        if (!running || gen != generation) return null;

        // 2. Fast parallel probe across Zeekr T-Box hotspot (192.168.225.0/24) + Wi-Fi/Hotspot subnets.
        // Skips /proc/net/arp because Android 12+ SELinux blocks untrusted_app reads on proc_net.
        for (LocalWifiSubnet sub : subnets) {
            if (!running || gen != generation) return null;
            String found = scanSubnetForRadxa(sub, gen);
            if (found != null) {
                recordScanDebug(diag + " -> hit(scan " + sub.ifaceName + ") " + found);
                return found;
            }
        }
        String sampleErr = probeErrorSummary(ZEEKR_TBOX_HOTSPOT_PREFIX + "12", MEDIA_TAP_PORT);
        recordScanDebug(diag + " -> none (sample .225.12: " + sampleErr + ")");
        return null;
    }

    static List<LocalWifiSubnet> mergeWithZeekrTboxSubnet(List<LocalWifiSubnet> detected) {
        List<LocalWifiSubnet> out = new ArrayList<>();
        boolean hasTbox = false;
        if (detected != null) {
            for (LocalWifiSubnet sub : detected) {
                if (ZEEKR_TBOX_HOTSPOT_PREFIX.equals(sub.prefix24)) {
                    hasTbox = true;
                    break;
                }
            }
        }
        if (!hasTbox) {
            out.add(new LocalWifiSubnet("tbox", ZEEKR_TBOX_HOTSPOT_PREFIX + "1", ZEEKR_TBOX_HOTSPOT_PREFIX));
        }
        if (detected != null) {
            out.addAll(detected);
        }
        return out;
    }

    private static String probeErrorSummary(String host, int port) {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress(host, port), PROBE_CONNECT_TIMEOUT_MS);
            s.setSoTimeout(VERIFY_READ_TIMEOUT_MS);
            int first = s.getInputStream().read();
            return "connected firstByte=0x" + Integer.toHexString(first & 0xFF);
        } catch (Throwable t) {
            String msg = t.getMessage();
            return t.getClass().getSimpleName() + (msg != null ? ":" + msg : "");
        } finally {
            closeQuietly(s);
        }
    }

    private void recordScanDebug(String summary) {
        lastScanDebug = summary;
        if (!summary.equals(lastLoggedScanKey)) {
            lastLoggedScanKey = summary;
            AppLog.i(TAG, "Radxa HUD discovery: " + summary);
            BlackBox.note("Radxa HUD discovery: " + summary);
        }
    }

    private String scanSubnetForRadxa(LocalWifiSubnet subnet, long gen) {
        List<String> targets = buildScanTargets(subnet.prefix24, subnet.selfIp);
        if (targets.isEmpty()) return null;
        ExecutorService pool = Executors.newFixedThreadPool(SCAN_THREADS, r -> {
            Thread t = new Thread(r, "radxa-scan");
            t.setDaemon(true);
            return t;
        });
        AtomicReference<String> hit = new AtomicReference<>(null);
        CountDownLatch latch = new CountDownLatch(targets.size());
        try {
            for (String ip : targets) {
                pool.execute(() -> {
                    try {
                        if (hit.get() != null || !running || gen != generation) {
                            return;
                        }
                        if (verifyMpegTsEndpoint(ip, MEDIA_TAP_PORT)) {
                            hit.compareAndSet(null, ip);
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            }
            // Wait up to 4.5s for scan completion or early hit.
            long deadline = SystemClock.elapsedRealtime() + 4_500L;
            while (hit.get() == null && running && gen == generation
                    && SystemClock.elapsedRealtime() < deadline) {
                if (latch.await(100L, TimeUnit.MILLISECONDS)) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }
        return hit.get();
    }

    static List<String> buildScanTargets(String prefixDot, String selfIp) {
        if (prefixDot == null || prefixDot.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>(254);
        for (int host = 1; host <= 254; host++) {
            String ip = prefixDot + host;
            if (!ip.equals(selfIp)) {
                out.add(ip);
            }
        }
        return out;
    }

    /**
     * Connects briefly to {@code host:port} and checks that the stream begins with MPEG-TS sync
     * byte {@code 0x47} so unrelated devices on the hotspot are never mistaken for {@code aa-proxy-rs}.
     */
    static boolean verifyMpegTsEndpoint(String host, int port) {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress(host, port), PROBE_CONNECT_TIMEOUT_MS);
            s.setSoTimeout(VERIFY_READ_TIMEOUT_MS);
            InputStream in = s.getInputStream();
            int first = in.read();
            return first == (MpegTsH264Demuxer.TS_SYNC_BYTE & 0xFF);
        } catch (Throwable ignored) {
            return false;
        } finally {
            closeQuietly(s);
        }
    }

    private static List<String> readArpCandidates() {
        List<String> lines = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/net/arp"))) {
            String line;
            while ((line = br.readLine()) != null) {
                lines.add(line);
            }
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
        return parseArpLines(lines, RADXA_STA_MAC);
    }

    /**
     * Pure helper parsing {@code /proc/net/arp} lines, placing any entry whose MAC matches
     * {@code preferredMac} first, followed by other active private-IPv4 neighbors.
     */
    static List<String> parseArpLines(List<String> lines, String preferredMac) {
        if (lines == null || lines.isEmpty()) return Collections.emptyList();
        String wantMac = preferredMac == null ? "" : preferredMac.trim().toLowerCase(Locale.US);
        List<String> preferred = new ArrayList<>();
        List<String> others = new ArrayList<>();
        for (String line : lines) {
            if (line == null) continue;
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("IP")) continue;
            String[] parts = trimmed.split("\\s+");
            if (parts.length < 4) continue;
            String ip = parts[0];
            String flags = parts[2];
            String mac = parts[3].toLowerCase(Locale.US);
            if ("0x0".equals(flags) || "00:00:00:00:00:00".equals(mac)) continue;
            if (!isPrivateIpv4(ip)) continue;
            if (!wantMac.isEmpty() && wantMac.equals(mac)) {
                if (!preferred.contains(ip)) preferred.add(ip);
            } else {
                if (!others.contains(ip)) others.add(ip);
            }
        }
        List<String> out = new ArrayList<>(preferred.size() + others.size());
        out.addAll(preferred);
        out.addAll(others);
        return out;
    }

    /**
     * Returns {@code true} only for real Wi-Fi / Hotspot interfaces ({@code wlan*}, {@code ap*},
     * {@code swlan*}, {@code softap*}), excluding internal Zeekr QNX/Android {@code veth},
     * {@code vlan*}, {@code vt*}, and cellular {@code rmnet*} interfaces.
     */
    static boolean isWifiOrHotspotInterface(String ifaceName) {
        if (ifaceName == null || ifaceName.isEmpty()) return false;
        String n = ifaceName.toLowerCase(Locale.US);
        return n.startsWith("wlan")
                || n.startsWith("ap")
                || n.startsWith("swlan")
                || n.contains("softap")
                || n.startsWith("p2p");
    }

    /**
     * Finds private IPv4 subnets on Wi-Fi / Hotspot interfaces only (e.g. Zeekr 7X's
     * {@code wlan2:192.168.5.2}), prioritizing explicit AP interfaces first.
     */
    static List<LocalWifiSubnet> findWifiHotspotSubnets() {
        List<LocalWifiSubnet> apFirst = new ArrayList<>();
        List<LocalWifiSubnet> wlanOther = new ArrayList<>();
        Set<String> seenPrefixes = new LinkedHashSet<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() == null ? "" : nif.getName();
                if (!isWifiOrHotspotInterface(name)) continue;
                String lower = name.toLowerCase(Locale.US);
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    InetAddress addr = ia.getAddress();
                    if (!(addr instanceof Inet4Address)) continue;
                    String ip = addr.getHostAddress();
                    if (!isPrivateIpv4(ip)) continue;
                    String prefix = ipv4Prefix24(ip);
                    if (prefix == null || !seenPrefixes.add(prefix)) continue;
                    LocalWifiSubnet entry = new LocalWifiSubnet(name, ip, prefix);
                    boolean explicitAp = lower.startsWith("ap")
                            || lower.startsWith("swlan")
                            || lower.contains("softap");
                    if (explicitAp) {
                        apFirst.add(entry);
                    } else {
                        wlanOther.add(entry);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        List<LocalWifiSubnet> result = new ArrayList<>(apFirst.size() + wlanOther.size());
        result.addAll(apFirst);
        result.addAll(wlanOther);
        return result;
    }

    static boolean isPrivateIpv4(String ip) {
        if (ip == null) return false;
        String[] p = ip.split("\\.");
        if (p.length != 4) return false;
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            int c = Integer.parseInt(p[2]);
            int d = Integer.parseInt(p[3]);
            if (a < 0 || a > 255 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255) {
                return false;
            }
            return a == 10 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31);
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    static String ipv4Prefix24(String ip) {
        if (ip == null) return null;
        int lastDot = ip.lastIndexOf('.');
        return lastDot > 0 ? ip.substring(0, lastDot + 1) : null;
    }

    private String loadCachedHost() {
        SharedPreferences p = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return p.getString(KEY_CACHED_HOST, "");
    }

    private void saveCachedHost(String host) {
        if (host == null || host.isEmpty()) return;
        SharedPreferences p = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit().putString(KEY_CACHED_HOST, host).apply();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
