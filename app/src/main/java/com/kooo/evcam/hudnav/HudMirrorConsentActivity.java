/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;

import com.kooo.evcam.blackbox.BlackBox;

/**
 * Transparent single-task activity requesting Android's {@code MediaProjection} consent for
 * Experimental HUD Screen Mirror ({@link HudMirrorService}) without pulling MainActivity forward.
 */
public class HudMirrorConsentActivity extends ComponentActivity {

    private final ActivityResultLauncher<Intent> consent = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    HudMirrorService.start(this, result.getResultCode(), result.getData());
                } else {
                    BlackBox.note("HUD 投屏（试验性）：未授予屏幕录制权限");
                    HudMirror.notifyState(false);
                }
                finish();
                overridePendingTransition(0, 0);
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            return;
        }
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        if (manager == null) {
            HudMirror.failed(getApplicationContext());
            finish();
            return;
        }
        try {
            consent.launch(manager.createScreenCaptureIntent());
        } catch (RuntimeException e) {
            BlackBox.note("HUD 投屏（试验性）：系统授权框打不开（" + e + "）");
            HudMirror.failed(getApplicationContext());
            finish();
        }
    }
}
