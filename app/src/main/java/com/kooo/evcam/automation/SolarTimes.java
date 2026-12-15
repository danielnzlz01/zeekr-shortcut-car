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

    public static final int MIN_ELEV_DEG = 0;
    public static final int MAX_ELEV_DEG = 35;
    public static final int DEFAULT_AM_CLOSE_ELEV_DEG = 12;
    public static final int DEFAULT_PM_OPEN_ELEV_DEG = 22;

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
        DayWindow today = computeDay(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH),
                latDeg, lonDeg, zone, sunriseOffsetMin, sunsetOffsetMin);
        Calendar tomorrowCal = (Calendar) cal.clone();
        tomorrowCal.add(Calendar.DAY_OF_MONTH, 1);
        DayWindow tomorrow = computeDay(
                tomorrowCal.get(Calendar.YEAR), tomorrowCal.get(Calendar.MONTH), tomorrowCal.get(Calendar.DAY_OF_MONTH),
                latDeg, lonDeg, zone, sunriseOffsetMin, sunsetOffsetMin);
        return buildEvaluation(nowMs, cal, tomorrowCal, today, tomorrow);
    }

    /**
     * Evaluates the shade open/close window directly from solar elevation angles above the horizon
     * ({@code amCloseElevDeg} in morning, {@code pmOpenElevDeg} in afternoon, {@code 0..35}°).
     */
    public static Evaluation evaluateByElevation(long nowMs, double latDeg, double lonDeg, TimeZone tz,
                                                 int amCloseElevDeg, int pmOpenElevDeg) {
        TimeZone zone = tz != null ? tz : TimeZone.getDefault();
        Calendar cal = Calendar.getInstance(zone, Locale.US);
        cal.setTimeInMillis(nowMs);
        DayWindow today = computeDayByElevation(
                cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH),
                latDeg, lonDeg, zone, amCloseElevDeg, pmOpenElevDeg);
        Calendar tomorrowCal = (Calendar) cal.clone();
        tomorrowCal.add(Calendar.DAY_OF_MONTH, 1);
        DayWindow tomorrow = computeDayByElevation(
                tomorrowCal.get(Calendar.YEAR), tomorrowCal.get(Calendar.MONTH), tomorrowCal.get(Calendar.DAY_OF_MONTH),
                latDeg, lonDeg, zone, amCloseElevDeg, pmOpenElevDeg);
        return buildEvaluation(nowMs, cal, tomorrowCal, today, tomorrow);
    }

    private static Evaluation buildEvaluation(long nowMs, Calendar cal, Calendar tomorrowCal,
                                              DayWindow today, DayWindow tomorrow) {
        Calendar yesterdayCal = (Calendar) cal.clone();
        yesterdayCal.add(Calendar.DAY_OF_MONTH, -1);

        String todayStr = dateKey(cal);
        String yesterdayStr = dateKey(yesterdayCal);

        if (nowMs < today.sunriseMs) {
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
     * Computes exact local morning-close and afternoon-open timestamps for the given solar
     * elevation cutoffs ({@code 0..35}° above horizon) at any GPS coordinate on Earth.
     */
    public static DayWindow computeDayByElevation(int year, int monthZeroBased, int dayOfMonth,
                                                  double latDeg, double lonDeg, TimeZone tz,
                                                  int amCloseElevDeg, int pmOpenElevDeg) {
        int amElev = Math.max(MIN_ELEV_DEG, Math.min(MAX_ELEV_DEG, amCloseElevDeg));
        int pmElev = Math.max(MIN_ELEV_DEG, Math.min(MAX_ELEV_DEG, pmOpenElevDeg));

        Calendar midnight = Calendar.getInstance(tz, Locale.US);
        midnight.clear();
        midnight.set(year, monthZeroBased, dayOfMonth, 0, 0, 0);
        midnight.set(Calendar.MILLISECOND, 0);
        long midnightMs = midnight.getTimeInMillis();

        int dayOfYear = midnight.get(Calendar.DAY_OF_YEAR);
        double tzOffsetHours = tz.getOffset(midnightMs + 12L * 3600_000L) / 3_600_000.0;

        if (!isValidCoordinate(latDeg, lonDeg)) {
            // ~4 min per degree approximation until first GPS fix arrives
            long riseMs = midnightMs + Math.round((FALLBACK_SUNRISE_MIN + amElev * 4.0) * 60_000.0);
            long setMs = midnightMs + Math.round((FALLBACK_SUNSET_MIN - pmElev * 4.0) * 60_000.0);
            return new DayWindow(riseMs, Math.max(riseMs, setMs), true);
        }

        double riseMin = noaaSolarMinutesForElevation(dayOfYear, latDeg, lonDeg, tzOffsetHours, true, amElev);
        double setMin = noaaSolarMinutesForElevation(dayOfYear, latDeg, lonDeg, tzOffsetHours, false, pmElev);
        if (Double.isNaN(riseMin) || Double.isNaN(setMin)) {
            long riseMs = midnightMs + Math.round((FALLBACK_SUNRISE_MIN + amElev * 4.0) * 60_000.0);
            long setMs = midnightMs + Math.round((FALLBACK_SUNSET_MIN - pmElev * 4.0) * 60_000.0);
            return new DayWindow(riseMs, Math.max(riseMs, setMs), true);
        }
        long riseMs = midnightMs + Math.round(riseMin * 60_000.0);
        long setMs = midnightMs + Math.round(setMin * 60_000.0);
        if (setMs < riseMs) {
            // Sun never climbed high enough to cross both thresholds -> zero daytime closed window (stays open)
            long mid = (riseMs + setMs) / 2L;
            return new DayWindow(mid, mid, false);
        }
        return new DayWindow(riseMs, setMs, false);
    }

    /**
     * Standard NOAA solar event approximation (minutes from local midnight).
     */
    private static double noaaSolarMinutes(int dayOfYear, double latDeg, double lonDeg,
                                           double tzOffsetHours, boolean isSunrise) {
        return noaaSolarMinutesForElevation(dayOfYear, latDeg, lonDeg, tzOffsetHours, isSunrise, 0);
    }

    private static double noaaSolarMinutesForElevation(int dayOfYear, double latDeg, double lonDeg,
                                                       double tzOffsetHours, boolean isMorning,
                                                       int elevDeg) {
        double sampleHour = isMorning ? (6.0 + elevDeg / 15.0) : (18.0 - elevDeg / 15.0);
        double gamma = 2.0 * Math.PI / 365.0 * (dayOfYear - 1 + (sampleHour - 12.0) / 24.0);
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
        double zenithDeg = elevDeg <= 0 ? ZENITH_DEG : (90.0 - elevDeg);
        double zenithRad = Math.toRadians(zenithDeg);
        double cosH = (Math.cos(zenithRad) / (Math.cos(latRad) * Math.cos(decl)))
                - Math.tan(latRad) * Math.tan(decl);
        double solarNoonMin = 720.0 - 4.0 * lonDeg - eqTime + tzOffsetHours * 60.0;
        if (cosH > 1.0) {
            // High-latitude winter: sun never reaches elevDeg all day -> zero-length closed window at noon
            return solarNoonMin;
        }
        if (cosH < -1.0) {
            // High-latitude summer midnight sun: stays above elevDeg all 24h
            return isMorning ? (solarNoonMin - 720.0) : (solarNoonMin + 720.0);
        }
        double haDeg = Math.toDegrees(Math.acos(cosH));
        double signedHa = isMorning ? haDeg : -haDeg;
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
