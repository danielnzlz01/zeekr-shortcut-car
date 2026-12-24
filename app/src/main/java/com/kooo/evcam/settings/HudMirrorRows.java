/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.settings;

import android.content.Context;
import android.widget.Toast;

import androidx.fragment.app.FragmentActivity;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SwitchPreferenceCompat;

import com.kooo.evcam.AppConfig;
import com.kooo.evcam.R;
import com.kooo.evcam.hudnav.HudMirror;
import com.kooo.evcam.hudnav.HudMirrorCanvasEditor;
import com.kooo.evcam.hudnav.HudNavConfig;
import com.kooo.evcam.hudnav.HudNavServer;
import com.kooo.evcam.hudnav.RadxaHudClient;
import com.kooo.evcam.overlay.OverlayCoordinator;

/**
 * Modular settings rows for Display 3 AR-HUD controls:
 * <ul>
 *   <li>Local master switches: Radxa BT HUD enable, HUD Screen Mirror, Auto-BT mirror, Reverse HUD cam.</li>
 *   <li>Read-only OpenZeekr-synced rows: Radxa stream codec & Bluetooth bitrate cap (managed in OpenZeekr's AR-HUD tab).</li>
 *   <li>Mirror HUD capture crop editor & reset action.</li>
 * </ul>
 */
final class HudMirrorRows {

    private final PreferenceFragmentCompat fragment;
    private final AppConfig appConfig;

    HudMirrorRows(PreferenceFragmentCompat fragment, AppConfig appConfig) {
        this.fragment = fragment;
        this.appConfig = appConfig;
    }

    void bind() {
        SwitchPreferenceCompat radxaPref = fragment.findPreference("pref_radxa_hud_enabled");
        Preference radxaCodecPref = fragment.findPreference("pref_radxa_hud_codec");
        Preference radxaBitratePref = fragment.findPreference("pref_radxa_hud_bitrate_kbps");

        if (radxaCodecPref != null) {
            radxaCodecPref.setOnPreferenceClickListener(p -> {
                showManagedByPhoneToast();
                return true;
            });
        }
        if (radxaBitratePref != null) {
            radxaBitratePref.setOnPreferenceClickListener(p -> {
                showManagedByPhoneToast();
                return true;
            });
        }

        if (radxaPref != null) {
            radxaPref.setChecked(appConfig.isRadxaHudEnabled());
            radxaPref.setOnPreferenceChangeListener((p, newValue) -> {
                Context ctx = fragment.getContext();
                if (ctx == null) return false;
                boolean want = Boolean.TRUE.equals(newValue);
                RadxaHudClient.setEnabled(ctx, want);
                refresh();
                return true;
            });
        }

        SwitchPreferenceCompat mirrorPref = fragment.findPreference("pref_hud_screen_mirror");
        if (mirrorPref != null) {
            mirrorPref.setChecked(HudMirror.isActive());
            mirrorPref.setOnPreferenceChangeListener((p, newValue) -> {
                Context ctx = fragment.getContext();
                if (ctx == null) return false;
                boolean want = Boolean.TRUE.equals(newValue);
                if (want) {
                    HudMirror.start(ctx);
                    return false;
                } else {
                    HudMirror.stop(ctx);
                    return true;
                }
            });
        }

        SwitchPreferenceCompat autoBtPref = fragment.findPreference("pref_hud_mirror_auto_bt");
        if (autoBtPref != null) {
            autoBtPref.setChecked(appConfig.isHudMirrorAutoBt());
            autoBtPref.setOnPreferenceChangeListener((p, newValue) -> {
                appConfig.setHudMirrorAutoBt(Boolean.TRUE.equals(newValue));
                return true;
            });
        }

        SwitchPreferenceCompat voiceMicPref = fragment.findPreference("pref_voice_mic_overlay");
        if (voiceMicPref != null) {
            voiceMicPref.setChecked(appConfig.isVoiceMicOverlayEnabled());
            voiceMicPref.setOnPreferenceChangeListener((p, newValue) -> {
                Context ctx = fragment.getContext();
                if (ctx == null) return false;
                com.kooo.evcam.voice.FloatingVoiceMicOverlay.setEnabled(ctx, Boolean.TRUE.equals(newValue));
                return true;
            });
        }

        SwitchPreferenceCompat revCamPref = fragment.findPreference("pref_hud_reverse_cam");
        if (revCamPref != null) {
            revCamPref.setChecked(appConfig.isHudReverseCamEnabled());
            revCamPref.setOnPreferenceChangeListener((p, newValue) -> {
                boolean want = Boolean.TRUE.equals(newValue);
                Context ctx = fragment.getContext();
                if (ctx != null) {
                    OverlayCoordinator.setHudReverseCamEnabled(ctx, want);
                } else {
                    appConfig.setHudReverseCamEnabled(want);
                }
                return true;
            });
        }

        ValueActionPreference canvasPref = fragment.findPreference("pref_hud_mirror_canvas");
        if (canvasPref != null) {
            canvasPref.setOnPreferenceClickListener(p -> {
                Context ctx = fragment.getContext();
                if (ctx != null) {
                    boolean opened = HudMirrorCanvasEditor.show(ctx, () -> {
                        if (fragment.isAdded()) {
                            showHudMirrorCanvas(canvasPref);
                        }
                    });
                    if (opened) {
                        FragmentActivity act = fragment.getActivity();
                        if (act != null) {
                            act.moveTaskToBack(true);
                        }
                    } else {
                        Toast.makeText(ctx, R.string.msg_need_overlay, Toast.LENGTH_SHORT).show();
                    }
                }
                return true;
            });
            canvasPref.setAction(fragment.getString(R.string.action_reset), () -> {
                Context ctx = fragment.getContext();
                if (ctx == null) return;
                HudNavConfig reset = HudNavConfig.loadForMirrorHud(ctx)
                        .withMirrorCanvas(
                                HudNavConfig.DEFAULT_MIRROR_CANVAS_X_PCT,
                                HudNavConfig.DEFAULT_MIRROR_CANVAS_Y_PCT,
                                HudNavConfig.DEFAULT_MIRROR_CANVAS_WIDTH_PCT,
                                HudNavConfig.DEFAULT_MIRROR_CANVAS_HEIGHT_PCT);
                HudNavServer.applyExternalConfig(ctx, reset, HudNavConfig.PROFILE_MIRROR_HUD);
                showHudMirrorCanvas(canvasPref);
            });
        }

        refresh();
    }

