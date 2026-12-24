/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.hudnav;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.kooo.evcam.AppLog;
import com.kooo.evcam.CameraForegroundService;
import com.kooo.evcam.R;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.zeekr.HudScreen;

/**
 * Foreground {@code mediaProjection} service mirroring Display 0 (center screen, e.g. stock
 * Android Auto Waze) directly onto a GPU {@link VirtualDisplay} feeding {@link HudNavWindow}
 * on Display 3 (AR-HUD).
 *
 * <p>Automatically tears down on screen-off, MediaProjection revocation, or when OpenZeekr's
 * dedicated AA TCP HUD stream attaches.</p>
 */
public class HudMirrorService extends Service {

    private static final String TAG = "HudMirrorService";
    private static final String EXTRA_CODE = "code";
    private static final String EXTRA_DATA = "data";
    private static final int NOTIFICATION_ID = 1004;
    private static final int MAX_CAPTURE_WIDTH = 1920;
    private static final int MAX_CAPTURE_HEIGHT = 1080;

    private static volatile HudMirrorService current;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private HudNavWindow hudWindow;
    private int mirrorWidth = 1920;
    private int mirrorHeight = 1080;
    private int mirrorDensityDpi = DisplayMetrics.DENSITY_DEFAULT;
    private boolean ending;

