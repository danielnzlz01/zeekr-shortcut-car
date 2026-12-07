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
import com.kooo.evcam.sound.DeterAudioStore;

/**
 * Automatic 100%-offline Sentry deterrence triggered locally on the car head unit after
 * {@link SentryAlerts}'s 2-second confirmation window (ensuring the owner walking up never gets
 * warned):
 * <ul>
 *   <li>Independently configurable profiles for Tier 3 ({@link SentryWatch.Trigger#ALERT}, motion)
 *       and Tier 4 ({@link SentryWatch.Trigger#ALARM}, break-in / tamper): sound effect
 *       ({@code none}/{@code chime}/{@code chirp}/{@code siren}/{@code custom}), localized voice
 *       clip, and independent light flags (hazard, rear fog, experimental high-beam flash).</li>
 *   <li>Separate 60-second cooldowns per tier so a Tier 4 break-in ALWAYS escalates immediately
 *       even if a Tier 3 motion alert just fired seconds earlier.</li>
 * </ul>
 */
public final class SentryDeterrence {

    static final long COOLDOWN_MS = 60_000L;

    private static long lastTier3ElapsedMs = -COOLDOWN_MS;
    private static long lastTier4ElapsedMs = -COOLDOWN_MS;

    private SentryDeterrence() {
    }

    /** Pure tier-selection rule (unit-tested). */
    public static boolean shouldAutoDeter(SentryWatch.Trigger trigger, boolean onAlarm, boolean onAlert) {
        if (trigger == null) return false;
        if (trigger == SentryWatch.Trigger.ALARM) return onAlarm;
        if (trigger == SentryWatch.Trigger.ALERT) return onAlert;
        return false;
    }

    /**
     * Pure per-tier cooldown rule: Tier 3 and Tier 4 track separate 60 s cooldowns so a Tier 4
     * break-in alarm is NEVER suppressed by a recent Tier 3 motion alert.
     */
    public static boolean shouldFireWithCooldown(SentryWatch.Trigger trigger,
                                                 boolean tier3Enabled, boolean tier4Enabled,
                                                 long nowElapsedMs, long lastT3Ms, long lastT4Ms) {
        if (!shouldAutoDeter(trigger, tier4Enabled, tier3Enabled)) {
            return false;
        }
        long lastForTier = trigger == SentryWatch.Trigger.ALARM ? lastT4Ms : lastT3Ms;
        return (nowElapsedMs - lastForTier) >= COOLDOWN_MS;
    }

    /** Called on main thread by {@link SentryAlerts} right after the 2 s confirmation succeeds. */
    public static synchronized void onConfirmedTrigger(Context context, SentryWatch.Trigger trigger) {
        if (context == null || trigger == null) return;
        Context app = context.getApplicationContext();
        CarConfigStore cfg = CarConfigStore.of(app);
        CarConfigStore.DeterProfile t3 = cfg.tier3DeterProfile();
        CarConfigStore.DeterProfile t4 = cfg.tier4DeterProfile();
        boolean isAlarm = trigger == SentryWatch.Trigger.ALARM;
        CarConfigStore.DeterProfile profile = isAlarm ? t4 : t3;
        if (!profile.enabled) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!shouldFireWithCooldown(trigger, t3.enabled, t4.enabled, now, lastTier3ElapsedMs, lastTier4ElapsedMs)) {
            BlackBox.note("哨兵威慑：60 秒冷却内跳过 (" + trigger + ")");
            return;
        }
        if (isAlarm) {
            lastTier4ElapsedMs = now;
        } else {
            lastTier3ElapsedMs = now;
        }

