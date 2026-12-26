/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.zeekr;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.util.Size;
import android.view.Display;

import com.kooo.evcam.AppConfig;
import com.kooo.evcam.AppLog;
import com.kooo.evcam.StorageHelper;
import com.kooo.evcam.camera.StepStats;
import com.kooo.evcam.screen.DisplayWatch;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.screen.VehicleScreen;
import com.kooo.evcam.telemetry.Readings;
import com.kooo.evcam.telemetry.Signal;
import com.kooo.evcam.telemetry.Telemetry;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Collects a read-only, English plain-text diagnostics report covering hardware, cameras,
 * displays, physical screen state, BlackBox timeline, storage, settings, vehicle signals,
 * remote bridge / keep-alive status, recent recordings, and logs.
 */
public final class DiagnosticsCollector {

    private static final String TAG = "DiagnosticsCollector";

    private static final int LOGCAT_MAX_LINES = 400;
    private static final int LOGCAT_READ_LINES = 4000;
    private static final int APP_WARNINGS_MAX = 150;

    private DiagnosticsCollector() {
    }

    /**
     * Generates the full diagnostics report in English. Call from a background thread.
     */
    public static String collect(Context context) {
        StringBuilder sb = new StringBuilder();
        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());

        sb.append("========================================").append('\n');
        sb.append(" Zeekr Shortcut (Car) Diagnostics Report").append('\n');
        sb.append(" Generated: ").append(now).append('\n');
        sb.append("========================================").append('\n').append('\n');

        Timings timings = new Timings();
        timings.run("device", () -> appendDevice(sb));
        timings.run("cameras", () -> appendCameras(sb, context));
        timings.run("frame rates", () -> appendPreviewFrameRates(sb));
        timings.run("stall watch", () -> appendStallWatch(sb, context));
        timings.run("multi mapping", () -> appendMultiMapping(sb, context));
        timings.run("displays", () -> appendDisplays(sb, context));
        timings.run("screen", () -> appendScreen(sb));
        timings.run("black box", () -> appendBlackBox(sb, context));
        timings.run("storage", () -> appendStorage(sb, context));
        timings.run("footage audio", () -> appendFootageAudio(sb, context));
        timings.run("drive sound", () -> appendDriveSound(sb));
        timings.run("smart buttons", () -> appendSmartButtons(sb, context));
        timings.run("config", () -> appendConfig(sb, context));
        timings.run("vehicle signals", () -> appendVehicleSignals(sb));
        timings.run("remote bridge", () -> appendRemoteBridge(sb, context));
        timings.run("ihvac seat/vent", () -> appendHvacSeatVentProbe(sb));
        timings.run("rain/wiper probe", () -> appendRainWiperProbe(sb));
        timings.run("chassis/drive probe", () -> appendChassisDriveProbe(sb));
        timings.run("lane transforms", () -> appendLaneTransforms(sb, context));
        timings.run("share", () -> com.kooo.evcam.share.ShareDiagnostics.appendTo(sb, context));
        timings.run("recordings", () -> RecentRecordings.appendTo(sb, context));
        timings.run("logcat", () -> appendLogcat(sb));
        timings.run("app warnings", () -> appendAppWarnings(sb, context));

        String took = timings.describe();
        sb.append('\n').append("## Section Timings (slowest first)").append('\n').append(took).append('\n');
        AppLog.i(TAG, "report sections: " + took.replace('\n', ' '));

