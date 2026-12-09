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
import com.kooo.evcam.screen.Parked;
import com.kooo.evcam.screen.ScreenState;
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
 * Offline in-car Bluetooth Auto Sunshade:
 * <ul>
 *   <li>Opens the sunroof shade <b>once</b> per night when the target phone connects after sunset
 *       — OR immediately if sunset arrives while the phone is already connected (driving).</li>
 *   <li>Subsequent trips during the same night do nothing (0 extra motor cycles when car is set
 *       to keep sunshade state on key-fob lock).</li>
 *   <li>If the phone never connects between sunset and sunrise, the shade never opens.</li>
 *   <li>Closes <b>once</b> after sunrise — while driving across sunrise, on the first daytime
 *       trip, <b>or autonomously while parked if the head unit is awake in Sentry Mode</b>
 *       (skipping synced Covered Trusted Areas) — ONLY if a night trip opened it during the ending
 *       night cycle.</li>
 *   <li>Works 100% offline (zero mobile data; NOAA solar math + cached car GPS), even in
 *       underground parking garages, in Drive (D), or when the phone has no Wi-Fi/data.</li>
 * </ul>
 */
public final class AutoSunshade implements ScreenState.Listener, Telemetry.Listener {

    /** Check connected Bluetooth phones every 3 s while the car screen is lit. */
    private static final long POLL_MS = 3_000L;
    /** Minimum gap between sunshade actuation attempts (avoids motor chatter on retries). */
    private static final long RETRY_COOLDOWN_MS = 30_000L;
    /** Minimum gap between parked-awake telemetry catch-up evaluations. */
    private static final long PARKED_EVAL_THROTTLE_MS = 30_000L;
    /** Minimum gap between Android LocationManager fallback refreshes when Telemetry GPS is unavailable. */
    private static final long ANDROID_LOC_REFRESH_MS = 60_000L;
    private static final int MAX_RETRIES_PER_CYCLE = 2;

    /** System hidden BT profile IDs for car-side phone calls (HFP client) and audio (A2DP sink). */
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

