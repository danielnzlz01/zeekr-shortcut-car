/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persisted settings and per-cycle state for in-car Bluetooth Auto Sunshade.
 */
public final class AutoSunshadeStore {

    private static final String PREFS = "auto_sunshade";
    private static final String K_ENABLED = "enabled";
    private static final String K_PHONE_MAC = "phone_mac";
    private static final String K_PHONE_NAME = "phone_name";
    private static final String K_LAT = "lat";
    private static final String K_LON = "lon";
    private static final String K_SUNRISE_OFFSET = "sunrise_offset_min";
    private static final String K_SUNSET_OFFSET = "sunset_offset_min";
    private static final String K_AM_CLOSE_ELEV_DEG = "am_close_elev_deg";
    private static final String K_PM_OPEN_ELEV_DEG = "pm_open_elev_deg";
    private static final String K_LAST_OPENED_NIGHT = "last_opened_night";
    private static final String K_LAST_CLOSED_DAY = "last_closed_day";
    private static final String K_LAST_PARKED_SKIPPED_DAY = "last_parked_skipped_day";
    private static final String K_LAST_STATUS = "last_status";

    private final SharedPreferences prefs;

    private AutoSunshadeStore(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static AutoSunshadeStore of(Context context) {
        return new AutoSunshadeStore(context);
    }

    public boolean enabled() {
        return prefs.getBoolean(K_ENABLED, false);
    }

    public void setEnabled(boolean value) {
        prefs.edit().putBoolean(K_ENABLED, value).apply();
    }

    /** Empty string means "any paired phone". */
    public String phoneMac() {
        return prefs.getString(K_PHONE_MAC, "").trim();
    }

    public String phoneName() {
        return prefs.getString(K_PHONE_NAME, "").trim();
    }

    public void setPhone(String mac, String name) {
        prefs.edit()
                .putString(K_PHONE_MAC, mac == null ? "" : mac.trim())
                .putString(K_PHONE_NAME, name == null ? "" : name.trim())
                .apply();
    }

    public double lat() {
        return Double.longBitsToDouble(prefs.getLong(K_LAT, Double.doubleToRawLongBits(Double.NaN)));
    }

    public double lon() {
        return Double.longBitsToDouble(prefs.getLong(K_LON, Double.doubleToRawLongBits(Double.NaN)));
    }

    public boolean hasCoords() {
        return SolarTimes.isValidCoordinate(lat(), lon());
    }

    public void setCoords(double lat, double lon) {
        if (!SolarTimes.isValidCoordinate(lat, lon)) {
            return;
        }
        prefs.edit()
                .putLong(K_LAT, Double.doubleToRawLongBits(lat))
                .putLong(K_LON, Double.doubleToRawLongBits(lon))
                .apply();
    }

    public int sunriseOffsetMin() {
        return prefs.getInt(K_SUNRISE_OFFSET, 0);
    }

    public int sunsetOffsetMin() {
        return prefs.getInt(K_SUNSET_OFFSET, 0);
    }

    public void setOffsets(int sunriseMin, int sunsetMin) {
        prefs.edit()
                .putInt(K_SUNRISE_OFFSET, Math.max(-120, Math.min(120, sunriseMin)))
                .putInt(K_SUNSET_OFFSET, Math.max(-120, Math.min(120, sunsetMin)))
                .apply();
    }

    public int amCloseElevDeg() {
        return Math.max(SolarTimes.MIN_ELEV_DEG, Math.min(SolarTimes.MAX_ELEV_DEG,
                prefs.getInt(K_AM_CLOSE_ELEV_DEG, SolarTimes.DEFAULT_AM_CLOSE_ELEV_DEG)));
    }

    public int pmOpenElevDeg() {
        return Math.max(SolarTimes.MIN_ELEV_DEG, Math.min(SolarTimes.MAX_ELEV_DEG,
                prefs.getInt(K_PM_OPEN_ELEV_DEG, SolarTimes.DEFAULT_PM_OPEN_ELEV_DEG)));
    }

    public void setElevationAngles(int amDeg, int pmDeg) {
        prefs.edit()
                .putInt(K_AM_CLOSE_ELEV_DEG, Math.max(SolarTimes.MIN_ELEV_DEG, Math.min(SolarTimes.MAX_ELEV_DEG, amDeg)))
                .putInt(K_PM_OPEN_ELEV_DEG, Math.max(SolarTimes.MIN_ELEV_DEG, Math.min(SolarTimes.MAX_ELEV_DEG, pmDeg)))
                .apply();
    }

    public String lastOpenedNightKey() {
        return prefs.getString(K_LAST_OPENED_NIGHT, "");
    }

    public void markNightOpened(String nightKey) {
        prefs.edit().putString(K_LAST_OPENED_NIGHT, nightKey == null ? "" : nightKey).apply();
    }

    public String lastClosedDayKey() {
        return prefs.getString(K_LAST_CLOSED_DAY, "");
    }

    public void markDayClosed(String dayKey) {
        prefs.edit().putString(K_LAST_CLOSED_DAY, dayKey == null ? "" : dayKey).apply();
    }

    /** Day key ("YYYY-MM-DD") where parked sunrise close was skipped inside a Covered Trusted Area. */
    public String lastParkedSkippedDayKey() {
        return prefs.getString(K_LAST_PARKED_SKIPPED_DAY, "");
    }

    public void markParkedDaySkipped(String dayKey) {
        prefs.edit().putString(K_LAST_PARKED_SKIPPED_DAY, dayKey == null ? "" : dayKey).apply();
    }

    public String lastStatus() {
        return prefs.getString(K_LAST_STATUS, "");
    }

    public void setLastStatus(String status) {
        prefs.edit().putString(K_LAST_STATUS, status == null ? "" : status).apply();
    }
}
