package com.kooo.evcam.automation;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class OfflineAutoSentryTest {

    private static final CarConfigStore.TrustedZone HOME =
            new CarConfigStore.TrustedZone("Home", 37.7749, -122.4194, 150);

    @Test
    public void armsOutsideTrustedZonesWithLiveGps() {
        // ~1.1 km north of Home
        OfflineAutoSentry.Input in = new OfflineAutoSentry.Input(
                0f, "P", false, false, 0,
                37.7850, -122.4194, 12f, 2_000L,
                null, null, null);
        OfflineAutoSentry.Decision d = OfflineAutoSentry.decide(in, true, Collections.singletonList(HOME));
        assertEquals(OfflineAutoSentry.Action.ARM_NOW, d.action);
        assertTrue(d.detail.contains("live GPS"));
    }

    @Test
    public void armsUndergroundUsingCachedEntranceGps() {
        // Underground garage: live GPS unavailable, but entrance fix cached 6 min ago outside Home
        OfflineAutoSentry.Input in = new OfflineAutoSentry.Input(
                0f, "P", false, false, 0,
                null, null, null, null,
                37.7850, -122.4194, 6 * 60_000L);
        OfflineAutoSentry.Decision d = OfflineAutoSentry.decide(in, true, Collections.singletonList(HOME));
        assertEquals(OfflineAutoSentry.Action.ARM_NOW, d.action);
        assertTrue(d.detail.contains("cached GPS"));
    }

    @Test
    public void skipsInsideHomeGarageUsingCachedEntranceGps() {
        // Underground home garage: live GPS lost, cached entrance fix 3 min ago is ~40 m from Home
        OfflineAutoSentry.Input in = new OfflineAutoSentry.Input(
                0f, "P", false, false, 0,
                null, null, null, null,
                37.7752, -122.4194, 3 * 60_000L);
        OfflineAutoSentry.Decision d = OfflineAutoSentry.decide(in, true, Collections.singletonList(HOME));
        assertEquals(OfflineAutoSentry.Action.SKIP_TRUSTED_ZONE, d.action);
        assertTrue(d.detail.contains("Home"));
    }

    @Test
    public void armsUndergroundAfter35MinCirclingUsingCachedEntranceGps() {
        // Packed multi-level underground garage: 35 min since losing GPS at entrance (<= 60 min limit)
        OfflineAutoSentry.Input in = new OfflineAutoSentry.Input(
                0f, "P", false, false, 0,
                null, null, null, null,
                37.7850, -122.4194, 35 * 60_000L);
        OfflineAutoSentry.Decision d = OfflineAutoSentry.decide(in, true, Collections.singletonList(HOME));
        assertEquals(OfflineAutoSentry.Action.ARM_NOW, d.action);
        assertTrue(d.detail.contains("cached GPS"));
    }

    @Test
    public void skipsFailSafeWhenTrustedZonesExistAndGpsIsStaleOrMissing() {
        OfflineAutoSentry.Input in = new OfflineAutoSentry.Input(
                0f, "P", false, false, 0,
                null, null, null, null,
                37.7850, -122.4194, 65 * 60_000L); // > 60 min stale
        OfflineAutoSentry.Decision d = OfflineAutoSentry.decide(in, true, Collections.singletonList(HOME));
        assertEquals(OfflineAutoSentry.Action.SKIP_NO_GPS, d.action);
        assertTrue(OfflineAutoSentry.CHECK_DELAYS_MS[OfflineAutoSentry.CHECK_DELAYS_MS.length - 1] >= 15 * 60_000L);
    }

    @Test
    public void armsUnconditionallyWhenNoTrustedZonesConfigured() {
        OfflineAutoSentry.Input in = new OfflineAutoSentry.Input(
                0f, "P", false, false, 0,
                null, null, null, null,
                null, null, null);
        OfflineAutoSentry.Decision d = OfflineAutoSentry.decide(in, true, Collections.emptyList());
        assertEquals(OfflineAutoSentry.Action.ARM_NOW, d.action);
    }

    @Test
    public void waitsWhenDoorOpenOrFrontSeatOccupied() {
        OfflineAutoSentry.Input doorOpen = new OfflineAutoSentry.Input(
                0f, "P", true, false, 0,
                37.7850, -122.4194, 10f, 1_000L, null, null, null);
        assertEquals(OfflineAutoSentry.Action.WAIT_SETTLE,
                OfflineAutoSentry.decide(doorOpen, true, Collections.singletonList(HOME)).action);

        OfflineAutoSentry.Input seatOcc = new OfflineAutoSentry.Input(
                0f, "P", false, true, 0,
                37.7850, -122.4194, 10f, 1_000L, null, null, null);
        assertEquals(OfflineAutoSentry.Action.WAIT_SETTLE,
                OfflineAutoSentry.decide(seatOcc, true, Collections.singletonList(HOME)).action);
    }

    @Test
    public void skipsWhenAlreadyArmedOrDisabled() {
        OfflineAutoSentry.Input armed = new OfflineAutoSentry.Input(
                0f, "P", false, false, 2,
                37.7850, -122.4194, 10f, 1_000L, null, null, null);
        assertEquals(OfflineAutoSentry.Action.ALREADY_ARMED,
                OfflineAutoSentry.decide(armed, true, Collections.singletonList(HOME)).action);
        assertEquals(OfflineAutoSentry.Action.DISABLED,
                OfflineAutoSentry.decide(armed, false, Collections.singletonList(HOME)).action);
    }

    @Test
    public void trustedZonesJsonRoundTripsAndClampsRadius() {
        List<CarConfigStore.TrustedZone> src = Arrays.asList(
                new CarConfigStore.TrustedZone("Home", 37.7749, -122.4194, 150),
                new CarConfigStore.TrustedZone("Work", 37.3346, -122.0090, 10) // clamped to 50
        );
        String json = CarConfigStore.serializeTrustedZonesJson(src);
        List<CarConfigStore.TrustedZone> parsed = CarConfigStore.parseTrustedZonesJson(json);
        assertEquals(2, parsed.size());
        assertEquals("Home", parsed.get(0).name);
        assertEquals(150, parsed.get(0).radiusM);
        assertEquals("Work", parsed.get(1).name);
        assertEquals(50, parsed.get(1).radiusM);
    }

    @Test
    public void preArmsStandbyBeforeDarkReleaseWhenUnloadingOutsideTrustedZones() {
        OfflineAutoSentry.Input trunkOpenOutside = new OfflineAutoSentry.Input(
                0f, "P", true, false, 0,
                37.7850, -122.4194, 10f, 1_000L, null, null, null);
        // Too early (< 10 s dark) -> wait
        assertEquals(false, OfflineAutoSentry.shouldPreArmStandbyBeforeDarkRelease(
                trunkOpenOutside, true, Collections.singletonList(HOME), 3_000L));
        // At 12 s dark (before CameraKeeper 30 s HOLD_MS) -> pre-arm Standby (1)!
        assertTrue(OfflineAutoSentry.shouldPreArmStandbyBeforeDarkRelease(
                trunkOpenOutside, true, Collections.singletonList(HOME), 12_000L));

        // Inside Trusted Zone -> NEVER pre-arm!
        OfflineAutoSentry.Input trunkOpenHome = new OfflineAutoSentry.Input(
                0f, "P", true, false, 0,
                37.7750, -122.4194, 10f, 1_000L, null, null, null);
        assertEquals(false, OfflineAutoSentry.shouldPreArmStandbyBeforeDarkRelease(
                trunkOpenHome, true, Collections.singletonList(HOME), 12_000L));

        // Front seat still occupied -> NEVER pre-arm!
        OfflineAutoSentry.Input seatOccupied = new OfflineAutoSentry.Input(
                0f, "P", true, true, 0,
                37.7850, -122.4194, 10f, 1_000L, null, null, null);
        assertEquals(false, OfflineAutoSentry.shouldPreArmStandbyBeforeDarkRelease(
                seatOccupied, true, Collections.singletonList(HOME), 12_000L));
    }
}
