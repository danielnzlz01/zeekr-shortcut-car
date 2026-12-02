/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.kooo.evcam.telemetry.Signal;

import org.junit.Test;

public class ValetGuardTest {

    @Test
    public void speedViolationRequiresSustained3SecondsAndEnforcesCooldown() {
        ValetGuard.State s = new ValetGuard.State();
        // t=0: 35 km/h starts timer (limit 30)
        ValetGuard.Actions a0 = ValetGuard.step(s,
                new ValetGuard.Input(1000L, 35f, "D", Signal.DRIVE_MODE_COMFORT, true, false, false, false, false),
                30, 5, true);
        assertFalse(a0.speedViolation);

        // t=+3.1s: fires!
        ValetGuard.Actions a1 = ValetGuard.step(s,
                new ValetGuard.Input(4100L, 38f, "D", Signal.DRIVE_MODE_COMFORT, true, false, false, false, false),
                30, 5, true);
        assertTrue(a1.speedViolation);

        // t=+10s: within 30s cooldown -> does NOT spam
        ValetGuard.Actions a2 = ValetGuard.step(s,
                new ValetGuard.Input(14000L, 42f, "D", Signal.DRIVE_MODE_COMFORT, true, false, false, false, false),
                30, 5, true);
        assertFalse(a2.speedViolation);
    }

    @Test
    public void trunkFrunkAndExtraSeatTriggerCleanlyWithBounceFilter() {
        ValetGuard.State s = new ValetGuard.State();
        // Rising edge trunk open
        ValetGuard.Actions a1 = ValetGuard.step(s,
                new ValetGuard.Input(1000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, false, true, false, false),
                30, 5, true);
        assertTrue(a1.trunkOpened);
        assertFalse(a1.frunkOpened);

        // Still open -> does not re-fire
        ValetGuard.Actions a2 = ValetGuard.step(s,
                new ValetGuard.Input(25_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, false, true, false, false),
                30, 5, true);
        assertFalse(a2.trunkOpened);

        // Seat occupied bounce (<2s) ignored, >=2s triggers
        ValetGuard.Actions s1 = ValetGuard.step(s,
                new ValetGuard.Input(30_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, true, true, false, false, false),
                30, 5, true);
        assertFalse(s1.extraSeatViolation);
        ValetGuard.Actions s2 = ValetGuard.step(s,
                new ValetGuard.Input(32_500L, 0f, "P", Signal.DRIVE_MODE_COMFORT, true, true, false, false, false),
                30, 5, true);
        assertTrue(s2.extraSeatViolation);
    }

    @Test
    public void enforcesComfortAndTriggersOfflineSecureAfterIdleMinutes() {
        ValetGuard.State s = new ValetGuard.State();
        // Valet switches to Sport -> reverted
        ValetGuard.Actions a0 = ValetGuard.step(s,
                new ValetGuard.Input(10_000L, 15f, "D", Signal.DRIVE_MODE_SPORT, true, false, false, false, false),
                30, 5, true);
        assertTrue(a0.enforceComfort);

        // Valet parks in P and leaves driver seat at t=60_000ms
        ValetGuard.Actions p0 = ValetGuard.step(s,
                new ValetGuard.Input(60_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, false, false, false, false),
                30, 5, true);
        assertFalse(p0.triggerOfflineSecure);

        // After 4 min -> not yet
        ValetGuard.Actions p4 = ValetGuard.step(s,
                new ValetGuard.Input(60_000L + 240_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, false, false, false, false),
                30, 5, true);
        assertFalse(p4.triggerOfflineSecure);

        // After 5 min -> triggers offline auto-close + lock + arm Sentry!
        ValetGuard.Actions p5 = ValetGuard.step(s,
                new ValetGuard.Input(60_000L + 300_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, false, false, false, false),
                30, 5, true);
        assertTrue(p5.triggerOfflineSecure);

        // Does not re-trigger for the same stop
        ValetGuard.Actions p6 = ValetGuard.step(s,
                new ValetGuard.Input(60_000L + 360_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, false, false, false, false),
                30, 5, true);
        assertFalse(p6.triggerOfflineSecure);
    }
}
