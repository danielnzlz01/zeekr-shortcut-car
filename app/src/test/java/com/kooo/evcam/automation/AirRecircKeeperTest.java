/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.kooo.evcam.button.CarMoves;

import org.junit.Test;

public class AirRecircKeeperTest {

    @Test
    public void restoresInnerOnceWhenAcTurnsOffAfterInnerRecircAndNeverFightsManualOutside() {
        AirRecircKeeper.StateMachine sm = new AirRecircKeeper.StateMachine();

        // A/C is ON with Inner Recirculation
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, true, CarMoves.CIRCULATION_INNER, 1_000L));
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, true, CarMoves.CIRCULATION_INNER, 3_000L));

        // User turns A/C OFF -> enters restore window, waits RESTORE_DELAY_MS
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, false, CarMoves.CIRCULATION_OUTER, 4_000L));
        assertTrue(sm.inRestoreWindow());

        // Still before 1500ms delay -> does not fire yet
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, false, CarMoves.CIRCULATION_OUTER, 5_000L));

        // After 1500ms delay and firmware flipped to OUTER -> restores INNER once and immediately disarms!
        assertEquals(AirRecircKeeper.Action.RESTORE_INNER,
                sm.step(true, true, false, CarMoves.CIRCULATION_OUTER, 5_600L));
        assertFalse(sm.inRestoreWindow());

        // User manually switches to OUTSIDE air later while A/C stays OFF -> NEVER fights!
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, false, CarMoves.CIRCULATION_OUTER, 10_000L));
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, false, CarMoves.CIRCULATION_OUTER, 20_000L));
    }

    @Test
    public void doesNotRestoreIfUserWasUsingOutsideAirWhileAcWasOn() {
        AirRecircKeeper.StateMachine sm = new AirRecircKeeper.StateMachine();

        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, true, CarMoves.CIRCULATION_OUTER, 1_000L));
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, false, CarMoves.CIRCULATION_OUTER, 3_000L));
        assertFalse(sm.inRestoreWindow());
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, false, CarMoves.CIRCULATION_OUTER, 5_000L));
    }

    @Test
    public void disarmsWhenWindowExpiresOrDisabledOrParked() {
        AirRecircKeeper.StateMachine sm = new AirRecircKeeper.StateMachine();

        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, true, CarMoves.CIRCULATION_INNER, 1_000L));
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, false, CarMoves.CIRCULATION_INNER, 2_000L));
        assertTrue(sm.inRestoreWindow());
        // Still INNER during window -> no write
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, false, CarMoves.CIRCULATION_INNER, 4_000L));
        // Window expires (> 6500 ms) -> disarms; manual switch later is ignored
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, false, CarMoves.CIRCULATION_OUTER, 9_000L));
        assertFalse(sm.inRestoreWindow());

        // Disabled resets state cleanly
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(true, true, true, CarMoves.CIRCULATION_INNER, 10_000L));
        assertEquals(AirRecircKeeper.Action.NONE, sm.step(false, true, false, CarMoves.CIRCULATION_OUTER, 12_000L));
        assertFalse(sm.inRestoreWindow());
    }

    @Test
    public void rearmsCleanlyOnNextAcOnOffCycle() {
        AirRecircKeeper.StateMachine sm = new AirRecircKeeper.StateMachine();

        // Cycle 1
        sm.step(true, true, true, CarMoves.CIRCULATION_INNER, 1_000L);
        sm.step(true, true, false, CarMoves.CIRCULATION_OUTER, 2_000L);
        assertEquals(AirRecircKeeper.Action.RESTORE_INNER,
                sm.step(true, true, false, CarMoves.CIRCULATION_OUTER, 4_000L));

        // Cycle 2: A/C turns back ON (keeping Inner), then OFF again -> restores once again!
        sm.step(true, true, true, CarMoves.CIRCULATION_INNER, 10_000L);
        sm.step(true, true, false, CarMoves.CIRCULATION_AUTO, 12_000L);
        assertEquals(AirRecircKeeper.Action.RESTORE_INNER,
                sm.step(true, true, false, CarMoves.CIRCULATION_AUTO, 14_000L));
    }
}
