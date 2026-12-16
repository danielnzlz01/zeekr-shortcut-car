/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * Portions Copyright (C) suyunkai and the EVCam contributors - https://github.com/suyunkai/EVCam
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

/**
 * 定时保活任务
 * 每15分钟执行一次，确保应用进程保持活跃
 */
public class KeepAliveWorker extends Worker {
    private static final String TAG = "KeepAliveWorker";

    public KeepAliveWorker(@NonNull Context context, @NonNull WorkerParameters workerParams) {
        super(context, workerParams);
    }

    @NonNull
    @Override
    public Result doWork() {
        AppLog.d(TAG, "Periodic keep-alive worker running");
        com.kooo.evcam.blackbox.BlackBox.attach(getApplicationContext(), "WorkManager");
        com.kooo.evcam.blackbox.BlackBox.noteImportant("Keep-alive worker ran");
        if (UserExit.blocks(getApplicationContext(), "KeepAliveWorker")
                || !new AppConfig(getApplicationContext()).isAutoStartOnBoot()) {
            KeepAliveManager.stopKeepAliveWork(getApplicationContext());
            return Result.success();
        }
        AppLog.d(TAG, "Keep-alive process active");
        com.kooo.evcam.recovery.Recovery.restore(getApplicationContext(), "keep-alive-task");
        // Fork: keep non-wakeup ELAPSED_REALTIME alarm & persisted wake job armed alongside WorkManager
        KeepAliveManager.scheduleWakeAlarm(getApplicationContext());
        KeepAliveManager.schedulePersistedWakeJob(getApplicationContext(), false);
        // Fork: also reconcile ScreenState/Telemetry and nudge ntfy command stream for non-BT drives
        com.kooo.evcam.alarm.SnapshotCommands.wakeFromKeepAlive(getApplicationContext());
        return Result.success();
    }
}
