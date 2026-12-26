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
    public void actsForAnyDriverWithoutBluetoothPhone() {
        SolarTimes.Evaluation evening = SolarTimes.evaluate(at(2026, 12, 1, 20, 0), LAT, LON, CDMX, 0, 0);
        // Works even when no Bluetooth phone is connected (e.g. another family member driving)
        assertEquals(AutoSunshade.Action.OPEN, AutoSunshade.evaluate(evening, false, "", "").action);
        assertEquals(AutoSunshade.Action.OPEN, AutoSunshade.evaluate(evening, "", "").action);

        SolarTimes.Evaluation morning = SolarTimes.evaluate(at(2026, 12, 2, 10, 0), LAT, LON, CDMX, 0, 0);
        assertEquals(AutoSunshade.Action.CLOSE, AutoSunshade.evaluate(morning, false, "2026-12-01", "").action);
        assertEquals(AutoSunshade.Action.CLOSE, AutoSunshade.evaluate(morning, "2026-12-01", "").action);
    }

    @Test
    public void multiDayCoveredGarageAndCloudyDayOpenCloseOnNextSunnyDrive() {
        // 1. Opened Night Dec 9, parked in covered garage all Dec 10, driven out morning Dec 11 -> CLOSE!
        SolarTimes.Evaluation dec11Morning = SolarTimes.evaluate(at(2026, 12, 11, 10, 0), LAT, LON, CDMX, 0, 0);
        AutoSunshade.Decision multiDay = AutoSunshade.evaluate(dec11Morning, "2026-12-09", "2026-12-09");
        assertEquals(AutoSunshade.Action.CLOSE, multiDay.action);
        assertEquals("2026-12-11", multiDay.cycleKey);
        // Once closed on Dec 11 -> Dec 12 morning with no new open -> NONE (0 wear)
        SolarTimes.Evaluation dec12Morning = SolarTimes.evaluate(at(2026, 12, 12, 10, 0), LAT, LON, CDMX, 0, 0);
        assertEquals(AutoSunshade.Action.NONE, AutoSunshade.evaluate(dec12Morning, "2026-12-09", "2026-12-11").action);

        // 2. Cloudy-Day Open on Dec 10 records opened="2026-12-10" & closed="2026-12-10":
        //    - Rest of Dec 10 daytime -> stays OPEN (NONE)
        SolarTimes.Evaluation dec10Afternoon = SolarTimes.evaluate(at(2026, 12, 10, 15, 0), LAT, LON, CDMX, 0, 0);
        assertEquals(AutoSunshade.Action.NONE, AutoSunshade.evaluate(dec10Afternoon, "2026-12-10", "2026-12-10").action);
        //    - Night of Dec 10 -> already open, no redundant OPEN (NONE)
        SolarTimes.Evaluation dec10Night = SolarTimes.evaluate(at(2026, 12, 10, 20, 0), LAT, LON, CDMX, 0, 0);
        assertEquals(AutoSunshade.Action.NONE, AutoSunshade.evaluate(dec10Night, "2026-12-10", "2026-12-10").action);
        //    - Next sunny morning Dec 11 -> closes automatically!
        AutoSunshade.Decision afterCloudy = AutoSunshade.evaluate(dec11Morning, "2026-12-10", "2026-12-10");
        assertEquals(AutoSunshade.Action.CLOSE, afterCloudy.action);
        assertEquals("2026-12-11", afterCloudy.cycleKey);
    }

    @Test
    public void staleCachedGpsDoesNotBlockDrivingCloseWhileMovingAndLivePositionSkipsWear() {
        long now = 1_750_000_000_000L;
        // Fresh cached GPS (< 3 min) -> trusted even while moving
        assertTrue(AutoSunshade.shouldTrustCachedGpsForDrivingDefer(now - 60_000L, now, 30f));
        // Stale overnight GPS (> 3 min) while parked/crawling in garage -> still trusted
        assertTrue(AutoSunshade.shouldTrustCachedGpsForDrivingDefer(now - 3600_000L, now, 5f));
        assertTrue(AutoSunshade.shouldTrustCachedGpsForDrivingDefer(now - 3600_000L, now, null));
        // Stale overnight GPS while actively driving >= 15 km/h -> stop deferring!
        assertFalse(AutoSunshade.shouldTrustCachedGpsForDrivingDefer(now - 3600_000L, now, 25f));
        // Missing timestamp -> never trusted
        assertFalse(AutoSunshade.shouldTrustCachedGpsForDrivingDefer(0L, now, 0f));

        // Live ECARX sunshade step skip (1=closed, 26=open)
        assertTrue(AutoSunshade.isShadeAlreadyInTargetState(AutoSunshade.Action.CLOSE, 1));
        assertFalse(AutoSunshade.isShadeAlreadyInTargetState(AutoSunshade.Action.CLOSE, 26));
        assertFalse(AutoSunshade.isShadeAlreadyInTargetState(AutoSunshade.Action.CLOSE, 13));
        assertTrue(AutoSunshade.isShadeAlreadyInTargetState(AutoSunshade.Action.OPEN, 26));
        assertFalse(AutoSunshade.isShadeAlreadyInTargetState(AutoSunshade.Action.OPEN, 1));
        assertFalse(AutoSunshade.isShadeAlreadyInTargetState(AutoSunshade.Action.OPEN, null));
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

        // Already closed after prior night's open (no new night trip) -> NONE
        assertEquals(AutoSunshade.Action.NONE,
                AutoSunshade.evaluateParkedAwake(morning, false, true, "2026-11-30", "2026-12-01", false, null).action);
        // Never opened at all -> NONE
        assertEquals(AutoSunshade.Action.NONE,
                AutoSunshade.evaluateParkedAwake(morning, false, true, "", "", false, null).action);
        // Unclosed open from earlier night (multi-day covered stay then parked outdoors) -> CLOSE!
        assertEquals(AutoSunshade.Action.CLOSE,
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

        // Later at 10:00 AM, any driver gets in car inside Home Garage (moving car to open trunk) ->
        // evaluate wants CLOSE, but shouldDeferDrivingClose defers while still inside covered zone!
        SolarTimes.Evaluation daytimeDrive = SolarTimes.evaluate(at(2026, 12, 2, 10, 0), LAT, LON, CDMX, 0, 0);
        AutoSunshade.Decision driveClose = AutoSunshade.evaluate(daytimeDrive, "2026-12-01", "");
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

    @Test
    public void manualOverrideDetectionRespectsGraceWindowAndStepThreshold() {
        long now = 100_000L;
        // Outside 30s grace window (no target), moved by >= 3 steps -> manual override detected!
        assertTrue(AutoSunshade.detectManualShadeChange(26, 1, false, now, now - 35_000L));
        assertTrue(AutoSunshade.detectManualShadeChange(10, 13, false, now, 0L));
        // Small sensor jitter (< 3 steps) -> ignored
        assertFalse(AutoSunshade.detectManualShadeChange(10, 12, false, now, 0L));
        // Within 30s post-automation grace window -> ignored (our own motor moving)
        assertFalse(AutoSunshade.detectManualShadeChange(26, 1, false, now, now - 10_000L));
        assertFalse(AutoSunshade.detectManualShadeChange(10, 6, false, now, now - 16_000L));
        assertFalse(AutoSunshade.detectManualShadeChange(23, 26, false, now, now - 25_000L));
        // While automation is actively in flight -> ignored
        assertFalse(AutoSunshade.detectManualShadeChange(26, 1, true, now, 0L));
        // Out-of-range / null steps -> ignored
        assertFalse(AutoSunshade.detectManualShadeChange(null, 10, false, now, 0L));
        assertFalse(AutoSunshade.detectManualShadeChange(0, 10, false, now, 0L));
    }

    @Test
    public void manualOverrideDirectionalTargetDistinguishesSlowMotorFromDriverReversal() {
        long now = 100_000L;
        // Slow automated close (target=1): moving 10 -> 6 at 16s or even 35s is STILL our own motor!
        assertFalse(AutoSunshade.detectManualShadeChange(10, 6, false, now, now - 16_000L, 1));
        assertFalse(AutoSunshade.detectManualShadeChange(6, 1, false, now, now - 35_000L, 1));
        // Slow automated open (target=26): moving 23 -> 26 at 18s or 38s is STILL our own motor!
        assertFalse(AutoSunshade.detectManualShadeChange(23, 26, false, now, now - 18_000L, 26));
        assertFalse(AutoSunshade.detectManualShadeChange(23, 26, false, now, now - 38_000L, 26));
        // Driver interrupts an automated close by pressing OPEN after settle window (10 -> 15 at 12s) -> detected!
        assertTrue(AutoSunshade.detectManualShadeChange(10, 15, false, now, now - 12_000L, 1));
        // Driver interrupts an automated open by pressing CLOSE after settle window (18 -> 12 at 12s) -> detected!
        assertTrue(AutoSunshade.detectManualShadeChange(18, 12, false, now, now - 12_000L, 26));
        // Early CAN settle bounce (< 5s) does NOT false-trip reversal
        assertFalse(AutoSunshade.detectManualShadeChange(10, 15, false, now, now - 3_000L, 1));
        // After 45s extended directional grace, any >= 3 step move counts as manual
        assertTrue(AutoSunshade.detectManualShadeChange(10, 6, false, now, now - 46_000L, 1));
    }

    @Test
    public void rainWiperSustainedOpenGateRespectsSustainDurationNightOverrideAndCabinHeat() {
        long t0 = 100_000L;
        // Default sustain window is 90s to ignore multi-spray bird-poop washer cleanups
        assertEquals(90_000L, AutoSunshade.RAIN_SUSTAIN_MS);
        // Sustained >= 90s active rain in D, daytime, closed shade (step 1), cool cabin -> OPEN!
        assertTrue(AutoSunshade.shouldTriggerRainOpen(true, t0 + 90_000L, t0, AutoSunshade.RAIN_SUSTAIN_MS,
                false, false, false, 1, 23f, 30, "D"));
        // Multi-spray washer cleanup (< 90s) -> do NOT open
        assertFalse(AutoSunshade.shouldTriggerRainOpen(true, t0 + 45_000L, t0, AutoSunshade.RAIN_SUSTAIN_MS,
                false, false, false, 1, 23f, 30, "D"));
        // Parked / Car Wash (P, N, R) -> never open from rain sensor!
        assertFalse(AutoSunshade.shouldTriggerRainOpen(true, t0 + 120_000L, t0, AutoSunshade.RAIN_SUSTAIN_MS,
                false, false, false, 1, 23f, 30, "P"));
        assertFalse(AutoSunshade.shouldTriggerRainOpen(true, t0 + 120_000L, t0, AutoSunshade.RAIN_SUSTAIN_MS,
                false, false, false, 1, 23f, 30, "N"));
        assertFalse(AutoSunshade.shouldTriggerRainOpen(true, t0 + 120_000L, t0, AutoSunshade.RAIN_SUSTAIN_MS,
                false, false, false, 1, 23f, 30, "R"));
        // Nighttime -> handled by night logic, not rain trigger
        assertFalse(AutoSunshade.shouldTriggerRainOpen(true, t0 + 120_000L, t0, AutoSunshade.RAIN_SUSTAIN_MS,
                true, false, false, 1, 23f, 30, "D"));
        // Manual override active -> respect driver!
        assertFalse(AutoSunshade.shouldTriggerRainOpen(true, t0 + 120_000L, t0, AutoSunshade.RAIN_SUSTAIN_MS,
                false, true, false, 1, 23f, 30, "D"));
        // Already opened today -> do not re-trigger
        assertFalse(AutoSunshade.shouldTriggerRainOpen(true, t0 + 120_000L, t0, AutoSunshade.RAIN_SUSTAIN_MS,
                false, false, true, 1, 23f, 30, "D"));
        // Shade already open (> 5) -> no need
        assertFalse(AutoSunshade.shouldTriggerRainOpen(true, t0 + 120_000L, t0, AutoSunshade.RAIN_SUSTAIN_MS,
                false, false, false, 20, 23f, 30, "D"));
        // Hot cabin (>= 30C) -> keep shade closed
        assertFalse(AutoSunshade.shouldTriggerRainOpen(true, t0 + 120_000L, t0, AutoSunshade.RAIN_SUSTAIN_MS,
                false, false, false, 1, 31f, 30, "D"));

        // Wiper-stalk toggle (AUTO <-> OFF/LOW/HIGH) resets the rain sustain timer
        assertTrue(AutoSunshade.shouldResetRainTimerOnStalkChange(Boolean.TRUE, Boolean.FALSE));
        assertTrue(AutoSunshade.shouldResetRainTimerOnStalkChange(Boolean.FALSE, Boolean.TRUE));
        assertFalse(AutoSunshade.shouldResetRainTimerOnStalkChange(Boolean.TRUE, Boolean.TRUE));
        assertFalse(AutoSunshade.shouldResetRainTimerOnStalkChange(null, Boolean.TRUE));
    }

    @Test
    public void solarElevationAnglesWorkWorldwideAndParseSunshadeCfg() {
        // 1. Mexico City Dec 15: AM 12° (~08:04), PM 22° (~16:09) -> 16:30 is already OPEN (isNight=true)!
        SolarTimes.Evaluation cdmxMidday = SolarTimes.evaluateByElevation(
                at(2026, 12, 15, 12, 0), LAT, LON, CDMX, 12, 22);
        assertFalse(cdmxMidday.isNight);
        assertFalse(cdmxMidday.usedFallback);
        String amClock = SolarTimes.formatTime(cdmxMidday.todaySunriseMs, CDMX);
        String pmClock = SolarTimes.formatTime(cdmxMidday.todaySunsetMs, CDMX);
        assertTrue("Expected AM close ~08:0x, got " + amClock, amClock.startsWith("08:0"));
        assertTrue("Expected PM open ~16:0x/16:1x, got " + pmClock,
                pmClock.startsWith("16:0") || pmClock.startsWith("16:1"));

        SolarTimes.Evaluation cdmxLateAfternoon = SolarTimes.evaluateByElevation(
                at(2026, 12, 15, 16, 30), LAT, LON, CDMX, 12, 22);
        assertTrue("16:30 in CDMX winter is below 22° -> should open!", cdmxLateAfternoon.isNight);

        // 2. Travel to Seattle (47.6° N, -122.3° W) on Dec 21: max noon sun is ~19°, below 22° -> stays open!
        TimeZone pst = TimeZone.getTimeZone("America/Los_Angeles");
        Calendar c = Calendar.getInstance(pst, Locale.US);
        c.clear();
        c.set(2026, Calendar.DECEMBER, 21, 13, 0, 0);
        SolarTimes.Evaluation seattleWinter = SolarTimes.evaluateByElevation(
                c.getTimeInMillis(), 47.6062, -122.3321, pst, 12, 22);
        assertFalse(seattleWinter.usedFallback);
        assertTrue("Seattle winter sun peaks <22° -> PM open already active at 13:00", seattleWinter.isNight);

        // 3. sunshade_cfg JSON parses amCloseElevDeg / pmOpenElevDeg with 0..35 clamp
        long now = 1_796_150_000L;
        String cfgLine = "{\"cmd\":\"sunshade_cfg\",\"reqId\":\"cfgElev1\",\"amCloseElevDeg\":12,\"pmOpenElevDeg\":50,\"ts\":" + (now - 10) + "}";
        com.kooo.evcam.alarm.SnapshotCommands.CommandSpec spec =
                com.kooo.evcam.alarm.SnapshotCommands.CommandSpec.parseNdjsonLine(cfgLine, now);
        assertEquals(12, spec.amCloseElevDeg);
        assertEquals(35, spec.pmOpenElevDeg); // clamped to MAX_ELEV_DEG
    }

    @Test
    public void secondNightTripReopensClosedShadeAndDaytimeCloseClearsStaleNightKey() {
        SolarTimes.Evaluation nightEval = SolarTimes.evaluateByElevation(
                at(2026, 12, 15, 20, 45), LAT, LON, CDMX, 12, 22);
        SolarTimes.Evaluation dayEval = SolarTimes.evaluateByElevation(
                at(2026, 12, 15, 12, 0), LAT, LON, CDMX, 12, 22);
        assertTrue(nightEval.isNight);
        assertFalse(dayEval.isNight);

        // Fresh awake session at night with shade physically closed (step 1 after lock auto-close) -> RE-OPEN!
        assertTrue(AutoSunshade.shouldReopenClosedShadeOnNewNightTrip(nightEval, false, false, 1));
        assertTrue(AutoSunshade.shouldReopenClosedShadeOnNewNightTrip(nightEval, false, false, 5));
        // Already open (step 26) or partially open (> 5) or CAN unknown (null) -> do NOT trigger motor
        assertFalse(AutoSunshade.shouldReopenClosedShadeOnNewNightTrip(nightEval, false, false, 26));
        assertFalse(AutoSunshade.shouldReopenClosedShadeOnNewNightTrip(nightEval, false, false, 10));
        assertFalse(AutoSunshade.shouldReopenClosedShadeOnNewNightTrip(nightEval, false, false, null));
        // Already handled this awake session OR driver manually closed during this trip -> respect!
        assertFalse(AutoSunshade.shouldReopenClosedShadeOnNewNightTrip(nightEval, true, false, 1));
        assertFalse(AutoSunshade.shouldReopenClosedShadeOnNewNightTrip(nightEval, false, true, 1));
        // Daytime -> never triggers night reopen
        assertFalse(AutoSunshade.shouldReopenClosedShadeOnNewNightTrip(dayEval, false, false, 1));

        // Daytime sunny re-close after today's cloudy/rain open clears today's stale nightKey
        assertEquals("", AutoSunshade.nightKeyAfterDaytimeClose("2026-12-15", "2026-12-15"));
        // Morning close after yesterday's night open preserves yesterday's key (already < today)
        assertEquals("2026-12-14", AutoSunshade.nightKeyAfterDaytimeClose("2026-12-14", "2026-12-15"));
        assertEquals("", AutoSunshade.nightKeyAfterDaytimeClose("", "2026-12-15"));
    }

    @Test
    public void sustainedDriveDepartureAndRainProvenanceBehaveCleanly() {
        long t0 = 500_000L;
        // Parked / crawling inside covered garage (< 15 km/h or gear != D) -> never fires drive_departed
        assertFalse(AutoSunshade.isSustainedDriveDeparture("P", 0f, t0, t0 + 20_000L, 10_000L, false));
        assertFalse(AutoSunshade.isSustainedDriveDeparture("R", 18f, t0, t0 + 20_000L, 10_000L, false));
        assertFalse(AutoSunshade.isSustainedDriveDeparture("D", 10f, t0, t0 + 20_000L, 10_000L, false));
        assertFalse(AutoSunshade.isSustainedDriveDeparture("D", 20f, t0, t0 + 9_000L, 10_000L, false));
        // Sustained >= 15 km/h in D for >= 10 s -> fires once!
        assertTrue(AutoSunshade.isSustainedDriveDeparture("D", 15f, t0, t0 + 10_000L, 10_000L, false));
        assertTrue(AutoSunshade.isSustainedDriveDeparture("D", 32f, t0, t0 + 12_000L, 10_000L, false));
        // Already notified this drive session -> does not spam
        assertFalse(AutoSunshade.isSustainedDriveDeparture("D", 32f, t0, t0 + 20_000L, 10_000L, true));

        // Rain-opened provenance matches only daytime of the same dayKey
        SolarTimes.Evaluation day = SolarTimes.evaluateByElevation(
                at(2026, 12, 23, 11, 20), LAT, LON, CDMX, 12, 22);
        SolarTimes.Evaluation night = SolarTimes.evaluateByElevation(
                at(2026, 12, 23, 21, 0), LAT, LON, CDMX, 12, 22);
        assertTrue(AutoSunshade.isRainOpenedForDay(day, "2026-12-23"));
        assertFalse(AutoSunshade.isRainOpenedForDay(day, "2026-12-22"));
        assertFalse(AutoSunshade.isRainOpenedForDay(day, ""));
        assertFalse(AutoSunshade.isRainOpenedForDay(night, "2026-12-23"));

        // Live status JSON includes rainOpenedToday only when true
        com.kooo.evcam.alarm.SnapshotCommands.ExtraTelemetry extraTrue =
                new com.kooo.evcam.alarm.SnapshotCommands.ExtraTelemetry();
        extraTrue.rainOpenedToday = true;
        String jsonTrue = com.kooo.evcam.alarm.SnapshotCommands.buildLiveStatusJson(
                null, null, 26, null, false, 1L, 1_796_150_000L, extraTrue);
        assertTrue(jsonTrue.contains("\"rainOpenedToday\":true"));

        com.kooo.evcam.alarm.SnapshotCommands.ExtraTelemetry extraFalse =
                new com.kooo.evcam.alarm.SnapshotCommands.ExtraTelemetry();
        extraFalse.rainOpenedToday = false;
        String jsonFalse = com.kooo.evcam.alarm.SnapshotCommands.buildLiveStatusJson(
                null, null, 26, null, false, 1L, 1_796_150_000L, extraFalse);
        assertFalse(jsonFalse.contains("rainOpenedToday"));
    }

    @Test
    public void trafficCreepForwardDistanceTriggersDepartureBelow15Kmh() {
        long t0 = 600_000L;
        // Crawling inside garage (20 m at 6 km/h) -> does not trigger yet
        assertFalse(AutoSunshade.shouldNotifyDriveDeparture(
                "D", 6f, 0L, t0 + 15_000L, 10_000L, 20f, 50f, false));
        // Heavy traffic outside gate (52 m at 6 km/h in D) -> triggers even below 15 km/h!
        assertTrue(AutoSunshade.shouldNotifyDriveDeparture(
                "D", 6f, 0L, t0 + 30_000L, 10_000L, 52f, 50f, false));
        // Never fires in P/R or when already notified
        assertFalse(AutoSunshade.shouldNotifyDriveDeparture(
                "R", 6f, 0L, t0 + 30_000L, 10_000L, 80f, 50f, false));
        assertFalse(AutoSunshade.shouldNotifyDriveDeparture(
                "D", 6f, 0L, t0 + 30_000L, 10_000L, 80f, 50f, true));
    }
}
