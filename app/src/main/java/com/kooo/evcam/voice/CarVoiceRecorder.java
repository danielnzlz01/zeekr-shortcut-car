package com.kooo.evcam.voice;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.SystemClock;

import androidx.core.content.ContextCompat;

import com.kooo.evcam.camera.FootageAudio;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Captures a single 16 kHz mono 16-bit PCM WAV voice command directly from the Zeekr 7X cabin
 * ceiling microphone for headless Jarvis processing over Classic Bluetooth RFCOMM.
 *
 * <p>When {@link FootageAudio} is actively capturing surround dashcam audio, tees PCM directly off
 * its already-open {@code VOICE_RECOGNITION} stream (downsampling 48 kHz -&gt; 16 kHz cleanly) with
 * zero hardware contention. Falls back to opening a standalone {@link AudioRecord} when dashcam
 * audio recording is idle.</p>
 */
public final class CarVoiceRecorder {

    public static final int TARGET_SAMPLE_RATE = 16_000;
    private static final long NOISE_CALIBRATION_MS = 350L;
    private static final long SILENCE_STOP_MS = 1_100L;
    private static final long NO_SPEECH_TIMEOUT_MS = 5_000L;
    private static final long MAX_RECORD_MS = 10_000L;
    /** Zeekr 7X FootageAudio VOICE_RECOGNITION stream sits at ~-70 dBFS idle (RMS 10-15) and ~130-260 RMS when speaking. */
    static final int MIN_SPEECH_RMS = 45;
    private static final double SPEECH_FLOOR_MULTIPLIER = 2.2;
    private static final int NORMALIZE_TARGET_PEAK = 16_000;
    private static final float NORMALIZE_MAX_GAIN = 16.0f;

    public static final class ClipResult {
        public final byte[] wavBytes;
        public final long durationMs;
        public final boolean speechDetected;
        public final int peakRms;
        public final String source;

        ClipResult(byte[] wavBytes, long durationMs, boolean speechDetected, int peakRms, String source) {
            this.wavBytes = wavBytes;
            this.durationMs = durationMs;
            this.speechDetected = speechDetected;
            this.peakRms = peakRms;
            this.source = source;
        }
    }

    private final AtomicBoolean stopFlag = new AtomicBoolean(false);

    public void stopEarly() {
        stopFlag.set(true);
    }

