/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.alarm;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.kooo.evcam.AppConfig;
import com.kooo.evcam.KeepAliveManager;
import com.kooo.evcam.UserExit;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.recovery.Recovery;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.telemetry.Telemetry;

/**
 * Lightweight system receiver for {@link BluetoothDevice#ACTION_ACL_CONNECTED}:
 * wakes the head-unit process on phone Bluetooth connect after deep sleep or cold reboot,
 * re-arms keep-alive hooks for future non-BT drives, reconciles {@link ScreenState}/{@link Telemetry},
 * and ensures {@link SnapshotCommands} opens its {@code ntfy} command stream promptly.
 */
public final class CarBtWakeReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        Context app = context.getApplicationContext();
        String action = intent.getAction();
        boolean exited = UserExit.blocks(app, "CarBtWakeReceiver");
        if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action) && !exited) {
            BlackBox.attach(app, "BtWake");
            if (new AppConfig(app).isAutoStartOnBoot()) {
                KeepAliveManager.startKeepAliveWork(app);
            }
            try {
                ScreenState.refresh();
            } catch (RuntimeException ignored) {
            }
            Recovery.restore(app, "bt-wake");
            com.kooo.evcam.hudnav.HudMirror.onBluetoothConnected(app);
        }
        boolean ready = AlertStore.of(app).ready();
        if (!shouldWakeOnBluetoothConnect(action, exited, ready)) {
            return;
        }
        BlackBox.note("Remote bridge: Bluetooth ACL connected, waking command channel");
        SnapshotCommands.wakeFromBluetooth(app);
        try {
            Telemetry.get().reconcileNow(false, () -> SnapshotCommands.wakeFromBluetooth(app));
        } catch (RuntimeException ignored) {
        }
    }

    static boolean shouldWakeOnBluetoothConnect(String action, boolean userExited, boolean ntfyReady) {
        return BluetoothDevice.ACTION_ACL_CONNECTED.equals(action) && !userExited && ntfyReady;
    }
}
