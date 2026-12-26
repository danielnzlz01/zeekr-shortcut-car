package com.kooo.evcam.voice;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import com.kooo.evcam.blackbox.BlackBox;

/**
 * Pure-black full-screen OLED blackout curtain on the main center display (Display 0).
 *
 * <p>Activated on demand via Jarvis ({@code display_off} / {@code display_on}) so the cabin stays
 * pitch-dark (e.g. while parked in Camp Mode) without flipping hardware {@code SCREEN_POWER_EVENT}
 * or pausing music, climate, recording, or Jarvis. A single tap anywhere on the screen immediately
 * wakes the display back up.</p>
 */
public final class ScreenBlackoutOverlay {

    private static final ScreenBlackoutOverlay INSTANCE = new ScreenBlackoutOverlay();
    private final Handler main = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private View curtain;

    private ScreenBlackoutOverlay() {
    }

    public static boolean isBlackedOut() {
        return INSTANCE.curtain != null;
    }

    public static void setBlackout(Context context, boolean blackout) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext();
        INSTANCE.main.post(() -> {
            if (blackout) {
                INSTANCE.show(appCtx);
            } else {
                INSTANCE.hide();
            }
        });
    }

    private void show(Context ctx) {
        if (curtain != null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(ctx)) {
            return;
        }
        wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return;

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_FULLSCREEN
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.OPAQUE);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.screenBrightness = 0.01f;

        View view = new View(ctx);
        view.setBackgroundColor(Color.BLACK);
        view.setOnTouchListener((v, ev) -> {
            if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                hide();
                BlackBox.note("Display blackout: dismissed by touchscreen tap");
                return true;
            }
            return true;
        });
        try {
            wm.addView(view, lp);
            curtain = view;
            BlackBox.note("Display blackout: center screen turned pure black (tap anywhere to wake)");
        } catch (Throwable ignored) {
            curtain = null;
        }
    }

    private void hide() {
        if (curtain != null && wm != null) {
            try {
                wm.removeView(curtain);
            } catch (Throwable ignored) {
            }
        }
        curtain = null;
    }
}
