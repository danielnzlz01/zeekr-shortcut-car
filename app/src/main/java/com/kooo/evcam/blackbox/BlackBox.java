/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.blackbox;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import com.kooo.evcam.AppLog;
import com.kooo.evcam.StorageHelper;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 黑匣子：把「我们请求了什么」和「实际发生了什么」成对记下来。
 *
 * <h3>为什么需要它</h3>
 *
 * <p>启动、保活、退出这一块是好几轮改动叠出来的，而它到底有没有生效，<b>代码上看不出来</b>：
 * 应用能做的只是发出请求（起服务、拿唤醒锁、注册广播、申请权限），至于这台车机的 ROM
 * 是照做、是悄悄忽略、还是明着拒绝，只有实测知道。已经栽过一次：看到 {@code START_STICKY}
 * 就以为服务会被拉起来，漏了「那是个普通后台服务」这一层。</p>
 *
 * <p>所以这里<b>只记录，不判断，也不做任何动作</b>。攒够一段时间的时间线之后，
 * 「哪些是系统真的听了、哪些是它装没听见」自己就浮出来了。</p>
 *
 * <h3>每一行都自带三个时间</h3>
 *
 * <pre>
 *   09-20 14:32:07.412  up=1832s  slept=417s  pid=12841  service CameraForegroundService onCreate
 * </pre>
 *
 * <ul>
 *   <li>{@code up} —— 开机以来的<b>清醒</b>时长（{@code uptimeMillis}，不含深度睡眠）；</li>
 *   <li>{@code slept} —— 开机以来<b>深度睡眠</b>的累计时长（{@code elapsedRealtime} 减 {@code uptimeMillis}）。
 *       停一夜之后这个数涨了多少，就是车机真正睡了多久 —— 「防止休眠有没有用」直接看它；</li>
 *   <li>{@code pid} —— 进程号。换了号就是换了一条命，中间那段空白就是「我们不在」。</li>
 * </ul>
 *
 * <h3>高频广播只数不记</h3>
 *
 * <p>{@code BATTERY_CHANGED} 这种在车上可能几秒一次，全记下来会把文件刷爆。所以
 * {@link #count} 的做法是：<b>第一次立刻记</b>（「它到底会不会来」这个问题，第一次就回答完了），
 * 之后只累加，每隔一段时间汇总一行。</p>
 *
 * <p>文件在应用私有目录的 {@code blackbox/} 下，重启还在，诊断报告会带上。</p>
 *
 * <p>U 盘上另存一份（{@link #USB_FILE}，和导出的诊断报告同一个文件夹，{@link StorageHelper#usbLogDir}；项目所有者 2026-11-15）：
 * App Lab 丢了、应用重装以后，私有目录那一份没了，U 盘上的还在；诊断报告里比私有目录那一份更早的时间线从它取（{@link #exportUsbBefore}）。
 * 写 U 盘在自己的线程上，盘慢、盘不在都不耽误私有目录那一份。</p>
 */
public final class BlackBox {

    private static final String TAG = "BlackBox";
    private static final String DIR = "blackbox";
    private static final String FILE = "events.log";
    private static final String OLD_FILE = "events.1.log";
    /** U 盘上那一份（{@link StorageHelper#usbLogDir}）。 */
    static final String USB_FILE = "blackbox.log";
    private static final String USB_OLD_FILE = "blackbox.1.log";
    /** U 盘上那一份超过这么大就轮换，只留上一份。 */
    private static final long USB_FILE_LIMIT_BYTES = 2L * 1024L * 1024L;

    /** 超过这么大就轮换，只留上一份。 */
    private static final long FILE_LIMIT_BYTES = 512L * 1024L;

    /** 计数类事件多久汇总一行。 */
    private static final long COUNT_FLUSH_MS = 5 * 60 * 1000L;

    /** 还没拿到 Context 时先攒在内存里的上限。 */
    private static final int PENDING_LIMIT = 200;

    private static final Object LOCK = new Object();
    /** 写盘只在这条线程上：别的线程记一行只是入队（以前每条要紧事件都在调用线程上 fsync）。 */
    private static final HandlerThread THREAD = new HandlerThread("blackbox");
    private static final Handler BOX;
    /** 写 U 盘那一份只在这条线程上：U 盘写得慢、掉了，都不耽误私有目录那一份。 */
    private static final HandlerThread USB_THREAD = new HandlerThread("blackbox-usb");
    private static final Handler USB;

    static {
        THREAD.start();
        BOX = new Handler(THREAD.getLooper());
        USB_THREAD.start();
        USB = new Handler(USB_THREAD.getLooper());
    }

    /** U 盘不在、写不进时少写了几行（只在 U 盘线程上动）：接上时先记一句。 */
    private static int usbMissed;
    /** 写 U 盘正在出错（只在 U 盘线程上动）：一阵只往日志里报一次。 */
    private static boolean usbFailing;
    private static final List<String> PENDING = new ArrayList<>();
    private static final Map<String, int[]> COUNTS = new LinkedHashMap<>();

    private static volatile Context appContext;
    private static volatile boolean started;
    private static long lastCountFlushMs;
    /** 进程起来的时刻（开机起算，含深睡），拉起者那一行用来算「多久之后才知道是谁」。 */
    private static long startedAtMs;
    /** 真正的拉起者记过了没。 */
    private static volatile boolean starterNoted;
    /** 这个进程是不是车机重启后第一次运行（{@link #noteBootIfNew} 查出来的，进程内不变）。 */
    private static volatile boolean rebootedSinceLastRun;

    private BlackBox() {
    }

    // ================================================================= 接上

    /**
     * 进程里<b>最早跑到的那个组件</b>调用，记下「这一条命是被谁开的」。
     *
     * <p>这一行最值钱：它直接回答「退出之后还有什么会把我们拉起来」。
     * 重复调用无害，只有第一次算数。</p>
     *
     * @param starter 谁在调用，例如 {@code "ContentProvider"}、{@code "Service:CameraForegroundService"}、
     *                {@code "Receiver:android.bluetooth.device.action.ACL_CONNECTED"}
     */
    public static void attach(Context context, String starter) {
        if (context == null) {
            return;
        }
        boolean first;
        synchronized (LOCK) {
            first = !started;
            if (first) {
                started = true;
            }
            if (appContext == null) {
                appContext = context.getApplicationContext();
            }
        }
        if (!first) {
            noteStarterIfInformative(starter);
            return;
        }
        startedAtMs = SystemClock.elapsedRealtime();
        noteImportant("==== Process started, starter: " + starter + " ====");
        noteBootIfNew(appContext, starter);
        final Context app = appContext;
        BOX.post(() -> {
            noteVersionIfNew(app);
            noteImportant("Switches: " + describeSwitches(app));
            appendPreviousExits();
        });
    }

    private static void noteStarterIfInformative(String starter) {
        if (starterNoted || starter == null) {
            return;
        }
        boolean informative = starter.equals("WorkManager")
                || starter.equals("WakeAlarm")
                || starter.equals("PersistedJob")
                || starter.equals("BtWake")
                || starter.startsWith("BootReceiver")
                || starter.startsWith("Activity:");
        if (!informative) {
            return;
        }
        starterNoted = true;
        noteImportant("Launched by: " + starter + " (+"
                + (SystemClock.elapsedRealtime() - startedAtMs) + " ms after process start)");
    }

    public static boolean rebootedSinceLastRun() {
        return rebootedSinceLastRun;
    }

    public static String describeSwitches(Context context) {
        if (context == null) {
            return "(no context)";
        }
        try {
            com.kooo.evcam.AppConfig c = new com.kooo.evcam.AppConfig(context);
            return "autoStartOnBoot=" + onOff(c.isAutoStartOnBoot())
                    + " autoRecord=" + onOff(c.isAutoStartRecording())
                    + " screenOffWakeRec=" + onOff(c.isScreenOffRecordingEnabled())
                    + (c.isScreenOffRecordingStoredOn() && !c.isScreenOffRecordingEnabled()
                            ? "(stored_on_dev_locked)" : "")
                    + (c.isScreenOffRecordingEnabled() ? "(max_" + c.getScreenOffWakeMinutes() + "m)" : "")
                    + " screenOffKeepRec=" + onOff(c.isScreenOffKeepRecording())
                    + " superMirror=" + onOff(c.isRearViewEnabled())
                    + " mirrorBtnMode=" + onOff(c.isRearViewButtonMode())
                    + " sideView=" + onOff(c.isSideViewEnabled())
                    + " floatingBtn=" + onOff(c.isRecordingFloatingEnabled())
                    + " sentryAlerts=" + sentryAlerts(context);
        } catch (Throwable t) {
            return "(failed to read switches: " + t + ")";
        }
    }

    private static String onOff(boolean on) {
        return on ? "ON" : "OFF";
    }

    private static String sentryAlerts(Context context) {
        com.kooo.evcam.alarm.AlertStore alerts = com.kooo.evcam.alarm.AlertStore.of(context);
        if (!alerts.isOn()) {
            return "OFF";
        }
        return alerts.service() + (alerts.picture() ? "(photo)" : "") + (alerts.ready() ? "" : "(unconfigured)");
    }

    public static String afterScreenOff() {
        long ms = com.kooo.evcam.screen.ScreenState.darkForMs();
        if (ms < 0) {
            return "";
        }
        long off = com.kooo.evcam.screen.ScreenState.androidOffForMs();
        return ", screenOff +" + ms + "ms" + (off < 0 ? "" : ", androidOff +" + off + "ms");
    }

    public static boolean isAttached() {
        return appContext != null;
    }

    // ================================================================= Note

    public static void note(String event) {
        write(event, false);
    }

    public static void noteImportant(String event) {
        write(event, true);
    }

    public static void count(String kind) {
        boolean firstTime;
        synchronized (LOCK) {
            int[] slot = COUNTS.get(kind);
            if (slot == null) {
                slot = new int[]{0};
                COUNTS.put(kind, slot);
                firstTime = true;
            } else {
                firstTime = false;
            }
            slot[0]++;
        }
        if (firstTime) {
            note("First seen: " + kind);
        }
        flushCountsIfDue();
    }

    public static void flushCountsIfDue() {
        long now = SystemClock.elapsedRealtime();
        StringBuilder line = null;
        synchronized (LOCK) {
            if (COUNTS.isEmpty() || now - lastCountFlushMs < COUNT_FLUSH_MS) {
                return;
            }
            lastCountFlushMs = now;
            line = new StringBuilder("Event counts:");
            for (Map.Entry<String, int[]> entry : COUNTS.entrySet()) {
                line.append(' ').append(shortAction(entry.getKey()))
                        .append('=').append(entry.getValue()[0]);
            }
            COUNTS.clear();
        }
        note(line.toString());
    }

    // ================================================================= 写

    private static void write(String event, boolean sync) {
        // 时间戳在调用线程上取（记的是事发的时刻），写盘排到黑匣子线程上
        final String line = stamp() + "  " + event;
        BOX.post(() -> writeNow(line, sync));
    }

    /**
     * 等黑匣子线程把已经排队的都写完，最多等 {@code timeoutMs}。
     *
     * <p>只给退出（紧接着 {@code System.exit}）、崩溃处理器和导出报告用；别处不该等。U 盘那一份接着等，两份合起来不超过 {@code timeoutMs}。</p>
     */
    public static void flush(long timeoutMs) {
        Looper here = Looper.myLooper();
        if (here == THREAD.getLooper() || here == USB_THREAD.getLooper()) {
            return;
        }
        long deadline = SystemClock.uptimeMillis() + timeoutMs;
        drain(BOX, deadline);
        drain(USB, deadline);
    }

    /** 等这条线程把已经排队的做完，最晚到 {@code deadline}（uptime）。 */
    private static void drain(Handler handler, long deadline) {
        long left = deadline - SystemClock.uptimeMillis();
        if (left <= 0) {
            return;
        }
        CountDownLatch done = new CountDownLatch(1);
        handler.post(done::countDown);
        try {
            done.await(left, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void writeNow(String line, boolean sync) {
        Context context = appContext;
        if (context == null) {
            synchronized (LOCK) {
                if (PENDING.size() < PENDING_LIMIT) {
                    PENDING.add(line);
                }
            }
            return;
        }
        List<String> batch = null;
        synchronized (LOCK) {
            if (!PENDING.isEmpty()) {
                batch = new ArrayList<>(PENDING);
                PENDING.clear();
            }
        }
        try {
            File file = fileIn(context);
            rotateIfBig(file, OLD_FILE, FILE_LIMIT_BYTES);
            synchronized (LOCK) {
                try (FileOutputStream out = new FileOutputStream(file, true);
                     Writer writer = new OutputStreamWriter(out, StandardCharsets.UTF_8)) {
                    if (batch != null) {
                        for (String pending : batch) {
                            writer.write(pending);
                            writer.write('\n');
                        }
                    }
                    writer.write(line);
                    writer.write('\n');
                    writer.flush();
                    if (sync) {
                        out.getFD().sync();
                    }
                }
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "Failed writing BlackBox: " + t);
        }
        List<String> lines = batch != null ? batch : new ArrayList<>(1);
        lines.add(line);
        USB.post(() -> writeUsb(lines, sync));
    }

    private static void writeUsb(List<String> lines, boolean sync) {
        Context context = appContext;
        File dir = context == null ? null : StorageHelper.usbLogDir(context);
        if (dir == null) {
            usbMissed += lines.size();
            return;
        }
        try {
            File file = new File(dir, USB_FILE);
            rotateIfBig(file, USB_OLD_FILE, USB_FILE_LIMIT_BYTES);
            try (FileOutputStream out = new FileOutputStream(file, true);
                 Writer writer = new OutputStreamWriter(out, StandardCharsets.UTF_8)) {
                if (usbMissed > 0) {
                    writer.write(stamp() + "  (USB log resumed here: missed " + usbMissed
                            + " line(s) while USB was absent or unwritable; private log has them)\n");
                }
                for (String each : lines) {
                    writer.write(each);
                    writer.write('\n');
                }
                writer.flush();
                if (sync) {
                    out.getFD().sync();
                }
            }
            usbMissed = 0;
            usbFailing = false;
        } catch (Throwable t) {
            usbMissed += lines.size();
            if (!usbFailing) {
                usbFailing = true;
                AppLog.w(TAG, "Failed writing USB BlackBox: " + t);
            }
        }
    }

    private static File fileIn(Context context) {
        File dir = new File(context.getFilesDir(), DIR);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return new File(dir, FILE);
    }

    private static void rotateIfBig(File file, String oldName, long limitBytes) {
        try {
            if (file.length() < limitBytes) {
                return;
            }
            File old = new File(file.getParentFile(), oldName);
            if (old.exists() && !old.delete()) {
                return;
            }
            if (!file.renameTo(old)) {
                AppLog.w(TAG, "BlackBox rotation failed, continuing with original file");
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "BlackBox rotation error: " + t);
        }
    }

    // ================================================================= Previous exits

    private static void appendPreviousExits() {
        Context context = appContext;
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return;
        }
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                return;
            }
            List<ApplicationExitInfo> exits =
                    am.getHistoricalProcessExitReasons(context.getPackageName(), 0, 5);
            if (exits == null || exits.isEmpty()) {
                note("(system has no recorded previous process exits)");
                return;
            }
            noteNewestAnrTrace(context, exits);
            SharedPreferences seen = context.getSharedPreferences(SEEN_PREFS, Context.MODE_PRIVATE);
            long lastSeen = seen.getLong(KEY_LAST_EXIT, 0L);
            long newest = lastSeen;
            for (ApplicationExitInfo exit : exits) {
                if (exit.getTimestamp() <= lastSeen) {
                    continue;
                }
                newest = Math.max(newest, exit.getTimestamp());
                note("Previous exit: " + wallClock(exit.getTimestamp())
                        + " pid=" + exit.getPid()
                        + " reason=" + reasonName(exit.getReason())
                        + " status=" + exit.getStatus()
                        + " importance=" + exit.getImportance()
                        + (exit.getDescription() != null ? " (" + exit.getDescription() + ")" : ""));
            }
            if (newest > lastSeen) {
                seen.edit().putLong(KEY_LAST_EXIT, newest).apply();
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "Failed reading historical exit reasons: " + t);
        }
    }

    private static final String KEY_BOOT_WALL = "boot_wall_ms";
    private static final String KEY_BOOT_ELAPSED = "boot_elapsed_ms";
    private static final long SAME_BOOT_SLACK_MS = 5 * 60 * 1000L;

    private static void noteBootIfNew(Context context, String starter) {
        try {
            long elapsed = SystemClock.elapsedRealtime();
            long bootWall = System.currentTimeMillis() - elapsed;
            SharedPreferences seen = context.getSharedPreferences(SEEN_PREFS, Context.MODE_PRIVATE);
            long lastWall = seen.getLong(KEY_BOOT_WALL, 0L);
            long lastElapsed = seen.getLong(KEY_BOOT_ELAPSED, 0L);
            boolean first = lastWall == 0L;
            boolean rebooted = !first && (elapsed < lastElapsed
                    || Math.abs(bootWall - lastWall) > SAME_BOOT_SLACK_MS);
            seen.edit().putLong(KEY_BOOT_WALL, bootWall).putLong(KEY_BOOT_ELAPSED, elapsed).apply();
            if (first) {
                noteImportant("Head unit booted at " + wallClock(bootWall) + " (first record)");
            } else if (rebooted) {
                rebootedSinceLastRun = true;
                noteImportant("Head unit REBOOTED: current boot " + wallClock(bootWall)
                        + " (prev boot " + wallClock(lastWall) + "), first app run "
                        + (elapsed / 60000) + " min after boot, starter=" + starter);
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "noteBootIfNew: " + t);
        }
    }

    private static void noteVersionIfNew(Context context) {
        try {
            android.content.pm.PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            String now = info.versionName;
            SharedPreferences seen = context.getSharedPreferences(SEEN_PREFS, Context.MODE_PRIVATE);
            String last = seen.getString(KEY_LAST_VERSION, null);
            if (now != null && !now.equals(last)) {
                seen.edit().putString(KEY_LAST_VERSION, now).apply();
                noteImportant(last == null ? "Version " + now + " (first record)"
                        : "Version changed: " + last + " -> " + now
                                + " (adjacent SIGNALED exit is expected from upgrade)");
            }
            noteFirstRunOfInstall(seen, info.lastUpdateTime);
        } catch (Throwable t) {
            AppLog.w(TAG, "noteVersionIfNew: " + t);
        }
    }

    private static void noteFirstRunOfInstall(SharedPreferences seen, long installedAt) {
        if (installedAt <= 0 || seen.getLong(KEY_LAST_INSTALL, 0L) == installedAt) {
            return;
        }
        seen.edit().putLong(KEY_LAST_INSTALL, installedAt).apply();
        long startedWall = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - startedAtMs);
        noteImportant("First run of install +" + String.format(Locale.US, "%.1f", (startedWall - installedAt) / 1000f)
                + "s after install (installed " + wallClock(installedAt) + ")");
    }

    private static final String KEY_LAST_VERSION = "last_version";
    private static final String KEY_LAST_INSTALL = "last_install_ts";
    private static final String SEEN_PREFS = "blackbox_seen";
    private static final String KEY_LAST_ANR = "last_anr_ts";
    private static final String KEY_LAST_EXIT = "last_exit_ts";
    private static final int ANR_FRAMES = 25;

    private static void noteNewestAnrTrace(Context context, List<ApplicationExitInfo> exits) {
        ApplicationExitInfo anr = null;
        for (ApplicationExitInfo exit : exits) {
            if (exit.getReason() == ApplicationExitInfo.REASON_ANR) {
                anr = exit;
                break;
            }
        }
        if (anr == null) {
            return;
        }
        SharedPreferences seen = context.getSharedPreferences(SEEN_PREFS, Context.MODE_PRIVATE);
        if (seen.getLong(KEY_LAST_ANR, 0L) >= anr.getTimestamp()) {
            return;
        }
        seen.edit().putLong(KEY_LAST_ANR, anr.getTimestamp()).apply();

        List<String> frames = mainThreadOf(anr);
        noteImportant("ANR trace: " + wallClock(anr.getTimestamp()) + " pid=" + anr.getPid()
                + (frames.isEmpty() ? ", no main thread trace available" : ", main thread:"));
        for (String frame : frames) {
            note("ANR main | " + frame);
        }
    }

    private static List<String> mainThreadOf(ApplicationExitInfo anr) {
        List<String> out = new ArrayList<>();
        try (InputStream in = anr.getTraceInputStream()) {
            if (in == null) {
                return out;
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            boolean inMain = false;
            String line;
            while ((line = reader.readLine()) != null) {
                if (!inMain) {
                    if (line.startsWith("\"main\"")) {
                        inMain = true;
                        out.add(line.trim());
                    }
                    continue;
                }
                if (line.trim().isEmpty()) {
                    break;
                }
                out.add(line.trim());
                if (out.size() >= ANR_FRAMES) {
                    break;
                }
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "Failed reading ANR trace: " + t);
        }
        return out;
    }

    private static String reasonName(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_ANR: return "ANR";
            case ApplicationExitInfo.REASON_CRASH: return "CRASH";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVE";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "DEPENDENCY_DIED";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "EXCESSIVE_RESOURCE_USAGE";
            case ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF(System.exit)";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "INITIALIZATION_FAILURE";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY";
            case ApplicationExitInfo.REASON_OTHER: return "OTHER";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "PERMISSION_CHANGE";
            case ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "USER_REQUESTED";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "USER_STOPPED";
            case ApplicationExitInfo.REASON_UNKNOWN: return "UNKNOWN";
            default: return "reason=" + reason;
        }
    }

    // ================================================================= Export

    public static String export(Context context, int maxChars) {
        if (context == null) {
            return "(no context)\n";
        }
        flush(500);
        StringBuilder sb = new StringBuilder();
        try {
            File dir = new File(context.getFilesDir(), DIR);
            File file = new File(dir, FILE);
            File old = new File(dir, OLD_FILE);
            if (!file.isFile() && !old.isFile()) {
                return "No entries yet.\n";
            }
            String text = tail(joined(readIfThere(old), readIfThere(file)), maxChars);
            sb.append(text);
            if (!text.endsWith("\n")) {
                sb.append('\n');
            }
        } catch (IOException e) {
            sb.append("!! Read failed: ").append(e).append('\n');
        }
        return sb.toString();
    }

    public static String exportUsbBefore(Context context, String shown, int maxChars) {
        File dir = context == null ? null : StorageHelper.usbLogDir(context);
        if (dir == null) {
            return "(none: storage is not USB, or USB drive is not mounted)\n";
        }
        try {
            String usb = joined(readIfThere(new File(dir, USB_OLD_FILE)), readIfThere(new File(dir, USB_FILE)));
            if (usb.isEmpty()) {
                return "(none on USB yet)\n";
            }
            String older = olderPart(usb, shown);
            if (older == null) {
                return "(could not align with private log; showing tail of USB log)\n" + tail(usb, maxChars);
            }
            if (older.isEmpty()) {
                return "(no earlier entries on USB)\n";
            }
            return tail(older, maxChars);
        } catch (IOException e) {
            return "!! Read failed: " + e + "\n";
        }
    }

    static String olderPart(String usb, String shown) {
        String first = firstRecord(shown);
        if (first == null || usb == null) {
            return null;
        }
        if (usb.startsWith(first + "\n")) {
            return "";
        }
        int at = usb.indexOf("\n" + first + "\n");
        return at < 0 ? null : usb.substring(0, at + 1);
    }

    static String firstRecord(String shown) {
        if (shown == null) {
            return null;
        }
        for (String line : shown.split("\n")) {
            if (!line.isEmpty() && !line.startsWith("…")) {
                return line;
            }
        }
        return null;
    }

    private static String readIfThere(File file) throws IOException {
        return file.isFile()
                ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8) : "";
    }

    static String joined(String older, String current) {
        if (older == null || older.isEmpty()) {
            return current == null ? "" : current;
        }
        return (older.endsWith("\n") ? older : older + "\n") + (current == null ? "" : current);
    }

    // ================================================================= Misc

    private static String stamp() {
        long up = SystemClock.uptimeMillis();
        long slept = SystemClock.elapsedRealtime() - up;
        return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date())
                + "  up=" + (up / 1000) + "s"
                + "  slept=" + (slept / 1000) + "s"
                + "  pid=" + Process.myPid();
    }

    private static String wallClock(long millis) {
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date(millis));
    }

    static String tail(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        if (maxChars <= 0 || text.length() <= maxChars) {
            return text;
        }
        int from = text.length() - maxChars;
        int cut = text.indexOf('\n', from);
        String kept = cut < 0 ? text.substring(from) : text.substring(cut + 1);
        return "… (earlier entries in file)\n" + kept;
    }

    /** 广播 action 太长，记短名就够认。 */
    public static String shortAction(String action) {
        if (action == null) {
            return "null";
        }
        int dot = action.lastIndexOf('.');
        return dot >= 0 && dot < action.length() - 1 ? action.substring(dot + 1) : action;
    }
}
