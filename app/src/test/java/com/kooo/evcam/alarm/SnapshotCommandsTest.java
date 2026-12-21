/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.alarm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.kooo.evcam.alarm.ntfy.NtfyRequest;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class SnapshotCommandsTest {

    private static final String TOPIC = "zeekrsc_" + "aB3dE5fG7hJ9kL2mN4pQ6rS8tU0vW1xY3zA5bC7d";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void commandTopicAndAlertTagsMatchContract() {
        String cmdTopic = NtfyRequest.commandTopic(TOPIC);
        assertEquals(TOPIC + "-cmd", cmdTopic);
        assertTrue(NtfyRequest.looksLikeTopic(cmdTopic));
        assertEquals("https://ntfy.sh/" + TOPIC + "-cmd/json?since=120s",
                NtfyRequest.commandStreamUrl("", TOPIC));

        String alarmUrl = NtfyRequest.photoUrl("", TOPIC, "Alert", "Body", "alert_1.jpg",
                NtfyRequest.TAGS_ALARM, NtfyRequest.PRIORITY_MAX);
        assertTrue(alarmUrl.contains("tags=car%2Cwarning%2Calarm"));
        assertTrue(alarmUrl.contains("priority=5"));

        String alertUrl = NtfyRequest.textUrl("", TOPIC, "Alert",
                NtfyRequest.TAGS_ALERT, NtfyRequest.PRIORITY);
        assertTrue(alertUrl.contains("tags=car%2Cwarning%2Calert"));
    }

    @Test
    public void commandParserAcceptsFreshCommandsAndDropsStaleOnes() {
        long now = 1_733_000_100L;
        String ndjson = "{\"id\":\"abc\",\"time\":1733000095,\"event\":\"message\","
                + "\"message\":\"{\\\"cmd\\\":\\\"snap\\\",\\\"reqId\\\":\\\"r_101\\\","
                + "\\\"view\\\":\\\"front\\\",\\\"quality\\\":\\\"high\\\",\\\"ts\\\":1733000090}\"}";
        SnapshotCommands.CommandSpec spec = SnapshotCommands.CommandSpec.parseNdjsonLine(ndjson, now);
        assertNotNull(spec);
        assertEquals(SnapshotCommands.CommandKind.SNAP, spec.kind);
        assertEquals("r_101", spec.reqId);
        assertEquals(SnapshotCommands.ViewMode.FRONT, spec.view);
        assertEquals(SnapshotCommands.QualityTier.HIGH, spec.quality);

        // Within 120s reconnect catch-up window -> still accepted
        assertNotNull(SnapshotCommands.CommandSpec.parseNdjsonLine(ndjson, now + 95L));
        // Older than 120s -> ignored
        assertNull(SnapshotCommands.CommandSpec.parseNdjsonLine(ndjson, now + 125L));

        // Phone clock skew in inner payload.ts is tolerated when ntfy server envelope time is fresh
        String skewedPhoneTs = "{\"id\":\"skew\",\"time\":1733000098,\"event\":\"message\","
                + "\"message\":\"{\\\"cmd\\\":\\\"snap\\\",\\\"reqId\\\":\\\"r_skew\\\","
                + "\\\"view\\\":\\\"all\\\",\\\"quality\\\":\\\"quick\\\",\\\"ts\\\":1732999800}\"}";
        assertNotNull(SnapshotCommands.CommandSpec.parseNdjsonLine(skewedPhoneTs, now));

        // Keepalive line -> ignored
        assertNull(SnapshotCommands.CommandSpec.parseNdjsonLine("{\"event\":\"keepalive\",\"time\":1733000100}", now));

        // Event command requires eventTimeSec
        String badEvent = "{\"event\":\"message\",\"time\":1733000100,"
                + "\"message\":\"{\\\"cmd\\\":\\\"event\\\",\\\"reqId\\\":\\\"r_2\\\"}\"}";
        assertNull(SnapshotCommands.CommandSpec.parseNdjsonLine(badEvent, now));

        String goodEvent = "{\"event\":\"message\",\"time\":1733000100,"
                + "\"message\":\"{\\\"cmd\\\":\\\"event\\\",\\\"reqId\\\":\\\"r_3\\\","
                + "\\\"eventTimeSec\\\":1732990000,\\\"eventId\\\":\\\"ev99\\\"}\"}";
        SnapshotCommands.CommandSpec evSpec = SnapshotCommands.CommandSpec.parseNdjsonLine(goodEvent, now);
        assertNotNull(evSpec);
        assertEquals(SnapshotCommands.CommandKind.EVENT, evSpec.kind);
        assertEquals(1_732_990_000L, evSpec.eventTimeSec);
        assertTrue(SnapshotCommands.replyTags(evSpec, false).contains("ev_ev99"));

        // Sunshade command allows up to 180s wake catch-up and validates open/close
        String sunshadeGood = "{\"event\":\"message\",\"time\":1733000100,"
                + "\"message\":\"{\\\"cmd\\\":\\\"sunshade\\\",\\\"reqId\\\":\\\"sh_1\\\","
                + "\\\"action\\\":\\\"open\\\",\\\"ts\\\":1732999950}\"}";
        SnapshotCommands.CommandSpec shSpec = SnapshotCommands.CommandSpec.parseNdjsonLine(sunshadeGood, now);
        assertNotNull(shSpec);
        assertEquals(SnapshotCommands.CommandKind.SUNSHADE, shSpec.kind);
        assertEquals("open", shSpec.sunshadeAction);
        org.junit.Assert.assertFalse(shSpec.sunshadeAuto);
        assertTrue(SnapshotCommands.sunshadeReplyTags(shSpec, true).contains("act_open,ok"));

        String sunshadeAutoCmd = "{\"event\":\"message\",\"time\":1733000100,"
                + "\"message\":\"{\\\"cmd\\\":\\\"sunshade\\\",\\\"reqId\\\":\\\"sh_auto\\\","
                + "\\\"action\\\":\\\"close\\\",\\\"auto\\\":true,\\\"ts\\\":1733000090}\"}";
        SnapshotCommands.CommandSpec shAutoSpec = SnapshotCommands.CommandSpec.parseNdjsonLine(sunshadeAutoCmd, now);
        assertNotNull(shAutoSpec);
        assertEquals("close", shAutoSpec.sunshadeAction);
        assertTrue(shAutoSpec.sunshadeAuto);

        String sunshadeBad = "{\"event\":\"message\",\"time\":1733000100,"
                + "\"message\":\"{\\\"cmd\\\":\\\"sunshade\\\",\\\"reqId\\\":\\\"sh_2\\\",\\\"action\\\":\\\"tilt\\\"}\"}";
        assertNull(SnapshotCommands.CommandSpec.parseNdjsonLine(sunshadeBad, now));
    }

    @Test
    public void rateLimiterEnforces15sCooldown40PerHourAnd10HighPerHour() {
        SnapshotCommands.RateLimiter limiter = new SnapshotCommands.RateLimiter();
        long t = 100_000L;

        assertEquals(SnapshotCommands.RateLimiter.Decision.ALLOW,
                limiter.evaluateAndAcquire("id_0", SnapshotCommands.QualityTier.HIGH, t));
        assertEquals(SnapshotCommands.RateLimiter.Decision.DUPLICATE,
                limiter.evaluateAndAcquire("id_0", SnapshotCommands.QualityTier.STANDARD, t + 20_000L));
        assertEquals(SnapshotCommands.RateLimiter.Decision.COOLDOWN,
                limiter.evaluateAndAcquire("id_early", SnapshotCommands.QualityTier.STANDARD, t + 14_000L));

        for (int i = 1; i < 10; i++) {
            t += 16_000L;
            assertEquals(SnapshotCommands.RateLimiter.Decision.ALLOW,
                    limiter.evaluateAndAcquire("high_" + i, SnapshotCommands.QualityTier.HIGH, t));
        }
        t += 16_000L;
        assertEquals(SnapshotCommands.RateLimiter.Decision.HIGH_QUALITY_CAP,
                limiter.evaluateAndAcquire("high_11", SnapshotCommands.QualityTier.HIGH, t));

        for (int i = 10; i < 40; i++) {
            t += 16_000L;
            assertEquals(SnapshotCommands.RateLimiter.Decision.ALLOW,
                    limiter.evaluateAndAcquire("std_" + i, SnapshotCommands.QualityTier.STANDARD, t));
        }
        t += 16_000L;
        assertEquals(SnapshotCommands.RateLimiter.Decision.HOURLY_CAP,
                limiter.evaluateAndAcquire("std_41", SnapshotCommands.QualityTier.STANDARD, t));

        t += 3_600_000L;
        assertEquals(SnapshotCommands.RateLimiter.Decision.ALLOW,
                limiter.evaluateAndAcquire("after_hour", SnapshotCommands.QualityTier.HIGH, t));
    }

    @Test
    public void captureCacheExpiresAfter15MinutesAndUsbLookupFindsClosestSurroundPhoto() throws Exception {
        File dir = tmp.newFolder("photos");
        long baseEpochSec = 1_733_000_000L;
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT)
                .format(new Date(baseEpochSec * 1000L));
        File surroundFile = new File(dir, stamp + "_surround.jpg");
        try (FileOutputStream out = new FileOutputStream(surroundFile)) {
            out.write(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9});
        }

        SnapshotCommands.LastCaptureCache cache = new SnapshotCommands.LastCaptureCache();
        cache.record(surroundFile, 1_000L);
        assertEquals(surroundFile, cache.getIfFresh(1_000L + 14 * 60_000L));
        assertNull(cache.getIfFresh(1_000L + 16 * 60_000L));

        File matched = SnapshotCommands.findEventPhotoOnUsb(dir, baseEpochSec + 4L);
        assertEquals(surroundFile, matched);
        assertNull(SnapshotCommands.findEventPhotoOnUsb(dir, baseEpochSec + 600L));
    }

    @Test
    public void viewAndQualityMappingMatchesCarQuadrantOrderAndBudgets() {
        assertEquals(0, SnapshotCommands.ViewMode.FRONT.laneIndex);
        assertEquals(1, SnapshotCommands.ViewMode.REAR.laneIndex);
        assertEquals(2, SnapshotCommands.ViewMode.LEFT.laneIndex);
        assertEquals(3, SnapshotCommands.ViewMode.RIGHT.laneIndex);
        assertEquals(-1, SnapshotCommands.ViewMode.ALL.laneIndex);

        assertTrue(SnapshotCommands.QualityTier.QUICK.gridMaxBytes < SnapshotCommands.QualityTier.STANDARD.gridMaxBytes);
        assertTrue(SnapshotCommands.QualityTier.STANDARD.gridMaxBytes < SnapshotCommands.QualityTier.HIGH.gridMaxBytes);
        assertTrue(SnapshotCommands.QualityTier.HIGH.singleMaxBytes < SnapshotCommands.QualityTier.HIGH.gridMaxBytes);
    }

    @Test
    public void parsesCarCfgAndStatusCommandsAndBuildsCompactLiveStatusJson() {
        long now = 1_733_000_100L;
        String carCfgLine = "{\"event\":\"message\",\"time\":1733000100,"
                + "\"message\":\"{\\\"cmd\\\":\\\"car_cfg\\\",\\\"reqId\\\":\\\"cfg_42\\\","
                + "\\\"cfgVersion\\\":1733000100,\\\"ts\\\":1732990000,"
                + "\\\"sunshade\\\":{\\\"riseOffsetMin\\\":-90,\\\"setOffsetMin\\\":30},"
                + "\\\"valet\\\":{\\\"active\\\":true,\\\"maxSpeedKmh\\\":30,\\\"autoLockIdleMin\\\":5}}\"}";
        SnapshotCommands.CommandSpec cfgSpec = SnapshotCommands.CommandSpec.parseNdjsonLine(carCfgLine, now);
        assertNotNull(cfgSpec);
        assertEquals(SnapshotCommands.CommandKind.CAR_CFG, cfgSpec.kind);
        assertEquals("cfg_42", cfgSpec.reqId);
        assertEquals(1_733_000_100L, cfgSpec.cfgVersion);
        assertNotNull(cfgSpec.rawPayload);
        assertEquals("car,cfg,ack,req_cfg_42,v_1733000100,ok",
                SnapshotCommands.cfgAckTags("cfg_42", 1_733_000_100L, true));

        String statusGood = "{\"event\":\"message\",\"time\":1733000100,"
                + "\"message\":\"{\\\"cmd\\\":\\\"status\\\",\\\"reqId\\\":\\\"st_7\\\",\\\"ts\\\":1733000095}\"}";
        SnapshotCommands.CommandSpec stSpec = SnapshotCommands.CommandSpec.parseNdjsonLine(statusGood, now);
        assertNotNull(stSpec);
        assertEquals(SnapshotCommands.CommandKind.STATUS, stSpec.kind);
        assertEquals("car,status,req_st_7", SnapshotCommands.statusReplyTags("st_7"));

        // Stale status request (>120s) must be ignored
        String statusStale = "{\"event\":\"message\",\"time\":1732999950,"
                + "\"message\":\"{\\\"cmd\\\":\\\"status\\\",\\\"reqId\\\":\\\"st_old\\\",\\\"ts\\\":1732999950}\"}";
        assertNull(SnapshotCommands.CommandSpec.parseNdjsonLine(statusStale, now));

        // Live status JSON includes shadePct (step 26 -> 100%, step 1 -> 0%), locked, valet, cfgVersion
        String json = SnapshotCommands.buildLiveStatusJson(null, 26, 1, true, 99L, now);
        assertTrue(json.contains("\"shadeStep\":26"));
        assertTrue(json.contains("\"shadePct\":100"));
        assertTrue(json.contains("\"locked\":true"));
        assertTrue(json.contains("\"valet\":true"));
        assertTrue(json.contains("\"cfgVersion\":99"));
        assertTrue(json.length() < 350);
    }

    @Test
    public void parsesClimateHandoffSecureAllAndFindLightsCommands() {
        long now = 1_733_000_200L;
        String handoffLine = "{\"event\":\"message\",\"time\":1733000200,"
                + "\"message\":\"{\\\"cmd\\\":\\\"climate_handoff\\\",\\\"reqId\\\":\\\"ch_1\\\","
                + "\\\"tempC\\\":21.5,\\\"mode\\\":\\\"cool\\\",\\\"validUntilSec\\\":1733002000,\\\"ts\\\":1733000180}\"}";
        SnapshotCommands.CommandSpec ch = SnapshotCommands.CommandSpec.parseNdjsonLine(handoffLine, now);
        assertNotNull(ch);
        assertEquals(SnapshotCommands.CommandKind.CLIMATE_HANDOFF, ch.kind);
        assertEquals("ch_1", ch.reqId);

        String secLine = "{\"event\":\"message\",\"time\":1733000200,"
                + "\"message\":\"{\\\"cmd\\\":\\\"secure_all\\\",\\\"reqId\\\":\\\"sec_9\\\",\\\"armSentry\\\":true,\\\"ts\\\":1733000190}\"}";
        SnapshotCommands.CommandSpec sec = SnapshotCommands.CommandSpec.parseNdjsonLine(secLine, now);
        assertNotNull(sec);
        assertEquals(SnapshotCommands.CommandKind.SECURE_ALL, sec.kind);
        assertEquals("car,secure,ack,req_sec_9,ok", SnapshotCommands.secureAckTags("sec_9", true));
        assertEquals("car,secure,ack,req_sec_9,error", SnapshotCommands.secureAckTags("sec_9", false));

        String findLine = "{\"event\":\"message\",\"time\":1733000200,"
                + "\"message\":\"{\\\"cmd\\\":\\\"find_lights\\\",\\\"reqId\\\":\\\"fl_3\\\",\\\"ts\\\":1733000195}\"}";
        SnapshotCommands.CommandSpec fl = SnapshotCommands.CommandSpec.parseNdjsonLine(findLine, now);
        assertNotNull(fl);
        assertEquals(SnapshotCommands.CommandKind.FIND_LIGHTS, fl.kind);
        assertEquals("car,find,ack,req_fl_3,ok", SnapshotCommands.findAckTags("fl_3", true));

        String hudCfgLine = "{\"event\":\"message\",\"time\":1733000200,"
                + "\"message\":\"{\\\"cmd\\\":\\\"hud_cfg\\\",\\\"reqId\\\":\\\"hc_1\\\","
                + "\\\"ts\\\":1733000198,\\\"config\\\":{\\\"enabled\\\":true,"
                + "\\\"brightnessBoostDayPct\\\":145,\\\"brightnessBoostNightPct\\\":110}}\"}";
        SnapshotCommands.CommandSpec hc = SnapshotCommands.CommandSpec.parseNdjsonLine(hudCfgLine, now);
        assertNotNull(hc);
        assertEquals(SnapshotCommands.CommandKind.HUD_CFG, hc.kind);
        assertEquals("hc_1", hc.reqId);
    }

    @Test
    public void parsesWarnAndWarnAudioCommands() {
        long now = 1_733_000_300L;
        String warnLine = "{\"event\":\"message\",\"time\":1733000300,"
                + "\"message\":\"{\\\"cmd\\\":\\\"warn\\\",\\\"reqId\\\":\\\"w_1\\\",\\\"preset\\\":\\\"step_back\\\","
                + "\\\"lang\\\":\\\"es\\\",\\\"chime\\\":true,\\\"lights\\\":true,\\\"ts\\\":1733000295}\"}";
        SnapshotCommands.CommandSpec w = SnapshotCommands.CommandSpec.parseNdjsonLine(warnLine, now);
        assertNotNull(w);
        assertEquals(SnapshotCommands.CommandKind.WARN, w.kind);
        assertEquals("car,warn,ack,req_w_1,ok", SnapshotCommands.warnAckTags("w_1", true));

        String audioGood = "{\"event\":\"message\",\"time\":1733000300,"
                + "\"message\":\"{\\\"cmd\\\":\\\"warn_audio\\\",\\\"reqId\\\":\\\"wa_2\\\",\\\"ts\\\":1733000298}\","
                + "\"attachment\":{\"name\":\"warn.wav\",\"url\":\"https://ntfy.sh/file/abc123.wav\"}}";
        SnapshotCommands.CommandSpec wa = SnapshotCommands.CommandSpec.parseNdjsonLine(audioGood, now);
        assertNotNull(wa);
        assertEquals(SnapshotCommands.CommandKind.WARN_AUDIO, wa.kind);
        assertEquals("https://ntfy.sh/file/abc123.wav", wa.attachmentUrl);

        // Non-HTTPS attachment URL must be rejected for warn_audio
        String audioHttp = "{\"event\":\"message\",\"time\":1733000300,"
                + "\"message\":\"{\\\"cmd\\\":\\\"warn_audio\\\",\\\"reqId\\\":\\\"wa_bad\\\",\\\"ts\\\":1733000298}\","
                + "\"attachment\":{\"name\":\"warn.wav\",\"url\":\"http://evil.example/warn.wav\"}}";
        assertNull(SnapshotCommands.CommandSpec.parseNdjsonLine(audioHttp, now));
    }

    @Test
    public void buildLiveStatusJsonFallsBackToDirectCarAccessSensors() {
        long now = 1_733_000_400L;
        com.kooo.evcam.telemetry.CarAccess stub = new com.kooo.evcam.telemetry.CarAccess() {
            @Override public Integer read(int id) { return null; }
            @Override public Integer read(int id, int zone) {
                if (id == com.kooo.evcam.telemetry.Signal.DOOR_TRUNK.id
                        && zone == com.kooo.evcam.telemetry.Signal.DOOR_TRUNK.zone) {
                    return 1;
                }
                return 0;
            }
            @Override public boolean write(int id, int value) { return false; }
            @Override public boolean write(int id, int zone, int value) { return false; }
            @Override public Float readFloat(int id, int zone) { return null; }
            @Override public boolean writeFloat(int id, int zone, float value) { return false; }
            @Override public Integer config(int n) { return null; }
            @Override public String status(int id, int zone) { return null; }
            @Override public Float sensor(int type) {
                if (type == com.kooo.evcam.telemetry.Signal.TEMP_INSIDE.id) return 24.6f;
                if (type == com.kooo.evcam.telemetry.Signal.TEMP_OUTSIDE.id) return 18.2f;
                if (type == com.kooo.evcam.telemetry.Signal.BATTERY_TEMP.id) return 29.5f;
                if (type == com.kooo.evcam.telemetry.Signal.BATTERY.id) return 81.4f;
                if (type == com.kooo.evcam.telemetry.Signal.RANGE.id) return 412.0f;
                if (type == com.kooo.evcam.telemetry.Signal.ODOMETER.id) return 12345.0f;
                return null;
            }
            @Override public Integer sensorEvent(int type) { return null; }
        };

        String json = SnapshotCommands.buildLiveStatusJson(null, stub, 14, 1, false, 77L, now);
        assertTrue(json.contains("\"cabinC\":24.6"));
        assertTrue(json.contains("\"outC\":18.2"));
        assertTrue(json.contains("\"battC\":29.5"));
        assertTrue(json.contains("\"soc\":81"));
        assertTrue(json.contains("\"rangeKm\":412"));
        assertTrue(json.contains("\"odoKm\":12345"));
        assertTrue(json.contains("\"doorsMask\":32"));
        assertTrue(json.contains("\"shadePct\":52"));
        assertTrue(json.contains("\"locked\":true"));

        SnapshotCommands.ExtraTelemetry extra = new SnapshotCommands.ExtraTelemetry();
        extra.winFL = 0;
        extra.winFR = 25;
        extra.winRL = 1016; // sentinel -> must be excluded
        extra.winRR = 100;
        extra.hvacOn = true;
        extra.hvacDrvC = 21.5f;
        extra.hvacPasC = 22.0f;
        extra.screenOn = true;
        extra.recording = true;
        extra.usbFreeGb = 42.34;
        extra.usbTotalGb = 119.8;
        extra.lat = 19.43261;
        extra.lon = -99.13321;
        extra.appVer = "4.25.5.3-alpha";
        String rich = SnapshotCommands.buildLiveStatusJson(null, stub, 14, 1, false, 77L, now, extra);
        assertTrue(rich.contains("\"winFL\":0"));
        assertTrue(rich.contains("\"winFR\":25"));
        assertTrue(!rich.contains("\"winRL\""));
        assertTrue(rich.contains("\"winRR\":100"));
        assertTrue(rich.contains("\"hvacOn\":true"));
        assertTrue(rich.contains("\"hvacDrvC\":21.5"));
        assertTrue(rich.contains("\"recording\":true"));
        assertTrue(rich.contains("\"usbFreeGb\":42.3"));
        assertTrue(rich.contains("\"appVer\":\"4.25.5.3-alpha\""));
    }

    @Test
    public void shouldListenWhileSentryActiveEvenWithoutDarkRecording() {
        // Owner awake in car -> listen
        assertTrue(SnapshotCommands.shouldListen(true, false, false, false, false, false, 0));
        // Parked, screen dark, Sentry OFF, not recording -> do NOT listen (zero drain)
        org.junit.Assert.assertFalse(SnapshotCommands.shouldListen(true, false, true, true, false, false, 0));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldListen(true, false, true, true, false, false, null));
        // Parked, screen dark, Sentry ARMED (2) after sleep so dark recording is OFF -> STILL listen!
        assertTrue(SnapshotCommands.shouldListen(true, false, true, true, false, false, 2));
        // Parked, screen dark, Sentry Standby (1) while head unit awake -> listen
        assertTrue(SnapshotCommands.shouldListen(true, false, true, true, false, false, 1));
        // Head unit Android sleeping -> do NOT listen unless dark recording active
        org.junit.Assert.assertFalse(SnapshotCommands.shouldListen(true, false, true, true, true, false, 2));
        // Dark recording active -> listen
        assertTrue(SnapshotCommands.shouldListen(true, false, true, true, false, true, 2));
        // Not ready or user exited -> never listen
        org.junit.Assert.assertFalse(SnapshotCommands.shouldListen(false, false, false, false, false, true, 2));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldListen(true, true, false, false, false, true, 2));
    }

    @Test
    public void shouldListenWhileDrivingEvenWhenScreenDarkAndParkedStuckTrue() {
        // Driving in D after background restart where ScreenState.dark()/Parked.is() missed entry evidence -> MUST listen!
        assertTrue(SnapshotCommands.shouldListen(true, false, true, true, false, false, 0, true));
        // Still never listens when Android is sleeping, user exited, or ntfy not ready
        org.junit.Assert.assertFalse(SnapshotCommands.shouldListen(true, false, true, true, true, false, 0, true));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldListen(true, true, false, false, false, false, 0, true));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldListen(false, false, false, false, false, false, 0, true));

        // Ignition awake helper: DRIVING always awake; ON + lit screen awake; ACC / dark screen never awake
        assertTrue(SnapshotCommands.isIgnitionAwake(com.kooo.evcam.telemetry.Signal.IGNITION_DRIVING, Boolean.TRUE));
        assertTrue(SnapshotCommands.isIgnitionAwake(com.kooo.evcam.telemetry.Signal.IGNITION_ON, Boolean.FALSE));
        org.junit.Assert.assertFalse(SnapshotCommands.isIgnitionAwake(com.kooo.evcam.telemetry.Signal.IGNITION_ON, Boolean.TRUE));
        org.junit.Assert.assertFalse(SnapshotCommands.isIgnitionAwake(com.kooo.evcam.telemetry.Signal.IGNITION_ACC, Boolean.FALSE));
        org.junit.Assert.assertFalse(SnapshotCommands.isIgnitionAwake(null, Boolean.FALSE));
        // Ignition awake overrides stuck dark/parked when head unit is not sleeping
        assertTrue(SnapshotCommands.shouldListen(true, false, true, true, false, false, 0, false, true));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldListen(true, false, true, true, true, false, 0, false, true));
    }

    @Test
    public void parsesDiagJsonCommandAndTags() {
        long now = 1_733_000_100L;
        String diagJson = "{\"cmd\":\"diag_json\",\"reqId\":\"dg_42\",\"ts\":1733000095}";
        SnapshotCommands.CommandSpec spec = SnapshotCommands.CommandSpec.parseDirectJson(diagJson, now, false);
        assertNotNull(spec);
        assertEquals(SnapshotCommands.CommandKind.DIAG_JSON, spec.kind);
        assertEquals("dg_42", spec.reqId);
        assertEquals("car,diag_json,ack,req_dg_42,ok", SnapshotCommands.diagJsonTags("dg_42", true));
        assertEquals("car,diag_json,ack,req_dg_42,error", SnapshotCommands.diagJsonTags("dg_42", false));
    }

    @Test
    public void networkChangeReconnectsOnHandoffOrValidationWithoutChurn() {
        // Wi-Fi (handle 10) -> LTE (handle 20) handoff -> reconnect immediately
        assertTrue(SnapshotCommands.shouldReconnectOnNetworkChange(10L, true, 20L, true));
        // Exiting underground garage (same handle 20 becomes validated) -> reconnect immediately
        assertTrue(SnapshotCommands.shouldReconnectOnNetworkChange(20L, false, 20L, true));
        // First validated network observed after offline start (-1 -> 20 validated) -> reconnect
        assertTrue(SnapshotCommands.shouldReconnectOnNetworkChange(-1L, false, 20L, true));
        // Routine RSSI/link-speed update on same validated network -> NO churn!
        org.junit.Assert.assertFalse(SnapshotCommands.shouldReconnectOnNetworkChange(20L, true, 20L, true));
        // Unvalidated network drop -> don't churn
        org.junit.Assert.assertFalse(SnapshotCommands.shouldReconnectOnNetworkChange(20L, true, 20L, false));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldReconnectOnNetworkChange(20L, true, -1L, true));
    }

    @Test
    public void reconnectDelayUsesFastDrivingCapAndRespectsHttpBackoff() {
        // Clean server EOF -> fast 1 s reconnect
        assertEquals(SnapshotCommands.STREAM_BACKOFF_INITIAL_MS,
                SnapshotCommands.nextReconnectDelayMs(8_000L, true, false, true));
        // Driving I/O drop caps at 10 s (1s -> 2s -> 4s -> 8s -> 10s)
        assertEquals(2_000L, SnapshotCommands.nextReconnectDelayMs(1_000L, false, false, true));
        assertEquals(10_000L, SnapshotCommands.nextReconnectDelayMs(8_000L, false, false, true));
        // Parked I/O drop also caps at 10 s so Sentry snapshots recover inside OpenZeekr's 55 s window
        assertEquals(2_000L, SnapshotCommands.nextReconnectDelayMs(1_000L, false, false, false));
        assertEquals(10_000L, SnapshotCommands.nextReconnectDelayMs(8_000L, false, false, false));
        // HTTP 429/5xx backs off up to 60 s even while driving
        assertEquals(60_000L, SnapshotCommands.nextReconnectDelayMs(40_000L, false, true, true));
    }

    @Test
    public void photoUnavailableDiagnosticsDistinguishDrivingAndPostSleepCauses() {
        assertTrue(SnapshotCommands.diagnosePhotoUnavailable(false, false, true, false, false, false)
                .contains("No USB drive"));
        assertTrue(SnapshotCommands.diagnosePhotoUnavailable(true, false, false, false, false, true)
                .contains("Sentry was armed after sleep"));
        assertTrue(SnapshotCommands.diagnosePhotoUnavailable(false, false, true, false, false, true)
                .contains("background while driving"));
        assertTrue(SnapshotCommands.diagnosePhotoUnavailable(false, false, true, true, true, true)
                .contains("360°"));
    }

    @Test
    public void btWakeReceiverOnlyWakesOnAclConnectedWhenReadyAndNotExited() {
        assertTrue(CarBtWakeReceiver.shouldWakeOnBluetoothConnect(
                android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED, false, true));
        org.junit.Assert.assertFalse(CarBtWakeReceiver.shouldWakeOnBluetoothConnect(
                android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED, false, true));
        org.junit.Assert.assertFalse(CarBtWakeReceiver.shouldWakeOnBluetoothConnect(
                android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED, true, true));
        org.junit.Assert.assertFalse(CarBtWakeReceiver.shouldWakeOnBluetoothConnect(
                android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED, false, false));
    }

    @Test
    public void btBridgeAuthTokenAndVerificationMatchContract() {
        String token = CarBtBridgeServer.computeAuthToken(TOPIC);
        assertEquals(32, token.length());
        assertTrue(CarBtBridgeServer.verifyAuthToken(TOPIC, token));
        assertTrue(CarBtBridgeServer.verifyAuthToken(TOPIC, token.toUpperCase(Locale.ROOT)));
        org.junit.Assert.assertFalse(CarBtBridgeServer.verifyAuthToken(TOPIC, "deadbeef"));
        org.junit.Assert.assertFalse(CarBtBridgeServer.verifyAuthToken(TOPIC + "x", token));
        org.junit.Assert.assertFalse(CarBtBridgeServer.verifyAuthToken("short", token));
        org.junit.Assert.assertFalse(CarBtBridgeServer.verifyAuthToken(TOPIC, null));
    }

    @Test
    public void btBridgeFramingRoundTripsJsonAndBinaryAndRejectsOversize() throws Exception {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        byte[] jpegLike = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x01, 0x02, 0x03};
        String payload = "{\"ok\":true,\"reqId\":\"bt_1\",\"transport\":\"bt\"}";
        CarBtBridgeServer.writeFrame(baos, payload, jpegLike);

        CarBtBridgeServer.Frame decoded = CarBtBridgeServer.readFrame(
                new java.io.ByteArrayInputStream(baos.toByteArray()),
                CarBtBridgeServer.MAX_RESP_BIN_BYTES
        );
        assertEquals(payload, decoded.json);
        org.junit.Assert.assertArrayEquals(jpegLike, decoded.binary);

        // Text-only frame (null binary)
        java.io.ByteArrayOutputStream textOnly = new java.io.ByteArrayOutputStream();
        CarBtBridgeServer.writeFrame(textOnly, "{\"cmd\":\"status\"}", null);
        CarBtBridgeServer.Frame decodedText = CarBtBridgeServer.readFrame(
                new java.io.ByteArrayInputStream(textOnly.toByteArray()),
                CarBtBridgeServer.MAX_REQ_BIN_BYTES
        );
        assertEquals("{\"cmd\":\"status\"}", decodedText.json);
        assertEquals(0, decodedText.binary.length);

        // Oversize binary rejected
        boolean threw = false;
        try {
            CarBtBridgeServer.readFrame(new java.io.ByteArrayInputStream(baos.toByteArray()), 2);
        } catch (java.io.IOException expected) {
            threw = true;
        }
        assertTrue(threw);
    }

    @Test
    public void directBtJsonAllowsWarnAudioWithBinaryAndSerializesBtBridgeStatus() {
        long now = 1_733_000_100L;
        String warnJson = "{\"cmd\":\"warn_audio\",\"reqId\":\"wa_1\",\"ts\":1733000095,\"chime\":true}";
        // Without attachment URL and without direct binary -> rejected
        assertNull(SnapshotCommands.CommandSpec.parseDirectJson(warnJson, now, false));
        // With direct binary over BT RFCOMM -> accepted
        SnapshotCommands.CommandSpec spec = SnapshotCommands.CommandSpec.parseDirectJson(warnJson, now, true);
        assertNotNull(spec);
        assertEquals(SnapshotCommands.CommandKind.WARN_AUDIO, spec.kind);
        assertEquals("wa_1", spec.reqId);

        SnapshotCommands.ExtraTelemetry extra = new SnapshotCommands.ExtraTelemetry();
        extra.btBridge = "listening";
        String statusJson = SnapshotCommands.buildLiveStatusJson(null, null, null, null, false, 7L, now, extra);
        assertTrue(statusJson.contains("\"btBridge\":\"listening\""));
    }

    @Test
    public void perTierDeterrenceEscalatesTier4ImmediatelyAndStoresSeparateCustomSlots() throws Exception {
        // Tier 3 fires at t=100_000; Tier 3 blocked within 60s, but Tier 4 MUST still fire immediately at t=105_000!
        long t3Fired = 100_000L;
        org.junit.Assert.assertFalse(SentryDeterrence.shouldFireWithCooldown(
                SentryWatch.Trigger.ALERT, true, true, t3Fired + 5_000L, t3Fired, -60_000L));
        assertTrue(SentryDeterrence.shouldFireWithCooldown(
                SentryWatch.Trigger.ALARM, true, true, t3Fired + 5_000L, t3Fired, -60_000L));
        // Tier 4 blocked within its own 60s cooldown, allowed again after 60s
        org.junit.Assert.assertFalse(SentryDeterrence.shouldFireWithCooldown(
                SentryWatch.Trigger.ALARM, true, true, t3Fired + 20_000L, t3Fired, t3Fired + 5_000L));
        assertTrue(SentryDeterrence.shouldFireWithCooldown(
                SentryWatch.Trigger.ALARM, true, true, t3Fired + 66_000L, t3Fired, t3Fired + 5_000L));

        // Build minimal valid 16 kHz mono 16-bit PCM WAV (100 samples)
        byte[] wav = buildMinimalValidWav(100);
        File dir = tmp.newFolder("deter_slots");
        assertTrue(com.kooo.evcam.sound.DeterAudioStore.saveSlotIn(dir, "tier3", wav));
        assertTrue(com.kooo.evcam.sound.DeterAudioStore.saveSlotIn(dir, "tier4", wav));
        org.junit.Assert.assertFalse(com.kooo.evcam.sound.DeterAudioStore.saveSlotIn(dir, "bad_slot", wav));
        org.junit.Assert.assertFalse(com.kooo.evcam.sound.DeterAudioStore.saveSlotIn(dir, "tier3", new byte[10]));
        org.junit.Assert.assertArrayEquals(wav, com.kooo.evcam.sound.DeterAudioStore.loadSlotIn(dir, "tier3"));
        assertTrue(com.kooo.evcam.sound.DeterAudioStore.deleteSlotIn(dir, "tier3"));
        assertNull(com.kooo.evcam.sound.DeterAudioStore.loadSlotIn(dir, "tier3"));
        assertNotNull(com.kooo.evcam.sound.DeterAudioStore.loadSlotIn(dir, "tier4"));

        // Command parser for save_deter_audio (binary, clear, invalid) and test_deter
        long now = 1_733_000_100L;
        String saveJson = "{\"cmd\":\"save_deter_audio\",\"reqId\":\"sd_1\",\"slot\":\"tier3\",\"label\":\"MyBeep\",\"ts\":1733000095}";
        assertNull(SnapshotCommands.CommandSpec.parseDirectJson(saveJson, now, false));
        SnapshotCommands.CommandSpec saveSpec = SnapshotCommands.CommandSpec.parseDirectJson(saveJson, now, true);
        assertNotNull(saveSpec);
        assertEquals(SnapshotCommands.CommandKind.SAVE_DETER_AUDIO, saveSpec.kind);

        String clearJson = "{\"cmd\":\"save_deter_audio\",\"reqId\":\"sd_2\",\"slot\":\"tier4\",\"clear\":true,\"ts\":1733000095}";
        assertNotNull(SnapshotCommands.CommandSpec.parseDirectJson(clearJson, now, false));

        String testJson = "{\"cmd\":\"test_deter\",\"reqId\":\"td_1\",\"tier\":\"tier3\",\"sound\":\"chirp\",\"hazard\":true,\"highBeam\":true,\"ts\":1733000095}";
        SnapshotCommands.CommandSpec testSpec = SnapshotCommands.CommandSpec.parseDirectJson(testJson, now, false);
        assertNotNull(testSpec);
        assertEquals(SnapshotCommands.CommandKind.TEST_DETER, testSpec.kind);
    }

    @Test
    public void sunshadeCommandAllowedWhenParkedInSentryOrDrivingButRejectedWhenAsleep() {
        // Awake in car
        assertTrue(SnapshotCommands.canRunSunshadeCommand(false, false, false, false, false, 0));
        // Actively driving
        assertTrue(SnapshotCommands.canRunSunshadeCommand(true, true, false, true, false, 0));
        // Parked & dark, head unit awake in Sentry Mode (Standby/Armed)
        assertTrue(SnapshotCommands.canRunSunshadeCommand(true, true, false, false, false, 2));
        // Parked & dark, dark recording active
        assertTrue(SnapshotCommands.canRunSunshadeCommand(true, true, false, false, true, 0));
        // Parked & dark, Sentry off (no recording) -> rejected
        org.junit.Assert.assertFalse(SnapshotCommands.canRunSunshadeCommand(true, true, false, false, false, 0));
        // Head unit asleep (androidOff=true) -> always rejected
        org.junit.Assert.assertFalse(SnapshotCommands.canRunSunshadeCommand(true, true, true, false, false, 2));
    }

    @Test
    public void liveStatusDecodesIgnitionCodeAndCirculationMode() {
        com.kooo.evcam.telemetry.CarAccess fakeAccess = new com.kooo.evcam.telemetry.CarAccess() {
            @Override public Integer read(int id) {
                return id == com.kooo.evcam.telemetry.Signal.IGNITION.id
                        ? com.kooo.evcam.telemetry.Signal.IGNITION_DRIVING
                        : null;
            }
            @Override public Integer read(int id, int zone) { return null; }
            @Override public Float sensor(int type) { return null; }
            @Override public Integer sensorEvent(int type) { return null; }
            @Override public boolean write(int id, int value) { return false; }
            @Override public boolean write(int id, int zone, int value) { return false; }
            @Override public Float readFloat(int id, int zone) { return null; }
            @Override public boolean writeFloat(int id, int zone, float value) { return false; }
            @Override public String status(int id, int zone) { return null; }
            @Override public Integer config(int id) { return null; }
        };
        SnapshotCommands.ExtraTelemetry extra = new SnapshotCommands.ExtraTelemetry();
        extra.circ = com.kooo.evcam.button.CarMoves.CIRCULATION_INNER;
        String json = SnapshotCommands.buildLiveStatusJson(
                null, fakeAccess, null, null, false, 7L, 1_733_000_000L, extra);
        com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
        assertEquals("DRIVING", obj.get("ign").getAsString());
        assertEquals(1, obj.get("circ").getAsInt());
    }

    @Test
    public void carActionAndUsbPhotoBrowserParseAndGuardPathTraversal() throws Exception {
        long now = 1_733_000_100L;
        // Valid & invalid car_action
        String validAct = "{\"cmd\":\"car_action\",\"reqId\":\"act_1\",\"action\":\"camp_toggle\",\"ts\":1733000095}";
        SnapshotCommands.CommandSpec actSpec = SnapshotCommands.CommandSpec.parseDirectJson(validAct, now, false);
        assertNotNull(actSpec);
        assertEquals(SnapshotCommands.CommandKind.CAR_ACTION, actSpec.kind);
        assertTrue(com.kooo.evcam.button.CarMoves.isKnownQuickAction("smart_comfort"));
        assertTrue(com.kooo.evcam.button.CarMoves.isKnownQuickAction("recirc_toggle"));
        org.junit.Assert.assertFalse(com.kooo.evcam.button.CarMoves.isKnownQuickAction("nonexistent_action"));

        String badAct = "{\"cmd\":\"car_action\",\"reqId\":\"act_2\",\"action\":\"drop_table\",\"ts\":1733000095}";
        assertNull(SnapshotCommands.CommandSpec.parseDirectJson(badAct, now, false));

        // USB list & USB photo parsing + path traversal rejection
        String listJson = "{\"cmd\":\"usb_list\",\"reqId\":\"ul_1\",\"limit\":10,\"ts\":1733000095}";
        SnapshotCommands.CommandSpec listSpec = SnapshotCommands.CommandSpec.parseDirectJson(listJson, now, false);
        assertNotNull(listSpec);
        assertEquals(SnapshotCommands.CommandKind.USB_LIST, listSpec.kind);

        assertEquals("IMG_20261206_120000.jpg", SnapshotCommands.sanitizeUsbPhotoName("IMG_20261206_120000.jpg"));
        assertEquals("", SnapshotCommands.sanitizeUsbPhotoName("../secret.jpg"));
        assertEquals("", SnapshotCommands.sanitizeUsbPhotoName("sub/photo.jpg"));
        assertEquals("", SnapshotCommands.sanitizeUsbPhotoName("notes.txt"));

        String badPhoto = "{\"cmd\":\"usb_photo\",\"reqId\":\"up_1\",\"file\":\"../evil.jpg\",\"ts\":1733000095}";
        assertNull(SnapshotCommands.CommandSpec.parseDirectJson(badPhoto, now, false));

        String okPhoto = "{\"cmd\":\"usb_photo\",\"reqId\":\"up_2\",\"file\":\"shot_1.jpg\",\"quality\":\"standard\",\"ts\":1733000095}";
        SnapshotCommands.CommandSpec photoSpec = SnapshotCommands.CommandSpec.parseDirectJson(okPhoto, now, false);
        assertNotNull(photoSpec);
        assertEquals(SnapshotCommands.CommandKind.USB_PHOTO, photoSpec.kind);

        File dir = tmp.newFolder("usb_photos");
        File f1 = new File(dir, "older.jpg");
        File f2 = new File(dir, "newer.jpg");
        File txt = new File(dir, "ignore.txt");
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f1)) { out.write(new byte[]{1, 2, 3}); }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(f2)) { out.write(new byte[]{1, 2, 3, 4}); }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(txt)) { out.write(new byte[]{9}); }
        f1.setLastModified(1_700_000_000_000L);
        f2.setLastModified(1_700_000_060_000L);

        String listPayload = SnapshotCommands.buildUsbPhotoListJson(dir, 24);
        com.google.gson.JsonArray files = com.google.gson.JsonParser.parseString(listPayload)
                .getAsJsonObject().getAsJsonArray("files");
        assertEquals(2, files.size());
        assertEquals("newer.jpg", files.get(0).getAsJsonObject().get("name").getAsString());
        assertEquals("older.jpg", files.get(1).getAsJsonObject().get("name").getAsString());

        assertNotNull(SnapshotCommands.resolveUsbPhotoFile(dir, "newer.jpg"));
        assertNull(SnapshotCommands.resolveUsbPhotoFile(dir, "../newer.jpg"));
        assertNull(SnapshotCommands.resolveUsbPhotoFile(dir, "ignore.txt"));

        String syncLogsJson = "{\"cmd\":\"sync_logs\",\"reqId\":\"sl_1\",\"sinceTripId\":5,\"sinceChargeId\":2,\"ts\":1733000095}";
        SnapshotCommands.CommandSpec syncSpec = SnapshotCommands.CommandSpec.parseDirectJson(syncLogsJson, now, false);
        assertNotNull(syncSpec);
        assertEquals(SnapshotCommands.CommandKind.SYNC_LOGS, syncSpec.kind);
        assertEquals("car,logs,sync,req_sl_1,ok", SnapshotCommands.logsSyncReplyTags("sl_1", true));
    }

    @Test
    public void shouldAddBottomStampAvoidsDoubleTimestampWhenDvrWatermarkActive() {
        // When DVR top-left watermark is ON: skip bottom stamp on ALL and FRONT, keep on REAR/LEFT/RIGHT.
        org.junit.Assert.assertFalse(SnapshotCommands.shouldAddBottomStamp(SnapshotCommands.ViewMode.ALL, true));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldAddBottomStamp(SnapshotCommands.ViewMode.FRONT, true));
        assertTrue(SnapshotCommands.shouldAddBottomStamp(SnapshotCommands.ViewMode.REAR, true));
        assertTrue(SnapshotCommands.shouldAddBottomStamp(SnapshotCommands.ViewMode.LEFT, true));
        assertTrue(SnapshotCommands.shouldAddBottomStamp(SnapshotCommands.ViewMode.RIGHT, true));

        // When DVR watermark is OFF: every view gets the single bottom-left stamp.
        for (SnapshotCommands.ViewMode mode : SnapshotCommands.ViewMode.values()) {
            assertTrue(SnapshotCommands.shouldAddBottomStamp(mode, false));
        }
    }

    @Test
    public void parkSnapshotTagsAndEligibilityGateEnforceSessionAndCooldownRules() {
        assertEquals("car,status,park_snap", SnapshotCommands.parkSnapshotStatusTags());
        assertEquals("car,logs,sync,ok,park_snap", SnapshotCommands.parkSnapshotLogsTags());
        assertEquals(1, NtfyRequest.PRIORITY_MIN);

        long t0 = 100_000L;
        // Not ready or user exited -> false
        org.junit.Assert.assertFalse(SnapshotCommands.shouldPublishParkSnapshot(false, false, t0, 0L, t0 + 30_000L));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldPublishParkSnapshot(true, true, t0, 0L, t0 + 30_000L));
        // Screen was never observed ON or brief < 15s wakeup -> false
        org.junit.Assert.assertFalse(SnapshotCommands.shouldPublishParkSnapshot(true, false, 0L, 0L, t0 + 30_000L));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldPublishParkSnapshot(true, false, t0, 0L, t0 + 14_999L));
        // Real >= 15s awake session -> true
        assertTrue(SnapshotCommands.shouldPublishParkSnapshot(true, false, t0, 0L, t0 + 15_000L));
        // Within 60s cooldown after previous park push -> false
        long pushedAt = t0 + 20_000L;
        org.junit.Assert.assertFalse(SnapshotCommands.shouldPublishParkSnapshot(
                true, false, pushedAt + 5_000L, pushedAt, pushedAt + 59_999L));
        // After 60s cooldown + >= 15s session -> true
        assertTrue(SnapshotCommands.shouldPublishParkSnapshot(
                true, false, pushedAt + 40_000L, pushedAt, pushedAt + 60_000L));
    }

    @Test
    public void wakeReconnectAndParkSnapRetryGatesBehaveDeterministically() {
        long t0 = 200_000L;
        // Dead thread -> refresh() starts a new one directly, no force-stop needed
        org.junit.Assert.assertFalse(SnapshotCommands.shouldForceReconnectOnWake(false, false, 0L, t0));
        // Alive thread stuck in backoff sleep -> always force reconnect on wake
        assertTrue(SnapshotCommands.shouldForceReconnectOnWake(true, true, t0 - 1_000L, t0));
        // Alive thread with no recorded activity yet -> force reconnect
        assertTrue(SnapshotCommands.shouldForceReconnectOnWake(true, false, 0L, t0));
        // Alive thread with recent keepalive/message (< 15s) -> keep healthy stream untouched
        org.junit.Assert.assertFalse(SnapshotCommands.shouldForceReconnectOnWake(true, false, t0 - 14_999L, t0));
        // Alive thread quiet >= 15s (potentially half-open after sleep) -> force reconnect
        assertTrue(SnapshotCommands.shouldForceReconnectOnWake(true, false, t0 - 15_000L, t0));
        // Freshly started stream (lastActivity == 0, started < 15s ago) -> do NOT kill mid-TLS handshake
        org.junit.Assert.assertFalse(SnapshotCommands.shouldForceReconnectOnWake(true, false, 0L, t0 - 50L, t0));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldForceReconnectOnWake(true, false, 0L, t0 - 14_999L, t0));
        // Stream started >= 15s ago with still zero activity -> force reconnect
        assertTrue(SnapshotCommands.shouldForceReconnectOnWake(true, false, 0L, t0 - 15_000L, t0));

        // park_snap single retry gate
        assertTrue(SnapshotCommands.shouldRetryParkSnap(false, true, true, false));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldRetryParkSnap(true, true, true, false));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldRetryParkSnap(false, false, true, false));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldRetryParkSnap(false, true, false, false));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldRetryParkSnap(false, true, true, true));

        // 30s stream watchdog detects half-open sockets while parked in Sentry Mode
        assertTrue(SnapshotCommands.isStreamWatchdogStale(false, false, t0, t0, t0 + 1_000L));
        org.junit.Assert.assertFalse(SnapshotCommands.isStreamWatchdogStale(true, true, t0 - 120_000L, t0 - 120_000L, t0));
        org.junit.Assert.assertFalse(SnapshotCommands.isStreamWatchdogStale(true, false, t0 - 45_000L, t0 - 100_000L, t0));
        assertTrue(SnapshotCommands.isStreamWatchdogStale(true, false, t0 - 65_000L, t0 - 100_000L, t0));
        assertTrue(SnapshotCommands.isStreamWatchdogStale(true, false, 0L, t0 - 65_000L, t0));
        // Parked reconnect backoff capped at 10s so Sentry snapshots recover inside OpenZeekr's 55s window
        assertEquals(10_000L, SnapshotCommands.nextReconnectDelayMs(8_000L, false, false, false));

        // QUICK 4-cam grid budget matches 100 KB alert cap & weak-signal TIMEOUT triggers <=55 KB retry
        assertEquals(100 * 1024, SnapshotCommands.QualityTier.QUICK.maxBytes(false));
        assertTrue(SnapshotCommands.shouldRetryWeakSignalSnapshot(
                AlertChannel.Result.fail(AlertChannel.Kind.TIMEOUT, 0, "SocketTimeoutException"), 95 * 1024));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldRetryWeakSignalSnapshot(
                AlertChannel.Result.fail(AlertChannel.Kind.TIMEOUT, 0, "SocketTimeoutException"), 50 * 1024));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldRetryWeakSignalSnapshot(
                AlertChannel.Result.fail(AlertChannel.Kind.NETWORK, 0, "IOException"), 95 * 1024));
        org.junit.Assert.assertFalse(SnapshotCommands.shouldRetryWeakSignalSnapshot(
                AlertChannel.Result.ok(), 95 * 1024));
    }

    @Test
    public void btBridgeLargeChunkedFrameAndDrainWaitWorkCleanly() throws Exception {
        // 130 KB binary payload spans >8 RFCOMM 16 KB chunks
        byte[] large = new byte[130 * 1024 + 77];
        for (int i = 0; i < large.length; i++) {
            large[i] = (byte) ((i * 31) & 0xFF);
        }
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        String json = "{\"ok\":true,\"reqId\":\"dg_big\",\"title\":\"zeekr_diagnostics.json\"}";
        CarBtBridgeServer.writeFrame(baos, json, large);
        CarBtBridgeServer.Frame decoded = CarBtBridgeServer.readFrame(
                new java.io.ByteArrayInputStream(baos.toByteArray()),
                CarBtBridgeServer.MAX_RESP_BIN_BYTES
        );
        assertEquals(json, decoded.json);
        org.junit.Assert.assertArrayEquals(large, decoded.binary);

        // Drain timeouts: 30s for binary replies, 2s for text-only replies
        assertEquals(30_000L, CarBtBridgeServer.drainTimeoutMsFor(large));
        assertEquals(2_000L, CarBtBridgeServer.drainTimeoutMsFor(new byte[0]));
        assertEquals(2_000L, CarBtBridgeServer.drainTimeoutMsFor(null));

        // Gzip compression shrinks repetitive JSON payloads dramatically for fast BT transfer
        StringBuilder bigJson = new StringBuilder("{\"schema_version\":3,\"text_report\":\"");
        for (int i = 0; i < 4000; i++) {
            bigJson.append("2026-12-20 14:50:11 D/SingleCamera: Camera 2 FPS: 29.6\\n");
        }
        bigJson.append("\"}");
        byte[] rawJson = bigJson.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] gz = CarBtBridgeServer.gzipBytes(rawJson);
        assertTrue(gz.length > 2 && gz.length < rawJson.length / 5);
        assertEquals((byte) 0x1F, gz[0]);
        assertEquals((byte) 0x8B, gz[1]);
        java.io.ByteArrayOutputStream gunzipped = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPInputStream gis = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gz))) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = gis.read(buf)) > 0) {
                gunzipped.write(buf, 0, n);
            }
        }
        org.junit.Assert.assertArrayEquals(rawJson, gunzipped.toByteArray());

        // Immediate EOF returns without waiting for timeout
        java.util.concurrent.atomic.AtomicBoolean timedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
        CarBtBridgeServer.waitForClientDrain(
                new java.io.ByteArrayInputStream(new byte[0]),
                () -> timedOut.set(true),
                2_000L
        );
        org.junit.Assert.assertFalse(timedOut.get());

        // Stalled peer is closed cleanly by the safety watchdog timer
        java.io.PipedOutputStream pipeOut = new java.io.PipedOutputStream();
        java.io.PipedInputStream pipeIn = new java.io.PipedInputStream(pipeOut);
        java.util.concurrent.atomic.AtomicBoolean closedByWatchdog = new java.util.concurrent.atomic.AtomicBoolean(false);
        CarBtBridgeServer.waitForClientDrain(pipeIn, () -> {
            closedByWatchdog.set(true);
            try {
                pipeOut.close();
            } catch (java.io.IOException ignored) {
            }
        }, 80L);
        assertTrue(closedByWatchdog.get());
        pipeIn.close();
    }

    @Test
    public void diagStateCommandParsesAndAllowedOnParkedBtBridge() {
        long now = 1_733_000_100L;
        String json = "{\"cmd\":\"diag_state\",\"reqId\":\"ds_42\",\"ts\":1733000095}";
        SnapshotCommands.CommandSpec spec = SnapshotCommands.CommandSpec.parseDirectJson(json, now, false);
        assertNotNull(spec);
        assertEquals(SnapshotCommands.CommandKind.DIAG_STATE, spec.kind);
        assertEquals("ds_42", spec.reqId);
        assertTrue(SnapshotCommands.isAllowedOnParkedBtBridge(SnapshotCommands.CommandKind.DIAG_STATE));
        assertEquals("car,diag_state,ack,req_ds_42,ok", SnapshotCommands.diagStateTags("ds_42", true));
    }

    @Test
    public void writeFramePacedStreamsMultiChunkAndVerifiesAcks() throws Exception {
        byte[] payload = new byte[20_000];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) ((i * 17) & 0xFF);
        }
        String json = "{\"ok\":true,\"reqId\":\"p1\"}";
        // Default 4 KB slices: 20_000 / 4096 = 4 full + 1 remainder = 5 ACK bytes expected
        byte[] acks4k = new byte[5];
        java.util.Arrays.fill(acks4k, (byte) CarBtBridgeServer.PACED_ACK_BYTE);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        CarBtBridgeServer.writeFramePaced(out, new java.io.ByteArrayInputStream(acks4k), null, json, payload);

        CarBtBridgeServer.Frame parsed = CarBtBridgeServer.readFrame(
                new java.io.ByteArrayInputStream(out.toByteArray()),
                CarBtBridgeServer.MAX_RESP_BIN_BYTES);
        assertEquals(json, parsed.json);
        org.junit.Assert.assertArrayEquals(payload, parsed.binary);

        // Negotiated 8 KB slices (legacy client compat): 20_000 / 8192 = 3 ACK bytes
        byte[] acks8k = new byte[3];
        java.util.Arrays.fill(acks8k, (byte) CarBtBridgeServer.PACED_ACK_BYTE);
        java.io.ByteArrayOutputStream out8k = new java.io.ByteArrayOutputStream();
        CarBtBridgeServer.writeFramePaced(out8k, new java.io.ByteArrayInputStream(acks8k), null, json, payload, 8192);
        CarBtBridgeServer.Frame parsed8k = CarBtBridgeServer.readFrame(
                new java.io.ByteArrayInputStream(out8k.toByteArray()),
                CarBtBridgeServer.MAX_RESP_BIN_BYTES);
        org.junit.Assert.assertArrayEquals(payload, parsed8k.binary);

        assertEquals(CarBtBridgeServer.PACED_CHUNK_BYTES, CarBtBridgeServer.resolvePacedChunkBytes(0));
        assertEquals(CarBtBridgeServer.MIN_PACED_CHUNK_BYTES, CarBtBridgeServer.resolvePacedChunkBytes(512));
        assertEquals(CarBtBridgeServer.MAX_PACED_CHUNK_BYTES, CarBtBridgeServer.resolvePacedChunkBytes(65536));
        assertEquals("{\"event\":\"park_photo_ready\",\"tsSec\":1797804868}\n",
                CarBtBridgeServer.formatEventLine("park_photo_ready", 1797804868L));

        // USB photo 60s RAM cache gate + quick lot re-park cooldown (<= 10s)
        byte[] cachedJpeg = new byte[] { (byte) 0xFF, (byte) 0xD8, 9, 9 };
        assertTrue(SnapshotCommands.isUsbPhotoCacheFresh("a|all|std", cachedJpeg, 10_000L, "a|all|std", 50_000L));
        org.junit.Assert.assertFalse(SnapshotCommands.isUsbPhotoCacheFresh("a|all|std", cachedJpeg, 10_000L, "b|all|std", 50_000L));
        org.junit.Assert.assertFalse(SnapshotCommands.isUsbPhotoCacheFresh("a|all|std", cachedJpeg, 10_000L, "a|all|std", 80_000L));
        assertTrue(SnapshotCommands.PARK_PHOTO_COOLDOWN_MS <= 10_000L);
    }

    @Test
    public void autoPushParkPhotoSkipsBtDeliveredDuplicatesAndTrustedAreas() {
        byte[] jpeg = new byte[] { (byte) 0xFF, (byte) 0xD8, 1, 2 };
        java.util.List<com.kooo.evcam.automation.CarConfigStore.TrustedZone> zones = java.util.Collections.singletonList(
                new com.kooo.evcam.automation.CarConfigStore.TrustedZone("Casa Suiza", 19.3680, -99.1399, 336, true)
        );
        // Outside Trusted Areas & not yet delivered over BT -> push!
        assertTrue(SnapshotCommands.shouldAutoPushParkPhotoToNtfy(
                jpeg, 100_000L, 0L, 0L, 110_000L, 19.3725, -99.1405, zones));
        // Already delivered over BT -> skip!
        org.junit.Assert.assertFalse(SnapshotCommands.shouldAutoPushParkPhotoToNtfy(
                jpeg, 100_000L, 100_000L, 0L, 110_000L, 19.3725, -99.1405, zones));
        // Already pushed over ntfy -> skip!
        org.junit.Assert.assertFalse(SnapshotCommands.shouldAutoPushParkPhotoToNtfy(
                jpeg, 100_000L, 0L, 100_000L, 110_000L, 19.3725, -99.1405, zones));
        // Inside Trusted Area (Casa Suiza) -> skip!
        org.junit.Assert.assertFalse(SnapshotCommands.shouldAutoPushParkPhotoToNtfy(
                jpeg, 100_000L, 0L, 0L, 110_000L, 19.3680, -99.1399, zones));
    }

    @Test
    public void shouldReuseStagedDiagForcesFreshOnOffsetZeroUnlessManuallyStaged() {
        // Phone Dev Bridge upload (offset=0, not manual) -> always collect fresh!
        org.junit.Assert.assertFalse(SnapshotCommands.shouldReuseStagedDiag(true, 10_000L, 0, false));
        // Immediate BT retry (reuseRequested=true, age <= 30s) -> reuse staged gzip!
        assertTrue(SnapshotCommands.shouldReuseStagedDiag(true, 10_000L, -1, false, true));
        // Stale retry (> 30s) -> collect fresh!
        org.junit.Assert.assertFalse(SnapshotCommands.shouldReuseStagedDiag(true, 45_000L, -1, false, true));
        // Mid-transfer continuation chunk (offset > 0) -> reuse!
        assertTrue(SnapshotCommands.shouldReuseStagedDiag(true, 10_000L, 8192, false));
        // Manual "Send via BT" staged < 30s ago -> reuse!
        assertTrue(SnapshotCommands.shouldReuseStagedDiag(true, 10_000L, 0, true));
        // Manual staged > 30s ago -> collect fresh!
        org.junit.Assert.assertFalse(SnapshotCommands.shouldReuseStagedDiag(true, 45_000L, 0, true));
        // Park spot photo BT budget keeps full HD side with faster q=85 / 720 KB target
        assertEquals(85, SnapshotCommands.PARK_PHOTO_BT_JPEG_QUALITY);
        assertEquals(720 * 1024, SnapshotCommands.PARK_PHOTO_BT_MAX_BYTES);
    }

    private static byte[] buildMinimalValidWav(int samples) {
        int dataBytes = samples * 2;
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(44 + dataBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        bb.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        bb.putInt(36 + dataBytes);
        bb.put("WAVE".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        bb.put("fmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        bb.putInt(16);
        bb.putShort((short) 1);
        bb.putShort((short) 1);
        bb.putInt(16_000);
        bb.putInt(32_000);
        bb.putShort((short) 2);
        bb.putShort((short) 16);
        bb.put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        bb.putInt(dataBytes);
        for (int i = 0; i < samples; i++) {
            bb.putShort((short) (Math.sin(i * 0.2) * 12000));
        }
        return bb.array();
    }
}