        sb.append('\n').append("===== End of Report =====").append('\n');
        return sb.toString();
    }

    // ------------------------------------------------------------------

    private static final class Timings {
        private final List<String> names = new ArrayList<>();
        private final List<Long> millis = new ArrayList<>();
        private long total;

        void run(String name, Runnable section) {
            long start = android.os.SystemClock.uptimeMillis();
            try {
                section.run();
            } finally {
                long took = android.os.SystemClock.uptimeMillis() - start;
                names.add(name);
                millis.add(took);
                total += took;
            }
        }

        String describe() {
            Integer[] order = new Integer[names.size()];
            for (int i = 0; i < order.length; i++) {
                order[i] = i;
            }
            Arrays.sort(order, (a, b) -> Long.compare(millis.get(b), millis.get(a)));
            StringBuilder out = new StringBuilder("total " + total + "ms");
            for (int i : order) {
                out.append('\n').append("  ").append(names.get(i)).append(' ')
                        .append(millis.get(i)).append("ms");
            }
            return out.toString();
        }
    }

    private static void appendDevice(StringBuilder sb) {
        sb.append("## 1. Device").append('\n');
        sb.append("Manufacturer: ").append(Build.MANUFACTURER).append('\n');
        sb.append("Model:        ").append(Build.MODEL).append('\n');
        sb.append("Device:       ").append(Build.DEVICE).append('\n');
        sb.append("Product:      ").append(Build.PRODUCT).append('\n');
        sb.append("Android:      ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(')').append('\n');
        sb.append("Fingerprint:  ").append(Build.FINGERPRINT).append('\n').append('\n');
    }

    private static void appendCameras(StringBuilder sb, Context context) {
        sb.append("## 2. Cameras").append('\n');
        CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) {
            sb.append("!! CameraManager unavailable").append('\n').append('\n');
            return;
        }
        try {
            String[] ids = cm.getCameraIdList();
            sb.append("Camera count: ").append(ids.length).append('\n').append('\n');

            for (String id : ids) {
                sb.append("--- Camera ").append(id).append(" ---").append('\n');
                try {
                    CameraCharacteristics cc = cm.getCameraCharacteristics(id);

                    Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                    sb.append("Facing: ").append(describeFacing(facing)).append('\n');
                    if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                        sb.append(">> Front-facing: system mirrors preview/recording horizontally; ")
                                .append("app un-mirrors preview, recording, and snapshots so normal view = unmirrored")
                                .append('\n');
                    }

                    Integer level = cc.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
                    sb.append("Hardware level: ").append(describeLevel(level)).append('\n');
                    sb.append("Physical cameras: ").append(cc.getPhysicalCameraIds()).append('\n');
                    int[] caps = cc.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                    sb.append("Capabilities: ").append(caps == null ? "?" : Arrays.toString(caps)).append('\n');

                    StreamConfigurationMap map =
                            cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    if (map == null) {
                        sb.append("!! No StreamConfigurationMap (possibly virtual camera)").append('\n').append('\n');
                        continue;
                    }

                    appendSizes(sb, "PRIVATE", map.getOutputSizes(ImageFormat.PRIVATE));
                    appendSizes(sb, "SurfaceTexture", map.getOutputSizes(SurfaceTexture.class));
                    appendSizes(sb, "JPEG", map.getOutputSizes(ImageFormat.JPEG));
                    appendFpsRanges(sb, cc);

                    List<Size> composite = ZeekrCompositeProfile.listCompositeCandidates(
                            map.getOutputSizes(SurfaceTexture.class));
                    if (composite.isEmpty()) {
                        composite = ZeekrCompositeProfile.listCompositeCandidates(
                                map.getOutputSizes(ImageFormat.PRIVATE));
                    }
                    if (!composite.isEmpty()) {
                        sb.append(">> Composite stream candidates: ").append(composite).append('\n');
                        Size best = composite.get(0);
                        sb.append(">> ").append(ZeekrCompositeProfile.describe(best)).append('\n');
                    } else {
                        sb.append(">> Non-composite (single-view camera)").append('\n');
                    }
                } catch (Exception e) {
                    sb.append("!! Read failed: ").append(e).append('\n');
                }
                sb.append('\n');
            }
        } catch (Exception e) {
            sb.append("!! Failed to enumerate cameras: ").append(e).append('\n').append('\n');
        }
    }

    private static void appendPreviewFrameRates(StringBuilder sb) {
        sb.append("## 2.2 Measured Preview Frame Rates (excluding recording)").append('\n');
        sb.append(com.kooo.evcam.camera.PreviewFrameRates.describe()).append('\n');
        sb.append("Note: This is the camera stream's actual output FPS; recording FPS cannot exceed it.")
                .append('\n').append('\n');
    }

    private static void appendCameraAvailability(StringBuilder sb, Context context) {
        sb.append("## 2.3.1 Camera Availability (CameraService view)").append('\n');
        if (!com.kooo.evcam.camera.CameraAvailabilityWatch.heardAnything()) {
            sb.append("No availability callbacks received (not registered yet, or container did not forward them)")
                    .append('\n');
        } else {
            if (!com.kooo.evcam.camera.CameraAvailabilityWatch.listening()) {
                sb.append("  Currently detached (parked, all cameras closed; re-attaches when needed)").append('\n');
            }
            for (java.util.Map.Entry<String, long[]> e
                    : com.kooo.evcam.camera.CameraAvailabilityWatch.snapshot().entrySet()) {
                long[] v = e.getValue();
                sb.append("  Camera ").append(e.getKey()).append(": ")
                        .append(v[0] == 1 ? "available" : "in use")
                        .append(v[0] == 1 ? "" : (v[2] == 1 ? " (held by us)" : " (held by another app)"))
                        .append(v[1] >= 0 ? ", for " + (v[1] / 1000) + "s" : "")
                        .append('\n');
            }
        }
        appendHolderSuspects(sb, context);
        sb.append('\n');
    }

    private static void appendHolderSuspects(StringBuilder sb, Context context) {
        if (!com.kooo.evcam.camera.CameraHolderSuspects.isEnabled(context)) {
            return;
        }
        sb.append("  Suspected camera holders (in-process, heuristic): usage access ")
                .append(com.kooo.evcam.camera.CameraHolderSuspects.hasUsageAccess(context)
                        ? "granted" : "not granted")
                .append('\n');
        java.util.Map<String, com.kooo.evcam.camera.CameraHolderSuspects.Tally> tally =
                com.kooo.evcam.camera.CameraHolderSuspects.tally();
        if (tally.isEmpty()) {
            sb.append("    No lookups yet").append('\n');
            return;
        }
        for (java.util.Map.Entry<String, com.kooo.evcam.camera.CameraHolderSuspects.Tally> e
                : tally.entrySet()) {
            com.kooo.evcam.camera.CameraHolderSuspects.Tally t = e.getValue();
            List<java.util.Map.Entry<String, Integer>> ranked = t.ranked();
            sb.append("    Camera ").append(e.getKey()).append(" (").append(t.lookups()).append(" lookups): ");
            if (ranked.isEmpty()) {
                sb.append("no other app foreground/service transitions detected");
            }
            int shown = Math.min(ranked.size(), 8);
            for (int i = 0; i < shown; i++) {
                sb.append(i > 0 ? ", " : "").append(ranked.get(i).getKey())
                        .append(" x").append(ranked.get(i).getValue());
            }
            if (ranked.size() > shown) {
                sb.append(", +").append(ranked.size() - shown).append(" more");
            }
            if (t.dropped() > 0) {
                sb.append(", ").append(t.dropped()).append(" dropped (cap)");
            }
            sb.append('\n');
        }
    }

    private static void appendStallWatch(StringBuilder sb, Context context) {
        sb.append("## 2.3 Stall Watch (captured snapshots when mirror/recording stalled)").append('\n');
        try {
            sb.append(com.kooo.evcam.camera.StallWatch.exportText(context, 32 * 1024)).append('\n');
        } catch (Exception e) {
            sb.append("!! Read failed: ").append(e).append('\n');
        }
        sb.append('\n');
        appendCameraAvailability(sb, context);
        appendChannel(sb);
        appendStepStats(sb, context);
    }

    private static void appendStepStats(StringBuilder sb, Context context) {
        sb.append("## 2.3.3 Camera Step Statistics").append('\n');
        try {
            sb.append(stepStatsText(com.kooo.evcam.camera.StepLog.read(context)));
        } catch (RuntimeException e) {
            sb.append("!! Read failed: ").append(e).append('\n');
        }
        sb.append('\n');
    }

    /** Pure English formatter for section 2.3.3 (unit-tested in {@code DiagnosticsCollectorTest}). */
    static String stepStatsText(List<StepStats.Entry> all) {
        StringBuilder sb = new StringBuilder();
        List<StepStats.Entry> entries = new ArrayList<>();
        List<StepStats.Entry> couples = new ArrayList<>();
        for (StepStats.Entry e : all) {
            (StepStats.isStep(e) ? entries : couples).add(e);
        }
        if (entries.isEmpty() && couples.isEmpty()) {
            return "No steps recorded yet\n";
        }
        if (!entries.isEmpty()) {
            sb.append("Last ").append(entries.size()).append(" steps (max ").append(StepStats.MAX)
                    .append(", cross-process): ")
                    .append(clock(entries.get(0).at)).append(" to ").append(clock(entries.get(entries.size() - 1).at))
                    .append('\n');
        }
        sb.append("By camera & action:").append('\n');
        appendGroups(sb, entries, StepStats::laneMove, null);
        sb.append("By Sentry mode:").append('\n');
        appendGroups(sb, entries, StepStats::laneMove, StepStats::sentryBucket);
        sb.append("By main screen foreground:").append('\n');
        appendGroups(sb, entries, StepStats::laneMove, StepStats::mainBucket);
        sb.append("By time since last close:").append('\n');
        appendGroups(sb, entries, StepStats::laneMove, StepStats::sinceCloseBucket);
        sb.append("By whether head unit just released camera:").append('\n');
        appendGroups(sb, entries, StepStats::laneMove, StepStats::releaseBucket);
        sb.append("By Surround lineage since head-unit reinit:").append('\n');
        appendGroups(sb, entries, StepStats::laneMove, StepStats::lineageBucket);
        sb.append("Planned cabin closes grouped by Surround state:").append('\n');
        java.util.Map<String, StepStats.CloseComparison> closes = StepStats.cabinClosesBySurround(entries);
        if (closes.isEmpty()) {
            sb.append("  No cabin closes yet").append('\n');
        }
        for (java.util.Map.Entry<String, StepStats.CloseComparison> group : closes.entrySet()) {
            StepStats.CloseComparison c = group.getValue();
            sb.append("  Surround ").append(surroundText(group.getKey())).append(": ")
                    .append(tallyText(StepStats.tally(c.closes)))
                    .append("; next open ").append(c.nextOpens).append(", no-frames ").append(c.nextNoFrames)
                    .append('\n');
        }
        appendSurroundAfterCloses(sb, couples);
        appendSurroundFirstReopens(sb, entries);
        sb.append("Latest 30 steps (newest first):").append('\n');
        for (int i = entries.size() - 1; i >= Math.max(0, entries.size() - 30); i--) {
            sb.append("  ").append(entryText(entries.get(i))).append('\n');
        }
        if (!couples.isEmpty()) {
            sb.append("Latest 10 Surround-during-cabin-close checks (newest first):").append('\n');
            for (int i = couples.size() - 1; i >= Math.max(0, couples.size() - 10); i--) {
                sb.append("  ").append(coupleText(couples.get(i))).append('\n');
            }
        }
        return sb.toString();
    }

    private static void appendSurroundAfterCloses(StringBuilder sb, List<StepStats.Entry> couples) {
        sb.append("  Surround stability within 30s after cabin close (stall >= ")
                .append(StepStats.SURROUND_STALL_MS / 1000).append("s):").append('\n');
        if (couples.isEmpty()) {
            sb.append("    none yet").append('\n');
            return;
        }
        sb.append("    Total: ").append(surroundAfterText(StepStats.surroundAfterCloses(couples))).append('\n');
        final java.util.Map<String, List<StepStats.Entry>> groups = StepStats.groupBy(couples,
                e -> lineageGroup(e) + " · " + bucketText(StepStats.mainBucket(e)));
        List<String> names = new ArrayList<>(groups.keySet());
        java.util.Collections.sort(names);
        for (String name : names) {
            sb.append("    ").append(name).append(": ")
                    .append(surroundAfterText(StepStats.surroundAfterCloses(groups.get(name))))
                    .append('\n');
        }
    }

    private static void appendSurroundFirstReopens(StringBuilder sb, List<StepStats.Entry> entries) {
        sb.append("  Surround reopens after surround-first cabin close: ");
        StepStats.SurroundFirstReopens t = StepStats.surroundFirstReopens(entries);
        if (t.count == 0) {
            sb.append("none yet").append('\n');
            return;
        }
        sb.append(t.count).append(": framed ").append(t.framed).append(", no-frames ").append(t.noFrames)
                .append(", error ").append(t.errors);
        if (t.framed > 0) {
            sb.append("; frame median ").append(secondsText(t.frameMedianMs)).append(", max ")
                    .append(secondsText(t.frameMaxMs))
                    .append("; surround gap median ").append(secondsText(t.gapMedianMs))
                    .append(", max ").append(secondsText(t.gapMaxMs));
        }
        sb.append("; slow cabin closes (>").append(StepStats.SLOW_CLOSE_MS / 1000).append("s) ")
                .append(t.slowCabins)
                .append(t.slowCabins > 0 ? " (reopen no-frames " + t.slowCabinsDark + ")" : "")
                .append('\n');
    }

    private static String lineageGroup(StepStats.Entry e) {
        String bucket = StepStats.lineageBucket(e);
        return bucket == null ? "Surround lineage unknown" : bucketText(bucket);
    }

    static String surroundAfterText(StepStats.SurroundAfterClose t) {
        return t.closes + ": stalled " + t.stalled + (t.longestMs >= 0 ? ", max gap " + secondsText(t.longestMs) : "");
    }

    static String coupleText(StepStats.Entry e) {
        StringBuilder sb = new StringBuilder().append(clock(e.at)).append(' ');
        if (e.closeKind == StepStats.CloseKind.LOSS) {
            sb.append(closedLanes(e.closedKeys)).append(" lost (").append(e.closeWhy == null ? "?" : e.closeWhy).append(')');
        } else if (e.closeKind == StepStats.CloseKind.REOPEN) {
            sb.append("rescue-close old ").append(closedLanes(e.closedKeys));
        } else {
            sb.append("close ").append(closedLanes(e.closedKeys)).append(" (")
                    .append(e.closeWhy == null ? "?" : e.closeWhy).append(')');
        }
        sb.append(": Surround ").append(e.result == StepStats.Result.STALLED ? "stalled " + secondsText(e.ms)
                : "steady (max gap " + secondsText(e.ms) + ")");
        if (e.ours != null) {
            sb.append(" (measured until +").append(secondsText(e.oursAtMs)).append(": we ")
                    .append(oursText(e.ours)).append(')');
        }
        if (e.lastResultMs != Long.MIN_VALUE) {
            sb.append("; last frame ").append(e.lastResultMs >= 0 ? "+" : "-")
                    .append(Math.abs(e.lastResultMs)).append(" ms vs close end");
        }
        sb.append(e.deliveredAfter == 1 ? "; frame after +1s"
                : e.deliveredAfter == 0 ? "; no frame after +1s" : "");
        sb.append("; ").append(lineageEntryText(e));
        sb.append("; main ").append(e.mainForeground < 0 ? "?" : e.mainForeground == 1 ? "fg" : "bg");
        if (e.ignition != null) {
            sb.append("; ign ").append(e.ignition);
        }
        return sb.toString();
    }

    private static String closedLanes(String keys) {
        if (keys == null || keys.isEmpty()) {
            return "?";
        }
        List<String> names = new ArrayList<>();
        for (String key : keys.split(",")) {
            names.add(laneText(key));
        }
        return String.join(", ", names);
    }

    private static String oursText(String move) {
        switch (move) {
            case "CLOSE":
                return "closed it";
            case "APPLY":
                return "reconfigured outputs";
            case "RESCUE":
                return "rescued it";
            case "OPEN":
                return "reopened it";
            default:
                return "touched it";
        }
    }

    private static String lineageEntryText(StepStats.Entry e) {
        if (e.lineage <= 0) {
            return "Surround lineage unknown";
        }
        String reset = e.lineageReset == null ? "since log start"
                : "BOOT".equals(e.lineageReset) ? "reset: boot"
                : "TAKEN".equals(e.lineageReset) ? "reset: released by other app"
                : "CAME_BACK".equals(e.lineageReset) ? "reset: reappeared in CameraService"
                : "reset: " + e.lineageReset;
        return "Surround #" + e.lineage + " (" + reset + ")";
    }

    private static void appendGroups(StringBuilder sb, List<StepStats.Entry> entries,
                                     java.util.function.Function<StepStats.Entry, String> lane,
                                     java.util.function.Function<StepStats.Entry, String> by) {
        final java.util.Map<String, List<StepStats.Entry>> groups = StepStats.groupBy(entries, e -> {
            if (by == null) {
                return lane.apply(e);
            }
            String bucket = by.apply(e);
            return bucket == null ? null : lane.apply(e) + "|" + bucket;
        });
        List<String> names = new ArrayList<>(groups.keySet());
        java.util.Collections.sort(names, (a, b) -> {
            StepStats.Entry x = groups.get(a).get(0);
            StepStats.Entry y = groups.get(b).get(0);
            int c = Integer.compare(StepStats.laneRank(x), StepStats.laneRank(y));
            if (c == 0) {
                c = x.move.compareTo(y.move);
            }
            return c != 0 ? c : a.compareTo(b);
        });
        for (String name : names) {
            String[] parts = name.split("\\|", 2);
            StepStats.Entry first = groups.get(name).get(0);
            sb.append("  ").append(laneText(first.key)).append(' ').append(moveText(first))
                    .append(parts.length > 1 ? " · " + bucketText(parts[1]) : "")
                    .append(": ").append(tallyText(StepStats.tally(groups.get(name)))).append('\n');
        }
    }

    static String tallyText(StepStats.Tally t) {
        StringBuilder sb = new StringBuilder().append(t.count);
        if (t.count > t.closes) {
            sb.append(": framed ").append(t.framed).append(", no-frames ").append(t.noFrames)
                    .append(", error ").append(t.errors);
        }
        if (t.closes > 0) {
            sb.append(t.count > t.closes ? "; " : ": ").append("close ").append(t.closes);
            if (t.closeMedianMs >= 0) {
                sb.append(", median ").append(secondsText(t.closeMedianMs))
                        .append(", max ").append(secondsText(t.closeMaxMs));
            }
            sb.append(", >").append(StepStats.SLOW_CLOSE_MS / 1000).append("s ").append(t.slowCloses);
            if (t.closeTimedOut > 0) {
                sb.append(" (timed out ").append(t.closeTimedOut).append(')');
            }
        }
        return sb.toString();
    }

    static String bucketText(String bucket) {
        switch (bucket) {
            case "sentry:0":
                return "Sentry OFF";
            case "sentry:1":
                return "Sentry ON";
            case "sentry:2":
                return "Sentry ARMED";
            case "sentry:?":
                return "Sentry unreadable";
            case "main:yes":
                return "Main screen fg";
            case "main:no":
                return "Main screen bg";
            case "main:?":
                return "Main screen unknown";
            case "close:none":
                return "never closed";
            case "close:<3":
                return "closed <3s ago";
            case "close:3-6":
                return "closed 3-6s ago";
            case "close:6-30":
                return "closed 6-30s ago";
            case "close:>30":
                return "closed >30s ago";
            case "release:yes":
                return "just released by head unit";
            case "release:no":
                return "not just released";
            case "lineage:first":
                return "Surround 1st since reinit";
            case "lineage:later":
                return "Surround later than 1st";
            case "lineage:?":
                return "Surround lineage unverified";
            default:
                return bucket;
        }
    }

    static String entryText(StepStats.Entry e) {
        StringBuilder sb = new StringBuilder().append(clock(e.at)).append(' ').append(laneText(e.key)).append(' ')
                .append(moveText(e)).append(" -> ");
        switch (e.result) {
            case FRAMED:
                sb.append("framed ").append(secondsText(e.ms));
                break;
            case NO_FRAMES:
                sb.append("no frames in ").append(e.ms / 1000).append("s");
                break;
            case ERROR:
                sb.append("error (").append(e.error == null ? "?" : e.error).append(") after ")
                        .append(secondsText(e.ms));
                break;
            case CLOSED:
                sb.append("closed ").append(secondsText(e.ms));
                break;
            default:
                sb.append("close timed out after ").append(secondsText(e.ms));
                break;
        }
        if (e.counts != null) {
            sb.append(" (").append(sessionKindText(e.kind(), e.failures, e.lost))
                    .append(": starts=").append(e.starts).append(" results=").append(e.results)
                    .append(" fail=").append(e.failures).append(" lost=").append(e.lost).append(')');
        }
        if (e.error != null && e.result == StepStats.Result.CLOSED) {
            sb.append(" (").append(e.error).append(')');
        }
        if (e.oldCloseMs >= 0) {
            sb.append(", old close ").append(secondsText(e.oldCloseMs));
        }
        if (e.afterSurroundFirst()) {
            sb.append(" (surround-first reopen: opened +").append(secondsText(e.surroundFirstMs))
                    .append(e.surroundFirstCabinMs >= 0
                            ? ", cabin close " + secondsText(e.surroundFirstCabinMs) : ", cabin not closed")
                    .append(e.surroundFirstGapMs() >= 0
                            ? ", surround gap " + secondsText(e.surroundFirstGapMs()) : "")
                    .append(')');
        }
        sb.append("; sentry=").append(e.sentry < 0 ? "?" : String.valueOf(e.sentry))
                .append(", main=").append(e.mainForeground < 0 ? "?" : e.mainForeground == 1 ? "fg" : "bg")
                .append(", sinceClose=").append(e.sinceCloseMs < 0 ? "none" : secondsText(e.sinceCloseMs));
        if (e.closeMs >= 0) {
            sb.append(" (close took ").append(secondsText(e.closeMs)).append(')');
        }
        if (e.releasedAgoMs >= 0) {
            sb.append(", held ").append(duration(e.heldMs)).append(", released ")
                    .append(secondsText(e.releasedAgoMs)).append(" ago");
        }
        if (e.surround != null) {
            sb.append(", surround=").append(surroundText(e.surround));
            if (e.surroundGapMs >= 0) {
                sb.append(" (max gap ").append(secondsText(e.surroundGapMs))
                        .append(e.surroundChanged == 1 ? ", session rebuilt" : ", session unchanged").append(')');
            }
        }
        if (e.lineage > 0) {
            sb.append(", ").append(lineageEntryText(e));
        }
        return sb.toString();
    }

    private static String sessionKindText(String kind, long failures, long lost) {
        if (kind == null) {
            return "unknown";
        }
        switch (kind) {
            case "NOT_CONFIGURED":
                return "session not configured";
            case "HAL_HOLDING":
                return "HAL silent (accepted request, no callbacks)";
            case "HAL_FAILING":
            case "FAILING":
                return "HAL errors only (fail=" + failures + ", lost=" + lost + ")";
            case "STARVING":
                return "output surface starving";
            case "LATE_START":
                return "started without results";
            default:
                return kind;
        }
    }

    private static String moveText(StepStats.Entry e) {
        if (e.move == StepStats.Move.CLOSE && e.closeKind == StepStats.CloseKind.LOSS) {
            return "CLOSE(after-loss)";
        }
        if (e.move == StepStats.Move.CLOSE && e.closeKind == StepStats.CloseKind.REOPEN) {
            return "CLOSE(rescue-old)";
        }
        return moveText(e.move);
    }

    static String laneText(String key) {
        if (key == null) {
            return "?";
        }
        switch (key) {
            case "front":
                return "Surround";
            case "left":
                return "Rear Cabin";
            case "back":
                return "Front Cabin";
            default:
                return key;
        }
    }

    private static String moveText(StepStats.Move move) {
        switch (move) {
            case OPEN:
                return "OPEN";
            case REOPEN:
                return "REOPEN";
            case REBUILD:
                return "REBUILD";
            case APPLY:
                return "APPLY";
            case COUPLE:
                return "COUPLE";
            default:
                return "CLOSE";
        }
    }

    private static String surroundText(String state) {
        if ("STREAMING".equals(state)) {
            return "streaming";
        }
        if ("OPEN".equals(state)) {
            return "open(no frames)";
        }
        return "CLOSED".equals(state) ? "closed" : "unknown";
    }

    private static String secondsText(long ms) {
        return String.format(Locale.US, "%.1fs", Math.max(0, ms) / 1000f);
    }

    private static void appendChannel(StringBuilder sb) {
        sb.append("## 2.3.2 Channel Scheduler").append('\n');
        try {
            com.kooo.evcam.camera.MultiCameraManager manager =
                    com.kooo.evcam.camera.CameraManagerHolder.getInstance().getCameraManager();
            sb.append(manager == null ? "Pipeline not created yet (cameras unused in this process)\n"
                    : manager.describeChannel());
        } catch (Exception e) {
            sb.append("!! Read failed: ").append(e).append('\n');
        }
        sb.append('\n');
    }

    private static void appendBlackBox(StringBuilder sb, Context context) {
        sb.append("## 2.6 BlackBox (Process / Service / Screen Lifecycle Timeline)").append('\n');
        String shown = "";
        try {
            shown = com.kooo.evcam.blackbox.BlackBox.export(context, 128 * 1024);
            sb.append(shown);
        } catch (Exception e) {
            sb.append("!! Read failed: ").append(e).append('\n');
        }
        sb.append('\n');
        sb.append("## 2.6.1 BlackBox: Earlier USB History").append('\n');
        try {
            sb.append(com.kooo.evcam.blackbox.BlackBox.exportUsbBefore(context, shown, 96 * 1024));
        } catch (Exception e) {
            sb.append("!! Read failed: ").append(e).append('\n');
        }
        sb.append('\n');
    }

    private static void appendFpsRanges(StringBuilder sb, CameraCharacteristics cc) {
        android.util.Range<Integer>[] ranges =
                cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) {
            sb.append("  FPS ranges: none declared").append('\n');
            return;
        }
        StringBuilder line = new StringBuilder();
        int highest = 0;
        for (android.util.Range<Integer> range : ranges) {
            if (line.length() > 0) {
                line.append(", ");
            }
            line.append(range.getLower()).append('-').append(range.getUpper());
            highest = Math.max(highest, range.getUpper());
        }
        sb.append("  FPS ranges (").append(ranges.length).append("): ")
                .append(line).append("   max ").append(highest).append(" fps").append('\n');
    }

    private static void appendSizes(StringBuilder sb, String label, Size[] sizes) {
        if (sizes == null || sizes.length == 0) {
            sb.append(label).append(": none").append('\n');
            return;
        }
        Size[] sorted = Arrays.copyOf(sizes, sizes.length);
        Arrays.sort(sorted, new Comparator<Size>() {
            @Override
            public int compare(Size a, Size b) {
                return Long.compare((long) b.getWidth() * b.getHeight(),
                        (long) a.getWidth() * a.getHeight());
            }
        });
        sb.append(label).append(" (").append(sorted.length).append("): ");
        int limit = Math.min(sorted.length, 12);
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(sorted[i]);
        }
        if (sorted.length > limit) {
            sb.append(" ...(").append(sorted.length - limit).append(" more omitted)");
        }
        sb.append('\n');
    }

    private static String describeFacing(Integer facing) {
        if (facing == null) {
            return "UNKNOWN";
        }
        switch (facing) {
            case CameraCharacteristics.LENS_FACING_FRONT:
                return "FRONT";
            case CameraCharacteristics.LENS_FACING_BACK:
                return "BACK";
            case CameraCharacteristics.LENS_FACING_EXTERNAL:
                return "EXTERNAL";
            default:
                return "UNKNOWN(" + facing + ")";
        }
    }

    private static String describeLevel(Integer level) {
        if (level == null) {
            return "UNKNOWN";
        }
        switch (level) {
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY:
                return "LEGACY";
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED:
                return "LIMITED";
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL:
                return "FULL";
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3:
                return "LEVEL_3";
            default:
                return "UNKNOWN(" + level + ")";
        }
    }

    private static void appendMultiMapping(StringBuilder sb, Context context) {
        sb.append("## 2.1 Multi-Camera Slot Mapping").append('\n');
        CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) {
            sb.append("!! CameraManager unavailable").append('\n').append('\n');
            return;
        }
        try {
            ZeekrCameraLocator.Result located = ZeekrCameraLocator.locate(cm);
            String compositeId = located.found() ? located.cameraId : null;
            sb.append("Surround composite: ")
                    .append(compositeId == null ? "not found" : ("camera " + compositeId + "  " + located.size))
                    .append('\n');

            String[] ids = cm.getCameraIdList();
            List<String> others = new ArrayList<>();
            for (String id : ids) {
                if (!id.equals(compositeId)) {
                    others.add(id);
                }
            }
            sb.append("Other cameras: ").append(others).append('\n');
            sb.append("Cabin 1 -> ").append(others.size() > 0 ? ("camera " + others.get(0)) : "none").append('\n');
            sb.append("Cabin 2 -> ").append(others.size() > 1 ? ("camera " + others.get(1)) : "none").append('\n');
            sb.append('\n');
            sb.append("Concurrent camera combinations (system API): ");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    java.util.Set<java.util.Set<String>> sets = cm.getConcurrentCameraIds();
                    if (sets == null || sets.isEmpty()) {
                        sb.append("none declared by HAL").append('\n');
                    } else {
                        sb.append(sets).append('\n');
                        boolean tripleOk = false;
                        for (java.util.Set<String> set : sets) {
                            if (compositeId != null && set.contains(compositeId) && set.size() >= 3) {
                                tripleOk = true;
                                break;
                            }
                        }
                        sb.append("  >> 3-camera combo with composite: ")
                                .append(tripleOk ? "declared" : "not declared").append('\n');
                    }
                } catch (Throwable t) {
                    sb.append("query failed: ").append(t).append('\n');
                }
            } else {
                sb.append("requires Android 11+").append('\n');
            }
            sb.append('\n');
        } catch (Exception e) {
            sb.append("!! Mapping preview failed: ").append(e).append('\n');
        }
        sb.append('\n');
    }

    private static String scale(android.content.ContentResolver resolver, String name) {
        try {
            return String.valueOf(android.provider.Settings.Global.getFloat(resolver, name, 1f));
        } catch (Exception e) {
            return "?";
        }
    }

    private static void appendDisplays(StringBuilder sb, Context context) {
        sb.append("## 3. Displays").append('\n');
        DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null) {
            sb.append("!! DisplayManager unavailable").append('\n').append('\n');
            return;
        }
        Display[] displays = dm.getDisplays();
        sb.append("Display count: ").append(displays.length).append('\n');
        for (Display d : displays) {
            android.graphics.Point size = new android.graphics.Point();
            try {
                d.getRealSize(size);
            } catch (Exception ignored) {
            }
            sb.append("  [id=").append(d.getDisplayId()).append("] ")
                    .append(d.getName())
                    .append("  ").append(size.x).append('x').append(size.y)
                    .append("  state=").append(DisplayWatch.stateName(d.getState()))
                    .append('\n');
        }
        android.util.DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        android.content.res.Configuration config = context.getResources().getConfiguration();
        sb.append("App display metrics: ").append(metrics.widthPixels).append('x').append(metrics.heightPixels)
                .append(" px, density ").append(metrics.density).append(" (").append(metrics.densityDpi).append(" dpi)")
                .append(", available ").append(config.screenWidthDp).append('x').append(config.screenHeightDp).append(" dp")
                .append(", fontScale ").append(config.fontScale).append('\n');
        android.content.ContentResolver resolver = context.getContentResolver();
        sb.append("System animation scales: animator=")
                .append(scale(resolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE))
                .append(" transition=").append(scale(resolver, android.provider.Settings.Global.TRANSITION_ANIMATION_SCALE))
                .append(" window=").append(scale(resolver, android.provider.Settings.Global.WINDOW_ANIMATION_SCALE))
                .append("; decorativeMotion=").append(com.kooo.evcam.ui.MotionPolicy.decorative(context) ? "ON" : "OFF")
                .append('\n');
        sb.append("isInteractive: ").append(DisplayWatch.interactiveNow() ? "true" : "false").append('\n');
        List<HudScreen.Candidate> candidates = HudScreen.candidatesNow(context);
        int bySize = HudScreen.findBySize(candidates);
        int hudId = HudScreen.find(candidates);
        sb.append("HUD display (SideView): ").append(bySize != HudScreen.NONE ? "id " + bySize + " (matched 1440x480)"
                : hudId != HudScreen.NONE ? "id " + hudId + " (fallback id 3)" : "not found").append('\n');
        int clusterId = ClusterScreen.find(candidates);
        sb.append("Cluster display: ").append(clusterId != ClusterScreen.NONE
                ? "id " + clusterId + " (matched 2560x536)" : "not found").append('\n');
        String hudWindow = SideViewService.describeHud();
        sb.append("HUD / Cluster SideView window: ").append(hudWindow == null ? "SideView not running" : hudWindow)
                .append('\n');
        sb.append(">> Multi-display count: ").append(displays.length).append(" (see section 3.1 for true physical screen state)")
                .append('\n').append('\n');
    }

    private static void appendScreen(StringBuilder sb) {
        sb.append("## 3.1 Screen State (Physical Screen & Presence)").append('\n');
        try {
            ScreenState.Now n = ScreenState.describeNow();
            long wallNow = System.currentTimeMillis();
            sb.append("State: ").append(n.dark ? "DARK (" + darkText(n.source, n.darkForMs) + ")" : "LIT")
                    .append(n.dark && n.darkForMs >= 0 ? ", since " + clock(wallNow - n.darkForMs) : "")
                    .append('\n');
            sb.append("Settled: ").append(n.known ? "known"
                    : n.wakePending ? "pending (Android just woke; awaiting fresh vehicle signals)"
                    : "pending (process just started; awaiting initial vehicle reading)").append('\n');
            sb.append("Presence verdict: ").append(n.vehicle == null ? "no vehicle API (Android-only)"
                    : n.vehicle ? "absent (DARK)" : "present (LIT)").append('\n');
            sb.append("  screen_power_event=").append(eventText(n.screenPowerEvent))
                    .append(", ignition=").append(ignitionText(n.ignition))
                    .append(" -> whileLit verdict: ").append(verdictText(VehicleScreen.whileLit(n.screenPowerEvent, n.ignition)))
                    .append('\n');
            sb.append("  Human evidence: door=").append(n.doorAgoMs < 0 ? "none" : duration(n.doorAgoMs) + " ago"
                    + (n.doorWhich == null ? "" : " (" + n.doorWhich + ")"))
                    .append(", touch=").append(n.touchAgoMs < 0 ? "none" : duration(n.touchAgoMs) + " ago")
                    .append(", driverSeat=").append(n.seat == null ? "unreadable" : n.seat ? "occupied" : "empty")
                    .append(n.litNeedsEvidence ? " (dark: needs ignition ON/DRIVING + door/touch/seat)" : "")
                    .append('\n');
            sb.append("  Vehicle API link: ").append(linkText(n.carLink)).append('\n');
            sb.append("Android: isInteractive=").append(n.interactive)
                    .append(", androidOff=").append(n.androidOff).append('\n');
            sb.append("Head-unit sleep (androidOff while dark): ").append(!n.dark ? "no (lit)"
                    : !n.androidOff ? "no (head unit awake)"
                    : n.androidOffForMs < 0 ? "androidOff since process start (unknown start)"
                    : "since " + clock(wallNow - n.androidOffForMs) + " (" + duration(n.androidOffForMs) + " ago)"
                    + (n.wakePending ? "; Android woke, awaiting signals" : "")).append('\n');
            long parkedMs = com.kooo.evcam.screen.Parked.forMs();
            sb.append("Parked (overlays/BT/floats released): ")
                    .append(!com.kooo.evcam.screen.Parked.is() ? "no"
                            : parkedMs < 0 ? "yes (since process start)" : "yes (for " + duration(parkedMs) + ")")
                    .append(com.kooo.evcam.screen.Parked.overlaysOwed() ? "; overlays owed on return" : "")
                    .append('\n');
        } catch (RuntimeException e) {
            sb.append("!! Read failed: ").append(e).append('\n');
        }
        sb.append('\n');
    }

    private static void appendVehicleSignals(StringBuilder sb) {
        sb.append("## 6.2 Vehicle Signals (Snapshot)").append('\n');
        try {
            Telemetry telemetry = Telemetry.get();
            String detail = telemetry.carDetail();
            sb.append("  Car link: ").append(linkText(telemetry.carLink()))
                    .append(detail == null ? "" : " (" + detail + ")").append('\n');
            List<String> full = telemetry.fullUsers();
            sb.append("  Subscribers: core=").append(telemetry.coreKept() ? "active (discrete signals)" : "inactive")
                    .append("; full=").append(full.isEmpty() ? "none (floats & GPS paused)"
                            : full + " (floats & GPS active)").append('\n');
            Readings r = telemetry.readings();
            sb.append("  Readings: v").append(r.version).append(", knownSignals=").append(r.knownCount())
                    .append('\n');
            sb.append("  Ignition: ").append(ignitionText(r.code(Signal.IGNITION))).append('\n');
            sb.append("  screen_power_event: ").append(eventText(r.bool(Signal.SCREEN_POWER_EVENT))).append('\n');
            sb.append("  Sentry mode: ").append(sentryText(r.code(Signal.SENTRY_MODE))).append('\n');
            String gear = r.text(Signal.GEAR);
            sb.append("  Gear: ").append(gear == null ? "unreadable" : gear).append('\n');
            Float speed = r.number(Signal.SPEED);
            sb.append("  Speed: ").append(full.isEmpty() ? "paused (no full subscriber)"
                    : speed == null ? "unreadable" : String.format(Locale.US, "%.1f km/h", speed)).append('\n');
        } catch (RuntimeException e) {
            sb.append("  !! Read failed: ").append(e).append('\n');
        }
        sb.append('\n');
    }

    private static void appendRemoteBridge(StringBuilder sb, Context context) {
        sb.append("## 6.3 Remote Bridge & Startup Keep-Alive").append('\n');
        try {
            AppConfig cfg = new AppConfig(context);
            sb.append("  autoStartOnBoot=").append(cfg.isAutoStartOnBoot())
                    .append(" userExitHold=").append(com.kooo.evcam.UserExit.isExited(context))
                    .append(" crashHoldCount=").append(com.kooo.evcam.recovery.CrashHold.count(context))
                    .append(" rebootedSinceLastRun=").append(com.kooo.evcam.blackbox.BlackBox.rebootedSinceLastRun())
                    .append('\n');
            sb.append("  ").append(com.kooo.evcam.alarm.SnapshotCommands.streamDiagnosticsSummary(context))
                    .append('\n');
        } catch (RuntimeException e) {
            sb.append("  !! Read failed: ").append(e).append('\n');
        }
        sb.append('\n');
    }

    public static String darkText(ScreenState.Source source, long darkForMs) {
        String who = source == ScreenState.Source.ANDROID ? "Android screen off"
                : source == ScreenState.Source.LOST ? "vehicle signals lost (assumed absent)"
                : source == ScreenState.Source.VEHICLE_READ ? "no human presence evidence"
                : source == null ? "?" : "vehicle signals";
        if (darkForMs < 0) {
            return who + ", dark since process start (start unknown)";
        }
        return who + ", " + duration(darkForMs) + " ago";
    }

    static String verdictText(Boolean verdict) {
        return verdict == null ? "unknown" : verdict ? "dark" : "lit";
    }

    static String eventText(Boolean event) {
        return event == null ? "unreadable" : VehicleScreen.eventText(event) + (event ? " (dark)" : " (lit)");
    }

    static String ignitionText(Integer ignition) {
        if (ignition == null) {
            return "unreadable";
        }
        String name = VehicleScreen.ignitionText(ignition);
        String raw = String.format(Locale.US, "0x%08X", ignition);
        return name.equals(raw) || name.equals(String.valueOf(ignition)) ? name : name + " (" + raw + ")";
    }

    static String sentryText(Integer sentry) {
        if (sentry == null) {
            return "unreadable";
        }
        return (sentry == 0 ? "OFF" : sentry == 1 ? "ON" : sentry == 2 ? "ARMED" : sentry == 3 ? "ALERT"
                : sentry == 4 ? "ALARM" : "?") + " (" + sentry + ")";
    }

    static String linkText(Telemetry.CarLink link) {
        if (link == null) {
            return "not registered (core inactive)";
        }
        switch (link) {
            case CONNECTED:
                return "connected";
            case CONNECTING:
                return "connecting (treated as unreadable until connected)";
            case UNAVAILABLE:
                return "unavailable on this head unit (Android-only)";
            default:
                return "failed (retries every " + (Telemetry.RETRY_MS / 60_000L) + " min and on Android screen on)";
        }
    }

    static String duration(long ms) {
        long s = Math.max(0, ms) / 1000;
        if (s < 60) {
            return s + "s";
        }
        if (s < 3600) {
            return (s / 60) + "m " + (s % 60) + "s";
        }
        return (s / 3600) + "h " + (s % 3600 / 60) + "m";
    }

    private static String clock(long wallMs) {
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date(wallMs));
    }

    private static void appendStorage(StringBuilder sb, Context context) {
        sb.append("## 5. Storage").append('\n');
        try {
            java.io.File internal = context.getExternalFilesDir(null);
            if (internal != null) {
                sb.append("Internal: ").append(internal.getAbsolutePath())
                        .append("  free ").append(StorageHelper.formatSize(internal.getUsableSpace()))
                        .append(" / ").append(StorageHelper.formatSize(internal.getTotalSpace()))
                        .append('\n');
            }
            List<StorageHelper.VolumeInfo> volumes = StorageHelper.listExternalVolumes(context);
            sb.append("External volumes: ").append(volumes.size()).append('\n');
            for (StorageHelper.VolumeInfo v : volumes) {
                sb.append("  ").append(v.describe()).append('\n');
                sb.append("     root=").append(v.root.getAbsolutePath()).append('\n');
                sb.append("     appDir=").append(v.appDir.getAbsolutePath()).append('\n');
            }
        } catch (Exception e) {
            sb.append("!! Failed reading storage: ").append(e).append('\n');
        }
        sb.append('\n');
    }

    private static void appendConfig(StringBuilder sb, Context context) {
        sb.append("## 6. Current Configuration").append('\n');
        try {
            AppConfig cfg = new AppConfig(context);
            sb.append("Car model: ").append(cfg.getCarModel()).append('\n');
            sb.append("Enabled cameras (effective): ").append(com.kooo.evcam.profile.RecordSpecs.enabledCameraKeys(context))
                    .append('\n');
            sb.append("Enabled cameras (stored): ")
                    .append(com.kooo.evcam.profile.RecordSpecs.storedEnabledCameraKeys(context)).append('\n');
            sb.append("Front cabin one-shot: ").append(com.kooo.evcam.camera.FrontCabinOneShot.ACTIVE ? "ON" : "OFF")
                    .append(" (inUse=").append(cfg.getFrontCabinInUse() == null ? "none" : cfg.getFrontCabinInUse())
                    .append(')').append('\n');
            com.kooo.evcam.profile.Profile effective = com.kooo.evcam.profile.RecordSpecs.effectiveProfile(context);
            com.kooo.evcam.profile.Profile stored = new com.kooo.evcam.profile.ProfileStore(context).current();
            sb.append("Effective profile: ").append(effective).append('\n');
            if (!stored.toMap().equals(effective.toMap())) {
                sb.append("Stored profile (pending): ").append(stored).append('\n');
            }
            sb.append("Recording mode: ").append(cfg.getRecordingMode())
                    .append("  (using Codec: ").append(cfg.shouldUseCodecRecording()).append(')').append('\n');
            sb.append("Storage location: ").append(cfg.getStorageLocation()).append('\n');
            sb.append("Custom volume path: ").append(
                    cfg.getCustomSdCardPath() == null ? "(auto)" : cfg.getCustomSdCardPath()).append('\n');
        } catch (Exception e) {
            sb.append("!! Failed reading configuration: ").append(e).append('\n');
        }
        sb.append('\n');
        appendSwitches(sb, context);
    }

    private static void appendSwitches(StringBuilder sb, Context context) {
        sb.append("## 6.1 Switches (Snapshot)").append('\n');
        for (String item : com.kooo.evcam.blackbox.BlackBox.describeSwitches(context).split(" ")) {
            sb.append("  ").append(item).append('\n');
        }
        sb.append("  developerOptions=").append(com.kooo.evcam.settings.DeveloperMode.isUnlocked()
                ? "unlocked" : "locked").append('\n');
        sb.append("  userExitAutoStartHold=").append(com.kooo.evcam.UserExit.isExited(context)
                ? "YES (paused until manual open or reboot)" : "NO").append('\n');
        sb.append("  consecutiveCrashes=").append(com.kooo.evcam.recovery.CrashHold.count(context))
                .append(" (triggers CrashHold at 2)").append('\n');
        sb.append('\n').append("Raw settings (app_config):").append('\n');
        try {
            java.util.Map<String, ?> all = context
                    .getSharedPreferences("app_config", Context.MODE_PRIVATE).getAll();
            for (java.util.Map.Entry<String, ?> e : new java.util.TreeMap<>(all).entrySet()) {
                String value = String.valueOf(e.getValue());
                if ("automation_rules".equals(e.getKey())) {
                    value = "(" + value.length() + " chars, omitted for privacy)";
                } else if ("automation_places".equals(e.getKey())) {
                    value = "(" + com.kooo.evcam.automation.PlaceStore.parse(value).size() + " places, omitted for privacy)";
                }
                if (value.length() > 80) {
                    value = value.substring(0, 80) + "... (" + value.length() + " chars)";
                }
                sb.append("  ").append(e.getKey()).append(" = ").append(value).append('\n');
            }
        } catch (Exception e) {
            sb.append("  !! Unreadable: ").append(e).append('\n');
        }
        sb.append('\n');
    }

    private static void appendFootageAudio(StringBuilder sb, Context context) {
        sb.append("## 5.1 Footage Audio (Experimental)").append('\n');
        com.kooo.evcam.AppConfig config = new com.kooo.evcam.AppConfig(context);
        boolean granted = androidx.core.content.ContextCompat.checkSelfPermission(context,
                android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED;
        String source = com.kooo.evcam.camera.FootageAudio.sourceFor(context, config);
        sb.append("  enabled=").append(config.isFootageAudioEnabled() ? "ON" : "OFF")
                .append("  source=").append(config.getFootageAudioSource())
                .append("  recordPerm=").append(granted ? "granted" : "missing")
                .append("  willRecordAudio=").append(source != null ? "yes (surround)" : "no").append('\n');
        sb.append("  fgsTypes=").append(com.kooo.evcam.CameraForegroundService.foregroundTypes()).append('\n');
        String latest = com.kooo.evcam.camera.FootageAudio.latestStatus();
        sb.append("  lastRecording=").append(latest == null ? "none in this process" : latest).append('\n');
        sb.append('\n');
    }

    private static void appendDriveSound(StringBuilder sb) {
        sb.append("## 5.2 Drive Sound (Experimental)").append('\n');
        sb.append(com.kooo.evcam.sound.DriveSound.diagnostics());
        sb.append('\n');
    }

    private static void appendSmartButtons(StringBuilder sb, Context context) {
        sb.append("## 5.3 Smart Buttons & X-Knob (Experimental)").append('\n');
        com.kooo.evcam.button.SmartButtons buttons = com.kooo.evcam.button.SmartButtons.get();
        com.kooo.evcam.AppConfig config = new com.kooo.evcam.AppConfig(context);
        if (buttons == null) {
            sb.append("  not installed").append('\n').append('\n');
            return;
        }
        String detail = buttons.listenDetail();
        sb.append("  enabled=").append(config.isAccessoriesEnabled() ? "ON" : "OFF")
                .append("  listen=").append(listenName(buttons.listen())).append(detail.isEmpty() ? "" : " (" + detail + ")")
                .append("  binding=").append(buttons.binding())
                .append("  connecting=").append(buttons.connecting() == null ? "none" : buttons.connecting()).append('\n');
        sb.append("  bt=").append(!buttons.hasBluetooth() ? "none" : buttons.bluetoothOn() ? "ON" : "OFF")
                .append("  discovering=").append(buttons.discovering())
                .append("  scanPerm=").append(com.kooo.evcam.button.SmartButtons.canScan(context))
                .append("  connectPerm=").append(com.kooo.evcam.button.SmartButtons.canConnect(context))
                .append('\n');
        long heard = buttons.heardAgoMs();
        sb.append("  packets=").append(buttons.packets())
                .append("  lastPacket=").append(heard < 0 ? "none" : heard / 1000 + "s ago")
                .append("  scanFailures=").append(buttons.failures())
                .append("  throttled=").append(buttons.throttled())
                .append("  gattReplaced=").append(buttons.gattReplaced())
                .append('\n');
        SimpleDateFormat day = new SimpleDateFormat("MM-dd HH:mm", Locale.US);
        SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.US);
        for (com.kooo.evcam.button.Accessory kind : com.kooo.evcam.button.Accessory.values()) {
            appendAccessories(sb, buttons, config, kind, day, time);
        }
        sb.append('\n');
    }

    private static void appendAccessories(StringBuilder sb, com.kooo.evcam.button.SmartButtons buttons,
                                          com.kooo.evcam.AppConfig config, com.kooo.evcam.button.Accessory kind,
                                          SimpleDateFormat day, SimpleDateFormat time) {
        List<String> addresses = config.getAccessories(kind);
        String label = kind == com.kooo.evcam.button.Accessory.KNOB ? "X-Knob" : "SmartButton";
        if (addresses.isEmpty()) {
            sb.append("  No paired ").append(label).append('\n');
        }
        for (String address : addresses) {
            int battery = buttons.battery(address);
            long batteryAt = buttons.batteryReadAt(address);
            String version = buttons.version(address);
            String serial = buttons.serial(address);
            com.kooo.evcam.button.SmartButtons.Pressed pressed = buttons.pressed(address);
            sb.append("  ").append(label).append(' ').append(address);
            for (int gesture : kind.actionGestures()) {
                if (com.kooo.evcam.button.Accessory.isTurn(gesture)) {
                    continue;
                }
                sb.append("  ").append(gestureName(gesture)).append('=')
                        .append(config.getAccessoryAction(kind, address, gesture));
            }
            if (kind == com.kooo.evcam.button.Accessory.KNOB) {
                sb.append("  turn=").append(config.getKnobTurn(address).key);
                if (config.isKnobExclusive(address)) {
                    List<String> keys = new ArrayList<>();
                    for (com.kooo.evcam.button.KnobTurn turn : config.getKnobHome(address)) {
                        keys.add(turn.key);
                    }
                    sb.append("  exclusive=ON (").append(String.join(",", keys)).append(") panel=")
                            .append(config.getKnobPanel());
                } else {
                    sb.append("  exclusive=OFF");
                }
            }
            sb.append("  battery=").append(battery < 0 ? "unknown"
                            : battery + "%" + (batteryAt > 0 ? " (" + day.format(new Date(batteryAt)) + ")" : ""))
                    .append("  ver=").append(version == null ? "unknown" : version)
                    .append("  serial=").append(serial == null ? "unknown" : serial)
                    .append("  presses=").append(pressed == null ? "0"
                            : pressed.count + " (last " + time.format(new Date(pressed.lastAtWallMs))
                            + " " + gestureName(pressed.lastGesture) + (pressed.viaNotification ? " notify" : "") + ")")
                    .append('\n');
        }
    }

    private static String gestureName(int gesture) {
        switch (gesture) {
            case com.kooo.evcam.button.SmartButtonAd.SINGLE:
                return "single";
            case com.kooo.evcam.button.SmartButtonAd.DOUBLE:
                return "double";
            case com.kooo.evcam.button.SmartButtonAd.LONG:
                return "long";
            case com.kooo.evcam.button.SmartButtonAd.RELEASE:
                return "release";
            case com.kooo.evcam.button.SmartButtonAd.CLOCKWISE:
                return "cw";
            case com.kooo.evcam.button.SmartButtonAd.ANTICLOCKWISE:
                return "ccw";
            default:
                return "unknown";
        }
    }

    private static String listenName(com.kooo.evcam.button.SmartButtons.Listen listen) {
        switch (listen) {
            case DISABLED:
                return "disabled";
            case EXITED:
                return "paused (user exited)";
            case IDLE:
                return "idle (no paired accessories)";
            case NO_BLUETOOTH:
                return "no Bluetooth";
            case BLUETOOTH_OFF:
                return "Bluetooth OFF";
            case NO_PERMISSION:
                return "missing scan permission";
            case PARKED:
                return "paused (parked)";
            case SETTLING:
                return "settling (head unit woke)";
            case CONNECTING:
                return "connecting";
            case THROTTLED:
                return "throttled";
            case STARTING:
                return "starting";
            case LISTENING:
                return "listening";
            case FAILED:
                return "failed";
            case NOT_STARTED:
            default:
                return "not started";
        }
    }

    private static void appendLaneTransforms(StringBuilder sb, Context context) {
        sb.append("## 8.1 Lane Transforms").append('\n');
        try {
            com.kooo.evcam.profile.Profile profile = com.kooo.evcam.profile.RecordSpecs.effectiveProfile(context);
            for (String key : new String[]{"front", "back", "left", "right"}) {
                String role = com.kooo.evcam.profile.ProfileSizes.roleForCameraKey(key);
                if (role == null) {
                    continue;
                }
                com.kooo.evcam.profile.CameraProfile camera = profile.camera(role);
                sb.append(key).append(" (").append(role).append("): ");
                if (camera == null || camera.lanes.isEmpty()) {
                    sb.append("not configured").append('\n');
                    continue;
                }
                for (com.kooo.evcam.profile.LaneLayout lane : camera.lanes) {
                    sb.append('\n').append("    ").append(lane);
                }
                sb.append('\n');
                com.kooo.evcam.camera.MultiCameraManager manager = com.kooo.evcam.camera
                        .CameraManagerHolder.getInstance().getCameraManager();
                com.kooo.evcam.camera.SingleCamera single =
                        manager == null ? null : manager.getCamera(key);
                sb.append("    lastTransform: ")
                        .append(single == null ? "camera not started" : single.getLaneTransformNote())
                        .append('\n');
            }
        } catch (Exception e) {
            sb.append("!! Read failed: ").append(e).append('\n');
        }
        sb.append('\n');
    }

    private static void appendAppWarnings(StringBuilder sb, Context context) {
        sb.append('\n').append("## 9.1 Persisted App Warnings & Errors (last ")
                .append(APP_WARNINGS_MAX).append(")").append('\n');
        List<String> entries = AppLog.readWarnings(context, APP_WARNINGS_MAX);
        if (entries.isEmpty()) {
            sb.append("(none)").append('\n');
            return;
        }
        for (String entry : entries) {
            sb.append(entry).append('\n');
        }
    }

    private static void appendLogcat(StringBuilder sb) {
        sb.append("## 9. Recent Logcat (This Process)").append('\n');
        try {
            Process p = Runtime.getRuntime().exec(new String[]{
                    "logcat", "-d", "-v", "time", "-t", String.valueOf(LOGCAT_READ_LINES)});
            BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream()));
            List<String> kept = new ArrayList<>();
            int dropped = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                if (com.kooo.evcam.camera.LogcatNoise.isNoise(line)) {
                    dropped++;
                } else {
                    kept.add(com.kooo.evcam.camera.LogcatNoise.clip(line));
                }
            }
            reader.close();
            if (kept.isEmpty()) {
                sb.append("(no matching logcat lines)").append('\n');
            } else {
                sb.append("(filtered ").append(dropped).append(" container/codec/AdaptL noise lines)").append('\n');
                int from = Math.max(0, kept.size() - LOGCAT_MAX_LINES);
                for (int i = from; i < kept.size(); i++) {
                    sb.append(kept.get(i)).append('\n');
                }
            }
        } catch (Exception e) {
            AppLog.w(TAG, "Failed capturing logcat", e);
            sb.append("!! Capture failed (head unit may restrict logcat): ").append(e).append('\n');
        }
    }

    private static void appendHvacSeatVentProbe(StringBuilder sb) {
        sb.append("## IHvac SEAT/VENT Constants & Live Driver Readback").append('\n');
        sb.append(com.kooo.evcam.button.CarMoves.hvacSeatVentDiagnostics(
                com.kooo.evcam.telemetry.Telemetry.get().carAccess()));
        sb.append('\n');
    }

    private static void appendRainWiperProbe(StringBuilder sb) {
        sb.append("## ECARX Rain & Wiper Probe (Calibration)").append('\n');
        sb.append(com.kooo.evcam.button.CarMoves.rainWiperDiagnostics(
                com.kooo.evcam.telemetry.Telemetry.get().carAccess()));
        sb.append('\n');
    }

    private static void appendChassisDriveProbe(StringBuilder sb) {
        sb.append("## ECARX Chassis, Suspension, Drive Profiles, One-Pedal & Doors Probe").append('\n');
        sb.append(com.kooo.evcam.button.CarMoves.chassisDriveModeDiagnostics(
                com.kooo.evcam.telemetry.Telemetry.get().carAccess()));
        sb.append('\n');
    }
}