    void refresh() {
        Context ctx = fragment.getContext();
        if (ctx == null || !fragment.isAdded()) return;

        boolean radxaEnabled = appConfig.isRadxaHudEnabled();
        SwitchPreferenceCompat radxaPref = fragment.findPreference("pref_radxa_hud_enabled");
        if (radxaPref != null) {
            if (radxaPref.isChecked() != radxaEnabled) {
                radxaPref.setChecked(radxaEnabled);
            }
            radxaPref.setSummary(RadxaHudClient.getStatusSummary());
        }

        String managedNote = ctx.getString(R.string.oz_sync_managed_by_phone);
        Preference radxaCodecPref = fragment.findPreference("pref_radxa_hud_codec");
        if (radxaCodecPref != null) {
            String codec = appConfig.getRadxaHudCodec();
            String codecLabel = ctx.getString(AppConfig.RADXA_HUD_CODEC_H264.equals(codec)
                    ? R.string.set_radxa_hud_codec_h264
                    : R.string.set_radxa_hud_codec_jpeg);
            radxaCodecPref.setSummary(codecLabel + " · " + managedNote);
            radxaCodecPref.setEnabled(radxaEnabled);
        }

        Preference radxaBitratePref = fragment.findPreference("pref_radxa_hud_bitrate_kbps");
        if (radxaBitratePref != null) {
            int kbps = appConfig.getRadxaHudBitrateKbps();
            int pctOfLink = Math.max(1, Math.min(100, Math.round((kbps * 100f) / 950f)));
            String rateLabel = ctx.getString(R.string.set_radxa_hud_bitrate_summary, kbps, pctOfLink);
            radxaBitratePref.setSummary(rateLabel + " · " + managedNote);
            radxaBitratePref.setEnabled(radxaEnabled);
        }

        SwitchPreferenceCompat mirrorPref = fragment.findPreference("pref_hud_screen_mirror");
        if (mirrorPref != null) {
            boolean active = HudMirror.isActive();
            if (mirrorPref.isChecked() != active) {
                mirrorPref.setChecked(active);
            }
        }

        ValueActionPreference canvasPref = fragment.findPreference("pref_hud_mirror_canvas");
        if (canvasPref != null) {
            showHudMirrorCanvas(canvasPref);
        }
    }

    private void showManagedByPhoneToast() {
        Context ctx = fragment.getContext();
        if (ctx != null) {
            Toast.makeText(ctx, R.string.oz_sync_managed_by_phone, Toast.LENGTH_SHORT).show();
        }
    }

    private void showHudMirrorCanvas(ValueActionPreference pref) {
        Context ctx = fragment.getContext();
        if (ctx == null || pref == null) return;
        HudNavConfig cfg = HudNavConfig.loadForMirrorHud(ctx);
        if (cfg.mirrorCanvasWidthPct >= 100 && cfg.mirrorCanvasHeightPct >= 100) {
            pref.setValue(fragment.getString(R.string.set_hud_mirror_canvas_full_value));
        } else {
            pref.setValue(fragment.getString(R.string.set_hud_mirror_canvas_value,
                    cfg.mirrorCanvasWidthPct, cfg.mirrorCanvasHeightPct));
        }
    }
}
