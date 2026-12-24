/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM unit tests for the Radxa ({@code aa-proxy-rs}) Stage 3 HUD pipeline:
 * {@link MpegTsH264Demuxer}, {@link RadxaHudClient} discovery helpers, and
 * {@link HudNavConfig} right-margin cluster crop math.
 */
public class RadxaHudTest {

    private static final int PMT_PID = 0x1000;
    private static final int ES_PID = 0x0100;

    @Test
    public void demuxer_parsesPatPmtNullsPtsSpsPpsAndMultiPacketFrames() {
        List<byte[]> configs = new ArrayList<>();
        List<Long> ptsList = new ArrayList<>();
        List<byte[]> frames = new ArrayList<>();

        MpegTsH264Demuxer demuxer = new MpegTsH264Demuxer(new MpegTsH264Demuxer.Listener() {
            @Override
            public void onVideoConfig(int width, int height, byte[] spsPps) {
                assertEquals(800, width);
                assertEquals(480, height);
                configs.add(spsPps);
            }

            @Override
            public void onVideoFrame(long ptsUs, byte[] accessUnit) {
                ptsList.add(ptsUs);
                frames.add(accessUnit);
            }
        }, 800, 480);

        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        // Leading null packets (simulating idle aa-proxy-rs before AA connects)
        stream.write(makeNullPacket(), 0, 188);
        stream.write(makeNullPacket(), 0, 188);
        // PAT + PMT
        stream.write(makePat(0), 0, 188);
        stream.write(makePmt(0), 0, 188);

        // PES #1: SPS (type 7) + PPS (type 8) + IDR (type 5) spanning >2 TS packets (400 bytes)
        byte[] sps = new byte[]{0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F, 0x11, 0x22};
        byte[] pps = new byte[]{0x00, 0x00, 0x00, 0x01, 0x68, (byte) 0xCE, 0x3C, (byte) 0x80};
        byte[] idr = new byte[360];
        idr[0] = 0x00;
        idr[1] = 0x00;
        idr[2] = 0x00;
        idr[3] = 0x01;
        idr[4] = 0x65; // IDR slice (nalType=5)
        for (int i = 5; i < idr.length; i++) idr[i] = (byte) (i & 0x7F);
        byte[] au1 = concat(sps, pps, idr);
        writeVideoPes(stream, 90_000L, au1); // 1.0 s

        // PES #2: P-frame (nalType=1) at 1.033333 s (93_000 ticks)
        byte[] pFrame = new byte[]{0x00, 0x00, 0x01, 0x41, 0x09, 0x0A, 0x0B, 0x0C};
        writeVideoPes(stream, 93_000L, pFrame);

        // Feed in awkward 17-byte chunks to verify partial packet reassembly.
        byte[] all = stream.toByteArray();
        for (int off = 0; off < all.length; off += 17) {
            demuxer.feed(all, off, Math.min(17, all.length - off));
        }
        demuxer.flush();

        assertEquals(PMT_PID, demuxer.getPmtPid());
        assertEquals(ES_PID, demuxer.getVideoPid());
        assertEquals(1, configs.size());
        assertArrayEquals(concat(sps, pps), configs.get(0));
        assertEquals(2, frames.size());
        assertEquals(1_000_000L, ptsList.get(0).longValue());
        assertEquals((93_000L * 1000L) / 90L, ptsList.get(1).longValue());
        assertArrayEquals(au1, frames.get(0));
        assertArrayEquals(pFrame, frames.get(1));
    }

