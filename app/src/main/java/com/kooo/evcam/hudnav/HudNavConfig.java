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
    /** Legacy discrete position (kept for backward compatibility with older JSON). */
    public final String position;
    /** Legacy discrete size (kept for backward compatibility with older JSON). */
    public final String size;
    /** Legacy discrete vertical alignment (kept for backward compatibility with older JSON). */
    public final String vertical;
    /** Granular horizontal position 0..100 (% of available Display 3 horizontal travel). */
    public final int posXPct;
    /** Granular vertical position -100..+100 (0 = centered; shifts by +/- half Display 3 height). */
    public final int posYPct;
    /** Granular projection width 20..100 (% of Display 3 width). */
    public final int widthPct;
    /** Granular projection height 30..100 (% of Display 3 height). */
    public final int heightPct;
    /** Uniform map zoom 60..220 (%). Higher zooms in cleanly with 1:1 aspect ratio. */
    public final int mapZoomPct;
    /** Vertical Waze map crop focus 0..100 (68 = centers Waze blue car arrow in lower third). */
    public final int cropFocusYPct;
    /** Day opacity 30..100 (%). */
    public final int opacityPct;
    /** Night brightness multiplier 20..100 (%). */
    public final int nightBrightnessPct;
    /** Black-crush / luma-key strength 0..100 tuned for Waze Always Dark (0 = off, 55 = default). */
    public final int blackCrush;
    /** Edge vignette feather 0..30 (%). */
    public final int edgeFadePct;
    /** Legacy flag kept for JSON backward compatibility (SideView now renders strictly in front of HUD). */
    public final boolean autoFadeOnBlindSpot;
    /** Legacy flag kept for JSON backward compatibility (unused; map is always shown when enabled). */
    public final boolean onlyWhileNavigating;
    /** Legacy flag kept for JSON backward compatibility (unused; telemetry pills removed). */
    public final boolean showArrivalPill;
    /** Legacy flag kept for JSON backward compatibility (unused; telemetry pills removed). */
    public final boolean showCameraAlerts;
    /** Legacy flag kept for JSON backward compatibility (unused; telemetry pills removed). */
    public final boolean previewPills;
    /** Active vertical letterbox height_margin for 1280x720 widescreen cluster streams (default 296 -> 1280x424 = 3.02:1). */
    public final int widescreenMarginH;

    public static final int DEFAULT_WIDESCREEN_MARGIN_H = 296;
    public static final int DEFAULT_EDGE_FADE_PCT = 8;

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
        this(
                enabled,
                cropPreset,
                position,
                size,
                vertical,
                legacyPosToX(position),
                legacyVertToY(vertical),
                legacySizeToWidth(size),
                legacySizeToHeight(size),
                100,
                68,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                edgeFadePct,
                autoFadeOnBlindSpot,
                onlyWhileNavigating,
                showArrivalPill,
                showCameraAlerts,
                false,
                DEFAULT_WIDESCREEN_MARGIN_H
        );
    }

    public HudNavConfig(
            boolean enabled,
            String cropPreset,
            String position,
            String size,
            String vertical,
            int posXPct,
            int posYPct,
            int widthPct,
            int heightPct,
            int cropFocusYPct,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts,
            boolean previewPills
    ) {
        this(
                enabled,
                cropPreset,
                position,
                size,
                vertical,
                posXPct,
                posYPct,
                widthPct,
                heightPct,
                100,
                cropFocusYPct,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                edgeFadePct,
                autoFadeOnBlindSpot,
                onlyWhileNavigating,
                showArrivalPill,
                showCameraAlerts,
                previewPills,
                DEFAULT_WIDESCREEN_MARGIN_H
        );
    }

    public HudNavConfig(
            boolean enabled,
            String cropPreset,
            String position,
            String size,
            String vertical,
            int posXPct,
            int posYPct,
            int widthPct,
            int heightPct,
            int mapZoomPct,
            int cropFocusYPct,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts,
            boolean previewPills
    ) {
        this(
                enabled,
                cropPreset,
                position,
                size,
                vertical,
                posXPct,
                posYPct,
                widthPct,
                heightPct,
                mapZoomPct,
                cropFocusYPct,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                edgeFadePct,
                autoFadeOnBlindSpot,
                onlyWhileNavigating,
                showArrivalPill,
                showCameraAlerts,
                previewPills,
                DEFAULT_WIDESCREEN_MARGIN_H
        );
    }

    public HudNavConfig(
            boolean enabled,
            String cropPreset,
            String position,
            String size,
            String vertical,
            int posXPct,
            int posYPct,
            int widthPct,
            int heightPct,
            int mapZoomPct,
            int cropFocusYPct,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts,
            boolean previewPills,
            int widescreenMarginH
    ) {
        this.enabled = enabled;
        this.cropPreset = sanitizeCrop(cropPreset);
        this.position = sanitizePos(position);
        this.size = sanitizeSize(size);
        this.vertical = sanitizeVert(vertical);
        this.posXPct = clampInt(posXPct, 0, 100);
        this.posYPct = clampInt(posYPct, -100, 100);
        this.widthPct = clampInt(widthPct, 20, 100);
        this.heightPct = clampInt(heightPct, 30, 100);
        this.mapZoomPct = clampInt(mapZoomPct, 60, 220);
        this.cropFocusYPct = clampInt(cropFocusYPct, 0, 100);
        this.opacityPct = clampInt(opacityPct, 30, 100);
        this.nightBrightnessPct = clampInt(nightBrightnessPct, 20, 100);
        this.blackCrush = clampInt(blackCrush, 0, 100);
        this.edgeFadePct = clampInt(edgeFadePct, 0, 30);
        this.autoFadeOnBlindSpot = autoFadeOnBlindSpot;
        this.onlyWhileNavigating = onlyWhileNavigating;
        this.showArrivalPill = showArrivalPill;
        this.showCameraAlerts = showCameraAlerts;
        this.previewPills = previewPills;
        this.widescreenMarginH = clampInt(widescreenMarginH, 0, 360);
    }

    public static HudNavConfig defaults() {
        return new HudNavConfig(
                false,
                CROP_SPLIT_LEFT_RAIL,
                POS_CENTER,
                SIZE_MEDIUM,
                VERT_MIDDLE,
                50,
                0,
                54,
                76,
                100,
                68,
                85,
                60,
                55,
                DEFAULT_EDGE_FADE_PCT,
                false,
                false,
                false,
                false,
                false,
                DEFAULT_WIDESCREEN_MARGIN_H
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
            String pos = optStr(o, "position", d.position);
            String sz = optStr(o, "size", d.size);
            String vert = optStr(o, "vertical", d.vertical);
            return new HudNavConfig(
                    optBool(o, "enabled", d.enabled),
                    optStr(o, "cropPreset", d.cropPreset),
                    pos,
                    sz,
                    vert,
                    optInt(o, "posXPct", legacyPosToX(pos)),
                    optInt(o, "posYPct", legacyVertToY(vert)),
                    optInt(o, "widthPct", legacySizeToWidth(sz)),
                    optInt(o, "heightPct", legacySizeToHeight(sz)),
                    optInt(o, "mapZoomPct", d.mapZoomPct),
                    optInt(o, "cropFocusYPct", d.cropFocusYPct),
                    optInt(o, "opacityPct", d.opacityPct),
                    optInt(o, "nightBrightnessPct", d.nightBrightnessPct),
                    optInt(o, "blackCrush", d.blackCrush),
                    optInt(o, "edgeFadePct", d.edgeFadePct),
                    optBool(o, "autoFadeOnBlindSpot", d.autoFadeOnBlindSpot),
                    optBool(o, "onlyWhileNavigating", d.onlyWhileNavigating),
                    optBool(o, "showArrivalPill", d.showArrivalPill),
                    optBool(o, "showCameraAlerts", d.showCameraAlerts),
                    optBool(o, "previewPills", d.previewPills),
                    optInt(o, "widescreenMarginH", d.widescreenMarginH)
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
        o.addProperty("posXPct", posXPct);
        o.addProperty("posYPct", posYPct);
        o.addProperty("widthPct", widthPct);
        o.addProperty("heightPct", heightPct);
        o.addProperty("mapZoomPct", mapZoomPct);
        o.addProperty("cropFocusYPct", cropFocusYPct);
        o.addProperty("opacityPct", opacityPct);
        o.addProperty("nightBrightnessPct", nightBrightnessPct);
        o.addProperty("blackCrush", blackCrush);
        o.addProperty("edgeFadePct", edgeFadePct);
        o.addProperty("autoFadeOnBlindSpot", autoFadeOnBlindSpot);
        o.addProperty("onlyWhileNavigating", onlyWhileNavigating);
        o.addProperty("showArrivalPill", showArrivalPill);
        o.addProperty("showCameraAlerts", showCameraAlerts);
        o.addProperty("previewPills", previewPills);
        o.addProperty("widescreenMarginH", widescreenMarginH);
        return o.toString();
    }

    /**
     * Normalized crop rect for the incoming H.264 stream.
     * When {@code fromCluster} is true (clean cluster map video), uses the full frame uncropped.
     * Otherwise trims the Android Auto dock/rail and right-hand Coolwalk card according to
     * {@link #cropPreset}, and positions the vertical slice via {@link #cropFocusYPct} (default
     * 68 -> top ~0.22, bottom ~0.90 so Waze's blue car arrow sits cleanly in the lower third).
     */
    public CropRectF computeSourceCropRect(boolean fromCluster) {
        if (fromCluster) {
            return new CropRectF(0f, 0f, 1f, 1f);
        }
        float left;
        float right;
        boolean bottomDock;
        switch (cropPreset) {
            case CROP_SPLIT_BOTTOM_DOCK:
                left = 0.02f;
                right = 0.65f;
                bottomDock = true;
                break;
            case CROP_FULL_LEFT_RAIL:
                left = 0.08f;
                right = 0.96f;
                bottomDock = false;
                break;
            case CROP_FULL_BOTTOM_DOCK:
                left = 0.02f;
                right = 0.98f;
                bottomDock = true;
                break;
            case CROP_SPLIT_LEFT_RAIL:
            default:
                left = 0.08f;
                right = 0.66f;
                bottomDock = false;
                break;
        }
        float span = bottomDock ? 0.66f : 0.68f;
        float minTop = 0.06f;
        float maxTop = bottomDock ? 0.24f : 0.30f;
        float top = minTop + (cropFocusYPct / 100f) * (maxTop - minTop);
        float bottom = Math.min(0.98f, top + span);
        return new CropRectF(left, top, right, bottom);
    }

    /** Exact rendered bounds inside the HUD panel plus 1:1 source crop rectangle. */
    public static final class ViewportProjection {
        public final int drawLeft;
        public final int drawTop;
        public final int drawWidth;
        public final int drawHeight;
        public final CropRectF sourceCrop;

        public ViewportProjection(int drawLeft, int drawTop, int drawWidth, int drawHeight, CropRectF sourceCrop) {
            this.drawLeft = drawLeft;
            this.drawTop = drawTop;
            this.drawWidth = drawWidth;
            this.drawHeight = drawHeight;
            this.sourceCrop = sourceCrop;
        }
    }

    /**
     * Viewport projection supporting edge-to-edge fill ({@code 100%}), zoom-out ({@code 60..99%}),
     * and zoom-in ({@code 101..220%}).
     *
     * <p>For {@code fromCluster}: Waze/Maps cluster projection draws full-frame ({@code 0..100%}
     * height — top turn banner at {@code y~0.03..0.16}, car arrow at {@code y~0.70..0.82}, bottom
     * ETA/km/min banner at {@code y~0.85..0.97}) even when Android Auto SDR carries
     * {@code height_margin=296}. Furthermore, Zeekr 7X Display 3 ({@code 1440x480}) optically
     * compresses horizontally to ~{@code 2.3:1} on the windshield. Mapping full {@code 0..1 x 0..1}
     * across {@code panelWidth x panelHeight} at {@code 100%} zoom therefore fills Display 3
     * edge-to-edge while keeping BOTH banners and the navigation arrow 100% visible with natural
     * proportions on glass.</p>
     */
    public ViewportProjection computeViewportProjection(
            boolean fromCluster,
            int srcWidth,
            int srcHeight,
            int panelWidth,
            int panelHeight
    ) {
        int safePanelW = Math.max(1, panelWidth);
        int safePanelH = Math.max(1, panelHeight);
        float zoom = Math.max(0.60f, Math.min(2.20f, mapZoomPct / 100f));

        if (fromCluster) {
            if (zoom < 1.0f) {
                int drawW = Math.max(1, Math.round(safePanelW * zoom));
                int drawH = Math.max(1, Math.round(safePanelH * zoom));
                int drawLeft = Math.max(0, (safePanelW - drawW) / 2);
                int drawTop = Math.max(0, (safePanelH - drawH) / 2);
                return new ViewportProjection(drawLeft, drawTop, drawW, drawH, new CropRectF(0f, 0f, 1f, 1f));
            }
            float visW = Math.min(1f, Math.max(0.10f, 1f / zoom));
            float visH = Math.min(1f, Math.max(0.10f, 1f / zoom));
            float left = (1f - visW) * 0.5f;
            float top = (1f - visH) * (cropFocusYPct / 100f);
            return new ViewportProjection(0, 0, safePanelW, safePanelH,
                    new CropRectF(left, top, left + visW, top + visH));
        }

        CropRectF base = computeMainSafeBounds();
        if (srcWidth <= 0 || srcHeight <= 0) {
            return new ViewportProjection(0, 0, safePanelW, safePanelH, base);
        }

        float activeW = base.width() * srcWidth;
        float activeH = base.height() * srcHeight;
        float coverScale = Math.max(safePanelW / activeW, safePanelH / activeH);
        float scale = coverScale * zoom;

        float virtW = activeW * scale;
        float virtH = activeH * scale;
        int drawW = Math.min(safePanelW, Math.max(1, Math.round(virtW)));
        int drawH = Math.min(safePanelH, Math.max(1, Math.round(virtH)));
        int drawLeft = Math.max(0, (safePanelW - drawW) / 2);
        int drawTop = Math.max(0, (safePanelH - drawH) / 2);

        float visW = Math.min(base.width(), Math.max(0.05f, (drawW / scale) / srcWidth));
        float visH = Math.min(base.height(), Math.max(0.05f, (drawH / scale) / srcHeight));

        float slackX = Math.max(0f, base.width() - visW);
        float slackY = Math.max(0f, base.height() - visH);
        float left = base.left + slackX * 0.5f;
        float top = base.top + slackY * (cropFocusYPct / 100f);
        return new ViewportProjection(drawLeft, drawTop, drawW, drawH, new CropRectF(left, top, left + visW, top + visH));
    }

    /** Delegates to {@link #computeViewportProjection} for exact 1:1 source crop math. */
    public CropRectF computeUniformCropRect(
            boolean fromCluster,
            int srcWidth,
            int srcHeight,
            int viewWidth,
            int viewHeight
    ) {
        return computeViewportProjection(fromCluster, srcWidth, srcHeight, viewWidth, viewHeight).sourceCrop;
    }

    /** Safe uncropped map bounds inside Android Auto main screen (trims AA rail & right card). */
    private CropRectF computeMainSafeBounds() {
        switch (cropPreset) {
            case CROP_SPLIT_BOTTOM_DOCK:
                return new CropRectF(0.02f, 0.06f, 0.65f, 0.90f);
            case CROP_FULL_LEFT_RAIL:
                return new CropRectF(0.08f, 0.06f, 0.96f, 0.96f);
            case CROP_FULL_BOTTOM_DOCK:
                return new CropRectF(0.02f, 0.06f, 0.98f, 0.90f);
            case CROP_SPLIT_LEFT_RAIL:
            default:
                return new CropRectF(0.08f, 0.06f, 0.66f, 0.96f);
        }
    }

    /** Computes granular pixel placement of the mini-map panel on the HUD surface (e.g. 1440x480). */
    public HudRect computeHudRect(int hudWidth, int hudHeight) {
        int safeW = Math.max(320, hudWidth);
        int safeH = Math.max(160, hudHeight);

        int panelW = clampInt(Math.round(safeW * (widthPct / 100f)), 160, safeW);
        int panelH = clampInt(Math.round(safeH * (heightPct / 100f)), 100, safeH);

        int availX = Math.max(0, safeW - panelW);
        int left = Math.round(availX * (posXPct / 100f));
        int centerTop = (safeH - panelH) / 2;
        // -100 shifts upward by half of Display 3 height (-safeH/2), +100 shifts downward by +safeH/2.
        // Works identically even when heightPct == 100% (panelH == safeH).
        int top = centerTop + Math.round((safeH * 0.5f) * (posYPct / 100f));
        return new HudRect(left, top, panelW, panelH);
    }

    private static int legacyPosToX(String pos) {
        if (POS_LEFT.equals(pos)) return 16;
        if (POS_RIGHT.equals(pos)) return 88;
        return 50;
    }

    private static int legacyVertToY(String vert) {
        if (VERT_TOP.equals(vert)) return -35;
        if (VERT_LOW.equals(vert)) return 35;
        return 0;
    }

    private static int legacySizeToWidth(String sz) {
        if (SIZE_COMPACT.equals(sz)) return 26;
        if (SIZE_LARGE.equals(sz)) return 62;
        return 48;
    }

    private static int legacySizeToHeight(String sz) {
        if (SIZE_COMPACT.equals(sz)) return 52;
        if (SIZE_LARGE.equals(sz)) return 86;
        return 74;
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
