/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM unit tests for the Radxa ({@code aa-proxy-rs} + {@code radxa-bt-hud} v2)
 * RXFD Bluetooth HUD pipeline, live codec/bitrate control packets, BT yield debouncing,
 * and independent BT HUD / Mirror HUD preset profiles.
 */
public class RadxaHudTest {

    @Test
    public void btStreamPreamble_detectsRxfdV2AndRejectsLegacyOrInvalid() {
        assertEquals(RadxaHudClient.PROTO_FRAMED_RXFD,
                RadxaHudClient.detectStreamProtocol(new byte[]{'R', 'X', 'F', 'D', 0x02, 0x00}));
        assertTrue(RadxaHudClient.verifyPreamble(new byte[]{'R', 'X', 'F', 'D', 0x02, 0x00}));
        assertFalse(RadxaHudClient.verifyPreamble(new byte[]{'R', 'X', 'T', 'S', 0x01, 0x00}));
        assertFalse(RadxaHudClient.verifyPreamble(new byte[]{'R', 'X', 'F', 'D', 0x01, 0x00}));
        assertFalse(RadxaHudClient.verifyPreamble(new byte[]{'O', 'Z', 'H', 'D', 0x01, 0x00}));
        assertFalse(RadxaHudClient.verifyPreamble(new byte[]{'R', 'X', 'F'}));
        assertFalse(RadxaHudClient.verifyPreamble(null));
        assertEquals("9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7f", RadxaHudClient.RADXA_HUD_BT_UUID.toString());
    }

    @Test
    public void controlCommand_encodesModeAndClampsBitrate() {
        assertArrayEquals(new byte[]{'C', 'M', 'D', 0x01, 35},
                RadxaHudClient.buildControlCommand(RadxaHudClient.CMD_MODE_JPEG, 350));
        assertArrayEquals(new byte[]{'C', 'M', 'D', 0x02, 50},
                RadxaHudClient.buildControlCommand(RadxaHudClient.CMD_MODE_H264, 500));
        assertArrayEquals(new byte[]{'C', 'M', 'D', 0x00, 15},
                RadxaHudClient.buildControlCommand(RadxaHudClient.CMD_MODE_PAUSE, 50));
        assertArrayEquals(new byte[]{'C', 'M', 'D', 0x02, 75},
                RadxaHudClient.buildControlCommand(RadxaHudClient.CMD_MODE_H264, 1200));

        assertEquals(350, com.kooo.evcam.AppConfig.snapRadxaHudBitrateKbps(350));
        assertEquals(350, com.kooo.evcam.AppConfig.snapRadxaHudBitrateKbps(340));
        assertEquals(150, com.kooo.evcam.AppConfig.snapRadxaHudBitrateKbps(50));
        assertEquals(750, com.kooo.evcam.AppConfig.snapRadxaHudBitrateKbps(999));
    }

    @Test
    public void btYieldCoordinator_debouncesConsecutiveChunksWithoutThrashing() throws Exception {
        java.util.concurrent.ScheduledExecutorService sched =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        List<Boolean> transitions = new java.util.concurrent.CopyOnWriteArrayList<>();
        try {
            RadxaHudClient.BtYieldCoordinator coord =
                    new RadxaHudClient.BtYieldCoordinator(sched, 120L, 2_000L, transitions::add);

            assertTrue(coord.acquire());
            assertTrue(coord.isPaused());
            coord.release();

            Thread.sleep(40L);
            assertFalse(coord.acquire());
            assertTrue(coord.isPaused());
            assertEquals(Arrays.asList(Boolean.TRUE), transitions);

            coord.release();
            Thread.sleep(200L);
            assertFalse(coord.isPaused());
            assertEquals(Arrays.asList(Boolean.TRUE, Boolean.FALSE), transitions);
        } finally {
            sched.shutdownNow();
        }
    }

    @Test
    public void btYieldCoordinator_safetyWatchdogAutoResumesLeakedAcquire() throws Exception {
        java.util.concurrent.ScheduledExecutorService sched =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        List<Boolean> transitions = new java.util.concurrent.CopyOnWriteArrayList<>();
        try {
            RadxaHudClient.BtYieldCoordinator coord =
                    new RadxaHudClient.BtYieldCoordinator(sched, 50L, 150L, transitions::add);
            assertTrue(coord.acquire());
            assertTrue(coord.isPaused());
            Thread.sleep(240L);
            assertFalse(coord.isPaused());
            assertEquals(0, coord.activeCountForTest());
            assertEquals(Arrays.asList(Boolean.TRUE, Boolean.FALSE), transitions);
        } finally {
            sched.shutdownNow();
        }
    }

