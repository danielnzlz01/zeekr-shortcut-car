/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.alarm;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

public class UsbVideoExporterTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void sendUsbPhotoOverChannelPassesTagsBeforeFilename() {
        AtomicReference<String> capturedTags = new AtomicReference<>();
        AtomicReference<String> capturedFilename = new AtomicReference<>();
        AlertChannel stub = new AlertChannel() {
            @Override
            public String name() {
                return "stub";
            }

            @Override
            public boolean ready() {
                return true;
            }

            @Override
            public Kind blockedReason() {
                return Kind.OK;
            }

            @Override
            public Result sendText(String title, String body) {
                return Result.ok();
            }

            @Override
            public Result sendPhoto(String title, String caption, byte[] jpeg) {
                return Result.ok();
            }

            @Override
            public Result sendPhoto(String title, String caption, byte[] jpeg, String tags, String filename, int priority) {
                capturedTags.set(tags);
                capturedFilename.set(filename);
                return Result.ok();
            }
        };

        String expectedTags = SnapshotCommands.usbPhotoReplyTags("req_123", true);
        SnapshotCommands.sendUsbPhotoOverChannel(
                stub, "USB Photo · shot.jpg", "caption", new byte[]{1, 2, 3}, expectedTags, "shot.jpg");

        assertEquals(expectedTags, capturedTags.get());
        assertEquals("shot.jpg", capturedFilename.get());
    }

    @Test
    public void usbPhotoListIncludesUsbMountedFlag() throws Exception {
        JsonObject missing = JsonParser.parseString(SnapshotCommands.buildUsbPhotoListJson(null, 24)).getAsJsonObject();
        assertFalse(missing.get("usbMounted").getAsBoolean());
        assertEquals(0, missing.getAsJsonArray("files").size());

        File dir = tmp.newFolder("empty_photos");
        JsonObject mountedEmpty = JsonParser.parseString(SnapshotCommands.buildUsbPhotoListJson(dir, 24)).getAsJsonObject();
        assertTrue(mountedEmpty.get("usbMounted").getAsBoolean());
        assertEquals(0, mountedEmpty.getAsJsonArray("files").size());
    }

    @Test
    public void btVideoCommandsParseGuardTraversalAndAreBluetoothOnly() {
        long now = 1_733_000_100L;

        SnapshotCommands.CommandSpec list = SnapshotCommands.CommandSpec.parseDirectJson(
                "{\"cmd\":\"usb_video_list\",\"reqId\":\"vl_1\",\"limit\":20,\"ts\":1733000095}", now, false);
        assertNotNull(list);
        assertEquals(SnapshotCommands.CommandKind.USB_VIDEO_LIST, list.kind);

        SnapshotCommands.CommandSpec thumb = SnapshotCommands.CommandSpec.parseDirectJson(
                "{\"cmd\":\"usb_video_thumb\",\"reqId\":\"vt_1\",\"file\":\"20261215_surround.mp4\",\"posMs\":15000,\"view\":\"front\",\"ts\":1733000095}",
                now, false);
        assertNotNull(thumb);
        assertEquals(SnapshotCommands.CommandKind.USB_VIDEO_THUMB, thumb.kind);
        assertEquals(SnapshotCommands.ViewMode.FRONT, thumb.view);

        assertNull(SnapshotCommands.CommandSpec.parseDirectJson(
                "{\"cmd\":\"usb_video_thumb\",\"reqId\":\"vt_bad\",\"file\":\"../secret.mp4\",\"ts\":1733000095}",
                now, false));
        assertNull(SnapshotCommands.CommandSpec.parseDirectJson(
                "{\"cmd\":\"usb_video_clip\",\"reqId\":\"vc_bad\",\"file\":\"photo.jpg\",\"ts\":1733000095}",
                now, false));

        SnapshotCommands.CommandSpec clip = SnapshotCommands.CommandSpec.parseDirectJson(
                "{\"cmd\":\"usb_video_clip\",\"reqId\":\"vc_1\",\"file\":\"20261215_surround.mp4\",\"startMs\":10000,\"durationMs\":30000,\"ts\":1733000095}",
                now, false);
        assertNotNull(clip);
        assertEquals(SnapshotCommands.CommandKind.USB_VIDEO_CLIP, clip.kind);

        SnapshotCommands.CommandSpec chunkByClip = SnapshotCommands.CommandSpec.parseDirectJson(
                "{\"cmd\":\"usb_video_chunk\",\"reqId\":\"vk_1\",\"clipId\":\"clip_abc12345\",\"offset\":0,\"length\":524288,\"ts\":1733000095}",
                now, false);
        assertNotNull(chunkByClip);
        assertEquals(SnapshotCommands.CommandKind.USB_VIDEO_CHUNK, chunkByClip.kind);

        SnapshotCommands.CommandSpec chunkByFile = SnapshotCommands.CommandSpec.parseDirectJson(
                "{\"cmd\":\"usb_video_chunk\",\"reqId\":\"vk_2\",\"file\":\"20261215_surround.mp4\",\"offset\":0,\"length\":524288,\"ts\":1733000095}",
                now, false);
        assertNotNull(chunkByFile);

        assertNull(SnapshotCommands.CommandSpec.parseDirectJson(
                "{\"cmd\":\"usb_video_chunk\",\"reqId\":\"vk_bad\",\"offset\":0,\"ts\":1733000095}",
                now, false));

        // BT-only & parked BT whitelist checks
        assertTrue(SnapshotCommands.isBluetoothOnlyCommand(SnapshotCommands.CommandKind.USB_VIDEO_LIST));
        assertTrue(SnapshotCommands.isBluetoothOnlyCommand(SnapshotCommands.CommandKind.USB_VIDEO_THUMB));
        assertTrue(SnapshotCommands.isBluetoothOnlyCommand(SnapshotCommands.CommandKind.USB_VIDEO_CLIP));
        assertTrue(SnapshotCommands.isBluetoothOnlyCommand(SnapshotCommands.CommandKind.USB_VIDEO_CHUNK));
        assertFalse(SnapshotCommands.isBluetoothOnlyCommand(SnapshotCommands.CommandKind.USB_LIST));
        assertFalse(SnapshotCommands.isBluetoothOnlyCommand(SnapshotCommands.CommandKind.USB_PHOTO));

        assertTrue(SnapshotCommands.isAllowedOnParkedBtBridge(SnapshotCommands.CommandKind.USB_LIST));
        assertTrue(SnapshotCommands.isAllowedOnParkedBtBridge(SnapshotCommands.CommandKind.USB_PHOTO));
        assertTrue(SnapshotCommands.isAllowedOnParkedBtBridge(SnapshotCommands.CommandKind.USB_VIDEO_LIST));
        assertTrue(SnapshotCommands.isAllowedOnParkedBtBridge(SnapshotCommands.CommandKind.USB_VIDEO_CHUNK));
        assertFalse(SnapshotCommands.isAllowedOnParkedBtBridge(SnapshotCommands.CommandKind.SNAP));

        // Timeouts
        assertEquals(28L, CarBtBridgeServer.timeoutSecondsFor(SnapshotCommands.CommandKind.USB_PHOTO));
        assertEquals(28L, CarBtBridgeServer.timeoutSecondsFor(SnapshotCommands.CommandKind.USB_VIDEO_LIST));
        assertEquals(28L, CarBtBridgeServer.timeoutSecondsFor(SnapshotCommands.CommandKind.USB_VIDEO_THUMB));
        assertEquals(28L, CarBtBridgeServer.timeoutSecondsFor(SnapshotCommands.CommandKind.USB_VIDEO_CLIP));
        assertEquals(18L, CarBtBridgeServer.timeoutSecondsFor(SnapshotCommands.CommandKind.USB_VIDEO_CHUNK));

        // Park spot 4-cam surround photo command
        SnapshotCommands.CommandSpec parkPhoto = SnapshotCommands.CommandSpec.parseDirectJson(
                "{\"cmd\":\"park_photo\",\"reqId\":\"pp_1\",\"ts\":1733000095}", now, false);
        assertNotNull(parkPhoto);
        assertEquals(SnapshotCommands.CommandKind.PARK_PHOTO, parkPhoto.kind);
        assertTrue(SnapshotCommands.isAllowedOnParkedBtBridge(SnapshotCommands.CommandKind.PARK_PHOTO));
        assertFalse(SnapshotCommands.isBluetoothOnlyCommand(SnapshotCommands.CommandKind.PARK_PHOTO));
        assertEquals(28L, CarBtBridgeServer.timeoutSecondsFor(SnapshotCommands.CommandKind.PARK_PHOTO));

        byte[] sampleJpeg = new byte[]{1, 2, 3};
        assertTrue(SnapshotCommands.isParkPhotoFresh(sampleJpeg, 10_000L, 10_000L + 60_000L));
        assertFalse(SnapshotCommands.isParkPhotoFresh(sampleJpeg, 10_000L, 10_000L + SnapshotCommands.PARK_PHOTO_TTL_MS + 1L));
        assertFalse(SnapshotCommands.isParkPhotoFresh(null, 10_000L, 20_000L));

        JsonObject meta = JsonParser.parseString(
                SnapshotCommands.buildParkPhotoMetaJson(1733000095L, 19.4326, -99.1332, 145000, true)
        ).getAsJsonObject();
        assertEquals(1733000095L, meta.get("tsSec").getAsLong());
        assertEquals(19.4326, meta.get("lat").getAsDouble(), 0.0001);
        assertEquals(145000, meta.get("bytes").getAsInt());
        assertTrue(meta.get("cached").getAsBoolean());
    }

    @Test
    public void videoListAndChunkReaderHandleLocksSortingAndEof() throws Exception {
        File dir = tmp.newFolder("usb_videos");
        File older = new File(dir, "20261215_100000_surround.mp4");
        File newer = new File(dir, "20261215_100500_surround.mp4");
        File note = new File(dir, "locked.txt");

        byte[] content = new byte[1000];
        for (int i = 0; i < content.length; i++) content[i] = (byte) (i & 0xFF);
        try (FileOutputStream fos = new FileOutputStream(older)) { fos.write(new byte[]{1, 2, 3, 4}); }
        try (FileOutputStream fos = new FileOutputStream(newer)) { fos.write(content); }
        try (FileOutputStream fos = new FileOutputStream(note)) { fos.write("20261215_100500_surround.mp4\n".getBytes()); }
        older.setLastModified(1_700_000_000_000L);
        newer.setLastModified(1_700_000_300_000L);

        String json = UsbVideoExporter.buildVideoListJson(
                dir,
                Collections.singleton("20261215_100500_surround.mp4"),
                24,
                f -> f.getName().contains("100500") ? 300 : 120);

        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        assertTrue(root.get("usbMounted").getAsBoolean());
        JsonArray files = root.getAsJsonArray("files");
        assertEquals(2, files.size());

        JsonObject first = files.get(0).getAsJsonObject();
        assertEquals("20261215_100500_surround.mp4", first.get("name").getAsString());
        assertEquals(300, first.get("durationSec").getAsInt());
        assertTrue(first.get("locked").getAsBoolean());

        JsonObject second = files.get(1).getAsJsonObject();
        assertEquals("20261215_100000_surround.mp4", second.get("name").getAsString());
        assertEquals(120, second.get("durationSec").getAsInt());
        assertFalse(second.get("locked").getAsBoolean());

        // Chunked reading
        UsbVideoExporter.ChunkResult c1 = UsbVideoExporter.readChunk(newer, 0L, 400);
        assertNotNull(c1);
        assertEquals(400, c1.bytes.length);
        assertEquals(1000L, c1.totalBytes);
        assertFalse(c1.eof);

        UsbVideoExporter.ChunkResult c2 = UsbVideoExporter.readChunk(newer, 400L, 400);
        assertNotNull(c2);
        assertEquals(400, c2.bytes.length);
        assertFalse(c2.eof);

        UsbVideoExporter.ChunkResult c3 = UsbVideoExporter.readChunk(newer, 800L, 400);
        assertNotNull(c3);
        assertEquals(200, c3.bytes.length);
        assertTrue(c3.eof);

        byte[] reassembled = new byte[1000];
        System.arraycopy(c1.bytes, 0, reassembled, 0, 400);
        System.arraycopy(c2.bytes, 0, reassembled, 400, 400);
        System.arraycopy(c3.bytes, 0, reassembled, 800, 200);
        assertArrayEquals(content, reassembled);

        assertNull(UsbVideoExporter.readChunk(newer, 1000L, 400));
        assertNull(UsbVideoExporter.readChunk(newer, -1L, 400));
    }

    @Test
    public void factorySentryEventOffsetAccountsForPreRollAndEvcamUsesClipStart() throws Exception {
        File usbRoot = tmp.newFolder("usb_root");
        File aparkDir = new File(usbRoot, "DVR/APARK/2026-12-17_11_58_43");
        assertTrue(aparkDir.mkdirs());
        File alertClip = new File(aparkDir, "2026-12-17_11_58_43_alert_360.mp4");
        try (FileOutputStream fos = new FileOutputStream(alertClip)) {
            fos.write(new byte[]{1, 2, 3, 4});
        }
        long triggerSec = UsbVideoExporter.parseTimestampSecFromFileName(alertClip.getName());
        assertTrue(triggerSec > 0L);
        // Simulate real Zeekr Factory Sentry 121s clip: starts at trigger-61s (11:57:42), ends at trigger+60s (11:59:43).
        alertClip.setLastModified((triggerSec + 60L) * 1000L);

        String json = UsbVideoExporter.findEventVideoJson(
                usbRoot, null, Collections.emptySet(), triggerSec, 180, false, f -> 121);
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        assertTrue(root.get("found").getAsBoolean());
        assertEquals("factory_sentry", root.get("source").getAsString());
        assertEquals(61_000L, root.get("eventPosMs").getAsLong());
        assertEquals(61_000L, root.get("suggestedPosMs").getAsLong());

        // Fallback when file mtime drifted (e.g. copied file): uses min(60, dur/2) = 60s pre-roll!
        alertClip.setLastModified((triggerSec + 86_400L) * 1000L);
        String jsonCopied = UsbVideoExporter.findEventVideoJson(
                usbRoot, null, Collections.emptySet(), triggerSec, 180, false, f -> 121);
        JsonObject rootCopied = JsonParser.parseString(jsonCopied).getAsJsonObject();
        assertEquals(60_000L, rootCopied.get("eventPosMs").getAsLong());

        // EVCam continuous clip: filename timestamp is clip START, so event +45s lands at 45_000 ms!
        File evcamDir = tmp.newFolder("evcam_videos");
        File evClip = new File(evcamDir, "20261217_115800_surround.mp4");
        try (FileOutputStream fos = new FileOutputStream(evClip)) {
            fos.write(new byte[]{1, 2, 3, 4});
        }
        long evStart = UsbVideoExporter.parseTimestampSecFromFileName(evClip.getName());
        String evJson = UsbVideoExporter.findEventVideoJson(
                null, evcamDir, Collections.emptySet(), evStart + 45L, 180, false, f -> 180);
        JsonObject evRoot = JsonParser.parseString(evJson).getAsJsonObject();
        assertTrue(evRoot.get("found").getAsBoolean());
        assertEquals("evcam", evRoot.get("source").getAsString());
        assertEquals(45_000L, evRoot.get("eventPosMs").getAsLong());
    }
}