        String slot = isAlarm ? DeterAudioStore.SLOT_TIER4 : DeterAudioStore.SLOT_TIER3;
        BlackBox.noteImportant("哨兵威慑：触发自动威慑 trigger=" + trigger
                + " sound=" + profile.sound + " voice=" + profile.voice + " (" + cfg.voiceLang() + ")"
                + " lights=[pos=" + profile.positionLights + ",hzrd=" + profile.hazard
                + ",fog=" + profile.rearFog + ",hb=" + profile.highBeam + "]");
        executeProfile(app, slot, profile, cfg.voiceLang(), isAlarm ? 4 : 3, null);
    }

    /** Formats a concise combined diagnostic string for audio + per-lamp readback verification. */
    public static String formatCombinedResult(boolean hasAudio, boolean audioOk, String audioDetail,
                                              boolean hasLights, CarMoves.Result lightRes, String lightDetail) {
        StringBuilder sb = new StringBuilder();
        if (hasAudio) {
            sb.append(audioOk ? "Audio ✓" : "Audio ✗");
            if (!audioOk && audioDetail != null && !audioDetail.trim().isEmpty()) {
                sb.append(" (").append(audioDetail.trim()).append(")");
            }
        }
        if (hasLights) {
            if (sb.length() > 0) sb.append(" · ");
            boolean lightOk = lightRes == CarMoves.Result.DONE;
            sb.append(lightOk ? "Lights ✓" : "Lights ✗");
            if (lightDetail != null && !lightDetail.trim().isEmpty()) {
                sb.append(" [").append(lightDetail.trim()).append("]");
            } else if (lightRes != null) {
                sb.append(" [").append(lightRes.name()).append("]");
            }
        }
        return sb.toString();
    }

    /**
     * Executes a deterrence profile immediately (used both by live Sentry triggers and by OpenZeekr's
     * on-demand Test Tier 3 / Test Tier 4 command, bypassing cooldown), waiting for BOTH audio and
     * light readback verification before invoking {@code callback}.
     */
    public static void executeProfile(Context context, String slot, CarConfigStore.DeterProfile profile,
                                      String lang, int lightPulses, CarVoicePlayer.Callback callback) {
        if (context == null || profile == null) {
            if (callback != null) callback.onComplete(false, "invalid profile");
            return;
        }
        Context app = context.getApplicationContext();
        boolean hasAudio = profile.hasAudio();
        boolean hasLights = profile.hasAnyLight();
        if (!hasAudio && !hasLights) {
            if (callback != null) callback.onComplete(true, "no deterrence actions enabled");
            return;
        }

        final int totalTasks = (hasAudio ? 1 : 0) + (hasLights ? 1 : 0);
        final java.util.concurrent.atomic.AtomicInteger remaining =
                new java.util.concurrent.atomic.AtomicInteger(totalTasks);
        final java.util.concurrent.atomic.AtomicBoolean audioOk =
                new java.util.concurrent.atomic.AtomicBoolean(!hasAudio);
        final java.util.concurrent.atomic.AtomicReference<String> audioDetail =
                new java.util.concurrent.atomic.AtomicReference<>("");
        final java.util.concurrent.atomic.AtomicReference<CarMoves.Result> lightRes =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        final java.util.concurrent.atomic.AtomicReference<String> lightDetail =
                new java.util.concurrent.atomic.AtomicReference<>("");

        Runnable finishIfReady = () -> {
            if (remaining.decrementAndGet() == 0 && callback != null) {
                boolean lightsOk = !hasLights || lightRes.get() == CarMoves.Result.DONE;
                boolean overallOk = (!hasAudio || audioOk.get()) && lightsOk;
                String msg = formatCombinedResult(
                        hasAudio, audioOk.get(), audioDetail.get(),
                        hasLights, lightRes.get(), lightDetail.get());
                callback.onComplete(overallOk, msg);
            }
        };

        if (hasLights) {
            CarMoves.runRemote(
                    app,
                    "sentry_deter_lights_" + slot,
                    CarMoves.sentryLightDeterrence(
                            profile.hazard, profile.rearFog, profile.highBeam, profile.positionLights, lightPulses),
                    (res, detail) -> {
                        BlackBox.note("哨兵威慑灯光(" + slot + ")：" + res + " (" + detail + ")");
                        lightRes.set(res);
                        lightDetail.set(detail == null ? "" : detail);
                        finishIfReady.run();
                    }
            );
        }
        if (hasAudio) {
            byte[] customWav = "custom".equals(profile.sound) ? DeterAudioStore.loadSlot(app, slot) : null;
            CarVoicePlayer.playDeterrence(
                    app,
                    CarVoicePlayer.Target.EXTERIOR,
                    profile.sound,
                    profile.voice,
                    lang,
                    customWav,
                    (ok, detail) -> {
                        audioOk.set(ok);
                        audioDetail.set(detail == null ? "" : detail);
                        finishIfReady.run();
                    }
            );
        }
    }
}
