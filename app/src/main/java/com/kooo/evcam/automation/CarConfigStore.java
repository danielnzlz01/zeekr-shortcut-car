/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Locale;

/**
 * Unified car-side settings synced from OpenZeekr via {@code ntfy <topic>-cmd} ({@code cmd: "car_cfg"}).
 * Persists monotonically versioned settings for Ready-to-Drive, Sentry Auto-Deterrence, and Offline Valet Guard,
 * and mirrors Sunrise/Sunset offsets straight into {@link AutoSunshadeStore}.
 */
public final class CarConfigStore {

    private static final String PREFS = "car_bridge_cfg_prefs";

    private static final String KEY_CFG_VERSION = "cfg_version";
    private static final String KEY_SYNCED_AT_MS = "synced_at_ms";

    // Smart Ready-to-Drive
    private static final String KEY_COMFORT_DEFAULT = "rtd_comfort_default";
    private static final String KEY_CLIMATE_HANDOFF_ENABLED = "rtd_climate_handoff_enabled";
    private static final String KEY_HANDOFF_TEMP_C = "rtd_handoff_temp_c";
    private static final String KEY_HANDOFF_MODE = "rtd_handoff_mode";
    private static final String KEY_HANDOFF_VALID_UNTIL_SEC = "rtd_handoff_valid_until_sec";

    // Sentry Auto-Deterrence (Phase 3 consumes these)
    private static final String KEY_DETER_ON_ALARM = "deter_on_alarm";
    private static final String KEY_DETER_ON_ALERT = "deter_on_alert";
    private static final String KEY_DETER_VOICE = "deter_voice";
    private static final String KEY_DETER_CHIME = "deter_chime";
    private static final String KEY_DETER_LIGHTS = "deter_lights";
    private static final String KEY_VOICE_LANG = "voice_lang";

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
        return prefs.getBoolean(KEY_COMFORT_DEFAULT, false);
    }

    public boolean preserveSmartClimateHandoff() {
        return prefs.getBoolean(KEY_CLIMATE_HANDOFF_ENABLED, true);
    }

    public float handoffTempC() {
        return prefs.getFloat(KEY_HANDOFF_TEMP_C, 0f);
    }

    public String handoffMode() {
        String raw = prefs.getString(KEY_HANDOFF_MODE, "");
        return raw == null ? "" : raw;
    }

    public long handoffValidUntilSec() {
        return prefs.getLong(KEY_HANDOFF_VALID_UNTIL_SEC, 0L);
    }

    public boolean hasActiveClimateHandoff(long nowEpochSec) {
        return preserveSmartClimateHandoff()
                && handoffTempC() >= 15.5f && handoffTempC() <= 28.5f
                && handoffValidUntilSec() > nowEpochSec;
    }

    public void setClimateHandoff(float tempC, String mode, long validUntilSec) {
        prefs.edit()
                .putFloat(KEY_HANDOFF_TEMP_C, clampFloat(tempC, 15.5f, 28.5f))
                .putString(KEY_HANDOFF_MODE, mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT))
                .putLong(KEY_HANDOFF_VALID_UNTIL_SEC, Math.max(0L, validUntilSec))
                .apply();
    }

    public void clearClimateHandoff() {
        prefs.edit()
                .putFloat(KEY_HANDOFF_TEMP_C, 0f)
                .putString(KEY_HANDOFF_MODE, "")
                .putLong(KEY_HANDOFF_VALID_UNTIL_SEC, 0L)
                .apply();
    }

    public boolean autoDeterOnAlarm() {
        return prefs.getBoolean(KEY_DETER_ON_ALARM, true);
    }

    public boolean autoDeterOnAlert() {
        return prefs.getBoolean(KEY_DETER_ON_ALERT, false);
    }

    public boolean deterVoiceEnabled() {
        return prefs.getBoolean(KEY_DETER_VOICE, true);
    }

    public boolean deterChimeEnabled() {
        return prefs.getBoolean(KEY_DETER_CHIME, true);
    }

    public boolean deterLightsEnabled() {
        return prefs.getBoolean(KEY_DETER_LIGHTS, true);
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

    public long valetExpiresAtSec() {
        return prefs.getLong(KEY_VALET_EXPIRES_SEC, 0L);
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

    public void clearValetAnchor() {
        prefs.edit()
                .remove(KEY_VALET_ANCHOR_LAT)
                .remove(KEY_VALET_ANCHOR_LON)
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

        // Sunshade toggle, offsets & optional fallback coords (nested "sunshade" or top-level for backwards compat)
        JsonObject sun = optObj(payload, "sunshade");
        JsonObject sunSrc = sun != null ? sun : payload;
        Boolean sunEnabled = optBool(sunSrc, "enabled");
        Integer rise = optIntObj(sunSrc, "riseOffsetMin");
        Integer set = optIntObj(sunSrc, "setOffsetMin");
        Double sunLat = optDoubleObj(sunSrc, "lat");
        Double sunLon = optDoubleObj(sunSrc, "lon");
        if (sunEnabled != null || rise != null || set != null || (sunLat != null && sunLon != null)) {
            AutoSunshadeStore sunStore = AutoSunshadeStore.of(context);
            if (sunEnabled != null) {
                sunStore.setEnabled(sunEnabled);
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

        // Smart Ready-to-Drive
        JsonObject rtd = optObj(payload, "readyToDrive");
        if (rtd != null) {
            Boolean comfort = optBool(rtd, "defaultComfortOnConnect");
            if (comfort != null) ed.putBoolean(KEY_COMFORT_DEFAULT, comfort);
            Boolean preserve = optBool(rtd, "preserveSmartClimateHandoff");
            if (preserve != null) ed.putBoolean(KEY_CLIMATE_HANDOFF_ENABLED, preserve);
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
