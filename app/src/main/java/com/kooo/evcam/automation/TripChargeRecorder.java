/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.kooo.evcam.UserExit;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.screen.Parked;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.telemetry.Readings;
import com.kooo.evcam.telemetry.Signal;
import com.kooo.evcam.telemetry.Telemetry;
import com.kooo.evcam.telemetry.VehicleState;

import java.util.ArrayList;
import java.util.List;

/**
 * Offline head-unit Trip & Charging Session Recorder.
 * <p>
 * Observes native ECARX {@link Telemetry} signals locally with zero cellular dependency,
 * persists up to 100 trips and 100 charging sessions in a dedicated ring buffer, and serves
 * incremental snapshots via {@code cmd: "sync_logs"} over Classic BT RFCOMM or {@code ntfy}.
 */
public final class TripChargeRecorder implements Telemetry.Listener, ScreenState.Listener {

    private static final String PREFS = "car_trip_charge_logs_prefs";
    private static final String KEY_TRIPS_JSON = "trips_json";
    private static final String KEY_CHARGES_JSON = "charges_json";
    private static final String KEY_NEXT_TRIP_ID = "next_trip_id";
    private static final String KEY_NEXT_CHARGE_ID = "next_charge_id";
    private static final String KEY_ZONE_MIGRATED_V1 = "trips_zone_migrated_v1";

    static final int MAX_RECORDS = 100;
    static final long TRIP_PARK_SETTLE_SEC = 20L;
    static final long MIN_TRIP_DURATION_SEC = 60L;
    static final float MIN_TRIP_DIST_KM = 0.3f;
    static final int MIN_CHARGE_SOC_GAIN = 2;
    static final long TRIP_START_ZONE_WINDOW_SEC = 90L;
    static final float TRIP_START_ZONE_MAX_DIST_KM = 0.5f;

    /** Single telemetry observation fed into the pure {@link Engine}. */
    public static final class Sample {
        public final long nowSec;
        public final String gear;
        public final Float speedKmh;
        public final Float odoKm;
        public final Float socPct;
        public final Float rangeKm;
        public final Integer powerFlow;
        public final Float outTempC;
        public final Float battTempC;
        public final Boolean chargePortOpen;
        /** {@code null} when no live GPS fix is available; {@code ""} when live GPS is outside all Trusted Areas. */
        public final String zoneName;

        public Sample(long nowSec, String gear, Float speedKmh, Float odoKm,
                      Float socPct, Float rangeKm, Integer powerFlow,
                      Float outTempC, Float battTempC, Boolean chargePortOpen,
                      String zoneName) {
            this.nowSec = nowSec;
            this.gear = gear;
            this.speedKmh = speedKmh;
            this.odoKm = odoKm;
            this.socPct = socPct;
            this.rangeKm = rangeKm;
            this.powerFlow = powerFlow;
            this.outTempC = outTempC;
            this.battTempC = battTempC;
            this.chargePortOpen = chargePortOpen;
            this.zoneName = zoneName == null ? null : zoneName.trim();
        }
    }

    public static final class TripRecord {
        public final long id;
        public final long startSec;
        public final long endSec;
        public final float distKm;
        public final int startSoc;
        public final int endSoc;
        public final int startRangeKm;
        public final int endRangeKm;
        public final float avgSpeedKmh;
        public final int maxSpeedKmh;
        public final int regenPct;
        public final Float avgOutC;
        public final String startZone;
        public final String endZone;

