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
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.util.concurrent.TimeUnit;

/**
 * 保活管理器
 * 管理 WorkManager 定时保活任务 + 非唤醒 ELAPSED_REALTIME 闹钟（车机凌晨冷重启后防 WorkManager 冻结）
 */
public class KeepAliveManager {
    private static final String TAG = "KeepAliveManager";
    private static final String KEEP_ALIVE_WORK_NAME = "keep_alive_work";
    private static final int WAKE_ALARM_REQ_CODE = 4251;
    static final long WAKE_ALARM_INTERVAL_MS = 15L * 60_000L;

    /**
     * 启动定时保活任务
     * 每15分钟执行一次（Android WorkManager 最小间隔），并配合非唤醒闹钟防止冷重启后任务挂起。
     */
    public static void startKeepAliveWork(Context context) {
        if (!new AppConfig(context).isAutoStartOnBoot()) {
            // 保活关着：不登记，已经登记的也取消（规格 §6：关 = 被杀了不回来）
            stopKeepAliveWork(context);
            return;
        }
        AppLog.d(TAG, "启动定时保活任务（每15分钟）");

        // 创建周期性任务请求
        PeriodicWorkRequest keepAliveWork = new PeriodicWorkRequest.Builder(
                KeepAliveWorker.class,
                15, // 最小间隔15分钟
                TimeUnit.MINUTES
        ).build();

        // 使用 KEEP 策略：如果已存在，保持现有任务
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                KEEP_ALIVE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                keepAliveWork
        );
        scheduleWakeAlarm(context);

        AppLog.d(TAG, "定时保活任务已启动");
    }

    /**
     * Arms a non-wakeup ({@link AlarmManager#ELAPSED_REALTIME}) 15-minute alarm: never wakes a
     * sleeping car overnight (zero 12V drain), but fires promptly once the CPU wakes for any driver
     * even if Zeekr OS deferred WorkManager after an overnight 03:00 AM cold reboot.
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
     * 停止定时保活任务
     */
    public static void stopKeepAliveWork(Context context) {
        AppLog.d(TAG, "停止定时保活任务");
        WorkManager.getInstance(context).cancelUniqueWork(KEEP_ALIVE_WORK_NAME);
        cancelWakeAlarm(context);
    }
}
