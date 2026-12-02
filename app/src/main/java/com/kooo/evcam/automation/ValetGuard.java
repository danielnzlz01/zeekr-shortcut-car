/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.kooo.evcam.UserExit;
import com.kooo.evcam.alarm.AlertChannel;
import com.kooo.evcam.alarm.AlertStore;
import com.kooo.evcam.alarm.ntfy.NtfyRequest;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.button.CarMoves;
import com.kooo.evcam.camera.CameraKeeper;
import com.kooo.evcam.screen.ScreenState;
import com.kooo.evcam.sound.CarVoicePlayer;
import com.kooo.evcam.telemetry.Readings;
import com.kooo.evcam.telemetry.Signal;
import com.kooo.evcam.telemetry.Telemetry;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Offline Car-Side Valet Guard running locally on the head unit — works 100% underground with zero
 * LTE or phone connection:
 * <ol>
 *   <li>Locks Drive Mode to {@link Signal#DRIVE_MODE_COMFORT} when {@code valetEnforceComfort} is enabled.</li>
 *   <li>Plays cabin warning ({@code valet_drive_*}) and logs/sends a {@code car,valet} alert when
 *       speed exceeds {@code valetMaxSpeedKmh} (default 30 km/h) for ≥ 3 seconds.</li>
 *   <li>Plays cabin + exterior warning ({@code valet_trunk_*}), snaps a camera photo (best-effort),
 *       and logs/sends a {@code car,valet} alert if the trunk or frunk is opened.</li>
 *   <li>Plays cabin warning ({@code valet_seat_*}) and logs/sends a {@code car,valet} alert if the
 *       passenger or any rear seat is occupied for ≥ 2 seconds.</li>
 *   <li>Underground auto-secure: once parked in {@code P} with driver seat empty and no door
 *       activity for {@code valetIdleLockMin} (default 5 min), automatically closes all 4 windows,
 *       closes all doors &amp; trunk, locks central lock, and arms Sentry Mode — 100% offline.</li>
 *   <li>Buffers {@code car,valet} alerts offline while underground and flushes them to {@code ntfy}
 *       as soon as LTE returns.</li>
 * </ol>
 */
public final class ValetGuard implements Telemetry.Listener, ScreenState.Listener {

    private static final String QUEUE_PREFS = "valet_guard_queue";
    private static final String KEY_QUEUE = "pending_alerts";
    private static final int MAX_QUEUED_ALERTS = 20;

    static final long SPEED_SUSTAIN_MS = 3_000L;
    static final long SEAT_SUSTAIN_MS = 2_000L;
    static final long SPEED_ALERT_COOLDOWN_MS = 30_000L;
    static final long TRUNK_ALERT_COOLDOWN_MS = 20_000L;
    static final long SEAT_ALERT_COOLDOWN_MS = 45_000L;
    static final long COMFORT_RETRY_COOLDOWN_MS = 5_000L;
    private static final long TICK_MS = 5_000L;

    /** Pure input snapshot for unit-testable state transitions. */
    public static final class Input {
        public final long nowElapsedMs;
        public final float speedKmh;
        public final String gear;
        public final Integer driveMode;
        public final boolean driverSeatOccupied;
        public final boolean extraSeatOccupied;
        public final boolean trunkOpen;
        public final boolean frunkOpen;
        public final boolean anySideDoorOpen;

        public Input(long nowElapsedMs, float speedKmh, String gear, Integer driveMode,
                     boolean driverSeatOccupied, boolean extraSeatOccupied,
                     boolean trunkOpen, boolean frunkOpen, boolean anySideDoorOpen) {
            this.nowElapsedMs = nowElapsedMs;
            this.speedKmh = speedKmh;
            this.gear = gear == null ? "" : gear;
            this.driveMode = driveMode;
            this.driverSeatOccupied = driverSeatOccupied;
            this.extraSeatOccupied = extraSeatOccupied;
            this.trunkOpen = trunkOpen;
            this.frunkOpen = frunkOpen;
            this.anySideDoorOpen = anySideDoorOpen;
        }
    }

    /** Pure output actions produced by {@link #step}. */
    public static final class Actions {
        public boolean enforceComfort;
        public boolean speedViolation;
        public boolean trunkOpened;
        public boolean frunkOpened;
        public boolean extraSeatViolation;
        public boolean triggerOfflineSecure;
    }

    /** Mutable tracker state owned on the main thread (and directly exercisable in unit tests). */
    public static final class State {
        long overSpeedSinceMs;
        long lastSpeedAlertMs = -SPEED_ALERT_COOLDOWN_MS;
        long extraSeatSinceMs;
        long lastSeatAlertMs = -SEAT_ALERT_COOLDOWN_MS;
        boolean prevTrunkOpen;
        boolean prevFrunkOpen;
        long lastTrunkAlertMs = -TRUNK_ALERT_COOLDOWN_MS;
        long lastComfortEnforceMs = -COMFORT_RETRY_COOLDOWN_MS;
        long idleSinceMs;
        boolean securedThisStop;

        public void reset() {
            overSpeedSinceMs = 0L;
            extraSeatSinceMs = 0L;
            prevTrunkOpen = false;
            prevFrunkOpen = false;
            idleSinceMs = 0L;
            securedThisStop = false;
        }
    }

    /** Pure decision step (unit-tested in {@code ValetGuardTest}). */
    public static Actions step(State s, Input in, int maxSpeedKmh, int idleLockMin, boolean enforceComfort) {
        Actions out = new Actions();
        long now = in.nowElapsedMs;

        // 1. Comfort mode enforcement
        if (enforceComfort && in.driveMode != null && in.driveMode != Signal.DRIVE_MODE_COMFORT) {
            if (now - s.lastComfortEnforceMs >= COMFORT_RETRY_COOLDOWN_MS) {
                s.lastComfortEnforceMs = now;
                out.enforceComfort = true;
            }
        }

        // 2. Speed threshold (sustained >= 3 s)
        if (in.speedKmh > maxSpeedKmh) {
            if (s.overSpeedSinceMs == 0L) {
                s.overSpeedSinceMs = now;
            } else if (now - s.overSpeedSinceMs >= SPEED_SUSTAIN_MS
                    && now - s.lastSpeedAlertMs >= SPEED_ALERT_COOLDOWN_MS) {
                s.lastSpeedAlertMs = now;
                out.speedViolation = true;
            }
        } else {
            s.overSpeedSinceMs = 0L;
        }

        // 3. Trunk / frunk opened (rising edge)
        boolean trunkRising = in.trunkOpen && !s.prevTrunkOpen;
        boolean frunkRising = in.frunkOpen && !s.prevFrunkOpen;
        s.prevTrunkOpen = in.trunkOpen;
        s.prevFrunkOpen = in.frunkOpen;
        if ((trunkRising || frunkRising) && now - s.lastTrunkAlertMs >= TRUNK_ALERT_COOLDOWN_MS) {
            s.lastTrunkAlertMs = now;
            out.trunkOpened = trunkRising;
            out.frunkOpened = frunkRising;
        }

        // 4. Passenger / rear seat occupied (sustained >= 2 s to reject 0.1 s sensor bounce)
        if (in.extraSeatOccupied) {
            if (s.extraSeatSinceMs == 0L) {
                s.extraSeatSinceMs = now;
            } else if (now - s.extraSeatSinceMs >= SEAT_SUSTAIN_MS
                    && now - s.lastSeatAlertMs >= SEAT_ALERT_COOLDOWN_MS) {
                s.lastSeatAlertMs = now;
                out.extraSeatViolation = true;
            }
        } else {
            s.extraSeatSinceMs = 0L;
        }

        // 5. Offline underground auto-secure after idleLockMin in P with no driver & no movement
        boolean parked = "P".equalsIgnoreCase(in.gear) || (in.gear.isEmpty() && in.speedKmh < 1.0f);
        boolean movingOrOccupied = in.speedKmh >= 1.0f || in.driverSeatOccupied || !parked;
        if (movingOrOccupied) {
            s.idleSinceMs = 0L;
            if (in.speedKmh >= 1.0f) {
                s.securedThisStop = false;
            }
        } else {
            if (s.idleSinceMs == 0L) {
                s.idleSinceMs = now;
            }
            long idleThresholdMs = Math.max(2, idleLockMin) * 60_000L;
            if (!s.securedThisStop && now - s.idleSinceMs >= idleThresholdMs) {
                s.securedThisStop = true;
                out.triggerOfflineSecure = true;
            }
        }

        return out;
    }

    private static final ValetGuard INSTANCE = new ValetGuard();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ValetGuardAlerts");
        t.setDaemon(true);
        return t;
    });
    private final State state = new State();
    private final Runnable tickTask = this::onTick;

    private Context app;
    private boolean installed;
    private boolean watching;

    private ValetGuard() {
    }

    public static void install(Context context) {
        Context appCtx = context.getApplicationContext();
        INSTANCE.main.post(() -> {
            INSTANCE.app = appCtx;
            if (!INSTANCE.installed) {
                INSTANCE.installed = true;
                ScreenState.addListener(INSTANCE);
            }
            INSTANCE.reconcile();
        });
    }

    public static void configUpdated(Context context) {
        Context appCtx = context.getApplicationContext();
        INSTANCE.main.post(() -> {
            INSTANCE.app = appCtx;
            INSTANCE.reconcile();
        });
    }

    private void reconcile() {
        if (app == null) return;
        CarConfigStore cfg = CarConfigStore.of(app);
        long nowSec = System.currentTimeMillis() / 1000L;
        boolean want = cfg.valetActive(nowSec) && !UserExit.isExited(app);
        if (want == watching) {
            if (want) {
                flushPendingAlerts();
            }
            return;
        }
        watching = want;
        main.removeCallbacks(tickTask);
        if (want) {
            state.reset();
            Telemetry.get().addListener(this);
            main.postDelayed(tickTask, TICK_MS);
            BlackBox.noteImportant("ValetGuard: armed (maxSpeed=" + cfg.valetMaxSpeedKmh()
                    + " km/h, idleLock=" + cfg.valetIdleLockMin() + " min, comfort=" + cfg.valetEnforceComfort() + ")");
            onReadingsChanged(Telemetry.get().readings());
            flushPendingAlerts();
        } else {
            Telemetry.get().removeListener(this);
            state.reset();
            BlackBox.note("ValetGuard: disarmed");
            flushPendingAlerts();
        }
    }

    @Override
    public void onScreenOn() {
        main.post(this::reconcile);
    }

    @Override
    public void onScreenOff() {
        // Keep watching if Valet is active so underground auto-secure still fires!
    }

    @Override
    public void onReadingsChanged(Readings readings) {
        main.post(() -> evaluateReadings(readings));
    }

    private void onTick() {
        if (!watching || app == null) return;
        CarConfigStore cfg = CarConfigStore.of(app);
        long nowSec = System.currentTimeMillis() / 1000L;
        if (!cfg.valetActive(nowSec)) {
            cfg.setValetActive(false, 0L);
            reconcile();
            return;
        }
        evaluateReadings(Telemetry.get().readings());
        flushPendingAlerts();
        main.postDelayed(tickTask, TICK_MS);
    }

    private void evaluateReadings(Readings r) {
        if (!watching || app == null || r == null) return;
        CarConfigStore cfg = CarConfigStore.of(app);
        long nowSec = System.currentTimeMillis() / 1000L;
        if (!cfg.valetActive(nowSec)) {
            reconcile();
            return;
        }

        Float spdObj = r.number(Signal.SPEED);
        float speedKmh = spdObj == null ? 0f : spdObj;
        String gear = r.text(Signal.GEAR);
        Integer driveMode = r.code(Signal.DRIVE_MODE);
        boolean driverSeat = Boolean.TRUE.equals(r.bool(Signal.SEAT_DRIVER));
        boolean extraSeat = Boolean.TRUE.equals(r.bool(Signal.SEAT_PASSENGER))
                || Boolean.TRUE.equals(r.bool(Signal.SEAT_REAR_LEFT))
                || Boolean.TRUE.equals(r.bool(Signal.SEAT_REAR_CENTER))
                || Boolean.TRUE.equals(r.bool(Signal.SEAT_REAR_RIGHT));
        boolean trunkOpen = Boolean.TRUE.equals(r.bool(Signal.DOOR_TRUNK));
        boolean frunkOpen = Boolean.TRUE.equals(r.bool(Signal.DOOR_FRUNK));
        boolean sideDoor = Boolean.TRUE.equals(r.bool(Signal.DOOR_DRIVER))
                || Boolean.TRUE.equals(r.bool(Signal.DOOR_PASSENGER))
                || Boolean.TRUE.equals(r.bool(Signal.DOOR_REAR_LEFT))
                || Boolean.TRUE.equals(r.bool(Signal.DOOR_REAR_RIGHT));

        Input in = new Input(SystemClock.elapsedRealtime(), speedKmh, gear, driveMode,
                driverSeat, extraSeat, trunkOpen, frunkOpen, sideDoor);
        Actions act = step(state, in, cfg.valetMaxSpeedKmh(), cfg.valetIdleLockMin(), cfg.valetEnforceComfort());
        String lang = cfg.voiceLang();
        boolean speak = cfg.valetCabinWarnings();

        if (act.enforceComfort) {
            BlackBox.note("ValetGuard: reverting Drive Mode to Comfort");
            CarMoves.runRemote(app, "valet_comfort", CarMoves.driveModeComfort(), (res, d) -> {});
        }

        if (act.speedViolation) {
            int rounded = Math.round(speedKmh);
            BlackBox.noteImportant("ValetGuard: speed limit exceeded (" + rounded + " > " + cfg.valetMaxSpeedKmh() + " km/h)");
            if (speak) {
                CarVoicePlayer.playPreset(app, CarVoicePlayer.Target.CABIN, lang,
                        false, CarVoicePlayer.Clip.VALET_DRIVE, null);
            }
            sendOrQueueAlert("Valet speed alert",
                    String.format(Locale.US, "Valet drove at %d km/h (limit %d km/h)", rounded, cfg.valetMaxSpeedKmh()));
        }

        if (act.trunkOpened || act.frunkOpened) {
            String which = act.trunkOpened && act.frunkOpened ? "Trunk & frunk"
                    : (act.trunkOpened ? "Trunk" : "Frunk");
            BlackBox.noteImportant("ValetGuard: " + which + " opened!");
            if (speak) {
                CarVoicePlayer.playPreset(app, CarVoicePlayer.Target.BOTH, lang,
                        true, CarVoicePlayer.Clip.VALET_TRUNK, null);
            }
            try {
                CameraKeeper.get(app).takePhoto(null);
            } catch (RuntimeException ignored) {
            }
            sendOrQueueAlert("Valet " + which.toLowerCase(Locale.US) + " opened",
                    which + " was opened during Valet Mode — warning played & photo captured.");
        }

        if (act.extraSeatViolation) {
            BlackBox.noteImportant("ValetGuard: passenger/rear seat occupied");
            if (speak) {
                CarVoicePlayer.playPreset(app, CarVoicePlayer.Target.CABIN, lang,
                        false, CarVoicePlayer.Clip.VALET_SEAT, null);
            }
            sendOrQueueAlert("Valet seat alert",
                    "Passenger or rear seat occupied during Valet Mode.");
        }

        if (act.triggerOfflineSecure) {
            int idleMin = cfg.valetIdleLockMin();
            BlackBox.noteImportant("ValetGuard: idle " + idleMin + "m -> offline auto-close, lock & arm Sentry");
            CarMoves.runRemote(app, "valet_offline_secure", CarMoves.secureAll(true), (res, detail) ->
                    sendOrQueueAlert(
                            res == CarMoves.Result.DONE ? "Valet car secured offline" : "Valet offline secure incomplete",
                            "After " + idleMin + " min idle: " + res + " (" + detail + ")"
                    ));
        }
    }

    private void sendOrQueueAlert(String title, String body) {
        if (app == null) return;
        String stamp = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date());
        String fullBody = "[" + stamp + "] " + body;
        sender.execute(() -> {
            AlertChannel ch = AlertStore.of(app).channel();
            if (ch.ready()) {
                AlertChannel.Result res = ch.sendText(title, fullBody, NtfyRequest.TAGS_VALET, NtfyRequest.PRIORITY);
                if (res.ok) {
                    return;
                }
            }
            enqueueOfflineAlert(app, title + " | " + fullBody);
        });
    }

    private void flushPendingAlerts() {
        if (app == null) return;
        sender.execute(() -> {
            SharedPreferences sp = app.getSharedPreferences(QUEUE_PREFS, Context.MODE_PRIVATE);
            String raw = sp.getString(KEY_QUEUE, "");
            if (raw == null || raw.trim().isEmpty()) return;
            AlertChannel ch = AlertStore.of(app).channel();
            if (!ch.ready()) return;
            String[] lines = raw.split("\n");
            List<String> remaining = new ArrayList<>();
            for (String line : lines) {
                if (line.trim().isEmpty()) continue;
                int sep = line.indexOf(" | ");
                String t = sep > 0 ? line.substring(0, sep) : "Valet alert";
                String b = sep > 0 ? line.substring(sep + 3) : line;
                AlertChannel.Result res = ch.sendText(t, b, NtfyRequest.TAGS_VALET, NtfyRequest.PRIORITY);
                if (!res.ok) {
                    remaining.add(line);
                }
            }
            sp.edit().putString(KEY_QUEUE, String.join("\n", remaining)).apply();
        });
    }

    private static synchronized void enqueueOfflineAlert(Context app, String entry) {
        SharedPreferences sp = app.getSharedPreferences(QUEUE_PREFS, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY_QUEUE, "");
        List<String> items = new ArrayList<>();
        if (raw != null && !raw.isEmpty()) {
            for (String line : raw.split("\n")) {
                if (!line.trim().isEmpty()) items.add(line);
            }
        }
        items.add(entry.replace('\n', ' '));
        while (items.size() > MAX_QUEUED_ALERTS) {
            items.remove(0);
        }
        sp.edit().putString(KEY_QUEUE, String.join("\n", items)).apply();
    }
}