        public TripRecord(long id, long startSec, long endSec, float distKm,
                          int startSoc, int endSoc, int startRangeKm, int endRangeKm,
                          float avgSpeedKmh, int maxSpeedKmh, int regenPct,
                          Float avgOutC, String startZone, String endZone) {
            this.id = id;
            this.startSec = startSec;
            this.endSec = endSec;
            this.distKm = distKm;
            this.startSoc = startSoc;
            this.endSoc = endSoc;
            this.startRangeKm = startRangeKm;
            this.endRangeKm = endRangeKm;
            this.avgSpeedKmh = avgSpeedKmh;
            this.maxSpeedKmh = maxSpeedKmh;
            this.regenPct = regenPct;
            this.avgOutC = avgOutC;
            this.startZone = startZone == null ? "" : startZone;
            this.endZone = endZone == null ? "" : endZone;
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("startSec", startSec);
            o.addProperty("endSec", endSec);
            o.addProperty("distKm", Math.round(distKm * 10f) / 10f);
            o.addProperty("startSoc", startSoc);
            o.addProperty("endSoc", endSoc);
            o.addProperty("startRangeKm", startRangeKm);
            o.addProperty("endRangeKm", endRangeKm);
            o.addProperty("avgSpeedKmh", Math.round(avgSpeedKmh * 10f) / 10f);
            o.addProperty("maxSpeedKmh", maxSpeedKmh);
            o.addProperty("regenPct", regenPct);
            if (avgOutC != null && !Float.isNaN(avgOutC)) {
                o.addProperty("avgOutC", Math.round(avgOutC * 10f) / 10f);
            }
            if (!startZone.isEmpty()) o.addProperty("startZone", startZone);
            if (!endZone.isEmpty()) o.addProperty("endZone", endZone);
            return o;
        }

