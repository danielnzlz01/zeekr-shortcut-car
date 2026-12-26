/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam;

import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.UserManager;

import com.kooo.evcam.alarm.SnapshotCommands;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.recovery.Recovery;

/**
 * Cold-reboot, hardware-wake, and non-wakeup {@code AlarmManager.ELAPSED_REALTIME} recovery receiver.
 *
 * <p>On Zeekr 7X, the head unit performs an automatic overnight cold reboot (~03:00 AM), blocks
 * {@code BOOT_COMPLETED} inside the App Lab container, and can defer {@code WorkManager}'s
 * periodic {@link KeepAliveWorker} for hours. Listening to container-delivered exempt system
 * broadcasts ({@code USER_UNLOCKED}, {@code BluetoothAdapter.ACTION_STATE_CHANGED} → {@code STATE_ON},
 * dashcam USB {@code ACTION_MEDIA_MOUNTED}, {@code QUICKBOOT_POWERON}, {@code BOOT_COMPLETED})
 * plus a non-wakeup {@code ELAPSED_REALTIME} alarm and persisted {@link KeepAliveJobService}
 * enforces startup automatically for ANY driver with zero overnight 12V wakeups.</p>
 */
public final class CarWakeAlarmReceiver extends BroadcastReceiver {

    public static final String ACTION_WAKE_TICK = "io.github.dts88.zeekrshortcut.ACTION_WAKE_TICK";
    public static final String ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON";
    public static final String ACTION_HTC_QUICKBOOT = "com.htc.intent.action.QUICKBOOT_POWERON";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        Context app = context.getApplicationContext();
        String action = intent.getAction();
        int btState = BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)
                ? intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                : -1;
        if (!isRecognizedTrigger(action, btState)) {
            return;
        }
        // Direct Boot guard: never touch credential-encrypted SharedPreferences before user unlock.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            UserManager um = (UserManager) app.getSystemService(Context.USER_SERVICE);
            if (um != null && !um.isUserUnlocked()) {
                return;
            }
        }
        boolean blocked = UserExit.blocks(app, "CarWakeAlarmReceiver:" + BlackBox.shortAction(action));
        boolean autoStart = new AppConfig(app).isAutoStartOnBoot();
        if (!shouldHandleAction(action, btState, blocked, autoStart)) {
            if (blocked || !autoStart) {
                KeepAliveManager.stopKeepAliveWork(app);
            }
            return;
        }

        String shortAct = BlackBox.shortAction(action);
        boolean isWakeTick = ACTION_WAKE_TICK.equals(action);
        BlackBox.attach(app, isWakeTick ? "WakeAlarm" : "BootReceiver:" + shortAct);
        if (isWakeTick) {
            BlackBox.note("Non-wakeup alarm tick: checking head-unit wake & core recovery");
            KeepAliveManager.scheduleWakeAlarm(app);
            KeepAliveManager.schedulePersistedWakeJob(app, false);
        } else {
            BlackBox.noteImportant("System wake broadcast (" + shortAct + "): re-arming keep-alive & checking recovery");
            KeepAliveManager.startKeepAliveWork(app);
        }

        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            com.kooo.evcam.alarm.CarBtBridgeServer.delayInitialBindForUpgrade(3_000L);
        }
        Recovery.restore(app, isWakeTick ? "wake-alarm" : "wake-" + shortAct.toLowerCase(java.util.Locale.US));
        SnapshotCommands.wakeFromKeepAlive(app);
    }

    /** Backwards-compatible pure action/state gate (non-BT actions). */
    static boolean shouldHandleAction(String action, boolean userExited, boolean autoStartOnBoot) {
        return shouldHandleAction(action, -1, userExited, autoStartOnBoot);
    }

    /** Pure action/state gate unit-tested in {@code CarWakeAlarmReceiverTest}. */
    static boolean shouldHandleAction(String action, int btState, boolean userExited, boolean autoStartOnBoot) {
        if (userExited || !autoStartOnBoot) {
            return false;
        }
        return isRecognizedTrigger(action, btState);
    }

    static boolean isRecognizedTrigger(String action, int btState) {
        if (action == null) {
            return false;
        }
        if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            return btState == BluetoothAdapter.STATE_ON;
        }
        return Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_USER_UNLOCKED.equals(action)
                || ACTION_QUICKBOOT_POWERON.equals(action)
                || ACTION_HTC_QUICKBOOT.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || Intent.ACTION_MEDIA_MOUNTED.equals(action)
                || ACTION_WAKE_TICK.equals(action);
    }
}
