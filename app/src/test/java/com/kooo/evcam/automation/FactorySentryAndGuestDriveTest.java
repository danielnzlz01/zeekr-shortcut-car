package com.kooo.evcam.automation;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.kooo.evcam.alarm.SnapshotCommands;
import com.kooo.evcam.alarm.UsbVideoExporter;
import com.kooo.evcam.hudnav.HudNavProtocol;
import com.kooo.evcam.telemetry.Signal;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for Factory Zeekr Sentry USB video matching, multi-mode Ready-to-Drive defaults,
 * Guest Drive tagging with late-BT auto-revert, and HUD probe protocol constants.
 */
public final class FactorySentryAndGuestDriveTest {

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    private static File writeDummyVideo(File dir, String name, long lastModMs) throws Exception {
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File f = new File(dir, name);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p', 'm', 'p', '4', '2'});
        }
        //noinspection ResultOfMethodCallIgnored
        f.setLastModified(lastModMs);
        return f;
    }

    @Test
    public void sanitizeUsbRelPathRejectsTraversalAndAcceptsNestedMp4() {
        assertEquals("Sentry/20261221/20261221_120000_front.mp4",
                UsbVideoExporter.sanitizeUsbRelPath("usb:Sentry/20261221/20261221_120000_front.mp4"));
        assertEquals("", UsbVideoExporter.sanitizeUsbRelPath("usb:../etc/passwd.mp4"));
        assertEquals("", UsbVideoExporter.sanitizeUsbRelPath("usb:/abs/clip.mp4"));
        assertEquals("", UsbVideoExporter.sanitizeUsbRelPath("usb:Sentry/.hidden.mp4"));
        assertEquals("", UsbVideoExporter.sanitizeUsbRelPath("usb:Sentry/notes.txt"));
        assertEquals("", UsbVideoExporter.sanitizeUsbRelPath("Sentry/no_prefix.mp4"));
    }

    @Test
    public void findEventVideoPrefersFactorySentryOverEvcamAndCollectsSiblings() throws Exception {
        File usbRoot = tmp.newFolder("2F7D-69E5");
        File evcamDir = new File(usbRoot, "DCIM/EVCam_Video");
        File factoryDir = new File(usbRoot, "Sentry/20261221");

        long eventTs = UsbVideoExporter.parseTimestampSecFromFileName("20261221_143020_front.mp4");
        assertTrue(eventTs > 0L);

        writeDummyVideo(evcamDir, "20261221_143000_surround.mp4", (eventTs + 60L) * 1000L);
        File front = writeDummyVideo(factoryDir, "20261221_143005_front.mp4", (eventTs + 45L) * 1000L);
        writeDummyVideo(factoryDir, "20261221_143005_rear.mp4", (eventTs + 45L) * 1000L);

        String json = UsbVideoExporter.findEventVideoJson(
                usbRoot, evcamDir, Collections.singleton("20261221_143000_surround.mp4"),
                eventTs, 180, true, f -> 60);
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();

        assertTrue(root.get("usbMounted").getAsBoolean());
        assertTrue(root.get("found").getAsBoolean());
        assertEquals("factory_sentry", root.get("source").getAsString());
        assertTrue(root.get("name").getAsString().startsWith("usb:Sentry/20261221/"));
        assertTrue(root.has("siblings"));
        JsonArray siblings = root.getAsJsonArray("siblings");
        assertEquals(1, siblings.size());

        // Safe resolution back to disk works for usb: path
        File resolved = UsbVideoExporter.resolveUsbVideoFile(usbRoot, evcamDir, root.get("name").getAsString());
        assertNotNull(resolved);
        assertEquals(front.getParentFile().getCanonicalFile(), resolved.getParentFile().getCanonicalFile());

        // Scan summary excludes EVCam_Video and reports Sentry folder
        JsonObject scan = root.getAsJsonObject("scan");
        assertTrue(scan.get("usbMounted").getAsBoolean());
        assertTrue(scan.getAsJsonArray("folders").toString().contains("Sentry"));
        assertFalse(scan.getAsJsonArray("folders").toString().contains("EVCam_Video"));
    }

    @Test
    public void findEventVideoFallsBackToEvcamWhenNoFactorySentryExists() throws Exception {
        File usbRoot = tmp.newFolder("USB_NO_FACTORY");
        File evcamDir = new File(usbRoot, "DCIM/EVCam_Video");
        long eventTs = UsbVideoExporter.parseTimestampSecFromFileName("20261221_160030.mp4");
        writeDummyVideo(evcamDir, "20261221_160000_surround.mp4", (eventTs + 60L) * 1000L);

        String json = UsbVideoExporter.findEventVideoJson(
                usbRoot, evcamDir, Collections.singleton("20261221_160000_surround.mp4"),
                eventTs, 180, false, f -> 120);
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();

        assertTrue(root.get("found").getAsBoolean());
        assertEquals("evcam", root.get("source").getAsString());
        assertEquals("20261221_160000_surround.mp4", root.get("name").getAsString());
    }

    @Test
    public void readyToDriveSupportsAllModesAndValetOverridesToComfort() {
        ReadyToDrive.Plan sport = ReadyToDrive.evaluateWithMode(
                true, Signal.DRIVE_MODE_SPORT, false, Signal.DRIVE_MODE_STANDARD, false, 0f, false);
        assertEquals(Integer.valueOf(Signal.DRIVE_MODE_SPORT), sport.targetDriveMode);
        assertFalse(sport.applyComfort);

        ReadyToDrive.Plan valetOverridesSport = ReadyToDrive.evaluateWithMode(
                true, Signal.DRIVE_MODE_SPORT, false, Signal.DRIVE_MODE_SPORT, false, 0f, true);
        assertEquals(Integer.valueOf(Signal.DRIVE_MODE_COMFORT), valetOverridesSport.targetDriveMode);
        assertTrue(valetOverridesSport.applyComfort);

        ReadyToDrive.Plan off = ReadyToDrive.evaluateWithMode(
                true, 0, false, Signal.DRIVE_MODE_STANDARD, false, 0f, false);
        assertNull(off.targetDriveMode);
    }

    @Test
    public void tripChargeRecorderTagsGuestDriveAndRevertsOnLateOwnerBt() {
        // Case 1: Full drive with no owner BT -> guestDrive == true
        TripChargeRecorder.Engine guestEngine = new TripChargeRecorder.Engine(1L, 1L);
        guestEngine.setOwnerBtConnected(false);
        guestEngine.step(new TripChargeRecorder.Sample(1_000L, "D", 20f, 100.0f, 80f, 400f, 1, 22f, 25f, false, ""));
        assertTrue(guestEngine.isCurrentTripGuest());
        guestEngine.step(new TripChargeRecorder.Sample(1_120L, "D", 45f, 101.5f, 79f, 395f, 1, 22f, 25f, false, ""));
        TripChargeRecorder.StepOutcome doneGuest = guestEngine.onParkOrSleep(1_130L);
        assertNotNull(doneGuest.completedTrip);
        assertTrue(doneGuest.completedTrip.guestDrive);
        assertTrue(doneGuest.completedTrip.toJson().get("guest").getAsBoolean());
        assertTrue(TripChargeRecorder.TripRecord.fromJson(doneGuest.completedTrip.toJson()).guestDrive);

        // Case 2: Drive starts with BT off, owner BT connects mid-drive -> auto-reverts to guestDrive == false
        TripChargeRecorder.Engine lateBtEngine = new TripChargeRecorder.Engine(2L, 1L);
        lateBtEngine.setOwnerBtConnected(false);
        lateBtEngine.step(new TripChargeRecorder.Sample(2_000L, "D", 20f, 102.0f, 79f, 395f, 1, 22f, 25f, false, ""));
        assertTrue(lateBtEngine.isCurrentTripGuest());
        lateBtEngine.setOwnerBtConnected(true);
        assertFalse(lateBtEngine.isCurrentTripGuest());
        lateBtEngine.step(new TripChargeRecorder.Sample(2_120L, "D", 45f, 103.5f, 78f, 390f, 1, 22f, 25f, false, ""));
        TripChargeRecorder.StepOutcome doneOwner = lateBtEngine.onParkOrSleep(2_130L);
        assertNotNull(doneOwner.completedTrip);
        assertFalse(doneOwner.completedTrip.guestDrive);
        assertFalse(doneOwner.completedTrip.toJson().has("guest"));
    }

    @Test
    public void usbVideoFindCommandSpecAcceptsDirectJsonAndIsBtOnly() {
        long now = 1_760_000_000L;
        String json = "{\"cmd\":\"usb_video_find\",\"reqId\":\"abcd1234\",\"ts\":" + now
                + ",\"eventTsSec\":" + (now - 30) + ",\"includeScan\":true}";
        SnapshotCommands.CommandSpec spec = SnapshotCommands.CommandSpec.parseDirectJson(json, now, false);
        assertNotNull(spec);
        assertEquals(SnapshotCommands.CommandKind.USB_VIDEO_FIND, spec.kind);
        assertEquals(8, HudNavProtocol.TYPE_PING);
    }
}
