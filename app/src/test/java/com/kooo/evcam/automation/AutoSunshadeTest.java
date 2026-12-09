/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.TimeZone;

public class AutoSunshadeTest {

    private static final TimeZone CDMX = TimeZone.getTimeZone("America/Mexico_City");
    private static final double LAT = 19.4326;
    private static final double LON = -99.1332;

    private static long at(int year, int month1Based, int day, int hour, int minute) {
        Calendar c = Calendar.getInstance(CDMX, Locale.US);
        c.clear();
        c.set(year, month1Based - 1, day, hour, minute, 0);
        return c.getTimeInMillis();
    }

    @Test
    public void solarTimesMexicoCityWinter() {
        SolarTimes.Evaluation noon = SolarTimes.evaluate(at(2026, 12, 1, 12, 0), LAT, LON, CDMX, 0, 0);
        assertFalse(noon.isNight);
        assertFalse(noon.usedFallback);
        assertEquals("2026-12-01", noon.dayKey);
        assertEquals("2026-11-30", noon.endingNightKey);

        // Mexico City Dec 1 sunrise ~06:57, sunset ~17:58 CST
        String rise = SolarTimes.formatTime(noon.todaySunriseMs, CDMX);
        String set = SolarTimes.formatTime(noon.todaySunsetMs, CDMX);
        assertTrue("Unexpected sunrise: " + rise, rise.startsWith("06:5") || rise.startsWith("07:0"));
        assertTrue("Unexpected sunset: " + set, set.startsWith("17:5") || set.startsWith("18:0"));

        SolarTimes.Evaluation evening = SolarTimes.evaluate(at(2026, 12, 1, 19, 30), LAT, LON, CDMX, 0, 0);
        assertTrue(evening.isNight);
        assertEquals("2026-12-01", evening.nightKey);

        SolarTimes.Evaluation afterMidnight = SolarTimes.evaluate(at(2026, 12, 2, 1, 30), LAT, LON, CDMX, 0, 0);
        assertTrue(afterMidnight.isNight);
        assertEquals("2026-12-01", afterMidnight.nightKey);
    }

    @Test
    public void opensOncePerNightAndClosesOnceAfterSunriseOnlyIfOpened() {
        // Trip 1 at 19:30 -> OPEN
        SolarTimes.Evaluation trip1 = SolarTimes.evaluate(at(2026, 12, 1, 19, 30), LAT, LON, CDMX, 0, 0);
        AutoSunshade.Decision d1 = AutoSunshade.evaluate(trip1, true, "", "");
        assertEquals(AutoSunshade.Action.OPEN, d1.action);
        assertEquals("2026-12-01", d1.cycleKey);

        // Trip 2 at 21:00 and Trip 3 at 01:00 next morning -> NONE (zero extra wear!)
        SolarTimes.Evaluation trip2 = SolarTimes.evaluate(at(2026, 12, 1, 21, 0), LAT, LON, CDMX, 0, 0);
        assertEquals(AutoSunshade.Action.NONE, AutoSunshade.evaluate(trip2, true, "2026-12-01", "").action);
        SolarTimes.Evaluation trip3 = SolarTimes.evaluate(at(2026, 12, 2, 1, 0), LAT, LON, CDMX, 0, 0);
        assertEquals(AutoSunshade.Action.NONE, AutoSunshade.evaluate(trip3, true, "2026-12-01", "").action);

        // Next morning after sunrise -> CLOSE once
        SolarTimes.Evaluation morning1 = SolarTimes.evaluate(at(2026, 12, 2, 8, 30), LAT, LON, CDMX, 0, 0);
        AutoSunshade.Decision dClose = AutoSunshade.evaluate(morning1, true, "2026-12-01", "");
        assertEquals(AutoSunshade.Action.CLOSE, dClose.action);
        assertEquals("2026-12-02", dClose.cycleKey);

        // Afternoon trip same day -> NONE
        SolarTimes.Evaluation afternoon = SolarTimes.evaluate(at(2026, 12, 2, 14, 0), LAT, LON, CDMX, 0, 0);
        assertEquals(AutoSunshade.Action.NONE, AutoSunshade.evaluate(afternoon, true, "2026-12-01", "2026-12-02").action);

        // Following day when NO night trip happened on Dec 2 -> does NOT close unnecessarily
        SolarTimes.Evaluation nextMorning = SolarTimes.evaluate(at(2026, 12, 3, 8, 30), LAT, LON, CDMX, 0, 0);
        assertEquals(AutoSunshade.Action.NONE, AutoSunshade.evaluate(nextMorning, true, "2026-12-01", "2026-12-02").action);
    }

