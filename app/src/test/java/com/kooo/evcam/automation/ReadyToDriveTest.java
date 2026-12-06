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

import com.kooo.evcam.telemetry.Signal;

import org.junit.Test;

public class ReadyToDriveTest {

    @Test
    public void appliesComfortOncePerTripWhenEnabledAndNotAlreadyComfort() {
        ReadyToDrive.Plan p1 = ReadyToDrive.evaluate(
                true, true, false, Signal.DRIVE_MODE_STANDARD, false, 0f, false);
        assertTrue(p1.applyComfort);
        assertNull(p1.climateHandoffTempC);

        // Once applied this trip, never fights a manual switch to Sport!
        ReadyToDrive.Plan p2 = ReadyToDrive.evaluate(
                true, true, true, Signal.DRIVE_MODE_SPORT, false, 0f, false);
        assertFalse(p2.applyComfort);

        // Already Comfort -> no redundant write
        ReadyToDrive.Plan p3 = ReadyToDrive.evaluate(
                true, true, false, Signal.DRIVE_MODE_COMFORT, false, 0f, false);
        assertFalse(p3.applyComfort);
    }

    @Test
    public void appliesClimateHandoffWhenActiveAndAwake() {
        ReadyToDrive.Plan p = ReadyToDrive.evaluate(
                true, false, false, Signal.DRIVE_MODE_STANDARD, true, 21.5f, false);
        assertFalse(p.applyComfort);
        assertNotNull(p.climateHandoffTempC);
        assertEquals(21.5f, p.climateHandoffTempC, 0.01f);

        // Parked/asleep -> waits until driver enters
        ReadyToDrive.Plan asleep = ReadyToDrive.evaluate(
                false, true, false, Signal.DRIVE_MODE_STANDARD, true, 21.5f, false);
        assertFalse(asleep.applyComfort);
        assertNull(asleep.climateHandoffTempC);
    }

    @Test
    public void valetForcesComfortEvenIfOwnerDefaultComfortIsOff() {
        ReadyToDrive.Plan p = ReadyToDrive.evaluate(
                true, false, false, Signal.DRIVE_MODE_SPORT, false, 0f, true);
        assertTrue(p.applyComfort);
    }

    @Test
    public void smartSeatVentRespectsToggleThresholdAndPassengerOccupancy() {
        // Hot cabin (30°C >= 25+4) -> Level 3; passenger empty -> only driver ventilated
        ReadyToDrive.ComfortPlan hotSolo = ReadyToDrive.evaluateComfort(
                true, false, 30f, 28f,
                true, 25, true, 14, true,
                false, false, false);
        assertEquals(3, hotSolo.driverVentLevel);
        assertEquals(0, hotSolo.passengerVentLevel);
        assertEquals(0, hotSolo.driverHeatLevel);
        assertEquals(0, hotSolo.steerHeatLevel);

        // Warm cabin (26°C >= 25) with passenger -> Level 2 for both
        ReadyToDrive.ComfortPlan warmTwo = ReadyToDrive.evaluateComfort(
                true, false, 26f, 24f,
                true, 25, true, 14, true,
                true, true, false);
        assertEquals(2, warmTwo.driverVentLevel);
        assertEquals(2, warmTwo.passengerVentLevel);

        // Toggle OFF -> no action
        ReadyToDrive.ComfortPlan off = ReadyToDrive.evaluateComfort(
                true, false, 32f, 32f,
                false, 25, true, 14, true,
                true, false, false);
        assertFalse(off.hasAnyAction());
    }

    @Test
    public void smartSeatAndSteerHeatRespectsOccupancyAndIndependentToggles() {
        // Cold (9°C <= 14-4) with passenger + rear-left occupied -> Level 3 on occupied seats + steering wheel
        ReadyToDrive.ComfortPlan cold = ReadyToDrive.evaluateComfort(
                true, false, 9f, 8f,
                true, 25, true, 14, true,
                true, true, false);
        assertEquals(3, cold.driverHeatLevel);
        assertEquals(3, cold.passengerHeatLevel);
        assertEquals(3, cold.rearLeftHeatLevel);
        assertEquals(0, cold.rearRightHeatLevel);
        assertEquals(3, cold.steerHeatLevel);
        assertEquals(0, cold.driverVentLevel);

        // Only steering wheel heat enabled, seat heat OFF -> only steer heat turns on
        ReadyToDrive.ComfortPlan steerOnly = ReadyToDrive.evaluateComfort(
                true, false, 12f, 12f,
                false, 25, false, 14, true,
                true, true, true);
        assertEquals(0, steerOnly.driverHeatLevel);
        assertEquals(2, steerOnly.steerHeatLevel);

        // Already applied this trip -> never re-triggers
        ReadyToDrive.ComfortPlan already = ReadyToDrive.evaluateComfort(
                true, true, 5f, 5f,
                true, 25, true, 14, true,
                true, true, true);
        assertFalse(already.hasAnyAction());
    }

    @Test
    public void driverMassageTimerRespectsDelayAndToggle() {
        assertFalse(ReadyToDrive.evaluateMassageDue(true, false, false, 0, 0L, 5_000L));
        assertTrue(ReadyToDrive.evaluateMassageDue(true, true, false, 0, 0L, 5_000L));
        assertFalse(ReadyToDrive.evaluateMassageDue(true, true, false, 20, 10_000L, 10_000L + 19 * 60_000L));
        assertTrue(ReadyToDrive.evaluateMassageDue(true, true, false, 20, 10_000L, 10_000L + 20 * 60_000L));
        assertFalse(ReadyToDrive.evaluateMassageDue(true, true, true, 20, 10_000L, 10_000L + 30 * 60_000L));
    }
}
