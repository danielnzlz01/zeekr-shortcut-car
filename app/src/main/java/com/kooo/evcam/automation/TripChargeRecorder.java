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
    private static final String KEY_LATEST_TRIP_ID = "latest_trip_id";
    private static final String KEY_LATEST_CHARGE_ID = "latest_charge_id";
    private static final String TELEMETRY_USER = "trip_charge_recorder";

    static final int MAX_RECORDS = 100;
    static final long TRIP_PARK_SETTLE_SEC = 20L;
    static final long MIN_TRIP_DURATION_SEC = 60L;
    static final float MIN_TRIP_DIST_KM = 0.3f;
    static final int MIN_CHARGE_SOC_GAIN = 2;
    static final long TRIP_START_ZONE_WINDOW_SEC = 90L;
    static final float TRIP_START_ZONE_MAX_DIST_KM = 0.5f;

    static final double ELEV_DEADBAND_M = 5.0;
    static final int MAX_ROUTE_WAYPOINTS = 12;
    static final long HVAC_POLL_INTERVAL_MS = 20_000L;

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
        // Optional rich energy telemetry signals (nullable for backwards compatibility)
        public final Double lat;
        public final Double lon;
        public final Double altitudeM;
        public final Float inTempC;
        public final Integer driveMode;
        public final Float throttlePct;
        public final Float brakePct;
        public final Integer shadeOpenPct;
        public final Boolean hvacOn;
        public final Float hvacSetTempC;
        public final Integer dayNight;

        public Sample(long nowSec, String gear, Float speedKmh, Float odoKm,
                      Float socPct, Float rangeKm, Integer powerFlow,
                      Float outTempC, Float battTempC, Boolean chargePortOpen,
                      String zoneName) {
            this(nowSec, gear, speedKmh, odoKm, socPct, rangeKm, powerFlow,
                    outTempC, battTempC, chargePortOpen, zoneName,
                    null, null, null, null, null, null, null, null, null, null, null);
        }

        public Sample(long nowSec, String gear, Float speedKmh, Float odoKm,
                      Float socPct, Float rangeKm, Integer powerFlow,
                      Float outTempC, Float battTempC, Boolean chargePortOpen,
                      String zoneName,
                      Double lat, Double lon, Double altitudeM,
                      Float inTempC, Integer driveMode,
                      Float throttlePct, Float brakePct,
                      Integer shadeOpenPct, Boolean hvacOn, Float hvacSetTempC,
                      Integer dayNight) {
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
            this.lat = lat;
            this.lon = lon;
            this.altitudeM = altitudeM;
            this.inTempC = inTempC;
            this.driveMode = driveMode;
            this.throttlePct = throttlePct;
            this.brakePct = brakePct;
            this.shadeOpenPct = shadeOpenPct;
            this.hvacOn = hvacOn;
            this.hvacSetTempC = hvacSetTempC;
            this.dayNight = dayNight;
        }
    }

    /** Optional rich energy-model features attached to a {@link TripRecord}. */
    public static final class TripRichMeta {
        public final Float startSocF;
        public final Float endSocF;
        public final Double startLat;
        public final Double startLon;
        public final Double endLat;
        public final Double endLon;
        public final Integer elevGainM;
        public final Integer elevLossM;
        public final Float sumDistV2;
        public final Float cityDistKm;
        public final Float arterialDistKm;
        public final Float highwayDistKm;
        public final Integer idleSec;
        public final String driveMode;
        public final Integer sportPct;
        public final Integer standardPct;
        public final Float avgThrottlePct;
        public final Integer frictionBrakePct;
        public final Float avgInC;
        public final Float startInC;
        public final Float avgBattC;
        public final Float startBattC;
        public final Integer hvacOnPct;
        public final Float avgHvacSetC;
        public final Integer avgShadeOpenPct;
        public final Integer nightPct;
        public final String routePts;

        public static final TripRichMeta EMPTY = new TripRichMeta(
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, "", null, null, null, null,
                null, null, null, null, null, null, null, null, "");

        public TripRichMeta(Float startSocF, Float endSocF,
                            Double startLat, Double startLon, Double endLat, Double endLon,
                            Integer elevGainM, Integer elevLossM,
                            Float sumDistV2, Float cityDistKm, Float arterialDistKm, Float highwayDistKm,
                            Integer idleSec, String driveMode, Integer sportPct,
                            Float avgThrottlePct, Integer frictionBrakePct,
                            Float avgInC, Float startInC, Float avgBattC, Float startBattC,
                            Integer hvacOnPct, Float avgHvacSetC, Integer avgShadeOpenPct,
                            Integer nightPct, String routePts) {
            this(startSocF, endSocF, startLat, startLon, endLat, endLon, elevGainM, elevLossM,
                    sumDistV2, cityDistKm, arterialDistKm, highwayDistKm, idleSec, driveMode,
                    sportPct, null, avgThrottlePct, frictionBrakePct, avgInC, startInC,
                    avgBattC, startBattC, hvacOnPct, avgHvacSetC, avgShadeOpenPct, nightPct, routePts);
        }

        public TripRichMeta(Float startSocF, Float endSocF,
                            Double startLat, Double startLon, Double endLat, Double endLon,
                            Integer elevGainM, Integer elevLossM,
                            Float sumDistV2, Float cityDistKm, Float arterialDistKm, Float highwayDistKm,
                            Integer idleSec, String driveMode, Integer sportPct, Integer standardPct,
                            Float avgThrottlePct, Integer frictionBrakePct,
                            Float avgInC, Float startInC, Float avgBattC, Float startBattC,
                            Integer hvacOnPct, Float avgHvacSetC, Integer avgShadeOpenPct,
                            Integer nightPct, String routePts) {
            this.startSocF = startSocF;
            this.endSocF = endSocF;
            this.startLat = startLat;
            this.startLon = startLon;
            this.endLat = endLat;
            this.endLon = endLon;
            this.elevGainM = elevGainM;
            this.elevLossM = elevLossM;
            this.sumDistV2 = sumDistV2;
            this.cityDistKm = cityDistKm;
            this.arterialDistKm = arterialDistKm;
            this.highwayDistKm = highwayDistKm;
            this.idleSec = idleSec;
            this.driveMode = driveMode == null ? "" : driveMode;
            this.sportPct = sportPct;
            this.standardPct = standardPct;
            this.avgThrottlePct = avgThrottlePct;
            this.frictionBrakePct = frictionBrakePct;
            this.avgInC = avgInC;
            this.startInC = startInC;
            this.avgBattC = avgBattC;
            this.startBattC = startBattC;
            this.hvacOnPct = hvacOnPct;
            this.avgHvacSetC = avgHvacSetC;
            this.avgShadeOpenPct = avgShadeOpenPct;
            this.nightPct = nightPct;
            this.routePts = routePts == null ? "" : routePts;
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
        public final TripRichMeta meta;
        public final boolean guestDrive;

        public TripRecord(long id, long startSec, long endSec, float distKm,
                          int startSoc, int endSoc, int startRangeKm, int endRangeKm,
                          float avgSpeedKmh, int maxSpeedKmh, int regenPct,
                          Float avgOutC, String startZone, String endZone) {
            this(id, startSec, endSec, distKm, startSoc, endSoc, startRangeKm, endRangeKm,
                    avgSpeedKmh, maxSpeedKmh, regenPct, avgOutC, startZone, endZone, TripRichMeta.EMPTY, false);
        }

        public TripRecord(long id, long startSec, long endSec, float distKm,
                          int startSoc, int endSoc, int startRangeKm, int endRangeKm,
                          float avgSpeedKmh, int maxSpeedKmh, int regenPct,
                          Float avgOutC, String startZone, String endZone,
                          TripRichMeta meta) {
            this(id, startSec, endSec, distKm, startSoc, endSoc, startRangeKm, endRangeKm,
                    avgSpeedKmh, maxSpeedKmh, regenPct, avgOutC, startZone, endZone, meta, false);
        }

        public TripRecord(long id, long startSec, long endSec, float distKm,
                          int startSoc, int endSoc, int startRangeKm, int endRangeKm,
                          float avgSpeedKmh, int maxSpeedKmh, int regenPct,
                          Float avgOutC, String startZone, String endZone,
                          TripRichMeta meta, boolean guestDrive) {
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
            this.meta = meta == null ? TripRichMeta.EMPTY : meta;
            this.guestDrive = guestDrive;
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
            if (guestDrive) o.addProperty("guest", true);
            // Additive rich energy-model fields (omitted when absent)
            if (meta.startSocF != null) o.addProperty("startSocF", round1(meta.startSocF));
            if (meta.endSocF != null) o.addProperty("endSocF", round1(meta.endSocF));
            if (meta.startLat != null && meta.startLon != null) {
                o.addProperty("startLat", round5(meta.startLat));
                o.addProperty("startLon", round5(meta.startLon));
            }
            if (meta.endLat != null && meta.endLon != null) {
                o.addProperty("endLat", round5(meta.endLat));
                o.addProperty("endLon", round5(meta.endLon));
            }
            if (meta.elevGainM != null) o.addProperty("elevGainM", meta.elevGainM);
            if (meta.elevLossM != null) o.addProperty("elevLossM", meta.elevLossM);
            if (meta.sumDistV2 != null && meta.sumDistV2 > 0f) o.addProperty("sumDistV2", Math.round(meta.sumDistV2));
            if (meta.cityDistKm != null && meta.cityDistKm > 0f) o.addProperty("cityDistKm", round2(meta.cityDistKm));
            if (meta.arterialDistKm != null && meta.arterialDistKm > 0f) o.addProperty("arterialDistKm", round2(meta.arterialDistKm));
            if (meta.highwayDistKm != null && meta.highwayDistKm > 0f) o.addProperty("highwayDistKm", round2(meta.highwayDistKm));
            if (meta.idleSec != null && meta.idleSec > 0) o.addProperty("idleSec", meta.idleSec);
            if (!meta.driveMode.isEmpty()) o.addProperty("driveMode", meta.driveMode);
            if (meta.sportPct != null && meta.sportPct > 0) o.addProperty("sportPct", meta.sportPct);
            if (meta.standardPct != null && meta.standardPct > 0) o.addProperty("standardPct", meta.standardPct);
            if (meta.avgThrottlePct != null) o.addProperty("avgThrottlePct", round1(meta.avgThrottlePct));
            if (meta.frictionBrakePct != null) o.addProperty("frictionBrakePct", meta.frictionBrakePct);
            if (meta.avgInC != null) o.addProperty("avgInC", round1(meta.avgInC));
            if (meta.startInC != null) o.addProperty("startInC", round1(meta.startInC));
            if (meta.avgBattC != null) o.addProperty("avgBattC", round1(meta.avgBattC));
            if (meta.startBattC != null) o.addProperty("startBattC", round1(meta.startBattC));
            if (meta.hvacOnPct != null) o.addProperty("hvacOnPct", meta.hvacOnPct);
            if (meta.avgHvacSetC != null) o.addProperty("avgHvacSetC", round1(meta.avgHvacSetC));
            if (meta.avgShadeOpenPct != null) o.addProperty("avgShadeOpenPct", meta.avgShadeOpenPct);
            if (meta.nightPct != null && meta.nightPct > 0) o.addProperty("nightPct", meta.nightPct);
            if (!meta.routePts.isEmpty()) o.addProperty("routePts", meta.routePts);
            return o;
        }

        public static TripRecord fromJson(JsonObject o) {
            if (o == null || !o.has("id")) return null;
            try {
                Float outC = optFloatObj(o, "avgOutC");
                boolean guest = o.has("guest") && o.get("guest").isJsonPrimitive()
                        && o.get("guest").getAsBoolean();
                TripRichMeta meta = new TripRichMeta(
                        optFloatObj(o, "startSocF"),
                        optFloatObj(o, "endSocF"),
                        optDoubleObj(o, "startLat"),
                        optDoubleObj(o, "startLon"),
                        optDoubleObj(o, "endLat"),
                        optDoubleObj(o, "endLon"),
                        optIntObj(o, "elevGainM"),
                        optIntObj(o, "elevLossM"),
                        optFloatObj(o, "sumDistV2"),
                        optFloatObj(o, "cityDistKm"),
                        optFloatObj(o, "arterialDistKm"),
                        optFloatObj(o, "highwayDistKm"),
                        optIntObj(o, "idleSec"),
                        optStr(o, "driveMode"),
                        optIntObj(o, "sportPct"),
                        optIntObj(o, "standardPct"),
                        optFloatObj(o, "avgThrottlePct"),
                        optIntObj(o, "frictionBrakePct"),
                        optFloatObj(o, "avgInC"),
                        optFloatObj(o, "startInC"),
                        optFloatObj(o, "avgBattC"),
                        optFloatObj(o, "startBattC"),
                        optIntObj(o, "hvacOnPct"),
                        optFloatObj(o, "avgHvacSetC"),
                        optIntObj(o, "avgShadeOpenPct"),
                        optIntObj(o, "nightPct"),
                        optStr(o, "routePts")
                );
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
                        optStr(o, "endZone"),
                        meta,
                        guest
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
        private long tripLastSampleSec;
        private long tripParkedSinceSec;
        private Float tripStartOdo;
        private Float tripLastOdo;
        private Integer tripStartSoc;
        private Integer tripLastSoc;
        private Float tripStartSocF;
        private Float tripLastSocF;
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

        // Rich energy-model accumulators
        private Double tripStartLat;
        private Double tripStartLon;
        private boolean tripStartCoordLocked;
        private Double tripLastLat;
        private Double tripLastLon;
        private Double tripAnchorAltM;
        private double tripElevGainM;
        private double tripElevLossM;
        private boolean tripSawAlt;
        private double tripSumDistV2;
        private double tripCityDistKm;
        private double tripArterialDistKm;
        private double tripHighwayDistKm;
        private long tripIdleSec;
        private int tripModeComfortTicks;
        private int tripModeStandardTicks;
        private int tripModeSportTicks;
        private int tripModeSnowTicks;
        private double tripModeComfortKm;
        private double tripModeStandardKm;
        private double tripModeSportKm;
        private double tripModeSnowKm;
        private float tripThrottleSum;
        private int tripThrottleCount;
        private int tripFrictionBrakeTicks;
        private int tripDecelTicks;
        private float tripInTempSum;
        private int tripInTempCount;
        private Float tripStartInC;
        private float tripBattTempSum;
        private int tripBattTempCount;
        private Float tripStartBattC;
        private int tripHvacOnTicks;
        private int tripHvacTotalTicks;
        private long tripHvacOnSec;
        private long tripHvacTotalSec;
        private float tripHvacSetSum;
        private int tripHvacSetCount;
        private int tripShadeSum;
        private int tripShadeCount;
        private int tripNightTicks;
        private int tripDayNightTicks;
        private final List<double[]> tripRouteWaypoints = new ArrayList<>();
        private Double lastWaypointLat;
        private Double lastWaypointLon;
        private boolean currentOwnerBtConnected = true;
        private boolean tripOwnerBtSeen = true;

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

        /** Updates live owner-phone BT state; connecting mid-drive immediately clears the Guest flag. */
        public void setOwnerBtConnected(boolean connected) {
            this.currentOwnerBtConnected = connected;
            if (connected && inTrip) {
                this.tripOwnerBtSeen = true;
            }
        }

        public boolean isCurrentTripGuest() {
            return inTrip && !tripOwnerBtSeen;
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
                    resetTripAccumulators(s, socInt, rangeInt);
                    accumulateTripSample(s, socInt, rangeInt, drivingSignal);
                }
            } else {
                accumulateTripSample(s, socInt, rangeInt, drivingSignal);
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

        private void resetTripAccumulators(Sample s, Integer socInt, Integer rangeInt) {
            inTrip = true;
            tripStartSec = s.nowSec;
            tripLastMoveSec = s.nowSec;
            tripLastSampleSec = s.nowSec;
            tripParkedSinceSec = 0L;
            tripStartOdo = s.odoKm;
            tripLastOdo = s.odoKm;
            tripStartSoc = socInt;
            tripLastSoc = socInt;
            tripStartSocF = s.socPct;
            tripLastSocF = s.socPct;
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
            tripStartLat = null;
            tripStartLon = null;
            tripStartCoordLocked = false;
            tripLastLat = null;
            tripLastLon = null;
            tripAnchorAltM = null;
            tripElevGainM = 0.0;
            tripElevLossM = 0.0;
            tripSawAlt = false;
            tripSumDistV2 = 0.0;
            tripCityDistKm = 0.0;
            tripArterialDistKm = 0.0;
            tripHighwayDistKm = 0.0;
            tripIdleSec = 0L;
            tripModeComfortTicks = 0;
            tripModeStandardTicks = 0;
            tripModeSportTicks = 0;
            tripModeSnowTicks = 0;
            tripModeComfortKm = 0.0;
            tripModeStandardKm = 0.0;
            tripModeSportKm = 0.0;
            tripModeSnowKm = 0.0;
            tripThrottleSum = 0f;
            tripThrottleCount = 0;
            tripFrictionBrakeTicks = 0;
            tripDecelTicks = 0;
            tripInTempSum = 0f;
            tripInTempCount = 0;
            tripStartInC = null;
            tripBattTempSum = 0f;
            tripBattTempCount = 0;
            tripStartBattC = null;
            tripHvacOnTicks = 0;
            tripHvacTotalTicks = 0;
            tripHvacOnSec = 0L;
            tripHvacTotalSec = 0L;
            tripHvacSetSum = 0f;
            tripHvacSetCount = 0;
            tripShadeSum = 0;
            tripShadeCount = 0;
            tripNightTicks = 0;
            tripDayNightTicks = 0;
            tripRouteWaypoints.clear();
            lastWaypointLat = null;
            lastWaypointLon = null;
            tripOwnerBtSeen = currentOwnerBtConnected;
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

        private void accumulateTripSample(Sample s, Integer socInt, Integer rangeInt, boolean drivingSignal) {
            long rawDt = Math.max(0L, s.nowSec - tripLastSampleSec);
            long dtSec = Math.min(30L, rawDt);
            tripLastSampleSec = s.nowSec;

            Float prevOdo = tripLastOdo;
            if (s.odoKm != null && s.odoKm > 0f) {
                if (tripStartOdo == null) tripStartOdo = s.odoKm;
                tripLastOdo = s.odoKm;
            }
            if (socInt != null) {
                if (tripStartSoc == null) tripStartSoc = socInt;
                tripLastSoc = socInt;
            }
            if (s.socPct != null && s.socPct >= 0f && s.socPct <= 100f) {
                if (tripStartSocF == null) tripStartSocF = s.socPct;
                tripLastSocF = s.socPct;
            }
            if (rangeInt != null) {
                if (tripStartRange == null) tripStartRange = rangeInt;
                tripLastRange = rangeInt;
            }
            float spd = (s.speedKmh != null && s.speedKmh >= 0f && s.speedKmh < 300f) ? s.speedKmh : -1f;
            if (spd > tripMaxSpeed) {
                tripMaxSpeed = spd;
            }

            // Distance increment for speed buckets & aerodynamic drag integral (sum of d_km * v_kmh^2)
            double stepDistKm = 0.0;
            if (prevOdo != null && tripLastOdo != null && tripLastOdo > prevOdo) {
                double odoDelta = tripLastOdo - prevOdo;
                if (odoDelta <= 25.0) {
                    stepDistKm = odoDelta;
                }
            }
            if (stepDistKm <= 0.0 && spd > 0f && dtSec > 0L) {
                stepDistKm = spd * (dtSec / 3600.0);
            }
            if (stepDistKm > 0.0 && spd >= 0f) {
                tripSumDistV2 += stepDistKm * spd * spd;
                if (spd < 40f) {
                    tripCityDistKm += stepDistKm;
                } else if (spd < 80f) {
                    tripArterialDistKm += stepDistKm;
                } else {
                    tripHighwayDistKm += stepDistKm;
                }
            }
            if (drivingSignal && spd >= 0f && spd < 2.0f && dtSec > 0L) {
                tripIdleSec += dtSec;
            }

            if (s.powerFlow != null) {
                if (s.powerFlow == Signal.POWER_FLOW_DRIVE) tripDriveTicks++;
                else if (s.powerFlow == Signal.POWER_FLOW_REGEN) tripRegenTicks++;
            }
            if (s.driveMode != null && drivingSignal) {
                if (s.driveMode == Signal.DRIVE_MODE_COMFORT) {
                    tripModeComfortTicks++;
                    if (stepDistKm > 0.0) tripModeComfortKm += stepDistKm;
                } else if (s.driveMode == Signal.DRIVE_MODE_STANDARD) {
                    tripModeStandardTicks++;
                    if (stepDistKm > 0.0) tripModeStandardKm += stepDistKm;
                } else if (s.driveMode == Signal.DRIVE_MODE_SPORT) {
                    tripModeSportTicks++;
                    if (stepDistKm > 0.0) tripModeSportKm += stepDistKm;
                } else if (s.driveMode == Signal.DRIVE_MODE_SNOW) {
                    tripModeSnowTicks++;
                    if (stepDistKm > 0.0) tripModeSnowKm += stepDistKm;
                }
            }
            if (s.throttlePct != null && s.throttlePct >= 0f && s.throttlePct <= 100f && drivingSignal) {
                tripThrottleSum += s.throttlePct;
                tripThrottleCount++;
            }
            if (drivingSignal) {
                boolean frictionBraking = s.brakePct != null && s.brakePct >= 5f;
                boolean regening = s.powerFlow != null && s.powerFlow == Signal.POWER_FLOW_REGEN;
                if (frictionBraking || regening) {
                    tripDecelTicks++;
                    if (frictionBraking) tripFrictionBrakeTicks++;
                }
            }

            if (s.outTempC != null && s.outTempC > -40f && s.outTempC < 70f) {
                tripOutTempSum += s.outTempC;
                tripOutTempCount++;
            }
            if (s.inTempC != null && s.inTempC > -30f && s.inTempC < 80f) {
                if (tripStartInC == null) tripStartInC = s.inTempC;
                tripInTempSum += s.inTempC;
                tripInTempCount++;
            }
            if (s.battTempC != null && s.battTempC > -40f && s.battTempC < 80f) {
                if (tripStartBattC == null) tripStartBattC = s.battTempC;
                tripBattTempSum += s.battTempC;
                tripBattTempCount++;
            }
            if (s.hvacOn != null) {
                tripHvacTotalTicks++;
                if (dtSec > 0L) {
                    tripHvacTotalSec += dtSec;
                }
                if (s.hvacOn) {
                    tripHvacOnTicks++;
                    if (dtSec > 0L) {
                        tripHvacOnSec += dtSec;
                    }
                    if (s.hvacSetTempC != null && s.hvacSetTempC >= 14f && s.hvacSetTempC <= 32f) {
                        tripHvacSetSum += s.hvacSetTempC;
                        tripHvacSetCount++;
                    }
                }
            }
            if (s.shadeOpenPct != null && s.shadeOpenPct >= 0 && s.shadeOpenPct <= 100) {
                tripShadeSum += s.shadeOpenPct;
                tripShadeCount++;
            }
            if (s.dayNight != null && (s.dayNight == Signal.DAY || s.dayNight == Signal.NIGHT)) {
                tripDayNightTicks++;
                if (s.dayNight == Signal.NIGHT) tripNightTicks++;
            }

            // GPS coordinates, elevation deadband filter & sparse route waypoints
            if (s.lat != null && s.lon != null && SolarTimes.isValidCoordinate(s.lat, s.lon)) {
                if (!tripStartCoordLocked) {
                    long elapsed = Math.max(0L, s.nowSec - tripStartSec);
                    float distSoFar = (tripStartOdo != null && tripLastOdo != null && tripLastOdo >= tripStartOdo)
                            ? (tripLastOdo - tripStartOdo) : 0f;
                    if (elapsed <= TRIP_START_ZONE_WINDOW_SEC && distSoFar < TRIP_START_ZONE_MAX_DIST_KM) {
                        tripStartLat = s.lat;
                        tripStartLon = s.lon;
                    }
                    tripStartCoordLocked = true;
                }
                tripLastLat = s.lat;
                tripLastLon = s.lon;
                if (lastWaypointLat == null
                        || CarConfigStore.distanceMeters(lastWaypointLat, lastWaypointLon, s.lat, s.lon) >= 400.0) {
                    tripRouteWaypoints.add(new double[]{s.lat, s.lon});
                    lastWaypointLat = s.lat;
                    lastWaypointLon = s.lon;
                    if (tripRouteWaypoints.size() > 64) {
                        // Keep bounded in memory for very long road trips
                        compactWaypoints(tripRouteWaypoints, 32);
                    }
                }
            }
            if (s.altitudeM != null && !Double.isNaN(s.altitudeM) && s.altitudeM > -500.0 && s.altitudeM < 6000.0) {
                tripSawAlt = true;
                if (tripAnchorAltM == null) {
                    tripAnchorAltM = s.altitudeM;
                } else {
                    double diff = s.altitudeM - tripAnchorAltM;
                    if (diff >= ELEV_DEADBAND_M) {
                        tripElevGainM += diff;
                        tripAnchorAltM = s.altitudeM;
                    } else if (diff <= -ELEV_DEADBAND_M) {
                        tripElevLossM += -diff;
                        tripAnchorAltM = s.altitudeM;
                    }
                }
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

        private String resolveDominantDriveMode() {
            double totalKm = tripModeComfortKm + tripModeStandardKm + tripModeSportKm + tripModeSnowKm;
            if (totalKm >= 0.1) {
                double maxKm = 0.0;
                String best = "";
                if (tripModeComfortKm > maxKm) { maxKm = tripModeComfortKm; best = "comfort"; }
                if (tripModeStandardKm > maxKm) { maxKm = tripModeStandardKm; best = "standard"; }
                if (tripModeSportKm > maxKm) { maxKm = tripModeSportKm; best = "sport"; }
                if (tripModeSnowKm > maxKm) { best = "snow"; }
                return best;
            }
            int max = 0;
            String best = "";
            if (tripModeComfortTicks > max) { max = tripModeComfortTicks; best = "comfort"; }
            if (tripModeStandardTicks > max) { max = tripModeStandardTicks; best = "standard"; }
            if (tripModeSportTicks > max) { max = tripModeSportTicks; best = "sport"; }
            if (tripModeSnowTicks > max) { best = "snow"; }
            return best;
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

            // Ensure final GPS coordinate is represented in route fingerprint
            if (tripLastLat != null && tripLastLon != null) {
                if (tripRouteWaypoints.isEmpty()
                        || CarConfigStore.distanceMeters(
                                tripRouteWaypoints.get(tripRouteWaypoints.size() - 1)[0],
                                tripRouteWaypoints.get(tripRouteWaypoints.size() - 1)[1],
                                tripLastLat, tripLastLon) >= 50.0) {
                    tripRouteWaypoints.add(new double[]{tripLastLat, tripLastLon});
                }
            }
            String routePts = encodeCompactWaypoints(tripRouteWaypoints, MAX_ROUTE_WAYPOINTS);

            double totalModeKm = tripModeComfortKm + tripModeStandardKm + tripModeSportKm + tripModeSnowKm;
            int totalModeTicks = tripModeComfortTicks + tripModeStandardTicks + tripModeSportTicks + tripModeSnowTicks;
            Integer sportPct;
            Integer standardPct;
            if (totalModeKm >= 0.1) {
                sportPct = (int) Math.round((tripModeSportKm * 100.0) / totalModeKm);
                standardPct = (int) Math.round((tripModeStandardKm * 100.0) / totalModeKm);
            } else if (totalModeTicks > 0) {
                sportPct = Math.round((tripModeSportTicks * 100f) / totalModeTicks);
                standardPct = Math.round((tripModeStandardTicks * 100f) / totalModeTicks);
            } else {
                sportPct = null;
                standardPct = null;
            }
            Float avgThrottle = tripThrottleCount > 0 ? (tripThrottleSum / tripThrottleCount) : null;
            Integer frictionBrakePct = tripDecelTicks > 0 ? Math.round((tripFrictionBrakeTicks * 100f) / tripDecelTicks) : null;
            Float avgIn = tripInTempCount > 0 ? (tripInTempSum / tripInTempCount) : null;
            Float avgBatt = tripBattTempCount > 0 ? (tripBattTempSum / tripBattTempCount) : null;
            Integer hvacOnPct;
            if (tripHvacTotalSec > 0L) {
                hvacOnPct = (int) Math.round((tripHvacOnSec * 100.0) / tripHvacTotalSec);
            } else if (tripHvacTotalTicks > 0) {
                hvacOnPct = Math.round((tripHvacOnTicks * 100f) / tripHvacTotalTicks);
            } else {
                hvacOnPct = null;
            }
            Float avgHvacSet = tripHvacSetCount > 0 ? (tripHvacSetSum / tripHvacSetCount) : null;
            Integer avgShade = tripShadeCount > 0 ? Math.round(tripShadeSum / (float) tripShadeCount) : null;
            Integer nightPct = tripDayNightTicks > 0 ? Math.round((tripNightTicks * 100f) / tripDayNightTicks) : null;

            TripRichMeta meta = new TripRichMeta(
                    tripStartSocF,
                    tripLastSocF,
                    tripStartLat,
                    tripStartLon,
                    tripLastLat,
                    tripLastLon,
                    tripSawAlt ? (int) Math.round(tripElevGainM) : null,
                    tripSawAlt ? (int) Math.round(tripElevLossM) : null,
                    tripSumDistV2 > 0.0 ? (float) tripSumDistV2 : null,
                    tripCityDistKm > 0.0 ? (float) tripCityDistKm : null,
                    tripArterialDistKm > 0.0 ? (float) tripArterialDistKm : null,
                    tripHighwayDistKm > 0.0 ? (float) tripHighwayDistKm : null,
                    tripIdleSec > 0L ? (int) tripIdleSec : null,
                    resolveDominantDriveMode(),
                    sportPct,
                    standardPct,
                    avgThrottle,
                    frictionBrakePct,
                    avgIn,
                    tripStartInC,
                    avgBatt,
                    tripStartBattC,
                    hvacOnPct,
                    avgHvacSet,
                    avgShade,
                    nightPct,
                    routePts
            );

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
                    tripLastZone,
                    meta,
                    !tripOwnerBtSeen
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
    private volatile Boolean cachedHvacOn;
    private volatile Float cachedHvacSetTempC;
    private long lastHvacPollElapsedMs;

    private TripChargeRecorder() {
    }

    private boolean telemetryAcquired;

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
                INSTANCE.syncTelemetryLease();
            }
        });
    }

    private void syncTelemetryLease() {
        if (app == null) return;
        boolean want = !ScreenState.dark() && !UserExit.isExited(app);
        if (want == telemetryAcquired) return;
        telemetryAcquired = want;
        if (want) {
            Telemetry.get().acquire(app, TELEMETRY_USER);
        } else {
            Telemetry.get().release(TELEMETRY_USER);
        }
    }

    /** Called when the owner's OpenZeekr phone authenticates over BT (reverts active Guest tag immediately). */
    public static void markOwnerBtConnected() {
        INSTANCE.main.post(() -> {
            if (INSTANCE.engine != null) {
                INSTANCE.engine.setOwnerBtConnected(true);
            }
        });
    }

    @Override
    public void onReadingsChanged(Readings r) {
        main.post(() -> {
            if (app == null || engine == null || r == null || UserExit.isExited(app)) {
                return;
            }
            engine.setOwnerBtConnected(com.kooo.evcam.alarm.CarBtBridgeServer.isOwnerBtRecentlyActive());
            long nowSec = System.currentTimeMillis() / 1000L;
            VehicleState st = Telemetry.get().latest();
            Double lat = (st != null && st.latitude != null && st.longitude != null
                    && SolarTimes.isValidCoordinate(st.latitude, st.longitude)) ? st.latitude : null;
            Double lon = lat != null ? st.longitude : null;
            Double altM = lat != null ? st.altitudeM : null;
            String zone = resolveCurrentZoneName(app, lat, lon);

            Integer shadePct = normalizeShadeOpenPct(r.code(Signal.SUNROOF_SHADE));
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
                    zone,
                    lat,
                    lon,
                    altM,
                    r.number(Signal.TEMP_INSIDE),
                    r.code(Signal.DRIVE_MODE),
                    r.number(Signal.THROTTLE_DEPTH),
                    r.number(Signal.BRAKE_DEPTH),
                    shadePct,
                    cachedHvacOn,
                    cachedHvacSetTempC,
                    r.code(Signal.DAY_NIGHT)
            );
            boolean wasInTrip = engine.isInTrip();
            handleOutcome(engine.step(sample));
            if (!wasInTrip && engine.isInTrip()) {
                lastHvacPollElapsedMs = 0L;
            }
            maybePollHvacWhileDriving();
        });
    }

    private void maybePollHvacWhileDriving() {
        if (app == null || engine == null || !engine.isInTrip()) return;
        long nowElapsed = android.os.SystemClock.elapsedRealtime();
        if (lastHvacPollElapsedMs > 0L && (nowElapsed - lastHvacPollElapsedMs) < HVAC_POLL_INTERVAL_MS) {
            return;
        }
        lastHvacPollElapsedMs = nowElapsed;
        com.kooo.evcam.button.CarMoves.readHvacTelemetry(app, (acOn, setTemp) -> {
            cachedHvacOn = acOn;
            cachedHvacSetTempC = setTemp;
        });
    }

    static Integer normalizeShadeOpenPct(Integer raw) {
        if (raw == null || raw < 1 || raw > 26) return null;
        return Math.max(0, Math.min(100, Math.round(((raw - 1) * 100f) / 25f)));
    }

    @Override
    public void onScreenOn() {
        main.post(this::syncTelemetryLease);
    }

    @Override
    public void onScreenOff() {
        main.post(() -> {
            syncTelemetryLease();
            if (app == null || engine == null) return;
            cachedHvacOn = null;
            cachedHvacSetTempC = null;
            handleOutcome(engine.onParkOrSleep(System.currentTimeMillis() / 1000L));
        });
    }

    private void handleOutcome(StepOutcome out) {
        if (out == null || app == null) return;
        if (out.completedTrip != null) {
            appendTrip(app, out.completedTrip, engine.nextTripId());
            BlackBox.note(String.format(java.util.Locale.US,
                    "TripChargeRecorder: saved trip #%d %.1f km (%d%%->%d%%, regen %d%%, elev +%s/-%sm, mode=%s)",
                    out.completedTrip.id, out.completedTrip.distKm,
                    out.completedTrip.startSoc, out.completedTrip.endSoc, out.completedTrip.regenPct,
                    out.completedTrip.meta.elevGainM != null ? out.completedTrip.meta.elevGainM : "-",
                    out.completedTrip.meta.elevLossM != null ? out.completedTrip.meta.elevLossM : "-",
                    out.completedTrip.meta.driveMode));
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
    private static String resolveCurrentZoneName(Context context, Double lat, Double lon) {
        CarConfigStore cfg = CarConfigStore.of(context);
        List<CarConfigStore.TrustedZone> zones = cfg.trustedZones();
        if (zones.isEmpty()) return "";
        if (lat == null || lon == null || !SolarTimes.isValidCoordinate(lat, lon)) {
            return null;
        }
        return matchAnyZone(lat, lon, zones);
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
                        "", "", t.meta, t.guestDrive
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
        long latestId = Math.max(p.getLong(KEY_LATEST_TRIP_ID, 0L), rec.id);
        p.edit()
                .putString(KEY_TRIPS_JSON, serializeTripsJson(list))
                .putLong(KEY_NEXT_TRIP_ID, nextId)
                .putLong(KEY_LATEST_TRIP_ID, latestId)
                .apply();
    }

    private static synchronized void appendCharge(Context context, ChargeRecord rec, long nextId) {
        SharedPreferences p = prefsOf(context);
        List<ChargeRecord> list = parseChargesJson(p.getString(KEY_CHARGES_JSON, ""));
        list.add(rec);
        while (list.size() > MAX_RECORDS) {
            list.remove(0);
        }
        long latestId = Math.max(p.getLong(KEY_LATEST_CHARGE_ID, 0L), rec.id);
        p.edit()
                .putString(KEY_CHARGES_JSON, serializeChargesJson(list))
                .putLong(KEY_NEXT_CHARGE_ID, nextId)
                .putLong(KEY_LATEST_CHARGE_ID, latestId)
                .apply();
    }

    /** Returns the highest persisted trip ID (or 0 if none) in O(1) without parsing full history JSON. */
    public static synchronized long latestTripId(Context context) {
        if (context == null) return 0L;
        SharedPreferences p = prefsOf(context);
        if (p.contains(KEY_LATEST_TRIP_ID)) {
            return p.getLong(KEY_LATEST_TRIP_ID, 0L);
        }
        List<TripRecord> trips = parseTripsJson(p.getString(KEY_TRIPS_JSON, ""));
        long max = 0L;
        for (TripRecord t : trips) {
            if (t != null && t.id > max) max = t.id;
        }
        p.edit().putLong(KEY_LATEST_TRIP_ID, max).apply();
        return max;
    }

    /** Returns the highest persisted charging session ID (or 0 if none) in O(1) without parsing full history JSON. */
    public static synchronized long latestChargeId(Context context) {
        if (context == null) return 0L;
        SharedPreferences p = prefsOf(context);
        if (p.contains(KEY_LATEST_CHARGE_ID)) {
            return p.getLong(KEY_LATEST_CHARGE_ID, 0L);
        }
        List<ChargeRecord> charges = parseChargesJson(p.getString(KEY_CHARGES_JSON, ""));
        long max = 0L;
        for (ChargeRecord c : charges) {
            if (c != null && c.id > max) max = c.id;
        }
        p.edit().putLong(KEY_LATEST_CHARGE_ID, max).apply();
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

    private static Float optFloatObj(JsonObject o, String k) {
        if (!o.has(k) || !o.get(k).isJsonPrimitive()) return null;
        try {
            float v = o.get(k).getAsFloat();
            return Float.isNaN(v) || Float.isInfinite(v) ? null : v;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static Double optDoubleObj(JsonObject o, String k) {
        if (!o.has(k) || !o.get(k).isJsonPrimitive()) return null;
        try {
            double v = o.get(k).getAsDouble();
            return Double.isNaN(v) || Double.isInfinite(v) ? null : v;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static Integer optIntObj(JsonObject o, String k) {
        if (!o.has(k) || !o.get(k).isJsonPrimitive()) return null;
        try {
            return o.get(k).getAsInt();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static float round1(float v) {
        return Math.round(v * 10f) / 10f;
    }

    private static float round2(float v) {
        return Math.round(v * 100f) / 100f;
    }

    private static double round5(double v) {
        return Math.round(v * 100_000.0) / 100_000.0;
    }

    private static void compactWaypoints(List<double[]> pts, int maxPts) {
        if (pts.size() <= maxPts || maxPts < 2) return;
        List<double[]> kept = new ArrayList<>(maxPts);
        double step = (pts.size() - 1) / (double) (maxPts - 1);
        for (int i = 0; i < maxPts; i++) {
            int idx = Math.min(pts.size() - 1, (int) Math.round(i * step));
            kept.add(pts.get(idx));
        }
        pts.clear();
        pts.addAll(kept);
    }

    static String encodeCompactWaypoints(List<double[]> pts, int maxPts) {
        if (pts == null || pts.isEmpty()) return "";
        List<double[]> copy = new ArrayList<>(pts);
        compactWaypoints(copy, maxPts);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < copy.size(); i++) {
            if (i > 0) sb.append(';');
            sb.append(String.format(java.util.Locale.US, "%.4f,%.4f", copy.get(i)[0], copy.get(i)[1]));
        }
        return sb.toString();
    }
}
