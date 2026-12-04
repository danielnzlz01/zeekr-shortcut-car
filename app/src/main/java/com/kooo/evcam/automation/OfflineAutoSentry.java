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
    static final long MAX_CACHED_GPS_AGE_MS = 15 * 60_000L;
    private static final long GPS_PERSIST_MIN_INTERVAL_MS = 15_000L;
    private static final long[] CHECK_DELAYS_MS = {3_000L, 12_000L, 25_000L, 45_000L};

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
        if (zones == null || zones.isEmpty()) {
            return new Decision(Action.ARM_NOW, "no trusted zones");
        }

        // Prefer fresh live head-unit GPS; fall back to cached pre-garage entrance GPS (<= 15 min)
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
    private boolean listeningGps;
    private boolean handledThisDark;
    private int darkSessionGen;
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
            inst.reconcileGpsListener();
        });
    }

    public static void configUpdated(Context context) {
        Context appCtx = context.getApplicationContext();
        OfflineAutoSentry inst = instance();
        inst.main.post(() -> {
            inst.app = appCtx;
            inst.reconcileGpsListener();
        });
    }

    private void reconcileGpsListener() {
        if (app == null) return;
        boolean want = CarConfigStore.of(app).offlineAutoSentryEnabled()
                && !UserExit.isExited(app)
                && !ScreenState.dark();
        if (want == listeningGps) return;
        listeningGps = want;
        if (want) {
            Telemetry.get().addListener(this);
            captureValidGpsIfAvailable();
        } else {
            Telemetry.get().removeListener(this);
        }
    }

    @Override
    public void onScreenOn() {
        main.post(() -> {
            darkSessionGen++;
            handledThisDark = false;
            main.removeCallbacksAndMessages(null);
            reconcileGpsListener();
        });
    }

    @Override
    public void onScreenOff() {
        main.post(() -> {
            if (app == null || UserExit.isExited(app)) return;
            // Snapshot any last live GPS fix right before Parked stops GPS!
            captureValidGpsIfAvailable();
            reconcileGpsListener();
            if (!CarConfigStore.of(app).offlineAutoSentryEnabled()) return;
            darkSessionGen++;
            handledThisDark = false;
            final int gen = darkSessionGen;
            scheduleAttempt(gen, 0);
        });
    }

    @Override
    public void onReadingsChanged(Readings readings) {
        main.post(this::captureValidGpsIfAvailable);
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
        if (idx >= CHECK_DELAYS_MS.length) return;
        long delayMs = idx == 0
                ? CHECK_DELAYS_MS[0]
                : (CHECK_DELAYS_MS[idx] - CHECK_DELAYS_MS[idx - 1]);
        main.postDelayed(() -> runAttempt(gen, idx), Math.max(1_000L, delayMs));
    }

    private void runAttempt(int gen, int idx) {
        if (app == null || gen != darkSessionGen || handledThisDark || !ScreenState.dark() || UserExit.isExited(app)) {
            return;
        }
        CarConfigStore cfg = CarConfigStore.of(app);
        if (!cfg.offlineAutoSentryEnabled()) {
            handledThisDark = true;
            return;
        }
        Readings r = Telemetry.get().readings();
        VehicleState vst = Telemetry.get().latest();
        long nowElapsed = SystemClock.elapsedRealtime();
        long nowWall = System.currentTimeMillis();

        float speedKmh = 0f;
        String gear = "";
        boolean anyOpen = false;
        boolean frontSeat = false;
        Integer sentryCode = null;
        if (r != null) {
            Float spd = r.number(Signal.SPEED);
            if (spd != null) speedKmh = spd;
            String g = r.text(Signal.GEAR);
            if (g != null) gear = g;
            anyOpen = Boolean.TRUE.equals(r.bool(Signal.DOOR_DRIVER))
                    || Boolean.TRUE.equals(r.bool(Signal.DOOR_PASSENGER))
                    || Boolean.TRUE.equals(r.bool(Signal.DOOR_REAR_LEFT))
                    || Boolean.TRUE.equals(r.bool(Signal.DOOR_REAR_RIGHT))
                    || Boolean.TRUE.equals(r.bool(Signal.DOOR_TRUNK))
                    || Boolean.TRUE.equals(r.bool(Signal.DOOR_FRUNK));
            frontSeat = Boolean.TRUE.equals(r.bool(Signal.SEAT_DRIVER))
                    || Boolean.TRUE.equals(r.bool(Signal.SEAT_PASSENGER));
            sentryCode = com.kooo.evcam.telemetry.Sentry.forDecisions(r.code(Signal.SENTRY_MODE));
        }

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
        Decision d = decide(in, true, cfg.trustedZones());

        switch (d.action) {
            case DISABLED:
            case ALREADY_ARMED:
                handledThisDark = true;
                BlackBox.note("OfflineAutoSentry: " + d.action + " (" + d.detail + ")");
                return;
            case SKIP_TRUSTED_ZONE:
            case SKIP_NO_GPS:
                handledThisDark = true;
                BlackBox.noteImportant("OfflineAutoSentry: skipped — " + d.detail);
                return;
            case WAIT_SETTLE:
                BlackBox.note("OfflineAutoSentry: waiting (" + d.detail + "), retry #" + (idx + 1));
                scheduleAttempt(gen, idx + 1);
                return;
            case ARM_NOW:
                BlackBox.noteImportant("OfflineAutoSentry: arming Sentry locally (" + d.detail + ")");
                CarMoves.runRemote(app, "offline_auto_sentry", CarMoves.sentryOnIfLocked(), (res, detail) -> {
                    if (gen != darkSessionGen || !ScreenState.dark()) return;
                    if (res == CarMoves.Result.DONE) {
                        handledThisDark = true;
                        BlackBox.noteImportant("OfflineAutoSentry: Sentry armed locally (" + detail + ")");
                    } else if ((res == CarMoves.Result.NO_CHANGE || res == CarMoves.Result.UNAVAILABLE)
                            && idx + 1 < CHECK_DELAYS_MS.length) {
                        BlackBox.note("OfflineAutoSentry: retryable result " + res + " (" + detail + ") -> retry #" + (idx + 1));
                        scheduleAttempt(gen, idx + 1);
                    } else {
                        handledThisDark = true;
                        BlackBox.note("OfflineAutoSentry: finished with " + res + " (" + detail + ")");
                    }
                });
                return;
        }
    }
}