    @Test
    public void demuxer_midStreamJoinAndGarbageResyncWorkWithoutPatPmt() {
        List<byte[]> frames = new ArrayList<>();
        MpegTsH264Demuxer demuxer = new MpegTsH264Demuxer(new MpegTsH264Demuxer.Listener() {
            @Override
            public void onVideoConfig(int width, int height, byte[] spsPps) {
            }

            @Override
            public void onVideoFrame(long ptsUs, byte[] accessUnit) {
                frames.add(accessUnit);
            }
        }, 800, 480);

        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        // Prepend 7 bytes of stray noise before valid TS packets
        stream.write(new byte[]{0x12, 0x34, 0x56, 0x78, 0x01, 0x02, 0x03}, 0, 7);
        byte[] idr = new byte[]{0x00, 0x00, 0x00, 0x01, 0x65, 0x55, 0x66};
        writeVideoPes(stream, 180_000L, idr);
        stream.write(makeNullPacket(), 0, 188);

        byte[] raw = stream.toByteArray();
        demuxer.feed(raw, 0, raw.length);
        demuxer.flush();

        assertEquals(ES_PID, demuxer.getVideoPid());
        assertEquals(1, frames.size());
        assertArrayEquals(idr, frames.get(0));
    }

    @Test
    public void demuxer_nullPacketsOnlyEmitNothing() {
        List<byte[]> events = new ArrayList<>();
        MpegTsH264Demuxer demuxer = new MpegTsH264Demuxer(new MpegTsH264Demuxer.Listener() {
            @Override
            public void onVideoConfig(int width, int height, byte[] spsPps) {
                events.add(spsPps);
            }

            @Override
            public void onVideoFrame(long ptsUs, byte[] accessUnit) {
                events.add(accessUnit);
            }
        }, 800, 480);

        for (int i = 0; i < 10; i++) {
            demuxer.feed(makeNullPacket(), 0, 188);
        }
        demuxer.flush();
        assertTrue(events.isEmpty());
    }

    @Test
    public void btStreamPreamble_detectsRxfdV2AndLegacyRxts() {
        assertEquals(RadxaHudClient.PROTO_FRAMED_RXFD,
                RadxaHudClient.detectStreamProtocol(new byte[]{'R', 'X', 'F', 'D', 0x02, 0x00}));
        assertEquals(RadxaHudClient.PROTO_LEGACY_RXTS,
                RadxaHudClient.detectStreamProtocol(new byte[]{'R', 'X', 'T', 'S', 0x01, 0x00}));
        assertTrue(RadxaHudClient.verifyPreamble(new byte[]{'R', 'X', 'F', 'D', 0x02, 0x00}));
        assertTrue(RadxaHudClient.verifyPreamble(new byte[]{'R', 'X', 'T', 'S', 0x01, 0x00, 0x47}));
        assertFalse(RadxaHudClient.verifyPreamble(new byte[]{'R', 'X', 'T', 'S', 0x02, 0x00}));
        assertFalse(RadxaHudClient.verifyPreamble(new byte[]{'R', 'X', 'F', 'D', 0x01, 0x00}));
        assertFalse(RadxaHudClient.verifyPreamble(new byte[]{'O', 'Z', 'H', 'D', 0x01, 0x00}));
        assertFalse(RadxaHudClient.verifyPreamble(new byte[]{'R', 'X', 'T'}));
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

            // Chunk 1 starts -> pauses immediately
            assertTrue(coord.acquire());
            assertTrue(coord.isPaused());
            coord.release();

            // Chunk 2 arrives 40 ms later (within 120 ms debounce) -> stays paused, no resume/re-pause!
            Thread.sleep(40L);
            assertFalse(coord.acquire());
            assertTrue(coord.isPaused());
            assertEquals(Arrays.asList(Boolean.TRUE), transitions);

            // Final chunk finishes -> resumes once after 120 ms debounce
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
            // Never call release(): safety timeout must auto-resume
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
        assertEquals(null, HudNavConfig.extractProfile("{\"posYPct\":-23}"));
    }

