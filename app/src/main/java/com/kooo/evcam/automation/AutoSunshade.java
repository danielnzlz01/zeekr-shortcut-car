/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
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

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;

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
    /** Max cached-GPS age trusted to defer a driving close inside a covered zone while moving. */
    static final long DRIVING_CACHED_GPS_MAX_AGE_MS = 3 * 60_000L;
    /** Speed threshold (km/h) indicating the car is actively driving away from a garage. */
    static final float DRIVING_MOVING_SPEED_KMH = 15.0f;
    /** Grace period after an automated open/close while the shade motor finishes moving. */
    static final long MANUAL_OVERRIDE_GRACE_MS = 15_000L;
    /** Continuous active rain/wiper duration required before auto-opening the sunshade (ignores washer bursts). */
    static final long RAIN_SUSTAIN_MS = 25_000L;
    /** Poll interval for best-effort ECARX rain/wiper sensor check while driving in daytime. */
    private static final long RAIN_POLL_INTERVAL_MS = 5_000L;
    /** Default hot-cabin ceiling (°C) above which rain/wiper auto-open is skipped. */
    static final int RAIN_OPEN_MAX_CABIN_C = 30;
    private static final int MAX_RETRIES_PER_CYCLE = 2;

    /** System hidden BT profile IDs kept for optional diagnostics / backwards compatibility. */
    private static final int PROFILE_HEADSET_CLIENT = 16;
    private static final int PROFILE_A2DP_SINK = 11;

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
    private long lastParkedCheckElapsedMs;
    private long parkedSunriseTargetWallMs;
    private String retryCycleKey = "";
    private int retryCount;
    private String lastDeferredCoveredZone = "";
    private Integer lastObservedShadeStep;
    private volatile boolean manualOverrideActive;
    private boolean nightHandledThisSession;
    private long lastAutoShadeActuatedElapsedMs;
    private long lastRainPollElapsedMs;
    private long rainWiperActiveSinceElapsedMs;
    private boolean rainCheckInFlight;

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
    }

    /** Pure detector: true when the sunshade moved meaningfully outside our own automation grace window. */
    static boolean detectManualShadeChange(Integer prevStep, Integer curStep, boolean inFlight,
                                           long nowElapsedMs, long lastAutoActuatedElapsedMs) {
        if (prevStep == null || curStep == null || inFlight) {
            return false;
        }
        if (prevStep < 1 || prevStep > 26 || curStep < 1 || curStep > 26) {
            return false;
        }
        if (lastAutoActuatedElapsedMs > 0L
                && (nowElapsedMs - lastAutoActuatedElapsedMs) < MANUAL_OVERRIDE_GRACE_MS) {
            return false;
        }
        return Math.abs(curStep - prevStep) >= 3;
    }

    /** Pure gate for opening the sunshade immediately on sustained daytime rain/wiper activity. */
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
        if (!wiperActive || isNight || manualOverride || alreadyOpenedToday) {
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
            INSTANCE.lastObservedShadeStep = open ? 26 : 1;
            AutoSunshadeStore store = AutoSunshadeStore.of(appCtx);
            long nowMs = System.currentTimeMillis();
            SolarTimes.Evaluation solar = SolarTimes.evaluateByElevation(
                    nowMs, store.lat(), store.lon(), TimeZone.getDefault(),
                    store.amCloseElevDeg(), store.pmOpenElevDeg());
            String nowClock = SolarTimes.formatTime(nowMs, TimeZone.getDefault());
            if (!open && !solar.isNight) {
                store.markDayClosed(solar.dayKey);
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
    static boolean isShadeAlreadyInTargetState(Action action, Integer liveShadeStep) {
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

    /** Pure phone-matching rule (kept for compatibility / diagnostics). */
    public static boolean matchesTargetPhone(String targetMac, Set<String> connectedMacs,
                                             boolean anyProfileConnected) {
        String target = targetMac == null ? "" : targetMac.trim();
        if (!target.isEmpty()) {
            if (connectedMacs == null) {
                return false;
            }
            for (String mac : connectedMacs) {
                if (target.equalsIgnoreCase(mac)) {
                    return true;
                }
            }
            return false;
        }
        if (connectedMacs != null && !connectedMacs.isEmpty()) {
            return true;
        }
        return anyProfileConnected;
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
                rainWiperActiveSinceElapsedMs = 0L;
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
            cacheLatestGpsIfAvailable();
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
        BlackBox.note("自动遮阳帘：停车哨兵日出到达，离线关闭未关闭的遮阳帘 (" + decision.cycleKey + ")");
        CarMoves.runRemote(app, "auto_sunshade_parked_close", CarMoves.sunshade(false), (res, detail) -> main.post(() -> {
            inFlight = false;
            String nowClock = SolarTimes.formatTime(System.currentTimeMillis(), TimeZone.getDefault());
            if (res == CarMoves.Result.DONE) {
                retryCount = 0;
                store.markDayClosed(decision.cycleKey);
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
        observeManualShadeOverride();
        evaluateAndAct();
        maybeCheckRainWiperOpen();
        main.postDelayed(pollTask, POLL_MS);
    }

    /** Tracks live ECARX sunshade step during the current drive to detect manual driver overrides. */
    private void observeManualShadeOverride() {
        Integer curStep = readLiveSunshadeStep();
        if (curStep == null || curStep < 1 || curStep > 26) {
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        if (detectManualShadeChange(lastObservedShadeStep, curStep, inFlight, nowElapsed,
                lastAutoShadeActuatedElapsedMs)) {
            if (!manualOverrideActive) {
                manualOverrideActive = true;
                BlackBox.note("自动遮阳帘：检测到车内手动调节遮阳帘（" + lastObservedShadeStep
                        + " -> " + curStep + "），本行程暂停自动开合");
            }
        }
        lastObservedShadeStep = curStep;
    }

    /**
     * Best-effort daytime rain/wiper watcher: opens the sunshade offline when ECARX front wipers
     * or rain sensor stay continuously active for {@value #RAIN_SUSTAIN_MS} ms (ignoring short
     * windshield-washer wipes) while the shade is closed and cabin isn't hot.
     */
    private void maybeCheckRainWiperOpen() {
        if (!watching || app == null || inFlight || rainCheckInFlight || manualOverrideActive || !isAwakeInCar()) {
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
            rainWiperActiveSinceElapsedMs = 0L;
            return;
        }
        boolean alreadyOpenedToday = solar.dayKey.equals(store.lastOpenedNightKey());
        Integer liveStep = readLiveSunshadeStep();
        if (alreadyOpenedToday || liveStep == null || liveStep > 5) {
            rainWiperActiveSinceElapsedMs = 0L;
            return;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        if (lastRainPollElapsedMs > 0L && (nowElapsed - lastRainPollElapsedMs) < RAIN_POLL_INTERVAL_MS) {
            return;
        }
        lastRainPollElapsedMs = nowElapsed;
        rainCheckInFlight = true;
        final String dayKey = solar.dayKey;
        CarMoves.readRainWiperActive(app, active -> {
            rainCheckInFlight = false;
            if (!watching || app == null || inFlight || manualOverrideActive || !isAwakeInCar()) {
                return;
            }
            long cbElapsed = SystemClock.elapsedRealtime();
            if (!Boolean.TRUE.equals(active)) {
                rainWiperActiveSinceElapsedMs = 0L;
                return;
            }
            if (rainWiperActiveSinceElapsedMs <= 0L) {
                rainWiperActiveSinceElapsedMs = cbElapsed;
            }
            Readings r = Telemetry.get().readings();
            Float cabinC = r != null ? r.number(Signal.TEMP_INSIDE) : null;
            Integer curStep = readLiveSunshadeStep();
            AutoSunshadeStore liveStore = AutoSunshadeStore.of(app);
            boolean openedNow = dayKey.equals(liveStore.lastOpenedNightKey());
            if (!shouldTriggerRainOpen(true, cbElapsed, rainWiperActiveSinceElapsedMs, RAIN_SUSTAIN_MS,
                    false, manualOverrideActive, openedNow, curStep, cabinC, RAIN_OPEN_MAX_CABIN_C)) {
                return;
            }
            inFlight = true;
            lastAutoShadeActuatedElapsedMs = cbElapsed;
            rainWiperActiveSinceElapsedMs = 0L;
            BlackBox.note("自动遮阳帘：持续雨刮/雨量传感器触发（≥25s），行车打开遮阳帘 (" + dayKey + ")");
            CarMoves.runRemote(app, "auto_sunshade_rain_open", CarMoves.sunshade(true), (res, detail) -> main.post(() -> {
                inFlight = false;
                lastAutoShadeActuatedElapsedMs = SystemClock.elapsedRealtime();
                String nowClock = SolarTimes.formatTime(System.currentTimeMillis(), TimeZone.getDefault());
                if (res == CarMoves.Result.DONE) {
                    lastObservedShadeStep = 26;
                    liveStore.markDayClosed(dayKey);
                    liveStore.markNightOpened(dayKey);
                    liveStore.setLastStatus("Opened (rain/wipers) " + nowClock);
                    cancelParkedSunrise();
                    BlackBox.noteImportant("自动遮阳帘：雨天已自动打开 (" + dayKey + ") "
                            + (detail == null ? "" : detail));
                } else {
                    BlackBox.noteImportant("自动遮阳帘：雨天自动打开失败 " + res
                            + (detail == null ? "" : " " + detail));
                }
            }));
        });
    }

    private void evaluateAndAct() {
        if (!watching || app == null || inFlight || !isAwakeInCar()) {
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
        if (!solar.isNight) {
            nightHandledThisSession = false;
        }
        Integer liveStep = readLiveSunshadeStep();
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
                    BlackBox.note("自动遮阳帘：仍在有顶棚信任区域 " + coveredZone + " 内，驶出后再自动关闭");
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
                store.setLastStatus("Already closed " + nowClock);
            }
            BlackBox.note("自动遮阳帘：已在目标位置（" + (open ? "全开" : "全关") + "），跳过动作 (" + decision.cycleKey + ")");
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
                lastObservedShadeStep = open ? 26 : 1;
                if (open) {
                    nightHandledThisSession = true;
                    store.markNightOpened(cycleKey);
                    store.setLastStatus("Opened " + nowClock);
                } else {
                    store.markDayClosed(cycleKey);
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

    private boolean refreshCoordsInternal(Context context, boolean forceAndroidCheck) {
        AutoSunshadeStore store = AutoSunshadeStore.of(context);
        VehicleState st = Telemetry.get().latest();
        if (st != null && st.latitude != null && st.longitude != null
                && SolarTimes.isValidCoordinate(st.latitude, st.longitude)) {
            store.setCoords(st.latitude, st.longitude);
            CarConfigStore.of(context).recordLastValidGps(st.latitude, st.longitude, System.currentTimeMillis());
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
                store.setCoords(best.getLatitude(), best.getLongitude());
                long fixWallMs = best.getTime() > 0L ? best.getTime() : System.currentTimeMillis();
                CarConfigStore.of(context).recordLastValidGps(best.getLatitude(), best.getLongitude(), fixWallMs);
                return true;
            }
        } catch (RuntimeException ignored) {
            // Location service unavailable in container
        }
        return false;
    }

    public static boolean isTargetPhoneConnected(Context context, String targetMac) {
        if (!hasBluetoothConnect(context)) {
            return false;
        }
        BluetoothAdapter adapter = bluetoothAdapter(context);
        if (adapter == null || !adapter.isEnabled()) {
            return false;
        }
        Set<String> connectedMacs = connectedClassicMacs(adapter);
        boolean anyProfile = isAnyPhoneProfileConnected(adapter);
        return matchesTargetPhone(targetMac, connectedMacs, anyProfile);
    }

    public static Set<String> connectedClassicMacs(BluetoothAdapter adapter) {
        if (adapter == null) {
            return Collections.emptySet();
        }
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null || bonded.isEmpty()) {
                return Collections.emptySet();
            }
            Method isConnected = BluetoothDevice.class.getMethod("isConnected");
            Set<String> out = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (BluetoothDevice d : bonded) {
                if (d.getType() != BluetoothDevice.DEVICE_TYPE_LE
                        && Boolean.TRUE.equals(isConnected.invoke(d))) {
                    String addr = d.getAddress();
                    if (addr != null && !addr.isEmpty()) {
                        out.add(addr);
                    }
                }
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isAnyPhoneProfileConnected(BluetoothAdapter adapter) {
        try {
            return adapter.getProfileConnectionState(PROFILE_HEADSET_CLIENT) == BluetoothAdapter.STATE_CONNECTED
                    || adapter.getProfileConnectionState(PROFILE_A2DP_SINK) == BluetoothAdapter.STATE_CONNECTED;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public static BluetoothAdapter bluetoothAdapter(Context context) {
        try {
            BluetoothManager mgr = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
            return mgr == null ? null : mgr.getAdapter();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    public static boolean hasBluetoothConnect(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return true;
        }
        return ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static String describeCoords(double lat, double lon) {
        return String.format(Locale.US, "%.4f, %.4f", lat, lon);
    }
}
