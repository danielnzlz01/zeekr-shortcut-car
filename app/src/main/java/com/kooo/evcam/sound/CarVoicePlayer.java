/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.sound;

import android.content.Context;
import android.os.Process;

import com.kooo.evcam.AppConfig;
import com.kooo.evcam.AppLog;
import com.kooo.evcam.R;
import com.kooo.evcam.blackbox.BlackBox;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Multi-bus voice & chime player for Zeekr Shortcut:
 * <ul>
 *   <li>Routes exterior deterrence / remote Warn audio to the car's exterior speaker
 *       ({@link CarSpeakers#OUTSIDE_NOTIFY} / {@link CarSpeakers#OUTSIDE_PLAYBACK}) through
 *       {@link ExteriorMix} with the configured exterior volume gain.</li>
 *   <li>Routes interior Valet reminders cleanly to {@link CarSpeakers#CABIN_MEDIA}.</li>
 *   <li>Parses and linearly resamples any 8–48 kHz 16-bit mono/stereo PCM WAV (both bundled
 *       16 kHz Spanish/English clips and phone-synthesized custom TTS WAV attachments) to
 *       {@link SoundOutput#RATE} (48 kHz).</li>
 * </ul>
 */
public final class CarVoicePlayer {

    private static final String TAG = "CarVoicePlayer";

    public static final int MAX_AUDIO_SECONDS = 25;
    public static final int MAX_OUTPUT_FRAMES = SoundOutput.RATE * MAX_AUDIO_SECONDS;
    private static final int LEAD_IN_MS = 180;
    private static final int GAP_MS = 180;
    private static final int TAIL_MS = 280;
    private static final int BLOCK = SoundOutput.RATE / 100;
    private static final int WATCH_BLOCKS = 25;

    public enum Target {
        EXTERIOR,
        CABIN,
        BOTH;

        public static Target fromWire(String raw) {
            if (raw == null) return EXTERIOR;
            switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "cabin": return CABIN;
                case "both": return BOTH;
                default: return EXTERIOR;
            }
        }
    }

    public enum Clip {
        CHIME(R.raw.warn_chime, R.raw.warn_chime),
        CHIRP(R.raw.warn_chirp, R.raw.warn_chirp),
        SIREN(R.raw.warn_siren, R.raw.warn_siren),
        SENTRY_RECORDING(R.raw.warn_sentry_es, R.raw.warn_sentry_en),
        STEP_BACK(R.raw.warn_step_back_es, R.raw.warn_step_back_en),
        OWNER_WATCHING(R.raw.warn_owner_watching_es, R.raw.warn_owner_watching_en),
        VALET_DRIVE(R.raw.valet_drive_es, R.raw.valet_drive_en),
        VALET_TRUNK(R.raw.valet_trunk_es, R.raw.valet_trunk_en),
        VALET_SEAT(R.raw.valet_seat_es, R.raw.valet_seat_en);

        public final int esResId;
        public final int enResId;

        Clip(int esResId, int enResId) {
            this.esResId = esResId;
            this.enResId = enResId;
        }

        public int rawResId(String lang) {
            return "en".equalsIgnoreCase(lang) ? enResId : esResId;
        }

        public static Clip fromPresetWire(String wire) {
            if (wire == null) return null;
            switch (wire.trim().toLowerCase(Locale.ROOT)) {
                case "chime": return CHIME;
                case "chirp": return CHIRP;
                case "siren": return SIREN;
                case "sentry":
                case "recording": return SENTRY_RECORDING;
                case "step_back":
                case "stepback": return STEP_BACK;
                case "owner_watching":
                case "watching": return OWNER_WATCHING;
                case "valet_drive": return VALET_DRIVE;
                case "valet_trunk": return VALET_TRUNK;
                case "valet_seat": return VALET_SEAT;
                default: return null;
            }
        }
    }

    public interface Callback {
        void onComplete(boolean ok, String detail);
    }

    private static final ExecutorService PLAYER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CarVoicePlayer");
        t.setDaemon(true);
        return t;
    });

    private CarVoicePlayer() {
    }

    /** Plays optional chime + bundled localized voice clip asynchronously on the requested bus(es). */
    public static void playPreset(Context context, Target target, String lang,
                                  boolean prependChime, Clip clip, Callback callback) {
        Context app = context.getApplicationContext();
        Target resolvedTarget = target == null ? Target.EXTERIOR : target;
        String resolvedLang = "en".equalsIgnoreCase(lang) ? "en" : "es";
        PLAYER.execute(() -> {
            try {
                raisePriority();
                float[] chimeSamples = prependChime ? parseAndResampleWavTo48k(readRaw(app, R.raw.warn_chime)) : null;
                float[] voiceSamples = clip != null && clip != Clip.CHIME
                        ? parseAndResampleWavTo48k(readRaw(app, clip.rawResId(resolvedLang)))
                        : (clip == Clip.CHIME && chimeSamples == null
                        ? parseAndResampleWavTo48k(readRaw(app, R.raw.warn_chime)) : null);
                float[] combined = concatWithGap(chimeSamples, voiceSamples, framesOf(GAP_MS));
                if (combined.length == 0) {
                    notifyCallback(callback, false, "nothing to play");
                    return;
                }
                playSamplesToTarget(app, resolvedTarget, combined);
                notifyCallback(callback, true, "played " + resolvedTarget + " (" + resolvedLang + ")");
            } catch (IOException | RuntimeException e) {
                AppLog.w(TAG, "preset play failed: " + e);
                BlackBox.note("语音播放失败：" + e);
                notifyCallback(callback, false, e.getMessage() == null ? e.toString() : e.getMessage());
            }
        });
    }

    /**
     * Plays a per-tier deterrence sound effect (`none` | `chime` | `chirp` | `siren` | `custom`)
     * optionally followed by a localized voice clip, loading any {@code custom} WAV slot on the
     * background audio thread to avoid main-thread disk I/O.
     */
    public static void playDeterrenceFromSlot(Context context, Target target, String soundWire,
                                              String voiceWire, String lang, String customSlot,
                                              Callback callback) {
        playDeterrenceInternal(context, target, soundWire, voiceWire, lang, null, customSlot, callback);
    }

    /**
     * Plays a per-tier deterrence sound effect (`none` | `chime` | `chirp` | `siren` | `custom`)
     * optionally followed by a localized voice clip (`none` | `sentry` | `step_back` | `owner_watching`).
     */
    public static void playDeterrence(Context context, Target target, String soundWire,
                                      String voiceWire, String lang, byte[] customSoundWav,
                                      Callback callback) {
        playDeterrenceInternal(context, target, soundWire, voiceWire, lang, customSoundWav, null, callback);
    }

    private static void playDeterrenceInternal(Context context, Target target, String soundWire,
                                               String voiceWire, String lang, byte[] customSoundWav,
                                               String customSlot, Callback callback) {
        Context app = context.getApplicationContext();
        Target resolvedTarget = target == null ? Target.EXTERIOR : target;
        String resolvedLang = "en".equalsIgnoreCase(lang) ? "en" : "es";
        String sound = soundWire == null ? "none" : soundWire.trim().toLowerCase(Locale.ROOT);
        String voice = voiceWire == null ? "none" : voiceWire.trim().toLowerCase(Locale.ROOT);
        PLAYER.execute(() -> {
            try {
                raisePriority();
                float[] soundSamples = null;
                switch (sound) {
                    case "chime":
                        soundSamples = parseAndResampleWavTo48k(readRaw(app, R.raw.warn_chime));
                        break;
                    case "chirp":
                        soundSamples = parseAndResampleWavTo48k(readRaw(app, R.raw.warn_chirp));
                        break;
                    case "siren":
                        soundSamples = parseAndResampleWavTo48k(readRaw(app, R.raw.warn_siren));
                        break;
                    case "custom":
                        byte[] wav = customSoundWav;
                        if ((wav == null || wav.length < 44) && customSlot != null && !customSlot.isEmpty()) {
                            wav = DeterAudioStore.loadSlot(app, customSlot);
                        }
                        if (wav != null && wav.length >= 44) {
                            soundSamples = parseAndResampleWavTo48k(wav);
                        } else {
                            // Graceful fallback if custom slot wasn't uploaded yet
                            soundSamples = parseAndResampleWavTo48k(readRaw(app, R.raw.warn_chime));
                        }
                        break;
                    case "none":
                    default:
                        break;
                }
                float[] voiceSamples = null;
                if (!"none".equals(voice) && !voice.isEmpty()) {
                    Clip clip = Clip.fromPresetWire(voice);
                    if (clip != null && clip != Clip.CHIME && clip != Clip.CHIRP && clip != Clip.SIREN) {
                        voiceSamples = parseAndResampleWavTo48k(readRaw(app, clip.rawResId(resolvedLang)));
                    }
                }
                float[] combined = concatWithGap(soundSamples, voiceSamples, framesOf(GAP_MS));
                if (combined.length == 0) {
                    notifyCallback(callback, true, "no audio selected");
                    return;
                }
                playSamplesToTarget(app, resolvedTarget, combined);
                notifyCallback(callback, true, "played " + sound + "+" + voice + " (" + resolvedLang + ")");
            } catch (IOException | RuntimeException e) {
                AppLog.w(TAG, "deterrence play failed: " + e);
                BlackBox.note("威慑音频播放失败：" + e);
                notifyCallback(callback, false, e.getMessage() == null ? e.toString() : e.getMessage());
            }
        });
    }

    /** Plays optional chime + custom PCM WAV bytes (from phone TTS over ntfy) asynchronously. */
    public static void playCustomWav(Context context, Target target, boolean prependChime,
                                     byte[] wavBytes, Callback callback) {
        Context app = context.getApplicationContext();
        Target resolvedTarget = target == null ? Target.EXTERIOR : target;
        PLAYER.execute(() -> {
            try {
                raisePriority();
                float[] chimeSamples = prependChime ? parseAndResampleWavTo48k(readRaw(app, R.raw.warn_chime)) : null;
                float[] voiceSamples = parseAndResampleWavTo48k(wavBytes);
                float[] combined = concatWithGap(chimeSamples, voiceSamples, framesOf(GAP_MS));
                if (combined.length == 0) {
                    notifyCallback(callback, false, "empty audio");
                    return;
                }
                playSamplesToTarget(app, resolvedTarget, combined);
                notifyCallback(callback, true, "played custom wav on " + resolvedTarget);
            } catch (IOException | RuntimeException e) {
                AppLog.w(TAG, "custom wav play failed: " + e);
                BlackBox.note("自定义语音播放失败：" + e);
                notifyCallback(callback, false, e.getMessage() == null ? e.toString() : e.getMessage());
            }
        });
    }

    private static void playSamplesToTarget(Context app, Target target, float[] mono48k) {
        AppConfig config = new AppConfig(app);
        if (target == Target.CABIN || target == Target.BOTH) {
            playOnBus(app, CarSpeakers.CABIN_MEDIA, mono48k, false, 0f);
        }
        if (target == Target.EXTERIOR || target == Target.BOTH) {
            String extAddr = CarSpeakers.exteriorAddress(config.getDriveSoundExteriorRoute());
            float db = DriveSoundRules.exteriorDb(config.getDriveSoundExteriorVolume());
            playOnBus(app, extAddr, mono48k, true, db);
        }
    }

    private static void playOnBus(Context app, String address, float[] mono48k, boolean useExteriorMix, float exteriorDb) {
        SoundOutput out = SoundOutput.open(app, address);
        try {
            BlackBox.note("CarVoicePlayer: start on " + out.describe() + " (" + (mono48k.length * 1000L / SoundOutput.RATE) + " ms)");
            ExteriorMix mix = useExteriorMix ? new ExteriorMix(SoundOutput.RATE) : null;
            float gain = useExteriorMix ? EngineVoice.dbToLin(exteriorDb) : 0.92f;
            float[] in = new float[2 * BLOCK];
            float[] lr = new float[2 * BLOCK];
            int lead = framesOf(LEAD_IN_MS);
            int total = lead + mono48k.length + framesOf(TAIL_MS);
            int blocks = 0;
            for (int at = 0; at < total; at += BLOCK) {
                OutsideVoice.fill(mono48k, at - lead, in, BLOCK);
                if (mix != null) {
                    mix.process(in, lr, BLOCK, gain);
                } else {
                    for (int i = 0; i < 2 * BLOCK; i++) {
                        lr[i] = Math.max(-1f, Math.min(1f, in[i] * gain));
                    }
                }
                if (!out.write(lr, BLOCK)) {
                    throw new IllegalStateException("AudioTrack write failed on " + address);
                }
                if (++blocks % WATCH_BLOCKS == 0) {
                    out.watch();
                }
            }
            BlackBox.note("CarVoicePlayer: finished on " + out.describe());
        } finally {
            out.close();
        }
    }

    private static void notifyCallback(Callback cb, boolean ok, String detail) {
        if (cb != null) {
            try {
                cb.onComplete(ok, detail);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static void raisePriority() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (RuntimeException ignored) {
        }
    }

    private static byte[] readRaw(Context app, int rawResId) throws IOException {
        try (InputStream in = app.getResources().openRawResource(rawResId)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static int framesOf(int ms) {
        return SoundOutput.RATE * ms / 1000;
    }

    static float[] concatWithGap(float[] first, float[] second, int gapFrames) {
        boolean hasFirst = first != null && first.length > 0;
        boolean hasSecond = second != null && second.length > 0;
        if (!hasFirst && !hasSecond) return new float[0];
        if (!hasFirst) return second;
        if (!hasSecond) return first;
        int len = Math.min(MAX_OUTPUT_FRAMES, first.length + Math.max(0, gapFrames) + second.length);
        float[] out = new float[len];
        int copy1 = Math.min(first.length, len);
        System.arraycopy(first, 0, out, 0, copy1);
        int off2 = copy1 + Math.max(0, gapFrames);
        if (off2 < len) {
            System.arraycopy(second, 0, out, off2, Math.min(second.length, len - off2));
        }
        return out;
    }

    /**
     * Parses any 16-bit PCM RIFF/WAVE file (8 kHz – 48 kHz, mono or stereo) and linearly resamples
     * to 48 kHz mono float samples (`-1..1`). Pure static helper for unit testing.
     */
    public static float[] parseAndResampleWavTo48k(byte[] wav) {
        if (wav == null || wav.length < 44 || !tag(wav, 0, "RIFF") || !tag(wav, 8, "WAVE")) {
            throw new IllegalArgumentException("not a RIFF/WAVE file");
        }
        int audioFormat = -1;
        int channels = 0;
        int sampleRate = 0;
        int bitsPerSample = 0;
        boolean fmtSeen = false;

        int at = 12;
        while (at + 8 <= wav.length) {
            int size = (int) Math.min(int32(wav, at + 4) & 0xFFFFFFFFL, wav.length - at - 8);
            int body = at + 8;
            if (tag(wav, at, "fmt ")) {
                if (size < 16) {
                    throw new IllegalArgumentException("fmt chunk too short");
                }
                audioFormat = int16(wav, body);
                channels = int16(wav, body + 2);
                sampleRate = int32(wav, body + 4);
                bitsPerSample = int16(wav, body + 14);
                if (audioFormat != 1 || (channels != 1 && channels != 2)
                        || bitsPerSample != 16 || sampleRate < 8_000 || sampleRate > 48_000) {
                    throw new IllegalArgumentException("unsupported WAV format: fmt=" + audioFormat
                            + " ch=" + channels + " sr=" + sampleRate + " bits=" + bitsPerSample);
                }
                fmtSeen = true;
            } else if (tag(wav, at, "data")) {
                if (!fmtSeen) {
                    throw new IllegalArgumentException("data chunk before fmt");
                }
                int bytesPerFrame = channels * 2;
                int srcFrames = size / bytesPerFrame;
                if (srcFrames <= 0) {
                    return new float[0];
                }
                float[] mono = new float[srcFrames];
                for (int i = 0; i < srcFrames; i++) {
                    int pos = body + i * bytesPerFrame;
                    float left = (short) int16(wav, pos) / 32768f;
                    if (channels == 2) {
                        float right = (short) int16(wav, pos + 2) / 32768f;
                        mono[i] = 0.5f * (left + right);
                    } else {
                        mono[i] = left;
                    }
                }
                return resampleLinear(mono, sampleRate, SoundOutput.RATE);
            }
            at = body + size + (size & 1);
        }
        throw new IllegalArgumentException("WAV has no data chunk");
    }

    static float[] resampleLinear(float[] src, int srcRate, int dstRate) {
        if (src.length == 0 || srcRate == dstRate) {
            if (src.length <= MAX_OUTPUT_FRAMES) return src;
            float[] capped = new float[MAX_OUTPUT_FRAMES];
            System.arraycopy(src, 0, capped, 0, MAX_OUTPUT_FRAMES);
            return capped;
        }
        long expected = ((long) src.length * dstRate) / srcRate;
        int outLen = (int) Math.min(MAX_OUTPUT_FRAMES, Math.max(1L, expected));
        float[] dst = new float[outLen];
        double ratio = (double) srcRate / (double) dstRate;
        int maxIdx = src.length - 1;
        for (int i = 0; i < outLen; i++) {
            double srcPos = i * ratio;
            int idx = (int) srcPos;
            if (idx >= maxIdx) {
                dst[i] = src[maxIdx];
            } else {
                float frac = (float) (srcPos - idx);
                dst[i] = src[idx] + frac * (src[idx + 1] - src[idx]);
            }
        }
        return dst;
    }

    private static boolean tag(byte[] b, int at, String name) {
        for (int i = 0; i < name.length(); i++) {
            if (b[at + i] != name.charAt(i)) return false;
        }
        return true;
    }

    private static int int16(byte[] b, int at) {
        return (b[at] & 0xFF) | ((b[at + 1] & 0xFF) << 8);
    }

    private static int int32(byte[] b, int at) {
        return int16(b, at) | (int16(b, at + 2) << 16);
    }
}