    @Test
    public void neverActsWhenTargetPhoneNotConnected() {
        SolarTimes.Evaluation evening = SolarTimes.evaluate(at(2026, 12, 1, 20, 0), LAT, LON, CDMX, 0, 0);
        assertEquals(AutoSunshade.Action.NONE, AutoSunshade.evaluate(evening, false, "", "").action);
    }

    @Test
    public void matchesTargetPhoneByMacOrAny() {
        assertTrue(AutoSunshade.matchesTargetPhone("AA:BB:CC:DD:EE:FF",
                new HashSet<>(Arrays.asList("aa:bb:cc:dd:ee:ff")), false));
        assertFalse(AutoSunshade.matchesTargetPhone("AA:BB:CC:DD:EE:FF",
                new HashSet<>(Arrays.asList("11:22:33:44:55:66")), true));
        assertTrue(AutoSunshade.matchesTargetPhone("", Collections.emptySet(), true));
        assertFalse(AutoSunshade.matchesTargetPhone("", Collections.emptySet(), false));
    }

    @Test
    public void parsesSunshadeCfgOffsetsWithClamp() {
        long now = 1_796_150_000L;
        String line = "{\"cmd\":\"sunshade_cfg\",\"reqId\":\"cfg123\",\"riseOffsetMin\":-90,\"setOffsetMin\":150,\"ts\":" + (now - 3600) + "}";
        com.kooo.evcam.alarm.SnapshotCommands.CommandSpec spec =
                com.kooo.evcam.alarm.SnapshotCommands.CommandSpec.parseNdjsonLine(line, now);
        assertEquals(com.kooo.evcam.alarm.SnapshotCommands.CommandKind.SUNSHADE_CFG, spec.kind);
        assertEquals(-90, spec.sunriseOffsetMin);
        assertEquals(120, spec.sunsetOffsetMin); // clamped to +120
    }

    @Test
    public void parkedAwakeClosesAtSunriseOnlyWhenSentryAwakeOpenedAtNightAndNotCovered() {
        SolarTimes.Evaluation morning = SolarTimes.evaluate(at(2026, 12, 2, 7, 30), LAT, LON, CDMX, 0, 0);
        SolarTimes.Evaluation night = SolarTimes.evaluate(at(2026, 12, 1, 22, 0), LAT, LON, CDMX, 0, 0);

        // Parked awake in Sentry after sunrise + night trip opened -> CLOSE once!
        AutoSunshade.Decision ok = AutoSunshade.evaluateParkedAwake(
                morning, false, true, "2026-12-01", "", true, null);
        assertEquals(AutoSunshade.Action.CLOSE, ok.action);
        assertEquals("2026-12-02", ok.cycleKey);

        // Already closed today -> NONE
        assertEquals(AutoSunshade.Action.NONE,
                AutoSunshade.evaluateParkedAwake(morning, false, true, "2026-12-01", "2026-12-02", true, null).action);

        // Never opens at night while parked
        assertEquals(AutoSunshade.Action.NONE,
                AutoSunshade.evaluateParkedAwake(night, false, true, "", "", false, null).action);

        // Head unit asleep or Sentry off -> NONE
        assertEquals(AutoSunshade.Action.NONE,
                AutoSunshade.evaluateParkedAwake(morning, true, true, "2026-12-01", "", false, null).action);
        assertEquals(AutoSunshade.Action.NONE,
                AutoSunshade.evaluateParkedAwake(morning, false, false, "2026-12-01", "", false, null).action);

        // No night trip opened shade -> NONE
        assertEquals(AutoSunshade.Action.NONE,
                AutoSunshade.evaluateParkedAwake(morning, false, true, "2026-11-30", "", false, null).action);

        // Inside Covered Trusted Area with skipCoveredZones=true -> NONE
        assertEquals(AutoSunshade.Action.NONE,
                AutoSunshade.evaluateParkedAwake(morning, false, true, "2026-12-01", "", true, "Home Garage").action);

        // Inside Covered Trusted Area when skipCoveredZones=false -> still closes!
        assertEquals(AutoSunshade.Action.CLOSE,
                AutoSunshade.evaluateParkedAwake(morning, false, true, "2026-12-01", "", false, "Home Garage").action);
    }

