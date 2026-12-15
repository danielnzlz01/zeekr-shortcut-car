/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.zeekr;

/**
 * Pure state machine governing the HUD Reverse Rear Camera overlay ({@link LaneCycle#REAR} on
 * {@link SideViewHudWindow}): shows immediately while in Reverse gear ({@code "R"}) and smoothly
 * fades out over {@link SideViewTrigger#FADE_MS} when shifting out of Reverse.
 */
final class ReverseHudTrigger {

    static final class Result {
        final boolean shown;
        final long fadeMs;
        final long wakeAt;

        Result(boolean shown, long fadeMs, long wakeAt) {
            this.shown = shown;
            this.fadeMs = fadeMs;
            this.wakeAt = wakeAt;
        }
    }

    private boolean active;
    private long fadeEndAt;

    /** True when the reported gear string represents Reverse ("R"). */
    static boolean isReverseGear(String gear) {
        return gear != null && "R".equalsIgnoreCase(gear.trim());
    }

    /** Resets state (e.g. on screen-off or service stop). */
    void reset() {
        active = false;
        fadeEndAt = 0L;
    }

    /**
     * Advances the reverse-camera HUD state machine at monotonic time {@code now}.
     *
     * @param now       current {@code SystemClock.uptimeMillis()}
     * @param wantShown true when enabled, screen is awake, HUD is available, and gear is Reverse
     * @param allowFade true when decorative fade-out is enabled ({@code MotionPolicy})
     */
    Result update(long now, boolean wantShown, boolean allowFade) {
        if (wantShown) {
            active = true;
            fadeEndAt = 0L;
            return new Result(true, 0L, 0L);
        }
        if (active) {
            active = false;
            if (allowFade) {
                fadeEndAt = now + SideViewTrigger.FADE_MS;
                return new Result(true, SideViewTrigger.FADE_MS, fadeEndAt);
            }
            fadeEndAt = 0L;
            return new Result(false, 0L, 0L);
        }
        if (fadeEndAt > 0L) {
            long rem = fadeEndAt - now;
            if (rem > 0L) {
                return new Result(true, rem, fadeEndAt);
            }
            fadeEndAt = 0L;
        }
        return new Result(false, 0L, 0L);
    }
}
