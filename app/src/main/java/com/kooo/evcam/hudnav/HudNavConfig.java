/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Persisted configuration and pure math for the Windshield AR-HUD Waze & Telemetry overlay
 * rendered onto the Zeekr 7X HUD ({@code Display 3}, {@code 1440x480}).
 */
public final class HudNavConfig {

    private static final String PREFS = "hud_nav_prefs";
    private static final String KEY_JSON = "config_json";

    /** Crop presets for Android Auto {@code DISPLAY_TYPE_MAIN} (or full frame for cluster). */
    public static final String CROP_SPLIT_LEFT_RAIL = "split_left_rail";
    public static final String CROP_SPLIT_BOTTOM_DOCK = "split_bottom_dock";
    public static final String CROP_FULL_LEFT_RAIL = "full_left_rail";
    public static final String CROP_FULL_BOTTOM_DOCK = "full_bottom_dock";

    /** Horizontal HUD positions on Display 3 (1440x480). */
    public static final String POS_LEFT = "left";
    public static final String POS_CENTER = "center";
    public static final String POS_RIGHT = "right";

    /** Size presets. */
    public static final String SIZE_COMPACT = "compact";
    public static final String SIZE_MEDIUM = "medium";
    public static final String SIZE_LARGE = "large";

    /** Vertical alignment presets. */
    public static final String VERT_TOP = "top";
    public static final String VERT_MIDDLE = "middle";
    public static final String VERT_LOW = "low";

    /** Pure normalized source crop rectangle in [0..1]. */
    public static final class CropRectF {
        public final float left;
        public final float top;
        public final float right;
        public final float bottom;

        public CropRectF(float left, float top, float right, float bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public float width() {
            return Math.max(0.05f, right - left);
        }

        public float height() {
            return Math.max(0.05f, bottom - top);
        }
    }

    /** Pure integer pixel rectangle on the HUD display. */
    public static final class HudRect {
        public final int left;
        public final int top;
        public final int width;
        public final int height;

        public HudRect(int left, int top, int width, int height) {
            this.left = left;
            this.top = top;
            this.width = width;
            this.height = height;
        }
    }

    public final boolean enabled;
    public final String cropPreset;
    public final String position;
    public final String size;
    public final String vertical;
    /** Day opacity 30..100 (%). */
    public final int opacityPct;
    /** Night brightness multiplier 20..100 (%). */
    public final int nightBrightnessPct;
    /** Black-crush strength 0..100 tuned for Waze Always Dark (0 = off, 55 = default). */
    public final int blackCrush;
    /** Edge vignette feather 0..30 (%). */
    public final int edgeFadePct;
    /** Explicit user toggle: fade HUD nav when SideView blind-spot camera is active on Display 3. */
    public final boolean autoFadeOnBlindSpot;
    /** Only render when Waze navigation is active. */
    public final boolean onlyWhileNavigating;
    /** Independent toggle for Arrival SoC % + ETA strip. */
    public final boolean showArrivalPill;
    /** Independent toggle for Mexico Fotocivicas / Red-Light & Police alert pill. */
    public final boolean showCameraAlerts;

    public HudNavConfig(
            boolean enabled,
            String cropPreset,
            String position,
            String size,
            String vertical,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts
    ) {
        this.enabled = enabled;
        this.cropPreset = sanitizeCrop(cropPreset);
        this.position = sanitizePos(position);
        this.size = sanitizeSize(size);
        this.vertical = sanitizeVert(vertical);
        this.opacityPct = clampInt(opacityPct, 30, 100);
        this.nightBrightnessPct = clampInt(nightBrightnessPct, 20, 100);
        this.blackCrush = clampInt(blackCrush, 0, 100);
        this.edgeFadePct = clampInt(edgeFadePct, 0, 30);
        this.autoFadeOnBlindSpot = autoFadeOnBlindSpot;
        this.onlyWhileNavigating = onlyWhileNavigating;
        this.showArrivalPill = showArrivalPill;
        this.showCameraAlerts = showCameraAlerts;
    }

    public static HudNavConfig defaults() {
        return new HudNavConfig(
                false,
                CROP_SPLIT_LEFT_RAIL,
                POS_CENTER,
                SIZE_MEDIUM,
                VERT_MIDDLE,
                85,
                60,
                55,
                14,
                true,
                false,
                true,
                true
        );
    }

    public static HudNavConfig load(Context ctx) {
        SharedPreferences prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = prefs.getString(KEY_JSON, "");
        return fromJson(raw);
    }

    public static void save(Context ctx, HudNavConfig cfg) {
        if (cfg == null) return;
        SharedPreferences prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit().putString(KEY_JSON, cfg.toJson()).apply();
    }