    @Test
    public void radxaClusterRightTrim_removesZeekr167pxMarginAndKeepsSquarePixels() {
        HudNavConfig cfg = HudNavConfig.defaults();
        HudNavConfig.ViewportProjection proj = cfg.computeViewportProjection(
                true, 800, 480, 1440, 480, RadxaHudClient.ZEEKR_CLUSTER_RIGHT_TRIM_FRAC);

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

    // ------------------------------------------------------------------ Helpers matching aa-proxy-rs/src/mpegts.rs

    private static byte[] makeNullPacket() {
        byte[] pkt = new byte[188];
        Arrays.fill(pkt, (byte) 0xFF);
        pkt[0] = 0x47;
        pkt[1] = 0x1F;
        pkt[2] = (byte) 0xFF;
        pkt[3] = 0x10;
        return pkt;
    }

    private static byte[] makePat(int counter) {
        byte[] payload = new byte[184];
        Arrays.fill(payload, (byte) 0xFF);
        payload[0] = 0x00; // pointer_field
        byte[] sec = new byte[]{
                0x00, (byte) 0xB0, 0x0D, 0x00, 0x01, (byte) 0xC1, 0x00, 0x00,
                0x00, 0x01, (byte) (0xE0 | ((PMT_PID >> 8) & 0x1F)), (byte) (PMT_PID & 0xFF),
                0x00, 0x00, 0x00, 0x00 // dummy CRC (not checked by demuxer)
        };
        System.arraycopy(sec, 0, payload, 1, sec.length);
        return makeTsPacket(0x0000, true, payload, counter);
    }

    private static byte[] makePmt(int counter) {
        byte[] payload = new byte[184];
        Arrays.fill(payload, (byte) 0xFF);
        payload[0] = 0x00; // pointer_field
        byte[] sec = new byte[]{
                0x02, (byte) 0xB0, 0x12, 0x00, 0x01, (byte) 0xC1, 0x00, 0x00,
                (byte) (0xE0 | ((ES_PID >> 8) & 0x1F)), (byte) (ES_PID & 0xFF),
                (byte) 0xF0, 0x00,
                0x1B, // H.264 stream type
                (byte) (0xE0 | ((ES_PID >> 8) & 0x1F)), (byte) (ES_PID & 0xFF),
                (byte) 0xF0, 0x00,
                0x00, 0x00, 0x00, 0x00 // dummy CRC
        };
        System.arraycopy(sec, 0, payload, 1, sec.length);
        return makeTsPacket(PMT_PID, true, payload, counter);
    }

    private static void writeVideoPes(ByteArrayOutputStream out, long pts90k, byte[] annexB) {
        byte[] pts = new byte[]{
                (byte) (0x21 | ((pts90k >> 29) & 0x0E)),
                (byte) ((pts90k >> 22) & 0xFF),
                (byte) (0x01 | ((pts90k >> 14) & 0xFE)),
                (byte) ((pts90k >> 7) & 0xFF),
                (byte) (0x01 | ((pts90k << 1) & 0xFE))
        };
        byte[] pesHdr = new byte[]{
                0x00, 0x00, 0x01, (byte) 0xE0, 0x00, 0x00, (byte) 0x84, (byte) 0x80, 0x05,
                pts[0], pts[1], pts[2], pts[3], pts[4]
        };
        byte[] total = concat(pesHdr, annexB);
        int off = 0;
        int cc = 0;
        boolean first = true;
        while (off < total.length) {
            int take = Math.min(184, total.length - off);
            byte[] chunk = Arrays.copyOfRange(total, off, off + take);
            byte[] pkt = makeTsPacket(ES_PID, first, chunk, cc++ & 0x0F);
            out.write(pkt, 0, pkt.length);
            first = false;
            off += take;
        }
    }

    private static byte[] makeTsPacket(int pid, boolean pusi, byte[] payload, int counter) {
        byte[] pkt = new byte[188];
        Arrays.fill(pkt, (byte) 0xFF);
        pkt[0] = 0x47;
        pkt[1] = (byte) ((pusi ? 0x40 : 0x00) | ((pid >> 8) & 0x1F));
        pkt[2] = (byte) (pid & 0xFF);
        int stuff = 184 - payload.length;
        if (stuff == 0) {
            pkt[3] = (byte) (0x10 | (counter & 0x0F));
            System.arraycopy(payload, 0, pkt, 4, payload.length);
        } else {
            pkt[3] = (byte) (0x30 | (counter & 0x0F));
            pkt[4] = (byte) (stuff - 1);
            if (stuff > 1) {
                pkt[5] = 0x00;
            }
            System.arraycopy(payload, 0, pkt, 4 + stuff, payload.length);
        }
        return pkt;
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            bos.write(p, 0, p.length);
        }
        return bos.toByteArray();
    }
}
