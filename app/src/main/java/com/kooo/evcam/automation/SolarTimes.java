/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Pure offline NOAA sunrise/sunset calculator for in-car Auto Sunshade (no network needed).
 */
public final class SolarTimes {

    /** Official sunrise/sunset zenith angle (90°50' accounting for solar disc + atmospheric refraction). */
    private static final double ZENITH_DEG = 90.833;
    private static final double FALLBACK_SUNRISE_MIN = 7.0 * 60.0;
    private static final double FALLBACK_SUNSET_MIN = 19.0 * 60.0;

    private SolarTimes() {
    }

    public static final class DayWindow {
        public final long sunriseMs;
        public final long sunsetMs;
        public final boolean usedFallback;

        DayWindow(long sunriseMs, long sunsetMs, boolean usedFallback) {
            this.sunriseMs = sunriseMs;
            this.sunsetMs = sunsetMs;
            this.usedFallback = usedFallback;
        }
    }

    public static final class Evaluation {
        /** True between sunset and sunrise (nighttime -> sunshade open window). */
        public final boolean isNight;
        /** Identifier for the night cycle (YYYY-MM-DD of the sunset that started/starts this night). */
        public final String nightKey;
        /** Identifier for the daytime cycle (YYYY-MM-DD of today's sunrise). */
        public final String dayKey;
        /** During daytime, the nightKey that just ended at sunrise (used to decide if sunrise close is needed). */
        public final String endingNightKey;
        public final long todaySunriseMs;
        public final long todaySunsetMs;
        public final long nextTransitionMs;
        public final boolean usedFallback;

        Evaluation(boolean isNight, String nightKey, String dayKey, String endingNightKey,
                   long todaySunriseMs, long todaySunsetMs, long nextTransitionMs, boolean usedFallback) {
            this.isNight = isNight;
            this.nightKey = nightKey;
            this.dayKey = dayKey;
            this.endingNightKey = endingNightKey;
            this.todaySunriseMs = todaySunriseMs;
            this.todaySunsetMs = todaySunsetMs;
            this.nextTransitionMs = nextTransitionMs;
            this.usedFallback = usedFallback;
        }
    }

    public static boolean isValidCoordinate(double latDeg, double lonDeg) {
        if (Double.isNaN(latDeg) || Double.isNaN(lonDeg)
                || Double.isInfinite(latDeg) || Double.isInfinite(lonDeg)) {
            return false;
        }
        if (Math.abs(latDeg) > 90.0 || Math.abs(lonDeg) > 180.0) {
            return false;
        }
        return !(Math.abs(latDeg) < 1e-4 && Math.abs(lonDeg) < 1e-4);
    }

    public static Evaluation evaluate(long nowMs, double latDeg, double lonDeg, TimeZone tz,
                                      int sunriseOffsetMin, int sunsetOffsetMin) {
        TimeZone zone = tz != null ? tz : TimeZone.getDefault();
        Calendar cal = Calendar.getInstance(zone, Locale.US);
        cal.setTimeInMillis(nowMs);
        int year = cal.get(Calendar.YEAR);
        int month = cal.get(Calendar.MONTH);
        int day = cal.get(Calendar.DAY_OF_MONTH);

        DayWindow today = computeDay(year, month, day, latDeg, lonDeg, zone, sunriseOffsetMin, sunsetOffsetMin);
        Calendar tomorrowCal = (Calendar) cal.clone();
        tomorrowCal.add(Calendar.DAY_OF_MONTH, 1);
        DayWindow tomorrow = computeDay(
                tomorrowCal.get(Calendar.YEAR),
                tomorrowCal.get(Calendar.MONTH),
                tomorrowCal.get(Calendar.DAY_OF_MONTH),
                latDeg, lonDeg, zone, sunriseOffsetMin, sunsetOffsetMin);

        Calendar yesterdayCal = (Calendar) cal.clone();
        yesterdayCal.add(Calendar.DAY_OF_MONTH, -1);

        String todayStr = dateKey(cal);
        String yesterdayStr = dateKey(yesterdayCal);

        if (nowMs < today.sunriseMs) {
            // Early morning before today's sunrise -> still in yesterday's night cycle
            return new Evaluation(
                    true,
                    yesterdayStr,
                    todayStr,
                    yesterdayStr,
                    today.sunriseMs,
                    today.sunsetMs,
                    today.sunriseMs,
                    today.usedFallback);
        }
        if (nowMs < today.sunsetMs) {
            // Daytime: between today's sunrise and today's sunset
            return new Evaluation(
                    false,
                    todayStr,
                    todayStr,
                    yesterdayStr,
                    today.sunriseMs,
                    today.sunsetMs,
                    today.sunsetMs,
                    today.usedFallback);
        }
        // Evening after today's sunset -> today's night cycle until tomorrow's sunrise
        return new Evaluation(
                true,
                todayStr,
                dateKey(tomorrowCal),
                todayStr,
                today.sunriseMs,
                today.sunsetMs,
                tomorrow.sunriseMs,
                today.usedFallback);
    }

