/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.kooo.evcam.telemetry.Signal;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public class TripChargeRecorderTest {

    @Test
    public void recordsTripWithDistanceRegenRatioAndZones() {
        TripChargeRecorder.Engine eng = new TripChargeRecorder.Engine(1L, 1L);

        // Start driving from Home
        TripChargeRecorder.StepOutcome s1 = eng.step(new TripChargeRecorder.Sample(
                1000L, "D", 15f, 5000.0f, 80f, 400f, Signal.POWER_FLOW_DRIVE, 22f, 25f, false, "Home"));
        assertNull(s1.completedTrip);
        assertTrue(eng.isInTrip());

        // Mid-trip driving + regen ticks
        eng.step(new TripChargeRecorder.Sample(
                1300L, "D", 60f, 5005.0f, 78f, 390f, Signal.POWER_FLOW_DRIVE, 24f, 26f, false, ""));
        eng.step(new TripChargeRecorder.Sample(
                1600L, "D", 40f, 5010.0f, 77f, 385f, Signal.POWER_FLOW_REGEN, 24f, 26f, false, ""));
        eng.step(new TripChargeRecorder.Sample(
                1900L, "D", 80f, 5012.5f, 75f, 375f, Signal.POWER_FLOW_DRIVE, 22f, 27f, false, "Work"));

        // Shift to P -> waits 20s settle before closing trip
        TripChargeRecorder.StepOutcome p1 = eng.step(new TripChargeRecorder.Sample(
                1910L, "P", 0f, 5012.5f, 75f, 375f, Signal.POWER_FLOW_IDLE, 22f, 27f, false, "Work"));
        assertNull(p1.completedTrip);
        assertTrue(eng.isInTrip());

        // 25s later in P -> trip completes!
        TripChargeRecorder.StepOutcome p2 = eng.step(new TripChargeRecorder.Sample(
                1935L, "P", 0f, 5012.5f, 75f, 375f, Signal.POWER_FLOW_IDLE, 22f, 27f, false, "Work"));
        assertFalse(eng.isInTrip());
        assertNotNull(p2.completedTrip);
        TripChargeRecorder.TripRecord tr = p2.completedTrip;
        assertEquals(1L, tr.id);
        assertEquals(12.5f, tr.distKm, 0.05f);
        assertEquals(80, tr.startSoc);
        assertEquals(75, tr.endSoc);
        assertEquals(80, tr.maxSpeedKmh);
        assertEquals(25, tr.regenPct); // 1 regen out of 4 total drive+regen ticks
        assertEquals("Home", tr.startZone);
        assertEquals("Work", tr.endZone);
    }

    @Test
    public void ignoresMicroMovesAndZeroGainChargePortOpens() {
        TripChargeRecorder.Engine eng = new TripChargeRecorder.Engine(1L, 1L);

        // 10-second micro-move of 0.05 km -> discarded
        eng.step(new TripChargeRecorder.Sample(1000L, "D", 5f, 100.0f, 50f, 250f, Signal.POWER_FLOW_DRIVE, 20f, 20f, false, ""));
        TripChargeRecorder.StepOutcome out = eng.onParkOrSleep(1010L);
        assertNull(out.completedTrip);

        // Opening charge port without charging (0% gain) -> discarded
        eng.step(new TripChargeRecorder.Sample(2000L, "P", 0f, 100.05f, 50f, 250f, Signal.POWER_FLOW_IDLE, 20f, 20f, true, "Home"));
        assertTrue(eng.isInCharge());
        TripChargeRecorder.StepOutcome closed = eng.step(new TripChargeRecorder.Sample(
                2300L, "P", 0f, 100.05f, 50f, 250f, Signal.POWER_FLOW_IDLE, 20f, 20f, false, "Home"));
        assertFalse(eng.isInCharge());
        assertNull(closed.completedCharge);
    }

    @Test
    public void recordsChargeSessionAndSerializesIncrementalSyncJson() {
        TripChargeRecorder.Engine eng = new TripChargeRecorder.Engine(1L, 1L);

        // Plug in at Home at 30% -> charge to 80% -> unplug
        eng.step(new TripChargeRecorder.Sample(10_000L, "P", 0f, 5000f, 30f, 150f, Signal.POWER_FLOW_IDLE, 18f, 22f, true, "Home"));
        eng.step(new TripChargeRecorder.Sample(13_600L, "P", 0f, 5000f, 55f, 275f, Signal.POWER_FLOW_IDLE, 18f, 34f, true, "Home"));
        eng.step(new TripChargeRecorder.Sample(17_200L, "P", 0f, 5000f, 80f, 400f, Signal.POWER_FLOW_IDLE, 18f, 36f, true, "Home"));
        // Screen off does NOT end active charge session!
        assertNull(eng.onParkOrSleep(17_300L).completedCharge);
        assertTrue(eng.isInCharge());

        // Unplug (port closed) -> finalizes charge session
        TripChargeRecorder.StepOutcome done = eng.step(new TripChargeRecorder.Sample(
                17_400L, "P", 0f, 5000f, 80f, 400f, Signal.POWER_FLOW_IDLE, 18f, 33f, false, "Home"));
        assertNotNull(done.completedCharge);
        TripChargeRecorder.ChargeRecord cr = done.completedCharge;
        assertEquals(1L, cr.id);
        assertEquals(30, cr.startSoc);
        assertEquals(80, cr.endSoc);
        assertEquals(36f, cr.peakBattC, 0.1f);
        assertEquals("Home", cr.zoneName);

        // Incremental cursor filtering in buildSyncJsonFromLists
        TripChargeRecorder.ChargeRecord cr2 = new TripChargeRecorder.ChargeRecord(
                2L, 20_000L, 21_800L, 40, 75, 200, 375, 24f, 41f, "");
        String syncJson = TripChargeRecorder.buildSyncJsonFromLists(
                Collections.emptyList(), Arrays.asList(cr, cr2), 0L, 1L, 25);
        JsonObject root = JsonParser.parseString(syncJson).getAsJsonObject();
        assertEquals(2L, root.get("latestChargeId").getAsLong());
        JsonArray charges = root.getAsJsonArray("charges");
        assertEquals(1, charges.size());
        assertEquals(2L, charges.get(0).getAsJsonObject().get("id").getAsLong());
    }

    @Test
    public void leavingOrArrivingTrustedAreaDoesNotProduceSameToSameRoute() {
        // Case 1: Start inside Casa Suiza -> drive 48 km to unnamed location -> endZone MUST be ""
        TripChargeRecorder.Engine leaveEng = new TripChargeRecorder.Engine(1L, 1L);
        leaveEng.step(new TripChargeRecorder.Sample(
                1000L, "D", 10f, 5000.0f, 61f, 300f, Signal.POWER_FLOW_DRIVE, 16f, 22f, false, "Casa Suiza"));
        leaveEng.step(new TripChargeRecorder.Sample(
                2000L, "D", 90f, 5025.0f, 56f, 275f, Signal.POWER_FLOW_DRIVE, 16f, 23f, false, ""));
        leaveEng.step(new TripChargeRecorder.Sample(
                3900L, "D", 30f, 5048.0f, 51f, 250f, Signal.POWER_FLOW_REGEN, 16f, 24f, false, ""));
        TripChargeRecorder.StepOutcome leaveDone = leaveEng.onParkOrSleep(3940L);
        assertNotNull(leaveDone.completedTrip);
        assertEquals("Casa Suiza", leaveDone.completedTrip.startZone);
        assertEquals("", leaveDone.completedTrip.endZone);

        // Case 2: Start outside any zone -> arrive at Casa Suiza 20 min later -> startZone MUST stay ""
        TripChargeRecorder.Engine arriveEng = new TripChargeRecorder.Engine(2L, 1L);
        arriveEng.step(new TripChargeRecorder.Sample(
                10_000L, "D", 20f, 6000.0f, 74f, 360f, Signal.POWER_FLOW_DRIVE, 14f, 20f, false, ""));
        arriveEng.step(new TripChargeRecorder.Sample(
                11_100L, "D", 15f, 6008.0f, 72f, 350f, Signal.POWER_FLOW_REGEN, 14f, 21f, false, "Casa Suiza"));
        TripChargeRecorder.StepOutcome arriveDone = arriveEng.onParkOrSleep(11_140L);
        assertNotNull(arriveDone.completedTrip);
        assertEquals("", arriveDone.completedTrip.startZone);
        assertEquals("Casa Suiza", arriveDone.completedTrip.endZone);

        // Case 3: Initial GPS lock delayed 20s (< 0.5 km) captures startZone cleanly; arrival later does NOT
        TripChargeRecorder.Engine delayedGps = new TripChargeRecorder.Engine(3L, 1L);
        delayedGps.step(new TripChargeRecorder.Sample(
                20_000L, "D", 8f, 7000.0f, 80f, 400f, Signal.POWER_FLOW_DRIVE, 20f, 22f, false, null));
        delayedGps.step(new TripChargeRecorder.Sample(
                20_020L, "D", 15f, 7000.2f, 80f, 400f, Signal.POWER_FLOW_DRIVE, 20f, 22f, false, "Casa Suiza"));
        delayedGps.step(new TripChargeRecorder.Sample(
                20_600L, "D", 60f, 7007.0f, 78f, 390f, Signal.POWER_FLOW_DRIVE, 20f, 22f, false, ""));
        TripChargeRecorder.StepOutcome delayedDone = delayedGps.onParkOrSleep(20_620L);
        assertNotNull(delayedDone.completedTrip);
        assertEquals("Casa Suiza", delayedDone.completedTrip.startZone);
        assertEquals("", delayedDone.completedTrip.endZone);
    }

    @Test
    public void sanitizeStaleSameZoneTripsClearsIdenticalStartAndEndZonesOnly() {
        TripChargeRecorder.TripRecord polluted = new TripChargeRecorder.TripRecord(
                1L, 1000L, 3900L, 48.0f, 61, 51, 300, 250, 58f, 154, 41, 16f, "Casa Suiza", "Casa Suiza");
        TripChargeRecorder.TripRecord validTwoZone = new TripChargeRecorder.TripRecord(
                2L, 4000L, 5000L, 12.0f, 80, 75, 400, 375, 43f, 80, 30, 20f, "Casa Suiza", "Work");
        TripChargeRecorder.TripRecord validSingle = new TripChargeRecorder.TripRecord(
                3L, 6000L, 7000L, 7.0f, 75, 74, 375, 370, 25f, 60, 35, 21f, "Casa Suiza", "");

        java.util.List<TripChargeRecorder.TripRecord> cleaned = TripChargeRecorder.sanitizeStaleSameZoneTrips(
                Arrays.asList(polluted, validTwoZone, validSingle));
        assertEquals(3, cleaned.size());
        assertEquals("", cleaned.get(0).startZone);
        assertEquals("", cleaned.get(0).endZone);
        assertEquals("Casa Suiza", cleaned.get(1).startZone);
        assertEquals("Work", cleaned.get(1).endZone);
        assertEquals("Casa Suiza", cleaned.get(2).startZone);
        assertEquals("", cleaned.get(2).endZone);
    }

    @Test
    public void hasNewRecordsDetectsOnlyStrictlyNewerTripOrChargeIds() {
        assertFalse(TripChargeRecorder.hasNewRecords(0L, 0L, 0L, 0L));
        assertFalse(TripChargeRecorder.hasNewRecords(5L, 2L, 5L, 2L));
        assertFalse(TripChargeRecorder.hasNewRecords(5L, 2L, 4L, 1L));
        assertTrue(TripChargeRecorder.hasNewRecords(5L, 2L, 6L, 2L));
        assertTrue(TripChargeRecorder.hasNewRecords(5L, 2L, 5L, 3L));
        assertTrue(TripChargeRecorder.hasNewRecords(0L, 0L, 1L, 0L));
    }

    @Test
    public void capturesRichEnergyTelemetryAndRoundTripsJson() {
        TripChargeRecorder.Engine eng = new TripChargeRecorder.Engine(10L, 1L);

        // Start in city traffic (idle + low speed), Comfort mode, HVAC ON 21C, alt 2240m
        eng.step(new TripChargeRecorder.Sample(
                1000L, "D", 0f, 1000.0f, 80.5f, 400f, Signal.POWER_FLOW_IDLE, 26f, 24f, false, "Casa Suiza",
                19.4326, -99.1332, 2240.0, 27.0f, Signal.DRIVE_MODE_COMFORT, 0f, 10f, 0, true, 21.0f, Signal.DAY));
        // 20s idle at red light + small 2m GPS alt jitter (must be ignored by 5m deadband!)
        eng.step(new TripChargeRecorder.Sample(
                1020L, "D", 1f, 1000.0f, 80.4f, 400f, Signal.POWER_FLOW_IDLE, 26f, 24f, false, "Casa Suiza",
                19.4327, -99.1333, 2242.0, 25.0f, Signal.DRIVE_MODE_COMFORT, 0f, 10f, 0, true, 21.0f, Signal.DAY));
        // Climb 40m at 30 km/h (city bucket, 2 km)
        eng.step(new TripChargeRecorder.Sample(
                1260L, "D", 30f, 1002.0f, 79.8f, 396f, Signal.POWER_FLOW_DRIVE, 25f, 25f, false, "",
                19.4400, -99.1400, 2280.0, 22.0f, Signal.DRIVE_MODE_SPORT, 35f, 0f, 50, true, 21.0f, Signal.DAY));
        // Highway segment 100 km/h (8 km) climbing another 30m in Sport mode
        eng.step(new TripChargeRecorder.Sample(
                1548L, "D", 100f, 1010.0f, 77.2f, 380f, Signal.POWER_FLOW_DRIVE, 23f, 27f, false, "",
                19.4600, -99.1800, 2310.0, 21.0f, Signal.DRIVE_MODE_SPORT, 45f, 0f, 100, true, 21.0f, Signal.NIGHT));
        // Descent 25m at 60 km/h (arterial bucket, 2 km) with regen (no friction brake)
        eng.step(new TripChargeRecorder.Sample(
                1668L, "D", 60f, 1012.0f, 77.4f, 381f, Signal.POWER_FLOW_REGEN, 22f, 27f, false, "Work",
                19.4700, -99.1900, 2285.0, 21.0f, Signal.DRIVE_MODE_SPORT, 0f, 0f, 100, false, null, Signal.NIGHT));

        TripChargeRecorder.StepOutcome done = eng.onParkOrSleep(1680L);
        assertNotNull(done.completedTrip);
        TripChargeRecorder.TripRecord tr = done.completedTrip;

        assertEquals(12.0f, tr.distKm, 0.05f);
        assertEquals(80.5f, tr.meta.startSocF, 0.05f);
        assertEquals(77.4f, tr.meta.endSocF, 0.05f);
        assertEquals(19.4326, tr.meta.startLat, 0.0002);
        assertEquals(19.4700, tr.meta.endLat, 0.0002);
        assertEquals(Integer.valueOf(70), tr.meta.elevGainM); // +40 + +30 (2m jitter ignored)
        assertEquals(Integer.valueOf(25), tr.meta.elevLossM);
        assertTrue(tr.meta.sumDistV2 > 80_000f); // 8km * 100^2 = 80,000 + city/arterial
        assertEquals(2.0f, tr.meta.cityDistKm, 0.1f);
        assertEquals(2.0f, tr.meta.arterialDistKm, 0.1f);
        assertEquals(8.0f, tr.meta.highwayDistKm, 0.1f);
        assertEquals(Integer.valueOf(20), tr.meta.idleSec);
        assertEquals("sport", tr.meta.driveMode);
        assertEquals(Integer.valueOf(100), tr.meta.sportPct); // ~12 km Sport vs ~0.006 km Comfort red-light crawl
        assertEquals(Integer.valueOf(0), tr.meta.standardPct);
        assertEquals(Integer.valueOf(73), tr.meta.hvacOnPct); // 80s ON (20+30+30) out of 110s clamped dtSec
        assertEquals(21.0f, tr.meta.avgHvacSetC, 0.05f);
        assertEquals(Integer.valueOf(40), tr.meta.nightPct); // 2 of 5 ticks NIGHT
        assertFalse(tr.meta.routePts.isEmpty());

        // Round-trip through JSON
        TripChargeRecorder.TripRecord parsed = TripChargeRecorder.TripRecord.fromJson(tr.toJson());
        assertNotNull(parsed);
        assertEquals(tr.meta.elevGainM, parsed.meta.elevGainM);
        assertEquals(tr.meta.elevLossM, parsed.meta.elevLossM);
        assertEquals("sport", parsed.meta.driveMode);
        assertEquals(tr.meta.sportPct, parsed.meta.sportPct);
        assertNull(parsed.meta.standardPct); // 0% omitted from JSON for compactness
        assertEquals(tr.meta.hvacOnPct, parsed.meta.hvacOnPct);
        assertEquals(tr.meta.startSocF, parsed.meta.startSocF, 0.05f);
        assertEquals(tr.meta.endSocF, parsed.meta.endSocF, 0.05f);
        assertEquals(tr.meta.routePts, parsed.meta.routePts);
    }

    @Test
    public void distanceWeightedModesAndTimeWeightedHvacSurviveTrafficIdle() {
        TripChargeRecorder.Engine eng = new TripChargeRecorder.Engine(20L, 1L);

        // Start in Comfort, 10 rapid 2s ticks while stopped at a red light (0 km moved, 20s total, HVAC OFF)
        eng.step(new TripChargeRecorder.Sample(
                1000L, "D", 0f, 2000.0f, 70f, 350f, Signal.POWER_FLOW_IDLE, 22f, 25f, false, "",
                null, null, null, 23f, Signal.DRIVE_MODE_COMFORT, 0f, 10f, 0, false, null, Signal.DAY));
        for (int i = 1; i <= 10; i++) {
            eng.step(new TripChargeRecorder.Sample(
                    1000L + i * 2L, "D", 0f, 2000.0f, 70f, 350f, Signal.POWER_FLOW_IDLE, 22f, 25f, false, "",
                    null, null, null, 23f, Signal.DRIVE_MODE_COMFORT, 0f, 10f, 0, false, null, Signal.DAY));
        }
        // Drive 4 km in Comfort (20s step, HVAC OFF -> 40s OFF total)
        eng.step(new TripChargeRecorder.Sample(
                1040L, "D", 48f, 2004.0f, 69f, 345f, Signal.POWER_FLOW_DRIVE, 22f, 25f, false, "",
                null, null, null, 23f, Signal.DRIVE_MODE_COMFORT, 20f, 0f, 0, false, null, Signal.DAY));
        // Switch to Sport for 12 km highway (2 x 30s steps = 60s ON)
        eng.step(new TripChargeRecorder.Sample(
                1070L, "D", 108f, 2010.0f, 67f, 335f, Signal.POWER_FLOW_DRIVE, 22f, 27f, false, "",
                null, null, null, 21f, Signal.DRIVE_MODE_SPORT, 40f, 0f, 0, true, 21f, Signal.DAY));
        eng.step(new TripChargeRecorder.Sample(
                1100L, "D", 108f, 2016.0f, 65f, 325f, Signal.POWER_FLOW_DRIVE, 22f, 27f, false, "",
                null, null, null, 21f, Signal.DRIVE_MODE_SPORT, 40f, 0f, 0, true, 21f, Signal.DAY));
        // Switch to Standard for 4 km (20s step, HVAC ON -> 80s ON total out of 120s)
        eng.step(new TripChargeRecorder.Sample(
                1120L, "D", 72f, 2020.0f, 64f, 320f, Signal.POWER_FLOW_DRIVE, 22f, 27f, false, "",
                null, null, null, 21f, Signal.DRIVE_MODE_STANDARD, 25f, 0f, 0, true, 21f, Signal.DAY));

        TripChargeRecorder.StepOutcome done = eng.onParkOrSleep(1140L);
        assertNotNull(done.completedTrip);
        TripChargeRecorder.TripRecord tr = done.completedTrip;

        // Distance breakdown: 4 km Comfort (20%), 12 km Sport (60%), 4 km Standard (20%)
        // Even though Comfort had 12 ticks vs 2 Sport ticks, Sport dominates by distance!
        assertEquals("sport", tr.meta.driveMode);
        assertEquals(Integer.valueOf(60), tr.meta.sportPct);
        assertEquals(Integer.valueOf(20), tr.meta.standardPct);

        // Time breakdown for HVAC: 40s OFF + 80s ON = 67% ON (tick-weighted would have reported 3/15 = 20%!)
        assertEquals(Integer.valueOf(67), tr.meta.hvacOnPct);

        // Non-zero standardPct & sportPct round-trip through JSON
        TripChargeRecorder.TripRecord parsed = TripChargeRecorder.TripRecord.fromJson(tr.toJson());
        assertNotNull(parsed);
        assertEquals(Integer.valueOf(60), parsed.meta.sportPct);
        assertEquals(Integer.valueOf(20), parsed.meta.standardPct);
        assertEquals(Integer.valueOf(67), parsed.meta.hvacOnPct);
    }
}
