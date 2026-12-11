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
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.telemetry.Readings;
import com.kooo.evcam.telemetry.Signal;
import com.kooo.evcam.telemetry.Telemetry;
import com.kooo.evcam.telemetry.VehicleState;

import java.util.List;
import java.util.Locale;

/**
 * Offline Car-Side Auto-Sentry running 100% locally on the head unit — works in zero-signal
 * underground parking garages even when neither phone nor car has mobile data:
 * <ol>
 *   <li>Syncs {@code autoSentry.enabled} and {@code autoSentry.trustedZones} from OpenZeekr via {@code car_cfg}.</li>
 *   <li>While driving/awake, caches the last valid head-unit GPS fix (≤ 100 m accuracy) so entering an
 *       underground garage preserves the building entrance coordinates for up to 15 minutes.</li>
 *   <li>When the driver exits and the center screen turns off ({@link ScreenState.Listener#onScreenOff}),
 *       checks after +3 s (with retries at +12 s and +25 s for walk-away lock / trunk closing) that the
 *       car is parked in {@code P}, all doors/trunk/frunk are closed, no front seats are occupied, and
 *       the car is outside all Trusted Areas, then calls {@link CarMoves#sentryOnIfLocked()} over ECARX.</li>
 *   <li>Cancelled immediately if {@link #onScreenOn} fires (driver returns), and never re-arms twice
 *       within the same dark session.</li>
 * </ol>
 */
public final class OfflineAutoSentry implements ScreenState.Listener, Telemetry.Listener {

    static final float MAX_GPS_ACCURACY_M = 100f;
    static final long MAX_LIVE_GPS_AGE_MS = 60_000L;
    /** 60-minute entrance GPS window so circling a full multi-level underground garage stays valid. */
    static final long MAX_CACHED_GPS_AGE_MS = 60 * 60_000L;
    private static final long GPS_PERSIST_MIN_INTERVAL_MS = 15_000L;
    /** Retry ladder up to 15 min while dark & waiting for trunk/frunk/door unloading to finish. */
    static final long[] CHECK_DELAYS_MS = {
            3_000L, 12_000L, 25_000L, 45_000L,
            90_000L, 180_000L, 300_000L, 480_000L, 660_000L, 900_000L
    };
    private static final long EDGE_RECHECK_DELAY_MS = 3_000L;

    public enum Action {
        DISABLED,
        ALREADY_ARMED,
        WAIT_SETTLE,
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
        public final float speedKmh;
        public final String gear;
        public final boolean anyDoorOrLidOpen;
        public final boolean frontSeatOccupied;
        public final Integer sentryCode;
        public final Double liveLat;
        public final Double liveLon;
        public final Float liveAccuracyM;
        public final Long liveAgeMs;
        public final Double cachedLat;
        public final Double cachedLon;
        public final Long cachedAgeMs;

