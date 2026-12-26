/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.core.content.ContextCompat;

import com.kooo.evcam.AppConfig;
import com.kooo.evcam.UserExit;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.button.CarMoves;
import com.kooo.evcam.camera.CameraKeeper;
import com.kooo.evcam.camera.ChannelFacts;
import com.kooo.evcam.screen.Parked;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.telemetry.CarAccess;
import com.kooo.evcam.telemetry.CarNames;
import com.kooo.evcam.telemetry.Readings;
import com.kooo.evcam.telemetry.Sentry;
import com.kooo.evcam.telemetry.Signal;
import com.kooo.evcam.telemetry.Telemetry;
import com.kooo.evcam.telemetry.VehicleState;

import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Offline in-car Auto Sunshade (driver-agnostic, no Bluetooth phone required):
 * <ul>
 *   <li>Opens the sunroof shade <b>once</b> per night whenever the car is awake/driving after sunset
 *       — OR immediately if sunset arrives while driving.</li>
 *   <li>Subsequent trips during the same night do nothing (0 extra motor cycles when car is set
 *       to keep sunshade state on key-fob lock).</li>
 *   <li>If nobody drives between sunset and sunrise, the shade never opens (protected by
 *       {@link ScreenState#dark()}/{@link Parked#is()} against remote wakes/pre-climate).</li>
 *   <li>Closes <b>once</b> after sunrise — while driving across sunrise, on the next daytime trip
 *       (including multi-day covered-garage stays and prior Cloudy-Day Opens), <b>or autonomously
 *       while parked if the head unit is awake in Sentry Mode</b> (skipping synced Covered Trusted
 *       Areas) — whenever an auto-open hasn't been closed yet.</li>
 *   <li>Acquires live {@link Telemetry} GPS while awake/driving (auto-paused by {@link Parked}
 *       when parked) so leaving a covered home garage triggers immediate close for any driver.</li>
 * </ul>
 */
public final class AutoSunshade implements ScreenState.Listener, Telemetry.Listener {

    private static final String TELEMETRY_USER = "auto_sunshade";
    /** Check sunshade state / covered-zone exit every 3 s while awake or driving. */
    private static final long POLL_MS = 3_000L;
    /** Minimum gap between sunshade actuation attempts (avoids motor chatter on retries). */
    private static final long RETRY_COOLDOWN_MS = 30_000L;
    /** Minimum gap between parked-awake telemetry catch-up evaluations. */
    private static final long PARKED_EVAL_THROTTLE_MS = 30_000L;
    /** Minimum gap between Android LocationManager fallback refreshes when Telemetry GPS is unavailable. */
    private static final long ANDROID_LOC_REFRESH_MS = 60_000L;
    /** Minimum gap between SharedPreferences GPS writes while driving (prevents eMMC wear & QueuedWork ANRs). */
    private static final long GPS_PERSIST_MIN_INTERVAL_MS = 20_000L;
    /** Minimum movement delta (meters) that justifies persisting GPS before the time throttle elapses. */
    private static final double GPS_PERSIST_MIN_DELTA_M = 150.0;
    /** Max cached-GPS age trusted to defer a driving close inside a covered zone while moving. */
    static final long DRIVING_CACHED_GPS_MAX_AGE_MS = 3 * 60_000L;
    /** Speed threshold (km/h) indicating the car is actively driving away from a garage. */
    static final float DRIVING_MOVING_SPEED_KMH = 15.0f;
    /** Continuous forward driving duration before pushing {@code drive_departed} over BT. */
    static final long DEPARTURE_SUSTAIN_MS = 10_000L;
    /**
     * Traffic-proof OR threshold: cumulative forward distance (meters) in {@code D} that also
     * triggers {@code drive_departed} even when crawling below {@value #DRIVING_MOVING_SPEED_KMH} km/h.
     */
    static final float DEPARTURE_DISTANCE_M = 50.0f;
    static final float TRAFFIC_CREEP_MIN_SPEED_KMH = 0.5f;
    /** Grace period after an automated open/close while the shade motor finishes moving (Zeekr 7X takes ~18-22 s). */
    static final long MANUAL_OVERRIDE_GRACE_MS = 30_000L;
    /** Extended directional grace window: ignore steps still moving monotonically toward our commanded target. */
    static final long MANUAL_OVERRIDE_DIRECTIONAL_GRACE_MS = 45_000L;
    /** Minimum post-command settle time before opposite-direction movement counts as a manual interruption. */
    static final long MANUAL_REVERSE_SETTLE_MS = 5_000L;
    /** Continuous active optical rainfall duration required before auto-opening the sunshade (ignores multi-spray washer cleanups). */
    static final long RAIN_SUSTAIN_MS = 90_000L;
    /** Poll interval for calibrated Zeekr 7X optical rain sensor + AUTO-stalk + passive wash probe. */
    private static final long RAIN_POLL_INTERVAL_MS = 3_000L;
    /** Consecutive dry polls (~9 s) required to reset the rain timer (tolerates momentary dry reads right after a wiper sweep). */
    static final int RAIN_DRY_RESET_POLLS = 3;
    /**
     * Calibrated on Zeekr 7X via {@code IVehicle.SETTING_FUNC_OMS_DETECTION_RAIN_FALL_STATUS}
     * ({@code 0x20314900}) with 90 s sustain, Drive-only ({@code D}) gate, and wiper-stalk toggle reset.
     */
    static final boolean RAIN_OPEN_CALIBRATED = true;
    /** Default hot-cabin ceiling (°C) above which rain/wiper auto-open is skipped. */
    static final int RAIN_OPEN_MAX_CABIN_C = 30;
    private static final int MAX_RETRIES_PER_CYCLE = 2;

    public enum Action {
        NONE,
        OPEN,
        CLOSE
    }

    public static final class Decision {
        public final Action action;
        public final String cycleKey;

        Decision(Action action, String cycleKey) {
            this.action = action;
            this.cycleKey = cycleKey;
        }
    }

    private static final AutoSunshade INSTANCE = new AutoSunshade();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable pollTask = this::pollTick;
    private final Runnable transitionTask = this::onSolarTransition;
    private final Runnable parkedSunriseTask = this::onParkedSunriseDue;

    private Context app;
    private boolean installed;
    private boolean watching;
    private boolean inFlight;
    private long lastAttemptElapsedMs;
    private long lastAndroidLocElapsedMs;
    private long lastGpsPersistElapsedMs;
    private double lastGpsPersistLat = Double.NaN;
    private double lastGpsPersistLon = Double.NaN;
    private long lastParkedCheckElapsedMs;
    private long parkedSunriseTargetWallMs;
    private String retryCycleKey = "";
    private int retryCount;
    private String lastDeferredCoveredZone = "";
    private Integer lastObservedShadeStep;
    private Integer lastAutoShadeTargetStep;
    private volatile boolean manualOverrideActive;
    private boolean nightHandledThisSession;
    private long lastAutoShadeActuatedElapsedMs;
    private long lastRainPollElapsedMs;
    private long rainWiperActiveSinceElapsedMs;
    private int rainConsecutiveDryPolls;
    private Boolean lastObservedAutoWiperStalk;
    private boolean rainCheckInFlight;
    private long driveMovingSinceElapsedMs;
    private long lastDriveDistanceSampleElapsedMs;
    private float driveForwardDistanceM;
    private boolean driveDepartedNotifiedThisSession;

    private AutoSunshade() {
    }

    /** True when the driver manually moved the sunshade during the current drive. */
    public static boolean isManualOverrideActive() {
        return INSTANCE.manualOverrideActive;
    }

    /** Clears per-drive manual override (e.g., when user sends an explicit manual OpenZeekr command). */
    public static void clearManualOverride() {
        INSTANCE.manualOverrideActive = false;
        INSTANCE.lastAutoShadeActuatedElapsedMs = SystemClock.elapsedRealtime();
        INSTANCE.lastAutoShadeTargetStep = null;
    }

    /** Pure provenance helper: true when the offline rain/wiper watcher opened the shade today. */
    static boolean isRainOpenedForDay(SolarTimes.Evaluation solar, String lastRainOpenedDayKey) {
        if (solar == null || solar.isNight) {
            return false;
        }
        String rainDay = lastRainOpenedDayKey == null ? "" : lastRainOpenedDayKey.trim();
        return !rainDay.isEmpty() && rainDay.equals(solar.dayKey);
    }

    /** True when the car's ECARX rain/wiper watcher opened the sunshade during today's daytime. */
    public static boolean isRainOpenedToday(Context context) {
        if (context == null) {
            return false;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(context);
        String rainDay = store.lastRainOpenedDayKey();
        if (rainDay == null || rainDay.trim().isEmpty()) {
            return false;
        }
        SolarTimes.Evaluation solar = SolarTimes.evaluateByElevation(
                System.currentTimeMillis(), store.lat(), store.lon(), TimeZone.getDefault(),
                store.amCloseElevDeg(), store.pmOpenElevDeg());
        return isRainOpenedForDay(solar, rainDay);
    }

    /**
     * Pure gate for emitting the once-per-drive {@code drive_departed} BT push event so OpenZeekr
     * can run an immediate sky/sunshade check (~10-15 s after leaving a covered home garage).
     */
    static boolean isSustainedDriveDeparture(String gear, Float speedKmh,
                                             long movingSinceElapsedMs, long nowElapsedMs,
                                             long sustainMs, boolean alreadyNotified) {
        if (alreadyNotified || !"D".equals(gear) || speedKmh == null || Float.isNaN(speedKmh)
                || speedKmh < DRIVING_MOVING_SPEED_KMH) {
            return false;
        }
        return movingSinceElapsedMs > 0L && (nowElapsedMs - movingSinceElapsedMs) >= sustainMs;
    }

    /**
     * Traffic-proof departure gate: fires when EITHER sustained speed ({@code >= 15 km/h for 10 s})
     * OR cumulative forward creep distance in {@code D} ({@code >= 50 m}) is reached.
     */
    static boolean shouldNotifyDriveDeparture(String gear, Float speedKmh,
                                              long movingSinceElapsedMs, long nowElapsedMs,
                                              long sustainMs, float forwardDistanceM,
                                              float minDistanceM, boolean alreadyNotified) {
        if (alreadyNotified || !"D".equals(gear)) {
            return false;
        }
        if (isSustainedDriveDeparture(gear, speedKmh, movingSinceElapsedMs, nowElapsedMs,
                sustainMs, false)) {
            return true;
        }
        return forwardDistanceM >= minDistanceM && minDistanceM > 0f;
    }

    /** Reads the live ECARX sunshade step ({@code 1..26}) if available, or {@code null}. */
    public static Integer readLiveSunshadeStepNow() {
        return readLiveSunshadeStep();
    }

    /** Backwards-compatible pure detector without target-step awareness. */
    static boolean detectManualShadeChange(Integer prevStep, Integer curStep, boolean inFlight,
                                           long nowElapsedMs, long lastAutoActuatedElapsedMs) {
        return detectManualShadeChange(prevStep, curStep, inFlight, nowElapsedMs,
                lastAutoActuatedElapsedMs, null);
    }

    /**
     * Pure detector: true when the sunshade moved meaningfully outside our own automation travel.
     * Ignores steps moving monotonically toward {@code autoTargetStep} (1 or 26) for up to
     * {@value #MANUAL_OVERRIDE_DIRECTIONAL_GRACE_MS} ms while still catching a driver who reverses
     * direction mid-travel after {@value #MANUAL_REVERSE_SETTLE_MS} ms.
     */
    static boolean detectManualShadeChange(Integer prevStep, Integer curStep, boolean inFlight,
                                           long nowElapsedMs, long lastAutoActuatedElapsedMs,
                                           Integer autoTargetStep) {
        if (prevStep == null || curStep == null || inFlight) {
            return false;
        }
        if (prevStep < 1 || prevStep > 26 || curStep < 1 || curStep > 26) {
            return false;
        }
        int delta = curStep - prevStep;
        int absDelta = Math.abs(delta);
        if (absDelta < 3) {
            return false;
        }
        if (lastAutoActuatedElapsedMs > 0L) {
            long sinceAutoMs = nowElapsedMs - lastAutoActuatedElapsedMs;
            boolean movingTowardTarget = autoTargetStep != null
                    && ((autoTargetStep <= 1 && delta < 0) || (autoTargetStep >= 26 && delta > 0));
            boolean movingAwayFromTarget = autoTargetStep != null
                    && ((autoTargetStep <= 1 && delta > 0) || (autoTargetStep >= 26 && delta < 0));
            if (sinceAutoMs < MANUAL_OVERRIDE_GRACE_MS) {
                // Inside 30 s motor-travel grace: only flag a clear opposite-direction driver reversal
                // after the initial settle window.
                return movingAwayFromTarget && sinceAutoMs >= MANUAL_REVERSE_SETTLE_MS && absDelta >= 4;
            }
            if (sinceAutoMs < MANUAL_OVERRIDE_DIRECTIONAL_GRACE_MS && movingTowardTarget) {
                return false;
            }
        }
        return true;
    }

    /** Backwards-compatible gate assuming Drive gear ({@code "D"}). */
    static boolean shouldTriggerRainOpen(boolean wiperActive,
                                         long nowElapsedMs,
                                         long activeSinceElapsedMs,
                                         long sustainMs,
                                         boolean isNight,
                                         boolean manualOverride,
                                         boolean alreadyOpenedToday,
                                         Integer liveShadeStep,
                                         Float cabinTempC,
                                         int maxCabinTempC) {
        return shouldTriggerRainOpen(wiperActive, nowElapsedMs, activeSinceElapsedMs, sustainMs,
                isNight, manualOverride, alreadyOpenedToday, liveShadeStep, cabinTempC,
                maxCabinTempC, "D");
    }

    /**
     * Pure gate for opening the sunshade offline on sustained daytime optical rainfall detection
     * while driving in {@code D} (ignoring parked windshield cleanings, car washes, and hot cabins).
     */
    static boolean shouldTriggerRainOpen(boolean wiperActive,
                                         long nowElapsedMs,
                                         long activeSinceElapsedMs,
                                         long sustainMs,
                                         boolean isNight,
                                         boolean manualOverride,
                                         boolean alreadyOpenedToday,
                                         Integer liveShadeStep,
                                         Float cabinTempC,
                                         int maxCabinTempC,
                                         String gear) {
        if (!wiperActive || isNight || manualOverride || alreadyOpenedToday || !"D".equals(gear)) {
            return false;
        }
        if (activeSinceElapsedMs <= 0L || (nowElapsedMs - activeSinceElapsedMs) < sustainMs) {
            return false;
        }
        if (liveShadeStep == null || liveShadeStep > 5) {
            return false;
        }
        return cabinTempC == null || Float.isNaN(cabinTempC) || cabinTempC < maxCabinTempC;
    }

    /** Pure helper: resets the rain sustain timer whenever the driver toggles AUTO <-> OFF/LOW/HIGH. */
    static boolean shouldResetRainTimerOnStalkChange(Boolean prevAutoStalkOn, Boolean curAutoStalkOn) {
        return prevAutoStalkOn != null && curAutoStalkOn != null && !prevAutoStalkOn.equals(curAutoStalkOn);
    }

    public static void install(Context context) {
        Context appCtx = context.getApplicationContext();
        INSTANCE.main.post(() -> {
            INSTANCE.app = appCtx;
            if (!INSTANCE.installed) {
                INSTANCE.installed = true;
                ScreenState.addListener(INSTANCE);
            }
            INSTANCE.reconcile();
        });
    }

    public static void settingsChanged(Context context) {
        Context appCtx = context.getApplicationContext();
        INSTANCE.main.post(() -> {
            INSTANCE.app = appCtx;
            INSTANCE.retryCycleKey = "";
            INSTANCE.retryCount = 0;
            INSTANCE.reconcile();
        });
    }

    /**
     * Records a successful remote (BT RFCOMM / ntfy) sunshade command so local solar automation
     * stays in sync and doesn't double-actuate later in the same cycle.
     */
    public static void recordRemoteResult(Context context, boolean open) {
        if (context == null) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        INSTANCE.main.post(() -> {
            INSTANCE.lastAutoShadeActuatedElapsedMs = SystemClock.elapsedRealtime();
            INSTANCE.lastAutoShadeTargetStep = open ? 26 : 1;
            AutoSunshadeStore store = AutoSunshadeStore.of(appCtx);
            long nowMs = System.currentTimeMillis();
            SolarTimes.Evaluation solar = SolarTimes.evaluateByElevation(
                    nowMs, store.lat(), store.lon(), TimeZone.getDefault(),
                    store.amCloseElevDeg(), store.pmOpenElevDeg());
            String nowClock = SolarTimes.formatTime(nowMs, TimeZone.getDefault());
            if (!open && !solar.isNight) {
                store.markDayClosed(solar.dayKey);
                if (solar.dayKey.equals(store.lastRainOpenedDayKey())) {
                    store.markRainOpenedDay("");
                }
                String updatedNightKey = nightKeyAfterDaytimeClose(store.lastOpenedNightKey(), solar.dayKey);
                if (!updatedNightKey.equals(store.lastOpenedNightKey())) {
                    store.markNightOpened(updatedNightKey);
                }
                store.setLastStatus("Closed (remote) " + nowClock);
                INSTANCE.cancelParkedSunrise();
            } else if (open && solar.isNight) {
                INSTANCE.nightHandledThisSession = true;
                store.markNightOpened(solar.nightKey);
                store.setLastStatus("Opened (remote) " + nowClock);
            } else if (!open) {
                // Explicit remote close during nighttime: mark this night session handled and set
                // manualOverrideActive so AutoSunshade does not immediately re-open during this trip.
                INSTANCE.nightHandledThisSession = true;
                INSTANCE.manualOverrideActive = true;
                store.setLastStatus("Closed (remote) " + nowClock);
            } else {
                // Daytime remote open (e.g. OpenZeekr Cloudy-Day Open):
                // 1) markDayClosed(dayKey) so today's daytime loop keeps it open, AND
                // 2) markNightOpened(dayKey) so tonight doesn't double-open AND tomorrow morning
                //    automatically closes it when sunny/driving!
                store.markDayClosed(solar.dayKey);
                store.markNightOpened(solar.dayKey);
                store.setLastStatus("Opened (cloudy/remote) " + nowClock);
                INSTANCE.cancelParkedSunrise();
            }
        });
    }

    /**
     * Pure helper: when a daytime cloudy/rain open is later closed back up during daytime (e.g.
     * sun breaks out mid-drive), clears today's stale {@code lastOpenedNightKey} so tonight's
     * sunset/night open still fires normally.
     */
    static String nightKeyAfterDaytimeClose(String lastOpenedNightKey, String dayKey) {
        String opened = lastOpenedNightKey == null ? "" : lastOpenedNightKey.trim();
        String day = dayKey == null ? "" : dayKey.trim();
        if (!day.isEmpty() && day.equals(opened)) {
            return "";
        }
        return opened;
    }

    /**
     * Pure helper: on a fresh awake/driving session at night, re-open the sunshade when the live
     * ECARX shade step reads closed ({@code <= 5}) — e.g. because Zeekr 7X auto-closed the shade
     * on lock between an earlier evening trip and a later night trip — while skipping once handled
     * for this awake session or if the driver manually adjusted the shade during this trip.
     */
    static boolean shouldReopenClosedShadeOnNewNightTrip(SolarTimes.Evaluation solar,
                                                         boolean nightHandledThisSession,
                                                         boolean manualOverride,
                                                         Integer liveShadeStep) {
        if (solar == null || !solar.isNight || nightHandledThisSession || manualOverride) {
            return false;
        }
        return liveShadeStep != null && liveShadeStep >= 1 && liveShadeStep <= 5;
    }

    /**
     * Pure persistence check: true when an auto-open ({@code lastOpenedNightKey}) occurred on or
     * after the most recent recorded close day ({@code lastClosedDayKey}), covering both normal
     * overnight opens, multi-day covered-garage stays, and prior-day Cloudy-Day Opens.
     */
    public static boolean hasUnclosedOpen(String lastOpenedNightKey, String lastClosedDayKey) {
        String opened = lastOpenedNightKey == null ? "" : lastOpenedNightKey.trim();
        if (opened.isEmpty()) {
            return false;
        }
        String closed = lastClosedDayKey == null ? "" : lastClosedDayKey.trim();
        return closed.isEmpty() || opened.compareTo(closed) >= 0;
    }

    /**
     * Pure driver-agnostic decision rule (unit-tested in {@code AutoSunshadeTest}):
     * <ul>
     *   <li>Night + awake/driving in car + not yet opened this night -&gt; {@link Action#OPEN}</li>
     *   <li>Day + awake/driving in car + an unclosed auto-open exists + not yet closed today -&gt; {@link Action#CLOSE}</li>
     *   <li>Otherwise -&gt; {@link Action#NONE}</li>
     * </ul>
     */
    public static Decision evaluate(SolarTimes.Evaluation solar,
                                    String lastOpenedNightKey, String lastClosedDayKey) {
        if (solar == null) {
            return new Decision(Action.NONE, "");
        }
        String opened = lastOpenedNightKey == null ? "" : lastOpenedNightKey.trim();
        String closed = lastClosedDayKey == null ? "" : lastClosedDayKey.trim();
        if (solar.isNight) {
            if (!solar.nightKey.equals(opened)) {
                return new Decision(Action.OPEN, solar.nightKey);
            }
            return new Decision(Action.NONE, "");
        }
        if (hasUnclosedOpen(opened, closed) && !solar.dayKey.equals(closed)) {
            return new Decision(Action.CLOSE, solar.dayKey);
        }
        return new Decision(Action.NONE, "");
    }

    /** Backwards-compatible overload (driver-agnostic: {@code phoneConnected} is no longer required). */
    public static Decision evaluate(SolarTimes.Evaluation solar, boolean phoneConnected,
                                    String lastOpenedNightKey, String lastClosedDayKey) {
        return evaluate(solar, lastOpenedNightKey, lastClosedDayKey);
    }

    /**
     * Pure guard: defer daytime sunrise catch-up CLOSE while the car is still inside a synced
     * Covered Trusted Area (e.g. moving the car inside a home garage to open the trunk). Once
     * live GPS exits the covered zone, returns false so {@code pollTick} closes automatically.
     * Nighttime OPEN is never deferred.
     */
    public static boolean shouldDeferDrivingClose(Action action,
                                                  boolean skipCoveredZones,
                                                  String insideCoveredZoneName) {
        return action == Action.CLOSE
                && skipCoveredZones
                && insideCoveredZoneName != null
                && !insideCoveredZoneName.trim().isEmpty();
    }

    /**
     * Pure guard: avoid letting a stale overnight cached GPS coordinate (e.g. Home Garage) defer
     * daytime closing indefinitely while the car is already actively driving away without a fresh
     * satellite fix yet.
     */
    static boolean shouldTrustCachedGpsForDrivingDefer(long gpsAtMs, long nowWallMs, Float speedKmh) {
        if (gpsAtMs <= 0L || nowWallMs < gpsAtMs) {
            return false;
        }
        long ageMs = nowWallMs - gpsAtMs;
        if (ageMs <= DRIVING_CACHED_GPS_MAX_AGE_MS) {
            return true;
        }
        // If car is stationary / crawling inside a garage with weak GPS, still trust cached zone;
        // once actively moving >= 15 km/h with stale GPS, stop deferring.
        return speedKmh == null || speedKmh < DRIVING_MOVING_SPEED_KMH;
    }

    /** Pure check: true when the live ECARX sunshade step already matches the desired open/close state. */
    public static boolean isShadeAlreadyInTargetState(Action action, Integer liveShadeStep) {
        if (action == null || liveShadeStep == null || liveShadeStep < 1 || liveShadeStep > 26) {
            return false;
        }
        if (action == Action.CLOSE) {
            return liveShadeStep == 1;
        }
        if (action == Action.OPEN) {
            return liveShadeStep == 26;
        }
        return false;
    }

    /**
     * Pure decision rule for autonomous parked-awake sunrise close while Sentry Mode keeps the
     * head unit awake (unit-tested in {@code AutoSunshadeTest}):
     * <ul>
     *   <li>Never opens while parked (only closes after sunrise).</li>
     *   <li>Requires head unit awake ({@code !androidOff}) and Sentry/dark-recording active.</li>
     *   <li>Requires an unclosed auto-open and no close recorded yet for {@code dayKey}.</li>
     *   <li>Skips when {@code skipCoveredZones} is enabled and the car is inside a synced Covered
     *       Trusted Area.</li>
     * </ul>
     */
    public static Decision evaluateParkedAwake(SolarTimes.Evaluation solar,
                                               boolean androidOff,
                                               boolean sentryAwake,
                                               String lastOpenedNightKey,
                                               String lastClosedDayKey,
                                               boolean skipCoveredZones,
                                               String insideCoveredZoneName) {
        if (solar == null || androidOff || !sentryAwake || solar.isNight) {
            return new Decision(Action.NONE, "");
        }
        String opened = lastOpenedNightKey == null ? "" : lastOpenedNightKey.trim();
        String closed = lastClosedDayKey == null ? "" : lastClosedDayKey.trim();
        if (!hasUnclosedOpen(opened, closed) || solar.dayKey.equals(closed)) {
            return new Decision(Action.NONE, "");
        }
        if (skipCoveredZones && insideCoveredZoneName != null && !insideCoveredZoneName.trim().isEmpty()) {
            return new Decision(Action.NONE, "");
        }
        return new Decision(Action.CLOSE, solar.dayKey);
    }

    private boolean isDrivingNow() {
        try {
            return ChannelFacts.drivingNow();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * True when a human is awake in the car ({@code !ScreenState.dark() && !Parked.is()}) OR the
     * vehicle is actively driving ({@code !ScreenState.androidOff() && isDrivingNow()}). Remote
     * pre-climate / Sentry wakes while parked always return false.
     */
    private boolean isAwakeInCar() {
        return (!ScreenState.dark() && !Parked.is()) || (!ScreenState.androidOff() && isDrivingNow());
    }

    private void reconcile() {
        if (app == null) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(app);
        boolean want = store.enabled() && !UserExit.isExited(app);
        if (want == watching) {
            if (want) {
                if (isAwakeInCar()) {
                    scheduleCheck();
                } else {
                    scheduleParkedSunriseIfNeeded();
                }
            }
            return;
        }
        watching = want;
        if (want) {
            Telemetry.get().addListener(this);
            // Acquire live GPS while awake/driving (Telemetry.setParked pauses GPS when parked)
            Telemetry.get().acquire(app, TELEMETRY_USER);
            BlackBox.note("自动遮阳帘：已开启（全驾驶者离线太阳时 + 哨兵日出兜底）");
            if (isAwakeInCar()) {
                scheduleCheck();
            } else {
                scheduleParkedSunriseIfNeeded();
            }
        } else {
            Telemetry.get().removeListener(this);
            Telemetry.get().release(TELEMETRY_USER);
            main.removeCallbacks(pollTask);
            main.removeCallbacks(transitionTask);
            cancelParkedSunrise();
            nightHandledThisSession = false;
            retryCycleKey = "";
            retryCount = 0;
            lastAutoShadeTargetStep = null;
            driveMovingSinceElapsedMs = 0L;
            lastDriveDistanceSampleElapsedMs = 0L;
            driveForwardDistanceM = 0f;
            driveDepartedNotifiedThisSession = false;
            BlackBox.note("自动遮阳帘：已停止");
        }
    }

    @Override
    public void onScreenOn() {
        main.post(() -> {
            cancelParkedSunrise();
            if (watching) {
                scheduleCheck();
            }
        });
    }

    @Override
    public void onScreenOff() {
        main.post(() -> {
            if (!isAwakeInCar()) {
                main.removeCallbacks(pollTask);
                main.removeCallbacks(transitionTask);
                manualOverrideActive = false;
                nightHandledThisSession = false;
                retryCycleKey = "";
                retryCount = 0;
                lastObservedShadeStep = null;
                lastAutoShadeTargetStep = null;
                rainWiperActiveSinceElapsedMs = 0L;
                rainConsecutiveDryPolls = 0;
                lastObservedAutoWiperStalk = null;
                driveMovingSinceElapsedMs = 0L;
                lastDriveDistanceSampleElapsedMs = 0L;
                driveForwardDistanceM = 0f;
                driveDepartedNotifiedThisSession = false;
                if (watching) {
                    scheduleParkedSunriseIfNeeded();
                }
            }
        });
    }

    @Override
    public void onReadingsChanged(Readings readings) {
        if (!watching || app == null) {
            return;
        }
        if (isAwakeInCar()) {
            // pollTick() already refreshes & throttles GPS persistence every 3s while awake.
            if (parkedSunriseTargetWallMs > 0L) {
                main.post(this::scheduleCheck);
            } else if (ScreenState.dark() || Parked.is()) {
                // Background-restarted drive (drivingNow=true while ScreenState still dark): ensure poll loop runs!
                main.post(this::evaluateAndAct);
            }
            return;
        }
        if (ScreenState.androidOff()) {
            return;
        }
        long nowWall = System.currentTimeMillis();
        if (parkedSunriseTargetWallMs > 0L && nowWall >= parkedSunriseTargetWallMs) {
            main.post(this::onParkedSunriseDue);
            return;
        }
        long elapsed = SystemClock.elapsedRealtime();
        if (elapsed - lastParkedCheckElapsedMs >= PARKED_EVAL_THROTTLE_MS) {
            lastParkedCheckElapsedMs = elapsed;
            main.post(this::scheduleParkedSunriseIfNeeded);
        }
    }

    private void cancelParkedSunrise() {
        main.removeCallbacks(parkedSunriseTask);
        parkedSunriseTargetWallMs = 0L;
    }

    private boolean isSentryAwakeForParkedClose() {
        if (app == null || ScreenState.androidOff()) {
            return false;
        }
        Readings r = Telemetry.get().readings();
        Integer sentryCode = r != null ? Sentry.forDecisions(r.code(Signal.SENTRY_MODE)) : null;
        if (sentryCode != null && sentryCode >= Sentry.ON) {
            return true;
        }
        try {
            return new AppConfig(app).isScreenOffKeepRecording() && CameraKeeper.get(app).isRecording();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void scheduleParkedSunriseIfNeeded() {
        cancelParkedSunrise();
        if (!watching || app == null || ScreenState.androidOff()) {
            return;
        }
        if (isAwakeInCar()) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(app);
        if (!store.enabled()) {
            return;
        }
        String opened = store.lastOpenedNightKey();
        String closed = store.lastClosedDayKey();
        if (!hasUnclosedOpen(opened, closed)) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        SolarTimes.Evaluation solar = SolarTimes.evaluateByElevation(
                nowMs, store.lat(), store.lon(), TimeZone.getDefault(),
                store.amCloseElevDeg(), store.pmOpenElevDeg());
        if (!solar.isNight) {
            if (!solar.dayKey.equals(closed)
                    && !solar.dayKey.equals(store.lastParkedSkippedDayKey())
                    && isSentryAwakeForParkedClose()) {
                onParkedSunriseDue();
            }
            return;
        }
        long targetWallMs = solar.nextTransitionMs + 1_500L;
        long delayMs = targetWallMs - nowMs;
        if (delayMs > 0L && delayMs <= 18L * 3600_000L) {
            parkedSunriseTargetWallMs = targetWallMs;
            main.postDelayed(parkedSunriseTask, delayMs);
            BlackBox.note("自动遮阳帘：已预约停车日出关闭（"
                    + SolarTimes.formatTime(targetWallMs, TimeZone.getDefault()) + "，车机醒着时离线执行）");
        }
    }

    private void onParkedSunriseDue() {
        cancelParkedSunrise();
        if (!watching || app == null || inFlight || ScreenState.androidOff()) {
            return;
        }
        if (isAwakeInCar()) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(app);
        if (!store.enabled()) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        SolarTimes.Evaluation solar = SolarTimes.evaluateByElevation(
                nowMs, store.lat(), store.lon(), TimeZone.getDefault(),
                store.amCloseElevDeg(), store.pmOpenElevDeg());
        if (solar.isNight) {
            scheduleParkedSunriseIfNeeded();
            return;
        }
        if (solar.dayKey.equals(store.lastParkedSkippedDayKey())) {
            return;
        }
        boolean sentryAwake = isSentryAwakeForParkedClose();
        CarConfigStore carCfg = CarConfigStore.of(app);
        boolean skipCovered = carCfg.sunshadeSkipCoveredZones();
        String coveredZone = skipCovered ? resolveInsideCoveredZone(carCfg, store, false) : null;

        if (sentryAwake && skipCovered && coveredZone != null
                && hasUnclosedOpen(store.lastOpenedNightKey(), store.lastClosedDayKey())
                && !solar.dayKey.equals(store.lastClosedDayKey())) {
            // Record ONLY parked skip (not markDayClosed) so leaving the covered garage for a
            // daytime drive still triggers the missed sunrise close!
            store.markParkedDaySkipped(solar.dayKey);
            store.setLastStatus("Skipped parked in " + coveredZone);
            BlackBox.note("自动遮阳帘：停车日出跳过（位于有顶棚信任区域 " + coveredZone + "，日间开车仍会自动关闭）");
            return;
        }

        Decision decision = evaluateParkedAwake(
                solar,
                ScreenState.androidOff(),
                sentryAwake,
                store.lastOpenedNightKey(),
                store.lastClosedDayKey(),
                skipCovered,
                coveredZone);
        if (decision.action != Action.CLOSE) {
            return;
        }
        if (isShadeAlreadyInTargetState(decision.action, readLiveSunshadeStep())) {
            String nowClock = SolarTimes.formatTime(System.currentTimeMillis(), TimeZone.getDefault());
            store.markDayClosed(decision.cycleKey);
            if (decision.cycleKey.equals(store.lastRainOpenedDayKey())) {
                store.markRainOpenedDay("");
            }
            store.setLastStatus("Already closed " + nowClock);
            BlackBox.note("自动遮阳帘：停车日出检查发现已关闭，跳过动作 (" + decision.cycleKey + ")");
            return;
        }

        long elapsed = SystemClock.elapsedRealtime();
        if (decision.cycleKey.equals(retryCycleKey)) {
            if (retryCount >= MAX_RETRIES_PER_CYCLE) {
                return;
            }
            if (elapsed - lastAttemptElapsedMs < RETRY_COOLDOWN_MS) {
                main.postDelayed(parkedSunriseTask, RETRY_COOLDOWN_MS - (elapsed - lastAttemptElapsedMs) + 500L);
                return;
            }
        } else {
            retryCycleKey = decision.cycleKey;
            retryCount = 0;
        }

        inFlight = true;
        lastAttemptElapsedMs = elapsed;
        lastAutoShadeActuatedElapsedMs = elapsed;
        lastAutoShadeTargetStep = 1;
        BlackBox.note("自动遮阳帘：停车哨兵日出到达，离线关闭未关闭的遮阳帘 (" + decision.cycleKey + ")");
        CarMoves.runRemote(app, "auto_sunshade_parked_close", CarMoves.sunshade(false), (res, detail) -> main.post(() -> {
            inFlight = false;
            lastAutoShadeActuatedElapsedMs = SystemClock.elapsedRealtime();
            String nowClock = SolarTimes.formatTime(System.currentTimeMillis(), TimeZone.getDefault());
            if (res == CarMoves.Result.DONE) {
                retryCount = 0;
                store.markDayClosed(decision.cycleKey);
                if (decision.cycleKey.equals(store.lastRainOpenedDayKey())) {
                    store.markRainOpenedDay("");
                }
                store.setLastStatus("Closed (parked) " + nowClock);
                BlackBox.noteImportant("自动遮阳帘：停车离线已关闭 (" + decision.cycleKey + ") "
                        + (detail == null ? "" : detail));
            } else {
                retryCount++;
                store.setLastStatus("Parked close failed " + nowClock + " (" + res + ")");
                BlackBox.noteImportant("自动遮阳帘：停车离线关闭失败 " + res
                        + (detail == null ? "" : " " + detail));
                if (retryCount < MAX_RETRIES_PER_CYCLE && watching && !ScreenState.androidOff()
                        && !isAwakeInCar()) {
                    main.postDelayed(parkedSunriseTask, RETRY_COOLDOWN_MS + 1_000L);
                }
            }
        }));
    }

    private String resolveInsideCoveredZone(CarConfigStore carCfg, AutoSunshadeStore sunStore,
                                            boolean forDriving) {
        List<CarConfigStore.TrustedZone> zones = carCfg.trustedZones();
        if (zones.isEmpty()) {
            return null;
        }
        VehicleState st = Telemetry.get().latest();
        if (st != null && st.latitude != null && st.longitude != null
                && SolarTimes.isValidCoordinate(st.latitude, st.longitude)) {
            return CarConfigStore.matchCoveredZone(st.latitude, st.longitude, zones);
        }
        double lastLat = carCfg.lastValidGpsLat();
        double lastLon = carCfg.lastValidGpsLon();
        if (SolarTimes.isValidCoordinate(lastLat, lastLon)) {
            if (!forDriving || shouldTrustCachedGpsForDrivingDefer(
                    carCfg.lastValidGpsAtMs(),
                    System.currentTimeMillis(),
                    st != null ? st.speedKmh : null)) {
                return CarConfigStore.matchCoveredZone(lastLat, lastLon, zones);
            }
            return null;
        }
        if (!forDriving && sunStore.hasCoords()) {
            return CarConfigStore.matchCoveredZone(sunStore.lat(), sunStore.lon(), zones);
        }
        return null;
    }

    private static Integer readLiveSunshadeStep() {
        try {
            CarAccess access = Telemetry.get().carAccess();
            if (access != null) {
                Integer step = access.read(Signal.SUNROOF_SHADE.id, CarNames.sunroofShadeWindow());
                if (step == null) {
                    step = access.read(Signal.SUNROOF_SHADE.id, CarNames.zone(CarNames.ALL));
                }
                if (step == null) {
                    step = access.read(Signal.SUNROOF_SHADE.id);
                }
                if (step != null && step >= 1 && step <= 26) {
                    return step;
                }
            }
            Readings r = Telemetry.get().readings();
            Integer cached = r != null ? r.code(Signal.SUNROOF_SHADE) : null;
            return (cached != null && cached >= 1 && cached <= 26) ? cached : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private void scheduleCheck() {
        main.removeCallbacks(pollTask);
        main.removeCallbacks(transitionTask);
        cancelParkedSunrise();
        if (!watching || !isAwakeInCar()) {
            return;
        }
        pollTick();
        scheduleNextSolarTransition();
    }

    private void onSolarTransition() {
        if (!watching || !isAwakeInCar()) {
            return;
        }
        BlackBox.note("自动遮阳帘：日出/日落时刻到达，立即检查");
        evaluateAndAct();
        scheduleNextSolarTransition();
    }

    private void scheduleNextSolarTransition() {
        main.removeCallbacks(transitionTask);
        if (!watching || app == null || !isAwakeInCar()) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(app);
        long nowMs = System.currentTimeMillis();
        SolarTimes.Evaluation solar = SolarTimes.evaluateByElevation(
                nowMs, store.lat(), store.lon(), TimeZone.getDefault(),
                store.amCloseElevDeg(), store.pmOpenElevDeg());
        long delayMs = solar.nextTransitionMs - nowMs + 1_500L;
        if (delayMs > 0 && delayMs <= 18L * 3600_000L) {
            main.postDelayed(transitionTask, delayMs);
        }
    }

    private void pollTick() {
        main.removeCallbacks(pollTask);
        if (!watching || !isAwakeInCar()) {
            return;
        }
        cacheLatestGpsIfAvailable();
        Integer liveStep = readLiveSunshadeStep();
        observeManualShadeOverride(liveStep);
        AutoSunshadeStore store = app != null ? AutoSunshadeStore.of(app) : null;
        SolarTimes.Evaluation solar = (store != null && store.enabled())
                ? SolarTimes.evaluateByElevation(
                        System.currentTimeMillis(), store.lat(), store.lon(), TimeZone.getDefault(),
                        store.amCloseElevDeg(), store.pmOpenElevDeg())
                : null;
        evaluateAndAct(solar, liveStep);
        maybeCheckRainWiperOpen(solar, liveStep);
        maybeNotifyDriveDeparture();
        main.postDelayed(pollTask, POLL_MS);
    }

    /**
     * Broadcasts {@code drive_departed} over the Classic BT event stream once per awake drive
     * session once the vehicle has EITHER moved forward at {@code >= 15 km/h} continuously for
     * {@value #DEPARTURE_SUSTAIN_MS} ms OR accumulated {@value #DEPARTURE_DISTANCE_M} m of forward
     * creep in {@code D} (traffic-proof exit from a covered home garage).
     */
    private void maybeNotifyDriveDeparture() {
        if (!watching || app == null || driveDepartedNotifiedThisSession || !isAwakeInCar()) {
            return;
        }
        Readings r = Telemetry.get().readings();
        String gear = r != null ? r.text(Signal.GEAR) : null;
        Float speedKmh = r != null ? r.number(Signal.SPEED) : null;
        if (speedKmh == null) {
            VehicleState st = Telemetry.get().latest();
            speedKmh = st != null ? st.speedKmh : null;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        if (!"D".equals(gear)) {
            driveMovingSinceElapsedMs = 0L;
            lastDriveDistanceSampleElapsedMs = 0L;
            driveForwardDistanceM = 0f;
            return;
        }

        // Accumulate forward distance even during low-speed bumper-to-bumper traffic in D
        if (speedKmh != null && !Float.isNaN(speedKmh) && speedKmh >= TRAFFIC_CREEP_MIN_SPEED_KMH) {
            if (lastDriveDistanceSampleElapsedMs > 0L) {
                long dtMs = Math.min(Math.max(0L, nowElapsed - lastDriveDistanceSampleElapsedMs), 5_000L);
                driveForwardDistanceM += (speedKmh / 3.6f) * (dtMs / 1000.0f);
            }
            lastDriveDistanceSampleElapsedMs = nowElapsed;
        } else {
            lastDriveDistanceSampleElapsedMs = nowElapsed;
        }

        boolean movingFast = speedKmh != null && !Float.isNaN(speedKmh)
                && speedKmh >= DRIVING_MOVING_SPEED_KMH;
        if (!movingFast) {
            driveMovingSinceElapsedMs = 0L;
        } else if (driveMovingSinceElapsedMs <= 0L) {
            driveMovingSinceElapsedMs = nowElapsed;
        }

        if (shouldNotifyDriveDeparture(gear, speedKmh, driveMovingSinceElapsedMs, nowElapsed,
                DEPARTURE_SUSTAIN_MS, driveForwardDistanceM, DEPARTURE_DISTANCE_M,
                driveDepartedNotifiedThisSession)
                && com.kooo.evcam.alarm.CarBtBridgeServer.hasEventClient()) {
            driveDepartedNotifiedThisSession = true;
            final float distSnapshot = driveForwardDistanceM;
            final long nowSec = System.currentTimeMillis() / 1000L;
            Thread t = new Thread(() -> {
                boolean sent = com.kooo.evcam.alarm.CarBtBridgeServer.broadcastEvent("drive_departed", nowSec);
                if (sent) {
                    BlackBox.note(String.format(Locale.US,
                            "Auto-Sunshade: drive departure (dist=%.0fm), notified phone via BT",
                            distSnapshot));
                } else {
                    main.post(() -> driveDepartedNotifiedThisSession = false);
                }
            }, "AutoSunshadeDepartBt");
            t.setDaemon(true);
            t.start();
        }
    }

    /** Tracks live ECARX sunshade step during the current drive to detect manual driver overrides. */
    private void observeManualShadeOverride(Integer curStep) {
        if (curStep == null || curStep < 1 || curStep > 26) {
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        if (detectManualShadeChange(lastObservedShadeStep, curStep, inFlight, nowElapsed,
                lastAutoShadeActuatedElapsedMs, lastAutoShadeTargetStep)) {
            if (!manualOverrideActive) {
                manualOverrideActive = true;
                BlackBox.note("Auto-Sunshade: manual shade adjustment detected ("
                        + lastObservedShadeStep + " -> " + curStep + "), pausing automation for this drive");
            }
        }
        lastObservedShadeStep = curStep;
    }

    /**
     * Calibrated daytime rain watcher: opens the sunshade offline when Zeekr 7X's optical rainfall
     * sensor ({@code SETTING_FUNC_OMS_DETECTION_RAIN_FALL_STATUS}, {@code 0x20314900}) stays active
     * for {@value #RAIN_SUSTAIN_MS} ms while driving in {@code D}, daytime, shade closed, and cabin
     * below {@value #RAIN_OPEN_MAX_CABIN_C} °C.
     *
     * <p>Safeguards against windshield-washer cleanups: 90 s sustain window, Drive-only ({@code D})
     * gate, automatic timer reset whenever the driver toggles the wiper stalk ({@code AUTO <-> OFF/LOW/HIGH}),
     * and reset after {@value #RAIN_DRY_RESET_POLLS} consecutive dry polls (~9 s).</p>
     */
    private void maybeCheckRainWiperOpen(SolarTimes.Evaluation precomputedSolar, Integer precomputedStep) {
        if (!watching || app == null || rainCheckInFlight || !isAwakeInCar()) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(app);
        if (!store.enabled()) {
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        if (lastRainPollElapsedMs > 0L && (nowElapsed - lastRainPollElapsedMs) < RAIN_POLL_INTERVAL_MS) {
            return;
        }
        lastRainPollElapsedMs = nowElapsed;
        rainCheckInFlight = true;
        final SolarTimes.Evaluation solarSnap = precomputedSolar != null
                ? precomputedSolar
                : SolarTimes.evaluateByElevation(
                        System.currentTimeMillis(), store.lat(), store.lon(), TimeZone.getDefault(),
                        store.amCloseElevDeg(), store.pmOpenElevDeg());
        CarMoves.readRainSensorState(app, reading -> {
            rainCheckInFlight = false;
            if (!watching || app == null || !isAwakeInCar() || reading == null) {
                return;
            }
            if (reading.autoWiperStalkOn != null) {
                if (shouldResetRainTimerOnStalkChange(lastObservedAutoWiperStalk, reading.autoWiperStalkOn)) {
                    rainWiperActiveSinceElapsedMs = 0L;
                    rainConsecutiveDryPolls = 0;
                }
                lastObservedAutoWiperStalk = reading.autoWiperStalkOn;
            }
            if (!RAIN_OPEN_CALIBRATED || inFlight || manualOverrideActive) {
                rainWiperActiveSinceElapsedMs = 0L;
                rainConsecutiveDryPolls = 0;
                return;
            }
            Readings r = Telemetry.get().readings();
            String gear = r != null ? r.text(Signal.GEAR) : null;
            AutoSunshadeStore liveStore = AutoSunshadeStore.of(app);
            final String dayKey = solarSnap.dayKey;
            boolean openedNow = dayKey.equals(liveStore.lastOpenedNightKey());
            Integer curStep = precomputedStep != null ? precomputedStep : readLiveSunshadeStep();
            if (solarSnap.isNight || !"D".equals(gear) || openedNow || curStep == null || curStep > 5) {
                rainWiperActiveSinceElapsedMs = 0L;
                rainConsecutiveDryPolls = 0;
                return;
            }
            long cbElapsed = SystemClock.elapsedRealtime();
            if (!Boolean.TRUE.equals(reading.rainActive)) {
                rainConsecutiveDryPolls++;
                if (rainConsecutiveDryPolls >= RAIN_DRY_RESET_POLLS) {
                    rainWiperActiveSinceElapsedMs = 0L;
                    rainConsecutiveDryPolls = 0;
                }
                return;
            }
            rainConsecutiveDryPolls = 0;
            if (rainWiperActiveSinceElapsedMs <= 0L) {
                rainWiperActiveSinceElapsedMs = cbElapsed;
            }
            Float cabinC = r != null ? r.number(Signal.TEMP_INSIDE) : null;
            Integer freshStep = readLiveSunshadeStep();
            if (freshStep != null) {
                curStep = freshStep;
            }
            if (!shouldTriggerRainOpen(true, cbElapsed, rainWiperActiveSinceElapsedMs, RAIN_SUSTAIN_MS,
                    false, manualOverrideActive, openedNow, curStep, cabinC, RAIN_OPEN_MAX_CABIN_C, gear)) {
                return;
            }
            inFlight = true;
            lastAutoShadeActuatedElapsedMs = cbElapsed;
            lastAutoShadeTargetStep = 26;
            rainWiperActiveSinceElapsedMs = 0L;
            rainConsecutiveDryPolls = 0;
            BlackBox.note("Auto-Sunshade: sustained optical rainfall (>=90s in D), opening sunshade (" + dayKey + ")");
            CarMoves.runRemote(app, "auto_sunshade_rain_open", CarMoves.sunshade(true), (res, detail) -> main.post(() -> {
                inFlight = false;
                lastAutoShadeActuatedElapsedMs = SystemClock.elapsedRealtime();
                String nowClock = SolarTimes.formatTime(System.currentTimeMillis(), TimeZone.getDefault());
                if (res == CarMoves.Result.DONE) {
                    liveStore.markDayClosed(dayKey);
                    liveStore.markNightOpened(dayKey);
                    liveStore.markRainOpenedDay(dayKey);
                    liveStore.setLastStatus("Opened (rain) " + nowClock);
                    cancelParkedSunrise();
                    BlackBox.noteImportant("Auto-Sunshade: opened for sustained rainfall (" + dayKey + ") "
                            + (detail == null ? "" : detail));
                } else {
                    BlackBox.noteImportant("Auto-Sunshade: rain auto-open failed " + res
                            + (detail == null ? "" : " " + detail));
                }
            }));
        });
    }

    private void evaluateAndAct() {
        evaluateAndAct(null, null);
    }

    private void evaluateAndAct(SolarTimes.Evaluation precomputedSolar, Integer precomputedStep) {
        if (!watching || app == null || inFlight || !isAwakeInCar()) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(app);
        if (!store.enabled()) {
            return;
        }
        SolarTimes.Evaluation solar = precomputedSolar != null
                ? precomputedSolar
                : SolarTimes.evaluateByElevation(
                        System.currentTimeMillis(), store.lat(), store.lon(), TimeZone.getDefault(),
                        store.amCloseElevDeg(), store.pmOpenElevDeg());
        if (!solar.isNight) {
            nightHandledThisSession = false;
        }
        Integer liveStep = precomputedStep != null ? precomputedStep : readLiveSunshadeStep();
        Decision decision = evaluate(solar, store.lastOpenedNightKey(), store.lastClosedDayKey());
        if (decision.action == Action.NONE) {
            if (shouldReopenClosedShadeOnNewNightTrip(solar, nightHandledThisSession, manualOverrideActive, liveStep)) {
                decision = new Decision(Action.OPEN, solar.nightKey);
            } else {
                if (solar.isNight && liveStep != null && liveStep >= 22) {
                    nightHandledThisSession = true;
                }
                lastDeferredCoveredZone = "";
                return;
            }
        }
        if (decision.action == Action.CLOSE) {
            CarConfigStore carCfg = CarConfigStore.of(app);
            boolean skipCovered = carCfg.sunshadeSkipCoveredZones();
            String coveredZone = skipCovered ? resolveInsideCoveredZone(carCfg, store, true) : null;
            if (shouldDeferDrivingClose(decision.action, skipCovered, coveredZone)) {
                if (!coveredZone.equals(lastDeferredCoveredZone)) {
                    lastDeferredCoveredZone = coveredZone;
                    store.setLastStatus("Waiting to exit " + coveredZone);
                    BlackBox.note("Auto-Sunshade: still inside covered Trusted Area " + coveredZone + ", will auto-close after leaving zone");
                }
                return;
            }
        }
        lastDeferredCoveredZone = "";

        boolean open = decision.action == Action.OPEN;
        if (isShadeAlreadyInTargetState(decision.action, liveStep)) {
            String nowClock = SolarTimes.formatTime(System.currentTimeMillis(), TimeZone.getDefault());
            retryCount = 0;
            if (open) {
                nightHandledThisSession = true;
                store.markNightOpened(decision.cycleKey);
                store.setLastStatus("Already open " + nowClock);
            } else {
                store.markDayClosed(decision.cycleKey);
                if (decision.cycleKey.equals(store.lastRainOpenedDayKey())) {
                    store.markRainOpenedDay("");
                }
                store.setLastStatus("Already closed " + nowClock);
            }
            BlackBox.note("Auto-Sunshade: already at target position (" + (open ? "fully open" : "fully closed") + "), skipping (" + decision.cycleKey + ")");
            return;
        }

        long elapsed = SystemClock.elapsedRealtime();
        if (decision.cycleKey.equals(retryCycleKey)) {
            if (retryCount >= MAX_RETRIES_PER_CYCLE) {
                return;
            }
            if (elapsed - lastAttemptElapsedMs < RETRY_COOLDOWN_MS) {
                return;
            }
        } else {
            retryCycleKey = decision.cycleKey;
            retryCount = 0;
        }

        inFlight = true;
        lastAttemptElapsedMs = elapsed;
        lastAutoShadeActuatedElapsedMs = elapsed;
        lastAutoShadeTargetStep = open ? 26 : 1;
        final String cycleKey = decision.cycleKey;
        String label = open ? "auto_sunshade_open" : "auto_sunshade_close";
        BlackBox.note("自动遮阳帘：" + (open ? "日落后行车打开遮阳帘" : "日出后关闭遮阳帘")
                + " (" + cycleKey + ")");
        CarMoves.runRemote(app, label, CarMoves.sunshade(open), (res, detail) -> main.post(() -> {
            inFlight = false;
            lastAutoShadeActuatedElapsedMs = SystemClock.elapsedRealtime();
            String nowClock = SolarTimes.formatTime(System.currentTimeMillis(), TimeZone.getDefault());
            if (res == CarMoves.Result.DONE) {
                retryCount = 0;
                if (open) {
                    nightHandledThisSession = true;
                    store.markNightOpened(cycleKey);
                    store.setLastStatus("Opened " + nowClock);
                } else {
                    store.markDayClosed(cycleKey);
                    if (cycleKey.equals(store.lastRainOpenedDayKey())) {
                        store.markRainOpenedDay("");
                    }
                    store.setLastStatus("Closed " + nowClock);
                }
                BlackBox.noteImportant("自动遮阳帘：" + (open ? "已打开" : "已关闭")
                        + " (" + cycleKey + ") " + (detail == null ? "" : detail));
            } else {
                retryCount++;
                store.setLastStatus((open ? "Open" : "Close") + " failed " + nowClock + " (" + res + ")");
                BlackBox.noteImportant("自动遮阳帘：" + (open ? "打开" : "关闭") + "失败 " + res
                        + (detail == null ? "" : " " + detail));
            }
        }));
    }

    /** Forces an immediate GPS refresh from ECARX Telemetry or Android LocationManager. */
    public static boolean refreshGpsNow(Context context) {
        if (context == null) {
            return false;
        }
        return INSTANCE.refreshCoordsInternal(context.getApplicationContext(), true);
    }

    private void cacheLatestGpsIfAvailable() {
        if (app == null) {
            return;
        }
        refreshCoordsInternal(app, false);
    }

    private void persistCoordsThrottled(Context context, AutoSunshadeStore store,
                                        double lat, double lon, long fixWallMs, boolean force) {
        long nowElapsed = SystemClock.elapsedRealtime();
        boolean movedEnough = !SolarTimes.isValidCoordinate(lastGpsPersistLat, lastGpsPersistLon)
                || CarConfigStore.distanceMeters(lastGpsPersistLat, lastGpsPersistLon, lat, lon)
                >= GPS_PERSIST_MIN_DELTA_M;
        boolean intervalElapsed = lastGpsPersistElapsedMs <= 0L
                || (nowElapsed - lastGpsPersistElapsedMs) >= GPS_PERSIST_MIN_INTERVAL_MS;
        if (!force && store.hasCoords() && !intervalElapsed && !movedEnough) {
            return;
        }
        lastGpsPersistElapsedMs = nowElapsed;
        lastGpsPersistLat = lat;
        lastGpsPersistLon = lon;
        store.setCoords(lat, lon);
        CarConfigStore.of(context).recordLastValidGps(lat, lon, fixWallMs);
    }

    private boolean refreshCoordsInternal(Context context, boolean forceAndroidCheck) {
        AutoSunshadeStore store = AutoSunshadeStore.of(context);
        VehicleState st = Telemetry.get().latest();
        if (st != null && st.latitude != null && st.longitude != null
                && SolarTimes.isValidCoordinate(st.latitude, st.longitude)) {
            persistCoordsThrottled(context, store, st.latitude, st.longitude,
                    System.currentTimeMillis(), forceAndroidCheck);
            return true;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        if (!forceAndroidCheck && store.hasCoords()
                && lastAndroidLocElapsedMs > 0L
                && (nowElapsed - lastAndroidLocElapsedMs) < ANDROID_LOC_REFRESH_MS) {
            return false;
        }
        lastAndroidLocElapsedMs = nowElapsed;
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        try {
            LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) {
                return false;
            }
            Location best = null;
            for (String p : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                Location loc = lm.getLastKnownLocation(p);
                if (loc != null && SolarTimes.isValidCoordinate(loc.getLatitude(), loc.getLongitude())) {
                    if (best == null || loc.getTime() > best.getTime()) {
                        best = loc;
                    }
                }
            }
            if (best != null) {
                long fixWallMs = best.getTime() > 0L ? best.getTime() : System.currentTimeMillis();
                persistCoordsThrottled(context, store, best.getLatitude(), best.getLongitude(),
                        fixWallMs, forceAndroidCheck);
                return true;
            }
        } catch (RuntimeException ignored) {
            // Location service unavailable in container
        }
        return false;
    }

    public static String describeCoords(double lat, double lon) {
        return String.format(Locale.US, "%.4f, %.4f", lat, lon);
    }
}
