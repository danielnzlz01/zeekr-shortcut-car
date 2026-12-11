/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.kooo.evcam.UserExit;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.button.CarMoves;
import com.kooo.evcam.hudnav.HudNavServer;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.telemetry.Readings;
import com.kooo.evcam.telemetry.Sentry;
import com.kooo.evcam.telemetry.Signal;
import com.kooo.evcam.telemetry.Telemetry;
import com.kooo.evcam.telemetry.VehicleState;

import java.util.List;
import java.util.Locale;

/**
 * Offline Car-Side Auto-Sentry running 100% locally on the head unit — works in zero-signal
 * underground parking garages and for any driver:
 * <ol>
 *   <li>Syncs {@code autoSentry.enabled} and {@code autoSentry.trustedZones} from OpenZeekr via {@code car_cfg}.</li>
 *   <li>While driving/awake, continuously caches valid head-unit GPS fixes (≤ 100 m accuracy) so
 *       underground garages retain the building entrance coordinates for up to 60 minutes.</li>
 *   <li>The instant the gear transitions from any non-Park gear ({@code D/R/N/...}) to {@code P}
 *       outside all Trusted Areas, enables Sentry Mode Standby ({@code VSTD = 1}) immediately via
 *       {@link CarMoves#sentryOnIfLocked()} and pushes {@code auto_sentry=standby} over the active
 *       HUD link so OpenZeekr caches the pre-armed state before Bluetooth disconnects.</li>
 *   <li>Zeekr's native BCM keeps Standby quiet while seated/unloading, arms {@code 1 -> 2} when
 *       the car locks, and resets {@code 1 -> 0} on the next drive. If the driver manually turns
 *       Sentry OFF on the screen while in {@code P}, records {@code manualOffThisPark} so neither
 *       car nor phone Layer-2 re-arms it behind the driver's back.</li>
 * </ol>
 */
public final class OfflineAutoSentry implements ScreenState.Listener, Telemetry.Listener {

    static final float MAX_GPS_ACCURACY_M = 100f;
    static final long MAX_LIVE_GPS_AGE_MS = 60_000L;
    /** 60-minute entrance GPS window so circling a full multi-level underground garage stays valid. */
    static final long MAX_CACHED_GPS_AGE_MS = 60 * 60_000L;
    /** Single retry delay when instantaneous non-P -> P sees no GPS fix yet. */
    static final long GPS_RETRY_DELAY_MS = 3_000L;
    private static final long GPS_PERSIST_MIN_INTERVAL_MS = 15_000L;
    /** Grace period after writing VSTD=1 before reading VSTD=0 counts as an explicit manual OFF. */
    static final long MANUAL_OFF_GRACE_MS = 2_500L;

    public enum Action {
        DISABLED,
        ALREADY_ARMED,
        NOT_PARKED,
        SKIP_TRUSTED_ZONE,
        SKIP_NO_GPS,
        ARM_NOW
    }

    public static final class Decision {
        public final Action action;
        public final String detail;

        public Decision(Action action, String detail) {
            this.action = action;
            this.detail = detail == null ? "" : detail;
        }
    }

    /** Pure input snapshot for unit-testable Offline Auto-Sentry decisions. */
    public static final class Input {
        public final String gear;
        public final Integer sentryCode;
        public final Double liveLat;
        public final Double liveLon;
        public final Float liveAccuracyM;
        public final Long liveAgeMs;
        public final Double cachedLat;
        public final Double cachedLon;
        public final Long cachedAgeMs;

        public Input(String gear, Integer sentryCode,
                     Double liveLat, Double liveLon, Float liveAccuracyM, Long liveAgeMs,
                     Double cachedLat, Double cachedLon, Long cachedAgeMs) {
            this.gear = gear == null ? "" : gear;
            this.sentryCode = sentryCode;
            this.liveLat = liveLat;
            this.liveLon = liveLon;
            this.liveAccuracyM = liveAccuracyM;
            this.liveAgeMs = liveAgeMs;
            this.cachedLat = cachedLat;
            this.cachedLon = cachedLon;
            this.cachedAgeMs = cachedAgeMs;
        }
    }

    /** Pure transition detector: fires strictly on any non-P gear (D/R/N/...) -> P. */
    public static boolean isDriveToParkTransition(String prevGear, String currentGear) {
        if (prevGear == null || currentGear == null) return false;
        String prev = prevGear.trim();
        String cur = currentGear.trim();
        if (prev.isEmpty() || cur.isEmpty()) return false;
        return !"P".equalsIgnoreCase(prev) && "P".equalsIgnoreCase(cur);
    }

