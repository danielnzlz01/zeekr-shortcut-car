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
        // Hot cabin (30°C >= 25) with Auto vent preference (0) -> Zeekr native Auto; passenger empty -> only driver
        ReadyToDrive.ComfortPlan hotSolo = ReadyToDrive.evaluateComfort(
                true, false, 30f, 28f,
                true, 25, true, 14, true,
                false, false, false);
        assertTrue(hotSolo.hasAnyAction());
        assertEquals(com.kooo.evcam.button.CarMoves.SEAT_VENT_AUTO, hotSolo.driverVentLevel);
        assertEquals(0, hotSolo.passengerVentLevel);
        assertEquals(0, hotSolo.driverHeatLevel);
        assertEquals(0, hotSolo.steerHeatLevel);

        // Warm cabin (26°C >= 25) with passenger -> native Auto for both occupied front seats
        ReadyToDrive.ComfortPlan warmTwo = ReadyToDrive.evaluateComfort(
                true, false, 26f, 24f,
                true, 25, true, 14, true,
                true, true, false);
        assertEquals(com.kooo.evcam.button.CarMoves.SEAT_VENT_AUTO, warmTwo.driverVentLevel);
        assertEquals(com.kooo.evcam.button.CarMoves.SEAT_VENT_AUTO, warmTwo.passengerVentLevel);

        // Toggle OFF -> no action
        ReadyToDrive.ComfortPlan off = ReadyToDrive.evaluateComfort(
                true, false, 32f, 32f,
                false, 25, true, 14, true,
                true, false, false);
        assertFalse(off.hasAnyAction());
    }

    @Test
    public void smartSeatAndSteerHeatRespectsOccupancyAndIndependentToggles() {
        // Cold (9°C <= 14-4) with Auto seat heat (0) -> Zeekr native Auto on occupied seats, Level 3 on steering wheel
        ReadyToDrive.ComfortPlan cold = ReadyToDrive.evaluateComfort(
                true, false, 9f, 8f,
                true, 25, true, 14, true,
                true, true, false);
        assertEquals(com.kooo.evcam.button.CarMoves.SEAT_HEAT_AUTO, cold.driverHeatLevel);
        assertEquals(com.kooo.evcam.button.CarMoves.SEAT_HEAT_AUTO, cold.passengerHeatLevel);
        assertEquals(com.kooo.evcam.button.CarMoves.SEAT_HEAT_AUTO, cold.rearLeftHeatLevel);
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

    @Test
    public void granularSeatMasksAndFixedLevelsAreRespected() {
        // Driver-only vent at fixed Level 1 even when cabin is 32°C and passenger is occupied
        ReadyToDrive.ComfortPlan drvOnlyL1 = ReadyToDrive.evaluateComfort(
                true, false, 32f, 30f,
                true, 25, CarConfigStore.SEAT_DRIVER, 1,
                false, 14, CarConfigStore.DEFAULT_SEAT_HEAT_SEATS, 0,
                false, 0,
                true, true, true);
        assertEquals(1, drvOnlyL1.driverVentLevel);
        assertEquals(0, drvOnlyL1.passengerVentLevel);

        // Passenger-only vent at fixed Level 3: skips when empty, activates when occupied
        ReadyToDrive.ComfortPlan pasEmpty = ReadyToDrive.evaluateComfort(
                true, false, 26f, 26f,
                true, 25, CarConfigStore.SEAT_PASSENGER, 3,
                false, 14, CarConfigStore.DEFAULT_SEAT_HEAT_SEATS, 0,
                false, 0,
                false, false, false);
        assertFalse(pasEmpty.hasAnyAction());

        ReadyToDrive.ComfortPlan pasOcc = ReadyToDrive.evaluateComfort(
                true, false, 26f, 26f,
                true, 25, CarConfigStore.SEAT_PASSENGER, 3,
                false, 14, CarConfigStore.DEFAULT_SEAT_HEAT_SEATS, 0,
                false, 0,
                true, false, false);
        assertEquals(0, pasOcc.driverVentLevel);
        assertEquals(3, pasOcc.passengerVentLevel);

        // Heat: Driver + Rear only at fixed L1, Steer at fixed L3 when cold (12°C)
        ReadyToDrive.ComfortPlan mixedCold = ReadyToDrive.evaluateComfort(
                true, false, 12f, 12f,
                false, 25, CarConfigStore.DEFAULT_SEAT_VENT_SEATS, 0,
                true, 14, CarConfigStore.SEAT_DRIVER | CarConfigStore.SEAT_REAR, 1,
                true, 3,
                true, true, false);
        assertEquals(1, mixedCold.driverHeatLevel);
        assertEquals(0, mixedCold.passengerHeatLevel);
        assertEquals(1, mixedCold.rearLeftHeatLevel);
        assertEquals(0, mixedCold.rearRightHeatLevel);
        assertEquals(3, mixedCold.steerHeatLevel);

        // Sanitize seat mask never drops to 0
        assertEquals(CarConfigStore.DEFAULT_SEAT_VENT_SEATS,
                CarConfigStore.sanitizeSeatMask(0, CarConfigStore.SEAT_DRIVER | CarConfigStore.SEAT_PASSENGER,
                        CarConfigStore.DEFAULT_SEAT_VENT_SEATS));
        assertEquals(CarConfigStore.SEAT_PASSENGER,
                CarConfigStore.sanitizeSeatMask(CarConfigStore.SEAT_PASSENGER | CarConfigStore.SEAT_REAR,
                        CarConfigStore.SEAT_DRIVER | CarConfigStore.SEAT_PASSENGER,
                        CarConfigStore.DEFAULT_SEAT_VENT_SEATS));
    }
}