    private AutoSunshade() {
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
            AutoSunshadeStore store = AutoSunshadeStore.of(appCtx);
            long nowMs = System.currentTimeMillis();
            SolarTimes.Evaluation solar = SolarTimes.evaluate(
                    nowMs, store.lat(), store.lon(), TimeZone.getDefault(),
                    store.sunriseOffsetMin(), store.sunsetOffsetMin());
            String nowClock = SolarTimes.formatTime(nowMs, TimeZone.getDefault());
            if (!open && !solar.isNight) {
                store.markDayClosed(solar.dayKey);
                store.setLastStatus("Closed (remote) " + nowClock);
                INSTANCE.cancelParkedSunrise();
            } else if (open && solar.isNight) {
                store.markNightOpened(solar.nightKey);
                store.setLastStatus("Opened (remote) " + nowClock);
            } else if (open) {
                // Daytime remote open (e.g. OpenZeekr Cloudy-Day Open) satisfies any pending
                // overnight sunrise close so local offline catch-up does not close it upon
                // leaving a covered garage on a cloudy day.
                store.markDayClosed(solar.dayKey);
                store.setLastStatus("Opened (cloudy/remote) " + nowClock);
                INSTANCE.cancelParkedSunrise();
            }
        });
    }

    /**
     * Pure decision rule (unit-tested in {@code AutoSunshadeTest}):
     * <ul>
     *   <li>Night + phone connected + not yet opened this night -&gt; {@link Action#OPEN}</li>
     *   <li>Day + phone connected + opened during the ending night + not yet closed today -&gt; {@link Action#CLOSE}</li>
     *   <li>Otherwise -&gt; {@link Action#NONE}</li>
     * </ul>
     */
    public static Decision evaluate(SolarTimes.Evaluation solar, boolean phoneConnected,
                                    String lastOpenedNightKey, String lastClosedDayKey) {
        if (solar == null || !phoneConnected) {
            return new Decision(Action.NONE, "");
        }
        String opened = lastOpenedNightKey == null ? "" : lastOpenedNightKey;
        String closed = lastClosedDayKey == null ? "" : lastClosedDayKey;
        if (solar.isNight) {
            if (!solar.nightKey.equals(opened)) {
                return new Decision(Action.OPEN, solar.nightKey);
            }
            return new Decision(Action.NONE, "");
        }
        if (solar.endingNightKey.equals(opened) && !solar.dayKey.equals(closed)) {
            return new Decision(Action.CLOSE, solar.dayKey);
        }
        return new Decision(Action.NONE, "");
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
     * Pure decision rule for autonomous parked-awake sunrise close while Sentry Mode keeps the
     * head unit awake (unit-tested in {@code AutoSunshadeTest}):
     * <ul>
     *   <li>Never opens while parked (only closes after sunrise).</li>
     *   <li>Requires head unit awake ({@code !androidOff}) and Sentry/dark-recording active.</li>
     *   <li>Requires a night trip to have opened the shade during {@code endingNightKey} and no
     *       close recorded yet for {@code dayKey}.</li>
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
        String opened = lastOpenedNightKey == null ? "" : lastOpenedNightKey;
        String closed = lastClosedDayKey == null ? "" : lastClosedDayKey;
        if (!solar.endingNightKey.equals(opened) || solar.dayKey.equals(closed)) {
            return new Decision(Action.NONE, "");
        }
        if (skipCoveredZones && insideCoveredZoneName != null && !insideCoveredZoneName.trim().isEmpty()) {
            return new Decision(Action.NONE, "");
        }
        return new Decision(Action.CLOSE, solar.dayKey);
    }

    /** Pure phone-matching rule: empty targetMac matches any connected non-LE phone. */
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

    private void reconcile() {
        if (app == null) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(app);
        boolean want = store.enabled() && !UserExit.isExited(app);
        if (want == watching) {
            if (want) {
                if (ScreenState.dark() || Parked.is()) {
                    scheduleParkedSunriseIfNeeded();
                } else {
                    scheduleCheck();
                }
            }
            return;
        }
        watching = want;
        if (want) {
            Telemetry.get().addListener(this);
            BlackBox.note("自动遮阳帘：已开启（本地蓝牙 + 哨兵日出兜底）");
            if (ScreenState.dark() || Parked.is()) {
                scheduleParkedSunriseIfNeeded();
            } else {
                scheduleCheck();
            }
        } else {
            Telemetry.get().removeListener(this);
            main.removeCallbacks(pollTask);
            main.removeCallbacks(transitionTask);
            cancelParkedSunrise();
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
            main.removeCallbacks(pollTask);
            main.removeCallbacks(transitionTask);
            if (watching) {
                scheduleParkedSunriseIfNeeded();
            }
        });
    }

    @Override
    public void onReadingsChanged(Readings readings) {
        if (!watching || app == null) {
            return;
        }
        if (!ScreenState.dark() && !Parked.is()) {
            cacheLatestGpsIfAvailable();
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
        if (!ScreenState.dark() && !Parked.is()) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(app);
        if (!store.enabled()) {
            return;
        }
        String opened = store.lastOpenedNightKey();
        if (opened.isEmpty()) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        SolarTimes.Evaluation solar = SolarTimes.evaluate(
                nowMs, store.lat(), store.lon(), TimeZone.getDefault(),
                store.sunriseOffsetMin(), store.sunsetOffsetMin());
        if (!solar.isNight) {
            if (solar.endingNightKey.equals(opened)
                    && !solar.dayKey.equals(store.lastClosedDayKey())
                    && !solar.dayKey.equals(store.lastParkedSkippedDayKey())
                    && isSentryAwakeForParkedClose()) {
                onParkedSunriseDue();
            }
            return;
        }
        if (!solar.nightKey.equals(opened)) {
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
        if (!ScreenState.dark() && !Parked.is()) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(app);
        if (!store.enabled()) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        SolarTimes.Evaluation solar = SolarTimes.evaluate(
                nowMs, store.lat(), store.lon(), TimeZone.getDefault(),
                store.sunriseOffsetMin(), store.sunsetOffsetMin());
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
        String coveredZone = skipCovered ? resolveInsideCoveredZone(carCfg, store) : null;

        if (sentryAwake && skipCovered && coveredZone != null
                && solar.endingNightKey.equals(store.lastOpenedNightKey())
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
        BlackBox.note("自动遮阳帘：停车哨兵日出到达，离线关闭昨夜打开的遮阳帘 (" + decision.cycleKey + ")");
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
                        && (ScreenState.dark() || Parked.is())) {
                    main.postDelayed(parkedSunriseTask, RETRY_COOLDOWN_MS + 1_000L);
                }
            }
        }));
    }

    private String resolveInsideCoveredZone(CarConfigStore carCfg, AutoSunshadeStore sunStore) {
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
            return CarConfigStore.matchCoveredZone(lastLat, lastLon, zones);
        }
        if (sunStore.hasCoords()) {
            return CarConfigStore.matchCoveredZone(sunStore.lat(), sunStore.lon(), zones);
        }
        return null;
    }

    private void scheduleCheck() {
        main.removeCallbacks(pollTask);
        main.removeCallbacks(transitionTask);
        cancelParkedSunrise();
        if (!watching || ScreenState.dark() || Parked.is()) {
            return;
        }
        pollTick();
        scheduleNextSolarTransition();
    }

    private void onSolarTransition() {
        if (!watching || ScreenState.dark() || Parked.is()) {
            return;
        }
        BlackBox.note("自动遮阳帘：日出/日落时刻到达，立即检查");
        evaluateAndAct();
        scheduleNextSolarTransition();
    }

    private void scheduleNextSolarTransition() {
        main.removeCallbacks(transitionTask);
        if (!watching || app == null || ScreenState.dark() || Parked.is()) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(app);
        long nowMs = System.currentTimeMillis();
        SolarTimes.Evaluation solar = SolarTimes.evaluate(
                nowMs, store.lat(), store.lon(), TimeZone.getDefault(),
                store.sunriseOffsetMin(), store.sunsetOffsetMin());
        long delayMs = solar.nextTransitionMs - nowMs + 1_500L;
        if (delayMs > 0 && delayMs <= 18L * 3600_000L) {
            main.postDelayed(transitionTask, delayMs);
        }
    }

    private void pollTick() {
        main.removeCallbacks(pollTask);
        if (!watching || ScreenState.dark() || Parked.is()) {
            return;
        }
        cacheLatestGpsIfAvailable();
        evaluateAndAct();
        main.postDelayed(pollTask, POLL_MS);
    }

    private void evaluateAndAct() {
        if (!watching || app == null || inFlight || ScreenState.dark() || Parked.is()) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(app);
        if (!store.enabled()) {
            return;
        }
        boolean connected = isTargetPhoneConnected(app, store.phoneMac());
        if (!connected) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        SolarTimes.Evaluation solar = SolarTimes.evaluate(
                nowMs, store.lat(), store.lon(), TimeZone.getDefault(),
                store.sunriseOffsetMin(), store.sunsetOffsetMin());
        Decision decision = evaluate(solar, true, store.lastOpenedNightKey(), store.lastClosedDayKey());
        if (decision.action == Action.NONE) {
            lastDeferredCoveredZone = "";
            return;
        }
        if (decision.action == Action.CLOSE) {
            CarConfigStore carCfg = CarConfigStore.of(app);
            boolean skipCovered = carCfg.sunshadeSkipCoveredZones();
            String coveredZone = skipCovered ? resolveInsideCoveredZone(carCfg, store) : null;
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

        boolean open = decision.action == Action.OPEN;
        inFlight = true;
        lastAttemptElapsedMs = elapsed;
        String label = open ? "auto_sunshade_open" : "auto_sunshade_close";
        BlackBox.note("自动遮阳帘：" + (open ? "日落后手机已连，打开遮阳帘" : "日出后关闭昨夜打开的遮阳帘")
                + " (" + decision.cycleKey + ")");
        CarMoves.runRemote(app, label, CarMoves.sunshade(open), (res, detail) -> main.post(() -> {
            inFlight = false;
            String nowClock = SolarTimes.formatTime(System.currentTimeMillis(), TimeZone.getDefault());
            if (res == CarMoves.Result.DONE) {
                retryCount = 0;
                if (open) {
                    store.markNightOpened(decision.cycleKey);
                    store.setLastStatus("Opened " + nowClock);
                } else {
                    store.markDayClosed(decision.cycleKey);
                    store.setLastStatus("Closed " + nowClock);
                }
                BlackBox.noteImportant("自动遮阳帘：" + (open ? "已打开" : "已关闭")
                        + " (" + decision.cycleKey + ") " + (detail == null ? "" : detail));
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
