/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.Locale;

/**
 * Immutable live navigation, arrival SoC, and Mexico Fotocívicas / Police alert snapshot
 * streamed from OpenZeekr over the 5 GHz AA Wi-Fi link.
 */
public final class HudNavTelemetry {

    public static final String SRC_CLUSTER = "cluster";
    public static final String SRC_MAIN = "main";

    public static final String ALERT_NONE = "";
    public static final String ALERT_POLICE = "POLICE";
    public static final String ALERT_CAMERA = "CAMERA";
    public static final String ALERT_REDLIGHT = "CAMERA_REDLIGHT";
    public static final String ALERT_AVERAGE = "CAMERA_AVERAGE";

    public final boolean navActive;
    /** Projected arrival battery %, or {@link Integer#MIN_VALUE} if unknown. */
    public final int arrSoc;
    public final boolean lowArr;
    public final String eta;
    /** Remaining distance in meters, or -1 if unknown. */
    public final int remM;
    public final String nextRoad;
    public final int nextTurnM;
    /** Live vehicle speed in km/h, or -1 if unknown. */
    public final int speedKmh;
    public final String alertKind;
    public final int alertSpeed;
    public final int alertDistM;
    public final boolean overspeed;
    /** Video source ("cluster" or "main"). */
    public final String src;

    public HudNavTelemetry(
            boolean navActive,
            int arrSoc,
            boolean lowArr,
            String eta,
            int remM,
            String nextRoad,
            int nextTurnM,
            int speedKmh,
            String alertKind,
            int alertSpeed,
            int alertDistM,
            boolean overspeed,
            String src
    ) {
        this.navActive = navActive;
        this.arrSoc = arrSoc;
        this.lowArr = lowArr;
        this.eta = eta == null ? "" : eta.trim();
        this.remM = remM;
        this.nextRoad = nextRoad == null ? "" : nextRoad.trim();
        this.nextTurnM = nextTurnM;
        this.speedKmh = speedKmh;
        this.alertKind = alertKind == null ? "" : alertKind.trim();
        this.alertSpeed = alertSpeed;
        this.alertDistM = alertDistM;
        this.overspeed = overspeed;
        this.src = SRC_CLUSTER.equals(src) ? SRC_CLUSTER : SRC_MAIN;
    }

    public static HudNavTelemetry empty() {
        return new HudNavTelemetry(
                false, Integer.MIN_VALUE, false, "", -1, "", -1, -1,
                ALERT_NONE, 0, -1, false, SRC_MAIN
        );
    }

    public boolean hasArrivalSoc() {
        return arrSoc >= -99 && arrSoc <= 100;
    }

    public boolean hasAlert() {
        return !alertKind.isEmpty() && alertDistM >= 0;
    }

    public boolean isFromCluster() {
        return SRC_CLUSTER.equals(src);
    }

    /** Formats a compact remaining distance string (e.g. "12.4 km" or "450 m"). */
    public static String formatDist(int meters) {
        if (meters < 0) return "";
        if (meters >= 1000) {
            return String.format(Locale.US, "%.1f km", meters / 1000.0);
        }
        int rounded = (meters >= 100) ? ((meters + 25) / 50) * 50 : meters;
        return rounded + " m";
    }

    public static HudNavTelemetry fromJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            return empty();
        }
        try {
            JsonElement el = JsonParser.parseString(json);
            if (!el.isJsonObject()) return empty();
            JsonObject o = el.getAsJsonObject();
            return new HudNavTelemetry(
                    optBool(o, "navActive", false),
                    optInt(o, "arrSoc", Integer.MIN_VALUE),
                    optBool(o, "lowArr", false),
                    optStr(o, "eta", ""),
                    optInt(o, "remM", -1),
                    optStr(o, "nextRoad", ""),
                    optInt(o, "nextTurnM", -1),
                    optInt(o, "speedKmh", -1),
                    optStr(o, "alertKind", ""),
                    optInt(o, "alertSpeed", 0),
                    optInt(o, "alertDistM", -1),
                    optBool(o, "overspeed", false),
                    optStr(o, "src", SRC_MAIN)
            );
        } catch (Throwable ignored) {
            return empty();
        }
    }

    private static boolean optBool(JsonObject o, String k, boolean def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsBoolean() : def;
    }

    private static int optInt(JsonObject o, String k, int def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsInt() : def;
    }

    private static String optStr(JsonObject o, String k, String def) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : def;
    }
}
