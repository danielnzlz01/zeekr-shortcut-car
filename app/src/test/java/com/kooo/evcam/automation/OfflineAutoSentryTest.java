package com.kooo.evcam.automation;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OfflineAutoSentryTest {

    private static final CarConfigStore.TrustedZone HOME =
            new CarConfigStore.TrustedZone("Home", 37.7749, -122.4194, 150);

    @Test
    public void detectsAnyNonParkGearToParkTransition() {
        assertTrue(OfflineAutoSentry.isDriveToParkTransition("D", "P"));
        assertTrue(OfflineAutoSentry.isDriveToParkTransition("R", "P"));
        assertTrue(OfflineAutoSentry.isDriveToParkTransition("N", "P"));
        assertTrue(OfflineAutoSentry.isDriveToParkTransition("d", "p"));

        assertFalse(OfflineAutoSentry.isDriveToParkTransition("P", "P"));
        assertFalse(OfflineAutoSentry.isDriveToParkTransition("", "P"));
        assertFalse(OfflineAutoSentry.isDriveToParkTransition(null, "P"));
        assertFalse(OfflineAutoSentry.isDriveToParkTransition("P", "D"));
        assertFalse(OfflineAutoSentry.isDriveToParkTransition("D", "R"));
    }

    @Test
    public void armsImmediatelyOnParkOutsideTrustedZonesWithLiveGps() {
        OfflineAutoSentry.Input in = new OfflineAutoSentry.Input(
                "P", 0,
                37.7850, -122.4194, 12f, 2_000L,
                null, null, null);
        OfflineAutoSentry.Decision d = OfflineAutoSentry.decide(in, true, Collections.singletonList(HOME));
        assertEquals(OfflineAutoSentry.Action.ARM_NOW, d.action);
        assertTrue(d.detail.contains("live GPS"));
    }

    @Test
    public void armsUndergroundUsingCachedEntranceGps() {
        OfflineAutoSentry.Input in = new OfflineAutoSentry.Input(
                "P", 0,
                null, null, null, null,
                37.7850, -122.4194, 6 * 60_000L);
        OfflineAutoSentry.Decision d = OfflineAutoSentry.decide(in, true, Collections.singletonList(HOME));
        assertEquals(OfflineAutoSentry.Action.ARM_NOW, d.action);
        assertTrue(d.detail.contains("cached GPS"));
    }

    @Test
    public void skipsInsideHomeGarageUsingCachedEntranceGps() {
        OfflineAutoSentry.Input in = new OfflineAutoSentry.Input(
                "P", 0,
                null, null, null, null,
                37.7752, -122.4194, 3 * 60_000L);
        OfflineAutoSentry.Decision d = OfflineAutoSentry.decide(in, true, Collections.singletonList(HOME));
        assertEquals(OfflineAutoSentry.Action.SKIP_TRUSTED_ZONE, d.action);
        assertTrue(d.detail.contains("Home"));
    }

    @Test
    public void skipsFailSafeWhenTrustedZonesExistAndGpsIsStaleOrMissing() {
        OfflineAutoSentry.Input in = new OfflineAutoSentry.Input(
                "P", 0,
                null, null, null, null,
                37.7850, -122.4194, 65 * 60_000L); // > 60 min stale
        OfflineAutoSentry.Decision d = OfflineAutoSentry.decide(in, true, Collections.singletonList(HOME));
        assertEquals(OfflineAutoSentry.Action.SKIP_NO_GPS, d.action);
    }

    @Test
    public void armsUnconditionallyWhenNoTrustedZonesConfigured() {
        OfflineAutoSentry.Input in = new OfflineAutoSentry.Input(
                "P", 0,
                null, null, null, null,
                null, null, null);
        OfflineAutoSentry.Decision d = OfflineAutoSentry.decide(in, true, Collections.emptyList());
        assertEquals(OfflineAutoSentry.Action.ARM_NOW, d.action);
    }

    @Test
    public void skipsWhenNotParkedAlreadyArmedOrDisabled() {
        OfflineAutoSentry.Input driving = new OfflineAutoSentry.Input(
                "D", 0,
                37.7850, -122.4194, 10f, 1_000L, null, null, null);
        assertEquals(OfflineAutoSentry.Action.NOT_PARKED,
                OfflineAutoSentry.decide(driving, true, Collections.singletonList(HOME)).action);

        OfflineAutoSentry.Input armed = new OfflineAutoSentry.Input(
                "P", 1,
                37.7850, -122.4194, 10f, 1_000L, null, null, null);
        assertEquals(OfflineAutoSentry.Action.ALREADY_ARMED,
                OfflineAutoSentry.decide(armed, true, Collections.singletonList(HOME)).action);
        assertEquals(OfflineAutoSentry.Action.DISABLED,
                OfflineAutoSentry.decide(armed, false, Collections.singletonList(HOME)).action);
    }

    @Test
    public void detectsManualSentryOffOverrideOnlyAfterGracePeriodInPark() {
        assertFalse(OfflineAutoSentry.isManualOffObserved(false, "P", 0, 5_000L));
        assertFalse(OfflineAutoSentry.isManualOffObserved(true, "P", 0, 1_000L)); // inside grace period
        assertFalse(OfflineAutoSentry.isManualOffObserved(true, "D", 0, 5_000L)); // shifted out of P
        assertFalse(OfflineAutoSentry.isManualOffObserved(true, "P", 1, 5_000L)); // still Standby
        assertTrue(OfflineAutoSentry.isManualOffObserved(true, "P", 0, 3_000L));  // explicit manual OFF!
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
}
