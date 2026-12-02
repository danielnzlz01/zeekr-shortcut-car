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
}
