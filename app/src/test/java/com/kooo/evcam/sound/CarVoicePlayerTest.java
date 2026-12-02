/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.sound;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.kooo.evcam.alarm.SentryDeterrence;
import com.kooo.evcam.alarm.SentryWatch;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class CarVoicePlayerTest {

    @Test
    public void resamples16kMonoWavTo48kSmoothly() {
        int srcRate = 16_000;
        int srcFrames = 160; // 10 ms
        short[] pcm = new short[srcFrames];
        for (int i = 0; i < srcFrames; i++) {
            pcm[i] = (short) (Math.sin(2.0 * Math.PI * 440.0 * i / srcRate) * 16000);
        }
        byte[] wav = buildPcmWav(srcRate, 1, pcm);
        float[] resampled = CarVoicePlayer.parseAndResampleWavTo48k(wav);
        assertEquals(480, resampled.length);
        // Peak should stay near 16000 / 32768 ≈ 0.488
        float maxAbs = 0f;
        for (float s : resampled) {
            maxAbs = Math.max(maxAbs, Math.abs(s));
        }
        assertTrue("peak=" + maxAbs, maxAbs > 0.4f && maxAbs < 0.55f);
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonWavPayload() {
        CarVoicePlayer.parseAndResampleWavTo48k("not a wav file at all, just text".getBytes());
    }

    @Test
    public void mapsPresetWiresAndDefaultsToSpanish() {
        assertEquals(CarVoicePlayer.Clip.SENTRY_RECORDING, CarVoicePlayer.Clip.fromPresetWire("sentry"));
        assertEquals(CarVoicePlayer.Clip.STEP_BACK, CarVoicePlayer.Clip.fromPresetWire("step_back"));
        assertEquals(CarVoicePlayer.Clip.OWNER_WATCHING, CarVoicePlayer.Clip.fromPresetWire("owner_watching"));
        assertEquals(CarVoicePlayer.Clip.VALET_DRIVE, CarVoicePlayer.Clip.fromPresetWire("valet_drive"));
        assertEquals(CarVoicePlayer.Clip.VALET_TRUNK, CarVoicePlayer.Clip.fromPresetWire("valet_trunk"));
        assertEquals(CarVoicePlayer.Clip.SENTRY_RECORDING.esResId,
                CarVoicePlayer.Clip.SENTRY_RECORDING.rawResId("es"));
        assertEquals(CarVoicePlayer.Clip.SENTRY_RECORDING.enResId,
                CarVoicePlayer.Clip.SENTRY_RECORDING.rawResId("en"));
    }

    @Test
    public void sentryDeterrenceDefaultsToAlarmTier4Only() {
        assertTrue(SentryDeterrence.shouldAutoDeter(SentryWatch.Trigger.ALARM, true, false));
        assertFalse(SentryDeterrence.shouldAutoDeter(SentryWatch.Trigger.ALERT, true, false));
        assertTrue(SentryDeterrence.shouldAutoDeter(SentryWatch.Trigger.ALERT, true, true));
        assertFalse(SentryDeterrence.shouldAutoDeter(SentryWatch.Trigger.ALARM, false, false));
    }

    private static byte[] buildPcmWav(int sampleRate, int channels, short[] samples) {
        int dataBytes = samples.length * 2;
        ByteBuffer buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes());
        buf.putInt(36 + dataBytes);
        buf.put("WAVE".getBytes());
        buf.put("fmt ".getBytes());
        buf.putInt(16);
        buf.putShort((short) 1); // PCM
        buf.putShort((short) channels);
        buf.putInt(sampleRate);
        buf.putInt(sampleRate * channels * 2);
        buf.putShort((short) (channels * 2));
        buf.putShort((short) 16);
        buf.put("data".getBytes());
        buf.putInt(dataBytes);
        for (short s : samples) {
            buf.putShort(s);
        }
        return buf.array();
    }
}
