/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class HudNavTest {

    @Test
    public void configRoundTripsAndDefaultsToPanoramicMap() {
        HudNavConfig def = HudNavConfig.defaults();
        assertFalse(def.enabled);
        assertEquals(HudNavConfig.CROP_SPLIT_LEFT_RAIL, def.cropPreset);
        assertEquals(50, def.posXPct);
        assertEquals(0, def.posYPct);
        assertEquals(54, def.widthPct);
        assertEquals(76, def.heightPct);
        assertEquals(100, def.mapZoomPct);
        assertEquals(68, def.cropFocusYPct);
        assertEquals(55, def.blackCrush);
        assertEquals(HudNavConfig.DEFAULT_EDGE_FADE_PCT, def.edgeFadePct);
        assertEquals(HudNavConfig.DEFAULT_WIDESCREEN_MARGIN_H, def.widescreenMarginH);
        assertFalse(def.autoFadeOnBlindSpot);
        assertFalse(def.showArrivalPill);
        assertFalse(def.showCameraAlerts);
        assertFalse(def.previewPills);

        HudNavConfig custom = new HudNavConfig(
                true,
                HudNavConfig.CROP_FULL_BOTTOM_DOCK,
                HudNavConfig.POS_RIGHT,
                HudNavConfig.SIZE_LARGE,
                HudNavConfig.VERT_TOP,
                72,
                -38,
                100,
                100,
                135,
                80,
                95,
                45,
                75,
                20,
                false,
                false,
                false,
                false,
                false,
                296
        );
        HudNavConfig parsed = HudNavConfig.fromJson(custom.toJson());
        assertTrue(parsed.enabled);
        assertEquals(HudNavConfig.CROP_FULL_BOTTOM_DOCK, parsed.cropPreset);
        assertEquals(72, parsed.posXPct);
        assertEquals(-38, parsed.posYPct);
        assertEquals(100, parsed.widthPct);
        assertEquals(100, parsed.heightPct);
        assertEquals(135, parsed.mapZoomPct);
        assertEquals(80, parsed.cropFocusYPct);
        assertEquals(95, parsed.opacityPct);
        assertEquals(45, parsed.nightBrightnessPct);
        assertEquals(75, parsed.blackCrush);
        assertEquals(20, parsed.edgeFadePct);
        assertEquals(296, parsed.widescreenMarginH);
        assertFalse(parsed.autoFadeOnBlindSpot);
    }

    @Test
    public void uniformCropPreservesExactOneToOneAspectAndSupportsZoomOutAndWidescreen() {
        int panelW = 1080;
        int panelH = 340;

        // 1. Zoom 100% fills the full chosen panel (1080x340) edge-to-edge at exact 1:1 ratio
        // via cover-fit, using cropFocusYPct to frame vertically without forcing the driver to zoom in.
        HudNavConfig fit100 = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, 0, 75, 70, 100, 68, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig.ViewportProjection p100 = fit100.computeViewportProjection(true, 800, 480, panelW, panelH);
        assertEquals(panelW, p100.drawWidth);
        assertEquals(panelH, p100.drawHeight);
        assertEquals(1.0f, p100.sourceCrop.width(), 0.01f);
        float mapped100 = (p100.sourceCrop.width() * 800f) / (p100.sourceCrop.height() * 480f);
        assertEquals((float) panelW / (float) panelH, mapped100, 0.02f);

        // 2. Zoom 60% shrinks inside the panel cleanly while preserving exact 1:1 ratio.
        HudNavConfig out60 = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, 0, 75, 70, 60, 68, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig.ViewportProjection p60 = out60.computeViewportProjection(true, 800, 480, panelW, panelH);
        assertTrue("Expected zoomed-out drawWidth < cover drawWidth", p60.drawWidth < p100.drawWidth);
        float mapped60 = (p60.sourceCrop.width() * 800f) / (p60.sourceCrop.height() * 480f);
        assertEquals((float) p60.drawWidth / (float) p60.drawHeight, mapped60, 0.02f);

        // 3. cropFocusYPct pans vertically cleanly on both 100% cover-fit and 200% zoom-in.
        HudNavConfig topFocus = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, 0, 75, 70, 100, 15, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig bottomFocus = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, 0, 75, 70, 100, 85, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig.ViewportProjection pTop = topFocus.computeViewportProjection(true, 800, 480, panelW, panelH);
        HudNavConfig.ViewportProjection pBot = bottomFocus.computeViewportProjection(true, 800, 480, panelW, panelH);
        assertEquals(panelW, pTop.drawWidth);
        assertEquals(panelH, pTop.drawHeight);
        assertTrue("Expected vertical pan when cropFocusYPct increases", pBot.sourceCrop.top > pTop.sourceCrop.top + 0.15f);

        // 4. Exact 3.0:1 panoramic 1280x720 cluster stream (height_margin=296 -> 1280x424 active strip)
        // fills full 1440x480 Display 3 edge-to-edge at 100% zoom!
        HudNavConfig fullHud = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, 0, 100, 100, 100, 68, 85, 60, 55, 8, false, false, false, false, false, 296);
        HudNavConfig.HudRect fullRect = fullHud.computeHudRect(1440, 480);
        assertEquals(1440, fullRect.width);
        assertEquals(480, fullRect.height);
        HudNavConfig.ViewportProjection pWide = fullHud.computeViewportProjection(true, 1280, 720, fullRect.width, fullRect.height);
        assertEquals(148f / 720f, pWide.sourceCrop.top, 0.002f);
        assertEquals(572f / 720f, pWide.sourceCrop.bottom, 0.002f);
        assertEquals(1440, pWide.drawWidth);
        assertEquals(480, pWide.drawHeight);
        float mappedWide = (pWide.sourceCrop.width() * 1280f) / (pWide.sourceCrop.height() * 720f);
        assertEquals(3.0f, mappedWide, 0.03f);

        // 5. Top Strip (100% width x 70% height = 1440x336) fills FULL 1440px width at 100% zoom
        // with 100% horizontal FOV (zero horizontal crop, 1:1 unstretched pixels)!
        HudNavConfig topStrip = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, -30, 100, 70, 100, 68, 85, 60, 55, 8, false, false, false, false, false, 296);
        HudNavConfig.HudRect stripRect = topStrip.computeHudRect(1440, 480);
        assertEquals(1440, stripRect.width);
        assertEquals(336, stripRect.height);
        HudNavConfig.ViewportProjection pStrip = topStrip.computeViewportProjection(true, 1280, 720, stripRect.width, stripRect.height);
        assertEquals(1440, pStrip.drawWidth);
        assertEquals(336, pStrip.drawHeight);
        assertEquals(1.0f, pStrip.sourceCrop.width(), 0.002f);
        float mappedStrip = (pStrip.sourceCrop.width() * 1280f) / (pStrip.sourceCrop.height() * 720f);
        assertEquals(1440f / 336f, mappedStrip, 0.03f);
    }

    @Test
    public void widescreenMarginSurvives32AlignedDecoderHeightAndFrameBoundsDetectsActiveStrip() {
        // Qualcomm Venus/Iris H.264 decoders can report 32-aligned 736 height for 720p streams:
        // widescreenMarginH=296 must still apply instead of reverting to 16:9.
        HudNavConfig fullHud = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, 0, 100, 100, 100, 68, 85, 60, 55, 8, false, false, false, false, false, 296);
        HudNavConfig.ViewportProjection p736 = fullHud.computeViewportProjection(true, 1280, 736, 1440, 480);
        assertEquals(1440, p736.drawWidth);
        assertEquals(480, p736.drawHeight);
        assertTrue("Expected top letterbox crop > 0.18 on 736p, got " + p736.sourceCrop.top,
                p736.sourceCrop.top > 0.18f);

        // Active frame bounds helper: centered 1280x424 letterbox inside 160x90 -> y=21..79%, x=0..100%
        int w = 160;
        int h = 90;
        int[] letterboxed = new int[w * h];
        int yStart = 19; // ~21%
        int yEnd = 71;   // ~79%
        for (int y = yStart; y < yEnd; y++) {
            for (int x = 0; x < w; x++) {
                letterboxed[y * w + x] = 0xFF1C2634; // Waze Always-Dark slate RGB(28,38,52)
            }
        }
        assertEquals("x=0..100% y=21..79% (160x90)", HudNavWindow.measureActiveFrameBounds(letterboxed, w, h));

        // Pillarboxed stream (e.g. 25..75% horizontal) is detected cleanly
        int[] pillarboxed = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 40; x < 120; x++) {
                pillarboxed[y * w + x] = 0xFF203040;
            }
        }
        assertEquals("x=25..75% y=0..100% (160x90)", HudNavWindow.measureActiveFrameBounds(pillarboxed, w, h));

        // All black returns empty
        assertEquals("empty", HudNavWindow.measureActiveFrameBounds(new int[w * h], w, h));
    }

    @Test
    public void cropPresetsTrimRailAndIncludeWazeCarArrowByDefault() {
        HudNavConfig split = HudNavConfig.defaults();
        HudNavConfig.CropRectF mainCrop = split.computeSourceCropRect(false);
        assertTrue(mainCrop.left > 0.05f);
        assertTrue(mainCrop.right < 0.70f);
        assertTrue("Expected top >= 0.20, got " + mainCrop.top, mainCrop.top >= 0.20f);
        assertTrue("Expected bottom >= 0.89 for car arrow, got " + mainCrop.bottom, mainCrop.bottom >= 0.89f);

        HudNavConfig.CropRectF clusterCrop = split.computeSourceCropRect(true);
        assertEquals(0f, clusterCrop.left, 0.001f);
        assertEquals(0f, clusterCrop.top, 0.001f);
        assertEquals(1f, clusterCrop.right, 0.001f);
        assertEquals(1f, clusterCrop.bottom, 0.001f);
    }

    @Test
    public void signedVerticalPositionShiftsSmoothlyAt100And76Height() {
        // At 100% height (480px): 0 = centered (top=0), -100 = -240, -50 = -120, +50 = +120, +100 = +240
        int[] ys = {-100, -50, 0, 50, 100};
        int[] expected100 = {-240, -120, 0, 120, 240};
        for (int i = 0; i < ys.length; i++) {
            HudNavConfig cfg = new HudNavConfig(
                    true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                    HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                    50, ys[i], 100, 100, 100, 68, 85, 60, 55, 8, false, false, false, false, false);
            HudNavConfig.HudRect r = cfg.computeHudRect(1440, 480);
            assertEquals(1440, r.width);
            assertEquals(480, r.height);
            assertEquals(expected100[i], r.top);
        }

        // At 76% height (365px): centerTop = (480 - 365) / 2 = 57; -50 -> 57 - 120 = -63; +50 -> 57 + 120 = 177
        HudNavConfig mid76 = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, 0, 54, 76, 100, 68, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig up76 = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, -50, 54, 76, 100, 68, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig down76 = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, 50, 54, 76, 100, 68, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig.HudRect rMid = mid76.computeHudRect(1440, 480);
        HudNavConfig.HudRect rUp = up76.computeHudRect(1440, 480);
        HudNavConfig.HudRect rDown = down76.computeHudRect(1440, 480);
        assertEquals(rMid.top - 120, rUp.top);
        assertEquals(rMid.top + 120, rDown.top);
        assertTrue(rMid.left >= 0 && rMid.left + rMid.width <= 1440);
    }

    @Test
    public void bottomEdgeFadeStaysGentleOrZeroToKeepCarArrowBright() {
        assertEquals(0f, HudNavWindow.computeBottomFadePx(0, 0f), 0.001f);
        assertEquals(0f, HudNavWindow.computeBottomFadePx(8, 38f), 0.001f);
        assertEquals(35f, HudNavWindow.computeBottomFadePx(20, 100f), 0.01f);
    }

    @Test
    public void blackCrushMatrixKeysWazeDarkBackgroundToTransparentWhileKeepingRouteVivid() {
        float[] m = HudNavConfig.buildBlackCrushMatrix(55);
        // Waze Always-Dark land background ~ RGB(28, 38, 52) -> RGBA(0, 0, 0, 0) transparent glass
        float[] bg = applyMatrixRgba(m, 28f, 38f, 52f, 255f);
        assertTrue("Expected crushed R <= 5, got " + bg[0], bg[0] <= 5f);
        assertTrue("Expected crushed G <= 5, got " + bg[1], bg[1] <= 5f);
        assertTrue("Expected crushed B <= 5, got " + bg[2], bg[2] <= 5f);
        assertEquals("Expected transparent alpha=0 for Waze dark land", 0f, bg[3], 0.1f);

        // Waze vivid cyan route line ~ RGB(50, 210, 255) -> solid opaque glowing cyan
        float[] cyanRoute = applyMatrixRgba(m, 50f, 210f, 255f, 255f);
        assertTrue("Expected vivid cyan G > 200, got " + cyanRoute[1], cyanRoute[1] > 200f);
        assertTrue("Expected vivid cyan B > 240, got " + cyanRoute[2], cyanRoute[2] > 240f);
        assertEquals("Expected opaque alpha=255 for cyan route", 255f, cyanRoute[3], 0.1f);

        // Waze vivid purple route line ~ RGB(155, 80, 255) -> solid opaque vivid purple
        float[] route = applyMatrixRgba(m, 155f, 80f, 255f, 255f);
        assertTrue("Expected vivid route R > 120, got " + route[0], route[0] > 120f);
        assertTrue("Expected vivid route B > 220, got " + route[2], route[2] > 220f);
        assertEquals("Expected opaque alpha=255 for purple route", 255f, route[3], 0.1f);
    }

    @Test
    public void telemetryParserAndDistanceFormatterWork() {
        String json = "{\"navActive\":true,\"arrSoc\":44,\"lowArr\":false,\"eta\":\"18:42\","
                + "\"remM\":12400,\"nextRoad\":\"Av. Reforma\",\"nextTurnM\":350,\"speedKmh\":86,"
                + "\"alertKind\":\"CAMERA\",\"alertSpeed\":80,\"alertDistM\":320,\"overspeed\":true,\"src\":\"main\"}";
        HudNavTelemetry t = HudNavTelemetry.fromJson(json);
        assertTrue(t.navActive);
        assertTrue(t.hasArrivalSoc());
        assertEquals(44, t.arrSoc);
        assertEquals("18:42", t.eta);
        assertEquals(12400, t.remM);
        assertTrue(t.hasAlert());
        assertEquals(HudNavTelemetry.ALERT_CAMERA, t.alertKind);
        assertEquals(80, t.alertSpeed);
        assertTrue(t.overspeed);
        assertFalse(t.isFromCluster());
        assertEquals("12.4 km", HudNavTelemetry.formatDist(12400));
        assertEquals("350 m", HudNavTelemetry.formatDist(340));
    }

    @Test
    public void protocolPreambleAndPacketsRoundTripIncludingTypeStopAndRejectBadMagic() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        HudNavProtocol.writePreamble(dos);
        byte[] auth = "{\"token\":\"0123456789abcdef0123456789abcdef\"}".getBytes(StandardCharsets.UTF_8);
        HudNavProtocol.writePacket(dos, HudNavProtocol.TYPE_AUTH, auth);
        byte[] frame = new byte[]{0, 0, 0, 1, 0x65, 0x42};
        HudNavProtocol.writePacket(dos, HudNavProtocol.TYPE_VIDEO_FRAME, frame);
        HudNavProtocol.writePacket(dos, HudNavProtocol.TYPE_STOP, new byte[0]);

        DataInputStream dis = new DataInputStream(new ByteArrayInputStream(baos.toByteArray()));
        HudNavProtocol.readAndVerifyPreamble(dis);
        HudNavProtocol.Packet p1 = HudNavProtocol.readPacket(dis);
        assertEquals(HudNavProtocol.TYPE_AUTH, p1.type);
        assertEquals("0123456789abcdef0123456789abcdef", HudNavServer.extractAuthToken(p1.payloadUtf8()));
        HudNavProtocol.Packet p2 = HudNavProtocol.readPacket(dis);
        assertEquals(HudNavProtocol.TYPE_VIDEO_FRAME, p2.type);
        assertArrayEquals(frame, p2.payload);
        HudNavProtocol.Packet p3 = HudNavProtocol.readPacket(dis);
        assertEquals(HudNavProtocol.TYPE_STOP, p3.type);
        assertEquals(0, p3.payload.length);

        try {
            HudNavProtocol.readAndVerifyPreamble(
                    new DataInputStream(new ByteArrayInputStream(new byte[]{'B', 'A', 'D', '!', 1})));
            fail("Expected IOException for invalid magic");
        } catch (IOException expected) {
            // ok
        }
    }

    @Test
    public void annexBIdrAndSpsDetectionAndStartOffsetWork() {
        assertTrue(HudNavWindow.containsIdrOrSps(new byte[]{0, 0, 0, 1, 0x67, 0x42, 0x00})); // SPS (7)
        assertTrue(HudNavWindow.containsIdrOrSps(new byte[]{0, 0, 1, 0x65, 0x10, 0x20})); // IDR (5)
        assertFalse(HudNavWindow.containsIdrOrSps(new byte[]{0, 0, 0, 1, 0x41, 0x10, 0x20})); // P-slice (1)

        assertEquals(0, HudNavWindow.findAnnexBStartOffset(new byte[]{0, 0, 0, 1, 0x67}));
        assertEquals(0, HudNavWindow.findAnnexBStartOffset(new byte[]{0, 0, 1, 0x65}));
        assertEquals(2, HudNavWindow.findAnnexBStartOffset(new byte[]{0x11, 0x22, 0, 0, 0, 1, 0x65}));
        assertEquals(-1, HudNavWindow.findAnnexBStartOffset(new byte[]{0x01, 0x02, 0x03, 0x04}));
    }

    @Test
    public void statusPacketRoundTripsUtf8Diagnostics() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        byte[] msg = "attached Display 3 (default)".getBytes(StandardCharsets.UTF_8);
        HudNavProtocol.writePacket(dos, HudNavProtocol.TYPE_STATUS, msg);

        DataInputStream dis = new DataInputStream(new ByteArrayInputStream(baos.toByteArray()));
        HudNavProtocol.Packet p = HudNavProtocol.readPacket(dis);
        assertEquals(HudNavProtocol.TYPE_STATUS, p.type);
        assertEquals("attached Display 3 (default)", p.payloadUtf8());
    }

    private static float[] applyMatrixRgba(float[] m, float r, float g, float b, float a) {
        float outR = Math.max(0f, Math.min(255f, m[0] * r + m[1] * g + m[2] * b + m[3] * a + m[4]));
        float outG = Math.max(0f, Math.min(255f, m[5] * r + m[6] * g + m[7] * b + m[8] * a + m[9]));
        float outB = Math.max(0f, Math.min(255f, m[10] * r + m[11] * g + m[12] * b + m[13] * a + m[14]));
        float outA = Math.max(0f, Math.min(255f, m[15] * r + m[16] * g + m[17] * b + m[18] * a + m[19]));
        return new float[]{outR, outG, outB, outA};
    }
}
