/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.zeekr;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ReverseHudTriggerTest {

    @Test
    public void isReverseGearMatchesCaseInsensitively() {
        assertTrue(ReverseHudTrigger.isReverseGear("R"));
        assertTrue(ReverseHudTrigger.isReverseGear("r"));
        assertTrue(ReverseHudTrigger.isReverseGear(" R "));
        assertFalse(ReverseHudTrigger.isReverseGear("D"));
        assertFalse(ReverseHudTrigger.isReverseGear("P"));
        assertFalse(ReverseHudTrigger.isReverseGear("N"));
        assertFalse(ReverseHudTrigger.isReverseGear(""));
        assertFalse(ReverseHudTrigger.isReverseGear(null));
    }

    @Test
    public void showsInReverseAndFadesOutSmoothlyWhenShiftingOut() {
        ReverseHudTrigger trigger = new ReverseHudTrigger();

        ReverseHudTrigger.Result idle = trigger.update(1000L, false, true);
        assertFalse(idle.shown);
        assertEquals(0L, idle.fadeMs);
        assertEquals(0L, idle.wakeAt);

        // Shift into R -> immediately shown, no fade
        ReverseHudTrigger.Result inR = trigger.update(2000L, true, true);
        assertTrue(inR.shown);
        assertEquals(0L, inR.fadeMs);
        assertEquals(0L, inR.wakeAt);

        // Shift out of R with allowFade=true -> starts smooth fade-out
        ReverseHudTrigger.Result fadeStart = trigger.update(5000L, false, true);
        assertTrue(fadeStart.shown);
        assertEquals(SideViewTrigger.FADE_MS, fadeStart.fadeMs);
        assertEquals(5000L + SideViewTrigger.FADE_MS, fadeStart.wakeAt);

        // Mid-fade -> still shown with remaining fade duration
        ReverseHudTrigger.Result midFade = trigger.update(5000L + 100L, false, true);
        assertTrue(midFade.shown);
        assertEquals(SideViewTrigger.FADE_MS - 100L, midFade.fadeMs);

        // Fade complete -> hidden
        ReverseHudTrigger.Result done = trigger.update(5000L + SideViewTrigger.FADE_MS, false, true);
        assertFalse(done.shown);
        assertEquals(0L, done.fadeMs);
        assertEquals(0L, done.wakeAt);
    }

    @Test
    public void reEnteringReverseDuringFadeCancelsFadeAndNoFadeHidesImmediately() {
        ReverseHudTrigger trigger = new ReverseHudTrigger();
        trigger.update(1000L, true, true);
        ReverseHudTrigger.Result fading = trigger.update(2000L, false, true);
        assertTrue(fading.shown);
        assertTrue(fading.fadeMs > 0L);

        // Re-engage R mid-fade -> immediately full opacity again
        ReverseHudTrigger.Result backInR = trigger.update(2050L, true, true);
        assertTrue(backInR.shown);
        assertEquals(0L, backInR.fadeMs);

        // Shift out with allowFade=false -> hides immediately
        ReverseHudTrigger.Result hidden = trigger.update(3000L, false, false);
        assertFalse(hidden.shown);
        assertEquals(0L, hidden.fadeMs);

        // Reset clears active state cleanly
        trigger.update(4000L, true, true);
        trigger.reset();
        ReverseHudTrigger.Result afterReset = trigger.update(4100L, false, true);
        assertFalse(afterReset.shown);
    }
}
