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
import com.kooo.evcam.screen.Parked;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.telemetry.Readings;
import com.kooo.evcam.telemetry.Signal;
import com.kooo.evcam.telemetry.Telemetry;
import com.kooo.evcam.telemetry.VehicleState;

/**
 * Smart Ready-to-Drive automation running locally on the car head unit:
 * <ol>
 *   <li><b>Default Drive Mode: Comfort</b> — when the driver gets in and wakes the car (once per
 *       drive, reset on park/dark screen), switches {@link Signal#DRIVE_MODE} to
 *       {@link Signal#DRIVE_MODE_COMFORT} without ever fighting manual changes mid-drive.</li>
 *   <li><b>Persistent Smart Heat / Cool HVAC Handoff</b> — if OpenZeekr pushed an active
 *       {@code climate_handoff} target temperature before entry, applies that exact setpoint to
 *       native ECARX HVAC ({@code HVAC_FUNC_POWER + HVAC_FUNC_AUTO + HVAC_FUNC_TEMP}) once on
 *       entry and clears the handoff, so A/C stays running for the whole drive until manually
 *       turned off in the car.</li>
 * </ol>
 */
public final class ReadyToDrive implements ScreenState.Listener, Telemetry.Listener {

    private static final long RECHECK_DELAY_MS = 2_500L;
    private static final long MIN_RETRY_GAP_MS = 15_000L;

    public static final class Plan {
        public final boolean applyComfort;
        public final Float climateHandoffTempC;

        public Plan(boolean applyComfort, Float climateHandoffTempC) {
            this.applyComfort = applyComfort;
            this.climateHandoffTempC = climateHandoffTempC;
        }
    }

    private static final ReadyToDrive INSTANCE = new ReadyToDrive();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable checkTask = this::evaluateNow;

    private Context app;
    private boolean installed;
    private boolean appliedComfortThisTrip;
    private long lastComfortAttemptElapsedMs;
    private boolean handoffInFlight;
    private int handoffFailCount;

    private ReadyToDrive() {
    }

    public static void install(Context context) {
        Context appCtx = context.getApplicationContext();
        INSTANCE.main.post(() -> {
            INSTANCE.app = appCtx;
            if (!INSTANCE.installed) {
                INSTANCE.installed = true;
                ScreenState.addListener(INSTANCE);
                Telemetry.get().addListener(INSTANCE);
            }
            INSTANCE.scheduleCheck(1_500L);
        });
    }

    public static void configUpdated(Context context) {
        Context appCtx = context.getApplicationContext();
        INSTANCE.main.post(() -> {
            INSTANCE.app = appCtx;
            INSTANCE.handoffFailCount = 0;
            INSTANCE.scheduleCheck(500L);
        });
    }

    /** Pure decision function (unit-tested in {@code ReadyToDriveTest}). */
    public static Plan evaluate(
            boolean awakeInCar,
            boolean defaultComfortEnabled,
            boolean alreadyAppliedComfortThisTrip,
            Integer currentDriveMode,
            boolean hasActiveClimateHandoff,
            float handoffTempC,
            boolean valetActive
    ) {
        if (!awakeInCar) {
            return new Plan(false, null);
        }
        boolean wantComfort = (defaultComfortEnabled || valetActive)
                && !alreadyAppliedComfortThisTrip
                && (currentDriveMode == null || currentDriveMode != Signal.DRIVE_MODE_COMFORT);
        Float climateTemp = (hasActiveClimateHandoff && handoffTempC >= 15.5f && handoffTempC <= 28.5f)
                ? Float.valueOf(handoffTempC)
                : null;
        return new Plan(wantComfort, climateTemp);
    }

    @Override
    public void onScreenOn() {
        main.post(() -> {
            handoffFailCount = 0;
            scheduleCheck(RECHECK_DELAY_MS);
        });
    }

    @Override
    public void onScreenOff() {
        main.post(() -> {
            appliedComfortThisTrip = false;
            handoffInFlight = false;
            handoffFailCount = 0;
            main.removeCallbacks(checkTask);
        });
    }

    @Override
    public void onReadingsChanged(Readings readings) {
        main.post(() -> {
            if (Parked.is()) {
                appliedComfortThisTrip = false;
                return;
            }
            if (!ScreenState.dark() && !appliedComfortThisTrip) {
                scheduleCheck(1_200L);
            }
        });
    }

    private void scheduleCheck(long delayMs) {
        main.removeCallbacks(checkTask);
        main.postDelayed(checkTask, delayMs);
    }

    private void evaluateNow() {
        if (app == null || UserExit.isExited(app)) {
            return;
        }
        boolean awake = !ScreenState.dark() && !Parked.is();
        if (!awake) {
            return;
        }
        CarConfigStore store = CarConfigStore.of(app);
        long nowSec = System.currentTimeMillis() / 1000L;
        Readings r = Telemetry.get().readings();
        Integer curMode = r == null ? null : r.code(Signal.DRIVE_MODE);
        boolean valet = store.valetActive(nowSec);

        Plan plan = evaluate(
                true,
                store.defaultComfortOnConnect(),
                appliedComfortThisTrip,
                curMode,
                store.hasActiveClimateHandoff(nowSec),
                store.handoffTempC(),
                valet
        );

        if (plan.applyComfort) {
            long nowElapsed = SystemClock.elapsedRealtime();
            if (lastComfortAttemptElapsedMs == 0L || (nowElapsed - lastComfortAttemptElapsedMs) >= MIN_RETRY_GAP_MS) {
                lastComfortAttemptElapsedMs = nowElapsed;
                appliedComfortThisTrip = true;
                BlackBox.note("ReadyToDrive: switching Drive Mode to Comfort");
                CarMoves.runRemote(app, "rtd_comfort", CarMoves.driveModeComfort(), (res, detail) -> {
                    if (res != CarMoves.Result.DONE) {
                        BlackBox.note("ReadyToDrive Comfort result=" + res + " (" + detail + ")");
                    }
                });
            }
        }

        if (plan.climateHandoffTempC != null && !handoffInFlight) {
            float tempC = plan.climateHandoffTempC;
            handoffInFlight = true;
            BlackBox.note("ReadyToDrive: applying persistent Smart Climate handoff (" + tempC + "°C)");
            CarMoves.runRemote(app, "rtd_climate_handoff", CarMoves.climateHandoff(tempC), (res, detail) ->
                    main.post(() -> {
                        handoffInFlight = false;
                        BlackBox.note("ReadyToDrive HVAC handoff result=" + res + " (" + detail + ")");
                        if (res == CarMoves.Result.DONE || ++handoffFailCount >= 2) {
                            // Clear once applied (or after 2 failed attempts) so manual AC-off later is never overridden.
                            store.clearClimateHandoff();
                            handoffFailCount = 0;
                        } else {
                            // IHvac can briefly report UNAVAILABLE right after screen wake -> retry once in 3.5 s.
                            scheduleCheck(3_500L);
                        }
                    }));
        }
    }
}