    /** Blocking voice capture (call on a background thread). Returns {@code null} if mic unavailable. */
    @SuppressLint("MissingPermission")
    public ClipResult recordCommand(Context context, long maxMs) {
        stopFlag.set(false);
        long effectiveMax = maxMs > 0L ? Math.min(maxMs, MAX_RECORD_MS) : MAX_RECORD_MS;
        if (FootageAudio.isMicActive()) {
            ClipResult tee = recordViaFootageTap(effectiveMax);
            if (tee != null && tee.wavBytes.length > 44) {
                return tee;
            }
        }
        if (context == null || ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        return recordViaStandaloneMic(effectiveMax);
    }

    private ClipResult recordViaFootageTap(long maxMs) {
        final ByteArrayOutputStream pcmOut = new ByteArrayOutputStream(TARGET_SAMPLE_RATE * 2 * 5);
        final long startMs = SystemClock.elapsedRealtime();
        final VadState vad = new VadState(startMs);
        final Object doneLock = new Object();
        final AtomicBoolean tapReceivedAny = new AtomicBoolean(false);

        FootageAudio.PcmTap tap = (buf, len, srcRate) -> {
            if (stopFlag.get()) {
                return;
            }
            tapReceivedAny.set(true);
            byte[] down = downsampleTo16k(buf, len, srcRate);
            int rms = computeRms16(down, down.length);
            long now = SystemClock.elapsedRealtime();
            synchronized (pcmOut) {
                pcmOut.write(down, 0, down.length);
            }
            if (vad.update(now, rms, maxMs)) {
                stopFlag.set(true);
                synchronized (doneLock) {
                    doneLock.notifyAll();
                }
            }
        };

        FootageAudio.setPcmTap(tap);
        try {
            long deadline = startMs + maxMs + 250L;
            while (!stopFlag.get()) {
                long now = SystemClock.elapsedRealtime();
                if (now >= deadline) {
                    break;
                }
                // If FootageAudio didn't deliver any PCM within 450 ms, bail out so caller falls back to standalone mic
                if (!tapReceivedAny.get() && (now - startMs) >= 450L) {
                    return null;
                }
                if (vad.shouldTimeout(now, maxMs)) {
                    break;
                }
                synchronized (doneLock) {
                    try {
                        doneLock.wait(80L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            FootageAudio.setPcmTap(null);
        }

        byte[] rawPcm;
        synchronized (pcmOut) {
            rawPcm = pcmOut.toByteArray();
        }
        if (rawPcm.length < TARGET_SAMPLE_RATE / 4) {
            return null;
        }
        long durMs = SystemClock.elapsedRealtime() - startMs;
        byte[] normalized = normalizePcm16(rawPcm);
        return new ClipResult(encodePcm16ToWav(normalized, TARGET_SAMPLE_RATE), durMs, vad.speechDetected, vad.peakRms, "footage_tap");
    }

    @SuppressLint("MissingPermission")
    private ClipResult recordViaStandaloneMic(long maxMs) {
        int[] sources = {
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
        };
        AudioRecord record = null;
        int minBuf = AudioRecord.getMinBufferSize(
                TARGET_SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf * 2, TARGET_SAMPLE_RATE);
        for (int src : sources) {
            try {
                AudioRecord candidate = new AudioRecord(
                        src,
                        TARGET_SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize);
                if (candidate.getState() == AudioRecord.STATE_INITIALIZED) {
                    candidate.startRecording();
                    if (candidate.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                        record = candidate;
                        break;
                    }
                }
                candidate.release();
            } catch (Throwable ignored) {
            }
        }
        if (record == null) {
            return null;
        }

        ByteArrayOutputStream pcmOut = new ByteArrayOutputStream(TARGET_SAMPLE_RATE * 2 * 5);
        byte[] chunk = new byte[3200]; // 100 ms at 16 kHz mono 16-bit
        long startMs = SystemClock.elapsedRealtime();
        VadState vad = new VadState(startMs);
        try {
            while (!stopFlag.get()) {
                int n = record.read(chunk, 0, chunk.length);
                if (n <= 0) {
                    break;
                }
                pcmOut.write(chunk, 0, n);
                int rms = computeRms16(chunk, n);
                long now = SystemClock.elapsedRealtime();
                if (vad.update(now, rms, maxMs)) {
                    break;
                }
            }
        } finally {
            try {
                record.stop();
            } catch (Throwable ignored) {
            }
            try {
                record.release();
            } catch (Throwable ignored) {
            }
        }
        byte[] rawPcm = pcmOut.toByteArray();
        if (rawPcm.length == 0) {
            return null;
        }
        long durMs = SystemClock.elapsedRealtime() - startMs;
        byte[] normalized = normalizePcm16(rawPcm);
        return new ClipResult(encodePcm16ToWav(normalized, TARGET_SAMPLE_RATE), durMs, vad.speechDetected, vad.peakRms, "standalone_mic");
    }

    /** Boosts quiet cabin ceiling-mic 16-bit PCM up to -6 dBFS (capped at +24 dB) for crisp Gemini ASR. */
    static byte[] normalizePcm16(byte[] pcm) {
        if (pcm == null || pcm.length < 2) {
            return pcm == null ? new byte[0] : pcm;
        }
        int peak = 0;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            int a = Math.abs(s);
            if (a > peak) peak = a;
        }
        if (peak < 25 || peak >= NORMALIZE_TARGET_PEAK) {
            return pcm;
        }
        float gain = Math.min(NORMALIZE_MAX_GAIN, (float) NORMALIZE_TARGET_PEAK / (float) peak);
        if (gain <= 1.15f) {
            return pcm;
        }
        byte[] out = new byte[pcm.length];
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            int scaled = Math.round(s * gain);
            if (scaled > Short.MAX_VALUE) scaled = Short.MAX_VALUE;
            else if (scaled < Short.MIN_VALUE) scaled = Short.MIN_VALUE;
            out[i] = (byte) (scaled & 0xFF);
            out[i + 1] = (byte) ((scaled >> 8) & 0xFF);
        }
        return out;
    }

    /** Clean integer-decimation downsampler (48 kHz -&gt; 16 kHz averages 3 samples per output sample). */
    static byte[] downsampleTo16k(byte[] srcPcm, int lenBytes, int srcRateHz) {
        if (srcRateHz <= TARGET_SAMPLE_RATE || srcRateHz <= 0) {
            byte[] copy = new byte[lenBytes];
            System.arraycopy(srcPcm, 0, copy, 0, lenBytes);
            return copy;
        }
        int factor = Math.max(1, Math.round((float) srcRateHz / TARGET_SAMPLE_RATE));
        int srcSamples = lenBytes / 2;
        int outSamples = srcSamples / factor;
        byte[] out = new byte[outSamples * 2];
        for (int i = 0; i < outSamples; i++) {
            int sum = 0;
            int base = i * factor;
            for (int k = 0; k < factor; k++) {
                int bi = (base + k) * 2;
                short s = (short) ((srcPcm[bi] & 0xFF) | (srcPcm[bi + 1] << 8));
                sum += s;
            }
            short avg = (short) (sum / factor);
            out[i * 2] = (byte) (avg & 0xFF);
            out[i * 2 + 1] = (byte) ((avg >> 8) & 0xFF);
        }
        return out;
    }

    static int computeRms16(byte[] pcm, int lenBytes) {
        int samples = lenBytes / 2;
        if (samples <= 0) return 0;
        long sumSq = 0L;
        for (int i = 0; i + 1 < lenBytes; i += 2) {
            short s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            sumSq += (long) s * s;
        }
        return (int) Math.sqrt((double) sumSq / samples);
    }

    /** Wraps raw 16-bit mono little-endian PCM into a standard 44-byte RIFF/WAVE file. */
    public static byte[] encodePcm16ToWav(byte[] pcm, int sampleRate) {
        int dataLen = pcm.length;
        int byteRate = sampleRate * 2;
        ByteBuffer hdr = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put(new byte[]{'R', 'I', 'F', 'F'});
        hdr.putInt(36 + dataLen);
        hdr.put(new byte[]{'W', 'A', 'V', 'E'});
        hdr.put(new byte[]{'f', 'm', 't', ' '});
        hdr.putInt(16);
        hdr.putShort((short) 1);
        hdr.putShort((short) 1);
        hdr.putInt(sampleRate);
        hdr.putInt(byteRate);
        hdr.putShort((short) 2);
        hdr.putShort((short) 16);
        hdr.put(new byte[]{'d', 'a', 't', 'a'});
        hdr.putInt(dataLen);
        hdr.put(pcm);
        return hdr.array();
    }

    private static final class VadState {
        final long startMs;
        long noiseSum;
        int noiseCount;
        int noiseFloor = 20;
        volatile boolean speechDetected;
        volatile long lastSpeechMs;
        volatile int peakRms;

        VadState(long startMs) {
            this.startMs = startMs;
        }

        boolean update(long nowMs, int rms, long maxMs) {
            if (rms > peakRms) peakRms = rms;
            long elapsed = nowMs - startMs;
            if (elapsed <= NOISE_CALIBRATION_MS) {
                noiseSum += rms;
                noiseCount++;
                noiseFloor = Math.max(12, (int) (noiseSum / Math.max(1, noiseCount)));
                return false;
            }
            int threshold = Math.max(MIN_SPEECH_RMS, (int) (noiseFloor * SPEECH_FLOOR_MULTIPLIER));
            if (rms >= threshold) {
                speechDetected = true;
                lastSpeechMs = nowMs;
            }
            return shouldTimeout(nowMs, maxMs);
        }

        boolean shouldTimeout(long nowMs, long maxMs) {
            long elapsed = nowMs - startMs;
            if (elapsed >= maxMs) {
                return true;
            }
            if (speechDetected && lastSpeechMs > 0L && (nowMs - lastSpeechMs) >= SILENCE_STOP_MS) {
                return true;
            }
            return !speechDetected && elapsed >= NO_SPEECH_TIMEOUT_MS;
        }
    }
}
