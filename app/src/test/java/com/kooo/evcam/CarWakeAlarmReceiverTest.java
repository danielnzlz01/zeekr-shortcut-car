/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.bluetooth.BluetoothAdapter;
import android.content.Intent;

import org.junit.Test;

public class CarWakeAlarmReceiverTest {

    @Test
    public void handlesBootAndWakeTickOnlyWhenAutoStartEnabledAndNotExited() {
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_BOOT_COMPLETED, false, true));
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_LOCKED_BOOT_COMPLETED, false, true));
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_USER_UNLOCKED, false, true));
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(CarWakeAlarmReceiver.ACTION_QUICKBOOT_POWERON, false, true));
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(CarWakeAlarmReceiver.ACTION_HTC_QUICKBOOT, false, true));
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_MY_PACKAGE_REPLACED, false, true));
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_MEDIA_MOUNTED, false, true));
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(CarWakeAlarmReceiver.ACTION_WAKE_TICK, false, true));

        // Bluetooth adapter state transitions: only STATE_ON triggers startup wake
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(
                BluetoothAdapter.ACTION_STATE_CHANGED, BluetoothAdapter.STATE_ON, false, true));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(
                BluetoothAdapter.ACTION_STATE_CHANGED, BluetoothAdapter.STATE_OFF, false, true));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(
                BluetoothAdapter.ACTION_STATE_CHANGED, BluetoothAdapter.STATE_TURNING_ON, false, true));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(
                BluetoothAdapter.ACTION_STATE_CHANGED, BluetoothAdapter.STATE_ON, true, true));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(
                BluetoothAdapter.ACTION_STATE_CHANGED, BluetoothAdapter.STATE_ON, false, false));

        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_BOOT_COMPLETED, true, true));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_BOOT_COMPLETED, false, false));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_MEDIA_MOUNTED, true, true));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_USER_UNLOCKED, false, false));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(CarWakeAlarmReceiver.ACTION_WAKE_TICK, true, true));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(CarWakeAlarmReceiver.ACTION_WAKE_TICK, false, false));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction("android.intent.action.AIRPLANE_MODE", false, true));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(null, false, true));
    }
}