    /** Pure decision function (unit-tested in {@code OfflineAutoSentryTest}). */
    public static Decision decide(Input in, boolean enabled, List<CarConfigStore.TrustedZone> zones) {
        if (!enabled) {
            return new Decision(Action.DISABLED, "disabled");
        }
        if (in == null || !"P".equalsIgnoreCase(in.gear.trim())) {
            return new Decision(Action.NOT_PARKED, "gear=" + (in == null ? "" : in.gear));
        }
        if (in.sentryCode != null && in.sentryCode >= 1 && in.sentryCode <= 4) {
            return new Decision(Action.ALREADY_ARMED, "sentry=" + in.sentryCode);
        }
        return evaluateZones(in, zones);
    }

    /** Pure helper: true when Sentry flipped back to OFF (0) after we armed Standby in P. */
    public static boolean isManualOffObserved(
            boolean armedThisPark,
            String currentGear,
            Integer sentryCode,
            long elapsedSinceArmedMs
    ) {
        if (!armedThisPark || currentGear == null || !"P".equalsIgnoreCase(currentGear.trim())) {
            return false;
        }
        if (elapsedSinceArmedMs < MANUAL_OFF_GRACE_MS) {
            return false;
        }
        return sentryCode != null && sentryCode == Sentry.OFF;
    }

    private static Decision evaluateZones(Input in, List<CarConfigStore.TrustedZone> zones) {
        if (zones == null || zones.isEmpty()) {
            return new Decision(Action.ARM_NOW, "no trusted zones");
        }
        Double useLat = null;
        Double useLon = null;
        String gpsSource = "";
        if (in.liveLat != null && in.liveLon != null
                && SolarTimes.isValidCoordinate(in.liveLat, in.liveLon)
                && (in.liveAccuracyM == null || (in.liveAccuracyM >= 0f && in.liveAccuracyM <= MAX_GPS_ACCURACY_M))
                && (in.liveAgeMs == null || (in.liveAgeMs >= 0L && in.liveAgeMs <= MAX_LIVE_GPS_AGE_MS))) {
            useLat = in.liveLat;
            useLon = in.liveLon;
            gpsSource = "live";
        } else if (in.cachedLat != null && in.cachedLon != null
                && SolarTimes.isValidCoordinate(in.cachedLat, in.cachedLon)
                && in.cachedAgeMs != null && in.cachedAgeMs >= 0L && in.cachedAgeMs <= MAX_CACHED_GPS_AGE_MS) {
            useLat = in.cachedLat;
            useLon = in.cachedLon;
            gpsSource = "cached";
        }

        if (useLat == null || useLon == null) {
            return new Decision(Action.SKIP_NO_GPS, "no fresh or cached GPS with trusted zones configured");
        }

        for (CarConfigStore.TrustedZone z : zones) {
            if (z == null || !SolarTimes.isValidCoordinate(z.lat, z.lon)) continue;
            double dist = distanceMeters(useLat, useLon, z.lat, z.lon);
            if (dist <= z.radiusM) {
                String label = z.name.isEmpty() ? "Trusted Area" : z.name;
                return new Decision(Action.SKIP_TRUSTED_ZONE,
                        String.format(Locale.US, "%s (%d m <= %d m, %s GPS)",
                                label, (int) Math.round(dist), z.radiusM, gpsSource));
            }
        }
        return new Decision(Action.ARM_NOW,
                String.format(Locale.US, "outside %d trusted zone(s) (%s GPS)", zones.size(), gpsSource));
    }

