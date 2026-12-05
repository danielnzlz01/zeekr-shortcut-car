/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.sound;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Locale;

/**
 * Persistent local storage for custom preloaded Sentry deterrence WAV clips (one independent slot
 * for Tier 3 Alert and one for Tier 4 Alarm), uploaded from OpenZeekr for 100%-offline instant
 * playback on the car's exterior speaker.
 */
public final class DeterAudioStore {

    public static final String SLOT_TIER3 = "tier3";
    public static final String SLOT_TIER4 = "tier4";
    public static final int MAX_SLOT_BYTES = 512 * 1024;
    private static final String DIR_NAME = "deter_audio";

    private DeterAudioStore() {
    }

    public static String sanitizeSlot(String raw) {
        if (raw == null) return "";
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (SLOT_TIER3.equals(norm) || SLOT_TIER4.equals(norm)) {
            return norm;
        }
        return "";
    }

    public static File slotFile(Context context, String slot) {
        String s = sanitizeSlot(slot);
        if (context == null || s.isEmpty()) return null;
        return slotFileIn(new File(context.getApplicationContext().getFilesDir(), DIR_NAME), s);
    }

    public static File slotFileIn(File dir, String slot) {
        String s = sanitizeSlot(slot);
        if (dir == null || s.isEmpty()) return null;
        return new File(dir, s + ".wav");
    }

    public static boolean hasSlot(Context context, String slot) {
        File f = slotFile(context, slot);
        return f != null && f.isFile() && f.length() >= 44L;
    }

    public static boolean saveSlot(Context context, String slot, byte[] wavBytes) {
        if (context == null) return false;
        return saveSlotIn(new File(context.getApplicationContext().getFilesDir(), DIR_NAME), slot, wavBytes);
    }

    /** Pure directory-scoped helper for unit testing without Android Context. */
    public static boolean saveSlotIn(File dir, String slot, byte[] wavBytes) {
        File target = slotFileIn(dir, slot);
        if (target == null || wavBytes == null || wavBytes.length < 44 || wavBytes.length > MAX_SLOT_BYTES) {
            return false;
        }
        try {
            float[] validated = CarVoicePlayer.parseAndResampleWavTo48k(wavBytes);
            if (validated.length == 0) {
                return false;
            }
        } catch (RuntimeException e) {
            return false;
        }
        if (!dir.exists() && !dir.mkdirs()) {
            return false;
        }
        File tmp = new File(dir, target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(wavBytes);
            fos.flush();
        } catch (IOException e) {
            tmp.delete();
            return false;
        }
        if (target.exists()) {
            target.delete();
        }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            return false;
        }
        return true;
    }

    public static byte[] loadSlot(Context context, String slot) {
        if (context == null) return null;
        return loadSlotIn(new File(context.getApplicationContext().getFilesDir(), DIR_NAME), slot);
    }

    public static byte[] loadSlotIn(File dir, String slot) {
        File f = slotFileIn(dir, slot);
        if (f == null || !f.isFile() || f.length() < 44L || f.length() > MAX_SLOT_BYTES) {
            return null;
        }
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = fis.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    public static boolean deleteSlot(Context context, String slot) {
        if (context == null) return false;
        return deleteSlotIn(new File(context.getApplicationContext().getFilesDir(), DIR_NAME), slot);
    }

    public static boolean deleteSlotIn(File dir, String slot) {
        File f = slotFileIn(dir, slot);
        if (f == null) return false;
        return !f.exists() || f.delete();
    }
}
