/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Context;

import com.kooo.evcam.alarm.SnapshotCommands;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.recovery.Recovery;

/**
 * Lightweight persisted {@link JobService} surviving Zeekr 7X overnight cold reboots.
 *
 * <p>On Zeekr 7X's App Lab container, {@code BOOT_COMPLETED} is blocked and {@code WorkManager}'s
 * periodic worker can be deferred for hours after an overnight cold reboot (~03:00 AM). Scheduling
 * a persisted {@code NETWORK_TYPE_ANY} {@link android.app.job.JobInfo} causes Android's
 * {@code JobScheduler} to wake this app as soon as the car's eSIM/network comes online after boot,
 * for any driver (even without the owner's Bluetooth phone), with zero overnight 12V wakeups.</p>
 */
public final class KeepAliveJobService extends JobService {

    private static final String TAG = "KeepAliveJobService";

    @Override
    public boolean onStartJob(JobParameters params) {
        Context app = getApplicationContext();
        BlackBox.attach(app, "PersistedJob");
        if (UserExit.blocks(app, "KeepAliveJobService")
                || !new AppConfig(app).isAutoStartOnBoot()) {
            KeepAliveManager.stopKeepAliveWork(app);
            return false;
        }
        AppLog.d(TAG, "Persisted wake job triggered");
        BlackBox.noteImportant("Persisted wake job triggered: re-arming keep-alive & checking recovery");
        KeepAliveManager.startKeepAliveWork(app);
        KeepAliveManager.schedulePersistedWakeJob(app, true);
        Recovery.restore(app, "persisted-job");
        SnapshotCommands.wakeFromKeepAlive(app);
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