    private final ScreenState.Listener screenListener = new ScreenState.Listener() {
        @Override
        public void onScreenOff() {
            end("screen off");
        }

        @Override
        public void onScreenOn() {
        }
    };

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            main.post(() -> end("projection revoked"));
        }
    };

    private final HudNavWindow.MirrorSurfaceListener surfaceListener = new HudNavWindow.MirrorSurfaceListener() {
        @Override
        public void onMirrorSurfaceReady(Surface surface, int width, int height) {
            main.post(() -> attachVirtualDisplayOnMain(surface));
        }

        @Override
        public void onMirrorSurfaceDestroyed() {
            main.post(() -> {
                VirtualDisplay vd = virtualDisplay;
                if (vd != null) {
                    try {
                        vd.setSurface(null);
                    } catch (Throwable ignored) {
                    }
                }
            });
        }
    };

    static boolean isRunning() {
        return current != null;
    }

    static void start(Context context, int resultCode, Intent data) {
        Intent intent = new Intent(context, HudMirrorService.class)
                .putExtra(EXTRA_CODE, resultCode)
                .putExtra(EXTRA_DATA, data);
        try {
            ContextCompat.startForegroundService(context, intent);
        } catch (RuntimeException e) {
            AppLog.w(TAG, "start HudMirrorService failed: " + e);
            HudMirror.failed(context.getApplicationContext());
        }
    }

    static void stopRunning(String reason) {
        HudMirrorService svc = current;
        if (svc != null) {
            svc.main.post(() -> svc.end(reason));
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        int code = intent.getIntExtra(EXTRA_CODE, 0);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        if (code == 0 || data == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        Context loc = com.kooo.evcam.settings.Languages.localized(this);
        Notification notification = new NotificationCompat.Builder(this, CameraForegroundService.channel(this))
                .setSmallIcon(R.drawable.ic_stat_app)
                .setContentTitle(loc.getString(R.string.hud_mirror_notif_title))
                .setContentText(loc.getString(R.string.hud_mirror_notif_text))
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setSilent(true)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (RuntimeException e) {
            AppLog.w(TAG, "startForeground failed: " + e);
            HudMirror.failed(getApplicationContext());
            stopSelf();
            return START_NOT_STICKY;
        }

        Display hudDisplay = HudScreen.find(this);
        if (hudDisplay == null) {
            BlackBox.note("HUD 投屏（试验性）：未找到 Display 3");
            Toast.makeText(loc, R.string.msg_hud_mirror_no_display, Toast.LENGTH_SHORT).show();
            stopSelf();
            return START_NOT_STICKY;
        }

        DisplayMetrics dm = readMainDisplayMetrics();
        int[] dims = HudMirror.computeMirrorDimensions(
                dm.widthPixels, dm.heightPixels, MAX_CAPTURE_WIDTH, MAX_CAPTURE_HEIGHT);
        mirrorWidth = dims[0];
        mirrorHeight = dims[1];
        mirrorDensityDpi = dm.densityDpi > 0 ? dm.densityDpi : DisplayMetrics.DENSITY_DEFAULT;

        if (current != null && current != this) {
            current.end("replaced");
        } else if (projection != null || hudWindow != null || virtualDisplay != null) {
            releaseActiveResources();
        }
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        try {
            projection = manager != null ? manager.getMediaProjection(code, data) : null;
        } catch (RuntimeException e) {
            AppLog.w(TAG, "getMediaProjection failed: " + e);
            HudMirror.failed(getApplicationContext());
            stopSelf();
            return START_NOT_STICKY;
        }
        if (projection == null) {
            HudMirror.failed(getApplicationContext());
            stopSelf();
            return START_NOT_STICKY;
        }

        current = this;
        ending = false;
        projection.registerCallback(projectionCallback, main);
        ScreenState.addListener(screenListener);

        hudWindow = new HudNavWindow(this, hudDisplay, msg -> AppLog.d(TAG, "HUD mirror: " + msg));
        HudNavConfig persisted = HudNavConfig.loadForMirrorHud(this);
        hudWindow.updateConfig(persisted);
        hudWindow.enableMirrorMode(mirrorWidth, mirrorHeight, surfaceListener);
        HudNavServer.registerMirrorWindow(this, hudWindow);
        hudWindow.attach();

        BlackBox.note("HUD 投屏（试验性）：已开启 Display 0 (" + mirrorWidth + "×" + mirrorHeight
                + ") -> Display " + hudDisplay.getDisplayId());
        HudMirror.notifyState(true);
        Toast.makeText(loc, R.string.msg_hud_mirror_on, Toast.LENGTH_SHORT).show();
        return START_NOT_STICKY;
    }

    private void attachVirtualDisplayOnMain(Surface surface) {
        if (ending || projection == null || surface == null || !surface.isValid()) {
            return;
        }
        if (virtualDisplay != null) {
            try {
                virtualDisplay.setSurface(surface);
                return;
            } catch (Throwable ignored) {
                releaseVirtualDisplay();
            }
        }
        try {
            virtualDisplay = projection.createVirtualDisplay(
                    "HudScreenMirror",
                    mirrorWidth,
                    mirrorHeight,
                    mirrorDensityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface,
                    null,
                    main);
        } catch (RuntimeException e) {
            AppLog.w(TAG, "createVirtualDisplay failed: " + e);
            BlackBox.note("HUD 投屏（试验性）：创建镜像屏失败（" + e + "）");
            HudMirror.failed(getApplicationContext());
            end("virtual display failed");
        }
    }

    private DisplayMetrics readMainDisplayMetrics() {
        DisplayMetrics dm = new DisplayMetrics();
        DisplayManager manager = getSystemService(DisplayManager.class);
        Display mainDisplay = manager != null ? manager.getDisplay(Display.DEFAULT_DISPLAY) : null;
        if (mainDisplay != null) {
            mainDisplay.getRealMetrics(dm);
        }
        if (dm.widthPixels <= 0 || dm.heightPixels <= 0) {
            dm.widthPixels = 1920;
            dm.heightPixels = 1080;
            dm.densityDpi = DisplayMetrics.DENSITY_DEFAULT;
        }
        return dm;
    }

    private void releaseVirtualDisplay() {
        VirtualDisplay vd = virtualDisplay;
        virtualDisplay = null;
        if (vd != null) {
            try {
                vd.setSurface(null);
            } catch (Throwable ignored) {
            }
            try {
                vd.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private void releaseActiveResources() {
        ScreenState.removeListener(screenListener);
        releaseVirtualDisplay();
        HudNavWindow w = hudWindow;
        hudWindow = null;
        if (w != null) {
            HudNavServer.unregisterMirrorWindow(w);
            w.detach();
        }
        MediaProjection mp = projection;
        projection = null;
        if (mp != null) {
            try {
                mp.unregisterCallback(projectionCallback);
            } catch (Throwable ignored) {
            }
            try {
                mp.stop();
            } catch (Throwable ignored) {
            }
        }
    }

    private void end(String reason) {
        if (ending) return;
        ending = true;
        if (current == this) {
            current = null;
        }
        releaseActiveResources();
        BlackBox.note("HUD 投屏（试验性）：已停止（" + reason + "）");
        HudMirror.notifyState(false);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        end("service destroyed");
        super.onDestroy();
    }
}