    @Test
    public void coveredTrustedZonesRoundTripAndMatch() {
        CarConfigStore.TrustedZone homeCovered = new CarConfigStore.TrustedZone("Home", 19.4326, -99.1332, 150, true);
        CarConfigStore.TrustedZone workUncovered = new CarConfigStore.TrustedZone("Work", 19.4500, -99.1500, 150, false);
        String json = CarConfigStore.serializeTrustedZonesJson(Arrays.asList(homeCovered, workUncovered));
        java.util.List<CarConfigStore.TrustedZone> parsed = CarConfigStore.parseTrustedZonesJson(json);
        assertEquals(2, parsed.size());
        assertTrue(parsed.get(0).covered);
        assertFalse(parsed.get(1).covered);

        assertEquals("Home", CarConfigStore.matchCoveredZone(19.4327, -99.1332, parsed));
        assertEquals(null, CarConfigStore.matchCoveredZone(19.4500, -99.1500, parsed)); // uncovered zone must NOT skip!
        assertEquals(null, CarConfigStore.matchCoveredZone(19.3000, -99.2000, parsed)); // outside all zones
    }

    @Test
    public void coveredGarageParkedSkipStillAllowsDaytimeDriveClose() {
        // Drove at night (2026-12-01), parked in covered garage -> sunrise parked close skipped
        // (records parked skip only, NOT lastClosedDayKey).
        SolarTimes.Evaluation morning = SolarTimes.evaluate(at(2026, 12, 2, 7, 30), LAT, LON, CDMX, 0, 0);
        assertEquals(AutoSunshade.Action.NONE,
                AutoSunshade.evaluateParkedAwake(morning, false, true, "2026-12-01", "", true, "Home Garage").action);

        // Later at 10:00 AM, owner gets in car inside Home Garage (moving car to open trunk) ->
        // evaluate wants CLOSE, but shouldDeferDrivingClose defers while still inside covered zone!
        SolarTimes.Evaluation daytimeDrive = SolarTimes.evaluate(at(2026, 12, 2, 10, 0), LAT, LON, CDMX, 0, 0);
        AutoSunshade.Decision driveClose = AutoSunshade.evaluate(daytimeDrive, true, "2026-12-01", "");
        assertEquals(AutoSunshade.Action.CLOSE, driveClose.action);
        assertEquals("2026-12-02", driveClose.cycleKey);
        assertTrue(AutoSunshade.shouldDeferDrivingClose(driveClose.action, true, "Home Garage"));

        // Once live GPS leaves Home Garage -> insideCoveredZoneName is null -> closes immediately!
        assertFalse(AutoSunshade.shouldDeferDrivingClose(driveClose.action, true, null));
        // If skipCoveredZones toggle is off -> never defers
        assertFalse(AutoSunshade.shouldDeferDrivingClose(driveClose.action, false, "Home Garage"));
        // Nighttime OPEN is never deferred inside a covered garage
        assertFalse(AutoSunshade.shouldDeferDrivingClose(AutoSunshade.Action.OPEN, true, "Home Garage"));
    }
}