        public Input(float speedKmh, String gear, boolean anyDoorOrLidOpen, boolean frontSeatOccupied,
                     Integer sentryCode,
                     Double liveLat, Double liveLon, Float liveAccuracyM, Long liveAgeMs,
                     Double cachedLat, Double cachedLon, Long cachedAgeMs) {
            this.speedKmh = speedKmh;
            this.gear = gear == null ? "" : gear;
            this.anyDoorOrLidOpen = anyDoorOrLidOpen;
            this.frontSeatOccupied = frontSeatOccupied;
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

    /** Pure decision function (unit-tested in {@code OfflineAutoSentryTest}). */
    public static Decision decide(Input in, boolean enabled, List<CarConfigStore.TrustedZone> zones) {
        if (!enabled) {
            return new Decision(Action.DISABLED, "disabled");
        }
        if (in.sentryCode != null && in.sentryCode >= 1 && in.sentryCode <= 4) {
            return new Decision(Action.ALREADY_ARMED, "sentry=" + in.sentryCode);
        }
        boolean parked = "P".equalsIgnoreCase(in.gear) || (in.gear.isEmpty() && in.speedKmh < 1.0f);
        if (!parked || in.speedKmh >= 1.0f) {
            return new Decision(Action.WAIT_SETTLE, "not parked (gear=" + in.gear + ")");
        }
        if (in.anyDoorOrLidOpen) {
            return new Decision(Action.WAIT_SETTLE, "door/trunk/frunk open");
        }
        if (in.frontSeatOccupied) {
            return new Decision(Action.WAIT_SETTLE, "front seat occupied");
        }
        // Prefer fresh live head-unit GPS; fall back to cached pre-garage entrance GPS (<= 60 min)
        return evaluateZones(in, zones);
    }

    /**
     * Pure helper: when the driver stepped out ({@code !frontSeatOccupied}) outside all Trusted
     * Areas and is still unloading the trunk/frunk/doors ({@code anyDoorOrLidOpen}) after
     * {@code >= 10 s} in dark mode, pre-arming Sentry Standby ({@code 1}) BEFORE
     * {@code ChannelRules.HOLD_MS} (30 s) keeps {@code CameraKeeper} dark surround recording alive
     * continuously across 1–5 min trunk unloading (Zeekr BCM then arms {@code 1 -> 2} on lock).
     */
    static final long STANDBY_PREARM_MIN_DARK_MS = 10_000L;

    public static boolean shouldPreArmStandbyBeforeDarkRelease(
            Input in,
            boolean enabled,
            List<CarConfigStore.TrustedZone> zones,
            long elapsedDarkMs
    ) {
        if (!enabled || in == null) return false;
        if (elapsedDarkMs < STANDBY_PREARM_MIN_DARK_MS) return false;
        if (in.sentryCode != null && in.sentryCode >= 1 && in.sentryCode <= 4) return false;
        boolean parked = "P".equalsIgnoreCase(in.gear) || (in.gear.isEmpty() && in.speedKmh < 1.0f);
        if (!parked || in.speedKmh >= 1.0f) return false;
        if (in.frontSeatOccupied || !in.anyDoorOrLidOpen) return false;
        return evaluateZones(in, zones).action == Action.ARM_NOW;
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

    private final Handler main = new Handler(Looper.getMainLooper());
    private Context app;
    private boolean installed;
    private boolean listeningTelemetry;
    private boolean handledThisDark;
    private boolean awaitingSettle;
    private boolean edgeRecheckQueued;
    private boolean standbyPreArmedThisDark;
    private int currentAttemptIdx;
    private int darkSessionGen;
    private long darkSinceElapsedMs;
    private long lastGpsSavedWallMs;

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

    private static final String TELEMETRY_USER = "offline_auto_sentry";
    private boolean gpsAcquired;

    /**
     * Stay subscribed to {@link Telemetry} while awake (caching valid entrance GPS) AND while
     * dark-but-unhandled (so closing a trunk/frunk/door after 5+ min of unloading fires an
     * immediate re-check). Detaches immediately once handled or Android goes to sleep.
     */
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
        boolean want = enabled && (!ScreenState.dark() || (!handledThisDark && !ScreenState.androidOff()));
        if (want == listeningTelemetry) return;
        listeningTelemetry = want;
        if (want) {
            Telemetry.get().addListener(this);
            if (!ScreenState.dark()) {
                captureValidGpsIfAvailable();
            }
        } else {
            Telemetry.get().removeListener(this);
        }
    }

    @Override
    public void onScreenOn() {
        main.post(() -> {
            darkSessionGen++;
            handledThisDark = false;
            awaitingSettle = false;
            edgeRecheckQueued = false;
            standbyPreArmedThisDark = false;
            darkSinceElapsedMs = 0L;
            currentAttemptIdx = 0;
            main.removeCallbacksAndMessages(null);
            reconcileTelemetryListener();
        });
    }

    @Override
    public void onScreenOff() {
        main.post(() -> {
            if (app == null || UserExit.isExited(app)) return;
            // Snapshot any last live GPS fix right before Parked stops GPS!
            captureValidGpsIfAvailable();
            if (!CarConfigStore.of(app).offlineAutoSentryEnabled()) {
                handledThisDark = true;
                reconcileTelemetryListener();
                return;
            }
            darkSessionGen++;
            handledThisDark = false;
            awaitingSettle = false;
            edgeRecheckQueued = false;
            standbyPreArmedThisDark = false;
            darkSinceElapsedMs = SystemClock.elapsedRealtime();
            currentAttemptIdx = 0;
            reconcileTelemetryListener();
            final int gen = darkSessionGen;
            scheduleAttempt(gen, 0);
        });
    }

    @Override
    public void onReadingsChanged(Readings readings) {
        main.post(() -> {
            if (app == null || UserExit.isExited(app)) return;
            if (!ScreenState.dark()) {
                captureValidGpsIfAvailable();
                return;
            }
            // While dark and waiting for a trunk/frunk/door/seat to settle, react immediately when
            // all closures are closed and front seats clear — even if unloading took > 5 minutes.
            if (awaitingSettle && !handledThisDark && !edgeRecheckQueued && readings != null) {
                boolean anyOpen = Boolean.TRUE.equals(readings.bool(Signal.DOOR_DRIVER))
                        || Boolean.TRUE.equals(readings.bool(Signal.DOOR_PASSENGER))
                        || Boolean.TRUE.equals(readings.bool(Signal.DOOR_REAR_LEFT))
                        || Boolean.TRUE.equals(readings.bool(Signal.DOOR_REAR_RIGHT))
                        || Boolean.TRUE.equals(readings.bool(Signal.DOOR_TRUNK))
                        || Boolean.TRUE.equals(readings.bool(Signal.DOOR_FRUNK));
                boolean frontSeat = Boolean.TRUE.equals(readings.bool(Signal.SEAT_DRIVER))
                        || Boolean.TRUE.equals(readings.bool(Signal.SEAT_PASSENGER));
                if (!anyOpen && !frontSeat) {
                    edgeRecheckQueued = true;
                    final int gen = darkSessionGen;
                    final int idx = Math.min(currentAttemptIdx, CHECK_DELAYS_MS.length - 1);
                    BlackBox.note("OfflineAutoSentry: trunk/door/seat cleared while dark -> checking in 3 s");
                    main.postDelayed(() -> {
                        edgeRecheckQueued = false;
                        runAttempt(gen, idx);
                    }, EDGE_RECHECK_DELAY_MS);
                }
            }
        });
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

    private void scheduleAttempt(int gen, int idx) {
        if (idx >= CHECK_DELAYS_MS.length) {
            // Exhausted timed retries — stop polling if still dark, but keep event listener until sleep.
            return;
        }
        currentAttemptIdx = idx;
        long delayMs = idx == 0
                ? CHECK_DELAYS_MS[0]
                : (CHECK_DELAYS_MS[idx] - CHECK_DELAYS_MS[idx - 1]);
        main.postDelayed(() -> runAttempt(gen, idx), Math.max(1_000L, delayMs));
    }

    private void finishDarkSession() {
        handledThisDark = true;
        awaitingSettle = false;
        edgeRecheckQueued = false;
        reconcileTelemetryListener();
    }

    private static boolean readDoorOpenLive(Readings r, com.kooo.evcam.telemetry.CarAccess access, Signal signal) {
        if (access != null) {
            Integer raw = signal.zone != 0 ? access.read(signal.id, signal.zone) : access.read(signal.id);
            Object decoded = signal.decode(raw);
            if (decoded instanceof Boolean) {
                return (Boolean) decoded;
            }
        }
        return r != null && Boolean.TRUE.equals(r.bool(signal));
    }

    private static boolean readSeatOccupiedLive(Readings r, com.kooo.evcam.telemetry.CarAccess access, Signal signal) {
        if (access != null) {
            Integer raw = signal.kind == Signal.Kind.SENSOR_EVENT
                    ? access.sensorEvent(signal.id)
                    : (signal.zone != 0 ? access.read(signal.id, signal.zone) : access.read(signal.id));
            Object decoded = signal.decode(raw);
            if (decoded instanceof Boolean) {
                return (Boolean) decoded;
            }
        }
        return r != null && Boolean.TRUE.equals(r.bool(signal));
    }

    private static Integer readSentryDecisionLive(Readings r, com.kooo.evcam.telemetry.CarAccess access) {
        if (access != null) {
            Integer raw = access.read(Signal.SENTRY_MODE.id);
            if (raw == null) {
                raw = access.read(Signal.SENTRY_MODE.id, 0x80000000);
            }
            Object decoded = Signal.SENTRY_MODE.decode(raw);
            if (decoded instanceof Integer) {
                return com.kooo.evcam.telemetry.Sentry.forDecisions((Integer) decoded);
            }
        }
        return r != null ? com.kooo.evcam.telemetry.Sentry.forDecisions(r.code(Signal.SENTRY_MODE)) : null;
    }

    private void runAttempt(int gen, int idx) {
        if (app == null || gen != darkSessionGen || handledThisDark || !ScreenState.dark() || UserExit.isExited(app)) {
            return;
        }
        if (ScreenState.androidOff()) {
            finishDarkSession();
            return;
        }
        CarConfigStore cfg = CarConfigStore.of(app);
        if (!cfg.offlineAutoSentryEnabled()) {
            finishDarkSession();
            return;
        }
        Readings r = Telemetry.get().readings();
        com.kooo.evcam.telemetry.CarAccess access = Telemetry.get().carAccess();
        VehicleState vst = Telemetry.get().latest();
        long nowElapsed = SystemClock.elapsedRealtime();
        long nowWall = System.currentTimeMillis();

        float speedKmh = 0f;
        String gear = "";
        if (r != null) {
            Float spd = r.number(Signal.SPEED);
            if (spd != null) speedKmh = spd;
            String g = r.text(Signal.GEAR);
            if (g != null) gear = g;
        }
        boolean anyOpen = readDoorOpenLive(r, access, Signal.DOOR_DRIVER)
                || readDoorOpenLive(r, access, Signal.DOOR_PASSENGER)
                || readDoorOpenLive(r, access, Signal.DOOR_REAR_LEFT)
                || readDoorOpenLive(r, access, Signal.DOOR_REAR_RIGHT)
                || readDoorOpenLive(r, access, Signal.DOOR_TRUNK)
                || readDoorOpenLive(r, access, Signal.DOOR_FRUNK);
        boolean frontSeat = readSeatOccupiedLive(r, access, Signal.SEAT_DRIVER)
                || readSeatOccupiedLive(r, access, Signal.SEAT_PASSENGER);
        Integer sentryCode = readSentryDecisionLive(r, access);

        Double liveLat = vst != null ? vst.latitude : null;
        Double liveLon = vst != null ? vst.longitude : null;
        Float liveAcc = vst != null ? vst.positionAccuracy : null;
        Long liveAge = (vst != null && vst.positionAt != null) ? Math.max(0L, nowElapsed - vst.positionAt) : null;

        long cachedAt = cfg.lastValidGpsAtMs();
        Double cachedLat = cachedAt > 0L ? cfg.lastValidGpsLat() : null;
        Double cachedLon = cachedAt > 0L ? cfg.lastValidGpsLon() : null;
        Long cachedAge = cachedAt > 0L ? Math.max(0L, nowWall - cachedAt) : null;

        Input in = new Input(speedKmh, gear, anyOpen, frontSeat, sentryCode,
                liveLat, liveLon, liveAcc, liveAge, cachedLat, cachedLon, cachedAge);
        List<CarConfigStore.TrustedZone> zones = cfg.trustedZones();
        Decision d = decide(in, true, zones);

        switch (d.action) {
            case DISABLED:
            case ALREADY_ARMED:
                finishDarkSession();
                BlackBox.note("OfflineAutoSentry: " + d.action + " (" + d.detail + ")");
                return;
            case SKIP_TRUSTED_ZONE:
            case SKIP_NO_GPS:
                finishDarkSession();
                BlackBox.noteImportant("OfflineAutoSentry: skipped — " + d.detail);
                return;
            case WAIT_SETTLE: {
                long elapsedDarkMs = darkSinceElapsedMs > 0L ? Math.max(0L, nowElapsed - darkSinceElapsedMs) : 0L;
                if (!standbyPreArmedThisDark
                        && shouldPreArmStandbyBeforeDarkRelease(in, true, zones, elapsedDarkMs)) {
                    standbyPreArmedThisDark = true;
                    BlackBox.noteImportant("OfflineAutoSentry: pre-arming Sentry Standby (1) while unloading ("
                            + d.detail + ") so CameraKeeper dark recording stays alive");
                    CarMoves.runRemote(app, "offline_auto_sentry_standby", CarMoves.sentryOnIfLocked(), (res, detail) -> {
                        if (gen != darkSessionGen || !ScreenState.dark()) return;
                        if (res == CarMoves.Result.DONE) {
                            finishDarkSession();
                            BlackBox.noteImportant("OfflineAutoSentry: Sentry Standby pre-armed (" + detail + ")");
                        } else {
                            standbyPreArmedThisDark = false;
                            awaitingSettle = true;
                            BlackBox.note("OfflineAutoSentry: standby pre-arm returned " + res + " (" + detail + ") -> retrying");
                            scheduleAttempt(gen, idx + 1);
                        }
                    });
                    return;
                }
                awaitingSettle = true;
                BlackBox.note("OfflineAutoSentry: waiting (" + d.detail + "), retry #" + (idx + 1));
                scheduleAttempt(gen, idx + 1);
                return;
            }
            case ARM_NOW:
                awaitingSettle = false;
                BlackBox.noteImportant("OfflineAutoSentry: arming Sentry locally (" + d.detail + ")");
                CarMoves.runRemote(app, "offline_auto_sentry", CarMoves.sentryOnIfLocked(), (res, detail) -> {
                    if (gen != darkSessionGen || !ScreenState.dark()) return;
                    if (res == CarMoves.Result.DONE) {
                        finishDarkSession();
                        BlackBox.noteImportant("OfflineAutoSentry: Sentry armed locally (" + detail + ")");
                    } else if ((res == CarMoves.Result.NO_CHANGE || res == CarMoves.Result.UNAVAILABLE)
                            && idx + 1 < CHECK_DELAYS_MS.length) {
                        awaitingSettle = true;
                        BlackBox.note("OfflineAutoSentry: retryable result " + res + " (" + detail + ") -> retry #" + (idx + 1));
                        scheduleAttempt(gen, idx + 1);
                    } else {
                        finishDarkSession();
                        BlackBox.note("OfflineAutoSentry: finished with " + res + " (" + detail + ")");
                    }
                });
                return;
        }
    }
}
