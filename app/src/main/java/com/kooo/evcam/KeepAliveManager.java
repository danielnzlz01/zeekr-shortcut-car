/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * Portions Copyright (C) suyunkai and the EVCam contributors - https://github.com/suyunkai/EVCam
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.util.concurrent.TimeUnit;

/**
 * Keep-alive manager coordinating:
 * <ul>
 *   <li>15-minute {@code WorkManager} periodic {@link KeepAliveWorker}</li>
 *   <li>Non-wakeup {@link AlarmManager#ELAPSED_REALTIME} 15-minute alarm ({@link CarWakeAlarmReceiver})</li>
 *   <li>Persisted {@code NETWORK_TYPE_ANY} {@link KeepAliveJobService} that survives overnight
 *       cold reboots and wakes the process as soon as eSIM/network comes up for any driver</li>
 * </ul>
 */
public class KeepAliveManager {
    private static final String TAG = "KeepAliveManager";
    private static final String KEEP_ALIVE_WORK_NAME = "keep_alive_work";
    private static final int WAKE_ALARM_REQ_CODE = 4251;
    private static final int PERSISTED_JOB_ID = 4252;
    static final long WAKE_ALARM_INTERVAL_MS = 15L * 60_000L;
    static final long PERSISTED_JOB_MIN_LATENCY_MS = 20L * 60_000L;

    /**
     * Starts periodic WorkManager keep-alive, non-wakeup ELAPSED_REALTIME alarm, and persisted
     * network wake job whenever Auto-start on boot is enabled and UserExit is not active.
     */
    public static void startKeepAliveWork(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (UserExit.isExited(app) || !new AppConfig(app).isAutoStartOnBoot()) {
            // Auto-start off or user exited: cancel all keep-alive hooks
            stopKeepAliveWork(app);
            return;
        }
        AppLog.d(TAG, "Starting keep-alive work (15 min periodic + non-wakeup alarm + persisted job)");

        try {
            PeriodicWorkRequest keepAliveWork = new PeriodicWorkRequest.Builder(
                    KeepAliveWorker.class,
                    15,
                    TimeUnit.MINUTES
            ).build();

            WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                    KEEP_ALIVE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    keepAliveWork
            );
        } catch (Throwable ignored) {
            // Gracefully ignored in JVM tests or restricted environments
        }
        scheduleWakeAlarm(app);
        schedulePersistedWakeJob(app, false);
    }

    /**
     * Arms a non-wakeup ({@link AlarmManager#ELAPSED_REALTIME}) 15-minute alarm: never wakes a
     * sleeping car overnight (zero 12V drain), but fires promptly once the CPU wakes for any driver
     * even if Zeekr OS deferred WorkManager.
     */
    public static void scheduleWakeAlarm(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (UserExit.isExited(app) || !new AppConfig(app).isAutoStartOnBoot()) {
            cancelWakeAlarm(app);
            return;
        }
        try {
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = wakeAlarmPendingIntent(app);
            long triggerAt = SystemClock.elapsedRealtime() + WAKE_ALARM_INTERVAL_MS;
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME, triggerAt, pi);
        } catch (Throwable ignored) {
            // Gracefully ignored in JVM tests or restricted environments
        }
    }

    /**
     * Schedules a persisted {@code NETWORK_TYPE_ANY} {@link JobInfo} that survives overnight cold
     * reboots in Android's {@code JobScheduler}. Uses {@link #PERSISTED_JOB_MIN_LATENCY_MS} so it
     * stays quiet while already running, yet fires promptly after a cold reboot as soon as the
     * head unit's eSIM comes online for any driver.
     */
    public static void schedulePersistedWakeJob(Context context, boolean replaceExisting) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (UserExit.isExited(app) || !new AppConfig(app).isAutoStartOnBoot()) {
            cancelPersistedWakeJob(app);
            return;
        }
        try {
            JobScheduler js = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            if (!replaceExisting && js.getPendingJob(PERSISTED_JOB_ID) != null) {
                return;
            }
            ComponentName cn = new ComponentName(app, KeepAliveJobService.class);
            JobInfo job = new JobInfo.Builder(PERSISTED_JOB_ID, cn)
                    .setPersisted(true)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(PERSISTED_JOB_MIN_LATENCY_MS)
                    .build();
            js.schedule(job);
        } catch (Throwable ignored) {
            // Gracefully ignored in JVM tests or restricted environments
        }
    }

    public static void cancelPersistedWakeJob(Context context) {
        if (context == null) return;
        try {
            Context app = context.getApplicationContext();
            JobScheduler js = (JobScheduler) app.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) {
                js.cancel(PERSISTED_JOB_ID);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void cancelWakeAlarm(Context context) {
        if (context == null) return;
        try {
            Context app = context.getApplicationContext();
            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.cancel(wakeAlarmPendingIntent(app));
            }
        } catch (Throwable ignored) {
        }
    }

    private static PendingIntent wakeAlarmPendingIntent(Context app) {
        Intent i = new Intent(app, CarWakeAlarmReceiver.class);
        i.setAction(CarWakeAlarmReceiver.ACTION_WAKE_TICK);
        return PendingIntent.getBroadcast(
                app,
                WAKE_ALARM_REQ_CODE,
                i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    /**
     * Stops all keep-alive hooks (WorkManager, wake alarm, and persisted JobScheduler job).
     */
    public static void stopKeepAliveWork(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        AppLog.d(TAG, "Stopping keep-alive work");
        try {
            WorkManager.getInstance(app).cancelUniqueWork(KEEP_ALIVE_WORK_NAME);
        } catch (Throwable ignored) {
        }
        cancelWakeAlarm(app);
        cancelPersistedWakeJob(app);
    }
}
