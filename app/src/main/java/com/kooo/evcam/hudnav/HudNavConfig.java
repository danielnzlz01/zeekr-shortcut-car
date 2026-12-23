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
    private static final String KEY_JSON_BT_HUD = "config_bt_hud_json";
    private static final String KEY_JSON_MIRROR_HUD = "config_mirror_hud_json";

    /** Independent HUD geometry/visual preset profiles auto-loaded by Radxa BT HUD vs Mirror HUD. */
    public static final String PROFILE_BT_HUD = "bt_hud";
    public static final String PROFILE_MIRROR_HUD = "mirror_hud";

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
    /** Vertical Waze map crop focus 0..100 (72 = centers Waze blue car arrow in lower third). */
    public final int cropFocusYPct;
    /** Horizontal no-route main-display pan 0..100 (50 = default centered; ~75 skips left Waze card). */
    public final int mainPanXPct;
    /** Day opacity 30..100 (%). */
    public final int opacityPct;
    /** Night brightness multiplier 20..100 (%). */
    public final int nightBrightnessPct;
    /** Black-crush / luma-key strength 0..100 tuned for Waze Always Dark (0 = off, 55 = default). */
    public final int blackCrush;
    /** Day RGB brightness boost 100..180 (%) applied via GPU ColorMatrix (default 130%). */
    public final int brightnessBoostDayPct;
    /** Night RGB brightness boost 100..180 (%) applied via GPU ColorMatrix (default 105%). */
    public final int brightnessBoostNightPct;
    /** Alias for {@link #brightnessBoostDayPct} kept for backward compatibility. */
    public final int brightnessBoostPct;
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
    /** Experimental HUD Mirror capture canvas X alignment 0..100 (% of available horizontal slack; 50 = centered). */
    public final int mirrorCanvasXPct;
    /** Experimental HUD Mirror capture canvas Y alignment 0..100 (% of available vertical slack; 50 = centered). */
    public final int mirrorCanvasYPct;
    /** Experimental HUD Mirror capture canvas width 20..100 (% of Display 0 width; 100 = full screen). */
    public final int mirrorCanvasWidthPct;
    /** Experimental HUD Mirror capture canvas height 20..100 (% of Display 0 height; 100 = full screen). */
    public final int mirrorCanvasHeightPct;
    /** Permanently remembered custom Display 0 capture canvas X alignment 0..100 (survives switching to Full screen). */
    public final int savedMirrorCanvasXPct;
    /** Permanently remembered custom Display 0 capture canvas Y alignment 0..100 (survives switching to Full screen). */
    public final int savedMirrorCanvasYPct;
    /** Permanently remembered custom Display 0 capture canvas width 20..100 (100x100 = none saved yet). */
    public final int savedMirrorCanvasWidthPct;
    /** Permanently remembered custom Display 0 capture canvas height 20..100 (100x100 = none saved yet). */
    public final int savedMirrorCanvasHeightPct;

    public static final int DEFAULT_POS_X_PCT = 50;
    public static final int DEFAULT_POS_Y_PCT = -23;
    public static final int DEFAULT_WIDTH_PCT = 100;
    public static final int DEFAULT_HEIGHT_PCT = 70;
    public static final int DEFAULT_MAP_ZOOM_PCT = 100;
    public static final int DEFAULT_CROP_FOCUS_Y_PCT = 72;
    public static final int DEFAULT_MAIN_PAN_X_PCT = 50;
    public static final int DEFAULT_OPACITY_PCT = 100;
    public static final int DEFAULT_NIGHT_BRIGHTNESS_PCT = 100;
    public static final int DEFAULT_BRIGHTNESS_BOOST_DAY_PCT = 100;
    public static final int DEFAULT_BRIGHTNESS_BOOST_NIGHT_PCT = 158;
    public static final int DEFAULT_BRIGHTNESS_BOOST_PCT = DEFAULT_BRIGHTNESS_BOOST_DAY_PCT;
    public static final int DEFAULT_WIDESCREEN_MARGIN_H = 296;
    public static final int DEFAULT_EDGE_FADE_PCT = 0;
    public static final int DEFAULT_MIRROR_CANVAS_X_PCT = 50;
    public static final int DEFAULT_MIRROR_CANVAS_Y_PCT = 50;
    public static final int DEFAULT_MIRROR_CANVAS_WIDTH_PCT = 100;
    public static final int DEFAULT_MIRROR_CANVAS_HEIGHT_PCT = 100;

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
                DEFAULT_MAP_ZOOM_PCT,
                DEFAULT_CROP_FOCUS_Y_PCT,
                DEFAULT_MAIN_PAN_X_PCT,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                DEFAULT_BRIGHTNESS_BOOST_PCT,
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
                DEFAULT_MAP_ZOOM_PCT,
                cropFocusYPct,
                DEFAULT_MAIN_PAN_X_PCT,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                DEFAULT_BRIGHTNESS_BOOST_PCT,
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
                DEFAULT_MAIN_PAN_X_PCT,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                DEFAULT_BRIGHTNESS_BOOST_PCT,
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
                DEFAULT_MAIN_PAN_X_PCT,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                DEFAULT_BRIGHTNESS_BOOST_PCT,
                edgeFadePct,
                autoFadeOnBlindSpot,
                onlyWhileNavigating,
                showArrivalPill,
                showCameraAlerts,
                previewPills,
                widescreenMarginH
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
            int mainPanXPct,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int brightnessBoostPct,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts,
            boolean previewPills,
            int widescreenMarginH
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
                mainPanXPct,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                brightnessBoostPct,
                DEFAULT_BRIGHTNESS_BOOST_NIGHT_PCT,
                edgeFadePct,
                autoFadeOnBlindSpot,
                onlyWhileNavigating,
                showArrivalPill,
                showCameraAlerts,
                previewPills,
                widescreenMarginH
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
            int mainPanXPct,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int brightnessBoostDayPct,
            int brightnessBoostNightPct,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts,
            boolean previewPills,
            int widescreenMarginH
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
                mainPanXPct,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                brightnessBoostDayPct,
                brightnessBoostNightPct,
                edgeFadePct,
                autoFadeOnBlindSpot,
                onlyWhileNavigating,
                showArrivalPill,
                showCameraAlerts,
                previewPills,
                widescreenMarginH,
                DEFAULT_MIRROR_CANVAS_X_PCT,
                DEFAULT_MIRROR_CANVAS_Y_PCT,
                DEFAULT_MIRROR_CANVAS_WIDTH_PCT,
                DEFAULT_MIRROR_CANVAS_HEIGHT_PCT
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
            int mainPanXPct,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int brightnessBoostDayPct,
            int brightnessBoostNightPct,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts,
            boolean previewPills,
            int widescreenMarginH,
            int mirrorCanvasXPct,
            int mirrorCanvasYPct,
            int mirrorCanvasWidthPct,
            int mirrorCanvasHeightPct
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
                mainPanXPct,
                opacityPct,
                nightBrightnessPct,
                blackCrush,
                brightnessBoostDayPct,
                brightnessBoostNightPct,
                edgeFadePct,
                autoFadeOnBlindSpot,
                onlyWhileNavigating,
                showArrivalPill,
                showCameraAlerts,
                previewPills,
                widescreenMarginH,
                mirrorCanvasXPct,
                mirrorCanvasYPct,
                mirrorCanvasWidthPct,
                mirrorCanvasHeightPct,
                DEFAULT_MIRROR_CANVAS_X_PCT,
                DEFAULT_MIRROR_CANVAS_Y_PCT,
                DEFAULT_MIRROR_CANVAS_WIDTH_PCT,
                DEFAULT_MIRROR_CANVAS_HEIGHT_PCT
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
            int mainPanXPct,
            int opacityPct,
            int nightBrightnessPct,
            int blackCrush,
            int brightnessBoostDayPct,
            int brightnessBoostNightPct,
            int edgeFadePct,
            boolean autoFadeOnBlindSpot,
            boolean onlyWhileNavigating,
            boolean showArrivalPill,
            boolean showCameraAlerts,
            boolean previewPills,
            int widescreenMarginH,
            int mirrorCanvasXPct,
            int mirrorCanvasYPct,
            int mirrorCanvasWidthPct,
            int mirrorCanvasHeightPct,
            int savedMirrorCanvasXPct,
            int savedMirrorCanvasYPct,
            int savedMirrorCanvasWidthPct,
            int savedMirrorCanvasHeightPct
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
        this.mainPanXPct = clampInt(mainPanXPct, 0, 100);
        this.opacityPct = clampInt(opacityPct, 30, 100);
        this.nightBrightnessPct = clampInt(nightBrightnessPct, 20, 100);
        this.blackCrush = clampInt(blackCrush, 0, 100);
        this.brightnessBoostDayPct = clampInt(brightnessBoostDayPct, 100, 180);
        this.brightnessBoostNightPct = clampInt(brightnessBoostNightPct, 100, 180);
        this.brightnessBoostPct = this.brightnessBoostDayPct;
        this.edgeFadePct = clampInt(edgeFadePct, 0, 30);
        this.autoFadeOnBlindSpot = autoFadeOnBlindSpot;
        this.onlyWhileNavigating = onlyWhileNavigating;
        this.showArrivalPill = showArrivalPill;
        this.showCameraAlerts = showCameraAlerts;
        this.previewPills = previewPills;
        this.widescreenMarginH = clampInt(widescreenMarginH, 0, 360);
        this.mirrorCanvasXPct = clampInt(mirrorCanvasXPct, 0, 100);
        this.mirrorCanvasYPct = clampInt(mirrorCanvasYPct, 0, 100);
        this.mirrorCanvasWidthPct = clampInt(mirrorCanvasWidthPct, 20, 100);
        this.mirrorCanvasHeightPct = clampInt(mirrorCanvasHeightPct, 20, 100);
        this.savedMirrorCanvasXPct = clampInt(savedMirrorCanvasXPct, 0, 100);
        this.savedMirrorCanvasYPct = clampInt(savedMirrorCanvasYPct, 0, 100);
        this.savedMirrorCanvasWidthPct = clampInt(savedMirrorCanvasWidthPct, 20, 100);
        this.savedMirrorCanvasHeightPct = clampInt(savedMirrorCanvasHeightPct, 20, 100);
    }

    /** True when the driver has previously saved a non-fullscreen Display 0 Mirror capture crop. */
    public boolean hasSavedMirrorCanvas() {
        return savedMirrorCanvasWidthPct < 100 || savedMirrorCanvasHeightPct < 100;
    }

    /** Returns a copy with updated active Display 0 Mirror capture canvas bounds, preserving all other settings and the saved custom crop. */
    public HudNavConfig withMirrorCanvas(int xPct, int yPct, int widthPct, int heightPct) {
        return new HudNavConfig(
                enabled, cropPreset, position, size, vertical,
                posXPct, posYPct, this.widthPct, this.heightPct,
                mapZoomPct, cropFocusYPct, mainPanXPct,
                opacityPct, nightBrightnessPct, blackCrush,
                brightnessBoostDayPct, brightnessBoostNightPct, edgeFadePct,
                autoFadeOnBlindSpot, onlyWhileNavigating,
                showArrivalPill, showCameraAlerts, previewPills, widescreenMarginH,
                xPct, yPct, widthPct, heightPct,
                savedMirrorCanvasXPct, savedMirrorCanvasYPct, savedMirrorCanvasWidthPct, savedMirrorCanvasHeightPct
        );
    }

    /**
     * Returns a copy with updated active Display 0 Mirror capture canvas bounds while preserving
     * {@link #heightPct}. When the new bounds are a custom crop (not 100x100 full screen), also
     * stores them in {@code savedMirrorCanvas*} so switching to Full screen never loses them.
     */
    public HudNavConfig withSavedMirrorCanvas(int xPct, int yPct, int widthPct, int heightPct) {
        int clampedW = clampInt(widthPct, 20, 100);
        int clampedH = clampInt(heightPct, 20, 100);
        boolean isCustom = clampedW < 100 || clampedH < 100;
        int sx = isCustom ? xPct : savedMirrorCanvasXPct;
        int sy = isCustom ? yPct : savedMirrorCanvasYPct;
        int sw = isCustom ? clampedW : savedMirrorCanvasWidthPct;
        int sh = isCustom ? clampedH : savedMirrorCanvasHeightPct;
        return new HudNavConfig(
                enabled, cropPreset, position, size, vertical,
                posXPct, posYPct, this.widthPct, this.heightPct,
                mapZoomPct, cropFocusYPct, mainPanXPct,
                opacityPct, nightBrightnessPct, blackCrush,
                brightnessBoostDayPct, brightnessBoostNightPct, edgeFadePct,
                autoFadeOnBlindSpot, onlyWhileNavigating,
                showArrivalPill, showCameraAlerts, previewPills, widescreenMarginH,
                xPct, yPct, clampedW, clampedH,
                sx, sy, sw, sh
        );
    }

    /** Restores the active Display 0 Mirror capture canvas from the permanently saved custom crop if one exists. */
    public HudNavConfig withActiveSavedMirrorCanvas() {
        if (!hasSavedMirrorCanvas()) {
            return this;
        }
        return withMirrorCanvas(
                savedMirrorCanvasXPct,
                savedMirrorCanvasYPct,
                savedMirrorCanvasWidthPct,
                savedMirrorCanvasHeightPct
        );
    }

    /**
     * Legacy helper retained for binary/test compatibility; preserves saved custom crop while
     * updating active canvas bounds and setting {@code heightPct = 100}.
     */
    public HudNavConfig withMirrorCanvasAndFullSize(int xPct, int yPct, int widthPct, int heightPct) {
        return new HudNavConfig(
                enabled, cropPreset, position, size, vertical,
                posXPct, posYPct, this.widthPct, 100,
                mapZoomPct, cropFocusYPct, mainPanXPct,
                opacityPct, nightBrightnessPct, blackCrush,
                brightnessBoostDayPct, brightnessBoostNightPct, edgeFadePct,
                autoFadeOnBlindSpot, onlyWhileNavigating,
                showArrivalPill, showCameraAlerts, previewPills, widescreenMarginH,
                xPct, yPct, widthPct, heightPct,
                savedMirrorCanvasXPct, savedMirrorCanvasYPct, savedMirrorCanvasWidthPct, savedMirrorCanvasHeightPct
        );
    }

    /** Returns the active Day or Night RGB brightness boost percentage ({@code 100..180}). */
    public int effectiveBrightnessBoostPct(boolean night) {
        return night ? brightnessBoostNightPct : brightnessBoostDayPct;
    }

    public static HudNavConfig defaults() {
        return new HudNavConfig(
                false,
                CROP_SPLIT_LEFT_RAIL,
                POS_CENTER,
                SIZE_MEDIUM,
                VERT_MIDDLE,
                DEFAULT_POS_X_PCT,
                DEFAULT_POS_Y_PCT,
                DEFAULT_WIDTH_PCT,
                DEFAULT_HEIGHT_PCT,
                DEFAULT_MAP_ZOOM_PCT,
                DEFAULT_CROP_FOCUS_Y_PCT,
                DEFAULT_MAIN_PAN_X_PCT,
                DEFAULT_OPACITY_PCT,
                DEFAULT_NIGHT_BRIGHTNESS_PCT,
                55,
                DEFAULT_BRIGHTNESS_BOOST_DAY_PCT,
                DEFAULT_BRIGHTNESS_BOOST_NIGHT_PCT,
                DEFAULT_EDGE_FADE_PCT,
                false,
                false,
                false,
                false,
                false,
                DEFAULT_WIDESCREEN_MARGIN_H,
                DEFAULT_MIRROR_CANVAS_X_PCT,
                DEFAULT_MIRROR_CANVAS_Y_PCT,
                DEFAULT_MIRROR_CANVAS_WIDTH_PCT,
                DEFAULT_MIRROR_CANVAS_HEIGHT_PCT,
                DEFAULT_MIRROR_CANVAS_X_PCT,
                DEFAULT_MIRROR_CANVAS_Y_PCT,
                DEFAULT_MIRROR_CANVAS_WIDTH_PCT,
                DEFAULT_MIRROR_CANVAS_HEIGHT_PCT
        );
    }

    /** Tuned factory preset for Radxa BT HUD (480x368 cluster minimap on Display 3). */
    public static HudNavConfig defaultsForBtHud() {
        return new HudNavConfig(
                false,
                CROP_SPLIT_LEFT_RAIL,
                POS_CENTER,
                SIZE_MEDIUM,
                VERT_MIDDLE,
                50,     // Horizontal position (X)
                -27,    // Vertical position (Y)
                100,    // Projection width
                100,    // Projection height
                100,    // Map zoom
                72,     // Vertical map pan (car arrow)
                50,     // Main pan X
                100,    // Day opacity
                100,    // Night brightness
                38,     // Dark background transparency (Waze Dark black crush)
                100,    // Day brightness boost
                109,    // Night brightness boost
                0,      // Edge feather fade
                false,
                false,
                false,
                false,
                false,
                DEFAULT_WIDESCREEN_MARGIN_H,
                DEFAULT_MIRROR_CANVAS_X_PCT,
                DEFAULT_MIRROR_CANVAS_Y_PCT,
                DEFAULT_MIRROR_CANVAS_WIDTH_PCT,
                DEFAULT_MIRROR_CANVAS_HEIGHT_PCT,
                DEFAULT_MIRROR_CANVAS_X_PCT,
                DEFAULT_MIRROR_CANVAS_Y_PCT,
                DEFAULT_MIRROR_CANVAS_WIDTH_PCT,
                DEFAULT_MIRROR_CANVAS_HEIGHT_PCT
        );
    }

    /** Tuned factory preset for Experimental HUD Screen Mirror (Display 0 -> Display 3). */
    public static HudNavConfig defaultsForMirrorHud() {
        return new HudNavConfig(
                false,
                CROP_SPLIT_LEFT_RAIL,
                POS_CENTER,
                SIZE_MEDIUM,
                VERT_MIDDLE,
                50,     // Horizontal position (X)
                -23,    // Vertical position (Y)
                91,     // Projection width
                70,     // Projection height
                97,     // Map zoom
                100,    // Vertical map pan (car arrow)
                50,     // Main pan X
                100,    // Day opacity
                100,    // Night brightness
                19,     // Dark background transparency (Waze Dark black crush)
                100,    // Day brightness boost
                158,    // Night brightness boost
                0,      // Edge feather fade
                false,
                false,
                false,
                false,
                false,
                DEFAULT_WIDESCREEN_MARGIN_H,
                DEFAULT_MIRROR_CANVAS_X_PCT,
                DEFAULT_MIRROR_CANVAS_Y_PCT,
                DEFAULT_MIRROR_CANVAS_WIDTH_PCT,
                DEFAULT_MIRROR_CANVAS_HEIGHT_PCT,
                DEFAULT_MIRROR_CANVAS_X_PCT,
                DEFAULT_MIRROR_CANVAS_Y_PCT,
                DEFAULT_MIRROR_CANVAS_WIDTH_PCT,
                DEFAULT_MIRROR_CANVAS_HEIGHT_PCT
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

    /** Loads the independent Radxa BT HUD preset profile (defaults to tuned BT HUD values). */
    public static HudNavConfig loadForBtHud(Context ctx) {
        SharedPreferences prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = prefs.getString(KEY_JSON_BT_HUD, "");
        return fromJson(raw, defaultsForBtHud());
    }

    /** Saves the independent Radxa BT HUD preset profile without altering Mirror HUD settings. */
    public static void saveForBtHud(Context ctx, HudNavConfig cfg) {
        if (cfg == null) return;
        SharedPreferences prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit().putString(KEY_JSON_BT_HUD, cfg.toJson()).apply();
    }

    /**
     * Loads the independent Mirror HUD preset profile (defaults to tuned Mirror HUD values).
     * On first load after upgrade, preserves any custom Display 0 capture crop from legacy {@code KEY_JSON}.
     */
    public static HudNavConfig loadForMirrorHud(Context ctx) {
        SharedPreferences prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = prefs.getString(KEY_JSON_MIRROR_HUD, "");
        if (raw != null && !raw.trim().isEmpty()) {
            return fromJson(raw, defaultsForMirrorHud());
        }
        HudNavConfig base = defaultsForMirrorHud();
        String legacyRaw = prefs.getString(KEY_JSON, "");
        if (legacyRaw != null && !legacyRaw.trim().isEmpty()) {
            HudNavConfig legacy = fromJson(legacyRaw, base);
            if (legacy.mirrorCanvasWidthPct < 100 || legacy.mirrorCanvasHeightPct < 100
                    || legacy.hasSavedMirrorCanvas()) {
                return new HudNavConfig(
                        base.enabled, base.cropPreset, base.position, base.size, base.vertical,
                        base.posXPct, base.posYPct, base.widthPct, base.heightPct,
                        base.mapZoomPct, base.cropFocusYPct, base.mainPanXPct,
                        base.opacityPct, base.nightBrightnessPct, base.blackCrush,
                        base.brightnessBoostDayPct, base.brightnessBoostNightPct, base.edgeFadePct,
                        base.autoFadeOnBlindSpot, base.onlyWhileNavigating,
                        base.showArrivalPill, base.showCameraAlerts, base.previewPills, base.widescreenMarginH,
                        legacy.mirrorCanvasXPct, legacy.mirrorCanvasYPct,
                        legacy.mirrorCanvasWidthPct, legacy.mirrorCanvasHeightPct,
                        legacy.savedMirrorCanvasXPct, legacy.savedMirrorCanvasYPct,
                        legacy.savedMirrorCanvasWidthPct, legacy.savedMirrorCanvasHeightPct
                );
            }
        }
        return base;
    }

    /** Saves the independent Mirror HUD preset profile without altering BT HUD settings. */
    public static void saveForMirrorHud(Context ctx, HudNavConfig cfg) {
        if (cfg == null) return;
        SharedPreferences prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit().putString(KEY_JSON_MIRROR_HUD, cfg.toJson()).apply();
    }

    /** Extracts optional {@code "profile"} ({@link #PROFILE_BT_HUD} / {@link #PROFILE_MIRROR_HUD}) from JSON, or {@code null}. */
    public static String extractProfile(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            JsonElement el = JsonParser.parseString(json);
            if (!el.isJsonObject()) return null;
            String raw = optStr(el.getAsJsonObject(), "profile", "");
            if (PROFILE_BT_HUD.equalsIgnoreCase(raw)) return PROFILE_BT_HUD;
            if (PROFILE_MIRROR_HUD.equalsIgnoreCase(raw)) return PROFILE_MIRROR_HUD;
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static HudNavConfig fromJson(String json) {
        return fromJson(json, defaults());
    }

    /**
     * Parses JSON using {@code fallback} for any omitted fields so external phone updates can
     * preserve the car's custom drag-and-pinch {@code mirrorCanvas*} capture box (and restore it
     * on demand via {@code "useSavedMirrorCanvas": true}).
     */
    public static HudNavConfig fromJson(String json, HudNavConfig fallback) {
        HudNavConfig d = fallback != null ? fallback : defaults();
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
            int legacyBoost = optInt(o, "brightnessBoostPct", d.brightnessBoostDayPct);
            int dayBoost = optInt(o, "brightnessBoostDayPct", legacyBoost);
            int nightBoost = optInt(o, "brightnessBoostNightPct", d.brightnessBoostNightPct);
            int savedX = optInt(o, "savedMirrorCanvasXPct", d.savedMirrorCanvasXPct);
            int savedY = optInt(o, "savedMirrorCanvasYPct", d.savedMirrorCanvasYPct);
            int savedW = optInt(o, "savedMirrorCanvasWidthPct", d.savedMirrorCanvasWidthPct);
            int savedH = optInt(o, "savedMirrorCanvasHeightPct", d.savedMirrorCanvasHeightPct);
            int activeX = optInt(o, "mirrorCanvasXPct", d.mirrorCanvasXPct);
            int activeY = optInt(o, "mirrorCanvasYPct", d.mirrorCanvasYPct);
            int activeW = optInt(o, "mirrorCanvasWidthPct", d.mirrorCanvasWidthPct);
            int activeH = optInt(o, "mirrorCanvasHeightPct", d.mirrorCanvasHeightPct);
            // Backward compatibility: if an older saved config had a custom active crop without savedMirrorCanvas*, promote it.
            if (savedW >= 100 && savedH >= 100 && (d.mirrorCanvasWidthPct < 100 || d.mirrorCanvasHeightPct < 100)) {
                savedX = d.mirrorCanvasXPct;
                savedY = d.mirrorCanvasYPct;
                savedW = d.mirrorCanvasWidthPct;
                savedH = d.mirrorCanvasHeightPct;
            }
            if (optBool(o, "useSavedMirrorCanvas", false) && (savedW < 100 || savedH < 100)) {
                activeX = savedX;
                activeY = savedY;
                activeW = savedW;
                activeH = savedH;
            }
            return new HudNavConfig(
                    optBool(o, "enabled", d.enabled),
                    optStr(o, "cropPreset", d.cropPreset),
                    pos,
                    sz,
                    vert,
                    optInt(o, "posXPct", o.has("position") ? legacyPosToX(pos) : d.posXPct),
                    optInt(o, "posYPct", o.has("vertical") ? legacyVertToY(vert) : d.posYPct),
                    optInt(o, "widthPct", o.has("size") ? legacySizeToWidth(sz) : d.widthPct),
                    optInt(o, "heightPct", o.has("size") ? legacySizeToHeight(sz) : d.heightPct),
                    optInt(o, "mapZoomPct", d.mapZoomPct),
                    optInt(o, "cropFocusYPct", d.cropFocusYPct),
                    optInt(o, "mainPanXPct", d.mainPanXPct),
                    optInt(o, "opacityPct", d.opacityPct),
                    optInt(o, "nightBrightnessPct", d.nightBrightnessPct),
                    optInt(o, "blackCrush", d.blackCrush),
                    dayBoost,
                    nightBoost,
                    optInt(o, "edgeFadePct", d.edgeFadePct),
                    optBool(o, "autoFadeOnBlindSpot", d.autoFadeOnBlindSpot),
                    optBool(o, "onlyWhileNavigating", d.onlyWhileNavigating),
                    optBool(o, "showArrivalPill", d.showArrivalPill),
                    optBool(o, "showCameraAlerts", d.showCameraAlerts),
                    optBool(o, "previewPills", d.previewPills),
                    optInt(o, "widescreenMarginH", d.widescreenMarginH),
                    activeX,
                    activeY,
                    activeW,
                    activeH,
                    savedX,
                    savedY,
                    savedW,
                    savedH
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
        o.addProperty("mainPanXPct", mainPanXPct);
        o.addProperty("opacityPct", opacityPct);
        o.addProperty("nightBrightnessPct", nightBrightnessPct);
        o.addProperty("blackCrush", blackCrush);
        o.addProperty("brightnessBoostPct", brightnessBoostDayPct);
        o.addProperty("brightnessBoostDayPct", brightnessBoostDayPct);
        o.addProperty("brightnessBoostNightPct", brightnessBoostNightPct);
        o.addProperty("edgeFadePct", edgeFadePct);
        o.addProperty("autoFadeOnBlindSpot", autoFadeOnBlindSpot);
        o.addProperty("onlyWhileNavigating", onlyWhileNavigating);
        o.addProperty("showArrivalPill", showArrivalPill);
        o.addProperty("showCameraAlerts", showCameraAlerts);
        o.addProperty("previewPills", previewPills);
        o.addProperty("widescreenMarginH", widescreenMarginH);
        o.addProperty("mirrorCanvasXPct", mirrorCanvasXPct);
        o.addProperty("mirrorCanvasYPct", mirrorCanvasYPct);
        o.addProperty("mirrorCanvasWidthPct", mirrorCanvasWidthPct);
        o.addProperty("mirrorCanvasHeightPct", mirrorCanvasHeightPct);
        o.addProperty("savedMirrorCanvasXPct", savedMirrorCanvasXPct);
        o.addProperty("savedMirrorCanvasYPct", savedMirrorCanvasYPct);
        o.addProperty("savedMirrorCanvasWidthPct", savedMirrorCanvasWidthPct);
        o.addProperty("savedMirrorCanvasHeightPct", savedMirrorCanvasHeightPct);
        return o.toString();
    }

    /** Normalized [0..1] capture rectangle on Display 0 for Experimental HUD Screen Mirror. */
    public CropRectF computeMirrorSourceCropRect() {
        float w = mirrorCanvasWidthPct / 100f;
        float h = mirrorCanvasHeightPct / 100f;
        float left = Math.max(0f, Math.min(1f - w, (1f - w) * (mirrorCanvasXPct / 100f)));
        float top = Math.max(0f, Math.min(1f - h, (1f - h) * (mirrorCanvasYPct / 100f)));
        return new CropRectF(left, top, left + w, top + h);
    }

    /** Maps this config's Mirror capture canvas into pixel bounds on a {@code screenW x screenH} Display 0. */
    public HudRect canvasToScreenRect(int screenW, int screenH) {
        int safeW = Math.max(1, screenW);
        int safeH = Math.max(1, screenH);
        CropRectF c = computeMirrorSourceCropRect();
        int w = Math.max(1, Math.round(c.width() * safeW));
        int h = Math.max(1, Math.round(c.height() * safeH));
        int left = Math.max(0, Math.min(safeW - w, Math.round(c.left * safeW)));
        int top = Math.max(0, Math.min(safeH - h, Math.round(c.top * safeH)));
        return new HudRect(left, top, w, h);
    }

    /** Converts a dragged Display 0 pixel rectangle back into clamped {@code [xPct, yPct, widthPct, heightPct]}. */
    public static int[] screenRectToCanvas(int screenW, int screenH, int left, int top, int width, int height) {
        int safeW = Math.max(1, screenW);
        int safeH = Math.max(1, screenH);
        int wPct = clampInt(Math.round((width * 100f) / safeW), 20, 100);
        int hPct = clampInt(Math.round((height * 100f) / safeH), 20, 100);
        int slackX = Math.max(0, safeW - width);
        int slackY = Math.max(0, safeH - height);
        int xPct = slackX <= 1 ? 50 : clampInt(Math.round((left * 100f) / slackX), 0, 100);
        int yPct = slackY <= 1 ? 50 : clampInt(Math.round((top * 100f) / slackY), 0, 100);
        return new int[]{xPct, yPct, wPct, hPct};
    }

    /**
     * Strictly 1:1 non-cropping projection for Experimental HUD Screen Mirror:
     * renders 100% of the user's dragged {@link #computeMirrorSourceCropRect()} box onto Display 3
     * ({@code hudWidth x hudHeight}) at true 1:1 square pixels, scaled uniformly by {@link #heightPct}
     * (HUD display size) and positioned freely by {@link #posXPct} and {@link #posYPct}.
     *
     * <p>Never re-crops or applies AA-only {@code widthPct}, {@code mapZoomPct}, {@code cropFocusYPct},
     * {@code mainPanXPct}, or {@code cropPreset} sliders so the on-car drag-and-pinch box is exact.</p>
     */
    public ViewportProjection computeMirrorViewportProjection(
            int srcWidth,
            int srcHeight,
            int hudWidth,
            int hudHeight
    ) {
        int safeW = Math.max(320, hudWidth);
        int safeH = Math.max(160, hudHeight);
        CropRectF canvas = computeMirrorSourceCropRect();
        int maxDrawH = clampInt(Math.round(safeH * (heightPct / 100f)), 100, safeH);
        if (srcWidth <= 0 || srcHeight <= 0) {
            int centerTop = (safeH - maxDrawH) / 2;
            int drawTop = centerTop + Math.round((safeH * 0.5f) * (posYPct / 100f));
            return new ViewportProjection(0, drawTop, safeW, maxDrawH, canvas);
        }
        float canvasPxW = Math.max(1f, canvas.width() * srcWidth);
        float canvasPxH = Math.max(1f, canvas.height() * srcHeight);
        float scale = Math.min((float) safeW / canvasPxW, (float) maxDrawH / canvasPxH);
        int drawW = Math.min(safeW, Math.max(1, Math.round(canvasPxW * scale)));
        int drawH = Math.min(maxDrawH, Math.max(1, Math.round(canvasPxH * scale)));
        int availX = Math.max(0, safeW - drawW);
        int drawLeft = Math.round(availX * (posXPct / 100f));
        int centerTop = (safeH - drawH) / 2;
        int drawTop = centerTop + Math.round((safeH * 0.5f) * (posYPct / 100f));
        return new ViewportProjection(drawLeft, drawTop, drawW, drawH, canvas);
    }

    /**
     * Normalized crop rect for the incoming H.264 stream.
     * When {@code fromCluster} is true (clean cluster map video), uses the full frame uncropped.
     * Otherwise trims the Android Auto dock/rail and right-hand Coolwalk card according to
     * {@link #cropPreset}, and positions the vertical slice via {@link #cropFocusYPct} (default
     * 72 -> centers Waze's blue car arrow in the lower third).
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
     * Strictly 1:1 square-pixel viewport projection supporting zoom-out ({@code 60..99%}),
     * natural fit ({@code 100%}), and uniform zoom-in ({@code 101..220%}).
     *
     * <p>For {@code fromCluster}: Display 3 ({@code 1440x480}) has true 1:1 square pixels and
     * Waze renders full {@code 16:9} ({@code 1280x720}) even with {@code height_margin=296}.
     * At {@code zoom <= 100%}, fit-inside ({@code contain}) preserves the exact source aspect ratio
     * centered inside {@code panelWidth x panelHeight} with zero horizontal stretch. At
     * {@code zoom > 100%}, uniform scaling smoothly expands width up to {@code panelWidth} before
     * cropping vertically around {@link #cropFocusYPct}.</p>
     *
     * <p>For {@code !fromCluster} (no-route main-display fallback): preserves 1:1 square pixels,
     * centers vertically on {@link #cropFocusYPct} (default {@code 72%} for Waze's lower-third
     * blue car arrow), and pans horizontally via {@link #mainPanXPct} ({@code 50%} = default base,
     * {@code ~75%} skips Waze's left "Conducir ahora" card {@code x=0.08..0.34}).</p>
     */
    public ViewportProjection computeViewportProjection(
            boolean fromCluster,
            int srcWidth,
            int srcHeight,
            int panelWidth,
            int panelHeight
    ) {
        return computeViewportProjection(fromCluster, srcWidth, srcHeight, panelWidth, panelHeight, 0f);
    }

    /**
     * Variant of {@link #computeViewportProjection(boolean, int, int, int, int)} that trims a
     * fixed fraction of unused right-hand black margin (e.g. {@code 167/800} from Zeekr 7X's
     * native {@code DISPLAY_TYPE_CLUSTER} SDR) before fitting and zooming into Display 3.
     */
    public ViewportProjection computeViewportProjection(
            boolean fromCluster,
            int srcWidth,
            int srcHeight,
            int panelWidth,
            int panelHeight,
            float sourceRightTrimFrac
    ) {
        int safePanelW = Math.max(1, panelWidth);
        int safePanelH = Math.max(1, panelHeight);
        float zoom = Math.max(0.60f, Math.min(2.20f, mapZoomPct / 100f));
        float rightTrim = Math.max(0f, Math.min(0.45f, sourceRightTrimFrac));
        float activeFracW = 1f - rightTrim;

        if (fromCluster) {
            if (srcWidth <= 0 || srcHeight <= 0) {
                return new ViewportProjection(0, 0, safePanelW, safePanelH,
                        new CropRectF(0f, 0f, activeFracW, 1f));
            }
            float activeSrcW = Math.max(1f, srcWidth * activeFracW);
            float containScale = Math.min((float) safePanelW / activeSrcW, (float) safePanelH / srcHeight);
            float scale = containScale * zoom;
            float virtW = activeSrcW * scale;
            float virtH = srcHeight * scale;
            int drawW = Math.min(safePanelW, Math.max(1, Math.round(virtW)));
            int drawH = Math.min(safePanelH, Math.max(1, Math.round(virtH)));
            int drawLeft = Math.max(0, (safePanelW - drawW) / 2);
            int drawTop = Math.max(0, (safePanelH - drawH) / 2);

            float visW = Math.min(activeFracW, Math.max(0.05f, (drawW / scale) / srcWidth));
            float visH = Math.min(1f, Math.max(0.05f, (drawH / scale) / srcHeight));
            float left = (activeFracW - visW) * 0.5f;
            float top = (1f - visH) * (cropFocusYPct / 100f);
            return new ViewportProjection(drawLeft, drawTop, drawW, drawH,
                    new CropRectF(left, top, left + visW, top + visH));
        }

        CropRectF base = computeMainSafeBounds();
        CropRectF panned = applyMainPanX(base, mainPanXPct);
        if (srcWidth <= 0 || srcHeight <= 0) {
            return new ViewportProjection(0, 0, safePanelW, safePanelH, panned);
        }

        // Compute scale from the untrimmed base so panning horizontally never causes vertical zoom jumps.
        float baseActiveW = base.width() * srcWidth;
        float baseActiveH = base.height() * srcHeight;
        float coverScale = Math.max(safePanelW / baseActiveW, safePanelH / baseActiveH);
        float scale = coverScale * zoom;

        float activeW = panned.width() * srcWidth;
        float activeH = panned.height() * srcHeight;
        float virtW = activeW * scale;
        float virtH = activeH * scale;
        int drawW = Math.min(safePanelW, Math.max(1, Math.round(virtW)));
        int drawH = Math.min(safePanelH, Math.max(1, Math.round(virtH)));
        int drawLeft = Math.max(0, (safePanelW - drawW) / 2);
        int drawTop = Math.max(0, (safePanelH - drawH) / 2);

        float visW = Math.min(panned.width(), Math.max(0.05f, (drawW / scale) / srcWidth));
        float visH = Math.min(panned.height(), Math.max(0.05f, (drawH / scale) / srcHeight));

        float slackX = Math.max(0f, panned.width() - visW);
        float slackY = Math.max(0f, panned.height() - visH);
        float left = panned.left + slackX * 0.5f;
        float top = panned.top + slackY * (cropFocusYPct / 100f);
        return new ViewportProjection(drawLeft, drawTop, drawW, drawH, new CropRectF(left, top, left + visW, top + visH));
    }

    /**
     * Applies horizontal pan ({@code 0..100}) to the no-route main-display bounds:
     * <ul>
     *   <li>{@code 50%} keeps {@code base} unchanged ({@code 0.08..0.66} for {@code split_left_rail}).</li>
     *   <li>{@code 50..75%} trims Waze's left "Conducir ahora" card ({@code +0.26} -> {@code 0.34..0.66}).</li>
     *   <li>{@code 75..100%} slides further right toward full-screen map bounds ({@code up to 0.96}).</li>
     *   <li>{@code 0..50%} trims the right edge inward to pan left.</li>
     * </ul>
     */
    static CropRectF applyMainPanX(CropRectF base, int panXPct) {
        int p = clampInt(panXPct, 0, 100);
        if (p == 50) {
            return base;
        }
        final float maxScreenRight = 0.96f;
        final float leftCardTrim = Math.min(0.26f, Math.max(0f, base.width() - 0.24f));
        float left = base.left;
        float right = base.right;
        if (p > 50 && p <= 75) {
            float t = (p - 50) / 25f;
            left = base.left + leftCardTrim * t;
        } else if (p > 75) {
            float t = (p - 75) / 25f;
            float baseTrimmedLeft = base.left + leftCardTrim;
            float targetRight = Math.max(base.right, maxScreenRight);
            float targetLeft = Math.min(targetRight - 0.36f, baseTrimmedLeft + 0.22f);
            left = baseTrimmedLeft + (targetLeft - baseTrimmedLeft) * t;
            right = base.right + (targetRight - base.right) * t;
        } else {
            // p < 50: trim right edge inward so horizontal center shifts left monotonically
            float t = (50 - p) / 50f;
            float minRight = Math.min(base.right, base.left + Math.max(0.26f, base.width() - leftCardTrim));
            right = base.right - (base.right - minRight) * t;
        }
        left = Math.max(0f, Math.min(0.90f, left));
        right = Math.max(left + 0.10f, Math.min(0.98f, right));
        return new CropRectF(left, base.top, right, base.bottom);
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

    /** Backward-compatible 1-arg overload delegating to {@link #buildBlackCrushMatrix(int, int)} at 100% boost. */
    public static float[] buildBlackCrushMatrix(int strength) {
        return buildBlackCrushMatrix(strength, 100);
    }

    /**
     * Builds a 4x5 Android {@code ColorMatrix} array that keys Waze Always-Dark land/parks
     * (dark slate ~RGB 28,38,52 and parks ~36,48,58) cleanly to transparent glass ({@code alpha = 0})
     * via hardware GPU luma-keying in row 4 while keeping streets ({@code RGB >= 65}) 100% opaque
     * and lifting RGB luminance by {@code brightnessBoostPct} ({@code 100..180%}, default {@code 130%}).
     *
     * <p>When {@code strength == 0}, skips alpha keying while still applying {@code brightnessBoostPct}
     * to RGB gain rows (returning the identity matrix when {@code strength == 0 && boost == 100}).</p>
     */
    public static float[] buildBlackCrushMatrix(int strength, int brightnessBoostPct) {
        int s = clampInt(strength, 0, 100);
        float boost = clampInt(brightnessBoostPct, 100, 180) / 100f;
        if (s == 0) {
            return new float[]{
                    boost, 0f,    0f,    0f, 0f,
                    0f,    boost, 0f,    0f, 0f,
                    0f,    0f,    boost, 0f, 0f,
                    0f,    0f,    0f,    1f, 0f
            };
        }
        float norm = s / 100f;
        // Narrow luma-key floor targeting only Waze dark land (~luma 39) & parks (~luma 47):
        // at default s=55 -> alphaFloor = 47.85, steep slope 15.0 -> dark land/parks key cleanly
        // to alpha=0 while muted streets (RGB >= 65) hit full alpha=255 without dimming out.
        float alphaFloor = 87f * norm;
        float alphaSlope = 15.0f;
        float alphaTranslate = -alphaFloor * alphaSlope;

        // Gentle RGB black-point offset (24.75 at s=55) paired with brightnessBoostPct multiplier
        // lifts Waze's dim Always-Dark roads, labels, and route line to vivid HUD output.
        float rgbFloor = 45f * norm;
        float gain = (1f + 0.50f * norm) * boost;
        float translate = -rgbFloor * gain;

        // Mild saturation boost so Waze's cyan/purple route line & orange/red traffic pop on glass.
        float sat = 1f + 0.30f * norm;
        float invSat = 1f - sat;
        float rLum = 0.213f * invSat;
        float gLum = 0.715f * invSat;
        float bLum = 0.072f * invSat;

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