        public static TripRecord fromJson(JsonObject o) {
            if (o == null || !o.has("id")) return null;
            try {
                Float outC = o.has("avgOutC") && o.get("avgOutC").isJsonPrimitive()
                        ? o.get("avgOutC").getAsFloat() : null;
                return new TripRecord(
                        o.get("id").getAsLong(),
                        optLong(o, "startSec", 0L),
                        optLong(o, "endSec", 0L),
                        optFloat(o, "distKm", 0f),
                        optInt(o, "startSoc", -1),
                        optInt(o, "endSoc", -1),
                        optInt(o, "startRangeKm", -1),
                        optInt(o, "endRangeKm", -1),
                        optFloat(o, "avgSpeedKmh", 0f),
                        optInt(o, "maxSpeedKmh", 0),
                        optInt(o, "regenPct", 0),
                        outC,
                        optStr(o, "startZone"),
                        optStr(o, "endZone")
                );
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    public static final class ChargeRecord {
        public final long id;
        public final long startSec;
        public final long endSec;
        public final int startSoc;
        public final int endSoc;
        public final int startRangeKm;
        public final int endRangeKm;
        public final Float startBattC;
        public final Float peakBattC;
        public final String zoneName;

        public ChargeRecord(long id, long startSec, long endSec,
                            int startSoc, int endSoc,
                            int startRangeKm, int endRangeKm,
                            Float startBattC, Float peakBattC, String zoneName) {
            this.id = id;
            this.startSec = startSec;
            this.endSec = endSec;
            this.startSoc = startSoc;
            this.endSoc = endSoc;
            this.startRangeKm = startRangeKm;
            this.endRangeKm = endRangeKm;
            this.startBattC = startBattC;
            this.peakBattC = peakBattC;
            this.zoneName = zoneName == null ? "" : zoneName;
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("startSec", startSec);
            o.addProperty("endSec", endSec);
            o.addProperty("startSoc", startSoc);
            o.addProperty("endSoc", endSoc);
            o.addProperty("startRangeKm", startRangeKm);
            o.addProperty("endRangeKm", endRangeKm);
            if (startBattC != null && !Float.isNaN(startBattC)) {
                o.addProperty("startBattC", Math.round(startBattC * 10f) / 10f);
            }
            if (peakBattC != null && !Float.isNaN(peakBattC)) {
                o.addProperty("peakBattC", Math.round(peakBattC * 10f) / 10f);
            }
            if (!zoneName.isEmpty()) o.addProperty("zoneName", zoneName);
            return o;
        }

        public static ChargeRecord fromJson(JsonObject o) {
            if (o == null || !o.has("id")) return null;
            try {
                Float sBatt = o.has("startBattC") && o.get("startBattC").isJsonPrimitive()
                        ? o.get("startBattC").getAsFloat() : null;
                Float pBatt = o.has("peakBattC") && o.get("peakBattC").isJsonPrimitive()
                        ? o.get("peakBattC").getAsFloat() : null;
                return new ChargeRecord(
                        o.get("id").getAsLong(),
                        optLong(o, "startSec", 0L),
                        optLong(o, "endSec", 0L),
                        optInt(o, "startSoc", -1),
                        optInt(o, "endSoc", -1),
                        optInt(o, "startRangeKm", -1),
                        optInt(o, "endRangeKm", -1),
                        sBatt,
                        pBatt,
                        optStr(o, "zoneName")
                );
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    public static final class StepOutcome {
        public final TripRecord completedTrip;
        public final ChargeRecord completedCharge;

        public StepOutcome(TripRecord completedTrip, ChargeRecord completedCharge) {
            this.completedTrip = completedTrip;
            this.completedCharge = completedCharge;
        }
    }

    /** Pure, deterministic state machine for Trip & Charging detection (unit-tested in {@code TripChargeRecorderTest}). */
    public static final class Engine {
        private long nextTripId;
        private long nextChargeId;

        // Active trip state
        private boolean inTrip;
        private long tripStartSec;
        private long tripLastMoveSec;
        private long tripParkedSinceSec;
        private Float tripStartOdo;
        private Float tripLastOdo;
        private Integer tripStartSoc;
        private Integer tripLastSoc;
        private Integer tripStartRange;
        private Integer tripLastRange;
        private float tripMaxSpeed;
        private int tripDriveTicks;
        private int tripRegenTicks;
        private float tripOutTempSum;
        private int tripOutTempCount;
        private String tripStartZone = "";
        private boolean tripStartZoneLocked;
        private String tripLastZone = "";

        // Active charge session state
        private boolean inCharge;
        private long chargeStartSec;
        private long chargeLastUpdateSec;
        private Integer chargeStartSoc;
        private Integer chargePeakSoc;
        private Integer chargeStartRange;
        private Integer chargePeakRange;
        private Float chargeStartBattC;
        private Float chargePeakBattC;
        private String chargeZone = "";

        // Stationary SoC baseline to detect charging even if CHARGE_PORT sensor wasn't seen opening
        private Integer parkedBaseSoc;
        private Integer parkedBaseRange;
        private Float parkedBaseBattC;
        private long parkedBaseSec;
        private String parkedBaseZone = "";

        public Engine(long nextTripId, long nextChargeId) {
            this.nextTripId = Math.max(1L, nextTripId);
            this.nextChargeId = Math.max(1L, nextChargeId);
        }

        public long nextTripId() {
            return nextTripId;
        }

        public long nextChargeId() {
            return nextChargeId;
        }

        public boolean isInTrip() {
            return inTrip;
        }

        public boolean isInCharge() {
            return inCharge;
        }

        public StepOutcome step(Sample s) {
            if (s == null || s.nowSec <= 0L) {
                return new StepOutcome(null, null);
            }
            TripRecord doneTrip = null;
            ChargeRecord doneCharge = null;

            boolean isDrivingGear = "D".equals(s.gear) || "R".equals(s.gear);
            boolean isParkGear = "P".equals(s.gear);
            boolean isMoving = s.speedKmh != null && s.speedKmh >= 3.0f;
            boolean drivingSignal = isDrivingGear || isMoving;
            Integer socInt = s.socPct != null ? Math.round(s.socPct) : null;
            Integer rangeInt = s.rangeKm != null ? Math.round(s.rangeKm) : null;
            String nonNullZone = s.zoneName == null ? "" : s.zoneName;

            // --- Charge session tracking ---
            if (inCharge) {
                if (drivingSignal || Boolean.FALSE.equals(s.chargePortOpen)) {
                    doneCharge = finalizeCharge(s.nowSec);
                } else {
                    chargeLastUpdateSec = s.nowSec;
                    if (socInt != null && (chargePeakSoc == null || socInt > chargePeakSoc)) {
                        chargePeakSoc = socInt;
                    }
                    if (rangeInt != null && (chargePeakRange == null || rangeInt > chargePeakRange)) {
                        chargePeakRange = rangeInt;
                    }
                    if (s.battTempC != null && (chargePeakBattC == null || s.battTempC > chargePeakBattC)) {
                        chargePeakBattC = s.battTempC;
                    }
                    if (!nonNullZone.isEmpty() && chargeZone.isEmpty()) {
                        chargeZone = nonNullZone;
                    }
                }
            } else if (!drivingSignal && (isParkGear || s.gear == null)) {
                if (Boolean.TRUE.equals(s.chargePortOpen)) {
                    startCharge(s.nowSec, socInt, rangeInt, s.battTempC, nonNullZone);
                } else if (socInt != null) {
                    if (parkedBaseSoc == null || socInt < parkedBaseSoc) {
                        parkedBaseSoc = socInt;
                        parkedBaseRange = rangeInt;
                        parkedBaseBattC = s.battTempC;
                        parkedBaseSec = s.nowSec;
                        parkedBaseZone = nonNullZone;
                    } else if (socInt - parkedBaseSoc >= MIN_CHARGE_SOC_GAIN) {
                        startCharge(parkedBaseSec > 0L ? parkedBaseSec : s.nowSec,
                                parkedBaseSoc, parkedBaseRange, parkedBaseBattC,
                                !parkedBaseZone.isEmpty() ? parkedBaseZone : nonNullZone);
                        chargePeakSoc = socInt;
                        chargePeakRange = rangeInt;
                        if (s.battTempC != null && (chargePeakBattC == null || s.battTempC > chargePeakBattC)) {
                            chargePeakBattC = s.battTempC;
                        }
                        chargeLastUpdateSec = s.nowSec;
                    }
                }
            } else if (drivingSignal) {
                clearParkedBaseline();
            }

            // --- Trip tracking ---
            if (!inTrip) {
                if (drivingSignal) {
                    inTrip = true;
                    tripStartSec = s.nowSec;
                    tripLastMoveSec = s.nowSec;
                    tripParkedSinceSec = 0L;
                    tripStartOdo = s.odoKm;
                    tripLastOdo = s.odoKm;
                    tripStartSoc = socInt;
                    tripLastSoc = socInt;
                    tripStartRange = rangeInt;
                    tripLastRange = rangeInt;
                    tripMaxSpeed = s.speedKmh != null ? s.speedKmh : 0f;
                    tripDriveTicks = 0;
                    tripRegenTicks = 0;
                    tripOutTempSum = 0f;
                    tripOutTempCount = 0;
                    if (s.zoneName != null) {
                        tripStartZone = s.zoneName;
                        tripStartZoneLocked = true;
                        tripLastZone = s.zoneName;
                    } else {
                        tripStartZone = "";
                        tripStartZoneLocked = false;
                        tripLastZone = "";
                    }
                    accumulateTripSample(s, socInt, rangeInt);
                }
            } else {
                accumulateTripSample(s, socInt, rangeInt);
                if (drivingSignal) {
                    tripLastMoveSec = s.nowSec;
                    tripParkedSinceSec = 0L;
                } else if (isParkGear) {
                    if (tripParkedSinceSec == 0L) {
                        tripParkedSinceSec = s.nowSec;
                    } else if (s.nowSec - tripParkedSinceSec >= TRIP_PARK_SETTLE_SEC) {
                        doneTrip = finalizeTrip(s.nowSec);
                    }
                }
            }

            return new StepOutcome(doneTrip, doneCharge);
        }

        public StepOutcome onParkOrSleep(long nowSec) {
            TripRecord doneTrip = inTrip ? finalizeTrip(nowSec) : null;
            // Do NOT end an active charge session on screen off — car charges with screen dark!
            return new StepOutcome(doneTrip, null);
        }

        private void startCharge(long startSec, Integer soc, Integer range, Float battC, String zone) {
            inCharge = true;
            chargeStartSec = startSec;
            chargeLastUpdateSec = startSec;
            chargeStartSoc = soc;
            chargePeakSoc = soc;
            chargeStartRange = range;
            chargePeakRange = range;
            chargeStartBattC = battC;
            chargePeakBattC = battC;
            chargeZone = zone == null ? "" : zone;
            clearParkedBaseline();
        }

        private void clearParkedBaseline() {
            parkedBaseSoc = null;
            parkedBaseRange = null;
            parkedBaseBattC = null;
            parkedBaseSec = 0L;
            parkedBaseZone = "";
        }

        private void accumulateTripSample(Sample s, Integer socInt, Integer rangeInt) {
            if (s.odoKm != null && s.odoKm > 0f) {
                if (tripStartOdo == null) tripStartOdo = s.odoKm;
                tripLastOdo = s.odoKm;
            }
            if (socInt != null) {
                if (tripStartSoc == null) tripStartSoc = socInt;
                tripLastSoc = socInt;
            }
            if (rangeInt != null) {
                if (tripStartRange == null) tripStartRange = rangeInt;
                tripLastRange = rangeInt;
            }
            if (s.speedKmh != null && s.speedKmh > tripMaxSpeed) {
                tripMaxSpeed = s.speedKmh;
            }
            if (s.powerFlow != null) {
                if (s.powerFlow == Signal.POWER_FLOW_DRIVE) tripDriveTicks++;
                else if (s.powerFlow == Signal.POWER_FLOW_REGEN) tripRegenTicks++;
            }
            if (s.outTempC != null && s.outTempC > -40f && s.outTempC < 70f) {
                tripOutTempSum += s.outTempC;
                tripOutTempCount++;
            }
            if (s.zoneName != null) {
                if (!tripStartZoneLocked) {
                    long elapsed = Math.max(0L, s.nowSec - tripStartSec);
                    float distSoFar = (tripStartOdo != null && tripLastOdo != null && tripLastOdo >= tripStartOdo)
                            ? (tripLastOdo - tripStartOdo) : 0f;
                    if (elapsed <= TRIP_START_ZONE_WINDOW_SEC && distSoFar < TRIP_START_ZONE_MAX_DIST_KM) {
                        tripStartZone = s.zoneName;
                    }
                    tripStartZoneLocked = true;
                }
                // Always update end zone on every live GPS fix (including "" after leaving a Trusted Area)
                tripLastZone = s.zoneName;
            }
        }

        private TripRecord finalizeTrip(long endSec) {
            inTrip = false;
            long effectiveEnd = Math.max(tripStartSec, Math.max(tripLastMoveSec, endSec));
            long durationSec = Math.max(0L, effectiveEnd - tripStartSec);
            float distKm = (tripStartOdo != null && tripLastOdo != null && tripLastOdo >= tripStartOdo)
                    ? (tripLastOdo - tripStartOdo)
                    : 0f;
            if (distKm < MIN_TRIP_DIST_KM && durationSec < MIN_TRIP_DURATION_SEC) {
                return null;
            }
            float avgSpd = durationSec > 0L ? (distKm / (durationSec / 3600f)) : 0f;
            int totalFlow = tripDriveTicks + tripRegenTicks;
            int regenPct = totalFlow > 0 ? Math.round((tripRegenTicks * 100f) / totalFlow) : 0;
            Float avgOut = tripOutTempCount > 0 ? (tripOutTempSum / tripOutTempCount) : null;
            long id = nextTripId++;
            return new TripRecord(
                    id,
                    tripStartSec,
                    effectiveEnd,
                    distKm,
                    tripStartSoc != null ? tripStartSoc : -1,
                    tripLastSoc != null ? tripLastSoc : -1,
                    tripStartRange != null ? tripStartRange : -1,
                    tripLastRange != null ? tripLastRange : -1,
                    avgSpd,
                    Math.round(tripMaxSpeed),
                    regenPct,
                    avgOut,
                    tripStartZone,
                    tripLastZone
            );
        }

        private ChargeRecord finalizeCharge(long endSec) {
            inCharge = false;
            if (chargeStartSoc == null || chargePeakSoc == null) {
                return null;
            }
            int gain = chargePeakSoc - chargeStartSoc;
            if (gain < MIN_CHARGE_SOC_GAIN) {
                return null;
            }
            long effectiveEnd = Math.max(chargeStartSec, Math.max(chargeLastUpdateSec, endSec));
            long id = nextChargeId++;
            return new ChargeRecord(
                    id,
                    chargeStartSec,
                    effectiveEnd,
                    chargeStartSoc,
                    chargePeakSoc,
                    chargeStartRange != null ? chargeStartRange : -1,
                    chargePeakRange != null ? chargePeakRange : -1,
                    chargeStartBattC,
                    chargePeakBattC,
                    chargeZone
            );
        }
    }

    private static final TripChargeRecorder INSTANCE = new TripChargeRecorder();

    private final Handler main = new Handler(Looper.getMainLooper());
    private Context app;
    private boolean installed;
    private Engine engine;

    private TripChargeRecorder() {
    }

    public static void install(Context context) {
        Context appCtx = context.getApplicationContext();
        INSTANCE.main.post(() -> {
            INSTANCE.app = appCtx;
            if (!INSTANCE.installed) {
                INSTANCE.installed = true;
                migrateStaleZonesIfNeeded(appCtx);
                SharedPreferences p = prefsOf(appCtx);
                INSTANCE.engine = new Engine(
                        p.getLong(KEY_NEXT_TRIP_ID, 1L),
                        p.getLong(KEY_NEXT_CHARGE_ID, 1L)
                );
                Telemetry.get().addListener(INSTANCE);
                ScreenState.addListener(INSTANCE);
            }
        });
    }

    @Override
    public void onReadingsChanged(Readings r) {
        main.post(() -> {
            if (app == null || engine == null || r == null || UserExit.isExited(app)) {
                return;
            }
            long nowSec = System.currentTimeMillis() / 1000L;
            String zone = resolveCurrentZoneName(app);
            Sample sample = new Sample(
                    nowSec,
                    r.text(Signal.GEAR),
                    r.number(Signal.SPEED),
                    r.number(Signal.ODOMETER),
                    r.number(Signal.BATTERY),
                    r.number(Signal.RANGE),
                    r.code(Signal.POWER_FLOW),
                    r.number(Signal.TEMP_OUTSIDE),
                    r.number(Signal.BATTERY_TEMP),
                    r.bool(Signal.CHARGE_PORT),
                    zone
            );
            handleOutcome(engine.step(sample));
        });
    }

    @Override
    public void onScreenOn() {
    }

    @Override
    public void onScreenOff() {
        main.post(() -> {
            if (app == null || engine == null) return;
            handleOutcome(engine.onParkOrSleep(System.currentTimeMillis() / 1000L));
        });
    }

    private void handleOutcome(StepOutcome out) {
        if (out == null || app == null) return;
        if (out.completedTrip != null) {
            appendTrip(app, out.completedTrip, engine.nextTripId());
            BlackBox.note(String.format(java.util.Locale.US,
                    "TripChargeRecorder: saved trip #%d %.1f km (%d%%->%d%%, regen %d%%)",
                    out.completedTrip.id, out.completedTrip.distKm,
                    out.completedTrip.startSoc, out.completedTrip.endSoc, out.completedTrip.regenPct));
        }
        if (out.completedCharge != null) {
            appendCharge(app, out.completedCharge, engine.nextChargeId());
            BlackBox.note(String.format(java.util.Locale.US,
                    "TripChargeRecorder: saved charge #%d (%d%%->%d%%, zone=%s)",
                    out.completedCharge.id, out.completedCharge.startSoc, out.completedCharge.endSoc,
                    out.completedCharge.zoneName));
        }
    }

    /**
     * Resolves the current Trusted Area using LIVE vehicle GPS only (never falling back to stale
     * persisted coordinates from previous drives/parks). Returns {@code null} when no live GPS fix
     * is available yet, or {@code ""} when live GPS is outside all Trusted Areas.
     */
    private static String resolveCurrentZoneName(Context context) {
        CarConfigStore cfg = CarConfigStore.of(context);
        List<CarConfigStore.TrustedZone> zones = cfg.trustedZones();
        if (zones.isEmpty()) return "";
        VehicleState st = Telemetry.get().latest();
        if (st == null || st.latitude == null || st.longitude == null
                || !SolarTimes.isValidCoordinate(st.latitude, st.longitude)) {
            return null;
        }
        return matchAnyZone(st.latitude, st.longitude, zones);
    }

    /** Returns the label of the first synced Trusted Area containing {@code (lat, lon)}, or empty string. */
    public static String matchAnyZone(double lat, double lon, List<CarConfigStore.TrustedZone> zones) {
        if (!SolarTimes.isValidCoordinate(lat, lon) || zones == null || zones.isEmpty()) {
            return "";
        }
        for (CarConfigStore.TrustedZone z : zones) {
            if (z == null || !SolarTimes.isValidCoordinate(z.lat, z.lon)) continue;
            if (CarConfigStore.distanceMeters(lat, lon, z.lat, z.lon) <= z.radiusM) {
                return z.name.isEmpty() ? "Trusted Area" : z.name;
            }
        }
        return "";
    }

    /**
     * One-time cleanup for historical trips affected by the pre-v4.25.5.16 sticky-zone bug where
     * {@code startZone} and {@code endZone} were stamped identically on non-round trips.
     */
    public static List<TripRecord> sanitizeStaleSameZoneTrips(List<TripRecord> trips) {
        List<TripRecord> out = new ArrayList<>();
        if (trips == null) return out;
        for (TripRecord t : trips) {
            if (t == null) continue;
            if (!t.startZone.isEmpty() && t.startZone.equalsIgnoreCase(t.endZone)) {
                out.add(new TripRecord(
                        t.id, t.startSec, t.endSec, t.distKm,
                        t.startSoc, t.endSoc, t.startRangeKm, t.endRangeKm,
                        t.avgSpeedKmh, t.maxSpeedKmh, t.regenPct, t.avgOutC,
                        "", ""
                ));
            } else {
                out.add(t);
            }
        }
        return out;
    }

    private static synchronized void migrateStaleZonesIfNeeded(Context context) {
        SharedPreferences p = prefsOf(context);
        if (p.getBoolean(KEY_ZONE_MIGRATED_V1, false)) {
            return;
        }
        List<TripRecord> existing = parseTripsJson(p.getString(KEY_TRIPS_JSON, ""));
        List<TripRecord> cleaned = sanitizeStaleSameZoneTrips(existing);
        p.edit()
                .putString(KEY_TRIPS_JSON, serializeTripsJson(cleaned))
                .putBoolean(KEY_ZONE_MIGRATED_V1, true)
                .apply();
    }

    private static SharedPreferences prefsOf(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static synchronized void appendTrip(Context context, TripRecord rec, long nextId) {
        SharedPreferences p = prefsOf(context);
        List<TripRecord> list = parseTripsJson(p.getString(KEY_TRIPS_JSON, ""));
        list.add(rec);
        while (list.size() > MAX_RECORDS) {
            list.remove(0);
        }
        p.edit()
                .putString(KEY_TRIPS_JSON, serializeTripsJson(list))
                .putLong(KEY_NEXT_TRIP_ID, nextId)
                .apply();
    }

    private static synchronized void appendCharge(Context context, ChargeRecord rec, long nextId) {
        SharedPreferences p = prefsOf(context);
        List<ChargeRecord> list = parseChargesJson(p.getString(KEY_CHARGES_JSON, ""));
        list.add(rec);
        while (list.size() > MAX_RECORDS) {
            list.remove(0);
        }
        p.edit()
                .putString(KEY_CHARGES_JSON, serializeChargesJson(list))
                .putLong(KEY_NEXT_CHARGE_ID, nextId)
                .apply();
    }

    /** Returns the highest persisted trip ID (or 0 if none). */
    public static synchronized long latestTripId(Context context) {
        if (context == null) return 0L;
        SharedPreferences p = prefsOf(context);
        List<TripRecord> trips = parseTripsJson(p.getString(KEY_TRIPS_JSON, ""));
        long max = 0L;
        for (TripRecord t : trips) {
            if (t != null && t.id > max) max = t.id;
        }
        return max;
    }

    /** Returns the highest persisted charging session ID (or 0 if none). */
    public static synchronized long latestChargeId(Context context) {
        if (context == null) return 0L;
        SharedPreferences p = prefsOf(context);
        List<ChargeRecord> charges = parseChargesJson(p.getString(KEY_CHARGES_JSON, ""));
        long max = 0L;
        for (ChargeRecord c : charges) {
            if (c != null && c.id > max) max = c.id;
        }
        return max;
    }

    /** Pure delta predicate: true when at least one new trip or charging session was saved since last push. */
    public static boolean hasNewRecords(long prevTripId, long prevChargeId, long curTripId, long curChargeId) {
        return (prevTripId >= 0L && curTripId > prevTripId)
                || (prevChargeId >= 0L && curChargeId > prevChargeId);
    }

    /** Builds incremental JSON response for {@code cmd: "sync_logs"} over BT RFCOMM or {@code ntfy}. */
    public static synchronized String buildSyncJson(Context context, long sinceTripId, long sinceChargeId, int limit) {
        migrateStaleZonesIfNeeded(context);
        SharedPreferences p = prefsOf(context);
        List<TripRecord> trips = parseTripsJson(p.getString(KEY_TRIPS_JSON, ""));
        List<ChargeRecord> charges = parseChargesJson(p.getString(KEY_CHARGES_JSON, ""));
        return buildSyncJsonFromLists(trips, charges, sinceTripId, sinceChargeId, limit);
    }

    /** Pure incremental JSON serializer (unit-tested in {@code TripChargeRecorderTest}). */
    public static String buildSyncJsonFromLists(List<TripRecord> trips, List<ChargeRecord> charges,
                                                long sinceTripId, long sinceChargeId, int limit) {
        int cap = Math.max(1, Math.min(40, limit));
        long latestTripId = 0L;
        List<TripRecord> filteredTrips = new ArrayList<>();
        if (trips != null) {
            for (TripRecord t : trips) {
                if (t == null) continue;
                if (t.id > latestTripId) latestTripId = t.id;
                if (t.id > sinceTripId) filteredTrips.add(t);
            }
        }
        if (filteredTrips.size() > cap) {
            filteredTrips = filteredTrips.subList(filteredTrips.size() - cap, filteredTrips.size());
        }

        long latestChargeId = 0L;
        List<ChargeRecord> filteredCharges = new ArrayList<>();
        if (charges != null) {
            for (ChargeRecord c : charges) {
                if (c == null) continue;
                if (c.id > latestChargeId) latestChargeId = c.id;
                if (c.id > sinceChargeId) filteredCharges.add(c);
            }
        }
        if (filteredCharges.size() > cap) {
            filteredCharges = filteredCharges.subList(filteredCharges.size() - cap, filteredCharges.size());
        }

        JsonArray tArr = new JsonArray();
        for (TripRecord t : filteredTrips) tArr.add(t.toJson());
        JsonArray cArr = new JsonArray();
        for (ChargeRecord c : filteredCharges) cArr.add(c.toJson());

        JsonObject root = new JsonObject();
        root.addProperty("latestTripId", latestTripId);
        root.addProperty("latestChargeId", latestChargeId);
        root.add("trips", tArr);
        root.add("charges", cArr);
        return root.toString();
    }

    static List<TripRecord> parseTripsJson(String raw) {
        List<TripRecord> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        try {
            JsonElement el = JsonParser.parseString(raw);
            if (!el.isJsonArray()) return out;
            for (JsonElement item : el.getAsJsonArray()) {
                if (item != null && item.isJsonObject()) {
                    TripRecord r = TripRecord.fromJson(item.getAsJsonObject());
                    if (r != null) out.add(r);
                }
            }
        } catch (RuntimeException ignored) {
        }
        return out;
    }

    static String serializeTripsJson(List<TripRecord> trips) {
        JsonArray arr = new JsonArray();
        for (TripRecord t : trips) arr.add(t.toJson());
        return arr.toString();
    }

    static List<ChargeRecord> parseChargesJson(String raw) {
        List<ChargeRecord> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        try {
            JsonElement el = JsonParser.parseString(raw);
            if (!el.isJsonArray()) return out;
            for (JsonElement item : el.getAsJsonArray()) {
                if (item != null && item.isJsonObject()) {
                    ChargeRecord r = ChargeRecord.fromJson(item.getAsJsonObject());
                    if (r != null) out.add(r);
                }
            }
        } catch (RuntimeException ignored) {
        }
        return out;
    }

    static String serializeChargesJson(List<ChargeRecord> charges) {
        JsonArray arr = new JsonArray();
        for (ChargeRecord c : charges) arr.add(c.toJson());
        return arr.toString();
    }

    private static long optLong(JsonObject o, String k, long def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsLong() : def;
    }

    private static int optInt(JsonObject o, String k, int def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsInt() : def;
    }

    private static float optFloat(JsonObject o, String k, float def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsFloat() : def;
    }

    private static String optStr(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString().trim() : "";
    }
}
