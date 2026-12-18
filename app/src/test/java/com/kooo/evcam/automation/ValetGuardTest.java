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

    @Test
    public void geofenceLatchesAnchorRejectsBadFixesAndTriggersOnSustainedBreach() {
        ValetGuard.State s = new ValetGuard.State();
        double baseLat = 37.7749;
        double baseLon = -122.4194;

        // First good fix auto-latches anchor (no breach)
        ValetGuard.Actions a0 = ValetGuard.step(s,
                new ValetGuard.Input(1_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, true, false, false, false, false,
                        baseLat, baseLon, 8f, 500L),
                30, 5, true, 300);
        assertTrue(a0.anchorAutoLatched);
        assertFalse(a0.geofenceBreach);

        // ~400 m north (~0.0036 deg lat) with poor underground accuracy (90 m) -> IGNORED
        double farLat = baseLat + 0.0036;
        ValetGuard.Actions badAcc = ValetGuard.step(s,
                new ValetGuard.Input(10_000L, 15f, "D", Signal.DRIVE_MODE_COMFORT, true, false, false, false, false,
                        farLat, baseLon, 90f, 500L),
                30, 5, true, 300);
        assertFalse(badAcc.geofenceBreach);

        // ~400 m north with stale fix (45 s old) -> IGNORED
        ValetGuard.Actions stale = ValetGuard.step(s,
                new ValetGuard.Input(12_000L, 15f, "D", Signal.DRIVE_MODE_COMFORT, true, false, false, false, false,
                        farLat, baseLon, 10f, 45_000L),
                30, 5, true, 300);
        assertFalse(stale.geofenceBreach);

        // Good fix ~400 m north starts 5 s sustain timer -> not yet triggered
        ValetGuard.Actions b0 = ValetGuard.step(s,
                new ValetGuard.Input(20_000L, 20f, "D", Signal.DRIVE_MODE_COMFORT, true, false, false, false, false,
                        farLat, baseLon, 10f, 1_000L),
                30, 5, true, 300);
        assertFalse(b0.geofenceBreach);

        // 5.5 s later still ~400 m north -> TRIGGERS breach!
        ValetGuard.Actions b1 = ValetGuard.step(s,
                new ValetGuard.Input(25_500L, 20f, "D", Signal.DRIVE_MODE_COMFORT, true, false, false, false, false,
                        farLat, baseLon, 10f, 1_000L),
                30, 5, true, 300);
        assertTrue(b1.geofenceBreach);
        assertTrue(b1.geofenceDistanceM > 350 && b1.geofenceDistanceM < 450);

        // 10 s later at same distance -> within 60 s cooldown, does NOT spam
        ValetGuard.Actions b2 = ValetGuard.step(s,
                new ValetGuard.Input(35_500L, 20f, "D", Signal.DRIVE_MODE_COMFORT, true, false, false, false, false,
                        farLat, baseLon, 10f, 1_000L),
                30, 5, true, 300);
        assertFalse(b2.geofenceBreach);

        // Moves another +200 m farther (~600 m total) -> escalates immediately!
        double fartherLat = baseLat + 0.0055;
        ValetGuard.Actions b3 = ValetGuard.step(s,
                new ValetGuard.Input(40_000L, 25f, "D", Signal.DRIVE_MODE_COMFORT, true, false, false, false, false,
                        fartherLat, baseLon, 10f, 1_000L),
                30, 5, true, 300);
        assertTrue(b3.geofenceBreach);
        assertTrue(b3.geofenceDistanceM > 550);
    }

    @Test
    public void offlineSecurePausesWhenAnyClosureOpenOrSeatOccupiedAndWorksPostHandover() {
        ValetGuard.State s = new ValetGuard.State();
        // Valet armed AFTER handover while car is already parked in P with side door open
        ValetGuard.Actions d0 = ValetGuard.step(s,
                new ValetGuard.Input(10_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, false, false, false, true),
                30, 5, true);
        assertFalse(d0.triggerOfflineSecure);
        ValetGuard.Actions d6 = ValetGuard.step(s,
                new ValetGuard.Input(10_000L + 360_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, false, false, false, true),
                30, 5, true);
        assertFalse(d6.triggerOfflineSecure);

        // Trunk open also blocks auto-secure
        ValetGuard.Actions t6 = ValetGuard.step(s,
                new ValetGuard.Input(10_000L + 720_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, false, true, false, false),
                30, 5, true);
        assertFalse(t6.triggerOfflineSecure);

        // Passenger/rear seat occupied also blocks auto-secure
        ValetGuard.Actions p6 = ValetGuard.step(s,
                new ValetGuard.Input(10_000L + 1_080_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, true, false, false, false),
                30, 5, true);
        assertFalse(p6.triggerOfflineSecure);

        // Once all doors shut and all seats empty (even with zero prior drive), fresh 5m timer starts
        long cleanStart = 2_000_000L;
        assertFalse(ValetGuard.step(s,
                new ValetGuard.Input(cleanStart, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, false, false, false, false),
                30, 5, true).triggerOfflineSecure);
        assertFalse(ValetGuard.step(s,
                new ValetGuard.Input(cleanStart + 299_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, false, false, false, false),
                30, 5, true).triggerOfflineSecure);
        assertTrue(ValetGuard.step(s,
                new ValetGuard.Input(cleanStart + 300_000L, 0f, "P", Signal.DRIVE_MODE_COMFORT, false, false, false, false, false),
                30, 5, true).triggerOfflineSecure);
    }
}
