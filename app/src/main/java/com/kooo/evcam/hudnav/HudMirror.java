/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

import com.kooo.evcam.AppLog;
import com.kooo.evcam.R;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.settings.Languages;
import com.kooo.evcam.zeekr.HudScreen;

import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Controller facade for Experimental HUD Screen Mirror ({@code Display 0 MediaProjection -> Display 3}).
 *
 * <p>Allows projecting stock native Android Auto Waze (or any center-screen navigation app) onto
 * the Zeekr 7X AR-HUD using the exact same {@link HudNavWindow} GPU crop, pan, zoom, opacity,
 * black-crush, Day/Night brightness boost, and smooth blind-spot cutout fade pipeline.</p>
 */
public final class HudMirror {

    private static final String TAG = "HudMirror";

    public interface StateListener {
        void onHudMirrorStateChanged(boolean active);
    }

    private static final CopyOnWriteArraySet<StateListener> LISTENERS = new CopyOnWriteArraySet<>();

    private HudMirror() {
    }

    public static boolean isActive() {
        return HudMirrorService.isRunning();
    }

    public static void addListener(StateListener listener) {
        if (listener != null) LISTENERS.add(listener);
    }

    public static void removeListener(StateListener listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    static void notifyState(boolean active) {
        for (StateListener l : LISTENERS) {
            try {
                l.onHudMirrorStateChanged(active);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Toggles Experimental HUD Screen Mirror ON/OFF (1-tap Floating Button / Smart Button / Settings). */
    public static void toggle(Context context) {
        if (context == null) return;
        if (isActive()) {
            stop(context);
        } else {
            start(context);
        }
    }

    /** Launches the transparent MediaProjection consent activity if Display 3 is available. */
    public static void start(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (isActive()) {
            return;
        }
        if (HudScreen.find(app) == null) {
            BlackBox.note("HUD 投屏（试验性）：未找到 Display 3（HUD 关闭或不可用）");
            Toast.makeText(Languages.localized(app), R.string.msg_hud_mirror_no_display, Toast.LENGTH_SHORT).show();
            notifyState(false);
            return;
        }
        BlackBox.note("HUD 投屏（试验性）：请求屏幕录制授权");
        Intent intent = new Intent(app, HudMirrorConsentActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            app.startActivity(intent);
        } catch (RuntimeException e) {
            AppLog.w(TAG, "HudMirror consent activity failed: " + e);
            failed(app);
        }
    }

    /** Stops Experimental HUD Screen Mirror if currently running. */
    public static void stop(Context context) {
        HudMirrorService.stopRunning("user toggle");
        if (context != null) {
            Toast.makeText(Languages.localized(context.getApplicationContext()), R.string.msg_hud_mirror_off, Toast.LENGTH_SHORT).show();
        }
    }

    /** Silently yields Display 3 when OpenZeekr's dedicated AA TCP stream connects. */
    public static void stopIfRunning() {
        HudMirrorService.stopRunning("yield to OpenZeekr AA stream");
    }

    static void failed(Context app) {
        notifyState(false);
        if (app != null) {
            Toast.makeText(Languages.localized(app), R.string.msg_hud_mirror_failed, Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Pure helper scaling Display 0 capture dimensions down to at most {@code maxWidth x maxHeight}
     * (even integers) while preserving exact aspect ratio for low-overhead GPU VirtualDisplay mirroring.
     */
    static int[] computeMirrorDimensions(int displayW, int displayH, int maxW, int maxH) {
        int w = Math.max(320, displayW);
        int h = Math.max(240, displayH);
        int capW = Math.max(320, maxW);
        int capH = Math.max(240, maxH);
        float scale = Math.min(1f, Math.min((float) capW / w, (float) capH / h));
        int outW = Math.max(320, (Math.round(w * scale) / 2) * 2);
        int outH = Math.max(240, (Math.round(h * scale) / 2) * 2);
        return new int[]{outW, outH};
    }
}
