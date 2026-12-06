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
}
