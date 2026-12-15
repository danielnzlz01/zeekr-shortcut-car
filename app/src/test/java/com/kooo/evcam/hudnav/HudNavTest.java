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
    public void configRoundTripsAndDefaultsToVisibleHudOneToOne() {
        HudNavConfig def = HudNavConfig.defaults();
        assertFalse(def.enabled);
        assertEquals(HudNavConfig.CROP_SPLIT_LEFT_RAIL, def.cropPreset);
        assertEquals(50, def.posXPct);
        assertEquals(-23, def.posYPct);
        assertEquals(100, def.widthPct);
        assertEquals(70, def.heightPct);
        assertEquals(100, def.mapZoomPct);
        assertEquals(72, def.cropFocusYPct);
        assertEquals(50, def.mainPanXPct);
        assertEquals(100, def.opacityPct);
        assertEquals(100, def.nightBrightnessPct);
        assertEquals(55, def.blackCrush);
        assertEquals(100, def.brightnessBoostDayPct);
        assertEquals(158, def.brightnessBoostNightPct);
        assertEquals(100, def.brightnessBoostPct);
        assertEquals(0, def.edgeFadePct);
        assertEquals(HudNavConfig.DEFAULT_WIDESCREEN_MARGIN_H, def.widescreenMarginH);
        assertFalse(def.autoFadeOnBlindSpot);
        assertFalse(def.showArrivalPill);
        assertFalse(def.showCameraAlerts);
        assertFalse(def.previewPills);
        assertFalse(def.hasSavedMirrorCanvas());

        // Default panel height = 70% of 480 (336px), centered Y = 72 + round(240 * -0.23) = 17
        HudNavConfig.HudRect visRect = def.computeHudRect(1440, 480);
        assertEquals(0, visRect.left);
        assertEquals(17, visRect.top);
        assertEquals(1440, visRect.width);
        assertEquals(336, visRect.height);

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
                75,
                95,
                45,
                60,
                155,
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
        assertEquals(75, parsed.mainPanXPct);
        assertEquals(95, parsed.opacityPct);
        assertEquals(45, parsed.nightBrightnessPct);
        assertEquals(60, parsed.blackCrush);
        assertEquals(155, parsed.brightnessBoostPct);
        assertEquals(20, parsed.edgeFadePct);
        assertEquals(296, parsed.widescreenMarginH);
        assertFalse(parsed.autoFadeOnBlindSpot);
    }

    @Test
    public void clusterProjectionLocksTrueOneToOneAspectRatioAcrossZoomRange() {
        // 1. Full HUD (1:1): 1280x720 into 1440x480 at 100% width & 100% height -> exact 853x480 (zero stretch!)
        HudNavConfig visibleHud = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, 0, 100, 100, 100, 72, 100, 100, 55, 0, false, false, false, false, false);
        HudNavConfig.HudRect visRect = visibleHud.computeHudRect(1440, 480);
        assertEquals(1440, visRect.width);
        assertEquals(480, visRect.height);
        HudNavConfig.ViewportProjection p100 = visibleHud.computeViewportProjection(true, 1280, 720, visRect.width, visRect.height);
        assertEquals(853, p100.drawWidth);
        assertEquals(480, p100.drawHeight);
        assertEquals((1440 - 853) / 2, p100.drawLeft);
        assertEquals(0, p100.drawTop);
        assertEquals(0f, p100.sourceCrop.left, 0.001f);
        assertEquals(1f, p100.sourceCrop.right, 0.001f);
        assertEquals(0f, p100.sourceCrop.top, 0.001f);
        assertEquals(1f, p100.sourceCrop.bottom, 0.001f);

        // 2. Zoom 80% shrinks uniformly preserving exact 16:9 square pixels and full 0..1 source frame.
        HudNavConfig out80 = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, -20, 100, 80, 80, 72, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig.ViewportProjection p80 = out80.computeViewportProjection(true, 1280, 720, 1440, 384);
        assertEquals(546, p80.drawWidth);
        assertEquals(307, p80.drawHeight);
        assertEquals(16f / 9f, (float) p80.drawWidth / p80.drawHeight, 0.01f);
        assertEquals(1f, p80.sourceCrop.width(), 0.001f);
        assertEquals(1f, p80.sourceCrop.height(), 0.001f);

        // 3. Zoom 150% expands width smoothly (683 -> 1024 <= 1440) before cropping vertically around cropFocusYPct, strictly 1:1.
        HudNavConfig topFocus = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, -20, 100, 80, 150, 15, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig bottomFocus = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, -20, 100, 80, 150, 85, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig.ViewportProjection pTop = topFocus.computeViewportProjection(true, 1280, 720, 1440, 384);
        HudNavConfig.ViewportProjection pBot = bottomFocus.computeViewportProjection(true, 1280, 720, 1440, 384);
        assertEquals(1024, pTop.drawWidth);
        assertEquals(384, pTop.drawHeight);
        assertEquals(1.0f, pTop.sourceCrop.width(), 0.002f);
        float srcAspect = (pTop.sourceCrop.width() * 1280f) / (pTop.sourceCrop.height() * 720f);
        float dstAspect = (float) pTop.drawWidth / pTop.drawHeight;
        assertEquals(dstAspect, srcAspect, 0.02f);
        assertTrue("Expected vertical pan when cropFocusYPct increases", pBot.sourceCrop.top > pTop.sourceCrop.top + 0.15f);

        // 4. Zoom 220% caps drawWidth at panelW (1440) and stays strictly 1:1.
        HudNavConfig zoom220 = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, -20, 100, 80, 220, 72, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig.ViewportProjection p220 = zoom220.computeViewportProjection(true, 1280, 720, 1440, 384);
        assertEquals(1440, p220.drawWidth);
        assertEquals(384, p220.drawHeight);
        float srcAspect220 = (p220.sourceCrop.width() * 1280f) / (p220.sourceCrop.height() * 720f);
        assertEquals((float) p220.drawWidth / p220.drawHeight, srcAspect220, 0.02f);

        // 5. Native 800x480 cluster into 1440x384 -> exact 640x384 (1:1).
        HudNavConfig.ViewportProjection p800 = visibleHud.computeViewportProjection(true, 800, 480, 1440, 384);
        assertEquals(640, p800.drawWidth);
        assertEquals(384, p800.drawHeight);
        assertEquals(1f, p800.sourceCrop.width(), 0.001f);
        assertEquals(1f, p800.sourceCrop.height(), 0.001f);
    }

    @Test
    public void noRouteMainDisplayPanSkipsLeftWazeCardAndCentersBlueArrow() {
        HudNavConfig pan0 = new HudNavConfig(true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, -20, 100, 80, 100, 72, 0, 85, 60, 55, 130, 8, false, false, false, false, false, 296);
        HudNavConfig pan50 = new HudNavConfig(true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, -20, 100, 80, 100, 72, 50, 85, 60, 55, 130, 8, false, false, false, false, false, 296);
        HudNavConfig pan75 = new HudNavConfig(true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, -20, 100, 80, 100, 72, 75, 85, 60, 55, 130, 8, false, false, false, false, false, 296);
        HudNavConfig pan100 = new HudNavConfig(true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, -20, 100, 80, 100, 72, 100, 85, 60, 55, 130, 8, false, false, false, false, false, 296);

        HudNavConfig.ViewportProjection v0 = pan0.computeViewportProjection(false, 1920, 1080, 1440, 384);
        HudNavConfig.ViewportProjection v50 = pan50.computeViewportProjection(false, 1920, 1080, 1440, 384);
        HudNavConfig.ViewportProjection v75 = pan75.computeViewportProjection(false, 1920, 1080, 1440, 384);
        HudNavConfig.ViewportProjection v100 = pan100.computeViewportProjection(false, 1920, 1080, 1440, 384);

        // At 75%, left edge reaches 0.34 (skipping Waze's left "Conducir ahora" card x=0.08..0.34)
        assertEquals(0.08f, v50.sourceCrop.left, 0.005f);
        assertEquals(0.34f, v75.sourceCrop.left, 0.005f);
        assertEquals(0.66f, v75.sourceCrop.right, 0.005f);

        // Crop center moves monotonically left -> right without vertical zoom jump
        float c0 = (v0.sourceCrop.left + v0.sourceCrop.right) * 0.5f;
        float c50 = (v50.sourceCrop.left + v50.sourceCrop.right) * 0.5f;
        float c75 = (v75.sourceCrop.left + v75.sourceCrop.right) * 0.5f;
        float c100 = (v100.sourceCrop.left + v100.sourceCrop.right) * 0.5f;
        assertTrue(c0 < c50 && c50 < c75 && c75 < c100);
        assertEquals(v50.sourceCrop.height(), v75.sourceCrop.height(), 0.005f);

        // Vertical crop at cropFocusYPct=72% includes Waze's lower-third blue car arrow (y~0.65..0.72)
        assertTrue("Expected top <= 0.55, got " + v75.sourceCrop.top, v75.sourceCrop.top <= 0.55f);
        assertTrue("Expected bottom >= 0.74, got " + v75.sourceCrop.bottom, v75.sourceCrop.bottom >= 0.74f);

        // Strictly 1:1 square pixels at 75% pan
        float srcAspect = (v75.sourceCrop.width() * 1920f) / (v75.sourceCrop.height() * 1080f);
        assertEquals((float) v75.drawWidth / v75.drawHeight, srcAspect, 0.02f);
    }

    @Test
    public void widescreenMarginSurvives32AlignedDecoderHeightAndFrameBoundsDetectsActiveStrip() {
        // Qualcomm Venus/Iris H.264 decoders can report 32-aligned 736 height for 720p streams:
        // cluster projection stays strictly 1:1 with full 0..1 frame visible.
        HudNavConfig fullHud = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, 0, 100, 100, 100, 72, 85, 60, 55, 8, false, false, false, false, false, 296);
        HudNavConfig.ViewportProjection p736 = fullHud.computeViewportProjection(true, 1280, 736, 1440, 480);
        assertEquals(Math.round(1280f * (480f / 736f)), p736.drawWidth);
        assertEquals(480, p736.drawHeight);
        assertEquals(0f, p736.sourceCrop.top, 0.001f);
        assertEquals(1f, p736.sourceCrop.bottom, 0.001f);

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
        assertTrue("Expected bottom >= 0.90 for car arrow, got " + mainCrop.bottom, mainCrop.bottom >= 0.90f);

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
                    50, ys[i], 100, 100, 100, 72, 85, 60, 55, 8, false, false, false, false, false);
            HudNavConfig.HudRect r = cfg.computeHudRect(1440, 480);
            assertEquals(1440, r.width);
            assertEquals(480, r.height);
            assertEquals(expected100[i], r.top);
        }

        // At 76% height (365px): centerTop = (480 - 365) / 2 = 57; -50 -> 57 - 120 = -63; +50 -> 57 + 120 = 177
        HudNavConfig mid76 = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, 0, 54, 76, 100, 72, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig up76 = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, -50, 54, 76, 100, 72, 85, 60, 55, 8, false, false, false, false, false);
        HudNavConfig down76 = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, 50, 54, 76, 100, 72, 85, 60, 55, 8, false, false, false, false, false);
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
    public void blackCrushMatrixKeysDarkLandToTransparentWhileKeepingRoadsOpaqueAndBoosted() {
        float[] m100 = HudNavConfig.buildBlackCrushMatrix(55, 100);
        float[] m130 = HudNavConfig.buildBlackCrushMatrix(55, 130);
        float[] m180 = HudNavConfig.buildBlackCrushMatrix(55, 180);

        // Waze Always-Dark land RGB(28, 38, 52) & parks RGB(36, 48, 58) -> transparent alpha = 0
        float[] land = applyMatrixRgba(m130, 28f, 38f, 52f, 255f);
        assertEquals("Expected transparent alpha=0 for Waze dark land", 0f, land[3], 0.1f);
        float[] park = applyMatrixRgba(m130, 36f, 48f, 58f, 255f);
        assertEquals("Expected transparent alpha=0 for Waze dark park", 0f, park[3], 0.1f);

        // Muted Waze roads RGB(65, 65, 65) & RGB(65, 75, 92) stay 100% opaque (alpha=255) and lift with boost
        float[] greyRoad = applyMatrixRgba(m130, 65f, 65f, 65f, 255f);
        assertEquals("Expected opaque alpha=255 for RGB 65 road", 255f, greyRoad[3], 0.1f);
        float[] street100 = applyMatrixRgba(m100, 65f, 75f, 92f, 255f);
        float[] street130 = applyMatrixRgba(m130, 65f, 75f, 92f, 255f);
        float[] street180 = applyMatrixRgba(m180, 65f, 75f, 92f, 255f);
        assertEquals(255f, street130[3], 0.1f);
        assertTrue("Expected 130% boost brighter than 100%", street130[1] > street100[1] + 10f);
        assertTrue("Expected 180% boost brighter than 130%", street180[1] > street130[1] + 20f);

        // Brightness boost works even when blackCrush == 0 (no alpha keying)
        float[] noCrushBoost = HudNavConfig.buildBlackCrushMatrix(0, 140);
        float[] lifted = applyMatrixRgba(noCrushBoost, 80f, 100f, 120f, 255f);
        assertEquals(112f, lifted[0], 0.5f);
        assertEquals(140f, lifted[1], 0.5f);
        assertEquals(168f, lifted[2], 0.5f);
        assertEquals(255f, lifted[3], 0.1f);

        // Waze vivid cyan & purple route lines remain solid opaque and bright
        float[] cyanRoute = applyMatrixRgba(m130, 50f, 210f, 255f, 255f);
        assertTrue("Expected vivid cyan G > 220, got " + cyanRoute[1], cyanRoute[1] > 220f);
        assertTrue("Expected vivid cyan B > 240, got " + cyanRoute[2], cyanRoute[2] > 240f);
        assertEquals(255f, cyanRoute[3], 0.1f);

        float[] purpleRoute = applyMatrixRgba(m130, 155f, 80f, 255f, 255f);
        assertTrue("Expected vivid purple R > 180, got " + purpleRoute[0], purpleRoute[0] > 180f);
        assertTrue("Expected vivid purple B > 240, got " + purpleRoute[2], purpleRoute[2] > 240f);
        assertEquals(255f, purpleRoute[3], 0.1f);
    }

    @Test
    public void sideViewCutoutMapsDisplay3BoundsIntoMapPanelLocalSpace() {
        // Waze panel centered at x=378..1061 (w=683, h=384) on 1440x480 Display 3
        int originX = 378;
        int originY = 0;
        int panelW = 683;
        int panelH = 384;

        // 1. Far-left blind-spot camera (x=0..300) does not intersect Waze panel -> null
        assertEquals(null, HudNavWindow.computeLocalCutoutRect(
                new HudNavConfig.HudRect(0, 40, 300, 260), originX, originY, panelW, panelH, 6));

        // 2. Left blind-spot camera overlapping panel left edge (x=100..450, y=40..300) with 6px margin:
        //    expanded display rect = [94..456, 34..306] -> local = [0..78, 34..306]
        HudNavConfig.HudRect leftCut = HudNavWindow.computeLocalCutoutRect(
                new HudNavConfig.HudRect(100, 40, 350, 260), originX, originY, panelW, panelH, 6);
        assertEquals(0, leftCut.left);
        assertEquals(34, leftCut.top);
        assertEquals(78, leftCut.width);
        assertEquals(272, leftCut.height);

        // 3. Right blind-spot camera overlapping panel right edge (x=960..1360, y=20..400) with 6px margin:
        //    expanded display rect = [954..1366, 14..406] -> local = [576..683, 14..384]
        HudNavConfig.HudRect rightCut = HudNavWindow.computeLocalCutoutRect(
                new HudNavConfig.HudRect(960, 20, 400, 380), originX, originY, panelW, panelH, 6);
        assertEquals(576, rightCut.left);
        assertEquals(14, rightCut.top);
        assertEquals(107, rightCut.width);
        assertEquals(370, rightCut.height);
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

    @Test
    public void cutoutAlphaByteClampsAndTracksSmoothFadeOut() {
        assertEquals(0, HudNavWindow.computeCutoutAlphaByte(Float.NaN));
        assertEquals(0, HudNavWindow.computeCutoutAlphaByte(-0.5f));
        assertEquals(0, HudNavWindow.computeCutoutAlphaByte(0f));
        assertEquals(64, HudNavWindow.computeCutoutAlphaByte(0.25f));
        assertEquals(128, HudNavWindow.computeCutoutAlphaByte(0.5f));
        assertEquals(191, HudNavWindow.computeCutoutAlphaByte(0.75f));
        assertEquals(255, HudNavWindow.computeCutoutAlphaByte(1f));
        assertEquals(255, HudNavWindow.computeCutoutAlphaByte(1.5f));
    }

    @Test
    public void dualDayAndNightBrightnessBoostRoundTripsAndFallsBackFromLegacyJson() {
        HudNavConfig def = HudNavConfig.defaults();
        assertEquals(100, def.brightnessBoostDayPct);
        assertEquals(158, def.brightnessBoostNightPct);
        assertEquals(100, def.effectiveBrightnessBoostPct(false));
        assertEquals(158, def.effectiveBrightnessBoostPct(true));

        HudNavConfig custom = new HudNavConfig(
                true, HudNavConfig.CROP_SPLIT_LEFT_RAIL,
                HudNavConfig.POS_CENTER, HudNavConfig.SIZE_MEDIUM, HudNavConfig.VERT_MIDDLE,
                50, -20, 100, 80, 100, 72, 50,
                85, 60, 55, 165, 115, 8,
                false, false, false, false, false, 296);
        HudNavConfig parsed = HudNavConfig.fromJson(custom.toJson());
        assertEquals(165, parsed.brightnessBoostDayPct);
        assertEquals(115, parsed.brightnessBoostNightPct);
        assertEquals(165, parsed.effectiveBrightnessBoostPct(false));
        assertEquals(115, parsed.effectiveBrightnessBoostPct(true));

        // Legacy payload with only brightnessBoostPct populates day boost and keeps default night boost (158%)
        HudNavConfig legacy = HudNavConfig.fromJson("{\"enabled\":true,\"brightnessBoostPct\":150}");
        assertEquals(150, legacy.brightnessBoostDayPct);
        assertEquals(HudNavConfig.DEFAULT_BRIGHTNESS_BOOST_NIGHT_PCT, legacy.brightnessBoostNightPct);
    }

    @Test
    public void hudMirrorDimensionsScaleDownAndKeepEvenAspect() {
        // 2560x1600 Zeekr center screen scaled down to <= 1920x1080 -> 1728x1080 (exact 16:10, both even)
        int[] d1 = HudMirror.computeMirrorDimensions(2560, 1600, 1920, 1080);
        assertEquals(1728, d1[0]);
        assertEquals(1080, d1[1]);
        assertEquals(0, d1[0] % 2);
        assertEquals(0, d1[1] % 2);

        // 1920x1080 stays 1:1
        int[] d2 = HudMirror.computeMirrorDimensions(1920, 1080, 1920, 1080);
        assertEquals(1920, d2[0]);
        assertEquals(1080, d2[1]);
    }

    @Test
    public void mirrorCanvasDefaultsToFullScreenContainAndPreservesCarBoundsOnPhoneSync() {
        // 1. Default Mirror canvas is 100% x 100% full screen with true 1:1 contain inside 70% HUD height (336px)
        HudNavConfig def = HudNavConfig.defaults();
        assertEquals(100, def.mirrorCanvasWidthPct);
        assertEquals(100, def.mirrorCanvasHeightPct);
        HudNavConfig.ViewportProjection full = def.computeMirrorViewportProjection(1728, 1080, 1440, 480);
        assertEquals(Math.round(1728f * (336f / 1080f)), full.drawWidth);
        assertEquals(336, full.drawHeight);
        assertEquals(0f, full.sourceCrop.left, 0.001f);
        assertEquals(1f, full.sourceCrop.right, 0.001f);
        assertEquals(0f, full.sourceCrop.top, 0.001f);
        assertEquals(1f, full.sourceCrop.bottom, 0.001f);

        // 2. Custom dragged Display 0 box round-trips cleanly and NEVER gets re-cropped even if AA zoom/width are set!
        int[] pcts = HudNavConfig.screenRectToCanvas(2560, 1600, 256, 160, 1536, 1120);
        assertEquals(60, pcts[2]);
        assertEquals(70, pcts[3]);
        HudNavConfig withAaSliders = HudNavConfig.fromJson(
                "{\"widthPct\":45,\"heightPct\":75,\"mapZoomPct\":180,\"cropFocusYPct\":95,\"posXPct\":0,\"posYPct\":0}",
                def).withMirrorCanvas(pcts[0], pcts[1], pcts[2], pcts[3]);
        HudNavConfig.HudRect sr = withAaSliders.canvasToScreenRect(2560, 1600);
        assertEquals(1536, sr.width);
        assertEquals(1120, sr.height);
        HudNavConfig.ViewportProjection cropped = withAaSliders.computeMirrorViewportProjection(1728, 1080, 1440, 480);
        assertEquals(0.60f, cropped.sourceCrop.width(), 0.005f);
        assertEquals(0.70f, cropped.sourceCrop.height(), 0.005f);
        assertEquals(360, cropped.drawHeight); // 75% of 480px (non-cropping HUD size)
        assertEquals(0, cropped.drawLeft); // posXPct=0 -> far left

        // 3. Canvas transform maps selected crop corners exactly to (0,0)..(drawWidth,drawHeight)
        HudNavConfig resized = withAaSliders.withMirrorCanvasAndFullSize(52, 85, 25, 20);
        assertEquals(100, resized.heightPct);
        HudNavConfig.ViewportProjection boxProj = resized.computeMirrorViewportProjection(1728, 1080, 1440, 480);
        assertEquals(480, boxProj.drawHeight);
        assertEquals(960, boxProj.drawWidth);
        float[] xf = HudNavWindow.computeMirrorCanvasTransform(
                1440f, 480f, boxProj.drawWidth, boxProj.drawHeight, boxProj.sourceCrop);
        assertEquals(0f, xf[0] * (boxProj.sourceCrop.left * 1440f + xf[2]), 0.01f);
        assertEquals(0f, xf[1] * (boxProj.sourceCrop.top * 480f + xf[3]), 0.01f);
        assertEquals(boxProj.drawWidth, xf[0] * (boxProj.sourceCrop.right * 1440f + xf[2]), 0.05f);
        assertEquals(boxProj.drawHeight, xf[1] * (boxProj.sourceCrop.bottom * 480f + xf[3]), 0.05f);

        // 4. External phone hud_cfg JSON omitting mirrorCanvas* preserves car's dragged capture box
        HudNavConfig synced = HudNavConfig.fromJson(
                "{\"opacityPct\":92,\"brightnessBoostDayPct\":150,\"brightnessBoostNightPct\":112}",
                withAaSliders);
        assertEquals(92, synced.opacityPct);
        assertEquals(150, synced.brightnessBoostDayPct);
        assertEquals(112, synced.brightnessBoostNightPct);
        assertEquals(60, synced.mirrorCanvasWidthPct);
        assertEquals(70, synced.mirrorCanvasHeightPct);
        assertEquals(pcts[0], synced.mirrorCanvasXPct);
        assertEquals(pcts[1], synced.mirrorCanvasYPct);
    }

    @Test
    public void savedMirrorCanvasPersistsAcrossFullScreenSwitchesAndRestoresFromPhone() {
        // 1. Saving a custom Waze split-screen crop preserves user heightPct (70%) and stores savedMirrorCanvas*
        HudNavConfig saved = HudNavConfig.defaults().withSavedMirrorCanvas(12, 34, 58, 76);
        assertEquals(70, saved.heightPct);
        assertTrue(saved.hasSavedMirrorCanvas());
        assertEquals(12, saved.mirrorCanvasXPct);
        assertEquals(34, saved.mirrorCanvasYPct);
        assertEquals(58, saved.mirrorCanvasWidthPct);
        assertEquals(76, saved.mirrorCanvasHeightPct);
        assertEquals(58, saved.savedMirrorCanvasWidthPct);
        assertEquals(76, saved.savedMirrorCanvasHeightPct);

        // 2. Round-trip JSON persists both active and saved custom crop
        HudNavConfig persisted = HudNavConfig.fromJson(saved.toJson());
        assertTrue(persisted.hasSavedMirrorCanvas());
        assertEquals(58, persisted.savedMirrorCanvasWidthPct);
        assertEquals(76, persisted.savedMirrorCanvasHeightPct);

        // 3. Switching active capture to Full screen (from car or phone) NEVER erases savedMirrorCanvas*
        HudNavConfig fullFromPhone = HudNavConfig.fromJson(
                "{\"mirrorCanvasXPct\":50,\"mirrorCanvasYPct\":50,\"mirrorCanvasWidthPct\":100,\"mirrorCanvasHeightPct\":100}",
                persisted);
        assertEquals(100, fullFromPhone.mirrorCanvasWidthPct);
        assertEquals(100, fullFromPhone.mirrorCanvasHeightPct);
        assertTrue(fullFromPhone.hasSavedMirrorCanvas());
        assertEquals(12, fullFromPhone.savedMirrorCanvasXPct);
        assertEquals(58, fullFromPhone.savedMirrorCanvasWidthPct);

        // 4. Phone sending useSavedMirrorCanvas=true restores the saved custom Waze crop in 1 tap
        HudNavConfig restored = HudNavConfig.fromJson(
                "{\"useSavedMirrorCanvas\":true,\"heightPct\":70,\"posYPct\":-23}",
                fullFromPhone);
        assertEquals(12, restored.mirrorCanvasXPct);
        assertEquals(34, restored.mirrorCanvasYPct);
        assertEquals(58, restored.mirrorCanvasWidthPct);
        assertEquals(76, restored.mirrorCanvasHeightPct);
        assertEquals(70, restored.heightPct);
        assertEquals(-23, restored.posYPct);

        // 5. Local helper withActiveSavedMirrorCanvas also restores cleanly
        HudNavConfig localRestored = fullFromPhone.withActiveSavedMirrorCanvas();
        assertEquals(12, localRestored.mirrorCanvasXPct);
        assertEquals(58, localRestored.mirrorCanvasWidthPct);
    }

    @Test
    public void hudMirrorBtAutoStartGateRespectsGuardsAndCooldown() {
        long cd = HudMirror.BT_AUTO_COOLDOWN_MS;
        // First connect when enabled and idle -> allowed
        assertTrue(HudMirror.shouldAutoStartOnBt(true, false, false, false, false, 10_000L, 0L, cd));
        // Disabled -> blocked
        assertFalse(HudMirror.shouldAutoStartOnBt(false, false, false, false, false, 10_000L, 0L, cd));
        // User exited -> blocked
        assertFalse(HudMirror.shouldAutoStartOnBt(true, true, false, false, false, 10_000L, 0L, cd));
        // Mirror already active -> blocked
        assertFalse(HudMirror.shouldAutoStartOnBt(true, false, true, false, false, 10_000L, 0L, cd));
        // Consent dialog already launching -> blocked
        assertFalse(HudMirror.shouldAutoStartOnBt(true, false, false, true, false, 10_000L, 0L, cd));
        // OpenZeekr AA TCP active -> blocked
        assertFalse(HudMirror.shouldAutoStartOnBt(true, false, false, false, true, 10_000L, 0L, cd));
        // Within 30s cooldown -> blocked
        assertFalse(HudMirror.shouldAutoStartOnBt(true, false, false, false, false, 25_000L, 10_000L, cd));
        // At/after 30s cooldown -> allowed again
        assertTrue(HudMirror.shouldAutoStartOnBt(true, false, false, false, false, 40_000L, 10_000L, cd));
    }

    private static float[] applyMatrixRgba(float[] m, float r, float g, float b, float a) {
        float outR = Math.max(0f, Math.min(255f, m[0] * r + m[1] * g + m[2] * b + m[3] * a + m[4]));
        float outG = Math.max(0f, Math.min(255f, m[5] * r + m[6] * g + m[7] * b + m[8] * a + m[9]));
        float outB = Math.max(0f, Math.min(255f, m[10] * r + m[11] * g + m[12] * b + m[13] * a + m[14]));
        float outA = Math.max(0f, Math.min(255f, m[15] * r + m[16] * g + m[17] * b + m[18] * a + m[19]));
        return new float[]{outR, outG, outB, outA};
    }
}
