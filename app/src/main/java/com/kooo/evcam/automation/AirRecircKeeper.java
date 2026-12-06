/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.automation;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.kooo.evcam.UserExit;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.button.CarMoves;
import com.kooo.evcam.screen.Parked;
import com.kooo.evcam.screen.ScreenState;

/**
 * Mexico City / smog-friendly A/C-off Recirculation Keeper.
 * <p>
 * On Zeekr 7X firmware, turning front A/C OFF automatically switches air intake from Inner
 * Recirculation to Outside Air, letting city smog and exhaust fumes into the cabin.
 * This watcher observes {@code FRONT_CLIMATE} and {@code CIRCULATION} ONLY while enabled and awake
 * in the car, and ONLY on the exact falling edge {@code A/C ON (with Inner Recirc) -> A/C OFF}:
 * it restores {@link CarMoves#CIRCULATION_INNER} ONCE (respecting the Front Defrost safety guard
 * built into {@link CarMoves#setCirculationInner()}), then immediately disarms until the next
 * {@code A/C ON -> OFF} cycle. Manual switches to Outside Air at any other time are never touched.
 */
public final class AirRecircKeeper implements ScreenState.Listener {

    static final long POLL_IDLE_MS = 2_000L;
    static final long POLL_WINDOW_MS = 1_000L;
    static final long RESTORE_DELAY_MS = 1_500L;
    static final long RESTORE_WINDOW_MS = 6_500L;

    public enum Action {
        NONE,
        RESTORE_INNER
    }

    /** Pure, deterministic state machine (unit-tested in {@code AirRecircKeeperTest}). */
    public static final class StateMachine {
        private boolean lastAcOn;
        private boolean wasRecircWhileAcOn;
        private long pendingRestoreSinceMs;
        private boolean restoredForCurrentOffEdge;

        public void reset() {
            lastAcOn = false;
            wasRecircWhileAcOn = false;
            pendingRestoreSinceMs = 0L;
            restoredForCurrentOffEdge = false;
        }

        public boolean inRestoreWindow() {
            return pendingRestoreSinceMs > 0L && !restoredForCurrentOffEdge;
        }

        public Action step(boolean enabled, boolean awakeInCar, Boolean acOn, Integer circ, long nowMs) {
            if (!enabled || !awakeInCar) {
                reset();
                return Action.NONE;
            }
            if (acOn == null) {
                return Action.NONE;
            }
            if (acOn) {
                lastAcOn = true;
                pendingRestoreSinceMs = 0L;
                restoredForCurrentOffEdge = false;
                if (circ != null) {
                    wasRecircWhileAcOn = (circ == CarMoves.CIRCULATION_INNER);
                }
                return Action.NONE;
            }
            // acOn == false
            if (lastAcOn) {
                lastAcOn = false;
                if (wasRecircWhileAcOn) {
                    pendingRestoreSinceMs = Math.max(1L, nowMs);
                    restoredForCurrentOffEdge = false;
                } else {
                    pendingRestoreSinceMs = 0L;
                }
                wasRecircWhileAcOn = false;
                return Action.NONE;
            }
            if (pendingRestoreSinceMs > 0L && !restoredForCurrentOffEdge) {
                long elapsed = nowMs - pendingRestoreSinceMs;
                if (elapsed > RESTORE_WINDOW_MS) {
                    pendingRestoreSinceMs = 0L;
                    return Action.NONE;
                }
                if (elapsed >= RESTORE_DELAY_MS && circ != null && circ != CarMoves.CIRCULATION_INNER) {
                    restoredForCurrentOffEdge = true;
                    pendingRestoreSinceMs = 0L;
                    return Action.RESTORE_INNER;
                }
            }
            return Action.NONE;
        }
    }

    private static final AirRecircKeeper INSTANCE = new AirRecircKeeper();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final StateMachine machine = new StateMachine();
    private final Runnable pollTask = this::pollOnce;

    private Context app;
    private boolean installed;
    private boolean pollInFlight;
    private boolean restoreInFlight;

    private AirRecircKeeper() {
    }

    public static void install(Context context) {
        Context appCtx = context.getApplicationContext();
        INSTANCE.main.post(() -> {
            INSTANCE.app = appCtx;
            if (!INSTANCE.installed) {
                INSTANCE.installed = true;
                ScreenState.addListener(INSTANCE);
            }
            INSTANCE.scheduleNext(1_500L);
        });
    }

    public static void configUpdated(Context context) {
        Context appCtx = context.getApplicationContext();
        INSTANCE.main.post(() -> {
            INSTANCE.app = appCtx;
            INSTANCE.scheduleNext(500L);
        });
    }

    @Override
    public void onScreenOn() {
        main.post(() -> scheduleNext(1_500L));
    }

    @Override
    public void onScreenOff() {
        main.post(() -> {
            machine.reset();
            pollInFlight = false;
            restoreInFlight = false;
            main.removeCallbacks(pollTask);
        });
    }

    private void scheduleNext(long delayMs) {
        main.removeCallbacks(pollTask);
        if (app == null || UserExit.isExited(app)) {
            return;
        }
        if (ScreenState.dark() || Parked.is()) {
            machine.reset();
            return;
        }
        if (!CarConfigStore.of(app).keepRecircOnAcOff()) {
            machine.reset();
            return;
        }
        main.postDelayed(pollTask, delayMs);
    }

    private void pollOnce() {
        if (app == null || UserExit.isExited(app)) {
            return;
        }
        boolean awake = !ScreenState.dark() && !Parked.is();
        boolean enabled = CarConfigStore.of(app).keepRecircOnAcOff();
        if (!awake || !enabled) {
            machine.reset();
            return;
        }
        if (pollInFlight || restoreInFlight) {
            scheduleNext(machine.inRestoreWindow() ? POLL_WINDOW_MS : POLL_IDLE_MS);
            return;
        }
        pollInFlight = true;
        CarMoves.readHvacRecircState(app, (acOn, circ) -> {
            pollInFlight = false;
            boolean stillAwake = !ScreenState.dark() && !Parked.is();
            boolean stillEnabled = app != null && CarConfigStore.of(app).keepRecircOnAcOff();
            Action action = machine.step(stillEnabled, stillAwake, acOn, circ, SystemClock.elapsedRealtime());
            if (action == Action.RESTORE_INNER && !restoreInFlight) {
                restoreInFlight = true;
                BlackBox.note("AirRecircKeeper: A/C turned off after inner recirc -> restoring inner recirculation");
                CarMoves.runRemote(app, "recirc_keep_inner", CarMoves.setCirculationInner(), (res, detail) ->
                        main.post(() -> {
                            restoreInFlight = false;
                            BlackBox.note("AirRecircKeeper restore result=" + res + " (" + detail + ")");
                            scheduleNext(POLL_IDLE_MS);
                        }));
                return;
            }
            if (stillAwake && stillEnabled) {
                scheduleNext(machine.inRestoreWindow() ? POLL_WINDOW_MS : POLL_IDLE_MS);
            }
        });
    }
}
