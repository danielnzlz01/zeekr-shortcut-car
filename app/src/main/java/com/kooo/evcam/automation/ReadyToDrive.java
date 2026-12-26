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
 *       native ECARX HVAC ({@code HVAC_FUNC_POWER + HVAC_FUNC_AUTO=0 + HVAC_FUNC_TEMP +
 *       CIRCULATION_INNER}) once on entry and clears the handoff, so A/C stays running with inner
 *       recirculation until manually turned off in the car.</li>
 * </ol>
 */
public final class ReadyToDrive implements ScreenState.Listener, Telemetry.Listener {

    private static final long RECHECK_DELAY_MS = 2_500L;
    private static final long MIN_RETRY_GAP_MS = 15_000L;

    public static final class Plan {
        public final boolean applyComfort;
        /** Target ECARX {@link Signal} drive mode code to apply once per trip, or {@code null} when none. */
        public final Integer targetDriveMode;
        public final Float climateHandoffTempC;

        public Plan(boolean applyComfort, Float climateHandoffTempC) {
            this(applyComfort ? Integer.valueOf(Signal.DRIVE_MODE_COMFORT) : null, climateHandoffTempC);
        }

        public Plan(Integer targetDriveMode, Float climateHandoffTempC) {
            this.targetDriveMode = targetDriveMode;
            this.applyComfort = targetDriveMode != null && targetDriveMode == Signal.DRIVE_MODE_COMFORT;
            this.climateHandoffTempC = climateHandoffTempC;
        }
    }

    /** Once-per-trip seat & steering-wheel comfort plan (levels 0=skip, 1..3). */
    public static final class ComfortPlan {
        public final int driverVentLevel;
        public final int passengerVentLevel;
        public final int driverHeatLevel;
        public final int passengerHeatLevel;
        public final int rearLeftHeatLevel;
        public final int rearRightHeatLevel;
        public final int steerHeatLevel;

        public ComfortPlan(int driverVentLevel, int passengerVentLevel,
                           int driverHeatLevel, int passengerHeatLevel,
                           int rearLeftHeatLevel, int rearRightHeatLevel,
                           int steerHeatLevel) {
            this.driverVentLevel = driverVentLevel;
            this.passengerVentLevel = passengerVentLevel;
            this.driverHeatLevel = driverHeatLevel;
            this.passengerHeatLevel = passengerHeatLevel;
            this.rearLeftHeatLevel = rearLeftHeatLevel;
            this.rearRightHeatLevel = rearRightHeatLevel;
            this.steerHeatLevel = steerHeatLevel;
        }

        public static ComfortPlan empty() {
            return new ComfortPlan(0, 0, 0, 0, 0, 0, 0);
        }

        public boolean hasAnyAction() {
            return driverVentLevel != 0 || passengerVentLevel != 0
                    || driverHeatLevel > 0 || passengerHeatLevel > 0
                    || rearLeftHeatLevel > 0 || rearRightHeatLevel > 0
                    || steerHeatLevel > 0;
        }
    }

    private static final ReadyToDrive INSTANCE = new ReadyToDrive();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable checkTask = this::evaluateNow;
    private final Runnable massageCheckTask = this::evaluateMassageNow;

    private Context app;
    private boolean installed;
    private boolean checkPending;
    private boolean appliedComfortThisTrip;
    private boolean comfortInFlight;
    private int comfortFailCount;
    private long lastComfortAttemptElapsedMs;
    private boolean appliedSeatComfortThisTrip;
    private boolean appliedMassageThisTrip;
    private long driveStartedElapsedMs;
    private boolean handoffInFlight;
    private int handoffFailCount;
    private Integer pendingBrakeAssistCode;
    private String pendingBrakeAssistLabel = "";
    private boolean brakeAssistInFlight;
    private long lastBrakeAssistAttemptMs;
    private int brakeAssistFailCount;

    private ReadyToDrive() {
    }