    public static HudNavConfig fromJson(String json) {
        HudNavConfig d = defaults();
        if (json == null || json.trim().isEmpty()) {
            return d;
        }
        try {
            JsonElement el = JsonParser.parseString(json);
            if (!el.isJsonObject()) return d;
            JsonObject o = el.getAsJsonObject();
            return new HudNavConfig(
                    optBool(o, "enabled", d.enabled),
                    optStr(o, "cropPreset", d.cropPreset),
                    optStr(o, "position", d.position),
                    optStr(o, "size", d.size),
                    optStr(o, "vertical", d.vertical),
                    optInt(o, "opacityPct", d.opacityPct),
                    optInt(o, "nightBrightnessPct", d.nightBrightnessPct),
                    optInt(o, "blackCrush", d.blackCrush),
                    optInt(o, "edgeFadePct", d.edgeFadePct),
                    optBool(o, "autoFadeOnBlindSpot", d.autoFadeOnBlindSpot),
                    optBool(o, "onlyWhileNavigating", d.onlyWhileNavigating),
                    optBool(o, "showArrivalPill", d.showArrivalPill),
                    optBool(o, "showCameraAlerts", d.showCameraAlerts)
            );
        } catch (Throwable ignored) {
            return d;
        }
    }

    public String toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("enabled", enabled);
        o.addProperty("cropPreset", cropPreset);
        o.addProperty("position", position);
        o.addProperty("size", size);
        o.addProperty("vertical", vertical);
        o.addProperty("opacityPct", opacityPct);
        o.addProperty("nightBrightnessPct", nightBrightnessPct);
        o.addProperty("blackCrush", blackCrush);
        o.addProperty("edgeFadePct", edgeFadePct);
        o.addProperty("autoFadeOnBlindSpot", autoFadeOnBlindSpot);
        o.addProperty("onlyWhileNavigating", onlyWhileNavigating);
        o.addProperty("showArrivalPill", showArrivalPill);
        o.addProperty("showCameraAlerts", showCameraAlerts);
        return o.toString();
    }

    /**
     * Normalized crop rect for the incoming H.264 stream.
     * When {@code fromCluster} is true (clean cluster map video), uses the full frame uncropped.
     * Otherwise trims the Android Auto dock/rail, Waze top turn banner, bottom ETA bar,
     * and (in Split-Screen mode) the right-hand Coolwalk media card.
     */
    public CropRectF computeSourceCropRect(boolean fromCluster) {
        if (fromCluster) {
            return new CropRectF(0f, 0f, 1f, 1f);
        }
        switch (cropPreset) {
            case CROP_SPLIT_BOTTOM_DOCK:
                return new CropRectF(0.02f, 0.14f, 0.65f, 0.82f);
            case CROP_FULL_LEFT_RAIL:
                return new CropRectF(0.08f, 0.14f, 0.96f, 0.86f);
            case CROP_FULL_BOTTOM_DOCK:
                return new CropRectF(0.02f, 0.14f, 0.98f, 0.82f);
            case CROP_SPLIT_LEFT_RAIL:
            default:
                // Default: Coolwalk split screen with left vertical rail & Waze on bigger left pane.
                return new CropRectF(0.08f, 0.14f, 0.66f, 0.86f);
        }
    }

    /** Computes pixel placement of the mini-map panel on the HUD surface (e.g. 1440x480). */
    public HudRect computeHudRect(int hudWidth, int hudHeight) {
        int safeW = Math.max(320, hudWidth);
        int safeH = Math.max(160, hudHeight);

        float heightFraction;
        float aspect;
        switch (size) {
            case SIZE_COMPACT:
                heightFraction = 0.50f;
                aspect = 1.32f;
                break;
            case SIZE_LARGE:
                heightFraction = 0.78f;
                aspect = 1.48f;
                break;
            case SIZE_MEDIUM:
            default:
                heightFraction = 0.66f;
                aspect = 1.44f;
                break;
        }
        int panelH = Math.round(safeH * heightFraction);
        // Reserve ~56px at bottom for crisp vector telemetry strip when pills are enabled.
        int stripReserve = (showArrivalPill || showCameraAlerts) ? 58 : 12;
        if (panelH + stripReserve > safeH - 16) {
            panelH = Math.max(120, safeH - stripReserve - 16);
        }
        int panelW = Math.min(safeW - 48, Math.round(panelH * aspect));

        // On Zeekr 7X Display 3 (1440x480), speed sits in 0..10%, native 3D ADAS cars sit in
        // ~33..67%, and native turn text sits in ~74..98%. Starting POS_LEFT at 11% (~158px)
        // clears the speed digits and lets COMPACT sit in the open glass beside the ADAS cars.
        int leftMarginX = Math.round(safeW * 0.11f);
        int rightMarginX = Math.round(safeW * 0.04f);
        int left;
        switch (position) {
            case POS_LEFT:
                left = Math.min(leftMarginX, Math.max(0, safeW - panelW));
                break;
            case POS_RIGHT:
                left = Math.max(rightMarginX, safeW - rightMarginX - panelW);
                break;
            case POS_CENTER:
            default:
                left = Math.max(0, (safeW - panelW) / 2);
                break;
        }

        int totalH = panelH + stripReserve;
        int top;
        switch (vertical) {
            case VERT_TOP:
                top = 12;
                break;
            case VERT_LOW:
                top = Math.max(8, safeH - totalH - 12);
                break;
            case VERT_MIDDLE:
            default:
                top = Math.max(8, (safeH - totalH) / 2);
                break;
        }
        return new HudRect(left, top, panelW, panelH);
    }

