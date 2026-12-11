/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Intent;

import org.junit.Test;

public class CarWakeAlarmReceiverTest {

    @Test
    public void handlesBootAndWakeTickOnlyWhenAutoStartEnabledAndNotExited() {
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_BOOT_COMPLETED, false, true));
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_LOCKED_BOOT_COMPLETED, false, true));
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_MY_PACKAGE_REPLACED, false, true));
        assertTrue(CarWakeAlarmReceiver.shouldHandleAction(CarWakeAlarmReceiver.ACTION_WAKE_TICK, false, true));

        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_BOOT_COMPLETED, true, true));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(Intent.ACTION_BOOT_COMPLETED, false, false));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(CarWakeAlarmReceiver.ACTION_WAKE_TICK, true, true));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(CarWakeAlarmReceiver.ACTION_WAKE_TICK, false, false));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction("android.intent.action.AIRPLANE_MODE", false, true));
        assertFalse(CarWakeAlarmReceiver.shouldHandleAction(null, false, true));
    }
}