    @Test
    public void carBtBridge_yieldsOnlyForBulkTransfersNotLiveHudSliders() {
        assertTrue(com.kooo.evcam.alarm.CarBtBridgeServer.shouldYieldRadxaHudFor(
                com.kooo.evcam.alarm.SnapshotCommands.CommandKind.DIAG_JSON));
        assertTrue(com.kooo.evcam.alarm.CarBtBridgeServer.shouldYieldRadxaHudFor(
                com.kooo.evcam.alarm.SnapshotCommands.CommandKind.PARK_PHOTO));
        assertTrue(com.kooo.evcam.alarm.CarBtBridgeServer.shouldYieldRadxaHudFor(
                com.kooo.evcam.alarm.SnapshotCommands.CommandKind.USB_VIDEO_CHUNK));
        assertTrue(com.kooo.evcam.alarm.CarBtBridgeServer.shouldYieldRadxaHudFor(
                com.kooo.evcam.alarm.SnapshotCommands.CommandKind.USB_PHOTO));
        assertFalse(com.kooo.evcam.alarm.CarBtBridgeServer.shouldYieldRadxaHudFor(
                com.kooo.evcam.alarm.SnapshotCommands.CommandKind.HUD_CFG));
        assertFalse(com.kooo.evcam.alarm.CarBtBridgeServer.shouldYieldRadxaHudFor(
                com.kooo.evcam.alarm.SnapshotCommands.CommandKind.STATUS));
        assertFalse(com.kooo.evcam.alarm.CarBtBridgeServer.shouldYieldRadxaHudFor(null));
    }

    @Test
    public void hudNavConfig_btHudAndMirrorHudPresetsMatchTunedSettings() {
        HudNavConfig bt = HudNavConfig.defaultsForBtHud();
        assertEquals(50, bt.posXPct);
        assertEquals(-27, bt.posYPct);
        assertEquals(100, bt.widthPct);
        assertEquals(100, bt.heightPct);
        assertEquals(100, bt.mapZoomPct);
        assertEquals(72, bt.cropFocusYPct);
        assertEquals(100, bt.opacityPct);
        assertEquals(100, bt.nightBrightnessPct);
        assertEquals(100, bt.brightnessBoostDayPct);
        assertEquals(109, bt.brightnessBoostNightPct);
        assertEquals(38, bt.blackCrush);
        assertEquals(0, bt.edgeFadePct);

        HudNavConfig mirror = HudNavConfig.defaultsForMirrorHud();
        assertEquals(50, mirror.posXPct);
        assertEquals(-23, mirror.posYPct);
        assertEquals(91, mirror.widthPct);
        assertEquals(70, mirror.heightPct);
        assertEquals(97, mirror.mapZoomPct);
        assertEquals(100, mirror.cropFocusYPct);
        assertEquals(100, mirror.opacityPct);
        assertEquals(100, mirror.nightBrightnessPct);
        assertEquals(100, mirror.brightnessBoostDayPct);
        assertEquals(158, mirror.brightnessBoostNightPct);
        assertEquals(19, mirror.blackCrush);
        assertEquals(0, mirror.edgeFadePct);

        assertEquals(HudNavConfig.PROFILE_BT_HUD,
                HudNavConfig.extractProfile("{\"profile\":\"bt_hud\",\"posYPct\":-27}"));
        assertEquals(HudNavConfig.PROFILE_MIRROR_HUD,
                HudNavConfig.extractProfile("{\"profile\":\"mirror_hud\",\"widthPct\":91}"));
        assertNull(HudNavConfig.extractProfile("{\"posYPct\":-23}"));
    }

    @Test
    public void radxaClusterRightTrim_removesZeekr167pxMarginAndKeepsSquarePixels() {
        HudNavConfig cfg = HudNavConfig.defaults();
        HudNavConfig.ViewportProjection proj = cfg.computeViewportProjection(
                true, 800, 480, 1440, 480, 167f / 800f);

        float expectedActiveFrac = 1f - (167f / 800f);
        assertEquals(633, proj.drawWidth);
        assertEquals(480, proj.drawHeight);
        assertEquals(0f, proj.sourceCrop.left, 0.002f);
        assertEquals(expectedActiveFrac, proj.sourceCrop.right, 0.002f);
        assertEquals(0f, proj.sourceCrop.top, 0.002f);
        assertEquals(1f, proj.sourceCrop.bottom, 0.002f);

        // Pre-cropped 480x368 RXFD stream uses 0f right trim (full active frame)
        HudNavConfig.ViewportProjection rxfdProj = cfg.computeViewportProjection(
                true, RadxaHudClient.RXFD_DEFAULT_WIDTH, RadxaHudClient.RXFD_DEFAULT_HEIGHT,
                1440, 480, 0f);
        assertEquals(0f, rxfdProj.sourceCrop.left, 0.002f);
        assertEquals(1f, rxfdProj.sourceCrop.right, 0.002f);
    }
}