    /** Effective window alpha [0..1] applying Day opacity and Night brightness multiplier. */
    public float effectiveAlpha(boolean night) {
        float base = opacityPct / 100f;
        if (night) {
            base *= (nightBrightnessPct / 100f);
        }
        return Math.max(0.15f, Math.min(1f, base));
    }

    /**
     * Builds a 4x5 Android {@code ColorMatrix} array that crushes Waze Always-Dark map backgrounds
     * (dark slate ~RGB 28,38,52) to pure transparent glass ({@code ARGB 0,0,0,0}) via hardware GPU
     * luma-keying in row 4 while boosting contrast and color vividness on the cyan/purple route
     * line, streets, traffic, and street names.
     *
     * <p>Strength 0 returns the identity matrix (no alpha keying). Strength 55 (default) sets a
     * black/alpha floor of ~55/255 so Waze dark land &amp; parks become 100% transparent glass with
     * zero black square on the windshield.</p>
     */
    public static float[] buildBlackCrushMatrix(int strength) {
        int s = clampInt(strength, 0, 100);
        if (s == 0) {
            return new float[]{
                    1f, 0f, 0f, 0f, 0f,
                    0f, 1f, 0f, 0f, 0f,
                    0f, 0f, 1f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
            };
        }
        float norm = s / 100f;
        // Black/alpha floor in [0..255]: at s=55 -> floor = 55 (keys Waze dark land ~RGB 28,38,52
        // and parks ~36,48,58 cleanly to RGBA(0,0,0,0) while keeping streets & cyan route solid).
        float floor = 100f * norm;
        float gain = 1f + 0.85f * norm;
        float translate = -floor * gain;

        // Mild saturation boost so Waze's cyan/purple route line & orange/red traffic pop on glass.
        float sat = 1f + 0.30f * norm;
        float invSat = 1f - sat;
        float rLum = 0.213f * invSat;
        float gLum = 0.715f * invSat;
        float bLum = 0.072f * invSat;

        // Row 4: equal-weight RGB luma-key alpha so saturated cyan/purple/red route lines stay
        // 100% solid while dark Waze land becomes alpha=0 (transparent glass, no black rectangle).
        float alphaSlope = 5.5f;
        float alphaTranslate = -floor * alphaSlope;

        return new float[]{
                gain * (rLum + sat), gain * gLum,         gain * bLum,         0f, translate,
                gain * rLum,         gain * (gLum + sat), gain * bLum,         0f, translate,
                gain * rLum,         gain * gLum,         gain * (bLum + sat), 0f, translate,
                0.33f * alphaSlope,  0.34f * alphaSlope,  0.33f * alphaSlope,  0f, alphaTranslate
        };
    }

    private static String sanitizeCrop(String v) {
        if (CROP_SPLIT_BOTTOM_DOCK.equals(v) || CROP_FULL_LEFT_RAIL.equals(v) || CROP_FULL_BOTTOM_DOCK.equals(v)) {
            return v;
        }
        return CROP_SPLIT_LEFT_RAIL;
    }

    private static String sanitizePos(String v) {
        if (POS_LEFT.equals(v) || POS_RIGHT.equals(v)) return v;
        return POS_CENTER;
    }

    private static String sanitizeSize(String v) {
        if (SIZE_COMPACT.equals(v) || SIZE_LARGE.equals(v)) return v;
        return SIZE_MEDIUM;
    }

    private static String sanitizeVert(String v) {
        if (VERT_TOP.equals(v) || VERT_LOW.equals(v)) return v;
        return VERT_MIDDLE;
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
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