    private static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double r = 6_371_008.8;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2.0) * Math.sin(dLon / 2.0);
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return r * c;
    }

    private static volatile OfflineAutoSentry instance;

    private static OfflineAutoSentry instance() {
        OfflineAutoSentry inst = instance;
        if (inst == null) {
            synchronized (OfflineAutoSentry.class) {
                inst = instance;
                if (inst == null) {
                    inst = new OfflineAutoSentry();
                    instance = inst;
                }
            }
        }
        return inst;
    }

    private static final String TELEMETRY_USER = "offline_auto_sentry";

    private final Handler main = new Handler(Looper.getMainLooper());
    private Context app;
    private boolean installed;
    private boolean gpsAcquired;
    private boolean listeningTelemetry;
    private String lastGear = "";
    private int parkTriggerGen;
    private long lastGpsSavedWallMs;
    private volatile boolean armedThisPark;
    private volatile long armedAtElapsedMs;
    private volatile boolean manualOffThisPark;

    private OfflineAutoSentry() {
    }

    public static void install(Context context) {
        Context appCtx = context.getApplicationContext();
        OfflineAutoSentry inst = instance();
        inst.main.post(() -> {
            inst.app = appCtx;
            if (!inst.installed) {
                inst.installed = true;
                ScreenState.addListener(inst);
            }
            inst.reconcileTelemetryListener();
        });
    }

    public static void configUpdated(Context context) {
        Context appCtx = context.getApplicationContext();
        OfflineAutoSentry inst = instance();
        inst.main.post(() -> {
            inst.app = appCtx;
            inst.reconcileTelemetryListener();
        });
    }

    /** True when the driver explicitly turned Sentry OFF while in P after auto-standby armed it. */
    public static boolean isManualOffForCurrentPark() {
        OfflineAutoSentry inst = instance;
        return inst != null && inst.manualOffThisPark;
    }

    /** True when OfflineAutoSentry armed Standby (1) during the current Park session. */
    public static boolean isStandbyArmedForCurrentPark() {
        OfflineAutoSentry inst = instance;
        return inst != null && inst.armedThisPark;
    }

    private void reconcileTelemetryListener() {
        if (app == null) return;
        boolean enabled = CarConfigStore.of(app).offlineAutoSentryEnabled() && !UserExit.isExited(app);
        if (enabled != gpsAcquired) {
            gpsAcquired = enabled;
            if (enabled) {
                // Acquire live GPS while awake/driving (Telemetry.setParked pauses GPS when parked)
                Telemetry.get().acquire(app, TELEMETRY_USER);
            } else {
                Telemetry.get().release(TELEMETRY_USER);
            }
        }
        boolean want = enabled && !ScreenState.dark();
        if (want == listeningTelemetry) return;
        listeningTelemetry = want;
        if (want) {
            Telemetry.get().addListener(this);
            captureValidGpsIfAvailable();
            Readings r = Telemetry.get().readings();
            if (r != null) {
                String g = r.text(Signal.GEAR);
                if (g != null && !g.trim().isEmpty()) {
                    lastGear = g.trim();
                }
            }
        } else {
            Telemetry.get().removeListener(this);
        }
    }

    @Override
    public void onScreenOn() {
        main.post(this::reconcileTelemetryListener);
    }

    @Override
    public void onScreenOff() {
        main.post(() -> {
            if (app == null || UserExit.isExited(app)) return;
            // Snapshot last valid live GPS before Parked pauses GPS; no dark-mode retry timers needed!
            captureValidGpsIfAvailable();
            reconcileTelemetryListener();
        });
    }

    @Override
    public void onReadingsChanged(Readings readings) {
        main.post(() -> {
            if (app == null || UserExit.isExited(app) || ScreenState.dark()) return;
            captureValidGpsIfAvailable();
            if (readings == null) return;

            String curGear = readings.text(Signal.GEAR);
            curGear = curGear == null ? "" : curGear.trim();
            if (!curGear.isEmpty()) {
                if (isDriveToParkTransition(lastGear, curGear)) {
                    lastGear = curGear;
                    onEnteredParkFromDrive();
                    return;
                }
                if (!"P".equalsIgnoreCase(curGear)) {
                    // Left Park -> clear any prior Park-session flags & pending GPS retry.
                    parkTriggerGen++;
                    armedThisPark = false;
                    manualOffThisPark = false;
                }
                lastGear = curGear;
            }

            // Detect explicit manual Sentry OFF on the center screen while staying in P.
            if (armedThisPark && !manualOffThisPark && "P".equalsIgnoreCase(lastGear)) {
                Integer sentryCode = Sentry.forDecisions(readings.code(Signal.SENTRY_MODE));
                long elapsed = Math.max(0L, SystemClock.elapsedRealtime() - armedAtElapsedMs);
                if (isManualOffObserved(armedThisPark, lastGear, sentryCode, elapsed)) {
                    manualOffThisPark = true;
                    armedThisPark = false;
                    BlackBox.noteImportant("OfflineAutoSentry: driver manually turned Sentry OFF in P -> respecting override");
                    HudNavServer.pushStatus("auto_sentry=manual_off");
                }
            }
        });
    }

    private void onEnteredParkFromDrive() {
        parkTriggerGen++;
        armedThisPark = false;
        manualOffThisPark = false;
        final int gen = parkTriggerGen;
        evaluateAndArmOnPark(gen, false);
    }

    private void evaluateAndArmOnPark(int gen, boolean isGpsRetry) {
        if (app == null || gen != parkTriggerGen || UserExit.isExited(app)) return;
        CarConfigStore cfg = CarConfigStore.of(app);
        if (!cfg.offlineAutoSentryEnabled()) return;

        captureValidGpsIfAvailable();
        Readings r = Telemetry.get().readings();
        com.kooo.evcam.telemetry.CarAccess access = Telemetry.get().carAccess();
        VehicleState vst = Telemetry.get().latest();
        long nowElapsed = SystemClock.elapsedRealtime();
        long nowWall = System.currentTimeMillis();

        String gear = (r != null && r.text(Signal.GEAR) != null) ? r.text(Signal.GEAR).trim() : lastGear;
        Integer sentryCode = readSentryDecisionLive(r, access);

        Double liveLat = vst != null ? vst.latitude : null;
        Double liveLon = vst != null ? vst.longitude : null;
        Float liveAcc = vst != null ? vst.positionAccuracy : null;
        Long liveAge = (vst != null && vst.positionAt != null) ? Math.max(0L, nowElapsed - vst.positionAt) : null;

        long cachedAt = cfg.lastValidGpsAtMs();
        Double cachedLat = cachedAt > 0L ? cfg.lastValidGpsLat() : null;
        Double cachedLon = cachedAt > 0L ? cfg.lastValidGpsLon() : null;
        Long cachedAge = cachedAt > 0L ? Math.max(0L, nowWall - cachedAt) : null;

        Input in = new Input(gear, sentryCode, liveLat, liveLon, liveAcc, liveAge, cachedLat, cachedLon, cachedAge);
        Decision d = decide(in, true, cfg.trustedZones());

        switch (d.action) {
            case DISABLED:
            case NOT_PARKED:
                return;
            case ALREADY_ARMED:
                armedThisPark = true;
                armedAtElapsedMs = nowElapsed;
                BlackBox.note("OfflineAutoSentry: already armed on P (" + d.detail + ")");
                HudNavServer.pushStatus("auto_sentry=standby");
                return;
            case SKIP_TRUSTED_ZONE:
                BlackBox.noteImportant("OfflineAutoSentry: skipped on P — " + d.detail);
                HudNavServer.pushStatus("auto_sentry=trusted_skip");
                return;
            case SKIP_NO_GPS:
                if (!isGpsRetry) {
                    BlackBox.note("OfflineAutoSentry: no GPS on P -> single retry in 3 s");
                    main.postDelayed(() -> evaluateAndArmOnPark(gen, true), GPS_RETRY_DELAY_MS);
                } else {
                    BlackBox.noteImportant("OfflineAutoSentry: skipped on P — " + d.detail);
                }
                return;
            case ARM_NOW:
                BlackBox.noteImportant("OfflineAutoSentry: non-P -> P outside zones -> arming Standby (" + d.detail + ")");
                CarMoves.runRemote(app, "offline_auto_sentry_park", CarMoves.sentryOnIfLocked(), (res, detail) -> {
                    if (gen != parkTriggerGen) return;
                    if (res == CarMoves.Result.DONE) {
                        armedThisPark = true;
                        armedAtElapsedMs = SystemClock.elapsedRealtime();
                        BlackBox.noteImportant("OfflineAutoSentry: Sentry Standby (1) armed instantly on P (" + detail + ")");
                        HudNavServer.pushStatus("auto_sentry=standby");
                    } else {
                        BlackBox.noteImportant("OfflineAutoSentry: arm on P returned " + res + " (" + detail + ")");
                    }
                });
                return;
        }
    }

    private void captureValidGpsIfAvailable() {
        if (app == null) return;
        long nowWall = System.currentTimeMillis();
        if (nowWall - lastGpsSavedWallMs < GPS_PERSIST_MIN_INTERVAL_MS) {
            return;
        }
        VehicleState vst = Telemetry.get().latest();
        if (vst == null || vst.latitude == null || vst.longitude == null) return;
        if (!SolarTimes.isValidCoordinate(vst.latitude, vst.longitude)) return;
        if (vst.positionAccuracy != null && (vst.positionAccuracy < 0f || vst.positionAccuracy > MAX_GPS_ACCURACY_M)) {
            return;
        }
        if (vst.positionAt != null) {
            long age = Math.max(0L, SystemClock.elapsedRealtime() - vst.positionAt);
            if (age > MAX_LIVE_GPS_AGE_MS) return;
        }
        lastGpsSavedWallMs = nowWall;
        CarConfigStore.of(app).recordLastValidGps(vst.latitude, vst.longitude, nowWall);
    }

    private static Integer readSentryDecisionLive(Readings r, com.kooo.evcam.telemetry.CarAccess access) {
        if (access != null) {
            Integer raw = access.read(Signal.SENTRY_MODE.id);
            if (raw == null) {
                raw = access.read(Signal.SENTRY_MODE.id, 0x80000000);
            }
            Object decoded = Signal.SENTRY_MODE.decode(raw);
            if (decoded instanceof Integer) {
                return Sentry.forDecisions((Integer) decoded);
            }
        }
        return r != null ? Sentry.forDecisions(r.code(Signal.SENTRY_MODE)) : null;
    }
}