    /** Queues a deferred Brake Assistance target to apply automatically on the next stop (`<= 1 km/h` in `D`). */
    public static void queuePendingBrakeAssist(Context context, int code, String label) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext();
        INSTANCE.main.post(() -> {
            if (INSTANCE.app == null) {
                INSTANCE.app = appCtx;
            }
            INSTANCE.pendingBrakeAssistCode = code;
            INSTANCE.pendingBrakeAssistLabel = label == null ? "" : label.trim();
            INSTANCE.brakeAssistFailCount = 0;
            INSTANCE.lastBrakeAssistAttemptMs = 0L;
            BlackBox.note("ReadyToDrive: deferred Brake Assistance -> " + INSTANCE.pendingBrakeAssistLabel
                    + " (waiting for 0 km/h in Drive)");
        });
    }

    /** Clears any pending deferred Brake Assistance target once applied directly. */
    public static void clearPendingBrakeAssist() {
        INSTANCE.main.post(() -> {
            INSTANCE.pendingBrakeAssistCode = null;
            INSTANCE.pendingBrakeAssistLabel = "";
            INSTANCE.brakeAssistFailCount = 0;
        });
    }

    /**
     * Marks the once-per-trip startup default drive mode as satisfied so a manual or Jarvis-applied
     * drive profile (e.g., Sport) is never immediately overwritten back to Default mid-trip.
     */
    public static void markManualDriveProfileApplied() {
        INSTANCE.main.post(() -> {
            INSTANCE.appliedComfortThisTrip = true;
            INSTANCE.comfortInFlight = false;
        });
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
        return evaluateWithMode(
                awakeInCar,
                defaultComfortEnabled ? Signal.DRIVE_MODE_COMFORT : 0,
                alreadyAppliedComfortThisTrip,
                currentDriveMode,
                hasActiveClimateHandoff,
                handoffTempC,
                valetActive
        );
    }

    /** Pure decision function supporting Comfort, Standard, and Sport defaults (Valet always overrides to Comfort). */
    public static Plan evaluateWithMode(
            boolean awakeInCar,
            int preferredDriveModeCode,
            boolean alreadyAppliedModeThisTrip,
            Integer currentDriveMode,
            boolean hasActiveClimateHandoff,
            float handoffTempC,
            boolean valetActive
    ) {
        if (!awakeInCar) {
            return new Plan((Integer) null, null);
        }
        int desired = valetActive ? Signal.DRIVE_MODE_COMFORT : preferredDriveModeCode;
        Integer targetMode = (desired != 0
                && !alreadyAppliedModeThisTrip
                && (currentDriveMode == null || currentDriveMode != desired))
                ? Integer.valueOf(desired)
                : null;
        Float climateTemp = (hasActiveClimateHandoff && handoffTempC >= 15.5f && handoffTempC <= 28.5f)
                ? Float.valueOf(handoffTempC)
                : null;
        return new Plan(targetMode, climateTemp);
    }

    /** Pure decision function for Smart Seat & Cabin Comfort on entry (backwards-compatible defaults). */
    public static ComfortPlan evaluateComfort(
            boolean awakeInCar,
            boolean alreadyAppliedThisTrip,
            Float cabinTempC,
            Float outsideTempC,
            boolean autoSeatVentEnabled,
            int autoSeatVentMinC,
            boolean autoSeatHeatEnabled,
            int autoSeatHeatMaxC,
            boolean autoSteerHeatEnabled,
            boolean passengerOccupied,
            boolean rearLeftOccupied,
            boolean rearRightOccupied
    ) {
        return evaluateComfort(
                awakeInCar,
                alreadyAppliedThisTrip,
                cabinTempC,
                outsideTempC,
                autoSeatVentEnabled,
                autoSeatVentMinC,
                CarConfigStore.DEFAULT_SEAT_VENT_SEATS,
                CarConfigStore.DEFAULT_SEAT_VENT_LEVEL,
                autoSeatHeatEnabled,
                autoSeatHeatMaxC,
                CarConfigStore.DEFAULT_SEAT_HEAT_SEATS,
                CarConfigStore.DEFAULT_SEAT_HEAT_LEVEL,
                autoSteerHeatEnabled,
                CarConfigStore.DEFAULT_STEER_HEAT_LEVEL,
                passengerOccupied,
                rearLeftOccupied,
                rearRightOccupied
        );
    }

    /** Full granular decision function for Smart Seat & Cabin Comfort (unit-tested in {@code ReadyToDriveTest}). */
    public static ComfortPlan evaluateComfort(
            boolean awakeInCar,
            boolean alreadyAppliedThisTrip,
            Float cabinTempC,
            Float outsideTempC,
            boolean autoSeatVentEnabled,
            int autoSeatVentMinC,
            int ventSeatsMask,
            int ventLevelPref,
            boolean autoSeatHeatEnabled,
            int autoSeatHeatMaxC,
            int heatSeatsMask,
            int heatLevelPref,
            boolean autoSteerHeatEnabled,
            int steerLevelPref,
            boolean passengerOccupied,
            boolean rearLeftOccupied,
            boolean rearRightOccupied
    ) {
        if (!awakeInCar || alreadyAppliedThisTrip) {
            return ComfortPlan.empty();
        }
        Float temp = isValidTemp(cabinTempC) ? cabinTempC : (isValidTemp(outsideTempC) ? outsideTempC : null);
        if (temp == null) {
            return ComfortPlan.empty();
        }
        if (autoSeatVentEnabled && temp >= autoSeatVentMinC) {
            int lvl = ventLevelPref > 0
                    ? Math.max(1, Math.min(3, ventLevelPref))
                    : CarMoves.SEAT_VENT_AUTO;
            int dVent = (ventSeatsMask & CarConfigStore.SEAT_DRIVER) != 0 ? lvl : 0;
            int pVent = ((ventSeatsMask & CarConfigStore.SEAT_PASSENGER) != 0 && passengerOccupied) ? lvl : 0;
            return new ComfortPlan(dVent, pVent, 0, 0, 0, 0, 0);
        }
        if ((autoSeatHeatEnabled || autoSteerHeatEnabled) && temp <= autoSeatHeatMaxC) {
            int autoColdLvl = temp <= (autoSeatHeatMaxC - 4f) ? 3 : 2;
            int hLvl = heatLevelPref > 0
                    ? Math.max(1, Math.min(3, heatLevelPref))
                    : CarMoves.SEAT_HEAT_AUTO;
            int sLvl = steerLevelPref > 0 ? Math.max(1, Math.min(3, steerLevelPref)) : autoColdLvl;
            int dHeat = (autoSeatHeatEnabled && (heatSeatsMask & CarConfigStore.SEAT_DRIVER) != 0) ? hLvl : 0;
            int pHeat = (autoSeatHeatEnabled && (heatSeatsMask & CarConfigStore.SEAT_PASSENGER) != 0 && passengerOccupied) ? hLvl : 0;
            int rlHeat = (autoSeatHeatEnabled && (heatSeatsMask & CarConfigStore.SEAT_REAR) != 0 && rearLeftOccupied) ? hLvl : 0;
            int rrHeat = (autoSeatHeatEnabled && (heatSeatsMask & CarConfigStore.SEAT_REAR) != 0 && rearRightOccupied) ? hLvl : 0;
            int sHeat = autoSteerHeatEnabled ? sLvl : 0;
            return new ComfortPlan(0, 0, dHeat, pHeat, rlHeat, rrHeat, sHeat);
        }
        return ComfortPlan.empty();
    }

    /** Pure decision function for the optional Seat Massage timer. */
    public static boolean evaluateMassageDue(
            boolean awakeInCar,
            boolean enabled,
            boolean alreadyAppliedThisTrip,
            int delayMin,
            long driveStartedElapsedMs,
            long nowElapsedMs
    ) {
        if (!awakeInCar || !enabled || alreadyAppliedThisTrip) {
            return false;
        }
        if (delayMin <= 0) {
            return true;
        }
        if (driveStartedElapsedMs <= 0L) {
            return false;
        }
        long elapsedMs = nowElapsedMs - driveStartedElapsedMs;
        return elapsedMs >= delayMin * 60_000L;
    }

    private static boolean isValidTemp(Float c) {
        return c != null && !Float.isNaN(c) && !Float.isInfinite(c) && c > -30f && c < 70f;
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
            resetTripFlags();
            handoffInFlight = false;
            handoffFailCount = 0;
            checkPending = false;
            main.removeCallbacks(checkTask);
            main.removeCallbacks(massageCheckTask);
        });
    }

    @Override
    public void onReadingsChanged(Readings readings) {
        main.post(() -> {
            if (Parked.is()) {
                resetTripFlags();
                main.removeCallbacks(massageCheckTask);
                return;
            }
            if (!ScreenState.dark() && app != null) {
                updateDriveStartAnchor(readings);
                tryApplyPendingBrakeAssist(readings);
                CarConfigStore store = CarConfigStore.of(app);
                boolean needDriveMode = store.defaultDriveModeCode() != 0 && !appliedComfortThisTrip && !comfortInFlight;
                boolean needSeat = (store.autoSeatVentEnabled() || store.autoSeatHeatEnabled()
                        || store.autoSteerHeatEnabled()) && !appliedSeatComfortThisTrip;
                boolean needHandoff = !handoffInFlight
                        && store.hasActiveClimateHandoff(System.currentTimeMillis() / 1000L);
                if (needDriveMode || needSeat || needHandoff) {
                    scheduleCheckIfIdle(1_200L);
                }
            }
        });
    }

    private void tryApplyPendingBrakeAssist(Readings readings) {
        Integer code = pendingBrakeAssistCode;
        if (code == null || brakeAssistInFlight || app == null || readings == null) {
            return;
        }
        String gear = readings.text(Signal.GEAR);
        Float spd = readings.number(Signal.SPEED);
        // Zeekr 7X unlocks Brake Assistance (0x20317100) when in Drive/Reverse/Neutral at standstill (<= 1 km/h).
        boolean inDriveReady = "D".equals(gear) || "R".equals(gear) || "N".equals(gear);
        boolean stopped = spd != null && spd <= 1.0f;
        if (!inDriveReady || !stopped) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (lastBrakeAssistAttemptMs > 0L && (now - lastBrakeAssistAttemptMs) < 4_000L) {
            return;
        }
        lastBrakeAssistAttemptMs = now;
        brakeAssistInFlight = true;
        final int targetCode = code;
        final String label = pendingBrakeAssistLabel.isEmpty() ? String.valueOf(targetCode) : pendingBrakeAssistLabel;
        CarMoves.runRemote(app, "rtd_deferred_brake", CarMoves.brakeAssist(targetCode), (res, detail) ->
                main.post(() -> {
                    brakeAssistInFlight = false;
                    if (res == CarMoves.Result.DONE) {
                        pendingBrakeAssistCode = null;
                        pendingBrakeAssistLabel = "";
                        brakeAssistFailCount = 0;
                        BlackBox.note("ReadyToDrive: applied deferred Brake Assistance -> " + label);
                        if (app != null) {
                            android.widget.Toast.makeText(app, "Brake Assistance -> " + label,
                                    android.widget.Toast.LENGTH_SHORT).show();
                        }
                    } else if (++brakeAssistFailCount >= 4) {
                        BlackBox.note("ReadyToDrive: deferred Brake Assistance gave up (" + res + ": " + detail + ")");
                        pendingBrakeAssistCode = null;
                        pendingBrakeAssistLabel = "";
                    }
                }));
    }

    private void resetTripFlags() {
        appliedComfortThisTrip = false;
        comfortInFlight = false;
        comfortFailCount = 0;
        appliedSeatComfortThisTrip = false;
        appliedMassageThisTrip = false;
        driveStartedElapsedMs = 0L;
        pendingBrakeAssistCode = null;
        pendingBrakeAssistLabel = "";
        brakeAssistInFlight = false;
        brakeAssistFailCount = 0;
    }

    private void updateDriveStartAnchor(Readings readings) {
        if (driveStartedElapsedMs > 0L || readings == null) {
            return;
        }
        String gear = readings.text(Signal.GEAR);
        Float spd = readings.number(Signal.SPEED);
        boolean movingOrInDrive = "D".equals(gear) || "R".equals(gear) || (spd != null && spd >= 3f);
        if (movingOrInDrive) {
            driveStartedElapsedMs = SystemClock.elapsedRealtime();
            scheduleMassageCheckIfNeeded();
        }
    }

    private void scheduleCheck(long delayMs) {
        main.removeCallbacks(checkTask);
        checkPending = true;
        main.postDelayed(checkTask, delayMs);
    }

    private void scheduleCheckIfIdle(long delayMs) {
        if (checkPending) {
            return;
        }
        checkPending = true;
        main.postDelayed(checkTask, delayMs);
    }

    private void scheduleMassageCheckIfNeeded() {
        main.removeCallbacks(massageCheckTask);
        if (app == null || appliedMassageThisTrip || UserExit.isExited(app)) {
            return;
        }
        if (ScreenState.dark() || Parked.is()) {
            return;
        }
        CarConfigStore store = CarConfigStore.of(app);
        if (!store.autoDriverMassageEnabled()) {
            return;
        }
        int delayMin = store.autoMassageDelayMin();
        if (delayMin <= 0) {
            main.postDelayed(massageCheckTask, 2_000L);
            return;
        }
        if (driveStartedElapsedMs <= 0L) {
            return;
        }
        long dueAt = driveStartedElapsedMs + delayMin * 60_000L;
        long remaining = Math.max(1_000L, dueAt - SystemClock.elapsedRealtime());
        main.postDelayed(massageCheckTask, remaining);
    }

    private void evaluateMassageNow() {
        if (app == null || UserExit.isExited(app)) {
            return;
        }
        boolean awake = !ScreenState.dark() && !Parked.is();
        CarConfigStore store = CarConfigStore.of(app);
        if (!evaluateMassageDue(
                awake,
                store.autoDriverMassageEnabled(),
                appliedMassageThisTrip,
                store.autoMassageDelayMin(),
                driveStartedElapsedMs,
                SystemClock.elapsedRealtime())) {
            scheduleMassageCheckIfNeeded();
            return;
        }
        appliedMassageThisTrip = true;
        Readings r = Telemetry.get().readings();
        boolean passOcc = r != null && Boolean.TRUE.equals(r.bool(Signal.SEAT_PASSENGER));
        int mask = store.autoMassageSeats();
        boolean wantDriver = (mask & CarConfigStore.SEAT_DRIVER) != 0;
        boolean wantPassenger = (mask & CarConfigStore.SEAT_PASSENGER) != 0 && passOcc;
        int lvl = store.autoMassageLevel();
        if (!wantDriver && !wantPassenger) {
            BlackBox.note("ReadyToDrive: massage skipped (target seat empty)");
            return;
        }
        BlackBox.note("ReadyToDrive: starting seat massage (driver=" + wantDriver
                + " pass=" + wantPassenger + " L" + lvl + " delay=" + store.autoMassageDelayMin() + "m)");
        CarMoves.runRemote(app, "rtd_seat_massage", CarMoves.seatsMassageOn(wantDriver, wantPassenger, lvl), (res, detail) -> {
            if (res != CarMoves.Result.DONE) {
                BlackBox.note("ReadyToDrive seat massage result=" + res + " (" + detail + ")");
            }
        });
    }

    private void evaluateNow() {
        checkPending = false;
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
        updateDriveStartAnchor(r);
        Integer curMode = r == null ? null : r.code(Signal.DRIVE_MODE);
        boolean valet = store.valetActive(nowSec);
        int preferredModeCode = store.defaultDriveModeCode();
        if (preferredModeCode != 0 && !valet) {
            int profileAccelCode = CarConfigStore.driveModeWireToSignalCode(store.driveProfile("default").accel);
            if (profileAccelCode != 0) {
                preferredModeCode = profileAccelCode;
            }
        }

        int desiredStartupMode = valet ? Signal.DRIVE_MODE_COMFORT : preferredModeCode;
        if (!appliedComfortThisTrip && desiredStartupMode != 0 && curMode != null && curMode == desiredStartupMode) {
            appliedComfortThisTrip = true;
        }

        Plan plan = evaluateWithMode(
                true,
                preferredModeCode,
                appliedComfortThisTrip,
                curMode,
                store.hasActiveClimateHandoff(nowSec),
                store.handoffTempC(),
                valet
        );

        if (plan.targetDriveMode != null && !comfortInFlight) {
            long nowElapsed = SystemClock.elapsedRealtime();
            if (lastComfortAttemptElapsedMs == 0L || (nowElapsed - lastComfortAttemptElapsedMs) >= MIN_RETRY_GAP_MS) {
                lastComfortAttemptElapsedMs = nowElapsed;
                comfortInFlight = true;
                final int targetCode = plan.targetDriveMode;
                final boolean useDefaultProfile = !valet;
                final String modeLabel = useDefaultProfile
                        ? ("Default profile (" + store.driveProfile("default").summary() + ")")
                        : driveModeLabel(targetCode);
                BlackBox.note("ReadyToDrive: applying " + modeLabel);
                CarMoves.runRemote(
                        app,
                        "rtd_drive_mode",
                        useDefaultProfile ? CarMoves.applyDriveProfile("default") : CarMoves.driveMode(targetCode),
                        (res, detail) ->
                        main.post(() -> {
                            comfortInFlight = false;
                            if (res == CarMoves.Result.DONE || ++comfortFailCount >= 2) {
                                appliedComfortThisTrip = true;
                            }
                            if (res != CarMoves.Result.DONE) {
                                BlackBox.note("ReadyToDrive " + modeLabel + " result=" + res + " (" + detail + ")");
                                if (!appliedComfortThisTrip) {
                                    scheduleCheck(MIN_RETRY_GAP_MS);
                                }
                            }
                        }));
            }
        }

        if (plan.climateHandoffTempC != null && !handoffInFlight) {
            float tempC = plan.climateHandoffTempC;
            Float cabinC = r == null ? null : r.number(Signal.TEMP_INSIDE);
            handoffInFlight = true;
            BlackBox.note("ReadyToDrive: applying persistent Smart Climate handoff (" + tempC
                    + "°C, cabin=" + (cabinC == null ? "?" : String.format(java.util.Locale.US, "%.1f°C", cabinC)) + ")");
            CarMoves.runRemote(app, "rtd_climate_handoff", CarMoves.climateHandoff(tempC, cabinC), (res, detail) ->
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

        // Smart Seat & Cabin Comfort (once per trip, only when corresponding toggle is ON)
        boolean anySeatRuleEnabled = store.autoSeatVentEnabled()
                || store.autoSeatHeatEnabled()
                || store.autoSteerHeatEnabled();
        if (anySeatRuleEnabled && !appliedSeatComfortThisTrip && r != null) {
            Float cabinC = r.number(Signal.TEMP_INSIDE);
            Float outC = r.number(Signal.TEMP_OUTSIDE);
            boolean passOcc = Boolean.TRUE.equals(r.bool(Signal.SEAT_PASSENGER));
            boolean rlOcc = Boolean.TRUE.equals(r.bool(Signal.SEAT_REAR_LEFT));
            boolean rrOcc = Boolean.TRUE.equals(r.bool(Signal.SEAT_REAR_RIGHT));
            ComfortPlan comfort = evaluateComfort(
                    true,
                    false,
                    cabinC,
                    outC,
                    store.autoSeatVentEnabled(),
                    store.autoSeatVentMinC(),
                    store.autoSeatVentSeats(),
                    store.autoSeatVentLevel(),
                    store.autoSeatHeatEnabled(),
                    store.autoSeatHeatMaxC(),
                    store.autoSeatHeatSeats(),
                    store.autoSeatHeatLevel(),
                    store.autoSteerHeatEnabled(),
                    store.autoSteerHeatLevel(),
                    passOcc,
                    rlOcc,
                    rrOcc
            );
            if (isValidTemp(cabinC) || isValidTemp(outC)) {
                appliedSeatComfortThisTrip = true;
                if (comfort.hasAnyAction()) {
                    BlackBox.note("ReadyToDrive: applying Smart Seat Comfort vent="
                            + comfort.driverVentLevel + "/" + comfort.passengerVentLevel
                            + " heat=" + comfort.driverHeatLevel + "/" + comfort.passengerHeatLevel
                            + "/" + comfort.rearLeftHeatLevel + "/" + comfort.rearRightHeatLevel
                            + " steer=" + comfort.steerHeatLevel);
                    CarMoves.runRemote(app, "rtd_smart_comfort",
                            CarMoves.smartComfortSeats(
                                    comfort.driverVentLevel,
                                    comfort.passengerVentLevel,
                                    comfort.driverHeatLevel,
                                    comfort.passengerHeatLevel,
                                    comfort.rearLeftHeatLevel,
                                    comfort.rearRightHeatLevel,
                                    comfort.steerHeatLevel
                            ),
                            (res, detail) -> {
                                if (res != CarMoves.Result.DONE) {
                                    BlackBox.note("ReadyToDrive seat comfort result=" + res + " (" + detail + ")");
                                }
                            });
                }
            }
        }

        // Optional Seat Massage Timer
        if (store.autoDriverMassageEnabled() && !appliedMassageThisTrip) {
            scheduleMassageCheckIfNeeded();
        }
    }

    private static String driveModeLabel(int modeCode) {
        if (modeCode == Signal.DRIVE_MODE_COMFORT) return "Comfort";
        if (modeCode == Signal.DRIVE_MODE_STANDARD) return "Standard";
        if (modeCode == Signal.DRIVE_MODE_SPORT) return "Sport";
        return "0x" + Integer.toHexString(modeCode);
    }
}
