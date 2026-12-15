/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import com.kooo.evcam.AppConfig;
import com.kooo.evcam.AppLog;
import com.kooo.evcam.R;
import com.kooo.evcam.UserExit;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.screen.ScreenState;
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
    static final long BT_AUTO_COOLDOWN_MS = 30_000L;
    private static final long BT_WAKE_DEFER_MS = 20_000L;
    private static final long BT_LAUNCH_DELAY_MS = 1_200L;

    public interface StateListener {
        void onHudMirrorStateChanged(boolean active);
    }

    private static final CopyOnWriteArraySet<StateListener> LISTENERS = new CopyOnWriteArraySet<>();
    private static final Object BT_LOCK = new Object();
    private static volatile Handler mainHandler;
    private static long lastBtAutoAttemptMs;
    private static ScreenState.Listener pendingWakeListener;
    private static Runnable pendingWakeTimeout;

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }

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

    /**
     * Pure gate deciding whether a Bluetooth phone connection should automatically prompt for
     * Experimental HUD Screen Mirror consent.
     */
    static boolean shouldAutoStartOnBt(
            boolean enabled,
            boolean userExited,
            boolean mirrorActive,
            boolean consentLaunching,
            boolean aaTcpActive,
            long nowMs,
            long lastAttemptMs,
            long cooldownMs
    ) {
        if (!enabled || userExited || mirrorActive || consentLaunching || aaTcpActive) {
            return false;
        }
        return lastAttemptMs <= 0L || (nowMs - lastAttemptMs) >= cooldownMs;
    }

    /**
     * Called when a paired phone connects over Bluetooth ({@code ACTION_ACL_CONNECTED} or
     * {@code CarBtBridgeServer} RFCOMM connect). When {@link AppConfig#isHudMirrorAutoBt()} is
     * enabled, automatically launches Android's 1-tap {@code MediaProjection} consent dialog on
     * Display 0 (deferring briefly if the cabin screen is still dark while waking).
     */
    public static void onBluetoothConnected(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        boolean enabled = new AppConfig(app).isHudMirrorAutoBt();
        boolean exited = UserExit.isExited(app);
        long now = SystemClock.uptimeMillis();
        synchronized (BT_LOCK) {
            if (!shouldAutoStartOnBt(
                    enabled,
                    exited,
                    isActive(),
                    HudMirrorConsentActivity.isLaunching(),
                    HudNavServer.hasActiveTcpClient(),
                    now,
                    lastBtAutoAttemptMs,
                    BT_AUTO_COOLDOWN_MS
            )) {
                return;
            }
            if (ScreenState.dark()) {
                deferUntilScreenOnLocked(app);
                return;
            }
            lastBtAutoAttemptMs = now;
        }
        BlackBox.note("HUD 投屏（试验性）：蓝牙已连接，自动请求投屏授权");
        mainHandler().postDelayed(() -> triggerAutoStartOnMain(app), BT_LAUNCH_DELAY_MS);
    }

    private static void deferUntilScreenOnLocked(Context app) {
        if (pendingWakeListener != null) {
            return;
        }
        BlackBox.note("HUD 投屏（试验性）：蓝牙连接时屏幕未亮，等待亮屏后自动请求授权");
        ScreenState.Listener listener = new ScreenState.Listener() {
            @Override
            public void onScreenOff() {
            }

            @Override
            public void onScreenOn() {
                clearPendingWake();
                onBluetoothConnected(app);
            }
        };
        pendingWakeListener = listener;
        pendingWakeTimeout = HudMirror::clearPendingWake;
        ScreenState.addListener(listener);
        mainHandler().postDelayed(pendingWakeTimeout, BT_WAKE_DEFER_MS);
    }

    private static void clearPendingWake() {
        ScreenState.Listener listener;
        Runnable timeout;
        synchronized (BT_LOCK) {
            listener = pendingWakeListener;
            timeout = pendingWakeTimeout;
            pendingWakeListener = null;
            pendingWakeTimeout = null;
        }
        if (listener != null) {
            ScreenState.removeListener(listener);
        }
        if (timeout != null) {
            mainHandler().removeCallbacks(timeout);
        }
    }

    private static void triggerAutoStartOnMain(Context app) {
        if (!new AppConfig(app).isHudMirrorAutoBt()
                || UserExit.isExited(app)
                || ScreenState.dark()
                || isActive()
                || HudMirrorConsentActivity.isLaunching()
                || HudNavServer.hasActiveTcpClient()) {
            return;
        }
        if (HudScreen.find(app) == null) {
            BlackBox.note("HUD 投屏（试验性）：蓝牙自动启动跳过（未找到 Display 3）");
            return;
        }
        start(app);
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
        if (!HudMirrorConsentActivity.markLaunching()) {
            return;
        }
        BlackBox.note("HUD 投屏（试验性）：请求屏幕录制授权");
        Intent intent = new Intent(app, HudMirrorConsentActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            app.startActivity(intent);
        } catch (RuntimeException e) {
            HudMirrorConsentActivity.clearLaunching();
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
