/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.alarm;

import android.content.Context;
import android.os.SystemClock;

import com.kooo.evcam.automation.CarConfigStore;
import com.kooo.evcam.blackbox.BlackBox;
import com.kooo.evcam.button.CarMoves;
import com.kooo.evcam.sound.CarVoicePlayer;

/**
 * Automatic 100%-offline Sentry deterrence triggered locally on the car head unit after
 * {@link SentryAlerts}'s 2-second confirmation window (ensuring the owner walking up never gets
 * warned):
 * <ul>
 *   <li>Defaults to maximum risk tier ONLY ({@link SentryWatch.Trigger#ALARM}, Tier 4 break-in /
 *       tamper). Tier 3 ({@link SentryWatch.Trigger#ALERT}, motion) is opt-in and off by default.</li>
 *   <li>Plays exterior warning chime + localized Spanish/English warning clip over the exterior
 *       speaker ({@code BUS12_OUTER_NOTIFY}) and flashes hazard + rear fog + welcome lights (NO
 *       charging port light, NO extra camera burst).</li>
 *   <li>Enforces a 60-second cooldown between deterrence cycles.</li>
 * </ul>
 */
public final class SentryDeterrence {

    static final long COOLDOWN_MS = 60_000L;

    private static long lastFiredElapsedMs = -COOLDOWN_MS;

    private SentryDeterrence() {
    }

    /** Pure tier-selection rule (unit-tested). */
    public static boolean shouldAutoDeter(SentryWatch.Trigger trigger, boolean onAlarm, boolean onAlert) {
        if (trigger == null) return false;
        if (trigger == SentryWatch.Trigger.ALARM) return onAlarm;
        if (trigger == SentryWatch.Trigger.ALERT) return onAlert;
        return false;
    }

    /** Called on main thread by {@link SentryAlerts} right after the 2 s confirmation succeeds. */
    public static synchronized void onConfirmedTrigger(Context context, SentryWatch.Trigger trigger) {
        if (context == null || trigger == null) return;
        Context app = context.getApplicationContext();
        CarConfigStore cfg = CarConfigStore.of(app);
        if (!shouldAutoDeter(trigger, cfg.autoDeterOnAlarm(), cfg.autoDeterOnAlert())) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastFiredElapsedMs < COOLDOWN_MS) {
            BlackBox.note("哨兵威慑：60 秒冷却内跳过 (" + trigger + ")");
            return;
        }
        lastFiredElapsedMs = now;

        boolean chime = cfg.deterChimeEnabled();
        boolean voice = cfg.deterVoiceEnabled();
        boolean lights = cfg.deterLightsEnabled();
        String lang = cfg.voiceLang();

        BlackBox.noteImportant("哨兵威慑：触发自动威慑 trigger=" + trigger
                + " chime=" + chime + " voice=" + voice + " (" + lang + ") lights=" + lights);

        if (chime || voice) {
            CarVoicePlayer.playPreset(
                    app,
                    CarVoicePlayer.Target.EXTERIOR,
                    lang,
                    chime,
                    voice ? CarVoicePlayer.Clip.SENTRY_RECORDING : null,
                    null
            );
        }
        if (lights) {
            CarMoves.runRemote(app, "sentry_deter_lights", CarMoves.sentryLightDeterrence(),
                    (res, detail) -> BlackBox.note("哨兵威慑灯光：" + res + " (" + detail + ")"));
        }
    }
}
