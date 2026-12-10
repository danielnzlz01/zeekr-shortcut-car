/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Presentation;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Looper;
import android.view.Display;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = android.app.Application.class)
public class HudNavWindowLifecycleTest {

    @After
    public void tearDown() {
        HudNavWindow.setActiveDisplay3PresentationForTest(null);
    }

    @Test
    public void videoSilenceWatchdogHidesOverlayAfterFourSeconds() {
        Context ctx = RuntimeEnvironment.getApplication();
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);
        HudNavWindow w = new HudNavWindow(ctx, display);

        w.triggerVideoFrameReceivedForTest();
        assertTrue(w.hasVideoFramesForTest());

        // Still visible at 3.5 s
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(3_500, TimeUnit.MILLISECONDS);
        assertTrue(w.hasVideoFramesForTest());

        // Silence watchdog triggers at 4.0 s -> clears hasVideoFrames so frozen frame cannot linger
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS);
        assertFalse(w.hasVideoFramesForTest());
        w.detachSync(500);
    }

    @Test
    public void singlePresentationGuardDismissesPriorLingeringPresentation() {
        Context ctx = RuntimeEnvironment.getApplication();
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);

        AtomicBoolean dismissed = new AtomicBoolean(false);
        Presentation lingering = new Presentation(ctx, display) {
            @Override
            public void dismiss() {
                dismissed.set(true);
            }
        };
        HudNavWindow.setActiveDisplay3PresentationForTest(lingering);
        HudNavWindow.dismissLingeringPresentationOnMain();

        assertTrue("Expected lingering Display 3 Presentation to be dismissed", dismissed.get());
        assertNull(HudNavWindow.activeDisplay3PresentationForTest());
    }
}
