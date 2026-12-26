/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Unified car-side settings synced from OpenZeekr via {@code ntfy <topic>-cmd} ({@code cmd: "car_cfg"}).
 * Persists monotonically versioned settings for Ready-to-Drive, Sentry Auto-Deterrence, Offline Valet Guard,
 * and Offline Auto-Sentry (with Trusted Areas), and mirrors Sunrise/Sunset offsets into {@link AutoSunshadeStore}.
 */
public final class CarConfigStore {

    /** Circular exclusion area synced from OpenZeekr where Offline Auto-Sentry stays disarmed (and optionally covered parking for Auto Sunshade). */
    public static final class TrustedZone {
        public final String name;
        public final double lat;
        public final double lon;
        public final int radiusM;
        public final boolean covered;

        public TrustedZone(String name, double lat, double lon, int radiusM) {
            this(name, lat, lon, radiusM, false);
        }

        public TrustedZone(String name, double lat, double lon, int radiusM, boolean covered) {
            this.name = name == null ? "" : name.trim();
            this.lat = lat;
            this.lon = lon;
            this.radiusM = clampInt(radiusM, 50, 5000);
            this.covered = covered;
        }
    }

    /** Per-tier Sentry deterrence profile (Tier 3 Alert or Tier 4 Alarm). */
    public static final class DeterProfile {
        public final boolean enabled;
        /** `"none"` | `"chime"` | `"chirp"` | `"siren"` | `"custom"`. */
        public final String sound;
        /** `"none"` | `"sentry"` | `"step_back"` | `"owner_watching"`. */
        public final String voice;
        public final boolean hazard;
        public final boolean rearFog;
        public final boolean highBeam;
        public final boolean positionLights;

        public DeterProfile(boolean enabled, String sound, String voice,
                            boolean hazard, boolean rearFog, boolean highBeam) {
            this(enabled, sound, voice, hazard, rearFog, highBeam, false);
        }

        public DeterProfile(boolean enabled, String sound, String voice,
                            boolean hazard, boolean rearFog, boolean highBeam,
                            boolean positionLights) {
            this.enabled = enabled;
            this.sound = sanitizeDeterSound(sound);
            this.voice = sanitizeDeterVoice(voice);
            this.hazard = hazard;
            this.rearFog = rearFog;
            this.highBeam = highBeam;
            this.positionLights = positionLights;
        }

        public boolean hasAudio() {
            return !"none".equals(sound) || !"none".equals(voice);
        }

        public boolean hasAnyLight() {
            return hazard || rearFog || highBeam || positionLights;
        }
    }

    /** Customizable drive profile synced from OpenZeekr (Default / Sport / Comfort). */
    public static final class DriveProfile {
        /** Acceleration mode: `"comfort"`, `"standard"`, or `"sport"`. */
        public final String accel;
        /** Steering feel: `"comfort"`, `"standard"`, or `"sport"`. */
        public final String steer;
        /** Suspension damping: `"comfort"`, `"standard"`, or `"sport"`. */
        public final String damp;
        /** Brake assistance feel (saved & synced; applied once ECARX ID is mapped): `"comfort"`, `"standard"`, or `"sport"`. */
        public final String brake;

        public DriveProfile(String accel, String steer, String damp, String brake) {
            this.accel = sanitizeProfileLevel(accel, "standard");
            this.steer = sanitizeProfileLevel(steer, "standard");
            this.damp = sanitizeProfileLevel(damp, "standard");
            this.brake = sanitizeProfileLevel(brake, "standard");
        }

        public static String sanitizeProfileLevel(String raw, String fallback) {
            if (raw == null) return fallback;
            switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "comfort": return "comfort";
                case "standard": return "standard";
                case "sport": return "sport";
                default: return fallback;
            }
        }

        public static DriveProfile builtInDefault(String profileName) {
            String k = profileName == null ? "default" : profileName.trim().toLowerCase(Locale.ROOT);
            switch (k) {
                case "sport":
                    return new DriveProfile("sport", "sport", "sport", "sport");
                case "comfort":
                    return new DriveProfile("comfort", "comfort", "comfort", "comfort");
                default:
                    return new DriveProfile("comfort", "standard", "standard", "standard");
            }
        }

