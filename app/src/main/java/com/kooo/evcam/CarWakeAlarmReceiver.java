/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.kooo.evcam.alarm.SnapshotCommands;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.recovery.Recovery;

/**
 * Cold-reboot &amp; non-wakeup {@code AlarmManager.ELAPSED_REALTIME} recovery receiver.
 *
 * <p>On Zeekr 7X, the head unit performs an automatic overnight cold reboot (~03:00 AM).
 * If the app is killed as an empty background process during that dark boot, Android/Zeekr OS
 * can defer {@code WorkManager}'s periodic {@link KeepAliveWorker} for hours until a user opens
 * an Activity or Bluetooth connects. Pairing {@code BOOT_COMPLETED} with a non-wakeup
 * {@code ELAPSED_REALTIME} alarm (zero wakeups during deep sleep; delivered immediately once the
 * CPU wakes for ANY driver) ensures automations, dashcam recovery, and {@code ntfy} come online
 * automatically even when another family member drives without the owner's Bluetooth phone.</p>
 */
public final class CarWakeAlarmReceiver extends BroadcastReceiver {

    public static final String ACTION_WAKE_TICK = "io.github.dts88.zeekrshortcut.ACTION_WAKE_TICK";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        Context app = context.getApplicationContext();
        String action = intent.getAction();
        boolean exited = UserExit.isExited(app);
        boolean autoStart = new AppConfig(app).isAutoStartOnBoot();
        if (!shouldHandleAction(action, exited, autoStart)) {
            if (exited || !autoStart) {
                KeepAliveManager.stopKeepAliveWork(app);
            }
            return;
        }

        boolean isBootOrUpgrade = Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);
        BlackBox.attach(app, isBootOrUpgrade ? "BootReceiver" : "WakeAlarm");
        if (isBootOrUpgrade) {
            BlackBox.noteImportant("开机/更新广播：重新登记定时保活与非唤醒闹钟");
            KeepAliveManager.startKeepAliveWork(app);
        } else {
            BlackBox.note("非唤醒闹钟：检查车机苏醒与核心恢复");
            KeepAliveManager.scheduleWakeAlarm(app);
        }

        Recovery.restore(app, isBootOrUpgrade ? "boot-receiver" : "wake-alarm");
        SnapshotCommands.wakeFromKeepAlive(app);
    }

    /** Pure action/state gate unit-tested in {@code CarWakeAlarmReceiverTest}. */
    static boolean shouldHandleAction(String action, boolean userExited, boolean autoStartOnBoot) {
        if (userExited || !autoStartOnBoot || action == null) {
            return false;
        }
        return Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                || ACTION_WAKE_TICK.equals(action);
    }
}
