/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.zeekr;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import android.view.WindowManager;

import org.junit.Test;

public class SideViewHudWindowTest {

    @Test
    public void hudTriesOverlayThenPresentationBeforeRejection() {
        assertArrayEquals(
                new SideViewHudWindow.MountMode[]{
                        SideViewHudWindow.MountMode.OVERLAY,
                        SideViewHudWindow.MountMode.PRESENTATION
                },
                SideViewHudWindow.mountOrder(false, false));
    }

    @Test
    public void hudSkipsOverlayAfterStickyRejection() {
        assertArrayEquals(
                new SideViewHudWindow.MountMode[]{SideViewHudWindow.MountMode.PRESENTATION},
                SideViewHudWindow.mountOrder(false, true));
    }

    @Test
    public void clusterAlwaysUsesPresentationOnly() {
        assertArrayEquals(
                new SideViewHudWindow.MountMode[]{SideViewHudWindow.MountMode.PRESENTATION},
                SideViewHudWindow.mountOrder(true, false));
        assertArrayEquals(
                new SideViewHudWindow.MountMode[]{SideViewHudWindow.MountMode.PRESENTATION},
                SideViewHudWindow.mountOrder(true, true));
    }

    @Test
    public void overlayFlagsAvoidNotTouchableWhileVisibleAndSetItWhileHidden() {
        int hiddenFlags = SideViewHudWindow.overlayFlags(false);
        int visibleFlags = SideViewHudWindow.overlayFlags(true);

        assertNotEquals(0, hiddenFlags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        assertNotEquals(0, hiddenFlags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        assertNotEquals(0, hiddenFlags & WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);

        assertNotEquals(0, visibleFlags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        assertEquals(0, visibleFlags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        assertNotEquals(0, visibleFlags & WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
    }
}