    public static DayWindow computeDay(int year, int monthZeroBased, int dayOfMonth,
                                       double latDeg, double lonDeg, TimeZone tz,
                                       int sunriseOffsetMin, int sunsetOffsetMin) {
        Calendar midnight = Calendar.getInstance(tz, Locale.US);
        midnight.clear();
        midnight.set(year, monthZeroBased, dayOfMonth, 0, 0, 0);
        midnight.set(Calendar.MILLISECOND, 0);
        long midnightMs = midnight.getTimeInMillis();

        int dayOfYear = midnight.get(Calendar.DAY_OF_YEAR);
        double tzOffsetHours = tz.getOffset(midnightMs + 12L * 3600_000L) / 3_600_000.0;

        if (!isValidCoordinate(latDeg, lonDeg)) {
            return new DayWindow(
                    midnightMs + Math.round((FALLBACK_SUNRISE_MIN + sunriseOffsetMin) * 60_000.0),
                    midnightMs + Math.round((FALLBACK_SUNSET_MIN + sunsetOffsetMin) * 60_000.0),
                    true);
        }

        double riseMin = noaaSolarMinutes(dayOfYear, latDeg, lonDeg, tzOffsetHours, true);
        double setMin = noaaSolarMinutes(dayOfYear, latDeg, lonDeg, tzOffsetHours, false);
        if (Double.isNaN(riseMin) || Double.isNaN(setMin)) {
            return new DayWindow(
                    midnightMs + Math.round((FALLBACK_SUNRISE_MIN + sunriseOffsetMin) * 60_000.0),
                    midnightMs + Math.round((FALLBACK_SUNSET_MIN + sunsetOffsetMin) * 60_000.0),
                    true);
        }
        long riseMs = midnightMs + Math.round((riseMin + sunriseOffsetMin) * 60_000.0);
        long setMs = midnightMs + Math.round((setMin + sunsetOffsetMin) * 60_000.0);
        return new DayWindow(riseMs, setMs, false);
    }

    /**
     * Standard NOAA solar event approximation (minutes from local midnight).
     */
    private static double noaaSolarMinutes(int dayOfYear, double latDeg, double lonDeg,
                                           double tzOffsetHours, boolean isSunrise) {
        double gamma = 2.0 * Math.PI / 365.0 * (dayOfYear - 1 + ((isSunrise ? 6.0 : 18.0) - 12.0) / 24.0);
        double eqTime = 229.18 * (0.000075
                + 0.001868 * Math.cos(gamma)
                - 0.032077 * Math.sin(gamma)
                - 0.014615 * Math.cos(2.0 * gamma)
                - 0.040849 * Math.sin(2.0 * gamma));
        double decl = 0.006918
                - 0.399912 * Math.cos(gamma)
                + 0.070257 * Math.sin(gamma)
                - 0.006758 * Math.cos(2.0 * gamma)
                + 0.000907 * Math.sin(2.0 * gamma)
                - 0.002697 * Math.cos(3.0 * gamma)
                + 0.00148 * Math.sin(3.0 * gamma);

        double latRad = Math.toRadians(latDeg);
        double zenithRad = Math.toRadians(ZENITH_DEG);
        double cosH = (Math.cos(zenithRad) / (Math.cos(latRad) * Math.cos(decl)))
                - Math.tan(latRad) * Math.tan(decl);
        if (cosH > 1.0 || cosH < -1.0) {
            return Double.NaN;
        }
        double haDeg = Math.toDegrees(Math.acos(cosH));
        double signedHa = isSunrise ? haDeg : -haDeg;
        return 720.0 - 4.0 * (lonDeg + signedHa) - eqTime + tzOffsetHours * 60.0;
    }

    public static String formatTime(long epochMs, TimeZone tz) {
        SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.US);
        fmt.setTimeZone(tz != null ? tz : TimeZone.getDefault());
        return fmt.format(new Date(epochMs));
    }

    private static String dateKey(Calendar cal) {
        return String.format(Locale.US, "%04d-%02d-%02d",
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH));
    }
}