        public String summary() {
            return "accel=" + accel + " steer=" + steer + " damp=" + damp + " brake=" + brake;
        }
    }

    private static final String PREFS = "car_bridge_cfg_prefs";

    private static final String KEY_CFG_VERSION = "cfg_version";
    private static final String KEY_SYNCED_AT_MS = "synced_at_ms";

    // Smart Ready-to-Drive & Cabin Comfort
    private static final String KEY_COMFORT_DEFAULT = "rtd_comfort_default";
    private static final String KEY_DEFAULT_DRIVE_MODE = "rtd_default_drive_mode";
    private static final String KEY_DRIVE_PROFILES_JSON = "rtd_drive_profiles_json";
    private static final String KEY_CLIMATE_HANDOFF_ENABLED = "rtd_climate_handoff_enabled";
    private static final String KEY_HANDOFF_TEMP_C = "rtd_handoff_temp_c";
    private static final String KEY_HANDOFF_MODE = "rtd_handoff_mode";
    private static final String KEY_HANDOFF_VALID_UNTIL_SEC = "rtd_handoff_valid_until_sec";
    private static final String KEY_HANDOFF_HANDLED_AT_SEC = "rtd_handoff_handled_sec";
    private static final String KEY_KEEP_RECIRC_AC_OFF = "rtd_keep_recirc_ac_off";
    private static final String KEY_AUTO_SEAT_VENT = "rtd_auto_seat_vent";
    private static final String KEY_AUTO_SEAT_VENT_MIN_C = "rtd_auto_seat_vent_min_c";
    private static final String KEY_AUTO_SEAT_VENT_SEATS = "rtd_auto_seat_vent_seats";
    private static final String KEY_AUTO_SEAT_VENT_LEVEL = "rtd_auto_seat_vent_level";
    private static final String KEY_AUTO_SEAT_HEAT = "rtd_auto_seat_heat";
    private static final String KEY_AUTO_SEAT_HEAT_MAX_C = "rtd_auto_seat_heat_max_c";
    private static final String KEY_AUTO_SEAT_HEAT_SEATS = "rtd_auto_seat_heat_seats";
    private static final String KEY_AUTO_SEAT_HEAT_LEVEL = "rtd_auto_seat_heat_level";
    private static final String KEY_AUTO_STEER_HEAT = "rtd_auto_steer_heat";
    private static final String KEY_AUTO_STEER_HEAT_LEVEL = "rtd_auto_steer_heat_level";
    private static final String KEY_AUTO_DRIVER_MASSAGE = "rtd_auto_driver_massage";
    private static final String KEY_AUTO_MASSAGE_DELAY_MIN = "rtd_auto_massage_delay_min";
    private static final String KEY_AUTO_MASSAGE_SEATS = "rtd_auto_massage_seats";
    private static final String KEY_AUTO_MASSAGE_LEVEL = "rtd_auto_massage_level";

    /** Bitmask flags for granular seat comfort targets. */
    public static final int SEAT_DRIVER = 1;
    public static final int SEAT_PASSENGER = 2;
    public static final int SEAT_REAR = 4;

    public static final int DEFAULT_SEAT_VENT_MIN_C = 25;
    public static final int DEFAULT_SEAT_VENT_SEATS = SEAT_DRIVER | SEAT_PASSENGER;
    /** 0 = Auto (L2 at threshold, L3 at threshold + 4°C), 1..3 = fixed intensity level. */
    public static final int DEFAULT_SEAT_VENT_LEVEL = 0;
    public static final int DEFAULT_SEAT_HEAT_MAX_C = 14;
    public static final int DEFAULT_SEAT_HEAT_SEATS = SEAT_DRIVER | SEAT_PASSENGER | SEAT_REAR;
    /** 0 = Auto (L2 at threshold, L3 at threshold - 4°C), 1..3 = fixed intensity level. */
    public static final int DEFAULT_SEAT_HEAT_LEVEL = 0;
    public static final int DEFAULT_STEER_HEAT_LEVEL = 0;
    public static final int DEFAULT_MASSAGE_DELAY_MIN = 20;
    public static final int DEFAULT_MASSAGE_SEATS = SEAT_DRIVER;
    public static final int DEFAULT_MASSAGE_LEVEL = 2;

    // Sentry Auto-Deterrence (legacy flat keys + per-tier profiles)
    private static final String KEY_DETER_ON_ALARM = "deter_on_alarm";
    private static final String KEY_DETER_ON_ALERT = "deter_on_alert";
    private static final String KEY_DETER_VOICE = "deter_voice";
    private static final String KEY_DETER_CHIME = "deter_chime";
    private static final String KEY_DETER_LIGHTS = "deter_lights";
    private static final String KEY_VOICE_LANG = "voice_lang";

    private static final String KEY_T3_CONFIGURED = "deter_t3_cfg";
    private static final String KEY_T3_ENABLED = "deter_t3_enabled";
    private static final String KEY_T3_SOUND = "deter_t3_sound";
    private static final String KEY_T3_VOICE = "deter_t3_voice";
    private static final String KEY_T3_HAZARD = "deter_t3_hazard";
    private static final String KEY_T3_REAR_FOG = "deter_t3_rear_fog";
    private static final String KEY_T3_HIGH_BEAM = "deter_t3_high_beam";
    private static final String KEY_T3_POSITION = "deter_t3_position";
    private static final String KEY_T3_CUSTOM_LABEL = "deter_t3_custom_label";

    private static final String KEY_T4_CONFIGURED = "deter_t4_cfg";
    private static final String KEY_T4_ENABLED = "deter_t4_enabled";
    private static final String KEY_T4_SOUND = "deter_t4_sound";
    private static final String KEY_T4_VOICE = "deter_t4_voice";
    private static final String KEY_T4_HAZARD = "deter_t4_hazard";
    private static final String KEY_T4_REAR_FOG = "deter_t4_rear_fog";
    private static final String KEY_T4_HIGH_BEAM = "deter_t4_high_beam";
    private static final String KEY_T4_POSITION = "deter_t4_position";
    private static final String KEY_T4_CUSTOM_LABEL = "deter_t4_custom_label";

    // Offline Car-Side Valet Guard (Phase 4 consumes these)
    private static final String KEY_VALET_ACTIVE = "valet_active";
    private static final String KEY_VALET_EXPIRES_SEC = "valet_expires_sec";
    private static final String KEY_VALET_MAX_SPEED_KMH = "valet_max_speed_kmh";
    private static final String KEY_VALET_IDLE_LOCK_MIN = "valet_idle_lock_min";
    private static final String KEY_VALET_ENFORCE_COMFORT = "valet_enforce_comfort";
    private static final String KEY_VALET_CABIN_WARNINGS = "valet_cabin_warnings";
    private static final String KEY_VALET_GEOFENCE_M = "valet_geofence_m";
    private static final String KEY_VALET_ANCHOR_LAT = "valet_anchor_lat";
    private static final String KEY_VALET_ANCHOR_LON = "valet_anchor_lon";

    // Offline Car-Side Auto-Sentry (works in zero-signal underground garages)
    private static final String KEY_AUTO_SENTRY_ENABLED = "auto_sentry_enabled";
    private static final String KEY_AUTO_SENTRY_ZONES_JSON = "auto_sentry_zones_json";
    private static final String KEY_SUNSHADE_SKIP_COVERED = "sunshade_skip_covered";
    private static final String KEY_LAST_GPS_LAT = "last_valid_gps_lat";
    private static final String KEY_LAST_GPS_LON = "last_valid_gps_lon";
    private static final String KEY_LAST_GPS_AT_MS = "last_valid_gps_at_ms";
    private static final int MAX_TRUSTED_ZONES = 20;

    public static final int DEFAULT_VALET_MAX_SPEED_KMH = 30;
    public static final int DEFAULT_VALET_IDLE_LOCK_MIN = 5;
    public static final int DEFAULT_VALET_GEOFENCE_M = 300;
    public static final String DEFAULT_VOICE_LANG = "es";

    private final SharedPreferences prefs;

    private CarConfigStore(SharedPreferences prefs) {
        this.prefs = prefs;
    }

    public static CarConfigStore of(Context context) {
        return new CarConfigStore(context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE));
    }

    public long cfgVersion() {
        return prefs.getLong(KEY_CFG_VERSION, 0L);
    }

    public long syncedAtMs() {
        return prefs.getLong(KEY_SYNCED_AT_MS, 0L);
    }

    public boolean defaultComfortOnConnect() {
        return "comfort".equals(defaultDriveMode());
    }

    /** Preferred drive mode applied once per drive (`"off"`, `"comfort"`, `"standard"`, `"sport"`). */
    public String defaultDriveMode() {
        if (prefs.contains(KEY_DEFAULT_DRIVE_MODE)) {
            return sanitizeDriveMode(prefs.getString(KEY_DEFAULT_DRIVE_MODE, "off"));
        }
        return prefs.getBoolean(KEY_COMFORT_DEFAULT, false) ? "comfort" : "off";
    }

    /** ECARX {@link com.kooo.evcam.telemetry.Signal} code for {@link #defaultDriveMode()}, or {@code 0} when off. */
    public int defaultDriveModeCode() {
        return driveModeWireToSignalCode(defaultDriveMode());
    }

    public static String sanitizeDriveMode(String raw) {
        if (raw == null) return "off";
        switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "comfort": return "comfort";
            case "standard": return "standard";
            case "sport": return "sport";
            default: return "off";
        }
    }

    public static int driveModeWireToSignalCode(String wire) {
        switch (sanitizeDriveMode(wire)) {
            case "comfort": return com.kooo.evcam.telemetry.Signal.DRIVE_MODE_COMFORT;
            case "standard": return com.kooo.evcam.telemetry.Signal.DRIVE_MODE_STANDARD;
            case "sport": return com.kooo.evcam.telemetry.Signal.DRIVE_MODE_SPORT;
            default: return 0;
        }
    }

    /** Returns the synced customizable Drive Profile (`"default"`, `"sport"`, or `"comfort"`), falling back to built-in defaults. */
    public DriveProfile driveProfile(String profileName) {
        String key = sanitizeProfileKey(profileName);
        String raw = prefs.getString(KEY_DRIVE_PROFILES_JSON, "");
        return parseDriveProfile(raw, key);
    }

    public String driveProfilesJson() {
        return prefs.getString(KEY_DRIVE_PROFILES_JSON, "");
    }

    public static String sanitizeProfileKey(String raw) {
        if (raw == null) return "default";
        switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "sport": return "sport";
            case "comfort": return "comfort";
            default: return "default";
        }
    }

    public static DriveProfile parseDriveProfile(String rawJson, String profileName) {
        String key = sanitizeProfileKey(profileName);
        DriveProfile fallback = DriveProfile.builtInDefault(key);
        if (rawJson == null || rawJson.trim().isEmpty()) {
            return fallback;
        }
        try {
            JsonElement rootEl = JsonParser.parseString(rawJson.trim());
            if (!rootEl.isJsonObject()) return fallback;
            JsonObject prof = optObj(rootEl.getAsJsonObject(), key);
            if (prof == null) return fallback;
            String accel = optStr(prof, "accel");
            String steer = optStr(prof, "steer");
            String damp = optStr(prof, "damp");
            String brake = optStr(prof, "brake");
            return new DriveProfile(
                    accel.isEmpty() ? fallback.accel : accel,
                    steer.isEmpty() ? fallback.steer : steer,
                    damp.isEmpty() ? fallback.damp : damp,
                    brake.isEmpty() ? fallback.brake : brake
            );
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    public boolean preserveSmartClimateHandoff() {
        return prefs.getBoolean(KEY_CLIMATE_HANDOFF_ENABLED, true);
    }

    public boolean keepRecircOnAcOff() {
        return prefs.getBoolean(KEY_KEEP_RECIRC_AC_OFF, false);
    }

    public boolean autoSeatVentEnabled() {
        return prefs.getBoolean(KEY_AUTO_SEAT_VENT, false);
    }

    public int autoSeatVentMinC() {
        return clampInt(prefs.getInt(KEY_AUTO_SEAT_VENT_MIN_C, DEFAULT_SEAT_VENT_MIN_C), 18, 35);
    }

    public int autoSeatVentSeats() {
        return sanitizeSeatMask(prefs.getInt(KEY_AUTO_SEAT_VENT_SEATS, DEFAULT_SEAT_VENT_SEATS),
                SEAT_DRIVER | SEAT_PASSENGER, DEFAULT_SEAT_VENT_SEATS);
    }

    public int autoSeatVentLevel() {
        return clampInt(prefs.getInt(KEY_AUTO_SEAT_VENT_LEVEL, DEFAULT_SEAT_VENT_LEVEL), 0, 3);
    }

    public boolean autoSeatHeatEnabled() {
        return prefs.getBoolean(KEY_AUTO_SEAT_HEAT, false);
    }

    public int autoSeatHeatMaxC() {
        return clampInt(prefs.getInt(KEY_AUTO_SEAT_HEAT_MAX_C, DEFAULT_SEAT_HEAT_MAX_C), 0, 22);
    }

    public int autoSeatHeatSeats() {
        return sanitizeSeatMask(prefs.getInt(KEY_AUTO_SEAT_HEAT_SEATS, DEFAULT_SEAT_HEAT_SEATS),
                SEAT_DRIVER | SEAT_PASSENGER | SEAT_REAR, DEFAULT_SEAT_HEAT_SEATS);
    }

    public int autoSeatHeatLevel() {
        return clampInt(prefs.getInt(KEY_AUTO_SEAT_HEAT_LEVEL, DEFAULT_SEAT_HEAT_LEVEL), 0, 3);
    }

    public boolean autoSteerHeatEnabled() {
        return prefs.getBoolean(KEY_AUTO_STEER_HEAT, false);
    }

    public int autoSteerHeatLevel() {
        return clampInt(prefs.getInt(KEY_AUTO_STEER_HEAT_LEVEL, DEFAULT_STEER_HEAT_LEVEL), 0, 3);
    }

    public boolean autoDriverMassageEnabled() {
        return prefs.getBoolean(KEY_AUTO_DRIVER_MASSAGE, false);
    }

    public int autoMassageDelayMin() {
        return clampInt(prefs.getInt(KEY_AUTO_MASSAGE_DELAY_MIN, DEFAULT_MASSAGE_DELAY_MIN), 0, 60);
    }

    public int autoMassageSeats() {
        return sanitizeSeatMask(prefs.getInt(KEY_AUTO_MASSAGE_SEATS, DEFAULT_MASSAGE_SEATS),
                SEAT_DRIVER | SEAT_PASSENGER, DEFAULT_MASSAGE_SEATS);
    }

    public int autoMassageLevel() {
        return clampInt(prefs.getInt(KEY_AUTO_MASSAGE_LEVEL, DEFAULT_MASSAGE_LEVEL), 1, 3);
    }

    public static int sanitizeSeatMask(int raw, int allowedBits, int fallback) {
        int masked = raw & allowedBits;
        return masked != 0 ? masked : fallback;
    }

    public float handoffTempC() {
        return prefs.getFloat(KEY_HANDOFF_TEMP_C, 0f);
    }

    public long handoffValidUntilSec() {
        return prefs.getLong(KEY_HANDOFF_VALID_UNTIL_SEC, 0L);
    }

    public boolean hasActiveClimateHandoff(long nowEpochSec) {
        return preserveSmartClimateHandoff()
                && handoffTempC() >= 15.5f && handoffTempC() <= 28.5f
                && handoffValidUntilSec() > nowEpochSec;
    }

    public long lastHandoffHandledSec() {
        return prefs.getLong(KEY_HANDOFF_HANDLED_AT_SEC, 0L);
    }

    public void setClimateHandoff(float tempC, String mode, long validUntilSec) {
        setClimateHandoff(tempC, mode, validUntilSec, 0L);
    }

    /**
     * Stores an active climate handoff unless {@code issuedAtSec} is older than or equal to the
     * last applied/cleared handoff timestamp (preventing delayed ntfy replays from re-arming).
     */
    public boolean setClimateHandoff(float tempC, String mode, long validUntilSec, long issuedAtSec) {
        long handledAt = lastHandoffHandledSec();
        if (issuedAtSec > 0L && handledAt > 0L && issuedAtSec <= handledAt) {
            return false;
        }
        prefs.edit()
                .putFloat(KEY_HANDOFF_TEMP_C, clampFloat(tempC, 15.5f, 28.5f))
                .putString(KEY_HANDOFF_MODE, mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT))
                .putLong(KEY_HANDOFF_VALID_UNTIL_SEC, Math.max(0L, validUntilSec))
                .apply();
        return true;
    }

    public void clearClimateHandoff() {
        clearClimateHandoff(System.currentTimeMillis() / 1000L);
    }

    public void clearClimateHandoff(long handledAtSec) {
        long prev = lastHandoffHandledSec();
        long nextHandled = Math.max(prev, Math.max(0L, handledAtSec));
        prefs.edit()
                .putFloat(KEY_HANDOFF_TEMP_C, 0f)
                .putString(KEY_HANDOFF_MODE, "")
                .putLong(KEY_HANDOFF_VALID_UNTIL_SEC, 0L)
                .putLong(KEY_HANDOFF_HANDLED_AT_SEC, nextHandled)
                .apply();
    }

    public boolean autoDeterOnAlarm() {
        return tier4DeterProfile().enabled;
    }

    public boolean autoDeterOnAlert() {
        return tier3DeterProfile().enabled;
    }

    public boolean deterVoiceEnabled() {
        return !"none".equals(tier4DeterProfile().voice);
    }

    public boolean deterChimeEnabled() {
        return !"none".equals(tier4DeterProfile().sound);
    }

    public boolean deterLightsEnabled() {
        return tier4DeterProfile().hasAnyLight();
    }

    public DeterProfile tier3DeterProfile() {
        if (!prefs.getBoolean(KEY_T3_CONFIGURED, false)) {
            boolean legacyOn = prefs.getBoolean(KEY_DETER_ON_ALERT, false);
            String legacySound = prefs.getBoolean(KEY_DETER_CHIME, true) ? "chime" : "none";
            String legacyVoice = prefs.getBoolean(KEY_DETER_VOICE, true) ? "sentry" : "none";
            boolean legacyLights = prefs.getBoolean(KEY_DETER_LIGHTS, true);
            return new DeterProfile(legacyOn, legacySound, legacyVoice, legacyLights, legacyLights, false, legacyLights);
        }
        return new DeterProfile(
                prefs.getBoolean(KEY_T3_ENABLED, false),
                prefs.getString(KEY_T3_SOUND, "chirp"),
                prefs.getString(KEY_T3_VOICE, "none"),
                prefs.getBoolean(KEY_T3_HAZARD, true),
                prefs.getBoolean(KEY_T3_REAR_FOG, false),
                prefs.getBoolean(KEY_T3_HIGH_BEAM, false),
                prefs.getBoolean(KEY_T3_POSITION, true)
        );
    }

    public DeterProfile tier4DeterProfile() {
        if (!prefs.getBoolean(KEY_T4_CONFIGURED, false)) {
            boolean legacyOn = prefs.getBoolean(KEY_DETER_ON_ALARM, true);
            String legacySound = prefs.getBoolean(KEY_DETER_CHIME, true) ? "chime" : "none";
            String legacyVoice = prefs.getBoolean(KEY_DETER_VOICE, true) ? "sentry" : "none";
            boolean legacyLights = prefs.getBoolean(KEY_DETER_LIGHTS, true);
            return new DeterProfile(legacyOn, legacySound, legacyVoice, legacyLights, legacyLights, false, legacyLights);
        }
        return new DeterProfile(
                prefs.getBoolean(KEY_T4_ENABLED, true),
                prefs.getString(KEY_T4_SOUND, "chime"),
                prefs.getString(KEY_T4_VOICE, "sentry"),
                prefs.getBoolean(KEY_T4_HAZARD, true),
                prefs.getBoolean(KEY_T4_REAR_FOG, true),
                prefs.getBoolean(KEY_T4_HIGH_BEAM, false),
                prefs.getBoolean(KEY_T4_POSITION, true)
        );
    }

    public void setCustomAudioLabel(String slot, String label) {
        String key = "tier3".equalsIgnoreCase(slot) ? KEY_T3_CUSTOM_LABEL
                : ("tier4".equalsIgnoreCase(slot) ? KEY_T4_CUSTOM_LABEL : null);
        if (key == null) return;
        String clean = label == null ? "" : label.trim();
        if (clean.length() > 48) clean = clean.substring(0, 48);
        prefs.edit().putString(key, clean).apply();
    }

    public static String sanitizeDeterSound(String raw) {
        if (raw == null) return "none";
        switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "chime": return "chime";
            case "chirp": return "chirp";
            case "siren": return "siren";
            case "custom": return "custom";
            default: return "none";
        }
    }

    public static String sanitizeDeterVoice(String raw) {
        if (raw == null) return "none";
        switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "sentry":
            case "recording": return "sentry";
            case "step_back":
            case "stepback": return "step_back";
            case "owner_watching":
            case "watching": return "owner_watching";
            default: return "none";
        }
    }

    public String voiceLang() {
        String raw = prefs.getString(KEY_VOICE_LANG, DEFAULT_VOICE_LANG);
        return "en".equalsIgnoreCase(raw) ? "en" : "es";
    }

    public boolean valetActive(long nowEpochSec) {
        if (!prefs.getBoolean(KEY_VALET_ACTIVE, false)) {
            return false;
        }
        long exp = prefs.getLong(KEY_VALET_EXPIRES_SEC, 0L);
        return exp == 0L || nowEpochSec < exp;
    }

    public int valetMaxSpeedKmh() {
        return clampInt(prefs.getInt(KEY_VALET_MAX_SPEED_KMH, DEFAULT_VALET_MAX_SPEED_KMH), 15, 120);
    }

    public int valetIdleLockMin() {
        return clampInt(prefs.getInt(KEY_VALET_IDLE_LOCK_MIN, DEFAULT_VALET_IDLE_LOCK_MIN), 2, 30);
    }

    public boolean valetEnforceComfort() {
        return prefs.getBoolean(KEY_VALET_ENFORCE_COMFORT, true);
    }

    public boolean valetCabinWarnings() {
        return prefs.getBoolean(KEY_VALET_CABIN_WARNINGS, true);
    }

    /** Valet geofence radius in meters (`0` = disabled, otherwise 100..5000 m, default 300 m). */
    public int valetGeofenceRadiusM() {
        int raw = prefs.getInt(KEY_VALET_GEOFENCE_M, DEFAULT_VALET_GEOFENCE_M);
        return sanitizeGeofenceM(raw);
    }

    public double valetAnchorLat() {
        return Double.longBitsToDouble(prefs.getLong(KEY_VALET_ANCHOR_LAT, Double.doubleToRawLongBits(Double.NaN)));
    }

    public double valetAnchorLon() {
        return Double.longBitsToDouble(prefs.getLong(KEY_VALET_ANCHOR_LON, Double.doubleToRawLongBits(Double.NaN)));
    }

    public boolean hasValetAnchor() {
        return SolarTimes.isValidCoordinate(valetAnchorLat(), valetAnchorLon());
    }

    public void setValetAnchor(double lat, double lon) {
        if (!SolarTimes.isValidCoordinate(lat, lon)) {
            return;
        }
        prefs.edit()
                .putLong(KEY_VALET_ANCHOR_LAT, Double.doubleToRawLongBits(lat))
                .putLong(KEY_VALET_ANCHOR_LON, Double.doubleToRawLongBits(lon))
                .apply();
    }

    public void setValetActive(boolean active, long expiresAtSec) {
        SharedPreferences.Editor ed = prefs.edit()
                .putBoolean(KEY_VALET_ACTIVE, active)
                .putLong(KEY_VALET_EXPIRES_SEC, active ? Math.max(0L, expiresAtSec) : 0L);
        if (!active) {
            ed.remove(KEY_VALET_ANCHOR_LAT).remove(KEY_VALET_ANCHOR_LON);
        }
        ed.apply();
    }

    public boolean offlineAutoSentryEnabled() {
        return prefs.getBoolean(KEY_AUTO_SENTRY_ENABLED, false);
    }

    public boolean sunshadeSkipCoveredZones() {
        return prefs.getBoolean(KEY_SUNSHADE_SKIP_COVERED, false);
    }

    private static volatile String cachedZonesRaw;
    private static volatile List<TrustedZone> cachedZonesParsed;

    public List<TrustedZone> trustedZones() {
        String raw = prefs.getString(KEY_AUTO_SENTRY_ZONES_JSON, "");
        String key = raw == null ? "" : raw;
        if (key.equals(cachedZonesRaw) && cachedZonesParsed != null) {
            return cachedZonesParsed;
        }
        List<TrustedZone> parsed = Collections.unmodifiableList(parseTrustedZonesJson(key));
        cachedZonesRaw = key;
        cachedZonesParsed = parsed;
        return parsed;
    }

    /**
     * Returns the matching Covered Trusted Area's label if {@code (lat, lon)} lies inside any synced
     * zone marked {@code covered = true}, or {@code null} otherwise.
     */
    public static String matchCoveredZone(double lat, double lon, List<TrustedZone> zones) {
        if (!SolarTimes.isValidCoordinate(lat, lon) || zones == null || zones.isEmpty()) {
            return null;
        }
        for (TrustedZone z : zones) {
            if (z == null || !z.covered || !SolarTimes.isValidCoordinate(z.lat, z.lon)) {
                continue;
            }
            if (distanceMeters(lat, lon, z.lat, z.lon) <= z.radiusM) {
                return z.name.isEmpty() ? "Covered Trusted Area" : z.name;
            }
        }
        return null;
    }

    /**
     * Returns the matching Trusted Area's label if {@code (lat, lon)} lies inside any synced
     * Trusted Zone (covered or uncovered), or {@code null} otherwise.
     */
    public static String matchTrustedZone(double lat, double lon, List<TrustedZone> zones) {
        if (!SolarTimes.isValidCoordinate(lat, lon) || zones == null || zones.isEmpty()) {
            return null;
        }
        for (TrustedZone z : zones) {
            if (z == null || !SolarTimes.isValidCoordinate(z.lat, z.lon)) {
                continue;
            }
            if (distanceMeters(lat, lon, z.lat, z.lon) <= z.radiusM) {
                return z.name.isEmpty() ? "Trusted Area" : z.name;
            }
        }
        return null;
    }

    /** Pure WGS-84 Haversine distance in meters. */
    public static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double r = 6_371_008.8;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2.0) * Math.sin(dLon / 2.0);
        double c = 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return r * c;
    }

    public void recordLastValidGps(double lat, double lon, long nowWallMs) {
        if (!SolarTimes.isValidCoordinate(lat, lon) || nowWallMs <= 0L) {
            return;
        }
        prefs.edit()
                .putLong(KEY_LAST_GPS_LAT, Double.doubleToRawLongBits(lat))
                .putLong(KEY_LAST_GPS_LON, Double.doubleToRawLongBits(lon))
                .putLong(KEY_LAST_GPS_AT_MS, nowWallMs)
                .apply();
    }

    public double lastValidGpsLat() {
        return Double.longBitsToDouble(prefs.getLong(KEY_LAST_GPS_LAT, Double.doubleToRawLongBits(Double.NaN)));
    }

    public double lastValidGpsLon() {
        return Double.longBitsToDouble(prefs.getLong(KEY_LAST_GPS_LON, Double.doubleToRawLongBits(Double.NaN)));
    }

    public long lastValidGpsAtMs() {
        return prefs.getLong(KEY_LAST_GPS_AT_MS, 0L);
    }

    /** Pure JSON parser for persisted / synced Trusted Areas (unit-tested in {@code OfflineAutoSentryTest}). */
    public static List<TrustedZone> parseTrustedZonesJson(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptyList();
        }
        try {
            JsonElement parsed = JsonParser.parseString(raw);
            if (parsed == null || !parsed.isJsonArray()) {
                return Collections.emptyList();
            }
            return parseTrustedZonesArray(parsed.getAsJsonArray());
        } catch (RuntimeException e) {
            return Collections.emptyList();
        }
    }

    private static List<TrustedZone> parseTrustedZonesArray(JsonArray arr) {
        if (arr == null || arr.size() == 0) {
            return Collections.emptyList();
        }
        List<TrustedZone> out = new ArrayList<>();
        for (int i = 0; i < arr.size() && out.size() < MAX_TRUSTED_ZONES; i++) {
            JsonElement el = arr.get(i);
            if (el == null || !el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            Double lat = optDoubleObj(o, "lat");
            Double lon = optDoubleObj(o, "lon");
            if (lat == null || lon == null || !SolarTimes.isValidCoordinate(lat, lon)) continue;
            Integer rad = optIntObj(o, "radiusM");
            int radiusM = rad != null ? rad : 150;
            String name = optStr(o, "name");
            Boolean cov = optBool(o, "covered");
            out.add(new TrustedZone(name, lat, lon, radiusM, Boolean.TRUE.equals(cov)));
        }
        return out;
    }

    public static String serializeTrustedZonesJson(List<TrustedZone> zones) {
        if (zones == null || zones.isEmpty()) {
            return "[]";
        }
        JsonArray arr = new JsonArray();
        for (int i = 0; i < zones.size() && i < MAX_TRUSTED_ZONES; i++) {
            TrustedZone z = zones.get(i);
            if (z == null || !SolarTimes.isValidCoordinate(z.lat, z.lon)) continue;
            JsonObject o = new JsonObject();
            o.addProperty("name", z.name);
            o.addProperty("lat", z.lat);
            o.addProperty("lon", z.lon);
            o.addProperty("radiusM", z.radiusM);
            if (z.covered) {
                o.addProperty("covered", true);
            }
            arr.add(o);
        }
        return arr.toString();
    }

    /**
     * Applies a {@code car_cfg} JSON payload from OpenZeekr atomically and mirrors sunshade offsets
     * into {@link AutoSunshadeStore}. Returns the effective persisted {@code cfgVersion}.
     */
    public long applyRemoteConfig(Context context, JsonObject payload, long nowMs) {
        if (payload == null) {
            return cfgVersion();
        }
        long incomingVer = optLong(payload, "cfgVersion", 0L);
        long currentVer = cfgVersion();
        if (incomingVer > 0L && incomingVer < currentVer) {
            // Stale out-of-order config packet; keep newer local version but still allow ACK with current version.
            return currentVer;
        }
        long nextVer = incomingVer > 0L ? incomingVer : Math.max(currentVer + 1L, nowMs / 1000L);
        SharedPreferences.Editor ed = prefs.edit()
                .putLong(KEY_CFG_VERSION, nextVer)
                .putLong(KEY_SYNCED_AT_MS, nowMs);

        // Sunshade toggle, elevation cutoffs & optional fallback coords (nested "sunshade" or top-level)
        JsonObject sun = optObj(payload, "sunshade");
        JsonObject sunSrc = sun != null ? sun : payload;
        Boolean sunEnabled = optBool(sunSrc, "enabled");
        Integer amElev = optIntObj(sunSrc, "amCloseElevDeg");
        Integer pmElev = optIntObj(sunSrc, "pmOpenElevDeg");
        Integer rise = optIntObj(sunSrc, "riseOffsetMin");
        Integer set = optIntObj(sunSrc, "setOffsetMin");
        Double sunLat = optDoubleObj(sunSrc, "lat");
        Double sunLon = optDoubleObj(sunSrc, "lon");
        Boolean skipCovered = optBool(sunSrc, "skipCoveredZones");
        if (skipCovered != null) {
            ed.putBoolean(KEY_SUNSHADE_SKIP_COVERED, skipCovered);
        }
        if (sunEnabled != null || amElev != null || pmElev != null
                || rise != null || set != null || (sunLat != null && sunLon != null)) {
            AutoSunshadeStore sunStore = AutoSunshadeStore.of(context);
            if (sunEnabled != null) {
                sunStore.setEnabled(sunEnabled);
            }
            if (amElev != null || pmElev != null) {
                int nextAm = amElev != null ? amElev : sunStore.amCloseElevDeg();
                int nextPm = pmElev != null ? pmElev : sunStore.pmOpenElevDeg();
                sunStore.setElevationAngles(nextAm, nextPm);
            }
            if (rise != null || set != null) {
                int nextRise = rise != null ? rise : sunStore.sunriseOffsetMin();
                int nextSet = set != null ? set : sunStore.sunsetOffsetMin();
                sunStore.setOffsets(nextRise, nextSet);
            }
            if (!sunStore.hasCoords() && sunLat != null && sunLon != null
                    && SolarTimes.isValidCoordinate(sunLat, sunLon)) {
                sunStore.setCoords(sunLat, sunLon);
            }
            AutoSunshade.settingsChanged(context);
        }

        // Smart Ready-to-Drive & Cabin Comfort
        JsonObject rtd = optObj(payload, "readyToDrive");
        if (rtd != null) {
            String driveModeRaw = optStr(rtd, "defaultDriveMode");
            Boolean comfort = optBool(rtd, "defaultComfortOnConnect");
            if (driveModeRaw != null && !driveModeRaw.isEmpty()) {
                String cleanMode = sanitizeDriveMode(driveModeRaw);
                ed.putString(KEY_DEFAULT_DRIVE_MODE, cleanMode);
                ed.putBoolean(KEY_COMFORT_DEFAULT, "comfort".equals(cleanMode));
            } else if (comfort != null) {
                ed.putBoolean(KEY_COMFORT_DEFAULT, comfort);
                ed.putString(KEY_DEFAULT_DRIVE_MODE, comfort ? "comfort" : "off");
            }
            Boolean preserve = optBool(rtd, "preserveSmartClimateHandoff");
            if (preserve != null) ed.putBoolean(KEY_CLIMATE_HANDOFF_ENABLED, preserve);
            Boolean keepRecirc = optBool(rtd, "keepRecircOnAcOff");
            if (keepRecirc != null) ed.putBoolean(KEY_KEEP_RECIRC_AC_OFF, keepRecirc);
            Boolean seatVent = optBool(rtd, "autoSeatVentEnabled");
            if (seatVent != null) ed.putBoolean(KEY_AUTO_SEAT_VENT, seatVent);
            Integer seatVentMin = optIntObj(rtd, "autoSeatVentMinC");
            if (seatVentMin != null) ed.putInt(KEY_AUTO_SEAT_VENT_MIN_C, clampInt(seatVentMin, 18, 35));
            Integer seatVentSeats = optIntObj(rtd, "autoSeatVentSeats");
            if (seatVentSeats != null) {
                ed.putInt(KEY_AUTO_SEAT_VENT_SEATS,
                        sanitizeSeatMask(seatVentSeats, SEAT_DRIVER | SEAT_PASSENGER, DEFAULT_SEAT_VENT_SEATS));
            }
            Integer seatVentLevel = optIntObj(rtd, "autoSeatVentLevel");
            if (seatVentLevel != null) ed.putInt(KEY_AUTO_SEAT_VENT_LEVEL, clampInt(seatVentLevel, 0, 3));
            Boolean seatHeat = optBool(rtd, "autoSeatHeatEnabled");
            if (seatHeat != null) ed.putBoolean(KEY_AUTO_SEAT_HEAT, seatHeat);
            Integer seatHeatMax = optIntObj(rtd, "autoSeatHeatMaxC");
            if (seatHeatMax != null) ed.putInt(KEY_AUTO_SEAT_HEAT_MAX_C, clampInt(seatHeatMax, 0, 22));
            Integer seatHeatSeats = optIntObj(rtd, "autoSeatHeatSeats");
            if (seatHeatSeats != null) {
                ed.putInt(KEY_AUTO_SEAT_HEAT_SEATS,
                        sanitizeSeatMask(seatHeatSeats, SEAT_DRIVER | SEAT_PASSENGER | SEAT_REAR, DEFAULT_SEAT_HEAT_SEATS));
            }
            Integer seatHeatLevel = optIntObj(rtd, "autoSeatHeatLevel");
            if (seatHeatLevel != null) ed.putInt(KEY_AUTO_SEAT_HEAT_LEVEL, clampInt(seatHeatLevel, 0, 3));
            Boolean steerHeat = optBool(rtd, "autoSteerHeatEnabled");
            if (steerHeat != null) ed.putBoolean(KEY_AUTO_STEER_HEAT, steerHeat);
            Integer steerHeatLevel = optIntObj(rtd, "autoSteerHeatLevel");
            if (steerHeatLevel != null) ed.putInt(KEY_AUTO_STEER_HEAT_LEVEL, clampInt(steerHeatLevel, 0, 3));
            Boolean drvMassage = optBool(rtd, "autoDriverMassageEnabled");
            if (drvMassage != null) ed.putBoolean(KEY_AUTO_DRIVER_MASSAGE, drvMassage);
            Integer massageDelay = optIntObj(rtd, "autoMassageDelayMin");
            if (massageDelay != null) ed.putInt(KEY_AUTO_MASSAGE_DELAY_MIN, clampInt(massageDelay, 0, 60));
            Integer massageSeats = optIntObj(rtd, "autoMassageSeats");
            if (massageSeats != null) {
                ed.putInt(KEY_AUTO_MASSAGE_SEATS,
                        sanitizeSeatMask(massageSeats, SEAT_DRIVER | SEAT_PASSENGER, DEFAULT_MASSAGE_SEATS));
            }
            Integer massageLevel = optIntObj(rtd, "autoMassageLevel");
            if (massageLevel != null) ed.putInt(KEY_AUTO_MASSAGE_LEVEL, clampInt(massageLevel, 1, 3));
            String dpJson = optStr(rtd, "driveProfilesJson");
            if (!dpJson.isEmpty()) {
                ed.putString(KEY_DRIVE_PROFILES_JSON, dpJson);
            } else {
                JsonObject dpObj = optObj(rtd, "driveProfiles");
                if (dpObj != null) {
                    ed.putString(KEY_DRIVE_PROFILES_JSON, dpObj.toString());
                }
            }
        }

        // Sentry Auto-Deterrence
        JsonObject det = optObj(payload, "deterrence");
        if (det != null) {
            Boolean onAlarm = optBool(det, "autoDeterOnAlarm");
            if (onAlarm != null) ed.putBoolean(KEY_DETER_ON_ALARM, onAlarm);
            Boolean onAlert = optBool(det, "autoDeterOnAlert");
            if (onAlert != null) ed.putBoolean(KEY_DETER_ON_ALERT, onAlert);
            Boolean voice = optBool(det, "voiceEnabled");
            if (voice != null) ed.putBoolean(KEY_DETER_VOICE, voice);
            Boolean chime = optBool(det, "chimeEnabled");
            if (chime != null) ed.putBoolean(KEY_DETER_CHIME, chime);
            Boolean lights = optBool(det, "lightsEnabled");
            if (lights != null) ed.putBoolean(KEY_DETER_LIGHTS, lights);
            String lang = optStr(det, "lang");
            if ("es".equalsIgnoreCase(lang) || "en".equalsIgnoreCase(lang)) {
                ed.putString(KEY_VOICE_LANG, lang.toLowerCase(Locale.ROOT));
            }
            JsonObject t3 = optObj(det, "tier3");
            if (t3 != null) {
                ed.putBoolean(KEY_T3_CONFIGURED, true);
                Boolean en = optBool(t3, "enabled");
                if (en != null) ed.putBoolean(KEY_T3_ENABLED, en);
                String snd = optStr(t3, "sound");
                if (!snd.isEmpty()) ed.putString(KEY_T3_SOUND, sanitizeDeterSound(snd));
                String vox = optStr(t3, "voice");
                if (!vox.isEmpty()) ed.putString(KEY_T3_VOICE, sanitizeDeterVoice(vox));
                Boolean hz = optBool(t3, "hazard");
                if (hz != null) ed.putBoolean(KEY_T3_HAZARD, hz);
                Boolean rf = optBool(t3, "rearFog");
                if (rf != null) ed.putBoolean(KEY_T3_REAR_FOG, rf);
                Boolean hb = optBool(t3, "highBeam");
                if (hb != null) ed.putBoolean(KEY_T3_HIGH_BEAM, hb);
                Boolean pos = optBool(t3, "positionLights");
                if (pos != null) ed.putBoolean(KEY_T3_POSITION, pos);
            }
            JsonObject t4 = optObj(det, "tier4");
            if (t4 != null) {
                ed.putBoolean(KEY_T4_CONFIGURED, true);
                Boolean en = optBool(t4, "enabled");
                if (en != null) ed.putBoolean(KEY_T4_ENABLED, en);
                String snd = optStr(t4, "sound");
                if (!snd.isEmpty()) ed.putString(KEY_T4_SOUND, sanitizeDeterSound(snd));
                String vox = optStr(t4, "voice");
                if (!vox.isEmpty()) ed.putString(KEY_T4_VOICE, sanitizeDeterVoice(vox));
                Boolean hz = optBool(t4, "hazard");
                if (hz != null) ed.putBoolean(KEY_T4_HAZARD, hz);
                Boolean rf = optBool(t4, "rearFog");
                if (rf != null) ed.putBoolean(KEY_T4_REAR_FOG, rf);
                Boolean hb = optBool(t4, "highBeam");
                if (hb != null) ed.putBoolean(KEY_T4_HIGH_BEAM, hb);
                Boolean pos = optBool(t4, "positionLights");
                if (pos != null) ed.putBoolean(KEY_T4_POSITION, pos);
            }
        }

        // Valet Guard
        JsonObject valet = optObj(payload, "valet");
        if (valet != null) {
            Boolean active = optBool(valet, "active");
            if (active != null) {
                ed.putBoolean(KEY_VALET_ACTIVE, active);
                if (!active) {
                    ed.remove(KEY_VALET_ANCHOR_LAT).remove(KEY_VALET_ANCHOR_LON);
                }
            }
            Long exp = optLongObj(valet, "expiresAtSec");
            if (exp != null) ed.putLong(KEY_VALET_EXPIRES_SEC, Math.max(0L, exp));
            Integer maxSpd = optIntObj(valet, "maxSpeedKmh");
            if (maxSpd != null) ed.putInt(KEY_VALET_MAX_SPEED_KMH, clampInt(maxSpd, 15, 120));
            Integer idleMin = optIntObj(valet, "autoLockIdleMin");
            if (idleMin != null) ed.putInt(KEY_VALET_IDLE_LOCK_MIN, clampInt(idleMin, 2, 30));
            Boolean enfComfort = optBool(valet, "enforceComfort");
            if (enfComfort != null) ed.putBoolean(KEY_VALET_ENFORCE_COMFORT, enfComfort);
            Boolean cabWarn = optBool(valet, "cabinWarnings");
            if (cabWarn != null) ed.putBoolean(KEY_VALET_CABIN_WARNINGS, cabWarn);
            Integer geoM = optIntObj(valet, "geofenceRadiusM");
            if (geoM != null) ed.putInt(KEY_VALET_GEOFENCE_M, sanitizeGeofenceM(geoM));
            Double anchorLat = optDoubleObj(valet, "anchorLat");
            Double anchorLon = optDoubleObj(valet, "anchorLon");
            if (Boolean.TRUE.equals(active) && anchorLat != null && anchorLon != null
                    && SolarTimes.isValidCoordinate(anchorLat, anchorLon)) {
                ed.putLong(KEY_VALET_ANCHOR_LAT, Double.doubleToRawLongBits(anchorLat));
                ed.putLong(KEY_VALET_ANCHOR_LON, Double.doubleToRawLongBits(anchorLon));
            }
        }

        // Offline Car-Side Auto-Sentry (synced toggle + Trusted Areas)
        JsonObject autoSentry = optObj(payload, "autoSentry");
        if (autoSentry != null) {
            Boolean enabled = optBool(autoSentry, "enabled");
            if (enabled != null) {
                ed.putBoolean(KEY_AUTO_SENTRY_ENABLED, enabled);
            }
            JsonElement zonesEl = autoSentry.get("trustedZones");
            if (zonesEl != null && zonesEl.isJsonArray()) {
                List<TrustedZone> parsed = parseTrustedZonesArray(zonesEl.getAsJsonArray());
                ed.putString(KEY_AUTO_SENTRY_ZONES_JSON, serializeTrustedZonesJson(parsed));
            }
        }

        ed.apply();
        return nextVer;
    }

    public static int sanitizeGeofenceM(int raw) {
        if (raw <= 0) return 0;
        return clampInt(raw, 100, 5000);
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static float clampFloat(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private static JsonObject optObj(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
    }

    private static Boolean optBool(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return null;
        try {
            return el.getAsBoolean();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Integer optIntObj(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return null;
        try {
            return el.getAsInt();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Long optLongObj(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return null;
        try {
            return el.getAsLong();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Double optDoubleObj(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return null;
        try {
            return el.getAsDouble();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static long optLong(JsonObject obj, String key, long fallback) {
        Long v = optLongObj(obj, key);
        return v != null ? v : fallback;
    }

    private static String optStr(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return "";
        return el.getAsString().trim();
    }
}
